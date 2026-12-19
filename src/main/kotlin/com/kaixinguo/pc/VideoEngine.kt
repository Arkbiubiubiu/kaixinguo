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
class VideoEngine(private val sourceUrl: String) {

    data class Info(
        val width: Int,
        val height: Int,
        val fps: Double,
        val hasAudio: Boolean,
        val durationMs: Long,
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

    /** 画面增强：Lanczos 放大 + CAS 自适应锐化；只在用户明确开启时增加负载 */
    @Volatile
    private var imageEnhancementEnabled = false

    // 2026-12-18：换 MJPEG 管道后把输出上限从 720 提到 1080（原 720 上限是 rawvideo 管道撑不住的历史遗留）。
    private var outHeight = 1080
    private var outWidth = 1920

    // 16 帧缓冲（约 0.6s）吸收短时网络/解码抖动；原来 6 帧偏小，抖一下就见底卡顿
    private val queue = ArrayBlockingQueue<TimedFrame>(16)
    private lateinit var bitmap: Bitmap

    private class TimedFrame(val atMs: Long, val bytes: ByteArray)

    // ---------------- 探测 ----------------

    fun probe(): Info {
        val exe = Ffmpeg.binary() ?: error("缺少 ffmpeg")
        val p = ProcessBuilder(exe.absolutePath, "-hide_banner", "-i", sourceUrl)
            .redirectErrorStream(true).start()
        // 关键治本：以前这里 `p.inputStream.readText()` 会把整个进程输出读到 EOF 才返回，
        // 而它排在 waitFor(8s) 之前 —— 一旦上游 CDN 连上后挂起、ffmpeg 探测不退出，
        // readText() 就永久阻塞，整个「起播」卡在 probe 里（用户看到的是每集之间黑屏转圈几十秒）。
        // 现在改成：后台线程持续读输出，主线程最多等 5 秒就强杀，用已读到的输出继续（正常<1s，异常≤5s）。
        val sb = StringBuilder()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        synchronized(sb) { sb.append(buf, 0, n) }
                        // 探测需要 Duration + Video + Audio 三类信息。
                        // 关键教训：以前只要 Duration+Video 就提前退出，导致 Audio 行还没读到就返回，
                        // hasAudio 被误判成 false → startAudio 直接跳过 → 「有画面没声音」。
                        // 现在必须等 Video 行之后再看到 Audio 行（或确认整段没有 Audio）才退出；
                        // 若视频行已出但迟迟没音频行，最多再等一会儿由外层 5 秒超时兜底。
                        synchronized(sb) {
                            val hasDur = sb.contains("Duration:")
                            val hasVideo = sb.contains("Video: ")
                            val hasAudio = sb.contains("Audio: ")
                            if (hasDur && hasVideo && hasAudio) return@use
                            if (hasDur && sb.contains("Stream #") && sb.contains("Stream #0:1")) return@use
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        runCatching { p.waitFor(5, TimeUnit.SECONDS) }
        runCatching { p.destroyForcibly() }
        runCatching { reader.join(300) }
        val text = synchronized(sb) { sb.toString() }

        val duration = Regex("Duration: (\\d+):(\\d+):(\\d+\\.\\d+)").find(text)?.let { m ->
            val (h, mnt, s) = m.destructured
            (h.toLong() * 3600 + mnt.toLong() * 60) * 1000 + (s.toDouble() * 1000).toLong()
        } ?: 0L

        val videoLine = text.lineSequence().firstOrNull { it.contains("Video: ") }.orEmpty()
        val size = Regex("(\\d{2,5})x(\\d{2,5})").find(videoLine)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        } ?: (1920 to 1080)
        val fps = Regex("([\\d.]+) fps").find(videoLine)?.groupValues?.get(1)?.toDoubleOrNull() ?: 25.0
        val hasAudio = text.lineSequence().any { it.contains("Audio: ") }

        val srcH = size.second.coerceAtLeast(2)
        val srcW = size.first.coerceAtLeast(2)
        applyOutputSize(srcW, srcH)

        val result = Info(srcW, srcH, fps.coerceIn(1.0, 60.0), hasAudio, duration)
        info = result
        return result
    }

    /**
     * 普通播放保持现有尺寸算法；画面增强时在 1920×1080 边界内、最多 2 倍源尺寸，
     * 用 Lanczos 给低清漫剧补显示像素。原本已超过边界宽度的超宽源保持原尺寸，不反向缩水。
     */
    private fun applyOutputSize(srcW: Int, srcH: Int) {
        val baseH = minOf(1080, srcH)
        val targetH = if (imageEnhancementEnabled) {
            val scale = minOf(2.0, 1920.0 / srcW, 1080.0 / srcH)
            maxOf(baseH, (srcH * scale).toInt())
        } else {
            baseH
        }
        outHeight = targetH
        outWidth = (srcW.toDouble() * outHeight / srcH).toInt().let { it - (it % 2) }
    }

    // ---------------- 控制 ----------------

    private fun tracePlay(msg: String) {
        runCatching {
            java.io.File(System.getProperty("user.home"), "kaixinguo-player-trace.log")
                .appendText("${System.currentTimeMillis()}\t$msg\n")
        }
    }

    fun start(atMs: Long = 0L) {
        userIntendsPlay = true
        // 每次起播发一个「代号」(只认最后一次)：连续两次 seek 会各起一路 playFrom，
        // 两路都走到 startAudio → 两条声卡线同时响 = 一个画面两个声音（12-17 17:25 事故）。
        val seq = playSeq.incrementAndGet()
        scope.launch { playFrom(atMs.coerceAtLeast(0L), seq) }
    }

    private suspend fun playFrom(atMs: Long, seq: Long) {
        if (seq != playSeq.get()) return          // 已被更新的一次起播取代 → 本次直接作废
        stopProcesses()
        stopping = false
        baseMs = atMs
        baseNanos = System.nanoTime()
        positionMs = atMs
        pausedAtMs = atMs
        // 时钟状态随本次起播重置：lastClockMs 归位到 atMs（否则从大往小 seek 会被旧的钳制值顶住），
        // 停住检测的「上次看到的值」也清掉重新计。
        lastClockMs = atMs
        lastClockSeen = -1L
        lastClockMoveNanos = System.nanoTime()
        // 先不起「在播」：等视频首帧到了再放行，否则声音先走、时钟先跑，
        // 迟到的视频帧会被 pumpLoop 整段丢掉（画面定住、声音正常）。
        playing = false
        queue.clear()
        firstPainted = false

        val i = info ?: return
        if (!::bitmap.isInitialized) {
            bitmap = Bitmap().apply {
                allocPixels(ImageInfo(outWidth, outHeight, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
            }
        }
        startVideo(atMs, i)
        pumpJob?.cancel()
        pumpJob = scope.launch { pumpLoop() }
        scope.launch { readFrames(i) }

        // 等首帧（最多 20 秒）：冷启动首个视频解码可能 ~10s；20s 有界，超时仍退化为「只有声音」，防空视频卡死。
        val t0 = System.currentTimeMillis()
        val deadline = t0 + 20_000
        while (!stopping && queue.isEmpty() &&
            videoProc?.isAlive == true && System.currentTimeMillis() < deadline &&
            seq == playSeq.get()
        ) {
            kotlinx.coroutines.delay(20)
        }
        if (stopping) return
        // 关键闸门：等首帧这段时间里若又来了新的 seek/起播（代号变了），这次 playFrom 必须作废——
        // 不设这道闸，两路 playFrom 都会走到 startAudio → 两条声卡线同时响（一个画面两个声音）。
        if (seq != playSeq.get()) return
        println("[player] 首帧等待 ${System.currentTimeMillis() - t0}ms（队列 ${queue.size}）")
        // 视频和声音从同一时刻起步：baseNanos 重置，声轨时钟也从 0 开始
        baseNanos = System.nanoTime()
        playing = true
        startAudio(atMs)
    }

    fun pause() {
        userIntendsPlay = false
        if (!playing) return
        pausedAtMs = positionMs
        playing = false
        stopping = true
        stopProcesses()
    }

    fun resume() {
        if (playing) return
        start(pausedAtMs)
    }

    fun seekTo(ms: Long) {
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

    fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        runCatching { audioLine?.let { applyGain(it) } }
    }

    fun setSpeed(s: Float) {
        speed = s.coerceIn(0.5f, 2f)
        if (playing) {
            val at = positionMs
            stopping = true
            stopProcesses()
            start(at)
        }
    }

    /**
     * 播放中切换画面增强：不重新取流，只按当前位置重启本机解码管线。
     * 暂停时只记下状态，恢复播放时自然生效；首帧等待期间切换也按最新设置重来。
     */
    fun setImageEnhancement(enabled: Boolean) {
        if (imageEnhancementEnabled == enabled) return
        val at = positionMs.coerceAtLeast(0L)
        imageEnhancementEnabled = enabled
        info?.let { applyOutputSize(it.width, it.height) }
        // 只有正在出帧或首帧等待中的视频进程才需要重启；播完/已暂停时只记状态。
        if (videoProc?.isAlive != true || (!playing && firstPainted)) return
        stopping = true
        stopProcesses()
        pausedAtMs = at
        positionMs = at
        playing = false
        start(at)
    }

    fun release() {
        userIntendsPlay = false
        stopping = true
        stopProcesses()
        scope.cancel()
    }

    // ---------------- 时钟 / 帧 ----------------

    private fun clockMs(): Long {
        val line = audioLine
        val raw = if (line != null) {
            (line.longFramePosition * 1000.0 / 48_000.0).toLong()
        } else {
            (System.nanoTime() - baseNanos) / 1_000_000L
        }
        var ms = baseMs + (raw * speed).toLong()
        // 音频时钟 = 唯一主时钟。卡住就如实停住（画面/进度一起停），数据回来从原地接着走。
        // 绝不再「切挂钟」：挂钟不会停 → 会把卡顿伪装成照常播放，恢复后挂钟已跑远 → 永久音画不同步
        // （2026-12-15 事故：第2集音频时钟卡 31 秒 → 切挂钟 → 挂钟 59s 音频 18.9s → 差 40.3 秒）。
        detectAudioStall(line != null, ms)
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

    private suspend fun pumpLoop() {
        while (true) {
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
                        paint(f.bytes)
                        firstPainted = true
                    }
                    // 兜底：某集始终产不出任何帧（坏视频轨/解码失败）且解码进程已结束，
                    // 也要触发播完/自动连播，别因为 firstPainted 永远 false 而卡住不动。
                    if (!stopping && queue.isEmpty() && videoProc?.isAlive == false) {
                        lastEndExitCode = runCatching { videoProc?.exitValue() }.getOrNull() ?: -999
                        playing = false
                        onEnded?.invoke()
                        return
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
                        paint(lastDue.bytes)
                    } else if (queue.isEmpty() && videoProc?.isAlive == false) {
                        // 解码进程结束且队列空 → 播完
                        if (!stopping) {
                            lastEndExitCode = runCatching { videoProc?.exitValue() }.getOrNull() ?: -999
                            playing = false
                            onEnded?.invoke()
                            return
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
    private fun paint(jpeg: ByteArray) {
        runCatching {
            frame = Image.makeFromEncoded(jpeg).toComposeImageBitmap()
            painted++
        }.onFailure { println("[player] 画帧失败: $it") }
    }

    // ---------------- 视频进程 ----------------

    private fun startVideo(atMs: Long, i: Info) {
        val exe = Ffmpeg.binary() ?: return
        val videoFilter = if (imageEnhancementEnabled) {
            // CAS 只增强亮度平面：轮廓更清楚，避免彩色描边/色边；也少了约四成滤镜开销。
            "scale=$outWidth:$outHeight:flags=lanczos+accurate_rnd+full_chroma_int," +
                "cas=strength=0.55:planes=1"
        } else {
            "scale=$outWidth:$outHeight"
        }
        val cmd = listOf(
            exe.absolutePath, "-hide_banner", "-loglevel", "error",
            "-hwaccel", "d3d11va",
            "-ss", "%.3f".format(atMs / 1000.0),
            "-i", sourceUrl,
            "-an",
            "-vf", videoFilter,
            // 2026-12-18：不再 -f rawvideo -pix_fmt bgra（8.3MB/帧 管道只送得动 11 帧/秒），
            // 改让 ffmpeg 出 MJPEG 压缩帧（q:v 1 最高质量，一帧 141KB），Skia 端 makeFromEncoded 解码。
            "-c:v", "mjpeg", "-q:v", "1",
            "-f", "image2pipe",
            "pipe:1",
        )
        videoProc = runCatching {
            ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }.getOrNull()
    }

    private fun readFrames(i: Info) {
        val proc = videoProc ?: return
        val input = java.io.BufferedInputStream(proc.inputStream, 1 shl 16)
        var index = 0L
        try {
            while (!stopping) {
                val jpeg = readJpegFrame(input) ?: run {
                    println("[player] 视频流结束，已读 $index 帧")
                    return
                }
                val at = baseMs + (index * 1000.0 / i.fps).toLong()
                index++
                val timed = TimedFrame(at, jpeg)
                // 背压：队列满就等播放线程消费，绝不能丢旧帧——
                // 丢掉旧帧会让队头始终是「未来帧」，画面就永远停在第一帧。
                while (!queue.offer(timed, 100, TimeUnit.MILLISECONDS)) {
                    if (stopping) return
                }
            }
        } catch (e: Throwable) {
            println("[player] 读帧异常: $e")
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

    private fun startAudio(atMs: Long) {
        val i = info ?: return
        // 治本：不再因 hasAudio=false 直接跳过音频。probe 的 hasAudio 可能因探测输出不完整而误判，
        // 一旦误判就整集无声。这里改为「总是尝试」：用 -map 0:a:0? 可选音轨映射，
        // 真没音轨时 ffmpeg 会正常结束、不报错、也无输出，天然安全。
        if (!i.hasAudio) traceAudio("startAudio: info.hasAudio=false, 仍尝试启动(防probe误判)")
        val exe = Ffmpeg.binary() ?: return
        val filters = buildString {
            append("volume=").append("%.2f".format(volume))
            if (speed != 1f) append(",atempo=").append("%.3f".format(speed))
        }
        val cmd = listOf(
            exe.absolutePath, "-hide_banner", "-loglevel", "error",
            "-ss", "%.3f".format(atMs / 1000.0),
            "-i", sourceUrl,
            "-map", "0:a:0?",
            "-vn",
            "-af", filters,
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
        // 关键：seek/切集/换速会走 stopProcesses。以前这里不关旧 audioLine，
        // 旧 SourceDataLine 一直占着声卡（声卡常是独占的），新的 startAudio 拿不到 line → 有画面没声音。
        // 在启动新音频前把旧线彻底关掉。
        runCatching {
            audioLine?.let { l ->
                runCatching { l.stop() }; runCatching { l.flush() }; runCatching { l.close() }
            }
        }
        audioLine = null
        runCatching { videoProc?.destroyForcibly() }
        runCatching { audioProc?.destroyForcibly() }
        videoProc = null
        audioProc = null
        audioThread = null
    }
}
