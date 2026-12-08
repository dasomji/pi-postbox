package dev.pi.postbox.protocol

import dev.pi.postbox.onboarding.HealthVerificationResult
import dev.pi.postbox.onboarding.PostboxHealthVerifier
import dev.pi.postbox.question.QuestionConnectionState
import dev.pi.postbox.question.QuestionWorkflowViewModel
import dev.pi.postbox.question.questionWorkflowState
import dev.pi.postbox.question.singlePendingQuestion
import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.server.UnifiedQuestionInbox
import dev.pi.postbox.server.VerifiedServerStateStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StateStreamLivenessTest {
    @Test fun heartbeatsAndStateBothExtendTheMonotonicDeadline() = runTest {
        val fixture = Fixture(this)
        try {
            fixture.start()
            fixture.call.state(); runCurrent()
            repeat(6) {
                advanceTimeBy(15_000)
                fixture.call.heartbeat(); runCurrent()
            }
            assertEquals(1, fixture.calls.size)
            advanceTimeBy(44_999); runCurrent()
            assertFalse(fixture.call.cancelled)
            fixture.call.state(); runCurrent()
            advanceTimeBy(44_999); runCurrent()
            assertFalse(fixture.call.cancelled)
            assertEquals(0, fixture.probes)
        } finally { fixture.stream.close(); runCurrent() }
    }

    @Test fun silenceCancelsTheCallRetainsStateAndReconnectsWithANewWatchdog() = runTest {
        val fixture = Fixture(this)
        try {
            fixture.start()
            fixture.call.state(); fixture.call.heartbeat(); runCurrent()
            val stalled = fixture.call
            advanceTimeBy(44_999); runCurrent()
            assertFalse(stalled.cancelled)
            advanceTimeBy(1); runCurrent()
            assertTrue(stalled.cancelled)
            assertTrue(stalled.closed)
            val offline = fixture.seen.last() as PostboxStateStreamStatus.Reconnecting
            assertTrue(offline.reason.contains("timed out"))
            assertEquals("same-id", offline.latestState!!.requests.single().requestId)
            advanceTimeBy(999); runCurrent(); assertEquals(1, fixture.calls.size)
            advanceTimeBy(1); runCurrent(); assertEquals(2, fixture.calls.size)
            fixture.call.state(); fixture.call.heartbeat(); runCurrent()
            assertTrue(fixture.seen.last() is PostboxStateStreamStatus.Connected)
            advanceTimeBy(44_999); runCurrent()
            assertFalse(fixture.call.cancelled)
        } finally { fixture.stream.close(); runCurrent() }
    }

    @Test fun legacyCommentsKeepFullLivenessProtectionWithoutHealthProbes() = runTest {
        val fixture = Fixture(this)
        try {
            fixture.start(); fixture.call.state(); fixture.call.comment(); runCurrent()
            repeat(12) {
                advanceTimeBy(15_000)
                fixture.call.comment(); runCurrent()
            }
            assertEquals(1, fixture.calls.size)
            assertEquals(0, fixture.probes)
            assertTrue(fixture.seen.last() is PostboxStateStreamStatus.Connected)
            advanceTimeBy(44_999); runCurrent(); assertFalse(fixture.call.cancelled)
            advanceTimeBy(1); runCurrent()
            assertTrue(fixture.call.cancelled)
            assertTrue(fixture.seen.last() is PostboxStateStreamStatus.Reconnecting)
            assertEquals(0, fixture.probes)
        } finally { fixture.stream.close(); runCurrent() }
    }

    @Test fun misclassifiedSilentServerReconnectsAfterBoundedLegacyGraceEvenWithStateActivity() = runTest {
        val fixture = Fixture(this)
        try {
            fixture.start(); fixture.call.state(); runCurrent()
            advanceTimeBy(45_000); runCurrent()
            assertEquals(1, fixture.probes)
            assertTrue(fixture.seen.last() is PostboxStateStreamStatus.Connected)
            // State traffic cannot indefinitely renew an already granted exemption.
            advanceTimeBy(120_000); fixture.call.state(); runCurrent()
            advanceTimeBy(59_999); runCurrent(); assertFalse(fixture.call.cancelled)
            advanceTimeBy(1); runCurrent(); assertTrue(fixture.call.cancelled)
            assertEquals(1, fixture.probes)
            advanceTimeBy(1_000); runCurrent()
            assertEquals(2, fixture.calls.size)
            fixture.call.state(); fixture.call.heartbeat(); runCurrent()
            advanceTimeBy(45_000); runCurrent()
            assertTrue(fixture.call.cancelled)
            assertEquals(1, fixture.probes)
        } finally { fixture.stream.close(); runCurrent() }
    }

    @Test fun heartbeatOrCommentEndsTheLegacyGraceAndRestoresTheSilenceBound() = runTest {
        for (comment in listOf(false, true)) {
            val fixture = Fixture(this)
            try {
                fixture.start(); fixture.call.state(); runCurrent()
                advanceTimeBy(45_000); runCurrent()
                assertEquals(1, fixture.probes)
                if (comment) fixture.call.comment() else fixture.call.heartbeat()
                runCurrent()
                advanceTimeBy(45_000); runCurrent()
                assertTrue(fixture.call.cancelled)
                assertEquals(1, fixture.probes)
            } finally { fixture.stream.close(); runCurrent() }
        }
    }

    @Test fun failedOrHungLegacyProbeEntersReconnectWithoutFlappingDuringProbe() = runTest {
        var probeCancelled = false
        val fixture = Fixture(this, probe = { try { awaitCancellation() } finally { probeCancelled = true } })
        try {
            fixture.start(); fixture.call.state(); runCurrent()
            advanceTimeBy(45_000); runCurrent()
            assertEquals(1, fixture.probes)
            assertTrue(fixture.seen.last() is PostboxStateStreamStatus.Connected)
            advanceTimeBy(3_999); runCurrent(); assertFalse(fixture.call.cancelled)
            advanceTimeBy(1); runCurrent()
            assertTrue(probeCancelled)
            assertTrue(fixture.call.cancelled)
            assertTrue(fixture.seen.last() is PostboxStateStreamStatus.Reconnecting)
        } finally { fixture.stream.close(); runCurrent() }

        val rejected = Fixture(this, probe = { throw IOException("health unavailable") })
        try {
            rejected.start(); rejected.call.state(); runCurrent()
            advanceTimeBy(45_000); runCurrent()
            assertTrue(rejected.call.cancelled)
            assertTrue(rejected.seen.last() is PostboxStateStreamStatus.Reconnecting)
        } finally { rejected.stream.close(); runCurrent() }
    }

    @Test fun lateLegacyProbeCannotDisarmAfterHeartbeatOrPublishAfterClose() = runTest {
        val release = CompletableDeferred<Unit>()
        val fixture = Fixture(this, probe = { withContext(NonCancellable) { release.await() } })
        try {
            fixture.start(); fixture.call.state(); runCurrent()
            advanceTimeBy(45_000); runCurrent()
            fixture.call.heartbeat(); runCurrent()
            release.complete(Unit); runCurrent()
            advanceTimeBy(45_000); runCurrent()
            assertTrue(fixture.call.cancelled)
        } finally { fixture.stream.close(); runCurrent() }

        var cancelled = false
        val closing = Fixture(this, probe = { try { awaitCancellation() } finally { cancelled = true } })
        closing.start(); closing.call.state(); runCurrent()
        advanceTimeBy(45_000); runCurrent()
        closing.stream.close(); runCurrent()
        assertTrue(cancelled)
        val statuses = closing.seen.size
        advanceTimeBy(120_000); runCurrent()
        assertEquals(statuses, closing.seen.size)
        assertEquals(1, closing.calls.size)
    }

    @Test fun keepalivesCannotExtendInitialStateDeadlineAndUnknownEventsAreNotActivity() = runTest {
        for (comment in listOf(false, true)) {
            val fixture = Fixture(this)
            try {
                fixture.start()
                repeat(3) {
                    advanceTimeBy(15_000)
                    if (comment) fixture.call.comment() else fixture.call.heartbeat()
                    runCurrent()
                }
                assertTrue(fixture.call.cancelled)
                assertEquals(0, fixture.probes)
            } finally { fixture.stream.close(); runCurrent() }
        }

        val unknown = Fixture(this)
        try {
            unknown.start(); unknown.call.state(); unknown.call.heartbeat(); runCurrent()
            advanceTimeBy(30_000)
            unknown.call.line("event: unknown"); unknown.call.line("data: {}"); unknown.call.line("")
            runCurrent()
            advanceTimeBy(15_000); runCurrent()
            assertTrue(unknown.call.cancelled)
        } finally { unknown.stream.close(); runCurrent() }
    }

    @Test fun closeAndImmediateRecreationLeaveNoOldWatchdogsOrReaders() = runTest {
        val fixture = Fixture(this)
        try {
            repeat(3) {
                fixture.start(); fixture.call.state(); fixture.call.heartbeat(); runCurrent()
                advanceTimeBy(30_000); runCurrent()
                fixture.stream.close()
                fixture.stream.start() // Do not wait for the cancelled reader to finish.
                runCurrent()
                assertTrue(fixture.calls.dropLast(1).all { it.closed && it.cancelled })
                fixture.call.state(); fixture.call.heartbeat(); runCurrent()
                advanceTimeBy(15_000); runCurrent()
                assertFalse(fixture.call.cancelled)
                fixture.stream.close(); runCurrent()
            }
            val statuses = fixture.seen.size
            val calls = fixture.calls.size
            advanceTimeBy(180_000); runCurrent()
            assertEquals(statuses, fixture.seen.size)
            assertEquals(calls, fixture.calls.size)
            assertEquals(0, fixture.probes)
        } finally { fixture.stream.close(); runCurrent() }
    }

    @Test fun stalledServerDisablesOnlyItsDecisionsAndKeepsItsDraftWhilePeerStaysConnected() = runTest {
        val a = Fixture(this, "https://a.example/")
        val b = Fixture(this, "https://b.example/")
        val fixtures = listOf(a, b)
        val endpoints = fixtures.map { ConfiguredServer(it.baseUrl) }
        var decisions = 0
        val models = fixtures.map { fixture ->
            val verified = VerifiedServerStateStream(fixture.baseUrl, delegate = fixture.stream,
                verifier = object : PostboxHealthVerifier {
                    override fun verify(baseUrl: String) = HealthVerificationResult.Valid(baseUrl, "pi-postbox",
                        "test-version", GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION, "test-build")
                }, dispatcher = StandardTestDispatcher(testScheduler), retryJitter = { it })
            QuestionWorkflowViewModel(fixture.baseUrl, object : PostboxProtocolClient {
                override suspend fun fetchHealth(): HealthResponse = error("unused")
                override suspend fun fetchState() = snapshot
                override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) { decisions++ }
                override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) { decisions++ }
            }, verified, backgroundScope)
        }
        val inbox = UnifiedQuestionInbox(endpoints.zip(models))
        try {
            models.forEach { it.start(false) }; runCurrent()
            fixtures.forEach { it.call.state(); it.call.heartbeat() }; runCurrent()
            models.forEach { it.selectQuestion("same-id"); it.toggleOption("tailnet") }
            models[0].updateNote("server A draft")
            repeat(3) {
                advanceTimeBy(15_000)
                b.call.heartbeat(); runCurrent()
            }
            assertEquals(QuestionConnectionState.DISCONNECTED, models[0].state.connectionState)
            assertEquals(QuestionConnectionState.CONNECTED, models[1].state.connectionState)
            assertFalse(models[0].state.visibleQuestion!!.connectionAvailable)
            assertFalse(models[0].state.visibleQuestion!!.canSubmit)
            models[0].submitAnswer(); models[0].cancelQuestion(); runCurrent()
            assertEquals(0, decisions)
            assertEquals("server A draft", models[0].state.visibleQuestion!!.note)
            assertTrue(models[1].state.visibleQuestion!!.canSubmit)
            assertTrue(inbox.state.pendingQuestions.single { it.requestId == endpoints[1].key("same-id") }.decisionAvailable)
            advanceTimeBy(1_000); runCurrent()
            a.call.state(); a.call.heartbeat(); runCurrent()
            assertEquals(QuestionConnectionState.CONNECTED, models[0].state.connectionState)
            assertEquals("server A draft", models[0].state.visibleQuestion!!.note)
            assertTrue(models[0].state.visibleQuestion!!.canSubmit)
        } finally { inbox.dispose(); runCurrent() }
    }
}

private val snapshot = questionWorkflowState(listOf(singlePendingQuestion("same-id")))
private val snapshotJson = Json { encodeDefaults = true }.encodeToString(StateSnapshot.serializer(), snapshot)

/** No sockets or wall-clock scheduling: cancellation unblocks the same reader as OkHttp's cancel. */
@OptIn(ExperimentalCoroutinesApi::class)
private class Fixture(
    private val test: TestScope,
    val baseUrl: String = "https://postbox.example/",
    probe: suspend () -> Unit = {}
) {
    val calls = mutableListOf<FakeStateCall>()
    val call get() = calls.last()
    var probes = 0
    val stream = OkHttpPostboxStateStream(baseUrl,
        newCall = { request ->
            assertEquals("/api/state/events", request.url.encodedPath)
            assertEquals(GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION,
                request.header(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER))
            FakeStateCall().also { calls += it }
        }, reconnectDelayMs = 1_000, compatibilityGate = ProtocolCompatibilityGate(),
        dispatcher = StandardTestDispatcher(test.testScheduler), monotonicTimeMs = { test.testScheduler.currentTime },
        probeHealth = { probes++; probe() })
    val seen = mutableListOf<PostboxStateStreamStatus>()

    init {
        test.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { stream.states.toList(seen) }
    }

    fun start() { stream.start(); test.runCurrent() }
}

private class FakeStateCall : StateStreamCall, StateStreamResponse {
    private val lines = Channel<String>(Channel.UNLIMITED)
    var cancelled = false
        private set
    var closed = false
        private set
    override val code = 200
    override val protocolVersion = GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION
    override suspend fun execute(): StateStreamResponse = this
    override suspend fun readLine(): String? = lines.receive()
    override fun cancel() { cancelled = true; lines.close(IOException("Cancelled")) }
    override fun close() { closed = true }
    fun line(value: String) { lines.trySend(value).getOrThrow() }
    fun comment() { line(": keepalive"); line("") }
    fun heartbeat() { line("event: heartbeat"); line("data: {}"); line("") }
    fun state() { line("event: state"); line("data: $snapshotJson"); line("") }
}
