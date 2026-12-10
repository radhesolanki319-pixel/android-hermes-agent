package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanOps.KanbanOpsDb
import com.hermes.agent.plugins.kanban.KanbanTasks.Task

/**
 * Kanban dispatcher — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_db_dispatch.py` — har tick: stale /
 * crashed running tasks ki safai, todo -> ready promotion
 * (recompute_ready), phir ready/review lanes se claim karke worker
 * spawn. Har non-success `_record_task_failure` se guzarta hai
 * taaki `consecutive_failures` aur circuit breaker ek hi jagah se
 * chale.
 *
 * Android roop me worker = app ke andar ka agent run (ya koi host
 * process) — spawn [WorkerSpawner] seam se hota hai. Koi spawner
 * wired na ho toh tick claim karke spawn try hi nahi karta:
 * `dispatchOnce` spawner ke bina sirf safai + promotion karta hai
 * aur spawnable tasks ko `skippedNoSpawner` me imaandari se
 * ginata hai. PID liveness [KanbanLifecycle.WorkerAlive] seam se.
 *
 * Nahi port hua (imaandar seema): respawn guard ke comment/PR-scan
 * wale hisse (`check_respawn_guard`), worker log rotation, memory
 * pressure sampling, tmux safai — yeh host-process duniya ke hain;
 * tick inke bina bhi asal claim/failure hisaab pura rakhta hai.
 */
object KanbanDispatch {

    /** Asal `DispatchResult` ke woh hisse jo Android tick paida karta hai. */
    data class DispatchResult(
        var reclaimed: Int = 0,
        var promoted: Int = 0,
        val spawned: MutableList<Triple<String, String?, String>> = mutableListOf(),
        val skippedUnassigned: MutableList<String> = mutableListOf(),
        val autoAssignedDefault: MutableList<String> = mutableListOf(),
        val skippedPerProfileCapped: MutableList<Triple<String, String, Int>> = mutableListOf(),
        val skippedNoSpawner: MutableList<String> = mutableListOf(),
        val crashed: MutableList<String> = mutableListOf(),
        val autoBlocked: MutableList<String> = mutableListOf(),
        val timedOut: MutableList<String> = mutableListOf(),
        val stale: MutableList<String> = mutableListOf(),
        var skippedLocked: Boolean = false
    )

    /** Spawn ka natija: worker pid + spawn-time fingerprint (worker_started_at). */
    data class SpawnedWorker(val pid: Long, val startedAt: Long?)

    class SpawnException(message: String) : Exception(message)

    /** Worker spawn seam — asal `_default_spawn` (subprocess) ki jagah. */
    fun interface WorkerSpawner {
        /** PID lautao; spawn na ho sake toh [SpawnException]. */
        fun spawn(task: Task, workspacePath: String): SpawnedWorker
    }

    /** Worker khatm karne ka seam (max-runtime enforcement ke liye). */
    fun interface WorkerTerminator {
        fun terminate(pid: Long, startedAt: Long?): Boolean
    }

    /** Board ka single-writer dispatch lock (asal `_dispatch_tick_lock`). */
    interface DispatchLock {
        /** Lock mila toh block ka natija, na mila toh null. */
        fun <T> withLock(block: () -> T): T?
    }

    // ---- failure hisaab (asal _record_task_failure) ----

    /**
     * Asal `_record_task_failure`: har non-success yahi se guzarta
     * hai. True jab task auto-block ho gaya (breaker trip).
     * Threshold: task.max_retries > failure_limit param >
     * DEFAULT_FAILURE_LIMIT (KanbanGraph). `infrastructure=true`
     * par counter nahi badhta, breaker kabhi trip nahi hota.
     */
    fun recordTaskFailure(
        db: KanbanOpsDb,
        taskId: String,
        error: String,
        outcome: String,
        failureLimit: Int? = null,
        forceTrip: Boolean = false,
        releaseClaim: Boolean = false,
        endRun: Boolean = false,
        eventPayloadExtra: Map<String, Any?>? = null,
        infrastructure: Boolean = false,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Boolean {
        val limit = failureLimit ?: KanbanGraph.DEFAULT_FAILURE_LIMIT
        val err = error.take(500)
        return db.writeTxn {
            val row = db.taskRow(taskId) ?: return@writeTxn false
            val curStatus = KanbanTasks.optText(row, "status")
            val currentRunId = KanbanTasks.reqOptInt(row, "current_run_id")
            val retryStatus = if (releaseClaim) {
                KanbanLifecycle.retryStatusForRun(db, taskId, currentRunId)
            } else {
                if (curStatus == "review") "review" else "ready"
            }
            val failures = (KanbanTasks.reqOptInt(row, "consecutive_failures") ?: 0L) +
                if (infrastructure) 0L else 1L
            val taskOverride = KanbanTasks.reqOptInt(row, "max_retries")
            val effectiveLimit: Long
            val limitSource: String
            if (taskOverride != null) {
                effectiveLimit = taskOverride; limitSource = "task"
            } else {
                effectiveLimit = limit.toLong(); limitSource = "dispatcher"
            }
            if (infrastructure || !(forceTrip || failures >= effectiveLimit)) {
                if (releaseClaim) {
                    db.updateTaskWhere(
                        taskId,
                        linkedMapOf(
                            "status" to retryStatus,
                            "claim_lock" to null,
                            "claim_expires" to null,
                            "worker_pid" to null,
                            "worker_started_at" to null,
                            "consecutive_failures" to failures,
                            "last_failure_error" to err
                        ),
                        statusIn = listOf("running")
                    )
                } else {
                    db.updateTaskWhere(
                        taskId,
                        mapOf("consecutive_failures" to failures, "last_failure_error" to err)
                    )
                }
                if (endRun) {
                    val detail = linkedMapOf<String, Any?>(
                        "failures" to failures, "retry_status" to retryStatus
                    )
                    if (infrastructure) detail["infrastructure"] = true
                    val runId = KanbanLifecycle.endRun(db, taskId, outcome, outcome, null, err, detail, nowSec)
                    KanbanOps.appendEvent(
                        db, taskId, outcome,
                        linkedMapOf<String, Any?>("error" to err).apply { putAll(detail) },
                        nowSec, runId
                    )
                }
                return@writeTxn false
            }
            // Breaker trip: blocked + gave_up event.
            val set = linkedMapOf<String, Any?>(
                "status" to "blocked",
                "consecutive_failures" to failures,
                "last_failure_error" to err
            )
            if (releaseClaim) {
                set["claim_lock"] = null
                set["claim_expires"] = null
                set["worker_pid"] = null
                set["worker_started_at"] = null
            }
            db.updateTaskWhere(taskId, set, statusIn = listOf("running", "ready", "review"))
            val payload = linkedMapOf<String, Any?>(
                "failures" to failures,
                "effective_limit" to effectiveLimit,
                "limit_source" to limitSource,
                "error" to err,
                "trigger_outcome" to outcome,
                "retry_status" to retryStatus
            )
            var runId: Long? = null
            if (endRun) {
                runId = KanbanLifecycle.endRun(
                    db, taskId, "gave_up", "gave_up", null, err,
                    mapOf(
                        "failures" to failures,
                        "trigger_outcome" to outcome,
                        "effective_limit" to effectiveLimit,
                        "limit_source" to limitSource,
                        "retry_status" to retryStatus
                    ),
                    nowSec
                )
            }
            if (forceTrip) payload["sticky"] = true
            if (eventPayloadExtra != null) payload.putAll(eventPayloadExtra)
            KanbanOps.appendEvent(db, taskId, "gave_up", payload, nowSec, runId)
            true
        }
    }

    /** Asal `_set_worker_pid` ka DB hissa: pid + fingerprint + `spawned` event. */
    fun setWorkerPid(db: KanbanOpsDb, taskId: String, worker: SpawnedWorker, nowSec: Long = System.currentTimeMillis() / 1000) {
        db.writeTxn {
            db.updateTaskWhere(
                taskId,
                mapOf("worker_pid" to worker.pid, "worker_started_at" to worker.startedAt)
            )
            val row = db.taskRow(taskId)
            val runId = row?.let { KanbanTasks.reqOptInt(it, "current_run_id") }
            if (runId != null) {
                db.updateRunWhere(
                    runId,
                    mapOf("worker_pid" to worker.pid, "worker_started_at" to worker.startedAt),
                    onlyIfOpen = false
                )
            }
            KanbanOps.appendEvent(
                db, taskId, "spawned",
                mapOf("pid" to worker.pid, "started_at" to worker.startedAt), nowSec, runId
            )
        }
    }

    /** Asal `heartbeat_worker`: heartbeat event + last_heartbeat_at (task + run). */
    fun heartbeatWorker(
        db: KanbanOpsDb,
        taskId: String,
        note: String? = null,
        expectedRunId: Long? = null,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Boolean = db.writeTxn {
        val row = db.taskRow(taskId) ?: return@writeTxn false
        if (KanbanTasks.optText(row, "status") != "running") return@writeTxn false
        val runId = expectedRunId ?: KanbanTasks.reqOptInt(row, "current_run_id")
        if (expectedRunId != null && KanbanTasks.reqOptInt(row, "current_run_id") != expectedRunId) {
            return@writeTxn false
        }
        db.updateTaskWhere(taskId, mapOf("last_heartbeat_at" to nowSec), statusIn = listOf("running"))
        if (runId != null) db.updateRunWhere(runId, mapOf("last_heartbeat_at" to nowSec), onlyIfOpen = false)
        KanbanOps.appendEvent(
            db, taskId, "heartbeat",
            if (note != null) mapOf("note" to note) else null, nowSec, runId
        )
        true
    }

    /** Asal `count_running_tasks`. */
    fun countRunningTasks(db: KanbanOpsDb): Int =
        db.listTaskRows("running", null, null, Int.MAX_VALUE).size

    /** Asal `has_spawnable_ready` / `has_spawnable_review` ka saar: us status me claimable task hai ya nahi. */
    fun hasSpawnable(db: KanbanOpsDb, status: String): Boolean =
        db.listTaskRows(status, null, null, 1).any {
            KanbanTasks.optText(it, "claim_lock") == null
        }

    // ---- tick ----

    /**
     * Asal `dispatch_once` ka Android roop. Lock seam na mile toh
     * `skippedLocked=true` wala khaali natija (koi write nahi).
     * Spawner na ho toh lanes sirf ginti hoti hain — claim nahi hota,
     * taaki bina worker ke task `running` me atak na jaye.
     */
    fun dispatchOnce(
        db: KanbanOpsDb,
        spawner: WorkerSpawner? = null,
        terminator: WorkerTerminator? = null,
        workerAlive: KanbanLifecycle.WorkerAlive = KanbanLifecycle.WorkerAlive { pid, _ -> pid != 0L },
        workspacePathFor: (Task) -> String = { "" },
        lock: DispatchLock? = null,
        ttlSeconds: Long? = null,
        dryRun: Boolean = false,
        maxSpawn: Int? = null,
        maxInProgress: Int? = null,
        failureLimit: Int = KanbanGraph.DEFAULT_FAILURE_LIMIT,
        defaultAssignee: String? = null,
        maxInProgressPerProfile: Int? = null,
        claimer: String = "dispatcher",
        nowSec: Long = System.currentTimeMillis() / 1000
    ): DispatchResult {
        fun tick(): DispatchResult {
            val result = DispatchResult()
            reclaimPhase(db, result, workerAlive, terminator, failureLimit, nowSec)
            result.promoted = KanbanGraph.recomputeReady(db.graphDb(), failureLimit) { nowSec }
            if (dryRun || spawner == null) {
                if (spawner == null && !dryRun) {
                    for (row in db.listTaskRows("ready", null, null, Int.MAX_VALUE)) {
                        result.skippedNoSpawner.add(KanbanTasks.reqText(row, "id"))
                    }
                }
                return result
            }
            var budget = maxSpawn ?: Int.MAX_VALUE
            val running0 = countRunningTasks(db)
            if (maxInProgress != null) {
                budget = minOf(budget, max(0, maxInProgress - running0))
            }
            val perProfileCap = maxInProgressPerProfile?.takeIf { it > 0 }
            val perProfileRunning = mutableMapOf<String, Int>()
            if (perProfileCap != null) {
                for (row in db.listTaskRows("running", null, null, Int.MAX_VALUE)) {
                    val a = KanbanTasks.optText(row, "assignee") ?: continue
                    perProfileRunning[a] = (perProfileRunning[a] ?: 0) + 1
                }
            }
            // Review lane ke liye ek slot bacha kar rakho (asal reservation).
            val reviewRows = db.listTaskRows("review", null, null, Int.MAX_VALUE)
            var readyBudget = budget
            if (budget > 0 && budget != Int.MAX_VALUE && reviewRows.any {
                    KanbanTasks.optText(it, "claim_lock") == null && !KanbanTasks.optText(it, "assignee").isNullOrEmpty()
                }
            ) {
                readyBudget = max(0, budget - 1)
            }
            var spawnedCount = 0
            // Ready lane
            for (row in db.listTaskRows("ready", null, null, Int.MAX_VALUE)) {
                if (spawnedCount >= readyBudget) break
                val task = Task.fromRow(row)
                var assignee = task.assignee
                if (assignee.isNullOrEmpty()) {
                    if (defaultAssignee != null) {
                        KanbanOps.assignTask(db, task.id, defaultAssignee, nowSec)
                        result.autoAssignedDefault.add(task.id)
                        assignee = defaultAssignee
                    } else {
                        result.skippedUnassigned.add(task.id)
                        continue
                    }
                }
                if (perProfileCap != null && (perProfileRunning[assignee] ?: 0) >= perProfileCap) {
                    result.skippedPerProfileCapped.add(Triple(task.id, assignee, perProfileRunning[assignee] ?: 0))
                    continue
                }
                if (spawnOne(db, task, isReview = false, spawner, workspacePathFor, ttlSeconds, claimer, failureLimit, result, nowSec)) {
                    spawnedCount++
                    if (perProfileCap != null) perProfileRunning[assignee] = (perProfileRunning[assignee] ?: 0) + 1
                }
            }
            // Review lane (bacha hua budget)
            val totalBudget = budget
            for (row in db.listTaskRows("review", null, null, Int.MAX_VALUE)) {
                if (spawnedCount >= totalBudget) break
                val task = Task.fromRow(row)
                val assignee = task.assignee
                if (assignee.isNullOrEmpty()) {
                    result.skippedUnassigned.add(task.id)
                    continue
                }
                if (perProfileCap != null && (perProfileRunning[assignee] ?: 0) >= perProfileCap) {
                    result.skippedPerProfileCapped.add(Triple(task.id, assignee, perProfileRunning[assignee] ?: 0))
                    continue
                }
                if (spawnOne(db, task, isReview = true, spawner, workspacePathFor, ttlSeconds, claimer, failureLimit, result, nowSec)) {
                    spawnedCount++
                    if (perProfileCap != null) perProfileRunning[assignee] = (perProfileRunning[assignee] ?: 0) + 1
                }
            }
            return result
        }
        if (lock == null) return tick()
        return lock.withLock { tick() } ?: DispatchResult(skippedLocked = true)
    }

    private fun spawnOne(
        db: KanbanOpsDb,
        task: Task,
        isReview: Boolean,
        spawner: WorkerSpawner,
        workspacePathFor: (Task) -> String,
        ttlSeconds: Long?,
        claimer: String,
        failureLimit: Int,
        result: DispatchResult,
        nowSec: Long
    ): Boolean {
        val claimed = if (isReview) {
            KanbanLifecycle.claimReviewTask(db, task.id, ttlSeconds, claimer, nowSec)
        } else {
            KanbanLifecycle.claimTask(db, task.id, ttlSeconds, claimer, nowSec)
        } ?: return false
        val workspace = workspacePathFor(claimed)
        return try {
            val worker = spawner.spawn(claimed, workspace)
            setWorkerPid(db, task.id, worker, nowSec)
            result.spawned.add(Triple(task.id, claimed.assignee, workspace))
            true
        } catch (e: Exception) {
            val blocked = recordTaskFailure(
                db, task.id, e.message ?: "spawn failed",
                outcome = "spawn_failed",
                failureLimit = failureLimit,
                releaseClaim = true, endRun = true, nowSec = nowSec
            )
            if (blocked) result.autoBlocked.add(task.id)
            false
        }
    }

    /**
     * Tick ki safai: max-runtime paar workers (terminator seam ho
     * toh), mare hue workers (crash), aur bina worker ke expired
     * claims (stale). Har reclaim failure hisaab se guzarta hai.
     */
    private fun reclaimPhase(
        db: KanbanOpsDb,
        result: DispatchResult,
        workerAlive: KanbanLifecycle.WorkerAlive,
        terminator: WorkerTerminator?,
        failureLimit: Int,
        nowSec: Long
    ) {
        for (row in db.listTaskRows("running", null, null, Int.MAX_VALUE)) {
            val taskId = KanbanTasks.reqText(row, "id")
            val pid = KanbanTasks.reqOptInt(row, "worker_pid")
            val startedAt = KanbanTasks.reqOptInt(row, "worker_started_at")
            val maxRuntime = KanbanTasks.reqOptInt(row, "max_runtime_seconds")
            val runStarted = KanbanTasks.reqOptInt(row, "started_at")
            // Max runtime: terminator ho tabhi khatm kar sakte hain.
            if (terminator != null && pid != null && maxRuntime != null && runStarted != null &&
                nowSec - runStarted > maxRuntime && workerAlive.alive(pid, startedAt)
            ) {
                if (terminator.terminate(pid, startedAt)) {
                    val retry = KanbanLifecycle.retryStatusForRun(db, taskId, KanbanTasks.reqOptInt(row, "current_run_id"))
                    KanbanLifecycle.endRun(db, taskId, "timed_out", "timed_out", null, "max runtime exceeded", null, nowSec)
                    restoreRetryStatus(db, taskId, retry)
                    recordTaskFailure(
                        db, taskId, "max runtime exceeded", outcome = "timed_out",
                        failureLimit = failureLimit, nowSec = nowSec
                    )
                    result.timedOut.add(taskId)
                    result.reclaimed++
                    continue
                }
            }
            if (pid != null) {
                if (!workerAlive.alive(pid, startedAt)) {
                    // Worker mar gaya — crash.
                    val retry = KanbanLifecycle.retryStatusForRun(db, taskId, KanbanTasks.reqOptInt(row, "current_run_id"))
                    KanbanLifecycle.endRun(db, taskId, "crashed", "crashed", null, "worker process gone", null, nowSec)
                    restoreRetryStatus(db, taskId, retry)
                    val blocked = recordTaskFailure(
                        db, taskId, "worker process gone", outcome = "crashed",
                        failureLimit = failureLimit, nowSec = nowSec
                    )
                    if (blocked) result.autoBlocked.add(taskId)
                    result.crashed.add(taskId)
                    result.reclaimed++
                }
                continue
            }
            // Bina worker wala claim: miyaad khatm ho toh stale reclaim.
            val expires = KanbanTasks.reqOptInt(row, "claim_expires")
            if (expires != null && expires <= nowSec) {
                val retry = KanbanLifecycle.retryStatusForRun(db, taskId, KanbanTasks.reqOptInt(row, "current_run_id"))
                KanbanLifecycle.endRun(db, taskId, "reclaimed", "released", null, "claim expired without a worker", null, nowSec)
                restoreRetryStatus(db, taskId, retry)
                val blocked = recordTaskFailure(
                    db, taskId, "claim expired without a worker", outcome = "reclaimed",
                    failureLimit = failureLimit, nowSec = nowSec
                )
                if (blocked) result.autoBlocked.add(taskId)
                result.stale.add(taskId)
                result.reclaimed++
            }
        }
    }

    /** Crash/timeout ke baad task ko uski retry phase (ready/review) me wapas rakho, claim saaf karke. */
    private fun restoreRetryStatus(db: KanbanOpsDb, taskId: String, retry: String) {
        db.updateTaskWhere(
            taskId,
            linkedMapOf(
                "status" to retry,
                "claim_lock" to null,
                "claim_expires" to null,
                "worker_pid" to null,
                "worker_started_at" to null,
                "current_run_id" to null
            ),
            statusIn = listOf("running")
        )
    }

    private fun max(a: Int, b: Int): Int = if (a > b) a else b
}
