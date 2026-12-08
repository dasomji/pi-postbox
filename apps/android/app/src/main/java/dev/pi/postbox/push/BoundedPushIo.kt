package dev.pi.postbox.push

import dev.pi.postbox.protocol.OkHttpPostboxProtocolClient
import dev.pi.postbox.protocol.PostboxProtocolClient
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** A background push must finish inside Firebase's execution window, even behind a stuck proxy. */
internal fun boundedPushHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(3, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .callTimeout(6, TimeUnit.SECONDS)
    .build()

internal fun boundedPushProtocolClient(baseUrl: String): PostboxProtocolClient =
    OkHttpPostboxProtocolClient(baseUrl, client = boundedPushHttpClient())

internal const val PUSH_SERVER_TIMEOUT_MS = 8_000L
