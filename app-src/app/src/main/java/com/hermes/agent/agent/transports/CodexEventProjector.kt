package com.hermes.agent.agent.transports

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Python ke json.dumps jaisa lekhan (ensure_ascii=False): kuljiyon ka kram
 * ya toh asal jaisa (sortKeys=false) ya kulji-kram se (sortKeys=true, asal
 * _format_tool_args ki tarah). Tool ke arguments aur projected payloads ki
 * taar-shakal asal Hermes se milti rahe, isliye yeh chhota lekhak yaha hai.
 */
internal fun pyDumps(element: JsonElement, sortKeys: Boolean = false): String {
    val sb = StringBuilder()
    writePy(sb, element, sortKeys)
    return sb.toString()
}

private fun writePy(sb: StringBuilder, element: JsonElement, sortKeys: Boolean) {
    when (element) {
        is JsonNull -> sb.append("null")
        is JsonPrimitive -> {
            if (element.isString) writePyString(sb, element.content) else sb.append(element.content)
        }
        is JsonArray -> {
            sb.append('[')
            element.forEachIndexed { i, item ->
                if (i > 0) sb.append(", ")
                writePy(sb, item, sortKeys)
            }
            sb.append(']')
        }
        is JsonObject -> {
            sb.append('{')
            val entries = if (sortKeys) element.entries.sortedBy { it.key } else element.entries.toList()
            entries.forEachIndexed { i, (key, value) ->
                if (i > 0) sb.append(", ")
                writePyString(sb, key)
                sb.append(": ")
                writePy(sb, value, sortKeys)
            }
            sb.append('}')
        }
    }
}

private fun writePyString(sb: StringBuilder, value: String) {
    sb.append('"')
    for (c in value) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '' -> sb.append("\\f")
            else -> {
                if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
    }
    sb.append('"')
}

/** Ek projected item ka natija; khaali messages = upekshit (jaise streaming delta). */
data class ProjectionResult(
    val messages: List<JsonObject> = emptyList(),
    val isToolIteration: Boolean = false,
    /** agentMessage pura hone par set hota hai. */
    val finalText: String? = null,
)

/**
 * Codex app-server ke item notifications ko OpenAI-aakar ke messages me
 * badalne wala — asal agent/transports/codex_event_projector.py ka wafadar
 * port. userMessage se user; agentMessage se assistant; reasoning agle
 * assistant par chipka hua; commandExecution / fileChange / mcpToolCall /
 * dynamicToolCall / webSearch se assistant tool_call + tool result; baaki
 * sab se ek opaque assistant note. Har item se zyada se zyada ek assistant +
 * ek tool entry (message-alternation ka niyam). isToolIteration har pure
 * tool-aakar item par ek baar badhta hai.
 */
class CodexEventProjector {

    private val pendingReasoning = mutableListOf<String>()

    /** Ek notification project karo; sirf item/completed hi messages banata hai (deltas sirf display ke liye hain). */
    fun project(notification: JsonObject): ProjectionResult {
        if (notification.stringField("method") != "item/completed") return ProjectionResult()
        val item = (notification["params"] as? JsonObject)?.get("item") as? JsonObject ?: JsonObject(emptyMap())
        val itemType = item.stringField("type") ?: ""
        val itemId = item.stringField("id") ?: ""
        return when (itemType) {
            "agentMessage" -> projectAgentMessage(item)
            "reasoning" -> {
                pendingReasoning.addAll(item.stringList("summary"))
                pendingReasoning.addAll(item.stringList("content"))
                ProjectionResult()
            }
            "userMessage" -> projectUserMessage(item)
            "commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "webSearch" ->
                projectToolItem(item, itemId, itemType)
            else -> projectOpaque(item, itemType)
        }
    }

    private fun assistantMessage(content: String?, extra: JsonObject): JsonObject {
        val reasoning = if (pendingReasoning.isNotEmpty()) {
            val joined = pendingReasoning.joinToString("\n")
            pendingReasoning.clear()
            joined
        } else {
            null
        }
        return buildJsonObject {
            put("role", "assistant")
            if (content == null) put("content", JsonNull) else put("content", content)
            for ((k, v) in extra) put(k, v)
            if (reasoning != null) put("reasoning", reasoning)
        }
    }

    private fun projectAgentMessage(item: JsonObject): ProjectionResult {
        val text = item.stringField("text") ?: ""
        return ProjectionResult(messages = listOf(assistantMessage(text, JsonObject(emptyMap()))), finalText = text)
    }

    private fun projectUserMessage(item: JsonObject): ProjectionResult {
        // userMessage content UserInput variants ki list hai; text tukde
        // samey par rakho, baaki chod do (Hermes ke messages sirf text rakhte hain).
        val parts = mutableListOf<String>()
        val content = item["content"] as? JsonArray ?: JsonArray(emptyList())
        for (fragment in content) {
            if (fragment !is JsonObject) continue
            val type = fragment.stringField("type")
            val text = fragment["text"]
            if (type == "text" || text != null) {
                parts.add(
                    when (text) {
                        is JsonPrimitive -> text.contentOrNull ?: ""
                        null -> ""
                        else -> pyDumps(text)
                    },
                )
            }
        }
        return ProjectionResult(
            messages = listOf(
                buildJsonObject {
                    put("role", "user")
                    put("content", parts.joinToString("\n"))
                },
            ),
        )
    }

    private data class ToolSpec(val idType: String, val name: String, val args: JsonObject, val content: String)

    private fun projectToolItem(item: JsonObject, itemId: String, itemType: String): ProjectionResult {
        val spec = when (itemType) {
            "commandExecution" -> commandSpec(item)
            "fileChange" -> fileChangeSpec(item)
            "mcpToolCall" -> mcpToolCallSpec(item)
            "dynamicToolCall" -> dynamicToolCallSpec(item)
            else -> webSearchSpec(item)
        }
        val callId = deterministicCallId(spec.idType, itemId)
        val assistant = assistantMessage(
            null,
            buildJsonObject {
                put(
                    "tool_calls",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("id", callId)
                                put("type", "function")
                                put(
                                    "function",
                                    buildJsonObject {
                                        put("name", spec.name)
                                        put("arguments", pyDumps(spec.args, sortKeys = true))
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
        val tool = buildJsonObject {
            put("role", "tool")
            put("tool_call_id", callId)
            put("content", spec.content)
        }
        return ProjectionResult(messages = listOf(assistant, tool), isToolIteration = true)
    }

    private fun commandSpec(item: JsonObject): ToolSpec {
        val args = buildJsonObject {
            put("command", item.stringField("command") ?: "")
            put("cwd", item.stringField("cwd") ?: "")
        }
        var output = item.stringField("aggregatedOutput") ?: ""
        val exitCode = item["exitCode"]
        if (exitCode != null && exitCode !is JsonNull) {
            // Executor ki sthiti surakshit rakho taaki safal marker-jaisi
            // output galti se interrupt na samjhi jaye.
            output = pyDumps(
                buildJsonObject {
                    put("exit_code", exitCode)
                    put("output", output)
                },
            )
        }
        return ToolSpec("exec", "exec_command", args, output)
    }

    private fun fileChangeSpec(item: JsonObject): ToolSpec {
        // Har file ka badlav-kism hi — pure file contents bahut bade ho sakte hain.
        val changes = buildJsonArray {
            val raw = item["changes"] as? JsonArray ?: JsonArray(emptyList())
            for (change in raw) {
                if (change !is JsonObject) continue
                val kind = (change["kind"] as? JsonObject)?.stringField("type") ?: "update"
                add(
                    buildJsonObject {
                        put("kind", kind)
                        put("path", change.stringField("path") ?: "")
                    },
                )
            }
        }
        val changeCount = (item["changes"] as? JsonArray)?.count { it is JsonObject } ?: 0
        val status = item.stringField("status") ?: "unknown"
        val args = buildJsonObject { put("changes", changes) }
        return ToolSpec("apply_patch", "apply_patch", args, "apply_patch status=$status, $changeCount change(s)")
    }

    private fun mcpToolCallSpec(item: JsonObject): ToolSpec {
        val server = item.stringField("server") ?: "mcp"
        val tool = item.stringField("tool") ?: "unknown"
        val result = item["result"]
        val error = item["error"]
        val content = when {
            error != null && error !is JsonNull -> "[error] " + pyDumps(error).take(1000)
            result != null && result !is JsonNull -> pyDumps(result).take(4000)
            else -> ""
        }
        // Call id asal MCP naam-parampara jaisa (mcp__server__tool).
        return ToolSpec("mcp__${server}__${tool}", "mcp.$server.$tool", dictArgs(item["arguments"]), content)
    }

    private fun dynamicToolCallSpec(item: JsonObject): ToolSpec {
        val tool = item.stringField("tool") ?: "unknown"
        val contentItems = item["contentItems"]
        val content = if (contentItems is JsonArray && contentItems.isNotEmpty()) {
            pyDumps(contentItems).take(4000)
        } else {
            "success=${pyStr(item["success"])}"
        }
        return ToolSpec("dyn_$tool", tool, dictArgs(item["arguments"]), content)
    }

    private fun webSearchSpec(item: JsonObject): ToolSpec {
        // Search Codex ne khud chalaya; natija use naam deta hai taaki baad ka
        // gair-Codex turn use Hermes ka web_search na samjhe.
        val result = buildJsonObject {
            put("provider", "codex")
            item.stringField("status")?.let { put("status", it) }
        }
        val args = buildJsonObject { put("query", item.stringField("query") ?: "") }
        return ToolSpec("web_search", "web_search", args, pyDumps(result))
    }

    private fun projectOpaque(item: JsonObject, itemType: String): ProjectionResult {
        val payload = pyDumps(item).take(1500)
        return ProjectionResult(
            messages = listOf(
                buildJsonObject {
                    put("role", "assistant")
                    put("content", "[codex $itemType] $payload")
                },
            ),
        )
    }

    companion object {
        /** Sthir tool_call id: codex item id, warna hash taaki replay par prefix cache bana rahe. */
        fun deterministicCallId(itemType: String, itemId: String): String {
            val suffix = if (itemId.isNotEmpty()) {
                itemId
            } else {
                val digest = MessageDigest.getInstance("SHA-256").digest(itemType.toByteArray(Charsets.UTF_8))
                digest.joinToString("") { "%02x".format(it) }.take(16)
            }
            return "codex_${itemType}_$suffix"
        }

        private fun dictArgs(raw: JsonElement?): JsonObject {
            if (raw == null || raw is JsonNull) return JsonObject(emptyMap())
            if (raw is JsonObject) return raw
            return buildJsonObject { put("arguments", raw) }
        }
    }
}

/** Python ke str(value) jaisa roop (True/False/None ki parampara ke saath). */
internal fun pyStr(element: JsonElement?): String = when (element) {
    null, is JsonNull -> "None"
    is JsonPrimitive -> when {
        element.isString -> element.content
        element.content == "true" -> "True"
        element.content == "false" -> "False"
        else -> element.content
    }
    else -> pyDumps(element)
}

/** JsonObject se string field (asal dict.get ka surakshit roop). */
internal fun JsonObject.stringField(name: String): String? {
    val value = this[name] ?: return null
    if (value is JsonNull) return null
    return (value as? JsonPrimitive)?.contentOrNull
}

/** JsonObject se string list field; gair-string tukde unke JSON roop me. */
internal fun JsonObject.stringList(name: String): List<String> {
    val array = this[name] as? JsonArray ?: return emptyList()
    return array.map { element ->
        if (element is JsonPrimitive) element.contentOrNull ?: "" else pyDumps(element)
    }
}
