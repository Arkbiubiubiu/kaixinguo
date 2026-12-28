package com.hongguotv.pad

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject

/**
 * 观看历史与秒级续播位置（Phase 10 从 Store 拆出）。
 * 合并规则仍由 HistoryRepository 统一，PC/Android/服务端同口径。
 */
object HistoryStore {
    private const val HISTORY_SCHEMA = HistoryRepository.SCHEMA
    // ---------------- 观看历史 ----------------

    /** 历史列表：一部剧一条，按最近真实播放时间倒序。
     *  **内存缓存**：解析一次缓存住；写入/合并/清理时 invalidateHistoryCache() 失效重算。
     *  之前每次调用都从 SharedPreferences 读整份 JSON + groupBy + 排序，列表每张卡 progress() 都触发一次，
     *  几十张卡=每帧几十次全量解析全在主线程 → 卡死几秒、转圈不转。 */
    private val cacheLock = Any()
    private var cachedRows: List<JSONObject>? = null
    private var cachedProgress: Map<String, Int> = emptyMap()

    /** 历史被写入/合并/清理后调用，下次 history()/progress() 重新解析一次。 */
    fun invalidateHistoryCache() {
        synchronized(cacheLock) {
            cachedRows = null
            cachedProgress = emptyMap()
        }
    }

    fun history(): List<JSONObject> = synchronized(cacheLock) {
        cachedRows?.let { return it }
        val rows = runCatching {
            val arr = JSONArray(Store.prefs().getString("history", "[]"))
            val raw = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            raw.groupBy { it.optString("seriesId").ifEmpty { it.optString("title") } }.values
                .mapNotNull { same ->
                    same.maxWithOrNull(compareBy({ it.optLong("at") }, { it.optInt("episode", 0) }))
                }
                .sortedByDescending { it.optLong("at") }
        }.getOrDefault(emptyList())
        cachedRows = rows
        val m = HashMap<String, Int>(rows.size)
        rows.forEach {
            val id = it.optString("seriesId")
            if (id.isNotEmpty()) m[id] = it.optInt("episode", 0)
        }
        cachedProgress = m
        rows
    }

    /**
     * 记一次**真实播放**后的观看进度。
     *
     * 历史就是「最近一次看到哪」：当前第几集、第几秒、什么时间。
     * 只点开播放页不算——调用方必须等真正播放超过几秒再调这里。
     * 换到更低的集数正常看，也会如实更新；不再做「集数只增不减」。
     */
    fun recordPlayback(
        seriesId: String,
        title: String,
        cover: String,
        episode: Int,
        total: Int,
        positionMs: Long,
    ) {
        if (seriesId.isEmpty() || episode <= 0 || positionMs <= 0) return
        synchronized(historyLock) {
            val rows = history()
            val old = rows.firstOrNull { it.optString("seriesId") == seriesId }
            val list = rows.filter { it.optString("seriesId") != seriesId }.toMutableList()
            list.add(
                0,
                JSONObject()
                    .put("seriesId", seriesId)
                    .put("title", title.ifEmpty { old?.optString("title").orEmpty() })
                    .put("cover", cover.ifEmpty { old?.optString("cover").orEmpty() })
                    .put("episode", episode)
                    .put("total", if (total > 0) total else (old?.optInt("total", 0) ?: 0))
                    .put("positionMs", positionMs)
                    .put("at", System.currentTimeMillis()),
            )
            val arr = JSONArray()
            list.take(500).forEach { arr.put(it) }
            Store.prefs().edit().putString("history", arr.toString())
                .putInt("progress_$seriesId", episode)
                .apply()
            historyStamp.value = System.currentTimeMillis()
            invalidateHistoryCache()
        }
    }

    // ---------------- 秒级位置（只在本次进程内有效） ----------------
    //
    // 用来解决「从播放页点详情、返回后这一集从头开始」：导航栈只存集号，
    // 播放页一销毁 ExoPlayer 就没了。这里按 vid 记一个秒数，回来后 seek 过去。
    // 故意不放 SharedPreferences —— 跨进程沿用旧位置反而容易让人困惑（比如想重看某集）。
    private val lastPos = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 记下某集看到哪儿。开头 5 秒内不记，免得「刚点进去就退出」也存个 0 秒。
     *
     * 落盘（`pos_<vid>`）：以前只存内存，App 一重启历史就只能从这一集的开头看。
     * 按 5 秒节流，避免每秒写一次盘。
     */
    fun markPos(vid: String, ms: Long) {
        if (vid.isEmpty()) return
        val key = "pos_$vid"
        if (ms > 5_000) {
            lastPos[vid] = ms
            val saved = runCatching { Store.prefs().getLong(key, 0L) }.getOrDefault(0L)
            if (kotlin.math.abs(ms - saved) >= 5_000) {
                runCatching { Store.prefs().edit().putLong(key, ms).apply() }
            }
        } else {
            lastPos.remove(vid)
            // 从头看了：把旧的续播点清掉，否则下次又跳回老位置
            runCatching { Store.prefs().edit().remove(key).apply() }
        }
    }

    /** 该集上次看到的毫秒数；内存没有就读盘（跨进程也能接着看）。 */
    fun posOf(vid: String): Long =
        if (vid.isEmpty()) 0L
        else lastPos[vid] ?: runCatching { Store.prefs().getLong("pos_$vid", 0L) }.getOrDefault(0L)

    /** 该剧最近看到第几集（历史行为准，旧数据才回落到 progress_ 前缀）。O(1) 查缓存索引，不再全量解析。 */
    fun progress(seriesId: String): Int = synchronized(cacheLock) {
        history() // 确保缓存/索引就绪（首次才解析一次）
        val fromHistory = cachedProgress[seriesId] ?: 0
        if (fromHistory > 0) fromHistory else Store.prefs().getInt("progress_$seriesId", 0)
    }

    /** 历史变化计数：界面靠它感知「别处写入了历史」，不用轮询。 */
    val historyStamp: MutableState<Long> = mutableStateOf(0L)

    /** 与云端历史合并：一部剧一条，最近一次真实播放者胜。 */
    private val historyLock = Any()

    fun mergeHistory(remote: List<JSONObject>): List<JSONObject> = synchronized(historyLock) {
        mergeHistoryLocked(remote)
    }

    internal fun mergeHistoryLocked(remote: List<JSONObject>): List<JSONObject> {
        // 合并规则统一在 HistoryRepository（PC/Android 共用；服务端保持同一套规则）
        val list = HistoryRepository.merge(history(), remote)
        persistHistoryRows(list)
        historyStamp.value = System.currentTimeMillis()
        return list
    }

    /**
     * 只把合并结果持久化，但**保留内存缓存与集数索引**，不让下一次 history()/progress()
     * 再把 1500 条大 JSON 从头解析一遍；SharedPreferences 只写变化的 progress_ 键。
     */
    private fun persistHistoryRows(list: List<JSONObject>) {
        val sp = Store.prefs()
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        val editor = sp.edit().putString("history", arr.toString())
        list.forEach { row ->
            val key = "progress_${row.optString("seriesId")}"
            val ep = row.optInt("episode")
            if (ep > 0 && sp.getInt(key, -1) != ep) editor.putInt(key, ep)
        }
        editor.apply()
        synchronized(cacheLock) {
            cachedRows = list
            val m = HashMap<String, Int>(list.size)
            list.forEach { r ->
                val id = r.optString("seriesId")
                if (id.isNotEmpty()) m[id] = r.optInt("episode", 0)
            }
            cachedProgress = m
        }
    }

    /**
     * 纯内存合并（不读旧本地历史、不写盘、不动本地存储），供「历史页只展示本次最新拉到的数据」使用。
     */
    fun mergeTransient(remote: List<JSONObject>): List<JSONObject> =
        HistoryRepository.merge(emptyList(), remote)

    fun histVer(): String = Store.prefs().getString("hist_ver", "") ?: ""
    fun setHistVer(v: String) { if (v.isNotEmpty()) Store.prefs().edit().putString("hist_ver", v).apply() }

    fun clearHistory() {
        val sp = Store.prefs()
        val e = sp.edit().remove("history")
        // 2026-12-19：progress_<seriesId>（每剧看到第几集）和 pos_<vid>（每集秒数）也要一起清，
        // 否则 history 删了，详情页 Store.progress() 会回落到 progress_ → 还显示旧账号的「看到第N集」。
        sp.all.keys.filter { it.startsWith("progress_") || it.startsWith("pos_") }.forEach { e.remove(it) }
        e.apply()
        lastPos.clear()
        historyStamp.value = System.currentTimeMillis()
        invalidateHistoryCache()
    }

    /**
     * 2026-12-19：清掉孤儿 progress_ —— 历史清单里没有的剧，但 progress_<seriesId> 还残留（换账号遗留）。
     * 启动时调用一次（Store.init）→ 之前版本换账号留下的「详情页看到第N集」也能自愈，不用再切一次账号。
     */
    fun purgeOrphanProgress() {
        synchronized(historyLock) {
            val ids = history().map { it.optString("seriesId") }.filter { it.isNotEmpty() }.toSet()
            val sp = Store.prefs()
            val orphans = sp.all.keys.filter { it.startsWith("progress_") && it.removePrefix("progress_") !in ids }
            if (orphans.isNotEmpty()) {
                val e = sp.edit()
                orphans.forEach { e.remove(it) }
                // pos_<vid> 认不出属于哪部剧，孤儿出现时一并清（换账号遗留的秒数）
                sp.all.keys.filter { it.startsWith("pos_") }.forEach { e.remove(it) }
                e.apply()
                lastPos.clear()
                invalidateHistoryCache()
            }
        }
    }

    /** 补一条历史的封面（早期版本写历史时 cover 写死空串，留下脏数据）。 */
    fun updateHistoryCover(seriesId: String, cover: String) {
        val arr = JSONArray()
        history().forEach { r ->
            if (r.optString("seriesId") == seriesId) r.put("cover", cover)
            arr.put(r)
        }
        Store.prefs().edit().putString("history", arr.toString()).apply()
        invalidateHistoryCache()
    }

    fun removeHistory(seriesId: String) {
        val arr = JSONArray()
        history().filter { it.optString("seriesId") != seriesId }.forEach { arr.put(it) }
        Store.prefs().edit().putString("history", arr.toString())
            .remove("progress_$seriesId").apply()
        historyStamp.value = System.currentTimeMillis()
        invalidateHistoryCache()
    }

}
