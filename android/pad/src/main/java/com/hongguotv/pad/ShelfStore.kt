package com.hongguotv.pad

/**
 * 书架集合：收藏/点赞/追更/预约的 id 集合。
 * 从 Store 拆出（Phase 10），存储格式不变；调用方仍走 Store 的委托方法。
 */
object ShelfStore {
    /** 分隔符，与旧版一致（）。 */
    internal const val SEP = ""
    // ---------------- 集合类（收藏/点赞/追更/预约） ----------------

    internal fun readSet(key: String): LinkedHashSet<String> {
        val raw = Store.prefs().getString(key, "").orEmpty()
        return LinkedHashSet(raw.split(SEP).filter { it.isNotBlank() })
    }

    internal fun writeSet(key: String, set: Collection<String>) {
        Store.prefs().edit().putString(key, set.joinToString(SEP)).apply()
    }

    // ---------------- 解不了的片源（bytevc2/AV1 私有封装） ----------------
    // 记住这些分集，下次直接跳过：否则每进一次刷剧都要为同一集白下载一遍头部
    // （隧道 1MB/s 左右，一集就要一两秒，看起来就是「加载特别慢」）。
    // v2：旧键里存着 VVC 支持前误标的集（如《黑白心弈》21 集，实际是 hvc1），
    // 换键名让这些历史标记全部作废，只保留新版本按真实编码记下的。
    internal const val KEY_UNSUPPORTED = "unsupported_vids_v3"

    fun isUnsupported(vid: String): Boolean =
        vid.isNotBlank() && readSet(KEY_UNSUPPORTED).contains(vid)

    fun markUnsupported(vid: String) {
        if (vid.isBlank()) return
        val set = readSet(KEY_UNSUPPORTED)
        if (set.add(vid)) writeSet(KEY_UNSUPPORTED, set)
    }

    /** 切换某个 id 在集合里的状态，返回切换后是否在集合中。 */
    fun toggle(key: String, seriesId: String): Boolean {
        val set = readSet(key)
        val on = if (set.contains(seriesId)) {
            set.remove(seriesId); false
        } else {
            set.add(seriesId); true
        }
        writeSet(key, set)
        return on
    }

    fun contains(key: String, seriesId: String): Boolean = readSet(key).contains(seriesId)

    fun ids(key: String): List<String> = readSet(key).toList()

    fun toggleCard(key: String, card: SeriesCard): Boolean = toggle(key, card.seriesId)

    /** 明确把某 id 设为 on/off（幂等，不翻转）。预约等多入口共用同一状态时用它，避免 toggle 来回翻转错乱。 */
    @Suppress("UNUSED_PARAMETER")
    fun setCard(key: String, card: SeriesCard, on: Boolean) {
        val set = readSet(key)
        val changed = if (on) set.add(card.seriesId) else set.remove(card.seriesId)
        if (changed) writeSet(key, set)
    }

    /** 整体替换某个列表（云端为准时用）。不能循环 toggle：id 已存在时 toggle 会把它删掉。 */
    fun replaceCards(key: String, cards: List<SeriesCard>) {
        writeSet(key, cards.map { it.seriesId }.distinct())
    }

    /** 2026-12-19 换账号：清掉 收藏/点赞/追更/预约 的 id 集合、卡片缓存、预约时间（全跟账号走）。 */
    fun clearAllShelf() {
        val keys = listOf(
            "favorite", "like", "follow", "reserve",
            "cards_favorite", "cards_like", "cards_follow", "cards_reserve",
            "shelf_cards", "reserve_times",
        )
        val e = Store.prefs().edit()
        keys.forEach { e.remove(it) }
        e.apply()
    }

}
