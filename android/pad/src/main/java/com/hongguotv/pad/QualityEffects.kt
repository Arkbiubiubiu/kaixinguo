package com.hongguotv.pad

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.Effect
import androidx.media3.common.PlaybackException
import androidx.media3.effect.Contrast
import androidx.media3.effect.ConvolutionFunction1D
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.SeparableConvolution
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener

/**
 * 2026-12-18 安卓端「画质增强」：在现有清晰度上让肉眼觉得更清楚（不改片源、不改分辨率）。
 * 轻锐化 + 对比度 +5% + 饱和度 +5%。都是 GPU 的 shader，1080p 30 帧的代价很小。
 */
private class SharpenConvolution(private val amount: Float) : SeparableConvolution() {
    override fun getConvolution(presentationTimeUs: Long): ConvolutionFunction1D =
        object : ConvolutionFunction1D {
            override fun domainStart(): Float = -1f
            override fun domainEnd(): Float = 1f
            override fun value(samplePosition: Float): Float {
                val x = kotlin.math.abs(samplePosition)
                return when {
                    x < 0.5f -> 1f + 2f * amount
                    x < 1.5f -> -amount
                    else -> 0f
                }
            }
        }
}

fun qualityEffects(): List<Effect> = listOf(
    SharpenConvolution(0.15f),
    Contrast(0.05f),
    HslAdjustment.Builder().adjustSaturation(5f).build(),
)

/**
 * 画质增强的自动保险：开了增强后掉帧明显变多 → 自动关掉并提示；播放出错 → 自动关掉。
 * 最坏结果 = 回到不加滤镜的原样，不会一直卡。
 */
fun attachQualityGuard(player: ExoPlayer, context: Context) {
    var acc = 0
    var windowStart = 0L
    player.addAnalyticsListener(object : AnalyticsListener {
        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long,
        ) {
            if (!Store.qualityBoost) return
            val now = SystemClock.elapsedRealtime()
            if (windowStart == 0L || now - windowStart > 15_000L) {
                windowStart = now
                acc = 0
            }
            acc += droppedFrames
            if (acc >= 30) {
                Store.qualityBoost = false
                runCatching { player.setVideoEffects(emptyList()) }
                runCatching { Toast.makeText(context, "画质增强已自动关闭（这台设备处理不过来）", Toast.LENGTH_LONG).show() }
            }
        }

        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
            if (Store.qualityBoost) {
                Store.qualityBoost = false
                runCatching { player.setVideoEffects(emptyList()) }
            }
        }
    })
}
