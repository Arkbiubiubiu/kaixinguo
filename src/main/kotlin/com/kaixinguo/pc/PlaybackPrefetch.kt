package com.kaixinguo.pc

import com.hongguotv.pad.Api
import com.hongguotv.pad.PlaybackApi
import com.hongguotv.pad.Episode
import com.hongguotv.pad.Log
import com.hongguotv.pad.PlayInfo
import com.hongguotv.pad.PlayTier
import com.hongguotv.pad.RemoteVideo
import com.hongguotv.pad.StreamProxy
import com.hongguotv.pad.UnsupportedCodecException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 连播预取（设置页「连播预取集数」的真正执行者）。
 *
 * 切集有两段固定等待：
 *   1. 拿直链 —— 签名服务 + playinfo 一次往返（几百毫秒）
 *   2. 下头部 —— CDN 拉 1MB 分片、解密 moov（最慢的一段，网络差时到秒级）
 *
 * 起播后在后台按设置往后预取 N 集：**全部集**把 1、2 都做掉（1MB/集），
 * 只给「下一集」预热头部（多点内存、多一点流量换真正的秒切）。
 *
 * 边界：
 * - 直链有时效，超过 [MAX_AGE_MS] 的条目直接丢掉，宁可再生也不播过期地址
 * - 每个条目只有一个本地代理端口；take 出去即从池里移除，不许两个消费者抢
 * - 离开播放页整批释放（代理关掉、socket 关闭），不给后台留线程
 */
object PlaybackPrefetch {

    /** 一集的预取结果。remote/proxy 可能为空（只预取了直链，没预热头部）。 */
    class Entry(
        val vid: String,
        val height: Int,
        val info: PlayInfo,
        val tiers: List<PlayTier>,
        val remote: RemoteVideo?,
        val proxy: StreamProxy?,
        val at: Long,
        /** 头部/转换是否已经做过（只有直链的条目为 false，轮到它时会升级） */
        val headDone: Boolean = false,
    ) {
        fun release() {
            runCatching { proxy?.stop() }
            runCatching { remote?.close() }
        }
    }

    /** 直链有效期保守取 8 分钟：短剧一集 2~5 分钟，连看多集 / 暂停几分钟回来也够用。
     *  （依赖上游直链有效期；take() 取用时仍会再判一次时效，过期则丢弃重取，绝不播过期地址。） */
    private const val MAX_AGE_MS = 8 * 60_000L

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    /** 取出一集（取出即出池）。过期条目就地释放并返回 null。 */
    fun take(vid: String): Entry? {
        val e = synchronized(lock) { entries.remove(vid) } ?: return null
        if (System.currentTimeMillis() - e.at > MAX_AGE_MS) {
            e.release()
            return null
        }
        return e
    }

    /** 丢掉已过期（超过 MAX_AGE_MS）的条目：暂停/空闲几分钟后恢复时先清理再重热，避免留下过期地址。 */
    fun dropExpired() {
        val now = System.currentTimeMillis()
        val dropped = ArrayList<Entry>()
        synchronized(lock) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val e = it.next().value
                if (now - e.at > MAX_AGE_MS) {
                    it.remove()
                    dropped += e
                }
            }
        }
        dropped.forEach { it.release() }
    }

    /** 只保留 [keep] 里的集，其余释放。 */
    fun retain(keep: Set<String>) {
        val dropped = ArrayList<Entry>()
        synchronized(lock) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val (vid, e) = it.next()
                if (vid !in keep) {
                    it.remove()
                    dropped += e
                }
            }
        }
        dropped.forEach { it.release() }
    }

    /** 离开播放页：全部释放。 */
    fun clear() {
        val all = synchronized(lock) { entries.values.toList().also { entries.clear() } }
        all.forEach { it.release() }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun contains(vid: String): Boolean = synchronized(lock) { entries.containsKey(vid) }

    /**
     * 从第 [fromIndex] 集（1-based，含）开始预取 [count] 集。
     *
     * @param prepareHeadFor  哪一集需要连头部一起预热（通常就是下一集）；传 -1 表示都不预热
     * @param prepareHeadFor2 第二集也要预热头部就传它（传 -1 表示无）；让前 2 集都做到「直链+头部」秒切
     */
    suspend fun warm(
        episodes: List<Episode>,
        fromIndex: Int,
        count: Int,
        maxHeight: Int,
        prepareHeadFor: Int = fromIndex,
        prepareHeadFor2: Int = -1,
    ) {
        if (count <= 0 || episodes.isEmpty()) return
        val end = minOf(episodes.size, fromIndex + count - 1)
        if (fromIndex > end) return
        val keep = (fromIndex..end).map { episodes[it - 1].vid }.toSet()
        retain(keep)

        for (i in fromIndex..end) {
            val ep = episodes.getOrNull(i - 1) ?: break
            val head = i == prepareHeadFor || i == prepareHeadFor2
            // 已经在池里的条目：如果轮到它是「下一集」了，但当初只拉了直链，
            // 这里要补做头部/转换（以前直接 continue，导致 35 集这种 VVC
            // 到切集那一刻才现场转换，看起来就是「跳一下、卡一下」）。
            val existing = synchronized(lock) { entries[ep.vid] }
            if (existing != null) {
                if (!head || existing.headDone) continue
                synchronized(lock) { entries.remove(ep.vid) }
                existing.release()
                Log.d("Prefetch", "第 ${ep.index} 集升级为「直链 + 头部」")
            }
            var built: Entry? = null
            val ok = PrefetchGate.guard("pf:${ep.vid}") {
                built = withContext(Dispatchers.IO) { build(ep.vid, maxHeight, head) }
                built != null
            }
            val entry = if (ok) built else null
            if (entry == null) {
                Log.d("Prefetch", "第 ${ep.index} 集预取失败（忽略/退避中，切集时走正常流程）")
                continue
            }
            synchronized(lock) {
                // 预取期间可能已经被切走/清空了，多出来的就地释放
                if (entries.containsKey(entry.vid)) {
                    entry.release()
                } else {
                    entries[entry.vid] = entry
                    Log.d(
                        "Prefetch",
                        "已预取第 ${ep.index} 集 · ${entry.height}p" +
                            if (head) "（直链 + 头部）" else "（直链）",
                    )
                }
            }
            // 一次只做一个，集与集之间让一下带宽，别和正在播的那一路抢
            if (i < end) delay(250)
        }
    }

    /**
     * 脱离预取池直接准备一集（含头部/代理）。用于无缝预热的设置变化重建，
     * 或预取池尚未产出下一集时补齐；仍走统一并发闸门。
     */
    suspend fun buildDetached(vid: String, maxHeight: Int): Entry? {
        var built: Entry? = null
        return try {
            val ok = PrefetchGate.guard("pf:$vid") {
                built = withContext(Dispatchers.IO) { build(vid, maxHeight, prepareHead = true) }
                built != null
            }
            if (ok) built else null
        } catch (t: Throwable) {
            built?.release()
            throw t
        }
    }

    private fun build(vid: String, maxHeight: Int, prepareHead: Boolean): Entry? = runCatching {
        var tiers = PlaybackApi.tiers(vid)
        // 全 VVC 的集：非优先级请求会返回 202 并排进服务端转码 job。
        // 下一集（要预热头部的那集）值得等 job 完成后再取档位；
        // 后面的集只短等，别把串行预取队列堵死。
        if (tiers.isEmpty()) {
            val job = PlaybackApi.pendingJob(vid)
            if (job != null && PlaybackApi.awaitTranscode(job, if (prepareHead) 90_000L else 8_000L)) {
                PlaybackApi.clearPendingJob(vid)
                tiers = PlaybackApi.tiers(vid)
            }
        }
        // 始终最高档（服务端只回 1 档=最高；不再按用户上限过滤）
        val picked = tiers.maxByOrNull { it.height }
        val info = picked?.toPlayInfo() ?: PlaybackApi.play(vid, 1004)
        if (!prepareHead) {
            return@runCatching Entry(
                vid, info.height, info, tiers, null, null, System.currentTimeMillis(),
                headDone = false,
            )
        }
        val remote = RemoteVideo(info)
        try {
            // 预取的那一集不预热尾块：省 1MB，别跟正在播的抢带宽
            remote.prepare(warmLastBlock = false)
        } catch (t: UnsupportedCodecException) {
            runCatching { remote.close() }
            throw t
        } catch (t: Throwable) {
            runCatching { remote.close() }
            throw t
        }
        val proxy = StreamProxy(remote)
        proxy.start()
        Entry(
            vid, info.height, info, tiers, remote, proxy, System.currentTimeMillis(),
            headDone = true,
        )
    }.getOrNull()
}
