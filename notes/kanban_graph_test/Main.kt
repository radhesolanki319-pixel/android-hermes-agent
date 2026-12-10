package kanbanGraphTest

import com.hermes.agent.plugins.kanban.KanbanGraph
import com.hermes.agent.plugins.kanban.KanbanJson

/**
 * Kanban graph oracle — Kotlin side.
 *
 * Fake in-memory DB jo `KanbanGraphDb` seam ko SQLite semantics ke saath
 * implement karta hai (insertion order, INSERT OR IGNORE, MAX(id),
 * COALESCE). Asal Python (oracle.py) wahi scenarios asal sqlite3 par
 * chalata hai; dono taraf ke dump barabar hone chahiye.
 *
 * Samay frozen hai (T = 1780000000), ids deterministic hain
 * (t_00000001, t_00000002, ...) — dono taraf ek jaise.
 *
 * Usage: MainKt <dump-only> — har CASE line stdout par.
 */
const val T: Long = 1780000000L

class FakeDb : KanbanGraph.KanbanGraphDb {
    val tasks = LinkedHashMap<String, MutableMap<String, Any?>>()
    val links = LinkedHashSet<Pair<String, String>>()
    val comments = mutableListOf<MutableMap<String, Any?>>()
    val events = mutableListOf<MutableMap<String, Any?>>()
    val subs = mutableListOf<MutableMap<String, Any?>>()
    private var nextCommentId = 1L
    private var nextEventId = 1L
    private var inTxn = false

    fun seedTask(
        id: String, title: String, status: String, tenant: String? = null,
        workspaceKind: String = "scratch", workspacePath: String? = null,
        sessionId: String? = null, assignee: String? = null,
        consecutiveFailures: Long = 0, maxRetries: Long? = null,
        createdBy: String = "seed", body: String? = null
    ) {
        tasks[id] = mutableMapOf(
            "id" to id, "title" to title, "body" to body, "assignee" to assignee,
            "status" to status, "workspace_kind" to workspaceKind,
            "workspace_path" to workspacePath, "tenant" to tenant,
            "session_id" to sessionId, "created_by" to createdBy,
            "created_at" to T, "consecutive_failures" to consecutiveFailures,
            "max_retries" to maxRetries
        )
    }

    fun seedEvent(taskId: String, kind: String, payloadJson: String?, createdAt: Long = T) {
        events.add(mutableMapOf(
            "id" to nextEventId++, "task_id" to taskId, "run_id" to null,
            "kind" to kind, "payload" to payloadJson, "created_at" to createdAt
        ))
    }

    fun seedSub(
        taskId: String, platform: String, chatId: String, threadId: String = "",
        userId: String? = null, userIdAlt: String? = null, chatType: String? = null,
        notifierProfile: String? = null, deliveryMode: String? = null,
        deliveryMetadata: String? = null, createdAt: Long = T,
        lastEventId: Long = 0, lastPingEventId: Long = 0
    ) {
        subs.add(mutableMapOf(
            "task_id" to taskId, "platform" to platform, "chat_id" to chatId,
            "thread_id" to threadId, "user_id" to userId, "user_id_alt" to userIdAlt,
            "chat_type" to chatType, "notifier_profile" to notifierProfile,
            "delivery_mode" to deliveryMode, "delivery_metadata" to deliveryMetadata,
            "created_at" to createdAt, "last_event_id" to lastEventId,
            "last_ping_event_id" to lastPingEventId
        ))
    }

    override fun parentRows(ids: List<String>): List<KanbanGraph.ParentRow> =
        ids.mapNotNull { id ->
            tasks[id]?.let { KanbanGraph.ParentRow(it["id"] as String, it["status"] as String, it["tenant"] as? String) }
        }

    override fun rootForDecompose(id: String): KanbanGraph.RootRow? =
        tasks[id]?.let {
            KanbanGraph.RootRow(
                it["id"] as String, it["status"] as String, it["tenant"] as? String,
                it["workspace_kind"] as? String, it["workspace_path"] as? String
            )
        }

    override fun hasEvent(taskId: String, kind: String): Boolean =
        events.any { it["task_id"] == taskId && it["kind"] == kind }

    override fun maxEventId(taskId: String): Long =
        events.filter { it["task_id"] == taskId }.maxOfOrNull { it["id"] as Long } ?: 0L

    override fun insertTask(task: KanbanGraph.NewTask) {
        tasks[task.id] = mutableMapOf(
            "id" to task.id, "title" to task.title, "body" to task.body,
            "assignee" to task.assignee, "status" to "todo",
            "workspace_kind" to task.workspaceKind, "workspace_path" to task.workspacePath,
            "tenant" to task.tenant, "session_id" to null, "created_by" to task.createdBy,
            "created_at" to task.createdAt, "consecutive_failures" to 0L, "max_retries" to null
        )
    }

    override fun link(parentId: String, childId: String) {
        links.add(parentId to childId)
    }

    override fun appendEvent(taskId: String, kind: String, payloadJson: String?, runId: Long?, nowSec: Long) {
        events.add(mutableMapOf(
            "id" to nextEventId++, "task_id" to taskId, "run_id" to runId,
            "kind" to kind, "payload" to payloadJson, "created_at" to nowSec
        ))
    }

    override fun insertComment(taskId: String, author: String, body: String, createdAt: Long) {
        comments.add(mutableMapOf(
            "id" to nextCommentId++, "task_id" to taskId, "author" to author,
            "body" to body, "created_at" to createdAt
        ))
    }

    override fun updateSessionIdFromCreator(taskId: String, creatorId: String) {
        val task = tasks[taskId] ?: return
        val creatorSession = tasks[creatorId]?.get("session_id") as? String
        if (task["session_id"] == null) task["session_id"] = creatorSession
    }

    override fun inheritNotifySubs(childId: String, parents: List<String>, createdAt: Long) {
        val deduped = parents.filter { it.isNotEmpty() }.distinct()
        if (deduped.isEmpty()) return
        val cursor = maxEventId(childId)
        val existingKeys = subs.filter { it["task_id"] == childId }
            .map { listOf(it["platform"], it["chat_id"], it["thread_id"]) }.toSet()
        val seenKeys = existingKeys.toMutableSet()
        // Asal INSERT...SELECT table ko rowid order me scan karta hai —
        // isliye saari subs ek baar insertion order me, parent ke hisaab
        // se filter karke copy karo (pehli copy jeetti hai).
        for (sub in subs.toList()) {
            if (sub["task_id"] !in deduped) continue
            val key = listOf(sub["platform"], sub["chat_id"], sub["thread_id"])
            if (key in seenKeys) continue
            seenKeys.add(key)
            subs.add(mutableMapOf(
                "task_id" to childId, "platform" to sub["platform"],
                "chat_id" to sub["chat_id"], "thread_id" to sub["thread_id"],
                "user_id" to sub["user_id"], "user_id_alt" to sub["user_id_alt"],
                "chat_type" to ((sub["chat_type"] as? String) ?: "dm"),
                "notifier_profile" to sub["notifier_profile"],
                "delivery_mode" to ((sub["delivery_mode"] as? String) ?: "notify"),
                "delivery_metadata" to sub["delivery_metadata"],
                "created_at" to createdAt, "last_event_id" to cursor,
                "last_ping_event_id" to 0L
            ))
        }
    }

    override fun updateRootAfterDecompose(taskId: String, assignee: String?) {
        val task = tasks[taskId] ?: return
        task["status"] = "todo"
        if (assignee != null) task["assignee"] = assignee
    }

    override fun todoBlockedRows(): List<KanbanGraph.TodoBlockedRow> =
        // Asal query `WHERE status IN ('todo', 'blocked')` — SQLite
        // `idx_tasks_status` index scan karta hai: status order me
        // ('blocked' < 'todo'), har status ke andar rowid/insertion order.
        // (Oracle ne yahi pakda: sirf insertion order galat tha.)
        tasks.values.filter { it["status"] == "todo" || it["status"] == "blocked" }
            .sortedBy { it["status"] as String }
            .map {
                KanbanGraph.TodoBlockedRow(
                    it["id"] as String, it["status"] as String,
                    it["consecutive_failures"] as? Long, it["max_retries"] as? Long
                )
            }

    override fun parentStatuses(taskId: String): List<String> =
        links.filter { it.second == taskId }.mapNotNull { (parent, _) -> tasks[parent]?.get("status") as? String }

    override fun latestBlockKind(taskId: String): String? =
        events.filter { it["task_id"] == taskId && (it["kind"] == "blocked" || it["kind"] == "unblocked") }
            .maxByOrNull { it["id"] as Long }?.get("kind") as? String

    override fun latestGaveUpPayload(taskId: String): String? {
        val lastUnblocked = events.filter { it["task_id"] == taskId && it["kind"] == "unblocked" }
            .maxOfOrNull { it["id"] as Long } ?: 0L
        return events.filter { it["task_id"] == taskId && it["kind"] == "gave_up" && (it["id"] as Long) > lastUnblocked }
            .maxByOrNull { it["id"] as Long }?.get("payload") as? String
    }

    override fun latestLifecyclePayload(taskId: String): String? =
        events.filter { it["task_id"] == taskId && (it["kind"] as String) in KanbanGraph.RESUME_EVENT_KINDS }
            .maxByOrNull { it["id"] as Long }?.get("payload") as? String

    override fun setStatusIf(taskId: String, newStatus: String, expectedOld: String) {
        val task = tasks[taskId] ?: return
        if (task["status"] == expectedOld) task["status"] = newStatus
    }

    override fun <T> writeTxn(block: () -> T): T {
        if (inTxn) throw IllegalStateException("write_txn: already inside a transaction")
        inTxn = true
        try {
            return block()
        } finally {
            inTxn = false
        }
    }

    /** Canonical dump — Python side ke dump jaisa (sorted keys, sorted rows). */
    fun dump(): Map<String, Any?> {
        val taskList = tasks.values.sortedBy { it["id"] as String }.map { t ->
            linkedMapOf<String, Any?>(
                "assignee" to t["assignee"], "body" to t["body"],
                "consecutive_failures" to t["consecutive_failures"],
                "created_at" to t["created_at"], "created_by" to t["created_by"],
                "id" to t["id"], "max_retries" to t["max_retries"],
                "session_id" to t["session_id"], "status" to t["status"],
                "tenant" to t["tenant"], "title" to t["title"],
                "workspace_kind" to t["workspace_kind"],
                "workspace_path" to t["workspace_path"]
            )
        }
        val linkList = links.sortedWith(compareBy({ it.first }, { it.second })).map { (p, c) ->
            linkedMapOf<String, Any?>("child_id" to c, "parent_id" to p)
        }
        val commentList = comments.sortedBy { it["id"] as Long }.map { c ->
            linkedMapOf<String, Any?>(
                "author" to c["author"], "body" to c["body"],
                "created_at" to c["created_at"], "task_id" to c["task_id"]
            )
        }
        val eventList = events.sortedBy { it["id"] as Long }.map { e ->
            linkedMapOf<String, Any?>(
                "created_at" to e["created_at"], "kind" to e["kind"],
                "payload" to e["payload"], "run_id" to e["run_id"], "task_id" to e["task_id"]
            )
        }
        val subList = subs.sortedWith(
            compareBy({ it["task_id"] as String }, { it["platform"] as String },
                { it["chat_id"] as String }, { it["thread_id"] as String })
        ).map { s ->
            linkedMapOf<String, Any?>(
                "chat_id" to s["chat_id"], "chat_type" to s["chat_type"],
                "created_at" to s["created_at"], "delivery_metadata" to s["delivery_metadata"],
                "delivery_mode" to s["delivery_mode"], "last_event_id" to s["last_event_id"],
                "last_ping_event_id" to s["last_ping_event_id"],
                "notifier_profile" to s["notifier_profile"],
                "platform" to s["platform"], "task_id" to s["task_id"],
                "thread_id" to s["thread_id"], "user_id" to s["user_id"],
                "user_id_alt" to s["user_id_alt"]
            )
        }
        return linkedMapOf(
            "comments" to commentList, "events" to eventList, "links" to linkList,
            "subs" to subList, "tasks" to taskList
        )
    }
}

/** Keys ko recursively sort karke dump karo — Python `json.dumps(..., sort_keys=True)` jaisa. */
fun sortDeep(value: Any?): Any? = when (value) {
    is Map<*, *> -> value.entries.sortedBy { (k, _) -> k.toString() }
        .associate { (k, v) -> k.toString() to sortDeep(v) }
    is List<*> -> value.map { sortDeep(it) }
    else -> value
}

fun emit(tag: String, obj: Any?) {
    println("CASE|$tag|${KanbanGraph.pythonJson(sortDeep(obj))}")
}

fun emitError(tag: String, e: Exception) {
    emit(tag, mapOf("error" to (e.message ?: e.javaClass.simpleName)))
}

fun idGen(): () -> String {
    var n = 0
    return { "t_%08x".format(++n) }
}

fun main() {
    val clock = { T }

    // ---- Pure cases ----
    // validate: ok chain
    try {
        KanbanGraph.validateChildrenGraph(listOf(
            mapOf("title" to "A"),
            mapOf("title" to "B", "parents" to listOf(0))
        ))
        emit("pure_validate_ok", mapOf("ok" to true))
    } catch (e: IllegalArgumentException) { emitError("pure_validate_ok", e) }

    val validateCases: List<Pair<String, List<Map<String, Any?>>>> = listOf(
        "pure_validate_not_dict" to listOf(mapOf<String, Any?>("title" to 5)),
        "pure_validate_no_title" to listOf(mapOf<String, Any?>("body" to "x")),
        "pure_validate_blank_title" to listOf(mapOf("title" to "   ")),
        "pure_validate_parents_not_list" to listOf(mapOf("title" to "A", "parents" to "0")),
        "pure_validate_parent_oob" to listOf(
            mapOf("title" to "A"), mapOf("title" to "B", "parents" to listOf(2))
        ),
        "pure_validate_parent_negative" to listOf(mapOf("title" to "A", "parents" to listOf(-1))),
        "pure_validate_self_parent" to listOf(mapOf("title" to "A", "parents" to listOf(0))),
        "pure_validate_cycle" to listOf(
            mapOf("title" to "A", "parents" to listOf(1)),
            mapOf("title" to "B", "parents" to listOf(0))
        ),
        "pure_validate_cycle3" to listOf(
            mapOf("title" to "A", "parents" to listOf(2)),
            mapOf("title" to "B"),
            mapOf("title" to "C", "parents" to listOf(0))
        )
    )
    for ((tag, children) in validateCases) {
        try {
            KanbanGraph.validateChildrenGraph(children)
            emit(tag, mapOf("ok" to true))
        } catch (e: IllegalArgumentException) { emitError(tag, e) }
    }

    // canonicalAssignee
    val canonCases: List<Pair<String, String?>> = listOf(
        "pure_canon_null" to null, "pure_canon_alice" to "Alice",
        "pure_canon_default" to "  DEFAULT ", "pure_canon_mixed" to "Hermes-Worker_2",
        "pure_canon_empty" to "", "pure_canon_blank" to "   "
    )
    for ((tag, input) in canonCases) {
        try {
            emit(tag, mapOf("v" to KanbanGraph.canonicalAssignee(input)))
        } catch (e: IllegalArgumentException) { emitError(tag, e) }
    }

    // pythonJson / jsonOrNull
    emit("pure_json_nested", mapOf("v" to KanbanGraph.pythonJson(
        mapOf("a" to listOf(1, "x\ny", true, null), "b" to "héllo→", "c" to mapOf("d" to 2.5))
    )))
    emit("pure_json_or_null", mapOf(
        "null" to KanbanGraph.jsonOrNull(null),
        "empty_map" to KanbanGraph.jsonOrNull(emptyMap<String, Any?>()),
        "empty_list" to KanbanGraph.jsonOrNull(emptyList<Any?>()),
        "empty_str" to KanbanGraph.jsonOrNull(""),
        "zero" to KanbanGraph.jsonOrNull(0),
        "false" to KanbanGraph.jsonOrNull(false),
        "dict" to KanbanGraph.jsonOrNull(mapOf("a" to 1)),
        "list" to KanbanGraph.jsonOrNull(listOf(1, "x"))
    ))

    // ---- initialTaskState ----
    run {
        val db = FakeDb()
        db.seedTask("t_p1", "P1", "done", tenant = "acme")
        db.seedTask("t_p2", "P2", "todo", tenant = null)
        db.seedTask("t_p3", "P3", "done", tenant = "other")
        val cases = listOf(
            Triple("init_blocked", Pair(emptyList<String>(), "blocked") to false, null),
            Triple("init_triage", Pair(emptyList<String>(), "x") to true, null),
            Triple("init_ready_noparents", Pair(emptyList<String>(), "x") to false, null),
            Triple("init_ready_alldone", Pair(listOf("t_p1", "t_p3"), "x") to false, null),
            Triple("init_todo_parent", Pair(listOf("t_p1", "t_p2"), "x") to false, null),
            Triple("init_tenant_explicit", Pair(listOf("t_p1"), "x") to false, "mine"),
            Triple("init_tenant_second", Pair(listOf("t_p2", "t_p3"), "x") to false, null)
        )
        for ((tag, inp, tenant) in cases) {
            val (parentsStatus, triage) = inp
            val (parents, initial) = parentsStatus
            try {
                val (st, tn) = KanbanGraph.initialTaskState(db, parents, initial, triage, tenant)
                emit(tag, mapOf("status" to st, "tenant" to tn))
            } catch (e: IllegalArgumentException) { emitError(tag, e) }
        }
        try {
            KanbanGraph.initialTaskState(db, listOf("t_nope", "t_p1", "t_missing"), "x", false, null)
            emit("init_missing", mapOf("ok" to true))
        } catch (e: IllegalArgumentException) { emitError("init_missing", e) }
    }

    // ---- inheritCreatorOrigin ----
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "todo", sessionId = "s1")
        db.seedTask("t_kid", "Kid", "todo", sessionId = null)
        db.seedTask("t_kid2", "Kid2", "todo", sessionId = "keep")
        db.seedSub("t_root", "telegram", "111", "t1", userId = "u1", chatType = null, deliveryMode = "notify")
        db.seedSub("t_root", "telegram", "111", "t2", userId = "u1", chatType = "dm", deliveryMode = "notify")
        db.seedEvent("t_kid", "created", "{\"by\": \"seed\"}")
        // t_kid par t1 key pehle se hai (INSERT OR IGNORE use skip karega).
        db.seedSub("t_kid", "telegram", "111", "t1", userId = "other", chatType = "group", deliveryMode = "dm")
        KanbanGraph.inheritCreatorOrigin(db, "t_kid", "t_root", T)
        KanbanGraph.inheritCreatorOrigin(db, "t_kid2", "t_root", T)
        KanbanGraph.inheritCreatorOrigin(db, "t_kid", null, T)
        KanbanGraph.inheritCreatorOrigin(db, "t_kid", "", T)
        // Seam seedha: duplicate parents + doosra parent — dedupe + multi-parent copy.
        db.seedTask("t_other", "Other", "todo")
        db.seedSub("t_other", "discord", "222", "", userId = "u2", deliveryMode = "notify")
        db.inheritNotifySubs("t_kid", listOf("t_root", "t_root", "t_other"), T)
        emit("inherit_origin", db.dump())
    }

    // ---- decompose happy (auto-promote on) ----
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage", tenant = "acme", workspaceKind = "dir",
            workspacePath = "/w", sessionId = "s1")
        db.seedSub("t_root", "telegram", "111", "", userId = "u1", chatType = null, deliveryMode = "notify")
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_root", "Op", listOf(
                mapOf("title" to "  Child A  ", "body" to "do A"),
                mapOf("title" to "Child B", "parents" to listOf(0), "workspace_kind" to "worktree")
            ),
            author = "op", autoPromote = true, clock = clock, newId = idGen()
        )
        emit("decompose_happy", mapOf("ids" to ids, "db" to db.dump()))
    }

    // ---- decompose no-promote ----
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage", tenant = "acme")
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_root", null, listOf(mapOf("title" to "A")),
            author = null, autoPromote = false, clock = clock, newId = idGen()
        )
        emit("decompose_no_promote", mapOf("ids" to ids, "db" to db.dump()))
    }

    // ---- decompose guards ----
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "todo")
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_root", null, listOf(mapOf("title" to "A")),
            clock = clock, newId = idGen()
        )
        emit("decompose_not_triage", mapOf("ids" to ids, "db" to db.dump()))
    }
    run {
        val db = FakeDb()
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_missing", null, listOf(mapOf("title" to "A")),
            clock = clock, newId = idGen()
        )
        emit("decompose_missing_root", mapOf("ids" to ids, "db" to db.dump()))
    }
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage")
        db.seedEvent("t_root", "decomposed", "{\"child_ids\": []}")
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_root", null, listOf(mapOf("title" to "A")),
            clock = clock, newId = idGen()
        )
        emit("decompose_already", mapOf("ids" to ids, "db" to db.dump()))
    }
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage")
        try {
            KanbanGraph.decomposeTriageTask(
                db, "t_root", null,
                listOf(mapOf("title" to "A"), mapOf("title" to "   ")),
                clock = clock, newId = idGen()
            )
            emit("decompose_bad_child", mapOf("ok" to true, "db" to db.dump()))
        } catch (e: IllegalArgumentException) {
            emit("decompose_bad_child", mapOf("error" to (e.message ?: ""), "db" to db.dump()))
        }
    }
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage")
        try {
            KanbanGraph.decomposeTriageTask(
                db, "t_root", null,
                listOf(
                    mapOf("title" to "A", "parents" to listOf(1)),
                    mapOf("title" to "B", "parents" to listOf(0))
                ),
                clock = clock, newId = idGen()
            )
            emit("decompose_cycle", mapOf("ok" to true, "db" to db.dump()))
        } catch (e: IllegalArgumentException) {
            emit("decompose_cycle", mapOf("error" to (e.message ?: ""), "db" to db.dump()))
        }
    }
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage", workspaceKind = "worktree", workspacePath = "/r/wt")
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_root", null, listOf(
                mapOf("title" to "W1"),
                mapOf("title" to "W2", "workspace_kind" to "dir"),
                mapOf("title" to "W3", "workspace_kind" to "dir", "workspace_path" to "/x"),
                mapOf("title" to "W4", "workspace_kind" to "scratch", "workspace_path" to "/y")
            ),
            clock = clock, newId = idGen()
        )
        emit("decompose_workspace", mapOf("ids" to ids, "db" to db.dump()))
    }
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage", assignee = "old-one")
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_root", null, listOf(mapOf("title" to "A")),
            author = "  ", autoPromote = false, clock = clock, newId = idGen()
        )
        emit("decompose_no_assignee_blank_author", mapOf("ids" to ids, "db" to db.dump()))
    }
    run {
        val db = FakeDb()
        db.seedTask("t_root", "Root", "triage")
        val ids = KanbanGraph.decomposeTriageTask(
            db, "t_root", null, emptyList(),
            clock = clock, newId = idGen()
        )
        emit("decompose_empty_children", mapOf("ids" to ids, "db" to db.dump()))
    }

    // ---- recomputeReady matrix ----
    run {
        val db = FakeDb()
        db.seedTask("t_done", "Done", "done")
        db.seedTask("t_arch", "Arch", "archived")
        db.seedTask("t1", "T1", "todo")
        db.seedTask("t2", "T2", "todo")
        db.link("t_done", "t2")
        db.seedTask("t3", "T3", "todo")
        db.seedTask("t_open", "Open", "todo")
        db.link("t_open", "t3")
        db.seedTask("t4", "T4", "blocked")
        db.link("t_done", "t4")
        db.seedTask("t5", "T5", "blocked")
        db.link("t_done", "t5")
        db.seedEvent("t5", "blocked", null)
        db.seedTask("t6", "T6", "blocked")
        db.link("t_done", "t6")
        db.seedEvent("t6", "unblocked", null)
        db.seedEvent("t6", "gave_up", "{\"sticky\": true}")
        db.seedTask("t7", "T7", "blocked")
        db.link("t_done", "t7")
        db.seedEvent("t7", "gave_up", "{\"sticky\": false}")
        db.seedTask("t8", "T8", "blocked", consecutiveFailures = 2)
        db.link("t_done", "t8")
        db.seedTask("t9", "T9", "blocked", consecutiveFailures = 1, maxRetries = 1)
        db.link("t_done", "t9")
        db.seedTask("t10", "T10", "todo")
        db.link("t_done", "t10")
        db.seedEvent("t10", "changes_requested", "{\"resume_status\": \"review\"}")
        db.seedTask("t11", "T11", "todo")
        db.link("t_arch", "t11")
        db.seedTask("t12", "T12", "blocked")
        db.link("t_done", "t12")
        db.seedEvent("t12", "blocked", null)
        db.seedEvent("t12", "unblocked", null)
        db.seedTask("t13", "T13", "todo")
        db.link("t_arch", "t13")
        db.link("t_done", "t13")
        val n = KanbanGraph.recomputeReady(db, null, clock)
        emit("recompute_matrix", mapOf("promoted" to n, "db" to db.dump()))
    }

    // ---- recompute with explicit limit ----
    run {
        val db = FakeDb()
        db.seedTask("t_done", "Done", "done")
        db.seedTask("t8", "T8", "blocked", consecutiveFailures = 2)
        db.link("t_done", "t8")
        db.seedTask("t9", "T9", "blocked", consecutiveFailures = 4, maxRetries = 3)
        db.link("t_done", "t9")
        val n = KanbanGraph.recomputeReady(db, 5, clock)
        emit("recompute_limit5", mapOf("promoted" to n, "db" to db.dump()))
    }

    // ---- hasStickyBlock / resumeStatus direct ----
    run {
        val db = FakeDb()
        db.seedTask("t_a", "A", "blocked")
        db.seedEvent("t_a", "gave_up", "{\"sticky\": 1}")
        db.seedTask("t_b", "B", "blocked")
        db.seedEvent("t_b", "gave_up", "not-json")
        db.seedTask("t_c", "C", "blocked")
        db.seedEvent("t_c", "unblocked", null)
        db.seedEvent("t_c", "gave_up", "{\"sticky\": true}")
        db.seedEvent("t_c", "unblocked", null)
        db.seedTask("t_d", "D", "todo")
        db.seedEvent("t_d", "status", "{\"retry_status\": \"review\"}")
        db.seedEvent("t_d", "blocked", "{\"source_status\": \"done\"}")
        emit("sticky_resume", mapOf(
            "a" to KanbanGraph.hasStickyBlock(db, "t_a"),
            "b" to KanbanGraph.hasStickyBlock(db, "t_b"),
            "c" to KanbanGraph.hasStickyBlock(db, "t_c"),
            "d" to KanbanGraph.resumeStatusFromEvents(db, "t_d"),
            "none" to KanbanGraph.resumeStatusFromEvents(db, "t_missing")
        ))
    }

    println("kt_done")
}
