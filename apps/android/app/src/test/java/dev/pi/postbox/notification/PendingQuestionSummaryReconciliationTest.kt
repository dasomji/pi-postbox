package dev.pi.postbox.notification

import dev.pi.postbox.testing.MemoryPreferences
import dev.pi.postbox.server.ConfiguredServer
import org.junit.Assert.*
import org.junit.Test

class PendingQuestionSummaryReconciliationTest {
    @Test fun `missing summary channel cannot erase a peer and persisted state survives process death`() {
        val storage = MemoryPreferences()
        val a = ConfiguredServer("https://mac.example/"); val b = ConfiguredServer("https://host.example/")
        val ledger = PendingNotificationLedger(storage.preferences)
        ledger.replace(a.id, setOf("same", "second"))
        assertEquals(3, ledger.replace(b.id, setOf("same")).size)
        // No NotificationManager or summary is consulted. Recreate to simulate a killed process.
        val restored = PendingNotificationLedger(storage.preferences)
        assertEquals(setOf(opaqueNotificationKey(b.key("same"))), restored.replace(a.id, emptySet()))
        assertFalse(storage.values.values.toString().contains("https://"))
        assertFalse(storage.values.values.toString().contains("same"))
    }
    @Test fun `resolved snapshots are idempotent and final resolution removes badge source`() {
        val ledger = PendingNotificationLedger(MemoryPreferences().preferences)
        ledger.replace("server", setOf("resolved", "pending"))
        assertEquals(1, ledger.replace("server", setOf("pending")).size)
        assertEquals(1, ledger.replace("server", setOf("pending")).size)
        assertTrue(ledger.replace("server", emptySet()).isEmpty())
    }
    @Test fun `failed preference write retains in-memory peer state`() {
        val storage = MemoryPreferences().also { it.failWrites = true }
        val ledger = PendingNotificationLedger(storage.preferences)
        ledger.replace("a", setOf("same"))
        assertEquals(2, ledger.replace("b", setOf("same")).size)
    }
}
