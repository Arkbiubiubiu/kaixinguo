package com.hongguotv.pad

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

object FreshHomeBootstrap {
    private const val IN_FLIGHT_TTL_MS = 15_000L
    private const val COMPLETED_CLAIM_TTL_MS = 3_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val firstFresh = CompletableDeferred<Unit>()

    private class Pending(
        val tabType: String,
        val startedAt: Long,
        val deferred: Deferred<FeedPage>,
    ) {
        @Volatile
        var completedAt: Long = 0L
    }

    private var pending: Pending? = null

    @Synchronized
    fun prime(tabType: String) {
        val now = System.currentTimeMillis()
        val old = pending
        if (old != null && old.tabType == tabType && claimable(old, now)) return
        old?.deferred?.cancel()
        val next = Pending(
            tabType = tabType,
            startedAt = now,
            deferred = scope.async {
                runInterruptible(Dispatchers.IO) {
                    Api.firstPage(tabType, refresh = true, deepen = false)
                }
            },
        )
        next.deferred.invokeOnCompletion {
            if (!next.deferred.isCancelled) next.completedAt = System.currentTimeMillis()
        }
        pending = next
    }

    @Synchronized
    fun take(tabType: String): Deferred<FeedPage>? {
        val item = pending ?: return null
        pending = null
        if (item.tabType != tabType || !claimable(item, System.currentTimeMillis())) {
            item.deferred.cancel()
            return null
        }
        return item.deferred
    }

    @Synchronized
    fun clearPending() {
        pending?.deferred?.cancel()
        pending = null
    }

    fun markFirstFresh() {
        firstFresh.complete(Unit)
    }

    suspend fun awaitFirstFresh(timeoutMs: Long = 8_000L) {
        withTimeoutOrNull(timeoutMs) { firstFresh.await() }
    }

    private fun claimable(item: Pending, now: Long): Boolean =
        if (item.deferred.isActive) {
            now - item.startedAt < IN_FLIGHT_TTL_MS
        } else {
            val doneAt = item.completedAt.takeIf { it > 0L } ?: item.startedAt
            now - doneAt < COMPLETED_CLAIM_TTL_MS
        }
}
