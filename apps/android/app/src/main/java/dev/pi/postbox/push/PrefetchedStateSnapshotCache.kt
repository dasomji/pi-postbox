package dev.pi.postbox.push

import dev.pi.postbox.protocol.StateSnapshot
import dev.pi.postbox.protocol.AskStatus

/**
 * Process-wide handoff of a state snapshot fetched while handling an FCM push, so the question
 * workflow renders current data immediately when the user opens the app from a notification
 * instead of showing the previous visit's stale queue while the first fetch is still in flight.
 */
object PrefetchedStateSnapshotCache {
    const val DEFAULT_MAX_AGE_MILLIS: Long = 2 * 60 * 1000L

    private data class Entry(val baseUrl: String, val snapshot: StateSnapshot, val fetchedAtMillis: Long)

    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun store(baseUrl: String, snapshot: StateSnapshot, nowMillis: Long = System.currentTimeMillis()) {
        entries[baseUrl] = Entry(baseUrl = baseUrl, snapshot = snapshot, fetchedAtMillis = nowMillis)
    }

    @Synchronized
    fun freshSnapshotFor(
        baseUrl: String,
        maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS,
        nowMillis: Long = System.currentTimeMillis()
    ): StateSnapshot? {
        val current = entries[baseUrl] ?: return null
        if (current.baseUrl != baseUrl) return null
        if (nowMillis - current.fetchedAtMillis > maxAgeMillis) return null
        return current.snapshot
    }

    @Synchronized
    fun resolvePendingQuestion(
        baseUrl: String,
        requestId: String,
        maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS,
        nowMillis: Long = System.currentTimeMillis()
    ): Set<String>? {
        val current = entries[baseUrl] ?: return null
        if (current.baseUrl != baseUrl || nowMillis - current.fetchedAtMillis > maxAgeMillis) return null
        val updatedSnapshot = current.snapshot.copy(
            requests = current.snapshot.requests.filterNot { it.requestId == requestId }
        )
        entries[baseUrl] = current.copy(snapshot = updatedSnapshot)
        return updatedSnapshot.requests
            .filter { it.status == AskStatus.PENDING }
            .mapTo(linkedSetOf()) { it.requestId }
    }

    @Synchronized
    fun remove(baseUrl: String) { entries.remove(baseUrl) }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}
