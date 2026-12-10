package com.hermes.agent.plugins.platforms.signal

import android.util.Log
import com.hermes.agent.tools.AdapterMediaMethod
import com.hermes.agent.tools.AdapterSendResult
import com.hermes.agent.tools.MessagingAdapter
import com.hermes.agent.tools.OkHttpSendMessageHttp
import com.hermes.agent.tools.sendSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * Signal plugin adapter — asal `gateway/platforms/signal.py` ka
 * halka plugin roop, jo maujooda MessagingAdapter contract par
 * chalta hai. Poora gateway roop (envelope parser, attachments
 * fetch, reactions, typing) `gateway/platforms/signal/` wale
 * SignalAdapter me hai; yeh roop unhi taaron par chalta hai:
 *
 * - Outbound: signal-cli JSON-RPC `send` — wahi asal sender jo
 *   send_message tool istemal karta hai (tools wala sendSignal:
 *   batches + rate-limit scheduler). Nakli kamyabi kabhi nahi —
 *   daemon jawaab de tabhi success.
 * - Inbound: daemon ke SSE stream (`GET /api/v1/events`) se
 *   envelope padh kar onMessage ko dena; jawab wapas send se.
 *   Attachments yahan download NAHI hote (gateway roop karta
 *   hai) — event me sirf text jata hai.
 * - Reactions: is contract me target author/timestamp nahi
 *   aata, isliye saaf mana — gateway roop ke paas woh sandarbh
 *   hota hai aur wahi reaction bhejta hai.
 *
 * Daemon Android par nahi chalta — signal-cli kisi doosre host
 * par chalta hai aur config.httpUrl usi ka pata hai. Account ya
 * URL na ho toh adapter band rehta hai (connect false deta hai).
 */
data class SignalInboundEvent(
    val text: String,
    /** DM me sender ka number/UUID; group me `group:` + groupId (sendSignal ka roop). */
    val chatId: String,
    val userId: String,
    val userName: String?,
    /** Envelope timestamp (ms) string roop me. */
    val messageId: String?,
    val timestampMillis: Long = 0
) {
    /** Session id — asal routing: `signal:` + chatId. */
    val sessionId: String get() = "signal:$chatId"
}

class SignalAdapter(
    private val config: SignalAdapterConfig,
    private val onMessage: suspend (SignalInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) : MessagingAdapter {

    private val http: OkHttpClient = httpClient ?: OkHttpClient()
    private val rpcHttp = OkHttpSendMessageHttp()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sseJob: Job? = null

    @Volatile
    var running: Boolean = false
        private set

    val isConnected: Boolean get() = running

    private val baseUrl: String get() = config.httpUrl.trimEnd('/')

    /** sendSignal ke liye extra — asal standalone sender wahi keys padhta hai. */
    private val rpcExtra: Map<String, Any?>
        get() = mapOf("http_url" to config.httpUrl, "account" to config.account)

    // --- MessagingAdapter ---------------------------------------------------

    override suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>?): AdapterSendResult =
        sendViaRpc(chatId, content, emptyList())

    override fun supportsMedia(method: AdapterMediaMethod): Boolean = true

    override suspend fun sendImageFile(
        chatId: String, imagePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = sendViaRpc(chatId, caption.orEmpty(), listOf(imagePath to false))

    override suspend fun sendVideo(
        chatId: String, videoPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = sendViaRpc(chatId, caption.orEmpty(), listOf(videoPath to false))

    override suspend fun sendVoice(
        chatId: String, audioPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = sendViaRpc(chatId, caption.orEmpty(), listOf(audioPath to true))

    override suspend fun sendDocument(
        chatId: String, filePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?
    ): AdapterSendResult = sendViaRpc(chatId, caption.orEmpty(), listOf(filePath to false))

    override suspend fun addReaction(chatId: String, messageId: String?, emoji: String): AdapterSendResult =
        AdapterSendResult(
            false,
            error = "Signal reactions need the target author + timestamp, which this contract does not carry; the gateway Signal adapter handles reactions"
        )

    override suspend fun removeReaction(chatId: String, messageId: String?): AdapterSendResult =
        AdapterSendResult(
            false,
            error = "Signal reactions need the target author + timestamp, which this contract does not carry; the gateway Signal adapter handles reactions"
        )

    /** Asal JSON-RPC sender se bhejo aur uske natije ko contract roop do. */
    private suspend fun sendViaRpc(
        chatId: String,
        content: String,
        mediaFiles: List<Pair<String, Boolean>>
    ): AdapterSendResult {
        if (config.account.isBlank()) {
            return AdapterSendResult(false, error = "Signal account not configured")
        }
        val result = try {
            sendSignal(rpcHttp, rpcExtra, chatId, content, mediaFiles)
        } catch (e: Exception) {
            return AdapterSendResult(false, error = "Signal send failed: ${e.message}")
        }
        return if (result["success"] == true) {
            AdapterSendResult(true, messageId = result["message_id"] as? String)
        } else {
            AdapterSendResult(false, error = result["error"]?.toString() ?: "Signal send failed")
        }
    }

    // --- Connection -----------------------------------------------------------

    /**
     * Daemon health check (`GET /api/v1/check`) ke baad SSE loop
     * shuru. URL/account khaali ya daemon na mile toh false —
     * adapter band rehta hai, nakli connected kabhi nahi.
     */
    suspend fun connect(): Boolean {
        if (running) return true
        if (config.httpUrl.isBlank() || config.account.isBlank()) {
            Log.e("SignalAdapter", "SIGNAL_HTTP_URL and SIGNAL_ACCOUNT are required")
            return false
        }
        val healthy = withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("$baseUrl/api/v1/check").get().build()
                http.newCall(req).execute().use { it.isSuccessful }
            } catch (e: Exception) {
                false
            }
        }
        if (!healthy) {
            Log.e("SignalAdapter", "cannot reach signal-cli at $baseUrl")
            return false
        }
        running = true
        sseJob = scope.launch { runSseLoop() }
        Log.i("SignalAdapter", "Connected to Signal daemon at $baseUrl for account ${config.account}")
        return true
    }

    fun disconnect() {
        running = false
        sseJob?.cancel()
        sseJob = null
        scope.cancel()
        Log.i("SignalAdapter", "Disconnected from Signal")
    }

    /** SSE stream — reconnect backoff ke saath; `data:` line hi envelope JSON hai. */
    private suspend fun runSseLoop() {
        val url = "$baseUrl/api/v1/events?account=" +
            URLEncoder.encode(config.account, Charsets.UTF_8.name())
        while (running) {
            try {
                withContext(Dispatchers.IO) {
                    val req = Request.Builder().url(url).get().build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            Log.w("SignalAdapter", "SSE stream HTTP ${resp.code}")
                            return@withContext
                        }
                        val source = resp.body?.source() ?: return@withContext
                        while (running) {
                            val line = try {
                                source.readUtf8Line()
                            } catch (e: Exception) {
                                null
                            } ?: break
                            val trimmed = line.trim()
                            if (trimmed.startsWith("data:")) {
                                val data = trimmed.removePrefix("data:").trim()
                                if (data.isNotEmpty()) handleEnvelopeJson(data)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (running) Log.w("SignalAdapter", "SSE connection error: ${e.message}")
            }
            if (running) delay(5000)
        }
    }

    /**
     * Envelope se dataMessage nikalo — apne bheje hue (source ==
     * account) aur sync events chhode jate hain; group ka chatId
     * `group:` roop me banta hai (sendSignal wahi pehchanta hai).
     * Samajh na aaye toh event chup-chaap chhod do — nakli dispatch
     * kabhi nahi.
     */
    private suspend fun handleEnvelopeJson(data: String) {
        val envelope = try {
            com.hermes.agent.plugins.platforms.PlatformJson.parseToJsonElement(data) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return
        val inner = envelope["envelope"]?.jsonObject ?: envelope
        if (inner.containsKey("syncMessage")) return
        val dataMessage = inner["dataMessage"]?.jsonObject ?: return
        val source = inner["sourceNumber"]?.jsonPrimitive?.contentOrNull
            ?: inner["sourceUuid"]?.jsonPrimitive?.contentOrNull
            ?: return
        if (source == config.account) return
        val text = dataMessage["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (text.isEmpty()) return
        val groupId = dataMessage["groupInfo"]?.jsonObject
            ?.get("groupId")?.jsonPrimitive?.contentOrNull
        val timestamp = inner["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
        val event = SignalInboundEvent(
            text = text,
            chatId = if (groupId != null) "group:$groupId" else source,
            userId = source,
            userName = inner["sourceName"]?.jsonPrimitive?.contentOrNull,
            messageId = if (timestamp > 0) timestamp.toString() else null,
            timestampMillis = timestamp
        )
        val reply = try {
            onMessage(event)
        } catch (e: Exception) {
            Log.w("SignalAdapter", "onMessage fail: ${e.message}")
            null
        }
        if (!reply.isNullOrEmpty()) {
            send(event.chatId, reply, null)
        }
    }
}
