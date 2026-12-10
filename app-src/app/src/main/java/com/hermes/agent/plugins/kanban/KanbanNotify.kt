package com.hermes.agent.plugins.kanban

/**
 * Kanban notification subscriptions — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_db_notify.py` — gateway kanban-notifier ki
 * per-(task, platform, chat, thread) subscriptions: delivery metadata,
 * unseen-event cursor, stale done-task subs ka purge.
 *
 * DB seam: Android par asli kaam `SQLiteDatabase` se hoga — yaha sirf
 * woh SQL statements hain jo asal code chalata hai, ek typed interface
 * ke peeche, taaki oracle (notes/kanban_notify_test/) asal Python ko
 * asal sqlite3 par chala kar barabar kar sake. `KanbanNotifyDb` ka koi
 * bhi method SQL string nahi leta — har method ek statement hai.
 *
 * Samay: asal code `time.time()` use karta hai; yaha injectable hai
 * (`clock`) taaki oracle frozen time se barabar kar sake.
 */
object KanbanNotify {

    /** Asal `_NOTIFY_DELIVERY_MODES`. */
    val NOTIFY_DELIVERY_MODES: List<String> = listOf("notify", "notify+wake", "wake")

    /** Subscription primary key — `(task_id, platform, chat_id, thread_id)`; thread khaali string hoti hai. */
    data class SubKey(val taskId: String, val platform: String, val chatId: String, val threadId: String)

    /** `kanban_notify_subs` ki ek row — `list_notify_subs` jaisi (metadata decode hui). */
    data class NotifySub(
        val taskId: String,
        val platform: String,
        val chatId: String,
        val threadId: String,
        val userId: String?,
        val userIdAlt: String?,
        val chatType: String?,
        val notifierProfile: String?,
        val deliveryMode: String?,
        val deliveryMetadata: Map<String, Any?>,
        val createdAt: Long,
        val lastEventId: Long,
        val lastPingEventId: Long
    )

    /** `add_notify_sub` ki INSERT OR IGNORE wali row. */
    data class SubInsert(
        val key: SubKey,
        val userId: String?,
        val userIdAlt: String?,
        val chatType: String,
        val notifierProfile: String?,
        val deliveryMode: String,
        val deliveryMetadataJson: String?,
        val createdAt: Long,
        val lastEventId: Long
    )

    /** `add_notify_sub` ke update loop wale 6 columns. */
    enum class SubColumn(val sqlName: String) {
        CHAT_TYPE("chat_type"),
        USER_ID("user_id"),
        USER_ID_ALT("user_id_alt"),
        NOTIFIER_PROFILE("notifier_profile"),
        DELIVERY_MODE("delivery_mode"),
        DELIVERY_METADATA("delivery_metadata")
    }

    /** `_notify_profile_filter` ka input — `null` profiles matlab koi owner filter nahi. */
    data class ProfileFilter(val profiles: List<String>?, val includeUnowned: Boolean)

    /** `count_notify_subs` me table na milne par — asal `sqlite3.OperationalError` ("no such table") ka roop. */
    class MissingTableException(message: String) : RuntimeException(message)

    /** `count_notify_subs` ke liye read-only DB kholne ka seam — `null` matlab file hai hi nahi. */
    fun interface NotifyDbOpener {
        fun openReadOnly(path: String): KanbanNotifyDb?
    }

    /** Typed DB seam — har method asal ka ek SQL statement hai. */
    interface KanbanNotifyDb {
        /** `SELECT delivery_metadata FROM kanban_notify_subs <key>` — row na ho ya NULL ho toh null. */
        fun subMetadata(key: SubKey): String?

        /** `SELECT MAX(id) FROM task_events WHERE task_id = ?` — koi event na ho toh 0. */
        fun maxEventId(taskId: String): Long

        /** `INSERT OR IGNORE INTO kanban_notify_subs (...) VALUES (...)` (last_event_id diya hua). */
        fun insertSubIgnore(sub: SubInsert)

        /** `UPDATE kanban_notify_subs SET <column> = ? <key> [AND (<column> IS NULL OR <column> = '')]`. */
        fun updateSubColumn(key: SubKey, column: SubColumn, value: String, fillOnly: Boolean)

        /** `SELECT * FROM kanban_notify_subs [WHERE ...]` — insertion order me. */
        fun listSubs(taskId: String?, filter: ProfileFilter?): List<NotifySub>

        /** `SELECT COUNT(*) FROM kanban_notify_subs [WHERE ...]` — table na ho toh [MissingTableException]. */
        fun countSubs(filter: ProfileFilter?, platform: String?, chatId: String?, threadId: String?): Long

        /** `DELETE FROM kanban_notify_subs <key>` — row mita toh true. */
        fun deleteSub(key: SubKey): Boolean

        /** Stale done/blocked subs ka DELETE — miti rows ki ginati. */
        fun purgeStaleDone(cutoffSec: Long): Int

        /** `SELECT last_event_id FROM kanban_notify_subs <key>` — row na ho toh null. */
        fun subCursor(key: SubKey): Long?

        /** `SELECT * FROM task_events WHERE task_id = ? AND id > ? [AND kind IN (...)] ORDER BY id ASC`. */
        fun unseenEvents(taskId: String, cursor: Long, kinds: List<String>?): List<KanbanTasks.Event>

        /** `UPDATE kanban_notify_subs SET last_event_id = ? <key> AND last_event_id = ?` (CAS). */
        fun casCursor(key: SubKey, newCursor: Long, expected: Long): Boolean

        /** `UPDATE kanban_notify_subs SET last_event_id = ? <key>`. */
        fun setCursor(key: SubKey, newCursor: Long)

        /** `UPDATE kanban_notify_subs SET last_ping_event_id = MAX(last_ping_event_id, ?) <key>`. */
        fun recordPing(key: SubKey, eventId: Long)

        /** IMMEDIATE write txn (nested bina opt-in ke galti — asal `write_txn` jaisa). */
        fun <T> writeTxn(block: () -> T): T
    }

    // ---- Pure helpers ----

    /** Asal `_sub_key` — thread null ho toh khaali string. */
    fun subKey(taskId: String, platform: String, chatId: String, threadId: String?): SubKey =
        SubKey(taskId, platform, chatId, threadId ?: "")

    /** Python `str(x)` — metadata keys ke liye. */
    fun pythonStrKey(value: Any?): String = when (value) {
        null -> "None"
        is String -> value
        is Boolean -> if (value) "True" else "False"
        is Double -> pythonDoubleStr(value)
        is Float -> pythonDoubleStr(value.toDouble())
        else -> value.toString()
    }

    private fun pythonDoubleStr(d: Double): String = when {
        d.isNaN() || d.isInfinite() -> throw IllegalArgumentException("not a JSON number: $d")
        d == d.toLong().toDouble() && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble() ->
            "${d.toLong()}.0"
        else -> d.toString()
    }

    /** Python `json.dumps(..., ensure_ascii=True)` — non-ASCII `\uXXXX` (surrogate pair samet). */
    fun dumpsAscii(value: KanbanJson.Value): String = buildString { dumpAscii(value) }

    private fun StringBuilder.dumpAscii(v: KanbanJson.Value) {
        when (v) {
            is KanbanJson.Value.Str -> append(quoteAscii(v.s))
            is KanbanJson.Value.Num -> append(v.raw)
            is KanbanJson.Value.Bool -> append(if (v.b) "true" else "false")
            KanbanJson.Value.Null -> append("null")
            is KanbanJson.Value.Arr -> {
                append("[")
                v.items.forEachIndexed { i, item ->
                    if (i > 0) append(",")
                    dumpAscii(item)
                }
                append("]")
            }
            is KanbanJson.Value.Obj -> {
                append("{")
                v.entries.entries.forEachIndexed { i, (k, item) ->
                    if (i > 0) append(",")
                    append(quoteAscii(k))
                    append(":")
                    dumpAscii(item)
                }
                append("}")
            }
        }
    }

    /** Python `json.dumps(..., ensure_ascii=True)` wali quoting. */
    fun quoteAscii(s: String): String = buildString {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch.code < 0x20 || ch.code >= 0x7F) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private fun isScalarValue(v: KanbanJson.Value): Boolean = when (v) {
        is KanbanJson.Value.Str, is KanbanJson.Value.Num, is KanbanJson.Value.Bool -> true
        else -> false
    }

    private fun jsonValueToAny(v: KanbanJson.Value): Any? = when (v) {
        is KanbanJson.Value.Str -> v.s
        is KanbanJson.Value.Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull() ?: v.raw
        is KanbanJson.Value.Bool -> v.b
        KanbanJson.Value.Null -> null
        is KanbanJson.Value.Arr -> v.items.map { jsonValueToAny(it) }
        is KanbanJson.Value.Obj -> v.entries.mapValues { (_, item) -> jsonValueToAny(item) }
    }

    /**
     * Asal `_encode_notify_delivery_metadata`: Mapping nahi toh null; None /
     * non-scalar values bahar; khaali hone par null; baaki sorted keys +
     * compact separators + ASCII-escaped JSON.
     */
    fun encodeNotifyDeliveryMetadata(metadata: Any?): String? {
        if (metadata !is Map<*, *>) return null
        val clean = LinkedHashMap<String, Any?>()
        for ((k, v) in metadata) {
            if (v == null) continue
            if (v !is String && v !is Number && v !is Boolean) continue
            clean[pythonStrKey(k)] = v
        }
        if (clean.isEmpty()) return null
        val sorted = LinkedHashMap<String, KanbanJson.Value>()
        for (k in clean.keys.sorted()) sorted[k] = KanbanJson.of(clean[k])
        return dumpsAscii(KanbanJson.Value.Obj(sorted))
    }

    /**
     * Asal `_decode_notify_delivery_metadata`: Mapping mile toh waisi ki
     * waisi (bina filter); falsy / kharab JSON / non-dict par `{}`; dict
     * mile toh sirf scalar values.
     */
    fun decodeNotifyDeliveryMetadata(raw: Any?): Map<String, Any?> {
        if (raw is Map<*, *>) {
            val out = LinkedHashMap<String, Any?>()
            for ((k, v) in raw) out[pythonStrKey(k)] = v
            return out
        }
        if (!KanbanGraph.isTruthy(raw)) return emptyMap()
        val text = if (raw is String) raw else raw.toString()
        val parsed = KanbanJson.parseOrNull(text) ?: return emptyMap()
        if (parsed !is KanbanJson.Value.Obj) return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in parsed.entries) {
            if (isScalarValue(v)) out[k] = jsonValueToAny(v)
        }
        return out
    }

    /**
     * Asal `_notify_profile_filter`: `(sql, params)` — profiles null par
     * koi filter nahi; khaali profiles + unowned nahi par `"0"` (kuch nahi).
     */
    fun profileFilterSql(
        notifierProfiles: Iterable<String>?,
        includeUnowned: Boolean
    ): Pair<String, List<String>> {
        if (notifierProfiles == null) return "" to emptyList()
        val profiles = notifierProfiles.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
        val clauses = mutableListOf<String>()
        val params = mutableListOf<String>()
        if (profiles.isNotEmpty()) {
            clauses.add("notifier_profile IN (" + profiles.joinToString(",") { "?" } + ")")
            params.addAll(profiles)
        }
        if (includeUnowned) clauses.add("notifier_profile IS NULL OR notifier_profile = ''")
        if (clauses.isEmpty()) return "0" to emptyList()
        return "(" + clauses.joinToString(") OR (") + ")" to params
    }

    // ---- Subscription ops ----

    /**
     * Asal `add_notify_sub`: idempotent — INSERT OR IGNORE (nayi sub
     * `last_event_id = MAX(task_events.id)` se caught up shuru hoti hai),
     * phir chat_type / delivery_mode last-write-wins, user_id / user_id_alt /
     * notifier_profile sirf khaali row bharte hain, metadata merge hoti hai.
     * `api_server` ki default mode `notify+wake` hai, baaki ki `notify`.
     */
    fun addNotifySub(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null,
        userId: String? = null,
        userIdAlt: String? = null,
        chatType: String? = null,
        notifierProfile: String? = null,
        deliveryMode: String? = null,
        deliveryMetadata: Map<Any?, Any?>? = null,
        clock: () -> Long = { System.currentTimeMillis() / 1000 }
    ) {
        val validMode = if (deliveryMode in NOTIFY_DELIVERY_MODES) deliveryMode else null
        val insertMode = validMode ?: if (platform == "api_server") "notify+wake" else "notify"
        val key = subKey(taskId, platform, chatId, threadId)
        db.writeTxn {
            val existingRaw = db.subMetadata(key)
            val existingMetadata = decodeNotifyDeliveryMetadata(existingRaw)
            val merged = LinkedHashMap<Any?, Any?>()
            merged.putAll(existingMetadata)
            if (deliveryMetadata != null) merged.putAll(deliveryMetadata)
            val metadataJson = if (merged.isNotEmpty()) encodeNotifyDeliveryMetadata(merged) else null
            db.insertSubIgnore(
                SubInsert(
                    key = key, userId = userId, userIdAlt = userIdAlt,
                    chatType = chatType ?: "dm", notifierProfile = notifierProfile,
                    deliveryMode = insertMode, deliveryMetadataJson = metadataJson,
                    createdAt = clock(), lastEventId = db.maxEventId(taskId)
                )
            )
            val updates: List<Triple<SubColumn, String?, Boolean>> = listOf(
                Triple(SubColumn.CHAT_TYPE, chatType, false),
                Triple(SubColumn.USER_ID, userId, true),
                Triple(SubColumn.USER_ID_ALT, userIdAlt, true),
                Triple(SubColumn.NOTIFIER_PROFILE, notifierProfile, true),
                Triple(SubColumn.DELIVERY_MODE, validMode, false),
                Triple(SubColumn.DELIVERY_METADATA, metadataJson, false)
            )
            for ((column, value, fillOnly) in updates) {
                if (value.isNullOrEmpty()) continue
                db.updateSubColumn(key, column, value, fillOnly)
            }
        }
    }

    /** Asal `list_notify_subs`. */
    fun listNotifySubs(
        db: KanbanNotifyDb,
        taskId: String? = null,
        notifierProfiles: Iterable<String>? = null,
        includeUnowned: Boolean = false
    ): List<NotifySub> {
        val profiles = notifierProfiles?.toList()
        return db.listSubs(taskId, ProfileFilter(profiles, includeUnowned))
    }

    /**
     * Asal `count_notify_subs`: file na ho toh 0; table na ho toh 0; DB
     * khul na sake toh galti upar jati hai. Platform case-insensitive,
     * chat/thread bilkul exact.
     */
    fun countNotifySubs(
        opener: NotifyDbOpener,
        dbPath: String,
        notifierProfiles: Iterable<String>? = null,
        includeUnowned: Boolean = false,
        platform: String? = null,
        chatId: String? = null,
        threadId: String? = null
    ): Long {
        val db = opener.openReadOnly(dbPath) ?: return 0
        val profiles = notifierProfiles?.toList()
        return try {
            db.countSubs(ProfileFilter(profiles, includeUnowned), platform, chatId, threadId)
        } catch (e: MissingTableException) {
            0L
        }
    }

    /** Asal `remove_notify_sub` — row mita toh true. */
    fun removeNotifySub(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null
    ): Boolean = db.writeTxn { db.deleteSub(subKey(taskId, platform, chatId, threadId)) }

    /** Asal `purge_stale_done_notify_subs` — `max_age_days <= 0` matlab band. */
    fun purgeStaleDoneNotifySubs(
        db: KanbanNotifyDb,
        maxAgeDays: Any? = 30,
        clock: () -> Long = { System.currentTimeMillis() / 1000 }
    ): Int {
        val days = coerceDays(maxAgeDays)
        if (days <= 0) return 0
        val cutoff = clock() - days.toLong() * 86400L
        return db.writeTxn { db.purgeStaleDone(cutoff) }
    }

    private fun coerceDays(value: Any?): Int = when (value) {
        null -> 30
        is Boolean -> if (value) 1 else 0
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull() ?: 30
        else -> 30
    }

    // ---- Cursor ops ----

    /** Asal `_notify_cursor` — row na ho toh null. */
    fun notifyCursor(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null
    ): Long? = db.subCursor(subKey(taskId, platform, chatId, threadId))

    /**
     * Asal `unseen_events_for_sub`: `(new_cursor, events)` — cursor aage
     * NAHI badhta yaha; `advance_notify_cursor` ke baad badhta hai.
     */
    fun unseenEventsForSub(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null,
        kinds: Iterable<String>? = null
    ): Pair<Long, List<KanbanTasks.Event>> {
        val cursor = db.subCursor(subKey(taskId, platform, chatId, threadId)) ?: return 0L to emptyList()
        val kindList = kinds?.toList()?.takeIf { it.isNotEmpty() }
        val rows = db.unseenEvents(taskId, cursor, kindList)
        val newCursor = maxOf(cursor, rows.maxOfOrNull { it.id } ?: cursor)
        return newCursor to rows
    }

    /**
     * Asal `claim_unseen_events_for_sub`: `(old_cursor, new_cursor, events)`;
     * events mile toh cursor BEGIN IMMEDIATE ke andar hi aage badh jata hai.
     */
    fun claimUnseenEventsForSub(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null,
        kinds: Iterable<String>? = null
    ): Triple<Long, Long, List<KanbanTasks.Event>> = db.writeTxn {
        val key = subKey(taskId, platform, chatId, threadId)
        val oldCursor = db.subCursor(key) ?: return@writeTxn Triple(0L, 0L, emptyList())
        val (newCursor, events) = unseenEventsForSub(db, taskId, platform, chatId, threadId, kinds)
        if (events.isEmpty()) return@writeTxn Triple(oldCursor, oldCursor, emptyList())
        db.casCursor(key, newCursor, oldCursor)
        Triple(oldCursor, newCursor, events)
    }

    /** Asal `advance_notify_cursor`. */
    fun advanceNotifyCursor(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null,
        newCursor: Long
    ) = db.writeTxn { db.setCursor(subKey(taskId, platform, chatId, threadId), newCursor) }

    /** Asal `record_notify_ping` — ping checkpoint, wake cursor se alag. */
    fun recordNotifyPing(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null,
        eventId: Long
    ) = db.writeTxn { db.recordPing(subKey(taskId, platform, chatId, threadId), eventId) }

    /** Asal `rewind_notify_cursor` — CAS guard: baad me koi aage badha toh false. */
    fun rewindNotifyCursor(
        db: KanbanNotifyDb,
        taskId: String,
        platform: String,
        chatId: String,
        threadId: String? = null,
        claimedCursor: Long,
        oldCursor: Long
    ): Boolean = db.writeTxn {
        db.casCursor(subKey(taskId, platform, chatId, threadId), oldCursor, claimedCursor)
    }
}
