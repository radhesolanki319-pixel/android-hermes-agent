package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanLifecycle
import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_request_changes` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py`
 * `_handle_request_changes` — reviewer ka "yeh theek nahi,
 * dobara karo": review me atki task wapas `running` (reason
 * run par `changes_requested` outcome ke saath likha jata
 * hai; agla claim usi reason ko worker context me dega).
 */
class KanbanRequestChangesTool : ToolHandler {

    override val name: String = "kanban_request_changes"

    override val description: String =
        "Reject a kanban task that is in review and send it back for more work. The task returns to running and the reason is recorded on the run (and surfaced to the next worker via its context)."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_request_changes","description":"Reject a kanban task that is in review and send it back for more work. The task returns to running and the reason is recorded on the run (and surfaced to the next worker via its context).","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>) currently in review."},"reason":{"type":"string","description":"What needs to change (required)."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["reason"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = with(ToolJson) { args.string("task_id") }?.trim()
        if (tid.isNullOrEmpty()) return ToolJson.error("task_id is required")
        val reason = with(ToolJson) { args.string("reason") }?.trim()
        if (reason.isNullOrEmpty()) return ToolJson.error("reason is required")
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        val ok = KanbanLifecycle.requestChanges(db, tid, reason, reviewer = ctx.author, nowSec = ctx.nowSec())
        if (!ok) return ToolJson.error("task is not in review")
        val landed = KanbanOps.getTask(db, tid)
        return ToolJson.ok {
            put("task_id", tid)
            put("status", landed?.status ?: "running")
        }
    }
}
