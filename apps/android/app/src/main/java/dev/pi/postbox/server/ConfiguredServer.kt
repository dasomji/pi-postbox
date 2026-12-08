package dev.pi.postbox.server

import android.content.Context
import android.content.SharedPreferences
import dev.pi.postbox.onboarding.VerifiedServerUrlStore
import java.net.URI
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** The normalized URL is a stable server ID, also preserving pre-multi-server encrypted draft keys. */
@Serializable
data class ConfiguredServer(val baseUrl: String, val label: String = "", val instanceId: String? = null) {
    val id: String get() = baseUrl
    val displayName: String get() = label.ifBlank { runCatching { URI(baseUrl).authority }.getOrNull() ?: "Postbox server" }
    fun key(localId: String): String = ServerQuestionKey(id, localId).encoded
}

/** Length-prefixed identity avoids collisions even when local IDs contain delimiters. */
data class ServerQuestionKey(val serverId: String, val requestId: String) {
    val encoded: String get() = "${serverId.length}:$serverId$requestId"
    companion object {
        fun decode(value: String): ServerQuestionKey? {
            val colon = value.indexOf(':')
            if (colon < 1) return null
            val size = value.substring(0, colon).toIntOrNull()?.takeIf { it > 0 } ?: return null
            val start = colon + 1
            if (size > value.length - start) return null
            return ServerQuestionKey(value.substring(start, start + size), value.substring(start + size))
        }
    }
}

interface ServerListStore {
    fun load(): List<ConfiguredServer>
    fun save(servers: List<ConfiguredServer>)
}

class SharedPreferencesServerListStore(private val preferences: SharedPreferences) : ServerListStore {
    constructor(context: Context) : this(context.getSharedPreferences("postbox_server", Context.MODE_PRIVATE))

    override fun load(): List<ConfiguredServer> = synchronized(ServerConfigurationLock.lock) {
        val stored = runCatching { preferences.getString("verified_servers", null) }.onFailure { logStorageFailure() }.getOrNull()
        var migrationCanPersist = stored == null
        if (stored != null) {
            runCatching { Json.decodeFromString(ListSerializer(ConfiguredServer.serializer()), stored) }
                .onSuccess { return it.filter { server -> validSavedUrl(server.baseUrl) }.distinctBy { server -> server.id } }
                .onFailure {
                    logStorageFailure()
                    // Preserve corrupt bytes before any migration/write so recovery remains possible.
                    migrationCanPersist = runCatching {
                        preferences.getString("verified_servers_corrupt_backup", null) == stored ||
                            preferences.edit().putString("verified_servers_corrupt_backup", stored).commit()
                    }.getOrDefault(false)
                }
        }
        val legacy = runCatching { preferences.getString("verified_server_url", null) }.onFailure { logStorageFailure() }.getOrNull()
        val migrated = migrateLegacyServer(legacy?.takeIf(::validSavedUrl))
        if (migrationCanPersist && (stored == null || migrated.isNotEmpty())) save(migrated)
        return migrated
    }

    override fun save(servers: List<ConfiguredServer>): Unit = synchronized(ServerConfigurationLock.lock) {
        val saved = runCatching { preferences.edit().putString("verified_servers", Json.encodeToString(
            ListSerializer(ConfiguredServer.serializer()), servers.distinctBy { it.id }
        )).commit() }.getOrDefault(false)
        if (!saved) logStorageFailure()
    }
    private fun validSavedUrl(url: String) =
        dev.pi.postbox.onboarding.ServerUrlNormalizer.normalize(url) is dev.pi.postbox.onboarding.ServerUrlValidationResult.Valid
    private fun logStorageFailure() {
        runCatching { android.util.Log.w("PostboxServers", "Could not read or persist the server list; using available safe state.") }
    }

}

fun migrateLegacyServer(baseUrl: String?): List<ConfiguredServer> =
    baseUrl?.let { listOf(ConfiguredServer(it)) }.orEmpty()

/** Retains the first-run onboarding contract; saving another verified URL adds it to the list. */
class ServerListOnboardingStore(private val store: ServerListStore) : VerifiedServerUrlStore {
    override fun saveVerifiedServerUrl(baseUrl: String) {
        val current = store.load()
        if (current.none { it.baseUrl == baseUrl }) store.save(current + ConfiguredServer(baseUrl))
    }
    override fun loadVerifiedServerUrl(): String? = store.load().firstOrNull()?.baseUrl
}
