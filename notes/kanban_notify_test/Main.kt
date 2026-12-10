package kanbanNotifyTest

import com.hermes.agent.plugins.kanban.KanbanGraph
import com.hermes.agent.plugins.kanban.KanbanJson
import com.hermes.agent.plugins.kanban.KanbanNotify
import com.hermes.agent.plugins.kanban.KanbanTasks

/**
 * Kanban notify oracle — Kotlin side.
 *
 * Fake in-memory DB jo `KanbanNotifyDb` seam ko SQLite semantics ke saath
 * implement karta hai (INSERT OR IGNORE, MAX(id), COALESCE). Asal Python
 * (oracle.py) wahi scenarios asal sqlite3 par chalata hai; dono taraf ke
 * dump barabar hone chahiye. Samay frozen hai (T = 1780000000).
 *
 * Usage: MainKt — har CASE line stdout par.
 */
const val T: Long = 1780000000L

class FakeDb : KanbanNotify.KanbanNotifyDb {
    val tasks = LinkedHashMap<String, MutableMap<String, Any?>>()
    val events = mutableListOf<MutableMap<String, Any?>>()
    val subs = mutableListOf<MutableMap<String, Any?>>()
    var hasNotifyTable: Boolean = true
    private var nextEventId = 1L
    private var inTxn = false

    fun seedTask(id: String, status: String, createdAt: Long = T, completedAt: Long? = null) {
        tasks[id] = mutableMapOf(
            "id" to id, "status" to status, "created_at" to createdAt, "completed_at" to completedAt
        )
    }

    fun seedEvent(taskId: String, kind: String, payloadJson: String? = null, createdAt: Long = T): Long {
        val id = nextEventId++
        events.add(mutableMapOf(
            "id" to id, "task_id" to taskId, "run_id" to null,
            "kind" to kind, "payload" to payloadJson, "created_at" to createdAt
        ))
        return id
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

    private fun findSub(key: KanbanNotify.SubKey): MutableMap<String, Any?>? =
        subs.find {
            it["task_id"] == key.taskId && it["platform"] == key.platform &&
                it["chat_id"] == key.chatId && it["thread_id"] == key.threadId
        }

    private fun ownerMatches(filter: KanbanNotify.ProfileFilter?, profile: String?): Boolean {
        if (filter == null) return true
        val profiles = filter.profiles ?: return true
        val owned = profiles.any { it == profile }
        val unowned = filter.includeUnowned && profile.isNullOrEmpty()
        return owned || unowned
    }

    override fun subMetadata(key: KanbanNotify.SubKey): String? =
        findSub(key)?.get("delivery_metadata") as? String

    override fun maxEventId(taskId: String): Long =
        events.filter { it["task_id"] == taskId }.maxOfOrNull { it["id"] as Long } ?: 0L

    override fun insertSubIgnore(sub: KanbanNotify.SubInsert) {
        if (findSub(sub.key) != null) return
        subs.add(mutableMapOf(
            "task_id" to sub.key.taskId, "platform" to sub.key.platform,
            "chat_id" to sub.key.chatId, "thread_id" to sub.key.threadId,
            "user_id" to sub.userId, "user_id_alt" to sub.userIdAlt,
            "chat_type" to sub.chatType, "notifier_profile" to sub.notifierProfile,
            "delivery_mode" to sub.deliveryMode, "delivery_metadata" to sub.deliveryMetadataJson,
            "created_at" to sub.createdAt, "last_event_id" to sub.lastEventId,
            "last_ping_event_id" to 0L
        ))
    }

    override fun updateSubColumn(key: KanbanNotify.SubKey, column: KanbanNotify.SubColumn, value: String, fillOnly: Boolean) {
        val row = findSub(key) ?: return
        if (fillOnly) {
            val cur = row[column.sqlName] as? String
            if (!cur.isNullOrEmpty()) return
        }
        row[column.sqlName] = value
    }

    private fun toNotifySub(row: Map<String, Any?>): KanbanNotify.NotifySub = KanbanNotify.NotifySub(
        taskId = row["task_id"] as String, platform = row["platform"] as String,
        chatId = row["chat_id"] as String, threadId = row["thread_id"] as String,
        userId = row["user_id"] as? String, userIdAlt = row["user_id_alt"] as? String,
        chatType = row["chat_type"] as? String, notifierProfile = row["notifier_profile"] as? String,
        deliveryMode = row["delivery_mode"] as? String,
        deliveryMetadata = KanbanNotify.decodeNotifyDeliveryMetadata(row["delivery_metadata"] as? String),
        createdAt = row["created_at"] as Long, lastEventId = row["last_event_id"] as Long,
        lastPingEventId = row["last_ping_event_id"] as Long
    )

    override fun listSubs(taskId: String?, filter: KanbanNotify.ProfileFilter?): List<KanbanNotify.NotifySub> =
        subs.filter { (taskId == null || it["task_id"] == taskId) && ownerMatches(filter, it["notifier_profile"] as? String) }
            .map { toNotifySub(it) }

    override fun countSubs(filter: KanbanNotify.ProfileFilter?, platform: String?, chatId: String?, threadId: String?): Long {
        if (!hasNotifyTable) throw KanbanNotify.MissingTableException("no such table: kanban_notify_subs")
        return subs.count { row ->
            ownerMatches(filter, row["notifier_profile"] as? String) &&
                (platform == null || (row["platform"] as String).lowercase() == platform.lowercase()) &&
                (chatId == null || row["chat_id"] == chatId) &&
                (threadId == null || row["thread_id"] == threadId)
        }.toLong()
    }

    override fun deleteSub(key: KanbanNotify.SubKey): Boolean {
        val row = findSub(key) ?: return false
        subs.remove(row)
        return true
    }

    override fun purgeStaleDone(cutoffSec: Long): Int {
        val staleTasks = tasks.values.filter { it["status"] == "done" || it["status"] == "blocked" }
            .filter { task ->
                val tid = task["id"] as String
                val maxEv = events.filter { it["task_id"] == tid }.maxOfOrNull { it["created_at"] as Long }
                val age = maxEv ?: (task["completed_at"] as? Long) ?: (task["created_at"] as? Long) ?: 0L
                age < cutoffSec
            }.map { it["id"] as String }.toSet()
        val before = subs.size
        subs.removeAll { it["task_id"] in staleTasks }
        return before - subs.size
    }

    override fun subCursor(key: KanbanNotify.SubKey): Long? =
        findSub(key)?.get("last_event_id") as? Long

    override fun unseenEvents(taskId: String, cursor: Long, kinds: List<String>?): List<KanbanTasks.Event> =
        events.filter { it["task_id"] == taskId && (it["id"] as Long) > cursor && (kinds == null || it["kind"] in kinds) }
            .sortedBy { it["id"] as Long }
            .map {
                KanbanTasks.Event(
                    id = it["id"] as Long, taskId = it["task_id"] as String,
                    kind = it["kind"] as String,
                    payload = KanbanJson.parseOrNull(it["payload"] as? String),
                    createdAt = it["created_at"] as Long,
                    runId = it["run_id"] as? Long
                )
            }

    override fun casCursor(key: KanbanNotify.SubKey, newCursor: Long, expected: Long): Boolean {
        val row = findSub(key) ?: return false
        if (row["last_event_id"] as Long != expected) return false
        row["last_event_id"] = newCursor
        return true
    }

    override fun setCursor(key: KanbanNotify.SubKey, newCursor: Long) {
        findSub(key)?.set("last_event_id", newCursor)
    }

    override fun recordPing(key: KanbanNotify.SubKey, eventId: Long) {
        val row = findSub(key) ?: return
        val cur = row["last_ping_event_id"] as Long
        row["last_ping_event_id"] = maxOf(cur, eventId)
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
                "completed_at" to t["completed_at"], "created_at" to t["created_at"],
                "id" to t["id"], "status" to t["status"]
            )
        }
        val eventList = events.sortedBy { it["id"] as Long }.map { e ->
            linkedMapOf<String, Any?>(
                "created_at" to e["created_at"], "id" to e["id"], "kind" to e["kind"],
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
        return linkedMapOf("events" to eventList, "subs" to subList, "tasks" to taskList)
    }
}

/** Keys ko recursively sort karke dump karo — Python `json.dumps(..., sort_keys=True)` jaisa. */
fun sortDeep(value: Any?): Any? = when (value) {
    is Map<*, *> -> value.entries.sortedBy { (k, _) -> k.toString() }
        .associate { (k, v) -> k.toString() to sortDeep(v) }
    is List<*> -> value.map { sortDeep(it) }
    is KanbanJson.Value -> valueToAny(value)
    else -> value
}

fun valueToAny(v: KanbanJson.Value): Any? = when (v) {
    is KanbanJson.Value.Str -> v.s
    is KanbanJson.Value.Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull() ?: v.raw
    is KanbanJson.Value.Bool -> v.b
    KanbanJson.Value.Null -> null
    is KanbanJson.Value.Arr -> v.items.map { valueToAny(it) }
    is KanbanJson.Value.Obj -> v.entries.mapValues { (_, item) -> valueToAny(item) }
}

fun emit(tag: String, obj: Any?) {
    println("CASE|$tag|${KanbanGraph.pythonJson(sortDeep(obj))}")
}

fun emitError(tag: String, e: Exception) {
    emit(tag, mapOf("error" to (e.message ?: e.javaClass.simpleName)))
}

fun subToMap(s: KanbanNotify.NotifySub): Map<String, Any?> = linkedMapOf(
    "task_id" to s.taskId, "platform" to s.platform, "chat_id" to s.chatId,
    "thread_id" to s.threadId, "user_id" to s.userId, "user_id_alt" to s.userIdAlt,
    "chat_type" to s.chatType, "notifier_profile" to s.notifierProfile,
    "delivery_mode" to s.deliveryMode, "delivery_metadata" to s.deliveryMetadata,
    "created_at" to s.createdAt, "last_event_id" to s.lastEventId,
    "last_ping_event_id" to s.lastPingEventId
)

fun eventToMap(e: KanbanTasks.Event): Map<String, Any?> = linkedMapOf(
    "id" to e.id, "task_id" to e.taskId, "kind" to e.kind,
    "payload" to (e.payload?.let { valueToAny(it) }), "created_at" to e.createdAt,
    "run_id" to e.runId
)

fun main() {
    val clock = { T }

    // ---- Pure: encode ----
    val encodeCases: List<Pair<String, Any?>> = listOf(
        "enc_null" to null,
        "enc_list" to listOf(1, 2),
        "enc_empty" to emptyMap<String, Any?>(),
        "enc_simple" to mapOf("b" to "x", "a" to 2),
        "enc_none_drop" to mapOf("a" to null, "b" to 1),
        "enc_nonscalar" to mapOf("a" to listOf(1), "b" to mapOf("c" to 1), "d" to "x"),
        "enc_bool" to mapOf("a" to true, "b" to false),
        "enc_float" to mapOf("a" to 2.0, "b" to 2.5),
        "enc_unicode" to mapOf("héllo" to "wörld→"),
        "enc_intkey" to mapOf<Any?, Any?>(1 to "x", "a" to 1)
    )
    for ((tag, input) in encodeCases) {
        emit(tag, mapOf("v" to KanbanNotify.encodeNotifyDeliveryMetadata(input)))
    }

    // ---- Pure: decode ----
    val decodeCases: List<Pair<String, Any?>> = listOf(
        "dec_null" to null,
        "dec_empty" to "",
        "dec_bad" to "not json",
        "dec_list" to "[1,2]",
        "dec_mixed" to "{\"a\": 1, \"b\": [1], \"c\": null, \"d\": \"x\", \"e\": true, \"f\": 2.5}",
        "dec_map" to mapOf("a" to listOf(1), "b" to null, "c" to "keep"),
        "dec_num" to "5",
        "dec_true" to "true"
    )
    for ((tag, input) in decodeCases) {
        emit(tag, mapOf("v" to KanbanNotify.decodeNotifyDeliveryMetadata(input)))
    }

    // ---- Pure: profile filter ----
    val filterCases: List<Triple<String, Iterable<String>?, Boolean>> = listOf(
        Triple("flt_null", null, false),
        Triple("flt_empty", emptyList(), false),
        Triple("flt_unowned", emptyList(), true),
        Triple("flt_profiles", listOf("b", "a", "a", " "), false),
        Triple("flt_both", listOf("x"), true)
    )
    for ((tag, profiles, unowned) in filterCases) {
        val (sql, params) = KanbanNotify.profileFilterSql(profiles, unowned)
        emit(tag, mapOf("sql" to sql, "params" to params))
    }

    // ---- Pure: sub key ----
    val keyNull = KanbanNotify.subKey("t", "telegram", "111", null)
    emit("key_null_thread", mapOf("v" to listOf(keyNull.taskId, keyNull.platform, keyNull.chatId, keyNull.threadId)))
    val keyThread = KanbanNotify.subKey("t", "telegram", "111", "t1")
    emit("key_thread", mapOf("v" to listOf(keyThread.taskId, keyThread.platform, keyThread.chatId, keyThread.threadId)))

    // ---- A. add new sub ----
    run {
        val db = FakeDb()
        db.seedEvent("t1", "created")
        db.seedEvent("t1", "started")
        KanbanNotify.addNotifySub(db, "t1", "telegram", "111", clock = clock)
        emit("add_new", db.dump())
    }

    // ---- B. api_server default ----
    run {
        val db = FakeDb()
        KanbanNotify.addNotifySub(db, "t1", "api_server", "999", clock = clock)
        emit("add_api_server", db.dump())
    }

    // ---- C. invalid mode ----
    run {
        val db = FakeDb()
        KanbanNotify.addNotifySub(db, "t1", "telegram", "111", deliveryMode = "bogus", clock = clock)
        emit("add_invalid_mode", db.dump())
    }

    // ---- D. valid wake ----
    run {
        val db = FakeDb()
        KanbanNotify.addNotifySub(db, "t1", "telegram", "111", deliveryMode = "wake", clock = clock)
        emit("add_wake", db.dump())
    }

    // ---- E. re-add (merge + fill-only + last-write-wins) ----
    run {
        val db = FakeDb()
        db.seedSub("t1", "telegram", "111", "", userId = "u1", chatType = "dm",
            deliveryMode = "notify", deliveryMetadata = "{\"a\": 1}",
            createdAt = T - 100, lastEventId = 5)
        KanbanNotify.addNotifySub(
            db, "t1", "telegram", "111", userId = "u2", userIdAlt = "alt1",
            chatType = "group", notifierProfile = "p1", deliveryMode = "wake",
            deliveryMetadata = mapOf("b" to 2, "a" to null), clock = clock
        )
        KanbanNotify.addNotifySub(db, "t1", "telegram", "111", userId = "u9", clock = clock)
        emit("add_readd", db.dump())
    }

    // ---- F. list ----
    run {
        val db = FakeDb()
        db.seedSub("t1", "telegram", "111", "", notifierProfile = "p1", deliveryMode = "notify")
        db.seedSub("t1", "telegram", "222", "", notifierProfile = null, deliveryMode = "notify")
        db.seedSub("t2", "discord", "333", "", notifierProfile = "p2", deliveryMode = "notify")
        emit("list_all", mapOf("v" to KanbanNotify.listNotifySubs(db).map { subToMap(it) }))
        emit("list_task", mapOf("v" to KanbanNotify.listNotifySubs(db, taskId = "t1").map { subToMap(it) }))
        emit("list_owned", mapOf("v" to KanbanNotify.listNotifySubs(db, notifierProfiles = listOf("p1")).map { subToMap(it) }))
        emit("list_owned_unowned", mapOf("v" to KanbanNotify.listNotifySubs(db, notifierProfiles = listOf("p1"), includeUnowned = true).map { subToMap(it) }))
        emit("list_empty_profiles", mapOf("v" to KanbanNotify.listNotifySubs(db, notifierProfiles = emptyList()).map { subToMap(it) }))
        emit("list_empty_unowned", mapOf("v" to KanbanNotify.listNotifySubs(db, notifierProfiles = emptyList(), includeUnowned = true).map { subToMap(it) }))
    }

    // ---- G. count (opener) ----
    run {
        val mainDb = FakeDb()
        mainDb.seedSub("t1", "telegram", "111", "", notifierProfile = "p1", deliveryMode = "notify")
        mainDb.seedSub("t1", "Telegram", "222", "", notifierProfile = null, deliveryMode = "notify")
        mainDb.seedSub("t2", "discord", "333", "th1", notifierProfile = "p2", deliveryMode = "notify")
        val noTableDb = FakeDb().also { it.hasNotifyTable = false }
        val opener = KanbanNotify.NotifyDbOpener { path ->
            when (path) {
                "main" -> mainDb
                "notable" -> noTableDb
                "dir" -> throw RuntimeException("unreadable")
                else -> null
            }
        }
        emit("count_missing", mapOf("v" to KanbanNotify.countNotifySubs(opener, "missing")))
        emit("count_notable", mapOf("v" to KanbanNotify.countNotifySubs(opener, "notable")))
        try {
            KanbanNotify.countNotifySubs(opener, "dir")
            emit("count_dir", mapOf("error" to false))
        } catch (e: Exception) {
            emit("count_dir", mapOf("error" to true))
        }
        emit("count_all", mapOf("v" to KanbanNotify.countNotifySubs(opener, "main")))
        emit("count_platform", mapOf("v" to KanbanNotify.countNotifySubs(opener, "main", platform = "Telegram")))
        emit("count_chat", mapOf("v" to KanbanNotify.countNotifySubs(opener, "main", chatId = "111")))
        emit("count_thread", mapOf("v" to KanbanNotify.countNotifySubs(opener, "main", threadId = "th1")))
        emit("count_owned", mapOf("v" to KanbanNotify.countNotifySubs(opener, "main", notifierProfiles = listOf("p1"))))
        emit("count_owned_unowned", mapOf("v" to KanbanNotify.countNotifySubs(opener, "main", notifierProfiles = listOf("p1"), includeUnowned = true)))
    }

    // ---- H. remove ----
    run {
        val db = FakeDb()
        db.seedSub("t1", "telegram", "111", "", deliveryMode = "notify")
        val first = KanbanNotify.removeNotifySub(db, "t1", "telegram", "111")
        val second = KanbanNotify.removeNotifySub(db, "t1", "telegram", "111")
        emit("remove", mapOf("first" to first, "second" to second, "db" to db.dump()))
    }

    // ---- I. purge ----
    fun seedPurgeDb(): FakeDb {
        val db = FakeDb()
        val old = T - 40 * 86400
        val recent = T - 86400
        db.seedTask("t_done_old", "done", createdAt = old)
        db.seedEvent("t_done_old", "done", createdAt = old)
        db.seedTask("t_done_recent", "done", createdAt = old)
        db.seedEvent("t_done_recent", "done", createdAt = recent)
        db.seedTask("t_blocked_old", "blocked", createdAt = old, completedAt = old)
        db.seedTask("t_todo_old", "todo", createdAt = old)
        db.seedTask("t_done_noact", "done", createdAt = old)
        for (tid in listOf("t_done_old", "t_done_recent", "t_blocked_old", "t_todo_old", "t_done_noact")) {
            db.seedSub(tid, "telegram", "111", "", deliveryMode = "notify")
        }
        return db
    }
    run {
        val db = seedPurgeDb()
        val n = KanbanNotify.purgeStaleDoneNotifySubs(db, 30, clock)
        emit("purge", mapOf("n" to n, "db" to db.dump()))
    }
    run {
        val db = seedPurgeDb()
        val n0 = KanbanNotify.purgeStaleDoneNotifySubs(db, 0, clock)
        emit("purge_disabled", mapOf("n" to n0, "db" to db.dump()))
    }
    run {
        val db = seedPurgeDb()
        val nx = KanbanNotify.purgeStaleDoneNotifySubs(db, "x", clock)
        emit("purge_bad_days", mapOf("n" to nx, "db" to db.dump()))
    }

    // ---- J. cursor flow ----
    run {
        val db = FakeDb()
        db.seedSub("t1", "telegram", "111", "", deliveryMode = "notify", lastEventId = 0)
        db.seedEvent("t1", "created", "{\"by\": \"seed\"}")
        db.seedEvent("t1", "started", null)
        db.seedEvent("t1", "done", "{\"ok\": true}")
        val (c1, evs1) = KanbanNotify.unseenEventsForSub(db, "t1", "telegram", "111")
        emit("unseen_all", mapOf("cursor" to c1, "events" to evs1.map { eventToMap(it) }))
        val (c2, evs2) = KanbanNotify.unseenEventsForSub(db, "t1", "telegram", "111", kinds = listOf("done"))
        emit("unseen_kinds", mapOf("cursor" to c2, "events" to evs2.map { eventToMap(it) }))
        val (o1, n1, cevs1) = KanbanNotify.claimUnseenEventsForSub(db, "t1", "telegram", "111")
        emit("claim1", mapOf("old" to o1, "new" to n1, "events" to cevs1.map { eventToMap(it) }, "cursor" to db.subCursor(KanbanNotify.subKey("t1", "telegram", "111", null))))
        val (o2, n2, cevs2) = KanbanNotify.claimUnseenEventsForSub(db, "t1", "telegram", "111")
        emit("claim2", mapOf("old" to o2, "new" to n2, "events" to cevs2.map { eventToMap(it) }))
        val rewound = KanbanNotify.rewindNotifyCursor(db, "t1", "telegram", "111", claimedCursor = 3, oldCursor = 0)
        val rewoundAgain = KanbanNotify.rewindNotifyCursor(db, "t1", "telegram", "111", claimedCursor = 3, oldCursor = 0)
        KanbanNotify.advanceNotifyCursor(db, "t1", "telegram", "111", newCursor = 2)
        val (c3, evs3) = KanbanNotify.unseenEventsForSub(db, "t1", "telegram", "111")
        emit("unseen_after_advance", mapOf("cursor" to c3, "events" to evs3.map { eventToMap(it) }))
        KanbanNotify.recordNotifyPing(db, "t1", "telegram", "111", eventId = 2)
        KanbanNotify.recordNotifyPing(db, "t1", "telegram", "111", eventId = 1)
        val pingAfter = db.subs.first()["last_ping_event_id"]
        emit("ping_rewind", mapOf("ping" to pingAfter, "rewound" to rewound, "rewound_again" to rewoundAgain, "cursor" to db.subCursor(KanbanNotify.subKey("t1", "telegram", "111", null)), "db" to db.dump()))
        val (c9, evs9) = KanbanNotify.unseenEventsForSub(db, "t_missing", "telegram", "111")
        emit("unseen_missing_sub", mapOf("cursor" to c9, "events" to evs9.map { eventToMap(it) }))
        val (o9, n9, cevs9) = KanbanNotify.claimUnseenEventsForSub(db, "t_missing", "telegram", "111")
        emit("claim_missing_sub", mapOf("old" to o9, "new" to n9, "events" to cevs9.map { eventToMap(it) }))
    }

    println("kt_done")
}
