package dev.pi.postbox.questionchat

import dev.pi.postbox.protocol.JSON_MEDIA_TYPE
import dev.pi.postbox.protocol.toPostboxBaseUrl
import dev.pi.postbox.protocol.withPathSegments
import dev.pi.postbox.protocol.POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.POSTBOX_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.ProtocolCompatibilityGate
import dev.pi.postbox.protocol.ProtocolMessageSource
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer

private val questionChatJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

interface QuestionChatHttpClient {
    suspend fun activateExact(requestId: String): QuestionChatActivationResult
    suspend fun probeSnapshot(requestId: String): QuestionChatProbeResult
    suspend fun fetchSnapshot(requestId: String): QuestionChatSnapshotResult
    suspend fun sendMessage(requestId: String, clientCommandId: String, message: String): QuestionChatCommandResult<QuestionChatSendResponse>
    suspend fun stop(requestId: String, clientCommandId: String): QuestionChatCommandResult<QuestionChatStopResponse>
}

class OkHttpQuestionChatHttpClient(
    baseUrl: String,
    private val httpClient: OkHttpClient = defaultQuestionChatHttpClient(),
    private val compatibilityGate: ProtocolCompatibilityGate = ProtocolCompatibilityGate()
) : QuestionChatHttpClient {
    // A command may only be replayed by an explicit owner Retry with the same ID.
    private val commandHttpClient = httpClient.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val base: HttpUrl = baseUrl.toPostboxBaseUrl()

    override suspend fun activateExact(requestId: String): QuestionChatActivationResult =
        withJsonResponse(
            request = Request.Builder()
                .url(base.withPathSegments(listOf("api", "requests", requestId, "chat")))
                .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
                .post(ByteArray(0).toRequestBody(null))
                .build(),
            maxBytes = QuestionChatTransportLimits.SNAPSHOT_JSON_BODY_MAX_BYTES
        ) { _, body -> parseActivationResponse(body) }

    override suspend fun probeSnapshot(requestId: String): QuestionChatProbeResult =
        withJsonResponse(
            request = Request.Builder()
                .url(base.withPathSegments(listOf("api", "requests", requestId, "chat")))
                .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
                .get()
                .build(),
            maxBytes = QuestionChatTransportLimits.SNAPSHOT_JSON_BODY_MAX_BYTES
        ) { _, body ->
            val parsed = parseSnapshotEnvelope(body)
            when (parsed) {
                is SnapshotEnvelope.Ready -> QuestionChatProbeResult.Ready(parsed.snapshot)
                is SnapshotEnvelope.Unavailable -> {
                    if (parsed.error.code == QuestionChatAvailabilityCode.CHAT_NOT_STARTED) {
                        QuestionChatProbeResult.NotStarted
                    } else {
                        QuestionChatProbeResult.Unavailable(parsed.error)
                    }
                }
            }
        }

    override suspend fun fetchSnapshot(requestId: String): QuestionChatSnapshotResult =
        withJsonResponse(
            request = Request.Builder()
                .url(base.withPathSegments(listOf("api", "requests", requestId, "chat")))
                .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
                .get()
                .build(),
            maxBytes = QuestionChatTransportLimits.SNAPSHOT_JSON_BODY_MAX_BYTES
        ) { _, body ->
            when (val parsed = parseSnapshotEnvelope(body)) {
                is SnapshotEnvelope.Ready -> QuestionChatSnapshotResult.Ready(parsed.snapshot)
                is SnapshotEnvelope.Unavailable -> QuestionChatSnapshotResult.Unavailable(parsed.error)
            }
        }

    override suspend fun sendMessage(
        requestId: String,
        clientCommandId: String,
        message: String
    ): QuestionChatCommandResult<QuestionChatSendResponse> = withJsonResponse(
        request = Request.Builder()
            .url(base.withPathSegments(listOf("api", "requests", requestId, "chat", "messages")))
            .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
            .post(
                "{\"clientCommandId\":${JsonPrimitive(clientCommandId)},\"message\":${JsonPrimitive(message)}}"
                    .toRequestBody(JSON_MEDIA_TYPE)
            )
            .build(),
        maxBytes = QuestionChatTransportLimits.SMALL_JSON_BODY_MAX_BYTES
    ) { _, body -> parseSendResponse(body) }

    override suspend fun stop(requestId: String, clientCommandId: String): QuestionChatCommandResult<QuestionChatStopResponse> = withJsonResponse(
        request = Request.Builder()
            .url(base.withPathSegments(listOf("api", "requests", requestId, "chat", "stop")))
            .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
            .post("{\"clientCommandId\":${JsonPrimitive(clientCommandId)}}".toRequestBody(JSON_MEDIA_TYPE))
            .build(),
        maxBytes = QuestionChatTransportLimits.SMALL_JSON_BODY_MAX_BYTES
    ) { _, body -> parseStopResponse(body) }

    private suspend fun <T> withJsonResponse(
        request: Request,
        maxBytes: Int,
        transform: (Int, JsonObject) -> T
    ): T = suspendCancellableCoroutine { continuation ->
        val call = commandHttpClient.newCall(request)
        // Keep cancellation attached until the entire bounded body has been decoded.
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        val body = it.body ?: throw QuestionChatTransportException("Missing Question Chat response body")
                        val decoded = compatibilityGate.decodeHttpResponse(
                            rawMessage = body.readUtf8Bounded(maxBytes),
                            statusCode = it.code,
                            responseProtocolVersion = it.header(POSTBOX_PROTOCOL_VERSION_HEADER),
                            source = ProtocolMessageSource.QUESTION_CHAT_HTTP
                        ) { raw -> raw }
                        transform(it.code, decoded)
                    }
                    if (!continuation.isCancelled) continuation.resume(result)
                } catch (error: Exception) {
                    if (!continuation.isCancelled) continuation.resumeWithException(error)
                }
            }
        })
    }

}

fun defaultQuestionChatHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .writeTimeout(5, TimeUnit.SECONDS)
    .readTimeout(70, TimeUnit.SECONDS)
    .callTimeout(70, TimeUnit.SECONDS)
    .build()

internal sealed interface SnapshotEnvelope {
    data class Ready(val snapshot: QuestionChatSnapshot) : SnapshotEnvelope
    data class Unavailable(val error: QuestionChatAvailabilityError) : SnapshotEnvelope
}

internal fun parseActivationResponse(body: JsonObject): QuestionChatActivationResult = when (body.requiredString("status")) {
    "ready" -> QuestionChatActivationResult.Ready(parseSnapshot(body.requiredObject("snapshot")))
    "unavailable" -> QuestionChatActivationResult.Unavailable(parseAvailabilityError(body.requiredObject("error")))
    else -> throw QuestionChatTransportException("Unknown activation status")
}

internal fun parseSnapshotEnvelope(body: JsonObject): SnapshotEnvelope = when (body.requiredString("status")) {
    "ready" -> SnapshotEnvelope.Ready(parseSnapshot(body.requiredObject("snapshot")))
    "unavailable" -> SnapshotEnvelope.Unavailable(parseAvailabilityError(body.requiredObject("error")))
    else -> throw QuestionChatTransportException("Unknown snapshot status")
}

internal fun parseSendResponse(body: JsonObject): QuestionChatCommandResult<QuestionChatSendResponse> {
    return when (body.requiredString("status")) {
        "accepted" -> QuestionChatCommandResult.Accepted(
            QuestionChatSendResponse(
                clientCommandId = body.requiredString("clientCommandId"),
                mode = when ((body["mode"] as? JsonPrimitive)?.contentOrNull) {
                    "turn" -> QuestionChatSendMode.TURN
                    "steer" -> QuestionChatSendMode.STEER
                    else -> null
                }
            )
        )
        "unavailable" -> QuestionChatCommandResult.Unavailable(parseAvailabilityError(body.requiredObject("error")))
        else -> throw QuestionChatTransportException("Unknown send status")
    }
}

internal fun parseStopResponse(body: JsonObject): QuestionChatCommandResult<QuestionChatStopResponse> {
    return when (body.requiredString("status")) {
        "accepted" -> QuestionChatCommandResult.Accepted(
            QuestionChatStopResponse(clientCommandId = body.requiredString("clientCommandId"))
        )
        "unavailable" -> QuestionChatCommandResult.Unavailable(parseAvailabilityError(body.requiredObject("error")))
        else -> throw QuestionChatTransportException("Unknown stop status")
    }
}

internal fun parseQuestionChatStreamEvent(body: JsonObject): QuestionChatStreamEvent {
    if (body.requiredString("type") == "transport") {
        val online = when (body.requiredString("state")) {
            "online" -> true
            "offline" -> false
            else -> throw QuestionChatTransportException("Unknown Question Chat transport state")
        }
        return QuestionChatStreamEvent.Transport(
            requestId = body.requiredString("requestId"),
            online = online
        )
    }
    return QuestionChatStreamEvent.Event(
        requestId = body.requiredString("requestId"),
        payload = parseQuestionChatEvent(body)
    )
}

private fun parseQuestionChatEvent(body: JsonObject): QuestionChatEvent {
    val requestId = body.requiredString("requestId")
    val sequence = body.requiredInt("sequence")
    return when (body.requiredString("type")) {
        "lifecycle" -> QuestionChatEvent.Lifecycle(requestId, sequence, QuestionChatState.fromWire(body.requiredString("state")))
        "message.started" -> QuestionChatEvent.MessageStarted(requestId, sequence, parseMessage(body.requiredObject("message")))
        "assistant.text.delta" -> QuestionChatEvent.AssistantTextDelta(requestId, sequence, body.requiredString("messageId"), body.requiredString("text"))
        "message.finished" -> QuestionChatEvent.MessageFinished(
            requestId = requestId,
            sequence = sequence,
            messageId = body.requiredString("messageId"),
            text = body.requiredString("text"),
            status = body["status"]?.jsonPrimitive?.contentOrNull?.let(QuestionChatMessage.Assistant.Status::fromWire)
                ?: QuestionChatMessage.Assistant.Status.FINAL
        )
        "tool.started" -> QuestionChatEvent.ToolStarted(requestId, sequence, parseToolActivity(body.requiredObject("activity")))
        "tool.finished" -> QuestionChatEvent.ToolFinished(requestId, sequence, parseToolActivity(body.requiredObject("activity")))
        else -> throw QuestionChatTransportException("Unknown Question Chat event type")
    }
}

private fun parseSnapshot(body: JsonObject): QuestionChatSnapshot = QuestionChatSnapshot(
    requestId = body.requiredString("requestId"),
    state = QuestionChatState.fromWire(body.requiredString("state")),
    forkKind = QuestionChatForkKind.fromWire(body.requiredString("forkKind")),
    model = parseModel(body.requiredObject("model")),
    sequence = body.requiredInt("sequence"),
    messages = body.requiredArray("messages").map { parseMessage(it.jsonObject) },
    tools = (body["tools"] as? JsonArray).orEmpty().map { parseToolActivity(it.jsonObject) }
)

private fun parseModel(body: JsonObject): QuestionChatModel = QuestionChatModel(
    id = body.requiredString("id"),
    source = QuestionChatModelSource.fromWire(body.requiredString("source")),
    effort = body["effort"]?.jsonPrimitive?.contentOrNull,
    fallbackReason = body["fallbackReason"]?.jsonPrimitive?.contentOrNull
)

internal fun parseAvailabilityError(body: JsonObject): QuestionChatAvailabilityError = QuestionChatAvailabilityError(
    code = QuestionChatAvailabilityCode.fromWire(body.requiredString("code")),
    message = body.requiredString("message"),
    retryAfterMs = body["retryAfterMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
)

private fun parseMessage(body: JsonObject): QuestionChatMessage = when (body.requiredString("role")) {
    "user" -> QuestionChatMessage.User(
        id = body.requiredString("id"),
        text = body.requiredString("text")
    )
    "assistant" -> QuestionChatMessage.Assistant(
        id = body.requiredString("id"),
        text = body.requiredString("text"),
        status = QuestionChatMessage.Assistant.Status.fromWire(body.requiredString("status"))
    )
    else -> throw QuestionChatTransportException("Unknown Question Chat role")
}

private fun parseToolActivity(body: JsonObject): QuestionChatToolActivity = QuestionChatToolActivity(
    id = body.requiredString("id"),
    tool = validatedToolName(body.requiredString("tool")),
    target = body.requiredString("target"),
    state = validatedToolState(body.requiredString("state")),
    details = body["details"]?.jsonPrimitive?.contentOrNull,
    actionOptionValue = body["action"]?.jsonObject?.get("optionValue")?.jsonPrimitive?.contentOrNull
)

private fun validatedToolName(value: String): String = when (value) {
    "repository_read", "repository_grep", "repository_find", "repository_list", "propose_answer" -> value
    else -> throw QuestionChatTransportException("Unknown Question Chat tool name: $value")
}

private fun validatedToolState(value: String): String = when (value) {
    "running", "success", "error", "stale" -> value
    else -> throw QuestionChatTransportException("Unknown Question Chat tool state: $value")
}

internal fun parseJsonObject(value: String): JsonObject = try {
    questionChatJson.parseToJsonElement(value).jsonObject
} catch (error: Exception) {
    throw QuestionChatTransportException("Malformed Question Chat JSON", error)
}

internal fun okhttp3.ResponseBody.readUtf8Bounded(maxBytes: Int): String {
    val buffer = ByteArray(8192)
    val out = Buffer()
    var total = 0
    val input = byteStream()
    while (true) {
        val read = input.read(buffer)
        if (read == -1) break
        total += read
        if (total > maxBytes) throw QuestionChatTransportException("Question Chat response body is too large.")
        out.write(buffer, 0, read)
    }
    return out.readUtf8()
}

private fun JsonObject.requiredString(name: String): String = this[name]?.jsonPrimitive?.contentOrNull
    ?: throw QuestionChatTransportException("Missing Question Chat field: $name")

private fun JsonObject.requiredInt(name: String): Int = this[name]?.jsonPrimitive?.intOrNull
    ?: throw QuestionChatTransportException("Missing Question Chat integer field: $name")

private fun JsonObject.requiredObject(name: String): JsonObject = this[name]?.jsonObject
    ?: throw QuestionChatTransportException("Missing Question Chat object field: $name")

private fun JsonObject.requiredArray(name: String): JsonArray = this[name]?.jsonArray
    ?: throw QuestionChatTransportException("Missing Question Chat array field: $name")
