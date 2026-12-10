package com.hermes.agent.core

import android.database.Cursor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Session jeevan — FINAL_PLAN Kadam 4.
 *
 * Asal roop: `hermes_state.py` / `hermes_core/persistence` ka
 * session hissa (notes/hermes_core §2, §5) — par sirf wohi jo
 * ek-process wali app ko chahiye. Asal production wale `hermes_state_*`
 * ki extra tables (gateway_routing, heartbeats, leases aadi) yaha
 * NAHI hain (FINAL_PLAN §3c).
 *
 * Kya hai: banana (HermesAgent me hai), fork/branch, rename,
 * khatm karna, FTS5 se search, usage hisaab (DAO me pehle se),
 * §2 model-wise kharcha + state_meta, rewind, export/import.
 */
class SessionManager(
    private val dao: SessionDao,
    private val db: SessionDB? = null,
    /** Config gate `sessions.cjk_fts` — default ON (ConfigDefaults me `true`). */
    cjkFtsEnabled: Boolean = true,
) {

    /** CJK-bigram index sync — asal `hermes_state_fts.py` ka Android roop (Fts5CjkSync). */
    val cjkSync: Fts5CjkSync by lazy {
        Fts5CjkSync(db?.cjkSyncDb()).also { it.enabled = cjkFtsEnabled }
    }

    /**
     * CJK backfill ka ek chunk chalao — asal `fts_cjk_rebuild_step`.
     * `true` = aur kaam baaki hai. Live sync se chhooti rows (HermesAgent
     * ke seedhe inserts, API fork, ACP) isi se bhar jati hain.
     */
    suspend fun rebuildCjkStep(chunkRows: Int = Fts5CjkSync.CHUNK_ROWS): Boolean {
        cjkSync.ensureSchemaOnce()
        return cjkSync.rebuildStep(chunkRows)
    }

    /** §2 rewind — baat ko peeche ke mod par le jana (`SessionRewind`). */
    val rewind: SessionRewind by lazy { SessionRewind(dao, db) }

    /** §2 export/import — baat ko bahar nikaalna / andar laana (`SessionPortability`). */
    val portability: SessionPortability by lazy { SessionPortability(dao, db) }

    /** §2 purane (Python wale) sessions ka migration — purana `state.db` padh kar baatein laana (`SessionMigration`). */
    val migration: SessionMigration by lazy { SessionMigration(dao, db) }

    /** §2 timeline — human prompts ki list + bounded jump (`SessionTimeline`). */
    val timeline: SessionTimeline by lazy { SessionTimeline(dao, db) }

    /** §2 session_model_usage — model ke hisaab se kharcha likho (asal `_record_model_usage`). */
    suspend fun recordModelUsage(
        sessionId: String,
        model: String,
        billingProvider: String,
        billingBaseUrl: String,
        billingMode: String,
        task: String = "",
        apiCallCount: Int = 1,
        inputTokens: Long = 0,
        outputTokens: Long = 0,
        cacheReadTokens: Long = 0,
        cacheWriteTokens: Long = 0,
        reasoningTokens: Long = 0
    ) {
        dao.recordModelUsage(
            sessionId = sessionId,
            model = model,
            billingProvider = billingProvider,
            billingBaseUrl = billingBaseUrl,
            billingMode = billingMode,
            task = task,
            apiCallCount = apiCallCount,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cacheReadTokens = cacheReadTokens,
            cacheWriteTokens = cacheWriteTokens,
            reasoningTokens = reasoningTokens,
            estimatedCostUsd = 0.0,
            actualCostUsd = 0.0,
            costStatus = null,
            costSource = null,
            now = System.currentTimeMillis() / 1000.0
        )
    }

    /** Ek session ka model-wise kharcha (rows). */
    suspend fun getModelUsage(sessionId: String): List<SessionModelUsageEntity> =
        dao.getModelUsageForSession(sessionId)

    /** Ek session ka kul kharcha (saare models ka jod). */
    suspend fun getTotalModelUsage(sessionId: String): ModelUsageTotals =
        dao.getTotalModelUsageForSession(sessionId)

    /** Aux tasks ka kharcha, task ke hisaab se. */
    suspend fun getAuxiliaryUsageByTask(sessionId: String): List<TaskUsage> =
        dao.getAuxiliaryUsageByTask(sessionId)

    /** state_meta padho — na ho toh null. */
    suspend fun getStateMeta(key: String): String? = dao.getStateMeta(key)

    /** state_meta likho. */
    suspend fun putStateMeta(key: String, value: String) = dao.putStateMeta(key, value)

    /** state_meta hatao. */
    suspend fun deleteStateMeta(key: String) = dao.deleteStateMeta(key)

    /** Prefix se state_meta rows (LIKE wildcards `%`/`_`/`\` escape hote hain). */
    suspend fun listStateMetaByPrefix(prefix: String): List<StateMetaEntity> {
        val escaped = prefix
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return dao.listStateMetaByPrefix("$escaped%")
    }

    /** Session ko branch karo — nayi id, purani parent, baat-cheet copy. */
    suspend fun forkSession(sessionId: String): String? {
        val original = dao.getSession(sessionId) ?: return null
        val newId = SessionDB.newSessionId()
        val now = System.currentTimeMillis() / 1000.0
        dao.insertSession(
            original.copy(
                id = newId,
                title = (original.title ?: "Session").let { "Fork: $it" },
                parentSessionId = sessionId,
                startedAt = now,
                endedAt = null,
                endReason = null
            )
        )
        for (message in dao.getMessages(sessionId)) {
            // CJK index sync bhi — nayi row id insert se milti hai.
            addMessage(message.copy(id = 0, sessionId = newId))
        }
        return newId
    }

    /**
     * Message likho + CJK index sync — yahi ek rasta hai jisse likhi row
     * CJK index me bhi jati hai. HermesAgent ke seedhe `sessionDao`
     * inserts ko bhi isi par aana hai (us file par loop ka kaam chal raha
     * hai, isliye woh badlav uske round ke baad; tab tak chhooti rows
     * [cjkSync] ke rebuildStep se bhar jati hain).
     */
    suspend fun addMessage(message: MessageEntity): Long {
        val rowId = dao.insertMessage(message)
        cjkSync.ensureSchemaOnce()
        cjkSync.onMessageInserted(
            CjkMessageRow(rowId, message.role, message.content, message.toolName, message.toolCalls)
        )
        return rowId
    }

    suspend fun renameSession(sessionId: String, title: String?) {
        val clean = title?.takeIf { it.isNotBlank() }
        dao.updateTitle(sessionId, clean)
        // Provenance: user ke haath ka naam `user` darje ka hai —
        // auto-title (derived/llm) use kabhi overwrite nahi karega
        // (asal title_generator ka `derived < llm < user` niyam).
        val session = dao.getSession(sessionId) ?: return
        dao.updateMetadata(
            sessionId,
            withTitleSource(session.metadataJson, if (clean == null) null else "user")
        )
    }

    suspend fun endSession(sessionId: String, reason: String = "ended") {
        dao.endSession(sessionId, System.currentTimeMillis() / 1000.0, reason)
    }

    suspend fun deleteSession(sessionId: String) {
        // CJK index se pehle hatao — FK cascade ke baad purani values
        // (delete command ke liye zaroori) nahi milti.
        cjkSync.ensureSchemaOnce()
        val rows = dao.getMessagesIncludingInactive(sessionId)
        cjkSync.onMessagesDeleted(
            rows.map { CjkMessageRow(it.id, it.role, it.content, it.toolName, it.toolCalls) }
        )
        dao.deleteSession(sessionId)
    }

    /**
     * Saare sessions me purana message dhoondho — asal
     * `hermes_state_search.py::_search_messages_impl` ka Android roop.
     * CJK query ho toh CJK-bigram rasta (lone 1-char run ya band index par
     * LIKE); warna unicode61 FTS, aur zero-result par CJK index se retry.
     * Backfill chalu ho toh gap (progress, high_water] ki rows LIKE se
     * supplement hoti hain, taaki purane messages beech me gayab na hon.
     * Query FTS5 MATCH andaaz me honi chahiye (jaise "budget OR kharcha").
     * messagesFts Room entity nahi hai (KSP wali gadbad — SessionDB dekho),
     * isliye yaha raw SQL chalti hai.
     */
    suspend fun search(query: String, limit: Int = 20): List<MessageEntity> {
        if (query.isBlank() || db == null) return emptyList()
        return routedSearch(null, query.trim(), limit)
    }

    suspend fun searchInSession(sessionId: String, query: String, limit: Int = 20): List<MessageEntity> {
        if (query.isBlank() || db == null) return emptyList()
        return routedSearch(sessionId, query.trim(), limit)
    }

    private suspend fun routedSearch(sessionId: String?, query: String, limit: Int): List<MessageEntity> {
        cjkSync.ensureSchemaOnce()
        val isCjk = Fts5CjkSearch.containsCjk(query)
        var matches: List<MessageEntity> = if (isCjk) {
            val cjkMatches = cjkRoute(sessionId, query, limit)
            if (cjkMatches.isEmpty()) {
                // Lone 1-char run ya CJK index band — LIKE substring
                // (asal `_search_cjk` ka aakhri rasta).
                likeSearch(nonOperatorTerms(query), sessionId, null, limit)
            } else cjkMatches
        } else {
            // fts5 module na ho (kuch OEM SQLite) toh seedha LIKE —
            // khoj kabhi galti se nahi rukegi.
            val ftsMatches = if (SessionDB.ftsAvailable == false) {
                likeSearch(nonOperatorTerms(query), sessionId, null, limit)
            } else {
                ftsSearchOrNull(sessionId, query, limit)
                    ?: likeSearch(nonOperatorTerms(query), sessionId, null, limit)
            }
            if (ftsMatches.isEmpty() && cjkSync.available) {
                // Zero-result Latin miss — substring-capable CJK index
                // retry (asal: "cat" "concatenate" me bhi mile).
                val matchExpr = Fts5Cjk.buildMatchExpression(query)
                cjkIdsToMessages(cjkSync.searchRowIds(matchExpr, sessionId, limit))
            } else ftsMatches
        }
        // Deferred-rebuild supplement: gap ki rows LIKE se top-up.
        val status = cjkSync.rebuildStatus()
        if (status != null && matches.size < limit) {
            val seen = matches.map { it.id }.toSet()
            val gap = likeSearch(
                nonOperatorTerms(query), sessionId,
                status.indexed to status.total, limit - matches.size,
            )
            matches = matches + gap.filter { it.id !in seen }
        }
        return matches.take(limit)
    }

    /** CJK-bigram rasta — asal `_search_cjk` ka pehla hissa. */
    private suspend fun cjkRoute(sessionId: String?, query: String, limit: Int): List<MessageEntity> {
        if (!cjkSync.available) return emptyList()
        val raw = Fts5CjkSearch.stripCjkWildcards(query).trim('"').trim()
        if (Fts5CjkSearch.hasLoneCjkRun(raw)) return emptyList()
        val matchExpr = Fts5Cjk.buildMatchExpression(raw)
        if (matchExpr.isEmpty()) return emptyList()
        return cjkIdsToMessages(cjkSync.searchRowIds(matchExpr, sessionId, limit))
    }

    private suspend fun cjkIdsToMessages(ids: List<Long>): List<MessageEntity> =
        ids.mapNotNull { dao.getMessageById(it) }.filter { it.active == 1 }

    /** LIKE substring khoj — har non-operator term kisi bhi column me (asal `_LIKE_ANY_COLUMN_SQL`). */
    private fun likeSearch(
        terms: List<String>,
        sessionId: String?,
        idWindow: Pair<Long, Long>?,
        limit: Int,
    ): List<MessageEntity> {
        val database = db ?: return emptyList()
        if (terms.isEmpty() || limit <= 0) return emptyList()
        val sql = StringBuilder("SELECT * FROM messages WHERE active = 1 ")
        val args = mutableListOf<Any?>()
        if (idWindow != null) {
            sql.append("AND id > ? AND id <= ? ")
            args.add(idWindow.first)
            args.add(idWindow.second)
        }
        if (sessionId != null) {
            sql.append("AND sessionId = ? ")
            args.add(sessionId)
        }
        sql.append("AND (")
        terms.forEachIndexed { index, term ->
            if (index > 0) sql.append(" OR ")
            val escaped = escapeLike(term)
            sql.append("(content LIKE ? ESCAPE '\\' OR toolName LIKE ? ESCAPE '\\' OR toolCalls LIKE ? ESCAPE '\\')")
            args.add("%$escaped%")
            args.add("%$escaped%")
            args.add("%$escaped%")
        }
        sql.append(") ORDER BY timestamp DESC LIMIT ?")
        args.add(limit)
        val results = mutableListOf<MessageEntity>()
        database.openHelper.writableDatabase
            .query(sql.toString(), args.toTypedArray())
            .use { cursor ->
                while (cursor.moveToNext()) results.add(readMessageRow(cursor))
            }
        return results
    }

    private fun escapeLike(term: String): String =
        term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /** Asal `_non_operator_tokens` — operators (AND/OR/NOT) aur quotes/stars hatakar. */
    private fun nonOperatorTerms(query: String): List<String> =
        query.trim().split(Regex("\\s+"))
            .map { it.trim('"', '*') }
            .filter { it.isNotEmpty() && it.uppercase() !in setOf("AND", "OR", "NOT") }

    /** Ek cursor row se MessageEntity — ftsSearch aur likeSearch dono istemal karte hain. */
    private fun readMessageRow(cursor: Cursor): MessageEntity {
        val idIdx = cursor.getColumnIndex("id")
        val sessionIdx = cursor.getColumnIndex("sessionId")
        val roleIdx = cursor.getColumnIndex("role")
        val contentIdx = cursor.getColumnIndex("content")
        val toolCallIdIdx = cursor.getColumnIndex("toolCallId")
        val toolCallsIdx = cursor.getColumnIndex("toolCalls")
        val toolNameIdx = cursor.getColumnIndex("toolName")
        val timestampIdx = cursor.getColumnIndex("timestamp")
        val tokenCountIdx = cursor.getColumnIndex("tokenCount")
        val reasoningIdx = cursor.getColumnIndex("reasoning")
        val metadataIdx = cursor.getColumnIndex("metadataJson")
        return MessageEntity(
            id = cursor.getLong(idIdx),
            sessionId = cursor.getString(sessionIdx),
            role = cursor.getString(roleIdx),
            content = if (cursor.isNull(contentIdx)) null else cursor.getString(contentIdx),
            toolCallId = if (cursor.isNull(toolCallIdIdx)) null else cursor.getString(toolCallIdIdx),
            toolCalls = if (cursor.isNull(toolCallsIdx)) null else cursor.getString(toolCallsIdx),
            toolName = if (cursor.isNull(toolNameIdx)) null else cursor.getString(toolNameIdx),
            timestamp = cursor.getDouble(timestampIdx),
            tokenCount = cursor.getInt(tokenCountIdx),
            reasoning = if (cursor.isNull(reasoningIdx)) null else cursor.getString(reasoningIdx),
            metadataJson = if (cursor.isNull(metadataIdx)) "{}" else cursor.getString(metadataIdx)
        )
    }

    /**
     * FTS khoj — galti (fts5 module gayab, kharab MATCH query) par
     * null, taaki bulane wala LIKE par gir jaye. Module gayab wali
     * galti [SessionDB.ftsAvailable] ko false pakka kar deti hai,
     * phir aage seedha LIKE chalta hai.
     */
    private fun ftsSearchOrNull(sessionId: String?, query: String, limit: Int): List<MessageEntity>? {
        return try {
            ftsSearch(sessionId, query, limit)
        } catch (e: Exception) {
            if (e.message?.contains("no such module", ignoreCase = true) == true ||
                e.message?.contains("no such table", ignoreCase = true) == true
            ) {
                SessionDB.ftsAvailable = false
            }
            null
        }
    }

    private fun ftsSearch(sessionId: String?, query: String, limit: Int): List<MessageEntity> {
        val database = db ?: return emptyList()
        val sql = StringBuilder(
            "SELECT messages.* FROM messages JOIN messagesFts " +
                "ON messages.id = messagesFts.rowid WHERE messagesFts MATCH ? " +
                // Rewind se hataye rows khoj me nahi aate.
                "AND messages.active = 1 "
        )
        val args = mutableListOf<Any>(query)
        if (sessionId != null) {
            sql.append("AND messages.sessionId = ? ")
            args.add(sessionId)
        }
        sql.append("ORDER BY rank LIMIT ?")
        args.add(limit)
        val results = mutableListOf<MessageEntity>()
        database.openHelper.writableDatabase
            .query(sql.toString(), args.toTypedArray())
            .use { cursor ->
                while (cursor.moveToNext()) results.add(readMessageRow(cursor))
            }
        return results
    }

    suspend fun listRecent(limit: Int = 50): List<SessionEntity> = dao.listSessions(limit)

    /** Ek session ke saare messages (scroll/read ke liye — `session_search` tool). */
    suspend fun getMessages(sessionId: String): List<MessageEntity> = dao.getMessages(sessionId)

    suspend fun getSession(sessionId: String): SessionEntity? = dao.getSession(sessionId)
}

/**
 * `metadataJson` me `title_source` likho (null = hatao) — baaki
 * metadata waisa ka waisa. Kharab JSON par naya saaf object banta
 * hai. (SessionTitleGenerator apni taraf yahi kaam karta hai;
 * helper yaha isliye hai taaki core → agent ki ulta dependency
 * na bane.)
 */
internal fun withTitleSource(metadataJson: String, source: String?): String {
    val parsed: JsonObject = try {
        Json.parseToJsonElement(metadataJson).jsonObject
    } catch (e: Exception) {
        buildJsonObject { }
    }
    val merged = buildJsonObject {
        for ((key, value) in parsed) {
            if (key != "title_source") put(key, value)
        }
        if (source != null) put("title_source", JsonPrimitive(source))
    }
    return Json.encodeToString(JsonObject.serializer(), merged)
}
