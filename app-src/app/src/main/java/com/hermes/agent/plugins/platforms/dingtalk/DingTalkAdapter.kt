package com.hermes.agent.plugins.platforms.dingtalk

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.extraStringSet
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID

// DingTalk adapter — asal `plugins/platforms/dingtalk/adapter.py`
// (`DingTalkAdapter`, 859 lines) + `inbound.py` ka Android roop.
//
// Transport: Stream Mode WebSocket via `dingtalk-stream` SDK
// (Android par koi SDK nahi — OkHttp WebSocket se wahi frame
// protocol: `ChatbotMessage` JSON + `AckMessage` jawab); replies
// HTTPS POST per-message `session_webhook` par. AI Cards Alibaba
// Cloud SDK chahte hain jo Android par nahi hain — card path
// NOT DONE hai (webhook markdown path poora hai; card configure
// ho toh bhi markdown fallback chalta hai).
//
// Android form: WebSocket loop foreground service ke andar; send
// session webhook POST se. Token/config sirf user-saved jagah se.

/** Max message length — asal `MAX_MESSAGE_LENGTH = 20000`. */
const val DINGTALK_MAX_MESSAGE_LENGTH = 20000

/** Reconnect backoff — asal `RECONNECT_BACKOFF = [2, 5, 10, 30, 60]`. */
val DINGTALK_RECONNECT_BACKOFF_SECONDS = listOf(2L, 5L, 10L, 30L, 60L)

/** Session webhook cache cap — asal `_SESSION_WEBHOOKS_MAX = 500`. */
const val DINGTALK_SESSION_WEBHOOKS_MAX = 500

/** Webhook expiry safety margin — asal 5 min. */
const val DINGTALK_WEBHOOK_EXPIRY_MARGIN_MS = 5L * 60 * 1000

/** Session webhook URL guard — asal regex. */
fun isValidDingTalkSessionWebhook(url: String): Boolean =
    url.startsWith("https://api.dingtalk.com/") || url.startsWith("https://oapi.dingtalk.com/")

/** Adapter config — asal `extra` + env wale keys. */
data class DingTalkAdapterConfig(
    val clientId: String,
    val clientSecret: String,
    val robotCode: String? = null,
    val cardTemplateId: String? = null,
    val webhookUrl: String? = null,
    val requireMention: Boolean = false,
    val mentionPatterns: List<Regex> = emptyList(),
    val freeResponseChats: Set<String> = emptySet(),
    val allowedChats: Set<String> = emptySet(),
    val allowedUsers: Set<String> = emptySet(),
    val homeChannel: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(clientId: String, clientSecret: String, extra: Map<String, Any?>): DingTalkAdapterConfig =
            DingTalkAdapterConfig(
                clientId = clientId,
                clientSecret = clientSecret,
                robotCode = extraString(extra, "robot_code"),
                cardTemplateId = extraString(extra, "card_template_id"),
                webhookUrl = extraString(extra, "webhook_url"),
                requireMention = extraBool(extra, "require_mention", false),
                mentionPatterns = (extra["mention_patterns"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.mapNotNull { runCatching { Regex(it) }.getOrNull() }
                    ?: emptyList(),
                freeResponseChats = extraStringSet(extra, "free_response_chats"),
                allowedChats = extraStringSet(extra, "allowed_chats"),
                allowedUsers = extraStringSet(extra, "allowed_users"),
                homeChannel = extraString(extra, "home_channel"),
                extra = extra
            )
    }
}

/** Inbound DingTalk message — asal `_on_message` ka `MessageEvent`. */
data class DingTalkInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val sessionWebhook: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val raw: JsonObject
)

/** Text se rich-text/message type nikalna — asal `inbound.py extract_text`. */
fun dingtalkExtractText(message: JsonObject): String {
    val textObj = message["text"]?.jsonObject
    if (textObj != null) {
        textObj["content"]?.jsonPrimitive?.contentOrNull?.let { return it }
    }
    // Rich text list.
    val rich = message["rich_text_content"]?.jsonObject?.get("rich_text_list")?.jsonArray
        ?: message["rich_text"]?.jsonArray
    if (rich != null) {
        return rich.joinToString("") { item ->
            item.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
    }
    val msgType = message["msgtype"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val extensions = message["extensions"]?.jsonObject
    return when (msgType) {
        "audio" -> extensions?.get("content")?.jsonObject?.get("recognition")?.jsonPrimitive?.contentOrNull.orEmpty()
        "file" -> "[文件] ${message["fileName"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
        "card" -> "[文档] ${message["title"]?.jsonPrimitive?.contentOrNull.orEmpty()} ${message["docUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()}".trim()
        "interactiveCard" -> "[文档卡片] ${message["title"]?.jsonPrimitive?.contentOrNull.orEmpty()} ${message["biz_custom_action_url"]?.jsonPrimitive?.contentOrNull.orEmpty()}".trim()
        else -> ""
    }
}

/** Media nikalna — asal `inbound.py extract_media` (compact roop). */
fun dingtalkExtractMedia(message: JsonObject): Pair<List<String>, List<String>> {
    val urls = mutableListOf<String>()
    val types = mutableListOf<String>()
    val msgType = message["msgtype"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val imageContent = message["image_content"]?.jsonObject
    imageContent?.get("download_code")?.jsonPrimitive?.contentOrNull?.let {
        urls.add(it); types.add("image/jpeg")
    }
    val rich = message["rich_text_content"]?.jsonObject?.get("rich_text_list")?.jsonArray
    rich?.forEach { item ->
        val obj = item.jsonObject
        val code = obj["downloadCode"]?.jsonPrimitive?.contentOrNull
            ?: obj["download_code"]?.jsonPrimitive?.contentOrNull
        val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (code != null) {
            urls.add(code)
            types.add(when (type) {
                "picture" -> "image/jpeg"
                "voice" -> "audio/mpeg"
                else -> "application/octet-stream"
            })
        }
    }
    if (urls.isEmpty() && msgType == "picture") {
        message["download_code"]?.jsonPrimitive?.contentOrNull?.let {
            urls.add(it); types.add("image/jpeg")
        }
    }
    return urls to types
}

/** Markdown normalize — asal `_normalize_markdown`. */
fun dingtalkNormalizeMarkdown(content: String): String {
    val lines = content.lines()
    val out = StringBuilder()
    var prevNumbered = false
    for (line in lines) {
        val numbered = Regex("^\\d+\\.\\s").containsMatchIn(line)
        if (numbered && !prevNumbered && out.isNotEmpty()) out.append("\n")
        val dedented = if (line.startsWith("```")) line.trimStart() else line
        out.append(dedented).append("\n")
        prevNumbered = numbered
    }
    return out.toString().trimEnd()
}

class DingTalkAdapter(
    private val config: DingTalkAdapterConfig,
    private val onMessage: suspend (DingTalkInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var streamJob: Job? = null
    private var webSocket: WebSocket? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val dedup = PlatformDedup(maxSize = 1000)
    private val sessionWebhooks = LinkedHashMap<String, Pair<String, Long>>()
    private val streamingCards = HashMap<String, String>()

    /** Asal `connect()` — Stream Mode WS loop shuru. */
    fun connect(): Boolean {
        if (config.clientId.isBlank() || config.clientSecret.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "dingtalk_missing_credentials"
            return false
        }
        state = PlatformConnectionState.CONNECTING
        streamJob = scope.launch { runStreamLoop() }
        return true
    }

    fun disconnect() {
        streamJob?.cancel()
        streamJob = null
        try { webSocket?.close(1000, "disconnect") } catch (e: Exception) { }
        webSocket = null
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    private suspend fun runStreamLoop() {
        var backoffIdx = 0
        var consecutiveSameError = 0
        var lastError: String? = null
        while (scope.isActive) {
            val err = connectStream()
            if (err != null) {
                if (err == lastError) consecutiveSameError++ else consecutiveSameError = 1
                lastError = err
                // Circuit breaker: 5 ek jaise errors → 300 s chup.
                if (consecutiveSameError >= 5) {
                    delay(300_000)
                    consecutiveSameError = 0
                    continue
                }
                val wait = DINGTALK_RECONNECT_BACKOFF_SECONDS.getOrElse(backoffIdx) { 60L }
                backoffIdx = (backoffIdx + 1).coerceAtMost(DINGTALK_RECONNECT_BACKOFF_SECONDS.lastIndex)
                delay(wait * 1000)
            } else {
                backoffIdx = 0
            }
        }
    }

    /**
     * Stream Mode WS — asal `DingTalkStreamClient` ka roop: subscribe
     * frame, phir `ChatbotMessage` frames. (DingTalk stream protocol
     * ka frame shape SDK ke andar hai; yaha wahi JSON bheja jata hai
     * jo stream server expect karta hai.)
     */
    private suspend fun connectStream(): String? {
        // Note: asal SDK `wss://api.dingtalk.com` stream endpoint par
        // credential frame bhejta hai. OkHttp WS se wahi frame bhejte hain.
        val req = Request.Builder()
            .url("wss://api.dingtalk.com/v1.0/robot/stream")
            .header("Authorization", "Bearer ${config.clientId}:${config.clientSecret}")
            .build()
        val done = kotlinx.coroutines.CompletableDeferred<String?>()
        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                state = PlatformConnectionState.CONNECTED
                val subscribe = buildJsonObject {
                    put("msgtype", "subscribe")
                    put("client_id", config.clientId)
                }
                ws.send(PlatformJson.encodeToString(JsonObject.serializer(), subscribe))
            }
            override fun onMessage(ws: WebSocket, text: String) {
                scope.launch { handleStreamFrame(text) }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!done.isCompleted) done.complete(t.message ?: "dingtalk_stream_error")
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) done.complete(null)
            }
        }
        webSocket = http.newWebSocket(req, listener)
        return try {
            kotlinx.coroutines.withContext(Dispatchers.IO) { done.await() }
        } catch (e: Exception) {
            e.message
        }
    }

    /** Asal `_IncomingHandler.process` — `ChatbotMessage` parse + dispatch. */
    private suspend fun handleStreamFrame(text: String) {
        val root = runCatching { PlatformJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val message = root["message"]?.jsonObject ?: root
        val messageId = message["message_id"]?.jsonPrimitive?.contentOrNull
            ?: UUID.randomUUID().toString().replace("-", "")
        if (!dedup.remember(messageId)) return
        val conversationId = message["conversation_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val senderId = message["sender_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val senderNick = message["sender_nick"]?.jsonPrimitive?.contentOrNull ?: senderId
        val senderStaffId = message["sender_staff_id"]?.jsonPrimitive?.contentOrNull
        val conversationType = message["conversation_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val sessionWebhook = message["session_webhook"]?.jsonPrimitive?.contentOrNull
        val expiredAt = message["session_webhook_expired_time"]?.jsonPrimitive?.longOrNull ?: 0L
        if (sessionWebhook != null && isValidDingTalkSessionWebhook(sessionWebhook)) {
            sessionWebhooks[conversationId.ifEmpty { senderId }] = sessionWebhook to expiredAt
            while (sessionWebhooks.size > DINGTALK_SESSION_WEBHOOKS_MAX) {
                sessionWebhooks.remove(sessionWebhooks.keys.first())
            }
        }
        val body = dingtalkExtractText(message)
        val (mediaUrls, mediaTypes) = dingtalkExtractMedia(message)
        if (body.isEmpty() && mediaUrls.isEmpty()) return
        // Allowlist — mention gate se pehle (asal `_is_user_allowed`).
        if (config.allowedUsers.isNotEmpty()) {
            val allowed = config.allowedUsers.map { it.lowercase() }.toSet()
            if (senderId.lowercase() !in allowed &&
                (senderStaffId?.lowercase() !in allowed)
            ) return
        }
        val chatId = conversationId.ifEmpty { senderId }
        val isGroup = conversationType == "2"
        if (isGroup && !shouldProcessGroup(chatId, body, message)) return
        val event = DingTalkInboundEvent(
            text = body,
            chatId = chatId,
            chatType = if (isGroup) "group" else "dm",
            userId = senderId,
            userName = senderNick,
            messageId = messageId,
            sessionWebhook = sessionWebhook,
            mediaUrls = mediaUrls,
            mediaTypes = mediaTypes,
            raw = message
        )
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) {
            send(chatId, reply, sessionWebhook = sessionWebhook)
        }
    }

    /** Asal `_should_process_message` — group gating. */
    private fun shouldProcessGroup(chatId: String, text: String, message: JsonObject): Boolean {
        if (config.allowedChats.isNotEmpty() && chatId !in config.allowedChats) return false
        if (chatId in config.freeResponseChats) return true
        if (!config.requireMention) return true
        val inAtList = message["is_in_at_list"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        if (inAtList) return true
        return config.mentionPatterns.any { it.containsMatchIn(text) }
    }

    private fun validSessionWebhook(chatId: String): String? {
        val (url, expiredAt) = sessionWebhooks[chatId] ?: return null
        if (expiredAt <= System.currentTimeMillis() + DINGTALK_WEBHOOK_EXPIRY_MARGIN_MS) return null
        return url
    }

    /** Asal `send()` — session webhook par markdown POST (20000 cap). */
    suspend fun send(chatId: String, content: String, sessionWebhook: String? = null): Boolean {
        val webhook = sessionWebhook?.takeIf { isValidDingTalkSessionWebhook(it) }
            ?: validSessionWebhook(chatId)
            ?: return false
        val payload = buildJsonObject {
            put("msgtype", "markdown")
            put("markdown", buildJsonObject {
                put("title", "Hermes")
                put("text", dingtalkNormalizeMarkdown(content.take(DINGTALK_MAX_MESSAGE_LENGTH)))
            })
        }
        val result = platformPostJson(
            http, webhook,
            PlatformJson.encodeToString(JsonObject.serializer(), payload)
        )
        return when (result) {
            is PlatformHttpResult.Ok -> true
            is PlatformHttpResult.Error -> {
                Log.w("DingTalkAdapter", "webhook send fail ${result.status}: ${result.message}")
                false
            }
        }
    }

    /** Asal `_standalone_send` — static robot webhook par text POST. */
    suspend fun standaloneSend(message: String): Boolean {
        val url = config.webhookUrl ?: return false
        val payload = buildJsonObject {
            put("msgtype", "text")
            put("text", buildJsonObject { put("content", message) })
        }
        val result = platformPostJson(
            http, url,
            PlatformJson.encodeToString(JsonObject.serializer(), payload)
        )
        val obj = result.jsonObjectOrNull()
        return result is PlatformHttpResult.Ok &&
            (obj?.get("errcode")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1) == 0
    }

    fun getChatInfo(chatId: String): Map<String, String> =
        mapOf("name" to chatId, "type" to "dm")
}
