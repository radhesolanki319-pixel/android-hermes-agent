package com.hermes.agent.plugins.platforms.discord

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

// Discord REST API client — asal discord.py `Client.http` ka seedha
// OkHttp roop. Android par koi discord.py nahi; REST API hi sach hai.
//
// Base `https://discord.com/api/v10`; auth `Bot <token>` header.
// Token kabhi log nahi hota — galti wale text se token hata kar hi
// log kiya jata hai (asal `_redact_telegram_error_text` jaisa).

/** Ek REST call ka natija — kamyab JSON ya typed galti. */
sealed class DiscordApiResult {
    data class Ok(val body: JsonObject) : DiscordApiResult()
    data class OkArray(val body: JsonArray) : DiscordApiResult()
    data class Error(val error: DiscordApiError) : DiscordApiResult()
}

/** Typed REST galti — asal discord.py `HTTPException` / `RateLimited` ka roop. */
data class DiscordApiError(
    val code: Int,
    val message: String,
    val discordCode: Int? = null,
    val retryAfterSeconds: Double? = null,
    val isGlobalRateLimit: Boolean = false
) {
    /** 401/403 — token galat ya bot blocked; kabhi retry nahi (asal `LoginFailure`). */
    val isAuthError: Boolean get() = code == 401 || code == 403
    /** 404 — channel/message/guild gaya. */
    val isNotFound: Boolean get() = code == 404
    /** 429 — rate limit; `retryAfterSeconds` hi sach hai. */
    val isRateLimit: Boolean get() = code == 429
    /** 50035 — validation (lamba message, galat reply anchor). */
    val isValidationError: Boolean get() = code == 400 && discordCode == 50035
    /** Asal `_is_discord_unknown_interaction` — code 10062. */
    val isUnknownInteraction: Boolean get() = discordCode == 10062
    /** Asal `_is_reply_reference_rejected` — 50035 system message ya 10008 deleted target. */
    val isReplyReferenceRejected: Boolean get() =
        (discordCode == 50035 && "Cannot reply to a system message" in message) || discordCode == 10008
    /** Asal `_is_length_overflow_error` — 50035 + length phrasing. */
    val isLengthOverflow: Boolean get() =
        discordCode == 50035 && ("2000 or fewer" in message.lowercase() || "fewer in length" in message.lowercase())
}

/**
 * Asal `classify_send_error` (base.py) ka kram — pehla match jeetta hai.
 * Discord markers: 50035 length, 10008 unknown message, 50001/50013
 * missing access/permissions, 429 flood.
 */
fun classifyDiscordSendError(errorText: String, code: Int = 0, discordCode: Int? = null): String {
    val blob = errorText.lowercase()
    return when {
        "message is too long" in blob || "2000 or fewer" in blob || "too long" in blob -> "too_long"
        "can't parse" in blob || "cannot parse" in blob -> "bad_format"
        "missing access" in blob || "missing permissions" in blob || "not a member" in blob ||
            "bot was blocked" in blob || code == 403 || discordCode == 50001 || discordCode == 50013 -> "forbidden"
        "unknown message" in blob || "unknown channel" in blob || "thread not found" in blob ||
            discordCode == 10008 || code == 404 -> "not_found"
        code == 429 || "rate limit" in blob || "too many requests" in blob || "retry after" in blob -> "rate_limited"
        "timed out" in blob || "timeout" in blob || "connection" in blob || "network" in blob ||
            "websocket closed" in blob || "connection reset" in blob || "not connected" in blob -> "transient"
        else -> "unknown"
    }
}

/** Asal `_is_discord_transport_error` — connection-shaped galti, ledger replay kar sakta hai. */
fun isDiscordTransportErrorText(text: String): Boolean {
    val lower = text.lowercase()
    return listOf(
        "websocket closed", "connection reset", "connection closed", "session is closed",
        "cannot write to closing transport", "not connected"
    ).any { it in lower }
}

/** Default OkHttp client — Telegram sibling jaisa (sthir timeouts). */
fun defaultDiscordHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .build()

/**
 * Discord REST client. `token` sirf memory me rehta hai — Keystore/config
 * se aata hai, kabhi file ya log me nahi likha jata.
 */
class DiscordApiClient(
    private val token: String,
    private val http: OkHttpClient = defaultDiscordHttpClient()
) {
    /** Token ko galti/log text se hatao — kabhi leak nahi. */
    fun redact(text: String): String = text.replace(token, "[REDACTED]")

    private fun baseRequest(path: String): Request.Builder =
        Request.Builder()
            .url("$DISCORD_API_BASE$path")
            .header("Authorization", "Bot $token")
            .header("User-Agent", "HermesAgent-Android (https://github.com/NousResearch/hermes-agent, 1.0)")

    /**
     * Asal `_extract_discord_retry_after` — 429 par kitna rukna hai:
     * body ka `retry_after`, warna `Retry-After` header (numeric ya
     * HTTP-date), warna `X-RateLimit-Reset-After`; kam se kam 1s.
     */
    fun extractRetryAfter(code: Int, bodyText: String, retryAfterHeader: String?, resetAfterHeader: String?): Double? {
        if (code != 429) return null
        val fromBody = runCatching {
            DiscordJson.parseToJsonElement(bodyText) as? JsonObject
        }.getOrNull()?.get("retry_after")?.jsonPrimitive?.doubleOrNull
        if (fromBody != null) return maxOf(1.0, fromBody)
        val header = retryAfterHeader?.toDoubleOrNull()
        if (header != null) return maxOf(1.0, header)
        val resetAfter = resetAfterHeader?.toDoubleOrNull()
        if (resetAfter != null) return maxOf(1.0, resetAfter)
        return null
    }

    private fun parseError(code: Int, bodyText: String, retryAfterHeader: String?, resetAfterHeader: String?): DiscordApiError {
        val root = runCatching { DiscordJson.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
        val discordCode = root?.get("code")?.jsonPrimitive?.intOrNull
        val message = root?.get("message")?.jsonPrimitive?.contentOrNull
            ?: "Discord API error $code"
        return DiscordApiError(
            code = code,
            message = message,
            discordCode = discordCode,
            retryAfterSeconds = extractRetryAfter(code, bodyText, retryAfterHeader, resetAfterHeader),
            isGlobalRateLimit = root?.get("global")?.jsonPrimitive?.contentOrNull == "true"
        )
    }

    private fun execute(request: Request): DiscordApiResult {
        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return DiscordApiResult.Error(
                        parseError(
                            response.code, text,
                            response.header("Retry-After"),
                            response.header("X-RateLimit-Reset-After")
                        )
                    )
                }
                if (text.isBlank()) return DiscordApiResult.Ok(buildJsonObject {})
                val element = runCatching { DiscordJson.parseToJsonElement(text) }.getOrNull()
                when (element) {
                    is JsonObject -> DiscordApiResult.Ok(element)
                    is JsonArray -> DiscordApiResult.OkArray(element)
                    else -> DiscordApiResult.Error(DiscordApiError(response.code, "Discord API error ${response.code}"))
                }
            }
        } catch (e: Exception) {
            DiscordApiResult.Error(
                DiscordApiError(0, "network error: ${redact(e.message ?: e.javaClass.simpleName)}")
            )
        }
    }

    /** JSON body wali REST call — blocking; caller `Dispatchers.IO` par chalaye. */
    fun callJson(
        method: String,
        path: String,
        jsonBody: JsonObject? = null,
        timeoutSeconds: Long = 30
    ): DiscordApiResult {
        val builder = baseRequest(path)
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "PATCH", "PUT", "POST" -> {
                val bodyText = jsonBody?.let { DiscordJson.encodeToString(JsonObject.serializer(), it) } ?: "{}"
                val body = bodyText.toRequestBody("application/json".toMediaType())
                when (method.uppercase()) {
                    "PATCH" -> builder.patch(body)
                    "PUT" -> builder.put(body)
                    else -> builder.post(body)
                }
            }
            else -> builder.get()
        }
        return execute(builder.build())
    }

    /** Multipart call — file upload ke liye (`payload_json` + `files[N]`). */
    fun callMultipart(
        method: String,
        path: String,
        payloadJson: JsonObject,
        files: List<Pair<String, File>>,
        timeoutSeconds: Long = 60
    ): DiscordApiResult {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "payload_json",
                null,
                DiscordJson.encodeToString(JsonObject.serializer(), payloadJson)
                    .toRequestBody("application/json".toMediaType())
            )
        for ((index, filePair) in files.withIndex()) {
            val (fileName, file) = filePair
            multipart.addFormDataPart(
                "files[$index]", fileName,
                file.asRequestBody("application/octet-stream".toMediaType())
            )
        }
        val request = baseRequest(path).method(method.uppercase(), multipart.build()).build()
        return execute(request)
    }

    /** Multipart call — bytes wali file (download ki hui image jaisi). */
    fun callMultipartBytes(
        method: String,
        path: String,
        payloadJson: JsonObject,
        files: List<Pair<String, ByteArray>>,
        contentTypes: List<String> = emptyList()
    ): DiscordApiResult {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "payload_json",
                null,
                DiscordJson.encodeToString(JsonObject.serializer(), payloadJson)
                    .toRequestBody("application/json".toMediaType())
            )
        for ((index, filePair) in files.withIndex()) {
            val (fileName, bytes) = filePair
            val contentType = contentTypes.getOrNull(index) ?: "application/octet-stream"
            multipart.addFormDataPart(
                "files[$index]", fileName,
                bytes.toRequestBody(contentType.toMediaType())
            )
        }
        val request = baseRequest(path).method(method.uppercase(), multipart.build()).build()
        return execute(request)
    }

    /** Kachcha GET — media download ke liye (redirect guard caller karta hai). */
    fun getBytes(url: String, timeoutSeconds: Long = 30): Pair<Int, ByteArray?> {
        val request = Request.Builder().url(url).get().build()
        return try {
            http.newCall(request).execute().use { response ->
                response.code to response.body?.bytes()
            }
        } catch (e: Exception) {
            0 to null
        }
    }

    /** `GET /users/@me` — bot ki pehchan (username/id). */
    suspend fun getMe(): DiscordUser? = withContext(Dispatchers.IO) {
        val result = callJson("GET", "/users/@me") as? DiscordApiResult.Ok ?: return@withContext null
        runCatching { DiscordJson.decodeFromJsonElement(DiscordUser.serializer(), result.body) }.getOrNull()
    }

    /** `GET /applications/@me` — onboarding check. */
    suspend fun getApplicationMe(): DiscordApplication? = withContext(Dispatchers.IO) {
        val result = callJson("GET", "/applications/@me") as? DiscordApiResult.Ok ?: return@withContext null
        runCatching { DiscordJson.decodeFromJsonElement(DiscordApplication.serializer(), result.body) }.getOrNull()
    }

    /** `GET /channels/{id}` — channel fetch (cache miss par REST). */
    suspend fun fetchChannel(channelId: String): DiscordChannel? = withContext(Dispatchers.IO) {
        val result = callJson("GET", "/channels/$channelId") as? DiscordApiResult.Ok ?: return@withContext null
        runCatching { DiscordJson.decodeFromJsonElement(DiscordChannel.serializer(), result.body) }.getOrNull()
    }

    /** `GET /guilds/{id}` — guild info (filesize limit ke liye). */
    suspend fun fetchGuild(guildId: String): DiscordGuild? = withContext(Dispatchers.IO) {
        val result = callJson("GET", "/guilds/$guildId") as? DiscordApiResult.Ok ?: return@withContext null
        runCatching { DiscordJson.decodeFromJsonElement(DiscordGuild.serializer(), result.body) }.getOrNull()
    }

    /** `GET /guilds/{id}/members/{user_id}` — role check ke liye member. */
    suspend fun fetchGuildMember(guildId: String, userId: String): DiscordGuildMember? =
        withContext(Dispatchers.IO) {
            val result = callJson("GET", "/guilds/$guildId/members/$userId") as? DiscordApiResult.Ok
                ?: return@withContext null
            runCatching { DiscordJson.decodeFromJsonElement(DiscordGuildMember.serializer(), result.body) }.getOrNull()
        }

    /** `GET /users/@me/guilds` — bot kin guilds me hai (username resolve ke liye). */
    suspend fun listMyGuilds(): List<DiscordGuild> = withContext(Dispatchers.IO) {
        val result = callJson("GET", "/users/@me/guilds?limit=200") as? DiscordApiResult.OkArray
            ?: return@withContext emptyList()
        result.body.mapNotNull {
            runCatching { DiscordJson.decodeFromJsonElement(DiscordGuild.serializer(), it) }.getOrNull()
        }
    }

    /** `GET /guilds/{id}/members/search?query=` — username se member dhoondo. */
    suspend fun searchGuildMembers(guildId: String, query: String): List<DiscordGuildMember> =
        withContext(Dispatchers.IO) {
            val encoded = java.net.URLEncoder.encode(query, "UTF-8")
            val result = callJson("GET", "/guilds/$guildId/members/search?query=$encoded&limit=10")
                as? DiscordApiResult.OkArray ?: return@withContext emptyList()
            result.body.mapNotNull {
                runCatching { DiscordJson.decodeFromJsonElement(DiscordGuildMember.serializer(), it) }.getOrNull()
            }
        }

    /** `GET /channels/{id}/messages` — history backfill. */
    suspend fun listChannelMessages(
        channelId: String,
        before: String? = null,
        after: String? = null,
        limit: Int = 50
    ): List<DiscordMessage> = withContext(Dispatchers.IO) {
        val query = buildString {
            append("?limit=${limit.coerceIn(1, 100)}")
            if (before != null) append("&before=$before")
            if (after != null) append("&after=$after")
        }
        val result = callJson("GET", "/channels/$channelId/messages$query") as? DiscordApiResult.OkArray
            ?: return@withContext emptyList()
        result.body.mapNotNull {
            runCatching { DiscordJson.decodeFromJsonElement(DiscordMessage.serializer(), it) }.getOrNull()
        }
    }

    /** Asal `_read_url_image_with_redirect_guard` — redirect guard ke saath image download. */
    suspend fun readUrlWithRedirectGuard(
        url: String,
        maxBytes: Long = 32L * 1024 * 1024
    ): Triple<Int, ByteArray?, String?> = withContext(Dispatchers.IO) {
        var currentUrl = url
        var redirects = 0
        while (true) {
            val request = Request.Builder().url(currentUrl).get()
                .header("User-Agent", "HermesAgent-Android").build()
            val (status, headers, bytes) = try {
                http.newCall(request).execute().use { response ->
                    Triple(
                        response.code,
                        mapOf(
                            "location" to response.header("Location"),
                            "content-type" to response.header("Content-Type")
                        ),
                        response.body?.bytes()
                    )
                }
            } catch (e: Exception) {
                return@withContext Triple(0, null, null)
            }
            if (status in DISCORD_IMAGE_REDIRECT_STATUSES && redirects < DISCORD_IMAGE_MAX_REDIRECTS) {
                val location = headers["location"] ?: return@withContext Triple(status, null, headers["content-type"])
                currentUrl = resolveRelativeUrl(currentUrl, location)
                redirects++
                continue
            }
            val data = bytes
            if (data != null && data.size > maxBytes) return@withContext Triple(status, null, headers["content-type"])
            return@withContext Triple(status, data, headers["content-type"])
        }
        error("unreachable: redirect loop exited")
    }

    private fun resolveRelativeUrl(base: String, location: String): String {
        if (location.startsWith("http://") || location.startsWith("https://")) return location
        return try {
            java.net.URL(java.net.URL(base), location).toString()
        } catch (e: Exception) {
            location
        }
    }

    companion object {
        private const val TAG = "DiscordApiClient"
        fun logRedacted(client: DiscordApiClient, message: String) {
            Log.w(TAG, client.redact(message))
        }
    }
}
