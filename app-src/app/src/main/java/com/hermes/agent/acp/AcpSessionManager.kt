package com.hermes.agent.acp

import com.hermes.agent.core.MessageEntity
import com.hermes.agent.core.SessionDao
import com.hermes.agent.core.SessionEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

/**
 * ACP session manager — asal `session.py` ka port.
 *
 * ACP sessions ko Hermes agent instances se jodta hai. Sessions memory
 * me rehti hain aur shared SessionDB me persist hoti hain (source="acp"),
 * taaki restart ke baad bhi `load_session`/`resume_session` poori history
 * wapas la sake.
 *
 * Agent khud apni transcript incrementally persist karta hai (asal ki
 * tarah) — isliye yeh manager sirf session row + metadata sambhalta hai,
 * messages ko dobara replace nahi karta (replace_messages() archived
 * rows ko mita deta — asal ne bhi yeh raasta band kar diya tha).
 */
class AcpSessionManager(
    private val sessionDao: SessionDao?,
    private val agentFactory: AcpAgentFactory?,
) {

    /** Ek turn ka natija — server ko final response + history chahiye. */
    data class TurnOutcome(
        val finalResponse: String?,
        val messages: List<AcpEvents.AcpHistoryMessage>,
        val inputTokens: Long = 0,
        val outputTokens: Long = 0,
        val totalTokens: Long = 0,
        val reasoningTokens: Long? = null,
        val cacheReadTokens: Long? = null,
        val interrupted: Boolean = false,
        val responseTransformed: Boolean = false,
    )

    /** Turn ke dauraan aaya tool call (id/naam/arguments). */
    data class TurnToolCall(
        val id: String,
        val name: String,
        val arguments: Map<String, Any?>,
    )

    /**
     * Per-session agent handle — HermesApp asal HermesAgent se bharta hai.
     * Streaming turn native TurnStreamEvent se aata hai (TextDelta /
     * ToolCalls / TurnFinished); per-tool progress callback native agent
     * me nahi hai, isliye tool start/complete stream se nikalte hain.
     */
    interface AcpAgentHandle {
        val model: String
        val provider: String?
        val baseUrl: String
        val apiMode: String?
        val sessionId: String

        /**
         * Streaming turn chalao. Text tukde aur tool calls callbacks se
         * aate hain; natija TurnOutcome hai.
         */
        suspend fun runTurnStreaming(
            userContent: Any,
            history: List<AcpEvents.AcpHistoryMessage>,
            onTextDelta: (String) -> Unit,
            onToolCalls: (List<TurnToolCall>) -> Unit,
        ): TurnOutcome

        /** Turn roko (cancel). */
        fun cancel()

        /** Live turn me correction ghusao — hua toh true. */
        fun redirect(text: String): Boolean

        /** Kya yeh agent live redirect support karta hai. */
        val supportsRedirect: Boolean

        /** Session state reset karo (history saaf karne ke baad). */
        suspend fun resetSessionState()

        /** Tools ki list (naam → description). */
        suspend fun listTools(): List<Pair<String, String>>

        /** Context window (tokens) — na pata ho toh 0. */
        fun contextLength(): Int

        /** Compression threshold (tokens) — na pata ho toh 0. */
        fun compressionThreshold(): Int

        /** Auto-compaction on hai ya nahi. */
        fun compressionEnabled(): Boolean
    }

    /** Agent factory — HermesApp asal HermesAgent banata hai. */
    fun interface AcpAgentFactory {
        /**
         * Session ke liye agent banao. Null mile toh session nahi banta
         * (jaise provider configure nahi hai) — server saaf -32603 deta hai.
         */
        fun create(
            sessionId: String,
            cwd: String,
            model: String?,
            provider: String?,
            baseUrl: String?,
            apiMode: String?,
            enabledToolsets: List<String>?,
            disabledToolsets: List<String>?,
        ): AcpAgentHandle?
    }

    /** Compress ka natija — /compress command ke liye. */
    data class CompressResult(
        val beforeMessages: Int,
        val afterMessages: Int,
        val beforeTokens: Int,
        val afterTokens: Int,
    )

    /** Per-session state — asal SessionState. */
    class SessionState(
        val sessionId: String,
        var agent: AcpAgentHandle,
        var cwd: String = ".",
        var model: String = "",
        var provider: String? = null,
        var mode: String = "default",
        var configOptions: MutableMap<String, String> = LinkedHashMap(),
        var history: MutableList<AcpEvents.AcpHistoryMessage> = ArrayList(),
        var isRunning: Boolean = false,
        var commandOp: Boolean = false,
        val queuedPrompts: MutableList<String> = ArrayList(),
        var currentPromptText: String = "",
        var interruptedPromptText: String = "",
        var messageIds: AcpEvents.AssistantMessageIdAllocator? = null,
        /** ACP client se aaye MCP servers (session-scoped). */
        var mcpServers: List<AcpMcpServer> = emptyList(),
    ) {
        /** Chhoti critical sections ke liye lock (kabhi suspend nahi hota). */
        private val lock = ReentrantLock()

        /** Lock ke andar chalao (suspend nahi karta — chhota kaam hi). */
        fun <T> withLock(block: () -> T): T {
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }

        /** Manager ka back-ref — save ke liye (create/fork lagata hai). */
        var manager: AcpSessionManager? = null

        /** History ki copy (command handlers ke liye). */
        fun historySnapshot(): List<AcpEvents.AcpHistoryMessage> =
            withLock { history.toList() }

        /** History saaf karo (reset). */
        fun clearHistory() {
            withLock { history.clear() }
        }

        /** History badlo (turn ke baad). */
        fun replaceHistory(newHistory: List<AcpEvents.AcpHistoryMessage>) {
            withLock {
                history.clear()
                history.addAll(newHistory)
            }
        }
    }

    /** Session list ka halka roop — asal _session_info. */
    data class SessionInfo(
        val sessionId: String,
        val cwd: String,
        val model: String?,
        val historyLen: Int,
        val title: String,
        val updatedAt: String?,
    )

    private val sessions = LinkedHashMap<String, SessionState>()
    private val mapLock = Mutex()
    private val restoreLock = Mutex()

    /** ACP toolsets + session MCP toolsets — asal _expand_acp_enabled_toolsets. */
    fun expandAcpEnabledToolsets(
        toolsets: List<String>? = null,
        mcpServerNames: List<String>? = null,
    ): List<String> {
        val names = ArrayList<String>()
        if (toolsets == null) names += "hermes-acp" else names += toolsets.filter { it.isNotEmpty() }
        for (server in mcpServerNames ?: emptyList()) {
            if (server.isNotEmpty()) names += "mcp-$server"
        }
        return names.distinct()
    }

    /** Naya session banao — unique id + taaza agent. */
    suspend fun createSession(cwd: String = "."): SessionState {
        val cleanCwd = translateAcpCwd(cwd)
        val sessionId = UUID.randomUUID().toString()
        val agent = makeAgent(sessionId = sessionId, cwd = cleanCwd)
            ?: throw IllegalStateException("No LLM provider configured. Run Hermes setup first.")
        val state = installState(sessionId, agent, cleanCwd, agent.model, emptyList())
        return state
    }

    /** Session lao — memory me na ho toh DB se restore karo. */
    suspend fun getSession(sessionId: String): SessionState? {
        mapLock.withLock { sessions[sessionId] }?.let { return it }
        return restoreLock.withLock {
            mapLock.withLock { sessions[sessionId] } ?: restore(sessionId)
        }
    }

    /** Session fork karo — history deep-copy karke naya session. */
    suspend fun forkSession(sessionId: String, cwd: String = "."): SessionState? {
        val cleanCwd = translateAcpCwd(cwd)
        val original = getSession(sessionId) ?: return null
        val newId = UUID.randomUUID().toString()
        val agent = makeAgent(sessionId = newId, cwd = cleanCwd, model = original.model.ifEmpty { null })
            ?: throw IllegalStateException("No LLM provider configured. Run Hermes setup first.")
        val copiedHistory = original.historySnapshot().map { it.copy() }
        val state = installState(newId, agent, cleanCwd, agent.model.ifEmpty { original.model }, copiedHistory)
        // Fork ki copied history agent ne flush nahi ki hoti — ek baar likho.
        persistCopiedMessages(state, copiedHistory)
        return state
    }

    /** Saare sessions ki halki jaankari (memory + DB), naye pehle. */
    suspend fun listSessions(cwd: String? = null): List<SessionInfo> {
        val normalizedCwd = cwd?.let { normalizeCwdForCompare(it) }
        val dao = sessionDao
        val persistedRows = LinkedHashMap<String, SessionEntity>()
        if (dao != null) {
            try {
                for (row in dao.listSessionsBySource("acp", 1000)) {
                    persistedRows[row.id] = row
                }
            } catch (e: Exception) {
                // DB fail = sirf memory wale dikhao.
            }
        }
        fun matches(sessionCwd: String): Boolean =
            normalizedCwd == null || normalizeCwdForCompare(sessionCwd) == normalizedCwd

        val results = ArrayList<SessionInfo>()
        val seenIds = HashSet<String>()
        mapLock.withLock {
            for (state in sessions.values) {
                seenIds += state.sessionId
                if (state.historySnapshot().isEmpty() || !matches(state.cwd)) continue
                val persisted = persistedRows[state.sessionId]
                results += sessionInfo(
                    sid = state.sessionId,
                    cwd = state.cwd,
                    model = state.model,
                    historyLen = state.historySnapshot().size,
                    title = persisted?.title,
                    preview = firstUserPreview(state.historySnapshot(), persisted?.title ?: ""),
                    updatedAt = persisted?.startedAt?.let { startedAtIso(it) },
                )
            }
        }
        for ((sid, row) in persistedRows) {
            if (sid in seenIds) continue
            val meta = parseModelConfig(row.metadataJson)
            val sessionCwd = meta["cwd"]?.toString() ?: "."
            if (row.messageCount <= 0 || !matches(sessionCwd)) continue
            results += sessionInfo(
                sid = sid,
                cwd = sessionCwd,
                model = meta["model"]?.toString(),
                historyLen = row.messageCount,
                title = row.title,
                preview = "",
                updatedAt = startedAtIso(row.startedAt),
            )
        }
        results.sortByDescending { updatedAtSortKey(it.updatedAt) }
        return results
    }

    /** Session ka cwd badlo (tools + persist). */
    suspend fun updateCwd(sessionId: String, cwd: String): SessionState? {
        val cleanCwd = translateAcpCwd(cwd)
        val state = getSession(sessionId) ?: return null
        state.cwd = cleanCwd
        persist(state)
        return state
    }

    /**
     * Session ka agent dobara banao (model switch) — history/mode/queue
     * rehte hain, sirf agent badalta hai. Naya agent na bane toh purana
     * hi rehta hai (failed switch session ko tode nahi).
     */
    suspend fun rebuildAgent(
        state: SessionState,
        model: String,
        provider: String?,
        baseUrl: String? = null,
        apiMode: String? = null,
    ): AcpAgentHandle? {
        val agent = makeAgent(
            sessionId = state.sessionId,
            cwd = state.cwd,
            model = model,
            provider = provider,
            baseUrl = baseUrl,
            apiMode = apiMode,
            enabledToolsets = expandAcpEnabledToolsets(
                toolsets = listOf("hermes-acp"),
                mcpServerNames = state.mcpServers.map { it.name },
            ),
        ) ?: return null
        state.agent = agent
        state.model = model
        state.provider = provider
        return agent
    }

    /** Session persist karo (turn/model switch/slash ke baad). */
    suspend fun saveSession(sessionId: String) {
        val state = mapLock.withLock { sessions[sessionId] } ?: return
        persist(state)
    }

    /**
     * Saare live sessions ko ended stamp karo (stdio shutdown par).
     * ACP v0.9 me per-session destroy nahi hai — process band hote hi
     * client chala gaya, isliye yahi session end hai. Bina iske rows
     * hamesha khuli rehti hain aur prune/archive unhe chhoo nahi pata.
     * Baad me load/resume row ko phir kholta hai.
     */
    suspend fun endAllSessions(endReason: String = "acp_disconnect"): Int {
        val dao = sessionDao ?: return 0
        val ids = mapLock.withLock { sessions.keys.toList() }
        var ended = 0
        val nowSeconds = System.currentTimeMillis() / 1000.0
        for (id in ids) {
            try {
                dao.endSession(id, nowSeconds, endReason)
                ended++
            } catch (e: Exception) {
                // Teardown kabhi raise nahi karta.
            }
        }
        return ended
    }

    // ---- persistence -------------------------------------------------------

    private suspend fun installState(
        sessionId: String,
        agent: AcpAgentHandle,
        cwd: String,
        model: String,
        history: List<AcpEvents.AcpHistoryMessage>,
        persist: Boolean = true,
    ): SessionState {
        val state = SessionState(
            sessionId = sessionId,
            agent = agent,
            cwd = cwd,
            model = model,
            provider = agent.provider,
            history = ArrayList(history),
        )
        state.manager = this
        mapLock.withLock { sessions[sessionId] = state }
        if (persist) persist(state)
        return state
    }

    private suspend fun persist(state: SessionState) {
        val dao = sessionDao ?: return
        val modelConfig = buildJsonObject {
            put("cwd", JsonPrimitive(state.cwd))
            state.agent.provider?.let { put("provider", JsonPrimitive(it)) }
            state.agent.baseUrl.takeIf { it.isNotEmpty() }?.let { put("base_url", JsonPrimitive(it)) }
            state.agent.apiMode?.let { put("api_mode", JsonPrimitive(it)) }
        }
        try {
            val existing = dao.getSession(state.sessionId)
            if (existing == null) {
                if (state.historySnapshot().isEmpty()) {
                    // Khaali editor probes ephemeral rehte hain; fork ki
                    // copied history persist hoti hai (neeche).
                    return
                }
                dao.insertSession(
                    SessionEntity(
                        id = state.sessionId,
                        source = "acp",
                        title = buildSessionTitle(null, firstUserPreview(state.historySnapshot(), ""), state.cwd),
                        parentSessionId = null,
                        startedAt = System.currentTimeMillis() / 1000.0,
                        metadataJson = AcpJsonRpc.json.encodeToString(JsonObject.serializer(), modelConfig),
                    )
                )
            } else {
                dao.updateMetadata(
                    state.sessionId,
                    AcpJsonRpc.json.encodeToString(JsonObject.serializer(), modelConfig),
                )
            }
        } catch (e: Exception) {
            // Persist fail = turn nahi rukta.
        }
    }

    private suspend fun persistCopiedMessages(
        state: SessionState,
        history: List<AcpEvents.AcpHistoryMessage>,
    ) {
        val dao = sessionDao ?: return
        try {
            // Fork row banao (history hai, isliye ephemeral rule nahi lagta).
            if (dao.getSession(state.sessionId) == null) {
                dao.insertSession(
                    SessionEntity(
                        id = state.sessionId,
                        source = "acp",
                        title = buildSessionTitle(null, firstUserPreview(history, ""), state.cwd),
                        parentSessionId = null,
                        startedAt = System.currentTimeMillis() / 1000.0,
                        metadataJson = "{}",
                    )
                )
            }
            val now = System.currentTimeMillis() / 1000.0
            for (message in history) {
                dao.insertMessage(
                    MessageEntity(
                        sessionId = state.sessionId,
                        role = message.role,
                        content = message.content,
                        toolCallId = message.toolCallId,
                        toolCalls = message.toolCalls.takeIf { it.isNotEmpty() }?.let { calls ->
                            AcpJsonRpc.json.encodeToString(
                                JsonArray.serializer(),
                                kotlinx.serialization.json.JsonArray(calls.map { call ->
                                    buildJsonObject {
                                        put("id", JsonPrimitive(call.id))
                                        put("name", JsonPrimitive(call.name))
                                        put("arguments", JsonPrimitive(call.arguments ?: ""))
                                    }
                                }),
                            )
                        },
                        toolName = message.toolName,
                        timestamp = now,
                        reasoning = message.reasoning,
                        metadataJson = message.metadataJson ?: "{}",
                    )
                )
            }
        } catch (e: Exception) {
            // Fork persist fail = fork nahi rukta.
        }
    }

    private suspend fun restore(sessionId: String): SessionState? {
        val dao = sessionDao ?: return null
        val row = try {
            dao.getSession(sessionId)
        } catch (e: Exception) {
            null
        } ?: return null
        if (row.source != "acp") return null
        // NOTE: native SessionDao me endedAt clear karne wala reopen nahi
        // hai (ACP scope se bahar ki file hai), isliye resumed row ka
        // purana endedAt rehta hai — load/resume phir bhi chalta hai.
        val meta = parseModelConfig(row.metadataJson)
        val cwd = meta["cwd"]?.toString() ?: "."
        val model = meta["model"]?.toString()
        val history = try {
            dao.getMessages(sessionId).map { entity ->
                AcpEvents.AcpHistoryMessage(
                    role = entity.role,
                    content = entity.content,
                    reasoning = entity.reasoning,
                    toolCalls = parseToolCallsJson(entity.toolCalls),
                    toolCallId = entity.toolCallId,
                    toolName = entity.toolName,
                    metadataJson = entity.metadataJson,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
        val agent = try {
            makeAgent(
                sessionId = sessionId,
                cwd = cwd,
                model = model,
                provider = meta["provider"]?.toString(),
                baseUrl = meta["base_url"]?.toString(),
                apiMode = meta["api_mode"]?.toString(),
            )
        } catch (e: Exception) {
            null
        } ?: return null
        return installState(
            sessionId, agent, cwd,
            model ?: agent.model,
            history, persist = false,
        )
    }

    private fun makeAgent(
        sessionId: String,
        cwd: String,
        model: String? = null,
        provider: String? = null,
        baseUrl: String? = null,
        apiMode: String? = null,
        enabledToolsets: List<String>? = null,
        disabledToolsets: List<String>? = null,
    ): AcpAgentHandle? {
        val factory = agentFactory ?: return null
        return factory.create(
            sessionId = sessionId,
            cwd = cwd,
            model = model,
            provider = provider,
            baseUrl = baseUrl,
            apiMode = apiMode,
            enabledToolsets = enabledToolsets,
            disabledToolsets = disabledToolsets,
        )
    }

    // ---- helpers -----------------------------------------------------------

    /** ACP cwd translate — Android par WSL nahi hai, isliye identity hai. */
    fun translateAcpCwd(cwd: String): String = cwd

    /** Cwd ko compare layak canonical roop me badlo. */
    fun normalizeCwdForCompare(cwd: String?): String {
        val expanded = cwd?.trim().takeIf { !it.isNullOrEmpty() } ?: "."
        return try {
            File(expanded).canonicalPath
        } catch (e: Exception) {
            File(expanded).absolutePath
        }
    }

    /** Session title — title, phir preview, phir cwd ka leaf, phir default. */
    fun buildSessionTitle(title: Any?, preview: Any?, cwd: String?): String {
        val leaf = File((cwd ?: "").trimEnd('/', '\\')).name
        return title?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
            ?: preview?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
            ?: leaf.ifEmpty { "New thread" }
    }

    private fun firstUserPreview(history: List<AcpEvents.AcpHistoryMessage>, default: String): String {
        for (message in history) {
            if (message.role == "user") {
                val text = message.content?.trim().orEmpty()
                if (text.isNotEmpty()) return text
            }
        }
        return default
    }

    private fun startedAtIso(startedAtSeconds: Double): String {
        val millis = (startedAtSeconds * 1000).toLong()
        return java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(millis))
    }

    private fun updatedAtSortKey(value: String?): Double {
        if (value.isNullOrBlank()) return Double.NEGATIVE_INFINITY
        return try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.parse(value)?.time?.div(1000.0) ?: Double.NEGATIVE_INFINITY
        } catch (e: Exception) {
            try {
                value.toDouble()
            } catch (e2: Exception) {
                Double.NEGATIVE_INFINITY
            }
        }
    }

    private fun parseModelConfig(raw: String?): Map<String, Any?> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val parsed = AcpJsonRpc.json.parseToJsonElement(raw)
            if (parsed is JsonObject) {
                parsed.entries.associate { (key, value) ->
                    key to (value.jsonPrimitive.contentOrNull ?: value.toString())
                }
            } else emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun parseToolCallsJson(raw: String?): List<AcpEvents.AcpToolCallRef> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val parsed = AcpJsonRpc.json.parseToJsonElement(raw)
            val array = parsed as? JsonArray ?: return emptyList()
            array.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val function = obj["function"] as? JsonObject
                val name = function?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                AcpEvents.AcpToolCallRef(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    name = name,
                    arguments = function?.get("arguments")?.jsonPrimitive?.contentOrNull
                        ?: obj["arguments"]?.jsonPrimitive?.contentOrNull,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun sessionInfo(
        sid: String,
        cwd: String,
        model: String?,
        historyLen: Int,
        title: String?,
        preview: String,
        updatedAt: String?,
    ): SessionInfo = SessionInfo(
        sessionId = sid,
        cwd = cwd,
        model = model,
        historyLen = historyLen,
        title = buildSessionTitle(title, preview, cwd),
        updatedAt = updatedAt,
    )
}
