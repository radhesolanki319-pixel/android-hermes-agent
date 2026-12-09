package com.hermes.agent.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * ACP tool-call helpers — asal `tools.py` ka port.
 *
 * Hermes ke tool ka naam → ACP ToolKind, tool-start/complete/abandoned
 * events, aur tool natijon ko client ko dikhane layak Markdown me badalna.
 * Galat natija (exception ya `success: false`) hamesha `failed` status
 * deta hai — client ko hara rang dikhana jhooth hoga.
 */
object AcpTools {

    /** Hermes tool naam → ACP ToolKind (na mile toh "other"). */
    val TOOL_KIND_MAP: Map<String, String> = mapOf(
        "read" to listOf("read_file", "skill_view", "skills_list", "browser_snapshot", "browser_vision", "browser_get_images", "vision_analyze"),
        "edit" to listOf("write_file", "patch", "skill_manage"),
        "search" to listOf("search_files"),
        "execute" to listOf("terminal", "process", "execute_code", "browser_click", "browser_type", "browser_scroll", "browser_press", "browser_back", "delegate_task", "image_generate", "text_to_speech"),
        "fetch" to listOf("web_search", "web_extract", "browser_navigate"),
        "other" to listOf("todo"),
        "think" to listOf("_thinking"),
    ).entries.flatMap { (kind, names) -> names.map { it to kind } }.toMap()

    fun getToolKind(toolName: String): String = TOOL_KIND_MAP[toolName] ?: "other"

    /** ACP tool-call id — `tc-<12 hex>` (asal jaisa). */
    fun makeToolCallId(): String = "tc-" + UUID.randomUUID().toString().replace("-", "").take(12)

    /**
     * Tool arguments ko dict me badlo: JSON string decode hoti hai,
     * na-decode ho toh `{"raw": ...}`, dict na ho toh khali dict.
     */
    fun coerceToolArgs(raw: Any?): Map<String, Any?> {
        if (raw is String) {
            return try {
                val parsed = AcpJsonRpc.json.parseToJsonElement(raw)
                if (parsed is JsonObject) jsonObjectToMap(parsed) else mapOf("raw" to raw)
            } catch (e: Exception) {
                mapOf("raw" to raw)
            }
        }
        if (raw is Map<*, *>) {
            @Suppress("UNCHECKED_CAST")
            return raw as Map<String, Any?>
        }
        if (raw is JsonObject) return jsonObjectToMap(raw)
        return emptyMap()
    }

    /** JsonObject → Map (values JsonElement hi rehte hain). */
    fun jsonObjectToMap(obj: JsonObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, value) in obj) out[key] = value
        return out
    }

    /** Map → JsonObject (JsonElement values seedhe, baaki string me). */
    fun mapToJsonObject(map: Map<String, Any?>): JsonObject = buildJsonObject {
        for ((key, value) in map) {
            when (value) {
                null -> put(key, JsonNull)
                is JsonElement -> put(key, value)
                is String -> put(key, JsonPrimitive(value))
                is Number -> put(key, JsonPrimitive(value.toString()))
                is Boolean -> put(key, JsonPrimitive(value))
                else -> put(key, JsonPrimitive(value.toString()))
            }
        }
    }

    /**
     * JSON string decode karo; na ho toh pehla JSON value nikaalo (kuch
     * tools payload ke baad `[Hint: ...]` jod dete hain); phir bhi na ho
     * toh null. Non-string seedha wapas.
     */
    fun jsonLoadsMaybe(value: Any?): Any? {
        if (value !is String) return value
        try {
            return AcpJsonRpc.json.parseToJsonElement(value)
        } catch (e: Exception) {
            // Poora string JSON nahi hai — pehla {...} ya [...] dhoondho.
        }
        val firstValue = extractFirstJsonValue(value) ?: return null
        return try {
            AcpJsonRpc.json.parseToJsonElement(firstValue)
        } catch (e: Exception) {
            null
        }
    }

    /** String ke andar pehla poora JSON object/array nikalo (bracket scan). */
    fun extractFirstJsonValue(text: String): String? {
        val start = text.indexOfFirst { it == '{' || it == '[' }
        if (start < 0) return null
        val open = text[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaped = false
        var index = start
        while (index < text.length) {
            val ch = text[index]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return text.substring(start, index + 1)
                    }
                }
            }
            index++
        }
        return null
    }

    /** Text ko chhota karo (limit se bada ho toh note ke saath). */
    fun truncateText(text: String, limit: Int = 5000): String {
        if (text.length <= limit) return text
        val keep = maxOf(0, limit - 100)
        return text.take(keep) + "\n... (${text.length} chars total, truncated)"
    }

    /** Markdown fence jo text ke backticks se toot-ta nahi. */
    fun fencedText(text: String, language: String = ""): String {
        var longest = 0
        var index = 0
        while (index < text.length) {
            if (text[index] == '`') {
                var run = 0
                while (index < text.length && text[index] == '`') {
                    run++
                    index++
                }
                if (run > longest) longest = run
            } else {
                index++
            }
        }
        val fence = "`".repeat(maxOf(3, longest + 1))
        return "$fence$language\n$text\n$fence"
    }

    private fun firstArg(args: Map<String, Any?>, vararg keys: String, default: Any? = ""): Any? {
        for (key in keys) {
            val value = args[key]
            if (value != null && value.toString().isNotEmpty()) return value
        }
        return default
    }

    private fun argString(args: Map<String, Any?>, vararg keys: String, default: String = ""): String {
        return firstArg(args, *keys, default = default)?.toString()?.trim() ?: default
    }

    private fun nonempty(result: String?): String? =
        result?.takeIf { it.isNotBlank() }

    private fun plural(count: Int, word: String, suffix: String = "s"): String =
        "$count $word" + if (count == 1) "" else suffix

    private fun failure(data: Map<String, Any?>, prefix: String): String? {
        val failed = data["success"] == false || data["error"] != null
        if (!failed) return null
        val error = data["error"]?.toString() ?: "unknown error"
        return "$prefix: $error"
    }

    /** Tool ka natija saaf taur par fail hua ya nahi (conservative). */
    fun toolResultFailed(result: String?, toolName: String? = null): Boolean {
        if (result != null && result.startsWith("Error executing tool '")) return true
        val data = jsonLoadsMaybe(result)
        if (data !is JsonObject) return false
        val exitCode = (data["exit_code"] ?: data["returncode"])?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (data["success"]?.jsonPrimitive?.contentOrNull == "false") return true
        if (data["ok"]?.jsonPrimitive?.contentOrNull == "false") return true
        if (exitCode != null && exitCode != 0) return true
        // Polished tools ki {"error": ...} bina success flag ke bhi fail hai.
        return toolName in POLISHED_TOOLS &&
            data["error"] != null && data["error"] !is JsonNull &&
            data["content"] == null
    }

    /** Jin tools ke natije curated formatter se dikhte hain (raw JSON chhupa). */
    val POLISHED_TOOLS: Set<String> = setOf(
        "todo", "memory", "session_search", "delegate_task",
        "read_file", "write_file", "patch", "search_files", "terminal", "process", "execute_code",
        "skill_view", "skills_list", "skill_manage", "web_search", "web_extract",
        "browser_navigate", "browser_click", "browser_type", "browser_press", "browser_scroll",
        "browser_back", "browser_snapshot", "browser_console", "browser_get_images", "browser_vision",
        "vision_analyze", "image_generate", "text_to_speech",
        "cronjob", "send_message", "clarify", "discord", "discord_admin",
        "feishu_doc_read", "feishu_drive_list_comments", "feishu_drive_list_comment_replies",
        "feishu_drive_reply_comment", "feishu_drive_add_comment",
        "kanban_create", "kanban_show", "kanban_comment", "kanban_complete",
        "kanban_block", "kanban_request_review", "kanban_request_changes",
        "kanban_link", "kanban_heartbeat",
        "yb_query_group_info", "yb_query_group_members", "yb_search_sticker",
        "yb_send_dm", "yb_send_sticker",
    )

    /**
     * Tool title — `<naam>: <preview>`. Asal `agent.display.build_tool_preview`
     * ka chhota native roop hai: pehla matlab wala argument (command/path/
     * query/pattern/name) 80 chars me. Preview na mile toh sirf naam.
     */
    fun buildToolTitle(toolName: String, args: Map<String, Any?>): String {
        val preview = argString(
            args,
            "command", "path", "query", "pattern", "name", "url", "file_path",
            "session_id", "action", "content",
        ).replace("\n", " ").take(80).trim()
        return if (preview.isNotEmpty()) "$toolName: $preview" else toolName
    }

    // ---- tool-start content -------------------------------------------------

    /** Tool start ka content — asal _START_CONTENT_BUILDERS ka roop. */
    fun startContent(toolName: String, args: Map<String, Any?>): JsonElement? {
        when (toolName) {
            "patch" -> {
                val mode = argString(args, "mode", default = "replace")
                val path = argString(args, "path", default = "patch input")
                return AcpUpdates.textContent("Preparing $mode edit for $path. Approval prompt shows the diff.")
            }
            "write_file" -> {
                val path = argString(args, "path")
                return AcpUpdates.textContent(
                    if (path.isNotEmpty()) "Preparing write to $path. Approval prompt shows the diff."
                    else "Preparing file write. Approval prompt shows the diff."
                )
            }
            "terminal" -> return AcpUpdates.textContent("\$ ${argString(args, "command")}")
            "read_file", "web_extract" -> return null
            "search_files" -> {
                val pattern = argString(args, "pattern")
                val target = argString(args, "target", default = "content")
                val path = argString(args, "path")
                val suffix = if (path.isNotEmpty()) " in $path" else ""
                return AcpUpdates.textContent("Searching for '$pattern' ($target)$suffix")
            }
            "todo" -> {
                val todos = args["todos"]
                if (todos !is JsonArray) return AcpUpdates.textContent("Reading todo list")
                val lines = ArrayList<String>()
                lines += "Updating todo list"
                lines += ""
                var shown = 0
                for (item in todos) {
                    if (shown >= 8) break
                    val obj = item as? JsonObject ?: continue
                    val status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "pending"
                    val content = obj["content"]?.jsonPrimitive?.contentOrNull
                        ?: obj["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    lines += "- $status: $content"
                    shown++
                }
                if (todos.size > 8) lines += "... ${todos.size - 8} more"
                return AcpUpdates.textContent(lines.joinToString("\n"))
            }
            "skill_view" -> {
                val name = argString(args, "name", default = "?")
                val file = argString(args, "file_path", default = "SKILL.md")
                return AcpUpdates.textContent("Loading skill '$name' ($file)")
            }
            "skill_manage" -> {
                val action = argString(args, "action", default = "manage")
                val name = argString(args, "name", default = "?")
                val filePath = argString(args, "file_path", default = "SKILL.md")
                val path = "skills/$name/$filePath"
                when (action) {
                    "patch" -> {
                        val old = argString(args, "old_string")
                        return AcpUpdates.diffContent(path, old.ifEmpty { null }, argString(args, "new_string"))
                    }
                    "edit", "create" -> return AcpUpdates.diffContent(path, null, argString(args, "content"))
                    "write_file" -> {
                        val target = argString(args, "file_path", default = "file")
                        return AcpUpdates.diffContent("skills/$name/$target", null, argString(args, "file_content"))
                    }
                    "delete", "remove_file" -> return AcpUpdates.textContent(
                        "Removing ${argString(args, "file_path", default = filePath)} from skill '$name'"
                    )
                    else -> return AcpUpdates.textContent("Running skill_manage action '$action' on skill '$name' ($filePath)")
                }
            }
            "execute_code" -> {
                val code = argString(args, "code")
                val preview = if (code.length > 1200) {
                    code.take(1200) + "\n... (${code.length} chars total, truncated)"
                } else code
                return AcpUpdates.textContent(
                    if (preview.isNotEmpty()) "Running Python helper script:\n\n```python\n$preview\n```"
                    else "Running Python helper script"
                )
            }
            "web_search" -> {
                val query = argString(args, "query")
                return AcpUpdates.textContent(
                    if (query.isNotEmpty()) "Searching the web for: $query" else "Searching the web"
                )
            }
            "process" -> {
                val action = argString(args, "action", default = "manage")
                val session = argString(args, "session_id")
                val data = argString(args, "data")
                var text = "Process action: $action"
                if (session.isNotEmpty()) text += "\nSession: $session"
                if (data.isNotEmpty()) text += "\nInput: ${truncateText(data, limit = 500)}"
                return AcpUpdates.textContent(text)
            }
            "delegate_task" -> {
                val tasks = args["tasks"]
                if (tasks !is JsonArray || tasks.isEmpty()) {
                    val goal = truncateText(argString(args, "goal"), limit = 800)
                    return AcpUpdates.textContent("Delegating task" + if (goal.isNotEmpty()) ":\n$goal" else "")
                }
                val lines = ArrayList<String>()
                lines += "Delegating ${tasks.size} tasks"
                lines += ""
                var shown = 0
                for (task in tasks) {
                    if (shown >= 8) break
                    val obj = task as? JsonObject ?: continue
                    val goal = truncateText(argString(jsonObjectToMap(obj), "goal"), limit = 160)
                    val role = argString(jsonObjectToMap(obj), "role")
                    lines += "${shown + 1}. $goal" + if (role.isNotEmpty()) " ($role)" else ""
                    shown++
                }
                if (tasks.size > 8) lines += "... ${tasks.size - 8} more"
                return AcpUpdates.textContent(lines.joinToString("\n"))
            }
            "session_search" -> {
                val query = argString(args, "query")
                return AcpUpdates.textContent(
                    if (query.isNotEmpty()) "Searching past sessions for: $query" else "Loading recent sessions"
                )
            }
            "memory" -> {
                val action = argString(args, "action", default = "manage")
                val target = argString(args, "target", default = "memory")
                val preview = argString(args, "content", "old_text")
                var text = "Memory $action ($target)"
                if (preview.isNotEmpty()) text += "\nPreview: ${truncateText(preview, limit = 500)}"
                return AcpUpdates.textContent(text)
            }
        }
        if (toolName in POLISHED_TOOLS) {
            return AcpUpdates.textContent(truncateText(mapToJsonObject(args).toString(), limit = 1200))
        }
        if (args.isEmpty()) return null
        return AcpUpdates.textContent(AcpJsonRpc.json.encodeToString(JsonElement.serializer(), mapToJsonObject(args)))
    }

    /** ToolCallStart event banao — kharab argument par bhi minimal start do. */
    fun buildToolStart(toolCallId: String, toolName: String, arguments: Map<String, Any?>, editDiff: JsonObject? = null): JsonObject {
        return try {
            buildToolStartInner(toolCallId, toolName, arguments, editDiff)
        } catch (e: Exception) {
            val safeName = toolName.takeIf { it.isNotBlank() } ?: "tool"
            AcpUpdates.toolCallStart(toolCallId, safeName, getToolKind(safeName))
        }
    }

    private fun buildToolStartInner(
        toolCallId: String,
        toolName: String,
        arguments: Map<String, Any?>,
        editDiff: JsonObject?,
    ): JsonObject {
        var content: JsonArray? = null
        var rawInput: JsonElement? = null
        if (toolName in setOf("patch", "write_file") && editDiff != null) {
            val path = editDiff["path"]?.jsonPrimitive?.contentOrNull ?: ""
            val oldText = editDiff["old_text"]?.jsonPrimitive?.contentOrNull
            val newText = editDiff["new_text"]?.jsonPrimitive?.contentOrNull ?: ""
            content = buildJsonArray { add(AcpUpdates.diffContent(path, oldText, newText)) }
        } else {
            val built = startContent(toolName, arguments)
            if (built != null) content = buildJsonArray { add(built) }
            if (toolName !in POLISHED_TOOLS && arguments.isNotEmpty() &&
                toolName !in setOf("patch", "write_file", "read_file", "web_extract")
            ) {
                // Anjaan tool: arguments content aur raw_input dono me.
                if (content == null) {
                    content = buildJsonArray { add(startContent(toolName, arguments) ?: AcpUpdates.textContent("")) }
                }
                rawInput = mapToJsonObject(arguments)
            }
        }
        return AcpUpdates.toolCallStart(
            toolCallId = toolCallId,
            title = buildToolTitle(toolName, arguments),
            kind = getToolKind(toolName),
            content = content,
            locations = extractLocations(arguments),
            rawInput = rawInput,
        )
    }

    /** Tool ke arguments se file locations nikalo. */
    fun extractLocations(arguments: Map<String, Any?>): JsonArray? {
        val path = arguments["path"]?.toString()?.takeIf { it.isNotEmpty() } ?: return null
        val line = (arguments["offset"] ?: arguments["line"])?.toString()?.toIntOrNull()
        return buildJsonArray { add(AcpUpdates.toolCallLocation(path, line)) }
    }

    // ---- completion formatters ----------------------------------------------

    private fun jsonData(result: String?): JsonObject? {
        val parsed = jsonLoadsMaybe(result)
        return parsed as? JsonObject
    }

    private fun formatTodoResult(data: JsonObject): String? {
        val todos = data["todos"] as? JsonArray ?: return null
        val icon = mapOf("completed" to "✅", "in_progress" to "🔄", "pending" to "⏳", "cancelled" to "✗")
        val items = todos.mapNotNull { it as? JsonObject }
        val byId = items.associateBy { it["id"]?.jsonPrimitive?.contentOrNull ?: "" }
        fun depth(item: JsonObject): Int {
            var depth = 0
            var current = item
            val seen = HashSet<String>()
            while (true) {
                val parent = current["parent"]?.jsonPrimitive?.contentOrNull ?: break
                if (parent.isEmpty() || parent !in byId || parent in seen) break
                seen += parent
                depth++
                current = byId[parent] ?: break
            }
            return minOf(depth, 4)
        }
        val lines = ArrayList<String>()
        lines += "**Todo list**"
        lines += ""
        for (item in items) {
            val content = (item["content"]?.jsonPrimitive?.contentOrNull
                ?: item["id"]?.jsonPrimitive?.contentOrNull ?: "").trim()
            if (content.isEmpty()) continue
            val status = item["status"]?.jsonPrimitive?.contentOrNull ?: "pending"
            lines += "  ".repeat(depth(item)) + "- ${icon[status] ?: "•"} $content"
        }
        val summary = data["summary"] as? JsonObject
        if (summary != null && summary.isNotEmpty()) {
            val cancelled = summary["cancelled"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            val completed = summary["completed"]?.jsonPrimitive?.contentOrNull ?: "0"
            val inProgress = summary["in_progress"]?.jsonPrimitive?.contentOrNull ?: "0"
            val pending = summary["pending"]?.jsonPrimitive?.contentOrNull ?: "0"
            var progress = "$completed completed, $inProgress in progress, $pending pending"
            if (cancelled > 0) progress += ", $cancelled cancelled"
            lines += ""
            lines += "**Progress:** $progress"
        }
        return lines.joinToString("\n")
    }

    private fun formatReadFileResult(data: JsonObject, args: Map<String, Any?>): String? {
        if (data["error"] != null && data["error"] !is JsonNull && data["content"] == null) {
            return "Read failed: ${data["error"]?.jsonPrimitive?.contentOrNull}"
        }
        val content = data["content"]?.jsonPrimitive?.contentOrNull ?: return null
        val rangeBits = ArrayList<String>()
        val offset = args["offset"]?.toString()
        val limit = args["limit"]?.toString()
        if (!offset.isNullOrEmpty()) rangeBits += "from line $offset"
        if (!limit.isNullOrEmpty()) rangeBits += "limit $limit"
        val path = (args["path"] ?: data["path"])?.toString()?.trim() ?: "file"
        var header = "Read $path"
        if (rangeBits.isNotEmpty()) header += " (${rangeBits.joinToString(", ")})"
        val totalLines = data["total_lines"]?.jsonPrimitive?.contentOrNull
        if (totalLines != null) header += " — $totalLines total lines"
        return truncateText("$header\n\n${fencedText(content)}")
    }

    private fun formatSearchFilesResult(data: JsonObject): String? {
        val files = data["files"] as? JsonArray
        if (files != null) {
            val total = data["total_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: files.size
            val shown = minOf(files.size, 20)
            val lines = ArrayList<String>()
            lines += "File search results"
            lines += "Found ${plural(total, "file")}; showing $shown."
            lines += ""
            for (index in 0 until shown) {
                lines += "- ${files[index].jsonPrimitive.contentOrNull ?: files[index]}"
            }
            if (data["truncated"]?.jsonPrimitive?.contentOrNull == "true" || files.size > shown) {
                lines += ""
                lines += "Results truncated. Narrow the search, add path/file_glob, or use offset to page."
            }
            return truncateText(lines.joinToString("\n"), limit = 7000)
        }
        val matches = data["matches"] as? JsonArray ?: return null
        val total = data["total_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: matches.size
        val shown = minOf(matches.size, 12)
        val lines = ArrayList<String>()
        lines += "Search results"
        lines += "Found ${plural(total, "match", "es")}; showing $shown."
        lines += ""
        for (index in 0 until shown) {
            val match = matches[index]
            if (match !is JsonObject) {
                lines += "- $match"
                continue
            }
            val path = match["path"]?.jsonPrimitive?.contentOrNull
                ?: match["file"]?.jsonPrimitive?.contentOrNull
                ?: match["filename"]?.jsonPrimitive?.contentOrNull ?: "?"
            val line = match["line"]?.jsonPrimitive?.contentOrNull
                ?: match["line_number"]?.jsonPrimitive?.contentOrNull
            lines += if (line != null) "- $path:$line" else "- $path"
            val content = (match["content"]?.jsonPrimitive?.contentOrNull
                ?: match["text"]?.jsonPrimitive?.contentOrNull ?: "").trim()
            if (content.isNotEmpty()) lines += "  ${truncateText(content.split("\\s+".toRegex()).joinToString(" "), 300)}"
        }
        if (data["truncated"]?.jsonPrimitive?.contentOrNull == "true" || matches.size > shown) {
            lines += ""
            lines += "Results truncated. Narrow the search, add file_glob, or use offset to page."
        }
        return truncateText(lines.joinToString("\n"), limit = 7000)
    }

    private fun formatExecuteCodeResult(data: JsonObject): String? {
        val exitCode = data["exit_code"]?.jsonPrimitive?.contentOrNull
        val parts = ArrayList<String>()
        parts += if (exitCode != null) "Exit code: $exitCode" else "Execution complete"
        if (data["stdout_truncated"]?.jsonPrimitive?.contentOrNull == "true") {
            val total = data["stdout_bytes_total"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val captured = data["stdout_bytes_captured"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val omitted = data["stdout_bytes_omitted"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (total != null && captured != null && omitted != null) {
                parts += ""
                parts += "Output truncated: captured ${"%,d".format(captured)} of ${"%,d".format(total)} bytes (${"%,d".format(omitted)} omitted)."
            } else {
                parts += ""
                parts += "Output truncated."
            }
        }
        val warning = data["warning"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val output = data["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val error = data["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (warning.isNotEmpty()) {
            parts += ""
            parts += "Warning:"
            parts += warning
        }
        if (output.isNotEmpty()) {
            parts += ""
            parts += "Output:"
            parts += output
        }
        if (error.isNotEmpty()) {
            parts += ""
            parts += "Error:"
            parts += error
        }
        return truncateText(parts.joinToString("\n"))
    }

    private fun formatProcessResult(data: JsonObject, args: Map<String, Any?>): String? {
        if (data["success"]?.jsonPrimitive?.contentOrNull == "false" && data["error"] != null) {
            return "Process error: ${data["error"]?.jsonPrimitive?.contentOrNull}"
        }
        val action = argString(args, "action", default = "process")
        val processes = data["processes"] as? JsonArray
        if (processes != null) {
            val lines = ArrayList<String>()
            lines += "Processes: ${processes.size}"
            var shown = 0
            for (proc in processes) {
                if (shown >= 20) break
                if (proc !is JsonObject) {
                    lines += "- $proc"
                    shown++
                    continue
                }
                val bits = ArrayList<String>()
                val status = proc["status"]?.jsonPrimitive?.contentOrNull
                    ?: if (proc["exited"]?.jsonPrimitive?.contentOrNull == "true") "exited" else "running"
                bits += status
                val pid = proc["pid"]?.jsonPrimitive?.contentOrNull
                if (pid != null) bits += "pid $pid"
                val exit = proc["exit_code"]?.jsonPrimitive?.contentOrNull
                if (exit != null) bits += "exit $exit"
                val command = proc["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val sid = proc["session_id"]?.jsonPrimitive?.contentOrNull
                    ?: proc["id"]?.jsonPrimitive?.contentOrNull ?: "?"
                lines += "- `$sid` — ${bits.joinToString(", ")}" + if (command.isNotEmpty()) " — ${command.take(120)}" else ""
                shown++
            }
            if (processes.size > 20) lines += "... ${processes.size - 20} more process(es)"
            return lines.joinToString("\n")
        }
        val status = data["status"]?.jsonPrimitive?.contentOrNull
            ?: data["state"]?.jsonPrimitive?.contentOrNull ?: action
        val sid = data["session_id"]?.jsonPrimitive?.contentOrNull
            ?: args["session_id"]?.toString().orEmpty()
        val lines = ArrayList<String>()
        lines += "Process $action: $status" + if (sid.isNotEmpty()) " (`$sid`)" else ""
        for ((key, label) in listOf("command" to "Command", "pid" to "PID", "exit_code" to "Exit code", "returncode" to "Exit code", "lines" to "Lines")) {
            val value = data[key]?.jsonPrimitive?.contentOrNull
            if (value != null) lines += "- **$label:** $value"
        }
        val output = (data["output"] ?: data["new_output"] ?: data["log"] ?: data["stdout"])?.jsonPrimitive?.contentOrNull
        val error = (data["error"] ?: data["stderr"])?.jsonPrimitive?.contentOrNull
        if (!output.isNullOrEmpty()) {
            lines += ""
            lines += "Output:"
            lines += truncateText(output, limit = 5000)
        }
        if (!error.isNullOrEmpty()) {
            lines += ""
            lines += "Error:"
            lines += truncateText(error, limit = 2000)
        }
        val message = data["message"]?.jsonPrimitive?.contentOrNull
        if (!message.isNullOrEmpty() && output.isNullOrEmpty() && error.isNullOrEmpty()) lines += message
        return truncateText(lines.joinToString("\n"), limit = 7000)
    }

    private fun formatDelegateResult(data: JsonObject): String? {
        val results = data["results"] as? JsonArray ?: run {
            return if (data["error"] != null) "Delegation failed: ${data["error"]?.jsonPrimitive?.contentOrNull}" else null
        }
        val total = data["total_duration_seconds"]?.jsonPrimitive?.contentOrNull
        val lines = ArrayList<String>()
        lines += "Delegation results: ${plural(results.size, "task")}" + if (total != null) " in ${total}s" else ""
        val icon = mapOf("completed" to "✅", "failed" to "✗", "error" to "✗", "timeout" to "⏱", "interrupted" to "⚠")
        for (item in results) {
            if (item !is JsonObject) {
                lines += "- $item"
                continue
            }
            val index = item["task_index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val status = item["status"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            var header = "${icon[status] ?: "•"} Task ${if (index != null) index + 1 else "?"}: $status"
            val bits = ArrayList<String>()
            item["model"]?.jsonPrimitive?.contentOrNull?.let { bits += it }
            item["_child_role"]?.jsonPrimitive?.contentOrNull?.let { bits += "role=$it" }
            item["duration_seconds"]?.jsonPrimitive?.contentOrNull?.let { bits += "${it}s" }
            if (bits.isNotEmpty()) header += " (" + bits.joinToString(", ") + ")"
            lines += ""
            lines += header
            val summary = item["summary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (summary.isNotEmpty()) lines += truncateText(summary, limit = 1200)
            val error = item["error"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (error.isNotEmpty()) lines += "Error: ${truncateText(error, limit = 800)}"
            val trace = item["tool_trace"] as? JsonArray
            if (trace != null) {
                val names = trace.mapNotNull { (it as? JsonObject)?.get("tool")?.jsonPrimitive?.contentOrNull }
                if (names.isNotEmpty()) {
                    lines += "Tools: " + names.take(12).joinToString(", ") +
                        if (names.size > 12) " (+${names.size - 12})" else ""
                }
            }
        }
        return truncateText(lines.joinToString("\n"), limit = 8000)
    }

    private fun formatSessionSearchResult(data: JsonObject): String? {
        if (data["success"]?.jsonPrimitive?.contentOrNull == "false") {
            return "Session search failed: ${data["error"]?.jsonPrimitive?.contentOrNull ?: "unknown error"}"
        }
        val results = data["results"] as? JsonArray ?: return null
        val recent = (data["mode"]?.jsonPrimitive?.contentOrNull ?: "search") == "recent"
        val query = data["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val lines = ArrayList<String>()
        lines += if (recent) "Recent sessions" else "Session search results" + if (query.isNotEmpty()) " for `$query`" else ""
        if (results.isEmpty()) {
            lines += data["message"]?.jsonPrimitive?.contentOrNull ?: "No matching sessions found."
            return lines.joinToString("\n")
        }
        for (item in results) {
            if (item !is JsonObject) continue
            val title = item["title"]?.jsonPrimitive?.contentOrNull
                ?: item["when"]?.jsonPrimitive?.contentOrNull ?: "Untitled session"
            val whenText = item["last_active"]?.jsonPrimitive?.contentOrNull
                ?: item["started_at"]?.jsonPrimitive?.contentOrNull
                ?: item["when"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val count = item["message_count"]?.jsonPrimitive?.contentOrNull
            val meta = listOf(whenText, item["source"]?.jsonPrimitive?.contentOrNull.orEmpty(), if (count != null) "$count msgs" else "")
                .filter { it.isNotEmpty() }.joinToString(", ")
            lines += "- **$title** (`${item["session_id"]?.jsonPrimitive?.contentOrNull ?: "?"}`)" +
                if (meta.isNotEmpty()) " — $meta" else ""
            val summary = (item["summary"]?.jsonPrimitive?.contentOrNull
                ?: item["preview"]?.jsonPrimitive?.contentOrNull ?: "").trim()
            if (summary.isNotEmpty()) lines += "  " + truncateText(summary.split("\\s+".toRegex()).joinToString(" "), 500)
        }
        return truncateText(lines.joinToString("\n"), limit = 7000)
    }

    private fun formatMemoryResult(data: JsonObject, args: Map<String, Any?>): String? {
        val action = argString(args, "action", default = "memory")
        val target = data["target"]?.jsonPrimitive?.contentOrNull
            ?: args["target"]?.toString() ?: "memory"
        if (data["success"]?.jsonPrimitive?.contentOrNull == "false") {
            val lines = ArrayList<String>()
            lines += "✗ Memory $action failed ($target)"
            lines += data["error"]?.jsonPrimitive?.contentOrNull ?: "unknown error"
            val matches = data["matches"] as? JsonArray
            if (matches != null && matches.isNotEmpty()) {
                lines += "Matches:"
                for (index in 0 until minOf(matches.size, 5)) {
                    lines += "- ${truncateText(matches[index].toString(), 160)}"
                }
            }
            return lines.joinToString("\n")
        }
        val lines = ArrayList<String>()
        lines += "✅ Memory $action saved ($target)"
        data["message"]?.jsonPrimitive?.contentOrNull?.let { lines += it }
        data["entry_count"]?.jsonPrimitive?.contentOrNull?.let { lines += "Entries: $it" }
        data["usage"]?.jsonPrimitive?.contentOrNull?.let { lines += "Usage: $it" }
        val preview = argString(args, "content", "old_text")
        if (preview.isNotEmpty()) lines += "Preview: " + truncateText(preview, limit = 300)
        return lines.joinToString("\n")
    }

    private fun formatSkillViewResult(data: JsonObject): String? {
        if (data["success"]?.jsonPrimitive?.contentOrNull == "false") {
            return "Skill view failed: ${data["error"]?.jsonPrimitive?.contentOrNull ?: "unknown error"}"
        }
        val content = data["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val lines = ArrayList<String>()
        lines += "**Skill loaded**"
        lines += ""
        lines += "- **Name:** `${data["name"]?.jsonPrimitive?.contentOrNull ?: "skill"}`"
        lines += "- **File:** `${data["file"]?.jsonPrimitive?.contentOrNull ?: data["path"]?.jsonPrimitive?.contentOrNull ?: "SKILL.md"}`"
        val description = data["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (description.isNotEmpty()) lines += "- **Description:** $description"
        if (content.isNotEmpty()) lines += "- **Content:** ${"%,d".format(content.length)} chars loaded into agent context"
        val linked = data["linked_files"] as? JsonObject
        if (linked != null && linked.isNotEmpty()) {
            var total = 0
            for ((_, value) in linked) {
                if (value is JsonArray) total += value.size
            }
            lines += "- **Linked files:** $total"
        }
        val headings = content.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("#") }
            .map { it.trimStart('#').trim() }
            .filter { it.isNotEmpty() }
            .take(8).toList()
        if (headings.isNotEmpty()) {
            lines += ""
            lines += "**Sections**"
            for (heading in headings) lines += "- $heading"
        }
        lines += ""
        lines += "_Full skill content is available to the agent but hidden here to keep ACP readable._"
        return lines.joinToString("\n")
    }

    private fun formatSkillManageResult(data: JsonObject, args: Map<String, Any?>): String? {
        val action = argString(args, "action", default = "manage")
        val name = (args["name"] ?: data["name"])?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: "skill"
        val filePath = (args["file_path"] ?: data["file_path"])?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: "SKILL.md"
        val status = if (data["success"]?.jsonPrimitive?.contentOrNull == "false") "✗ Skill update failed" else "✅ Skill updated"
        val lines = ArrayList<String>()
        lines += "**$status**"
        lines += ""
        lines += "- **Action:** `$action`"
        lines += "- **Skill:** `$name`"
        if (action != "delete") lines += "- **File:** `$filePath`"
        val message = (data["message"] ?: data["error"])?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (message.isNotEmpty()) lines += "- **Result:** $message"
        val replacements = data["replacements"] ?: data["replacement_count"]
        if (replacements != null) lines += "- **Replacements:** ${replacements.jsonPrimitive.contentOrNull}"
        val path = data["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (path.isNotEmpty()) lines += "- **Path:** `$path`"
        return lines.joinToString("\n")
    }

    private fun formatWebSearchResult(data: JsonObject): String? {
        val web = when {
            data["data"] is JsonObject -> (data["data"] as JsonObject)["web"]
            else -> data["web"]
        } as? JsonArray ?: return null
        val lines = ArrayList<String>()
        lines += "Web results: ${web.size}"
        for (index in 0 until minOf(web.size, 10)) {
            val item = web[index] as? JsonObject ?: continue
            val url = item["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val title = (item["title"]?.jsonPrimitive?.contentOrNull
                ?: item["url"]?.jsonPrimitive?.contentOrNull ?: "result").trim()
            lines += "• $title" + if (url.isNotEmpty()) " — $url" else ""
            val desc = item["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (desc.isNotEmpty()) lines += "  $desc"
        }
        return truncateText(lines.joinToString("\n"))
    }

    private fun formatWebExtractResult(data: JsonObject): String? {
        if (data["success"]?.jsonPrimitive?.contentOrNull == "false" && data["error"] != null) {
            return "Web extract failed: ${data["error"]?.jsonPrimitive?.contentOrNull}"
        }
        val results = data["results"] as? JsonArray ?: return null
        val failures = ArrayList<String>()
        for (index in 0 until minOf(results.size, 10)) {
            val item = results[index] as? JsonObject ?: continue
            val error = item["error"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (error.isEmpty() || error == "None" || error == "null") continue
            val url = item["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val title = (item["title"]?.jsonPrimitive?.contentOrNull ?: url.ifEmpty { "Untitled" }).trim()
            val where = if (url.isNotEmpty() && url != title) " — $url" else ""
            failures += "- $title$where\n  Error: ${truncateText(error, limit = 500)}"
        }
        if (failures.isEmpty()) return null
        return "Web extract failed for ${plural(failures.size, "URL")}\n" + failures.joinToString("\n")
    }

    private fun formatBrowserResult(toolName: String, data: JsonObject): String? {
        val failed = failure(jsonObjectToMap(data), "$toolName failed")
        if (failed != null) return failed
        val images = if (toolName == "browser_get_images") (data["images"] ?: data["data"]) else null
        if (images is JsonArray) {
            val lines = ArrayList<String>()
            lines += "Images found: ${images.size}"
            for (index in 0 until minOf(images.size, 12)) {
                val img = images[index] as? JsonObject ?: continue
                val url = (img["url"] ?: img["src"])?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val alt = img["alt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                lines += "- ${alt.ifEmpty { "image" }}" + if (url.isNotEmpty()) " — $url" else ""
            }
            return truncateText(lines.joinToString("\n"), limit = 5000)
        }
        val title = (data["title"] ?: data["url"] ?: data["status"])?.jsonPrimitive?.contentOrNull ?: toolName
        val lines = ArrayList<String>()
        lines += title
        val url = data["url"]?.jsonPrimitive?.contentOrNull
        if (url != null && url != title) lines += url
        val text = (data["text"] ?: data["content"] ?: data["snapshot"] ?: data["analysis"] ?: data["message"])
            ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (text.isNotEmpty()) {
            lines += ""
            lines += truncateText(text, limit = 5000)
        }
        return truncateText(lines.joinToString("\n"), limit = 7000)
    }

    private fun formatMediaOrCronResult(toolName: String, data: JsonObject): String? {
        val failed = failure(jsonObjectToMap(data), "$toolName failed")
        if (failed != null) return failed
        val lines = ArrayList<String>()
        lines += "✅ $toolName completed"
        for (key in listOf("file_path", "path", "url", "image_url", "job_id", "id", "status", "message", "next_run")) {
            val value = data[key]?.jsonPrimitive?.contentOrNull
            if (value != null) lines += "- **$key:** $value"
        }
        return lines.joinToString("\n")
    }

    private fun formatStructuredValue(key: String, value: JsonElement, indent: Int = 0, maxDepth: Int = 3, maxItems: Int = 8): List<String> {
        val pad = "  ".repeat(indent)
        val bullet = "$pad- "
        val label = if (key.isNotEmpty()) "**$key:**" else ""
        fun line(text: String): String = if (label.isNotEmpty()) "$bullet$label $text" else "$bullet$text"
        if (value is JsonNull) return emptyList()
        if (value is JsonPrimitive) {
            val text = value.contentOrNull
            if (text.isNullOrEmpty()) return emptyList()
            return listOf(line(truncateText(text, limit = 500)))
        }
        if (maxDepth <= 0) {
            val preview = AcpJsonRpc.json.encodeToString(JsonElement.serializer(), value)
            return listOf(line(truncateText(preview, limit = 240)))
        }
        if (value is JsonObject) {
            val lines = ArrayList<String>()
            lines += if (label.isNotEmpty()) "$bullet$label" else "$bullet${value.size} fields"
            var shown = 0
            for ((childKey, childValue) in value) {
                if (childValue is JsonNull) continue
                if (childValue is JsonPrimitive && childValue.contentOrNull.isNullOrEmpty()) continue
                lines += formatStructuredValue(childKey, childValue, indent + 1, maxDepth - 1, maxItems)
                shown++
                if (shown >= maxItems) {
                    if (value.size > shown) lines += "$pad  - ... ${value.size - shown} more fields"
                    break
                }
            }
            return lines
        }
        if (value is JsonArray) {
            val lines = ArrayList<String>()
            lines += line(plural(value.size, "item"))
            for (index in 0 until minOf(value.size, maxItems)) {
                val item = value[index]
                if (item is JsonObject) {
                    val headline = (item["content"] ?: item["message"] ?: item["title"] ?: item["name"] ?: item["id"])
                        ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (headline.isNotEmpty()) {
                        lines += "$pad  ${index + 1}. ${truncateText(headline, limit = 220)}"
                        for (childKey in listOf("id", "status", "type", "scope", "quality_score", "score", "path", "url")) {
                            val child = item[childKey]?.jsonPrimitive?.contentOrNull
                            if (!child.isNullOrEmpty()) lines += "$pad    - **$childKey:** ${truncateText(child, limit = 180)}"
                        }
                    } else {
                        lines += "$pad  ${index + 1}."
                        var shown = 0
                        for ((childKey, childValue) in item) {
                            if (shown >= maxItems) break
                            lines += formatStructuredValue(childKey, childValue, indent + 2, maxDepth - 1, maxItems)
                            shown++
                        }
                    }
                } else if (item is JsonArray) {
                    lines += "$pad  ${index + 1}. ${item.size} items"
                    for (nested in item.take(maxItems)) {
                        lines += formatStructuredValue("", nested, indent + 2, maxDepth - 1, maxItems)
                    }
                } else {
                    val text = (item as? JsonPrimitive)?.contentOrNull.orEmpty()
                    lines += "$pad  ${index + 1}. ${truncateText(text, limit = 240)}"
                }
            }
            if (value.size > maxItems) lines += "$pad  ... ${value.size - maxItems} more items"
            return lines
        }
        return emptyList()
    }

    private val priorityKeys = listOf(
        "message", "status", "id", "task_id", "issue_id", "title", "name", "entity_id",
        "state", "service", "url", "path", "file_path", "count", "total", "next_run",
    )

    private fun formatGenericStructuredResult(toolName: String, result: String?, fallbackToText: Boolean = true): String? {
        val data = jsonLoadsMaybe(result)
        if (data !is JsonObject && data !is JsonArray) {
            return if (fallbackToText) nonempty(result) else null
        }
        if (data is JsonArray) {
            val lines = ArrayList<String>()
            lines += "$toolName: ${plural(data.size, "item")}"
            for (item in data.take(12)) {
                if (item is JsonObject || item is JsonArray) {
                    lines += formatStructuredValue("", item, indent = 0, maxDepth = 2, maxItems = 6)
                } else {
                    lines += "- ${truncateText((item as? JsonPrimitive)?.contentOrNull.orEmpty(), limit = 240)}"
                }
            }
            if (data.size > 12) lines += "... ${data.size - 12} more items"
            return truncateText(lines.joinToString("\n"), limit = 5000)
        }
        val obj = data as JsonObject
        val failed = failure(jsonObjectToMap(obj), "$toolName failed")
        if (failed != null) return failed
        val lines = ArrayList<String>()
        lines += if (obj["success"]?.jsonPrimitive?.contentOrNull == "true") "✅ $toolName completed" else "$toolName result"
        val seen = priorityKeys.filter { key ->
            val value = obj[key]
            value != null && value !is JsonNull &&
                !(value is JsonPrimitive && value.contentOrNull.isNullOrEmpty())
        }.toSet()
        for (key in priorityKeys) {
            if (key !in seen) continue
            lines += "- **$key:** ${truncateText(obj[key]?.jsonPrimitive?.contentOrNull ?: "", limit = 500)}"
        }
        for ((key, value) in obj) {
            if (key in seen || key in setOf("success", "raw", "content", "entries")) continue
            if (value is JsonNull) continue
            if (value is JsonPrimitive && value.contentOrNull.isNullOrEmpty()) continue
            lines += formatStructuredValue(key, value, indent = 0, maxDepth = 3, maxItems = 8)
            if (lines.size >= 40) {
                lines += "- ... more fields truncated"
                break
            }
        }
        val content = obj["content"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (content.isNotEmpty()) {
            lines += ""
            lines += truncateText(content, limit = 1500)
        }
        return truncateText(lines.joinToString("\n"), limit = 7000)
    }

    private fun formatEditResult(toolName: String, result: String?, args: Map<String, Any?>): String? {
        val data = jsonData(result)
        val path = (args["path"]?.toString() ?: "file").trim()
        val done = "✅ $toolName completed" + if (path.isNotEmpty()) " for `$path`" else ""
        if (data == null) {
            val text = nonempty(result)
            return if (text != null) truncateText(text, limit = 3000) else done
        }
        val failed = failure(jsonObjectToMap(data), "$toolName failed for $path")
        if (failed != null) return failed
        val lines = ArrayList<String>()
        lines += done
        val message = data["message"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (message.isNotEmpty()) lines += message
        val replacements = data["replacements"] ?: data["replacement_count"]
        if (replacements != null) lines += "Replacements: ${replacements.jsonPrimitive.contentOrNull}"
        val filesModified = data["files_modified"] as? JsonArray
        if (filesModified != null && filesModified.isNotEmpty()) {
            lines += "Files: " + filesModified.take(8).joinToString(", ") { "`${it.jsonPrimitive.contentOrNull}`" }
        }
        return lines.joinToString("\n")
    }

    /** Tool natije ko ACP content me badlo (formatter, warna generic). */
    fun buildToolCompleteContent(
        toolName: String,
        result: String?,
        functionArgs: Map<String, Any?>? = null,
        snapshot: Any? = null,
    ): JsonArray {
        if (toolName == "skill_manage") {
            // Diff content ke liye snapshot chahiye hota hai; native me
            // snapshot nahi hai, isliye seedha formatter raasta.
        }
        val args = functionArgs ?: emptyMap()
        val text: String? = when (toolName) {
            "todo" -> jsonData(result)?.let { formatTodoResult(it) }
            "read_file" -> jsonData(result)?.let { formatReadFileResult(it, args) }
            "write_file", "patch" -> formatEditResult(toolName, result, args)
            "search_files" -> jsonData(result)?.let { formatSearchFilesResult(it) }
            "execute_code" -> jsonData(result)?.let { formatExecuteCodeResult(it) }
            "process" -> jsonData(result)?.let { formatProcessResult(it, args) }
            "delegate_task" -> jsonData(result)?.let { formatDelegateResult(it) }
            "session_search" -> jsonData(result)?.let { formatSessionSearchResult(it) }
            "memory" -> jsonData(result)?.let { formatMemoryResult(it, args) }
            "skill_view" -> jsonData(result)?.let { formatSkillViewResult(it) }
            "skill_manage" -> jsonData(result)?.let { formatSkillManageResult(it, args) }
            "web_search" -> jsonData(result)?.let { formatWebSearchResult(it) }
            "web_extract" -> formatWebExtractResult(jsonData(result) ?: JsonObject(emptyMap()))
            "browser_navigate", "browser_snapshot", "browser_vision", "browser_get_images" ->
                jsonData(result)?.let { formatBrowserResult(toolName, it) }
            "vision_analyze", "image_generate", "cronjob" ->
                jsonData(result)?.let { formatMediaOrCronResult(toolName, it) }
            else -> formatGenericStructuredResult(toolName, result, fallbackToText = toolName in POLISHED_TOOLS)
        }
        val finalText = text ?: truncateText(result ?: "")
        return buildJsonArray { add(AcpUpdates.textContent(finalText)) }
    }

    /** Unified diff text ko ACP diff blocks me badlo (ek file = ek block). */
    fun parseUnifiedDiffContent(diffText: String): JsonArray {
        val content = ArrayList<JsonObject>()
        var oldPath: String? = null
        var newPath: String? = null
        val oldLines = ArrayList<String>()
        val newLines = ArrayList<String>()
        fun flush() {
            val path = if (newPath != null && newPath != "/dev/null") newPath else oldPath
            if (path != null && path != "/dev/null") {
                val clean = path.trim().removePrefix("a/").removePrefix("b/")
                content += AcpUpdates.diffContent(
                    clean,
                    if (oldLines.isNotEmpty()) oldLines.joinToString("\n") else null,
                    newLines.joinToString("\n"),
                )
            }
            oldPath = null
            newPath = null
            oldLines.clear()
            newLines.clear()
        }
        for (line in diffText.split("\n")) {
            when {
                line.startsWith("--- ") -> {
                    flush()
                    oldPath = line.substring(4).trim()
                }
                line.startsWith("+++ ") -> newPath = line.substring(4).trim()
                line.startsWith("@@") || (oldPath == null && newPath == null) -> {
                    // Hunk header ya diff se pehle ki line — chhodo.
                }
                line.startsWith("+") -> newLines += line.substring(1)
                line.startsWith("-") -> oldLines += line.substring(1)
                line.startsWith(" ") -> {
                    oldLines += line.substring(1)
                    newLines += line.substring(1)
                }
            }
        }
        flush()
        return buildJsonArray { content.forEach { add(it) } }
    }

    /** ToolCallUpdate (complete) event banao. */
    fun buildToolComplete(
        toolCallId: String,
        toolName: String,
        result: String? = null,
        functionArgs: Map<String, Any?>? = null,
        snapshot: Any? = null,
        isError: Boolean = false,
    ): JsonObject {
        if (toolName == "web_extract") {
            // web_extract me sirf errors dikhte hain; success chhota rehta hai.
            val errorText = formatWebExtractResult(jsonData(result) ?: JsonObject(emptyMap()))
            val content = if (errorText != null) buildJsonArray { add(AcpUpdates.textContent(errorText)) } else null
            return AcpUpdates.toolCallUpdate(
                toolCallId, getToolKind(toolName),
                if (isError || toolResultFailed(result, toolName)) "failed" else "completed",
                content = content,
            )
        }
        val content = buildToolCompleteContent(toolName, result, functionArgs = functionArgs, snapshot = snapshot)
        val structured = jsonLoadsMaybe(result) is JsonObject || jsonLoadsMaybe(result) is JsonArray
        val rawOutput: JsonElement? = if (toolName in POLISHED_TOOLS || structured) null
            else if (result != null) JsonPrimitive(result) else null
        return AcpUpdates.toolCallUpdate(
            toolCallId, getToolKind(toolName),
            if (isError || toolResultFailed(result, toolName)) "failed" else "completed",
            content = content,
            rawOutput = rawOutput,
        )
    }

    /** Bina natije ke band hua tool call — bubble hamesha `failed` hota hai. */
    fun buildToolAbandoned(toolCallId: String, toolName: String): JsonObject =
        AcpUpdates.toolCallUpdate(
            toolCallId, getToolKind(toolName), "failed",
            content = buildJsonArray {
                add(AcpUpdates.textContent("This tool call ended without a result (blocked, denied, or interrupted)."))
            },
        )
}
