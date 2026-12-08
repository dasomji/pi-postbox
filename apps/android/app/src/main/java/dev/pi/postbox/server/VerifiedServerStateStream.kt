package dev.pi.postbox.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.pi.postbox.onboarding.HealthVerificationResult
import dev.pi.postbox.onboarding.OkHttpPostboxHealthVerifier
import dev.pi.postbox.onboarding.PostboxHealthVerifier
import dev.pi.postbox.protocol.OkHttpPostboxStateStream
import dev.pi.postbox.protocol.PostboxStateStream
import dev.pi.postbox.protocol.PostboxStateStreamStatus
import dev.pi.postbox.protocol.ProtocolMismatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

internal class ServerRetryBackoff(private val jitter: (Long) -> Long = { Random.nextLong(it * 3 / 4, it + 1) }) {
    private var next = 1_000L
    fun nextDelayMs(): Long {
        val delay = jitter(next).coerceIn(1, 30_000)
        next = (next * 2).coerceAtMost(30_000)
        return delay
    }
    fun reset() { next = 1_000 }
}

/** Each endpoint rechecks health after failures, including protocol upgrades, with bounded backoff. */
class VerifiedServerStateStream(
    private val baseUrl: String,
    private val delegate: PostboxStateStream = OkHttpPostboxStateStream(baseUrl),
    private val verifier: PostboxHealthVerifier = OkHttpPostboxHealthVerifier(),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryJitter: (Long) -> Long = { Random.nextLong(it * 3 / 4, it + 1) },
    private val onMismatch: (ProtocolMismatch) -> Unit = {},
    private val onVerifiedHealth: (HealthVerificationResult.Valid) -> Unit = {},
    private val onCompatibleState: () -> Unit = {}
) : PostboxStateStream {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val updates = MutableSharedFlow<PostboxStateStreamStatus>(replay = 1, extraBufferCapacity = 16)
    override val states: SharedFlow<PostboxStateStreamStatus> = updates
    var health by mutableStateOf<HealthVerificationResult.Valid?>(null)
        private set
    private var job: Job? = null
    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            val backoff = ServerRetryBackoff(retryJitter)
            updates.emit(PostboxStateStreamStatus.Connecting)
            while (isActive) {
                val result = verifier.verify(baseUrl)
                if (!isActive) break
                when (result) {
                    is HealthVerificationResult.Valid -> {
                        health = result
                        runCatching { onVerifiedHealth(result) }
                        coroutineScope {
                            val observation = async(start = CoroutineStart.UNDISPATCHED) {
                                delegate.states.first { status ->
                                    updates.emit(status)
                                    if (status is PostboxStateStreamStatus.Connected) {
                                        backoff.reset()
                                        runCatching { onCompatibleState() }
                                    }
                                    if (status is PostboxStateStreamStatus.IncompatibleProtocol) runCatching { onMismatch(status.mismatch) }
                                    status is PostboxStateStreamStatus.IncompatibleProtocol
                                }
                            }
                            delegate.start()
                            observation.await()
                        }
                        delegate.close()
                    }
                    is HealthVerificationResult.IncompatibleProtocol -> {
                        updates.emit(PostboxStateStreamStatus.IncompatibleProtocol(result.mismatch))
                        runCatching { onMismatch(result.mismatch) }
                    }
                    else -> updates.emit(PostboxStateStreamStatus.Reconnecting("Server unavailable; retrying health check"))
                }
                delay(backoff.nextDelayMs())
            }
        }
    }
    override fun close() {
        job?.cancel(); job = null; delegate.close()
        updates.tryEmit(PostboxStateStreamStatus.Disconnected("Paused"))
    }
}
