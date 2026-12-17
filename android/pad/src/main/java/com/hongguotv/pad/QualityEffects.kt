package com.hongguotv.pad

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.media3.common.Effect
import androidx.media3.common.PlaybackException
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener

/**
 * 2026-12-18 安卓端「画质增强」轻量版：只留 对比度 +5% + 饱和度 +5%（单遍颜色矩阵，GPU 很便宜）。
 * 第一版还带「轻锐化」（SeparableConvolution 两遍卷积）→ 小米电视 GPU 掉帧（2.2.290 实测）→ 2.2.291 去掉。
 */
fun qualityEffects(): List<Effect> = listOf(
    Contrast(0.05f),
    HslAdjustment.Builder().adjustSaturation(5f).build(),
)

/**
 * 画质增强的自动保险：开了增强后掉帧明显变多 → 自动关掉并提示；播放出错 → 自动关掉。
 * 2.2.291 收紧门槛：5 秒内掉 8 帧就关（原来 15 秒 30 帧）。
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
            if (windowStart == 0L || now - windowStart > 5_000L) {
                windowStart = now
                acc = 0
            }
            acc += droppedFrames
            Log.i("QualityBoost", "droppedFrames=$droppedFrames acc=$acc")
            if (acc >= 8) {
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
