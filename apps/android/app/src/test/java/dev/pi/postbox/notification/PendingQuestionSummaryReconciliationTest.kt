package dev.pi.postbox.notification

import dev.pi.postbox.testing.MemoryPreferences
import dev.pi.postbox.server.ConfiguredServer
import org.junit.Assert.*
import org.junit.Test

class PendingQuestionSummaryReconciliationTest {
    @Test fun `missing summary channel cannot erase a peer and persisted state survives process death`() {
        val storage = MemoryPreferences()
        val a = ConfiguredServer("https://mac.example/"); val b = ConfiguredServer("https://host.example/")
        val ledger = PendingNotificationLedger(storage.preferences) { setOf(a.id, b.id) }
        ledger.replace(a.id, setOf("same", "second"))
        assertEquals(3, ledger.replace(b.id, setOf("same")).size)
        // No NotificationManager or summary is consulted. Recreate to simulate a killed process.
        val restored = PendingNotificationLedger(storage.preferences) { setOf(a.id, b.id) }
        assertEquals(setOf(opaqueNotificationKey(b.key("same"))), restored.replace(a.id, emptySet()))
        assertFalse(storage.values.values.toString().contains("https://"))
        assertFalse(storage.values.values.toString().contains("same"))
    }
    @Test fun `resolved snapshots are idempotent and final resolution removes badge source`() {
        val ledger = PendingNotificationLedger(MemoryPreferences().preferences) { setOf("server") }
        ledger.replace("server", setOf("resolved", "pending"))
        assertEquals(1, ledger.replace("server", setOf("pending")).size)
        assertEquals(1, ledger.replace("server", setOf("pending")).size)
        assertTrue(ledger.replace("server", emptySet()).isEmpty())
    }
    @Test fun `failed preference write retains in-memory peer state`() {
        val storage = MemoryPreferences().also { it.failWrites = true }
        val ledger = PendingNotificationLedger(storage.preferences) { setOf("a", "b") }
        ledger.replace("a", setOf("same"))
        assertEquals(2, ledger.replace("b", setOf("same")).size)
    }
    @Test fun `late snapshots and restored orphan keys are pruned under the configuration lock`() {
        val storage = MemoryPreferences()
        val configured = mutableSetOf("a", "b")
        val ledger = PendingNotificationLedger(storage.preferences) {
            assertTrue(Thread.holdsLock(PendingNotificationLedger.lock))
            configured.toSet()
        }
        ledger.replace("a", setOf("question")); ledger.replace("b", setOf("question"))
        lateinit var lateResult: Set<String>
        val started = java.util.concurrent.CountDownLatch(1)
        val push: Thread
        synchronized(PendingNotificationLedger.lock) {
            push = Thread { started.countDown(); lateResult = ledger.replace("a", setOf("late")) }.also { it.start() }
            assertTrue(started.await(1, java.util.concurrent.TimeUnit.SECONDS))
            configured.remove("a")
        }
        push.join(1_000)
        assertFalse(push.isAlive)
        assertEquals(setOf(opaqueNotificationKey(dev.pi.postbox.server.ServerQuestionKey("b", "question").encoded)), lateResult)
        // A corrupt-list fallback or restore can drop the remaining server without an explicit removal.
        configured.clear()
        val restored = PendingNotificationLedger(storage.preferences) { configured.toSet() }
        assertTrue(restored.replace(null, emptySet()).isEmpty())
    }
}
