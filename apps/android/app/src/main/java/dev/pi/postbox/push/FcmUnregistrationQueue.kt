package dev.pi.postbox.push

import android.content.Context
import android.content.SharedPreferences
import dev.pi.postbox.server.ConfiguredServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
internal data class PendingUnregistration(val baseUrl: String, val token: String? = null, val attempts: Int = 0, val retryAt: Long = 0)

/** Private durable queue; token-bearing preferences are excluded from Android backups. */
internal class FcmUnregistrationQueue(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("postbox_fcm_unregistrations", Context.MODE_PRIVATE))
    fun entries(): List<PendingUnregistration> = synchronized(lock) {
        runCatching { Json.decodeFromString(ListSerializer(PendingUnregistration.serializer()), preferences.getString("queue", "[]") ?: "[]") }.getOrDefault(emptyList())
    }
    fun enqueue(baseUrl: String, token: String? = null) = synchronized(lock) {
        val current = entries()
        val existing = current.firstOrNull { it.baseUrl == baseUrl }
        save(current.filterNot { it.baseUrl == baseUrl } + (existing?.copy(token = token ?: existing.token) ?: PendingUnregistration(baseUrl, token)))
    }
    fun cancelConfigured(servers: List<ConfiguredServer>) = synchronized(lock) {
        save(entries().filterNot { pending -> servers.any { it.baseUrl == pending.baseUrl } })
    }
    private fun save(entries: List<PendingUnregistration>) {
        runCatching { preferences.edit().putString("queue", Json.encodeToString(ListSerializer(PendingUnregistration.serializer()), entries)).commit() }
    }
    suspend fun retry(
        currentToken: String,
        now: Long = System.currentTimeMillis(),
        timeoutMs: Long = PUSH_SERVER_TIMEOUT_MS,
        unregister: suspend (String, String) -> Unit = { url, token ->
            boundedPushProtocolClient(url).fetchHealth()
            OkHttpFcmTokenRegistrar(client = boundedPushHttpClient()).unregister(url, token)
        }
    ) = supervisorScope {
        entries().filter { it.retryAt <= now }.map { pending -> async {
            val success = withTimeoutOrNull(timeoutMs) {
                try { unregister(pending.baseUrl, pending.token ?: currentToken); true }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
            } ?: false
            synchronized(lock) {
                // Do not resurrect an entry removed because this endpoint was re-added.
                val current = entries()
                if (current.any { it == pending }) {
                    val remaining = current.filterNot { it == pending }
                    val delayMs = (1_000L shl pending.attempts.coerceAtMost(8)).coerceAtMost(300_000)
                    save(if (success) remaining else remaining + pending.copy(
                        token = pending.token ?: currentToken, attempts = pending.attempts + 1, retryAt = now + delayMs))
                }
            }
        } }.forEach { it.await() }
    }
    companion object { private val lock = Any() }
}
