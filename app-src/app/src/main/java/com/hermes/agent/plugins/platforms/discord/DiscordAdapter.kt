package com.hermes.agent.plugins.platforms.discord

import android.util.Log
import com.hermes.agent.tools.truncateMessage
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Discord adapter — asal `plugins/platforms/discord/adapter.py`
// (`DiscordAdapter`, 7453 lines) ka Android roop.
//
// Asal discord.py par chalta hai; Android par koi discord.py nahi —
// Discord Gateway websocket (`DiscordGateway`) + REST API
// (`DiscordApiClient`) seedha OkHttp se chalti hai. Connection ke do
// mode asal jaise hi:
//  - Gateway websocket (default): MESSAGE_CREATE / INTERACTION_CREATE /
//    VOICE_STATE_UPDATE events; RESUME se reconnect; liveness probe.
//  - REST: send/edit/reactions/threads/channels/slash sync.
//
// Android form: gateway loop foreground service ke andar chalta hai
// (`HermesService` jaisi service se `connect()` bulaya jata hai);
// WorkManager long-lived socket ke liye sahi nahi (15-min floor, doze).
// Token sirf Keystore/config se aata hai — kabhi code me nahi.

/** Dedup cap — asal `MessageDeduplicator` jaisa (Telegram sibling: 4096). */
const val DISCORD_DEDUP_CAP = 4096

/** Ready wait — asal `_discord_ready_timeout_seconds` default 30s. */
const val DISCORD_ADAPTER_READY_TIMEOUT_SECONDS = 30.0

/** Asal `_record_discord_processing_*` — processing state file. */
const val DISCORD_PROCESSING_STATE_FILENAME = "discord_processing_state.json"

/** Asal thread participation persist file. */
const val DISCORD_THREADS_FILENAME = "discord_threads.json"

/** Asal non-conversational messages persist file. */
const val DISCORD_NONCONVERSATIONAL_FILENAME = "discord_nonconversational_messages.json"

/**
 * Discord adapter.
 *
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation(sessionId, text)` se jodta hai aur
 *   `TurnResult.finalMessage.content` wapas deta hai). Null matlab
 *   jawab nahi (observed-only message).
 * @param homeDir Hermes home (recovery/state files ke liye).
 * @param onPlatformEvent gateway platform events (edit/delete/thread)
 *   — null matlab fail-closed (asal `_fire_platform_event`).
 * @param httpClient custom OkHttp — null = default client.
 */
class DiscordAdapter(
    private val config: DiscordAdapterConfig,
    private val onMessage: suspend (DiscordInboundEvent) -> String?,
    private val homeDir: File? = null,
    private val onPlatformEvent: ((Map<String, Any?>, DiscordSource) -> Unit)? = null,
    httpClient: okhttp3.OkHttpClient? = null
) {
    private val client: DiscordApiClient = DiscordApiClient(
        token = config.token,
        http = httpClient ?: defaultDiscordHttpClient()
    )
    val sender: DiscordSender = DiscordSender(client, config.replyToMode) { guildId ->
        guildFilesizeLimits[guildId]
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var livenessJob: Job? = null
    private var backfillJob: Job? = null
    private var gateway: DiscordGateway? = null

    @Volatile var state: DiscordConnectionState = DiscordConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private var botUser: DiscordUser? = null
    private var botUsername: String = ""
    private var botId: String? = null
    private var appId: String? = null

    private val auth: DiscordAuthContext = DiscordAuthContext(
        allowedUsers = discordAllowedUserIds(config.allowedUsersCsv),
        allowedRoles = discordAllowedRoleIds(config.allowedRolesCsv),
        allowedChannels = discordCsvSet(config.allowedChannelsCsv),
        ignoredChannels = discordCsvSet(config.ignoredChannelsCsv),
        freeResponseChannels = discordCsvSet(config.freeResponseChannelsCsv),
        noThreadChannels = discordCsvSet(config.noThreadChannelsCsv),
        allowAllUsers = config.allowAllUsers,
        gatewayAllowAllUsers = config.gatewayAllowAllUsers,
        gatewayAllowedUsers = discordCsvSet(config.gatewayAllowedUsersCsv),
        allowBots = config.allowBots,
        dmRoleAuthGuild = config.dmRoleAuthGuild,
        isPairingApproved = null,
        guildMemberHasRole = { guildId, userId, roles ->
            val member = client.fetchGuildMember(guildId, userId) ?: return@DiscordAuthContext false
            val roleIds = member.roles.mapNotNull { it.toLongOrNull() }.toSet()
            roleIds.intersect(roles).isNotEmpty()
        }
    )
    private val usernameResolvedIds = mutableSetOf<String>()
    private val guildFilesizeLimits = ConcurrentHashMap<String, Long>()
    private val channelCache = ConcurrentHashMap<String, DiscordChannel>()
    private val guildNameCache = ConcurrentHashMap<String, String>()

    /** Dedup — asal `MessageDeduplicator` (RESUME replay dobara na lo). */
    private val dedupIds = LinkedHashMap<String, Long>()
    private val dedupLock = Mutex()

    /** Thread participation — asal `ThreadParticipationTracker` (persisted). */
    private val botThreads = mutableSetOf<String>()
    private val renames = SemanticThreadRenames()
    private val nonconversationalMessageIds = mutableSetOf<String>()

    /** Text batching — asal `_enqueue_text_event` (0.6s / split 2.0s). */
    private val textBatches = ConcurrentHashMap<String, MutableList<DiscordInboundEvent>>()
    private val textBatchJobs = ConcurrentHashMap<String, Job>()

    /** Per-chat FIFO — asal `PerChatUpdateProcessor`. */
    private val chatTails = ConcurrentHashMap<String, Mutex>()
    private val chatQueueJobs = ConcurrentHashMap<String, Job>()

    /** Typing loops — asal `_typing_tasks` (sender ke paas hai). */
    private val statusMessageIds = ConcurrentHashMap<String, String>()

    /** Model picker session — provider yaad rakho (step 2 ke liye). */
    private val modelPickerProviders = ConcurrentHashMap<String, String>()

    /** Voice — asal `_voice_clients` / receivers (receive nahi, sirf join/info). */
    private val voice = DiscordVoiceManager(
        sendVoiceStateUpdate = { guildId, channelId ->
            gateway?.sendVoiceStateUpdate(guildId, channelId) ?: false
        },
        voiceTimeoutSeconds = config.voiceTimeoutSeconds,
        playbackTimeoutSeconds = config.playbackTimeoutSeconds
    )

    private val recovery = DiscordRecoveryStore(homeDir)
    private val commandSync = DiscordCommandSync(client, homeDir?.let { File(it, "gateway") })

    private var livenessFailures = 0
    @Volatile private var suppressNextClose = false

    // -- Connection -------------------------------------------------------

    /**
     * Asal `connect()` — token check → getMe → intents → gateway start →
     * ready wait → post-connect init (slash sync + username resolve +
     * backfill). Privileged intents band hon toh fatal (retryable nahi).
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        state = DiscordConnectionState.CONNECTING
        if (config.token.isBlank()) {
            setFatal("missing_credentials", "No bot token configured", retryable = false)
            return false
        }
        val me = withTimeoutOrNull(15_000) { client.getMe() }
        if (me == null) {
            setFatal("discord_auth_error", "Discord bot token rejected ya network fail", retryable = true)
            Log.e(TAG, "getMe fail — token/network dekho")
            state = DiscordConnectionState.DISCONNECTED
            return false
        }
        botUser = me
        botUsername = me.username
        botId = me.id
        appId = withTimeoutOrNull(15_000) { client.getApplicationMe() }?.id ?: me.id
        loadPersistedState()
        // Intents — Server Members sirf jab username/role lookup chahiye.
        val needMembers = discordNeedsServerMembersIntent(
            config.allowedUsersCsv, config.allowedRolesCsv
        )
        val intents = DiscordIntents.default(needMembers)
        val gw = DiscordGateway(
            token = config.token,
            intents = intents,
            onDispatch = { type, data -> handleGatewayDispatch(type, data) },
            onReady = { sessionId -> onGatewayReady(sessionId) },
            onResumed = { Log.i(TAG, "Gateway RESUMED (session ${gateway?.sessionId})") },
            onClosed = { reason -> onGatewayClosed(reason) }
        )
        gateway = gw
        gw.connect()
        val ready = withTimeoutOrNull((DISCORD_ADAPTER_READY_TIMEOUT_SECONDS * 1000).toLong()) {
            while (state != DiscordConnectionState.CONNECTED) {
                delay(200)
                if (state == DiscordConnectionState.FATAL) return@withTimeoutOrNull false
            }
            true
        } ?: false
        if (!ready) {
            setFatal("discord_connect_timeout", "Timed out waiting for the Discord gateway to become ready", retryable = true)
            disconnect()
            return false
        }
        return true
    }

    /** Asal `_needs_server_members_intent` — username entries ya roles hon toh. */
    fun discordNeedsServerMembersIntent(allowedUsersCsv: String?, allowedRolesCsv: String?): Boolean {
        val entries = discordCsvSet(allowedUsersCsv)
        if (entries.any { it != "*" && it.toLongOrNull() == null }) return true
        return discordCsvSet(allowedRolesCsv).isNotEmpty()
    }

    private suspend fun onGatewayReady(sessionId: String) {
        Log.i(TAG, "Connected as $botUsername (session $sessionId)")
        state = DiscordConnectionState.CONNECTED
        livenessFailures = 0
        scope.launch { resolveAllowedUsernames() }
        scope.launch { runPostConnectInitialization() }
        if (config.missedMessageBackfillEnabled) {
            backfillJob?.cancel()
            backfillJob = scope.launch { runMissedMessageBackfill() }
        }
        startLivenessProbe()
    }

    private suspend fun onGatewayClosed(reason: String) {
        if (suppressNextClose) {
            suppressNextClose = false
            return
        }
        if (state == DiscordConnectionState.FATAL) return
        Log.w(TAG, "Gateway band: $reason — reconnect kar rahe hain")
        state = DiscordConnectionState.DEGRADED
        delay(2000)
        if (state != DiscordConnectionState.FATAL) {
            gateway?.connect()
        }
    }

    /** Asal `disconnect()` — gateway band, jobs cancel. */
    fun disconnect() {
        livenessJob?.cancel()
        backfillJob?.cancel()
        livenessJob = null
        backfillJob = null
        for (job in textBatchJobs.values) job.cancel()
        textBatchJobs.clear()
        suppressNextClose = true
        gateway?.disconnect()
        gateway = null
        voice.shutdown()
        state = DiscordConnectionState.DISCONNECTED
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        sender.shutdown()
        scope.cancel()
    }

    private fun setFatal(code: String, message: String, retryable: Boolean) {
        fatalError = "$code: $message"
        if (!retryable) state = DiscordConnectionState.FATAL
        Log.e(TAG, "Fatal [$code]: ${client.redact(message)}")
    }

    /** Asal `_classify_connect_exception` — type se code/message/retryable. */
    fun classifyConnectException(error: DiscordApiError): DiscordConnectError {
        return when {
            error.isAuthError -> DiscordConnectError(
                "discord_auth_error",
                "Discord bot token rejected: ${error.message}. Token galat ya revoke hua hai — " +
                    "Discord Developer Portal se naya token lo.",
                false
            )
            error.code == 401 -> DiscordConnectError("discord_auth_error", "Discord bot token rejected", false)
            error.code == 403 && "PrivilegedIntentsRequired" in error.message ->
                DiscordConnectError("discord_intents_required", discordIntentsGuidance(auth.allowedRoles.isNotEmpty()), false)
            else -> DiscordConnectError("discord_connect_error", "Discord startup failed: ${error.message}", true)
        }
    }

    // -- Gateway dispatch -------------------------------------------------

    /** Gateway DISPATCH events — asal `on_message` / `on_interaction` / voice. */
    private suspend fun handleGatewayDispatch(type: String, data: JsonObject) {
        when (type) {
            "MESSAGE_CREATE" -> {
                val message = runCatching { DiscordJson.decodeFromJsonElement(DiscordMessage.serializer(), data) }.getOrNull()
                    ?: return
                dispatchDiscordMessage(message)
            }
            "MESSAGE_UPDATE" -> {
                val message = runCatching { DiscordJson.decodeFromJsonElement(DiscordMessage.serializer(), data) }.getOrNull()
                    ?: return
                onPlatformMessageEdit(message)
            }
            "MESSAGE_DELETE" -> {
                val channelId = data["channel_id"]?.jsonPrimitive?.contentOrNull ?: return
                val messageId = data["id"]?.jsonPrimitive?.contentOrNull ?: return
                onPlatformMessageDelete(channelId, messageId)
            }
            "THREAD_CREATE" -> {
                val thread = runCatching { DiscordJson.decodeFromJsonElement(DiscordChannel.serializer(), data) }.getOrNull()
                    ?: return
                onPlatformThreadCreate(thread)
            }
            "THREAD_UPDATE" -> {
                val thread = runCatching { DiscordJson.decodeFromJsonElement(DiscordChannel.serializer(), data) }.getOrNull()
                    ?: return
                renames.observeEvent(thread.id, thread.name ?: "")
                firePlatformEvent("thread_update", mapOf("thread_id" to thread.id, "name" to thread.name), thread.id)
            }
            "INTERACTION_CREATE" -> {
                val interaction = runCatching { DiscordJson.decodeFromJsonElement(DiscordInteraction.serializer(), data) }.getOrNull()
                    ?: return
                handleInteraction(interaction)
            }
            "VOICE_STATE_UPDATE" -> {
                val state = runCatching { DiscordJson.decodeFromJsonElement(DiscordVoiceState.serializer(), data) }.getOrNull()
                    ?: return
                voice.noteVoiceState(state)
            }
            "GUILD_CREATE" -> {
                val guild = runCatching { DiscordJson.decodeFromJsonElement(DiscordGuild.serializer(), data) }.getOrNull()
                    ?: return
                guildNameCache[guild.id] = guild.name
                guild.filesizeLimit?.let { guildFilesizeLimits[guild.id] = it }
            }
        }
    }

    /** Asal `_fire_platform_event` — handler na ho toh fail-closed, galti kabhi bahar nahi. */
    private fun firePlatformEvent(eventType: String, event: Map<String, Any?>, chatId: String) {
        val handler = onPlatformEvent ?: return
        try {
            val source = DiscordSource(
                chatId = chatId, chatName = null, chatType = "group",
                userId = null, userName = null, threadId = null, messageId = ""
            )
            handler(event + mapOf("event_type" to eventType), source)
        } catch (e: Exception) {
            Log.w(TAG, "gateway_platform_event dispatch galti: ${e.message}")
        }
    }

    private fun onPlatformMessageEdit(message: DiscordMessage) {
        firePlatformEvent(
            "message_edit",
            mapOf("message_id" to message.id, "content" to message.content, "author_id" to message.author.id),
            message.channelId
        )
    }

    private fun onPlatformMessageDelete(channelId: String, messageId: String) {
        firePlatformEvent("message_delete", mapOf("message_id" to messageId), channelId)
    }

    private fun onPlatformThreadCreate(thread: DiscordChannel) {
        channelCache[thread.id] = thread
        firePlatformEvent("thread_create", mapOf("thread_id" to thread.id, "name" to thread.name), thread.id)
    }

    // -- Admission + dispatch ---------------------------------------------

    /** Dedup claim — asal `MessageDeduplicator.is_duplicate`. */
    private suspend fun claimDuplicate(messageId: String): Boolean {
        return dedupLock.withLock {
            if (dedupIds.containsKey(messageId)) {
                false
            } else {
                while (dedupIds.size >= DISCORD_DEDUP_CAP) {
                    dedupIds.remove(dedupIds.keys.first())
                }
                dedupIds[messageId] = System.currentTimeMillis()
                true
            }
        }
    }

    /** Asal `_in_bot_thread` — bot ne is thread me hissa liya hai. */
    private fun inBotThread(message: DiscordMessage): Boolean {
        val channel = channelCache[message.channelId]
        if (channel?.isThread != true) return false
        return botThreads.contains(message.channelId)
    }

    /** Asal `_dispatch_discord_message` — ready wait + admission + handle. */
    private suspend fun dispatchDiscordMessage(message: DiscordMessage): Boolean {
        if (state != DiscordConnectionState.CONNECTED) {
            withTimeoutOrNull(30_000) {
                while (state != DiscordConnectionState.CONNECTED) delay(200)
            }
            if (state != DiscordConnectionState.CONNECTED) return false
        }
        val channel = resolveChannelCached(message.channelId)
        val parent = channel?.parentId?.let { resolveChannelCached(it) }
        val admission = discordMessageAdmission(
            message = message,
            botUserId = botId,
            auth = auth,
            channel = channel,
            parentChannel = parent,
            claimDuplicate = { id -> claimDuplicate(id) },
            botTagDebounce = botTagDebounce,
            inBotThread = inBotThread(message),
            botsRequireInlineMention = config.botsRequireInlineMention
        )
        if (!admission.admitted) return false
        if (message.author.bot) botTagDebounce.record(message)
        recordRecoveryMessage(message, channel, parent)
        return handleMessage(message, roleAuthorized = admission.roleAuthorized)
    }

    private val botTagDebounce = DiscordBotTagDebounce()

    /** Recovery ledger me message likho — asal `recovery.py` ka record. */
    private fun recordRecoveryMessage(
        message: DiscordMessage, channel: DiscordChannel?, parent: DiscordChannel?
    ) {
        try {
            val now = java.time.Instant.now().toString()
            recovery.recordMessage(
                DiscordRecoveryMessage(
                    messageId = message.id,
                    channelId = message.channelId,
                    threadId = if (channel?.isThread == true) channel.id else null,
                    parentChannelId = parent?.id,
                    authorId = message.author.id,
                    createdAt = message.timestamp.ifBlank { null },
                    status = "received",
                    updatedAt = now
                )
            )
            recovery.setCursor(message.channelId, message.id)
        } catch (e: Exception) {
            Log.w(TAG, "Recovery record fail: ${e.message}")
        }
    }

    /** Channel resolve — cache pehle, sender REST miss par. */
    private suspend fun resolveChannelCached(channelId: String): DiscordChannel? {
        channelCache[channelId]?.let { return it }
        val fetched = sender.resolveChannel(channelId) ?: return null
        channelCache[channelId] = fetched
        return fetched
    }

    private fun guildNameFor(channel: DiscordChannel?): String? {
        val guildId = channel?.guildId ?: return null
        return guildNameCache[guildId]
    }

    companion object {
        private const val TAG = "DiscordAdapter"
    }
    // -- Message handling ---------------------------------------------------

    /**
     * Asal `_handle_message` — mention gates, auto-thread, attachments,
     * history backfill, khaali-message niyam, batching ya dispatch.
     */
    suspend fun handleMessage(message: DiscordMessage, roleAuthorized: Boolean = false, recovered: Boolean = false): Boolean {
        val channel = resolveChannelCached(message.channelId) ?: return false
        val parent = channel.parentId?.let { resolveChannelCached(it) }
        val isThread = channel.isThread
        var threadId: String? = if (isThread) channel.id else null
        val rawContent = message.content.trim()
        var normalizedContent = rawContent
        // Snapshot text (forwarded message) — khaali ho toh wahi use karo.
        val snapshotParts = message.messageSnapshots.mapNotNull { it.message?.content?.trim()?.ifBlank { null } }
        val snapshotAttachments = message.messageSnapshots.flatMap { it.message?.attachments ?: emptyList() }
        var effectiveContent = rawContent
        if (snapshotParts.isNotEmpty() && rawContent.isBlank()) {
            effectiveContent = snapshotParts.joinToString("\n")
            normalizedContent = effectiveContent
        }
        var mentionPrefix = false
        if (discordSelfIsExplicitlyMentioned(message, botId)) {
            mentionPrefix = true
            normalizedContent = discordStripBotMentions(normalizedContent, botId)
        }
        val isDm = channel.isDm
        var isFreeChannel = false
        var inThread = inBotThread(message)
        if (!isDm) {
            val channelKeys = discordChannelKeys(channel, parent)
            val allowedChannels = auth.allowedChannels
            if (allowedChannels.isNotEmpty() && "*" !in allowedChannels &&
                channelKeys.intersect(allowedChannels).isEmpty()
            ) {
                Log.d(TAG, "Non-allowed channel me message ignore: $channelKeys")
                return false
            }
            val ignored = auth.ignoredChannels
            if ("*" in ignored || channelKeys.intersect(ignored).isNotEmpty()) {
                Log.d(TAG, "Ignored channel me message ignore: $channelKeys")
                return false
            }
            val freeChannels = auth.freeResponseChannels
            val voiceLinkedIds = voice.joinedGuilds().values.mapNotNull { it.textChannelId }.toSet()
            val isVoiceLinked = channel.id in voiceLinkedIds
            isFreeChannel = "*" in freeChannels || channelKeys.intersect(freeChannels).isNotEmpty() || isVoiceLinked
            if (config.requireMention && !isFreeChannel && !inThread) {
                if (!discordSelfIsExplicitlyMentioned(message, botId) && !mentionPrefix &&
                    !botTagDebounce.isContinuation(message)
                ) {
                    return false
                }
            }
        }
        // Auto-thread — @mention ko apne thread me alag karo (Slack-style).
        var autoThreadedChannel: DiscordChannel? = null
        if (!isThread && !isDm) {
            val noThreadChannels = auth.noThreadChannels
            val channelKeys = discordChannelKeys(channel, parent)
            val skipThread = channelKeys.intersect(noThreadChannels).isNotEmpty() ||
                (isFreeChannel && !config.freeResponseAutoThread)
            val isReplyMessage = message.type == DiscordMessageTypeValue.REPLY
            val voiceLinkedIds = voice.joinedGuilds().values.mapNotNull { it.textChannelId }.toSet()
            val isVoiceLinked = channel.id in voiceLinkedIds
            if (config.autoThread && !skipThread && !isVoiceLinked && !isReplyMessage) {
                val thread = autoCreateThread(message)
                if (thread != null) {
                    autoThreadedChannel = thread
                    threadId = thread.id
                    inThread = true
                    // Dedup pre-seed — starter echo dobara na chale.
                    claimDuplicate(thread.id)
                    botThreads.add(thread.id)
                    persistThreads()
                } else {
                    // Auto-thread hi routing target hai — parent me dump nahi karte.
                    sender.send(
                        channel.id,
                        "⚠️ Auto-thread banana fail hua — Discord thoda ruk kar dobara koshish karo."
                    )
                    return false
                }
            }
        }
        val referencedAttachments = message.referencedMessage?.attachments ?: emptyList()
        val allAttachments = message.attachments + snapshotAttachments + referencedAttachments
        val msgType = when {
            normalizedContent.startsWith("/") -> DiscordInboundType.COMMAND
            allAttachments.isNotEmpty() -> discordAttachmentMessageType(allAttachments[0])
            else -> DiscordInboundType.TEXT
        }
        val effectiveChannel = autoThreadedChannel ?: channel
        val guildName = guildNameFor(channel)
        val (mediaPaths, mediaTypes, mediaTextInlined, pendingTextInjection) = collectAttachmentMedia(allAttachments)
        var eventText = normalizedContent
        if (!pendingTextInjection.isNullOrBlank()) {
            eventText = if (eventText.isBlank()) pendingTextInjection else "$pendingTextInjection\n\n$eventText"
        }
        // History backfill — mention-gated channel / thread / reply par.
        var channelContext: String? = null
        if (!isDm && config.historyBackfill) {
            val hasMentionGap = config.requireMention && !isFreeChannel && !inThread
            val isReply = message.reference != null
            if ((hasMentionGap || isThread || isReply) && autoThreadedChannel == null) {
                channelContext = fetchChannelContext(channel, message)
            }
        }
        if (eventText.isBlank() && channelContext.isNullOrBlank()) {
            if (mentionPrefix && mediaPaths.isEmpty() && pendingTextInjection.isNullOrBlank()) {
                Log.i(TAG, "Mention-only ping ignore (${message.author.effectiveDisplayName} in ${channel.id})")
                return false
            }
            eventText = "(The user sent a message with no text content)"
        }
        val channelSkills = resolveDiscordChannelSkills(
            config.channelSkillBindings, channel.id, parent?.id
        )
        val channelPrompt = resolveDiscordChannelPrompt(
            config.channelPrompts, channel.id, parent?.id
        )
        val baseEvent = buildDiscordInboundEvent(
            message = message,
            type = msgType,
            channel = effectiveChannel,
            parentChannel = parent,
            guildName = guildName,
            renames = renames,
            botUserId = botId,
            roleAuthorized = roleAuthorized,
            channelSkills = channelSkills,
            channelPrompt = channelPrompt,
            channelContext = channelContext,
            mediaPaths = mediaPaths,
            mediaTypes = mediaTypes,
            mediaTextInlined = mediaTextInlined,
            pendingTextInjection = pendingTextInjection
        )
        // Snapshot text / mention-strip wala eventText hi final text hai
        // (builder message.content se banata hai — snapshot wahan nahi hota).
        val event = baseEvent.copy(text = eventText)
        if (threadId != null) {
            botThreads.add(threadId)
            persistThreads()
        }
        if (!recovered && msgType == DiscordInboundType.TEXT && config.textBatchDelaySeconds > 0) {
            enqueueTextEvent(event)
        } else {
            dispatchToAgent(event)
        }
        return true
    }

    /** Asal `_text_batch_delay_for` — bot-tag ho toh split delay, warna base. */
    fun textBatchDelayFor(event: DiscordInboundEvent?, botTagContinuation: Boolean): Long {
        if (botTagContinuation) return (config.textBatchSplitDelaySeconds * 1000).toLong()
        val len = event?.text?.length ?: 0
        val seconds = when {
            len <= 320 -> 0.18
            len <= 1024 -> 0.24
            else -> config.textBatchDelaySeconds
        }
        return (seconds.coerceIn(0.08, 2.0) * 1000).toLong()
    }

    /** Asal `_enqueue_text_event` — rapid messages ek event me jodo. */
    private fun enqueueTextEvent(event: DiscordInboundEvent) {
        val key = "${event.source.chatId}:${event.source.threadId ?: ""}"
        val batch = textBatches.getOrPut(key) { mutableListOf() }
        synchronized(batch) { batch.add(event) }
        textBatchJobs[key]?.cancel()
        val isBotTag = event.rawMessage.author.bot && botTagDebounce.isContinuation(event.rawMessage)
        val delayMs = textBatchDelayFor(event, isBotTag)
        textBatchJobs[key] = scope.launch {
            delay(delayMs)
            flushTextBatch(key)
        }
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
        val mergedText = events.joinToString("\n") { it.text }
        dispatchToAgent(first.copy(text = mergedText))
    }

    /**
     * Per-chat FIFO dispatch — asal `PerChatUpdateProcessor`: chat ke
     * beech concurrent, ek chat ke andar FIFO. Agent ka jawab wapas
     * usi chat me bheja jata hai.
     */
    private suspend fun dispatchToAgent(event: DiscordInboundEvent) {
        val chatKey = event.source.chatId
        val tail = chatTails.getOrPut(chatKey) { Mutex() }
        val job = scope.launch {
            tail.withLock {
                onProcessingStart(event)
                val reply = runCatching { onMessage(event) }.getOrNull()
                onProcessingComplete(event, reply != null)
                if (reply.isNullOrBlank()) return@withLock
                val threadId = event.source.threadId
                val metadata = if (threadId != null) mapOf("thread_id" to threadId) else null
                val result = sender.send(
                    chatId = event.source.chatId,
                    content = reply,
                    replyTo = event.source.messageId,
                    metadata = metadata
                )
                if (!result.success) {
                    Log.w(TAG, "Jawab bhejna fail (chat ${event.source.chatId}): ${result.error}")
                }
            }
        }
        chatQueueJobs[chatKey] = job
        if (chatQueueJobs.size > 32) {
            chatQueueJobs.entries.firstOrNull { it.value.isCompleted }?.let { chatQueueJobs.remove(it.key) }
        }
    }

    /** Asal `on_processing_start` — 👀 reaction + durable state. */
    private suspend fun onProcessingStart(event: DiscordInboundEvent) {
        sender.startTyping(event.source.chatId)
        if (config.reactions) {
            sender.addReaction(event.source.chatId, event.source.messageId, "👀")
        }
        recordProcessingStart(event)
    }

    /** Asal `on_processing_complete` — 👀 hatao, ✅/❌ lagao. */
    private suspend fun onProcessingComplete(event: DiscordInboundEvent, success: Boolean) {
        sender.stopTyping(event.source.chatId)
        recordProcessingComplete(event, success)
        if (!config.reactions) return
        sender.removeReaction(event.source.chatId, event.source.messageId, "👀")
        sender.addReaction(event.source.chatId, event.source.messageId, if (success) "✅" else "❌")
    }

    private fun processingStateFile(): File? =
        homeDir?.let { File(File(it, "gateway"), DISCORD_PROCESSING_STATE_FILENAME) }

    private fun recordProcessingStart(event: DiscordInboundEvent) {
        val file = processingStateFile() ?: return
        scope.launch {
            try {
                file.parentFile?.mkdirs()
                val root = try {
                    DiscordJson.parseToJsonElement(file.readText()) as? JsonObject ?: buildJsonObject {}
                } catch (e: Exception) {
                    buildJsonObject {}
                }
                val updated = buildJsonObject {
                    for ((key, value) in root) put(key, value)
                    put(event.source.messageId, buildJsonObject {
                        put("status", "processing")
                        put("channel_id", event.source.chatId)
                        put("updated_at", java.time.Instant.now().toString())
                    })
                }
                file.writeText(DiscordJson.encodeToString(JsonObject.serializer(), updated))
            } catch (e: Exception) {
                Log.w(TAG, "Processing state likhna fail: ${e.message}")
            }
        }
    }

    private fun recordProcessingComplete(event: DiscordInboundEvent, success: Boolean) {
        val file = processingStateFile() ?: return
        scope.launch {
            try {
                if (!file.isFile) return@launch
                val root = try {
                    DiscordJson.parseToJsonElement(file.readText()) as? JsonObject ?: return@launch
                } catch (e: Exception) {
                    return@launch
                }
                val updated = buildJsonObject {
                    for ((key, value) in root) {
                        if (key == event.source.messageId) {
                            val obj = value as? JsonObject ?: continue
                            put(key, buildJsonObject {
                                for ((k, v) in obj) put(k, v)
                                put("status", if (success) "success" else "failure")
                                put("updated_at", java.time.Instant.now().toString())
                            })
                        } else {
                            put(key, value)
                        }
                    }
                }
                file.writeText(DiscordJson.encodeToString(JsonObject.serializer(), updated))
            } catch (e: Exception) {
                Log.w(TAG, "Processing state likhna fail: ${e.message}")
            }
        }
    }

    // -- Attachments ------------------------------------------------------

    /**
     * Asal `_collect_attachment_media` — har attachment cache karo;
     * `(media_urls, media_types, media_text_inlined, pending_text_injection)`.
     */
    private suspend fun collectAttachmentMedia(
        allAttachments: List<DiscordAttachment>
    ): Quadruple<List<String>, List<String>, List<Boolean>, String?> {
        val mediaUrls = mutableListOf<String>()
        val mediaTypes = mutableListOf<String>()
        val mediaTextInlined = mutableListOf<Boolean>()
        var pendingTextInjection: String? = null
        for (att in allAttachments) {
            val contentType = att.contentType ?: "unknown"
            when {
                contentType.startsWith("image/") -> {
                    val path = cacheSimpleMedia(att, contentType, "image", setOf(".jpg", ".jpeg", ".png", ".gif", ".webp"), ".jpg")
                    if (path != null) {
                        mediaUrls.add(path)
                        mediaTypes.add(contentType)
                        mediaTextInlined.add(false)
                    }
                }
                contentType.startsWith("audio/") -> {
                    val path = cacheSimpleMedia(att, contentType, "audio", setOf(".ogg", ".mp3", ".wav", ".webm", ".m4a"), ".ogg")
                    if (path != null) {
                        mediaUrls.add(path)
                        mediaTypes.add(contentType)
                        mediaTextInlined.add(false)
                    }
                }
                else -> {
                    val ext = att.filename.substringAfterLast(".", "").let { if (it.isNotEmpty()) ".$it" else "" }.lowercase()
                    if (config.maxAttachmentBytes > 0 && att.size > config.maxAttachmentBytes) {
                        Log.w(TAG, "Document bada hai (${att.size} > ${config.maxAttachmentBytes}), skip: ${att.filename}")
                        continue
                    }
                    try {
                        val (status, data, _) = withContext(Dispatchers.IO) {
                            client.readUrlWithRedirectGuard(att.url)
                        }
                        if (status != 200 || data == null) {
                            Log.w(TAG, "Document download fail (HTTP $status): ${att.filename}")
                            continue
                        }
                        val cacheDir = config.mediaCacheDir ?: continue
                        val fileName = att.filename.ifBlank { "document$ext" }
                        val dest = File(cacheDir, "discord_doc_${att.id}_$fileName")
                        withContext(Dispatchers.IO) {
                            dest.parentFile?.mkdirs()
                            dest.writeBytes(data)
                        }
                        mediaUrls.add(dest.absolutePath)
                        mediaTypes.add(contentType)
                        mediaTextInlined.add(false)
                        // Text-readable document (100 KB cap) — text inject karo.
                        val textExts = setOf(".txt", ".md", ".json", ".csv", ".log", ".xml", ".yaml", ".yml", ".py", ".js", ".ts", ".kt", ".java")
                        val isText = ext in textExts || contentType.startsWith("text/")
                        if (isText && data.size <= 100 * 1024) {
                            try {
                                val textContent = String(data, Charsets.UTF_8)
                                val displayName = fileName.replace(Regex("[^\\w.\\- ]"), "_")
                                val injection = "[Content of $displayName]:\n$textContent"
                                pendingTextInjection = if (pendingTextInjection != null) {
                                    "$pendingTextInjection\n\n$injection"
                                } else {
                                    injection
                                }
                                mediaTextInlined[mediaTextInlined.lastIndex] = true
                            } catch (e: Exception) {
                                // UTF-8 decode fail — binary samjho, inject nahi.
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Document cache fail (${att.filename}): ${e.message}")
                    }
                }
            }
        }
        return Quadruple(mediaUrls, mediaTypes, mediaTextInlined, pendingTextInjection)
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    /** Asal `_cache_simple_media` — image/audio download karke cache karo. */
    private suspend fun cacheSimpleMedia(
        att: DiscordAttachment,
        contentType: String,
        kind: String,
        exts: Set<String>,
        defaultExt: String
    ): String? {
        val cacheDir = config.mediaCacheDir ?: return null
        val ext = att.filename.substringAfterLast(".", "").let { if (it.isNotEmpty() && ".$it" in exts) ".$it" else defaultExt }
        val dest = File(cacheDir, "discord_${kind}_${att.id}$ext")
        if (dest.exists()) return dest.absolutePath
        val (status, data, _) = withContext(Dispatchers.IO) {
            client.readUrlWithRedirectGuard(att.url, maxBytes = config.maxAttachmentBytes)
        }
        if (status != 200 || data == null) {
            Log.w(TAG, "$kind download fail (HTTP $status): ${att.filename}")
            return null
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                dest.parentFile?.mkdirs()
                dest.writeBytes(data)
                dest.absolutePath
            }.getOrNull()
        }
    }

    // -- History backfill ---------------------------------------------------

    /**
     * Asal `_fetch_channel_context` — trigger se pehle ke messages;
     * `[Recent channel messages]` block ya "". Bot ke aakhri message par
     * rukta hai; reply target ho toh doosra scan merge hota hai.
     */
    private suspend fun fetchChannelContext(channel: DiscordChannel, before: DiscordMessage): String {
        val limit = config.historyBackfillLimit
        if (limit <= 0) return ""
        val includeOtherBots = auth.allowBots != DISCORD_ALLOW_BOTS_NONE
        val cachedId = sender.lastSelfMessageId(channel.id)
        val messages = withContext(Dispatchers.IO) {
            client.listChannelMessages(channel.id, before = before.id, limit = limit)
        }
        val lines = mutableListOf<String>()
        for (msg in messages) {
            if (cachedId != null && msg.id == cachedId) break
            if (!DiscordMessageTypeValue.isDispatchable(msg.type)) continue
            val content = msg.content.ifBlank { null } ?: continue
            if (msg.id in nonconversationalMessageIds || discordLooksLikeNonconversationalHistoryMessage(content)) continue
            if (msg.author.bot && msg.author.id != botId && !includeOtherBots) continue
            val text = if (content.isBlank() && msg.attachments.isNotEmpty()) "(attachment)" else content
            lines.add("[${msg.author.effectiveDisplayName}] $text")
            if (lines.size >= limit) break
        }
        if (lines.isEmpty()) return ""
        return "[Recent channel messages]\n" + lines.asReversed().joinToString("\n")
    }

    // -- Threads ------------------------------------------------------------

    /**
     * Asal `_auto_create_thread` — message se thread banao; seed-message
     * fallback ke saath, har rasta ek baar retry (0.75s backoff).
     */
    private suspend fun autoCreateThread(message: DiscordMessage): DiscordChannel? {
        val threadName = deriveDiscordAutoThreadName(message.content)
        repeat(2) { attempt ->
            val direct = withContext(Dispatchers.IO) {
                client.callJson(
                    "POST",
                    "/channels/${message.channelId}/messages/${message.id}/threads",
                    buildJsonObject {
                        put("name", threadName)
                        put("auto_archive_duration", 1440)
                    }
                )
            }
            if (direct is DiscordApiResult.Ok) {
                val thread = runCatching { DiscordJson.decodeFromJsonElement(DiscordChannel.serializer(), direct.body) }.getOrNull()
                if (thread != null) {
                    channelCache[thread.id] = thread
                    return thread
                }
            }
            // Fallback — seed message bhejo, usse thread banao.
            val seed = sender.send(message.channelId, "Thread: $threadName")
            if (seed.success && seed.messageId != null) {
                val fallback = withContext(Dispatchers.IO) {
                    client.callJson(
                        "POST",
                        "/channels/${message.channelId}/messages/${seed.messageId}/threads",
                        buildJsonObject {
                            put("name", threadName)
                            put("auto_archive_duration", 1440)
                        }
                    )
                }
                if (fallback is DiscordApiResult.Ok) {
                    val thread = runCatching { DiscordJson.decodeFromJsonElement(DiscordChannel.serializer(), fallback.body) }.getOrNull()
                    if (thread != null) {
                        channelCache[thread.id] = thread
                        return thread
                    }
                }
            }
            if (attempt == 0) delay(750)
        }
        Log.w(TAG, "Auto-thread creation fail (message ${message.id})")
        return null
    }

    /** Asal `rename_thread` — semantic rename guard ke saath. */
    suspend fun renameThread(threadId: String, name: String): Boolean {
        val cleanName = name.trim().take(100)
        if (cleanName.isEmpty()) return false
        val channel = resolveChannelCached(threadId) ?: return false
        val replaced = channel.name ?: threadId
        val result = withContext(Dispatchers.IO) {
            client.callJson(
                "PATCH", "/channels/$threadId",
                buildJsonObject { put("name", cleanName) }
            )
        }
        if (result is DiscordApiResult.Error) {
            Log.w(TAG, "Thread rename fail: ${result.error.message}")
            return false
        }
        // Rename record tab banao jab PATCH pass ho — gateway echo
        // (THREAD_UPDATE) is record se pehchana jata hai.
        renames.attempt(threadId, replaced, cleanName) { true }
        return true
    }

    /** Asal `create_handoff_thread` — parent chat me handoff thread. */
    suspend fun createHandoffThread(parentChatId: String, name: String): String? {
        val cleanName = name.trim().take(100)
        if (cleanName.isEmpty()) return null
        val result = withContext(Dispatchers.IO) {
            client.callJson(
                "POST", "/channels/$parentChatId/threads",
                buildJsonObject {
                    put("name", cleanName)
                    put("auto_archive_duration", 1440)
                    put("type", DiscordChannelType.PUBLIC_THREAD)
                }
            )
        }
        val obj = (result as? DiscordApiResult.Ok)?.body ?: return null
        val threadId = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        botThreads.add(threadId)
        persistThreads()
        return threadId
    }

    /** Asal `_create_thread` (slash) — direct + seed fallback. */
    suspend fun createThreadFromSlash(channelId: String, name: String, message: String = "", autoArchiveDuration: Int = 1440): Map<String, Any?> {
        if (name.isBlank()) return mapOf("error" to "Thread name chahiye")
        if (autoArchiveDuration !in DISCORD_VALID_THREAD_AUTO_ARCHIVE_MINUTES) {
            return mapOf("error" to "auto_archive_duration ${DISCORD_VALID_THREAD_AUTO_ARCHIVE_MINUTES.sorted().joinToString(", ")} me se ho")
        }
        val channel = resolveChannelCached(channelId) ?: return mapOf("error" to "Channel nahi mila")
        if (channel.isDm) return mapOf("error" to "DM me thread nahi banta")
        val direct = withContext(Dispatchers.IO) {
            client.callJson(
                "POST", "/channels/$channelId/threads",
                buildJsonObject {
                    put("name", name.trim())
                    put("auto_archive_duration", autoArchiveDuration)
                    put("type", DiscordChannelType.PUBLIC_THREAD)
                }
            )
        }
        if (direct is DiscordApiResult.Ok) {
            val threadId = direct.body["id"]?.jsonPrimitive?.contentOrNull
            if (threadId != null) {
                if (message.isNotBlank()) sender.send(threadId, message)
                return mapOf("success" to true, "thread_id" to threadId, "thread_name" to name.trim())
            }
        }
        val seed = sender.send(channelId, message.ifBlank { "Thread: $name" })
        if (!seed.success || seed.messageId == null) {
            return mapOf("error" to "Thread banana fail: direct aur seed dono fail")
        }
        val fallback = withContext(Dispatchers.IO) {
            client.callJson(
                "POST", "/channels/$channelId/messages/${seed.messageId}/threads",
                buildJsonObject {
                    put("name", name.trim())
                    put("auto_archive_duration", autoArchiveDuration)
                }
            )
        }
        if (fallback is DiscordApiResult.Ok) {
            val threadId = fallback.body["id"]?.jsonPrimitive?.contentOrNull
            if (threadId != null) return mapOf("success" to true, "thread_id" to threadId, "thread_name" to name.trim())
        }
        return mapOf("error" to "Thread banana fail")
    }

    // -- Slash + component interactions -------------------------------------

    /**
     * Asal `handle_interaction` — command / component / modal submit /
     * autocomplete. Auth fail par silent ephemeral reject.
     */
    private suspend fun handleInteraction(interaction: DiscordInteraction) {
        val userId = interaction.actor?.id
        val userName = interaction.actor?.effectiveDisplayName ?: "User"
        val channelId = interaction.channelId
        val channel = channelId?.let { runCatching { resolveChannelCached(it) }.getOrNull() }
        val parent = channel?.parentId?.let { runCatching { resolveChannelCached(it) }.getOrNull() }
        val guildName = guildNameFor(channel)
        when (interaction.type) {
            DiscordInteractionType.APPLICATION_COMMAND,
            DiscordInteractionType.APPLICATION_COMMAND_AUTOCOMPLETE -> {
                val result = evaluateDiscordSlashAuthorization(interaction, auth)
                if (!result.allowed) {
                    if (interaction.type == DiscordInteractionType.APPLICATION_COMMAND) {
                        respondEphemeral(
                            interaction,
                            "❌ ${result.reason ?: "Is Discord bot se baat karne ki ijazat nahi hai."}"
                        )
                    }
                    return
                }
            }
            DiscordInteractionType.MESSAGE_COMPONENT,
            DiscordInteractionType.MODAL_SUBMIT -> {
                val authorized = discordComponentCheckAuth(
                    userId = userId,
                    userRoles = interaction.member?.roles,
                    auth = auth
                )
                if (!authorized) {
                    respondEphemeral(interaction, "❌ You are not allowed to use this control.")
                    return
                }
            }
        }
        when (interaction.type) {
            DiscordInteractionType.APPLICATION_COMMAND -> handleSlashCommand(interaction, channel, parent, guildName)
            DiscordInteractionType.MESSAGE_COMPONENT -> handleComponent(interaction, channel, parent, guildName)
            DiscordInteractionType.MODAL_SUBMIT -> handleModalSubmit(interaction, channel, parent, guildName)
            DiscordInteractionType.APPLICATION_COMMAND_AUTOCOMPLETE -> handleAutocomplete(interaction)
        }
    }

    /** Ephemeral jawab — sirf click karne wale ko dikhta hai. */
    private suspend fun respondEphemeral(interaction: DiscordInteraction, content: String) {
        discordRespondToInteraction(
            client, interaction.id, interaction.token,
            DiscordInteractionCallbackType.CHANNEL_MESSAGE_WITH_SOURCE,
            buildJsonObject {
                put("content", content)
                put("flags", DiscordMessageFlag.EPHEMERAL)
            }
        )
    }

    private suspend fun handleSlashCommand(
        interaction: DiscordInteraction,
        channel: DiscordChannel?,
        parent: DiscordChannel?,
        guildName: String?
    ) {
        val data = interaction.data ?: return
        val name = data.name ?: return
        val options = parseSlashOptions(data)
        // 3s ack window — pehle defer, phir agent; natija followup se.
        discordDeferInteraction(client, interaction.id, interaction.token)
        val eventFor: (String) -> DiscordInboundEvent = { text ->
            buildDiscordSlashEvent(interaction, text, channel, parent, guildName, renames)
        }
        val reply = when (name) {
            "model" -> onSlashModel(interaction, eventFor, options)
            "status" -> onSlashStatus(interaction, eventFor)
            "help" -> onSlashHelp(interaction, eventFor)
            "reload-skills" -> onSlashText(interaction, eventFor, "/reload-skills", "✅ Skills reload kar di.")
            "reload-mcp" -> onSlashText(interaction, eventFor, "/reload-mcp", "✅ MCP reload kar diya.")
            "approve" -> onSlashApproveDeny(interaction, eventFor, options, approve = true)
            "deny" -> onSlashApproveDeny(interaction, eventFor, options, approve = false)
            "usage" -> onSlashText(interaction, eventFor, "/usage", "Usage abhi available nahi.")
            else -> onSlashGeneric(interaction, eventFor, name, options)
        }
        if (reply != null) sendSlashFollowup(interaction, reply, ephemeral = name == "help" || name == "usage")
    }

    private suspend fun onSlashModel(
        interaction: DiscordInteraction,
        eventFor: (String) -> DiscordInboundEvent,
        options: Map<String, String?>
    ): String? {
        val provider = options["provider"]
        val model = options["model"]
        if (provider.isNullOrBlank() || model.isNullOrBlank()) {
            return "Provider aur model dono chahiye — `/model <provider> <model>`"
        }
        return runCatching { onMessage(eventFor("/model $provider $model")) }.getOrNull()
            ?: "✅ Model set: `$provider/$model`"
    }

    private suspend fun onSlashStatus(
        interaction: DiscordInteraction,
        eventFor: (String) -> DiscordInboundEvent
    ): String? {
        val reply = runCatching { onMessage(eventFor("/status")) }.getOrNull()
        if (reply != null) return reply
        val probe = gateway?.readHealth()
        return "🟢 Discord: `${state.name}`\nBot: $botUsername\nGateway: `${probe?.reason ?: "n/a"}`"
    }

    private suspend fun onSlashHelp(
        interaction: DiscordInteraction,
        eventFor: (String) -> DiscordInboundEvent
    ): String? {
        val reply = runCatching { onMessage(eventFor("/help")) }.getOrNull()
        return reply ?: discordSlashHelpText()
    }

    private suspend fun onSlashText(
        interaction: DiscordInteraction,
        eventFor: (String) -> DiscordInboundEvent,
        text: String,
        fallback: String
    ): String? {
        return runCatching { onMessage(eventFor(text)) }.getOrNull() ?: fallback
    }

    private suspend fun onSlashApproveDeny(
        interaction: DiscordInteraction,
        eventFor: (String) -> DiscordInboundEvent,
        options: Map<String, String?>,
        approve: Boolean
    ): String? {
        val token = options["token"] ?: ""
        val verb = if (approve) "approve" else "deny"
        return runCatching { onMessage(eventFor("/$verb $token")) }.getOrNull()
            ?: if (approve) "✅ Approve kar diya." else "❌ Deny kar diya."
    }

    private suspend fun onSlashGeneric(
        interaction: DiscordInteraction,
        eventFor: (String) -> DiscordInboundEvent,
        name: String,
        options: Map<String, String?>
    ): String? {
        val args = options.entries.joinToString(" ") { "${it.key}=${it.value}" }
        val text = "/$name $args".trim()
        return runCatching { onMessage(eventFor(text)) }.getOrNull() ?: "✅ `/$name` chal gaya."
    }

    private suspend fun handleComponent(
        interaction: DiscordInteraction,
        channel: DiscordChannel?,
        parent: DiscordChannel?,
        guildName: String?
    ) {
        val data = interaction.data ?: return
        val customId = data.customId ?: return
        val parsed = parseDiscordComponentId(customId)
        val eventFor: (String) -> DiscordInboundEvent = { text ->
            buildDiscordSlashEvent(interaction, text, channel, parent, guildName, renames)
        }
        when (parsed.view) {
            "model_picker" -> {
                when (parsed.action) {
                    "provider" -> {
                        val provider = data.values.firstOrNull() ?: return
                        modelPickerProviders[parsed.sessionKey] = provider
                        // Step 2 — model list gateway se aani hai; abhi
                        // /model command se chuno (gateway model-list
                        // wiring pending hai).
                        discordRespondToInteraction(
                            client, interaction.id, interaction.token,
                            DiscordInteractionCallbackType.UPDATE_MESSAGE,
                            buildJsonObject {
                                put("content", "Provider: `$provider` — ab model chuno: `/model $provider <model>`")
                                put("flags", DiscordMessageFlag.EPHEMERAL)
                            }
                        )
                    }
                    "model" -> {
                        val model = data.values.firstOrNull() ?: return
                        val provider = modelPickerProviders[parsed.sessionKey] ?: "unknown"
                        val reply = runCatching { onMessage(eventFor("/model $provider $model")) }.getOrNull()
                        discordRespondToInteraction(
                            client, interaction.id, interaction.token,
                            DiscordInteractionCallbackType.UPDATE_MESSAGE,
                            buildJsonObject {
                                put("content", reply ?: "✅ Model set: `$provider/$model`")
                                put("flags", DiscordMessageFlag.EPHEMERAL)
                            }
                        )
                    }
                    "back" -> {
                        discordRespondToInteraction(
                            client, interaction.id, interaction.token,
                            DiscordInteractionCallbackType.UPDATE_MESSAGE,
                            buildJsonObject {
                                put("content", "Provider dobara chuno.")
                                put("flags", DiscordMessageFlag.EPHEMERAL)
                            }
                        )
                    }
                    "cancel" -> {
                        discordRespondToInteraction(
                            client, interaction.id, interaction.token,
                            DiscordInteractionCallbackType.UPDATE_MESSAGE,
                            buildJsonObject {
                                put("content", "❌ Model picker cancel.")
                                put("flags", DiscordMessageFlag.EPHEMERAL)
                            }
                        )
                    }
                }
            }
            "slash_confirm" -> {
                val action = parsed.action
                val id = parsed.sessionKey
                val text = when (action) {
                    "confirm", "always" -> "/confirm $id"
                    else -> "/cancel $id"
                }
                val reply = runCatching { onMessage(eventFor(text)) }.getOrNull()
                discordRespondToInteraction(
                    client, interaction.id, interaction.token,
                    DiscordInteractionCallbackType.UPDATE_MESSAGE,
                    buildJsonObject {
                        put("content", reply ?: if (action == "cancel") "❌ Cancel kar diya." else "✅ Confirm kar diya.")
                        put("flags", DiscordMessageFlag.EPHEMERAL)
                    }
                )
            }
            "clarify" -> {
                // Choice text gateway ke clarify session me hota hai
                // (button me sirf index hota hai) — isliye index + id
                // gateway ko bhejte hain, wahi resolve karta hai.
                val selected = data.values.firstOrNull() ?: parsed.action
                if (selected == "other") {
                    respondEphemeral(interaction, "✏️ Apna jawab type karke bhejo.")
                    return
                }
                val reply = runCatching { onMessage(eventFor(selected)) }.getOrNull()
                discordRespondToInteraction(
                    client, interaction.id, interaction.token,
                    DiscordInteractionCallbackType.UPDATE_MESSAGE,
                    buildJsonObject {
                        put("content", reply ?: "✅ Choice bhej di: $selected")
                        put("flags", DiscordMessageFlag.EPHEMERAL)
                    }
                )
            }
            "update_prompt" -> {
                val action = parsed.action
                val reply = runCatching { onMessage(eventFor("/update $action")) }.getOrNull()
                discordRespondToInteraction(
                    client, interaction.id, interaction.token,
                    DiscordInteractionCallbackType.UPDATE_MESSAGE,
                    buildJsonObject {
                        put("content", reply ?: if (action == "yes") "✅ Update lag raha hai…" else "❌ Update cancel.")
                        put("flags", DiscordMessageFlag.EPHEMERAL)
                    }
                )
            }
            "exec_approve" -> {
                val action = parsed.action
                val token = parsed.sessionKey
                val verb = if (action == "approve") "approve" else "deny"
                val reply = runCatching { onMessage(eventFor("/$verb $token")) }.getOrNull()
                discordRespondToInteraction(
                    client, interaction.id, interaction.token,
                    DiscordInteractionCallbackType.UPDATE_MESSAGE,
                    buildJsonObject {
                        put("content", reply ?: if (action == "approve") "✅ Approve kar diya." else "❌ Deny kar diya.")
                        put("flags", DiscordMessageFlag.EPHEMERAL)
                    }
                )
            }
            "choice_picker" -> {
                val selected = data.values.firstOrNull() ?: parsed.action
                val reply = runCatching { onMessage(eventFor(selected)) }.getOrNull()
                discordRespondToInteraction(
                    client, interaction.id, interaction.token,
                    DiscordInteractionCallbackType.UPDATE_MESSAGE,
                    buildJsonObject {
                        put("content", reply ?: "✅ `$selected` chuna.")
                        put("flags", DiscordMessageFlag.EPHEMERAL)
                    }
                )
            }
            else -> {
                respondEphemeral(interaction, "❌ Unknown control: `${parsed.view}`")
            }
        }
    }

    private suspend fun handleModalSubmit(
        interaction: DiscordInteraction,
        channel: DiscordChannel?,
        parent: DiscordChannel?,
        guildName: String?
    ) {
        val data = interaction.data ?: return
        // Modal submit — components se text values nikalo.
        val values = data.components.flatMap { row -> row.components }.mapNotNull { it.value }
        val text = values.joinToString("\n")
        if (text.isBlank()) {
            respondEphemeral(interaction, "❌ Khaali jawab — kuch likho.")
            return
        }
        val event = buildDiscordSlashEvent(interaction, text, channel, parent, guildName, renames)
        val reply = runCatching { onMessage(event) }.getOrNull()
        discordRespondToInteraction(
            client, interaction.id, interaction.token,
            DiscordInteractionCallbackType.CHANNEL_MESSAGE_WITH_SOURCE,
            buildJsonObject {
                put("content", reply ?: "✅ Bhej diya.")
                put("flags", DiscordMessageFlag.EPHEMERAL)
            }
        )
    }

    private suspend fun handleAutocomplete(interaction: DiscordInteraction) {
        val data = interaction.data ?: return
        val name = data.name ?: return
        val focused = data.options.firstOrNull { it.focused } ?: data.options.firstOrNull()
        val query = focused?.stringValue ?: ""
        // Choices — gateway model list wiring pending hai; abhi khaali.
        val choices = when (name) {
            "model" -> discordModelAutocompleteChoices(query, emptyList())
            else -> emptyList()
        }
        discordRespondToInteraction(
            client, interaction.id, interaction.token,
            DiscordInteractionCallbackType.APPLICATION_COMMAND_AUTOCOMPLETE_RESULT,
            buildJsonObject {
                put("choices", kotlinx.serialization.json.buildJsonArray {
                    for (choice in choices.take(25)) {
                        add(buildJsonObject {
                            put("name", choice)
                            put("value", choice)
                        })
                    }
                })
            }
        )
    }

    private fun parseSlashOptions(data: DiscordInteractionData): Map<String, String?> {
        val result = mutableMapOf<String, String?>()
        fun walk(options: List<DiscordInteractionOption>) {
            for (option in options) {
                result[option.name] = option.stringValue
                if (option.options.isNotEmpty()) walk(option.options)
            }
        }
        walk(data.options)
        return result
    }

    /** Asal `_send_slash_followup` — webhook followup (defer ke baad). */
    private suspend fun sendSlashFollowup(interaction: DiscordInteraction, content: String, ephemeral: Boolean = false): Boolean {
        val appId = appId ?: return false
        val truncated = truncateMessage(content, DISCORD_MAX_MESSAGE_LENGTH).firstOrNull() ?: content
        return discordInteractionFollowup(client, appId, interaction.token, truncated, ephemeral)
    }

    /** Followup with components — defer ke baad picker bhejdo. */
    private suspend fun sendSlashFollowupComponents(
        interaction: DiscordInteraction, title: String, components: List<JsonObject>
    ): Boolean {
        val appId = appId ?: return false
        val result = withContext(Dispatchers.IO) {
            client.callJson(
                "POST",
                "/webhooks/$appId/${interaction.token}",
                buildJsonObject {
                    put("content", title)
                    put("flags", DiscordMessageFlag.EPHEMERAL)
                    put("components", kotlinx.serialization.json.JsonArray(components))
                }
            )
        }
        return result !is DiscordApiResult.Error
    }

    /** Asal `_send_model_picker` — gateway model picker (2-step). */
    suspend fun sendModelPicker(interaction: DiscordInteraction, providers: List<String>): Boolean {
        val components = discordModelPickerComponents(interaction.id, providers, emptyList(), "provider")
        return discordRespondToInteraction(
            client, interaction.id, interaction.token,
            DiscordInteractionCallbackType.CHANNEL_MESSAGE_WITH_SOURCE,
            buildJsonObject {
                put("content", "Provider chuno:")
                put("flags", DiscordMessageFlag.EPHEMERAL)
                put("components", kotlinx.serialization.json.JsonArray(components))
            }
        )
    }

    // -- Prompts ------------------------------------------------------------

    /** Asal `prompt` — agent ko prompt do (webhook / DM / status). */
    suspend fun prompt(prompt: String): Map<String, Any?> {
        val destination = config.homeChannel ?: config.homeChannelName
        if (destination.isNullOrBlank()) return mapOf("error" to "No home channel configured")
        val channelId = if (destination.all { it.isDigit() }) {
            destination
        } else {
            resolveChannelByName(destination)?.id ?: return mapOf("error" to "Home channel nahi mila: $destination")
        }
        val result = sender.send(channelId, prompt)
        return if (result.success) {
            mapOf("success" to true, "channel_id" to channelId, "message_id" to result.messageId)
        } else {
            mapOf("error" to (result.error ?: "send failed"))
        }
    }

    private fun resolveChannelByName(name: String): DiscordChannel? {
        // Guild channel list ke liye guild_id chahiye — home channel
        // naam se resolve HermesApp wiring me hota hai (guild pata ho toh).
        // Yahan sirf cache dekho.
        return channelCache.values.firstOrNull { it.name == name }
    }

    /** Asal `notify_status` — status message (home channel me, edit karke). */
    suspend fun notifyStatus(message: String): Boolean {
        val channelId = config.homeChannel ?: return false
        val existingId = statusMessageIds[channelId]
        return if (existingId != null) {
            val result = sender.editMessage(channelId, existingId, message)
            result.success
        } else {
            val result = sender.send(channelId, message)
            if (result.success && result.messageId != null) {
                statusMessageIds[channelId] = result.messageId
            }
            result.success
        }
    }

    /** Asal `send_message_to_channel` — kisi bhi channel me bhejo. */
    suspend fun sendMessageToChannel(channelId: String, message: String): Map<String, Any?> {
        val result = sender.send(channelId, message)
        return if (result.success) {
            mapOf("success" to true, "message_id" to result.messageId)
        } else {
            mapOf("error" to (result.error ?: "send failed"))
        }
    }

    /** Asal `send_image` — image bhejdo (file ya URL). */
    suspend fun sendImage(channelId: String, imagePath: String, caption: String = ""): Map<String, Any?> {
        val result = if (imagePath.startsWith("http://") || imagePath.startsWith("https://")) {
            sender.sendImage(channelId, imagePath, caption)
        } else {
            sender.sendImageFile(channelId, imagePath, caption)
        }
        return if (result.success) {
            mapOf("success" to true, "message_id" to result.messageId)
        } else {
            mapOf("error" to (result.error ?: "send failed"))
        }
    }

    /** Asal `get_active_threads` — bot threads ki list. */
    fun getActiveThreads(): List<String> = botThreads.toList()

    /** Asal `get_voice_info` — voice join ki jaankari (guild → channel). */
    fun getVoiceInfo(): Map<String, Map<String, Any?>> {
        return voice.joinedGuilds().mapValues { (_, join) ->
            mapOf<String, Any?>(
                "channel_id" to join.channelId,
                "text_channel_id" to join.textChannelId,
                "joined_at_millis" to join.joinedAtMillis
            )
        }
    }

    /** Asal `join_voice` / `leave_voice` — voice channel join/leave. */
    fun joinVoice(guildId: String, channelId: String, selfDeaf: Boolean = true, textChannelId: String? = null): Boolean {
        return voice.joinVoiceChannel(guildId, channelId, textChannelId)
    }

    fun leaveVoice(guildId: String) {
        voice.leaveVoiceChannel(guildId)
    }

    /** Asal `voice_playback_available` — Android par false (Opus/UDP nahi). */
    fun voicePlaybackAvailable(): Boolean = false

    /** Asal `get_health` — platform health. */
    fun health(): Map<String, Any?> {
        val gw = gateway
        val probe = gw?.readHealth()
        return mapOf(
            "platform" to "discord",
            "state" to state.name.lowercase(),
            "connected" to (state == DiscordConnectionState.CONNECTED),
            "gateway_healthy" to (probe?.healthy ?: false),
            "gateway_reason" to (probe?.reason ?: "n/a"),
            "gateway_latency_millis" to probe?.latencyMillis,
            "bot_username" to botUsername,
            "bot_threads" to botThreads.size,
            "fatal_error" to fatalError
        )
    }

    // -- Liveness -----------------------------------------------------------

    /**
     * Asal `_liveness_loop` — probe interval par probe; fail par reconnect.
     * READY probe: websocket open? last dispatch/heartbeat time?
     * Threshold fail par reconnect.
     */
    private fun startLivenessProbe() {
        livenessJob?.cancel()
        livenessJob = scope.launch {
            val intervalMs = (config.livenessIntervalSeconds * 1000).toLong().coerceAtLeast(5_000)
            delay(intervalMs)
            while (state == DiscordConnectionState.CONNECTED) {
                val probe = gateway?.readHealth()
                val healthy = probe?.healthy ?: false
                if (!healthy) {
                    livenessFailures++
                    Log.w(TAG, "Liveness probe fail #$livenessFailures (${probe?.reason})")
                    if (livenessFailures >= config.livenessFailureThreshold) {
                        Log.w(TAG, "Liveness ${config.livenessFailureThreshold} fail — reconnect kar rahe hain")
                        livenessFailures = 0
                        suppressNextClose = true
                        gateway?.disconnect()
                        delay(500)
                        gateway?.connect()
                        return@launch
                    }
                } else {
                    livenessFailures = 0
                }
                delay(intervalMs)
            }
        }
    }

    // -- Missed-message backfill --------------------------------------------

    /**
     * Asal `_backfill_missed_messages` — startup par (restart ke beech
     * ke messages). Home channels + free channels + config channels.
     * Har channel ka cursor recovery ledger se aata hai.
     */
    private suspend fun runMissedMessageBackfill() {
        val channels = mutableSetOf<String>()
        config.homeChannel?.let { if (it.all { c -> c.isDigit() }) channels.add(it) }
        channels.addAll(auth.freeResponseChannels)
        channels.addAll(discordCsvSet(config.missedMessageBackfillChannelsCsv))
        var dispatched = 0
        for (channelId in channels) {
            if (dispatched >= config.missedMessageBackfillMaxDispatches) break
            val lastId = recovery.getCursor(channelId) ?: continue
            try {
                val messages = withContext(Dispatchers.IO) {
                    client.listChannelMessages(
                        channelId, after = lastId,
                        limit = config.missedMessageBackfillLimit.coerceIn(1, 100)
                    )
                }
                for (msg in messages) {
                    if (dispatched >= config.missedMessageBackfillMaxDispatches) break
                    if (msg.author.id == botId) continue
                    if (dispatchDiscordMessage(msg)) dispatched++
                }
            } catch (e: Exception) {
                Log.w(TAG, "Backfill fail (channel $channelId): ${e.message}")
            }
        }
        if (dispatched > 0) Log.i(TAG, "Missed backfill: $dispatched message dispatch kiye")
    }

    // -- Post-connect init ---------------------------------------------------

    /**
     * Asal `_post_connect_initialization` — slash sync + username resolve
     * + voice rejoin. Recovery ledger pehle se hi recordMessage /
     * getCursor se chal raha hai (bootstrap ki zaroorat nahi — JSON file
     * khud banta hai).
     */
    private suspend fun runPostConnectInitialization() {
        val me = botUser ?: return
        try {
            val summary = commandSync.syncCommands(me.id, config.commandSyncPolicy)
            if (summary != null) {
                Log.i(TAG, "Slash sync: ${summary.updated} updated, ${summary.created} created, ${summary.deleted} deleted")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Slash sync fail: ${e.message}")
        }
        // Voice rejoin — jo guilds me pehle join the.
        for ((guildId, info) in voice.joinedGuilds()) {
            voice.joinVoiceChannel(guildId, info.channelId, info.textChannelId)
        }
    }

    /** Asal `_resolve_allowed_usernames` — username entries ko ID me badlo. */
    private suspend fun resolveAllowedUsernames() {
        val entries = discordCsvSet(config.allowedUsersCsv)
        val usernames = entries.filter { it != "*" && it.toLongOrNull() == null }
        if (usernames.isEmpty()) return
        val guildId = config.dmRoleAuthGuild ?: return
        for (username in usernames) {
            if (username in usernameResolvedIds) continue
            try {
                val members = withContext(Dispatchers.IO) {
                    client.searchGuildMembers(guildId, username)
                }
                val member = members.firstOrNull()
                if (member?.user != null) {
                    usernameResolvedIds.add(username)
                    Log.i(TAG, "Username resolve: $username -> ${member.user.id}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Username resolve fail ($username): ${e.message}")
            }
        }
    }

    // -- Persistence ----------------------------------------------------------

    private fun loadPersistedState() {
        val gatewayDir = homeDir?.let { File(it, "gateway") } ?: return
        try {
            val threadsFile = File(gatewayDir, DISCORD_THREADS_FILENAME)
            if (threadsFile.isFile) {
                val root = DiscordJson.parseToJsonElement(threadsFile.readText())
                (root as? JsonObject)?.get("thread_ids")?.let { element ->
                    val arr = element as? kotlinx.serialization.json.JsonArray ?: return@let
                    botThreads.addAll(arr.map { it.jsonPrimitive.content })
                }
            }
            val nonConvFile = File(gatewayDir, DISCORD_NONCONVERSATIONAL_FILENAME)
            if (nonConvFile.isFile) {
                val root = DiscordJson.parseToJsonElement(nonConvFile.readText())
                (root as? JsonObject)?.get("message_ids")?.let { element ->
                    val arr = element as? kotlinx.serialization.json.JsonArray ?: return@let
                    nonconversationalMessageIds.addAll(arr.map { it.jsonPrimitive.content })
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Persisted Discord state load fail: ${e.message}")
        }
    }

    private fun persistThreads() {
        val gatewayDir = homeDir?.let { File(it, "gateway") } ?: return
        scope.launch {
            try {
                gatewayDir.mkdirs()
                val file = File(gatewayDir, DISCORD_THREADS_FILENAME)
                val json = buildJsonObject {
                    put("thread_ids", kotlinx.serialization.json.buildJsonArray {
                        for (id in botThreads) add(kotlinx.serialization.json.JsonPrimitive(id))
                    })
                }
                file.writeText(DiscordJson.encodeToString(JsonObject.serializer(), json))
            } catch (e: Exception) {
                Log.w(TAG, "Thread state save fail: ${e.message}")
            }
        }
    }

    // -- Config helpers -------------------------------------------------------

    /** Asal `get_config` — token ke bina config (redacted). */
    fun configSummary(): Map<String, Any?> {
        return mapOf(
            "platform" to "discord",
            "bot_username" to botUsername,
            "require_mention" to config.requireMention,
            "auto_thread" to config.autoThread,
            "reply_to_mode" to config.replyToMode,
            "slash_commands" to DISCORD_NATIVE_SLASH_SPECS.size,
            "voice_receive_supported" to false,
            "voice_playback_supported" to false
        )
    }
}

/** Slash help text — native specs se (asal `/help` ka roop). */
private fun discordSlashHelpText(): String {
    val lines = DISCORD_NATIVE_SLASH_SPECS.joinToString("\n") { spec ->
        "/${spec.name} — ${spec.description}"
    }
    return "Hermes Discord commands:\n$lines"
}

/** Slash handler ka natija — text, picker, deferred, ya error. */
sealed class DiscordSlashResult {
    data class Text(val text: String, val ephemeral: Boolean = false) : DiscordSlashResult()
    data class Picker(val title: String, val components: List<JsonObject>) : DiscordSlashResult()
    object Deferred : DiscordSlashResult()
    data class Error(val message: String) : DiscordSlashResult()
}
