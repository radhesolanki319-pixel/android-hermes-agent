package com.hermes.agent.plugins.teamspipeline

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// Microsoft Graph auth + client — asal `tools/microsoft_graph_auth.py` aur
// `tools/microsoft_graph_client.py` ka Android roop (teams_pipeline inhi par
// chalta hai). Token sirf saved settings/Keystore se aata hai; kuch hardcode
// nahi. HTTP transport ek seam hai taaki fixtures fake transport de saken.

const val TEAMS_GRAPH_BASE_URL = "https://graph.microsoft.com/v1.0"
const val TEAMS_GRAPH_AUTHORITY_URL = "https://login.microsoftonline.com"
const val TEAMS_GRAPH_DEFAULT_SCOPE = "https://graph.microsoft.com/.default"
const val TEAMS_GRAPH_TOKEN_SKEW_SECONDS = 120L

open class MicrosoftGraphAuthError(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

class MicrosoftGraphConfigError(message: String) : MicrosoftGraphAuthError(message)

class MicrosoftGraphTokenError(message: String, cause: Throwable? = null) :
    MicrosoftGraphAuthError(message, cause)

open class MicrosoftGraphClientError(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

class MicrosoftGraphAPIError(
    val statusCode: Int,
    val method: String,
    val url: String,
    message: String,
    val retryAfterSeconds: Double? = null,
    val payload: JsonElement? = null,
) : MicrosoftGraphClientError("Microsoft Graph API error $statusCode for $method $url: $message")

/** Ek HTTP request transport seam ke liye (body hamesha bytes me). */
data class TeamsHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TeamsHttpRequest) return false
        return method == other.method && url == other.url && headers == other.headers &&
            (body?.contentHashCode() ?: 0) == (other.body?.contentHashCode() ?: 0)
    }

    override fun hashCode(): Int {
        var result = method.hashCode()
        result = 31 * result + url.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + (body?.contentHashCode() ?: 0)
        return result
    }
}

data class TeamsHttpResponse(
    val statusCode: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun bodyText(): String = body.toString(Charsets.UTF_8)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TeamsHttpResponse) return false
        return statusCode == other.statusCode && headers == other.headers &&
            body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + headers.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }
}

/** Saara Graph/sink HTTP isi seam se jata hai; default OkHttp wala hai. */
fun interface TeamsHttpTransport {
    suspend fun execute(request: TeamsHttpRequest): TeamsHttpResponse
}

/** Default transport: OkHttp, IO dispatcher par blocking call. */
class OkHttpTeamsTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build(),
) : TeamsHttpTransport {
    override suspend fun execute(request: TeamsHttpRequest): TeamsHttpResponse =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(request.url)
            for ((name, value) in request.headers) builder.header(name, value)
            val mediaType = request.headers.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.toMediaType()
            val body = request.body?.toRequestBody(mediaType)
            when (request.method.uppercase()) {
                "GET" -> builder.get()
                "DELETE" -> if (body != null) builder.delete(body) else builder.delete()
                "POST" -> builder.post(body ?: ByteArray(0).toRequestBody(mediaType))
                "PATCH" -> builder.patch(body ?: ByteArray(0).toRequestBody(mediaType))
                "PUT" -> builder.put(body ?: ByteArray(0).toRequestBody(mediaType))
                else -> builder.method(request.method.uppercase(), body)
            }
            client.newCall(builder.build()).execute().use { response ->
                TeamsHttpResponse(
                    statusCode = response.code,
                    headers = response.headers.toMap(),
                    body = response.body?.bytes() ?: ByteArray(0),
                )
            }
        }
}

/** Asal `format_graph_error`: Graph ke error object ko `code: message` banata hai. */
fun teamsFormatGraphError(error: JsonElement?): String? {
    if (error is JsonPrimitive && error.isString) return error.content
    if (error !is JsonObject) return null
    val code = (error["code"] as? JsonPrimitive)?.contentOrNull
    val message = (error["message"] as? JsonPrimitive)?.contentOrNull
    return if (!code.isNullOrEmpty() && !message.isNullOrEmpty()) {
        "$code: $message"
    } else {
        message?.takeIf { it.isNotEmpty() }
    }
}

/** Asal `parse_retry_after_seconds`: numeric ya HTTP-date, 0 par clamp. */
fun teamsParseRetryAfterSeconds(rawValue: String?): Double? {
    val text = rawValue?.trim().orEmpty()
    if (text.isEmpty()) return null
    text.toDoubleOrNull()?.let { return maxOf(0.0, it) }
    return try {
        val date = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME)
        val seconds = date.toInstant().epochSecond - Instant.now().epochSecond
        maxOf(0.0, seconds.toDouble())
    } catch (e: Exception) {
        null
    }
}

/** App-only Graph credentials. Values sirf saved config se aate hain. */
data class GraphCredentials(
    val tenantId: String,
    val clientId: String,
    val clientSecret: String,
    val scope: String = TEAMS_GRAPH_DEFAULT_SCOPE,
    val authorityUrl: String = TEAMS_GRAPH_AUTHORITY_URL,
) {
    val tokenUrl: String
        get() = "${authorityUrl.trimEnd('/')}/$tenantId/oauth2/v2.0/token"

    companion object {
        private val REQUIRED_KEYS = listOf("MSGRAPH_TENANT_ID", "MSGRAPH_CLIENT_ID", "MSGRAPH_CLIENT_SECRET")

        /**
         * Asal `GraphCredentials.from_env` — Android par env ki jagah saved
         * settings map. required=true par koi key na mile toh config error.
         */
        fun fromSettings(values: Map<String, String?>, required: Boolean = true): GraphCredentials? {
            fun pick(key: String): String = values[key]?.trim().orEmpty()
            val missing = REQUIRED_KEYS.filter { pick(it).isEmpty() }
            if (missing.isNotEmpty()) {
                if (required) {
                    throw MicrosoftGraphConfigError(
                        "Missing required Microsoft Graph configuration: ${missing.joinToString(", ")}",
                    )
                }
                return null
            }
            return GraphCredentials(
                tenantId = pick("MSGRAPH_TENANT_ID"),
                clientId = pick("MSGRAPH_CLIENT_ID"),
                clientSecret = pick("MSGRAPH_CLIENT_SECRET"),
                scope = pick("MSGRAPH_SCOPE").ifEmpty { TEAMS_GRAPH_DEFAULT_SCOPE },
                authorityUrl = pick("MSGRAPH_AUTHORITY_URL").ifEmpty { TEAMS_GRAPH_AUTHORITY_URL },
            )
        }
    }
}

data class TeamsCachedAccessToken(
    val accessToken: String,
    val expiresAtEpochSeconds: Long,
    val tokenType: String = "Bearer",
) {
    fun isExpired(skewSeconds: Long = 0): Boolean =
        Instant.now().epochSecond >= expiresAtEpochSeconds - skewSeconds

    fun expiresInSeconds(): Long = expiresAtEpochSeconds - Instant.now().epochSecond
}

/** Asal `MicrosoftGraphTokenProvider`: client-credentials token, cache + skew ke saath. */
class MicrosoftGraphTokenProvider(
    val credentials: GraphCredentials,
    private val transport: TeamsHttpTransport = OkHttpTeamsTransport(),
    private val skewSeconds: Long = TEAMS_GRAPH_TOKEN_SKEW_SECONDS,
) {
    private val mutex = Mutex()

    @Volatile
    private var cachedToken: TeamsCachedAccessToken? = null

    fun clearCache() {
        cachedToken = null
    }

    /** Asal `inspect_token_health` — token value kabhi nahi deta, sirf halat. */
    fun inspectTokenHealth(): JsonObject {
        val cached = cachedToken
        val out = mutableMapOf<String, JsonElement>()
        out["configured"] = JsonPrimitive(true)
        out["tenant_id"] = JsonPrimitive(credentials.tenantId)
        out["client_id"] = JsonPrimitive(credentials.clientId)
        out["scope"] = JsonPrimitive(credentials.scope)
        out["authority_url"] = JsonPrimitive(credentials.authorityUrl)
        out["token_url"] = JsonPrimitive(credentials.tokenUrl)
        out["cached"] = JsonPrimitive(cached != null)
        out["expires_in_seconds"] = cached?.let { JsonPrimitive(it.expiresInSeconds()) } ?: JsonNull
        out["is_expired"] = cached?.let { JsonPrimitive(it.isExpired(0)) } ?: JsonNull
        out["refresh_skew_seconds"] = JsonPrimitive(skewSeconds)
        return JsonObject(out)
    }

    private fun freshCached(): TeamsCachedAccessToken? {
        val cached = cachedToken
        return if (cached != null && !cached.isExpired(skewSeconds)) cached else null
    }

    suspend fun getAccessToken(forceRefresh: Boolean = false): String {
        if (!forceRefresh) freshCached()?.let { return it.accessToken }
        return mutex.withLock {
            if (!forceRefresh) freshCached()?.let { return@withLock it.accessToken }
            val fetched = fetchAccessToken()
            cachedToken = fetched
            fetched.accessToken
        }
    }

    private suspend fun fetchAccessToken(): TeamsCachedAccessToken {
        val form = listOf(
            "grant_type" to "client_credentials",
            "client_id" to credentials.clientId,
            "client_secret" to credentials.clientSecret,
            "scope" to credentials.scope,
        ).joinToString("&") { (k, v) -> "${teamsFormEncode(k)}=${teamsFormEncode(v)}" }
        val response = try {
            transport.execute(
                TeamsHttpRequest(
                    method = "POST",
                    url = credentials.tokenUrl,
                    headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                    body = form.toByteArray(Charsets.UTF_8),
                ),
            )
        } catch (e: IOException) {
            throw MicrosoftGraphTokenError("Microsoft Graph token request failed: ${e.message}", e)
        }
        val text = response.bodyText()
        if (response.statusCode >= 400) {
            throw MicrosoftGraphTokenError(
                "Microsoft Graph token request failed with HTTP ${response.statusCode}: " +
                    teamsTokenErrorDetail(text),
            )
        }
        val payload = try {
            teamsGraphJson.parseToJsonElement(text)
        } catch (e: Exception) {
            throw MicrosoftGraphTokenError("Microsoft Graph token response was not valid JSON.", e)
        }
        val payloadObject = payload as? JsonObject
        val accessToken = (payloadObject?.get("access_token") as? JsonPrimitive)?.contentOrNull
        if (accessToken.isNullOrEmpty()) {
            throw MicrosoftGraphTokenError("Microsoft Graph token response did not include access_token.")
        }
        val expiresIn = (payloadObject?.get("expires_in") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: throw MicrosoftGraphTokenError(
                "Microsoft Graph token response did not include a valid expires_in.",
            )
        val tokenType = (payloadObject?.get("token_type") as? JsonPrimitive)?.contentOrNull
            ?.trim()?.ifEmpty { "Bearer" } ?: "Bearer"
        return TeamsCachedAccessToken(
            accessToken = accessToken,
            expiresAtEpochSeconds = Instant.now().epochSecond + maxOf(0L, expiresIn),
            tokenType = tokenType,
        )
    }
}

private fun teamsTokenErrorDetail(bodyText: String): String {
    val payload = try {
        teamsGraphJson.parseToJsonElement(bodyText)
    } catch (e: Exception) {
        return bodyText.trim().ifEmpty { "unknown error" }
    }
    if (payload !is JsonObject) return bodyText.trim().ifEmpty { "unknown error" }
    val description = (payload["error_description"] as? JsonPrimitive)?.contentOrNull
    if (!description.isNullOrEmpty()) return description
    teamsFormatGraphError(payload["error"])?.let { return it }
    val code = (payload["code"] as? JsonPrimitive)?.contentOrNull
    if (!code.isNullOrEmpty()) return code
    return bodyText.trim().ifEmpty { "unknown error" }
}

internal val teamsGraphJson = Json { ignoreUnknownKeys = true }

/** application/x-www-form-urlencoded encoding (space = +). */
internal fun teamsFormEncode(value: String): String {
    val sb = StringBuilder()
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val ch = (byte.toInt() and 0xFF).toChar()
        when {
            ch.isLetterOrDigit() || ch in "-._~" -> sb.append(ch)
            ch == ' ' -> sb.append('+')
            else -> sb.append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
        }
    }
    return sb.toString()
}

/**
 * Asal `MicrosoftGraphClient`: retry policy ke saath Graph REST.
 * Transport error par exponential backoff, 401 par token cache saaf karke
 * fresh token, 429/5xx par Retry-After ka samman. Har koshish naya token
 * header leti hai.
 */
class MicrosoftGraphClient(
    val tokenProvider: MicrosoftGraphTokenProvider,
    private val transport: TeamsHttpTransport = OkHttpTeamsTransport(),
    val baseUrl: String = TEAMS_GRAPH_BASE_URL,
    val maxRetries: Int = 3,
    val userAgent: String = "Hermes-Agent/graph-client",
    private val sleeper: suspend (Double) -> Unit = { seconds -> delay((seconds * 1000).toLong()) },
) {
    private val normalizedBaseUrl = baseUrl.trimEnd('/')

    suspend fun getJson(
        path: String,
        params: Map<String, String>? = null,
        headers: Map<String, String>? = null,
    ): JsonElement = decodeJson(request("GET", path, params = params, headers = headers), "GET", resolveUrl(path))

    suspend fun postJson(
        path: String,
        jsonBody: JsonElement? = null,
        headers: Map<String, String>? = null,
    ): JsonElement = decodeJson(request("POST", path, jsonBody = jsonBody, headers = headers), "POST", resolveUrl(path))

    /** 204 / khaali body par khaali object (asal jaisa). */
    suspend fun patchJson(
        path: String,
        jsonBody: JsonElement? = null,
        headers: Map<String, String>? = null,
    ): JsonElement {
        val response = request("PATCH", path, jsonBody = jsonBody, headers = headers)
        if (response.statusCode == 204 || response.body.isEmpty()) return JsonObject(emptyMap())
        return decodeJson(response, "PATCH", resolveUrl(path))
    }

    /** 204 / khaali body par deleted wala record (asal jaisa). */
    suspend fun delete(
        path: String,
        headers: Map<String, String>? = null,
    ): JsonObject {
        val response = request("DELETE", path, headers = headers)
        if (response.statusCode != 204 && response.body.isNotEmpty()) {
            val decoded = decodeJson(response, "DELETE", resolveUrl(path))
            if (decoded is JsonObject) return decoded
        }
        return JsonObject(
            mapOf(
                "deleted" to JsonPrimitive(true),
                "status_code" to JsonPrimitive(response.statusCode),
            ),
        )
    }

    /** `@odata.nextLink` follow karke saari pages ki `value` list jodta hai. */
    suspend fun collectPaginated(
        path: String,
        params: Map<String, String>? = null,
        headers: Map<String, String>? = null,
    ): List<JsonElement> {
        val items = mutableListOf<JsonElement>()
        var nextUrl: String? = resolveUrl(path)
        var nextParams = params
        while (nextUrl != null) {
            val response = request("GET", nextUrl, params = nextParams, headers = headers)
            val payload = decodeJson(response, "GET", nextUrl)
            if (payload !is JsonObject) {
                throw MicrosoftGraphClientError(
                    "Expected paginated Graph response dict, got ${payload::class.simpleName}.",
                )
            }
            val values = payload["value"] as? JsonArray
            if (values != null) items.addAll(values)
            nextUrl = (payload["@odata.nextLink"] as? JsonPrimitive)?.contentOrNull
            nextParams = null
        }
        return items
    }

    /**
     * Graph resource ko file me likhta hai: pehle `.part`, safal hone par hi
     * rename (asal jaisa). Dhyaan: Android transport poori body memory me
     * laata hai — asal Python streaming karta tha; yeh seam ki seema hai.
     */
    suspend fun downloadToFile(
        path: String,
        destination: File,
        headers: Map<String, String>? = null,
    ): JsonObject {
        val url = resolveUrl(path)
        val response = withRetries("GET", url, "download") { token ->
            val requestHeaders = buildHeaders(token, "*/*", false, headers)
            transport.execute(TeamsHttpRequest("GET", url, requestHeaders, null))
        }
        destination.parentFile?.mkdirs()
        val tmpTarget = File(destination.path + ".part")
        withContext(Dispatchers.IO) {
            tmpTarget.writeBytes(response.body)
            if (!tmpTarget.renameTo(destination)) {
                tmpTarget.copyTo(destination, overwrite = true)
                tmpTarget.delete()
            }
        }
        val out = mutableMapOf<String, JsonElement>(
            "path" to JsonPrimitive(destination.path),
            "size_bytes" to JsonPrimitive(destination.length()),
        )
        response.header("Content-Type")?.let { out["content_type"] = JsonPrimitive(it) }
        return JsonObject(out)
    }

    private suspend fun request(
        method: String,
        pathOrUrl: String,
        params: Map<String, String>? = null,
        jsonBody: JsonElement? = null,
        headers: Map<String, String>? = null,
    ): TeamsHttpResponse {
        val url = appendParams(resolveUrl(pathOrUrl), params)
        val bodyBytes = jsonBody?.let { teamsGraphJson.encodeToString(JsonElement.serializer(), it).toByteArray(Charsets.UTF_8) }
        return withRetries(method, url, "request") { token ->
            val requestHeaders = buildHeaders(token, "application/json", jsonBody != null, headers)
            transport.execute(TeamsHttpRequest(method, url, requestHeaders, bodyBytes))
        }
    }

    private fun buildHeaders(
        token: String,
        accept: String,
        hasJsonBody: Boolean,
        extra: Map<String, String>?,
    ): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Authorization"] = "Bearer $token"
        headers["Accept"] = accept
        headers["User-Agent"] = userAgent
        if (hasJsonBody) headers["Content-Type"] = "application/json"
        if (extra != null) headers.putAll(extra)
        return headers
    }

    private suspend fun withRetries(
        method: String,
        url: String,
        kind: String,
        perform: suspend (String) -> TeamsHttpResponse,
    ): TeamsHttpResponse {
        var lastError: Exception? = null
        val attempts = maxRetries.coerceAtLeast(0)
        for (attempt in 0..attempts) {
            val token = tokenProvider.getAccessToken(
                forceRefresh = (lastError as? MicrosoftGraphAPIError)?.statusCode == 401,
            )
            val exhausted = attempt >= attempts
            val response: TeamsHttpResponse
            try {
                response = perform(token)
            } catch (e: IOException) {
                lastError = e
                if (exhausted) {
                    throw MicrosoftGraphClientError(
                        "Microsoft Graph $kind failed for $method $url: ${e.message}", e,
                    )
                }
                sleeper(retryDelay(null, attempt))
                continue
            }
            if (response.statusCode < 400) return response
            val apiError = buildApiError(method, url, response)
            lastError = apiError
            val status = response.statusCode
            if (exhausted || !(status == 401 || status == 429 || status in 500..599)) {
                throw apiError
            }
            if (status == 401) tokenProvider.clearCache()
            sleeper(retryDelay(response, attempt))
        }
        throw MicrosoftGraphClientError("Microsoft Graph $kind exhausted retries for $method $url.")
    }

    private fun retryDelay(response: TeamsHttpResponse?, attempt: Int): Double {
        val retryAfter = response?.let { teamsParseRetryAfterSeconds(it.header("Retry-After")) }
        return retryAfter ?: minOf(8.0, 0.5 * Math.pow(2.0, attempt.toDouble()))
    }

    private fun buildApiError(method: String, url: String, response: TeamsHttpResponse): MicrosoftGraphAPIError {
        val text = response.bodyText()
        val payload = try {
            teamsGraphJson.parseToJsonElement(text)
        } catch (e: Exception) {
            null
        }
        val detail = if (payload is JsonObject) teamsFormatGraphError(payload["error"]) else null
        val message = detail ?: text.trim().ifEmpty { "unknown error" }
        return MicrosoftGraphAPIError(
            statusCode = response.statusCode,
            method = method,
            url = url,
            message = message,
            retryAfterSeconds = teamsParseRetryAfterSeconds(response.header("Retry-After")),
            payload = payload,
        )
    }

    private fun decodeJson(response: TeamsHttpResponse, method: String, url: String): JsonElement {
        val text = response.bodyText()
        if (text.isBlank()) return JsonNull
        return try {
            teamsGraphJson.parseToJsonElement(text)
        } catch (e: Exception) {
            throw MicrosoftGraphClientError(
                "Microsoft Graph response was not valid JSON for $method $url", e,
            )
        }
    }

    fun resolveUrl(pathOrUrl: String): String {
        if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) return pathOrUrl
        return normalizedBaseUrl + if (pathOrUrl.startsWith("/")) pathOrUrl else "/$pathOrUrl"
    }

    private fun appendParams(url: String, params: Map<String, String>?): String {
        if (params.isNullOrEmpty()) return url
        val separator = if (url.contains("?")) "&" else "?"
        val query = params.entries.joinToString("&") { (k, v) -> "${teamsFormEncode(k)}=${teamsFormEncode(v)}" }
        return url + separator + query
    }
}

/**
 * Graph client banata hai saved settings se (asal `build_graph_client`).
 * Credentials na hon toh MicrosoftGraphConfigError.
 */
fun buildTeamsGraphClient(
    settings: Map<String, String?>,
    transport: TeamsHttpTransport = OkHttpTeamsTransport(),
): MicrosoftGraphClient {
    val credentials = GraphCredentials.fromSettings(settings, required = true)
        ?: throw MicrosoftGraphConfigError("Microsoft Graph credentials are not configured.")
    return MicrosoftGraphClient(MicrosoftGraphTokenProvider(credentials, transport), transport)
}
