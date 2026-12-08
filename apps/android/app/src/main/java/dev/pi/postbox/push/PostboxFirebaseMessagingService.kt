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
        // Current wire payloads do not identify their server. Never guess based on requestId:
        // fetch each verified endpoint and reconcile only its own authoritative state.
        kotlinx.coroutines.runBlocking {
            reconcileMultiServerPush(servers, message.data, onSnapshot = { server, snapshot ->
                // A server removed during I/O must not resurrect its notifications/cache.
                if (dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load().none { it.id == server.id }) return@reconcileMultiServerPush
                PrefetchedStateSnapshotCache.store(server.baseUrl, snapshot)
                notifier.reconcileServer(server, snapshot.requests.filter { it.status == AskStatus.PENDING }.mapTo(linkedSetOf()) { it.requestId })
            }, onCreated = { server, notification ->
                if (dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load().any { it.id == server.id }) notifier.post(notification.forServer(server))
            })
        }
    }

    override fun onNewToken(token: String) {
        val servers = dev.pi.postbox.server.SharedPreferencesServerListStore(applicationContext).load()
        PostboxFcmTokenRegistration.uploadAll(servers, token)
    }

}

internal fun reconcileResolvedPushLocally(
    requestId: String,
    baseUrl: String?,
    cancel: (String) -> Unit,
    resolveCachedPendingIds: (String, String) -> Set<String>?,
    reconcilePendingIds: (Set<String>) -> Unit,
    reconcileWithoutCachedState: (String) -> Unit
) {
    cancel(requestId)
    val pendingIds = baseUrl?.let { resolveCachedPendingIds(it, requestId) }
    if (pendingIds == null) reconcileWithoutCachedState(requestId) else reconcilePendingIds(pendingIds)
}

/** Push is a hint; fresh compatible state is the authority for source and resolution. */
internal suspend fun reconcileMultiServerPush(
    servers: List<dev.pi.postbox.server.ConfiguredServer>,
    data: Map<String, String>,
    clientFactory: (String) -> dev.pi.postbox.protocol.PostboxProtocolClient = { dev.pi.postbox.protocol.OkHttpPostboxProtocolClient(it) },
    onSnapshot: (dev.pi.postbox.server.ConfiguredServer, dev.pi.postbox.protocol.StateSnapshot) -> Unit,
    onCreated: (dev.pi.postbox.server.ConfiguredServer, dev.pi.postbox.notification.PendingQuestionNotification) -> Unit
) = kotlinx.coroutines.supervisorScope {
    if (data["type"] != TYPE_ASK_CREATED && data["type"] != TYPE_ASK_RESOLVED) return@supervisorScope
    servers.map { server ->
        async {
            runCatching {
                val client = clientFactory(server.baseUrl)
                client.fetchHealth()
                val snapshot = client.fetchState()
                onSnapshot(server, snapshot)
                if (data["type"] == TYPE_ASK_CREATED && snapshot.requests.any { it.requestId == data["requestId"] && it.status == AskStatus.PENDING }) {
                    pendingQuestionNotificationFromPushData(data)?.let { onCreated(server, it) }
                }
            }
        }
    }.forEach { it.await() }
}
