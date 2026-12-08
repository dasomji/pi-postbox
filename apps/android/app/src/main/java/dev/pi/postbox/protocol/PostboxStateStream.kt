package dev.pi.postbox.protocol

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

interface PostboxStateStream : Closeable {
    val states: SharedFlow<PostboxStateStreamStatus>
    fun start()
}

sealed class PostboxStateStreamStatus {
    data object Connecting : PostboxStateStreamStatus()
    data class Connected(val latestState: StateSnapshot) : PostboxStateStreamStatus()
    data class Reconnecting(val reason: String, val latestState: StateSnapshot? = null) : PostboxStateStreamStatus()
    data class Disconnected(val reason: String, val latestState: StateSnapshot? = null) : PostboxStateStreamStatus()
    data class IncompatibleProtocol(val mismatch: ProtocolMismatch) : PostboxStateStreamStatus()
}

class OkHttpPostboxStateStream internal constructor(
    baseUrl: String,
    private val newCall: (Request) -> StateStreamCall,
    private val reconnectDelayMs: Long,
    private val compatibilityGate: ProtocolCompatibilityGate,
    dispatcher: CoroutineDispatcher,
    private val monotonicTimeMs: () -> Long,
    private val probeHealth: suspend () -> Unit
) : PostboxStateStream {
    constructor(
        baseUrl: String,
        client: OkHttpClient = defaultStateStreamHttpClient(),
        reconnectDelayMs: Long = 1_000L,
        compatibilityGate: ProtocolCompatibilityGate = ProtocolCompatibilityGate(),
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        monotonicTimeMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    ) : this(
        baseUrl, { OkHttpStateStreamCall(client, it) }, reconnectDelayMs, compatibilityGate,
        dispatcher, monotonicTimeMs,
        probeHealth = stateStreamHealthProbe(baseUrl, client, compatibilityGate)
    )
    private val eventsUrl: HttpUrl = baseUrl.toPostboxBaseUrl().withPathSegments(listOf("api", "state", "events"))
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableStates = MutableSharedFlow<PostboxStateStreamStatus>(
        replay = 1,
        extraBufferCapacity = 16
    )
    private val lifecycleLock = Any()
    private var streamJob: Job? = null
    @Volatile private var closed = false
    @Volatile private var currentCall: StateStreamCall? = null
    @Volatile private var latestStatus: PostboxStateStreamStatus = PostboxStateStreamStatus.Connecting

    override val states: SharedFlow<PostboxStateStreamStatus> = mutableStates

    init {
        emitStatus(PostboxStateStreamStatus.Connecting)
    }

    override fun start() {
        synchronized(lifecycleLock) {
            if (streamJob?.isActive == true) return
            closed = false
            streamJob = scope.launch {
                var latestState: StateSnapshot? = null
                while (isActive && !closed) {
                    emitStatus(
                        latestState?.let { PostboxStateStreamStatus.Reconnecting(reason = "Reconnecting", latestState = it) }
                            ?: PostboxStateStreamStatus.Connecting
                    )

                    val result = openAndConsumeEvents()
                    currentCoroutineContext().ensureActive()
                    latestState = result.latestState ?: latestState

                    if (result.mismatch != null) {
                        emitStatus(PostboxStateStreamStatus.IncompatibleProtocol(result.mismatch))
                        break
                    }

                    if (closed || !isActive) break
                    emitStatus(
                        PostboxStateStreamStatus.Reconnecting(
                            reason = result.reason,
                            latestState = latestState
                        )
                    )
                    delay(reconnectDelayMs)
                }
            }
        }
    }

    override fun close() {
        val callToCancel: StateStreamCall?
        val jobToCancel: Job?
        synchronized(lifecycleLock) {
            closed = true
            callToCancel = currentCall
            jobToCancel = streamJob
            streamJob = null
        }
        callToCancel?.cancel()
        jobToCancel?.cancel()
        val latest = when (val status = latestStatus) {
            is PostboxStateStreamStatus.Connected -> status.latestState
            is PostboxStateStreamStatus.Reconnecting -> status.latestState
            is PostboxStateStreamStatus.Disconnected -> status.latestState
            is PostboxStateStreamStatus.IncompatibleProtocol -> null
            PostboxStateStreamStatus.Connecting -> null
        }
        emitStatus(PostboxStateStreamStatus.Disconnected("closed", latest))
    }

    private fun emitStatus(status: PostboxStateStreamStatus) {
        latestStatus = status
        mutableStates.tryEmit(status)
    }

    private suspend fun openAndConsumeEvents(): StreamReadResult = coroutineScope {
        val request = Request.Builder()
            .url(eventsUrl)
            .header("Accept", "text/event-stream")
            .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
            .get()
            .build()

        val context = currentCoroutineContext()
        context.ensureActive()
        val call = newCall(request)
        synchronized(lifecycleLock) {
            if (closed || !context.isActive) {
                call.cancel()
                return@coroutineScope StreamReadResult(reason = "closed")
            }
            currentCall = call
        }
        var latestState: StateSnapshot? = null
        val timedOut = AtomicBoolean(false)
        val watchdog = StateStreamWatchdog(this, monotonicTimeMs, probeHealth) {
            timedOut.set(true)
            call.cancel()
        }
        try {
            call.execute().use { response ->
                currentCoroutineContext().ensureActive()
                try {
                    compatibilityGate.requireCompatibleHttpResponse(
                        statusCode = response.code,
                        rawMessage = "",
                        responseProtocolVersion = response.protocolVersion,
                        source = ProtocolMessageSource.STATE_STREAM
                    )
                } catch (error: PostboxProtocolMismatchException) {
                    return@coroutineScope StreamReadResult(reason = error.message.orEmpty(), mismatch = error.mismatch)
                }
                if (response.code !in 200..299) {
                    return@coroutineScope StreamReadResult(reason = "HTTP ${response.code}")
                }

                var eventName: String? = null
                val dataLines = mutableListOf<String>()

                fun dispatchEvent() {
                    if (dataLines.isEmpty()) {
                        eventName = null
                        return
                    }
                    if (eventName == "heartbeat") watchdog.onKeepalive()
                    if (eventName == null || eventName == "state") {
                        val stateJson = dataLines.joinToString(separator = "\n")
                        val decoded = runCatching {
                            compatibilityGate.decodeVersioned(stateJson, ProtocolMessageSource.STATE_STREAM) {
                                PostboxProtocolJson.decodeStateSnapshot(it)
                            }
                        }
                        decoded.onSuccess { snapshot ->
                            watchdog.onState()
                            latestState = snapshot
                            emitStatus(PostboxStateStreamStatus.Connected(snapshot))
                        }.onFailure { error ->
                            if (error is PostboxProtocolMismatchException) throw error
                            emitStatus(
                                PostboxStateStreamStatus.Reconnecting(
                                    reason = "Malformed state event: ${error.message ?: error::class.java.simpleName}",
                                    latestState = latestState
                                )
                            )
                        }
                    }
                    eventName = null
                    dataLines.clear()
                }

                while (!closed) {
                    val line = response.readLine() ?: break
                    currentCoroutineContext().ensureActive()
                    when {
                        line.isEmpty() -> dispatchEvent()
                        line.startsWith(":") -> watchdog.onKeepalive()
                        line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> dataLines += line.removePrefix("data:").trimStart()
                    }
                }
                currentCoroutineContext().ensureActive()
                try {
                    dispatchEvent()
                } catch (error: PostboxProtocolMismatchException) {
                    return@coroutineScope StreamReadResult(latestState = latestState, reason = error.message.orEmpty(), mismatch = error.mismatch)
                }

                StreamReadResult(
                    latestState = latestState,
                    reason = if (closed) "closed" else if (timedOut.get()) "Live updates timed out; reconnecting" else "Event stream ended"
                )
            }
        } catch (exception: PostboxProtocolMismatchException) {
            StreamReadResult(latestState = latestState, reason = exception.message.orEmpty(), mismatch = exception.mismatch)
        } catch (exception: IOException) {
            StreamReadResult(
                latestState = latestState,
                reason = if (timedOut.get()) "Live updates timed out; reconnecting" else exception.message ?: exception::class.java.simpleName
            )
        } finally {
            watchdog.close()
            synchronized(lifecycleLock) {
                if (currentCall === call) currentCall = null
            }
        }
    }
}

private data class StreamReadResult(
    val latestState: StateSnapshot? = null,
    val reason: String,
    val mismatch: ProtocolMismatch? = null
)

/** Reuse the stream's pool/dispatcher, including its HTTP/2 connection where available. */
internal fun stateStreamHealthProbe(
    baseUrl: String,
    client: OkHttpClient,
    compatibilityGate: ProtocolCompatibilityGate = ProtocolCompatibilityGate()
): suspend () -> Unit {
    val protocolClient = OkHttpPostboxProtocolClient(baseUrl, client, compatibilityGate)
    return {
        val health = protocolClient.fetchHealth()
        if (!health.ok || health.service != "pi-postbox") throw IOException("Invalid Postbox health")
    }
}

private fun defaultStateStreamHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.SECONDS)
    .writeTimeout(5, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.SECONDS)
    .pingInterval(15, TimeUnit.SECONDS)
    .build()
