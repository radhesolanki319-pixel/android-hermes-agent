package com.hermes.agent.plugins.platforms.mattermost

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.extraStringSet
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import com.hermes.agent.plugins.platforms.splitTextChunks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.UUID
import kotlin.math.min
import kotlin.random.Random

// Mattermost adapter — asal `plugins/platforms/mattermost/adapter.py`
// (`MattermostAdapter`, 729 lines) ka Android roop.
//
// Transport: raw Mattermost REST API v4 + WebSocket (`/api/v4/websocket`,
// auth-challenge frame). Koi Mattermost SDK nahi — OkHttp hi kaafi hai.
// Inbound sirf `posted` events; outbound `POST /api/v4/posts`.
//
// Android form: WebSocket loop foreground service ke andar chalta hai;
// REST send seedha OkHttp se. Token/config sirf user-saved jagah se.

/** Max post length — asal `MAX_POST_LENGTH = 4000`. */
const val MATTERMOST_MAX_POST_LENGTH = 4000

/** Multi-image chunk — asal 5 `file_ids` per post (server cap). */
const val MATTERMOST_MULTI_IMAGE_CHUNK = 5

/** WS heartbeat — asal 30.0 s. */
const val MATTERMOST_WS_HEARTBEAT_SECONDS = 30L

/** Channel type map — asal `_CHANNEL_TYPE_MAP`. */
fun mattermostChannelType(type: String): String = when (type) {
    "D" -> "dm"
    "G", "P" -> "group"
    else -> "channel"
}

/** Adapter config — asal `extra` + env wale keys. */
data class MattermostAdapterConfig(
    /** Server URL — required (`MATTERMOST_URL`). */
    val url: String,
    /** Token — required (`MATTERMOST_TOKEN`). */
    val token: String,
    val allowedUsers: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    /** Reply mode — `off` ya `thread` (default `off`). */
    val replyMode: String = "off",
    val requireMention: Boolean = true,
    val freeResponseChannels: Set<String> = emptySet(),
    val allowedChannels: Set<String> = emptySet(),
    val homeChannel: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(url: String, token: String, extra: Map<String, Any?>): MattermostAdapterConfig =
            MattermostAdapterConfig(
                url = url.trimEnd('/'),
                token = token,
                allowedUsers = extraStringSet(extra, "allowed_users"),
                allowAllUsers = extraBool(extra, "allow_all_users", false),
                replyMode = extraString(extra, "reply_mode") ?: "off",
                requireMention = extraBool(extra, "require_mention", true),
                freeResponseChannels = extraStringSet(extra, "free_response_channels"),
                allowedChannels = extraStringSet(extra, "allowed_channels"),
                homeChannel = extraString(extra, "home_channel"),
                extra = extra
            )
    }
}

/** Inbound Mattermost post — asal `_handle_ws_event` ka `MessageEvent`. */
data class MattermostInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val threadId: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val raw: JsonObject
)

/** `![alt](url)` ko bare URL me badalna — asal `format_message`. */
fun mattermostFormatMessage(content: String): String =
    content.replace(Regex("!\\[([^\\]]*)\\]\\(([^)]+)\\)"), "$2")

class MattermostAdapter(
    private val config: MattermostAdapterConfig,
    private val onMessage: suspend (MattermostInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wsJob: Job? = null
    private var webSocket: WebSocket? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private var botUserId: String? = null
    private var botUsername: String = ""
    private val dedup = PlatformDedup(maxSize = 1000)

    private fun apiUrl(path: String): String = "${config.url}/api/v4/$path"
    private fun authHeaders(): Map<String, String> =
        mapOf("Authorization" to "Bearer ${config.token}", "Content-Type" to "application/json")

    /**
     * Asal `connect()` — `GET /api/v4/users/me` se auth jaanch, phir
     * `_ws_loop`. 401/403 WS handshake par fatal (dobara judna band).
     */
    suspend fun connect(): Boolean {
        state = PlatformConnectionState.CONNECTING
        val me = platformGet(http, apiUrl("users/me"), authHeaders())
        val meObj = me.jsonObjectOrNull()
        if (meObj == null) {
            state = PlatformConnectionState.FATAL
            fatalError = "mattermost_auth_error"
            return false
        }
        botUserId = meObj["id"]?.jsonPrimitive?.contentOrNull
        botUsername = meObj["username"]?.jsonPrimitive?.contentOrNull.orEmpty()
        wsJob = scope.launch { wsLoop() }
        return true
    }

    fun disconnect() {
        wsJob?.cancel()
        wsJob = null
        try { webSocket?.close(1000, "disconnect") } catch (e: Exception) { }
        webSocket = null
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal `_ws_loop` — exponential backoff + 0.2 jitter. */
    private suspend fun wsLoop() {
        var delaySec = 2.0
        while (scope.isActive) {
            val ok = wsConnectAndListen()
            if (!ok && state == PlatformConnectionState.FATAL) return
            val jitter = delaySec * 0.2 * Random.nextDouble()
            delay(((delaySec + jitter) * 1000).toLong())
            delaySec = min(delaySec * 2, 60.0)
        }
    }

    /** Asal `_ws_connect_and_listen` — WS + auth-challenge frame. */
    private suspend fun wsConnectAndListen(): Boolean {
        val wsUrl = config.url.replace(Regex("^http"), "ws") + "/api/v4/websocket"
        val req = Request.Builder().url(wsUrl).build()
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                state = PlatformConnectionState.CONNECTED
                val auth = buildJsonObject {
                    put("seq", 1)
                    put("action", "authentication_challenge")
                    put("data", buildJsonObject { put("token", config.token) })
                }
                ws.send(PlatformJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), auth))
            }
            override fun onMessage(ws: WebSocket, text: String) {
                scope.launch { handleWsEvent(text) }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 401 || response?.code == 403) {
                    state = PlatformConnectionState.FATAL
                    fatalError = "mattermost_auth_error"
                }
                if (!done.isCompleted) done.complete(false)
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) done.complete(false)
            }
        }
        webSocket = http.newWebSocket(req, listener)
        return try {
            withContext(Dispatchers.IO) { done.await() }
        } catch (e: Exception) {
            false
        }
    }

    /** Asal `_handle_ws_event` — sirf `posted` events. */
    private suspend fun handleWsEvent(text: String) {
        val root = runCatching { PlatformJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        if (root["event"]?.jsonPrimitive?.contentOrNull != "posted") return
        val data = root["data"]?.jsonObject ?: return
        val postStr = data["post"]?.jsonPrimitive?.contentOrNull ?: return
        val post = runCatching { PlatformJson.parseToJsonElement(postStr) as? JsonObject }.getOrNull() ?: return
        val userId = post["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (userId.isEmpty() || userId == botUserId) return
        val postType = post["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (postType.isNotEmpty()) return
        val postId = post["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (postId.isEmpty() || !dedup.remember(postId)) return
        val channelId = post["channel_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val channelType = data["channel_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val isDm = channelType == "D"
        var body = post["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (!isDm) {
            if (!channelGateAllows(channelId, body)) return
            body = stripBotMention(body)
        }
        if (config.allowedUsers.isNotEmpty() && userId !in config.allowedUsers && !config.allowAllUsers) return
        val senderName = (data["sender_name"]?.jsonPrimitive?.contentOrNull ?: "").trimStart('@')
        val rootId = post["root_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        val threadId = when {
            config.replyMode == "thread" -> rootId ?: postId
            else -> rootId
        }
        val event = MattermostInboundEvent(
            text = body.trimStart(),
            chatId = channelId,
            chatType = mattermostChannelType(channelType),
            userId = userId,
            userName = senderName.ifEmpty { userId },
            messageId = postId,
            threadId = threadId,
            raw = post
        )
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) send(channelId, reply, replyTo = postId, threadId = threadId)
    }

    /** Asal `_apply_channel_gating` + mention strip. */
    private fun channelGateAllows(channelId: String, text: String): Boolean {
        if (config.allowedChannels.isNotEmpty() && channelId !in config.allowedChannels) return false
        if (!config.requireMention) return true
        if (channelId in config.freeResponseChannels) return true
        val lower = text.lowercase()
        return botUsername.isNotEmpty() && ("@$botUsername".lowercase() in lower ||
            (botUserId != null && "@$botUserId".lowercase() in lower))
    }

    private fun stripBotMention(text: String): String {
        var out = text
        if (botUsername.isNotEmpty()) {
            out = out.replace(Regex("(?i)@$botUsername"), "")
        }
        botUserId?.let { out = out.replace(Regex("(?i)@$it"), "") }
        return out
    }

    /** Asal `send()` — chunk, phir `_post_message` per chunk. */
    suspend fun send(chatId: String, content: String, replyTo: String? = null, threadId: String? = null): Boolean {
        if (content.isEmpty()) return true
        val formatted = mattermostFormatMessage(content)
        var ok = true
        for (chunk in splitTextChunks(formatted, MATTERMOST_MAX_POST_LENGTH)) {
            if (!postMessage(chatId, chunk, replyTo, threadId)) ok = false
        }
        return ok
    }

    /** Asal `_post_message` — `POST /api/v4/posts`, mentions off. */
    suspend fun postMessage(
        chatId: String,
        message: String,
        replyTo: String? = null,
        threadId: String? = null,
        fileIds: List<String>? = null
    ): Boolean {
        val rootId = if (config.replyMode == "thread") resolveRootId(replyTo ?: threadId) else null
        val payload = buildJsonObject {
            put("channel_id", chatId)
            put("message", message)
            if (rootId != null) put("root_id", rootId)
            if (!fileIds.isNullOrEmpty()) {
                put("file_ids", kotlinx.serialization.json.JsonArray(fileIds.map {
                    kotlinx.serialization.json.JsonPrimitive(it)
                }))
            }
            put("props", buildJsonObject { put("disable_mentions", true) })
        }
        val result = platformPostJson(
            http, apiUrl("posts"),
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            authHeaders()
        )
        val ok = result is PlatformHttpResult.Ok &&
            result.jsonObjectOrNull()?.get("id")?.jsonPrimitive?.contentOrNull != null
        if (!ok && rootId != null) {
            // Asal `_post_preserving_thread` — toota thread root ho toh flat repost.
            val flat = buildJsonObject {
                put("channel_id", chatId)
                put("message", "⚠️ Mattermost thread delivery failed; posting final reply in channel.\n\n$message")
                put("props", buildJsonObject { put("disable_mentions", true) })
            }
            val retry = platformPostJson(
                http, apiUrl("posts"),
                PlatformJson.encodeToString(JsonObject.serializer(), flat),
                authHeaders()
            )
            return retry is PlatformHttpResult.Ok
        }
        return ok
    }

    /** Asal `_resolve_root_id` — reply ka asli root `GET posts/{id}` se. */
    private suspend fun resolveRootId(id: String?): String? {
        if (id.isNullOrEmpty()) return null
        val result = platformGet(http, apiUrl("posts/$id"), authHeaders())
        val obj = result.jsonObjectOrNull() ?: return id
        return obj["root_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() } ?: id
    }

    /** Asal `edit_message` — `PUT /api/v4/posts/{id}/patch`. */
    suspend fun editMessage(messageId: String, content: String): Boolean {
        val payload = buildJsonObject {
            put("message", content)
            put("props", buildJsonObject { put("disable_mentions", true) })
        }
        val result = platformPostJson(
            http, apiUrl("posts/$messageId/patch"),
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            authHeaders()
        )
        return result is PlatformHttpResult.Ok
    }

    /** Asal `send_typing` — `POST /api/v4/users/{bot}/typing`. */
    suspend fun sendTyping(chatId: String) {
        val bot = botUserId ?: return
        val payload = buildJsonObject { put("channel_id", chatId) }
        platformPostJson(
            http, apiUrl("users/$bot/typing"),
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            authHeaders()
        )
    }

    suspend fun getChatInfo(chatId: String): Map<String, String> {
        val result = platformGet(http, apiUrl("channels/$chatId"), authHeaders())
        val obj = result.jsonObjectOrNull()
        val name = obj?.get("display_name")?.jsonPrimitive?.contentOrNull
            ?: obj?.get("name")?.jsonPrimitive?.contentOrNull ?: chatId
        val type = mattermostChannelType(obj?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty())
        return mapOf("name" to name, "type" to type)
    }
}
