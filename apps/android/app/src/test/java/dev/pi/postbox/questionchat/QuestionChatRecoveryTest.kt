package dev.pi.postbox.questionchat

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

/** All I/O is suspendable; every deadline and reconnect uses the test scheduler. */
@OptIn(ExperimentalCoroutinesApi::class)
class QuestionChatRecoveryTest {
    @Test fun sendSteerAndStopShareOneUnresolvedOperationAndAckNeverChangesLifecycle() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        val ack = CompletableDeferred<Unit>()
        f.client.send = { id, _ -> ack.await(); accepted(id, QuestionChatSendMode.STEER) }
        f.start()
        f.owner.dispatch(QuestionChatIntent.DraftChanged("steer"))
        repeat(3) { f.owner.dispatch(QuestionChatIntent.SendDraft) }
        assertEquals(1, f.client.sends.size)
        assertTrue(f.client.stops.isEmpty())
        f.transport.event(QuestionChatEvent.Lifecycle("ask", 1, QuestionChatState.READY))
        ack.complete(Unit)
        runCurrent()
        assertEquals(QuestionChatSendMode.STEER, f.owner.state.value.lastAcceptedMode)
        assertEquals(QuestionChatState.READY, f.owner.state.value.session?.snapshot?.state)
        assertTrue(f.owner.state.value.session?.snapshot?.messages.orEmpty().isEmpty())
    }

    @Test fun unresolvedStopBlocksSendAndRepeatedStop() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        f.client.stop = { awaitCancellation() }
        f.start()
        repeat(3) {
            f.owner.dispatch(QuestionChatIntent.Stop)
            f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.TEACH_ME))
        }
        assertEquals(1, f.client.stops.size)
        assertTrue(f.client.sends.isEmpty())
    }

    @Test fun lostSendAckSynchronizesThenOnlyExplicitRetryReusesExactIdAndPayload() = runTest {
        val f = Fixture(this)
        f.start()
        val snapshotGate = CompletableDeferred<Unit>()
        f.client.fetch = { snapshotGate.await(); f.client.snapshot }
        f.client.send = { _, _ -> throw IOException("private text must never be shown") }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("bounded retry text"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        assertEquals(QuestionChatCommandPhase.RESYNCHRONIZING, f.owner.state.value.pendingCommand?.phase)
        assertFalse(f.owner.state.value.actionMessage.orEmpty().contains("private text"))
        repeat(3) { f.owner.dispatch(QuestionChatIntent.SendDraft); f.owner.dispatch(QuestionChatIntent.Stop) }
        assertEquals(1, f.client.sends.size)
        snapshotGate.complete(Unit)
        runCurrent()
        assertEquals(QuestionChatCommandPhase.RETRYABLE, f.owner.state.value.pendingCommand?.phase)
        assertEquals(1, f.client.sends.size)
        f.client.send = { id, _ -> accepted(id) }
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(2, f.client.sends.size)
        assertEquals(f.client.sends[0], f.client.sends[1])
        assertNull(f.owner.state.value.pendingCommand)
    }

    @Test fun timeoutCancellationAndStopFailureAreAllAmbiguous() = runTest {
        for (kind in 0..3) {
            val f = Fixture(this)
            f.client.snapshot = snapshot(QuestionChatState.GENERATING)
            f.start()
            f.client.send = { _, _ -> when (kind) {
                0 -> { awaitCancellation() }
                1 -> throw CancellationException("cancelled after dispatch")
                else -> QuestionChatCommandResult.Unavailable(QuestionChatAvailabilityError(QuestionChatAvailabilityCode.COMMAND_TIMEOUT, "timed out"))
            } }
            f.client.stop = { throw IOException("lost ack") }
            if (kind == 3) f.owner.dispatch(QuestionChatIntent.Stop)
            else { f.owner.dispatch(QuestionChatIntent.DraftChanged("test")); f.owner.dispatch(QuestionChatIntent.SendDraft) }
            if (kind == 0) { advanceTimeBy(70_000); runCurrent() }
            assertEquals(QuestionChatCommandPhase.RETRYABLE, f.owner.state.value.pendingCommand?.phase)
            assertEquals(1, f.client.sends.size + f.client.stops.size)
            f.owner.close()
        }
    }

    @Test fun ambiguousStopRetryUsesSameIdWithoutRegressingCompletedTurn() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        f.start()
        f.client.stop = { throw IOException("lost ack") }
        f.owner.dispatch(QuestionChatIntent.Stop)
        assertEquals(QuestionChatCommandPhase.RETRYABLE, f.owner.state.value.pendingCommand?.phase)
        f.client.stop = { id -> QuestionChatCommandResult.Accepted(QuestionChatStopResponse(id)) }
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(2, f.client.stops.size)
        assertEquals(f.client.stops[0], f.client.stops[1])
        f.transport.event(QuestionChatEvent.Lifecycle("ask", 1, QuestionChatState.READY))
        assertEquals(QuestionChatState.READY, f.owner.state.value.session?.snapshot?.state)
    }

    @Test fun finiteRejectionAndMismatchedAckRestoreTextAndReleaseOperation() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> QuestionChatCommandResult.Unavailable(QuestionChatAvailabilityError(QuestionChatAvailabilityCode.RATE_LIMITED, "slow down")) }
        f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.ELABORATE))
        assertNull(f.owner.state.value.pendingCommand)
        f.client.send = { _, _ -> accepted("unrelated-id") }
        f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.ELABORATE))
        assertNull(f.owner.state.value.pendingCommand)
        assertTrue(f.owner.state.value.draftNeedsReview)
    }

    @Test fun stableIdleStreamResetsBackoffForLaterEof() = runTest {
        val f = Fixture(this)
        f.start()
        repeat(8) { index ->
            advanceTimeBy(HEALTHY_STREAM_RESET_MS); runCurrent() // An ONLINE snapshot alone does not reset the budget.
            f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
            advanceTimeBy(499); runCurrent()
            assertEquals(index + 1, f.transport.connections.size)
            advanceTimeBy(1); runCurrent()
            assertEquals(index + 2, f.transport.connections.size)
            assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
        }
        assertEquals(1, f.transport.maxActive)
    }

    @Test fun streamsThatGoSilentAfterConnectingExhaustTheBudget() = runTest {
        assertTrue(HEALTHY_STREAM_RESET_MS > dev.pi.postbox.protocol.StateStreamWatchdog.SILENCE_TIMEOUT_MS)
        val f = Fixture(this)
        f.start()
        // Each fresh stream reaches ONLINE, then the silence watchdog cuts it before
        // the healthy-stream reset can refill the budget.
        repeat(10) {
            advanceTimeBy(dev.pi.postbox.protocol.StateStreamWatchdog.SILENCE_TIMEOUT_MS); runCurrent()
            f.transport.fact(QuestionChatEventTransportFact.Failure(IOException("silent stream")))
            advanceTimeBy(1_000); runCurrent()
        }
        assertEquals(3, f.transport.connections.size)
        assertTrue(f.transport.connections.all { it.closed })
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(4, f.transport.connections.size)
    }

    @Test fun consecutiveFailedResyncsExhaustBoundedRetryBudget() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.fetch = { throw IOException("offline") }
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(500); runCurrent()
        assertEquals(2, f.transport.connections.size)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(3, f.transport.connections.size)
        advanceTimeBy(100_000); runCurrent()
        assertEquals(3, f.transport.connections.size)
        assertTrue(f.transport.connections.all { it.closed })
        assertEquals(1, f.transport.maxActive)
        f.client.fetch = null
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(4, f.transport.connections.size)
    }

    @Test fun missingRuntimeRequiresExplicitStartRatherThanAutomaticActivation() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.unavailable = QuestionChatAvailabilityError(QuestionChatAvailabilityCode.CHAT_NOT_STARTED, "relay restarted")
        var activations = 0
        f.client.activate = {
            activations++
            f.client.unavailable = null
            QuestionChatActivationResult.Ready(snapshot())
        }
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(500); runCurrent()
        assertEquals(QuestionChatConnectionState.OFFLINE, f.owner.state.value.session?.connection)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(0, activations)
        assertTrue(f.owner.state.value.requiresExplicitStart)
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(0, activations)
        f.owner.dispatch(QuestionChatIntent.ActivateExact)
        assertEquals(1, activations)
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
        assertEquals(1, f.transport.maxActive)
        assertTrue(f.client.sends.isEmpty())
    }

    @Test fun unopenedStreamMissingRuntimeAlsoRequiresExplicitStart() = runTest {
        val f = Fixture(this)
        f.start()
        var activations = 0
        f.client.activate = { activations++; QuestionChatActivationResult.Ready(snapshot()) }
        f.transport.fact(QuestionChatEventTransportFact.Failure(QuestionChatUnavailableException(
            QuestionChatAvailabilityError(QuestionChatAvailabilityCode.CHAT_NOT_STARTED, "relay restarted"))))
        advanceTimeBy(500); runCurrent()
        assertEquals(0, activations)
        assertTrue(f.owner.state.value.requiresExplicitStart)
        f.owner.dispatch(QuestionChatIntent.ActivateExact)
        assertEquals(1, activations)
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
    }

    @Test fun backgroundCancelsReconnectAndResumeAlwaysTakesNewSnapshot() = runTest {
        val f = Fixture(this)
        f.start()
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        f.owner.dispatch(QuestionChatIntent.SetForeground(false))
        advanceTimeBy(100_000); runCurrent()
        assertEquals(1, f.transport.connections.size)
        f.owner.dispatch(QuestionChatIntent.SetForeground(true))
        assertEquals(2, f.client.fetches)
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
    }

    @Test fun boundedCallCanTimeOutWhilePausedButProcessRecreationRestoresNoCommand() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> awaitCancellation() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("private"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        val id = f.client.sends.single().first
        f.owner.dispatch(QuestionChatIntent.SetForeground(false))
        runCurrent()
        assertEquals(id, f.owner.state.value.pendingCommand?.clientCommandId)
        advanceTimeBy(100_000); runCurrent()
        assertEquals(1, f.client.sends.size)
        f.owner.dispatch(QuestionChatIntent.SetForeground(true))
        assertEquals(QuestionChatCommandPhase.RETRYABLE, f.owner.state.value.pendingCommand?.phase)
        f.owner.close()
        f.owner.close()
        assertNull(f.owner.state.value.pendingCommand)
        assertTrue(f.owner.state.value.draftText.isEmpty())
        val recreated = Fixture(this)
        recreated.start()
        assertEquals(1, recreated.client.probes)
        assertNull(recreated.owner.state.value.pendingCommand)
        assertTrue(recreated.owner.state.value.session?.snapshot?.messages.orEmpty().isEmpty())
    }

    @Test fun terminalDominatesNonCancellableProbeActivationSnapshotAndAck() = runTest {
        for (stage in 0..3) {
            val f = Fixture(this)
            val gate = CompletableDeferred<Unit>()
            val late: suspend () -> Unit = { withContext(NonCancellable) { gate.await() } }
            when (stage) {
                0 -> f.client.probe = { late(); QuestionChatProbeResult.Ready(snapshot()) }
                1 -> {
                    f.client.probe = { QuestionChatProbeResult.NotStarted }
                    f.client.activate = { late(); QuestionChatActivationResult.Ready(snapshot()) }
                }
                2 -> f.client.fetch = { late(); snapshot() }
                3 -> f.client.send = { id, _ -> late(); accepted(id) }
            }
            f.start()
            if (stage == 1) f.owner.dispatch(QuestionChatIntent.ActivateExact)
            if (stage == 3) f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.ELABORATE))
            f.owner.dispatch(QuestionChatIntent.QuestionBecameTerminal)
            val connections = f.transport.connections.size
            gate.complete(Unit); runCurrent()
            f.owner.dispatch(QuestionChatIntent.SetForeground(false))
            f.owner.dispatch(QuestionChatIntent.SetForeground(true))
            f.owner.dispatch(QuestionChatIntent.Retry)
            f.owner.dispatch(QuestionChatIntent.ActivateExact)
            f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.ELABORATE))
            advanceTimeBy(100_000); runCurrent()
            assertTrue(f.owner.state.value.terminal)
            assertNull(f.owner.state.value.pendingCommand)
            assertEquals(connections, f.transport.connections.size)
            assertTrue(f.transport.connections.all { it.closed })
        }
    }

    @Test fun keyReplacementDestroysRetryAndLateAckCannotClearNewCommand() = runTest {
        val f = Fixture(this)
        f.start()
        val gate = CompletableDeferred<Unit>()
        f.client.send = { id, _ -> withContext(NonCancellable) { gate.await() }; accepted(id) }
        f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.ELABORATE))
        f.owner.bind(QuestionChatBindingKey("https://other.example/", "other"))
        f.client.snapshot = snapshot().copy(requestId = "other")
        f.owner.dispatch(QuestionChatIntent.Retry)
        f.client.send = { _, _ -> awaitCancellation() }
        f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.TEACH_ME))
        val pending = f.owner.state.value.pendingCommand
        gate.complete(Unit); runCurrent()
        assertSame(pending, f.owner.state.value.pendingCommand)
        f.owner.close()
    }

    @Test fun wrongRequestAndBufferOverflowCancelSnapshotAndResynchronize() = runTest {
        val f = Fixture(this)
        f.client.fetch = { awaitCancellation() }
        f.start()
        repeat(65) { f.transport.event(QuestionChatEvent.Lifecycle("ask", it + 1, QuestionChatState.READY)) }
        assertEquals(QuestionChatConnectionState.OFFLINE, f.owner.state.value.session?.connection)
        f.client.fetch = null
        advanceTimeBy(500); runCurrent()
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
        f.transport.event(QuestionChatEvent.Lifecycle("wrong", 1, QuestionChatState.GENERATING))
        assertEquals(QuestionChatState.READY, f.owner.state.value.session?.snapshot?.state)
        assertEquals(QuestionChatConnectionState.OFFLINE, f.owner.state.value.session?.connection)
    }

    @Test fun retryExpiresFromFirstDispatchBeforeServerDedupeTtlEvenWhilePaused() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> throw IOException("lost ACK") }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("may already be sent"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        advanceTimeBy(180_000); runCurrent()
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(2, f.client.sends.size)
        assertEquals(f.client.sends[0], f.client.sends[1])
        f.owner.dispatch(QuestionChatIntent.SetForeground(false))
        advanceTimeBy(60_000); runCurrent()
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("may already be sent", f.owner.state.value.draftText)
        assertTrue(f.owner.state.value.draftNeedsReview)
        assertTrue(f.owner.state.value.actionMessage.orEmpty().contains("expired"))
        advanceTimeBy(120_000); runCurrent()
        f.owner.dispatch(QuestionChatIntent.SetForeground(true))
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(2, f.client.sends.size)
    }

    @Test fun definitiveRejectionOnRetryRestoresTextAndAllowsAnotherOperation() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> throw IOException() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("keep this text"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        f.client.send = { _, _ -> QuestionChatCommandResult.Unavailable(QuestionChatAvailabilityError(QuestionChatAvailabilityCode.RATE_LIMITED, "slow down")) }
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("keep this text", f.owner.state.value.draftText)
        assertTrue(f.owner.state.value.draftNeedsReview)
    }

    @Test fun authoritativeStopSupersedesAmbiguousSendAndRestoresItsDraft() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        f.start()
        f.client.send = { _, _ -> throw IOException() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("steer maybe sent"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        assertEquals(QuestionChatCommandPhase.RETRYABLE, f.owner.state.value.pendingCommand?.phase)
        f.owner.dispatch(QuestionChatIntent.Stop)
        assertEquals(1, f.client.stops.size)
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("steer maybe sent", f.owner.state.value.draftText)
        assertTrue(f.owner.state.value.draftNeedsReview)
    }

    @Test fun stopAlsoSupersedesAnInflightSendAndItsLateAckCannotWin() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        val ack = CompletableDeferred<Unit>()
        f.client.send = { id, _ -> withContext(NonCancellable) { ack.await() }; accepted(id) }
        f.start()
        f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.TEACH_ME))
        f.owner.dispatch(QuestionChatIntent.Stop)
        ack.complete(Unit); runCurrent()
        assertEquals(1, f.client.stops.size)
        assertNull(f.owner.state.value.lastAcceptedMode)
        assertTrue(f.owner.state.value.draftText.isNotEmpty())
    }

    @Test fun discardRestoresSendAndRebindingRetainsOnlyBoundedRamDraftText() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> throw IOException() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("recover me"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        f.owner.dispatch(QuestionChatIntent.DiscardRetry)
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("recover me", f.owner.state.value.draftText)
        f.owner.bind(QuestionChatBindingKey("https://other.example/", "other"))
        f.owner.bind(QuestionChatBindingKey("https://test.example/", "ask"))
        assertEquals("recover me", f.owner.state.value.draftText)
        assertNull(f.owner.state.value.pendingCommand)
        assertFalse(f.owner.state.value.toString().contains("recover me"))
    }

    @Test fun restoringAnOlderSendKeepsANewerDraftWithoutTruncatingEither() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> throw IOException() }
        val oldText = "o".repeat(8_000)
        val newerText = "n".repeat(8_000)
        f.owner.dispatch(QuestionChatIntent.DraftChanged(oldText))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        f.owner.dispatch(QuestionChatIntent.DraftChanged(newerText))
        f.owner.dispatch(QuestionChatIntent.DiscardRetry)
        val restored = f.owner.state.value.draftText
        assertTrue(restored.contains(oldText) && restored.contains(newerText))
        assertEquals(16_002, restored.length)
        f.owner.dispatch(QuestionChatIntent.DraftChanged(restored.dropLast(1)))
        assertEquals(16_001, f.owner.state.value.draftText.length)
    }

    @Test fun pausedOrRotatingOwnerAllowsOriginalBoundedCommandAckToFinish() = runTest {
        val f = Fixture(this)
        f.start()
        val ack = CompletableDeferred<Unit>()
        var cancelled = false
        f.client.send = { id, _ -> try { ack.await(); accepted(id) } finally { cancelled = !ack.isCompleted } }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("one dispatch"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        f.owner.dispatch(QuestionChatIntent.SetForeground(false))
        runCurrent()
        assertFalse(cancelled)
        assertEquals(QuestionChatCommandPhase.IN_FLIGHT, f.owner.state.value.pendingCommand?.phase)
        assertTrue(f.transport.connections.all { it.closed })
        ack.complete(Unit); runCurrent()
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals(QuestionChatSendMode.TURN, f.owner.state.value.lastAcceptedMode)
        assertEquals(QuestionChatConnectionState.OFFLINE, f.owner.state.value.session?.connection)
        f.owner.dispatch(QuestionChatIntent.SetForeground(true))
        assertEquals(1, f.client.sends.size)
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
    }

    @Test fun retryableStopClearsAsSoonAsAuthoritativeTurnFinishes() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        f.start()
        f.client.stop = { throw IOException() }
        f.owner.dispatch(QuestionChatIntent.Stop)
        f.transport.event(QuestionChatEvent.Lifecycle("ask", 1, QuestionChatState.READY))
        assertNull(f.owner.state.value.pendingCommand)
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(1, f.client.stops.size)
    }

    @Test fun acceptedAckWithUnknownModeReleasesTheOperation() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { id, _ -> QuestionChatCommandResult.Accepted(QuestionChatSendResponse(id, null)) }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("accepted"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("", f.owner.state.value.draftText)
        assertNull(f.owner.state.value.lastAcceptedMode)
    }

    @Test fun deepSleepExpiresRetryOnForegroundWithoutAdvancingCoroutineTime() = runTest {
        var elapsed = 0L
        val f = Fixture(this) { elapsed }
        f.start()
        f.client.send = { _, _ -> throw IOException() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("slept through the dedupe TTL"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        f.owner.dispatch(QuestionChatIntent.SetForeground(false))
        elapsed += 20 * 60_000
        assertEquals(0, testScheduler.currentTime)
        f.owner.dispatch(QuestionChatIntent.SetForeground(true))
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("slept through the dedupe TTL", f.owner.state.value.draftText)
        assertTrue(f.owner.state.value.draftNeedsReview)
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(1, f.client.sends.size)
    }

    @Test fun snapshotCannotPromoteExpiredRetryEvenWhenExpiryDelayDidNotRun() = runTest {
        var elapsed = 0L
        val f = Fixture(this) { elapsed }
        f.start()
        val gate = CompletableDeferred<Unit>()
        f.client.fetch = { gate.await(); snapshot() }
        f.client.send = { _, _ -> throw IOException() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("restore before promotion"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        elapsed = 20 * 60_000L
        gate.complete(Unit); runCurrent()
        assertEquals(0, testScheduler.currentTime)
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("restore before promotion", f.owner.state.value.draftText)
    }

    @Test fun fastSnapshotThenEofDoesNotResetReconnectBudget() = runTest {
        val f = Fixture(this)
        f.start()
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(500); runCurrent()
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(100_000); runCurrent()
        assertEquals(3, f.transport.connections.size)
        assertEquals(QuestionChatConnectionState.OFFLINE, f.owner.state.value.session?.connection)
    }

    @Test fun aLiveEventCanResetReconnectBudgetWithoutWaitingThirtySeconds() = runTest {
        val f = Fixture(this)
        f.start()
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(500); runCurrent()
        f.transport.event(QuestionChatEvent.Lifecycle("ask", 1, QuestionChatState.GENERATING))
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(500); runCurrent()
        assertEquals(3, f.transport.connections.size)
    }

    @Test fun runtimeFailureIsDefinitiveAndNeverOfferedAsRetry() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> QuestionChatCommandResult.Unavailable(
            QuestionChatAvailabilityError(QuestionChatAvailabilityCode.RUNTIME_FAILURE, "rejected before acceptance")) }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("restore this"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        assertNull(f.owner.state.value.pendingCommand)
        assertEquals("restore this", f.owner.state.value.draftText)
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(1, f.client.sends.size)
    }

    @Test fun ordinaryUnsentDraftDoesNotAcquireUnconfirmedWarningAfterRebinding() = runTest {
        val f = Fixture(this)
        f.start()
        f.owner.dispatch(QuestionChatIntent.DraftChanged("never dispatched"))
        f.owner.bind(QuestionChatBindingKey("https://other.example/", "other"))
        f.owner.bind(QuestionChatBindingKey("https://test.example/", "ask"))
        assertEquals("never dispatched", f.owner.state.value.draftText)
        assertFalse(f.owner.state.value.draftNeedsReview)
    }

    @Test fun confirmedUserMessageClearsDraftRestoredWhenStopSupersededSteer() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        f.start()
        f.client.send = { _, _ -> awaitCancellation() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("already accepted steer"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        val id = f.client.sends.single().first
        f.owner.dispatch(QuestionChatIntent.Stop)
        assertTrue(f.owner.state.value.draftNeedsReview)
        f.transport.event(QuestionChatEvent.MessageStarted("ask", 1, QuestionChatMessage.User(id, "already accepted steer")))
        assertEquals("", f.owner.state.value.draftText)
        assertFalse(f.owner.state.value.draftNeedsReview)
    }

    @Test fun stopRetryIsDiscardedWhenAnotherClientStartsANewTurn() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING).copy(messages = listOf(QuestionChatMessage.User("turn-1", "first turn")))
        f.start()
        f.client.stop = { throw IOException() }
        f.owner.dispatch(QuestionChatIntent.Stop)
        f.transport.event(QuestionChatEvent.MessageStarted("ask", 1, QuestionChatMessage.User("turn-2", "another turn")))
        assertNull(f.owner.state.value.pendingCommand)
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(1, f.client.stops.size)
    }

    @Test fun stopRetrySurvivesSnapshotRenumberingAfterSendOrSteer() = runTest {
        for (count in listOf(1, 2)) {
            val f = Fixture(this)
            val users = (1..count).map { QuestionChatMessage.User("client-command-$it", "message $it") }
            f.client.snapshot = snapshot(QuestionChatState.GENERATING).copy(messages = users)
            f.start()
            f.client.fetch = { snapshot(QuestionChatState.GENERATING).copy(
                messages = users.mapIndexed { index, user -> user.copy(id = "fork-entry-$index") }) }
            f.client.stop = { throw IOException("lost Stop ACK") }
            f.owner.dispatch(QuestionChatIntent.Stop)
            val pending = f.owner.state.value.pendingCommand
            assertEquals(QuestionChatCommandPhase.RETRYABLE, pending?.phase)
            assertTrue(f.owner.state.value.actionMessage.orEmpty().contains("outcome unknown"))
            f.client.stop = { id -> QuestionChatCommandResult.Accepted(QuestionChatStopResponse(id)) }
            f.owner.dispatch(QuestionChatIntent.Retry)
            assertEquals(listOf(pending?.clientCommandId, pending?.clientCommandId), f.client.stops)
            f.owner.close()
        }
    }

    @Test fun confirmingAnOlderSendKeepsReviewWarningForAnEditedRestoredDraft() = runTest {
        val f = Fixture(this)
        f.client.snapshot = snapshot(QuestionChatState.GENERATING)
        f.start()
        f.client.send = { _, _ -> awaitCancellation() }
        f.owner.dispatch(QuestionChatIntent.DraftChanged("original steer"))
        f.owner.dispatch(QuestionChatIntent.SendDraft)
        val id = f.client.sends.single().first
        f.owner.dispatch(QuestionChatIntent.Stop)
        f.owner.dispatch(QuestionChatIntent.DraftChanged("my edited draft"))
        f.transport.event(QuestionChatEvent.MessageStarted("ask", 1, QuestionChatMessage.User(id, "original steer")))
        assertEquals("my edited draft", f.owner.state.value.draftText)
        assertTrue(f.owner.state.value.draftNeedsReview)
    }

    @Test fun foregroundEntryRestartsAnExhaustedReconnectBudget() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.fetch = { throw IOException() }
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(1_500); runCurrent()
        assertEquals(3, f.transport.connections.size)
        f.client.fetch = null
        f.owner.dispatch(QuestionChatIntent.SetForeground(false))
        f.owner.dispatch(QuestionChatIntent.SetForeground(true))
        assertEquals(4, f.transport.connections.size)
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(500); runCurrent()
        assertEquals(5, f.transport.connections.size)
    }

    private class Fixture(scope: TestScope, elapsedMillis: () -> Long = { scope.testScheduler.currentTime }) {
        val client = Client()
        val transport = Transport()
        val owner = QuestionChatOwner(client, transport, scope.backgroundScope,
            markdownParserDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(scope.testScheduler),
            reconnectDelaysMs = listOf(500, 1_000), monotonicMillis = elapsedMillis)
        fun start() {
            owner.dispatch(QuestionChatIntent.SetForeground(true))
            owner.bind(QuestionChatBindingKey("https://test.example/", "ask"))
        }
    }

    private class Client : QuestionChatHttpClient {
        var snapshot = snapshot()
        var probes = 0
        var fetches = 0
        var unavailable: QuestionChatAvailabilityError? = null
        val sends = mutableListOf<Pair<String, String>>()
        val stops = mutableListOf<String>()
        var probe: (suspend () -> QuestionChatProbeResult)? = null
        var activate: (suspend () -> QuestionChatActivationResult)? = null
        var fetch: (suspend () -> QuestionChatSnapshot)? = null
        var send: suspend (String, String) -> QuestionChatCommandResult<QuestionChatSendResponse> = { id, _ -> accepted(id) }
        var stop: suspend (String) -> QuestionChatCommandResult<QuestionChatStopResponse> = { id -> QuestionChatCommandResult.Accepted(QuestionChatStopResponse(id)) }
        override suspend fun probeSnapshot(requestId: String): QuestionChatProbeResult { probes++; return probe?.invoke() ?: QuestionChatProbeResult.Ready(snapshot.copy(requestId = requestId)) }
        override suspend fun activateExact(requestId: String) = activate?.invoke() ?: QuestionChatActivationResult.Ready(snapshot)
        override suspend fun fetchSnapshot(requestId: String): QuestionChatSnapshotResult { fetches++; unavailable?.let { return QuestionChatSnapshotResult.Unavailable(it) }; return QuestionChatSnapshotResult.Ready(fetch?.invoke() ?: snapshot.copy(requestId = requestId)) }
        override suspend fun sendMessage(requestId: String, clientCommandId: String, message: String): QuestionChatCommandResult<QuestionChatSendResponse> { sends += clientCommandId to message; return send(clientCommandId, message) }
        override suspend fun stop(requestId: String, clientCommandId: String): QuestionChatCommandResult<QuestionChatStopResponse> { stops += clientCommandId; return stop(clientCommandId) }
    }

    private class Transport : QuestionChatEventTransport {
        val connections = mutableListOf<Connection>()
        var maxActive = 0
        override fun open(requestId: String, onFact: (QuestionChatEventTransportFact) -> Unit): QuestionChatEventConnection {
            return Connection(onFact).also { connections += it; maxActive = maxOf(maxActive, connections.count { c -> !c.closed }) }
        }
        fun fact(fact: QuestionChatEventTransportFact) { connections.last().listener(fact) }
        fun event(event: QuestionChatEvent) = fact(QuestionChatEventTransportFact.Event(QuestionChatStreamEvent.Event(event.requestId, event)))
        class Connection(val listener: (QuestionChatEventTransportFact) -> Unit) : QuestionChatEventConnection {
            var closed = false
            override val ready = CompletableDeferred(Unit)
            override fun close() { closed = true }
            override suspend fun join() = Unit
        }
    }

    companion object {
        private fun snapshot(state: QuestionChatState = QuestionChatState.READY) = QuestionChatSnapshot("ask", state, QuestionChatForkKind.FRESH, QuestionChatModel("test", QuestionChatModelSource.PI_DEFAULT), 0, emptyList(), emptyList())
        private fun accepted(id: String, mode: QuestionChatSendMode = QuestionChatSendMode.TURN) = QuestionChatCommandResult.Accepted(QuestionChatSendResponse(id, mode))
    }
}
