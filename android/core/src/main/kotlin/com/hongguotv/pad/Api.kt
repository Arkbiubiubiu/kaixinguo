package com.hongguotv.pad

import org.json.JSONArray
import org.json.JSONObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.LinkedHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * 本机取流钩子：Android 端在启动时注入 Go 绑定实现（[dev.openhongguo.core]），
 * 没有注入时（例如纯 UI 调试）返回 null，走原来的服务器路径。
 */
object LocalResolverProvider {
    @Volatile
    var play: ((vid: String, want: Int) -> PlayInfo?)? = null
}



/** 剧评条目 / 页。 */
data class ReviewItem(
    val user: String,
    val avatar: String,
    val text: String,
    val time: String,
    val likes: String,
    /** 剧评评分（comment/expand/score 十分制，展示 ÷2 转星）；单集评论恒空 */
    val score: String = "",
)
data class ReviewPage(
    val items: List<ReviewItem> = emptyList(),
    val cursor: String = "",
    val hasMore: Boolean = false,
    /** 评分（extra.credibility_score，与 PC 端同源）；空 = 暂无评分 */
    val score: String = "",
    /** 评分人数（extra.credibility_score_count） */
    val scoreCount: Int = 0,
    /** 剧评总数（common_list_info.total，与 PC 的 commentTotal 同源） */
    val total: Int = 0,
)

/** 演职员资料。 */
data class CreatorProfileInfo(val id: String, val name: String, val avatar: String, val desc: String)

/** 单集评论条目（播放器评论区）。 */
data class EpisodeComment(
    val id: String,
    val user: String,
    val avatar: String,
    val text: String,
    val time: String,
    val likes: String = "",
    val replyCount: Int = 0,
    /** 是否已赞（stat.user_digg / digg 状态） */
    val dug: Boolean = false,
)

data class EpisodeCommentPage(
    val items: List<EpisodeComment> = emptyList(),
    val cursor: String = "",
    val hasMore: Boolean = false,
    val total: Int = 0,
)

/** 一条回复（评论区内联展开）。 */
data class CommentReply(
    val id: String,
    val user: String,
    val text: String,
    val time: String,
    val replyTo: String = "",
)

/**
 * ⚠️ 本文件有两份副本，改这里必须同步另一份：
 *   - android/core/src/main/kotlin/com/hongguotv/pad/Api.kt（安卓 pad/TV，gomobile 取流）
 *   - src/main/kotlin/com/hongguotv/pad/Api.kt（PC 桌面，本地签名兜底）
 * 允许的平台差异只有三处：取流兜底通道（LocalResolverProvider / localPlay）、
 * ReviewItem.score 的解析、设备身份默认值来源。其余逻辑必须逐字一致，
 * 否则修 bug 会出现「一端修好另一端还在」。
 */
object Api {

    const val UA = "com.phoenix.read/74232 (Linux; U; Android 14; zh_CN; Xiaomi 14; Build/UKQ1.230804.001;tt-ok/3.12.13.20)"
    private const val PLAY_UA = "com.phoenix.read/71332 (Linux; U; Android 16; zh_CN; 25053RT47C)"
    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val REFERER = "https://novelquickapp.com/"
    private const val HOST = "https://api5-normal-lq.fqnovel.com"
    private const val LAND_ORIGIN = "https://api5-normal-lq.fqnovel.com"
    private const val LAND_PATH = "/reading/distribution/category/landpage/v1/"
    private const val DETAIL_PATH = "/novel/player/video_detail/v1/"
    private const val RANK_CELL = "7470092475068071998"
    private const val NEW_CELL = "7431550523368554558"
    private const val FRESH_MAX_AGE_SECONDS = 0.0
    private const val FRESH_DIRECT_CALL_TIMEOUT_MS = 16_000L
    private const val RELAY_CALL_TIMEOUT_MS = 18_000L

    /**
     * 全进程共享一套连接池。列表 relay 和新鲜直连只是从它派生超时更短的 client，
     * newBuilder() 会复用同一个 ConnectionPool / Dispatcher，不会为每种预算另建连接池。
     */
    private val httpDispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16
    }
    private val httpConnectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)
    private val httpBaseClient = OkHttpClient.Builder()
        .dispatcher(httpDispatcher)
        .connectionPool(httpConnectionPool)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val freshDirectHttpClient = httpBaseClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(FRESH_DIRECT_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val relayLanHttpClient = httpBaseClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(RELAY_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val relayWanHttpClient = httpBaseClient.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(RELAY_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val PLAY_TOKEN: String get() = App.playToken
    private val MULTI_URL: String
        get() {
            val iid = App.deviceIid.ifBlank { "23562609507120" }
            val did = App.deviceId.ifBlank { "23562609503024" }
            val cdid = App.deviceCdid.ifBlank { "a694f0f8-266a-421a-bef3-ee760b049478" }
            return "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/v1/" +
                "?iid=$iid&device_id=$did&aid=1967&version_code=71332" +
                "&version_name=7.1.3.32&device_level=1&update_version_code=71332&device_brand=Redmi" +
                "&os_version=16&device_platform=android&cdid=$cdid"
        }
    private val HISTORY_BASES: List<String>
        get() = App.historyBase.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    /** 自己的服务器：局域网优先（40ms），出门自动走公网隧道。 */
    private val PLAY_BASES: List<String> get() = App.playBases

    /** 本机直连取流开关：上游要求签名头之后这条路已失效，默认关闭（见 play() 注释）。 */
    @Volatile
    private var preferredBase: String? = null

    /** 固定设备身份（与旧版一致，别改）。 */
    val device: LinkedHashMap<String, String> get() = linkedMapOf(
        "aid" to "8662",
        "app_name" to "novelread",
        "ac" to "wifi",
        "channel" to "xiaomi_8662_64",
        "device_platform" to "android",
        "device_brand" to "xiaomi",
        "device_type" to "23127PN0CC",
        "device_id" to App.deviceId.ifBlank { "23562609503024" },
        "iid" to App.deviceIid.ifBlank { "23562609507120" },
        "cdid" to App.deviceCdid.ifBlank { "a694f0f8-266a-421a-bef3-ee760b049478" },
        "os" to "android",
        "os_version" to "14",
        "os_api" to "34",
        "resolution" to "1200*2670",
        "dpi" to "460",
        "host_abi" to "arm64-v8a",
        "language" to "zh",
        "version_code" to "74232",
        "version_name" to "7.4.2.32",
        "manifest_version_code" to "74232",
        "update_version_code" to "74232",
        "pv_player" to "74232",
        "device_level" to "3",
        "dragon_device_type" to "phone",
        "is_android_pad_screen" to "1",
        "is_horizontal_screen" to "true",
        "compliance_status" to "0",
        "player_so_load" to "1",
        "ssmix" to "a",
    )


    /** 统一开连接：走标准证书校验（各域名都用真证书，不再放行自签）。 */
    private fun URL.open(): HttpURLConnection = openConnection() as HttpURLConnection

    private const val LAN_SELF_BASE = "http://192.168.1.54:8080"
    @Volatile private var lanCheckedAt = 0L
    @Volatile private var lanReachable = false

    /** 局域网服务器可用性探测：60 秒内不重复探测；首次用 250ms 极短超时后台探测，绝不在主线程死等。 */
    private fun lanBaseOrNull(): String? {
        if (PLAY_TOKEN.isBlank()) return null
        val now = System.currentTimeMillis()
        if (now - lanCheckedAt < 60_000L) return if (lanReachable) LAN_SELF_BASE else null
        lanCheckedAt = now
        val ok = runCatching {
            val conn = URL("$LAN_SELF_BASE/version-tv.json").openConnection() as java.net.HttpURLConnection
            try {
                conn.connectTimeout = 180
                conn.readTimeout = 400
                conn.requestMethod = "GET"
                conn.responseCode == 200
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
        lanReachable = ok
        return if (ok) LAN_SELF_BASE else null
    }

    private fun serverBases(): List<String> {
        val ordered = rotateDaily(PLAY_BASES)
        val lan = lanBaseOrNull()
        val merged = if (lan != null) listOf(lan) + ordered.filter { it != lan } else ordered
        val pref = preferredBase
        if (pref != null) return listOf(pref) + merged.filter { it != pref }
        return merged
    }

    /** 前两条(樱花线)按 UTC 天数奇偶对调，每条线每 24 小时轮到一次主用。 */
    private fun rotateDaily(bases: List<String>): List<String> {
        if (bases.size < 2) return bases
        val even = ((System.currentTimeMillis() / 86_400_000L) % 2L) == 0L
        val head = if (even) listOf(bases[0], bases[1]) else listOf(bases[1], bases[0])
        return head + bases.drop(2)
    }

    private fun baseQuery(): String = device.entries.joinToString("&") { "${it.key}=${it.value}" }

    // ---------------- 底层请求 ----------------

    private data class BufferedHttpReply(
        val code: Int,
        val bodyBytes: ByteArray,
        val contentEncoding: String?,
        /** 从入队到收到响应头的时间。 */
        val firstPacketMs: Long,
        val elapsedMs: Long,
    ) {
        fun decodedText(): String {
            val raw = bodyBytes.inputStream()
            val stream = if (!contentEncoding.isNullOrEmpty() &&
                contentEncoding.contains("gzip", ignoreCase = true)
            ) {
                GZIPInputStream(raw)
            } else if (!contentEncoding.isNullOrEmpty() && contentEncoding.contains("deflate", ignoreCase = true)) {
                java.util.zip.InflaterInputStream(raw)
            } else {
                raw
            }
            return stream.bufferedReader().use { it.readText() }
        }
    }

    /**
     * 用 OkHttp 的异步 Dispatcher 执行同步调用。
     *
     * 调用线程阻塞在 future.get()，协程取消/线程中断时立即 call.cancel()；这样不会出现
     * URLConnection 那种线程已被打断、底层请求还继续下载的僵尸任务。回调仍在线程池里，
     * 不会每请求新开 Thread。
     */
    private fun executeBuffered(
        client: OkHttpClient,
        request: Request,
        callTimeoutMs: Long? = null,
    ): BufferedHttpReply {
        val call = client.newCall(request)
        if (callTimeoutMs != null && callTimeoutMs > 0) {
            call.timeout().timeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        }
        val future = CompletableFuture<BufferedHttpReply>()
        val started = System.nanoTime()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                future.completeExceptionally(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    try {
                        val headersAt = System.nanoTime()
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        val finishedAt = System.nanoTime()
                        future.complete(
                            BufferedHttpReply(
                                code = resp.code,
                                bodyBytes = bytes,
                                contentEncoding = resp.header("Content-Encoding"),
                                firstPacketMs = (headersAt - started) / 1_000_000L,
                                elapsedMs = (finishedAt - started) / 1_000_000L,
                            ),
                        )
                    } catch (e: Throwable) {
                        future.completeExceptionally(e)
                    }
                }
            }
        })
        return try {
            future.get()
        } catch (e: InterruptedException) {
            call.cancel()
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw InterruptedIOException("HTTP 请求已取消").also { it.initCause(e) }
        } catch (e: java.util.concurrent.CancellationException) {
            call.cancel()
            throw IOException("HTTP 请求已取消", e)
        } catch (e: ExecutionException) {
            val cause = e.cause
            when (cause) {
                is IOException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IOException("HTTP 请求失败", cause)
            }
        }
    }

    private fun elapsedMsSince(startNanos: Long): Long =
        ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)

    private fun safeRequestPath(url: String): String =
        runCatching {
            URL(url).path.takeIf { it.isNotBlank() } ?: "/"
        }.getOrDefault("/")

    /**
     * 旧 relay 会无条件用 6 小时缓存的 heat.enrich 覆写上游本次响应里的
     * rec_text。服务端没有 noHeat 开关，客户端只能丢弃这个可能被污染的字段；
     * 当前 hot_score / play_cnt / rec_text_item / 集数 / 标题等主字段保留。
     */
    private fun stripRelayHeatEnrichment(text: String): String {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return text
        fun scrub(node: Any?) {
            when (node) {
                is JSONObject -> {
                    node.remove("rec_text")
                    val keys = node.keys()
                    while (keys.hasNext()) scrub(node.opt(keys.next()))
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) scrub(node.opt(i))
                }
            }
        }
        scrub(root)
        return root.toString()
    }

    private fun buildDirectRequest(
        url: String,
        body: String?,
        ua: String,
        token: String = "",
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("lc", "101")
            .header("x-ss-dp", "8662")
            .header("Referer", REFERER)
        if (App.state.loggedIn) builder.header("Cookie", App.state.accountCookies)
        if (token.isNotEmpty()) builder.header("X-Token", token)
        return if (body == null) {
            builder.get().build()
        } else {
            builder.header("Content-Type", "application/json; charset=utf-8")
                .post(body.toByteArray(Charsets.UTF_8).toRequestBody(null))
                .build()
        }
    }

    /**
     * 走本机直连发一个请求。body 为 null 表示 GET。
     * 返回响应文本；空响应直接抛异常（否则上层拿到空串会误当成功）。
     */
    private fun requestOnce(
        url: String,
        body: String?,
        ua: String,
        token: String = "",
        callTimeoutMs: Long? = null,
    ): String {
        val reply = executeBuffered(
            client = httpBaseClient,
            request = buildDirectRequest(url, body, ua, token),
            callTimeoutMs = callTimeoutMs,
        )
        val text = reply.decodedText()
        if (text.isEmpty()) error("接口返回空内容（HTTP ${reply.code}）")
        return text
    }

    /** 带签名服务兜底：直连失败时依次试自己的服务器 /api/sign。 */
    private fun request(url: String, body: String?, ua: String = UA): String {
        if (body != null && url.endsWith("/sign")) {
            runCatching { return requestOnce(url, body, ua) }
            for (base in PLAY_BASES) {
                runCatching {
                    return requestOnce(base.trimEnd('/') + "/api/sign", body, ua, PLAY_TOKEN)
                }
            }
            throw IOException("签名服务不可用（局域网和公网都不通）")
        }
        return requestOnce(url, body, ua)
    }

    private fun get(url: String): String = request(url, null)

    /**
     * 服务器代取普通 GET，并把「这份数据多旧」也带出来（服务端 age 字段）。
     *
     * 榜单页要显示真实的数据时间：age=0 表示本次现取，>0 表示命中了服务端缓存
     * （榜单类接口缓存 5 分钟）。不把 age 带出来，界面只能瞎写一个时间。
     */
    private fun viaServerUrlEx(url: String, refresh: Boolean = false): FetchReply? {
        val payload = JSONObject().put("url", url).put("ua", UA)
        if (refresh) payload.put("refresh", true)
        if (App.state.loggedIn) payload.put("cookie", App.state.accountCookies)
        for (base in serverBases()) {
            if (Thread.currentThread().isInterrupted) return null
            val reply = postFetch(base, payload)
            if (reply != null && reply.text.isNotEmpty()) {
                preferredBase = base
                return reply.copy(text = stripRelayHeatEnrichment(reply.text))
            }
        }
        return null
    }

    private data class FreshText(val text: String, val ageSec: Double)

    /**
     * 只接受本次现取的数据。
     *
     * 服务端即使已经带了 refresh=true，也必须同时返回 cached=false 与 age=0。
     * 任一条件不满足就丢弃该包，走客户端直连重新取一次；直连也失败则返回 null，
     * 让页面显示错误/重试，绝不把旧列表摆上屏。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun fetchFreshText(
        url: String,
        refresh: Boolean = true,
        cancelChecker: (() -> Boolean)? = null,
    ): FreshText? {
        val started = System.nanoTime()
        val path = safeRequestPath(url)
        Log.d("PadFresh", "start path=$path")
        // 1) 本机直连上游优先：少一跳中转和二次 JSON 解析（实测电视直连 ~800ms，绕公网中转 1.1~1.7s）
        val directReply = executeCancelable(
            freshDirectHttpClient,
            buildDirectRequest(url, null, UA),
            cancelChecker,
        )
        if (Thread.currentThread().isInterrupted || cancelChecker?.invoke() == true) return null
        val directText = directReply?.takeIf { it.code in 200..299 }?.let { reply ->
            runCatching { reply.decodedText() }.getOrNull()
        }.orEmpty()
        if (directText.isNotEmpty() && directReply != null) {
            val trimmed = trimHeavySelectors(directText)
            Log.d(
                "PadFresh",
                "first=${directReply.firstPacketMs}ms total=${directReply.elapsedMs}ms " +
                    "bytes=${directReply.bodyBytes.size}/${trimmed.length} source=direct age=0 path=$path",
            )
            return FreshText(trimmed, 0.0)
        }
        if (cancelChecker?.invoke() == true) return null
        // 2) 本机直连失败时走服务器中转兜底（仍要求本次现取 age=0）
        val relay = viaServerUrlEx(url, refresh = true)
        if (relay != null && relay.text.isNotEmpty() && !relay.cached &&
            relay.ageSec.isFinite() && relay.ageSec <= FRESH_MAX_AGE_SECONDS
        ) {
            Log.d(
                "PadFresh",
                "first=${relay.firstPacketMs}ms total=${relay.elapsedMs}ms source=relay " +
                    "age=${relay.ageSec} path=$path",
            )
            return FreshText(relay.text, relay.ageSec)
        }
        Log.d("PadFresh", "fail total=${elapsedMsSince(started)}ms path=$path")
        return null
    }

    /** 协程/线程取消时立即中断 OkHttp 连接，避免离开页面后旧请求还占满网络与 CPU。 */
    private fun executeCancelable(
        client: OkHttpClient,
        request: Request,
        cancelChecker: (() -> Boolean)?,
    ): BufferedHttpReply? {
        if (cancelChecker == null) {
            return try {
                executeBuffered(client, request)
            } catch (t: Throwable) {
                null
            }
        }
        if (cancelChecker()) return null
        val call = client.newCall(request)
        val future = java.util.concurrent.CompletableFuture<BufferedHttpReply>()
        val started = System.nanoTime()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                future.completeExceptionally(e)
            }
            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    try {
                        val headersAt = System.nanoTime()
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        val finishedAt = System.nanoTime()
                        future.complete(
                            BufferedHttpReply(
                                code = resp.code,
                                bodyBytes = bytes,
                                contentEncoding = resp.header("Content-Encoding"),
                                firstPacketMs = (headersAt - started) / 1_000_000L,
                                elapsedMs = (finishedAt - started) / 1_000_000L,
                            ),
                        )
                    } catch (t: Throwable) {
                        future.completeExceptionally(t)
                    }
                }
            }
        })
        try {
            while (true) {
                try {
                    val result = future.get(120, TimeUnit.MILLISECONDS)
                    return result
                } catch (_: java.util.concurrent.TimeoutException) {
                    if (Thread.currentThread().isInterrupted || cancelChecker()) {
                        call.cancel()
                        future.cancel(true)
                        return null
                    }
                }
            }
        } catch (e: InterruptedException) {
            call.cancel()
            Thread.currentThread().interrupt()
            return null
        } catch (e: Exception) {
            return null
        }
    }

    /**
     * 列表接口的 cell_selector（嵌套筛选菜单）动辄 180KB，在 32 位电视上转完整 JSON 树会产生数万个临时对象触发长 GC。
     * 列表解析完全不读 cell_selector，这里在构建 JSONObject 之前用纯字符串扫描把它的整块删掉（不解析内部 JSON）。
     */
    internal fun trimHeavySelectors(text: String): String {
        if (text.length < 60_000 || !text.contains("\"cell_selector\"")) return text
        val out = StringBuilder(text.length)
        var i = 0
        val n = text.length
        val needle = "\"cell_selector\""
        while (i < n) {
            val idx = text.indexOf(needle, i)
            if (idx < 0) {
                out.append(text, i, n)
                break
            }
            var j = idx + needle.length
            while (j < n && text[j].isWhitespace()) j++
            if (j >= n || text[j] != ':') {
                out.append(text, i, idx + needle.length)
                i = idx + needle.length
                continue
            }
            j++
            while (j < n && text[j].isWhitespace()) j++
            if (j >= n || (text[j] != '{' && text[j] != '[')) {
                out.append(text, i, j)
                i = j
                continue
            }
            val open = text[j]
            val close = if (open == '{') '}' else ']'
            var depth = 0
            var inStr = false
            var esc = false
            while (j < n) {
                val c = text[j]
                if (inStr) {
                    when {
                        esc -> esc = false
                        c == '\\' -> esc = true
                        c == '"' -> inStr = false
                    }
                } else {
                    when (c) {
                        '"' -> inStr = true
                        open -> depth++
                        close -> if (--depth == 0) {
                            j++
                            break
                        }
                    }
                }
                j++
            }
            var after = j
            while (after < n && text[after].isWhitespace()) after++
            out.append(text, i, idx)
            if (after < n && text[after] == ',') {
                i = after + 1
            } else {
                val last = out.lastIndexOf(',')
                if (last >= 0 && out.substring(last + 1).all { it.isWhitespace() }) {
                    out.setLength(last)
                }
                i = j
            }
        }
        val s = out.toString()
        return runCatching { JSONObject(s); s }.getOrDefault(text)
    }

    /** 服务器代取（需要签名的接口，服务器侧代签）。 */
    private fun viaServer(
        payload: JSONObject,
        extras: Map<String, String> = emptyMap(),
        refresh: Boolean = false,
    ): String? {
        val body = JSONObject()
            .put("origin", payload.optString("origin"))
            .put("path", payload.optString("path"))
            .put("query", payload.optJSONArray("query") ?: JSONArray())
            .put("body", payload.optString("body"))
        if (refresh) body.put("refresh", true)
        if (extras.isNotEmpty()) {
            val h = JSONObject()
            extras.forEach { (k, v) -> h.put(k, v) }
            body.put("headers", h)
        }
        if (App.state.loggedIn) body.put("cookie", App.state.accountCookies)
        for (base in serverBases()) {
            if (Thread.currentThread().isInterrupted) return null
            val reply = postFetch(base, body)
            if (refresh && reply != null &&
                (reply.cached || !reply.ageSec.isFinite() || reply.ageSec > FRESH_MAX_AGE_SECONDS)
            ) {
                Log.d("PadFresh", "relay stale age=${reply.ageSec}s path=${payload.optString("path")}")
                continue
            }
            if (reply != null && reply.text.isNotEmpty()) {
                preferredBase = base
                return stripRelayHeatEnrichment(reply.text)
            }
        }
        // 两个入口都失败：大概率是记住的入口出了问题，下次重新从局域网试起
        preferredBase = null
        return null
    }

    /** 代取结果：text 是上游原文，ageSec 是这份数据离「从上游拉下来」过去的秒数。 */
    private data class FetchReply(
        val text: String,
        val cached: Boolean,
        val ageSec: Double,
        val firstPacketMs: Long,
        val elapsedMs: Long,
    )

    /** POST 一次 /api/fetch，按 Content-Encoding 解 gzip，返回 text 与数据年龄。 */
    private fun postFetch(base: String, payload: JSONObject): FetchReply? = runCatching {
        val req = Request.Builder()
            .url(base.trimEnd('/') + "/api/fetch")
            .header("Content-Type", "application/json; charset=utf-8")
            .header("X-Token", PLAY_TOKEN)
            .header("Accept-Encoding", "gzip")
            .post(payload.toString().toByteArray(Charsets.UTF_8).toRequestBody(null))
            .build()
        // 内网地址不在同网段时别死等；两个 client 仍共享同一连接池。
        val client = if (base.contains("192.168.")) relayLanHttpClient else relayWanHttpClient
        val reply = executeBuffered(client, req)
        if (reply.code !in 200..299) {
            lastPlayError = "HTTP ${reply.code}"
            return@runCatching null
        }
        val obj = JSONObject(reply.decodedText())
        val t = obj.optString("text")
        if (t.isEmpty()) {
            null
        } else {
            FetchReply(
                text = t,
                cached = obj.optBoolean("cached", false),
                ageSec = obj.optDouble("age", 0.0),
                firstPacketMs = reply.firstPacketMs,
                elapsedMs = reply.elapsedMs,
            )
        }
    }.getOrNull()

    /** 代签服务地址（设置页可改，默认局域网 9100）。 */
    private fun signBase(): String =
        App.state.signUrl.trimEnd('/')

    /**
     * 代签：拿回签名后的完整 url 与必须带上的请求头。
     *
     * 为什么要自己发而不是让服务器代取：
     * 上游对「签名头 + 真实 UA/设备头」的请求才回完整数据。服务器代取只能带固定头，
     * 实测详情接口会降级返回（video_data 15 个字段、video_list 为空、无演职员、无评分），
     * 而代签后客户端自己带 x-argus/x-gorgon/x-khronos 等头发，能拿到 47 个字段、146 集。
     */
    private fun signEndpoint(
        origin: String,
        path: String,
        query: JSONArray,
        body: String?,
    ): Pair<String, JSONObject>? {
        val payload = JSONObject().put("origin", origin).put("path", path)
            .put("query", query).put("body", body ?: "")
        val base = signBase()
        if (base.isEmpty() || base.equals("local", true)) {
            // 分发版没有自建签名服务：用内置公用设备档案本地签名（下载即用）
            return LocalSign.sign(origin, path, query, body)
        }
        val text = runCatching { request(base + "/sign", payload.toString()) }.getOrNull()
            ?: return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val url = o.optString("url")
        if (url.isEmpty()) return null
        return url to (o.optJSONObject("headers") ?: JSONObject())
    }

    /** 按签名返回的 headers 原样发请求（键值逐个透传，额外头可覆盖）。 */
    private fun requestWithHeaders(
        url: String,
        body: String?,
        headers: JSONObject,
        extras: Map<String, String> = emptyMap(),
        callTimeoutMs: Long? = null,
        client: OkHttpClient = httpBaseClient,
    ): String {
        val merged = LinkedHashMap<String, String>()
        headers.keys().forEach { k -> merged[k] = headers.optString(k) }
        merged.putAll(extras)
        val builder = Request.Builder().url(url)
        merged.forEach { (k, v) ->
            if (!k.equals("Accept-Encoding", true)) builder.header(k, v)
        }
        if (App.state.loggedIn) builder.header("Cookie", App.state.accountCookies)
        if (body == null) {
            builder.get()
        } else {
            builder.post(body.toByteArray(Charsets.UTF_8).toRequestBody(null))
        }
        val reply = executeBuffered(client, builder.build(), callTimeoutMs)
        val text = reply.decodedText()
        if (text.isEmpty()) error("接口返回空内容（HTTP ${reply.code}）")
        return text
    }

    /** 代签 + 客户端直发；失败才退回服务器代取（兜底，可能拿到降级数据）。 */
    /** 单个逻辑请求的总预算：签名 + 直发 + relay 三段叠加时最坏会到 200s 级（审计 P0）。 */
    private val requestBudgetMs = 25_000L

    private fun remainingBudgetMs(deadline: Long): Long =
        (deadline - System.currentTimeMillis()).coerceAtLeast(1L)

    private fun signedGet(
        path: String,
        query: JSONArray = JSONArray(),
        extraHeaders: Map<String, String> = emptyMap(),
        origin: String = HOST,
    ): String? {
        val deadline = System.currentTimeMillis() + requestBudgetMs
        // ① 本机签名直连优先：所有用户都在自己手机上签，不占服务器隧道流量。
        //    实测与服务器代签返回的数据完全一致（507643 vs 507645 字节、48 字段、786 集）。
        LocalSign.sign(origin, path, query, null)?.let { (url, headers) ->
            runCatching {
                val text = requestWithHeaders(
                    url,
                    null,
                    headers,
                    extraHeaders,
                    callTimeoutMs = remainingBudgetMs(deadline),
                )
                if (text.isNotEmpty()) {
                    Log.d("PadSign", "local-get ok $path")
                    return text
                }
            }
        }
        // ② 服务器代签（本机签失败时才用，比如系统时间异常/本地签名库不支持的接口）
        signEndpoint(origin, path, query, null)?.let { (url, headers) ->
            runCatching {
                val text = requestWithHeaders(
                    url,
                    null,
                    headers,
                    extraHeaders,
                    callTimeoutMs = remainingBudgetMs(deadline),
                )
                if (text.isNotEmpty()) {
                    Log.d("PadSign", "server-get ok $path")
                    return text
                }
            }
        }
        // 签名/直发已经把预算耗光就不再叠加 relay，直接失败（让 UI 尽快给出错误态）
        if (System.currentTimeMillis() > deadline) return null
        val payload = JSONObject().put("origin", origin).put("path", path)
            .put("query", query).put("body", "")
        return viaServer(payload, extraHeaders, refresh = true)
    }

    private fun signedPost(
        path: String,
        body: String,
        query: JSONArray = JSONArray(),
        origin: String = HOST,
    ): String? {
        val deadline = System.currentTimeMillis() + requestBudgetMs
        // ① 本机签名直连优先（省服务器隧道流量，与所有用户同路径）
        LocalSign.sign(origin, path, query, body)?.let { (url, headers) ->
            runCatching {
                val text = requestWithHeaders(
                    url,
                    body,
                    headers,
                    callTimeoutMs = remainingBudgetMs(deadline),
                )
                if (text.isNotEmpty()) {
                    Log.d("PadSign", "local-post ok $path")
                    return text
                }
            }
        }
        // ② 服务器代签兜底
        signEndpoint(origin, path, query, body)?.let { (url, headers) ->
            runCatching {
                val text = requestWithHeaders(
                    url,
                    body,
                    headers,
                    callTimeoutMs = remainingBudgetMs(deadline),
                )
                if (text.isNotEmpty()) {
                    Log.d("PadSign", "server-post ok $path")
                    return text
                }
            }
        }
        if (System.currentTimeMillis() > deadline) return null
        val payload = JSONObject().put("origin", origin).put("path", path)
            .put("query", query).put("body", body.asSignBody())
        return viaServer(payload, refresh = true)
    }

    /** 写操作是否成功：严格按上游 code==0 判定，其它情况一律算失败（交给 UI 回滚）。 */
    private fun writeOk(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val code = runCatching { JSONObject(text).optInt("code", -1) }.getOrDefault(-1)
        if (code != 0) Log.d("PadWrite", "write failed code=$code body=${text.take(120)}")
        return code == 0
    }

    /** body 尽量以 JSON 对象进签名（见 fetchSeriesData 注释）。 */
    private fun String.asSignBody(): Any =
        runCatching { JSONObject(this) }.getOrDefault(this)

    // ---------------- 取流 ----------------

    /**
     * 取播放地址：先让服务器代取（服务器签名 + 固定设备身份，命中率高），
     * 拿不到才本机直连。
     */
    fun play(vid: String, contentType: Int = 1004, want: Int = 0, priority: Boolean = false): PlayInfo {
        Log.d("PadPlayer", "play() vid=$vid ct=$contentType want=$want")
        playFromServer(vid, want, priority)?.let {
            Log.d("PadPlayer", "playFromServer ok ${it.definition} ${it.size}")
            return it
        }
        LocalResolverProvider.play?.invoke(vid, want)?.let {
            Log.d("PadPlayer", "localResolver ok ${it.definition} ${it.size}")
            return it
        }
        // 本机直连从 2026-10-30 15:32 起已彻底失效：上游取流网关要求官方签名头
        // （X-Argus/X-Gorgon/X-Ladon），OkHttp 在这里发多少次都是 HTTP 200 空包，
        // 唯一的效果是让用户白等 30 秒连接+读超时才看到报错。
        // 服务器那边的签名通道已经接管，这里直接快速失败；留开关是为了上游哪天放开能一键恢复。
        Log.d("PadPlayer", "playFromServer miss，本机直连已停用")
        error("取流失败（${lastPlayError ?: "网络异常"}），请稍后重试")
    }

    /**
     * POST /api/playinfo，返回 data 对象（服务器签名 + 固定设备身份）。
     *
     * 番茄取流网关按 TLS 指纹放行，手机/电视上的 OkHttp 一条也拿不到，
     * 所以取流一律走服务器代做，客户端只拿解密后的直链。
     */
    /** 最近一次取流失败的真实原因（HTTP 码 / 超时），用于给用户和日志一个可排查的说法 */
    @Volatile
    var lastPlayError: String? = null
        private set

    /** vid → 服务端异步转码 job id：预取拿到 202 后由这里转交轮询。 */
    private val pendingJobs = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun pendingJob(vid: String): String? = pendingJobs[vid]

    fun clearPendingJob(vid: String) {
        pendingJobs.remove(vid)
    }

    /** 查询转码 job 状态：queued/running/done/failed；查询失败返回 null。 */
    fun transcodeStatus(jobId: String): String? {
        val enc = java.net.URLEncoder.encode(jobId, "UTF-8")
        for (base in serverBases()) {
            val got = runCatching {
                val conn = URL(base.trimEnd('/') + "/api/transcode/status?id=" + enc)
                    .openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "GET"
                    conn.setRequestProperty("X-Token", PLAY_TOKEN)
                    conn.connectTimeout = if (base.contains("192.168.")) 2_500 else 5_000
                    conn.readTimeout = 8_000
                    if (conn.responseCode !in 200..299) return@runCatching null
                    JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                        .optJSONObject("job")?.optString("state")
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            if (got != null) return got
        }
        return null
    }

    /** 阻塞等 job 完成（仅限后台预取线程调用）。 */
    fun awaitTranscode(jobId: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (transcodeStatus(jobId)) {
                "done" -> return true
                "failed" -> return false
            }
            Thread.sleep(1_200)
        }
        return false
    }

    /**
     * 拉服务端功能开关。失败就沿用当前值（默认全 false），不阻塞启动。
     * 只用于渐进式改造：新实现必须通过 flag 才切换，默认旧路径。
     */
    fun fetchFlags(): Map<String, Boolean> {
        for (base in serverBases()) {
            val got = runCatching {
                val conn = URL(base.trimEnd('/') + "/api/flags").openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "GET"
                    conn.setRequestProperty("X-Token", PLAY_TOKEN)
                    conn.connectTimeout = if (base.contains("192.168.")) 2_500 else 6_000
                    conn.readTimeout = 8_000
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val obj = JSONObject(text).optJSONObject("flags") ?: return@runCatching null
                    val out = LinkedHashMap<String, Boolean>()
                    obj.keys().forEach { k -> out[k] = obj.optBoolean(k, false) }
                    out
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: continue
            App.flags = got
            return got
        }
        return App.flags
    }

    private fun playInfoData(vid: String, want: String, priority: Boolean): JSONObject? {
        lastPlayError = null
        pendingJobs.remove(vid)
        if (PLAY_BASES.isEmpty()) {
            Log.e("PadApi", "未配置播放信息服务地址")
            return null
        }
        val body = JSONObject().put("vid", vid).put("want", want).put("priority", priority).toString()
        val rid = java.util.UUID.randomUUID().toString().take(8)
        Log.d("PadPlayer", "playinfo rid=$rid vid=$vid want=$want")
        // 取流服务偶发 502（匿名设备轮换/上游抖动）：重试一次就够。
        // 以前重试 3 次、每次可能耗 6 秒以上，一次坏片源能把刷剧首屏拖成 20~40 秒；
        // 快速失败后交给上层「跳下一部」反而体感更好。
        for (attempt in 0 until 2) {
            var sawServerFault = false
            for (base in serverBases()) {
                val data = requestPlayInfo(base, body, rid)
                if (data != null) {
                    preferredBase = base
                    return data
                }
                // 已排进转码 job：立即返回，让预取线程去轮询，不要在这里空转重试
                if (pendingJobs.containsKey(vid)) return null
                // 5xx 时先继续试完其余入口；全部失败后不要立刻再空转一轮。
                // 以前这里直接 break，主入口 502 时其余健康入口根本没机会接管。
                if (lastPlayError?.startsWith("HTTP 5") == true) {
                    sawServerFault = true
                    continue
                }
            }
            if (sawServerFault) break
            if (attempt == 0) Thread.sleep(300)
        }
        return null
    }

    private fun requestPlayInfo(base: String, body: String, rid: String): JSONObject? = runCatching {
        val conn = URL(base.trimEnd('/') + "/api/playinfo").open()
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Token", PLAY_TOKEN)
            conn.setRequestProperty("X-Request-Id", rid)
            conn.setRequestProperty("Accept-Encoding", "gzip")
            conn.connectTimeout = if (base.contains("192.168.")) 2_500 else 8_000
            conn.readTimeout = 70_000
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code == 202) {
                // 这一集正在服务端异步转码：记下 job，预取线程可以轮询等待
                val text = runCatching {
                    val raw202 = conn.inputStream
                    val dec = if ((conn.contentEncoding ?: "").contains("gzip", true)) {
                        GZIPInputStream(raw202)
                    } else {
                        raw202
                    }
                    dec.bufferedReader().use { it.readText() }
                }.getOrDefault("")
                val jobId = runCatching {
                    JSONObject(text).optJSONObject("data")
                        ?.optJSONObject("job")?.optString("id")
                }.getOrNull()
                val vid = runCatching { JSONObject(body).optString("vid") }.getOrDefault("")
                if (!jobId.isNullOrEmpty()) pendingJobs[vid] = jobId
                lastPlayError = "转码中"
                return@runCatching null
            }
            if (code !in 200..299) {
                lastPlayError = "HTTP $code"
                return@runCatching null
            }
            val raw = conn.inputStream
            // 服务器统一 gzip：要了 gzip 就必须解压，否则 JSON 解析必然失败
            val decoded = if ((conn.contentEncoding ?: "").contains("gzip", true)) {
                GZIPInputStream(raw)
            } else {
                raw
            }
            JSONObject(decoded.bufferedReader().use { it.readText() }).optJSONObject("data")
        } finally {
            conn.disconnect()
        }
    }.onFailure { lastPlayError = it.message?.take(80) }.getOrNull()

    /** 服务器代取播放地址（服务器签名 + 固定设备身份）。 */
    private fun playFromServer(vid: String, want: Int = 0, priority: Boolean = false): PlayInfo? {
        val target = if (want > 0) want else App.state.maxHeight
        val data = playInfoData(vid, "${target}p", priority) ?: run {
            Log.d("PadPlayer", "playinfo miss want=${target}p")
            return null
        }
        val url = data.optString("url")
        if (!url.startsWith("http")) return null
        val spade = data.optString("spade_a")
        val height = data.optInt("height").takeIf { h -> h > 0 } ?: 720
        Log.d("PadPlayer", "playinfo ok ${data.optString("definition")} want=${target}p")
        return PlayInfo(
            url = url,
            backupUrl = data.optString("backup"),
            key = spade.takeIf { s -> s.isNotEmpty() }
                ?.let { s -> runCatching { MediaCrypto.deriveKey(s) }.getOrNull() },
            definition = data.optString("definition").ifEmpty { "${height}p" },
            height = height,
            duration = 0,
            size = data.optLong("size"),
        )
    }

    // ---------------- JSON → 卡片 ----------------

    /** 从列表 JSON 里猜标签：category_schema 的前几项 name。 */
    fun parseTags(schema: String?): List<String> = runCatching {
        val arr = JSONArray(schema.orEmpty())
        (0 until minOf(arr.length(), 4)).mapNotNull {
            arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotEmpty() }
        }
    }.getOrDefault(emptyList())

    /** 列表里的一个 book 节点 → 卡片。字段名与上游保持一致。 */
    /**
     * video_data 条目 → 卡片。字段带三层兜底：本条 → video_detail → 空串。
     * 没有 series_id 或标题的直接丢掉（首页见过空壳节点）。
     */
    private fun reasonRoot(v: JSONObject): JSONObject? {
        val raw = v.opt("recommend_reason_list")
        return when (raw) {
            is JSONObject -> raw
            is String -> if (raw.trimStart().startsWith("{")) {
                runCatching { JSONObject(raw) }.getOrNull()
            } else {
                null
            }
            else -> null
        }
    }

    private fun reasonFromTags(arr: JSONArray?): String {
        if (arr == null) return ""
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val reason = o.optString("recommend_reason").trim()
            if (reason.isNotEmpty()) return reason
        }
        return ""
    }

    private fun recommendationBadge(v: JSONObject): String {
        val root = reasonRoot(v)
        return root?.optJSONObject("tag_info")?.optString("text")?.trim().orEmpty()
    }

    private fun recommendationReason(v: JSONObject): String {
        val root = reasonRoot(v)
        root?.let {
            reasonFromTags(it.optJSONArray("rec_tags")).takeIf(String::isNotEmpty)?.let { text -> return text }
            it.optString("recommend_reason").trim().takeIf(String::isNotEmpty)?.let { text -> return text }
        }
        reasonFromTags(v.optJSONArray("rec_tags")).takeIf(String::isNotEmpty)?.let { return it }
        return v.optString("recommend_reason").trim()
    }

    fun toCard(v: JSONObject): SeriesCard? {
        val vd = v.optJSONObject("video_detail")
        val id = v.optString("series_id").ifEmpty { vd?.optString("series_id") ?: "" }
        if (id.isEmpty()) return null
        var title = v.optString("title")
        if (title.isEmpty()) title = vd?.optString("series_title") ?: ""
        if (title.isEmpty()) title = v.optString("series_title")
        if (title.isEmpty()) return null
        val cover = v.optString("cover").ifEmpty { vd?.optString("series_cover") ?: "" }
        val epCnt = v.optString("episode_cnt").toIntOrNull()
            ?: vd?.optString("episode_cnt")?.toIntOrNull() ?: 0
        val score = v.optString("score").ifEmpty { vd?.optString("score") ?: "" }
        // 热度：卡片统一显示「🔥 4389万」这种纯数字，不带「播放 / 人在追」字样。
        // 之前直接把 rec_text 的「共377万人在看」当播放量，所以有的卡有字、有的没有，
        // 而且文案五花八门。数值按可靠度取：
        //   video_detail.series_play_cnt → 顶层 series_play_cnt → play_cnt → 文案里抠。
        // 热度：卡片统一显示红果「热度值」。
        // 注意 play_cnt 是「播放次数」，不是热度——详情页「4993万热度」= hot_score，
        // 卡片原来显示的 786万 = play_cnt，两个是不同指标（用户实测发现对不上）。
        // 热度在列表数据里就有，取值优先级：
        //   ① video_detail.hot_score（详情形态，数值最准）
        //   ② rec_text 文本（搜索接口："4993万热度"）
        //   ③ sub_title_list 里 data_type=27（找剧 landpage："1857万"）
        //   ④ 实在没有热度才退回播放次数（老行为，避免卡片没数字）
        val hotNum = sequenceOf(
            vd?.optLong("hot_score") ?: 0L,
            v.optLong("hot_score"),
        ).firstOrNull { it > 0 } ?: 0L
        val playCnt = sequenceOf(
            vd?.optLong("series_play_cnt") ?: 0L,
            v.optLong("series_play_cnt"),
            v.optString("play_cnt").toLongOrNull() ?: 0L,
        ).firstOrNull { it > 0 } ?: 0L
        // 卡片上的数字只显示**热度**，拿不到热度就空着。
        // 不能再退回播放次数顶替：实测《无限回档48小时极限成神》热度 4416万、
        // 播放次数只有 353万，用播放次数顶上就会出现「卡片 353万 / 详情 4416万」，
        // 用户看到的就是数据错乱。宁可这张卡片没有数字，也不给错的数字。
        val recRaw = v.optString("rec_text").trim()
        val playText = when {
            // hot_score 才是详情/官网那个「热度值」；rec_text 往往是旧的运营文案
            // （实测同剧详情 4659万、卡片 392万），所以热度优先，文案只做兜底
            hotNum > 0 -> formatCount(hotNum.toString())
            recRaw.isNotEmpty() && !recRaw.startsWith("{") -> recRaw
            else -> extractCount(v.optString("rec_text")).ifEmpty { subTitleHeat(v) }
        }
        val statusText = recommendationBadge(v).ifEmpty {
            v.optString("series_status").takeIf { it.isNotEmpty() && it != "0" }
        }
        val contentType = v.optInt("content_type", vd?.optInt("content_type", 1004) ?: 1004)
        val vid = sequenceOf(
            v.optString("vid"),
            v.optString("first_vid"),
            vd?.optString("vid") ?: "",
        ).firstOrNull { it.isNotEmpty() } ?: ""
        val tags = mutableListOf<String>()
        v.optJSONArray("rec_tags")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i)
                if (o == null) {
                    // 纯字符串节点直接当标签（跳过 JSON 串）
                    a.optString(i).takeIf { it.isNotEmpty() && !it.startsWith("{") }?.let(tags::add)
                    continue
                }
                val text = o.optString("text")
                val content = o.optString("content")
                // 只有带 text 的才是标签；content 那种是推荐语（「共377万人在看」），
                // 热度已经由 series_play_cnt 算好，这里直接跳过
                if (text.isNotEmpty()) tags.add(text)
            }
        }
        if (tags.isEmpty()) {
            val schema = v.optString("category_schema").ifEmpty { vd?.optString("category_schema") ?: "" }
            tags.addAll(parseTags(schema).take(4))
        }
        val recText = v.optString("rec_text").ifEmpty { null }
            ?: v.optJSONObject("rec_text_item")?.optString("text")?.ifEmpty { null }
        val updateText = sequenceOf(
            vd?.optString("episode_right_text") ?: "",
            v.optString("episode_right_text"),
        ).firstOrNull { it.isNotBlank() }?.trim()
        val reasonText = recommendationReason(v).ifEmpty { null }
        return SeriesCard(
            seriesId = id,
            vid = vid,
            title = title,
            cover = imgProxy(cover),
            episodeCount = epCnt,
            score = score,
            playText = playText,
            tags = tags,
            contentType = contentType,
            statusText = statusText,
            recText = recText,
            desc = vd?.optString("series_intro")?.ifBlank { null }
                ?: v.optString("video_desc").ifBlank { null },
            upcoming = v.optBoolean("is_upcoming", false),
            reserved = v.optBoolean("is_reserved", false),
            reasonText = reasonText,
            updateText = updateText,
        )
    }

    /** 从存档 JSON（我们自己的缓存格式）还原卡片。 */
    fun seriesCardFromStored(o: JSONObject): SeriesCard? {
        val id = o.optString("seriesId")
        if (id.isEmpty()) return null
        val tags = mutableListOf<String>()
        o.optJSONArray("tags")?.let { a ->
            for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotEmpty() }?.let(tags::add)
        }
        return SeriesCard(
            seriesId = id,
            vid = o.optString("vid"),
            title = o.optString("title"),
            cover = imgProxy(o.optString("cover")),
            episodeCount = o.optInt("episodeCount"),
            score = o.optString("score"),
            playText = o.optString("playText"),
            tags = tags,
            contentType = o.optInt("contentType", 1004),
        )
    }

    // ---------------- 详情 ----------------

    /**
     * 拉一部剧的完整信息（含全部分集），写进内存缓存。
     *
     * 正确的接口是 POST /novel/player/video_detail/v1/（biz_param body），
     * 不是 GET multi_video/detail——那条路径上游已经 404 了。
     * 服务器代签优先；但上游对服务器身份会回 101000「pack ret empty」，
     * 这时退回设备自己签名直发（旧版一直这么干，所以一直能用）。
     */
    fun fetchSeriesData(seriesId: String): JSONObject? {
        val bodyObj = JSONObject()
            .put(
                "biz_param",
                JSONObject()
                    .put("caller_scene", "single_col")
                    .put("detail_page_version", 1)
                    .put("disable_digg_stat", false)
                    .put("disable_video_relate_book", false)
                    .put("from_video_id", "")
                    .put("need_all_video_definition", false)
                    .put("need_mp4_align", false)
                    .put("screen_width_px", "1078")
                    .put("source", 4)
                    .put("use_os_player", false)
                    .put("use_server_dns", false)
                    .put("video_id_type", 1),
            )
            .put("series_id", seriesId)
        val body = bodyObj.toString()
        // 给签名服务的 body 必须是 JSON 对象（不是转义字符串）：
        // 签名按 body 的规范序列化计算，形式不一致上游就软拒（code=0 但 video_list 被清空）
        val payload = JSONObject()
            .put("origin", LAND_ORIGIN)
            .put("path", DETAIL_PATH)
            .put("query", JSONArray())
            .put("body", bodyObj)

        fun extract(text: String?, step: String): JSONObject? {
            val root = runCatching { JSONObject(text ?: return null) }.getOrNull() ?: return null
            val data = root.optJSONObject("data")
            val vd0 = data?.optJSONObject("video_data")
            val vd = vd0 ?: return null
            if (vd.length() == 0) return null
            // 退化数据不算成功：签名/身份不对时上游会回 code=0 但把 video_list 清空。
            // 这时必须落到下一档（设备直发），否则详情页永远只有标题没有分集。
            // 键存在但为空数组也算退化数据（上游风控时 code=0 + 空 list），不能落缓存
            val vl = vd.opt("video_list")
            if (vl == null) return null
            if (vl is org.json.JSONArray && vl.length() == 0) return null
            if (!vd.has("series_id")) vd.put("series_id", seriesId)
            DetailCache.put(vd)
            freshDetailAt[vd.optString("series_id").ifEmpty { seriesId }] = System.currentTimeMillis()
            return vd
        }

        // 1) 代签 + 客户端直发（原版同款：带 x-argus/x-gorgon 等签名头，上游才回完整数据）
        signEndpoint(LAND_ORIGIN, DETAIL_PATH, JSONArray(), body)?.let { (url, headers) ->
            runCatching { extract(requestWithHeaders(url, body, headers), "dev") }
                .onFailure { Log.d("PadPlayer", "detail-sign 失败: ${it.message}") }
                .getOrNull()
        }?.let { return it }
        // 2) 服务器代取兜底（可能降级：video_list 为空则 extract 会判失败）
        return extract(viaServer(payload, refresh = true), "srv")
    }

    /** heic 图片(安卓设备 heif 解码残缺)走服务器转码代理转 webp 再加载；非 heic 原样返回。 */
    fun imgProxy(url: String): String {
        val fast = ImageUrl.fast(url)
        if (fast != url) return fast
        if (url.isBlank() || !url.contains(".heic", ignoreCase = true)) return url
        val b = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(url.toByteArray(Charsets.UTF_8))
        val base = serverBases().firstOrNull()?.trimEnd('/') ?: "https://dl.fabao.xin:44468"
        return "$base/api/img?u=$b"
    }

    /** 只记录本轮 fetchSeriesData 真正成功取回的时间，用来复用“当前活跃会话刚拿到”的详情。 */
    private val freshDetailAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 页面展示用：每次直拉最新详情并刷新缓存；失败返回 null，不回退旧详情。 */
    fun fetchSeriesDetailFresh(seriesId: String): SeriesDetail? {
        if (seriesId.isBlank()) return null
        val raw = fetchSeriesData(seriesId) ?: return null
        val id = raw.optString("series_id").ifEmpty { seriesId }
        return DetailCache.get(id)
    }

    /**
     * 当前活跃会话复用入口：仅当同一部剧在 maxAgeMs 内刚由本次 fresh fetch 成功取到，
     * 才复用刚更新的内存详情；否则现场重拉。它不是跨页面/几小时旧缓存。
     */
    fun ensureDetailCurrent(seriesId: String, maxAgeMs: Long = 15_000L): SeriesDetail? {
        if (seriesId.isBlank()) return null
        val at = freshDetailAt[seriesId] ?: 0L
        val age = System.currentTimeMillis() - at
        if (maxAgeMs > 0L && at > 0L && age in 0..maxAgeMs) {
            DetailCache.get(seriesId)?.let { return it }
        }
        return fetchSeriesDetailFresh(seriesId)
    }

    // ---------------- 首页 / 列表（按原工程逐句还原） ----------------

    /**
     * 首页首屏：走 bookmall/tab/v，把 tab_item 里的卡片全收出来。
     * 拿不到 cell/plan 时用 TAB_IDS 的兜底值（老 cell 还在服务）。
     */
    /** 兼容旧调用；列表业务缓存已经全部删除，调用它不会再失效任何内容。 */
    @Suppress("UNUSED_PARAMETER")
    fun clearListCache() = Unit

    fun firstPage(tabType: String, refresh: Boolean = true, deepen: Boolean = true): FeedPage {
        val qs = baseQuery() +
            "&auth_aweme=true&auth_backward=true&bottom_tab_type=7&client_req_type=4" +
            "&device_level=3&disable_digg_stat=false&has_video_cache=false" +
            "&is_horizontal_screen=false&landing_bottom_tab_type=7&last_tab_index=0" +
            "&last_tab_type=0&offset=0&req_rank_category_id=0&screen_width_px=1078" +
            "&tab_index=0&tab_type=$tabType&video_type_preferences_str=[]"
        val fresh = fetchFreshText("$HOST/reading/bookapi/bookmall/tab/v?$qs", refresh)
            ?: return FeedPage()
        val text = fresh.text
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            ?: return FeedPage()
        val tabItem = data.optJSONArray("tab_item") ?: return FeedPage()

        val cards = LinkedHashMap<String, SeriesCard>()
        var shelves: List<FeedShelf> = emptyList()
        var chosenTabTitle = ""
        var sessionId = ""
        var cellId = ""
        var planId = ""
        var nextOffset = 0
        var hasMore = false
        // 找不到对应 tab 时退而求其次：两轮循环，第二轮不筛 tab_type
        for (round in 0 until 2) {
            for (i in 0 until tabItem.length()) {
                val item = tabItem.optJSONObject(i) ?: continue
                if (round == 0 && item.optString("tab_type") != tabType) continue
                val cellData = item.optJSONArray("cell_data")
                val parsedShelves = collectFeedShelves(cellData, item.optString("title"))
                if (parsedShelves.isNotEmpty()) {
                    shelves = parsedShelves
                    parsedShelves.forEach { shelf ->
                        shelf.cards.forEach { card -> cards.putIfAbsent(card.seriesId, card) }
                    }
                } else {
                    collectCards(cellData, cards)
                }
                if (cards.isNotEmpty()) {
                    if (chosenTabTitle.isEmpty()) chosenTabTitle = item.optString("title")
                    if (sessionId.isEmpty()) sessionId = item.optString("session_id")
                    if (cellId.isEmpty()) cellId = firstCellId(item.optJSONArray("cell_data"))
                    if (planId.isEmpty()) planId = item.optString("bookstore_id")
                    nextOffset = maxOf(nextOffset, item.optInt("next_offset", 0))
                    hasMore = hasMore || item.optBoolean("has_more", false)
                }
            }
            if (cards.isNotEmpty()) break
        }
        if (shelves.isEmpty() && cards.isNotEmpty()) {
            shelves = listOf(
                FeedShelf(
                    title = chosenTabTitle.ifBlank { "本次推荐" },
                    cards = cards.values.toList(),
                ),
            )
        }
        // 兜底 cell：tab 接口什么都没给时，用写死的老 cell 再试一次
        val fallback = TAB_IDS[tabType]
        if (fallback != null) {
            if (cellId.isEmpty() || cellId == "0") cellId = fallback.first
            if (planId.isEmpty() || planId == "0") planId = fallback.second
        }
        if (nextOffset == 0) nextOffset = cards.size
        var page = FeedPage(
            cards = cards.values.toList(),
            sessionId = sessionId,
            nextOffset = nextOffset,
            hasMore = hasMore || (sessionId.isNotEmpty() && cellId.isNotEmpty()),
            cellId = cellId,
            planId = planId,
            shelves = shelves,
            dataAgeSec = fresh.ageSec,
        )
        // tab/v 的 offset=0 只回「今日精选」那 3 张，真正的海报墙在第一页 cell/change 里。
        // deepen=true（默认）就地补到 12 张（6 列×2 行）一次画满；首页首屏传 false：
        // 先把 tab/v 主内容显示出来，补页交给页面在后台按同一规则追加（最终集合/顺序一致）。
        if (deepen) {
            var round = 0
            while (page.cards.size < 12 && page.hasMore && page.cellId.isNotEmpty() && round < 3) {
                val next = runCatching {
                    feedNext(
                        tabType = tabType,
                        cellId = page.cellId,
                        planId = page.planId,
                        sessionId = page.sessionId,
                        offset = page.nextOffset,
                        seen = page.cards.map { it.seriesId },
                        refresh = true,
                    )
                }.getOrNull() ?: break
                val merged = LinkedHashMap<String, SeriesCard>()
                page.cards.forEach { merged[it.seriesId] = it }
                next.cards.forEach { merged.putIfAbsent(it.seriesId, it) }
                if (merged.size <= page.cards.size) break
                page = page.copy(
                    cards = merged.values.toList(),
                    nextOffset = next.nextOffset,
                    hasMore = next.hasMore,
                    sessionId = next.sessionId.ifEmpty { page.sessionId },
                    dataAgeSec = maxOf(page.dataAgeSec, next.dataAgeSec),
                )
                round++
            }
        }
        return page
    }

    /** tab 接口拿不到时的兜底 cell/plan（老 cell 仍在服务）。 */
    private val TAB_IDS = mapOf(
        "16" to ("7294257141911650341" to "7294257258253254693"),
        "36" to ("7597343008509411390" to "7597343072904560702"),
        "39" to ("7650476176527343678" to "7650476689721409598"),
    )

    fun feedNext(
        tabType: String,
        cellId: String,
        planId: String,
        sessionId: String,
        offset: Int,
        seen: Collection<String>,
        refresh: Boolean = true,
        cancelChecker: (() -> Boolean)? = null,
    ): FeedPage = cellChange(
        "/reading/bookapi/bookmall/cell/change/v",
        linkedMapOf(
            "cell_id" to cellId,
            "plan_id" to planId,
            "tab_type" to tabType,
            "session_id" to sessionId,
            "offset" to offset.toString(),
            "filter_ids" to seen.take(60).joinToString(","),
        ),
        refresh = refresh,
        cancelChecker = cancelChecker,
    )

    /**
     * 官方刷剧：cell/change/v 按 cell_id 拉一格；带 filter_ids + rec_filter_info_list 续推。
     * 解析 cell_view.cell_data[] → video_data[].video_detail → SeriesCard；收集 filter、rec_filter_info。
     */
    fun feedCell(
        cellId: String,
        filterIds: List<String> = emptyList(),
        recFilterInfo: List<JSONObject> = emptyList(),
        refresh: Boolean = true,
    ): FeedCellPage {
        if (cellId.isEmpty()) return FeedCellPage(filterIds = filterIds, recFilterInfo = recFilterInfo, hasMore = false)
        val params = linkedMapOf(
            "cell_id" to cellId, "change_type" to "0", "limit" to "0", "tag_id" to "0",
            "inner_category_id" to "0", "total_chapter_num" to "0", "video_tab_cold_start" to "0",
            "client_template" to "7", "sub_genre" to "0", "related_book_id" to "0", "inner_algo" to "0",
        )
        var qs = baseQuery() + params.entries.joinToString("") { "&${it.key}=${it.value}" }
        if (filterIds.isNotEmpty()) {
            qs += "&filter_ids=" + java.net.URLEncoder.encode(filterIds.joinToString(","), "UTF-8")
        }
        if (recFilterInfo.isNotEmpty()) {
            val arr = JSONArray()
            recFilterInfo.forEach { arr.put(it) }
            qs += "&rec_filter_info_list=" + java.net.URLEncoder.encode(arr.toString(), "UTF-8")
        }
        val path = "/reading/bookapi/bookmall/cell/change/v"
        val fresh = fetchFreshText("$HOST$path?$qs", refresh)
            ?: return FeedCellPage(filterIds = filterIds, recFilterInfo = recFilterInfo, hasMore = false)
        val text = fresh.text
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            ?: return FeedCellPage(filterIds = filterIds, recFilterInfo = recFilterInfo, hasMore = false)
        val cards = LinkedHashMap<String, SeriesCard>()
        val outFilter = LinkedHashSet<String>(filterIds)
        val outRec = ArrayList<JSONObject>(recFilterInfo)
        val cellData = data.optJSONObject("cell_view")?.optJSONArray("cell_data")
            ?: data.optJSONArray("cell_data")
        val cells = ArrayList<JSONObject>()
        if (cellData != null) for (i in 0 until cellData.length()) cellData.optJSONObject(i)?.let { cells.add(it) }
        if (cells.isEmpty()) {
            val view = data.optJSONObject("cell_view")
            if (view != null && view.has("video_data")) cells.add(view) else if (data.has("video_data")) cells.add(data)
        }
        for (cell in cells) {
            val vdArr = cell.optJSONArray("video_data")
            if (vdArr != null && vdArr.length() > 0) {
                for (i in 0 until vdArr.length()) {
                    val vo = vdArr.optJSONObject(i) ?: continue
                    val c = toCard(vo) ?: continue // 跳过 pugc/无 series 卡
                    if (c.seriesId.isEmpty()) continue
                    cards.putIfAbsent(c.seriesId, c)
                }
            }
            val extra = cell.optJSONObject("cell_extra_data")
            if (extra != null) {
                when (val rec = extra.opt("rec_filter_info")) {
                    is JSONObject -> outRec.add(rec)
                    is JSONArray -> for (i in 0 until rec.length()) rec.optJSONObject(i)?.let { outRec.add(it) }
                    is String -> if (rec.isNotBlank()) runCatching { JSONObject(rec) }.getOrNull()?.let { outRec.add(it) }
                }
                extra.optJSONObject("filter_id_map")?.let { fm ->
                    fm.keys().forEach { k -> fm.optString(k).takeIf { it.isNotEmpty() }?.let { outFilter.add(it) } }
                }
                extra.optString("rec_group_id").takeIf { it.isNotEmpty() }?.let { outFilter.add(it) }
            }
            cell.optJSONObject("filter_id_map")?.let { fm ->
                fm.keys().forEach { k -> fm.optString(k).takeIf { it.isNotEmpty() }?.let { outFilter.add(it) } }
            }
            cell.optString("rec_group_id").takeIf { it.isNotEmpty() }?.let { outFilter.add(it) }
        }
        return FeedCellPage(
            cards = cards.values.toList(),
            filterIds = outFilter.toList(),
            recFilterInfo = outRec,
            hasMore = data.optBoolean("has_more", true) && cards.isNotEmpty(),
        )
    }

    /**
     * 官方刷剧·offset 续推通道（PC 已验证：rec 通道客户端发不到→12s 超时；offset 通道 1.5s 出卡）。
     * 用内置 cell/plan(TAB_IDS) + feedNext；不再另建线程做假超时，由调用方在 IO 协程控制预算。
     */
    fun feedOffsetPage(
        tabType: String,
        sessionId: String = "",
        offset: Int = 0,
        seen: Collection<String> = emptyList(),
        refresh: Boolean = true,
    ): FeedPage {
        val ids = TAB_IDS[tabType]
            ?: return FeedPage(sessionId = sessionId, nextOffset = offset, hasMore = false)
        return runCatching {
            feedNext(tabType, ids.first, ids.second, sessionId, offset, seen, refresh)
        }.getOrNull() ?: FeedPage(
            sessionId = sessionId, nextOffset = offset, hasMore = true,
            cellId = ids.first, planId = ids.second,
        )
    }

    private fun firstCellId(arr: JSONArray?): String {
        if (arr == null) return ""
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("cell_id_str").ifEmpty { o.optString("cell_id") }
            if (id.isNotEmpty() && id != "0") return id
        }
        return ""
    }

    /** cell/change 的原始返回（排行榜的 selector 也要用）。 */
    private fun cellChangeRaw(path: String, params: Map<String, String>): JSONObject? {
        val qs = baseQuery() + params.entries
            .filter { it.key != "filter_ids" || it.value.isNotEmpty() }
            .joinToString("") { "&${it.key}=${it.value}" }
        val text = runCatching { get("$HOST$path?$qs") }.getOrNull() ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /**
     * cell/change 翻页。offset=0 时是「换一批」语义，服务端行为不同，
     * 通过 unlimited_selector_change_type 区分。
     */
    private fun cellChange(
        path: String,
        params: LinkedHashMap<String, String>,
        allowEmptySession: Boolean = false,
        refresh: Boolean = true,
        cancelChecker: (() -> Boolean)? = null,
    ): FeedPage {
        val sessionIdIn = params["session_id"] ?: ""
        val qs = baseQuery() + params.entries
            .filter { it.key != "filter_ids" || it.value.isNotEmpty() }
            .joinToString("") { "&${it.key}=${it.value}" } +
            "&cell_sub_id=0&client_template=7&is_horizontal_screen=false&limit=0" +
            "&need_personal_recommend=1&screen_width_px=1078&genre=0&genre_type=0" +
            "&unlimited_selector_change_type=" + if (params["offset"] == "0") "2" else "1"
        val fresh = fetchFreshText("$HOST$path?$qs", refresh, cancelChecker)
            ?: return FeedPage(sessionId = sessionIdIn)
        val text = fresh.text
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            ?: return FeedPage(sessionId = sessionIdIn)
        val cards = LinkedHashMap<String, SeriesCard>()
        val view = data.optJSONObject("cell_view")
        collectCards(view?.optJSONArray("cell_data") ?: data.optJSONArray("cell_data"), cards)
        if (cards.isEmpty()) {
            // cell/change/v1 的 cell_view 本身就是卡片容器：video_data 直接挂在上面，
            // 没有 cell_data 子数组（新剧页就是这个结构）
            val direct = org.json.JSONArray()
            if (view != null && view.has("video_data")) direct.put(view)
            else if (data.has("video_data")) direct.put(data)
            if (direct.length() > 0) collectCards(direct, cards)
        }
        var session = data.optString("session_id").ifEmpty { sessionIdIn }
        return FeedPage(
            cards = cards.values.toList(),
            sessionId = session,
            nextOffset = data.optInt("next_offset", cards.size),
            hasMore = data.optBoolean("has_more", false) || (allowEmptySession && cards.isEmpty()),
            cellId = params["cell_id"] ?: "",
            planId = params["plan_id"] ?: "",
            dataAgeSec = fresh.ageSec,
        )
    }

    /** 递归收 cell_data 里的所有 book 节点，按 seriesId 去重。 */
    /**
     * 从「共377万人在看」「4389万播放」「4250310」这类文案里抠出热度数字（万/亿）。
     *
     * 拿不到数字就返回空串——宁可不显示，也不把「人在追」这种运营文案当热度。
     */
    /**
     * sub_title_list（找剧 landpage）里 data_type=27 的那条就是红果热度值，如 "1857万"。
     * recommend_reason_list 是同一份内容的 JSON 字符串形态，一起兜底。
     */
    private fun subTitleHeat(v: JSONObject): String {
        val arr = v.optJSONArray("sub_title_list") ?: run {
            val raw = v.optString("recommend_reason_list")
            if (raw.startsWith("{")) {
                runCatching { JSONObject(raw).optJSONArray("sub_title_list") }.getOrNull()
            } else null
        } ?: return ""
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optInt("data_type") == 27) {
                val c = o.optString("content")
                // 内容一般是"1857万"；过一遍 extractCount，万一带"热度"字样也能抠出来
                return extractCount(c).ifEmpty { c }
            }
        }
        return ""
    }

    private fun extractCount(raw: String): String {
        if (raw.isBlank()) return ""
        val s = if (raw.startsWith("{")) {
            runCatching { JSONObject(raw).optString("content") }.getOrDefault("")
        } else {
            raw
        }
        if (s.isBlank()) return ""
        s.trim().toLongOrNull()?.let { if (it > 0) return formatCount(it.toString()) }
        Regex("(\\d+(?:\\.\\d+)?)\\s*(亿|万)").find(s)?.let { m ->
            return "${m.groupValues[1]}${m.groupValues[2]}"
        }
        return ""
    }

    private fun cellTitle(o: JSONObject): String =
        sequenceOf(
            o.optString("cell_name"),
            o.optString("cell_title"),
            o.optString("title"),
            o.optString("name"),
        ).map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("{") }
            .orEmpty()

    private fun collectFeedShelves(arr: JSONArray?, fallbackTitle: String): List<FeedShelf> {
        if (arr == null) return emptyList()
        val out = mutableListOf<FeedShelf>()
        for (i in 0 until arr.length()) {
            val cell = arr.optJSONObject(i) ?: continue
            val nested = cell.optJSONArray("cell_data")
            val title = cellTitle(cell)
            if (title.isEmpty() && nested != null) {
                val children = collectFeedShelves(nested, fallbackTitle)
                if (children.isNotEmpty()) {
                    out.addAll(children)
                    continue
                }
            }
            val local = LinkedHashMap<String, SeriesCard>()
            collectCards(cell as Any, local)
            if (local.isNotEmpty()) {
                out.add(FeedShelf(title.ifBlank { fallbackTitle.ifBlank { "本次推荐" } }, local.values.toList()))
            }
        }
        return out
    }

    private fun collectCards(arr: JSONArray?, out: LinkedHashMap<String, SeriesCard>) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            collectCards(o as Any, out)
        }
    }

    private fun collectCards(node: Any?, out: LinkedHashMap<String, SeriesCard>) {
        when (node) {
            is JSONObject -> {
                // 推荐流的卡片在 video_data 里（每格一集：series_id/vid/cover/video_detail）
                val videos = node.optJSONArray("video_data")
                if (videos != null) {
                    for (i in 0 until videos.length()) {
                        val vo = videos.optJSONObject(i) ?: continue
                        val c = toCard(vo) ?: continue
                        if (c.seriesId.isNotEmpty()) out.putIfAbsent(c.seriesId, c)
                    }
                }
                // 老结构兜底：book_data（bookmall 老 cell 用）
                val book = node.optJSONArray("book_data")
                if (book != null) {
                    for (i in 0 until book.length()) {
                        val b = book.optJSONObject(i) ?: continue
                        val c = toCard(b) ?: continue
                        if (c.seriesId.isNotEmpty()) out.putIfAbsent(c.seriesId, c)
                    }
                }
                // 只深入容器节点；不要递归 video_detail / book_data 里嵌套的几百集 video_list，
                // 之前全键递归导致每张卡的分集表都被遍历一遍（电视 CPU 卡顿主因之一）。
                node.keys().forEach { k ->
                    if (k != "video_data" && k != "book_data" && k != "video_detail" && k != "video_list") {
                        collectCards(node.opt(k), out)
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collectCards(node.opt(i), out)
        }
    }

    /** 旧签名版：给云端书架 / 预约 / 追更用（输出 List、跨层去重）。 */
    private fun collectCards(node: Any?, out: MutableList<SeriesCard>, seen: MutableSet<String>) {
        when (node) {
            is JSONObject -> {
                val videos = node.optJSONArray("video_data")
                if (videos != null) {
                    for (i in 0 until videos.length()) {
                        val vo = videos.optJSONObject(i) ?: continue
                        val c = toCard(vo) ?: continue
                        if (seen.add(c.seriesId)) out.add(c)
                    }
                }
                val book = node.optJSONArray("book_data")
                if (book != null) {
                    for (i in 0 until book.length()) {
                        val b = book.optJSONObject(i) ?: continue
                        val c = toCard(b) ?: continue
                        if (seen.add(c.seriesId)) out.add(c)
                    }
                }
                node.keys().forEach { k -> collectCards(node.opt(k), out, seen) }
            }
            is JSONArray -> for (i in 0 until node.length()) collectCards(node.opt(i), out, seen)
        }
    }

    // ---------------- 找剧 / 搜索 / 排行榜 / 新剧 ----------------

    private val SELECT_KEYS = listOf(
        "category_dim_epoch", "category_dim_role", "category_dim_theme",
        "duration", "gender", "genre", "online_time", "sort", "creation_status",
    )

    private fun emptySelect(): JSONObject {
        val o = JSONObject()
        SELECT_KEYS.filter { it != "creation_status" }.forEach { o.put(it, JSONArray()) }
        return o
    }

    /**
     * landpage：番茄「找剧」的核心接口，body 决定要筛选面板还是内容列表。
     * 优先本机/设备签名直发，失败再服务器 relay 现取。
     */
    private fun landpage(body: JSONObject): JSONObject? {
        // 展示列表必须现拉：先走本地/设备签名直发，失败才允许服务器 relay 兜底；
        // 旧顺序是先读 relay 缓存，容易把旧筛选结果直接画到找剧页。
        directSignedPost(LAND_PATH, body)?.let { return it }
        val payload = JSONObject()
            .put("origin", LAND_ORIGIN)
            .put("path", LAND_PATH)
            .put("query", JSONArray())
            .put("body", body)
        viaServer(payload, refresh = true)?.let {
            return runCatching { JSONObject(it) }.getOrNull()
        }
        return null
    }

    /** 本机签名直发：先用设备本地签名（省一次网络代签往返），失败再退服务器代签。 */
    private fun directSignedPost(path: String, body: JSONObject): JSONObject? = runCatching {
        val rawBody = body.toString()
        LocalSign.sign(LAND_ORIGIN, path, JSONArray(), rawBody)?.let { (url, headers) ->
            val text = requestWithHeaders(url, rawBody, headers, client = freshDirectHttpClient)
            val obj = runCatching { JSONObject(text) }.getOrNull()
            if (obj != null && obj.optInt("code", -1) == 0) return obj
        }
        // 必须走 signEndpoint：签名地址留空（公开版）时要回落到内置本地签名。
        // 以前这里直接拼 "$signUrl/sign"，空地址会变成 "/sign" 非法 URL，
        // 结果 landpage 全挂——找剧筛选面板只剩体裁、列表永远是 0 条。
        val (url, headers) = signEndpoint(LAND_ORIGIN, path, JSONArray(), rawBody)
            ?: return null
        val text = requestWithHeaders(
            url = url,
            body = rawBody,
            headers = headers,
            client = freshDirectHttpClient,
        )
        JSONObject(text)
    }.getOrNull()

    private fun itemsOf(row: JSONObject?): List<FilterItem> {
        val arr = row?.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<FilterItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("selector_item_id")
            val name = o.optString("show_name")
            if (id.isNotEmpty() && name.isNotEmpty()) out.add(FilterItem(id, name))
        }
        return out
    }

    /**
     * 找剧筛选面板。两套分类体系，id 不能混用（实测）：
     * - 真人剧走 landpage 通用面板（selector_rows），悬疑/宫斗…的 id 内容接口认；
     * - 漫剧(comic_series)/AI剧(ai_series) 的主题/设定/背景藏在各自频道首页
     *   tab 数据（tab_type=32）的 cell_selector.inner_rows 里（频道页顶部筛选器的数据源），
     *   必须用签名请求（query 只带 tab_index/tab_type/offset）取。
     * 拿错体系的 id 不会报错，只会静默返回空列表（或者一两条），看起来就像「筛选坏了」。
     */
    fun findRows(genreId: String): List<FilterRow> {
        val body = JSONObject()
            .put("need_selector_panel", false)
            .put("req_scene", "default")
            .put("req_type", "only_panel")
        if (genreId.isNotEmpty()) {
            body.put("select_items", JSONObject().put("genre", JSONArray().put(genreId)))
        }
        val rows = LinkedHashMap<String, JSONObject>()
        // 面板主接口与频道维度互不依赖：并发同时发，不再串行等两轮网络。
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val lpFuture = pool.submit(java.util.concurrent.Callable { landpage(body) })
        val dimsFuture = pool.submit(java.util.concurrent.Callable { genreDimensions(genreId) })
        val lp = runCatching { lpFuture.get(6, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
        pool.shutdown()
        Log.d("FindRows", "landpage=${lp != null}")
        lp?.optJSONObject("data")?.optJSONArray("selector_rows")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                rows[o.optString("type")] = o
            }
        }
        Log.d("FindRows", "panel rows=${rows.keys}")
        val dims = runCatching { dimsFuture.get(4, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull().orEmpty()
        Log.d("FindRows", "dims keys=${dims.keys}")
        val out = mutableListOf<FilterRow>()
        var genre = itemsOf(rows["genre"])
        if (genre.isEmpty()) {
            genre = listOf(
                FilterItem("short_play", "真人剧"),
                FilterItem("comic_series", "漫剧"),
                FilterItem("ai_series", "AI剧"),
            )
        }
        out.add(FilterRow("genre", "体裁", genre))
        // 体裁分类 id 两套体系不能混用（实测）：
        // - 真人剧：landpage 通用面板的 id 才是内容接口认的（悬疑 cate_5004 → 20 条），
        //   频道 tab38 的 inner_rows id（cate_165）只能查出 1 条，等于把筛选筛废了；
        // - 漫剧/AI剧：只有频道 tab32 的 id 能查出内容（剧情 cate_316 → 20 条），
        //   landpage 给的通用 id（cate_5030）一条都查不出。
        val comic = genreId == "comic_series" || genreId == "ai_series"
        for (pair in listOf(
            "category_dim_theme" to "主题",
            "category_dim_role" to "设定",
            "category_dim_epoch" to "背景",
        )) {
            val items = if (comic) dims[pair.first].orEmpty() else itemsOf(rows[pair.first])
            if (items.isNotEmpty()) out.add(FilterRow(pair.first, pair.second, items))
        }
        itemsOf(rows["sort"]).takeIf { it.isNotEmpty() }?.let {
            out.add(FilterRow("sort", "推荐", it))
        }
        itemsOf(rows["gender"]).takeIf { it.isNotEmpty() }?.let {
            out.add(FilterRow("gender", "受众", it))
        }
        out.add(
            FilterRow(
                "creation_status", "状态",
                listOf(
                    FilterItem("creation_status_0", "已完结"),
                    FilterItem("creation_status_1", "连载中"),
                ),
            )
        )
        itemsOf(rows["online_time"]).takeIf { it.isNotEmpty() }?.let {
            out.add(FilterRow("online_time", "时间", it))
        }
        return out
    }

    /**
     * 体裁专属分类：从对应频道首页 tab 数据的 cell_selector.inner_rows 解析。
     * row_name 含「主题/设定/背景」分别映射到三个维度 key。
     */
    private fun genreDimensions(genreId: String): Map<String, List<FilterItem>> {
        val tabType = if (genreId == "comic_series" || genreId == "ai_series") "32" else "38"
        val tabs = runCatching { tabItemsRaw(tabType) }.getOrDefault(JSONArray())
        for (i in 0 until tabs.length()) {
            val tab = tabs.optJSONObject(i) ?: continue
            if (tab.optString("tab_type") != tabType) continue
            // cell_data 可能嵌套（cell 里套 cell），递归找带 inner_rows 的 cell_selector
            val found = runCatching { findInnerRows(tab.optJSONArray("cell_data")) }.getOrNull()
            if (found != null) {
                val map = LinkedHashMap<String, List<FilterItem>>()
                for (j in 0 until found.length()) {
                    val row = found.optJSONObject(j) ?: continue
                    val name = row.optString("row_name")
                    val key = when {
                        name.contains("主题") -> "category_dim_theme"
                        name.contains("设定") -> "category_dim_role"
                        name.contains("背景") -> "category_dim_epoch"
                        else -> continue
                    }
                    val items = mutableListOf<FilterItem>()
                    val arr = row.optJSONArray("items") ?: continue
                    for (k in 0 until arr.length()) {
                        val it = arr.optJSONObject(k) ?: continue
                        val id = it.optString("selector_item_id")
                        val label = it.optString("show_name")
                        if (id.isNotEmpty() && label.isNotEmpty()) items.add(FilterItem(id, label))
                    }
                    if (items.isNotEmpty()) map[key] = items
                }
                if (map.isNotEmpty()) return map
            }
        }
        return emptyMap()
    }

    /** 递归找 cell_selector.inner_rows（cell 可能多层嵌套）。 */
    private fun findInnerRows(arr: org.json.JSONArray?): org.json.JSONArray? {
        if (arr == null) return null
        for (i in 0 until arr.length()) {
            val cell = arr.optJSONObject(i) ?: continue
            val sel = cell.optJSONObject("cell_selector")
            val inner = sel?.optJSONArray("inner_rows")
            if (inner != null && inner.length() > 0) return inner
            val nested = findInnerRows(cell.optJSONArray("cell_data"))
            if (nested != null) return nested
        }
        return null
    }

    /** 频道首页 tab 数据（签名请求，query 只带 tab_index/tab_type/offset，上游才认）。 */
    private fun tabItemsRaw(tabType: String): org.json.JSONArray {
        val query = JSONArray()
            .put(JSONArray().put("tab_index").put("0"))
            .put(JSONArray().put("tab_type").put(tabType))
            .put(JSONArray().put("offset").put("0"))
        val text = signedGet("/reading/bookapi/bookmall/tab/v", query) ?: return JSONArray()
        return runCatching {
            JSONObject(text).optJSONObject("data")?.optJSONArray("tab_item") ?: JSONArray()
        }.getOrDefault(JSONArray())
    }

    /** 找剧列表：按筛选条件拉一页。 */
    fun findList(selected: Map<String, String>, offset: Int, sessionId: String): FeedPage {
        var session = sessionId
        val body = JSONObject()
            .put("client_req_type", 3)
            .put("filter_ids", "")
            .put("limit", 20)
            .put("need_selector_panel", false)
            .put("offset", offset)
            .put("req_scene", "default")
            .put("req_type", "only_content")
        val select = emptySelect()
        selected.forEach { (k, v) ->
            if (SELECT_KEYS.contains(k) && k != "creation_status" && v.isNotEmpty()) {
                select.put(k, JSONArray().put(v))
            }
        }
        body.put("select_items", select).put("session_id", session)
        selected["creation_status"]?.takeIf { it.isNotEmpty() }?.let {
            body.put("creation_status", it)
        }
        val data = landpage(body)?.optJSONObject("data") ?: error("找剧列表没加载出来")
        val cards = LinkedHashMap<String, SeriesCard>()
        collectCards(data as Any, cards)
        data.optString("session_id").takeIf { it.isNotEmpty() }?.let { session = it }
        return FeedPage(
            cards = cards.values.toList(),
            sessionId = session,
            nextOffset = data.optInt("next_offset", offset + cards.size),
            hasMore = data.optBoolean("has_more", false),
        )
    }

    /** 搜索：先走带签名的 tab 搜索，空了再说。 */
    /**
     * 搜索联想（对齐 Windows：输入 2 字以上就出候选）。
     *
     * 接口是 `search/suggest/v`，查询词参数叫 **q**（不是 search/tab 的 query），
     * 响应在 `data.query_result_v2[].name`。
     */
    fun searchSuggest(q: String): List<String> {
        val arr = JSONArray()
            .put(JSONArray().put("q").put(q))
            .put(JSONArray().put("bookshelf_search_plan").put("4"))
            .put(JSONArray().put("bookstore_tab").put("16"))
            .put(JSONArray().put("count").put("0"))
            .put(JSONArray().put("need_personal_recommend").put("1"))
            .put(JSONArray().put("need_preload").put("true"))
            .put(JSONArray().put("search_source").put("1"))
            .put(JSONArray().put("tab_name").put("feed"))
        val text = runCatching { signedGet("/reading/bookapi/search/suggest/v", arr) }.getOrNull()
            ?: return emptyList()
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull() ?: return emptyList()
        val list = data.optJSONArray("query_result_v2") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val word = o.optString("name").ifEmpty { o.optString("keyword") }
            if (word.isNotBlank() && !out.contains(word)) out.add(word)
            if (out.size >= 8) break
        }
        return out
    }

    /**
     * 搜索结果一页（对齐 Windows 的 search_series）。
     *
     * 只认 `search_tabs[tab_type=11]`（综合）这一个 tab：它的 `data[].video_data[]`
     * 才是剧集卡片；分页字段也挂在 tab 上（has_more / next_offset / search_id），
     * 翻页时必须把上一页的 search_id 作为 `passback`+`search_id` 传回去，
     * 否则服务端给的是另一份结果集（表现为第二页重复第一页）。
     */
    fun searchPage(query: String, offset: Int = 0, searchId: String = "", tabType: String = "11"): FeedPage {
        val arr = JSONArray()
            .put(JSONArray().put("query").put(query))
            .put(JSONArray().put("tab_type").put(tabType))
            .put(JSONArray().put("count").put("100"))
            .put(JSONArray().put("offset").put(offset.toString()))
            .put(JSONArray().put("use_correct").put("true"))
            .put(JSONArray().put("bookshelf_search_plan").put("4"))
        if (offset > 0) {
            arr.put(JSONArray().put("passback").put(offset.toString()))
            arr.put(JSONArray().put("search_id").put(searchId))
        }
        val reqId = "${System.currentTimeMillis()}-${(100000..999999).random()}"
        val text = signedGet("/reading/bookapi/search/tab/v", arr, mapOf("x-reading-request" to reqId))
            ?: error("搜索接口无响应")
        val root = runCatching { JSONObject(text) }.getOrNull() ?: error("搜索接口返回格式异常")
        val cards = LinkedHashMap<String, SeriesCard>()

        val tabs = root.optJSONArray("search_tabs")
        var tab: JSONObject? = null
        if (tabs != null) {
            for (i in 0 until tabs.length()) {
                val t = tabs.optJSONObject(i) ?: continue
                if (t.optInt("tab_type") == 11) { tab = t; break }
            }
        }
        if (tab == null) {
            // 兜底：结构对不上时退回递归收集（老接口形态）
            collectSearchNodes(root, cards)
            return FeedPage(cards = cards.values.toList(), nextOffset = cards.size, hasMore = false)
        }

        val data = tab.optJSONArray("data") ?: JSONArray()
        for (i in 0 until data.length()) {
            val cell = data.optJSONObject(i) ?: continue
            val vd = cell.optJSONArray("video_data") ?: continue
            for (j in 0 until vd.length()) {
                val raw = vd.optJSONObject(j) ?: continue
                val card = cardFromSearch(raw) ?: continue
                cards.putIfAbsent(card.seriesId, card)
            }
        }
        return FeedPage(
            // 只用本次 search/tab 返回的 play_cnt，不再用 /api/heat 的旧快照覆盖。
            cards = cards.values.toList(),
            sessionId = tab.optString("search_id"),
            nextOffset = tab.optInt("next_offset", offset + cards.size),
            hasMore = tab.optBoolean("has_more", false),
        )
    }

    /** 搜索结果条目 → 卡片（字段名按实测：顶层 cover / episode_cnt / play_cnt / sub_title_list）。 */
    private fun cardFromSearch(raw: JSONObject): SeriesCard? {
        val id = raw.optString("series_id")
        val title = raw.optString("title").ifEmpty { raw.optString("series_title") }
        if (id.isEmpty() || title.isEmpty()) return null
        val pc = raw.optLong("play_cnt", 0L)
        val subs = mutableListOf<String>()
        raw.optJSONArray("sub_title_list")?.let { a ->
            for (k in 0 until a.length()) {
                a.optJSONObject(k)?.optString("content")?.takeIf { it.isNotBlank() }?.let(subs::add)
            }
        }
        return SeriesCard(
            seriesId = id,
            vid = raw.optString("vid"),
            title = title,
            cover = imgProxy(raw.optString("cover")),
            episodeCount = raw.optInt("episode_cnt", 0),
            score = raw.optString("score"),
            playText = if (pc > 0) formatCount(pc.toString()) else "",
            tags = parseTags(raw.optString("category_schema")).ifEmpty { subs.take(3) },
            contentType = raw.optInt("content_type", 1004),
            desc = raw.optString("video_desc").takeIf { it.isNotBlank() },
            upcoming = raw.optInt("episode_cnt", 0) <= 0,
        )
    }

    private fun collectSearchNodes(node: Any?, out: LinkedHashMap<String, SeriesCard>) {
        when (node) {
            is JSONObject -> {
                val id = node.optString("series_id")
                val title = node.optString("title")
                if (id.isNotEmpty() && title.isNotEmpty()) {
                    val vd = node.optJSONObject("video_detail")
                    // 字段名按搜索接口实测对齐：封面是顶层 cover（不是 thumb_url），
                    // 集数是 episode_cnt（不是 series_episode_count），否则卡片全是黑图 + 没集数
                    // show_play_cnt 在这个接口里可能是 "true"（布尔），不能直接当播放量；
                    // 只认 play_cnt 的数值，否则卡片上会出现「🔥 true」
                    val pcNum = node.optLong("play_cnt", 0L)
                    out[id] = SeriesCard(
                        seriesId = id,
                        vid = node.optString("vid").ifEmpty { vd?.optString("vid") ?: "" },
                        title = title,
                        cover = imgProxy(node.optString("cover").ifEmpty { vd?.optString("series_cover") ?: "" }),
                        episodeCount = node.optInt("episode_cnt", vd?.optInt("episode_cnt", 0) ?: 0),
                        score = node.optString("score"),
                        playText = if (pcNum > 0) formatCount(pcNum.toString()) else "",
                        tags = parseTags(node.optString("category_schema")),
                        contentType = node.optInt("content_type", 1004),
                    )
                }
                node.keys().forEach { k -> collectSearchNodes(node.opt(k), out) }
            }
            is JSONArray -> for (i in 0 until node.length()) collectSearchNodes(node.opt(i), out)
        }
    }

    /**
     * 排行榜一页。genre/sub 为空时是全站总榜。
     *
     * @param panel 筛选面板选中的 id（空 = 总榜）。
     * @param month 月榜的 id（`date_YYYYMM`，空 = 当前榜）。
     */
    fun rank(
        offset: Int,
        sessionId: String,
        genre: String,
        sub: String,
        panel: String = "",
        month: String = "",
    ): FeedPage {
        val params = linkedMapOf(
            "cell_id" to RANK_CELL,
            "tab_type" to "26",
            // 上游「全部」的 id 是 all。传 * 时多数子榜只回 0~2 条，
            // 必看/臻果/热搜/收藏 甚至整包只回选择器（界面就是「榜单加载失败」）。
            "selected_items" to (genre.takeIf { it.isNotEmpty() && it != "*" } ?: "all"),
            "sub_selected_items" to sub,
            "session_id" to sessionId,
            "offset" to offset.toString(),
        )
        // 两个都是「有才带」：空值不能被拼进 query，否则上游把空串当成一个非法选项，直接回空包
        if (panel.isNotEmpty()) params["panel_selected_items"] = panel
        if (month.isNotEmpty()) params["background_selected_items"] = month
        return cellChange("/reading/bookapi/bookmall/cell/change/v", params, refresh = true)
    }

    /**
     * 口碑榜：按评分 / 热度 / 追更排序。
     *
     * 数据来自服务器的剧库（28 万条，评分/热度/追更都是详情里的真实数字），
     * 不走站方榜单接口 —— 站方的榜是人工运营的推荐位，不是按数字排的。
     *
     * @param metric rating（评分）| hot（热度）| favs（追更）
     * @param genre  all | comic（漫剧）| human（真人剧）| ai（AI剧）
     */
    fun chart(metric: String, genre: String, limit: Int = 60): List<SeriesCard> {
        for (base0 in serverBases()) {
            val text = runCatching {
                val conn = URL(
                    base0.trimEnd('/') + "/api/chart?metric=" + metric + "&genre=" + genre + "&limit=" + limit,
                ).open()
                conn.connectTimeout = if (base0.contains("192.168.")) 2_500 else 8_000
                conn.readTimeout = 15_000
                conn.inputStream.bufferedReader().use { it.readText() }
            }.getOrNull()
            if (text.isNullOrEmpty()) continue
            val arr = runCatching { JSONObject(text).optJSONArray("items") }.getOrNull() ?: continue
            val out = mutableListOf<SeriesCard>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isEmpty()) continue
                val rating = o.optString("rating").toDoubleOrNull() ?: 0.0
                val hot = o.optString("hot").toLongOrNull() ?: 0L
                val favs = o.optString("favs").toLongOrNull() ?: 0L
                val play = o.optString("play").toLongOrNull() ?: 0L
                val rcount = o.optString("rcount").toLongOrNull() ?: 0L
                // 服务器给的是 JSON 数组；直接 optString 会拿到 "[\"玄幻\",\"3D\"]" 这种原文
                val tagList = o.optJSONArray("tags")?.let { arr ->
                    (0 until arr.length()).mapNotNull { k ->
                        arr.optString(k).takeIf { s -> s.isNotBlank() }
                    }
                }.orEmpty()
                out.add(
                    SeriesCard(
                        seriesId = id,
                        title = o.optString("name"),
                        cover = imgProxy(o.optString("cover")),
                        episodeCount = o.optString("ep").toIntOrNull() ?: 0,
                        // 评分榜才把评分放卡片上；其它榜放评分反而显得乱
                        score = if (metric == "rating" && rating > 0) {
                            if (rating % 1.0 == 0.0) rating.toInt().toString() else rating.toString()
                        } else {
                            ""
                        },
                        heat = if (hot > 0) formatCount(hot.toString()) else null,
                        tags = tagList.take(3),
                        recText = when (metric) {
                            "rating" -> null
                            "favs" -> if (favs > 0) "${formatCount(favs.toString())}人追更" else null
                            "play" -> if (play > 0) "${formatCount(play.toString())}次播放" else null
                            else -> if (hot > 0) "热度值${formatCount(hot.toString())}" else null
                        },
                    ),
                )
            }
            if (out.isNotEmpty()) return out
        }
        return emptyList()
    }

    /** 排行榜的榜单选择器（拿不到就用内置九榜）。 */
    fun rankSelectors(): List<RankTabsel> = listOf(
        RankTabsel(
            "all", "全部", listOf(
                RankSub("ranklist_hot_sc", "推荐榜"),
                RankSub("ranklist_hot_play_sc", "热播榜"),
                RankSub("ranklist_prestige", "臻果榜"),
                RankSub("ranklist_subscribe", "预约榜"),
                RankSub("ranklist_new_rank_sc", "新剧榜"),
                RankSub("ranklist_hot_search_sc", "热搜榜"),
                RankSub("ranklist_chase_update", "追更榜"),
                RankSub("ranklist_must_watch", "必看榜"),
                RankSub("ranklist_followed", "收藏榜"),
            ),
        ),
        RankTabsel(
            "human", "真人剧", listOf(
                RankSub("human_hot_sc", "推荐榜"),
                RankSub("human_hot_play", "热播榜"),
                RankSub("human_new_rank", "新剧榜"),
                RankSub("human_hot_search", "热搜榜"),
                RankSub("human_must_watch", "必看榜"),
                RankSub("human_followed", "收藏榜"),
            ),
        ),
        RankTabsel(
            "comic_series_rank", "漫剧", listOf(
                RankSub("comic_series_hot_rank", "推荐榜"),
                RankSub("comic_series_hot_play", "热播榜"),
                RankSub("comic_series_new_rank", "新剧榜"),
                RankSub("comic_series_hot_search", "热搜榜"),
            ),
        ),
        RankTabsel(
            "ai_playlet", "AI剧", listOf(
                RankSub("ai_playlet_hot_sc", "推荐榜"),
                RankSub("ai_playlet_hot_play", "热播榜"),
                RankSub("ai_playlet_new_rank", "新剧榜"),
                RankSub("ai_playlet_hot_search", "热搜榜"),
                RankSub("ai_playlet_must_watch", "必看榜"),
                RankSub("ai_playlet_followed", "收藏榜"),
            ),
        ),
        RankTabsel(
            "chart", "口碑榜", listOf(
                // 数据来自服务器自建的精选榜（chart.py）：只覆盖各分类榜单前几十名，
                // 但每个数字都是从详情接口取的真的——官方榜是运营排的，不是按数字算的。
                // 没有「评分榜」：平台只给约六分之一的剧打分（漫剧/AI剧 一部都没有），
                // 拼不成一个榜，留着只会让人以为在加载。
                RankSub("hot", "热度榜"),
                RankSub("favs", "追更榜"),
                RankSub("play", "播放榜"),
            ),
        ),
        RankTabsel(
            "ranklist_celebrity", "演员", listOf(
                RankSub("ranklist_series_actor", "剧星榜"),
                RankSub("ranklist_actor_fans", "星光榜"),
            ),
        ),
        RankTabsel(
            "series_album", "系列剧", listOf(
                RankSub("series_album_hot_sc", "推荐榜"),
                RankSub("series_album_new_rank", "新季榜"),
            ),
        ),
    )

    // ---------------- 排行榜菜单（服务器下发） ----------------

    /**
     * 榜单菜单：有哪些大类、每个大类下有哪些子榜、每个子榜能按什么筛、有没有月榜。
     *
     * 这些原本是写死在 [rankSelectors] 里的。写死有两个毛病：
     * ① 平台上新榜（比如节日榜）App 看不见，要改代码才跟得上；
     * ② 平台一旦改了某个榜的内部编号，这边就是「榜单加载失败」。
     * 服务器 `/api/rankmeta` 会把上游 cell_selector 摘出来（只留名字和 id，约 38KB），
     * 每次现拉；失败返回空，由页面显示错误/重试，绝不回退旧缓存或内置旧榜。
     */
    fun rankMeta(): List<RankTabsel> =
        runCatching { fetchRankMeta() }.getOrNull().orEmpty()

    private fun parseRankOptions(arr: JSONArray?): List<RankOption> {
        if (arr == null) return emptyList()
        val out = mutableListOf<RankOption>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            if (name.isEmpty()) continue
            out.add(RankOption(o.optString("id"), name))
        }
        return out
    }

    private fun fetchRankMeta(): List<RankTabsel>? {
        for (base in serverBases()) {
            if (Thread.currentThread().isInterrupted) return null
            val text = runCatching {
                requestOnce(
                    url = base.trimEnd('/') + "/api/rankmeta",
                    body = null,
                    ua = UA,
                    callTimeoutMs = FRESH_DIRECT_CALL_TIMEOUT_MS,
                )
            }.getOrNull()
            if (text.isNullOrEmpty()) continue
            val out = runCatching { parseRankMeta(text) }.getOrNull() ?: continue
            if (out.isNotEmpty()) {
                preferredBase = base
                return out
            }
        }
        return null
    }

    /** 解析 /api/rankmeta 返回的榜单菜单结构。 */
    private fun parseRankMeta(text: String): List<RankTabsel>? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val cats = root.optJSONArray("cats") ?: return null
        val out = mutableListOf<RankTabsel>()
        for (i in 0 until cats.length()) {
            val c = cats.optJSONObject(i) ?: continue
            val cid = c.optString("id")
            val cname = c.optString("name")
            if (cid.isEmpty() || cname.isEmpty()) continue
            val subsArr = c.optJSONArray("subs") ?: continue
            val subs = mutableListOf<RankSub>()
            for (j in 0 until subsArr.length()) {
                val s = subsArr.optJSONObject(j) ?: continue
                val sid = s.optString("id")
                val sname = s.optString("name")
                if (sid.isEmpty() || sname.isEmpty()) continue
                val panels = mutableListOf<RankPanel>()
                s.optJSONArray("panels")?.let { pa ->
                    for (k in 0 until pa.length()) {
                        val p = pa.optJSONObject(k) ?: continue
                        val items = parseRankOptions(p.optJSONArray("items"))
                        if (items.isNotEmpty()) {
                            panels.add(RankPanel(p.optString("key"), p.optString("name"), items))
                        }
                    }
                }
                subs.add(
                    RankSub(
                        id = sid,
                        label = sname,
                        desc = s.optString("desc"),
                        panels = panels,
                        months = parseRankOptions(s.optJSONArray("months")),
                    ),
                )
            }
            if (subs.isNotEmpty()) out.add(RankTabsel(cid, cname, subs))
        }
        return out
    }

    /**
     * 演员榜（剧星榜 / 星光榜）一页。
     *
     * 为什么单独一个方法：这个榜返回的是**人**，不是剧集 ——
     * 数据挂在 cell_data[].ugc_user_data[] 里，字段是 user_info.base_info
     * （user_name / user_avatar / user_id / actor_id_str）+ rec_text_item 的人气文案
     * + sub_title_list 的作品数。原来用解析 video_data 的那套去读，必然一条都拿不到，
     * 于是页面显示「榜单加载失败」。
     */
    fun rankActors(genre: String, sub: String, offset: Int = 0, sessionId: String = ""): List<RankPerson> {
        val qs = baseQuery() +
            "&cell_id=" + RANK_CELL +
            "&tab_type=26" +
            "&selected_items=" + (genre.takeIf { it.isNotEmpty() && it != "*" } ?: "all") +
            "&sub_selected_items=" + sub +
            "&session_id=" + sessionId +
            "&offset=" + offset +
            "&cell_sub_id=0&client_template=7&is_horizontal_screen=false&limit=0" +
            "&need_personal_recommend=1&screen_width_px=1078&genre=0&genre_type=0" +
            "&unlimited_selector_change_type=" + if (offset == 0) "2" else "1"
        val path = "/reading/bookapi/bookmall/cell/change/v?$qs"
        val text = fetchFreshText("$HOST$path", refresh = true)?.text ?: return emptyList()
        val cells = runCatching {
            JSONObject(text).optJSONObject("data")?.optJSONObject("cell_view")?.optJSONArray("cell_data")
        }.getOrNull() ?: return emptyList()
        val out = mutableListOf<RankPerson>()
        for (i in 0 until cells.length()) {
            val users = cells.optJSONObject(i)?.optJSONArray("ugc_user_data") ?: continue
            for (j in 0 until users.length()) {
                val u = users.optJSONObject(j) ?: continue
                val base = u.optJSONObject("user_info")?.optJSONObject("base_info") ?: continue
                // profile 接口只认 user_id：传 actor_id_str 会拿到默认昵称账号
                // （标题变成「用户76021193」），那样连按名字搜作品都搜不到。
                val userId = base.optString("user_id").ifEmpty { base.optString("actor_id_str") }
                val name = base.optString("user_name")
                if (userId.isEmpty() || name.isEmpty()) continue
                val details = mutableListOf<String>()
                u.optJSONArray("sub_title_list")?.let { sa ->
                    for (k in 0 until sa.length()) {
                        sa.optJSONObject(k)?.optString("content")?.takeIf { it.isNotBlank() }?.let { details.add(it) }
                    }
                }
                out.add(
                    RankPerson(
                        userId = userId,
                        name = name,
                        avatar = base.optString("user_avatar"),
                        score = u.optJSONObject("rec_text_item")?.optString("RecommendText").orEmpty(),
                        intro = u.optString("intro"),
                        details = details,
                    ),
                )
            }
        }
        return out
    }

    /** 新剧页：男女频两个 tab。
     *  翻页必须带 session_id：实测（2026-11-16）只传 offset=18 时上游原样返回第 1 页
     *  （17 张里 15 张重复），客户端去重后一张不剩，表现就是「下滑加载不出来」。 */
    fun newDrama(gender: Int, offset: Int, sessionId: String): FeedPage {
        val params = linkedMapOf(
            "cell_id" to NEW_CELL,
            "selected_items" to "firstonlinetime_new",
            "cell_gender" to gender.toString(),
            "change_type" to "1",
            "client_req_type" to "1",
            "limit" to "18",
            "need_personal_recommend" to "1",
            "offset" to offset.toString(),
        )
        if (sessionId.isNotEmpty()) params["session_id"] = sessionId
        return cellChange(
            "/reading/bookapi/bookmall/cell/change/v1/",
            params,
            allowEmptySession = true,
            refresh = true,
        )
    }

    // ---------------- 历史同步 ----------------

    private var lastHistSyncAt = 0L
    private val histSyncLock = Any()

    /** 拉取账号的刷剧屏蔽清单（跨设备同步用）。未登录返回空。 */
    fun feedBlockGet(): List<JSONObject> {
        if (!App.state.loggedIn) return emptyList()
        val key = historyKey() ?: return emptyList()
        for (base in serverBases()) {
            val t = runCatching { get("${base.trimEnd('/')}/api/feedblock?key=$key") }.getOrNull() ?: continue
            if (t.isEmpty()) continue
            val arr = runCatching { JSONObject(t).optJSONArray("items") }.getOrNull() ?: continue
            return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }
        return emptyList()
    }

    /** 上报刷剧屏蔽变更（add/remove/clear）到服务器，供其它设备同步。 */
    fun feedBlockPush(op: String, seriesId: String = "", title: String = "") {
        if (!App.state.loggedIn) return
        val key = historyKey() ?: return
        val body = JSONObject().put("op", op).put("seriesId", seriesId).put("title", title).toString()
        Thread {
            runCatching {
                for (base in serverBases()) {
                    val r = runCatching { requestOnce("${base.trimEnd('/')}/api/feedblock?key=$key", body, UA) }.getOrNull()
                    if (r != null) break
                }
            }
        }.apply { isDaemon = true; name = "hgtv-feedblock" }.start()
    }

    fun historyKey(): String? {
        if (!App.state.loggedIn) return null
        val uid = App.state.accountUid
        if (uid.isEmpty()) return null
        // 必须和原版同口径：sha256("hgtv-history-v2|" + uid)。
        // 只 hash uid 会得到另一个桶，读不到 Windows 版/原版同步上去的历史。
        return sha256Hex("hgtv-history-v2|$uid")
    }

    private fun sha256Hex(s: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /**
     * 官方观看历史（read_history/list）。
     * 这是**官方 App / Windows 版同一个数据源**：实测同一账号 1526 条，
     * 而自建桶只有 22 条。vid_index 是 0 基，转成我们的 1 基 episode。
     */
    fun officialHistory(maxPages: Int = 3): List<JSONObject> {
        if (!App.state.loggedIn) return emptyList()
        val out = mutableListOf<JSONObject>()
        var offset = 0
        repeat(maxPages) {
            val q = JSONArray()
                .put(JSONArray().put("book_type").put("2"))
                .put(JSONArray().put("full_field").put("false"))
                .put(JSONArray().put("is_first_load").put("true"))
                .put(JSONArray().put("last_min_read_timestamp_ms").put("0"))
                .put(JSONArray().put("limit").put("0"))
                .put(JSONArray().put("offset").put(offset.toString()))
                .put(JSONArray().put("query_soft_deleted").put("false"))
            val text = runCatching { signedGet("/reading/bookapi/read_history/list/v", q) }
                .getOrNull() ?: return out
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return out
            if (root.optInt("code", 0) != 0) return out
            val data = root.optJSONObject("data") ?: return out
            val list = data.optJSONArray("data_list") ?: return out
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val sid = o.optString("book_id_str").ifEmpty { o.optString("book_id") }
                val title = o.optString("book_name")
                if (sid.isEmpty() || title.isEmpty()) continue
                out.add(
                    JSONObject()
                        .put("seriesId", sid)
                        .put("title", title)
                        .put("cover", imgProxy(o.optString("thumb_url")))
                        .put("episode", o.optInt("vid_index", 0).coerceAtLeast(0) + 1)
                        .put("total", o.optInt("episode_cnt", 0))
                        // 云端带的「这一集看到第几秒」：跨端续播就靠它（安卓/Windows 共用）
                        .put("positionMs", o.optLong("current_play_position", 0L))
                        .put("at", o.optLong("read_timestamp_ms", 0L)),
                )
            }
            if (!data.optBoolean("has_more", false)) return out
            offset = data.optInt("next_offset", offset + 500)
        }
        return out
    }

    /**
     * 官方历史**分页增量**：按 offset/next_offset 逐页拉，**每拿到一页立刻** onPage(items, isLast)
     * 回调（不攒满再回调）。字段解析与 [officialHistory] **逐字一致**（seriesId/title/cover/
     * episode/total/positionMs/at），只是把"攒齐3页再返回"改成"一页一回调"，保证准确率相同。
     */
    fun officialHistoryIncremental(maxPages: Int = 3, onPage: (List<JSONObject>, Boolean) -> Unit) {
        if (!App.state.loggedIn) { onPage(emptyList(), true); return }
        var offset = 0
        repeat(maxPages) { p ->
            val q = JSONArray()
                .put(JSONArray().put("book_type").put("2"))
                .put(JSONArray().put("full_field").put("false"))
                .put(JSONArray().put("is_first_load").put("true"))
                .put(JSONArray().put("last_min_read_timestamp_ms").put("0"))
                .put(JSONArray().put("limit").put("0"))
                .put(JSONArray().put("offset").put(offset.toString()))
                .put(JSONArray().put("query_soft_deleted").put("false"))
            val text = runCatching { signedGet("/reading/bookapi/read_history/list/v", q) }.getOrNull()
            if (text == null) { if (p == 0) onPage(emptyList(), true); return }
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null || root.optInt("code", 0) != 0) { if (p == 0) onPage(emptyList(), true); return }
            val data = root.optJSONObject("data")
            if (data == null) { if (p == 0) onPage(emptyList(), true); return }
            val list = data.optJSONArray("data_list")
            val items = ArrayList<JSONObject>()
            if (list != null) for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val sid = o.optString("book_id_str").ifEmpty { o.optString("book_id") }
                val title = o.optString("book_name")
                if (sid.isEmpty() || title.isEmpty()) continue
                items.add(
                    JSONObject()
                        .put("seriesId", sid)
                        .put("title", title)
                        .put("cover", imgProxy(o.optString("thumb_url")))
                        .put("episode", o.optInt("vid_index", 0).coerceAtLeast(0) + 1)
                        .put("total", o.optInt("episode_cnt", 0))
                        .put("positionMs", o.optLong("current_play_position", 0L))
                        .put("at", o.optLong("read_timestamp_ms", 0L)),
                )
            }
            val hasMore = data.optBoolean("has_more", false)
            val isLast = !hasMore || p == maxPages - 1
            onPage(items, isLast)
            if (isLast) return
            offset = data.optInt("next_offset", offset + 500)
        }
    }

    /** 自建桶(/api/history) 拉取——与 [historySync] 里那段**完全同口径**（首 base 非空即返回）。 */
    fun historyLegacy(): List<JSONObject> {
        val key = historyKey() ?: return emptyList()
        val bases = serverBases().map { it.trimEnd('/') } + HISTORY_BASES
        for (base in bases.distinct()) {
            val url = "$base/api/history?key=$key"
            val remoteText = runCatching { get(url) }.getOrNull() ?: continue
            if (remoteText.isEmpty()) continue
            return runCatching {
                val arr = JSONObject(remoteText).optJSONArray("items") ?: JSONArray()
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            }.getOrDefault(emptyList())
        }
        return emptyList()
    }

    /**
     * 上报观看进度到官方（read_history/update + read_progress/upload）。
     * 这是「数据互通」的写方向：TV 上看到第几集、看到第几秒，
     * 手机上的官方 App / Windows 版侧栏历史都能看到。
     * vid_index 线上是 0 基，我们领域内是 1 基，发出前 -1。
     */
    fun reportProgress(seriesId: String, vid: String, episodeIndex: Int, positionMs: Long): Boolean {
        if (!App.state.loggedIn || vid.isEmpty() || seriesId.isEmpty()) return false
        val now = System.currentTimeMillis()
        fun idVal(s: String): Any = s.toLongOrNull() ?: s
        val wireIdx = (episodeIndex - 1).coerceAtLeast(0)
        val update = JSONObject().put(
            "update_datas",
            JSONArray().put(
                JSONObject()
                    .put("book_id", idVal(seriesId))
                    .put("book_type", 2)
                    .put("chapter_index", 0)
                    .put("current_play_position", positionMs)
                    .put("digged_count", 0)
                    .put("duration", 0)
                    .put("episode_cnt", 0)
                    .put("is_delete", false)
                    .put("is_interactive_game", false)
                    .put("is_listen_mode", false)
                    .put("is_multi_season", 0)
                    .put("meet_guide_comment_tag", false)
                    .put("origin_novel_book_id", 0)
                    .put("player_accumulate_total_time", positionMs)
                    .put("read_timestamp_ms", now)
                    .put("recent_reads", 0)
                    .put("retain_video_play_time", 0)
                    .put("season_index", 0)
                    .put("series_play_cnt", 0)
                    .put("tone_id", 0)
                    .put("update_timestamp_ms", now)
                    .put("use_soft_delete", false)
                    .put("user_digg", false)
                    .put("user_playlet_comment_flag", false)
                    .put("vid", idVal(vid))
                    .put("vid_index", wireIdx),
            ),
        )
        val t1 = runCatching { signedPost("/reading/bookapi/read_history/update/v", update.toString()) }
            .getOrNull() ?: return false
        val c1 = runCatching { JSONObject(t1).optInt("code", -1) }.getOrDefault(-1)
        if (c1 != 0) {
            Log.d("PadWrite", "reportProgress update code=$c1")
            return false
        }
        val upload = JSONObject().put(
            "books",
            JSONArray().put(
                JSONObject()
                    .put("book_id", seriesId)
                    .put("book_type", 2)
                    .put("channel_id", 0)
                    .put("check_timestamp", false)
                    .put("cur_channel_id", 0)
                    .put("current_play_time", positionMs)
                    .put("is_listen_mode", false)
                    .put("is_local_book", false)
                    .put("item_id", vid)
                    .put("listen_and_read", false)
                    .put("page_index", 0)
                    .put("page_progress_rate", 0)
                    .put("paragraph_offset", 0)
                    .put("player_cumulative_total_duration", positionMs)
                    .put("progress_type", 0)
                    .put("read_timestamp_ms", now)
                    .put("tone_id", 0)
                    .put("vid_index", wireIdx),
            ),
        )
        runCatching { signedPost("/reading/bookapi/read_progress/upload/v", upload.toString()) }
        return true
    }

    /**
     * 删除官方账号里的观看历史（read_history/update 的 is_delete）。
     *
     * 为什么必须删这份：历史页是「官方历史 + 自建桶」合并出来的，同步规则是两边合并。
     * 只删自建桶的话，下一次同步官方又把它返回，记录就"自己回来了"——
     * 用户看到的就是"删了没用/重装后又出现"。
     */
    fun deleteOfficialHistory(seriesIds: List<String>): Boolean {
        if (!App.state.loggedIn || seriesIds.isEmpty()) return false
        val now = System.currentTimeMillis()
        fun idVal(s: String): Any = s.toLongOrNull() ?: s
        val arr = JSONArray()
        seriesIds.forEach { sid ->
            arr.put(
                JSONObject()
                    .put("book_id", idVal(sid))
                    .put("book_type", 2)
                    .put("chapter_index", 0)
                    .put("is_delete", true)
                    .put("use_soft_delete", true)
                    .put("read_timestamp_ms", now)
                    .put("update_timestamp_ms", now)
                    .put("user_digg", false)
                    .put("vid_index", 0),
            )
        }
        val body = JSONObject().put("update_datas", arr).toString()
        val text = runCatching { signedPost("/reading/bookapi/read_history/update/v", body) }.getOrNull()
            ?: return false
        val code = runCatching { JSONObject(text).optInt("code", -1) }.getOrDefault(-1)
        Log.d("PadWrite", "deleteOfficial code=$code n=${seriesIds.size}")
        return code == 0
    }

    fun historySync(): Boolean {
        // 后台进度同步只需最近活跃的官方第 1 页（上游单页最小固定 ~494 条），
        // 没必要每次后台同步都连拉 3 页共 1500 条（解压 1.4MB JSON，触发长 GC 抢前台 CPU）。
        val official = runCatching { officialHistory(1) }.getOrDefault(emptyList())
        // 自建桶（原版 APK 走这个，作为补充与回写通道）
        var legacy: List<JSONObject> = emptyList()
        var writeUrl: String? = null
        val key = historyKey()
        if (key != null) {
            val bases = serverBases().map { it.trimEnd('/') } + HISTORY_BASES
            for (base in bases.distinct()) {
                val _hb = histVerCache
                val _u = "$base/api/history?key=$key&slim=1" + (if (_hb.isNotEmpty()) "&ver=" + _hb else "")
                val remoteText = runCatching { get(_u) }.getOrNull() ?: continue
                if (remoteText.isEmpty()) continue
                val _obj = runCatching { JSONObject(remoteText) }.getOrNull() ?: continue
                if (_obj.optBoolean("notModified", false)) {
                    histVerCache = _obj.optString("ver")
                    break
                }
                legacy = runCatching {
                    val arr = _obj.optJSONArray("items") ?: JSONArray()
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }.getOrDefault(emptyList())
                histVerCache = _obj.optString("ver")
                break
            }
        }
        if (official.isEmpty() && legacy.isEmpty()) {
            Log.d("PadWrite", "historySync: 官方与自建桶都为空/失败")
            return false
        }
        val merged = App.state.mergeHistory(official + legacy)
        Log.d("PadWrite", "historySync official=${official.size} legacy=${legacy.size} merged=${merged.size}")
        return true
    }

    /**
     * 删除云端历史（seriesIds 为空 = 清空全部）。
     * /api/history 的 POST 是合并语义，只删本地的话下次同步又会把云端记录合并回来，
     * 用户看到的就是「清空没用」。
     */
    private var histPostAt = 0L
    private var histVerCache: String = ""
    private var histPending: JSONObject? = null

    /** 2026-12-18 换账号后把「历史增量版本号」清掉，否则新账号第一次拉历史可能沿用旧账号的 ver。 */
    fun resetHistVerCache() {
        histVerCache = ""
        histPending = null
    }

    /** 增量上报一条观看历史：只发"哪部剧/第几集/第几秒"一条，去封面、light 不回全量。实时且省流量。 */
    fun historyPostOne(seriesId: String, title: String, episode: Int, total: Int, positionMs: Long) {
        if (!App.state.loggedIn || seriesId.isEmpty() || episode <= 0 || positionMs <= 0L) return
        val key = historyKey() ?: return
        histPending = JSONObject()
            .put("seriesId", seriesId)
            .put("title", title.take(120))
            .put("episode", episode)
            .put("total", total)
            .put("positionMs", positionMs)
            .put("at", System.currentTimeMillis())
        val now = System.currentTimeMillis()
        if (now - histPostAt < 5_000L) return
        histPostAt = now
        val row = histPending ?: return
        Thread {
            runCatching {
                val bases = serverBases().map { it.trimEnd('/') } + HISTORY_BASES
                val payload = JSONObject().put("items", JSONArray().put(row)).put("light", true).toString()
                for (base in bases.distinct()) {
                   val r = runCatching { requestOnce("$base/api/history?key=$key", payload, UA) }.getOrNull() ?: continue
                    runCatching { JSONObject(r) }.getOrNull()?.optString("ver")?.let { histVerCache = it }
                    break
                }
            }
        }.apply { isDaemon = true; name = "hgtv-hist-post" }.start()
    }

    fun historyDelete(seriesIds: List<String>): Boolean {
        val key = historyKey() ?: return false
        val body = JSONObject()
            .put("mode", "delete")
            .put("seriesIds", JSONArray(seriesIds))
            .toString()
        val bases = serverBases().map { it.trimEnd('/') } + HISTORY_BASES
        for (base in bases.distinct()) {
            val ok = runCatching {
                val resp = requestOnce("$base/api/history?key=$key", body, UA)
                // 服务端返回删除后的列表：要删的 id 都还在返回里说明没删掉，不能当成功
                val items = org.json.JSONObject(resp).optJSONArray("items")
                val left = (0 until (items?.length() ?: 0)).mapNotNull { items?.optJSONObject(it) }
                    .map { it.optString("seriesId") }.toSet()
                seriesIds.isEmpty() || seriesIds.none { it in left }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    /**
     * 一次性修复：把历史里 cover 为空的记录补齐。
     * 早期版本记录历史时 cover 写死空串，导致历史列表出现灰块。
     * 先查 DetailCache，没有再拉详情；4 路并发，最多修 40 条。
     */
    fun backfillHistoryCovers(): Int {
        val rows = App.state.history()
        // 先建 id→行 的 map：原来 filter 内嵌 first{} 是 O(n²)，1500 条历史时明显卡
        val byId = rows.associateBy { it.optString("seriesId") }
        val missing = rows.map { it.optString("seriesId") }
            .filter { id -> id.isNotEmpty() && byId[id]?.optString("cover").isNullOrEmpty() }
            .distinct()
            .take(10)
        if (missing.isEmpty()) return 0
        val covers = java.util.concurrent.ConcurrentHashMap<String, String>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val tasks = missing.map { id ->
                java.util.concurrent.Callable {
                    runCatching { fetchSeriesDetailFresh(id)?.cover }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { covers[id] = it }
                }
            }
            runCatching { pool.invokeAll(tasks, 30, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        var fixed = 0
        covers.forEach { (id, cover) ->
            App.state.updateHistoryCover(id, cover)
            fixed++
        }
        if (fixed > 0) {
            Log.d("PadWrite", "backfillHistoryCovers fixed=$fixed")
            runCatching { historySync() }
        }
        return fixed
    }

    fun historySyncAsync(onDone: (() -> Unit)? = null, force: Boolean = false) {
        if (!App.state.loggedIn) return
        val now = System.currentTimeMillis()
        synchronized(histSyncLock) {
            if (!force && now - lastHistSyncAt < 10_000) {
                onDone?.invoke()
                return
            }
            lastHistSyncAt = now
        }
        Thread {
            runCatching { historySync() }
            onDone?.invoke()
        }.apply { isDaemon = true; name = "hgtv-history" }.start()
    }

    /**
     * 云端书架（收藏跟着账号走）。
     * 先一次请求官方书架拿 ID，再按 40 个一批走服务器批量卡片接口拿标题/封面/集数；
     * 只对批量接口没返回有效标题的极少数 ID 补拉详情，避免逐个拉详情导致超时/空列表。
     */
    fun cloudShelf(onBatch: ((List<SeriesCard>) -> Unit)? = null): List<SeriesCard> {
        val pairs = cloudShelfPairs()
        if (pairs.isEmpty()) return emptyList()
        val ids = pairs.map { it.first }.distinct()
        val batch = java.util.concurrent.ConcurrentHashMap<String, SeriesCard>()
        // 多批并发拉服务器批量卡片（局域网 192.168.1.54 优先），每拿到一批立刻回调上屏。
        val chunks = ids.chunked(60)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(4, chunks.size.coerceAtLeast(1)))
        val lock = Any()
        try {
            val futures = chunks.map { chunk ->
                pool.submit {
                    runCatching {
                        val enc = java.net.URLEncoder.encode(chunk.joinToString(","), "UTF-8")
                        for (base in serverBases()) {
                            if (Thread.currentThread().isInterrupted) return@runCatching
                            val url = base.trimEnd('/') + "/api/shelf-cards?ids=" + enc
                            val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection)
                            val text = try {
                                conn.connectTimeout = if (base.contains("192.168.")) 600 else 2500
                                conn.readTimeout = if (base.contains("192.168.")) 3500 else 6000
                                if (conn.responseCode != 200) continue
                                conn.inputStream.bufferedReader().use { it.readText() }
                            } finally {
                                conn.disconnect()
                            }
                            if (text.isEmpty()) continue
                            val items = runCatching { JSONObject(text).optJSONArray("items") }.getOrNull() ?: continue
                            val newCards = ArrayList<SeriesCard>()
                            synchronized(lock) {
                                for (i in 0 until items.length()) {
                                    val o = items.optJSONObject(i) ?: continue
                                    val sid = o.optString("seriesId").ifEmpty { o.optString("series_id") }
                                    val title = o.optString("title")
                                    if (sid.isNotEmpty() && title.isNotEmpty() && batch[sid] == null) {
                                        val c = SeriesCard(
                                            seriesId = sid,
                                            title = title,
                                            cover = imgProxy(o.optString("cover")),
                                            episodeCount = o.optInt("total", 0),
                                            playText = o.optString("playText"),
                                        )
                                        batch[sid] = c
                                        newCards.add(c)
                                    }
                                }
                            }
                            if (newCards.isNotEmpty() && onBatch != null) onBatch(newCards)
                            if (batch.size >= ids.size) break
                        }
                    }
                }
            }
            futures.forEach { runCatching { it.get(7, java.util.concurrent.TimeUnit.SECONDS) } }
        } finally {
            pool.shutdownNow()
        }
        onBatch?.let { cb ->
            val ordered = pairs.mapNotNull { (id, _) -> batch[id] }
            if (ordered.isNotEmpty()) cb(ordered)
        }
        // 批量接口已经明确查过但没给标题的 ID，基本都是上游已下架剧（101001）；
        // 不再逐个去拉详情干等 3 秒，只在「批量接口整体连不上」导致一张都没拿到时才走详情兜底。
        val missingIds = if (batch.isEmpty()) ids.filter { batch[it] == null } else emptyList()
        if (missingIds.isNotEmpty()) {
            val detailPool = java.util.concurrent.Executors.newFixedThreadPool(minOf(4, missingIds.size))
            try {
                // 缺失条目后台并行补，但最多等 3 秒：上游已下架/查无此剧的不再阻塞页面“刷新中”状态
                val futs = missingIds.map { id ->
                    detailPool.submit {
                        runCatching { fetchSeriesData(id) }.getOrNull()?.let { vd ->
                            val t = vd.optString("series_title").ifEmpty { vd.optString("title") }
                            if (t.isNotEmpty()) {
                                val c = SeriesCard(
                                    seriesId = id,
                                    title = t,
                                    cover = imgProxy(vd.optString("series_cover").ifEmpty { vd.optString("cover") }),
                                    episodeCount = vd.optInt("episode_cnt", 0),
                                )
                                batch[id] = c
                                if (onBatch != null) onBatch(listOf(c))
                            }
                        }
                    }
                }
                val deadline = System.currentTimeMillis() + 3000L
                futs.forEach { f ->
                    val left = deadline - System.currentTimeMillis()
                    if (left > 0) runCatching { f.get(left, java.util.concurrent.TimeUnit.MILLISECONDS) }
                }
            } finally {
                detailPool.shutdownNow()
            }
        }
        val result = pairs.mapNotNull { (id, _) -> batch[id] }
        onBatch?.invoke(result)
        return result
    }

    /** 收藏 ID 按收藏时间倒序；用于收藏页逐批拉本次最新详情。 */
    fun cloudShelfIds(): List<String> = cloudShelfPairs().map { it.first }.distinct()

    private fun cloudShelfPairs(): List<Pair<String, Long>> {
        if (!App.state.loggedIn) error("未同步账号")
        val uid = App.state.accountUid.ifEmpty { error("账号信息缺少 user_id") }
        val query = JSONArray().put(JSONArray().put("target_user_id").put(uid))
        // 原版这里是 GET（signedRequest(url, headers, null)）。
        // 之前误用 POST + 空 body，上游直接回空 → 收藏/点赞列表永远是 0。
        val text = signedGet("/reading/bookapi/bookshelf/video/list/v", query)
            ?: error("书架接口无响应")
        val root = runCatching { JSONObject(text) }.getOrNull() ?: error("书架接口返回格式异常")
        val code = root.optInt("code", 0)
        if (code != 0) {
            val msg = root.optString("message").ifEmpty { code.toString() }
            Log.d("PadWrite", "cloudShelf code=$code msg=$msg")
            error("书架接口返回：$msg（登录态可能已过期）")
        }
        val arr = root.optJSONObject("data")?.optJSONArray("video_shelf_info")
            ?: return emptyList()

        // 书架只回 {series_id, collect_time}，标题封面要靠本次批量/详情补。
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("series_id")
            if (id.isEmpty()) return@mapNotNull null
            var t = o.optLong("collect_time", 0L)
            if (t in 1..1_000_000_000_000L) t *= 1000
            id to t
        }.sortedByDescending { it.second }
    }

    /**
     * 只取收藏的 seriesId 集合（不补详情，一次请求）；失败返回 null，调用方可保留
     * “未知”状态，不能把接口失败误判成“没有收藏”。
     * 详情接口没有 is_collected 字段，换设备后收藏按钮会是空的，
     * 用它校正按钮状态，成本只有一次书架查询。
     */
    fun shelfIdsOrNull(): Set<String>? {
        if (!App.state.loggedIn) return emptySet()
        val uid = App.state.accountUid.ifEmpty { return null }
        val query = JSONArray().put(JSONArray().put("target_user_id").put(uid))
        val text = runCatching { signedGet("/reading/bookapi/bookshelf/video/list/v", query) }
            .getOrNull() ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optInt("code", 0) != 0) return null
        val arr = root.optJSONObject("data")?.optJSONArray("video_shelf_info") ?: return null
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.optString("series_id")?.takeIf { it.isNotEmpty() }?.let(out::add)
        }
        return out
    }

    /** 兼容旧调用；失败语义不明确，新展示代码请用 shelfIdsOrNull()。 */
    fun shelfIds(): Set<String> = shelfIdsOrNull() ?: emptySet()

    /**
     * 只取预约的 seriesId 集合；任一页面失败返回 null，不能把“拉取失败”显示成
     * “未预约”。两页都成功才返回集合。
     */
    fun reserveIdsOrNull(): Set<String>? {
        if (!App.state.loggedIn) return emptySet()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val pendingTask = pool.submit(java.util.concurrent.Callable { fetchReserveIdsPage("false") })
        val onlineTask = pool.submit(java.util.concurrent.Callable { fetchReserveIdsPage("true") })
        val deadlineNanos = System.nanoTime() + 10_000_000_000L
        fun take(task: java.util.concurrent.Future<Set<String>?>): Set<String>? {
            val leftMs = ((deadlineNanos - System.nanoTime()).coerceAtLeast(1L)) / 1_000_000L
            return task.get(leftMs, TimeUnit.MILLISECONDS)
        }
        return try {
            val pending = take(pendingTask) ?: return null
            val online = take(onlineTask) ?: return null
            LinkedHashSet<String>().apply {
                addAll(pending)
                addAll(online)
            }
        } catch (_: InterruptedException) {
            pendingTask.cancel(true)
            onlineTask.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (_: java.util.concurrent.TimeoutException) {
            pendingTask.cancel(true)
            onlineTask.cancel(true)
            null
        } catch (_: java.util.concurrent.ExecutionException) {
            pendingTask.cancel(true)
            onlineTask.cancel(true)
            null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun fetchReserveIdsPage(online: String): Set<String>? {
        val query = JSONArray()
            .put(JSONArray().put("is_online").put(online))
            .put(JSONArray().put("limit").put("50"))
            .put(JSONArray().put("offset").put("0"))
            .put(JSONArray().put("subscribe_offset").put("0"))
            .put(JSONArray().put("subscribe_order_type").put("0"))
            .put(JSONArray().put("swipe_type").put("0"))
            .put(JSONArray().put("tab_type").put("13"))
            .put(JSONArray().put("need_calendar_schema").put("false"))
        val text = runCatching { signedGet("/reading/user/subscribe/list/v1/", query) }
            .getOrNull() ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val items = root.optJSONObject("data")?.optJSONArray("subscribe_items") ?: return null
        val out = LinkedHashSet<String>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val sid = o.optJSONObject("subscribe_data")?.optString("series_id").orEmpty()
                .ifEmpty { o.optString("item_id") }
            if (sid.isNotEmpty()) out.add(sid)
        }
        return out
    }

    /** 兼容旧调用；失败语义不明确，新展示代码请用 reserveIdsOrNull()。 */
    fun reserveIds(): Set<String> = reserveIdsOrNull() ?: emptySet()

    /** 详情 → 网格卡片（原版 cardFromDetail）。 */
    fun cardOfDetail(d: SeriesDetail): SeriesCard = SeriesCard(
        seriesId = d.seriesId,
        vid = d.episodes.firstOrNull()?.vid.orEmpty(),
        title = d.title,
        cover = imgProxy(d.cover),
        episodeCount = if (d.episodeCount > 0) d.episodeCount else d.episodes.size,
        // 卡片那个位置显示的是**热度**，不能塞播放次数（收藏/点赞页就是从这里来的）
        playText = d.hotScore.toLongOrNull()?.takeIf { it > 0 }
            ?.let { formatCount(it.toString()) }.orEmpty(),
        tags = d.tags,
        contentType = d.contentType,
        statusText = d.status.ifBlank { null },
    )

    // ---------------- 预约 / 追更 ----------------

    /**
     * 预约 / 取消预约。端点是 uncover_subscribe（旧包写成了 plan/reserve/v，
     * 路径错 → 预约根本没写进云端，预约页自然是空的——这就是那个老 bug）。
     * 必须带登录 cookie；op_type 1 预约 / 2 取消。
     */
    /**
     * 已预约的 series_id 集合（服务端为准）。
     *
     * 详情页相关推荐里每张「待上线」卡都要知道自己是「预约 / 已预约」，
     * 这个状态只有服务端有（换设备也在），所以每次拉 subscribe/list 全量对号，
     * 屏幕显示不能沿用上一分钟的旧状态。
     */
    /** 预约状态变化回调：APP 层用它清自己的 UI 级状态。 */
    var onReserveChanged: (() -> Unit)? = null

    /** 预约状态同样属于屏幕上的业务内容：每次向账号现拉，不再复用 60 秒内存快照。 */
    fun reservedIds(): Set<String> = reserveIdsOrNull() ?: emptySet()

    fun invalidateReserve() {
        // 列表缓存已删除；保留回调通知 APP 层清自己的界面状态。
        runCatching { onReserveChanged?.invoke() }
    }

    fun reserveToggle(seriesId: String, on: Boolean): Boolean {
        if (!App.state.loggedIn) return false
        val itemId = seriesId.toLongOrNull() ?: return false
        val body = JSONObject()
            .put("item_id", itemId)
            .put("item_type", 1)
            .put("op_type", if (on) 1 else 2)
            .put(
                "shark_param",
                JSONObject()
                    .put("enter_from", "BulletActivity")
                    .put("page_list", "MainFragmentActivity,BulletActivity")
                    .put("previous_page", "MainFragmentActivity"),
            )
            .put("wish_list_all_del", 0)
            .toString()
        val ok = writeOk(signedPost("/reading/bookapi/search/uncover_subscribe/v", body))
        // 列表接口按账号聚合，写完必须让缓存失效，否则卡片状态还是旧的
        invalidateReserve()
        if (!ok) return false
        // **写后强制重拉校验**：uncover_subscribe 对错 id 也会回 code=0 但静默不写（"假预约"）。
        // 绝不只凭 code0 当成功——重拉一次账号真实预约 id 集合，确认「on 时在 / off 时不在」。
        val ids = reserveIdsOrNull() ?: return false
        return if (on) seriesId in ids else seriesId !in ids
    }

    /**
     * 收藏（追剧）写入云端。bookshelf/video/update/v，对象是 series_id
     * （body 字段名叫 book_id）；video_shelf_operate_type 0 收 / 1 取。
     */
    fun collectSeries(seriesId: String, on: Boolean): Boolean {
        if (!App.state.loggedIn) return false
        val body = JSONObject()
            .put("is_cancelled", false)
            .put(
                "shark_extra",
                JSONObject()
                    .put("enter_from", "MainFragmentActivity")
                    .put("inactive_type", "0")
                    .put("is_active_behavior", "true")
                    .put("page_list", "MainFragmentActivity")
                    .put("previous_page", ""),
            )
            .put(
                "update_bookshelf_video_list",
                JSONArray().put(
                    JSONObject()
                        .put("book_id", seriesId)
                        .put("book_type", 2)
                        .put("modify_time", System.currentTimeMillis())
                        .put("video_shelf_operate_type", if (on) 0 else 1),
                ),
            )
            .toString()
        return writeOk(signedPost("/reading/bookapi/bookshelf/video/update/v", body))
    }

    /**
     * 点赞 / 取消点赞一集。do_action：object_type=6（视频）、
     * action_type 3 赞 / 4 取消；business_param.video_id 填的是剧 id
     * （官方体字段名与语义不符，照抄）。
     */

    /**
     * 预约列表。原版走 subscribe/list/v1，is_online 分别取 false/true 各拉一次
     * （未上线 / 已上线两组），条目在 data.subscribe_items[].subscribe_data 里，
     * 是自带 title/cover/score/play_cnt/episode_cnt 的扁平卡片，不需要二次请求。
     * 之前用的是 plan/v + is_online/limit/offset —— 上游直接回 100103（参数无效），列表永远空。
     */
    fun reserveList(): List<SeriesCard> {
        if (!App.state.loggedIn) return emptyList()
        // 两页并发、共享一个总预算；失败或超时抛错给 UI 重试，不能把部分结果/空列表伪装成功。
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val pendingTask = pool.submit(java.util.concurrent.Callable { fetchReservePage("false") })
        val onlineTask = pool.submit(java.util.concurrent.Callable { fetchReservePage("true") })
        val deadlineNanos = System.nanoTime() + 10_000_000_000L
        fun take(task: java.util.concurrent.Future<List<SeriesCard>?>): List<SeriesCard> {
            val leftMs = ((deadlineNanos - System.nanoTime()).coerceAtLeast(1L)) / 1_000_000L
            return task.get(leftMs, TimeUnit.MILLISECONDS)
                ?: throw IOException("预约列表没加载出来")
        }
        try {
            val pending = take(pendingTask)
            val online = take(onlineTask)
            val out = LinkedHashMap<String, SeriesCard>()
            pending.forEach { out.putIfAbsent(it.seriesId, it) } // 待上线
            online.forEach { out.putIfAbsent(it.seriesId, it) }  // 已上线
            // 只用本次列表返回的 play_cnt/集数/封面，不再用旧热度快照覆盖。
            return out.values.toList()
        } catch (e: InterruptedException) {
            pendingTask.cancel(true)
            onlineTask.cancel(true)
            Thread.currentThread().interrupt()
            throw IOException("预约列表已取消", e)
        } catch (e: java.util.concurrent.TimeoutException) {
            pendingTask.cancel(true)
            onlineTask.cancel(true)
            throw IOException("预约列表加载超时", e)
        } catch (e: ExecutionException) {
            pendingTask.cancel(true)
            onlineTask.cancel(true)
            val cause = e.cause
            if (cause is IOException) throw cause
            throw IOException("预约列表没加载出来", cause)
        } finally {
            pool.shutdownNow()
        }
    }

    /** 拉一轮预约订阅（is_online=false 待上线 / true 已上线），自带分组标记。 */
    private fun fetchReservePage(online: String): List<SeriesCard>? {
        val query = JSONArray()
            .put(JSONArray().put("is_online").put(online))
            .put(JSONArray().put("limit").put("50"))
            .put(JSONArray().put("offset").put("0"))
            .put(JSONArray().put("subscribe_offset").put("0"))
            .put(JSONArray().put("subscribe_order_type").put("0"))
            .put(JSONArray().put("swipe_type").put("0"))
            .put(JSONArray().put("tab_type").put("13"))
            .put(JSONArray().put("need_calendar_schema").put("false"))
        val text = runCatching { signedGet("/reading/user/subscribe/list/v1/", query) }
            .getOrNull() ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val items = root.optJSONObject("data")?.optJSONArray("subscribe_items") ?: return null
        val out = ArrayList<SeriesCard>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            // 订阅列表两套 schema：今天那批是 subscribe_data.*，其它情况直接平铺在条目上
            val sd = o.optJSONObject("subscribe_data") ?: o
            val card = toFlatCard(sd) ?: continue
            // is_online=false 那轮拉到的就是「待上线」，用 upcoming 区分分组
            out.add(card.copy(upcoming = online == "false", reserved = true))
        }
        return out
    }

    /**
     * 追更列表。原版走 relation/get_user_action，数据结构是
     * data.mix_data[].video.{video_id, common{title,cover,video_content_type}, expand{episode_cnt}}，
     * **不是** video_data 数组——之前按 video_data 收，所以永远 0 条。
     * 条目里没有 series_id/book_id 时用 video_id 兜底（原版 findSeriesId 同口径）。
     */

    fun episodeComments(vid: String, seriesId: String, cursor: String = ""): EpisodeCommentPage =
        episodeCommentsOrNull(vid, seriesId, cursor) ?: EpisodeCommentPage()

    /** 与旧接口同解析，但网络/接口/格式失败返回 null，供页面区分“空评论”和“加载失败”。 */
    fun episodeCommentsStrict(vid: String, seriesId: String, cursor: String = ""): EpisodeCommentPage? =
        episodeCommentsOrNull(vid, seriesId, cursor)

    private fun episodeCommentsOrNull(
        vid: String,
        seriesId: String,
        cursor: String = "",
    ): EpisodeCommentPage? {
        val biz = JSONObject()
            .put("book_id", seriesId)
            .put("need_count", cursor.isEmpty())
            .put("req_type", 0)
            .put("sort", "video_innerflow")
            .put("start_offset_time", 0)
            .put("playlet_consume_duration_ms", 0)
            .put("playlet_item_consume_duration_ms", 0)
            .put("outflow_comment_count", 0)
            .put("is_last_episode", false)
        val body = JSONObject()
            .put("aid", 8662)
            .put("business_param", biz)
            .put("comment_source", 4)
            .put("comment_type", 4)
            .put("compliance_status", 0)
            .put("count", 10)
            .put("group_id", vid)
            .put("group_type", 30)
            .put("server_channel", 18)
            .put("sort", 1)
        if (cursor.isNotEmpty()) body.put("cursor", cursor)
        val text = runCatching {
            signedPost("/novel/commentapi/comment/list/$vid/v1/", body.toString())
        }.getOrNull() ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
        if (code != 0) {
            Log.d("PadComment", "list code=$code ${root.optString("Message")}")
            return null
        }
        val data = root.optJSONObject("data") ?: return null
        val info = data.optJSONObject("common_list_info")
        val out = mutableListOf<EpisodeComment>()
        val arr = data.optJSONArray("data_list") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i)?.optJSONObject("comment") ?: continue
            val id = c.optString("comment_id")
            if (id.isEmpty()) continue
            val common = c.optJSONObject("common")
            val txt = when (val content = common?.opt("content")) {
                is JSONObject -> content.optString("text")
                is String -> content
                else -> ""
            }
            if (txt.isBlank()) continue
            val base = common.optJSONObject("user_info")?.optJSONObject("base_info")
            val ts = common.optLong("create_timestamp", 0) ?: 0L
            val stat = c.optJSONObject("stat")
            out.add(
                EpisodeComment(
                    id = id,
                    user = base?.optString("nickname").orEmpty(),
                    avatar = base?.optString("avatar").orEmpty(),
                    text = txt,
                    time = if (ts > 0) java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA)
                        .format(java.util.Date(ts * 1000)) else "",
                    likes = stat?.optLong("digg_count", 0)?.takeIf { it > 0 }?.toString().orEmpty(),
                    replyCount = stat?.optInt("reply_count", 0) ?: 0,
                    dug = (stat?.optInt("user_digg", 0) ?: 0) != 0,
                ),
            )
        }
        return EpisodeCommentPage(
            items = out,
            cursor = info?.optString("cursor").orEmpty(),
            hasMore = info?.optBoolean("has_more", false) ?: false,
            total = info?.optInt("total", 0) ?: 0,
        )
    }

    fun sendEpisodeComment(vid: String, seriesId: String, text: String): EpisodeComment? {
        if (!App.state.loggedIn || text.isBlank()) return null
        val body = JSONObject()
            .put("aid", 8662)
            .put(
                "business_param",
                JSONObject()
                    .put("book_id", seriesId)
                    .put("has_aigc_content", false)
                    .put("ignore_urge_rule", false)
                    .put("log_extra", JSONObject())
                    .put("offset", 0)
                    .put("preset_text_id", "")
                    .put("text_feature", JSONObject()),
            )
            .put("commit_source", 3)
            .put("data_type", 4)
            .put("group_id", vid)
            .put("group_type", 30)
            .put("text", text.trim())
            .toString()
        val resp = runCatching { signedPost("/novel/commentapi/comment/add/v1/", body) }.getOrNull()
            ?: return null
        val root = runCatching { JSONObject(resp) }.getOrNull() ?: return null
        val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
        if (code != 0) {
            Log.d("PadComment", "send code=$code ${root.optString("Message")}")
            return null
        }
        val c = root.optJSONObject("data")?.optJSONObject("comment_info") ?: return null
        val common = c.optJSONObject("common")
        val txt = when (val content = common?.opt("content")) {
            is JSONObject -> content.optString("text")
            is String -> content
            else -> text.trim()
        }
        val base = common?.optJSONObject("user_info")?.optJSONObject("base_info")
        return EpisodeComment(
            id = c.optString("comment_id"),
            user = base?.optString("nickname").orEmpty().ifBlank { App.state.accountName },
            avatar = base?.optString("avatar").orEmpty(),
            text = txt,
            time = "刚刚",
        )
    }

    fun commentReplies(commentId: String, cursor: String = ""): List<CommentReply> =
        commentRepliesOrNull(commentId, cursor).orEmpty()

    /** 与旧接口同解析，但网络/接口/格式失败返回 null，供页面显示失败态与重试。 */
    fun commentRepliesStrict(commentId: String, cursor: String = ""): List<CommentReply>? =
        commentRepliesOrNull(commentId, cursor)

    private fun commentRepliesOrNull(
        commentId: String,
        cursor: String = "",
    ): List<CommentReply>? {
        val biz = JSONObject()
            .put("book_id", "")
            .put("start_offset_time", 0)
        val body = JSONObject()
            .put("aid", 8662)
            .put("business_param", biz)
            .put("comment_source", 504)
            .put("comment_type", 4)
            .put("count", 20)
            .put("group_type", 30)
            .put("server_channel", 18)
            .put("sort", 1)
        if (cursor.isNotEmpty()) body.put("cursor", cursor)
        val text = runCatching {
            signedPost("/novel/commentapi/reply/list/$commentId/v1/", body.toString())
        }.getOrNull() ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
        if (code != 0) return null
        val data = root.optJSONObject("data") ?: return null
        val arr = data.optJSONArray("data_list") ?: JSONArray()
        val out = mutableListOf<CommentReply>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i)?.optJSONObject("reply")
                ?: arr.optJSONObject(i)
                ?: continue
            val id = r.optString("reply_id").ifEmpty { r.optString("comment_id") }
            val common = r.optJSONObject("common")
            val txt = when (val content = common?.opt("content")) {
                is JSONObject -> content.optString("text")
                is String -> content
                else -> ""
            }
            if (txt.isBlank()) continue
            val base = common?.optJSONObject("user_info")?.optJSONObject("base_info")
            val ts = common?.optLong("create_timestamp", 0) ?: 0L
            out.add(
                CommentReply(
                    id = id,
                    user = base?.optString("nickname").orEmpty(),
                    text = txt,
                    time = if (ts > 0) java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA)
                        .format(java.util.Date(ts * 1000)) else "",
                ),
            )
        }
        return out
    }

    fun sendCommentReply(vid: String, seriesId: String, commentId: String, text: String): Boolean {
        if (!App.state.loggedIn || text.isBlank()) return false
        val body = JSONObject()
            .put("aid", 8662)
            .put(
                "business_param",
                JSONObject()
                    .put("book_id", seriesId)
                    .put("has_aigc_content", false)
                    .put("ignore_urge_rule", false)
                    .put("log_extra", JSONObject())
                    .put("offset", 0)
                    .put("text_feature", JSONObject()),
            )
            .put("commit_source", 9)
            .put("data_type", 4)
            .put("group_id", vid)
            .put("group_type", 30)
            .put("reply_to_comment_id", commentId)
            .put("text", text.trim())
            .toString()
        val resp = runCatching { signedPost("/novel/commentapi/comment/add/v1/", body) }.getOrNull()
            ?: return false
        val root = runCatching { JSONObject(resp) }.getOrNull() ?: return false
        val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
        return code == 0
    }

    fun sendSeriesReview(seriesId: String, text: String, score10: Int): Boolean {
        if (!App.state.loggedIn || text.isBlank()) return false
        if (score10 !in 1..10) return false
        val body = JSONObject()
            .put("aid", 8662)
            .put(
                "business_param",
                JSONObject()
                    .put("aigc_template_id", "")
                    .put("aigc_template_text", "")
                    .put("book_id", seriesId)
                    .put("comment_tag_list", org.json.JSONArray())
                    .put("from_famous_comment_id", 0)
                    .put("has_aigc_content", false)
                    .put("ignore_urge_rule", false)
                    .put("is_confirm_request", false)
                    .put("offset", 0)
                    .put("read_item_cnt", 0)
                    .put("score", score10)
                    .put("support_para_audio_play", false)
                    .put("text_feature", JSONObject())
                    .put("video_is_muted", 0),
            )
            .put("comment_type", 0)
            .put("commit_source", 12)
            .put("data_type", 2)
            .put("group_id", seriesId)
            .put("group_type", 1)
            .put("image_data", org.json.JSONArray())
            .put("rich_text", org.json.JSONArray())
            .put("text", text.trim())
            .toString()
        val resp = runCatching { signedPost("/novel/commentapi/comment/add/v1/", body) }.getOrNull()
            ?: return false
        val root = runCatching { JSONObject(resp) }.getOrNull() ?: return false
        val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
        if (code != 0) Log.d("PadReview", "send code=$code ${root.optString("Message")}")
        return code == 0
    }



    fun reviews(seriesId: String, limit: Int = 20): ReviewPage {
        val body = JSONObject()
            .put("aid", 8662)
            .put(
                "business_param",
                JSONObject()
                    .put("book_id", seriesId)
                    .put("comment_sort_debug", false)
                    .put("end_offset_time", 0)
                    .put("hit_interaction_data_migration_ab", false)
                    .put("is_last_episode", false)
                    .put("item_count", 0)
                    .put("max_item_count", 0)
                    .put("need_count", true)
                    .put("need_danmaku_occlusion_face_data", false)
                    .put("outflow_comment_count", 0)
                    .put("para_index", 0)
                    .put("playlet_consume_duration_ms", 0)
                    .put("playlet_item_consume_duration_ms", 0)
                    .put("playlet_item_duration", 0)
                    .put("read_item_count", 0)
                    .put("req_type", 0)
                    .put("start_offset_time", 0),
            )
            .put("comment_source", 1)
            .put("comment_type", 2)
            .put("count", limit)
            .put("group_id", seriesId)
            .put("group_type", 1)
            .put("server_channel", 34)
            .put("sort", 1)
            .toString()
        val text = signedPost("/novel/commentapi/comment/list/$seriesId/v1/", body)
            ?: return ReviewPage()
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            ?: return ReviewPage()
        val arr = data.optJSONArray("data_list") ?: return ReviewPage()
        val items = mutableListOf<ReviewItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // 实测结构：{comment: {common: {content(对象{text}) , create_timestamp,
            // user_info: {base_info: {nickname}}}, stat: {digg_count}}}
            val c = o.optJSONObject("comment") ?: o
            val common = c.optJSONObject("common")
            var text2 = ""
            when (val content = common?.opt("content")) {
                is JSONObject -> text2 = content.optString("text")
                is String -> text2 = content
            }
            if (text2.isEmpty()) continue
            val ui = common?.optJSONObject("user_info")
            val base = ui?.optJSONObject("base_info")
            val ts = common?.optLong("create_timestamp", 0) ?: 0L
            items.add(
                ReviewItem(
                    user = base?.optString("nickname").orEmpty(),
                    avatar = base?.optString("avatar").orEmpty(),
                    text = text2,
                    time = if (ts > 0) java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA)
                        .format(java.util.Date(ts * 1000)) else "",
                    likes = c.optJSONObject("stat")?.optLong("digg_count", 0)
                        ?.takeIf { it > 0 }?.toString().orEmpty(),
                    // 剧评评分（comment/expand/score 十分制；单集评论恒空）
                    score = c.optJSONObject("expand")?.opt("score")?.toString().orEmpty(),
                ),
            )
        }
        val cursor = data.optJSONObject("common_list_info")?.optString("cursor").orEmpty()
        // 评分/评分人数在本接口响应的 extra 里（credibility_score /
        // credibility_score_count）——与 PC 端同一数据源，保证两端 hero
        // 显示同一套内容（detail 接口的 secondary_infos 只有部分剧有评分）
        val extra = data.optJSONObject("extra")
        val score = extra?.opt("credibility_score")?.toString().orEmpty()
        val scoreCount = extra?.optInt("credibility_score_count", 0) ?: 0
        // 剧评总数（common_list_info.total，与 PC 的 commentTotal 同源）
        val total = data.optJSONObject("common_list_info")?.optInt("total", 0) ?: 0
        return ReviewPage(items, cursor, data.optBoolean("has_more", false), score, scoreCount, total)
    }

    /** 详情页底部「相关推荐」：plan/v 按剧 id 拉同系列/推荐合集。 */
    /**
     * 相关推荐。原版逻辑：plan/v 的 data 是数组，按 cell_name 分成「相关作品」「猜你喜欢」两组，
     * 组内条目是**扁平剧集字段**（title/cover/score/play_cnt/episode_cnt/tag_info.text），
     * 不嵌套 video_detail——之前只按嵌套结构收，导致信息（标题/评分/角标）丢失。
     * 原版还会重试 3 次（间隔 400/700ms），因为「猜你喜欢」常需要多次才有数据。
     */
    fun relatedSeries(seriesId: String): List<RelatedGroup> {
        // 参数与原版逐项一致（缺了上游会回 100103）
        val query = JSONArray()
            .put(JSONArray().put("book_id").put(seriesId))
            .put(JSONArray().put("bookstore_tab").put("0"))
            .put(JSONArray().put("bookstore_tab_type").put("0"))
            .put(JSONArray().put("current_chapter_num").put("0"))
            .put(JSONArray().put("from").put("detail_page_more_related"))
            .put(JSONArray().put("is_horizontal_screen").put("false"))
            .put(JSONArray().put("limit").put("0"))
            .put(JSONArray().put("need_personal_recommend").put("1"))
            .put(JSONArray().put("offset").put("0"))
            .put(JSONArray().put("post_id").put("0"))
            .put(JSONArray().put("scene").put("10"))
            .put(JSONArray().put("total_chapter_num").put("0"))

        repeat(3) { attempt ->
            if (attempt > 0) {
                try {
                    Thread.sleep(120L + (attempt - 1) * 80L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return emptyList()
                }
            }
            if (Thread.currentThread().isInterrupted) return emptyList()
            val text = runCatching { signedGet("/reading/bookapi/plan/v", query) }.getOrNull()
                ?: return@repeat
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@repeat
            if (root.optInt("code", 0) != 0) return@repeat
            val data = root.optJSONArray("data") ?: return@repeat
            val groups = mutableListOf<RelatedGroup>()
            for (i in 0 until data.length()) {
                val cell = data.optJSONObject(i) ?: continue
                val name = cell.optString("cell_name")
                val raw = mutableListOf<JSONObject>()
                val vd = cell.optJSONArray("video_data")
                if (vd != null && vd.length() > 0) {
                    for (j in 0 until vd.length()) vd.optJSONObject(j)?.let { raw.add(it) }
                } else {
                    // 兼容：部分 cell 把条目放在 cell_data[].video_data
                    val cd = cell.optJSONArray("cell_data") ?: continue
                    for (j in 0 until cd.length()) {
                        val sub = cd.optJSONObject(j)?.optJSONArray("video_data") ?: continue
                        for (k in 0 until sub.length()) sub.optJSONObject(k)?.let { raw.add(it) }
                    }
                }
                // 只用本次 plan/v 返回的热度/集数，不再二次 fillHeat 覆盖当前响应。
                val items = raw.mapNotNull { toFlatCard(it) }
                    .filter { it.seriesId != seriesId }
                    .distinctBy { it.seriesId }
                if (name.isNotEmpty() && items.isNotEmpty()) groups.add(RelatedGroup(name, items))
            }
            if (groups.isNotEmpty()) return groups
        }
        return emptyList()
    }

    /** 相关推荐条目是扁平字段，单独解析（不能走 toCard，那条路依赖 video_detail）。 */
    private fun toFlatCard(o: JSONObject): SeriesCard? {
        val sid = o.optString("series_id").ifEmpty {
            o.optString("series_id_str").ifEmpty {
                o.optString("book_id").ifEmpty { o.optString("item_id") }
            }
        }
        if (sid.isEmpty()) return null
        val epCnt = o.optString("episode_cnt").toIntOrNull() ?: o.optInt("episode_cnt", 0)
        var tag = o.optJSONObject("tag_info")?.optString("text").orEmpty()
        // 没集 = 还没上线（待上线只能预约，不能播）。相关推荐靠它决定要不要出预约按钮。
        if (tag.isEmpty() && epCnt == 0) tag = "即将上线"
        return SeriesCard(
            seriesId = sid,
            vid = o.optString("vid"),
            title = o.optString("title").ifEmpty { o.optString("series_title") }
                .ifEmpty { o.optString("name") },
            cover = imgProxy(o.optString("cover").ifEmpty { o.optString("series_cover") }),
            episodeCount = epCnt,
            score = o.optString("score"),
            // play_cnt 是纯数字：折成「57万」，别把 3059625 原样糊在卡片上
            playText = o.optString("play_cnt").toLongOrNull()
                ?.let { if (it > 0) formatCount(it.toString()) else "" }
                .orEmpty(),
            tags = parseTags(o.optString("category_schema")),
            contentType = o.optInt("content_type", 1004),
            statusText = tag.ifEmpty { null },
            upcoming = epCnt <= 0,
            reserved = o.optBoolean("has_subscribed", false) ||
                o.optBoolean("online_subscribed", false),
            // season_index 原样留在 series 字段里，多季接续靠它找下一季
            season = o.optInt("season_index", 0).takeIf { it > 0 }?.toString(),
        )
    }

    /**
     * 多季剧：当前季播完后要接的「下一季」series_id。
     *
     * 上游没有「下一季」接口，从详情页那份相关推荐里找：
     * 同名（去掉季后缀后标题一致 / 前缀相同）且 season_index = 当前季 + 1 的那部。
     * 《末日宿舍求生》这种 1/2/3/4 季的剧就是这么串起来的。
     */
    /**
     * 补齐这个合集里缺掉的季。
     *
     * 有些剧在平台上是**多套独立合集**（重复上架/不同发行批次），每套只收录一部分季，
     * 甚至某一套里的那一季已经下架。《全球躲猫猫》用户点开的那套只有 1/3/4/5/6：
     * 第二季在库里那条已经 content_gone（下架），能播的那一季在另一套合集里，
     * 标题还叫「我是林岁安第二季」。
     *
     * 三条通道捞候选，逐个用**主创**验明正身：
     * ① 服务器同族索引（严格）：按剧名基名归族，同名的各季都在；
     * ② 服务器同族索引（宽松）：剧名**包含**主标题就算，能捞到改了副标题的续集；
     * ③ 上游搜索（tab 用「剧集」29）：库里还没收录的新剧，只有搜索能捞到。
     *    注意 11（短剧）同样搜「全球躲猫猫」只回 4 条，29 能回十几条 —— 差别就在这。
     *
     * 主创比对：同一部剧的班底不会变（实测两套合集演员名完全一致，只是账号 id 不同，
     * 各自重复建档）。出品方（「艺海星合剧场」这类机构账号）也在主创列表里，一并参与。
     * 光靠标题会把「逗号版第二季」这种同名的别的剧混进来 —— 实测它的主创只有一个
     * 「书生万卷剧场」，靠这一步被挡掉了。
     */
    fun fillMissingSeasons(
        seriesId: String,
        title: String,
        have: List<SeasonRef>,
        baseCreators: Set<String>,
    ): List<SeasonRef> {
        if (have.isEmpty() || title.isBlank()) return emptyList()
        val maxIdx = have.maxOf { it.index }
        if (maxIdx <= 1) return emptyList()
        val missing = (1..maxIdx).filter { i -> have.none { it.index == i } }.toMutableSet()
        if (missing.isEmpty()) return emptyList()

        val cands = LinkedHashMap<String, String>()
        runCatching { familyCandidates(title) }.getOrDefault(emptyList())
            .forEach { (id, name) -> cands[id] = name }
        // 上游搜索兜底：库覆盖不全时只有这条能捞到新剧。
        // 两个 tab 都查一遍再合并：11（综合）命中主标题，29（剧集）列表更全，
        // 改名续集（「…我是林岁安第二季」）只能靠 29 捞到。
        val searchKey = runCatching {
            val head = title.substringBefore('：').substringBefore(':').substringBefore('，')
                .substringBefore(',').trim()
            if (head.length in 3..14) head else title
        }.getOrDefault("")
        if (searchKey.isNotEmpty()) {
            for (tab in listOf("11", "29")) {
                runCatching { searchPage(searchKey, 0, "", tab) }
                    .getOrNull()?.cards?.forEach { c ->
                        if (c.seriesId.isNotEmpty()) cands[c.seriesId] = c.title
                    }
            }
        }

        val out = mutableListOf<SeasonRef>()
        // 每部候选都要拉一次详情（详情才有季号和主创），限制次数免得进页面拖太久
        var budget = 3
        for ((id, name) in cands) {
            if (budget <= 0 || missing.isEmpty()) break
            if (id == seriesId) continue
            if (have.any { it.seriesId == id }) continue
            // 标题里就能看出季号、而这个号我们不需要 → 省一次详情请求
            val byTitle = seasonFromTitle(name)
            if (byTitle > 0 && byTitle !in missing) continue
            val d = runCatching { ensureDetailCurrent(id) }.getOrNull() ?: continue  // 下架的会返回空
            budget--
            val idx = d.seasonIndex.takeIf { it > 0 } ?: seasonFromTitle(d.title.ifBlank { name })
            if (idx <= 0 || idx !in missing) continue
            val names = d.creators.map { it.name }.filter { it.isNotBlank() }.toSet()
            // 双方都拿得到主创时必须对得上；拿不到主创时放行（宁可多给一季，也别硬藏）
            if (baseCreators.isNotEmpty() && names.isNotEmpty() && names.intersect(baseCreators).isEmpty()) continue
            out.add(
                SeasonRef(
                    seriesId = d.seriesId,
                    title = d.title.ifBlank { name },
                    cover = imgProxy(d.cover),
                    count = d.episodeCount,
                    index = idx,
                    fromOther = true,
                ),
            )
            missing.remove(idx)
        }
        return out
    }

    /** 从标题里抠「第X季」，详情没给 season_index 时兜底（只认一~十，够用）。 */
    private fun seasonFromTitle(t: String): Int {
        val m = Regex("第([一二三四五六七八九十]+)季").find(t) ?: return 0
        val cn = mapOf(
            '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
            '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10,
        )
        return cn[m.groupValues[1].firstOrNull()] ?: 0
    }

    /**
     * 服务器的同族索引，两条通道合并：
     * ① 严格（loose=0）：按剧名基名归族，同名的各季都在里面；
     * ② 宽松（loose=1）：剧名**包含**主标题就算，能捞到改了副标题的续集
     *    （「全球躲猫猫：我是林岁安第二季」这种严格归族认不出来的）。
     * 是不是同一部剧由调用方用主创比对来定，这里只负责把候选捞全。
     */
    private fun familyCandidates(title: String): List<Pair<String, String>> {
        val q = java.net.URLEncoder.encode(title, "UTF-8")
        val merged = LinkedHashMap<String, String>()
        for (loose in listOf("0", "1")) {
            for (base in serverBases()) {
                val text = runCatching {
                    val conn = URL(base.trimEnd('/') + "/api/family?title=" + q + "&loose=" + loose)
                        .open()
                    conn.connectTimeout = if (base.contains("192.168.")) 2_500 else 8_000
                    conn.readTimeout = 15_000
                    conn.inputStream.bufferedReader().use { it.readText() }
                }.getOrNull()
                if (text.isNullOrEmpty()) continue
                val arr = runCatching { JSONObject(text).optJSONArray("items") }.getOrNull() ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isEmpty()) continue
                    merged[id] = o.optString("name")
                }
                break
            }
        }
        return merged.map { it.key to it.value }
    }

    /**
     * 同一部剧的全部季。走 plan 接口的「系列剧」行（show_type=547），
     * 这是上游唯一靠谱的季清单 —— 相关推荐会漏季，标题匹配更不可靠
     * （《全球躲猫猫》第二季叫「我是林岁安第二季」，前缀和其他季完全不同）。
     */
    fun seasons(seriesId: String): List<SeasonRef> {
        // 季清单必须由服务器出：plan 接口要官方签名，客户端自己请求拿到的
        // 是降级推荐位（里面混着别的剧），怎么调都不对。
        // 服务器侧 /api/seasons 转发给 streamsrv，用的是跑通的 openhongguo 签名。
        for (base in serverBases()) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val text = runCatching {
                requestOnce(
                    url = base.trimEnd('/') + "/api/seasons?id=" + seriesId,
                    body = null,
                    ua = UA,
                    callTimeoutMs = RELAY_CALL_TIMEOUT_MS,
                )
            }.getOrNull()
            if (text.isNullOrEmpty()) continue
            val arr = runCatching { JSONObject(text).optJSONArray("list") }.getOrNull() ?: continue
            val out = mutableListOf<SeasonRef>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("series_id")
                if (id.isEmpty()) continue
                out.add(
                    SeasonRef(
                        seriesId = id,
                        title = o.optString("title"),
                        cover = imgProxy(o.optString("cover")),
                        count = o.optInt("count", 0),
                        index = o.optInt("index", 0),
                    ),
                )
            }
            if (out.isNotEmpty()) {
                return out.sortedBy { it.index }
            }
        }
        return emptyList()
    }

    /** 这一季到底有没有分集。拉不到会重试一次：详情偶发空包，不能当成"这季没内容"。 */
    private fun seasonHasEpisodes(seriesId: String): Boolean {
        repeat(2) { attempt ->
            val ok = runCatching { ensureDetailCurrent(seriesId)?.episodes?.isNotEmpty() == true }
                .getOrDefault(false)
            if (ok) return true
            if (attempt == 0) {
                try {
                    Thread.sleep(350)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    fun nextSeason(seriesId: String): String? {
        // 首选 plan 接口的季清单：完整、可靠，不看标题。
        // 老的「相关推荐 + 标题前缀匹配」会漏季：《全球躲猫猫》第二季叫
        // 「我是林岁安第二季」，前缀和其他四季完全不同，靠标题永远找不到。
        val list = runCatching { seasons(seriesId) }.getOrDefault(emptyList())
        if (list.size > 1) {
            val at = list.indexOfFirst { it.seriesId == seriesId }
            val tail = if (at >= 0) list.drop(at + 1) else list.filter { it.index > 0 }
            for (s in tail) {
                // 季清单里上游登记的集数就是"这季上没上线"的权威答案：>0 直接接，
                // 不用再为每季单独拉详情。
                //
                // 以前这里不分青红皂白，每季都先拉一次详情再判断；详情偶发空包
                // （或清单降级没填 count）时，好好的一季会被当成"还没上线"跳过——
                // 实测《穿书末世我靠系统囤货逆袭》：第二季播完直接跳到第四季，
                // 可第三季明明有 162 集。
                if (s.count > 0) return s.seriesId
                // count=0：可能真没上线（第十季预约中），也可能清单降级没填。
                // 拉一次详情确认（带重试），真有集也接上，别一次空包就漏季。
                if (seasonHasEpisodes(s.seriesId)) return s.seriesId
            }
            if (at >= 0) return null
        }

        // 兜底：季清单拿不到时，仍按相关推荐 + 季号匹配试一次
        val cur = ensureDetailCurrent(seriesId)
        val curSeason = cur?.seasonIndex ?: 0
        val baseTitle = (cur?.title ?: "").trim()
        if (baseTitle.isEmpty()) return null
        val cards = runCatching { relatedSeries(seriesId) }.getOrNull()
            ?.flatMap { it.items }.orEmpty()
        if (cards.isEmpty()) return null

        fun norm(t: String) = t.replace(Regex("[0-9０-９]+$"), "")
            .replace("第", "").replace("季", "").trim()

        val same = cards.filter { norm(it.title).startsWith(norm(baseTitle).take(8)) || norm(it.title) == norm(baseTitle) }
        val candidates = same
            .mapNotNull { c ->
                val n = c.season?.toIntOrNull() ?: 0
                if (n > curSeason) n to c else null
            }
            .sortedBy { it.first }
            .map { it.second }
        for (c in candidates) {
            if (seasonHasEpisodes(c.seriesId)) return c.seriesId
        }
        return null
    }

    /** 演职员资料。user/profile/get，ugc_user.base_info。 */
    fun creatorProfile(userId: String): CreatorProfileInfo? {
        val query = JSONArray().put(JSONArray().put("user_id").put(userId))
        val text = signedGet("/reading/user/profile/get/v:version/", query) ?: return null
        val base = runCatching {
            JSONObject(text).optJSONObject("data")?.optJSONObject("ugc_user")
                ?.optJSONObject("base_info")
        }.getOrNull() ?: return null
        val name = base.optString("user_name")
        if (name.isEmpty()) return null
        return CreatorProfileInfo(
            id = base.optString("user_id"),
            name = name,
            avatar = base.optString("user_avatar"),
            desc = base.optString("user_desc").ifEmpty { base.optString("signature") },
        )
    }

    /** 演职员/出品方作品列表的一页。 */
    data class CreatorWorksPage(
        val cards: List<SeriesCard> = emptyList(),
        val cursor: String = "",
        val hasMore: Boolean = false,
        val total: Int = 0,
    )

    /**
     * 演职员作品：`POST /novel/commentapi/user/profile/{uid}/v1/`。
     *
     * ⚠️ **路径里必须带 user_id**。之前写成了不带 id 的 `.../profile/v1/`，
     * 上游直接 404，上层只好退回"按名字搜索"，于是"点进出品方只看到 4 部"
     * （实测用户报的就是这个，官方 App 里同一家有十几二十部）。
     * 参数按官方作品 tab 形态（tab_type=23 / sub_tab_type=22），cursor 原样续传。
     */
    fun creatorWorks(userId: String, cursor: String): CreatorWorksPage {
        if (userId.isEmpty()) return CreatorWorksPage()
        val body = JSONObject()
            .put("aid", 8662)
            .put("comment_source", 1506)
            .put("count", 18)
            .put("cursor", cursor)
            .put("extra_param", JSONObject().put("is_video_tab_comment", "1"))
            .put("locate_post_id", "")
            .put("profile_user_type", 0)
            .put("sort", "time_desc")
            .put("sub_tab_type", 22)
            .put("tab_type", 23)
            .put("target_user_id", userId)
            .toString()
        val text = signedPost("/novel/commentapi/user/profile/$userId/v1/", body)
            ?: return CreatorWorksPage()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return CreatorWorksPage()
        val data = root.optJSONObject("data") ?: return CreatorWorksPage()
        val arr = data.optJSONArray("data_list")
        val out = mutableListOf<SeriesCard>()
        val seen = LinkedHashSet<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val v = item.optJSONObject("video") ?: continue
                // 作品的唯一钥匙是 video_id（就是 series_id），缺了这条没法跳转
                val sid = v.optString("video_id")
                if (sid.isEmpty() || !seen.add(sid)) continue
                val common = v.optJSONObject("common")
                val title = common?.optString("title").orEmpty()
                if (title.isEmpty()) continue
                out.add(
                    SeriesCard(
                        seriesId = sid,
                        vid = sid,
                        title = title,
                        cover = common?.optString("cover").orEmpty(),
                        episodeCount = v.optJSONObject("expand")?.optInt("episode_cnt", 0) ?: 0,
                        contentType = common?.optInt("video_content_type", 1004) ?: 1004,
                    ),
                )
            }
        }
        val info = data.optJSONObject("common_list_info")
        return CreatorWorksPage(
            cards = out,
            cursor = info?.optString("cursor").orEmpty(),
            hasMore = info?.optBoolean("has_more", false) ?: false,
            total = data.optJSONObject("hightlight")?.optInt("total", 0) ?: 0,
        )
    }

    /**
     * 账号同步：从签名机（账号中台）拿 Windows 版登录的 cookie。
     * 拿到后写入 Store；已有别的账号且未强推时保持现状。
     */
    /** 测试代签/匹配服务连通性。 */
    fun testSignService(base: String): Boolean {
        val text = request(base.trimEnd('/') + "/", null)
        return text.isNotEmpty()
    }

    // ---------------- 设备配对（原版同款：匹配码共享登录态） ----------------

    /** 主设备：把本机登录态挂到 6 位匹配码上（兼容旧调用，转发到 [pairEnsure]）。 */
    fun pairUpload(code: String): String =
        pairEnsure(App.state.accountUid, App.state.accountName, App.state.accountCookies, code)

    /**
     * 主设备（新契约）：把某账号 cookies 挂到匹配码；code 可空=新建，返回 canonical code。
     * POST {BASE}/pair
     */
    fun pairEnsure(uid: String, userName: String, cookies: String, code: String = ""): String {
        if (uid.isBlank() || cookies.isBlank()) error("本机还没有登录态，先同步登录再共享")
        if (code.isNotEmpty() && !isValidPairCode(code)) error("匹配码格式不对")
        val body = JSONObject()
            .put("code", code)
            .put("cookies", cookies)
            .put("user_id", uid)
            .put("user_name", userName)
            .put("login_at", App.state.accountSyncedAt)
            .toString()
        val j = JSONObject(request(pairBase() + "/pair", body))
        if (!j.optBoolean("ok", false)) throw IllegalStateException(j.optString("error").ifEmpty { "上传失败" })
        val canonical = j.optString("code").ifBlank { code }
        if (!isValidPairCode(canonical)) error("匹配码格式不对")
        return canonical
    }

    /** 按 user_id 取该账号当前匹配码。GET {BASE}/pair/byuid/{uid} */
    fun pairByUid(uid: String): String {
        if (uid.isBlank()) error("缺少用户 id")
        val text = request(pairBase() + "/pair/byuid/" + uid, null)
        if (text.isBlank()) error("连不上匹配服务")
        val code = runCatching { JSONObject(text).optString("code") }.getOrDefault("")
        if (!isValidPairCode(code)) error("该账号还没有配对码")
        return code
    }

    /** 轮换匹配码（旧码失效），返回新 code。POST {BASE}/pair/rotate */
    fun pairRotate(uid: String, code: String = ""): String {
        if (uid.isBlank()) error("缺少用户 id")
        if (code.isNotEmpty() && !isValidPairCode(code)) error("匹配码格式不对")
        val body = JSONObject().put("user_id", uid).put("code", code).toString()
        val j = JSONObject(request(pairBase() + "/pair/rotate", body))
        if (!j.optBoolean("ok", false)) throw IllegalStateException(j.optString("error").ifEmpty { "轮换失败" })
        val next = j.optString("code")
        if (!isValidPairCode(next)) error("匹配码格式不对")
        return next
    }

    /** 配对服务地址：PAIR_BASE（发版注入，与每机唯一清空的 signUrl 解耦）优先，空则回落旧 signUrl。 */
    private fun pairBase(): String {
        val b = App.pairBase.trim()
        return (if (b.isNotEmpty()) b else App.state.signUrl).trimEnd('/')
    }

    private fun isValidPairCode(code: String): Boolean = Regex("^[A-Za-z0-9]{6}$").matches(code)

    /** 配对拉取结果。 */
    data class PairResult(val name: String, val code: String, val uid: String)

    /** 从设备：按匹配码取登录态并落库，返回 (name, canonicalCode, uid)。GET {BASE}/pair/{code} */
    fun pairFetch(code: String): PairResult {
        if (!isValidPairCode(code)) error("匹配码格式不对")
        val text = request(pairBase() + "/pair/" + code, null)
        if (text.isBlank()) error("连不上匹配服务")
        val j = JSONObject(text)
        val cookies = j.optString("cookies")
        if (cookies.isBlank()) error(j.optString("error").ifEmpty { "该匹配码还没有绑定登录态" })
        val prevUid = App.state.accountUid
        val newUid = j.optString("user_id").ifBlank { j.optString("uid") }.ifBlank { j.optString("sec_uid") }
        App.state.accountCookies = cookies
        App.state.accountUid = newUid
        App.state.accountName = pickNickname(j)
        App.state.accountSyncedAt = System.currentTimeMillis()
        App.state.accountSource = "pair"
        App.state.syncPairCode = code
        // 2026-12-18：换账号（uid 变了）→ 清掉上一账号遗留的本机历史，避免两个账号的历史混在一起
        if (prevUid.isNotBlank() && newUid.isNotBlank() && prevUid != newUid) {
            runCatching { App.state.clearAccountScopedData() }
        }
        return PairResult(App.state.accountName, j.optString("code").ifBlank { code }, App.state.accountUid)
    }

    /**
     * 同步登录态保鲜：
     * - 副设备（accountSource=pair 且记录了 syncPairCode）：从匹配码拉最新 cookies；若主设备刷新了登录态则自动更新本机 cookies（uid 不变不清历史）。
     * - 主设备（非 pair 来源）：把当前最新 cookies 覆盖上传到它的 canonical 匹配码（用已知的 pairCode 或按 uid 查），保证匹配码永远是最新凭证。
     */
    fun refreshPairState(): Boolean {
        if (!App.state.loggedIn) return false
        if (App.state.accountSource == "pair") {
            var code = App.state.syncPairCode
            if (code.isBlank() || !isValidPairCode(code)) {
                val uid = App.state.accountUid
                if (uid.isBlank()) return false
                code = runCatching { pairByUid(uid) }.getOrNull().orEmpty()
                if (isValidPairCode(code)) App.state.syncPairCode = code
            }
            if (code.isBlank() || !isValidPairCode(code)) return false
            val text = runCatching { request(pairBase() + "/pair/" + code, null) }.getOrNull() ?: return false
            val j = runCatching { JSONObject(text) }.getOrNull() ?: return false
            val cookies = j.optString("cookies")
            val newUid = j.optString("user_id").ifBlank { j.optString("uid") }
            if (cookies.isBlank() || cookies == App.state.accountCookies) return false
            if (newUid.isNotBlank() && App.state.accountUid.isNotBlank() && newUid != App.state.accountUid) return false
            App.state.accountCookies = cookies
            if (newUid.isNotBlank()) App.state.accountUid = newUid
            App.state.accountSyncedAt = System.currentTimeMillis()
            return true
        }
        val uid = App.state.accountUid
        if (uid.isBlank() || App.state.accountCookies.isBlank()) return false
        val code = runCatching { pairByUid(uid) }.getOrNull() ?: return false
        runCatching { pairEnsure(uid, App.state.accountName, App.state.accountCookies, code) }.getOrNull()
        return true
    }

    fun syncAccount(force: Boolean = false): String {
        val text = request(pairBase() + "/account", null)
        if (text.isBlank()) error("连不上账号中台")
        val o = JSONObject(text)
        val cookies = o.optString("cookies")
        if (cookies.isEmpty()) error("账号中台里还没有登录态，请先在 Windows 版登录")
        val uid = o.optString("user_id")
        val name = pickNickname(o)
        val same = uid.isNotEmpty() && uid == App.state.accountUid
        if (!App.state.loggedIn || same || force) {
            val prevUid = App.state.accountUid
            App.state.accountCookies = cookies
            App.state.accountUid = uid
            App.state.accountName = name
            App.state.accountSyncedAt = System.currentTimeMillis()
            if (prevUid.isNotBlank() && uid.isNotBlank() && prevUid != uid) {
                runCatching { App.state.clearAccountScopedData() }
            }
        }
        return name
    }

    /**
     * 上新日历。subscribe/list 的日历形态（active_panel=6）；
     * 翻页必须 offset + subscribe_offset 同值 + session_id，首页绝不能带 session_id。
     */
    fun calendar(date: String = "", offset: Int = 0, session: String = ""): JSONObject? {
        val query = JSONArray()
            .put(JSONArray().put("active_panel").put("6"))
            .put(JSONArray().put("gender_type").put("2"))
            .put(JSONArray().put("need_calendar_schema").put("true"))
            .put(JSONArray().put("need_personal_recommend").put("1"))
            .put(JSONArray().put("tab_style").put("2"))
            .put(JSONArray().put("tab_type").put("5"))
        if (date.isNotEmpty()) query.put(JSONArray().put("target_date").put(date))
        if (offset > 0) {
            query.put(JSONArray().put("offset").put(offset.toString()))
            query.put(JSONArray().put("subscribe_offset").put(offset.toString()))
            if (session.isNotEmpty()) query.put(JSONArray().put("session_id").put(session))
        }
        val text = signedGet("/reading/user/subscribe/list/v1/", query) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }


    // ---------------- 清晰度档位 ----------------

    /** vid → 这一集所有档位（含直链/编码）。切清晰度不用再请求。 */
    /**
     * 档位缓存带 25 分钟有效期。
     *
     * 之前是永久的：直链 URL 自己带 x-expires（实测约 2 小时），
     * 挂机过夜后再切集/切清晰度一直拿过期地址去拉，402/403 之后又因为缓存不刷新
     * 永远好不了，只能杀进程。有效期比 URL 短一点最稳。
     */
    private val tierCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<PlayTier>>>()
    private const val TIER_CACHE_SCHEMA = "tier-v2"
    private fun tierKey(vid: String) = "$TIER_CACHE_SCHEMA|$vid"
    private const val TIER_TTL_MS = 25 * 60 * 1000L

    /**
     * 这一集的全部清晰度档位（高→低，服务器 want=all 已解好直链）。
     *
     * 番茄取流网关按 TLS 指纹放行，手机/电视直连一条也拿不到，所以档位表也走服务器。
     * 切档时直接用这里的 url + spade_a，不再请求上游——既快又不会出现
     * 「菜单里列的档位」和「实际取回来的档位」对不上的情况。
     */
    /** 清掉某一集的档位缓存（直链过期/证书域名变更后用）。 */
    fun invalidateTiers(vid: String) {
        tierCache.remove(tierKey(vid))
    }

    /** 整批清掉档位缓存（证书/域名变更导致旧直链不可用时用）。 */
    fun clearTierCache() {
        tierCache.clear()
    }

    fun tiers(vid: String, priority: Boolean = false): List<PlayTier> {
        tierCache[tierKey(vid)]?.let { (at, list) ->
            if (System.currentTimeMillis() - at < TIER_TTL_MS) return list
            tierCache.remove(tierKey(vid))
        }
        val out = runCatching {
            val list = playInfoData(vid, "all", priority)?.optJSONArray("list")
                ?: return@runCatching emptyList()
            (0 until list.length()).mapNotNull { i ->
                val o = list.optJSONObject(i) ?: return@mapNotNull null
                val h = o.optInt("height", 0)
                val u = o.optString("url")
                if (h <= 0 || !u.startsWith("http")) return@mapNotNull null
                PlayTier(
                    height = h,
                    definition = o.optString("definition"),
                    url = u,
                    backup = o.optString("backup"),
                    spadeA = o.optString("spade_a"),
                    size = o.optLong("size"),
                    codec = o.optString("codec"),
                )
            }.sortedByDescending { it.height }
        }.getOrDefault(emptyList())
        if (out.isNotEmpty()) tierCache[tierKey(vid)] = System.currentTimeMillis() to out
        return out
    }

    /** 能列的档位高度（过滤掉本机解不了的 bytevc2 档）。 */
    fun definitions(vid: String): List<Int> = tiers(vid).filter { it.playable }.map { it.height }

    // ---------------- 弹幕 ----------------

    /**
     * 拉一窗弹幕（官方滚窗协议，与 Windows 版同一套口径）。
     *
     * group_id 是**分集 vid**（在路径里），book_id 是剧 id，`start_offset_time`
     * 是本窗起点毫秒、`playlet_item_duration` 是本集真实时长。响应 cursor
     * 原样回传给下一窗、`start_offset_time` 推进到其 `end_offset_time`。
     * 风控降级时每窗条目少且 has_more=false——所以还是要逐窗拉，不能一次拉全。
     */
    fun danmakuPage(
        vid: String,
        seriesId: String,
        startMs: Long,
        itemDurationMs: Long,
        cursor: String,
    ): DmWindow? {
        val body = JSONObject()
            .put("aid", 8662)
            .put(
                "business_param",
                JSONObject()
                    .put("book_id", seriesId)
                    .put("need_danmaku_guide_type", JSONArray().put(2))
                    .put("playlet_item_duration", itemDurationMs.coerceAtLeast(0))
                    .put("start_offset_time", startMs.coerceAtLeast(0)),
            )
            .put("comment_source", 601)
            .put("comment_type", 20)
            .put("compliance_status", 0)
            .put("count", 90)
            .put("cursor", cursor)
            .put("group_id", vid)
            .put("group_type", 30)
            .put("server_channel", 1000)
            .put("sort", 1)
            .toString()
        val text = runCatching { signedPost("/novel/commentapi/comment/list/$vid/v1/", body) }
            .getOrNull() ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        // 风控拒绝回的是大写 Code/Message，只认小写会把 110001 当成解析失败
        val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
        if (code != 0) {
            Log.d("PadDm", "danmaku code=$code ${root.optString("Message")}")
            return null
        }
        val data = root.optJSONObject("data") ?: return null
        val info = data.optJSONObject("common_list_info")
        val items = mutableListOf<DmItem>()
        val arr = data.optJSONArray("data_list") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i)?.optJSONObject("comment") ?: continue
            val id = c.optString("comment_id")
            val t = when (val content = c.optJSONObject("common")?.opt("content")) {
                is JSONObject -> content.optString("text")
                is String -> content
                else -> ""
            }
            if (id.isEmpty() || t.isBlank()) continue
            items.add(
                DmItem(
                    id = id,
                    text = t,
                    offsetMs = c.optJSONObject("expand")?.optLong("offset_time", 0L) ?: 0L,
                ),
            )
        }
        val nextCursor = info?.optString("cursor").orEmpty()
        val nextStart = runCatching { JSONObject(nextCursor).optLong("end_offset_time", 0L) }
            .getOrDefault(0L)
        return DmWindow(
            items = items,
            hasMore = info?.optBoolean("has_more", false) ?: false,
            cursor = nextCursor,
            nextStart = nextStart,
        )
    }

    /**
     * 发一条弹幕（comment/add，data_type=20）。
     *
     * 与评论同端点，差别只有 data_type / commit_source 与 business_param
     * 里的 offset（时间轴毫秒）。未登录直接返回失败，由 UI 提示去登录。
     */
    fun sendDanmaku(vid: String, seriesId: String, text: String, offsetMs: Long): Boolean {
        if (!App.state.loggedIn || text.isBlank()) return false
        val body = JSONObject()
            .put("aid", 8662)
            .put(
                "business_param",
                JSONObject()
                    .put("book_id", seriesId)
                    .put("ignore_urge_rule", false)
                    .put("offset", offsetMs.coerceAtLeast(0))
                    .put(
                        "shark_param",
                        JSONObject()
                            .put("aid", "8662")
                            .put("type", "short_play")
                            .put("enter_from", "MainFragmentActivity")
                            .put("page_list", "MainFragmentActivity")
                            .put("previous_page", ""),
                    ),
            )
            .put("commit_source", 1500)
            .put("data_type", 20)
            .put("group_id", vid)
            .put("group_type", 30)
            .put("text", text.trim())
            .toString()
        val resp = runCatching { signedPost("/novel/commentapi/comment/add/v1/", body) }.getOrNull()
            ?: return false
        val root = runCatching { JSONObject(resp) }.getOrNull() ?: return false
        val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
        if (code != 0) Log.d("PadDm", "send code=$code ${root.optString("Message")}")
        return code == 0
    }

    // ---------------- 短信登录（passport 域） ----------------

    /** 登录走 passport 域，与业务接口（fqnovel）不是同一套域名，但同一张会员体系。 */
    const val PASSPORT_HOST = "https://novel.snssdk.com"

    /** passport 系 form 请求的 content-type（官方原值，含 charset）。 */
    const val FORM_CT = "application/x-www-form-urlencoded; charset=UTF-8"

    /** passport 响应：正文 + 原始 Set-Cookie 行。 */
    data class RawResp(val body: String, val cookies: List<String>)

    /**
     * passport 域 form 请求。
     *
     * 和业务接口有三点不同，都得单独处理：
     * 1. body 是 form-urlencoded（不是 JSON），签名按这份字节算，所以必须先拼好再签；
     * 2. content-type 要用官方那个带 charset 的 form 值（签名服务默认按 JSON 出）；
     * 3. **必须收 Set-Cookie** —— 登录会话（sessionid / x-tt-token）只在这里下发，
     *    漏了就等于没登录（业务接口会一直游客态）。
     */
    fun passportPost(path: String, form: String, cookie: String, query: JSONArray): RawResp? {
        val (url, headers) = signEndpoint(PASSPORT_HOST, path, query, form) ?: return null
        val conn = URL(url).open()
        try {
            conn.requestMethod = "POST"
            headers.keys().forEach { k ->
                if (!k.equals("Accept-Encoding", true) && !k.equals("Content-Type", true)) {
                    conn.setRequestProperty(k, headers.optString(k))
                }
            }
            conn.setRequestProperty("Content-Type", FORM_CT)
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (cookie.isNotEmpty()) conn.setRequestProperty("Cookie", cookie)
            conn.connectTimeout = 12_000
            conn.readTimeout = 25_000
            conn.doOutput = true
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val cookies = conn.headerFields["Set-Cookie"]?.toList().orEmpty()
            if (text.isEmpty()) error("passport 返回空内容（HTTP $code）")
            return RawResp(text, cookies)
        } finally {
            conn.disconnect()
        }
    }
}
