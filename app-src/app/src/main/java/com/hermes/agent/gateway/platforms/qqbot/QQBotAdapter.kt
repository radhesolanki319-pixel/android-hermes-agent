package com.hermes.agent.gateway.platforms.qqbot

import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import com.hermes.agent.plugins.platforms.splitTextChunks
import com.hermes.agent.plugins.platforms.stripMarkdownBasic
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

// QQBot adapter — asal `gateway/platforms/qqbot/adapter.py`
// (`QQAdapter`, 1674 lines) ka Android roop.
//
// Transport (asal jaisa hi, kuch nahi badla):
//  - Inbound: official QQ Bot API v2 WebSocket gateway (OkHttp WS).
//    QQ Bot API v2 me inbound webhook / signature verification NAHI
//    hai — isliye yahan koi webhook signature check nahi hai; auth
//    app_id + client_secret se access token lekar hoti hai.
//  - Outbound: REST `api.sgroup.qq.com` (text/media/upload).
//  - `handleGatewayPayload(json)` sirf ek local dispatch seam hai
//    (gateway route / relay / test se payload dene ke liye) — asal
//    me QQ ki taraf se aisa koi webhook endpoint nahi hai.
//  - Phone par public socket nahi khulta; WS foreground service
//    ke andar chalta hai (Telegram polling precedent jaisa).
// Token/secret kabhi code me nahi — sirf user-saved config/Keystore se.

/** Adapter haal — gateway ko dikhta hai. */
enum class QQBotConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/** Send ka natija — asal `SendResult` ka QQ roop. */
data class QQBotSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val retryable: Boolean = false,
    val rawResponse: JsonObject? = null
) {
    companion object {
        fun ok(messageId: String? = null, raw: JsonObject? = null) =
            QQBotSendResult(true, messageId, null, false, raw)

        fun failed(error: String, retryable: Boolean = false) =
            QQBotSendResult(false, null, error, retryable, null)
    }
}

/** Attachment processing ka natija — asal `_process_attachments`. */
data class QQBotAttachmentResult(
    val imagePaths: List<String> = emptyList(),
    val imageMediaTypes: List<String> = emptyList(),
    val voiceTranscripts: List<String> = emptyList(),
    val attachmentInfo: String = ""
)

/** Map ko JSON string me badlo (nested map/list/scalar/JsonObject). */
fun qqBotMapToJsonString(value: Any?): String {
    val element = qqBotMapToJsonElement(value)
    return PlatformJson.encodeToString(
        kotlinx.serialization.json.JsonElement.serializer(), element
    )
}

private fun qqBotMapToJsonElement(value: Any?): kotlinx.serialization.json.JsonElement = when (value) {
    null -> JsonPrimitive(null as String?)
    is JsonObject -> value
    is kotlinx.serialization.json.JsonElement -> value
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) {
            if (k != null) put(k.toString(), qqBotMapToJsonElement(v))
        }
    }
    is Collection<*> -> kotlinx.serialization.json.buildJsonArray {
        for (v in value) add(qqBotMapToJsonElement(v))
    }
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}

/** JsonObject me ek key jodo (naya object) — keyboard merge ke liye. */
fun qqBotJsonPlus(base: JsonObject, key: String, value: kotlinx.serialization.json.JsonElement): JsonObject =
    buildJsonObject {
        for ((k, v) in base) put(k, v)
        put(key, value)
    }

/**
 * QQBot adapter.
 *
 * @param config app_id / client_secret (Keystore/config se) + policies.
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation` se jodta hai). Null matlab jawab nahi.
 * @param httpClient custom OkHttp — null = default client.
 * @param gateEnv allow-all opt-in reader (`QQ_ALLOW_ALL_USERS` /
 *   `GATEWAY_ALLOW_ALL_USERS`); HermesApp per-profile store se jodega.
 *   Default khaali (fail-closed — `open` policy bina opt-in ke band).
 * @param isPaired pairing store grant — `(platform, userId) -> approved`;
 *   HermesApp `pairingStore::isApproved` jodega (`qqbot` platform).
 * @param onApprovalResolved approval click resolver — HermesApp
 *   `tools.approval` jaisa resolver jodega; default 0 (koi waiter nahi).
 * @param onUpdateResponse update-prompt jawab writer — default
 *   `config.updateResponseFile` par atomic write (asal
 *   `~/.hermes/.update_response`); file na ho toh no-op.
 * @param convertAudioToWav SILK/AMR → WAV converter (null = nahi hai;
 *   Android par pilk/ffmpeg nahi chalte aur shell nahi chalaya jata —
 *   aisi voice ka STT fail marker ke saath khatm hota hai, asal jaisa).
 * @param log logger (default chup).
 */
class QQBotAdapter(
    private val config: QQBotAdapterConfig,
    private val onMessage: suspend (QQBotInboundEvent) -> String?,
    httpClient: OkHttpClient? = null,
    private val gateEnv: (String) -> String = { "" },
    private val isPaired: (platform: String, userId: String) -> Boolean = { _, _ -> false },
    private val onApprovalResolved: (sessionKey: String, choice: String) -> Int = { _, _ -> 0 },
    private val onUpdateResponse: ((answer: String, operator: String) -> Unit)? = null,
    private val convertAudioToWav: (suspend (bytes: ByteArray, filename: String) -> ByteArray?)? = null,
    private val log: (String) -> Unit = {}
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var state: QQBotConnectionState = QQBotConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val tag: String
        get() = if (config.appId.isNotBlank()) "QQBot:${config.appId}" else "QQBot"

    private val dedup = PlatformDedup(QQBOT_DEDUP_MAX_SIZE, QQBOT_DEDUP_WINDOW_SECONDS)
    private val chatTypeMap = ConcurrentHashMap<String, String>()
    private val lastMsgId = ConcurrentHashMap<String, String>()
    private val typingSentAt = ConcurrentHashMap<String, Long>()
    private val chatTails = ConcurrentHashMap<String, Mutex>()

    private var socket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    @Volatile private var running = false
    @Volatile private var connectTimeMillis = 0L
    @Volatile private var quickDisconnectCount = 0
    @Volatile private var heartbeatIntervalMillis = 24000L
    @Volatile private var sessionId: String? = null
    @Volatile private var lastSeq: Int? = null

    private var accessToken: String? = null
    private var tokenExpiresAtMillis = 0L
    private val tokenMutex = Mutex()

    /** Interaction callback — default approval/update dispatcher (asal jaisa). */
    var interactionCallback: (suspend (QQBotInteractionEvent) -> Unit)? = { event -> defaultInteractionDispatch(event) }

    /** Asal `SUPPORTS_MESSAGE_EDITING = False` — QQ sent message edit nahi karta. */
    val supportsMessageEditing: Boolean = false

    /** Asal `MAX_MESSAGE_LENGTH` (4000). */
    val maxMessageLength: Int = QQBOT_MAX_MESSAGE_LENGTH

    /** Asal `enforces_own_access_policy = True` (OwnAccessPolicyMixin). */
    val enforcesOwnAccessPolicy: Boolean = true

    // ---- Access policy (asal `OwnAccessPolicyMixin` + QQ override) ----

    private fun openDmOptedIn(): Boolean {
        val truthy = setOf("true", "1", "yes")
        return gateEnv(QQBOT_ENV_GATEWAY_ALLOW_ALL_USERS).trim().lowercase() in truthy ||
            gateEnv(QQBOT_ENV_ALLOW_ALL_USERS).trim().lowercase() in truthy
    }

    /** Strict DM authorization — asal `_is_dm_allowed` (pairing se access nahi milta). */
    fun isDmAllowed(senderId: String): Boolean {
        return when (config.dmPolicy) {
            "allowlist" -> qqBotEntryMatches(config.allowFrom, senderId)
            "open" -> openDmOptedIn()
            else -> false
        }
    }

    /** DM intake — asal `_is_dm_intake_allowed` (pairing sabko andar leta hai, handshake baad me). */
    fun isDmIntakeAllowed(senderId: String): Boolean {
        val principal = senderId.trim()
        if (principal.isEmpty()) return false
        return config.dmPolicy == "pairing" || isDmAllowed(principal)
    }

    /** Group intake — asal `_is_group_allowed` (disabled/pairing/unknown kabhi forward nahi karte). */
    fun isGroupAllowed(chatId: String, senderId: String = ""): Boolean {
        return when (config.groupPolicy) {
            "allowlist" -> qqBotEntryMatches(config.groupAllowFrom, chatId)
            "open" -> true
            else -> false
        }
    }

    /** Pairing grant — asal gateway pairing store (`qqbot` platform). */
    fun isUserPaired(userId: String): Boolean = isPaired(QQBOT_PLATFORM_ID, userId)

    // ---- Connection lifecycle (asal `connect` / `disconnect`) ----

    /**
     * Asal `connect()` — token → gateway URL → WebSocket. Credential
     * na ho toh fatal (retryable). `isReconnect` sirf interface ke liye
     * hai (QQ ke paas server-side update queue nahi hai).
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        state = QQBotConnectionState.CONNECTING
        if (config.appId.isBlank() || config.clientSecret.isBlank()) {
            setFatal(
                "qq_missing_credentials",
                "QQ startup failed: QQ_APP_ID and QQ_CLIENT_SECRET are required",
                retryable = true
            )
            return false
        }
        running = true
        return try {
            val gatewayUrl = getGatewayUrl()
            log("[$tag] Gateway URL: $gatewayUrl")
            openWs(gatewayUrl)
            state = QQBotConnectionState.CONNECTED
            log("[$tag] Connected")
            true
        } catch (e: Exception) {
            val message = "QQ startup failed: ${e.message}"
            setFatal("qq_connect_error", message, retryable = true)
            log("[$tag] $message")
            cleanup()
            false
        }
    }

    /** Asal `disconnect()` — WS band, jobs cancel, state saaf. */
    fun disconnect() {
        running = false
        state = QQBotConnectionState.DISCONNECTED
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        heartbeatJob = null
        reconnectJob = null
        closeSocket()
        log("[$tag] Disconnected")
    }

    /** Poora scope band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    /** WS zinda hai ya nahi — asal `is_connected`. */
    val isConnected: Boolean get() = running && socket != null

    private fun setFatal(code: String, message: String, retryable: Boolean) {
        fatalError = "$code: $message"
        if (!retryable) state = QQBotConnectionState.FATAL
        log("[$tag] Fatal [$code]: $message")
    }

    private fun cleanup() {
        closeSocket()
    }

    private fun closeSocket() {
        runCatching { socket?.close(1000, "disconnect") }
        socket = null
    }

    // ---- Token management (asal `_ensure_token` / `_get_gateway_url`) ----

    private fun tokenFresh(): Boolean =
        !accessToken.isNullOrEmpty() && System.currentTimeMillis() < tokenExpiresAtMillis - 60_000

    /** Valid token do (singleflight — asal `_token_lock` jaisa Mutex). */
    suspend fun ensureToken(): String {
        if (tokenFresh()) return accessToken!!
        tokenMutex.withLock {
            if (tokenFresh()) return accessToken!!
            val body = qqBotMapToJsonString(
                mapOf("appId" to config.appId, "clientSecret" to config.clientSecret)
            )
            val result = platformPostJson(http, QQBOT_TOKEN_URL, body)
            val obj = when (result) {
                is PlatformHttpResult.Ok -> runCatching {
                    PlatformJson.parseToJsonElement(result.body) as? JsonObject
                }.getOrNull()
                is PlatformHttpResult.Error -> throw RuntimeException(
                    "Failed to get QQ Bot access token: ${result.message}"
                )
            } ?: throw RuntimeException("Failed to get QQ Bot access token: bad response")
            val token = obj["access_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (token.isEmpty()) throw RuntimeException("QQ Bot token response missing access_token: $obj")
            val expiresIn = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 7200L
            accessToken = token
            tokenExpiresAtMillis = System.currentTimeMillis() + expiresIn * 1000
            log("[$tag] Access token refreshed, expires in ${expiresIn}s")
            return token
        }
    }

    private suspend fun getGatewayUrl(): String {
        val token = ensureToken()
        val result = platformGet(
            http, "$QQBOT_API_BASE$QQBOT_GATEWAY_URL_PATH",
            mapOf("Authorization" to "QQBot $token", "User-Agent" to qqBotBuildUserAgent())
        )
        val obj = when (result) {
            is PlatformHttpResult.Ok -> runCatching {
                PlatformJson.parseToJsonElement(result.body) as? JsonObject
            }.getOrNull()
            is PlatformHttpResult.Error -> throw RuntimeException(
                "Failed to get QQ Bot gateway URL: ${result.message}"
            )
        } ?: throw RuntimeException("Failed to get QQ Bot gateway URL: bad response")
        return obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: throw RuntimeException("QQ Bot gateway response missing url: $obj")
    }

    private suspend fun authHeaders(): Map<String, String> {
        val token = ensureToken()
        return mapOf(
            "Authorization" to "QQBot $token",
            "Content-Type" to "application/json",
            "User-Agent" to qqBotBuildUserAgent()
        )
    }

    // ---- WebSocket (asal `_open_ws` / `_listen_loop` / `_heartbeat_loop`) ----

    private fun openWs(gatewayUrl: String) {
        closeSocket()
        connectTimeMillis = System.currentTimeMillis()
        val request = Request.Builder()
            .url(gatewayUrl)
            .header("User-Agent", qqBotBuildUserAgent())
            .build()
        socket = http.newWebSocket(request, QQBotWsListener())
        log("[$tag] WebSocket connected to $gatewayUrl")
    }

    private inner class QQBotWsListener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            scope.launch { handleWsText(text) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            scope.launch { handleWsClosed(code, reason) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // OkHttp onFailure me code nahi milta — 1006 (abnormal) jaisa treat karo.
            scope.launch { handleWsClosed(1006, t.message.orEmpty()) }
        }
    }

    private suspend fun handleWsText(text: String) {
        val payload = runCatching { PlatformJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (payload == null) {
            log("[$tag] Failed to parse JSON: ${text.take(200)}")
            return
        }
        dispatchPayload(payload)
    }

    /** Asal `_dispatch_payload` — op route karo, async handler chalao. */
    suspend fun dispatchPayload(payload: JsonObject) {
        val (action, newSeq) = qqBotRouteGatewayPayload(
            payload, hasSession = sessionId != null, lastSeq = lastSeq
        )
        lastSeq = newSeq
        when (action) {
            is QQBotGatewayAction.Hello -> {
                heartbeatIntervalMillis = action.heartbeatIntervalMillis
                startHeartbeat()
                if (action.resume) sendResume() else sendIdentify()
            }
            is QQBotGatewayAction.Dispatch -> handleDispatch(action.eventType, action.data)
            QQBotGatewayAction.HeartbeatAck -> Unit
            QQBotGatewayAction.ServerReconnect -> {
                log("[$tag] Server requested reconnect (op 7)")
                closeSocket()
                scheduleReconnect(0)
            }
            is QQBotGatewayAction.InvalidSession -> {
                if (!action.resumable) {
                    log("[$tag] Invalid session (op 9, not resumable), clearing session")
                    sessionId = null
                    lastSeq = null
                } else {
                    log("[$tag] Invalid session (op 9, resumable)")
                }
                closeSocket()
                scheduleReconnect(0)
            }
            is QQBotGatewayAction.Unknown -> {
                log("[$tag] Unknown op: ${action.op}")
            }
        }
    }

    /**
     * Gateway route / relay / test se payload do — asal me QQ ka koi
     * inbound webhook nahi hai; yeh seam `dispatchPayload` ko bahar
     * se bulane ke liye hai (Telegram `handleWebhookUpdate` jaisa).
     */
    suspend fun handleGatewayPayload(rawJson: String) {
        val payload = runCatching { PlatformJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return
        dispatchPayload(payload)
    }

    private suspend fun handleDispatch(eventType: String, d: JsonObject) {
        when (eventType) {
            "READY" -> {
                sessionId = d["session_id"]?.jsonPrimitive?.contentOrNull
                log("[$tag] Ready, session_id=$sessionId")
            }
            "RESUMED" -> log("[$tag] Session resumed")
            "INTERACTION_CREATE" -> onInteraction(d)
            in QQBOT_INBOUND_EVENT_TYPES -> onMessageEvent(eventType, d)
            else -> log("[$tag] Unhandled dispatch: $eventType")
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (running) {
                delay(heartbeatIntervalMillis)
                val ws = socket ?: continue
                val seq = lastSeq
                val frame = """{"op":${QQBOT_OP_HEARTBEAT},"d":${seq ?: "null"}}"""
                runCatching { ws.send(frame) }.onFailure { e ->
                    log("[$tag] Heartbeat failed: ${e.message}")
                }
            }
        }
    }

    private suspend fun sendIdentify() {
        val token = ensureToken()
        val payload = buildJsonObject {
            put("op", QQBOT_OP_IDENTIFY)
            put("d", buildJsonObject {
                put("token", "QQBot $token")
                put("intents", QQBOT_IDENTIFY_INTENTS)
                put("shard", kotlinx.serialization.json.buildJsonArray {
                    add(JsonPrimitive(0))
                    add(JsonPrimitive(1))
                })
                put("properties", buildJsonObject {
                    put("\$os", "macOS")
                    put("\$browser", "hermes-agent")
                    put("\$device", "hermes-agent")
                })
            })
        }
        sendWsJson(payload, "Identify")
    }

    private suspend fun sendResume() {
        val token = ensureToken()
        val payload = buildJsonObject {
            put("op", QQBOT_OP_RESUME)
            put("d", buildJsonObject {
                put("token", "QQBot $token")
                put("session_id", sessionId)
                put("seq", lastSeq)
            })
        }
        if (!sendWsJson(payload, "Resume")) {
            sessionId = null
            lastSeq = null
        }
    }

    /** Identify/Resume bhejo — fail ho toh false (asal `_send_ws_auth`). */
    private fun sendWsJson(payload: JsonObject, name: String): Boolean {
        val ws = socket
        if (ws == null) {
            log("[$tag] Cannot send $name: WebSocket not connected")
            return false
        }
        return try {
            val text = PlatformJson.encodeToString(
                kotlinx.serialization.json.JsonObject.serializer(), payload
            )
            ws.send(text)
            log("[$tag] $name sent")
            true
        } catch (e: Exception) {
            log("[$tag] Failed to send $name: ${e.message}")
            false
        }
    }

    /** WS band hone par reconnect — asal `_listen_loop` ka close-code faisla. */
    private suspend fun handleWsClosed(code: Int, reason: String) {
        if (!running) return
        socket = null
        log("[$tag] WebSocket closed: code=$code reason=$reason")
        val durationSeconds = (System.currentTimeMillis() - connectTimeMillis) / 1000.0
        if (durationSeconds < QQBOT_QUICK_DISCONNECT_THRESHOLD_SECONDS && connectTimeMillis > 0) {
            quickDisconnectCount++
            log("[$tag] Quick disconnect (${durationSeconds}s), count: $quickDisconnectCount")
            if (quickDisconnectCount >= QQBOT_MAX_QUICK_DISCONNECT_COUNT) {
                setFatal(
                    "qq_quick_disconnect",
                    "Too many quick disconnects — check bot permissions",
                    retryable = true
                )
                return
            }
        } else {
            quickDisconnectCount = 0
        }
        if (state != QQBotConnectionState.FATAL) state = QQBotConnectionState.DEGRADED
        val fatalDesc = QQBOT_FATAL_CLOSE_CODES[code]
        if (fatalDesc != null) {
            log("[$tag] Bot is $fatalDesc. Check QQ Open Platform.")
            setFatal("qq_$fatalDesc", "Bot is $fatalDesc", retryable = false)
            return
        }
        if (code == QQBOT_CLOSE_RATE_LIMITED) {
            log("[$tag] Rate limited (4008), waiting ${QQBOT_RATE_LIMIT_DELAY_SECONDS}s")
            delay(QQBOT_RATE_LIMIT_DELAY_SECONDS * 1000)
        }
        if (code == QQBOT_CLOSE_INVALID_TOKEN) {
            log("[$tag] Invalid token (4004), will refresh and reconnect")
            accessToken = null
            tokenExpiresAtMillis = 0
        }
        if (code in QQBOT_SESSION_INVALID_CLOSE_CODES) {
            log("[$tag] Session error ($code), clearing session for re-identify")
            sessionId = null
            lastSeq = null
        }
        scheduleReconnect(0)
    }

    /** Reconnect backoff ke saath — asal `_reconnect` (2/5/10/30/60s, max 100). */
    private fun scheduleReconnect(backoffIdx: Int) {
        if (!running || reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var idx = backoffIdx
            while (running && idx < QQBOT_MAX_RECONNECT_ATTEMPTS) {
                val wait = QQBOT_RECONNECT_BACKOFF_SECONDS[minOf(idx, QQBOT_RECONNECT_BACKOFF_SECONDS.size - 1)]
                log("[$tag] Reconnecting in ${wait}s (attempt ${idx + 1})...")
                delay(wait * 1000)
                heartbeatIntervalMillis = 24000L
                try {
                    val gatewayUrl = getGatewayUrl()
                    openWs(gatewayUrl)
                    state = QQBotConnectionState.CONNECTED
                    log("[$tag] Reconnected")
                    return@launch
                } catch (e: Exception) {
                    log("[$tag] Reconnect failed: ${e.message}")
                    idx++
                }
            }
            if (running) {
                log("[$tag] Max reconnect attempts reached")
                state = QQBotConnectionState.DISCONNECTED
            }
        }
    }

    // ---- Inbound message handling (asal `_on_message` / `_handle_*` / `_ingest`) ----

    private suspend fun onMessageEvent(eventType: String, d: JsonObject) {
        val msgId = d["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (msgId.isEmpty() || !dedup.remember(msgId)) {
            log("[$tag] Duplicate or missing message id: $msgId")
            return
        }
        val mapped = qqBotMapInboundMessage(eventType, d) ?: return
        // ACL — pehle, agent se pehle (asal `_handle_*` me waisa hi).
        val allowed = when (eventType) {
            "C2C_MESSAGE_CREATE" -> isDmIntakeAllowed(mapped.source.userId.orEmpty())
            "GROUP_AT_MESSAGE_CREATE" -> isGroupAllowed(
                mapped.source.chatId, mapped.source.userId.orEmpty()
            )
            "GUILD_MESSAGE_CREATE", "GUILD_AT_MESSAGE_CREATE" -> isGroupAllowed(
                qqBotGuildAclTarget(d), mapped.source.userId.orEmpty()
            )
            "DIRECT_MESSAGE_CREATE" -> isDmIntakeAllowed(mapped.source.userId.orEmpty())
            else -> false
        }
        if (!allowed) {
            log("[$tag] Message blocked by ACL: $eventType chat=${mapped.source.chatId}")
            return
        }
        ingest(mapped)
    }

    /** Shared inbound tail — asal `_ingest` (attachments + quote + dispatch). */
    private suspend fun ingest(mapped: QQBotInboundEvent) {
        val d = mapped.rawMessage
        val attachmentsRaw = runCatching { d["attachments"]?.jsonArray }.getOrNull()
        val attachments = attachmentsRaw?.mapNotNull {
            runCatching { it.jsonObject }.getOrNull()
        }.orEmpty()
        val att = processAttachments(attachments)
        var text = mapped.text
        if (att.voiceTranscripts.isNotEmpty()) {
            text = qqBotAppendBlock(text, att.voiceTranscripts.joinToString("\n"))
        }
        if (att.attachmentInfo.isNotEmpty()) {
            text = qqBotAppendBlock(text, att.attachmentInfo)
        }
        var imagePaths = att.imagePaths
        var imageTypes = att.imageMediaTypes
        val quoted = qqBotExtractQuotedParts(d)
        if (quoted.textParts.isNotEmpty() || quoted.attachments.isNotEmpty()) {
            val qAtt = processAttachments(quoted.attachments)
            val quoteBlock = qqBotBuildQuoteBlock(
                quoted.textParts, qAtt.voiceTranscripts, qAtt.attachmentInfo,
                qAtt.imagePaths.isNotEmpty()
            )
            text = qqBotMergeQuoteInto(text, quoteBlock)
            if (qAtt.imagePaths.isNotEmpty()) {
                imagePaths = imagePaths + qAtt.imagePaths
                imageTypes = imageTypes + qAtt.imageMediaTypes
            }
        }
        if (text.isBlank() && imagePaths.isEmpty()) return
        chatTypeMap[mapped.source.chatId] = mapped.source.qqChatType
        lastMsgId[mapped.source.chatId] = mapped.messageId
        val event = mapped.copy(
            text = text,
            type = qqBotDetectMessageType(imagePaths, imageTypes),
            mediaPaths = imagePaths,
            mediaTypes = imageTypes
        )
        dispatchToAgent(event)
    }

    /** Per-chat FIFO dispatch — asal `PerChatUpdateProcessor` jaisa (Telegram precedent). */
    private suspend fun dispatchToAgent(event: QQBotInboundEvent) {
        val tail = chatTails.getOrPut(event.source.chatId) { Mutex() }
        scope.launch {
            tail.withLock {
                sendTyping(event.source.chatId)
                val reply = runCatching { onMessage(event) }.getOrNull()
                if (reply.isNullOrBlank()) return@withLock
                val result = send(event.source.chatId, reply, replyTo = event.messageId)
                if (!result.success) {
                    log("[$tag] Jawab bhejna fail (chat ${event.source.chatId}): ${result.error}")
                }
            }
        }
    }

    // ---- Attachments (asal `_process_attachments` / `_download_and_cache`) ----

    /** Attachments process karo — asal `_process_attachments` ka roop. */
    suspend fun processAttachments(attachments: List<JsonObject>): QQBotAttachmentResult {
        val imagePaths = mutableListOf<String>()
        val imageTypes = mutableListOf<String>()
        val voiceTranscripts = mutableListOf<String>()
        val other = mutableListOf<String>()
        for (att in attachments) {
            val ct = att["content_type"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().lowercase()
            var url = att["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val filename = att["filename"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (url.isEmpty()) continue
            if (url.startsWith("//")) url = "https:$url"
            if (qqBotIsVoiceContentType(ct, filename)) {
                val asrRefer = att["asr_refer_text"]?.jsonPrimitive?.contentOrNull
                    ?.trim()?.takeIf { it.isNotEmpty() }
                val wavUrl = att["voice_wav_url"]?.jsonPrimitive?.contentOrNull
                    ?.trim()?.takeIf { it.isNotEmpty() }
                val transcript = sttVoiceAttachment(url, ct, filename, asrRefer, wavUrl)
                if (transcript != null) voiceTranscripts.add("[Voice] $transcript")
                else voiceTranscripts.add("[Voice] [语音识别失败]")
                continue
            }
            val isImage = ct.startsWith("image/")
            val cached = downloadAndCache(url, ct, filename) ?: continue
            if (!isImage) {
                val label = if (ct.startsWith("video/")) "video" else "file"
                other.add("[$label: ${filename.ifEmpty { ct }} ($cached)]")
            } else {
                imagePaths.add(cached)
                imageTypes.add(ct.ifEmpty { "image/jpeg" })
            }
        }
        return QQBotAttachmentResult(imagePaths, imageTypes, voiceTranscripts, other.joinToString("\n"))
    }

    /** URL download karke cache karo — asal `_download_and_cache`. */
    private suspend fun downloadAndCache(url: String, contentType: String, originalName: String = ""): String? {
        if (!qqBotIsSafeMediaUrl(url)) {
            log("[$tag] Blocked unsafe URL: ${url.take(80)}")
            return null
        }
        val dir = mediaDir() ?: return null
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val headers = qqMediaHeaders()
                val req = Request.Builder().url(url).apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }.build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    val respCt = resp.header("Content-Type").orEmpty()
                    bytes to respCt
                }
            }.getOrNull()
        } ?: return null
        val (data, _) = result
        return withContext(Dispatchers.IO) {
            runCatching {
                if (contentType.startsWith("image/")) {
                    val ext = qqBotExtForMime(contentType)
                    val file = File(dir, "qq_${data.contentHashCode().toString(16)}$ext")
                    file.writeBytes(data)
                    file.absolutePath
                } else if (contentType == "voice" || contentType.startsWith("audio/")) {
                    convertAudioToWavFile(data, url)
                } else {
                    val name = originalName.ifEmpty {
                        url.substringAfterLast("/").ifEmpty { "qq_attachment" }
                    }.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val file = File(dir, name)
                    file.writeBytes(data)
                    file.absolutePath
                }
            }.getOrNull()
        }
    }

    private fun mediaDir(): File? {
        val dir = config.mediaCacheDir ?: File(System.getProperty("java.io.tmpdir"), "qqbot-media")
        return runCatching {
            dir.mkdirs()
            if (dir.isDirectory) dir else null
        }.getOrNull()
    }

    /** QQ media CDN ke liye auth header — asal `_qq_media_headers`. */
    private fun qqMediaHeaders(): Map<String, String> {
        val token = accessToken
        return if (!token.isNullOrEmpty()) mapOf("Authorization" to "QQBot $token") else emptyMap()
    }

    /** MIME se extension — asal `ext_for_mime` (mimetypes guess, fallback .jpg). */
    private fun qqBotExtForMime(contentType: String): String = when (contentType.lowercase()) {
        "image/jpeg" -> ".jpg"
        "image/png" -> ".png"
        "image/gif" -> ".gif"
        "image/webp" -> ".webp"
        "image/bmp" -> ".bmp"
        else -> ".jpg"
    }

    /** Audio bytes ko .wav me badlo aur cache karo — asal `_convert_audio_to_wav`. */
    private suspend fun convertAudioToWavFile(data: ByteArray, sourceUrl: String): String? {
        val dir = mediaDir() ?: return null
        val ext = urlExt(sourceUrl).ifEmpty { qqBotGuessExtFromData(data) }
        val converter = convertAudioToWav
        if (converter != null) {
            val wav = runCatching { converter(data, "audio$ext") }.getOrNull()
            if (wav != null) {
                val file = File(dir, "qq_voice.wav")
                file.writeBytes(wav)
                return file.absolutePath
            }
        }
        // Conversion na ho toh original bytes hi cache karo (asal fallback jaisa).
        val file = File(dir, "qq_voice$ext")
        file.writeBytes(data)
        return file.absolutePath
    }

    private fun urlExt(url: String): String {
        val path = url.substringBefore("?").substringAfterLast("/")
        val ext = path.substringAfterLast(".", "")
        return if (ext.isNotEmpty() && ext.length <= 5) ".$ext".lowercase() else ""
    }

    // ---- Voice STT (asal `_stt_voice_attachment` / `_call_stt`) ----

    /**
     * Voice transcribe karo — asal priority: QQ ka free
     * `asr_refer_text` → `voice_wav_url` (pehle se WAV) par STT →
     * original URL (SILK→WAV) par STT. Transcript ya null.
     */
    suspend fun sttVoiceAttachment(
        url: String,
        contentType: String,
        filename: String,
        asrReferText: String? = null,
        voiceWavUrl: String? = null
    ): String? {
        if (!asrReferText.isNullOrBlank()) return asrReferText
        val stt = config.stt ?: run {
            log("[$tag] STT not configured (no stt config or QQ_STT_API_KEY)")
            return null
        }
        val isPreWav = !voiceWavUrl.isNullOrBlank()
        var downloadUrl = url
        if (isPreWav) {
            val wav = voiceWavUrl!!
            downloadUrl = if (wav.startsWith("//")) "https:$wav" else wav
        }
        if (!qqBotIsSafeMediaUrl(downloadUrl)) {
            log("[$tag] STT blocked unsafe URL: ${downloadUrl.take(80)}")
            return null
        }
        val audioData = downloadBytes(downloadUrl, qqMediaHeaders()) ?: return null
        if (audioData.size < 10) return null
        val wavBytes: ByteArray = if (isPreWav) {
            audioData
        } else {
            val converter = convertAudioToWav
            if (converter == null) {
                // Android par SILK decode nahi hai (no pilk/ffmpeg, no shell) — STT nahi ho sakta.
                log("[$tag] STT: no audio converter on Android — cannot decode ${filename.ifEmpty { contentType }}")
                return null
            }
            runCatching { converter(audioData, filename) }.getOrNull() ?: return null
        }
        return callStt(wavBytes, stt)
    }

    private suspend fun downloadBytes(url: String, headers: Map<String, String>): ByteArray? =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(url).apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }.build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.bytes()
                }
            }.getOrNull()
        }

    /** WAV ko OpenAI-compatible STT API par bhejo — asal `_call_stt`. */
    private suspend fun callStt(wavBytes: ByteArray, stt: QQBotSttConfig): String? {
        return withContext(Dispatchers.IO) {
            runCatching {
                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file", "qq_voice.wav",
                        wavBytes.toRequestBody("audio/wav".toMediaType())
                    )
                    .addFormDataPart("model", stt.model)
                    .build()
                val req = Request.Builder()
                    .url("${stt.baseUrl}/audio/transcriptions")
                    .header("Authorization", "Bearer ${stt.apiKey}")
                    .post(body)
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val text = resp.body?.string().orEmpty()
                    val obj = runCatching {
                        PlatformJson.parseToJsonElement(text) as? JsonObject
                    }.getOrNull() ?: return@use null
                    // Zhipu/GLM: choices[0].message.content; OpenAI/Whisper: text.
                    val choices = runCatching { obj["choices"]?.jsonArray }.getOrNull()
                    val fromChoices = choices?.firstOrNull()?.jsonObject
                        ?.get("message")?.jsonObject
                        ?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val fromText = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    (fromChoices.ifEmpty { fromText }).takeIf { it.isNotEmpty() }
                }
            }.getOrNull()
        }
    }

    // ---- REST API (asal `_api_request` / `_auth_headers`) ----

    /** QQ REST call — asal `_api_request` (400+ par RuntimeException, biz_code message me). */
    suspend fun apiRequest(
        method: String,
        path: String,
        body: Map<String, Any?>? = null,
        timeoutSeconds: Long = QQBOT_DEFAULT_API_TIMEOUT_SECONDS
    ): JsonObject {
        val url = "$QQBOT_API_BASE$path"
        val jsonBody = body?.let { qqBotMapToJsonString(it) }
        val result = when (method.uppercase()) {
            "GET" -> platformGet(http, url, authHeaders())
            "PUT" -> putJson(url, jsonBody.orEmpty(), authHeaders())
            else -> platformPostJson(http, url, jsonBody.orEmpty(), authHeaders())
        }
        val text = when (result) {
            is PlatformHttpResult.Ok -> result.body
            is PlatformHttpResult.Error -> throw RuntimeException(
                "QQ Bot API error [${result.status}] $path: ${result.message}"
            )
        }
        val obj = runCatching { PlatformJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw RuntimeException("QQ Bot API bad JSON [$path]: ${text.take(200)}")
        val status = obj["code"]?.jsonPrimitive?.intOrNull
        if (status != null && status != 0) {
            throw RuntimeException(
                "QQ Bot API error [$status] $path: ${obj["message"]?.jsonPrimitive?.contentOrNull ?: obj}"
            )
        }
        return obj
    }

    private suspend fun putJson(url: String, body: String, headers: Map<String, String>): PlatformHttpResult =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(url)
                    .put(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .build()
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) PlatformHttpResult.Ok(resp.code, text)
                    else PlatformHttpResult.Error(resp.code, text.take(500).ifEmpty { "HTTP ${resp.code}" })
                }
            } catch (e: Exception) {
                PlatformHttpResult.Error(0, e.message ?: e.javaClass.simpleName)
            }
        }

    // ---- Outbound messaging (asal `send` / `_send_chunk` / `_send_text_to`) ----

    private val notConnected: QQBotSendResult
        get() = QQBotSendResult.failed("Not connected", retryable = true)

    /** Reconnect ka intezaar karo — asal `_wait_for_reconnection` (15s tak). */
    private suspend fun ensureConnected(): Boolean {
        if (isConnected) return true
        log("[$tag] Not connected — waiting for reconnection (up to ${QQBOT_RECONNECT_WAIT_SECONDS}s)")
        val waited = waitForConnection()
        if (waited) log("[$tag] Reconnected")
        else log("[$tag] Still not connected after ${QQBOT_RECONNECT_WAIT_SECONDS}s")
        return waited
    }

    private suspend fun waitForConnection(): Boolean {
        var waited = 0L
        while (waited < (QQBOT_RECONNECT_WAIT_SECONDS * 1000).toLong()) {
            delay(QQBOT_RECONNECT_POLL_INTERVAL_MILLIS)
            waited += QQBOT_RECONNECT_POLL_INTERVAL_MILLIS
            if (isConnected) return true
        }
        return false
    }

    /**
     * Text/markdown bhejo — asal `send`: format, 4000-char chunks,
     * transient fail par retry. Sirf pehle chunk par reply_to lagta hai.
     */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): QQBotSendResult {
        if (!ensureConnected()) return notConnected
        if (content.isBlank()) return QQBotSendResult.ok()
        val chunks = splitTextChunks(formatMessage(content), QQBOT_MAX_MESSAGE_LENGTH)
        var lastResult = QQBotSendResult.failed("No chunks")
        var anchor = replyTo
        for (chunk in chunks) {
            lastResult = sendChunk(chatId, chunk, anchor)
            if (!lastResult.success) return lastResult
            anchor = null
        }
        return lastResult
    }

    private suspend fun sendChunk(chatId: String, content: String, replyTo: String?): QQBotSendResult {
        val sender = textSender(guessChatType(chatId))
            ?: return QQBotSendResult.failed("Unknown chat type for $chatId")
        var lastError: Exception? = null
        for (attempt in 0 until 3) {
            try {
                return sender(chatId, content, replyTo)
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty().lowercase()
                if (QQBotPermanentSendErrors.any { it in msg } || "bad request" in msg) break
                if (attempt < 2) {
                    val wait = 1000L * (1 shl attempt)
                    log("[$tag] send retry ${attempt + 1}/3 after ${wait}ms: $e")
                    delay(wait)
                }
            }
        }
        val errorMsg = lastError?.message?.takeIf { it.isNotEmpty() }
            ?: lastError?.javaClass?.simpleName ?: "Unknown error"
        log("[$tag] Send failed: $errorMsg")
        val retryable = QQBotPermanentSendErrors.none { it in errorMsg.lowercase() }
        return QQBotSendResult.failed(errorMsg, retryable)
    }

    /** Permanent send galtiyan — asal `_PERMANENT_SEND_ERRORS` (retry nahi). */
    companion object {
        val QQBotPermanentSendErrors: List<String> = listOf("invalid", "forbidden", "not found")
    }

    /** Chat type ke hisab se text sender — asal `_text_sender` (guild me keyboard nahi). */
    private fun textSender(
        chatType: String,
        keyboardOk: Boolean = false
    ): (suspend (String, String, String?) -> QQBotSendResult)? {
        if (keyboardOk && chatType == "guild") return null
        return when (chatType) {
            "c2c" -> { id, text, reply -> sendTextTo("c2c", id, text, reply) }
            "group" -> { id, text, reply -> sendTextTo("group", id, text, reply) }
            "guild" -> { id, text, reply -> sendGuildText(id, text, reply) }
            else -> null
        }
    }

    /** Keyboard ke saath text sender — asal `_send_text_to` ka keyboard hissa. */
    private suspend fun sendTextTo(
        chatType: String,
        targetId: String,
        content: String,
        replyTo: String? = null,
        keyboard: QQBotInlineKeyboard? = null
    ): QQBotSendResult {
        val msgSeq = qqBotNextMsgSeq(replyTo ?: targetId)
        var body = qqBotBuildTextBody(content, replyTo, config.markdownSupport, msgSeq)
        if (replyTo != null) {
            body = qqBotJsonPlus(body, "msg_id", JsonPrimitive(replyTo))
        }
        if (keyboard != null) {
            body = qqBotJsonPlus(body, "keyboard", keyboard.toJson())
        }
        return postMessage(qqBotMessagesPath(chatType, targetId), body)
    }

    private suspend fun sendGuildText(channelId: String, content: String, replyTo: String? = null): QQBotSendResult {
        val body = buildJsonObject {
            put("content", content.take(QQBOT_MAX_MESSAGE_LENGTH))
            if (replyTo != null) put("msg_id", replyTo)
        }
        return postMessage("/channels/$channelId/messages", body)
    }

    private suspend fun postMessage(path: String, body: JsonObject): QQBotSendResult {
        val data = apiRequest("POST", path, bodyMap(body))
        val id = data["id"]?.jsonPrimitive?.contentOrNull
            ?: data["data"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
            ?: java.util.UUID.randomUUID().toString().take(12)
        return QQBotSendResult.ok(id, data)
    }

    /** JsonObject ko Map me badlo (apiRequest ke liye). */
    private fun bodyMap(body: JsonObject): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        for ((k, v) in body) {
            out[k] = when (v) {
                is JsonObject -> bodyMap(v)
                is kotlinx.serialization.json.JsonArray -> v.map { el ->
                    if (el is JsonObject) bodyMap(el) else jsonPrimitiveToAny(el)
                }
                else -> jsonPrimitiveToAny(v)
            }
        }
        return out
    }

    private fun jsonPrimitiveToAny(el: kotlinx.serialization.json.JsonElement): Any? {
        val prim = el as? JsonPrimitive ?: return el.toString()
        if (prim.isString) return prim.contentOrNull
        prim.contentOrNull?.toLongOrNull()?.let { return it }
        prim.contentOrNull?.toDoubleOrNull()?.let { return it }
        prim.contentOrNull?.toBooleanStrictOrNull()?.let { return it }
        return prim.contentOrNull
    }

    // ---- Inline-keyboard outbound (asal `send_with_keyboard` / approval / update prompt) ----

    /**
     * Ek text message keyboard ke saath — asal `send_with_keyboard`
     * (chunk nahi — split buttons ko orphan kar dega; guild unsupported).
     */
    suspend fun sendWithKeyboard(
        chatId: String,
        content: String,
        keyboard: QQBotInlineKeyboard,
        replyTo: String? = null
    ): QQBotSendResult {
        if (!ensureConnected()) return notConnected
        val chatType = guessChatType(chatId)
        val sender = textSender(chatType, keyboardOk = true)
            ?: return QQBotSendResult.failed(
                "Inline keyboards not supported for chat_type '$chatType'", retryable = false
            )
        val truncated = formatMessage(content).take(QQBOT_MAX_MESSAGE_LENGTH)
        return try {
            when (chatType) {
                "c2c", "group" -> sendTextTo(chatType, chatId, truncated, replyTo, keyboard)
                else -> QQBotSendResult.failed("Inline keyboards not supported for chat_type '$chatType'")
            }
        } catch (e: Exception) {
            log("[$tag] send_with_keyboard failed: $e")
            QQBotSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** 3-button approval request — asal `send_approval_request`. */
    suspend fun sendApprovalRequest(
        chatId: String,
        req: QQBotApprovalRequest,
        replyTo: String? = null
    ): QQBotSendResult {
        val keyboard = qqBotBuildApprovalKeyboard(req.sessionKey, req.allowPermanent)
        return sendWithKeyboard(chatId, qqBotBuildApprovalText(req), keyboard, replyTo)
    }

    /**
     * Exec approval prompt — asal `_send_exec_approval_prompt` (gateway
     * contract: button click `_default_interaction_dispatch` se resolve
     * hota hai). QQ ke 3-button keyboard me `session` tier nahi hai —
     * sirf `always` choice aur command/reason use hote hain.
     */
    suspend fun sendExecApprovalPrompt(
        chatId: String,
        sessionKey: String,
        title: String,
        description: String,
        command: String,
        choices: List<String>,
        smartDenied: Boolean = false,
        replyTo: String? = null
    ): QQBotSendResult {
        var desc = description
        if (smartDenied) desc += " Owner override applies to this one operation only."
        val req = QQBotApprovalRequest(
            sessionKey = sessionKey,
            title = "Execute this command?",
            description = desc,
            commandPreview = command,
            timeoutSec = QQBOT_APPROVAL_TIMEOUT_SECONDS,
            allowPermanent = "always" in choices
        )
        return sendApprovalRequest(chatId, req, replyTo ?: lastMsgId[chatId])
    }

    /** Update-confirm prompt — asal `send_update_prompt` (Yes/No keyboard). */
    suspend fun sendUpdatePrompt(
        chatId: String,
        prompt: String,
        default: String = "",
        sessionKey: String = "",
        metadata: Map<String, Any?>? = null
    ): QQBotSendResult {
        val defaultHint = if (default.isNotEmpty()) " (default: $default)" else ""
        val content = "☤ **Update Needs Your Input**\n\n$prompt$defaultHint"
        return sendWithKeyboard(
            chatId, content, qqBotBuildUpdatePromptKeyboard(), replyTo = lastMsgId[chatId]
        )
    }

    // ---- Native media sending (asal `send_image` / `send_voice` / `send_video` / `send_document`) ----

    suspend fun sendImage(chatId: String, imageUrl: String, caption: String? = null, replyTo: String? = null): QQBotSendResult {
        val result = sendMedia(chatId, imageUrl, QQBOT_MEDIA_TYPE_IMAGE, caption, replyTo)
        if (result.success || !qqBotIsUrl(imageUrl)) return result
        log("[$tag] Image send failed, falling back to text: ${result.error}")
        val fallback = if (!caption.isNullOrBlank()) "$caption\n$imageUrl" else imageUrl
        return send(chatId, fallback, replyTo)
    }

    suspend fun sendImageFile(chatId: String, imagePath: String, caption: String? = null, replyTo: String? = null): QQBotSendResult =
        sendMedia(chatId, imagePath, QQBOT_MEDIA_TYPE_IMAGE, caption, replyTo)

    suspend fun sendVoice(chatId: String, audioPath: String, caption: String? = null, replyTo: String? = null): QQBotSendResult =
        sendMedia(chatId, audioPath, QQBOT_MEDIA_TYPE_VOICE, caption, replyTo)

    suspend fun sendVideo(chatId: String, videoPath: String, caption: String? = null, replyTo: String? = null): QQBotSendResult =
        sendMedia(chatId, videoPath, QQBOT_MEDIA_TYPE_VIDEO, caption, replyTo)

    suspend fun sendDocument(
        chatId: String,
        filePath: String,
        caption: String? = null,
        fileName: String? = null,
        replyTo: String? = null
    ): QQBotSendResult = sendMedia(chatId, filePath, QQBOT_MEDIA_TYPE_FILE, caption, replyTo, fileName)

    /**
     * Media bhejo — asal `_send_media`: URL → ek POST `.../files`
     * (`url=`; QQ khud fetch karta hai). Local file → chunked upload.
     * Guild is raaste se supported nahi hai.
     */
    suspend fun sendMedia(
        chatId: String,
        mediaSource: String,
        fileType: Int,
        caption: String? = null,
        replyTo: String? = null,
        fileName: String? = null
    ): QQBotSendResult {
        if (!ensureConnected()) return notConnected
        val chatType = guessChatType(chatId)
        if (chatType == "guild") {
            return QQBotSendResult.failed("Guild media send not supported via this path")
        }
        return try {
            val upload = if (qqBotIsUrl(mediaSource)) {
                val resolvedName = fileName ?: mediaSource.substringBefore("?")
                    .substringAfterLast("/").ifEmpty { "media" }
                uploadMedia(
                    chatType, chatId, fileType, url = mediaSource,
                    fileName = if (fileType == QQBOT_MEDIA_TYPE_FILE) resolvedName else null
                )
            } else {
                uploadLocalFile(chatType, chatId, mediaSource, fileType, fileName)
            }
            val fileInfo = upload["file_info"]?.jsonObject
                ?: upload["data"]?.jsonObject?.get("file_info")?.jsonObject
            if (fileInfo == null) {
                return QQBotSendResult.failed("Upload returned no file_info: $upload")
            }
            val body = buildJsonObject {
                put("msg_type", QQBOT_MSG_TYPE_MEDIA)
                put("media", buildJsonObject { put("file_info", fileInfo) })
                put("msg_seq", qqBotNextMsgSeq(chatId))
                if (!caption.isNullOrBlank()) put("content", caption.take(QQBOT_MAX_MESSAGE_LENGTH))
                if (replyTo != null) put("msg_id", replyTo)
            }
            postMessage(qqBotMessagesPath(chatType, chatId), body)
        } catch (e: QQBotUploadDailyLimitExceededError) {
            log("[$tag] Daily upload limit exceeded for ${e.fileName} (${e.fileSizeHuman})")
            QQBotSendResult.failed(
                "QQ daily upload limit exceeded for '${e.fileName}' (${e.fileSizeHuman}). Retry tomorrow.",
                retryable = false
            )
        } catch (e: QQBotUploadFileTooLargeError) {
            log("[$tag] File too large: ${e.fileName} (${e.fileSizeHuman}, platform limit ${e.limitHuman})")
            QQBotSendResult.failed(
                "'${e.fileName}' (${e.fileSizeHuman}) exceeds the QQ per-file upload limit (${e.limitHuman}).",
                retryable = false
            )
        } catch (e: Exception) {
            log("[$tag] Media send failed: $e")
            QQBotSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Media upload — asal `_upload_media` (transient fail par 3 koshish). */
    suspend fun uploadMedia(
        targetType: String,
        targetId: String,
        fileType: Int,
        url: String? = null,
        fileData: String? = null,
        srvSendMsg: Boolean = false,
        fileName: String? = null
    ): JsonObject {
        val path = qqBotRestPath(targetType, targetId, "files")
        val body = mutableMapOf<String, Any?>(
            "file_type" to fileType,
            "srv_send_msg" to srvSendMsg
        )
        if (url != null) body["url"] = url
        else if (fileData != null) body["file_data"] = fileData
        if (fileType == QQBOT_MEDIA_TYPE_FILE && fileName != null) body["file_name"] = fileName
        var lastError: Exception? = null
        for (attempt in 0 until 3) {
            try {
                return apiRequest("POST", path, body, QQBOT_FILE_UPLOAD_TIMEOUT_SECONDS)
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if (attempt == 2 || listOf("400", "401", "Invalid", "timeout", "Timeout").any { it in msg }) throw e
                delay((1500 * (attempt + 1)).toLong())
            }
        }
        throw lastError ?: RuntimeException("Upload failed")
    }

    /** Local file chunked-upload karo — asal `_upload_local_file`. */
    suspend fun uploadLocalFile(
        chatType: String,
        targetId: String,
        mediaSource: String,
        fileType: Int,
        fileName: String?
    ): JsonObject {
        val localPath = File(mediaSource)
        if (!localPath.exists() || !localPath.isFile) {
            if (mediaSource.startsWith("<") || mediaSource.length < 3) {
                throw IllegalArgumentException("Invalid media source (looks like a placeholder): '$mediaSource'")
            }
            throw java.io.FileNotFoundException("Media file not found: $localPath")
        }
        val uploader = QQBotChunkedUploader(
            apiRequest = { method, path, body, timeout -> apiRequest(method, path, body, timeout) },
            httpPut = { url, data -> putBytes(url, data) },
            log = log
        )
        return uploader.upload(chatType, targetId, localPath, fileType, fileName ?: localPath.name)
    }

    /** COS presigned URL par PUT — chunked uploader ke liye (status code wapas). */
    private suspend fun putBytes(url: String, data: ByteArray): Int =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url)
                .put(data.toRequestBody("application/octet-stream".toMediaType()))
                .header("Content-Length", data.size.toString())
                .build()
            http.newCall(req).execute().use { it.code }
        }

    // ---- Typing (asal `send_typing` — C2C only, 50s debounce) ----

    /** Typing indicator — asal `send_typing` (c2c only, last inbound msg_id chahiye). */
    suspend fun sendTyping(chatId: String) {
        val msgId = lastMsgId[chatId] ?: return
        val now = System.currentTimeMillis()
        if (!isConnected || guessChatType(chatId) != "c2c") return
        val last = typingSentAt[chatId] ?: 0L
        if (now - last < QQBOT_TYPING_DEBOUNCE_SECONDS * 1000) return
        try {
            val body = buildJsonObject {
                put("msg_type", QQBOT_MSG_TYPE_INPUT_NOTIFY)
                put("msg_id", msgId)
                put("input_notify", buildJsonObject {
                    put("input_type", 1)
                    put("input_second", QQBOT_TYPING_INPUT_SECONDS)
                })
                put("msg_seq", qqBotNextMsgSeq(chatId))
            }
            apiRequest("POST", "/v2/users/$chatId/messages", bodyMap(body))
            typingSentAt[chatId] = now
        } catch (e: Exception) {
            log("[$tag] send_typing failed: ${e.message}")
        }
    }

    // ---- Inline-keyboard interactions (asal `_on_interaction` / ACK / dispatch) ----

    /** INTERACTION_CREATE handle karo — pehle ACK, phir callback (asal `_on_interaction`). */
    suspend fun onInteraction(d: JsonObject) {
        val event = runCatching { qqBotParseInteractionEvent(d) }.getOrNull() ?: run {
            log("[$tag] Failed to parse INTERACTION_CREATE")
            return
        }
        if (event.id.isEmpty()) {
            log("[$tag] INTERACTION_CREATE missing id, skipping ACK")
            return
        }
        try {
            acknowledgeInteraction(event.id)
        } catch (e: Exception) {
            log("[$tag] Failed to ACK interaction ${event.id}: $e")
        }
        log(
            "[$tag] Interaction: scene=${event.scene} button_data='${event.buttonData}' " +
                "operator=${event.operatorOpenid}"
        )
        val callback = interactionCallback
        if (callback == null) {
            log("[$tag] No interaction callback registered; dropping button click '${event.buttonData}'")
            return
        }
        try {
            callback(event)
        } catch (e: Exception) {
            log("[$tag] Interaction callback raised: $e")
        }
    }

    /** Button interaction ACK — asal `_acknowledge_interaction` (PUT /interactions/{id}, code 0). */
    suspend fun acknowledgeInteraction(interactionId: String, code: Int = 0) {
        val result = putJson(
            "$QQBOT_API_BASE/interactions/$interactionId",
            qqBotMapToJsonString(mapOf("code" to code)),
            authHeaders()
        )
        if (result is PlatformHttpResult.Error) {
            throw RuntimeException("Interaction ACK failed [${result.status}]: ${result.message.take(200)}")
        }
    }

    /**
     * Default interaction dispatch — asal `_default_interaction_dispatch`:
     * `approve:<session_key>:<decision>` → approval resolver;
     * `update_prompt:<answer>` → update-response file; baaki ignore.
     */
    suspend fun defaultInteractionDispatch(event: QQBotInteractionEvent) {
        val buttonData = event.buttonData
        if (buttonData.isEmpty()) return
        val approval = qqBotParseApprovalButtonData(buttonData)
        if (approval != null) {
            val (sessionKey, decision) = approval
            val choice = qqBotApprovalDecisionToChoice(decision)
            if (!qqBotIsAuthorizedInteractionForSession(event, sessionKey)) {
                log(
                    "[$tag] Rejected unauthorized approval click for session $sessionKey " +
                        "(operator=${event.operatorOpenid})"
                )
                return
            }
            try {
                val count = onApprovalResolved(sessionKey, choice)
                log(
                    "[$tag] Button resolved $count approval(s) for session $sessionKey " +
                        "(choice=$choice, operator=${event.operatorOpenid})"
                )
            } catch (e: Exception) {
                log("[$tag] resolve_gateway_approval failed for session $sessionKey: $e")
            }
            return
        }
        val updateAnswer = qqBotParseUpdatePromptButtonData(buttonData)
        if (updateAnswer != null) {
            val chat = event.groupOpenid.ifEmpty { event.guildId.ifEmpty { event.userOpenid } }
            if (!qqBotIsAuthorizedInteractionForSession(event, qqBotUpdatePromptSessionKey(event, config.profile))) {
                log("[$tag] Rejected unauthorized update prompt click (operator=${event.operatorOpenid})")
                return
            }
            writeUpdateResponse(updateAnswer, event.operatorOpenid)
            return
        }
        log("[$tag] Unrecognised button_data '$buttonData' from interaction ${event.id}")
    }

    /** Update-prompt jawab likho — asal `_write_update_response` (tmp + rename, atomic). */
    fun writeUpdateResponse(answer: String, operator: String = "") {
        val writer = onUpdateResponse
        if (writer != null) {
            writer(answer, operator)
            return
        }
        val file = config.updateResponseFile ?: return
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(answer, Charsets.UTF_8)
            tmp.renameTo(file)
            log("[$tag] QQ update prompt answered '$answer' by ${operator.ifEmpty { "(unknown)" }}")
        } catch (e: Exception) {
            log("[$tag] Failed to write update response: $e")
        }
    }

    // ---- Format / chat info / helpers (asal `format_message` / `get_chat_info`) ----

    /** Markdown pass-through (support ho) warna strip — asal `format_message`. */
    fun formatMessage(content: String): String =
        if (config.markdownSupport) content else stripMarkdownBasic(content)

    /** Chat info — asal `get_chat_info` (naam = id; group/guild vs dm). */
    fun getChatInfo(chatId: String): Map<String, String> {
        val chatType = guessChatType(chatId)
        return mapOf(
            "name" to chatId,
            "type" to if (chatType == "group" || chatType == "guild") "group" else "dm"
        )
    }

    /** Chat type andazo — asal `_guess_chat_type` (inbound se yaad, fallback `c2c`). */
    fun guessChatType(chatId: String): String = chatTypeMap[chatId] ?: "c2c"

    /** Lamba text chunk karo — asal `truncate_message` (native splitter). */
    fun chunkText(content: String, maxLength: Int = QQBOT_MAX_MESSAGE_LENGTH): List<String> =
        splitTextChunks(content, maxLength)

    /** Home channel par message — cron/notification delivery ke liye (Telegram precedent). */
    suspend fun sendToHomeChannel(content: String, homeChannel: String): QQBotSendResult =
        send(homeChannel, content)
}
