package dev.pi.postbox.questionchat

import dev.pi.postbox.protocol.GeneratedPostboxProtocolContract
import dev.pi.postbox.protocol.POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.POSTBOX_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.protocol.PostboxProtocolMismatchException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QuestionChatTransportTest {
    private val server = MockWebServer()

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun exactActivationUsesEncodedPathAndDecodesSnapshot() = runTest {
        server.enqueue(jsonResponse(chatReadyResponse(requestId = "ask/slash space")))
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        val response = client.activateExact("ask/slash space")

        val request = server.takeRequest(1, TimeUnit.SECONDS) ?: error("Expected activation request")
        assertEquals("POST", request.method)
        assertEquals("/api/requests/ask%2Fslash%20space/chat", request.path)
        assertEquals(GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION, request.getHeader(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER))
        val snapshot = (response as QuestionChatActivationResult.Ready).snapshot
        assertEquals("ask/slash space", snapshot.requestId)
        assertEquals(QuestionChatForkKind.FRESH, snapshot.forkKind)
    }

    @Test
    fun exactActivationRejectsRemovedContextOnlySnapshot() = runTest {
        server.enqueue(jsonResponse(chatReadyResponse(forkKind = "context-only")))
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        try {
            client.activateExact("ask-1")
            fail("Expected context-only snapshot to be rejected")
        } catch (error: QuestionChatTransportException) {
            assertTrue(error.message.orEmpty().contains("fork kind"))
        }
    }

    @Test
    fun activationRejectsForeignProtocolBeforeDecodingErrorBody() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(426)
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, "0.0.1")
                .setBody("""{"protocolVersion":"0.0.1","status":"future-undecodable"}""")
        )

        try {
            OkHttpQuestionChatHttpClient(server.url("/").toString()).activateExact("ask-1")
            fail("Expected protocol mismatch")
        } catch (error: PostboxProtocolMismatchException) {
            assertEquals("0.0.1", error.mismatch.receivedVersion)
        }
    }

    @Test
    fun activationRejectsMissingProtocolEvidenceBeforeTypedDecode() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"future-undecodable"}""")
        )

        try {
            OkHttpQuestionChatHttpClient(server.url("/").toString()).activateExact("ask-1")
            fail("Expected protocol mismatch")
        } catch (error: PostboxProtocolMismatchException) {
            assertEquals(null, error.mismatch.receivedVersion)
        }
    }

    @Test
    fun probeMapsChatNotStartedUnavailableWithoutThrowing() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(chatUnavailableResponse(code = "chat_not_started", message = "Chat has not started."))
        )
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        val response = client.probeSnapshot("ask-1")

        assertTrue(response is QuestionChatProbeResult.NotStarted)
    }

    @Test
    fun sendDecodesTurnAcknowledge() = runTest {
        server.enqueue(jsonResponse("""{"status":"accepted","clientCommandId":"cmd-1","mode":"turn","unknown":"ignored"}"""))
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        val response = client.sendMessage("ask-1", "cmd-1", "Explain this")

        val request = server.takeRequest(1, TimeUnit.SECONDS) ?: error("Expected send request")
        assertEquals("POST", request.method)
        assertEquals("/api/requests/ask-1/chat/messages", request.path)
        assertTrue(request.body.readUtf8().contains("\"message\":\"Explain this\""))
        assertEquals(
            QuestionChatCommandResult.Accepted(
                QuestionChatSendResponse(clientCommandId = "cmd-1", mode = QuestionChatSendMode.TURN)
            ),
            response
        )
    }

    @Test
    fun steerAckAndExplicitSameIdReplayPreserveWirePayload() = runTest {
        repeat(2) { server.enqueue(jsonResponse("""{"status":"accepted","clientCommandId":"same-id","mode":"steer"}""")) }
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())
        repeat(2) {
            val result = client.sendMessage("ask-1", "same-id", "steer text") as QuestionChatCommandResult.Accepted
            assertEquals(QuestionChatSendMode.STEER, result.response.mode)
        }
        val first = server.takeRequest(1, TimeUnit.SECONDS) ?: error("missing request")
        val second = server.takeRequest(1, TimeUnit.SECONDS) ?: error("missing retry")
        assertEquals(first.body.readUtf8(), second.body.readUtf8())
    }

    @Test
    fun disconnectedCommandIsNotAutomaticallyReplayed() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())
        try {
            client.sendMessage("ask-1", "same-id", "text")
            fail("Expected a connection failure")
        } catch (_: java.io.IOException) { /* owner must classify this as ambiguous */ }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun omittedAndFutureAckModesRemainAcceptedWithoutInventingAMode() = runTest {
        for (extra in listOf("", ",\"mode\":\"future-mode\"", ",\"mode\":{}", ",\"mode\":[]")) {
            server.enqueue(jsonResponse("""{"status":"accepted","clientCommandId":"same-id"$extra}"""))
            val response = OkHttpQuestionChatHttpClient(server.url("/").toString()).sendMessage("ask-1", "same-id", "message")
            assertEquals(QuestionChatCommandResult.Accepted(QuestionChatSendResponse("same-id", null)), response)
        }
    }

    @Test
    fun fetchSnapshotReturnsTypedUnavailableResult() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(chatUnavailableResponse(code = "extension_offline", message = "Extension is offline."))
        )
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        val response = client.fetchSnapshot("ask-1")

        assertEquals(
            QuestionChatSnapshotResult.Unavailable(
                QuestionChatAvailabilityError(
                    code = QuestionChatAvailabilityCode.EXTENSION_OFFLINE,
                    message = "Extension is offline."
                )
            ),
            response
        )
    }

    @Test
    fun sendUnavailablePreservesRetryAfterMs() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(
                    """
                        {
                          "protocolVersion": "${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}",
                          "status": "unavailable",
                          "error": {
                            "code": "rate_limited",
                            "message": "Slow down.",
                            "retryAfterMs": 1500
                          }
                        }
                    """.trimIndent()
                )
        )
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        val response = client.sendMessage("ask-1", "cmd-1", "Explain this")

        assertEquals(
            QuestionChatCommandResult.Unavailable(
                QuestionChatAvailabilityError(
                    code = QuestionChatAvailabilityCode.RATE_LIMITED,
                    message = "Slow down.",
                    retryAfterMs = 1500L
                )
            ),
            response
        )
    }

    @Test
    fun stopUnavailablePreservesTypedError() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(chatUnavailableResponse(code = "request_not_pending", message = "Already terminal."))
        )
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        val response = client.stop("ask-1", "cmd-1")

        assertEquals(
            QuestionChatCommandResult.Unavailable(
                QuestionChatAvailabilityError(
                    code = QuestionChatAvailabilityCode.REQUEST_NOT_PENDING,
                    message = "Already terminal."
                )
            ),
            response
        )
    }

    @Test
    fun oversizedAckBodyFailsBeforeDecode() = runTest {
        val tooLargePayload = "x".repeat(QuestionChatTransportLimits.SMALL_JSON_BODY_MAX_BYTES + 1)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody("\"$tooLargePayload\"")
        )
        val client = OkHttpQuestionChatHttpClient(server.url("/").toString())

        try {
            client.sendMessage("ask-1", "cmd-1", "Explain this")
            fail("Expected oversized response to fail")
        } catch (error: QuestionChatTransportException) {
            assertTrue(error.message.orEmpty().contains("too large"))
        }
    }

    @Test
    fun cancellingActivationCancelsTheUnderlyingCall() = runBlocking {
        server.enqueue(
            MockResponse()
                .setSocketPolicy(SocketPolicy.NO_RESPONSE)
        )
        val client = OkHttpQuestionChatHttpClient(
            server.url("/").toString(),
            httpClient = OkHttpClient.Builder().build()
        )

        val job = async {
            client.activateExact("ask-1")
        }
        job.cancel()

        try {
            job.await()
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            // expected
        }
        assertTrue(job.isCancelled)
    }

    @Test
    fun unopenedStreamPreservesTypedUnavailableReasonForReattachment() = runTest {
        server.enqueue(jsonResponse(chatUnavailableResponse("chat_not_started", "relay restarted")).setResponseCode(409))
        val failure = kotlinx.coroutines.CompletableDeferred<Throwable>()
        val connection = OkHttpQuestionChatEventTransport(server.url("/").toString()).open("ask-1") {
            if (it is QuestionChatEventTransportFact.Failure) failure.complete(it.throwable)
        }
        try {
            val error = failure.await() as QuestionChatUnavailableException
            assertEquals(QuestionChatAvailabilityCode.CHAT_NOT_STARTED, error.error.code)
        } finally { connection.close() }
    }

    @Test
    fun eventTransportParsesUtf8CommentsMultilineAndTransportFacts() = runBlocking {
        val startedEvent = chatEventJson(type = "message.started")
        val streamBody = buildString {
            append(": question-chat-connected\r\n\r\n")
            append("event: heartbeat\ndata: {\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\",\"intervalMs\":15000}\n\n")
            append("event: future\ndata: {}\n\n")
            append("data: ")
            append(startedEvent)
            append("\n\n")
            append("event: ignored\r")
            append("data: {\r")
            append("data: \"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\",\"requestId\":\"ask-1\",\"sequence\":2,\"type\":\"assistant.text.delta\",\"messageId\":\"a-1\",\"text\":\"안녕하세요 🌍\"}\r\r")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(streamBody)
        )
        val transport = OkHttpQuestionChatEventTransport(server.url("/").toString())
        val facts = mutableListOf<QuestionChatEventTransportFact>()

        val connection = transport.open("ask-1") { facts += it }
        connection.ready.await()
        connection.join()

        assertTrue(facts.first() is QuestionChatEventTransportFact.Open)
        assertTrue(facts.any { it is QuestionChatEventTransportFact.Event && (it.event as QuestionChatStreamEvent.Event).payload is QuestionChatEvent.MessageStarted })
        assertTrue(facts.any {
            it is QuestionChatEventTransportFact.Event &&
                ((it.event as QuestionChatStreamEvent.Event).payload as? QuestionChatEvent.AssistantTextDelta)?.text == "안녕하세요 🌍"
        })
        assertTrue(facts.last() is QuestionChatEventTransportFact.EndOfStream)
        assertEquals(4, facts.size) // Open, two runtime events, EOF; heartbeat is transport-only.
        val request = server.takeRequest(1, TimeUnit.SECONDS) ?: error("Expected SSE request")
        assertEquals("/api/requests/ask-1/chat/events", request.path)
        assertEquals("text/event-stream", request.getHeader("Accept"))
    }

    @Test
    fun upgradeRequiredEventStreamSurfacesIncompatibleProtocol() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(426)
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, "0.0.1")
                .setBody("""{"protocolVersion":"0.0.1","error":"incompatible_protocol"}""")
        )
        val transport = OkHttpQuestionChatEventTransport(server.url("/").toString())
        val facts = mutableListOf<QuestionChatEventTransportFact>()

        val connection = transport.open("ask-1") { facts += it }
        try {
            connection.ready.await()
            fail("Expected protocol mismatch")
        } catch (error: PostboxProtocolMismatchException) {
            assertEquals("0.0.1", error.mismatch.receivedVersion)
        }
        connection.join()
        assertTrue(facts.any { it is QuestionChatEventTransportFact.IncompatibleProtocol })
        assertFalse(facts.any { it is QuestionChatEventTransportFact.EndOfStream })
    }

    @Test
    fun foreignMidstreamEventStopsBeforeApplyingLaterEvents() = runBlocking {
        val current = chatEventJson(type = "message.started")
        val foreign = current.replace(GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION, "0.0.1")
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody("data: $current\n\ndata: $foreign\n\ndata: $current\n\n")
        )
        val facts = mutableListOf<QuestionChatEventTransportFact>()
        val connection = OkHttpQuestionChatEventTransport(server.url("/").toString()).open("ask-1") { facts += it }

        connection.ready.await()
        connection.join()

        assertEquals(1, facts.filterIsInstance<QuestionChatEventTransportFact.Event>().size)
        assertEquals(1, facts.filterIsInstance<QuestionChatEventTransportFact.IncompatibleProtocol>().size)
        assertFalse(facts.any { it is QuestionChatEventTransportFact.EndOfStream })
    }

    @Test
    fun wrongRequestAndMalformedFramesSurfaceStaleFacts() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(
                    buildString {
                        append("data: {\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\",\"requestId\":\"ask-2\",\"sequence\":1,\"type\":\"message.started\",\"message\":{\"id\":\"a-1\",\"role\":\"assistant\",\"text\":\"\",\"status\":\"streaming\"}}\n\n")
                        append("data: {\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\",\"broken\":true}\n\n")
                    }
                )
        )
        val transport = OkHttpQuestionChatEventTransport(server.url("/").toString())
        val facts = mutableListOf<QuestionChatEventTransportFact>()

        val connection = transport.open("ask-1") { facts += it }
        connection.ready.await()
        connection.join()

        assertEquals(2, facts.filterIsInstance<QuestionChatEventTransportFact.Stale>().size)
        assertFalse(facts.any { it is QuestionChatEventTransportFact.Event })
    }

    @Test
    fun invalidTransportStateSurfacesStaleFactInsteadOfOfflineEvent() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody("data: {\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\",\"requestId\":\"ask-1\",\"type\":\"transport\",\"state\":\"resuming\"}\n\n")
        )
        val transport = OkHttpQuestionChatEventTransport(server.url("/").toString())
        val facts = mutableListOf<QuestionChatEventTransportFact>()

        val connection = transport.open("ask-1") { facts += it }
        connection.ready.await()
        connection.join()

        assertEquals(1, facts.filterIsInstance<QuestionChatEventTransportFact.Stale>().size)
        assertFalse(facts.any { it is QuestionChatEventTransportFact.Event })
        assertTrue(facts.last() is QuestionChatEventTransportFact.EndOfStream)
    }

    @Test
    fun oversizedEventLineSurfacesStaleFactInsteadOfFalseOnlineEvent() = runBlocking {
        val oversized = "x".repeat(QuestionChatTransportLimits.SSE_LINE_MAX_BYTES + 1)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody("data: $oversized\n\n")
        )
        val transport = OkHttpQuestionChatEventTransport(server.url("/").toString())
        val facts = mutableListOf<QuestionChatEventTransportFact>()

        val connection = transport.open("ask-1") { facts += it }
        connection.ready.await()
        connection.join()

        val stale = facts.filterIsInstance<QuestionChatEventTransportFact.Stale>().single()
        assertTrue(stale.throwable.message.orEmpty().contains("line"))
        assertFalse(facts.any { it is QuestionChatEventTransportFact.Event })
        assertTrue(facts.last() is QuestionChatEventTransportFact.EndOfStream)
    }
}

private fun jsonResponse(body: String): MockResponse = MockResponse()
    .setResponseCode(200)
    .setHeader("Content-Type", "application/json; charset=utf-8")
    .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
    .setBody(body.replaceFirst("{", "{\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\","))

private fun chatReadyResponse(
    requestId: String = "ask-1",
    forkKind: String = "fresh"
): String =
    """
        {
          "status": "ready",
          "snapshot": {
            "requestId": "$requestId",
            "state": "ready",
            "forkKind": "$forkKind",
            "model": {
              "id": "anthropic/claude-sonnet-4",
              "source": "postbox-settings"
            },
            "sequence": 0,
            "messages": [],
            "tools": [],
            "unknownField": "ignored"
          }
        }
    """.trimIndent()

private fun chatUnavailableResponse(code: String, message: String): String =
    """
        {
          "protocolVersion": "${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}",
          "status": "unavailable",
          "error": {
            "code": "$code",
            "message": "$message"
          }
        }
    """.trimIndent()

private fun chatEventJson(type: String): String =
    if (type == "message.started") {
        "{" +
            "\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\"," +
            "\"requestId\":\"ask-1\"," +
            "\"sequence\":1," +
            "\"type\":\"message.started\"," +
            "\"message\":{\"id\":\"a-1\",\"role\":\"assistant\",\"text\":\"\",\"status\":\"streaming\"}" +
            "}"
    } else {
        error("Unsupported type $type")
    }
