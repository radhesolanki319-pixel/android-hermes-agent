package com.hermes.agent.gateway

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Runs idempotency ki store — PARITY_LIST §8 (`/v1/runs`).
 *
 * Asal roop: `gateway/platforms/api_server_run_idempotency.py` ka
 * `RunIdempotencyStore` — durable, tenant-scoped reservations:
 * ek hi `Idempotency-Key` dobara aaye toh wahi run wapas milta hai
 * (replay), alag payload ke saath aaye toh 409 conflict. Sirf
 * fingerprint aur public run status store hote hain — request body
 * ya credentials kabhi nahi.
 *
 * Yaha wahi table, wahi columns, wahi migrations, wahi retention
 * (24h) — sirf Room nahi, seedha `android.database.sqlite`
 * (ResponseStore wali parampara; Room ka schema v1 bandha hua hai).
 * `reserve` ka atomic insert `BEGIN IMMEDIATE` ke andar hota hai,
 * taaki do workers ek hi key par ek saath admit na kar sakein.
 *
 * Thread-safety: saare DB kaam ek lock ke andar (asal Python me
 * GIL + ek hi connection yahi karta tha). File app-private folder
 * me banti hai (MODE_PRIVATE = owner-only, asal ke 0o600 ke barabar);
 * WAL best-effort hai.
 */
class RunIdempotencyStore private constructor(
    private val db: SQLiteDatabase,
    private val dbPath: String?
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    init {
        // WAL best-effort — asal ki tarah, fail ho toh bhi chalo.
        runCatching { db.execSQL("PRAGMA journal_mode=WAL") }
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS run_idempotency (" +
                "scope TEXT NOT NULL, " +
                "idempotency_key TEXT NOT NULL, " +
                "fingerprint TEXT NOT NULL, " +
                "run_id TEXT NOT NULL, " +
                "status_json TEXT NOT NULL, " +
                "owner_pid INTEGER NOT NULL DEFAULT 0, " +
                "owner_started INTEGER NOT NULL DEFAULT 0, " +
                "retention_until REAL NOT NULL DEFAULT 0, " +
                "acknowledged_at REAL, " +
                "created_at REAL NOT NULL, " +
                "updated_at REAL NOT NULL, " +
                "PRIMARY KEY (scope, idempotency_key))"
        )
        // Baad me aaye columns — na hon toh jodo (asal `_MIGRATIONS`).
        val columns = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(run_idempotency)", null).use {
            while (it.moveToNext()) columns.add(it.getString(1))
        }
        for ((column, ddl) in MIGRATIONS) {
            if (column !in columns) {
                db.execSQL("ALTER TABLE run_idempotency ADD COLUMN $column $ddl")
            }
        }
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS run_idempotency_run_id " +
                "ON run_idempotency(run_id)"
        )
    }

    companion object {
        /** Asal `RETENTION_SECONDS` — 24 ghante. */
        const val RETENTION_SECONDS: Long = 24 * 60 * 60

        /** Asal `ACKNOWLEDGED_RETENTION_SECONDS` — 24 ghante. */
        const val ACKNOWLEDGED_RETENTION_SECONDS: Long = 24 * 60 * 60

        /** Asal `TERMINAL_STATUSES` — inke baad run kabhi nahi badalta. */
        val TERMINAL_STATUSES: Set<String> =
            setOf("completed", "failed", "cancelled", "interrupted")

        /** Baad me aaye columns (asal `_MIGRATIONS`). */
        private val MIGRATIONS: Map<String, String> = mapOf(
            "owner_pid" to "INTEGER NOT NULL DEFAULT 0",
            "owner_started" to "INTEGER NOT NULL DEFAULT 0",
            "retention_until" to "REAL NOT NULL DEFAULT 0",
            "acknowledged_at" to "REAL"
        )

        /**
         * File-backed store — asal ka `runs_idempotency.db` (profile
         * home me). `dbFile` ka parent folder pehle se bana hona
         * chahiye.
         */
        fun fileBacked(dbFile: File): RunIdempotencyStore {
            val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            return RunIdempotencyStore(db, dbFile.absolutePath)
        }

        /** In-memory store — asal ka `:memory:` fallback (restart ke paar nahi tikta). */
        fun inMemory(): RunIdempotencyStore {
            val db = SQLiteDatabase.create(null)
            return RunIdempotencyStore(db, null)
        }
    }

    /** Kya reservations restart ke paar tikti hain (asal `durable`). */
    val durable: Boolean
        get() = dbPath != null

    /**
     * Lock ke andar `BEGIN IMMEDIATE` — body commit karta hai,
     * galti par rollback (asal `_immediate_txn`).
     */
    private inline fun <T> immediateTxn(block: () -> T): T {
        synchronized(lock) {
            db.execSQL("BEGIN IMMEDIATE")
            try {
                val result = block()
                db.execSQL("COMMIT")
                return result
            } catch (e: Exception) {
                runCatching { db.execSQL("ROLLBACK") }
                throw e
            }
        }
    }

    /** Status ko canonical JSON me badlo (asal `_encode_status` — sort_keys). */
    private fun encodeStatus(status: JsonObject): String =
        canonicalJsonString(status)

    /** Ek row ko record me badlo (asal `_record`). */
    private fun toRecord(
        runId: String,
        statusJson: String,
        ownerPid: Long,
        ownerStarted: Long,
        updatedAt: Double
    ): IdempotencyRecord {
        val status = try {
            json.decodeFromString<JsonObject>(statusJson)
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
        return IdempotencyRecord(
            runId = runId,
            status = status,
            ownerPid = ownerPid,
            ownerStarted = ownerStarted,
            updatedAt = updatedAt
        )
    }

    /**
     * Key reserve karo — atomically. `(outcome, record)`:
     * - `"created"` — nayi reservation (record me diya hua status).
     * - `"reused"` — key pehle se thi, fingerprint mila.
     * - `"conflict"` — key pehle se thi, fingerprint alag.
     * (Asal `reserve`.)
     */
    fun reserve(
        scope: String,
        key: String,
        fingerprint: String,
        runId: String,
        status: JsonObject,
        ownerPid: Long = 0,
        ownerStarted: Long = 0,
        retentionUntil: Double = 0.0
    ): Pair<String, IdempotencyRecord> {
        val now = System.currentTimeMillis() / 1000.0
        val retention = maxOf(0.0, retentionUntil)
        val encoded = encodeStatus(status)
        return immediateTxn {
            pruneStaleTerminalLocked(now)
            val cursor = db.rawQuery(
                "SELECT fingerprint, run_id, status_json, owner_pid, owner_started, updated_at " +
                    "FROM run_idempotency WHERE scope = ? AND idempotency_key = ?",
                arrayOf(scope, key)
            )
            cursor.use {
                if (it.moveToFirst()) {
                    val storedFingerprint = it.getString(0)
                    if (retention > 0) {
                        db.execSQL(
                            "UPDATE run_idempotency SET retention_until = MAX(retention_until, ?) " +
                                "WHERE scope = ? AND idempotency_key = ? AND fingerprint = ?",
                            arrayOf(retention, scope, key, fingerprint)
                        )
                    }
                    val outcome = classifyIdempotencyOutcome(storedFingerprint, fingerprint)
                    return@immediateTxn outcome to toRecord(
                        runId = it.getString(1),
                        statusJson = it.getString(2),
                        ownerPid = it.getLong(3),
                        ownerStarted = it.getLong(4),
                        updatedAt = it.getDouble(5)
                    )
                }
            }
            db.execSQL(
                "INSERT INTO run_idempotency(" +
                    "scope, idempotency_key, fingerprint, run_id, status_json, " +
                    "owner_pid, owner_started, retention_until, created_at, updated_at" +
                    ") VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf(
                    scope, key, fingerprint, runId, encoded,
                    ownerPid, ownerStarted, retention, now, now
                )
            )
            "created" to IdempotencyRecord(
                runId = runId,
                status = status,
                ownerPid = ownerPid,
                ownerStarted = ownerStarted,
                updatedAt = now
            )
        }
    }

    /**
     * Bina reserve kiye dekho — `"missing"`, `"reused"` ya
     * `"conflict"` (asal `lookup`).
     */
    fun lookup(
        scope: String,
        key: String,
        fingerprint: String,
        retentionUntil: Double = 0.0
    ): Pair<String, IdempotencyRecord?> {
        val now = System.currentTimeMillis() / 1000.0
        val retention = maxOf(0.0, retentionUntil)
        return immediateTxn {
            if (retention > 0) {
                db.execSQL(
                    "UPDATE run_idempotency SET retention_until = MAX(retention_until, ?) " +
                        "WHERE scope = ? AND idempotency_key = ? AND fingerprint = ?",
                    arrayOf(retention, scope, key, fingerprint)
                )
            }
            pruneStaleTerminalLocked(now)
            val cursor = db.rawQuery(
                "SELECT fingerprint, run_id, status_json, owner_pid, owner_started, updated_at " +
                    "FROM run_idempotency WHERE scope = ? AND idempotency_key = ?",
                arrayOf(scope, key)
            )
            cursor.use {
                if (!it.moveToFirst()) return@immediateTxn "missing" to null
                val outcome = classifyIdempotencyOutcome(it.getString(0), fingerprint)
                outcome to toRecord(
                    runId = it.getString(1),
                    statusJson = it.getString(2),
                    ownerPid = it.getLong(3),
                    ownerStarted = it.getLong(4),
                    updatedAt = it.getDouble(5)
                )
            }
        }
    }

    /**
     * Purani terminal replay records hatao — sirf tab jab stored
     * run terminal ho (asal `_prune_stale_terminal_locked`;
     * caller ke paas lock + transaction honi chahiye — yaha
     * `immediateTxn` ke andar se hi bulaya jata hai).
     */
    private fun pruneStaleTerminalLocked(now: Double) {
        val cursor = db.rawQuery(
            "SELECT scope, idempotency_key, status_json FROM run_idempotency " +
                "WHERE acknowledged_at <= ? " +
                "OR (retention_until > 0 AND retention_until <= ?) " +
                "OR (retention_until <= 0 AND updated_at < ?)",
            arrayOf(
                (now - ACKNOWLEDGED_RETENTION_SECONDS).toString(),
                now.toString(),
                (now - RETENTION_SECONDS).toString()
            )
        )
        val stale = mutableListOf<Pair<String, String>>()
        cursor.use {
            while (it.moveToNext()) {
                val statusJson = it.getString(2)
                val terminal = try {
                    val status = json.decodeFromString<JsonObject>(statusJson)
                    status["status"]?.let { el ->
                        runCatching { el.jsonPrimitive.content }.getOrNull()
                    } in TERMINAL_STATUSES
                } catch (e: Exception) {
                    false
                }
                if (terminal) stale.add(it.getString(0) to it.getString(1))
            }
        }
        for ((staleScope, staleKey) in stale) {
            db.execSQL(
                "DELETE FROM run_idempotency WHERE scope = ? AND idempotency_key = ?",
                arrayOf(staleScope, staleKey)
            )
        }
    }

    /** Ek run ki durable status lao (asal `status_for_run`). */
    fun statusForRun(
        scope: String,
        runId: String,
        retentionUntil: Double = 0.0
    ): IdempotencyRecord? {
        val retention = maxOf(0.0, retentionUntil)
        synchronized(lock) {
            if (retention > 0) {
                db.execSQL(
                    "UPDATE run_idempotency SET retention_until = MAX(retention_until, ?) " +
                        "WHERE scope = ? AND run_id = ?",
                    arrayOf(retention, scope, runId)
                )
            }
            val cursor = db.rawQuery(
                "SELECT status_json, owner_pid, owner_started, updated_at " +
                    "FROM run_idempotency WHERE scope = ? AND run_id = ?",
                arrayOf(scope, runId)
            )
            cursor.use {
                if (!it.moveToFirst()) return null
                return toRecord(
                    runId = runId,
                    statusJson = it.getString(0),
                    ownerPid = it.getLong(1),
                    ownerStarted = it.getLong(2),
                    updatedAt = it.getDouble(3)
                )
            }
        }
    }

    /** Recovery horizon taaza karo (asal `extend_retention`). */
    fun extendRetention(scope: String, runId: String, until: Double): Boolean {
        val checkedUntil = maxOf(0.0, until)
        if (checkedUntil <= 0) return false
        synchronized(lock) {
            // execSQL rowcount nahi deta — pehle dekho, phir update karo.
            val cursor = db.rawQuery(
                "SELECT 1 FROM run_idempotency WHERE scope = ? AND run_id = ?",
                arrayOf(scope, runId)
            )
            val exists = cursor.use { it.moveToFirst() }
            if (!exists) return false
            db.execSQL(
                "UPDATE run_idempotency SET retention_until = MAX(retention_until, ?) " +
                    "WHERE scope = ? AND run_id = ?",
                arrayOf(checkedUntil, scope, runId)
            )
            return true
        }
    }

    /** Kya yeh scope is run ka malik hai (asal `owns_run`). */
    fun ownsRun(scope: String, runId: String): Boolean {
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT 1 FROM run_idempotency WHERE scope = ? AND run_id = ?",
                arrayOf(scope, runId)
            )
            return cursor.use { it.moveToFirst() }
        }
    }

    /** Stored run status taaza karo (asal `update_status`). */
    fun updateStatus(runId: String, status: JsonObject) {
        synchronized(lock) {
            db.execSQL(
                "UPDATE run_idempotency SET status_json = ?, updated_at = ? WHERE run_id = ?",
                arrayOf(encodeStatus(status), System.currentTimeMillis() / 1000.0, runId)
            )
        }
    }

    fun close() {
        synchronized(lock) {
            runCatching { db.close() }
        }
    }
}

/** Ek idempotency reservation ka record (asal `_record`). */
data class IdempotencyRecord(
    val runId: String,
    val status: JsonObject,
    val ownerPid: Long,
    val ownerStarted: Long,
    val updatedAt: Double
)

/**
 * Stored fingerprint se outcome — `"reused"` (mila) ya
 * `"conflict"` (alag). Constant-time compare (asal `_outcome`
 * ka `hmac.compare_digest`).
 */
fun classifyIdempotencyOutcome(storedFingerprint: String, fingerprint: String): String {
    val a = storedFingerprint.toByteArray(Charsets.UTF_8)
    val b = fingerprint.toByteArray(Charsets.UTF_8)
    return if (MessageDigest.isEqual(a, b)) "reused" else "conflict"
}

/**
 * Canonical JSON string — saare object keys sorted, compact
 * separators (asal Python `json.dumps(..., sort_keys=True,
 * separators=(",", ":"))`). `Json { sortKeys = true }` purani
 * serialization versions me nahi hai, isliye yeh haath se likha
 * canonicalizer version-proof hai.
 */
fun canonicalJsonString(element: JsonElement): String {
    val sb = StringBuilder()
    writeCanonicalJson(element, sb)
    return sb.toString()
}

private fun writeCanonicalJson(element: JsonElement, sb: StringBuilder) {
    when (element) {
        is JsonObject -> {
            sb.append('{')
            element.entries.sortedBy { it.key }.forEachIndexed { index, (key, value) ->
                if (index > 0) sb.append(',')
                sb.append(Json.encodeToString(key))
                sb.append(':')
                writeCanonicalJson(value, sb)
            }
            sb.append('}')
        }
        is JsonArray -> {
            sb.append('[')
            element.forEachIndexed { index, value ->
                if (index > 0) sb.append(',')
                writeCanonicalJson(value, sb)
            }
            sb.append(']')
        }
        is JsonPrimitive -> {
            sb.append(Json.encodeToString(JsonPrimitive.serializer(), element))
        }
    }
}

/**
 * Idempotency fingerprint — request body + session key ka SHA-256
 * (asal `_handle_runs`: `{"body": body, "gateway_session_key":
 * ...}` sort_keys + compact separators). Sirf fingerprint store
 * hota hai — body ya credentials kabhi nahi.
 */
fun runIdempotencyFingerprint(body: JsonObject, gatewaySessionKey: String = ""): String {
    val payload = buildJsonObject {
        put("body", body)
        put("gateway_session_key", gatewaySessionKey)
    }
    val text = canonicalJsonString(payload)
    return MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/**
 * Idempotency scope — auth/profile namespace ka SHA-256 (asal
 * `_run_idempotency_scope`: profile + expected API key, `\0` se
 * jude). Bearer token kabhi persist nahi hota — sirf uska hash
 * scope banta hai. Native server ek hi profile chalata hai, isliye
 * profile hamesha `"default"` hai.
 */
fun runIdempotencyScope(profile: String = "default", apiKey: String): String {
    val text = "$profile\u0000$apiKey"
    return MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
