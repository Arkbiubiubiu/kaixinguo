package com.hongguotv.pad

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.launch

/**
 * 「App 是不是在前台」。
 *
 * 电视上没有窗口最小化，但有「按主页键退到后台」这件事——那时候片子还在放着、
 * 声音还在响，很别扭。Pad 上最小化窗口同理。所以两端的口径统一成：
 * 退到后台就暂停（回到前台不自动续播，由用户自己按确定）。
 */
object AppLifecycle {
    val inBackground = mutableStateOf(false)
}

class MainActivity : ComponentActivity() {
    companion object {
        /** 仅 debug 用的直达参数（adb am start --es kxg_series … --ei kxg_ep …） */
        var deepSeries: String? = null
        var deepEp: Int = 0
        var deepPairCode: String? = null
        @Volatile private var didStartupBackgroundTasks = false
        @Volatile private var stoppedToBackground = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KxgImageLoaderFactory.init(this)
        if (BuildConfig.DEBUG) {
            intent?.getStringExtra("kxg_series")?.let { deepSeries = it }
            deepEp = intent?.getIntExtra("kxg_ep", 0) ?: 0
            deepPairCode = intent?.getStringExtra("kxg_pair")
        }
        // 日志同时落盘：电视/平板连不上 adb 时，把 app.log 发回来就能定位问题
        val logFile = java.io.File(filesDir, "app.log")
        if (logFile.length() > 5L * 1024 * 1024) logFile.delete()
        val logWriter = runCatching {
            java.io.BufferedWriter(java.io.FileWriter(logFile, true))
        }.getOrNull()
        Log.sink = { level, tag, message ->
            val priority = when (level) {
                "E" -> android.util.Log.ERROR
                "I" -> android.util.Log.INFO
                else -> android.util.Log.DEBUG
            }
            android.util.Log.println(priority, tag, message)
            runCatching {
                logWriter?.let { w ->
                    synchronized(w) {
                        w.write(level + "/" + tag + ": " + message + System.lineSeparator())
                        w.flush()
                    }
                }
            }
        }
        // 全局崩溃兜底：任何未捕获异常（Java/协程）先把完整堆栈写进 app.log 并立刻同步上传到服务器，再交给系统默认处理。
        // 防止 logcat 环形缓冲被冲掉或电视 ADB 掉线后拿不到闪退原因。
        runCatching {
            val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    val sw = java.io.StringWriter()
                    throwable.printStackTrace(java.io.PrintWriter(sw))
                    val msg = "FATAL thread=${thread.name} ${sw.toString().take(4000)}"
                    android.util.Log.e("KxgFatal", msg)
                    val line = "E/KxgFatal: $msg\n"
                    java.io.FileOutputStream(java.io.File(filesDir, "app.log"), true).use { fos ->
                        fos.write(line.toByteArray(Charsets.UTF_8))
                        fos.fd.sync()
                    }
                    runCatching { LogUploader.requestUploadNowSync(applicationContext) }
                }
                prevHandler?.uncaughtException(thread, throwable)
            }
        }
        Store.init(this)
        // 清理旧追更任务/清缓存放在首屏数据返回后再跑，避免冷启动前几秒跟首屏抢 CPU/磁盘 IO
        // 日志定时回传（每 10 分钟发增量），电视上出问题我们也能主动看到
        runCatching { LogUploader.start(this) }
        App.state = Store
        // 公告+强更：platform 供 NoticeCenter.pick 按平台过滤（TV/Pad 同一份源码，用包名区分）
        App.platform = if (packageName.endsWith("nativeapp")) "tv" else "pad"
        App.playToken = BuildConfig.PLAY_TOKEN
        App.playBases = BuildConfig.DEFAULT_PLAY_BASES.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        App.historyBase = BuildConfig.HISTORY_BASE
        App.deviceIid = BuildConfig.DEVICE_IID
        App.deviceId = BuildConfig.DEVICE_ID
        App.deviceCdid = BuildConfig.DEVICE_CDID
        // 配对服务网关：优先构建注入 -PpairBase；缺省回落公网 BASE（与 PC 同步）
        App.pairBase = BuildConfig.PAIR_BASE.ifBlank { "https://dl.fabao.xin:44468" }
        FreshHomeBootstrap.prime(preferredHomeTab().tabType)
        // Go 原生库加载（.so + Core.touch()）非常吃 CPU，冷启动立刻跑会抢占主线程导致首屏掉帧 1~2 秒。
        // 推迟到首屏最新数据返回后再初始化；若用户提前进播放页，DeviceResolver.play 内部已有 readyLatch 等待兜底。
        LocalResolverProvider.play = { vid, want -> DeviceResolver.play(vid, want) }
        setContent {
            // themes.xml 的 windowBackground 已是启动图，直接首帧组合 App()，省去二次组合开销
            TvRoot { Box(Modifier.fillMaxSize()) { App(); NoticeLayer() } }
        }
    }

    override fun onStart() {
        super.onStart()
        AppLifecycle.inBackground.value = false
    }

    override fun onStop() {
        super.onStop()
        AppLifecycle.inBackground.value = true
        stoppedToBackground = true
    }

    override fun onResume() {
        super.onResume()
        if (didStartupBackgroundTasks && !stoppedToBackground) {
            return
        }
        stoppedToBackground = false
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(5_000L)
            runCatching {
                val updated = Api.refreshPairState()
                if (updated) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Api.historySyncAsync()
                }
            }
        }
        lifecycleScope.launch {
            FreshHomeBootstrap.awaitFirstFresh()
            kotlinx.coroutines.delay(10_000L)
            Api.historySyncAsync()
            didStartupBackgroundTasks = true
            kotlinx.coroutines.delay(2_000L)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { DeviceResolver.init(applicationContext) }
                runCatching { Store.autoCleanCache(applicationContext) }
                runCatching {
                    androidx.work.WorkManager.getInstance(applicationContext).cancelUniqueWork("follow_notify_periodic")
                }
            }
        }
    }

}


