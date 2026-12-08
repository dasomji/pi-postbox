package dev.pi.postbox.push

import dev.pi.postbox.protocol.awaitBody
import dev.pi.postbox.protocol.JSON_MEDIA_TYPE
import dev.pi.postbox.protocol.PostboxProtocolHttpException
import dev.pi.postbox.protocol.defaultProtocolHttpClient
import dev.pi.postbox.protocol.toPostboxBaseUrl
import dev.pi.postbox.protocol.withPathSegments
import dev.pi.postbox.protocol.POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.POSTBOX_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.ProtocolCompatibilityGate
import dev.pi.postbox.protocol.ProtocolMessageSource
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

interface FcmTokenRegistrar {
    suspend fun register(baseUrl: String, token: String)
    suspend fun unregister(baseUrl: String, token: String) {}
}

@Serializable
internal data class FcmTokenRegistrationPayload(
    val token: String,
    val platform: String
)

class OkHttpFcmTokenRegistrar(
    private val client: OkHttpClient = defaultProtocolHttpClient(),
    private val compatibilityGate: ProtocolCompatibilityGate = ProtocolCompatibilityGate()
) : FcmTokenRegistrar {
    override suspend fun register(baseUrl: String, token: String) = send(baseUrl, token, false)
    override suspend fun unregister(baseUrl: String, token: String) = send(baseUrl, token, true)

    private suspend fun send(baseUrl: String, token: String, delete: Boolean) = withContext(Dispatchers.IO) {
        val body = Json.encodeToString(
            FcmTokenRegistrationPayload.serializer(),
            FcmTokenRegistrationPayload(token = token, platform = "android")
        )
        val builder = Request.Builder()
            .url(baseUrl.toPostboxBaseUrl().withPathSegments(listOf("api", "push", "fcm-tokens")))
            .header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER, compatibilityGate.supportedVersion)
        val request = (if (delete) builder.delete(body.toRequestBody(JSON_MEDIA_TYPE))
            else builder.post(body.toRequestBody(JSON_MEDIA_TYPE))).build()

        client.awaitBody(request).let { response ->
            val responseBody = response.body
            if (responseBody.isBlank()) {
                compatibilityGate.requireCompatibleHttpResponse(
                    statusCode = response.code,
                    rawMessage = responseBody,
                    responseProtocolVersion = response.header(POSTBOX_PROTOCOL_VERSION_HEADER),
                    source = ProtocolMessageSource.FCM
                )
            } else {
                compatibilityGate.decodeHttpResponse(
                    rawMessage = responseBody,
                    statusCode = response.code,
                    responseProtocolVersion = response.header(POSTBOX_PROTOCOL_VERSION_HEADER),
                    source = ProtocolMessageSource.FCM
                ) { Unit }
            }
            if (!response.isSuccessful) {
                throw PostboxProtocolHttpException(response.code, responseBody)
            }
        }
    }
}

/** Register independently: an unavailable/incompatible endpoint cannot prevent the others. */
suspend fun registerTokenWithServers(
    servers: List<dev.pi.postbox.server.ConfiguredServer>, token: String,
    registrar: FcmTokenRegistrar = OkHttpFcmTokenRegistrar(client = boundedPushHttpClient()),
    configuredServers: () -> Set<String> = { servers.mapTo(hashSetOf()) { it.id } }
) = kotlinx.coroutines.supervisorScope {
    servers.map { server ->
        async { runCatching {
            registerConfiguredToken(server.baseUrl, token, configuredServers, registrar)
        } }
    }.forEach { it.await() }
}

/** Both startup and token rotation recheck configuration after acquiring the endpoint lock. */
internal suspend fun registerConfiguredToken(
    baseUrl: String,
    token: String,
    configuredServers: () -> Set<String>,
    registrar: FcmTokenRegistrar = OkHttpFcmTokenRegistrar(client = boundedPushHttpClient()),
    verifyHealth: suspend (String) -> Unit = { boundedPushProtocolClient(it).fetchHealth(); Unit }
) = FcmEndpointOperations.run(baseUrl) {
    if (baseUrl in configuredServers()) {
        verifyHealth(baseUrl)
        if (baseUrl in configuredServers()) registrar.register(baseUrl, token)
    }
}
