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
    }

    @Test fun `timed out peer remains queued while successful peer is removed and readded server cancels retry`() = runTest {
        val queue = FcmUnregistrationQueue(MemoryPreferences().preferences)
        queue.enqueue("https://sleeping.example/", "token")
        queue.enqueue("https://ready.example/", "token")
        queue.retry("current", now = 1_000, timeoutMs = 100) { url, _ ->
            if (url.contains("sleeping")) awaitCancellation()
        }
        assertEquals("https://sleeping.example/", queue.entries().single().baseUrl)
        assertEquals(2_000, queue.entries().single().retryAt)
        queue.cancelConfigured(listOf(ConfiguredServer("https://sleeping.example/")))
        assertTrue(queue.entries().isEmpty())
    }
}
