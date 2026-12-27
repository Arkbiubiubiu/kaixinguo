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

@Composable
fun ReserveScreen(onOpen: (String) -> Unit, onPlay: (String) -> Unit = {}, onLogin: () -> Unit = {}) {
    val cards = remember { mutableStateListOf<SeriesCard>() }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    var tab by remember { mutableStateOf(UiMemo.reserveTab) }
    var query by remember { mutableStateOf(UiMemo.reserveQuery) }
    val scope = rememberCoroutineScope()
    val isTv = Store.appContext.packageName.endsWith("nativeapp")

    LaunchedEffect(reload) {
        cards.clear()
        error = null
        loading = true
        if (!Store.loggedIn) {
            error = "预约跟着账号走，请先到「我的」登录"
            loading = false
            return@LaunchedEffect
        }
        runInterruptible(Dispatchers.IO) { runCatching { Api.reserveList() } }
            .onSuccess { fresh -> cards.addAll(fresh); warmCovers(fresh) }
            .onFailure { error = "预约列表没加载出来" }
        loading = false
    }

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

    val online = cards.filter { !it.upcoming }
    val upcoming = cards.filter { it.upcoming }.sortedByDescending { Store.reserveTimeOf(it.seriesId) }
    val pool = if (tab == 0) online else upcoming
    val shown = if (query.isNotBlank()) pool.filter { it.title.contains(query.trim(), ignoreCase = true) } else pool

    Column(Modifier.fillMaxSize()) {
        var managing by remember { mutableStateOf(false) }
        var picked by remember { mutableStateOf(setOf<String>()) }
        var busy by remember { mutableStateOf(false) }
        var restoreManageFocus by remember { mutableStateOf(false) }
        val manageFocus = remember { FocusRequester() }
        val selectAllFocus = remember { FocusRequester() }
        LaunchedEffect(managing) {
            if (!isTv) return@LaunchedEffect
            if (managing) runCatching { selectAllFocus.requestFocus() }
            else if (restoreManageFocus) {
                restoreManageFocus = false
                runCatching { manageFocus.requestFocus() }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.weight(1f))
            if (!isTv) {
                BasicTextField(
                    value = query,
                    onValueChange = { query = it; UiMemo.reserveQuery = it },
                    textStyle = TextStyle(color = TextMain, fontSize = 14.sp),
                    cursorBrush = SolidColor(Red),
                    singleLine = true,
                    modifier = Modifier.width(260.dp).height(36.dp)
                        .clip(RoundedCornerShape(18.dp)).background(PanelHi).padding(horizontal = 14.dp),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) Text("搜索预约的剧", color = TextDim, fontSize = 13.sp)
                            inner()
                        }
                    },
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("已上线 ${online.size}", "待上线 ${upcoming.size}").forEachIndexed { i, label ->
                val sel = tab == i
                ListPillButton(
                    text = label,
                    onClick = { tab = i; UiMemo.reserveTab = i },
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
                ListChip("全选", selected = picked.size == shown.size && shown.isNotEmpty(), modifier = Modifier.focusRequester(selectAllFocus)) {
                    picked = if (picked.size == shown.size) emptySet() else shown.map { it.seriesId }.toSet()
                }
                ListChip(if (busy) "处理中…" else "取消预约 ${picked.size}", selected = picked.isNotEmpty()) {
                    if (picked.isEmpty() || busy) return@ListChip
                    val ids = picked.toList()
                    busy = true
                    scope.launch {
                        val failed = runInterruptible(Dispatchers.IO) {
                            ids.filter { id -> !runCatching { ShelfRepository.toggle(ShelfKind.Reserve, id, false) }.getOrDefault(false) }.toSet()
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
                    onClick = { restoreManageFocus = true; managing = false; picked = emptySet() },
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
            !Store.loggedIn -> Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("登录后才能同步预约", color = TextMain, fontSize = if (isTv) 20.sp else 16.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(if (isTv) 24.dp else 16.dp))
                ListPillButton(text = "去登录", onClick = onLogin, fillColor = Color(0x14FF4D4F), contentColor = Red)
            }
            shown.isEmpty() && error != null -> ListStatusBox(loading = false, error = error, retryText = "重新加载", onRetry = { loading = true; reload++ })
            shown.isEmpty() -> ListStatusBox(
                loading = false,
                error = if (cards.isEmpty()) error else null,
                empty = true,
                emptyText = if (tab == 1) "在待上线的剧详情页点「预约」，上线前后都会出现在这里" else "预约的剧上线后会出现在这里",
            )
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                state = UiMemo.reserveList,
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                listItems(shown, key = { it.seriesId + it.title }) { card ->
                    if (managing) {
                        val sel = card.seriesId in picked
                        var rowFocused by remember(card.seriesId) { mutableStateOf(false) }
                        val rowShape = RoundedCornerShape(12.dp)
                        Row(
                            Modifier.fillMaxWidth()
                                .onFocusChanged { rowFocused = it.isFocused }
                                .clip(rowShape)
                                .background(if (sel) Color(0x33FF3B47) else Panel)
                                .then(if (isTv && rowFocused) Modifier.border(2.dp, Color.White, rowShape) else Modifier)
                                .clickable { picked = if (sel) picked - card.seriesId else picked + card.seriesId }
                                .padding(horizontal = if (isTv) 18.dp else 16.dp, vertical = if (isTv) 12.dp else 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.width(if (isTv) 56.dp else 48.dp).aspectRatio(0.72f).clip(RoundedCornerShape(6.dp)).background(CoverPlaceholder)) {
                                AsyncImage(model = card.cover, contentDescription = card.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            }
                            Spacer(Modifier.width(14.dp))
                            Text(card.title, color = TextMain, fontSize = if (isTv) 18.sp else 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(if (sel) "已选" else "选择", color = if (sel) Red else TextDim, fontSize = if (isTv) 16.sp else 12.sp)
                        }
                        return@listItems
                    }
                    val line1 = listOfNotNull(
                        card.episodeCount.takeIf { it > 0 }?.let { "共 $it 集" },
                        card.playText.takeIf { it.isNotBlank() },
                    ).joinToString(" · ").ifBlank { if (card.upcoming) "待上线 · 可预约" else null }
                    LibraryRow(
                        card = card,
                        line1 = line1,
                        line2 = card.tags.take(2).joinToString(" · ").ifBlank { null },
                        playable = !card.upcoming,
                        onPlay = { onPlay(card.seriesId) },
                        onDetail = { onOpen(card.seriesId) },
                        reserveState = card.reserved || (!Store.loggedIn && Store.contains(Store.KEY_RESERVE, card.seriesId)),
                        onToggleReserve = if (card.upcoming) ({ cancelReserveOne(card.seriesId) }) else null,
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
    Text(text, color = color, fontSize = if (isTv) 16.sp else 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
}
