package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanOps.KanbanOpsDb

/**
 * Kanban swarm — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_swarm.py`. Ek planning root
 * (turant complete — shared blackboard + audit anchor), uske
 * neeche parallel workers, phir ek verifier (saare workers par
 * wait), phir synthesizer (verifier par wait). Blackboard = root
 * par `[swarm:blackboard] ` prefix wale structured comments;
 * naye comments purani values ko jeette hain.
 */
object KanbanSwarm {

    const val BLACKBOARD_PREFIX: String = "[swarm:blackboard] "

    data class SwarmWorkerSpec(
        val profile: String,
        val title: String,
        val body: String,
        val skills: List<String> = emptyList(),
        val priority: Long = 0,
        val maxRuntimeSeconds: Long? = null
    )

    data class SwarmCreated(
        val rootId: String,
        val workerIds: List<String>,
        val verifierId: String,
        val synthesizerId: String
    ) {
        fun asDict(): Map<String, Any?> = linkedMapOf(
            "root_id" to rootId,
            "worker_ids" to workerIds,
            "verifier_id" to verifierId,
            "synthesizer_id" to synthesizerId
        )
    }

    private fun requireText(value: String?, field: String): String {
        val text = (value ?: "").trim()
        if (text.isEmpty()) throw IllegalArgumentException("$field is required")
        return text
    }

    /** Asal `_swarm_context`: har swarm card ke body ke aakhir me judne wala protocol hissa. */
    fun swarmContext(rootId: String, goal: String): String =
        "\n\n## Swarm protocol\n- Swarm root / shared blackboard: `$rootId`.\n" +
            "- Read sibling/parent handoffs from Kanban context before working.\n" +
            "- Put machine-readable facts in completion metadata.\n" +
            "- Put cross-worker notes on the root task using structured comments.\n" +
            "- Goal: ${goal.trim()}\n"

    /**
     * Asal `create_swarm`: poora graph ek txn me; root blocked
     * banta hai, phir inline complete hota hai taaki workers turant
     * dispatchable hon. Idempotency: purana root mile toh uski
     * topology blackboard se padh kar wapas.
     */
    fun createSwarm(
        db: KanbanOpsDb,
        goal: String,
        workers: List<SwarmWorkerSpec>,
        verifierAssignee: String,
        synthesizerAssignee: String,
        rootTitle: String? = null,
        verifierTitle: String = "Verify swarm outputs",
        synthesizerTitle: String = "Synthesize swarm outputs",
        tenant: String? = null,
        createdBy: String = "swarm-orchestrator",
        workspaceKind: String? = null,
        workspacePath: String? = null,
        priority: Long = 0,
        idempotencyKey: String? = null,
        nowSec: Long = System.currentTimeMillis() / 1000,
        newId: () -> String = { KanbanGraph.newTaskId() }
    ): SwarmCreated {
        val cleanGoal = requireText(goal, "goal")
        val verifier = requireText(verifierAssignee, "verifier_assignee")
        val synthesizer = requireText(synthesizerAssignee, "synthesizer_assignee")
        if (workers.isEmpty()) throw IllegalArgumentException("at least one worker is required")
        workers.forEachIndexed { i, spec ->
            requireText(spec.profile, "workers[${i + 1}].profile")
            requireText(spec.title, "workers[${i + 1}].title")
        }
        var activated = false
        val created = db.writeTxn {
            val rootId = KanbanOps.createTask(
                db,
                title = rootTitle ?: "Swarm: " + cleanGoal.lineSequence().first().take(80),
                body = "Kanban Swarm v1 planning/root card. This card is completed " +
                    "immediately so parallel workers can start while it remains the " +
                    "shared blackboard and audit anchor.\n\nGoal:\n$cleanGoal",
                assignee = createdBy,
                createdBy = createdBy,
                workspaceKind = workspaceKind,
                workspacePath = workspacePath,
                tenant = tenant,
                priority = priority,
                idempotencyKey = idempotencyKey,
                initialStatus = "blocked",
                nowSec = nowSec,
                newId = newId
            )
            // Idempotent dobara-bulaav: topology blackboard se.
            val existing = latestBlackboard(db, rootId)["topology"] as? Map<*, *>
            if (existing != null) {
                val wIds = (existing["worker_ids"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                val vId = existing["verifier_id"] as? String
                val sId = existing["synthesizer_id"] as? String
                if (wIds.isNotEmpty() && vId != null && sId != null) {
                    return@writeTxn SwarmCreated(rootId, wIds, vId, sId)
                }
            }
            val contextSuffix = swarmContext(rootId, cleanGoal)
            val workerIds = workers.map { spec ->
                KanbanOps.createTask(
                    db,
                    title = spec.title,
                    body = spec.body + contextSuffix,
                    assignee = spec.profile,
                    createdBy = createdBy,
                    workspaceKind = workspaceKind,
                    workspacePath = workspacePath,
                    tenant = tenant,
                    priority = if (spec.priority != 0L) spec.priority else priority,
                    parents = listOf(rootId),
                    skills = spec.skills.ifEmpty { null },
                    maxRuntimeSeconds = spec.maxRuntimeSeconds,
                    nowSec = nowSec,
                    newId = newId
                )
            }
            val verifierId = KanbanOps.createTask(
                db,
                title = verifierTitle,
                body = "Review every worker handoff and blackboard update. Gate the swarm: " +
                    "complete only with metadata {\"gate\": \"pass\"} when evidence is " +
                    "sufficient; otherwise block with exact missing work." + contextSuffix,
                assignee = verifier,
                createdBy = createdBy,
                workspaceKind = workspaceKind,
                workspacePath = workspacePath,
                tenant = tenant,
                priority = priority,
                parents = workerIds,
                skills = listOf("requesting-code-review"),
                nowSec = nowSec,
                newId = newId
            )
            val synthesizerId = KanbanOps.createTask(
                db,
                title = synthesizerTitle,
                body = "Synthesize the verified worker outputs into the final deliverable. " +
                    "Do not start until the verifier has passed the gate." + contextSuffix,
                assignee = synthesizer,
                createdBy = createdBy,
                workspaceKind = workspaceKind,
                workspacePath = workspacePath,
                tenant = tenant,
                priority = priority,
                parents = listOf(verifierId),
                skills = listOf("humanizer"),
                nowSec = nowSec,
                newId = newId
            )
            val swarm = SwarmCreated(rootId, workerIds, verifierId, synthesizerId)
            postBlackboardUpdate(
                db, rootId, createdBy, "topology",
                swarm.asDict() + ("goal" to cleanGoal), nowSec
            )
            // Root ko inline complete karo (asal _activate_root_inline).
            val rootRow = db.taskRow(rootId)
            if (rootRow != null && KanbanTasks.optText(rootRow, "status") == "blocked") {
                val summary = "Swarm topology planned; root remains the shared blackboard."
                val changed = db.updateTaskWhere(
                    rootId,
                    linkedMapOf(
                        "status" to "done",
                        "completed_at" to nowSec,
                        "claim_lock" to null,
                        "claim_expires" to null,
                        "worker_pid" to null
                    ),
                    statusIn = listOf("blocked")
                )
                if (changed == 1) {
                    val runId = KanbanLifecycle.synthesizeEndedRun(
                        db, rootId, "completed", "done", summary, null,
                        mapOf(
                            "kind" to "kanban_swarm_v1",
                            "goal" to cleanGoal,
                            "worker_count" to workerIds.size.toLong()
                        ),
                        null, nowSec
                    )
                    KanbanOps.appendEvent(
                        db, rootId, "completed",
                        mapOf("result_len" to 0L, "summary" to summary.take(400)), nowSec, runId
                    )
                    activated = true
                }
            }
            swarm
        }
        if (activated) {
            KanbanGraph.recomputeReady(db.graphDb(), null) { nowSec }
        }
        return created
    }

    /** Asal `post_blackboard_update`: root par ek structured comment; comment id lautata hai. */
    fun postBlackboardUpdate(
        db: KanbanOpsDb,
        rootId: String,
        author: String,
        key: String,
        value: Any?,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Long {
        requireText(rootId, "root_id")
        val cleanAuthor = requireText(author, "author")
        val cleanKey = requireText(key, "key")
        val payload = KanbanJson.dumpsCompact(
            linkedMapOf("key" to cleanKey, "value" to value)
        )
        return KanbanOps.addComment(db, rootId, cleanAuthor, BLACKBOARD_PREFIX + payload, nowSec)
    }

    /** Asal `latest_blackboard`: baad wali value jeet-ti hai; `_authors` jeetne wale ka naam rakhta hai. */
    fun latestBlackboard(db: KanbanOpsDb, rootId: String): LinkedHashMap<String, Any?> {
        val merged = linkedMapOf<String, Any?>()
        val authors = linkedMapOf<String, Any?>()
        for (comment in KanbanOps.listComments(db, rootId)) {
            val body = comment.body
            if (!body.startsWith(BLACKBOARD_PREFIX)) continue
            val parsed = try {
                KanbanJson.parse(body.substring(BLACKBOARD_PREFIX.length))
            } catch (e: Exception) {
                continue
            }
            val obj = parsed as? KanbanJson.Value.Obj ?: continue
            val key = (obj.entries["key"] as? KanbanJson.Value.Str)?.s ?: continue
            if (key.isEmpty()) continue
            merged[key] = valueToAny(obj.entries["value"])
            authors[key] = comment.author
        }
        if (authors.isNotEmpty()) merged["_authors"] = authors
        return merged
    }

    private fun valueToAny(v: KanbanJson.Value?): Any? = when (v) {
        null, KanbanJson.Value.Null -> null
        is KanbanJson.Value.Str -> v.s
        is KanbanJson.Value.Bool -> v.b
        is KanbanJson.Value.Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull()
        is KanbanJson.Value.Arr -> v.items.map { valueToAny(it) }
        is KanbanJson.Value.Obj -> {
            val m = linkedMapOf<String, Any?>()
            for ((k, vv) in v.entries) m[k] = valueToAny(vv)
            m
        }
    }

    /** Asal `parse_worker_arg`: CLI `--worker profile:title[:skill,skill]`. */
    fun parseWorkerArg(raw: String): SwarmWorkerSpec {
        val parts = raw.split(":", limit = 3).map { it.trim() }
        if (parts.size < 2) {
            throw IllegalArgumentException("worker must be profile:title or profile:title:skill,skill")
        }
        val skills = if (parts.size == 3 && parts[2].isNotEmpty()) {
            parts[2].split(",").map { it.trim() }.filter { it.isNotEmpty() }
        } else emptyList()
        return SwarmWorkerSpec(profile = parts[0], title = parts[1], body = parts[1], skills = skills)
    }
}
