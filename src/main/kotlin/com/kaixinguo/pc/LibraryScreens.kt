@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.kaixinguo.pc

import androidx.compose.ui.graphics.toArgb

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.hongguotv.pad.ShelfKind
import com.hongguotv.pad.ShelfRepository
import com.hongguotv.pad.Api
import com.hongguotv.pad.App
import com.hongguotv.pad.FeedPage
import com.hongguotv.pad.FilterRow
import com.hongguotv.pad.HistoryApi
import com.hongguotv.pad.HistoryRepository
import com.hongguotv.pad.HistoryShadow
import com.hongguotv.pad.Log
import com.hongguotv.pad.RankTabsel
import com.hongguotv.pad.SeriesCard
import com.hongguotv.pad.SeriesDetail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

private class HistPageMsg(val items: List<JSONObject>)
private class HistLegacyMsg(val items: List<JSONObject>)

@Composable
internal fun HistoryPage(onOpen: (String) -> Unit, onPlay: (String, Int, Long) -> Unit) {
    var rows by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    val cloudRows = remember { androidx.compose.runtime.mutableStateListOf<JSONObject>() }
    var syncing by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(PageMemo.historySearch) }
    var filter by remember { mutableStateOf(PageMemo.historyFilter) }
    var confirmClear by remember { mutableStateOf(false) }
    var manageOpen by remember { mutableStateOf(false) }
    // 与安卓历史页对齐的三个 tab：历史 / 收藏 / 点赞（收藏、点赞复用海报墙）
    var tab by remember { mutableStateOf(PageMemo.historyTab) }

    fun reload() {
        rows = PcStore.history()
    }
    LaunchedEffect(Unit, PcStore.loggedIn) {
        syncing = true
        if (!PcStore.loggedIn) {
            // 未登录只有本机历史；解析放 IO，主线程只画转圈
            rows = withContext(Dispatchers.IO) { PcStore.history() }
            cloudRows.clear()
            syncing = false
            return@LaunchedEffect
        }
        // 先转圈，绝不预显旧数据；官方第 1 页到 → 立即显示可操作；后续页 diffUpdate 原地追加；桶并行。
        // 合并一律走 App.state.mergeHistory(累计官方+自建桶)，规则与 historySync 完全一致 → 最终集合==现在 historySync。
        cloudRows.clear()
        val channel = kotlinx.coroutines.channels.Channel<Any>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        launch(Dispatchers.IO) {
            var legacy: List<JSONObject> = emptyList()
            val legJob = launch(Dispatchers.IO) {
                legacy = runCatching { Api.historyLegacy() }.getOrDefault(emptyList())
            }
            runCatching {
                Api.officialHistoryIncremental(3) { items, _ ->
                    channel.trySend(HistPageMsg(items))
                }
            }
            legJob.join()
            channel.trySend(HistLegacyMsg(legacy))
            channel.close()
        }
        val acc = ArrayList<JSONObject>()
        var legacyItems: List<JSONObject> = emptyList()
        while (true) {
            val msg = channel.receiveCatching().getOrNull() ?: break
            when (msg) {
                is HistPageMsg -> acc.addAll(msg.items)
                is HistLegacyMsg -> legacyItems = msg.items
            }
            val merged = withContext(Dispatchers.IO) {
                runCatching { App.state.mergeHistory(acc + legacyItems) }.getOrNull()
            } ?: continue
            if (cloudRows.isEmpty()) cloudRows.addAll(merged)
            else cloudRows.diffUpdate(merged) { it.optString("seriesId") }
        }
        syncing = false
        // 仍把本机历史写进服务器桶（best-effort）：TV 等只读桶的配对设备才看得到 PC 历史。
        launch { withContext(Dispatchers.IO) { runCatching { HistoryApi.sync() } } }
    }

    // 数据源：登录 = 当前账号的云端历史（跨设备）；未登录 = 本地。
    // 绝不在"已登录"时回落到本地 rows —— 本地 history 是设备级缓存、可能残留上一个账号的记录，会造成串号。
    val source: List<JSONObject> = if (PcStore.loggedIn) cloudRows else rows

    // 官方同款「已看完」判定：看到最后一集即算，与片内进度无关
    fun isFinished(r: JSONObject): Boolean {
        val total = r.optInt("total", 0)
        val ep = r.optInt("episode", 1)
        return total > 0 && ep >= total
    }

    val shown = source.filter { r ->
        val title = r.optString("title")
        val matchSearch = search.isBlank() || title.contains(search.trim(), ignoreCase = true)
        val matchFilter = when (filter) {
            1 -> !isFinished(r)
            2 -> isFinished(r)
            else -> true
        }
        matchSearch && matchFilter
    }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        // 顶部分类（安卓同款三 tab）：历史 / 收藏 / 点赞
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabChip("历史", tab == 0) { tab = 0; PageMemo.historyTab = 0 }
            TabChip("收藏", tab == 1) { tab = 1; PageMemo.historyTab = 1 }
            TabChip("点赞", tab == 2) { tab = 2; PageMemo.historyTab = 2 }
        }
        if (tab != 0) {
            Spacer(Modifier.height(12.dp))
            ShelfPage(
                key = if (tab == 1) "favorite" else "like",
                onOpen = onOpen,
                onPlay = { id -> onPlay(id, 1, 0L) },
            )
            return@Column
        }
        // 页头：分组 tab + 搜索 + 管理（旧版 history 顶部那一行）
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabChip("全部", filter == 0) { filter = 0; PageMemo.historyFilter = 0 }
            Spacer(Modifier.width(8.dp))
            TabChip("未看完", filter == 1) { filter = 1; PageMemo.historyFilter = 1 }
            Spacer(Modifier.width(8.dp))
            TabChip("已看完", filter == 2) { filter = 2; PageMemo.historyFilter = 2 }
            if (syncing) {
                Spacer(Modifier.width(10.dp))
                Text("正在同步云端历史…", color = Palette.dim, fontSize = 12.sp)
            }
            Spacer(Modifier.weight(1f))
            ListSearchBox(search, { search = it; PageMemo.historySearch = it }, "搜索看过的剧")
            Spacer(Modifier.width(8.dp))
            OutlineButton("管理") { manageOpen = !manageOpen }
        }
        when {
            // 云端历史还在同步（刚登录/换设备首开）时先转圈，不要先甩一句「还没有观看记录」
            syncing && source.isEmpty() -> CenterLoading()
            source.isEmpty() -> EmptyState(
                title = "还没有观看记录",
                hint = "播放过的剧会出现在这里，进度会自动同步",
                icon = Icons.Filled.Refresh,
            )
            shown.isEmpty() -> EmptyState(
                title = "没有匹配的记录",
                hint = "换个关键词，或切换上面的分组",
                icon = Icons.Filled.Search,
            )
            else -> androidx.compose.foundation.lazy.LazyColumn(
                Modifier.fillMaxSize(),
                state = PageMemo.historyList,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
            ) {
                items(shown, key = { it.optString("seriesId") }) { row ->
                    val seriesId = row.optString("seriesId")
                    HistoryRow(
                        title = row.optString("title"),
                        cover = row.optString("cover"),
                        episode = row.optInt("episode"),
                        total = row.optInt("total"),
                        positionMs = row.optLong("positionMs", 0L),
                        at = row.optLong("at"),
                        onOpen = { onOpen(seriesId) },
                        onPlay = { onPlay(seriesId, row.optInt("episode", 1).coerceAtLeast(1), row.optLong("positionMs", 0L)) },
                    )
                }
            }
        }
    }
    if (manageOpen) {
        Box(
            Modifier.matchParentSize()
                .onPointerEvent(PointerEventType.Press) { manageOpen = false },
        )
        Column(
            Modifier.align(Alignment.TopEnd).padding(top = 104.dp, end = 24.dp)
                .width(150.dp).clip(RoundedCornerShape(10.dp))
                .background(Color(0xF2101014))
                .border(1.dp, Color(0x1AFFFFFF), RoundedCornerShape(10.dp))
                .padding(vertical = 4.dp),
        ) {
            Text(
                "清空观看记录",
                color = Palette.text,
                fontSize = 13.sp,
                modifier = Modifier.fillMaxWidth()
                    .clickable { manageOpen = false; confirmClear = true }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
    if (confirmClear) {
        Box(Modifier.matchParentSize().background(Color(0x99000000)).onPointerEvent(PointerEventType.Press) { confirmClear = false })
        Column(
            Modifier.align(Alignment.Center).width(360.dp).clip(RoundedCornerShape(12.dp))
                .background(Palette.panel).padding(20.dp),
        ) {
            Text("清空观看记录？", color = Palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text("会删除本地历史与播放进度；云端历史下次同步可能还会回来。", color = Palette.dim, fontSize = 12.sp, lineHeight = 18.sp)
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                SecondaryButton("取消") { confirmClear = false }
                Spacer(Modifier.width(8.dp))
                PrimaryButton("清空", null) { PcStore.clearHistory(); reload(); confirmClear = false }
            }
        }
    }
    }
}

@Composable
internal fun ShelfPage(key: String, onOpen: (String) -> Unit, onPlay: (String) -> Unit) {
    // 收藏/点赞分开缓存：进详情返回不再清空重拉，滚动位置才能保住
    val cached = if (key == "favorite") PageMemo.favoriteCards else PageMemo.likeCards
    var cards by remember { mutableStateOf(cached) }
    var loading by remember { mutableStateOf(cards.isEmpty()) }
    var syncing by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(key, tick, PcStore.loggedIn) {
        val at = if (key == "favorite") PageMemo.favoriteAt else PageMemo.likeAt
        if (tick == 0 && cards.isNotEmpty() &&
            System.currentTimeMillis() - at < PageMemo.RETURN_TTL_MS
        ) {
            // 在详情页取消收藏/点赞后返回：按本地集合剔除
            val ids = PcStore.ids(key).toSet()
            cards = cards.filter { it.seriesId in ids }
            loading = false
            return@LaunchedEffect
        }
        syncing = tick > 0
        loading = true
        // 收藏以云端为准：先拉云端（1 跳）；只有未登录/云端失败才回落到本地逐条补详情。
        // 原实现先对 N 个 id 串行 ensureDetail（每个 1-3 秒），再被云端结果整批覆盖——前面的请求全白做。
        var list: List<SeriesCard> = emptyList()
        if (key == "favorite" && PcStore.loggedIn) {
            list = withContext(Dispatchers.IO) { runCatching { Api.cloudShelf() }.getOrNull() } ?: emptyList()
        }
        if (list.isEmpty()) {
            val ids = PcStore.ids(key)
            list = withContext(Dispatchers.IO) {
                ids.mapNotNull { id ->
                    runCatching { Api.ensureDetail(id) }.getOrNull()?.let { Api.cardOfDetail(it) }
                }
            }
        }
        cards = list
        loading = false
        syncing = false
        if (cards.isNotEmpty()) {
            if (key == "favorite") { PageMemo.favoriteCards = cards; PageMemo.favoriteAt = System.currentTimeMillis() }
            else { PageMemo.likeCards = cards; PageMemo.likeAt = System.currentTimeMillis() }
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (key == "favorite") {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                OutlineButton(if (syncing) "刷新中…" else "刷新云端（${cards.size}）") { tick++ }
            }
        }
        when {
            loading -> CenterLoading()
            cards.isEmpty() -> EmptyState(
                title = if (key == "like") "还没有点赞" else "还没有收藏",
                hint = if (key == "like") "在播放页点「点赞」，点过赞的剧会出现在这里"
                else "在详情页点「收藏」就会出现在这里",
                icon = if (key == "like") Icons.Filled.Favorite else Icons.Filled.Star,
            )
            else -> PosterGrid(
                cards = cards,
                scrollState = PageMemo.shelfScroll,
                onOpen = { onOpen(it.seriesId) },
                onPlay = { onPlay(it.seriesId) },
                onCollect = { c ->
                    val was = PcStore.contains(key, c.seriesId)
                    PcStore.toggle(key, c.seriesId)
                    if (was) cards = cards.filterNot { it.seriesId == c.seriesId }
                },
                coverBadge = { if (it.episodeCount > 0) "${it.episodeCount} 集" else null },
            )
        }
    }
}

internal fun historyDate(at: Long): String {
    if (at <= 0) return ""
    val day = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    val today = java.time.LocalDate.now()
    return when {
        day == today -> "今天"
        day == today.minusDays(1) -> "昨天"
        else -> "${day.monthValue}月${day.dayOfMonth}日"
    }
}

@Composable
internal fun HistoryRow(
    title: String,
    cover: String,
    episode: Int,
    total: Int,
    positionMs: Long,
    at: Long,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, if (hovered) Color(0x33FFFFFF) else Palette.line, RoundedCornerShape(12.dp))
            .background(Palette.panel)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .clickable { onOpen() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RemoteImage(
            cover,
            Modifier.width(72.dp).aspectRatio(3f / 4f).clip(RoundedCornerShape(8.dp)),
            fallback = title,
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = Palette.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // 位置徽标（官方同款）：红 10% 底 chip「看到第N集/共M集 时长」
                Text(
                    if (positionMs > 0) "看到第 $episode 集" + (if (total > 0) " / 共 $total 集" else "") + "  " + fmtTime(positionMs)
                    else "看到第 $episode 集" + (if (total > 0) " / 共 $total 集" else ""),
                    color = Palette.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clip(Radius.xs)
                        .background(Palette.accent.copy(alpha = 0.10f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                // 相对时间（今天/昨天/N天前）
                val time = historyDate(at)
                if (time.isNotBlank()) Text(time, color = Palette.dim, fontSize = 12.sp)
            }
        }
        // 继续播放 = 红描边按钮（本屏唯一 accent 动作）
        Row(
            Modifier.clip(Radius.ctrl)
                .border(1.dp, Palette.accent.copy(alpha = 0.6f), Radius.ctrl)
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .clickable { onPlay() }
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Palette.accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text("继续播放", color = Palette.accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
    }
}

// ---------------------------------------------------------------- 追更（追更的剧 / 更新提醒）

@Composable
internal fun FollowsPage(
    onOpen: (String) -> Unit,
    onPlay: (String) -> Unit,
    onPlayEp: (String, Int) -> Unit = { id, _ -> onPlay(id) },
    onLogin: () -> Unit = {},
) {
    var tab by remember { mutableStateOf(PageMemo.followTab) }
    var cards by remember { mutableStateOf(PageMemo.followCards) }
    var loading by remember { mutableStateOf(cards.isEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    // 更新提醒（本地通知：服务端集数 vs 本地基线，旧版 follow_service 同口径）
    var notices by remember { mutableStateOf(PcStore.followNotices()) }
    var checking by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(Unit) {
        if (cards.isNotEmpty() &&
            System.currentTimeMillis() - PageMemo.followAt < PageMemo.RETURN_TTL_MS
        ) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val result = withContext(Dispatchers.IO) { runCatching { Api.followList() } }
        cards = result.getOrDefault(emptyList())
        error = result.exceptionOrNull()?.message
        loading = false
        if (cards.isNotEmpty()) {
            PageMemo.followCards = cards
            PageMemo.followAt = System.currentTimeMillis()
        }
    }

    fun refreshNotices() { notices = PcStore.followNotices() }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabChip("追更的剧", tab == 0) { tab = 0; PageMemo.followTab = 0 }
            Spacer(Modifier.width(8.dp))
            val unread = notices.count { !it.optBoolean("read", false) }
            TabChip(if (unread > 0) "更新提醒 $unread" else "更新提醒", tab == 1) { tab = 1; PageMemo.followTab = 1 }
            if (tab == 1) {
                Spacer(Modifier.weight(1f))
                SecondaryButton(if (checking) "检查中…" else "检查更新", icon = Icons.Filled.Refresh) {
                    if (checking) return@SecondaryButton
                    checking = true
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { PcStore.checkFollowUpdates() } }
                        refreshNotices()
                        checking = false
                    }
                }
                if (notices.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    SecondaryButton("全部已读") { PcStore.markAllNoticesRead(); refreshNotices() }
                    Spacer(Modifier.width(8.dp))
                    SecondaryButton("清空") { PcStore.clearNotices(); refreshNotices() }
                }
            }
        }
        Box(Modifier.fillMaxSize()) {
            when {
                tab == 1 -> NoticesList(
                    notices = notices,
                    onRead = { id -> PcStore.markNoticeRead(id); refreshNotices() },
                    onPlay = { n ->
                        val sid = n.optString("seriesId")
                        val ep = n.optInt("episode", 0)
                        PcStore.markNoticeRead(n.optLong("id", -1L)); refreshNotices()
                        if (ep > 0) onPlayEp(sid, ep) else onPlay(sid)
                    },
                )
                loading -> CenterLoading()
                cards.isEmpty() && error != null -> CenterMessage("加载失败：$error")
                !PcStore.loggedIn -> EmptyState(
                    title = "登录后才能同步追更",
                    hint = "追更跟着账号走：登录后在这里看更新，也可以在任意设备用匹配码同步",
                    icon = FollowsEmptyIcon,
                    actionLabel = "手机号登录",
                    onAction = onLogin,
                )
                cards.isEmpty() -> EmptyState(
                    title = "还没有追更的剧",
                    hint = "在详情页点「追更」，有新集时会出现在这里",
                    icon = FollowsEmptyIcon,
                )
                else -> PosterGrid(
                    cards = cards,
                    scrollState = PageMemo.followScroll,
                    onOpen = { onOpen(it.seriesId) },
                    onPlay = { onPlay(it.seriesId) },
                    onCollect = { PcStore.toggle("favorite", it.seriesId) },
                    modifier = Modifier.fillMaxSize(),
                    coverBadge = { c -> if (c.episodeCount > 0) "${c.episodeCount} 集" else null },
                    tagsLine = { c -> c.tags.take(3).joinToString(" ").takeIf { it.isNotBlank() } },
                )
            }
        }
    }
}

/** 更新提醒列表（旧版「更新提醒」tab：未读点 + 标题 + 详情 + 相对时间，点=已读+起播）。 */
@Composable
internal fun NoticesList(
    notices: List<org.json.JSONObject>,
    onRead: (Long) -> Unit,
    onPlay: (org.json.JSONObject) -> Unit,
) {
    if (notices.isEmpty()) {
        EmptyState(
            title = "还没有更新提醒",
            hint = "追更的剧有新集时会在这里提醒你；也可点「检查更新」立即查",
            icon = FollowsEmptyIcon,
        )
        return
    }
    androidx.compose.foundation.lazy.LazyColumn(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
    ) {
        items(notices.size, key = { i -> notices[i].optString("id").ifEmpty { "n$i" } }) { i ->
            val n = notices[i]
            val read = n.optBoolean("read", false)
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Palette.panel)
                    .border(1.dp, Palette.line, RoundedCornerShape(12.dp))
                    .clickable { onPlay(n) }
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.NotificationsActive,
                    contentDescription = null,
                    tint = if (read) Palette.dim else Palette.accent,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            n.optString("title"),
                            color = Palette.text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (!read) {
                            Spacer(Modifier.width(8.dp))
                            Box(
                                Modifier.size(7.dp).clip(RoundedCornerShape(50))
                                    .background(Palette.accent),
                            )
                        }
                    }
                    Text(n.optString("detail"), color = Palette.dim, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(historyDate(n.optLong("at", 0L)), color = Palette.faint, fontSize = 11.sp)
                }
                Spacer(Modifier.width(12.dp))
                PrimaryButton("播放", Icons.Filled.PlayArrow) { onPlay(n) }
            }
        }
    }
}

// ---------------------------------------------------------------- 预约（已上线 / 待上线）

/** 预约/取消成功后：同时失效「Api 列表缓存(listCache v2|reserve)」+「界面内存卡片缓存(PageMemo)」两层。 */
internal fun invalidateReserveAll() {
    runCatching { Api.invalidateReserve() }
    PageMemo.clearReserveMemo()
}

@Composable
internal fun ReservePage(onOpen: (String) -> Unit, onPlay: (String) -> Unit) {
    var cards by remember { mutableStateOf(PageMemo.reserveCards) }
    var loading by remember { mutableStateOf(cards.isEmpty()) }
    var failed by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(PageMemo.reserveTab) } // 0=已上线（旧版默认 tab）
    var search by remember { mutableStateOf(PageMemo.reserveSearch) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        // 快路径：界面缓存还新鲜就直接用（秒开），不裸拉；只有被正确失效后才重拉。
        if (cards.isNotEmpty() &&
            System.currentTimeMillis() - PageMemo.reserveAt < PageMemo.RETURN_TTL_MS
        ) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        failed = false
        val r = withContext(Dispatchers.IO) { runCatching { Api.reserveListCached() } }
        r.onSuccess { list ->
            cards = list
            PageMemo.reserveCards = list
            PageMemo.reserveAt = System.currentTimeMillis()
        }.onFailure { failed = true }
        loading = false
    }

    val online = cards.filter { !it.upcoming }
    val upcoming = cards.filter { it.upcoming }
    val onlineCount = online.size
    val upcomingCount = upcoming.size
    val shown = (if (tab == 0) online else upcoming)
        .filter { search.isBlank() || it.title.contains(search.trim(), ignoreCase = true) }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabChip("已上线 $onlineCount", tab == 0) { tab = 0; PageMemo.reserveTab = 0 }
            Spacer(Modifier.width(8.dp))
            TabChip("待上线 $upcomingCount", tab == 1) { tab = 1; PageMemo.reserveTab = 1 }
            Spacer(Modifier.weight(1f))
            ListSearchBox(search, { search = it; PageMemo.reserveSearch = it }, "搜索预约的剧")
        }
        when {
            loading && cards.isEmpty() -> CenterLoading()
            failed && cards.isEmpty() -> EmptyState(
                title = "预约列表没加载出来",
                hint = "检查网络后重新进入本页",
                icon = Icons.Filled.Refresh,
            )
            shown.isEmpty() -> EmptyState(
                title = if (tab == 0) "还没有已上线的预约" else "还没有待上线的预约",
                hint = "在详情页点「预约」，开播时会提醒你",
            )
            // 行卡形态（旧版 38 图：横向行卡 + 行尾播放/详情，非海报墙）
            else -> androidx.compose.foundation.lazy.LazyColumn(
                Modifier.fillMaxSize(),
                state = PageMemo.reserveList,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
            ) {
                items(shown, key = { it.seriesId }) { card ->
                    ReservationRow(
                        card,
                        onOpen = { onOpen(card.seriesId) },
                        onPlay = { onPlay(card.seriesId) },
                        onReserve = {
                            // 待上线：直接取消预约（写后校验 + 两层缓存失效）
                            scope.launch(Dispatchers.IO) {
                                val ok = runCatching {
                                    ShelfRepository.toggle(ShelfKind.Reserve, card.seriesId, false)
                                }.getOrDefault(false)
                                withContext(Dispatchers.Main) {
                                    if (ok) {
                                        invalidateReserveAll()
                                        cards = cards.filter { it.seriesId != card.seriesId }
                                        PageMemo.reserveCards = cards
                                        PageMemo.reserveAt = System.currentTimeMillis()
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

/** 预约行卡：封面 | 标题/简介/上线信息 | 播放+详情（已上线）/ 已预约+取消（待上线）。 */
@Composable
internal fun ReservationRow(
    card: SeriesCard,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onReserve: (() -> Unit)? = null,
) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, if (hovered) Color(0x33FFFFFF) else Palette.line, RoundedCornerShape(12.dp))
            .background(Palette.panel)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .clickable { onOpen() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RemoteImage(
            card.cover,
            Modifier.width(80.dp).aspectRatio(3f / 4f).clip(RoundedCornerShape(8.dp)),
            fallback = card.title,
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(card.title, color = Palette.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // 评分：星形 + 黄字（与详情页/排行榜同语言）
                card.score.takeIf { it.isNotBlank() }?.let {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        Icon(Icons.Filled.Star, contentDescription = null, tint = Palette.star, modifier = Modifier.size(12.dp))
                        Text(it, color = Palette.star, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }
                // 上线状态徽标（旧版 success/secondary badge）
                val online = !card.upcoming
                Text(
                    if (online) "已上线" else "待上线",
                    color = if (online) Palette.text else Palette.dim,
                    fontSize = 10.sp,
                    modifier = Modifier.border(1.dp, Palette.line, RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            val meta = listOf(
                card.subtitle?.takeIf { it.isNotBlank() },
                card.tags.take(3).joinToString(" · ").takeIf { it.isNotBlank() },
            ).filterNotNull().joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(meta, color = Palette.dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            card.desc?.takeIf { it.isNotBlank() }?.let {
                Text(it, color = Palette.dim.copy(alpha = 0.8f), fontSize = 12.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val rec = card.recText?.takeIf { it.isNotBlank() }
            val secondary = card.secondary?.filter { it.isNotBlank() && it != rec }.orEmpty()
            if (rec != null || secondary.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    rec?.let { HeatBadge(it) }
                    if (secondary.isNotEmpty()) {
                        Text(secondary.joinToString("  "), color = Palette.dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!card.upcoming) {
                PrimaryButton("播放", Icons.Filled.PlayArrow, onPlay)
                Text(
                    "详情",
                    color = if (hovered) Palette.text else Palette.dim,
                    fontSize = 12.sp,
                    modifier = Modifier.clickable { onOpen() }.padding(horizontal = 10.dp, vertical = 2.dp),
                )
            } else {
                Text("已预约", color = Palette.accent, fontSize = 12.sp)
                if (onReserve != null) {
                    SecondaryButton("取消预约", onClick = onReserve)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 我的 / 设置（先接静态信息，登录下一步）

@Composable
internal fun MinePage(onOpen: (String) -> Unit, onPlay: (String) -> Unit, onLogin: () -> Unit) {
    // 我的页 = 账号与同步：严格按「是否登录」二选一（与安卓一致、文案逐字同）。
    var loggedIn by remember { mutableStateOf(PcStore.loggedIn) }
    var status by remember { mutableStateOf<String?>(null) }
    var myCode by remember { mutableStateOf(PcStore.loginPairCode) }
    var inputCode by remember { mutableStateOf("") }
    var confirmExit by remember { mutableStateOf(false) }
    var displayName by remember { mutableStateOf(PcStore.accountName.ifBlank { "用户" }) }
    val scope = rememberCoroutineScope()

    // 退出二次确认：点一次变「确认退出？」，3 秒内不再点自动复原
    LaunchedEffect(confirmExit) {
        if (confirmExit) {
            kotlinx.coroutines.delay(3_000)
            confirmExit = false
        }
    }

    // 已登录进入：取 uid → 服务端 canonical 码（pairByUid，无则 pairEnsure 生成）→ 大号显示
    LaunchedEffect(loggedIn) {
        if (loggedIn) {
            // 副设备（匹配来的 pair）不再生成/显示匹配码——它已登录、没法再匹配
            if (PcStore.accountSource == "pair") return@LaunchedEffect
            val code = withContext(Dispatchers.IO) {
                runCatching {
                    var uid = PcStore.accountUid
                    if (uid.isBlank()) {
                        runCatching { Api.syncAccount(force = false) }
                        uid = PcStore.accountUid
                    }
                    if (uid.isBlank()) error("缺少用户信息，请重新登录")
                    runCatching { Api.pairByUid(uid) }.getOrNull()
                        ?: Api.pairEnsure(uid, PcStore.accountName, PcStore.accountCookies)
                }.getOrNull()
            }
            if (code != null) {
                myCode = code
                PcStore.loginPairCode = code
                status = null
                // 用服务器该账号的规范昵称刷新本机用户名（修正升级前遗留的旧名字"用户XXX"）
                val nm = withContext(Dispatchers.IO) {
                    runCatching { Api.selfNickname(PcStore.accountUid) }.getOrDefault("")
                        .ifBlank { runCatching { Api.pairNameOfCode(code) }.getOrDefault("") }
                }
                if (nm.isNotBlank()) {
                    PcStore.accountName = nm
                    displayName = nm
                } else {
                    displayName = PcStore.accountName.ifBlank { "用户" }
                }
            } else {
                if (PcStore.loginPairCode.isNotEmpty()) myCode = PcStore.loginPairCode
                status = "获取匹配码失败，请检查网络后重试"
            }
        } else {
            // 未登录：清掉上一账号遗留的匹配码，避免换账号把旧码带过去
            if (PcStore.loginPairCode.isNotEmpty()) PcStore.loginPairCode = ""
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        // 顶部账户行：头像 + 昵称/副标题 + 右侧(手机号登录 / 退出)
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(50))
                    .background(Palette.panelHi)
                    .border(1.dp, if (loggedIn) Palette.accent else Palette.line, RoundedCornerShape(50)),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.Icon(
                    Icons.Filled.Person,
                    contentDescription = null,
                    tint = if (loggedIn) Palette.accent else Palette.faint,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (loggedIn) displayName else "未登录",
                    color = Palette.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (loggedIn) "收藏 / 历史 / 追更 都跟着账号走"
                    else "登录后收藏 / 历史 / 追更 跟着账号走",
                    color = Palette.dim, fontSize = 12.sp,
                )
            }
            if (!loggedIn) {
                PrimaryButton("手机号登录", null, onLogin)
            } else {
                OutlineButton(if (confirmExit) "确认退出？" else "退出") {
                    if (confirmExit) {
                        PcStore.accountCookies = ""
                        PcStore.accountName = ""
                        PcStore.loginPairCode = ""   // 退出清匹配码，避免旧码带到新账号
                        confirmExit = false
                        loggedIn = false
                        status = "已退出登录"
                    } else {
                        confirmExit = true
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        if (loggedIn && PcStore.accountSource != "pair") {
            // A. 已登录（主设备）：只显示「在其它设备上同步」（服务端 canonical 6 位码，可改）
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.panel).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("在其它设备上同步", color = Palette.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "在需要同步的设备上输入这 6 位码，就能用这个账号看收藏 / 历史 / 追更。",
                        color = Palette.dim, fontSize = 12.sp, lineHeight = 18.sp,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Box(
                    Modifier.width(150.dp).height(44.dp).clip(RoundedCornerShape(8.dp))
                        .background(Palette.panelHi)
                        .border(1.dp, Palette.line, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicTextField(
                        value = myCode,
                        onValueChange = { myCode = it.filter { ch -> ch.isLetterOrDigit() }.take(6) },
                        textStyle = androidx.compose.ui.text.TextStyle(
                            color = Palette.text, fontSize = 26.sp, fontWeight = FontWeight.SemiBold,
                        ),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(Palette.accent),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.width(8.dp))
                SecondaryButton("换个码") {
                    status = "换码中…"
                    scope.launch(Dispatchers.IO) {
                        val uid = PcStore.accountUid
                        val r = if (uid.isBlank()) Result.failure<String>(IllegalStateException("缺少用户信息，请重新登录"))
                        else runCatching { Api.pairRotate(uid) }
                        withContext(Dispatchers.Main) {
                            r.onSuccess { nc -> myCode = nc; PcStore.loginPairCode = nc; status = "已保存并共享，其它设备输入 $nc 即可同步" }
                                .onFailure { status = it.message ?: "换码失败" }
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                PrimaryButton("保存并共享", null) {
                    val c = myCode.trim()
                    if (c.length != 6 || !c.all { it.isLetterOrDigit() }) {
                        status = "匹配码是 6 位字母或数字"
                    } else {
                        status = "共享中…"
                        scope.launch(Dispatchers.IO) {
                            val uid = PcStore.accountUid
                            val r = if (uid.isBlank()) Result.failure<String>(IllegalStateException("缺少用户信息，请重新登录"))
                            else runCatching { Api.pairRotate(uid, c) }
                            withContext(Dispatchers.Main) {
                                r.onSuccess { nc ->
                                    myCode = nc
                                    PcStore.loginPairCode = nc
                                    status = "已保存并共享，其它设备输入 $nc 即可同步"
                                }.onFailure { status = it.message ?: "保存失败" }
                            }
                        }
                    }
                }
            }
        } else if (!loggedIn) {
            // B. 未登录：只显示「用其它设备的账号同步」（输入别人的 6 位码）
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.panel).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("用其它设备的账号同步", color = Palette.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "在已登录的设备上生成 6 位匹配码，填到这里。",
                        color = Palette.dim, fontSize = 12.sp, lineHeight = 18.sp,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Box(
                    Modifier.width(140.dp).height(34.dp).clip(RoundedCornerShape(8.dp))
                        .background(Palette.panelHi)
                        .border(1.dp, Palette.line, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (inputCode.isEmpty()) {
                        Text("输入 6 位匹配码", color = Palette.faint, fontSize = 12.sp)
                    }
                    BasicTextField(
                        value = inputCode,
                        onValueChange = { inputCode = it.filter { ch -> ch.isLetterOrDigit() }.take(6) },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Palette.text, fontSize = 14.sp),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(Palette.accent),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.width(8.dp))
                PrimaryButton("同步", null) {
                    val code = inputCode.trim()
                    if (code.length != 6 || !code.all { it.isLetterOrDigit() }) {
                        status = "匹配码是 6 位字母或数字"
                    } else {
                        status = "同步中…"
                        scope.launch(Dispatchers.IO) {
                            // pairFetch 已落 cookies、accountName=name、accountUid=uid
                            val r = runCatching { Api.pairFetch(code) }
                            withContext(Dispatchers.Main) {
                                r.onSuccess { res ->
                                    PcStore.loginPairCode = ""   // 换账号清旧码，进来重新取 canonical
                                    loggedIn = true
                                    status = "同步成功：${res.name.ifBlank { PcStore.accountName.ifBlank { "已登录" } }}"
                                }.onFailure { status = it.message ?: "同步失败" }
                            }
                        }
                    }
                }
            }
        }
        status?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = Palette.accent, fontSize = 12.sp)
        }
    }
}
