package dev.pi.postbox.protocol

import java.io.Closeable
import java.io.IOException
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response

/** The blocking OkHttp adapter is separate so stream lifecycle tests can use suspendable I/O. */
internal interface StateStreamCall {
    suspend fun execute(): StateStreamResponse
    fun cancel()
}

internal interface StateStreamResponse : Closeable {
    val code: Int
    val protocolVersion: String?
    suspend fun readLine(): String?
}

internal class OkHttpStateStreamCall(factory: Call.Factory, request: Request) : StateStreamCall {
    private val call = factory.newCall(request)
    override suspend fun execute(): StateStreamResponse = OkHttpStateStreamResponse(call.execute())
    override fun cancel() = call.cancel()
}

private class OkHttpStateStreamResponse(private val response: Response) : StateStreamResponse {
    private val source = response.body?.source()
    override val code get() = response.code
    override val protocolVersion get() = response.header(POSTBOX_PROTOCOL_VERSION_HEADER)
    override suspend fun readLine(): String? =
        (source ?: throw IOException("Missing event stream body")).readUtf8Line()
    override fun close() = response.close()
}
