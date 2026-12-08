package dev.pi.postbox.notification

import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.server.ServerConfigurationLock
import org.junit.Assert.*
import org.junit.Test

class NotificationPostingPolicyTest {
    @Test fun `post and protocol mismatch post refuse removed servers before publishing`() {
        val a = ConfiguredServer("https://mac.example/"); val b = ConfiguredServer("https://host.example/")
        val configured = mutableSetOf(a.id, b.id)
        val policy = NotificationPostingPolicy {
            assertTrue(Thread.holdsLock(ServerConfigurationLock.lock))
            configured.toSet()
        }
        val published = mutableListOf<String>()
        val notification = PendingQuestionNotification(a.key("question"), "New Question", "Private", NotificationTapTarget.OpenQuestion(a.key("question")))
        policy.post(notification) { published += "question" }
        policy.postProtocolMismatch(a) { published += "mismatch" }
        assertEquals(listOf("question", "mismatch"), published)
        synchronized(ServerConfigurationLock.lock) { configured.remove(a.id) }
        policy.post(notification) { error("Removed source must never reach Android posting") }
        policy.postProtocolMismatch(a) { error("Removed source must never write evidence or alert") }
        policy.postProtocolMismatch(b) { published += "peer" }
        assertEquals(listOf("question", "mismatch", "peer"), published)
    }

    @Test fun `mismatch pruning cancels orphan tags and preserves configured and unrelated tags`() {
        val retained = ConfiguredServer("https://host.example/")
        val orphan = "mismatch:${opaqueNotificationKey("https://removed.example/")}"
        val kept = "mismatch:${opaqueNotificationKey(retained.id)}"
        val policy = NotificationPostingPolicy { setOf(retained.id) }
        val cancelled = mutableListOf<String>()
        policy.pruneMismatchTags(setOf(orphan, kept, "ordinary-question", "mismatch-without-prefix"), cancelled::add)
        assertEquals(listOf(orphan), cancelled)
    }
}
