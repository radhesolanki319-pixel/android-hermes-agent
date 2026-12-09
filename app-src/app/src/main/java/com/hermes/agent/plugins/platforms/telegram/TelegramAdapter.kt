package com.hermes.agent.plugins.platforms.telegram

import android.util.Log
import com.hermes.agent.tools.normalizeTelegramChatId
import com.hermes.agent.tools.truncateMessage
import com.hermes.agent.tools.utf16Len
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Telegram adapter — asal `plugins/platforms/telegram/adapter.py`
// (`TelegramAdapter`, 7319 lines) ka Android roop.
//
// Asal PTB (python-telegram-bot) par chalta hai; Android par koi PTB
// nahi — Bot API seedha OkHttp se chalti hai (`TelegramApiClient`).
// Connection ke do mode asal jaise hi:
//  - Polling (default): `getUpdates` long poll, 409 conflict par
//    recovery, stall watchdog, heartbeat.
//  - Webhook: sirf jab user ne public URL + secret diya ho; phone par
//    public endpoint nahi hota, isliye webhook server mode Android
//    par nahi chalta — `handleWebhookUpdate(json)` entry point hai
//    (aane wale relay ke liye), secret ke bina update mana hota hai.
//
// Android form: polling loop foreground service ke andar chalta hai
// (`HermesService` jaisi service se `start()` bulaya jata hai);
// WorkManager long-poll ke liye sahi nahi (15-min floor, doze).
// Token sirf Keystore/config se aata hai — kabhi code me nahi.

/** Text batch default delay — asal `_TEXT_BATCH_DEFAULT_DELAY_S` 0.3s. */
const val TELEGRAM_TEXT_BATCH_DEFAULT_DELAY_SECONDS = 0.3

/** Text batch max delay — asal cap (base class) 2.0s. */
const val TELEGRAM_TEXT_BATCH_MAX_DELAY_SECONDS = 2.0

/** Media group/album wait — asal `MEDIA_GROUP_WAIT_SECONDS` 0.8s. */
const val TELEGRAM_MEDIA_GROUP_WAIT_SECONDS = 0.8

/** Polling stall timeout — asal `_POLLING_STALL_TIMEOUT` 150s. */
const val TELEGRAM_POLLING_STALL_TIMEOUT_SECONDS = 150L

/** Heartbeat interval — asal 90s (getMe probe, CLOSE-WAIT pakdo). */
const val TELEGRAM_HEARTBEAT_INTERVAL_SECONDS = 90L

/** Max concurrent updates — asal `DEFAULT_MAX_CONCURRENT_UPDATES` 32. */
const val TELEGRAM_MAX_CONCURRENT_UPDATES = 32

/** Update receipt TTL — asal 24h (Bot API unconfirmed update itne hi rakhta hai). */
const val TELEGRAM_UPDATE_RECEIPT_TTL_SECONDS = 24L * 60 * 60

/** Seen update-id cap — asal `_SEEN_CAP` 4096. */
const val TELEGRAM_SEEN_UPDATE_IDS_CAP = 4096

/** Typing cooldown — asal default 30s. */
const val TELEGRAM_TYPING_COOLDOWN_SECONDS = 30.0

/** Reconnect wait — asal `_RECONNECT_WAIT_SECONDS` 15s. */
const val TELEGRAM_RECONNECT_WAIT_SECONDS = 15.0

/** Adapter config — asal `PlatformConfig.extra` + env wale keys. */
data class TelegramAdapterConfig(
    /** Bot token — Keystore/config se; kabhi code me nahi likha jata. */
    val token: String,
    /** Custom Bot API base URL (local telegram-bot-api); null = api.telegram.org. */
    val baseUrl: String? = null,
    val localMode: Boolean = false,
    /** Allowlist — `TELEGRAM_ALLOWED_USERS` CSV; null = koi allowlist nahi. */
    val allowedUsersCsv: String? = null,
    val allowAllUsers: Boolean = false,
    /** Cron/notification delivery ka default chat. */
    val homeChannel: String? = null,
    /** Webhook mode — URL + secret dono chahiye (secret ke bina fail-closed). */
    val webhookUrl: String? = null,
    val webhookPort: Int = 8443,
    val webhookHost: String = "",
    val webhookSecret: String? = null,
    /** Cold boot par purani queue chhodo (asal default True). */
    val dropPendingOnColdBoot: Boolean = true,
    /** Group me @mention zaroori (asal default True). */
    val requireMention: Boolean = true,
    val allowedChats: Set<String> = emptySet(),
    val freeResponseChats: Set<String> = emptySet(),
    val freeResponseTopics: Set<String> = emptySet(),
    val guestMode: Boolean = false,
    val exclusiveBotMentions: Boolean = false,
    val botsRequireMention: Boolean = true,
    val ignoredThreads: Set<Long> = emptySet(),
    /** Wake words (regex). */
    val mentionPatterns: List<Regex> = emptyList(),
    /** DM topics — `{chat_id, topic_name}` (config se). */
    val dmTopics: List<Map<String, Any?>> = emptyList(),
    /** Notifications: "important" (default) ya "all". */
    val notificationsMode: String = "important",
    val disableLinkPreviews: Boolean = false,
    val typingCooldownSeconds: Double = TELEGRAM_TYPING_COOLDOWN_SECONDS,
    /** Status indicator — bot short description Online/Offline (opt-in). */
    val statusIndicator: Boolean = false,
    /** Media download dir — null = cache dir (HermesApp deta hai). */
    val mediaCacheDir: File? = null,
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.telegram`
         * section + Keystore token se banata hai.
         */
        fun fromExtra(token: String, extra: Map<String, Any?>): TelegramAdapterConfig {
            fun bool(key: String, default: Boolean): Boolean =
                (extra[key] as? Boolean) ?: (extra[key]?.toString()?.toBooleanStrictOrNull() ?: default)
            fun strSet(key: String): Set<String> =
                (extra[key] as? Collection<*>)?.mapNotNull { it?.toString() }?.toSet()
                    ?: (extra[key] as? String)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
                    ?: emptySet()
            fun longSet(key: String): Set<Long> =
                (extra[key] as? Collection<*>)?.mapNotNull { it?.toString()?.toLongOrNull() }?.toSet()
                    ?: emptySet()
            return TelegramAdapterConfig(
                token = token,
                baseUrl = extra["base_url"]?.toString(),
                localMode = bool("local_mode", false),
                allowedUsersCsv = extra["allowed_users"]?.toString()
                    ?: extra["TELEGRAM_ALLOWED_USERS"]?.toString(),
                allowAllUsers = bool("allow_all_users", false),
                homeChannel = extra["home_channel"]?.toString(),
                webhookUrl = extra["webhook_url"]?.toString(),
                webhookPort = extra["webhook_port"]?.toString()?.toIntOrNull() ?: 8443,
                webhookHost = extra["webhook_host"]?.toString().orEmpty(),
                webhookSecret = extra["webhook_secret"]?.toString(),
                dropPendingOnColdBoot = bool("drop_pending_on_cold_boot", true),
                requireMention = bool("require_mention", true),
                allowedChats = strSet("allowed_chats"),
                freeResponseChats = strSet("free_response_chats"),
                freeResponseTopics = strSet("free_response_topics"),
                guestMode = bool("guest_mode", false),
                exclusiveBotMentions = bool("exclusive_bot_mentions", false),
                botsRequireMention = bool("bots_require_mention", true),
                ignoredThreads = longSet("ignored_threads"),
                mentionPatterns = (extra["mention_patterns"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.mapNotNull { runCatching { Regex(it) }.getOrNull() }
                    ?: emptyList(),
                dmTopics = (extra["dm_topics"] as? Collection<*>)
                    ?.mapNotNull { it as? Map<String, Any?> } ?: emptyList(),
                notificationsMode = extra["notifications"]?.toString() ?: "important",
                disableLinkPreviews = bool("disable_link_previews", false),
                typingCooldownSeconds = extra["typing_cooldown_seconds"]?.toString()?.toDoubleOrNull()
                    ?.coerceIn(1.0, 300.0) ?: TELEGRAM_TYPING_COOLDOWN_SECONDS,
                statusIndicator = bool("status_indicator", false),
                extra = extra
            )
        }
    }
}

/** Adapter haal — gateway ko dikhta hai. */
enum class TelegramConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/**
 * Telegram adapter.
 *
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation(sessionId, text)` se jodta hai aur
 *   `TurnResult.finalMessage.content` wapas deta hai). Null matlab
 *   jawab nahi (observed-only message).
 * @param receiptsDir update receipts file ki jagah (Hermes home).
 * @param httpClient custom OkHttp (fallback DNS ke liye) — null =
 *   default client.
 */
class TelegramAdapter(
    private val config: TelegramAdapterConfig,
    private val onMessage: suspend (TelegramInboundEvent) -> String?,
    private val receiptsDir: File? = null,
    httpClient: okhttp3.OkHttpClient? = null
) {
    private val client: TelegramApiClient = TelegramApiClient(
        token = config.token,
        baseUrl = config.baseUrl,
        http = httpClient ?: defaultTelegramHttpClient()
    )
    val sender: TelegramSender = TelegramSender(client, config.disableLinkPreviews)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollingJob: Job? = null
    private var heartbeatJob: Job? = null
    private var webhookMode = false

    @Volatile var state: TelegramConnectionState = TelegramConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private var botUser: TelegramUser? = null
    private var botUsername: String = ""
    private var botId: Long? = null

    /** Update admission — asal `update_admission.py`. */
    private val seenUpdateIds = LinkedHashMap<String, Long>()
    private val seenLock = Mutex()
    private var nextOffset: Long? = null
    private var receiptsLoadedForBot: Long? = null
    private var lastPollProgressMillis: Long = 0
    private var conflictCount = 0
    private var networkErrorCount = 0

    /** Per-chat FIFO — asal `PerChatUpdateProcessor` (chat ke andar FIFO, chat ke beech concurrent). */
    private val chatTails = ConcurrentHashMap<Long, Mutex>()
    private val chatQueueJobs = ConcurrentHashMap<Long, Job>()

    /** Text batching — asal `_enqueue_text_event` / `_flush_text_batch`. */
    private val textBatches = ConcurrentHashMap<String, MutableList<TelegramInboundEvent>>()
    private val textBatchJobs = ConcurrentHashMap<String, Job>()

    /** Media-group batching — asal `_queue_media_group_event` (0.8s). */
    private val mediaGroupEvents = ConcurrentHashMap<String, TelegramInboundEvent>()
    private val mediaGroupJobs = ConcurrentHashMap<String, Job>()

    /** Held inbound — disconnect me roke hue events. */
    private val heldInbound = TelegramHeldInbound(
        scope = scope,
        dispatch = { event -> dispatchToAgent(event) },
        isPermanentFatal = { state == TelegramConnectionState.FATAL },
        shouldDropDelayed = { false }
    )

    private val typingCooldownUntil = ConcurrentHashMap<String, Long>()
    private val statusMessageIds = ConcurrentHashMap<String, String>()

    // -- Connection -------------------------------------------------------

    /**
     * Asal `connect()` — polling ya webhook (URL set ho toh). Webhook
     * ke liye secret LAZMI hai (GHSA-3vpc-7q5r-276h) — bina secret
     * start hi nahi hota. Token na ho toh fatal.
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        state = TelegramConnectionState.CONNECTING
        if (config.token.isBlank()) {
            setFatal("missing_credentials", "No bot token configured", retryable = false)
            return false
        }
        // Pehle getMe — token sahi hai ya nahi, yahi batata hai.
        val me = withTimeoutOrNull(15_000) { client.getMe() }
        if (me == null) {
            setFatal("telegram_auth_error", "Telegram bot token rejected ya network fail", retryable = true)
            Log.e("TelegramAdapter", "getMe fail — token/network dekho")
            state = TelegramConnectionState.DISCONNECTED
            return false
        }
        botUser = me
        botUsername = me.username.orEmpty()
        botId = me.id
        loadReceipts(me.id)
        if (!config.webhookUrl.isNullOrBlank()) {
            return startWebhookMode(config.webhookUrl, isReconnect)
        }
        return startPollingMode(isReconnect)
    }

    private suspend fun startPollingMode(isReconnect: Boolean): Boolean {
        // Purana webhook hatao — warna getUpdates 409 deta hai.
        runCatching { client.deleteWebhook(dropPending = false) }
        webhookMode = false
        lastPollProgressMillis = System.currentTimeMillis()
        pollingJob = scope.launch { pollingLoop(dropPending = config.dropPendingOnColdBoot && !isReconnect) }
        heartbeatJob = scope.launch { heartbeatLoop() }
        state = TelegramConnectionState.CONNECTED
        Log.w("TelegramAdapter", "Connected to Telegram (polling mode)")
        return true
    }

    /**
     * Webhook mode — Android par server nahi chalta (phone ka public
     * HTTPS endpoint nahi hota). Yahan sirf Telegram par webhook
     * register hota hai; updates `handleWebhookUpdate` se aate hain
     * (public relay / gateway ke through). Secret ke bina mana.
     */
    private suspend fun startWebhookMode(webhookUrl: String, isReconnect: Boolean): Boolean {
        val secret = config.webhookSecret?.trim().orEmpty()
        if (secret.isEmpty()) {
            setFatal(
                "missing_webhook_secret",
                "TELEGRAM_WEBHOOK_SECRET is required when TELEGRAM_WEBHOOK_URL is set.",
                retryable = false
            )
            return false
        }
        val ok = client.setWebhook(webhookUrl, secret, dropPending = config.dropPendingOnColdBoot && !isReconnect)
        if (!ok) {
            setFatal("telegram_webhook_error", "setWebhook fail", retryable = true)
            return false
        }
        webhookMode = true
        state = TelegramConnectionState.CONNECTED
        Log.w("TelegramAdapter", "Connected to Telegram (webhook mode: $webhookUrl)")
        return true
    }

    /** Webhook se aaya update — secret check caller karta hai (gateway route). */
    suspend fun handleWebhookUpdate(update: TelegramUpdate) {
        if (state == TelegramConnectionState.FATAL) return
        if (!admitUpdate(update.updateId)) return
        dispatchUpdate(update)
    }

    /** Asal `disconnect()` — polling band, held events roko, jobs cancel. */
    fun disconnect() {
        pollingJob?.cancel()
        heartbeatJob?.cancel()
        pollingJob = null
        heartbeatJob = null
        for (job in textBatchJobs.values) job.cancel()
        for (job in mediaGroupJobs.values) job.cancel()
        textBatchJobs.clear()
        mediaGroupJobs.clear()
        state = TelegramConnectionState.DISCONNECTED
        if (config.statusIndicator) {
            scope.launch { runCatching { client.call("setMyShortDescription", mapOf("short_description" to "Offline")) } }
        }
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    private fun setFatal(code: String, message: String, retryable: Boolean) {
        fatalError = "$code: $message"
        if (!retryable) state = TelegramConnectionState.FATAL
        Log.e("TelegramAdapter", "Fatal [$code]: ${client.redact(message)}")
    }

    // -- Polling ----------------------------------------------------------

    /**
     * Polling loop — asal `_start_polling_mode` + resilient restart.
     * 409 (doosri jagah polling) par turant retry nahi — backoff ke
     * saath recovery; network galti par bhi backoff. Stall (150s bina
     * progress) par loop dobara shuru hota hai.
     */
    private suspend fun pollingLoop(dropPending: Boolean) {
        var dropPendingOnce = dropPending
        while (state != TelegramConnectionState.FATAL) {
            try {
                val updates = client.getUpdates(offset = nextOffset, dropPending = dropPendingOnce)
                dropPendingOnce = false
                lastPollProgressMillis = System.currentTimeMillis()
                conflictCount = 0
                networkErrorCount = 0
                if (state == TelegramConnectionState.DEGRADED) state = TelegramConnectionState.CONNECTED
                for (update in updates) {
                    if (!admitUpdate(update.updateId)) continue
                    nextOffset = update.updateId + 1
                    dispatchUpdate(update)
                }
                heldInbound.scheduleRedispatch()
            } catch (e: TelegramPollingException) {
                val error = e.error
                if (error.isConflict) {
                    conflictCount++
                    Log.w("TelegramAdapter", "Polling conflict (409) #$conflictCount — doosri jagah polling chal rahi hai")
                    // PTB retry loop jaisa overlap na ho — backoff badhao.
                    delay(minOf(5_000L * conflictCount, 60_000L))
                } else if (error.isAuthError) {
                    setFatal("telegram_auth_error", "Telegram bot token rejected: ${error.description}", retryable = false)
                    return
                } else {
                    networkErrorCount++
                    state = TelegramConnectionState.DEGRADED
                    Log.w("TelegramAdapter", "Polling network galti #$networkErrorCount: ${client.redact(error.description)}")
                    delay(minOf(2_000L * networkErrorCount, 30_000L))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                networkErrorCount++
                Log.w("TelegramAdapter", "Polling galti: ${client.redact(e.message ?: e.javaClass.simpleName)}")
                delay(minOf(2_000L * networkErrorCount, 30_000L))
            }
            // Stall watchdog — 150s bina progress.
            if (System.currentTimeMillis() - lastPollProgressMillis > TELEGRAM_POLLING_STALL_TIMEOUT_SECONDS * 1000) {
                Log.w("TelegramAdapter", "Polling stall (${TELEGRAM_POLLING_STALL_TIMEOUT_SECONDS}s bina progress) — loop dobara")
                lastPollProgressMillis = System.currentTimeMillis()
            }
        }
    }

    /**
     * Heartbeat — asal `_polling_heartbeat_loop` (90s): getMe probe se
     * CLOSE-WAIT wale wedged socket pakdo; fail ho toh degraded.
     */
    private suspend fun heartbeatLoop() {
        while (state != TelegramConnectionState.FATAL) {
            delay(TELEGRAM_HEARTBEAT_INTERVAL_SECONDS * 1000)
            if (state == TelegramConnectionState.DISCONNECTED) return
            val me = withTimeoutOrNull(15_000) { client.getMe() }
            if (me == null) {
                state = TelegramConnectionState.DEGRADED
                Log.w("TelegramAdapter", "Heartbeat probe fail — send path degraded")
            } else {
                botUsername = me.username.orEmpty()
                botId = me.id
                if (state == TelegramConnectionState.DEGRADED) state = TelegramConnectionState.CONNECTED
            }
        }
    }

    // -- Update admission -------------------------------------------------

    /**
     * Asal `update_admission.py` — update ko ek hi baar lo. Memory cap
     * 4096; receipt file se restart ke baad bhi dobara nahi lo (24h TTL).
     */
    suspend fun admitUpdate(updateId: Long): Boolean {
        val bot = botId ?: return true
        val key = "$bot:$updateId"
        val admitted = seenLock.withLock {
            if (seenUpdateIds.containsKey(key)) {
                false
            } else {
                while (seenUpdateIds.size >= TELEGRAM_SEEN_UPDATE_IDS_CAP) {
                    seenUpdateIds.remove(seenUpdateIds.keys.first())
                }
                seenUpdateIds[key] = System.currentTimeMillis()
                true
            }
        }
        if (admitted) persistReceiptsAsync(bot)
        return admitted
    }

    private fun receiptsFile(botId: Long): File? =
        receiptsDir?.let { File(it, "telegram_update_receipts_$botId.json") }

    private fun loadReceipts(botId: Long) {
        if (receiptsLoadedForBot == botId) return
        receiptsLoadedForBot = botId
        val file = receiptsFile(botId) ?: return
        if (!file.exists()) return
        try {
            val root = TelegramJson.parseToJsonElement(file.readText())
                as? JsonObject ?: return
            val ids = root["update_ids"] as? JsonObject ?: return
            val cutoff = System.currentTimeMillis() - TELEGRAM_UPDATE_RECEIPT_TTL_SECONDS * 1000
            for ((uid, tsEl) in ids) {
                val ts = tsEl.jsonPrimitive.contentOrNull?.toDoubleOrNull()?.times(1000)?.toLong() ?: continue
                if (ts <= cutoff) continue
                seenUpdateIds["$botId:$uid"] = ts
            }
        } catch (e: Exception) {
            Log.w("TelegramAdapter", "Update receipts padhna fail: ${e.message}")
        }
    }

    private fun persistReceiptsAsync(botId: Long) {
        val file = receiptsFile(botId) ?: return
        scope.launch {
            try {
                val cutoff = System.currentTimeMillis() - TELEGRAM_UPDATE_RECEIPT_TTL_SECONDS * 1000
                val ids = buildJsonObject {
                    for ((key, ts) in seenUpdateIds) {
                        if (!key.startsWith("$botId:")) continue
                        if (ts <= cutoff) continue
                        put(key.removePrefix("$botId:"), ts / 1000.0)
                    }
                }
                file.parentFile?.mkdirs()
                file.writeText(
                    TelegramJson.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject { put("update_ids", ids) }
                    )
                )
            } catch (e: Exception) {
                Log.w("TelegramAdapter", "Update receipts likhna fail: ${e.message}")
            }
        }
    }

    // -- Dispatch ---------------------------------------------------------

    /** Update ko handler me bhejo — asal `_register_handlers` ka kram. */
    private suspend fun dispatchUpdate(update: TelegramUpdate) {
        when (update.kind()) {
            TelegramUpdateKind.CALLBACK -> update.callbackQuery?.let { handleCallbackQuery(update, it) }
            TelegramUpdateKind.INLINE_QUERY -> update.inlineQuery?.let { handleInlineQuery(update, it) }
            TelegramUpdateKind.REACTION -> Unit // reaction event — auth ke baad observe-only
            TelegramUpdateKind.EDITED -> update.effectiveMessage?.let { msg ->
                handleMessageLike(update, msg, TelegramInboundType.EDITED)
            }
            else -> update.effectiveMessage?.let { msg -> handleMessageLike(update, msg, null) }
        }
    }

    /**
     * Asal `_handle_text_message` / `_handle_command` /
     * `_handle_media_message` / `_handle_location_message` ka ek roop:
     * auth pehle, phir gate/observe, phir batching ya dispatch.
     */
    private suspend fun handleMessageLike(update: TelegramUpdate, msg: TelegramMessage, forcedType: TelegramInboundType?) {
        val isGroup = msg.chat.type.lowercase() in setOf("group", "supergroup")
        val userId = msg.from?.id?.toString()
        val chatType = normalizeTelegramChatType(msg.chat, msg.chat.isForum)
        // Auth — pehle, batching/transcript/agent se pehle.
        val auth = telegramAuthorizeUser(
            userId = userId,
            chatType = chatType,
            allowedUsersCsv = config.allowedUsersCsv,
            allowAllUsers = config.allowAllUsers,
            unauthorizedDmBehavior = config.extra["unauthorized_dm_behavior"]?.toString() ?: "ignore"
        )
        if (auth == TelegramAuthDecision.Denied) {
            Log.w("TelegramAdapter", "Blocked user $userId (chat ${msg.chat.id})")
            return
        }
        // Group trigger gate.
        val triggerConfig = TelegramTriggerConfig(
            requireMention = config.requireMention,
            freeResponseChats = config.freeResponseChats,
            freeResponseTopics = config.freeResponseTopics,
            guestMode = config.guestMode,
            exclusiveBotMentions = config.exclusiveBotMentions,
            botsRequireMention = config.botsRequireMention,
            allowedChats = config.allowedChats,
            ignoredThreads = config.ignoredThreads,
            mentionPatterns = config.mentionPatterns
        )
        val kind = update.kind()
        val isCommand = kind == TelegramUpdateKind.COMMAND
        if (!telegramShouldProcessMessage(msg, isGroup, botUsername, botId, isCommand, triggerConfig)) return
        val type = forcedType ?: when (kind) {
            TelegramUpdateKind.COMMAND -> TelegramInboundType.COMMAND
            TelegramUpdateKind.MEDIA -> TelegramInboundType.MEDIA
            TelegramUpdateKind.LOCATION -> TelegramInboundType.LOCATION
            else -> TelegramInboundType.TEXT
        }
        val event = buildTelegramInboundEvent(msg, type, update.updateId, botUsername)
        // Trigger text saaf karo (apna @handle hatao).
        val mentionsOthers = telegramMentionsOtherParticipants(msg, botUsername)
        val cleanText = telegramCleanTriggerText(event.text, botUsername, isGroup, mentionsOthers)
        val cleanEvent = event.copy(text = cleanText ?: event.text)
        // Media group (album) — 0.8s jodo, ek event banao.
        val mediaGroupId = msg.mediaGroupId
        if (mediaGroupId != null && type == TelegramInboundType.MEDIA) {
            enqueueMediaGroup(mediaGroupId, cleanEvent)
            return
        }
        // Lamba command paste (≥4000) text batching se jata hai.
        if (type == TelegramInboundType.COMMAND && (cleanEvent.text.length) >= TELEGRAM_SPLIT_THRESHOLD) {
            enqueueTextEvent(cleanEvent)
            return
        }
        // Text — client-split tukde ek event me jodo (asal batching).
        if (type == TelegramInboundType.TEXT) {
            enqueueTextEvent(cleanEvent)
            return
        }
        // Media/location — turant dispatch (media download ke saath).
        dispatchWithMedia(cleanEvent)
    }

    /** Text batching — asal `_enqueue_text_event` (180/240ms, cap 0.3s). */
    private fun enqueueTextEvent(event: TelegramInboundEvent) {
        val key = "${event.source.chatId}:${event.source.threadId ?: ""}"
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
    fun textBatchDelayFor(event: TelegramInboundEvent?): Long {
        val len = event?.text?.length ?: 0
        val seconds = when {
            len <= 320 -> 0.18
            len <= 1024 -> 0.24
            else -> TELEGRAM_TEXT_BATCH_DEFAULT_DELAY_SECONDS
        }
        return (seconds.coerceIn(0.08, TELEGRAM_TEXT_BATCH_MAX_DELAY_SECONDS) * 1000).toLong()
    }

    private suspend fun flushTextBatch(key: String) {
        val batch = textBatches.remove(key) ?: return
        val events = synchronized(batch) { batch.toList() }
        if (events.isEmpty()) return
        if (events.size == 1) {
            dispatchWithMedia(events[0])
            return
        }
        // Tukde jodo — ek hi turn (asal `_merge_into_pending`).
        val first = events[0]
        val mergedText = events.joinToString("\n") { it.text }
        dispatchWithMedia(first.copy(text = mergedText))
    }

    /** Media group — asal `_queue_media_group_event` (0.8s). */
    private fun enqueueMediaGroup(mediaGroupId: String, event: TelegramInboundEvent) {
        mediaGroupEvents[mediaGroupId] = event
        mediaGroupJobs[mediaGroupId]?.cancel()
        mediaGroupJobs[mediaGroupId] = scope.launch {
            delay((TELEGRAM_MEDIA_GROUP_WAIT_SECONDS * 1000).toLong())
            val merged = mediaGroupEvents.remove(mediaGroupId) ?: return@launch
            dispatchWithMedia(merged)
        }
    }

    /**
     * Media download karo (vision ke liye) phir dispatch — asal
     * `_download_observed_media` / `_cache_observed_media`.
     */
    private suspend fun dispatchWithMedia(event: TelegramInboundEvent) {
        var finalEvent = event
        val msg = event.rawMessage
        val fileId = when {
            msg.photo.isNotEmpty() -> msg.photo.maxByOrNull { it.fileSize ?: 0 }?.fileId
            msg.video != null -> mediaFileId(msg.video, "file_id")
            msg.document != null -> mediaFileId(msg.document, "file_id")
            msg.voice != null -> mediaFileId(msg.voice, "file_id")
            msg.audio != null -> mediaFileId(msg.audio, "file_id")
            else -> null
        }
        if (fileId != null) {
            val path = downloadObservedMedia(fileId, msg.mediaKind ?: "file")
            if (path != null) {
                finalEvent = event.copy(
                    mediaPaths = listOf(path),
                    mediaTypes = listOf(msg.mediaKind ?: "file")
                )
            }
        }
        dispatchToAgent(finalEvent)
    }

    private fun mediaFileId(obj: JsonObject, key: String): String? =
        obj[key]?.jsonPrimitive?.contentOrNull

    /** Observed media download — 20MB cap (public API) / 2GB (local). */
    private suspend fun downloadObservedMedia(fileId: String, kind: String): String? {
        val dir = config.mediaCacheDir ?: return null
        val filePath = client.getFilePath(fileId) ?: return null
        val ext = when (kind) {
            "photo" -> ".jpg"
            "video" -> ".mp4"
            "voice", "audio" -> ".ogg"
            else -> ".bin"
        }
        val dest = File(dir, "tg_${fileId.take(24)}$ext")
        if (dest.exists()) return dest.absolutePath
        val maxBytes = if (config.baseUrl != null) TELEGRAM_LOCAL_GET_FILE_MAX_BYTES
        else TELEGRAM_PUBLIC_GET_FILE_MAX_BYTES
        val ok = withTimeoutOrNull(60_000) {
            kotlinx.coroutines.withContext(Dispatchers.IO) { client.downloadFile(filePath, dest, maxBytes) }
        } ?: false
        if (!ok) {
            runCatching { dest.delete() }
            return null
        }
        return dest.absolutePath
    }

    /**
     * Per-chat FIFO dispatch — asal `PerChatUpdateProcessor`: chat ke
     * beech concurrent, ek chat ke andar FIFO. Agent ka jawab wapas
     * usi chat me bheja jata hai.
     */
    private suspend fun dispatchToAgent(event: TelegramInboundEvent) {
        val chatKey = event.source.chatId.toLongOrNull() ?: event.source.chatId.hashCode().toLong()
        val tail = chatTails.getOrPut(chatKey) { Mutex() }
        val job = scope.launch {
            tail.withLock {
                sendTypingWithCooldown(event)
                val reply = runCatching { onMessage(event) }.getOrNull()
                if (reply.isNullOrBlank()) return@withLock
                val threadId = event.source.threadId?.toLongOrNull()
                val result = sender.send(
                    chatId = normalizeTelegramChatId(event.source.chatId),
                    content = reply,
                    replyToMessageId = event.source.messageId.toLongOrNull(),
                    messageThreadId = threadId
                )
                if (!result.success) {
                    Log.w("TelegramAdapter", "Jawab bhejna fail (chat ${event.source.chatId}): ${result.error}")
                }
            }
        }
        chatQueueJobs[chatKey] = job
        // Max 32 concurrent — purane khatm hone ka intezaar nahi (asal cap).
        if (chatQueueJobs.size > TELEGRAM_MAX_CONCURRENT_UPDATES) {
            chatQueueJobs.entries.firstOrNull { it.value.isCompleted }?.let { chatQueueJobs.remove(it.key) }
        }
    }

    /** Typing bubble — cooldown ke saath (asal 30s). */
    private suspend fun sendTypingWithCooldown(event: TelegramInboundEvent) {
        val key = event.source.chatId
        val until = typingCooldownUntil[key] ?: 0L
        if (System.currentTimeMillis() < until) return
        typingCooldownUntil[key] = System.currentTimeMillis() +
            (config.typingCooldownSeconds * 1000).toLong()
        sender.sendTyping(
            normalizeTelegramChatId(event.source.chatId),
            event.source.threadId?.toLongOrNull()
        )
    }

    // -- Callbacks / inline ----------------------------------------------

    /** Inline button — asal `_handle_callback_query`. */
    private suspend fun handleCallbackQuery(update: TelegramUpdate, query: TelegramCallbackQuery) {
        val userId = query.from.id.toString()
        val authorized = telegramAuthorizeCallbackUser(
            userId = userId,
            allowedUsersCsv = config.allowedUsersCsv,
            allowAllUsers = config.allowAllUsers
        )
        if (!authorized) {
            client.answerCallbackQuery(query.id, "Unauthorized", showAlert = false)
            return
        }
        val data = query.data.orEmpty()
        // Callback data `{kind}:{id}:{payload}` — HermesApp ke resolver ko
        // event ki tarah bhejo (approval/slash-confirm/clarify).
        val message = query.message
        if (message == null) {
            client.answerCallbackQuery(query.id)
            return
        }
        val event = buildTelegramInboundEvent(message, TelegramInboundType.COMMAND, update.updateId, botUsername)
            .copy(text = data)
        client.answerCallbackQuery(query.id)
        dispatchToAgent(event)
    }

    /** Inline khoj — asal `_handle_inline_query` (catalog HermesApp deta hai). */
    private suspend fun handleInlineQuery(update: TelegramUpdate, query: TelegramInlineQuery) {
        val catalog = inlineCatalogProvider?.invoke() ?: emptyList()
        val (results, nextOffset) = buildTelegramInlineResults(catalog, query.query, query.offset)
        client.answerInlineQuery(
            inlineQueryId = query.id,
            results = results,
            cacheTimeSeconds = TELEGRAM_INLINE_CACHE_TIME_SECONDS,
            nextOffset = nextOffset
        )
    }

    /** Inline catalog — HermesApp skill/command list se bharta hai. */
    var inlineCatalogProvider: (() -> List<TelegramInlineCatalogEntry>)? = null

    // -- Outbound helpers (gateway / cron ke liye) ------------------------

    /** Home channel par message — asal `TELEGRAM_HOME_CHANNEL`. */
    suspend fun sendToHomeChannel(content: String): TelegramSendResult {
        val home = config.homeChannel ?: return TelegramSendResult.failed("no home channel", "unknown")
        return sender.send(normalizeTelegramChatId(home), content)
    }

    /** Bot menu set karo — asal command fingerprint. */
    fun setBotCommands(commands: List<Pair<String, String>>, scopeChatId: Long? = null): Boolean {
        return client.setMyCommands(commands, scopeChatId)
    }

    /** Status bubble — asal `send_or_update_status` (ek hi message edit hoti hai). */
    suspend fun sendOrUpdateStatus(chatId: Any, statusKey: String, content: String): TelegramSendResult {
        val key = "${normalizeTelegramChatId(chatId)}:$statusKey"
        val existingId = statusMessageIds[key]?.toLongOrNull()
        if (existingId != null) {
            val edited = sender.editMessage(chatId, existingId, content)
            if (edited.success) return edited
        }
        val sent = sender.send(chatId, content)
        sent.messageId?.let { statusMessageIds[key] = it }
        if (statusMessageIds.size > 2000) {
            // FIFO half-trim — asal `_STATUS_MESSAGE_IDS_MAX`.
            val keys = statusMessageIds.keys.toList()
            for (i in 0 until keys.size / 2) statusMessageIds.remove(keys[i])
        }
        return sent
    }

    /** Media bhejo — gateway/cron ke liye seedha raasta. */
    suspend fun sendMedia(
        chatId: Any,
        kind: String,
        file: File? = null,
        url: String? = null,
        caption: String? = null,
        replyToMessageId: Long? = null,
        messageThreadId: Long? = null,
        durationSeconds: Int? = null
    ): TelegramSendResult = sender.sendMedia(
        chatId, kind, file, url, caption, replyToMessageId, messageThreadId, durationSeconds
    )

    /** Reaction lagao/hatao — asal `_set_reaction` / `_clear_reactions`. */
    fun setReaction(chatId: Any, messageId: Long, emoji: String?): Boolean =
        client.setMessageReaction(chatId, messageId, emoji)

    /** Long text ko chunk karo — asal `truncate_message` (tools reuse). */
    fun chunkText(content: String, maxLength: Int = TELEGRAM_MAX_MESSAGE_LENGTH): List<String> =
        truncateMessage(content, maxLength, ::utf16Len)
}
