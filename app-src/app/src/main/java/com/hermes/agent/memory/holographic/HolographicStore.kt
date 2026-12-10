package com.hermes.agent.memory.holographic

import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.locks.ReentrantLock

/**
 * Ek fact ki pankti (asal facts table ki row ka roop).
 * [hrrVector] sirf retrieval ke andar istemal hota hai —
 * bahari JSON me kabhi nahi jata (asal bhi use pop karta hai).
 */
data class FactRecord(
    val factId: Long,
    val content: String,
    val category: String,
    val tags: String,
    val trustScore: Double,
    val retrievalCount: Long,
    val helpfulCount: Long,
    val createdAt: String?,
    val updatedAt: String?,
    val hrrVector: ByteArray? = null
) {
    // ByteArray wale data class ka equals/hashCode array identity
    // par rehta hai — yaha jaan-bujh kar default hi rakha hai,
    // kyunki FactRecord ki tulna kahin hoti hi nahi.
}

/** record_feedback ka natija (asal dict ka roop). */
data class FeedbackResult(
    val factId: Long,
    val oldTrust: Double,
    val newTrust: Double,
    val helpfulCount: Long
)

/**
 * SQLite-backed fact store — entity resolution + trust scoring.
 *
 * Asal roop: `plugins/memory/holographic/store.py` ka
 * `MemoryStore`. Apni alag SQLite file (default
 * `memory_store.db`) — Room ke session DB se bilkul alag,
 * isliye Room schema version par koi asar nahi. Schema hu-ba-hu
 * wahi hai: facts / entities / fact_entities / memory_banks +
 * facts_fts (FTS5, external content) + teen sync triggers.
 *
 * Process-wide shared connection registry (asal design):
 * SQLite ek samay par ek writer deta hai aur kai providers ek
 * process me rehte hain (main agent + delegate subagents),
 * isliye ek hi DB path ke saare instances EK connection aur EK
 * re-entrant lock baant-te hain — "database is locked" namumkin.
 * Refcounted: ek instance ka close() connection tabhi band
 * karta hai jab aakhri holder chhode.
 */
class HolographicStore(
    dbPath: File,
    val defaultTrust: Double = 0.5,
    val hrrDim: Int = 1024
) {

    /** Ek shared connection ki haalat (asal `_shared` entry). */
    private class SharedEntry(val db: SQLiteDatabase) {
        val lock = ReentrantLock()
        var refs: Int = 0
        var ready: Boolean = false

        /** Is phone ke SQLite me fts5 module hai ya nahi (initDb probe). */
        var ftsAvailable: Boolean = false
    }

    private val key: String
    private val entry: SharedEntry

    @Volatile
    private var closed: Boolean = false

    private val db: SQLiteDatabase
        get() = entry.db

    init {
        val parent = dbPath.parentFile
        if (parent != null) parent.mkdirs()
        key = try {
            dbPath.canonicalPath
        } catch (e: Exception) {
            dbPath.absolutePath
        }
        synchronized(SHARED_GUARD) {
            val existing = SHARED[key]
            entry = if (existing != null) {
                existing
            } else {
                val opened = SQLiteDatabase.openOrCreateDatabase(dbPath, null)
                // WAL — asal apply_wal_with_fallback ka Android roop;
                // na chale toh default journal se kaam chalta hai.
                try {
                    opened.enableWriteAheadLogging()
                } catch (e: Exception) {
                    // Chup — journal mode purana rahega, store chalega.
                }
                val created = SharedEntry(opened)
                SHARED[key] = created
                created
            }
            entry.refs += 1
        }
        entry.lock.lock()
        try {
            if (!entry.ready) {
                initDb()
                entry.ready = true
            }
        } finally {
            entry.lock.unlock()
        }
    }

    /** Schema banao (ek baar per shared connection) + purane DBs me hrr_vector jodo. */
    private fun initDb() {
        for (statement in SCHEMA_STATEMENTS) {
            db.execSQL(statement)
        }
        // FTS5 hissa OPTIONAL hai — kuch OEM SQLite me fts5
        // module hi nahi hota. Waha facts/entities/banks aam
        // tables se chalte hain aur khoj LIKE se hoti hai
        // (ftsMatchRows). FTS ki galti store khulna kabhi
        // nahi rokegi.
        entry.ftsAvailable = try {
            for (statement in FTS_SCHEMA_STATEMENTS) {
                db.execSQL(statement)
            }
            true
        } catch (e: Exception) {
            false
        }
        val columns = HashSet<String>()
        db.rawQuery("PRAGMA table_info(facts)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) columns += cursor.getString(nameIdx)
            }
        }
        if ("hrr_vector" !in columns) {
            db.execSQL("ALTER TABLE facts ADD COLUMN hrr_vector BLOB")
        }
    }

    // ------------------------------------------------------------------
    // Likhaai (saari entry.lock ke andar, ek transaction per method —
    // asal autocommit + per-write commit ka Android roop).
    // ------------------------------------------------------------------

    /**
     * Fact jodo aur uska fact_id do; duplicate content (UNIQUE)
     * par maujooda fact_id bina chhue wapas (asal vyavhaar).
     * Entities link hoti hain aur category bank banta hai.
     */
    fun addFact(content: String, category: String = "general", tags: String = ""): Long {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("content must not be empty")
        entry.lock.lock()
        try {
            db.beginTransaction()
            try {
                val stmt = db.compileStatement(
                    "INSERT INTO facts (content, category, tags, trust_score) VALUES (?, ?, ?, ?)"
                )
                stmt.bindString(1, trimmed)
                stmt.bindString(2, category)
                stmt.bindString(3, tags)
                stmt.bindDouble(4, defaultTrust)
                val newId = try {
                    stmt.executeInsert()
                } catch (e: SQLiteConstraintException) {
                    -1L
                }
                stmt.close()
                if (newId == -1L) {
                    val existingId = queryFactIdByContent(trimmed)
                    if (existingId != null) {
                        db.setTransactionSuccessful()
                        return existingId
                    }
                    throw SQLiteConstraintException("add_fact constraint failed for unknown reason")
                }
                linkEntities(newId, trimmed)
                computeHrrVector(newId, trimmed)
                rebuildBank(category)
                db.setTransactionSuccessful()
                return newId
            } finally {
                db.endTransaction()
            }
        } finally {
            entry.lock.unlock()
        }
    }

    /**
     * Aanshik update (trust [0, 1] me bandha). Row ho toh true.
     * Content badle toh entities dobara link + HRR vector dobara.
     */
    fun updateFact(
        factId: Long,
        content: String? = null,
        trustDelta: Double? = null,
        tags: String? = null,
        category: String? = null
    ): Boolean {
        entry.lock.lock()
        try {
            val row = queryTrustRow(factId) ?: return false
            val changes = LinkedHashMap<String, Any>()
            if (content != null) changes["content"] = content.trim()
            if (tags != null) changes["tags"] = tags
            if (category != null) changes["category"] = category
            if (trustDelta != null) changes["trust_score"] = clampTrust(row.second + trustDelta)
            db.beginTransaction()
            try {
                val assignments = StringBuilder("updated_at = CURRENT_TIMESTAMP")
                val args = ArrayList<Any>()
                for ((column, value) in changes) {
                    assignments.append(", ").append(column).append(" = ?")
                    args += value
                }
                args += factId
                db.execSQL("UPDATE facts SET $assignments WHERE fact_id = ?", args.toTypedArray())
                if (content != null) {
                    db.execSQL("DELETE FROM fact_entities WHERE fact_id = ?", arrayOf<Any>(factId))
                    linkEntities(factId, content)
                    computeHrrVector(factId, content)
                }
                val bankCategory = category ?: queryCategory(factId) ?: "general"
                rebuildBank(bankCategory)
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        } finally {
            entry.lock.unlock()
        }
    }

    /** Fact aur uske entity links hatao. Row ho toh true. */
    fun removeFact(factId: Long): Boolean {
        entry.lock.lock()
        try {
            val category = queryCategory(factId) ?: return false
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM fact_entities WHERE fact_id = ?", arrayOf<Any>(factId))
                db.execSQL("DELETE FROM facts WHERE fact_id = ?", arrayOf<Any>(factId))
                rebuildBank(category)
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        } finally {
            entry.lock.unlock()
        }
    }

    /** Facts ki soochi — trust ke utarte kram me, category/min-trust chhaant ke saath. */
    fun listFacts(category: String? = null, minTrust: Double = 0.0, limit: Int = 50): List<FactRecord> {
        val categoryClause = if (category != null) "AND category = ? " else ""
        val args = ArrayList<String>()
        args += minTrust.toString()
        if (category != null) args += category
        val sql = "SELECT fact_id, content, category, tags, trust_score, retrieval_count, helpful_count, " +
            "created_at, updated_at FROM facts WHERE trust_score >= ? " + categoryClause +
            "ORDER BY trust_score DESC LIMIT " + limit
        return queryFacts(sql, args.toTypedArray(), includeVector = false)
    }

    /**
     * Trust ko asaman roop se badlo: helpful -> +0.05 aur
     * helpful_count += 1; unhelpful -> -0.10. Agyaat fact_id
     * par [NoSuchElementException] (asal KeyError ka roop).
     */
    fun recordFeedback(factId: Long, helpful: Boolean): FeedbackResult {
        entry.lock.lock()
        try {
            val row = queryTrustRow(factId)
                ?: throw NoSuchElementException("fact_id $factId not found")
            val oldTrust = row.second
            val helpfulCount = row.third
            val newTrust = clampTrust(oldTrust + (if (helpful) HELPFUL_DELTA else UNHELPFUL_DELTA))
            val increment = if (helpful) 1L else 0L
            db.beginTransaction()
            try {
                db.execSQL(
                    "UPDATE facts SET trust_score = ?, helpful_count = helpful_count + ?, " +
                        "updated_at = CURRENT_TIMESTAMP WHERE fact_id = ?",
                    arrayOf<Any>(newTrust, increment, factId)
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return FeedbackResult(factId, oldTrust, newTrust, helpfulCount + increment)
        } finally {
            entry.lock.unlock()
        }
    }

    /** Kul facts ki ginati (system prompt block ke liye). */
    fun factCount(): Int {
        db.rawQuery("SELECT COUNT(*) FROM facts", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    // ------------------------------------------------------------------
    // Retrieval ke liye padhai (asal retriever seedha _conn istemal
    // karta tha — yaha wahi sawaal store ke tariqo se jate hain).
    // ------------------------------------------------------------------

    /**
     * FTS5 MATCH wale ummeedvaar + unka raw rank (retriever use
     * [0, 1] me badalta hai). MATCH ki gadbad par exception —
     * bulane wala (retriever) use nigal kar khaali deta hai,
     * asal ki tarah.
     */
    fun ftsMatchRows(
        matchQuery: String,
        category: String?,
        minTrust: Double,
        limit: Int
    ): List<Pair<FactRecord, Double>> {
        // fts5 module na ho toh LIKE khoj — wahi shape, rank
        // sabka -1.0 (retriever use max se normalize karta hai).
        if (!entry.ftsAvailable) {
            return likeMatchRows(matchQuery, category, minTrust, limit)
        }
        val categoryClause = if (category != null) "AND f.category = ? " else ""
        val args = ArrayList<String>()
        args += matchQuery
        if (category != null) args += category
        args += minTrust.toString()
        val sql = "SELECT f.fact_id, f.content, f.category, f.tags, f.trust_score, " +
            "f.retrieval_count, f.helpful_count, f.created_at, f.updated_at, f.hrr_vector, " +
            "facts_fts.rank AS fts_rank_raw FROM facts_fts JOIN facts f ON f.fact_id = facts_fts.rowid " +
            "WHERE facts_fts MATCH ? " + categoryClause +
            "AND f.trust_score >= ? ORDER BY facts_fts.rank LIMIT " + limit
        val out = ArrayList<Pair<FactRecord, Double>>()
        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                out += factFromCursor(cursor, includeVector = true) to cursor.getDouble(
                    cursor.getColumnIndexOrThrow("fts_rank_raw")
                )
            }
        }
        return out
    }

    /**
     * LIKE khoj — fts5 module na ho tab ka rasta. MATCH query ke
     * shabdon (operators/quotes hatakar) me se koi bhi content
     * ya tags me mile toh fact ummeedvaar hai.
     */
    private fun likeMatchRows(
        matchQuery: String,
        category: String?,
        minTrust: Double,
        limit: Int
    ): List<Pair<FactRecord, Double>> {
        val terms = matchQuery.split(Regex("\\s+"))
            .map { it.trim('"', '*', '(', ')') }
            .filter { it.isNotEmpty() && it.uppercase() !in setOf("AND", "OR", "NOT") }
        if (terms.isEmpty() || limit <= 0) return emptyList()
        val sql = StringBuilder(
            "SELECT fact_id, content, category, tags, trust_score, " +
                "retrieval_count, helpful_count, created_at, updated_at, hrr_vector " +
                "FROM facts WHERE trust_score >= ? "
        )
        val args = ArrayList<String>()
        args += minTrust.toString()
        if (category != null) {
            sql.append("AND category = ? ")
            args += category
        }
        sql.append("AND (")
        terms.forEachIndexed { index, term ->
            if (index > 0) sql.append(" OR ")
            val escaped = term
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
            sql.append("(content LIKE ? ESCAPE '\\' OR tags LIKE ? ESCAPE '\\')")
            args += "%$escaped%"
            args += "%$escaped%"
        }
        sql.append(") ORDER BY trust_score DESC LIMIT ").append(limit)
        val out = ArrayList<Pair<FactRecord, Double>>()
        db.rawQuery(sql.toString(), args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                out += factFromCursor(cursor, includeVector = true) to -1.0
            }
        }
        return out
    }

    /** HRR vector wale saare facts (chahe toh category ke). */
    fun vectorRows(category: String?): List<FactRecord> {
        val where = StringBuilder("WHERE hrr_vector IS NOT NULL")
        val args = ArrayList<String>()
        if (category != null) {
            where.append(" AND category = ?")
            args += category
        }
        val sql = "SELECT fact_id, content, category, tags, trust_score, retrieval_count, " +
            "helpful_count, created_at, updated_at, hrr_vector FROM facts " + where
        return queryFacts(sql, args.toTypedArray(), includeVector = true)
    }

    /** Category bank ka vector blob (na ho toh null). */
    fun bankVector(category: String): ByteArray? {
        db.rawQuery(
            "SELECT vector FROM memory_banks WHERE bank_name = ?",
            arrayOf("cat:$category")
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getBlob(0) else null
        }
    }

    /** Ek fact se jude entity naam (asal _ENTITY_NAMES_SQL). */
    fun entityNamesForFact(factId: Long): List<String> {
        val out = ArrayList<String>()
        db.rawQuery(ENTITY_NAMES_SQL, arrayOf(factId.toString())).use { cursor ->
            while (cursor.moveToNext()) out += cursor.getString(0)
        }
        return out
    }

    // ------------------------------------------------------------------
    // Andar ke hisse
    // ------------------------------------------------------------------

    private fun queryFacts(sql: String, args: Array<String>, includeVector: Boolean): List<FactRecord> {
        val out = ArrayList<FactRecord>()
        db.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) out += factFromCursor(cursor, includeVector)
        }
        return out
    }

    private fun factFromCursor(cursor: Cursor, includeVector: Boolean): FactRecord {
        fun string(name: String): String? {
            val idx = cursor.getColumnIndex(name)
            return if (idx < 0 || cursor.isNull(idx)) null else cursor.getString(idx)
        }
        fun long(name: String): Long {
            val idx = cursor.getColumnIndex(name)
            return if (idx < 0 || cursor.isNull(idx)) 0L else cursor.getLong(idx)
        }
        fun double(name: String): Double {
            val idx = cursor.getColumnIndex(name)
            return if (idx < 0 || cursor.isNull(idx)) 0.0 else cursor.getDouble(idx)
        }
        val vector = if (includeVector) {
            val idx = cursor.getColumnIndex("hrr_vector")
            if (idx < 0 || cursor.isNull(idx)) null else cursor.getBlob(idx)
        } else {
            null
        }
        return FactRecord(
            factId = long("fact_id"),
            content = string("content") ?: "",
            category = string("category") ?: "general",
            tags = string("tags") ?: "",
            trustScore = double("trust_score"),
            retrievalCount = long("retrieval_count"),
            helpfulCount = long("helpful_count"),
            createdAt = string("created_at"),
            updatedAt = string("updated_at"),
            hrrVector = vector
        )
    }

    private fun queryFactIdByContent(content: String): Long? {
        db.rawQuery("SELECT fact_id FROM facts WHERE content = ?", arrayOf(content)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }

    /** (fact_id, trust_score, helpful_count) — na mile toh null. */
    private fun queryTrustRow(factId: Long): Triple<Long, Double, Long>? {
        db.rawQuery(
            "SELECT fact_id, trust_score, helpful_count FROM facts WHERE fact_id = ?",
            arrayOf(factId.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return Triple(cursor.getLong(0), cursor.getDouble(1), cursor.getLong(2))
        }
    }

    private fun queryCategory(factId: Long): String? {
        db.rawQuery("SELECT category FROM facts WHERE fact_id = ?", arrayOf(factId.toString())).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    /**
     * Regex entity candidates — kram: bade-akshar wale kai-shabd
     * naam, double-quoted, single-quoted, phir "X aka Y" (dono
     * taraf). Case-insensitive dedupe, pehle-dikha roop bachta hai.
     */
    fun extractEntities(text: String): List<String> {
        val raw = ArrayList<String>()
        for (pattern in SINGLE_ENTITY_PATTERNS) {
            for (match in pattern.findAll(text)) {
                raw += match.groupValues[1]
            }
        }
        for (match in RE_AKA.findAll(text)) {
            raw += match.groupValues[1]
            raw += match.groupValues[2]
        }
        val uniq = LinkedHashMap<String, String>()
        for (name in raw) {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) continue
            val k = trimmed.lowercase()
            if (k !in uniq) uniq[k] = trimmed
        }
        return uniq.values.toList()
    }

    /** Content se entities nikalo, resolve/create karo, fact se jodo. */
    private fun linkEntities(factId: Long, content: String) {
        for (name in extractEntities(content)) {
            db.execSQL(
                "INSERT OR IGNORE INTO fact_entities (fact_id, entity_id) VALUES (?, ?)",
                arrayOf<Any>(factId, resolveEntity(name))
            )
        }
    }

    /**
     * Entity resolution: pehle exact name (LIKE — SQLite me
     * ASCII case-insensitive), phir aliases (comma se ghira
     * poora alias), na mile toh naya entity.
     */
    private fun resolveEntity(name: String): Long {
        for (sql in ENTITY_LOOKUPS) {
            db.rawQuery(sql, arrayOf(name)).use { cursor ->
                if (cursor.moveToFirst()) return cursor.getLong(0)
            }
        }
        val stmt = db.compileStatement("INSERT INTO entities (name) VALUES (?)")
        stmt.bindString(1, name)
        val id = stmt.executeInsert()
        stmt.close()
        return id
    }

    /** Fact ka HRR vector banao aur rakho (linked entities roles me). */
    private fun computeHrrVector(factId: Long, content: String) {
        val entities = entityNamesForFact(factId)
        val blob = Hrr.phasesToBytes(Hrr.encodeFact(content, entities, hrrDim))
        db.execSQL("UPDATE facts SET hrr_vector = ? WHERE fact_id = ?", arrayOf<Any>(blob, factId))
    }

    /** Category bank ka poora dobara-nirmaan us category ke saare fact vectors se. */
    private fun rebuildBank(category: String) {
        val bankName = "cat:$category"
        val rows = ArrayList<ByteArray>()
        db.rawQuery(
            "SELECT hrr_vector FROM facts WHERE category = ? AND hrr_vector IS NOT NULL",
            arrayOf(category)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                if (!cursor.isNull(0)) rows += cursor.getBlob(0)
            }
        }
        if (rows.isEmpty()) {
            db.execSQL("DELETE FROM memory_banks WHERE bank_name = ?", arrayOf<Any>(bankName))
            return
        }
        val bankVector = Hrr.bundle(*Array(rows.size) { i -> Hrr.bytesToPhases(rows[i], hrrDim) })
        Hrr.snrEstimate(hrrDim, rows.size)
        // INSERT OR REPLACE — purane Android SQLite par UPSERT
        // (ON CONFLICT DO UPDATE) uplabdh nahi; bank_id ka koi
        // hawala kahin nahi, isliye replace hu-ba-hu barabar hai.
        db.execSQL(
            "INSERT OR REPLACE INTO memory_banks (bank_name, vector, dim, fact_count, updated_at) " +
                "VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)",
            arrayOf<Any>(bankName, Hrr.phasesToBytes(bankVector), hrrDim, rows.size)
        )
    }

    /**
     * Is instance ka hawala chhodo; connection aakhri holder ke
     * saath band hota hai. Dobara bulane par kuch nahi hota.
     */
    fun close() {
        synchronized(SHARED_GUARD) {
            if (closed) return
            closed = true
            entry.refs -= 1
            if (entry.refs <= 0) {
                try {
                    entry.db.close()
                } finally {
                    // Sirf APNA entry hatao — release ke baad usi
                    // path par naya entry ban chuka ho sakta hai.
                    if (SHARED[key] === entry) SHARED.remove(key)
                }
            }
        }
    }

    companion object {
        private const val HELPFUL_DELTA = 0.05
        private const val UNHELPFUL_DELTA = -0.10

        private val SHARED_GUARD = Any()
        private val SHARED = HashMap<String, SharedEntry>()

        private const val ENTITY_NAMES_SQL =
            "SELECT e.name FROM entities e JOIN fact_entities fe ON fe.entity_id = e.entity_id WHERE fe.fact_id = ?"

        /** Lookup kram: exact name, phir aliases (asal _ENTITY_LOOKUPS). */
        private val ENTITY_LOOKUPS = arrayOf(
            "SELECT entity_id FROM entities WHERE name LIKE ?",
            "SELECT entity_id FROM entities WHERE ',' || aliases || ',' LIKE '%,' || ? || ',%'"
        )

        private val SINGLE_ENTITY_PATTERNS = arrayOf(
            Regex("""\b([A-Z][a-z]+(?:\s+[A-Z][a-z]+)+)\b"""),
            Regex("\"([^\"]+)\""),
            Regex("'([^']+)'")
        )

        private val RE_AKA = Regex(
            """(\w+(?:\s+\w+)*)\s+(?:aka|also known as)\s+(\w+(?:\s+\w+)*)""",
            RegexOption.IGNORE_CASE
        )

        /** Asal _SCHEMA — har statement alag (Android execSQL ek samay par ek statement leta hai). */
        private val SCHEMA_STATEMENTS = arrayOf(
            """
            CREATE TABLE IF NOT EXISTS facts (
                fact_id         INTEGER PRIMARY KEY AUTOINCREMENT,
                content         TEXT NOT NULL UNIQUE,
                category        TEXT DEFAULT 'general',
                tags            TEXT DEFAULT '',
                trust_score     REAL DEFAULT 0.5,
                retrieval_count INTEGER DEFAULT 0,
                helpful_count   INTEGER DEFAULT 0,
                created_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                updated_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                hrr_vector      BLOB
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS entities (
                entity_id   INTEGER PRIMARY KEY AUTOINCREMENT,
                name        TEXT NOT NULL,
                entity_type TEXT DEFAULT 'unknown',
                aliases     TEXT DEFAULT '',
                created_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS fact_entities (
                fact_id   INTEGER REFERENCES facts(fact_id),
                entity_id INTEGER REFERENCES entities(entity_id),
                PRIMARY KEY (fact_id, entity_id)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_facts_trust    ON facts(trust_score DESC)",
            "CREATE INDEX IF NOT EXISTS idx_facts_category ON facts(category)",
            "CREATE INDEX IF NOT EXISTS idx_entities_name  ON entities(name)",
            """
            CREATE TABLE IF NOT EXISTS memory_banks (
                bank_id    INTEGER PRIMARY KEY AUTOINCREMENT,
                bank_name  TEXT NOT NULL UNIQUE,
                vector     BLOB NOT NULL,
                dim        INTEGER NOT NULL,
                fact_count INTEGER DEFAULT 0,
                updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent()
        )

        /** FTS5 hissa — optional, module na ho toh chhoot jata hai (initDb). */
        private val FTS_SCHEMA_STATEMENTS = arrayOf(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS facts_fts
                USING fts5(content, tags, content=facts, content_rowid=fact_id)
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS facts_ai AFTER INSERT ON facts BEGIN
                INSERT INTO facts_fts(rowid, content, tags)
                    VALUES (new.fact_id, new.content, new.tags);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS facts_ad AFTER DELETE ON facts BEGIN
                INSERT INTO facts_fts(facts_fts, rowid, content, tags)
                    VALUES ('delete', old.fact_id, old.content, old.tags);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS facts_au AFTER UPDATE ON facts BEGIN
                INSERT INTO facts_fts(facts_fts, rowid, content, tags)
                    VALUES ('delete', old.fact_id, old.content, old.tags);
                INSERT INTO facts_fts(rowid, content, tags)
                    VALUES (new.fact_id, new.content, new.tags);
            END
            """.trimIndent(),
        )

        /** Trust ko [0, 1] me bandho (asal _clamp_trust). */
        fun clampTrust(value: Double): Double = value.coerceIn(0.0, 1.0)
    }
}
