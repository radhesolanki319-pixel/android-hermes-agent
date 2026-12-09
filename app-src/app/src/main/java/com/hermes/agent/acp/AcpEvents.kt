package com.hermes.agent.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.ArrayDeque
import java.util.UUID

/**
 * ACP turn events — asal `events.py` ka port.
 *
 * Native agent ke paas per-tool progress callback nahi hai (sirf
 * TurnStreamEvent: TextDelta / ToolCalls / TurnFinished), isliye yeh
 * hissa do kaam karta hai:
 * 1. Stream se tool-call lifecycle nikaalna (ToolCalls par start,
 *    TurnFinished par history se complete).
 * 2. Assistant message ids baantna — ek turn ke tukde ek bubble me
 *    judte hain, agla turn naya id leta hai.
 */
object AcpEvents {

    /** ACP plan status — sirf pending/in_progress/completed chalte hain. */
    private val planStatus = mapOf(
        "pending" to "pending",
        "in_progress" to "in_progress",
        "completed" to "completed",
        "cancelled" to "completed",
    )

    /**
     * Hermes todo tool ka natija → ACP plan update. Zed isse apna task
     * panel dikhata hai. Galat shape par null (koi update nahi).
     */
    fun buildPlanUpdateFromTodoResult(result: Any?): JsonObject? {
        if (result !is String || result.isBlank()) return null
        val data = AcpTools.jsonLoadsMaybe(result)
        if (data !is JsonObject) return null
        val todos = data["todos"] as? JsonArray ?: return null
        val entries = ArrayList<Triple<String, String, String>>()
        for (item in todos) {
            if (item !is JsonObject) continue
            var content = (item["content"]?.jsonPrimitive?.contentOrNull
                ?: item["id"]?.jsonPrimitive?.contentOrNull ?: "").trim()
            if (content.isEmpty()) continue
            val rawStatus = (item["status"]?.jsonPrimitive?.contentOrNull ?: "pending").trim()
            if (rawStatus == "cancelled") content = "[cancelled] $content"
            entries += Triple(content, "medium", planStatus[rawStatus] ?: "pending")
        }
        return AcpUpdates.planUpdate(entries)
    }

    /**
     * Assistant message ids — asal AssistantMessageIdAllocator.
     * Ek turn ke saare chunks ek id share karte hain; close() par agla
     * chunk naya id leta hai. UUID4 isliye, taaki kabhi takraav na ho.
     */
    class AssistantMessageIdAllocator {
        private var active: String? = null
        private var last: String? = null

        /** Chal raha id, na ho toh naya banao. */
        fun current(): String {
            if (active == null) {
                active = UUID.randomUUID().toString()
                last = active
            }
            return active!!
        }

        /** Aakhri baanta id (khula ya band). */
        fun last(): String? = last

        /** Message khatm — agla chunk naya id lega. */
        fun close() {
            active = null
        }
    }

    /** Ek khule tool call ka meta (start par rakha, complete par nikala). */
    data class ToolCallMeta(
        val args: Map<String, Any?>,
        val snapshot: Any? = null,
    )

    /**
     * Khule tool calls ka FIFO — har tool naam ki apni kataar, taaki
     * parallel same-name calls sahi ACP call se band hon.
     * Asal `tool_call_ids` + `tool_call_meta` ka ek roop.
     */
    class ToolCallTracker {
        private val queues = LinkedHashMap<String, ArrayDeque<String>>()
        private val meta = LinkedHashMap<String, ToolCallMeta>()

        /** Naya call kholo (id banao, kataar me daalo, meta rakho). */
        fun open(toolName: String, args: Map<String, Any?>, snapshot: Any? = null): String {
            val id = AcpTools.makeToolCallId()
            val queue = queues.getOrPut(toolName) { ArrayDeque() }
            queue.addLast(id)
            meta[id] = ToolCallMeta(args, snapshot)
            return id
        }

        /** Sabse purana khula call band karo; (id, meta) ya null. */
        fun closeOldest(toolName: String): Pair<String, ToolCallMeta?>? {
            val queue = queues[toolName] ?: return null
            if (queue.isEmpty()) return null
            val id = queue.removeFirst()
            if (queue.isEmpty()) queues.remove(toolName)
            return id to meta.remove(id)
        }

        /** Sab khule calls ki list (naam, ids) — flush ke liye. */
        fun openCalls(): List<Pair<String, List<String>>> {
            return queues.entries.filter { it.value.isNotEmpty() }
                .map { it.key to it.value.toList() }
        }

        /** Ek id ka meta hatao (flush ke baad). */
        fun dropMeta(toolCallId: String) {
            meta.remove(toolCallId)
        }

        /** Ek id ko queue + meta dono se hatao (flush ke liye). */
        fun drop(toolCallId: String) {
            for ((name, queue) in queues.toList()) {
                if (queue.remove(toolCallId) && queue.isEmpty()) queues.remove(name)
            }
            meta.remove(toolCallId)
        }

        /** Koi khula call hai ya nahi. */
        fun hasOpen(): Boolean = queues.values.any { it.isNotEmpty() }
    }

    /**
     * Turn ke aakhir me khule reh gaye calls band karo — asal
     * `flush_open_tool_calls`. Scope/guardrail/permission se ruka tool
     * kabhi `tool.completed` nahi bhejta; bina iske uska bubble hamesha
     * ghoomta rehta. Band kiye gaye calls ki ginati milti hai.
     */
    fun flushOpenToolCalls(
        tracker: ToolCallTracker,
        send: (JsonObject) -> Unit,
    ): Int {
        var flushed = 0
        for ((name, ids) in tracker.openCalls()) {
            for (id in ids) {
                tracker.drop(id)
                send(AcpTools.buildToolAbandoned(id, name))
                flushed++
            }
        }
        return flushed
    }

    /**
     * History replay — asal `_history_replay_updates`: user/assistant text
     * (compaction _meta ke saath), assistant thoughts, aur tool-call
     * start/complete jode (todo ke natije par plan bhi).
     * History rows: role, content, reasoning, toolCalls JSON, toolCallId, toolName.
     */
    fun historyReplayUpdates(
        history: List<AcpHistoryMessage>,
    ): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        val activeToolCalls = LinkedHashMap<String, Pair<String, Map<String, Any?>>>()
        for (message in history) {
            when (message.role) {
                "user" -> {
                    val text = flattenHistoryText(message.content)
                    if (text.isNotEmpty()) {
                        out += AcpUpdates.userMessageChunk(text, historySummaryMeta(message))
                    }
                }
                "assistant" -> {
                    val thought = message.reasoning?.trim().orEmpty()
                    if (thought.isNotEmpty()) out += AcpUpdates.agentThoughtChunk(thought)
                    val text = flattenHistoryText(message.content)
                    if (text.isNotEmpty()) {
                        out += AcpUpdates.agentMessageChunk(text, meta = historySummaryMeta(message))
                    }
                    for (call in message.toolCalls) {
                        val id = call.id.trim()
                        if (id.isEmpty()) continue
                        val args = AcpTools.coerceToolArgs(call.arguments)
                        activeToolCalls[id] = call.name to args
                        out += AcpTools.buildToolStart(id, call.name, args)
                    }
                }
                "tool" -> {
                    val id = message.toolCallId?.trim().orEmpty()
                    var toolName = message.toolName?.trim().orEmpty()
                    var functionArgs: Map<String, Any?>? = null
                    if (id in activeToolCalls) {
                        val (name, args) = activeToolCalls.remove(id)!!
                        toolName = name
                        functionArgs = args
                    }
                    if (id.isEmpty() || toolName.isEmpty()) continue
                    out += AcpTools.buildToolComplete(id, toolName, result = message.content, functionArgs = functionArgs)
                    if (toolName == "todo") {
                        val plan = buildPlanUpdateFromTodoResult(message.content)
                        if (plan != null) out += plan
                    }
                }
                else -> {
                    // system ya anjaan role — replay nahi hota.
                }
            }
        }
        return out
    }

    /** Ek history message — SessionDB row ka ACP replay roop. */
    data class AcpHistoryMessage(
        val role: String,
        val content: String?,
        val reasoning: String? = null,
        val toolCalls: List<AcpToolCallRef> = emptyList(),
        val toolCallId: String? = null,
        val toolName: String? = null,
        val metadataJson: String? = null,
    )

    /** History me darj tool call (id/naam/arguments JSON string). */
    data class AcpToolCallRef(
        val id: String,
        val name: String,
        val arguments: String?,
    )

    /** Persisted content/reasoning → ek stripped string. */
    fun flattenHistoryText(value: Any?): String {
        if (value is String) return value.trim()
        if (value is JsonArray) {
            val parts = ArrayList<String>()
            for (item in value) {
                if (item is JsonObject) {
                    val text = item["text"]?.jsonPrimitive?.contentOrNull
                    if (text != null) {
                        parts += text
                    } else if (item["type"]?.jsonPrimitive?.contentOrNull == "text") {
                        val content = item["content"]?.jsonPrimitive?.contentOrNull
                        if (content != null) parts += content
                    }
                } else if (item is JsonPrimitive) {
                    item.contentOrNull?.let { parts += it }
                }
            }
            return parts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n").trim()
        }
        return ""
    }

    /**
     * Replay kiye gaye compaction summary ka _meta — asal
     * `_history_summary_meta`: standalone summary collapse ho sakta hai,
     * merged summary me asal content bhi hai. Native me classification
     * metadataJson ke flag se hota hai (compressor ka marker).
     */
    fun historySummaryMeta(message: AcpHistoryMessage): JsonObject? {
        val text = flattenHistoryText(message.content)
        if (text.isEmpty()) return null
        val metaText = message.metadataJson.orEmpty()
        val flagged = metaText.contains("compaction") || metaText.contains("compressed_summary")
        if (!flagged) return null
        val kind = if (text.length < 400) "standalone" else "merged"
        return if (kind == "standalone") {
            hermesMeta(buildJsonObject { put("compactionSummary", JsonPrimitive(true)) })
        } else {
            hermesMeta(buildJsonObject { put("containsCompactionSummary", JsonPrimitive(true)) })
        }
    }
}
