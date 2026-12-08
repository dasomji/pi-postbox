package dev.pi.postbox.push

import dev.pi.postbox.question.questionWorkflowState
import dev.pi.postbox.question.singlePendingQuestion
import org.junit.Assert.assertEquals
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class PrefetchedStateSnapshotCacheTest {
    @Before
    fun clearCache() {
        PrefetchedStateSnapshotCache.clear()
    }

    @After
    fun clearCacheAfter() {
        PrefetchedStateSnapshotCache.clear()
    }

    @Test
    fun `returns the stored snapshot for the same base url while fresh`() {
        val snapshot = questionWorkflowState()
        PrefetchedStateSnapshotCache.store("http://coolify:32187", snapshot, nowMillis = 1_000)

        assertSame(snapshot, PrefetchedStateSnapshotCache.freshSnapshotFor("http://coolify:32187", nowMillis = 30_000))
    }

    @Test
    fun `ignores snapshots stored for another server`() {
        PrefetchedStateSnapshotCache.store("http://coolify:32187", questionWorkflowState(), nowMillis = 1_000)

        assertNull(PrefetchedStateSnapshotCache.freshSnapshotFor("http://other:32187", nowMillis = 2_000))
    }

    @Test
    fun `ignores snapshots older than the freshness window`() {
        PrefetchedStateSnapshotCache.store("http://coolify:32187", questionWorkflowState(), nowMillis = 1_000)

        assertNull(
            PrefetchedStateSnapshotCache.freshSnapshotFor(
                "http://coolify:32187",
                nowMillis = 1_000 + PrefetchedStateSnapshotCache.DEFAULT_MAX_AGE_MILLIS + 1
            )
        )
    }

    @Test
    fun `returns nothing after the cache is cleared`() {
        PrefetchedStateSnapshotCache.store("http://coolify:32187", questionWorkflowState(), nowMillis = 1_000)
        PrefetchedStateSnapshotCache.clear()

        assertNull(PrefetchedStateSnapshotCache.freshSnapshotFor("http://coolify:32187", nowMillis = 2_000))
    }

    @Test
    fun `two server cache entries survive peer updates and removal`() {
        val first = questionWorkflowState(listOf(singlePendingQuestion("same-id", prompt = "Mac")))
        val second = questionWorkflowState(listOf(singlePendingQuestion("same-id", prompt = "Host")))
        PrefetchedStateSnapshotCache.store("https://mac.example/", first, nowMillis = 1_000)
        PrefetchedStateSnapshotCache.store("https://host.example/", second, nowMillis = 1_000)
        assertSame(first, PrefetchedStateSnapshotCache.freshSnapshotFor("https://mac.example/", nowMillis = 2_000))
        assertSame(second, PrefetchedStateSnapshotCache.freshSnapshotFor("https://host.example/", nowMillis = 2_000))
        PrefetchedStateSnapshotCache.remove("https://mac.example/")
        assertNull(PrefetchedStateSnapshotCache.freshSnapshotFor("https://mac.example/", nowMillis = 2_000))
        assertSame(second, PrefetchedStateSnapshotCache.freshSnapshotFor("https://host.example/", nowMillis = 2_000))
    }

    @Test
    fun `resolved push removes the question from cached pending state idempotently`() {
        val baseUrl = "http://coolify:32187"
        PrefetchedStateSnapshotCache.store(
            baseUrl,
            questionWorkflowState(
                requests = listOf(
                    singlePendingQuestion(requestId = "ask-resolved"),
                    singlePendingQuestion(requestId = "ask-still-pending")
                )
            ),
            nowMillis = 1_000
        )

        assertEquals(
            setOf("ask-still-pending"),
            PrefetchedStateSnapshotCache.resolvePendingQuestion(baseUrl, "ask-resolved", nowMillis = 2_000)
        )
        assertEquals(
            setOf("ask-still-pending"),
            PrefetchedStateSnapshotCache.resolvePendingQuestion(baseUrl, "ask-resolved", nowMillis = 3_000)
        )
    }
}
