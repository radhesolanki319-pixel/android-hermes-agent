package com.hermes.agent.core

import android.content.Context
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

    // TODO Kadam 4: FTS5 search — asal schema me fts_messages virtual table
    // trigram tokenizer ke saath hai. Room me @Fts5 entity + migration se
    // aayega; tab tak search ka kaam getMessages par chalega.
}

// ---------------------------------------------------------------------------
// Database
// ---------------------------------------------------------------------------

@Database(
    entities = [SystemPromptEntity::class, SessionEntity::class, MessageEntity::class],
    version = 1,
    exportSchema = false
)
abstract class SessionDB : RoomDatabase() {

    abstract fun sessionDao(): SessionDao

    companion object {
        private const val DB_NAME = "hermes_sessions.db"

        fun create(context: Context): SessionDB =
            Room.databaseBuilder(context.applicationContext, SessionDB::class.java, DB_NAME)
                // TODO Kadam 4: WAL mode asal Python roop me tha
                // (hermes_core/persistence/wal.py) — Room ka journal mode
                // yaha pakka karke test ke saath jodna hai.
                .build()

        /** session_db.py ke _hash_system_prompt ka hu-ba-hu roop (SHA-256, trim ke baad). */
        fun hashSystemPrompt(prompt: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(prompt.trim().encodeToByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun newSessionId(): String = UUID.randomUUID().toString()
    }
}
