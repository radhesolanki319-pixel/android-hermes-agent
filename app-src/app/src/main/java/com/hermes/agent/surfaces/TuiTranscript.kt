package com.hermes.agent.surfaces

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Terminal UI ka rendering-se-alag dil — PARITY_LIST §11
 * (Terminal UI `ui-tui/`).
 *
 * Asal `ui-tui` ek Ink/TypeScript app hai: woh tui_gateway se
 * JSON-RPC par baat karti hai aur aaye hue events ko transcript
 * (user/assistant/tool entries), streaming buffer, status bar
 * (session, model, usage) aur pending approval ki halat me
 * badal kar screen banati hai (`ui-tui/src/gatewayClient.ts`,
 * `ui-tui/src/domain/messages.ts`, `usage.ts`).
 *
 * Android roop me screen app ki apni activities hain; yaha woh
 * event->halat wali mashin hai jo asal TUI ke dil me hai —
 * koi bhi Android screen (ya jaanch) is halat ko padh kar apna
 * chehra bana sakti hai. Yeh reducer [TuiGatewayDispatcher] ke
 * event frames ko kha kar wahi kaam karta hai jo Ink wala
 * graahak karta tha.
 */

enum class TranscriptEntryState { OPEN, SEALED, RUNNING, DONE, ERROR }

data class TranscriptEntry(
    val id: Long,
    val role: String,
    val text: String = "",
    val reasoning: String = "",
    val toolName: String? = null,
    val state: TranscriptEntryState = TranscriptEntryState.SEALED
)

data class TuiUsageTotals(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val apiCalls: Long = 0
)

data class TuiTranscriptState(
    val sessionId: String? = null,
    val title: String? = null,
    val modelLabel: String? = null,
    val busy: Boolean = false,
    val entries: List<TranscriptEntry> = emptyList(),
    val usage: TuiUsageTotals = TuiUsageTotals(),
    val notices: List<String> = emptyList(),
    val lastError: String? = null,
    val pendingServerRequest: JsonObject? = null,
    val serverInfo: JsonObject? = null
)

/**
 * Event frames kha kar transcript halat banane wala reducer.
 * Ek baithak (session) ke liye ek reducer; doosre session ke
 * events (jinka session_id alag ho) nazarandaaz hote hain —
 * asal TUI bhi ek samay par ek session dikhati hai.
 */
class TuiTranscriptReducer(initialSessionId: String? = null) {
    private var sessionId: String? = initialSessionId
    private var title: String? = null
    private var modelLabel: String? = null
    private var busy = false
    private val entries = mutableListOf<TranscriptEntry>()
    private var openAssistantId: Long? = null
    private var usage = TuiUsageTotals()
    private val notices = mutableListOf<String>()
    private var lastError: String? = null
    private var pendingServerRequest: JsonObject? = null
    private var serverInfo: JsonObject? = null
    private var nextId = 1L

    fun bindSession(id: String) {
        sessionId = id
    }

    /** User ka bheja text — graahak khud entry jodta hai. */
    fun userEcho(text: String) {
        entries.add(TranscriptEntry(id = nextId++, role = "user", text = text))
    }

    /** Ek poora frame (event ya server-request) khilao. */
    fun applyFrame(frame: JsonObject) {
        val method = frame.str("method")
        val id = frame["id"]
        if (method == "event") {
            val params = frame["params"] as? JsonObject ?: return
            val type = params.str("type") ?: return
            val sid = params.str("session_id")
            applyEvent(type, sid, params["payload"] as? JsonObject)
            return
        }
        if (method != null && id != null) {
            // Server -> client request (masalan approval).
            pendingServerRequest = frame
        }
    }

    /** Server-request ka jawab mil gaya — pending saaf. */
    fun serverRequestAnswered() {
        pendingServerRequest = null
    }

    fun applyEvent(type: String, eventSessionId: String?, payload: JsonObject?) {
        if (eventSessionId != null && sessionId == null) sessionId = eventSessionId
        if (eventSessionId != null && sessionId != null && eventSessionId != sessionId) return
        when (type) {
            TuiEventNames.GATEWAY_READY -> {
                serverInfo = payload
                payload?.str("skin")?.let { /* skin naam sirf jaankari hai */ }
            }
            TuiEventNames.SESSION_INFO -> {
                payload?.str("title")?.let { title = it }
                payload?.str("model")?.let { modelLabel = it }
                payload?.str("session_id")?.let { sessionId = it }
            }
            TuiEventNames.SESSION_TITLE -> {
                payload?.str("title")?.let { title = it }
            }
            TuiEventNames.SESSION_USAGE -> {
                payload?.let { usage = usageFrom(it) }
            }
            TuiEventNames.MESSAGE_START -> {
                busy = true
                openAssistant()
            }
            TuiEventNames.MESSAGE_DELTA, TuiEventNames.THINKING_DELTA -> {
                appendDelta(payload?.str("text") ?: payload?.str("delta") ?: payload?.str("rendered") ?: "")
            }
            TuiEventNames.REASONING_DELTA -> {
                appendReasoning(payload?.str("text") ?: payload?.str("delta") ?: "")
            }
            TuiEventNames.REASONING_AVAILABLE -> {
                appendReasoning(payload?.str("text") ?: payload?.str("delta") ?: "")
            }
            TuiEventNames.MESSAGE_INTERIM -> {
                sealOpenAssistant()
                openAssistant()
            }
            TuiEventNames.MESSAGE_COMPLETE -> {
                payload?.str("text")?.let { finalText ->
                    val open = openAssistantId
                    if (open != null && finalText.isNotEmpty()) {
                        replaceEntryText(open, finalText)
                    }
                }
                (payload?.get("usage") as? JsonObject)?.let { usage = usageFrom(it) }
                sealOpenAssistant()
                busy = false
            }
            TuiEventNames.TOOL_START -> {
                val name = payload?.str("name") ?: payload?.str("tool_name") ?: "tool"
                entries.add(
                    TranscriptEntry(
                        id = nextId++, role = "tool", toolName = name,
                        text = payload?.str("args_preview") ?: payload?.str("args") ?: "",
                        state = TranscriptEntryState.RUNNING
                    )
                )
            }
            TuiEventNames.TOOL_COMPLETE -> {
                val name = payload?.str("name") ?: payload?.str("tool_name")
                val idx = entries.indexOfLast {
                    it.role == "tool" && it.state == TranscriptEntryState.RUNNING &&
                        (name == null || it.toolName == name)
                }
                if (idx >= 0) {
                    val failed = payload?.bool("is_error") == true || payload?.bool("error") == true
                    entries[idx] = entries[idx].copy(
                        text = payload?.str("output") ?: payload?.str("result") ?: entries[idx].text,
                        state = if (failed) TranscriptEntryState.ERROR else TranscriptEntryState.DONE
                    )
                }
            }
            TuiEventNames.STATUS_UPDATE -> {
                payload?.bool("busy")?.let { busy = it }
                payload?.str("model")?.let { modelLabel = it }
            }
            TuiEventNames.NOTICE -> {
                (payload?.str("text") ?: payload?.str("message"))?.let { notices.add(it) }
            }
            TuiEventNames.ERROR -> {
                lastError = payload?.str("error") ?: payload?.str("message") ?: "error"
                sealOpenAssistant()
                busy = false
            }
        }
    }

    fun snapshot(): TuiTranscriptState = TuiTranscriptState(
        sessionId = sessionId,
        title = title,
        modelLabel = modelLabel,
        busy = busy,
        entries = entries.toList(),
        usage = usage,
        notices = notices.toList(),
        lastError = lastError,
        pendingServerRequest = pendingServerRequest,
        serverInfo = serverInfo
    )

    private fun openAssistant() {
        if (openAssistantId != null) sealOpenAssistant()
        val id = nextId++
        entries.add(TranscriptEntry(id = id, role = "assistant", state = TranscriptEntryState.OPEN))
        openAssistantId = id
    }

    private fun sealOpenAssistant() {
        val open = openAssistantId ?: return
        val idx = entries.indexOfFirst { it.id == open }
        if (idx >= 0 && entries[idx].state == TranscriptEntryState.OPEN) {
            entries[idx] = entries[idx].copy(state = TranscriptEntryState.SEALED)
        }
        openAssistantId = null
    }

    private fun appendDelta(text: String) {
        if (text.isEmpty()) return
        val open = openAssistantId ?: run {
            openAssistant()
            openAssistantId!!
        }
        val idx = entries.indexOfFirst { it.id == open }
        if (idx >= 0) entries[idx] = entries[idx].copy(text = entries[idx].text + text)
    }

    private fun appendReasoning(text: String) {
        if (text.isEmpty()) return
        val open = openAssistantId ?: run {
            openAssistant()
            openAssistantId!!
        }
        val idx = entries.indexOfFirst { it.id == open }
        if (idx >= 0) entries[idx] = entries[idx].copy(reasoning = entries[idx].reasoning + text)
    }

    private fun replaceEntryText(id: Long, text: String) {
        val idx = entries.indexOfFirst { it.id == id }
        if (idx >= 0) entries[idx] = entries[idx].copy(text = text)
    }

    private fun usageFrom(obj: JsonObject): TuiUsageTotals = TuiUsageTotals(
        inputTokens = obj.long("input_tokens") ?: usage.inputTokens,
        outputTokens = obj.long("output_tokens") ?: usage.outputTokens,
        cacheReadTokens = obj.long("cache_read_tokens") ?: usage.cacheReadTokens,
        reasoningTokens = obj.long("reasoning_tokens") ?: usage.reasoningTokens,
        apiCalls = obj.long("api_calls") ?: usage.apiCalls
    )

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
}
