package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanTasks.Task

/**
 * Kanban task operations — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_db.py` ka operations hissa —
 * create_task / get_task / list_tasks / assign_task / link_tasks /
 * unlink_tasks / add_comment / attachments / board_stats / runs.
 * (Claim/complete/block wali lifecycle `KanbanLifecycle` me hai.)
 *
 * DB seam: baaki kanban modules ki tarah — har method asal ke ek SQL
 * statement ke barabar hai, rows `Map<String, Any?>` (sqlite3.Row ka
 * roop). Android impl `SQLiteDatabase` se wiring ke samay judega;
 * oracle/fake in-memory maps se.
 *
 * Dhyaan: `completion_contract` column asal me `kanban_db_connect`
 * ki optional-column migration se aata hai (base SCHEMA_SQL me nahi
 * hai) — Android DB impl ko woh migration chalani hogi, warna
 * create_task ka INSERT fail hoga.
 */
object KanbanOps {

    val VALID_WORKSPACE_KINDS: Set<String> = setOf("scratch", "worktree", "dir")
    val VALID_INITIAL_STATUSES: Set<String> = setOf("running", "blocked")
    val VALID_REASONING_EFFORTS: Set<String> =
        setOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra")

    /** Asal `KANBAN_ATTACHMENT_MAX_BYTES` — dashboard/tools/CLI ek cap. */
    const val ATTACHMENT_MAX_BYTES: Long = 25L * 1024 * 1024

    class AttachmentTooLarge(message: String) : IllegalArgumentException(message)

    /**
     * Statement-level DB seam. `updateTaskWhere` ek conditional UPDATE
     * hai: `statusIn` / `currentRunId` / `blockKindIsNull` /
     * `currentRunIdIsNull` diye gaye toh WHERE me judte hain — asal ke
     * CAS updates ka roop. Badli hui rows ki ginati lautata hai.
     */
    interface KanbanOpsDb {
        fun <T> writeTxn(block: () -> T): T
        fun taskRow(id: String): Map<String, Any?>?
        fun findTaskIdByIdempotencyKey(key: String): String?
        fun insertTask(values: Map<String, Any?>)
        fun updateTaskWhere(
            id: String,
            set: Map<String, Any?>,
            statusIn: List<String>? = null,
            currentRunId: Long? = null,
            blockKindIsNull: Boolean = false,
            currentRunIdIsNull: Boolean = false
        ): Int
        fun deleteTaskRow(id: String): Int
        fun listTaskRows(status: String?, assignee: String?, tenant: String?, limit: Int): List<Map<String, Any?>>
        fun allTaskRows(): List<Map<String, Any?>>
        fun parentIds(id: String): List<String>
        fun childIds(id: String): List<String>
        fun parentStatuses(id: String): List<String>
        fun insertLink(parentId: String, childId: String): Boolean
        fun deleteLink(parentId: String, childId: String): Boolean
        fun insertComment(taskId: String, author: String, body: String, createdAt: Long): Long
        fun commentRows(taskId: String): List<Map<String, Any?>>
        fun appendEvent(taskId: String, runId: Long?, kind: String, payloadJson: String?, createdAt: Long): Long
        fun eventRows(taskId: String): List<Map<String, Any?>>
        fun latestEventRow(taskId: String, kind: String, runId: Long?): Map<String, Any?>?
        fun insertRun(values: Map<String, Any?>): Long
        fun runRow(id: Long): Map<String, Any?>?
        fun runRows(taskId: String): List<Map<String, Any?>>
        fun updateRunWhere(id: Long, set: Map<String, Any?>, onlyIfOpen: Boolean): Int
        fun insertAttachment(values: Map<String, Any?>): Long
        fun attachmentRows(taskId: String): List<Map<String, Any?>>
        fun attachmentRow(id: Long): Map<String, Any?>?
        fun deleteAttachmentRow(id: Long): Int
        fun deleteRelations(taskId: String)
        fun statusCounts(): Map<String, Int>
        fun graphDb(): KanbanGraph.KanbanGraphDb
    }

    // ---- chhote helpers (asal ke module-level helpers) ----

    /** Asal `normalize_reasoning_effort`: khaali = null (inherit); galat value par error. */
    fun normalizeReasoningEffort(effort: String?): String? {
        val value = (effort ?: "").trim().lowercase()
        if (value.isEmpty()) return null
        if (value == "none" || value in VALID_REASONING_EFFORTS) return value
        val allowed = (listOf("none") + VALID_REASONING_EFFORTS).joinToString(", ")
        throw IllegalArgumentException("reasoning_effort must be one of $allowed, got $effort")
    }

    /** Asal `_validate_model_override`: provider bina model ke nahi chal sakta. */
    fun validateModelOverride(model: String?, provider: String?): Pair<String?, String?> {
        val m = model?.trim()?.takeIf { it.isNotEmpty() }
        val p = provider?.trim()?.takeIf { it.isNotEmpty() }
        if (p != null && m == null) {
            throw IllegalArgumentException("provider_override requires model_override")
        }
        return m to p
    }

    /** Asal `_parents_satisfied`: har parent done/archived ho. */
    fun parentsSatisfied(db: KanbanOpsDb, taskId: String): Boolean =
        db.parentStatuses(taskId).all { it == "done" || it == "archived" }

    /** Asal `unsatisfied_parents`: (id, status) jode jo done/archived nahi. */
    fun unsatisfiedParents(db: KanbanOpsDb, taskId: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (pid in db.parentIds(taskId)) {
            val row = db.taskRow(pid) ?: continue
            val st = KanbanTasks.optText(row, "status") ?: continue
            if (st != "done" && st != "archived") out.add(pid to st)
        }
        return out
    }

    fun payloadJson(payload: Map<String, Any?>?): String? =
        payload?.let { KanbanJson.dumpsCompact(it) }

    fun appendEvent(db: KanbanOpsDb, taskId: String, kind: String, payload: Map<String, Any?>?, nowSec: Long, runId: Long? = null): Long =
        db.appendEvent(taskId, runId, kind, payloadJson(payload), nowSec)

    // ---- create / read / update ----

    /**
     * Asal `create_task`. Status `initial_task_state` se (KanbanGraph —
     * oracle-verified port). Idempotency: maujood non-archived task ki
     * id wapas. Project-link wala hissa (projects.db) Android par seam
     * ke peeche hai — yaha sirf board-default project nahi judta;
     * project_id seedha diya gaya ho toh waisa hi likha jata hai.
     */
    fun createTask(
        db: KanbanOpsDb,
        title: String,
        body: String? = null,
        assignee: String? = null,
        createdBy: String? = null,
        workspaceKind: String? = null,
        workspacePath: String? = null,
        branchName: String? = null,
        tenant: String? = null,
        priority: Long = 0,
        parents: List<String> = emptyList(),
        triage: Boolean = false,
        idempotencyKey: String? = null,
        maxRuntimeSeconds: Long? = null,
        skills: List<String>? = null,
        maxRetries: Long? = null,
        modelOverride: String? = null,
        providerOverride: String? = null,
        reasoningEffort: String? = null,
        goalMode: Boolean = false,
        goalMaxTurns: Long? = null,
        initialStatus: String = "running",
        sessionId: String? = null,
        projectId: String? = null,
        creatorTaskId: String? = null,
        completionContract: String? = null,
        nowSec: Long = System.currentTimeMillis() / 1000,
        newId: () -> String = { KanbanGraph.newTaskId() }
    ): String {
        val contract = KanbanPrAcceptance.validateContract(completionContract)
        val (model, provider) = validateModelOverride(modelOverride, providerOverride)
        val effort = normalizeReasoningEffort(reasoningEffort)
        val canonicalAssignee = KanbanGraph.canonicalAssignee(assignee)
        if (title.isBlank()) throw IllegalArgumentException("title is required")
        if (initialStatus !in VALID_INITIAL_STATUSES) {
            throw IllegalArgumentException(
                "initial_status must be one of ${VALID_INITIAL_STATUSES.sorted()}, got $initialStatus"
            )
        }
        var kind = workspaceKind
        if (kind == null) kind = "scratch"
        if (kind !in VALID_WORKSPACE_KINDS) {
            throw IllegalArgumentException(
                "workspace_kind must be one of ${VALID_WORKSPACE_KINDS.sorted()}, got $kind"
            )
        }
        var branch = branchName?.trim()?.takeIf { it.isNotEmpty() }
        if (branch != null && kind != "worktree") {
            throw IllegalArgumentException("branch_name is only valid for worktree workspaces")
        }
        val parentList = parents.filter { it.isNotEmpty() }

        if (!idempotencyKey.isNullOrEmpty()) {
            db.findTaskIdByIdempotencyKey(idempotencyKey)?.let { return it }
        }

        var attempt = 0
        while (true) {
            val taskId = newId()
            try {
                db.writeTxn {
                    val (status, resolvedTenant) = KanbanGraph.initialTaskState(
                        db.graphDb(), parentList, initialStatus, triage, tenant
                    )
                    val values = linkedMapOf<String, Any?>(
                        "id" to taskId,
                        "title" to title.trim(),
                        "body" to body,
                        "assignee" to canonicalAssignee,
                        "status" to status,
                        "priority" to priority,
                        "created_by" to createdBy,
                        "created_at" to nowSec,
                        "workspace_kind" to kind,
                        "workspace_path" to workspacePath,
                        "branch_name" to branch,
                        "project_id" to projectId,
                        "tenant" to resolvedTenant,
                        "idempotency_key" to idempotencyKey,
                        "max_runtime_seconds" to maxRuntimeSeconds,
                        "skills" to skills?.let { KanbanJson.dumpsCompact(it) },
                        "max_retries" to maxRetries,
                        "model_override" to model,
                        "provider_override" to provider,
                        "reasoning_effort" to effort,
                        "goal_mode" to if (goalMode) 1L else 0L,
                        "goal_max_turns" to goalMaxTurns,
                        "session_id" to sessionId,
                        "completion_contract" to contract
                    )
                    db.insertTask(values)
                    for (pid in parentList) db.insertLink(pid, taskId)
                    appendEvent(
                        db, taskId, "created",
                        linkedMapOf(
                            "assignee" to canonicalAssignee,
                            "status" to status,
                            "parents" to parentList,
                            "creator_task_id" to creatorTaskId,
                            "tenant" to tenant,
                            "workspace_kind" to kind,
                            "workspace_path" to workspacePath,
                            "branch_name" to branch,
                            "project_id" to projectId,
                            "skills" to skills,
                            "goal_mode" to if (goalMode) true else null,
                            "model_override" to model,
                            "provider_override" to provider
                        ),
                        nowSec
                    )
                    if (status == "blocked") {
                        appendEvent(
                            db, taskId, "blocked",
                            mapOf(
                                "reason" to "initial_status",
                                "status" to "blocked",
                                "actor" to (createdBy ?: "user")
                            ),
                            nowSec
                        )
                    }
                    if (status == "todo") {
                        val gating = parentList.firstOrNull { pid ->
                            val st = db.taskRow(pid)?.let { KanbanTasks.optText(it, "status") }
                            st != "done" && st != "archived"
                        }
                        if (gating != null) {
                            appendEvent(
                                db, taskId, "dependency_wait",
                                mapOf("reason" to "parent_not_done", "parent" to gating), nowSec
                            )
                        }
                    }
                    KanbanGraph.inheritCreatorOrigin(db.graphDb(), taskId, creatorTaskId, nowSec)
                    if (parentList.isNotEmpty()) {
                        db.graphDb().inheritNotifySubs(taskId, parentList, nowSec)
                    }
                }
                return taskId
            } catch (e: Exception) {
                // Asal: id collision par ek retry. FakeDb/impl apni
                // duplicate-PK galti phenkta hai — sirf pehle attempt par.
                if (attempt >= 1 || !isIdCollision(e)) throw e
                attempt++
            }
        }
    }

    private fun isIdCollision(e: Exception): Boolean {
        val msg = (e.message ?: "").lowercase()
        return "unique" in msg || "duplicate" in msg || "constraint" in msg
    }

    /** Asal `get_task`. */
    fun getTask(db: KanbanOpsDb, taskId: String): Task? =
        db.taskRow(taskId)?.let { Task.fromRow(it) }

    /** Asal `list_tasks`: status/assignee/tenant filter, priority DESC + created_at ASC (asal order). */
    fun listTasks(
        db: KanbanOpsDb,
        status: String? = null,
        assignee: String? = null,
        tenant: String? = null,
        limit: Int = 200
    ): List<Task> = db.listTaskRows(status, assignee, tenant, limit).map { Task.fromRow(it) }

    /** Asal `assign_task`: maujood task par assignee badlo; false jab task na ho. */
    fun assignTask(db: KanbanOpsDb, taskId: String, profile: String?, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        val canonical = KanbanGraph.canonicalAssignee(profile)
        return db.writeTxn {
            val changed = db.updateTaskWhere(taskId, mapOf("assignee" to canonical))
            if (changed != 1) return@writeTxn false
            appendEvent(db, taskId, "assigned", mapOf("assignee" to canonical), nowSec)
            true
        }
    }

    /** Asal `set_model_override` / `set_reasoning_effort`. */
    fun setModelOverride(db: KanbanOpsDb, taskId: String, model: String?, provider: String?): Boolean {
        val (m, p) = validateModelOverride(model, provider)
        return db.updateTaskWhere(taskId, mapOf("model_override" to m, "provider_override" to p)) == 1
    }

    fun setReasoningEffort(db: KanbanOpsDb, taskId: String, effort: String?): Boolean {
        val e = normalizeReasoningEffort(effort)
        return db.updateTaskWhere(taskId, mapOf("reasoning_effort" to e)) == 1
    }

    /** Asal `edit_task`: title/body badlav (khaali title mana hai). */
    fun editTask(db: KanbanOpsDb, taskId: String, title: String? = null, body: String? = null): Boolean {
        val set = linkedMapOf<String, Any?>()
        if (title != null) {
            if (title.isBlank()) throw IllegalArgumentException("title is required")
            set["title"] = title.trim()
        }
        if (body != null) set["body"] = body
        if (set.isEmpty()) return db.taskRow(taskId) != null
        return db.updateTaskWhere(taskId, set) == 1
    }

    // ---- links ----

    /** Asal `_would_cycle`: child se shuru karke parents par chadho; parentId mile toh cycle. */
    fun wouldCycle(db: KanbanOpsDb, parentId: String, childId: String): Boolean {
        // Asal `_would_cycle`: child_id se CHILD edges par neeche
        // chalo — parent_id waha mile toh woh child ka descendant
        // hai aur naya edge cycle banayega.
        val seen = mutableSetOf<String>()
        val stack = ArrayDeque<String>()
        stack.add(childId)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            if (cur == parentId) return true
            if (!seen.add(cur)) continue
            for (c in db.childIds(cur)) stack.add(c)
        }
        return false
    }

    /**
     * Asal `link_tasks`: parent -> child edge. Cycle par ValueError.
     * Dono tasks maujood hone chahiye. Pehle se link ho toh false.
     */
    fun linkTasks(db: KanbanOpsDb, parentId: String, childId: String, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        if (db.taskRow(parentId) == null) throw IllegalArgumentException("unknown parent task: $parentId")
        if (db.taskRow(childId) == null) throw IllegalArgumentException("unknown child task: $childId")
        if (wouldCycle(db, parentId, childId)) {
            throw IllegalArgumentException("link $parentId -> $childId would create a cycle")
        }
        return db.writeTxn {
            val inserted = db.insertLink(parentId, childId)
            if (inserted) {
                appendEvent(db, childId, "linked", mapOf("parent" to parentId, "child" to childId), nowSec)
            }
            inserted
        }
    }

    /** Asal `unlink_tasks`. */
    fun unlinkTasks(db: KanbanOpsDb, parentId: String, childId: String, nowSec: Long = System.currentTimeMillis() / 1000): Boolean =
        db.writeTxn {
            val removed = db.deleteLink(parentId, childId)
            if (removed) {
                appendEvent(db, childId, "unlinked", mapOf("parent" to parentId, "child" to childId), nowSec)
            }
            removed
        }

    // ---- comments / events / runs ----

    /**
     * Asal `add_comment`: body/author khaali ho toh error; values
     * strip hokar likhe jate hain aur `commented` event
     * {author, len} judta hai. Comment id lautata hai.
     */
    fun addComment(db: KanbanOpsDb, taskId: String, author: String, body: String, nowSec: Long = System.currentTimeMillis() / 1000): Long {
        if (body.isBlank()) throw IllegalArgumentException("comment body is required")
        if (author.isBlank()) throw IllegalArgumentException("comment author is required")
        if (db.taskRow(taskId) == null) throw IllegalArgumentException("unknown task: $taskId")
        return db.writeTxn {
            val id = db.insertComment(taskId, author.trim(), body.trim(), nowSec)
            appendEvent(
                db, taskId, "commented",
                mapOf("author" to author, "len" to body.codePointCount(0, body.length).toLong()),
                nowSec
            )
            id
        }
    }

    fun listComments(db: KanbanOpsDb, taskId: String): List<KanbanTasks.Comment> =
        db.commentRows(taskId).map { KanbanTasks.Comment.fromRow(it) }

    fun listEvents(db: KanbanOpsDb, taskId: String): List<KanbanTasks.Event> =
        db.eventRows(taskId).map { KanbanTasks.Event.fromRow(it) }

    fun listRuns(db: KanbanOpsDb, taskId: String): List<KanbanTasks.Run> =
        db.runRows(taskId).map { KanbanTasks.Run.fromRow(it) }

    fun getRun(db: KanbanOpsDb, runId: Long): KanbanTasks.Run? =
        db.runRow(runId)?.let { KanbanTasks.Run.fromRow(it) }

    fun latestRun(db: KanbanOpsDb, taskId: String): KanbanTasks.Run? =
        db.runRows(taskId).maxByOrNull { it["id"] as? Long ?: 0L }?.let { KanbanTasks.Run.fromRow(it) }

    /** Asal `latest_summary`: sabse naye khatm hue run ka summary. */
    fun latestSummary(db: KanbanOpsDb, taskId: String): String? =
        db.runRows(taskId)
            .filter { it["ended_at"] != null }
            .maxByOrNull { it["id"] as? Long ?: 0L }
            ?.let { KanbanTasks.optText(it, "summary") }

    // ---- attachments (metadata; blob seam upar ki layer ka hai) ----

    /** Asal `_safe_attachment_name`: path hisse hatao, khaali/dot naam mana. */
    fun safeAttachmentName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/').trim()
        if (base.isEmpty() || base == "." || base == "..") {
            throw IllegalArgumentException("invalid attachment filename: $raw")
        }
        return base
    }

    /**
     * Asal `add_attachment` ka metadata hissa. Blob likhna caller ka
     * kaam hai (stored_path wahi deta hai); size cap yahi lagta hai.
     */
    fun addAttachment(
        db: KanbanOpsDb,
        taskId: String,
        filename: String,
        storedPath: String,
        contentType: String?,
        size: Long,
        uploadedBy: String?,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Long {
        if (size > ATTACHMENT_MAX_BYTES) {
            throw AttachmentTooLarge("attachment is $size bytes; limit is $ATTACHMENT_MAX_BYTES")
        }
        if (db.taskRow(taskId) == null) throw IllegalArgumentException("unknown task: $taskId")
        return db.insertAttachment(
            linkedMapOf(
                "task_id" to taskId,
                "filename" to safeAttachmentName(filename),
                "stored_path" to storedPath,
                "content_type" to contentType,
                "size" to size,
                "uploaded_by" to uploadedBy,
                "created_at" to nowSec
            )
        )
    }

    fun listAttachments(db: KanbanOpsDb, taskId: String): List<KanbanTasks.Attachment> =
        db.attachmentRows(taskId).map { KanbanTasks.Attachment.fromRow(it) }

    fun getAttachment(db: KanbanOpsDb, attachmentId: Long): KanbanTasks.Attachment? =
        db.attachmentRow(attachmentId)?.let { KanbanTasks.Attachment.fromRow(it) }

    /** Asal `delete_attachment`: hata hua row lautata hai (blob hatana caller ka). */
    fun deleteAttachment(db: KanbanOpsDb, attachmentId: Long): KanbanTasks.Attachment? {
        val existing = getAttachment(db, attachmentId) ?: return null
        return if (db.deleteAttachmentRow(attachmentId) == 1) existing else null
    }

    // ---- stats ----

    /**
     * Asal `board_stats`: status ginati + assignee-wise ginati +
     * kul. Aakaar dashboard/CLI dono istemal karte hain.
     */
    fun boardStats(db: KanbanOpsDb): Map<String, Any?> {
        val counts = db.statusCounts()
        val byAssignee = linkedMapOf<String, MutableMap<String, Int>>()
        var total = 0
        for (row in db.allTaskRows()) {
            total++
            val assignee = KanbanTasks.optText(row, "assignee") ?: "(unassigned)"
            val status = KanbanTasks.optText(row, "status") ?: continue
            val m = byAssignee.getOrPut(assignee) { mutableMapOf() }
            m[status] = (m[status] ?: 0) + 1
        }
        return linkedMapOf(
            "total" to total,
            "by_status" to counts,
            "by_assignee" to byAssignee
        )
    }

    /** Asal `known_assignees`: board par dikhe assignees + unki ginati. */
    fun knownAssignees(db: KanbanOpsDb): List<Map<String, Any?>> {
        val counts = mutableMapOf<String, Int>()
        for (row in db.allTaskRows()) {
            val a = KanbanTasks.optText(row, "assignee") ?: continue
            counts[a] = (counts[a] ?: 0) + 1
        }
        return counts.entries.sortedBy { it.key }.map {
            mapOf("name" to it.key, "task_count" to it.value)
        }
    }
}
