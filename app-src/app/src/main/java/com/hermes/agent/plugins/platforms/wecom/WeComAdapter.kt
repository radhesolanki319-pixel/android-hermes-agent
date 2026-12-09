package com.hermes.agent.plugins.platforms.wecom

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraDouble
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.platformGet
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
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID

// WeCom adapter — asal `plugins/platforms/wecom/adapter.py`
// (`WeComAdapter` + `WecomCallbackAdapter`, 852 + 315 lines) ka Android roop.
//
// Transport:
//  - Main (Smart Robot): persistent WebSocket `wss://openws.work.weixin.qq.com`
//    (aiohttp) — frame protocol JSON `{cmd, headers:{req_id}, body}`;
//    subscribe `aibot_subscribe`, heartbeat `ping` har 30 s, replies
//    `aibot_respond_msg` (passive, inbound req_id se) ya `aibot_send_msg`
//    (proactive). Sirf EK WebSocket per bot — doosra connection pehle
//    ko kick karta hai.
//  - Callback mode (self-built app): inbound HTTPS webhook
//    `/wecom/callback` (AES-encrypted XML, `WeComMsgCrypt`), outbound
//    WeCom REST `qyapi.weixin.qq.com/cgi-bin/message/send`.
//
// Android form: WS loop foreground service ke andar; callback mode ka
// `handleCallback` entry point gateway route se judta hai. Token/config
// sirf user-saved jagah se.

/** Default WS URL — asal `DEFAULT_WS_URL`. */
const val WECOM_DEFAULT_WS_URL = "wss://openws.work.weixin.qq.com"

/** Max message length — asal `MAX_MESSAGE_LENGTH = 4000`. */
const val WECOM_MAX_MESSAGE_LENGTH = 4000

/** Split threshold — asal `_SPLIT_THRESHOLD = 3900`. */
const val WECOM_SPLIT_THRESHOLD = 3900

/** Reconnect backoff — asal `[2, 5, 10, 30, 60]`. */
val WECOM_RECONNECT_BACKOFF_SECONDS = listOf(2L, 5L, 10L, 30L, 60L)

/** Heartbeat — asal 30 s (aiohttp heartbeat 60 s). */
const val WECOM_HEARTBEAT_SECONDS = 30L

/** Reply ack timeout — asal 15 s. */
const val WECOM_REPLY_ACK_TIMEOUT_SECONDS = 15L

/** Send rate — asal 30 msgs/min per chat (token bucket). */
const val WECOM_SENDS_PER_MINUTE_PER_CHAT = 30

/** Callback mode defaults — asal port 8645, path `/wecom/callback`. */
const val WECOM_CALLBACK_DEFAULT_PORT = 8645
const val WECOM_CALLBACK_DEFAULT_PATH = "/wecom/callback"

/** Callback body cap — asal `_MAX_BODY = 65_536`. */
const val WECOM_CALLBACK_MAX_BODY_BYTES = 65_536

/** Callback max message — asal 2048 UTF-8 bytes. */
const val WECOM_CALLBACK_MAX_MESSAGE_BYTES = 2048

/** Adapter config — asal `extra` + env wale keys. */
data class WeComAdapterConfig(
    val botId: String,
    val secret: String,
    val websocketUrl: String = WECOM_DEFAULT_WS_URL,
    val dmPolicy: String = "pairing",
    val groupPolicy: String = "pairing",
    val allowFrom: Set<String> = emptySet(),
    val groupAllowFrom: Set<String> = emptySet(),
    val groups: Map<String, Set<String>> = emptyMap(),
    val streamSafeDurationSeconds: Double = 330.0,
    val streamKeepaliveEnabled: Boolean = false,
    val streamKeepaliveIntervalSeconds: Double = 120.0,
    val homeChannel: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(botId: String, secret: String, extra: Map<String, Any?>): WeComAdapterConfig =
            WeComAdapterConfig(
                botId = botId,
                secret = secret,
                websocketUrl = extraString(extra, "websocket_url", "websocketUrl")
                    ?: WECOM_DEFAULT_WS_URL,
                dmPolicy = extraString(extra, "dm_policy") ?: "pairing",
                groupPolicy = extraString(extra, "group_policy") ?: "pairing",
                allowFrom = (extra["allow_from"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet()
                    ?: (extra["allowFrom"] as? Collection<*>)
                        ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                groupAllowFrom = (extra["group_allow_from"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                streamSafeDurationSeconds = extraDouble(extra, "stream_safe_duration_seconds", 330.0),
                streamKeepaliveEnabled = extraBool(extra, "stream_keepalive_enabled", false),
                streamKeepaliveIntervalSeconds = extraDouble(extra, "stream_keepalive_interval_seconds", 120.0),
                homeChannel = extraString(extra, "home_channel"),
                extra = extra
            )
    }
}

/** Callback-mode app config — asal per-app dict. */
data class WeComCallbackAppConfig(
    val corpId: String,
    val corpSecret: String,
    val agentId: String,
    val token: String,
    val encodingAesKey: String,
    val name: String? = null
)

/** Inbound WeCom message — asal `_on_message` ka `MessageEvent`. */
data class WeComInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val messageId: String,
    val reqId: String?,
    val replyToMessageId: String?,
    val replyToText: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val raw: JsonObject
)

/** Allowlist entry normalize — asal `_normalize_entry` (prefix strip, case-insensitive). */
fun normalizeWeComEntry(entry: String): String =
    entry.trim().lowercase()
        .removePrefix("wecom:")
        .removePrefix("user:")
        .removePrefix("group:")

/** Entry match — asal `_entry_matches` (`*` wildcard). */
fun weComEntryMatches(entry: String, candidate: String): Boolean {
    val e = normalizeWeComEntry(entry)
    val c = normalizeWeComEntry(candidate)
    if (e == "*") return true
    if (e == c) return true
    if (e.endsWith("*") && c.startsWith(e.dropLast(1))) return true
    return false
}

/** Text extract — asal `_extract_text` (mixed/text/voice/appmsg). */
fun weComExtractText(body: JsonObject): String {
    val msgType = body["msgtype"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (msgType == "mixed") {
        val items = body["mixed"]?.jsonObject?.get("msg_item")?.jsonArray.orEmpty()
        return items.mapNotNull { item ->
            val obj = item.jsonObject
            if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                obj["text"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            } else {
                null
            }
        }.joinToString("")
    }
    val text = body["text"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
    val voice = body["voice"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
    val appTitle = body["appmsg"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty()
    return (text + voice + appTitle).trim()
}

class WeComAdapter(
    private val config: WeComAdapterConfig,
    private val onMessage: suspend (WeComInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wsJob: Job? = null
    private var heartbeatJob: Job? = null
    private var webSocket: WebSocket? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val dedup = PlatformDedup(maxSize = 1000)
    private val lastChatReqIds = LinkedHashMap<String, String>()
    private val replyReqIds = HashMap<String, String>()
    private val groupChatIds = HashSet<String>()
    private val sendBuckets = HashMap<String, MutableList<Long>>()
    private var deviceId: String = UUID.randomUUID().toString().replace("-", "")
    private var subscribed = false

    /** Asal `connect()` — WS loop shuru. */
    fun connect(): Boolean {
        if (config.botId.isBlank() || config.secret.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "wecom_missing_credentials"
            return false
        }
        state = PlatformConnectionState.CONNECTING
        wsJob = scope.launch { runWsLoop() }
        return true
    }

    fun disconnect() {
        wsJob?.cancel()
        wsJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        try { webSocket?.close(1000, "disconnect") } catch (e: Exception) { }
        webSocket = null
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    private suspend fun runWsLoop() {
        var backoffIdx = 0
        while (scope.isActive) {
            val kicked = connectWs()
            if (kicked == true) {
                // Asal `disconnected_event` — doosre connection ne kick kiya: dobara mat judo.
                state = PlatformConnectionState.FATAL
                fatalError = "wecom_kicked_by_other_connection"
                return
            }
            val wait = WECOM_RECONNECT_BACKOFF_SECONDS.getOrElse(backoffIdx) { 60L }
            backoffIdx = (backoffIdx + 1).coerceAtMost(WECOM_RECONNECT_BACKOFF_SECONDS.lastIndex)
            delay(wait * 1000)
        }
    }

    /**
     * Asal `_open_connection` + `_wait_for_handshake` — subscribe frame,
     * handshake ka intezaar. Returns true agar kick hua.
     */
    private suspend fun connectWs(): Boolean? {
        val subscribeReqId = "subscribe-${UUID.randomUUID()}"
        val handshake = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var kicked: Boolean? = null
        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val frame = buildJsonObject {
                    put("cmd", "aibot_subscribe")
                    put("headers", buildJsonObject { put("req_id", subscribeReqId) })
                    put("body", buildJsonObject {
                        put("bot_id", config.botId)
                        put("secret", config.secret)
                        put("device_id", deviceId)
                    })
                }
                ws.send(PlatformJson.encodeToString(JsonObject.serializer(), frame))
            }
            override fun onMessage(ws: WebSocket, text: String) {
                scope.launch {
                    val k = handleFrame(text, subscribeReqId, handshake)
                    if (k == true) kicked = true
                }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!handshake.isCompleted) handshake.complete(false)
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!handshake.isCompleted) handshake.complete(false)
            }
        }
        webSocket = http.newWebSocket(Request.Builder().url(config.websocketUrl).build(), listener)
        val ok = try {
            kotlinx.coroutines.withContext(Dispatchers.IO) { handshake.await() }
        } catch (e: Exception) {
            false
        }
        if (!ok) return kicked
        state = PlatformConnectionState.CONNECTED
        subscribed = true
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(WECOM_HEARTBEAT_SECONDS * 1000)
                sendFrame(buildJsonObject {
                    put("cmd", "ping")
                    put("headers", buildJsonObject { put("req_id", "ping-${UUID.randomUUID()}") })
                    put("body", buildJsonObject {})
                })
            }
        }
        // WS band hone ka intezaar — yaha loop khatm hone par reconnect hota hai.
        delay(Long.MAX_VALUE)
        return kicked
    }

    private fun sendFrame(frame: JsonObject) {
        webSocket?.send(PlatformJson.encodeToString(JsonObject.serializer(), frame))
    }

    /** Asal `_handle_frame` — cmd dispatch. */
    private suspend fun handleFrame(
        text: String,
        subscribeReqId: String,
        handshake: kotlinx.coroutines.CompletableDeferred<Boolean>
    ): Boolean? {
        val root = runCatching { PlatformJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        val cmd = root["cmd"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val headers = root["headers"]?.jsonObject
        val reqId = headers?.get("req_id")?.jsonPrimitive?.contentOrNull
        val body = root["body"]?.jsonObject ?: return null
        when (cmd) {
            "aibot_subscribe" -> {
                if (reqId == subscribeReqId) {
                    val errcode = body["errcode"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    if (!handshake.isCompleted) handshake.complete(errcode == null || errcode == 0)
                }
            }
            "aibot_msg_callback", "aibot_callback" -> onMessageFrame(body, reqId)
            "aibot_event_callback" -> {
                val eventType = body["event_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (eventType == "disconnected_event") return true
            }
            "ping" -> { /* ignore */ }
        }
        return null
    }

    /** Asal `_on_message` — dedup, admit, text/media, batch. */
    private suspend fun onMessageFrame(body: JsonObject, reqId: String?) {
        val msgId = body["msgid"]?.jsonPrimitive?.contentOrNull
            ?: reqId ?: UUID.randomUUID().toString().replace("-", "")
        if (!dedup.remember(msgId)) return
        val senderId = body["from"]?.jsonObject?.get("userid")?.jsonPrimitive?.contentOrNull.orEmpty()
        val chatId = body["chatid"]?.jsonPrimitive?.contentOrNull ?: senderId
        val chatType = if (body["chattype"]?.jsonPrimitive?.contentOrNull == "group") "group" else "dm"
        if (chatType == "group") groupChatIds.add(chatId)
        if (!isIntakeAllowed(chatId, chatType, senderId)) return
        lastChatReqIds[chatId] = reqId ?: msgId
        if (lastChatReqIds.size > 1000) lastChatReqIds.remove(lastChatReqIds.keys.first())
        var text = weComExtractText(body)
        if (chatType == "group") {
            // Leading `@<name> ` hatana — asal regex `^@\S+\s*`.
            text = text.replace(Regex("^@\\S+\\s*"), "")
        }
        val quote = body["quote"]?.jsonObject
        var replyToId: String? = null
        var replyToText: String? = null
        if (quote != null) {
            val qType = quote["msgtype"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val qText = when (qType) {
                "text", "voice" -> quote[qType]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                else -> null
            }
            val qMsgId = quote["msgid"]?.jsonPrimitive?.contentOrNull
            if (qText != null) {
                replyToId = "quote:$qMsgId"
                replyToText = qText
                if (text.isEmpty()) text = qText
            }
        }
        val event = WeComInboundEvent(
            text = text,
            chatId = chatId,
            chatType = chatType,
            userId = senderId,
            messageId = msgId,
            reqId = reqId,
            replyToMessageId = replyToId,
            replyToText = replyToText,
            raw = body
        )
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) send(chatId, reply, replyTo = msgId)
    }

    /** Asal `_is_dm_intake_allowed` / `_is_group_allowed` (compact). */
    private fun isIntakeAllowed(chatId: String, chatType: String, senderId: String): Boolean {
        fun policyAllows(policy: String, allowSet: Set<String>): Boolean = when (policy) {
            "open" -> true
            "disabled" -> false
            "allowlist" -> allowSet.any { weComEntryMatches(it, senderId) }
            else -> false // pairing — gateway pairing flow se; yaha deny
        }
        return if (chatType == "group") {
            val groupCfg = config.groups[chatId] ?: config.groups["*"]
            val allow = groupCfg ?: config.groupAllowFrom
            policyAllows(config.groupPolicy, allow)
        } else {
            policyAllows(config.dmPolicy, config.allowFrom)
        }
    }

    /** Asal `send()` — passive reply (req_id) else proactive; groups me req_id lazmi. */
    suspend fun send(chatId: String, content: String, replyTo: String? = null, forceProactive: Boolean = false): Boolean {
        val chunks = splitWeComText(content)
        var ok = true
        for (chunk in chunks) {
            if (!sendChunk(chatId, chunk, replyTo, forceProactive)) ok = false
        }
        return ok
    }

    private fun splitWeComText(content: String): List<String> {
        if (content.length <= WECOM_MAX_MESSAGE_LENGTH) return listOf(content)
        val out = mutableListOf<String>()
        var rest = content
        while (rest.length > WECOM_SPLIT_THRESHOLD) {
            val cut = rest.substring(0, WECOM_SPLIT_THRESHOLD)
            val nl = cut.lastIndexOf('\n').takeIf { it > WECOM_SPLIT_THRESHOLD / 2 } ?: WECOM_SPLIT_THRESHOLD
            out.add(rest.substring(0, nl))
            rest = rest.substring(nl).trimStart()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }

    private suspend fun sendChunk(chatId: String, chunk: String, replyTo: String?, forceProactive: Boolean): Boolean {
        // Rate limit: 30/min per chat (token bucket, asal `send_queue.py`).
        val now = System.currentTimeMillis()
        val bucket = sendBuckets.getOrPut(chatId) { mutableListOf() }
        bucket.removeIf { now - it > 60_000 }
        if (bucket.size >= WECOM_SENDS_PER_MINUTE_PER_CHAT) {
            val waitMs = 60_000 - (now - bucket.first())
            delay(waitMs)
        }
        bucket.add(System.currentTimeMillis())
        val reqId = if (!forceProactive) {
            replyReqIds[replyTo] ?: lastChatReqIds[chatId]
        } else {
            null
        }
        if (reqId != null) {
            val frame = buildJsonObject {
                put("cmd", "aibot_respond_msg")
                put("headers", buildJsonObject { put("req_id", "resp-${UUID.randomUUID()}") })
                put("body", buildJsonObject {
                    put("req_id", reqId)
                    put("msgtype", "markdown")
                    put("markdown", buildJsonObject { put("content", chunk.take(WECOM_MAX_MESSAGE_LENGTH)) })
                })
            }
            sendFrame(frame)
            return true
        }
        if (chatId in groupChatIds) {
            Log.w("WeComAdapter", "No req_id available for group chat (passive reply required)")
            return false
        }
        val frame = buildJsonObject {
            put("cmd", "aibot_send_msg")
            put("headers", buildJsonObject { put("req_id", "send-${UUID.randomUUID()}") })
            put("body", buildJsonObject {
                put("chatid", chatId)
                put("msgtype", "markdown")
                put("markdown", buildJsonObject { put("content", chunk.take(WECOM_MAX_MESSAGE_LENGTH)) })
            })
        }
        sendFrame(frame)
        return true
    }

    /** Asal `send_typing` — stream keepalive frame (compact). */
    fun sendTyping(chatId: String) {
        if (!config.streamKeepaliveEnabled) return
        sendFrame(buildJsonObject {
            put("cmd", "ping")
            put("headers", buildJsonObject { put("req_id", "typing-${UUID.randomUUID()}") })
            put("body", buildJsonObject {})
        })
    }

    fun getChatInfo(chatId: String): Map<String, String> {
        val type = if (chatId.lowercase().startsWith("group")) "group" else "dm"
        return mapOf("name" to chatId, "type" to type)
    }
}

/**
 * Callback mode adapter — asal `WecomCallbackAdapter` (self-built app).
 * Inbound HTTPS webhook `/wecom/callback` (AES XML), outbound WeCom REST.
 * `handleCallback` entry point gateway route se judta hai.
 */
class WeComCallbackAdapter(
    private val apps: List<WeComCallbackAppConfig>,
    private val onMessage: suspend (WeComInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set

    private val dedup = PlatformDedup(maxSize = 1000, ttlSeconds = 300)
    private val accessTokens = HashMap<String, Pair<String, Long>>()
    private val userAppMap = HashMap<String, WeComCallbackAppConfig>()

    fun connect(): Boolean {
        if (apps.isEmpty()) return false
        state = PlatformConnectionState.CONNECTED
        return true
    }

    fun disconnect() {
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal `_handle_verify` (GET) — echostr decrypt, har app try karo. */
    fun handleVerify(msgSignature: String, timestamp: String, nonce: String, echoStr: String): String? {
        for (app in apps) {
            val crypt = WeComMsgCrypt(app.token, app.encodingAesKey, app.corpId)
            val plain = crypt.verifyUrl(msgSignature, timestamp, nonce, echoStr)
            if (plain != null) return plain
        }
        return null
    }

    /**
     * Asal `_handle_callback` (POST) — AES decrypt, event banao, turant
     * `success` ack (jawab baad me proactive send se).
     * Returns (httpStatus, body).
     */
    suspend fun handleCallback(
        rawBody: String,
        msgSignature: String,
        timestamp: String,
        nonce: String
    ): Pair<Int, String> {
        if (rawBody.toByteArray(Charsets.UTF_8).size > WECOM_CALLBACK_MAX_BODY_BYTES) return 413 to ""
        val encrypt = Regex("<Encrypt><!\\[CDATA\\[(.*?)\\]\\]></Encrypt>")
            .find(rawBody)?.groupValues?.getOrNull(1) ?: return 400 to ""
        for (app in apps) {
            val crypt = WeComMsgCrypt(app.token, app.encodingAesKey, app.corpId)
            val xml = crypt.decrypt(encrypt, msgSignature, timestamp, nonce) ?: continue
            handleCallbackXml(xml, app)
            return 200 to "success"
        }
        return 403 to ""
    }

    private suspend fun handleCallbackXml(xml: String, app: WeComCallbackAppConfig) {
        val msgType = Regex("<MsgType><!\\[CDATA\\[(.*?)\\]\\]></MsgType>").find(xml)?.groupValues?.getOrNull(1)
        if (msgType != "text") return
        val fromUser = Regex("<FromUserName><!\\[CDATA\\[(.*?)\\]\\]></FromUserName>").find(xml)?.groupValues?.getOrNull(1).orEmpty()
        val content = Regex("<Content><!\\[CDATA\\[(.*?)\\]\\]></Content>").find(xml)?.groupValues?.getOrNull(1).orEmpty()
        val msgId = Regex("<MsgId>(.*?)</MsgId>").find(xml)?.groupValues?.getOrNull(1)
            ?: UUID.randomUUID().toString().replace("-", "")
        if (!dedup.remember(msgId)) return
        val chatId = "${app.corpId}:$fromUser"
        userAppMap[chatId] = app
        val event = WeComInboundEvent(
            text = content,
            chatId = chatId,
            chatType = "dm",
            userId = fromUser,
            messageId = msgId,
            reqId = null,
            replyToMessageId = null,
            replyToText = null,
            raw = buildJsonObject { put("xml", xml) }
        )
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) send(chatId, reply)
    }

    /** Asal `_get_access_token` — gettoken, 7200 s TTL, 60 s margin refresh. */
    private suspend fun accessToken(app: WeComCallbackAppConfig): String? {
        val now = System.currentTimeMillis()
        val cached = accessTokens[app.corpId]
        if (cached != null && now < cached.second - 60_000) return cached.first
        val result = platformGet(
            http,
            "https://qyapi.weixin.qq.com/cgi-bin/gettoken?corpid=${app.corpId}&corpsecret=${app.corpSecret}"
        )
        val obj = result.jsonObjectOrNull() ?: return null
        val token = obj["access_token"]?.jsonPrimitive?.contentOrNull ?: return null
        val expiresIn = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 7200
        accessTokens[app.corpId] = token to (now + expiresIn * 1000)
        return token
    }

    /** Asal `send()` — 2048 UTF-8 bytes chunks, 2 attempts, token retry. */
    suspend fun send(chatId: String, content: String): Boolean {
        val app = userAppMap[chatId] ?: apps.firstOrNull() ?: return false
        val toUser = chatId.substringAfterLast(":")
        var ok = true
        var rest = content.toByteArray(Charsets.UTF_8)
        while (rest.isNotEmpty()) {
            val chunkBytes = rest.copyOfRange(0, minOf(WECOM_CALLBACK_MAX_MESSAGE_BYTES, rest.size))
            val chunk = String(chunkBytes, Charsets.UTF_8)
            rest = rest.copyOfRange(chunkBytes.size, rest.size)
            if (!sendText(app, toUser, chunk)) ok = false
        }
        return ok
    }

    private suspend fun sendText(app: WeComCallbackAppConfig, toUser: String, text: String): Boolean {
        repeat(2) { attempt ->
            val token = accessToken(app) ?: return false
            val payload = buildJsonObject {
                put("touser", toUser)
                put("msgtype", "text")
                put("agentid", app.agentId.toIntOrNull() ?: 0)
                put("text", buildJsonObject { put("content", text) })
                put("safe", 0)
            }
            val result = platformPostJson(
                http,
                "https://qyapi.weixin.qq.com/cgi-bin/message/send?access_token=$token",
                PlatformJson.encodeToString(JsonObject.serializer(), payload)
            )
            val obj = result.jsonObjectOrNull()
            val errcode = obj?.get("errcode")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (result is PlatformHttpResult.Ok && errcode == 0) return true
            if (errcode == 40001 || errcode == 42001) {
                accessTokens.remove(app.corpId)
                if (attempt == 0) return@repeat
            }
            return false
        }
        return false
    }
}
