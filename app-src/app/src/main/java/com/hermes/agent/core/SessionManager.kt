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
class SessionManager(private val dao: SessionDao) {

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

    /** Saare sessions me purana message dhoondho (FTS5, rank se kram). */
    suspend fun search(query: String, limit: Int = 20): List<MessageEntity> {
        if (query.isBlank()) return emptyList()
        return dao.searchMessages(query.trim(), limit)
    }

    suspend fun searchInSession(sessionId: String, query: String, limit: Int = 20): List<MessageEntity> {
        if (query.isBlank()) return emptyList()
        return dao.searchMessagesInSession(sessionId, query.trim(), limit)
    }

    suspend fun listRecent(limit: Int = 50): List<SessionEntity> = dao.listSessions(limit)

    suspend fun getSession(sessionId: String): SessionEntity? = dao.getSession(sessionId)
}
