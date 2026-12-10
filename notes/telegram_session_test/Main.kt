package com.hermes.agent.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.DriverManager

/**
 * Telegram session store oracle harness — Kotlin side.
 *
 * Asal Kotlin code ([TelegramSessionStore]) ko sqlite-jdbc par chalata hai
 * (Room-schema tables, camelCase) aur wahi CASEs print karta hai jo
 * oracle.py asal Python mixin par chalata hai (Python-schema tables).
 * Ghaadi fixed hai (NOW) taaki timestamps akshar-ba-akshar milen.
 */
const val NOW: Double = 1700000000.0

fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> if (value is Double || value is Float) JsonPrimitive(value.toDouble()) else JsonPrimitive(value.toLong())
    is String -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
    is List<*> -> JsonArray(value.map { toJson(it) })
    is ByteArray -> JsonPrimitive(String(value, Charsets.UTF_8))
    else -> JsonPrimitive(value.toString())
}

fun emit(tag: String, value: Any?) {
    println("CASE|$tag|${Json.encodeToString(JsonElement.serializer(), toJson(value))}")
}

fun ktCheck(tag: String, ok: Boolean) {
    println("kt_$tag|${if (ok) "PASS" else "FAIL"}")
}

/** sqlite-jdbc par [TelegramTopicDb] — Room seam ka test roop. */
class JdbcTelegramTopicDb(private val conn: Connection) : TelegramTopicDb {
    private fun wrap(e: Exception): TelegramDbError =
        TelegramDbError(e.message ?: e.toString(), e)

    private fun setArgs(stmt: java.sql.PreparedStatement, args: Array<out Any?>) {
        args.forEachIndexed { i, v ->
            when (v) {
                null -> stmt.setObject(i + 1, null)
                is Int -> stmt.setInt(i + 1, v)
                is Long -> stmt.setLong(i + 1, v)
                is Double -> stmt.setDouble(i + 1, v)
                is Boolean -> stmt.setInt(i + 1, if (v) 1 else 0)
                else -> stmt.setString(i + 1, v.toString())
            }
        }
    }

    override fun execSql(sql: String, args: Array<out Any?>) {
        try {
            conn.prepareStatement(sql).use { stmt ->
                setArgs(stmt, args)
                stmt.execute()
            }
        } catch (e: Exception) {
            throw wrap(e)
        }
    }

    override fun execUpdate(sql: String, args: Array<out Any?>): Int {
        return try {
            conn.prepareStatement(sql).use { stmt ->
                setArgs(stmt, args)
                stmt.executeUpdate()
            }
        } catch (e: Exception) {
            throw wrap(e)
        }
    }

    private fun rowMap(rs: java.sql.ResultSet): Map<String, Any?> {
        val meta = rs.metaData
        val out = LinkedHashMap<String, Any?>()
        for (i in 1..meta.columnCount) {
            out[meta.getColumnLabel(i)] = rs.getObject(i)
        }
        return out
    }

    override fun queryOne(sql: String, args: Array<out Any?>): Map<String, Any?>? {
        return try {
            conn.prepareStatement(sql).use { stmt ->
                setArgs(stmt, args)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rowMap(rs) else null
                }
            }
        } catch (e: Exception) {
            throw wrap(e)
        }
    }

    override fun queryAll(sql: String, args: Array<out Any?>): List<Map<String, Any?>> {
        return try {
            conn.prepareStatement(sql).use { stmt ->
                setArgs(stmt, args)
                stmt.executeQuery().use { rs ->
                    val out = mutableListOf<Map<String, Any?>>()
                    while (rs.next()) out.add(rowMap(rs))
                    out
                }
            }
        } catch (e: Exception) {
            throw wrap(e)
        }
    }

    override fun <T> write(block: (TelegramTopicDb) -> T): T {
        val prev = conn.autoCommit
        conn.autoCommit = false
        return try {
            val result = block(this)
            conn.commit()
            result
        } catch (e: Exception) {
            try {
                conn.rollback()
            } catch (_: Exception) {
            }
            throw e
        } finally {
            conn.autoCommit = prev
        }
    }

    override fun tableColumns(table: String): Set<String> {
        return try {
            conn.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA table_info('$table')").use { rs ->
                    val out = mutableSetOf<String>()
                    while (rs.next()) out.add(rs.getString("name"))
                    out
                }
            }
        } catch (e: Exception) {
            throw wrap(e)
        }
    }

    override fun rebuildTable(table: String, legacyName: String, ddl: String, copySql: String) {
        execSql("ALTER TABLE $table RENAME TO $legacyName")
        execSql(ddl)
        execSql(copySql)
        execSql("DROP TABLE $legacyName")
    }
}

fun newDb(): Connection {
    val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    conn.createStatement().use { stmt ->
        stmt.execute("PRAGMA foreign_keys=ON")
        stmt.execute(
            "CREATE TABLE sessions (" +
                "id TEXT PRIMARY KEY, source TEXT NOT NULL, userId TEXT, " +
                "profileName TEXT, title TEXT, systemPromptHash TEXT, " +
                "modelConfig TEXT, startedAt REAL NOT NULL, endedAt REAL, " +
                "lastActivityAt REAL, messageCount INTEGER DEFAULT 0, " +
                "toolCallCount INTEGER DEFAULT 0, inputTokens INTEGER DEFAULT 0, " +
                "outputTokens INTEGER DEFAULT 0, cacheReadTokens INTEGER DEFAULT 0, " +
                "cacheWriteTokens INTEGER DEFAULT 0, reasoningTokens INTEGER DEFAULT 0, " +
                "metadataJson TEXT DEFAULT '{}', rewindCount INTEGER DEFAULT 0)"
        )
        stmt.execute(
            "CREATE TABLE messages (" +
                "id INTEGER PRIMARY KEY, sessionId TEXT NOT NULL, role TEXT NOT NULL, " +
                "content TEXT, displayKind TEXT, timestamp REAL NOT NULL, " +
                "active INTEGER DEFAULT 1, toolName TEXT, toolCalls TEXT, " +
                "toolCallId TEXT, tokenCount INTEGER DEFAULT 0, reasoning TEXT, " +
                "metadataJson TEXT DEFAULT '{}')"
        )
        stmt.execute("CREATE INDEX idx_messages_session ON messages(sessionId, timestamp)")
        stmt.execute(
            "CREATE TABLE system_prompts (" +
                "hash TEXT PRIMARY KEY, prompt TEXT NOT NULL, created_at REAL NOT NULL)"
        )
        stmt.execute("CREATE TABLE state_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }
    return conn
}

fun modeRow(db: JdbcTelegramTopicDb, chat: String, profile: String = "default"): Map<String, Any?>? =
    db.queryOne(
        "SELECT * FROM telegram_dm_topic_mode WHERE profile_name=? AND chat_id=?",
        arrayOf(profile, chat)
    )

fun bindings(db: JdbcTelegramTopicDb, chat: String, profile: String = "default"): List<Map<String, Any?>> =
    db.queryAll(
        "SELECT * FROM telegram_dm_topic_bindings WHERE profile_name=? AND chat_id=? ORDER BY thread_id",
        arrayOf(profile, chat)
    )

fun canonUnlinked(rows: List<TelegramSessionRow>): List<Map<String, Any?>> =
    rows.map { r ->
        mapOf<String, Any?>(
            "id" to r.id,
            "preview" to r.preview,
            "last_active" to r.lastActive,
            "system_prompt" to r.systemPrompt
        )
    }

fun main() {
    // -- SQL fragments (Python ke roomify ke barabar hone chahiye) --
    emit("sql_preview_raw", TELEGRAM_PREVIEW_RAW_SQL)
    emit("sql_last_active", TELEGRAM_LAST_ACTIVE_SQL)

    // -- normalize profile --
    emit(
        "normalize_profile",
        listOf("", "  ", null, "work", "  prod  ", "default").map {
            normalizeTelegramTopicProfileName(it)
        }
    )

    // -- shape preview --
    val texts = listOf(
        "", "   ", "hello world",
        "x".repeat(61), "x".repeat(60),
        "pehli line\ndusri line\rteesri",
        "[IMPORTANT: The user has invoked the \"work\" skill. The full skill content is loaded below.]" +
            " body body ".repeat(3) +
            " The user has provided the following instruction alongside the skill invocation: fix the title",
        "[IMPORTANT: The user has invoked the \"work\" skill. The full skill content is loaded below.] body",
        "[/initiate-setup] hello",
        "head part" + "\u001E" + "tail part",
        "a".repeat(100) + "\u001E" + "b".repeat(100)
    )
    emit("shape_preview", texts.map { TelegramSessionStore.shapePreview(it) })

    // -- fresh migration + enable/disable/bind/delete --
    val conn = newDb()
    val jdbc = JdbcTelegramTopicDb(conn)
    val store = TelegramSessionStore(jdbc) { NOW }
    conn.createStatement().use { stmt ->
        stmt.execute(
            "INSERT INTO sessions (id, source, userId, startedAt) VALUES " +
                "('s1', 'telegram', 'u1', 1000), ('s2', 'telegram', 'u1', 1100), " +
                "('s5', 'telegram', 'u1', 1200)"
        )
    }
    emit("topic_read_absent_enabled", store.isTelegramTopicModeEnabled(chatId = "c1", userId = "u1"))
    emit("topic_read_absent_binding", store.getTelegramTopicBinding(chatId = "c1", threadId = "t1"))
    emit("topic_read_absent_list", store.listTelegramTopicBindingsForChat(chatId = "c1"))
    emit("topic_read_absent_linked", store.isTelegramSessionLinkedToTopic(sessionId = "s-x"))
    store.disableTelegramTopicMode(chatId = "c1") // absent tables = no-op
    emit("disable_absent_ok", true)

    store.enableTelegramTopicMode(
        chatId = "c1", userId = "u1",
        hasTopicsEnabled = true, allowsUsersToCreateTopics = false
    )
    emit("enable_row", modeRow(jdbc, "c1"))
    emit("is_enabled", store.isTelegramTopicModeEnabled(chatId = "c1", userId = "u1"))
    emit("is_enabled_wrong_user", store.isTelegramTopicModeEnabled(chatId = "c1", userId = "u2"))
    emit("is_enabled_wrong_chat", store.isTelegramTopicModeEnabled(chatId = "c9", userId = "u1"))

    store.bindTelegramTopic(chatId = "c1", threadId = "11", userId = "u1", sessionKey = "k1", sessionId = "s1")
    store.bindTelegramTopic(
        chatId = "c1", threadId = "22", userId = "u1",
        sessionKey = "k2", sessionId = "s2", managedMode = "manual"
    )
    emit("bindings_after_bind", bindings(jdbc, "c1"))
    emit("get_binding", store.getTelegramTopicBinding(chatId = "c1", threadId = "11"))
    emit("get_binding_by_session", store.getTelegramTopicBindingBySession(sessionId = "s2"))
    emit("is_linked_s1", store.isTelegramSessionLinkedToTopic(sessionId = "s1"))
    // rebind same pair = idempotent
    store.bindTelegramTopic(chatId = "c1", threadId = "11", userId = "u1", sessionKey = "k1", sessionId = "s1")
    emit("rebind_same_ok", bindings(jdbc, "c1"))
    // same session, different topic = IllegalArgumentException
    try {
        store.bindTelegramTopic(chatId = "c1", threadId = "99", userId = "u1", sessionKey = "k9", sessionId = "s1")
        emit("bind_conflict", "NO-ERROR")
    } catch (e: IllegalArgumentException) {
        emit("bind_conflict", e.message)
    }

    emit("delete_one", store.deleteTelegramTopicBinding(chatId = "c1", threadId = "11"))
    emit("bindings_after_delete_one", bindings(jdbc, "c1"))
    emit("mode_still_enabled", modeRow(jdbc, "c1")?.get("enabled"))
    emit("delete_last", store.deleteTelegramTopicBinding(chatId = "c1", threadId = "22"))
    emit("mode_after_last_delete", modeRow(jdbc, "c1"))
    emit("delete_absent", store.deleteTelegramTopicBinding(chatId = "c1", threadId = "22"))
    emit("is_linked_after_delete", store.isTelegramSessionLinkedToTopic(sessionId = "s2"))

    // disable with clearBindings=false keeps bindings
    store.enableTelegramTopicMode(chatId = "c2", userId = "u1")
    store.bindTelegramTopic(chatId = "c2", threadId = "5", userId = "u1", sessionKey = "k5", sessionId = "s5")
    store.disableTelegramTopicMode(chatId = "c2", clearBindings = false)
    emit("disable_keep_bindings", bindings(jdbc, "c2"))
    emit("mode_after_disable", modeRow(jdbc, "c2"))
    store.disableTelegramTopicMode(chatId = "c2", clearBindings = true)
    emit("disable_clear_bindings", bindings(jdbc, "c2"))

    // -- pre-v3 migration heal --
    val conn2 = newDb()
    val jdbc2 = JdbcTelegramTopicDb(conn2)
    val store2 = TelegramSessionStore(jdbc2) { NOW }
    conn2.createStatement().use { stmt ->
        stmt.execute(
            "CREATE TABLE telegram_dm_topic_mode (" +
                "chat_id TEXT NOT NULL, user_id TEXT NOT NULL, " +
                "enabled INTEGER NOT NULL DEFAULT 1, activated_at REAL NOT NULL, " +
                "updated_at REAL NOT NULL, has_topics_enabled INTEGER, " +
                "allows_users_to_create_topics INTEGER, capability_checked_at REAL, " +
                "intro_message_id TEXT, pinned_message_id TEXT, " +
                "PRIMARY KEY (chat_id))"
        )
        stmt.execute(
            "CREATE TABLE telegram_dm_topic_bindings (" +
                "chat_id TEXT NOT NULL, thread_id TEXT NOT NULL, user_id TEXT NOT NULL, " +
                "session_key TEXT NOT NULL, session_id TEXT NOT NULL, " +
                "managed_mode TEXT NOT NULL DEFAULT 'auto', linked_at REAL NOT NULL, " +
                "updated_at REAL NOT NULL, PRIMARY KEY (chat_id, thread_id))"
        )
        stmt.execute("INSERT INTO sessions (id, source, userId, startedAt) VALUES ('sx', 'telegram', 'u1', 1000)")
        stmt.execute(
            "INSERT INTO telegram_dm_topic_mode (chat_id, user_id, enabled, activated_at, updated_at) " +
                "VALUES ('old', 'u1', 1, 900, 900)"
        )
        stmt.execute(
            "INSERT INTO telegram_dm_topic_bindings (chat_id, thread_id, user_id, session_key, session_id, linked_at, updated_at) " +
                "VALUES ('old', '7', 'u1', 'k7', 'sx', 900, 900)"
        )
        stmt.execute(
            "INSERT INTO telegram_dm_topic_bindings (chat_id, thread_id, user_id, session_key, session_id, linked_at, updated_at) " +
                "VALUES ('old', '8', 'u1', 'k8', 'gone-session', 900, 900)"
        )
    }
    emit("prev3_healed_enabled", store2.isTelegramTopicModeEnabled(chatId = "old", userId = "u1"))
    emit("prev3_bindings", bindings(jdbc2, "old"))
    emit(
        "prev3_meta",
        jdbc2.queryOne(
            "SELECT value FROM state_meta WHERE key='telegram_dm_topic_schema_version'"
        )?.get("value")
    )

    // -- unlinked sessions --
    val conn3 = newDb()
    val jdbc3 = JdbcTelegramTopicDb(conn3)
    val store3 = TelegramSessionStore(jdbc3) { NOW }
    conn3.createStatement().use { stmt ->
        stmt.execute("INSERT INTO system_prompts (hash, prompt, created_at) VALUES ('h1', 'Be helpful', 100)")
        stmt.execute(
            "INSERT INTO sessions (id, source, userId, profileName, title, systemPromptHash, startedAt, lastActivityAt) VALUES " +
                "('s1', 'telegram', 'u1', 'default', 'one', 'h1', 1000, 1500), " +
                "('s2', 'telegram', 'u1', 'default', 'two', NULL, 1100, NULL), " +
                "('s3', 'telegram', 'u1', 'work', 'three', NULL, 1200, NULL), " +
                "('s4', 'telegram', 'u2', 'default', 'four', NULL, 1300, NULL), " +
                "('s5', 'telegram', 'u1', 'default', 'five', NULL, 1400, NULL), " +
                "('s6', 'telegram', 'u1', 'default', 'six', NULL, 1500, NULL), " +
                "('s7', 'telegram', 'u1', 'default', 'seven', NULL, 1600, NULL), " +
                "('s8', 'cli', 'u1', 'default', 'eight', NULL, 1700, NULL), " +
                "('s9', 'telegram', 'u1', NULL, 'nine', NULL, 1800, NULL)"
        )
        stmt.execute(
            "INSERT INTO messages (sessionId, role, content, displayKind, timestamp) VALUES " +
                "('s1', 'user', 'hello from s1', NULL, 1500), " +
                "('s1', 'assistant', 'reply', NULL, 1501), " +
                "('s2', 'user', 'hello from s2', NULL, 1200), " +
                "('s3', 'user', 'hello from s3', NULL, 1250), " +
                "('s4', 'user', 'hello from s4', NULL, 1350), " +
                "('s6', 'user', 'hidden first', 'hidden', 1500), " +
                "('s6', 'user', 'visible second', NULL, 1550), " +
                "('s7', 'user', '[CONTEXT SUMMARY]: old summary --- END OF CONTEXT SUMMARY — respond to the message below, not the summary above --- ask about s7', NULL, 1650), " +
                "('s8', 'user', 'hello from s8', NULL, 1750), " +
                "('s9', 'user', 'hello from s9 with a very long message that goes past sixty characters for preview truncation', NULL, 1850)"
        )
    }
    store3.enableTelegramTopicMode(chatId = "c1", userId = "u1")
    store3.bindTelegramTopic(chatId = "c1", threadId = "1", userId = "u1", sessionKey = "k2", sessionId = "s2")
    emit(
        "unlinked_default",
        canonUnlinked(
            store3.listUnlinkedTelegramSessionsForUser(chatId = "c1", userId = "u1", profileName = "default")
        )
    )
    emit(
        "unlinked_work_profile",
        canonUnlinked(
            store3.listUnlinkedTelegramSessionsForUser(chatId = "c1", userId = "u1", profileName = "work")
        )
    )
    emit(
        "unlinked_limit2",
        canonUnlinked(
            store3.listUnlinkedTelegramSessionsForUser(
                chatId = "c1", userId = "u1", profileName = "default", limit = 2
            )
        )
    )
    // bindings table absent -> fallback (sab unlinked)
    val conn4 = newDb()
    val jdbc4 = JdbcTelegramTopicDb(conn4)
    val store4 = TelegramSessionStore(jdbc4) { NOW }
    conn4.createStatement().use { stmt ->
        stmt.execute(
            "INSERT INTO sessions (id, source, userId, profileName, startedAt) VALUES " +
                "('a1', 'telegram', 'u1', 'default', 1000), ('a2', 'telegram', 'u1', 'default', 1100)"
        )
        stmt.execute(
            "INSERT INTO messages (sessionId, role, content, timestamp) VALUES " +
                "('a1', 'user', 'msg a1', 1000), ('a2', 'user', 'msg a2', 1100)"
        )
    }
    emit(
        "unlinked_no_bindings_table",
        canonUnlinked(
            store4.listUnlinkedTelegramSessionsForUser(chatId = "c1", userId = "u1", profileName = "default")
        )
    )

    // -- Kotlin-only checks --
    ktCheck("topic_ddl_pk", TelegramSessionStore.TOPIC_MODE_DDL.contains("PRIMARY KEY (profile_name, chat_id)"))
    ktCheck("bindings_ddl_fk", TelegramSessionStore.TOPIC_BINDINGS_DDL.contains("ON DELETE CASCADE"))
    ktCheck("preview_sql_has_indexed_by", TELEGRAM_PREVIEW_RAW_SQL.contains("INDEXED BY idx_messages_session"))
    ktCheck("last_active_sql_window", TELEGRAM_LAST_ACTIVE_SQL.contains("BETWEEN 0.0 AND 4200000000.0"))
    ktCheck("unlinked_head_has_scope", TELEGRAM_UNLINKED_SELECT_HEAD.contains("s.source = 'telegram'"))
    ktCheck("schema_version", TelegramSessionStore.TOPIC_SCHEMA_VERSION == "3")
}
