package com.hermes.agent.gateway.platforms.signal

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.tools.utf16Len
import kotlinx.coroutines.CancellationException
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

// Signal adapter — asal `gateway/platforms/signal.py`
// (`SignalAdapter`, 983 lines) ka Android roop.
//
// Transport (asal jaisa hi): signal-cli HTTP daemon
// (`signal-cli daemon --http 127.0.0.1:8080`) — inbound SSE,
// outbound JSON-RPC 2.0. Android form: signal-cli binary phone
// par NAHI chal sakta, isliye daemon kisi doosre host (PC/server,
// hamesha on) par chalta hai; yeh adapter usse HTTP client ki
// tarah judta hai (`config.httpUrl` us host ka URL hai).
//
// Attachment wali seema (seedhi baat): `send` RPC me attachments
// daemon host par maujood file paths hote hain. Phone ki local
// file ka path daemon ko nahi dikhta — isliye `sendImage` /
// `sendMultipleImages` / `sendDocument` waghera me di gayi file
// daemon host par readable honi chahiye, warna daemon "file not
// found" dega. Asal me Hermes aur signal-cli ek hi host par
// chalte the, isliye yeh farak nahi padta tha. Phone-local media
// ko daemon tak pahunchane ka koi raasta asal me nahi hai (koi
// base64 upload param nahi) — isliye yahan koi naya form invent
// nahi kiya gaya; path jaisa hai waisa hi bheja jata hai.
// Inbound attachments ulta raasta hai: `getAttachment` base64
// deta hai, woh phone par cache hota hai — woh poora chalta hai.
//
// Jo cheezein yahan NAHI hain (jaankar chhodi gayi):
//  - AAC→M4A remux — asal ffmpeg se karta hai; Android par ffmpeg
//    nahi hai, raw `.aac` hi cache hota hai.
//  - Audio-container sniffer (`tools/audio_container.py`) — poora
//    port nahi; magic-byte wala chhota andaza
//    `guessSignalExtension` me hai.
//  - Per-phone scoped lock (`_acquire_platform_lock`) — native
//    repo me uska koi helper nahi hai; do profile ek hi account
//    se jodenge toh daemon dono ko events dega (pending wiring).
//  - Base `_keep_typing` 2s loop — native me typing ek baar
//    dispatch ke shuru me bheji jati hai, har 2s nahi.
//  - Plugin-registered native handlers (`_wire_plugin_handlers`)
//    — native me uska registry nahi hai.
//  - `send()` me reply quote — asal bhi `send` RPC me quote
//    param nahi bhejta, isliye `replyTo` signature me hai par
//    istemal nahi hota (asal jaisa).
//
// DM auth: adapter khud DM drop NAHI karta (asal me run.py ka
// auth gate karta hai) — HermesApp ko `MessagingAuthorizer` +
// `SignalAuthzPolicy` se gate karna hai. Group gate adapter khud
// lagata hai (asal `_group_allowed`).

private const val TAG = "SignalAdapter"

/** Processing lifecycle — asal `ProcessingOutcome`. */
enum class SignalProcessingOutcome { SUCCESS, FAILURE, CANCELLED }

/** Send ka natija — asal `SendResult` (base.py) ka Signal hissa. */
data class SignalSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val rawResponse: JsonElement? = null,
    val retryable: Boolean = false,
    val retryAfter: Double? = null,
    val errorKind: String? = null
) {
    companion object {
        fun failed(error: String, kind: String? = null, retryable: Boolean = false): SignalSendResult =
            SignalSendResult(success = false, error = error, errorKind = kind, retryable = retryable)
    }
}

/** Asal `_utf16_offsets` — har code-point boundary ka UTF-16 offset. */
fun signalUtf16Offsets(text: String): List<Int> {
    val offsets = mutableListOf(0)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        offsets.add(offsets.last() + Character.charCount(cp))
        i += Character.charCount(cp)
    }
    return offsets
}

/** Asal `_styles_for_chunk` — poore message ke styles ko chunk-local range banao. */
fun signalStylesForChunk(textStyles: List<String>, chunkStart: Int, chunkEnd: Int): List<String> {
    val adjusted = mutableListOf<String>()
    for (styleString in textStyles) {
        val parts = styleString.split(":", limit = 3)
        if (parts.size != 3) continue
        val styleStart = parts[0].toIntOrNull() ?: continue
        val styleLen = parts[1].toIntOrNull() ?: continue
        val styleType = parts[2]
        val styleEnd = styleStart + styleLen
        val overlapStart = maxOf(styleStart, chunkStart)
        val overlapEnd = minOf(styleEnd, chunkEnd)
        if (overlapStart < overlapEnd) {
            adjusted.add("${overlapStart - chunkStart}:${overlapEnd - overlapStart}:$styleType")
        }
    }
    return adjusted
}

/**
 * Asal `_split_signal_formatted_message` — converted Signal text
 * ko chunks me baanto, styles ko har chunk ke hisaab se translate
 * karke. Conversion ke BAAD split hota hai taaki chunk boundary
 * par style na toote. Ek se zyada chunk hon toh har ek par
 * `(i/N)` indicator lagta hai.
 */
fun splitSignalFormattedMessage(
    plainText: String,
    textStyles: List<String>,
    maxLength: Int = SIGNAL_MAX_MESSAGE_LENGTH
): List<Pair<String, List<String>>> {
    if (utf16Len(plainText) <= maxLength) return listOf(plainText to textStyles)
    val bodyLimit = maxOf(1, maxLength - 10)
    val offsets = signalUtf16Offsets(plainText)
    val chunks = mutableListOf<Pair<String, List<String>>>()
    var startIdx = 0
    val totalU16 = offsets.last()
    while (offsets[startIdx] < totalU16) {
        val endBudget = minOf(totalU16, offsets[startIdx] + bodyLimit)
        var endIdx = startIdx + 1
        while (endIdx < offsets.size && offsets[endIdx] <= endBudget) endIdx++
        endIdx = maxOf(endIdx - 1, startIdx + 1)
        val chunkStyles = signalStylesForChunk(textStyles, offsets[startIdx], offsets[endIdx])
        chunks.add(plainText.substring(offsets[startIdx], offsets[endIdx]) to chunkStyles)
        startIdx = endIdx
    }
    if (chunks.size == 1) return chunks
    return chunks.mapIndexed { idx, (txt, st) -> "${txt} (${idx + 1}/${chunks.size})" to st }
}

/** Asal `_validate_send_result` — signal-cli send response check karo. Returns (success, error). */
fun validateSignalSendResult(result: JsonElement?): Pair<Boolean, String?> {
    val results = (result as? JsonObject)?.get("results")?.jsonArray
    for (r in results.orEmpty()) {
        val rObj = r as? JsonObject ?: continue
        val rtype = (rObj["type"] as? JsonPrimitive)?.contentOrNull
        if (!rtype.isNullOrEmpty() && rtype != "SUCCESS") return false to rtype
        val successVal = (rObj["success"] as? JsonPrimitive)?.booleanOrNull
        if (successVal != null && !successVal) {
            val failure = (rObj["failure"] as? JsonPrimitive)?.contentOrNull ?: "Recipient delivery failed"
            return false to failure
        }
    }
    return true to null
}

private fun monotonicSeconds(): Double = System.nanoTime() / 1_000_000_000.0

/**
 * Signal adapter.
 *
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation(sessionId, text)` se jodta hai).
 *   Null/khaali matlab jawab nahi.
 * @param mediaCacheDir inbound attachment cache ki jagah (null =
 *   attachments skip hote hain — asal ka media cache dir yahi
 *   hota hai).
 * @param httpClient custom OkHttp — null = default client.
 * @param transport custom transport (default OkHttp) — fixture
 *   test fake transport deta hai; HermesApp ise nahi deta.
 * @param onPacingNotice batch pacing wait ki khabar (asal
 *   `emit_warning` + i18n notice) — `(chatId, text)`; null = chup.
 */
class SignalAdapter(
    private val config: SignalAdapterConfig,
    private val onMessage: suspend (SignalInboundEvent) -> String?,
    private val mediaCacheDir: File? = null,
    httpClient: OkHttpClient? = null,
    transport: SignalTransport? = null,
    private val onPacingNotice: (suspend (String, String) -> Unit)? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val signalTransport: SignalTransport = transport ?: OkHttpSignalTransport(http)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sseJob: Job? = null
    private var healthJob: Job? = null
    private var sseStream: SignalEventStream? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    /** Asal `_running`. */
    @Volatile private var running = false

    /** Asal `_last_sse_activity` (epoch ms). */
    @Volatile private var lastSseActivityMs: Long = 0

    /** Envelope parse state — number↔UUID cache, echo filter, quote match. */
    private val parseCtx = SignalParseContext(config)

    /** Asal `_typing_failures` / `_typing_skip_until` — per-chat typing backoff. */
    private val typingFailures = ConcurrentHashMap<String, Int>()
    private val typingSkipUntil = ConcurrentHashMap<String, Double>()

    /** Per-chat FIFO — asal base ki per-session queue jaisa. */
    private val chatMutexes = ConcurrentHashMap<String, Mutex>()

    /** Asal `_recipient_cache_lock` — listContacts ke dauraan ek hi lookup. */
    private val recipientCacheMutex = Mutex()

    /** Asal `MAX_MESSAGE_LENGTH` (8000). */
    val maxMessageLength: Int = SIGNAL_MAX_MESSAGE_LENGTH

    /** Asal `splits_long_messages = True`. */
    val splitsLongMessages: Boolean = SIGNAL_SPLITS_LONG_MESSAGES

    /** Asal `SUPPORTS_MESSAGE_EDITING = False`. */
    val supportsMessageEditing: Boolean = SIGNAL_SUPPORTS_MESSAGE_EDITING

    /** Asal `format_message` — plain-text fallback (send() khud rich styles lagata hai). */
    fun formatMessage(content: String): String = content

    /** Asal `_group_allowed` — group policy (adapter khud lagata hai). */
    fun isGroupAllowed(groupId: String): Boolean = isSignalGroupAllowed(groupId, config.groupAllowFrom)

    /** DM allowlist — reaction gate + authz policy seam ke liye. */
    fun isDmAllowed(userId: String): Boolean =
        "*" in config.dmAllowFrom || userId in config.dmAllowFrom

    /** Authz policy seam — HermesApp `MessagingAuthorizer` ko deta hai. */
    fun authzPolicy(): SignalAuthzPolicy = SignalAuthzPolicy(config)

    // -- Connection -------------------------------------------------------

    /**
     * Asal `connect()` — health check (`GET /api/v1/check`), phir
     * SSE listener + health monitor shuru. Per-phone scoped lock
     * asal me yahan lagta hai; native me uska helper nahi hai
     * (pending wiring — file header dekho).
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        state = PlatformConnectionState.CONNECTING
        if (config.httpUrl.isBlank() || config.account.isBlank()) {
            Log.e(TAG, "Signal: SIGNAL_HTTP_URL and SIGNAL_ACCOUNT are required")
            state = PlatformConnectionState.DISCONNECTED
            return false
        }
        if (!checkDaemon()) {
            Log.e(TAG, "Signal: cannot reach signal-cli at ${config.httpUrl}")
            state = PlatformConnectionState.DISCONNECTED
            return false
        }
        running = true
        lastSseActivityMs = System.currentTimeMillis()
        sseJob = scope.launch { sseListener() }
        healthJob = scope.launch { healthMonitor() }
        state = PlatformConnectionState.CONNECTED
        Log.i(TAG, "Signal: connected to ${config.httpUrl}")
        return true
    }

    /** Asal `disconnect()` — SSE band, client band, state saaf. */
    fun disconnect() {
        running = false
        sseJob?.cancel()
        healthJob?.cancel()
        sseJob = null
        healthJob = null
        sseStream?.close()
        sseStream = null
        state = PlatformConnectionState.DISCONNECTED
        Log.i(TAG, "Signal: disconnected")
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    /** Asal health check — `GET {httpUrl}/api/v1/check`, 10s timeout. */
    private suspend fun checkDaemon(): Boolean {
        val result = signalTransport.get("${config.httpUrl.trimEnd('/')}/api/v1/check", 10)
        return result is PlatformHttpResult.Ok
    }

    // -- SSE --------------------------------------------------------------

    /**
     * Asal `_handle_sse_line` — keepalive comment (`:`) activity
     * ginta hai; `data:` line JSON envelope hoti hai.
     */
    suspend fun handleSseLine(line: String) {
        if (line.startsWith(":")) {
            lastSseActivityMs = System.currentTimeMillis()
            return
        }
        if (line.startsWith("data:")) {
            val dataStr = line.removePrefix("data:").trim()
            if (dataStr.isEmpty()) return
            lastSseActivityMs = System.currentTimeMillis()
            val element = runCatching { PlatformJson.parseToJsonElement(dataStr) }.getOrNull()
            val envelope = element as? JsonObject
            if (envelope == null) {
                Log.d(TAG, "Signal SSE: invalid JSON: ${dataStr.take(100)}")
                return
            }
            runCatching { handleEnvelope(envelope) }
                .onFailure { Log.e(TAG, "Signal SSE: error handling event", it) }
        }
    }

    /**
     * Asal `_sse_listener` — SSE stream, jittered exponential
     * backoff (2s → 60s, 20% jitter) ke saath reconnect.
     */
    private suspend fun sseListener() {
        val url = "${config.httpUrl.trimEnd('/')}/api/v1/events?account=" +
            URLEncoder.encode(config.account, Charsets.UTF_8.name())
        var backoff = SIGNAL_SSE_RETRY_DELAY_INITIAL_SECONDS
        while (running) {
            try {
                val stream = signalTransport.openEventStream(url)
                sseStream = stream
                try {
                    backoff = SIGNAL_SSE_RETRY_DELAY_INITIAL_SECONDS
                    lastSseActivityMs = System.currentTimeMillis()
                    Log.i(TAG, "Signal SSE: connected")
                    while (running) {
                        val line = stream.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) handleSseLine(trimmed)
                    }
                } finally {
                    sseStream = null
                    runCatching { stream.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "Signal SSE: error: ${e.message} (reconnecting in ${backoff.toInt()}s)")
                }
            }
            if (running) {
                val jitter = backoff * 0.2 * Random.nextDouble()
                delay(((backoff + jitter) * 1000).toLong())
                backoff = minOf(backoff * 2, SIGNAL_SSE_RETRY_DELAY_MAX_SECONDS)
            }
        }
    }

    /**
     * Asal `_health_monitor` — 30s tick; 120s bina SSE activity
     * ke daemon health check; daemon zinda par SSE khamosh ho toh
     * activity reset; warna force reconnect.
     */
    private suspend fun healthMonitor() {
        while (running) {
            delay(SIGNAL_HEALTH_CHECK_INTERVAL_SECONDS * 1000)
            if (!running) break
            val elapsed = (System.currentTimeMillis() - lastSseActivityMs) / 1000.0
            if (elapsed <= SIGNAL_HEALTH_CHECK_STALE_THRESHOLD_SECONDS) continue
            Log.w(TAG, "Signal: SSE idle for ${elapsed.toInt()}s, checking daemon health")
            val healthy = runCatching { checkDaemon() }.getOrDefault(false)
            if (healthy) {
                lastSseActivityMs = System.currentTimeMillis()
                Log.d(TAG, "Signal: daemon healthy, SSE idle")
            } else {
                Log.w(TAG, "Signal: health check failed, forcing reconnect")
                forceReconnect()
            }
        }
    }

    /** Asal `_force_reconnect` — chal raha SSE stream band karo (listener khud reconnect karega). */
    private fun forceReconnect() {
        sseStream?.close()
    }

    // -- Inbound ----------------------------------------------------------

    /**
     * Asal `_handle_envelope` — parse, attachments fetch, phir
     * contentless check (khaali text + zero media = drop), phir
     * dispatch. DM allowlist yahan NAHI lagti (asal me run.py ka
     * gate karta hai — HermesApp `MessagingAuthorizer` se karega).
     */
    suspend fun handleEnvelope(envelope: JsonObject) {
        val outcome = parseSignalEnvelope(envelope, parseCtx)
        val event = (outcome as? SignalEnvelopeOutcome.Event)?.event
        if (event == null) {
            if (outcome is SignalEnvelopeOutcome.Ignored) {
                Log.d(TAG, "Signal: ignoring envelope (${outcome.reason})")
            }
            return
        }
        var finalEvent = event
        if (event.pendingAttachments.isNotEmpty()) {
            val (paths, types) = collectAttachments(event.pendingAttachments)
            finalEvent = event.withMedia(paths, types)
        }
        if (finalEvent.text.isBlank() && finalEvent.mediaPaths.isEmpty()) {
            Log.d(
                TAG,
                "Signal: skipping contentless envelope from ${redactSignalPhone(finalEvent.source.userId)}"
            )
            return
        }
        Log.d(
            TAG,
            "Signal: message from ${redactSignalPhone(finalEvent.source.userId)} " +
                "in ${finalEvent.source.chatId.take(20)}: ${finalEvent.text.take(50)}"
        )
        dispatchToAgent(finalEvent)
    }

    /** Asal `_collect_attachments` — har attachment fetch + cache karo; returns (paths, types). */
    private suspend fun collectAttachments(
        pending: List<PendingSignalAttachment>
    ): Pair<List<String>, List<String>> {
        val paths = mutableListOf<String>()
        val types = mutableListOf<String>()
        for (att in pending) {
            if (att.sizeBytes > SIGNAL_MAX_ATTACHMENT_SIZE_BYTES) {
                Log.w(TAG, "Signal: attachment too large (${att.sizeBytes} bytes), skipping")
                continue
            }
            try {
                val fetched = fetchAttachment(att.id)
                if (fetched != null) {
                    val (path, ext) = fetched
                    paths.add(path)
                    types.add(att.contentType ?: signalExtToMime(ext))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Signal: failed to fetch attachment ${att.id}", e)
            }
        }
        return paths to types
    }

    /**
     * Asal `_fetch_attachment` — `getAttachment` RPC (base64) →
     * cache file. Returns (path, ext). AAC→M4A remux yahan NAHI
     * hota (ffmpeg nahi hai — file header dekho).
     */
    private suspend fun fetchAttachment(attachmentId: String): Pair<String, String>? {
        val dir = mediaCacheDir ?: return null
        val result = rpc(
            "getAttachment",
            buildJsonObject {
                put("account", config.account)
                put("id", attachmentId)
            }
        ) ?: return null
        val dataStr = (result as? JsonObject)?.get("data")?.jsonPrimitive?.contentOrNull
        if (dataStr.isNullOrEmpty()) {
            Log.w(TAG, "Signal: attachment response missing 'data' key")
            return null
        }
        val rawData = runCatching { Base64.getDecoder().decode(dataStr) }.getOrNull() ?: return null
        val ext = guessSignalExtension(rawData)
        val file = File(dir, "signal_${attachmentId.take(24)}$ext")
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            file.writeBytes(rawData)
        }
        return file.absolutePath to ext
    }

    /**
     * Per-chat FIFO dispatch — asal base ki per-session queue
     * jaisa: ek chat ke andar FIFO, chat ke beech concurrent.
     * Typing ek baar dispatch ke shuru me (2s loop nahi — file
     * header dekho), jawab wapas usi chat me.
     */
    private suspend fun dispatchToAgent(event: SignalInboundEvent) {
        val mutex = chatMutexes.getOrPut(event.source.chatId) { Mutex() }
        scope.launch {
            mutex.withLock {
                runCatching { sendTyping(event.source.chatId) }
                val reply = runCatching { onMessage(event) }.getOrNull()
                runCatching { stopTypingIndicator(event.source.chatId) }
                if (reply.isNullOrBlank()) return@withLock
                val result = send(event.source.chatId, reply)
                if (!result.success) {
                    Log.w(TAG, "Jawab bhejna fail (chat ${event.source.chatId}): ${result.error}")
                }
            }
        }
    }

    // -- JSON-RPC ---------------------------------------------------------

    /**
     * Asal `_rpc` — JSON-RPC 2.0 POST `{httpUrl}/api/v1/rpc`.
     * `logFailures=false` galti ko DEBUG par likhta hai (typing
     * path); `raiseOnRateLimit=true` 429 par
     * `SignalRateLimitError` phenkta hai. Network/HTTP galti par
     * null (asal jaisa — caller `null` ko failure manta hai).
     */
    suspend fun rpc(
        method: String,
        params: JsonObject,
        rpcId: String? = null,
        logFailures: Boolean = true,
        raiseOnRateLimit: Boolean = false,
        timeoutSeconds: Double = 30.0
    ): JsonElement? {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
            put("id", rpcId ?: "${method}_${System.currentTimeMillis()}")
        }
        val body = PlatformJson.encodeToString(JsonObject.serializer(), payload)
        val result = signalTransport.postJson(
            "${config.httpUrl.trimEnd('/')}/api/v1/rpc", body, timeoutSeconds.toLong().coerceAtLeast(1)
        )
        val ok = result as? PlatformHttpResult.Ok
        if (ok == null) {
            val msg = (result as? PlatformHttpResult.Error)?.message.orEmpty()
            if (logFailures) Log.w(TAG, "Signal RPC $method failed: $msg") else Log.d(TAG, "Signal RPC $method failed: $msg")
            return null
        }
        val data = runCatching { PlatformJson.parseToJsonElement(ok.body) as? JsonObject }.getOrNull()
        if (data == null) {
            if (logFailures) Log.w(TAG, "Signal RPC $method: bad JSON response") else Log.d(TAG, "Signal RPC $method: bad JSON response")
            return null
        }
        val err = data["error"]
        if (err != null) {
            if (raiseOnRateLimit && isSignalRateLimitError(err)) {
                val errMsg = if (err is JsonObject) {
                    (err["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                } else err.toString()
                throw SignalRateLimitError(errMsg, extractRetryAfterSeconds(err))
            }
            if (logFailures) Log.w(TAG, "Signal RPC error ($method): $err") else Log.d(TAG, "Signal RPC error ($method): $err")
            return null
        }
        val res = data["result"]
        if (res is JsonObject && raiseOnRateLimit) {
            for (r in res["results"]?.jsonArray.orEmpty()) {
                val rObj = r as? JsonObject ?: continue
                if (rObj["type"]?.jsonPrimitive?.contentOrNull == "RATE_LIMIT_FAILURE") {
                    throw SignalRateLimitError(
                        "Rate limit exceeded for recipient",
                        rObj["retryAfterSeconds"]?.jsonPrimitive?.doubleOrNull
                    )
                }
            }
        }
        return res
    }

    /**
     * Asal `_with_target` — `chatId` ke liye groupId / recipient
     * routing key jodo. DM number ho toh UUID upgrade ke liye
     * resolve karo (signal-cli UUID prefer karta hai).
     */
    private suspend fun withTarget(base: JsonObject, chatId: String, resolve: Boolean = true): JsonObject {
        val map = base.toMutableMap()
        if (chatId.startsWith("group:")) {
            map["groupId"] = JsonPrimitive(chatId.removePrefix("group:"))
        } else {
            val recipient = if (resolve) resolveRecipient(chatId) else chatId
            map["recipient"] = buildJsonArray { add(recipient) }
        }
        return JsonObject(map)
    }

    /**
     * Asal `_resolve_recipient` — E.164 number ko cached UUID se
     * badlo; na ho toh `listContacts` se dhoondho.
     */
    private suspend fun resolveRecipient(chatId: String): String {
        if (chatId.isBlank() || chatId.startsWith("group:") || !looksLikeE164Number(chatId)) return chatId
        parseCtx.recipientUuidByNumber[chatId]?.let { return it }
        recipientCacheMutex.withLock {
            parseCtx.recipientUuidByNumber[chatId]?.let { return it }
            val contacts = rpc(
                "listContacts",
                buildJsonObject {
                    put("account", config.account)
                    put("allRecipients", true)
                }
            )
            for (contact in (contacts as? JsonArray).orEmpty()) {
                val contactObj = contact as? JsonObject ?: continue
                val number = contactObj["number"]?.jsonPrimitive?.contentOrNull ?: continue
                val serviceId = extractSignalContactUuid(contactObj, chatId)
                if (serviceId != null) parseCtx.rememberRecipientIdentifiers(number, serviceId)
            }
            return parseCtx.recipientUuidByNumber[chatId] ?: chatId
        }
    }

    /** Asal `_rpc_send` — `send` RPC chalao, validate karo, timestamp track karo. */
    private suspend fun rpcSend(params: JsonObject, failError: String): Pair<JsonElement?, SignalSendResult?> {
        val result = rpc("send", params)
            ?: return null to SignalSendResult.failed(failError, kind = "transient", retryable = true)
        val (success, errMsg) = validateSignalSendResult(result)
        if (!success) {
            return null to SignalSendResult(
                success = false, error = errMsg, rawResponse = result,
                errorKind = if (errMsg == "RATE_LIMIT_FAILURE") "rate_limited" else "unknown"
            )
        }
        trackSentTimestamp(result)
        return result to null
    }

    /**
     * Asal `_track_sent_timestamp` — outbound timestamp echo-filter
     * aur quote-match ke liye yaad rakho (LRU + TTL).
     */
    private fun trackSentTimestamp(rpcResult: JsonElement?) {
        val ts = (rpcResult as? JsonObject)?.get("timestamp")?.jsonPrimitive?.longOrNull ?: return
        val sent = parseCtx.sentMessageTimestamps
        sent.remove(ts.toString())
        sent.add(ts.toString())
        while (sent.size > SIGNAL_SENT_MESSAGE_TIMESTAMPS_CAP) {
            sent.remove(sent.first())
        }
        val now = monotonicSeconds()
        val recent = parseCtx.recentSentTimestamps
        recent.remove(ts)
        recent[ts] = now
        val cutoff = now - SIGNAL_RECENT_SENT_TTL_SECONDS
        while (recent.isNotEmpty() && (recent.entries.first().value < cutoff)) {
            recent.remove(recent.entries.first().key)
        }
        while (recent.size > SIGNAL_RECENT_SENT_TIMESTAMPS_CAP) {
            recent.remove(recent.entries.first().key)
        }
    }

    // -- Outbound: text ---------------------------------------------------

    /**
     * Asal `send(chat_id, content, reply_to, metadata)` — text
     * message, native Signal formatting ke saath. Lamba text
     * `splitSignalFormattedMessage` se chunk hota hai (asal
     * `splits_long_messages`). `replyTo` asal ki tarah istemal
     * nahi hota (signal-cli `send` RPC me quote param nahi bhejta).
     * `message_id=None` — edit API nahi hai.
     */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SignalSendResult {
        runCatching { stopTypingIndicator(chatId) }
        if (content.isBlank()) return SignalSendResult(success = true)
        val baseParams = withTarget(
            buildJsonObject { put("account", config.account) },
            chatId
        )
        val (plainText, textStyles) = markdownToSignal(content)
        val chunks = splitSignalFormattedMessage(plainText, textStyles)
        var lastResult: JsonElement? = null
        for ((idx, chunk) in chunks.withIndex()) {
            val (chunkText, chunkStyles) = chunk
            val paramsMap = baseParams.toMutableMap()
            paramsMap["message"] = JsonPrimitive(chunkText)
            if (chunkStyles.size == 1) paramsMap["textStyle"] = JsonPrimitive(chunkStyles[0])
            else if (chunkStyles.isNotEmpty()) {
                paramsMap["textStyles"] = buildJsonArray { chunkStyles.forEach { add(it) } }
            }
            Log.i(TAG, "[Signal] Sending response chunk ${idx + 1}/${chunks.size} (${chunkText.length} chars) to ${redactSignalPhone(chatId)}")
            val (result, err) = rpcSend(JsonObject(paramsMap), "RPC send failed")
            if (err != null) return err
            lastResult = result
        }
        return SignalSendResult(success = true, rawResponse = lastResult)
    }

    // -- Outbound: typing -------------------------------------------------

    /**
     * Asal `send_typing` — typing indicator, per-chat backoff ke
     * saath: pehli consecutive galti WARNING, 3 ke baad exponential
     * cooldown (16s, 32s, 60s cap); success reset karta hai.
     */
    suspend fun sendTyping(chatId: String) {
        val now = monotonicSeconds()
        if (now < (typingSkipUntil[chatId] ?: 0.0)) return
        val params = withTarget(
            buildJsonObject { put("account", config.account) },
            chatId
        )
        val fails = typingFailures[chatId] ?: 0
        if (rpc("sendTyping", params, rpcId = "typing", logFailures = fails == 0) != null) {
            typingFailures.remove(chatId)
            typingSkipUntil.remove(chatId)
            return
        }
        val newFails = fails + 1
        typingFailures[chatId] = newFails
        if (newFails >= 3) {
            typingSkipUntil[chatId] = now + minOf(60.0, 16.0 * 2.0.pow(newFails - 3))
        }
    }

    /**
     * Asal `_stop_typing_indicator` — explicit stop-typing RPC
     * (recipient ka indicator turant hate, Signal ke ~5s timeout
     * ka intezaar na kare), phir backoff state saaf.
     */
    private suspend fun stopTypingIndicator(chatId: String) {
        runCatching {
            val base = buildJsonObject {
                put("account", config.account)
                put("stop", true)
            }
            val params = withTarget(base, chatId)
            rpc("sendTyping", params, rpcId = "typing-stop", logFailures = false)
        }
        typingFailures.remove(chatId)
        typingSkipUntil.remove(chatId)
    }

    /** Asal `stop_typing` — public hook (base `_keep_typing` finally block se). */
    suspend fun stopTyping(chatId: String) {
        stopTypingIndicator(chatId)
    }

    // -- Outbound: media --------------------------------------------------

    /** Asal `_resolve_image_path` — (path, null, null) ya (null, reason, detail). */
    private suspend fun resolveImagePath(imageUrl: String): Triple<String?, String?, Any?> {
        val filePath: String
        if (imageUrl.startsWith("file://")) {
            filePath = URLDecoder.decode(imageUrl.removePrefix("file://"), Charsets.UTF_8.name())
        } else {
            try {
                filePath = downloadImageToCache(imageUrl)
            } catch (e: Exception) {
                return Triple(null, "download", e)
            }
        }
        val file = File(filePath)
        if (!file.exists()) return Triple(null, "missing", null)
        val fileSize = file.length()
        if (fileSize > SIGNAL_MAX_ATTACHMENT_SIZE_BYTES) return Triple(null, "oversize", fileSize)
        return Triple(filePath, null, null)
    }

    /**
     * Image URL download karke cache dir me likho — asal
     * `cache_image_from_url` ka chhota roop (100 MB cap).
     * Dhyaan: yeh path phone par hota hai; daemon host ko
     * attachment ke liye wahi path chahiye (file header dekho).
     */
    private suspend fun downloadImageToCache(imageUrl: String): String {
        val dir = mediaCacheDir ?: throw IOException("no media cache dir")
        val bytes = signalTransport.getBytes(imageUrl)
        val ext = guessSignalExtension(bytes)
        val name = "signal_dl_${imageUrl.hashCode().toString(16)}$ext"
        val file = File(dir, name)
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            file.writeBytes(bytes)
        }
        return file.absolutePath
    }

    /**
     * Asal `send_multiple_images` — images ka batch, 32-32 ke
     * chunks me, scheduler pacing ke saath. Alt text drop hota hai
     * (ek shared body per send); kharab images warning ke saath
     * skip; kam se kam ek batch accept ho toh success. `humanDelay`
     * ignore hota hai (scheduler pace karta hai — asal jaisa).
     */
    suspend fun sendMultipleImages(
        chatId: String,
        images: List<Pair<String, String>>,
        metadata: Map<String, Any?>? = null,
        humanDelay: Double = 0.0
    ): SignalSendResult {
        if (images.isEmpty()) return SignalSendResult.failed("no images to send")
        val scheduler = getSignalScheduler()
        Log.i(TAG, "Signal send_multiple_images: received ${images.size} image(s) for ${chatId.take(30)} — scheduler state: ${scheduler.state()}")
        runCatching { stopTypingIndicator(chatId) }
        val attachments = mutableListOf<String>()
        var skippedDownload = 0
        var skippedMissing = 0
        var skippedOversize = 0
        for ((imageUrl, _) in images) {
            val (filePath, reason, detail) = resolveImagePath(imageUrl)
            if (filePath != null) {
                attachments.add(filePath)
                continue
            }
            when (reason) {
                "download" -> skippedDownload++
                "missing" -> skippedMissing++
                "oversize" -> skippedOversize++
            }
            when (reason) {
                "download" -> Log.w(TAG, "Signal: failed to download image $imageUrl: $detail")
                "missing" -> Log.w(TAG, "Signal: image file not found for $imageUrl")
                "oversize" -> Log.w(TAG, "Signal: image too large ($detail bytes), skipping $imageUrl")
            }
        }
        if (attachments.isEmpty()) {
            Log.e(
                TAG,
                "Signal: no valid images in batch of ${images.size} " +
                    "(download=$skippedDownload missing=$skippedMissing oversize=$skippedOversize)"
            )
            return SignalSendResult.failed("no valid images in batch")
        }
        Log.i(TAG, "Signal send_multiple_images: ${attachments.size}/${images.size} images valid, sending in chunks")
        val baseParams = withTarget(
            buildJsonObject {
                put("account", config.account)
                put("message", "")
            },
            chatId
        )
        val batches = attachments.chunked(SIGNAL_MAX_ATTACHMENTS_PER_MSG)
        var delivered = false
        for ((idx, batch) in batches.withIndex()) {
            val n = batch.size
            val estimated = scheduler.estimateWait(n)
            if (estimated >= SIGNAL_BATCH_PACING_NOTICE_THRESHOLD_SECONDS) {
                notifyBatchPacing(chatId, idx + 1, batches.size, estimated)
            }
            val paramsMap = baseParams.toMutableMap()
            paramsMap["attachments"] = buildJsonArray { batch.forEach { add(it) } }
            if (sendAttachmentBatch(scheduler, JsonObject(paramsMap), n, "${idx + 1}/${batches.size}")) {
                delivered = true
            }
        }
        return SignalSendResult(
            success = delivered,
            error = if (delivered) null else "all Signal attachment batches failed"
        )
    }

    /**
     * Asal `_send_attachment_batch` — ek batch, rate-limit pacing
     * + ek transient retry. Token sirf validated success par katte
     * hain; 429 scheduler ko feedback deta hai.
     */
    private suspend fun sendAttachmentBatch(
        scheduler: SignalAttachmentScheduler,
        params: JsonObject,
        n: Int,
        label: String
    ): Boolean {
        val sendTimeout = signalSendTimeoutSeconds(n)
        val maxAttempts = SIGNAL_RATE_LIMIT_MAX_ATTEMPTS
        for (attempt in 1..maxAttempts) {
            scheduler.acquire(n)
            val t0 = monotonicSeconds()
            try {
                val result = rpc("send", params, raiseOnRateLimit = true, timeoutSeconds = sendTimeout)
                val duration = monotonicSeconds() - t0
                val (success, errMsg) = if (result != null) validateSignalSendResult(result) else false to null
                if (success) {
                    trackSentTimestamp(result)
                    scheduler.reportRpcDuration(duration, n)
                    Log.i(TAG, "Signal batch $label: $n attachments sent in ${"%.1f".format(duration)}s (attempt $attempt/$maxAttempts)")
                    return true
                }
                Log.e(
                    TAG,
                    "Signal: RPC send failed for batch $label ($n attachments, attempt $attempt/$maxAttempts, " +
                        "rpc_duration=${"%.1f".format(duration)}s)" + if (result != null) ": $errMsg" else ""
                )
                if (attempt >= maxAttempts) return false
                Log.i(TAG, "Signal: retrying batch $label after ${2.0.pow(attempt)}s backoff")
                delay((2.0.pow(attempt) * 1000).toLong())
            } catch (e: SignalRateLimitError) {
                scheduler.feedback(e.retryAfter, n)
                val retryAfter = if (e.retryAfter != null) "${e.retryAfter.toInt()}s" else "unknown"
                if (attempt >= maxAttempts) {
                    Log.e(TAG, "Signal: rate-limit retries exhausted on batch $label ($n attachments lost, server retry_after=$retryAfter)")
                    return false
                }
                Log.w(
                    TAG,
                    "Signal: rate-limited on batch $label (attempt $attempt/$maxAttempts, " +
                        "server retry_after=$retryAfter); scheduler will pace the retry"
                )
                continue
            }
        }
        return false
    }

    /** Asal `_notify_batch_pacing` — lambi pacing wait ki khabar (best-effort). */
    private suspend fun notifyBatchPacing(chatId: String, nextBatchIdx: Int, totalBatches: Int, waitSeconds: Double) {
        val notice = "Signal: agle batch ($nextBatchIdx/$totalBatches) se pehle lagbhag " +
            "${formatSignalWait(waitSeconds)} ka intezaar hai (rate limit)."
        runCatching { onPacingNotice?.invoke(chatId, notice) }
            .onFailure { Log.w(TAG, "Signal: failed to send pacing notice: ${it.message}") }
    }

    /**
     * Asal `send_image` — http(s):// ya file:// URL se image.
     * (Path daemon host par readable hona chahiye — file header dekho.)
     */
    suspend fun sendImage(chatId: String, imageUrl: String, caption: String? = null): SignalSendResult {
        runCatching { stopTypingIndicator(chatId) }
        val (filePath, reason, detail) = resolveImagePath(imageUrl)
        if (reason != null) {
            val err = when (reason) {
                "download" -> detail.toString()
                "missing" -> "Image file not found"
                else -> "Image too large ($detail bytes)"
            }
            if (reason == "download") Log.w(TAG, "Signal: failed to download image: $detail")
            return SignalSendResult.failed(err)
        }
        return sendFile(chatId, filePath!!, caption, "RPC send with attachment failed")
    }

    /** Asal `_send_file` — ek local file Signal attachment ki tarah bhejo. */
    private suspend fun sendFile(chatId: String, filePath: String, caption: String?, failError: String): SignalSendResult {
        val base = buildJsonObject {
            put("account", config.account)
            put("message", caption ?: "")
            put("attachments", buildJsonArray { add(filePath) })
        }
        val params = withTarget(base, chatId)
        val (_, err) = rpcSend(params, failError)
        return err ?: SignalSendResult(success = true)
    }

    /** Asal `_send_attachment` — koi bhi local file attachment ki tarah bhejo (shared path). */
    private suspend fun sendAttachment(
        chatId: String,
        filePath: String,
        mediaLabel: String,
        caption: String? = null
    ): SignalSendResult {
        runCatching { stopTypingIndicator(chatId) }
        val file = File(filePath)
        if (!file.exists()) return SignalSendResult.failed("$mediaLabel file not found: $filePath")
        val fileSize = file.length()
        if (fileSize > SIGNAL_MAX_ATTACHMENT_SIZE_BYTES) {
            return SignalSendResult.failed("$mediaLabel too large ($fileSize bytes)")
        }
        return sendFile(chatId, filePath, caption, "RPC send ${mediaLabel.lowercase()} failed")
    }

    /** Asal `send_document`. */
    suspend fun sendDocument(chatId: String, filePath: String, caption: String? = null, filename: String? = null): SignalSendResult =
        sendAttachment(chatId, filePath, "File", caption)

    /** Asal `send_image_file` — gateway MEDIA: delivery path. */
    suspend fun sendImageFile(chatId: String, imagePath: String, caption: String? = null, replyTo: String? = null): SignalSendResult =
        sendAttachment(chatId, imagePath, "Image", caption)

    /** Asal `send_voice` — Signal me alag voice-message API nahi hai; audio attachment hai. */
    suspend fun sendVoice(chatId: String, audioPath: String, caption: String? = null, replyTo: String? = null): SignalSendResult =
        sendAttachment(chatId, audioPath, "Audio", caption)

    /** Asal `send_video`. */
    suspend fun sendVideo(chatId: String, videoPath: String, caption: String? = null, replyTo: String? = null): SignalSendResult =
        sendAttachment(chatId, videoPath, "Video", caption)

    // -- Reactions ----------------------------------------------------------

    /** Asal `_send_reaction_rpc` — `sendReaction` RPC (UUID upgrade nahi — author id envelope se aati hai). */
    private suspend fun sendReactionRpc(chatId: String, params: JsonObject): Boolean {
        val routed = withTarget(params, chatId, resolve = false)
        return rpc("sendReaction", routed) != null
    }

    /** Asal `send_reaction` — message par reaction (author number/UUID, Signal ms timestamp). */
    suspend fun sendReaction(chatId: String, emoji: String, targetAuthor: String, targetTimestamp: Long): Boolean {
        val params = buildJsonObject {
            put("account", config.account)
            put("emoji", emoji)
            put("targetAuthor", targetAuthor)
            put("targetTimestamp", targetTimestamp)
        }
        val ok = sendReactionRpc(chatId, params)
        if (!ok) Log.d(TAG, "Signal: sendReaction failed (chat=${chatId.take(20)}, emoji=$emoji)")
        return ok
    }

    /** Asal `remove_reaction` — khaali emoji se reaction hatao. */
    suspend fun removeReaction(chatId: String, targetAuthor: String, targetTimestamp: Long): Boolean {
        val params = buildJsonObject {
            put("account", config.account)
            put("emoji", "")
            put("targetAuthor", targetAuthor)
            put("targetTimestamp", targetTimestamp)
            put("remove", true)
        }
        return sendReactionRpc(chatId, params)
    }

    /** Asal `_extract_reaction_target` — event se (author, timestamp) ya null. */
    fun extractReactionTarget(event: SignalInboundEvent): Pair<String, Long>? {
        val sender = event.rawSender
        val ts = event.rawTimestampMs
        return if (!sender.isNullOrEmpty() && ts != null) sender to ts else null
    }

    /**
     * Asal `_reactions_enabled` — `SIGNAL_REACTIONS` gate, phir DM
     * allowlist: reactions auth gate se pehle fire hoti hain, isliye
     * unauthorized sender ki 👀 bot ke hone ka pata de deti.
     */
    fun reactionsEnabled(event: SignalInboundEvent? = null): Boolean {
        if (!config.reactionsEnabled) return false
        val sender = event?.source?.userId
        return !(sender != null && "*" !in config.dmAllowFrom && sender !in config.dmAllowFrom)
    }

    /** Asal `on_processing_start` — processing shuru par 👀. */
    suspend fun onProcessingStart(event: SignalInboundEvent) {
        if (reactionsEnabled(event)) {
            val target = extractReactionTarget(event) ?: return
            sendReaction(event.source.chatId, "👀", target.first, target.second)
        }
    }

    /**
     * Asal `on_processing_complete` — 👀 hata kar ✅/❌ lagao;
     * CANCELLED par 👀 rehne do ("in progress" dikhata rahe —
     * Telegram jaisa).
     */
    suspend fun onProcessingComplete(event: SignalInboundEvent, outcome: SignalProcessingOutcome) {
        if (outcome == SignalProcessingOutcome.CANCELLED) return
        if (!reactionsEnabled(event)) return
        val target = extractReactionTarget(event) ?: return
        removeReaction(event.source.chatId, target.first, target.second)
        val emoji = when (outcome) {
            SignalProcessingOutcome.SUCCESS -> "✅"
            SignalProcessingOutcome.FAILURE -> "❌"
            SignalProcessingOutcome.CANCELLED -> null
        }
        if (emoji != null) sendReaction(event.source.chatId, emoji, target.first, target.second)
    }

    // -- Chat info ----------------------------------------------------------

    /** Asal `get_chat_info`. */
    suspend fun getChatInfo(chatId: String): Map<String, Any?> {
        if (chatId.startsWith("group:")) {
            return mapOf("name" to chatId, "type" to "group", "chat_id" to chatId)
        }
        val result = rpc(
            "getContact",
            buildJsonObject {
                put("account", config.account)
                put("contactAddress", chatId)
            }
        )
        val obj = result as? JsonObject
        val name = obj?.get("name")?.jsonPrimitive?.contentOrNull
            ?: obj?.get("profileName")?.jsonPrimitive?.contentOrNull
        return mapOf("name" to (name ?: chatId), "type" to "dm", "chat_id" to chatId)
    }

    /** Gateway status ke liye chhota snapshot (koi secret nahi — account redact hota hai). */
    fun healthInfo(): Map<String, Any?> = mapOf(
        "platform" to "signal",
        "state" to state.name,
        "http_url" to config.httpUrl,
        "account" to redactSignalPhone(config.account),
        "groups_enabled" to config.groupAllowFrom.isNotEmpty(),
        "last_sse_activity_ms" to lastSseActivityMs
    )
}
