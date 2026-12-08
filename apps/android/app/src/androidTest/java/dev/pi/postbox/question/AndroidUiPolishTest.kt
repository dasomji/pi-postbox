package dev.pi.postbox.question

import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.pi.postbox.notification.AndroidPendingQuestionNotifier
import dev.pi.postbox.notification.NotificationLaunchState
import dev.pi.postbox.notification.NotificationTapTarget
import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.server.ServerSettingsScreen
import dev.pi.postbox.ui.theme.PostboxTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AndroidUiPolishTest {
    @get:Rule val compose = createAndroidComposeRule<QuestionTestHostActivity>()

    @Test fun drawerBackClosesDrawerAndCompactHeightCanReachBothServersAndFooter() {
        val questions = listOf("Mac", "Host").mapIndexed { i, label ->
            QuestionListItemUiState("q$i", "s$i", "$label question", QuestionMode.SINGLE, "2026-01-01T00:00:00Z", null)
        }
        val state = QuestionWorkflowState("https://mac.example/", isLoading = false, pendingQuestions = questions,
            sessions = listOf("Mac", "Host").mapIndexed { i, label ->
                QuestionSessionUiState("s$i", label, "p$i", "$label project", label, "idle", "online", null)
            }, notificationStatusMessage = "Notifications enabled", serverStatuses = listOf(
                dev.pi.postbox.server.ServerConnectionStatus("Mac", QuestionConnectionState.CONNECTED),
                dev.pi.postbox.server.ServerConnectionStatus("Host", QuestionConnectionState.CONNECTED)))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                PostboxTheme {
                    // Keep the oversized host aligned at the left edge so navigation
                    // stays tappable even when this test runs on a portrait phone.
                    Box(Modifier.wrapContentWidth(Alignment.Start, unbounded = true)
                        .requiredWidth(700.dp).height(300.dp).testTag("wide-drawer-host")) { screen(state) }
                }
            }
        }
        val hostBounds = compose.onNodeWithTag("wide-drawer-host").getUnclippedBoundsInRoot()
        assertEquals(700f, (hostBounds.right - hostBounds.left).value, 1f)
        compose.onNodeWithContentDescription("Open navigation").performClick()
        assertTrue(compose.onNodeWithTag("navigation-drawer").fetchSemanticsNode().boundsInRoot.width <= with(compose.density) { 360.dp.toPx() } + 1f)
        compose.onNode(hasText("Mac question") and hasAnyAncestor(hasTestTag("navigation-scroll"))).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Host question") and hasAnyAncestor(hasTestTag("navigation-scroll"))).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Settings").performScrollTo().assertIsDisplayed()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Settings").assertIsNotDisplayed()
        compose.onNodeWithContentDescription("Open navigation").assertIsDisplayed()
        assertFalse(compose.activity.isFinishing)
    }

    @Test fun narrowDrawerLeavesAnAccessibleScrim() {
        compose.setContent {
            PostboxTheme {
                Box(Modifier.requiredWidth(360.dp).height(600.dp)) {
                    screen(QuestionWorkflowState("https://mac.example/", isLoading = false))
                }
            }
        }
        compose.onNodeWithContentDescription("Open navigation").performClick()
        val bounds = compose.onNodeWithTag("navigation-drawer").getUnclippedBoundsInRoot()
        val width = bounds.right - bounds.left
        assertTrue("A 360dp host must leave at least 54dp of scrim", width <= 306.dp)
    }

    @Test fun cancelledQuestionRendersOneTerminalCardAndQueueRetainsResolutionNotice() {
        val question = QuestionDetailUiState("q", "s", mode = QuestionMode.SINGLE, prompt = "Cancelled question",
            ambiguity = null, options = emptyList(), forkReference = null, terminalState = QuestionTerminalState.CANCELLED)
        val state = androidx.compose.runtime.mutableStateOf(QuestionWorkflowState("https://mac.example/", isLoading = false,
            visibleQuestion = question, navigationSelection = QuestionNavigationSelection.Question("q"),
            terminalMessage = QuestionTerminalMessage("q", "Question cancelled.")))
        compose.setContent { PostboxTheme { screen(state.value) } }
        compose.onAllNodesWithText("Question resolved").assertCountEquals(1)
        compose.runOnIdle { state.value = state.value.copy(navigationSelection = QuestionNavigationSelection.Queue) }
        compose.onAllNodesWithText("Question resolved").assertCountEquals(1)
        compose.onNodeWithText("Question cancelled.").assertIsDisplayed()
    }

    @Test fun unsavedServerLabelAndAddFormSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            PostboxTheme { ServerSettingsScreen(listOf(ConfiguredServer("https://mac.example/", "Mac")), {}, {}, {}, {}) }
        }
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("Unsaved name")
        compose.onNode(hasSetTextAction() and hasText("Server URL")).performScrollTo().performTextInput("https://new.example/")
        compose.onAllNodes(hasSetTextAction())[2].performScrollTo().performTextInput("New label")
        restoration.emulateSavedInstanceStateRestore()
        compose.onAllNodes(hasSetTextAction())[0].assertTextContains("Unsaved name")
        compose.onAllNodes(hasSetTextAction())[1].assertTextContains("https://new.example/")
        compose.onAllNodes(hasSetTextAction())[2].assertTextContains("New label")
    }

    @Test fun consumedNotificationDoesNotReplayOnRecreationButNewIntentsAreHandled() {
        val intent = Intent(NotificationTapTarget.ACTION_OPEN_QUESTION)
            .putExtra(AndroidPendingQuestionNotifier.EXTRA_REQUEST_ID, "first")
        val launch = NotificationLaunchState(intent, null)
        assertEquals("first", launch.questionRequestId)
        val pending = Bundle().also(launch::save)
        assertEquals("first", NotificationLaunchState(intent, pending).questionRequestId)
        launch.consumeQuestion()
        val saved = Bundle().also(launch::save)
        val restored = NotificationLaunchState(intent, saved)
        assertNull(restored.questionRequestId)
        restored.onNewIntent(Intent(NotificationTapTarget.ACTION_OPEN_QUESTION)
            .setData(android.net.Uri.parse(NotificationTapTarget.OpenQuestion("second").toDeepLinkUri())))
        assertEquals("second", restored.questionRequestId)
        val historyIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            .putExtra(AndroidPendingQuestionNotifier.EXTRA_MISMATCH_KEY, "old-mismatch")
        val historyLaunch = NotificationLaunchState(historyIntent, null)
        assertNull(historyLaunch.questionRequestId)
        assertNull(historyLaunch.mismatchKey)
        restored.onNewIntent(historyIntent)
        assertEquals("second", restored.questionRequestId)
        restored.consumeQuestion()
        restored.onNewIntent(historyIntent)
        assertNull(restored.questionRequestId)
        assertNull(NotificationLaunchState(intent, Bundle().also(restored::save)).questionRequestId)
    }

    @androidx.compose.runtime.Composable
    private fun screen(state: QuestionWorkflowState) {
        QuestionWorkflowScreen(state = state, onShowQueue = {}, onSelectProject = {}, onSelectSession = {},
            onSelectQuestion = {}, onToggleOption = {}, onNoteChanged = {}, onRetryDraftSave = {},
            onSubmitAnswer = {}, onCancelQuestion = {}, onDismissQuestion = {}, onEditServerUrl = {}, onRefresh = {},
            onStartQuestionChat = {}, onRetryQuestionChat = {}, onSelectQuestionChatTab = {},
            onQuestionChatDraftChanged = {}, onSendQuestionChatDraft = {}, onSendQuestionChatStarter = {},
            onStopQuestionChat = {}, onReviewQuestionChatSuggestion = {}, onHandleBack = { false })
    }
}
