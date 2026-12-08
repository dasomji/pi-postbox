package dev.pi.postbox.protocol

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Real sockets for the production adapter, virtual watchdog/retry time; timeouts only bound deadlocks. */
@OptIn(ExperimentalCoroutinesApi::class)
class StateStreamAdapterTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)
    private val version = GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION

    @Test fun watchdogCancelUnblocksTheProductionReaderWithIOExceptionAndReconnects() = runBlocking {
        val server = MockWebServer()
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = streamResponse(heartbeat = true)
        }
        server.start()
        val fixture = WireFixture(server, client, heartbeat = true)
        try {
            fixture.stream.start()
            fixture.awaitConnectedAndRead()
            fixture.scheduler.advanceTimeBy(45_000); fixture.scheduler.runCurrent()
            withTimeout(5_000) { fixture.readFailure.await() }
            val offline = fixture.awaitReconnecting()
            assertTrue(offline.reason.contains("timed out"))
            assertNotNull(offline.latestState)
            assertEquals(1, server.requestCount)
            fixture.scheduler.advanceTimeBy(1_000); fixture.scheduler.runCurrent()
            fixture.awaitConnectedAndRead()
            assertEquals(2, server.requestCount)
        } finally { fixture.close(); server.shutdown(); dispose(client) }
    }

    @Test fun realHealthProbeUsesTheSuppliedStreamClientAndAcceptsHealthyPostbox() = runBlocking {
        val server = MockWebServer()
        val ownClientRequests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            ownClientRequests.incrementAndGet()
            chain.proceed(chain.request().newBuilder().header("X-Stream-Client", "shared").build())
        }.build()
        server.enqueue(response(health()))
        server.start()
        try {
            val probe = stateStreamHealthProbe(server.url("/").toString(), client)
            probe()
            server.enqueue(response(health()))
            probe() // The same closure/client is reusable across subscriptions.
            assertEquals(2, ownClientRequests.get())
            repeat(2) {
                val request = server.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("/healthz", request.path)
                assertEquals("shared", request.getHeader("X-Stream-Client"))
                assertEquals(version, request.getHeader(POSTBOX_CLIENT_PROTOCOL_VERSION_HEADER))
            }
        } finally { server.shutdown(); dispose(client) }
    }

    @Test fun realProbeRejectsFalseOkWrongServiceAndProtocolMismatchAndReconnectsTheStream() = runBlocking {
        for (body in listOf(health(ok = false), health(service = "other"), health(protocol = "9.9.9"))) {
            val server = MockWebServer()
            val ownClientRequests = AtomicInteger()
            val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    ownClientRequests.incrementAndGet()
                    chain.proceed(chain.request().newBuilder().header("X-Stream-Client", "shared").build())
                }.build()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/healthz" -> response(body)
                    else -> streamResponse(heartbeat = false)
                }
            }
            server.start()
            val fixture = WireFixture(server, client, heartbeat = false)
            try {
                fixture.stream.start()
                fixture.awaitConnectedAndRead()
                fixture.scheduler.advanceTimeBy(45_000); fixture.scheduler.runCurrent()
                val offline = fixture.awaitReconnecting()
                assertTrue(offline.reason.contains("timed out"))
                assertNotNull(offline.latestState)
                withTimeout(5_000) { fixture.readFailure.await() }
                assertEquals(2, ownClientRequests.get())
                assertEquals(listOf("/api/state/events", "/healthz"), List(2) {
                    val request = server.takeRequest(5, TimeUnit.SECONDS)!!
                    assertEquals("shared", request.getHeader("X-Stream-Client"))
                    request.path
                })
            } finally { fixture.close(); server.shutdown(); dispose(client) }
        }
    }

    private fun response(body: String) = MockResponse()
        .setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, version).setBody(body)

    private fun streamResponse(heartbeat: Boolean): MockResponse {
        val state = representativeStateJson().lineSequence().joinToString("") { it.trim() }
        val frames = "event: state\ndata: $state\n\n" +
            if (heartbeat) "event: heartbeat\ndata: {}\n\n" else ""
        // Advertise more data than sent, keeping the real response read blocked after the frames.
        return response(frames).setHeader("Content-Type", "text/event-stream")
            .setHeader("Content-Length", Long.MAX_VALUE)
    }

    private fun health(ok: Boolean = true, service: String = "pi-postbox", protocol: String = version) =
        """{"ok":$ok,"service":"$service","version":"test","buildId":"test-build","protocolVersion":"$protocol","profile":{"kind":"development","id":"test"}}"""

    private fun dispose(client: OkHttpClient) {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class WireFixture(server: MockWebServer, client: OkHttpClient, heartbeat: Boolean) {
    val scheduler = TestCoroutineScheduler()
    private val dispatcher = UnconfinedTestDispatcher(scheduler)
    private val statuses = Channel<PostboxStateStreamStatus>(Channel.UNLIMITED)
    private val pendingReads = Channel<Unit>(Channel.UNLIMITED)
    val readFailure = CompletableDeferred<IOException>()
    val stream = OkHttpPostboxStateStream(server.url("/").toString(),
        newCall = { request ->
            IoStateStreamCall(client, request, if (heartbeat) 7 else 4, pendingReads, readFailure)
        }, reconnectDelayMs = 1_000, compatibilityGate = ProtocolCompatibilityGate(),
        dispatcher = dispatcher, monotonicTimeMs = { scheduler.currentTime },
        probeHealth = stateStreamHealthProbe(server.url("/").toString(), client))
    private val collector = CoroutineScope(dispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
        stream.states.collect { statuses.send(it) }
    }

    suspend fun awaitConnectedAndRead() = withTimeout(5_000) {
        while (statuses.receive() !is PostboxStateStreamStatus.Connected) { /* Await authoritative state. */ }
        pendingReads.receive() // Prior frames have been dispatched; the next line is waiting on the socket.
    }

    suspend fun awaitReconnecting(): PostboxStateStreamStatus.Reconnecting = withTimeout(5_000) {
        var status = statuses.receive()
        while (status !is PostboxStateStreamStatus.Reconnecting) status = statuses.receive()
        status
    }

    fun close() { stream.close(); collector.cancel(); scheduler.runCurrent() }
}

/** Only move blocking socket I/O off the virtual scheduler; execute/read/cancel use the real adapter. */
private class IoStateStreamCall(
    client: OkHttpClient,
    request: Request,
    private val pendingReadNumber: Int,
    private val pendingReads: Channel<Unit>,
    private val readFailure: CompletableDeferred<IOException>
) : StateStreamCall {
    private val delegate = OkHttpStateStreamCall(client, request)
    override fun cancel() = delegate.cancel()
    override suspend fun execute(): StateStreamResponse {
        val response = withContext(Dispatchers.IO) { delegate.execute() }
        return object : StateStreamResponse {
            private var reads = 0
            override val code get() = response.code
            override val protocolVersion get() = response.protocolVersion
            override fun close() = response.close()
            override suspend fun readLine(): String? = withContext(Dispatchers.IO) {
                if (++reads == pendingReadNumber) pendingReads.send(Unit)
                try { response.readLine() } catch (error: IOException) {
                    readFailure.complete(error)
                    throw error
                }
            }
        }
    }
}
