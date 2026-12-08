package dev.pi.postbox.protocol

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

@OptIn(ExperimentalCoroutinesApi::class)
class PostboxStateStreamTest {
    // Bound blocking HTTP reads inside runCurrent() as well as latch/request waits.
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val server = MockWebServer()

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun stateStreamIgnoresNamedHeartbeatsBetweenStateEvents() = runBlocking {
        val initial = compactJson(representativeStateJson(requestId = "before-heartbeat"))
        val update = compactJson(representativeStateJson(requestId = "after-heartbeat"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(
                    "event: state\ndata: $initial\n\n" +
                        "event: heartbeat\ndata: {\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\"}\n\n" +
                        "event: future-transport-event\ndata: not-state-json\n\n" +
                        "event: state\ndata: $update\n\n"
                )
        )
        val stream = OkHttpPostboxStateStream(baseUrl = server.url("/").toString(), reconnectDelayMs = 60_000L)
        val connectedStates = mutableListOf<PostboxStateStreamStatus.Connected>()
        val collection = launch(start = CoroutineStart.UNDISPATCHED) {
            stream.states.filterIsInstance<PostboxStateStreamStatus.Connected>().take(2).toList(connectedStates)
        }
        try {
            stream.start()
            withTimeout(10.seconds) { collection.join() }
            assertEquals(listOf("before-heartbeat", "after-heartbeat"), connectedStates.map { it.latestState.requests.single().requestId })
            assertTrue(stream.states.replayCache.none { it is PostboxStateStreamStatus.IncompatibleProtocol })
            assertTrue(stream.states.replayCache.none {
                it is PostboxStateStreamStatus.Reconnecting && it.reason.startsWith("Malformed state event")
            })
        } finally {
            stream.close()
        }
    }

    @Test
    fun stateStreamConsumesInitialAndUpdateEventsAsLatestState() = runTest {
        val initial = representativeStateJson(
            timestamp = "2026-06-25T12:00:00.000Z",
            requestId = "ask-initial"
        )
        val update = representativeStateJson(
            timestamp = "2026-06-25T12:00:05.000Z",
            requestId = "ask-update"
        )
        server.enqueue(sseResponse(initial, update))
        val stream = OkHttpPostboxStateStream(
            baseUrl = server.url("/").toString(),
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val connectedStates = mutableListOf<PostboxStateStreamStatus.Connected>()

        val collection = launch(start = CoroutineStart.UNDISPATCHED) {
            stream.states
                .filterIsInstance<PostboxStateStreamStatus.Connected>()
                .take(2)
                .toList(connectedStates)
        }

        try {
            stream.start()
            runCurrent()
            assertTrue("Both state events should have been consumed", collection.isCompleted)

            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/state/events", request.path)
            assertEquals("2026-06-25T12:00:00.000Z", connectedStates[0].latestState.timestamp)
            assertEquals("ask-initial", connectedStates[0].latestState.requests.single().requestId)
            assertEquals("2026-06-25T12:00:05.000Z", connectedStates[1].latestState.timestamp)
            assertEquals("ask-update", connectedStates[1].latestState.requests.single().requestId)
        } finally {
            stream.close()
        }
    }

    @Test
    fun stateStreamRecoversFromMalformedSseEventAndConsumesNextValidState() = runTest {
        val validState = representativeStateJson(
            timestamp = "2026-06-25T12:01:00.000Z",
            requestId = "ask-after-malformed"
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody(
                    "event: state\n" +
                        "data: {\"protocolVersion\":\"${GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION}\",\"broken\":true}\n\n" +
                        "event: state\n" +
                        "data: ${compactJson(validState)}\n\n"
                )
        )
        val stream = OkHttpPostboxStateStream(
            baseUrl = server.url("/").toString(),
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val malformedStatuses = mutableListOf<PostboxStateStreamStatus.Reconnecting>()
        val connectedStates = mutableListOf<PostboxStateStreamStatus.Connected>()

        val malformedCollection = launch(start = CoroutineStart.UNDISPATCHED) {
            stream.states
                .filterIsInstance<PostboxStateStreamStatus.Reconnecting>()
                .filter { it.reason.startsWith("Malformed state event") }
                .take(1)
                .toList(malformedStatuses)
        }
        val connectedCollection = launch(start = CoroutineStart.UNDISPATCHED) {
            stream.states
                .filterIsInstance<PostboxStateStreamStatus.Connected>()
                .take(1)
                .toList(connectedStates)
        }

        try {
            stream.start()
            runCurrent()
            assertTrue("The malformed event should have been observed", malformedCollection.isCompleted)
            assertTrue("The valid event should have been consumed", connectedCollection.isCompleted)

            val request = server.takeRequest()
            assertEquals("/api/state/events", request.path)
            assertEquals(null, malformedStatuses.single().latestState)
            assertEquals("ask-after-malformed", connectedStates.single().latestState.requests.single().requestId)
        } finally {
            stream.close()
        }
    }

    @Test
    fun concurrentStartCallsAreIdempotentAndDoNotBlockCallers() = runTest {
        server.enqueue(sseResponse(representativeStateJson()))
        val dispatcher = CountingDispatcher(StandardTestDispatcher(testScheduler))
        val stream = OkHttpPostboxStateStream(
            baseUrl = server.url("/").toString(),
            reconnectDelayMs = 60_000L,
            dispatcher = dispatcher
        )
        val seen = recordStatuses(stream)
        val threadCount = 8
        val executor = Executors.newFixedThreadPool(threadCount)
        val readyGate = CountDownLatch(threadCount)
        val startGate = CountDownLatch(1)

        try {
            val callers = List(threadCount) {
                executor.submit {
                    readyGate.countDown()
                    startGate.await()
                    stream.start()
                }
            }
            readyGate.await()
            startGate.countDown()
            callers.forEach { it.get() }

            // No stream work can run until this test advances the dispatcher.
            // Every caller must return before even the first HTTP request/status.
            // The JUnit timeout is only a deadlock watchdog, not a latency assertion.
            assertEquals(0, server.requestCount)
            assertTrue(seen.none { it is PostboxStateStreamStatus.Connected })
            assertEquals("Concurrent start() calls should schedule exactly one SSE loop", 1, dispatcher.dispatchCount.get())

            runCurrent()
            assertEquals("Concurrent start() calls should share one SSE loop", 1, server.requestCount)
            assertEquals("/api/state/events", server.takeRequest().path)
            assertEquals(1, seen.filterIsInstance<PostboxStateStreamStatus.Connected>().size)
        } finally {
            executor.shutdownNow()
            stream.close()
        }
    }

    @Test
    fun stateStreamExposesReconnectOrErrorStateWhenSseConnectionFails() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setHeader("Content-Type", "text/plain; charset=utf-8")
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
                .setBody("maintenance")
        )
        val stream = OkHttpPostboxStateStream(
            baseUrl = server.url("/").toString(),
            dispatcher = StandardTestDispatcher(testScheduler)
        )

        try {
            stream.start()
            runCurrent()
            val failedStatus = stream.states.replayCache.first {
                it is PostboxStateStreamStatus.Reconnecting || it is PostboxStateStreamStatus.Disconnected
            }

            val request = server.takeRequest()
            assertEquals("/api/state/events", request.path)
            when (failedStatus) {
                is PostboxStateStreamStatus.Reconnecting -> {
                    assertEquals(null, failedStatus.latestState)
                    assertTrue(failedStatus.reason.contains("503"))
                }
                is PostboxStateStreamStatus.Disconnected -> assertTrue(failedStatus.reason.contains("503"))
                else -> fail("Expected reconnecting or disconnected state, got $failedStatus")
            }
        } finally {
            stream.close()
        }
    }

    @Test
    fun stateStreamReconnectsAfterUnversionedBadGatewayWithoutReportingProtocolMismatch() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(502)
                .setHeader("Content-Type", "text/plain; charset=utf-8")
                .setBody("bad gateway")
        )
        server.enqueue(sseResponse(representativeStateJson(requestId = "ask-after-502")))
        val stream = OkHttpPostboxStateStream(
            baseUrl = server.url("/").toString(),
            reconnectDelayMs = 10L,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val seen = recordStatuses(stream)

        try {
            stream.start()
            runCurrent()
            advanceTimeBy(10)
            runCurrent()
            val connected = seen.filterIsInstance<PostboxStateStreamStatus.Connected>().single()

            assertEquals("ask-after-502", connected.latestState.requests.single().requestId)
            assertEquals("/api/state/events", server.takeRequest().path)
            assertEquals("/api/state/events", server.takeRequest().path)
            assertTrue(seen.none { it is PostboxStateStreamStatus.IncompatibleProtocol })
        } finally {
            stream.close()
        }
    }

    @Test
    fun upgradeRequiredStateStreamStopsWithoutReconnecting() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(426)
                .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, "0.0.1")
                .setBody("""{"protocolVersion":"0.0.1","error":"incompatible_protocol"}""")
        )
        server.enqueue(sseResponse(representativeStateJson()))
        val stream = OkHttpPostboxStateStream(
            baseUrl = server.url("/").toString(),
            reconnectDelayMs = 10L,
            dispatcher = StandardTestDispatcher(testScheduler)
        )

        try {
            stream.start()
            runCurrent()
            val mismatch = stream.states.replayCache.filterIsInstance<PostboxStateStreamStatus.IncompatibleProtocol>().single()
            assertEquals("0.0.1", mismatch.mismatch.receivedVersion)
            assertEquals("/api/state/events", server.takeRequest().path)
            advanceTimeBy(10)
            runCurrent()
            assertEquals("Protocol mismatch must stop the SSE loop before its next retry", 1, server.requestCount)
        } finally {
            stream.close()
        }
    }

    @Test
    fun incompatibleStateEventStopsWithoutReconnecting() = runTest {
        val incompatible = representativeStateJson().replace(
            GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION,
            "0.0.1"
        )
        server.enqueue(sseResponse(incompatible))
        server.enqueue(sseResponse(representativeStateJson()))
        val stream = OkHttpPostboxStateStream(
            baseUrl = server.url("/").toString(),
            reconnectDelayMs = 10L,
            dispatcher = StandardTestDispatcher(testScheduler)
        )

        try {
            stream.start()
            runCurrent()
            val mismatch = stream.states.replayCache.filterIsInstance<PostboxStateStreamStatus.IncompatibleProtocol>().single()
            assertEquals("0.0.1", mismatch.mismatch.receivedVersion)
            assertEquals("/api/state/events", server.takeRequest().path)
            advanceTimeBy(10)
            runCurrent()
            assertEquals("Protocol mismatch must stop the SSE loop before its next retry", 1, server.requestCount)
        } finally {
            stream.close()
        }
    }

    private fun sseResponse(vararg states: String): MockResponse {
        val body = states.joinToString(separator = "") { state ->
            "event: state\ndata: ${compactJson(state)}\n\n"
        }
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream; charset=utf-8")
            .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION)
            .setHeader("Cache-Control", "no-cache")
            .setBody(body)
    }
}

// This wrapper deliberately counts dispatches without implementing Delay:
// the concurrent-start test never advances the stream's retry delay. Tests
// that advance retry time use StandardTestDispatcher directly.
private class CountingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
    val dispatchCount = AtomicInteger()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatchCount.incrementAndGet()
        delegate.dispatch(context, block)
    }
}

/** Records every emitted status; the stream only replays its latest status. */
private fun TestScope.recordStatuses(stream: OkHttpPostboxStateStream): List<PostboxStateStreamStatus> {
    val seen = java.util.Collections.synchronizedList(mutableListOf<PostboxStateStreamStatus>())
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { stream.states.toList(seen) }
    return seen
}
