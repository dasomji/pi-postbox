package dev.pi.postbox.notification

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal fun opaqueNotificationKey(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** Private authority for pending notifications. Notification channels/extras are never storage. */
internal class PendingNotificationLedger(
    private val preferences: SharedPreferences,
    private val configuredServerIds: () -> Set<String>
) {
    private val serializer = MapSerializer(String.serializer(), SetSerializer(String.serializer()))
    private var memory: Map<String, Set<String>>? = null

    fun replace(serverId: String?, requestIds: Set<String>): Set<String> = synchronized(lock) {
        val configured = configuredServerIds()
        val configuredKeys = configured.mapTo(hashSetOf(), ::opaqueNotificationKey)
        val current = memory ?: runCatching {
            Json.decodeFromString(serializer, preferences.getString("pending", "{}") ?: "{}")
        }.getOrDefault(emptyMap())
        val updated = current.filterKeys { it in configuredKeys }.toMutableMap()
        val key = serverId?.let(::opaqueNotificationKey)
        if (key != null && (requestIds.isEmpty() || serverId !in configured)) updated.remove(key)
        else if (key != null) updated[key] = requestIds.mapTo(linkedSetOf()) {
            opaqueNotificationKey(dev.pi.postbox.server.ServerQuestionKey(requireNotNull(serverId), it).encoded)
        }
        memory = updated
        if (updated != current) runCatching { preferences.edit().putString("pending", Json.encodeToString(serializer, updated)).commit() }
        updated.values.flatten().toSet()
    }

    companion object {
        // Both in-app observation and FCM use the same lock and in-memory ledger.
        val lock = dev.pi.postbox.server.ServerConfigurationLock.lock
        private var instance: PendingNotificationLedger? = null
        fun forContext(context: Context): PendingNotificationLedger = synchronized(lock) {
            instance ?: PendingNotificationLedger(context.applicationContext.getSharedPreferences(
                "postbox_pending_notifications", Context.MODE_PRIVATE
            )) { dev.pi.postbox.server.SharedPreferencesServerListStore(context.applicationContext).load().mapTo(hashSetOf()) { it.id } }.also { instance = it }
        }
    }
}
