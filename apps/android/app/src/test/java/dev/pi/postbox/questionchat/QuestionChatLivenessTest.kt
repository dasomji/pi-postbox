package dev.pi.postbox.questionchat

import dev.pi.postbox.protocol.GeneratedPostboxProtocolContract
import dev.pi.postbox.protocol.ProtocolCompatibilityGate
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuestionChatLivenessTest {
    @Test fun heartbeatsKeepIdleChatLiveWithoutPublishingOwnerEvents() = runTest {
        val f = Fixture(this)
        try {
            f.open()
            repeat(12) { advanceTimeBy(15_000); f.call.heartbeat(); runCurrent() }
            assertFalse(f.call.cancelled)
            assertEquals(listOf(QuestionChatEventTransportFact.Open), f.facts)
            assertEquals(0, f.probes)
            advanceTimeBy(44_999); runCurrent(); assertFalse(f.call.cancelled)
            advanceTimeBy(1); runCurrent(); assertTrue(f.call.cancelled)
            assertTrue(f.call.closed)
            assertTrue(f.facts.last() is QuestionChatEventTransportFact.Failure)
        } finally { f.close() }
    }

    @Test fun runtimeActivityExtendsButUnknownFramesDoNotExtendSilence() = runTest {
        val f = Fixture(this)
        try {
            f.open(); f.call.heartbeat(); runCurrent()
            advanceTimeBy(30_000); f.call.event(); runCurrent()
            advanceTimeBy(30_000); f.call.heartbeat(99); f.call.event("future"); runCurrent()
            advanceTimeBy(14_999); runCurrent(); assertFalse(f.call.cancelled)
            advanceTimeBy(1); runCurrent(); assertTrue(f.call.cancelled)
        } finally { f.close() }
    }

    @Test fun legacyStreamHasBoundedGraceWithoutFortyFiveSecondFlapping() = runTest {
        val f = Fixture(this)
        try {
            f.open() // Legacy opening comments are consumed by the parser, not keepalives.
            advanceTimeBy(45_000); runCurrent()
            assertEquals(1, f.probes); assertFalse(f.call.cancelled)
            advanceTimeBy(120_000); f.call.event(); runCurrent()
            advanceTimeBy(59_999); runCurrent(); assertFalse(f.call.cancelled)
            advanceTimeBy(1); runCurrent(); assertTrue(f.call.cancelled)
            f.open(); f.call.heartbeat(); runCurrent()
            advanceTimeBy(45_000); runCurrent(); assertTrue(f.call.cancelled)
            assertEquals(1, f.probes)
        } finally { f.close() }
    }

    @Test fun failedOrHungProbeDisconnectsAndCloseCancelsProbe() = runTest {
        for (hung in listOf(false, true)) {
            var cancelled = false
            val f = Fixture(this, probe = {
                try { if (hung) awaitCancellation() else throw IOException("offline") }
                finally { cancelled = true }
            })
            try {
                f.open(); advanceTimeBy(45_000); runCurrent()
                if (hung) { assertFalse(f.call.cancelled); advanceTimeBy(4_000); runCurrent() }
                assertTrue(f.call.cancelled); assertTrue(cancelled)
            } finally { f.close() }
        }
        var cancelled = false
        val closing = Fixture(this, probe = { try { awaitCancellation() } finally { cancelled = true } })
        closing.open(); advanceTimeBy(45_000); runCurrent(); closing.close(); runCurrent()
        assertTrue(cancelled)
        val count = closing.facts.size
        advanceTimeBy(300_000); runCurrent(); assertEquals(count, closing.facts.size)
    }

    @Test fun lateProbeCannotDisarmHeartbeatsOrAReplacementBinding() = runTest {
        val release = CompletableDeferred<Unit>()
        val f = Fixture(this, probe = { withContext(NonCancellable) { release.await() } })
        try {
            f.open(); advanceTimeBy(45_000); runCurrent()
            f.call.heartbeat(); runCurrent(); release.complete(Unit); runCurrent()
            advanceTimeBy(45_000); runCurrent(); assertTrue(f.call.cancelled)
            f.open(); val replacement = f.call
            advanceTimeBy(30_000); replacement.heartbeat(); runCurrent()
            advanceTimeBy(15_000); runCurrent(); assertFalse(replacement.cancelled)
        } finally { f.close() }
    }

    @Test fun timeoutCancelsOnlyItsServerAndDefaultClientPingsHttp2() = runTest {
        assertEquals(15_000, defaultQuestionChatEventHttpClient().pingIntervalMillis)
        val a = Fixture(this, "https://a.example/")
        val b = Fixture(this, "https://b.example/")
        try {
            a.open(); b.open(); a.call.heartbeat(); b.call.heartbeat(); runCurrent()
            repeat(3) { advanceTimeBy(15_000); b.call.heartbeat(); runCurrent() }
            assertTrue(a.call.cancelled); assertFalse(b.call.cancelled)
        } finally { a.close(); b.close() }
    }

    @Test fun watchdogFailureUsesOwnerBackoffAndFreshSnapshotBeforeReturningOnline() = runTest {
        val f = Fixture(this)
        val client = Client()
        val owner = QuestionChatOwner(client, f.transport, backgroundScope,
            markdownParserDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime })
        try {
            owner.dispatch(QuestionChatIntent.SetForeground(true))
            owner.bind(QuestionChatBindingKey("https://chat.example/", "ask")); runCurrent()
            f.call.heartbeat(); runCurrent()
            owner.dispatch(QuestionChatIntent.DraftChanged("keep my draft"))
            assertEquals(1, client.fetches)
            advanceTimeBy(45_000); runCurrent()
            assertEquals(QuestionChatConnectionState.OFFLINE, owner.state.value.session?.connection)
            assertTrue(f.calls.single().cancelled)
            advanceTimeBy(499); runCurrent(); assertEquals(1, f.calls.size)
            advanceTimeBy(1); runCurrent()
            assertEquals(2, f.calls.size); assertEquals(2, client.fetches)
            assertEquals(QuestionChatConnectionState.ONLINE, owner.state.value.session?.connection)
            assertEquals("keep my draft", owner.state.value.draftText)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun heartbeatBeforeRapidEofNeverResetsTheOwnersRetryBudget() = runTest {
        val f = Fixture(this)
        val owner = QuestionChatOwner(Client(), f.transport, backgroundScope,
            markdownParserDispatcher = StandardTestDispatcher(testScheduler),
            reconnectDelaysMs = listOf(500, 1_000), monotonicMillis = { testScheduler.currentTime })
        try {
            owner.dispatch(QuestionChatIntent.SetForeground(true))
            owner.bind(QuestionChatBindingKey("https://chat.example/", "ask")); runCurrent()
            for (wait in listOf(500L, 1_000L)) {
                advanceTimeBy(15_000); f.call.heartbeat(); runCurrent()
                f.call.eof(); runCurrent()
                advanceTimeBy(wait); runCurrent()
            }
            assertEquals(3, f.calls.size)
            advanceTimeBy(15_000); f.call.heartbeat(); runCurrent(); f.call.eof(); runCurrent()
            advanceTimeBy(60_000); runCurrent()
            assertEquals(3, f.calls.size)
            assertEquals(QuestionChatConnectionState.OFFLINE, owner.state.value.session?.connection)
        } finally { owner.close(); runCurrent() }
    }

    private class Client : QuestionChatHttpClient {
        var fetches = 0
        private val snapshot = QuestionChatSnapshot("ask", QuestionChatState.READY, QuestionChatForkKind.FRESH,
            QuestionChatModel("test", QuestionChatModelSource.PI_DEFAULT), 0, emptyList(), emptyList())
        override suspend fun probeSnapshot(requestId: String) = QuestionChatProbeResult.Ready(snapshot)
        override suspend fun activateExact(requestId: String) = QuestionChatActivationResult.Ready(snapshot)
        override suspend fun fetchSnapshot(requestId: String): QuestionChatSnapshotResult {
            fetches++; return QuestionChatSnapshotResult.Ready(snapshot)
        }
        override suspend fun sendMessage(requestId: String, clientCommandId: String, message: String) = error("unused")
        override suspend fun stop(requestId: String, clientCommandId: String) = error("unused")
    }

    private class Fixture(private val test: TestScope, url: String = "https://chat.example/", probe: suspend () -> Unit = {}) {
        val calls = mutableListOf<FakeCall>()
        val call get() = calls.last()
        val facts = mutableListOf<QuestionChatEventTransportFact>()
        var probes = 0
        val transport = OkHttpQuestionChatEventTransport(url, { request ->
            assertEquals("/api/requests/ask/chat/events", request.url.encodedPath)
            FakeCall().also { calls += it }
        }, ProtocolCompatibilityGate(), StandardTestDispatcher(test.testScheduler),
            { test.testScheduler.currentTime }, { probes++; probe() })
        private var connection: QuestionChatEventConnection? = null
        fun open() { connection?.close(); connection = transport.open("ask") { facts += it }; test.runCurrent() }
        fun close() { connection?.close(); test.runCurrent() }
    }

    private class FakeCall : QuestionChatStreamCall, QuestionChatStreamResponse {
        private val frames = Channel<QuestionChatSseFrame>(Channel.UNLIMITED)
        var cancelled = false
        var closed = false
        override val code = 200
        override val protocolVersion = GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION
        override suspend fun execute(): QuestionChatStreamResponse = this
        override suspend fun readFrame(): QuestionChatSseFrame? = frames.receiveCatching().let { it.exceptionOrNull()?.let { e -> throw e }; it.getOrNull() }
        override suspend fun readErrorBody(): String = error("unused")
        override fun cancel() { cancelled = true; frames.close(IOException("Cancelled")) }
        override fun close() { closed = true }
        fun eof() { frames.close() }
        fun heartbeat(interval: Int = 15_000) { frames.trySend(QuestionChatSseFrame("heartbeat", """{"protocolVersion":"$protocolVersion","intervalMs":$interval}""")) }
        fun event(name: String? = null) { frames.trySend(QuestionChatSseFrame(name, """{"protocolVersion":"$protocolVersion","requestId":"ask","sequence":1,"type":"lifecycle","state":"ready"}""")) }
    }
}
