package kanbanSpecifyTest

import com.hermes.agent.plugins.kanban.KanbanGraph
import com.hermes.agent.plugins.kanban.KanbanJson
import com.hermes.agent.plugins.kanban.KanbanSpecify

/**
 * Kanban specify oracle — Kotlin side.
 *
 * Fake in-memory DB jo `SpecifyDb` + `KanbanGraphDb` seams ko SQLite
 * semantics ke saath implement karta hai. Asal Python (oracle.py) wahi
 * scenarios asal `kanban_specify.py` + asal `kanban_db` ko asal sqlite3
 * par chalata hai (stubbed aux client + stubbed board path); dono taraf
 * ke dump barabar hone chahiye. Samay frozen hai (T = 1780000000).
 *
 * Usage: MainKt — har CASE line stdout par.
 */
const val T: Long = 1780000000L

class FakeDb : KanbanSpecify.SpecifyDb, KanbanGraph.KanbanGraphDb {
    val tasks = LinkedHashMap<String, MutableMap<String, Any?>>()
    val links = LinkedHashSet<Pair<String, String>>()
    val comments = mutableListOf<MutableMap<String, Any?>>()
    val events = mutableListOf<MutableMap<String, Any?>>()
    private var nextCommentId = 1L
    private var nextEventId = 1L
    private var inTxn = false

    fun seedTask(
        id: String, title: String, status: String, body: String? = null,
        assignee: String? = null, priority: Long = 0, tenant: String? = null,
        workspaceKind: String = "scratch", workspacePath: String? = null,
        sessionId: String? = null, createdBy: String = "seed",
        consecutiveFailures: Long = 0, maxRetries: Long? = null, createdAt: Long = T
    ) {
        tasks[id] = mutableMapOf(
            "id" to id, "title" to title, "body" to body, "assignee" to assignee,
            "status" to status, "priority" to priority,
            "workspace_kind" to workspaceKind, "workspace_path" to workspacePath,
            "tenant" to tenant, "session_id" to sessionId, "created_by" to createdBy,
            "created_at" to createdAt, "consecutive_failures" to consecutiveFailures,
            "max_retries" to maxRetries
        )
    }

    fun seedEvent(taskId: String, kind: String, payloadJson: String?, createdAt: Long = T) {
        events.add(mutableMapOf(
            "id" to nextEventId++, "task_id" to taskId, "run_id" to null,
            "kind" to kind, "payload" to payloadJson, "created_at" to createdAt
        ))
    }

    // ---- SpecifyDb ----

    override fun getTask(id: String): KanbanSpecify.TaskRow? =
        tasks[id]?.let {
            KanbanSpecify.TaskRow(
                id = it["id"] as String, title = it["title"] as String,
                body = it["body"] as? String, status = it["status"] as String,
                priority = (it["priority"] as Long).toInt()
            )
        }

    override fun triageRow(id: String): KanbanSpecify.TriageRow? {
        val t = tasks[id] ?: return null
        if (t["status"] != "triage") return null
        return KanbanSpecify.TriageRow(
            id = t["id"] as String, title = t["title"] as String,
            body = t["body"] as? String, assignee = t["assignee"] as? String
        )
    }

    override fun updateSpecified(id: String, title: String, body: String?, assignee: String?): Boolean {
        val t = tasks[id] ?: return false
        if (t["status"] != "triage") return false
        t["status"] = "todo"
        t["title"] = title
        t["body"] = body
        t["assignee"] = assignee
        return true
    }

    override fun insertComment(taskId: String, author: String, body: String, createdAt: Long) {
        comments.add(mutableMapOf(
            "id" to nextCommentId++, "task_id" to taskId, "author" to author,
            "body" to body, "created_at" to createdAt
        ))
    }

    override fun appendEvent(taskId: String, kind: String, payloadJson: String?, createdAt: Long) {
        appendEvent(taskId, kind, payloadJson, null, createdAt)
    }

    override fun appendEvent(taskId: String, kind: String, payloadJson: String?, runId: Long?, nowSec: Long) {
        events.add(mutableMapOf(
            "id" to nextEventId++, "task_id" to taskId, "run_id" to runId,
            "kind" to kind, "payload" to payloadJson, "created_at" to nowSec
        ))
    }

    override fun listTriageIds(tenant: String?): List<String> =
        tasks.values.filter { it["status"] == "triage" && (tenant == null || it["tenant"] == tenant) }
            .sortedWith(compareByDescending<MutableMap<String, Any?>> { it["priority"] as Long }.thenBy { it["created_at"] as Long })
            .map { it["id"] as String }

    override fun recomputeReady() {
        KanbanGraph.recomputeReady(this, null) { T }
    }

    // ---- KanbanGraphDb (sirf recomputeReady ke liye chahiye) ----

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
            "created_at" to task.createdAt, "consecutive_failures" to 0L, "max_retries" to null,
            "priority" to 0L
        )
    }

    override fun link(parentId: String, childId: String) {
        links.add(parentId to childId)
    }

    override fun updateSessionIdFromCreator(taskId: String, creatorId: String) {
        val task = tasks[taskId] ?: return
        val creatorSession = tasks[creatorId]?.get("session_id") as? String
        if (task["session_id"] == null) task["session_id"] = creatorSession
    }

    override fun inheritNotifySubs(childId: String, parents: List<String>, createdAt: Long) {
        // Specify flow me kabhi nahi bulaya jata.
    }

    override fun updateRootAfterDecompose(taskId: String, assignee: String?) {
        val task = tasks[taskId] ?: return
        task["status"] = "todo"
        if (assignee != null) task["assignee"] = assignee
    }

    override fun todoBlockedRows(): List<KanbanGraph.TodoBlockedRow> =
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

    /** Canonical dump — Python side ke dump jaisa. */
    fun dump(): Map<String, Any?> {
        val taskList = tasks.values.sortedBy { it["id"] as String }.map { t ->
            linkedMapOf<String, Any?>(
                "assignee" to t["assignee"], "body" to t["body"],
                "consecutive_failures" to t["consecutive_failures"],
                "created_at" to t["created_at"], "created_by" to t["created_by"],
                "id" to t["id"], "max_retries" to t["max_retries"],
                "priority" to t["priority"], "session_id" to t["session_id"],
                "status" to t["status"], "tenant" to t["tenant"],
                "title" to t["title"], "workspace_kind" to t["workspace_kind"],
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
        return linkedMapOf(
            "comments" to commentList, "events" to eventList, "links" to linkList,
            "tasks" to taskList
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

fun outcomeToMap(o: KanbanSpecify.SpecifyOutcome): Map<String, Any?> = linkedMapOf(
    "new_title" to o.newTitle, "ok" to o.ok, "reason" to o.reason, "task_id" to o.taskId
)

/** Fake aux caller — canned reply / error / race hook. */
class FakeAux(
    var reply: String? = null,
    var error: String? = null,
    var onCall: (() -> Unit)? = null
) : KanbanSpecify.AuxCaller {
    var lastSystem: String? = null
    var lastUser: String? = null
    var lastMaxTokens: Int? = null
    var lastTimeout: Int? = null
    override fun callAux(taskId: String, system: String, user: String, maxTokens: Int, timeoutSec: Int): KanbanSpecify.AuxResult {
        lastSystem = system
        lastUser = user
        lastMaxTokens = maxTokens
        lastTimeout = timeoutSec
        onCall?.invoke()
        if (error != null) return KanbanSpecify.AuxResult.Error(error!!)
        return KanbanSpecify.AuxResult.Reply(reply ?: "")
    }
}

fun main() {
    val clock = { T }

    // ---- Pure: truncate ----
    val truncCases: List<Triple<String, String, Int>> = listOf(
        Triple("trunc_short", "hello", 10),
        Triple("trunc_exact", "abcde", 5),
        Triple("trunc_over", "abcdef", 5),
        Triple("trunc_astral", "a\uD83D\uDE00b", 3),
        Triple("trunc_astral_cut", "a\uD83D\uDE00bc", 3),
        Triple("trunc_empty", "", 5)
    )
    for ((tag, text, limit) in truncCases) {
        emit(tag, mapOf("v" to KanbanSpecify.truncate(text, limit)))
    }

    // ---- Pure: extractJsonBlob ----
    val extractCases: List<Pair<String, String?>> = listOf(
        "ext_null" to null,
        "ext_empty" to "",
        "ext_nojson" to "no json here",
        "ext_plain" to "{\"title\": \"T\", \"body\": \"B\"}",
        "ext_fenced_json" to "```json\n{\"title\": \"T\", \"body\": \"B\"}\n```",
        "ext_fenced" to "```\n{\"title\": \"T\"}\n```",
        "ext_text" to "here it is: {\"title\": \"T\"} done",
        "ext_nested" to "{\"a\": {\"b\": 1}, \"title\": \"T\"}",
        "ext_array" to "[1,2]",
        "ext_invalid" to "{\"a\": }",
        "ext_lone" to "{",
        "ext_trailing" to "prefix {\"a\": 1} suffix"
    )
    for ((tag, raw) in extractCases) {
        emit(tag, mapOf("v" to KanbanSpecify.extractJsonBlob(raw)))
    }

    // ---- Pure: titleBody ----
    val titleCases: List<Pair<String, Map<String, Any?>>> = listOf(
        "tb_both" to mapOf("title" to "  T  ", "body" to "  B\n "),
        "tb_blank_title" to mapOf("title" to "   ", "body" to "B"),
        "tb_num_title" to mapOf("title" to 123, "body" to "B"),
        "tb_blank_body" to mapOf("body" to "   "),
        "tb_empty" to emptyMap<String, Any?>()
    )
    for ((tag, parsed) in titleCases) {
        val (t, b) = KanbanSpecify.titleBody(parsed)
        emit(tag, mapOf("body" to b, "title" to t))
    }

    // ---- Pure: taskPromptFields ----
    run {
        val longTitle = "x".repeat(500)
        val longBody = "y".repeat(5000)
        val fields = KanbanSpecify.taskPromptFields(
            KanbanSpecify.TaskRow("t1", longTitle, longBody, "triage")
        )
        emit("fields_long", mapOf("body" to fields["body"], "task_id" to fields["task_id"], "title" to fields["title"]))
        val noBody = KanbanSpecify.taskPromptFields(KanbanSpecify.TaskRow("t2", "T", null, "triage"))
        emit("fields_nobody", mapOf("body" to noBody["body"]))
        val emptyBody = KanbanSpecify.taskPromptFields(KanbanSpecify.TaskRow("t3", "T", "", "triage"))
        emit("fields_empty_body", mapOf("body" to emptyBody["body"]))
    }

    // ---- Pure: profileAuthor / resolveMaxTokens / renderUserPrompt ----
    val authorCases: List<Triple<String, String?, String?>> = listOf(
        Triple("auth_prof", "bob", "u1"),
        Triple("auth_env", null, "u1"),
        Triple("auth_default", null, null),
        Triple("auth_empty", "", "u1"),
        Triple("auth_space", " ", "u1")
    )
    for ((tag, prof, env) in authorCases) {
        emit(tag, mapOf("v" to KanbanSpecify.profileAuthor(prof, env)))
    }
    emit("maxtokens_null", mapOf("v" to KanbanSpecify.resolveMaxTokens(null)))
    emit("maxtokens_1000", mapOf("v" to KanbanSpecify.resolveMaxTokens("1000")))
    emit("maxtokens_9000", mapOf("v" to KanbanSpecify.resolveMaxTokens("9000")))
    emit("maxtokens_bad", mapOf("v" to KanbanSpecify.resolveMaxTokens("bad")))
    val rendered = KanbanSpecify.renderUserPrompt(mapOf("task_id" to "t1", "title" to "Do X", "body" to "spec"))
    emit("render_prompt", mapOf("v" to rendered))
    val renderedBraces = KanbanSpecify.renderUserPrompt(mapOf("task_id" to "t1", "title" to "T", "body" to "use {body} literally"))
    emit("render_prompt_braces", mapOf("v" to renderedBraces))

    // ---- Flow cases ----
    fun flowDb(): FakeDb {
        val db = FakeDb()
        db.seedTask("t1", "Do a thing", "triage", body = "rough idea")
        return db
    }

    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{}"), "t_missing", author = "tester", clock = clock)
        emit("flow_unknown", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        db.seedTask("t2", "Done thing", "todo", body = "x")
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{}"), "t2", author = "tester", clock = clock)
        emit("flow_not_triage", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(error = "auxiliary client unavailable"), "t1", author = "tester", clock = clock)
        emit("flow_aux_unavailable", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(error = "LLM error: RuntimeError"), "t1", author = "tester", clock = clock)
        emit("flow_aux_error", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "   "), "t1", author = "tester", clock = clock)
        emit("flow_aux_empty", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "Do the thing properly"), "t1", author = "tester", clock = clock)
        emit("flow_nonjson", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{\"title\": \"New title\", \"body\": \"**Goal** win\"}"), "t1", author = "tester", clock = clock)
        emit("flow_json_full", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{\"foo\": 1}"), "t1", author = "tester", clock = clock)
        emit("flow_json_missing", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{\"title\": \"Only title\"}"), "t1", author = "tester", clock = clock)
        emit("flow_json_title_only", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{\"title\": \"Do a thing\", \"body\": \"rough idea\"}"), "t1", author = "tester", clock = clock)
        emit("flow_json_same", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "```json\n{\"title\": \"F\", \"body\": \"B\"}\n```"), "t1", author = "tester", clock = clock)
        emit("flow_fenced", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val aux = FakeAux(reply = "{\"title\": \"R\", \"body\": \"B\"}")
        aux.onCall = { db.tasks["t1"]?.set("status", "todo") }
        val out = KanbanSpecify.specifyTask(db, aux, "t1", author = "tester", clock = clock)
        emit("flow_race", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        db.seedTask("t_p", "Parent", "todo")
        db.link("t_p", "t1")
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{\"title\": \"New title\", \"body\": \"B\"}"), "t1", author = "tester", clock = clock)
        emit("flow_parent", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }
    run {
        val db = flowDb()
        val out = KanbanSpecify.specifyTask(db, FakeAux(reply = "{\"title\": \"New title\", \"body\": \"B\"}"), "t1", author = null, authorProvider = { "prof1" }, clock = clock)
        emit("flow_author_none", mapOf("outcome" to outcomeToMap(out), "db" to db.dump()))
    }

    // ---- Direct specifyTriageTask errors ----
    run {
        val db = flowDb()
        try {
            KanbanSpecify.specifyTriageTask(db, "t1", title = "   ", clock = clock)
            emit("direct_blank_title", mapOf("ok" to true, "db" to db.dump()))
        } catch (e: IllegalArgumentException) {
            emit("direct_blank_title", mapOf("error" to (e.message ?: ""), "db" to db.dump()))
        }
    }
    run {
        val db = flowDb()
        try {
            KanbanSpecify.specifyTriageTask(db, "t1", assignee = "   ", clock = clock)
            emit("direct_blank_assignee", mapOf("ok" to true, "db" to db.dump()))
        } catch (e: IllegalArgumentException) {
            emit("direct_blank_assignee", mapOf("error" to (e.message ?: ""), "db" to db.dump()))
        }
    }

    // ---- listTriageIds ----
    run {
        val db = FakeDb()
        db.seedTask("t1", "Do a thing", "triage", body = "rough idea")
        db.seedTask("t_a", "A", "triage", priority = 1, tenant = "acme", createdAt = T)
        db.seedTask("t_b", "B", "triage", priority = 5, tenant = "acme", createdAt = T)
        db.seedTask("t_c", "C", "triage", priority = 5, tenant = "other", createdAt = T - 10)
        db.seedTask("t_d", "D", "todo", priority = 9, tenant = "acme")
        emit("list_ids_all", mapOf("v" to KanbanSpecify.listTriageIds(db)))
        emit("list_ids_tenant", mapOf("v" to KanbanSpecify.listTriageIds(db, "acme")))
    }

    println("kt_done")
}
