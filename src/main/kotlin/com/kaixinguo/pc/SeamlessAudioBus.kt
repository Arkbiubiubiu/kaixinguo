package com.kaixinguo.pc

import java.io.Closeable
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.FloatControl
import javax.sound.sampled.SourceDataLine

/**
 * 连播时跨集复用的 persistent 声卡输出。
 *
 * 每个 VideoEngine 仍独立用 FFmpeg 解码，但 PCM 不再自己开关一条 SourceDataLine：
 * 下一集激活时先 drain 旧集尾部，再在同一个线对象上继续写，从而消除声卡重建造成的
 * 数百毫秒音频空洞。手动暂停/seek/换速仍会主动 flush，便于立即停声。
 */
class SeamlessAudioBus : Closeable {
    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val LINE_BUFFER_BYTES = SAMPLE_RATE / 2
        private val FORMAT = AudioFormat(SAMPLE_RATE.toFloat(), 16, 2, true, false)
    }

    private val lock = Any()
    @Volatile private var line: SourceDataLine? = null
    @Volatile private var ownerId: Long = 0L
    @Volatile private var ownerStartFrame: Long = 0L
    @Volatile private var volume: Float = 1f
    @Volatile private var closed: Boolean = false

    private fun trace(msg: String) {
        runCatching {
            java.io.File(System.getProperty("user.home"), "kaixinguo-player-trace.log")
                .appendText("${System.currentTimeMillis()}\tAUDIO_BUS $msg\n")
        }
    }

    private fun ensureLine(): SourceDataLine? {
        synchronized(lock) {
            if (closed) return null
            line?.let { return it }
            val opened = runCatching {
                val info = DataLine.Info(SourceDataLine::class.java, FORMAT)
                (AudioSystem.getLine(info) as SourceDataLine).also {
                    it.open(FORMAT, LINE_BUFFER_BYTES)
                    applyGain(it)
                }
            }.getOrNull() ?: return null
            line = opened
            return opened
        }
    }

    /**
     * 让 [streamId] 接管共享输出。
     *
     * [seamlessFromPrevious] 为 true 时不关声卡：先把旧流已经写入的尾部按真实速度排空，
     * 再从同一 line 的下一帧继续写。返回本次流的起始帧位置，失败返回 -1。
     */
    fun beginStream(streamId: Long, seamlessFromPrevious: Boolean): Boolean {
        synchronized(lock) {
            if (closed) return false
            val out = ensureLine() ?: return false
            val beforeFrame = out.longFramePosition
            runCatching {
                if (!out.isRunning) out.start()
                if (seamlessFromPrevious) {
                    out.drain()
                } else {
                    out.stop()
                    out.flush()
                    out.start()
                }
            }.onFailure { return false }
            ownerId = streamId
            ownerStartFrame = out.longFramePosition
            trace(
                "begin id=$streamId seamless=$seamlessFromPrevious " +
                    "drainedFrames=${out.longFramePosition - beforeFrame} totalFrames=${out.longFramePosition}",
            )
            return true
        }
    }

    /** 写入当前流；被别的流接管或已关闭时返回 -1，调用方应立即退出音频线程。 */
    fun write(streamId: Long, data: ByteArray, offset: Int, length: Int): Int {
        if (closed || ownerId != streamId) return -1
        val out = line ?: return -1
        return runCatching { out.write(data, offset, length) }.getOrDefault(-2)
    }

    fun finishStream(streamId: Long, flush: Boolean) {
        synchronized(lock) {
            if (ownerId != streamId) return
            ownerId = 0L
            trace("finish id=$streamId flush=$flush")
            if (flush) {
                runCatching { line?.stop() }
                runCatching { line?.flush() }
            }
        }
    }

    fun streamElapsedMs(streamId: Long): Long? {
        if (ownerId != streamId) return null
        val out = line ?: return null
        val frames = (out.longFramePosition - ownerStartFrame).coerceAtLeast(0L)
        return frames * 1000L / SAMPLE_RATE
    }

    fun hasStream(streamId: Long): Boolean = !closed && ownerId == streamId

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        synchronized(lock) { line?.let(::applyGain) }
    }

    private fun applyGain(out: SourceDataLine) {
        runCatching {
            if (out.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                val control = out.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
                val db = if (volume <= 0.001f) -80f else (20 * Math.log10(volume.toDouble())).toFloat()
                control.value = db.coerceIn(control.minimum, control.maximum)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            ownerId = 0L
            runCatching { line?.stop() }
            runCatching { line?.flush() }
            runCatching { line?.close() }
            line = null
        }
    }
}
