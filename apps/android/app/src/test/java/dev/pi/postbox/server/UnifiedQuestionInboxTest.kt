package dev.pi.postbox.server

import dev.pi.postbox.protocol.*
import dev.pi.postbox.question.*
import dev.pi.postbox.notification.*
import dev.pi.postbox.push.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedQuestionInboxTest {
    private val version = GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION
    private fun response(body: String) = MockResponse().setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, version).setBody(body)
    private fun stateJson() = kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(StateSnapshot.serializer(), questionWorkflowState(listOf(singlePendingQuestion("same-id"))))
    private fun health(build: String = "a") = """{"ok":true,"service":"pi-postbox","version":"1.0.0","protocolVersion":"$version","buildId":"$build","profile":{"kind":"development","id":"test"}}"""

    @Test fun foregroundRestartsKeepSelectionAndNeverDuplicateServerStreams() = runTest {
        val servers = listOf(ConfiguredServer("https://mac.example/"), ConfiguredServer("https://host.example/"))
        val streams = servers.map { TestStream() }
        val models = servers.mapIndexed { index, server ->
            QuestionWorkflowViewModel(server.baseUrl, object : PostboxProtocolClient {
                override suspend fun fetchHealth(): HealthResponse = error("unused")
                override suspend fun fetchState() = questionWorkflowState(listOf(singlePendingQuestion("same-id")))
                override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {}
                override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {}
            }, streams[index], backgroundScope)
        }
        val inbox = UnifiedQuestionInbox(servers.zip(models))
        inbox.start(); inbox.start()
        streams.forEach { it.emit(PostboxStateStreamStatus.Connected(questionWorkflowState(listOf(singlePendingQuestion("same-id"))))) }
        inbox.selectQuestion(servers[1].key("same-id"))
        repeat(3) {
            inbox.close(); inbox.close()
            assertTrue(streams.all { it.active == 0 })
            inbox.start(); inbox.start()
            assertEquals(QuestionNavigationSelection.Question(servers[1].key("same-id")), inbox.state.navigationSelection)
            assertSame(models[1], inbox.selectedWorkflow)
        }
        assertTrue(streams.all { it.active == 1 && it.maximumActive == 1 && it.starts == 4 })
        inbox.dispose()
        assertTrue(streams.all { it.active == 0 })
    }

    @Test fun twoServersMergeIdenticalIdsRouteAnswersAndIsolateOfflineAndIncompatible() = runTest {
        val first = MockWebServer(); val second = MockWebServer()
        first.start(); second.start()
        try {
            val a = ConfiguredServer(first.url("/").toString(), "Mac")
            val b = ConfiguredServer(second.url("/").toString(), "Host")
            val streams = listOf(TestStream(), TestStream())
            val answers = java.util.Collections.synchronizedList(mutableListOf<String>())
            listOf(first, second).forEachIndexed { index, http ->
                http.dispatcher = object : Dispatcher() {
                    var answered = false
                    override fun dispatch(request: RecordedRequest): MockResponse = when {
                        request.path == "/api/state" -> response(if (answered) kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(StateSnapshot.serializer(), questionWorkflowState(emptyList())) else stateJson())
                        request.path!!.endsWith("/answer") -> { answers += "$index:${request.path}"; answered = true; response("""{"protocolVersion":"$version","ok":true}""") }
                        else -> response("""{"protocolVersion":"$version","error":"question_chat_not_started"}""").setResponseCode(404)
                    }
                }
            }
            val models = listOf(a, b).mapIndexed { index, server ->
                val http = if (index == 0) first else second
                val client = OkHttpPostboxProtocolClient(server.baseUrl)
                val model = QuestionWorkflowViewModel(server.baseUrl, client, streams[index], backgroundScope)
                model.start()
                streams[index].emit(PostboxStateStreamStatus.Connected(client.fetchState()))
                model
            }
            val inbox = UnifiedQuestionInbox(listOf(a to models[0], b to models[1]))
            assertEquals(2, inbox.state.pendingQuestions.size)
            assertEquals(setOf(a.key("same-id"), b.key("same-id")), inbox.state.pendingQuestions.map { it.requestId }.toSet())
            // Equal timestamps tie-break on the server-qualified key, which embeds the random port.
            assertEquals(listOf(a.key("same-id"), b.key("same-id")).sorted(), inbox.state.pendingQuestions.map { it.requestId })
            assertEquals(mapOf(a.key("same-id") to "Mac", b.key("same-id") to "Host"), inbox.state.pendingQuestions.associate { it.requestId to it.serverLabel })
            inbox.selectQuestion(a.key("same-id")); models[0].toggleOption("tailnet"); models[0].updateNote("Mac draft")
            streams[0].emit(PostboxStateStreamStatus.Disconnected("offline"))
            models[0].submitAnswer(); models[0].cancelQuestion()
            assertFalse(inbox.state.visibleQuestion!!.connectionAvailable)
            assertEquals("Mac draft", inbox.state.visibleQuestion!!.note)
            assertNull(inbox.state.terminalMessage)
            inbox.selectQuestion(b.key("same-id")); models[1].toggleOption("tailnet")
            models[1].submitAnswer()
            withContext(Dispatchers.IO) { withTimeout(5_000) { while (models[1].state.visibleQuestion?.isSubmitting == true) delay(10) } }
            assertEquals(listOf("1:/api/requests/same-id/answer"), answers)
            inbox.selectQuestion(a.key("same-id"))
            assertEquals("Mac draft", inbox.state.visibleQuestion!!.note)
            streams[0].emit(PostboxStateStreamStatus.Connected(questionWorkflowState(listOf(singlePendingQuestion("same-id")))))
            assertTrue(inbox.state.visibleQuestion!!.canSubmit)
            val mismatch = (ProtocolCompatibilityGate().decide("9.9.9", ProtocolMessageSource.STATE_STREAM) as ProtocolCompatibilityDecision.Incompatible).mismatch
            streams[0].emit(PostboxStateStreamStatus.IncompatibleProtocol(mismatch))
            assertNull(inbox.state.protocolMismatch)
            assertEquals(QuestionConnectionState.CONNECTED, inbox.state.serverStatuses[1].connection)
            assertEquals(QuestionConnectionState.INCOMPATIBLE_PROTOCOL, inbox.state.serverStatuses[0].connection)
            assertNull(inbox.state.terminalMessage)
            inbox.dispose()
        } finally { first.shutdown(); second.shutdown() }
    }

    @Test fun pushRegistrationAndSourceResolutionUseBothServersAndKeepOtherNotifications() = runTest {
        val first = MockWebServer(); val second = MockWebServer(); first.start(); second.start()
        try {
            val a = ConfiguredServer(first.url("/").toString()); val b = ConfiguredServer(second.url("/").toString())
            listOf(first, second).forEach { it.enqueue(response(health())); it.enqueue(response("").setResponseCode(204)) }
            registerTokenWithServers(listOf(a, b), "token")
            listOf(first, second).forEach {
                assertEquals("/healthz", it.takeRequest(1, TimeUnit.SECONDS)!!.path)
                val request = it.takeRequest(1, TimeUnit.SECONDS)!!
                assertEquals("/api/push/fcm-tokens", request.path)
                assertTrue(request.body.readUtf8().contains("token"))
            }
            first.enqueue(response(health("mac"))); first.enqueue(response(stateJson()))
            second.enqueue(response(health("host"))); second.enqueue(response(stateJson()))
            val notifications = java.util.Collections.synchronizedList(mutableListOf<PendingQuestionNotification>())
            reconcileMultiServerPush(listOf(a, b), mapOf("type" to TYPE_ASK_CREATED, "requestId" to "same-id"),
                onSnapshot = { _, _ -> }, onCreated = { server, notification -> notifications += notification.forServer(server) })
            assertEquals(setOf(a.key("same-id"), b.key("same-id")), notifications.map { it.requestId }.toSet())
            notifications.forEach { notification ->
                assertEquals(notification.requestId, NotificationTapTarget.requestIdFromDeepLinkUri(notification.tapTarget.toDeepLinkUri()))
                val key = ServerQuestionKey.decode(notification.requestId)!!
                assertEquals("same-id", key.requestId)
                assertTrue(key.serverId in setOf(a.id, b.id))
            }
            val ledger = PendingNotificationLedger(dev.pi.postbox.testing.MemoryPreferences().preferences) { setOf(a.id, b.id) }
            ledger.replace(a.id, setOf("same-id")); ledger.replace(b.id, setOf("same-id"))
            assertEquals(setOf(opaqueNotificationKey(b.key("same-id"))), ledger.replace(a.id, emptySet()))
            first.enqueue(response("").setResponseCode(204))
            OkHttpFcmTokenRegistrar().unregister(a.baseUrl, "token")
            first.takeRequest(); first.takeRequest()
            assertEquals("DELETE", first.takeRequest(1, TimeUnit.SECONDS)!!.method)
        } finally { first.shutdown(); second.shutdown() }
    }

    @Test fun answeringAdvancesAcrossServersUsingInstantsRatherThanTimestampText() = runTest {
        val a = ConfiguredServer("https://mac.example/"); val b = ConfiguredServer("https://host.example/")
        val streams = listOf(TestStream(), TestStream())
        lateinit var inbox: UnifiedQuestionInbox
        val models = listOf(a, b).mapIndexed { index, server ->
            var snapshot = questionWorkflowState(if (index == 0) listOf(
                singlePendingQuestion("current").copy(createdAt = "2026-01-01T08:00:00Z"),
                singlePendingQuestion("later").copy(createdAt = "2026-01-01T08:30:00-01:00")
            ) else listOf(singlePendingQuestion("next").copy(createdAt = "2026-01-01T10:00:00+01:00")))
            QuestionWorkflowViewModel(server.baseUrl, object : PostboxProtocolClient {
                override suspend fun fetchHealth(): HealthResponse = error("unused")
                override suspend fun fetchState() = snapshot
                override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {
                    snapshot = snapshot.copy(requests = snapshot.requests.filterNot { it.requestId == requestId })
                }
                override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {}
            }, streams[index], backgroundScope, onAnswerSubmitted = { requestId -> inbox.advanceAfterAnswer(server.key(requestId)) }).also {
                it.start(false); streams[index].emit(PostboxStateStreamStatus.Connected(snapshot))
            }
        }
        inbox = UnifiedQuestionInbox(listOf(a to models[0], b to models[1]))
        assertEquals(listOf(a.key("current"), b.key("next"), a.key("later")), inbox.state.pendingQuestions.map { it.requestId })
        inbox.selectQuestion(a.key("current")); models[0].toggleOption("tailnet"); models[0].submitAnswer()
        assertEquals(b.id, inbox.selectedServer!!.id)
        assertEquals(b.key("next"), inbox.state.visibleQuestion!!.requestId)
        inbox.dispose()
    }

    @Test fun independentHealthStreamsAllowDifferentBuildsAndIsolateIncompatibleServer() = runBlocking {
        val first = MockWebServer(); val second = MockWebServer(); first.start(); second.start()
        val a = VerifiedServerStateStream(first.url("/").toString())
        val b = VerifiedServerStateStream(second.url("/").toString())
        try {
            first.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/healthz") response(health("mac-build"))
                    else response("event: state\ndata: ${stateJson()}\n\n").setHeader("Content-Type", "text/event-stream")
            }
            second.enqueue(response(health("host-build").replace(version, "9.9.9")).setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, "9.9.9"))
            val connected = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { a.states.first { it is PostboxStateStreamStatus.Connected } } }
            val incompatible = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { b.states.first { it is PostboxStateStreamStatus.IncompatibleProtocol } } }
            a.start(); b.start()
            assertTrue(connected.await() is PostboxStateStreamStatus.Connected)
            assertTrue(incompatible.await() is PostboxStateStreamStatus.IncompatibleProtocol)
            assertEquals("mac-build", a.health!!.buildId)
            assertEquals(1, second.requestCount)
        } finally { a.close(); b.close(); first.shutdown(); second.shutdown() }
    }

    @Test fun notificationTapChoosesServerEvenWhenLocalIdsMatch() = runTest {
        val a = ConfiguredServer("https://mac.example/"); val b = ConfiguredServer("https://host.example/")
        val streams = listOf(TestStream(), TestStream())
        val models = listOf(a, b).mapIndexed { index, server ->
            QuestionWorkflowViewModel(server.baseUrl, object : PostboxProtocolClient {
                override suspend fun fetchHealth(): HealthResponse = error("unused")
                override suspend fun fetchState() = questionWorkflowState(listOf(singlePendingQuestion("same-id")))
                override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {}
                override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {}
            }, streams[index], backgroundScope).also { it.start(); streams[index].emit(PostboxStateStreamStatus.Connected(questionWorkflowState(listOf(singlePendingQuestion("same-id"))))) }
        }
        val inbox = UnifiedQuestionInbox(listOf(a to models[0], b to models[1]))
        inbox.openNotification(b.key("same-id"))
        assertEquals(b.baseUrl, inbox.state.baseUrl)
        assertEquals(b.key("same-id"), inbox.state.visibleQuestion!!.requestId)
        assertEquals(QuestionNavigationSelection.Question(b.key("same-id")), inbox.state.navigationSelection)
        inbox.updateServers(listOf(a.copy(label = "Renamed"), b), { error("Existing owners must survive label updates") })
        assertSame(models[1], inbox.selectedWorkflow)
        inbox.updateServers(listOf(b), { error("Removing a peer must retain this owner") })
        assertSame(models[1], inbox.selectedWorkflow)
        assertEquals(b.key("same-id"), inbox.state.visibleQuestion!!.requestId)
        inbox.dispose()
    }
}

private class TestStream : PostboxStateStream {
    private val updates = MutableSharedFlow<PostboxStateStreamStatus>(replay = 1)
    override val states: SharedFlow<PostboxStateStreamStatus> = updates
    var active = 0
    var maximumActive = 0
    var starts = 0
    override fun start() { starts++; active++; maximumActive = maxOf(maximumActive, active) }
    override fun close() { active = 0 }
    suspend fun emit(status: PostboxStateStreamStatus) { updates.emit(status); kotlinx.coroutines.yield() }
}
