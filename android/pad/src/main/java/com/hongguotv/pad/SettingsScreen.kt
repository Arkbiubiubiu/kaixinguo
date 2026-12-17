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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

@Composable
internal fun OfficialSiteColumn() {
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
            Text("官方网站", color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Text("kxg.fabao.xin", color = TextMain, fontSize = 14.sp)
            Text("扫码打开", color = TextDim, fontSize = 13.sp)
        }
    }
}

@Composable
fun SettingsScreen() {
    val testScope = rememberCoroutineScope()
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
                val upScope = rememberCoroutineScope()
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Row(verticalAlignment = Alignment.Top) {
                        Column(Modifier.weight(1f)) {
                            Text("版本更新", color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "当前版本 ${Updater.versionName(Store.appContext)}（${Updater.versionCode(Store.appContext)}）",
                                color = TextDim,
                                fontSize = 13.sp,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "更新走自建服务器，边缘节点加速下载",
                                color = TextDim,
                                fontSize = 12.sp,
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TvChip(if (checking) "检查中…" else "检查更新", selected = false) {
                                    if (checking) return@TvChip
                                    checking = true
                                    status = null
                                    upScope.launch {
                                        // check() 在「全部更新源连不上」时会抛 CheckException：
                                        // 必须如实显示失败，不能当成「已是最新」（外网 2.2.73 谎报事故）
                                        val r = runCatching { Updater.check(Store.appContext) }
                                        checking = false
                                        r.getOrNull()?.let { info = it }
                                        if (r.exceptionOrNull() is Updater.CheckException) {
                                            status = "检查失败：网络连不上更新源，请重试"
                                        } else if (r.getOrNull() == null) {
                                            status = "已是最新版本"
                                        }
                                    }
                                }
                                status?.let {
                                    Spacer(Modifier.width(10.dp))
                                    Text(it, color = TextDim, fontSize = 12.sp)
                                }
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
                        Text("播放", color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(12.dp))
                        Text("默认倍速", color = TextMain, fontSize = 14.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { s ->
                                TvChip("${s}x", selected = defSpeed == s) {
                                    defSpeed = s
                                    Store.speed = s
                                }
                            }
                        }
                    }
                }
            }
            item {
                var qb by remember { mutableStateOf(Store.qualityBoost) }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Text("画质增强", color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "在现有清晰度上让画面更显清楚：对比度 5% + 饱和度 5%（纯调色，不做锐化）。个别电视吃力会自动关闭。",
                            color = TextDim, fontSize = 13.sp,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvChip("开", selected = qb) { qb = true; Store.qualityBoost = true }
                            TvChip("关", selected = !qb) { qb = false; Store.qualityBoost = false }
                        }
                    }
                }
            }
            item {
                // 存储：安卓这边视频是边下边播、不落盘，真正占地方的是封面图缓存
                var cacheText by remember { mutableStateOf("计算中…") }
                var cleared by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(Unit) {
                    cacheText = withContext(Dispatchers.IO) {
                        Store.cacheSizeText(Store.appContext)
                    }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Text("存储", color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "缓存占用 $cacheText（主要是封面图）",
                            color = TextDim,
                            fontSize = 13.sp,
                        )
                        cleared?.let {
                            Spacer(Modifier.height(4.dp))
                            Text(it, color = Red, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(10.dp))
                        TvChip("清除缓存") {
                            cleared = Store.clearCache(Store.appContext)
                            cacheText = Store.cacheSizeText(Store.appContext)
                        }
                    }
                }
            }
            item {
                // 刷剧屏蔽管理：列出被"不再看这部剧"屏蔽的剧，可逐部恢复/全部恢复
                var blocked by remember { mutableStateOf(Store.feedBlockedEntries) }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Text("刷剧屏蔽", color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (blocked.isEmpty()) "没有屏蔽任何剧"
                            else "已屏蔽 ${blocked.size} 部（只在刷剧里隐藏，搜索/榜单照常能搜到）",
                            color = TextDim, fontSize = 13.sp,
                        )
                        if (blocked.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            blocked.forEach { (sid, title) ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        title.ifBlank { sid },
                                        color = TextMain, fontSize = 14.sp,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    TvChip("恢复", selected = false) {
                                        Store.unblockFeedSeries(sid)
                                        blocked = Store.feedBlockedEntries
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                            }
                            Spacer(Modifier.height(4.dp))
                            TvChip("全部恢复", selected = false) {
                                Store.clearFeedBlocked()
                                blocked = Store.feedBlockedEntries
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
                    Text("重建版 2.2.1-r1 · 从已发布包反编译还原", color = TextDim, fontSize = 12.sp)
                }
            }
        }
    }
}
