package dev.pi.postbox.push

import android.content.Context
import android.content.SharedPreferences
import dev.pi.postbox.notification.opaqueNotificationKey
import dev.pi.postbox.protocol.ProtocolMessageSource
import dev.pi.postbox.protocol.ProtocolMismatch
import dev.pi.postbox.protocol.ProtocolMismatchReason
import dev.pi.postbox.server.ConfiguredServer
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class ServerMismatchEvidence(
    val server: ConfiguredServer,
    val supported: String,
    val received: String?,
    val source: String,
    val reason: String,
    val observedAt: String,
    val notifiedFingerprint: String? = null,
    val compatible: Boolean = false
) {
    val fingerprint get() = "$supported|$received|$reason"
    fun mismatch() = ProtocolMismatch(supported, received, ProtocolMessageSource.valueOf(source),
        Instant.parse(observedAt), ProtocolMismatchReason.valueOf(reason))
}

/** Contains compatibility metadata only. Never Question or Question Chat content. */
internal class ProtocolMismatchEvidenceStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("postbox_server_protocol_mismatch", Context.MODE_PRIVATE))

    fun save(server: ConfiguredServer, mismatch: ProtocolMismatch) = synchronized(lock) {
        val key = opaqueNotificationKey(server.id)
        val previous = load(key)
        if (previous != null && !previous.compatible && previous.server == server && previous.supported == mismatch.supportedVersion &&
            previous.received == mismatch.receivedVersion && previous.source == mismatch.source.name && previous.reason == mismatch.reason.name) return@synchronized
        val evidence = ServerMismatchEvidence(server, mismatch.supportedVersion, mismatch.receivedVersion,
            mismatch.source.name, mismatch.reason.name, mismatch.observedAt.toString(), previous?.notifiedFingerprint)
        runCatching { preferences.edit().putString(key, Json.encodeToString(ServerMismatchEvidence.serializer(), evidence)).commit() }
        Unit
    }
    fun load(key: String): ServerMismatchEvidence? = synchronized(lock) {
        runCatching {
            preferences.getString(key, null)?.let { Json.decodeFromString(ServerMismatchEvidence.serializer(), it).also { evidence -> evidence.mismatch() } }
        }.getOrNull()
    }
    fun shouldNotify(serverId: String): Boolean = load(opaqueNotificationKey(serverId))?.let {
        !it.compatible && it.fingerprint != it.notifiedFingerprint
    } ?: false
    fun markNotified(serverId: String) = synchronized(lock) {
        val key = opaqueNotificationKey(serverId)
        load(key)?.let { evidence ->
            runCatching { preferences.edit().putString(key, Json.encodeToString(ServerMismatchEvidence.serializer(),
                evidence.copy(notifiedFingerprint = evidence.fingerprint))).commit() }
        }
        Unit
    }
    fun markCompatible(serverId: String) = synchronized(lock) {
        val key = opaqueNotificationKey(serverId)
        load(key)?.takeIf { !it.compatible }?.let { evidence ->
            runCatching { preferences.edit().putString(key, Json.encodeToString(ServerMismatchEvidence.serializer(),
                evidence.copy(notifiedFingerprint = null, compatible = true))).commit() }
        }
        Unit
    }
    fun prune(configuredKeys: Set<String>) = synchronized(lock) {
        runCatching {
            val orphans = preferences.all.keys.filterNot { it in configuredKeys }
            if (orphans.isNotEmpty()) {
                val editor = preferences.edit()
                orphans.forEach(editor::remove)
                editor.commit()
            }
        }
        Unit
    }
    fun remove(serverId: String) = synchronized(lock) {
        runCatching { preferences.edit().remove(opaqueNotificationKey(serverId)).commit() }
        Unit
    }
    private companion object { val lock = Any() }
}
