package com.hermes.agent.cron

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/**
 * Cron delivery queue — PARITY_LIST §10.
 *
 * Asal roop: `cron/delivery_queue.py` — profile-local durable handoff.
 * Gateway ke bahar chalne wala cron worker (restart-safe external
 * worker) live gateway adapters own nahi kar sakta, isliye final send
 * yaha queue hota hai; gateway har row ko zyada se zyada ek baar claim
 * karta hai. Claim ke baad gateway mar jaye toh outcome `unknown`
 * mark hota hai aur kabhi retry nahi hota — khoi delivery, duplicate
 * send se behtar hai.
 *
 * Android roop: is app me tick in-process chalta hai, isliye queue
 * aam taur par bypass hoti hai (live lane seedha chalta hai). Queue
 * tab kaam aati hai jab delivery kisi dusre hisse ko saunpi jaye
 * (gateway tick drain, ya bot-chat deferred marker) — [CronDeliveryQueue]
 * ka `drain` wahi karta hai. Store [DeliveryQueueStore] seam par hai:
 * asal store SQLite hai ([SqliteDeliveryQueueStore]), jaanch ke liye
 * [InMemoryDeliveryQueueStore].
 *
 * Terminal rows ki payload prune hoti hai (sirf outcome metadata
 * rehta hai) aur zyada se zyada 1000 terminal rows rakhi jati hain —
 * baaki tombstones me jati hain (asal `_prune_terminal_unlocked`).
 */
enum class DeliveryQueueStatus(val value: String) {
    PENDING("pending"),
    DELIVERING("delivering"),
    DELIVERED("delivered"),
    FAILED("failed"),
    UNKNOWN("unknown"),
    SUPPRESSED("suppressed");

    companion object {
        fun fromValue(value: String): DeliveryQueueStatus =
            entries.firstOrNull { it.value == value } ?: PENDING
    }
}

/** Queue ki ek row — asal `deliveries` table. */
data class DeliveryQueueRow(
    val executionId: String,
    val jobJson: String,
    val content: String,
    val forFailure: Boolean,
    val status: DeliveryQueueStatus,
    val ownerProcessId: String? = null,
    val ownerPid: Int? = null,
    val ownerStartedAtMs: Long? = null,
    val createdAt: String,
    val finishedAt: String? = null,
    val error: String? = null
)

/** Queue store seam — SQLite asal hai, memory jaanch ke liye. */
interface DeliveryQueueStore {
    fun enqueue(executionId: String, jobJson: String, content: String, forFailure: Boolean, createdAt: String): DeliveryQueueRow
    fun getStatus(executionId: String): DeliveryQueueRow?
    fun claimNext(processId: String, pid: Int, startedAtMs: Long): DeliveryQueueRow?
    fun finish(executionId: String, status: DeliveryQueueStatus, finishedAt: String, error: String?, processId: String, pid: Int): Boolean
    fun markUnknown(executionId: String, finishedAt: String, error: String): Boolean
    fun listDelivering(): List<DeliveryQueueRow>
    fun pruneTerminal(maxTerminal: Int)
}

/** In-memory store — fixture jaanch ke liye (thread-safe). */
class InMemoryDeliveryQueueStore : DeliveryQueueStore {
    private val lock = Any()
    private val rows = LinkedHashMap<String, DeliveryQueueRow>()
    private val tombstones = LinkedHashMap<String, Pair<String, String>>()

    override fun enqueue(
        executionId: String, jobJson: String, content: String, forFailure: Boolean, createdAt: String
    ): DeliveryQueueRow = synchronized(lock) {
        tombstones[executionId]?.let { (status, finishedAt) ->
            return DeliveryQueueRow(
                executionId = executionId, jobJson = "{}", content = "",
                forFailure = forFailure, status = DeliveryQueueStatus.fromValue(status),
                createdAt = createdAt, finishedAt = finishedAt
            )
        }
        val existing = rows[executionId]
        if (existing != null) return existing
        val row = DeliveryQueueRow(
            executionId = executionId, jobJson = jobJson, content = content,
            forFailure = forFailure, status = DeliveryQueueStatus.PENDING, createdAt = createdAt
        )
        rows[executionId] = row
        return row
    }

    override fun getStatus(executionId: String): DeliveryQueueRow? = synchronized(lock) {
        rows[executionId] ?: tombstones[executionId]?.let { (status, finishedAt) ->
            DeliveryQueueRow(
                executionId = executionId, jobJson = "{}", content = "",
                forFailure = false, status = DeliveryQueueStatus.fromValue(status),
                createdAt = "", finishedAt = finishedAt
            )
        }
    }

    override fun claimNext(processId: String, pid: Int, startedAtMs: Long): DeliveryQueueRow? = synchronized(lock) {
        val pending = rows.values.firstOrNull { it.status == DeliveryQueueStatus.PENDING } ?: return null
        val claimed = pending.copy(
            status = DeliveryQueueStatus.DELIVERING,
            ownerProcessId = processId, ownerPid = pid, ownerStartedAtMs = startedAtMs
        )
        rows[pending.executionId] = claimed
        return claimed
    }

    override fun finish(
        executionId: String, status: DeliveryQueueStatus, finishedAt: String, error: String?,
        processId: String, pid: Int
    ): Boolean = synchronized(lock) {
        val row = rows[executionId] ?: return false
        if (row.status != DeliveryQueueStatus.DELIVERING) return false
        if (row.ownerProcessId != processId || row.ownerPid != pid) return false
        val done = row.copy(status = status, finishedAt = finishedAt, error = error)
        rows[executionId] = done
        pruneTerminalLocked(MAX_TERMINAL_DELIVERIES)
        return true
    }

    override fun markUnknown(executionId: String, finishedAt: String, error: String): Boolean = synchronized(lock) {
        val row = rows[executionId] ?: return false
        if (row.status != DeliveryQueueStatus.DELIVERING) return false
        rows[executionId] = row.copy(
            status = DeliveryQueueStatus.UNKNOWN, finishedAt = finishedAt, error = error
        )
        pruneTerminalLocked(MAX_TERMINAL_DELIVERIES)
        return true
    }

    override fun listDelivering(): List<DeliveryQueueRow> = synchronized(lock) {
        rows.values.filter { it.status == DeliveryQueueStatus.DELIVERING }
    }

    override fun pruneTerminal(maxTerminal: Int) = synchronized(lock) {
        pruneTerminalLocked(maxTerminal)
    }

    private fun pruneTerminalLocked(maxTerminal: Int) {
        val terminal = rows.values.filter { it.status in TERMINAL_STATUSES }
            .sortedWith(compareBy({ it.finishedAt }, { it.createdAt }, { it.executionId }))
        val excess = terminal.size - maxTerminal
        if (excess <= 0) return
        for (row in terminal.take(excess)) {
            tombstones[row.executionId] = row.status.value to (row.finishedAt ?: "")
            rows.remove(row.executionId)
        }
    }

    companion object {
        val TERMINAL_STATUSES: Set<DeliveryQueueStatus> = setOf(
            DeliveryQueueStatus.DELIVERED, DeliveryQueueStatus.FAILED,
            DeliveryQueueStatus.UNKNOWN, DeliveryQueueStatus.SUPPRESSED
        )
        const val MAX_TERMINAL_DELIVERIES: Int = 1000
    }
}

/** SQLite store — asal `deliveries.db` (0600, WAL nahi — asal `synchronous_full`). */
class SqliteDeliveryQueueStore(context: Context, dbFile: File? = null) : DeliveryQueueStore {
    private val helper = DeliveryQueueDbHelper(context, dbFile)
    private val lock = Any()

    override fun enqueue(
        executionId: String, jobJson: String, content: String, forFailure: Boolean, createdAt: String
    ): DeliveryQueueRow = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val tombstone = db.rawQuery(
                "SELECT terminal_status, finished_at FROM delivery_tombstones WHERE execution_id=?",
                arrayOf(executionId)
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) to cursor.getString(1) else null
            }
            if (tombstone != null) {
                db.setTransactionSuccessful()
                return DeliveryQueueRow(
                    executionId = executionId, jobJson = "{}", content = "",
                    forFailure = forFailure, status = DeliveryQueueStatus.fromValue(tombstone.first),
                    createdAt = createdAt, finishedAt = tombstone.second
                )
            }
            val values = ContentValues().apply {
                put("execution_id", executionId)
                put("job_json", jobJson)
                put("content", content)
                put("for_failure", if (forFailure) 1 else 0)
                put("status", DeliveryQueueStatus.PENDING.value)
                put("created_at", createdAt)
            }
            db.insertWithOnConflict("deliveries", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            val row = readRow(db, executionId)!!
            db.setTransactionSuccessful()
            return row
        } finally {
            db.endTransaction()
        }
    }

    override fun getStatus(executionId: String): DeliveryQueueRow? = synchronized(lock) {
        val db = helper.readableDatabase
        readRow(db, executionId) ?: db.rawQuery(
            "SELECT execution_id, terminal_status, finished_at FROM delivery_tombstones WHERE execution_id=?",
            arrayOf(executionId)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            DeliveryQueueRow(
                executionId = cursor.getString(0), jobJson = "{}", content = "",
                forFailure = false, status = DeliveryQueueStatus.fromValue(cursor.getString(1)),
                createdAt = "", finishedAt = cursor.getString(2)
            )
        }
    }

    override fun claimNext(processId: String, pid: Int, startedAtMs: Long): DeliveryQueueRow? = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val id = db.rawQuery(
                "SELECT execution_id FROM deliveries WHERE status='pending' " +
                    "ORDER BY created_at, execution_id LIMIT 1",
                null
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: run {
                db.setTransactionSuccessful()
                return null
            }
            val values = ContentValues().apply {
                put("status", DeliveryQueueStatus.DELIVERING.value)
                put("owner_process_id", processId)
                put("owner_pid", pid)
                put("owner_started_at", startedAtMs)
            }
            val changed = db.update(
                "deliveries", values,
                "execution_id=? AND status='pending'", arrayOf(id)
            )
            if (changed != 1) {
                db.setTransactionSuccessful()
                return null
            }
            val row = readRow(db, id)
            db.setTransactionSuccessful()
            return row
        } finally {
            db.endTransaction()
        }
    }

    override fun finish(
        executionId: String, status: DeliveryQueueStatus, finishedAt: String, error: String?,
        processId: String, pid: Int
    ): Boolean = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("status", status.value)
                put("finished_at", finishedAt)
                put("error", error)
            }
            val changed = db.update(
                "deliveries", values,
                "execution_id=? AND status='delivering' AND owner_process_id=? AND owner_pid=?",
                arrayOf(executionId, processId, pid.toString())
            )
            pruneTerminalLocked(db, MAX_TERMINAL_DELIVERIES)
            db.setTransactionSuccessful()
            return changed == 1
        } finally {
            db.endTransaction()
        }
    }

    override fun markUnknown(executionId: String, finishedAt: String, error: String): Boolean = synchronized(lock) {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("status", DeliveryQueueStatus.UNKNOWN.value)
            put("finished_at", finishedAt)
            put("error", error)
        }
        val changed = db.update(
            "deliveries", values,
            "execution_id=? AND status='delivering'", arrayOf(executionId)
        )
        if (changed == 1) {
            db.beginTransaction()
            try {
                pruneTerminalLocked(db, MAX_TERMINAL_DELIVERIES)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return changed == 1
    }

    override fun listDelivering(): List<DeliveryQueueRow> = synchronized(lock) {
        val db = helper.readableDatabase
        db.rawQuery("SELECT * FROM deliveries WHERE status='delivering'", null).use { cursor ->
            val out = mutableListOf<DeliveryQueueRow>()
            while (cursor.moveToNext()) out.add(rowFromCursor(cursor))
            return out
        }
    }

    override fun pruneTerminal(maxTerminal: Int) = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            pruneTerminalLocked(db, maxTerminal)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun readRow(db: SQLiteDatabase, executionId: String): DeliveryQueueRow? {
        return db.rawQuery(
            "SELECT * FROM deliveries WHERE execution_id=?", arrayOf(executionId)
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else rowFromCursor(cursor)
        }
    }

    private fun rowFromCursor(cursor: android.database.Cursor): DeliveryQueueRow {
        fun str(name: String): String? {
            val idx = cursor.getColumnIndex(name)
            return if (idx < 0 || cursor.isNull(idx)) null else cursor.getString(idx)
        }
        fun int(name: String): Int? {
            val idx = cursor.getColumnIndex(name)
            return if (idx < 0 || cursor.isNull(idx)) null else cursor.getInt(idx)
        }
        fun long(name: String): Long? {
            val idx = cursor.getColumnIndex(name)
            return if (idx < 0 || cursor.isNull(idx)) null else cursor.getLong(idx)
        }
        return DeliveryQueueRow(
            executionId = str("execution_id").orEmpty(),
            jobJson = str("job_json").orEmpty(),
            content = str("content").orEmpty(),
            forFailure = int("for_failure") == 1,
            status = DeliveryQueueStatus.fromValue(str("status").orEmpty()),
            ownerProcessId = str("owner_process_id"),
            ownerPid = int("owner_pid"),
            ownerStartedAtMs = long("owner_started_at"),
            createdAt = str("created_at").orEmpty(),
            finishedAt = str("finished_at"),
            error = str("error")
        )
    }

    private fun pruneTerminalLocked(db: SQLiteDatabase, maxTerminal: Int) {
        db.execSQL(
            "UPDATE deliveries SET job_json='{}', content='' " +
                "WHERE status IN ('delivered','failed','unknown','suppressed') " +
                "AND (job_json != '{}' OR content != '')"
        )
        val count = db.rawQuery(
            "SELECT COUNT(*) FROM deliveries " +
                "WHERE status IN ('delivered','failed','unknown','suppressed')",
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
        val excess = count - maxOf(0, maxTerminal)
        if (excess > 0) {
            db.execSQL(
                "INSERT OR IGNORE INTO delivery_tombstones " +
                    "(execution_id, terminal_status, finished_at) " +
                    "SELECT execution_id, status, finished_at FROM deliveries " +
                    "WHERE status IN ('delivered','failed','unknown','suppressed') " +
                    "ORDER BY finished_at, created_at, execution_id LIMIT ?",
                arrayOf(excess)
            )
            db.execSQL(
                "DELETE FROM deliveries WHERE execution_id IN (" +
                    "SELECT execution_id FROM deliveries " +
                    "WHERE status IN ('delivered','failed','unknown','suppressed') " +
                    "ORDER BY finished_at, created_at, execution_id LIMIT ?)",
                arrayOf(excess)
            )
        }
    }

    private class DeliveryQueueDbHelper(context: Context, dbFile: File?) : SQLiteOpenHelper(
        context,
        dbFile?.absolutePath ?: "cron_deliveries.db",
        null,
        1
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS deliveries (" +
                    "execution_id TEXT PRIMARY KEY, " +
                    "job_json TEXT NOT NULL, " +
                    "content TEXT NOT NULL, " +
                    "for_failure INTEGER NOT NULL DEFAULT 0, " +
                    "status TEXT NOT NULL CHECK(status IN " +
                    "('pending','delivering','delivered','failed','unknown','suppressed')), " +
                    "owner_process_id TEXT, " +
                    "owner_pid INTEGER, " +
                    "owner_started_at INTEGER, " +
                    "created_at TEXT NOT NULL, " +
                    "finished_at TEXT, " +
                    "error TEXT)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS delivery_tombstones (" +
                    "execution_id TEXT PRIMARY KEY, " +
                    "terminal_status TEXT NOT NULL CHECK(terminal_status IN " +
                    "('delivered','failed','unknown','suppressed')), " +
                    "finished_at TEXT)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // v1 hi hai — upgrade ka rasta baad me.
        }
    }

    companion object {
        const val MAX_TERMINAL_DELIVERIES: Int = 1000
    }
}

/** Queue operations — asal `delivery_queue.py` ke public functions. */
class CronDeliveryQueue(
    private val store: DeliveryQueueStore,
    private val processId: String = java.util.UUID.randomUUID().toString().replace("-", ""),
    private val pid: Int = android.os.Process.myPid(),
    private val startedAtMs: Long = android.os.SystemClock.elapsedRealtime(),
    private val isOwnerLive: (pid: Int, startedAtMs: Long?) -> Boolean = ::defaultOwnerLive,
    private val nowIso: () -> String = { java.time.Instant.now().toString() },
    private val sleepMillis: (Long) -> Unit = { Thread.sleep(it) }
) {
    /** Ek idempotent delivery request persist karo (pehle se ho toh wahi row). */
    fun enqueue(executionId: String, jobJson: String, content: String, forFailure: Boolean = false): DeliveryQueueRow {
        return store.enqueue(executionId, jobJson, content, forFailure, nowIso())
    }

    fun getStatus(executionId: String): DeliveryQueueRow? = store.getStatus(executionId)

    /**
     * Queue karo aur gateway ke terminal outcome ka intezaar karo — asal
     * `enqueue_and_wait` (default 300s). Abhi bhi `pending` row kabhi
     * attempt nahi hui — wait khatm hone par queued hi rehti hai
     * (deferral, failure nahi); mid-send pakdi row `unknown` hoti hai.
     */
    fun enqueueAndWait(
        executionId: String,
        jobJson: String,
        content: String,
        forFailure: Boolean = false,
        timeoutSeconds: Double = DEFAULT_DELIVERY_WAIT_TIMEOUT_SECONDS
    ): String? {
        val queued = enqueue(executionId, jobJson, content, forFailure)
        if (queued.status in TERMINAL_STATUSES) {
            return if (queued.status in setOf(DeliveryQueueStatus.DELIVERED, DeliveryQueueStatus.SUPPRESSED)) null
            else queued.error ?: "delivery ${queued.status.value}"
        }
        val deadline = System.nanoTime() + (timeoutSeconds * 1_000_000_000L).toLong()
        while (System.nanoTime() < deadline) {
            val row = getStatus(executionId)
            if (row != null && row.status in TERMINAL_STATUSES) {
                return if (row.status in setOf(DeliveryQueueStatus.DELIVERED, DeliveryQueueStatus.SUPPRESSED)) null
                else row.error ?: "delivery ${row.status.value}"
            }
            sleepMillis(1000L)
        }
        return terminalizeWaitTimeout(executionId)
    }

    /**
     * Wait timeout ke baad row ko fence karo — asal
     * `_terminalize_wait_timeout`. `pending` chhod do (agle gateway ke
     * liye queued); `delivering` ko `unknown` banao.
     */
    fun terminalizeWaitTimeout(executionId: String): String? {
        val row = getStatus(executionId) ?: return "timed out waiting for live gateway delivery"
        if (row.status == DeliveryQueueStatus.PENDING) return null
        if (row.status == DeliveryQueueStatus.DELIVERING) {
            store.markUnknown(
                executionId, nowIso(),
                "timed out while gateway delivery was in progress; outcome is unknown and was not retried"
            )
            val after = getStatus(executionId)
            if (after != null && after.status in setOf(DeliveryQueueStatus.DELIVERED, DeliveryQueueStatus.SUPPRESSED)) return null
            return after?.error ?: "delivery ${after?.status?.value}"
        }
        if (row.status in setOf(DeliveryQueueStatus.DELIVERED, DeliveryQueueStatus.SUPPRESSED)) return null
        return row.error ?: "delivery ${row.status.value}"
    }

    /** Mare hue delivery owners ko `unknown` banao — kabhi replay nahi (asal `recover_abandoned`). */
    fun recoverAbandoned(): Int {
        var changed = 0
        for (row in store.listDelivering()) {
            val sameProcess = row.ownerProcessId == processId
            if (sameProcess) continue
            val ownerPid = row.ownerPid
            if (ownerPid != null && isOwnerLive(ownerPid, row.ownerStartedAtMs)) continue
            val error = if (sameProcess) {
                "Gateway finished delivery but could not persist its outcome; send was not retried."
            } else {
                "Gateway exited during delivery; send outcome is unknown and was not retried."
            }
            if (store.markUnknown(row.executionId, nowIso(), error)) changed++
        }
        return changed
    }

    /**
     * Pending rows ko [send] se deliver karo — asal `drain` (limit 20).
     * Har claimed row terminal hoti hai; send ki exception bhi error
     * bankar finish hoti hai. [send] ko poori row milti hai taaki
     * caller suppressed disposition bhi lauta sake.
     */
    suspend fun drain(
        send: suspend (row: DeliveryQueueRow) -> DrainOutcome,
        limit: Int = 20
    ): Int {
        recoverAbandoned()
        var processed = 0
        repeat(maxOf(0, limit)) {
            val row = store.claimNext(processId, pid, startedAtMs) ?: return processed
            val outcome = try {
                send(row)
            } catch (e: Exception) {
                DrainOutcome(error = "${e::class.simpleName}: ${e.message}", suppressed = false)
            }
            store.finish(
                row.executionId,
                if (outcome.error != null) DeliveryQueueStatus.FAILED
                else if (outcome.suppressed) DeliveryQueueStatus.SUPPRESSED
                else DeliveryQueueStatus.DELIVERED,
                nowIso(), outcome.error, processId, pid
            )
            processed++
        }
        return processed
    }

    /** Drain ke ek row ka natija. */
    data class DrainOutcome(val error: String?, val suppressed: Boolean)

    companion object {
        const val DEFAULT_DELIVERY_WAIT_TIMEOUT_SECONDS: Double = 300.0
        val TERMINAL_STATUSES: Set<DeliveryQueueStatus> = setOf(
            DeliveryQueueStatus.DELIVERED, DeliveryQueueStatus.FAILED,
            DeliveryQueueStatus.UNKNOWN, DeliveryQueueStatus.SUPPRESSED
        )

        /**
         * Owner zinda hai ya nahi — `/proc/<pid>` + start time. Asal
         * `_owner_is_live` ka Android roop: process start time
         * elapsedRealtime ms me (boot se), `/proc` se padha jata hai.
         */
        fun defaultOwnerLive(pid: Int, startedAtMs: Long?): Boolean {
            if (!File("/proc/$pid").exists()) return false
            if (startedAtMs == null) return true
            return try {
                val stat = File("/proc/$pid/stat").readText()
                val afterComm = stat.substringAfter(") ")
                val fields = afterComm.split(" ")
                // Field 22 (starttime, clock ticks) — fields[19] yaha (comm ke baad se ginti).
                val startTicks = fields.getOrNull(19)?.toLongOrNull() ?: return true
                val startElapsedMs = startTicks * 10L
                kotlin.math.abs(startElapsedMs - startedAtMs) < 2000L
            } catch (e: Exception) {
                true
            }
        }
    }
}
