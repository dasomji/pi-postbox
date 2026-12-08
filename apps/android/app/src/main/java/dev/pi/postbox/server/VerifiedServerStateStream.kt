package dev.pi.postbox.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.pi.postbox.onboarding.*
import dev.pi.postbox.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Saved endpoints are health-checked independently before opening their state stream. */
class VerifiedServerStateStream(
    private val baseUrl: String,
    private val delegate: PostboxStateStream = OkHttpPostboxStateStream(baseUrl),
    private val verifier: PostboxHealthVerifier = OkHttpPostboxHealthVerifier()
) : PostboxStateStream {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updates = MutableSharedFlow<PostboxStateStreamStatus>(replay = 1, extraBufferCapacity = 16)
    override val states: SharedFlow<PostboxStateStreamStatus> = updates
    var health by mutableStateOf<HealthVerificationResult.Valid?>(null)
        private set
    private var job: Job? = null
    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            updates.emit(PostboxStateStreamStatus.Connecting)
            while (isActive) {
                when (val result = verifier.verify(baseUrl)) {
                    is HealthVerificationResult.Valid -> {
                        health = result
                        coroutineScope {
                            launch(start = CoroutineStart.UNDISPATCHED) { delegate.states.collect { updates.emit(it) } }
                            delegate.start()
                            awaitCancellation()
                        }
                    }
                    is HealthVerificationResult.IncompatibleProtocol -> {
                        updates.emit(PostboxStateStreamStatus.IncompatibleProtocol(result.mismatch))
                        return@launch
                    }
                    else -> {
                        updates.emit(PostboxStateStreamStatus.Reconnecting("Server unavailable; retrying health check"))
                        delay(1_000)
                    }
                }
            }
        }
    }
    override fun close() { job?.cancel(); job = null; delegate.close(); updates.tryEmit(PostboxStateStreamStatus.Disconnected("Paused")) }
}
