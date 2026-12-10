package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanLifecycle
import com.hermes.agent.plugins.kanban.KanbanOps
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_request_review` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_request_review`
 * — kaam khatm karke `review` me park karo (done nahi):
 * artifacts pehle stage hote hain (ghoshit file missing ho
 * toh radd), reviewer diya ho toh task usi ko reassign hoti
 * hai, phir status `review` + `review_requested` event.
 */
class KanbanRequestReviewTool : ToolHandler {

    override val name: String = "kanban_request_review"

    override val description: String =
        "Finish work on a kanban task and hand it off for review instead of marking it done. The task moves to review status; the reviewer approves (-> done) or requests changes (-> running again). Optionally reassign to a specific reviewer profile first."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_request_review","description":"Finish work on a kanban task and hand it off for review instead of marking it done. The task moves to review status; the reviewer approves (-> done) or requests changes (-> running again). Optionally reassign to a specific reviewer profile first.","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"summary":{"type":"string","description":"What was done; shown to the reviewer (required)."},"reviewer":{"type":"string","description":"Profile name to review the work. Reassigns the task to that profile first when given."},"artifacts":{"type":"array","items":{"type":"string"},"description":"File paths to preserve as task attachments before the handoff. A declared artifact that does not exist refuses the request."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["summary"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.error("task_id is required (no dispatcher-assigned task in this session)")
        KanbanToolSupport.workerGuard(ctx, name, tid)?.let { return ToolJson.error(it) }
        val summary = with(ToolJson) { args.string("summary") }?.trim()
        if (summary.isNullOrEmpty()) return ToolJson.error("summary is required")
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        val artifacts = with(ToolJson) { args.strings("artifacts") }.map { File(it) }
        val missing = artifacts.firstOrNull { !it.isFile }
        if (missing != null) {
            return ToolJson.error("declared artifact not found: ${missing.path}; review request refused")
        }
        if (artifacts.isNotEmpty() && ctx.attachmentsRoot == null) {
            return ToolJson.error("attachments storage is not wired; cannot preserve artifacts")
        }
        return try {
            for (f in artifacts) {
                val dir = File(ctx.attachmentsRoot, tid).apply { mkdirs() }
                val dest = KanbanToolSupport.collisionFreePath(dir, f.name)
                f.copyTo(dest, overwrite = false)
                KanbanOps.addAttachment(
                    db, tid,
                    filename = f.name,
                    storedPath = dest.absolutePath,
                    contentType = null,
                    size = dest.length(),
                    uploadedBy = ctx.author,
                    nowSec = ctx.nowSec()
                )
            }
            val reviewer = with(ToolJson) { args.string("reviewer") }?.trim()?.takeIf { it.isNotEmpty() }
            val expectedRun = if (tid == ctx.ownTaskId) ctx.ownRunId else null
            val ok = KanbanLifecycle.requestReview(
                db, tid,
                summary = summary,
                reviewer = reviewer,
                expectedRunId = expectedRun,
                nowSec = ctx.nowSec()
            )
            if (!ok) return ToolJson.error("task is not in a reviewable state (or its claim changed)")
            val landed = KanbanOps.getTask(db, tid)
            ToolJson.ok {
                put("task_id", tid)
                put("status", landed?.status ?: "review")
                put("artifacts_staged", artifacts.size)
                if (reviewer != null) put("reviewer", reviewer)
            }
        } catch (e: IllegalStateException) {
            ToolJson.error(e.message ?: "review request refused")
        } catch (e: IllegalArgumentException) {
            ToolJson.error(e.message ?: "review request failed")
        }
    }
}
