package com.hermes.agent.gateway.platforms.yuanbao

import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

// WebSocket lifecycle — asal `gateway/platforms/yuanbao.py` ka
// `ConnectionManager`: open/close, AUTH_BIND, ping/pong heartbeat,
// receive loop, backoff reconnect, debounce, pending acks.
//
// OkHttp WebSocket (asal `websockets` library ki jagah): built-in
// ping/pong band (asal `ping_interval=None` jaisa) — heartbeat hum
// khud protobuf PING se karte hain. Binary frames hi aate hain;
// text frame aaye toh ignore hota hai (asal `isinstance(raw, bytes)`
// check jaisa).

/** Heartbeat interval — asal `HEARTBEAT_INTERVAL_SECONDS` (30s). */
const val YUANBAO_HEARTBEAT_INTERVAL_MS = 30_000L

/** Connect timeout — asal `CONNECT_TIMEOUT_SECONDS` (15s). */
const val YUANBAO_CONNECT_TIMEOUT_MS = 15_000L

/** AUTH_BIND timeout — asal `AUTH_TIMEOUT_SECONDS` (10s). */
const val YUANBAO_AUTH_TIMEOUT_MS = 10_000L

/** Max reconnect attempts — asal `MAX_RECONNECT_ATTEMPTS` (100). */
const val YUANBAO_MAX_RECONNECT_ATTEMPTS = 100

/** Default send timeout — asal `DEFAULT_SEND_TIMEOUT` (30s). */
const val YUANBAO_DEFAULT_SEND_TIMEOUT_MS = 30_000L

/** WS close handshake cap — asal `WS_CLOSE_TIMEOUT_S` (1s). */
const val YUANBAO_WS_CLOSE_TIMEOUT_MS = 1_000L

/** Permanent close codes — kabhi reconnect nahi — asal `NO_RECONNECT_CLOSE_CODES`. */
val YUANBAO_NO_RECONNECT_CLOSE_CODES = setOf(4012, 4013, 4014, 4018, 4019, 4021)

/** Missed pongs jin par reconnect ho — asal `HEARTBEAT_TIMEOUT_THRESHOLD` (2). */
const val YUANBAO_HEARTBEAT_TIMEOUT_THRESHOLD = 2

/** Debounce window — asal `ConnectionManager._DEBOUNCE_WINDOW` (1.5s). */
const val YUANBAO_DEBOUNCE_WINDOW_MS = 1500L

/** PONG wait — asal heartbeat loop ka 10s wait. */
const val YUANBAO_PONG_TIMEOUT_MS = 10_000L

private val LOG: Logger = Logger.getLogger("YuanbaoConnection")

/** Business request ka jawab — asal `send_biz_request` ka dict. */
data class YuanbaoBizResponse(
    val head: YuanbaoHead,
    val data: ByteArray = byteArrayOf()
)

/**
 * Yuanbao WS connection — asal `ConnectionManager`.
 *
 * @param config adapter config (ws_url, api_domain, route_env).
 * @param signManager sign-token ke liye (cache ke saath).
 * @param onInboundPush decoded push bytes → inbound pipeline (debounce ke baad).
 * @param onStateChange connection state badle toh gateway ko bataye.
 * @param getBotId / setBotId bot_id sign-token se aata hai (AUTH_BIND me uid banta hai).
 * @param http custom OkHttp client (null = default).
 */
class YuanbaoConnection(
    private val config: YuanbaoAdapterConfig,
    private val signManager: YuanbaoSignManager,
    private val onInboundPush: (ByteArray) -> Unit,
    private val onStateChange: (PlatformConnectionState) -> Unit = {},
    private val getBotId: () -> String?,
    private val setBotId: (String) -> Unit,
    http: OkHttpClient? = null
) {
    private val httpClient: OkHttpClient = http ?: defaultPlatformHttpClient(
        connectSeconds = 30, readSeconds = 0
    )
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var socket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    @Volatile var connectId: String? = null
        private set
    @Volatile var isConnected: Boolean = false
        private set
    @Volatile var isRunning: Boolean = false
        private set

    private val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<Any>>()
    /** PONG future — `Any` map me Boolean value ke roop me rakha jata hai. */
    private var pendingPong: CompletableDeferred<Any>? = null
    private var consecutiveHbTimeouts = 0
    private var reconnectAttempts = 0
    private var reconnecting = false

    // Debounce buffer — ek sender se 1.5s ke andar aaye frames ek
    // pipeline execution me merge hote hain (multi-part message).
    private val inboundBuffer = ConcurrentHashMap<String, MutableList<ByteArray>>()
    private val inboundTimers = ConcurrentHashMap<String, Job>()

    /** WS khula hai ya nahi — asal `ConnectionManager.is_connected`. */
    fun isSocketOpen(): Boolean = socket != null && isConnected

    /**
     * sign-token → WS connect → AUTH_BIND → loops shuru. Asal `open()`.
     * Credentials na hon toh false (fatal, retryable nahi).
     */
    suspend fun open(): Boolean {
        if (config.appId.isBlank() || config.appSecret.isBlank()) {
            LOG.severe("Yuanbao startup failed: YUANBAO_APP_ID and YUANBAO_APP_SECRET are required")
            onStateChange(PlatformConnectionState.FATAL)
            return false
        }
        if (isConnected) return true
        isRunning = true
        onStateChange(PlatformConnectionState.CONNECTING)
        return try {
            val tokenData = signManager.getToken(
                config.appId, config.appSecret, config.apiDomain, config.routeEnv
            )
            if (!dial(tokenData)) return false
            connected(cancelExisting = false)
            LOG.info("Yuanbao connected. connectId=$connectId botId=${getBotId()}")
            true
        } catch (e: Exception) {
            LOG.warning("Yuanbao connect() failed: ${e.message}")
            cleanupSocket()
            false
        }
    }

    private fun connected(cancelExisting: Boolean) {
        reconnectAttempts = 0
        isConnected = true
        onStateChange(PlatformConnectionState.CONNECTED)
        startLoops(cancelExisting)
    }

    private fun startLoops(cancelExisting: Boolean) {
        if (cancelExisting) heartbeatJob?.cancel()
        heartbeatJob = scope.launch { heartbeatLoop() }
    }

    /** Background tasks band, pending futures fail, WS band — asal `close()`. */
    suspend fun close() {
        isRunning = false
        heartbeatJob?.cancel()
        heartbeatJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        val discExc = RuntimeException("YuanbaoAdapter disconnected")
        for ((_, fut) in pendingAcks) {
            if (!fut.isCompleted) fut.completeExceptionally(discExc)
        }
        pendingAcks.clear()
        pendingPong?.let { if (!it.isCompleted) it.completeExceptionally(discExc) }
        pendingPong = null
        signManager.clear()
        for ((_, job) in inboundTimers) job.cancel()
        inboundTimers.clear()
        inboundBuffer.clear()
        cleanupSocket()
        isConnected = false
        onStateChange(PlatformConnectionState.DISCONNECTED)
    }

    private fun cleanupSocket() {
        val ws = socket
        socket = null
        if (ws != null) {
            try {
                ws.close(1000, "cleanup")
            } catch (e: Exception) {
                // band karte waqt galti — ignore (asal `wait_for(ws.close())` jaisa cap)
            }
        }
    }

    /**
     * Dial + AUTH_BIND — asal `_dial` + `_authenticate`. BIND_ACK me
     * connectId hona lazmi hai, warna fail.
     */
    private suspend fun dial(tokenData: YuanbaoSignToken): Boolean {
        val botId = tokenData.botId
        if (botId.isNotEmpty()) setBotId(botId)
        val request = Request.Builder().url(config.wsUrl).build()
        val authDeferred = CompletableDeferred<Boolean>()
        val listener = YuanbaoSocketListener(authDeferred)
        val ws = withTimeoutOrNull(YUANBAO_CONNECT_TIMEOUT_MS) {
            httpClient.newWebSocket(request, listener)
            // Listener ke onOpen ka intezaar — authDeferred usi se complete hota hai.
            // (newWebSocket turant lautta hai; open hone tak ruko.)
            authDeferred.await()
        } ?: return false
        if (!ws) {
            cleanupSocket()
            return false
        }
        socket = listener.socket
        return true
    }

    private inner class YuanbaoSocketListener(
        private val authDeferred: CompletableDeferred<Boolean>
    ) : WebSocketListener() {
        @Volatile var socket: WebSocket? = null
        @Volatile private var authDone = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            scope.launch {
                try {
                    val uid = getBotId().orEmpty()
                    val tokenData = signManager.getToken(
                        config.appId, config.appSecret, config.apiDomain, config.routeEnv
                    )
                    val msgId = UUID.randomUUID().toString()
                    val bind = yuanbaoEncodeAuthBind(
                        bizId = "ybBot",
                        uid = uid,
                        source = tokenData.source.ifEmpty { "bot" },
                        token = tokenData.token,
                        msgId = msgId,
                        appVersion = YUANBAO_APP_VERSION,
                        operationSystem = "android",
                        botVersion = YUANBAO_APP_VERSION,
                        routeEnv = config.routeEnv
                    )
                    // Waiter pehle set karo — tez server ka BIND_ACK send ke
                    // turant baad aa sakta hai (asal `_authenticate` loop jaisa, race nahi).
                    val ackDeferred = CompletableDeferred<String?>()
                    bindAckWaiter = ackDeferred
                    webSocket.send(ByteString.of(*bind))
                    LOG.fine("Yuanbao AUTH_BIND sent (msg_id=$msgId uid=$uid)")
                    val ack = withTimeoutOrNull(YUANBAO_AUTH_TIMEOUT_MS) {
                        ackDeferred.await()
                    }
                    bindAckWaiter = null
                    if (ack == null) {
                        LOG.warning("Yuanbao AUTH_BIND timeout waiting for BIND_ACK")
                        authDone = true
                        authDeferred.complete(false)
                        return@launch
                    }
                    connectId = ack
                    authDone = true
                    authDeferred.complete(true)
                } catch (e: Exception) {
                    LOG.warning("Yuanbao AUTH_BIND error: ${e.message}")
                    if (!authDeferred.isCompleted) authDeferred.complete(false)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            scope.launch { handleFrame(bytes.toByteArray()) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // Text frame — asal sirf bytes leta hai; ignore karo.
            LOG.fine("Yuanbao ignoring text frame (${text.length} chars)")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            LOG.warning("Yuanbao WebSocket closed: code=$code reason=$reason")
            socket = null
            isConnected = false
            if (!authDeferred.isCompleted) authDeferred.complete(false)
            if (code in YUANBAO_NO_RECONNECT_CLOSE_CODES) {
                LOG.severe("Yuanbao close code $code is non-recoverable, NOT reconnecting")
                onStateChange(PlatformConnectionState.FATAL)
            } else if (isRunning) {
                scheduleReconnect()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            LOG.warning("Yuanbao WebSocket failure: ${t.message}")
            socket = null
            isConnected = false
            if (!authDeferred.isCompleted) authDeferred.complete(false)
            if (isRunning) scheduleReconnect()
        }
    }

    /** BIND_ACK waiter — listener se set hota hai, frame handler complete karta hai. */
    @Volatile private var bindAckWaiter: CompletableDeferred<String?>? = null

    private fun popPending(msgId: String): CompletableDeferred<Any>? {
        if (msgId.isEmpty()) return null
        val fut = pendingAcks.remove(msgId) ?: return null
        return if (fut.isCompleted) null else fut
    }

    /** Frame dispatch — asal `_handle_frame`. */
    private suspend fun handleFrame(raw: ByteArray) {
        val msg = try {
            yuanbaoDecodeConnMsg(raw)
        } catch (e: Exception) {
            LOG.fine("Yuanbao failed to decode frame: ${e.message}")
            return
        }
        val head = msg.head
        val cmdType = head.cmdType
        val cmd = head.cmd
        val msgId = head.msgId
        val data = msg.data
        if (cmdType == YuanbaoCmdType.RESPONSE) {
            when {
                cmd == "ping" -> {
                    val pong = pendingPong?.takeIf { !it.isCompleted } ?: popPending(msgId)
                    pong?.complete(true)
                }
                cmd == "send_group_heartbeat" || cmd == "send_private_heartbeat" -> {
                    LOG.fine("Yuanbao heartbeat ACK: cmd=$cmd msg_id=$msgId")
                }
                msgId.isNotEmpty() && pendingAcks.containsKey(msgId) -> {
                    popPending(msgId)?.complete(YuanbaoBizResponse(head, data))
                }
                cmd == "auth-bind" -> {
                    // BIND_ACK — connectId nikalo (listener ka waiter).
                    val cid = yuanbaoExtractConnectId(msg)
                    if (cid == null) {
                        LOG.severe("Yuanbao BIND_ACK missing connectId")
                        bindAckWaiter?.complete(null)
                    } else {
                        bindAckWaiter?.complete(cid)
                    }
                    bindAckWaiter = null
                }
                else -> LOG.fine("Yuanbao unmatched Response: cmd=$cmd msg_id=$msgId")
            }
            return
        }
        if (cmdType == YuanbaoCmdType.PUSH) {
            if (head.needAck) {
                try {
                    socket?.send(ByteString.of(*yuanbaoEncodePushAck(head)))
                } catch (e: Exception) {
                    LOG.fine("Yuanbao failed to send PushAck: ${e.message}")
                }
            }
            if (msgId.isNotEmpty() && pendingAcks.containsKey(msgId)) {
                popPending(msgId)?.complete(
                    if (data.isNotEmpty()) yuanbaoDecodeInboundPush(data) ?: mapOf("head" to head) else mapOf("head" to head)
                )
                return
            }
            if (data.isNotEmpty()) pushToInbound(data)
            return
        }
        LOG.fine("Yuanbao ignoring frame: cmd_type=$cmdType cmd=$cmd msg_id=$msgId")
    }

    /** Debounce key — asal `_extract_sender_key` (`from_account:group_code`). */
    private fun extractSenderKey(rawData: ByteArray): String {
        try {
            val json = PlatformJson.parseToJsonElement(String(rawData, Charsets.UTF_8))
            if (json is kotlinx.serialization.json.JsonObject) {
                val (from, group) = yuanbaoJsonSenderFields(json)
                if (from.isNotEmpty()) return "$from:$group"
            }
        } catch (e: Exception) {
            // JSON nahi — protobuf try karo
        }
        try {
            val push = yuanbaoDecodeInboundPush(rawData)
            if (push != null) return "${push.fromAccount}:${push.groupCode}"
        } catch (e: Exception) {
            // ignore
        }
        return "__unknown_${System.identityHashCode(rawData)}"
    }

    /** Debounced dispatch — asal `_push_to_inbound` + `_flush_inbound_buffer`. */
    private fun pushToInbound(rawData: ByteArray) {
        val key = extractSenderKey(rawData)
        inboundTimers.remove(key)?.cancel()
        inboundBuffer.getOrPut(key) { mutableListOf() }.add(rawData)
        inboundTimers[key] = scope.launch {
            delay(YUANBAO_DEBOUNCE_WINDOW_MS)
            inboundTimers.remove(key)
            val frames = inboundBuffer.remove(key) ?: return@launch
            if (frames.isEmpty()) return@launch
            for (frame in frames) onInboundPush(frame)
        }
    }

    /** Heartbeat loop — asal `_heartbeat_loop` (30s PING, 2 miss par reconnect). */
    private suspend fun heartbeatLoop() {
        try {
            while (isRunning) {
                delay(YUANBAO_HEARTBEAT_INTERVAL_MS)
                val ws = socket ?: continue
                try {
                    val msgId = UUID.randomUUID().toString()
                    val pongFuture = CompletableDeferred<Any>()
                    pendingPong = pongFuture
                    pendingAcks[msgId] = pongFuture
                    ws.send(ByteString.of(*yuanbaoEncodePing(msgId)))
                    val ok = withTimeoutOrNull(YUANBAO_PONG_TIMEOUT_MS) { pongFuture.await() } == true
                    if (ok) {
                        consecutiveHbTimeouts = 0
                    } else {
                        pendingAcks.remove(msgId)
                        consecutiveHbTimeouts++
                        LOG.warning("Yuanbao PONG timeout ($consecutiveHbTimeouts/$YUANBAO_HEARTBEAT_TIMEOUT_THRESHOLD)")
                        if (consecutiveHbTimeouts >= YUANBAO_HEARTBEAT_TIMEOUT_THRESHOLD) {
                            LOG.warning("Yuanbao heartbeat threshold exceeded, triggering reconnect")
                            scheduleReconnect()
                            return
                        }
                    }
                } catch (e: Exception) {
                    LOG.fine("Yuanbao heartbeat send failed: ${e.message}")
                } finally {
                    pendingPong = null
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        }
    }

    /**
     * Business request bhejo aur jawab ka intezaar karo — asal `send_biz_request`.
     * `req_id` ke liye future register hota hai; frame handler use complete karta hai.
     */
    suspend fun sendBizRequest(encodedConnMsg: ByteArray, reqId: String, timeoutMs: Long = YUANBAO_DEFAULT_SEND_TIMEOUT_MS): YuanbaoBizResponse {
        val ws = socket ?: throw RuntimeException("Not connected")
        val future = CompletableDeferred<Any>()
        pendingAcks[reqId] = future
        try {
            ws.send(ByteString.of(*encodedConnMsg))
            val result = withTimeoutOrNull(timeoutMs) { future.await() }
                ?: throw java.util.concurrent.TimeoutException("Request timeout after ${timeoutMs / 1000}s")
            return result as YuanbaoBizResponse
        } finally {
            pendingAcks.remove(reqId)
        }
    }

    /** Socket par seedhe bytes bhejo (heartbeat jaisi fire-and-forget cheezein). */
    fun sendRaw(bytes: ByteArray): Boolean {
        val ws = socket ?: return false
        return try {
            ws.send(ByteString.of(*bytes))
        } catch (e: Exception) {
            false
        }
    }

    /** Reconnect schedule karo — asal `schedule_reconnect`. */
    fun scheduleReconnect() {
        if (isRunning && !reconnecting && reconnectJob?.isActive != true) {
            reconnectJob = scope.launch { reconnectWithBackoff() }
        }
    }

    private suspend fun reconnectWithBackoff(): Boolean {
        if (reconnecting) return false
        reconnecting = true
        try {
            return doReconnect()
        } finally {
            reconnecting = false
        }
    }

    /** Reconnect loop — asal `_do_reconnect` (backoff 1s, 2s, 4s… cap 60s, max 100). */
    private suspend fun doReconnect(): Boolean {
        for (attempt in 0 until YUANBAO_MAX_RECONNECT_ATTEMPTS) {
            reconnectAttempts = attempt + 1
            val wait = minOf(1L shl attempt.coerceAtMost(6), 60L)
            LOG.info("Yuanbao reconnect attempt ${attempt + 1}/$YUANBAO_MAX_RECONNECT_ATTEMPTS in ${wait}s")
            delay(wait * 1000)
            cleanupSocket()
            try {
                val tokenData = signManager.forceRefresh(
                    config.appId, config.appSecret, config.apiDomain, config.routeEnv
                )
                if (!dial(tokenData)) {
                    LOG.warning("Yuanbao re-auth failed on attempt ${attempt + 1}")
                    continue
                }
                consecutiveHbTimeouts = 0
                connected(cancelExisting = true)
                LOG.info("Yuanbao reconnected on attempt ${attempt + 1}. connectId=$connectId")
                return true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warning("Yuanbao reconnect attempt ${attempt + 1} failed: ${e.message}")
            }
        }
        LOG.severe("Yuanbao giving up after $YUANBAO_MAX_RECONNECT_ATTEMPTS reconnect attempts")
        isConnected = false
        onStateChange(PlatformConnectionState.DISCONNECTED)
        return false
    }
}
