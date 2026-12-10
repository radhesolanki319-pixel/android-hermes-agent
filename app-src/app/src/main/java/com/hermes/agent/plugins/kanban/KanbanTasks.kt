package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanJson.Value

/**
 * Kanban task/record types + row mapping — PARITY_LIST §12 (Kanban
 * board system).
 *
 * Asal roop: `hermes_cli/kanban_db.py` ke dataclasses (Task, Run,
 * Comment, Attachment, Event) + `from_row` constructors, aur
 * `hermes_cli/kanban_output.py` ke text/JSON helpers. Row yaha
 * `Map<String, Any?>` hai (Room/SQLite row ka aakaar) — asal
 * `sqlite3.Row` jaisi hi: missing column par required wale throw
 * karte hain, optional wale default lete hain.
 *
 * Asal niyam (akshar-ba-akshar):
 * - `_lossy_text`: bytes -> UTF-8 (U+FFFD), baaki jaisa hai waisa.
 * - `_row_get`: column SELECT/schema me na ho toh default.
 * - `_json_or`: kharab/khaali JSON text par default.
 * - Task: required columns seedhe (missing par throw); optional
 *   columns NULL jab row me na hon; empty-is-null columns me ""
 *   (aur 0) -> null; `consecutive_failures` purane
 *   `spawn_failures` se fallback; `last_failure_error` purane
 *   `last_spawn_error` se fallback; `skills` JSON list -> sirf
 *   truthy items ki str list, list na ho toh null; `goal_mode`
 *   bool; `block_recurrences` int (missing/None -> 0).
 */
object KanbanTasks {

    /** Typed block reasons — asal `VALID_BLOCK_KINDS`. */
    val VALID_BLOCK_KINDS: Set<String> = setOf("dependency", "needs_input", "capability", "transient")

    /** Same-reason block -> unblock -> re-block cycles, triage routing se pehle. */
    const val BLOCK_RECURRENCE_LIMIT: Int = 2

    /** Asal `VALID_WORKSPACE_KINDS`. */
    val VALID_WORKSPACE_KINDS: Set<String> = setOf("scratch", "worktree", "dir")

    /** Asal `VALID_INITIAL_STATUSES`. */
    val VALID_INITIAL_STATUSES: Set<String> = setOf("running", "blocked")

    // --- micro-helpers (asal `_lossy_text` / `_row_get` / `_json_or` / `_opt_int`) ---

    /** bytes -> UTF-8 (kharab bytes U+FFFD); baaki jaisa hai waisa. */
    fun lossyText(value: Any?): Any? = when (value) {
        is ByteArray -> String(value, Charsets.UTF_8)
        else -> value
    }

    fun rowGet(row: Map<String, Any?>, col: String, default: Any? = null): Any? =
        if (row.containsKey(col)) row[col] else default

    /** JSON text column decode; kharab/khaali par [default]. */
    fun jsonOr(value: Any?, default: Value? = null): Value? {
        val text = lossyText(value) as? String ?: return default
        if (text.isEmpty()) return default
        return try {
            KanbanJson.parse(text)
        } catch (e: Exception) {
            default
        }
    }

    /** `int(value)` ya null jab value null ho. */
    fun optInt(value: Any?): Long? = when (value) {
        null -> null
        is Number -> value.toLong()
        is String -> value.toLongOrNull()
            ?: throw IllegalArgumentException("invalid integer: '$value'")
        is Boolean -> if (value) 1L else 0L
        else -> throw IllegalArgumentException("invalid integer: '$value'")
    }

    fun optText(row: Map<String, Any?>, col: String): String? {
        val v = lossyText(rowGet(row, col)) ?: return null
        return v.toString()
    }

    /** Missing column par throw (asal `row[col]`), null par null. */
    fun reqOptText(row: Map<String, Any?>, col: String): String? {
        if (!row.containsKey(col)) throw IllegalArgumentException("missing required column '$col'")
        val v = lossyText(row[col]) ?: return null
        return v.toString()
    }

    /** Missing column ya null par throw (asal `row[col]` + NOT NULL schema). */
    fun reqText(row: Map<String, Any?>, col: String): String {
        if (!row.containsKey(col)) throw IllegalArgumentException("missing required column '$col'")
        return (lossyText(row[col]) ?: throw IllegalArgumentException("null required column '$col'")).toString()
    }

    fun reqLong(row: Map<String, Any?>, col: String): Long {
        if (!row.containsKey(col)) throw IllegalArgumentException("missing required column '$col'")
        return optInt(row[col]) ?: throw IllegalArgumentException("null required column '$col'")
    }

    /** Missing column par throw, null par null (asal `row[col]` + `_opt_int`). */
    fun reqOptInt(row: Map<String, Any?>, col: String): Long? {
        if (!row.containsKey(col)) throw IllegalArgumentException("missing required column '$col'")
        return optInt(row[col])
    }

    /** Missing column par throw, null/khaali par null (asal `row[col]` + `_json_or`). */
    fun reqJson(row: Map<String, Any?>, col: String): Value? {
        if (!row.containsKey(col)) throw IllegalArgumentException("missing required column '$col'")
        return jsonOr(lossyText(row[col]))
    }

    // --- dataclasses ---

    /** `tasks` table ki ek row — asal `Task` dataclass. */
    data class Task(
        val id: String,
        val title: String,
        val body: String?,
        val assignee: String?,
        val status: String,
        val priority: Long,
        val createdBy: String?,
        val createdAt: Long,
        val startedAt: Long?,
        val completedAt: Long?,
        val workspaceKind: String,
        val workspacePath: String?,
        val claimLock: String?,
        val claimExpires: Long?,
        val tenant: String?,
        val branchName: String? = null,
        val projectId: String? = null,
        val result: String? = null,
        val idempotencyKey: String? = null,
        val consecutiveFailures: Long = 0,
        val workerPid: Long? = null,
        val lastFailureError: String? = null,
        val maxRuntimeSeconds: Long? = null,
        val lastHeartbeatAt: Long? = null,
        val currentRunId: Long? = null,
        val workflowTemplateId: String? = null,
        val currentStepKey: String? = null,
        val skills: List<String>? = null,
        val modelOverride: String? = null,
        val providerOverride: String? = null,
        val reasoningEffort: String? = null,
        val maxRetries: Long? = null,
        val goalMode: Boolean = false,
        val goalMaxTurns: Long? = null,
        val sessionId: String? = null,
        val blockKind: String? = null,
        val blockRecurrences: Long = 0,
        val completionContract: String? = null
    ) {
        companion object {
            /** Har schema version me maujood columns (SELECT me na hon toh throw). */
            val REQUIRED_COLUMNS: List<String> = listOf(
                "id", "title", "body", "assignee", "status", "priority", "created_by", "created_at",
                "started_at", "completed_at", "workspace_kind", "workspace_path", "claim_lock", "claim_expires"
            )

            /** Baad me jude columns — row me na hon toh NULL. */
            val OPTIONAL_COLUMNS: List<String> = listOf(
                "branch_name", "project_id", "tenant", "result", "idempotency_key", "worker_pid",
                "max_runtime_seconds", "last_heartbeat_at", "current_run_id", "workflow_template_id",
                "current_step_key", "max_retries", "session_id", "completion_contract"
            )

            /** Text columns jaha "" ka matlab "not set" hai. */
            val EMPTY_IS_NULL_COLUMNS: List<String> = listOf(
                "model_override", "provider_override", "reasoning_effort", "goal_max_turns", "block_kind"
            )

            fun fromRow(row: Map<String, Any?>): Task {
                fun g(col: String, default: Any? = null): Any? = lossyText(rowGet(row, col, default))
                fun emptyIsNull(col: String): Any? {
                    val v = g(col) ?: return null
                    // Python `g(col) or None`: falsy ("", 0, False) -> None.
                    if (v is String && v.isEmpty()) return null
                    if (v is Number && v.toLong() == 0L) return null
                    if (v is Boolean && !v) return null
                    return v
                }
                val parsedSkills = jsonOr(g("skills"))
                val skillsValue: List<String>? = if (parsedSkills is Value.Arr) {
                    parsedSkills.items.filter { isTruthy(it) }.map { pythonStr(it) }
                } else {
                    null
                }
                val goalModeRaw = g("goal_mode")
                return Task(
                    id = reqText(row, "id"),
                    title = reqText(row, "title"),
                    body = optText(row, "body"),
                    assignee = optText(row, "assignee"),
                    status = reqText(row, "status"),
                    priority = reqLong(row, "priority"),
                    createdBy = optText(row, "created_by"),
                    createdAt = reqLong(row, "created_at"),
                    startedAt = optInt(g("started_at")),
                    completedAt = optInt(g("completed_at")),
                    workspaceKind = reqText(row, "workspace_kind"),
                    workspacePath = optText(row, "workspace_path"),
                    claimLock = optText(row, "claim_lock"),
                    claimExpires = optInt(g("claim_expires")),
                    tenant = optText(row, "tenant"),
                    branchName = optText(row, "branch_name"),
                    projectId = optText(row, "project_id"),
                    result = optText(row, "result"),
                    idempotencyKey = optText(row, "idempotency_key"),
                    consecutiveFailures = optInt(
                        g("consecutive_failures", g("spawn_failures", 0))
                    ) ?: 0L,
                    workerPid = optInt(g("worker_pid")),
                    lastFailureError = (g("last_failure_error", g("last_spawn_error")) as? String),
                    maxRuntimeSeconds = optInt(g("max_runtime_seconds")),
                    lastHeartbeatAt = optInt(g("last_heartbeat_at")),
                    currentRunId = optInt(g("current_run_id")),
                    workflowTemplateId = optText(row, "workflow_template_id"),
                    currentStepKey = optText(row, "current_step_key"),
                    skills = skillsValue,
                    modelOverride = emptyIsNull("model_override") as? String,
                    providerOverride = emptyIsNull("provider_override") as? String,
                    reasoningEffort = emptyIsNull("reasoning_effort") as? String,
                    maxRetries = optInt(g("max_retries")),
                    goalMode = isTruthyValue(goalModeRaw),
                    goalMaxTurns = optInt(emptyIsNull("goal_max_turns")),
                    sessionId = optText(row, "session_id"),
                    blockKind = emptyIsNull("block_kind") as? String,
                    blockRecurrences = optInt(g("block_recurrences") ?: 0) ?: 0L,
                    completionContract = optText(row, "completion_contract")
                )
            }
        }
    }

    /** Ek task par ek koshish (`task_runs` row). */
    data class Run(
        val id: Long,
        val taskId: String,
        val profile: String?,
        val stepKey: String?,
        val status: String,
        val claimLock: String?,
        val claimExpires: Long?,
        val workerPid: Long?,
        val maxRuntimeSeconds: Long?,
        val lastHeartbeatAt: Long?,
        val startedAt: Long,
        val endedAt: Long?,
        val outcome: String?,
        val summary: String?,
        val metadata: Value?,
        val error: String?
    ) {
        companion object {
            fun fromRow(row: Map<String, Any?>): Run {
                return Run(
                    id = reqLong(row, "id"),
                    taskId = reqText(row, "task_id"),
                    profile = reqOptText(row, "profile"),
                    stepKey = reqOptText(row, "step_key"),
                    status = reqText(row, "status"),
                    claimLock = reqOptText(row, "claim_lock"),
                    claimExpires = reqOptInt(row, "claim_expires"),
                    workerPid = reqOptInt(row, "worker_pid"),
                    maxRuntimeSeconds = reqOptInt(row, "max_runtime_seconds"),
                    lastHeartbeatAt = reqOptInt(row, "last_heartbeat_at"),
                    startedAt = reqLong(row, "started_at"),
                    endedAt = reqOptInt(row, "ended_at"),
                    outcome = reqOptText(row, "outcome"),
                    summary = reqOptText(row, "summary"),
                    metadata = reqJson(row, "metadata"),
                    error = reqOptText(row, "error")
                )
            }
        }
    }

    /** Task par comment (`task_comments` row). */
    data class Comment(
        val id: Long,
        val taskId: String,
        val author: String,
        val body: String,
        val createdAt: Long
    ) {
        companion object {
            fun fromRow(row: Map<String, Any?>): Comment = Comment(
                id = reqLong(row, "id"),
                taskId = reqText(row, "task_id"),
                author = reqText(row, "author"),
                body = reqText(row, "body"),
                createdAt = reqLong(row, "created_at")
            )
        }
    }

    /** Task se judi file (`task_attachments` row). */
    data class Attachment(
        val id: Long,
        val taskId: String,
        val filename: String,
        val storedPath: String,
        val contentType: String?,
        val size: Long,
        val uploadedBy: String?,
        val createdAt: Long
    ) {
        companion object {
            fun fromRow(row: Map<String, Any?>): Attachment = Attachment(
                id = reqLong(row, "id"),
                taskId = reqText(row, "task_id"),
                filename = reqText(row, "filename"),
                storedPath = reqText(row, "stored_path"),
                contentType = reqOptText(row, "content_type"),
                size = reqOptInt(row, "size") ?: 0L,
                uploadedBy = reqOptText(row, "uploaded_by"),
                createdAt = reqLong(row, "created_at")
            )
        }
    }

    /** Task timeline event (`task_events` row). */
    data class Event(
        val id: Long,
        val taskId: String,
        val kind: String,
        val payload: Value?,
        val createdAt: Long,
        val runId: Long? = null
    ) {
        companion object {
            fun fromRow(row: Map<String, Any?>): Event = Event(
                id = reqLong(row, "id"),
                taskId = reqText(row, "task_id"),
                kind = reqText(row, "kind"),
                payload = reqJson(row, "payload"),
                createdAt = reqLong(row, "created_at"),
                runId = optInt(rowGet(row, "run_id"))
            )
        }
    }

    // --- Python truthiness / str helpers (fromRow ke liye) ---

    private fun isTruthy(v: Value): Boolean = when (v) {
        is Value.Null -> false
        is Value.Bool -> v.b
        is Value.Num -> (v.asDouble ?: 0.0) != 0.0
        is Value.Str -> v.s.isNotEmpty()
        is Value.Arr -> v.items.isNotEmpty()
        is Value.Obj -> v.entries.isNotEmpty()
    }

    /** Python `bool(x)`: None/0/""/False -> false, baaki -> true. */
    fun isTruthyValue(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is Number -> v.toDouble() != 0.0
        is String -> v.isNotEmpty()
        is Collection<*> -> v.isNotEmpty()
        is Map<*, *> -> v.isNotEmpty()
        is ByteArray -> v.isNotEmpty()
        else -> true
    }

    /** Python `str(x)` — skills list ke items ke liye. */
    fun pythonStr(v: Value): String = when (v) {
        is Value.Str -> v.s
        is Value.Num -> {
            // Python str(5.0)="5.0", str(2.5)="2.5", str(5)="5".
            val d = v.asDouble
            val floatForm = v.raw.contains('.') || v.raw.contains('e') || v.raw.contains('E')
            if (floatForm && d != null && d == d.toLong().toDouble() &&
                d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()
            ) {
                "${d.toLong()}.0"
            } else {
                v.raw
            }
        }
        is Value.Bool -> if (v.b) "True" else "False"
        Value.Null -> "None"
        is Value.Arr -> KanbanJson.dumps(v)
        is Value.Obj -> KanbanJson.dumps(v)
    }

    // --- output helpers (asal `kanban_output.py`) ---

    /**
     * Asal `_relative_age`: "just now" / "18m ago" / "3h ago" / "3d ago";
     * missing/invalid ts par "". Negative delta (clock skew) bhi "just now".
     */
    fun relativeAge(ts: Long?, now: Long? = null): String {
        if (ts == null) return ""
        val nowSec = now ?: (System.currentTimeMillis() / 1000)
        val delta = nowSec - ts
        if (delta < 60) return "just now"
        if (delta < 3600) return "${delta / 60}m ago"
        if (delta < 86400) return "${delta / 3600}h ago"
        return "${delta / 86400}d ago"
    }

    /** Asal `_fmt_counts`: "a=1, b=2" (sorted) ya [empty]. */
    fun fmtCounts(counts: Map<String, Int>, empty: String = ""): String =
        counts.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { empty }

    /** Asal `_fmt_task_line`: icon + id + status + assignee + tenant + title. */
    fun fmtTaskLine(t: Task): String {
        val icon = KanbanWorkflow.STATUS_ICONS[t.status] ?: "?"
        val assignee = t.assignee ?: "(unassigned)"
        val tenant = if (!t.tenant.isNullOrEmpty()) " [${t.tenant}]" else ""
        return "$icon ${t.id}  ${t.status.padEnd(8)}  ${assignee.padEnd(20)}$tenant  ${t.title}"
    }

    /** Asal `_TASK_DICT_FIELDS` + `_task_to_dict` (skills hamesha list). */
    val TASK_DICT_FIELDS: List<String> = listOf(
        "id", "title", "body", "assignee", "status", "priority", "tenant",
        "workspace_kind", "workspace_path", "branch_name", "project_id",
        "created_by", "created_at", "started_at", "completed_at", "result",
        "skills", "max_runtime_seconds", "max_retries", "model_override", "provider_override",
        "session_id", "workflow_template_id", "current_step_key", "completion_contract", "last_failure_error"
    )

    fun taskToDict(t: Task): Map<String, Any?> {
        val d = LinkedHashMap<String, Any?>()
        val values: Map<String, Any?> = mapOf(
            "id" to t.id, "title" to t.title, "body" to t.body, "assignee" to t.assignee,
            "status" to t.status, "priority" to t.priority, "tenant" to t.tenant,
            "workspace_kind" to t.workspaceKind, "workspace_path" to t.workspacePath,
            "branch_name" to t.branchName, "project_id" to t.projectId,
            "created_by" to t.createdBy, "created_at" to t.createdAt,
            "started_at" to t.startedAt, "completed_at" to t.completedAt,
            "result" to t.result, "skills" to (t.skills?.toList() ?: emptyList<String>()),
            "max_runtime_seconds" to t.maxRuntimeSeconds, "max_retries" to t.maxRetries,
            "model_override" to t.modelOverride, "provider_override" to t.providerOverride,
            "session_id" to t.sessionId, "workflow_template_id" to t.workflowTemplateId,
            "current_step_key" to t.currentStepKey,
            "completion_contract" to t.completionContract,
            "last_failure_error" to t.lastFailureError
        )
        for (f in TASK_DICT_FIELDS) d[f] = values[f]
        return d
    }
}
