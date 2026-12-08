package dev.pi.postbox.server

import dev.pi.postbox.onboarding.*
import dev.pi.postbox.protocol.*
import dev.pi.postbox.question.*
import dev.pi.postbox.testing.MemoryPreferences
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ServerRecoveryTest {
    @Test fun `backoff grows with cap jitter and resets after success`() {
        val delays = ServerRetryBackoff { it }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), List(7) { delays.nextDelayMs() })
        delays.reset(); assertEquals(1_000, delays.nextDelayMs())
        assertTrue(ServerRetryBackoff { it / 2 }.nextDelayMs() in 1..1_000)
    }
    @Test fun `incompatible server retries health and workflow automatically recovers on fresh state`() = runTest {
        val mismatch = (ProtocolCompatibilityGate().decide("9.9.9", ProtocolMessageSource.HEALTH) as ProtocolCompatibilityDecision.Incompatible).mismatch
        var checks = 0
        val updates = MutableSharedFlow<PostboxStateStreamStatus>(replay = 1)
        val snapshot = questionWorkflowState(listOf(singlePendingQuestion("same")))
        val stream = VerifiedServerStateStream("https://mac.example/", delegate = object : PostboxStateStream {
            override val states: SharedFlow<PostboxStateStreamStatus> = updates
            override fun start() { updates.tryEmit(PostboxStateStreamStatus.Connected(snapshot)) }
            override fun close() { updates.tryEmit(PostboxStateStreamStatus.Disconnected("closed")) }
        }, verifier = object : PostboxHealthVerifier {
            override fun verify(baseUrl: String): HealthVerificationResult {
                checks++
                return if (checks < 3) HealthVerificationResult.IncompatibleProtocol(mismatch)
                else HealthVerificationResult.Valid(baseUrl, "pi-postbox", "compatible-app", GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION, "new-build")
            }
        }, dispatcher = StandardTestDispatcher(testScheduler), retryJitter = { it })
        val model = QuestionWorkflowViewModel("https://mac.example/", object : PostboxProtocolClient {
            override suspend fun fetchHealth(): HealthResponse = error("unused")
            override suspend fun fetchState() = snapshot
            override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {}
            override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {}
        }, stream, backgroundScope, recoverProtocolMismatch = true)
        model.start(false); runCurrent()
        assertNotNull(model.state.protocolMismatch)
        advanceTimeBy(999); runCurrent(); assertEquals(1, checks)
        advanceTimeBy(1); runCurrent(); assertEquals(2, checks)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(3, checks)
        assertNull(model.state.protocolMismatch)
        assertEquals(QuestionConnectionState.CONNECTED, model.state.connectionState)
        model.toggleOption("tailnet")
        assertTrue(model.state.visibleQuestion!!.canSubmit)
        model.dispose()
    }
    @Test fun `closing during a health check cannot publish late mismatch evidence`() = runTest {
        val mismatch = (ProtocolCompatibilityGate().decide("9.9.9", ProtocolMessageSource.HEALTH) as ProtocolCompatibilityDecision.Incompatible).mismatch
        var reports = 0
        lateinit var stream: VerifiedServerStateStream
        stream = VerifiedServerStateStream("https://removed.example/", delegate = object : PostboxStateStream {
            override val states = MutableSharedFlow<PostboxStateStreamStatus>(replay = 1)
            override fun start() {}
            override fun close() {}
        }, verifier = object : PostboxHealthVerifier {
            override fun verify(baseUrl: String): HealthVerificationResult {
                stream.close()
                return HealthVerificationResult.IncompatibleProtocol(mismatch)
            }
        }, dispatcher = StandardTestDispatcher(testScheduler), onMismatch = { reports++ })
        stream.start(); runCurrent()
        assertEquals(0, reports)
        assertTrue(stream.states.replayCache.last() is PostboxStateStreamStatus.Disconnected)
    }

    @Test fun `corrupt lists unavailable preferences and failed commits never crash and keep safe legacy fallback`() {
        val storage = MemoryPreferences()
        storage.values["verified_server_url"] = "https://mac.example/"
        storage.values["verified_servers"] = "{invalid"
        storage.failWrites = true
        val store = SharedPreferencesServerListStore(storage.preferences)
        assertEquals("https://mac.example/", store.load().single().baseUrl)
        store.save(listOf(ConfiguredServer("https://host.example/")))
        storage.throwReads = true
        assertTrue(store.load().isEmpty())
    }
    @Test fun `server instance identity rejects aliases even for migrated entries lacking cached identity`() = kotlinx.coroutines.runBlocking {
        val candidate = HealthVerificationResult.Valid("https://alias.example/", "pi-postbox", "1", "1", "build", "instance-a")
        val existing = ConfiguredServer("https://original.example/", "Mac")
        val verifier = object : PostboxHealthVerifier {
            override fun verify(baseUrl: String) = candidate.copy(baseUrl = baseUrl)
        }
        assertEquals(existing, findDuplicateServer(candidate, listOf(existing), verifier))
        assertNull(findDuplicateServer(candidate.copy(instanceId = "other"), listOf(existing), verifier))
        assertNull(findDuplicateServer(candidate.copy(instanceId = null), listOf(existing), verifier))
        val store = SharedPreferencesServerListStore(MemoryPreferences().preferences)
        store.save(listOf(existing.copy(instanceId = "instance-a")))
        assertEquals("instance-a", store.load().single().instanceId)
    }
}
