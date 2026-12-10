package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanLifecycle
import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_unblock` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_unblock` —
 * blocked task ko wapas queue me (parents pure hon toh
 * `ready`, warna `todo`); block ki wajah saaf hoti hai aur
 * `unblocked` event judta hai.
 */
class KanbanUnblockTool : ToolHandler {

    override val name: String = "kanban_unblock"

    override val description: String =
        "Unblock a kanban task, returning it to the queue (ready when its dependencies are satisfied, todo otherwise)."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_unblock","description":"Unblock a kanban task, returning it to the queue (ready when its dependencies are satisfied, todo otherwise).","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>) to unblock."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["task_id"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = with(ToolJson) { args.string("task_id") }?.trim()
        if (tid.isNullOrEmpty()) return ToolJson.error("task_id is required")
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        val ok = KanbanLifecycle.unblockTask(db, tid, nowSec = ctx.nowSec())
        if (!ok) return ToolJson.error("task is not blocked")
        val landed = KanbanOps.getTask(db, tid)
        return ToolJson.ok {
            put("task_id", tid)
            put("status", landed?.status ?: "ready")
        }
    }
}
