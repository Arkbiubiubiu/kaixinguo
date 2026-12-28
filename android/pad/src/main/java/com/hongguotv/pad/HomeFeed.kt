package com.hongguotv.pad

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

private val HERO_HOT_RE = Regex("\\d+(?:\\.\\d+)?[万亿]?")

fun preferredHomeTab(): HomeTab =
    UiMemo.homeTabName.takeIf { it.isNotEmpty() }
        ?.let { name -> runCatching { HomeTab.valueOf(name) }.getOrNull() }
        ?: HomeTab.Comic

private fun homeMetaLine(card: SeriesCard): String {
    val parts = buildList {
        card.updateText?.takeIf { it.isNotBlank() }?.let(::add)
        card.rankText?.takeIf { it.isNotBlank() }?.let(::add)
        card.reasonText?.takeIf { it.isNotBlank() }?.let(::add)
    }.distinct()
    if (parts.isNotEmpty()) return parts.joinToString(" · ")
    return when {
        card.upcoming -> "待上线"
        card.episodeCount > 0 -> "共${card.episodeCount}集"
        else -> ""
    }
}

private fun heroSummary(card: SeriesCard): SeriesDetail {
    val hot = HERO_HOT_RE.find(card.playText)?.value.orEmpty()
    val status = card.statusText.orEmpty().takeUnless { it.toIntOrNull() != null }
    val subtitles = listOfNotNull(
        card.updateText?.takeIf { it.isNotBlank() },
        status?.takeIf { it.isNotBlank() },
    ).distinct()
    return SeriesDetail(
        seriesId = card.seriesId,
        title = card.title,
        intro = card.desc.orEmpty(),
        cover = card.cover,
        episodeCount = card.episodeCount,
        score = card.score,
        tags = card.tags,
        contentType = card.contentType,
        hotScore = hot,
        subTitles = subtitles,
    )
}

@Composable
fun HomeScreen(onOpen: (SeriesCard) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var tab by remember { mutableStateOf(preferredHomeTab()) }
    var cards by remember { mutableStateOf<List<SeriesCard>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var cursor by remember { mutableStateOf<FeedPage?>(null) }
    var hasMore by remember { mutableStateOf(true) }
    var loadMoreError by remember { mutableStateOf<String?>(null) }
    var loadMoreNonce by remember { mutableStateOf(0) }
    var requestNonce by remember { mutableStateOf(0) }
    var excludeSeenOnNextLoad by remember { mutableStateOf(false) }
    var userScrolledDown by remember { mutableStateOf(false) }
    var generation by remember { mutableStateOf(0) }
    var wasBackground by remember { mutableStateOf(false) }
    val grid = UiMemo.homeGrid
    val seenByTab = remember { mutableMapOf<String, MutableSet<String>>() }
    var heroCard by remember { mutableStateOf<SeriesCard?>(null) }
    var heroDetail by remember { mutableStateOf<SeriesDetail?>(null) }
    var heroScore by remember { mutableStateOf("") }
    var heroScoreCount by remember { mutableStateOf(0) }
    val isTv = Store.appContext.packageName.endsWith("nativeapp")

    fun selectHero(card: SeriesCard?) {
        val sameSeries = heroCard?.seriesId == card?.seriesId
        heroCard = card
        heroDetail = card?.let(::heroSummary)
        if (!sameSeries) {
            heroScore = card?.score.orEmpty()
            heroScoreCount = 0
        }
    }

    fun stepHero(dir: Int) {
        if (cards.isEmpty()) return
        val cur = cards.indexOfFirst { it.seriesId == heroCard?.seriesId }.coerceAtLeast(0)
        selectHero(cards[(cur + dir + cards.size) % cards.size])
    }

    LaunchedEffect(heroCard?.seriesId) {
        val card = heroCard
        val id = card?.seriesId
        if (!id.isNullOrEmpty()) UiMemo.homeHeroId = id
        selectHero(card)
        if (id.isNullOrEmpty()) return@LaunchedEffect
        delay(300)
        val page = runInterruptible(Dispatchers.IO) {
            runCatching { Api.reviews(id, 1) }.getOrNull()
        }
        if (heroCard?.seriesId == id) {
            heroScore = page?.score.orEmpty().ifEmpty { card?.score.orEmpty() }
            heroScoreCount = page?.scoreCount ?: 0
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { AppLifecycle.inBackground.value }
            .distinctUntilChanged()
            .collect { background ->
                if (background) {
                    wasBackground = true
                } else if (wasBackground) {
                    wasBackground = false
                    excludeSeenOnNextLoad = false
                    loadMoreNonce = 0
                    requestNonce++
                }
            }
    }

    // 离开推荐页（进详情/播放，或切到别的板块）时把当前已加载的列表存进内存快照。
    // 只有「详情/播放按返回」会在 App.kt 里置 homeReturnKeep=true，从而取出这份快照。
    androidx.compose.runtime.DisposableEffect(tab) {
        onDispose {
            if (cards.isNotEmpty()) {
                UiMemo.saveHomeSnapshot(tab.name, cards, cursor, hasMore)
            }
        }
    }

    LaunchedEffect(tab, requestNonce) {
        val startedAt = System.currentTimeMillis()
        val myGeneration = generation + 1
        generation = myGeneration
        // 仅「从详情/播放按返回」且快照未超过 10 分钟：直接恢复原来的列表和浏览位置。
        val keepReturn = requestNonce == 0 && UiMemo.homeReturnKeep
        UiMemo.homeReturnKeep = false
        // 非返回路径（切 tab/换一批/菜单重进）清掉旧快照；返回但超时由 takeHomeSnapshot 内部判过期。
        if (!keepReturn) UiMemo.clearHomeSnapshots()
        val snapshot = if (keepReturn) UiMemo.takeHomeSnapshot(tab.name) else null
        if (snapshot != null) {
            cards = snapshot.cards
            cursor = snapshot.cursor
            hasMore = snapshot.hasMore
            seenByTab[tab.name] = snapshot.cards.map { it.seriesId }.toMutableSet()
            cursor?.let { seenByTab[tab.name]?.addAll(it.cards.map { c -> c.seriesId }) }
            UiMemo.homeTabName = tab.name
            val focusId = UiMemo.homeHeroId.takeIf { h -> snapshot.cards.any { it.seriesId == h } }
                ?: snapshot.cards.first().seriesId
            selectHero(snapshot.cards.first { it.seriesId == focusId })
            loading = false
            loadingMore = false
            loadMoreError = null
            error = null
            // 等网格把恢复的列表排好后再滚回原位置
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                withFrameNanos { }
                runCatching { grid.scrollToItem(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset) }
            }
            Log.d("FreshHome", "restore snapshot tab=${tab.tabType} cards=${snapshot.cards.size} ageMs=${System.currentTimeMillis() - snapshot.savedAt}")
            FreshHomeBootstrap.markFirstFresh()
            return@LaunchedEffect
        }
        val changedTab = UiMemo.homeTabName != tab.name
        val anchorHeroId = UiMemo.homeHeroId
        val excludeSeen = excludeSeenOnNextLoad
        excludeSeenOnNextLoad = false
        UiMemo.homeTabName = tab.name
        userScrolledDown = false
        cards = emptyList()
        cursor = null
        hasMore = true
        loadMoreError = null
        heroCard = null
        heroDetail = null
        heroScore = ""
        heroScoreCount = 0
        error = null
        loading = true
        loadingMore = false
        if (changedTab) runCatching { grid.requestScrollToItem(0) }

        val primed = FreshHomeBootstrap.take(tab.tabType)
        val first = try {
            if (primed != null) {
                runCatching { primed.await() }.getOrNull()
            } else {
                runInterruptible(Dispatchers.IO) {
                    runCatching { Api.firstPage(tab.tabType, refresh = true, deepen = false) }.getOrNull()
                }
            }
        } finally {
            if (primed != null && !primed.isCompleted) primed.cancel()
        }
        if (generation != myGeneration) return@LaunchedEffect
        if (first == null) {
            loading = false
            loadingMore = false
            error = "首页没加载出来，请检查网络后重试"
            FreshHomeBootstrap.markFirstFresh()
            return@LaunchedEffect
        }

        val seen = if (excludeSeen) {
            seenByTab.getOrPut(tab.name) { mutableSetOf() }
        } else {
            mutableSetOf<String>().also { seenByTab[tab.name] = it }
        }
        // 先把首批（3 张）立即上屏，再一次性并发拉 offset=3/9/15 三路（上游每批 6 张、步长 6），
        // 一轮并发即可凑满两排 14 张以上，不再串行一轮一轮等（实测总耗时≈单批耗时 ~1.3s）。
        cursor = first
        hasMore = first.hasMore
        val candidates0 = first.cards.filter { it.seriesId.isNotBlank() && it.seriesId !in seen }
        val fresh0 = candidates0.filter { seen.add(it.seriesId) }
        val merged0 = fresh0.distinctBy { it.seriesId }
        cards = merged0
        loadingMore = first.hasMore && first.cellId.isNotEmpty() && merged0.size < 14
        var firstCommitted = merged0.isNotEmpty()
        if (firstCommitted) {
            selectHero(merged0.firstOrNull { it.seriesId == anchorHeroId } ?: merged0.first())
            loading = false
            Log.d(
                "FreshHome",
                "first fresh tab=${tab.tabType} cards=${merged0.size} age=${first.dataAgeSec}s " +
                    "elapsed=${System.currentTimeMillis() - startedAt}ms",
            )
            FreshDisplayAudit.log(
                tag = "home-${tab.tabType}",
                responseIds = first.cards.map { it.seriesId },
                displayedIds = merged0.map { it.seriesId },
                ageSec = first.dataAgeSec,
            )
            FreshHomeBootstrap.markFirstFresh()
            warmHomeCovers(merged0, context)
        }

        if (first.hasMore && first.cellId.isNotEmpty() && cards.size < 14 && generation == myGeneration) {
            val baseOff = first.nextOffset.coerceAtLeast(3)
            // 并发 3 路足够凑满 14 张；用 SupervisorJob 子协程保证离开首页（LaunchedEffect 取消）时立即停掉后续解析。
            val genOk: () -> Boolean = { generation == myGeneration }
            val batches = try {
                kotlinx.coroutines.coroutineScope {
                    val offsets = listOf(baseOff, baseOff + 6, baseOff + 12)
                    offsets.map { off ->
                        async {
                            runInterruptible(Dispatchers.IO) {
                                if (!genOk()) return@runInterruptible null
                                runCatching {
                                    Api.feedNext(
                                        tabType = tab.tabType,
                                        cellId = first.cellId,
                                        planId = first.planId,
                                        sessionId = first.sessionId,
                                        offset = off,
                                        seen = seen.toList(),
                                        refresh = true,
                                        cancelChecker = { !genOk() || Thread.currentThread().isInterrupted },
                                    )
                                }.getOrNull()
                            }
                        }
                    }.mapNotNull { it.await() }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            }
            if (generation != myGeneration) return@LaunchedEffect
            val combined = batches.flatMap { it.cards }.distinctBy { it.seriesId }
            val freshMore = combined.filter { it.seriesId.isNotBlank() && seen.add(it.seriesId) }
            if (freshMore.isNotEmpty()) {
                val mergedAll = (cards + freshMore).distinctBy { it.seriesId }
                cards = mergedAll
                warmHomeCovers(mergedAll.take(20), context)
            }
            if (batches.isNotEmpty()) {
                val lastBatch = batches.last()
                cursor = lastBatch
                hasMore = lastBatch.hasMore || currentHasMoreFallback(batches)
            }
        }

        loadingMore = false
        loading = false
        if (firstCommitted && cards.size < 7 && hasMore) {
            loadMoreError = "还有最新内容没加载出来"
        }
        if (!firstCommitted) {
            error = if (cards.isEmpty()) "这一批暂时没有拿到最新内容，请稍后重试" else null
            Log.d("FreshHome", "no fresh content tab=${tab.tabType} elapsed=${System.currentTimeMillis() - startedAt}ms")
            FreshHomeBootstrap.markFirstFresh()
        } else {
            Log.d(
                "FreshHome",
                "fresh batch ready tab=${tab.tabType} cards=${cards.size} " +
                    "elapsed=${System.currentTimeMillis() - startedAt}ms",
            )
        }
    }

    LaunchedEffect(tab, loadMoreNonce) {
        if (loadMoreNonce == 0 || loading || loadingMore || !hasMore || cards.isEmpty()) {
            return@LaunchedEffect
        }
        val page = cursor ?: return@LaunchedEffect
        val myGeneration = generation
        val seen = seenByTab.getOrPut(tab.name) { mutableSetOf() }
        loadingMore = true
        loadMoreError = null
        val next = runInterruptible(Dispatchers.IO) {
            runCatching {
                Api.feedNext(
                    tabType = tab.tabType,
                    cellId = page.cellId,
                    planId = page.planId,
                    sessionId = page.sessionId,
                    offset = page.nextOffset,
                    seen = seen.toList(),
                    refresh = true,
                )
            }.getOrNull()
        }
        if (generation != myGeneration) {
            loadingMore = false
            return@LaunchedEffect
        }
        if (next != null && next.cards.isNotEmpty()) {
            val fresh = next.cards.filter { it.seriesId.isNotBlank() && seen.add(it.seriesId) }
            if (fresh.isNotEmpty()) {
                cards = (cards + fresh).distinctBy { it.seriesId }
            }
            cursor = next
            hasMore = next.hasMore
            if (fresh.isEmpty() && hasMore) loadMoreError = "这一批没有新的作品，可再试一次"
        } else if (next != null) {
            cursor = next
            hasMore = next.hasMore
            if (hasMore) loadMoreError = "这一批没有新的作品，可再试一次"
        } else {
            loadMoreError = "下一批最新内容没加载出来"
        }
        loadingMore = false
    }

    // 只有用户主动往下翻、快翻到最后一批时才补下一批；刚启动绝不自动连环补页。
    LaunchedEffect(tab, grid) {
        snapshotFlow {
            val info = grid.layoutInfo
                Triple(userScrolledDown, info.visibleItemsInfo.lastOrNull()?.index ?: -1, info.totalItemsCount)
        }
            .distinctUntilChanged()
            .collect { (scrolledDown, lastVisible, total) ->
                if (
                    scrolledDown &&
                    total > 0 &&
                    lastVisible >= total - 2 &&
                    !loading &&
                    !loadingMore &&
                    loadMoreError == null &&
                    hasMore &&
                    cards.isNotEmpty()
                ) {
                    loadMoreNonce++
                }
            }
    }

    Column(Modifier.fillMaxSize()) {
        val tabFocus = LocalFocusManager.current
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HomeTab.entries.forEach { item ->
                TvChip(
                    item.label,
                    selected = item == tab,
                    large = isTv,
                    modifier = Modifier
                        .onFocusChanged {
                            if (it.isFocused && item != tab) FreshHomeBootstrap.prime(item.tabType)
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                                tabFocus.moveFocus(FocusDirection.Down)
                                true
                            } else {
                                false
                            }
                        },
                ) {
                    if (item != tab) {
                        UiMemo.homeReturnKeep = false
                        excludeSeenOnNextLoad = false
                        loadMoreNonce = 0
                        tab = item
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            TvChip("换一批", selected = false, large = isTv) {
                UiMemo.homeReturnKeep = false
                excludeSeenOnNextLoad = true
                loadMoreNonce = 0
                requestNonce++
            }
        }

        when {
            loading && cards.isEmpty() -> {
                HomeHeroSkeleton()
                HomeGridSkeleton(grid, Modifier.fillMaxWidth().weight(1f))
            }
            error != null && cards.isEmpty() -> StatusBox(
                loading = false,
                error = error,
                onRetry = {
                    excludeSeenOnNextLoad = false
                    loadMoreNonce = 0
                    requestNonce++
                },
            )
            !loading && cards.isEmpty() -> StatusBox(
                loading = false,
                error = null,
                empty = true,
                emptyText = "这个分类暂时没有最新内容",
                onRetry = {
                    excludeSeenOnNextLoad = false
                    loadMoreNonce = 0
                    requestNonce++
                },
            )
            else -> {
                val heroPos = cards.indexOfFirst { it.seriesId == heroCard?.seriesId }.coerceAtLeast(0)
                HomeHero(
                    card = heroCard,
                    detail = heroDetail,
                    score = heroScore,
                    scoreCount = heroScoreCount,
                    position = heroPos,
                    count = cards.size,
                    showArrows = !isTv,
                    onPrev = { stepHero(-1) },
                    onNext = { stepHero(1) },
                    modifier = Modifier.fillMaxWidth().height(80.dp)
                        .padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
                )
                LazyVerticalGrid(
                    state = grid,
                    columns = GridCells.Fixed(if (isTv) 7 else 5),
                    contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 2.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                                userScrolledDown = true
                            }
                            false
                        },
                ) {
                    items(cards, key = { it.seriesId }) { card ->
                        HomeShelfCard(
                            card = card,
                            onFocus = { selectHero(card) },
                            onClick = { onOpen(card) },
                        )
                    }
                    // 首批只来了 3 张时，后面补齐一排骨架占位卡（与真实卡同高），避免只有 3 张+右侧大片空白断层
                    if (loadingMore && cards.size < (if (isTv) 7 else 5)) {
                        val cols = if (isTv) 7 else 5
                        items((cols - cards.size), key = { "home_skeleton_$it" }) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(0.62f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Panel),
                            )
                        }
                    } else if (loadingMore || loadMoreError != null) {
                        item(
                            key = "home-load-footer",
                            span = { GridItemSpan(maxLineSpan) },
                        ) {
                            HomeLoadFooter(
                                loading = loadingMore,
                                error = loadMoreError,
                                onRetry = {
                                    loadMoreError = null
                                    loadMoreNonce++
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun currentHasMoreFallback(batches: List<FeedPage>): Boolean = batches.any { it.hasMore }

private fun warmHomeCovers(items: List<SeriesCard>, context: android.content.Context) {
    if (items.isEmpty()) return
    (context.applicationContext as? android.app.Application)?.let { app ->
        CoilWarmup.start(app, items)
    }
}

@Composable
private fun HomeShelfCard(
    card: SeriesCard,
    onFocus: () -> Unit,
    onClick: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().onFocusChanged {
            if (it.hasFocus) onFocus()
        },
    ) {
        SeriesCardView(
            card = card,
            modifier = Modifier.fillMaxWidth(),
            showHeat = true,
            metaLine = homeMetaLine(card),
            emphasis = true,
            onClick = onClick,
        )
    }
}

@Composable
private fun HomeLoadFooter(
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LoadingSpinner(size = 22.dp, stroke = 2.5.dp)
                Text("正在加载更多…", color = TextDim, fontSize = 14.sp)
            }
        } else if (error != null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(error, color = Warm, fontSize = 14.sp, lineHeight = 20.sp)
                ListPillButton(
                    text = "重试加载更多",
                    onClick = onRetry,
                    fillColor = PanelHi,
                    contentColor = TextMain,
                    borderColor = Color(0x55FFFFFF),
                    padHeight = null,
                    padFontSize = 14.sp,
                )
            }
        }
    }
}

@Composable
private fun HomeCardSkeleton(modifier: Modifier = Modifier) {
    Column(modifier) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(0.755f)
                .clip(RoundedCornerShape(12.dp))
                .background(Panel),
        )
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth(0.82f).height(16.dp).clip(RoundedCornerShape(6.dp)).background(Panel))
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth(0.52f).height(14.dp).clip(RoundedCornerShape(6.dp)).background(Panel))
    }
}

@Composable
private fun HomeHeroSkeleton() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(80.dp)
            .padding(start = 24.dp, end = 24.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Panel),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(3f / 4f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(CoverPlaceholder),
            )
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.fillMaxWidth(0.48f).height(20.dp).clip(RoundedCornerShape(6.dp)).background(CoverPlaceholder))
                Box(Modifier.fillMaxWidth(0.66f).height(15.dp).clip(RoundedCornerShape(5.dp)).background(CoverPlaceholder))
            }
        }
    }
}

@Composable
private fun HomeGridSkeleton(grid: LazyGridState, modifier: Modifier = Modifier) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    LazyVerticalGrid(
        state = grid,
        columns = GridCells.Fixed(if (isTv) 7 else 5),
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 2.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier,
    ) {
        items(if (isTv) 14 else 10, key = { "home-card-loading-$it" }) {
            HomeCardSkeleton(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun HomeHero(
    card: SeriesCard?,
    detail: SeriesDetail?,
    score: String,
    scoreCount: Int,
    position: Int,
    count: Int,
    showArrows: Boolean = false,
    onPrev: () -> Unit = {},
    onNext: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val title = detail?.title?.takeIf { it.isNotEmpty() } ?: card?.title.orEmpty()
    val hot = detail?.hotScore.orEmpty()
    val epCount = detail?.episodeCount ?: card?.episodeCount ?: 0
    val updateTag = detail?.subTitles?.firstOrNull().orEmpty()
    val cover = card?.cover.orEmpty()

    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Panel),
    ) {
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(3f / 4f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(CoverPlaceholder),
            ) {
                if (cover.isNotEmpty()) {
                    AsyncImage(
                        model = cover,
                        contentDescription = title,
                        modifier = Modifier.matchParentSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        color = TextMain,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${position + 1} / $count",
                        color = TextDim,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 10.dp),
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (score.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                score,
                                color = Star,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            if (scoreCount > 0) {
                                Text(
                                    "${formatCount(scoreCount.toString())}人评分",
                                    color = TextDim,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                    if (hot.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FlameIcon(14.dp)
                            Text(
                                "热度${formatCountPrecise(hot)}",
                                color = Warm,
                                fontSize = 13.sp,
                            )
                        }
                    }
                    if (updateTag.isNotEmpty()) {
                        Text(updateTag, color = TextDim, fontSize = 13.sp, maxLines = 1)
                    } else if (epCount > 0) {
                        Text("全${epCount}集", color = TextDim, fontSize = 13.sp)
                    }
                }
            }
            if (showArrows && count > 1) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HeroArrowButton(-1, "上一部", onPrev)
                    HeroArrowButton(1, "下一部", onNext)
                }
            }
        }
    }
}

@Composable
private fun HeroArrowButton(dir: Int, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(Color(0x99000000))
            .semantics { contentDescription = label }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(22.dp)) {
            val w = size.width
            val h = size.height
            val path = Path().apply {
                if (dir < 0) {
                    moveTo(w * 0.64f, h * 0.20f)
                    lineTo(w * 0.34f, h * 0.50f)
                    lineTo(w * 0.64f, h * 0.80f)
                } else {
                    moveTo(w * 0.36f, h * 0.20f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.36f, h * 0.80f)
                }
            }
            drawPath(
                path,
                color = Color.White,
                style = Stroke(width = w * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}
