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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

@Composable
internal fun ListChip(
    text: String,
    selected: Boolean = false,
    large: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    if (!isTv) {
        TvChip(
            text = text,
            selected = selected,
            modifier = modifier,
            large = large,
            onClick = onClick,
        )
        return
    }
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val fill = when {
        focused && selected -> Red.copy(alpha = 0.28f)
        focused -> Color(0xFF30303A)
        selected -> Red.copy(alpha = 0.16f)
        else -> Panel
    }
    val borderColor = when {
        focused -> Color.White
        selected -> Red.copy(alpha = 0.65f)
        else -> Color(0x33FFFFFF)
    }
    Box(
        modifier
            .height(48.dp)
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(fill)
            .border(if (focused) 2.dp else 1.dp, borderColor, shape)
            .clickable { onClick() }
            .padding(horizontal = if (large) 22.dp else 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = when {
                focused -> Color.White
                selected -> Color(0xFFFF7A7C)
                else -> TextDim
            },
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
internal fun ListPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fillColor: Color,
    contentColor: Color = Color.White,
    borderColor: Color? = null,
    enabled: Boolean = true,
    cornerRadius: Dp = 24.dp,
    fontWeight: FontWeight? = null,
    padHeight: Dp? = null,
    padPadH: Dp = 18.dp,
    padPadV: Dp = 0.dp,
    padFontSize: TextUnit = 13.sp,
    tvPadH: Dp = 24.dp,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(cornerRadius)
    val showFocus = isTv && focused && enabled
    val fixedHeight = if (isTv) 48.dp else padHeight
    val resolvedBorder = when {
        showFocus -> Color.White
        borderColor != null -> borderColor
        else -> null
    }
    Box(
        modifier
            .then(if (fixedHeight != null) Modifier.height(fixedHeight) else Modifier)
            .onFocusChanged { focused = enabled && it.isFocused }
            .clip(shape)
            .background(fillColor)
            .then(
                if (showFocus) {
                    Modifier.background(Color.White.copy(alpha = 0.10f))
                } else {
                    Modifier
                },
            )
            .then(
                if (resolvedBorder != null) {
                    Modifier.border(if (showFocus) 2.dp else 1.dp, resolvedBorder, shape)
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(
                horizontal = if (isTv) tvPadH else padPadH,
                vertical = if (isTv) 0.dp else padPadV,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = contentColor,
            fontSize = if (isTv) 16.sp else padFontSize,
            fontWeight = fontWeight,
            maxLines = 1,
        )
    }
}

@Composable
internal fun ListStatusBox(
    loading: Boolean,
    error: String?,
    empty: Boolean = false,
    emptyText: String = "这里还没有内容",
    onRetry: (() -> Unit)? = null,
    retryText: String = "重试",
    secondaryText: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    if (!isTv) {
        StatusBox(
            loading = loading,
            error = error,
            empty = empty,
            emptyText = emptyText,
            onRetry = onRetry,
            retryText = retryText,
            secondaryText = secondaryText,
            onSecondary = onSecondary,
        )
        return
    }
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(error, empty, onRetry != null) {
        if (error != null && onRetry != null) {
            runCatching { retryFocus.requestFocus() }
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            loading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                LoadingSpinner(size = 64.dp, stroke = 6.dp)
                Spacer(Modifier.height(16.dp))
                Text("正在加载最新内容…", color = TextDim, fontSize = 16.sp)
            }
            error != null || empty -> Column(
                Modifier.padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (error != null) error else emptyText,
                    color = if (error != null) TextMain else TextDim,
                    fontSize = 16.sp,
                    lineHeight = 24.sp,
                    fontWeight = if (error != null) FontWeight.Medium else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                )
                if (onRetry != null || onSecondary != null) {
                    Spacer(Modifier.height(24.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (onSecondary != null && secondaryText != null) {
                            ListPillButton(
                                text = secondaryText,
                                onClick = onSecondary,
                                fillColor = PanelHi,
                                contentColor = TextMain,
                                borderColor = Color(0x55FFFFFF),
                                padHeight = null,
                                padPadH = 18.dp,
                                padPadV = 9.dp,
                                padFontSize = 13.sp,
                                tvPadH = 24.dp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (onRetry != null) {
                            ListPillButton(
                                text = retryText,
                                onClick = onRetry,
                                modifier = Modifier.focusRequester(retryFocus),
                                fillColor = Red,
                                contentColor = Color.White,
                                padHeight = null,
                                padPadH = 18.dp,
                                padPadV = 9.dp,
                                padFontSize = 13.sp,
                                tvPadH = 28.dp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ListFocusFrame(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 12.dp,
    content: @Composable () -> Unit,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier
            .then(if (isTv) Modifier.onFocusChanged { focused = it.hasFocus } else Modifier)
            .then(
                if (isTv && focused) {
                    Modifier.border(2.dp, Color.White, shape)
                } else {
                    Modifier
                },
            ),
    ) {
        content()
    }
}

/**
 * 出品方资料与作品列表缓存。
 *
 * 作品不会频繁变化，返回同一出品方时直接展示缓存，避免把几十上百部分页重拉一遍；
 * 仅缓存加载完整的成功结果，过期或手动重试时重新请求。
 */
private object CreatorCache {
    private const val TTL_MS = 15 * 60 * 1000L
    private const val MAX_ENTRIES = 32

    data class Entry(
        val profile: CreatorProfileInfo?,
        val works: List<SeriesCard>,
        val savedAt: Long,
    )

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(userId: String): Entry? {
        val entry = entries[userId] ?: return null
        if (System.currentTimeMillis() - entry.savedAt > TTL_MS) {
            entries.remove(userId)
            return null
        }
        return entry
    }

    @Synchronized
    fun put(userId: String, profile: CreatorProfileInfo?, works: List<SeriesCard>) {
        entries[userId] = Entry(profile, works.toList(), System.currentTimeMillis())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun CreatorScreen(
    userId: String,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    // 同一出品方 15 分钟内复用完整结果；滚动位置仍由 UiMemo.creatorGrid 保留。
    var reload by remember(userId) { mutableStateOf(0) }
    val initialCache = remember(userId) { if (reload == 0) CreatorCache.get(userId) else null }
    var profile by remember(userId) { mutableStateOf(initialCache?.profile) }
    val works = remember(userId) {
        mutableStateListOf<SeriesCard>().apply {
            initialCache?.works?.let(::addAll)
        }
    }
    var loading by remember(userId) { mutableStateOf(initialCache == null) }
    // 接口异常（不是"没有作品"）：要区分开，别把失败显示成空列表
    var loadError by remember(userId) { mutableStateOf(false) }

    LaunchedEffect(userId, reload) {
        val samePerson = UiMemo.creatorId == userId
        if (!samePerson) {
            UiMemo.creatorId = userId
            runCatching { UiMemo.creatorGrid.requestScrollToItem(0) }
        }
        if (reload == 0) {
            CreatorCache.get(userId)?.let { cached ->
                profile = cached.profile
                works.clear()
                works.addAll(cached.works)
                loading = false
                loadError = false
                return@LaunchedEffect
            }
        }
        works.clear()
        profile = null
        loading = true
        loadError = false
        val p = runInterruptible(Dispatchers.IO) { runCatching { Api.creatorProfile(userId) }.getOrNull() }
        profile = p
        // 作品列表：按 cursor 翻页拉全（每页 18 部）。
        // 只拉第一页的话，出品方这种十几二十部的账号会少一大截。
        val all = mutableListOf<SeriesCard>()
        var cursor = ""
        var guard = 0
        var failed = false
        while (guard++ < 12) {
            val page = runInterruptible(Dispatchers.IO) {
                runCatching { Api.creatorWorks(userId, cursor) }.getOrNull()
            }
            if (page == null) { failed = true; break }
            all.addAll(page.cards)
            if (!page.hasMore || page.cursor.isEmpty() || page.cursor == cursor) break
            cursor = page.cursor
        }
        var w: List<SeriesCard> = all
        // 演员不是创作者账号，「用户发帖」接口对他们永远是空的。
        // 平台没有「参演作品」接口，能拿到剧的路只剩按名字搜（tab_type=11）。
        // 注意：只有**真的没有数据**时才走这条兜底；接口报错要走报错态，
        // 不能悄悄给个搜索缩水结果（之前出品方只显示 4 部就是被这条吞掉的）。
        val name = p?.name.orEmpty()
        if (w.isEmpty() && !failed && name.isNotBlank() && !name.startsWith("用户")) {
            w = runInterruptible(Dispatchers.IO) {
                runCatching { Api.searchPage(name, 0, "", "11").cards }
                    .getOrDefault(emptyList())
                    .filter { it.episodeCount > 0 }
            }
        }
        works.clear()
        works.addAll(w)
        loadError = failed && w.isEmpty()
        if (!failed && (p != null || w.isNotEmpty())) {
            CreatorCache.put(userId, p, w)
        }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader(
            title = profile?.name ?: "演职员",
            subtitle = profile?.desc,
            trailing = { ListChip("返回", selected = false) { onBack() } },
        )
        when {
            loading -> ListStatusBox(loading = true, error = null)
            loadError -> ListStatusBox(
                loading = false,
                error = "作品列表没加载出来（接口异常）",
                onRetry = { loading = true; reload++ },
            )
            works.isEmpty() -> ListStatusBox(
                loading = false, error = null, empty = true,
                emptyText = "暂无可播放的参演作品",
            )
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(5),
                state = UiMemo.creatorGrid,
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                gridItems(works, key = { it.seriesId + it.title }) { card ->
                    ListFocusFrame(Modifier.fillMaxWidth()) {
                        SeriesCardView(
                            card = card,
                            modifier = Modifier.fillMaxWidth(),
                            emphasis = isTv,
                            onClick = { onOpen(card.seriesId) },
                        )
                    }
                }
            }
        }
    }
}


/** 只取时:分（本地时区），给「数据 17:52 拉取」这类文案用。 */
internal fun hmOf(ts: Long): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))

/**
 * 找剧筛选行归一化：**与 PC 端完全一致的内容与顺序**（用户要求两端一字一句对齐）。
 *
 * PC 的筛选行顺序是 体裁→主题→设定→背景→推荐→受众→时间→长度→状态
 * （见 PC `filter-panel.tsx` 的 ROW_FILTER_KEYS 顺序），而服务端面板下发
 * 的顺序是 体裁→主题→设定→背景→推荐→受众→状态→时间，且**不下发「长度」行**。
 * 这里统一按 PC 顺序重排，并补上长度兜底（option id 与 PC 的
 * withDurationFallback 完全相同，服务端 select_items.duration 必认）。
 */
internal val PC_FILTER_ROW_ORDER = listOf(
    "genre", "category_dim_theme", "category_dim_role", "category_dim_epoch",
    "sort", "gender", "creation_status", "online_time",
)

internal fun normalizeFilterRows(rows: MutableList<FilterRow>) {
    // 只做排序，不再补「长度」行：那三个 id（duration_0_60…）上游根本没有，
    // 选中必空，等于给用户埋了个「一点就 0 条」的假筛选项（PC 端没有这行）。
    val sorted = rows.sortedBy {
        val i = PC_FILTER_ROW_ORDER.indexOf(it.key)
        if (i < 0) PC_FILTER_ROW_ORDER.size else i
    }
    rows.clear()
    rows.addAll(sorted)
}
