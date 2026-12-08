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
internal data class PendingUnregistration(val baseUrl: String, val token: String? = null, val attempts: Int = 0, val retryAt: Long = 0, val createdAt: Long = 0)

/** Private durable queue; token-bearing preferences are excluded from Android backups. */
internal class FcmUnregistrationQueue(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("postbox_fcm_unregistrations", Context.MODE_PRIVATE))
    fun entries(): List<PendingUnregistration> = synchronized(lock) {
        runCatching { Json.decodeFromString(ListSerializer(PendingUnregistration.serializer()), preferences.getString("queue", "[]") ?: "[]") }.getOrDefault(emptyList())
    }
    fun enqueue(baseUrl: String, token: String? = null, now: Long = System.currentTimeMillis()) = synchronized(lock) {
        val current = entries()
        val existing = current.firstOrNull { it.baseUrl == baseUrl }
        save(current.filterNot { it.baseUrl == baseUrl } + (existing?.copy(token = token ?: existing.token) ?: PendingUnregistration(baseUrl, token, createdAt = now)))
    }
    fun cancelConfigured(servers: List<ConfiguredServer>) = synchronized(lock) {
        save(entries().filterNot { pending -> servers.any { it.baseUrl == pending.baseUrl } })
    }
    private fun save(entries: List<PendingUnregistration>) {
        runCatching {
            val encoded = Json.encodeToString(ListSerializer(PendingUnregistration.serializer()), entries)
            if (preferences.getString("queue", null) != encoded) preferences.edit().putString("queue", encoded).commit()
        }
    }
    suspend fun retry(
        currentToken: String,
        now: Long = System.currentTimeMillis(),
        timeoutMs: Long = PUSH_SERVER_TIMEOUT_MS,
        configuredServers: () -> Set<String> = { emptySet() },
        verifyHealth: suspend (String) -> Unit = { boundedPushProtocolClient(it).fetchHealth(); Unit },
        unregister: suspend (String, String) -> Unit = { url, token ->
            OkHttpFcmTokenRegistrar(client = boundedPushHttpClient()).unregister(url, token)
        }
    ) = supervisorScope {
        synchronized(lock) {
            save(entries().filter { it.attempts < MAX_ATTEMPTS && (it.createdAt == 0L || now - it.createdAt < MAX_AGE_MS) })
        }
        entries().filter { it.retryAt <= now }.map { pending -> async {
            // Waiting for registration/deletion ordering is not a network attempt.
            val success = FcmEndpointOperations.run(pending.baseUrl) {
                withTimeoutOrNull(timeoutMs) {
                    try {
                        if (pending.baseUrl !in configuredServers()) {
                            verifyHealth(pending.baseUrl)
                            // Configuration may have changed while health I/O was in flight.
                            if (pending.baseUrl !in configuredServers()) unregister(pending.baseUrl, pending.token ?: currentToken)
                        }
                        true
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                } ?: false
            }
            synchronized(lock) {
                // Do not resurrect an entry removed because this endpoint was re-added.
                val current = entries()
                if (current.any { it == pending }) {
                    val remaining = current.filterNot { it == pending }
                    val delayMs = (1_000L shl pending.attempts.coerceAtMost(8)).coerceAtMost(300_000)
                    save(if (success) remaining else remaining + pending.copy(
                        token = pending.token ?: currentToken, attempts = pending.attempts + 1, retryAt = now + delayMs,
                        createdAt = pending.createdAt.takeIf { it > 0 } ?: now))
                }
            }
        } }.forEach { it.await() }
    }
    companion object {
        const val MAX_ATTEMPTS = 100
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1_000
        private val lock = Any()
    }
}
