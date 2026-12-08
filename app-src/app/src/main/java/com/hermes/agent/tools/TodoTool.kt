package com.hermes.agent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * `todo_list` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/todo_tool.py` — `TodoStore` + `todo_tool`. In-memory,
 * revisioned task list for multi-step work. State lives on the agent
 * (one per session), is re-injected after context compression, and every
 * write bumps a monotonic revision so UI clients can reject stale updates.
 *
 * Android roop:
 * - Ek `TodoStore` per `sessionId` (in-memory, in-process). App band hote
 *   hi list marta hai — asal Python jaisi hi (state is per-agent, not
 *   persisted to disk by this tool).
 * - Validation / merge / dedupe / parent sanitize / normalize order asal
 *   `TodoStore` ke hu-ba-hu.
 * - Handler JSON string lautata hai (tools/AGENTS.md).
 */
class TodoTool : ToolHandler {

    override val name: String = "todo_list"

    override val toolsets: Set<String> = setOf(Toolsets.TODO)

    override val description: String =
        "Track a task list for multi-step work (3+ steps). Use for complex tasks " +
            "with 3+ steps or when the user provides multiple tasks. " +
            "For 'all N items' tasks, enumerate every instance as its own checklist " +
            "item so none are silently dropped. " +
            "Call with no parameters to read the current list.\n" +
            "List order is priority. Only ONE item in_progress at a time. " +
            "Break large phases into subtasks via parent. " +
            "Mark an item completed only after the work is verified done, never " +
            "based on intent. If something fails, cancel it and add a revised " +
            "item. Always returns the full current list."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "todos": {
              "type": "array",
              "description": "Task items to write.",
              "items": {
                "type": "object",
                "properties": {
                  "id": {"type": "string"},
                  "content": {"type": "string", "description": "Task description"},
                  "status": {"type": "string", "enum": ["pending","in_progress","completed","cancelled"]},
                  "parent": {"type": "string", "description": "Optional id of another item, making this a nested subtask. Omit for top-level."}
                },
                "required": ["id","content","status"]
              }
            },
            "merge": {
              "type": "boolean",
              "description": "true: update existing items by id, add new ones. false (default): replace the entire list with a fresh plan.",
              "default": false
            },
            "session_id": {
              "type": "string",
              "description": "Session id to scope the todo list to (optional; defaults to a shared store)."
            }
          },
          "required": []
        }
    """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val sessionId = with(ToolJson) { args.string("session_id") } ?: DEFAULT_SESSION
        val store = stores.getOrPut(sessionId) { TodoStore() }
        val todosEl = args["todos"]
        val merge = with(ToolJson) { args.bool("merge") } ?: false

        val items: List<Map<String, String>>
        if (todosEl == null) {
            items = store.read()
        } else {
            val arr: JsonArray = try { todosEl.jsonArray } catch (e: Exception) {
                return ToolJson.error("todos must be a list, got ${todosEl::class.simpleName}")
            }
            val parsed = mutableListOf<Map<String, Any>>()
            for ((index, el) in arr.withIndex()) {
                val obj = try { el as? kotlinx.serialization.json.JsonObject } catch (e: Exception) { null }
                // Dict nahi hai (jaise number/string) — asal `_validate`
                // jaisa placeholder banta hai, poora write reject nahi hota.
                if (obj == null) { parsed.add(mapOf(TodoStore.INVALID_MARKER to index)); continue }
                val m = mutableMapOf<String, Any>()
                obj["id"]?.jsonPrimitive?.contentOrNull?.let { m["id"] = it }
                obj["content"]?.jsonPrimitive?.contentOrNull?.let { m["content"] = it }
                obj["status"]?.jsonPrimitive?.contentOrNull?.let { m["status"] = it }
                obj["parent"]?.jsonPrimitive?.contentOrNull?.let { m["parent"] = it }
                parsed.add(m)
            }
            try {
                items = store.write(parsed, merge)
            } catch (e: IllegalArgumentException) {
                return ToolJson.error(e.message ?: "invalid todo")
            } catch (e: Exception) {
                return ToolJson.error(e.message ?: "invalid todo")
            }
        }

        val summary = buildJsonObject {
            put("total", items.size)
            for (status in listOf("pending", "in_progress", "completed", "cancelled")) {
                put(status, items.count { it["status"] == status })
            }
        }
        val todosArr = buildJsonArray {
            for (item in items) {
                add(buildJsonObject {
                    put("id", item["id"] ?: "")
                    put("content", item["content"] ?: "")
                    put("status", item["status"] ?: "pending")
                    item["parent"]?.let { put("parent", it) }
                })
            }
        }
        return ToolJson.ok {
            put("todos", todosArr)
            put("revision", store.revision)
            put("summary", summary)
        }
    }

    companion object {
        const val DEFAULT_SESSION = "__default__"
        private val stores = ConcurrentHashMap<String, TodoStore>()

        fun storeFor(sessionId: String): TodoStore =
            stores.getOrPut(sessionId) { TodoStore() }

        fun formatForInjection(sessionId: String): String? =
            stores[sessionId]?.formatForInjection()
    }
}

// ------------------------------------------------------------------
// TodoStore — mirror of Python TodoStore
// ------------------------------------------------------------------

class TodoStore {
    private val items = mutableListOf<MutableMap<String, String>>()
    var revision: Int = 0
        private set

    fun read(): List<Map<String, String>> = items.map { it.toMap() }

    fun hasItems(): Boolean = items.isNotEmpty()

    fun write(todos: List<Map<String, Any>>, merge: Boolean = false): List<Map<String, String>> {
        val before = read().map { it.toMutableMap() }
        try {
            if (merge) merge(todos) else {
                items.clear()
                items.addAll(freshItems(todos))
            }
        } catch (e: IllegalArgumentException) {
            items.clear()
            items.addAll(before)
            throw e
        } catch (e: Exception) {
            items.clear()
            items.addAll(before)
            throw e
        }
        // trim
        while (items.size > MAX_TODO_ITEMS) items.removeAt(items.size - 1)
        sanitizeParents(items)
        if (items.map { it.toMap() } != before.map { it.toMap() }) revision += 1
        return read()
    }

    private fun freshItems(todos: List<Map<String, Any>>): List<MutableMap<String, String>> {
        val validated = dedupeById(todos).map { validate(it) }
        return normalizeOrder(validated).toMutableList()
    }

    private fun merge(todos: List<Map<String, Any>>) {
        val existing = LinkedHashMap<String, MutableMap<String, String>>()
        for (item in items) existing[item["id"] ?: ""] = item
        for (t in dedupeById(todos)) {
            val itemId = (t["id"] as? String)?.trim().orEmpty()
            if (itemId.isEmpty()) continue
            val cur = existing[itemId]
            if (cur == null) {
                val validated = validate(t)
                existing[validated["id"] ?: ""] = validated
                items.add(validated)
                continue
            }
            val content = (t["content"] as? String)?.trim()
            if (!content.isNullOrEmpty()) cur["content"] = capContent(content)
            val status = (t["status"] as? String)?.trim()?.lowercase()
            if (!status.isNullOrEmpty() && status in VALID_STATUSES) cur["status"] = status
            if (t.containsKey("parent")) {
                val parent = (t["parent"] as? String)?.trim().orEmpty()
                if (parent.isNotEmpty()) cur["parent"] = parent else cur.remove("parent")
            }
        }
        val rebuilt = LinkedHashMap<String, MutableMap<String, String>>()
        for (item in items) {
            val e = existing[item["id"] ?: ""]
            if (e != null) rebuilt[item["id"] ?: ""] = e
        }
        items.clear()
        items.addAll(normalizeOrder(rebuilt.values.toList()))
    }

    fun snapshot(): Map<String, Any> = mapOf("todos" to read(), "revision" to revision)

    fun restore(todos: List<Map<String, Any>>, revisionIn: Any = 0) {
        items.clear()
        items.addAll(freshItems(todos).take(MAX_TODO_ITEMS))
        revision = try { maxOf(0, (revisionIn as? Number)?.toInt() ?: revisionIn.toString().toIntOrNull() ?: 0) } catch (e: Exception) { 0 }
    }

    fun formatForInjection(): String? {
        if (items.isEmpty()) return null
        val children = LinkedHashMap<String, MutableList<MutableMap<String, String>>>()
        for (item in items) {
            val p = item["parent"]
            if (!p.isNullOrEmpty()) children.getOrPut(p) { mutableListOf() }.add(item)
        }
        val lines = mutableListOf(TODO_INJECTION_HEADER)
        fun render(item: MutableMap<String, String>, depth: Int, out: MutableList<String>): Boolean {
            val kidLines = mutableListOf<String>()
            var hasActiveKid = false
            for (kid in children[item["id"]] ?: emptyList()) {
                if (render(kid, depth + 1, kidLines)) hasActiveKid = true
            }
            val keep = item["status"] in ACTIVE_STATUSES || hasActiveKid
            if (keep) {
                val marker = STATUS_MARKERS[item["status"]] ?: "[?]"
                out.add("${"  ".repeat(depth)}- $marker ${item["id"]}. ${item["content"]} (${item["status"]})")
                out.addAll(kidLines)
            }
            return keep
        }
        for (item in items) {
            if (item["parent"].isNullOrEmpty()) render(item, 0, lines)
        }
        return if (lines.size > 1) lines.joinToString("\n") else null
    }

    companion object {
        const val MAX_TODO_CONTENT_CHARS = 4000
        const val MAX_TODO_ITEMS = 256
        val VALID_STATUSES = setOf("pending", "in_progress", "completed", "cancelled")
        val STATUS_MARKERS = mapOf("completed" to "[x]", "in_progress" to "[>]", "pending" to "[ ]", "cancelled" to "[~]")
        val ACTIVE_STATUSES = setOf("pending", "in_progress")
        const val TODO_INJECTION_HEADER = "[Your active task list was preserved across context compression]"

        /** Dict-nahi wale todo item ka nishan (asal `__invalid_{i}` key). */
        const val INVALID_MARKER = "__invalid__"

        fun capContent(content: String): String {
            val marker = "… [truncated]"
            return if (content.length > MAX_TODO_CONTENT_CHARS)
                content.substring(0, MAX_TODO_CONTENT_CHARS - marker.length) + marker
            else content
        }

        fun validate(item: Map<String, Any>): MutableMap<String, String> {
            // Dict nahi tha — asal `_validate` ka placeholder roop.
            if (item.containsKey(INVALID_MARKER)) {
                return mutableMapOf("id" to "?", "content" to "(invalid item)", "status" to "pending")
            }
            val itemId = (item["id"] as? String)?.trim().orEmpty().ifEmpty { "?" }
            val content = (item["content"] as? String)?.trim().orEmpty()
            if (content.isEmpty()) throw IllegalArgumentException("Todo item '$itemId' has empty or missing content. Each item must have a non-empty description.")
            val statusRaw = (item["status"] as? String)?.trim()?.lowercase().orEmpty()
            val status = if (statusRaw in VALID_STATUSES) statusRaw else "pending"
            val result = mutableMapOf("id" to itemId, "content" to capContent(content), "status" to status)
            val parent = (item["parent"] as? String)?.trim().orEmpty()
            if (parent.isNotEmpty() && parent != itemId) result["parent"] = parent
            return result
        }

        private fun sanitizeParents(items: MutableList<MutableMap<String, String>>) {
            val byId = items.associateBy { it["id"] ?: "" }
            for (item in items) {
                val p = item["parent"]
                if (!p.isNullOrEmpty() && byId[p] == null) item.remove("parent")
            }
            for (item in items) {
                val seen = mutableSetOf(item["id"] ?: "")
                var node: MutableMap<String, String>? = item
                while (node?.get("parent") != null) {
                    val parent = node!!["parent"]!!
                    if (parent in seen) { item.remove("parent"); break }
                    seen.add(parent)
                    node = byId[parent]
                }
            }
        }

        private fun dedupeById(todos: List<Map<String, Any>>): List<Map<String, Any>> {
            val lastIndex = LinkedHashMap<String, Int>()
            for (i in todos.indices) {
                val item = todos[i]
                // Dict-nahi wale items ka key har ek ke liye alag hota
                // hai (asal `__invalid_{i}`) — warna ve ek me mil jate.
                val key = if (item.containsKey(INVALID_MARKER)) {
                    "__invalid_${item[INVALID_MARKER]}"
                } else {
                    (item["id"] as? String)?.trim().orEmpty().ifEmpty { "?" }
                }
                lastIndex[key] = i
            }
            return lastIndex.values.sorted().map { todos[it] }
        }

        private fun normalizeOrder(items: List<MutableMap<String, String>>): List<MutableMap<String, String>> {
            val statuses = items.map { it["status"] ?: "" }
            if (items.any { !it["parent"].isNullOrEmpty() } || "in_progress" !in statuses) return items
            val activeIndex = statuses.indexOf("in_progress")
            if (activeIndex < 0 || "pending" !in statuses.subList(0, activeIndex)) return items
            val normalized = items.toMutableList()
            val pendingIdx = statuses.indexOf("pending")
            normalized.add(pendingIdx, normalized.removeAt(activeIndex))
            return normalized
        }
    }
}
