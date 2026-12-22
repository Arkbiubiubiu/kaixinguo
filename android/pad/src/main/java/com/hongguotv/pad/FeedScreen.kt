package com.hongguotv.pad

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusProperties
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** 刷剧候选池目标：主分类连续深翻到这么多部"不同"的剧为止（太小会天天在那几部里打转）。 */
private const val FEED_POOL_TARGET = 48
/** 主分类深翻页数上限：上游异常/翻不动时保底，别无限翻。 */
private const val FEED_POOL_MAX_PAGES = 8
/** 跨分类更多样：另外两个分类各额外补这么多部（合并去重后混在一起）。 */
private const val EXTRA_PER_CATEGORY = 16
/** 额外分类的翻页上限（16 部通常 1~2 页就够）。 */
private const val EXTRA_MAX_PAGES = 3
private const val FEED_FRESH_TIMEOUT_MS = 16_000L

private enum class TvFeedPanel {
    None,
    InitialCategory,
    Actions,
    CategorySwitch,
}

/**
 * 刷剧首屏只接受本次现取结果。
 *
 * 旧实现走 feedOffsetPage 的 Thread+join(9s)：9 秒到了只返回一个假 FeedPage，
 * 后台线程仍可能继续跑。这里直接把可中断的 IO 放进当前协程，切分类/退出时
 * 上层协程取消会打断等待，并且任何旧响应都不会被当作成功。
 */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun fetchFeedFirstFresh(type: String): FeedPage? =
    withTimeoutOrNull(FEED_FRESH_TIMEOUT_MS) {
        runInterruptible(Dispatchers.IO) {
            runCatching {
                Api.firstPage(type, refresh = true, deepen = false)
            }.getOrNull()
        }
    }?.takeIf { it.cards.isNotEmpty() }

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun fetchFeedNextFresh(
    type: String,
    current: FeedPage?,
    seen: Collection<String>,
    fallbackCellId: String,
    fallbackPlanId: String,
): FeedPage? {
    val cellId = current?.cellId.orEmpty().ifEmpty { fallbackCellId }
    val planId = current?.planId.orEmpty().ifEmpty { fallbackPlanId }
    if (cellId.isEmpty() || planId.isEmpty()) return null
    return withTimeoutOrNull(FEED_FRESH_TIMEOUT_MS) {
        runInterruptible(Dispatchers.IO) {
            runCatching {
                Api.feedNext(
                    tabType = type,
                    cellId = cellId,
                    planId = planId,
                    sessionId = current?.sessionId.orEmpty(),
                    offset = current?.nextOffset ?: 0,
                    seen = seen,
                    refresh = true,
                )
            }.getOrNull()
        }
    }
}

/**
 * 把某个分类从 [start]（为空则现拉首屏）往后深翻，边翻边塞进 [into]（按 seriesId 去重），
 * 直到 [into] 的 distinct 达到 [targetDistinct] 或翻满 [maxPages] 页。返回最后一页游标（供续翻）。
 * 全程容错：任一步失败就停，不抛异常。
 */
private fun fillFeedCategory(
    type: String,
    targetDistinct: Int,
    maxPages: Int,
    into: LinkedHashMap<String, SeriesCard>,
    start: FeedPage?,
): FeedPage? {
    var cur: FeedPage? = start ?: runCatching { Api.firstPage(type, refresh = true) }.getOrNull()
    cur?.cards?.forEach { into.putIfAbsent(it.seriesId, it) }
    var pages = 0
    while (into.size < targetDistinct && pages < maxPages) {
        val c = cur ?: break
        if (!c.hasMore || c.cellId.isEmpty()) break
        val next = runCatching {
            Api.feedNext(
                tabType = type,
                cellId = c.cellId,
                planId = c.planId,
                sessionId = c.sessionId,
                offset = c.nextOffset,
                seen = into.keys.toList(),
                refresh = true,
            )
        }.getOrNull() ?: break
        pages++
        next.cards.forEach { into.putIfAbsent(it.seriesId, it) }
        val advanced = next.nextOffset > c.nextOffset
        // 会话号/游标跟随最新一页（session 可能变，要用新的才能继续翻）
        cur = next.copy(
            sessionId = next.sessionId.ifEmpty { c.sessionId },
            cellId = next.cellId.ifEmpty { c.cellId },
            planId = next.planId.ifEmpty { c.planId },
        )
        // 游标没前进（翻不动了）就停，别用同一个 offset 空翻
        if (!advanced) break
    }
    return cur
}

/**
 * 建刷剧候选池：当前分类为主（深翻到 [FEED_POOL_TARGET]），另两个分类各补 [EXTRA_PER_CATEGORY] 部，
 * 合并按 seriesId 去重（LinkedHashMap），返回 (池, 主分类最后游标)。
 */
private fun buildFeedPool(
    primaryType: String,
    otherTypes: List<String>,
    first: FeedPage?,
): Pair<LinkedHashMap<String, SeriesCard>, FeedPage?> {
    val pool = LinkedHashMap<String, SeriesCard>()
    // 主分类：复用已经拿到的首屏，不重复拉
    val primaryLast = fillFeedCategory(primaryType, FEED_POOL_TARGET, FEED_POOL_MAX_PAGES, pool, first)
    // 另外两个分类各补一部分（这是"跨分类更丰富"的主要来源）
    otherTypes.forEach { t ->
        fillFeedCategory(t, pool.size + EXTRA_PER_CATEGORY, EXTRA_MAX_PAGES, pool, null)
    }
    return pool to primaryLast
}

/**
 * 刷剧（Pad / TV 共用）：
 *
 * 整屏连播一部短剧，换剧不换页——和 PC 的刷剧页同一套数据（`Api.firstPage/feedNext`，
 * tab 顺序同 PC：漫剧 / 真人剧 / 推荐，默认漫剧）。
 *
 * 交互按设备分：
 * - Pad：上下滑换剧、单击暂停；顶部三个分类可点。
 * - TV：遥控器 ↑/↓ 换剧、确定暂停、←/→ 快进退、返回退出；不显示分类（少一个焦点陷阱），
 *   控制台整体不出现（极简版），只在底部留一行标题/集数和一条细进度条。
 *
 * 换剧必须用 `key(seriesId)` 重建播放页：PlayerScreen 的集数状态是 remember(startIndex)
 * 存的，同一位置复用会让下一部剧继承上一部的集号（PC 上踩过「每部都从第 2 集开始」）。
 */
@Composable
fun FeedScreen(
    onOpenDetail: (String) -> Unit,
    onExit: () -> Unit,
    onOpenFull: (String) -> Unit = {},
) {
    // 三端默认漫剧；与 PC 一致：漫剧 / 真人剧 / 推荐。
    // 上游真实 tab：36=漫剧、39=真人剧、16=推荐；3/4/2 是已失效的旧 id。
    val feedTypes = listOf("36", "39", "16")
    val feedLabels = listOf("漫剧", "真人剧", "推荐")
    // 官方刷剧 cell_id：漫剧 / 真人剧 / 推荐（与 feedTypes 顺序一致）
    val feedCellIds = listOf("7597343008509411390", "7650476176527343678", "7294257141911650341")
    val feedPlanIds = listOf("7597343072904560702", "7650476689721409598", "7294257258253254693")
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    var tab by remember { mutableStateOf(UiMemo.feedTab) }
    // 只有从详情/评论返回同一次正在进行的刷剧会话，才恢复当前播放现场。
    // 从菜单重新进入时一律空列表 + loading，绝不把 UiMemo/磁盘里的旧卡片先画出来。
    val returningSession = UiMemo.feedReturnKeep && UiMemo.feedCards.isNotEmpty()
    var cards by remember {
        mutableStateOf(if (returningSession) UiMemo.feedCards else emptyList())
    }
    var cursor by remember {
        mutableStateOf(if (returningSession) UiMemo.feedCursor else 0)
    }
    var page by remember {
        mutableStateOf(if (returningSession) UiMemo.feedPage else null)
    }
    var loading by remember { mutableStateOf(!returningSession) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loadMoreError by remember { mutableStateOf<String?>(null) }
    var loadGeneration by remember { mutableStateOf(0) }
    var reload by remember { mutableStateOf(0) }
    var moreLoading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val errorRetryFocus = remember { FocusRequester() }
    val initialCategoryFocus = remember { List(feedLabels.size) { FocusRequester() } }
    val switchCategoryFocus = remember { List(feedLabels.size) { FocusRequester() } }
    val switchReturnFocus = remember { FocusRequester() }
    val actionExitFocus = remember { FocusRequester() }
    val actionCategoryFocus = remember { FocusRequester() }
    val actionBlockFocus = remember { FocusRequester() }
    val actionRetryFocus = remember { FocusRequester() }

    // TV 首次只选择分类；播放中的返回面板与首次分类面板分开，不再混用一个布尔。
    var picked by remember { mutableStateOf(!isTv || returningSession) }
    var tvPanel by remember {
        mutableStateOf(if (isTv && !returningSession) TvFeedPanel.InitialCategory else TvFeedPanel.None)
    }
    var blockSyncStarted by remember { mutableStateOf(false) }

    fun leaveFeed() {
        UiMemo.feedReturnKeep = false
        UiMemo.feedCards = emptyList()
        UiMemo.feedCursor = 0
        UiMemo.feedPage = null
        FeedPreload.clear()
        tvPanel = TvFeedPanel.None
        onExit()
    }

    fun pickCategory(index: Int) {
        val same = tab == index
        picked = true
        UiMemo.feedReturnKeep = false
        UiMemo.feedCards = emptyList()
        UiMemo.feedCursor = 0
        UiMemo.feedPage = null
        cards = emptyList()
        cursor = 0
        page = null
        loading = true
        loadError = null
        loadMoreError = null
        FeedPreload.clear()
        tab = index
        if (same) reload++
        tvPanel = TvFeedPanel.None
    }

    fun blockCurrent() {
        val cur = cards.getOrNull(cursor) ?: return
        Store.blockFeedSeries(cur.seriesId, cur.title)
        val filtered = cards.filter { it.seriesId != cur.seriesId }
        cards = filtered
        UiMemo.feedReturnKeep = false
        tvPanel = TvFeedPanel.None
        if (filtered.isEmpty()) {
            loading = true
            reload++
        } else {
            cursor = cursor.coerceIn(0, filtered.lastIndex)
            FeedPreload.request(filtered, cursor + 1)
        }
    }
    // 屏蔽清单是增强项，不能挡菜单或首个视频。等第一页请求结束后再静默同步；
    // 即使服务端超时，也只影响跨设备屏蔽，不影响立即播放。
    LaunchedEffect(picked, loading, cards.size, loadError) {
        if (!blockSyncStarted && picked && !loading) {
            blockSyncStarted = true
            val expectedGeneration = loadGeneration
            scope.launch {
                kotlinx.coroutines.delay(250)
                runCatching {
                    runInterruptible(Dispatchers.IO) { Store.syncFeedBlockFromServer() }
                }
                if (loadGeneration != expectedGeneration) return@launch
                val filtered = cards.filterNot { Store.isFeedBlocked(it.seriesId) }
                if (filtered.size != cards.size) {
                    cards = filtered
                    if (filtered.isEmpty()) {
                        reload++
                    } else {
                        cursor = cursor.coerceIn(0, filtered.lastIndex)
                        FeedPreload.request(filtered, cursor + 1)
                    }
                }
            }
        }
    }

    LaunchedEffect(tab, reload, picked) {
        // TV 还没选分类前不加载，等用户选完再拉，避免先播默认漫剧再跳。
        if (!picked) return@LaunchedEffect
        // 从详情/播放返回同一次刷剧会话：保留当前剧与位置（只此一种例外）。
        val returning = UiMemo.feedReturnKeep &&
            cards.isNotEmpty() && tab == UiMemo.feedTab
        UiMemo.feedReturnKeep = false
        if (returning && reload == 0) {
            loading = false
            return@LaunchedEffect
        }
        // 用户要求：每次进入刷剧都必须现拉，不显示旧列表。
        loadGeneration += 1
        val myGeneration = loadGeneration
        loading = true
        loadError = null
        loadMoreError = null
        moreLoading = false
        cards = emptyList()
        cursor = 0
        page = null
        FeedPreload.clear()
        val type = feedTypes[tab]
        val fallbackCellId = feedCellIds[tab]
        val fallbackPlanId = feedPlanIds[tab]

        // ---- 首屏：本次强制刷新，先拿第一页尽快可看；后续页也只接受新鲜响应 ----
        var res: FeedPage? = null
        var attempt = 0
        while (res == null && attempt < 2) {
            res = fetchFeedFirstFresh(type)
            attempt += 1
            if (res == null && attempt < 2) kotlinx.coroutines.delay(1_200L)
        }
        if (loadGeneration != myGeneration) return@LaunchedEffect
        val freshPage = res?.copy(
            cellId = res.cellId.ifEmpty { fallbackCellId },
            planId = res.planId.ifEmpty { fallbackPlanId },
        )
        val firstCards = (freshPage?.cards ?: emptyList())
            .filter { !Store.isFeedBlocked(it.seriesId) }
        if (firstCards.isNotEmpty()) {
            cards = firstCards
            page = freshPage
            cursor = 0
        } else {
            cards = emptyList()
            page = null
            loadError = "没有拿到最新推荐，检查网络后重试"
        }
        loading = false
    }

    // 预载后面若干部（FeedPreload 按设备内存自适应 2/4 部）：换剧时直接用准备好的解密代理，起播几乎无感
    LaunchedEffect(cursor, cards) {
        if (cards.isNotEmpty()) FeedPreload.request(cards, cursor + 1)
    }

    /**
     * 续推一页新鲜内容。只追加本轮新拿到的卡，不重写已经上屏的卡片。
     * 返回新增条数；失败会停住自动重试，等用户从刷剧菜单显式重试。
     */
    suspend fun loadMoreFresh(expectedGeneration: Int): Int {
        if (moreLoading || loadMoreError != null) return 0
        val p = page
        val known = cards.map { it.seriesId }.toSet()
        moreLoading = true
        val more = runCatching {
            fetchFeedNextFresh(
                type = feedTypes[tab],
                current = p,
                seen = known.toList(),
                fallbackCellId = feedCellIds[tab],
                fallbackPlanId = feedPlanIds[tab],
            )
        }.getOrNull()
        if (loadGeneration != expectedGeneration) {
            moreLoading = false
            return 0
        }
        if (more == null) {
            moreLoading = false
            loadMoreError = "下一批推荐暂未拿到"
            return 0
        }
        val add = more.cards.filter {
            it.seriesId !in known && !Store.isFeedBlocked(it.seriesId)
        }
        if (add.isNotEmpty()) cards = cards + add
        val advanced = more.nextOffset > (p?.nextOffset ?: 0)
        page = more.copy(
            cellId = more.cellId.ifEmpty { p?.cellId.orEmpty().ifEmpty { feedCellIds[tab] } },
            planId = more.planId.ifEmpty { p?.planId.orEmpty().ifEmpty { feedPlanIds[tab] } },
            sessionId = more.sessionId.ifEmpty { p?.sessionId.orEmpty() },
        )
        moreLoading = false
        if (add.isEmpty()) {
            loadMoreError = if (advanced) "这一轮暂时没有更多新内容，可稍后重试"
            else "这一轮暂时没有更多新内容"
        }
        return add.size
    }

    // 常驻轮询后台补下一批：距尾≤4部、未在补、还有更多 → 新鲜续推一页。
    // 一旦失败就停住，不再每 700ms 无意义打网络；用户在刷剧菜单里点「重试加载下一批」。
    LaunchedEffect(tab, reload) {
        while (true) {
            kotlinx.coroutines.delay(700)
            if (!picked) continue
            if (loading) continue
            if (cards.isEmpty() || moreLoading) continue
            if (page?.hasMore == false) continue
            if (loadMoreError != null) continue
            if (cursor < cards.size - 4) continue
            loadMoreFresh(loadGeneration)
        }
    }

    // 位置随变随记：进详情时这一页会离开组合，这些状态只能存在单例里
    LaunchedEffect(tab, cursor, cards, page) {
        UiMemo.feedTab = tab
        UiMemo.feedCursor = cursor
        UiMemo.feedCards = cards
        UiMemo.feedPage = page
    }

    /** 换剧：-1 上一部 / +1 下一部；到列表尾用 offset 通道续推下一页。 */
    fun step(dir: Int) {
        val next = cursor + dir
        if (next < 0) return
        if (next >= cards.size) {
            if (moreLoading) return
            if (loadMoreError != null) {
                loadMoreError = null
            }
            val expectedGeneration = loadGeneration
            scope.launch {
                loadMoreFresh(expectedGeneration)
                if (loadGeneration == expectedGeneration && next < cards.size) cursor = next
            }
            return
        }
        cursor = next
    }

    val current = cards.getOrNull(cursor)

    fun handlePanelBack() {
        tvPanel = when (tvPanel) {
            TvFeedPanel.InitialCategory -> {
                leaveFeed()
                TvFeedPanel.None
            }
            TvFeedPanel.CategorySwitch -> TvFeedPanel.Actions
            TvFeedPanel.Actions -> TvFeedPanel.None
            TvFeedPanel.None -> TvFeedPanel.None
        }
    }

    LaunchedEffect(isTv, loadError, loading) {
        if (isTv && !loading && loadError != null) {
            repeat(3) {
                androidx.compose.runtime.withFrameNanos { }
                if (runCatching { errorRetryFocus.requestFocus() }.isSuccess) return@LaunchedEffect
                kotlinx.coroutines.delay(40)
            }
        }
    }

    BackHandler {
        if (!isTv) {
            leaveFeed()
        } else when (tvPanel) {
            TvFeedPanel.None -> {
                if (loading || loadError != null || current == null) leaveFeed()
                else tvPanel = TvFeedPanel.Actions
            }
            else -> handlePanelBack()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            loading -> Box(Modifier.align(Alignment.Center)) {
                Text("正在获取最新推荐…", color = Color.White.copy(alpha = 0.76f), fontSize = 16.sp)
            }
            current == null -> Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    loadError ?: "没有拿到推荐，检查网络后重试",
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 14.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "重试",
                        color = Color.White, fontSize = 14.sp,
                        modifier = Modifier.focusRequester(errorRetryFocus)
                            .clip(RoundedCornerShape(50)).background(Color(0xCCFF4A3D))
                            .clickable {
                                loadError = null
                                reload++
                            }.padding(horizontal = 18.dp, vertical = 8.dp),
                    )
                    Text(
                        "退出",
                        color = Color.White, fontSize = 14.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x66000000))
                            .clickable { leaveFeed() }.padding(horizontal = 18.dp, vertical = 8.dp),
                    )
                }
            }
            else -> key(current.seriesId) {
                PlayerScreen(
                    seriesId = current.seriesId,
                    startIndex = 1,
                    onBack = {
                        if (isTv) tvPanel = TvFeedPanel.Actions else leaveFeed()
                    },
                    // 刷剧模式不切集（↑↓ 已被换剧占用）；连播仍由播放器内部接管
                    onSwitch = { _, _ -> },
                    onDetail = { UiMemo.feedReturnKeep = true; onOpenDetail(current.seriesId) },
                    feedMode = true,
                    feedLabel = "第 ${cursor + 1} 部/共 ${cards.size} 部",
                    onFeedStep = { dir -> step(dir) },
                    onFeedFull = {
                        UiMemo.feedReturnKeep = true
                        onOpenFull(current.seriesId)
                    },
                    feedPanelOpen = isTv && tvPanel != TvFeedPanel.None,
                    onFeedBackWhenError = { leaveFeed() },
                )
            }
        }

        // Pad 刷剧：顶部常驻「详情 / 退出」（TV 不必，遥控器有返回键）
        if (!isTv) {
            Row(
                Modifier.align(Alignment.TopEnd).padding(20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (current != null) {
                    Text(
                        "详情", color = Color.White, fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x66000000))
                            .clickable { UiMemo.feedReturnKeep = true; onOpenDetail(current.seriesId) }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
                if (current != null && loadMoreError != null) {
                    Text(
                        "重试加载下一批", color = Color.White, fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xCCFF4A3D))
                            .clickable {
                                loadMoreError = null
                                scope.launch { loadMoreFresh(loadGeneration) }
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
                Text(
                    "退出", color = Color.White, fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x66000000))
                        .clickable { leaveFeed() }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }

        // 分类只在触屏端显示；TV 上多一排可点项只会多一个焦点陷阱
        if (!isTv) {
            Row(
                Modifier.align(Alignment.TopStart).padding(20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("漫剧", "真人剧", "推荐").forEachIndexed { i, label ->
                    val on = tab == i
                    Text(
                        label,
                        color = if (on) Color.White else Color.White.copy(alpha = 0.62f),
                        fontSize = 13.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (on) Color(0xCCFF4A3D) else Color(0x66000000))
                            .clickable { UiMemo.feedReturnKeep = false; tab = i }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
        }

        if (isTv && tvPanel == TvFeedPanel.None && current != null && loadMoreError != null) {
            Text(
                "下一批推荐没加载出来 · 按返回可重试",
                color = Color.White,
                fontSize = 14.sp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 22.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xCC9A2D24))
                    .padding(horizontal = 18.dp, vertical = 9.dp),
            )
        }

        if (isTv && tvPanel != TvFeedPanel.None) {
            val initialPanel = tvPanel == TvFeedPanel.InitialCategory
            Box(
                Modifier.fillMaxSize()
                    .background(if (initialPanel) Color(0xFF121216) else Color(0x99000000))
                    .focusGroup()
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Back) {
                            handlePanelBack()
                            true
                        } else {
                            false
                        }
                    },
                contentAlignment = if (initialPanel) Alignment.Center else Alignment.BottomCenter,
            ) {
                key(tvPanel) {
                    when (tvPanel) {
                        TvFeedPanel.InitialCategory -> Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            Text("选择刷剧分类", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                feedLabels.forEachIndexed { index, label ->
                                    val self = initialCategoryFocus[index]
                                    val prevReq = initialCategoryFocus[(index - 1 + feedLabels.size) % feedLabels.size]
                                    val nextReq = initialCategoryFocus[(index + 1) % feedLabels.size]
                                    FeedPickButton(
                                        label = label,
                                        initialFocus = index == tab,
                                        selected = index == tab,
                                        focusRequester = self,
                                        focusLinks = {
                                            left = prevReq
                                            right = nextReq
                                            up = self
                                            down = self
                                            previous = prevReq
                                            next = nextReq
                                        },
                                    ) { pickCategory(index) }
                                }
                            }
                            Text("按返回退出刷剧", color = Color.White.copy(alpha = 0.55f), fontSize = 14.sp)
                        }

                        TvFeedPanel.CategorySwitch -> Column(
                            modifier = Modifier
                                .width(520.dp)
                                .padding(bottom = 40.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xF218181D))
                                .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(18.dp))
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            Text("换分类", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                feedLabels.forEachIndexed { index, label ->
                                    val self = switchCategoryFocus[index]
                                    val prevReq = switchCategoryFocus[(index - 1 + feedLabels.size) % feedLabels.size]
                                    val nextReq = switchCategoryFocus[(index + 1) % feedLabels.size]
                                    FeedPickButton(
                                        label = label,
                                        initialFocus = index == tab,
                                        selected = index == tab,
                                        focusRequester = self,
                                        focusLinks = {
                                            left = prevReq
                                            right = nextReq
                                            up = self
                                            down = switchReturnFocus
                                            previous = prevReq
                                            next = nextReq
                                        },
                                    ) { pickCategory(index) }
                                }
                            }
                            FeedSheetButton(
                                "返回",
                                compact = true,
                                focusRequester = switchReturnFocus,
                                focusLinks = {
                                    val selected = switchCategoryFocus[tab.coerceIn(0, feedLabels.lastIndex)]
                                    up = selected
                                    down = switchReturnFocus
                                    left = switchReturnFocus
                                    right = switchReturnFocus
                                    previous = selected
                                    next = switchReturnFocus
                                },
                            ) { tvPanel = TvFeedPanel.Actions }
                        }

                        TvFeedPanel.Actions -> {
                            val hasRetry = loadMoreError != null
                            val lastAction = if (hasRetry) actionRetryFocus else actionBlockFocus
                            Column(
                                modifier = Modifier
                                    .width(440.dp)
                                    .padding(bottom = 36.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color(0xF218181D))
                                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(18.dp))
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text("刷剧操作", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                current?.let {
                                    Text(
                                        "${it.title} · 第 ${cursor + 1} 部",
                                        color = Color.White.copy(alpha = 0.62f),
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                FeedSheetButton(
                                    "退出刷剧",
                                    danger = true,
                                    initialFocus = true,
                                    focusRequester = actionExitFocus,
                                    focusLinks = {
                                        up = lastAction
                                        down = actionCategoryFocus
                                        left = actionExitFocus
                                        right = actionExitFocus
                                        previous = lastAction
                                        next = actionCategoryFocus
                                    },
                                ) { leaveFeed() }
                                FeedSheetButton(
                                    "换分类",
                                    focusRequester = actionCategoryFocus,
                                    focusLinks = {
                                        up = actionExitFocus
                                        down = actionBlockFocus
                                        left = actionCategoryFocus
                                        right = actionCategoryFocus
                                        previous = actionExitFocus
                                        next = actionBlockFocus
                                    },
                                ) { tvPanel = TvFeedPanel.CategorySwitch }
                                FeedSheetButton(
                                    "屏蔽这部剧",
                                    focusRequester = actionBlockFocus,
                                    focusLinks = {
                                        up = actionCategoryFocus
                                        down = if (hasRetry) actionRetryFocus else actionExitFocus
                                        left = actionBlockFocus
                                        right = actionBlockFocus
                                        previous = actionCategoryFocus
                                        next = if (hasRetry) actionRetryFocus else actionExitFocus
                                    },
                                ) { blockCurrent() }
                                if (hasRetry) {
                                    FeedSheetButton(
                                        "重试加载下一批",
                                        focusRequester = actionRetryFocus,
                                        focusLinks = {
                                            up = actionBlockFocus
                                            down = actionExitFocus
                                            left = actionRetryFocus
                                            right = actionRetryFocus
                                            previous = actionBlockFocus
                                            next = actionExitFocus
                                        },
                                    ) {
                                        loadMoreError = null
                                        tvPanel = TvFeedPanel.None
                                        scope.launch { loadMoreFresh(loadGeneration) }
                                    }
                                }
                                Text("按返回继续播放 · 方向键选择", color = Color.White.copy(alpha = 0.48f), fontSize = 13.sp)
                            }
                        }

                        TvFeedPanel.None -> Unit
                    }
                }
            }
        }
    }
}

/** TV 刷剧分类选择按钮：遥控器 ←→ 移焦点、确定触发；也留 clickable 兼容触屏/鼠标。 */
@Composable
private fun FeedPickButton(
    label: String,
    initialFocus: Boolean,
    selected: Boolean = false,
    focusRequester: FocusRequester? = null,
    focusLinks: FocusProperties.() -> Unit = {},
    onSelect: () -> Unit,
) {
    val ownRequester = remember { FocusRequester() }
    val fr = focusRequester ?: ownRequester
    var focused by remember { mutableStateOf(false) }
    Text(
        label,
        color = if (focused) Color.White else Color.White.copy(alpha = 0.82f),
        fontSize = 18.sp,
        fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
        modifier = Modifier
            .focusProperties(focusLinks)
            .focusRequester(fr)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { e ->
                if (e.type == KeyEventType.KeyUp &&
                    (e.key == Key.Enter || e.key == Key.DirectionCenter || e.key == Key.NumPadEnter)
                ) { onSelect(); true } else false
            }
            .clip(RoundedCornerShape(50))
            .background(
                when {
                    focused -> Color(0xFFFF4A3D)
                    selected -> Color(0x66FF4A3D)
                    else -> Color(0x33FFFFFF)
                },
            )
            .clickable { onSelect() }
            .padding(horizontal = 36.dp, vertical = 16.dp),
    )
    LaunchedEffect(initialFocus) {
        if (initialFocus) {
            repeat(3) {
                androidx.compose.runtime.withFrameNanos { }
                if (runCatching { fr.requestFocus() }.isSuccess) return@LaunchedEffect
                kotlinx.coroutines.delay(40)
            }
        }
    }
}

@Composable
private fun FeedSheetButton(
    label: String,
    initialFocus: Boolean = false,
    danger: Boolean = false,
    compact: Boolean = false,
    focusRequester: FocusRequester? = null,
    focusLinks: FocusProperties.() -> Unit = {},
    onSelect: () -> Unit,
) {
    val ownRequester = remember { FocusRequester() }
    val fr = focusRequester ?: ownRequester
    var focused by remember { mutableStateOf(false) }
    val height = if (compact) 44.dp else 56.dp
    val background = when {
        focused && danger -> Color(0xFFE5484D)
        focused -> Red
        danger -> Color(0x33E5484D)
        else -> Color(0x26FFFFFF)
    }
    val borderColor = when {
        focused -> Color.White
        danger -> Red.copy(alpha = 0.55f)
        else -> Color(0x33FFFFFF)
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .focusProperties(focusLinks)
            .focusRequester(fr)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyUp &&
                    (event.key == Key.Enter || event.key == Key.DirectionCenter || event.key == Key.NumPadEnter)
                ) {
                    onSelect()
                    true
                } else {
                    false
                }
            }
            .clip(RoundedCornerShape(10.dp))
            .background(background)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable { onSelect() }
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (focused || danger) Color.White else Color.White.copy(alpha = 0.88f),
            fontSize = if (compact) 14.sp else 16.sp,
            fontWeight = if (focused || initialFocus) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    LaunchedEffect(initialFocus) {
        if (initialFocus) {
            repeat(3) {
                androidx.compose.runtime.withFrameNanos { }
                if (runCatching { fr.requestFocus() }.isSuccess) return@LaunchedEffect
                kotlinx.coroutines.delay(40)
            }
        }
    }
}

// ---------------- 刷剧「热播榜 + 新剧榜」候选（36 漫剧 / 39 真人剧） ----------------

/** 取一个榜单子榜的 ≤pages 页，按 seriesId 去重合并。 */
private fun fetchRankSub(genre: String, sub: String, pages: Int = 2): List<SeriesCard> {
    val out = LinkedHashMap<String, SeriesCard>()
    var offset = 0
    var session = ""
    var hasMore = true
    var p = 0
    while (p < pages && hasMore) {
        val pg = runCatching { Api.rank(offset, session, genre, sub) }.getOrNull() ?: break
        pg.cards.forEach { out.putIfAbsent(it.seriesId, it) }
        val advanced = pg.nextOffset > offset
        offset = pg.nextOffset
        session = pg.sessionId.ifEmpty { session }
        hasMore = pg.hasMore && advanced
        p++
    }
    return out.values.toList()
}

/** 36 漫剧：热播榜+新剧榜；39 真人剧：热播榜+新剧榜。热播在前、新剧在后，按 seriesId 去重。 */
private fun buildRankCandidates(type: String): List<SeriesCard> {
    val genre = if (type == "36") "comic_series_rank" else "human"
    val hot = if (type == "36") "comic_series_hot_play" else "human_hot_play"
    val fresh = if (type == "36") "comic_series_new_rank" else "human_new_rank"
    val out = LinkedHashMap<String, SeriesCard>()
    fetchRankSub(genre, hot, 2).forEach { out.putIfAbsent(it.seriesId, it) }   // 热播在前
    fetchRankSub(genre, fresh, 2).forEach { out.putIfAbsent(it.seriesId, it) } // 新剧在后
    return out.values.toList()
}

/** 剔除集合：**只取本机真看过的**（Store.history 里 positionMs>=3000ms 的 seriesId）；
 *  仅点开0秒 / 仅刷到（无真实播放位置）不算。不再为剔除去拉官方历史/预约，也不跨会话记 feedSeen。 */
private fun buildExcludeIds(): Set<String> {
    val ids = HashSet<String>()
    runCatching {
        Store.history().forEach { r ->
            if (r.optLong("positionMs", 0L) >= 3_000L) {
                r.optString("seriesId").takeIf { it.isNotBlank() }?.let { ids.add(it) }
            }
        }
    }
    return ids
}
