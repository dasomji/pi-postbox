package dev.pi.postbox.questionchat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestionChatWorkspaceShellTest {
    @Test
    fun bindShowsTabsBeforeActivationAndDefaultsToQuestion() {
        val shell = QuestionChatWorkspaceShell()

        shell.bind(QuestionChatBindingKey("https://postbox.example/", "ask-1"))

        assertTrue(shell.state.tabsVisible)
        assertEquals(QuestionChatWorkspaceTab.QUESTION, shell.state.selectedTab)
        assertFalse(shell.state.runtimeReady)
    }

    @Test
    fun discoveryKeepsTabsVisibleAndQuestionSelected() {
        val shell = QuestionChatWorkspaceShell()

        shell.bind(QuestionChatBindingKey("https://postbox.example/", "ask-1"))
        shell.onRecoveredRuntimeDiscovered()

        assertTrue(shell.state.tabsVisible)
        assertEquals(QuestionChatWorkspaceTab.QUESTION, shell.state.selectedTab)
        assertTrue(shell.state.runtimeReady)
    }

    @Test
    fun activationSuccessKeepsTabsVisibleAndSelectsChat() {
        val shell = QuestionChatWorkspaceShell()

        shell.bind(QuestionChatBindingKey("https://postbox.example/", "ask-1"))
        shell.onActivatedRuntimeReady()

        assertTrue(shell.state.tabsVisible)
        assertEquals(QuestionChatWorkspaceTab.CHAT, shell.state.selectedTab)
        assertTrue(shell.state.runtimeReady)
    }

    @Test
    fun sameKeyPreservesSelectedTabButNewKeyResetsToVisibleQuestionTab() {
        val key = QuestionChatBindingKey("https://postbox.example/", "ask-1")
        val shell = QuestionChatWorkspaceShell()

        shell.bind(key)
        shell.onActivatedRuntimeReady()
        shell.selectTab(QuestionChatWorkspaceTab.QUESTION)
        shell.bind(key)

        assertTrue(shell.state.tabsVisible)
        assertEquals(QuestionChatWorkspaceTab.QUESTION, shell.state.selectedTab)
        assertTrue(shell.state.runtimeReady)

        shell.bind(QuestionChatBindingKey("https://postbox.example/", "ask-2"))

        assertTrue(shell.state.tabsVisible)
        assertEquals(QuestionChatWorkspaceTab.QUESTION, shell.state.selectedTab)
        assertFalse(shell.state.runtimeReady)
    }

    @Test
    fun backFromChatReturnsToQuestionAndRequestsStableFocus() {
        val shell = QuestionChatWorkspaceShell()

        shell.bind(QuestionChatBindingKey("https://postbox.example/", "ask-1"))
        shell.onActivatedRuntimeReady()

        assertTrue(shell.handleBack())
        assertEquals(QuestionChatWorkspaceTab.QUESTION, shell.state.selectedTab)
        assertTrue(shell.state.questionFocusToken > 0)
        assertFalse(shell.handleBack())
    }

    @Test
    fun reviewSuggestedOptionSelectsQuestionAndRecordsWaitingTarget() {
        val shell = QuestionChatWorkspaceShell()

        shell.bind(QuestionChatBindingKey("https://postbox.example/", "ask-1"))
        shell.onActivatedRuntimeReady()
        shell.reviewSuggestedOption("ship")

        assertEquals(QuestionChatWorkspaceTab.QUESTION, shell.state.selectedTab)
        assertEquals("ship", shell.state.suggestedOptionReview?.optionValue)
        assertTrue((shell.state.suggestedOptionReview?.token ?: 0L) > 0L)
        assertEquals(SuggestedOptionReviewPhase.WAITING, shell.state.suggestedOptionReview?.phase)
    }
    @Test
    fun reviewConvergesOnlyForExactValueAndDuplicateDoesNotExtendDeadline() {
        val shell = QuestionChatWorkspaceShell()
        shell.bind(QuestionChatBindingKey("https://a.example/", "same-id"))
        shell.reviewSuggestedOption("Ship", nowMillis = 100)
        val original = shell.state.suggestedOptionReview!!
        shell.reviewSuggestedOption("Ship", nowMillis = 9_000)
        assertEquals(original, shell.state.suggestedOptionReview)
        shell.reconcileSuggestedOption(listOf("ship", " Ship"), nowMillis = 9_999)
        assertEquals(SuggestedOptionReviewPhase.WAITING, shell.state.suggestedOptionReview?.phase)
        shell.reconcileSuggestedOption(listOf("Ship"), nowMillis = 10_099)
        val ready = shell.state.suggestedOptionReview!!
        assertEquals(SuggestedOptionReviewPhase.READY, ready.phase)
        shell.consumeSuggestedOption(original) // A stale WAITING callback cannot consume READY.
        assertEquals(ready, shell.state.suggestedOptionReview)
        shell.consumeSuggestedOption(ready)
        assertEquals(null, shell.state.suggestedOptionReview)
        shell.reconcileSuggestedOption(listOf("Ship"), nowMillis = 11_000)
        assertEquals(null, shell.state.suggestedOptionReview)
    }

    @Test
    fun expiryWinsAtDeadlineAndOnlyExplicitRetryCanConvergeAfterTimeout() {
        val shell = QuestionChatWorkspaceShell()
        shell.bind(QuestionChatBindingKey("https://a.example/", "q"))
        shell.reviewSuggestedOption("ship")
        shell.reconcileSuggestedOption(listOf("ship"), SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS)
        val expired = shell.state.suggestedOptionReview!!
        assertEquals(SuggestedOptionReviewPhase.TIMED_OUT, expired.phase)
        shell.reviewSuggestedOption("ship", nowMillis = 20_000)
        shell.reconcileSuggestedOption(listOf("ship"), nowMillis = 20_000)
        assertEquals(expired, shell.state.suggestedOptionReview)
        shell.reviewSuggestedOption("ship", nowMillis = 20_000, retry = true)
        shell.reconcileSuggestedOption(listOf("ship"), nowMillis = 20_000)
        assertEquals(SuggestedOptionReviewPhase.READY, shell.state.suggestedOptionReview?.phase)
        assertTrue(shell.state.suggestedOptionReview!!.token > expired.token)
    }

    @Test
    fun replacementAndTerminalRejectOldAcknowledgementEvenAfterRebindingSameKey() {
        val shell = QuestionChatWorkspaceShell()
        val a = QuestionChatBindingKey("https://a.example/", "same-id")
        val b = QuestionChatBindingKey("https://b.example/", "same-id")
        shell.bind(a)
        shell.reviewSuggestedOption("ship")
        shell.reconcileSuggestedOption(listOf("ship"), 0)
        val original = shell.state.suggestedOptionReview!!
        shell.bind(b)
        assertEquals(null, shell.state.suggestedOptionReview)
        shell.reviewSuggestedOption("ship")
        shell.reconcileSuggestedOption(listOf("ship"), 0)
        val replacement = shell.state.suggestedOptionReview
        shell.consumeSuggestedOption(original)
        assertEquals(replacement, shell.state.suggestedOptionReview)
        shell.bind(null)
        shell.reviewSuggestedOption("ship")
        assertEquals(null, shell.state.suggestedOptionReview)
        shell.bind(a)
        shell.reviewSuggestedOption("ship")
        shell.reconcileSuggestedOption(listOf("ship"), 0)
        shell.consumeSuggestedOption(original)
        assertTrue(shell.state.suggestedOptionReview!!.token > original.token)
    }

    @Test
    fun removingReadyValueCancelsTheTarget() {
        val shell = QuestionChatWorkspaceShell()
        shell.bind(QuestionChatBindingKey("https://a.example/", "q"))
        shell.reviewSuggestedOption("ship")
        shell.reconcileSuggestedOption(listOf("ship"), 0)
        shell.reconcileSuggestedOption(emptyList(), 1)
        assertEquals(null, shell.state.suggestedOptionReview)
    }

}
