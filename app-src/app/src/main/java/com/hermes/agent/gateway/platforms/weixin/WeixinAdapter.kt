package com.hermes.agent.gateway.platforms.weixin

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformDedup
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.URLConnection
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// Weixin adapter — asal `gateway/platforms/weixin.py`
// (`WeixinAdapter`, 1243 lines) ka Android roop.
//
// Transport asal jaisa hi hai: iLink `getupdates` long-poll se
// inbound, `sendmessage` se outbound, QR login se token. Koi
// webhook / Official Account XML / signature check asal me hai hi
// nahi — isliye yaha bhi nahi hai.
//
// Android form:
//  - Polling loop foreground service ke andar chalta hai
//    (`start()` HermesService jaisi service se bulaya jata hai).
//  - `onMessage` inbound event → agent ka jawab (HermesApp
//    `HermesAgent.runConversation(sessionId, text)` se jodta hai).
//    Null matlab jawab nahi (observed-only message).
//  - Token/account sirf config/Keystore se; media cache dir aur
//    Hermes home dir HermesApp deta hai (pending wiring neeche).
//  - Pairing: DM `pairing` policy me intake sab ko aane deta hai
//    (asal `_is_dm_intake_allowed`); pairing gate baad me
//    `MessagingAuthorizer` / `PairingStore.isApproved("weixin", id)`
//    se chalta hai — adapter intake ko rokta nahi. `isPaired`
//    helper HermesApp ke dispatch faisle ke liye hai.

private const val TAG = "WeixinAdapter"

/** Live adapter registry — asal `_LIVE_ADAPTERS` (token → adapter), one-shot send ke liye. */
object WeixinLiveAdapters {
    private val adapters = ConcurrentHashMap<String, WeixinAdapter>()
    fun register(token: String, adapter: WeixinAdapter) {
        if (token.isNotEmpty()) adapters[token] = adapter
    }
    fun unregister(token: String) {
        adapters.remove(token)
    }
    fun get(token: String): WeixinAdapter? = adapters[token]
}

/** One-shot send ka natija — asal `send_weixin_direct` ka return dict. */
data class WeixinDirectResult(
    val success: Boolean,
    val platform: String = WEIXIN_PLATFORM_ID,
    val chatId: String? = null,
    val messageId: String? = null,
    val contextTokenUsed: Boolean = false,
    val error: String? = null
)

/** Naya client id — asal `f"hermes-weixin-{uuid.uuid4().hex}"`. */
fun weixinNewClientId(): String = "hermes-weixin-" + UUID.randomUUID().toString().replace("-", "")

/** MD5 hex — asal `hashlib.md5(...).hexdigest()`. */
fun weixinMd5Hex(data: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }

/** Asal `((rawsize + 16) // 16) * 16` — padded file size (iLink ko yahi bhejta hai). */
fun weixinPaddedSize(rawsize: Int): Int = ((rawsize + 16) / 16) * 16

class WeixinAdapter(
    private val config: WeixinAdapterConfig,
    private val onMessage: suspend (WeixinInboundEvent) -> String?,
    /** Pairing seam — HermesApp `PairingStore.isApproved("weixin", userId)` bandhta hai; null = gate baad me. */
    private val pairingApproved: ((String) -> Boolean)? = null,
    httpClient: okhttp3.OkHttpClient? = null,
    private val ilink: WeixinIlinkClient = WeixinIlinkClient(
        httpClient ?: okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(40, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    )
) {
    private val policy = WeixinAccessPolicy(
        dmPolicy = config.dmPolicy,
        groupPolicy = config.groupPolicy,
        allowFrom = config.allowFrom,
        groupAllowFrom = config.groupAllowFrom,
        allowAllUsers = config.allowAllUsers
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null

    @Volatile var state: WeixinConnectionState = WeixinConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val tokenStore = WeixinContextTokenStore(config.hermesHomeDir)
    private val typingCache = WeixinTypingTicketCache()
    private val dedup = PlatformDedup(maxSize = 1000, ttlSeconds = WEIXIN_MESSAGE_DEDUP_TTL_SECONDS)
    private val sendTextGate = Mutex()
    private val textBatches = ConcurrentHashMap<String, MutableList<WeixinInboundEvent>>()
    private val textBatchJobs = ConcurrentHashMap<String, Job>()

    /** Rate-limit circuit — asal `_rate_limit_events` / `_rate_limit_circuit_until`. */
    private val rateLimitEvents = mutableListOf<Double>()
    private var rateLimitCircuitUntilNanos: Long = 0L
    private fun monotonicSeconds(): Double = System.nanoTime() / 1_000_000_000.0

    /** Effective base URL — QR confirm par redirect ho sakta hai (asal `current_base_url`). */
    @Volatile var baseUrl: String = config.baseUrl
        private set

    /** Effective token — persisted account se override ho sakta hai (asal `__init__` tail). */
    @Volatile var effectiveToken: String = config.token
        private set

    // -- Connection ----------------------------------------------------------

    /**
     * Asal `connect()` — preflight (token + account), persisted
     * account se token/base override, context token restore, poll
     * loop start. aiohttp/crypto dependency check Android par
     * zaroori nahi (OkHttp + javax.crypto hamesha hain).
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        state = WeixinConnectionState.CONNECTING
        if (config.token.isBlank()) {
            setFatal("weixin_missing_token", "WEIXIN_TOKEN is required", retryable = false)
            return false
        }
        if (config.accountId.isBlank()) {
            setFatal("weixin_missing_account", "WEIXIN_ACCOUNT_ID is required", retryable = false)
            return false
        }
        // Persisted account: base_url override (asal `__init__` tail).
        // Token Android par Keystore se LAZMI hai, isliye persisted
        // token se override ka raasta band hai (asal me token khaali
        // ho toh persisted account jeet-ta hai).
        val persisted = weixinLoadAccount(config.hermesHomeDir, config.accountId)
        if (persisted != null) {
            val savedBase = persisted["base_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (savedBase.isNotEmpty()) baseUrl = savedBase.trimEnd('/')
        }
        tokenStore.restore(config.accountId)
        pollJob = scope.launch { pollLoop() }
        state = WeixinConnectionState.CONNECTED
        WeixinLiveAdapters.register(effectiveToken, this)
        Log.i(TAG, "Connected account=${weixinSafeId(config.accountId)} base=$baseUrl")
        if (config.groupPolicy != "disabled") {
            Log.w(
                TAG, "WEIXIN_GROUP_POLICY=${config.groupPolicy} is set, but QR-login connects an iLink bot " +
                    "identity which typically cannot be invited into ordinary WeChat groups. iLink usually " +
                    "does not deliver ordinary-group events for these accounts, so group messages may never " +
                    "reach Hermes regardless of this policy."
            )
        }
        return true
    }

    /** Asal `disconnect()` — poll band, live registry se hatao. */
    fun disconnect() {
        WeixinLiveAdapters.unregister(effectiveToken)
        state = WeixinConnectionState.DISCONNECTED
        pollJob?.cancel()
        pollJob = null
        for (job in textBatchJobs.values) job.cancel()
        textBatchJobs.clear()
        textBatches.clear()
        Log.i(TAG, "Disconnected")
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    private fun setFatal(code: String, message: String, retryable: Boolean) {
        fatalError = "$code: $message"
        if (!retryable) state = WeixinConnectionState.FATAL
        Log.e(TAG, "Fatal [$code]: $message")
    }

    // -- Polling -------------------------------------------------------------

    /**
     * Asal `_poll_loop` — long-poll, `ret`/`errcode` check, session
     * expired par 600s pause, fail streak par backoff (2s, phir 3
     * fail ke baad 30s), poori streak ke baad session recycle.
     * Sync cursor dispatch ke BAAD persist hota hai, aur sirf jab
     * cursor badla ho (asal tippani).
     */
    private suspend fun pollLoop() {
        var syncBuf = weixinLoadSyncBuf(config.hermesHomeDir, config.accountId)
        var timeoutMs = WEIXIN_LONG_POLL_TIMEOUT_MS
        var consecutiveFailures = 0
        while (state == WeixinConnectionState.CONNECTED) {
            try {
                val response = withContext(Dispatchers.IO) {
                    ilink.getUpdates(baseUrl, effectiveToken, syncBuf, timeoutMs)
                }
                val suggested = response["longpolling_timeout_ms"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                if (suggested != null && suggested > 0) timeoutMs = suggested
                val ret = weixinRetOf(response)
                val errcode = weixinErrcodeOf(response)
                if ((ret != null && ret != 0) || (errcode != null && errcode != 0)) {
                    if (weixinIsSessionExpired(response, ret, errcode)) {
                        Log.e(TAG, "Session expired; pausing for 10 minutes")
                        delay(WEIXIN_SESSION_EXPIRED_PAUSE_SECONDS * 1000)
                        consecutiveFailures = 0
                        continue
                    }
                    consecutiveFailures++
                    Log.w(
                        TAG, "getUpdates failed ret=$ret errcode=$errcode " +
                            "errmsg=${weixinErrmsgOf(response)} ($consecutiveFailures/$WEIXIN_MAX_CONSECUTIVE_FAILURES)"
                    )
                    consecutiveFailures = backoff(consecutiveFailures)
                    continue
                }
                consecutiveFailures = 0
                val msgs = runCatching {
                    response["msgs"]?.jsonArray?.mapNotNull { it as? JsonObject } ?: emptyList()
                }.getOrDefault(emptyList())
                for (message in msgs) {
                    scope.launch { processMessageSafe(message) }
                }
                val newBuf = response["get_updates_buf"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (newBuf.isNotEmpty() && newBuf != syncBuf) {
                    syncBuf = newBuf
                    withContext(Dispatchers.IO) {
                        weixinSaveSyncBuf(config.hermesHomeDir, config.accountId, syncBuf)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                consecutiveFailures++
                Log.e(TAG, "poll error ($consecutiveFailures/$WEIXIN_MAX_CONSECUTIVE_FAILURES): ${e.message}")
                consecutiveFailures = backoff(consecutiveFailures)
                if (consecutiveFailures == 0) {
                    // Poori streak: session recycle (asal `_recycle_poll_session`).
                    Log.w(TAG, "Recycling poll session after full failure streak")
                }
            }
        }
    }

    /** Asal poll `backoff()` — streak poori ho toh 30s, warna 2s; streak poori hone par 0 wapas. */
    private suspend fun backoff(consecutiveFailures: Int): Int {
        val streakDone = consecutiveFailures >= WEIXIN_MAX_CONSECUTIVE_FAILURES
        delay((if (streakDone) WEIXIN_BACKOFF_DELAY_SECONDS else WEIXIN_RETRY_DELAY_SECONDS) * 1000)
        return if (streakDone) 0 else consecutiveFailures
    }

    // -- Inbound ---------------------------------------------------------------

    private suspend fun processMessageSafe(message: JsonObject) {
        try {
            processMessage(message)
        } catch (e: Exception) {
            val from = message["from_user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            Log.e(TAG, "unhandled inbound error from=${weixinSafeId(from)}: ${e.message}")
        }
    }

    /**
     * Asal `_process_message` — apna message chhodo, dedup (id +
     * content fingerprint), DM/group gate, context_token save,
     * typing ticket fetch, media download, phir text batch ya
     * turant dispatch.
     */
    suspend fun processMessage(message: JsonObject) {
        val senderId = message["from_user_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val messageId = message["message_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (senderId.isEmpty() || senderId == config.accountId) return
        if (messageId.isNotEmpty() && !dedup.remember(messageId)) return
        val items = weixinItemList(message)
        val text = weixinExtractText(items)
        if (text.isNotEmpty()) {
            val fingerprint = "content:$senderId:${weixinMd5Hex(text.toByteArray(Charsets.UTF_8))}"
            if (!dedup.remember(fingerprint)) {
                Log.d(TAG, "Content-dedup: skipping duplicate message from ${weixinSafeId(senderId)}")
                return
            }
        }
        val (chatType, effectiveChatId) = weixinGuessChatType(message, config.accountId)
        if (chatType == "group") {
            if (!policy.isGroupAllowed(effectiveChatId)) return
        } else {
            if (!policy.isDmIntakeAllowed(senderId)) return
        }
        val contextToken = message["context_token"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (contextToken.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                tokenStore.set(config.accountId, senderId, contextToken)
            }
        }
        if (typingCache.get(senderId) == null) {
            scope.launch { fetchTypingTicket(senderId, contextToken.ifEmpty { null }) }
        }
        val mediaPaths = mutableListOf<String>()
        val mediaTypes = mutableListOf<String>()
        for (item in items) {
            collectMedia(item, mediaPaths, mediaTypes)
            val refItem = item["ref_msg"]?.jsonObject?.get("message_item") as? JsonObject
            if (refItem != null) collectMedia(refItem, mediaPaths, mediaTypes)
        }
        if (text.isEmpty() && mediaPaths.isEmpty()) return
        val event = buildWeixinInboundEvent(message, config.accountId, mediaPaths, mediaTypes) ?: return
        Log.i(
            TAG, "inbound from=${weixinSafeId(senderId)} type=${event.source.chatType} " +
                "media=${mediaPaths.size}"
        )
        if (event.type == WeixinInboundType.TEXT) {
            enqueueTextEvent(event)
        } else {
            dispatchToAgent(event)
        }
    }

    /** Asal `_collect_media` — item type ka spec ho toh download karo. */
    private suspend fun collectMedia(item: JsonObject, mediaPaths: MutableList<String>, mediaTypes: MutableList<String>) {
        val itemType = item["type"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return
        val spec = weixinInboundMediaSpec(itemType) ?: return
        val (path, mime) = downloadMedia(item, spec)
        if (path != null) {
            mediaPaths.add(path)
            mediaTypes.add(mime)
        }
    }

    /**
     * Asal `_download_media` — CDN se download + AES decrypt → cache
     * file. Voice hamesha download hota hai (Tencent STT par bharosa
     * nahi). `mediaCacheDir` null ho toh download skip (HermesApp ko
     * cache dir dena hai — pending wiring).
     */
    suspend fun downloadMedia(item: JsonObject, spec: WeixinInboundMediaSpec): Pair<String?, String> {
        val cacheDir = config.mediaCacheDir
        val payload = item[spec.itemKey]?.jsonObject ?: JsonObject(emptyMap())
        val media = payload["media"]?.jsonObject ?: JsonObject(emptyMap())
        val filename = payload["file_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: "document.bin"
        val mime = spec.mime ?: URLConnection.guessContentTypeFromName(filename) ?: "application/octet-stream"
        if (cacheDir == null) {
            Log.w(TAG, "${spec.label} download skipped: no mediaCacheDir (HermesApp wiring pending)")
            return null to mime
        }
        return try {
            var aesKeyB64 = media["aes_key"]?.jsonPrimitive?.contentOrNull
            if (spec.itemKey == "image_item") {
                // image_item ke saath raw hex `aeskey` bhi aa sakta hai.
                val hexKey = payload["aeskey"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                if (hexKey != null) aesKeyB64 = weixinHexAesKeyToB64(hexKey)
            }
            val encryptedParam = media["encrypt_query_param"]?.jsonPrimitive?.contentOrNull
            val fullUrl = media["full_url"]?.jsonPrimitive?.contentOrNull
            val data = withContext(Dispatchers.IO) {
                downloadAndDecryptMedia(encryptedParam, aesKeyB64, fullUrl, spec.timeoutSeconds)
            }
            val destName = when (spec.itemKey) {
                "image_item" -> "wx_${weixinMd5Hex(data).take(16)}.jpg"
                "video_item" -> "wx_${weixinMd5Hex(data).take(16)}.mp4"
                "voice_item" -> "wx_${weixinMd5Hex(data).take(16)}.silk"
                else -> "wx_${weixinMd5Hex(data).take(16)}_${filename.replace(Regex("[^A-Za-z0-9._-]"), "_")}"
            }
            val dest = File(cacheDir, destName)
            cacheDir.mkdirs()
            withContext(Dispatchers.IO) { dest.writeBytes(data) }
            dest.absolutePath to mime
        } catch (e: Exception) {
            Log.w(TAG, "${spec.label} download failed: ${e.message}")
            null to mime
        }
    }

    /** Asal `_download_and_decrypt_media` — encrypted param ya allowlisted full URL se. */
    fun downloadAndDecryptMedia(
        encryptedQueryParam: String?,
        aesKeyB64: String?,
        fullUrl: String?,
        timeoutSeconds: Double
    ): ByteArray {
        val url = when {
            !encryptedQueryParam.isNullOrEmpty() ->
                "${config.cdnBaseUrl.trimEnd('/')}/download?encrypted_query_param=" +
                    java.net.URLEncoder.encode(encryptedQueryParam, Charsets.UTF_8.name())
            !fullUrl.isNullOrEmpty() -> {
                weixinAssertCdnUrl(fullUrl)
                fullUrl
            }
            else -> throw RuntimeException("media item had neither encrypt_query_param nor full_url")
        }
        val raw = ilink.downloadBytes(url, timeoutSeconds)
        return if (!aesKeyB64.isNullOrEmpty()) weixinAes128EcbDecrypt(raw, weixinParseAesKey(aesKeyB64)) else raw
    }

    /** Asal `_fetch_typing_ticket` — `getconfig` se ticket lao, 600s cache karo. */
    suspend fun fetchTypingTicket(userId: String, contextToken: String?): String? {
        return try {
            val response = withContext(Dispatchers.IO) {
                ilink.getConfig(baseUrl, effectiveToken, userId, contextToken)
            }
            val ticket = response["typing_ticket"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (ticket.isNotEmpty()) {
                typingCache.set(userId, ticket)
                ticket
            } else null
        } catch (e: Exception) {
            Log.d(TAG, "getConfig failed for ${weixinSafeId(userId)}: ${e.message}")
            null
        }
    }

    /** Text batching — asal `_enqueue_text_event` (Telegram cadence, cap 2.0s). */
    private fun enqueueTextEvent(event: WeixinInboundEvent) {
        val key = event.sessionId
        val batch = textBatches.getOrPut(key) { mutableListOf() }
        synchronized(batch) { batch.add(event) }
        textBatchJobs[key]?.cancel()
        val delayMs = textBatchDelayFor(event)
        textBatchJobs[key] = scope.launch {
            delay(delayMs)
            flushTextBatch(key)
        }
    }

    /** Asal `_text_batch_delay_for` — chhota jaldi, lamba cap tak. */
    fun textBatchDelayFor(event: WeixinInboundEvent?): Long {
        val len = event?.text?.length ?: 0
        val seconds = when {
            len <= 320 -> 0.18
            len <= 1024 -> 0.24
            else -> config.textBatchDelaySeconds
        }
        return (seconds.coerceIn(0.08, 2.0) * 1000).toLong()
    }

    private suspend fun flushTextBatch(key: String) {
        val batch = textBatches.remove(key) ?: return
        val events = synchronized(batch) { batch.toList() }
        if (events.isEmpty()) return
        if (events.size == 1) {
            dispatchToAgent(events[0])
            return
        }
        val first = events[0]
        dispatchToAgent(first.copy(text = events.joinToString("\n") { it.text }))
    }

    /** Agent ko bhejo, jawab wapas usi chat me bhejo (asal `handle_message` → send). */
    private suspend fun dispatchToAgent(event: WeixinInboundEvent) {
        sendTyping(event.source.chatId)
        val reply = runCatching { onMessage(event) }.getOrNull()
        if (reply.isNullOrBlank()) return
        val result = send(event.source.chatId, reply)
        if (!result.success) {
            Log.w(TAG, "Jawab bhejna fail (chat ${event.source.chatId}): ${result.error}")
        }
    }

    /** Throwaway direct-send ke liye connect — poll loop nahi chalata, sirf send guard kholta hai. */
    fun connectForDirectSend() {
        if (effectiveToken.isBlank() || config.accountId.isBlank()) return
        state = WeixinConnectionState.CONNECTED
    }

    /** Pairing seam — HermesApp ke dispatch faisle ke liye (gate yaha nahi, `MessagingAuthorizer` me). */
    fun isPaired(userId: String): Boolean = pairingApproved?.invoke(userId) ?: true

    // -- Outbound --------------------------------------------------------------

    /** Asal `format_message` — normalize + 120-col wrap. */
    fun formatMessage(content: String?): String = weixinFormatMessage(content)

    /** Asal `_split_text` — delivery splitting. */
    fun splitText(content: String): List<String> =
        weixinSplitTextForDelivery(content, WEIXIN_MAX_MESSAGE_LENGTH, config.splitMultilineMessages)

    /** Rate-limit circuit me kitna cooldown bacha hai (seconds). */
    fun rateLimitCooldownRemainingSeconds(): Double {
        val until = rateLimitCircuitUntilNanos
        if (until == 0L) return 0.0
        return maxOf(0.0, (until - System.nanoTime()) / 1_000_000_000.0)
    }

    /** Asal `_record_rate_limit_event` — threshold paar ho toh circuit kholo. */
    private fun recordRateLimitEvent(): Boolean {
        val now = monotonicSeconds()
        rateLimitEvents.removeAll { it < now - config.rateLimitCircuitWindowSeconds }
        rateLimitEvents.add(now)
        if (rateLimitEvents.size < config.rateLimitCircuitThreshold) return false
        if (config.rateLimitCircuitOpenSeconds > 0) {
            val until = System.nanoTime() + (config.rateLimitCircuitOpenSeconds * 1_000_000_000).toLong()
            rateLimitCircuitUntilNanos = maxOf(rateLimitCircuitUntilNanos, until)
        }
        return rateLimitCooldownRemainingSeconds() > 0
    }

    /**
     * Asal `_send_text_chunk` — ek chunk, retry/backoff, adapter-wide
     * text gate ke andar. Stale session par ek baar tokenless re-send;
     * stale `-2` fail-fast (`_session_not_ready_error`); rate limit
     * par 3x backoff + circuit breaker.
     */
    suspend fun sendTextChunk(chatId: String, chunk: String, contextToken: String?, clientId: String) {
        sendTextGate.withLock {
            var token: String? = contextToken
            var retriedWithoutToken = false
            var attempt = 0
            var lastError: Exception? = null
            while (true) {
                if (rateLimitCooldownRemainingSeconds() > 0) {
                    throw RuntimeException(
                        "iLink sendmessage rate limited; cooldown active for " +
                            "%.1f".format(rateLimitCooldownRemainingSeconds()) + "s"
                    )
                }
                try {
                    val resp = withContext(Dispatchers.IO) {
                        ilink.sendMessageText(baseUrl, effectiveToken, chatId, chunk, token, clientId)
                    }
                    val ret = weixinRetOf(resp)
                    val errcode = weixinErrcodeOf(resp)
                    if ((ret != null && ret != 0) || (errcode != null && errcode != 0)) {
                        val errmsg = weixinErrmsgOf(resp)
                        if (weixinIsSessionExpired(resp, ret, errcode) && !retriedWithoutToken && token != null) {
                            retriedWithoutToken = true
                            token = null
                            tokenStore.drop(config.accountId, chatId)
                            Log.w(TAG, "session expired for ${weixinSafeId(chatId)}; retrying without context_token")
                            continue
                        }
                        if (weixinIsStaleSessionRet(ret, errcode, errmsg)) {
                            lastError = RuntimeException(weixinSessionNotReadyMessage(ret, errcode, errmsg))
                            break
                        }
                        if (ret != WEIXIN_RATE_LIMIT_ERRCODE && errcode != WEIXIN_RATE_LIMIT_ERRCODE) {
                            throw RuntimeException(
                                "iLink sendmessage error: ret=$ret errcode=$errcode errmsg=${errmsg.ifEmpty { "unknown error" }}"
                            )
                        }
                        lastError = RuntimeException(
                            "iLink sendmessage rate limited: ret=$ret errcode=$errcode errmsg=${errmsg.ifEmpty { "rate limited" }}"
                        )
                        if (recordRateLimitEvent()) {
                            lastError = RuntimeException(
                                "iLink sendmessage rate limited (ret=$ret errcode=$errcode " +
                                    "errmsg=${errmsg.ifEmpty { "rate limited" }}); " +
                                    "cooldown active for ${"%.1f".format(rateLimitCooldownRemainingSeconds())}s"
                            )
                            break
                        }
                        if (attempt >= config.sendChunkRetries) break
                        attempt++
                        val wait = config.sendChunkRetryDelaySeconds * 3
                        Log.w(TAG, "rate limited for ${weixinSafeId(chatId)}; backing off ${wait}s before retry")
                        delay((wait * 1000).toLong())
                        continue
                    }
                    rateLimitEvents.clear()
                    rateLimitCircuitUntilNanos = 0L
                    return
                } catch (e: Exception) {
                    lastError = e
                    if (attempt >= config.sendChunkRetries) break
                    attempt++
                    val wait = config.sendChunkRetryDelaySeconds * attempt
                    Log.w(TAG, "send chunk failed to=${weixinSafeId(chatId)} attempt=$attempt/${config.sendChunkRetries + 1}, retrying in ${wait}s: ${e.message}")
                    if (wait > 0) delay((wait * 1000).toLong())
                }
            }
            throw lastError ?: RuntimeException("iLink sendmessage failed")
        }
    }

    /**
     * Asal `send()` — text chunks (1.5s gap) + `MEDIA:`/local-file
     * extraction asal base class ka hai, jo native port me nahi hai:
     * yaha sirf text bheja jata hai; media ke liye
     * `sendImageFile` / `sendDocument` / `sendVideo` / `sendVoice`
     * seedha bulao (cron/direct path `sendWeixinDirect` dekho).
     */
    suspend fun send(chatId: String, content: String, replyTo: String? = null): WeixinSendResult {
        if (state != WeixinConnectionState.CONNECTED || effectiveToken.isBlank()) {
            return WeixinSendResult.failed("Not connected")
        }
        val contextToken = tokenStore.get(config.accountId, chatId)
        var lastMessageId: String? = null
        return try {
            val chunks = splitText(formatMessage(content)).filter { it.isNotBlank() }
            for ((idx, chunk) in chunks.withIndex()) {
                val clientId = weixinNewClientId()
                sendTextChunk(chatId, chunk, contextToken, clientId)
                lastMessageId = clientId
                if (idx < chunks.size - 1 && config.sendChunkDelaySeconds > 0) {
                    delay((config.sendChunkDelaySeconds * 1000).toLong())
                }
            }
            WeixinSendResult.ok(lastMessageId)
        } catch (e: Exception) {
            Log.e(TAG, "send failed to=${weixinSafeId(chatId)}: ${e.message}")
            WeixinSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Asal `get_chat_info`. */
    fun getChatInfo(chatId: String): Map<String, String> = mapOf(
        "name" to chatId,
        "type" to if (chatId.endsWith("@chatroom")) "group" else "dm",
        "chat_id" to chatId
    )

    // -- Typing ------------------------------------------------------------------

    /** Asal `_ensure_typing_ticket` — cache me ho toh wahi, warna `getconfig` se refresh. */
    private suspend fun ensureTypingTicket(chatId: String): String? {
        val cached = typingCache.get(chatId)
        if (cached != null) return cached
        if (state != WeixinConnectionState.CONNECTED || effectiveToken.isBlank()) return null
        return fetchTypingTicket(chatId, tokenStore.get(config.accountId, chatId))
    }

    /** Asal `_set_typing` — ticket na ho toh no-op (warna indicator hamesha dikhta rehta). */
    private suspend fun setTyping(chatId: String, status: Int, label: String) {
        val ticket = ensureTypingTicket(chatId) ?: return
        try {
            withContext(Dispatchers.IO) {
                ilink.sendTyping(baseUrl, effectiveToken, chatId, ticket, status)
            }
        } catch (e: Exception) {
            Log.d(TAG, "typing $label failed for ${weixinSafeId(chatId)}: ${e.message}")
        }
    }

    /** Asal `send_typing`. */
    suspend fun sendTyping(chatId: String) = setTyping(chatId, WEIXIN_TYPING_START, "start")

    /** Asal `stop_typing`. */
    suspend fun stopTyping(chatId: String) = setTyping(chatId, WEIXIN_TYPING_STOP, "stop")

    // -- Outbound media ------------------------------------------------------------

    /** Media item ka JSON — asal `_media_item` + `_ITEM_SHAPES`. */
    fun buildMediaItem(
        itemType: Int,
        encryptQueryParam: String,
        aesKeyForApi: String,
        ciphertextSize: Int,
        plaintextSize: Int,
        filename: String,
        rawfilemd5: String,
        playLength: Int = 0,
        encodeType: Int? = null,
        bitsPerSample: Int? = null,
        sampleRate: Int? = null,
        playtime: Int = 0
    ): JsonObject {
        val media = buildJsonObject {
            put("encrypt_query_param", encryptQueryParam)
            put("aes_key", aesKeyForApi)
            put("encrypt_type", 1)
        }
        val (key, fields) = when (itemType) {
            WEIXIN_ITEM_FILE -> "file_item" to buildJsonObject {
                put("file_name", filename)
                put("len", plaintextSize.toString())
            }
            WEIXIN_ITEM_IMAGE -> "image_item" to buildJsonObject {
                put("mid_size", ciphertextSize)
            }
            WEIXIN_ITEM_VIDEO -> "video_item" to buildJsonObject {
                put("video_size", ciphertextSize)
                put("play_length", playLength)
                put("video_md5", rawfilemd5)
            }
            WEIXIN_ITEM_VOICE -> "voice_item" to buildJsonObject {
                encodeType?.let { put("encode_type", it) }
                bitsPerSample?.let { put("bits_per_sample", it) }
                sampleRate?.let { put("sample_rate", it) }
                put("playtime", playtime)
            }
            else -> throw IllegalArgumentException("Unknown media item type $itemType")
        }
        val mergedFields = buildJsonObject {
            put("media", media)
            for ((k, v) in fields) put(k, v)
        }
        return buildJsonObject {
            put("type", itemType)
            put(key, mergedFields)
        }
    }

    /**
     * Asal `_send_file` — bytes padho, `getuploadurl` se URL lo,
     * AES encrypt karke CDN par POST karo, phir `sendmessage` se
     * item bhejo (caption ho toh pehle alag text item list).
     * Stale session par ek baar tokenless re-send (text chunk jaisa).
     */
    suspend fun sendFile(
        chatId: String,
        path: String,
        caption: String = "",
        forceFileAttachment: Boolean = false
    ): String {
        if (state != WeixinConnectionState.CONNECTED || effectiveToken.isBlank()) {
            throw RuntimeException("Not connected")
        }
        val file = File(path)
        val plaintext = withContext(Dispatchers.IO) { file.readBytes() }
        val mime = URLConnection.guessContentTypeFromName(path) ?: "application/octet-stream"
        val (mediaType, kind) = weixinOutboundMediaKind(path, mime, forceFileAttachment)
        val itemType = when (kind) {
            WeixinOutboundMediaKind.IMAGE -> WEIXIN_ITEM_IMAGE
            WeixinOutboundMediaKind.VIDEO -> WEIXIN_ITEM_VIDEO
            WeixinOutboundMediaKind.VOICE -> WEIXIN_ITEM_VOICE
            WeixinOutboundMediaKind.FILE -> WEIXIN_ITEM_FILE
        }
        val filekey = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val aesKey = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val rawsize = plaintext.size
        val rawfilemd5 = weixinMd5Hex(plaintext)
        val uploadResponse = withContext(Dispatchers.IO) {
            ilink.getUploadUrl(
                baseUrl, effectiveToken, chatId, mediaType, filekey,
                rawsize, rawfilemd5, weixinPaddedSize(rawsize), aesKey.joinToString("") { "%02x".format(it) }
            )
        }
        val uploadParam = uploadResponse["upload_param"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val ciphertext = weixinAes128EcbEncrypt(plaintext, aesKey)
        val uploadUrl = uploadResponse["upload_full_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: (if (uploadParam.isNotEmpty()) {
                "${config.cdnBaseUrl.trimEnd('/')}/upload?encrypted_query_param=" +
                    java.net.URLEncoder.encode(uploadParam, Charsets.UTF_8.name()) +
                    "&filekey=" + java.net.URLEncoder.encode(filekey, Charsets.UTF_8.name())
            } else "")
        if (uploadUrl.isEmpty()) {
            throw RuntimeException("getUploadUrl returned neither upload_param nor upload_full_url: $uploadResponse")
        }
        val encryptedQueryParam = withContext(Dispatchers.IO) {
            ilink.uploadCiphertext(ciphertext, uploadUrl)
        }
        var contextToken = tokenStore.get(config.accountId, chatId)
        val item = buildMediaItem(
            itemType = itemType,
            encryptQueryParam = encryptedQueryParam,
            aesKeyForApi = weixinAesKeyForApi(aesKey),
            ciphertextSize = ciphertext.size,
            plaintextSize = rawsize,
            filename = file.name,
            rawfilemd5 = rawfilemd5,
            encodeType = if (mediaType == WEIXIN_MEDIA_VOICE && path.endsWith(".silk")) WEIXIN_SILK_ENCODE_TYPE else null,
            bitsPerSample = if (mediaType == WEIXIN_MEDIA_VOICE && path.endsWith(".silk")) WEIXIN_SILK_BITS_PER_SAMPLE else null,
            sampleRate = if (mediaType == WEIXIN_MEDIA_VOICE && path.endsWith(".silk")) WEIXIN_SILK_SAMPLE_RATE else null
        )
        val itemLists = mutableListOf<List<JsonObject>>()
        if (caption.isNotEmpty()) {
            itemLists.add(
                listOf(
                    buildJsonObject {
                        put("type", WEIXIN_ITEM_TEXT)
                        put("text_item", buildJsonObject { put("text", formatMessage(caption)) })
                    }
                )
            )
        }
        itemLists.add(listOf(item))
        var lastMessageId = ""
        for (itemList in itemLists) {
            lastMessageId = weixinNewClientId()
            while (true) {
                val resp = withContext(Dispatchers.IO) {
                    ilink.sendItems(baseUrl, effectiveToken, chatId, itemList, contextToken, lastMessageId)
                }
                val ret = weixinRetOf(resp)
                val errcode = weixinErrcodeOf(resp)
                if (weixinIsOk(resp)) break
                if (weixinIsSessionExpired(resp, ret, errcode) && contextToken != null) {
                    contextToken = null
                    tokenStore.drop(config.accountId, chatId)
                    Log.w(TAG, "session expired for ${weixinSafeId(chatId)}; re-sending media without context_token")
                    continue
                }
                val errmsg = weixinErrmsgOf(resp)
                if (weixinIsStaleSessionRet(ret, errcode, errmsg)) {
                    throw RuntimeException(weixinSessionNotReadyMessage(ret, errcode, errmsg))
                }
                throw RuntimeException(
                    "iLink sendmessage error: ret=$ret errcode=$errcode errmsg=${errmsg.ifEmpty { "unknown error" }}"
                )
            }
        }
        return lastMessageId
    }

    private suspend fun sendFileResult(chatId: String, path: String, caption: String, label: String, forceFile: Boolean = false): WeixinSendResult {
        if (state != WeixinConnectionState.CONNECTED || effectiveToken.isBlank()) {
            return WeixinSendResult.failed("Not connected")
        }
        return try {
            WeixinSendResult.ok(sendFile(chatId, path, caption, forceFile))
        } catch (e: Exception) {
            Log.e(TAG, "$label failed to=${weixinSafeId(chatId)}: ${e.message}")
            WeixinSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Asal `send_document`. */
    suspend fun sendDocument(chatId: String, filePath: String, caption: String? = null): WeixinSendResult =
        sendFileResult(chatId, filePath, caption.orEmpty(), "send_document")

    /** Asal `send_video`. */
    suspend fun sendVideo(chatId: String, videoPath: String, caption: String? = null): WeixinSendResult =
        sendFileResult(chatId, videoPath, caption.orEmpty(), "send_video")

    /**
     * Asal `send_voice` — native voice bubble proven-working nahi hai
     * upstream; file attachment kam se kam play hota hai (`.silk` bhi).
     */
    suspend fun sendVoice(chatId: String, audioPath: String, caption: String? = null): WeixinSendResult =
        sendFileResult(
            chatId, audioPath,
            caption ?: "[voice message sent as file attachment]",
            "send_voice", forceFile = true
        )

    /** Asal `send_image_file` — image bhi document raaste se jata hai. */
    suspend fun sendImageFile(chatId: String, imagePath: String, caption: String? = null): WeixinSendResult =
        sendFileResult(chatId, imagePath, caption.orEmpty(), "send_image_file")

    /**
     * Asal `send_image` — URL ho toh download karke bhejo (sirf
     * allowlisted / safe URL; yaha SSRF ke liye CDN allowlist +
     * http/https check, asal `is_safe_url` ka chhota roop), phir
     * temp file hatao.
     */
    suspend fun sendImage(chatId: String, imageUrl: String, caption: String? = null): WeixinSendResult {
        val isRemote = imageUrl.startsWith("http://") || imageUrl.startsWith("https://")
        if (isRemote) {
            // Seedha download allowlisted host se hi (SSRF rokne ke liye).
            runCatching { weixinAssertCdnUrl(imageUrl) }.onFailure {
                return WeixinSendResult.failed("Blocked unsafe URL (SSRF protection): $imageUrl")
            }
        }
        val filePath: String = if (isRemote) {
            try {
                val data = withContext(Dispatchers.IO) {
                    ilink.downloadBytes(imageUrl, 30.0)
                }
                val suffix = imageUrl.substringBefore("?").substringAfterLast(".", ".bin")
                    .let { if (it.startsWith(".")) it else ".$it" }
                val tmp = withContext(Dispatchers.IO) {
                    File.createTempFile("wx_dl_", suffix).apply { writeBytes(data) }
                }
                tmp.absolutePath
            } catch (e: Exception) {
                return WeixinSendResult.failed(e.message ?: e.javaClass.simpleName)
            }
        } else {
            imageUrl.removePrefix("file://")
        }
        return try {
            sendDocument(chatId, filePath, caption.orEmpty())
        } finally {
            if (isRemote) runCatching { File(filePath).delete() }
        }
    }
}

/**
 * QR login — asal `qr_login(hermes_home, bot_type="3", timeout_seconds=480)`.
 *
 * Android par QR terminal par print nahi hota: `onQr(qrUrl, qrValue)`
 * callback se HermesApp QR dikhata hai (user ko WeChat se scan
 * karna hai — `qrcode_img_content` liteapp URL scan karo, bare hex
 * token nahi). `onStatus` progress batata hai ("wait" / "scaned" /
 * "expired" / "confirmed" / "timeout"). Kamyabi par credentials
 * wapas + account JSON save hota hai.
 */
suspend fun weixinQrLogin(
    hermesHomeDir: File?,
    ilink: WeixinIlinkClient = WeixinIlinkClient(),
    botType: String = WEIXIN_QR_DEFAULT_BOT_TYPE,
    timeoutSeconds: Long = WEIXIN_QR_DEFAULT_TIMEOUT_SECONDS,
    onQr: (qrUrl: String, qrValue: String) -> Unit = { _, _ -> },
    onStatus: (String) -> Unit = {}
): WeixinQrCredentials? {
    val (qrValue, qrUrl) = try {
        withContext(Dispatchers.IO) { ilink.fetchQr(botType) }
    } catch (e: Exception) {
        Log.e(TAG, "weixin: failed to fetch QR code: ${e.message}")
        return null
    }
    if (qrValue.isEmpty()) {
        Log.e(TAG, "weixin: QR response missing qrcode")
        return null
    }
    onQr(qrUrl, qrValue)
    val deadlineNanos = System.nanoTime() + timeoutSeconds * 1_000_000_000L
    var currentBaseUrl = WEIXIN_ILINK_BASE_URL
    var refreshCount = 0
    var currentQrValue = qrValue
    var currentQrUrl = qrUrl
    while (System.nanoTime() < deadlineNanos) {
        val statusResp = try {
            withContext(Dispatchers.IO) { ilink.qrStatus(currentBaseUrl, currentQrValue) }
        } catch (e: Exception) {
            Log.w(TAG, "weixin: QR poll error: ${e.message}")
            delay(WEIXIN_QR_POLL_INTERVAL_MS)
            continue
        }
        when (weixinQrStatusOf(statusResp["status"]?.jsonPrimitive?.contentOrNull)) {
            WeixinQrStatus.WAIT -> onStatus("wait")
            WeixinQrStatus.SCANNED -> onStatus("scaned")
            WeixinQrStatus.SCANNED_BUT_REDIRECT -> {
                val host = statusResp["redirect_host"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (host.isNotEmpty()) currentBaseUrl = "https://$host"
            }
            WeixinQrStatus.EXPIRED -> {
                refreshCount++
                if (refreshCount > WEIXIN_QR_MAX_REFRESH) {
                    onStatus("expired_refresh_exceeded")
                    return null
                }
                onStatus("expired_refreshing")
                try {
                    val refreshed = withContext(Dispatchers.IO) { ilink.fetchQr(botType) }
                    currentQrValue = refreshed.first
                    currentQrUrl = refreshed.second
                    onQr(currentQrUrl, currentQrValue)
                } catch (e: Exception) {
                    Log.e(TAG, "weixin: QR refresh failed: ${e.message}")
                    return null
                }
            }
            WeixinQrStatus.CONFIRMED -> {
                val creds = WeixinQrCredentials(
                    accountId = statusResp["ilink_bot_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    token = statusResp["bot_token"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    baseUrl = statusResp["baseurl"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotEmpty() } ?: WEIXIN_ILINK_BASE_URL,
                    userId = statusResp["ilink_user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                )
                if (creds.accountId.isEmpty() || creds.token.isEmpty()) {
                    Log.e(TAG, "weixin: QR confirmed but credential payload was incomplete")
                    return null
                }
                withContext(Dispatchers.IO) {
                    weixinSaveAccount(hermesHomeDir, creds.accountId, creds.token, creds.baseUrl, creds.userId)
                }
                onStatus("confirmed")
                return creds
            }
            WeixinQrStatus.UNKNOWN -> onStatus("unknown")
        }
        delay(WEIXIN_QR_POLL_INTERVAL_MS)
    }
    onStatus("timeout")
    return null
}

/**
 * One-shot send — asal `send_weixin_direct(extra, token, chat_id,
 * message, media_files)`: live adapter ka session reuse karo, warna
 * throwaway adapter banao. Cron / `send_message` tool ke liye.
 */
suspend fun sendWeixinDirect(
    extra: Map<String, Any?>,
    token: String?,
    chatId: String,
    message: String,
    mediaFiles: List<String> = emptyList(),
    hermesHomeDir: File? = null,
    mediaCacheDir: File? = null,
    ilink: WeixinIlinkClient = WeixinIlinkClient()
): WeixinDirectResult {
    val resolvedToken = (token ?: extra["token"]?.toString() ?: "").trim()
    if (resolvedToken.isEmpty()) {
        return WeixinDirectResult(false, error = "Weixin token missing. Configure WEIXIN_TOKEN or platforms.weixin.token.")
    }
    val accountId = (extra["account_id"]?.toString() ?: "").trim()
    if (accountId.isEmpty()) {
        return WeixinDirectResult(false, error = "Weixin account ID missing. Configure WEIXIN_ACCOUNT_ID or platforms.weixin.extra.account_id.")
    }
    val tokenStore = WeixinContextTokenStore(hermesHomeDir)
    tokenStore.restore(accountId)
    val contextToken = tokenStore.get(accountId, chatId)
    val live = WeixinLiveAdapters.get(resolvedToken)
    if (live != null && live.state == WeixinConnectionState.CONNECTED) {
        return deliverWeixinDirect(live, chatId, message, mediaFiles, contextToken)
    }
    val config = WeixinAdapterConfig.fromExtra(resolvedToken, extra)
        .copy(hermesHomeDir = hermesHomeDir, mediaCacheDir = mediaCacheDir)
    val adapter = WeixinAdapter(config, onMessage = { null }, ilink = ilink)
    // Throwaway adapter: poll loop nahi, sirf send path (state ko
    // CONNECTED mano taaki `send` ka guard pass ho).
    adapter.connectForDirectSend()
    return try {
        deliverWeixinDirect(adapter, chatId, message, mediaFiles, contextToken)
    } finally {
        adapter.disconnect()
    }
}

/** Asal `_deliver_direct` — text phir media, pehli galti par ruko. */
suspend fun deliverWeixinDirect(
    adapter: WeixinAdapter,
    chatId: String,
    message: String,
    mediaFiles: List<String>,
    contextToken: String?
): WeixinDirectResult {
    val cleaned = adapter.formatMessage(message)
    var lastResult: WeixinSendResult? = null
    if (cleaned.isNotEmpty()) {
        lastResult = adapter.send(chatId, cleaned)
        if (!lastResult.success) {
            return WeixinDirectResult(false, chatId = chatId, error = "Weixin send failed: ${lastResult.error}")
        }
    }
    for (mediaPath in mediaFiles) {
        val ext = mediaPath.substringAfterLast('.', "").lowercase()
        val sender: suspend (String, String) -> WeixinSendResult =
            if (".$ext" in WEIXIN_DIRECT_IMAGE_EXTS) {
                { c, p -> adapter.sendImageFile(c, p) }
            } else {
                { c, p -> adapter.sendDocument(c, p) }
            }
        lastResult = sender(chatId, mediaPath)
        if (!lastResult.success) {
            return WeixinDirectResult(false, chatId = chatId, error = "Weixin media send failed: ${lastResult.error}")
        }
    }
    return WeixinDirectResult(
        success = true,
        chatId = chatId,
        messageId = lastResult?.messageId,
        contextTokenUsed = !contextToken.isNullOrEmpty()
    )
}
