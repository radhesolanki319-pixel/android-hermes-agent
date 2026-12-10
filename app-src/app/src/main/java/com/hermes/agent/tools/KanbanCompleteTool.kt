package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanLifecycle
import com.hermes.agent.plugins.kanban.KanbanOps
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_complete` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_complete` —
 * task_ids ek ya zyada; artifacts diye hon toh har file
 * pehle sach me honi chahiye (asal: ghoshit artifact missing
 * ho toh completion radd), phir woh task ke attachment ke
 * roop me stage hoti hai. created_cards woh task ids hain jo
 * worker ne kaam ke dauraan kanban_create se banaye — kernel
 * unka sach me hona verify karta hai (asal ka hallucination
 * gate: jhoota card id completion rok deta hai).
 * task_id na diya ho toh worker ka apna task (asal
 * `_worker_guard` jaisa). PR-acceptance gate
 * (completion_contract) dispatcher/caller star par
 * KanbanPrAcceptance se judta hai — kernel ka complete_task
 * CAS yahi rehta hai.
 */
class KanbanCompleteTool : ToolHandler {

    override val name: String = "kanban_complete"

    override val description: String =
        "Mark one or more kanban tasks as completed. Optionally include a summary of the work done, arbitrary metadata, artifact file paths to preserve as task attachments, and follow-up tasks to create (created_cards)."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_complete","description":"Mark one or more kanban tasks as completed. Optionally include a summary of the work done, arbitrary metadata, artifact file paths to preserve as task attachments, and follow-up tasks to create (created_cards).","parameters":{"type":"object","properties":{"task_ids":{"type":"array","items":{"type":"string"},"description":"Task ids to complete. Use this OR task_id."},"task_id":{"type":"string","description":"Single task id to complete. Use this OR task_ids."},"summary":{"type":"string","description":"Human-readable summary of the work done (handed to child tasks as context)."},"result":{"type":"string","description":"Short result text."},"metadata":{"type":"object","description":"Arbitrary structured metadata stored on the completion run."},"artifacts":{"type":"array","items":{"type":"string"},"description":"File paths to preserve as task attachments before completing. A declared artifact that does not exist refuses the completion."},"created_cards":{"type":"array","items":{"type":"string"},"description":"Ids of follow-up tasks you created with kanban_create during this task. The kernel verifies each id really exists; a phantom id blocks the completion."},"board":{"type":"string","description":"Board slug. Omit for the active board."}}}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val ids = buildList {
            with(ToolJson) { args.string("task_id") }?.takeIf { it.isNotBlank() }?.let { add(it.trim()) }
            addAll(with(ToolJson) { args.strings("task_ids") }.map { it.trim() }.filter { it.isNotEmpty() })
        }.distinct().ifEmpty { listOfNotNull(ctx.ownTaskId) }
        if (ids.isEmpty()) {
            return ToolJson.error("task_id or task_ids is required (no dispatcher-assigned task in this session)")
        }
        val db = ctx.db
        val summary = with(ToolJson) { args.string("summary") }
        val result = with(ToolJson) { args.string("result") }
        val metadata = (args["metadata"] as? JsonObject)?.toAnyMap()
        val artifacts = with(ToolJson) { args.strings("artifacts") }
        // Asal: created_cards = worker ke banaye hue card ids (kernel verify karta hai).
        val createdIds = with(ToolJson) { args.strings("created_cards") }.map { it.trim() }.filter { it.isNotEmpty() }

        val completed = mutableListOf<Map<String, Any?>>()
        val failed = mutableListOf<Map<String, Any?>>()
        for (tid in ids) {
            val guardError = KanbanToolSupport.workerGuard(ctx, name, tid)
            if (guardError != null) {
                failed.add(mapOf("task_id" to tid, "error" to guardError))
                continue
            }
            val task = KanbanOps.getTask(db, tid)
            if (task == null) {
                failed.add(mapOf("task_id" to tid, "error" to "unknown task: $tid"))
                continue
            }
            // Artifact pehle verify: ek bhi missing -> is task ki completion radd.
            val artifactFiles = artifacts.map { File(it) }
            val missing = artifactFiles.firstOrNull { !it.isFile }
            if (missing != null) {
                failed.add(
                    mapOf(
                        "task_id" to tid,
                        "error" to "declared artifact not found: ${missing.path}; completion refused"
                    )
                )
                continue
            }
            if (artifactFiles.isNotEmpty() && ctx.attachmentsRoot == null) {
                failed.add(mapOf("task_id" to tid, "error" to "attachments storage is not wired; cannot preserve artifacts"))
                continue
            }
            try {
                for (f in artifactFiles) {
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
                val expectedRun = if (tid == ctx.ownTaskId) ctx.ownRunId else null
                val ok = KanbanLifecycle.completeTask(
                    db, tid,
                    result = result,
                    summary = summary,
                    metadata = metadata,
                    createdCards = createdIds.ifEmpty { null },
                    expectedRunId = expectedRun,
                    nowSec = ctx.nowSec()
                )
                if (!ok) {
                    failed.add(mapOf("task_id" to tid, "error" to "task is not in a completable state (or its claim changed)"))
                    continue
                }
                val landed = KanbanOps.getTask(db, tid)
                completed.add(
                    mapOf(
                        "task_id" to tid,
                        "status" to (landed?.status ?: "done"),
                        "artifacts_staged" to artifactFiles.size
                    )
                )
            } catch (e: IllegalStateException) {
                failed.add(mapOf("task_id" to tid, "error" to (e.message ?: "completion refused")))
            } catch (e: IllegalArgumentException) {
                failed.add(mapOf("task_id" to tid, "error" to (e.message ?: "completion failed")))
            }
        }

        if (completed.isEmpty() && failed.isNotEmpty()) {
            return ToolJson.error(failed.joinToString("; ") { "${it["task_id"]}: ${it["error"]}" })
        }
        return ToolJson.ok {
            put("completed", with(KanbanToolSupport) { completed.toJsonElement() })
            if (failed.isNotEmpty()) put("failed", with(KanbanToolSupport) { failed.toJsonElement() })
            if (createdIds.isNotEmpty()) put("created_cards", with(KanbanToolSupport) { createdIds.toJsonElement() })
        }
    }
}
