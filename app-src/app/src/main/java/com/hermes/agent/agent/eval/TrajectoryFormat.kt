package com.hermes.agent.agent.eval

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Dev/eval auzaaron ki saajhi neev — PARITY_LIST §15.
 *
 * Asal roop: `batch_runner.py` + `mini_swe_runner.py` +
 * `agent/agent_runtime_helpers.py` ka `convert_to_trajectory_format`
 * aur `agent/trajectory.py`. Teeno jagah ek hi "Hermes trajectory
 * format" chalta hai: ShareGPT andaaz ke `{"from": ..., "value": ...}`
 * turn, jisme gpt ke tool calls `<tool_call>` XML me aur tool ke jawab
 * `<tool_response>` XML me bandhe hote hain.
 *
 * Android badlav:
 * - AIAgent ki jagah app ka apna `HermesAgent` hai; uske messages ko
 *   is format me badalne ka kaam yahi hota hai (seam ke us paar se
 *   `EvalMessage` aata hai — wiring `SessionDB` ki rows ko isme
 *   map karegi).
 * - JSON likhna Python ke `json.dumps(..., ensure_ascii=False)`
 *   jaisa rakha hai (", " aur ": " alagav, bina ASCII-escape ke),
 *   taaki bani hui JSONL files asal auzaaron se padhi ja saken.
 */

/** Ek tool call — asal OpenAI shape ka andar wala hissa. */
data class EvalToolCall(
    val id: String,
    val name: String,
    /** Arguments ka JSON string (asal `function.arguments`). */
    val arguments: String
)

/**
 * Ek sandesh — asal message dict ka Kotlin roop.
 * `role`: system / user / assistant / tool.
 */
data class EvalMessage(
    val role: String,
    val content: String? = null,
    val reasoning: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolCalls: List<EvalToolCall> = emptyList()
)

/** Trajectory ka ek turn — `{"from": ..., "value": ...}`. */
data class TrajectoryTurn(val from: String, val value: String) {

    fun toJson(): JsonObject = buildJsonObject {
        put("from", from)
        put("value", value)
    }

    companion object {
        /** Kharab turn par null (asal `_load_jsonl` kharab line chhod deta hai). */
        fun fromJson(obj: JsonObject): TrajectoryTurn? {
            val from = (obj["from"] as? JsonPrimitive)?.contentOrNull ?: return null
            val value = (obj["value"] as? JsonPrimitive)?.contentOrNull ?: return null
            return TrajectoryTurn(from, value)
        }
    }
}

/**
 * Python `json.dumps(..., ensure_ascii=False)` jaisa likhna:
 * vastuon me ", " / ": " alagav, string me sirf zaroori escape,
 * gair-ASCII akshar waise ke waise.
 */
fun pyJsonDumps(element: JsonElement): String {
    val sb = StringBuilder()
    writePyJson(element, sb)
    return sb.toString()
}

private fun writePyJson(element: JsonElement, sb: StringBuilder) {
    when (element) {
        is JsonNull -> sb.append("null")
        is JsonObject -> {
            sb.append('{')
            var first = true
            for ((key, value) in element) {
                if (!first) sb.append(", ")
                first = false
                writePyJsonString(key, sb)
                sb.append(": ")
                writePyJson(value, sb)
            }
            sb.append('}')
        }
        is JsonArray -> {
            sb.append('[')
            var first = true
            for (item in element) {
                if (!first) sb.append(", ")
                first = false
                writePyJson(item, sb)
            }
            sb.append(']')
        }
        is JsonPrimitive -> {
            if (element.isString) writePyJsonString(element.content, sb) else sb.append(element.content)
        }
    }
}

private fun writePyJsonString(value: String, sb: StringBuilder) {
    sb.append('"')
    for (c in value) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> {
                if (c < ' ') {
                    sb.append("\\u")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
    }
    sb.append('"')
}

/** Kharab JSON par null — asal ke `try: json.loads ... except` jaisa. */
fun parseJsonOrNull(text: String): JsonElement? = try {
    Json.parseToJsonElement(text)
} catch (e: Exception) {
    null
}

/**
 * Message history ko Hermes trajectory format me badalna.
 *
 * Asal: `convert_to_trajectory_format` (agent_runtime_helpers) —
 * pehle do turn hamesha system (tools wala ghoshna-patra) aur
 * human (user query) hote hain; `messages[0]` chhod diya jata hai
 * kyunki wohi query hai.
 */
object TrajectoryFormat {

    /**
     * Asal `_TRAJECTORY_SYSTEM_PROMPT` akshar-ba-akshar; `{tools}`
     * ki jagah tool definitions ka JSON aata hai.
     */
    const val SYSTEM_PROMPT_TEMPLATE: String =
        "You are a function calling AI model. You are provided with function signatures within <tools> </tools> XML tags. " +
            "You may call one or more functions to assist with the user query. If available tools are not relevant in assisting " +
            "with user query, just respond in natural conversational language. Don't make assumptions about what values to plug " +
            "into functions. After calling & executing the functions, you will be provided with function results within " +
            "<tool_response> </tool_response> XML tags. Here are the available tools:\n" +
            "<tools>\n{tools}\n</tools>\n" +
            "For each function call return a JSON object, with the following pydantic model json schema for each:\n" +
            "{'title': 'FunctionCall', 'type': 'object', 'properties': {'name': {'title': 'Name', 'type': 'string'}, " +
            "'arguments': {'title': 'Arguments', 'type': 'object'}}}, 'required': ['name', 'arguments']}\n" +
            "Each function call should be enclosed within <tool_call> </tool_call> XML tags.\n" +
            "Example:\n<tool_call>\n{'name': <function-name>,'arguments': <args-dict>}\n</tool_call>"

    fun systemPrompt(toolsJson: String): String = SYSTEM_PROMPT_TEMPLATE.replace("{tools}", toolsJson)

    /** Asal `convert_scratchpad_to_think` (agent/trajectory.py). */
    fun convertScratchpadToThink(content: String): String {
        if (!content.contains("<REASONING_SCRATCHPAD>")) return content
        return content
            .replace("<REASONING_SCRATCHPAD>", "<think>")
            .replace("</REASONING_SCRATCHPAD>", "</think>")
    }

    /** Asal `_trajectory_gpt_prefix` — native reasoning se `<think>` block. */
    fun gptPrefix(reasoning: String?): String =
        if (!reasoning.isNullOrBlank()) "<think>\n$reasoning\n</think>\n" else ""

    /** Asal `_with_think_block` — har gpt turn me `<think>` block zaroor. */
    fun withThinkBlock(content: String): String =
        if (content.contains("<think>")) content else "<think>\n</think>\n" + content

    /**
     * Poora badlav. `messages[0]` user query mana jata hai aur
     * chhod diya jata hai (asal waisa hi karta hai).
     */
    fun convert(messages: List<EvalMessage>, userQuery: String, toolsJson: String): List<TrajectoryTurn> {
        val trajectory = mutableListOf(
            TrajectoryTurn("system", systemPrompt(toolsJson)),
            TrajectoryTurn("human", userQuery)
        )
        var i = 1
        while (i < messages.size) {
            val msg = messages[i]
            when (msg.role) {
                "assistant" -> {
                    if (msg.toolCalls.isNotEmpty()) {
                        trajectory.add(TrajectoryTurn("gpt", toolCallTurn(msg)))
                        // Iske turant baad wale tool messages ek hi tool turn me.
                        val responses = mutableListOf<String>()
                        var j = i + 1
                        while (j < messages.size && messages[j].role == "tool") {
                            responses.add(toolResponseBlock(msg, messages[j], responses.size))
                            j++
                        }
                        if (responses.isNotEmpty()) {
                            trajectory.add(TrajectoryTurn("tool", responses.joinToString("\n")))
                            i = j - 1
                        }
                    } else {
                        val content = gptPrefix(msg.reasoning) +
                            convertScratchpadToThink(msg.content ?: "")
                        trajectory.add(TrajectoryTurn("gpt", withThinkBlock(content).trim()))
                    }
                }
                "user" -> trajectory.add(TrajectoryTurn("human", msg.content ?: ""))
            }
            i++
        }
        return trajectory
    }

    /** Asal `_trajectory_tool_call_turn`. */
    fun toolCallTurn(msg: EvalMessage): String {
        val sb = StringBuilder()
        sb.append(gptPrefix(msg.reasoning))
        val content = msg.content
        if (!content.isNullOrBlank()) {
            sb.append(convertScratchpadToThink(content))
            sb.append('\n')
        }
        for (call in msg.toolCalls) {
            val arguments = parseJsonOrNull(call.arguments) ?: buildJsonObject { }
            val callJson = buildJsonObject {
                put("name", call.name)
                put("arguments", arguments)
            }
            sb.append("<tool_call>\n")
            sb.append(pyJsonDumps(callJson))
            sb.append("\n</tool_call>\n")
        }
        return withThinkBlock(sb.toString()).trimEnd()
    }

    /** Asal `_trajectory_tool_responses` ka ek block. */
    fun toolResponseBlock(assistantMsg: EvalMessage, toolMsg: EvalMessage, toolIndex: Int): String {
        var contentElement: JsonElement = JsonPrimitive(toolMsg.content ?: "")
        val raw = toolMsg.content?.trim()
        if (raw != null && (raw.startsWith("{") || raw.startsWith("["))) {
            contentElement = parseJsonOrNull(raw) ?: JsonPrimitive(toolMsg.content ?: "")
        }
        val toolName = assistantMsg.toolCalls.getOrNull(toolIndex)?.name ?: "unknown"
        val payload = buildJsonObject {
            put("tool_call_id", toolMsg.toolCallId ?: "")
            put("name", toolName)
            put("content", contentElement)
        }
        return "<tool_response>\n${pyJsonDumps(payload)}\n</tool_response>"
    }
}

/**
 * Trajectory ke aankde — asal `batch_runner.py` ke
 * `_extract_tool_stats` / `_extract_reasoning_stats` /
 * `_tool_call_succeeded` ka port. Batch runner aur eval scoring
 * dono yahi istemal karte hain.
 */
object TrajectoryStats {

    /** Ek tool ki ginati (asal `DEFAULT_TOOL_STATS` wala dhancha). */
    data class ToolStat(var count: Int = 0, var success: Int = 0, var failure: Int = 0)

    /** Reasoning ke aankde (asal `_extract_reasoning_stats`). */
    data class ReasoningStats(
        val totalAssistantTurns: Int,
        val turnsWithReasoning: Int,
        val turnsWithoutReasoning: Int,
        val hasAnyReasoning: Boolean
    )

    /**
     * Asal `_tool_call_succeeded`: JSON jawab me non-null `error`
     * ya `success: false` ho toh nakami; gair-JSON jawab sirf tab
     * nakam jab khaali ho ya "Error:" se shuru ho. Exit code nakami
     * nahi hoti (model khud sudhar leta hai).
     */
    fun toolCallSucceeded(content: String?): Boolean {
        val parsed = if (content == null) null else parseJsonOrNull(content)
        if (parsed == null) {
            return !content.isNullOrEmpty() &&
                !content.trim().lowercase().startsWith("error:")
        }
        if (parsed !is JsonObject) return true
        val error = parsed["error"]
        if (error != null && error !is JsonNull) return false
        val inner = parsed["content"]
        if (inner is JsonObject) {
            val innerError = inner["error"]
            if (innerError != null && innerError !is JsonNull) return false
        }
        val success = parsed["success"]
        return !(success is JsonPrimitive && !success.isString && success.content == "false")
    }

    /** Asal `_extract_tool_stats` — call ginati + safalta/nakami. */
    fun extractToolStats(messages: List<EvalMessage>): Map<String, ToolStat> {
        val stats = LinkedHashMap<String, ToolStat>()
        val callNames = HashMap<String, String>()
        for (msg in messages) {
            when (msg.role) {
                "assistant" -> {
                    for (call in msg.toolCalls) {
                        stats.getOrPut(call.name) { ToolStat() }.count++
                        callNames[call.id] = call.name
                    }
                }
                "tool" -> {
                    val name = callNames[msg.toolCallId ?: ""] ?: continue
                    val stat = stats.getOrPut(name) { ToolStat() }
                    if (toolCallSucceeded(msg.content)) stat.success++ else stat.failure++
                }
            }
        }
        return stats
    }

    /** Asal `_turn_has_reasoning`. */
    fun turnHasReasoning(msg: EvalMessage): Boolean {
        if ((msg.content ?: "").contains("<REASONING_SCRATCHPAD>")) return true
        val reasoning = msg.reasoning ?: return false
        return reasoning.isNotBlank()
    }

    /** Asal `_extract_reasoning_stats`. */
    fun extractReasoningStats(messages: List<EvalMessage>): ReasoningStats {
        val assistantTurns = messages.filter { it.role == "assistant" }
        val withReasoning = assistantTurns.count { turnHasReasoning(it) }
        return ReasoningStats(
            totalAssistantTurns = assistantTurns.size,
            turnsWithReasoning = withReasoning,
            turnsWithoutReasoning = assistantTurns.size - withReasoning,
            hasAnyReasoning = withReasoning > 0
        )
    }

    /** Asal `_merge_tool_stats`. */
    fun mergeToolStats(total: MutableMap<String, ToolStat>, add: Map<String, ToolStat>) {
        for ((name, stat) in add) {
            val agg = total.getOrPut(name) { ToolStat() }
            agg.count += stat.count
            agg.success += stat.success
            agg.failure += stat.failure
        }
    }

    /**
     * Asal `_normalize_tool_stats`: jaane hue saare tools zero ke
     * saath (ek saajha schema), phir asal aankde; anjaan tool bhi
     * jud jata hai. `knownTools` khaali ho toh bina badlav ke.
     */
    fun normalizeToolStats(stats: Map<String, ToolStat>, knownTools: Collection<String>): Map<String, ToolStat> {
        if (knownTools.isEmpty()) return stats
        val normalized = LinkedHashMap<String, ToolStat>()
        for (tool in knownTools) {
            val s = stats[tool]
            normalized[tool] = if (s != null) ToolStat(s.count, s.success, s.failure) else ToolStat()
        }
        for ((tool, s) in stats) {
            if (tool !in normalized) normalized[tool] = ToolStat(s.count, s.success, s.failure)
        }
        return normalized
    }

    /** Asal `_normalize_tool_error_counts`. */
    fun normalizeToolErrorCounts(errorCounts: Map<String, Int>, knownTools: Collection<String>): Map<String, Int> {
        if (knownTools.isEmpty()) return errorCounts
        val normalized = LinkedHashMap<String, Int>()
        for (tool in knownTools) normalized[tool] = errorCounts[tool] ?: 0
        for ((tool, count) in errorCounts) {
            if (tool !in normalized) normalized[tool] = count
        }
        return normalized
    }

    /**
     * Asal `_entry_prompt_text`: entry se manavi prompt nikalo —
     * seedha `prompt`, ya conversations/messages ki pehli
     * user/human baari.
     */
    fun entryPromptText(entry: JsonObject): String {
        val prompt = (entry["prompt"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (!prompt.isNullOrEmpty()) return prompt
        for (key in listOf("conversations", "messages")) {
            val turns = entry[key] as? JsonArray ?: continue
            for (turn in turns) {
                val obj = turn as? JsonObject ?: continue
                val role = ((obj["role"] as? JsonPrimitive)?.contentOrNull)
                    ?: ((obj["from"] as? JsonPrimitive)?.contentOrNull)
                if (role == "user" || role == "human") {
                    val text = ((obj["content"] as? JsonPrimitive)?.contentOrNull)
                        ?: ((obj["value"] as? JsonPrimitive)?.contentOrNull)
                    if (!text.isNullOrBlank()) return text.trim()
                }
            }
        }
        return ""
    }
}
