package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanOps.KanbanOpsDb
import com.hermes.agent.plugins.kanban.KanbanTasks.Task

/**
 * Kanban task lifecycle — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_db.py` ka lifecycle hissa —
 * claim_task / claim_review_task / heartbeat_claim / complete_task /
 * block_task (+_route_block) / unblock_task / reopen_review_task /
 * request_review / request_changes / schedule_task / promote_task /
 * archive_task / delete_task + run band karne wale helpers
 * (_end_run / _synthesize_ended_run / _reclaim_dangling_run).
 *
 * Har transition asal ki tarah CAS (conditional UPDATE) par hai —
 * rowcount != 1 matlab transition nahi hua, false wapas.
 * Worker zinda hai ya nahi — yeh OS sawal hai; [WorkerAlive] seam se
 * aata hai (asal `_worker_alive` pid + fingerprint check karta hai;
 * Android par app apne spawn kiye workers ko pehchanti hai).
 */
object KanbanLifecycle {

    /** Asal `DEFAULT_CLAIM_TTL_SECONDS` = 15 min. */
    const val DEFAULT_CLAIM_TTL_SECONDS: Long = 900L

    val VALID_BLOCK_KINDS: Set<String> = setOf("dependency", "needs_input", "capability", "transient")

    /** Asal `BLOCK_RECURRENCE_LIMIT` — unblock-loop breaker. */
    const val BLOCK_RECURRENCE_LIMIT: Int = 2

    const val REVIEW_APPROVED_NOTE: String = "Review approved without additional evidence."

    /** Worker process zinda hai ya nahi (pid + spawn fingerprint). */
    fun interface WorkerAlive {
        fun alive(pid: Long, startedAt: Long?): Boolean
    }

    class HallucinatedCardsError(val phantomCards: List<String>, val taskId: String) :
        IllegalStateException("created_cards contain unknown task ids for $taskId: $phantomCards")

    class EmptyCompletionError(val taskId: String) :
        IllegalStateException("completion of $taskId needs evidence (result or summary)")

    class LiveClaimError(val taskId: String) :
        IllegalStateException("task $taskId is under a live claim; pass expected_run_id or force")

    private fun nowDefault(): Long = System.currentTimeMillis() / 1000

    // ---- run helpers (asal _end_run parivar) ----

    /**
     * Asal `_end_run`: active run band karo (status default = outcome),
     * `current_run_id` saaf. Run ke worker/claim saboot row par rehte
     * hain. Koi active run na ho toh null.
     */
    fun endRun(
        db: KanbanOpsDb,
        taskId: String,
        outcome: String,
        status: String? = null,
        summary: String? = null,
        error: String? = null,
        metadata: Map<String, Any?>? = null,
        nowSec: Long = nowDefault()
    ): Long? {
        val row = db.taskRow(taskId) ?: return null
        val runId = KanbanTasks.reqOptInt(row, "current_run_id") ?: return null
        db.updateRunWhere(
            runId,
            linkedMapOf(
                "status" to (status ?: outcome),
                "outcome" to outcome,
                "summary" to summary,
                "error" to error,
                "metadata" to KanbanOps.payloadJson(metadata),
                "ended_at" to nowSec,
                "claim_expires" to null
            ),
            onlyIfOpen = true
        )
        db.updateTaskWhere(taskId, mapOf("current_run_id" to null))
        return runId
    }

    /** Asal `_synthesize_ended_run`: kabhi-claim-na-hue task ke liye zero-duration band run. */
    fun synthesizeEndedRun(
        db: KanbanOpsDb,
        taskId: String,
        outcome: String,
        status: String? = null,
        summary: String? = null,
        error: String? = null,
        metadata: Map<String, Any?>? = null,
        profile: String? = null,
        nowSec: Long = nowDefault()
    ): Long {
        val row = db.taskRow(taskId)
        return db.insertRun(
            linkedMapOf(
                "task_id" to taskId,
                "profile" to (profile ?: row?.let { KanbanTasks.optText(it, "assignee") }),
                "step_key" to row?.let { KanbanTasks.optText(it, "current_step_key") },
                "status" to (status ?: outcome),
                "outcome" to outcome,
                "summary" to summary,
                "error" to error,
                "metadata" to KanbanOps.payloadJson(metadata),
                "started_at" to nowSec,
                "ended_at" to nowSec
            )
        )
    }

    /** Asal `_end_or_synthesize_run`. */
    fun endOrSynthesizeRun(
        db: KanbanOpsDb,
        taskId: String,
        outcome: String,
        status: String,
        summary: String? = null,
        metadata: Map<String, Any?>? = null,
        synthesize: Boolean,
        profile: String? = null,
        nowSec: Long = nowDefault()
    ): Long? {
        val runId = endRun(db, taskId, outcome, status, summary, null, metadata, nowSec)
        if (runId == null && synthesize) {
            return synthesizeEndedRun(db, taskId, outcome, status, summary, null, metadata, profile, nowSec)
        }
        return runId
    }

    /** Asal `_reclaim_dangling_run`: status flip se pehle leaked open run band karo. */
    fun reclaimDanglingRun(db: KanbanOpsDb, taskId: String, statuses: List<String>, note: String, nowSec: Long = nowDefault()) {
        val row = db.taskRow(taskId) ?: return
        val status = KanbanTasks.optText(row, "status") ?: return
        if (status !in statuses) return
        val runId = KanbanTasks.reqOptInt(row, "current_run_id") ?: return
        db.updateRunWhere(
            runId,
            linkedMapOf(
                "status" to "reclaimed",
                "outcome" to "reclaimed",
                "summary" to note,
                "ended_at" to nowSec,
                "claim_lock" to null,
                "claim_expires" to null,
                "worker_pid" to null
            ),
            onlyIfOpen = true
        )
    }

    /** Asal `_landing_status_after_parents`. */
    fun landingStatusAfterParents(db: KanbanOpsDb, taskId: String): String =
        if (KanbanOps.parentsSatisfied(db, taskId)) "ready" else "todo"

    /** Asal `_retry_status_for_run`: claimed event ke source_status se. */
    fun retryStatusForRun(db: KanbanOpsDb, taskId: String, runId: Long?): String {
        val rid = runId ?: db.taskRow(taskId)?.let { KanbanTasks.reqOptInt(it, "current_run_id") }
            ?: return "ready"
        val event = db.latestEventRow(taskId, "claimed", rid) ?: return "ready"
        val payload = KanbanGraph.jsonDict(KanbanTasks.optText(event, "payload"))
        return if (payload["source_status"] == "review") "review" else "ready"
    }

    /** Asal `_claim_is_live`: running + claim_lock + worker_pid + worker zinda. */
    fun claimIsLive(db: KanbanOpsDb, taskId: String, workerAlive: WorkerAlive): Boolean {
        val row = db.taskRow(taskId) ?: return false
        if (KanbanTasks.optText(row, "status") != "running") return false
        if (KanbanTasks.optText(row, "claim_lock") == null) return false
        val pid = KanbanTasks.reqOptInt(row, "worker_pid") ?: return false
        return workerAlive.alive(pid, KanbanTasks.reqOptInt(row, "worker_started_at"))
    }

    /** Asal `_clear_failure_counter` (dispatch module se): breaker ginati saaf. */
    fun clearFailureCounter(db: KanbanOpsDb, taskId: String) {
        db.updateTaskWhere(
            taskId,
            mapOf("consecutive_failures" to 0L, "last_failure_error" to null)
        )
    }

    // ---- claim ----

    private fun claimAndOpenRun(
        db: KanbanOpsDb,
        taskId: String,
        sourceStatus: String,
        lock: String,
        expires: Long,
        nowSec: Long,
        eventExtra: Map<String, Any?>? = null
    ): Long? {
        val changed = db.updateTaskWhere(
            taskId,
            linkedMapOf(
                "status" to "running",
                "claim_lock" to lock,
                "claim_expires" to expires
            ),
            statusIn = listOf(sourceStatus)
        )
        if (changed != 1) return null
        // started_at = COALESCE(started_at, now) — pehli claim par hi.
        val row = db.taskRow(taskId) ?: return null
        if (KanbanTasks.reqOptInt(row, "started_at") == null) {
            db.updateTaskWhere(taskId, mapOf("started_at" to nowSec))
        }
        val runId = db.insertRun(
            linkedMapOf(
                "task_id" to taskId,
                "profile" to KanbanTasks.optText(row, "assignee"),
                "step_key" to KanbanTasks.optText(row, "current_step_key"),
                "status" to "running",
                "claim_lock" to lock,
                "claim_expires" to expires,
                "max_runtime_seconds" to KanbanTasks.reqOptInt(row, "max_runtime_seconds"),
                "started_at" to nowSec
            )
        )
        db.updateTaskWhere(taskId, mapOf("current_run_id" to runId))
        val payload = linkedMapOf<String, Any?>("lock" to lock, "expires" to expires, "run_id" to runId)
        if (eventExtra != null) payload.putAll(eventExtra)
        KanbanOps.appendEvent(db, taskId, "claimed", payload, nowSec, runId)
        return runId
    }

    /**
     * Asal `claim_task`: ready -> running (atomic). Parent adhoora ho
     * toh todo par demote + `claim_rejected` event, null wapas.
     */
    fun claimTask(
        db: KanbanOpsDb,
        taskId: String,
        ttlSeconds: Long? = null,
        claimer: String,
        nowSec: Long = nowDefault()
    ): Task? {
        val expires = nowSec + (ttlSeconds ?: DEFAULT_CLAIM_TTL_SECONDS)
        return db.writeTxn {
            if (!KanbanOps.parentsSatisfied(db, taskId)) {
                db.updateTaskWhere(taskId, mapOf("status" to "todo"), statusIn = listOf("ready"))
                KanbanOps.appendEvent(db, taskId, "claim_rejected", mapOf("reason" to "parents_not_done"), nowSec)
                return@writeTxn null
            }
            reclaimDanglingRun(db, taskId, listOf("ready"), "invariant recovery on re-claim", nowSec)
            val runId = claimAndOpenRun(db, taskId, "ready", claimer, expires, nowSec)
                ?: return@writeTxn null
            KanbanOps.getTask(db, taskId)
        }
    }

    /** Asal `claim_review_task`: review -> running, naya run reviewer ke liye. */
    fun claimReviewTask(
        db: KanbanOpsDb,
        taskId: String,
        ttlSeconds: Long? = null,
        claimer: String,
        nowSec: Long = nowDefault()
    ): Task? {
        val expires = nowSec + (ttlSeconds ?: DEFAULT_CLAIM_TTL_SECONDS)
        return db.writeTxn {
            if (!KanbanOps.parentsSatisfied(db, taskId)) {
                val demoted = db.updateTaskWhere(
                    taskId, mapOf("status" to "todo"),
                    statusIn = listOf("review")
                )
                if (demoted == 1) {
                    KanbanOps.appendEvent(
                        db, taskId, "dependency_wait",
                        mapOf("reason" to "parent_reopened", "source_status" to "review"), nowSec
                    )
                }
                return@writeTxn null
            }
            val runId = claimAndOpenRun(
                db, taskId, "review", claimer, expires, nowSec,
                eventExtra = mapOf("source_status" to "review")
            ) ?: return@writeTxn null
            KanbanOps.getTask(db, taskId)
        }
    }

    /** Asal `heartbeat_claim`: apni claim ki miyaad badhao; kho di ho toh false. */
    fun heartbeatClaim(
        db: KanbanOpsDb,
        taskId: String,
        ttlSeconds: Long? = null,
        claimer: String,
        nowSec: Long = nowDefault()
    ): Boolean {
        val expires = nowSec + (ttlSeconds ?: DEFAULT_CLAIM_TTL_SECONDS)
        return db.writeTxn {
            val row = db.taskRow(taskId) ?: return@writeTxn false
            if (KanbanTasks.optText(row, "status") != "running") return@writeTxn false
            if (KanbanTasks.optText(row, "claim_lock") != claimer) return@writeTxn false
            val changed = db.updateTaskWhere(
                taskId, mapOf("claim_expires" to expires), statusIn = listOf("running")
            )
            if (changed != 1) return@writeTxn false
            val runId = KanbanTasks.reqOptInt(row, "current_run_id")
            if (runId != null) db.updateRunWhere(runId, mapOf("claim_expires" to expires), onlyIfOpen = false)
            true
        }
    }

    // ---- complete ----

    /**
     * Asal `complete_task` ka kernel: running|ready|blocked|review ->
     * done. Gates: parents, hallucinated created_cards,
     * empty-evidence (review se exempt), live-claim fence.
     * PR-acceptance gate (completion_contract) wiring par
     * [KanbanPrAcceptance] se judta hai — yaha contract wale task par
     * bhi wahi CAS lagta hai; acceptance receipt event caller lagata
     * hai jab uske paas gh seam ho.
     */
    fun completeTask(
        db: KanbanOpsDb,
        taskId: String,
        result: String? = null,
        summary: String? = null,
        metadata: Map<String, Any?>? = null,
        createdCards: List<String>? = null,
        expectedRunId: Long? = null,
        force: Boolean = false,
        workerAlive: WorkerAlive = WorkerAlive { pid, _ -> pid != 0L },
        nowSec: Long = nowDefault()
    ): Boolean {
        if (!KanbanOps.parentsSatisfied(db, taskId)) return false
        // created_cards gate (txn se pehle; phantom par audit event + error)
        var verifiedCards: List<String> = emptyList()
        if (!createdCards.isNullOrEmpty()) {
            val verified = mutableListOf<String>()
            val phantom = mutableListOf<String>()
            for (cid in createdCards) {
                if (db.taskRow(cid) != null) verified.add(cid) else phantom.add(cid)
            }
            if (phantom.isNotEmpty()) {
                db.writeTxn {
                    KanbanOps.appendEvent(
                        db, taskId, "completion_blocked_hallucination",
                        linkedMapOf(
                            "phantom_cards" to phantom,
                            "verified_cards" to verified,
                            "summary_preview" to (summary ?: result)?.lineSequence()?.firstOrNull()?.take(200)
                        ),
                        nowSec
                    )
                }
                throw HallucinatedCardsError(phantom, taskId)
            }
            verifiedCards = verified
        }
        // empty-evidence gate (review approval exempt)
        val row0 = db.taskRow(taskId) ?: return false
        val priorStatus = KanbanTasks.optText(row0, "status")
        val hasEvidence = !summary.isNullOrBlank() || !result.isNullOrBlank() ||
            !KanbanTasks.optText(row0, "result").isNullOrBlank()
        if (priorStatus != "review" && !hasEvidence) {
            db.writeTxn {
                KanbanOps.appendEvent(db, taskId, "completion_blocked_empty", mapOf("status" to priorStatus), nowSec)
            }
            throw EmptyCompletionError(taskId)
        }
        val handoffSummary = summary ?: result
        return db.writeTxn {
            if (!KanbanOps.parentsSatisfied(db, taskId)) return@writeTxn false
            val trow = db.taskRow(taskId) ?: return@writeTxn false
            val status = KanbanTasks.optText(trow, "status")
            if (expectedRunId == null && !force && claimIsLive(db, taskId, workerAlive)) {
                throw LiveClaimError(taskId)
            }
            val changed = db.updateTaskWhere(
                taskId,
                linkedMapOf(
                    "status" to "done",
                    "result" to result,
                    "completed_at" to nowSec,
                    "claim_lock" to null,
                    "claim_expires" to null,
                    "worker_pid" to null,
                    "block_kind" to null,
                    "block_recurrences" to 0L
                ),
                statusIn = listOf("running", "ready", "blocked", "review"),
                currentRunId = expectedRunId
            )
            if (changed != 1) return@writeTxn false
            var runId = endRun(db, taskId, "completed", "done", handoffSummary, null, metadata, nowSec)
            if (runId == null && (summary != null || metadata != null || result != null || status == "review")) {
                var synthSummary = handoffSummary
                var synthMetadata = metadata
                if (status == "review" && synthSummary == null && synthMetadata == null) {
                    synthSummary = REVIEW_APPROVED_NOTE
                    synthMetadata = mapOf("source_status" to "review", "approval" to "manual")
                }
                runId = synthesizeEndedRun(db, taskId, "completed", "done", synthSummary, null, synthMetadata, null, nowSec)
            }
            val eventSummary = if (status == "review" && handoffSummary == null) REVIEW_APPROVED_NOTE else handoffSummary
            KanbanOps.appendEvent(
                db, taskId, "completed",
                linkedMapOf(
                    "result" to result,
                    "summary" to eventSummary,
                    "verified_cards" to verifiedCards.ifEmpty { null },
                    "source_status" to status
                ),
                nowSec, runId
            )
            // Safalta breaker counter saaf karti hai (event history rehti hai).
            db.updateTaskWhere(taskId, mapOf("consecutive_failures" to 0L, "last_failure_error" to null))
            true
        }.also { ok ->
            if (ok) KanbanGraph.recomputeReady(db.graphDb(), null) { nowSec }
        }
    }

    // ---- block / unblock ----

    /** Asal `_route_block` ka natija. */
    data class BlockRoute(
        val newStatus: String,
        val eventKind: String,
        val blockKind: String?,
        val recurrences: Long?,
        val payload: MutableMap<String, Any?>
    )

    /** Asal `_route_block` — shudh tark, koi DB nahi. */
    fun routeBlock(
        kind: String?,
        reason: String?,
        sourceStatus: String,
        prevKind: String?,
        prevRecurrences: Long
    ): BlockRoute {
        val payload = linkedMapOf<String, Any?>(
            "reason" to reason, "kind" to kind, "source_status" to sourceStatus
        )
        if (kind == "dependency") {
            return BlockRoute("todo", "dependency_wait", kind, null, payload)
        }
        val recurrences = if (prevKind == kind) prevRecurrences + 1 else 1L
        payload["recurrences"] = recurrences
        return if (recurrences >= BLOCK_RECURRENCE_LIMIT) {
            payload["limit"] = BLOCK_RECURRENCE_LIMIT.toLong()
            BlockRoute("triage", "block_loop_detected", kind, recurrences, payload)
        } else {
            BlockRoute("blocked", "blocked", kind, recurrences, payload)
        }
    }

    /**
     * Asal `block_task`: running/ready -> blocked (ya todo/triage,
     * route dekho). Breaker-parked untyped blocked card par kind
     * baad me classify ho sakta hai (in-place).
     */
    fun blockTask(
        db: KanbanOpsDb,
        taskId: String,
        reason: String? = null,
        kind: String? = null,
        expectedRunId: Long? = null,
        nowSec: Long = nowDefault()
    ): Boolean {
        if (kind != null && kind !in VALID_BLOCK_KINDS) {
            throw IllegalArgumentException("block kind must be one of ${VALID_BLOCK_KINDS.sorted()} or null")
        }
        return db.writeTxn {
            val cur = db.taskRow(taskId) ?: return@writeTxn false
            val curStatus = KanbanTasks.optText(cur, "status")
            if (curStatus == "blocked") {
                if (kind == null || expectedRunId != null || KanbanTasks.optText(cur, "block_kind") != null) {
                    return@writeTxn false
                }
                val classified = db.updateTaskWhere(
                    taskId,
                    mapOf("block_kind" to kind, "block_recurrences" to 1L),
                    statusIn = listOf("blocked"),
                    blockKindIsNull = true,
                    currentRunIdIsNull = true
                )
                if (classified != 1) return@writeTxn false
                KanbanOps.appendEvent(
                    db, taskId, "blocked",
                    mapOf("kind" to kind, "reason" to reason, "classified_in_place" to true), nowSec
                )
                return@writeTxn true
            }
            val sourceStatus = if (curStatus == "running") retryStatusForRun(db, taskId, null) else "ready"
            var effectiveKind = kind
            var rekindReason: String? = null
            if (kind == "dependency" && KanbanOps.parentsSatisfied(db, taskId)) {
                effectiveKind = "needs_input"
                rekindReason = "no_open_parent"
            }
            val route = routeBlock(
                effectiveKind, reason, sourceStatus,
                KanbanTasks.optText(cur, "block_kind"),
                KanbanTasks.reqOptInt(cur, "block_recurrences") ?: 0L
            )
            if (rekindReason != null) {
                route.payload["requested_kind"] = kind
                route.payload["rekind_reason"] = rekindReason
            }
            val set = linkedMapOf<String, Any?>(
                "status" to route.newStatus,
                "claim_lock" to null,
                "claim_expires" to null,
                "worker_pid" to null,
                "block_kind" to route.blockKind
            )
            if (route.recurrences != null) set["block_recurrences"] = route.recurrences
            val changed = db.updateTaskWhere(
                taskId, set,
                statusIn = listOf("running", "ready"),
                currentRunId = expectedRunId
            )
            if (changed != 1) return@writeTxn false
            val runId = endOrSynthesizeRun(
                db, taskId, "blocked", "blocked", reason, null,
                synthesize = !reason.isNullOrEmpty(), nowSec = nowSec
            )
            KanbanOps.appendEvent(db, taskId, route.eventKind, route.payload, nowSec, runId)
            true
        }
    }

    /**
     * Asal `unblock_task`: blocked/scheduled -> resume phase (parent
     * re-gate ke saath). block_kind/recurrences bachte hain;
     * consecutive_failures reset hota hai.
     */
    fun unblockTask(db: KanbanOpsDb, taskId: String, nowSec: Long = nowDefault()): Boolean =
        db.writeTxn {
            val cur = db.taskRow(taskId) ?: return@writeTxn false
            val curStatus = KanbanTasks.optText(cur, "status")
            val resumeStatus = if (curStatus == "blocked") {
                KanbanGraph.resumeStatusFromEvents(db.graphDb(), taskId)
            } else "ready"
            reclaimDanglingRun(db, taskId, listOf("blocked", "scheduled"), "invariant recovery on unblock", nowSec)
            val landing = landingStatusAfterParents(db, taskId)
            val newStatus = if (landing == "ready" && resumeStatus == "review") "review" else landing
            val changed = db.updateTaskWhere(
                taskId,
                linkedMapOf(
                    "status" to newStatus,
                    "current_run_id" to null,
                    "consecutive_failures" to 0L,
                    "last_failure_error" to null
                ),
                statusIn = listOf("blocked", "scheduled")
            )
            if (changed != 1) return@writeTxn false
            val payload = if (newStatus != "ready" || resumeStatus != "ready") {
                mapOf("status" to newStatus, "resume_status" to resumeStatus)
            } else null
            KanbanOps.appendEvent(db, taskId, "unblocked", payload, nowSec)
            true
        }

    /** Asal `schedule_task`: todo/ready/running/blocked -> scheduled (samay ka park, insaan ka nahi). */
    fun scheduleTask(
        db: KanbanOpsDb,
        taskId: String,
        reason: String? = null,
        expectedRunId: Long? = null,
        nowSec: Long = nowDefault()
    ): Boolean = db.writeTxn {
        val changed = db.updateTaskWhere(
            taskId,
            linkedMapOf(
                "status" to "scheduled",
                "claim_lock" to null,
                "claim_expires" to null,
                "worker_pid" to null
            ),
            statusIn = listOf("todo", "ready", "running", "blocked"),
            currentRunId = expectedRunId
        )
        if (changed != 1) return@writeTxn false
        val runId = endOrSynthesizeRun(
            db, taskId, "scheduled", "scheduled", reason, null,
            synthesize = !reason.isNullOrEmpty(), nowSec = nowSec
        )
        KanbanOps.appendEvent(db, taskId, "scheduled", mapOf("reason" to reason), nowSec, runId)
        true
    }

    /** Asal `promote_task`: todo/blocked -> ready, parent gate ke saath. (ok, wajah) lautata hai. */
    fun promoteTask(
        db: KanbanOpsDb,
        taskId: String,
        actor: String,
        reason: String? = null,
        dryRun: Boolean = false,
        nowSec: Long = nowDefault()
    ): Pair<Boolean, String?> {
        val cur = db.taskRow(taskId) ?: return false to "task $taskId not found"
        val curStatus = KanbanTasks.optText(cur, "status")
        if (curStatus != "todo" && curStatus != "blocked") {
            return false to "task $taskId is $curStatus; promote only applies to 'todo' or 'blocked'"
        }
        val unsatisfied = KanbanOps.unsatisfiedParents(db, taskId)
        if (unsatisfied.isNotEmpty()) {
            return false to "unsatisfied parent dependencies: ${unsatisfied.joinToString(", ") { it.first }}"
        }
        if (dryRun) return true to null
        return db.writeTxn {
            val changed = db.updateTaskWhere(
                taskId, mapOf("status" to "ready"), statusIn = listOf("todo", "blocked")
            )
            if (changed != 1) return@writeTxn false to "task $taskId status changed during promotion"
            KanbanOps.appendEvent(db, taskId, "promoted_manual", mapOf("actor" to actor, "reason" to reason), nowSec)
            true to null
        }
    }

    // ---- review ----

    /**
     * Asal `request_review`: running/ready -> review. Live-claim fence
     * complete jaisa hi (expected_run_id ya force). Implementer +
     * reviewer `review_requested` event par darj hote hain.
     */
    fun requestReview(
        db: KanbanOpsDb,
        taskId: String,
        summary: String? = null,
        reviewer: String? = null,
        expectedRunId: Long? = null,
        force: Boolean = false,
        workerAlive: WorkerAlive = WorkerAlive { pid, _ -> pid != 0L },
        nowSec: Long = nowDefault()
    ): Boolean = db.writeTxn {
        val cur = db.taskRow(taskId) ?: return@writeTxn false
        val curStatus = KanbanTasks.optText(cur, "status")
        if (curStatus != "running" && curStatus != "ready") return@writeTxn false
        if (expectedRunId == null && !force && claimIsLive(db, taskId, workerAlive)) {
            throw LiveClaimError(taskId)
        }
        val implementer = KanbanTasks.optText(cur, "assignee")
        val changed = db.updateTaskWhere(
            taskId,
            linkedMapOf(
                "status" to "review",
                "claim_lock" to null,
                "claim_expires" to null,
                "worker_pid" to null
            ),
            statusIn = listOf("running", "ready"),
            currentRunId = expectedRunId
        )
        if (changed != 1) return@writeTxn false
        val runId = endOrSynthesizeRun(
            db, taskId, "review_requested", "review", summary, null,
            synthesize = !summary.isNullOrEmpty(), nowSec = nowSec
        )
        KanbanOps.appendEvent(
            db, taskId, "review_requested",
            linkedMapOf(
                "summary" to summary,
                "implementer" to implementer,
                "reviewer" to reviewer,
                "source_status" to curStatus
            ),
            nowSec, runId
        )
        true
    }

    /**
     * Asal `request_changes` + `reopen_review_task` ka mila roop:
     * review -> landing (ready/todo), implementer wapas, event
     * `changes_requested`. Breaker counters bachte hain.
     */
    fun requestChanges(
        db: KanbanOpsDb,
        taskId: String,
        reason: String? = null,
        reviewer: String? = null,
        nowSec: Long = nowDefault()
    ): Boolean = db.writeTxn {
        val cur = db.taskRow(taskId) ?: return@writeTxn false
        if (KanbanTasks.optText(cur, "status") != "review") return@writeTxn false
        reclaimDanglingRun(db, taskId, listOf("review"), "invariant recovery on review reopen", nowSec)
        val newStatus = landingStatusAfterParents(db, taskId)
        // Implementer: aakhri review_requested event se.
        val reviewEvent = db.latestEventRow(taskId, "review_requested", null)
        val implementer = reviewEvent?.let {
            KanbanGraph.jsonDict(KanbanTasks.optText(it, "payload"))["implementer"] as? String
        }?.takeIf { it.isNotBlank() }
        val set = linkedMapOf<String, Any?>(
            "status" to newStatus,
            "current_run_id" to null,
            "claim_lock" to null,
            "claim_expires" to null,
            "worker_pid" to null,
            "worker_started_at" to null
        )
        if (implementer != null) set["assignee"] = implementer
        val changed = db.updateTaskWhere(taskId, set, statusIn = listOf("review"))
        if (changed != 1) return@writeTxn false
        KanbanOps.appendEvent(
            db, taskId, "changes_requested",
            linkedMapOf(
                "reason" to reason,
                "reviewer" to reviewer,
                "implementer" to implementer,
                "status" to newStatus
            ),
            nowSec
        )
        true
    }

    // ---- archive / delete ----

    /** Asal `archive_task` ka DB hissa: koi bhi status -> archived (pehle se archived par false). */
    fun archiveTask(db: KanbanOpsDb, taskId: String, nowSec: Long = nowDefault()): Boolean =
        db.writeTxn {
            val cur = db.taskRow(taskId) ?: return@writeTxn false
            if (KanbanTasks.optText(cur, "status") == "archived") return@writeTxn false
            val changed = db.updateTaskWhere(
                taskId,
                linkedMapOf(
                    "status" to "archived",
                    "claim_lock" to null,
                    "claim_expires" to null,
                    "worker_pid" to null
                )
            )
            if (changed != 1) return@writeTxn false
            KanbanOps.appendEvent(db, taskId, "archived", null, nowSec)
            true
        }

    /** Asal `delete_archived_task`: sirf archived task hard-delete. */
    fun deleteArchivedTask(db: KanbanOpsDb, taskId: String): Boolean =
        db.writeTxn {
            val cur = db.taskRow(taskId) ?: return@writeTxn false
            if (KanbanTasks.optText(cur, "status") != "archived") return@writeTxn false
            db.deleteRelations(taskId)
            db.deleteTaskRow(taskId) == 1
        }

    /** Asal `delete_task`: kisi bhi status ka hard-delete + recompute. */
    fun deleteTask(db: KanbanOpsDb, taskId: String, nowSec: Long = nowDefault()): Boolean {
        val ok = db.writeTxn {
            if (db.deleteTaskRow(taskId) != 1) return@writeTxn false
            db.deleteRelations(taskId)
            true
        }
        if (ok) KanbanGraph.recomputeReady(db.graphDb(), null) { nowSec }
        return ok
    }
}
