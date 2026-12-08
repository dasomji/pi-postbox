package dev.pi.postbox.push

import dev.pi.postbox.notification.PendingNotificationLedger
import dev.pi.postbox.notification.opaqueNotificationKey
import dev.pi.postbox.protocol.*
import dev.pi.postbox.question.questionWorkflowState
import dev.pi.postbox.question.singlePendingQuestion
import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.testing.MemoryPreferences
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class PostboxFirebaseMessagingServiceTest {
    private val version = GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION
    private val json = Json { encodeDefaults = true }
    private fun response(body: String) = MockResponse().setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, version).setBody(body)
    private fun health() = """{"ok":true,"service":"pi-postbox","version":"1.0.0","protocolVersion":"$version","buildId":"test","profile":{"kind":"development","id":"test"}}"""
    private fun ready(server: MockWebServer, pending: Boolean = true) {
        server.enqueue(response(health()))
        server.enqueue(response(json.encodeToString(StateSnapshot.serializer(),
            questionWorkflowState(if (pending) listOf(singlePendingQuestion("same")) else emptyList()))))
    }

    @Test fun `stalled peer cannot delay healthy notification and push completes within deadline`() = runBlocking {
        val slow = MockWebServer(); val fast = MockWebServer(); slow.start(); fast.start()
        try {
            slow.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)); ready(fast)
            val a = ConfiguredServer(slow.url("/").toString()); val b = ConfiguredServer(fast.url("/").toString())
            val posted = CompletableDeferred<String>()
            val task = async {
                reconcileMultiServerPush(listOf(a, b), mapOf("type" to TYPE_ASK_CREATED, "requestId" to "same"),
                    clientFactory = { url -> OkHttpPostboxProtocolClient(url, boundedPushHttpClient().newBuilder()
                        .readTimeout(300, TimeUnit.MILLISECONDS).callTimeout(400, TimeUnit.MILLISECONDS).build()) },
                    onSnapshot = { _, _ -> }, onCreated = { source, _ -> posted.complete(source.id) }, serverTimeoutMs = 800)
            }
            assertEquals(b.id, withTimeout(1_000) { posted.await() })
            withTimeout(2_000) { task.await() }
            val bounded = boundedPushHttpClient()
            assertEquals(3_000, bounded.connectTimeoutMillis)
            assertEquals(5_000, bounded.readTimeoutMillis)
            assertEquals(6_000, bounded.callTimeoutMillis)
        } finally { slow.shutdown(); fast.shutdown() }
    }

    @Test fun `deadline cancels socket reads after headers without waiting for call timeout`() = runBlocking {
        val slow = MockWebServer(); val fast = MockWebServer(); slow.start(); fast.start()
        try {
            slow.enqueue(response(health()).throttleBody(1, 100, TimeUnit.MILLISECONDS))
            ready(fast)
            val a = ConfiguredServer(slow.url("/").toString()); val b = ConfiguredServer(fast.url("/").toString())
            val created = java.util.Collections.synchronizedList(mutableListOf<String>())
            val cancelled = CompletableDeferred<Boolean>()
            reconcileMultiServerPush(listOf(a, b), mapOf("type" to TYPE_ASK_CREATED, "requestId" to "same"),
                clientFactory = { url -> OkHttpPostboxProtocolClient(url, boundedPushHttpClient().newBuilder()
                    .readTimeout(30, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
                    .eventListener(object : okhttp3.EventListener() {
                        override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) {
                            if (url == a.id) cancelled.complete(call.isCanceled())
                        }
                    }).build()) },
                serverTimeoutMs = 1_000, onSnapshot = { _, _ -> }, onCreated = { source, _ -> created += source.id })
            assertEquals(listOf(b.id), created)
            assertTrue("The underlying socket call must be cancelled", withTimeout(5_000) { cancelled.await() })
            assertEquals("/healthz", slow.takeRequest(1, TimeUnit.SECONDS)!!.path)
        } finally { slow.shutdown(); fast.shutdown() }
    }

    @Test fun `per-server deadline cancels suspended peer without suppressing a healthy source`() = runBlocking {
        val fast = MockWebServer(); fast.start()
        try {
            ready(fast)
            val posted = CompletableDeferred<Unit>(); val cancelled = CompletableDeferred<Unit>()
            val a = ConfiguredServer("https://sleeping.example/"); val b = ConfiguredServer(fast.url("/").toString())
            withTimeout(1_500) {
                reconcileMultiServerPush(listOf(a, b), mapOf("type" to TYPE_ASK_CREATED, "requestId" to "same"),
                    clientFactory = { url -> if (url == a.id) object : PostboxProtocolClient {
                        override suspend fun fetchHealth(): HealthResponse = try { awaitCancellation() } finally { cancelled.complete(Unit) }
                        override suspend fun fetchState(): StateSnapshot = error("not reached")
                        override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {}
                        override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {}
                    } else boundedPushProtocolClient(url) },
                    onSnapshot = { _, _ -> }, onCreated = { _, _ -> posted.complete(Unit) }, serverTimeoutMs = 200)
            }
            assertTrue(posted.isCompleted); assertTrue(cancelled.isCompleted)
        } finally { fast.shutdown() }
    }

    @Test fun `incompatible and missing evidence report only their source and do not block healthy peers`() = runBlocking {
        for (reported in listOf<String?>("9.9.9", null)) {
            val wrong = MockWebServer(); val good = MockWebServer(); wrong.start(); good.start()
            try {
                val wrongResponse = MockResponse().setBody(if (reported == null) "{}" else """{"protocolVersion":"$reported"}""")
                if (reported != null) wrongResponse.setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, reported)
                wrong.enqueue(wrongResponse)
                ready(good)
                val a = ConfiguredServer(wrong.url("/").toString()); val b = ConfiguredServer(good.url("/").toString())
                val mismatches = java.util.Collections.synchronizedList(mutableListOf<Pair<String, ProtocolMismatch>>())
                val created = java.util.Collections.synchronizedList(mutableListOf<String>())
                reconcileMultiServerPush(listOf(a, b), mapOf("type" to TYPE_ASK_CREATED, "requestId" to "same"),
                    onSnapshot = { _, _ -> }, onCreated = { source, _ -> created += source.id },
                    onMismatch = { source, mismatch -> mismatches += source.id to mismatch })
                assertEquals(listOf(b.id), created)
                assertEquals(a.id, mismatches.single().first)
                assertEquals(reported, mismatches.single().second.receivedVersion)
                assertFalse(mismatches.toString().contains("same"))
            } finally { wrong.shutdown(); good.shutdown() }
        }
    }

    @Test fun `resolved pushes reconcile authoritative source idempotently and retain offline peer`() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val a = ConfiguredServer(server.url("/").toString()); val b = ConfiguredServer("https://offline.example/")
            val ledger = PendingNotificationLedger(MemoryPreferences().preferences) { setOf(a.id, b.id) }
            ledger.replace(a.id, setOf("same")); ledger.replace(b.id, setOf("same"))
            repeat(2) {
                ready(server, pending = false)
                reconcileMultiServerPush(listOf(a), mapOf("type" to TYPE_ASK_RESOLVED, "requestId" to "same"),
                    onSnapshot = { source, snapshot ->
                        assertEquals(setOf(opaqueNotificationKey(b.key("same"))), ledger.replace(source.id, snapshot.requests.map { it.requestId }.toSet()))
                    }, onCreated = { _, _ -> error("Resolved hint cannot post a new notification") })
            }
        } finally { server.shutdown() }
    }
    @Test fun `late snapshots cannot restore cache after server removal wins the lock`() = runBlocking {
        val server = ConfiguredServer("https://mac.example/")
        val snapshot = questionWorkflowState()
        val configured = mutableSetOf(server.id)
        PrefetchedStateSnapshotCache.clear()
        assertTrue(acceptConfiguredPushSnapshot(server, snapshot, { configured }))
        val attempted = java.util.concurrent.CountDownLatch(1)
        var accepted = true
        val late: Thread
        synchronized(dev.pi.postbox.server.ServerConfigurationLock.lock) {
            late = Thread {
                attempted.countDown()
                accepted = acceptConfiguredPushSnapshot(server, snapshot, { configured }) { error("Removed source cannot reconcile notifications") }
            }.also { it.start() }
            assertTrue(attempted.await(5, TimeUnit.SECONDS))
            configured.clear()
            PrefetchedStateSnapshotCache.remove(server.id)
        }
        late.join(5_000)
        assertFalse(late.isAlive)
        assertFalse(accepted)
        assertNull(PrefetchedStateSnapshotCache.freshSnapshotFor(server.id))
        PrefetchedStateSnapshotCache.clear()
    }
}
