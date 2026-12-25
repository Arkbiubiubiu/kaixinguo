package com.kaixinguo.pc

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

/**
 * 播放内核：**FFmpeg 解码 → Compose 画帧 + 声卡出声**。
 *
 * 为什么不用 JavaFX MediaView：片源是 HEVC，JavaFX 只解 H.264/AAC。
 * 这里两路 FFmpeg：
 * - 视频 `-c:v mjpeg -q:v 1 -f image2pipe` 出压缩帧（2026-12-18 起，原来是 rawvideo），Skia makeFromEncoded 解码
 * - 声音 `-f s16le` 喂 SourceDataLine，**音频播放位置就是主时钟**
 *
 * 起播/切集/拖动 = 带 `-ss` 重启两个进程；暂停 = 停进程记位置。
 */
class VideoEngine(
    private val sourceUrl: String,
    private val audioBus: SeamlessAudioBus? = null,
) {

    companion object {
        private const val AUDIO_PREBUFFER_BYTES = 64 * 1024
        private val AUDIO_STREAM_SEQ = java.util.concurrent.atomic.AtomicLong(0L)
        private const val PROBE_TERMINAL = "At least one output file must be specified"
    }

    data class Info(
        val width: Int,
        val height: Int,
        val fps: Double,
        val hasAudio: Boolean,
        val durationMs: Long,
    )

    private data class ProbeParsed(
        val width: Int?,
        val height: Int?,
        val fps: Double?,
        val hasAudio: Boolean,
        val durationMs: Long?,
        val complete: Boolean,
    )

    var frame by mutableStateOf<ImageBitmap?>(null)
        private set

    var playing by mutableStateOf(false)
        private set

    var positionMs: Long = 0L
        private set

    var info: Info? = null
        private set

    var onEnded: (() -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pumpJob: Job? = null

    private var videoProc: Process? = null
    private var audioProc: Process? = null
    private var audioLine: SourceDataLine? = null
    private var audioThread: Thread? = null
    private var sharedAudioLeaseId = 0L
    @Volatile
    private var sharedAudioStartOk = false
    @Volatile
    private var audioPrebufferReady: CountDownLatch? = null
    @Volatile
    private var audioBusReady: CountDownLatch? = null
    @Volatile
    private var audioStartWriting: CountDownLatch? = null
    @Volatile
    private var audioActivated = false
    @Volatile
    private var prewarmSeq = -1L
    @Volatile
    private var activeVideoSeq = -1L
    @Volatile
    private var activeVideoGpu = false
    private val gpuFallbackSeq = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)
    private val enhancementCmd = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var forceCpuEnhancement = false
    @Volatile
    private var released = false
    private val lifecycleLock = Any()

    private var baseMs = 0L
    private var baseNanos = 0L

    @Volatile
    private var pausedAtMs = 0L

    @Volatile
    private var stopping = false

    /** 本次结束的解码进程退出码：0=自然读到结尾(真播完)；非0=异常中断。供播放器判断“是否该跳下一集”。 */
    @Volatile
    var lastEndExitCode: Int = -999
        private set

    private var lastClockMs = 0L
    private var lastPaintedMediaMs = 0L

    /** 起播代号：每次 start() 自增。playFrom 只在代号仍是最新时才允许走到 startAudio。 */
    private val playSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /** 声卡代号：每次 startAudio() 自增。旧声卡线程发现代号变了就自己退出，绝不两条线同时响。 */
    private val audioSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /** 音频诊断日志（写入 kaixinguo-player-trace.log，便于排查“有画面没声音”） */
    private fun traceAudio(msg: String) {
        runCatching {
            java.io.File(System.getProperty("user.home"), "kaixinguo-player-trace.log")
                .appendText("${System.currentTimeMillis()}\tAUDIO $msg\n")
        }
    }

    /**
     * 用户“是否想播放”的意图：起播/继续=true；主动暂停=false。
     * 为什么不用瞬时的 playing：换集/上一次快进后有一小段“首帧未出、playing 仍为 false”的窗口，
     * 若快进刚好落在这窗口里，用 playing 会被误当成“本来就暂停”→ 不续播、卡在暂停态（时好时坏）。
     */
    @Volatile
    private var userIntendsPlay = false

    /** 本次起播是否已经画出第一帧（冷启动首帧可能很慢，未画出前不按“落后”丢帧）。 */
    @Volatile
    private var firstPainted = false

    private var volume = 1f
    private var speed = 1f

    /** 画面增强：GPU Anime4K 修复/放大 + CAS/USM，显示尺寸直出；只在用户明确开启时增加负载 */
    @Volatile
    private var imageEnhancementEnabled = false

    // 2026-12-18：换 MJPEG 管道后把输出上限从 720 提到 1080（原 720 上限是 rawvideo 管道撑不住的历史遗留）。
    @Volatile
    private var outHeight = 1080
    @Volatile
    private var outWidth = 1920

    /** 最终视频舞台尺寸（像素）；由 Player 的 onSizeChanged 传入，增强时按它直出。 */
    @Volatile
    private var displayWidth = 0
    @Volatile
    private var displayHeight = 0

    // 16 帧缓冲（约 0.6s）吸收短时网络/解码抖动；原来 6 帧偏小，抖一下就见底卡顿
    private val queue = ArrayBlockingQueue<TimedFrame>(16)
    private lateinit var bitmap: Bitmap

    private class TimedFrame(val atMs: Long, val bytes: ByteArray)

    // ---------------- 探测 ----------------

    fun probe(): Info {
        val exe = Ffmpeg.binary() ?: error("缺少 ffmpeg")
        var lastSummary = "无输出"
        // 单次仍严格限时，避免上游挂住时卡死；但半截输出不能当完整信息使用。
        // 以前超时后会把缺省值（时长 0、25fps）直接拿去播放：30fps 片源因此按 25fps
        // 推进画面，声音按真实时钟走，几十秒内就会明显音画不同步，界面也显示 00:00。
        // 现在超时只允许重试一次；正常拿到完整流信息会立即结束，不再白等满 5 秒。
        for (attempt in 1..2) {
            val startedAt = System.currentTimeMillis()
            val p = ProcessBuilder(exe.absolutePath, "-hide_banner", "-nostdin", "-i", sourceUrl)
                .redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            synchronized(sb) { sb.append(buf, 0, n) }
                        }
                    }
                }
            }.apply { isDaemon = true; name = "kxg-probe"; start() }

            val deadline = startedAt + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val snapshot = synchronized(sb) { sb.toString() }
                val terminal = snapshot.contains(PROBE_TERMINAL)
                if (terminal || parseProbeOutput(snapshot, terminal).complete) break
                if (!p.isAlive) break
                Thread.sleep(25)
            }
            if (p.isAlive) runCatching { p.destroyForcibly() }
            runCatching { reader.join(300) }

            val text = synchronized(sb) { sb.toString() }
            val terminal = text.contains(PROBE_TERMINAL)
            val parsed = parseProbeOutput(text, terminal)
            val elapsedMs = System.currentTimeMillis() - startedAt
            tracePlay(
                "PROBE attempt=$attempt ms=$elapsedMs complete=${parsed.complete} terminal=$terminal " +
                    "dur=${parsed.durationMs} fps=${parsed.fps} audio=${parsed.hasAudio} chars=${text.length}",
            )
            if (parsed.complete) {
                val srcW = parsed.width!!
                val srcH = parsed.height!!
                val fps = parsed.fps!!
                val duration = parsed.durationMs!!
                applyOutputSize(srcW, srcH, fps)
                val result = Info(srcW, srcH, fps, parsed.hasAudio, duration)
                info = result
                return result
            }
            lastSummary =
                "时长=${parsed.durationMs ?: "缺失"} 帧率=${parsed.fps ?: "缺失"} " +
                    "音轨=${if (parsed.hasAudio) "有" else "缺失"} 输出=${text.length}字"
            if (attempt == 1) Thread.sleep(120)
        }
        error("片源信息读取不完整（$lastSummary），请重试")
    }

    private fun parseProbeOutput(text: String, terminal: Boolean): ProbeParsed {
        val duration = Regex("Duration: (\\d+):(\\d+):(\\d+(?:\\.\\d+)?)").find(text)?.let { m ->
            val (h, mnt, s) = m.destructured
            (h.toLong() * 3600 + mnt.toLong() * 60) * 1000 + (s.toDouble() * 1000).toLong()
        }?.takeIf { it > 0L }
        val videoLine = text.lineSequence().firstOrNull { it.contains("Video: ") }.orEmpty()
        val size = Regex("(\\d{2,5})x(\\d{2,5})").find(videoLine)?.let {
            val w = it.groupValues[1].toInt()
            val h = it.groupValues[2].toInt()
            if (w >= 2 && h >= 2) w to h else null
        }
        val fps = (
            Regex("([0-9]+(?:\\.[0-9]+)?) fps").find(videoLine)?.groupValues?.get(1)
                ?: Regex("([0-9]+(?:\\.[0-9]+)?) tbr").find(videoLine)?.groupValues?.get(1)
            )?.toDoubleOrNull()?.takeIf { it in 1.0..240.0 }
        val hasAudio = text.lineSequence().any { it.contains("Audio: ") }
        val complete = duration != null && size != null && fps != null && (hasAudio || terminal)
        return ProbeParsed(
            width = size?.first,
            height = size?.second,
            fps = fps,
            hasAudio = hasAudio,
            durationMs = duration,
            complete = complete,
        )
    }

    /** 普通播放保持旧口径；增强后直接按播放器舞台尺寸输出，避免 Skia 再放大把锐度抹软。 */
    private fun applyOutputSize(srcW: Int, srcH: Int, fps: Double) {
        val effectiveFps = fps.coerceAtLeast(1.0) * speed.coerceAtLeast(0.5f)
        val size = VideoEnhancer.outputSize(
            srcW, srcH, displayWidth, displayHeight, imageEnhancementEnabled, effectiveFps,
        )
        outWidth = size.width
        outHeight = size.height
    }

    // ---------------- 控制 ----------------

    private fun tracePlay(msg: String) {
        runCatching {
            java.io.File(System.getProperty("user.home"), "kaixinguo-player-trace.log")
                .appendText("${System.currentTimeMillis()}\t$msg\n")
        }
    }

    fun start(atMs: Long = 0L) {
        val seq = synchronized(lifecycleLock) {
            if (released) return
            userIntendsPlay = true
            // 每次起播发一个「代号」(只认最后一次)：连续两次 seek 会各起一路 playFrom，
            // 两路都走到 startAudio → 两条声卡线同时响 = 一个画面两个声音（12-17 17:25 事故）。
            playSeq.incrementAndGet()
        }
        scope.launch { playFrom(atMs.coerceAtLeast(0L), seq) }
    }

    /**
     * 预热下一集：视频先解出首帧并停住，音频先解出首段 PCM；两者都不占用声卡。
     *
     * 调用前先 [probe] 并设置输出尺寸/增强/音量/倍速。成功后由 [activatePrepared]
     * 在上一集片尾接管，实现切集时不再新建进程和声卡。
     */
    suspend fun prewarm(waitFirstFrameMs: Long = 4_000L): Boolean {
        val seq = synchronized(lifecycleLock) {
            if (released || audioBus == null) return false
            prewarmSeq = -1L
            val i = info ?: return false
            stopping = false
            baseMs = 0L
            baseNanos = System.nanoTime()
            positionMs = 0L
            pausedAtMs = 0L
            lastClockMs = 0L
            lastPaintedMediaMs = 0L
            lastClockSeen = -1L
            lastClockMoveNanos = System.nanoTime()
            playing = false
            firstPainted = false
            queue.clear()
            lastEndExitCode = -999
            val nextSeq = playSeq.incrementAndGet()
            if (!startVideo(0L, i, nextSeq)) return false
            val proc = videoProc ?: return false
            pumpJob?.cancel()
            scope.launch { readFrames(i, nextSeq, proc, activeVideoGpu) }
            startAudio(0L, deferUntilActivated = true)
            prewarmSeq = nextSeq
            nextSeq
        }
        val deadline = System.currentTimeMillis() + waitFirstFrameMs
        while (queue.isEmpty() && !stopping && !released &&
            seq == playSeq.get() && System.currentTimeMillis() < deadline
        ) {
            delay(20)
        }
        if (queue.isEmpty() || stopping || released || seq != playSeq.get()) return false
        synchronized(lifecycleLock) {
            if (queue.isEmpty() || stopping || released || seq != playSeq.get()) return false
            val first = queue.poll() ?: return false
            val decoded = runCatching {
                Image.makeFromEncoded(first.bytes).toComposeImageBitmap()
            }.getOrNull() ?: return false
            frame = decoded
            positionMs = first.atMs
            lastPaintedMediaMs = first.atMs
            firstPainted = true
        }
        val prebuffer = audioPrebufferReady ?: return false
        return prebuffer.await(2_000L, TimeUnit.MILLISECONDS)
    }

    /**
     * 激活预热好的下一集。共享声卡会先把旧集已写入的尾部排空，再从同一 line 继续写；
     * 首帧在 [prewarm] 时已备好，因此画面/声音几乎同时接上。
     */
    suspend fun activatePrepared(timeoutMs: Long = 3_000L): Boolean {
        val seq = prewarmSeq
        if (seq <= 0L || released || audioBus == null) return false
        val prebuffer = audioPrebufferReady ?: return false
        if (!prebuffer.await(timeoutMs, TimeUnit.MILLISECONDS)) return false
        synchronized(lifecycleLock) {
            if (released || stopping || seq != playSeq.get() || frame == null) return false
            audioActivated = true
        }
        val busReady = audioBusReady ?: return false
        if (!busReady.await(timeoutMs, TimeUnit.MILLISECONDS) || !sharedAudioStartOk) return false
        synchronized(lifecycleLock) {
            if (released || stopping || seq != playSeq.get()) return false
            baseMs = 0L
            baseNanos = System.nanoTime()
            positionMs = 0L
            playing = true
            userIntendsPlay = true
            pumpJob?.cancel()
            pumpJob = scope.launch { pumpLoop(seq) }
            audioStartWriting?.countDown()
            return true
        }
    }

    fun awaitAudioFinished(timeoutMs: Long): Boolean {
        val t = audioThread ?: return true
        runCatching { t.join(timeoutMs) }
        return !t.isAlive
    }

    private suspend fun playFrom(atMs: Long, seq: Long) {
        val started = synchronized(lifecycleLock) {
            if (released || seq != playSeq.get()) return@synchronized false
            stopProcesses()
            if (released || seq != playSeq.get()) return@synchronized false
            stopping = false
            baseMs = atMs
            baseNanos = System.nanoTime()
            positionMs = atMs
            pausedAtMs = atMs
            // 时钟状态随本次起播重置：lastClockMs 归位到 atMs（否则从大往小 seek 会被旧的钳制值顶住），
            // 停住检测的「上次看到的值」也清掉重新计。
            lastClockMs = atMs
            lastPaintedMediaMs = atMs
            lastClockSeen = -1L
            lastClockMoveNanos = System.nanoTime()
            // 先不起「在播」：等视频首帧到了再放行，否则声音先走、时钟先跑，
            // 迟到的视频帧会被 pumpLoop 整段丢掉（画面定住、声音正常）。
            playing = false
            queue.clear()
            firstPainted = false

            val i = info ?: return@synchronized false
            if (!::bitmap.isInitialized) {
                bitmap = Bitmap().apply {
                    allocPixels(ImageInfo(outWidth, outHeight, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
                }
            }
            if (!startVideo(atMs, i, seq)) return@synchronized false
            val proc = videoProc ?: return@synchronized false
            pumpJob?.cancel()
            pumpJob = scope.launch { pumpLoop(seq) }
            scope.launch { readFrames(i, seq, proc, activeVideoGpu && activeVideoSeq == seq) }
            true
        }
        if (!started) return

        // 等首帧（最多 20 秒）：冷启动首个视频解码可能 ~10s；20s 有界，超时仍退化为「只有声音」，防空视频卡死。
        val t0 = System.currentTimeMillis()
        val deadline = t0 + 20_000
        while (!stopping && queue.isEmpty() &&
            videoProc?.isAlive == true && System.currentTimeMillis() < deadline &&
            seq == playSeq.get()
        ) {
            kotlinx.coroutines.delay(20)
        }
        if (queue.isEmpty() && !stopping && seq == playSeq.get() &&
            activeVideoSeq == seq && activeVideoGpu
        ) {
            val reason = if (System.currentTimeMillis() >= deadline) "GPU 首帧等待超时" else "GPU 首帧前异常结束"
            fallbackFromGpu(seq, videoProc, reason, invalidateGpu = false)
            return
        }

        synchronized(lifecycleLock) {
            // 关键闸门：等首帧这段时间里若又来了新的 seek/起播（代号变了），这次 playFrom 必须作废——
            // 不设这道闸，两路 playFrom 都会走到 startAudio → 两条声卡线同时响（一个画面两个声音）。
            if (released || stopping || seq != playSeq.get()) return
            println("[player] 首帧等待 ${System.currentTimeMillis() - t0}ms（队列 ${queue.size}）")
            // 视频和声音从同一时刻起步：baseNanos 重置，声轨时钟也从 0 开始
            baseNanos = System.nanoTime()
            playing = true
            startAudio(atMs)
        }
    }

    fun pause() {
        synchronized(lifecycleLock) {
            userIntendsPlay = false
            if (!playing) return
            pausedAtMs = positionMs
            playing = false
            stopping = true
            stopProcesses()
        }
    }

    fun resume() {
        if (playing) return
        start(pausedAtMs)
    }

    fun seekTo(ms: Long) {
        synchronized(lifecycleLock) {
            val target = ms.coerceIn(0L, maxOf(0L, (info?.durationMs ?: 0L) - 500))
            // 用“意图”而非瞬时 playing 判断，避免首帧门控窗口内快进被误判成暂停。
            val wasPlaying = userIntendsPlay
            val playingBefore = playing
            stopping = true
            stopProcesses()
            pausedAtMs = target
            positionMs = target
            playing = false
            tracePlay("SEEK target=$target intendsPlay=$wasPlaying playingBefore=$playingBefore resume=$wasPlaying")
            if (wasPlaying) start(target) else frame = frame
        }
    }

    fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        audioBus?.setVolume(volume)
        runCatching { audioLine?.let { applyGain(it) } }
    }

    fun setSpeed(s: Float) {
        synchronized(lifecycleLock) {
            speed = s.coerceIn(0.5f, 2f)
            info?.let { applyOutputSize(it.width, it.height, it.fps) }
            if (playing) {
                val at = positionMs
                stopping = true
                stopProcesses()
                start(at)
            }
        }
    }

    /**
     * 窗口/全屏尺寸变化时更新增强输出目标。防抖由 Player 负责；这里只在增强开启
     * 且输出像素尺寸真的变化时，从当前位置重启本机管线。
     */
    fun setDisplaySize(width: Int, height: Int) {
        synchronized(lifecycleLock) {
            val w = width.coerceAtLeast(0)
            val h = height.coerceAtLeast(0)
            if (displayWidth == w && displayHeight == h) return
            displayWidth = w
            displayHeight = h
            if (!imageEnhancementEnabled) return
            val i = info ?: return
            val oldW = outWidth
            val oldH = outHeight
            applyOutputSize(i.width, i.height, i.fps)
            if (outWidth == oldW && outHeight == oldH) return
            restartAtCurrentPosition()
        }
    }

    /**
     * 播放中切换画面增强：不重新取流，只按当前位置重启本机解码管线。
     * 暂停时只记下状态，恢复播放时自然生效；首帧等待期间切换也按最新设置重来。
     */
    fun setImageEnhancement(enabled: Boolean) {
        synchronized(lifecycleLock) {
            if (imageEnhancementEnabled == enabled) return
            val command = enhancementCmd.incrementAndGet()
            val at = positionMs.coerceAtLeast(0L)
            imageEnhancementEnabled = enabled
            if (enabled) forceCpuEnhancement = false
            info?.let { applyOutputSize(it.width, it.height, it.fps) }
            if (enabled) warmUpEnhancer(command)
            restartAtCurrentPosition(at)
        }
    }

    private fun warmUpEnhancer(command: Long) {
        VideoEnhancer.warmUp(Ffmpeg.binary()) {
            scope.launch {
                synchronized(lifecycleLock) {
                    if (released || !imageEnhancementEnabled || command != enhancementCmd.get()) return@launch
                    val i = info ?: return@launch
                    val seq = playSeq.get()
                    if (activeVideoSeq != seq || activeVideoGpu || videoProc?.isAlive != true) return@launch
                    val plan = VideoEnhancer.plan(
                        i.width,
                        i.height,
                        displayWidth,
                        displayHeight,
                        true,
                        i.fps,
                        speed,
                        allowGpu = !forceCpuEnhancement,
                    )
                    if (plan.gpu) restartAtCurrentPosition()
                }
            }
        }
    }

    private fun restartAtCurrentPosition(
        atMs: Long = positionMs.coerceAtLeast(0L),
        force: Boolean = false,
    ) {
        synchronized(lifecycleLock) {
            if (released) return
            // 只有正在出帧或首帧等待中的视频进程才需要重启；播完/已暂停时只记状态。
            if (!force && (videoProc?.isAlive != true || (!playing && firstPainted))) return
            val at = atMs.coerceAtLeast(0L)
            stopping = true
            stopProcesses()
            pausedAtMs = at
            positionMs = at
            playing = false
            start(at)
        }
    }

    fun release() {
        synchronized(lifecycleLock) {
            released = true
            userIntendsPlay = false
            stopping = true
            stopProcesses()
            scope.cancel()
        }
    }

    // ---------------- 时钟 / 帧 ----------------

    private fun clockMs(): Long {
        val sharedId = sharedAudioLeaseId
        val sharedRaw = audioBus?.streamElapsedMs(sharedId)
        val line = audioLine
        val raw = when {
            sharedRaw != null -> sharedRaw
            line != null -> (line.longFramePosition * 1000.0 / 48_000.0).toLong()
            else -> (System.nanoTime() - baseNanos) / 1_000_000L
        }
        var ms = baseMs + (raw * speed).toLong()
        // 音频时钟 = 唯一主时钟。卡住就如实停住（画面/进度一起停），数据回来从原地接着走。
        // 绝不再「切挂钟」：挂钟不会停 → 会把卡顿伪装成照常播放，恢复后挂钟已跑远 → 永久音画不同步
        // （2026-12-15 事故：第2集音频时钟卡 31 秒 → 切挂钟 → 挂钟 59s 音频 18.9s → 差 40.3 秒）。
        detectAudioStall(sharedRaw != null || line != null, ms)
        if (ms < lastClockMs) ms = lastClockMs
        lastClockMs = ms
        return ms
    }

    // 音频时钟停住检测：超过 2 秒不动 → 音频管线卡死（典型：CDN 一次读挂到 readTimeout），
    // 不再干等 30 秒：主动重新起播到当前位置来解卡。每 10 秒最多触发一次。
    private var lastClockSeen = -1L
    private var lastClockMoveNanos = 0L
    private var stallRecoverNanos = 0L

    private fun detectAudioStall(hasLine: Boolean, ms: Long) {
        val n = System.nanoTime()
        if (ms != lastClockSeen) { lastClockSeen = ms; lastClockMoveNanos = n; return }
        if (!hasLine || ms <= 0L) return
        if (n - lastClockMoveNanos < 2_000_000_000L) return
        if (n - stallRecoverNanos < 10_000_000_000L) return
        stallRecoverNanos = n
        traceAudio("clock 音频时钟停住>2s(ms=$ms) → 主动重新起播")
        scope.launch { seekTo(ms) }
    }

    /**
     * 真实已播内容的绝对毫秒（按挂钟从本集起播算起）。
     * 只用于「是否播到片尾」的判定：音频时钟有起播延迟会略慢，用这个挂钟兜住，
     * 避免画面已经放到片尾、却因时钟偏慢被误判成断流。不参与画面/声音同步。
     */
    fun playbackElapsedMs(): Long = baseMs + (System.nanoTime() - baseNanos) / 1_000_000L

    private suspend fun pumpLoop(seq: Long) {
        while (!stopping && seq == playSeq.get()) {
            if (playing) {
                if (!firstPainted) {
                    // 首帧门控兜底：还没画出第一帧时，不按“落后”丢帧——只要有帧就取最新一帧画出来，
                    // 避免冷启动解码跟不上音轨时「画面冻住、声音在走」。
                    var newest: TimedFrame? = null
                    while (true) {
                        val h = queue.poll() ?: break
                        newest = h
                    }
                    val f = newest
                    if (f != null) {
                        positionMs = f.atMs
                        paint(f.bytes, seq)
                        lastPaintedMediaMs = f.atMs
                        firstPainted = true
                    }
                    // 兜底：某集始终产不出任何帧（坏视频轨/解码失败）且解码进程已结束，
                    // 也要触发播完/自动连播，别因为 firstPainted 永远 false 而卡住不动。
                    if (!stopping && queue.isEmpty() && videoProc?.isAlive == false) {
                        if (finishOrFallback(seq)) {
                            try {
                                onEnded?.invoke()
                            } finally {
                                playing = false
                            }
                            return
                        }
                    }
                } else {
                    val now = clockMs()
                    positionMs = now
                    // 把"已到点"的帧全部取出，但只保留最新的一帧来画；落后的旧帧直接丢弃。
                    // 否则解码/取流被拖慢后，恢复时会把欠下的一堆帧连续快速画出 → 就是"强行加速"。
                    var lastDue: TimedFrame? = null
                    while (true) {
                        val head = queue.peek() ?: break
                        if (head.atMs > now) break
                        queue.poll()
                        lastDue = head
                    }
                    if (lastDue != null) {
                        paint(lastDue.bytes, seq)
                        lastPaintedMediaMs = lastDue.atMs
                    } else if (activeVideoSeq == seq && activeVideoGpu &&
                        queue.isEmpty() && videoProc?.isAlive == true &&
                        now - lastPaintedMediaMs > 2_000L
                    ) {
                        fallbackFromGpu(seq, videoProc, "GPU 超过 2 秒未出新帧", invalidateGpu = false)
                        return
                    } else if (queue.isEmpty() && videoProc?.isAlive == false) {
                        // 解码进程结束且队列空 → 播完
                        if (!stopping) {
                            if (finishOrFallback(seq)) {
                                try {
                                    onEnded?.invoke()
                                } finally {
                                    playing = false
                                }
                                return
                            }
                        }
                    }
                }
            }
            // 2026-12-18：管道传 rawvideo（1080=8.3MB/帧）只能到 ~11 帧/秒 → 卡；
            // 改传 MJPEG 压缩帧（1080 一帧 141KB）：管道+Skia 解码 78 帧/秒，1080 也够（原片 30 帧/秒）。
            // 顺带把轮询间隔从 16ms 缩到 4ms（播放时），给 1.25 倍速（要 37.5 帧/秒）留余量。
            delay(if (playing) 4 else 16)
        }
    }

    private var painted = 0L

    /**
     * 画一帧（bytes 现在是一张 MJPEG 压缩图，Skia 直接解码）。
     * 2026-12-18：管道传 rawvideo 太慢 → 改传 MJPEG 压缩帧，这里 makeFromEncoded 解码。
     */
    private fun paint(jpeg: ByteArray, seq: Long) {
        runCatching {
            val decoded = Image.makeFromEncoded(jpeg).toComposeImageBitmap()
            synchronized(lifecycleLock) {
                if (!stopping && seq == playSeq.get()) {
                    frame = decoded
                    painted++
                }
            }
        }.onFailure { println("[player] 画帧失败: $it") }
    }

    // ---------------- 视频进程 ----------------

    private fun startVideo(atMs: Long, i: Info, seq: Long): Boolean {
        val exe = Ffmpeg.binary() ?: return false
        val plan = VideoEnhancer.plan(
            i.width,
            i.height,
            displayWidth,
            displayHeight,
            imageEnhancementEnabled,
            i.fps,
            speed,
            allowGpu = !forceCpuEnhancement,
        )
        val cmd = listOf(
            exe.absolutePath, "-hide_banner", "-loglevel", "error",
            "-hwaccel", "d3d11va",
            "-ss", "%.3f".format(atMs / 1000.0),
            "-i", sourceUrl,
            "-an",
            "-vf", plan.filter,
            // 2026-12-18：不再 -f rawvideo -pix_fmt bgra（8.3MB/帧 管道只送得动 11 帧/秒），
            // 改让 ffmpeg 出 MJPEG 压缩帧（q:v 1 最高质量，一帧 141KB），Skia 端 makeFromEncoded 解码。
            "-c:v", "mjpeg", "-q:v", "1",
            "-f", "image2pipe",
            "pipe:1",
        )
        if (released || stopping || seq != playSeq.get()) return false
        val proc = runCatching {
            ProcessBuilder(cmd)
                .apply { plan.workDir?.let { directory(it) } }
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }.getOrNull() ?: return false
        videoProc = proc
        activeVideoSeq = seq
        activeVideoGpu = plan.gpu
        if (released || stopping || seq != playSeq.get()) {
            if (videoProc === proc) {
                videoProc = null
                activeVideoSeq = -1L
                activeVideoGpu = false
            }
            runCatching { proc.destroyForcibly() }
            return false
        }
        tracePlay(
            "VIDEO seq=$seq src=${i.width}x${i.height} out=${plan.width}x${plan.height} " +
                "fps=${i.fps} dur=${i.durationMs} audio=${i.hasAudio} " +
                "enhance=$imageEnhancementEnabled mode=${plan.mode}",
        )
        return true
    }

    private suspend fun readFrames(i: Info, seq: Long, proc: Process, usesGpu: Boolean) {
        val input = java.io.BufferedInputStream(proc.inputStream, 1 shl 16)
        var index = 0L
        try {
            while (!stopping && seq == playSeq.get()) {
                val jpeg = readJpegFrame(input) ?: run {
                    println("[player] 视频流结束，已读 $index 帧")
                    return
                }
                val at = baseMs + (index * 1000.0 / i.fps).toLong()
                index++
                val timed = TimedFrame(at, jpeg)
                // 背压与代号检查必须在同一把锁里：旧线程不能在 seek/缩放重启后
                // 把上一轮解码出的帧塞进新一轮队列。
                while (true) {
                    val state = synchronized(lifecycleLock) {
                        when {
                            stopping || seq != playSeq.get() -> 0
                            queue.offer(timed) -> 1
                            else -> 2
                        }
                    }
                    if (state == 1) break
                    if (state == 0) return
                    delay(100)
                }
            }
        } catch (e: Throwable) {
            println("[player] 读帧异常: $e")
            if (usesGpu && !stopping && seq == playSeq.get()) {
                fallbackFromGpu(seq, proc, "读帧异常 $e", invalidateGpu = index == 0L)
            }
        }
    }

    private fun finishOrFallback(seq: Long): Boolean {
        if (stopping || seq != playSeq.get()) return false
        val exit = runCatching { videoProc?.exitValue() }.getOrNull() ?: -999
        if (activeVideoSeq == seq && activeVideoGpu && exit != 0) {
            fallbackFromGpu(
                seq,
                videoProc,
                "视频进程异常退出 exit=$exit",
                invalidateGpu = !firstPainted,
            )
            return false
        }
        lastEndExitCode = exit
        return true
    }

    private fun fallbackFromGpu(
        seq: Long,
        proc: Process?,
        reason: String,
        invalidateGpu: Boolean,
    ) {
        synchronized(lifecycleLock) {
            if (released || stopping || seq != playSeq.get()) return
            if (gpuFallbackSeq.getAndSet(seq) == seq) return
            if (invalidateGpu) {
                VideoEnhancer.markGpuFailure(reason)
            } else {
                forceCpuEnhancement = true
            }
            val at = positionMs.coerceAtLeast(0L)
            tracePlay("GPU_FALLBACK seq=$seq at=$at invalidate=$invalidateGpu reason=$reason")
            if (proc != null && videoProc === proc && proc.isAlive) runCatching { proc.destroyForcibly() }
            restartAtCurrentPosition(at, force = true)
        }
    }

    /** 从 image2pipe 的 MJPEG 流里读一张完整 JPEG（FF D8 … FF D9）。EOF 返回 null。 */
    private fun readJpegFrame(input: java.io.InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream(1 shl 18)
        var prev = -1
        var inFrame = false
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (!inFrame) {
                if (prev == 0xFF && b == 0xD8) {
                    out.reset(); out.write(0xFF); out.write(0xD8); inFrame = true; prev = -1; continue
                }
            } else {
                out.write(b)
                if (prev == 0xFF && b == 0xD9) return out.toByteArray()
            }
            prev = b
        }
    }

    // ---------------- 声音 ----------------

    private fun startAudio(atMs: Long, deferUntilActivated: Boolean = false) {
        val i = info ?: return
        // 治本：不再因 hasAudio=false 直接跳过音频。probe 的 hasAudio 可能因探测输出不完整而误判，
        // 一旦误判就整集无声。这里改为「总是尝试」：用 -map 0:a:0? 可选音轨映射，
        // 真没音轨时 ffmpeg 会正常结束、不报错、也无输出，天然安全。
        if (!i.hasAudio) traceAudio("startAudio: info.hasAudio=false, 仍尝试启动(防probe误判)")
        val exe = Ffmpeg.binary() ?: return
        val filters = buildList {
            // 共享声卡模式的音量由持久 line 的 MASTER_GAIN 统一控制，避免每集
            // 把建流时的旧音量烘进 FFmpeg 滤波后再叠加一遍。
            if (audioBus == null) add("volume=" + "%.2f".format(volume))
            if (speed != 1f) add("atempo=" + "%.3f".format(speed))
        }.joinToString(",")
        val cmd = mutableListOf(
            exe.absolutePath, "-hide_banner", "-loglevel", "error",
            "-ss", "%.3f".format(atMs / 1000.0),
            "-i", sourceUrl,
            "-map", "0:a:0?",
            "-vn",
        )
        if (filters.isNotEmpty()) {
            cmd += "-af"
            cmd += filters
        }
        cmd += listOf(
            "-ac", "2", "-ar", "48000",
            "-f", "s16le",
            "pipe:1",
        )
        val proc = runCatching {
            ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }.getOrNull() ?: run { traceAudio("startAudio 音频进程启动失败(exe/命令)"); return }
        audioProc = proc
        val gen = audioSeq.incrementAndGet()
        traceAudio("startAudio 启动 at=${atMs}ms pid=${runCatching { proc.pid() }.getOrNull()}")

        if (audioBus != null) {
            startSharedAudioThread(audioBus, proc, gen, deferUntilActivated)
            return
        }

        startLegacyAudioThread(proc, gen)
    }

    private fun startLegacyAudioThread(proc: Process, gen: Long) {
        audioThread = Thread {
            if (gen != audioSeq.get()) return@Thread   // 已被更新的 startAudio 取代
            val fmt = AudioFormat(48_000f, 16, 2, true, false)
            val line = runCatching {
                AudioSystem.getLine(DataLine.Info(SourceDataLine::class.java, fmt)) as SourceDataLine
            }.getOrNull() ?: run { traceAudio("startAudio 声卡获取失败(getLine返回null)"); return@Thread }
            runCatching {
                line.open(fmt, 48_000 / 2)
                applyGain(line)
                line.start()
            }.onFailure { traceAudio("startAudio 声卡open/start失败: ${it.message}"); return@Thread }
            audioLine = line

            val buf = ByteArray(16 * 1024)
            var total = 0L
            var anyData = false
            var failStreak = 0
            try {
                while (!stopping && gen == audioSeq.get()) {
                    val n = try { proc.inputStream.read(buf) }
                            catch (e: Throwable) { traceAudio("音频读取异常: ${e.message}"); break }
                    if (n < 0) { traceAudio("音频流EOF(读到${total}字节,有数据=${anyData})"); break }
                    if (n > 0) {
                        anyData = true; total += n
                        // 写入声卡；Windows 声卡偶发"写一点就不收"会让进程阻塞直到EOF→整集无声且毫无记录。
                        // 用带超时的可中断写法：不能无脑阻塞。失败/超时就重建声卡再续写。
                        while (true) {
                            val w = try { line.write(buf, 0, n) }
                                    catch (e: Throwable) { traceAudio("line.write异常: ${e.message}"); -1 }
                            if (w == n) { failStreak = 0; break }
                            if (w <= 0) {
                                failStreak++
                                traceAudio("line.write失败 n=$n w=$w streak=$failStreak 重建声卡")
                                runCatching { line.flush() }
                                if (audioLine === line) audioLine = null
                                break   // 退出写循环，下面进入下一块读取（时钟会走挂钟兜底）
                            }
                            if (w < n) { System.arraycopy(buf, w, buf, 0, n - w); /* 剩余未写, 继续尝试 */ }
                        }
                    }
                }
            } finally {
                runCatching { line.drain(); line.stop(); line.close() }
                if (audioLine === line) audioLine = null
                traceAudio("音频线程退出 total=$total anyData=$anyData")
            }
        }.apply { isDaemon = true; name = "kxg-audio"; start() }
    }

    private fun startSharedAudioThread(
        bus: SeamlessAudioBus,
        proc: Process,
        gen: Long,
        deferUntilActivated: Boolean,
    ) {
        val streamId = AUDIO_STREAM_SEQ.incrementAndGet()
        sharedAudioLeaseId = streamId
        sharedAudioStartOk = false
        audioActivated = !deferUntilActivated
        val prebufReady = CountDownLatch(1)
        val busReady = CountDownLatch(1)
        val go = CountDownLatch(1)
        audioPrebufferReady = prebufReady
        audioBusReady = busReady
        audioStartWriting = go

        audioThread = Thread {
            val prebuffer = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var eof = false
            var total = 0L
            var anyData = false
            try {
                if (gen != audioSeq.get()) return@Thread
                if (deferUntilActivated) {
                    while (!stopping && gen == audioSeq.get() &&
                        !released && prebuffer.size() < AUDIO_PREBUFFER_BYTES
                    ) {
                        val n = try {
                            proc.inputStream.read(buf)
                        } catch (e: Throwable) {
                            traceAudio("音频预读异常: ${e.message}")
                            break
                        }
                        if (n < 0) {
                            eof = true
                            break
                        }
                        if (n > 0) prebuffer.write(buf, 0, n)
                    }
                    prebufReady.countDown()
                    while (!audioActivated && !stopping && gen == audioSeq.get() && !released) {
                        Thread.sleep(10)
                    }
                    if (stopping || gen != audioSeq.get() || released) return@Thread
                    if (!bus.beginStream(streamId, seamlessFromPrevious = true)) {
                        traceAudio("共享声卡接管失败(seamless)")
                        return@Thread
                    }
                    sharedAudioStartOk = true
                    busReady.countDown()
                    if (!go.await(5, TimeUnit.SECONDS)) return@Thread
                } else {
                    prebufReady.countDown()
                    if (!bus.beginStream(streamId, seamlessFromPrevious = false)) {
                        traceAudio("共享声卡启动失败，回退独立声卡")
                        startLegacyAudioThread(proc, gen)
                        return@Thread
                    }
                    sharedAudioStartOk = true
                    busReady.countDown()
                    go.countDown()
                }

                fun writeAll(data: ByteArray, offset: Int, length: Int): Boolean {
                    var at = offset
                    val end = offset + length
                    while (at < end) {
                        if (stopping || gen != audioSeq.get() || released) return false
                        val written = bus.write(streamId, data, at, end - at)
                        if (written <= 0) {
                            traceAudio("共享声卡写入失败 w=$written")
                            return false
                        }
                        at += written
                        total += written
                        anyData = true
                    }
                    return true
                }

                val buffered = prebuffer.toByteArray()
                if (buffered.isNotEmpty() && !writeAll(buffered, 0, buffered.size)) return@Thread
                while (!eof && !stopping && gen == audioSeq.get() && !released) {
                    val n = try {
                        proc.inputStream.read(buf)
                    } catch (e: Throwable) {
                        traceAudio("音频读取异常: ${e.message}")
                        break
                    }
                    if (n < 0) {
                        eof = true
                        break
                    }
                    if (n > 0 && !writeAll(buf, 0, n)) return@Thread
                }
                if (eof) traceAudio("音频流EOF(读到${total}字节,有数据=${anyData})")
            } finally {
                prebufReady.countDown()
                busReady.countDown()
                go.countDown()
                val natural = eof && !stopping && gen == audioSeq.get() && !released
                bus.finishStream(streamId, flush = !natural)
                traceAudio("音频线程退出 total=$total anyData=$anyData")
            }
        }.apply { isDaemon = true; name = "kxg-audio-shared"; start() }
    }

    private fun applyGain(line: SourceDataLine) {
        runCatching {
            if (line.isControlSupported(javax.sound.sampled.FloatControl.Type.MASTER_GAIN)) {
                val c = line.getControl(javax.sound.sampled.FloatControl.Type.MASTER_GAIN)
                    as javax.sound.sampled.FloatControl
                val db = if (volume <= 0.001f) -80f else (20 * Math.log10(volume.toDouble())).toFloat()
                c.value = db.coerceIn(c.minimum, c.maximum)
            }
        }
    }

    private fun stopProcesses() {
        stopping = true
        queue.clear()
        if (audioBus != null) {
            val lease = sharedAudioLeaseId
            if (lease != 0L) audioBus.finishStream(lease, flush = true)
            sharedAudioLeaseId = 0L
            sharedAudioStartOk = false
            audioActivated = false
        }
        // 非共享模式或共享声卡失败后的独立声卡回退，都由单集在这里关闭。
        runCatching {
            audioLine?.let { l ->
                runCatching { l.stop() }; runCatching { l.flush() }; runCatching { l.close() }
            }
        }
        audioLine = null
        audioPrebufferReady?.countDown()
        audioBusReady?.countDown()
        audioStartWriting?.countDown()
        prewarmSeq = -1L
        runCatching { videoProc?.destroyForcibly() }
        runCatching { audioProc?.destroyForcibly() }
        videoProc = null
        audioProc = null
        audioThread = null
        activeVideoSeq = -1L
        activeVideoGpu = false
    }
}
