package com.hermes.agent.plugins.platforms.line

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.hmacSha256Base64
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.util.UUID

// LINE adapter — asal `plugins/platforms/line/adapter.py`
// (`LineAdapter`, 996 lines) ka Android roop.
//
// Transport: aiohttp only, raw REST — koi `line-bot-sdk` nahi.
// Inbound `POST /line/webhook` (HMAC-SHA256 signature), outbound
// `https://api.line.me/v2/bot/message/{reply,push}`, media
// `https://api-data.line.me/v2/bot/message/{id}/content`.
// Phone par sunne wala socket nahi — `handleWebhook` entry point
// gateway route se judta hai (HermesApp wiring pending).
//
// Android form: webhook entry point + REST send + slow-LLM postback
// button cache (reply token 60 s me khatm hota hai, isliye lamba jawab
// button se dikhaya jata hai). Token/config sirf user-saved jagah se.

/** LINE API base — asal endpoints. */
const val LINE_API_BASE = "https://api.line.me/v2/bot"
const val LINE_API_DATA_BASE = "https://api-data.line.me/v2/bot"

/** Per-bubble limits — asal hard 5000, safe chunk 4500, max 5/call. */
const val LINE_BUBBLE_HARD_LIMIT = 5000
const val LINE_BUBBLE_SAFE_CHUNK = 4500
const val LINE_MAX_MESSAGES_PER_CALL = 5

/** Reply token TTL — asal 50 s (LINE ~60 s). */
const val LINE_REPLY_TOKEN_TTL_SECONDS = 50L

/** Webhook body cap — asal 1,048,576. */
const val LINE_WEBHOOK_MAX_BODY_BYTES = 1_048_576

/** Default port — asal `LINE_PORT = 8646`. */
const val LINE_DEFAULT_PORT = 8646

/** Slow-response threshold — asal 45.0 s. */
const val LINE_DEFAULT_SLOW_RESPONSE_THRESHOLD_SECONDS = 45.0

/** Media size caps — asal image 10 MB, audio/video 200 MB. */
const val LINE_IMAGE_MAX_BYTES = 10L * 1024 * 1024
const val LINE_AUDIO_VIDEO_MAX_BYTES = 200L * 1024 * 1024

/** Adapter config — asal `extra` + env wale keys. */
data class LineAdapterConfig(
    val channelAccessToken: String,
    val channelSecret: String,
    val port: Int = LINE_DEFAULT_PORT,
    val host: String? = null,
    val publicUrl: String? = null,
    val allowedUsers: Set<String> = emptySet(),
    val allowedGroups: Set<String> = emptySet(),
    val allowedRooms: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    val slowResponseThresholdSeconds: Double = LINE_DEFAULT_SLOW_RESPONSE_THRESHOLD_SECONDS,
    val pendingText: String? = null,
    val buttonLabel: String? = null,
    val deliveredText: String? = null,
    val interruptedText: String? = null,
    val expiredText: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(channelAccessToken: String, channelSecret: String, extra: Map<String, Any?>): LineAdapterConfig =
            LineAdapterConfig(
                channelAccessToken = channelAccessToken,
                channelSecret = channelSecret,
                port = (extra["port"] as? Number)?.toInt()
                    ?: extra["port"]?.toString()?.toIntOrNull() ?: LINE_DEFAULT_PORT,
                host = extraString(extra, "host"),
                publicUrl = extraString(extra, "public_url"),
                allowedUsers = (extra["allowed_users"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                allowedGroups = (extra["allowed_groups"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                allowedRooms = (extra["allowed_rooms"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                allowAllUsers = extraBool(extra, "allow_all_users", false),
                slowResponseThresholdSeconds = (extra["slow_response_threshold"] as? Number)?.toDouble()
                    ?: extra["slow_response_threshold"]?.toString()?.toDoubleOrNull()
                    ?: LINE_DEFAULT_SLOW_RESPONSE_THRESHOLD_SECONDS,
                extra = extra
            )
    }
}

/** Inbound LINE event — asal `_handle_message_event` ka `MessageEvent`. */
data class LineInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val messageId: String,
    val replyToken: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val raw: JsonObject
)

/** Postback button state — asal `RequestCache` + `State` enum. */
enum class LinePostbackState { PENDING, READY, DELIVERED, ERROR }

data class LinePostbackEntry(
    val requestId: String,
    var state: LinePostbackState,
    var chunks: List<JsonObject> = emptyList()
)

/** Webhook signature — asal `verify_line_signature`: base64(HMAC-SHA256(secret, body)). */
fun verifyLineSignature(channelSecret: String, rawBody: ByteArray, signature: String?): Boolean {
    if (signature.isNullOrEmpty() || channelSecret.isEmpty() || rawBody.isEmpty()) return false
    val computed = hmacSha256Base64(channelSecret.toByteArray(Charsets.UTF_8), rawBody)
    return computed == signature
}

/** Markdown strip (URLs bacha kar) — asal `strip_markdown_preserving_urls`. */
fun stripMarkdownPreservingUrls(text: String): String {
    var out = text
    out = out.replace(Regex("```[a-zA-Z]*\n?"), "").replace("```", "")
    out = out.replace(Regex("`([^`]*)`"), "$1")
    out = out.replace(Regex("\\[([^\\]]*)\\]\\(([^)]+)\\)"), "$1 ($2)")
    out = out.replace(Regex("(\\*\\*|__)(.*?)\\1"), "$2")
    out = out.replace(Regex("(\\*|_)(.*?)\\1"), "$2")
    out = out.replace(Regex("^#{1,6}\\s+", RegexOption.MULTILINE), "")
    out = out.replace(Regex("^- ", RegexOption.MULTILINE), "• ")
    return out
}

/** Text ko LINE bubbles me kaatna — asal `split_for_line` (≤4500, max 5). */
fun splitForLine(text: String): List<String> {
    if (text.length <= LINE_BUBBLE_SAFE_CHUNK) return listOf(text)
    val out = mutableListOf<String>()
    var rest = text
    while (rest.length > LINE_BUBBLE_SAFE_CHUNK && out.size < LINE_MAX_MESSAGES_PER_CALL - 1) {
        val cut = rest.substring(0, LINE_BUBBLE_SAFE_CHUNK)
        val br = cut.lastIndexOf("\n\n").takeIf { it > LINE_BUBBLE_SAFE_CHUNK / 2 }
            ?: cut.lastIndexOf('\n').takeIf { it > LINE_BUBBLE_SAFE_CHUNK / 2 }
            ?: cut.lastIndexOf(' ').takeIf { it > LINE_BUBBLE_SAFE_CHUNK / 3 }
            ?: LINE_BUBBLE_SAFE_CHUNK
        out.add(rest.substring(0, br).trimEnd())
        rest = rest.substring(br).trimStart()
    }
    if (rest.isNotEmpty()) {
        out.add(if (rest.length > LINE_BUBBLE_HARD_LIMIT) rest.take(LINE_BUBBLE_HARD_LIMIT - 1) + "…" else rest)
    }
    return out
}

/** Postback button message — asal `build_postback_button_message`. */
fun buildLinePostbackButton(requestId: String, pendingText: String, buttonLabel: String): JsonObject {
    val label = buttonLabel.take(20)
    return buildJsonObject {
        put("type", "template")
        put("altText", pendingText.take(400))
        put("template", buildJsonObject {
            put("type", "buttons")
            put("text", pendingText.take(160))
            put("actions", JsonArray(listOf(
                buildJsonObject {
                    put("type", "postback")
                    put("label", label)
                    put("data", PlatformJson.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject {
                            put("action", "show_response")
                            put("request_id", requestId)
                        }
                    ))
                    put("displayText", pendingText.take(300))
                }
            )))
        })
    }
}

class LineAdapter(
    private val config: LineAdapterConfig,
    private val onMessage: suspend (LineInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val dedup = PlatformDedup(maxSize = 1000)
    private val replyTokens = HashMap<String, Pair<String, Long>>()
    private val postbacks = HashMap<String, LinePostbackEntry>()
    private var botUserId: String? = null

    private fun authHeaders(): Map<String, String> =
        mapOf(
            "Authorization" to "Bearer ${config.channelAccessToken}",
            "Content-Type" to "application/json"
        )

    /** Asal `connect()` — credentials hain toh tayyar; bot userId best-effort. */
    suspend fun connect(): Boolean {
        if (config.channelAccessToken.isBlank() || config.channelSecret.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "line_missing_credentials"
            return false
        }
        state = PlatformConnectionState.CONNECTED
        val info = platformGet(http, "$LINE_API_BASE/info", authHeaders())
        botUserId = info.jsonObjectOrNull()?.get("userId")?.jsonPrimitive?.contentOrNull
        return true
    }

    fun disconnect() {
        state = PlatformConnectionState.DISCONNECTED
    }

    /**
     * Asal `_handle_webhook` — POST `/line/webhook`.
     * Returns HTTP status (hamesha 200 success path par; LINE non-2xx
     * par ek din tak redeliver karta hai).
     */
    suspend fun handleWebhook(rawBody: ByteArray, signature: String?): Int {
        if (rawBody.size > LINE_WEBHOOK_MAX_BODY_BYTES) return 413
        if (!verifyLineSignature(config.channelSecret, rawBody, signature)) return 401
        val payload = runCatching {
            PlatformJson.parseToJsonElement(String(rawBody, Charsets.UTF_8)) as? JsonObject
        }.getOrNull() ?: return 400
        for (event in payload["events"]?.jsonArray.orEmpty()) {
            runCatching { dispatchEvent(event.jsonObject) }
        }
        return 200
    }

    private suspend fun dispatchEvent(event: JsonObject) {
        val webhookEventId = event["webhookEventId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (webhookEventId.isNotEmpty() && !dedup.remember(webhookEventId)) return
        val type = event["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        when (type) {
            "message" -> handleMessageEvent(event)
            "postback" -> handlePostbackEvent(event)
            "follow", "unfollow", "join", "leave" -> {
                Log.i("LineAdapter", "LINE $type event")
            }
            else -> { /* ignore */ }
        }
    }

    private fun allowedForSource(source: JsonObject): Boolean {
        if (config.allowAllUsers) return true
        val sourceType = source["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val id = when (sourceType) {
            "user" -> source["userId"]?.jsonPrimitive?.contentOrNull
            "group" -> source["groupId"]?.jsonPrimitive?.contentOrNull
            "room" -> source["roomId"]?.jsonPrimitive?.contentOrNull
            else -> null
        } ?: return false
        return when (sourceType) {
            "user" -> id in config.allowedUsers
            "group" -> id in config.allowedGroups
            "room" -> id in config.allowedRooms
            else -> false
        }
    }

    private suspend fun handleMessageEvent(event: JsonObject) {
        val source = event["source"]?.jsonObject ?: return
        if (!allowedForSource(source)) return
        val sourceUserId = source["userId"]?.jsonPrimitive?.contentOrNull
        if (sourceUserId != null && sourceUserId == botUserId) return
        val sourceType = source["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val (chatId, chatType) = when (sourceType) {
            "group" -> (source["groupId"]?.jsonPrimitive?.contentOrNull.orEmpty()) to "group"
            "room" -> (source["roomId"]?.jsonPrimitive?.contentOrNull.orEmpty()) to "room"
            else -> (sourceUserId.orEmpty()) to "dm"
        }
        val message = event["message"]?.jsonObject ?: return
        val messageId = message["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val msgType = message["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val replyToken = event["replyToken"]?.jsonPrimitive?.contentOrNull
        if (replyToken != null) {
            replyTokens[chatId] = replyToken to (System.currentTimeMillis() + LINE_REPLY_TOKEN_TTL_SECONDS * 1000)
        }
        val (text, mediaUrls, mediaTypes) = when (msgType) {
            "text" -> Triple(message["text"]?.jsonPrimitive?.contentOrNull.orEmpty(), emptyList(), emptyList())
            "sticker" -> {
                val keywords = message["keywords"]?.jsonArray.orEmpty()
                    .mapNotNull { it.jsonPrimitive.contentOrNull }.joinToString(", ")
                Triple(if (keywords.isEmpty()) "[sticker]" else "[sticker: $keywords]", emptyList(), emptyList())
            }
            "location" -> Triple(
                "[location: ${message["title"]?.jsonPrimitive?.contentOrNull.orEmpty()} " +
                    "${message["address"]?.jsonPrimitive?.contentOrNull.orEmpty()}]",
                emptyList(), emptyList()
            )
            "image", "video", "audio", "file" -> {
                val (url, type) = downloadMedia(messageId, msgType)
                Triple("[$msgType]", listOfNotNull(url), listOfNotNull(type))
            }
            else -> Triple("[unsupported message type: $msgType]", emptyList(), emptyList())
        }
        val inbound = LineInboundEvent(
            text = text,
            chatId = chatId,
            chatType = chatType,
            userId = sourceUserId ?: chatId,
            messageId = messageId,
            replyToken = replyToken,
            mediaUrls = mediaUrls,
            mediaTypes = mediaTypes,
            raw = event
        )
        if (chatType == "dm") sendTyping(chatId)
        val reply = onMessage(inbound)
        if (!reply.isNullOrEmpty()) send(chatId, reply)
    }

    /** Asal `_download_media` — `GET api-data.../content`, local cache. */
    private suspend fun downloadMedia(messageId: String, msgType: String): Pair<String?, String?> {
        val url = "$LINE_API_DATA_BASE/message/$messageId/content"
        val result = platformGet(http, url, authHeaders())
        if (result !is PlatformHttpResult.Ok) return null to null
        val ext = when (msgType) {
            "image" -> ".jpg"
            "audio" -> ".m4a"
            "video" -> ".mp4"
            else -> ".bin"
        }
        val dir = java.io.File(System.getProperty("java.io.tmpdir") ?: "/tmp", "hermes-line")
        dir.mkdirs()
        val file = java.io.File(dir, "$messageId$ext")
        runCatching { file.writeBytes(result.body.toByteArray(Charsets.ISO_8859_1)) }
        val mime = when (msgType) {
            "image" -> "image/jpeg"
            "audio" -> "audio/mp4"
            "video" -> "video/mp4"
            else -> "application/octet-stream"
        }
        return file.absolutePath to mime
    }

    /** Asal `_handle_postback_event` — slow-LLM button tap. */
    private suspend fun handlePostbackEvent(event: JsonObject) {
        val dataStr = event["postback"]?.jsonObject?.get("data")?.jsonPrimitive?.contentOrNull ?: return
        val data = runCatching {
            PlatformJson.parseToJsonElement(dataStr) as? JsonObject
        }.getOrNull() ?: return
        if (data["action"]?.jsonPrimitive?.contentOrNull != "show_response") return
        val requestId = data["request_id"]?.jsonPrimitive?.contentOrNull ?: return
        val entry = postbacks[requestId]
        val source = event["source"]?.jsonObject ?: return
        val chatId = source["userId"]?.jsonPrimitive?.contentOrNull
            ?: source["groupId"]?.jsonPrimitive?.contentOrNull
            ?: source["roomId"]?.jsonPrimitive?.contentOrNull ?: return
        val replyToken = event["replyToken"]?.jsonPrimitive?.contentOrNull
        when (entry?.state) {
            LinePostbackState.READY -> {
                val sent = sendMessages(chatId, entry.chunks, replyToken)
                if (sent) entry.state = LinePostbackState.DELIVERED
            }
            LinePostbackState.PENDING -> {
                replyToken?.let { sendReply(it, listOf(textMessage(config.pendingText ?: "Abhi soch rahi hoon…"))) }
            }
            LinePostbackState.ERROR -> {
                replyToken?.let { sendReply(it, listOf(textMessage(config.interruptedText ?: "Jawab ruk gaya."))) }
                entry.state = LinePostbackState.DELIVERED
            }
            LinePostbackState.DELIVERED -> {
                replyToken?.let { sendReply(it, listOf(textMessage(config.deliveredText ?: "Jawab bhej diya gaya."))) }
            }
            null -> {
                replyToken?.let { sendReply(it, listOf(textMessage(config.expiredText ?: "Button ki meead khatm ho gayi."))) }
            }
        }
    }

    private fun textMessage(text: String): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", text.take(LINE_BUBBLE_HARD_LIMIT))
    }

    /** Asal `send()` — postback cache check, phir `_send_text_chunks`. */
    suspend fun send(chatId: String, content: String): Boolean {
        val clean = stripMarkdownPreservingUrls(content)
        val chunks = splitForLine(clean).map { textMessage(it) }
        val entry = postbacks.values.firstOrNull { it.state == LinePostbackState.PENDING }
        if (entry != null) {
            entry.chunks = chunks
            entry.state = LinePostbackState.READY
            return true
        }
        return sendMessages(chatId, chunks, consumeReplyToken(chatId))
    }

    private fun consumeReplyToken(chatId: String): String? {
        val (token, expiresAt) = replyTokens.remove(chatId) ?: return null
        if (System.currentTimeMillis() > expiresAt) return null
        return token
    }

    /** Asal `_send_messages` — batch 5, reply phir push fallback. */
    private suspend fun sendMessages(chatId: String, messages: List<JsonObject>, replyToken: String?): Boolean {
        var ok = true
        var first = true
        for (batch in messages.chunked(LINE_MAX_MESSAGES_PER_CALL)) {
            val sent = if (first && replyToken != null) {
                first = false
                sendReply(replyToken, batch) || sendPush(chatId, batch)
            } else {
                first = false
                sendPush(chatId, batch)
            }
            if (!sent) ok = false
        }
        return ok
    }

    private suspend fun sendReply(replyToken: String, messages: List<JsonObject>): Boolean {
        val payload = buildJsonObject {
            put("replyToken", replyToken)
            put("messages", JsonArray(messages))
        }
        val result = platformPostJson(
            http, "$LINE_API_BASE/message/reply",
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            authHeaders()
        )
        return result is PlatformHttpResult.Ok
    }

    private suspend fun sendPush(chatId: String, messages: List<JsonObject>): Boolean {
        val payload = buildJsonObject {
            put("to", chatId)
            put("messages", JsonArray(messages))
        }
        val result = platformPostJson(
            http, "$LINE_API_BASE/message/push",
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            authHeaders()
        )
        if (result !is PlatformHttpResult.Ok) {
            Log.w("LineAdapter", "LINE push fail: ${(result as? PlatformHttpResult.Error)?.message}")
            return false
        }
        return true
    }

    /** Asal `send_typing` — DM only, `loadingSeconds` 5–60, 5-step. */
    suspend fun sendTyping(chatId: String) {
        if (!chatId.startsWith("U")) return
        val payload = buildJsonObject {
            put("chatId", chatId)
            put("loadingSeconds", 20)
        }
        platformPostJson(
            http, "$LINE_API_BASE/chat/loading/start",
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            authHeaders()
        )
    }

    /** Slow-LLM postback register — asal `_keep_typing` / `register_pending`. */
    fun registerPendingPostback(): String {
        val requestId = UUID.randomUUID().toString()
        postbacks[requestId] = LinePostbackEntry(requestId, LinePostbackState.PENDING)
        return requestId
    }

    fun getChatInfo(chatId: String): Map<String, String> {
        val type = when {
            chatId.startsWith("U") -> "dm"
            chatId.startsWith("C") -> "group"
            chatId.startsWith("R") -> "channel"
            else -> "dm"
        }
        return mapOf("name" to chatId, "type" to type)
    }
}
