package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanLifecycle
import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_schedule` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_schedule` —
 * kaam abhi pura nahi par rukawat bhi nahi: task `scheduled`
 * me park hoti hai (run khatm, koi claim nahi); dispatcher
 * use khud wapas `ready` me daalta hai jab uska samay aaye
 * ya koi use haath se promote kare.
 */
class KanbanScheduleTool : ToolHandler {

    override val name: String = "kanban_schedule"

    override val description: String =
        "Park a kanban task in scheduled status: work is not done and not blocked; the dispatcher re-queues it later (or it can be promoted manually). Optional reason is recorded on the run."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_schedule","description":"Park a kanban task in scheduled status: work is not done and not blocked; the dispatcher re-queues it later (or it can be promoted manually). Optional reason is recorded on the run.","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"reason":{"type":"string","description":"Why the task is being parked (recorded on the run)."},"board":{"type":"string","description":"Board slug. Omit for the active board."}}}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.error("task_id is required (no dispatcher-assigned task in this session)")
        KanbanToolSupport.workerGuard(ctx, name, tid)?.let { return ToolJson.error(it) }
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        val expectedRun = if (tid == ctx.ownTaskId) ctx.ownRunId else null
        val ok = KanbanLifecycle.scheduleTask(
            db, tid,
            reason = with(ToolJson) { args.string("reason") },
            expectedRunId = expectedRun,
            nowSec = ctx.nowSec()
        )
        if (!ok) return ToolJson.error("task is not in a schedulable state (or its claim changed)")
        val landed = KanbanOps.getTask(db, tid)
        return ToolJson.ok {
            put("task_id", tid)
            put("status", landed?.status ?: "scheduled")
        }
    }
}
