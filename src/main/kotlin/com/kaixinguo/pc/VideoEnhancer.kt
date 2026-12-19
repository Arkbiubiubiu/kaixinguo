package com.kaixinguo.pc

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PC 本机画面增强计划。
 *
 * 旧版只在 1080p/2 倍以内做 Lanczos + CAS 0.55；1080p 源实际上没有放大，
 * 输出给窗口后还会被 Skia 二次拉伸。这里改为直接输出到视口尺寸（最高约
 * 1440p），并优先在 GPU 上跑 Anime4K Restore/Upscale CNN、EWA Lanczos、
 * 去色带、亮度 CAS 与轻量 USM；GPU 不可用或高倍速场景自动回退到 CPU 直出。
 */
internal object VideoEnhancer {
    private const val MAX_LONG_EDGE = 2560
    private const val SHADER_ASSET = "/anime4k/anime4k_chain_m.glsl"
    private const val SHADER_FILE = "anime4k_chain_m.glsl"
    private const val GPU_PREFILTER = "libplacebo=w=%d:h=%d:upscaler=ewa_lanczossharp:antiringing=0.5:deband=true:custom_shader_path=$SHADER_FILE"
    private const val CPU_FILTER = "scale=%d:%d:flags=lanczos+accurate_rnd+full_chroma_int,cas=strength=0.80:planes=1,unsharp=5:5:0.30:3:3:0.0"
    private const val GPU_TAIL = "cas=strength=0.80:planes=1,unsharp=5:5:0.30:3:3:0.0"
    private const val GPU_MAX_EFFECTIVE_FPS = 30.5
    private const val HIGH_SPEED_FPS = 45.0
    private const val HIGH_SPEED_MAX_LONG_EDGE = 1920
    private const val GPU_PROBE_RETRY_MS = 15_000L

    data class Size(val width: Int, val height: Int)

    data class FilterPlan(
        val width: Int,
        val height: Int,
        val filter: String,
        val workDir: File?,
        val mode: String,
        val gpu: Boolean,
    )

    private data class GpuResult(val ok: Boolean, val dir: File?)

    @Volatile
    private var gpuResult: GpuResult? = null
    @Volatile
    private var probeRunning = false
    @Volatile
    private var lastProbeFinishedAt = 0L

    private val gpuLock = Any()
    private val gpuWaiters = CopyOnWriteArrayList<() -> Unit>()

    /**
     * 关闭增强时保持旧版输出口径；开启后按当前舞台（最终显示区）尺寸输出，
     * 竖屏也按同一套边界计算，避免过去固定按“高 1080”把 720×1280 压成 606×1080。
     */
    fun outputSize(
        srcW: Int,
        srcH: Int,
        viewportW: Int,
        viewportH: Int,
        enabled: Boolean,
        effectiveFps: Double = 30.0,
    ): Size {
        val sw = srcW.coerceAtLeast(2)
        val sh = srcH.coerceAtLeast(2)
        if (!enabled) {
            val h = min(1080, sh)
            val w = ((sw.toDouble() * h / sh).toInt()).let { it - (it % 2) }.coerceAtLeast(2)
            return Size(w, h)
        }

        val portrait = sh > sw
        val budgetW = viewportW.takeIf { it > 0 } ?: if (portrait) 1440 else MAX_LONG_EDGE
        val budgetH = viewportH.takeIf { it > 0 } ?: if (portrait) MAX_LONG_EDGE else 1440
        val maxLongEdge = if (effectiveFps > HIGH_SPEED_FPS) HIGH_SPEED_MAX_LONG_EDGE else MAX_LONG_EDGE
        val scale = min(
            min(budgetW.toDouble() / sw, budgetH.toDouble() / sh),
            maxLongEdge.toDouble() / max(sw, sh),
        )
        val w = evenWithin(sw * scale, budgetW)
        val h = evenWithin(sh * scale, budgetH)
        return Size(w, h)
    }

    fun plan(
        srcW: Int,
        srcH: Int,
        viewportW: Int,
        viewportH: Int,
        enabled: Boolean,
        fps: Double,
        speed: Float,
        allowGpu: Boolean = true,
    ): FilterPlan {
        val effectiveFps = fps.coerceAtLeast(1.0) * speed.coerceAtLeast(0.5f)
        val size = outputSize(srcW, srcH, viewportW, viewportH, enabled, effectiveFps)
        if (!enabled) {
            return FilterPlan(
                size.width,
                size.height,
                "scale=${size.width}:${size.height}",
                null,
                "off",
                false,
            )
        }

        val fastPath = effectiveFps > GPU_MAX_EFFECTIVE_FPS
        val gpu = gpuResult
        if (allowGpu && !fastPath && gpu?.ok == true && gpu.dir != null) {
            return FilterPlan(
                size.width,
                size.height,
                "${GPU_PREFILTER.format(size.width, size.height)},$GPU_TAIL",
                gpu.dir,
                "GPU Anime4K M",
                true,
            )
        }
        return FilterPlan(
            size.width,
            size.height,
            CPU_FILTER.format(size.width, size.height),
            null,
            when {
                !allowGpu -> "CPU 直出回退"
                fastPath -> "CPU 高速直出"
                probeRunning -> "CPU 直出（GPU 预热中）"
                gpu?.ok == false -> "CPU 直出回退"
                else -> "CPU 直出（GPU 未就绪）"
            },
            false,
        )
    }

    /**
     * 后台预热 Vulkan/着色器，绝不让播放线程等待探测。已就绪时直接返回；
     * 首次探测失败后留出冷却期，避免每次 seek 都重复付出异常探测的开销。
     */
    fun warmUp(ffmpeg: File?, onReady: (() -> Unit)? = null) {
        if (ffmpeg == null) return
        var startProbe = false
        synchronized(gpuLock) {
            if (gpuResult?.ok == true) return
            if (probeRunning) {
                if (onReady != null) gpuWaiters.add(onReady)
                return
            }
            val now = System.currentTimeMillis()
            if (lastProbeFinishedAt > 0L && now - lastProbeFinishedAt < GPU_PROBE_RETRY_MS) return
            probeRunning = true
            if (onReady != null) gpuWaiters.add(onReady)
            startProbe = true
        }
        if (!startProbe) return
        Thread({ runCatching { resolveGpu(ffmpeg) } }, "kxg-enhance-probe").apply {
            isDaemon = true
            start()
        }
    }

    private fun resolveGpu(ffmpeg: File) {
        val dir = runCatching { ensureShaderDir() }.getOrNull()
        if (dir == null) println("[player] 画面增强资源缺失，回退 CPU 直出")
        val ok = dir != null && runCatching {
                val cmd = listOf(
                    ffmpeg.absolutePath, "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "color=c=black:s=64x64:r=1:d=1",
                    "-vf", "libplacebo=w=128:h=128:custom_shader_path=$SHADER_FILE",
                    "-frames:v", "1", "-f", "null", "-",
                )
                val proc = ProcessBuilder(cmd)
                    .directory(dir)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                val done = proc.waitFor(8, TimeUnit.SECONDS)
                if (!done) proc.destroyForcibly()
                done && proc.exitValue() == 0
            }.getOrDefault(false)
        val waiters = synchronized(gpuLock) {
            gpuResult = GpuResult(ok, dir.takeIf { ok })
            probeRunning = false
            lastProbeFinishedAt = System.currentTimeMillis()
            gpuWaiters.toList().also { gpuWaiters.clear() }
        }
        if (!ok) {
            println("[player] GPU Anime4K 探测失败，回退 CPU 直出")
            return
        }
        waiters.forEach { callback -> runCatching { callback() } }
    }

    /** 真实播放发现 GPU 管线崩溃/着色器失败后，作废缓存并让后续重试改走 CPU。 */
    fun markGpuFailure(reason: String) {
        val changed = synchronized(gpuLock) {
            val wasReady = gpuResult?.ok == true
            gpuResult = GpuResult(false, null)
            probeRunning = false
            lastProbeFinishedAt = System.currentTimeMillis()
            gpuWaiters.clear()
            wasReady
        }
        if (changed) println("[player] GPU Anime4K 运行失败（$reason），本次回退 CPU 直出")
    }

    private fun ensureShaderDir(): File {
        val bytes = VideoEnhancer::class.java.getResourceAsStream(SHADER_ASSET)
            ?.use { it.readBytes() }
            ?: error("缺少 $SHADER_ASSET")
        val dir = File(PcStore.dir, "enhance").apply { mkdirs() }
        val dst = File(dir, SHADER_FILE)
        if (!dst.exists() || !dst.readBytes().contentEquals(bytes)) dst.writeBytes(bytes)
        return dir
    }

    private fun evenWithin(value: Double, budget: Int): Int {
        val cappedBudget = budget.coerceAtLeast(2).let { it - (it % 2) }.coerceAtLeast(2)
        return (value / 2.0).roundToInt().coerceAtLeast(1).times(2).coerceAtMost(cappedBudget)
    }
}
