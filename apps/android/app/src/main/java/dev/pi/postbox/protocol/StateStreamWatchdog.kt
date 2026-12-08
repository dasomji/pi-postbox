package dev.pi.postbox.protocol

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One subscription, including its legacy probe. Activity may arrive on the blocking SSE reader. */
internal class StateStreamWatchdog(
    private val scope: CoroutineScope,
    private val monotonicTimeMs: () -> Long,
    private val probeHealth: suspend () -> Unit,
    private val onTimeout: () -> Unit
) : Closeable {
    private val lock = Any()
    private val openedAt = monotonicTimeMs()
    private var lastActivityAt = openedAt
    private var receivedState = false
    private var sawKeepalive = false
    private var legacyDeadline: Long? = null
    private var closed = false
    private var observation = 0L
    private var job: Job? = null

    init { synchronized(lock) { arm() } }

    fun onState() = synchronized(lock) {
        if (closed) return@synchronized
        receivedState = true
        observeActivity()
    }

    fun onKeepalive() = synchronized(lock) {
        if (closed) return@synchronized
        sawKeepalive = true
        legacyDeadline = null
        observeActivity()
    }

    private fun observeActivity() {
        lastActivityAt = monotonicTimeMs()
        arm()
    }

    // Called with lock held. Cancelling also cancels a whole-body, bounded health probe.
    private fun arm() {
        val observed = ++observation
        job?.cancel()
        val deadline = legacyDeadline
            ?: (if (receivedState) lastActivityAt else openedAt) + SILENCE_TIMEOUT_MS
        job = scope.launch {
            // Use the monotonic deadline even when dispatch was delayed (e.g. device resume).
            delay((deadline - monotonicTimeMs()).coerceAtLeast(0))
            val probe = synchronized(lock) {
                if (closed || observed != observation) return@launch
                receivedState && !sawKeepalive && legacyDeadline == null
            }
            val healthyLegacy = if (probe) {
                try {
                    withTimeoutOrNull(LEGACY_PROBE_TIMEOUT_MS) { probeHealth(); true } == true
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    false
                }
            } else false
            synchronized(lock) {
                // A late probe cannot exempt a subscription that has since shown keepalives.
                if (closed || observed != observation) return@launch
                if (healthyLegacy) {
                    // Health can succeed on a different socket/path. Never exempt a silent
                    // subscription forever, even if subsequent state events arrive.
                    legacyDeadline = monotonicTimeMs() + LEGACY_RECONNECT_MS
                    job = null
                    arm()
                } else {
                    closed = true
                    onTimeout()
                }
            }
        }
    }

    override fun close() = synchronized(lock) {
        closed = true
        ++observation
        job?.cancel()
        job = null
    }

    companion object {
        const val SILENCE_TIMEOUT_MS = 45_000L
        const val LEGACY_PROBE_TIMEOUT_MS = 4_000L
        const val LEGACY_RECONNECT_MS = 180_000L
    }
}
