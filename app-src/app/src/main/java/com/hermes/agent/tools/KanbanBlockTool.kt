package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanLifecycle
import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_block` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_block` — reason
 * zaroori; kind (dependency/needs_input/capability/transient)
 * ke hisaab se dispatcher routing karta hai (dependency block
 * parent ban jata hai, needs_input parent + review card,
 * capability dusre profile ko reassign, transient khud
 * recover). Teesri baar wahi wajah -> asal jaisa parked
 * (archived) + circuit-breaker note.
 */
class KanbanBlockTool : ToolHandler {

    override val name: String = "kanban_block"

    override val description: String =
        "Mark a kanban task as blocked. Requires a reason so the dispatcher or a human can unblock it. kind routes the recovery: dependency (default; spawns a parent task), needs_input (parent + review card), capability (reassign), transient (self-recovers)."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_block","description":"Mark a kanban task as blocked. Requires a reason so the dispatcher or a human can unblock it. kind routes the recovery: dependency (default; spawns a parent task), needs_input (parent + review card), capability (reassign), transient (self-recovers).","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"reason":{"type":"string","description":"Why the task is blocked (required)."},"kind":{"type":"string","enum":["dependency","needs_input","capability","transient"],"description":"Block kind for dispatcher routing. Default dependency."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["reason"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.error("task_id is required (no dispatcher-assigned task in this session)")
        KanbanToolSupport.workerGuard(ctx, name, tid)?.let { return ToolJson.error(it) }
        val reason = with(ToolJson) { args.string("reason") }?.trim()
        if (reason.isNullOrEmpty()) return ToolJson.error("reason is required")
        val kind = with(ToolJson) { args.string("kind") }?.takeIf { it.isNotBlank() } ?: "dependency"
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        val expectedRun = if (tid == ctx.ownTaskId) ctx.ownRunId else null
        val routed = try {
            KanbanLifecycle.blockTask(db, tid, reason, kind = kind, expectedRunId = expectedRun, nowSec = ctx.nowSec())
        } catch (e: IllegalArgumentException) {
            return ToolJson.error(e.message ?: "block failed")
        }
        if (!routed) return ToolJson.error("task is not in a blockable state (or its claim changed)")
        val landed = KanbanOps.getTask(db, tid)
        return ToolJson.ok {
            put("task_id", tid)
            put("status", landed?.status ?: "blocked")
            put("kind", kind)
        }
    }
}
