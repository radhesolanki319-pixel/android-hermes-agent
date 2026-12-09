package com.hermes.agent.memory.retaindb

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * RetainDB REST API ka patla HTTP client — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/retaindb/__init__.py` ka `_Client`
 * (Python `requests` par bana hua). Android par wahi wire
 * vyavhaar OkHttp se: har request par `Authorization: Bearer
 * <key>` + `x-sdk-runtime: hermes-plugin` header; `/v1/memory`
 * aur `/v1/context` se shuru hone wale raaston par saath me
 * `X-API-Key` bhi (asal ki shart — dhyaan do, legacy
 * `/v1/memories` bhi `/v1/memory` prefix se hi pakda jata
 * hai, asal me bhi yahi hota hai). Key me chipka "Bearer "
 * prefix asal ki tarah hata kar bheja jata hai.
 *
 * Galti ki shakal asal jaisi: non-2xx par [RetainDbException]
 * jiska sandesh "RetainDB <METHOD> <path> failed (<status>):
 * <server message>" hai — server ka `message`/`error` field
 * ho toh wahi, warna poora jawab. Kuch raaston par asal
 * primary → legacy fallback hai (`_with_fallback`): primary
 * ki KOI BHI galti par legacy raasta chalta hai.
 *
 * Timeout asal ke per-call wale hain (seconds): aam JSON
 * request 8, add/delete 5, profile-ask 8, agent-model 4,
 * seed 20, session-ingest 15, file-ingest 60, raw (upload/
 * download) 30. OkHttp par per-call timeout `newBuilder()`
 * se banta hai — connection pool/dispatcher saajha rehta hai.
 *
 * Chaabi sirf user ki rakhi hui (Keystore) — yaha kabhi
 * hardcoded nahi; client use sirf header me lagata hai.
 */
class RetainDbException(message: String) : RuntimeException(message)

class RetainDbClient(
    apiKey: String,
    baseUrl: String,
    /** Data partition — har scoped body/param me jata hai. */
    val project: String,
    /** App ke OpenAiClient wala niyam: client bahar se bhi diya ja sakta hai. */
    private val httpClient: OkHttpClient = OkHttpClient()
) {

    private val apiKey: String = apiKey

    /** Asal: base_url ke aakhri slash pehle hi ghis diye jate hain. */
    private val base: String = baseUrl.replace(Regex("/+$"), "")

    private val http: OkHttpClient = httpClient

    private val json = Json { ignoreUnknownKeys = true }

    // ------------------------------------------------------------------
    // Neeche ke hisse — asal _headers / _http / request / _raw.
    // ------------------------------------------------------------------

    private fun headersFor(path: String, jsonBody: Boolean): Headers {
        val token = apiKey.replace("Bearer ", "").trim()
        val builder = Headers.Builder()
            .add("Authorization", "Bearer $token")
            .add("x-sdk-runtime", "hermes-plugin")
        if (jsonBody) {
            builder.add("Content-Type", "application/json")
        }
        if (path.startsWith("/v1/memory") || path.startsWith("/v1/context")) {
            builder.add("X-API-Key", token)
        }
        return builder.build()
    }

    private fun urlFor(path: String, params: Map<String, String>?): HttpUrl {
        val parsed = (base + path).toHttpUrl()
        if (params.isNullOrEmpty()) return parsed
        val builder = parsed.newBuilder()
        for ((key, value) in params) {
            builder.addQueryParameter(key, value)
        }
        return builder.build()
    }

    private fun clientFor(timeoutSeconds: Double): OkHttpClient {
        val ms = (timeoutSeconds * 1000).toLong()
        return http.newBuilder().callTimeout(ms, TimeUnit.MILLISECONDS).build()
    }

    /**
     * Asal `request()`: JSON request; GET/DELETE par body nahi
     * jati. Safal jawab JSON ho toh parsed, warna raw text
     * (JsonPrimitive string). Non-2xx par [RetainDbException].
     */
    fun requestJson(
        method: String,
        path: String,
        params: Map<String, String>? = null,
        body: JsonObject? = null,
        timeoutSeconds: Double = 8.0
    ): JsonElement {
        val builder = Request.Builder()
            .url(urlFor(path, params))
            .headers(headersFor(path, jsonBody = true))
        val upper = method.uppercase()
        if (upper == "GET") {
            builder.get()
        } else if (upper == "DELETE") {
            builder.delete()
        } else {
            val payload = body?.toString() ?: "{}"
            builder.method(upper, payload.toRequestBody(JSON_MEDIA_TYPE))
        }
        clientFor(timeoutSeconds).newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val payload = try {
                json.parseToJsonElement(text)
            } catch (e: Exception) {
                JsonPrimitive(text)
            }
            if (response.isSuccessful) {
                return payload
            }
            var msg = ""
            if (payload is JsonObject) {
                val messageEl = payload["message"] as? JsonPrimitive
                val errorEl = payload["error"] as? JsonPrimitive
                msg = messageEl?.contentOrNull ?: errorEl?.contentOrNull ?: ""
            }
            val detail = if (msg.isNotEmpty()) msg else text
            throw RetainDbException("RetainDB $upper $path failed (${response.code}): $detail")
        }
    }

    /**
     * Asal `_raw()`: non-JSON request (multipart upload /
     * binary download); HTTP galti par exception, safal par
     * raw bytes. Redirects OkHttp khud follow karta hai
     * (asal `allow_redirects=True` jaisa).
     */
    fun requestRawBytes(
        method: String,
        path: String,
        body: okhttp3.RequestBody?,
        timeoutSeconds: Double = 30.0
    ): ByteArray {
        val request = Request.Builder()
            .url(urlFor(path, null))
            .headers(headersFor(path, jsonBody = false))
            .method(method.uppercase(), body)
            .build()
        clientFor(timeoutSeconds).newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                return response.body?.bytes() ?: ByteArray(0)
            }
            throw RetainDbException(
                "RetainDB ${method.uppercase()} $path failed (${response.code})"
            )
        }
    }

    /** Asal `_with_fallback`: primary ki koi bhi galti → legacy raasta. */
    private fun <T> withFallback(primary: () -> T, fallback: () -> T): T {
        return try {
            primary()
        } catch (e: Exception) {
            fallback()
        }
    }

    /** Asal `_scoped`: har memory body ki buniyaad. */
    private fun scoped(
        userId: String,
        sessionId: String,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit
    ): JsonObject = buildJsonObject {
        put("project", project)
        put("user_id", userId)
        put("session_id", sessionId)
        extra()
    }

    // ------------------------------------------------------------------
    // Memory raaste — asal _Client ke methods, ek-ek karke.
    // ------------------------------------------------------------------

    /** POST /v1/context/query — synthesized context ki neev. */
    fun queryContext(
        userId: String,
        sessionId: String,
        query: String,
        maxTokens: Int = 1200
    ): JsonElement = requestJson(
        "POST", "/v1/context/query",
        body = scoped(userId, sessionId) {
            put("query", query)
            put("include_memories", true)
            put("max_tokens", maxTokens)
        }
    )

    /** POST /v1/memory/search — semantic search. */
    fun search(
        userId: String,
        sessionId: String,
        query: String,
        topK: Int = 8
    ): JsonElement = requestJson(
        "POST", "/v1/memory/search",
        body = scoped(userId, sessionId) {
            put("query", query)
            put("top_k", topK)
            put("include_pending", true)
        }
    )

    /** GET profile — primary naya raasta, fallback legacy /v1/memories. */
    fun getProfile(userId: String): JsonElement = withFallback(
        primary = {
            requestJson(
                "GET", "/v1/memory/profile/${quote(userId)}",
                params = mapOf("project" to project, "include_pending" to "true")
            )
        },
        fallback = {
            requestJson(
                "GET", "/v1/memories",
                params = mapOf("project" to project, "user_id" to userId, "limit" to "200")
            )
        }
    )

    /** POST memory — primary write_mode=sync ke saath, fallback legacy. */
    fun addMemory(
        userId: String,
        sessionId: String,
        content: String,
        memoryType: String = "factual",
        importance: Double = 0.7
    ): JsonElement {
        val body = scoped(userId, sessionId) {
            put("content", content)
            put("memory_type", memoryType)
            put("importance", importance)
        }
        return withFallback(
            primary = {
                val syncBody = buildJsonObject {
                    for ((key, value) in body) put(key, value)
                    put("write_mode", "sync")
                }
                requestJson("POST", "/v1/memory", body = syncBody, timeoutSeconds = 5.0)
            },
            fallback = {
                requestJson("POST", "/v1/memories", body = body, timeoutSeconds = 5.0)
            }
        )
    }

    /** DELETE memory — primary naya, fallback legacy. */
    fun deleteMemory(memoryId: String): JsonElement = withFallback(
        primary = {
            requestJson("DELETE", "/v1/memory/${quote(memoryId)}", timeoutSeconds = 5.0)
        },
        fallback = {
            requestJson("DELETE", "/v1/memories/${quote(memoryId)}", timeoutSeconds = 5.0)
        }
    )

    /** POST /v1/memory/ingest/session — write queue yahi khaali hoti hai. */
    fun ingestSession(
        userId: String,
        sessionId: String,
        messages: JsonArray,
        timeoutSeconds: Double = 15.0
    ): JsonElement = requestJson(
        "POST", "/v1/memory/ingest/session",
        body = scoped(userId, sessionId) {
            put("messages", messages)
            put("write_mode", "sync")
        },
        timeoutSeconds = timeoutSeconds
    )

    /** POST /v1/memory/profile/<user>/ask — dialectic synthesis. */
    fun askUser(
        userId: String,
        query: String,
        reasoningLevel: String = "low"
    ): JsonElement = requestJson(
        "POST", "/v1/memory/profile/${quote(userId)}/ask",
        body = buildJsonObject {
            put("project", project)
            put("query", query)
            put("reasoning_level", reasoningLevel)
        },
        timeoutSeconds = 8.0
    )

    /** GET /v1/memory/agent/<agent>/model — agent self-model. */
    fun getAgentModel(agentId: String): JsonElement = requestJson(
        "GET", "/v1/memory/agent/${quote(agentId)}/model",
        params = mapOf("project" to project),
        timeoutSeconds = 4.0
    )

    /** POST /v1/memory/agent/<agent>/seed — SOUL.md se pehchan seed. */
    fun seedAgentIdentity(
        agentId: String,
        content: String,
        source: String = "soul_md"
    ): JsonElement = requestJson(
        "POST", "/v1/memory/agent/${quote(agentId)}/seed",
        body = buildJsonObject {
            put("project", project)
            put("content", content)
            put("source", source)
        },
        timeoutSeconds = 20.0
    )

    // ------------------------------------------------------------------
    // File raaste — shared file store.
    // ------------------------------------------------------------------

    /** POST /v1/files — multipart upload; jawab JSON. */
    fun uploadFile(
        data: ByteArray,
        filename: String,
        remotePath: String,
        mimeType: String,
        scope: String,
        projectId: String?
    ): JsonElement {
        val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("path", remotePath)
            .addFormDataPart("scope", scope.uppercase())
        if (projectId != null) {
            bodyBuilder.addFormDataPart("project_id", projectId)
        }
        bodyBuilder.addFormDataPart(
            "file", filename, data.toRequestBody(mimeType.toMediaTypeOrNullCompat())
        )
        val bytes = requestRawBytes("POST", "/v1/files", bodyBuilder.build(), timeoutSeconds = 30.0)
        val text = bytes.toString(Charsets.UTF_8)
        return try {
            json.parseToJsonElement(text)
        } catch (e: Exception) {
            JsonPrimitive(text)
        }
    }

    /** GET /v1/files — prefix ho toh saath, limit hamesha. */
    fun listFiles(prefix: String? = null, limit: Int = 50): JsonElement {
        val params = LinkedHashMap<String, String>()
        params["limit"] = limit.toString()
        if (!prefix.isNullOrEmpty()) {
            params["prefix"] = prefix
        }
        return requestJson("GET", "/v1/files", params = params)
    }

    /** GET /v1/files/<id> — file ki jaankari. */
    fun getFile(fileId: String): JsonElement =
        requestJson("GET", "/v1/files/${quote(fileId)}")

    /** GET /v1/files/<id>/content — raw bytes (text ya binary). */
    fun readFileContent(fileId: String): ByteArray =
        requestRawBytes("GET", "/v1/files/${quote(fileId)}/content", null, timeoutSeconds = 30.0)

    /** POST /v1/files/<id>/ingest — chunk/embed/extract (60s tak). */
    fun ingestFile(
        fileId: String,
        userId: String? = null,
        agentId: String? = null
    ): JsonElement {
        val body = buildJsonObject {
            if (!userId.isNullOrEmpty()) put("user_id", userId)
            if (!agentId.isNullOrEmpty()) put("agent_id", agentId)
        }
        return requestJson(
            "POST", "/v1/files/${quote(fileId)}/ingest",
            body = body, timeoutSeconds = 60.0
        )
    }

    /** DELETE /v1/files/<id>. */
    fun deleteFile(fileId: String): JsonElement =
        requestJson("DELETE", "/v1/files/${quote(fileId)}", timeoutSeconds = 5.0)

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Asal `_q()` = Python `quote(s, safe="")`: UTF-8 bytes
         * ka percent-encode, sirf [A-Za-z0-9_.-~] bina encode
         * hue rehte hain.
         */
        fun quote(value: String): String {
            val sb = StringBuilder()
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val code = byte.toInt() and 0xFF
                val ch = code.toChar()
                val safe = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') ||
                    ch == '.' || ch == '_' || ch == '~' || ch == '-'
                if (safe) {
                    sb.append(ch)
                } else {
                    sb.append('%')
                    val hex = code.toString(16).uppercase()
                    if (hex.length == 1) sb.append('0')
                    sb.append(hex)
                }
            }
            return sb.toString()
        }
    }
}

/** Mime string ko OkHttp MediaType me badlo — kharab ho toh null (OkHttp apna default lagayega). */
private fun String.toMediaTypeOrNullCompat(): okhttp3.MediaType? = try {
    toMediaType()
} catch (e: Exception) {
    null
}
