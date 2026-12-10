package com.hermes.agent.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Gateway routing / heartbeats / session turn leases wali tables —
 * PARITY_LIST §2 ki aakhri 🚫 line ka Android roop.
 *
 * Asal roop: `hermes_state_gateway.py` (SessionGatewayMixin — routing
 * index, heartbeats, hygiene streaks) aur `hermes_state_compression.py`
 * (SessionCompressionMixin — session turn leases) +
 * `hermes_state_common.py` ka SCHEMA_SQL (chaaron tables) +
 * `hermes_state_pidns.py` (holder pid-namespace niyam) +
 * `tui_gateway/session_reaper.py` (backend heartbeat refresher).
 *
 * Asal duniya me yeh tables kai processon ke beech kaam aati hain:
 * gateway / serve / tui_gateway process ek hi state.db share karte
 * hain — routing index batata hai kaunsi chat (session_key) kis
 * session ki hai, heartbeat batata hai kaunsa backend abhi zinda hai
 * (taaki startup sweep kisi zinda backend ke sessions na kaate), aur
 * turn lease ek conversation par ek samay me ek hi process ko turn
 * chalane deta hai.
 *
 * Android roop ke niyam (pakka):
 * - **Tables hu-ba-hu wahi** — `gateway_routing`,
 *   `gateway_heartbeats`, `session_turn_leases`,
 *   `gateway_hygiene_state`: column naam aur PRIMARY KEY asal
 *   SCHEMA_SQL jaise (snake_case — yeh Room entities nahi hain,
 *   Telegram topic tables ki tarah out-of-band hain). Store apni
 *   tables khud banata hai (CREATE TABLE IF NOT EXISTS, pehle
 *   istemal par) — Room schema v1 nahi badla.
 * - **Seam** — `GatewayStateDb`: production me SessionDB wala
 *   SupportSQLiteDatabase seam (TelegramTopicDb jaisa, wiring step
 *   me judega); jaanch me sqlite-jdbc. Store khud Android-import-free
 *   hai (kotlinc + JDBC se oracle-test hota hai).
 * - **Ghaadi injectable hai** — `nowSeconds` / `monotonicSeconds` /
 *   `sleepSeconds` (default asli waqt); jaanch me fake clock, koi
 *   asli neend (sleep) nahi.
 * - **Process probe seam hai** — `GatewayProcessProbe`: asal
 *   dead-PID reclaim sirf tab hota hai jab holder ka `pid=` isi
 *   pid-namespace ka ho aur woh pid sachmuch mar chuka ho (asal
 *   STRICT niyam: unstamped / videshi-namespace holder kabhi probe
 *   nahi hota, TTL par chhod diya jata hai; apna pid kabhi dead
 *   nahi). Default probe `ConservativeGatewayProcessProbe` hai —
 *   koi pid dead nahi kehta, isliye bina wiring ke lease hamesha
 *   TTL par hi chhut-ta hai (asal ka "shak ho toh lease rakho"
 *   wala surakshit raasta). Android wiring `android.os.Process`
 *   aur /proc se asal probe degi.
 * - **Sessions-table wale hisse yaha NAHI hain** — asal mixin ke
 *   `record_gateway_session_peer`, peer recovery
 *   (`find_latest_gateway_session_for_peer`), orphan adoption aur
 *   never-active prune sessions ke `session_key` / `chat_id` /
 *   `thread_id` / `origin_json` columns par khade hain, jo is app
 *   ki Room `sessions` table me hain hi nahi. Woh schema kadam
 *   alag hai; yaha sirf woh tables hain jo apne aap me poori hain.
 *   Koi nakli peer/recovery vyavhaar nahi banaya gaya.
 * - Koi API key / token yaha nahi — sirf local SQLite state hai.
 */

/** Gateway state tables ke liye DB seam (Room / JDBC dono). */
interface GatewayStateDb {
    fun execSql(sql: String, args: Array<out Any?> = emptyArray())
    /** INSERT/UPDATE/DELETE chalao; badli hui rows ki ginati lauta do. */
    fun execUpdate(sql: String, args: Array<out Any?> = emptyArray()): Int
    fun queryOne(sql: String, args: Array<out Any?> = emptyArray()): Map<String, Any?>?
    fun queryAll(sql: String, args: Array<out Any?> = emptyArray()): List<Map<String, Any?>>
    /** `block` ko ek write transaction (BEGIN IMMEDIATE + COMMIT) me chalao; natija lauta do. */
    fun <T> write(block: (GatewayStateDb) -> T): T
}

/** DB galti — production seam SQLiteException ko isme lapet-ta hai (TelegramDbError jaisa). */
class GatewayDbError(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** `gateway_heartbeats` ki ek row (asal `list_backend_heartbeats` ke dict jaisi). */
data class GatewayHeartbeatRow(
    val backendId: String,
    val pid: Int,
    val startedAt: Double,
    val lastHeartbeat: Double,
    val profile: String,
    val host: String
)

/**
 * Is process ki pid-namespace pehchan (asal `LocalPidNamespace`):
 * `supported` false = platform par namespace pehchan hai hi nahi;
 * `supported` true + `id` null = lookup fail hua (anjaan adhikaar
 * adhikaar nahi hota).
 */
data class GatewayPidNamespace(val id: String?, val supported: Boolean)

/**
 * Process probe seam — lease holder ke `pid=` ki jaanch ke liye.
 * Har jawab me shak ka fayda lease ko: `pidExists` shak par true
 * (zinda) lautaaye, taaki galti se kisi zinda holder ki lease na
 * chheen li jaye (asal: "PID reuse must never steal a live lease;
 * a wrongly-kept one self-heals").
 */
interface GatewayProcessProbe {
    /** Is process ka pid; na pata ho toh -1 (koi holder pid isse kabhi barabar nahi). */
    fun ownPid(): Int
    /** Sachmuch maujood hai? Shak ho toh true. */
    fun pidExists(pid: Int): Boolean
    /** Is process ki pid-namespace pehchan. */
    fun pidNamespace(): GatewayPidNamespace
}

/**
 * Bina wiring wala surakshit probe: koi pid kabhi dead nahi,
 * namespace pehchan uplabdh nahi. Natija — dead-PID reclaim kabhi
 * nahi hota, lease sirf TTL expiry par chhut-ti hai (asal STRICT
 * niyam ka sabse surakshit roop).
 */
object ConservativeGatewayProcessProbe : GatewayProcessProbe {
    override fun ownPid(): Int = -1
    override fun pidExists(pid: Int): Boolean = true
    override fun pidNamespace(): GatewayPidNamespace = GatewayPidNamespace(null, false)
}

class GatewayStateStore(
    private val db: GatewayStateDb,
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
    private val processProbe: GatewayProcessProbe = ConservativeGatewayProcessProbe,
    private val monotonicSeconds: () -> Double = { System.nanoTime() / 1_000_000_000.0 },
    private val sleepSeconds: (Double) -> Unit = { seconds ->
        if (seconds > 0.0) Thread.sleep((seconds * 1000.0).toLong())
    }
) {
    @Volatile
    private var schemaEnsured = false

    /** Chaaron tables + lease index banao (idempotent — pehle istemal par ek baar). */
    fun ensureSchema() {
        if (schemaEnsured) return
        synchronized(this) {
            if (schemaEnsured) return
            db.execSql(ROUTING_DDL)
            db.execSql(HEARTBEATS_DDL)
            db.execSql(HYGIENE_DDL)
            db.execSql(TURN_LEASES_DDL)
            db.execSql(TURN_LEASES_INDEX_DDL)
            schemaEnsured = true
        }
    }

    // -----------------------------------------------------------------
    // Routing index (asal save/replace/load_gateway_routing_entries)
    // -----------------------------------------------------------------

    /**
     * Ek routing entry upsert karo (session_key -> SessionEntry JSON);
     * `scope` index ko sessions_dir ke hisaab se namespace karta hai
     * taaki do store routing state share na karein. Khaali key ya
     * khaali JSON par kuch nahi hota (asal jaisa).
     */
    fun saveGatewayRoutingEntry(sessionKey: String, entryJson: String, scope: String = "") {
        if (sessionKey.isEmpty() || entryJson.isEmpty()) return
        ensureSchema()
        db.execUpdate(
            "INSERT INTO gateway_routing (scope, session_key, entry_json, updated_at) " +
                "VALUES (?, ?, ?, ?) " +
                "ON CONFLICT(scope, session_key) DO UPDATE SET " +
                "entry_json = excluded.entry_json, " +
                "updated_at = excluded.updated_at",
            arrayOf(scope, sessionKey, entryJson, nowSeconds())
        )
    }

    /**
     * Ek scope ka poora routing index ek transaction me badlo —
     * `entries` me jo key nahi hai woh hat jaati hai; doosre scope
     * untouched rehte hain. Khaali key/value wali entries asal ki
     * tarah chhod di jaati hain.
     */
    fun replaceGatewayRoutingEntries(entries: Map<String, String>, scope: String = "") {
        ensureSchema()
        val now = nowSeconds()
        db.write { w ->
            w.execUpdate("DELETE FROM gateway_routing WHERE scope = ?", arrayOf(scope))
            for ((key, value) in entries) {
                if (key.isEmpty() || value.isEmpty()) continue
                w.execUpdate(
                    "INSERT INTO gateway_routing (scope, session_key, entry_json, updated_at) " +
                        "VALUES (?, ?, ?, ?)",
                    arrayOf(scope, key, value, now)
                )
            }
        }
    }

    /** Ek scope ki saari routing entries {session_key: entry_json} ke roop me. */
    fun loadGatewayRoutingEntries(scope: String = ""): Map<String, String> {
        ensureSchema()
        val rows = db.queryAll(
            "SELECT session_key, entry_json FROM gateway_routing WHERE scope = ?",
            arrayOf(scope)
        )
        val out = LinkedHashMap<String, String>()
        for (row in rows) {
            val key = row["session_key"] as? String ?: continue
            val value = row["entry_json"] as? String ?: continue
            out[key] = value
        }
        return out
    }

    /**
     * Woh routing entry (kisi bhi scope ki) jiska maujooda maalik
     * `sessionId` hai, ya null. Id sirf `entry_json` ke andar hoti
     * hai, isliye milaan Kotlin me hota hai (asal bhi Python me
     * karta hai); kharab JSON wali rows chhod di jaati hain.
     */
    fun gatewayRoutingEntryForSession(sessionId: String): JsonObject? {
        ensureSchema()
        val rows = db.queryAll("SELECT entry_json FROM gateway_routing")
        for (row in rows) {
            val entry = parseEntryObject(row["entry_json"] as? String) ?: continue
            if ((entry["session_id"] as? JsonPrimitive)?.contentOrNull == sessionId) return entry
        }
        return null
    }

    /**
     * Woh routing rows hatao jo in session ids ki taraf ishara karti
     * hain; hatayi gayi rows ki ginati. (Asal
     * `_delete_routing_entries_for_sessions` — prune ka saathi.)
     */
    fun deleteRoutingEntriesForSessions(sessionIds: Set<String>): Int {
        if (sessionIds.isEmpty()) return 0
        ensureSchema()
        val rows = db.queryAll("SELECT scope, session_key, entry_json FROM gateway_routing")
        val doomed = mutableListOf<Pair<String, String>>()
        for (row in rows) {
            val entry = parseEntryObject(row["entry_json"] as? String) ?: continue
            val owner = (entry["session_id"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (owner in sessionIds) {
                val scope = row["scope"] as? String ?: continue
                val key = row["session_key"] as? String ?: continue
                doomed.add(scope to key)
            }
        }
        if (doomed.isEmpty()) return 0
        db.write { w ->
            for ((scope, key) in doomed) {
                w.execUpdate(
                    "DELETE FROM gateway_routing WHERE scope = ? AND session_key = ?",
                    arrayOf(scope, key)
                )
            }
        }
        return doomed.size
    }

    private fun parseEntryObject(entryJson: String?): JsonObject? {
        if (entryJson.isNullOrEmpty()) return null
        return try {
            Json.parseToJsonElement(entryJson) as? JsonObject
        } catch (e: Exception) {
            null
        }
    }

    // -----------------------------------------------------------------
    // Hygiene streaks (asal gateway_hygiene_state)
    // -----------------------------------------------------------------

    /**
     * Ek chat ki session-hygiene failure streak atomically badhao;
     * nayi streak lauta do. Khaali key par asal ki tarah 1 lauta
     * hai aur kuch likha nahi jaata.
     */
    fun incrementHygieneFailureStreak(sessionKey: String): Int {
        if (sessionKey.isEmpty()) return 1
        ensureSchema()
        return db.write { w ->
            w.execUpdate(
                "INSERT INTO gateway_hygiene_state (session_key, failure_streak) " +
                    "VALUES (?, 1) " +
                    "ON CONFLICT(session_key) DO UPDATE SET " +
                    "failure_streak = gateway_hygiene_state.failure_streak + 1",
                arrayOf(sessionKey)
            )
            val row = w.queryOne(
                "SELECT failure_streak FROM gateway_hygiene_state WHERE session_key = ?",
                arrayOf(sessionKey)
            )
            (row?.get("failure_streak") as? Number)?.toInt() ?: 0
        }
    }

    /** Ek chat ki hygiene failure streak saaf karo (khaali key = no-op). */
    fun resetHygieneFailureStreak(sessionKey: String) {
        if (sessionKey.isEmpty()) return
        ensureSchema()
        db.execUpdate("DELETE FROM gateway_hygiene_state WHERE session_key = ?", arrayOf(sessionKey))
    }

    // -----------------------------------------------------------------
    // Backend heartbeats (asal gateway_heartbeats)
    // -----------------------------------------------------------------

    /**
     * Is backend ki liveness row upsert karo. `backendId` poori
     * process-life ke liye stable hona chahiye (jaise
     * `profile@host:pid:nonce` — `backendIdFor` dekho) taaki respawn
     * mare hue predecessor ki heartbeat na paaye; `startedAt` is
     * process ke shuru ka samay hai. `lastHeartbeat` na diya jaye
     * toh abhi ka samay.
     */
    fun registerBackendHeartbeat(
        backendId: String,
        pid: Int,
        startedAt: Double,
        lastHeartbeat: Double? = null,
        profile: String = "",
        host: String = ""
    ) {
        if (backendId.isEmpty()) return
        ensureSchema()
        val ts = lastHeartbeat ?: nowSeconds()
        db.execUpdate(
            "INSERT INTO gateway_heartbeats (backend_id, pid, started_at, last_heartbeat, profile, host) " +
                "VALUES (?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(backend_id) DO UPDATE SET pid = excluded.pid, " +
                "started_at = excluded.started_at, last_heartbeat = excluded.last_heartbeat, " +
                "profile = excluded.profile, host = excluded.host",
            arrayOf(backendId, pid, startedAt, ts, profile, host)
        )
    }

    /**
     * Is backend ki heartbeat row hatao (band hone par); true agar
     * hati. Crash hue backend ki row baad me `pruneStaleHeartbeats`
     * saaf karta hai.
     */
    fun clearBackendHeartbeat(backendId: String): Boolean {
        if (backendId.isEmpty()) return false
        ensureSchema()
        return db.execUpdate(
            "DELETE FROM gateway_heartbeats WHERE backend_id = ?",
            arrayOf(backendId)
        ) > 0
    }

    /**
     * Staleness window se purani heartbeat rows hatao; hataye gaye
     * backend ids lauta do. `maxAgeSeconds` <= 0 par kuch nahi
     * hota. Kisi bhi process ke liye surakshit — sirf stale rows
     * chhooti hain.
     */
    fun pruneStaleHeartbeats(maxAgeSeconds: Double): List<String> {
        if (maxAgeSeconds <= 0.0) return emptyList()
        ensureSchema()
        val cutoff = nowSeconds() - maxAgeSeconds
        return db.write { w ->
            val rows = w.queryAll(
                "SELECT backend_id FROM gateway_heartbeats WHERE last_heartbeat < ?",
                arrayOf(cutoff)
            )
            val ids = rows.mapNotNull { it["backend_id"] as? String }
            if (ids.isNotEmpty()) {
                w.execUpdate(
                    "DELETE FROM gateway_heartbeats WHERE last_heartbeat < ?",
                    arrayOf(cutoff)
                )
            }
            ids
        }
    }

    /** Saari backend heartbeats ka snapshot (diagnostics/tests); taazgi ke ulta kram me. */
    fun listBackendHeartbeats(): List<GatewayHeartbeatRow> {
        ensureSchema()
        val rows = db.queryAll(
            "SELECT backend_id, pid, started_at, last_heartbeat, profile, host " +
                "FROM gateway_heartbeats ORDER BY last_heartbeat DESC"
        )
        return rows.mapNotNull { row ->
            val backendId = row["backend_id"] as? String ?: return@mapNotNull null
            GatewayHeartbeatRow(
                backendId = backendId,
                pid = (row["pid"] as? Number)?.toInt() ?: 0,
                startedAt = (row["started_at"] as? Number)?.toDouble() ?: 0.0,
                lastHeartbeat = (row["last_heartbeat"] as? Number)?.toDouble() ?: 0.0,
                profile = row["profile"] as? String ?: "",
                host = row["host"] as? String ?: ""
            )
        }
    }

    /**
     * Kya yeh heartbeat abhi zinda maani jaye (asal startup sweep ka
     * staleness niyam): aakhri heartbeat staleness window ke andar
     * hai.
     */
    fun isHeartbeatFresh(row: GatewayHeartbeatRow, stalenessSeconds: Double): Boolean =
        row.lastHeartbeat >= nowSeconds() - stalenessSeconds

    /**
     * Kya yeh backend `sessionStartedAt` par shuru hue session ka
     * maalik ho sakta hai (asal `sweep_orphaned_sessions` ka
     * ownership niyam): heartbeat taaza ho AUR backend session ke
     * shuru hone ke `graceSeconds` ke andar-andar shuru hua ho —
     * grace migrate hue backend ko dhakta hai, par PID-reuse
     * respawn ko hamesha ke liye purani rows ki hifazat nahi deta.
     */
    fun backendCouldOwnSession(
        row: GatewayHeartbeatRow,
        sessionStartedAt: Double,
        stalenessSeconds: Double,
        graceSeconds: Double
    ): Boolean =
        isHeartbeatFresh(row, stalenessSeconds) && row.startedAt <= sessionStartedAt + graceSeconds

    // -----------------------------------------------------------------
    // Session turn leases (asal session_turn_leases)
    // -----------------------------------------------------------------

    /**
     * Conversation ka lease key: compression parents ko chadh kar
     * lineage root. App ki `sessions` table ke Room columns
     * (parentSessionId / metadataJson / endReason) par chalta hai;
     * fork markers asal ki tarah metadata JSON ke `_branched_from` /
     * `_delegate_from` / `_reset_from` hain. Row na mile toh session
     * khud hi key hai (asal jaisa).
     */
    fun sessionTurnLeaseKey(sessionId: String): String {
        if (sessionId.isEmpty()) return sessionId
        ensureSchema()
        return turnLeaseKeyOn(db, sessionId)
    }

    /**
     * Ek conversation (lineage root se key) ki cross-process turn
     * lease atomically lene ki koshish. True = lease mili. Walk,
     * INSERT aur expired / dead-local-PID lease ki reclaim ek hi
     * write transaction me hoti hai (asal jaisa). DB galti par
     * `GatewayDbError` aata hai — contention par sirf false.
     */
    fun tryAcquireSessionTurnLease(
        sessionId: String,
        holder: String,
        ttlSeconds: Double = DEFAULT_TURN_LEASE_TTL_SECONDS
    ): Boolean {
        if (sessionId.isEmpty() || holder.isEmpty()) return false
        ensureSchema()
        val now = nowSeconds()
        val expiresAt = now + maxOf(0.1, ttlSeconds)
        return db.write { w ->
            // Bahut pehle expire hui rows saaf karo: bina release mare
            // holder ki row reh jaati hai aur koi doosra us conversation
            // ko kabhi dekhta hi nahi. Grace woh sabse lamba samay hai
            // jitna ek suspended holder bina refresh ke reh kar bhi
            // apni lease rakh sakta hai.
            w.execUpdate(
                "DELETE FROM session_turn_leases WHERE expires_at < ?",
                arrayOf(now - TURN_LEASE_SWEEP_GRACE_SECONDS)
            )
            val conversationId = turnLeaseKeyOn(w, sessionId)
            claimLeaseRow(w, conversationId, holder, now, expiresAt) { h, e ->
                e <= now || holderProcessIsDead(h)
            }.first
        }
    }

    /**
     * Turn lease ka intezaar karo — SQLite lock pakde bina. Lease
     * kisi aur ke paas ho toh `onWait(elapsed)` ko pehle turant aur
     * phir lagbhag har `waitNoticeIntervalSeconds` par bulaya jata
     * hai. Busy database holder nahi hota: koshish turant dobara
     * hoti hai aur `onContended` bulta hai (busy writer holder ki
     * aakhri flush ho sakti hai). `shouldAbort` true (jaise /stop)
     * par turant false. Samay ki saari ginati injected monotonic
     * clock se hai.
     */
    fun acquireSessionTurnLease(
        sessionId: String,
        holder: String,
        ttlSeconds: Double = DEFAULT_TURN_LEASE_TTL_SECONDS,
        waitSeconds: Double = DEFAULT_TURN_LEASE_WAIT_SECONDS,
        pollIntervalSeconds: Double = DEFAULT_TURN_LEASE_POLL_SECONDS,
        onWait: ((Double) -> Unit)? = null,
        waitNoticeIntervalSeconds: Double = DEFAULT_TURN_LEASE_NOTICE_SECONDS,
        shouldAbort: (() -> Boolean)? = null,
        onContended: (() -> Unit)? = null
    ): Boolean {
        val deadline = monotonicSeconds() + maxOf(0.0, waitSeconds)
        var waitStarted: Double? = null
        var lastNoticeAt: Double? = null
        val noticeEvery = maxOf(0.0, waitNoticeIntervalSeconds)
        while (true) {
            if (shouldAbort != null) {
                val abort = try {
                    shouldAbort()
                } catch (e: Exception) {
                    false
                }
                if (abort) return false
            }
            try {
                if (tryAcquireSessionTurnLease(sessionId, holder, ttlSeconds)) return true
            } catch (e: GatewayDbError) {
                // Kisi aur writer ki transaction intezaar se lambi ho
                // gayi — yeh lease holder nahi hai, isliye poll-neend
                // ya "doosra process" notice nahi; dobara koshish
                // seedha deadline se bandhi hai.
                if (!isLockError(e)) throw e
                if (onContended != null) {
                    try {
                        onContended()
                    } catch (ignored: Exception) {
                        // best-effort callback — asal bhi sirf log karta hai
                    }
                }
                if (!sleepBeforeDeadline(deadline, 0.0)) return false
                continue
            }
            val nowMono = monotonicSeconds()
            val remaining = deadline - nowMono
            if (remaining <= 0.0) return false
            if (waitStarted == null) waitStarted = nowMono
            if (onWait != null &&
                (lastNoticeAt == null || noticeEvery == 0.0 || (nowMono - lastNoticeAt) >= noticeEvery)
            ) {
                try {
                    onWait(maxOf(0.0, nowMono - waitStarted))
                } catch (ignored: Exception) {
                    // best-effort callback — asal bhi sirf log karta hai
                }
                lastNoticeAt = nowMono
            }
            sleepSeconds(minOf(maxOf(0.01, pollIntervalSeconds), remaining))
        }
    }

    /** `holder` ki turn lease ka committed `expires_at`, ya null jab woh holder hi nahi. */
    fun sessionTurnLeaseExpiresAt(sessionId: String, holder: String): Double? {
        if (sessionId.isEmpty() || holder.isEmpty()) return null
        ensureSchema()
        val conversationId = turnLeaseKeyOn(db, sessionId)
        val row = db.queryOne(
            "SELECT expires_at FROM session_turn_leases WHERE conversation_id = ? AND holder = ?",
            arrayOf(conversationId, holder)
        ) ?: return null
        return (row["expires_at"] as? Number)?.toDouble()
    }

    /**
     * Turn lease sirf tab badhao jab `holder` abhi bhi uska maalik
     * ho. Maaliki sirf holder se tay hoti hai, expires_at se nahi:
     * ek zinda maalik jiska refresher TTL se peeche reh gaya, apni
     * abhi-bekabza row ko dobara zinda kar sakta hai; kisi aur ki
     * li hui lease ko woh kabhi nahi utha sakta.
     */
    fun refreshSessionTurnLease(
        sessionId: String,
        holder: String,
        ttlSeconds: Double = DEFAULT_TURN_LEASE_TTL_SECONDS
    ): Boolean {
        if (sessionId.isEmpty() || holder.isEmpty()) return false
        ensureSchema()
        val expiresAt = nowSeconds() + maxOf(0.1, ttlSeconds)
        return db.write { w ->
            val conversationId = turnLeaseKeyOn(w, sessionId)
            w.execUpdate(
                "UPDATE session_turn_leases SET expires_at = ? " +
                    "WHERE conversation_id = ? AND holder = ?",
                arrayOf(expiresAt, conversationId, holder)
            ) > 0
        }
    }

    /** Turn lease chhodo sirf jab `holder` uska maalik ho; idempotent. */
    fun releaseSessionTurnLease(sessionId: String, holder: String) {
        if (sessionId.isEmpty() || holder.isEmpty()) return
        ensureSchema()
        db.write { w ->
            val conversationId = turnLeaseKeyOn(w, sessionId)
            w.execUpdate(
                "DELETE FROM session_turn_leases WHERE conversation_id = ? AND holder = ?",
                arrayOf(conversationId, holder)
            )
        }
    }

    /**
     * Kya is lease holder ka local PID sachmuch mar chuka hai (asal
     * `_compression_lock_holder_process_is_dead`): sirf tab true
     * jab holder me `pid=<n>` ho, woh is process ka pid na ho, pid
     * yahi ke pid-namespace se probe ho sakta ho (STRICT niyam —
     * unstamped ya videshi stamp kabhi probe nahi), aur probe use
     * gayab bataye. Har shak lease ke haq me jata hai.
     */
    fun holderProcessIsDead(holder: String): Boolean {
        val pid = holderPid(holder)
        if (pid <= 0 || pid == processProbe.ownPid()) return false
        if (!holderPidCheckable(holder)) return false
        return !processProbe.pidExists(pid)
    }

    /**
     * Kya is holder ka `pid=` yaha probe ho sakta hai (asal
     * `holder_pid_checkable`, STRICT): platform par namespace
     * pehchan na ho toh haan; stamp na ho toh nahi; apni namespace
     * pehchan fail ho toh nahi; warna stamp ka apni pehchan se
     * barabar hona zaroori.
     */
    fun holderPidCheckable(holder: String): Boolean {
        val local = processProbe.pidNamespace()
        if (!local.supported) return true
        val recorded = holderPidNamespace(holder) ?: return false
        val localId = local.id ?: return false
        return recorded == localId
    }

    // -----------------------------------------------------------------
    // Andar ke hisse
    // -----------------------------------------------------------------

    /**
     * Ek-transaction lease claim (asal `_claim_lease_row`): stale
     * holder ki row DELETE karo (`stale(holder, expires_at)`),
     * apni INSERT OR IGNORE karo, phir SELECT karke maaliki pakki
     * karo (INSERT OR IGNORE rowcount nahi deta). Natija
     * (acquired, reclaimedHolder).
     */
    private fun claimLeaseRow(
        w: GatewayStateDb,
        conversationId: String,
        holder: String,
        now: Double,
        expiresAt: Double,
        stale: (String, Double) -> Boolean
    ): Pair<Boolean, String?> {
        var reclaimedHolder: String? = null
        val row = w.queryOne(
            "SELECT holder, expires_at FROM session_turn_leases WHERE conversation_id = ?",
            arrayOf(conversationId)
        )
        if (row != null) {
            val oldHolder = row["holder"] as? String
            val oldExpires = (row["expires_at"] as? Number)?.toDouble()
            if (oldHolder != null && oldExpires != null && stale(oldHolder, oldExpires)) {
                w.execUpdate(
                    "DELETE FROM session_turn_leases WHERE conversation_id = ? AND holder = ?",
                    arrayOf(conversationId, oldHolder)
                )
                reclaimedHolder = oldHolder
            }
        }
        w.execUpdate(
            "INSERT OR IGNORE INTO session_turn_leases (conversation_id, holder, acquired_at, expires_at) " +
                "VALUES (?, ?, ?, ?)",
            arrayOf(conversationId, holder, now, expiresAt)
        )
        val owner = w.queryOne(
            "SELECT holder FROM session_turn_leases WHERE conversation_id = ?",
            arrayOf(conversationId)
        )
        val acquired = (owner?.get("holder") as? String) == holder
        return acquired to reclaimedHolder
    }

    /** Lease key walk — diye gaye DB handle par (asal `_session_turn_lease_key_on_conn`). */
    private fun turnLeaseKeyOn(dbh: GatewayStateDb, sessionId: String): String {
        fun rowOf(sid: String): Map<String, Any?>? = dbh.queryOne(
            "SELECT id, parentSessionId, source, metadataJson, endReason FROM sessions WHERE id = ?",
            arrayOf(sid)
        )
        var current = rowOf(sessionId) ?: return sessionId
        val seen = mutableSetOf(sessionId)
        while (true) {
            val parentId = (current["parentSessionId"] as? String)?.takeIf { it.isNotEmpty() }
            if (parentId == null || parentId in seen || isExplicitForkChildRow(current, includeReset = true)) {
                break
            }
            val parent = rowOf(parentId) ?: break
            if ((parent["endReason"] as? String) != "compression") break
            seen.add(parentId)
            current = parent
        }
        return (current["id"] as? String) ?: sessionId
    }

    /**
     * Kya yeh session row apne parent ki explicit fork hai (asal
     * `_is_explicit_fork_child_row`): source `tool` ho, ya metadata
     * JSON ke markers parent ki taraf ishara karein. Markers sirf
     * tab gine jaate hain jab woh `parentSessionId` se milein —
     * compression apne continuation par metadata copy karta hai,
     * isliye sirf maujoodgi se milaan galat hoga. JSON kharab ho
     * toh asal ki tarah false.
     */
    private fun isExplicitForkChildRow(row: Map<String, Any?>, includeReset: Boolean): Boolean {
        if ((row["source"] as? String) == "tool") return true
        val rawConfig = row["metadataJson"] as? String ?: return false
        val config = try {
            Json.parseToJsonElement(rawConfig) as? JsonObject
        } catch (e: Exception) {
            return false
        } ?: return false
        val markers = mutableListOf<JsonPrimitive?>(
            config["_branched_from"] as? JsonPrimitive,
            config["_delegate_from"] as? JsonPrimitive
        )
        if (includeReset) markers.add(config["_reset_from"] as? JsonPrimitive)
        val parentId = (row["parentSessionId"] as? String)?.takeIf { it.isNotEmpty() }
        return if (parentId != null) {
            markers.any { marker ->
                marker != null && marker !is JsonNull && marker.contentOrNull == parentId
            }
        } else {
            markers.any { marker -> marker != null && marker !is JsonNull }
        }
    }

    /** Deadline tak so; samay bacha ho tabhi true (asal `_sleep_before_write_retry` ka bhaav). */
    private fun sleepBeforeDeadline(deadline: Double, delaySeconds: Double): Boolean {
        val remaining = deadline - monotonicSeconds()
        if (remaining <= 0.0) return false
        if (delaySeconds > 0.0) sleepSeconds(minOf(delaySeconds, remaining))
        return true
    }

    private fun isLockError(e: GatewayDbError): Boolean {
        val message = (e.message ?: "").lowercase()
        return message.contains("locked") || message.contains("busy")
    }

    companion object {
        /** Asal SCHEMA_SQL — `gateway_routing` (hu-ba-hu). */
        const val ROUTING_DDL: String =
            "CREATE TABLE IF NOT EXISTS gateway_routing (\n" +
                "    scope TEXT NOT NULL DEFAULT '',\n" +
                "    session_key TEXT NOT NULL,\n" +
                "    entry_json TEXT NOT NULL,\n" +
                "    updated_at REAL NOT NULL,\n" +
                "    PRIMARY KEY (scope, session_key)\n" +
                ")"

        /** Asal SCHEMA_SQL — `gateway_heartbeats` (hu-ba-hu). */
        const val HEARTBEATS_DDL: String =
            "CREATE TABLE IF NOT EXISTS gateway_heartbeats (\n" +
                "    backend_id TEXT PRIMARY KEY,\n" +
                "    pid INTEGER NOT NULL,\n" +
                "    started_at REAL NOT NULL,\n" +
                "    last_heartbeat REAL NOT NULL,\n" +
                "    profile TEXT NOT NULL DEFAULT '',\n" +
                "    host TEXT NOT NULL DEFAULT ''\n" +
                ")"

        /** Asal SCHEMA_SQL — `gateway_hygiene_state` (hu-ba-hu). */
        const val HYGIENE_DDL: String =
            "CREATE TABLE IF NOT EXISTS gateway_hygiene_state (\n" +
                "    session_key TEXT PRIMARY KEY,\n" +
                "    failure_streak INTEGER NOT NULL DEFAULT 0\n" +
                ")"

        /** Asal SCHEMA_SQL — `session_turn_leases` (hu-ba-hu). */
        const val TURN_LEASES_DDL: String =
            "CREATE TABLE IF NOT EXISTS session_turn_leases (\n" +
                "    conversation_id TEXT PRIMARY KEY,\n" +
                "    holder TEXT NOT NULL,\n" +
                "    acquired_at REAL NOT NULL,\n" +
                "    expires_at REAL NOT NULL\n" +
                ")"

        /** Asal SCHEMA_SQL — turn lease expiry index. */
        const val TURN_LEASES_INDEX_DDL: String =
            "CREATE INDEX IF NOT EXISTS idx_session_turn_leases_expires ON session_turn_leases(expires_at)"

        /** Turn lease TTL ka asal default (300s — compression lock wala bhi yahi hai). */
        const val DEFAULT_TURN_LEASE_TTL_SECONDS: Double = 300.0

        /** Blocking acquire ka asal default intezaar (1800s) aur poll (1s) / notice (15s). */
        const val DEFAULT_TURN_LEASE_WAIT_SECONDS: Double = 1800.0
        const val DEFAULT_TURN_LEASE_POLL_SECONDS: Double = 1.0
        const val DEFAULT_TURN_LEASE_NOTICE_SECONDS: Double = 15.0

        /** Expire hue lease rows ki safai ka grace (asal `_TURN_LEASE_SWEEP_GRACE_S` = 86400s). */
        const val TURN_LEASE_SWEEP_GRACE_SECONDS: Double = 86400.0

        /** Backend heartbeat refresh ka asal default (60s — staleness window ke andar rehta hai). */
        const val DEFAULT_HEARTBEAT_REFRESH_SECONDS: Double = 60.0

        private val PID_TOKEN_REGEX = Regex("""(?:^|:)pid=(\d+)(?::|$)""")
        private val PIDNS_TOKEN_REGEX = Regex("""(?:^|:)pidns=(\d+)(?::|$)""")
        private val secureRandom = SecureRandom()

        /** Holder string se `pid=<n>` nikalo; na mile toh 0 (asal regex jaisa). */
        fun holderPid(holder: String): Int =
            PID_TOKEN_REGEX.find(holder)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        /** Holder string se `pidns=<n>` stamp nikalo; na mile toh null. */
        fun holderPidNamespace(holder: String): String? =
            PIDNS_TOKEN_REGEX.find(holder)?.groupValues?.get(1)

        /**
         * Is process ke liye backend id banao (asal
         * `_backend_id_for_this_process`): `profile@host:pid:nonce` —
         * pid padhne ke liye, nonce isliye taaki PID-reuse respawn
         * mare hue predecessor ki heartbeat na paa le.
         */
        fun backendIdFor(profile: String, host: String, pid: Int, nonce: String): String =
            "$profile@$host:$pid:$nonce"

        /** Naya backend nonce (asal `secrets.token_hex(4)` — 8 hex akshar). */
        fun newBackendNonce(): String {
            val bytes = ByteArray(4)
            secureRandom.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

/** Heartbeat schedule ka cancel handle. */
fun interface GatewayHeartbeatCancel {
    fun cancel()
}

/**
 * Periodic kaam chalane ka seam — production me
 * `ExecutorGatewayHeartbeatScheduler`, jaanch me haath se pump
 * hone wala fake.
 */
interface GatewayHeartbeatScheduler {
    fun scheduleEvery(intervalSeconds: Double, task: () -> Unit): GatewayHeartbeatCancel
}

/**
 * Default scheduler — ek daemon thread wala
 * ScheduledExecutorService (asal refresher ki thread
 * "hermes-gateway-heartbeat" jaisi). Fixed-delay: har refresh ke
 * baad interval ka intezaar, asal loop jaisa.
 */
class ExecutorGatewayHeartbeatScheduler : GatewayHeartbeatScheduler {
    override fun scheduleEvery(intervalSeconds: Double, task: () -> Unit): GatewayHeartbeatCancel {
        val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "hermes-gateway-heartbeat").apply { isDaemon = true }
        }
        val millis = (intervalSeconds * 1000.0).toLong().coerceAtLeast(1L)
        val future = executor.scheduleWithFixedDelay(
            {
                try {
                    task()
                } catch (ignored: Exception) {
                    // refresher best-effort hai — asal bhi sirf log karta hai
                }
            },
            millis, millis, TimeUnit.MILLISECONDS
        )
        return GatewayHeartbeatCancel {
            future.cancel(false)
            executor.shutdown()
        }
    }
}

/**
 * Is process ki backend heartbeat zinda rakhne wala (asal
 * `tui_gateway/session_reaper.py` ka refresher): `start()` pehli
 * refresh turant aur synchronously likhta hai (taaki is process ki
 * apni startup sweep use heartbeat table me dekhe), phir har
 * `refreshIntervalSeconds` par refresh hota hai; `stop()` schedule
 * rok kar apni row saaf karta hai (asal atexit clear jaisa).
 * Refresh interval <= 0 ka matlab hai: sirf ek baar register,
 * kabhi refresh nahi. Refresh ki galtiyan nigal li jaati hain —
 * heartbeat best-effort hai, gateway ka kaam isse nahi rukta.
 *
 * Android me isse foreground service (HermesService) ke
 * onCreate/onDestroy se chalana wiring step hai; `startedAt` wohi
 * samay jo process shuru hua (pehli refresh ka samay chalega —
 * asal `_gateway_started_at` bhi first-call proxy hai).
 */
class GatewayHeartbeatWriter(
    private val store: GatewayStateStore,
    val backendId: String,
    private val pid: Int,
    private val startedAt: Double,
    private val profile: String = "",
    private val host: String = "",
    private val refreshIntervalSeconds: Double = GatewayStateStore.DEFAULT_HEARTBEAT_REFRESH_SECONDS,
    private val scheduler: GatewayHeartbeatScheduler = ExecutorGatewayHeartbeatScheduler()
) {
    @Volatile
    private var started = false
    private var cancelHandle: GatewayHeartbeatCancel? = null

    /** Register karo aur (interval > 0 ho toh) refresher chalao. Dobara bulana no-op hai. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        refreshNow()
        if (refreshIntervalSeconds <= 0.0) return
        cancelHandle = scheduler.scheduleEvery(refreshIntervalSeconds) { refreshNow() }
    }

    /** Ek refresh abhi likho (galti nigal kar — best-effort). */
    fun refreshNow() {
        try {
            store.registerBackendHeartbeat(
                backendId = backendId,
                pid = pid,
                startedAt = startedAt,
                profile = profile,
                host = host
            )
        } catch (ignored: Exception) {
            // asal bhi refresh failure par sirf debug log karta hai
        }
    }

    /** Schedule roko aur apni heartbeat row saaf karo (band hone ka asal vyavhaar). */
    @Synchronized
    fun stop() {
        cancelHandle?.cancel()
        cancelHandle = null
        if (!started) return
        started = false
        try {
            store.clearBackendHeartbeat(backendId)
        } catch (ignored: Exception) {
            // band hote waqt saaf na ho toh row staleness se khud saaf hogi
        }
    }

    companion object {
        /**
         * Process ke liye writer banao — backend id taaze nonce ke
         * saath (har process-start par naya, taaki purani row se
         * takraar na ho).
         */
        fun forProcess(
            store: GatewayStateStore,
            profile: String,
            host: String,
            pid: Int,
            startedAt: Double,
            refreshIntervalSeconds: Double = GatewayStateStore.DEFAULT_HEARTBEAT_REFRESH_SECONDS,
            scheduler: GatewayHeartbeatScheduler = ExecutorGatewayHeartbeatScheduler()
        ): GatewayHeartbeatWriter = GatewayHeartbeatWriter(
            store = store,
            backendId = GatewayStateStore.backendIdFor(
                profile, host, pid, GatewayStateStore.newBackendNonce()
            ),
            pid = pid,
            startedAt = startedAt,
            profile = profile,
            host = host,
            refreshIntervalSeconds = refreshIntervalSeconds,
            scheduler = scheduler
        )
    }
}
