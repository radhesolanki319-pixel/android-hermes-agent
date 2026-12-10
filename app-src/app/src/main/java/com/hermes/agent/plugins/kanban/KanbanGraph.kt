package com.hermes.agent.plugins.kanban

import java.security.SecureRandom

/**
 * Kanban task graph — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_db_graph.py` (task graph init + atomic
 * decomposition) + `hermes_cli/kanban_db.py` ka `recompute_ready` engine
 * (jise `decompose_triage_task` auto-promote par bulata hai) + uske
 * helpers `_has_sticky_block` / `_resume_status_from_events`.
 *
 * DB seam: Android par asli kaam `SQLiteDatabase` se hoga — yaha sirf
 * woh SQL statements hain jo asal code chalata hai, ek typed interface
 * ke peeche, taaki oracle (notes/kanban_graph_test/) asal Python ko
 * asal sqlite3 par chala kar barabar kar sake. `KanbanGraphDb` ka koi
 * bhi method SQL string nahi leta — har method ek statement hai.
 *
 * Samay + id: asal code `time.time()` / `secrets.token_hex(4)` use karta
 * hai; yaha dono injectable hain (`clock`, `newId`) taaki oracle frozen
 * time + deterministic ids se barabar kar sake. Default wahi hai jo
 * asal karta hai (epoch seconds, `t_` + 8 hex chars).
 */
object KanbanGraph {

    /** Asal `DEFAULT_FAILURE_LIMIT` (`kanban_db_dispatch.py:36`). */
    const val DEFAULT_FAILURE_LIMIT: Int = 2

    /** `recompute_ready` jin lifecycle events se resume status padhta hai. */
    val RESUME_EVENT_KINDS: List<String> = listOf(
        "blocked", "block_loop_detected", "dependency_wait", "gave_up",
        "unblocked", "changes_requested", "review_reopened", "status", "reclaimed",
        "stale", "timed_out", "crashed", "spawn_failed", "rate_limited"
    )

    // ---- Seam types ----

    /** `initialTaskState` ke liye parent row (id, status, tenant). */
    data class ParentRow(val id: String, val status: String, val tenant: String?)

    /** `decompose_triage_task` ke liye root row. */
    data class RootRow(
        val id: String,
        val status: String,
        val tenant: String?,
        val workspaceKind: String?,
        val workspacePath: String?
    )

    /** `_insert_decomposed_child` ka INSERT (status hamesha 'todo'). */
    data class NewTask(
        val id: String,
        val title: String,
        val body: String?,
        val assignee: String?,
        val workspaceKind: String,
        val workspacePath: String?,
        val tenant: String?,
        val createdAt: Long,
        val createdBy: String
    )

    /** `recompute_ready` ke liye todo/blocked row. */
    data class TodoBlockedRow(
        val id: String,
        val status: String,
        val consecutiveFailures: Long?,
        val maxRetries: Long?
    )

    /**
     * Graph functions ko chahiye wali DB operations — har method asal ke
     * ek SQL statement ke barabar hai (docstring me SQL diya hai).
     * Android impl `SQLiteDatabase` se; oracle fake in-memory maps se.
     */
    interface KanbanGraphDb {
        /** `SELECT id, status, tenant FROM tasks WHERE id IN (...)`. */
        fun parentRows(ids: List<String>): List<ParentRow>

        /** `SELECT id, status, tenant, workspace_kind, workspace_path FROM tasks WHERE id = ?`. */
        fun rootForDecompose(id: String): RootRow?

        /** `SELECT 1 FROM task_events WHERE task_id = ? AND kind = ? LIMIT 1`. */
        fun hasEvent(taskId: String, kind: String): Boolean

        /** `SELECT COALESCE(MAX(id), 0) FROM task_events WHERE task_id = ?` (notify-subs cursor). */
        fun maxEventId(taskId: String): Long

        /** `INSERT INTO tasks (id, title, body, assignee, status='todo', workspace_kind, workspace_path, tenant, created_at, created_by)`. */
        fun insertTask(task: NewTask)

        /** `INSERT OR IGNORE INTO task_links (parent_id, child_id)`. */
        fun link(parentId: String, childId: String)

        /** `INSERT INTO task_events (task_id, run_id, kind, payload, created_at)` — payload NULL jab [payloadJson] null. */
        fun appendEvent(taskId: String, kind: String, payloadJson: String?, runId: Long? = null, nowSec: Long)

        /** `INSERT INTO task_comments (task_id, author, body, created_at)`. */
        fun insertComment(taskId: String, author: String, body: String, createdAt: Long)

        /** `UPDATE tasks SET session_id = COALESCE(session_id, (SELECT session_id FROM tasks WHERE id = ?)) WHERE id = ?`. */
        fun updateSessionIdFromCreator(taskId: String, creatorId: String)

        /**
         * `_inherit_notify_subs`: parents (order, dedupe, falsy bahar) ki subs
         * child ko copy karo — `COALESCE(chat_type, 'dm')`,
         * `COALESCE(delivery_mode, 'notify')`, created_at param, last_event_id
         * = child ka max event id (cursor).
         */
        fun inheritNotifySubs(childId: String, parents: List<String>, createdAt: Long)

        /** Root ko triage -> todo (+ assignee jab diya ho). */
        fun updateRootAfterDecompose(taskId: String, assignee: String?)

        /** `SELECT id, status, consecutive_failures, max_retries FROM tasks WHERE status IN ('todo', 'blocked')`. */
        fun todoBlockedRows(): List<TodoBlockedRow>

        /** Direct parents ke status (`JOIN task_links ... WHERE child_id = ?`). */
        fun parentStatuses(taskId: String): List<String>

        /** Newest `blocked`/`unblocked` event ka kind, ya null. */
        fun latestBlockKind(taskId: String): String?

        /** Aakhri `unblocked` ke baad wala newest `gave_up` event ka payload, ya null. */
        fun latestGaveUpPayload(taskId: String): String?

        /** [RESUME_EVENT_KINDS] me newest event ka payload, ya null. */
        fun latestLifecyclePayload(taskId: String): String?

        /** `UPDATE tasks SET status = ? WHERE id = ? AND status = ?` (conditional). */
        fun setStatusIf(taskId: String, newStatus: String, expectedOld: String)

        /** IMMEDIATE write txn (nested bina opt-in ke galti — asal `write_txn` jaisa). */
        fun <T> writeTxn(block: () -> T): T
    }

    // ---- Pure helpers ----

    /**
     * Asal `_canonical_assignee` → `normalize_profile_name`: strip, khaali
     * par ValueError, `default` case-insensitive, baaki lowercase.
     */
    fun canonicalAssignee(assignee: String?): String? {
        if (assignee == null) return null
        val stripped = assignee.trim()
        if (stripped.isEmpty()) throw IllegalArgumentException("profile name cannot be empty")
        if (stripped.lowercase() == "default") return "default"
        return stripped.lowercase()
    }

    /** Asal `_new_task_id`: `t_` + 4 hex bytes (8 hex chars). */
    fun newTaskId(hex4Bytes: () -> String = { defaultHex4Bytes() }): String = "t_" + hex4Bytes()

    private fun defaultHex4Bytes(): String {
        val bytes = ByteArray(4)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Python `json.dumps(obj, ensure_ascii=False)` — default separators (`, `, `: `). */
    fun pythonJson(value: Any?): String {
        val v = KanbanJson.of(value)
        return buildString { dumpDefault(v) }
    }

    private fun StringBuilder.dumpDefault(v: KanbanJson.Value) {
        when (v) {
            is KanbanJson.Value.Str -> append(KanbanJson.quote(v.s))
            is KanbanJson.Value.Num -> append(v.raw)
            is KanbanJson.Value.Bool -> append(if (v.b) "true" else "false")
            KanbanJson.Value.Null -> append("null")
            is KanbanJson.Value.Arr -> {
                append("[")
                v.items.forEachIndexed { i, item ->
                    if (i > 0) append(", ")
                    dumpDefault(item)
                }
                append("]")
            }
            is KanbanJson.Value.Obj -> {
                append("{")
                v.entries.entries.forEachIndexed { i, (k, item) ->
                    if (i > 0) append(", ")
                    append(KanbanJson.quote(k))
                    append(": ")
                    dumpDefault(item)
                }
                append("}")
            }
        }
    }

    /** Asal `_json_or_null`: falsy payload -> NULL, baaki `json.dumps`. */
    fun jsonOrNull(value: Any?): String? {
        val falsy = when (value) {
            null -> true
            is Boolean -> !value
            is Number -> value.toDouble() == 0.0
            is String -> value.isEmpty()
            is Map<*, *> -> value.isEmpty()
            is Collection<*> -> value.isEmpty()
            else -> false
        }
        if (falsy) return null
        return pythonJson(value)
    }

    /** Asal `_json_dict`: JSON text jo object hona chahiye; baaki sab `{}`. */
    fun jsonDict(text: String?): Map<String, Any?> {
        if (text == null) return emptyMap()
        val parsed = try {
            KanbanJson.parseOrNull(text)
        } catch (_: Exception) {
            null
        } ?: return emptyMap()
        if (parsed !is KanbanJson.Value.Obj) return emptyMap()
        return parsed.entries.mapValues { (_, v) -> jsonValueToAny(v) }
    }

    private fun jsonValueToAny(v: KanbanJson.Value): Any? = when (v) {
        is KanbanJson.Value.Str -> v.s
        is KanbanJson.Value.Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull() ?: v.raw
        is KanbanJson.Value.Bool -> v.b
        KanbanJson.Value.Null -> null
        is KanbanJson.Value.Arr -> v.items.map { jsonValueToAny(it) }
        is KanbanJson.Value.Obj -> v.entries.mapValues { (_, item) -> jsonValueToAny(item) }
    }

    /** Python truthiness (`bool(x)`) — sticky flag jaanch ke liye. */
    fun isTruthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        is String -> value.isNotEmpty()
        is Map<*, *> -> value.isNotEmpty()
        is Collection<*> -> value.isNotEmpty()
        else -> true
    }

    // ---- Graph functions ----

    /**
     * Asal `initial_task_state`: state + tenant, creator ke write txn ke
     * andar. Parent order tie todta hai; explicit tenant jeetta hai.
     * Ajaan parents par ValueError (input order me).
     */
    fun initialTaskState(
        db: KanbanGraphDb,
        parents: List<String>,
        initialStatus: String,
        triage: Boolean,
        tenant: String?
    ): Pair<String, String?> {
        var resolvedTenant = tenant
        val rows = mutableMapOf<String, ParentRow>()
        if (parents.isNotEmpty()) {
            for (row in db.parentRows(parents)) rows[row.id] = row
            val missing = parents.filter { it !in rows }
            if (missing.isNotEmpty()) {
                throw IllegalArgumentException("unknown parent task(s): " + missing.joinToString(", "))
            }
            if (resolvedTenant == null) {
                resolvedTenant = parents.firstNotNullOfOrNull { pid ->
                    rows[pid]?.tenant?.takeIf { it.isNotEmpty() }
                }
            }
        }
        if (initialStatus == "blocked") return "blocked" to resolvedTenant
        if (triage) return "triage" to resolvedTenant
        if (rows.values.any { it.status != "done" }) return "todo" to resolvedTenant
        return "ready" to resolvedTenant
    }

    /**
     * Asal `inherit_creator_origin`: durable origin creation ke txn ke
     * andar copy karo, kabhi dependencies mat jodo.
     */
    fun inheritCreatorOrigin(
        db: KanbanGraphDb,
        taskId: String,
        creatorTaskId: String?,
        createdAt: Long
    ) {
        if (creatorTaskId.isNullOrEmpty()) return
        db.updateSessionIdFromCreator(taskId, creatorTaskId)
        db.inheritNotifySubs(taskId, listOf(creatorTaskId), createdAt)
    }

    /**
     * Asal `_validate_children_graph`: DB-free shape check + sibling graph
     * par Kahn's cycle check (cycle har involved child ko `todo` me
     * hamesha ke liye atka dega).
     */
    fun validateChildrenGraph(children: List<Map<String, Any?>>) {
        for ((idx, child) in children.withIndex()) {
            val title = child["title"]
            if (title !is String || title.isBlank()) {
                throw IllegalArgumentException("child[$idx].title is required")
            }
            val parentsIdx = child["parents"] ?: emptyList<Any?>()
            if (parentsIdx !is List<*>) {
                throw IllegalArgumentException("child[$idx].parents must be a list")
            }
            for (p in parentsIdx) {
                if (p !is Int || p < 0 || p >= children.size) {
                    throw IllegalArgumentException(
                        "child[$idx].parents[$p] is not a valid index into children"
                    )
                }
                if (p == idx) {
                    throw IllegalArgumentException("child[$idx] cannot list itself as a parent")
                }
            }
        }
        val inDeg = IntArray(children.size)
        val adj = List(children.size) { mutableListOf<Int>() }
        for ((i, c) in children.withIndex()) {
            val parents = (c["parents"] as? List<*>) ?: emptyList<Any?>()
            for (p in parents) {
                val pi = p as Int
                adj[pi].add(i)
                inDeg[i]++
            }
        }
        val queue = ArrayDeque<Int>()
        for (i in children.indices) if (inDeg[i] == 0) queue.add(i)
        var seen = 0
        while (queue.isNotEmpty()) {
            seen++
            val cur = queue.removeLast()
            for (nb in adj[cur]) {
                inDeg[nb]--
                if (inDeg[nb] == 0) queue.add(nb)
            }
        }
        if (seen != children.size) {
            throw IllegalArgumentException("cyclic dependency detected in decomposed children list")
        }
    }

    /**
     * Asal `decompose_triage_task`: triage task ko children me fan-out karo
     * aur root ko `todo` par le jao; root har child par wait karta hai aur
     * sab done hone par `ready` hota hai. Atomic: kharab entries fan-out
     * rok deti hain. Root missing / triage me nahi / pehle se decomposed
     * ho toh null. `autoPromote=false` children ko manual-review ke liye
     * `todo` me chhod deta hai.
     */
    fun decomposeTriageTask(
        db: KanbanGraphDb,
        taskId: String,
        rootAssignee: String?,
        children: List<Map<String, Any?>>,
        author: String? = null,
        autoPromote: Boolean = true,
        clock: () -> Long = { System.currentTimeMillis() / 1000 },
        newId: () -> String = { newTaskId() }
    ): List<String>? {
        if (children.isEmpty()) return null
        val canonicalRootAssignee = if (rootAssignee != null) canonicalAssignee(rootAssignee) else null
        validateChildrenGraph(children)
        val now = clock()
        // ONE txn taaki fan-out atomic rahe.
        val childIds: List<String>? = db.writeTxn {
            val rootRow = db.rootForDecompose(taskId)
            if (rootRow == null || rootRow.status != "triage") return@writeTxn null
            // Dependency links alone do not imply lineage. Completion event
            // graph ke saath commit hota hai, re-triage/unlink se bachta hai.
            if (db.hasEvent(taskId, "decomposed")) return@writeTxn null
            val ids = children.map { child ->
                insertDecomposedChild(db, taskId, rootRow, child, author, now, newId, clock)
            }
            // Sibling edges, decomposed graph ke andar.
            for ((idx, child) in children.withIndex()) {
                val parents = (child["parents"] as? List<*>) ?: emptyList<Any?>()
                for (pIdx in parents) {
                    val parentId = ids[pIdx as Int]
                    val childId = ids[idx]
                    db.link(parentId, childId)
                    db.appendEvent(
                        childId, "linked",
                        jsonOrNull(mapOf("parent" to parentId, "child" to childId)),
                        nowSec = clock()
                    )
                }
            }
            // Root poore graph ka wait karta hai: har child ke neeche link
            // karo (leaves nikaalne se aasan; cycle-free, root sirf child hai).
            for (cid in ids) db.link(cid, taskId)
            // Root triage -> todo, assignee -> orchestrator.
            db.updateRootAfterDecompose(taskId, canonicalRootAssignee)
            if (!author.isNullOrBlank()) {
                db.insertComment(
                    taskId, author.trim(),
                    "Decomposed into " + ids.joinToString(", ") +
                        ". Root will wake when all children complete.",
                    now
                )
            }
            db.appendEvent(
                taskId, "decomposed",
                jsonOrNull(mapOf("child_ids" to ids, "root_assignee" to canonicalRootAssignee)),
                nowSec = clock()
            )
            ids
        }
        // Txn ke bahar (apna IMMEDIATE txn).
        if (childIds != null && autoPromote) {
            recomputeReady(db, null, clock)
        }
        return childIds
    }

    /**
     * Asal `_insert_decomposed_child`: ek child ko `todo` me daalo (root ke
     * neeche link baad me hota hai taaki dispatcher sirf coherent graph
     * dekhe); uski id lautata hai.
     *
     * Workspace: per-child override jeetta hai, warna root ka kind. Path
     * sirf tab inherit hota hai jab kinds milte hon (ek 'dir' child ko
     * root ka worktree point nahi karna chahiye) aur worktree ke liye
     * KABHI nahi — siblings concurrently dispatch hote hain aur ek shared
     * checkout sabko pehle sibling ki branch par daal dega bina lock ke;
     * unset rehne par dispatch `<repo>/.worktrees/<child-id>` fresh banata hai.
     */
    fun insertDecomposedChild(
        db: KanbanGraphDb,
        rootId: String,
        rootRow: RootRow,
        child: Map<String, Any?>,
        author: String?,
        now: Long,
        newId: () -> String = { newTaskId() },
        clock: () -> Long = { System.currentTimeMillis() / 1000 }
    ): String {
        val rootWsKind = rootRow.workspaceKind?.takeIf { it.isNotEmpty() } ?: "scratch"
        val childWsKind = (child["workspace_kind"] as? String)?.takeIf { it.isNotEmpty() } ?: rootWsKind
        val childWsPath: String? = when {
            (child["workspace_path"] as? String)?.isNotEmpty() == true -> child["workspace_path"] as String
            childWsKind == "worktree" -> null
            childWsKind == rootWsKind -> rootRow.workspacePath
            else -> null
        }
        val id = newId()
        val body = child["body"] as? String
        val title = (child["title"] as String).trim()
        db.insertTask(
            NewTask(
                id = id,
                title = title,
                body = body,
                assignee = canonicalAssignee(child["assignee"] as? String),
                workspaceKind = childWsKind,
                workspacePath = childWsPath,
                tenant = rootRow.tenant,
                createdAt = now,
                createdBy = author ?: "decomposer"
            )
        )
        db.appendEvent(
            id, "created",
            jsonOrNull(mapOf("by" to (author ?: "decomposer"), "from_decompose_of" to rootId)),
            nowSec = clock()
        )
        inheritCreatorOrigin(db, id, rootId, createdAt = now)
        return id
    }

    // ---- recompute_ready engine (kanban_db.py) ----

    /**
     * Asal `recompute_ready`: `todo`/`blocked` tasks jin ke parents sab
     * done/archived hain, unhe promote karo; ginati lautata hai. Apna
     * IMMEDIATE txn kholta hai — kisi write txn ke BAHAR se bulao.
     *
     * `blocked` tab skip hota hai jab sticky ho (explicit `kanban_block`)
     * ya `consecutive_failures` limit par ho (warna breaker kabhi trip
     * nahi kar payega). Limit order `_record_task_failure` jaisa:
     * `max_retries` > `failure_limit` > `DEFAULT_FAILURE_LIMIT`.
     */
    fun recomputeReady(
        db: KanbanGraphDb,
        failureLimit: Int? = null,
        clock: () -> Long = { System.currentTimeMillis() / 1000 }
    ): Int {
        val limit = failureLimit ?: DEFAULT_FAILURE_LIMIT
        var promoted = 0
        db.writeTxn {
            val todoRows = db.todoBlockedRows()
            for (row in todoRows) {
                val taskId = row.id
                val curStatus = row.status
                if (curStatus == "blocked" && hasStickyBlock(db, taskId)) {
                    // Explicit human-intervention block; sirf `unblock_task` bahar nikaal sakta hai.
                    continue
                }
                val parents = db.parentStatuses(taskId)
                if (parents.all { it == "done" || it == "archived" }) {
                    val resumeStatus = resumeStatusFromEvents(db, taskId)
                    if (curStatus == "blocked") {
                        // Breaker limit par auto-recovery nahi (warna block ->
                        // recover -> respawn -> exhaust -> block hamesha).
                        // Counter bachta hai taaki cycles me accumulate ho.
                        val failures = (row.consecutiveFailures ?: 0).toInt()
                        val effectiveLimit = row.maxRetries?.toInt() ?: limit
                        if (failures >= effectiveLimit) continue
                        db.setStatusIf(taskId, resumeStatus, "blocked")
                    } else {
                        db.setStatusIf(taskId, resumeStatus, "todo")
                    }
                    db.appendEvent(
                        taskId, "promoted",
                        jsonOrNull(if (resumeStatus != "ready") mapOf("status" to resumeStatus) else null),
                        nowSec = clock()
                    )
                    promoted++
                }
            }
        }
        return promoted
    }

    /**
     * Asal `_has_sticky_block`: newest `blocked`/`unblocked`/`gave_up`
     * event batata hai ki block ko operator ka wait hai — explicit
     * `kanban_block` (#28712), ya breaker trip jis par `sticky` stamp hai.
     * Saada (unified-budget) `gave_up` par koi marker nahi hota aur use
     * counter judge karta hai. Koi aisa event hi nahi (seedha DB edit)
     * toh auto-recover hota hai.
     */
    fun hasStickyBlock(db: KanbanGraphDb, taskId: String): Boolean {
        val latestKind = db.latestBlockKind(taskId)
        if (latestKind == "blocked") return true
        val tripPayload = db.latestGaveUpPayload(taskId) ?: return false
        return isTruthy(jsonDict(tripPayload)["sticky"])
    }

    /**
     * Asal `_resume_status_from_events`: newest lifecycle event ke payload
     * me `resume_status`/`retry_status`/`source_status` == "review" ho toh
     * `review`, warna `ready` (legacy).
     */
    fun resumeStatusFromEvents(db: KanbanGraphDb, taskId: String): String {
        val payload = jsonDict(db.latestLifecyclePayload(taskId))
        for (key in listOf("resume_status", "retry_status", "source_status")) {
            if (payload[key] == "review") return "review"
        }
        return "ready"
    }
}
