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
        repeat(3) { f.owner.dispatch(QuestionChatIntent.SendDraft); f.owner.dispatch(QuestionChatIntent.Stop) }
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
        f.transport.event(QuestionChatEvent.Lifecycle("ask", 1, QuestionChatState.READY))
        f.client.stop = { id -> QuestionChatCommandResult.Accepted(QuestionChatStopResponse(id)) }
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(2, f.client.stops.size)
        assertEquals(f.client.stops[0], f.client.stops[1])
        assertEquals(QuestionChatState.READY, f.owner.state.value.session?.snapshot?.state)
    }

    @Test fun finiteRejectionReleasesOperationAndMismatchedAckDoesNot() = runTest {
        val f = Fixture(this)
        f.start()
        f.client.send = { _, _ -> QuestionChatCommandResult.Unavailable(QuestionChatAvailabilityError(QuestionChatAvailabilityCode.RATE_LIMITED, "slow down")) }
        f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.ELABORATE))
        assertNull(f.owner.state.value.pendingCommand)
        f.client.send = { _, _ -> accepted("unrelated-id") }
        f.owner.dispatch(QuestionChatIntent.SendStarter(QuestionChatStarter.ELABORATE))
        assertEquals(QuestionChatCommandPhase.RETRYABLE, f.owner.state.value.pendingCommand?.phase)
    }

    @Test fun eofAndFailureReconnectWithBoundedBackoffAndOnlyOneStream() = runTest {
        val f = Fixture(this)
        f.start()
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        assertEquals(QuestionChatConnectionState.OFFLINE, f.owner.state.value.session?.connection)
        advanceTimeBy(499); runCurrent()
        assertEquals(1, f.transport.connections.size)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, f.transport.connections.size)
        assertEquals(2, f.client.fetches)
        f.transport.fact(QuestionChatEventTransportFact.Failure(IOException()))
        advanceTimeBy(999); runCurrent()
        assertEquals(2, f.transport.connections.size)
        advanceTimeBy(1); runCurrent()
        assertEquals(3, f.transport.connections.size)
        f.transport.fact(QuestionChatEventTransportFact.EndOfStream)
        advanceTimeBy(100_000); runCurrent()
        assertEquals(3, f.transport.connections.size) // exhausted: requires explicit Retry
        assertTrue(f.transport.connections.all { it.closed })
        assertEquals(1, f.transport.maxActive)
        f.owner.dispatch(QuestionChatIntent.Retry)
        assertEquals(4, f.transport.connections.size)
    }

    @Test fun serverLosingTransientRegistrationReattachesBeforeNewStreamAndSnapshot() = runTest {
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
        assertEquals(1, activations)
        assertEquals(QuestionChatConnectionState.ONLINE, f.owner.state.value.session?.connection)
        assertEquals(1, f.transport.maxActive)
        assertTrue(f.client.sends.isEmpty())
    }

    @Test fun streamRejectionAfterRelayRestartReattachesWithoutRequiringSnapshotToOpen() = runTest {
        val f = Fixture(this)
        f.start()
        var activations = 0
        f.client.activate = { activations++; QuestionChatActivationResult.Ready(snapshot()) }
        f.transport.fact(QuestionChatEventTransportFact.Failure(QuestionChatUnavailableException(
            QuestionChatAvailabilityError(QuestionChatAvailabilityCode.CHAT_NOT_STARTED, "relay restarted"))))
        advanceTimeBy(500); runCurrent()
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

    @Test fun configurationPauseRetainsAmbiguousCommandButProcessRecreationDoesNot() = runTest {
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

    private class Fixture(scope: TestScope) {
        val client = Client()
        val transport = Transport()
        val owner = QuestionChatOwner(client, transport, scope.backgroundScope,
            markdownParserDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(scope.testScheduler),
            reconnectDelaysMs = listOf(500, 1_000))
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
