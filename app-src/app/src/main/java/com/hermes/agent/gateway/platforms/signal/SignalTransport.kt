package com.hermes.agent.gateway.platforms.signal

import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

// Signal HTTP transport seam — adapter ka network hissa, alag
// rakha gaya hai (Telegram ke `TelegramApiClient` jaisa).
//
// Asal adapter httpx se seedha baat karta hai; native me yeh
// interface wahi kaam karti hai: health check (GET), JSON-RPC
// (POST), image download (GET bytes), SSE stream (lines).
// Default `OkHttpSignalTransport` hai; fixture test fake
// transport se poora adapter (connect/SSE/send/batch/reactions)
// bina socket ke chalata hai — is sandbox me JVM ka loopback
// TCP blocked hai (`other_tcp: Deny`), isliye live socket test
// yahan nahi chal sakta.

/** SSE stream — ek khula event stream; `readLine()` null = stream band. */
interface SignalEventStream {
    suspend fun readLine(): String?
    fun close()
}

/** Signal daemon se baat karne ka raasta (default OkHttp, test me fake). */
interface SignalTransport {
    suspend fun get(url: String, timeoutSeconds: Long): PlatformHttpResult
    suspend fun postJson(url: String, body: String, timeoutSeconds: Long): PlatformHttpResult
    suspend fun getBytes(url: String): ByteArray
    suspend fun openEventStream(url: String): SignalEventStream
}

/** Asal httpx client ka OkHttp roop. */
class OkHttpSignalTransport(private val http: OkHttpClient) : SignalTransport {
    override suspend fun get(url: String, timeoutSeconds: Long): PlatformHttpResult {
        val client = http.newBuilder()
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        return platformGet(client, url)
    }

    override suspend fun postJson(url: String, body: String, timeoutSeconds: Long): PlatformHttpResult {
        val client = http.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
        return platformPostJson(client, url, body)
    }

    override suspend fun getBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            val data = body.bytes()
            if (data.size > SIGNAL_MAX_ATTACHMENT_SIZE_BYTES) throw IOException("image too large")
            data
        }
    }

    override suspend fun openEventStream(url: String): SignalEventStream {
        val request = Request.Builder().url(url).header("Accept", "text/event-stream").build()
        val call = http.newCall(request)
        val response = withContext(Dispatchers.IO) { call.execute() }
        if (!response.isSuccessful) {
            response.close()
            throw IOException("SSE HTTP ${response.code}")
        }
        return OkHttpSignalEventStream(call, response)
    }
}

private class OkHttpSignalEventStream(
    private val call: Call,
    private val response: Response
) : SignalEventStream {
    private val source = response.body?.source() ?: throw IOException("SSE empty body")

    override suspend fun readLine(): String? = withContext(Dispatchers.IO) { source.readUtf8Line() }

    override fun close() {
        runCatching { call.cancel() }
        runCatching { response.close() }
    }
}
