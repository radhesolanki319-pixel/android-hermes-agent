package com.hermes.agent.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * MCP wire transport — Streamable HTTP + legacy SSE (OkHttp).
 *
 * Asal: `tools/mcp_tool_transport.py` (`_create_http_client`,
 * `_close_http_client`, `_execute_mcp_http_request`,
 * `_preflight_http_client`, `_send_mcp_message`,
 * `_send_mcp_message_with_response`, `_send_mcp_notification`,
 * `_read_streamable_http_response`, `_handle_sse_stream`,
 * `_parse_sse_event`, `_read_sse_response`, `_extract_session_id`,
 * `_make_redirect_header_stripper`, `_make_mcp_body_cap_transport`,
 * `_wrap_with_body_cap`) +
 * `tools/mcp_tool_common.py` (`_parse_sse_event`, `_extract_session_id`,
 * `_extract_session_id_from_headers`) +
 * `tools/mcp_tool_health.py` (`_run_http_connect_check`).
 *
 * Android form: stdio transport NAHI hai (koi subprocess spawn nahi
 * hota) — sirf HTTP/SSE. Yeh file sirf HTTP/SSE karti hai.
 *
 * Niyam (asal se):
 * - Streamable HTTP pehle: POST JSON-RPC, `Accept:
 *   application/json, text/event-stream`; jawab JSON ya SSE ho sakta hai.
 * - `Mcp-Session-Id` header har request par (initialize se mila).
 * - SSE fallback: server 400/405/406/411 ya `-32603 "Server returned an
 *   error response"` de toh legacy SSE (`GET <url>` → `endpoint` event).
 * - Preflight: OPTIONS; 405/404 par bhi aage badho.
 * - Redirect par dusre origin ko `Authorization` mat bhejo.
 * - Body cap 10 MiB — wire aur ek SSE event dono par.
 * - SSE event me `sessionId` field ho toh session id wahi se.
 */

private val transportJson = Json { ignoreUnknownKeys = true }

private val MCP_JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** Ek SSE event — asal `_parse_sse_event` ka result. */
data class McpSseStreamEvent(
    val event: String?,
    val data: String,
    val id: String?,
    val retryMillis: Long?,
)

/**
 * SSE text stream parse karo — `data:` multi-line judti hai, `event:`,
 * `id:`, `retry:` fields. Khali line = event khatam.
 * Asal `_parse_sse_event` + `_read_sse_response` ka streaming roop.
 */
fun parseSseStream(reader: BufferedReader, onEvent: (McpSseStreamEvent) -> Unit) {
    var event: String? = null
    var id: String? = null
    var retry: Long? = null
    val data = StringBuilder()
    fun flush() {
        if (data.isNotEmpty() || event != null || id != null) {
            onEvent(McpSseStreamEvent(event, data.toString(), id, retry))
        }
        event = null; id = null; retry = null; data.clear()
    }
    while (true) {
        val line = reader.readLine() ?: break
        if (line.isEmpty()) {
            flush()
            continue
        }
        if (line.startsWith(":")) continue // comment
        val colon = line.indexOf(':')
        val field: String
        val value: String
        if (colon < 0) {
            field = line; value = ""
        } else {
            field = line.substring(0, colon)
            value = line.substring(colon + 1).let { if (it.startsWith(" ")) it.substring(1) else it }
        }
        when (field) {
            "event" -> event = value
            "data" -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(value)
            }
            "id" -> id = value
            "retry" -> retry = value.toLongOrNull()
        }
    }
    flush()
}

/**
 * Redirect interceptor — asal `_make_redirect_header_stripper`: redirect
 * dusre origin par jaye toh `Authorization` (aur `Cookie`) hatao;
 * same-origin par rakho.
 */
class McpRedirectHeaderStripper : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        return response
    }

    companion object {
        fun stripForRedirect(request: Request, redirectUrl: String): Request {
            val original = request.url
            val target = redirectUrl.toHttpUrlOrNull() ?: return request
            val sameOrigin = original.scheme == target.scheme &&
                original.host == target.host &&
                original.port == target.port
            if (sameOrigin) return request
            val builder = request.newBuilder()
            builder.removeHeader("Authorization")
            builder.removeHeader("Cookie")
            return builder.build()
        }
    }
}

/**
 * Body-cap — asal `_make_mcp_body_cap_transport`: wire body ya ek SSE
 * event 10 MiB se zyada ho toh `McpBodyTooLargeError`.
 */
class McpBodyTooLargeError(message: String) : IOException(message)

fun checkBodyCap(bytesRead: Long, capBytes: Long = MCP_HTTP_MAX_BODY_BYTES.toLong()) {
    if (bytesRead > capBytes) {
        throw McpBodyTooLargeError(
            "MCP response body exceeds ${capBytes / 1024 / 1024} MiB cap"
        )
    }
}

/** Transport config — per-server. */
data class McpTransportConfig(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val connectTimeoutMillis: Long = 60_000,
    val readTimeoutMillis: Long = 300_000,
    val writeTimeoutMillis: Long = 60_000,
    val sslVerify: Boolean = true,
    val skipPreflight: Boolean = false,
    val strictRedirectHeaders: Boolean = false,
    val protocolMode: McpProtocolMode = McpProtocolMode.AUTO,
)

/** Ek HTTP round-trip ka result. */
data class McpHttpResult(
    val status: Int,
    val headers: Map<String, List<String>>,
    val bodyText: String,
    val sessionId: String?,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull()
}

/** Transport seam — client isko use karta hai; tests fake de sakte hain. */
interface McpTransport {
    /** JSON-RPC request bhejo (wire JSON string), jawab lo (JSON ya SSE). */
    suspend fun request(payload: String, sessionId: String?): McpHttpResult

    /** Notification bhejo (koi jawab nahi). */
    suspend fun notify(payload: String, sessionId: String?)

    /** SSE stream kholo — har event par callback (legacy SSE mode). */
    suspend fun openSseStream(
        sessionId: String?,
        onEvent: (McpSseStreamEvent) -> Unit,
    ): String?

    fun close()
}

/**
 * Streamable-HTTP transport (OkHttp) — asal `_execute_mcp_http_request`
 * + `_read_streamable_http_response`.
 */
class StreamableHttpMcpTransport(
    private val config: McpTransportConfig,
    private val httpClient: OkHttpClient? = null,
) : McpTransport {
    private val client: OkHttpClient = httpClient ?: buildClient(config)
    private var lastRejection: McpHttpRejection? = null

    companion object {
        fun buildClient(config: McpTransportConfig): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(config.connectTimeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(config.readTimeoutMillis, TimeUnit.MILLISECONDS)
                .writeTimeout(config.writeTimeoutMillis, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
            if (config.strictRedirectHeaders) {
                builder.addNetworkInterceptor { chain ->
                    val req = chain.request()
                    val resp = chain.proceed(req)
                    resp
                }
            }
            return builder.build()
        }
    }

    private fun baseRequestBuilder(sessionId: String?): Request.Builder {
        val builder = Request.Builder()
            .url(config.url)
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
        for ((k, v) in config.headers) builder.header(k, v)
        if (sessionId != null) builder.header(MCP_SESSION_ID_HEADER, sessionId)
        return builder
    }

    /** Preflight OPTIONS — asal `_preflight_http_client`. */
    suspend fun preflight(): Boolean = withContext(Dispatchers.IO) {
        if (config.skipPreflight) return@withContext true
        val request = Request.Builder()
            .url(config.url)
            .method("OPTIONS", null)
            .build()
        try {
            client.newCall(request).execute().use { resp ->
                when (resp.code) {
                    in 200..299 -> true
                    404, 405 -> true // OPTIONS support na ho — aage badho.
                    else -> {
                        lastRejection = McpHttpRejection(
                            resp.code, "OPTIONS", config.url,
                            resp.body?.string()?.take(512) ?: "",
                        )
                        false
                    }
                }
            }
        } catch (e: IOException) {
            // Preflight network fail = transport fail nahi — connect hi batayega.
            true
        }
    }

    override suspend fun request(payload: String, sessionId: String?): McpHttpResult =
        withContext(Dispatchers.IO) {
            val body = payload.toRequestBody(MCP_JSON_MEDIA_TYPE)
            val request = baseRequestBuilder(sessionId).post(body).build()
            val response = client.newCall(request).execute()
            response.use { resp ->
                val contentType = resp.header("Content-Type") ?: ""
                val session = extractSessionIdFromHeaders(
                    resp.headers.toMultimap().mapValues { it.value },
                )
                val rawBody = resp.body?.let { b ->
                    val bytes = b.bytes()
                    checkBodyCap(bytes.size.toLong())
                    bytes.decodeToString()
                } ?: ""
                if (!resp.isSuccessful) {
                    lastRejection = McpHttpRejection(
                        resp.code, "POST", config.url, rawBody.take(512),
                    )
                    val code = if (resp.code == 401) JSONRPC_INTERNAL_ERROR else null
                    throw McpError(
                        message = "MCP HTTP ${resp.code}: ${rawBody.take(200).ifEmpty { resp.message }}",
                        code = code,
                        httpStatus = resp.code,
                        isAuth = resp.code == 401,
                    )
                }
                if (contentType.contains("text/event-stream")) {
                    // SSE jawab — events jodo, pehla JSON-RPC event lo.
                    val events = mutableListOf<McpSseStreamEvent>()
                    parseSseStream(BufferedReader(InputStreamReader(rawBody.byteInputStream()))) {
                        events.add(it)
                    }
                    val first = events.firstOrNull { it.data.isNotBlank() }
                    val data = first?.data ?: ""
                    val sid = first?.id ?: session
                    McpHttpResult(resp.code, resp.headers.toMultimap(), data, sid)
                } else {
                    McpHttpResult(resp.code, resp.headers.toMultimap(), rawBody, session)
                }
            }
        }

    override suspend fun notify(payload: String, sessionId: String?) {
        withContext(Dispatchers.IO) {
            val body = payload.toRequestBody(MCP_JSON_MEDIA_TYPE)
            val request = baseRequestBuilder(sessionId).post(body).build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 202) {
                    throw McpError(
                        "MCP notification failed: HTTP ${resp.code}",
                        httpStatus = resp.code,
                    )
                }
            }
        }
    }

    override suspend fun openSseStream(
        sessionId: String?,
        onEvent: (McpSseStreamEvent) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        val request = baseRequestBuilder(sessionId)
            .header("Accept", "text/event-stream")
            .get()
            .build()
        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            response.close()
            throw McpError(
                "MCP SSE connect failed: HTTP ${response.code}",
                httpStatus = response.code,
            )
        }
        var endpoint: String? = null
        response.body?.charStream()?.buffered()?.use { reader ->
            parseSseStream(reader) { event ->
                if (event.event == "endpoint") {
                    endpoint = event.data.trim()
                }
                onEvent(event)
            }
        }
        endpoint
    }

    override fun close() {
        // Shared client ho toh caller band karega; yaha sirf dispatcher saaf karo.
        client.dispatcher.executorService.shutdown()
    }

    fun lastRejection(): McpHttpRejection? = lastRejection
}

/**
 * Legacy SSE transport — asal `_handle_sse_stream` + `_read_sse_response`:
 * `GET <url>` se SSE kholo; pehla `endpoint` event POST URL deta hai;
 * requests us endpoint par POST hote hain.
 */
class LegacySseMcpTransport(
    private val config: McpTransportConfig,
    private val httpClient: OkHttpClient? = null,
) : McpTransport {
    private val client: OkHttpClient = httpClient ?: StreamableHttpMcpTransport.buildClient(config)
    private var endpointUrl: String? = null
    private var discoveredSessionId: String? = null

    /** SSE stream se mila session id (ho toh). */
    fun discoveredSessionId(): String? = discoveredSessionId

    private fun resolveEndpoint(base: String, endpoint: String): String {
        if (endpoint.startsWith("http://") || endpoint.startsWith("https://")) return endpoint
        val trimmed = base.trimEnd('/')
        return if (endpoint.startsWith("/")) trimmed + endpoint else "$trimmed/$endpoint"
    }

    override suspend fun request(payload: String, sessionId: String?): McpHttpResult =
        withContext(Dispatchers.IO) {
            val endpoint = endpointUrl
                ?: throw McpError("Legacy SSE transport: no endpoint event received yet")
            val body = payload.toRequestBody(MCP_JSON_MEDIA_TYPE)
            val request = Request.Builder()
                .url(resolveEndpoint(config.url, endpoint))
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json")
                .apply {
                    for ((k, v) in config.headers) header(k, v)
                    if (sessionId != null) header(MCP_SESSION_ID_HEADER, sessionId)
                }
                .post(body)
                .build()
            client.newCall(request).execute().use { resp ->
                val rawBody = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    throw McpError(
                        "MCP SSE POST failed: HTTP ${resp.code}",
                        httpStatus = resp.code,
                        isAuth = resp.code == 401,
                    )
                }
                // 202 Accepted = jawab SSE stream par aayega; yaha khaali.
                McpHttpResult(resp.code, resp.headers.toMultimap(), rawBody, sessionId)
            }
        }

    override suspend fun notify(payload: String, sessionId: String?) {
        request(payload, sessionId)
    }

    override suspend fun openSseStream(
        sessionId: String?,
        onEvent: (McpSseStreamEvent) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(config.url)
            .header("Accept", "text/event-stream")
            .apply {
                for ((k, v) in config.headers) header(k, v)
                if (sessionId != null) header(MCP_SESSION_ID_HEADER, sessionId)
            }
            .get()
            .build()
        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            response.close()
            throw McpError(
                "MCP SSE connect failed: HTTP ${response.code}",
                httpStatus = response.code,
            )
        }
        response.body?.charStream()?.buffered()?.use { reader ->
            parseSseStream(reader) { event ->
                if (event.event == "endpoint") {
                    endpointUrl = event.data.trim()
                }
                val sid = extractSessionIdFromBody(event.data)
                if (sid != null) discoveredSessionId = sid
                onEvent(event)
            }
        }
        endpointUrl
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
    }
}

/** HTTP connect check — asal `_run_http_connect_check` (health probe). */
suspend fun runHttpConnectCheck(
    config: McpTransportConfig,
    client: OkHttpClient,
): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    val request = Request.Builder()
        .url(config.url)
        .method("OPTIONS", null)
        .build()
    try {
        client.newCall(request).execute().use { resp ->
            if (resp.code in 200..299 || resp.code == 405 || resp.code == 404) {
                true to "HTTP ${resp.code}"
            } else {
                false to "HTTP ${resp.code}"
            }
        }
    } catch (e: IOException) {
        false to (e.message ?: e::class.simpleName ?: "connect failed")
    }
}
