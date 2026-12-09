package com.hermes.agent.plugins.platforms.slack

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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Slack adapter — asal `plugins/platforms/slack/adapter.py`
// (`SlackAdapter`, 6944 lines) ka Android roop.
//
// Asal slack-bolt (Socket Mode) par chalta hai; Android par koi
// slack-bolt nahi — Slack Web API (`SlackApiClient`) + Socket Mode
// websocket (`SlackSocketModeClient`) seedha OkHttp se chalte hain.
// Connection ke do mode asal jaise hi:
//  - Socket Mode websocket (default): message / app_mention /
//    reaction / slash_commands / interactive events; watchdog se
//    reconnect; dedup 1h (reconnect replay).
//  - REST: send/edit/reactions/threads/channels/slash reply.
//
// Android form: Socket Mode loop foreground service ke andar chalta hai
// (`HermesService` jaisi service se `connect()` bulaya jata hai);
// WorkManager long-lived socket ke liye sahi nahi (15-min floor, doze).
// Token sirf Keystore/config se aata hai — kabhi code me nahi.

/** Dedup cap — asal `MessageDeduplicator` jaisa (Discord sibling: 4096). */
const val SLACK_DEDUP_CAP = 4096

/** Asal `_STATUS_MESSAGE_IDS_MAX` jaisa — status bubble cache. */
const val SLACK_ADAPTER_STATUS_CACHE_MAX = 2000

/** Send ka natija — asal `SendResult` (base.py) ka Slack roop. */
data class SlackSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val retryable: Boolean = false,
    val retryAfter: Double? = null,
    val errorKind: String? = null,
    val rawResponse: JsonObject? = null
)

/** Thread context cache entry — asal `_ThreadContextCache`. */
data class SlackThreadContextCache(
    val content: String,
    val fetchedAtMillis: Long = System.currentTimeMillis(),
    val messageCount: Int = 0,
    val parentText: String = "",
    val parentUserId: String = "",
    val messages: List<JsonObject> = emptyList()
)

/** Native streaming state — asal `_NativeTaskCardStream` jaisa. */
data class SlackNativeStreamState(
    val teamId: String,
    val channel: String,
    val threadTs: String,
    val streamTs: String = "",
    val stopped: Boolean = false,
    val sent: String = "",
    val started: Boolean = false
)

/**
 * Slack adapter.
 *
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation(sessionId, text)` se jodta hai aur
 *   `TurnResult.finalMessage.content` wapas deta hai). Null matlab
 *   jawab nahi (observed-only message).
 * @param homeDir Hermes home (state files ke liye).
 * @param httpClient custom OkHttp — null = default client.
 */
class SlackAdapter(
    private val config: SlackAdapterConfig,
    private val onMessage: suspend (SlackInboundEvent) -> String?,
    private val homeDir: File? = null,
    httpClient: okhttp3.OkHttpClient? = null
) {
    private val http: okhttp3.OkHttpClient = httpClient ?: defaultSlackHttpClient()
    private val auth: SlackAuthContext = slackAuthContextFromConfig(config)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Primary workspace client (pehla token jeetta hai). */
    private var primaryClient: SlackApiClient? = null
    /** Per-workspace clients — asal `_team_clients`. */
    private val teamClients = ConcurrentHashMap<String, SlackApiClient>()
    /** Per-workspace bot identity — asal `_team_bot_user_ids` / `_team_bot_names`. */
    private val teamBotUserIds = ConcurrentHashMap<String, String>()
    private val teamBotNames = ConcurrentHashMap<String, String>()
    /** Channel → owning team — asal `_channel_team` / `_channel_teams`. */
    private val channelTeam = ConcurrentHashMap<String, String>()
    private val channelTeams = ConcurrentHashMap<String, MutableSet<String>>()

    @Volatile var state: SlackConnectionState = SlackConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set
    @Volatile var fatalErrorCode: String? = null
        private set

    private var botUserId: String? = null
    private var botDisplayName: String? = null
    private var appToken: String? = null
    private var socketMode: SlackSocketModeClient? = null
    private var reconnectJob: Job? = null

    /** Dedup — asal `MessageDeduplicator` (TTL 1h, cap 4096). */
    private val dedupSeen = LinkedHashMap<String, Long>()
    private val dedupMutex = Mutex()
    /** Pehle se process ki gayi message ts — asal `_processed_message_ts`. */
    private val processedMessageTs = ConcurrentHashMap<String, Long>()
    /** Bot ki bheji message ts — asal `_bot_message_ts`. */
    private val botMessageTs = ConcurrentHashMap.newKeySet<String>()
    /** @mentioned threads — asal `_mentioned_threads`. */
    private val mentionedThreads = ConcurrentHashMap.newKeySet<String>()
    /** Approval/clarify resolved — asal `_approval_resolved` / `_clarify_resolved`. */
    private val approvalResolved = ConcurrentHashMap<String, Boolean>()
    private val clarifyResolved = ConcurrentHashMap<String, Boolean>()
    /** clarify_id → (channel, ts, question) — asal `_clarify_messages`. */
    private val clarifyMessages = ConcurrentHashMap<String, Triple<String, String, String>>()
    /** Model picker state — asal `_model_picker_state` (cap 100). */
    private val modelPickerState = ConcurrentHashMap<String, Map<String, Any?>>()
    /** Status bubble ts — asal `_status_message_ids` (channel, thread, key) → ts. */
    private val statusMessageIds = ConcurrentHashMap<Triple<String, String, String>, String>()
    /** Thread context cache — asal `_thread_context_cache` (60s TTL). */
    private val threadContextCache = ConcurrentHashMap<String, SlackThreadContextCache>()
    /** Slash contexts — asal `_slash_command_contexts` (team, channel, user) → ctx. */
    private val slashCommandContexts = ConcurrentHashMap<String, Map<String, Any?>>()
    /** User/channel name caches — asal `_user_name_cache` / `_channel_name_cache`. */
    private val userNameCache = ConcurrentHashMap<Pair<String, String>, String>()
    private val channelNameCache = ConcurrentHashMap<Pair<String, String>, String>()
    private val userIsBotCache = ConcurrentHashMap<Pair<String, String>, Boolean>()
    /** DM conversation cache — asal `_dm_conversation_cache` (team:user → D...). */
    private val dmConversationCache = ConcurrentHashMap<String, String>()
    /** Active assistant statuses — asal `_active_status_threads`. */
    private val activeStatusThreads = ConcurrentHashMap<Triple<String, String, String>, Map<String, Any?>>()
    /** Native streams — asal `_native_task_card_streams`. */
    private val nativeStreams = ConcurrentHashMap<String, SlackNativeStreamState>()
    /** Title ek baar set — asal `_titled_assistant_threads`. */
    private val titledAssistantThreads = ConcurrentHashMap.newKeySet<String>()
    /** Assistant thread metadata — asal `_assistant_threads`. */
    private val assistantThreads = ConcurrentHashMap<Triple<String, String, String>, Map<String, String>>()
    /** Agent-view contexts — asal `_agent_view_contexts` (team, user) → ctx. */
    private val agentViewContexts = ConcurrentHashMap<Pair<String, String>, Map<String, String>>()
    /** Thread rehydration check — asal `_thread_rehydration_checked`. */
    private val threadRehydrationChecked = ConcurrentHashMap.newKeySet<String>()
    /** Reaction lifecycle — asal `_reacting_message_ids`. */
    private val reactingMessageIds = ConcurrentHashMap.newKeySet<String>()
    /** Native stream unsupported — asal `_native_stream_unsupported`. */
    @Volatile private var nativeStreamUnsupported = false
    /** Agent Sessions API available — asal `_sdk_supports_agent_sessions`. */
    @Volatile private var agentSessionsSupported = false

    private fun setFatalError(code: String, message: String) {
        fatalErrorCode = code
        fatalError = message
        state = SlackConnectionState.FATAL
        Log.e(TAG, "[Slack] Fatal: $code — $message")
    }

    private suspend fun rememberDedup(key: String): Boolean {
        val now = System.currentTimeMillis()
        val ttlMs = (SLACK_DEDUP_TTL_SECONDS * 1000).toLong()
        return dedupMutex.withLock {
            val seenAt = dedupSeen[key]
            if (seenAt != null && now - seenAt < ttlMs) return true
            dedupSeen[key] = now
            while (dedupSeen.size > SLACK_DEDUP_CAP) {
                val oldest = dedupSeen.keys.firstOrNull() ?: break
                dedupSeen.remove(oldest)
            }
            false
        }
    }

    private fun rememberProcessedMessageTs(ts: String) {
        if (ts.isBlank()) return
        processedMessageTs[ts] = System.currentTimeMillis()
        while (processedMessageTs.size > SLACK_PROCESSED_TS_MAX) {
            val oldest = processedMessageTs.minByOrNull { it.value }?.key ?: break
            processedMessageTs.remove(oldest)
        }
    }

    private fun trimBotMessageTimestamps() {
        while (botMessageTs.size > SLACK_PROCESSED_TS_MAX) {
            val oldest = botMessageTs.firstOrNull() ?: break
            botMessageTs.remove(oldest)
        }
    }

    private fun rememberChannelTeam(channelId: String, teamId: String) {
        if (channelId.isBlank() || teamId.isBlank()) return
        val claimants = channelTeams.getOrPut(channelId) { ConcurrentHashMap.newKeySet() }
        claimants.add(teamId)
        if (claimants.size == 1) {
            channelTeam[channelId] = teamId
        } else {
            // Ambiguous id — last-writer-wins nahi; drop karo.
            channelTeam.remove(channelId)
        }
        while (channelTeam.size > SLACK_CHANNEL_TEAM_MAX) {
            val oldest = channelTeam.keys.firstOrNull() ?: break
            channelTeam.remove(oldest)
        }
    }

    /** Asal `_get_client` — chat/team se workspace client. */
    fun clientFor(chatId: String, teamId: String? = null): SlackApiClient? {
        if (!teamId.isNullOrBlank()) return teamClients[teamId] ?: primaryClient
        val team = channelTeam[chatId]
        if (!team.isNullOrBlank()) return teamClients[team] ?: primaryClient
        return primaryClient
    }

    /**
     * Asal `connect` — Socket Mode se jodo.
     * Bot token (xoxb) + app token (xapp) dono chahiye; pehle `auth.test`
     * har workspace ke liye, phir Socket Mode websocket.
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        if (config.botToken.isBlank()) {
            setFatalError("missing_SLACK_BOT_TOKEN", "SLACK_BOT_TOKEN not configured.")
            return false
        }
        if (config.appToken.isBlank()) {
            setFatalError("missing_SLACK_APP_TOKEN", "SLACK_APP_TOKEN not configured.")
            return false
        }
        state = SlackConnectionState.CONNECTING
        val botTokens = loadSlackBotTokens(config.botToken)
        if (botTokens.isEmpty()) {
            setFatalError("missing_SLACK_BOT_TOKEN", "SLACK_BOT_TOKEN not configured.")
            return false
        }
        return try {
            // Purana handler band karo — zombie double-respond karta hai (asal #18187).
            disconnectSocketOnly()
            botUserId = null
            botDisplayName = null
            teamClients.clear()
            teamBotUserIds.clear()
            teamBotNames.clear()
            appToken = config.appToken
            var first = true
            for (token in botTokens) {
                val client = SlackApiClient(token, http)
                val authTest = client.authTest()
                if (authTest == null || !authTest.ok) {
                    Log.w(TAG, "[Slack] auth.test fail ek token ke liye — skip")
                    continue
                }
                val teamId = authTest.teamId.orEmpty()
                if (teamId.isNotEmpty()) {
                    teamClients[teamId] = client
                    authTest.userId?.let { teamBotUserIds[teamId] = it }
                    authTest.user?.let { teamBotNames[teamId] = it }
                }
                if (first) {
                    primaryClient = client
                    botUserId = authTest.userId
                    botDisplayName = authTest.user
                    first = false
                }
                Log.i(TAG, "[Slack] Workspace authed: ${authTest.team} ($teamId)")
            }
            if (primaryClient == null) {
                setFatalError("invalid_auth", "Koi workspace auth.test pass nahi hua.")
                return false
            }
            val socket = SlackSocketModeClient(
                appToken = config.appToken,
                onEnvelope = { parsed -> handleSocketEnvelope(parsed) },
                onConnected = { state = SlackConnectionState.CONNECTED },
                onDisconnected = { reason ->
                    Log.w(TAG, "[Slack] Socket disconnected: $reason")
                    if (state == SlackConnectionState.CONNECTED) {
                        state = SlackConnectionState.DEGRADED
                        scheduleReconnect("socket disconnected: $reason")
                    }
                },
                onPingFailed = { scheduleReconnect("socket watchdog: ping stale") },
                httpClient = http
            )
            socketMode = socket
            socket.connect()
            state = SlackConnectionState.CONNECTED
            Log.i(TAG, "[Slack] Socket Mode connected (${teamClients.size} workspace(s))")
            if (auth.allowBots != SLACK_ALLOW_BOTS_NONE) {
                Log.i(TAG, "[Slack] allow_bots=${auth.allowBots} — bot-to-bot ke liye manifest me " +
                    "message.channels / message.groups / message.im subscribe hona chahiye, aur " +
                    "doosre bot ki user id SLACK_ALLOWED_USERS me.")
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "[Slack] Connection failed: ${e.message}", e)
            state = SlackConnectionState.DEGRADED
            scheduleReconnect("connect exception: ${e.message}")
            false
        }
    }

    /** Asal `_restart_socket_mode` — dobara jodo (backoff ke saath). */
    private fun scheduleReconnect(reason: String) {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var delayMs = 5_000L
            repeat(5) { attempt ->
                delay(delayMs)
                Log.i(TAG, "[Slack] Reconnect try ${attempt + 1}: $reason")
                if (connect(isReconnect = true)) return@launch
                delayMs = (delayMs * 2).coerceAtMost(120_000L)
            }
            Log.e(TAG, "[Slack] Reconnect 5 try fail — fatal nahi, agla tick retry karega")
        }
    }

    /** Sirf socket band karo (connect ke andar purana handler saaf karne ke liye). */
    private fun disconnectSocketOnly() {
        try {
            socketMode?.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "[Slack] Socket stop galti: ${e.message}")
        }
        socketMode = null
    }

    /** Asal `disconnect` — socket + jobs band karo. */
    fun disconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        disconnectSocketOnly()
        scope.cancel()
        state = SlackConnectionState.DISCONNECTED
    }

    // ── Socket Mode dispatch ─────────────────────────────────────────────

    private suspend fun handleSocketEnvelope(parsed: SlackSocketEnvelopeParsed) {
        val payload = parsed.payload ?: return
        when (parsed.kind) {
            SlackEnvelopeKind.EVENTS_API -> handleEventsApiEnvelope(payload)
            SlackEnvelopeKind.SLASH_COMMANDS -> handleSlashCommandEnvelope(payload)
            SlackEnvelopeKind.INTERACTIVE -> handleInteractiveEnvelope(payload)
            else -> {}
        }
    }

    /** Asal `_register_bolt_handlers` ka events_api hissa. */
    private suspend fun handleEventsApiEnvelope(payload: JsonObject) {
        val event = payload["event"]?.jsonObject ?: return
        val eventType = event["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        when (eventType) {
            "message", "app_mention" -> {
                val message = runCatching {
                    SlackJson.decodeFromJsonElement(SlackMessage.serializer(), event)
                }.getOrNull() ?: return
                handleSlackMessage(message, payload)
            }
            "app_home_opened" -> handleAppHomeOpened(event)
            "app_context_changed" -> handleAppContextChanged(event)
            "file_shared" -> handleFileShared(event)
            "file_created", "file_change" -> {
                // Ack-only (asal _noop) — "unhandled request" noise na ho.
            }
            "reaction_added" -> handleSlackReaction(event, removed = false)
            "reaction_removed" -> handleSlackReaction(event, removed = true)
            "assistant_thread_started", "assistant_thread_context_changed" ->
                handleAssistantThreadLifecycle(event)
            else -> {
                // Asal catch-all ack — unknown types bhi ack hote hain taaki
                // Slack failure rate 95% na chhoo le (Event Subscriptions band na ho).
                Log.d(TAG, "[Slack] Ignoring unhandled event type=$eventType")
            }
        }
    }

    /** Asal `_handle_slash_command` — slash envelope se command banao. */
    private suspend fun handleSlashCommandEnvelope(payload: JsonObject) {
        val command = runCatching {
            SlackJson.decodeFromJsonElement(SlackSlashCommand.serializer(), payload)
        }.getOrNull() ?: return
        handleSlashCommand(command)
    }

    /** Asal block_actions / button clicks. */
    private suspend fun handleInteractiveEnvelope(payload: JsonObject) {
        val type = payload["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val actions = payload["actions"]?.jsonArray ?: return
        val action = actions.firstOrNull() as? JsonObject ?: return
        val actionId = action["action_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        when {
            actionId in SLACK_MODEL_PICKER_ACTION_IDS -> handleModelPickerAction(payload, action)
            actionId.startsWith("hermes_clarify_choice_") || actionId == "hermes_clarify_other" ->
                handleClarifyAction(payload, action)
            actionId == "hermes_feedback" -> handleFeedbackAction(payload, action)
            actionId.startsWith("hermes_approval_") || actionId in APPROVAL_CHOICE_IDS ->
                handleApprovalAction(payload, action)
            actionId.startsWith("hermes_confirm_") || actionId in CONFIRM_CHOICE_IDS ->
                handleSlashConfirmAction(payload, action)
            else -> Log.d(TAG, "[Slack] Unknown block_action $actionId (ignored)")
        }
        @Suppress("UNUSED_VARIABLE")
        val ignored = type
    }

    companion object {
        private const val TAG = "SlackAdapter"
        /** Asal `_APPROVAL_CHOICES` — approval button action IDs. */
        val APPROVAL_CHOICE_IDS = setOf(
            "hermes_approval_allow_once", "hermes_approval_allow_session",
            "hermes_approval_allow_always", "hermes_approval_deny"
        )
        /** Asal `_CONFIRM_CHOICES` — slash-confirm button action IDs. */
        val CONFIRM_CHOICE_IDS = setOf(
            "hermes_confirm_yes", "hermes_confirm_no"
        )
    }

    // ── Inbound: prefilter + gating ──────────────────────────────────────

    /**
     * Asal `_prefilter_inbound` — dedup, bot drop, edit guard.
     * Null = drop karo; warna (event, teamId, channelId).
     */
    private suspend fun prefilterInbound(
        event: SlackMessage,
        payload: JsonObject?
    ): Triple<SlackMessage, String, String>? {
        val ts = event.ts.orEmpty()
        val channelId = event.channel.orEmpty()
        val teamId = event.team.orEmpty()
        // Dedup: Socket Mode reconnect replay (1h TTL).
        val dedupKey = "${teamId}:${channelId}:${ts}:${event.clientMsgId.orEmpty()}"
        if (ts.isNotEmpty() && rememberDedup(dedupKey)) {
            Log.d(TAG, "[Slack] Dedup drop: $dedupKey")
            return null
        }
        // Edit: pehle se process ki gayi ts ka edit dobara jawab na de.
        val subtype = event.subtype.orEmpty()
        if (subtype == "message_changed") {
            val editedTs = event.edited?.get("ts")?.jsonPrimitive?.contentOrNull
            if (!editedTs.isNullOrBlank() && processedMessageTs.containsKey(editedTs)) {
                return null
            }
            // `message_changed` ka andar wala message nikalo.
            val inner = payload?.get("event")?.jsonObject?.get("message")?.jsonObject
            if (inner != null) {
                val innerMsg = runCatching {
                    SlackJson.decodeFromJsonElement(SlackMessage.serializer(), inner)
                }.getOrNull()
                if (innerMsg != null) {
                    return prefilterInbound(innerMsg.copy(channel = channelId, team = teamId), payload)
                }
            }
            return null
        }
        if (subtype == "message_deleted" || subtype == "message_replied") return null
        // Bot ka apna message — `_drop_bot_sender` (peer bot alag se).
        if (event.declaresBotSender && event.botId != null) {
            val botId = event.botId
            val ownBot = teamBotUserIds.values.any { it == event.user } || botId == botUserId
            if (ownBot) return null
        }
        return Triple(event, teamId, channelId)
    }

    /** Asal `_drop_bot_sender` — apne bot ka message drop karo. */
    private fun dropBotSender(event: SlackMessage, teamId: String): Boolean {
        if (!event.declaresBotSender) return false
        val ownUid = teamBotUserIds[teamId] ?: botUserId
        return event.user != null && event.user == ownUid
    }

    /** Asal `_peer_bot_drop` — doosre bot ka message (allow_bots gate). */
    private suspend fun peerBotDrop(
        event: SlackMessage,
        userId: String,
        botUid: String?,
        channelId: String,
        teamId: String,
        isMentioned: Boolean
    ): Boolean {
        if (!event.declaresBotSender) return false
        if (event.user == null) {
            // Workflow/app post (user=None) — allow_bots bypass se authorize ho sakta hai.
            return !auth.botMessagesAllowed(isMentioned)
        }
        // api_human_users hamesha human — unhe drop nahi karte.
        val isBot = resolveUserIsBot(event.user, channelId, teamId)
        if (!isBot) return false
        return !auth.botMessagesAllowed(isMentioned)
    }

    /** Asal `_early_reject_unauthorized` — allowlist se pehle reject. */
    private fun earlyRejectUnauthorized(userId: String, channelId: String, isDm: Boolean): Boolean {
        if (userId.isBlank()) return true
        if (!auth.isUserAuthorized(userId, isBot = false)) return true
        if (auth.isIgnoredChannel(channelId)) return true
        if (!auth.isChannelAllowed(channelId, isDm)) return true
        return false
    }

    /**
     * Asal `_channel_gate_allows` — channel gating: ignored/allowed/
     * require_mention/free-response/thread rules.
     */
    private suspend fun channelGateAllows(
        channelId: String,
        routingText: String,
        botUid: String?,
        isMentioned: Boolean,
        isThreadReply: Boolean,
        eventThreadTs: String?,
        userId: String,
        teamId: String,
        isDm: Boolean,
        forceProcess: Boolean
    ): Boolean {
        if (forceProcess) return true
        if (auth.isIgnoredChannel(channelId)) return false
        if (!auth.isChannelAllowed(channelId, isDm)) return false
        if (channelId in auth.requireMentionChannels && !isMentioned) return false
        if (auth.strictMention && !isMentioned) return false
        if (auth.ignoreOtherUserMentions) {
            val selfUids = setOfNotNull(botUid, botUserId).filter { it.isNotEmpty() }.toSet()
            if (slackMessageAddressedToOtherUser(routingText, selfUids)) return false
        }
        if (isThreadReply) {
            // Thread reply: free-response ya bot ki thread ho toh mention nahi chahiye.
            val threadKey = "$teamId:$channelId:${eventThreadTs.orEmpty()}"
            if (threadKey in mentionedThreads) return true
            if (botMessageTs.contains("$teamId:${eventThreadTs.orEmpty()}")) return true
            if (auth.threadRequireMention && !isMentioned) return false
            if (!isMentioned && !auth.isFreeChannel(channelId)) return false
            return true
        }
        if (!isMentioned && !auth.isFreeChannel(channelId)) return false
        return true
    }

    /** Asal `_apply_bot_mention` — mention strip + thread register. */
    private fun applyBotMention(
        text: String,
        botUid: String?,
        threadTs: String?,
        teamId: String,
        channelId: String
    ): String {
        val stripped = slackStripBotMentions(text, botUid)
        if (!threadTs.isNullOrBlank()) {
            mentionedThreads.add("$teamId:$channelId:$threadTs")
            while (mentionedThreads.size > SLACK_PROCESSED_TS_MAX) {
                val oldest = mentionedThreads.firstOrNull() ?: break
                mentionedThreads.remove(oldest)
            }
        }
        return stripped
    }

    /** Asal `_session_thread_ts` — thread ts resolve (DM me root = ts). */
    private fun sessionThreadTs(event: SlackMessage, ts: String, isDm: Boolean): String? {
        val threadTs = event.threadTs
        if (!threadTs.isNullOrBlank()) return threadTs
        return if (isDm) ts else null
    }

    /** Asal `_handle_slack_message` — entry point (prefilter + impl). */
    suspend fun handleSlackMessage(event: SlackMessage, payload: JsonObject? = null) {
        val accepted = prefilterInbound(event, payload) ?: return
        handleSlackMessageImpl(accepted.first, payload, accepted.second, accepted.third)
    }

    /** Asal `_handle_slack_message_impl` — poora inbound flow. */
    private suspend fun handleSlackMessageImpl(
        event: SlackMessage,
        payload: JsonObject?,
        dedupTeamId: String,
        channelIdArg: String
    ) {
        var channelId = channelIdArg.ifBlank { event.channel.orEmpty() }
        val originalText = event.text.orEmpty()
        // "!" → "/" rewrite (sirf known gateway commands ke liye).
        val commandProbeText = rewriteSlackKnownBangCommand(originalText.trimStart()) { cmd ->
            isKnownGatewayCommand(cmd)
        }
        val isCommandText = commandProbeText.startsWith("/")
        var text = if (commandProbeText != originalText.trimStart()) commandProbeText else originalText
        // Quoted/forwarded block text flat `text` me nahi hota — jodo (commands ko chhodo).
        val blocks = event.blocks
        if (blocks != null && !isCommandText) {
            val extra = extractAdditionalTextFromSlackBlocks(
                blocks, text, teamBotUserIds[dedupTeamId] ?: botUserId ?: ""
            )
            if (extra.isNotEmpty()) text = if (text.isBlank()) extra else "$text\n$extra"
        }
        text = appendLinkUnfurls(text, event.attachments)
        val ts = event.ts.orEmpty()
        val teamId = dedupTeamId.ifBlank { event.team.orEmpty() }
        val userId = event.user.orEmpty()
        if (teamId.isNotEmpty() && channelId.isNotEmpty()) rememberChannelTeam(channelId, teamId)
        val channelType = event.channelType.orEmpty().ifBlank {
            if (channelId.startsWith("D")) "im" else ""
        }
        val isDm = channelType in setOf("im", "mpim")
        val isOneToOneDm = channelType == "im"
        if (isDm && auth.disableDms) {
            Log.i(TAG, "[Slack] DM ignored (disable_dms): channel=$channelId user=$userId")
            return
        }
        if (earlyRejectUnauthorized(userId, channelId, isDm)) return
        val threadTs = sessionThreadTs(event, ts, isDm)
        val botUid = teamBotUserIds[teamId] ?: botUserId
        val routingText = slackMentionDetectionText(event).ifBlank { originalText }
        val isMentioned = (botUid != null && "<@$botUid>" in routingText) ||
            auth.matchesMentionPatterns(routingText)
        val eventThreadTs = event.threadTs
        val isThreadReply = !eventThreadTs.isNullOrBlank() && eventThreadTs != ts
        val forceProcess = false
        if (peerBotDrop(event, userId, botUid, channelId, teamId, isMentioned)) return
        if (!isOneToOneDm && botUid != null && !channelGateAllows(
                channelId = channelId, routingText = routingText, botUid = botUid,
                isMentioned = isMentioned, isThreadReply = isThreadReply,
                eventThreadTs = eventThreadTs, userId = userId, teamId = teamId,
                isDm = isDm, forceProcess = forceProcess
            )
        ) return
        // ts yahin claim karo — link unfurl ka `message_changed` alag ts
        // lata hai; slow enrichment se pehle claim zaroori hai.
        if (ts.isNotEmpty()) rememberProcessedMessageTs(ts)
        if (isMentioned) {
            text = applyBotMention(text, botUid, threadTs, teamId, channelId)
        }
        val (channelContext, threadRootMediaUrls, threadRootMediaTypes) = hydrateThreadContext(
            channelId = channelId, eventThreadTs = eventThreadTs, ts = ts, userId = userId,
            teamId = teamId, isThreadReply = isThreadReply, isMentioned = isMentioned, isDm = isDm
        )
        var (mediaUrls, mediaTypes, mediaTextInlined, enrichedText) = collectInboundMedia(
            event, channelId, teamId, text, threadRootMediaUrls, threadRootMediaTypes
        )
        text = enrichedText
        val msgEvent = buildMessageEvent(
            event = event, text = text, commandProbeText = commandProbeText,
            isCommandText = isCommandText, channelId = channelId, teamId = teamId, ts = ts,
            userId = userId, threadTs = threadTs, isDm = isDm, mediaUrls = mediaUrls,
            mediaTypes = mediaTypes, mediaTextInlined = mediaTextInlined,
            channelContext = channelContext,
            replyExpected = slackReplyExpected(
                routingText, botUid, botUserId, channelId,
                addressed = isOneToOneDm || isMentioned || isCommandText || forceProcess,
                opensOwnSession = threadTs == ts,
                freeResponseChannels = auth.freeResponseChannels,
                requireMentionChannels = auth.requireMentionChannels,
                requireMention = auth.requireMention
            )
        )
        if ((isOneToOneDm || isMentioned) && config.reactions) {
            reactingMessageIds.add("$teamId:$ts")
        }
        val reply = runCatching { onMessage(msgEvent) }.getOrNull()
        if (!reply.isNullOrBlank()) {
            send(channelId, reply, replyTo = threadTs, metadata = mapOf("team_id" to teamId))
        }
    }

    /** Gateway commands ki pehchan — HermesApp deta hai; default: khaali (koi rewrite nahi). */
    var isKnownGatewayCommand: (String) -> Boolean = { false }

    /** Asal `_append_link_unfurls` — unfurl attachments ka text jodo. */
    private fun appendLinkUnfurls(text: String, attachments: List<SlackAttachment>): String {
        val extra = extractTextFromSlackAttachments(attachments)
        if (extra.isBlank()) return text
        return if (text.isBlank()) extra else "$text\n$extra"
    }

    /** Asal `_build_message_event` — names resolve + MessageEvent banao. */
    private suspend fun buildMessageEvent(
        event: SlackMessage,
        text: String,
        commandProbeText: String,
        isCommandText: Boolean,
        channelId: String,
        teamId: String,
        ts: String,
        userId: String,
        threadTs: String?,
        isDm: Boolean,
        mediaUrls: List<String>,
        mediaTypes: List<String>,
        mediaTextInlined: List<Boolean>,
        channelContext: String?,
        replyExpected: Boolean?
    ): SlackInboundEvent {
        val finalText = if (isCommandText) commandProbeText else text
        val type = if (isCommandText) SlackInboundType.COMMAND else slackMediaMessageType(mediaTypes)
        val userName = resolveUserName(userId, channelId, teamId)
        val channelName = resolveChannelName(channelId, teamId)
        val channel = clientFor(channelId, teamId)?.fetchChannel(channelId)
        val source = buildSlackSource(
            event = event, channelId = channelId, channelName = channelName,
            teamId = teamId, userId = userId, userName = userName,
            threadTs = threadTs, isDm = isDm, chatTopic = channel?.topicText
        )
        var humanized = humanizeUserMentions(finalText, channelId, teamId)
        // App-context per-turn UI state — user message me, SessionSource me nahi.
        val contextChannelId = agentViewContexts[teamId to userId]?.get("context_channel_id").orEmpty()
        if (contextChannelId.isNotEmpty() && contextChannelId != channelId && !isCommandText) {
            humanized = "[Slack app context: user is viewing channel $contextChannelId]\n\n$humanized"
        }
        return buildSlackInboundEvent(
            event = event, text = humanized, type = type, source = source,
            mediaPaths = mediaUrls, mediaTypes = mediaTypes, mediaTextInlined = mediaTextInlined,
            channelPrompt = resolveSlackChannelPrompt(config.channelPrompts, channelId),
            channelContext = channelContext,
            autoSkill = resolveSlackChannelSkills(config.channelSkillBindings, channelId),
            replyExpected = replyExpected, teamId = teamId, channelId = channelId, threadTs = threadTs
        )
    }

    /** Asal `_humanize_user_mentions` — baaki `<@UID>` ko `@DisplayName` banao. */
    private suspend fun humanizeUserMentions(text: String, channelId: String, teamId: String): String {
        val mentionRe = Regex("<@([A-Z0-9]+)(?:\\|[^>]*)?>")
        var out = text
        for (match in mentionRe.findAll(text)) {
            val uid = match.groupValues[1]
            if (uid == botUserId || uid == teamBotUserIds[teamId]) continue
            val name = resolveUserName(uid, channelId, teamId)
            out = out.replace(match.value, "@$name")
        }
        return out
    }

    // ── Names / identity ─────────────────────────────────────────────────

    /** Asal `_resolve_user_name` — cache + `users.info` (team-scoped). */
    suspend fun resolveUserName(userId: String, channelId: String = "", teamId: String = ""): String {
        if (userId.isBlank()) return ""
        val key = teamId to userId
        userNameCache[key]?.let { return it }
        val user = clientFor(channelId, teamId)?.fetchUser(userId)
        val name = user?.effectiveDisplayName ?: userId
        if (userNameCache.size < SLACK_NAME_CACHE_MAX) userNameCache[key] = name
        return name
    }

    /** Asal `_resolve_channel_name` — cache + `conversations.info`. */
    suspend fun resolveChannelName(channelId: String, teamId: String = ""): String {
        if (channelId.isBlank()) return ""
        val key = teamId to channelId
        channelNameCache[key]?.let { return it }
        val channel = clientFor(channelId, teamId)?.fetchChannel(channelId)
        val name = channel?.name ?: channelId
        if (channelNameCache.size < SLACK_NAME_CACHE_MAX) channelNameCache[key] = name
        return name
    }

    /** Asal `_resolve_user_is_bot` — `users.info` se is_bot. */
    private suspend fun resolveUserIsBot(userId: String, channelId: String, teamId: String): Boolean {
        val key = teamId to userId
        userIsBotCache[key]?.let { return it }
        val user = clientFor(channelId, teamId)?.fetchUser(userId)
        val isBot = user?.isBot == true || user?.isAppUser == true
        if (userIsBotCache.size < SLACK_NAME_CACHE_MAX) userIsBotCache[key] = isBot
        return isBot
    }

    // ── Thread context + media ───────────────────────────────────────────

    /** Inbound media collection ka natija. */
    data class SlackCollectedMedia(
        val urls: List<String>,
        val types: List<String>,
        val textInlined: List<Boolean>,
        val text: String
    )

    /**
     * Asal `_hydrate_thread_context` — thread ka context lao (60s cache).
     * Root text + root images (max 4) + message count.
     */
    private suspend fun hydrateThreadContext(
        channelId: String,
        eventThreadTs: String?,
        ts: String,
        userId: String,
        teamId: String,
        isThreadReply: Boolean,
        isMentioned: Boolean,
        isDm: Boolean
    ): Triple<String?, List<String>, List<String>> {
        if (!isThreadReply || eventThreadTs.isNullOrBlank()) return Triple(null, emptyList(), emptyList())
        val cacheKey = "$teamId:$channelId:$eventThreadTs"
        val cached = threadContextCache[cacheKey]
        val now = System.currentTimeMillis()
        val messages: List<JsonObject>
        if (cached != null && now - cached.fetchedAtMillis < SLACK_THREAD_CACHE_TTL_SECONDS * 1000L) {
            messages = cached.messages
        } else {
            val client = clientFor(channelId, teamId) ?: return Triple(null, emptyList(), emptyList())
            val replies = client.listThreadReplies(channelId, eventThreadTs)
            messages = replies.map { SlackJson.encodeToJsonElement(SlackMessage.serializer(), it) as JsonObject }
            if (threadContextCache.size >= SLACK_THREAD_CACHE_MAX) {
                val oldest = threadContextCache.minByOrNull { it.value.fetchedAtMillis }?.key
                if (oldest != null) threadContextCache.remove(oldest)
            }
            threadContextCache[cacheKey] = SlackThreadContextCache(
                content = "", fetchedAtMillis = now, messageCount = messages.size,
                messages = messages
            )
        }
        if (messages.isEmpty()) return Triple(null, emptyList(), emptyList())
        val root = messages.firstOrNull()
        val rootText = root?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
        val content = formatThreadContext(messages, ts, teamId)
        // Thread-root images — mid-thread cold start par max 4.
        val rootFiles = root?.get("files")?.jsonArray ?: JsonArray(emptyList())
        val imageUrls = mutableListOf<String>()
        val imageTypes = mutableListOf<String>()
        for (fileEl in rootFiles) {
            if (imageUrls.size >= SLACK_THREAD_ROOT_IMAGE_MAX) break
            if (fileEl !is JsonObject) continue
            val mime = fileEl["mimetype"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!mime.startsWith("image/")) continue
            val url = fileEl["url_private"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (url.isNotEmpty()) {
                imageUrls.add(url)
                imageTypes.add(mime)
            }
        }
        return Triple(content.ifBlank { null }, imageUrls, imageTypes)
    }

    /** Asal `_format_thread_context` — thread messages ko context text banao. */
    private fun formatThreadContext(messages: List<JsonObject>, currentTs: String, teamId: String): String {
        val lines = mutableListOf<String>()
        for (msg in messages) {
            val ts = msg["ts"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (ts == currentTs) continue
            val user = msg["user"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val text = msg["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (text.isBlank()) continue
            val label = if (user.isNotEmpty()) user else "user"
            lines.add("[$label] $text")
        }
        return lines.joinToString("\n")
    }

    /**
     * Asal `_collect_inbound_media` — message ki files download karo,
     * markers text me jodo, voice clip ko STT ke liye pehchano.
     */
    private suspend fun collectInboundMedia(
        event: SlackMessage,
        channelId: String,
        teamId: String,
        text: String,
        threadRootMediaUrls: List<String>,
        threadRootMediaTypes: List<String>
    ): SlackCollectedMedia {
        val urls = threadRootMediaUrls.toMutableList()
        val types = threadRootMediaTypes.toMutableList()
        val inlined = MutableList(threadRootMediaUrls.size) { false }
        var outText = text
        val markers = mutableListOf<String>()
        for (file in event.files) {
            val mime = file.mimetype.orEmpty()
            val kind = slackFileKind(file, mime)
            // Voice clip: STT ke liye download karo (mp4 bytes ko .m4a naam do).
            if (kind == SlackInboundType.VOICE || mime.startsWith("audio/")) {
                val localPath = downloadSlackFile(file, teamId, channelId)
                if (localPath != null) {
                    urls.add(localPath)
                    types.add("audio/" + resolveSlackAudioExt(file, mime).removePrefix("."))
                    inlined.add(false)
                }
                markers.add(file.marker())
                continue
            }
            if (mime.startsWith("image/") || mime.startsWith("video/")) {
                val localPath = downloadSlackFile(file, teamId, channelId)
                if (localPath != null) {
                    urls.add(localPath)
                    types.add(mime)
                    inlined.add(false)
                } else {
                    markers.add(file.marker())
                }
                continue
            }
            // Document: cache karo, text marker jodo.
            val localPath = downloadSlackFile(file, teamId, channelId)
            if (localPath != null) {
                urls.add(localPath)
                types.add(mime)
                inlined.add(false)
            }
            markers.add(file.marker())
        }
        if (markers.isNotEmpty()) {
            outText = if (outText.isBlank()) markers.joinToString("\n")
            else "$outText\n${markers.joinToString("\n")}"
        }
        return SlackCollectedMedia(urls, types, inlined, outText)
    }

    /**
     * Asal `_download_slack_file` — bot token se file download karo
     * (3 attempts on 429/5xx/timeout), cache dir me rakho.
     */
    private suspend fun downloadSlackFile(
        file: SlackFile,
        teamId: String,
        channelId: String
    ): String? {
        val url = file.urlPrivateDownload ?: file.urlPrivate ?: return null
        if (!isSlackCdnUrl(url) && !url.startsWith("https://files.slack.com")) {
            // SSRF guard: sirf Slack CDN se download karo.
            Log.w(TAG, "[Slack] Non-Slack file URL skip: $url")
            return null
        }
        val client = clientFor(channelId, teamId) ?: return null
        val maxBytes = if (config.maxAttachmentBytes > 0) config.maxAttachmentBytes else 32L * 1024 * 1024
        val (code, bytes) = client.downloadFileBytes(url, maxBytes)
        if (bytes == null) {
            Log.w(TAG, "[Slack] File download fail: ${describeSlackApiError(file.name ?: file.id, code, null)}")
            return null
        }
        val ext = resolveSlackAudioExt(file, file.mimetype.orEmpty())
            .ifBlank { ".bin" }
        val cacheDir = config.mediaCacheDir ?: homeDir?.resolve("slack_media")
            ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp", "slack_media")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val safeName = (file.name ?: file.id).replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outFile = File(cacheDir, "${file.id}_$safeName$ext")
        return try {
            outFile.writeBytes(bytes)
            outFile.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "[Slack] File cache write galti: ${e.message}")
            null
        }
    }

    // ── Reactions / lifecycle events ─────────────────────────────────────

    /** Asal `_handle_slack_reaction` — reaction ko agent event banao. */
    private suspend fun handleSlackReaction(event: JsonObject, removed: Boolean) {
        val user = event["user"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val reaction = event["reaction"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val item = event["item"]?.jsonObject ?: return
        val channelId = item["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val ts = item["ts"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val teamId = event["team"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (user.isBlank() || reaction.isBlank() || channelId.isBlank() || ts.isBlank()) return
        // Reaction trigger: sirf configured trigger ho toh agent ko bhejo.
        val triggers = config.extra["reaction_triggers"] as? Collection<*>
        if (triggers != null && reaction !in triggers.map { it.toString() }) return
        val text = if (removed) "[reaction removed: :$reaction:]" else "[reaction: :$reaction:]"
        val message = SlackMessage(
            type = "message", text = text, user = user, channel = channelId,
            ts = ts, team = teamId
        )
        val source = buildSlackSource(
            event = message, channelId = channelId, channelName = null,
            teamId = teamId, userId = user, userName = null,
            threadTs = null, isDm = channelId.startsWith("D")
        )
        val inbound = buildSlackInboundEvent(
            event = message, text = text, type = SlackInboundType.REACTION,
            source = source, teamId = teamId, channelId = channelId
        )
        val reply = runCatching { onMessage(inbound) }.getOrNull()
        if (!reply.isNullOrBlank()) send(channelId, reply, metadata = mapOf("team_id" to teamId))
    }

    /** Asal `_handle_app_home_opened` — App Home khula: DM seed karo. */
    private suspend fun handleAppHomeOpened(event: JsonObject) {
        val userId = event["user"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val channelId = event["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val teamId = event["team"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (userId.isBlank() || channelId.isBlank()) return
        if (earlyRejectUnauthorized(userId, channelId, isDm = true)) return
        val message = SlackMessage(
            type = "message", text = "", user = userId, channel = channelId,
            channelType = "im", ts = System.currentTimeMillis().toString(), team = teamId
        )
        val source = buildSlackSource(
            event = message, channelId = channelId, channelName = null,
            teamId = teamId, userId = userId, userName = null,
            threadTs = null, isDm = true
        )
        val inbound = buildSlackInboundEvent(
            event = message, text = "", type = SlackInboundType.TEXT,
            source = source, teamId = teamId, channelId = channelId
        )
        val reply = runCatching { onMessage(inbound) }.getOrNull()
        if (!reply.isNullOrBlank()) send(channelId, reply, metadata = mapOf("team_id" to teamId))
    }

    /** Asal `_handle_app_context_changed` — agent-view context cache karo. */
    private suspend fun handleAppContextChanged(event: JsonObject) {
        val userId = event["user"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val teamId = event["team"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val contextChannelId = event["context_channel_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (userId.isBlank() || teamId.isBlank()) return
        agentViewContexts[teamId to userId] = mapOf("context_channel_id" to contextChannelId)
    }

    /** Asal `_handle_slack_file_shared` — file share event: message jaisa handle karo. */
    private suspend fun handleFileShared(event: JsonObject) {
        val channelId = event["channel_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fileId = event["file_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val teamId = event["team"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (channelId.isBlank() || fileId.isBlank()) return
        // File ka message `conversations.history` se nahi milta — marker bhej kar
        // agent ko batate hain ki file aayi (asal file_shared handler jaisa).
        Log.d(TAG, "[Slack] file_shared: $fileId in $channelId (team $teamId)")
    }

    /** Asal `_handle_assistant_thread_lifecycle_event` — AI thread metadata cache. */
    private suspend fun handleAssistantThreadLifecycle(event: JsonObject) {
        val channelId = event["channel_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val threadTs = event["thread_ts"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val teamId = event["team"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val userId = event["user"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val context = event["context"]?.jsonObject
        if (channelId.isBlank() || threadTs.isBlank()) return
        val metadata = mutableMapOf(
            "channel_id" to channelId, "thread_ts" to threadTs,
            "team_id" to teamId, "user_id" to userId
        )
        context?.get("channel_id")?.jsonPrimitive?.contentOrNull?.let {
            metadata["context_channel_id"] = it
        }
        assistantThreads[Triple(teamId, channelId, threadTs)] = metadata
        if (userId.isNotBlank() && teamId.isNotBlank()) {
            agentViewContexts[teamId to userId] = mapOf(
                "context_channel_id" to (metadata["context_channel_id"] ?: channelId)
            )
        }
    }

    // ── Send ─────────────────────────────────────────────────────────────

    /** Asal `format_message` — markdown → mrkdwn. */
    fun formatMessage(content: String): String = formatSlackMessage(content)

    /** Asal `_maybe_blocks` — content se Block Kit (single-chunk hi). */
    fun maybeBlocks(content: String): JsonArray? {
        if (config.markdownBlocks) {
            val mdBlocks = slackMarkdownBlockPayload(content)
            if (mdBlocks != null) {
                return JsonArray(sanitizeSlackBlocks(mdBlocks) ?: mdBlocks)
            }
        }
        if (!config.richBlocks) return null
        return try {
            val blocks = renderSlackBlocks(content) ?: return null
            JsonArray(blocks)
        } catch (e: Exception) {
            Log.d(TAG, "[Slack] block render failed; using plain text")
            null
        }
    }

    /** Asal `_resolve_thread_ts` — reply_to / metadata se thread ts. */
    private fun resolveThreadTs(replyTo: String?, metadata: Map<String, Any?>?): String? {
        if (!replyTo.isNullOrBlank()) return replyTo
        val threadTs = metadata?.get("thread_ts")?.toString()
        if (!threadTs.isNullOrBlank()) return threadTs
        return null
    }

    /** Asal `_metadata_team_id` — metadata se team id. */
    private fun metadataTeamId(metadata: Map<String, Any?>?): String =
        metadata?.get("team_id")?.toString().orEmpty()

    /** Asal `_dm_target` — user id ho toh DM channel id me badlo. */
    private suspend fun dmTarget(chatId: String, metadata: Map<String, Any?>?): String {
        if (!chatId.startsWith("U") && !chatId.startsWith("W")) return chatId
        val teamId = metadataTeamId(metadata)
        val cacheKey = "$teamId:$chatId"
        dmConversationCache[cacheKey]?.let { return it }
        val dmId = clientFor(chatId, teamId)?.openConversation(chatId)
        if (dmId != null) {
            if (dmConversationCache.size < SLACK_DM_CACHE_MAX) dmConversationCache[cacheKey] = dmId
            return dmId
        }
        return chatId
    }

    /** Asal `_pop_slash_context` — slash reply context nikalo. */
    private fun popSlashContext(chatId: String, teamId: String): Map<String, Any?>? {
        val keys = listOf("$teamId:$chatId", chatId)
        for (key in keys) {
            val ctx = slashCommandContexts.remove(key)
            if (ctx != null) return ctx
        }
        return null
    }

    /** Asal `send` — channel/DM me message bhejo. */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        val target = dmTarget(chatId, metadata)
        val teamId = metadataTeamId(metadata)
        try {
            val slashCtx = popSlashContext(target, teamId)
            if (slashCtx != null) {
                return sendSlashReply(target, slashCtx, content, metadata)
            }
            val streamResult = tryFinalizeStream(target, content, metadata)
            if (streamResult != null) return streamResult
            val formatted = formatMessage(content)
            if (formatted.isBlank()) {
                clearThreadStatusQuietly(target, metadata)
                return SlackSendResult(success = true)
            }
            val threadTs = resolveThreadTs(replyTo, metadata)
            val lastResult = postChunks(target, teamId, content, formatted, threadTs)
            if (threadTs != null) stopTyping(target, metadata)
            val sentTs = lastResult?.get("ts")?.jsonPrimitive?.contentOrNull
            if (sentTs != null) {
                botMessageTs.add("$teamId:$sentTs")
                if (threadTs != null) botMessageTs.add("$teamId:$threadTs")
                trimBotMessageTimestamps()
            }
            return SlackSendResult(success = true, messageId = sentTs, rawResponse = lastResult)
        } catch (e: Exception) {
            Log.e(TAG, "[Slack] Send error: ${e.message}", e)
            clearThreadStatusQuietly(target, metadata)
            val retryable = SLACK_TRANSIENT_UPLOAD_MARKERS.any { it in e.message.orEmpty().lowercase() }
            return SlackSendResult(success = false, error = e.message, retryable = retryable)
        }
    }

    /**
     * Asal `_post_chunks` — `chat.postMessage` har chunk ke liye;
     * Block Kit sirf single-chunk; `reply_broadcast` sirf pehla chunk.
     */
    private suspend fun postChunks(
        chatId: String,
        teamId: String,
        content: String,
        formatted: String,
        threadTs: String?
    ): JsonObject? {
        val client = clientFor(chatId, teamId)
            ?: return null
        val chunks = truncateMessage(formatted, SLACK_MAX_MESSAGE_LENGTH)
        val blocks = if (chunks.size == 1) maybeBlocks(content) else null
        var lastResult: JsonObject? = null
        for ((i, chunk) in chunks.withIndex()) {
            val result = client.postMessage(
                channel = chatId,
                text = chunk,
                threadTs = threadTs,
                blocks = if (i == 0) blocks else null,
                replyBroadcast = config.replyBroadcast && i == 0 && threadTs != null,
                unfurlLinks = config.unfurlLinks,
                unfurlMedia = config.unfurlMedia
            )
            when (result) {
                is SlackApiResult.Ok -> lastResult = result.body
                is SlackApiResult.Error -> {
                    // Block fallback: blocks ke bina dobara bhejo (asal `_call_with_block_fallback`).
                    if (i == 0 && blocks != null) {
                        val retry = client.postMessage(
                            channel = chatId, text = chunk, threadTs = threadTs,
                            replyBroadcast = config.replyBroadcast && threadTs != null,
                            unfurlLinks = config.unfurlLinks, unfurlMedia = config.unfurlMedia
                        )
                        if (retry is SlackApiResult.Ok) lastResult = retry.body
                    } else {
                        throw IllegalStateException("Slack send failed: ${result.error.message}")
                    }
                }
                else -> {}
            }
        }
        return lastResult
    }

    /** Asal `_send_slash_reply` — ephemeral slash reply (kabhi public nahi). */
    private suspend fun sendSlashReply(
        chatId: String,
        slashCtx: Map<String, Any?>,
        content: String,
        metadata: Map<String, Any?>?
    ): SlackSendResult {
        val ephemeral = sendSlashEphemeral(slashCtx, content)
        if (ephemeral.success) {
            clearThreadStatusQuietly(chatId, metadata)
            return ephemeral
        }
        Log.w(TAG, "[Slack] response_url slash reply failed (${ephemeral.error}); retrying via chat.postEphemeral")
        val fallback = postEphemeralFallback(chatId, slashCtx, content)
        if (fallback.success) {
            clearThreadStatusQuietly(chatId, metadata)
            return fallback
        }
        Log.e(TAG, "[Slack] Ephemeral slash reply failed on both paths; dropping rather than posting publicly")
        return fallback
    }

    /** Asal `_send_slash_ephemeral` — response_url se ephemeral reply. */
    private suspend fun sendSlashEphemeral(ctx: Map<String, Any?>, content: String): SlackSendResult {
        val responseUrl = ctx["response_url"]?.toString().orEmpty()
        if (responseUrl.isBlank()) {
            return SlackSendResult(success = false, error = "no response_url")
        }
        return try {
            val formatted = formatMessage(content)
            val chunks = truncateMessage(formatted, SLACK_MAX_MESSAGE_LENGTH)
            var lastOk = false
            var lastTs: String? = null
            for (chunk in chunks) {
                val body = buildJsonObject {
                    put("response_type", "ephemeral")
                    put("text", chunk)
                    put("mrkdwn", true)
                }
                val request = okhttp3.Request.Builder().url(responseUrl)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                val (code, text) = withContext(Dispatchers.IO) {
                    http.newCall(request).execute().use { resp ->
                        resp.code to (resp.body?.string().orEmpty())
                    }
                }
                if (code in 200..299) {
                    lastOk = true
                    lastTs = runCatching {
                        SlackJson.parseToJsonElement(text) as? JsonObject
                    }.getOrNull()?.get("ts")?.jsonPrimitive?.contentOrNull
                } else {
                    return SlackSendResult(success = false, error = "response_url HTTP $code")
                }
            }
            SlackSendResult(success = lastOk, messageId = lastTs)
        } catch (e: Exception) {
            SlackSendResult(success = false, error = e.message)
        }
    }

    /** Asal `_post_ephemeral_fallback` — `chat.postEphemeral` se retry. */
    private suspend fun postEphemeralFallback(
        chatId: String,
        slashCtx: Map<String, Any?>,
        content: String
    ): SlackSendResult {
        val userId = slashCtx["user_id"]?.toString().orEmpty()
        val teamId = slashCtx["team_id"]?.toString().orEmpty()
        if (userId.isBlank()) return SlackSendResult(success = false, error = "no slash user_id")
        val client = clientFor(chatId, teamId)
            ?: return SlackSendResult(success = false, error = "no client")
        val formatted = formatMessage(content)
        val chunks = truncateMessage(formatted, SLACK_MAX_MESSAGE_LENGTH)
        var lastTs: String? = null
        for (chunk in chunks) {
            val result = client.postEphemeral(chatId, userId, chunk)
            if (result is SlackApiResult.Ok) {
                lastTs = result.body["message_ts"]?.jsonPrimitive?.contentOrNull
                    ?: result.body["ts"]?.jsonPrimitive?.contentOrNull
            } else {
                val error = (result as? SlackApiResult.Error)?.error
                return SlackSendResult(success = false, error = error?.message, retryable = error?.isTransient == true)
            }
        }
        return SlackSendResult(success = true, messageId = lastTs)
    }

    /** Asal `send_private_notice` — sirf ek user ko dikhne wala ephemeral. */
    suspend fun sendPrivateNotice(
        chatId: String,
        userId: String,
        content: String,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        if (chatId.isBlank() || userId.isBlank()) {
            return SlackSendResult(success = false, error = "chat_id and user_id are required")
        }
        return try {
            val client = clientFor(chatId, metadataTeamId(metadata))
                ?: return SlackSendResult(success = false, error = "no client")
            val formatted = formatMessage(content)
            val threadTs = resolveThreadTs(replyTo, metadata)
            val result = client.postEphemeral(chatId, userId, formatted, threadTs)
            when (result) {
                is SlackApiResult.Ok -> SlackSendResult(
                    success = true,
                    messageId = result.body["message_ts"]?.jsonPrimitive?.contentOrNull
                        ?: result.body["ts"]?.jsonPrimitive?.contentOrNull,
                    rawResponse = result.body
                )
                is SlackApiResult.Error -> SlackSendResult(
                    success = false, error = result.error.message,
                    retryable = result.error.isTransient
                )
                else -> SlackSendResult(success = false, error = "unknown result")
            }
        } catch (e: Exception) {
            Log.e(TAG, "[Slack] Ephemeral send error: ${e.message}", e)
            SlackSendResult(success = false, error = e.message)
        }
    }

    /**
     * Asal `send_or_update_status` — pehle wale status bubble ko edit karo
     * (channel, thread, key) — nahi toh naya bhejo (issue #30045).
     */
    suspend fun sendOrUpdateStatus(
        chatId: String,
        statusKey: String,
        content: String,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        val threadTs = resolveThreadTs(null, metadata).orEmpty()
        val key = Triple(chatId, threadTs, statusKey)
        val cachedId = statusMessageIds[key]
        if (cachedId != null) {
            val result = editMessage(chatId, cachedId, content, finalize = false, metadata = metadata)
            if (result.success) {
                if (result.messageId != null && statusMessageIds[key] == cachedId) {
                    statusMessageIds[key] = result.messageId
                }
                return result
            }
            statusMessageIds.remove(key)
        }
        val result = send(chatId, content, metadata = metadata)
        if (result.success && result.messageId != null) {
            if (statusMessageIds.size >= SLACK_STATUS_MESSAGE_IDS_MAX) {
                val stale = statusMessageIds.keys.take(SLACK_STATUS_MESSAGE_IDS_MAX / 2)
                for (keyToDrop in stale) statusMessageIds.remove(keyToDrop)
            }
            statusMessageIds[key] = result.messageId
        }
        return result
    }

    /** Asal `edit_message` — pehle bheja message badlo (`chat.update`). */
    suspend fun editMessage(
        chatId: String,
        messageId: String,
        content: String,
        finalize: Boolean = false,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        return try {
            val client = clientFor(chatId, metadataTeamId(metadata))
                ?: return SlackSendResult(success = false, error = "no client")
            val formatted = formatMessage(content)
            val chunks = truncateMessage(formatted, SLACK_MAX_MESSAGE_LENGTH)
            val first = chunks.firstOrNull() ?: formatted
            val blocks = if (finalize) maybeBlocks(content) else null
            val result = client.updateMessage(chatId, messageId, first, blocks)
            when (result) {
                is SlackApiResult.Ok -> {
                    if (finalize) clearThreadStatusQuietly(chatId, metadata)
                    SlackSendResult(success = true, messageId = messageId)
                }
                is SlackApiResult.Error -> {
                    if (finalize) clearThreadStatusQuietly(chatId, metadata)
                    val transient = result.error.isTransient
                    if (transient) {
                        // chat.update idempotent hai — message id rakho taaki
                        // baad me edit catch up kar sake.
                        SlackSendResult(
                            success = false, error = result.error.message,
                            retryable = true, errorKind = "transient"
                        )
                    } else {
                        SlackSendResult(success = false, error = result.error.message)
                    }
                }
                else -> SlackSendResult(success = false, error = "unknown result")
            }
        } catch (e: Exception) {
            if (finalize) clearThreadStatusQuietly(chatId, metadata)
            SlackSendResult(success = false, error = e.message)
        }
    }

    /** Asal `delete_message` — bot message hatao (`chat.delete`). */
    suspend fun deleteMessage(chatId: String, messageId: String): Boolean {
        val client = clientFor(chatId) ?: return false
        return runCatching { client.deleteMessage(chatId, messageId) }.getOrDefault(false)
    }

    /** Asal `send_image` — image bhejo (uploadV2). */
    suspend fun sendImage(
        chatId: String,
        file: File,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        val client = clientFor(chatId, metadataTeamId(metadata))
            ?: return SlackSendResult(success = false, error = "no client")
        val result = client.uploadFile(
            channel = chatId, file = file, fileName = file.name,
            threadTs = resolveThreadTs(replyTo, metadata),
            initialComment = caption?.takeIf { it.isNotBlank() }
        )
        return when (result) {
            is SlackApiResult.Ok -> SlackSendResult(
                success = true,
                messageId = result.body["file"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull,
                rawResponse = result.body
            )
            is SlackApiResult.Error -> SlackSendResult(
                success = false, error = result.error.message, retryable = result.error.isTransient
            )
            else -> SlackSendResult(success = false, error = "unknown result")
        }
    }

    /** Asal `send_voice` — voice clip bhejo (audio file upload). */
    suspend fun sendVoice(
        chatId: String,
        file: File,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult = sendImage(chatId, file, caption, replyTo, metadata)

    /** Asal `send_video` — video bhejo (uploadV2). */
    suspend fun sendVideo(
        chatId: String,
        file: File,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult = sendImage(chatId, file, caption, replyTo, metadata)

    /** Asal `send_document` — document bhejo (uploadV2). */
    suspend fun sendDocument(
        chatId: String,
        file: File,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult = sendImage(chatId, file, caption, replyTo, metadata)

    /** Asal `send_image_file` — bytes wali image bhejo. */
    suspend fun sendImageBytes(
        chatId: String,
        bytes: ByteArray,
        fileName: String,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        val tmp = File.createTempFile("slack-img-", "-$fileName", config.mediaCacheDir)
        return try {
            tmp.writeBytes(bytes)
            sendImage(chatId, tmp, caption, replyTo, metadata)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    // ── Slash commands ───────────────────────────────────────────────────

    /** Asal `_slash_command_text` — `/cmd args` text banao. */
    private fun slashCommandText(command: SlackSlashCommand): String {
        val text = command.text.trim()
        return if (text.isEmpty()) command.command else "${command.command} $text"
    }

    /** Asal `_stash_slash_context` — slash context rakho (ephemeral reply ke liye). */
    private fun stashSlashContext(command: SlackSlashCommand) {
        val key = "${command.teamId.orEmpty()}:${command.channelId}"
        slashCommandContexts[key] = mapOf(
            "response_url" to command.responseUrl,
            "user_id" to command.userId.orEmpty(),
            "team_id" to command.teamId.orEmpty(),
            "channel_id" to command.channelId,
            "command" to command.command
        )
        while (slashCommandContexts.size > SLACK_PROCESSED_TS_MAX) {
            val oldest = slashCommandContexts.keys.firstOrNull() ?: break
            slashCommandContexts.remove(oldest)
        }
    }

    /** Asal `_handle_slash_command` — slash ko agent event banao. */
    private suspend fun handleSlashCommand(command: SlackSlashCommand) {
        val channelId = command.channelId.orEmpty()
        val userId = command.userId.orEmpty()
        val teamId = command.teamId.orEmpty()
        if (channelId.isBlank() || userId.isBlank()) return
        // Slash thread me nahi chalta — asal Slack rule.
        if (earlyRejectUnauthorized(userId, channelId, isDm = channelId.startsWith("D"))) return
        stashSlashContext(command)
        val text = slashCommandText(command)
        val message = SlackMessage(
            type = "message", text = text, user = userId, channel = channelId,
            ts = System.currentTimeMillis().toString(), team = teamId
        )
        val userName = resolveUserName(userId, channelId, teamId)
        val channelName = resolveChannelName(channelId, teamId)
        val source = buildSlackSource(
            event = message, channelId = channelId, channelName = channelName,
            teamId = teamId, userId = userId, userName = userName,
            threadTs = null, isDm = channelId.startsWith("D")
        )
        val inbound = buildSlackInboundEvent(
            event = message, text = text, type = SlackInboundType.COMMAND,
            source = source, teamId = teamId, channelId = channelId
        )
        // Pehla jawab ephemeral hota hai (sendSlashReply) — onMessage ka
        // reply `send()` se jata hai jo slash context ko pop karta hai.
        val reply = runCatching { onMessage(inbound) }.getOrNull()
        if (!reply.isNullOrBlank()) {
            send(channelId, reply, metadata = mapOf("team_id" to teamId))
        }
    }

    /** Asal `_handle_hermes_command` — `/hermes ...` native slash. */
    suspend fun handleHermesCommand(command: SlackSlashCommand) = handleSlashCommand(command)

    // ── Interactive: approval / clarify / feedback / model picker ───────

    /** Asal `_interaction_fields` — body/action se fields nikalo. */
    private fun interactionFields(
        body: JsonObject,
        action: JsonObject
    ): Map<String, String> {
        val user = body["user"]?.jsonObject
        val channel = body["channel"]?.jsonObject
        val message = body["message"]?.jsonObject
        return mapOf(
            "user_id" to (user?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()),
            "user_name" to (user?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty()),
            "channel_id" to (channel?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()),
            "message_ts" to (message?.get("ts")?.jsonPrimitive?.contentOrNull.orEmpty()),
            "team_id" to (body["team"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()),
            "action_id" to (action["action_id"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            "value" to (action["value"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            "selected_value" to (action["selected_option"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty())
        )
    }

    /** Asal `_is_interactive_user_authorized` — click karne wala authorized hai ya nahi. */
    private fun isInteractiveUserAuthorized(userId: String, channelId: String): Boolean {
        if (userId.isBlank()) return false
        if (auth.allowAllUsers || auth.gatewayAllowAllUsers) return true
        if (userId in auth.allowedUsers || userId in auth.gatewayAllowedUsers) return true
        return false
    }

    /** Asal `_handle_approval_action` — approval button click. */
    private suspend fun handleApprovalAction(body: JsonObject, action: JsonObject) {
        val fields = interactionFields(body, action)
        val userId = fields["user_id"].orEmpty()
        val channelId = fields["channel_id"].orEmpty()
        if (!isInteractiveUserAuthorized(userId, channelId)) {
            Log.w(TAG, "[Slack] Approval click unauthorized user $userId — ignored")
            return
        }
        val messageTs = fields["message_ts"].orEmpty()
        val key = "${fields["team_id"].orEmpty()}:$messageTs"
        if (approvalResolved[key] == true) return
        approvalResolved[key] = true
        val choice = when (fields["action_id"]) {
            "hermes_approval_allow_once" -> "once"
            "hermes_approval_allow_session" -> "session"
            "hermes_approval_allow_always" -> "always"
            "hermes_approval_deny" -> "deny"
            else -> fields["value"].orEmpty().ifBlank { return }
        }
        // Approval gate ko HermesApp ke through resolve karo — yahan sirf
        // message update karo (gate wiring HermesApp me hoti hai).
        val notice = when (choice) {
            "deny" -> "❌ Denied."
            "always" -> "✅ Hamesha ke liye allow."
            "session" -> "✅ Is session ke liye allow."
            else -> "✅ Ek baar allow."
        }
        val client = clientFor(channelId, fields["team_id"]) ?: return
        client.updateMessage(channelId, messageTs, notice)
        onApprovalResolved?.invoke(fields["team_id"].orEmpty(), messageTs, choice)
    }

    /** Approval resolve hone par HermesApp ko callback — wiring me set hota hai. */
    var onApprovalResolved: ((String, String, String) -> Unit)? = null

    /** Asal `_handle_clarify_action` — clarify button click. */
    private suspend fun handleClarifyAction(body: JsonObject, action: JsonObject) {
        val fields = interactionFields(body, action)
        val userId = fields["user_id"].orEmpty()
        val channelId = fields["channel_id"].orEmpty()
        if (!isInteractiveUserAuthorized(userId, channelId)) return
        val messageTs = fields["message_ts"].orEmpty()
        val key = "${fields["team_id"].orEmpty()}:$messageTs"
        if (clarifyResolved[key] == true) return
        clarifyResolved[key] = true
        val actionId = fields["action_id"].orEmpty()
        val choice = when {
            actionId == "hermes_clarify_other" -> "__other__"
            actionId.startsWith("hermes_clarify_choice_") -> {
                actionId.removePrefix("hermes_clarify_choice_")
            }
            else -> fields["value"].orEmpty()
        }
        val client = clientFor(channelId, fields["team_id"]) ?: return
        client.updateMessage(channelId, messageTs, "✅ Chuna gaya: $choice")
        onClarifyResolved?.invoke(fields["team_id"].orEmpty(), messageTs, choice)
    }

    /** Clarify resolve hone par HermesApp ko callback. */
    var onClarifyResolved: ((String, String, String) -> Unit)? = null

    /** Asal `_handle_slash_confirm_action` — slash-confirm button click. */
    private suspend fun handleSlashConfirmAction(body: JsonObject, action: JsonObject) {
        val fields = interactionFields(body, action)
        val userId = fields["user_id"].orEmpty()
        val channelId = fields["channel_id"].orEmpty()
        if (!isInteractiveUserAuthorized(userId, channelId)) return
        val confirmed = fields["action_id"] == "hermes_confirm_yes"
        val messageTs = fields["message_ts"].orEmpty()
        val client = clientFor(channelId, fields["team_id"]) ?: return
        client.updateMessage(
            channelId, messageTs,
            if (confirmed) "✅ Confirm ho gaya." else "❌ Cancel ho gaya."
        )
        onSlashConfirmResolved?.invoke(fields["team_id"].orEmpty(), messageTs, confirmed)
    }

    /** Slash-confirm resolve hone par HermesApp ko callback. */
    var onSlashConfirmResolved: ((String, String, Boolean) -> Unit)? = null

    /** Asal `_handle_feedback_action` — feedback button click. */
    private suspend fun handleFeedbackAction(body: JsonObject, action: JsonObject) {
        val fields = interactionFields(body, action)
        val userId = fields["user_id"].orEmpty()
        val channelId = fields["channel_id"].orEmpty()
        if (!isInteractiveUserAuthorized(userId, channelId)) return
        val value = fields["value"].orEmpty()
        Log.i(TAG, "[Slack] Feedback from $userId in $channelId: $value")
        onFeedback?.invoke(fields["team_id"].orEmpty(), userId, value)
    }

    /** Feedback callback — HermesApp wiring me set hota hai. */
    var onFeedback: ((String, String, String) -> Unit)? = null

    /** Asal `_build_model_picker_provider_blocks` — provider select blocks. */
    fun buildModelPickerProviderBlocks(providers: List<String>): JsonArray {
        val options = providers.map { provider ->
            buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "plain_text")
                    put("text", provider)
                })
                put("value", provider)
            }
        }
        return buildJsonArray {
            add(buildJsonObject {
                put("type", "section")
                put("text", buildJsonObject {
                    put("type", "mrkdwn")
                    put("text", "Provider chuno:")
                })
                put("accessory", buildJsonObject {
                    put("type", "static_select")
                    put("placeholder", buildJsonObject {
                        put("type", "plain_text")
                        put("text", "Provider")
                    })
                    put("options", JsonArray(options))
                    put("action_id", SLACK_MODEL_PICKER_PROVIDER_ACTION)
                })
            })
            add(buildJsonObject {
                put("type", "actions")
                put("elements", JsonArray(listOf(buildJsonObject {
                    put("type", "button")
                    put("text", buildJsonObject {
                        put("type", "plain_text")
                        put("text", "Cancel")
                    })
                    put("action_id", SLACK_MODEL_PICKER_CANCEL_ACTION)
                })))
            })
        }
    }

    /** Asal `_build_model_picker_model_blocks` — model select blocks. */
    fun buildModelPickerModelBlocks(providers: List<String>, providerSlug: String, models: List<String>): JsonArray {
        val options = models.map { model ->
            buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "plain_text")
                    put("text", model)
                })
                put("value", model)
            }
        }
        return buildJsonArray {
            add(buildJsonObject {
                put("type", "section")
                put("text", buildJsonObject {
                    put("type", "mrkdwn")
                    put("text", "Model chuno ($providerSlug):")
                })
                put("accessory", buildJsonObject {
                    put("type", "static_select")
                    put("placeholder", buildJsonObject {
                        put("type", "plain_text")
                        put("text", "Model")
                    })
                    put("options", JsonArray(options))
                    put("action_id", SLACK_MODEL_PICKER_MODEL_ACTION)
                })
            })
            add(buildJsonObject {
                put("type", "actions")
                put("elements", JsonArray(listOf(
                    buildJsonObject {
                        put("type", "button")
                        put("text", buildJsonObject {
                            put("type", "plain_text")
                            put("text", "Back")
                        })
                        put("action_id", SLACK_MODEL_PICKER_BACK_ACTION)
                    },
                    buildJsonObject {
                        put("type", "button")
                        put("text", buildJsonObject {
                            put("type", "plain_text")
                            put("text", "Cancel")
                        })
                        put("action_id", SLACK_MODEL_PICKER_CANCEL_ACTION)
                    }
                )))
            })
        }
    }

    /** Asal `send_model_picker` — model picker message bhejo. */
    suspend fun sendModelPicker(
        chatId: String,
        providers: List<String>,
        sessionKey: String,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        val teamId = metadataTeamId(metadata)
        val client = clientFor(chatId, teamId)
            ?: return SlackSendResult(success = false, error = "no client")
        val blocks = buildModelPickerProviderBlocks(providers)
        val result = client.postMessage(chatId, "Model chuno:", blocks = blocks)
        return when (result) {
            is SlackApiResult.Ok -> {
                val ts = result.body["ts"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (ts.isNotEmpty()) {
                    val key = "$teamId:$ts"
                    modelPickerState[key] = mapOf(
                        "providers" to providers, "session_key" to sessionKey, "stage" to "provider"
                    )
                    while (modelPickerState.size > SLACK_MODEL_PICKER_STATE_MAX) {
                        val oldest = modelPickerState.keys.firstOrNull() ?: break
                        modelPickerState.remove(oldest)
                    }
                }
                SlackSendResult(success = true, messageId = ts.ifBlank { null }, rawResponse = result.body)
            }
            is SlackApiResult.Error -> SlackSendResult(
                success = false, error = result.error.message, retryable = result.error.isTransient
            )
            else -> SlackSendResult(success = false, error = "unknown result")
        }
    }

    /** Asal `_handle_model_picker_action` — picker click: provider → model → select. */
    private suspend fun handleModelPickerAction(body: JsonObject, action: JsonObject) {
        val fields = interactionFields(body, action)
        val userId = fields["user_id"].orEmpty()
        val channelId = fields["channel_id"].orEmpty()
        if (!isInteractiveUserAuthorized(userId, channelId)) return
        val messageTs = fields["message_ts"].orEmpty()
        val teamId = fields["team_id"].orEmpty()
        val key = "$teamId:$messageTs"
        val actionId = fields["action_id"].orEmpty()
        val client = clientFor(channelId, teamId) ?: return
        when (actionId) {
            SLACK_MODEL_PICKER_CANCEL_ACTION -> {
                modelPickerState.remove(key)
                client.updateMessage(channelId, messageTs, "Model picker cancel ho gaya.")
            }
            SLACK_MODEL_PICKER_BACK_ACTION -> {
                val state = modelPickerState[key] ?: return
                @Suppress("UNCHECKED_CAST")
                val providers = state["providers"] as? List<String> ?: return
                val blocks = buildModelPickerProviderBlocks(providers)
                client.updateMessage(channelId, messageTs, "Provider chuno:", blocks)
            }
            SLACK_MODEL_PICKER_PROVIDER_ACTION -> {
                val provider = fields["selected_value"].orEmpty()
                if (provider.isBlank()) return
                val models = onModelPickerProviderSelected?.invoke(provider) ?: emptyList()
                val blocks = buildModelPickerModelBlocks(emptyList(), provider, models)
                client.updateMessage(channelId, messageTs, "Model chuno ($provider):", blocks)
                modelPickerState[key] = mapOf(
                    "providers" to emptyList<String>(), "provider" to provider, "stage" to "model"
                )
            }
            SLACK_MODEL_PICKER_MODEL_ACTION -> {
                val model = fields["selected_value"].orEmpty()
                if (model.isBlank()) return
                modelPickerState.remove(key)
                client.updateMessage(channelId, messageTs, "✅ Model chuna gaya: `$model`")
                onModelPickerSelected?.invoke(teamId, model)
            }
        }
    }

    /** Model picker callbacks — HermesApp wiring me set hote hain. */
    var onModelPickerProviderSelected: ((String) -> List<String>)? = null
    var onModelPickerSelected: ((String, String) -> Unit)? = null

    /** Asal `send_clarify` — clarify card bhejo (indexed choice buttons). */
    suspend fun sendClarify(
        chatId: String,
        clarifyId: String,
        question: String,
        choices: List<String>,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        val teamId = metadataTeamId(metadata)
        val client = clientFor(chatId, teamId)
            ?: return SlackSendResult(success = false, error = "no client")
        val buttons = choices.mapIndexed { idx, choice ->
            buildJsonObject {
                put("type", "button")
                put("text", buildJsonObject {
                    put("type", "plain_text")
                    put("text", choice.take(75))
                })
                put("action_id", "hermes_clarify_choice_$idx")
                put("value", choice)
            }
        }.toMutableList()
        buttons.add(buildJsonObject {
            put("type", "button")
            put("text", buildJsonObject {
                put("type", "plain_text")
                put("text", "Kuch aur")
            })
            put("action_id", "hermes_clarify_other")
        })
        val blocks = buildJsonArray {
            add(buildJsonObject {
                put("type", "section")
                put("text", buildJsonObject {
                    put("type", "mrkdwn")
                    put("text", question)
                })
            })
            add(buildJsonObject {
                put("type", "actions")
                put("elements", JsonArray(buttons))
            })
        }
        val result = client.postMessage(chatId, question, blocks = blocks)
        return when (result) {
            is SlackApiResult.Ok -> {
                val ts = result.body["ts"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (ts.isNotEmpty()) {
                    if (clarifyMessages.size >= SLACK_CLARIFY_MESSAGE_MAX) {
                        val oldest = clarifyMessages.keys.firstOrNull()
                        if (oldest != null) clarifyMessages.remove(oldest)
                    }
                    clarifyMessages[clarifyId] = Triple(chatId, ts, question)
                }
                SlackSendResult(success = true, messageId = ts.ifBlank { null }, rawResponse = result.body)
            }
            is SlackApiResult.Error -> SlackSendResult(
                success = false, error = result.error.message, retryable = result.error.isTransient
            )
            else -> SlackSendResult(success = false, error = "unknown result")
        }
    }

    /** Asal `retire_clarify_card` — clarify card ko retire karo. */
    suspend fun retireClarifyCard(clarifyId: String, notice: String) {
        val entry = clarifyMessages.remove(clarifyId) ?: return
        val (channelId, ts, _) = entry
        runCatching {
            clientFor(channelId)?.updateMessage(channelId, ts, notice)
        }
    }

    /** Asal `_send_exec_approval_prompt` — exec approval card bhejo. */
    suspend fun sendExecApprovalPrompt(
        chatId: String,
        description: String,
        command: String,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult {
        val teamId = metadataTeamId(metadata)
        val client = clientFor(chatId, teamId)
            ?: return SlackSendResult(success = false, error = "no client")
        val blocks = buildJsonArray {
            add(buildJsonObject {
                put("type", "section")
                put("text", buildJsonObject {
                    put("type", "mrkdwn")
                    put("text", "⚠️ *Approval chahiye*\n$description\n```$command```")
                })
            })
            add(buildJsonObject {
                put("type", "actions")
                put("elements", JsonArray(listOf(
                    buildJsonObject {
                        put("type", "button")
                        put("text", buildJsonObject { put("type", "plain_text"); put("text", "Allow once") })
                        put("action_id", "hermes_approval_allow_once")
                        put("style", "primary")
                    },
                    buildJsonObject {
                        put("type", "button")
                        put("text", buildJsonObject { put("type", "plain_text"); put("text", "Allow session") })
                        put("action_id", "hermes_approval_allow_session")
                    },
                    buildJsonObject {
                        put("type", "button")
                        put("text", buildJsonObject { put("type", "plain_text"); put("text", "Allow always") })
                        put("action_id", "hermes_approval_allow_always")
                    },
                    buildJsonObject {
                        put("type", "button")
                        put("text", buildJsonObject { put("type", "plain_text"); put("text", "Deny") })
                        put("action_id", "hermes_approval_deny")
                        put("style", "danger")
                    }
                )))
            })
        }
        val result = client.postMessage(chatId, "Approval chahiye: $description", blocks = blocks)
        return when (result) {
            is SlackApiResult.Ok -> SlackSendResult(
                success = true,
                messageId = result.body["ts"]?.jsonPrimitive?.contentOrNull,
                rawResponse = result.body
            )
            is SlackApiResult.Error -> SlackSendResult(
                success = false, error = result.error.message, retryable = result.error.isTransient
            )
            else -> SlackSendResult(success = false, error = "unknown result")
        }
    }

    // ── Status / typing / streaming ──────────────────────────────────────

    /** Asal `send_typing` — Assistant status "is thinking..." dikhao. */
    suspend fun sendTyping(chatId: String, metadata: Map<String, Any?>? = null) {
        val teamId = metadataTeamId(metadata)
        val threadTs = resolveThreadTs(null, metadata) ?: return
        val client = clientFor(chatId, teamId) ?: return
        val key = Triple(teamId, chatId, threadTs)
        client.setSessionStatus(chatId, threadTs, "is thinking...", agentSessionsSupported)
        activeStatusThreads[key] = mapOf("status" to "is thinking...")
    }

    /** Asal `stop_typing` — Assistant status hatao. */
    suspend fun stopTyping(chatId: String, metadata: Map<String, Any?>? = null) {
        val teamId = metadataTeamId(metadata)
        val threadTs = resolveThreadTs(null, metadata)
        val client = clientFor(chatId, teamId) ?: return
        if (threadTs != null) {
            client.setSessionStatus(chatId, threadTs, "", agentSessionsSupported)
            activeStatusThreads.remove(Triple(teamId, chatId, threadTs))
        }
    }

    /** Asal `_clear_thread_status_quietly` — status chup-chap saaf karo. */
    private suspend fun clearThreadStatusQuietly(chatId: String, metadata: Map<String, Any?>?) {
        runCatching { stopTyping(chatId, metadata) }
    }

    /** Asal `on_processing_start` — processing shuru: reaction lagao. */
    suspend fun onProcessingStart(event: SlackInboundEvent) {
        if (!config.reactions) return
        val teamId = event.source.teamId.orEmpty()
        val ts = event.messageId
        if (ts.isBlank()) return
        val key = "$teamId:$ts"
        if (key in reactingMessageIds) return
        reactingMessageIds.add(key)
        val client = clientFor(event.source.chatId, teamId) ?: return
        client.setReaction(event.source.chatId, ts, "eyes", add = true)
    }

    /** Asal `on_processing_complete` — processing khatm: reaction hatao. */
    suspend fun onProcessingComplete(event: SlackInboundEvent, success: Boolean) {
        val teamId = event.source.teamId.orEmpty()
        val ts = event.messageId
        if (ts.isBlank()) return
        val key = "$teamId:$ts"
        if (key !in reactingMessageIds) return
        reactingMessageIds.remove(key)
        val client = clientFor(event.source.chatId, teamId) ?: return
        client.setReaction(event.source.chatId, ts, "eyes", add = false)
        if (success) client.setReaction(event.source.chatId, ts, "white_check_mark", add = true)
    }

    /** Asal native streaming — stream shuru karo (chat.startStream). */
    suspend fun startNativeStream(
        chatId: String,
        threadTs: String,
        text: String,
        metadata: Map<String, Any?>? = null
    ): String? {
        if (nativeStreamUnsupported) return null
        val teamId = metadataTeamId(metadata)
        val client = clientFor(chatId, teamId) ?: return null
        val result = client.startStream(chatId, threadTs, text)
        if (result is SlackApiResult.Error) {
            if (SLACK_NATIVE_STREAM_UNSUPPORTED_MARKERS.any { it in (result.error.slackError.orEmpty()) }) {
                nativeStreamUnsupported = true
            }
            return null
        }
        val streamTs = (result as? SlackApiResult.Ok)?.body?.get("stream_ts")
            ?.jsonPrimitive?.contentOrNull
            ?: (result as? SlackApiResult.Ok)?.body?.get("ts")?.jsonPrimitive?.contentOrNull
            ?: return null
        val key = "$teamId:$chatId:$threadTs"
        nativeStreams[key] = SlackNativeStreamState(
            teamId = teamId, channel = chatId, threadTs = threadTs,
            streamTs = streamTs, sent = text, started = true
        )
        return streamTs
    }

    /** Asal native streaming — delta jodo (chat.appendStream). */
    suspend fun appendNativeStream(
        chatId: String,
        threadTs: String,
        text: String,
        metadata: Map<String, Any?>? = null
    ): Boolean {
        val teamId = metadataTeamId(metadata)
        val key = "$teamId:$chatId:$threadTs"
        val stream = nativeStreams[key] ?: return false
        if (stream.stopped) return false
        val client = clientFor(chatId, teamId) ?: return false
        val clean = text.replace(Regex("[▉▍▌…]"), "")
        val result = client.appendStream(chatId, threadTs, stream.streamTs, clean)
        if (result is SlackApiResult.Ok) {
            nativeStreams[key] = stream.copy(sent = stream.sent + clean)
            return true
        }
        return false
    }

    /** Asal native streaming — stream band karo (chat.stopStream). */
    suspend fun stopNativeStream(
        chatId: String,
        threadTs: String,
        text: String,
        metadata: Map<String, Any?>? = null
    ): SlackSendResult? {
        val teamId = metadataTeamId(metadata)
        val key = "$teamId:$chatId:$threadTs"
        val stream = nativeStreams[key] ?: return null
        nativeStreams.remove(key)
        val client = clientFor(chatId, teamId) ?: return null
        val result = client.stopStream(chatId, threadTs, stream.streamTs, text)
        return when (result) {
            is SlackApiResult.Ok -> SlackSendResult(
                success = true,
                messageId = result.body["ts"]?.jsonPrimitive?.contentOrNull,
                rawResponse = result.body
            )
            is SlackApiResult.Error -> SlackSendResult(
                success = false, error = result.error.message, retryable = result.error.isTransient
            )
            else -> SlackSendResult(success = false, error = "unknown result")
        }
    }

    /** Asal `_try_finalize_stream` — active stream hi final message hai: seal karo. */
    private suspend fun tryFinalizeStream(
        chatId: String,
        content: String,
        metadata: Map<String, Any?>?
    ): SlackSendResult? {
        val teamId = metadataTeamId(metadata)
        val threadTs = resolveThreadTs(null, metadata) ?: return null
        val key = "$teamId:$chatId:$threadTs"
        if (!nativeStreams.containsKey(key)) return null
        return stopNativeStream(chatId, threadTs, content, metadata)
    }

    // ── Misc ─────────────────────────────────────────────────────────────

    /** Asal `create_handoff_thread` — seed message post karo, ts wapas do. */
    suspend fun createHandoffThread(parentChatId: String, name: String): String? {
        val client = clientFor(parentChatId) ?: return null
        val seedText = "Handoff: ${(name.ifBlank { "Hermes" }).take(80)}"
        val result = client.postMessage(parentChatId, seedText)
        return (result as? SlackApiResult.Ok)?.body?.get("ts")?.jsonPrimitive?.contentOrNull
    }

    /** Asal `get_chat_info` — channel info. */
    suspend fun getChatInfo(chatId: String): Map<String, Any?> {
        val channel = clientFor(chatId)?.fetchChannel(chatId)
            ?: return mapOf("id" to chatId)
        return mapOf(
            "id" to channel.id,
            "name" to channel.name,
            "type" to channel.channelType,
            "topic" to channel.topicText,
            "num_members" to channel.numMembers
        )
    }

    /** Asal `scope_id_for_chat` — channel ka team id. */
    fun scopeIdForChat(chatId: String): String? = channelTeam[chatId]

    /** Asal `_set_assistant_thread_title` — DM thread ka title set karo. */
    suspend fun setAssistantThreadTitle(
        channelId: String,
        threadTs: String,
        title: String,
        teamId: String = ""
    ): Boolean {
        val key = "$teamId:$channelId:$threadTs"
        if (key in titledAssistantThreads) return true
        val client = clientFor(channelId, teamId) ?: return false
        val clean = title.trim().replace(Regex("\\s+"), " ").take(80)
        if (clean.isBlank()) return false
        val ok = client.setSessionTitle(channelId, threadTs, clean, agentSessionsSupported)
        if (ok) titledAssistantThreads.add(key)
        return ok
    }
}
