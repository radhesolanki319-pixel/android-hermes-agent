package com.hermes.agent.gateway

import android.database.sqlite.SQLiteDatabase
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Hosted-room coordination ka durable store — PARITY_LIST §8.
 *
 * Asal roop: `gateway/hosted_rooms.py` ka grant/reservation/link
 * hissa (tables `hosted_room_peer_reservations`,
 * `hosted_room_revoked_grants`, `hosted_room_links`; schema DDL wahi).
 * Poora `hosted_rooms.py` (rooms/events log, discussion, driver,
 * replicas, policy checkpoint — ~3,000 lines) is item ka hissa NAHI
 * hai: woh gateway ke andar ki multi-agent orchestration hai, HTTP
 * surface (`api_server_room_*.py`) nahi. Yaha sirf woh tables hain
 * jo chaar `/v1/room-members/...` endpoints aur room dispatch ko
 * chahiye; baaki driver ke saath aayega (pending).
 *
 * Android roop: `android.database.sqlite.SQLiteDatabase` seedha
 * (ResponseStore/RunIdempotencyStore wali shaili — Room ke bahar,
 * kyunki yeh tables SessionDB schema v1 se alag file
 * `shared-state.db` me rehte hain, asal `default_db_path()` jaisa).
 * Ek hi connection + synchronized lock (asal ka per-call connection
 * + IMMEDIATE txn jaisa — single-writer, fail closed).
 * File app-private folder me banti hai (MODE_PRIVATE = owner-only).
 */

/** Store wali galti — asal `HostedRoomError` / `AuthorityConflictError`. */
open class HostedRoomStoreError(message: String) : Exception(message)

/** Asal `AuthorityConflictError` — reservation authority badal gayi. */
class RoomAuthorityConflictError(message: String) : HostedRoomStoreError(message)

private val roomStoreJson = Json { ignoreUnknownKeys = true }

/** Grant claims se (room_id, member_id, target_profile, authority_gateway_id, authority_epoch). */
data class ReservationClaims(
    val roomId: String,
    val memberId: String,
    val targetProfile: String,
    val authorityGatewayId: String,
    val authorityEpoch: Int
)

/** Asal `_reservation_claims` — paanchon fields validate karo. */
fun reservationClaimsOf(claims: JsonObject): ReservationClaims {
    val roomId = roomIdentifier(
        claims["room_id"]?.jsonPrimitive?.contentOrNull, "room_id",
        maxChars = 128, pattern = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]*$")
    )
    val memberId = roomIdentifier(
        claims["member_id"]?.jsonPrimitive?.contentOrNull, "member_id",
        maxChars = 128, pattern = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]*$")
    )
    val targetProfile = roomIdentifier(
        claims["target_profile"]?.jsonPrimitive?.contentOrNull, "target_profile",
        maxChars = 128, pattern = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]*$")
    )
    val gatewayId = roomIdentifier(
        claims["authority_gateway_id"]?.jsonPrimitive?.contentOrNull, "authority_gateway_id",
        maxChars = 128, pattern = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]*$")
    )
    val epoch = claims["authority_epoch"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0
    if (epoch < 1) throw HostedRoomStoreError("authority_epoch must be positive")
    return ReservationClaims(roomId, memberId, targetProfile, gatewayId, epoch)
}

/**
 * Asal `_room_grant_scope_key` — saat scope fields ka canonical
 * JSON (strings) par sha256. Secret nahi hai — sirf stable key hai.
 */
fun roomGrantScopeKey(claims: JsonObject): String {
    val fields = listOf(
        "room_id", "home_install_id", "authority_gateway_id",
        "authority_epoch", "member_id", "target_install_id", "target_profile"
    )
    val obj = buildJsonObject {
        for (key in fields) {
            val raw = claims[key]?.jsonPrimitive?.contentOrNull
                ?: claims[key]?.toString() ?: ""
            put(key, raw)
        }
    }
    val values = fields.map { obj[it]?.jsonPrimitive?.contentOrNull ?: "" }
    if (values.any { it.isEmpty() }) {
        throw HostedRoomStoreError("room grant scope is incomplete")
    }
    return sha256Hex(canonicalJson(obj).toByteArray(Charsets.UTF_8))
}

/** Asal `_reservation_superseded` — naya epoch, ya wahi epoch doosre gateway par. */
fun reservationSuperseded(
    rowEpoch: Int,
    rowGatewayId: String,
    gatewayId: String,
    epoch: Int
): Boolean = rowEpoch > epoch || (rowEpoch == epoch && rowGatewayId != gatewayId)

class HostedRoomStore private constructor(
    private val db: SQLiteDatabase
) {
    private val lock = Any()

    init {
        // WAL best-effort — asal ki tarah, fail ho toh bhi chalo.
        runCatching { db.execSQL("PRAGMA journal_mode=WAL") }
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS hosted_room_peer_reservations (" +
                "room_id TEXT NOT NULL, member_id TEXT NOT NULL, " +
                "target_profile TEXT NOT NULL, authority_gateway_id TEXT NOT NULL, " +
                "authority_epoch INTEGER NOT NULL CHECK (authority_epoch >= 1), " +
                "expires_at REAL NOT NULL, revoked_at REAL, " +
                "created_at REAL NOT NULL, updated_at REAL NOT NULL, " +
                "PRIMARY KEY (room_id, member_id, target_profile))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS hosted_room_revoked_grants (" +
                "scope_key TEXT PRIMARY KEY, expires_at REAL NOT NULL, " +
                "revoked_before REAL NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS hosted_room_links (" +
                "room_id TEXT NOT NULL, member_id TEXT NOT NULL, " +
                "target_url TEXT NOT NULL, target_profile TEXT NOT NULL, " +
                "grant TEXT NOT NULL, catalog_json TEXT NOT NULL, " +
                "cancellation_scope_id TEXT NOT NULL, trace_id TEXT NOT NULL, " +
                "transport_security TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ready', " +
                "updated_at REAL NOT NULL, " +
                "PRIMARY KEY (room_id, member_id))"
        )
    }

    companion object {
        /**
         * File-backed store — asal ka `shared-state.db` (profile
         * gateways ke liye shared root file; `dbFile` ka parent
         * folder pehle se bana hona chahiye).
         */
        fun fileBacked(dbFile: File): HostedRoomStore {
            val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            return HostedRoomStore(db)
        }

        /** In-memory store — restart ke paar nahi tikta (test/fallback). */
        fun inMemory(): HostedRoomStore {
            val db = SQLiteDatabase.create(null)
            return HostedRoomStore(db)
        }
    }

    private fun nowSeconds(now: Double?): Double =
        if (now == null) System.currentTimeMillis() / 1000.0 else now

    private fun pruneExpiredReservations(timestamp: Double) {
        db.execSQL(
            "DELETE FROM hosted_room_peer_reservations WHERE expires_at <= ?",
            arrayOf<Any?>(timestamp)
        )
    }

    // -- peer reservations -------------------------------------------------

    /**
     * Asal `reserve_peer_room` — Desktop ke seedhe prompt se pehle
     * fence lagao. Authority badli ho toh `RoomAuthorityConflictError`.
     * Expiry guzra ho toh `HostedRoomStoreError`.
     */
    fun reservePeerRoom(claims: JsonObject, expiresAt: Double, now: Double? = null) {
        val timestamp = nowSeconds(now)
        val expiry = expiresAt
        if (expiry <= timestamp) {
            throw HostedRoomStoreError("peer room reservation must expire in the future")
        }
        val values = reservationClaimsOf(claims)
        synchronized(lock) {
            db.beginTransaction()
            try {
                pruneExpiredReservations(timestamp)
                val authorityRows = db.rawQuery(
                    "SELECT authority_gateway_id, authority_epoch " +
                        "FROM hosted_room_peer_reservations " +
                        "WHERE room_id = ? AND target_profile = ? " +
                        "AND expires_at > ? AND revoked_at IS NULL",
                    arrayOf(values.roomId, values.targetProfile, timestamp.toString())
                )
                authorityRows.use {
                    while (it.moveToNext()) {
                        if (reservationSuperseded(
                                it.getInt(1), it.getString(0),
                                values.authorityGatewayId, values.authorityEpoch
                            )
                        ) {
                            throw RoomAuthorityConflictError(
                                "peer room reservation authority changed"
                            )
                        }
                    }
                }
                db.execSQL(
                    "UPDATE hosted_room_peer_reservations " +
                        "SET revoked_at = ?, updated_at = ? " +
                        "WHERE room_id = ? AND target_profile = ? " +
                        "AND authority_epoch < ? AND revoked_at IS NULL",
                    arrayOf<Any?>(
                        timestamp, timestamp, values.roomId,
                        values.targetProfile, values.authorityEpoch
                    )
                )
                val existing = db.rawQuery(
                    "SELECT authority_gateway_id, authority_epoch " +
                        "FROM hosted_room_peer_reservations " +
                        "WHERE room_id = ? AND member_id = ? AND target_profile = ?",
                    arrayOf(values.roomId, values.memberId, values.targetProfile)
                )
                existing.use {
                    if (it.moveToFirst() && reservationSuperseded(
                            it.getInt(1), it.getString(0),
                            values.authorityGatewayId, values.authorityEpoch
                        )
                    ) {
                        throw RoomAuthorityConflictError(
                            "peer room reservation authority changed"
                        )
                    }
                }
                db.execSQL(
                    "INSERT INTO hosted_room_peer_reservations (" +
                        "room_id, member_id, target_profile, authority_gateway_id, " +
                        "authority_epoch, expires_at, revoked_at, created_at, updated_at" +
                        ") VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?) " +
                        "ON CONFLICT(room_id, member_id, target_profile) DO UPDATE SET " +
                        "authority_gateway_id = excluded.authority_gateway_id, " +
                        "authority_epoch = excluded.authority_epoch, " +
                        "expires_at = MAX(hosted_room_peer_reservations.expires_at, excluded.expires_at), " +
                        "revoked_at = NULL, updated_at = excluded.updated_at",
                    arrayOf<Any?>(
                        values.roomId, values.memberId, values.targetProfile,
                        values.authorityGatewayId, values.authorityEpoch,
                        expiry, timestamp, timestamp
                    )
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /** Asal `peer_room_is_reserved` — live reservation Desktop ko rokti hai ya nahi. */
    fun peerRoomIsReserved(roomId: String, targetProfile: String, now: Double? = null): Boolean {
        val timestamp = nowSeconds(now)
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT 1 FROM hosted_room_peer_reservations " +
                    "WHERE room_id = ? AND target_profile = ? " +
                    "AND expires_at > ? AND revoked_at IS NULL LIMIT 1",
                arrayOf(roomId, targetProfile, timestamp.toString())
            )
            cursor.use { return it.moveToFirst() }
        }
    }

    /**
     * Asal `peer_room_grant_is_current` — grant target ki live
     * reservation se milna chahiye, warna reauthorization zaroori hai.
     */
    fun peerRoomGrantIsCurrent(claims: JsonObject, now: Double? = null): Boolean {
        val timestamp = nowSeconds(now)
        val values = reservationClaimsOf(claims)
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT 1 FROM hosted_room_peer_reservations " +
                    "WHERE room_id = ? AND member_id = ? AND target_profile = ? " +
                    "AND authority_gateway_id = ? AND authority_epoch = ? " +
                    "AND expires_at > ? AND revoked_at IS NULL LIMIT 1",
                arrayOf(
                    values.roomId, values.memberId, values.targetProfile,
                    values.authorityGatewayId, values.authorityEpoch.toString(),
                    timestamp.toString()
                )
            )
            cursor.use { return it.moveToFirst() }
        }
    }

    /** Asal `room_grant_is_revoked` — grant apne scope ke revoke fence se pehle ka hai ya nahi. */
    fun roomGrantIsRevoked(claims: JsonObject, now: Double? = null): Boolean {
        val timestamp = nowSeconds(now)
        val scopeKey = roomGrantScopeKey(claims)
        val issuedAt = claims["issued_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT revoked_before FROM hosted_room_revoked_grants " +
                    "WHERE scope_key = ? AND expires_at > ?",
                arrayOf(scopeKey, timestamp.toString())
            )
            cursor.use {
                if (!it.moveToFirst()) return false
                return issuedAt <= it.getDouble(0)
            }
        }
    }

    /**
     * Asal `revoke_room_grant_scope` — ek exact scope ke saare grants
     * revoke karo (issued_at <= now wale). Expiry guzra ho toh kuch nahi.
     */
    fun revokeRoomGrantScope(claims: JsonObject, expiresAt: Double, now: Double? = null) {
        val timestamp = nowSeconds(now)
        val expiry = expiresAt
        if (expiry <= timestamp) return
        val scopeKey = roomGrantScopeKey(claims)
        val values = reservationClaimsOf(claims)
        synchronized(lock) {
            db.beginTransaction()
            try {
                db.execSQL(
                    "DELETE FROM hosted_room_revoked_grants WHERE expires_at <= ?",
                    arrayOf<Any?>(timestamp)
                )
                db.execSQL(
                    "INSERT INTO hosted_room_revoked_grants (" +
                        "scope_key, expires_at, revoked_before) VALUES (?, ?, ?) " +
                        "ON CONFLICT(scope_key) DO UPDATE SET " +
                        "expires_at = MAX(hosted_room_revoked_grants.expires_at, excluded.expires_at), " +
                        "revoked_before = MAX(hosted_room_revoked_grants.revoked_before, excluded.revoked_before)",
                    arrayOf<Any?>(scopeKey, expiry, timestamp)
                )
                db.execSQL(
                    "UPDATE hosted_room_peer_reservations " +
                        "SET revoked_at = ?, updated_at = ? " +
                        "WHERE room_id = ? AND member_id = ? AND target_profile = ? " +
                        "AND authority_gateway_id = ? AND authority_epoch = ?",
                    arrayOf<Any?>(
                        timestamp, timestamp, values.roomId, values.memberId,
                        values.targetProfile, values.authorityGatewayId,
                        values.authorityEpoch
                    )
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    // -- room links --------------------------------------------------------

    /** Asal `list_room_link_records` — private RoomLink records (grant bina log ke). */
    fun listRoomLinkRecords(): List<JsonObject> {
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT room_id, member_id, target_url, target_profile, grant, " +
                    "catalog_json, cancellation_scope_id, trace_id, " +
                    "transport_security, status, updated_at " +
                    "FROM hosted_room_links ORDER BY room_id, member_id",
                null
            )
            cursor.use {
                val out = mutableListOf<JsonObject>()
                val cols = arrayOf(
                    "room_id", "member_id", "target_url", "target_profile", "grant",
                    "catalog_json", "cancellation_scope_id", "trace_id",
                    "transport_security", "status", "updated_at"
                )
                while (it.moveToNext()) {
                    out.add(
                        buildJsonObject {
                            for ((idx, name) in cols.withIndex()) {
                                if (name == "updated_at") {
                                    put(name, it.getDouble(idx))
                                } else {
                                    put(name, it.getString(idx))
                                }
                            }
                        }
                    )
                }
                return out
            }
        }
    }

    /**
     * Asal `upsert_room_link_record` — ek RoomLink record daalo ya
     * badlo; limit paar ho toh galti ("too many stored room links").
     */
    fun upsertRoomLinkRecord(record: JsonObject, maxLinks: Int) {
        val roomId = record["room_id"]?.jsonPrimitive?.contentOrNull ?: ""
        val memberId = record["member_id"]?.jsonPrimitive?.contentOrNull ?: ""
        synchronized(lock) {
            db.beginTransaction()
            try {
                val existing = db.rawQuery(
                    "SELECT 1 FROM hosted_room_links WHERE room_id = ? AND member_id = ?",
                    arrayOf(roomId, memberId)
                )
                val hasExisting = existing.use { it.moveToFirst() }
                if (!hasExisting) {
                    val countCursor = db.rawQuery(
                        "SELECT COUNT(*) FROM hosted_room_links", null
                    )
                    val count = countCursor.use {
                        if (it.moveToFirst()) it.getInt(0) else 0
                    }
                    if (count >= maxLinks) {
                        throw HostedRoomStoreError("too many stored room links")
                    }
                }
                val cols = arrayOf(
                    "room_id", "member_id", "target_url", "target_profile", "grant",
                    "catalog_json", "cancellation_scope_id", "trace_id",
                    "transport_security", "status", "updated_at"
                )
                val args = Array<Any?>(cols.size) { idx ->
                    val name = cols[idx]
                    when (name) {
                        "updated_at" -> record[name]?.jsonPrimitive?.doubleOrNull
                            ?: (System.currentTimeMillis() / 1000.0)
                        else -> record[name]?.jsonPrimitive?.contentOrNull ?: ""
                    }
                }
                db.execSQL(
                    "INSERT INTO hosted_room_links (" +
                        cols.joinToString(", ") + ") VALUES (" +
                        cols.joinToString(", ") { "?" } + ") " +
                        "ON CONFLICT(room_id, member_id) DO UPDATE SET " +
                        "target_url = excluded.target_url, " +
                        "target_profile = excluded.target_profile, " +
                        "grant = excluded.grant, " +
                        "catalog_json = excluded.catalog_json, " +
                        "cancellation_scope_id = excluded.cancellation_scope_id, " +
                        "trace_id = excluded.trace_id, " +
                        "transport_security = excluded.transport_security, " +
                        "status = excluded.status, " +
                        "updated_at = excluded.updated_at",
                    args
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /** Asal `update_room_link_status` — route health classification likho. */
    fun updateRoomLinkStatus(
        roomId: String,
        memberId: String,
        status: String,
        now: Double? = null
    ): Boolean {
        synchronized(lock) {
            db.execSQL(
                "UPDATE hosted_room_links SET status = ?, updated_at = ? " +
                    "WHERE room_id = ? AND member_id = ?",
                arrayOf<Any?>(status, nowSeconds(now), roomId, memberId)
            )
            // execSQL rowcount nahi deta — dobara padh kar confirm karo.
            val check = db.rawQuery(
                "SELECT status FROM hosted_room_links WHERE room_id = ? AND member_id = ?",
                arrayOf(roomId, memberId)
            )
            check.use {
                return it.moveToFirst() && it.getString(0) == status
            }
        }
    }

    /** Asal `delete_room_link_records` — ek room ke saare peer routes hatao. */
    fun deleteRoomLinkRecords(roomId: String): Int {
        synchronized(lock) {
            val cursor = db.rawQuery(
                "SELECT COUNT(*) FROM hosted_room_links WHERE room_id = ?",
                arrayOf(roomId)
            )
            val count = cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
            db.execSQL(
                "DELETE FROM hosted_room_links WHERE room_id = ?",
                arrayOf<Any?>(roomId)
            )
            return count
        }
    }
}
