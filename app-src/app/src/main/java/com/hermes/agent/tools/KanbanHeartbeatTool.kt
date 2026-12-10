package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanDispatch
import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_heartbeat` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_heartbeat` —
 * lambi chal rahi task ka "main zinda hu" signal: `heartbeat`
 * event + task ka last_heartbeat_at update, taaki dispatcher
 * ka stale-claim reaper ise reclaim na kare.
 */
class KanbanHeartbeatTool : ToolHandler {

    override val name: String = "kanban_heartbeat"

    override val description: String =
        "Send a heartbeat for a running kanban task to signal liveness and prevent stale-claim reaping. Call periodically during long-running work (every minute or so is typical). Optional note is recorded with the heartbeat."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_heartbeat","description":"Send a heartbeat for a running kanban task to signal liveness and prevent stale-claim reaping. Call periodically during long-running work (every minute or so is typical). Optional note is recorded with the heartbeat.","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"note":{"type":"string","description":"Optional progress note recorded with the heartbeat."},"board":{"type":"string","description":"Board slug. Omit for the active board."}}}}"""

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
        val now = ctx.nowSec()
        KanbanDispatch.heartbeatWorker(db, tid, note = with(ToolJson) { args.string("note") }, nowSec = now)
        return ToolJson.ok {
            put("task_id", tid)
            put("heartbeat_at", now)
        }
    }
}
