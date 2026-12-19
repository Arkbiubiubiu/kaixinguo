package com.hongguotv.pad

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 本地设置与观看数据。
 *
 * 存储格式（与旧版完全一致，升级后用户原有数据能直接读出来）：
 * - 简单值直接放 SharedPreferences
 * - 集合（收藏/点赞/追更/预约）用 \u0001 分隔的字符串
 * - 历史是 JSONArray，按标题去重、取已看集数最大的一条
 */
object Store : AccountState {

    const val KEY_FAVORITE = "favorite"
    const val KEY_LIKE = "like"
    const val KEY_FOLLOW = "follow"
    const val KEY_RESERVE = "reserve"
    private const val HISTORY_SCHEMA = HistoryRepository.SCHEMA

    private const val SEP = "\u0001"

    lateinit var appContext: Context
        private set

    private var prefs: SharedPreferences? = null

    private fun p(): SharedPreferences =
        prefs ?: error("Store 未初始化，先调用 Store.init(context)")

    /** 给 ShelfStore / HistoryStore 共用同一份 SharedPreferences。 */
    internal fun prefs(): SharedPreferences = p()

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = context.getSharedPreferences("hongguo_pad", Context.MODE_PRIVATE)
        purgeLegacyContentCaches()
        migrateHistorySchema()
        // 2026-12-19：换账号遗留的 progress_ 孤儿（历史清单里没有的）→ 清掉，详情页不再显示旧账号的「看到第N集」
        runCatching { HistoryStore.purgeOrphanProgress() }
    }

    private fun purgeLegacyContentCaches() {
        val sp = p()
        val keys = listOf("cards_favorite", "cards_like", "cards_follow", "cards_reserve", "shelf_cards")
        if (keys.any(sp::contains)) {
            val edit = sp.edit()
            keys.forEach(edit::remove)
            edit.apply()
        }
        runCatching { File(appContext.filesDir, "feed-cache.json").delete() }
    }

    /** 历史行结构版本：清掉缺 seriesId/集数的脏行，补齐秒数/时间字段；只跑一次。 */
    private fun migrateHistorySchema() {
        val sp = p()
        if (sp.getInt("history_schema", 0) >= HISTORY_SCHEMA) return
        runCatching {
            val arr = JSONArray(sp.getString("history", "[]"))
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val id = row.optString("seriesId")
                val ep = row.optInt("episode", 0)
                if (id.isEmpty() || ep <= 0) continue
                row.put("episode", ep)
                    .put("total", maxOf(0, row.optInt("total", 0)))
                    .put("positionMs", maxOf(0L, row.optLong("positionMs", 0L)))
                    .put("at", maxOf(0L, row.optLong("at", 0L)))
                out.put(row)
            }
            sp.edit().putString("history", out.toString())
                .putInt("history_schema", HISTORY_SCHEMA).apply()
            runCatching { HistoryStore.invalidateHistoryCache() }
        }
    }

    // ---------------- 播放设置 ----------------

    var autoNext: Boolean
        get() = p().getBoolean("auto_next", true)
        set(v) = p().edit().putBoolean("auto_next", v).apply()

    /** 看完（最后一集播完）自动删除观看记录——与 PC 设置项同名同义。 */
    var deleteAfterFinish: Boolean
        get() = p().getBoolean("delete_after_finish", false)
        set(v) = p().edit().putBoolean("delete_after_finish", v).apply()

    override var maxHeight: Int
        get() = p().getInt("max_height", 1080)
        set(v) = p().edit().putInt("max_height", v).apply()

    var speed: Float
        get() = p().getFloat("speed", 1.0f)
        set(v) = p().edit().putFloat("speed", v).apply()

    // ---------------- 追更未读角标（与 PC 同语义） ----------------

    /** 未读更新数：进「追更」页清零，每轮检查有新集就累加。 */
    var followBadge: Int
        get() = p().getInt("follow_badge", 0)
        set(v) = p().edit().putInt("follow_badge", v).apply()

    /**
     * 一轮更新检查：服务端集数 > 基线 → 未读数 +1 并把基线推到最新；
     * 第一次见到的剧只记基线（和 PC 的 checkFollowUpdates 同口径，PC 那边落通知列表，
     * 这里只记数字，够画侧栏角标）。
     */
    fun checkFollowUpdates(): Int {
        if (!loggedIn) return 0
        val page = Api.followUpdates()
        if (page.items.isEmpty()) return 0
        var added = 0
        page.items.forEach { item ->
            val key = "fb_${item.seriesId}"
            val baseline = p().getString(key, null)?.toIntOrNull()
            if (baseline == null) {
                p().edit().putString(key, item.episodeCount.toString()).apply()
                return@forEach
            }
            if (item.episodeCount <= baseline) return@forEach
            p().edit().putString(key, item.episodeCount.toString()).apply()
            added++
        }
        if (added > 0) followBadge = followBadge + added
        return added
    }

    /** 追更时立刻把基线记成当前集数（避免「刚追完就报更新」）。 */
    fun seedFollowBaseline(seriesId: String, episodeCount: Int) {
        p().edit().putString("fb_$seriesId", episodeCount.toString()).apply()
    }

    var darkTheme: Boolean
        get() = p().getBoolean("dark_theme", true)
        set(v) = p().edit().putBoolean("dark_theme", v).apply()

    // ---------------- 弹幕显示设置（与 Windows 版同一组口径） ----------------

    /** 弹幕总开关，默认开（原版播放器默认就有弹幕） */
    var danmakuOn: Boolean
        get() = p().getBoolean("dm_on", true)
        set(v) = p().edit().putBoolean("dm_on", v).apply()

    /** 透明度 0.1–1 */
    var dmOpacity: Float
        get() = p().getFloat("dm_opacity", 0.9f)
        set(v) = p().edit().putFloat("dm_opacity", v).apply()

    /** 字号倍率 0.5–2 */
    var dmFontScale: Float
        get() = p().getFloat("dm_font", 1.0f)
        set(v) = p().edit().putFloat("dm_font", v).apply()

    /** 密度 0–1：按比例随机丢弃同一屏的弹幕 */
    var dmDensity: Float
        get() = p().getFloat("dm_density", 0.6f)
        set(v) = p().edit().putFloat("dm_density", v).apply()

    /** 显示区域 0.25–1：弹幕只占画面上部这么高 */
    var dmArea: Float
        get() = p().getFloat("dm_area", 1.0f)
        set(v) = p().edit().putFloat("dm_area", v).apply()

    // ---------------- 账号 ----------------

    override var accountCookies: String
        get() = p().getString("account_cookies", "").orEmpty()
        set(v) = p().edit().putString("account_cookies", v).apply()

    override var accountName: String
        get() = p().getString("account_name", "").orEmpty()
        set(v) = p().edit().putString("account_name", v).apply()

    override var accountUid: String
        get() = p().getString("account_uid", "").orEmpty()
        set(v) = p().edit().putString("account_uid", v).apply()

    override var accountSyncedAt: Long
        get() = p().getLong("account_at", 0L)
        set(v) = p().edit().putLong("account_at", v).apply()

    override var accountSource: String
        get() = p().getString("account_source", "").orEmpty()
        set(v) = p().edit().putString("account_source", v).apply()

    /**
     * 发码时下发的 `passport_csrf_token`：提交验证码时必须当 cookie 带上，
     * 否则服务端不认这次验证码（表现为「验证码错误」，其实码是对的）。
     */
    var loginCsrf: String
        get() = p().getString("login_csrf", "").orEmpty()
        set(v) = p().edit().putString("login_csrf", v).apply()

    override val loggedIn: Boolean get() = accountCookies.isNotEmpty()

    var pairCode: String
        get() = p().getString("pair_code", "").orEmpty()
        set(v) = p().edit().putString("pair_code", v).apply()

    var pairEnabled: Boolean
        get() = p().getBoolean("pair_enabled", false)
        set(v) = p().edit().putBoolean("pair_enabled", v).apply()

    var pairUid: String
        get() = p().getString("pair_uid", "").orEmpty()
        set(v) = p().edit().putString("pair_uid", v).apply()

    var pairName: String
        get() = p().getString("pair_name", "").orEmpty()
        set(v) = p().edit().putString("pair_name", v).apply()

    override var signUrl: String
        get() = p().getString("sign_url", BuildConfig.DEFAULT_SIGN_URL).orEmpty()
        set(v) = p().edit().putString("sign_url", v.trim()).apply()

    fun clearAccount() {
        p().edit()
            .remove("account_cookies").remove("account_name").remove("account_uid")
            .remove("account_at").remove("account_source").remove("login_csrf")
            .remove("pair_uid").remove("pair_name").remove("pair_code")
            .apply()
        clearAccountScopedData()
    }

    /**
     * 2026-12-19 换账号总清：所有「跟账号走」的本机数据/缓存。
     * 入口：clearAccount（退出登录）+ Login.saveAccount / Api.pairFetch / Api.syncAccount（uid 变了时）。
     */
    override fun clearAccountScopedData() {
        runCatching { HistoryStore.clearHistory() }   // 含 history / progress_ / pos_ / lastPos
        runCatching { ShelfStore.clearAllShelf() }    // 收藏/点赞/追更/预约 集合、旧版卡片键与预约时间
        runCatching {
            val e = p().edit().remove("follow_badge")
            p().all.keys.filter { it.startsWith("fb_") }.forEach { e.remove(it) }
            e.apply()
        }
        runCatching { feedBlockedEntries = emptyList() }
        runCatching { UiMemo.clearAccountScoped() }
        runCatching { FreshHomeBootstrap.clearPending() }
        runCatching { DetailCache.clear() }
        runCatching { Api.resetHistVerCache() }
    }

    // ---------------- 搜索历史 ----------------

    var searchHistory: List<String>
        get() = p().getString("search_history", "").orEmpty()
            .split(SEP).filter { it.isNotBlank() }
        set(v) = p().edit()
            .putString("search_history", v.take(12).joinToString(SEP))
            .apply()

    fun pushSearch(word: String) {
        if (word.isBlank()) return
        val list = searchHistory.toMutableList()
        list.remove(word)
        list.add(0, word)
        searchHistory = list
    }

    // ---------------- 刷剧：最近已推送（跨会话/跨天去重用） ----------------

    /**
     * 刷剧最近推送过的 seriesId（FIFO，保留最近 300 个）。
     * 进入刷剧时优先展示"没推过的"，避免隔天刷来刷去还是那几部；存最近 300 个防无限增长。
     */
    var feedSeenIds: List<String>
        get() = p().getString("feed_seen_ids", "").orEmpty()
            .split(SEP).filter { it.isNotBlank() }
        set(v) = p().edit()
            .putString("feed_seen_ids", v.takeLast(300).joinToString(SEP))
            .apply()

    // ---------------- 刷剧屏蔽（只作用于刷剧，不影响搜索/榜单） ----------------

    /** 被"不再看这部剧"的 seriesId + 剧名。只在本机存，不上传服务器。只在刷剧里隐藏，不影响搜索/榜单。 */
    var feedBlockedEntries: List<Pair<String, String>>
        get() = p().getString("feed_blocked", "").orEmpty()
            .split(SEP).filter { it.isNotBlank() }.map {
                val parts = it.split("\u0002", limit = 2)
                parts[0] to (parts.getOrNull(1) ?: "")
            }
        set(v) = p().edit()
            .putString(
                "feed_blocked",
                v.distinctBy { it.first }.joinToString(SEP) { it.first + "\u0002" + it.second },
            )
            .apply()

    /** 这部剧是否在刷剧黑名单里。 */
    fun isFeedBlocked(seriesId: String): Boolean =
        seriesId.isNotBlank() && feedBlockedEntries.any { it.first == seriesId }

    /** 屏蔽一部剧（刷剧里不再出现）；幂等。 */
    fun blockFeedSeries(seriesId: String, title: String = "") {
        if (seriesId.isBlank()) return
        val cur = feedBlockedEntries
        if (cur.none { it.first == seriesId }) feedBlockedEntries = cur + (seriesId to title)
        runCatching { Api.feedBlockPush("add", seriesId, title) }
    }

    /** 解除屏蔽一部剧。 */
    fun unblockFeedSeries(seriesId: String) {
        if (seriesId.isBlank()) return
        feedBlockedEntries = feedBlockedEntries.filter { it.first != seriesId }
        runCatching { Api.feedBlockPush("remove", seriesId) }
    }

    /** 清空全部刷剧屏蔽。 */
    fun clearFeedBlocked() {
        feedBlockedEntries = emptyList()
        runCatching { Api.feedBlockPush("clear") }
    }

    /** 从服务器拉取账号屏蔽清单并并入本地（跨设备同步；阻塞，调用方放 IO 线程）。 */
    fun syncFeedBlockFromServer() {
        val remote = runCatching { Api.feedBlockGet() }.getOrDefault(emptyList())
        if (remote.isEmpty()) return
        val cur = feedBlockedEntries.toMutableList()
        var changed = false
        remote.forEach { r ->
            val sid = r.optString("seriesId")
            if (sid.isNotBlank() && cur.none { it.first == sid }) {
                cur.add(sid to r.optString("title")); changed = true
            }
        }
        if (changed) feedBlockedEntries = cur
    }

    // ---------------- 连播预取 ----------------

    /** 连播时向后预取几集（默认 5；0/负=不预取）。对齐 PC「预取集数」口径。 */
    var prefetchEps: Int
        get() = p().getInt("prefetch_eps", 5)
        set(v) = p().edit().putInt("prefetch_eps", v.coerceIn(0, 8)).apply()

    // ---------------- 集合类（收藏/点赞/追更/预约） ----------------
    // 实现已拆到 ShelfStore.kt；这里保留同名方法，调用方零改动。

    fun isUnsupported(vid: String): Boolean = ShelfStore.isUnsupported(vid)

    fun markUnsupported(vid: String) = ShelfStore.markUnsupported(vid)

    fun toggle(key: String, seriesId: String): Boolean = ShelfStore.toggle(key, seriesId)

    override fun contains(key: String, seriesId: String): Boolean = ShelfStore.contains(key, seriesId)

    fun ids(key: String): List<String> = ShelfStore.ids(key)

    fun toggleCard(key: String, card: SeriesCard): Boolean = ShelfStore.toggleCard(key, card)
    /** 明确设为 on/off（幂等）；预约统一状态用。 */
    fun setCard(key: String, card: SeriesCard, on: Boolean) = ShelfStore.setCard(key, card, on)

    // ---------------- 预约时间（本机记录：点预约那一刻；用于预约页「待上线」按最近预约排前） ----------------
    private const val KEY_RESERVE_TIME = "reserve_times"

    /** 取某剧本机记录的预约时间（毫秒）；没有记录返回 0。 */
    fun reserveTimeOf(seriesId: String): Long {
        if (seriesId.isBlank()) return 0L
        val raw = p().getString(KEY_RESERVE_TIME, "").orEmpty()
        for (e in raw.split(SEP)) {
            val i = e.indexOf(':')
            if (i > 0 && e.substring(0, i) == seriesId) return e.substring(i + 1).toLongOrNull() ?: 0L
        }
        return 0L
    }

    /** 记下预约时刻（点预约时调）。 */
    fun markReserveTime(seriesId: String, at: Long = System.currentTimeMillis()) {
        if (seriesId.isBlank()) return
        val map = readReserveTimes()
        map[seriesId] = at
        p().edit().putString(KEY_RESERVE_TIME, map.entries.joinToString(SEP) { "${it.key}:${it.value}" }).apply()
    }

    /** 取消预约时清掉时间记录。 */
    fun clearReserveTime(seriesId: String) {
        if (seriesId.isBlank()) return
        val map = readReserveTimes()
        if (map.remove(seriesId) != null) {
            p().edit().putString(KEY_RESERVE_TIME, map.entries.joinToString(SEP) { "${it.key}:${it.value}" }).apply()
        }
    }

    private fun readReserveTimes(): LinkedHashMap<String, Long> {
        val map = LinkedHashMap<String, Long>()
        p().getString(KEY_RESERVE_TIME, "").orEmpty().split(SEP).forEach { e ->
            val i = e.indexOf(':')
            if (i > 0) e.substring(i + 1).toLongOrNull()?.let { map[e.substring(0, i)] = it }
        }
        return map
    }

    fun replaceCards(key: String, cards: List<SeriesCard>) = ShelfStore.replaceCards(key, cards)

    // ---------------- 观看历史（实现见 HistoryStore.kt） ----------------

    override fun history(): List<JSONObject> = HistoryStore.history()

    fun recordPlayback(
        seriesId: String,
        title: String,
        cover: String,
        episode: Int,
        total: Int,
        positionMs: Long,
    ) = HistoryStore.recordPlayback(seriesId, title, cover, episode, total, positionMs)

    fun markPos(vid: String, ms: Long) = HistoryStore.markPos(vid, ms)

    fun posOf(vid: String): Long = HistoryStore.posOf(vid)

    fun progress(seriesId: String): Int = HistoryStore.progress(seriesId)

    val historyStamp: MutableState<Long> get() = HistoryStore.historyStamp

    override fun mergeHistory(remote: List<JSONObject>): List<JSONObject> = HistoryStore.mergeHistory(remote)

    override fun clearHistory() = HistoryStore.clearHistory()

    override fun updateHistoryCover(seriesId: String, cover: String) =
        HistoryStore.updateHistoryCover(seriesId, cover)

    fun removeHistory(seriesId: String) = HistoryStore.removeHistory(seriesId)

    /** 缓存目录当前占用多少（给设置页显示用，不动文件）。 */
    fun cacheSizeText(context: Context): String {
        var total = 0L
        runCatching {
            context.cacheDir?.listFiles()?.forEach { f ->
                total += f.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            }
        }
        return if (total >= 1024L * 1024 * 1024) {
            "%.1f GB".format(total / 1024.0 / 1024.0 / 1024.0)
        } else {
            "%.1f MB".format(total / 1024.0 / 1024.0)
        }
    }

    /**
     * 自动清理缓存（启动时后台跑）：
     *  - VVC 转换目录超过 7 天没碰过 → 删
     *  - 总量超过 800MB → 从最旧的删到 400MB 以下
     * 封面图由 Coil 自己的磁盘缓存管理（超限自动淘汰），这里只管我们自己的大文件。
     */
    fun autoCleanCache(context: Context) {
        // VVC 播放页已删除，旧的 vvc 转换缓存不再使用，直接清掉
        runCatching { File(context.cacheDir, "vvc").deleteRecursively() }
    }

    /** 清缓存目录，返回给用户看的结果文案。 */
    fun clearCache(context: Context): String {
        var total = 0L
        context.cacheDir?.listFiles()?.forEach { f ->
            total += f.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            f.deleteRecursively()
        }
        DetailCache.clear()
        return "已清理缓存，释放 %.1f MB".format(total / 1024.0 / 1024.0)
    }
}
