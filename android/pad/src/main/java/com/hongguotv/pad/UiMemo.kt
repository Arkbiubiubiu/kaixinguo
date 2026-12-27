package com.hongguotv.pad

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState

/**
 * 跨页面保留的浏览状态：从列表/刷剧进详情、播放，再返回时回到原来的位置。
 *
 * 背景：各页面是「按需组合」的（切页面就离开组合），原来所有状态都是局部 remember，
 * 一进详情就全丢，返回时刷剧回到第一部、列表回到顶部。这里把需要保留的东西放进单例：
 * - 刷剧：当前这次刷剧会话的现场
 * - 其它页面：列表滚动状态对象直接复用（懒加载列表靠它恢复位置）
 *
 * 不保存任何业务内容快照：标题、封面、集数、热度、评分、榜单、详情都必须由
 * 本次进入页面时的新请求重新拉取。这里只保留页签/筛选/搜索词/日期/滚动等
 * “用户刚才在哪”的位置信息。
 */
object UiMemo {
    // ---- 刷剧（整屏连播） ----
    var feedTab: Int = 0   // 0=漫剧（三端默认）
    var feedCursor: Int = 0
    var feedCards: List<SeriesCard> = emptyList()
    var feedPage: FeedPage? = null
    var feedFilterIds: List<String> = emptyList()
    var feedRecFilterInfo: List<org.json.JSONObject> = emptyList()
    /** 从刷剧进详情/评论再返回：这一次保留现场；从菜单重新进刷剧必须现拉 */
    var feedReturnKeep: Boolean = false
    /**
     * 推荐页「进详情/播放再返回」10 分钟快照（2026-12-28 用户明确要求）：
     * 只在从详情/播放按返回键回推荐时消费一次；从侧栏菜单进推荐、切 tab、换一批仍现拉。
     */
    var homeReturnKeep: Boolean = false
    class HomeSnapshot(
        val tabName: String,
        val cards: List<SeriesCard>,
        val cursor: FeedPage?,
        val hasMore: Boolean,
        val savedAt: Long,
    )
    private val homeSnapshots = HashMap<String, HomeSnapshot>()

    fun saveHomeSnapshot(
        tabName: String,
        cards: List<SeriesCard>,
        cursor: FeedPage?,
        hasMore: Boolean,
    ) {
        if (cards.isEmpty()) return
        // 最多留三个 tab 各一份，避免一直涨内存
        while (homeSnapshots.size >= 4 && !homeSnapshots.containsKey(tabName)) {
            val oldest = homeSnapshots.keys.firstOrNull() ?: break
            homeSnapshots.remove(oldest)
        }
        homeSnapshots[tabName] = HomeSnapshot(tabName, cards, cursor, hasMore, System.currentTimeMillis())
    }

    /** 返回时取快照：10 分钟内且卡片还在才用；取走即清，下一次再进详情由新页面重新存。 */
    fun takeHomeSnapshot(tabName: String): HomeSnapshot? {
        val s = homeSnapshots.remove(tabName) ?: return null
        if (s.cards.isEmpty()) return null
        if (System.currentTimeMillis() - s.savedAt >= HOME_SNAPSHOT_TTL_MS) return null
        return s
    }

    fun clearHomeSnapshots() {
        homeSnapshots.clear()
        homeReturnKeep = false
    }
    private const val HOME_SNAPSHOT_TTL_MS = 10 * 60_000L
    /** 刷剧里连续「取流失败」跳过的部数：超过 2 部就停在错误页，避免网络断了还一路狂跳 */
    var feedFailStreak: Int = 0

    /** 推荐页当前 tab（只恢复选择，卡片内容每次重新拉取） */
    var homeTab: String? = null

    // ---- 列表滚动位置 ----
    val homeGrid = LazyGridState(0, 0)
    val findGrid = LazyGridState(0, 0)
    val rankList = LazyListState(0, 0)
    val newGrid = LazyGridState(0, 0)
    val followGrid = LazyGridState(0, 0)
    val historyList = LazyListState(0, 0)
    val reserveGrid = LazyGridState(0, 0)
    val shelfGrid = LazyGridState(0, 0)
    val followList = LazyListState(0, 0)
    val settingsList = LazyListState(0, 0)
    val calTabList = LazyListState(0, 0)
    val settingsScroll = ScrollState(0)

    /** 历史页当前页签（0 历史 / 1 收藏 / 2 点赞）：从详情返回时别再跳回历史 */
    var recordsTab: Int = -1

    // ---- 新剧页（推荐 / 日历）：只保留用户选区 ----
    var newTab: Int = 0          // 0 新剧推荐 / 1 上新日历
    var newGender: Int = 0       // 0 全部 / 1 男频 / 2 女频
    var calSelected: String = ""

    /** 详情页的滚动位置与页签：从播放返回时回到第 80 集那一段 */
    val detailScroll = ScrollState(0)
    var detailTabSeries: String = ""
    var detailTab: Int = 0

    // ---- 其余「列表 → 详情 → 返回」页面（2026-11-16 系统排查） ----
    // 统一只存「你在哪」；返回时重新请求最新内容，只恢复滚动/焦点锚点。
    var homeTabName: String = ""
    var homeHeroId: String = ""

    // 历史：筛选（全部/未看完/已看完）与搜索词
    var recordsFilter: Int = 0
    var recordsSearch: String = ""

    // 追更 / 预约：只保留 tab 与搜索词
    var followTab: Int = 0
    var followQuery: String = ""
    var reserveTab: Int = 0
    var reserveQuery: String = ""

    // 演职员页（详情 → 演职员 → 作品详情 → 返回）：只保留 id 与滚动
    var creatorId: String = ""
    val creatorGrid = LazyGridState(0, 0)

    /** 换账号：清掉当前账号相关的浏览现场；业务内容下一次进入时必定重新拉取。 */
    fun clearAccountScoped() {
        feedCards = emptyList(); feedPage = null; feedCursor = 0
        feedFilterIds = emptyList(); feedRecFilterInfo = emptyList()
        feedReturnKeep = false; feedFailStreak = 0
        clearHomeSnapshots()
        homeTabName = ""; homeHeroId = ""
        newTab = 0; newGender = 0; calSelected = ""
        recordsFilter = 0; recordsSearch = ""
        followTab = 0; followQuery = ""; reserveTab = 0; reserveQuery = ""
        detailTabSeries = ""; detailTab = 0
        creatorId = ""
    }
}

/**
 * 预约状态变化后的统一失效。
 *
 * 不再把卡片塞进跨页面列表伪造“立即更新”；业务列表重新进入时自己拉最新。
 */
object ReserveUi {
    @Suppress("UNUSED_PARAMETER")
    fun onToggled(card: SeriesCard?, on: Boolean) {
        Api.invalidateReserve()
    }
}
