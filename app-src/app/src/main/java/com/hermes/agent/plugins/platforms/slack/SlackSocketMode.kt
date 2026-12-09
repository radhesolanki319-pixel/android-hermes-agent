package com.hermes.agent.plugins.platforms.slack

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

// Slack Socket Mode — asal slack-bolt `AsyncSocketModeHandler` ka
// OkHttp websocket roop. Android par koi slack-bolt nahi; protocol
// hi sach hai:
//
//  - Connect: `wss://wss-primary.slack.com/link` (app token xapp-)
//  - Slack `hello` bhejta hai; har envelope ka `envelope_id` ack
//    karna zaroori hai (na karo toh Slack 3s baad retry karta hai).
//  - Envelope types: `events_api` (message/app_mention/...),
//    `slash_commands`, `interactive` (block_actions / shortcuts).
//  - Watchdog: Slack idle socket par ping bhejta hai; 4 interval
//    (60s) bina ping = wedged transport → reconnect.
//  - Phone par websocket foreground service ke andar rehta hai
//    (Discord sibling jaisa) — WorkManager long-lived socket ke
//    liye sahi nahi.

/** Socket Mode envelope kinds — asal bolt dispatch. */
enum class SlackEnvelopeKind { EVENTS_API, SLASH_COMMANDS, INTERACTIVE, HELLO, DISCONNECT, UNKNOWN }

/** Ek Socket Mode envelope ka parsed roop. */
data class SlackSocketEnvelopeParsed(
    val envelopeId: String?,
    val kind: SlackEnvelopeKind,
    val payload: JsonObject?,
    val retryAttempt: Int?,
    val retryReason: String?
)

/** Envelope type string se kind banao. */
fun slackEnvelopeKind(type: String): SlackEnvelopeKind = when (type) {
    "events_api" -> SlackEnvelopeKind.EVENTS_API
    "slash_commands" -> SlackEnvelopeKind.SLASH_COMMANDS
    "interactive" -> SlackEnvelopeKind.INTERACTIVE
    "hello" -> SlackEnvelopeKind.HELLO
    "disconnect" -> SlackEnvelopeKind.DISCONNECT
    else -> SlackEnvelopeKind.UNKNOWN
}

/** Socket Mode haal — asal handler task state. */
enum class SlackSocketState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED }

/**
 * Socket Mode client.
 *
 * @param appToken xapp- token (Socket Mode, scope connections:write).
 * @param onEnvelope parsed envelope → adapter (ack pehle, phir dispatch).
 * @param onConnected hello milne par; @param onDisconnected band hone par.
 * @param onPingFailed watchdog ne wedged mana — adapter reconnect kare.
 */
class SlackSocketModeClient(
    private val appToken: String,
    private val onEnvelope: suspend (SlackSocketEnvelopeParsed) -> Unit,
    private val onConnected: () -> Unit = {},
    private val onDisconnected: (String) -> Unit = {},
    private val onPingFailed: () -> Unit = {},
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultSlackHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: WebSocket? = null
    private var watchdogJob: Job? = null

    @Volatile var state: SlackSocketState = SlackSocketState.DISCONNECTED
        private set
    @Volatile var lastPingAtMillis: Long = 0L
        private set
    @Volatile var connectedAtMillis: Long = 0L
        private set

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            state = SlackSocketState.CONNECTED
            connectedAtMillis = System.currentTimeMillis()
            lastPingAtMillis = connectedAtMillis
            ensureWatchdog()
            onConnected()
            Log.i(TAG, "[Slack] Socket Mode connected")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            scope.launch {
                try {
                    handleText(text)
                } catch (e: Exception) {
                    Log.w(TAG, "[Slack] Socket Mode message handle galti: ${e.message}")
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Log.i(TAG, "[Slack] Socket Mode closing: $code $reason")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            state = SlackSocketState.DISCONNECTED
            cancelWatchdog()
            onDisconnected("closed $code $reason")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            state = SlackSocketState.DISCONNECTED
            cancelWatchdog()
            Log.w(TAG, "[Slack] Socket Mode failure: ${t.message}")
            onDisconnected(t.message ?: "socket failure")
        }
    }

    /** Asal `_start_socket_mode_handler` — websocket kholo. */
    fun connect() {
        if (state == SlackSocketState.CONNECTED || state == SlackSocketState.CONNECTING) return
        state = SlackSocketState.CONNECTING
        val request = Request.Builder()
            .url(SLACK_SOCKET_MODE_URL)
            .header("Authorization", "Bearer $appToken")
            .header("User-Agent", "HermesAgent-Android")
            .build()
        socket = http.newWebSocket(request, listener)
    }

    /** Asal `_stop_socket_mode_handler` — socket band karo (3s cap asal jaisa). */
    fun disconnect() {
        cancelWatchdog()
        try {
            socket?.close(1000, "disconnect")
        } catch (e: Exception) {
            Log.w(TAG, "[Slack] Socket close galti: ${e.message}")
        }
        socket = null
        state = SlackSocketState.DISCONNECTED
        scope.cancel()
    }

    /** Envelope ack — asal bolt `ack()`; 3s ke andar bhejo warna retry. */
    fun ack(envelopeId: String, payload: JsonObject? = null) {
        val socket = socket ?: return
        val body = buildString {
            append("{\"envelope_id\":\"$envelopeId\"")
            if (payload != null) {
                append(",\"payload\":")
                append(SlackJson.encodeToString(JsonObject.serializer(), payload))
            }
            append("}")
        }
        socket.send(body)
    }

    /** Interactive ack with response payload (button click ka jawaab). */
    fun ackWithPayload(envelopeId: String, payload: JsonObject) {
        ack(envelopeId, payload)
    }

    private suspend fun handleText(text: String) {
        val root = runCatching { SlackJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: return
        val type = root["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val envelopeId = root["envelope_id"]?.jsonPrimitive?.contentOrNull
        val kind = slackEnvelopeKind(type)
        when (kind) {
            SlackEnvelopeKind.HELLO -> {
                lastPingAtMillis = System.currentTimeMillis()
                Log.i(TAG, "[Slack] Socket Mode hello")
            }
            SlackEnvelopeKind.DISCONNECT -> {
                val reason = root["payload"]?.jsonObject?.get("reason")
                    ?.jsonPrimitive?.contentOrNull ?: "disconnect"
                Log.i(TAG, "[Slack] Socket Mode disconnect: $reason")
                onDisconnected(reason)
            }
            SlackEnvelopeKind.UNKNOWN -> {
                // Asal catch-all ack: unknown envelope bhi ack karo taaki
                // Slack failure rate na badhe (95%/60-min auto-disable).
                if (envelopeId != null) ack(envelopeId)
                Log.d(TAG, "[Slack] Unknown envelope type=$type (acked)")
            }
            else -> {
                // Ack pehle (3s window), phir dispatch — asal bolt jaisa.
                if (envelopeId != null) ack(envelopeId)
                val parsed = SlackSocketEnvelopeParsed(
                    envelopeId = envelopeId,
                    kind = kind,
                    payload = root["payload"]?.jsonObject,
                    retryAttempt = root["retry_attempt"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                    retryReason = root["retry_reason"]?.jsonPrimitive?.contentOrNull
                )
                onEnvelope(parsed)
            }
        }
    }

    /**
     * Asal `_socket_watchdog_loop` — har 15s check: pehle ping ke liye
     * 60s grace; uske baad 4 interval (60s) bina ping = wedged.
     */
    private fun ensureWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (true) {
                delay((SLACK_SOCKET_WATCHDOG_INTERVAL_SECONDS * 1000).toLong())
                val now = System.currentTimeMillis()
                val sinceConnect = now - connectedAtMillis
                if (sinceConnect < SLACK_SOCKET_FIRST_PING_GRACE_SECONDS * 1000L) continue
                val silenceMs = now - lastPingAtMillis
                val staleMs = SLACK_SOCKET_WATCHDOG_INTERVAL_SECONDS * 1000L *
                    SLACK_SOCKET_PING_STALE_FACTOR
                if (silenceMs > staleMs) {
                    Log.w(TAG, "[Slack] Socket watchdog: ${silenceMs / 1000}s bina ping — wedged")
                    state = SlackSocketState.DEGRADED
                    onPingFailed()
                    break
                }
            }
        }
    }

    private fun cancelWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    /** Slack ping aaya — watchdog timer reset (hello/ping frame se). */
    fun notePing() {
        lastPingAtMillis = System.currentTimeMillis()
    }

    companion object {
        private const val TAG = "SlackSocketMode"
    }
}
