package com.hongguotv.pad

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.lazy.itemsIndexed as listItemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

@Composable
fun RecordsScreen(
    initialTab: Int,
    onOpen: (String) -> Unit,
    onPlay: (seriesId: String, index: Int, startMs: Long) -> Unit,
) {
    // 独立「历史」页（点赞、追更已取消；收藏为左侧独立入口）
    var filter by remember { mutableStateOf(UiMemo.recordsFilter) }

    Column(Modifier.fillMaxSize()) {
        HistoryTab(filter, setFilter = { filter = it; UiMemo.recordsFilter = it }, onPlay = onPlay, onOpen = onOpen)
    }
}

private class HistPageMsg(val items: List<JSONObject>, val isLast: Boolean)
private class HistLegacyMsg(val items: List<JSONObject>)

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun HistoryTab(filter: Int, setFilter: (Int) -> Unit, onPlay: (String, Int, Long) -> Unit, onOpen: (String) -> Unit) {
    // 不预显任何旧数据：rows 置空、先转圈；等最新官方第1页(+桶) merge 出结果再显示。
    val rows = remember { mutableStateListOf<JSONObject>() }
    var loading by remember { mutableStateOf(true) }
    var syncFailed by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(reload) {
        // 转圈等最新数据；绝不预填/预显示 Store.history() 旧数据
        loading = true
        rows.clear()
        if (!Store.loggedIn) {
            // 未登录没有云端，只显示本机历史（不存在"旧云端快照"问题）
            rows.addAll(Store.history())
            loading = false
            return@LaunchedEffect
        }
        // 分页增量：官方第1页到 → 立即显示可操作；后续页原地追加；自建桶并行合并。
        // 只展示本次请求新拿到的官方页 + 自建桶（HistoryStore.mergeTransient 纯内存合并），
        // 不混入本地 1500 条旧历史，也不在主流程里反复把 1500 条历史写进 SharedPreferences。
        val channel = kotlinx.coroutines.channels.Channel<Any>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        // 官方第1页与自建桶各自独立并发回传：官方首屏一到立即显示，绝不卡在等 1500 条自建桶下载
        launch {
            val producerScope = this
            val legacyJob = launch {
                val legacy = runInterruptible(Dispatchers.IO) {
                    runCatching { Api.historyLegacy() }.getOrDefault(emptyList())
                }
                channel.trySend(HistLegacyMsg(legacy))
            }
            // 首屏先拉官方第 1 页（约 494 条最新，上游最小页就是这么大）+ 自建桶，1 秒内出首屏；
            // 第 2、3 页旧历史等首屏显示出来、用户不忙时后台再补，不让两包 460KB JSON 卡住首屏。
            runInterruptible(Dispatchers.IO) {
                runCatching {
                    Api.officialHistoryIncremental(1) { items, _ ->
                        channel.trySend(HistPageMsg(items, false))
                    }
                }
            }
            // 自建桶最多再宽限 1.5 秒合并，否则先用已到的官方页显示（不让桶拖死历史首屏）
            kotlinx.coroutines.withTimeoutOrNull(1_500L) { legacyJob.join() }
            channel.close()
        }
        val acc = ArrayList<JSONObject>()
        var legacyItems: List<JSONObject> = emptyList()
        var anyReal = false
        while (true) {
            val msg = channel.receiveCatching().getOrNull() ?: break
            when (msg) {
                is HistPageMsg -> acc.addAll(msg.items)
                is HistLegacyMsg -> legacyItems = msg.items
            }
            val merged = HistoryStore.mergeTransient(acc + legacyItems)
            if (merged.isNotEmpty()) anyReal = true
            // 首次有数据一次性铺（=最新官方第1页+桶的合并结果）；之后原地对齐追加，不 clear/不重建
            if (rows.isEmpty()) {
                rows.addAll(merged)
                warmCovers(merged.take(30).mapNotNull { r -> cardFromHistory(r) })
                loading = false
            } else {
                rows.diffUpdate(merged) { it.optString("seriesId") }
            }
        }
        // 本地落盘放后台统一做一次（把本次新数据合进本地进度缓存，供详情页续播判断），不阻塞显示
        if (acc.isNotEmpty() || legacyItems.isNotEmpty()) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runCatching { App.state.mergeHistory(acc + legacyItems) }
            }
        }
        // 失败/中断：保留已显示的真实页；只有确实一条没拿到才标记失败态
        syncFailed = !anyReal
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        // 筛选行：全部 / 未看完 / 已看完 + 搜索 + 清空 + 管理（多选删除）
        var managing by remember { mutableStateOf(false) }
        var picked by remember { mutableStateOf(setOf<String>()) }
        var search by remember { mutableStateOf(UiMemo.recordsSearch) }
        var confirmClear by remember { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("全部", "未看完", "已看完").forEachIndexed { i, label ->
                TvChip(label, selected = filter == i) { setFilter(i) }
            }
            Spacer(Modifier.weight(1f))
            // 搜索看过的剧（与 PC 历史页同一项；收藏/点赞 tab 不显示）
            // 仅 TV 版去掉（用户要求）；Pad/触屏保留
            if (!Store.appContext.packageName.endsWith("nativeapp")) {
                BasicTextField(
                    value = search,
                    onValueChange = { search = it; UiMemo.recordsSearch = it },
                    textStyle = TextStyle(color = TextMain, fontSize = 14.sp),
                    cursorBrush = SolidColor(Red),
                    singleLine = true,
                    modifier = Modifier
                        .width(220.dp)
                        .height(36.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(PanelHi)
                        .padding(horizontal = 14.dp),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                            if (search.isEmpty()) Text("搜索看过的剧", color = TextDim, fontSize = 13.sp)
                            inner()
                        }
                    },
                )
                Spacer(Modifier.width(8.dp))
            }
            if (!managing && !confirmClear) {
                // 一键清空保留，但必须二次确认（与 PC 同语义）
                Text(
                    "清空",
                    color = TextDim,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(17.dp))
                        .clickable { confirmClear = true }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            if (confirmClear) {
                Text(
                    "确认清空",
                    color = Red,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(17.dp))
                        .background(Red.copy(alpha = 0.12f))
                        .clickable {
                            confirmClear = false
                            val ids = rows.map { it.optString("seriesId") }
                            rows.clear()
                            Store.clearHistory()
                            if (Store.loggedIn) {
                                scope.launch {
                                    runInterruptible(Dispatchers.IO) {
                                        runCatching { Api.deleteOfficialHistory(ids) }
                                        runCatching { HistoryApi.delete(ids) }
                                    }
                                }
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "取消",
                    color = TextDim,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(17.dp))
                        .clickable { confirmClear = false }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            if (!managing && !confirmClear) {
                Text(
                    "管理",
                    color = TextDim,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(17.dp))
                        .background(PanelHi)
                        .clickable { managing = true; picked = emptySet() }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            } else {
                TvChip("全选", selected = picked.size == rows.size) {
                    picked = if (picked.size == rows.size) emptySet() else rows.map { it.optString("seriesId") }.toSet()
                }
                TvChip("删除 ${picked.size}", selected = picked.isNotEmpty()) {
                    if (picked.isEmpty()) return@TvChip
                    picked.forEach { Store.removeHistory(it) }
                    rows.removeAll { it.optString("seriesId") in picked }
                    // 云端也要删，而且是**两份都删**：
                    // 自建桶（/api/history）+ 官方账号（read_history/update 的 is_delete）。
                    // 只删前者的话，下次同步官方又返回，用户眼里就是"删了又回来"。
                    if (Store.loggedIn) {
                        val ids = picked.toList()
                        scope.launch {
                            runInterruptible(Dispatchers.IO) {
                                runCatching { Api.deleteOfficialHistory(ids) }
                                runCatching { HistoryApi.delete(ids) }
                            }
                        }
                    }
                    picked = emptySet()
                    managing = false
                }
                Text(
                    "取消",
                    color = TextDim,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(17.dp))
                        .clickable { managing = false; picked = emptySet() }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
        val visible = rows.filter { r ->
            val ep = r.optInt("episode", 1)
            val total = r.optInt("total", 0)
            val matchSearch = search.isBlank() ||
                r.optString("title").contains(search.trim(), ignoreCase = true)
            matchSearch && when (filter) {
                1 -> total <= 0 || ep < total
                2 -> total > 0 && ep >= total
                else -> true
            }
        }
        when {
            loading -> StatusBox(loading = true, error = null)
            visible.isEmpty() && syncFailed -> StatusBox(loading = false, error = "历史没加载出来（网络问题）", onRetry = { reload++ })
            visible.isEmpty() -> StatusBox(loading = false, error = null, empty = true, emptyText = if (search.isNotBlank()) "没有匹配的记录" else "看过的剧会出现在这里")
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                state = UiMemo.historyList,
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                listItems(visible, key = { it.optString("seriesId") }) { row ->
                    val card = cardFromHistory(row)
                    if (card != null) {
                        val sel = card.seriesId in picked
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .then(
                                    if (sel) Modifier.border(2.dp, Red, RoundedCornerShape(12.dp))
                                    else Modifier,
                                ),
                        ) {
                            HistoryRow(card, row, allowDetail = !managing, onOpen = { onOpen(card.seriesId) }) {
                                if (managing) {
                                    picked = if (sel) picked - card.seriesId else picked + card.seriesId
                                } else {
                                    // 带上云端的集内秒数：在别的端（Windows/官方 App）
                                    // 看到一半，回电视点历史能接着播，而不是从 0 秒重来
                                    onPlay(
                                        card.seriesId,
                                        row.optInt("episode", 1),
                                        row.optLong("positionMs", 0L),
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

@Composable
internal fun HistoryRow(card: SeriesCard, row: JSONObject, allowDetail: Boolean = true, onOpen: () -> Unit, onPlay: () -> Unit) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Panel)
            // TV：整行不做焦点目标（否则行内「详情/继续播放」按钮遥控器选不中）；Pad 触摸仍可整行点播
            .then(if (isTv) Modifier else Modifier.clickable { onPlay() })
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(if (isTv) 120.dp else 88.dp)
                .aspectRatio(3f / 4f)
                .clip(RoundedCornerShape(8.dp))
                .background(CoverPlaceholder),
        ) {
            AsyncImage(
                model = card.cover,
                contentDescription = card.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                card.title,
                color = TextMain,
                fontSize = if (isTv) 21.sp else 16.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            val total = row.optInt("total", 0)
            // PC 同款：进度是**红色淡底徽标**（bg-primary/10 + text-primary），
            // 不是普通灰字——历史页一眼扫过去，进度应该是最跳的信息。
            Box(
                Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(Red.copy(alpha = 0.10f))
                    .padding(horizontal = if (isTv) 10.dp else 6.dp, vertical = if (isTv) 4.dp else 2.dp),
            ) {
                Text(
                    if (total > 0) "看到第 ${row.optInt("episode", 1)} 集 / 共 $total 集"
                    else "看到第 ${row.optInt("episode", 1)} 集",
                    color = Red,
                    fontSize = if (isTv) 15.sp else 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        // 遥控器可聚焦的「详情」入口（打开本剧 DetailScreen）；与「继续播放」并存。批量管理模式隐藏避免误触
        if (allowDetail) {
            OutlinePill("详情") { onOpen() }
            Spacer(Modifier.width(8.dp))
        }
        OutlinePill("继续播放") { onPlay() }
    }
}

internal fun cardFromHistory(row: JSONObject): SeriesCard? {
    val id = row.optString("seriesId")
    val title = row.optString("title")
    if (id.isEmpty() || title.isEmpty()) return null
    return SeriesCard(
        seriesId = id,
        title = title,
        cover = Api.imgProxy(row.optString("cover")),
        episodeCount = row.optInt("total"),
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun FavoriteScreen(onOpen: (String) -> Unit, onLogin: () -> Unit = {}) {
    val cards = remember { mutableStateListOf<SeriesCard>() }
    val requestGeneration = remember { AtomicLong(0L) }
    var loading by remember { mutableStateOf(true) }
    var syncing by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var cloudFailed by remember { mutableStateOf(false) }
    var managing by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<String>()) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(reload) {
        val generation = requestGeneration.incrementAndGet()
        syncing = true
        loading = true
        cards.clear()
        cloudFailed = false
        picked = emptySet()
        managing = false
        try {
            if (!Store.loggedIn) {
                loading = false
                syncing = false
                return@LaunchedEffect
            }
            // 账号凭证保鲜交给 MainActivity.onResume 后台做，进收藏页不再先串行等一次配对网关请求
            val fresh = runInterruptible(Dispatchers.IO) {
                runCatching {
                    Api.cloudShelf { batchCards ->
                        if (requestGeneration.get() != generation) return@cloudShelf
                        val existing = cards.map { it.seriesId }.toSet()
                        val toAdd = batchCards.filter { it.seriesId !in existing }
                        if (toAdd.isNotEmpty()) {
                            cards.addAll(toAdd)
                            warmCovers(toAdd)
                        }
                        loading = false
                    }
                }.getOrNull()
            }
            if (requestGeneration.get() != generation) return@LaunchedEffect
            if (fresh == null) {
                if (cards.isEmpty()) cloudFailed = true
            } else {
                // 最终按服务器返回的收藏时间顺序完整对齐（增量阶段先出顺序稍后对齐，避免整页清空闪烁）
                val byId = fresh.associateBy { it.seriesId }
                val existingOrder = cards.map { it.seriesId }.toList()
                val ordered = (existingOrder.filter { it in byId } + fresh.map { it.seriesId }.filter { it !in existingOrder.toSet() })
                    .distinct()
                    .mapNotNull { byId[it] }
                val sameOrder = cards.map { it.seriesId } == ordered.map { it.seriesId }
                cards.retainAll { it.seriesId in byId.keys }
                if (sameOrder && cards.size == ordered.size) {
                    for (i in ordered.indices) {
                        if (cards[i] != ordered[i]) cards[i] = ordered[i]
                    }
                    warmCovers(fresh)
                    Store.replaceCards(Store.KEY_FAVORITE, fresh)
                    return@LaunchedEffect
                }
                cards.clear()
                cards.addAll(ordered)
                warmCovers(fresh)
                Store.replaceCards(Store.KEY_FAVORITE, fresh)
            }
        } finally {
            if (requestGeneration.get() == generation) {
                loading = false
                syncing = false
            }
        }
    }

    fun restart() {
        if (loading || syncing || busy) return
        requestGeneration.incrementAndGet()
        reload++
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("收藏", color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 6.dp))
            Spacer(Modifier.weight(1f))
            if (!managing && cards.isNotEmpty() && Store.loggedIn) {
                OutlinePill("管理", enabled = !loading && !syncing) { managing = true; picked = emptySet() }
            }
            if (managing) {
                OutlinePill("全选", enabled = !busy) {
                    picked = if (picked.size == cards.size) emptySet() else cards.map { it.seriesId }.toSet()
                }
                OutlinePill("取消收藏 ${picked.size}", enabled = picked.isNotEmpty() && !busy) {
                    val ids = picked.toList()
                    busy = true
                    scope.launch {
                        val failed = runInterruptible(Dispatchers.IO) {
                            ids.filter { id -> !runCatching { Api.collectSeries(id, false) }.getOrDefault(false) }.toSet()
                        }
                        cards.removeAll { it.seriesId in ids && it.seriesId !in failed }
                        Store.replaceCards(Store.KEY_FAVORITE, cards.toList())
                        picked = emptySet()
                        busy = false
                        managing = false
                    }
                }
                OutlinePill("返回", enabled = !busy) { managing = false; picked = emptySet() }
            }
            OutlinePill(if (syncing) "刷新中…" else "刷新云端", enabled = !loading && !syncing && !busy && Store.loggedIn) { restart() }
        }
        when {
            !Store.loggedIn -> Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("登录后才能同步云端收藏", color = TextMain, fontSize = 20.sp)
                Spacer(Modifier.height(12.dp))
                OutlinePill("去登录") { onLogin() }
            }
            loading -> StatusBox(loading = true, error = null)
            cloudFailed -> StatusBox(loading = false, error = "收藏没加载出来（网络问题）", onRetry = { restart() })
            cards.isEmpty() -> StatusBox(loading = false, error = null, empty = true, emptyText = "还没有收藏，在详情页点「收藏」就会出现在这里")
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(6),
                state = UiMemo.shelfGrid,
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                gridItems(cards, key = { it.seriesId }) { card ->
                    val sel = card.seriesId in picked
                    Box(
                        Modifier.fillMaxWidth().then(
                            if (managing && sel) Modifier.border(2.dp, Red, RoundedCornerShape(10.dp)) else Modifier
                        ),
                    ) {
                        SeriesCardView(
                            card = card.copy(cover = Api.imgProxy(card.cover)),
                            onClick = {
                                if (managing) {
                                    picked = if (sel) picked - card.seriesId else picked + card.seriesId
                                } else onOpen(card.seriesId)
                            },
                        )
                    }
                }
            }
        }
    }
}
