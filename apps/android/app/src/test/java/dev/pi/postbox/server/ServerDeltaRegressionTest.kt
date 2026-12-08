package dev.pi.postbox.server

import dev.pi.postbox.onboarding.HealthVerificationResult
import dev.pi.postbox.protocol.*
import dev.pi.postbox.question.*
import dev.pi.postbox.testing.MemoryPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerDeltaRegressionTest {
    @Test fun `recoverable mismatch rechecks on refresh and after background foreground`() = runTest {
        val stream = DeltaStream()
        val snapshot = questionWorkflowState(listOf(singlePendingQuestion("id")))
        val model = QuestionWorkflowViewModel("https://mac.example/", DeltaClient { snapshot }, stream, backgroundScope, recoverProtocolMismatch = true)
        model.start(false)
        val mismatch = (ProtocolCompatibilityGate().decide("9.9.9", ProtocolMessageSource.STATE_STREAM) as ProtocolCompatibilityDecision.Incompatible).mismatch
        stream.emit(PostboxStateStreamStatus.IncompatibleProtocol(mismatch))
        assertNotNull(model.state.protocolMismatch)
        model.refreshQuestions(); assertEquals(2, stream.starts)
        model.close(); model.start(false); assertEquals(3, stream.starts)
        stream.emit(PostboxStateStreamStatus.Connected(snapshot))
        assertNull(model.state.protocolMismatch)
        model.toggleOption("tailnet"); assertTrue(model.state.visibleQuestion!!.canSubmit)
        model.dispose()
    }

    @Test fun `alias probes run concurrently and live identities supersede cached identities`() = runTest {
        val candidate = HealthVerificationResult.Valid("https://alias.example/", "pi-postbox", "1", "1", "build", "candidate")
        val a = ConfiguredServer("https://a.example/", instanceId = "candidate")
        val b = ConfiguredServer("https://b.example/", instanceId = "stale")
        val started = mutableSetOf<String>()
        val result = findDuplicateServer(candidate, listOf(a, b), timeoutMs = 100) { url ->
            started += url
            delay(50)
            assertEquals(2, started.size)
            candidate.copy(baseUrl = url, instanceId = if (url == a.id) "different-live-instance" else "candidate")
        }
        assertEquals(b, result)
        assertEquals(50, currentTime)
        val fallback = findDuplicateServer(candidate, listOf(a), timeoutMs = 100) { awaitCancellation() }
        assertEquals(a, fallback)
        assertEquals(150, currentTime)
    }

    @Test fun `corrupt server payload remains recoverable with and without a legacy URL`() {
        for (legacy in listOf<String?>(null, "https://legacy.example/")) {
            val prefs = MemoryPreferences()
            val raw = "{broken-but-recoverable"
            prefs.values["verified_servers"] = raw
            legacy?.let { prefs.values["verified_server_url"] = it }
            val store = SharedPreferencesServerListStore(prefs.preferences)
            assertEquals(legacy?.let { listOf(ConfiguredServer(it)) }.orEmpty(), store.load())
            assertEquals(raw, prefs.values["verified_servers_corrupt_backup"])
            if (legacy == null) assertEquals(raw, prefs.values["verified_servers"])
        }
    }

    @Test fun `answer completion preserves a new selection on the same server another server or queue`() = runTest {
        for (phase in listOf("answer", "refresh")) for (destination in listOf("same", "other", "queue", "away-and-back")) {
            val a = ConfiguredServer("https://mac.example/"); val b = ConfiguredServer("https://host.example/")
            val finish = CompletableDeferred<Unit>()
            var snapshotA = questionWorkflowState(listOf(singlePendingQuestion("answering"), singlePendingQuestion("next")))
            val snapshotB = questionWorkflowState(listOf(singlePendingQuestion("remote")))
            val streams = listOf(DeltaStream(), DeltaStream())
            val clientA = object : DeltaClient({ snapshotA }) {
                override suspend fun fetchState(): StateSnapshot {
                    if (phase == "refresh") finish.await()
                    return snapshotA
                }
                override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {
                    if (phase == "answer") finish.await()
                    snapshotA = snapshotA.copy(requests = snapshotA.requests.filterNot { it.requestId == requestId })
                }
            }
            val models = listOf(
                QuestionWorkflowViewModel(a.id, clientA, streams[0], backgroundScope),
                QuestionWorkflowViewModel(b.id, DeltaClient { snapshotB }, streams[1], backgroundScope)
            )
            models.forEach { it.start(false) }
            streams[0].emit(PostboxStateStreamStatus.Connected(snapshotA)); streams[1].emit(PostboxStateStreamStatus.Connected(snapshotB))
            val inbox = UnifiedQuestionInbox(listOf(a to models[0], b to models[1]))
            inbox.selectQuestion(a.key("answering")); models[0].toggleOption("tailnet"); inbox.submitAnswer()
            when (destination) {
                "same" -> { inbox.selectQuestion(a.key("next")); models[0].updateNote("new draft") }
                "other" -> { inbox.selectQuestion(b.key("remote")); models[1].updateNote("remote draft") }
                "queue" -> inbox.showQueue()
                else -> { inbox.showQueue(); inbox.selectQuestion(a.key("answering")) }
            }
            finish.complete(Unit); runCurrent()
            when (destination) {
                "same" -> {
                    assertEquals(QuestionNavigationSelection.Question(a.key("next")), inbox.state.navigationSelection)
                    assertEquals("new draft", inbox.state.visibleQuestion!!.note)
                }
                "other" -> {
                    assertEquals(QuestionNavigationSelection.Question(b.key("remote")), inbox.state.navigationSelection)
                    assertEquals("remote draft", inbox.state.visibleQuestion!!.note)
                }
                else -> assertEquals(QuestionNavigationSelection.Queue, inbox.state.navigationSelection)
            }
            inbox.dispose()
        }
    }
}

private open class DeltaClient(private val snapshot: () -> StateSnapshot) : PostboxProtocolClient {
    override suspend fun fetchHealth(): HealthResponse = error("unused")
    override suspend fun fetchState() = snapshot()
    override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {}
    override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {}
}
private class DeltaStream : PostboxStateStream {
    private val updates = MutableSharedFlow<PostboxStateStreamStatus>(replay = 1)
    override val states: SharedFlow<PostboxStateStreamStatus> = updates
    var starts = 0
    override fun start() { starts++ }
    override fun close() {}
    suspend fun emit(status: PostboxStateStreamStatus) { updates.emit(status) }
}
