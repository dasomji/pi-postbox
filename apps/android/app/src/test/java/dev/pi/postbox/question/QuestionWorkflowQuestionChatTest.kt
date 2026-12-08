package dev.pi.postbox.question

import dev.pi.postbox.questionchat.QuestionChatActivationResult
import dev.pi.postbox.questionchat.QuestionChatBindingKey
import dev.pi.postbox.questionchat.QuestionChatCommandResult
import dev.pi.postbox.questionchat.QuestionChatEventConnection
import dev.pi.postbox.questionchat.QuestionChatEventTransport
import dev.pi.postbox.questionchat.QuestionChatEventTransportFact
import dev.pi.postbox.questionchat.QuestionChatForkKind
import dev.pi.postbox.questionchat.QuestionChatHttpClient
import dev.pi.postbox.questionchat.QuestionChatIntent
import dev.pi.postbox.questionchat.QuestionChatModel
import dev.pi.postbox.questionchat.QuestionChatModelSource
import dev.pi.postbox.questionchat.QuestionChatOwner
import dev.pi.postbox.questionchat.QuestionChatProbeResult
import dev.pi.postbox.questionchat.QuestionChatSendMode
import dev.pi.postbox.questionchat.QuestionChatSendResponse
import dev.pi.postbox.questionchat.QuestionChatSnapshot
import dev.pi.postbox.questionchat.QuestionChatSnapshotResult
import dev.pi.postbox.questionchat.QuestionChatState
import dev.pi.postbox.questionchat.QuestionChatStopResponse
import dev.pi.postbox.questionchat.QuestionChatWorkspaceTab
import dev.pi.postbox.protocol.AskAnswerPayload
import dev.pi.postbox.protocol.AskCancelPayload
import dev.pi.postbox.protocol.HealthResponse
import dev.pi.postbox.protocol.PostboxStateStream
import dev.pi.postbox.protocol.PostboxStateStreamStatus
import dev.pi.postbox.protocol.StateSnapshot
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import dev.pi.postbox.questionchat.SuggestedOptionReviewPhase
import dev.pi.postbox.questionchat.SUGGESTED_OPTION_READY_TIMEOUT_MILLIS
import dev.pi.postbox.questionchat.SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS
import dev.pi.postbox.protocol.AskOption
import dev.pi.postbox.protocol.AskOptionProvenance
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuestionWorkflowQuestionChatTest {
    @Test
    fun discoveredRuntimeRevealsTabsButKeepsQuestionSelected() = runTest {
        val snapshot = readyChatSnapshot()
        val transport = FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }
        val owner = QuestionChatOwner(
            httpClient = FakeWorkflowQuestionChatHttpClient(
                probeResult = QuestionChatProbeResult.Ready(snapshot),
                snapshot = snapshot
            ),
            eventTransport = transport,
            scope = backgroundScope
        , monotonicMillis = { testScheduler.currentTime })
        val stateStream = FakeWorkflowStateStream()
        val viewModel = startedViewModel(
            client = RecordingWorkflowQuestionChatClient(questionWorkflowState()),
            stateStream = stateStream,
            questionChatOwner = owner
        )

        advanceUntilIdle()

        val chat = viewModel.state.questionChat ?: error("Expected question chat workspace")
        assertTrue(chat.tabsVisible)
        assertEquals(QuestionChatWorkspaceTab.QUESTION, chat.selectedTab)
    }

    @Test
    fun activatingQuestionChatShowsTabsImmediatelySelectsChatAndBackReturnsToQuestion() = runTest {
        val snapshot = readyChatSnapshot()
        val transport = FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }
        val owner = QuestionChatOwner(
            httpClient = FakeWorkflowQuestionChatHttpClient(
                probeResult = QuestionChatProbeResult.NotStarted,
                exactActivation = QuestionChatActivationResult.Ready(snapshot),
                snapshot = snapshot
            ),
            eventTransport = transport,
            scope = backgroundScope
        , monotonicMillis = { testScheduler.currentTime })
        val stateStream = FakeWorkflowStateStream()
        val viewModel = startedViewModel(
            client = RecordingWorkflowQuestionChatClient(questionWorkflowState()),
            stateStream = stateStream,
            questionChatOwner = owner
        )

        assertTrue(viewModel.state.questionChat?.tabsVisible == true)
        assertEquals(QuestionChatWorkspaceTab.QUESTION, viewModel.state.questionChat?.selectedTab)

        viewModel.startQuestionChat()

        assertEquals(QuestionChatWorkspaceTab.CHAT, viewModel.state.questionChat?.selectedTab)
        advanceUntilIdle()
        assertEquals(QuestionChatWorkspaceTab.CHAT, viewModel.state.questionChat?.selectedTab)
        assertTrue(viewModel.handleBack())
        assertEquals(QuestionChatWorkspaceTab.QUESTION, viewModel.state.questionChat?.selectedTab)
        assertFalse(viewModel.handleBack())
    }

    @Test
    fun reviewSuggestionSelectsQuestionAndPublishesAuthoritativeHighlightToken() = runTest {
        val snapshot = readyChatSnapshot()
        val transport = FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }
        val owner = QuestionChatOwner(
            httpClient = FakeWorkflowQuestionChatHttpClient(
                probeResult = QuestionChatProbeResult.Ready(snapshot),
                snapshot = snapshot
            ),
            eventTransport = transport,
            scope = backgroundScope
        , monotonicMillis = { testScheduler.currentTime })
        val stateStream = FakeWorkflowStateStream()
        val client = RecordingWorkflowQuestionChatClient(questionWorkflowState())
        val viewModel = startedViewModel(
            client = client,
            stateStream = stateStream,
            questionChatOwner = owner
        )
        viewModel.startQuestionChat()
        advanceUntilIdle()
        viewModel.reviewQuestionChatSuggestion("tailnet")
        advanceUntilIdle()

        val chat = viewModel.state.questionChat ?: error("Expected question chat workspace")
        assertEquals(QuestionChatWorkspaceTab.QUESTION, chat.selectedTab)
        assertEquals("tailnet", chat.suggestedOptionReview?.optionValue)
        assertTrue((chat.suggestedOptionReview?.token ?: 0L) > 0L)
    }

    @Test
    fun closeKeepsQuestionChatForResumeButDisposeClearsIt() = runTest {
        val snapshot = readyChatSnapshot()
        val transport = FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }
        val owner = QuestionChatOwner(
            httpClient = FakeWorkflowQuestionChatHttpClient(
                probeResult = QuestionChatProbeResult.Ready(snapshot),
                snapshot = snapshot
            ),
            eventTransport = transport,
            scope = backgroundScope
        , monotonicMillis = { testScheduler.currentTime })
        val stateStream = FakeWorkflowStateStream()
        val client = RecordingWorkflowQuestionChatClient(questionWorkflowState())
        val viewModel = startedViewModel(
            client = client,
            stateStream = stateStream,
            questionChatOwner = owner
        )

        viewModel.close()
        advanceUntilIdle()
        assertEquals("ask-single", owner.state.value.key?.requestId)
        assertEquals(dev.pi.postbox.questionchat.QuestionChatConnectionState.OFFLINE, owner.state.value.session?.connection)

        viewModel.start()
        stateStream.emit(dev.pi.postbox.protocol.PostboxStateStreamStatus.Connected(client.currentState))
        advanceUntilIdle()
        assertEquals(dev.pi.postbox.questionchat.QuestionChatConnectionState.ONLINE, owner.state.value.session?.connection)

        viewModel.dispose()
        advanceUntilIdle()
        assertEquals(null, owner.state.value.key)
        assertEquals(null, owner.state.value.session)
    }

    @Test
    fun locallyAnsweredQuestionDispatchesTerminalBeforeRebindingNextQuestionChat() = runTest {
        val snapshot = readyChatSnapshot(requestId = "ask-single")
        val transport = FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }
        val owner = RecordingQuestionChatOwner(
            httpClient = FakeWorkflowQuestionChatHttpClient(
                probeResult = QuestionChatProbeResult.Ready(snapshot),
                snapshot = snapshot
            ),
            eventTransport = transport,
            scope = backgroundScope
        )
        val stateStream = FakeWorkflowStateStream()
        val client = RecordingWorkflowQuestionChatClient(questionWorkflowState()).apply {
            afterAnswer = {
                currentState = questionWorkflowState(requests = listOf(multiPendingQuestion()))
            }
        }
        val viewModel = startedViewModel(
            client = client,
            stateStream = stateStream,
            questionChatOwner = owner
        )

        owner.operations.clear()
        viewModel.toggleOption("loopback")
        viewModel.submitAnswer()
        advanceUntilIdle()

        assertEquals(
            listOf(
                RecordedQuestionChatOwnerOperation.Dispatch(QuestionChatIntent.QuestionBecameTerminal),
                RecordedQuestionChatOwnerOperation.Bind("ask-multi")
            ),
            owner.operations
        )
    }

    @Test
    fun remotelyResolvedQuestionDispatchesTerminalBeforeUnbindingQuestionChat() = runTest {
        val snapshot = readyChatSnapshot(requestId = "ask-single")
        val transport = FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }
        val owner = RecordingQuestionChatOwner(
            httpClient = FakeWorkflowQuestionChatHttpClient(
                probeResult = QuestionChatProbeResult.Ready(snapshot),
                snapshot = snapshot
            ),
            eventTransport = transport,
            scope = backgroundScope
        )
        val stateStream = FakeWorkflowStateStream()
        val client = RecordingWorkflowQuestionChatClient(questionWorkflowState())
        val viewModel = startedViewModel(
            client = client,
            stateStream = stateStream,
            questionChatOwner = owner
        )

        viewModel.selectQuestion("ask-single")
        advanceUntilIdle()
        owner.operations.clear()

        stateStream.emit(dev.pi.postbox.protocol.PostboxStateStreamStatus.Connected(questionWorkflowState(requests = listOf(multiPendingQuestion()))))
        advanceUntilIdle()

        assertEquals(
            listOf(
                RecordedQuestionChatOwnerOperation.Dispatch(QuestionChatIntent.QuestionBecameTerminal),
                RecordedQuestionChatOwnerOperation.Bind(null)
            ),
            owner.operations
        )
    }

    @Test
    fun selectingAnotherPendingQuestionRebindsWithoutTerminalDispatch() = runTest {
        val snapshot = readyChatSnapshot(requestId = "ask-single")
        val transport = FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }
        val owner = RecordingQuestionChatOwner(
            httpClient = FakeWorkflowQuestionChatHttpClient(
                probeResult = QuestionChatProbeResult.Ready(snapshot),
                snapshot = snapshot
            ),
            eventTransport = transport,
            scope = backgroundScope
        )
        val stateStream = FakeWorkflowStateStream()
        val client = RecordingWorkflowQuestionChatClient(questionWorkflowState())
        val viewModel = startedViewModel(
            client = client,
            stateStream = stateStream,
            questionChatOwner = owner
        )

        owner.operations.clear()
        viewModel.selectQuestion("ask-multi")
        advanceUntilIdle()

        assertEquals(
            listOf(RecordedQuestionChatOwnerOperation.Bind("ask-multi")),
            owner.operations
        )
    }

    @Test
    fun ambiguousChatNeverWritesToDurableAnswerDraftStoreAcrossPauseResumeAndDisposal() = runTest {
        var writes = 0
        val store = object : QuestionDraftStore by NoopQuestionDraftStore {
            override suspend fun save(key: QuestionDraftKey, draft: QuestionAnswerDraft): QuestionDraftStoreResult<Unit> {
                writes++
                return QuestionDraftStoreResult.Success(Unit)
            }
        }
        val snapshot = readyChatSnapshot()
        val chatClient = object : QuestionChatHttpClient by FakeWorkflowQuestionChatHttpClient(QuestionChatProbeResult.Ready(snapshot), snapshot = snapshot) {
            override suspend fun sendMessage(requestId: String, clientCommandId: String, message: String): QuestionChatCommandResult<QuestionChatSendResponse> {
                throw IOException("lost ACK")
            }
        }
        val owner = QuestionChatOwner(chatClient, FakeWorkflowQuestionChatEventTransport().apply { openReady.complete(Unit) }, backgroundScope, monotonicMillis = { testScheduler.currentTime })
        val stateStream = FakeWorkflowStateStream()
        val client = RecordingWorkflowQuestionChatClient(questionWorkflowState())
        val workflow = QuestionWorkflowViewModel(VERIFIED_BASE_URL, client, stateStream, backgroundScope,
            draftStore = store, questionChatOwner = owner)
        workflow.start()
        stateStream.emit(PostboxStateStreamStatus.Connected(client.currentState))
        advanceUntilIdle()
        owner.dispatch(QuestionChatIntent.DraftChanged("private Chat retry canary"))
        owner.dispatch(QuestionChatIntent.SendDraft)
        advanceUntilIdle()
        assertTrue(owner.state.value.pendingCommand != null)
        assertFalse(owner.state.value.pendingCommand.toString().contains("canary"))
        workflow.close()
        workflow.start()
        stateStream.emit(PostboxStateStreamStatus.Connected(client.currentState))
        advanceUntilIdle()
        workflow.dispose()
        assertEquals(0, writes)
        assertEquals(null, owner.state.value.pendingCommand)
    }

    @Test
    fun delayedExactValuePreservesCompleteDraftAndIsConsumedOnceWithoutChatWrites() = runTest {
        val saves = mutableListOf<QuestionAnswerDraft>()
        val store = object : QuestionDraftStore by NoopQuestionDraftStore {
            override suspend fun save(key: QuestionDraftKey, draft: QuestionAnswerDraft): QuestionDraftStoreResult<Unit> {
                saves += draft
                return QuestionDraftStoreResult.Success(Unit)
            }
        }
        val (workflow, client, stream) = reviewFixture(store = store)
        workflow.toggleOption("loopback")
        val note = "  human draft\n" + "n".repeat(MAX_QUESTION_DRAFT_NOTE_CHARS - 14)
        workflow.updateNote(note)
        val before = workflow.state.visibleQuestion!!
        val savesBeforeReview = saves.toList()
        workflow.selectQuestionChatTab(QuestionChatWorkspaceTab.CHAT)
        workflow.reviewQuestionChatSuggestion("proposal")
        assertEquals(QuestionChatWorkspaceTab.QUESTION, workflow.state.questionChat?.selectedTab)
        assertEquals(SuggestedOptionReviewPhase.WAITING, workflow.reviewPhase())
        assertEquals(before, workflow.state.visibleQuestion)
        assertEquals(0, client.stateFetches)
        advanceTimeBy(9_000)
        workflow.reviewQuestionChatSuggestion("proposal")
        val originalToken = workflow.state.questionChat!!.suggestedOptionReview!!.token
        // Same label is not sufficient. Only an exact value converges.
        stream.emit(PostboxStateStreamStatus.Connected(questionWorkflowState(requests = listOf(
            singlePendingQuestion().copy(options = singlePendingQuestion().options + AskOption("PROPOSAL", "proposal"))
        ))))
        runCurrent()
        assertEquals(SuggestedOptionReviewPhase.WAITING, workflow.reviewPhase())
        stream.emit(PostboxStateStreamStatus.Connected(stateWithProposal()))
        runCurrent()
        val ready = workflow.state.questionChat!!.suggestedOptionReview!!
        assertEquals(SuggestedOptionReviewPhase.READY, ready.phase)
        assertEquals(originalToken, ready.token)
        assertEquals(listOf("loopback"), workflow.state.visibleQuestion!!.selectedValues)
        assertEquals(note, workflow.state.visibleQuestion!!.note)
        assertEquals(QuestionOptionProvenance.CHAT, workflow.state.visibleQuestion!!.options.last().provenance)
        workflow.consumeQuestionChatSuggestionReview(ready)
        workflow.consumeQuestionChatSuggestionReview(ready)
        workflow.selectQuestionChatTab(QuestionChatWorkspaceTab.CHAT)
        workflow.selectQuestionChatTab(QuestionChatWorkspaceTab.QUESTION)
        stream.emit(PostboxStateStreamStatus.Connected(stateWithProposal()))
        runCurrent()
        assertEquals(null, workflow.state.questionChat?.suggestedOptionReview)
        assertEquals(0, client.answers)
        assertEquals(0, client.cancels)
        assertEquals(savesBeforeReview, saves)
        assertEquals(QuestionAnswerDraft(listOf("loopback"), note), saves.last())
    }

    @Test
    fun missingOptionTimesOutDespiteDuplicateAndRetryRefreshesAuthoritatively() = runTest {
        val (workflow, client, stream) = reviewFixture()
        workflow.toggleOption("tailnet")
        workflow.updateNote(" keep all whitespace\n ")
        workflow.reviewQuestionChatSuggestion("proposal")
        advanceTimeBy(SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS - 1)
        workflow.reviewQuestionChatSuggestion("proposal")
        assertEquals(SuggestedOptionReviewPhase.WAITING, workflow.reviewPhase())
        advanceTimeBy(1)
        runCurrent()
        val timeout = workflow.state.questionChat!!.suggestedOptionReview!!
        assertEquals(SuggestedOptionReviewPhase.TIMED_OUT, timeout.phase)
        // A late stream append does not unexpectedly steal focus after the wait expired.
        client.currentState = stateWithProposal()
        stream.emit(PostboxStateStreamStatus.Connected(client.currentState))
        runCurrent()
        assertEquals(timeout, workflow.state.questionChat!!.suggestedOptionReview)
        workflow.retryQuestionChatSuggestionReview(timeout)
        runCurrent()
        assertEquals(1, client.stateFetches)
        assertEquals(SuggestedOptionReviewPhase.READY, workflow.reviewPhase())
        assertEquals(listOf("tailnet"), workflow.state.visibleQuestion!!.selectedValues)
        assertEquals(" keep all whitespace\n ", workflow.state.visibleQuestion!!.note)
        assertEquals(0, client.answers)
    }

    @Test
    fun retryCanFailToConvergeAgainAndSleepDoesNotExtendTheDeadline() = runTest {
        var elapsed = 0L
        val (workflow, client, _) = reviewFixture(clock = { elapsed })
        workflow.reviewQuestionChatSuggestion("missing")
        elapsed = 60_000 // elapsedRealtime advances through deep sleep independently of coroutine time.
        workflow.setQuestionChatForeground(true)
        assertEquals(SuggestedOptionReviewPhase.TIMED_OUT, workflow.reviewPhase())
        workflow.retryQuestionChatSuggestionReview(workflow.state.questionChat!!.suggestedOptionReview!!)
        runCurrent()
        assertEquals(1, client.stateFetches)
        assertEquals(SuggestedOptionReviewPhase.WAITING, workflow.reviewPhase())
        elapsed += SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS
        advanceTimeBy(SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS)
        runCurrent()
        assertEquals(SuggestedOptionReviewPhase.TIMED_OUT, workflow.reviewPhase())
        assertFalse(workflow.state.visibleQuestion!!.options.any { it.value == "missing" })
    }

    @Test
    fun replacementAndTerminalWinAgainstStaleReviewRetryAndConsumption() = runTest {
        val (workflow, _, stream) = reviewFixture()
        workflow.reviewQuestionChatSuggestion("missing")
        advanceTimeBy(SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS)
        runCurrent()
        val old = workflow.state.questionChat!!.suggestedOptionReview!!
        workflow.selectQuestion("ask-multi")
        workflow.reviewQuestionChatSuggestion("another")
        val replacement = workflow.state.questionChat!!.suggestedOptionReview
        workflow.retryQuestionChatSuggestionReview(old)
        workflow.consumeQuestionChatSuggestionReview(old)
        workflow.reviewQuestionChatSuggestion("missing", old.key)
        assertEquals(replacement, workflow.state.questionChat!!.suggestedOptionReview)
        // Disappearance is terminal, even if a Chat action or timeout arrives afterwards.
        stream.emit(PostboxStateStreamStatus.Connected(questionWorkflowState(requests = emptyList())))
        runCurrent()
        workflow.reviewQuestionChatSuggestion("missing", old.key)
        workflow.retryQuestionChatSuggestionReview(old)
        advanceTimeBy(SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS)
        runCurrent()
        assertEquals(null, workflow.state.questionChat)
        assertEquals(null, workflow.state.visibleQuestion)
    }

    @Test
    fun readyTargetIsCancelledOnTerminalAndDispose() = runTest {
        val (workflow, _, stream) = reviewFixture()
        workflow.reviewQuestionChatSuggestion("tailnet")
        val ready = workflow.state.questionChat!!.suggestedOptionReview!!
        assertEquals(SuggestedOptionReviewPhase.READY, ready.phase)
        stream.emit(PostboxStateStreamStatus.Connected(questionWorkflowState(requests = emptyList())))
        runCurrent()
        workflow.consumeQuestionChatSuggestionReview(ready)
        assertEquals(null, workflow.state.questionChat)
        val (other, _, _) = reviewFixture()
        other.reviewQuestionChatSuggestion("missing")
        other.dispose()
        advanceTimeBy(SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS)
        runCurrent()
        assertEquals(null, other.state.questionChat)
    }

    @Test
    fun leavingQuestionForAnotherServerReleasesReviewWithoutDestroyingTheOwner() = runTest {
        val (workflow, client, _) = reviewFixture()
        workflow.reviewQuestionChatSuggestion("missing")
        advanceTimeBy(SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS)
        runCurrent()
        val expired = workflow.state.questionChat!!.suggestedOptionReview!!
        workflow.setQuestionChatForeground(false)
        workflow.setQuestionChatForeground(true)
        workflow.retryQuestionChatSuggestionReview(expired)
        runCurrent()
        assertEquals(0, client.stateFetches)
        assertEquals(null, workflow.state.questionChat!!.suggestedOptionReview)
        assertEquals(expired.key, workflow.state.questionChat!!.key)
        workflow.reviewQuestionChatSuggestion("tailnet")
        val ready = workflow.state.questionChat!!.suggestedOptionReview!!
        workflow.setQuestionChatForeground(false)
        assertFalse(workflow.consumeQuestionChatSuggestionReview(ready))
    }

    @Test
    fun chatTabCancelsReviewBeforeDelayedConvergenceAndReadyClaim() = runTest {
        val (workflow, _, stream) = reviewFixture()
        workflow.reviewQuestionChatSuggestion("proposal")
        workflow.selectQuestionChatTab(QuestionChatWorkspaceTab.CHAT)
        stream.emit(PostboxStateStreamStatus.Connected(stateWithProposal()))
        runCurrent()
        advanceTimeBy(60_000)
        workflow.selectQuestionChatTab(QuestionChatWorkspaceTab.QUESTION)
        assertEquals(null, workflow.state.questionChat!!.suggestedOptionReview)
        workflow.reviewQuestionChatSuggestion("proposal")
        val ready = workflow.state.questionChat!!.suggestedOptionReview!!
        workflow.selectQuestionChatTab(QuestionChatWorkspaceTab.CHAT)
        assertFalse(workflow.consumeQuestionChatSuggestionReview(ready))
        workflow.selectQuestionChatTab(QuestionChatWorkspaceTab.QUESTION)
        assertEquals(null, workflow.state.questionChat!!.suggestedOptionReview)
    }

    @Test
    fun unclaimedReadyIntentExpiresOnItsOwnTimerAndRepeatReviewRetriesIt() = runTest {
        val (workflow, client, _) = reviewFixture()
        workflow.reviewQuestionChatSuggestion("tailnet")
        val ready = workflow.state.questionChat!!.suggestedOptionReview!!
        advanceTimeBy(SUGGESTED_OPTION_READY_TIMEOUT_MILLIS - 1)
        runCurrent()
        assertEquals(SuggestedOptionReviewPhase.READY, workflow.reviewPhase())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(SuggestedOptionReviewPhase.TIMED_OUT, workflow.reviewPhase())
        assertFalse(workflow.consumeQuestionChatSuggestionReview(ready))
        workflow.reviewQuestionChatSuggestion("tailnet")
        runCurrent()
        assertEquals(1, client.stateFetches)
        assertEquals(SuggestedOptionReviewPhase.READY, workflow.reviewPhase())
        assertTrue(workflow.state.questionChat!!.suggestedOptionReview!!.token > ready.token)
    }

    @Test
    fun readyClaimChecksElapsedDeadlineEvenBeforeCoroutineTimerCanRun() = runTest {
        var elapsed = 0L
        val (workflow, _, _) = reviewFixture(clock = { elapsed })
        workflow.reviewQuestionChatSuggestion("tailnet")
        val ready = workflow.state.questionChat!!.suggestedOptionReview!!
        elapsed = SUGGESTED_OPTION_READY_TIMEOUT_MILLIS
        assertFalse(workflow.consumeQuestionChatSuggestionReview(ready))
        assertEquals(SuggestedOptionReviewPhase.TIMED_OUT, workflow.reviewPhase())
    }

    @Test
    fun repeatedReviewOfTimedOutValueRefreshesAndConvergesWhenOptionHasArrived() = runTest {
        val (workflow, client, stream) = reviewFixture()
        workflow.reviewQuestionChatSuggestion("proposal")
        advanceTimeBy(SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS)
        runCurrent()
        val expired = workflow.state.questionChat!!.suggestedOptionReview!!
        client.currentState = stateWithProposal()
        stream.emit(PostboxStateStreamStatus.Connected(client.currentState))
        runCurrent()
        assertEquals(SuggestedOptionReviewPhase.TIMED_OUT, workflow.reviewPhase())
        workflow.reviewQuestionChatSuggestion("proposal")
        runCurrent()
        assertEquals(1, client.stateFetches)
        assertEquals(SuggestedOptionReviewPhase.READY, workflow.reviewPhase())
        assertTrue(workflow.state.questionChat!!.suggestedOptionReview!!.token > expired.token)
        assertEquals(emptyList<String>(), workflow.state.visibleQuestion!!.selectedValues)
        assertEquals(0, client.answers)
    }

    private fun QuestionWorkflowViewModel.reviewPhase() = state.questionChat?.suggestedOptionReview?.phase

    private fun stateWithProposal() = questionWorkflowState(requests = listOf(singlePendingQuestion().copy(
        options = singlePendingQuestion().options + AskOption("proposal", "Stage first", "Full rich description",
            impact = "Human review required", provenance = AskOptionProvenance.CHAT)
    )))

    private suspend fun kotlinx.coroutines.test.TestScope.reviewFixture(
        clock: () -> Long = { testScheduler.currentTime },
        store: QuestionDraftStore = NoopQuestionDraftStore
    ): Triple<QuestionWorkflowViewModel, RecordingWorkflowQuestionChatClient, FakeWorkflowStateStream> {
        val owner = QuestionChatOwner(
            FakeWorkflowQuestionChatHttpClient(QuestionChatProbeResult.NotStarted),
            FakeWorkflowQuestionChatEventTransport(), backgroundScope, monotonicMillis = clock
        )
        val client = RecordingWorkflowQuestionChatClient(questionWorkflowState())
        val stream = FakeWorkflowStateStream()
        val workflow = QuestionWorkflowViewModel(VERIFIED_BASE_URL, client, stream, backgroundScope,
            reviewMonotonicMillis = clock, questionChatOwner = owner, draftStore = store)
        workflow.start()
        stream.emit(PostboxStateStreamStatus.Connected(client.currentState))
        runCurrent()
        return Triple(workflow, client, stream)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.startedViewModel(
        client: RecordingWorkflowQuestionChatClient,
        stateStream: FakeWorkflowStateStream,
        questionChatOwner: QuestionChatOwner
    ): QuestionWorkflowViewModel {
        val viewModel = QuestionWorkflowViewModel(
            baseUrl = VERIFIED_BASE_URL,
            protocolClient = client,
            stateStream = stateStream,
            coroutineScope = backgroundScope,
            questionChatOwner = questionChatOwner,
            reviewMonotonicMillis = { testScheduler.currentTime }
        )
        viewModel.start()
        stateStream.emit(dev.pi.postbox.protocol.PostboxStateStreamStatus.Connected(client.currentState))
        advanceUntilIdle()
        return viewModel
    }
}

private fun readyChatSnapshot(requestId: String = "ask-single"): QuestionChatSnapshot = QuestionChatSnapshot(
    requestId = requestId,
    state = QuestionChatState.READY,
    forkKind = QuestionChatForkKind.FRESH,
    model = QuestionChatModel(id = "anthropic/claude-sonnet-4", source = QuestionChatModelSource.POSTBOX_SETTINGS),
    sequence = 0,
    messages = emptyList(),
    tools = emptyList()
)

private class FakeWorkflowQuestionChatHttpClient(
    private val probeResult: QuestionChatProbeResult,
    private val exactActivation: QuestionChatActivationResult = QuestionChatActivationResult.Ready(readyChatSnapshot()),
    private val snapshot: QuestionChatSnapshot = readyChatSnapshot()
) : QuestionChatHttpClient {
    override suspend fun activateExact(requestId: String): QuestionChatActivationResult = exactActivation
    override suspend fun probeSnapshot(requestId: String): QuestionChatProbeResult = probeResult
    override suspend fun fetchSnapshot(requestId: String): QuestionChatSnapshotResult = QuestionChatSnapshotResult.Ready(snapshot)
    override suspend fun sendMessage(requestId: String, clientCommandId: String, message: String): QuestionChatCommandResult<QuestionChatSendResponse> =
        QuestionChatCommandResult.Accepted(QuestionChatSendResponse(clientCommandId = clientCommandId, mode = QuestionChatSendMode.TURN))
    override suspend fun stop(requestId: String, clientCommandId: String): QuestionChatCommandResult<QuestionChatStopResponse> =
        QuestionChatCommandResult.Accepted(QuestionChatStopResponse(clientCommandId))
}

private class FakeWorkflowQuestionChatEventTransport : QuestionChatEventTransport {
    val openReady = CompletableDeferred<Unit>()
    override fun open(requestId: String, onFact: (QuestionChatEventTransportFact) -> Unit): QuestionChatEventConnection =
        object : QuestionChatEventConnection {
            override val ready: CompletableDeferred<Unit> = openReady
            override fun close() = Unit
            override suspend fun join() = Unit
        }
}

private class RecordingWorkflowQuestionChatClient(
    var currentState: StateSnapshot
) : dev.pi.postbox.protocol.PostboxProtocolClient {
    var stateFetches = 0
    var answers = 0
    var cancels = 0
    var afterAnswer: (() -> Unit)? = null
    var afterCancel: (() -> Unit)? = null

    override suspend fun fetchHealth(): HealthResponse = healthResponse()
    override suspend fun fetchState(): StateSnapshot { stateFetches++; return currentState }

    override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {
        answers++
        afterAnswer?.invoke()
    }

    override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {
        cancels++
        afterCancel?.invoke()
    }
}

private sealed interface RecordedQuestionChatOwnerOperation {
    data class Dispatch(val intent: QuestionChatIntent) : RecordedQuestionChatOwnerOperation
    data class Bind(val requestId: String?) : RecordedQuestionChatOwnerOperation
}

private class RecordingQuestionChatOwner(
    httpClient: QuestionChatHttpClient,
    eventTransport: QuestionChatEventTransport,
    scope: kotlinx.coroutines.CoroutineScope
) : QuestionChatOwner(
    httpClient = httpClient,
    eventTransport = eventTransport,
    scope = scope
, monotonicMillis = { 0L }) {
    val operations = mutableListOf<RecordedQuestionChatOwnerOperation>()

    override fun dispatch(intent: QuestionChatIntent) {
        operations += RecordedQuestionChatOwnerOperation.Dispatch(intent)
        super.dispatch(intent)
    }

    override fun bind(key: QuestionChatBindingKey?) {
        operations += RecordedQuestionChatOwnerOperation.Bind(key?.requestId)
        super.bind(key)
    }
}

private class FakeWorkflowStateStream : PostboxStateStream {
    private val mutableStates = MutableSharedFlow<PostboxStateStreamStatus>(replay = 8)
    override val states: SharedFlow<PostboxStateStreamStatus> = mutableStates
    override fun start() = Unit
    suspend fun emit(status: PostboxStateStreamStatus) {
        mutableStates.emit(status)
        // Model delivery now resumes on its owner dispatcher, rather than inline.
        kotlinx.coroutines.yield()
    }
    override fun close() = Unit
}
