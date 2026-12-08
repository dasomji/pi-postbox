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
        registrar: FcmTokenRegistrar = OkHttpFcmTokenRegistrar(),
        onProtocolMismatch: (ProtocolMismatch) -> Unit = {}
    ) {
        if (FirebaseApp.getApps(context.applicationContext).isEmpty()) return

        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token -> upload(baseUrl, token, registrar, onProtocolMismatch) }
            .addOnFailureListener { error -> Log.w(TAG, "Unable to obtain FCM token.", error) }
    }

    fun unregisterIfAvailable(context: Context, baseUrl: String) {
        if (FirebaseApp.getApps(context.applicationContext).isEmpty()) return
        FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
            scope.launch { runCatching {
                dev.pi.postbox.protocol.OkHttpPostboxProtocolClient(baseUrl).fetchHealth()
                OkHttpFcmTokenRegistrar().unregister(baseUrl, token)
            } }
        }
    }

    fun uploadAll(servers: List<dev.pi.postbox.server.ConfiguredServer>, token: String) {
        scope.launch { registerTokenWithServers(servers, token) }
    }

    fun upload(
        baseUrl: String,
        token: String,
        registrar: FcmTokenRegistrar = OkHttpFcmTokenRegistrar(),
        onProtocolMismatch: (ProtocolMismatch) -> Unit = {}
    ) {
        scope.launch {
            runCatching {
                dev.pi.postbox.protocol.OkHttpPostboxProtocolClient(baseUrl).fetchHealth()
                registrar.register(baseUrl, token)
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
