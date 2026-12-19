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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun FollowReserveScreen(
    initialMode: Int,
    onOpen: (String) -> Unit,
    onPlay: (String) -> Unit = {},
    onLogin: () -> Unit = {},
) {
    val mode = initialMode
    // 只保留 tab/搜索词；追更和预约卡片每次进入都重新从账号拉取。
    val cards = remember(mode) { mutableStateListOf<SeriesCard>() }
    var loading by remember(mode) { mutableStateOf(true) }
    var error by remember(mode) { mutableStateOf<String?>(null) }
    // 失败后点「重新加载」用：自增一次就重新拉一遍
    var reload by remember(mode) { mutableStateOf(0) }
    // 0 = 第一个 tab（追更的剧 / 已上线），1 = 第二个（更新提醒 / 待上线）
    var tab by remember(mode) { mutableStateOf(if (mode == 0) UiMemo.followTab else UiMemo.reserveTab) }
    var query by remember(mode) { mutableStateOf(if (mode == 0) UiMemo.followQuery else UiMemo.reserveQuery) }
    val scope = rememberCoroutineScope()
    val isTv = Store.appContext.packageName.endsWith("nativeapp")

    LaunchedEffect(mode, reload) {
        cards.clear()
        error = null
        loading = true
        if (!Store.loggedIn) {
            error = if (mode == 0) "追更跟着账号走，请先到「我的」用手机号登录"
            else "预约跟着账号走，请先到「我的」用手机号登录"
            loading = false
            return@LaunchedEffect
        }
        val (result, remoteHistory) = coroutineScope {
            val list = async {
                runInterruptible(Dispatchers.IO) {
                    runCatching { if (mode == 0) Api.followList() else Api.reserveList() }
                }
            }
            val history = async {
                withTimeoutOrNull(10_000L) {
                    runInterruptible(Dispatchers.IO) {
                        runCatching { Api.officialHistory(1) }.getOrNull()
                    }
                }
            }
            list.await() to history.await()
        }
        remoteHistory?.takeIf { it.isNotEmpty() }?.let { Store.mergeHistory(it) }
        result.onSuccess { fresh ->
            cards.clear()
            cards.addAll(fresh)
            error = null
        }
        result.onFailure {
            error = if (mode == 0) "追更列表没加载出来" else "预约列表没加载出来"
        }
        loading = false
    }

    // 追更：未看集数 > 0 的算「有更新」；预约：按 is_online 分两栏
    fun unseen(card: SeriesCard): Int {
        val total = card.episodeCount
        if (total <= 0) return 0
        return (total - Store.progress(card.seriesId)).coerceAtLeast(0)
    }

    // 待上线行直接取消预约（写后校验 Ok 才从列表移除；失败保留）
    fun cancelReserveOne(id: String) {
        scope.launch {
            val ok = runInterruptible(Dispatchers.IO) {
                runCatching { ShelfRepository.toggle(ShelfKind.Reserve, id, false) }.getOrDefault(false)
            }
            if (ok) {
                ReserveUi.onToggled(null, false)
                cards.removeAll { it.seriesId == id }
            }
        }
    }

    val updates = cards.filter { unseen(it) > 0 }
    val online = cards.filter { !it.upcoming }
    // 待上线：按本机记录的预约时间倒序（最近预约的排最前）；无时间记录(旧预约)稳定排在后
    val upcoming = cards.filter { it.upcoming }.sortedByDescending { Store.reserveTimeOf(it.seriesId) }
    val pool = when {
        mode == 0 && tab == 0 -> cards
        mode == 0 -> updates
        tab == 0 -> online
        else -> upcoming
    }
    val shown = if (mode == 1 && query.isNotBlank()) {
        pool.filter { it.title.contains(query.trim(), ignoreCase = true) }
    } else {
        pool
    }

    Column(Modifier.fillMaxSize()) {
        var managing by remember { mutableStateOf(false) }
        var picked by remember { mutableStateOf(setOf<String>()) }
        var busy by remember { mutableStateOf(false) }
        var restoreManageFocus by remember { mutableStateOf(false) }
        val manageFocus = remember { FocusRequester() }
        val selectAllFocus = remember { FocusRequester() }
        LaunchedEffect(managing) {
            if (!isTv) return@LaunchedEffect
            if (managing) {
                runCatching { selectAllFocus.requestFocus() }
            } else if (restoreManageFocus) {
                restoreManageFocus = false
                runCatching { manageFocus.requestFocus() }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 与 PC 一致不显示页面大标题（导航位置由左侧栏高亮表达）
            Spacer(Modifier.weight(1f))
            if (mode == 1 && !isTv) {
                // 预约页带搜索（对齐 Windows：搜索预约的剧）
                BasicTextField(
                    value = query,
                    onValueChange = { query = it; if (mode == 0) UiMemo.followQuery = it else UiMemo.reserveQuery = it },
                    textStyle = TextStyle(color = TextMain, fontSize = 14.sp),
                    cursorBrush = SolidColor(Red),
                    singleLine = true,
                    modifier = Modifier
                        .width(260.dp)
                        .height(36.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(PanelHi)
                        .padding(horizontal = 14.dp),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) Text("搜索预约的剧", color = TextDim, fontSize = 13.sp)
                            inner()
                        }
                    },
                )
            }
        }

        // tab 条：追更（追更的剧 / 更新提醒）；预约（已上线 N / 待上线 N）
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val tabs = if (mode == 0) {
                listOf("追更的剧 ${cards.size}", "更新提醒 ${updates.size}")
            } else {
                listOf("已上线 ${online.size}", "待上线 ${upcoming.size}")
            }
            tabs.forEachIndexed { i, label ->
                val sel = tab == i
                ListPillButton(
                    text = label,
                    onClick = {
                        tab = i
                        if (mode == 0) UiMemo.followTab = i else UiMemo.reserveTab = i
                    },
                    fillColor = if (sel) Red else PanelHi,
                    contentColor = if (sel) Color.White else TextDim,
                    fontWeight = if (sel) FontWeight.Medium else FontWeight.Normal,
                    cornerRadius = 24.dp,
                    padHeight = 30.dp,
                    padPadH = 16.dp,
                    padFontSize = 13.sp,
                    tvPadH = 20.dp,
                )
            }
            Spacer(Modifier.weight(1f))
            if (!managing) {
                if (cards.isNotEmpty()) {
                    ListPillButton(
                        text = "管理",
                        onClick = { managing = true; picked = emptySet() },
                        modifier = Modifier.focusRequester(manageFocus),
                        fillColor = PanelHi,
                        contentColor = TextDim,
                        padHeight = null,
                        padPadH = 16.dp,
                        padPadV = 8.dp,
                        padFontSize = 13.sp,
                        tvPadH = 20.dp,
                    )
                }
            } else {
                ListChip(
                    "全选",
                    selected = picked.size == shown.size && shown.isNotEmpty(),
                    modifier = Modifier.focusRequester(selectAllFocus),
                ) {
                    picked = if (picked.size == shown.size) emptySet() else shown.map { it.seriesId }.toSet()
                }
                ListChip(
                    if (busy) "处理中…" else if (mode == 0) "取消追更 ${picked.size}" else "取消预约 ${picked.size}",
                    selected = picked.isNotEmpty(),
                ) {
                    if (picked.isEmpty() || busy) return@ListChip
                    val ids = picked.toList()
                    busy = true
                    scope.launch {
                        // 逐条取消并**校验结果**（后台已做"写后重拉确认"）；失败的不从列表移除，避免假取消
                        val failed = runInterruptible(Dispatchers.IO) {
                            ids.filter { id ->
                                val ok = runCatching {
                                    if (mode == 0) ShelfRepository.toggle(ShelfKind.Follow, id, false)
                                    else ShelfRepository.toggle(ShelfKind.Reserve, id, false)
                                }.getOrDefault(false)
                                !ok
                            }.toSet()
                        }
                        cards.removeAll { it.seriesId in picked && it.seriesId !in failed }
                        picked = emptySet()
                        busy = false
                        restoreManageFocus = true
                        managing = false
                    }
                }
                ListPillButton(
                    text = "取消",
                    onClick = {
                        restoreManageFocus = true
                        managing = false
                        picked = emptySet()
                    },
                    fillColor = if (isTv) Panel else Color.Transparent,
                    contentColor = TextDim,
                    padHeight = null,
                    padPadH = 12.dp,
                    padPadV = 8.dp,
                    padFontSize = 13.sp,
                    tvPadH = 20.dp,
                )
            }
        }

        when {
            loading -> ListStatusBox(loading = true, error = null)
            // 未登录单独一屏：以前只显示「请先去登录」+「重新加载」，点多少次都还是同一句，
            // 也不给入口 —— 用户以为功能坏了。
            !Store.loggedIn -> Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (mode == 0) "登录后才能同步追更" else "登录后才能同步预约",
                    color = TextMain,
                    fontSize = if (isTv) 20.sp else 16.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(if (isTv) 12.dp else 8.dp))
                Text(
                    if (Store.appContext.packageName.endsWith("nativeapp"))
                        "在「我的」用手机扫码配对，或直接在这里登录"
                    else "在「我的」用手机号登录，或直接在这里登录",
                    color = TextDim,
                    fontSize = if (isTv) 15.sp else 13.sp,
                )
                Spacer(Modifier.height(if (isTv) 24.dp else 16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ListPillButton(
                        text = "去登录",
                        onClick = onLogin,
                        fillColor = Color(0x14FF4D4F),
                        contentColor = Red,
                        borderColor = Color(0x80FF4D4F),
                        fontWeight = FontWeight.Medium,
                        padHeight = null,
                        padPadH = 16.dp,
                        padPadV = 9.dp,
                        padFontSize = 13.sp,
                        tvPadH = 26.dp,
                    )
                }
            }
            shown.isEmpty() && error != null -> ListStatusBox(
                loading = false,
                error = error,
                retryText = "重新加载",
                onRetry = { loading = true; reload++ },
            )
            shown.isEmpty() -> ListStatusBox(
                loading = false,
                error = if (cards.isEmpty()) error else null,
                empty = true,
                emptyText = when {
                    mode == 0 && tab == 1 -> "追的剧有新集数时会出现在这里"
                    mode == 0 -> "在剧集详情页点「追更」，这部剧更新时会出现在这里"
                    tab == 1 -> "在待上线的剧详情页点「预约」，上线前后都会出现在这里"
                    else -> "预约的剧上线后会出现在这里"
                },
            )
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                state = UiMemo.followList,
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                listItems(shown, key = { it.seriesId + it.title }) { card ->
                    // 管理态：整行变成可选的条目（不显示播放/详情，避免误点）
                    if (managing) {
                        val sel = card.seriesId in picked
                        var rowFocused by remember(card.seriesId) { mutableStateOf(false) }
                        val rowShape = RoundedCornerShape(12.dp)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .onFocusChanged { rowFocused = it.isFocused }
                                .clip(rowShape)
                                .background(if (sel) Color(0x33FF3B47) else Panel)
                                .then(
                                    if (isTv && rowFocused) {
                                        Modifier.border(2.dp, Color.White, rowShape)
                                    } else {
                                        Modifier
                                    },
                                )
                                .clickable {
                                    picked = if (sel) picked - card.seriesId else picked + card.seriesId
                                }
                                .padding(
                                    horizontal = if (isTv) 18.dp else 16.dp,
                                    vertical = if (isTv) 12.dp else 10.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 封面必须留着：只看标题很难判断是哪部剧（同一部剧常有多个季/合集）
                            Box(
                                Modifier
                                    .width(if (isTv) 56.dp else 48.dp)
                                    .aspectRatio(0.72f)
                                    .clip(RoundedCornerShape(6.dp))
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
                            Text(
                                card.title,
                                color = TextMain,
                                fontSize = if (isTv) 18.sp else 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (sel) "已选" else "选择",
                                color = if (sel) Red else TextDim,
                                fontSize = if (isTv) 16.sp else 12.sp,
                            )
                        }
                        return@listItems
                    }
                    val total = card.episodeCount
                    val seen = Store.progress(card.seriesId)
                    val left = if (unseen(card) > 0) unseen(card) else 0
                    // 第一行：共 N 集 · 连载中/已完结；第二行：看到 X/Y 集 或 N 集未看
                    val line1 = listOfNotNull(
                        total.takeIf { it > 0 }?.let { "共 $it 集" },
                        if (mode == 0) (if (card.upcoming) "连载中" else "已完结") else null,
                        // playText 本身已经带单位（热度/播放），这里不再拼后缀
                    card.playText.takeIf { mode == 1 && it.isNotBlank() },
                    ).joinToString(" · ").ifBlank {
                        // 待上线的剧没有集数也没有播放量，至少给一句状态，别让行里空着
                        if (mode == 1 && card.upcoming) "待上线 · 可预约" else null
                    }
                    val line2 = when {
                        mode == 1 -> card.tags.take(2).joinToString(" · ").ifBlank { null }
                        total <= 0 -> null
                        seen <= 0 -> "还没开始看"
                        left > 0 -> "看到 $seen / $total 集 · $left 集未看"
                        else -> "看到 $seen / $total 集 · 已追平"
                    }
                    LibraryRow(
                        card = card,
                        line1 = line1,
                        line2 = line2,
                        // 已上线才给播放；待上线只能进详情预约
                        playable = mode == 0 || !card.upcoming,
                        onPlay = { onPlay(card.seriesId) },
                        onDetail = { onOpen(card.seriesId) },
                        reserveState = card.reserved ||
                            (!Store.loggedIn && Store.contains(Store.KEY_RESERVE, card.seriesId)),
                        onToggleReserve = if (mode == 1 && card.upcoming) ({ cancelReserveOne(card.seriesId) }) else null,
                    )
                }
            }
        }
    }
}

/**
 * 追更 / 预约的列表行：封面 + 标题 + 两行说明 + 右侧「播放 / 详情」。
 * 版式对齐 Windows 版（右边两个独立按钮，TV 上各自可聚焦）。
 */
@Composable
internal fun LibraryRow(
    card: SeriesCard,
    line1: String?,
    line2: String?,
    playable: Boolean,
    onPlay: () -> Unit,
    onDetail: () -> Unit,
    reserveState: Boolean = false,
    onToggleReserve: (() -> Unit)? = null,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Panel)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(if (isTv) 120.dp else 88.dp)
                .aspectRatio(0.72f)
                .clip(RoundedCornerShape(6.dp))
                .background(CoverPlaceholder),
        ) {
            AsyncImage(
                model = card.cover,
                contentDescription = card.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                card.title,
                color = TextMain,
                fontSize = if (isTv) 21.sp else 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!line1.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(line1, color = TextDim, fontSize = if (isTv) 15.sp else 12.sp, maxLines = 1)
            }
            if (!line2.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(line2, color = TextDim, fontSize = if (isTv) 15.sp else 12.sp, maxLines = 1)
            }
        }
        Spacer(Modifier.width(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (playable) {
                ListPillButton(
                    text = "播放",
                    onClick = onPlay,
                    fillColor = Red,
                    contentColor = Color.White,
                    fontWeight = FontWeight.Medium,
                    padHeight = 32.dp,
                    padPadH = 18.dp,
                    padFontSize = 13.sp,
                    tvPadH = 24.dp,
                )
            } else if (onToggleReserve != null) {
                // 待上线：显示预约状态，可直接取消（依写后校验结果回滚/移除）
                ListPillButton(
                    text = if (reserveState) "已预约（取消）" else "预约",
                    onClick = { onToggleReserve() },
                    fillColor = if (reserveState) Color(0x14FFFFFF) else Red,
                    contentColor = if (reserveState) Color(0xE6FFFFFF) else Color.White,
                    borderColor = if (reserveState && isTv) Color(0x33FFFFFF) else null,
                    fontWeight = FontWeight.Medium,
                    padHeight = 32.dp,
                    padPadH = 18.dp,
                    padFontSize = 13.sp,
                    tvPadH = 24.dp,
                )
            }
            ListPillButton(
                text = "详情",
                onClick = onDetail,
                fillColor = Color(0x14FFFFFF),
                contentColor = Color(0xE6FFFFFF),
                borderColor = Color(0x33FFFFFF),
                padHeight = 32.dp,
                padPadH = 18.dp,
                padFontSize = 13.sp,
                tvPadH = 24.dp,
            )
        }
    }
}

/** 预约页的分组标题。 */
@Composable
internal fun GroupTitle(text: String, color: Color) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    Text(
        text,
        color = color,
        fontSize = if (isTv) 16.sp else 14.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
    )
}

// ---------------- 账号 / 设置 / 登录 / 演职员 ----------------
