package com.hermes.agent.memory

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `memory` tool — FINAL_PLAN Kadam 4.
 *
 * Asal roop: `tools/memory_tool.py` (registry.register, line 449) +
 * `tools/memory_tool_store.py` ka MemoryStore. Model isse yaadein
 * padhta/likhta hai: add / replace / remove / batch (operations).
 * Har call JSON string wapas deti hai (tools/AGENTS.md ka niyam).
 *
 * Actions:
 * - add: nayi entry jodo (target memory/user; default memory).
 * - replace: old_text se entry dhoondh kar poori entry badlo.
 * - remove: old_text se entry hatao.
 * - batch: operations ki list ek saath, all-or-nothing.
 * - resolve_batch (dry-run): bina likhe jaanch — staged approval
 *   ke liye (Kadam 5 ka ApprovalGate isse istemal karega).
 *
 * Write-approval gate: asal config me `memory.write_approval`
 * default false hai — isiliye yaha likhai seedha hoti hai. Kadam 5
 * ka ApprovalGate aane par staged path (resolve + approve/reject)
 * yahi se judenge; tab tak koi approval dialog nahi.
 */
class MemoryTool(private val memoryManager: MemoryManager) : ToolHandler {

    override val name: String = "memory"

    override val toolsets: Set<String> = setOf(Toolsets.MEMORY)

    override val description: String =
        "Persistent memory across sessions (personal notes + user profile). " +
            "Actions: add, replace, remove, batch. Targets: 'memory' (agent's notes) or " +
            "'user' (user profile). Save only durable facts that apply to every session; " +
            "task-specific knowledge belongs in skills, not here."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["add", "replace", "remove", "batch", "resolve_batch"],
              "description": "What to do. Use 'batch' to free space and add in one call."
            },
            "target": {
              "type": "string",
              "enum": ["memory", "user"],
              "description": "'memory' for the agent's notes, 'user' for the user profile. Default 'memory'."
            },
            "content": {
              "type": "string",
              "description": "The COMPLETE new entry for add/replace (a declarative fact, not an instruction)."
            },
            "old_text": {
              "type": "string",
              "description": "A short unique substring of the entry to replace/remove, copied verbatim."
            },
            "operations": {
              "type": "array",
              "items": {
                "type": "object",
                "properties": {
                  "action": {"type": "string", "enum": ["add", "replace", "remove"]},
                  "content": {"type": "string"},
                  "old_text": {"type": "string"}
                }
              },
              "description": "For action='batch' or 'resolve_batch': the operations to apply atomically."
            }
          },
          "required": ["action"]
        }
    """.trimIndent()

    /** Memory hamesha uplabdh hai — store app ke andar hi hai. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val store = memoryManager.memoryStore()
        return try {
            val args = Json.parseToJsonElement(argsJson).jsonObject
            val action = args["action"]?.jsonPrimitive?.contentOrNull
            val target = MemoryTarget.fromName(args["target"]?.jsonPrimitive?.contentOrNull)
            if (!store.targetEnabled(target)) {
                return errorJson("target '$target' is disabled")
            }
            val result = when (action) {
                "add" -> store.add(
                    target,
                    args["content"]?.jsonPrimitive?.contentOrNull ?: ""
                )
                "replace" -> store.replace(
                    target,
                    args["old_text"]?.jsonPrimitive?.contentOrNull ?: "",
                    args["content"]?.jsonPrimitive?.contentOrNull
                        ?: args["new_text"]?.jsonPrimitive?.contentOrNull ?: ""
                )
                "remove" -> store.remove(
                    target,
                    args["old_text"]?.jsonPrimitive?.contentOrNull ?: ""
                )
                "batch" -> store.applyBatch(target, parseOperations(args))
                "resolve_batch" -> store.resolveBatchEntries(target, parseOperations(args))
                null -> return errorJson(
                    "Missing required parameter: provide 'action' (add/replace/remove) " +
                        "or 'operations' for a batch."
                )
                else -> return errorJson("Unknown action '$action'. Use add, replace, remove, or batch.")
            }
            if (result.success) {
                try {
                    notifyWrite(action, target, args, result)
                } catch (e: Exception) {
                    // Mirror best-effort hai — likhai ka natija nahi badalta.
                }
            }
            resultJson(result)
        } catch (e: Exception) {
            errorJson("memory tool fail: ${e.message ?: e::class.simpleName}")
        }
    }

    /**
     * §3 contract: safal likhai ka aaina bahari memory provider
     * ko (MemoryManager.notifyMemoryWrite — asal `on_memory_write`;
     * mirror sirf external provider ko jata hai). Dry-run
     * (resolve_batch) par khabar NAHI jati — asal bhi asal likhai
     * par hi bhejta hai. Batch me har operation ki alag khabar,
     * purani entry result ke per-op maps se (1-based op number).
     */
    private fun notifyWrite(
        action: String?,
        target: MemoryTarget,
        args: JsonObject,
        result: MemoryOpResult
    ) {
        when (action) {
            "add" -> memoryManager.notifyMemoryWrite(
                "add", target,
                args["content"]?.jsonPrimitive?.contentOrNull ?: ""
            )
            "replace" -> memoryManager.notifyMemoryWrite(
                "replace", target,
                args["content"]?.jsonPrimitive?.contentOrNull
                    ?: args["new_text"]?.jsonPrimitive?.contentOrNull ?: "",
                previousContent = result.replacedEntries?.values?.firstOrNull()
            )
            "remove" -> memoryManager.notifyMemoryWrite(
                "remove", target, "",
                previousContent = result.removedEntries?.values?.firstOrNull()
            )
            "batch" -> {
                val ops = parseOperations(args)
                for ((i, op) in ops.withIndex()) {
                    val previous = result.replacedEntries?.get(i + 1)
                        ?: result.removedEntries?.get(i + 1)
                    memoryManager.notifyMemoryWrite(op.action, target, op.content, previous)
                }
            }
        }
    }

    private fun parseOperations(args: JsonObject): List<MemoryStore.BatchOp> {
        val ops = args["operations"]?.jsonArray ?: return emptyList()
        return ops.mapNotNull { element ->
            val obj = try { element.jsonObject } catch (e: Exception) { return@mapNotNull null }
            MemoryStore.BatchOp(
                action = obj["action"]?.jsonPrimitive?.contentOrNull ?: "",
                content = obj["content"]?.jsonPrimitive?.contentOrNull
                    ?: obj["new_text"]?.jsonPrimitive?.contentOrNull ?: "",
                oldText = obj["old_text"]?.jsonPrimitive?.contentOrNull ?: "",
                matchedEntry = obj["matched_entry"]?.jsonPrimitive?.contentOrNull
            )
        }
    }

    private fun resultJson(result: MemoryOpResult): String {
        val obj = buildJsonObject {
            put("success", result.success)
            if (result.done) put("done", true)
            result.target?.let { put("target", it.name.lowercase()) }
            result.message?.let { put("message", it) }
            result.error?.let { put("error", it) }
            result.usage?.let { put("usage", it) }
            put("entry_count", result.entryCount)
            result.currentEntries?.let { entries ->
                put("current_entries", kotlinx.serialization.json.JsonArray(entries.map { JsonPrimitive(it) }))
            }
            result.closestEntries?.let { entries ->
                put("closest_entries", kotlinx.serialization.json.JsonArray(entries.map { JsonPrimitive(it) }))
            }
            result.replacedEntries?.let { map ->
                put("replaced_entries", buildJsonObject {
                    for ((k, v) in map) put(k.toString(), v)
                })
            }
            result.removedEntries?.let { map ->
                put("removed_entries", buildJsonObject {
                    for ((k, v) in map) put(k.toString(), v)
                })
            }
            result.driftBackup?.let { put("drift_backup", it) }
            if (result.success) {
                put("note", "Write saved. This update is complete — do not repeat it.")
            }
        }
        return Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), obj)
    }

    private fun errorJson(message: String): String = buildJsonObject {
        put("success", false)
        put("error", message)
    }.let { Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), it) }
}
