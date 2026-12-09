package com.yyh.aiphone.asr

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One-shot request/result bridge between whoever opens the capture UI (later the Bixby
 * trigger/service) and [AsrCaptureActivity]. Results are delivered exactly once per request;
 * a late or duplicate publish cannot complete an already completed request.
 *
 * Entries are removed by [await] when it returns or times out. A result published before the
 * caller starts awaiting is retained in the deferred, so the common "launch activity then await"
 * race is safe.
 */
object VoiceTriggerBus {

    private const val STALE_COMPLETED_MS = 60_000L
    private const val ABANDONED_REQUEST_MS = 10 * 60_000L

    private data class PendingRequest(
        val source: VoiceSource,
        val deferred: CompletableDeferred<VoiceResult>,
        val createdAt: Long,
    )

    private val pending = ConcurrentHashMap<String, PendingRequest>()
    private val _lastResult = MutableStateFlow<VoiceResult?>(null)

    /** Last accepted result. Useful for UI/debug; not a delivery mechanism. */
    val lastResult: StateFlow<VoiceResult?> = _lastResult.asStateFlow()

    fun newRequest(source: VoiceSource): String {
        cleanupStale()
        val requestId = UUID.randomUUID().toString()
        pending[requestId] = PendingRequest(
            source = source,
            deferred = CompletableDeferred(),
            createdAt = System.currentTimeMillis(),
        )
        return requestId
    }

    /**
     * Waits for [requestId] up to [timeoutMs]. Returns null when the request is unknown or the
     * timeout elapsed; the pending entry is removed in both cases.
     */
    suspend fun await(requestId: String, timeoutMs: Long): VoiceResult? {
        val request = pending[requestId] ?: return null
        return try {
            withTimeoutOrNull(timeoutMs) { request.deferred.await() }
        } finally {
            pending.remove(requestId, request)
        }
    }

    fun publish(result: VoiceResult) {
        val request = pending[result.requestId]
        if (request == null) {
            // Late result after await() timed out or after the entry was consumed. Still expose it
            // through lastResult, but there is no waiter to complete.
            _lastResult.value = result
            return
        }
        if (request.deferred.isCompleted) return
        if (request.deferred.complete(result)) {
            _lastResult.value = result
        }
    }

    fun cancelRequest(requestId: String) {
        val request = pending[requestId] ?: return
        if (request.deferred.isCompleted) return
        val result = VoiceResult.Cancelled(requestId, "请求已取消")
        if (request.deferred.complete(result)) {
            _lastResult.value = result
        }
    }

    internal fun pendingRequestCount(): Int = pending.size

    internal fun resetForTest() {
        pending.clear()
        _lastResult.value = null
    }

    private fun cleanupStale() {
        val now = System.currentTimeMillis()
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val age = now - entry.createdAt
            if (age > ABANDONED_REQUEST_MS ||
                (entry.deferred.isCompleted && age > STALE_COMPLETED_MS)
            ) {
                iterator.remove()
            }
        }
    }
}
