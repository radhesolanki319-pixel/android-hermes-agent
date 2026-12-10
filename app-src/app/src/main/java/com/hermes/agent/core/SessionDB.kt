package com.hermes.agent.core

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteException
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.security.MessageDigest
import java.util.UUID

/**
 * Chhota saaf SessionDB — FINAL_PLAN §3c ka pakka faisla.
 *
 * Yeh schema `hermes_core/persistence/schema.py` se hu-ba-hu utaara gaya hai
 * (notes/hermes_core §2, §5): system_prompts, sessions, messages.
 * Asal production wale `hermes_state_*` ki extra tables (gateway_routing,
 * gateway_heartbeats, session_turn_leases, compression_locks aadi) NAHI li
 * gayi hain — woh multi-process gateway ki pareshaaniyan hain; is app me
 * ek hi process hoga.
 *
 * Samay (started_at aadi) asal schema ki tarah REAL hai — epoch seconds
 * Double me, taaki purane data se milaan asaan rahe.
 */

// ---------------------------------------------------------------------------
// Entities — schema.py ke CORE_SCHEMA_SQL ka Room roop
// ---------------------------------------------------------------------------

@Entity(tableName = "system_prompts")
data class SystemPromptEntity(
    /** SHA-256 hash — prompt isse dedupe hota hai (schema.py). */
    @PrimaryKey val hash: String,
    val prompt: String,
    val createdAt: Double
)

@Entity(
    tableName = "sessions",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["parentSessionId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = SystemPromptEntity::class,
            parentColumns = ["hash"],
            childColumns = ["systemPromptHash"]
        )
    ],
    indices = [
        Index(value = ["parentSessionId"]),
        Index(value = ["systemPromptHash"]),
        Index(value = ["startedAt"])
    ]
)
data class SessionEntity(
    @PrimaryKey val id: String,
    val source: String,
    val title: String? = null,
    val systemPromptHash: String? = null,
    val parentSessionId: String? = null,
    val startedAt: Double,
    val endedAt: Double? = null,
    val endReason: String? = null,
    val messageCount: Int = 0,
    val toolCallCount: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val metadataJson: String = "{}",
    /** Rewind kitni baar hua (asal `sessions.rewind_count`). */
    val rewindCount: Int = 0,
    /** Telegram/DM user id (asal `sessions.user_id`) — topic mode ke liye. */
    val userId: String? = null,
    /** Multiplex profile (asal `sessions.profile_name`) — topic mode ke liye. */
    val profileName: String? = null,
    /** Aakhri activity (asal `sessions.last_activity_at`) — topic listing ki recency. */
    val lastActivityAt: Double? = null
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["sessionId", "timestamp"], name = "idx_messages_session")]
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val role: String,
    val content: String? = null,
    val toolCallId: String? = null,
    /** Tool calls ka JSON (asal schema me TEXT column hai). */
    val toolCalls: String? = null,
    val toolName: String? = null,
    val timestamp: Double,
    val tokenCount: Int = 0,
    val reasoning: String? = null,
    val metadataJson: String = "{}",
    /**
     * Soft-delete nishan (asal `messages.active`): 1 = live history,
     * 0 = rewind se hataya gaya. Row rehti hai (undo/export ke liye),
     * par `getMessages` / khoj / fork me nahi aati.
     */
    val active: Int = 1,
    /** Display kind (asal `messages.display_kind`) — preview eligibility. */
    val displayKind: String? = null
)

// ---------------------------------------------------------------------------
// FTS5 — Kadam 4. Asal schema me fts_messages virtual table thi
// (trigram tokenizer ke saath). Room ka @Fts5 default tokenizer
// unicode61 istemal karta hai — Hinglish/English ke liye kaafi hai.
// CJK-bigram index alag table hai (messagesFtsCjk — Fts5Cjk.kt):
// unicode61 jaisi segmentation + CJK bigram Kotlin me hote hain
// (pre-tokenization), isliye C wala extension / JNI nahi chahiye.
// Sync trigger se nahi ho sakta (trigger tokenize nahi kar sakta) —
// Fts5CjkSync Kotlin code se sync karta hai (SessionManager dekho).
// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------
// FTS5 — Kadam 4. Khoj wali table (messagesFts) Room entity NAHI hai:
// Room ka KSP processor @Fts5 entity par [MissingType] error se atka
// raha (CI build #1-#4, contentEntity aur standalone dono roop aazmaye).
// Isliye table SessionDB.create ke onCreate me seedhi SQL se banti hai
// (CREATE VIRTUAL TABLE ... USING fts5) aur sync ke liye teen trigger
// lage hain. Search SessionManager me raw query se hoti hai.
// ---------------------------------------------------------------------------

/** `getUsageTotalsBySession` ki ek row — list wale jawab ke liye. */
data class SessionUsageTotalsRow(
    val sessionId: String,
    val apiCallCount: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val estimatedCostUsd: Double,
    val actualCostUsd: Double
)

// ---------------------------------------------------------------------------
// DAO — session_db.py ke saaf API ka Kotlin roop (signatures)
// ---------------------------------------------------------------------------

@Dao
interface SessionDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSystemPrompt(prompt: SystemPromptEntity)

    @Insert
    suspend fun insertSession(session: SessionEntity)

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun getSession(sessionId: String): SessionEntity?

    /**
     * §8 Hosted rooms — hidden member session ka title-conflict
     * check (asal `_ensure_hosted_member_session`: wahi title
     * `Group: <room_id>` kisi aur session ka toh nahi). Sirf naya
     * query hai — schema v1 badla nahi.
     */
    @Query("SELECT * FROM sessions WHERE title = :title LIMIT 1")
    suspend fun getSessionByTitle(title: String): SessionEntity?

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC LIMIT :limit")
    suspend fun listSessions(limit: Int = 50): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE source = :source ORDER BY startedAt DESC LIMIT :limit")
    suspend fun listSessionsBySource(source: String, limit: Int = 50): List<SessionEntity>

    /**
     * `/api/sessions` list — asal `list_sessions_rich` ka Android roop
     * (SessionsRoutes dekho): source filter, title substring khoj
     * (LIKE, `%`/`_`/`\` escape), children (parentSessionId wali
     * rows) chhupana, startedAt kram, LIMIT/OFFSET. Ek hi query —
     * Room nullable params ko `IS NULL` se sambhalta hai. Exact-title
     * milaan aur hidden-filter Kotlin me hota hai (asal bhi exact
     * milaan Python me karta hai); pinned-backfill yaha nahi —
     * pinned metadata flag hai, SQL window nahi.
     */
    @Query(
        "SELECT * FROM sessions " +
            "WHERE (:source IS NULL OR source = :source) " +
            "AND (:titlePattern IS NULL OR title LIKE :titlePattern ESCAPE '\\') " +
            "AND (:includeChildren = 1 OR parentSessionId IS NULL) " +
            "ORDER BY startedAt DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun listSessionsRich(
        source: String?,
        titlePattern: String?,
        includeChildren: Int,
        limit: Int,
        offset: Int
    ): List<SessionEntity>

    /**
     * Har session ka kul model kharcha — list wale jawab me
     * `api_call_count` / cost bharne ke liye ek hi query (N+1 se
     * bachao). Sirf woh sessions jinke usage rows hain.
     */
    @Query(
        "SELECT sessionId, " +
            "COALESCE(SUM(apiCallCount), 0) AS apiCallCount, " +
            "COALESCE(SUM(inputTokens), 0) AS inputTokens, " +
            "COALESCE(SUM(outputTokens), 0) AS outputTokens, " +
            "COALESCE(SUM(estimatedCostUsd), 0.0) AS estimatedCostUsd, " +
            "COALESCE(SUM(actualCostUsd), 0.0) AS actualCostUsd " +
            "FROM session_model_usage GROUP BY sessionId"
    )
    suspend fun getUsageTotalsBySession(): List<SessionUsageTotalsRow>

    @Insert
    suspend fun insertMessage(message: MessageEntity): Long

    /** Live history hi — rewind se hataye (active=0) rows nahi aate. */
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId AND active = 1 ORDER BY timestamp ASC, id ASC")
    suspend fun getMessages(sessionId: String): List<MessageEntity>

    /** Ek message row — active ho ya rewind se hata ho. */
    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getMessageById(id: Long): MessageEntity?

    /**
     * react_to_message: sabse taaza active role-message ki row id —
     * `offset` peeche ke user turn par le jata hai (asal
     * `latest_message_row_id`: khaali content wali rows nahi gini
     * jaati, taaki "latest message" kabhi adrishya bubble na bane).
     */
    @Query(
        "SELECT id FROM messages WHERE sessionId = :sessionId AND role = :role " +
            "AND active = 1 AND content IS NOT NULL AND TRIM(content) != '' " +
            "ORDER BY id DESC LIMIT 1 OFFSET :offset"
    )
    suspend fun latestMessageRowId(sessionId: String, role: String, offset: Int): Long?

    /** react_to_message: active message ka role (row is session me ho toh). */
    @Query("SELECT role FROM messages WHERE id = :rowId AND sessionId = :sessionId AND active = 1")
    suspend fun getMessageRole(sessionId: String, rowId: Long): String?

    /**
     * react_to_message: ek message ka metadataJson badlo — reactions
     * `display_metadata` ke andar `"reactions"` key me rehte hain
     * (SessionTimeline wahi padhta hai). Entity change nahi, isliye
     * Room version bump nahi chahiye.
     */
    @Query("UPDATE messages SET metadataJson = :metadataJson WHERE id = :rowId")
    suspend fun updateMessageMetadata(rowId: Long, metadataJson: String)

    /** Saare rows — export (`include_inactive`) aur rewind ke hisaab ke liye. */
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY timestamp ASC, id ASC")
    suspend fun getMessagesIncludingInactive(sessionId: String): List<MessageEntity>

    /** Rewind se hatane wale live rows ki ginati (target row samet). */
    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId AND id >= :fromId AND active = 1")
    suspend fun countActiveFromId(sessionId: String, fromId: Long): Int

    /** Target row se aage ke live rows soft-delete karo; hataye rows ki ginati. */
    @Query("UPDATE messages SET active = 0 WHERE sessionId = :sessionId AND id >= :fromId AND active = 1")
    suspend fun deactivateFromId(sessionId: String, fromId: Long): Int

    /** Session ke counters live history se dobara lagao (rewind ke baad). */
    @Query("UPDATE sessions SET messageCount = :messageCount, toolCallCount = :toolCallCount WHERE id = :sessionId")
    suspend fun setCounts(sessionId: String, messageCount: Int, toolCallCount: Int)

    @Query("UPDATE sessions SET rewindCount = rewindCount + 1 WHERE id = :sessionId")
    suspend fun incrementRewindCount(sessionId: String)

    @Query(
        "UPDATE sessions SET messageCount = messageCount + 1, " +
            "toolCallCount = toolCallCount + :toolIncrement WHERE id = :sessionId"
    )
    suspend fun incrementCounts(sessionId: String, toolIncrement: Int)

    @Query(
        "UPDATE sessions SET inputTokens = inputTokens + :input, outputTokens = outputTokens + :output, " +
            "cacheReadTokens = cacheReadTokens + :cacheRead, cacheWriteTokens = cacheWriteTokens + :cacheWrite, " +
            "reasoningTokens = reasoningTokens + :reasoning WHERE id = :sessionId"
    )
    suspend fun recordUsage(
        sessionId: String,
        input: Long,
        output: Long,
        cacheRead: Long,
        cacheWrite: Long,
        reasoning: Long
    )

    @Query("UPDATE sessions SET endedAt = :endedAt, endReason = :reason WHERE id = :sessionId")
    suspend fun endSession(sessionId: String, endedAt: Double, reason: String)

    // --- Kadam 4: session jeevan poora roop ---

    @Query("UPDATE sessions SET title = :title WHERE id = :sessionId")
    suspend fun updateTitle(sessionId: String, title: String?)

    /**
     * Metadata JSON badlo — title provenance (`title_source`:
     * derived/llm/user) yahi rehta hai (PARITY_LIST §1, title
     * generator). Schema badle bina provenance ka saaf rasta.
     */
    @Query("UPDATE sessions SET metadataJson = :metadataJson WHERE id = :sessionId")
    suspend fun updateMetadata(sessionId: String, metadataJson: String)

    /** Import me parent jodne ke liye (insert nahi — row pehle se hai). */
    @Query("UPDATE sessions SET parentSessionId = :parentSessionId WHERE id = :sessionId")
    suspend fun updateParentSessionId(sessionId: String, parentSessionId: String?)

    /** Session hatao — messages FK cascade se, FTS rows trigger se hatenge. */
    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: String)

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId AND active = 1")
    suspend fun countMessages(sessionId: String): Int

    // -- §2 session_model_usage + state_meta (PARITY_LIST line 95) --

    /**
     * Per-model usage delta jodo (asal `_MODEL_USAGE_UPSERT_SQL`):
     * pehli baar row banti hai, baad me counts judte hain;
     * `firstSeen` pehli insert ka rehta hai, `lastSeen` har baar
     * taaza hota hai. Cost hamesha 0.0 (app me pricing table nahi).
     */
    @Query(
        "INSERT INTO session_model_usage (" +
            "sessionId, model, billingProvider, billingBaseUrl, billingMode, " +
            "task, apiCallCount, inputTokens, outputTokens, " +
            "cacheReadTokens, cacheWriteTokens, reasoningTokens, " +
            "estimatedCostUsd, actualCostUsd, costStatus, costSource, " +
            "firstSeen, lastSeen) " +
            "VALUES (:sessionId, :model, :billingProvider, :billingBaseUrl, :billingMode, " +
            ":task, :apiCallCount, :inputTokens, :outputTokens, " +
            ":cacheReadTokens, :cacheWriteTokens, :reasoningTokens, " +
            ":estimatedCostUsd, :actualCostUsd, :costStatus, :costSource, " +
            ":now, :now) " +
            "ON CONFLICT(sessionId, model, billingProvider, billingBaseUrl, billingMode, task) " +
            "DO UPDATE SET " +
            "apiCallCount = apiCallCount + excluded.apiCallCount, " +
            "inputTokens = inputTokens + excluded.inputTokens, " +
            "outputTokens = outputTokens + excluded.outputTokens, " +
            "cacheReadTokens = cacheReadTokens + excluded.cacheReadTokens, " +
            "cacheWriteTokens = cacheWriteTokens + excluded.cacheWriteTokens, " +
            "reasoningTokens = reasoningTokens + excluded.reasoningTokens, " +
            "estimatedCostUsd = estimatedCostUsd + excluded.estimatedCostUsd, " +
            "actualCostUsd = actualCostUsd + excluded.actualCostUsd, " +
            "costStatus = COALESCE(excluded.costStatus, costStatus), " +
            "costSource = COALESCE(excluded.costSource, costSource), " +
            "lastSeen = excluded.lastSeen"
    )
    suspend fun recordModelUsage(
        sessionId: String,
        model: String,
        billingProvider: String,
        billingBaseUrl: String,
        billingMode: String,
        task: String,
        apiCallCount: Int,
        inputTokens: Long,
        outputTokens: Long,
        cacheReadTokens: Long,
        cacheWriteTokens: Long,
        reasoningTokens: Long,
        estimatedCostUsd: Double,
        actualCostUsd: Double,
        costStatus: String?,
        costSource: String?,
        now: Double
    )

    @Query("SELECT * FROM session_model_usage WHERE sessionId = :sessionId ORDER BY lastSeen DESC")
    suspend fun getModelUsageForSession(sessionId: String): List<SessionModelUsageEntity>

    @Query(
        "SELECT COALESCE(SUM(apiCallCount), 0) AS apiCallCount, " +
            "COALESCE(SUM(inputTokens), 0) AS inputTokens, " +
            "COALESCE(SUM(outputTokens), 0) AS outputTokens, " +
            "COALESCE(SUM(cacheReadTokens), 0) AS cacheReadTokens, " +
            "COALESCE(SUM(cacheWriteTokens), 0) AS cacheWriteTokens, " +
            "COALESCE(SUM(reasoningTokens), 0) AS reasoningTokens, " +
            "COALESCE(SUM(estimatedCostUsd), 0.0) AS estimatedCostUsd, " +
            "COALESCE(SUM(actualCostUsd), 0.0) AS actualCostUsd " +
            "FROM session_model_usage WHERE sessionId = :sessionId"
    )
    suspend fun getTotalModelUsageForSession(sessionId: String): ModelUsageTotals

    /** Aux tasks ka kharcha, task ke hisaab se (asal `auxiliary_usage_by_task`). */
    @Query(
        "SELECT task, " +
            "COALESCE(SUM(apiCallCount), 0) AS apiCallCount, " +
            "COALESCE(SUM(inputTokens), 0) AS inputTokens, " +
            "COALESCE(SUM(outputTokens), 0) AS outputTokens, " +
            "COALESCE(SUM(cacheReadTokens), 0) AS cacheReadTokens, " +
            "COALESCE(SUM(cacheWriteTokens), 0) AS cacheWriteTokens, " +
            "COALESCE(SUM(reasoningTokens), 0) AS reasoningTokens, " +
            "COALESCE(SUM(estimatedCostUsd), 0.0) AS estimatedCostUsd " +
            "FROM session_model_usage WHERE sessionId = :sessionId AND task != '' GROUP BY task"
    )
    suspend fun getAuxiliaryUsageByTask(sessionId: String): List<TaskUsage>

    @Query("DELETE FROM session_model_usage WHERE sessionId = :sessionId")
    suspend fun deleteModelUsageForSession(sessionId: String)

    /** state_meta padho (asal `get_state_meta`) — na ho toh null. */
    @Query("SELECT value FROM state_meta WHERE `key` = :key")
    suspend fun getStateMeta(key: String): String?

    /** state_meta likho (asal `set_state_meta`) — upsert. */
    @Query("INSERT INTO state_meta (`key`, value) VALUES (:key, :value) ON CONFLICT(`key`) DO UPDATE SET value = excluded.value")
    suspend fun putStateMeta(key: String, value: String)

    @Query("DELETE FROM state_meta WHERE `key` = :key")
    suspend fun deleteStateMeta(key: String)

    /** Prefix se state_meta rows (asal `get_state_meta_prefix`). */
    @Query("SELECT * FROM state_meta WHERE `key` LIKE :prefixEscape ESCAPE '\\' ORDER BY `key`")
    suspend fun listStateMetaByPrefix(prefixEscape: String): List<StateMetaEntity>

    // FTS5 search yaha NAHI hai — messagesFts Room entity nahi hai,
    // isliye khoj SessionManager me raw SQL se hoti hai (neeche dekho).
}

// ---------------------------------------------------------------------------
// Database
// ---------------------------------------------------------------------------

@Database(
    entities = [
        SystemPromptEntity::class, SessionEntity::class, MessageEntity::class,
        SessionModelUsageEntity::class, StateMetaEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class SessionDB : RoomDatabase() {

    abstract fun sessionDao(): SessionDao

    /**
     * CJK-bigram sync ke liye DB seam ([CjkSyncDb]) — SessionManager /
     * SessionPortability / SessionMigration share karte hain (Fts5CjkSync
     * khud Android-import-free hai, taaki kotlinc + JDBC se test ho sake).
     */
    fun cjkSyncDb(): CjkSyncDb = object : CjkSyncDb {
        private fun writable() = openHelper.writableDatabase
        override fun execSql(sql: String, args: Array<out Any?>) {
            writable().execSQL(sql, args)
        }
        override fun queryLong(sql: String, args: Array<out Any?>): Long? =
            writable().query(sql, args).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        override fun queryLongs(sql: String, args: Array<out Any?>): List<Long> =
            writable().query(sql, args).use { cursor ->
                val out = mutableListOf<Long>()
                while (cursor.moveToNext()) out.add(cursor.getLong(0))
                out
            }
        override fun queryRows(sql: String, args: Array<out Any?>): List<CjkRow> =
            writable().query(sql, args).use { cursor ->
                val idIdx = cursor.getColumnIndex("id")
                val contentIdx = cursor.getColumnIndex("content")
                val toolNameIdx = cursor.getColumnIndex("toolName")
                val toolCallsIdx = cursor.getColumnIndex("toolCalls")
                val out = mutableListOf<CjkRow>()
                while (cursor.moveToNext()) {
                    out.add(
                        CjkRow(
                            rowId = cursor.getLong(idIdx),
                            content = if (cursor.isNull(contentIdx)) null else cursor.getString(contentIdx),
                            toolName = if (cursor.isNull(toolNameIdx)) null else cursor.getString(toolNameIdx),
                            toolCalls = if (cursor.isNull(toolCallsIdx)) null else cursor.getString(toolCallsIdx),
                        )
                    )
                }
                out
            }
        override fun queryString(sql: String, args: Array<out Any?>): String? =
            writable().query(sql, args).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
    }

    /**
     * Telegram DM topic mode ke liye DB seam ([TelegramTopicDb]) —
     * [TelegramSessionStore] isse padhta/likhta hai (CjkSyncDb jaisa
     * pattern; store khud Android-import-free hai).
     */
    fun telegramTopicDb(): TelegramTopicDb = object : TelegramTopicDb {
        private fun writable() = openHelper.writableDatabase

        private fun bindArgs(args: Array<out Any?>): Array<Any?> = args.map { it }.toTypedArray()

        /**
         * Android ki SQLiteException ko [TelegramDbError] me badlo —
         * [TelegramSessionStore] absent-table / pre-v3 heal ke liye
         * SQLite ke sandesh ("no such table:" / "no such column:
         * profile_name") par nirbhar hai; bina is lapete ke woh raaste
         * asal app me kabhi nahi chalte (purani dev-DB par tables na
         * ho toh read crash hoti, khaali nahi lautti).
         */
        private fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: SQLiteException) {
            throw TelegramDbError(e.message ?: "sqlite error", e)
        }

        override fun execSql(sql: String, args: Array<out Any?>) {
            guard { writable().execSQL(sql, bindArgs(args)) }
        }

        override fun execUpdate(sql: String, args: Array<out Any?>): Int = guard {
            val db = writable()
            db.execSQL(sql, bindArgs(args))
            db.query("SELECT changes()").use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) else 0
            }
        }

        private fun rowToMap(cursor: Cursor): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            for (i in 0 until cursor.columnCount) {
                val name = cursor.getColumnName(i)
                out[name] = when {
                    cursor.isNull(i) -> null
                    cursor.getType(i) == Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                    cursor.getType(i) == Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                    cursor.getType(i) == Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                    else -> cursor.getString(i)
                }
            }
            return out
        }

        override fun queryOne(sql: String, args: Array<out Any?>): Map<String, Any?>? = guard {
            writable().query(sql, bindArgs(args)).use { cursor ->
                if (cursor.moveToFirst()) rowToMap(cursor) else null
            }
        }

        override fun queryAll(sql: String, args: Array<out Any?>): List<Map<String, Any?>> = guard {
            writable().query(sql, bindArgs(args)).use { cursor ->
                val out = mutableListOf<Map<String, Any?>>()
                while (cursor.moveToNext()) out.add(rowToMap(cursor))
                out
            }
        }

        override fun <T> write(block: (TelegramTopicDb) -> T): T {
            val db = writable()
            if (db.inTransaction()) return block(this)
            db.beginTransaction()
            return try {
                val result = block(this)
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }

        override fun tableColumns(table: String): Set<String> = guard {
            writable().query("PRAGMA table_info('$table')").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                val out = mutableSetOf<String>()
                while (cursor.moveToNext()) out.add(cursor.getString(nameIdx))
                out
            }
        }

        override fun rebuildTable(table: String, legacyName: String, ddl: String, copySql: String) {
            guard {
                val db = writable()
                db.execSQL("ALTER TABLE $table RENAME TO $legacyName")
                db.execSQL(ddl)
                db.execSQL(copySql)
                db.execSQL("DROP TABLE $legacyName")
            }
        }
    }

    /**
     * Gateway state ke liye DB seam ([GatewayStateDb]) —
     * [GatewayStateStore] isse padhta/likhta hai (telegramTopicDb
     * wala hi pattern; store khud Android-import-free hai).
     * Tables store khud `ensureSchema()` se banata hai — Room
     * schema v1 bilkul nahi chheda gaya.
     */
    fun gatewayStateDb(): GatewayStateDb = object : GatewayStateDb {
        private fun writable() = openHelper.writableDatabase

        private fun bindArgs(args: Array<out Any?>): Array<Any?> = args.map { it }.toTypedArray()

        /**
         * Android ki SQLiteException ko [GatewayDbError] me badlo —
         * [GatewayStateStore] lock-error ki pehchan ke liye SQLite
         * ke sandesh ("database is locked" aadi) par nirbhar hai;
         * bina is lapete ke woh raaste asal app me kabhi nahi chalte.
         */
        private fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: SQLiteException) {
            throw GatewayDbError(e.message ?: "sqlite error", e)
        }

        override fun execSql(sql: String, args: Array<out Any?>) {
            guard { writable().execSQL(sql, bindArgs(args)) }
        }

        override fun execUpdate(sql: String, args: Array<out Any?>): Int = guard {
            val db = writable()
            db.execSQL(sql, bindArgs(args))
            db.query("SELECT changes()").use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) else 0
            }
        }

        private fun rowToMap(cursor: Cursor): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            for (i in 0 until cursor.columnCount) {
                val name = cursor.getColumnName(i)
                out[name] = when {
                    cursor.isNull(i) -> null
                    cursor.getType(i) == Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                    cursor.getType(i) == Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                    cursor.getType(i) == Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                    else -> cursor.getString(i)
                }
            }
            return out
        }

        override fun queryOne(sql: String, args: Array<out Any?>): Map<String, Any?>? = guard {
            writable().query(sql, bindArgs(args)).use { cursor ->
                if (cursor.moveToFirst()) rowToMap(cursor) else null
            }
        }

        override fun queryAll(sql: String, args: Array<out Any?>): List<Map<String, Any?>> = guard {
            writable().query(sql, bindArgs(args)).use { cursor ->
                val out = mutableListOf<Map<String, Any?>>()
                while (cursor.moveToNext()) out.add(rowToMap(cursor))
                out
            }
        }

        override fun <T> write(block: (GatewayStateDb) -> T): T {
            val db = writable()
            if (db.inTransaction()) return block(this)
            db.beginTransaction()
            return try {
                val result = block(this)
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }
    }

    companion object {
        /** Default profile ki DB — naam wale profile ke liye [ProfileRegistry] suffix wala naam deta hai (§4). */
        const val DB_NAME = "hermes_sessions.db"

        /**
         * Is phone ke SQLite me fts5 module hai ya nahi — DB khulte
         * hi probe se pakka hota hai (callback ka installFts).
         * null = abhi jaanch nahi hui; false = khoj LIKE se hogi.
         */
        @Volatile
        var ftsAvailable: Boolean? = null

        fun create(context: Context, dbName: String = DB_NAME): SessionDB =
            Room.databaseBuilder(context.applicationContext, SessionDB::class.java, dbName)
                // v1 (2026-12-08 build) me 3 entities thi, ab 5 hain.
                // Migration na mile toh DB naye sire se bane — purani
                // test-chat ja sakti hai, par app zombie nahi hogi
                // (identity-hash mismatch par har query marti thi).
                .fallbackToDestructiveMigration()
                // WAL mode — asal Python roop (hermes_core/persistence/wal.py)
                // ki tarah; ek-process app me bhi reader/writer takraar
                // kam hoti hai.
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                // FTS sync triggers — messages ke insert/update/delete par
                // messagesFts khud saath chale (standalone FTS ka sync
                // Room khud nahi karta, isliye yeh teen trigger).
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        super.onCreate(db)
                        installFts(db)
                        // Telegram DM topic mode — v3 schema seedha (fresh DB):
                        // tables + indexes (TelegramSessionStore ke DDL constants).
                        // Purani DB par migration `applyTelegramTopicMigration`
                        // se hoti hai (explicit /topic opt-in par, asal jaisa).
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS telegram_dm_topic_mode " +
                                "(${TelegramSessionStore.TOPIC_MODE_DDL})"
                        )
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS telegram_dm_topic_bindings " +
                                "(${TelegramSessionStore.TOPIC_BINDINGS_DDL})"
                        )
                        db.execSQL(
                            "CREATE UNIQUE INDEX IF NOT EXISTS idx_telegram_dm_topic_bindings_session " +
                                "ON telegram_dm_topic_bindings(session_id)"
                        )
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS idx_telegram_dm_topic_bindings_user " +
                                "ON telegram_dm_topic_bindings(profile_name, user_id, chat_id)"
                        )
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        // Purani DB (FTS banne se pehle wali ya fts5
                        // bina wale phone par bani) par bhi koshish —
                        // IF NOT EXISTS hai, isliye har open par sasta.
                        installFts(db)
                    }

                    /**
                     * FTS5 khoj wala hissa — OPTIONAL hai. Kuch phone
                     * (OriginOS jaise OEM SQLite) me fts5 module hi
                     * nahi hota: waha CREATE VIRTUAL TABLE
                     * "no such module: fts5" deta hai. Us haalat me
                     * FTS table/triggers/CJK index chhod do —
                     * sessions/messages/history sab aam tables se
                     * chalte hain aur khoj LIKE se hoti hai
                     * (SessionManager). FTS ki galti DB khulna ya
                     * message bhejna kabhi nahi rokegi.
                     */
                    private fun installFts(db: SupportSQLiteDatabase) {
                        try {
                            // Khoj wali FTS5 table — Room entity nahi, seedhi SQL.
                            db.execSQL(
                                "CREATE VIRTUAL TABLE IF NOT EXISTS messagesFts USING fts5(content)"
                            )
                            db.execSQL(
                                "CREATE TRIGGER IF NOT EXISTS messages_fts_ai " +
                                    "AFTER INSERT ON messages BEGIN " +
                                    "INSERT INTO messagesFts(rowid, content) VALUES (new.id, new.content); END"
                            )
                            db.execSQL(
                                "CREATE TRIGGER IF NOT EXISTS messages_fts_ad " +
                                    "AFTER DELETE ON messages BEGIN " +
                                    "DELETE FROM messagesFts WHERE rowid = old.id; END"
                            )
                            db.execSQL(
                                "CREATE TRIGGER IF NOT EXISTS messages_fts_au " +
                                    "AFTER UPDATE ON messages BEGIN " +
                                    "UPDATE messagesFts SET content = new.content WHERE rowid = old.id; END"
                            )
                            // CJK-bigram index — Fts5Cjk (pre-tokenization, JNI nahi):
                            // view + table yahi bante hain; live sync Kotlin code se
                            // hai (Fts5CjkSync — trigger tokenize nahi kar sakta).
                            // Khaali DB par index turant serve hota hai; bhari DB
                            // par ensureSchema markers lagakar backfill karta hai.
                            db.execSQL(Fts5Cjk.VIEW_SQL)
                            db.execSQL(Fts5Cjk.TABLE_SQL)
                            ftsAvailable = true
                        } catch (e: Exception) {
                            // fts5 module nahi hai — bina FTS ke chalao.
                            ftsAvailable = false
                        }
                    }
                })
                .build()

        // NOTE — schema version abhi bhi 1 hai, FTS entity ke saath:
        // v1 wala DB abhi kisi phone par bana hi nahi (koi APK release
        // nahi hua, CI build bhi nahi), isliye v1 schema me hi FTS
        // jodna surakshit hai. Pehli release ke BAAD se schema badlav
        // par Migration likhna zaroori hoga — kabhi destructive nahi.

        /** session_db.py ke _hash_system_prompt ka hu-ba-hu roop (SHA-256, trim ke baad). */
        fun hashSystemPrompt(prompt: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(prompt.trim().encodeToByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun newSessionId(): String = UUID.randomUUID().toString()
    }
}
