package dev.pi.postbox.questionchat

import dev.pi.postbox.protocol.GeneratedPostboxProtocolContract
import dev.pi.postbox.protocol.StateStreamWatchdog
import dev.pi.postbox.protocol.stateStreamHealthProbe
import dev.pi.postbox.protocol.toPostboxBaseUrl
import dev.pi.postbox.protocol.withPathSegments
import dev.pi.postbox.protocol.POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.POSTBOX_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.PostboxProtocolMismatchException
import dev.pi.postbox.protocol.ProtocolCompatibilityGate
import dev.pi.postbox.protocol.ProtocolMessageSource
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource

interface QuestionChatEventConnection : Closeable {
    val ready: CompletableDeferred<Unit>
    suspend fun join()
}

interface QuestionChatEventTransport {
    fun open(requestId: String, onFact: (QuestionChatEventTransportFact) -> Unit): QuestionChatEventConnection
}

class OkHttpQuestionChatEventTransport internal constructor(
    baseUrl: String,
    private val newCall: (Request) -> QuestionChatStreamCall,
    private val compatibilityGate: ProtocolCompatibilityGate,
    private val dispatcher: CoroutineDispatcher,
    private val monotonicTimeMs: () -> Long,
    private val probeHealth: suspend () -> Unit
) : QuestionChatEventTransport {
    constructor(
        baseUrl: String,
        httpClient: OkHttpClient = defaultQuestionChatEventHttpClient(),
        compatibilityGate: ProtocolCompatibilityGate = ProtocolCompatibilityGate()
    ) : this(baseUrl, { OkHttpQuestionChatStreamCall(httpClient, it) }, compatibilityGate,
        Dispatchers.IO, { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
        stateStreamHealthProbe(baseUrl, httpClient, compatibilityGate))

    private val base: HttpUrl = baseUrl.toPostboxBaseUrl()

    override fun open(
        requestId: String,
        onFact: (QuestionChatEventTransportFact) -> Unit
    ): QuestionChatEventConnection {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val ready = CompletableDeferred<Unit>()
        val request = Request.Builder()
            .url(base.withPathSegments(listOf("api", "requests", requestId, "chat", "events")))
            .header("Accept", "text/event-stream")
            .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
            .get()
            .build()
        val call = newCall(request)
        val job = scope.launch {
            var watchdog: StateStreamWatchdog? = null
            try {
                call.execute().use { response ->
                    compatibilityGate.requireCompatibleHttpResponse(
                        statusCode = response.code,
                        rawMessage = "",
                        responseProtocolVersion = response.protocolVersion,
                        source = ProtocolMessageSource.QUESTION_CHAT_STREAM
                    )
                    if (response.code !in 200..299) {
                        val decoded = compatibilityGate.decodeHttpResponse(
                            rawMessage = response.readErrorBody(),
                            statusCode = response.code,
                            responseProtocolVersion = response.protocolVersion,
                            source = ProtocolMessageSource.QUESTION_CHAT_STREAM
                        ) { it }
                        val error = (parseSnapshotEnvelope(decoded) as? SnapshotEnvelope.Unavailable)?.error
                            ?: throw QuestionChatTransportException("Invalid Question Chat stream error")
                        throw QuestionChatUnavailableException(error)
                    }
                    // The owner separately bounds open/snapshot bootstrap. Chat has no
                    // initial state frame; opening enables the legacy health fallback.
                    val liveness = StateStreamWatchdog(scope, monotonicTimeMs, probeHealth) { call.cancel() }
                    watchdog = liveness
                    liveness.onState()
                    ready.complete(Unit)
                    onFact(QuestionChatEventTransportFact.Open)
                    var incompatible = false
                    while (true) {
                        val frame = try {
                            response.readFrame()
                        } catch (error: QuestionChatTransportException) {
                            onFact(QuestionChatEventTransportFact.Stale(error))
                            break
                        } ?: break
                        try {
                            if (frame.name != null && frame.name != "message" && frame.name != "heartbeat") continue
                            if (frame.name == "heartbeat") {
                                compatibilityGate.decodeVersioned(frame.data, ProtocolMessageSource.QUESTION_CHAT_STREAM) {
                                    val heartbeat = parseJsonObject(it)
                                    if (heartbeat["intervalMs"]?.jsonPrimitive?.intOrNull == GeneratedPostboxProtocolContract.QUESTION_CHAT_HEARTBEAT_INTERVAL_MS) {
                                        liveness.onKeepalive()
                                    }
                                }
                                continue // Transport keepalive is never an owner's live runtime event.
                            }
                            val event = compatibilityGate.decodeVersioned(frame.data, ProtocolMessageSource.QUESTION_CHAT_STREAM) {
                                parseQuestionChatStreamEvent(parseJsonObject(it))
                            }
                            if (event.requestId != requestId) {
                                onFact(
                                    QuestionChatEventTransportFact.Stale(
                                        QuestionChatTransportException("Wrong Question Chat request id in SSE frame")
                                    )
                                )
                                continue
                            }
                            liveness.onState()
                            onFact(QuestionChatEventTransportFact.Event(event))
                        } catch (error: PostboxProtocolMismatchException) {
                            onFact(QuestionChatEventTransportFact.IncompatibleProtocol(error.mismatch))
                            incompatible = true
                            break
                        } catch (error: QuestionChatTransportException) {
                            onFact(QuestionChatEventTransportFact.Stale(error))
                        }
                    }
                    if (!incompatible) onFact(QuestionChatEventTransportFact.EndOfStream)
                }
            } catch (error: PostboxProtocolMismatchException) {
                if (!ready.isCompleted) ready.completeExceptionally(error)
                onFact(QuestionChatEventTransportFact.IncompatibleProtocol(error.mismatch))
            } catch (error: Throwable) {
                if (!ready.isCompleted) ready.completeExceptionally(error)
                onFact(QuestionChatEventTransportFact.Failure(error))
            } finally {
                watchdog?.close()
            }
        }
        return object : QuestionChatEventConnection {
            override val ready: CompletableDeferred<Unit> = ready

            override fun close() {
                call.cancel()
                scope.cancel()
            }

            override suspend fun join() {
                job.join()
            }
        }
    }
}

fun defaultQuestionChatEventHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .writeTimeout(5, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.SECONDS)
    .pingInterval(15, TimeUnit.SECONDS)
    .build()

/** Suspendable boundary keeps the real parser limits and allows virtual-time lifecycle tests. */
internal interface QuestionChatStreamCall {
    suspend fun execute(): QuestionChatStreamResponse
    fun cancel()
}
internal data class QuestionChatSseFrame(val name: String?, val data: String)
internal interface QuestionChatStreamResponse : Closeable {
    val code: Int
    val protocolVersion: String?
    suspend fun readErrorBody(): String
    suspend fun readFrame(): QuestionChatSseFrame?
}
private class OkHttpQuestionChatStreamCall(client: OkHttpClient, request: Request) : QuestionChatStreamCall {
    private val call = client.newCall(request)
    override fun cancel() = call.cancel()
    override suspend fun execute(): QuestionChatStreamResponse = OkHttpQuestionChatStreamResponse(call.execute())
}
private class OkHttpQuestionChatStreamResponse(private val response: Response) : QuestionChatStreamResponse {
    private val parser by lazy { QuestionChatSseParser(response.body?.source() ?: throw IOException("Missing Question Chat event stream body")) }
    override val code get() = response.code
    override val protocolVersion get() = response.header(POSTBOX_PROTOCOL_VERSION_HEADER)
    override suspend fun readErrorBody(): String = response.body?.readUtf8Bounded(QuestionChatTransportLimits.SMALL_JSON_BODY_MAX_BYTES)
        ?: throw IOException("Missing Question Chat stream error")
    override suspend fun readFrame(): QuestionChatSseFrame? = parser.readNextFrame()
    override fun close() = response.close()
}

private class QuestionChatSseParser(
    private val source: BufferedSource
) {
    private val utf8Decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)

    fun readNextFrame(): QuestionChatSseFrame? {
        var eventName: String? = null
        val dataLines = mutableListOf<String>()
        var fieldCount = 0
        var dataBytes = 0
        while (true) {
            val line = readLine() ?: return null
            if (line.isEmpty()) {
                if (dataLines.isEmpty()) {
                    eventName = null
                    fieldCount = 0
                    dataBytes = 0
                    continue
                }
                if (eventName == null || eventName in setOf("message", "heartbeat")) {
                    return QuestionChatSseFrame(eventName, dataLines.joinToString("\n"))
                }
                eventName = null
                dataLines.clear()
                fieldCount = 0
                dataBytes = 0
                continue
            }
            fieldCount += 1
            if (fieldCount > QuestionChatTransportLimits.SSE_FIELD_COUNT_MAX) {
                throw QuestionChatTransportException("Question Chat SSE event exceeded field limit")
            }
            if (line.startsWith(":")) continue
            val separator = line.indexOf(':')
            val field = if (separator >= 0) line.substring(0, separator) else line
            var value = if (separator >= 0) line.substring(separator + 1) else ""
            if (value.startsWith(" ")) value = value.removePrefix(" ")
            when (field) {
                "event" -> eventName = value
                "data" -> {
                    dataLines += value
                    if (dataLines.size > QuestionChatTransportLimits.SSE_DATA_LINE_COUNT_MAX) {
                        throw QuestionChatTransportException("Question Chat SSE event exceeded data line limit")
                    }
                    dataBytes += value.encodeToByteArray().size
                    if (dataBytes > QuestionChatTransportLimits.SSE_EVENT_DATA_MAX_BYTES) {
                        throw QuestionChatTransportException("Question Chat SSE event exceeded data limit")
                    }
                }
                else -> Unit
            }
        }
    }

    private fun readLine(): String? {
        if (source.exhausted()) return null
        val buffer = okio.Buffer()
        var bytes = 0
        while (true) {
            if (source.exhausted()) return decodeUtf8Line(buffer.readByteArray())
            val byte = source.readByte().toInt()
            bytes += 1
            if (bytes > QuestionChatTransportLimits.SSE_LINE_MAX_BYTES) {
                throw QuestionChatTransportException("Question Chat SSE line exceeded limit")
            }
            when (byte) {
                '\n'.code -> return decodeUtf8Line(buffer.readByteArray())
                '\r'.code -> {
                    if (!source.exhausted() && source.request(1) && source.buffer[0] == '\n'.code.toByte()) {
                        source.readByte()
                    }
                    return decodeUtf8Line(buffer.readByteArray())
                }
                else -> buffer.writeByte(byte)
            }
        }
    }

    private fun decodeUtf8Line(bytes: ByteArray): String = try {
        utf8Decoder.reset()
        utf8Decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (error: CharacterCodingException) {
        throw QuestionChatTransportException("Malformed UTF-8 in Question Chat SSE line", error)
    }
}
