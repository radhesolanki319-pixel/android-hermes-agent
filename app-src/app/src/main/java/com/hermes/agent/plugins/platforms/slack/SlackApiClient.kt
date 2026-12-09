package com.hermes.agent.plugins.platforms.slack

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.net.URL
import java.util.concurrent.TimeUnit

// Slack Web API client — asal slack-sdk `AsyncWebClient` ka seedha
// OkHttp roop. Android par koi slack-sdk nahi; REST API hi sach hai.
//
// Base `https://slack.com/api`; auth `Bearer <xoxb-token>` header.
// Token kabhi log nahi hota — galti wale text se token hata kar hi
// log kiya jata hai (asal `_redact_telegram_error_text` jaisa).

/** Ek Web API call ka natija — kamyab JSON ya typed galti. */
sealed class SlackApiResult {
    data class Ok(val body: JsonObject) : SlackApiResult()
    data class OkArray(val body: JsonArray) : SlackApiResult()
    data class Error(val error: SlackApiError) : SlackApiResult()
    /** Asal `ok=false` body — HTTP 200 par bhi galti ho sakti hai. */
    val isOk: Boolean get() = this is Ok || this is OkArray
}

/** Typed Web API galti — asal slack-sdk `SlackApiError` ka roop. */
data class SlackApiError(
    val code: Int,
    val message: String,
    /** Slack ka structured `error` code — `rate_limited`, `invalid_auth`... */
    val slackError: String? = null,
    val retryAfterSeconds: Double? = null,
    val neededScope: String? = null
) {
    /** 401/403 ya `invalid_auth`/`token_revoked` — kabhi retry nahi. */
    val isAuthError: Boolean
        get() = code == 401 || code == 403 ||
            slackError in setOf("not_authed", "invalid_auth", "account_inactive", "token_revoked")
    /** 404 ya `channel_not_found` / `message_not_found` / `file_not_found`. */
    val isNotFound: Boolean
        get() = code == 404 || slackError in setOf(
            "channel_not_found", "message_not_found", "file_not_found", "file_deleted"
        )
    /** 429 ya `rate_limited` — `retryAfterSeconds` hi sach hai. */
    val isRateLimit: Boolean get() = code == 429 || slackError == "rate_limited"
    /** Permission galtiyan — asal `_SLACK_PERMISSION_ERRORS`. */
    val isPermissionError: Boolean get() = slackError in SLACK_PERMISSION_ERRORS
    /** Asal `_is_transient_transport_error` markers — retry layak. */
    val isTransient: Boolean
        get() = code == 429 || code >= 500 ||
            SLACK_TRANSIENT_UPLOAD_MARKERS.any { it in message.lowercase() }
}

/**
 * Asal `_describe_slack_api_error` — file download galti ka user-facing text.
 * Pehla match jeetta hai (HTTP status, phir structured error code).
 */
fun describeSlackApiError(fileLabel: String, code: Int, slackError: String?): String {
    val error = slackError.orEmpty()
    return when {
        code == 401 -> "Slack attachment access failed for $fileLabel with HTTP 401. " +
            "The bot token is not authorized for this file."
        code == 403 -> "Slack attachment access failed for $fileLabel with HTTP 403. " +
            "The bot likely lacks permission or scope to read this file."
        code == 404 -> "Slack attachment $fileLabel returned HTTP 404 and is no longer reachable."
        error in setOf("not_authed", "invalid_auth", "account_inactive", "token_revoked") ->
            "Slack attachment access failed for $fileLabel because the bot token is not " +
                "authorized ($error). Refresh the token/reinstall the app."
        error in setOf("file_not_found", "file_deleted") ->
            "Slack attachment $fileLabel is no longer available ($error)."
        error in SLACK_PERMISSION_ERRORS ->
            "Slack attachment access failed for $fileLabel because the bot does not have " +
                "permission ($error). Check workspace permissions/scopes and reinstall if needed."
        else -> "Slack attachment access failed for $fileLabel" +
            (if (error.isNotEmpty()) " ($error)" else "") + "."
    }
}

/** Asal `parse_retry_after_seconds` — `Retry-After` (seconds ya HTTP-date). */
fun parseSlackRetryAfter(retryAfterHeader: String?): Double? {
    if (retryAfterHeader.isNullOrBlank()) return null
    retryAfterHeader.trim().toDoubleOrNull()?.let { return maxOf(0.0, it) }
    return runCatching {
        val date = java.text.SimpleDateFormat(
            "EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US
        ).parse(retryAfterHeader.trim())
        if (date != null) maxOf(0.0, (date.time - System.currentTimeMillis()) / 1000.0) else null
    }.getOrNull()
}

/** Default OkHttp client — Discord sibling jaisa (sthir timeouts). */
fun defaultSlackHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .build()

/**
 * Slack Web API client. `token` sirf memory me rehta hai — Keystore/config
 * se aata hai, kabhi file ya log me nahi likha jata.
 */
class SlackApiClient(
    private val token: String,
    private val http: OkHttpClient = defaultSlackHttpClient()
) {
    /** Token ko galti/log text se hatao — kabhi leak nahi. */
    fun redact(text: String): String = text.replace(token, "[REDACTED]")

    private fun baseRequest(method: String): Request.Builder =
        Request.Builder()
            .url("$SLACK_API_BASE/$method")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "HermesAgent-Android (https://github.com/NousResearch/hermes-agent, 1.0)")
            .header("Content-Type", "application/json; charset=utf-8")

    private fun parseError(code: Int, bodyText: String, retryAfterHeader: String?): SlackApiError {
        val root = runCatching { SlackJson.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
        val slackError = root?.get("error")?.jsonPrimitive?.contentOrNull
        val needed = root?.get("needed")?.jsonPrimitive?.contentOrNull
        val responseMetadata = root?.get("response_metadata") as? JsonObject
        val retryAfter = parseSlackRetryAfter(retryAfterHeader)
            ?: responseMetadata?.get("messages")?.jsonArray
                ?.firstOrNull()?.jsonPrimitive?.contentOrNull
                ?.let { Regex("retry after (\\d+)").find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull() }
        return SlackApiError(
            code = code,
            message = slackError ?: "Slack API error $code",
            slackError = slackError,
            retryAfterSeconds = retryAfter,
            neededScope = needed
        )
    }

    private fun execute(request: Request): SlackApiResult {
        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return SlackApiResult.Error(
                        parseError(response.code, text, response.header("Retry-After"))
                    )
                }
                if (text.isBlank()) return SlackApiResult.Ok(buildJsonObject { put("ok", true) })
                val element = runCatching { SlackJson.parseToJsonElement(text) }.getOrNull()
                val root = element as? JsonObject
                    ?: return SlackApiResult.Error(SlackApiError(response.code, "Slack API error ${response.code}"))
                if (root["ok"]?.jsonPrimitive?.contentOrNull == "false") {
                    return SlackApiResult.Error(parseError(response.code, text, response.header("Retry-After")))
                }
                SlackApiResult.Ok(root)
            }
        } catch (e: Exception) {
            SlackApiResult.Error(
                SlackApiError(0, "network error: ${redact(e.message ?: e.javaClass.simpleName)}")
            )
        }
    }

    /** JSON body wali Web API call — blocking; caller `Dispatchers.IO` par chalaye. */
    fun callJson(method: String, jsonBody: JsonObject? = null): SlackApiResult {
        val bodyText = jsonBody?.let { SlackJson.encodeToString(JsonObject.serializer(), it) } ?: "{}"
        val request = baseRequest(method)
            .post(bodyText.toRequestBody("application/json".toMediaType()))
            .build()
        return execute(request)
    }

    /** GET wali Web API call — query params URL me. */
    fun callGet(method: String, query: Map<String, String> = emptyMap()): SlackApiResult {
        val url = buildString {
            append("$SLACK_API_BASE/$method")
            if (query.isNotEmpty()) {
                append("?")
                append(query.entries.joinToString("&") {
                    "${java.net.URLEncoder.encode(it.key, "UTF-8")}=${java.net.URLEncoder.encode(it.value, "UTF-8")}"
                })
            }
        }
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "HermesAgent-Android")
            .get().build()
        return execute(request)
    }

    /** Multipart call — file upload ke liye (`files.uploadV2`). */
    fun callMultipart(
        method: String,
        fields: Map<String, String>,
        files: List<Pair<String, File>>
    ): SlackApiResult {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
        for ((key, value) in fields) multipart.addFormDataPart(key, value)
        for ((fileName, file) in files) {
            multipart.addFormDataPart("file", fileName, file.asRequestBody("application/octet-stream".toMediaType()))
        }
        val request = Request.Builder().url("$SLACK_API_BASE/$method")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "HermesAgent-Android")
            .post(multipart.build()).build()
        return execute(request)
    }

    /** Kachcha GET — file download ke liye (token header ke saath). */
    fun getBytes(url: String, maxBytes: Long = 32L * 1024 * 1024): Triple<Int, ByteArray?, String?> {
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "HermesAgent-Android")
            .get().build()
        return try {
            http.newCall(request).execute().use { response ->
                val bytes = response.body?.bytes()
                if (bytes != null && bytes.size > maxBytes) {
                    Triple(response.code, null, response.header("Content-Type"))
                } else {
                    Triple(response.code, bytes, response.header("Content-Type"))
                }
            }
        } catch (e: Exception) {
            Triple(0, null, null)
        }
    }

    /** `auth.test` — bot ki pehchan (team_id, bot user_id). */
    suspend fun authTest(): SlackAuthTest? = withContext(Dispatchers.IO) {
        val result = callJson("auth.test") as? SlackApiResult.Ok ?: return@withContext null
        runCatching { SlackJson.decodeFromJsonElement(SlackAuthTest.serializer(), result.body) }.getOrNull()
    }

    /** `chat.postMessage` — channel/thread me message. */
    suspend fun postMessage(
        channel: String,
        text: String,
        threadTs: String? = null,
        blocks: JsonArray? = null,
        replyBroadcast: Boolean = false,
        unfurlLinks: Boolean? = null,
        unfurlMedia: Boolean? = null
    ): SlackApiResult = withContext(Dispatchers.IO) {
        callJson(
            "chat.postMessage",
            buildJsonObject {
                put("channel", channel)
                put("text", text)
                put("mrkdwn", true)
                if (threadTs != null) put("thread_ts", threadTs)
                if (blocks != null) put("blocks", blocks)
                if (replyBroadcast) put("reply_broadcast", true)
                if (unfurlLinks != null) put("unfurl_links", unfurlLinks)
                if (unfurlMedia != null) put("unfurl_media", unfurlMedia)
            }
        )
    }

    /** `chat.postEphemeral` — sirf ek user ko dikhne wala message. */
    suspend fun postEphemeral(
        channel: String,
        user: String,
        text: String,
        threadTs: String? = null
    ): SlackApiResult = withContext(Dispatchers.IO) {
        callJson(
            "chat.postEphemeral",
            buildJsonObject {
                put("channel", channel)
                put("user", user)
                put("text", text)
                put("mrkdwn", true)
                if (threadTs != null) put("thread_ts", threadTs)
            }
        )
    }

    /** `chat.update` — pehle bheja message badlo. */
    suspend fun updateMessage(
        channel: String,
        ts: String,
        text: String,
        blocks: JsonArray? = null
    ): SlackApiResult = withContext(Dispatchers.IO) {
        callJson(
            "chat.update",
            buildJsonObject {
                put("channel", channel)
                put("ts", ts)
                put("text", text)
                if (blocks != null) put("blocks", blocks)
            }
        )
    }

    /** `chat.delete` — bot message hatao. */
    suspend fun deleteMessage(channel: String, ts: String): Boolean = withContext(Dispatchers.IO) {
        (callJson(
            "chat.delete",
            buildJsonObject { put("channel", channel); put("ts", ts) }
        ) as? SlackApiResult.Ok)?.body?.get("ok")?.jsonPrimitive?.contentOrNull == "true"
    }

    /** `conversations.open` — user id se DM channel id. */
    suspend fun openConversation(userId: String): String? = withContext(Dispatchers.IO) {
        val result = callJson(
            "conversations.open",
            buildJsonObject { put("users", userId) }
        ) as? SlackApiResult.Ok ?: return@withContext null
        runCatching { SlackJson.decodeFromJsonElement(SlackOpenResult.serializer(), result.body) }
            .getOrNull()?.channel?.id
    }

    /** `conversations.replies` — thread ke messages (1s/2s backoff asal jaisa). */
    suspend fun listThreadReplies(
        channel: String,
        threadTs: String,
        limit: Int = 100
    ): List<SlackMessage> = withContext(Dispatchers.IO) {
        var attempt = 0
        var delayMs = 1000L
        while (attempt < 3) {
            val result = callJson(
                "conversations.replies",
                buildJsonObject {
                    put("channel", channel)
                    put("ts", threadTs)
                    put("limit", limit)
                }
            )
            if (result is SlackApiResult.Ok) {
                val messages = result.body["messages"]?.jsonArray ?: return@withContext emptyList()
                return@withContext messages.mapNotNull {
                    runCatching { SlackJson.decodeFromJsonElement(SlackMessage.serializer(), it) }.getOrNull()
                }
            }
            val error = (result as? SlackApiResult.Error)?.error
            val isRateLimit = error?.isRateLimit == true
            if (!isRateLimit || attempt == 2) return@withContext emptyList()
            kotlinx.coroutines.delay(delayMs)
            delayMs *= 2
            attempt++
        }
        emptyList()
    }

    /** `conversations.history` — channel history backfill. */
    suspend fun listChannelHistory(channel: String, limit: Int = 50): List<SlackMessage> =
        withContext(Dispatchers.IO) {
            val result = callJson(
                "conversations.history",
                buildJsonObject { put("channel", channel); put("limit", limit) }
            ) as? SlackApiResult.Ok ?: return@withContext emptyList()
            val messages = result.body["messages"]?.jsonArray ?: return@withContext emptyList()
            messages.mapNotNull {
                runCatching { SlackJson.decodeFromJsonElement(SlackMessage.serializer(), it) }.getOrNull()
            }
        }

    /** `conversations.info` — channel fetch (cache miss par REST). */
    suspend fun fetchChannel(channelId: String): SlackChannel? = withContext(Dispatchers.IO) {
        val result = callJson(
            "conversations.info",
            buildJsonObject { put("channel", channelId) }
        ) as? SlackApiResult.Ok ?: return@withContext null
        val channelObj = result.body["channel"]?.jsonObject ?: return@withContext null
        runCatching { SlackJson.decodeFromJsonElement(SlackChannel.serializer(), channelObj) }.getOrNull()
    }

    /** `users.info` — user fetch (name/is_bot ke liye). */
    suspend fun fetchUser(userId: String): SlackUser? = withContext(Dispatchers.IO) {
        val result = callJson(
            "users.info",
            buildJsonObject { put("user", userId) }
        ) as? SlackApiResult.Ok ?: return@withContext null
        val userObj = result.body["user"]?.jsonObject ?: return@withContext null
        runCatching { SlackJson.decodeFromJsonElement(SlackUser.serializer(), userObj) }.getOrNull()
    }

    /** `reactions.add` / `reactions.remove` — message par reaction. */
    suspend fun setReaction(channel: String, ts: String, name: String, add: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val result = callJson(
                if (add) "reactions.add" else "reactions.remove",
                buildJsonObject {
                    put("channel", channel)
                    put("timestamp", ts)
                    put("name", name)
                }
            )
            result is SlackApiResult.Ok
        }

    /** `chat.getPermalink` — message ka permalink. */
    suspend fun getPermalink(channel: String, ts: String): String? = withContext(Dispatchers.IO) {
        val result = callJson(
            "chat.getPermalink",
            buildJsonObject { put("channel", channel); put("message_ts", ts) }
        ) as? SlackApiResult.Ok ?: return@withContext null
        result.body["permalink"]?.jsonPrimitive?.contentOrNull
    }

    /** Asal `_session_status_method` — Agent Sessions API ho toh wahi, warna legacy. */
    suspend fun setSessionStatus(
        channelId: String,
        threadTs: String,
        status: String,
        useAgentSessions: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val result = if (useAgentSessions) {
            callJson(
                "agents.sessions.setStatus",
                buildJsonObject {
                    put("channel_id", channelId)
                    put("thread_ts", threadTs)
                    put("status", status)
                }
            )
        } else {
            callJson(
                "assistant.threads.setStatus",
                buildJsonObject {
                    put("channel_id", channelId)
                    put("thread_ts", threadTs)
                    put("status", status)
                }
            )
        }
        result is SlackApiResult.Ok
    }

    /** Asal `_session_title_method` — Agent Sessions rename, warna legacy setTitle. */
    suspend fun setSessionTitle(
        channelId: String,
        threadTs: String,
        title: String,
        useAgentSessions: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val result = if (useAgentSessions) {
            callJson(
                "agents.sessions.rename",
                buildJsonObject {
                    put("channel_id", channelId)
                    put("thread_ts", threadTs)
                    put("title", title)
                }
            )
        } else {
            callJson(
                "assistant.threads.setTitle",
                buildJsonObject {
                    put("channel_id", channelId)
                    put("thread_ts", threadTs)
                    put("title", title)
                }
            )
        }
        result is SlackApiResult.Ok
    }

    /** `assistant.threads.setSuggestedPrompts` — DM thread me suggested prompts. */
    suspend fun setSuggestedPrompts(
        channelId: String,
        threadTs: String,
        title: String,
        prompts: List<Map<String, String>>
    ): Boolean = withContext(Dispatchers.IO) {
        val promptsArray = kotlinx.serialization.json.JsonArray(
            prompts.map { prompt ->
                buildJsonObject {
                    prompt.forEach { (k, v) -> put(k, v) }
                }
            }
        )
        val result = callJson(
            "assistant.threads.setSuggestedPrompts",
            buildJsonObject {
                put("channel_id", channelId)
                put("thread_ts", threadTs)
                put("title", title)
                put("prompts", promptsArray)
            }
        )
        result is SlackApiResult.Ok
    }

    /** Native streaming — `chat.startStream` (Agents & AI Apps feature). */
    suspend fun startStream(channel: String, threadTs: String, text: String): SlackApiResult =
        withContext(Dispatchers.IO) {
            callJson(
                "chat.startStream",
                buildJsonObject {
                    put("channel", channel)
                    put("thread_ts", threadTs)
                    put("text", text)
                }
            )
        }

    /** Native streaming — `chat.appendStream`. */
    suspend fun appendStream(channel: String, threadTs: String, streamTs: String, text: String): SlackApiResult =
        withContext(Dispatchers.IO) {
            callJson(
                "chat.appendStream",
                buildJsonObject {
                    put("channel", channel)
                    put("thread_ts", threadTs)
                    put("stream_ts", streamTs)
                    put("text", text)
                }
            )
        }

    /** Native streaming — `chat.stopStream`. */
    suspend fun stopStream(channel: String, threadTs: String, streamTs: String, text: String): SlackApiResult =
        withContext(Dispatchers.IO) {
            callJson(
                "chat.stopStream",
                buildJsonObject {
                    put("channel", channel)
                    put("thread_ts", threadTs)
                    put("stream_ts", streamTs)
                    put("text", text)
                }
            )
        }

    /** `files.uploadV2` — file upload (image/video/document). */
    suspend fun uploadFile(
        channel: String,
        file: File,
        fileName: String,
        title: String? = null,
        threadTs: String? = null,
        initialComment: String? = null
    ): SlackApiResult = withContext(Dispatchers.IO) {
        val fields = mutableMapOf(
            "channel_id" to channel,
            "filename" to fileName
        )
        if (title != null) fields["title"] = title
        if (threadTs != null) fields["thread_ts"] = threadTs
        if (initialComment != null) fields["initial_comment"] = initialComment
        callMultipart("files.uploadV2", fields, listOf(fileName to file))
    }

    /** Asal `_download_slack_file_bytes` — 3 attempts on 429/5xx/timeout. */
    suspend fun downloadFileBytes(
        url: String,
        maxBytes: Long = 32L * 1024 * 1024
    ): Pair<Int, ByteArray?> = withContext(Dispatchers.IO) {
        var attempt = 0
        var delayMs = 1000L
        while (true) {
            val (code, bytes, _) = getBytes(url, maxBytes)
            val retryable = code == 429 || code >= 500 || code == 0
            if (!retryable || attempt >= 2) return@withContext code to bytes
            kotlinx.coroutines.delay(delayMs)
            delayMs *= 2
            attempt++
        }
        @Suppress("UNREACHABLE_CODE")
        0 to null
    }

    companion object {
        private const val TAG = "SlackApiClient"
        fun logRedacted(client: SlackApiClient, message: String) {
            Log.w(TAG, client.redact(message))
        }
    }
}
