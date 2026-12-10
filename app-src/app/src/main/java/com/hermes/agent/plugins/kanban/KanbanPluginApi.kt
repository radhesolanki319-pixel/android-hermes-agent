package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanOps.KanbanOpsDb
import com.hermes.agent.plugins.kanban.KanbanTasks.Task

/**
 * Kanban dashboard plugin_api — data layer — PARITY_LIST §12
 * (Kanban board system).
 *
 * Asal roop: `plugins/kanban/dashboard/plugin_api.py` (FastAPI
 * router). Android par HTTP server is layer ka caller hai (app ka
 * apna API server ya ek dashboard screen) — yaha har route ke
 * peeche ka data/hisaab hai, asal ke aakaaro me:
 * board, task detail, create/patch/delete, comments, links, bulk,
 * diagnostics, active workers, runs, stats, assignees, workflow.
 *
 * Galtiyaan asal ke HTTP codes ke badle [ApiError] me aati hain
 * (status + detail) taaki HTTP layer seedha map kar sake. Jhoota
 * data kabhi nahi: jo cheez wired nahi (jaise worker log file)
 * waha saaf 404/501 wala ApiError hai.
 */
object KanbanPluginApi {

    class ApiError(val status: Int, val detail: String) : Exception(detail)

    private fun requireTask(db: KanbanOpsDb, taskId: String): Task =
        KanbanOps.getTask(db, taskId) ?: throw ApiError(404, "task $taskId not found")

    /** Asal `_task_dict` + diagnostics chipkaye hue. */
    fun taskDict(
        db: KanbanOpsDb,
        task: Task,
        nowSec: Long = System.currentTimeMillis() / 1000,
        withDiagnostics: Boolean = true
    ): Map<String, Any?> {
        val dict = LinkedHashMap(KanbanTasks.taskToDict(task))
        dict["latest_summary"] = KanbanOps.latestSummary(db, task.id)
        dict["parents"] = db.parentIds(task.id)
        dict["children"] = db.childIds(task.id)
        if (withDiagnostics) {
            val diags = KanbanDiagnostics.computeTaskDiagnostics(
                task,
                KanbanOps.listEvents(db, task.id),
                KanbanOps.listRuns(db, task.id),
                nowSec,
                graph = KanbanDiagnostics.GraphContext(
                    parents = db.parentIds(task.id).mapNotNull { pid ->
                        KanbanOps.getTask(db, pid)?.let { pid to it.status }
                    },
                    children = db.childIds(task.id).mapNotNull { cid ->
                        KanbanOps.getTask(db, cid)?.let { cid to it.status }
                    }
                )
            )
            if (diags.isNotEmpty()) {
                dict["diagnostics"] = diags.map { it.toDict() }
                val worst = diags.maxByOrNull {
                    KanbanDiagnostics.SEVERITY_ORDER.indexOf(it.severity)
                }
                dict["warnings_summary"] = mapOf(
                    "count" to diags.size.toLong(),
                    "worst_severity" to worst?.severity
                )
            }
        }
        return dict
    }

    /** Asal `GET /board`: poora board — tasks (diagnostics ke saath), columns, ginati. */
    fun board(db: KanbanOpsDb, boardSlug: String, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, Any?> {
        val tasks = db.allTaskRows().map { Task.fromRow(it) }
        return linkedMapOf(
            "board" to boardSlug,
            "columns" to KanbanWorkflow.DEFAULT_WORKFLOW.toDict()["columns"],
            "tasks" to tasks.map { taskDict(db, it, nowSec) },
            "counts" to db.statusCounts()
        )
    }

    /** Asal `GET /tasks/{id}`: task + comments + runs + attachments + events. */
    fun taskDetail(db: KanbanOpsDb, taskId: String, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, Any?> {
        val task = requireTask(db, taskId)
        val dict = LinkedHashMap(taskDict(db, task, nowSec))
        dict["comments"] = KanbanOps.listComments(db, taskId).map {
            linkedMapOf(
                "id" to it.id, "task_id" to it.taskId, "author" to it.author,
                "body" to it.body, "created_at" to it.createdAt
            )
        }
        dict["runs"] = KanbanOps.listRuns(db, taskId).map { runDict(it) }
        dict["attachments"] = KanbanOps.listAttachments(db, taskId).map {
            linkedMapOf(
                "id" to it.id, "task_id" to it.taskId, "filename" to it.filename,
                "stored_path" to it.storedPath, "content_type" to it.contentType,
                "size" to it.size, "uploaded_by" to it.uploadedBy, "created_at" to it.createdAt
            )
        }
        dict["events"] = KanbanOps.listEvents(db, taskId).map {
            linkedMapOf(
                "id" to it.id, "task_id" to it.taskId, "run_id" to it.runId,
                "kind" to it.kind,
                "payload" to it.payload?.let { p -> KanbanGraph.jsonDict(KanbanJson.dumpsCompact(p)) },
                "created_at" to it.createdAt
            )
        }
        return dict
    }

    private fun runDict(run: KanbanTasks.Run): Map<String, Any?> = linkedMapOf(
        "id" to run.id, "task_id" to run.taskId, "profile" to run.profile,
        "step_key" to run.stepKey, "status" to run.status,
        "claim_lock" to run.claimLock, "claim_expires" to run.claimExpires,
        "worker_pid" to run.workerPid, "max_runtime_seconds" to run.maxRuntimeSeconds,
        "last_heartbeat_at" to run.lastHeartbeatAt, "started_at" to run.startedAt,
        "ended_at" to run.endedAt, "outcome" to run.outcome,
        "summary" to run.summary, "error" to run.error
    )

    /** Asal `POST /tasks`. */
    fun createTask(
        db: KanbanOpsDb,
        payload: Map<String, Any?>,
        nowSec: Long = System.currentTimeMillis() / 1000,
        newId: () -> String = { KanbanGraph.newTaskId() }
    ): Map<String, Any?> {
        val title = payload["title"] as? String
            ?: throw ApiError(422, "title is required")
        try {
            val id = KanbanOps.createTask(
                db,
                title = title,
                body = payload["body"] as? String,
                assignee = payload["assignee"] as? String,
                createdBy = payload["created_by"] as? String,
                workspaceKind = payload["workspace_kind"] as? String,
                workspacePath = payload["workspace_path"] as? String,
                branchName = payload["branch_name"] as? String,
                tenant = payload["tenant"] as? String,
                priority = (payload["priority"] as? Number)?.toLong() ?: 0L,
                parents = (payload["parents"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                triage = payload["triage"] == true,
                idempotencyKey = payload["idempotency_key"] as? String,
                maxRuntimeSeconds = (payload["max_runtime_seconds"] as? Number)?.toLong(),
                skills = (payload["skills"] as? List<*>)?.mapNotNull { it as? String },
                maxRetries = (payload["max_retries"] as? Number)?.toLong(),
                modelOverride = payload["model_override"] as? String,
                providerOverride = payload["provider_override"] as? String,
                reasoningEffort = payload["reasoning_effort"] as? String,
                goalMode = payload["goal_mode"] == true,
                goalMaxTurns = (payload["goal_max_turns"] as? Number)?.toLong(),
                sessionId = payload["session_id"] as? String,
                projectId = payload["project_id"] as? String,
                completionContract = payload["completion_contract"] as? String,
                nowSec = nowSec,
                newId = newId
            )
            return taskDict(db, requireTask(db, id), nowSec)
        } catch (e: IllegalArgumentException) {
            throw ApiError(422, e.message ?: "invalid task")
        }
    }

    /**
     * Asal `PATCH /tasks/{id}`: status badlav workflow ke manual
     * matrix se jaanch kar, kernel transitions se lagta hai
     * (done -> complete, blocked -> block, review -> request_review,
     * baaki seedha status set sirf wahi jo matrix ijazat de).
     */
    fun patchTask(
        db: KanbanOpsDb,
        taskId: String,
        payload: Map<String, Any?>,
        actor: String = "dashboard",
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Map<String, Any?> {
        val task = requireTask(db, taskId)
        if (payload.containsKey("title") || payload.containsKey("body")) {
            KanbanOps.editTask(db, taskId, payload["title"] as? String, payload["body"] as? String)
        }
        if (payload.containsKey("assignee")) {
            KanbanOps.assignTask(db, taskId, payload["assignee"] as? String, nowSec)
        }
        if (payload.containsKey("priority")) {
            val p = (payload["priority"] as? Number)?.toLong()
                ?: throw ApiError(422, "priority must be a number")
            db.updateTaskWhere(taskId, mapOf("priority" to p))
        }
        if (payload.containsKey("model_override") || payload.containsKey("provider_override")) {
            try {
                KanbanOps.setModelOverride(
                    db, taskId,
                    payload["model_override"] as? String, payload["provider_override"] as? String
                )
            } catch (e: IllegalArgumentException) {
                throw ApiError(422, e.message ?: "invalid model override")
            }
        }
        if (payload.containsKey("reasoning_effort")) {
            try {
                KanbanOps.setReasoningEffort(db, taskId, payload["reasoning_effort"] as? String)
            } catch (e: IllegalArgumentException) {
                throw ApiError(422, e.message ?: "invalid reasoning effort")
            }
        }
        val target = payload["status"] as? String
        if (target != null && target != task.status) {
            applyStatus(db, task, target, payload, actor, nowSec)
        }
        return taskDict(db, requireTask(db, taskId), nowSec)
    }

    private fun applyStatus(
        db: KanbanOpsDb,
        task: Task,
        target: String,
        payload: Map<String, Any?>,
        actor: String,
        nowSec: Long
    ) {
        val workflow = KanbanWorkflow.DEFAULT_WORKFLOW
        if (!workflow.canMove(task.status, target)) {
            throw ApiError(409, "cannot move ${task.status} -> $target")
        }
        val ok = when (target) {
            "done" -> KanbanLifecycle.completeTask(
                db, task.id,
                result = payload["result"] as? String,
                summary = payload["summary"] as? String,
                force = true,
                nowSec = nowSec
            )
            "blocked" -> KanbanLifecycle.blockTask(
                db, task.id,
                reason = payload["reason"] as? String,
                kind = payload["block_kind"] as? String,
                nowSec = nowSec
            )
            "review" -> KanbanLifecycle.requestReview(
                db, task.id,
                summary = payload["summary"] as? String,
                force = true,
                nowSec = nowSec
            )
            "archived" -> KanbanLifecycle.archiveTask(db, task.id, nowSec)
            "ready", "todo", "triage", "scheduled" -> when {
                task.status == "blocked" || task.status == "scheduled" ->
                    KanbanLifecycle.unblockTask(db, task.id, nowSec)
                target == "scheduled" -> KanbanLifecycle.scheduleTask(
                    db, task.id, reason = payload["reason"] as? String, nowSec = nowSec
                )
                else -> {
                    // Seedha manual set — asal _set_status_direct ki tarah,
                    // lekin sirf matrix-ijazat wale moves par (upar jaanch ho chuki).
                    db.updateTaskWhere(task.id, mapOf("status" to target)) == 1
                }
            }
            else -> throw ApiError(422, "unknown status $target")
        }
        if (!ok) throw ApiError(409, "status change ${task.status} -> $target was refused")
    }

    /** Asal `DELETE /tasks/{id}` (hard delete; asal dashboard yahi karta hai). */
    fun deleteTask(db: KanbanOpsDb, taskId: String, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, Any?> {
        requireTask(db, taskId)
        if (!KanbanLifecycle.deleteTask(db, taskId, nowSec)) throw ApiError(404, "task $taskId not found")
        return mapOf("deleted" to taskId)
    }

    /** Asal `POST /tasks/{id}/comments`. */
    fun addComment(
        db: KanbanOpsDb,
        taskId: String,
        author: String,
        body: String,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Map<String, Any?> {
        requireTask(db, taskId)
        // `commented` event KanbanOps.addComment khud lagata hai (asal add_comment jaisa).
        val id = KanbanOps.addComment(db, taskId, author, body, nowSec)
        return mapOf("id" to id, "task_id" to taskId, "author" to author, "body" to body, "created_at" to nowSec)
    }

    /** Asal `POST /links` + `DELETE /links`. */
    fun addLink(db: KanbanOpsDb, parentId: String, childId: String, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, Any?> {
        try {
            val inserted = KanbanOps.linkTasks(db, parentId, childId, nowSec)
            return mapOf("parent_id" to parentId, "child_id" to childId, "created" to inserted)
        } catch (e: IllegalArgumentException) {
            throw ApiError(422, e.message ?: "invalid link")
        }
    }

    fun deleteLink(db: KanbanOpsDb, parentId: String, childId: String, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, Any?> {
        val removed = KanbanOps.unlinkTasks(db, parentId, childId, nowSec)
        if (!removed) throw ApiError(404, "link $parentId -> $childId not found")
        return mapOf("parent_id" to parentId, "child_id" to childId, "deleted" to true)
    }

    /** Asal `POST /tasks/bulk`: har entry par patch; ek ki galti baakiyon ko nahi rok-ti. */
    fun bulkUpdate(
        db: KanbanOpsDb,
        taskIds: List<String>,
        payload: Map<String, Any?>,
        actor: String = "dashboard",
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Map<String, Any?> {
        val results = mutableListOf<Map<String, Any?>>()
        for (tid in taskIds) {
            val entry = linkedMapOf<String, Any?>("task_id" to tid)
            try {
                patchTask(db, tid, payload, actor, nowSec)
                entry["ok"] = true
            } catch (e: ApiError) {
                entry["ok"] = false
                entry["error"] = e.detail
            } catch (e: Exception) {
                entry["ok"] = false
                entry["error"] = e.message
            }
            results.add(entry)
        }
        return mapOf("results" to results)
    }

    /** Asal `GET /diagnostics`: saare tasks ki diagnostics. */
    fun diagnostics(db: KanbanOpsDb, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, Any?> {
        val perTask = linkedMapOf<String, Any?>()
        var total = 0
        for (row in db.allTaskRows()) {
            val task = Task.fromRow(row)
            val diags = KanbanDiagnostics.computeTaskDiagnostics(
                task, KanbanOps.listEvents(db, task.id), KanbanOps.listRuns(db, task.id), nowSec
            )
            if (diags.isNotEmpty()) {
                perTask[task.id] = diags.map { it.toDict() }
                total += diags.size
            }
        }
        return mapOf("tasks" to perTask, "total" to total.toLong())
    }

    /** Asal `GET /workers/active`: running tasks + unke worker/claim ki halat. */
    fun activeWorkers(db: KanbanOpsDb, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, Any?> {
        val workers = db.listTaskRows("running", null, null, Int.MAX_VALUE).map { row ->
            val task = Task.fromRow(row)
            linkedMapOf<String, Any?>(
                "task_id" to task.id,
                "title" to task.title,
                "assignee" to task.assignee,
                "worker_pid" to task.workerPid,
                "claim_lock" to task.claimLock,
                "claim_expires" to task.claimExpires,
                "last_heartbeat_at" to task.lastHeartbeatAt,
                "started_at" to task.startedAt,
                "current_run_id" to task.currentRunId
            )
        }
        return mapOf("workers" to workers, "count" to workers.size.toLong())
    }

    /** Asal `GET /runs/{id}` + `/inspect` ka data hissa. */
    fun runDetail(db: KanbanOpsDb, runId: Long): Map<String, Any?> {
        val run = KanbanOps.getRun(db, runId) ?: throw ApiError(404, "run $runId not found")
        val dict = LinkedHashMap(runDict(run))
        dict["events"] = KanbanOps.listEvents(db, run.taskId)
            .filter { it.runId == runId }
            .map {
                linkedMapOf(
                    "id" to it.id, "kind" to it.kind, "created_at" to it.createdAt,
                    "payload" to it.payload?.let { p -> KanbanGraph.jsonDict(KanbanJson.dumpsCompact(p)) }
                )
            }
        return dict
    }

    /** Asal `GET /stats` + `GET /assignees` + `GET /workflow`. */
    fun stats(db: KanbanOpsDb): Map<String, Any?> = KanbanOps.boardStats(db)

    fun assignees(db: KanbanOpsDb): Map<String, Any?> =
        mapOf("assignees" to KanbanOps.knownAssignees(db))

    fun workflow(): Map<String, Any?> = KanbanWorkflow.DEFAULT_WORKFLOW.toDict()
}
