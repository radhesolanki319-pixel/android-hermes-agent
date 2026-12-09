package com.hermes.agent.plugins.platforms.discord

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

// Discord Gateway websocket — asal discord.py `gateway.py` ka OkHttp
// roop. Android par koi discord.py nahi; gateway protocol hi sach hai:
//
//  - HELLO (op 10) → IDENTIFY (op 2, intents + properties) ya RESUME
//    (op 6, session_id + seq) → DISPATCH (op 0) events.
//  - Heartbeat (op 1) har interval par; ACK (op 11) se latency.
//  - Reconnect (op 7) / Invalid Session (op 9) par dobara jodo.
//  - Voice State Update (op 4) se voice channel join/leave.
//
// Phone par websocket foreground service ke andar rehta hai (Telegram
// polling loop jaisa) — WorkManager long-lived socket ke liye sahi nahi.

/** Gateway op codes — Discord API ke pakke numbers. */
object DiscordGatewayOp {
    const val DISPATCH = 0
    const val HEARTBEAT = 1
    const val IDENTIFY = 2
    const val PRESENCE_UPDATE = 3
    const val VOICE_STATE_UPDATE = 4
    const val RESUME = 6
    const val RECONNECT = 7
    const val INVALID_SESSION = 9
    const val HELLO = 10
    const val HEARTBEAT_ACK = 11
}

/** Gateway health — asal `_read_websocket_health` ka roop. */
data class DiscordGatewayHealth(
    val healthy: Boolean,
    val reason: String,
    val latencyMillis: Long? = null,
    val lastDispatchAgeSeconds: Double? = null,
    val heartbeatAckAgeSeconds: Double? = null
)

/**
 * Discord Gateway client.
 *
 * @param onDispatch har DISPATCH event — `(type, data)`; adapter isse
 *   MESSAGE_CREATE / INTERACTION_CREATE / VOICE_STATE_UPDATE padhta hai.
 * @param onReady READY event — session shuru; adapter slash sync karta hai.
 * @param onResumed RESUMED event — reconnect ke baad.
 * @param onClosed socket band — adapter reconnect karta hai.
 */
class DiscordGateway(
    private val token: String,
    private val intents: Int,
    private val onDispatch: suspend (type: String, data: JsonObject) -> Unit,
    private val onReady: suspend (sessionId: String) -> Unit = {},
    private val onResumed: suspend () -> Unit = {},
    private val onClosed: suspend (reason: String) -> Unit = {},
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultDiscordHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var socket: WebSocket? = null
    private var heartbeatJob: Job? = null

    @Volatile var sessionId: String? = null
        private set
    @Volatile var sequence: Long? = null
        private set
    @Volatile var resumeGatewayUrl: String? = null
        private set
    @Volatile var connected: Boolean = false
        private set

    private var heartbeatIntervalMillis: Long = 41_250L
    private var lastHeartbeatSentMillis: Long = 0
    private var lastHeartbeatAckMillis: Long = 0
    private var lastDispatchMonotonicNanos: Long? = null
    private var lastLatencyMillis: Long? = null

    /** Asal `_read_websocket_health` — WS zinda hai ya nahi. */
    fun readHealth(
        heartbeatAckMaxAgeSeconds: Double = DISCORD_HEARTBEAT_ACK_MAX_AGE_SECONDS,
        maxLatencySeconds: Double = DISCORD_MAX_LATENCY_SECONDS,
        eventMaxSilenceSeconds: Double = DISCORD_EVENT_MAX_SILENCE_SECONDS
    ): DiscordGatewayHealth {
        if (!connected || socket == null) {
            return DiscordGatewayHealth(false, "gateway socket band hai")
        }
        val now = System.currentTimeMillis()
        val ackAge = if (lastHeartbeatAckMillis > 0) (now - lastHeartbeatAckMillis) / 1000.0 else null
        if (ackAge != null && ackAge > heartbeatAckMaxAgeSeconds) {
            return DiscordGatewayHealth(false, "heartbeat ACK purana hai (${ackAge.toInt()}s)", lastLatencyMillis, null, ackAge)
        }
        val latency = lastLatencyMillis
        if (latency != null && latency / 1000.0 > maxLatencySeconds) {
            return DiscordGatewayHealth(false, "latency zyada hai (${latency}ms)", latency, null, ackAge)
        }
        val dispatchAge = lastDispatchMonotonicNanos?.let {
            (System.nanoTime() - it) / 1_000_000_000.0
        }
        if (eventMaxSilenceSeconds > 0 && dispatchAge != null && dispatchAge > eventMaxSilenceSeconds) {
            return DiscordGatewayHealth(false, "koi DISPATCH event nahi (${dispatchAge.toInt()}s)", latency, dispatchAge, ackAge)
        }
        return DiscordGatewayHealth(true, "ok", latency, dispatchAge, ackAge)
    }

    /** Gateway jodo — pehli baar IDENTIFY, phir RESUME (session ho toh). */
    fun connect() {
        disconnectSocketOnly()
        val request = Request.Builder()
            .url(resumeGatewayUrl ?: DISCORD_GATEWAY_URL)
            .build()
        socket = http.newWebSocket(request, GatewayListener())
    }

    /** Socket band karo — scope zinda rehta hai (dobara jodne ke liye). */
    fun disconnect() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        socket?.close(1000, "disconnect")
        socket = null
        connected = false
    }

    private fun disconnectSocketOnly() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        socket?.close(1000, "reconnect")
        socket = null
        connected = false
    }

    /** Poora scope band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    /** Voice State Update (op 4) — voice channel join/leave. */
    fun sendVoiceStateUpdate(guildId: String, channelId: String?, selfMute: Boolean = false, selfDeaf: Boolean = false): Boolean {
        val socket = socket ?: return false
        val payload = buildJsonObject {
            put("op", DiscordGatewayOp.VOICE_STATE_UPDATE)
            put("d", buildJsonObject {
                put("guild_id", guildId)
                if (channelId != null) put("channel_id", channelId) else put("channel_id", JsonNull)
                put("self_mute", selfMute)
                put("self_deaf", selfDeaf)
            })
        }
        return socket.send(DiscordJson.encodeToString(JsonObject.serializer(), payload))
    }

    /** Presence Update (op 3) — status dikhao (optional). */
    fun sendPresence(status: String = "online", activityName: String? = null): Boolean {
        val socket = socket ?: return false
        val payload = buildJsonObject {
            put("op", DiscordGatewayOp.PRESENCE_UPDATE)
            put("d", buildJsonObject {
                put("since", 0)
                put("activities", buildJsonObject {
                    if (activityName != null) {
                        put("name", activityName)
                        put("type", 0)
                    }
                })
                put("status", status)
                put("afk", false)
            })
        }
        return socket.send(DiscordJson.encodeToString(JsonObject.serializer(), payload))
    }

    private fun sendHeartbeat() {
        val socket = socket ?: return
        lastHeartbeatSentMillis = System.currentTimeMillis()
        val payload = buildJsonObject {
            put("op", DiscordGatewayOp.HEARTBEAT)
            val seq = sequence
            if (seq != null) put("d", seq) else put("d", JsonNull)
        }
        socket.send(DiscordJson.encodeToString(JsonObject.serializer(), payload))
    }

    private fun sendIdentify() {
        val socket = socket ?: return
        val payload = buildJsonObject {
            put("op", DiscordGatewayOp.IDENTIFY)
            put("d", buildJsonObject {
                put("token", token)
                put("intents", intents)
                put("properties", buildJsonObject {
                    put("\$os", "android")
                    put("\$browser", "hermes-agent")
                    put("\$device", "hermes-agent")
                })
            })
        }
        socket.send(DiscordJson.encodeToString(JsonObject.serializer(), payload))
    }

    private fun sendResume() {
        val socket = socket ?: return
        val session = sessionId ?: return
        val payload = buildJsonObject {
            put("op", DiscordGatewayOp.RESUME)
            put("d", buildJsonObject {
                put("token", token)
                put("session_id", session)
                val seq = sequence
                if (seq != null) put("seq", seq) else put("seq", 0)
            })
        }
        socket.send(DiscordJson.encodeToString(JsonObject.serializer(), payload))
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            sendHeartbeat()
            while (true) {
                delay(heartbeatIntervalMillis)
                sendHeartbeat()
            }
        }
    }

    private inner class GatewayListener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            connected = true
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val root = runCatching { DiscordJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
            val op = root["op"]?.jsonPrimitive?.intOrNull ?: return
            val data = root["d"] as? JsonObject
            val seq = root["s"]?.jsonPrimitive?.longOrNull
            if (seq != null) sequence = seq
            when (op) {
                DiscordGatewayOp.HELLO -> {
                    heartbeatIntervalMillis = data?.get("heartbeat_interval")?.jsonPrimitive?.longOrNull
                        ?: 41_250L
                    if (sessionId != null && sequence != null) sendResume() else sendIdentify()
                    startHeartbeatLoop()
                }
                DiscordGatewayOp.HEARTBEAT_ACK -> {
                    val now = System.currentTimeMillis()
                    if (lastHeartbeatSentMillis > 0) lastLatencyMillis = now - lastHeartbeatSentMillis
                    lastHeartbeatAckMillis = now
                }
                DiscordGatewayOp.DISPATCH -> {
                    lastDispatchMonotonicNanos = System.nanoTime()
                    val type = root["t"]?.jsonPrimitive?.contentOrNull ?: return
                    val payload = data ?: return
                    scope.launch {
                        try {
                            when (type) {
                                "READY" -> {
                                    sessionId = payload["session_id"]?.jsonPrimitive?.contentOrNull
                                    resumeGatewayUrl = payload["resume_gateway_url"]?.jsonPrimitive?.contentOrNull
                                    onReady(sessionId ?: "")
                                }
                                "RESUMED" -> onResumed()
                            }
                            onDispatch(type, payload)
                        } catch (e: Exception) {
                            Log.w(TAG, "Dispatch handle galti ($type): ${e.message}")
                        }
                    }
                }
                DiscordGatewayOp.RECONNECT -> {
                    Log.w(TAG, "Gateway ne RECONNECT manga — dobara jod rahe hain")
                    scope.launch {
                        delay(1000)
                        connect()
                    }
                }
                DiscordGatewayOp.INVALID_SESSION -> {
                    val resumable = data?.get("d")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                        ?: root["d"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                    if (!resumable) {
                        sessionId = null
                        sequence = null
                    }
                    scope.launch {
                        delay(1000)
                        connect()
                    }
                }
                DiscordGatewayOp.HEARTBEAT -> sendHeartbeat()
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            heartbeatJob?.cancel()
            heartbeatJob = null
            scope.launch { onClosed("gateway band ($code): $reason") }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            connected = false
            heartbeatJob?.cancel()
            heartbeatJob = null
            Log.w(TAG, "Gateway socket fail: ${t.message}")
            scope.launch { onClosed("gateway fail: ${t.message ?: t.javaClass.simpleName}") }
        }
    }

    companion object {
        private const val TAG = "DiscordGateway"
    }
}
