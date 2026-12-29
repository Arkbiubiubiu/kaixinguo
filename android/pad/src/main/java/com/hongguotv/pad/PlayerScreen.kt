package com.hongguotv.pad

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 提前准备几集的**上限**；实际预取几集取 Store.prefetchEps（默认 5，可配置）。
 * 每集要多拉约 1MB 片头并占一条连接，别超过这个上限。
 */
private const val PREFETCH_AHEAD_MAX = 8

/**
 * 无缝换集开关。
 *
 * true  = 把预取好的下一集**挂进播放器的播放队列**，播完由播放器自己接手，
 *         不重建解码器，换集没有那零点几秒的定格。
 * false = 回到老行为（播完手动 setMediaItem 换源，会有短暂定格）。
 *
 * 这个开关就是回滚手段：万一队列方式出问题（串集/进度错乱），
 * 改成 false 重新编译发版即可，不需要恢复整份源码。
 */
private const val SEAMLESS_PLAYLIST = true

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun fetchCurrentDetailInterruptible(seriesId: String): SeriesDetail? =
    try {
        runInterruptible(Dispatchers.IO) { Api.ensureDetailCurrent(seriesId) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

/**
 * 播放页。
 *
 * 遥控器键位：确定 = 暂停/继续、左右 = ±10 秒、上/下 = 弹出控制条；
 * 控制条显示时返回 = 收起（先收浮层再收控制条），再按才退出播放页。
 *
 * 控制台结构与 Windows 版一致（见 [PlayerChrome]）：
 * 细进度条 + 播放/上下集 + 时间 + 弹幕输入框，右侧倍速/清晰度/选集/弹幕设置/弹幕开关。
 * 音量、横竖屏、无边框、全屏、点赞、收藏、评论按需求在 Pad/TV 上不出现。
 *
 * 切集只下 1MB 头部就能起播（原来是 8MB）；切集瞬间旧的那一路会被关掉，
 * 避免两路取流同时抢带宽——那正是「切集卡死」的主因之一。
 */
@Composable
fun PlayerScreen(
    seriesId: String,
    startIndex: Int,
    /** 从历史点进来时云端记录的「这一集看到第几秒」；只用一次，0 = 没有 */
    startMs: Long = 0L,
    onBack: () -> Unit,
    onSwitch: (String, Int) -> Unit,
    onDetail: () -> Unit = {},
    /** 刷剧模式：不显示控制台，按键改为 ↑↓ 换剧、←→ 进详情、确定暂停、返回退出。 */
    feedMode: Boolean = false,
    /** 刷剧模式左下角的一行提示（「第 3 部 · 共 20 部」），null 不显示。 */
    feedLabel: String? = null,
    /** 刷剧模式 ↑↓ 的回调：-1 上一部 / +1 下一部。 */
    onFeedStep: ((Int) -> Unit)? = null,
    /** 刷剧 TV 右键：进入当前剧的完整播放页（普通播放器 + 完整选集） */
    onFeedFull: (() -> Unit)? = null,
    /** 刷剧 TV 返回面板打开时：暂停播放并让焦点交给面板。 */
    feedPanelOpen: Boolean = false,
    /** 刷剧播放失败时按返回直接离开，不再经过操作面板。 */
    onFeedBackWhenError: (() -> Unit)? = null,
    /** 从详情页进入播放时，把实际播放集写回详情焦点记忆。 */
    fromDetail: Boolean = false,
) {
    val context = LocalContext.current
    // 播放中保持屏幕常亮：平板按系统熄屏时间黑屏暂停，用户以为播放器坏了
    DisposableEffect(Unit) {
        val window = (context as? android.app.Activity)?.window
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 播放可见标志：公告横幅据此在播放/沉浸时隐藏（进播放 true，退出 false）
        NoticeGate.playerImmersive = true
        onDispose {
            NoticeGate.playerImmersive = false
            runCatching {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    var episodes by remember(seriesId) { mutableStateOf<List<Episode>>(emptyList()) }
    /** 这一季的详情是否已经拉回来了：用来区分「还在加载」和「这一季确实没内容」 */
    var detailLoaded by remember(seriesId) { mutableStateOf(false) }
    var detailError by remember(seriesId) { mutableStateOf<String?>(null) }
    var detailRetry by remember(seriesId) { mutableStateOf(0) }
    // index 必须带 startIndex 做 key：切集走的是「更新栈顶 Screen.Play」，
    // 同一个 composable 位置被复用，不带 key 的话 remember 会把新集数吃掉，
    // 表现就是点了选集/下一集，画面还在原集播。
    var index by remember(startIndex) { mutableStateOf(startIndex) }
    var title by remember(seriesId) { mutableStateOf("") }
    var detailCover by remember(seriesId) { mutableStateOf("") }
    var detailScore by remember(seriesId) { mutableStateOf("") }

    val ui = remember { PlayerUiState() }
    /** 弹幕输入框拿到焦点期间不许自动收控制条，否则打字打到一半栏没了 */

    var speed by remember { mutableStateOf(Store.speed) }
    var dmOn by remember { mutableStateOf(Store.danmakuOn) }
    var dmOpacity by remember { mutableStateOf(Store.dmOpacity) }
    var dmFont by remember { mutableStateOf(Store.dmFontScale) }
    var dmDensity by remember { mutableStateOf(Store.dmDensity) }
    var dmArea by remember { mutableStateOf(Store.dmArea) }

    // 清晰度：0 = 自动（取 Store.maxHeight 上限以内的最高档）
    var defWant by remember { mutableStateOf(0) }
    val ps = remember { PlaybackSession() }
    /** 当前集在本次播放中踩过雷的分辨率档（自动重试时跳过它换下一档，不再死撞同一档）。 */
    val failedHeights = remember { mutableSetOf<Int>() }
    /** 当前集踩过雷的编码关键字（如 hevc/h265/hvc1，解码器报超纲时把同编码都先避开）。 */
    val failedCodecs = remember { mutableSetOf<String>() }
    /** 当前集已自动自愈次数；跨集清零，避免一部剧里前面某集踩雷影响后面几百集。 */
    var autoHealCount by remember { mutableStateOf(0) }
    /** 首帧是否已在当前集画出（用于 0 秒首播死锁检测）。 */
    var firstFrameDrawn by remember { mutableStateOf(false) }
    /** 本集开始起播的时刻（用于首播看门狗计时）。 */
    var playStartAt by remember { mutableStateOf(System.currentTimeMillis()) }
    var lastAttemptKey by remember { mutableStateOf("") }
    var lastFailRaw by remember { mutableStateOf("") }
    /** 本次出错/卡顿发生时的播放位置：重试换流后从原位置继续播，不退回 0 秒。 */
    var pendingResumeMs by remember { mutableStateOf(-1L) }
    /** 是否处于「已下发新流、尚未画出首帧」窗口（首播看门狗只在窗口内计时，取流阶段不计时）。 */
    var awaitingFirstFrame by remember { mutableStateOf(false) }
    /** 失败页重试已受理：退避期间禁用按钮，防连按把 attempt 越加越大。 */
    var retryQueued by remember { mutableStateOf(false) }
    /** 快进/快退短暂提示（不抢焦点）。 */
    var seekNotice by remember { mutableStateOf<String?>(null) }
    var seekNoticeTick by remember { mutableStateOf(0) }

    var dmItems by remember { mutableStateOf<List<DmItem>>(emptyList()) }

    // 播放页互动：收藏
    var fav by remember(seriesId) { mutableStateOf(!Store.loggedIn && Store.contains("favorite", seriesId)) }
    var favUserChanged by remember(seriesId) { mutableStateOf(false) }
    /** 单集评论面板是否打开（打开时按键交给面板，返回键先关面板） */

    val scope = rememberCoroutineScope()
    /** 转圈只在真需要等网络时出现；已经预取好的集切过去不转 */
    /** 预取好的下一集：URL / 索引 / 本地代理全部就绪，切过去只差一句 setMediaItem */
    var prefetchReady by remember { mutableStateOf<ReadyEpisode?>(null) }
    /** 再往后一集的预取（「预取集数 = 2」时的第二集）。 */
    var prefetchReady2 by remember { mutableStateOf<ReadyEpisode?>(null) }
    /**
     * 已经挂进播放器队列的集：代理地址 → ReadyEpisode。
     * 播放器自动切到某一集时，靠这张表找到那集的流/代理并接管（而不是再去请求一次）。
     */
    val queued = remember { androidx.compose.runtime.mutableStateMapOf<String, ReadyEpisode>() }
    /** 队列已经自动接手过的集号。那个集号不要再走「重新取流」的老路。 */
    var seamlessHandled by remember { mutableStateOf(-1) }
    /**
     * 播放地址 → 集号。队列自动换集时外层导航栈里的集号不会更新，
     * 所以「播完之后该接第几集」不能问栈，只能问播放器当前在放哪个地址。
     */
    val uriToEp = remember { mutableMapOf<String, Int>() }
    /** 预取正在进行时的占位：切集撞上它就直接等，不用重新取一遍流 */
    var prefetchSlot by remember { mutableStateOf<CompletableDeferred<ReadyEpisode?>?>(null) }
    /** 正在预取哪一集（-1 = 没在预取）；切成别的集时靠它让预取自己收手 */
    var prefetchWant by remember { mutableStateOf(-1) }
    /** 暂停→恢复时自增，触发重新预取后续集（暂停回来仍能秒切） */
    var prefetchTick by remember { mutableStateOf(0) }
    /** 上一拍的 playing，用来识别「真正从暂停恢复」而不是缓冲抖动 */
    var lastPlaying by remember { mutableStateOf(false) }

    // 播放器监听器用（避免闭包捕获旧值）
    //
    // 这里每一个都要 rememberUpdatedState：DisposableEffect(Unit) 只跑一次，
    // listener 里闭包捕获的全是首次组合时的值。之前只包了 index 和集数，
    // seriesId 没包 —— 结果跨季之后（第一季→第二季）listener 里还是第一季的 id，
    // 于是第二季第 1 集播完会用第一季的 id 去切第 2 集，看起来就是「跳回第一季」。
    val curIndex by rememberUpdatedState(index)
    /**
     * 给播放器监听器用的「设置当前集号」入口。
     *
     * 为什么不能直接写 index：index 是 remember(startIndex) 存的，换季/换剧时
     * startIndex 变了会**重建一份新的状态对象**；而监听器整个播放页只创建一次，
     * 手里攥着的是旧的那份。直接写等于写进一个已经没人读的死对象——
     * 表现就是「画面已经跳到下一集了，界面上还显示第 1 集」。
     * rememberUpdatedState 每次重组都会把最新的 lambda 换进来，永远写得到当前那份。
     */
    val setEpisodeIndex: (Int) -> Unit by rememberUpdatedState { v -> index = v }
    val curCount by rememberUpdatedState(episodes.size)
    val curSeries by rememberUpdatedState(seriesId)
    val curCover by rememberUpdatedState(detailCover)
    val curSwitch by rememberUpdatedState(onSwitch)
    // 剧集列表同样会被换季/换剧重建：历史写入和官方上报必须拿到「当前那份」，
    // 否则无缝连播会把「上一集的集号 + 这一集的秒数」写进历史（2.2.190 实测复现：
    // 连播到第 3 集时上报的还是 ep=2，整个连播期间历史都卡在会话开场的那一集）。
    val curEpisodes by rememberUpdatedState(episodes)

    // 内部换集（自动连播/VVC 页交回/手动上下集）之后，把导航栈顶的集号同步掉。
    // 不同步的话：从 245 交回到 244 时栈顶还记着 245，244 播完自动下一集
    // 又「切到 245」——和栈顶一模一样，Compose 不重组，播放器就一直停在播完状态。
    LaunchedEffect(index, seriesId) {
        if (!feedMode && index != startIndex) {
            runCatching { onSwitch(seriesId, index) }
        }
    }
    LaunchedEffect(index, seriesId, fromDetail) {
        if (fromDetail && index > 0) DetailFocusMemory.remember(seriesId, index)
    }

    // 多季接续去重：STATE_ENDED 可能连着回调多次
    var seasonJumping by remember { mutableStateOf(false) }

    // 换集或换季之后放开跳季锁，否则第二季播完时 seasonJumping 还是 true，永远不再往第三季跳
    LaunchedEffect(seriesId, index) { seasonJumping = false }
    var position by remember { mutableStateOf(0L) }
    var playing by remember { mutableStateOf(true) }
    // 卡顿看门狗：画面/进度不动就重新取一次流，别让用户对着黑屏干等。
    // 安卓/TV 用更积极的参数（5.5秒判定、最多3次重试），卡顿时更快自愈；不改 PC 共用默认。
    val watchdog = remember { StallWatchdog(stallMs = 5_500L, maxRetries = 3) }

    val focus = remember { FocusRequester() }
    /** 错误态「重试」按钮的焦点（TV 上要能默认聚焦、确定=重试） */
    val failFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    // 根节点当前是否（自己或子节点）持有焦点。控制条按钮聚焦时这里也是 true，
    // 正好用来判断「用户已经把焦点移到控制条上了，别再抢回全屏层」。
    var rootHasFocus by remember { mutableStateOf(false) }
    val rootFocusedNow by rememberUpdatedState(rootHasFocus)

    // TV 与 Pad 共用一份源码，靠包名区分：TV 用遥控器，键位和 Pad 的触屏手势不一样
    val isTv = Store.appContext.packageName.endsWith("nativeapp")

    /** 刷剧模式：控制台整体不参与（没有焦点可抢），按键直接作用于播放器/换剧。 */
    val feed = feedMode && onFeedStep != null
    var feedPanelWasOpen by remember { mutableStateOf(false) }
    var resumeAfterFeedPanel by remember { mutableStateOf(false) }
    // 首次进入刷剧给 6 秒操作提示，之后只留标题/集数
    var feedTipVisible by remember(feed) { mutableStateOf(feed) }
    LaunchedEffect(feed) {
        if (feed) {
            kotlinx.coroutines.delay(6_000)
            feedTipVisible = false
        }
    }

    /**
     * 遥控器焦点是否在底部按钮行上。
     *
     * 不能靠 onFocusChanged 判断（容器不会因为子控件聚焦而回调），所以显式记：
     * 按 ↓ 进按钮行 → true；按 ↑ 或返回退出 → false。
     * 这样「确认=暂停、左右=快进快退」只在**焦点不在按钮行**时生效，
     * 一旦进了按钮行，方向键就交给 Compose 去移动焦点，两种用法不打架。
     */
    var chromeFocused by remember { mutableStateOf(false) }
    /** 每次按 ↓ 递增，强制 PlayerChrome 重新把焦点放到播放/暂停键 */
    var chromeFocusTick by remember { mutableStateOf(0) }

    // 当前这一路取流（切集时留着上一路，等新的起来再关）
    var live by remember { mutableStateOf<Pair<RemoteVideo, StreamProxy>?>(null) }

    /**
     * 起播缓冲门槛按点播调低。
     *
     * ExoPlayer 默认要凑够 2.5 秒才开播，连播时「上一集放完 → 下一集」就是硬生生
     * 卡 2 秒多；本地代理已经把数据放在手边了，没必要等这么久。
     */
    /** 重建计数：+1 就让 remember 重新造一个播放器（清晰度变化时用；已无软解切换） */
    var decodeGen by remember { mutableStateOf(0) }
    /** 重建后要跳回的位置（毫秒） */
    var decodeSeekTo by remember { mutableStateOf(-1L) }
    /** 取流超过 3 秒时给用户的解释，避免只看到黑屏转圈 */
    var prepareNote by remember { mutableStateOf("") }
    LaunchedEffect(ps.preparing) {
        if (!ps.preparing) {
            prepareNote = ""
            return@LaunchedEffect
        }
        delay(3_000)
        if (ps.preparing && prepareNote.isEmpty()) {
            prepareNote = "片源正在准备，首次播放可能需要几十秒…"
        }
    }
    // 错误态：TV 上自动把焦点落到「重试」按钮（确定性可操作，别让遥控器按不到）
    LaunchedEffect(ps.failed) {
        if (ps.failed == null) retryQueued = false
        if (ps.failed != null && isTv) {
            repeat(12) {
                withFrameNanos { }
                runCatching { failFocus.requestFocus() }
                delay(40)
            }
        }
    }

    val player = remember(decodeGen) {
        val load = DefaultLoadControl.Builder()
            // 缓冲调大（min 25s / max 90s，短剧一集常40~60s可整集缓冲）：CDN 抖动/瞬断时靠缓冲顶住不断流；
            // 卡顿后重新缓冲门槛 800→2000ms：多缓一点再播，减少"卡-播-再卡"的反复抖动。
            .setBufferDurationsMs(25_000, 90_000, 800, 2_000)
            .build()
        // 视频解码：**永远只用硬件解码**（MediaCodec 默认选择），不再提供/自动切软解。
        // 硬解失败按「播放出错/重试」处理，绝不回退软解。
        val renderers = DefaultRenderersFactory(context)
        ExoPlayer.Builder(context, renderers).setLoadControl(load).build()
            .apply { playWhenReady = true }
    }

    LaunchedEffect(feedPanelOpen, player) {
        if (feedPanelOpen) {
            feedPanelWasOpen = true
            val wantedPlay = runCatching { player.playWhenReady || player.isPlaying }.getOrDefault(false)
            resumeAfterFeedPanel = wantedPlay
            if (wantedPlay) runCatching { player.pause() }
            runCatching { focusManager.clearFocus() }
        } else if (feedPanelWasOpen) {
            feedPanelWasOpen = false
            val resume = resumeAfterFeedPanel
            resumeAfterFeedPanel = false
            if (resume) runCatching { player.play() }
            withFrameNanos { }
            runCatching { focus.requestFocus() }
        }
    }

    // ---- 换集最后一帧定格 ----
    // 播放器切到下一集的瞬间，画面缓冲区会被清掉，新一集要等解码器吐出第一帧
    // 才有内容 —— 电视上就是「黑一下 / 像刷新了一遍」。这里在快播完时把当前
    // 这一帧抓成图，**等这一集真正结束再盖上去**（heldVisible），新一集出画
    // （onRenderedFirstFrame）就撤。
    //
    // 注意：抓帧时机是片尾前几百毫秒，如果抓到就立刻显示，等于把最后一秒的
    // 画面冻住 —— 这正是「每次切集画面定住一下」的由来。所以抓和显示必须分开。
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }
    var heldFrame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var heldVisible by remember { mutableStateOf(false) }
    var heldAt by remember { mutableStateOf(0L) }
    /** 定格帧盖上去的时刻（3 秒兜底用）；heldAt 是抓帧时刻（6 秒新鲜度用） */
    var heldShownAt by remember { mutableStateOf(0L) }

    fun captureLastFrame() {
        val surface = playerViewRef?.videoSurfaceView as? android.view.SurfaceView ?: return
        val w = surface.width
        val h = surface.height
        if (w <= 0 || h <= 0) return
        val bmp = runCatching {
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.RGB_565)
        }.getOrNull() ?: return
        val t0 = System.currentTimeMillis()
        runCatching {
            android.view.PixelCopy.request(
                surface,
                bmp,
                { result ->
                    if (result == android.view.PixelCopy.SUCCESS && !isMostlyBlack(bmp)) {
                        heldFrame = bmp
                        heldAt = t0
                        Log.i("nextup", "held frame ${w}x$h ok")
                    } else {
                        Log.i("nextup", "held frame skip result=$result")
                    }
                },
                android.os.Handler(android.os.Looper.getMainLooper()),
            )
        }
    }

    // 换解码器后新播放器是空的：把当前这一集的本地代理流重新挂上，并跳回切换前的位置
    LaunchedEffect(decodeGen) {
        if (decodeGen == 0) return@LaunchedEffect
        val stream = live ?: return@LaunchedEffect
        runCatching {
            // 新播放器里的这条流也要能查到集号：播完时「下一集是几号」靠它
            uriToEp[stream.second.url] = index
            player.setMediaItem(MediaItem.fromUri(stream.second.url))
            player.setPlaybackSpeed(speed)
            player.prepare()
            UiMemo.feedFailStreak = 0
            if (decodeSeekTo > 0) player.seekTo(decodeSeekTo)
            player.play()
        }
        decodeSeekTo = -1L
    }

    // 监听器/释放跟着**播放器实例**走：切解码器会重建播放器，旧实例要解绑释放，
    // 新实例要重新挂上同一套监听（下面流代理的清理仍在屏幕级，不跟着重建）。
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            /**
             * 队列自动接手：上一集播完，播放器自己切到挂在后面的那一集。
             *
             * 这里是"无缝"的关键——不再走「播完 → 通知上层 → 重新取流 → setMediaItem」，
             * 所以没有解码器重建、没有画面定格。要做的只是把状态对齐到新的那一集。
             */
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // 换源这一拍解码器已释放、画面是黑的：抓到过片尾帧就立刻盖上。
                // 加 isPlaying 判断——万一回调晚于新一集出画，宁可不盖，也别糊住正在播的画面
                val now = System.currentTimeMillis()
                if (heldFrame != null && !heldVisible && !player.isPlaying && now - heldAt < 6_000) {
                    heldVisible = true
                    heldShownAt = now
                }
                if (!SEAMLESS_PLAYLIST) return
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                val uri = mediaItem?.localConfiguration?.uri?.toString() ?: return
                val ready = queued.remove(uri) ?: return
                val epIndex = ready.index
                // 换集前的清晰度：用来判断这次要不要重建解码器
                val prevDef = ps.curDef
                uriToEp[uri] = epIndex
                val prev = live
                live = ready.remote to ready.proxy
                prev?.let { (r, p) ->
                    runCatching { p.stop() }
                    runCatching { r.close() }
                }
                ps.preparedIndex = epIndex
                ps.preparedVid = ready.vid
                ps.tiers = ready.tiers
                ps.curDef = ready.def
                ps.duration = ready.remote.total
                firstFrameDrawn = false
                awaitingFirstFrame = true
                playStartAt = System.currentTimeMillis()
                // 先记上"这集是队列接手的"，再去改 index —— 否则 index 一变，
                // 下面那个「开始播放某一集」的 LaunchedEffect 会重新取一次流，
                // 正好把无缝打断（变成原来那种定格）。
                seamlessHandled = epIndex
                setEpisodeIndex(epIndex)
                playing = true
                // 无缝换集后显式重设倍速：部分机型换集重建视频解码器后不继承 PlaybackParameters，
                // 会出现视频回 1 倍速、音频仍按原倍速 → 音画不同步（2026-12-16 用户反馈）。
                player.setPlaybackSpeed(speed)
                Log.i("nextup", "seamless -> index=$epIndex def=$prevDef->${ready.def}")
                // 清晰度变了（720↔1080）：不图无缝，重建播放器换一颗干净的解码器。
                // 这台小米电视的 Amlogic 硬解原地重配输出尺寸久了会整屏绿块
                // （日志里反复 720→1080→720 的 omx output size changed），
                // 重建一次就干净了；代价是这一次换集多黑一下（约 0.2~0.5 秒）。
                // 清晰度相同的那一集仍然走无缝队列，该有多顺还是多顺。
                if (prevDef > 0 && ready.def > 0 && prevDef != ready.def) {
                    Log.i("nextup", "def changed -> rebuild decoder")
                    // 重建会丢掉播放器里的队列，但 queued 这张记账表还在 ——
                    // 预取下一轮会以为「下一集已经排好了」而跳过它，结果挂进去的是
                    // 再下一集，播着播着就跳过一集（实测 214 → 216）。这里连账一起清。
                    queued.values.forEach { dropReady(it) }
                    queued.clear()
                    decodeSeekTo = 0L
                    decodeGen += 1
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val msg = error.message.orEmpty()
                val errPos = runCatching { player.currentPosition }.getOrDefault(0L)
                val errVid = episodes.getOrNull(curIndex - 1)?.vid.orEmpty()
                Log.e(
                    "Playback",
                    "player error series=$seriesId ep=$curIndex vid=$errVid pos=$errPos code=${error.errorCode} $msg",
                )
                LogUploader.requestUpload(context)
                // 证书错误/直链 404/旧地址：旧档位缓存可能还是自签证书域名或过期直链。
                // 解码器超纲（如 HEVC L186）/网络流超时：拉黑当前档位换编码/降档自动恢复，绝不让画面卡在 0:00。
                val isCodecErr = PlaybackFallback.isCodecCapabilityError(msg, error.errorCode)
                val isNetErr = PlaybackFallback.isNetworkStreamError(msg, error.errorCode) ||
                    PlaybackErrorPolicy.isRecoverable(msg)
                val canHeal = (isCodecErr || isNetErr) && autoHealCount < PlaybackFallback.MAX_AUTO_HEAL
                if (canHeal) {
                    autoHealCount += 1
                    // 记下出错时的真实播放位置（重拉流后接着看，不要退回 0 秒重播）
                    if (errPos > 0L) pendingResumeMs = errPos
                    lastFailRaw = msg.ifEmpty { "code=${error.errorCode}" }
                    // 网络超时/断流重取同档即可（容器头已做 HEVC 等级修正）；解码器超纲才拉黑当前档位/编码。
                    if (isCodecErr) {
                        val curH = if (ps.curDef > 0) ps.curDef else defWant
                        if (curH > 0) failedHeights.add(curH)
                        failedCodecs.add("hevc")
                    } else {
                        PlaybackApi.clearTierCache()
                    }
                    runCatching { player.stop(); player.clearMediaItems() }
                    firstFrameDrawn = false
                    awaitingFirstFrame = false
                    playStartAt = System.currentTimeMillis()
                    Log.e("Playback", "auto heal #$autoHealCount ep=$curIndex resume=$pendingResumeMs codecErr=$isCodecErr")
                    setEpisodeIndex(curIndex)
                    ps.preparing = true
                    ps.failed = null
                    ps.attempt += 1
                    return
                }
                ps.preparing = false
                ps.failed = "播放出错了，点「重试」再试一次"
            }

            override fun onRenderedFirstFrame() {
                firstFrameDrawn = true
                awaitingFirstFrame = false
                // 新一集真正出画了：撤掉换集时顶着的定格帧
                if (heldVisible) {
                    Log.i("nextup", "held frame release after ${System.currentTimeMillis() - heldAt}ms")
                }
                heldVisible = false
                heldFrame = null
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED) return
                // 「下一集是几号」以播放器当前在放的那个地址为准：
                // 队列自动换集之后，外层导航栈里的集号是旧的，问它会往回跳（实测会跳回第 2 集）
                val curUri = player.currentMediaItem?.localConfiguration?.uri?.toString().orEmpty()
                val at = uriToEp[curUri] ?: curIndex
                Log.i("nextup", "ended at=$at curUri=${curUri.takeLast(16)}")
                // 不自动连播：这一集播完就停；最后一集且开了「看完自动删除记录」时抹掉历史
                if (!Store.autoNext) {
                    if (at >= curCount && Store.deleteAfterFinish) Store.removeHistory(curSeries)
                    return
                }
                if (at < curCount) {
                    // 直接改内部集号；上面的 LaunchedEffect 会同步导航栈。
                    // 不能再只调 curSwitch：栈顶刚好已经是这一集时它不产生任何变化，
                    // 播放器就停在「已播完」不动。
                    setEpisodeIndex(at + 1)
                    return
                }
                // 本季播完了：多季剧要接下一季第 1 集（第一季看完接第二季），
                // 上游没有「下一季」接口，从相关推荐里按 season_index 找，见 Api.nextSeason
                if (seasonJumping) return
                seasonJumping = true
                scope.launch {
                    val next = withContext(Dispatchers.IO) { runCatching { SeasonService.next(curSeries) }.getOrNull() }
                    withContext(Dispatchers.Main) {
                        if (next != null) {
                            curSwitch(next, 1)
                        } else {
                            // 没有更多季了：停在这一集的最后一帧。
                            // 光给个一闪而过的提示不够，把控制台亮出来，
                            // 用户能看到进度在末尾、能直接选集或退出，不会以为卡死。
                            seasonJumping = false
                            ui.hint = "已经是最后一集了"
                            // 看完（没有下一季了）按设置抹掉观看记录，与 PC 同语义
                            if (Store.deleteAfterFinish) Store.removeHistory(curSeries)
                            if (!feed) {
                                ui.controlsVisible = true
                                ui.lastActionAt = System.currentTimeMillis()
                            }
                        }
                    }
                }
            }
        }
        player.addListener(listener)
        onDispose {
            // 只有播放器自己的东西在这里收：流代理/预取属于「这一屏」，
            // 切解码器重建播放器时不能跟着关（关了就没得续播了）。
            runCatching { player.removeListener(listener) }
            runCatching { player.release() }
        }
    }

    // 这一屏的流资源：离开播放页才关（屏幕级，不随播放器重建）
    DisposableEffect(Unit) {
        onDispose {
            prefetchWant = -1
            prefetchSlot?.complete(null)
            prefetchSlot = null
            prefetchReady?.let { dropReady(it) }
            prefetchReady = null
            prefetchReady2?.let { dropReady(it) }
            prefetchReady2 = null
            live?.let { (r, p) ->
                runCatching { p.stop() }
                r.close()
            }
            // 队列里已挂上的预取集（StreamProxy 线程池 + 端口 + OkHttp）必须逐个释放，
            // 否则每集泄漏 1~2 路，刷剧连看十几集后连接/端口堆积
            queued.values.forEach { dropReady(it) }
            queued.clear()
        }
    }

    LaunchedEffect(seriesId, detailRetry) {
        episodes = emptyList()
        title = ""
        detailCover = ""
        detailScore = ""
        detailLoaded = false
        detailError = null
        ps.failed = null
        val d = fetchCurrentDetailInterruptible(seriesId)
        if (d != null) {
            episodes = d.episodes
            title = d.title
            detailCover = d.cover
            detailScore = d.score
        } else {
            detailError = "详情没加载出来，检查网络后重试"
            Log.e("Playback", "detail fail series=$seriesId retry=$detailRetry")
            LogUploader.requestUpload(context)
        }
        detailLoaded = true
        if (detailError != null) {
            ps.failed = detailError
            return@LaunchedEffect
        }
        if (Store.loggedIn && d != null) {
            val favoriteIds = withContext(Dispatchers.IO) {
                runCatching { Api.shelfIdsOrNull() }.getOrNull()
            }
            if (favoriteIds != null && !favUserChanged) {
                fav = seriesId in favoriteIds
                Store.setCard(Store.KEY_FAVORITE, Api.cardOfDetail(d), fav)
            }
        }
        // 只有一个悬空焦点才需要补。用户这会儿可能已经唤出控制条、在按钮行上选东西，
        // 无脑 requestFocus 会把焦点拽回全屏层，控制条那边的操作就白费了。
        if (!rootFocusedNow) runCatching { focus.requestFocus() }
    }

    // 退到后台就暂停：电视按主页键、Pad 最小化窗口都算。回到前台不自动续播，
    // 由用户自己按确定——自动续播会在人还没坐回来的时候先放掉几十秒。
    // key 绑 player：重建过播放器之后，这个监听要挂在新实例上才停得下来。
    LaunchedEffect(player) {
        snapshotFlow { AppLifecycle.inBackground.value }.collect { bg ->
            if (bg && runCatching { player.isPlaying }.getOrDefault(false)) {
                runCatching { player.pause() }
            }
        }
    }

    // 本地续播位置 + 官方进度上报：
    // 原来这是两个独立的 while(true) 协程（每 4 秒存本地、每 20 秒报官方），
    // 加上下面那个每 400ms 的状态循环，三处各读一次 player.currentPosition，
    // 电视上等于每秒 5 次跨线程读播放器。合并进主循环、用拍数分频即可：
    // 10 拍≈4 秒存一次本地历史，50 拍≈20 秒报一次官方。
    // 从「历史 / 追更」直接点继续播放进来时，开头几帧 episodes 还是空的 ——
    // 每拍都重新取，详情到位后自然接上，不会像以前那样直接结束循环。
    var reportTick = 0
    /** 这一集是否已经写过历史：真正播放超过 3 秒才写第一次，点开马上退出不算 */
    var historyWritten by remember { mutableStateOf(false) }
    /** 本次进入这一集后真正播放了多久（暂停/缓冲不计）：续播点很高也不能一进来就算看过 */
    var playedThisEpisode by remember { mutableStateOf(0L) }
    LaunchedEffect(seriesId, index) {
        historyWritten = false
        playedThisEpisode = 0L
    }

    // 换了清晰度就不是"队列已接手"那一集了，得重新取流
    LaunchedEffect(defWant) { seamlessHandled = -1 }
    // 换集时重置重试计数（独立协程改 key，避免在起播协程内部改自身 key 触发自我取消重启）
    LaunchedEffect(index, seriesId) {
        if (ps.attempt != 0) ps.attempt = 0
    }

    LaunchedEffect(index, ps.attempt, episodes.size, defWant, detailLoaded) {
        // 队列刚自动把这一集接上且正常在播 —— 不要重复取流打断无缝；
        // 但只要触发了重试（ps.attempt>0）或已在准备态出错，必须清除无缝标记继续走换流重试，
        // 否则「无缝集报网络超时 → 自动重试被这里直接 return」会导致永久卡在原地（2026-12-29 第61集实测）。
        if (SEAMLESS_PLAYLIST && seamlessHandled == index && ps.attempt == 0 && !ps.preparing) {
            return@LaunchedEffect
        }
        if (ps.attempt > 0 && seamlessHandled == index) {
            seamlessHandled = -1
        }
        if (detailError != null) {
            ps.preparing = false
            ps.showSpinner = false
            ps.failed = detailError
            return@LaunchedEffect
        }
        if (episodes.isEmpty()) {
            // 详情还没回来就等（到位后 key 变化会重跑）。已经回来了还是空，
            // 说明这一季是「预约未上线」——自动跳季跳过来会卡在这里转圈，明说一句
            if (detailLoaded) {
                ps.preparing = false
                ps.showSpinner = false
                ps.failed = "这一季还没有上线的剧集"
                Log.e("Playback", "empty episodes series=$seriesId startIndex=$startIndex")
                LogUploader.requestUpload(context)
            }
            return@LaunchedEffect
        }
        val ep = episodes.getOrNull(index - 1) ?: return@LaunchedEffect
        // 记录上次执行时的集号与清晰度目标：只有真正换集/切清晰度时才清黑名单与自愈计数
        val keyNow = "$index|$seriesId"
        if (lastAttemptKey != keyNow) {
            lastAttemptKey = keyNow
            failedHeights.clear()
            failedCodecs.clear()
            autoHealCount = 0
            pendingResumeMs = -1L
        }
        // 重试不再每次重选旧预取/坏档：重置首播首帧标记
        firstFrameDrawn = false
        awaitingFirstFrame = false
        playStartAt = System.currentTimeMillis()
        // 自动换档自愈时退避极短（0.3s），只有明确服务器限流/繁忙才长退避
        if (ps.attempt > 0) {
            val prev = lastFailRaw
            val wait = if (prev.contains("稍后") || prev.contains("繁忙") || prev.contains("限流")) {
                10_000L
            } else {
                300L
            }
            Log.i("Playback", "retry backoff ${wait}ms attempt=${ps.attempt}")
            delay(wait)
        }
        retryQueued = false
        ps.failed = null

        // ---- 快速路径：下一集在上一集播着的时候就预取好了，直接换源 ----
        // URL 解析、1MB 头部、样本表、本地代理全是现成的，只剩一句 setMediaItem，
        // 所以这时候一个转圈都不该出现——这正是「第一集接第二集」看起来断开的原因。
        var hit = prefetchReady
            ?.takeIf { it.index == index && it.vid == ep.vid && it.defWant == defWant }
            ?: prefetchReady2
                ?.takeIf { it.index == index && it.vid == ep.vid && it.defWant == defWant }
        // 自动换档重试时，预取的那一路就是刚失败的来源，必须丢掉走全新取流+换档
        if (ps.attempt > 0 && failedHeights.isNotEmpty()) hit = null
        if (hit == null && ps.attempt == 0) {
            // 预取正在路上：等它，别重新取一遍流。等的时候不画转圈，
            // 画面停在上一集最后一帧，比中间闪个圈干净得多。
            val slot = prefetchSlot
            if (slot != null && prefetchWant == index) {
                ps.preparing = true
                ps.showSpinner = false
                hit = withTimeoutOrNull(4_000) { slot.await() }
                    ?.takeIf { it.index == index && it.vid == ep.vid && it.defWant == defWant }
            }
        }
        if (hit != null && ps.attempt == 0) {
            // 所有权交给 live，不能再让预取逻辑去关它
            if (prefetchReady === hit) prefetchReady = null
            if (prefetchReady2 === hit) prefetchReady2 = null
            Log.i("nextup", "hit index=$index def=${hit.def}")
            val ok = runCatching {
                ps.preparing = true
                ps.showSpinner = false
                ps.tiers = hit.tiers
                ps.curDef = hit.def
                ps.duration = hit.remote.total
                // 切走之前把上一集的进度存下来，来回切集/退出都能接着看
                if (ps.preparedVid.isNotEmpty() && ps.preparedIndex > 0) {
                    runCatching { Store.markPos(ps.preparedVid, player.currentPosition) }
                }
                player.setMediaItem(MediaItem.fromUri(hit.proxy.url))
                uriToEp[hit.proxy.url] = index
                player.setPlaybackSpeed(speed)
                firstFrameDrawn = false
                awaitingFirstFrame = true
                playStartAt = System.currentTimeMillis()
                player.prepare()
                // 从历史/继续看进来时优先用历史行里的秒数（可能是另一台设备刚报的）；
                // 同一进程内切集才用本机这一集的续播点。
                // 起播定位：显式选集/继续看严格用 startMs（0=从头），**绝不回落 Store.posOf**；
                // 自动连播/切下一集一律从 0 开始。只有"同集换清晰度"才保留当前进度。
                val wantedAt = when {
                    feed -> 0L
                    index == ps.preparedIndex && ps.preparedVid == ep.vid ->
                        runCatching { player.currentPosition }.getOrDefault(0L)
                    index == startIndex -> startMs
                    else -> 0L
                }
                // resume 仅在"时长已知(total>0) 且 明显没到片尾(<total-5s)"时使用；total<=0 一律从头
                val resume = wantedAt.takeIf {
                    it > 2_000 && hit.remote.total > 0 && it < hit.remote.total - 5_000
                } ?: 0L
                Log.i(
                    "nextup",
                    "PLAY hit index=$index startIndex=$startIndex startMs=$startMs wanted=$wantedAt " +
                        "total=${hit.remote.total} resume=$resume vid=${ep.vid.takeLast(8)}",
                )
                if (resume > 0) player.seekTo(resume)
                player.play()
                val prev = live
                live = hit.remote to hit.proxy
                prev?.let { (r, p) ->
                    runCatching { p.stop() }
                    r.close()
                }
                ps.preparedIndex = index
                ps.preparedVid = ep.vid
                ps.preparing = false
            }.isSuccess
            if (ok) return@LaunchedEffect
            // 预取的那一路万一已经坏了，退回正常流程重新取一遍，不要停在这
        }

        // 同集重试时把预取好的坏流也一并丢弃（预取流里的代理可能已被超时污染）
        if (ps.attempt > 0) {
            prefetchReady?.let { dropReady(it) }
            prefetchReady = null
            prefetchReady2?.let { dropReady(it) }
            prefetchReady2 = null
        }

        // 没命中（用户从选集直接跳、或刚进播放页）：作废的预取先关掉，别在后台抢带宽
        Log.i("nextup", "miss index=$index have=${prefetchReady?.index}")
        prefetchReady?.let { dropReady(it) }
        prefetchReady = null
        prefetchReady2?.let { dropReady(it) }
        prefetchReady2 = null

        ps.preparing = true
        ps.showSpinner = true
        // 同一切清晰度要保住播放进度；换集/连播一律从头
        // 刷剧是「预览连播」：每一部都从第一秒开始，不接上次进度
        val keepAt = when {
            pendingResumeMs > 0L -> pendingResumeMs
            feed -> 0L
            // 同一集换清晰度：保留当前播放位置
            index == ps.preparedIndex -> runCatching { player.currentPosition }.getOrDefault(0L)
            // 显式选集/继续看：严格用 startMs（0=从头），**不再回落 Store.posOf 到片尾**
            index == startIndex -> startMs
            // 自动连播/切下一集：从 0 开始（已播完的集不该续到片尾再瞬跳）
            else -> 0L
        }
        Log.i("nextup", "PLAY miss index=$index startIndex=$startIndex startMs=$startMs keepAt=$keepAt vid=${ep.vid.takeLast(8)}")
        var created: Pair<RemoteVideo, StreamProxy>? = null
        try {
            // 刷剧：当前这一部如果已经在本次活跃窗口里预载好，直接接管；
            // 正在实际预载就等同一任务，超时会取消它，避免随后正常取流和它重复抢带宽。
            // FeedPreload 只准备每部剧的第一集；连播到后续集时不能误用第一集的代理。
            val pre = if (feed && index == 1) FeedPreload.takeOrAwait(seriesId) else null
            // 档位表一次拿全（含直链/编码），切清晰度直接用表里的地址，不再请求上游
            var ts = pre?.tiers ?: emptyList()
            if (pre == null) {
                ts = withContext(Dispatchers.IO) {
                    runCatching { PlaybackApi.tiers(ep.vid, priority = true) }.getOrDefault(emptyList())
                }
                // 全 VVC 集：服务端先转码才有档位。**转码期间不是错误**——显示"转码中"并自动
                // 轮询 job / 退避重取（3s→5s→10s），就绪后自动起播，全程无需用户操作；
                // 只有多轮仍拿不到才视为真失败（交给外层错误态，文案区分转码/网络/无源）。
                var rounds = 0
                var sawTranscode = false
                while (ts.isEmpty() && rounds < 6) {
                    val job = PlaybackApi.pendingJob(ep.vid)
                    if (job != null) {
                        sawTranscode = true
                        ps.preparing = true
                        ps.showSpinner = true
                        prepareNote = "片源正在转码，请稍候…（首次播放可能要几十秒）"
                        val done = withContext(Dispatchers.IO) { PlaybackApi.awaitTranscode(job, 25_000L) }
                        PlaybackApi.clearPendingJob(ep.vid)
                        if (done) {
                            ts = withContext(Dispatchers.IO) {
                                runCatching { PlaybackApi.tiers(ep.vid, priority = true) }.getOrDefault(emptyList())
                            }
                        }
                    }
                    if (ts.isEmpty()) {
                        if (!sawTranscode && prepareNote.isEmpty()) prepareNote = "正在准备片源…"
                        val wait = when (rounds) {
                            0 -> 3_000L
                            1 -> 5_000L
                            else -> 10_000L
                        }
                        delay(wait)
                        ts = withContext(Dispatchers.IO) {
                            runCatching { PlaybackApi.tiers(ep.vid, priority = true) }.getOrDefault(emptyList())
                        }
                    }
                    rounds++
                }
                if (ts.isEmpty()) {
                    error(if (sawTranscode) "转码还没完成，请稍后重试" else "暂时拿不到播放源，请检查网络后重试")
                }
            }
            ps.tiers = ts
            // 平时取最高清档；踩雷后（autoHealCount>0 或黑名单非空）自动切到 H.264 兼容档或下一档清晰度
            val picked = PlaybackFallback.pickTier(
                ts,
                defWant = defWant,
                avoidCodecs = failedCodecs.toSet(),
                avoidHeights = failedHeights.toSet(),
                preferFallbackCodec = autoHealCount > 0 || failedHeights.isNotEmpty(),
            )
            val info = (if (ps.attempt == 0 || failedHeights.isNotEmpty()) null else pre?.info)
                ?: picked?.toPlayInfo()
                ?: withContext(Dispatchers.IO) { PlaybackApi.play(ep.vid, 1004, defWant) }
            ps.curDef = info.height
            // 注意：不要再按「历史标记」直接跳过这一集。
            // 标记只说明「某次、某个清晰度」确实解不了，不代表现在也解不了
            // （21 集曾被旧标记误判成 bvc2，VVC 页发现是 hvc1 又交回来，来回跳）。
            // 一律按真实取流结果判断，代价只是多拉一次头部。
            val rv = pre?.remote ?: RemoteVideo(info)
            var px: StreamProxy? = null
            try {
                if (pre == null) withContext(Dispatchers.IO) {
                    // 拉头硬超时上限 20s：防止内部 OkHttp 阻塞拖死起播协程；超时后取消底层连接并立即报错换档。
                    withTimeoutOrNull(20_000L) { rv.prepare() } ?: run {
                        rv.close()
                        throw java.io.IOException("起播拉流超时（20s）")
                    }
                }
                px = StreamProxy(rv)
                px.start()
                created = rv to px
            } catch (e: Throwable) {
                px?.let { runCatching { it.stop() } }
                runCatching { rv.close() }
                throw e
            }
            val proxy = checkNotNull(px)
            ps.duration = rv.total
            // 同上：切集前先记住上一集看到哪儿
            if (ps.preparedVid.isNotEmpty() && ps.preparedIndex > 0) {
                runCatching { Store.markPos(ps.preparedVid, player.currentPosition) }
            }
            // 手动换集/换清晰度会走到这里，播放列表会被整体替换：
            // 之前挂在队列里的那几集也就作废了，连同它们的本地代理一起关掉，
            // 否则几路代理会在后台继续吃带宽
            if (queued.isNotEmpty()) {
                val stale = queued.values.toList()
                queued.clear()
                stale.forEach { dropReady(it) }
            }
            player.setMediaItem(MediaItem.fromUri(proxy.url))
            uriToEp[proxy.url] = index
            player.setPlaybackSpeed(speed)
            firstFrameDrawn = false
            awaitingFirstFrame = true
            playStartAt = System.currentTimeMillis()
            player.prepare()
            // 只剩最后 5 秒的「上次位置」没意义，直接从头
            // 仅"时长已知(total>0) 且 未到片尾"才续播；total<=0 一律从头（避免时长未知时误续到片尾瞬跳）
            val shouldSeek = when {
                keepAt <= 0L -> false
                pendingResumeMs > 0L -> rv.total <= 0L || keepAt < rv.total - 500L
                else -> keepAt > 2_000L && rv.total > 0L && keepAt < rv.total - 5_000L
            }
            if (shouldSeek) player.seekTo(keepAt)
            player.play()
            if (keepAt > 0L) {
                Log.i("nextup", "resume after retry index=$index keepAt=$keepAt total=${rv.total}")
                pendingResumeMs = -1L
            }

            // 新的已经跑起来了，这时才关旧的
            val prev = live
            live = created
            created = null
            prev?.let { (r, p) ->
                runCatching { p.stop() }
                r.close()
            }

            ps.preparedIndex = index
            ps.preparedVid = ep.vid
            ps.preparing = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsupportedCodecException) {
            // 服务端已经把 VVC 集换成 H.265/H.264；走到这里说明兼容接口和转码都失败。
            // 不再进 VVC 软解页（控制条/播放器会和正常集不一致），直接给出可操作提示。
            ps.preparing = false
            ps.failed = "这一集片源暂不支持（${e.codec}），换一集试试"
            val badVid = episodes.getOrNull(index - 1)?.vid.orEmpty()
            episodes.getOrNull(index - 1)?.let { Store.markUnsupported(it.vid) }
            Log.e("Playback", "unsupported codec vid=$badVid series=$seriesId title=$title ep=$index")
            LogUploader.requestUpload(context)
        } catch (e: Exception) {
            val raw = e.message ?: "起播失败"
            // 友好化：区分 转码中 / 服务器繁忙 / 网络 / 无可用源
            val friendly = when {
                raw.contains("转码") -> raw
                raw.contains("稍后") || raw.contains("繁忙") || raw.contains("限流") -> "服务器繁忙，请稍后重试"
                raw.contains("网络") || raw.contains("超时") || raw.contains("连接") ||
                    raw.contains("timeout", true) || raw.contains("connect", true) -> "网络连接失败，请检查网络后重试"
                else -> "暂时无法播放这一集（无可用片源），可重试或换一集"
            }
            Log.e("Playback", "play fail raw=$raw")
            lastFailRaw = raw
            // 拉流失败（超时/断连）先清档位缓存重取新地址，不退清进度、不轻易拉黑清晰度；
            // 若连续多次失败再考虑降档（交给卡顿/首帧看门狗）。
            PlaybackApi.clearTierCache()
            if (ps.attempt < PlaybackFallback.MAX_AUTO_HEAL &&
                (raw.contains("timeout", true) || raw.contains("超时") || raw.contains("网络") ||
                    raw.contains("连接") || raw.contains("HTTP 5") || raw.contains("HTTP 4") ||
                    raw.contains("socket", true) || raw.contains("closed", true) || raw.contains("EOF", true))
            ) {
                autoHealCount += 1
                val posNow = runCatching { player.currentPosition }.getOrDefault(0L)
                if (posNow > 0L) pendingResumeMs = posNow
                ps.preparing = true
                ps.failed = null
                ps.attempt += 1
                return@LaunchedEffect
            }
            LogUploader.requestUpload(context)
            // 刷剧取流失败不停在错误弹窗里连跳，给失败提示 + 重试（遥控器「确定」= 重试，见 tvKeys）
            ps.failed = friendly
            ps.preparing = false
        } finally {
            // 被下一集打断（或起播失败）时，本协程自己建的资源在这里关掉
            created?.let { (r, p) ->
                runCatching { p.stop() }
                r.close()
            }
        }
    }

    /**
     * 预取下一集。
     *
     * 当前集真正播起来之后才动手，而且只备下一集：URL 解析 + 1MB 头部 + 样本表 + 本地代理，
     * 全做完放在 [prefetchReady] 里，切集时直接 setMediaItem。
     * 不往前多备——每集都要多下 1MB 头部，顺带抢带宽，而用户绝大多数是顺序看。
     */
    // 暂停→恢复：重新预取后续集（暂停期间队列可能被消费/过期，恢复要补齐才顺）
    LaunchedEffect(playing) {
        if (playing && !lastPlaying) prefetchTick += 1
        lastPlaying = playing
    }

    LaunchedEffect(index, ps.preparedIndex, ps.preparedVid, episodes.size, defWant, seamlessHandled, decodeGen, prefetchTick) {
        if (ps.preparedIndex != index || ps.preparedVid.isEmpty()) return@LaunchedEffect
        Log.i("nextup", "scan index=$index prepared=${ps.preparedIndex}")
        // 起播后稍等一拍再动手，别跟首帧抢带宽；但也不能等太久——有的短剧一集只有 47 秒
        delay(1_500)
        // 提前准备后面 N 集（N = Store.prefetchEps，默认 5，上限 PREFETCH_AHEAD_MAX）。
        // 低内存电视自动压到 2 集，避免多路片头把正在播的流挤卡。
        // 无缝模式下每集挂进播放器队列，连看几集都秒切；非无缝模式只有 prefetchReady/2 两格。
        val aheadN = FeedPreload.adaptiveEpisodePrefetch(
            Store.prefetchEps.coerceIn(1, PREFETCH_AHEAD_MAX),
        )
        for (ahead in 1..aheadN) {
            val want = index + ahead
            if (want > episodes.size) break
            val next = episodes.getOrNull(want - 1) ?: break
            if (next.vid.isEmpty()) break
            // 无缝模式：队列里已经有这一集就跳过，别在「恢复重预取」时重复下载整集头部
            if (SEAMLESS_PLAYLIST && Store.autoNext && queued.values.any { it.index == want }) continue
            val slotIndex = ahead == 1
            // 两个格子都要先看：切到 N+1 之后，原来躺在「第二格」里的 N+2
            // 就是新的「第一格」，挪过去就行，不用重新下载
            val ready1 = prefetchReady
                ?.takeIf { it.index == want && it.vid == next.vid && it.defWant == defWant }
            val ready2 = prefetchReady2
                ?.takeIf { it.index == want && it.vid == next.vid && it.defWant == defWant }
            if (ready1 != null || ready2 != null) {
                if (slotIndex && ready1 == null) {
                    prefetchReady2 = null
                    prefetchReady = ready2
                }
                continue
            }
            // 放宽过期：不再「两格一起清」，只替换当前要写的那一格；另一格即便编号不同也可能仍有效，留着
            if (slotIndex) {
                prefetchReady?.let { dropReady(it) }
                prefetchReady = null
            } else {
                prefetchReady2?.let { dropReady(it) }
                prefetchReady2 = null
            }

            prefetchWant = want
            val slot = if (slotIndex) CompletableDeferred<ReadyEpisode?>() else null
            if (slot != null) prefetchSlot = slot
            var produced: ReadyEpisode? = null
            try {
                produced = PrefetchGuard.prefetch("next:${next.vid}") {
                    withContext(Dispatchers.IO) {
                        buildReady(
                            want, next, defWant,
                            setOf(episodes.getOrNull(index - 1)?.vid.orEmpty()),
                        ) { prefetchWant == want }
                    }
                }
                slot?.complete(produced)
                val p = produced
                // 注意 Store.autoNext：设成「播完不自动下一集」时绝不能挂队列，
                // 挂了就等于无视这个设置（播放器会自作主张往下播）
                if (SEAMLESS_PLAYLIST && p != null && Store.autoNext) {
                    // 挂进播放器队列：这一集播完由播放器自己接手，不回到上层重新取流，
                    // 所以没有解码器重建、没有那零点几秒定格。
                    val uri = p.proxy.url
                    // 按集号判重，不能按地址：每次 buildReady 都会起一个新的本地代理（端口不同），
                    // 地址永远不重复。只比地址的话，同一集会被挂进队列两次 → 播完一遍又播一遍。
                    val dup = queued.values.firstOrNull { it.index == p.index }
                    if (dup != null || queued.containsKey(uri)) {
                        dropReady(p)
                        Log.i("nextup", "dup skip index=${p.index}")
                    } else {
                        queued[uri] = p
                        withContext(Dispatchers.Main) {
                            runCatching { player.addMediaItem(MediaItem.fromUri(uri)) }
                        }
                        Log.i("nextup", "queued ahead=$ahead index=${p.index}")
                    }
                } else {
                    if (slotIndex) prefetchReady = produced else prefetchReady2 = produced
                }
                Log.i("nextup", "prefetched ahead=$ahead index=${produced?.index} def=${produced?.def}")
            } catch (e: CancellationException) {
                // 预取跑到一半被切集打断：已经拉起来的代理要自己收拾，别留个后台吃带宽的
                slot?.complete(null)
                Log.i("nextup", "prefetch cancel $want")
                produced?.let { dropReady(it) }
                throw e
            } catch (e: Exception) {
                slot?.complete(null)
                Log.i("nextup", "prefetch fail $want: ${e.message}")
            } finally {
                if (slot != null && prefetchSlot === slot) prefetchSlot = null
                if (prefetchWant == want) prefetchWant = -1
            }
            // 下一集没准备好就不要再往后排：否则播放器队列里只剩 N+2，
            // 当前集播完会直接跳过 N+1（用户看到的就是「卡一下然后跳了一集」）。
            if (produced == null) break
        }
    }

    // key 绑 player：切解码器/换清晰度会重建播放器，这个循环必须跟着换到新实例上，
    // 否则它会一直读旧（已释放）实例的 isPlaying —— UI 永远显示“暂停”，
    // 而画面其实在播（实测：换集重建后控制条自己弹出来、图标是暂停）。
    LaunchedEffect(player) {
        while (true) {
            runCatching {
                position = player.currentPosition
                if (player.duration > 0) ps.duration = player.duration
                playing = player.isPlaying
                if (playing) playedThisEpisode += 400L
                val nowMs = System.currentTimeMillis()
                // 进度一旦走过 0.5 秒，说明画面已经在播，立即退出「首播首帧监控」，后续卡顿交给 StallWatchdog。
                // 不能只靠 onRenderedFirstFrame 回调：无缝队列接手复用解码器时可能不再回调首帧，但进度照常推进。
                if (awaitingFirstFrame && position >= 500L) {
                    awaitingFirstFrame = false
                    firstFrameDrawn = true
                }
                val readyStuck = player.playbackState == Player.STATE_READY &&
                    nowMs - playStartAt > PlaybackFallback.FIRST_FRAME_TIMEOUT_MS
                val bufferStuck = nowMs - playStartAt > PlaybackFallback.BUFFER_STUCK_TIMEOUT_MS
                if (awaitingFirstFrame && !firstFrameDrawn && position < 500L && ps.failed == null &&
                    player.isPlaying && (readyStuck || bufferStuck)
                ) {
                    val waited = nowMs - playStartAt
                    if (waited > PlaybackFallback.FIRST_FRAME_TIMEOUT_MS) {
                        val curH = if (ps.curDef > 0) ps.curDef else defWant
                        if (autoHealCount < PlaybackFallback.MAX_AUTO_HEAL) {
                            autoHealCount += 1
                            val curPos = runCatching { player.currentPosition }.getOrDefault(0L)
                            if (curPos > 0L) pendingResumeMs = curPos
                            // 1~2 次：解码器静默卡死（如 HEVC 超纲），先同档重拉一次干净流；
                            // 同档还不行才拉黑当前高度与编码换其它档位。
                            if (autoHealCount >= 2) {
                                if (curH > 0) failedHeights.add(curH)
                                failedCodecs.add("hevc")
                            }
                            lastFailRaw = "first frame timeout (codec silent stall)"
                            playStartAt = nowMs
                            Log.e("Playback", "first-frame watchdog heal #$autoHealCount ep=$index curH=$curH state=${player.playbackState} resume=$pendingResumeMs")
                            live?.let { (r, p) ->
                                live = null
                                runCatching { p.stop() }
                                runCatching { r.close() }
                            }
                            queued.values.forEach { dropReady(it) }
                            queued.clear()
                            runCatching { player.stop(); player.clearMediaItems() }
                            awaitingFirstFrame = false
                            firstFrameDrawn = false
                            ps.preparing = true
                            ps.failed = null
                            ps.attempt += 1
                        } else {
                            awaitingFirstFrame = false
                            firstFrameDrawn = true // 停止重复触发
                            ps.preparing = false
                            ps.failed = "这一集片源一直连不上，点「重试」再试"
                        }
                    }
                }
                // 卡顿看门狗：进度 8 秒没动（且不在准备/切集/暂停）就重新取流。
                // 只重试 2 次，避免坏片源无限重建代理；仍失败就把错误交给 UI。
                when (watchdog.onTick(
                    position = position,
                    now = nowMs,
                    active = player.isPlaying || player.playbackState == Player.STATE_BUFFERING,
                    preparing = ps.preparing,
                    switching = ps.switching,
                )) {
                    StallWatchdog.Decision.RETRY -> {
                        val curVid = episodes.getOrNull(index - 1)?.vid.orEmpty()
                        if (position > 0L) pendingResumeMs = position
                        Log.e(
                            "Playback",
                            "stalled series=$seriesId ep=$index vid=$curVid pos=$position " +
                                "state=${player.playbackState} buffer=${player.bufferedPosition} " +
                                "retry=${watchdog.retryCount}",
                        )
                        // 第一次卡顿先降一档再重试：电视硬解 1080 偶发卡死，720 通常就正常
                        if (watchdog.retryCount == 1 && Store.maxHeight > 720 && (defWant == 0 || defWant > 720)) {
                            defWant = 720
                            Log.e("Playback", "stall downgrade to 720p")
                        }
                        ps.preparing = true
                        ps.failed = null
                        // 卡顿时给用户明确提示（片源波动正在自动恢复），别只对着黑屏干等
                        prepareNote = "片源波动，正在自动恢复…"
                        ps.attempt += 1
                        LogUploader.requestUpload(context)
                    }
                    StallWatchdog.Decision.GIVE_UP -> {
                        val curVid = episodes.getOrNull(index - 1)?.vid.orEmpty()
                        Log.e(
                            "Playback",
                            "watchdog give up series=$seriesId ep=$index vid=$curVid " +
                                "pos=$position retry=${watchdog.retryCount}",
                        )
                        ps.failed = "播放卡住了，点「重试」再试一次"
                        ps.preparing = false
                        LogUploader.requestUpload(context)
                    }
                    StallWatchdog.Decision.NONE -> Unit
                }
                // 快播完时抓一帧备着（只抓不显示，等这一集真的结束再盖）。
                // 抓得越晚越接近真正的末帧，所以窗口内每一拍都重抓一次、取最新的
                val total = player.duration
                if (player.isPlaying && total > 0) {
                    val remain = total - player.currentPosition
                    if (remain in 100..900) captureLastFrame()
                }
                // 定格帧什么时候盖、什么时候撤，都以播放器状态为准（不依赖回调顺序）：
                //   盖 = 抓到了帧 + 现在没在播（换集间隙 / 播完）+ 帧不超过 6 秒
                //   撤 = 又开始播了（新一集出画）或盖满 3 秒（起播失败别一直糊着）
                if (heldFrame != null && !heldVisible && !player.isPlaying && nowMs - heldAt < 6_000) {
                    heldVisible = true
                    heldShownAt = nowMs
                }
                if (heldVisible && (player.isPlaying || nowMs - heldShownAt > 3_000)) {
                    heldVisible = false
                    heldFrame = null
                }
                // 顺手记下这一集看到哪儿：播放页被销毁（比如跳详情页）后回来能接着看
                // 写盘挪到 IO 线程：以前每 400ms 在主线程解析并回写整份历史 JSON，
                // 条目越多越顿；同时把历史行回写从 4 秒放宽到 10 秒（暂停/切集/退出都会补写）
                if (!feed) {
                    // 必须 curIndex/curEpisodes：index 是 remember(startIndex) 的状态对象，
                    // 首次导航栈同步后 startIndex 变化会重建一份新的；这个循环是
                    // LaunchedEffect(player) 启动的，手里攥着旧的那份。用旧值写历史
                    // 就是「连播看了几十集、历史一直停在开场那一集」的根因。
                    val ep = curEpisodes.getOrNull(curIndex - 1)
                    withContext(Dispatchers.IO) {
                        ep?.let { Store.markPos(it.vid, position) }
                    }
                    // 历史 = 最近一次真实播放：真正播过 3 秒才写，点开马上退出不算。
                    // 第一笔立即写，之后每 4 秒刷新当前集数/秒数；换到低集数也照实更新。
                    if (ep != null && playedThisEpisode >= 3_000L && position > 0L &&
                        (reportTick % 10 == 0 || !historyWritten)
                    ) {
                        val first = !historyWritten
                        historyWritten = true
                        val t = title
                        val cover = curCover
                        withContext(Dispatchers.IO) {
                            HistoryReporter.onPlayed(curSeries, t, cover, curIndex, curCount, position)
                        }
                        // 本地第一笔就推一次云端；之后每 20 秒推一次（内部有 10 秒节流）
                        if (first || reportTick % 50 == 0) HistoryReporter.sync()
                    }
                }
                // 50 拍≈20 秒：把秒级位置报给官方（互通的关键，手机端能看到看到第几秒）。
                // 开头 5 秒不报（刚点进来就退出不该把云端进度压回开头）；
                // 上报走 IO，不能卡住这个 400ms 循环。
                if (reportTick % 50 == 0 && playedThisEpisode >= 5_000L) {
                    val ep = curEpisodes.getOrNull(curIndex - 1)
                    val pos = position
                    if (ep != null && pos > 0) {
                        launch(Dispatchers.IO) {
                            val ok = runCatching {
                                HistoryReporter.reportOfficial(curSeries, ep.vid, curIndex, pos)
                            }.getOrDefault(false)
                            Log.d("PadReport", "ep=$curIndex pos=${pos}ms ok=$ok")
                        }
                    }
                }
            }
            reportTick++
            delay(400)
        }
    }

    // 弹幕：官方滚窗协议——从当前窗口拉到「播到哪拉到哪」，has_more=false 收尾
    LaunchedEffect(seriesId, index, episodes.size) {
        dmItems = emptyList()
        val ep = episodes.getOrNull(index - 1) ?: return@LaunchedEffect
        val totalMs = if (ep.duration > 0) ep.duration * 1000L else 0L
        var cursor = ""
        var start = 0L
        val acc = mutableListOf<DmItem>()
        var guard = 0
        while (guard++ < 60) {
            val page = withContext(Dispatchers.IO) {
                runCatching { Api.danmakuPage(ep.vid, seriesId, start, totalMs, cursor) }.getOrNull()
            } ?: break
            if (page.items.isNotEmpty()) {
                acc.addAll(page.items)
                dmItems = acc.sortedBy { it.offsetMs }
            }
            if (!page.hasMore) break
            val next = if (page.nextStart > start) page.nextStart else start + 30_000L
            if (totalMs > 0 && next > totalMs + 5_000L) break
            // 播到窗口边界附近再拉下一窗（官方就是播到哪拉到哪，一次拉全会触发风控降级）。
            // 原来是 while(position<…)delay(500) 死等：暂停时 position 不动，
            // 它就每 500ms 空转一次、最长转 10 分钟。改成挂在 position 的快照流上，
            // 位置不变就完全不被唤醒，最多等 10 分钟兜底。
            withTimeoutOrNull(600_000L) {
                snapshotFlow { position }.first { it >= next - 5_000L }
            }
            cursor = page.cursor
            start = next
        }
    }

    LaunchedEffect(ui.hint) {
        if (ui.hint != null) {
            delay(2_200)
            ui.hint = null
        }
    }

    /**
     * 一暂停就把控制台亮出来：暂停时用户就是要操作，这时候藏起来没道理。
     *
     * 但**切集/缓冲也会让 playing 变 false**（ExoPlayer 换源那一瞬），
     * 原来不加判断，于是「上一集播完接下一集」必然弹一次控制条，
     * 连播体验直接断掉。ps.preparing 期间一律不弹。
     */
    /**
     * 换源那一秒 playing 会抖一下（STATE_ENDED → IDLE → BUFFERING → READY），
     * 期间一律不算「暂停」，否则连播必弹一次控制条。
     */
    LaunchedEffect(index) {
        ps.switching = true
        watchdog.reset()
        delay(1_000)
        ps.switching = false
    }

    LaunchedEffect(playing, ps.preparing, ps.switching) {
        if (playing || ps.preparing || ps.switching) return@LaunchedEffect
        // 不要「一停就亮」。换集瞬间 playing 会抖一串（ENDED → IDLE → BUFFERING → READY），
        // 原来只靠上面那个 1 秒的 ps.switching 挡着；新一集要是超过 1 秒才起来
        // （缓冲慢、片子大），这一秒一过就被判成「用户暂停了」，控制条闪出来一条。
        // 表现就是连播时偶尔闪一下、没规律（几十集里出现好几次）。
        // 现在改成：真停了以后再等 1.5 秒复核，确实还停着才亮。
        delay(1_500)
        if (playing || ps.preparing || ps.switching) return@LaunchedEffect
        // 电视上：用户刚按过 ←/→（快进会短暂缓冲）或确定（主动暂停），
        // 这时候 isPlaying 变 false 是「他要的效果」，不能顺手把控制条亮出来 ——
        // 一亮就把焦点抢进按钮行，第二下右键就变成移动焦点了。
        val justActed = System.currentTimeMillis() - ui.lastActionAt < 1_500L
        // 刷剧模式没有控制台，暂停就只暂停，不亮条、不抢焦点
        if (!feed && !(isTv && justActed)) {
            ui.controlsVisible = true
            ui.lastActionAt = System.currentTimeMillis()
            Log.d("chrome", "auto show paused index=$index")
        }
    }

    /**
     * 5 秒没操作才收起。
     *
     * 注意：焦点在按钮行时也不能排除自动收起，否则用户按下键唤出控制条后，
     * 播放键拿到焦点就会让 5 秒计时直接返回，控制条永久挂在画面上。
     * 收起后由下面的 visible 监听统一清焦点并把焦点还给全屏层。
     */
    LaunchedEffect(ui.controlsVisible, ui.menu, ui.editing, ui.lastActionAt, playing, chromeFocused) {
        if (!ui.controlsVisible || !playing || ui.menu != PlayerMenu.None || ui.editing) {
            return@LaunchedEffect
        }
        delay(5000)
        if (System.currentTimeMillis() - ui.lastActionAt < 4900) return@LaunchedEffect
        ui.controlsVisible = false
    }

    LaunchedEffect(seekNoticeTick) {
        if (seekNoticeTick == 0) return@LaunchedEffect
        delay(1_200L)
        seekNotice = null
    }

    // 控制条收起时焦点标记一起复位，并把焦点还给全屏层：
    // 暂停后点返回收条时，按钮行节点被移除会导致焦点悬空，方向键/确定全失灵。
    LaunchedEffect(ui.controlsVisible) {
        if (!ui.controlsVisible) {
            chromeFocused = false
            runCatching { focusManager.clearFocus() }
            runCatching { focus.requestFocus() }
        }
    }

    /**
     * 浮层（倍速/清晰度/选集/弹幕设置）的焦点由 PlayerChrome 内部接管：
     * 打开时直接请求面板首项，关闭时送回按钮行。这里只把「开着浮层」当作在控制台上，
     * 免得 5 秒计时把面板连同控制条一起收掉。
     */
    LaunchedEffect(ui.menu) {
        if (ui.menu != PlayerMenu.None) chromeFocused = true
    }

    val mark = { ui.lastActionAt = System.currentTimeMillis() }

    fun seekBy(deltaMs: Long) {
        val max = (ps.duration - 800).coerceAtLeast(0)
        player.seekTo((player.currentPosition + deltaMs).coerceIn(0, max))
        mark()
    }

    // 遥控器连按加速：一路按着同一个方向时步长 5 → 10 → 20 → 40 秒，
    // 停手 1.2 秒后回到 5 秒。电视上没有可拖动的进度条，一下一下按 5 秒
    // 要到片尾得按几十次；加这一层之后一次长按就能走到任意位置，
    // 而单次轻按的手感仍然是原来的 5 秒。
    var seekDir by remember { mutableStateOf(0) }
    var seekAt by remember { mutableStateOf(0L) }
    var seekStep by remember { mutableStateOf(5_000L) }

    fun seekByKey(dir: Int) {
        val now = System.currentTimeMillis()
        seekStep = if (dir == seekDir && now - seekAt < 1_200) {
            (seekStep * 2).coerceAtMost(40_000L)
        } else {
            5_000L
        }
        seekDir = dir
        seekAt = now
        seekBy(dir * seekStep)
        seekNotice = (if (dir > 0) "快进 " else "快退 ") + (seekStep / 1000) + " 秒"
        seekNoticeTick += 1
    }

    /** 失败页重试统一入口：连按只受理一次；退避结束后由 failed=null 复位。 */
    fun retryPlayback() {
        if (retryQueued || ps.failed == null) return
        retryQueued = true
        if (detailError != null) {
            detailError = null
            detailLoaded = false
            detailRetry++
            return
        }
        // 用户手动点「重试」：重置自动配额，给用户全新一轮完整恢复机会
        autoHealCount = 0
        failedHeights.clear()
        failedCodecs.clear()
        pendingResumeMs = runCatching { player.currentPosition }.getOrDefault(0L)
        lastFailRaw = "manual retry"
        playStartAt = System.currentTimeMillis()
        ps.attempt += 1
    }

    fun enterChrome() {
        ui.controlsVisible = true
        mark()
        // 焦点交给 PlayerChrome：控制条这一帧才刚可见，按钮还没上屏，
        // 在这里 requestFocus 会抛「FocusRequester is not initialized」并被吞掉，
        // 结果焦点留在全屏层，遥控器怎么按都进不了按钮行。
        // tick 每次按 ↓ 都变，保证即使 focusOnShow 已经是 true 也会重试。
        chromeFocused = true
        chromeFocusTick += 1
    }

    fun leaveChrome() {
        chromeFocused = false
        mark()
        focusManager.clearFocus()
        runCatching { focus.requestFocus() }
    }

    /**
     * 刷剧模式键位（TV 极简版，控制台不出现）：
     * ↑/↓ = 上一部/下一部，确定 = 暂停/继续；
     * ← = 当前剧详情页，→ = 当前剧的完整播放页（普通播放器/完整选集）；
     * 返回 = 退出刷剧。
     */
    fun feedNativeKeys(ev: KeyEvent): Boolean {
        if (ev.type != KeyEventType.KeyDown) return false
        return when (ev.nativeKeyEvent.keyCode) {
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (player.isPlaying) player.pause() else player.play()
                mark()
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player.play()
                mark()
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player.pause()
                mark()
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> {
                onFeedStep?.invoke(1)
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                onFeedStep?.invoke(-1)
                true
            }
            else -> false
        }
    }

    fun feedKeys(ev: KeyEvent): Boolean = feedNativeKeys(ev) || when (ev.key) {
        Key.Back -> { onBack(); true }
        Key.DirectionCenter, Key.Enter, Key.Spacebar -> {
            if (player.isPlaying) player.pause() else player.play()
            mark()
            true
        }
        Key.DirectionLeft -> { onDetail(); true }
        Key.DirectionRight -> { (onFeedFull ?: onDetail)(); true }
        Key.DirectionUp -> { onFeedStep?.invoke(-1); true }
        Key.DirectionDown -> { onFeedStep?.invoke(1); true }
        else -> false
    }

    /**
     * TV 键位（遥控器）：
     * - 确认 = 暂停/继续，**不弹控制条**（焦点在按钮行时交给按钮自己）
     * - ←/→ = 快退/快进（单按 5 秒，连按加速到 40 秒），**不弹控制条**（焦点在按钮行时交给焦点移动）
     * - ↑ = 呼出控制条；↓ = 呼出控制条并进入按钮行
     * - 返回 = 关浮层 → 退出按钮行 → 收控制条 → 退出播放
     *
     * 「不弹控制条」是硬要求：以前快进会让 player 短暂缓冲，触发
     * 「暂停就亮控制条」那段逻辑，第一下右键就把焦点抢进按钮行，
     * 连按两下快进根本按不出来。
     *
     * 为什么要这么分：如果确认键永远等于暂停，控制条上的「选集/倍速」就永远按不到；
     * 反过来如果永远交给按钮，控制条一显示就没法暂停。用「有没有进按钮行」区分最直观。
     */
    /**
     * 电视遥控器/外接遥控上的「媒体键、数字键」：
     * - ⏯/耳机键 = 暂停继续
     * - 数字 1–9 = 跳到 10%–90%，0 = 回开头（比连按 ←/→ 找位置直观）
     * - 上一曲/下一曲 = 上一集/下一集
     * 这些键不会经过 Compose 的 Key 映射（各家遥控 keyCode 不统一），所以直接用 keyCode。
     */
    fun tvNativeKeys(ev: KeyEvent): Boolean {
        if (ev.type != KeyEventType.KeyDown) return false
        val nk = ev.nativeKeyEvent.keyCode
        when (nk) {
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (player.isPlaying) player.pause() else player.play()
                mark()
                return true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player.play()
                mark()
                return true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player.pause()
                mark()
                return true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (index < episodes.size) index += 1
                return true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (index > 1) index -= 1
                return true
            }
            android.view.KeyEvent.KEYCODE_0 -> {
                player.seekTo(0); mark(); return true
            }
        }
        if (nk in android.view.KeyEvent.KEYCODE_1..android.view.KeyEvent.KEYCODE_9) {
            val n = nk - android.view.KeyEvent.KEYCODE_1 + 1
            val d = runCatching { player.duration }.getOrDefault(0L)
            if (d > 0) {
                player.seekTo(d * n / 10)
                mark()
            }
            return true
        }
        return false
    }

    fun tvKeys(ev: KeyEvent): Boolean = tvNativeKeys(ev) || when (ev.key) {
        Key.Back -> when {
            ui.menu != PlayerMenu.None -> { ui.menu = PlayerMenu.None; mark(); true }
            // 控制条显示时一次返回直接收起；不要先只走 leaveChrome 清焦点，
            // 否则暂停状态下条不会自动收，用户会看到「焦点没了、条还在」，
            // 再按一次返回反而退出播放。收起后焦点交给全屏层。
            ui.controlsVisible -> {
                chromeFocused = false
                ui.controlsVisible = false
                mark()
                runCatching { focusManager.clearFocus() }
                runCatching { focus.requestFocus() }
                true
            }
            else -> { onBack(); true }
        }
        Key.DirectionCenter, Key.Enter, Key.Spacebar ->
            // 起播失败时，遥控器「确定」= 重试（以前失败只能退出重进）
            if (ps.failed != null) { retryPlayback(); true }
            else if (chromeFocused) false else {
                if (player.isPlaying) player.pause() else player.play()
                mark()
                true
            }
        Key.DirectionLeft ->
            if (ps.failed != null) true else if (chromeFocused) false else { seekByKey(-1); true }
        Key.DirectionRight ->
            if (ps.failed != null) true else if (chromeFocused) false else { seekByKey(1); true }
        Key.DirectionDown ->
            if (ps.failed != null) true
            else if (ui.menu != PlayerMenu.None) false
            // 已经在按钮行：吃掉，别把焦点甩出控制台（甩出去就变成快进了，看着像坏了）
            else if (chromeFocused) true
            else { enterChrome(); true }
        Key.DirectionUp ->
            if (ps.failed != null) true
            else if (ui.menu != PlayerMenu.None) false
            else if (chromeFocused) { leaveChrome(); true }
            else if (!ui.controlsVisible) { ui.controlsVisible = true; mark(); true }
            else false
        else -> false
    }

    /** Pad 键位（触屏为主，这里只服务外接键盘/鼠标，保持原有手感）。 */
    fun padKeys(ev: KeyEvent): Boolean = when (ev.key) {
        Key.Back -> when {
            ui.menu != PlayerMenu.None -> { ui.menu = PlayerMenu.None; true }
            ui.controlsVisible -> { ui.controlsVisible = false; true }
            else -> { onBack(); true }
        }
        Key.DirectionCenter, Key.Enter -> {
            if (ui.controlsVisible) {
                false // 控制条显示时，确定键交给聚焦的按钮
            } else {
                if (player.isPlaying) player.pause() else player.play()
                true
            }
        }
        Key.DirectionLeft ->
            if (ui.controlsVisible) false else { seekByKey(-1); true }
        Key.DirectionRight ->
            if (ui.controlsVisible) false else { seekByKey(1); true }
        Key.DirectionUp, Key.DirectionDown ->
            if (!ui.controlsVisible) { ui.controlsVisible = true; true } else false
        else -> false
    }

    /**
     * 关评论面板，并把焦点还给全屏层。面板自己持有焦点，节点一移除焦点就悬空；
     * 不显式还焦点的话，关面板后遥控器方向键/确定全部失灵（只剩返回可用）。
     */
    fun closeComments() {
        if (!ui.commentsOpen) return
        ui.commentsOpen = false
        focusManager.clearFocus()
        runCatching { focus.requestFocus() }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focus)
            .focusProperties { canFocus = !feedPanelOpen }
            .focusable()
            .onFocusChanged { rootHasFocus = it.hasFocus }
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                // 评论面板打开时：返回先关面板，其它键交给面板（焦点在列表/输入框上）
                if (ui.commentsOpen) {
                    if (ev.key == Key.Back) {
                        closeComments()
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                // 错误态：返回键退出；其余交给聚焦的「重试」按钮（确定=重试），别被全屏层吃掉
                if (ps.failed != null) {
                    if (ev.key == Key.Back) {
                        if (feed) (onFeedBackWhenError ?: onBack)() else onBack()
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                mark()
                if (feed) feedKeys(ev) else if (isTv) tvKeys(ev) else padKeys(ev)
            },
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    this.player = player
                    // 换集时保留上一集最后一帧：默认 reset 会清空 Surface，
                    // 在电视上就是那零点几秒的黑闪
                    runCatching { setKeepContentOnPlayerReset(true) }
                    playerViewRef = this
                }
            },
            update = { view -> if (view.player !== player) view.player = player },
            modifier = Modifier
                .fillMaxSize()
                // 原版同款手势层：单击=控制条显隐，双击=暂停/继续，左右滑=±10 秒
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            // 刷剧模式没有控制台：单击 = 播放/暂停（和 PC 刷剧页一致）
                            if (feed) {
                                if (player.isPlaying) player.pause() else player.play()
                            } else if (ui.menu != PlayerMenu.None) {
                                ui.menu = PlayerMenu.None
                            } else {
                                ui.controlsVisible = !ui.controlsVisible
                            }
                            mark()
                        },
                        onDoubleTap = {
                            if (player.isPlaying) player.pause() else player.play()
                            mark()
                        },
                    )
                }
                .pointerInput(Unit) {
                    var acc = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { acc = 0f },
                        onHorizontalDrag = { change, amount ->
                            acc += amount
                            change.consume()
                        },
                        onDragEnd = {
                            // 右滑快进 5 秒、左滑快退 5 秒（阈值 50px，避免手抖误触）
                            if (kotlin.math.abs(acc) > 50) seekBy(if (acc > 0) 5_000 else -5_000)
                        },
                    )
                }
                // 刷剧（触屏）：上滑 = 下一部，下滑 = 上一部（PC 是滚轮，同一语义）
                .pointerInput(feed) {
                    if (!feed) return@pointerInput
                    var dx = 0f
                    var dy = 0f
                    detectDragGestures(
                        onDragStart = { dx = 0f; dy = 0f },
                        onDragEnd = {
                            if (kotlin.math.abs(dy) > 80 && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                                onFeedStep?.invoke(if (dy < 0) 1 else -1)
                            }
                        },
                    ) { change, amount ->
                        dx += amount.x
                        dy += amount.y
                        change.consume()
                    }
                },
        )

        // 换集瞬间顶住黑屏：把上一集最后一帧盖在画面上，新一集出画
        // （onRenderedFirstFrame）就撤掉。压弹幕之下、控制条之上。
        // 只在「这一集已经结束/播放器已切源」时显示 —— 抓帧时还在播，不能提前盖。
        if (heldVisible) {
            heldFrame?.let { bmp ->
                androidx.compose.foundation.Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // 弹幕层压在画面之上、控制条之下；不接指针
        DanmakuLayer(
            player = player,
            items = dmItems,
            enabled = dmOn && !ps.preparing,
            opacity = dmOpacity,
            fontScale = dmFont,
            density = dmDensity,
            area = dmArea,
        )

        if (ps.preparing && ps.showSpinner) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("正在准备播放…", color = Color.White, fontSize = 16.sp)
                    if (prepareNote.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            prepareNote,
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 13.sp,
                        )
                    }
                }
            }
        }

        ps.failed?.let { msg ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(msg, color = TextMain, fontSize = 15.sp)
                    Spacer(Modifier.height(14.dp))
                    Box(
                        Modifier
                            .focusRequester(failFocus)
                            .background(
                                if (retryQueued) PanelHi.copy(alpha = 0.55f) else PanelHi,
                                RoundedCornerShape(10.dp),
                            )
                            .clickable(enabled = !retryQueued) { retryPlayback() }
                            .padding(horizontal = 22.dp, vertical = 10.dp),
                    ) {
                        Text(
                            if (retryQueued) "重试中…" else "重试",
                            color = if (retryQueued) TextDim else TextMain,
                            fontSize = 14.sp,
                        )
                    }
                }
            }
        }

        seekNotice?.let { notice ->
            Box(
                Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xB3000000))
                    .padding(horizontal = 22.dp, vertical = 10.dp),
            ) {
                Text(notice, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        if (ui.controlsVisible) {
            // 顶部：返回胶囊 + 标题/集数 + 详情胶囊（原版播放页形态）
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(0x99000000), Color(0x00000000))))
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 26.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isTv) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0x40FFFFFF))
                            .clickable { onBack() }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("←", color = Color.White, fontSize = 15.sp)
                        Spacer(Modifier.width(5.dp))
                        Text("返回", color = Color.White, fontSize = 14.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                }
                Column {
                    Text(
                        title,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        style = TextStyle(
                            shadow = Shadow(Color(0xCC000000), offset = Offset(0f, 1f), blurRadius = 4f),
                        ),
                    )
                    Spacer(Modifier.height(3.dp))
                    Text("第 $index 集 / 共 ${episodes.size} 集", color = Color(0x99FFFFFF), fontSize = 12.sp)
                }
                Spacer(Modifier.weight(1f))
                // 电视上这枚胶囊遥控器够不到（焦点进不来），入口已挪到控制条最右侧；
                // Pad 是触摸为主，顶部这颗留着更好点。
                if (!isTv) {
                    Text(
                        "详情",
                        color = Color.White,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0x40FFFFFF))
                            .clickable { onDetail() }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }

        // 控制台（与 Windows 版同一套：细进度条 + 图标行 + 右侧功能组）
        val curKbps = run {
            val b = ps.tiers.maxByOrNull { it.size }?.size ?: 0L
            if (ps.duration > 0 && b > 0) (b * 8 / ps.duration).toInt() else 0
        }
        PlayerChrome(
            menu = ui.menu,
            // ↑ 只亮控制条（不抢焦点，左右键照常快进）；↓ 进来时才把焦点交给按钮行
            focusOnShow = chromeFocused,
            focusRequest = chromeFocusTick,
            // 评论面板是模态的：它开着时控制条不许再 requestFocus（会从面板手里抢焦点）
            modalOpen = ui.commentsOpen,
            onMenu = {
                ui.menu = it
                // 浮层关闭也算一次操作，否则关完立刻开始倒计时
                if (it == PlayerMenu.None) ui.lastActionAt = System.currentTimeMillis()
            },
            visible = ui.controlsVisible,
            position = position,
            duration = ps.duration,
            playing = playing,
            speed = speed,
            definitions = ps.tiers.filter { it.playable }.map { it.height },
            definition = ps.curDef,
            kbps = curKbps,
            episodes = episodes,
            index = index,
            danmakuOn = dmOn,
            dmOpacity = dmOpacity,
            dmFontScale = dmFont,
            dmDensity = dmDensity,
            dmArea = dmArea,
            onSeek = { player.seekTo(it); mark() },
            onTogglePlay = {
                if (player.isPlaying) player.pause() else player.play()
                mark()
            },
            onPrev = {
                mark()
                if (index > 1) onSwitch(seriesId, index - 1)
            },
            onNext = {
                mark()
                if (index < episodes.size) onSwitch(seriesId, index + 1)
            },
            onSpeed = { s ->
                speed = s
                Store.speed = s
                player.setPlaybackSpeed(s)
                mark()
            },
            onDefinition = { /* 已禁用：清晰度恒自动最高档，用户不可手选 */ },
            onPickEpisode = {
                mark()
                onSwitch(seriesId, it)
            },
            onToggleDanmaku = {
                dmOn = !dmOn
                Store.danmakuOn = dmOn
                mark()
            },
            onDmSettings = { o, f, d, a ->
                dmOpacity = o; dmFont = f; dmDensity = d; dmArea = a
                Store.dmOpacity = o; Store.dmFontScale = f
                Store.dmDensity = d; Store.dmArea = a
                mark()
            },
            onSendDanmaku = { text ->
                val ep = episodes.getOrNull(index - 1)
                when {
                    ep == null -> ui.hint = "这一集还没准备好"
                    !Store.loggedIn -> ui.hint = "登录后才能发弹幕"
                    else -> {
                        val at = runCatching { player.currentPosition }.getOrDefault(0L)
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { Api.sendDanmaku(ep.vid, seriesId, text, at) }
                                    .getOrDefault(false)
                            }
                            ui.hint = if (ok) "弹幕已发送" else "弹幕发送失败"
                        }
                    }
                }
                mark()
            },
            onEditingChange = { ui.editing = it },
            isTv = isTv,
            playFocus = if (isTv) playFocus else null,
            // 控制条最右侧的「详情」：电视上这是唯一入口（顶部胶囊遥控器够不到）；
            // Pad 顶部那颗能点，这里不重复
            onDetail = if (isTv) onDetail else null,
            // 真实焦点状态回流：焦点在按钮行/浮层上时，←/→ 交给焦点移动，其他时候才是快进快退
            onChromeFocus = { chromeFocused = it },
            fav = fav,
            onToggleFav = {
                val target = !fav
                favUserChanged = true
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { ShelfRepository.toggle(ShelfKind.Favorite, seriesId, target) } }
                    if (Store.contains("favorite", seriesId) != target) Store.toggle("favorite", seriesId)
                    withContext(Dispatchers.Main) { fav = target }
                    ui.hint = if (target) "已收藏" else "已取消收藏"
                    mark()
                }
            },
            onComments = {
                ui.commentsOpen = true
                // 面板自己会拿焦点；控制条这边先退出焦点态，5 秒后自动收起
                chromeFocused = false
            },
        )

        // 单集评论面板：盖在播放器上，TV 只读、Pad 可发
        if (ui.commentsOpen) {
            val vid = episodes.getOrNull(index - 1)?.vid.orEmpty()
            if (vid.isNotBlank()) {
                EpisodeCommentsPanel(
                    vid = vid,
                    seriesId = seriesId,
                    readOnly = isTv,
                    onClose = { closeComments() },
                )
            }
        }

        // 刷剧模式：暂停时给一个明显的暂停图标，否则「按了确定没反应」分不清是暂停还是卡了
        if (feed && !player.isPlaying) {
            Box(Modifier.align(Alignment.Center)) {
                Box(
                    Modifier.size(76.dp)
                        .background(Color(0x66000000), RoundedCornerShape(38.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("‖", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        // 刷剧模式：控制台不出现，只留底部信息条（小封面 + 剧名/评分 + 集数·第几部 + 细进度条，纯展示不参与焦点）
        if (feed) {
            val feedCover = detailCover
            Column(
                Modifier.align(Alignment.BottomStart)
                    .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 小封面缩略图（约 64×36 圆角）；没拿到封面就留个半透明占位
                    Box(
                        Modifier.width(64.dp).height(36.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x33FFFFFF)),
                    ) {
                        if (feedCover.isNotEmpty()) {
                            AsyncImage(
                                model = feedCover,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                title.ifBlank { "刷剧" },
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val feedScore = detailScore.takeIf { it.isNotBlank() }
                            if (feedScore != null) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    feedScore,
                                    color = Color(0xFFFFD24A),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "第 ${index} 集" + (feedLabel?.let { " · $it" } ?: ""),
                            color = Color.White.copy(alpha = 0.55f),
                            fontSize = 12.sp,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier.fillMaxWidth().height(2.dp)
                        .background(Color.White.copy(alpha = 0.18f)),
                ) {
                    val frac = if (ps.duration > 0) (position.toFloat() / ps.duration).coerceIn(0f, 1f) else 0f
                    Box(
                        Modifier.fillMaxWidth(frac).height(2.dp)
                            .background(Color(0xCCFF4A3D)),
                    )
                }
            }
            if (feedTipVisible) {
                Text(
                    if (isTv) "↑↓ 换剧 · 确定暂停 · 返回退出" else "上下滑换剧 · 单击暂停",
                    color = Color.White.copy(alpha = 0.75f),
                    fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.TopStart).padding(20.dp),
                )
            }
        }

        // 提示条（发送结果之类）：控制条上方居中的小胶囊
        ui.hint?.let { msg ->
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 96.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xE616161A))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                Text(msg, color = Color.White, fontSize = 12.sp)
            }
        }
    }
}

// 预取/选源（ReadyEpisode / buildReady）见 PlaybackSourcePlanner.kt

/**
 * 粗略判断一帧是不是全黑。
 *
 * 抓帧这条路有两种失败：PixelCopy 拿不到内容（硬件视频层取不到时给全黑），
 * 或者本来就播到黑场。全黑帧拿来当定格帧等于没顶住，反而更糟 —— 直接丢弃。
 */
private fun isMostlyBlack(bmp: android.graphics.Bitmap): Boolean {
    val w = bmp.width
    val h = bmp.height
    if (w <= 0 || h <= 0) return true
    val stepX = (w / 12).coerceAtLeast(1)
    val stepY = (h / 12).coerceAtLeast(1)
    var bright = 0
    var samples = 0
    var y = stepY
    while (y < h) {
        var x = stepX
        while (x < w) {
            val c = runCatching { bmp.getPixel(x, y) }.getOrDefault(0)
            val lum = ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
            if (lum > 40) bright++
            samples++
            x += stepX
        }
        y += stepY
    }
    return samples == 0 || bright * 100 / samples < 3
}
