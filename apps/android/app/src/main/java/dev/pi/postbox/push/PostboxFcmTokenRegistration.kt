package dev.pi.postbox.push

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import dev.pi.postbox.protocol.PostboxProtocolMismatchException
import dev.pi.postbox.protocol.ProtocolMismatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/**
 * Uploads this device's FCM registration token to the verified Postbox server so the server can
 * push new pending questions while the app is closed. A no-op on builds without a
 * google-services.json (Firebase never initializes there).
 */
object PostboxFcmTokenRegistration {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun registerIfAvailable(
        context: Context,
        baseUrl: String,
        registrar: FcmTokenRegistrar = OkHttpFcmTokenRegistrar(client = boundedPushHttpClient()),
        onProtocolMismatch: (ProtocolMismatch) -> Unit = {}
    ) {
        FcmUnregistrationQueue(context).cancelConfigured(dev.pi.postbox.server.SharedPreferencesServerListStore(context.applicationContext).load())
        if (FirebaseApp.getApps(context.applicationContext).isEmpty()) return

        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token -> upload(baseUrl, token, registrar, onProtocolMismatch,
                configuredServers = { dev.pi.postbox.server.SharedPreferencesServerListStore(context.applicationContext).load().mapTo(hashSetOf()) { it.id } }) }
            .addOnFailureListener { error -> Log.w(TAG, "Unable to obtain FCM token.", error) }
    }

    fun unregisterIfAvailable(context: Context, baseUrl: String) {
        val queue = FcmUnregistrationQueue(context)
        queue.enqueue(baseUrl)
        retryUnregistrations(context)
    }

    private var unregistrationRetryJob: kotlinx.coroutines.Job? = null
    @Synchronized
    fun retryUnregistrations(context: Context) {
        if (unregistrationRetryJob?.isActive == true || FirebaseApp.getApps(context.applicationContext).isEmpty()) return
        FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
            synchronized(this) {
                if (unregistrationRetryJob?.isActive == true) return@addOnSuccessListener
                unregistrationRetryJob = scope.launch {
                    val queue = FcmUnregistrationQueue(context.applicationContext)
                    while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                        queue.cancelConfigured(dev.pi.postbox.server.SharedPreferencesServerListStore(context.applicationContext).load())
                        if (queue.entries().isEmpty()) break
                        queue.retry(token, configuredServers = {
                            dev.pi.postbox.server.SharedPreferencesServerListStore(context.applicationContext).load().mapTo(hashSetOf()) { it.id }
                        })
                        val next = queue.entries().minOfOrNull { it.retryAt } ?: break
                        kotlinx.coroutines.delay((next - System.currentTimeMillis()).coerceIn(1_000, 300_000))
                    }
                }
            }
        }
    }

    fun uploadAll(context: Context, servers: List<dev.pi.postbox.server.ConfiguredServer>, token: String) {
        scope.launch { registerTokenWithServers(servers, token, configuredServers = {
            dev.pi.postbox.server.SharedPreferencesServerListStore(context.applicationContext).load().mapTo(hashSetOf()) { it.id }
        }) }
    }

    fun upload(
        baseUrl: String,
        token: String,
        registrar: FcmTokenRegistrar = OkHttpFcmTokenRegistrar(client = boundedPushHttpClient()),
        onProtocolMismatch: (ProtocolMismatch) -> Unit = {},
        configuredServers: () -> Set<String>
    ) {
        scope.launch {
            runCatching {
                registerConfiguredToken(baseUrl, token, configuredServers, registrar)
            }
                .onFailure { error ->
                    if (error is PostboxProtocolMismatchException) {
                        onProtocolMismatch(error.mismatch)
                    }
                    Log.w(TAG, "Unable to register FCM token with Postbox server.", error)
                }
        }
    }

    private const val TAG = "PostboxFcmRegistration"
}
