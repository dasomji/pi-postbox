package dev.pi.postbox.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.pi.postbox.question.*

/** Each child owns its own stream, compatibility gate, draft namespace and QuestionChatOwner. */
class UnifiedQuestionInbox(initialWorkflows: List<Pair<ConfiguredServer, QuestionWorkflowViewModel>>) {
    var workflows by mutableStateOf(initialWorkflows)
        private set
    private var active = false
    private var navigationRevision = 0L
    fun updateServers(
        servers: List<ConfiguredServer>,
        create: (ConfiguredServer) -> QuestionWorkflowViewModel,
        retryServerId: String? = null
    ) {
        workflows.filter { (old, _) -> old.id == retryServerId || servers.none { it.id == old.id } }
            .forEach { it.second.dispose() }
        val retained = workflows.filter { it.first.id != retryServerId }.associateBy { it.first.id }
        workflows = servers.map { server ->
            server to (retained[server.id]?.second ?: create(server).also { if (active) it.start(questionChatForeground = false) })
        }
        if (workflows.none { it.first.id == selectedServerId }) {
            selectedServerId = workflows.firstOrNull()?.first?.id
            selection = QuestionNavigationSelection.Queue
        }
        if (active && selection is QuestionNavigationSelection.Question) selectedWorkflow?.setQuestionChatForeground(true)
    }
    private var selectedServerId by mutableStateOf(workflows.firstOrNull()?.first?.id)
    private var selection: QuestionNavigationSelection by mutableStateOf(QuestionNavigationSelection.Queue)
    val selectedWorkflow: QuestionWorkflowViewModel? get() = workflows.firstOrNull { it.first.id == selectedServerId }?.second
    val selectedServer: ConfiguredServer? get() = workflows.firstOrNull { it.first.id == selectedServerId }?.first

    val state: QuestionWorkflowState get() {
        val selected = selectedWorkflow?.state ?: QuestionWorkflowState("")
        val server = selectedServer
        val showLabels = workflows.size > 1
        fun qualify(id: String) = server?.key(id) ?: id
        val actualSelection = when (selection) {
            is QuestionNavigationSelection.Question -> when (val child = selected.navigationSelection) {
                is QuestionNavigationSelection.Question -> QuestionNavigationSelection.Question(qualify(child.requestId))
                else -> QuestionNavigationSelection.Queue
            }
            else -> selection
        }
        return selected.copy(
            // Media and all detail operations continue to use the selected server's URL.
            protocolMismatch = null,
            errorMessage = null,
            dismissError = workflows.firstNotNullOfOrNull { it.second.state.dismissError },
            isLoading = workflows.all { it.second.state.isLoading },
            isSyncing = workflows.any { it.second.state.isSyncing },
            isRefreshing = workflows.any { it.second.state.isRefreshing },
            navigationSelection = actualSelection,
            terminalMessage = selected.terminalMessage?.let { it.copy(requestId = qualify(it.requestId)) },
            sessions = workflows.flatMap { (source, model) -> model.state.sessions.map { session ->
                session.copy(sessionId = source.key(session.sessionId), projectId = source.key(session.projectId),
                    projectName = if (showLabels) "${source.displayName} · ${session.projectName}" else session.projectName)
            } },
            pendingQuestions = workflows.flatMap { (source, model) -> model.state.pendingQuestions.map { item ->
                item.copy(requestId = source.key(item.requestId), sessionId = source.key(item.sessionId),
                    serverLabel = source.displayName.takeIf { showLabels },
                    decisionAvailable = model.state.connectionState == QuestionConnectionState.CONNECTED)
            } }.sortedWith(questionListPriorityComparator),
            visibleQuestion = selected.visibleQuestion?.copy(requestId = qualify(selected.visibleQuestion.requestId),
                sessionId = qualify(selected.visibleQuestion.sessionId), serverLabel = server?.displayName?.takeIf { showLabels }),
            questionChat = selected.questionChat?.let { it.copy(key = it.key.copy(requestId = qualify(it.key.requestId))) },
            serverStatuses = workflows.map { (source, model) -> ServerConnectionStatus(source.displayName,
                model.state.connectionState, model.state.protocolMismatch?.let { "Supports ${it.supportedVersion}; received ${it.receivedVersionLabel}" }) },
            dismissingRequestId = workflows.firstNotNullOfOrNull { (source, model) -> model.state.dismissingRequestId?.let(source::key) }
        )
    }

    fun selectQuestion(key: String) {
        navigationRevision++
        val decoded = ServerQuestionKey.decode(key) ?: return
        val target = workflows.firstOrNull { it.first.id == decoded.serverId } ?: return
        if (selectedServerId != decoded.serverId) selectedWorkflow?.setQuestionChatForeground(false)
        selectedServerId = decoded.serverId
        selection = QuestionNavigationSelection.Question(key)
        target.second.selectQuestion(decoded.requestId)
        target.second.setQuestionChatForeground(true)
    }
    fun openNotification(key: String) {
        navigationRevision++
        val decoded = ServerQuestionKey.decode(key)
            ?: workflows.singleOrNull()?.let { ServerQuestionKey(it.first.id, key) } ?: return
        val target = workflows.firstOrNull { it.first.id == decoded.serverId } ?: return
        selectedWorkflow?.setQuestionChatForeground(false)
        selectedServerId = decoded.serverId
        selection = QuestionNavigationSelection.Question(decoded.encoded)
        target.second.openQuestionFromNotification(decoded.requestId)
        target.second.setQuestionChatForeground(true)
    }
    fun showQueue() { navigationRevision++; selection = QuestionNavigationSelection.Queue; selectedWorkflow?.setQuestionChatForeground(false) }
    fun selectProject(id: String) { navigationRevision++; selection = QuestionNavigationSelection.Project(id); selectedWorkflow?.setQuestionChatForeground(false) }
    fun selectSession(id: String) { navigationRevision++; selection = QuestionNavigationSelection.Session(id); selectedWorkflow?.setQuestionChatForeground(false) }
    fun dismissQuestion(key: String) {
        val decoded = ServerQuestionKey.decode(key) ?: return
        workflows.firstOrNull { it.first.id == decoded.serverId }?.second?.dismissQuestion(decoded.requestId)
    }
    fun submitAnswer(note: String? = null) {
        val server = selectedServer ?: return
        val revision = navigationRevision
        selectedWorkflow?.submitAnswer(note) { requestId ->
            if (navigationRevision == revision) advanceAfterAnswer(server.key(requestId))
        }
    }
    fun advanceAfterAnswer(answeredKey: String? = null) {
        if (answeredKey != null && selection != QuestionNavigationSelection.Question(answeredKey)) return
        state.pendingQuestions.firstOrNull { it.requestId != answeredKey }?.let { selectQuestion(it.requestId) } ?: showQueue()
    }
    fun refresh() = workflows.forEach { it.second.refreshQuestions() }
    fun start() {
        active = true
        workflows.forEach { it.second.start(questionChatForeground = false) }
        if (selection is QuestionNavigationSelection.Question) selectedWorkflow?.setQuestionChatForeground(true)
    }
    fun close() { active = false; workflows.forEach { it.second.close() } }
    fun dispose() = workflows.forEach { it.second.dispose() }
}

data class ServerConnectionStatus(val label: String, val connection: QuestionConnectionState, val detail: String? = null)
