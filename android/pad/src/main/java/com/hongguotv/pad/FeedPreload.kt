package com.hongguotv.pad

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 刷剧预载：在后台准备当前活跃窗口里的详情、档位和解密代理头部。
 *
 * 约束：
 * - 只复用当前刷剧窗口里的任务/结果，窗口外立即取消或关闭；离开刷剧时 [clear] 会清空全部状态。
 * - 低内存电视自动缩小窗口和完整预载数量，避免为了下一部把正在看的这一部挤掉。
 * - 同一部剧同一时间只跑一个任务；完整预载会接管正在跑的轻量任务，避免重复请求。
 * - 解不了的片源记进 dead，当前会话内不再重复尝试。
 */
object FeedPreload {

    class Ready(
        val seriesId: String,
        val info: PlayInfo,
        val remote: RemoteVideo,
        val tiers: List<PlayTier> = emptyList(),
    )

    data class Budget(val ahead: Int, val fullCount: Int, val lowMemory: Boolean)

    /** 普通设备默认往后预载几部（实际以运行时内存预算为准）。 */
    const val AHEAD = 4
    /** 其中前几部做完整预载；其余只拉本次详情。 */
    const val FULL_COUNT = 2

    private const val LOW_MEMORY_AHEAD = 2
    private const val LOW_MEMORY_FULL_COUNT = 1
    private const val LOW_MEMORY_MAX_AHEAD = 2
    private const val NORMAL_MAX_AHEAD = 8
    private const val LOW_MEMORY_TOTAL_BYTES = 4L * 1024 * 1024 * 1024
    private const val LOW_MEMORY_AVAIL_BYTES = 768L * 1024 * 1024
    private const val NORMAL_DELAY_MS = 1_500L
    private const val WARM_DELAY_MS = 1_200L
    private const val TAKE_TIMEOUT_MS = 6_000L

    private class InFlight(
        val token: Long,
        val full: Boolean,
        val slot: CompletableDeferred<Ready?>,
        val job: Job,
    ) {
        @Volatile
        var started: Boolean = false
    }

    private data class Built(
        val ready: Ready?,
        val unsupported: Boolean = false,
    )

    private sealed interface TakeState {
        class Found(val ready: Ready) : TakeState
        class Waiting(val task: InFlight) : TakeState
        class CancelUnstarted(val task: InFlight) : TakeState
        data object Missing : TakeState
    }

    private val ready = LinkedHashMap<String, Ready>()
    private val dead = HashSet<String>()
    private val inFlight = LinkedHashMap<String, InFlight>()
    private val retiring = HashMap<String, MutableList<Job>>()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var windowIds: Set<String> = emptySet()
    private var nextToken = 0L

    /** 运行时内存预算：低端电视自动降级，不依赖容易误判的网络状态。 */
    fun isLowMemoryDevice(): Boolean {
        val context = runCatching { Store.appContext }.getOrNull() ?: return false
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching false
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            am.isLowRamDevice ||
                info.lowMemory ||
                info.totalMem in 1L..LOW_MEMORY_TOTAL_BYTES ||
                info.availMem in 1L..LOW_MEMORY_AVAIL_BYTES
        }.getOrDefault(false)
    }

    fun currentBudget(): Budget =
        if (isLowMemoryDevice()) {
            Budget(ahead = LOW_MEMORY_AHEAD, fullCount = LOW_MEMORY_FULL_COUNT, lowMemory = true)
        } else {
            Budget(ahead = AHEAD, fullCount = FULL_COUNT, lowMemory = false)
        }

    /** 后续集预取上限：普通设备最多 8 集，低内存电视自动压到 2 集。 */
    fun adaptiveEpisodePrefetch(requested: Int): Int {
        val cap = if (isLowMemoryDevice()) LOW_MEMORY_MAX_AHEAD else NORMAL_MAX_AHEAD
        return requested.coerceIn(1, cap)
    }

    /**
     * 从 cards 的第 from 个开始，向后预载当前预算内的剧。
     * 窗口包含当前项，防止正在播放或刚取走预载的当前项被误关。
     */
    fun request(cards: List<SeriesCard>, from: Int) {
        val budget = currentBudget()
        val current = cards.getOrNull(from - 1)?.seriesId?.takeIf { it.isNotBlank() }
        val upcoming = cards.drop(from.coerceAtLeast(0))
            .asSequence()
            .map { it.seriesId }
            .filter { it.isNotBlank() }
            .distinct()
            .take(budget.ahead)
            .toList()
        val ids = buildList {
            if (current != null) add(current)
            addAll(upcoming)
        }.distinct()
        val fullById = ids.withIndex().associate { (index, id) -> id to (index < budget.fullCount) }
        updateWindow(ids, fullById, NORMAL_DELAY_MS)
    }

    /** 启动时预热：只把这一部放进窗口并立即准备。 */
    fun warm(seriesId: String) {
        if (seriesId.isBlank()) return
        updateWindow(listOf(seriesId), mapOf(seriesId to true), WARM_DELAY_MS)
    }

    /**
     * 取走已经准备好的结果；没有准备好就等当前窗口里的同一任务。
     * 超时会取消任务并返回 null，让调用方走正常取流，避免旧任务随后再占一路连接。
     */
    suspend fun takeOrAwait(seriesId: String, timeoutMs: Long = TAKE_TIMEOUT_MS): Ready? {
        if (seriesId.isBlank()) return null
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            val state = synchronized(lock) {
                ready.remove(seriesId)?.let { return@synchronized TakeState.Found(it) }
                    ?: inFlight[seriesId]?.let { task ->
                        if (task.started) {
                            TakeState.Waiting(task)
                        } else {
                            // 还在起播延迟里，没有任何网络工作可复用；直接交回正常取流更快。
                            inFlight.remove(seriesId)
                            retireLocked(seriesId, task.job)
                            TakeState.CancelUnstarted(task)
                        }
                    }
                    ?: TakeState.Missing
            }
            when (state) {
                is TakeState.Found -> return state.ready
                is TakeState.CancelUnstarted -> {
                    state.task.job.cancel()
                    state.task.slot.complete(null)
                    return null
                }
                TakeState.Missing -> return null
                is TakeState.Waiting -> {
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) return abandon(seriesId)
                    val got = withTimeoutOrNull(remainingMs) { state.task.slot.await() }
                    if (got != null) {
                        val claimed = synchronized(lock) {
                            if (ready[seriesId] === got) ready.remove(seriesId) else null
                        }
                        if (claimed != null) return claimed
                        return null
                    }
                    if (System.nanoTime() >= deadline) return abandon(seriesId)
                    val next = synchronized(lock) { inFlight[seriesId] }
                    if (next == null || next.token == state.task.token) return null
                    // 任务被完整预载升级替换了，继续等新任务，但共用同一个总超时。
                }
            }
        }
    }

    /** 同步取走已准备好的结果；兼容旧调用。 */
    fun take(seriesId: String): Ready? = synchronized(lock) { ready.remove(seriesId) }

    /** 离开刷剧/切分类时调用：取消在途/待回收任务、关闭代理连接并清空窗口状态。 */
    fun clear() {
        val toCancel = ArrayList<InFlight>()
        val toCancelJobs = LinkedHashSet<Job>()
        val toClose = ArrayList<Ready>()
        synchronized(lock) {
            windowIds = emptySet()
            inFlight.forEach { (id, task) ->
                retireLocked(id, task.job)
                toCancel.add(task)
                toCancelJobs.add(task.job)
            }
            inFlight.clear()
            // 升级/移出窗口后留下的旧任务可能还在阻塞网络 IO 中；
            // 离开刷剧时也必须取消，否则会继续占用 PrefetchGuard 的并发槽。
            retiring.values.forEach { toCancelJobs.addAll(it) }
            toClose.addAll(ready.values)
            ready.clear()
            dead.clear()
        }
        toCancelJobs.forEach { it.cancel() }
        toCancel.forEach { it.slot.complete(null) }
        toClose.forEach { runCatching { it.remote.close() } }
    }

    private fun updateWindow(
        orderedIds: List<String>,
        fullById: Map<String, Boolean>,
        initialDelayMs: Long,
    ) {
        val toClose = ArrayList<Ready>()
        val toCancel = ArrayList<InFlight>()

        synchronized(lock) {
            val nextWindow = orderedIds.toSet()
            windowIds = nextWindow

            val readyIt = ready.entries.iterator()
            while (readyIt.hasNext()) {
                val entry = readyIt.next()
                if (entry.key !in nextWindow) {
                    toClose.add(entry.value)
                    readyIt.remove()
                }
            }

            val flightIt = inFlight.entries.iterator()
            while (flightIt.hasNext()) {
                val entry = flightIt.next()
                if (entry.key !in nextWindow) {
                    retireLocked(entry.key, entry.value.job)
                    toCancel.add(entry.value)
                    flightIt.remove()
                }
            }

            for (id in orderedIds) {
                if (id in dead || ready.containsKey(id)) continue
                val wantFull = fullById[id] == true
                val existing = inFlight[id]
                if (existing != null) {
                    if (existing.full || !wantFull) continue
                    inFlight.remove(id)
                    retireLocked(id, existing.job)
                    toCancel.add(existing)
                }

                val slot = CompletableDeferred<Ready?>()
                val token = ++nextToken
                val previousJobs = pendingRetiringLocked(id)
                val delayMs = if (previousJobs.isEmpty()) initialDelayMs else 0L
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    runTask(id, token, wantFull, slot, delayMs, previousJobs)
                }
                inFlight[id] = InFlight(token, wantFull, slot, job)
            }

            // 先取消被替换/移出窗口的旧任务，再启动新任务；
            // 升级任务会 join 旧任务，确保 PrefetchGuard 的同 key 去重槽已经释放。
            toCancel.forEach {
                it.job.cancel()
                it.slot.complete(null)
            }
            inFlight.values.forEach { it.job.start() }
        }

        toClose.forEach { runCatching { it.remote.close() } }
    }

    private suspend fun runTask(
        seriesId: String,
        token: Long,
        full: Boolean,
        slot: CompletableDeferred<Ready?>,
        initialDelayMs: Long,
        previousJobs: List<Job>,
    ) {
        var ownedReady: Ready? = null
        try {
            for (job in previousJobs) {
                job.join()
                currentCoroutineContext().ensureActive()
            }
            if (initialDelayMs > 0L) delay(initialDelayMs)
            currentCoroutineContext().ensureActive()

            val active = synchronized(lock) {
                val task = inFlight[seriesId]
                if (task?.token == token) {
                    task.started = true
                    true
                } else {
                    false
                }
            }
            if (!active) return

            val built = try {
                build(seriesId, full)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            ownedReady = built?.ready
            currentCoroutineContext().ensureActive()

            val builtReady = ownedReady
            if (builtReady != null) {
                var oldReady: Ready? = null
                val accepted = synchronized(lock) {
                    if (!isCurrentLocked(seriesId, token)) {
                        false
                    } else {
                        oldReady = ready.put(seriesId, builtReady)
                        slot.complete(builtReady)
                        true
                    }
                }
                if (accepted) ownedReady = null
                oldReady?.let { runCatching { it.remote.close() } }
            } else {
                if (built?.unsupported == true) {
                    synchronized(lock) {
                        if (isCurrentLocked(seriesId, token)) dead.add(seriesId)
                    }
                }
                slot.complete(null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            slot.complete(null)
        } finally {
            ownedReady?.let { runCatching { it.remote.close() } }
            synchronized(lock) {
                if (inFlight[seriesId]?.token == token) inFlight.remove(seriesId)
            }
            if (!slot.isCompleted) slot.complete(null)
        }
    }

    private fun isCurrentLocked(seriesId: String, token: Long): Boolean =
        inFlight[seriesId]?.token == token && seriesId in windowIds

    private fun retireLocked(seriesId: String, job: Job) {
        if (job.isCompleted) return
        val jobs = retiring.getOrPut(seriesId) { ArrayList() }
        if (jobs.any { it === job }) return
        jobs.add(job)
        job.invokeOnCompletion {
            synchronized(lock) {
                val current = retiring[seriesId] ?: return@invokeOnCompletion
                current.remove(job)
                if (current.isEmpty()) retiring.remove(seriesId)
            }
        }
    }

    private fun pendingRetiringLocked(seriesId: String): List<Job> =
        retiring[seriesId]?.filterNot { it.isCompleted }.orEmpty()

    private fun abandon(seriesId: String): Ready? {
        var readyHit: Ready? = null
        var task: InFlight? = null
        synchronized(lock) {
            readyHit = ready.remove(seriesId)
            if (readyHit == null) {
                task = inFlight.remove(seriesId)
                task?.let { retireLocked(seriesId, it.job) }
            }
        }
        task?.let {
            it.job.cancel()
            it.slot.complete(null)
        }
        return readyHit
    }

    private suspend fun build(seriesId: String, full: Boolean): Built? =
        PrefetchGuard.prefetch("preload:$seriesId") {
            val detail = if (full) {
                runInterruptible(Dispatchers.IO) { Api.ensureDetailCurrent(seriesId) }
            } else {
                runInterruptible(Dispatchers.IO) { Api.fetchSeriesDetailFresh(seriesId) }
            } ?: return@prefetch null
            currentCoroutineContext().ensureActive()
            if (!full) return@prefetch Built(null)

            val episode = detail.episodes.firstOrNull() ?: return@prefetch null
            if (Store.isUnsupported(episode.vid)) {
                return@prefetch Built(null, unsupported = true)
            }

            val tiers = runInterruptible(Dispatchers.IO) { PlaybackApi.tiers(episode.vid) }
            currentCoroutineContext().ensureActive()
            val picked = tiers.filter { it.playable }.firstOrNull()
            var info = picked?.toPlayInfo()
            if (info == null) {
                info = try {
                    runInterruptible(Dispatchers.IO) { PlaybackApi.play(episode.vid, 1004, 0) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                } ?: return@prefetch null
            }
            currentCoroutineContext().ensureActive()

            var created: RemoteVideo? = null
            try {
                val remote = RemoteVideo(info)
                created = remote
                try {
                    runInterruptible(Dispatchers.IO) {
                        remote.prepare(warmLastBlock = false)
                    }
                } catch (_: UnsupportedCodecException) {
                    currentCoroutineContext().ensureActive()
                    return@prefetch Built(null, unsupported = true)
                }
                currentCoroutineContext().ensureActive()
                val result = Ready(seriesId, info, remote, tiers)
                created = null
                Built(result)
            } finally {
                created?.let { runCatching { it.close() } }
            }
        }
}
