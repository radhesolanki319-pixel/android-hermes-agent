package com.hermes.agent.tools

import com.hermes.agent.core.SessionDao

/**
 * Room [SessionDao] ko [ReactionStore] me badlo (alaga file isliye —
 * oracle test ReactToMessageTool.kt ko Room ke bina compile karta hai;
 * yeh adapter asal app build me judta hai).
 */
class SessionDaoReactionStore(private val dao: SessionDao) : ReactionStore {
    override suspend fun latestMessageRowId(sessionId: String, role: String, offset: Int): Long? =
        dao.latestMessageRowId(sessionId, role, offset)

    override suspend fun getMessageRole(sessionId: String, rowId: Long): String? =
        dao.getMessageRole(sessionId, rowId)

    override suspend fun getMessageById(rowId: Long): ReactionMessage? =
        dao.getMessageById(rowId)?.let {
            ReactionMessage(it.sessionId, it.active, it.metadataJson)
        }

    override suspend fun updateMessageMetadata(rowId: Long, metadataJson: String) =
        dao.updateMessageMetadata(rowId, metadataJson)
}
