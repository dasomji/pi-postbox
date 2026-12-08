package dev.pi.postbox

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import dev.pi.postbox.notification.AndroidNotificationPermissionController
import dev.pi.postbox.notification.AndroidPendingQuestionNotifier
import dev.pi.postbox.notification.NotificationLaunchState
import dev.pi.postbox.notification.NotificationPermissionState
import dev.pi.postbox.onboarding.InvalidServerUrlReason
import dev.pi.postbox.onboarding.OkHttpPostboxHealthVerifier
import dev.pi.postbox.onboarding.ServerOnboardingState
import dev.pi.postbox.onboarding.ServerOnboardingViewModel
import dev.pi.postbox.onboarding.ServerUrlWarning
import dev.pi.postbox.protocol.ProtocolMismatchNotice
import dev.pi.postbox.protocol.ProtocolSupportLabel
import dev.pi.postbox.push.PostboxFcmTokenRegistration
import dev.pi.postbox.push.ProtocolMismatchEvidenceStore
import dev.pi.postbox.question.QuestionWorkflowScreen
import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.server.ConnectedInboxViewModel
import dev.pi.postbox.server.ServerListOnboardingStore
import dev.pi.postbox.server.ServerSettingsScreen
import dev.pi.postbox.server.SharedPreferencesServerListStore
import dev.pi.postbox.ui.theme.PostalColors
import dev.pi.postbox.ui.theme.PostboxTheme
import dev.pi.postbox.ui.theme.postalStripes
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var notificationPermissionController: AndroidNotificationPermissionController
    private var notificationPermissionState: NotificationPermissionState by mutableStateOf(NotificationPermissionState.Unknown)
    private lateinit var notificationLaunch: NotificationLaunchState

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationPermissionState = if (granted) NotificationPermissionState.Granted else NotificationPermissionState.Denied
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notificationPermissionController = AndroidNotificationPermissionController(applicationContext)
        notificationPermissionState = notificationPermissionController.currentState()
        notificationLaunch = NotificationLaunchState(intent, savedInstanceState)
        AndroidPendingQuestionNotifier(applicationContext).pruneConfiguredServers()
        PostboxFcmTokenRegistration.retryUnregistrations(applicationContext)

        val connectedInbox = ViewModelProvider(this)[ConnectedInboxViewModel::class.java]
        setContent {
            val viewModel = remember {
                ServerOnboardingViewModel(
                    verifier = OkHttpPostboxHealthVerifier(),
                    store = ServerListOnboardingStore(SharedPreferencesServerListStore(applicationContext))
                )
            }
            LaunchedEffect(viewModel) {
                viewModel.loadSavedServerUrlFromUi()
            }

            PostboxApp(
                mismatchEvidence = notificationLaunch.mismatchKey?.let { ProtocolMismatchEvidenceStore(applicationContext).load(it) },
                onDismissMismatch = notificationLaunch::dismissMismatch,
                viewModel = viewModel,
                connectedInbox = connectedInbox,
                lifecycle = lifecycle,
                notificationPermissionState = notificationPermissionState,
                openQuestionRequestId = notificationLaunch.questionRequestId,
                onOpenQuestionRequestConsumed = notificationLaunch::consumeQuestion,
                onRequestNotificationPermissionIfNeeded = ::requestNotificationPermissionIfNeeded
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        notificationLaunch.onNewIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        notificationLaunch.save(outState)
        super.onSaveInstanceState(outState)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (notificationPermissionController.shouldRequestRuntimePermission()) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun RequestNotificationPermissionOnce(onRequestNotificationPermissionIfNeeded: () -> Unit) {
    LaunchedEffect(Unit) {
        onRequestNotificationPermissionIfNeeded()
    }
}

@Composable
private fun PostboxApp(
    mismatchEvidence: dev.pi.postbox.push.ServerMismatchEvidence?,
    onDismissMismatch: () -> Unit,
    viewModel: ServerOnboardingViewModel,
    connectedInbox: ConnectedInboxViewModel,
    lifecycle: Lifecycle,
    notificationPermissionState: NotificationPermissionState,
    openQuestionRequestId: String?,
    onOpenQuestionRequestConsumed: () -> Unit,
    onRequestNotificationPermissionIfNeeded: () -> Unit
) {
    PostboxTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            if (mismatchEvidence != null) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = onDismissMismatch,
                    title = { Text("${mismatchEvidence.server.displayName}: Postbox update required") },
                    text = { ProtocolMismatchNotice(mismatchEvidence.mismatch()) },
                    confirmButton = { Button(onClick = onDismissMismatch) { Text("Back to inbox") } }
                )
            }
            val servers = connectedInbox.servers
            LaunchedEffect(viewModel.state) {
                if (viewModel.state is ServerOnboardingState.Ready) connectedInbox.reloadServers()
            }
            if (servers.isNotEmpty()) {
                RequestNotificationPermissionOnce(onRequestNotificationPermissionIfNeeded)
                ConnectedQuestionWorkflow(
                    connectedInbox, lifecycle, notificationPermissionState, openQuestionRequestId,
                    onOpenQuestionRequestConsumed,
                    onServersChanged = { updated ->
                        connectedInbox.saveServers(updated)
                        if (updated.isEmpty()) viewModel.editServerUrl()
                    }
                )
            } else {
                ServerOnboardingScreen(viewModel.serverUrl, viewModel.state, viewModel::onServerUrlChanged) {
                    viewModel.verifyAndSaveFromUi()
                }
            }
        }
    }
}

@Composable
private fun ServerOnboardingScreen(
    serverUrl: String,
    state: ServerOnboardingState,
    onServerUrlChanged: (String) -> Unit,
    onVerify: suspend () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val verifying = state is ServerOnboardingState.Verifying

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(24.dp),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "Connect to Pi Postbox",
                style = MaterialTheme.typography.headlineMedium,
                color = PostalColors.text
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Enter the explicit HTTPS Tailnet URL for your Postbox server.",
                style = MaterialTheme.typography.bodyLarge,
                color = PostalColors.subtle
            )
            Spacer(modifier = Modifier.height(24.dp))
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = serverUrl,
                onValueChange = onServerUrlChanged,
                label = { Text("Server URL") },
                placeholder = { Text("https://postbox.tailnet.example:32187") },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = PostalColors.attentionBorder,
                    unfocusedBorderColor = PostalColors.border,
                    focusedContainerColor = PostalColors.elevated,
                    unfocusedContainerColor = PostalColors.elevated,
                    cursorColor = PostalColors.attention,
                    focusedLabelColor = PostalColors.subtle,
                    unfocusedLabelColor = PostalColors.muted,
                    focusedTextColor = PostalColors.text,
                    unfocusedTextColor = PostalColors.text
                ),
                isError = state is ServerOnboardingState.InvalidUrl ||
                    state is ServerOnboardingState.Unreachable ||
                    state is ServerOnboardingState.NonPostboxServer ||
                    state is ServerOnboardingState.InvalidHealthResponse ||
                    state is ServerOnboardingState.IncompatibleProtocol,
                supportingText = { OnboardingSupportingText(state) }
            )
            if (state is ServerOnboardingState.IncompatibleProtocol) {
                Spacer(modifier = Modifier.height(12.dp))
                ProtocolMismatchNotice(state.mismatch)
            }
            Spacer(modifier = Modifier.height(16.dp))
            Button(
                enabled = !verifying,
                onClick = {
                    coroutineScope.launch { onVerify() }
                }
            ) {
                Text(if (verifying) "Checking…" else "Verify server")
            }
        }

        ProtocolSupportLabel(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp)
        )

        // Airmail envelope edge along the bottom, matching the question screen.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(3.dp)
                .alpha(0.7f)
                .postalStripes()
        )
    }
}

@Composable
private fun OnboardingSupportingText(state: ServerOnboardingState) {
    val text = when (state) {
        is ServerOnboardingState.InvalidUrl -> when (state.reason) {
            InvalidServerUrlReason.MISSING_SCHEME -> "Include an explicit http:// or https:// scheme."
            InvalidServerUrlReason.UNSUPPORTED_SCHEME -> "Only http:// and https:// server URLs are supported."
            InvalidServerUrlReason.MALFORMED_URL -> "Enter a valid server URL."
            InvalidServerUrlReason.NON_LOCAL_HTTP -> "Use HTTPS, or http://localhost, http://127.0.0.1, or http://10.0.2.2 for local development."
        }
        is ServerOnboardingState.Unreachable -> "Could not reach ${state.baseUrl}. Check the URL and try again."
        is ServerOnboardingState.NonPostboxServer -> "${state.baseUrl} answered, but it is not a Pi Postbox server."
        is ServerOnboardingState.InvalidHealthResponse -> "${state.baseUrl} did not return a valid Postbox health response."
        is ServerOnboardingState.IncompatibleProtocol ->
            "Protocol mismatch. This Android build supports protocol ${state.mismatch.supportedVersion}; " +
                "the server reports ${state.mismatch.receivedVersionLabel}. Update Android or the Postbox server so their protocol versions match."
        is ServerOnboardingState.Verifying -> "Checking ${state.baseUrl}/healthz…"
        else -> "The app will verify /healthz before saving this URL."
    }
    val warning = when (state) {
        is ServerOnboardingState.Verifying -> state.warning
        is ServerOnboardingState.Unreachable -> state.warning
        is ServerOnboardingState.NonPostboxServer -> state.warning
        is ServerOnboardingState.InvalidHealthResponse -> state.warning
        is ServerOnboardingState.IncompatibleProtocol -> state.warning
        else -> null
    }
    val warningText = warning?.toDisplayText()

    Text(text = if (warningText == null) text else "$text $warningText")
}

private fun ServerUrlWarning.toDisplayText(): String = when (this) {
    ServerUrlWarning.LOCAL_HTTP_ONLY -> "Local HTTP is for emulator/development use only; use HTTPS for Tailnet servers."
}

@Composable
private fun ConnectedQuestionWorkflow(
    connectedInbox: ConnectedInboxViewModel,
    lifecycle: Lifecycle,
    notificationPermissionState: NotificationPermissionState,
    openQuestionRequestId: String?,
    onOpenQuestionRequestConsumed: () -> Unit,
    onServersChanged: (List<ConfiguredServer>) -> Unit
) {
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var chatSettingsServerId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(openQuestionRequestId) {
        if (openQuestionRequestId != null) { settingsOpen = false; chatSettingsServerId = null }
    }
    val appContext = LocalContext.current.applicationContext
    val servers = connectedInbox.servers
    val inbox = connectedInbox.inbox
    DisposableEffect(inbox, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> inbox.start()
                Lifecycle.Event.ON_STOP -> inbox.close()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) inbox.start()
        onDispose { lifecycle.removeObserver(observer); inbox.close() }
    }
    LaunchedEffect(inbox.workflows, notificationPermissionState) {
        inbox.workflows.forEach { it.second.updateNotificationPermissionState(notificationPermissionState) }
    }
    val connectedServerIds = inbox.workflows.filter {
        it.second.state.connectionState == dev.pi.postbox.question.QuestionConnectionState.CONNECTED
    }.map { it.first.id }
    LaunchedEffect(connectedServerIds) {
        servers.filter { it.id in connectedServerIds }.forEach { server ->
            PostboxFcmTokenRegistration.registerIfAvailable(appContext, server.baseUrl)
        }
    }
    LaunchedEffect(inbox.workflows, openQuestionRequestId) {
        openQuestionRequestId?.let { inbox.openNotification(it); onOpenQuestionRequestConsumed() }
    }
    val chatServer = servers.firstOrNull { it.id == chatSettingsServerId }
    if (chatServer != null) {
        dev.pi.postbox.settings.PostboxSettingsScreen(chatServer.baseUrl, lifecycle, { chatSettingsServerId = null }, {})
        return
    }
    if (settingsOpen) {
        ServerSettingsScreen(servers, onServersChanged, connectedInbox::reverify,
            { chatSettingsServerId = it.id }, { settingsOpen = false })
        return
    }
    val workflowViewModel = inbox.selectedWorkflow ?: return
    val questionChatKey = workflowViewModel.state.questionChat?.key
    QuestionWorkflowScreen(
        state = inbox.state,
        onShowQueue = inbox::showQueue,
        onSelectProject = inbox::selectProject,
        onSelectSession = inbox::selectSession,
        onSelectQuestion = inbox::selectQuestion,
        onToggleOption = workflowViewModel::toggleOption,
        onNoteChanged = workflowViewModel::updateNote,
        onRetryDraftSave = workflowViewModel::retryDraftSave,
        onSubmitAnswer = inbox::submitAnswer,
        onCancelQuestion = workflowViewModel::cancelQuestion,
        onDismissQuestion = inbox::dismissQuestion,
        onEditServerUrl = { settingsOpen = true },
        onOpenSettings = { settingsOpen = true },
        onRefresh = inbox::refresh,
        onStartQuestionChat = workflowViewModel::startQuestionChat,
        onRetryQuestionChat = workflowViewModel::retryQuestionChat,
        onDiscardQuestionChatRetry = workflowViewModel::discardQuestionChatRetry,
        onSelectQuestionChatTab = workflowViewModel::selectQuestionChatTab,
        onQuestionChatDraftChanged = workflowViewModel::updateQuestionChatDraft,
        onSendQuestionChatDraft = workflowViewModel::sendQuestionChatDraft,
        onSendQuestionChatStarter = workflowViewModel::sendQuestionChatStarter,
        onStopQuestionChat = workflowViewModel::stopQuestionChat,
        onReviewQuestionChatSuggestion = { workflowViewModel.reviewQuestionChatSuggestion(it, questionChatKey) },
        onConsumeSuggestionReview = workflowViewModel::consumeQuestionChatSuggestionReview,
        onRetrySuggestionReview = workflowViewModel::retryQuestionChatSuggestionReview,
        onHandleBack = workflowViewModel::handleBack,
        serverIdentityText = connectedInbox.serverIdentityText
    )
}

@Preview(showBackground = true)
@Composable
private fun ServerOnboardingPreview() {
    PostboxTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            ServerOnboardingScreen(
                serverUrl = "",
                state = ServerOnboardingState.Editing(),
                onServerUrlChanged = {},
                onVerify = {}
            )
        }
    }
}
