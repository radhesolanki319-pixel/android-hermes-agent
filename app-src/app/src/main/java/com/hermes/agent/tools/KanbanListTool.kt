package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanGraph
import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_list` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_list` — pehle
 * dependency recompute (asal: "Also recomputes ready tasks
 * before listing"), phir status/assignee/tenant filters,
 * compact rows, counts, aur truncated jhanda. Limit default
 * 50, max 200.
 */
class KanbanListTool : ToolHandler {

    override val name: String = "kanban_list"

    override val description: String =
        "List tasks on the kanban board with optional filters. Returns compact task summaries plus per-status counts. Recomputes ready tasks (dependency promotion) before listing."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_list","description":"List tasks on the kanban board with optional filters. Returns compact task summaries plus per-status counts. Recomputes ready tasks (dependency promotion) before listing.","parameters":{"type":"object","properties":{"status":{"type":"string","description":"Filter by status: triage, todo, ready, running, blocked, review, done, archived, scheduled."},"assignee":{"type":"string","description":"Filter by assignee profile name."},"tenant":{"type":"string","description":"Filter by tenant."},"include_archived":{"type":"boolean","description":"Include archived tasks. Default false."},"limit":{"type":"integer","description":"Max tasks to return (default 50, max 200). A truncated flag in the response signals more exist."},"board":{"type":"string","description":"Board slug. Omit for the active board."}}}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val db = ctx.db
        val now = ctx.nowSec()
        KanbanGraph.recomputeReady(db.graphDb(), clock = { now })
        val status = with(ToolJson) { args.string("status") }?.takeIf { it.isNotBlank() }
        val assignee = with(ToolJson) { args.string("assignee") }?.takeIf { it.isNotBlank() }
        val tenant = with(ToolJson) { args.string("tenant") }?.takeIf { it.isNotBlank() }
        val includeArchived = with(ToolJson) { args.boolean("include_archived") } ?: false
        val limit = ((with(ToolJson) { args.int("limit") } ?: 50).coerceIn(1, 200))
        val filtered = KanbanOps.listTasks(db, status = status, assignee = assignee, tenant = tenant, limit = 100_000)
            .filter { t -> includeArchived || t.status != "archived" }
        val counts = filtered.groupingBy { it.status }.eachCount()
        val rows = filtered.take(limit)
        return ToolJson.ok {
            put("tasks", with(KanbanToolSupport) {
                rows.map { KanbanToolSupport.taskSummary(it, db) }.toJsonElement()
            })
            put("counts", with(KanbanToolSupport) { counts.toJsonElement() })
            put("total", filtered.size)
            put("truncated", filtered.size > limit)
            put("limit", limit)
        }
    }
}
