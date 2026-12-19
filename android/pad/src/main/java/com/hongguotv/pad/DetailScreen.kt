package com.hongguotv.pad

import androidx.compose.foundation.background
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.border
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 详情页（按原版 2.2.1 布局还原）：
 * 顶部「← 标题」→ 头部（封面 + 元信息行 + 标签 + 按钮行）→ 备案号 →
 * 简介（两行折叠 + 展开）→ 演职员圆头像 → 「选集 N / 剧评 / 相关推荐 N」三 tab。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class, ExperimentalCoroutinesApi::class)
@Composable
fun DetailScreen(
    seriesId: String,
    onBack: () -> Unit,
    onPlay: (String, Int, Long) -> Unit,
    onCreator: (String) -> Unit,
    /** 相关推荐 → 另一部剧：正常压栈（不同剧，返回要逐级退）。 */
    onOpen: (String) -> Unit = {},
    /**
     * 本剧「其它季」切换：同一个详情页在翻季，复用当前这层栈（替换 seriesId），
     * 不再层层压栈。否则从第 1 季点到第 10 季，返回要按 10 次才能回到来源页。
     */
    onOpenSeason: (String) -> Unit = onOpen,
) {
    // 全部按 seriesId 记住：详情页「相关推荐 → 另一部剧」是同一个 when 分支、
    // 同一个调用点，Compose 会复用组合槽。不加 key 的话收藏/预约/追更/当前 tab/
    // 简介展开这些状态会从上一部剧原样带过来（看着像新剧已收藏、剧评 tab 空的）。
    var detail by remember(seriesId) { mutableStateOf<SeriesDetail?>(null) }
    var error by remember(seriesId) { mutableStateOf<String?>(null) }
    var loading by remember(seriesId) { mutableStateOf(true) }
    var accountStatusLoading by remember(seriesId) { mutableStateOf(Store.loggedIn) }
    var accountStatusError by remember(seriesId) { mutableStateOf(false) }
    var statusRetry by remember(seriesId) { mutableStateOf(0) }
    var introExpanded by remember(seriesId) { mutableStateOf(false) }
    var favorite by remember(seriesId) {
        mutableStateOf(!Store.loggedIn && Store.contains(Store.KEY_FAVORITE, seriesId))
    }
    var followed by remember(seriesId) {
        mutableStateOf(!Store.loggedIn && Store.contains(Store.KEY_FOLLOW, seriesId))
    }
    var relatedGroups by remember(seriesId) { mutableStateOf<List<RelatedGroup>>(emptyList()) }
    /** 同一部剧的全部季（plan 接口）；相关推荐会漏季，这里单独补一份完整的 */
    var seasons by remember(seriesId) { mutableStateOf<List<SeasonRef>>(emptyList()) }
    // 登录态的收藏/追更/预约状态与详情并行拉最新；未登录时本地 Store 是权威来源。
    var reservedIds by remember(seriesId) {
        mutableStateOf(if (Store.loggedIn) emptySet() else Store.ids(Store.KEY_RESERVE).toSet())
    }
    var reviews by remember(seriesId) { mutableStateOf<List<ReviewItem>>(emptyList()) }
    /** 评分/人数（剧评接口 extra，与 PC 同源） */
    var reviewScore by remember(seriesId) { mutableStateOf("") }
    var reviewScoreCount by remember(seriesId) { mutableStateOf(0) }
    /** 剧评总数（PC 的 tab 上会显示「剧评 2109」） */
    var reviewTotal by remember(seriesId) { mutableStateOf(0) }
    // 页签与滚动位置跨页面保留：从播放返回时回到「选集」原来那一段
    var tab by remember(seriesId) {
        mutableStateOf(
            if (UiMemo.detailTabSeries == seriesId) UiMemo.detailTab else 0,
        )
    }
    LaunchedEffect(tab) {
        UiMemo.detailTabSeries = seriesId
        UiMemo.detailTab = tab
    }
    // 续播集数：初始取本地，进页后再用官方历史刷新一次（主号在手机上看过也能续上）
    var resumeIdx by remember(seriesId) { mutableStateOf(0) }
    var actionMsg by remember(seriesId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // 滚动触发阈值：焦点元素底边超过"视口高度 − 下边距(96dp)"才向下滚动；
    // 顶部区(返回/继续看/收藏/追更/出品方/展开)都在阈值线以上 → 不滚、页面不动。
    // 用自定义 BringIntoViewSpec 接管"聚焦自动滚动"，不再默认把页面往上抬。
    val detailThresholdPx = with(LocalDensity.current) { 96.dp.toPx() }
    val detailBringSpec = remember(detailThresholdPx) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                val limit = containerSize - detailThresholdPx
                return when {
                    size > containerSize -> offset                      // 元素比视口还高：露出顶部
                    offset < 0f -> offset                                // 在视口上方：向上滚露出
                    offset + size > limit -> (offset + size) - limit     // 接近/低于底部阈值才向下滚
                    else -> 0f                                           // 顶部区内：不滚
                }
            }
        }
    }

    // 焦点回到顶部区（返回/继续看/收藏/追更/展开）时，主动把整页滚回顶部，
    // 确保标题/封面/简介完整可见（顶部非焦点内容不会被焦点顺序带出来，这是"上不去顶部"的根因）。
    fun detailScrollTop() {
        scope.launch { runCatching { UiMemo.detailScroll.scrollTo(0) } }
    }

    /**
     * 相关推荐卡片上的预约开关。
     *
     * 乐观更新：先改本地 UI，再打服务端；服务端不认就整体回滚并给提示
     * （未登录时只存本地，提示去登录）。
     */
    fun toggleReserveOnCard(card: SeriesCard) {
        val on = !reservedIds.contains(card.seriesId)
        // 乐观更新：唯一状态 reservedIds + 本地缓存（明确 set，不翻转），所有入口同步
        reservedIds = if (on) reservedIds + card.seriesId else reservedIds - card.seriesId
        Store.setCard(Store.KEY_RESERVE, card, on)
        // 记录/清除本机预约时刻（预约页「待上线」按最近预约排前）
        if (on) Store.markReserveTime(card.seriesId) else Store.clearReserveTime(card.seriesId)
        if (!Store.loggedIn) {
            // 未登录：纯本机预约，不回滚、不撒谎
            ReserveUi.onToggled(card, on)
            actionMsg = if (on) "未登录，已在本机预约，登录后自动同步" else "已取消预约"
            return
        }
        scope.launch {
            val ok = runInterruptible(Dispatchers.IO) {
                runCatching { ShelfRepository.toggle(ShelfKind.Reserve, card.seriesId, on) }.getOrDefault(false)
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    ReserveUi.onToggled(card, on)
                    actionMsg = if (on) "已预约，上线会在「预约」里提醒你" else "已取消预约"
                } else {
                    // 登录态写失败：整体回滚（UI+本地一起回到原状态）
                    reservedIds = if (on) reservedIds - card.seriesId else reservedIds + card.seriesId
                    Store.setCard(Store.KEY_RESERVE, card, !on)
                    actionMsg = "预约没同步成功，检查网络后重试"
                }
            }
        }
    }

    // TV：进详情页自动把焦点放到「播放」上。否则遥控器一进来没有落点，
    // 第一下按方向键会落到「展开」这种次要控件上，用户以为界面卡了。
    //
    // 必须等 loading 结束再请求：详情还在加载时播放按钮根本没组合，
    // 这时 requestFocus 会抛「FocusRequester is not initialized」，
    // 被 runCatching 吞掉，表现就是「进页面没有焦点」（第一次就踩了这个）。
    val playFocus = remember { FocusRequester() }
    var pendingFocusEpisode by remember(seriesId) { mutableStateOf(DetailFocusMemory.take(seriesId)) }
    // 进新剧（seriesId 变化）把详情滚动归 0：UiMemo.detailScroll 是全局的，
    // 可能留着上一部滚到的位置 → 进页就"早滚"。归 0 保证进页从顶部开始、标题可见。
    LaunchedEffect(seriesId) {
        runCatching { UiMemo.detailScroll.scrollTo(0) }
    }
    // 本次进入页面还没补过焦点。**只有补成功了才清**，不是尝试一次就清。
    var needAutoFocus by remember(seriesId) { mutableStateOf(pendingFocusEpisode == null) }
    // 本页（含所有子控件）此刻是否已经有焦点。控制条、选集按钮、侧栏之外的地方
    // 拿到焦点都算；只有「完全没有落点」时才去补。
    var hasAnyFocus by remember(seriesId) { mutableStateOf(false) }
    val anyFocusNow by rememberUpdatedState(hasAnyFocus)
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    // 进页焦点落「继续看第X集」按钮（它本就在第一屏可见）；沿用「onPlaced + 成功才清标记 +
    // 首帧短轮询」保证有效焦点、不被中途抢回。聚焦成功后把 detailScroll 归 0——聚焦可能触发
    // scroll-to-reveal 把页面滚一下，归 0 后因按钮在第一屏仍可见，焦点不会丢、也不会反复滚。
    val autoFocusPlay: () -> Unit = {
        if (isTv && needAutoFocus && !anyFocusNow) {
            if (runCatching { playFocus.requestFocus() }.isSuccess) {
                needAutoFocus = false
                scope.launch { runCatching { UiMemo.detailScroll.scrollTo(0) } }
            }
        }
    }
    LaunchedEffect(pendingFocusEpisode) {
        if (pendingFocusEpisode != null) tab = 0
    }
    LaunchedEffect(needAutoFocus) {
        if (!isTv || !needAutoFocus) return@LaunchedEffect
        repeat(20) {
            autoFocusPlay()
            if (!needAutoFocus || anyFocusNow) return@LaunchedEffect
            delay(80)
        }
    }
    // 兜底轮询：旧焦点释放有一次延迟，onPlaced 那一下可能被挡掉；每 120ms 试一次最多 2.4s。
    LaunchedEffect(seriesId) {
        if (!isTv) return@LaunchedEffect
        repeat(40) {
            if (!needAutoFocus || anyFocusNow) return@LaunchedEffect
            autoFocusPlay()
            if (!needAutoFocus || anyFocusNow) return@LaunchedEffect
            kotlinx.coroutines.delay(120)
        }
    }

    var detailRetry by remember(seriesId) { mutableStateOf(0) }
    LaunchedEffect(seriesId, detailRetry) {
        loading = true
        error = null
        detail = null
        relatedGroups = emptyList()
        seasons = emptyList()
        reviews = emptyList()
        reviewScore = ""
        reviewScoreCount = 0
        reviewTotal = 0
        actionMsg = null

        val d = withTimeoutOrNull(15_000L) {
            runInterruptible(Dispatchers.IO) {
                runCatching { Api.fetchSeriesDetailFresh(seriesId) }.getOrNull()
            }
        }
        if (d == null) {
            error = "详情没加载出来（网络问题）"
            loading = false
            return@LaunchedEffect
        }
        detail = d
        followed = if (Store.loggedIn) d.followed else Store.contains(Store.KEY_FOLLOW, seriesId)
        resumeIdx = Store.progress(seriesId)
        if (d.onlineSubscribed && seriesId !in reservedIds) {
            reservedIds = reservedIds + seriesId
        }
        if (!Store.loggedIn || (!accountStatusLoading && !accountStatusError)) {
            val card = cardOf(d)
            Store.setCard(Store.KEY_FAVORITE, card, favorite)
            Store.setCard(Store.KEY_RESERVE, card, seriesId in reservedIds)
            Store.setCard(Store.KEY_FOLLOW, card, followed)
            Store.setCard(Store.KEY_LIKE, card, d.hasDigg)
        }
        loading = false

        // 详情页打开就预热前 2 集：VVC 集会在服务端后台转码，
        // 用户看完简介再点播放时大概率已经命中缓存。
        d?.let { dd ->
            launch(Dispatchers.IO) {
                dd.episodes.take(2).forEach { ep ->
                    // 低优先级预热：全局并发≤2 + 失败退避（空档位=转码中，不算失败）
                    PrefetchGuard.prefetch("warm:${ep.vid}") {
                        runCatching { PlaybackApi.tiers(ep.vid, priority = false) }.getOrNull()
                    }
                }
            }
        }

        // ---- 以下是页面已经显示之后才补的数据，全部后台跑 ----
        launch {
            relatedGroups = runInterruptible(Dispatchers.IO) {
                runCatching { Api.relatedSeries(seriesId) }.getOrDefault(emptyList())
            }
        }
        // 上游的相关推荐是推荐位，会漏季（《全球躲猫猫》五季只给了 1/3/4/5/6），
        // 季清单单独问 plan 接口，保证每一季都点得到
        launch {
            seasons = runInterruptible(Dispatchers.IO) {
                val own = runCatching { SeasonService.list(seriesId) }.getOrDefault(emptyList())
                if (own.isEmpty()) {
                    own
                } else {
                    // 有些剧在平台上是两套独立合集，各自只收录一部分季（第一套有 1/3/4/5/6，
                    // 第二季只存在于另一套）。缺号就按「主创名字有交集」去另一套里补回来。
                    val names = d.creators.map { it.name }.filter { it.isNotBlank() }.toSet()
                    val extra = runCatching {
                        SeasonService.fillMissing(seriesId, d.title, own, names)
                    }.getOrDefault(emptyList())
                    (own + extra).sortedBy { it.index }
                }
            }
        }
        launch {
            reviews = runInterruptible(Dispatchers.IO) {
                runCatching { Api.reviews(seriesId, 10) }.getOrNull().also { rp -> reviewScore = rp?.score.orEmpty(); reviewScoreCount = rp?.scoreCount ?: 0; reviewTotal = rp?.total ?: 0 }?.items.orEmpty()
            }
        }
    }

    LaunchedEffect(seriesId, statusRetry) {
        if (!Store.loggedIn) {
            favorite = Store.contains(Store.KEY_FAVORITE, seriesId)
            followed = Store.contains(Store.KEY_FOLLOW, seriesId)
            reservedIds = Store.ids(Store.KEY_RESERVE).toSet()
            accountStatusError = false
            accountStatusLoading = false
            return@LaunchedEffect
        }
        accountStatusLoading = true
        accountStatusError = false
        val (freshFavoriteIds, freshReserveIds) = coroutineScope {
            val favorites = async {
                withTimeoutOrNull(15_000L) {
                    runInterruptible(Dispatchers.IO) {
                        runCatching { Api.shelfIdsOrNull() }.getOrNull()
                    }
                }
            }
            val reserves = async {
                withTimeoutOrNull(15_000L) {
                    runInterruptible(Dispatchers.IO) {
                        runCatching { Api.reserveIdsOrNull() }.getOrNull()
                    }
                }
            }
            favorites.await() to reserves.await()
        }
        if (freshFavoriteIds == null || freshReserveIds == null) {
            accountStatusError = true
            accountStatusLoading = false
            return@LaunchedEffect
        }
        favorite = seriesId in freshFavoriteIds
        reservedIds = if (detail?.onlineSubscribed == true && seriesId !in freshReserveIds) {
            freshReserveIds + seriesId
        } else {
            freshReserveIds
        }
        accountStatusLoading = false
        detail?.let { fresh ->
            val card = cardOf(fresh)
            Store.setCard(Store.KEY_FAVORITE, card, favorite)
            Store.setCard(Store.KEY_RESERVE, card, seriesId in reservedIds)
            Store.setCard(Store.KEY_FOLLOW, card, followed)
            Store.setCard(Store.KEY_LIKE, card, fresh.hasDigg)
        }
    }

    LaunchedEffect(seriesId) {
        if (!Store.loggedIn) return@LaunchedEffect
        val remoteHistory = withTimeoutOrNull(15_000L) {
            runInterruptible(Dispatchers.IO) {
                runCatching { Api.officialHistory(1) }.getOrNull()
            }
        }
        if (!remoteHistory.isNullOrEmpty()) {
            Store.mergeHistory(remoteHistory)
            Store.progress(seriesId).takeIf { it > 0 }?.let { resumeIdx = it }
        }
    }

    val d = detail
    if (d == null) {
        Box(Modifier.fillMaxSize()) {
            StatusBox(loading = loading, error = error, onRetry = { loading = true; detailRetry++ })
        }
        return
    }
    if (loading && detail == null) {
        Box(Modifier.fillMaxSize()) { StatusBox(loading = true, error = null) }
        return
    }

    val episodes = d.episodes
    val resumeIndex = (if (resumeIdx > 0) resumeIdx else Store.progress(seriesId))
        .coerceIn(1, episodes.size.coerceAtLeast(1))
    // 续播秒数：历史行正好是这一集时带上，详情页按钮也能从上次停下的地方接
    val resumeRow = Store.history().firstOrNull { it.optString("seriesId") == seriesId }
    val resumePosition = if (resumeRow?.optInt("episode", 0) == resumeIndex) {
        resumeRow.optLong("positionMs", 0L)
    } else 0L
    val statusReady = !Store.loggedIn || (!accountStatusLoading && !accountStatusError)
    val metaLine = listOfNotNull(
        // 评分优先用剧评接口的（PC 同源）；detail 的 score 只作兜底
        (reviewScore.ifEmpty { d.score }).takeIf { it.isNotBlank() && it != "0" }?.let { s ->
            if (reviewScoreCount > 0) "${s}分 ${formatCount(reviewScoreCount.toString())}人评分" else "${s}分"
        },
        d.hotScore.takeIf { it.isNotBlank() }?.let { "热度值${formatCount(it)}" },
        d.playCount.takeIf { it.isNotBlank() }?.let { "${formatCount(it)}播放" },
        d.followedCount.takeIf { it.isNotBlank() }?.let { "${formatCount(it)}人追" },
        d.diggCount.takeIf { it.isNotBlank() && it != "0" }?.let { "${formatCount(it)}赞" },
        "共${if (d.episodeCount > 0) d.episodeCount else episodes.size}集",
    ).joinToString(" · ")

    Box(
        Modifier
            .fillMaxSize()
            // **必须裁切**：沉浸背景的封面用了 scale(1.25f) 放大铺底，
            // 不裁切会溢出内容区、盖到左侧导航栏上（实测：详情页侧栏
            // 「开心果」和全部导航图标被一层模糊图蒙住看不见）
            .clipToBounds()
            .onFocusChanged { hasAnyFocus = it.hasFocus },
    ) {
        // 沉浸式封面背景（与 PC 详情页 1:1 同款配方）：封面放大 1.25 +
        // 32dp 高斯模糊铺满整页，卡面色 63.5% 遮罩向下融入页面底色。
        // 原来 TV 详情是纯黑背景，与 PC 的「封面色彩弥漫页头」差异明显。
        if (d.cover.isNotEmpty()) {
            AsyncImage(
                model = Api.imgProxy(d.cover),
                contentDescription = null,
                modifier = Modifier
                    .matchParentSize()
                    .scale(1.25f)
                    .blur(32.dp),
                contentScale = ContentScale.Crop,
            )
        }
        Box(
            Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        0f to Panel.copy(alpha = 0.72f),
                        0.35f to Panel.copy(alpha = 0.72f),
                        1f to Bg,
                    ),
                ),
        )
    Column(Modifier.fillMaxSize()) {
        // ---------- 顶栏：← 返回（**PC 同款独立一行，无标题**）----------
        // PC 的标题在封面右侧的信息区里，顶栏只有「← 返回」。
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 24.dp, top = 12.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .height(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Panel)
                    .onFocusChanged { if (it.isFocused) detailScrollTop() }
                    .clickable { onBack() }
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "← 返回",
                    color = TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // ---------- 整页一个滚动容器：封面/标题/按钮排/简介/选集/相关 全在同一滚动流，上下一齐浮 ----------
        // 用自定义 BringIntoViewSpec 调低滚动阈值：焦点在顶部区时不下滚，接近视口底部才跟随。
        CompositionLocalProvider(LocalBringIntoViewSpec provides detailBringSpec) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(UiMemo.detailScroll)
                .padding(horizontal = 24.dp),
        ) {
            // ---------- 头部：封面 + 元信息 + 按钮 ----------
            Row {
                Box(
                    Modifier
                        .width(108.dp)
                        .aspectRatio(0.72f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(CoverPlaceholder),
                ) {
                    AsyncImage(
                        model = Api.imgProxy(d.cover),
                        contentDescription = d.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    // 标题（PC 同款：在封面右侧信息区最上方，大字号）
                    Text(
                        d.title,
                        color = TextMain,
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    // stats 行（**PC 同款结构**）：评分大数字 + N人评分 →
                    // 火焰图标 + 红果热度值X万 → X人追剧 → 全X集。
                    // 原来是一整串「9.2分 4万人评分 · 热度值6354万 · …」纯文字，
                    // PC 是分段带图标、数字用「万」单位的。
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val scoreText = reviewScore.ifEmpty { d.score }
                        if (scoreText.isNotBlank() && scoreText != "0") {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                Text(
                                    scoreText,
                                    color = Star,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (reviewScoreCount > 0) {
                                    Text(
                                        "${formatCount(reviewScoreCount.toString())}人评分",
                                        color = TextDim,
                                        fontSize = 16.sp,
                                    )
                                }
                            }
                        }
                        if (d.hotScore.isNotBlank()) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FlameIcon(12.dp)
                                Text(
                                    "红果热度值${formatCountPrecise(d.hotScore)}",
                                    color = Warm,
                                    fontSize = 16.sp,
                                )
                            }
                        }
                        if (d.followedCount.isNotBlank()) {
                            Text(
                                "${formatCountPrecise(d.followedCount)}人追剧",
                                color = TextDim,
                                fontSize = 16.sp,
                            )
                        }
                        Text(
                            "全${if (d.episodeCount > 0) d.episodeCount else episodes.size}集",
                            color = TextDim,
                            fontSize = 16.sp,
                        )
                        // 播放次数（PC 同款 stats 行末位：「1129万次播放」）
                        if (d.playCount.isNotBlank()) {
                            Text(
                                "${formatCountPrecise(d.playCount)}次播放",
                                color = TextDim,
                                fontSize = 16.sp,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    // 徽标行（PC 同款）：「全544集」是有背景的胶囊，题材标签跟在后面
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(PanelHi)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                "全${if (d.episodeCount > 0) d.episodeCount else episodes.size}集",
                                color = TextMain,
                                fontSize = 15.sp,
                            )
                        }
                        d.tags.take(3).forEach { tag ->
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(PanelHi)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            ) {
                                Text(tag, color = TextDim, fontSize = 15.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    // 简介（PC 同款位置：徽标行下方、出品方上方）
                    if (d.intro.isNotBlank()) {
                        Text(
                            d.intro,
                            color = TextDim,
                            fontSize = 17.sp,
                            lineHeight = 26.sp,
                            maxLines = if (introExpanded) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (d.intro.length > 46) {
                            Spacer(Modifier.height(6.dp))
                            Box(
                                Modifier
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(PanelHi)
                                    .onFocusChanged { if (it.isFocused) detailScrollTop() }
                                    .clickable { introExpanded = !introExpanded }
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    if (introExpanded) "收起简介 ▲" else "展开完整简介 ▼",
                                    color = TextMain,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    // 出品方（PC 同款：**横排小卡**——圆形小头像 + 名字 + 「出品方」，
                    // 原来 TV 是竖排大卡（56dp 头像占很大空间），与 PC 差异明显）
                    if (d.creators.isNotEmpty()) {
                        androidx.compose.foundation.layout.FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            d.creators.take(6).forEach { c ->
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Panel)
                                        .clickable { onCreator(c.id) }
                                        .onFocusChanged { if (it.isFocused) detailScrollTop() }
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Column {
                                        Text(
                                            c.name,
                                            color = TextMain,
                                            fontSize = 15.sp,
                                            maxLines = 1,
                                        )
                                        Text(
                                            if (c.role.isNotBlank()) c.role else "出品方",
                                            color = TextDim,
                                            fontSize = 15.sp,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                    /**
                     * 未上线（episode_cnt=0 / 没有分集）的剧：主按钮就是「预约」，
                     * 播放键不给（点了也是空播放器）。上线后再回来这里会自动变成播放。
                     */
                    if (d.upcoming) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            when {
                                statusReady -> {
                                    Box(
                                        Modifier
                                            .height(48.dp)
                                            .focusRequester(playFocus)
                                            .onPlaced { autoFocusPlay() }
                                            .onFocusChanged { if (it.isFocused) detailScrollTop() }
                                            .clickable { toggleReserveOnCard(cardOf(d)) }
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (seriesId in reservedIds) PanelHi else Red)
                                            .padding(horizontal = 18.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            if (seriesId in reservedIds) "✓ 已预约 · 上线提醒" else "＋ 预约上线提醒",
                                            color = if (seriesId in reservedIds) TextDim else Color.White,
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                    MetaChip(if (favorite) "★ 已收藏" else "☆ 收藏", active = favorite, activeColor = Star, onFocused = { detailScrollTop() }) {
                                        val next = !favorite
                                        favorite = next
                                        Store.toggleCard(Store.KEY_FAVORITE, cardOf(d))
                                        scope.launch {
                                            val ok = runInterruptible(Dispatchers.IO) {
                                                runCatching { ShelfRepository.toggle(ShelfKind.Favorite, seriesId, next) }
                                                    .getOrDefault(false)
                                            }
                                            if (!ok) withContext(Dispatchers.Main) {
                                                favorite = !next
                                                Store.toggleCard(Store.KEY_FAVORITE, cardOf(d))
                                                actionMsg = if (Store.loggedIn) {
                                                    "收藏没同步成功，检查网络后重试"
                                                } else {
                                                    "未登录，收藏只保存在本机"
                                                }
                                            }
                                        }
                                    }
                                }
                                accountStatusLoading -> StatusChipPlaceholder("正在同步预约与收藏状态…")
                                else -> MetaChip(
                                    "预约/收藏状态未同步 · 重试",
                                    active = true,
                                    activeColor = Warm,
                                    onFocused = { detailScrollTop() },
                                ) { statusRetry++ }
                            }
                        }
                    } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier
                                .height(48.dp)
                                // focusRequester 必须在 clickable 外层（clickable 内部才是 focusTarget）
                                .focusRequester(playFocus)
                                // 主按钮第一次真正上屏时给一次焦点（进页焦点=继续看）
                                .onPlaced { autoFocusPlay() }
                                .onFocusChanged { if (it.isFocused) detailScrollTop() }
                                // clickable 在外、clip 在内：焦点框画在 clickable 层，不会被圆角裁掉
                                .clickable {
                                    DetailFocusMemory.remember(seriesId, resumeIndex)
                                    onPlay(seriesId, resumeIndex, resumePosition)
                                }
                                .clip(RoundedCornerShape(8.dp))
                                .background(Red)
                                .padding(horizontal = 18.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (resumeIndex > 1) "继续看第 $resumeIndex 集" else "从第 1 集开始",
                                color = Color.White,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        when {
                            statusReady -> {
                                MetaChip(if (favorite) "★ 已收藏" else "☆ 收藏", active = favorite, activeColor = Star, onFocused = { detailScrollTop() }) {
                                    val next = !favorite
                                    favorite = next
                                    Store.toggleCard(Store.KEY_FAVORITE, cardOf(d))
                                    scope.launch {
                                        val ok = runInterruptible(Dispatchers.IO) {
                                            runCatching { ShelfRepository.toggle(ShelfKind.Favorite, seriesId, next) }.getOrDefault(false)
                                        }
                                        if (!ok) withContext(Dispatchers.Main) {
                                            favorite = !next
                                            Store.toggleCard(Store.KEY_FAVORITE, cardOf(d))
                                            actionMsg = if (Store.loggedIn) "收藏没同步成功，检查网络后重试" else "未登录，收藏只保存在本机"
                                        }
                                    }
                                }
                                MetaChip(if (followed) "♥ 已追更" else "♡ 追更", active = followed, activeColor = Color(0xFFFF4D4F), onFocused = { detailScrollTop() }) {
                                    val next = !followed
                                    followed = next
                                    Store.toggleCard(Store.KEY_FOLLOW, cardOf(d))
                                    scope.launch {
                                        val ok = runInterruptible(Dispatchers.IO) {
                                            runCatching { ShelfRepository.toggle(ShelfKind.Follow, seriesId, next) }.getOrDefault(false)
                                        }
                                        if (!ok) withContext(Dispatchers.Main) {
                                            followed = !next
                                            Store.toggleCard(Store.KEY_FOLLOW, cardOf(d))
                                            actionMsg = if (Store.loggedIn) "追更没同步成功，检查网络后重试" else "未登录，追更只保存在本机"
                                        }
                                    }
                                }
                            }
                            accountStatusLoading -> StatusChipPlaceholder("正在同步收藏与追更状态…")
                            else -> MetaChip(
                                "收藏/追更状态未同步 · 重试",
                                active = true,
                                activeColor = Warm,
                                onFocused = { detailScrollTop() },
                            ) { statusRetry++ }
                        }
                    }
                }
            }

            // ---------- 备案号（PC 同款位置：按钮行下方、tab 上方） ----------
            if (d.recordNumber.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                Text(d.recordNumber, color = RecordDim, fontSize = 12.sp)
            }

            // ---------- 本剧系列：顶部胶囊行（PC 样式；含待上线季 count=0）----------
            if (seasons.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("本剧系列", color = TextDim, fontSize = 12.sp)
                    Spacer(Modifier.width(12.dp))
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        seasons.forEach { s ->
                            val cur = s.seriesId == seriesId
                            val label = (if (s.index > 0) "第 ${s.index} 季" else s.title) +
                                (if (s.count > 0) " · ${s.count} 集" else "")
                            if (cur) {
                                EpisodeChoiceChip(
                                    text = label,
                                    selected = true,
                                    enabled = false,
                                    onClick = {},
                                )
                            } else if (s.count <= 0) {
                                if (statusReady) {
                                    val reservedThis = reservedIds.contains(s.seriesId)
                                    EpisodeChoiceChip(
                                        text = label + (if (reservedThis) " · 已预约" else " · 预约"),
                                        selected = reservedThis,
                                        onClick = {
                                            toggleReserveOnCard(
                                                SeriesCard(
                                                    seriesId = s.seriesId,
                                                    title = s.title,
                                                    cover = s.cover,
                                                    episodeCount = s.count,
                                                    season = s.index.takeIf { it > 0 }?.toString(),
                                                    fromOther = s.fromOther,
                                                    upcoming = true,
                                                )
                                            )
                                        },
                                    )
                                } else {
                                    EpisodeChoiceChip(
                                        text = label + if (accountStatusLoading) " · 预约状态同步中" else " · 预约状态未同步",
                                        selected = false,
                                        enabled = false,
                                        onClick = {},
                                    )
                                }
                            } else {
                                EpisodeChoiceChip(
                                    text = label,
                                    selected = false,
                                    onClick = { onOpenSeason(s.seriesId) },
                                )
                            }
                        }
                    }
                }
            }

            // ---------- 三 tab：选集 N / 剧评 N / 相关推荐 N ----------
            // 和 PC 版完全一致：相关推荐直接用上游原始分组（「相关作品」「猜你喜欢」），
            // 不剔除本剧各季——「相关作品」栏本就该显示本剧其它季（未上线的季自带预约按钮）。
            // tab 数字按原始数量算（与内容一致，不再出现"数字有、内容空"）。
            val relatedCount = relatedGroups.sumOf { it.items.size }
            // **PC 同款：外框容器 + 选中胶囊**（PC 的 TabsList 是 bg-muted 圆角
            // 容器，选中 trigger 更亮一档）。之前误判去掉了外框，特写对比确认
            // PC 确实有那一圈，已改回：外框 Panel、选中项 PanelHi。
            Spacer(Modifier.height(18.dp))
            Row(
                Modifier
                    .background(Panel, RoundedCornerShape(10.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TabTitle("选集 ${episodes.size}", tab == 0) { tab = 0 }
                TabTitle(if (reviewTotal > 0) "剧评 $reviewTotal" else "剧评", tab == 1) { tab = 1 }
                TabTitle(
                    if (relatedCount > 0) "相关推荐 $relatedCount" else "相关推荐",
                    tab == 2,
                ) { tab = 2 }
            }
            Spacer(Modifier.height(12.dp))

            when (tab) {
                0 -> androidx.compose.runtime.key(seriesId) {
                    EpisodeGrid(
                        episodes = episodes,
                        activeIndex = resumeIndex - 1,
                        focusEpisode = pendingFocusEpisode,
                        onFocusConsumed = { pendingFocusEpisode = null },
                        onFocusUnavailable = {
                            pendingFocusEpisode = null
                            needAutoFocus = true
                        },
                        onPick = { i ->
                            DetailFocusMemory.remember(seriesId, i + 1)
                            onPlay(seriesId, i + 1, 0L)
                        },
                    )
                }
                1 -> ReviewsBlock(
                    reviews, reviewScore, reviewScoreCount,
                    canPost = Store.loggedIn,
                    onPost = { text, stars ->
                        scope.launch {
                            val ok = runInterruptible(Dispatchers.IO) {
                                runCatching { Api.sendSeriesReview(seriesId, text, stars * 2) }
                                    .getOrDefault(false)
                            }
                            if (ok) {
                                val rp = runInterruptible(Dispatchers.IO) {
                                    runCatching { Api.reviews(seriesId, 10) }.getOrNull()
                                }
                                if (rp != null) {
                                    reviews = rp.items
                                    reviewScore = rp.score
                                    reviewScoreCount = rp.scoreCount
                                    reviewTotal = rp.total
                                }
                                actionMsg = "剧评已发布"
                            } else {
                                actionMsg = "发布失败：先登录再发剧评"
                            }
                        }
                    },
                )
                else -> {
                    // 与 PC 一致：直接渲染原始相关分组（相关作品含本剧各季+猜你喜欢）
                    RelatedBlock(
                        groups = relatedGroups,
                        reservedIds = reservedIds,
                        reservationStatusReady = statusReady,
                        reservationStatusLoading = accountStatusLoading,
                        onOpen = onOpen,
                        onReserve = { toggleReserveOnCard(it) },
                    )
                }
            }
            Spacer(Modifier.height(30.dp))
        }
        } // CompositionLocalProvider(LocalBringIntoViewSpec)
    }

        /**
         * 操作反馈：浮在屏幕底部，2.6 秒自动消失。
         *
         * 之前这行文案写在按钮下面，在「相关推荐」里点卡片上的预约时，
         * 提示会飘在屏幕上方看不见的地方 —— 用户以为没反应。
         */
        actionMsg?.let { msg ->
            LaunchedEffect(msg) {
                delay(2600)
                if (actionMsg == msg) actionMsg = null
            }
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 34.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xE6101013))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            ) {
                Text(msg, color = Color.White, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun TabTitle(text: String, selected: Boolean, onClick: () -> Unit) {
    // PC 同款：外框由调用处提供（Panel），选中项是**更亮一档的 PanelHi 胶囊**。
    Box(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) PanelHi else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (selected) TextMain else TextDim,
            fontSize = if (selected) 18.sp else 17.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun StatusChipPlaceholder(text: String) {
    Box(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Panel)
            .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(8.dp))
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = TextDim, fontSize = 16.sp)
    }
}

@Composable
private fun MetaChip(
    text: String,
    active: Boolean = false,
    activeColor: Color = Star,
    onFocused: () -> Unit = {},
    onClick: () -> Unit,
) {
    // **PC 同款激活色**：收藏激活 = 黄（text-star #FF9500，星标实心）、
    // 追更/点赞激活 = 红（text-hot）。未激活保持中性 PanelHi。
    Box(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) activeColor.copy(alpha = 0.16f) else PanelHi)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .clickable { onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (active) activeColor else TextMain,
            fontSize = 16.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

private const val EPISODE_PAGE_SIZE = 50

/**
 * TV 选集：每页最多 50 集，带分段与快速跳集；不再把 500 集一次性铺进页面。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EpisodeGrid(
    episodes: List<Episode>,
    activeIndex: Int,
    focusEpisode: Int? = null,
    onFocusConsumed: () -> Unit = {},
    onFocusUnavailable: () -> Unit = {},
    onPick: (Int) -> Unit,
) {
    val total = episodes.size
    val pageCount = (total + EPISODE_PAGE_SIZE - 1) / EPISODE_PAGE_SIZE
    val initialPage = if (total == 0) 0 else {
        (activeIndex.coerceAtLeast(0) / EPISODE_PAGE_SIZE).coerceIn(0, pageCount - 1)
    }
    var page by remember(total) { mutableStateOf(initialPage) }
    var jumpText by remember(total) {
        mutableStateOf(if (total == 0) "" else (initialPage * EPISODE_PAGE_SIZE + 1).coerceAtMost(total).toString())
    }
    var jumpFocused by remember { mutableStateOf(false) }
    var anchorFocused by remember(focusEpisode) { mutableStateOf(false) }
    val anchorFocus = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val isTv = Store.appContext.packageName.endsWith("nativeapp")

    fun pageOf(episodeOneBased: Int): Int =
        ((episodeOneBased - 1).coerceAtLeast(0) / EPISODE_PAGE_SIZE).coerceIn(0, maxOf(0, pageCount - 1))

    LaunchedEffect(activeIndex, total) {
        if (total > 0 && activeIndex >= 0) {
            val target = pageOf(activeIndex + 1)
            page = target
            jumpText = (activeIndex + 1).coerceIn(1, total).toString()
        }
    }

    LaunchedEffect(focusEpisode, total) {
        if (focusEpisode != null && focusEpisode !in 1..total) {
            onFocusUnavailable()
        }
    }

    LaunchedEffect(focusEpisode, total) {
        val target = focusEpisode?.takeIf { it in 1..total } ?: return@LaunchedEffect
        page = pageOf(target)
        delay(60)
        repeat(20) {
            runCatching { anchorFocus.requestFocus() }
            delay(40)
            if (anchorFocused) {
                onFocusConsumed()
                return@LaunchedEffect
            }
        }
        onFocusUnavailable()
    }

    LaunchedEffect(jumpFocused) {
        if (jumpFocused) keyboardController?.show()
        else if (isTv) keyboardController?.hide()
    }

    fun setPage(next: Int) {
        if (pageCount == 0) return
        val safe = next.coerceIn(0, pageCount - 1)
        page = safe
        jumpText = (safe * EPISODE_PAGE_SIZE + 1).coerceAtMost(total).toString()
    }

    fun adjustJump(delta: Int) {
        if (total == 0) return
        val base = jumpText.trim().toIntOrNull() ?: (activeIndex + 1)
        jumpText = (base + delta).coerceIn(1, total).toString()
    }

    val jumpEpisode = jumpText.trim().toIntOrNull()?.coerceIn(1, total)
    val start = page * EPISODE_PAGE_SIZE
    val endExclusive = minOf(total, start + EPISODE_PAGE_SIZE)

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (pageCount > 1) {
            val firstEpisode = start + 1
            val lastEpisode = endExclusive.coerceAtLeast(firstEpisode)
            Text(
                if (firstEpisode == lastEpisode) "选集分段 · 当前显示第 $firstEpisode 集"
                else "选集分段 · 当前显示第 $firstEpisode–$lastEpisode 集",
                color = TextDim,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                repeat(pageCount) { p ->
                    val from = p * EPISODE_PAGE_SIZE + 1
                    val to = minOf(total, (p + 1) * EPISODE_PAGE_SIZE)
                    EpisodeChoiceChip(
                        text = if (from == to) "$from 集" else "$from–$to 集",
                        selected = p == page,
                        onClick = { setPage(p) },
                    )
                }
            }
        }

        if (total > 0) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("快速跳集", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                EpisodeStepButton("−10 集") { adjustJump(-10) }
                Box(
                    Modifier
                        .width(96.dp)
                        .height(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (jumpFocused) PanelHi else Panel)
                        .border(
                            1.dp,
                            if (jumpFocused) Red else Color(0x33FFFFFF),
                            RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicTextField(
                        value = jumpText,
                        onValueChange = { raw ->
                            val digits = raw.filter(Char::isDigit).take(4)
                            jumpText = digits
                        },
                        modifier = Modifier.fillMaxWidth().onFocusChanged { jumpFocused = it.isFocused },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = TextStyle(
                            color = TextMain,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        ),
                        cursorBrush = SolidColor(Red),
                        decorationBox = { inner ->
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { inner() }
                        },
                    )
                }
                Text("集", color = TextDim, fontSize = 16.sp)
                EpisodeStepButton("+10 集") { adjustJump(10) }
                EpisodeChoiceChip(
                    text = if (jumpEpisode != null) "跳到第 $jumpEpisode 集" else "输入集数",
                    selected = jumpEpisode != null,
                    enabled = jumpEpisode != null,
                    onClick = { jumpEpisode?.let { onPick(it - 1) } },
                )
            }
        }

        (start until endExclusive).chunked(5).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { i ->
                    val ep = episodes[i]
                    val active = i == activeIndex
                    val anchor = focusEpisode == i + 1
                    val modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .then(
                            if (anchor) {
                                Modifier
                                    .focusRequester(anchorFocus)
                                    .onFocusChanged { anchorFocused = it.isFocused }
                            } else {
                                Modifier
                            }
                        )
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (active) Red else PanelHi)
                        .clickable { onPick(i) }
                        .padding(horizontal = 12.dp)
                    Row(
                        modifier,
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            "${i + 1}",
                            color = if (active) Color.White else TextDim,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.width(28.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                        Text(
                            "第${i + 1}集",
                            color = if (active) Color.White else TextMain,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (ep.duration > 0) {
                            Text(
                                fmtTime(ep.duration.toLong() * 1000),
                                color = if (active) Color(0xCCFFFFFF) else TextDim,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
                repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun EpisodeChoiceChip(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Red.copy(alpha = 0.16f) else PanelHi)
            .border(
                1.dp,
                if (selected) Red.copy(alpha = 0.55f) else Color(0x22FFFFFF),
                RoundedCornerShape(8.dp),
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = when {
                selected -> Color(0xFFFF6B6D)
                !enabled -> TextDim.copy(alpha = 0.55f)
                else -> TextMain
            },
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@Composable
private fun EpisodeStepButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(PanelHi)
            .clickable { onClick() }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ReviewsBlock(
    reviews: List<ReviewItem>,
    score: String = "",
    scoreCount: Int = 0,
    /** 登录后才显示发布框；TV 也能发（评分 + 文字），与 PC 的剧评发布对齐 */
    canPost: Boolean = false,
    onPost: ((String, Int) -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // 评分区（PC 同款：大数字橙色 + 「N人评分」灰色小字并排）
        if (score.isNotBlank()) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    score,
                    color = Star,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(10.dp))
                if (scoreCount > 0) {
                    Text(
                        "${formatCount(scoreCount.toString())}人评分",
                        color = TextDim,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
            }
        }
        if (canPost && onPost != null) {
            var stars by remember { mutableStateOf(5) }
            var text by remember { mutableStateOf("") }
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Panel)
                    .padding(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("发剧评", color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.width(10.dp))
                    (1..5).forEach { i ->
                        Text(
                            if (i <= stars) "★" else "☆",
                            color = Star,
                            fontSize = 20.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { stars = i }
                                .padding(horizontal = 3.dp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    TvChip("发布", selected = text.isNotBlank()) {
                        if (text.isNotBlank()) {
                            onPost(text.trim(), stars)
                            text = ""
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                BasicTextField(
                    value = text,
                    onValueChange = { text = it.take(200) },
                    textStyle = TextStyle(color = TextMain, fontSize = 13.sp),
                    cursorBrush = SolidColor(Red),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(PanelHi)
                        .padding(10.dp),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxSize()) {
                            if (text.isEmpty()) Text("说说你的看法…", color = TextDim, fontSize = 13.sp)
                            inner()
                        }
                    },
                )
            }
        }
        if (reviews.isEmpty()) {
            Text("还没有剧评", color = TextDim, fontSize = 13.sp)
            return@Column
        }
        reviews.forEach { r ->
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        r.user.ifBlank { "匿名" },
                        color = TextMain,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.width(8.dp))
                    if (r.time.isNotBlank()) Text(r.time, color = Color(0x66FFFFFF), fontSize = 11.sp)
                }
                Spacer(Modifier.height(4.dp))
                Text(r.text, color = TextDim, fontSize = 13.sp, lineHeight = 19.sp)
            }
        }
    }
}

/**
 * 相关推荐按上游的 cell 分组渲染（「相关作品」「猜你喜欢」），与原版一致。
 * 每个分组一个小标题 + 6 列网格。
 */
@Composable
private fun RelatedBlock(
    groups: List<RelatedGroup>,
    reservedIds: Set<String> = emptySet(),
    reservationStatusReady: Boolean = true,
    reservationStatusLoading: Boolean = false,
    onOpen: (String) -> Unit,
    onReserve: (SeriesCard) -> Unit = {},
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (groups.isEmpty()) {
            // 之前空时是纯白无提示，用户以为坏了。给一句明确文案。
            Text("暂无相关推荐", color = TextDim, fontSize = 14.sp, modifier = Modifier.padding(vertical = 24.dp))
            return@Column
        }
        groups.forEach { group ->
            Text(
                "${group.name} · ${group.items.size}",
                color = TextDim,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(bottom = 2.dp),
            )
            group.items.chunked(6).forEach { rowCards ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    rowCards.forEach { card ->
                        // focusGroup：把「卡片 + 预约按钮」包成一个焦点组，
                        // 遥控器在卡片上按 ↓ 会先进组内的预约按钮，而不是直接
                        // 跳到下一排卡片（电视上非常容易按错、也点不到按钮）。
                        Column(
                            Modifier
                                .weight(1f)
                                .focusGroup(),
                        ) {
                            // 已上线：一行「共125集 · 21万播放」；待上线：这行让位给预约按钮
                            val meta = listOfNotNull(
                                // 这套季是从另一套合集补来的，明说一句，免得用户以为是重名
                                "另一版本".takeIf { card.fromOther },
                                // 与 PC 相关卡同款副行：共N集 · 热度
                                card.episodeCount.takeIf { it > 0 }?.let { "共 ${it} 集" },
                                card.playText.takeIf { it.isNotBlank() },
                            ).joinToString(" · ").ifBlank { null }
                            SeriesCardView(
                                card = card,
                                modifier = Modifier.fillMaxWidth(),
                                metaLine = meta,
                                onClick = {
                                    onOpen(card.seriesId)
                                },
                            )
                            // 待上线的季：卡片**下方**一个独立按钮（TV 遥控器要能单独选中）
                            if (card.upcoming) {
                                Spacer(Modifier.height(6.dp))
                                if (reservationStatusReady) {
                                    ReserveButton(
                                        reserved = reservedIds.contains(card.seriesId),
                                        height = 48.dp,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { onReserve(card) }
                                } else {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Panel),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            if (reservationStatusLoading) "预约状态同步中…" else "预约状态未同步",
                                            color = TextDim,
                                            fontSize = 14.sp,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    repeat(6 - rowCards.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun cardOf(d: SeriesDetail): SeriesCard = SeriesCard(
    seriesId = d.seriesId,
    title = d.title,
    cover = d.cover,
    episodeCount = d.episodeCount,
    contentType = d.contentType,
    tags = d.tags,
)

internal object DetailFocusMemory {
    private const val TTL_MS = 15 * 60_000L
    private var seriesId: String = ""
    private var episode: Int = 0
    private var at: Long = 0L

    fun remember(seriesId: String, episode: Int) {
        this.seriesId = seriesId
        this.episode = episode
        at = System.currentTimeMillis()
    }

    fun take(seriesId: String): Int? {
        val fresh = this.seriesId == seriesId &&
            System.currentTimeMillis() - at <= TTL_MS
        val result = if (fresh) episode.takeIf { it > 0 } else null
        this.seriesId = ""
        episode = 0
        at = 0L
        return result
    }
}
