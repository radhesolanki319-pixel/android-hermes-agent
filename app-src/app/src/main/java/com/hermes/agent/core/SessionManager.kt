package com.hermes.agent.core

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
 * khatm karna, FTS5 se search, usage hisaab (DAO me pehle se).
 */
class SessionManager(private val dao: SessionDao, private val db: SessionDB? = null) {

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
            dao.insertMessage(
                message.copy(id = 0, sessionId = newId)
            )
        }
        return newId
    }

    suspend fun renameSession(sessionId: String, title: String?) {
        dao.updateTitle(sessionId, title?.takeIf { it.isNotBlank() })
    }

    suspend fun endSession(sessionId: String, reason: String = "ended") {
        dao.endSession(sessionId, System.currentTimeMillis() / 1000.0, reason)
    }

    suspend fun deleteSession(sessionId: String) {
        dao.deleteSession(sessionId)
    }

    /**
     * Saare sessions me purana message dhoondho (FTS5, rank se kram).
     * Query FTS5 MATCH andaaz me honi chahiye (jaise "budget OR kharcha").
     * messagesFts Room entity nahi hai (KSP wali gadbad — SessionDB dekho),
     * isliye yaha raw SQL chalti hai.
     */
    suspend fun search(query: String, limit: Int = 20): List<MessageEntity> {
        if (query.isBlank() || db == null) return emptyList()
        return ftsSearch(null, query.trim(), limit)
    }

    suspend fun searchInSession(sessionId: String, query: String, limit: Int = 20): List<MessageEntity> {
        if (query.isBlank() || db == null) return emptyList()
        return ftsSearch(sessionId, query.trim(), limit)
    }

    private fun ftsSearch(sessionId: String?, query: String, limit: Int): List<MessageEntity> {
        val database = db ?: return emptyList()
        val sql = StringBuilder(
            "SELECT messages.* FROM messages JOIN messagesFts " +
                "ON messages.id = messagesFts.rowid WHERE messagesFts MATCH ? "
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
                while (cursor.moveToNext()) {
                    results.add(
                        MessageEntity(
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
                    )
                }
            }
        return results
    }

    suspend fun listRecent(limit: Int = 50): List<SessionEntity> = dao.listSessions(limit)

    /** Ek session ke saare messages (scroll/read ke liye — `session_search` tool). */
    suspend fun getMessages(sessionId: String): List<MessageEntity> = dao.getMessages(sessionId)

    suspend fun getSession(sessionId: String): SessionEntity? = dao.getSession(sessionId)
}
