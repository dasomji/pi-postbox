package dev.pi.postbox.question

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.pi.postbox.R
import dev.pi.postbox.protocol.OTHER_OPTION_VALUE
import dev.pi.postbox.protocol.ProtocolSupportLabel
import dev.pi.postbox.questionchat.QuestionChatSuggestedOptionReview
import dev.pi.postbox.questionchat.SuggestedOptionReviewPhase
import dev.pi.postbox.questionchat.QuestionChatStarter
import dev.pi.postbox.questionchat.QuestionChatWorkspaceTab
import dev.pi.postbox.ui.theme.CrossIcon
import dev.pi.postbox.ui.theme.EnvelopeIcon
import dev.pi.postbox.ui.theme.MenuIcon
import dev.pi.postbox.ui.theme.NoteIcon
import dev.pi.postbox.ui.theme.PaperPlaneIcon
import dev.pi.postbox.ui.theme.PostalCaptionStyle
import dev.pi.postbox.ui.theme.PostalColors
import dev.pi.postbox.ui.theme.PostalDisplayFontFamily
import dev.pi.postbox.ui.theme.PostboxTheme
import dev.pi.postbox.ui.theme.dashedBorder
import dev.pi.postbox.ui.theme.letterPaper
import dev.pi.postbox.ui.theme.postalStripes
import dev.pi.postbox.ui.theme.stampEdge
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuestionWorkflowScreen(
    state: QuestionWorkflowState,
    onShowQueue: () -> Unit,
    onSelectProject: (String) -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectQuestion: (String) -> Unit,
    onToggleOption: (String) -> Unit,
    onNoteChanged: (String) -> Unit,
    onRetryDraftSave: () -> Unit,
    onSubmitAnswer: (note: String?) -> Unit,
    onCancelQuestion: (note: String?) -> Unit,
    onDismissQuestion: (String) -> Unit,
    onEditServerUrl: () -> Unit,
    onRefresh: () -> Unit,
    onStartQuestionChat: () -> Unit,
    onRetryQuestionChat: () -> Unit,
    onSelectQuestionChatTab: (QuestionChatWorkspaceTab) -> Unit,
    onQuestionChatDraftChanged: (String) -> Unit,
    onSendQuestionChatDraft: () -> Unit,
    onSendQuestionChatStarter: (QuestionChatStarter) -> Unit,
    onStopQuestionChat: () -> Unit,
    onReviewQuestionChatSuggestion: (String) -> Unit,
    onHandleBack: () -> Boolean,
    modifier: Modifier = Modifier,
    serverIdentityText: String? = null,
    onOpenSettings: () -> Unit = {},
    onDiscardQuestionChatRetry: () -> Unit = {},
    onConsumeSuggestionReview: (QuestionChatSuggestedOptionReview) -> Boolean = { false },
    onRetrySuggestionReview: (QuestionChatSuggestedOptionReview) -> Unit = {}
) {
    // Set when the answer is stamped (submitted); cleared again if the submit errors.
    var stampedRequestId by remember { mutableStateOf<String?>(null) }
    val visibleQuestion = state.visibleQuestion
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val coroutineScope = rememberCoroutineScope()

    val drawerOpeningOrOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open
    BackHandler(
        enabled = drawerOpeningOrOpen || state.questionChat?.selectedTab == QuestionChatWorkspaceTab.CHAT,
        onBack = {
            if (drawerOpeningOrOpen) coroutineScope.launch { drawerState.close() }
            else onHandleBack()
        }
    )

    LaunchedEffect(
        stampedRequestId,
        visibleQuestion?.requestId,
        visibleQuestion?.submissionError,
        visibleQuestion?.terminalState
    ) {
        val stamped = stampedRequestId ?: return@LaunchedEffect
        val stampedStillVisible = visibleQuestion?.requestId == stamped
        if (stampedStillVisible && visibleQuestion?.submissionError != null) {
            stampedRequestId = null
        } else if (!stampedStillVisible || visibleQuestion.terminalState != null) {
            // Delivered: hold the stamp briefly, like the web view, before moving on.
            delay(900)
            stampedRequestId = null
        }
    }

    ModalNavigationDrawer(
        modifier = modifier,
        drawerState = drawerState,
        scrimColor = Color.Black.copy(alpha = 0.3f),
        drawerContent = {
            ModalDrawerSheet(
                drawerShape = RectangleShape,
                drawerContainerColor = PostalColors.surface,
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth(0.85f)
                    .testTag("navigation-drawer")
            ) {
                NavigationSidebar(
                    state = state,
                    onShowQueue = {
                        onShowQueue()
                        coroutineScope.launch { drawerState.close() }
                    },
                    onSelectProject = { projectId ->
                        onSelectProject(projectId)
                        coroutineScope.launch { drawerState.close() }
                    },
                    onSelectSession = { sessionId ->
                        onSelectSession(sessionId)
                        coroutineScope.launch { drawerState.close() }
                    },
                    onSelectQuestion = { requestId ->
                        onSelectQuestion(requestId)
                        coroutineScope.launch { drawerState.close() }
                    },
                    onDismissQuestion = onDismissQuestion,
                    serverIdentityText = serverIdentityText,
                    onOpenSettings = { coroutineScope.launch { drawerState.close() }; onOpenSettings() },
                    onEditServerUrl = {
                        coroutineScope.launch { drawerState.close() }
                        onEditServerUrl()
                    }
                )
            }
        }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(PostalColors.canvas)
        ) {
            val activeQuestionChat = state.questionChat?.takeIf {
                state.navigationSelection is QuestionNavigationSelection.Question &&
                    state.visibleQuestion?.requestId == it.key.requestId
            }
            val hideBottomChatChrome = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            val questionInsets = if (activeQuestionChat?.selectedTab == QuestionChatWorkspaceTab.CHAT) Modifier else Modifier.imePadding()
            Column(modifier = Modifier.fillMaxSize().then(questionInsets)) {
                WorkflowTopBar(
                    state = state,
                    onOpenNavigation = { coroutineScope.launch { drawerState.open() } }
                )

                PullToRefreshBox(
                    isRefreshing = state.isRefreshing,
                    onRefresh = onRefresh,
                    modifier = Modifier
                        .weight(1f)
                        .testTag(QUESTION_PULL_REFRESH_TEST_TAG)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ConnectionNotice(state)

                        state.terminalMessage?.takeUnless {
                            visibleQuestion?.requestId == it.requestId && visibleQuestion.terminalState != null &&
                                state.navigationSelection is QuestionNavigationSelection.Question
                        }?.let { message ->
                            PostalMessageCard(
                                title = "Question resolved",
                                body = message.message
                            )
                        }
                        state.errorMessage?.let { error ->
                            PostalMessageCard(
                                title = "Unable to load questions",
                                body = error,
                                tone = PostalMessageTone.DANGER
                            )
                        }

                        if (state.isLoading) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState()),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Loading Postbox questions…",
                                    color = PostalColors.subtle
                                )
                            }
                        } else {
                            when (val selection = state.navigationSelection) {
                                QuestionNavigationSelection.Queue -> QuestionQueueView(
                                    title = "Questions waiting for you",
                                    subtitle = "All pending Postbox decisions, oldest first.",
                                    questions = state.pendingQuestions,
                                    dismissEnabled = state.queueDismissAvailable,
                                    isSyncing = state.isSyncing,
                                    onSelectQuestion = onSelectQuestion,
                                    onDismissQuestion = onDismissQuestion,
                                    modifier = Modifier.weight(1f)
                                )
                                is QuestionNavigationSelection.Project -> {
                                    val sessions = visibleSidebarSessions(state.sessions, state.snapshotTimestamp)
                                        .filter { it.projectId == selection.projectId }
                                    val sessionIds = sessions.mapTo(mutableSetOf()) { it.sessionId }
                                    QuestionQueueView(
                                        title = sessions.firstOrNull()?.projectName ?: "Project",
                                        subtitle = "Pending Postbox decisions for this project, oldest first.",
                                        questions = state.pendingQuestions.filter { it.sessionId in sessionIds },
                                        dismissEnabled = state.queueDismissAvailable,
                                        isSyncing = state.isSyncing,
                                        onSelectQuestion = onSelectQuestion,
                                        onDismissQuestion = onDismissQuestion,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                is QuestionNavigationSelection.Session -> {
                                    val session = state.sessions.firstOrNull { it.sessionId == selection.sessionId }
                                    if (session == null) {
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth()
                                                .verticalScroll(rememberScrollState())
                                        ) {
                                            PostalMessageCard(
                                                title = "Session ended",
                                                body = "This Pi session is no longer registered."
                                            )
                                        }
                                    } else {
                                        SessionDetailView(
                                            session = session,
                                            questions = state.pendingQuestions.filter { it.sessionId == session.sessionId },
                                            dismissEnabled = state.queueDismissAvailable,
                                            onSelectQuestion = onSelectQuestion,
                                            onDismissQuestion = onDismissQuestion,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                                is QuestionNavigationSelection.Question, null -> {
                                    if (visibleQuestion == null) {
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth()
                                                .verticalScroll(rememberScrollState())
                                        ) {
                                            EmptyQuestionsCard(isSyncing = state.isSyncing)
                                        }
                                    } else {
                                        val session = state.sessions.firstOrNull {
                                            it.sessionId == visibleQuestion.sessionId
                                        }
                                        val listItem = state.pendingQuestions.firstOrNull {
                                            it.requestId == visibleQuestion.requestId
                                        }
                                        val questionChat = state.questionChat?.takeIf { it.key.requestId == visibleQuestion.requestId }
                                        if (questionChat?.selectedTab == QuestionChatWorkspaceTab.CHAT) {
                                            QuestionChatPanel(
                                                workflow = questionChat,
                                                onRetry = onRetryQuestionChat,
                                                onDiscard = onDiscardQuestionChatRetry,
                                                onStart = onStartQuestionChat,
                                                onDraftChanged = onQuestionChatDraftChanged,
                                                onSendDraft = onSendQuestionChatDraft,
                                                onSendStarter = onSendQuestionChatStarter,
                                                onStop = onStopQuestionChat,
                                                onReviewSuggestion = onReviewQuestionChatSuggestion,
                                                modifier = Modifier.weight(1f)
                                            )
                                        } else {
                                            QuestionDetailCard(
                                                baseUrl = state.baseUrl,
                                                question = visibleQuestion,
                                                askedAgo = listItem?.createdAt?.let(::formatTimeAgo),
                                                questionChat = questionChat,
                                                onConsumeSuggestionReview = onConsumeSuggestionReview,
                                                onRetrySuggestionReview = onRetrySuggestionReview,
                                                onToggleOption = onToggleOption,
                                                onNoteChanged = onNoteChanged,
                                                onRetryDraftSave = onRetryDraftSave,
                                                onSubmitAnswer = { note ->
                                                    stampedRequestId = visibleQuestion.requestId
                                                    onSubmitAnswer(note)
                                                },
                                                onCancelQuestion = onCancelQuestion,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                activeQuestionChat?.takeIf { !hideBottomChatChrome }?.let { questionChat ->
                    QuestionChatTabRow(
                        selectedTab = questionChat.selectedTab,
                        onSelectTab = { tab ->
                            if (
                                tab == QuestionChatWorkspaceTab.CHAT &&
                                    !questionChat.owner.knownStarted &&
                                    questionChat.owner.session == null
                            ) {
                                onStartQuestionChat()
                            } else {
                                onSelectQuestionChatTab(tab)
                            }
                        }
                    )
                }

                if (!hideBottomChatChrome) {
                    // Airmail envelope edge pinned along the bottom of the screen,
                    // resting above the gesture navigation area.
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

            if (stampedRequestId != null) {
                DeliveredStampOverlay(
                    delivering = visibleQuestion?.requestId == stampedRequestId && visibleQuestion?.isSubmitting == true,
                    onDismiss = { stampedRequestId = null }
                )
            }
        }
    }
}

/** Mobile top bar like the web: hamburger toggle, status dot, and the postal masthead. */
@Composable
private fun WorkflowTopBar(
    state: QuestionWorkflowState,
    onOpenNavigation: () -> Unit
) {
    val header = questionHeader(state)
    val connectionColor = connectionStatusColor(state.connectionState)
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(PostalColors.surface)
                // Extend the surface color under the translucent status bar, but keep
                // the bar content (hamburger, masthead) below it.
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .border(1.dp, PostalColors.border, RoundedCornerShape(8.dp))
                    .background(PostalColors.elevated)
                    .clickable(onClick = onOpenNavigation),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = MenuIcon,
                    contentDescription = "Open navigation",
                    tint = PostalColors.subtle,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = header.projectName,
                    style = MaterialTheme.typography.headlineSmall.copy(fontSize = 22.sp),
                    color = PostalColors.attention,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                header.branch?.let { branch ->
                    Text(text = branch, fontSize = 12.sp, color = PostalColors.muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(
                text = "${header.repositoryCount} | ${state.pendingQuestions.size}",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = connectionColor,
                modifier = Modifier
                    .semantics { contentDescription = "${header.repositoryCount} questions in this repository, ${state.pendingQuestions.size} total. ${state.connectionState.name.lowercase().replace('_', ' ')}" }
                    .clip(CircleShape)
                    .background(connectionColor.copy(alpha = 0.1f))
                    .border(1.dp, connectionColor.copy(alpha = 0.5f), CircleShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
        HorizontalDivider(color = PostalColors.border)
    }
}

@Composable
private fun OpenCountPill(count: Int) {
    Text(text = "$count", fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        color = PostalColors.attentionForeground,
        modifier = Modifier.clip(CircleShape).background(PostalColors.attention.copy(alpha = 0.1f))
            .border(1.dp, PostalColors.attentionBorder, CircleShape).padding(horizontal = 10.dp, vertical = 2.dp))
}

@Composable
private fun ConnectionStatusDot(connectionState: QuestionConnectionState) {
    Box(Modifier.size(8.dp).background(connectionStatusColor(connectionState), CircleShape))
}

@Composable
private fun ConnectionNotice(state: QuestionWorkflowState) {
    if (!state.hasConnectionNotice) return
    if (state.serverStatuses.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            state.serverStatuses.forEach { server ->
                Text(
                    text = "${server.label}: ${server.connection.name.lowercase().replace('_', ' ')}${server.detail?.let { " · $it" }.orEmpty()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = connectionStatusColor(server.connection)
                )
            }
        }
        return
    }
    if (state.connectionState == QuestionConnectionState.CONNECTED) return
    val connectionText = when (state.connectionState) {
        QuestionConnectionState.CONNECTING -> "Connecting"
        QuestionConnectionState.DISCONNECTED -> "Disconnected"
        QuestionConnectionState.ERROR -> "Connection error"
        QuestionConnectionState.INCOMPATIBLE_PROTOCOL -> "Protocol mismatch"
        QuestionConnectionState.CONNECTED -> ""
    }
    Text(
        text = "$connectionText. Submit and Cancel are unavailable until the server reconnects. Your draft is kept.",
        style = MaterialTheme.typography.bodySmall,
        color = if (state.connectionState == QuestionConnectionState.ERROR) {
            PostalColors.dangerForeground
        } else {
            PostalColors.warningForeground
        }
    )
}

private fun connectionStatusColor(connectionState: QuestionConnectionState): Color = when (connectionState) {
    QuestionConnectionState.CONNECTED -> PostalColors.success
    QuestionConnectionState.CONNECTING -> PostalColors.borderStrong
    QuestionConnectionState.DISCONNECTED -> PostalColors.warning
    QuestionConnectionState.ERROR, QuestionConnectionState.INCOMPATIBLE_PROTOCOL -> PostalColors.danger
}

/**
 * Sidebar drawer mirroring the web dashboard: masthead on top, sessions and
 * their open questions grouped by project, followed by server controls. The
 * entire drawer scrolls so compact-height windows keep every destination reachable.
 */
@Composable
private fun NavigationSidebar(
    state: QuestionWorkflowState,
    onShowQueue: () -> Unit,
    onSelectProject: (String) -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectQuestion: (String) -> Unit,
    onDismissQuestion: (String) -> Unit,
    serverIdentityText: String?,
    onOpenSettings: () -> Unit,
    onEditServerUrl: () -> Unit
) {
    val groups = remember(state.sessions, state.pendingQuestions, state.snapshotTimestamp) {
        buildSidebarGroups(state.sessions, state.pendingQuestions, state.snapshotTimestamp)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight).testTag("navigation-scroll")
        ) {
            val queueSelected = state.navigationSelection == QuestionNavigationSelection.Queue
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (queueSelected) PostalColors.attention.copy(alpha = 0.08f) else Color.Transparent)
                    .clickable(onClickLabel = "Show all open questions", onClick = onShowQueue)
                    .semantics { selected = queueSelected }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ConnectionStatusDot(state.connectionState)
                Text(
                    text = "Pi Postbox",
                    fontFamily = PostalDisplayFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                    color = PostalColors.attention,
                    modifier = Modifier.weight(1f)
                )
                OpenCountPill(count = state.pendingQuestions.size)
            }
            HorizontalDivider(color = PostalColors.border)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                state.dismissError?.let { error ->
                    Text(
                        text = error,
                        fontSize = 12.sp,
                        color = PostalColors.dangerForeground,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(PostalColors.danger.copy(alpha = 0.1f))
                            .padding(8.dp)
                    )
                }

                if (state.isLoading) {
                    Text(
                        text = "Loading sessions…",
                        style = MaterialTheme.typography.bodySmall,
                        color = PostalColors.muted,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
                    )
                } else if (groups.isEmpty()) {
                    Text(
                        text = "No active Pi sessions. Start Pi with the Postbox extension configured to this server.",
                        style = MaterialTheme.typography.bodySmall,
                        color = PostalColors.muted,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
                    )
                } else {
                    groups.forEach { group ->
                        SidebarProjectSection(
                            group = group,
                            navigationSelection = state.navigationSelection,
                            dismissEnabled = state.queueDismissAvailable,
                            onSelectProject = onSelectProject,
                            onSelectSession = onSelectSession,
                            onSelectQuestion = onSelectQuestion,
                            onDismissQuestion = onDismissQuestion
                        )
                    }
                }
            }

            // Fill short drawers; when content is taller, the whole column scrolls.
            Spacer(Modifier.weight(1f))
            HorizontalDivider(color = PostalColors.border)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onOpenSettings) { Text("Settings") }
                state.notificationStatusMessage?.let { statusMessage ->
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = PostalColors.muted
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.dp, PostalColors.border, RoundedCornerShape(8.dp))
                        .background(PostalColors.elevated)
                        .clickable(onClick = onEditServerUrl)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = if (state.serverStatuses.isEmpty()) "Edit server URL" else "Manage servers",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = PostalColors.subtle
                    )
                    Text(
                        text = state.baseUrl,
                        fontSize = 11.sp,
                        color = PostalColors.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                ProtocolSupportLabel(modifier = Modifier.padding(horizontal = 4.dp))
                serverIdentityText?.let { identity ->
                    Text(
                        text = identity,
                        style = MaterialTheme.typography.bodySmall,
                        color = PostalColors.muted,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }
        }
    }
}

/**
 * One project row like the web sidebar: project name on the left, one activity
 * dot per session on the right, and the project's open questions underneath.
 */
@Composable
private fun SidebarProjectSection(
    group: SidebarProjectGroup,
    navigationSelection: QuestionNavigationSelection?,
    dismissEnabled: Boolean,
    onSelectProject: (String) -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectQuestion: (String) -> Unit,
    onDismissQuestion: (String) -> Unit
) {
    val hasProjectDestination = group.sessions.isNotEmpty()
    val projectSelected = navigationSelection == QuestionNavigationSelection.Project(group.projectId)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = group.projectName.uppercase(),
                style = PostalCaptionStyle.copy(color = PostalColors.text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (projectSelected) PostalColors.attention.copy(alpha = 0.08f) else Color.Transparent)
                    .then(
                        if (hasProjectDestination) {
                            Modifier
                                .clickable(
                                    onClickLabel = "Show open questions for ${group.projectName}",
                                    onClick = { onSelectProject(group.projectId) }
                                )
                                .semantics { selected = projectSelected }
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 8.dp, vertical = 16.dp)
            )
            if (group.sessions.size > MAX_INDIVIDUAL_SESSION_DOTS) {
                AggregateSessionIndicator(
                    group = group,
                    selected = projectSelected,
                    onClick = { onSelectProject(group.projectId) }
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    group.sessions.forEach { session ->
                        val hasOpenQuestion = group.questions.any { it.sessionId == session.sessionId }
                        val sessionSelected = navigationSelection ==
                            QuestionNavigationSelection.Session(session.sessionId)
                        val label = sidebarSessionLabel(session)
                        val status = sessionStatusLabel(session, hasOpenQuestion)
                        Box(
                            modifier = Modifier
                                // 12dp dot in a 24dp slot: the visible gap equals one dot diameter.
                                .width(24.dp)
                                .height(48.dp)
                                .clickable(
                                    onClickLabel = "Show session $label",
                                    onClick = { onSelectSession(session.sessionId) }
                                )
                                .semantics {
                                    contentDescription = "$label — $status"
                                    selected = sessionSelected
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (sessionSelected) {
                                            PostalColors.attention.copy(alpha = 0.1f)
                                        } else {
                                            Color.Transparent
                                        }
                                    )
                                    .border(
                                        width = 1.dp,
                                        color = if (sessionSelected) {
                                            PostalColors.attentionBorder
                                        } else {
                                            Color.Transparent
                                        },
                                        shape = CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(12.dp)
                                        .background(sessionDotColor(session, hasOpenQuestion), CircleShape)
                                )
                            }
                        }
                    }
                }
            }
        }
        group.questions.forEach { question ->
            QuestionListItem(
                question = question,
                selected = navigationSelection == QuestionNavigationSelection.Question(question.requestId),
                dismissEnabled = dismissEnabled,
                onClick = { onSelectQuestion(question.requestId) },
                onDismiss = { onDismissQuestion(question.requestId) }
            )
        }
    }
}

/**
 * Same semantics as the web sidebar dot: red needs you, green is working,
 * blue is done/idle, gray is offline or unknown.
 */
private fun sessionDotColor(session: QuestionSessionUiState, hasOpenQuestion: Boolean): Color = when {
    session.presence == "offline" -> PostalColors.borderStrong
    hasOpenQuestion || session.semanticState == "blocked" || session.semanticState == "waiting_for_postbox" -> PostalColors.attention
    session.semanticState == "working" -> PostalColors.success
    session.semanticState == "idle" -> PostalColors.history
    else -> PostalColors.borderStrong
}

private fun sidebarSessionLabel(session: QuestionSessionUiState): String =
    session.branch ?: session.title ?: session.sessionId.take(8)

private fun sessionStatusLabel(session: QuestionSessionUiState, hasOpenQuestion: Boolean): String = when {
    session.presence == "offline" -> "Offline"
    hasOpenQuestion || session.semanticState == "blocked" || session.semanticState == "waiting_for_postbox" -> "Needs you"
    session.semanticState == "working" -> "Working"
    session.semanticState == "idle" -> "Done"
    else -> "Unknown status"
}

internal const val MAX_INDIVIDUAL_SESSION_DOTS = 3

internal enum class AggregateSessionStatus {
    BLOCKED,
    WORKING,
    IDLE,
    OFFLINE
}

/** Blocked wins over working so the aggregate never hides an agent that needs attention. */
internal fun aggregateSessionStatus(sessions: List<QuestionSessionUiState>): AggregateSessionStatus {
    val onlineSessions = sessions.filter { it.presence != "offline" }
    return when {
        onlineSessions.any { it.semanticState == "blocked" || it.semanticState == "waiting_for_postbox" } -> AggregateSessionStatus.BLOCKED
        onlineSessions.any { it.semanticState == "working" } -> AggregateSessionStatus.WORKING
        onlineSessions.any { it.semanticState == "idle" } -> AggregateSessionStatus.IDLE
        else -> AggregateSessionStatus.OFFLINE
    }
}

@Composable
private fun AggregateSessionIndicator(
    group: SidebarProjectGroup,
    selected: Boolean,
    onClick: () -> Unit
) {
    val status = aggregateSessionStatus(group.sessions)
    val statusLabel = when (status) {
        AggregateSessionStatus.BLOCKED -> "At least one agent needs you"
        AggregateSessionStatus.WORKING -> "At least one agent is working"
        AggregateSessionStatus.IDLE -> "Agents are idle"
        AggregateSessionStatus.OFFLINE -> "Agents are offline"
    }
    val dotColor = when (status) {
        AggregateSessionStatus.BLOCKED -> PostalColors.attention
        AggregateSessionStatus.WORKING -> PostalColors.success
        AggregateSessionStatus.IDLE -> PostalColors.history
        AggregateSessionStatus.OFFLINE -> PostalColors.borderStrong
    }

    Row(
        modifier = Modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(if (selected) PostalColors.attention.copy(alpha = 0.1f) else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (selected) PostalColors.attentionBorder else Color.Transparent,
                shape = CircleShape
            )
            .clickable(
                onClickLabel = "Show sessions for ${group.projectName}",
                onClick = onClick
            )
            .semantics {
                contentDescription = "${group.sessions.size} sessions — $statusLabel"
                this.selected = selected
            }
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = group.sessions.size.toString(),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = PostalColors.subtle
        )
        Box(
            modifier = Modifier
                .size(12.dp)
                .background(dotColor, CircleShape)
        )
    }
}

internal data class SidebarProjectGroup(
    val projectId: String,
    val projectName: String,
    val sessions: List<QuestionSessionUiState>,
    val questions: List<QuestionListItemUiState>
)

internal const val SIDEBAR_RECENT_OFFLINE_WINDOW_MS = 5L * 60L * 1000L

/**
 * Mirrors the web sidebar: offline sessions stay listed only for a short
 * window after disconnecting, then disappear from the drawer.
 */
internal fun isSidebarSessionVisible(
    session: QuestionSessionUiState,
    snapshotTimestamp: String?
): Boolean {
    if (session.presence != "offline") return true
    val snapshotTime = snapshotTimestamp?.let(::parseQuestionInstant) ?: return false
    val disconnectedTime = session.disconnectedAt?.let(::parseQuestionInstant) ?: return false
    return Duration.between(disconnectedTime, snapshotTime).toMillis() < SIDEBAR_RECENT_OFFLINE_WINDOW_MS
}

/** Groups visible sessions by project and attaches each project's open questions. */
internal fun visibleSidebarSessions(
    sessions: List<QuestionSessionUiState>,
    snapshotTimestamp: String?
): List<QuestionSessionUiState> = sessions.filter { isSidebarSessionVisible(it, snapshotTimestamp) }

internal fun buildSidebarGroups(
    sessions: List<QuestionSessionUiState>,
    questions: List<QuestionListItemUiState>,
    snapshotTimestamp: String?
): List<SidebarProjectGroup> {
    val groups = visibleSidebarSessions(sessions, snapshotTimestamp)
        .groupBy { it.projectId }
        .map { (projectId, projectSessions) ->
            val sessionIds = projectSessions.map { it.sessionId }.toSet()
            SidebarProjectGroup(
                projectId = projectId,
                projectName = projectSessions.first().projectName,
                sessions = projectSessions.sortedBy { it.branch ?: it.title ?: it.sessionId },
                questions = questions
                    .filter { it.sessionId in sessionIds }
                    .sortedWith(questionListPriorityComparator)
            )
        }
        .sortedBy { it.projectName }
    val claimed = groups.flatMapTo(mutableSetOf()) { group -> group.questions.map { it.requestId } }
    val orphans = questions.filter { it.requestId !in claimed }
    return if (orphans.isEmpty()) {
        groups
    } else {
        groups + SidebarProjectGroup(
            projectId = "__other_questions__",
            projectName = "Other questions",
            sessions = emptyList(),
            questions = orphans.sortedWith(questionListPriorityComparator)
        )
    }
}

@Composable
private fun QuestionListItem(
    question: QuestionListItemUiState,
    selected: Boolean,
    dismissEnabled: Boolean,
    onClick: () -> Unit,
    onDismiss: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(shape)
                .background(
                    if (selected) {
                        PostalColors.attention.copy(alpha = 0.05f).compositeOver(PostalColors.elevated)
                    } else {
                        PostalColors.elevated
                    }
                )
                .border(1.dp, if (selected) PostalColors.attentionBorder else PostalColors.elevated, shape)
                .clickable(onClickLabel = "Open question", onClick = onClick)
                .semantics {
                    this.selected = selected
                    contentDescription = listOf(
                        question.prompt,
                        if (question.mode == QuestionMode.SINGLE) "Single choice" else "Multiple choice",
                        "Asked ${formatTimeAgo(question.createdAt)}"
                    ).joinToString(". ")
                }
                .heightIn(min = 56.dp)
                .padding(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 5.dp)
                    .size(8.dp)
                    .background(PostalColors.attention, CircleShape)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = question.serverLabel?.let { "$it · ${question.prompt}" } ?: question.prompt,
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = PostalColors.text,
                    lineHeight = 19.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = listOf(
                        if (question.mode == QuestionMode.SINGLE) "Single choice" else "Multiple choice",
                        "asked ${formatTimeAgo(question.createdAt)}"
                    ).joinToString(" · "),
                    fontSize = 12.sp,
                    color = PostalColors.muted
                )
            }
        }
        // Manual escape hatch for stuck questions: cancels without answering.
        Box(
            modifier = Modifier
                .padding(start = 2.dp)
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .alpha(if (dismissEnabled && question.decisionAvailable) 1f else 0.5f)
                .clip(CircleShape)
                .clickable(
                    enabled = dismissEnabled && question.decisionAvailable,
                    onClickLabel = "Dismiss question",
                    onClick = onDismiss
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = CrossIcon,
                contentDescription = "Dismiss question: ${question.prompt}",
                tint = PostalColors.muted,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

internal const val QUESTION_PULL_REFRESH_TEST_TAG = "question-pull-refresh"
internal const val QUESTION_QUEUE_TEST_TAG = "question-queue"
internal const val QUESTION_DETAIL_SUBMIT_ACTION_TEST_TAG = "question-detail-submit-action"
internal const val QUESTION_DETAIL_NOTE_ACTION_TEST_TAG = "question-detail-note-action"
internal const val QUESTION_DETAIL_CHAT_ACTION_TEST_TAG = "question-detail-chat-action"

@Composable
private fun QuestionQueueView(
    title: String,
    subtitle: String,
    questions: List<QuestionListItemUiState>,
    dismissEnabled: Boolean,
    onSelectQuestion: (String) -> Unit,
    onDismissQuestion: (String) -> Unit,
    modifier: Modifier = Modifier,
    isSyncing: Boolean = false
) {
    Column(
        modifier = modifier
            .testTag(QUESTION_QUEUE_TEST_TAG)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontFamily = PostalDisplayFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 24.sp,
                    color = PostalColors.text
                )
                Text(
                    text = subtitle,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = PostalColors.subtle,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            OpenCountPill(count = questions.size)
        }

        if (questions.isEmpty()) {
            EmptyQuestionsCard(isSyncing = isSyncing)
        } else {
            questions.forEach { question ->
                QuestionListItem(
                    question = question,
                    selected = false,
                    dismissEnabled = dismissEnabled,
                    onClick = { onSelectQuestion(question.requestId) },
                    onDismiss = { onDismissQuestion(question.requestId) }
                )
            }
        }
    }
}

@Composable
private fun SessionDetailView(
    session: QuestionSessionUiState,
    questions: List<QuestionListItemUiState>,
    dismissEnabled: Boolean,
    onSelectQuestion: (String) -> Unit,
    onDismissQuestion: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val hasOpenQuestion = questions.isNotEmpty()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .background(sessionDotColor(session, hasOpenQuestion), CircleShape)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = sidebarSessionLabel(session),
                    fontFamily = PostalDisplayFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 24.sp,
                    color = PostalColors.text
                )
                Text(
                    text = "${session.projectName} · ${sessionStatusLabel(session, hasOpenQuestion)}",
                    fontSize = 14.sp,
                    color = PostalColors.subtle
                )
            }
        }

        PostalPanel {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LabeledBlock("Machine", session.machineName)
                LabeledBlock("Project", session.projectName)
                LabeledBlock("Branch", session.branch ?: "unknown")
                LabeledBlock(
                    "State",
                    if (session.semanticState == "blocked") "blocked / waiting" else session.semanticState
                )
                LabeledBlock("Presence", session.presence)
            }
        }

        Text(
            text = "Open questions".uppercase(),
            style = PostalCaptionStyle.copy(color = PostalColors.attentionForeground)
        )
        if (questions.isEmpty()) {
            Text(
                text = "This session has no open questions.",
                fontSize = 14.sp,
                color = PostalColors.muted
            )
        } else {
            questions.forEach { question ->
                QuestionListItem(
                    question = question,
                    selected = false,
                    dismissEnabled = dismissEnabled,
                    onClick = { onSelectQuestion(question.requestId) },
                    onDismiss = { onDismissQuestion(question.requestId) }
                )
            }
        }
    }
}

@Composable
private fun QuestionDetailCard(
    baseUrl: String,
    question: QuestionDetailUiState,
    askedAgo: String?,
    questionChat: QuestionChatWorkflowUiState?,
    onConsumeSuggestionReview: (QuestionChatSuggestedOptionReview) -> Boolean,
    onRetrySuggestionReview: (QuestionChatSuggestedOptionReview) -> Unit,
    onToggleOption: (String) -> Unit,
    onNoteChanged: (String) -> Unit,
    onRetryDraftSave: () -> Unit,
    onSubmitAnswer: (note: String?) -> Unit,
    onCancelQuestion: (note: String?) -> Unit,
    modifier: Modifier = Modifier
) {
    var showNote by remember(baseUrl, question.requestId) { mutableStateOf(question.note.isNotBlank()) }
    val actionsEnabled = question.terminalState == null && !question.isSubmitting
    val noteIntoView = remember { BringIntoViewRequester() }
    var noteFocused by remember { mutableStateOf(false) }
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(noteFocused, imeBottom, question.note) {
        if (noteFocused) noteIntoView.bringIntoView()
    }

    LaunchedEffect(question.requestId, question.note) {
        if (question.note.isNotBlank()) showNote = true
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Letter strip: the question arrives on a piece of ruled writing paper.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(2.dp, RoundedCornerShape(6.dp), ambientColor = PostalColors.shadow, spotColor = PostalColors.shadow)
                .clip(RoundedCornerShape(6.dp))
                .letterPaper()
        ) {
            Text(
                text = question.serverLabel?.let { "$it · ${question.prompt}" } ?: question.prompt,
                fontFamily = PostalDisplayFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                lineHeight = 24.sp,
                color = PostalColors.text,
                modifier = Modifier.padding(start = 48.dp, top = 24.dp, end = 20.dp, bottom = 24.dp)
            )
        }

        question.terminalState?.let { terminalState ->
            PostalMessageCard(
                title = "Question resolved",
                body = terminalState.name.lowercase().replace('_', ' ')
            )
        }

        question.ambiguity?.let { ambiguity ->
            DecisionContextBox(ambiguity = ambiguity)
        }

        Text(
            text = listOfNotNull(
                if (question.mode == QuestionMode.SINGLE) "Choose one" else "Choose one or more",
                askedAgo?.let { "asked $it" }
            ).joinToString(" · "),
            style = PostalCaptionStyle
        )

        QuestionGallery(baseUrl, question.images)

        val review = questionChat?.suggestedOptionReview
        if (review != null && review.phase != SuggestedOptionReviewPhase.READY) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (review.phase == SuggestedOptionReviewPhase.WAITING)
                        "Syncing suggested option with Question… Your answer draft is unchanged."
                    else if (question.options.any { it.value == review.optionValue })
                        "The suggested option is now available. Refresh and retry to review it. Your answer draft is unchanged."
                    else "The suggested option has not appeared in Question. Refresh and retry to check again. Your answer draft is unchanged.",
                    color = PostalColors.muted,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                if (review.phase == SuggestedOptionReviewPhase.TIMED_OUT) {
                    OutlinedButton(
                        onClick = { onRetrySuggestionReview(review) },
                        modifier = Modifier.heightIn(min = 48.dp).semantics {
                            contentDescription = "Refresh and retry suggested option review in Question"
                        }
                    ) { Text("Refresh and retry") }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            question.options.forEach { option ->
                key(baseUrl, question.requestId, option.value) {
                    BallotOptionRow(
                        option = option,
                        mode = question.mode,
                        selected = question.selectedValues.contains(option.value),
                        enabled = actionsEnabled,
                        review = review?.takeIf {
                            it.phase == SuggestedOptionReviewPhase.READY && it.optionValue == option.value
                        },
                        onConsumeReview = onConsumeSuggestionReview,
                        onToggle = {
                            onToggleOption(option.value)
                            if (option.value == OTHER_OPTION_VALUE) showNote = true
                        }
                    )
                }
            }

            if (question.options.none { it.value == OTHER_OPTION_VALUE }) {
                BallotOptionRow(
                    option = QuestionOptionUiState(
                        value = OTHER_OPTION_VALUE,
                        label = "Other",
                        description = "Choose this when none of the listed answers fit. A note box will open below."
                    ),
                    mode = question.mode,
                    selected = question.selectedValues.contains(OTHER_OPTION_VALUE),
                    enabled = actionsEnabled,
                    dashed = true,
                    onToggle = {
                        onToggleOption(OTHER_OPTION_VALUE)
                        showNote = true
                    }
                )
            }
        }

        if (showNote) {
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth().bringIntoViewRequester(noteIntoView)
                    .onFocusChanged { noteFocused = it.isFocused }
                    .testTag("question-note-field"),
                value = question.note,
                onValueChange = onNoteChanged,
                label = { Text("Add nuance for the coding agent…") },
                enabled = actionsEnabled,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = PostalColors.attentionBorder,
                    unfocusedBorderColor = PostalColors.border,
                    focusedContainerColor = PostalColors.elevated,
                    unfocusedContainerColor = PostalColors.elevated,
                    disabledContainerColor = PostalColors.surface,
                    cursorColor = PostalColors.attention,
                    focusedLabelColor = PostalColors.subtle,
                    unfocusedLabelColor = PostalColors.muted,
                    focusedTextColor = PostalColors.text,
                    unfocusedTextColor = PostalColors.text
                ),
                minLines = 2,
                maxLines = 5
            )
        }

        question.draftPersistenceError?.let { error ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(PostalColors.danger.copy(alpha = 0.1f))
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = error,
                    fontSize = 14.sp,
                    color = PostalColors.dangerForeground,
                    textAlign = TextAlign.Center
                )
                SubtleTextButton(
                    text = "Retry",
                    enabled = true,
                    onClick = onRetryDraftSave
                )
            }
        }

        question.submissionError?.let { error ->
            Text(
                text = error,
                fontSize = 14.sp,
                color = PostalColors.dangerForeground,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(PostalColors.danger.copy(alpha = 0.1f))
                    .padding(12.dp)
            )
        }

        question.decisionUnavailableMessage?.let { message ->
            Text(message,
                style = MaterialTheme.typography.bodySmall, color = PostalColors.warningForeground)
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PostalSubmitButton(
                    enabled = actionsEnabled && question.connectionAvailable && question.canSubmit,
                    onClick = { onSubmitAnswer(question.note.nullIfBlank()) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag(QUESTION_DETAIL_SUBMIT_ACTION_TEST_TAG)
                )
                PostalAddNoteButton(
                    showNote = showNote,
                    enabled = true,
                    onClick = { showNote = !showNote },
                    modifier = Modifier
                        .weight(1f)
                        .testTag(QUESTION_DETAIL_NOTE_ACTION_TEST_TAG)
                )
            }
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                SubtleTextButton(
                    text = "Cancel",
                    enabled = actionsEnabled && question.connectionAvailable && question.availableActions.contains(QuestionAction.CANCEL),
                    onClick = { onCancelQuestion(question.note.nullIfBlank()) }
                )
            }
        }
    }
}

/** Postal double frame with a navy envelope stamp for the Question ambiguity. */
@Composable
private fun DecisionContextBox(ambiguity: String) {
    val outerShape = RoundedCornerShape(10.dp)
    val innerShape = RoundedCornerShape(7.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(PostalColors.history.copy(alpha = 0.05f))
            .border(2.dp, PostalColors.history.copy(alpha = 0.5f), outerShape)
            .padding(3.dp)
            .border(1.dp, PostalColors.history.copy(alpha = 0.4f), innerShape)
            .padding(14.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .stampEdge()
                .clip(RoundedCornerShape(2.dp))
                .background(PostalColors.history)
                .size(36.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = EnvelopeIcon,
                contentDescription = null,
                tint = PostalColors.elevated,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Ambiguity".uppercase(),
                style = PostalCaptionStyle.copy(color = PostalColors.historyForeground)
            )
            Text(
                text = ambiguity,
                fontSize = 14.sp,
                lineHeight = 21.sp,
                color = PostalColors.subtle,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

/** Ballot-style option row with native radio/checkbox selection semantics. */
@Composable
private fun BallotOptionRow(
    option: QuestionOptionUiState,
    mode: QuestionMode,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    dashed: Boolean = false,
    review: QuestionChatSuggestedOptionReview? = null,
    onConsumeReview: (QuestionChatSuggestedOptionReview) -> Boolean = { false }
) {
    val shape = RoundedCornerShape(8.dp)
    val focusRequester = remember { FocusRequester() }
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    var highlightToken by remember { mutableStateOf<Long?>(null) }
    val highlighted = enabled && highlightToken != null
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(review, enabled, windowFocused) {
        if (review != null && enabled && windowFocused) {
            handleSuggestedOptionReview(
                scrollIntoView = { bringIntoViewRequester.bringIntoView() },
                consume = { onConsumeReview(review) },
                focus = {
                    focusRequester.requestFocus()
                    highlightToken = review.token
                }
            )
        }
    }
    LaunchedEffect(highlightToken) {
        if (highlightToken != null) {
            delay(2_000L)
            highlightToken = null
        }
    }
    val selectionModifier = when (mode) {
        QuestionMode.SINGLE -> Modifier.selectable(
            selected = selected,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = onToggle
        )
        QuestionMode.MULTI -> Modifier.toggleable(
            value = selected,
            enabled = enabled,
            role = Role.Checkbox,
            onValueChange = { onToggle() }
        )
    }
    val markShape = if (mode == QuestionMode.SINGLE) CircleShape else RoundedCornerShape(4.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                when {
                    highlighted -> PostalColors.history.copy(alpha = 0.08f).compositeOver(PostalColors.elevated)
                    selected -> PostalColors.attention.copy(alpha = 0.05f).compositeOver(PostalColors.elevated)
                    dashed -> PostalColors.elevated.copy(alpha = 0.6f).compositeOver(PostalColors.canvas)
                    else -> PostalColors.elevated
                }
            )
            .then(
                if (dashed && !selected && !highlighted) {
                    Modifier.dashedBorder(PostalColors.borderStrong, cornerRadius = 8.dp)
                } else {
                    Modifier.border(
                        width = if (selected || highlighted) 1.5.dp else 1.dp,
                        color = when {
                            highlighted -> PostalColors.historyForeground
                            selected -> PostalColors.attention
                            else -> PostalColors.border
                        },
                        shape = shape
                    )
                }
            )
            .bringIntoViewRequester(bringIntoViewRequester)
            .focusRequester(focusRequester)
            .focusable(enabled)
            .then(selectionModifier)
            .semantics {
                if (highlighted) {
                    val selectionState = when (mode) {
                        QuestionMode.SINGLE -> if (selected) "Selected" else "Not selected"
                        QuestionMode.MULTI -> if (selected) "Checked" else "Not checked"
                    }
                    stateDescription = "$selectionState. Ready to review. No answer submitted."
                    liveRegion = LiveRegionMode.Polite
                }
            }
            .padding(16.dp)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp)
                .border(
                    2.dp,
                    if (selected) PostalColors.attention else PostalColors.borderStrong,
                    markShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                if (mode == QuestionMode.SINGLE) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(PostalColors.attention, CircleShape)
                    )
                } else {
                    Text(
                        text = "✓",
                        color = PostalColors.attention,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 14.sp
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(PostalColors.border)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = option.label,
                fontFamily = PostalDisplayFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                color = PostalColors.text
            )
            if (option.provenance == QuestionOptionProvenance.CHAT) {
                Text(
                    text = "Suggested in Chat",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = PostalColors.historyForeground,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(CircleShape)
                        .background(PostalColors.history.copy(alpha = 0.1f))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
            if (highlighted) {
                Text(
                    text = "Ready to review",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = PostalColors.attentionForeground,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(CircleShape)
                        .background(PostalColors.attention.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
            option.description?.let { description ->
                Text(
                    text = description,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = PostalColors.muted,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            option.impact?.let { impact ->
                Text(
                    text = "Impact: $impact",
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = PostalColors.attentionForeground.copy(alpha = 0.8f),
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

/** Embossed postal red submit button with a paper-plane wax seal feel. */
@Composable
private fun PostalSubmitButton(
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val outerShape = RoundedCornerShape(6.dp)
    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.5f)
            .shadow(if (enabled) 3.dp else 0.dp, outerShape, ambientColor = PostalColors.shadow, spotColor = PostalColors.shadow)
            .clip(outerShape)
            .background(PostalColors.attention)
            .border(1.dp, PostalColors.attentionForeground, outerShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(2.dp)
            .border(2.dp, PostalColors.attentionContrast.copy(alpha = 0.25f), RoundedCornerShape(4.dp))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 30.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = PaperPlaneIcon,
                contentDescription = null,
                tint = PostalColors.attentionContrast,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = "Submit",
                fontFamily = PostalDisplayFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                letterSpacing = 0.12.em,
                color = PostalColors.attentionContrast
            )
        }
    }
}

@Composable
private fun PostalAddNoteButton(
    showNote: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val outerShape = RoundedCornerShape(6.dp)
    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.5f)
            .shadow(if (enabled) 2.dp else 0.dp, outerShape, ambientColor = PostalColors.shadow, spotColor = PostalColors.shadow)
            .clip(outerShape)
            .background(PostalColors.elevated)
            .border(1.dp, PostalColors.borderStrong, outerShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = NoteIcon,
                contentDescription = null,
                tint = PostalColors.text,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = "Add note",
                fontFamily = PostalDisplayFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = PostalColors.text
            )
        }
    }
}

@Composable
private fun SubtleTextButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Text(
        text = text,
        fontSize = 14.sp,
        color = PostalColors.muted,
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.5f)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    )
}

@Composable
private fun LabeledBlock(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = PostalColors.text
        )
        Text(
            text = body,
            fontSize = 14.sp,
            lineHeight = 21.sp,
            color = PostalColors.subtle
        )
    }
}

@Composable
private fun EmptyQuestionsCard(isSyncing: Boolean = false) {
    PostalPanel {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = if (isSyncing) "Checking for questions…" else "All caught up",
                style = MaterialTheme.typography.titleMedium,
                color = PostalColors.text
            )
            Text(
                text = if (isSyncing) {
                    "Syncing with your Postbox server."
                } else {
                    "When an agent needs a decision, it will appear here."
                },
                fontSize = 14.sp,
                color = PostalColors.subtle
            )
        }
    }
}

private enum class PostalMessageTone { NEUTRAL, DANGER }

@Composable
private fun PostalMessageCard(
    title: String,
    body: String,
    tone: PostalMessageTone = PostalMessageTone.NEUTRAL
) {
    PostalPanel(
        borderColor = if (tone == PostalMessageTone.DANGER) PostalColors.attentionBorder else PostalColors.border,
        backgroundColor = if (tone == PostalMessageTone.DANGER) {
            PostalColors.danger.copy(alpha = 0.08f).compositeOver(PostalColors.elevated)
        } else {
            PostalColors.elevated
        }
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (tone == PostalMessageTone.DANGER) PostalColors.dangerForeground else PostalColors.text
            )
            Text(
                text = body,
                fontSize = 14.sp,
                color = PostalColors.subtle
            )
        }
    }
}

/** Elevated paper panel: the shared postal card chrome. */
@Composable
private fun PostalPanel(
    modifier: Modifier = Modifier,
    borderColor: Color = PostalColors.border,
    backgroundColor: Color = PostalColors.elevated,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(2.dp, shape, ambientColor = PostalColors.shadow, spotColor = PostalColors.shadow)
            .clip(shape)
            .background(backgroundColor)
            .border(1.dp, borderColor, shape),
        content = content
    )
}

/** Delivered: the rubber stamp slams onto the page, settles with a slight rotation. */
@Composable
private fun DeliveredStampOverlay(
    delivering: Boolean,
    onDismiss: () -> Unit
) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 650, easing = CubicBezierEasing(0.3f, 0.8f, 0.4f, 1f))
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PostalColors.canvas.copy(alpha = 0.85f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            val p = progress.value
            Image(
                painter = painterResource(R.drawable.stamp_delivered),
                contentDescription = "Answer delivered",
                modifier = Modifier
                    .fillMaxWidth(0.65f)
                    .widthIn(max = 260.dp)
                    .graphicsLayer {
                        val scale = stampScale(p)
                        scaleX = scale
                        scaleY = scale
                        rotationZ = stampRotation(p)
                        alpha = stampAlpha(p)
                    }
            )
            Text(
                text = if (delivering) "Delivering your answer…" else "Answer delivered",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = PostalColors.subtle
            )
        }
    }
}

// Piecewise keyframes matching the web stamp-down CSS animation.
private fun stampScale(p: Float): Float = when {
    p < 0.6f -> lerp(1.9f, 0.94f, p / 0.6f)
    p < 0.78f -> lerp(0.94f, 1.04f, (p - 0.6f) / 0.18f)
    else -> lerp(1.04f, 1f, (p - 0.78f) / 0.22f)
}

private fun stampRotation(p: Float): Float = if (p < 0.6f) lerp(5f, -12f, p / 0.6f) else -12f

private fun stampAlpha(p: Float): Float = (p / 0.45f).coerceAtMost(1f)

private fun lerp(from: Float, to: Float, fraction: Float): Float = from + (to - from) * fraction

/** "just now", "5 min ago", "3 h ago", "2 days ago" — question age at a glance. */
internal fun formatTimeAgo(timestamp: String, now: Instant = Instant.now()): String {
    val then = parseQuestionInstant(timestamp) ?: return "unknown"
    val seconds = Duration.between(then, now).seconds.coerceAtLeast(0)
    if (seconds < 60) return "just now"
    val minutes = seconds / 60
    if (minutes < 60) return "$minutes min ago"
    val hours = minutes / 60
    if (hours < 24) return "$hours h ago"
    val days = hours / 24
    return if (days == 1L) "1 day ago" else "$days days ago"
}

private fun String.nullIfBlank(): String? = trim().ifBlank { null }

@Preview(showBackground = true)
@Composable
private fun QuestionWorkflowScreenPreview() {
    PostboxTheme {
        QuestionWorkflowScreen(
            state = QuestionWorkflowState(
                baseUrl = "https://postbox.tailnet.example:32187/",
                isLoading = false,
                connectionState = QuestionConnectionState.CONNECTED,
                sessions = listOf(
                    QuestionSessionUiState(
                        sessionId = "session-live",
                        title = "Native Android UI",
                        projectId = "postbox-project",
                        projectName = "Postbox",
                        machineName = "Pixel",
                        semanticState = "blocked",
                        presence = "live",
                        branch = "feature/native-question-ui"
                    )
                ),
                pendingQuestions = listOf(
                    QuestionListItemUiState(
                        requestId = "ask-single",
                        sessionId = "session-live",
                        prompt = "Choose one deployment target",
                        mode = QuestionMode.SINGLE,
                        createdAt = "now",
                        expiresAt = null
                    )
                ),
                visibleQuestion = QuestionDetailUiState(
                    requestId = "ask-single",
                    sessionId = "session-live",
                    mode = QuestionMode.SINGLE,
                    prompt = "Choose one deployment target",
                    ambiguity = "Which reachable endpoint should receive the answer?",
                    options = listOf(
                        QuestionOptionUiState("tailnet", "Use Tailnet HTTPS", "Connect to the verified HTTPS URL."),
                        QuestionOptionUiState("loopback", "Use emulator loopback", "Connect to 10.0.2.2.")
                    ),
                    forkReference = null,
                    availableActions = listOf(QuestionAction.SUBMIT, QuestionAction.CANCEL)
                )
            ),
            onShowQueue = {},
            onSelectProject = {},
            onSelectSession = {},
            onSelectQuestion = {},
            onToggleOption = {},
            onNoteChanged = {},
            onRetryDraftSave = {},
            onSubmitAnswer = {},
            onCancelQuestion = {},
            onDismissQuestion = {},
            onEditServerUrl = {},
            onRefresh = {},
            onStartQuestionChat = {},
            onRetryQuestionChat = {},
            onSelectQuestionChatTab = {},
            onQuestionChatDraftChanged = {},
            onSendQuestionChatDraft = {},
            onSendQuestionChatStarter = {},
            onStopQuestionChat = {},
            onReviewQuestionChatSuggestion = {},
            onHandleBack = { false }
        )
    }
}
