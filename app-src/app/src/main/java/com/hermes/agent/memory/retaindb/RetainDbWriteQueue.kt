package com.hermes.agent.memory.retaindb

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import java.io.File
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue

/**
 * RetainDB ki durable write-behind queue — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/retaindb/__init__.py` ka
 * `_WriteQueue` — SQLite-backed async queue jo crash se
 * bhi bachti hai: har turn pehle apni alag SQLite file
 * (`retaindb_queue.db`, hermes home me) ki `pending` table
 * me likhta hai, phir ek background writer use
 * `ingest_session` se cloud bhej kar row mita deta hai.
 * Shuruaat par pichhle crash ki bachi 200 tak pending rows
 * dobara queue me aati hain (ORDER BY id ASC, LIMIT 200).
 * Bhejna nakam ho toh row rehti hai, `last_error` me wajah
 * likhti hai aur writer 2s ruk kar aage badhta hai — asal
 * me bhi woh row usi run me dobara nahi uthti, agle start
 * ke replay se hi retry hoti hai.
 *
 * Android farak (jaan-bujh kar): Python ke per-thread
 * connections ki jagah ek hi [SQLiteDatabase] hai aur
 * saare DB kaam ek lock ke andar hote hain (Android ka
 * SQLiteDatabase waise bhi andar se serialize karta hai;
 * lock usi vyavhaar ko saaf rakhta hai). Writer thread
 * asal `spawn_context_thread` ki jagah ek saada daemon
 * thread hai ("retaindb-writer") — profile scope yaha
 * app-single hai. Room schema se iska koi lena-dena nahi:
 * yeh apni alag file hai, asal ki tarah.
 */
class RetainDbWriteQueue(
    private val client: RetainDbClient,
    dbFile: File
) {

    /** Ek pending item — row id ke saath (asal queue tuple ki shakal). */
    private class PendingItem(
        val rowId: Long,
        val userId: String,
        val sessionId: String,
        val messagesJson: String
    )

    private val lock = Any()

    private val queue = LinkedBlockingQueue<PendingItem>()

    @Volatile
    private var shutdownFlag: Boolean = false

    private val db: SQLiteDatabase

    private val writerThread: Thread

    init {
        dbFile.parentFile?.mkdirs()
        db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        synchronized(lock) {
            db.execSQL(CREATE_TABLE_SQL)
        }
        writerThread = Thread({ writerLoop() }, WRITER_THREAD_NAME)
        writerThread.isDaemon = true
        writerThread.start()
        // Pichhle crash ki bachi rows dobara queue me (asal replay).
        val replay = ArrayList<PendingItem>()
        synchronized(lock) {
            db.rawQuery(REPLAY_SQL, null).use { cursor ->
                while (cursor.moveToNext()) {
                    replay.add(
                        PendingItem(
                            rowId = cursor.getLong(0),
                            userId = cursor.getString(1) ?: "",
                            sessionId = cursor.getString(2) ?: "",
                            messagesJson = cursor.getString(3) ?: "[]"
                        )
                    )
                }
            }
        }
        for (item in replay) {
            queue.put(item)
        }
    }

    /**
     * Turn ko durable queue me daalo: pehle DB row (crash-safe),
     * phir memory queue. Band ho chuki queue par chup-chaap
     * wapas (asal niyam).
     */
    fun enqueue(userId: String, sessionId: String, messages: JsonArray) {
        val messagesJson = messages.toString()
        val rowId: Long
        synchronized(lock) {
            if (shutdownFlag) return
            val values = ContentValues()
            values.put("user_id", userId)
            values.put("session_id", sessionId)
            values.put("messages_json", messagesJson)
            values.put("created_at", Instant.now().toString())
            rowId = db.insert(TABLE_PENDING, null, values)
        }
        queue.put(PendingItem(rowId, userId, sessionId, messagesJson))
    }

    /** Writer loop — sentinel aane tak ek-ek row flush karo. */
    private fun writerLoop() {
        while (true) {
            val item = try {
                queue.take()
            } catch (e: InterruptedException) {
                return
            }
            if (item.rowId == POISON_ROW_ID) {
                return
            }
            try {
                flushRow(item)
            } catch (e: Exception) {
                Log.e(TAG, "RetainDB writer error: ${e.message}")
            }
        }
    }

    /** Ek row bhejo: safal → DELETE, nakam → last_error + 2s ki neend. */
    private fun flushRow(item: PendingItem) {
        try {
            val messages = Json.parseToJsonElement(item.messagesJson) as? JsonArray
                ?: JsonArray(emptyList())
            client.ingestSession(item.userId, item.sessionId, messages)
            synchronized(lock) {
                db.delete(TABLE_PENDING, "id = ?", arrayOf(item.rowId.toString()))
            }
        } catch (e: Exception) {
            Log.w(TAG, "RetainDB ingest failed (will retry): ${e.message}")
            try {
                synchronized(lock) {
                    db.execSQL(
                        "UPDATE pending SET last_error = ? WHERE id = ?",
                        arrayOf<Any>(e.message ?: e.toString(), item.rowId)
                    )
                }
            } catch (ignored: Exception) {
                // last_error likhna bhi nakam — row waise bhi pending rahegi.
            }
            try {
                Thread.sleep(RETRY_SLEEP_MS)
            } catch (ignored: InterruptedException) {
                // shutdown beech me aaya — neend yahi khatm.
            }
        }
    }

    /**
     * Saaf band: sentinel daalo, writer ka 10s tak intezaar,
     * phir (writer ruk gaya ho toh) DB band. Do baar bulane
     * par dusri baar no-op (asal niyam).
     */
    fun shutdown() {
        synchronized(lock) {
            if (shutdownFlag) return
            shutdownFlag = true
        }
        queue.put(PendingItem(POISON_ROW_ID, "", "", ""))
        try {
            writerThread.join(SHUTDOWN_JOIN_MS)
        } catch (ignored: InterruptedException) {
            // intezaar kata — neeche ki jaanch hi faisla karegi.
        }
        if (!writerThread.isAlive) {
            synchronized(lock) {
                try {
                    db.close()
                } catch (ignored: Exception) {
                    // band karna nakam — process waise bhi ja raha hai.
                }
            }
        }
    }

    companion object {
        private const val TAG = "RetainDbWriteQueue"

        private const val TABLE_PENDING = "pending"

        private const val WRITER_THREAD_NAME = "retaindb-writer"

        /** Sentinel ki pehchan — asal _ASYNC_SHUTDOWN object ka roop. */
        private const val POISON_ROW_ID: Long = -1L

        /** Asal flush-fail ke baad ki 2s neend aur shutdown join 10s. */
        private const val RETRY_SLEEP_MS: Long = 2000
        private const val SHUTDOWN_JOIN_MS: Long = 10000

        /** Asal CREATE TABLE — hu-ba-hu wahi schema. */
        private const val CREATE_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS pending (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "user_id TEXT, session_id TEXT, messages_json TEXT, created_at TEXT, last_error TEXT)"

        /** Asal replay query — hu-ba-hu (200 ki hadd, purani pehle). */
        private const val REPLAY_SQL =
            "SELECT id, user_id, session_id, messages_json FROM pending ORDER BY id ASC LIMIT 200"
    }
}
