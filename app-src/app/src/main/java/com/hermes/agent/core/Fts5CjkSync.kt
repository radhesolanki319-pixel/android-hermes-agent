package com.hermes.agent.core

// FTS5 CJK-bigram index ki Kotlin-side wiring — asal `hermes_state_fts.py`
// (triggers + rebuild engine) aur `hermes_state_search.py` (CJK routing) ka
// Android roop. Tokenizer khud [Fts5Cjk] me hai (pre-tokenization, JNI nahi).
//
// ASAL SE FARAK (jaan-bujh kar, yahi file batati hai):
// - Asal me sync SQL TRIGGERS se hota hai (tokenizer index-time kaam karta
//   hai). Android par trigger tokenize nahi kar sakta, isliye sync yaha
//   Kotlin code se hota hai — har message likhne/mitane/badlav ki jagah
//   [Fts5CjkSync] ko bulana padta hai (SessionManager, Portability,
//   Migration, SessionsRoutes; HermesAgent ke seedhe `sessionDao`
//   inserts par bhi — waha loop ka kaam chal raha hai, isliye us file ko
//   is run me chheda nahi; chhooti rows [rebuildStep] se bhar jati hain).
// - Asal ke trigger gate wahi hain: backfill chalu ho toh (progress,
//   high_water] gap ki rows sync NAHI hoti ([isSyncableRowId]) — woh
//   chunk engine bharta hai. Stale index par sync band + stale marker.
// - Asal me trigram table bhi hoti hai (CJK miss par dusra rasta); app me
//   trigram table nahi hai (messagesFts sirf unicode61), isliye CJK miss
//   par LIKE scan hai.
// - Rebuild chunk 500 rows, id-window se (asal `_FTS_REBUILD_CHUNK_ROWS`);
//   progress marker chunk ke saath badhta hai; finish par boundary sweep
//   (docsize anti-join) + markers saaf + available=true.
//
// DB seam [CjkSyncDb] hai — production me SupportSQLiteDatabase par,
// test me sqlite-jdbc par. Is file me koi Android import nahi hai, taaki
// kotlinc + JDBC se seedha test ho sake (notes/fts5_cjk_wiring_test/).
// state_meta ki keys [Fts5Cjk] wali hain (fts_cjk_stale /
// fts_cjk_rebuild_high_water / fts_cjk_rebuild_progress).

/** [Fts5CjkSync] ke liye chhota DB seam — sirf woh SQL jo sync ko chahiye. */
interface CjkSyncDb {
    fun execSql(sql: String, args: Array<out Any?> = emptyArray())
    fun queryLong(sql: String, args: Array<out Any?> = emptyArray()): Long?
    fun queryLongs(sql: String, args: Array<out Any?> = emptyArray()): List<Long>
    fun queryRows(sql: String, args: Array<out Any?> = emptyArray()): List<CjkRow>
    fun queryString(sql: String, args: Array<out Any?> = emptyArray()): String?
}

/** Backfill ki haalat — asal `_rebuild_status` ka roop. */
data class CjkRebuildStatus(val total: Long, val indexed: Long) {
    val percent: Int get() = if (total <= 0) 100 else minOf(100, (100 * indexed / total).toInt())
}

/** Sync ke liye ek message row — MessageEntity se map karke banti hai. */
data class CjkMessageRow(
    val rowId: Long,
    val role: String,
    val content: String?,
    val toolName: String?,
    val toolCalls: String?,
) {
    fun toCjkRow(): CjkRow = Fts5Cjk.tokenizedRow(rowId, content, toolName, toolCalls)
}

class Fts5CjkSync(private val db: CjkSyncDb?) {

    /** Config gate `sessions.cjk_fts` — default ON (ConfigDefaults me `true`). */
    var enabled: Boolean = true

    /** Index serve karne layak hai ya nahi — asal `_fts_cjk_available`. */
    var available: Boolean = false
        private set

    /**
     * Table zinda hai ya nahi — sync ka gate (serving se alag: backfill
     * chalu ho toh search serve nahi hota, par gap ke BAHAR ki rows ka
     * live sync chalta hai — asal me triggers backfill ke dauraan bhi
     * lage rehte hain, sirf `_fts_cjk_available` false hota hai).
     */
    private var tableLive: Boolean = false

    /** Stale breadcrumb laga ho — sync bhi band (asal: triggers drop). */
    private var staleKnown: Boolean = false

    private var schemaEnsured: Boolean = false

    companion object {
        const val CHUNK_ROWS = 500

        private const val META_UPSERT =
            "INSERT INTO state_meta (`key`, value) VALUES (?, ?) " +
                "ON CONFLICT(`key`) DO UPDATE SET value = excluded.value"
        private const val META_DELETE = "DELETE FROM state_meta WHERE `key` = ?"
        private const val TABLE_EXISTS_SQL =
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?"
        private const val NON_TOOL_COUNT_SQL =
            "SELECT COUNT(*) FROM messages WHERE role <> 'tool'"
        private const val MAX_ID_SQL = "SELECT COALESCE(MAX(id), 0) FROM messages"
        private const val CHUNK_SELECT_SQL =
            "SELECT id, content, toolName, toolCalls FROM messages " +
                "WHERE role <> 'tool' AND id > ? AND id <= ? ORDER BY id ASC"
        private const val MISSING_SWEEP_SQL =
            "SELECT m.id, m.content, m.toolName, m.toolCalls FROM messages m " +
                "WHERE m.role <> 'tool' AND m.id > ? AND m.id <= ? " +
                "AND NOT EXISTS (SELECT 1 FROM messagesFtsCjk_docsize d WHERE d.id = m.id) " +
                "ORDER BY m.id ASC"
    }

    // ── state_meta helpers ──

    private fun getMeta(key: String): String? = try {
        db?.queryString("SELECT value FROM state_meta WHERE `key` = ?", arrayOf(key))
    } catch (e: Exception) {
        null
    }

    private fun putMeta(key: String, value: String) {
        try {
            db?.execSql(META_UPSERT, arrayOf(key, value))
        } catch (e: Exception) {
            // Purana SQLite UPSERT (ON CONFLICT DO UPDATE) nahi
            // jaanta — marker na lage toh bhi khoj/turn chalega.
            try {
                db?.execSql(
                    "INSERT OR REPLACE INTO state_meta (`key`, value) VALUES (?, ?)",
                    arrayOf(key, value)
                )
            } catch (ignored: Exception) {
            }
        }
    }

    private fun deleteMeta(key: String) {
        try {
            db?.execSql(META_DELETE, arrayOf(key))
        } catch (e: Exception) {
            // Marker na hate toh bhi koi rukawat nahi.
        }
    }

    private fun highWater(): Long? = getMeta(Fts5Cjk.HIGH_WATER_KEY)?.toLongOrNull()
    private fun progress(): Long = getMeta(Fts5Cjk.PROGRESS_KEY)?.toLongOrNull() ?: 0L

    /** Backfill ki haalat — asal `_rebuild_status("fts_cjk_rebuild")`. */
    fun rebuildStatus(): CjkRebuildStatus? {
        val hw = highWater() ?: return null
        if (hw <= 0) return null
        return CjkRebuildStatus(total = hw, indexed = progress())
    }

    // ── Schema ──

    /**
     * Schema ensure karo — asal `_ensure_fts_cjk_schema` ka Android roop.
     * Table na ho aur messages hon toh backfill markers lagte hain
     * (high_water = MAX(id), progress = 0) aur index tab tak serve nahi
     * hota jab tak [rebuildStep] use bhar na de. Stale marker ho toh bhi
     * serve nahi hota. Khaali DB: markers nahi, turant serve hota hai.
     * Idempotent hai — pehli baar ke baad dobara bulana sasta hai.
     */
    fun ensureSchema(enabled: Boolean = this.enabled) {
        this.enabled = enabled
        val database = db ?: run { available = false; return }
        if (!enabled) {
            try {
                database.execSql("DROP TABLE IF EXISTS ${Fts5Cjk.TABLE}")
            } catch (e: Exception) {
                // fts5 module hi nahi — hatane ko kuch hai bhi nahi.
            }
            putMeta(Fts5Cjk.STALE_KEY, "1")
            available = false
            tableLive = false
            staleKnown = true
            schemaEnsured = true
            return
        }
        val present = database.queryLong(TABLE_EXISTS_SQL, arrayOf(Fts5Cjk.TABLE)) != null
        try {
            database.execSql(Fts5Cjk.VIEW_SQL)
            database.execSql(Fts5Cjk.TABLE_SQL)
        } catch (e: Exception) {
            // Is phone ke SQLite me fts5 module nahi hai — CJK
            // index band, khoj LIKE se hogi (SessionManager).
            // Yeh galti message bhejna kabhi nahi rokegi.
            available = false
            tableLive = false
            schemaEnsured = true
            return
        }
        tableLive = true
        if (!present) {
            // Purana stale marker ab bekaar table ki taraf ishara karta hai.
            deleteMeta(Fts5Cjk.STALE_KEY)
            staleKnown = false
            val count = database.queryLong(NON_TOOL_COUNT_SQL) ?: 0L
            if (count > 0) {
                val hw = database.queryLong(MAX_ID_SQL) ?: 0L
                putMeta(Fts5Cjk.HIGH_WATER_KEY, hw.toString())
                putMeta(Fts5Cjk.PROGRESS_KEY, "0")
            }
        }
        if (getMeta(Fts5Cjk.STALE_KEY) != null) {
            // Gap ki lambai maloom nahi: triggers (yaha: live sync) wapas
            // nahi lagte jab tak poora rebuild na ho (asal module comment).
            available = false
            staleKnown = true
            schemaEnsured = true
            return
        }
        staleKnown = false
        available = rebuildStatus() == null
        schemaEnsured = true
    }

    /** ensureSchema kam se kam ek baar chala ho — SessionManager isse lazy bulata hai. */
    fun ensureSchemaOnce() {
        if (!schemaEnsured) ensureSchema()
    }

    // ── Sync gate ──

    /**
     * Asal trigger ka WHEN gate: backfill chalu ho toh sirf woh rows sync
     * hoti hain jo gap (progress, high_water] ke BAHAR hain — gap ki rows
     * chunk engine bharta hai.
     */
    fun isSyncableRowId(rowId: Long): Boolean {
        val hw = highWater() ?: return true
        return rowId > hw || rowId <= progress()
    }

    private fun markStale() {
        putMeta(Fts5Cjk.STALE_KEY, "1")
        staleKnown = true
        available = false
    }

    private fun canSync(role: String, rowId: Long): Boolean {
        if (!enabled || db == null || !tableLive || staleKnown) return false
        if (role == "tool") return false
        return isSyncableRowId(rowId)
    }

    // ── Live sync — har message write ki jagah se bulao ──

    /** Insert ke baad — tokenized row CJK index me. Fail-open: galti par stale. */
    fun onMessageInserted(row: CjkMessageRow) {
        if (!canSync(row.role, row.rowId)) return
        try {
            val t = row.toCjkRow()
            db?.execSql(Fts5Cjk.INSERT_SQL, arrayOf(row.rowId, t.content, t.toolName, t.toolCalls))
        } catch (e: Exception) {
            markStale()
        }
    }

    /** Hard delete ke baad — 'delete' command me PURANI tokenized values (asal trigger jaisi). */
    fun onMessageDeleted(row: CjkMessageRow) {
        if (!canSync(row.role, row.rowId)) return
        try {
            val t = row.toCjkRow()
            db?.execSql(Fts5Cjk.DELETE_SQL, arrayOf(row.rowId, t.content, t.toolName, t.toolCalls))
        } catch (e: Exception) {
            markStale()
        }
    }

    /** Content/toolName/toolCalls/role badle par — purana hatao + naya likho (asal update trigger). */
    fun onMessageUpdated(oldRow: CjkMessageRow, newRow: CjkMessageRow) {
        if (oldRow == newRow) return
        onMessageDeleted(oldRow)
        onMessageInserted(newRow)
    }

    /** Kai rows ek saath mitana (session delete) — har row ki purani values se. */
    fun onMessagesDeleted(rows: List<CjkMessageRow>) {
        for (row in rows) onMessageDeleted(row)
    }

    // ── Backfill (chunked rebuild) ──

    /**
     * Backfill ka ek chunk — asal `_rebuild_step` ka roop (id-window,
     * progress chunk ke saath badhta hai). `true` = aur kaam baaki hai.
     * Koi marker na ho toh `false` (kuch pending nahi).
     */
    fun rebuildStep(chunkRows: Int = CHUNK_ROWS): Boolean {
        val database = db ?: return false
        val hw = highWater() ?: return false
        val prog = progress()
        if (prog >= hw) {
            finishRebuild()
            return false
        }
        val upper = minOf(prog + chunkRows, hw)
        return try {
            val rows = database.queryRows(CHUNK_SELECT_SQL, arrayOf(prog, upper))
            for (row in Fts5Cjk.tokenizeBatch(rows)) {
                database.execSql(
                    Fts5Cjk.INSERT_SQL,
                    arrayOf(row.rowId, row.content, row.toolName, row.toolCalls),
                )
            }
            putMeta(Fts5Cjk.PROGRESS_KEY, upper.toString())
            if (upper < hw) true else {
                finishRebuild()
                false
            }
        } catch (e: Exception) {
            // Transient (lock) — caller retry karega (asal jaisa `return True`).
            true
        }
    }

    /**
     * Backfill khatm karo: boundary sweep (docsize anti-join — beech me
     * chhooti rows) + markers saaf + available=true (asal
     * `_fts_cjk_rebuild_finish`).
     */
    fun finishRebuild() {
        val database = db ?: return
        val hw = highWater() ?: 0L
        val prog = progress()
        try {
            val missing = database.queryRows(MISSING_SWEEP_SQL, arrayOf(prog, hw))
            for (row in Fts5Cjk.tokenizeBatch(missing)) {
                database.execSql(
                    Fts5Cjk.INSERT_SQL,
                    arrayOf(row.rowId, row.content, row.toolName, row.toolCalls),
                )
            }
        } catch (e: Exception) {
            // Sweep fail ho toh markers rehne do — agla step dobara koshish karega.
            return
        }
        deleteMeta(Fts5Cjk.HIGH_WATER_KEY)
        deleteMeta(Fts5Cjk.PROGRESS_KEY)
        deleteMeta(Fts5Cjk.STALE_KEY)
        staleKnown = false
        available = true
    }

    // ── Search ──

    /**
     * CJK table me MATCH — `matchExpression` [Fts5Cjk.buildMatchExpression]
     * se bana ho. Active rows hi, rank kram me. Session filter ho toh usi
     * session ki rows.
     */
    fun searchRowIds(matchExpression: String, sessionId: String?, limit: Int): List<Long> {
        val database = db ?: return emptyList()
        if (!available || matchExpression.isBlank() || limit <= 0) return emptyList()
        val sql = StringBuilder(
            "SELECT ${Fts5Cjk.TABLE}.rowid FROM ${Fts5Cjk.TABLE} " +
                "JOIN messages ON messages.id = ${Fts5Cjk.TABLE}.rowid " +
                "WHERE ${Fts5Cjk.TABLE} MATCH ? AND messages.active = 1 "
        )
        val args = mutableListOf<Any?>(matchExpression)
        if (sessionId != null) {
            sql.append("AND messages.sessionId = ? ")
            args.add(sessionId)
        }
        sql.append("ORDER BY rank LIMIT ?")
        args.add(limit)
        return try {
            database.queryLongs(sql.toString(), args.toTypedArray())
        } catch (e: Exception) {
            emptyList()
        }
    }
}

/**
 * CJK search routing — asal `hermes_state_search.py` ke `_is_cjk` /
 * `_contains_cjk` / `_has_lone_cjk_run` / `_strip_cjk_wildcards` /
 * `_quote_fts_tokens` ka port. Ranges wahi hain (search wale — tokenizer
 * wale `Fts5Cjk.isCjk` se thode alag: CJK Symbols 0x3000-0x303F bhi,
 * Hangul Jamo nahi, Ext B sirf 0x2A6DF tak).
 */
object Fts5CjkSearch {

    private val CJK_RANGES = arrayOf(
        0x4E00 to 0x9FFF, // Unified Ideographs
        0x3400 to 0x4DBF, // Extension A
        0x20000 to 0x2A6DF, // Extension B
        0x3000 to 0x303F, // CJK Symbols and Punctuation
        0x3040 to 0x309F, // Hiragana
        0x30A0 to 0x30FF, // Katakana
        0xAC00 to 0xD7AF, // Hangul Syllables
    )

    /** Asal `_is_cjk(cp)` — search routing wala (code-point par). */
    fun isCjk(codePoint: Int): Boolean =
        CJK_RANGES.any { (lo, hi) -> codePoint in lo..hi }

    /** Asal `_contains_cjk` — text me koi CJK char ho toh true. */
    fun containsCjk(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjk(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    /**
     * Asal `_has_lone_cjk_run` — koi maximal CJK run sirf 1 char ka ho.
     * Bigram index me akele char ke liye sirf isolated unigram hota hai,
     * isliye aise query ko LIKE rasta chahiye.
     */
    fun hasLoneCjkRun(query: String): Boolean {
        var run = 0
        var i = 0
        while (i < query.length) {
            val cp = query.codePointAt(i)
            if (isCjk(cp)) run++ else {
                if (run == 1) return true
                run = 0
            }
            i += Character.charCount(cp)
        }
        return run == 1
    }

    /**
     * Asal `_strip_cjk_wildcards` — har token ke peeche wala `*` hatao
     * (CJK routes `*` ko literal asterisk samajhte hain). Operators
     * (AND/OR/NOT) chhoote nahi. Sirf `*` wala token jaisa ka taisa.
     */
    fun stripCjkWildcards(rawQuery: String): String {
        if ("*" !in rawQuery) return rawQuery
        // Python `.split()` — whitespace runs par todo, kinare chhodo.
        val stripped = rawQuery.trim().split(Regex("\\s+")).map { token ->
            if (token.uppercase() in setOf("AND", "OR", "NOT")) token
            else token.trimEnd('*').ifEmpty { token }
        }
        return stripped.joinToString(" ").ifEmpty { rawQuery }
    }

    /**
     * Asal `_quote_fts_tokens` — har non-operator token ko quote karo
     * (FTS5 special chars be-asar), AND/OR/NOT jaisi hain.
     */
    fun quoteFtsTokens(rawQuery: String): String =
        rawQuery.trim().split(Regex("\\s+")).joinToString(" ") { token ->
            if (token.uppercase() in setOf("AND", "OR", "NOT")) token
            else "\"" + token.replace("\"", "\"\"") + "\""
        }
}
