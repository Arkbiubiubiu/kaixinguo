package com.hongguotv.pad

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 客户端日志回传：每 10 分钟把 app.log 里「上次没发过的部分」发到服务器。
 *
 * 目的：电视/平板出问题时，用户往往只能描述「黑屏/很慢」，我们拿不到现场。
 * 有了这条通道，服务端就能主动看到异常（取流失败、解码跳过、崩溃栈），
 * 不用等用户截图或连 adb。
 *
 * 约束：
 * - 只发增量（按字节偏移记住发到哪）；
 * - 单次最多 256KB，避免把隧道占满；
 * - 失败静默，下一轮再试；日志文件超过 2MB 时保留尾部。
 */
object LogUploader {
    // 走标准证书校验（各域名都用真证书，不再放行自签）。
    private const val PREF = "log_upload"
    private const val KEY_OFFSET = "sent_offset"
    private const val INTERVAL_MS = 10 * 60 * 1000L
    private val uploadLock = Any()
    private val eventLock = Any()
    private var eventRunning = false
    private var eventRequested = false
    private val eventExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "client-log-event").apply { isDaemon = true }
    }

    fun start(context: Context) {
        val app = context.applicationContext
        Thread {
            // 启动后先等 45 秒（别和首屏抢带宽），之后每 10 分钟一轮
            runCatching { Thread.sleep(45_000) }
            while (true) {
                runCatching { uploadOnce(app) }
                runCatching { Thread.sleep(INTERVAL_MS) }
            }
        }.apply { isDaemon = true; name = "client-log-upload" }.start()
    }

    /**
     * 关键播放事件即时回传。
     *
     * 本地写入会同步 flush；这里稍等一小拍，让同一次异常前后的几行日志落齐。
     * 上传失败时做短退避重试；仍失败则保留在 app.log，交给 10 分钟周期上传兜底。
     */
    fun requestUpload(context: Context) {
        val app = context.applicationContext
        val launch = synchronized(eventLock) {
            eventRequested = true
            if (eventRunning) {
                false
            } else {
                eventRunning = true
                true
            }
        }
        if (launch) eventExecutor.execute { eventUploadLoop(app) }
    }

    private fun eventUploadLoop(context: Context) {
        try {
            while (true) {
                if (runCatching { Thread.sleep(180L) }.isFailure) return
                val shouldUpload = synchronized(eventLock) {
                    if (!eventRequested) {
                        eventRunning = false
                        false
                    } else {
                        eventRequested = false
                        true
                    }
                }
                if (!shouldUpload) return
                if (runCatching { uploadOnce(context) }.getOrDefault(false)) continue
                for (wait in longArrayOf(1_500L, 4_000L, 10_000L)) {
                    if (runCatching { Thread.sleep(wait) }.isFailure) return
                    if (runCatching { uploadOnce(context) }.getOrDefault(false)) break
                }
            }
        } finally {
            val relaunch = synchronized(eventLock) {
                eventRunning = false
                if (eventRequested) {
                    eventRunning = true
                    true
                } else {
                    false
                }
            }
            if (relaunch) eventExecutor.execute { eventUploadLoop(context) }
        }
    }

    private fun uploadOnce(context: Context): Boolean =
        synchronized(uploadLock) { uploadOnceLocked(context) }

    /** 崩溃退出前同步上传一次（阻塞当前崩溃线程最多约 3 秒），把刚写入的 FATAL 日志发出去。 */
    fun requestUploadNowSync(context: Context) {
        runCatching {
            val t = Thread {
                runCatching { uploadOnce(context) }
            }
            t.isDaemon = true
            t.start()
            t.join(2500L)
        }
    }
    private fun uploadOnceLocked(context: Context): Boolean {
        val file = File(context.filesDir, "app.log")
        if (!file.exists()) return true
        val initialLength = file.length()
        if (initialLength == 0L) return true
        // 文件过大：只保留尾部 2MB，避免越滚越大
        if (initialLength > 2 * 1024 * 1024) {
            runCatching {
                val keep = file.readBytes().takeLast(1024 * 1024).toByteArray()
                file.writeBytes(keep)
                context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .putLong(KEY_OFFSET, 0L).apply()
            }
        }
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val snapshotEnd = file.length()
        var offset = prefs.getLong(KEY_OFFSET, 0L)
        if (offset > snapshotEnd) offset = 0L
        val available = snapshotEnd - offset
        if (available <= 0) return true
        val start = maxOf(offset, snapshotEnd - 256 * 1024)
        val text = runCatching {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray((snapshotEnd - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
        }.getOrNull() ?: return false
        if (text.isBlank()) return true

        val base = BuildConfig.DEFAULT_PLAY_BASES.split(',')
            .map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return false
        // 唯一设备ID：首次生成并持久保存，用于服务端统计"设备台数"（同型号多台也能分开）
        val deviceId = prefs.getString("device_id", null)
            ?: java.util.UUID.randomUUID().toString().also {
                prefs.edit().putString("device_id", it).apply()
            }
        val payload = JSONObject()
            .put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
            .put("device_id", deviceId)
            .put("platform", if (context.packageName.endsWith("nativeapp")) "android-tv" else "android-pad")
            .put("version", BuildConfig.VERSION_NAME)
            .put("lines", text.takeLast(200_000))
        val ok = runCatching {
            val conn = URL(base.trimEnd('/') + "/api/clientlog").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 6_000
                conn.readTimeout = 15_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("X-Token", BuildConfig.PLAY_TOKEN)
                conn.outputStream.use { it.write(payload.toString().toByteArray()) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
        if (ok) {
            prefs.edit().putLong(KEY_OFFSET, snapshotEnd).apply()
        }
        return ok
    }
}
