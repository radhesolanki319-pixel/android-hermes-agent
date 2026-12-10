package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_comment` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_comment` —
 * task par comment (author = current profile); asal
 * `add_comment` ki tarah `commented` event bhi judta hai.
 */
class KanbanCommentTool : ToolHandler {

    override val name: String = "kanban_comment"

    override val description: String =
        "Add a comment to a kanban task. Use for progress updates, questions, or handoff notes that other workers and humans should see."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_comment","description":"Add a comment to a kanban task. Use for progress updates, questions, or handoff notes that other workers and humans should see.","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"body":{"type":"string","description":"Comment text (required)."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["body"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.error("task_id is required (no dispatcher-assigned task in this session)")
        val body = with(ToolJson) { args.string("body") }
        if (body.isNullOrBlank()) return ToolJson.error("body is required")
        val db = ctx.db
        return try {
            val id = KanbanOps.addComment(db, tid, author = ctx.author, body = body, nowSec = ctx.nowSec())
            ToolJson.ok {
                put("comment_id", id)
                put("task_id", tid)
            }
        } catch (e: IllegalArgumentException) {
            ToolJson.error(e.message ?: "comment failed")
        }
    }
}
