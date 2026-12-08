package dev.pi.postbox.push

import dev.pi.postbox.notification.opaqueNotificationKey
import dev.pi.postbox.protocol.*
import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.testing.MemoryPreferences
import org.junit.Assert.*
import org.junit.Test

class ProtocolMismatchEvidenceStoreTest {
    private fun mismatch(version: String?) = (ProtocolCompatibilityGate().decide(version, ProtocolMessageSource.HEALTH)
        as ProtocolCompatibilityDecision.Incompatible).mismatch
    @Test fun `alerts deduplicate per server and evidence while details survive reopening`() {
        val prefs = MemoryPreferences()
        val a = ConfiguredServer("https://mac.example/", "Mac"); val b = ConfiguredServer("https://host.example/", "Host")
        val store = ProtocolMismatchEvidenceStore(prefs.preferences)
        store.save(a, mismatch("9.9.9"))
        assertTrue(store.shouldNotify(a.id))
        store.markNotified(a.id)
        store.save(a, mismatch("9.9.9"))
        assertFalse(store.shouldNotify(a.id))
        store.save(b, mismatch("9.9.9"))
        assertTrue(store.shouldNotify(b.id))
        store.save(a, mismatch(null))
        assertTrue(store.shouldNotify(a.id))
        val reopened = ProtocolMismatchEvidenceStore(prefs.preferences)
        val details = reopened.load(opaqueNotificationKey(a.id))!!
        assertEquals("Mac", details.server.displayName)
        assertEquals(ProtocolMismatchReason.MISSING_VERSION, details.mismatch().reason)
        reopened.remove(a.id)
        assertNull(reopened.load(opaqueNotificationKey(a.id)))
        assertNotNull(reopened.load(opaqueNotificationKey(b.id)))
    }
    @Test fun `healthy recovery rearms an identical mismatch and unchanged retries avoid disk writes`() {
        val prefs = MemoryPreferences()
        val server = ConfiguredServer("https://mac.example/")
        val store = ProtocolMismatchEvidenceStore(prefs.preferences)
        store.save(server, mismatch("9.9.9")); store.markNotified(server.id)
        val writes = prefs.writes
        repeat(10) { store.save(server, mismatch("9.9.9")) }
        assertEquals(writes, prefs.writes)
        store.markCompatible(server.id)
        assertFalse(store.shouldNotify(server.id))
        val compatibleWrites = prefs.writes
        store.markCompatible(server.id)
        assertEquals(compatibleWrites, prefs.writes)
        store.save(server, mismatch("9.9.9"))
        assertTrue(store.shouldNotify(server.id))
        assertFalse(store.load(opaqueNotificationKey(server.id))!!.compatible)
    }
}
