package dev.pi.postbox.push

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A re-added endpoint registers only after any DELETE already in flight has finished. */
internal object FcmEndpointOperations {
    private val locks = ConcurrentHashMap<String, Mutex>()
    suspend fun <T> run(baseUrl: String, action: suspend () -> T): T =
        locks.getOrPut(baseUrl) { Mutex() }.withLock { action() }
}
