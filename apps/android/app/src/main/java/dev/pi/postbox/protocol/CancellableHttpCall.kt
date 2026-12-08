package dev.pi.postbox.protocol

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class HttpBodyResponse(val code: Int, val headers: Headers, val body: String) {
    val isSuccessful get() = code in 200..299
    fun header(name: String): String? = headers[name]
}

/** Keep cancellation attached until the entire body is consumed, not just until headers arrive. */
internal suspend fun OkHttpClient.awaitBody(request: Request): HttpBodyResponse = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, error: IOException) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
        override fun onResponse(call: Call, response: Response) {
            try {
                val result = response.use { HttpBodyResponse(it.code, it.headers, it.body?.string().orEmpty()) }
                if (continuation.isActive) continuation.resume(result)
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
    })
}
