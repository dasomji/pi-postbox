package dev.pi.postbox.push

import kotlinx.coroutines.async
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.pi.postbox.notification.AndroidPendingQuestionNotifier
import dev.pi.postbox.protocol.AskStatus
import dev.pi.postbox.notification.forServer

/**
 * Receives server-sent FCM data messages for new pending Postbox questions and posts them through
 * the same notifier the in-app tracker uses. Notification IDs are derived from the requestId in
 * both paths, so a question observed by both never shows up twice.
 */
class PostboxFirebaseMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val servers = dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load()
        val notifier = AndroidPendingQuestionNotifier(applicationContext)
        notifier.pruneConfiguredServers()
        // Current wire payloads do not identify their server. Never guess based on requestId:
        // fetch each verified endpoint and reconcile only its own authoritative state.
        kotlinx.coroutines.runBlocking {
            reconcileMultiServerPush(servers, message.data, onSnapshot = { server, snapshot ->
                acceptConfiguredPushSnapshot(server, snapshot,
                    configuredServers = { dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load().mapTo(hashSetOf()) { it.id } },
                    onAccepted = {
                        notifier.cancelProtocolMismatch(server.id)
                        notifier.reconcileServer(server, snapshot.requests.filter { it.status == AskStatus.PENDING }.mapTo(linkedSetOf()) { it.requestId })
                    })
            }, onCreated = { server, notification ->
                if (dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load().any { it.id == server.id }) notifier.post(notification.forServer(server))
            }, onMismatch = { server, mismatch ->
                if (dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load().any { it.id == server.id }) notifier.postProtocolMismatch(server, mismatch)
            })
            PostboxFcmTokenRegistration.retryUnregistrations(applicationContext)
        }
    }

    override fun onNewToken(token: String) {
        val servers = dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load()
        PostboxFcmTokenRegistration.uploadAll(applicationContext, servers, token)
    }

}

/** Push is a hint; fresh compatible state is the authority for source and resolution. */
internal suspend fun reconcileMultiServerPush(
    servers: List<dev.pi.postbox.server.ConfiguredServer>,
    data: Map<String, String>,
    clientFactory: (String) -> dev.pi.postbox.protocol.PostboxProtocolClient = ::boundedPushProtocolClient,
    onSnapshot: (dev.pi.postbox.server.ConfiguredServer, dev.pi.postbox.protocol.StateSnapshot) -> Unit,
    onCreated: (dev.pi.postbox.server.ConfiguredServer, dev.pi.postbox.notification.PendingQuestionNotification) -> Unit,
    onMismatch: (dev.pi.postbox.server.ConfiguredServer, dev.pi.postbox.protocol.ProtocolMismatch) -> Unit = { _, _ -> },
    serverTimeoutMs: Long = PUSH_SERVER_TIMEOUT_MS,
    dispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO
) = kotlinx.coroutines.supervisorScope {
    if (!isQuestionPushHint(data)) return@supervisorScope
    servers.map { server ->
        async(dispatcher) {
            kotlinx.coroutines.withTimeoutOrNull(serverTimeoutMs) {
              try {
                val client = clientFactory(server.baseUrl)
                client.fetchHealth()
                val snapshot = client.fetchState()
                onSnapshot(server, snapshot)
                if (data["type"] == TYPE_ASK_CREATED && snapshot.requests.any { it.requestId == data["requestId"] && it.status == AskStatus.PENDING }) {
                    pendingQuestionNotificationFromPushData(data)?.let { onCreated(server, it) }
                }
              } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
              } catch (error: dev.pi.postbox.protocol.PostboxProtocolMismatchException) {
                onMismatch(server, error.mismatch)
              } catch (_: Exception) {
                // Offline peers retain their last known notifications; other servers publish immediately.
              }
            }
        }
    }.forEach { it.await() }
}

/** Cache insertion and server removal use one lock, so late prefetch cannot restore removed data. */
internal fun acceptConfiguredPushSnapshot(
    server: dev.pi.postbox.server.ConfiguredServer,
    snapshot: dev.pi.postbox.protocol.StateSnapshot,
    configuredServers: () -> Set<String>,
    onAccepted: () -> Unit = {}
): Boolean = synchronized(dev.pi.postbox.server.ServerConfigurationLock.lock) {
    if (server.id !in configuredServers()) return@synchronized false
    PrefetchedStateSnapshotCache.store(server.baseUrl, snapshot)
    onAccepted()
    true
}
