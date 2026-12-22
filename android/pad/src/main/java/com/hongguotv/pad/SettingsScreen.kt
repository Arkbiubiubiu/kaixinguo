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
import androidx.compose.runtime.key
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

@Composable
internal fun OfficialSiteColumn() {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    val uri = LocalUriHandler.current
    val url = "https://kxg.fabao.xin/"
    // 左右布局：左二维码（放大），右侧官方网址名 + 扫码打开
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Image(
            painter = painterResource(R.drawable.official_qr),
            contentDescription = "官网二维码",
            modifier = Modifier
                .size(152.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White)
                .padding(6.dp)
                .clickable { runCatching { uri.openUri(url) } },
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "官方网站",
                color = TextMain,
                fontSize = if (isTv) 17.sp else 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Text("kxg.fabao.xin", color = TextMain, fontSize = if (isTv) 15.sp else 14.sp)
            Text("扫码打开", color = TextDim, fontSize = if (isTv) 14.sp else 13.sp)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun SettingsScreen() {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    val scope = rememberCoroutineScope()
    val settingsFirstFocus = remember { FocusRequester() }
    val storageFocus = remember { FocusRequester() }
    val blockedToggleFocus = remember { FocusRequester() }
    val blockedCollapseFocus = remember { FocusRequester() }
    val blockedRowFocuses = remember { mutableMapOf<String, FocusRequester>() }
    var blocked by remember { mutableStateOf(Store.feedBlockedEntries) }
    var blockedExpanded by remember { mutableStateOf(false) }
    var blockedPendingFocus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(blockedPendingFocus) {
        val sid = blockedPendingFocus ?: return@LaunchedEffect
        repeat(2) { androidx.compose.runtime.withFrameNanos { } }
        blockedRowFocuses[sid]?.let { runCatching { it.requestFocus() } }
        blockedPendingFocus = null
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader(title = "设置")
        LazyColumn(
            Modifier.fillMaxSize(),
            state = UiMemo.settingsList,
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 版本更新：查外网/内网清单，有新版直接弹窗下载安装
            item {
                var checking by remember { mutableStateOf(false) }
                var info by remember { mutableStateOf<UpdateInfo?>(null) }
                var status by remember { mutableStateOf<String?>(null) }
                var checkFailed by remember { mutableStateOf(false) }
                val upScope = rememberCoroutineScope()
                val retryFocus = remember { FocusRequester() }

                fun checkUpdate() {
                    if (checking) return
                    checking = true
                    checkFailed = false
                    status = null
                    upScope.launch {
                        val r = runCatching { Updater.check(Store.appContext) }
                        checking = false
                        r.fold(
                            onSuccess = { found ->
                                info = found
                                checkFailed = false
                                status = if (found == null) "已是最新版本" else null
                            },
                            onFailure = { error ->
                                info = null
                                checkFailed = true
                                status = if (error is Updater.CheckException) {
                                    "检查失败：网络连不上更新源，请重试"
                                } else {
                                    "检查失败：${error.message ?: "请稍后重试"}"
                                }
                            },
                        )
                    }
                }
                LaunchedEffect(checkFailed, checking) {
                    if (isTv && checkFailed && !checking) {
                        androidx.compose.runtime.withFrameNanos { }
                        androidx.compose.runtime.withFrameNanos { }
                        runCatching { retryFocus.requestFocus() }
                    }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Row(verticalAlignment = Alignment.Top) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "版本更新",
                                color = TextMain,
                                fontSize = if (isTv) 18.sp else 17.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "当前版本 ${Updater.versionName(Store.appContext)}（${Updater.versionCode(Store.appContext)}）",
                                color = TextDim,
                                fontSize = if (isTv) 15.sp else 13.sp,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "更新走自建服务器，边缘节点加速下载",
                                color = TextDim,
                                fontSize = if (isTv) 15.sp else 12.sp,
                                lineHeight = if (isTv) 22.sp else 18.sp,
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PageActionButton(
                                    if (checking) "检查中…" else "检查更新",
                                    selected = false,
                                    modifier = Modifier.focusRequester(settingsFirstFocus),
                                ) {
                                    checkUpdate()
                                }
                                if (checkFailed && !checking) {
                                    Spacer(Modifier.width(10.dp))
                                    PageActionButton(
                                        "重试",
                                        primary = true,
                                        modifier = Modifier.focusRequester(retryFocus),
                                    ) {
                                        runCatching { settingsFirstFocus.requestFocus() }
                                        checkUpdate()
                                    }
                                }
                            }
                            status?.let {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    it,
                                    color = if (checkFailed) Color(0xFFFF8A8C) else TextDim,
                                    fontSize = if (isTv) 15.sp else 13.sp,
                                    lineHeight = if (isTv) 22.sp else 18.sp,
                                )
                            }
                        }
                        Spacer(Modifier.width(20.dp))
                        OfficialSiteColumn()
                    }
                }
                info?.let { UpdateDialog(it) { info = null } }
            }
            item {
                var defSpeed by remember { mutableStateOf(Store.speed) }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Text(
                            "播放",
                            color = TextMain,
                            fontSize = if (isTv) 18.sp else 17.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(12.dp))
                        Text("默认倍速", color = TextMain, fontSize = if (isTv) 16.sp else 14.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(if (isTv) 10.dp else 8.dp),
                        ) {
                            listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { s ->
                                PageActionButton(
                                    "${s}x",
                                    selected = defSpeed == s,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    defSpeed = s
                                    Store.speed = s
                                }
                            }
                        }
                    }
                }
            }
            item {
                // 存储：安卓这边视频是边下边播、不落盘，真正占地方的是封面图缓存
                var cacheText by remember { mutableStateOf("正在计算…") }
                var cacheCalculating by remember { mutableStateOf(true) }
                var cacheReadFailed by remember { mutableStateOf(false) }
                var clearFailed by remember { mutableStateOf(false) }
                var cacheProblem by remember { mutableStateOf<String?>(null) }
                var cleared by remember { mutableStateOf<String?>(null) }
                var clearing by remember { mutableStateOf(false) }
                val storageScope = rememberCoroutineScope()

                fun refreshCache() {
                    storageScope.launch {
                        cacheCalculating = true
                        cacheReadFailed = false
                        cacheProblem = null
                        cacheText = "正在计算…"
                        val r = runCatching {
                            runInterruptible(Dispatchers.IO) {
                                Store.cacheSizeText(Store.appContext)
                            }
                        }
                        cacheCalculating = false
                        r.fold(
                            onSuccess = { cacheText = it },
                            onFailure = {
                                cacheReadFailed = true
                                cacheText = "读取失败"
                                cacheProblem = "缓存占用读取失败，请重试"
                            },
                        )
                    }
                }
                fun clearCache() {
                    if (clearing) return
                    clearing = true
                    clearFailed = false
                    cacheProblem = null
                    cleared = null
                    storageScope.launch {
                        val r = runCatching {
                            runInterruptible(Dispatchers.IO) {
                                Store.clearCache(Store.appContext)
                            }
                        }
                        r.fold(
                            onSuccess = { message ->
                                cleared = message
                                val size = runCatching {
                                    runInterruptible(Dispatchers.IO) {
                                        Store.cacheSizeText(Store.appContext)
                                    }
                                }
                                size.fold(
                                    onSuccess = {
                                        cacheText = it
                                        cacheReadFailed = false
                                    },
                                    onFailure = {
                                        cacheText = "读取失败"
                                        cacheReadFailed = true
                                        cacheProblem = "缓存占用读取失败，请重试"
                                    },
                                )
                            },
                            onFailure = {
                                clearFailed = true
                                cacheProblem = "清除失败：${it.message ?: "请重试"}"
                            },
                        )
                        clearing = false
                    }
                }
                LaunchedEffect(Unit) { refreshCache() }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Text(
                            "存储",
                            color = TextMain,
                            fontSize = if (isTv) 18.sp else 17.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (clearing || cacheCalculating) {
                                LoadingSpinner(size = 18.dp, stroke = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                "缓存占用：$cacheText（主要是封面图）",
                                color = TextDim,
                                fontSize = if (isTv) 15.sp else 13.sp,
                                lineHeight = if (isTv) 22.sp else 18.sp,
                            )
                        }
                        cacheProblem?.let {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                it,
                                color = Color(0xFFFF8A8C),
                                fontSize = if (isTv) 15.sp else 13.sp,
                                lineHeight = if (isTv) 22.sp else 18.sp,
                            )
                        }
                        cleared?.let {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                it,
                                color = Success,
                                fontSize = if (isTv) 15.sp else 13.sp,
                                lineHeight = if (isTv) 22.sp else 18.sp,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        PageActionButton(
                            when {
                                clearing -> "清除中…"
                                cacheReadFailed -> "重新读取"
                                clearFailed -> "重试清除"
                                else -> "清除缓存"
                            },
                            primary = cacheReadFailed || clearFailed,
                            modifier = Modifier.focusRequester(storageFocus),
                        ) {
                            if (cacheReadFailed) refreshCache() else clearCache()
                        }
                    }
                }
            }
            item {
                // 刷剧屏蔽管理：列出被"不再看这部剧"屏蔽的剧，可逐部恢复/全部恢复
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "刷剧屏蔽",
                                    color = TextMain,
                                    fontSize = if (isTv) 18.sp else 17.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    if (blocked.isEmpty()) "没有屏蔽任何剧"
                                    else "已屏蔽 ${blocked.size} 部（只在刷剧里隐藏，搜索/榜单照常能搜到）",
                                    color = TextDim,
                                    fontSize = if (isTv) 15.sp else 13.sp,
                                    lineHeight = if (isTv) 22.sp else 18.sp,
                                )
                            }
                            if (blocked.isNotEmpty()) {
                                Spacer(Modifier.width(16.dp))
                                PageActionButton(
                                    if (blockedExpanded) "收起" else "展开 ${blocked.size} 部",
                                    selected = blockedExpanded,
                                    modifier = Modifier.focusRequester(blockedToggleFocus),
                                ) {
                                    blockedExpanded = !blockedExpanded
                                }
                            }
                        }
                        if (blocked.isNotEmpty() && blockedExpanded) {
                            Spacer(Modifier.height(14.dp))
                            blocked.forEach { (sid, title) ->
                                key(sid) {
                                    val rowFocus = remember { FocusRequester() }
                                    blockedRowFocuses[sid] = rowFocus
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            title.ifBlank { sid },
                                            color = TextMain,
                                            fontSize = if (isTv) 16.sp else 14.sp,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        PageActionButton(
                                            "恢复",
                                            selected = false,
                                            modifier = Modifier.focusRequester(rowFocus),
                                        ) {
                                            val oldIndex = blocked.indexOfFirst { it.first == sid }
                                            Store.unblockFeedSeries(sid)
                                            val remaining = Store.feedBlockedEntries
                                            blocked = remaining
                                            blockedExpanded = remaining.isNotEmpty()
                                            if (remaining.isEmpty()) {
                                                blockedPendingFocus = null
                                                if (isTv) {
                                                    scope.launch {
                                                        androidx.compose.runtime.withFrameNanos { }
                                                        androidx.compose.runtime.withFrameNanos { }
                                                        runCatching { UiMemo.settingsList.scrollToItem(2) }
                                                        androidx.compose.runtime.withFrameNanos { }
                                                        runCatching { storageFocus.requestFocus() }
                                                    }
                                                }
                                            } else if (isTv) {
                                                val nextIndex = oldIndex.coerceAtLeast(0)
                                                    .coerceAtMost(remaining.lastIndex)
                                                blockedPendingFocus = remaining[nextIndex].first
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PageActionButton(
                                    "全部恢复",
                                    selected = false,
                                ) {
                                    Store.clearFeedBlocked()
                                    blocked = Store.feedBlockedEntries
                                    blockedExpanded = false
                                    blockedPendingFocus = null
                                    if (isTv) {
                                        scope.launch {
                                            androidx.compose.runtime.withFrameNanos { }
                                            androidx.compose.runtime.withFrameNanos { }
                                            runCatching { UiMemo.settingsList.scrollToItem(2) }
                                            androidx.compose.runtime.withFrameNanos { }
                                            runCatching { storageFocus.requestFocus() }
                                        }
                                    }
                                }
                                PageActionButton(
                                    "收起",
                                    selected = false,
                                    modifier = Modifier.focusRequester(blockedCollapseFocus),
                                ) {
                                    blockedExpanded = false
                                    blockedPendingFocus = null
                                    if (isTv) {
                                        scope.launch {
                                            androidx.compose.runtime.withFrameNanos { }
                                            androidx.compose.runtime.withFrameNanos { }
                                            runCatching { blockedToggleFocus.requestFocus() }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Text(
                        "重建版 2.2.1-r1 · 从已发布包反编译还原",
                        color = TextDim,
                        fontSize = if (isTv) 14.sp else 12.sp,
                    )
                }
            }
        }
    }
}
