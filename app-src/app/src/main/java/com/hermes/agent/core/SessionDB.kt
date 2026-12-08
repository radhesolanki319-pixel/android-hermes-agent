package com.hermes.agent.core

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Fts5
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
    val metadataJson: String = "{}"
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
    indices = [Index(value = ["sessionId", "timestamp"])]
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
    val metadataJson: String = "{}"
)

// ---------------------------------------------------------------------------
// FTS5 — Kadam 4. Asal schema me fts_messages virtual table thi
// (trigram tokenizer ke saath). Room ka @Fts5 default tokenizer
// unicode61 istemal karta hai — Hinglish/English ke liye kaafi hai
// (FINAL_PLAN §7: C wala CJK extension nahi chahiye). Trigram se
// farak: chhote tukdo (substring) ki search kamzor hogi; poore
// shabdo ki search waisi hi rahegi.
// ---------------------------------------------------------------------------

/**
 * Messages ka FTS5 index — `messages` table ke saath sync triggers se
 * juda hai (neeche SessionDB.create me lage hain).
 *
 * NOTE (build fix, 2026-12-08): pehle yaha `@Fts5(contentEntity = ...)`
 * tha — Room KSP use process hi nahi kar paya ([MissingType] error,
 * CI build #1/#2 dono wahi atke). Isliye standalone FTS table hai aur
 * sync ka kaam teen triggers karte hain — asar hu-ba-hu waisa hi hai:
 * message bane/badle/mite toh index khud saath chalta hai.
 */
@Fts5
@Entity(tableName = "messagesFts")
data class MessageFts(
    // Room ka pakka niyam: FTS table ka rowid sirf Int hota hai
    // (Long rakhne par KSP [MissingType] deta hai — build #3 se seekha).
    @PrimaryKey @ColumnInfo(name = "rowid") val rowid: Int,
    @ColumnInfo(name = "content") val content: String?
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

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC LIMIT :limit")
    suspend fun listSessions(limit: Int = 50): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE source = :source ORDER BY startedAt DESC LIMIT :limit")
    suspend fun listSessionsBySource(source: String, limit: Int = 50): List<SessionEntity>

    @Insert
    suspend fun insertMessage(message: MessageEntity): Long

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY timestamp ASC, id ASC")
    suspend fun getMessages(sessionId: String): List<MessageEntity>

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

    /** Session hatao — messages FK cascade se, FTS rows trigger se hatenge. */
    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: String)

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId")
    suspend fun countMessages(sessionId: String): Int

    /**
     * FTS5 search — saare sessions me. Query FTS5 MATCH andaaz me
     * honi chahiye (jaise "budget OR kharcha" ya "\"exact phrase\"").
     * rank se kram — sabse relevant pehle.
     */
    @Query(
        "SELECT messages.* FROM messages JOIN messagesFts " +
            "ON messages.id = messagesFts.rowid " +
            "WHERE messagesFts MATCH :query ORDER BY rank LIMIT :limit"
    )
    suspend fun searchMessages(query: String, limit: Int = 20): List<MessageEntity>

    /** Ek session ke andar FTS5 search. */
    @Query(
        "SELECT messages.* FROM messages JOIN messagesFts " +
            "ON messages.id = messagesFts.rowid " +
            "WHERE messages.sessionId = :sessionId AND messagesFts MATCH :query " +
            "ORDER BY rank LIMIT :limit"
    )
    suspend fun searchMessagesInSession(sessionId: String, query: String, limit: Int = 20): List<MessageEntity>
}

// ---------------------------------------------------------------------------
// Database
// ---------------------------------------------------------------------------

@Database(
    entities = [SystemPromptEntity::class, SessionEntity::class, MessageEntity::class, MessageFts::class],
    version = 1,
    exportSchema = false
)
abstract class SessionDB : RoomDatabase() {

    abstract fun sessionDao(): SessionDao

    companion object {
        private const val DB_NAME = "hermes_sessions.db"

        fun create(context: Context): SessionDB =
            Room.databaseBuilder(context.applicationContext, SessionDB::class.java, DB_NAME)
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
