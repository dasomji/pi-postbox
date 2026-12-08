package dev.pi.postbox.push

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FcmRegistrationGuardTest {
    @Test fun `registration queued behind DELETE cannot re-register a removed server`() = runTest {
        val url = "https://removed.example/"
        val configured = mutableSetOf(url)
        val locked = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val deletion = launch { FcmEndpointOperations.run(url) { locked.complete(Unit); release.await(); configured.remove(url) } }
        locked.await()
        val registrar = object : FcmTokenRegistrar {
            override suspend fun register(baseUrl: String, token: String) { error("Removed server cannot receive a token") }
        }
        val registration = launch {
            registerConfiguredToken(url, "token", { configured }, registrar, verifyHealth = { error("Removed server cannot be probed") })
        }
        runCurrent(); release.complete(Unit)
        deletion.join(); registration.join()
    }

    @Test fun `registration rechecks configuration after health before posting token`() = runTest {
        val url = "https://removed.example/"
        val configured = mutableSetOf(url)
        registerConfiguredToken(url, "token", { configured }, object : FcmTokenRegistrar {
            override suspend fun register(baseUrl: String, token: String) { error("Removed during health") }
        }, verifyHealth = { configured.clear() })
    }
}
