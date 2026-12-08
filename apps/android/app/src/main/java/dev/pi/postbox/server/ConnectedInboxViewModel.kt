package dev.pi.postbox.server

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pi.postbox.notification.AndroidPendingQuestionNotifier
import dev.pi.postbox.notification.PendingQuestionNotificationTracker
import dev.pi.postbox.notification.forServer
import dev.pi.postbox.protocol.OkHttpPostboxProtocolClient
import dev.pi.postbox.protocol.ProtocolMismatch
import dev.pi.postbox.push.PostboxFcmTokenRegistration
import dev.pi.postbox.push.PrefetchedStateSnapshotCache
import dev.pi.postbox.question.AndroidKeystoreQuestionDraftStore
import dev.pi.postbox.question.QuestionWorkflowViewModel
import kotlinx.coroutines.launch

/** Owns the inbox and one workflow/stream per server across Activity recreation.
 * Only application context is retained. Chat remains in memory, never SavedState.
 * Foreground lifecycle pauses I/O; clearing this ViewModel disposes the owners.
 */
class ConnectedInboxViewModel(application: Application) : AndroidViewModel(application) {
    private val store = SharedPreferencesServerListStore(application)
    private val notifier = AndroidPendingQuestionNotifier(application)
    private val drafts = AndroidKeystoreQuestionDraftStore(application)
    val inbox = UnifiedQuestionInbox(emptyList())
    private val streams = mutableMapOf<String, VerifiedServerStateStream>()
    var servers by mutableStateOf(store.load())
        private set

    init { syncWorkflows() }

    fun reloadServers() { servers = store.load(); syncWorkflows() }

    fun saveServers(updated: List<ConfiguredServer>) {
        store.save(updated)
        updated.filter { added -> servers.none { it.id == added.id } }.forEach {
            PostboxFcmTokenRegistration.registerIfAvailable(getApplication(), it.baseUrl)
        }
        servers.filter { old -> updated.none { it.id == old.id } }.forEach { old ->
            notifier.removeServer(old)
            PrefetchedStateSnapshotCache.remove(old.baseUrl)
            PostboxFcmTokenRegistration.unregisterIfAvailable(getApplication(), old.baseUrl)
        }
        servers = updated
        syncWorkflows()
    }

    fun reverify(server: ConfiguredServer) {
        syncWorkflows(retryServerId = server.id)
        PostboxFcmTokenRegistration.registerIfAvailable(getApplication(), server.baseUrl)
    }

    val serverIdentityText: String? get() = inbox.selectedServer?.let { streams[it.id]?.health }?.let {
        "Server v${it.version} · protocol ${it.protocolVersion} · build ${it.buildId}"
    }

    private fun reportMismatch(server: ConfiguredServer, mismatch: ProtocolMismatch) {
        if (store.load().any { it.id == server.id }) notifier.postProtocolMismatch(server, mismatch)
    }

    private fun syncWorkflows(retryServerId: String? = null) {
        inbox.updateServers(servers, ::createWorkflow, retryServerId)
        streams.keys.retainAll(servers.map { it.id }.toSet())
    }

    private fun createWorkflow(server: ConfiguredServer): QuestionWorkflowViewModel {
        val stream = VerifiedServerStateStream(server.baseUrl,
            onMismatch = { reportMismatch(server, it) },
            onVerifiedHealth = { health ->
                viewModelScope.launch {
                    if (health.instanceId != null && servers.any { it.id == server.id && it.instanceId != health.instanceId }) {
                        servers = servers.map { if (it.id == server.id) it.copy(instanceId = health.instanceId) else it }
                        store.save(servers)
                        syncWorkflows()
                    }
                }
            }, onCompatibleState = { notifier.cancelProtocolMismatch(server.id) })
        streams[server.id] = stream
        return QuestionWorkflowViewModel(
            baseUrl = server.baseUrl,
            protocolClient = OkHttpPostboxProtocolClient(server.baseUrl),
            stateStream = stream,
            coroutineScope = viewModelScope,
            draftStore = drafts,
            recoverProtocolMismatch = true,
            onProtocolMismatch = { reportMismatch(server, it) },
            onAnswerSubmitted = { requestId -> inbox.advanceAfterAnswer(server.key(requestId)) },
            pendingQuestionNotificationTracker = PendingQuestionNotificationTracker(),
            onPendingQuestionNotifications = { items -> notifier.postAll(items.map { it.forServer(server) }) },
            onPendingRequestIdsObserved = { ids -> notifier.reconcileServer(server, ids) }
        )
    }

    override fun onCleared() { inbox.dispose() }
}
