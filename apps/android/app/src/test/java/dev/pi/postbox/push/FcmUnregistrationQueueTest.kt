package dev.pi.postbox.push

import dev.pi.postbox.protocol.GeneratedPostboxProtocolContract
import dev.pi.postbox.protocol.POSTBOX_PROTOCOL_VERSION_HEADER
import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.testing.MemoryPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class FcmUnregistrationQueueTest {
    @Test fun `offline unregister persists then succeeds later with the original token`() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val version = GeneratedPostboxProtocolContract.SUPPORTED_PROTOCOL_VERSION
            val prefs = MemoryPreferences()
            val queue = FcmUnregistrationQueue(prefs.preferences)
            queue.enqueue(server.url("/").toString(), "original-token")
            server.enqueue(MockResponse().setResponseCode(503).setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, version).setBody("""{"protocolVersion":"$version"}"""))
            queue.retry("rotated-token", now = 1_000)
            assertEquals(1, queue.entries().single().attempts)
            val restored = FcmUnregistrationQueue(prefs.preferences)
            assertEquals("original-token", restored.entries().single().token)
            server.enqueue(MockResponse().setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, version).setBody("""{"ok":true,"service":"pi-postbox","version":"1","protocolVersion":"$version","buildId":"test","profile":{"kind":"development","id":"test"}}"""))
            server.enqueue(MockResponse().setResponseCode(204).setHeader(POSTBOX_PROTOCOL_VERSION_HEADER, version))
            restored.retry("rotated-token", now = 2_000)
            assertTrue(restored.entries().isEmpty())
            server.takeRequest(); server.takeRequest()
            val deletion = server.takeRequest()
            assertEquals("DELETE", deletion.method)
            assertTrue(deletion.body.readUtf8().contains("original-token"))
        } finally { server.shutdown() }
    }
    @Test fun `token queue is excluded from backup and device transfer`() {
        var root = java.io.File(System.getProperty("user.dir")).canonicalFile
        while (!java.io.File(root, "src/main/AndroidManifest.xml").exists()) {
            if (java.io.File(root, "app/src/main/AndroidManifest.xml").exists()) { root = java.io.File(root, "app"); break }
            root = requireNotNull(root.parentFile)
        }
        val backup = java.io.File(root, "src/main/res/xml/backup_rules.xml").readText()
        val transfer = java.io.File(root, "src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(backup.contains("postbox_fcm_unregistrations.xml"))
        assertEquals(2, Regex("postbox_fcm_unregistrations.xml").findAll(transfer).count())
        for (file in listOf("postbox_pending_notifications.xml", "postbox_server_protocol_mismatch.xml")) {
            assertTrue(backup.contains(file))
            assertEquals(2, Regex(Regex.escape(file)).findAll(transfer).count())
        }
    }

    @Test fun `timed out peer remains queued while successful peer is removed and readded server cancels retry`() = runTest {
        val queue = FcmUnregistrationQueue(MemoryPreferences().preferences)
        queue.enqueue("https://sleeping.example/", "token")
        queue.enqueue("https://ready.example/", "token")
        queue.retry("current", now = 1_000, timeoutMs = 100, verifyHealth = {}) { url, _ ->
            if (url.contains("sleeping")) awaitCancellation()
        }
        assertEquals("https://sleeping.example/", queue.entries().single().baseUrl)
        assertEquals(2_000, queue.entries().single().retryAt)
        queue.cancelConfigured(listOf(ConfiguredServer("https://sleeping.example/")))
        assertTrue(queue.entries().isEmpty())
    }
    @Test fun `expired and exhausted deletions are discarded without network work`() = runTest {
        val queue = FcmUnregistrationQueue(MemoryPreferences().preferences)
        queue.enqueue("https://expired.example/", now = 1_000)
        queue.retry("token", now = 1_000 + FcmUnregistrationQueue.MAX_AGE_MS, verifyHealth = { error("Expired") }) { _, _ -> error("Expired") }
        assertTrue(queue.entries().isEmpty())
        queue.enqueue("https://failed.example/", now = 1_000)
        repeat(FcmUnregistrationQueue.MAX_ATTEMPTS + 1) { index ->
            queue.retry("token", now = 1_000 + index * 300_000L, verifyHealth = {}) { _, _ -> throw java.io.IOException("offline") }
        }
        assertTrue(queue.entries().isEmpty())
    }
    @Test fun `readding during health skips DELETE and registration waits for any in-flight deletion`() = runTest {
        val queue = FcmUnregistrationQueue(MemoryPreferences().preferences)
        val configured = mutableSetOf<String>()
        val url = "https://readded.example/"
        queue.enqueue(url, now = 1_000)
        queue.retry("token", now = 1_000, configuredServers = { configured }, verifyHealth = { configured.add(url) }) { _, _ -> error("Readded server must not be deleted") }
        assertTrue(queue.entries().isEmpty())
        val deleting = CompletableDeferred<Unit>(); val finishDelete = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val deletion = launch { FcmEndpointOperations.run(url) { deleting.complete(Unit); finishDelete.await(); events += "delete" } }
        deleting.await()
        val registration = launch { FcmEndpointOperations.run(url) { events += "register" } }
        testScheduler.runCurrent()
        assertTrue(events.isEmpty())
        finishDelete.complete(Unit); deletion.join(); registration.join()
        assertEquals(listOf("delete", "register"), events)
    }
    @Test fun `endpoint lock wait does not consume deletion timeout or retry attempt`() = runTest {
        val queue = FcmUnregistrationQueue(MemoryPreferences().preferences)
        val url = "https://waiting.example/"
        queue.enqueue(url, "token", now = 1_000)
        val locked = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val registration = launch { FcmEndpointOperations.run(url) { locked.complete(Unit); release.await() } }
        locked.await()
        var deleted = false
        val retry = launch {
            queue.retry("token", now = 1_000, timeoutMs = 100, verifyHealth = { delay(50) }) { _, _ -> deleted = true }
        }
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(10_000); testScheduler.runCurrent()
        assertFalse(deleted)
        assertFalse(retry.isCompleted)
        assertEquals(0, queue.entries().single().attempts)
        release.complete(Unit); registration.join()
        testScheduler.advanceUntilIdle(); retry.join()
        assertTrue(deleted)
        assertTrue(queue.entries().isEmpty())
    }
}
