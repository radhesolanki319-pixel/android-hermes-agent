package com.hermes.agent.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * ACP agent server — asal `server.py` ka port (HermesACPAgent).
 *
 * Editor (Zed, Claude Code, OpenCode, Pi) ACP JSON-RPC se judta hai:
 * initialize → authenticate → session/new → session/prompt → ... Har
 * session ek Hermes agent turn chalata hai; jawab stream hota hai
 * (agent_message_chunk / tool_call / plan / usage_update).
 *
 * Modes (edit approval policy ka client roop):
 * - "default" → ask (har edit par poochho)
 * - "accept_edits" → workspace_session (workspace + temp auto-allow)
 * - "dont_ask" → session (session ke edits auto-allow)
 *
 * Transport yaha se alag hai: server sirf lines leta/bhejta hai
 * (AcpTransport). Stdio ho ya loopback TCP — protocol ek hi hai.
 */
class AcpServer(
    private val sessionManager: AcpSessionManager,
    private val providerDetector: AcpAuth.ProviderDetector = AcpAuth.NO_PROVIDER,
    private val modelSource: AcpModelCatalog.ModelSource? = null,
    private val version: String = "0.1.0",
    private val approvalsTimeoutSeconds: Float? = null,
    /** Provenance ke liye DB row reader — HermesApp SessionDao se bharta hai. */
    private val provenanceReader: AcpProvenance.SessionRowReader? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    companion object {
        /** session/list ek page me kitne sessions (asal cap). */
        const val LIST_SESSIONS_PAGE_SIZE = 50

        const val MODE_DEFAULT = "default"
        const val EDIT_APPROVAL_POLICY_CONFIG_ID = "edit_approval_policy"
        const val EDIT_APPROVAL_POLICY_DEFAULT = "ask"

        /** mode id → (edit approval policy, display name, description). */
        val MODES: Map<String, Triple<String, String, String>> = linkedMapOf(
            "default" to Triple("ask", "Default", "Ask before edits."),
            "accept_edits" to Triple("workspace_session", "Accept Edits", "Auto-allow workspace and temp-dir edits; still asks for sensitive paths."),
            "dont_ask" to Triple("session", "Don't Ask", "Auto-allow file edits for this session except sensitive paths."),
        )

        /** Liveness probe — -32601 milta hai, client use "agent alive" samajhta hai. */
        val BENIGN_PROBE_METHODS = setOf("ping", "health", "healthcheck")
    }

    /** Client ko line bhejne ka raasta (transport lagata hai). */
    var sendLine: ((String) -> Unit)? = null

    /** Client jud gaya ya nahi. */
    var connected: Boolean = false
        private set

    private var requestCounter = 0L
    private val pendingClientRequests = LinkedHashMap<String, CompletableDeferred<JsonObject?>>()

    /** Slash commands ke liye agent ops — server khud implement karta hai. */
    private val agentOps = object : AcpCommands.AgentOps {
        override suspend fun switchModel(
            state: AcpSessionManager.SessionState,
            rawModel: String,
        ): Triple<String?, String, String> {
            return switchModel(state, rawModel, keepEndpoint = false)
        }

        override suspend fun compressContext(
            state: AcpSessionManager.SessionState,
            args: String,
        ): AcpSessionManager.CompressResult? {
            // Native Tier 2 / micro-compaction turn ke andar chalta hai;
            // standalone /compress ke liye agent seam abhi nahi hai.
            return null
        }

        override suspend fun resetSessionState(state: AcpSessionManager.SessionState) {
            state.agent.resetSessionState()
        }

        override suspend fun listTools(state: AcpSessionManager.SessionState): List<Pair<String, String>> {
            return state.agent.listTools()
        }

        override fun contextLength(state: AcpSessionManager.SessionState): Int =
            state.agent.contextLength()

        override fun compressionThreshold(state: AcpSessionManager.SessionState): Int =
            state.agent.compressionThreshold()

        override fun compressionEnabled(state: AcpSessionManager.SessionState): Boolean =
            state.agent.compressionEnabled()

        override fun version(): String = this@AcpServer.version

        override suspend fun steer(state: AcpSessionManager.SessionState, text: String): Boolean {
            return state.agent.redirect(text)
        }
    }

    // ---- connection ---------------------------------------------------------

    /** Client jud gaya — sender lagao. */
    fun onConnect(send: (String) -> Unit) {
        sendLine = send
        connected = true
    }

    /** Client gaya — pending requests chhodo, sessions end karo. */
    fun onDisconnect() {
        connected = false
        sendLine = null
        for ((_, deferred) in pendingClientRequests) deferred.complete(null)
        pendingClientRequests.clear()
        scope.launch {
            try {
                sessionManager.endAllSessions()
            } catch (e: Exception) {
                // Teardown kabhi raise nahi karta.
            }
        }
    }

    /**
     * Ek line aayi — parse karo, dispatch karo. Jawab/response isi call
     * se bheja jata hai (prompt lamba ho toh scope me chalta hai, line
     * loop nahi rukta — cancel beech me aa sakta hai).
     */
    fun handleLine(line: String) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return
        val element = try {
            AcpJsonRpc.json.parseToJsonElement(trimmed)
        } catch (e: Exception) {
            sendLine?.invoke(AcpJsonRpc.errorResponse(null, AcpJsonRpc.PARSE_ERROR, "Parse error: $e"))
            return
        }
        if (element !is JsonObject) {
            sendLine?.invoke(AcpJsonRpc.errorResponse(null, AcpJsonRpc.INVALID_REQUEST, "Request must be an object"))
            return
        }
        val id = element["id"]
        val method = element["method"]?.jsonPrimitive?.contentOrNull
        if (method == null) {
            // Jawab (server→client request ka) — pending deferred poora karo.
            val key = id?.jsonPrimitive?.contentOrNull
                ?: id?.toString()
            val deferred = key?.let { pendingClientRequests.remove(it) }
            if (deferred != null) {
                val result = element["result"] as? JsonObject
                deferred.complete(result)
            }
            return
        }
        val params = element["params"] as? JsonObject ?: JsonObject(emptyMap())
        val isNotification = id == null || id is JsonNull
        scope.launch {
            try {
                val result = dispatch(method, params)
                if (!isNotification && result != null) {
                    sendLine?.invoke(AcpJsonRpc.successResponse(id, result))
                }
            } catch (e: AcpRequestError) {
                if (!isNotification) {
                    sendLine?.invoke(AcpJsonRpc.errorResponse(id, e.code, e.message ?: "Request error"))
                }
            } catch (e: Exception) {
                if (!isNotification) {
                    sendLine?.invoke(AcpJsonRpc.errorResponse(id, AcpJsonRpc.INTERNAL_ERROR, "Internal error: $e"))
                }
            }
        }
    }

    /** JSON-RPC error — code ke saath. */
    class AcpRequestError(val code: Int, message: String) : Exception(message)

    // ---- dispatch ------------------------------------------------------------

    private suspend fun dispatch(method: String, params: JsonObject): JsonObject? {
        return when (method) {
            "initialize" -> initialize(params)
            "authenticate" -> authenticate(params)
            "session/new" -> newSession(params)
            "session/load" -> loadSession(params)
            "session/resume" -> resumeSession(params)
            "session/fork" -> forkSession(params)
            "session/list" -> listSessions(params)
            "session/prompt" -> prompt(params)
            "session/cancel" -> cancelSession(params)
            "session/set_model" -> setSessionModel(params)
            "session/set_mode" -> setSessionMode(params)
            "session/set_config_option" -> setConfigOption(params)
            else -> throw AcpRequestError(AcpJsonRpc.METHOD_NOT_FOUND, "Method not found: $method")
        }
    }

    // ---- lifecycle ------------------------------------------------------------

    private fun initialize(params: JsonObject): JsonObject {
        val requestedVersion = params["protocolVersion"]?.jsonPrimitive?.intOrNull
        val protocolVersion = requestedVersion ?: AcpJsonRpc.PROTOCOL_VERSION
        val clientInfo = params["clientInfo"] as? JsonObject
        val clientName = clientInfo?.get("name")?.jsonPrimitive?.contentOrNull ?: "unknown"
        val authMethods = AcpAuth.buildAuthMethods(providerDetector)
        return buildJsonObject {
            put("protocolVersion", JsonPrimitive(protocolVersion))
            put("agentInfo", buildJsonObject {
                put("name", JsonPrimitive("hermes-agent"))
                put("version", JsonPrimitive(version))
            })
            put("agentCapabilities", buildJsonObject {
                put("loadSession", JsonPrimitive(true))
                put("promptCapabilities", buildJsonObject {
                    put("image", JsonPrimitive(true))
                })
                put("sessionCapabilities", buildJsonObject {
                    put("fork", buildJsonObject {})
                    put("list", buildJsonObject {})
                    put("resume", buildJsonObject {})
                })
            })
            put("authMethods", kotlinx.serialization.json.buildJsonArray {
                for (method in authMethods) {
                    add(buildJsonObject {
                        put("id", JsonPrimitive(method.id))
                        put("name", JsonPrimitive(method.name))
                        put("description", JsonPrimitive(method.description))
                        put("type", JsonPrimitive(method.type))
                    })
                }
            })
        }.also {
            // Client ka naam sirf log ke liye — yaha chup-chaap rakha.
            @Suppress("UNUSED_VARIABLE")
            val ignored = clientName
        }
    }

    private fun authenticate(params: JsonObject): JsonObject? {
        val methodId = params["methodId"]?.jsonPrimitive?.contentOrNull
        return if (AcpAuth.authenticate(methodId, providerDetector)) {
            buildJsonObject {}
        } else {
            null
        }
    }

    // ---- sessions --------------------------------------------------------------

    private suspend fun newSession(params: JsonObject): JsonObject {
        val cwd = params["cwd"]?.jsonPrimitive?.contentOrNull ?: "."
        val mcpServers = parseMcpServers(params["mcpServers"] as? JsonArray)
        val state = try {
            sessionManager.createSession(cwd)
        } catch (e: Exception) {
            throw AcpRequestError(AcpJsonRpc.INTERNAL_ERROR, e.message ?: "Could not create session")
        }
        attachSessionMcp(state, mcpServers)
        return buildJsonObject {
            put("sessionId", JsonPrimitive(state.sessionId))
            put("models", buildModelState(state))
            put("modes", buildModeState(state))
            sessionProvenanceMeta(state)?.let { put("_meta", it) }
        }
    }

    private suspend fun loadSession(params: JsonObject): JsonObject? {
        val cwd = params["cwd"]?.jsonPrimitive?.contentOrNull ?: "."
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: return null
        val mcpServers = parseMcpServers(params["mcpServers"] as? JsonArray)
        val state = sessionManager.updateCwd(sessionId, cwd) ?: return null
        attachSessionMcp(state, mcpServers)
        // Spec: load/resume ko history session/update se pehle bhejni hai,
        // jawab se pehle — warna spec-compliant clients transcript kho dete hain.
        replaySessionHistory(state)
        return buildJsonObject {
            put("sessionId", JsonPrimitive(state.sessionId))
            put("models", buildModelState(state))
            put("modes", buildModeState(state))
            sessionProvenanceMeta(state)?.let { put("_meta", it) }
        }
    }

    private suspend fun resumeSession(params: JsonObject): JsonObject {
        val cwd = params["cwd"]?.jsonPrimitive?.contentOrNull ?: "."
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: ""
        val mcpServers = parseMcpServers(params["mcpServers"] as? JsonArray)
        var state = sessionManager.updateCwd(sessionId, cwd)
        if (state == null) {
            state = try {
                sessionManager.createSession(cwd)
            } catch (e: Exception) {
                throw AcpRequestError(AcpJsonRpc.INTERNAL_ERROR, e.message ?: "Could not create session")
            }
        }
        val session = state ?: throw AcpRequestError(AcpJsonRpc.INTERNAL_ERROR, "Could not create session")
        attachSessionMcp(session, mcpServers)
        replaySessionHistory(session)
        return buildJsonObject {
            put("sessionId", JsonPrimitive(session.sessionId))
            put("models", buildModelState(session))
            put("modes", buildModeState(session))
            sessionProvenanceMeta(session)?.let { put("_meta", it) }
        }
    }

    private suspend fun forkSession(params: JsonObject): JsonObject {
        val cwd = params["cwd"]?.jsonPrimitive?.contentOrNull ?: "."
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: ""
        val mcpServers = parseMcpServers(params["mcpServers"] as? JsonArray)
        val state = sessionManager.forkSession(sessionId, cwd)
            ?: return buildJsonObject { put("sessionId", JsonPrimitive("")) }
        attachSessionMcp(state, mcpServers)
        return buildJsonObject {
            put("sessionId", JsonPrimitive(state.sessionId))
            put("models", buildModelState(state))
            put("modes", buildModeState(state))
        }
    }

    private suspend fun listSessions(params: JsonObject): JsonObject {
        val cursor = params["cursor"]?.jsonPrimitive?.contentOrNull
        val cwd = params["cwd"]?.jsonPrimitive?.contentOrNull
        var infos = sessionManager.listSessions(cwd)
        if (!cursor.isNullOrEmpty()) {
            val index = infos.indexOfFirst { it.sessionId == cursor }
            infos = if (index >= 0) infos.drop(index + 1) else emptyList()
        }
        val hasMore = infos.size > LIST_SESSIONS_PAGE_SIZE
        val page = infos.take(LIST_SESSIONS_PAGE_SIZE)
        return buildJsonObject {
            put("sessions", kotlinx.serialization.json.buildJsonArray {
                for (info in page) {
                    add(buildJsonObject {
                        put("sessionId", JsonPrimitive(info.sessionId))
                        put("cwd", JsonPrimitive(info.cwd))
                        put("title", JsonPrimitive(info.title))
                        if (info.updatedAt != null) put("updatedAt", JsonPrimitive(info.updatedAt))
                    })
                }
            })
            if (hasMore && page.isNotEmpty()) {
                put("nextCursor", JsonPrimitive(page.last().sessionId))
            }
        }
    }

    private suspend fun cancelSession(params: JsonObject): JsonObject? {
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: return null
        val state = sessionManager.getSession(sessionId) ?: return null
        val cancelled = state.withLock {
            if (state.isRunning && state.currentPromptText.isNotEmpty()) {
                state.interruptedPromptText = state.currentPromptText
            }
            state.isRunning
        }
        if (cancelled) {
            try {
                state.agent.cancel()
            } catch (e: Exception) {
                // Interrupt fail = cancel phir bhi mana.
            }
        }
        return buildJsonObject {}
    }

    // ---- prompt (core) ----------------------------------------------------------

    private suspend fun prompt(params: JsonObject): JsonObject {
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: ""
        val state = sessionManager.getSession(sessionId)
            ?: return buildJsonObject { put("stopReason", JsonPrimitive("refusal")) }
        val promptBlocks = parsePromptBlocks(params["prompt"] as? JsonArray)
        val userText = AcpContent.extractText(promptBlocks).trim()
        val userContent = AcpContent.contentBlocksToUserContent(promptBlocks)
        val textOnly = promptBlocks.all { it is AcpPromptBlock.Text }
        val hasContent = userText.isNotEmpty() ||
            (userContent is List<*> && userContent.isNotEmpty())
        if (!hasContent) {
            return buildJsonObject { put("stopReason", JsonPrimitive("end_turn")) }
        }

        var finalUserText = userText
        var finalUserContent: Any = userContent
        // Interrupt rewrite — /steer ya cancelled prompt ka jod.
        if (textOnly && userContent is String) {
            val rewritten = rewritePromptForInterrupt(state, userText, userContent)
            finalUserText = rewritten.first
            finalUserContent = rewritten.second
        }

        // Slash commands sirf text-only prompts me chalte hain.
        if (textOnly && finalUserContent is String && finalUserText.startsWith("/")) {
            val responseText = AcpCommands.handleSlashCommand(finalUserText, state, agentOps)
            if (responseText != null) {
                sendSessionUpdate(sessionId, AcpUpdates.agentMessageChunk(responseText))
                sendUsageUpdate(state)
                drainQueuedPrompts(state, sessionId)
                return buildJsonObject { put("stopReason", JsonPrimitive("end_turn")) }
            }
        }

        val absorbed = claimTurnOrQueue(state, sessionId, finalUserText, finalUserContent, textOnly)
        if (absorbed != null) {
            sendSessionUpdate(sessionId, AcpUpdates.agentMessageChunk(absorbed))
            return buildJsonObject { put("stopReason", JsonPrimitive("end_turn")) }
        }

        val preTurnAgentSessionId = state.agent.sessionId
        val cbs = wireTurnCallbacks(state)
        val outcome: AcpSessionManager.TurnOutcome
        try {
            outcome = state.agent.runTurnStreaming(
                userContent = finalUserContent,
                history = state.historySnapshot(),
                onTextDelta = { text ->
                    if (text.isNotEmpty()) {
                        cbs.streamed = true
                        sendSessionUpdate(
                            sessionId,
                            AcpUpdates.agentMessageChunk(text, messageId = state.messageIds?.current()),
                        )
                    }
                },
                onToolCalls = { calls ->
                    for (call in calls) {
                        val id = cbs.tracker.open(call.name, call.arguments)
                        sendSessionUpdate(
                            sessionId,
                            AcpTools.buildToolStart(id, call.name, call.arguments),
                        )
                    }
                },
            )
        } catch (e: Exception) {
            state.withLock {
                state.isRunning = false
                state.currentPromptText = ""
            }
            return buildJsonObject { put("stopReason", JsonPrimitive("end_turn")) }
        }

        return finishTurn(state, sessionId, outcome, preTurnAgentSessionId, cbs)
    }

    /** Turn callbacks ka holder — streaming + tool tracking. */
    private class TurnCallbacks(
        val tracker: AcpEvents.ToolCallTracker = AcpEvents.ToolCallTracker(),
        var streamed: Boolean = false,
    )

    /**
     * Turn callbacks lagao: naya turn → naya assistant message id.
     * Approval/edit-approval binding native agent handle ke andar hoti
     * hai (HermesApp adapter `makeApprovalCallback` /
     * `makeEditApprovalRequester` ko agent ke approval raaste se jodta
     * hai) — native agent ke paas asal jaisa per-turn callback slot
     * nahi hai.
     */
    private fun wireTurnCallbacks(
        state: AcpSessionManager.SessionState,
    ): TurnCallbacks {
        val cbs = TurnCallbacks()
        if (state.messageIds == null) {
            state.messageIds = AcpEvents.AssistantMessageIdAllocator()
        }
        // Naya turn → naya message id.
        state.messageIds?.close()
        return cbs
    }

    private suspend fun finishTurn(
        state: AcpSessionManager.SessionState,
        sessionId: String,
        outcome: AcpSessionManager.TurnOutcome,
        preTurnAgentSessionId: String,
        cbs: TurnCallbacks,
    ): JsonObject {
        var cancelled = false
        try {
            state.replaceHistory(outcome.messages)
            sessionManager.saveSession(sessionId)

            // Head rotate hua (compression split) toh provenance bhejo.
            val postTurnAgentSessionId = state.agent.sessionId
            if (postTurnAgentSessionId != preTurnAgentSessionId) {
                sendSessionInfoUpdate(
                    sessionId,
                    currentHermesSessionId = postTurnAgentSessionId,
                    previousHermesSessionId = preTurnAgentSessionId,
                )
            }

            // Tool calls band karo — final history ke tool rows se.
            closeToolCallsFromHistory(state, sessionId, outcome.messages, cbs.tracker)
            AcpEvents.flushOpenToolCalls(cbs.tracker) { update ->
                sendSessionUpdate(sessionId, update)
            }

            val finalResponse = outcome.finalResponse.orEmpty()
            cancelled = outcome.interrupted
            if (finalResponse.isNotEmpty() && !cancelled) {
                // Stream hua ho toh final text dobara nahi bhejte — sirf
                // tab jab response transform hua ho (plugin ne badla ho).
                if (!cbs.streamed || outcome.responseTransformed) {
                    val messageId = state.messageIds?.let {
                        if (cbs.streamed && outcome.responseTransformed) it.last() ?: it.current()
                        else it.current()
                    }
                    sendSessionUpdate(sessionId, AcpUpdates.agentMessageChunk(finalResponse, messageId = messageId))
                    state.messageIds?.close()
                }
            }
        } finally {
            state.withLock {
                state.isRunning = false
                state.currentPromptText = ""
            }
            drainQueuedPrompts(state, sessionId)
        }
        sendUsageUpdate(state)
        val usage = if (outcome.inputTokens > 0 || outcome.outputTokens > 0 || outcome.totalTokens > 0) {
            buildJsonObject {
                put("inputTokens", JsonPrimitive(outcome.inputTokens))
                put("outputTokens", JsonPrimitive(outcome.outputTokens))
                put("totalTokens", JsonPrimitive(outcome.totalTokens))
                outcome.reasoningTokens?.let { put("thoughtTokens", JsonPrimitive(it)) }
                outcome.cacheReadTokens?.let { put("cachedReadTokens", JsonPrimitive(it)) }
            }
        } else null
        return buildJsonObject {
            put("stopReason", JsonPrimitive(if (cancelled) "cancelled" else "end_turn"))
            if (usage != null) put("usage", usage)
        }
    }

    /** Final history ke tool rows se khule calls band karo. */
    private fun closeToolCallsFromHistory(
        state: AcpSessionManager.SessionState,
        sessionId: String,
        messages: List<AcpEvents.AcpHistoryMessage>,
        tracker: AcpEvents.ToolCallTracker,
    ) {
        val activeCalls = LinkedHashMap<String, Pair<String, Map<String, Any?>>>()
        for (message in messages) {
            if (message.role == "assistant") {
                for (call in message.toolCalls) {
                    if (call.id.isNotBlank()) {
                        activeCalls[call.id] = call.name to AcpTools.coerceToolArgs(call.arguments)
                    }
                }
            } else if (message.role == "tool") {
                val id = message.toolCallId?.trim().orEmpty()
                if (id.isEmpty()) continue
                val (toolName, args) = activeCalls.remove(id) ?: continue
                val closed = tracker.closeOldest(toolName) ?: continue
                sendSessionUpdate(
                    sessionId,
                    AcpTools.buildToolComplete(closed.first, toolName, result = message.content, functionArgs = args),
                )
                if (toolName == "todo") {
                    val plan = AcpEvents.buildPlanUpdateFromTodoResult(message.content)
                    if (plan != null) sendSessionUpdate(sessionId, plan)
                }
            }
        }
    }

    private suspend fun drainQueuedPrompts(
        state: AcpSessionManager.SessionState,
        sessionId: String,
    ) {
        while (true) {
            val next = state.withLock {
                if (state.isRunning || state.commandOp || state.queuedPrompts.isEmpty()) null
                else state.queuedPrompts.removeAt(0)
            } ?: return
            sendSessionUpdate(sessionId, AcpUpdates.userMessageChunk(next))
            prompt(
                buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("prompt", kotlinx.serialization.json.buildJsonArray {
                        add(buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put("text", JsonPrimitive(next))
                        })
                    })
                }
            )
        }
    }

    // ---- turn claim / interrupt ---------------------------------------------------

    private fun rewritePromptForInterrupt(
        state: AcpSessionManager.SessionState,
        userText: String,
        userContent: String,
    ): Pair<String, String> {
        if (userText.startsWith("/steer")) {
            val steerText = userText.removePrefix("/steer").trim()
            if (steerText.isEmpty()) return userText to userContent
            val (idle, interruptedPrompt) = takeInterruptedPrompt(state)
            if (interruptedPrompt.isNotEmpty()) {
                val attached = "$interruptedPrompt\n\nUser correction/guidance after interrupt: $steerText"
                return attached to attached
            }
            if (idle) return steerText to steerText
            return userText to userContent
        }
        if (!userText.startsWith("/")) {
            val (_, interruptedPrompt) = takeInterruptedPrompt(state)
            if (interruptedPrompt.isNotEmpty()) {
                val attached = "$interruptedPrompt\n\nUser correction/guidance after interrupt: $userText"
                return attached to attached
            }
        }
        return userText to userContent
    }

    /** Cancelled prompt lo (sirf idle session se) — (idle, text). */
    private fun takeInterruptedPrompt(
        state: AcpSessionManager.SessionState,
    ): Pair<Boolean, String> {
        return state.withLock {
            if (state.isRunning) {
                false to ""
            } else {
                val text = state.interruptedPromptText
                state.interruptedPromptText = ""
                true to text
            }
        }
    }

    /**
     * Turn claim karo; live turn ho toh redirect karo (text-only, agent
     * support kare) ya queue karo. Absorb hua toh client message milta hai.
     */
    private fun claimTurnOrQueue(
        state: AcpSessionManager.SessionState,
        sessionId: String,
        userText: String,
        userContent: Any,
        textOnly: Boolean,
    ): String? {
        return state.withLock {
            if (!state.isRunning && !state.commandOp) {
                state.isRunning = true
                state.currentPromptText = userText.ifEmpty { "[Image attachment]" }
                return@withLock null
            }
            if (state.isRunning && textOnly && userContent is String &&
                state.agent.supportsRedirect
            ) {
                try {
                    if (state.agent.redirect(userContent)) {
                        return@withLock "Redirected the active turn with your correction."
                    }
                } catch (e: Exception) {
                    // Redirect fail = queue karo.
                }
            }
            state.queuedPrompts += userText.ifEmpty { "[Image attachment]" }
            "Queued for the next turn. (${state.queuedPrompts.size} queued)"
        }
    }

    // ---- session settings ----------------------------------------------------------

    private suspend fun setSessionModel(params: JsonObject): JsonObject? {
        val modelId = params["modelId"]?.jsonPrimitive?.contentOrNull ?: return null
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: return null
        val state = sessionManager.getSession(sessionId) ?: return null
        val busy = state.withLock {
            if (state.isRunning || state.commandOp) true else {
                state.commandOp = true
                false
            }
        }
        if (busy) {
            throw AcpRequestError(AcpJsonRpc.INTERNAL_ERROR, "Session is busy; switch models while the session is idle")
        }
        try {
            try {
                switchModel(state, modelId, keepEndpoint = true)
            } catch (e: ModelRejected) {
                throw AcpRequestError(AcpJsonRpc.INVALID_PARAMS, e.message ?: "Cannot switch model")
            }
        } finally {
            state.withLock { state.commandOp = false }
            scope.launch { drainQueuedPrompts(state, sessionId) }
        }
        return buildJsonObject {}
    }

    /** Model switch — asal _switch_model. Galat model = ModelRejected. */
    private suspend fun switchModel(
        state: AcpSessionManager.SessionState,
        rawModel: String,
        keepEndpoint: Boolean,
    ): Triple<String?, String, String> {
        // `provider:model` picker ids provider ban jate hain.
        val explicitProvider: String?
        val modelInput: String
        val colonIndex = rawModel.indexOf(':')
        if (colonIndex > 0 && !rawModel.startsWith("custom:")) {
            explicitProvider = rawModel.substring(0, colonIndex).trim().lowercase()
            modelInput = rawModel.substring(colonIndex + 1).trim()
        } else if (rawModel.startsWith("custom:")) {
            val rest = rawModel.removePrefix("custom:")
            val secondColon = rest.indexOf(':')
            if (secondColon > 0) {
                explicitProvider = "custom:" + rest.substring(0, secondColon).trim().lowercase()
                modelInput = rest.substring(secondColon + 1).trim()
            } else {
                explicitProvider = "custom"
                modelInput = rest.trim()
            }
        } else {
            explicitProvider = null
            modelInput = rawModel.trim()
        }
        if (modelInput.isEmpty()) throw ModelRejected("Cannot switch to $rawModel")
        val currentProvider = state.agent.provider
        val targetProvider = explicitProvider ?: currentProvider ?: "openrouter"
        val oldAgent = state.agent
        val rebuilt = sessionManager.rebuildAgent(
            state,
            model = modelInput,
            provider = targetProvider,
            baseUrl = if (keepEndpoint && targetProvider == currentProvider) oldAgent.baseUrl else null,
            apiMode = if (keepEndpoint && targetProvider == currentProvider) oldAgent.apiMode else null,
        ) ?: throw ModelRejected("Cannot switch to $rawModel")
        sessionManager.saveSession(state.sessionId)
        return Triple(currentProvider, targetProvider, rebuilt.model)
    }

    /** Model switch ne mana kiya (koi provider serve nahi kar sakta). */
    class ModelRejected(message: String) : Exception(message)

    private suspend fun setSessionMode(params: JsonObject): JsonObject? {
        val modeId = params["modeId"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: return null
        val state = sessionManager.getSession(sessionId) ?: return null
        val normalized = if (modeId in MODES) modeId else MODE_DEFAULT
        state.mode = normalized
        sessionManager.saveSession(sessionId)
        return buildJsonObject {}
    }

    private suspend fun setConfigOption(params: JsonObject): JsonObject? {
        val configId = params["configId"]?.jsonPrimitive?.contentOrNull ?: return null
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: return null
        val value = params["value"]?.jsonPrimitive?.contentOrNull ?: ""
        val state = sessionManager.getSession(sessionId) ?: return null
        if (configId == EDIT_APPROVAL_POLICY_CONFIG_ID) {
            val modeForPolicy = MODES.entries.firstOrNull { it.value.first == value }?.key ?: MODE_DEFAULT
            state.mode = modeForPolicy
        } else {
            state.configOptions[configId] = value
        }
        sessionManager.saveSession(sessionId)
        return buildJsonObject {
            put("configOptions", kotlinx.serialization.json.buildJsonArray {})
        }
    }

    // ---- helpers ---------------------------------------------------------------------

    private fun buildModelState(state: AcpSessionManager.SessionState): JsonObject {
        val model = state.model.trim()
        val provider = state.agent.provider ?: AcpAuth.NO_PROVIDER.detectProvider() ?: "openrouter"
        val source = modelSource
        if (source != null) {
            try {
                val built = AcpModelCatalog.buildModelState(model, provider, state.agent.baseUrl, source)
                if (built != null) {
                    val (models, currentModelId) = built
                    return buildSessionModelState(models, currentModelId)
                }
            } catch (e: Exception) {
                // Catalog fail = single-row fallback.
            }
        }
        if (model.isEmpty()) return buildJsonObject {}
        val choice = AcpModelCatalog.encodeModelChoice(provider, model)
        return buildSessionModelState(
            listOf(AcpModelInfo(modelId = choice, name = model)),
            choice,
        )
    }

    private fun buildModeState(state: AcpSessionManager.SessionState): JsonObject {
        val current = state.mode.takeIf { it in MODES } ?: MODE_DEFAULT
        return buildSessionModeState(
            current,
            MODES.entries.map { (id, triple) ->
                AcpSessionMode(id = id, name = triple.second, description = triple.third)
            },
        )
    }

    private fun editApprovalPolicyForState(
        state: AcpSessionManager.SessionState,
    ): Pair<String, String?> {
        val mode = state.mode.takeIf { it in MODES } ?: MODE_DEFAULT
        val policy = MODES[mode]?.first ?: EDIT_APPROVAL_POLICY_DEFAULT
        return policy to state.cwd
    }

    /** ACP-provided MCP servers jodo — stdio Android par spawn nahi hota. */
    private fun attachSessionMcp(
        state: AcpSessionManager.SessionState,
        servers: List<AcpMcpServer>,
    ) {
        if (servers.isEmpty()) return
        state.mcpServers = servers
        // stdio servers ko subprocess chahiye hota hai — Android app
        // arbitrary commands spawn nahi kar sakti, isliye woh config
        // darj rehti hai par tool surface me nahi aati (fail-closed).
        // http/sse servers `mcp-<name>` toolsets ke roop me darj hote
        // hain; asal registration HermesApp ki wiring se hogi.
    }

    private fun parseMcpServers(raw: JsonArray?): List<AcpMcpServer> =
        com.hermes.agent.acp.parseMcpServers(raw)

    private suspend fun replaySessionHistory(state: AcpSessionManager.SessionState) {
        if (!connected) return
        val history = state.historySnapshot()
        if (history.isEmpty()) return
        for (update in AcpEvents.historyReplayUpdates(history)) {
            if (!sendSessionUpdate(state.sessionId, update)) return
        }
    }

    private fun sessionProvenanceMeta(
        state: AcpSessionManager.SessionState,
    ): JsonObject? {
        val reader = provenanceReader ?: return null
        return try {
            AcpProvenance.sessionProvenanceMeta(
                reader, state.sessionId, state.agent.sessionId,
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun sendSessionInfoUpdate(
        sessionId: String,
        currentHermesSessionId: String,
        previousHermesSessionId: String? = null,
    ) {
        val updatedAt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date())
        val reader = provenanceReader
        val meta = if (reader != null) {
            try {
                AcpProvenance.sessionProvenanceMeta(reader, sessionId, currentHermesSessionId, previousHermesSessionId)
            } catch (e: Exception) {
                null
            }
        } else null
        // Title DB row se aata hai (server ke paas SessionDao nahi hai);
        // HermesApp seam se judne par title bhi bhara jayega.
        sendSessionUpdate(
            sessionId,
            AcpUpdates.sessionInfoUpdate(null, updatedAt, meta = meta),
        )
    }

    private suspend fun sendUsageUpdate(state: AcpSessionManager.SessionState) {
        if (!connected) return
        val size = state.agent.contextLength()
        if (size <= 0) return
        val used = try {
            AcpCommands.estimateTokensRough(state.historySnapshot())
        } catch (e: Exception) {
            0
        }
        sendSessionUpdate(state.sessionId, AcpUpdates.usageUpdate(size, maxOf(used, 0)))
    }

    /** `session/update` notification bhejo — fail ho toh false. */
    private fun sendSessionUpdate(sessionId: String, update: JsonObject): Boolean {
        val sender = sendLine ?: return false
        return try {
            val params = buildJsonObject {
                put("sessionId", JsonPrimitive(sessionId))
                put("update", update)
            }
            sender(AcpJsonRpc.notification("session/update", params))
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Client se permission mango — server→client JSON-RPC request.
     * Jawab aane tak suspend karta hai (timeout caller lagata hai).
     */
    suspend fun requestPermission(params: JsonObject): JsonObject? {
        val sender = sendLine ?: return null
        requestCounter++
        val id = "perm-$requestCounter"
        val deferred = CompletableDeferred<JsonObject?>()
        pendingClientRequests[id] = deferred
        try {
            sender(AcpJsonRpc.clientRequest(id, "session/request_permission", params))
        } catch (e: Exception) {
            pendingClientRequests.remove(id)
            return null
        }
        return try {
            deferred.await()
        } finally {
            pendingClientRequests.remove(id)
        }
    }

    /** Turn ke liye approval callback banao (dangerous commands). */
    fun makeApprovalCallback(
        state: AcpSessionManager.SessionState,
    ): AcpPermissions.ApprovalCallback {
        return AcpPermissions.ApprovalCallback(
            sessionId = state.sessionId,
            requestPermission = { params -> requestPermission(params) },
            sendUpdate = { update -> sendSessionUpdate(state.sessionId, update) },
            configuredTimeoutSeconds = approvalsTimeoutSeconds,
        )
    }

    /** Turn ke liye edit approval requester banao. */
    fun makeEditApprovalRequester(
        state: AcpSessionManager.SessionState,
    ): AcpEditApproval.AcpEditApprovalRequester {
        return AcpEditApproval.AcpEditApprovalRequester(
            sessionId = state.sessionId,
            requestPermission = { params -> requestPermission(params) },
            autoApproveGetter = { editApprovalPolicyForState(state) },
            sendUpdate = { update -> sendSessionUpdate(state.sessionId, update) },
            configuredTimeoutSeconds = approvalsTimeoutSeconds,
        )
    }
}
