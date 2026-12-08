package dev.pi.postbox.notification

import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.server.ServerConfigurationLock
import dev.pi.postbox.server.ServerQuestionKey

/** JVM-testable dispatch boundary shared by Android notification entry points. */
internal class NotificationPostingPolicy(private val configuredServers: () -> Set<String>) {
    fun post(notification: PendingQuestionNotification, publish: () -> Unit) = synchronized(ServerConfigurationLock.lock) {
        val source = ServerQuestionKey.decode(notification.requestId)?.serverId
        if (source == null || source in configuredServers()) publish()
    }

    fun postProtocolMismatch(server: ConfiguredServer, publish: () -> Unit) = synchronized(ServerConfigurationLock.lock) {
        if (server.id in configuredServers()) publish()
    }

    fun pruneMismatchTags(activeTags: Set<String>, cancel: (String) -> Unit) = synchronized(ServerConfigurationLock.lock) {
        val configured = configuredServers().mapTo(hashSetOf(), ::opaqueNotificationKey)
        activeTags.filter { it.startsWith("mismatch:") && it.removePrefix("mismatch:") !in configured }.forEach(cancel)
    }
}
