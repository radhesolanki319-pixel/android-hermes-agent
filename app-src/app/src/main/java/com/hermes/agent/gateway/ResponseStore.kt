package com.hermes.agent.gateway

import android.database.sqlite.SQLiteDatabase
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Responses API ki store — PARITY_LIST §8 (`/v1/responses`).
 *
 * Asal roop: `gateway/platforms/api_server.py` ka `ResponseStore` —
 * SQLite-backed LRU store, har response ke saath uski poori
 * conversation history (taaki `previous_response_id` chaining
 * chale), restart ke paar tikti hai; in-memory fallback bhi hai.
 * Yaha wahi do tables, wahi LRU niyam (MAX_STORED_RESPONSES = 100),
 * wahi conversation mapping — sirf Room nahi, seedha
 * `android.database.sqlite` (Room ka schema v1 bandha hua hai;
 * out-of-band tables ki purani parampara ke mutabik).
 *
 * Ek stored entry ka roop (asal `put` wala dict, JSON string ke
 * roop me):
 * ```
 * {"response": <envelope>, "conversation_history": [...],
 *  "instructions": "..." | null, "session_id": "..."}
 * ```
 * `response` wahi envelope hai jo GET /v1/responses/{id} deta hai.
 *
 * Thread-safety: saare DB kaam ek lock ke andar (asal Python me
 * GIL + ek hi connection yahi karta tha). File app-private
 * folder me banti hai (MODE_PRIVATE = owner-only, asal ke
 * 0o600 ke barabar); WAL best-effort hai (asal ka
 * `apply_wal_with_fallback` jaisa — na lage toh bhi store
 * chalta hai).
 */
class ResponseStore private constructor(
    private val db: SQLiteDatabase,
    private val maxSize: Int = MAX_STORED_RESPONSES
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    init {
        // WAL best-effort — asal ki tarah, fail ho toh bhi chalo.
        runCatching { db.execSQL("PRAGMA journal_mode=WAL") }
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS responses (" +
                "response_id TEXT PRIMARY KEY, data TEXT NOT NULL, accessed_at REAL NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS conversations (" +
                "name TEXT PRIMARY KEY, response_id TEXT NOT NULL)"
        )
    }

    companion object {
        /** Asal `MAX_STORED_RESPONSES` — 100 stored responses. */
        const val MAX_STORED_RESPONSES = 100

        /**
         * File-backed store — asal ka `response_store.db` (profile
         * home me, jaise `response_store.db` Hermes home me hota
         * tha). `dbFile` ka parent folder pehle se bana hona chahiye.
         */
        fun fileBacked(dbFile: File, maxSize: Int = MAX_STORED_RESPONSES): ResponseStore {
            val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            return ResponseStore(db, maxSize)
        }

        /** In-memory store — asal ka `:memory:` fallback (restart ke paar nahi tikta). */
        fun inMemory(maxSize: Int = MAX_STORED_RESPONSES): ResponseStore {
            val db = SQLiteDatabase.create(null)
            return ResponseStore(db, maxSize)
        }
    }

    /**
     * Stored response padho (LRU ke liye access time taaza hota
     * hai). Kharab JSON mile toh entry nikaal kar null (asal ka
     * corrupted-eviction vyavhaar).
     */
    fun get(responseId: String): StoredResponse? {
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT data FROM responses WHERE response_id = ?",
                arrayOf(responseId)
            )
            cursor.use {
                if (!it.moveToFirst()) return null
                val raw = it.getString(0)
                db.execSQL(
                    "UPDATE responses SET accessed_at = ? WHERE response_id = ?",
                    arrayOf(System.currentTimeMillis() / 1000.0, responseId)
                )
                return try {
                    json.decodeFromString<StoredResponse>(raw)
                } catch (e: Exception) {
                    // Kharab JSON — entry nikaalo, jaise asal karta hai.
                    db.delete("responses", "response_id = ?", arrayOf(responseId))
                    null
                }
            }
        }
    }

    /**
     * Response store karo; capacity se zyada ho toh sabse purani
     * (accessed_at ke hisaab se) nikaal do — unki conversation
     * mapping bhi saath jati hai (asal `put` ka LRU).
     */
    fun put(responseId: String, data: StoredResponse) {
        synchronized(lock) {
            val raw = json.encodeToString(data)
            db.execSQL(
                "INSERT OR REPLACE INTO responses (response_id, data, accessed_at) VALUES (?, ?, ?)",
                arrayOf(responseId, raw, System.currentTimeMillis() / 1000.0)
            )
            val count = db.compileStatement("SELECT COUNT(*) FROM responses").simpleQueryForLong()
            if (count > maxSize) {
                val evict = mutableListOf<String>()
                val cursor = db.rawQuery(
                    "SELECT response_id FROM responses ORDER BY accessed_at ASC LIMIT ?",
                    arrayOf((count - maxSize).toString())
                )
                cursor.use {
                    while (it.moveToNext()) evict.add(it.getString(0))
                }
                if (evict.isNotEmpty()) {
                    val placeholders = evict.joinToString(",") { "?" }
                    db.execSQL(
                        "DELETE FROM conversations WHERE response_id IN ($placeholders)",
                        evict.toTypedArray()
                    )
                    db.execSQL(
                        "DELETE FROM responses WHERE response_id IN ($placeholders)",
                        evict.toTypedArray()
                    )
                }
            }
        }
    }

    /**
     * Response hatao (conversation mapping bhi). Mila aur hata toh
     * true (asal `delete` ka return).
     */
    fun delete(responseId: String): Boolean {
        synchronized(lock) {
            db.delete("conversations", "response_id = ?", arrayOf(responseId))
            val rows = db.delete("responses", "response_id = ?", arrayOf(responseId))
            return rows > 0
        }
    }

    /** Conversation naam ki taaza response_id (na ho toh null). */
    fun getConversation(name: String): String? {
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT response_id FROM conversations WHERE name = ?",
                arrayOf(name)
            )
            cursor.use {
                if (!it.moveToFirst()) return null
                return it.getString(0)
            }
        }
    }

    /** Conversation naam ko taaza response_id se jodo. */
    fun setConversation(name: String, responseId: String) {
        synchronized(lock) {
            db.execSQL(
                "INSERT OR REPLACE INTO conversations (name, response_id) VALUES (?, ?)",
                arrayOf(name, responseId)
            )
        }
    }

    /** Kitni responses stored hain (asal `__len__`). */
    fun size(): Int {
        synchronized(lock) {
            return db.compileStatement("SELECT COUNT(*) FROM responses").simpleQueryForLong().toInt()
        }
    }

    fun close() {
        synchronized(lock) {
            runCatching { db.close() }
        }
    }
}

/**
 * Ek stored response entry — asal `ResponseStore.put` wala dict.
 * `response` wahi envelope hai jo GET deta hai;
 * `conversationHistory` agle chain ke liye poori transcript hai.
 */
@kotlinx.serialization.Serializable
data class StoredResponse(
    val response: JsonObject,
    @kotlinx.serialization.SerialName("conversation_history")
    val conversationHistory: List<JsonObject> = emptyList(),
    val instructions: String? = null,
    @kotlinx.serialization.SerialName("session_id")
    val sessionId: String
)
