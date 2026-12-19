package com.hongguotv.pad

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as rowItems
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

private const val HOME_DISCOVERY_SHELF = "继续发现"
private val HOME_CARD_WIDTH = 176.dp
private val HOME_CARD_HEIGHT = 296.dp
private val HERO_HOT_RE = Regex("\\d+(?:\\.\\d+)?[万亿]?")

fun preferredHomeTab(): HomeTab =
    UiMemo.homeTabName.takeIf { it.isNotEmpty() }
        ?.let { name -> runCatching { HomeTab.valueOf(name) }.getOrNull() }
        ?: HomeTab.Comic

private fun appendShelf(
    shelves: List<FeedShelf>,
    title: String,
    cards: List<SeriesCard>,
): List<FeedShelf> {
    if (cards.isEmpty()) return shelves
    val cleanTitle = title.trim().ifBlank { HOME_DISCOVERY_SHELF }
    val idx = shelves.indexOfFirst { it.title == cleanTitle }
    if (idx < 0) return shelves + FeedShelf(cleanTitle, cards.distinctBy { it.seriesId })
    val merged = (shelves[idx].cards + cards).distinctBy { it.seriesId }
    return shelves.toMutableList().also { it[idx] = shelves[idx].copy(cards = merged) }
}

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
    var tab by remember { mutableStateOf(preferredHomeTab()) }
    var cards by remember { mutableStateOf<List<SeriesCard>>(emptyList()) }
    var shelves by remember { mutableStateOf<List<FeedShelf>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var cursor by remember { mutableStateOf<FeedPage?>(null) }
    var hasMore by remember { mutableStateOf(true) }
    var loadMoreError by remember { mutableStateOf<String?>(null) }
    var loadMoreNonce by remember { mutableStateOf(0) }
    var requestNonce by remember { mutableStateOf(0) }
    var excludeSeenOnNextLoad by remember { mutableStateOf(false) }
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

    LaunchedEffect(tab, requestNonce) {
        val startedAt = System.currentTimeMillis()
        val myGeneration = generation + 1
        generation = myGeneration
        val changedTab = UiMemo.homeTabName != tab.name
        val anchorHeroId = UiMemo.homeHeroId
        val excludeSeen = excludeSeenOnNextLoad
        excludeSeenOnNextLoad = false
        UiMemo.homeTabName = tab.name
        cards = emptyList()
        shelves = emptyList()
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
        var current: FeedPage = first
        var added = 0
        var firstCommitted = false
        var rounds = 0

        while (rounds < 5) {
            if (generation != myGeneration) return@LaunchedEffect
            cursor = current
            hasMore = current.hasMore
            val candidates = current.cards.filter { it.seriesId.isNotBlank() && it.seriesId !in seen }
            if (candidates.isNotEmpty()) {
                val fresh = candidates.filter { seen.add(it.seriesId) }
                if (fresh.isNotEmpty()) {
                    val merged = (cards + fresh).distinctBy { it.seriesId }
                    cards = merged
                    val freshIds = fresh.mapTo(mutableSetOf()) { it.seriesId }
                    val claimed = mutableSetOf<String>()
                    var nextShelves = shelves
                    if (rounds == 0 && current.shelves.isNotEmpty()) {
                        current.shelves.forEach { source ->
                            val groupCards = source.cards.filter {
                                it.seriesId in freshIds && claimed.add(it.seriesId)
                            }
                            if (groupCards.isNotEmpty()) {
                                nextShelves = appendShelf(nextShelves, source.title, groupCards)
                            }
                        }
                    }
                    val remaining = fresh.filter { it.seriesId !in claimed }
                    if (remaining.isNotEmpty()) {
                        nextShelves = appendShelf(nextShelves, HOME_DISCOVERY_SHELF, remaining)
                    }
                    if (nextShelves.isEmpty()) {
                        nextShelves = appendShelf(emptyList(), HOME_DISCOVERY_SHELF, fresh)
                    }
                    shelves = nextShelves
                    cursor = current
                    hasMore = current.hasMore
                    if (!firstCommitted) {
                        firstCommitted = true
                        selectHero(merged.firstOrNull { it.seriesId == anchorHeroId } ?: merged.first())
                        loading = false
                        Log.d(
                            "FreshHome",
                            "first fresh tab=${tab.tabType} cards=${merged.size} age=${current.dataAgeSec}s " +
                                "elapsed=${System.currentTimeMillis() - startedAt}ms",
                        )
                        FreshDisplayAudit.log(
                            tag = "home-${tab.tabType}",
                            responseIds = current.cards.map { it.seriesId },
                            displayedIds = merged.map { it.seriesId },
                            ageSec = current.dataAgeSec,
                        )
                        FreshHomeBootstrap.markFirstFresh()
                    }
                    loadingMore = merged.size < 12 && current.hasMore && current.cellId.isNotEmpty()
                    added += fresh.size
                }
            }
            if (added >= 12 || !current.hasMore || current.cellId.isEmpty()) break

            val next = runInterruptible(Dispatchers.IO) {
                runCatching {
                    Api.feedNext(
                        tabType = tab.tabType,
                        cellId = current.cellId,
                        planId = current.planId,
                        sessionId = current.sessionId,
                        offset = current.nextOffset,
                        seen = seen.toList(),
                        refresh = true,
                    )
                }.getOrNull()
            }
            if (generation != myGeneration) return@LaunchedEffect
            if (next == null || next.cards.isEmpty()) {
                if (next != null) {
                    cursor = current
                    hasMore = next.hasMore
                }
                break
            }
            current = current.copy(
                cards = next.cards,
                sessionId = next.sessionId.ifEmpty { current.sessionId },
                nextOffset = next.nextOffset,
                hasMore = next.hasMore,
                cellId = next.cellId.ifEmpty { current.cellId },
                planId = next.planId.ifEmpty { current.planId },
                dataAgeSec = maxOf(current.dataAgeSec, next.dataAgeSec),
            )
            rounds++
        }

        loadingMore = false
        loading = false
        if (shelves.isEmpty() && cards.isNotEmpty()) {
            shelves = listOf(FeedShelf(HOME_DISCOVERY_SHELF, cards))
        }
        if (firstCommitted && cards.size < 12 && hasMore) {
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
                shelves = appendShelf(shelves, HOME_DISCOVERY_SHELF, fresh)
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
                        excludeSeenOnNextLoad = false
                        loadMoreNonce = 0
                        tab = item
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            TvChip("换一批", selected = false, large = isTv) {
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
                    modifier = Modifier.fillMaxWidth().height(230.dp)
                        .padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
                )
                LazyVerticalGrid(
                    state = grid,
                    columns = GridCells.Fixed(1),
                    contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f),
                ) {
                    gridItemsIndexed(shelves, key = { _, shelf -> shelf.title }) { index, shelf ->
                        Column(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    shelf.title,
                                    color = TextMain,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    "本次返回 ${shelf.cards.size} 部",
                                    color = TextDim,
                                    fontSize = 13.sp,
                                )
                            }
                            LazyRow(
                                contentPadding = PaddingValues(end = 18.dp, top = 4.dp, bottom = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                rowItems(shelf.cards, key = { it.seriesId }) { card ->
                                    HomeShelfCard(
                                        card = card,
                                        onFocus = { selectHero(card) },
                                        onClick = { onOpen(card) },
                                    )
                                }
                                if (index == shelves.lastIndex &&
                                    (hasMore || loadingMore || loadMoreError != null)
                                ) {
                                    item(key = "home-more") {
                                        HomeMoreCard(
                                            loading = loadingMore,
                                            error = loadMoreError,
                                            onClick = {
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
        }
    }
}

@Composable
private fun HomeShelfCard(
    card: SeriesCard,
    onFocus: () -> Unit,
    onClick: () -> Unit,
) {
    var cardFocused by remember { mutableStateOf(false) }
    val focusScale by animateFloatAsState(
        targetValue = if (cardFocused) 1.05f else 1f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "cardFocusScale",
    )
    Box(
        Modifier
            .onFocusChanged {
                cardFocused = it.hasFocus
                if (it.hasFocus) onFocus()
            }
            .graphicsLayer {
                scaleX = focusScale
                scaleY = focusScale
            },
    ) {
        SeriesCardView(
            card = card,
            modifier = Modifier.width(HOME_CARD_WIDTH),
            showHeat = true,
            cardHeight = HOME_CARD_HEIGHT,
            metaLine = homeMetaLine(card),
            emphasis = true,
            onClick = onClick,
        )
    }
}

@Composable
private fun HomeMoreCard(
    loading: Boolean,
    error: String?,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .width(HOME_CARD_WIDTH)
            .height(HOME_CARD_HEIGHT)
            .clip(RoundedCornerShape(14.dp))
            .background(Panel)
            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(14.dp))
            .clickable(enabled = !loading) { onClick() }
            .padding(18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                when {
                    loading -> "加载中…"
                    error != null -> "重试加载更多"
                    else -> "获取更多"
                },
                color = TextMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                error ?: if (loading) "正在获取下一批最新内容" else "继续发现当前分类的最新作品",
                color = TextDim,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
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
            .height(230.dp)
            .padding(start = 24.dp, end = 24.dp, bottom = 12.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Panel),
    ) {
        Row(
            Modifier.fillMaxSize().padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(3f / 4f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CoverPlaceholder),
            )
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(Modifier.fillMaxWidth(0.35f).height(16.dp).clip(RoundedCornerShape(6.dp)).background(CoverPlaceholder))
                Box(Modifier.fillMaxWidth(0.68f).height(34.dp).clip(RoundedCornerShape(8.dp)).background(CoverPlaceholder))
                Box(Modifier.fillMaxWidth(0.82f).height(18.dp).clip(RoundedCornerShape(6.dp)).background(CoverPlaceholder))
                Box(Modifier.fillMaxWidth(0.74f).height(18.dp).clip(RoundedCornerShape(6.dp)).background(CoverPlaceholder))
            }
        }
    }
}

@Composable
private fun HomeGridSkeleton(grid: LazyGridState, modifier: Modifier = Modifier) {
    LazyVerticalGrid(
        state = grid,
        columns = GridCells.Fixed(1),
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier,
    ) {
        items(2, key = { "shelf-loading-$it" }) { shelf ->
            Column(Modifier.fillMaxWidth()) {
                Box(
                    Modifier.width(120.dp).height(22.dp)
                        .clip(RoundedCornerShape(7.dp)).background(Panel),
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    repeat(3) {
                        HomeCardSkeleton(Modifier.width(HOME_CARD_WIDTH))
                    }
                }
            }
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
    val followed = detail?.followedCount.orEmpty()
    val epCount = detail?.episodeCount ?: card?.episodeCount ?: 0
    val updateTag = detail?.subTitles?.firstOrNull().orEmpty()
    val tags = detail?.tags.orEmpty().take(3)
    val intro = detail?.intro.orEmpty()
    val cover = card?.cover.orEmpty()

    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Bg),
    ) {
        if (cover.isNotEmpty()) {
            AsyncImage(
                model = cover,
                contentDescription = null,
                modifier = Modifier.matchParentSize().scale(1.25f),
                contentScale = ContentScale.Crop,
            )
        }
        Box(
            Modifier
                .matchParentSize()
                .background(
                    Brush.horizontalGradient(
                        0f to Color(0xFA0B0A0C),
                        0.45f to Color(0xC60B0A0C),
                        0.78f to Color(0x8C0B0A0C),
                        1f to Color(0x4D0B0A0C),
                    ),
                ),
        )
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(3f / 4f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Panel),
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
                Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Top),
            ) {
                if (tags.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        tags.forEach { tag ->
                            Text(tag, color = TextDim, fontSize = 14.sp)
                        }
                    }
                }
                Text(
                    title,
                    color = TextMain,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (score.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            Text(
                                score,
                                color = Star,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            if (scoreCount > 0) {
                                Text(
                                    "${formatCount(scoreCount.toString())}人评分",
                                    color = TextDim,
                                    fontSize = 14.sp,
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
                                "红果热度值${formatCountPrecise(hot)}",
                                color = Warm,
                                fontSize = 15.sp,
                            )
                        }
                    }
                    if (followed.isNotEmpty()) {
                        Text(
                            "${formatCountPrecise(followed)}人追剧",
                            color = TextDim,
                            fontSize = 15.sp,
                        )
                    }
                    if (updateTag.isNotEmpty()) {
                        Text(updateTag, color = TextDim, fontSize = 15.sp)
                    } else if (epCount > 0) {
                        Text("全${epCount}集", color = TextDim, fontSize = 15.sp)
                    }
                }
                if (intro.isNotEmpty()) {
                    Text(
                        intro,
                        color = Color(0xFFD0D0D4),
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (showArrows && count > 1) {
            Row(
                Modifier.fillMaxWidth().align(Alignment.Center).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeroArrowButton(-1, "上一部", onPrev)
                Spacer(Modifier.weight(1f))
                HeroArrowButton(1, "下一部", onNext)
            }
        }
        Text(
            "${position + 1} / $count",
            color = TextMain,
            fontSize = 13.sp,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 24.dp, bottom = 14.dp)
                .background(Color(0x99000000), RoundedCornerShape(50))
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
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
