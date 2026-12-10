package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_show` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_show` — task ka
 * pura haal: row, parents, unsatisfied parents, children,
 * comments, aakhri 50 events, runs, aur wahi `worker_context`
 * string jo dispatcher spawn par deta hai.
 *
 * task_id na diya ho toh worker ka apna task; woh bhi na ho
 * toh asal jaisa hint jawab (error nahi).
 */
class KanbanShowTool : ToolHandler {

    override val name: String = "kanban_show"

    override val description: String =
        "Show a kanban task in full: row, parents, children, comments, recent events, runs, and the worker context string. Defaults to your own dispatcher-assigned task when task_id is omitted."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_show","description":"Show a kanban task in full: row, parents, children, comments, recent events, runs, and the worker context string. Defaults to your own dispatcher-assigned task when task_id is omitted.","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"board":{"type":"string","description":"Board slug. Omit for the active board."}}}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.ok {
                put("current_task", JsonNull)
                put(
                    "hint",
                    "No dispatcher-assigned task in this session, so there is no task to show by default. Call kanban_list to see task ids on the board, then kanban_show(task_id=<id>) for full state."
                )
            }
        val db = ctx.db
        val task = KanbanOps.getTask(db, tid)
            ?: return ToolJson.error("unknown task: $tid")
        val events = KanbanOps.listEvents(db, tid)
        return ToolJson.ok {
            put("task", with(KanbanToolSupport) { KanbanToolSupport.taskFields(task).toJsonElement() })
            put("parents", with(KanbanToolSupport) { db.parentIds(tid).toJsonElement() })
            put("unsatisfied_parents", with(KanbanToolSupport) {
                KanbanOps.unsatisfiedParents(db, tid).map { (id, status) -> mapOf("id" to id, "status" to status) }.toJsonElement()
            })
            put("children", with(KanbanToolSupport) { db.childIds(tid).toJsonElement() })
            put("comments", with(KanbanToolSupport) {
                KanbanOps.listComments(db, tid).map { c ->
                    mapOf(
                        "id" to c.id, "task_id" to c.taskId, "author" to c.author,
                        "body" to c.body, "created_at" to c.createdAt
                    )
                }.toJsonElement()
            })
            put("events", with(KanbanToolSupport) {
                events.takeLast(50).map { e ->
                    mapOf(
                        "id" to e.id, "kind" to e.kind,
                        "payload" to e.payload?.let { p -> com.hermes.agent.plugins.kanban.KanbanJson.dumpsCompact(p) },
                        "run_id" to e.runId, "created_at" to e.createdAt
                    )
                }.toJsonElement()
            })
            put("runs", with(KanbanToolSupport) {
                KanbanOps.listRuns(db, tid).map { r ->
                    mapOf(
                        "id" to r.id, "profile" to r.profile, "status" to r.status,
                        "outcome" to r.outcome, "summary" to r.summary, "error" to r.error,
                        "started_at" to r.startedAt, "ended_at" to r.endedAt
                    )
                }.toJsonElement()
            })
            put("worker_context", KanbanToolSupport.buildWorkerContext(db, tid))
        }
    }
}
