package com.hermes.agent.core

// FTS5 CJK-bigram khoj — asal `native/fts5_cjk/fts5_cjk.c` (cjk_unicode61
// tokenizer) + `hermes_state_fts.py` (messages_fts_cjk index) ka Android roop.
//
// Asal me yeh ek loadable SQLite extension hai (.so): unicode61 ke har token
// ko dobara dekh kar CJK runs ko overlapping character BIGRAMS me badal deta
// hai (Lucene CJKAnalyzer semantics), taaki 2-char Korean/Chinese/Japanese
// shabd (일본, 구글, 项目) bhi index-speed se milein — bina iske woh LIKE
// full-table scan par girte the (multi-GB table par 3-6s per query).
//
// ANDROID ROOP — JNI/.so NAHI, pre-tokenization:
// Android ke SQLite me custom FTS5 tokenizer ke liye native .so + JNI chahiye
// hota hai (FINAL_PLAN §7 ne C extension ko pehle hi mana kar diya tha —
// SessionDB.kt ki FTS5 tippani dekho). Isliye yaha wahi kaam Kotlin me hota
// hai: text ko pehle [tokenize] se guzara jata hai (unicode61 jaisi
// segmentation + CJK bigram), aur space-separated token stream ko saada
// unicode61 wali FTS5 table (`messagesFtsCjk`) me likha jata hai. unicode61
// pehle se tokenized text ko wapas unhi tokens me todta hai, isliye khoj
// bilkul waisi hi chalti hai — aur query bhi wahi [tokenize] se guzar kar
// FTS5 phrase banti hai ([buildMatchExpression]).
//
// SQL trigger se sync NAHI ho sakta: trigger `new.content` ko tokenize nahi
// kar sakta, isliye table ka sync Kotlin code se hota hai — message likhte
// waqt [tokenizedRow] + [INSERT_SQL]/[DELETE_SQL]/[UPDATE_SQL] (SessionDB /
// SessionManager ki wiring abhi baaki hai — yeh module standalone poora hai).
// View + table ka DDL yahi deta hai ([VIEW_SQL]/[TABLE_SQL]).
//
// Oracle: `notes/fts5_cjk_test/` — C code ke `cjk_emit` ka akshar-ba-akshar
// port (Python transliteration se milaya gaya), offsets code-point me hain
// (C wale byte offsets ke barabar nahi — BMP se bahar ke chars par byte
// offset alag hota hai; highlight ke liye [Token.toUtf16Range] hai).
// unicode61 ka hissa ek approximation hai: token chars =
// `Character.isLetterOrDigit` (L*/N*), case-fold per-code-point
// `toLowerCase` (1:1, length nahi badalti — SQLite ki folding jaisi).
// Corpus me diacritics/combining marks nahi hain (un par JVM aur SQLite ki
// folding alag ho sakti hai — jaan-bujh kar bahar rakha hai).
//
// Config: `sessions.cjk_fts` (default ON — ConfigDefaults me pehle se
// `true` hai); asal ke `HERMES_FTS5_CJK_SO` env override ka Android me koi
// matlab nahi (koi .so hi nahi), isliye woh yaha nahi hai.

/** Ek token — text, asal text me code-point offsets, aur source token ka group. */
data class CjkToken(
    val text: String,
    /** Token ki shuruaat — asal text me code-point index (inclusive). */
    val startCp: Int,
    /** Token ka ant — asal text me code-point index (exclusive). */
    val endCp: Int,
    /** Kis unicode61 token se bana hai (MATCH phrase banane ke liye). */
    val group: Int,
) {
    /** Highlight ke liye UTF-16 (String index) range — [text] asal poora text hai. */
    fun toUtf16Range(fullText: String): IntRange {
        val start = fullText.offsetByCodePoints(0, startCp)
        val end = fullText.offsetByCodePoints(0, endCp)
        return start until end
    }
}

/** Ek message row ka pre-tokenized roop — FTS table me likhne ke liye. */
data class CjkRow(
    val rowId: Long,
    val content: String?,
    val toolName: String?,
    val toolCalls: String?,
)

/** SessionDB jaisi DB ke liye chhota sa seam — SessionDB ki wiring isse call karegi. */
interface CjkFtsDb {
    fun execSql(sql: String)
    fun queryStateMeta(key: String): String?
    fun setStateMeta(key: String, value: String)
}

object Fts5Cjk {

    /** Asal table/view ke naam (Kotlin codebase ki camelCase shaili me). */
    const val TABLE = "messagesFtsCjk"
    const val SOURCE_VIEW = "messagesFtsCjkSrc"

    /** Asal `hermes_state_common.py` ke marker keys (state_meta me). */
    const val STALE_KEY = "fts_cjk_stale"
    const val HIGH_WATER_KEY = "fts_cjk_rebuild_high_water"
    const val PROGRESS_KEY = "fts_cjk_rebuild_progress"

    /** Asal `FTS_CJK_TABLE_SQL` ka view hissa — tool rows bahar (v23 discipline). */
    const val VIEW_SQL =
        "CREATE VIEW IF NOT EXISTS messagesFtsCjkSrc AS " +
            "SELECT id, role, content, toolName, toolCalls FROM messages WHERE role <> 'tool'"

    /**
     * Asal `FTS_CJK_TABLE_SQL` ka table hissa — farak: tokenize saada
     * `unicode61` hai (custom tokenizer nahi), kyunki content pehle se
     * tokenized likha jata hai. Column naam Room ke asal naam hain
     * (`toolName`/`toolCalls` — Python wale snake_case nahi).
     */
    const val TABLE_SQL =
        "CREATE VIRTUAL TABLE IF NOT EXISTS messagesFtsCjk USING fts5(" +
            "content, toolName, toolCalls, " +
            "content='messagesFtsCjkSrc', content_rowid='id', tokenize='unicode61')"

    /** Kotlin-side sync ke liye parameterized statements (args: rowid, content, toolName, toolCalls). */
    const val INSERT_SQL = "INSERT INTO messagesFtsCjk(rowid, content, toolName, toolCalls) VALUES (?, ?, ?, ?)"
    const val DELETE_SQL = "INSERT INTO messagesFtsCjk(messagesFtsCjk, rowid, content, toolName, toolCalls) VALUES ('delete', ?, ?, ?, ?)"
    const val UPDATE_SQL = "INSERT INTO messagesFtsCjk(messagesFtsCjk, rowid, content, toolName, toolCalls) VALUES ('delete', ?, ?, ?, ?)"
    const val UPDATE_INSERT_SQL = "INSERT INTO messagesFtsCjk(rowid, content, toolName, toolCalls) VALUES (?, ?, ?, ?)"

    // ── CJK classification — fts5_cjk.c ke `cjk_is_cjk` se akshar-ba-akshar ──

    /** C code ke `cjk_is_cjk(cp)` ka hu-ba-hu roop (ranges wahi kram me). */
    fun isCjk(codePoint: Int): Boolean = (
        (codePoint in 0xAC00..0xD7A3) || // Hangul syllables
            (codePoint in 0x1100..0x11FF) || // Hangul Jamo
            (codePoint in 0x3130..0x318F) || // Hangul compat Jamo
            (codePoint in 0xA960..0xA97F) || // Hangul Jamo ext-A
            (codePoint in 0xD7B0..0xD7FF) || // Hangul Jamo ext-B
            (codePoint in 0x4E00..0x9FFF) || // CJK unified ideographs
            (codePoint in 0x3400..0x4DBF) || // CJK ext A
            (codePoint in 0xF900..0xFAFF) || // CJK compat ideographs
            (codePoint in 0x20000..0x2FA1F) || // CJK ext B..F, compat sup
            (codePoint in 0x3040..0x309F) || // Hiragana
            (codePoint in 0x30A0..0x30FF) || // Katakana
            (codePoint in 0x31F0..0x31FF) // Katakana phonetic ext
        )

    // ── unicode61 jaisi segmentation ──

    private fun codePointsOf(text: String): IntArray {
        val out = IntArray(text.codePointCount(0, text.length))
        var i = 0
        var k = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            out[k++] = cp
            i += Character.charCount(cp)
        }
        return out
    }

    private fun joinCps(cps: IntArray, from: Int, to: Int): String {
        val sb = StringBuilder()
        for (i in from until to) sb.appendCodePoint(cps[i])
        return sb.toString()
    }

    /**
     * unicode61 jaisi segmentation: maximal alnum runs, case-folded.
     * (Asal unicode61 SQLite ke apne tables istemal karta hai; yaha
     * `isLetterOrDigit` uska approximation hai — corpus se pakka kiya.)
     */
    fun unicode61Tokens(text: String): List<CjkToken> {
        val cps = codePointsOf(text)
        val out = ArrayList<CjkToken>()
        var group = 0
        var i = 0
        while (i < cps.size) {
            if (!Character.isLetterOrDigit(cps[i])) {
                i++
                continue
            }
            val start = i
            while (i < cps.size && Character.isLetterOrDigit(cps[i])) i++
            val folded = IntArray(i - start) { Character.toLowerCase(cps[start + it]) }
            out.add(CjkToken(joinCps(folded, 0, folded.size), start, i, group++))
        }
        return out
    }

    // ── cjk_emit — C code ka akshar-ba-akshar port ──

    private fun emitToken(token: CjkToken, out: MutableList<CjkToken>) {
        val cps = codePointsOf(token.text)
        // Fast path: kahin CJK nahi → jaise ka taisa.
        if (cps.none { isCjk(it) }) {
            out.add(token)
            return
        }
        var i = 0
        while (i < cps.size) {
            val segStart = i
            if (!isCjk(cps[i])) {
                // non-CJK segment: agle CJK char (ya ant) tak badhao, ek token.
                i++
                while (i < cps.size && !isCjk(cps[i])) i++
                out.add(
                    CjkToken(
                        joinCps(cps, segStart, i),
                        token.startCp + segStart,
                        token.startCp + i,
                        token.group,
                    ),
                )
            } else {
                // CJK run: char byte-boundaries jama karo, bigram chhodo.
                var b0 = segStart
                var b1 = segStart + 1
                i++
                var nChars = 1
                while (i < cps.size && isCjk(cps[i])) {
                    i++
                    nChars++
                    if (nChars >= 2) {
                        val b2 = i
                        out.add(
                            CjkToken(
                                joinCps(cps, b0, b2),
                                token.startCp + b0,
                                token.startCp + b2,
                                token.group,
                            ),
                        )
                        b0 = b1
                        b1 = b2
                    }
                }
                if (nChars == 1) {
                    // Akela CJK char: unigram.
                    out.add(
                        CjkToken(
                            joinCps(cps, segStart, b1),
                            token.startCp + segStart,
                            token.startCp + b1,
                            token.group,
                        ),
                    )
                }
            }
        }
    }

    /** Poora tokenizer: unicode61 segmentation + CJK bigram re-emission. */
    fun tokenize(text: String): List<CjkToken> {
        val out = ArrayList<CjkToken>()
        for (token in unicode61Tokens(text)) emitToken(token, out)
        return out
    }

    /** Index me likhne wala text — token stream, space se juda. */
    fun indexText(content: String?): String? {
        if (content == null) return null
        return tokenize(content).joinToString(" ") { it.text }
    }

    /** Ek message row ko pre-tokenized roop me badlo (Kotlin-side sync ke liye). */
    fun tokenizedRow(rowId: Long, content: String?, toolName: String?, toolCalls: String?): CjkRow =
        CjkRow(rowId, indexText(content), indexText(toolName), indexText(toolCalls))

    /** Kai rows ek saath (backfill ke liye). */
    fun tokenizeBatch(rows: List<CjkRow>): List<CjkRow> =
        rows.map { tokenizedRow(it.rowId, it.content, it.toolName, it.toolCalls) }

    // ── Query ──

    private fun escapePhraseTerm(term: String): String = term.replace("\"", "\"\"")

    /**
     * FTS5 MATCH expression banao. Har source token ke consecutive bigrams
     * ek phrase bante hain (asal ki phrase semantics — query shabd
     * `캘린더` → `"캘린 린더"`, exact substring, index-speed). Alag source
     * token AND se judte hain. Khaali query → "" (caller MATCH na chalaye).
     */
    fun buildMatchExpression(query: String): String {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return ""
        val groups = tokens.groupBy { it.group }.toSortedMap()
        return groups.values.joinToString(" ") { groupTokens ->
            "\"" + groupTokens.joinToString(" ") { escapePhraseTerm(it.text) } + "\""
        }
    }

    // ── Config gate + schema ──

    /**
     * Asal `_cjk_fts_config_enabled` — `sessions.cjk_fts` (default ON):
     * null → true; "0"/"false"/"off"/"no" (case-insensitive, trimmed) → false.
     */
    fun isEnabled(sessionsConfig: Map<String, Any?>): Boolean {
        val value = sessionsConfig["cjk_fts"] ?: return true
        return value.toString().trim().lowercase() !in setOf("0", "false", "off", "no")
    }

    /**
     * Schema ensure karo. ON ho toh view + table banao aur stale nishan
     * hatayo; OFF ho toh table hata kar stale nishan lagao (asal: triggers
     * drop karne par index stale hota hai — yaha table hi hat jati hai,
     * sync Kotlin code se hai isliye trigger nahi hain).
     */
    fun ensureSchema(db: CjkFtsDb, enabled: Boolean) {
        if (enabled) {
            try {
                db.execSql(VIEW_SQL)
                db.execSql(TABLE_SQL)
            } catch (e: Exception) {
                // fts5 module nahi hai — index band, khoj LIKE se.
                db.setStateMeta(STALE_KEY, "1")
                return
            }
            if (db.queryStateMeta(STALE_KEY) != null) db.setStateMeta(STALE_KEY, "0")
        } else {
            try {
                db.execSql("DROP TABLE IF EXISTS $TABLE")
            } catch (e: Exception) {
                // fts5 module hi nahi — hatane ko kuch hai bhi nahi.
            }
            db.setStateMeta(STALE_KEY, "1")
        }
    }
}
