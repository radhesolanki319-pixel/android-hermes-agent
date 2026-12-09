package com.hermes.agent.plugins.platforms.telegram

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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

// Telegram Bot API client — asal python-telegram-bot `Bot` ka seedha
// OkHttp roop. Android par koi PTB nahi; Bot API hi sach hai.
//
// Base URL default `https://api.telegram.org/bot<token>`; `base_url`
// (local telegram-bot-api) ho toh wahi. Token kabhi log nahi hota —
// galti wale text se token hata kar hi log kiya jata hai (asal
// `_redact_telegram_error_text`).

/** Public Bot API host — fallback transport isi par chalta hai. */
const val TELEGRAM_API_HOST = "api.telegram.org"

/** `getUpdates` long-poll timeout — asal PTB default ke kareeb. */
const val TELEGRAM_LONG_POLL_TIMEOUT_SECONDS = 50L

/** Public Bot API par `getFile` cap — 20MB (local api par 2GB). */
const val TELEGRAM_PUBLIC_GET_FILE_MAX_BYTES = 20L * 1024 * 1024

/** Local telegram-bot-api par `getFile` cap — 2GB. */
const val TELEGRAM_LOCAL_GET_FILE_MAX_BYTES = 2L * 1024 * 1024 * 1024

/** Media send read timeout — asal `_MEDIA_SEND_READ_TIMEOUT` 60s. */
const val TELEGRAM_MEDIA_SEND_READ_TIMEOUT_SECONDS = 60L

/** Ek Bot API call ka natija — kamyab JSON ya typed galti. */
sealed class TelegramApiResult {
    data class Ok(val body: JsonObject) : TelegramApiResult()
    data class Error(val error: TelegramApiError) : TelegramApiResult()
}

/**
 * Bot API client. `token` sirf memory me rehta hai — Keystore/config
 * se aata hai, kabhi file ya log me nahi likha jata.
 */
class TelegramApiClient(
    private val token: String,
    baseUrl: String? = null,
    private val http: OkHttpClient = defaultTelegramHttpClient()
) {
    private val apiBase: String = run {
        val base = baseUrl?.trim()?.trimEnd('/')?.ifEmpty { null }
            ?: "https://$TELEGRAM_API_HOST"
        "$base/bot$token"
    }

    /** Token ko galti/log text se hatao — kabhi leak nahi. */
    fun redact(text: String): String = text.replace(token, "[REDACTED]")

    /** Ek Bot API method — JSON body, `ok`/`result`/`description` parse. */
    fun call(method: String, params: Map<String, Any?> = emptyMap(), timeoutSeconds: Long = 30): TelegramApiResult {
        val bodyJson = buildJsonObject {
            for ((key, value) in params) {
                when (value) {
                    null -> {}
                    is String -> put(key, value)
                    is Number -> put(key, value.toString())
                    is Boolean -> put(key, value)
                    is JsonObject -> put(key, value)
                    else -> put(key, value.toString())
                }
            }
        }
        val body = TelegramJson.encodeToString(JsonObject.serializer(), bodyJson)
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$apiBase/$method")
            .post(body)
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return TelegramApiResult.Error(TelegramApiError.fromBody(response.code, text))
                }
                val root = runCatching { TelegramJson.parseToJsonElement(text).let { it as? JsonObject } }.getOrNull()
                if (root == null) {
                    return TelegramApiResult.Error(TelegramApiError(response.code, "Telegram API error ${response.code}"))
                }
                val ok = root["ok"]?.jsonPrimitive?.let {
                    runCatching { it.content.toBoolean() }.getOrDefault(false)
                } ?: false
                if (!ok) {
                    return TelegramApiResult.Error(TelegramApiError.fromBody(response.code, text))
                }
                TelegramApiResult.Ok(root)
            }
        } catch (e: Exception) {
            TelegramApiResult.Error(TelegramApiError(0, "network error: ${redact(e.message ?: e.javaClass.simpleName)}"))
        }
    }

    /** `getMe` — bot ki pehchan (username/id). */
    fun getMe(): TelegramUser? {
        val result = call("getMe") as? TelegramApiResult.Ok ?: return null
        val obj = result.body["result"] as? JsonObject ?: return null
        return runCatching { TelegramJson.decodeFromJsonElement(TelegramUser.serializer(), obj) }.getOrNull()
    }

    /**
     * `getUpdates` — long poll. `offset` = aakhri update_id + 1;
     * `dropPending` = cold boot par purani queue chhodo (asal default
     * True). Khali list matlab timeout, galti nahi.
     */
    fun getUpdates(offset: Long? = null, dropPending: Boolean = false): List<TelegramUpdate> {
        val params = mutableMapOf<String, Any?>("timeout" to TELEGRAM_LONG_POLL_TIMEOUT_SECONDS)
        offset?.let { params["offset"] = it }
        if (dropPending) params["drop_pending_updates"] = true
        val result = call("getUpdates", params, timeoutSeconds = TELEGRAM_LONG_POLL_TIMEOUT_SECONDS + 10)
        if (result is TelegramApiResult.Error) {
            // 409 = doosri jagah polling — adapter iska alag se faisla karta hai.
            throw TelegramPollingException(result.error)
        }
        val ok = result as? TelegramApiResult.Ok ?: return emptyList()
        val arr = ok.body["result"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            runCatching { TelegramJson.decodeFromJsonElement(TelegramUpdate.serializer(), el) }.getOrNull()
        }
    }

    /** `deleteWebhook` — polling shuru karne se pehle purana webhook hatao. */
    fun deleteWebhook(dropPending: Boolean = false): Boolean {
        val result = call("deleteWebhook", mapOf("drop_pending_updates" to dropPending))
        return result is TelegramApiResult.Ok
    }

    /** `setWebhook` — sirf jab user ne public URL + secret diya ho. */
    fun setWebhook(url: String, secretToken: String, dropPending: Boolean = false): Boolean {
        val result = call(
            "setWebhook",
            mapOf("url" to url, "secret_token" to secretToken, "drop_pending_updates" to dropPending)
        )
        return result is TelegramApiResult.Ok
    }

    /** `sendMessage` — seedha ek text message; message_id wapas. */
    fun sendMessage(
        chatId: Any,
        text: String,
        parseMode: String? = null,
        replyToMessageId: Long? = null,
        messageThreadId: Long? = null,
        disableNotification: Boolean = false,
        disableWebPagePreview: Boolean = false
    ): TelegramApiResult {
        val params = mutableMapOf<String, Any?>(
            "chat_id" to chatId,
            "text" to text,
            "disable_notification" to disableNotification
        )
        parseMode?.let { params["parse_mode"] = it }
        replyToMessageId?.let { params["reply_to_message_id"] = it }
        messageThreadId?.let { params["message_thread_id"] = it }
        if (disableWebPagePreview) params["link_preview_options"] = buildJsonObject { put("is_disabled", true) }
        return call("sendMessage", params)
    }

    /** `sendChatAction` — typing bubble (har ~5s me dobara). */
    fun sendChatAction(chatId: Any, action: String = "typing", messageThreadId: Long? = null): Boolean {
        val params = mutableMapOf<String, Any?>("chat_id" to chatId, "action" to action)
        messageThreadId?.let { params["message_thread_id"] = it }
        return call("sendChatAction", params) is TelegramApiResult.Ok
    }

    /** `editMessageText` — streaming draft ya final edit. */
    fun editMessageText(
        chatId: Any,
        messageId: Long,
        text: String,
        parseMode: String? = null
    ): TelegramApiResult {
        val params = mutableMapOf<String, Any?>(
            "chat_id" to chatId,
            "message_id" to messageId,
            "text" to text
        )
        parseMode?.let { params["parse_mode"] = it }
        return call("editMessageText", params)
    }

    /** `deleteMessage` — sach/fail. */
    fun deleteMessage(chatId: Any, messageId: Long): Boolean {
        val result = call("deleteMessage", mapOf("chat_id" to chatId, "message_id" to messageId))
        return result is TelegramApiResult.Ok
    }

    /** `setMyCommands` — bot menu (asal command fingerprint se). */
    fun setMyCommands(commands: List<Pair<String, String>>, scopeChatId: Long? = null): Boolean {
        val arr = kotlinx.serialization.json.buildJsonArray {
            for ((command, description) in commands) {
                add(buildJsonObject { put("command", command); put("description", description) })
            }
        }
        val params = mutableMapOf<String, Any?>("commands" to arr)
        scopeChatId?.let {
            params["scope"] = buildJsonObject {
                put("type", "chat")
                put("chat_id", it)
            }
        }
        return call("setMyCommands", params) is TelegramApiResult.Ok
    }

    /** `answerCallbackQuery` — button dabane ka jawab (text/toast). */
    fun answerCallbackQuery(callbackQueryId: String, text: String? = null, showAlert: Boolean = false): Boolean {
        val params = mutableMapOf<String, Any?>("callback_query_id" to callbackQueryId, "show_alert" to showAlert)
        text?.let { params["text"] = it }
        return call("answerCallbackQuery", params) is TelegramApiResult.Ok
    }

    /** `answerInlineQuery` — inline khoj ke natije (50/page). */
    fun answerInlineQuery(
        inlineQueryId: String,
        results: List<JsonObject>,
        cacheTimeSeconds: Int = 10,
        nextOffset: String = ""
    ): Boolean {
        val params = mutableMapOf<String, Any?>(
            "inline_query_id" to inlineQueryId,
            "results" to kotlinx.serialization.json.buildJsonArray { results.forEach { add(it) } },
            "cache_time" to cacheTimeSeconds,
            "next_offset" to nextOffset
        )
        return call("answerInlineQuery", params) is TelegramApiResult.Ok
    }

    /** `setMessageReaction` — processing shuru/khatm wali reaction. */
    fun setMessageReaction(chatId: Any, messageId: Long, emoji: String?): Boolean {
        val params = mutableMapOf<String, Any?>("chat_id" to chatId, "message_id" to messageId)
        if (emoji != null) {
            params["reaction"] = kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("type", "emoji"); put("emoji", emoji) })
            }
        } else {
            params["reaction"] = kotlinx.serialization.json.buildJsonArray { }
        }
        return call("setMessageReaction", params) is TelegramApiResult.Ok
    }

    /** `sendPhoto` / `sendVideo` / `sendDocument` / `sendVoice` / `sendAnimation` — file upload. */
    fun sendMediaFile(
        method: String,
        chatId: Any,
        fileField: String,
        file: File,
        caption: String? = null,
        replyToMessageId: Long? = null,
        messageThreadId: Long? = null,
        durationSeconds: Int? = null
    ): TelegramApiResult {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId.toString())
            .addFormDataPart(fileField, file.name, file.asRequestBody("application/octet-stream".toMediaType()))
        caption?.let { multipart.addFormDataPart("caption", it) }
        replyToMessageId?.let { multipart.addFormDataPart("reply_to_message_id", it.toString()) }
        messageThreadId?.let { multipart.addFormDataPart("message_thread_id", it.toString()) }
        durationSeconds?.let { multipart.addFormDataPart("duration", it.toString()) }
        val request = Request.Builder()
            .url("$apiBase/$method")
            .post(multipart.build())
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return TelegramApiResult.Error(TelegramApiError.fromBody(response.code, text))
                }
                val root = runCatching { TelegramJson.parseToJsonElement(text).let { it as? JsonObject } }.getOrNull()
                    ?: return TelegramApiResult.Error(TelegramApiError(response.code, "Telegram API error ${response.code}"))
                TelegramApiResult.Ok(root)
            }
        } catch (e: Exception) {
            TelegramApiResult.Error(TelegramApiError(0, "network error: ${redact(e.message ?: e.javaClass.simpleName)}"))
        }
    }

    /** `getFile` — file path nikalo, phir `downloadFile` se download karo. */
    fun getFilePath(fileId: String): String? {
        val result = call("getFile", mapOf("file_id" to fileId)) as? TelegramApiResult.Ok ?: return null
        val obj = result.body["result"] as? JsonObject ?: return null
        return obj["file_path"]?.jsonPrimitive?.contentOrNull
    }

    /** File download — `https://api.telegram.org/file/bot<token>/<path>`. */
    fun downloadFile(filePath: String, dest: File, maxBytes: Long = TELEGRAM_PUBLIC_GET_FILE_MAX_BYTES): Boolean {
        // apiBase = `<host>/bot<token>`; file host wahi host, `/file/bot<token>/...`.
        val fileBase = apiBase.substringBefore("/bot$token") + "/file/bot$token"
        val request = Request.Builder()
            .url("$fileBase/$filePath")
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                var written = 0L
                dest.outputStream().use { out ->
                    val buf = ByteArray(8192)
                    var read: Int
                    val stream = body.byteStream()
                    while (stream.read(buf).also { read = it } != -1) {
                        written += read
                        if (written > maxBytes) return false
                        out.write(buf, 0, read)
                    }
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}

/** Polling wali galti — adapter 409 (conflict) ko alag pehchanta hai. */
class TelegramPollingException(val error: TelegramApiError) : Exception(error.description)

/** Telegram ke liye OkHttp defaults — lamba read timeout (long poll). */
fun defaultTelegramHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(TELEGRAM_LONG_POLL_TIMEOUT_SECONDS + 15, TimeUnit.SECONDS)
    .writeTimeout(TELEGRAM_MEDIA_SEND_READ_TIMEOUT_SECONDS + 15, TimeUnit.SECONDS)
    .build()
