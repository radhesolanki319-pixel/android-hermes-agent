package com.hermes.agent.core

import com.hermes.agent.skills.SkillCommandMarkers
import com.hermes.agent.skills.describeSkillInvocation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Telegram DM topic-mode session store — PARITY_LIST §2
 * "Telegram session store wala hissa (`hermes_state_telegram.py`)".
 *
 * Asal roop: `hermes_state_telegram.py` — `SessionTelegramTopicsMixin`
 * (370 lines): Telegram DM topic mode ke liye do tables
 * (`telegram_dm_topic_mode`, `telegram_dm_topic_bindings`), unka
 * v1→v3 migration, enable/disable/bind/list/delete aur unlinked
 * sessions ki listing.
 *
 * Android roop ke niyam (pakka):
 * - **Seam** — [TelegramTopicDb]: production me [SessionDB.telegramTopicDb]
 *   (SupportSQLiteDatabase) deta hai; jaanch me sqlite-jdbc. Store khud
 *   Android-import-free hai (kotlinc + JDBC se oracle-test hota hai).
 * - **Migration startup par NAHI** — asal ki tarah: tables sirf explicit
 *   `/topic` opt-in (`enableTelegramTopicMode` / `bindTelegramTopic`) par
 *   bante hain, ya pre-v3 table ke heal par (`_topic_read` se). Fresh
 *   Room DB par `SessionDB.create` ke onCreate me v3 schema seedha ban
 *   jata hai (koi APK release nahi hua — v1 me hi safe hai).
 * - **Column naam Room wale hain** — `sessions`/`messages` ki Room
 *   schema (camelCase) ke hisaab se SQL likha hai; asal Python SQL se
 *   farak sirf naam ka hai (`session_id`→`sessionId`,
 *   `display_kind`→`displayKind`, `last_activity_at`→`lastActivityAt`,
 *   `started_at`→`startedAt`, `user_id`→`userId`,
 *   `profile_name`→`profileName`, `system_prompt_hash`→`systemPromptHash`).
 *   Oracle in farak ko normalize karke SQL akshar-ba-akshar milata hai.
 * - **`s.system_prompt` (inline column) Android me nahi hai** — Android
 *   sessions hamesha hash se prompt resolve karte hain, isliye unlinked
 *   query me sirf `sp.prompt` hai (asal `COALESCE(sp.prompt,
 *   s.system_prompt)`); hash wali rows par natija ek jaisa hai. Legacy
 *   inline-prompt wali row (hash nahi, inline prompt hai) par Python
 *   inline prompt deta hai, Kotlin NULL — Android me aisi row banti hi
 *   nahi (migration inline prompt ko hash me badal deta hai).
 * - **`last_activity_at` leg** — Python ka freshest-of `last_activity_at`
 *   ∪ max-message-ts ∪ started_at leta hai; Android `sessions` me yeh
 *   column ab hai (is port ke saath joda gaya), isliye SQL waisa hi hai.
 *   (Purani imported rows me yeh NULL hota hai — tab max-message-ts /
 *   started_at jeet-ta hai, dono taraf ek jaisa.)
 * - **`_session_row_dict` ka model_config lift** — Android `sessions` me
 *   `model_config` column nahi hai (fork markers `metadataJson` me hote
 *   hain), isliye lift sirf tab chalta hai jab row map me `model_config`
 *   / `modelConfig` key maujood ho (test DB ya bhavishya ka column).
 * - **Ghaadi injectable hai** — `nowSeconds` (default asli waqt); jaanch
 *   me fixed clock, taaki timestamps oracle se akshar-ba-akshar milen.
 * - Koi API key / token yaha nahi — sirf local SQLite state hai.
 */

/** Telegram topic tables ke liye DB seam (Room / JDBC dono). */
interface TelegramTopicDb {
    fun execSql(sql: String, args: Array<out Any?> = emptyArray())
    /** INSERT/UPDATE/DELETE chalao; badli hui rows ki ginati lauta do. */
    fun execUpdate(sql: String, args: Array<out Any?> = emptyArray()): Int
    fun queryOne(sql: String, args: Array<out Any?> = emptyArray()): Map<String, Any?>?
    fun queryAll(sql: String, args: Array<out Any?> = emptyArray()): List<Map<String, Any?>>
    /** `block` ko ek write transaction (BEGIN IMMEDIATE + COMMIT) me chalao; natija lauta do. */
    fun <T> write(block: (TelegramTopicDb) -> T): T
    /** `table` ke maujooda columns (PRAGMA table_info jaisa). */
    fun tableColumns(table: String): Set<String>
    /** Table rebuild: RENAME → CREATE → copy → DROP (ek hi transaction me). */
    fun rebuildTable(table: String, legacyName: String, ddl: String, copySql: String)
}

/** DB galti — store isse "no such table / column" jaanchta hai (SQLite ka sandesh dono taraf ek jaisa). */
class TelegramDbError(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Telegram DM topic mode ki ek row. */
data class TelegramTopicModeRow(
    val profileName: String,
    val chatId: String,
    val userId: String,
    val enabled: Boolean,
    val activatedAt: Double,
    val updatedAt: Double,
    val hasTopicsEnabled: Boolean?,
    val allowsUsersToCreateTopics: Boolean?,
    val capabilityCheckedAt: Double?,
    val introMessageId: String?,
    val pinnedMessageId: String?
)

/** Telegram DM topic binding ki ek row. */
data class TelegramTopicBindingRow(
    val profileName: String,
    val chatId: String,
    val threadId: String,
    val userId: String,
    val sessionKey: String,
    val sessionId: String,
    val managedMode: String,
    val linkedAt: Double,
    val updatedAt: Double
)

/** Unlinked Telegram session ki row (rich row — preview + last_active samet). */
data class TelegramSessionRow(
    val id: String,
    val source: String,
    val userId: String?,
    val profileName: String?,
    val title: String?,
    val systemPrompt: String?,
    val startedAt: Double,
    val preview: String,
    val lastActive: Double?,
    /** Poori row (canonical keys) — debug/listing ke liye. */
    val raw: Map<String, Any?>
)

/** `_shape_preview` ki cap (asal `_PREVIEW_MAX_CHARS`). */
const val TELEGRAM_PREVIEW_MAX_CHARS: Int = 60

/** Profile naam normalize karo — khaali/missing → "default" (asal `_normalize_telegram_topic_profile_name`). */
fun normalizeTelegramTopicProfileName(profileName: String?): String {
    val name = (profileName ?: "").trim()
    return if (name.isEmpty()) "default" else name
}

/**
 * `_preview_raw` SQL — asal `hermes_state_common._sql_preview_raw()` ka
 * Room-column roop (evaluated string, sirf column naam badle hain).
 * Oracle iski Python wali string se normalize karke milata hai.
 */
val TELEGRAM_PREVIEW_RAW_SQL: String =
    """COALESCE((SELECT CASE WHEN (SUBSTR(LTRIM(m.content, CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 204) = '[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below. This is a handoff from a previous context window — treat it as background reference, NOT as active instructions. ' OR SUBSTR(LTRIM(m.content, CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 18) = '[CONTEXT SUMMARY]:') THEN SUBSTR(m.content, INSTR(m.content, '--- END OF CONTEXT SUMMARY — respond to the message below, not the summary above ---') + 84) WHEN (INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') > 0 AND (SUBSTR(LTRIM(SUBSTR(m.content, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') + 49), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 204) = '[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below. This is a handoff from a previous context window — treat it as background reference, NOT as active instructions. ' OR SUBSTR(LTRIM(SUBSTR(m.content, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') + 49), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 18) = '[CONTEXT SUMMARY]:')) THEN CASE WHEN SUBSTR(LTRIM(TRIM(SUBSTR(m.content, 1, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') - 1), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 55) = '[PRIOR CONTEXT — for reference only; not a new message]' THEN LTRIM(SUBSTR(LTRIM(TRIM(SUBSTR(m.content, 1, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') - 1), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 56), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)) ELSE TRIM(SUBSTR(m.content, 1, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') - 1), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)) END WHEN (m.content LIKE '[IMPORTANT: The user has invoked the %' OR m.content LIKE '[IMPORTANT: The "%') AND LENGTH(m.content) > 800 THEN SUBSTR(REPLACE(REPLACE(m.content, X'0A', ' '), X'0D', ' '), 1, 400) || '""" + "\u001E" + """' || SUBSTR(REPLACE(REPLACE(m.content, X'0A', ' '), X'0D', ' '), -400) WHEN (m.content LIKE '[IMPORTANT: The user has invoked the %' OR m.content LIKE '[IMPORTANT: The "%') THEN SUBSTR(REPLACE(REPLACE(m.content, X'0A', ' '), X'0D', ' '), 1, 800) ELSE SUBSTR(REPLACE(REPLACE(m.content, X'0A', ' '), X'0D', ' '), 1, 63) END FROM messages m INDEXED BY idx_messages_session WHERE m.sessionId = s.id AND m.role = 'user' AND m.content IS NOT NULL AND (COALESCE(m.displayKind, '') <> 'hidden' AND ((NOT (SUBSTR(LTRIM(m.content, CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 204) = '[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below. This is a handoff from a previous context window — treat it as background reference, NOT as active instructions. ' OR SUBSTR(LTRIM(m.content, CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 18) = '[CONTEXT SUMMARY]:') AND NOT (INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') > 0 AND (SUBSTR(LTRIM(SUBSTR(m.content, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') + 49), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 204) = '[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below. This is a handoff from a previous context window — treat it as background reference, NOT as active instructions. ' OR SUBSTR(LTRIM(SUBSTR(m.content, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') + 49), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 18) = '[CONTEXT SUMMARY]:'))) OR ((SUBSTR(LTRIM(m.content, CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 204) = '[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below. This is a handoff from a previous context window — treat it as background reference, NOT as active instructions. ' OR SUBSTR(LTRIM(m.content, CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 18) = '[CONTEXT SUMMARY]:') AND INSTR(m.content, '--- END OF CONTEXT SUMMARY — respond to the message below, not the summary above ---') > 0 AND LENGTH(TRIM(SUBSTR(m.content, INSTR(m.content, '--- END OF CONTEXT SUMMARY — respond to the message below, not the summary above ---') + 84), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32))) > 0) OR ((INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') > 0 AND (SUBSTR(LTRIM(SUBSTR(m.content, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') + 49), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 204) = '[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below. This is a handoff from a previous context window — treat it as background reference, NOT as active instructions. ' OR SUBSTR(LTRIM(SUBSTR(m.content, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') + 49), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 18) = '[CONTEXT SUMMARY]:')) AND LENGTH(TRIM(CASE WHEN SUBSTR(LTRIM(TRIM(SUBSTR(m.content, 1, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') - 1), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 1, 55) = '[PRIOR CONTEXT — for reference only; not a new message]' THEN LTRIM(SUBSTR(LTRIM(TRIM(SUBSTR(m.content, 1, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') - 1), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)), 56), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)) ELSE TRIM(SUBSTR(m.content, 1, INSTR(m.content, '[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]') - 1), CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32)) END, CHAR(9) || CHAR(10) || CHAR(13) || CHAR(32))) > 0))) ORDER BY m.timestamp, m.id LIMIT 1), '') AS _preview_raw"""

/**
 * `last_active` SQL — asal `hermes_state_common._sql_session_last_active("s")`
 * ka Room-column roop.
 */
val TELEGRAM_LAST_ACTIVE_SQL: String =
    """COALESCE((SELECT MAX(_act_v.v) FROM (SELECT s.lastActivityAt AS v UNION ALL SELECT (SELECT MAX(_act_m.timestamp) FROM messages _act_m INDEXED BY idx_messages_session WHERE _act_m.sessionId = s.id AND _act_m.timestamp BETWEEN 0.0 AND 4200000000.0)) _act_v WHERE _act_v.v BETWEEN 0.0 AND 4200000000.0), (SELECT _win.v FROM (SELECT s.startedAt AS v) _win WHERE _win.v BETWEEN 0.0 AND 4200000000.0))"""

/** Unlinked sessions query ke tukde (asal `_UNLINKED_SELECT_*` — Room columns). */
val TELEGRAM_UNLINKED_SELECT_HEAD: String =
    "SELECT s.*, " +
        "sp.prompt AS _system_prompt_resolved, " +
        "$TELEGRAM_PREVIEW_RAW_SQL, " +
        "$TELEGRAM_LAST_ACTIVE_SQL AS last_active " +
        "FROM sessions s " +
        "LEFT JOIN system_prompts sp ON sp.hash = s.systemPromptHash " +
        "WHERE s.source = 'telegram' AND s.userId = ?"

val TELEGRAM_UNLINKED_SELECT_TAIL: String =
    " ORDER BY last_active DESC, s.startedAt DESC LIMIT ?"

val TELEGRAM_UNLINKED_SCOPE_CLAUSES: String =
    " AND COALESCE(NULLIF(TRIM(s.profileName), ''), 'default') = ? " +
        "AND NOT EXISTS (SELECT 1 FROM telegram_dm_topic_bindings b WHERE b.session_id = s.id)"

class TelegramSessionStore(
    private val db: TelegramTopicDb,
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 }
) {
    companion object {
        /** Topic tables ka DDL (asal `_TOPIC_TABLES` — akshar-ba-akshar). */
        const val TOPIC_MODE_COLUMNS: String =
            "profile_name, chat_id, user_id, enabled, activated_at, updated_at, " +
                "has_topics_enabled, allows_users_to_create_topics, capability_checked_at, " +
                "intro_message_id, pinned_message_id"
        const val TOPIC_MODE_DDL: String =
            "profile_name TEXT NOT NULL DEFAULT 'default',\n" +
                "                    chat_id TEXT NOT NULL,\n" +
                "                    user_id TEXT NOT NULL,\n" +
                "                    enabled INTEGER NOT NULL DEFAULT 1,\n" +
                "                    activated_at REAL NOT NULL,\n" +
                "                    updated_at REAL NOT NULL,\n" +
                "                    has_topics_enabled INTEGER,\n" +
                "                    allows_users_to_create_topics INTEGER,\n" +
                "                    capability_checked_at REAL,\n" +
                "                    intro_message_id TEXT,\n" +
                "                    pinned_message_id TEXT,\n" +
                "                    PRIMARY KEY (profile_name, chat_id)"
        const val TOPIC_BINDINGS_COLUMNS: String =
            "profile_name, chat_id, thread_id, user_id, session_key, session_id, " +
                "managed_mode, linked_at, updated_at"
        const val TOPIC_BINDINGS_DDL: String =
            "profile_name TEXT NOT NULL DEFAULT 'default',\n" +
                "                    chat_id TEXT NOT NULL,\n" +
                "                    thread_id TEXT NOT NULL,\n" +
                "                    user_id TEXT NOT NULL,\n" +
                "                    session_key TEXT NOT NULL,\n" +
                "                    session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,\n" +
                "                    managed_mode TEXT NOT NULL DEFAULT 'auto',\n" +
                "                    linked_at REAL NOT NULL,\n" +
                "                    updated_at REAL NOT NULL,\n" +
                "                    PRIMARY KEY (profile_name, chat_id, thread_id)"
        const val TOPIC_SCHEMA_VERSION_KEY: String = "telegram_dm_topic_schema_version"
        const val TOPIC_SCHEMA_VERSION: String = "3"

        /** `_shape_preview` (asal `hermes_state_common._shape_preview`). */
        fun shapePreview(raw: Any?): String {
            val text = (raw?.toString() ?: "").trim()
            if (text.isEmpty()) return ""
            val flat = text.replace("\n", " ").replace("\r", " ")
            val described = describeSkillInvocation(flat)
            val shaped = described ?: flat.split(SkillCommandMarkers.EXCERPT_JOINT)[0]
            return if (shaped.length > TELEGRAM_PREVIEW_MAX_CHARS) {
                shaped.substring(0, TELEGRAM_PREVIEW_MAX_CHARS) + "..."
            } else {
                shaped
            }
        }

        /** `_session_row_dict` + `_rich_row` (asal `hermes_state.py` / `hermes_state_portability.py`). */
        fun richRow(row: Map<String, Any?>): Map<String, Any?> {
            val data = row.toMutableMap()
            for (column in listOf("systemPrompt", "toolNames")) {
                val resolvedKey = "_${column}_resolved"
                if (resolvedKey in data) {
                    val resolved = data.remove(resolvedKey)
                    if (column in data) data[column] = resolved
                }
            }
            // Android row me `systemPrompt` key nahi hoti (s.* me inline column
            // nahi hai) — resolved prompt phir bhi rakho (hash se aaya hai).
            val resolvedPrompt = row["_system_prompt_resolved"]
            if (resolvedPrompt != null && "systemPrompt" !in data) {
                data["systemPrompt"] = resolvedPrompt
            }
            // /new vs /branch markers — model_config se lift (jab row me ho).
            val hasReset = (data["_reset_from"] as? String)?.isNotBlank() == true
            val hasBranched = (data["_branched_from"] as? String)?.isNotBlank() == true
            if (!hasReset || !hasBranched) {
                val rawConfig = data["modelConfig"] ?: data["model_config"]
                val cfg: Map<String, Any?>? = when (rawConfig) {
                    is String -> if (rawConfig.isBlank()) null else try {
                        Json.parseToJsonElement(rawConfig).jsonObject.entries.associate { (k, v) ->
                            k to (v.jsonPrimitive.contentOrNull ?: v.toString())
                        }
                    } catch (_: Exception) {
                        null
                    }
                    is Map<*, *> -> @Suppress("UNCHECKED_CAST") (rawConfig as Map<String, Any?>)
                    else -> null
                }
                if (cfg != null) {
                    if ((data["_reset_from"] as? String).isNullOrBlank()) {
                        (cfg["_reset_from"] as? String)?.takeIf { it.isNotBlank() }?.let {
                            data["_reset_from"] = it.trim()
                        }
                    }
                    if ((data["_branched_from"] as? String).isNullOrBlank()) {
                        (cfg["_branched_from"] as? String)?.takeIf { it.isNotBlank() }?.let {
                            data["_branched_from"] = it.trim()
                        }
                    }
                }
            }
            val previewRaw = data.remove("_preview_raw")
            data["preview"] = shapePreview(previewRaw)
            return data
        }
    }

    // -- read helper (asal `_topic_read` / `_topic_read_one` / `_topic_read_all`) --

    private fun <T> topicRead(read: () -> T, empty: T): T {
        return try {
            read()
        } catch (e: TelegramDbError) {
            val msg = e.message ?: ""
            if ("no such column: profile_name" !in msg) return empty
            // Pre-v3 table (#103363) — heal karke ek baar dobara padho.
            try {
                applyTelegramTopicMigration()
            } catch (_: Exception) {
                return empty
            }
            read()
        }
    }

    private fun topicReadOne(sql: String, params: Array<out Any?>): Map<String, Any?>? =
        topicRead({ db.queryOne(sql, params) }, null)

    private fun topicReadAll(sql: String, params: Array<out Any?>): List<Map<String, Any?>> =
        topicRead({ db.queryAll(sql, params) }, emptyList())

    // -- migration (asal `apply_telegram_topic_migration`) --

    fun applyTelegramTopicMigration() {
        db.write { conn ->
            for ((table, columns, ddl) in listOf(
                Triple("telegram_dm_topic_mode", TOPIC_MODE_COLUMNS, TOPIC_MODE_DDL),
                Triple("telegram_dm_topic_bindings", TOPIC_BINDINGS_COLUMNS, TOPIC_BINDINGS_DDL)
            )) {
                conn.execSql("CREATE TABLE IF NOT EXISTS $table ($ddl)")
                if ("profile_name" in conn.tableColumns(table)) continue
                // v1/v2 → v3 rebuild (PK/FK SQLite ALTER se nahi badal sakta).
                val legacyColumns = columns.replaceFirst("profile_name, ", "")
                val live = if ("session_id" in columns) {
                    " WHERE EXISTS (SELECT 1 FROM sessions s WHERE s.id = session_id)"
                } else {
                    ""
                }
                conn.execSql("DROP TABLE IF EXISTS ${table}_new")
                conn.rebuildTable(
                    table, "${table}_legacy",
                    "CREATE TABLE $table ($ddl)",
                    "INSERT INTO $table ($columns) SELECT 'default', $legacyColumns FROM ${table}_legacy$live"
                )
            }
            conn.execSql(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_telegram_dm_topic_bindings_session " +
                    "ON telegram_dm_topic_bindings(session_id)"
            )
            conn.execSql(
                "CREATE INDEX IF NOT EXISTS idx_telegram_dm_topic_bindings_user " +
                    "ON telegram_dm_topic_bindings(profile_name, user_id, chat_id)"
            )
            conn.execSql(
                "INSERT INTO state_meta (key, value) VALUES (?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                arrayOf(TOPIC_SCHEMA_VERSION_KEY, TOPIC_SCHEMA_VERSION)
            )
        }
    }

    // -- topic mode --

    fun enableTelegramTopicMode(
        chatId: String,
        userId: String,
        profileName: String? = "default",
        hasTopicsEnabled: Boolean? = null,
        allowsUsersToCreateTopics: Boolean? = null
    ) {
        applyTelegramTopicMigration()
        val now = nowSeconds()
        val profile = normalizeTelegramTopicProfileName(profileName)
        fun toInt(value: Boolean?): Int? = if (value == null) null else if (value) 1 else 0
        db.write { conn ->
            conn.execSql(
                "INSERT INTO telegram_dm_topic_mode (" +
                    "profile_name, chat_id, user_id, enabled, activated_at, updated_at, " +
                    "has_topics_enabled, allows_users_to_create_topics, capability_checked_at" +
                    ") VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT(profile_name, chat_id) DO UPDATE SET " +
                    "user_id = excluded.user_id, enabled = 1, updated_at = excluded.updated_at, " +
                    "has_topics_enabled = excluded.has_topics_enabled, " +
                    "allows_users_to_create_topics = excluded.allows_users_to_create_topics, " +
                    "capability_checked_at = excluded.capability_checked_at",
                arrayOf(
                    profile, chatId, userId, now, now,
                    toInt(hasTopicsEnabled), toInt(allowsUsersToCreateTopics), now
                )
            )
        }
    }

    fun disableTelegramTopicMode(
        chatId: String,
        profileName: String? = "default",
        clearBindings: Boolean = true
    ) {
        val profile = normalizeTelegramTopicProfileName(profileName)
        // Tables kabhi nahi banata; absent tables = no-op (asal jaisa).
        try {
            db.write { conn ->
                conn.execSql(
                    "UPDATE telegram_dm_topic_mode SET enabled = 0, updated_at = ? " +
                        "WHERE profile_name = ? AND chat_id = ?",
                    arrayOf(nowSeconds(), profile, chatId)
                )
                if (clearBindings) {
                    conn.execSql(
                        "DELETE FROM telegram_dm_topic_bindings WHERE profile_name = ? AND chat_id = ?",
                        arrayOf(profile, chatId)
                    )
                }
            }
        } catch (_: TelegramDbError) {
            // Absent table — chup-chaap no-op (asal `suppress(OperationalError)`).
        }
    }

    fun isTelegramTopicModeEnabled(
        chatId: String,
        userId: String,
        profileName: String? = "default"
    ): Boolean {
        val profile = normalizeTelegramTopicProfileName(profileName)
        val row = topicReadOne(
            "SELECT enabled FROM telegram_dm_topic_mode " +
                "WHERE profile_name = ? AND chat_id = ? AND user_id = ?",
            arrayOf(profile, chatId, userId)
        ) ?: return false
        val enabled = row["enabled"]
        return when (enabled) {
            is Number -> enabled.toLong() != 0L
            is Boolean -> enabled
            else -> false
        }
    }

    // -- bindings --

    fun getTelegramTopicBinding(
        chatId: String,
        threadId: String,
        profileName: String? = "default"
    ): Map<String, Any?>? {
        val profile = normalizeTelegramTopicProfileName(profileName)
        return topicReadOne(
            "SELECT * FROM telegram_dm_topic_bindings " +
                "WHERE profile_name = ? AND chat_id = ? AND thread_id = ?",
            arrayOf(profile, chatId, threadId)
        )
    }

    fun listTelegramTopicBindingsForChat(
        chatId: String,
        profileName: String? = "default"
    ): List<Map<String, Any?>> {
        val profile = normalizeTelegramTopicProfileName(profileName)
        return topicReadAll(
            "SELECT * FROM telegram_dm_topic_bindings " +
                "WHERE profile_name = ? AND chat_id = ? ORDER BY updated_at DESC",
            arrayOf(profile, chatId)
        )
    }

    fun getTelegramTopicBindingBySession(sessionId: String): Map<String, Any?>? =
        topicReadOne(
            "SELECT * FROM telegram_dm_topic_bindings WHERE session_id = ?",
            arrayOf(sessionId)
        )

    fun deleteTelegramTopicBinding(
        chatId: String,
        threadId: String,
        profileName: String? = "default"
    ): Int {
        val profile = normalizeTelegramTopicProfileName(profileName)
        return try {
            db.write { conn ->
                val deleted = try {
                    conn.execUpdate(
                        "DELETE FROM telegram_dm_topic_bindings " +
                            "WHERE profile_name = ? AND chat_id = ? AND thread_id = ?",
                        arrayOf(profile, chatId, threadId)
                    )
                } catch (_: TelegramDbError) {
                    return@write 0
                }
                if (deleted == 0) return@write 0
                // Aakhri binding gayi → topic mode bhi band (usi transaction me).
                try {
                    val remaining = conn.queryOne(
                        "SELECT 1 FROM telegram_dm_topic_bindings " +
                            "WHERE profile_name = ? AND chat_id = ? LIMIT 1",
                        arrayOf(profile, chatId)
                    )
                    if (remaining == null) {
                        conn.execSql(
                            "UPDATE telegram_dm_topic_mode SET enabled = 0, updated_at = ? " +
                                "WHERE profile_name = ? AND chat_id = ?",
                            arrayOf(nowSeconds(), profile, chatId)
                        )
                    }
                } catch (_: TelegramDbError) {
                    // telegram_dm_topic_mode absent — binding prune phir bhi stands.
                }
                deleted
            }
        } catch (_: TelegramDbError) {
            0
        }
    }

    fun bindTelegramTopic(
        chatId: String,
        threadId: String,
        userId: String,
        sessionKey: String,
        sessionId: String,
        managedMode: String = "auto",
        profileName: String? = "default"
    ) {
        applyTelegramTopicMigration()
        val now = nowSeconds()
        val profile = normalizeTelegramTopicProfileName(profileName)
        db.write { conn ->
            val existing = conn.queryOne(
                "SELECT profile_name, chat_id, thread_id FROM telegram_dm_topic_bindings " +
                    "WHERE session_id = ?",
                arrayOf(sessionId)
            )
            if (existing != null) {
                val linked = Triple(
                    existing["profile_name"]?.toString() ?: "",
                    existing["chat_id"]?.toString() ?: "",
                    existing["thread_id"]?.toString() ?: ""
                )
                if (linked != Triple(profile, chatId, threadId)) {
                    throw IllegalArgumentException("session is already linked to another Telegram topic")
                }
            }
            conn.execSql(
                "INSERT INTO telegram_dm_topic_bindings (" +
                    "profile_name, chat_id, thread_id, user_id, session_key, session_id, " +
                    "managed_mode, linked_at, updated_at" +
                    ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT(profile_name, chat_id, thread_id) DO UPDATE SET " +
                    "user_id = excluded.user_id, session_key = excluded.session_key, " +
                    "session_id = excluded.session_id, managed_mode = excluded.managed_mode, " +
                    "updated_at = excluded.updated_at",
                arrayOf(profile, chatId, threadId, userId, sessionKey, sessionId, managedMode, now, now)
            )
        }
    }

    fun isTelegramSessionLinkedToTopic(sessionId: String): Boolean {
        val row = topicReadOne(
            "SELECT 1 FROM telegram_dm_topic_bindings WHERE session_id = ? LIMIT 1",
            arrayOf(sessionId)
        )
        return row != null
    }

    // -- unlinked sessions --

    fun listUnlinkedTelegramSessionsForUser(
        chatId: String,
        userId: String,
        profileName: String? = "default",
        limit: Int = 10
    ): List<TelegramSessionRow> {
        val profile = normalizeTelegramTopicProfileName(profileName)
        val rows: List<Map<String, Any?>> = try {
            db.queryAll(
                TELEGRAM_UNLINKED_SELECT_HEAD + TELEGRAM_UNLINKED_SCOPE_CLAUSES + TELEGRAM_UNLINKED_SELECT_TAIL,
                arrayOf(userId, profile, limit)
            )
        } catch (_: TelegramDbError) {
            // Bindings table absent → har session unlinked (asal fallback).
            db.queryAll(
                TELEGRAM_UNLINKED_SELECT_HEAD + TELEGRAM_UNLINKED_SELECT_TAIL,
                arrayOf(userId, limit)
            )
        }
        return rows.map { raw ->
            val rich = richRow(raw)
            TelegramSessionRow(
                id = rich["id"]?.toString() ?: "",
                source = rich["source"]?.toString() ?: "",
                userId = rich["userId"]?.toString() ?: rich["user_id"]?.toString(),
                profileName = rich["profileName"]?.toString() ?: rich["profile_name"]?.toString(),
                title = rich["title"]?.toString(),
                systemPrompt = rich["systemPrompt"]?.toString() ?: rich["system_prompt"]?.toString(),
                startedAt = (rich["startedAt"] as? Number)?.toDouble()
                    ?: (rich["started_at"] as? Number)?.toDouble() ?: 0.0,
                preview = rich["preview"]?.toString() ?: "",
                lastActive = (rich["last_active"] as? Number)?.toDouble(),
                raw = rich
            )
        }
    }
}
