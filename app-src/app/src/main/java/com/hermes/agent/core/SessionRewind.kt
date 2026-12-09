package com.hermes.agent.core

import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

/**
 * Session rewind / checkpoint — §2 (PARITY_LIST line 97).
 *
 * Asal roop: Hermes ke `hermes_state_rewind.py`
 * (`SessionRewindMixin.rewind_user_turn` + `hermes_state_messages.py`
 * ka `rewind_to_message`) ka Android roop.
 *
 * Kaam: kisi user turn se baat ko peeche le jao — target user
 * message aur uske baad ke saare messages soft-delete (`active=0`),
 * session ke counters live history se dobara lagte hain aur
 * `rewindCount` badhta hai. Row rehti hai (export/undo ke liye),
 * par live history, khoj aur fork me nahi aati.
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - Warm-history pinning (CLI/TUI ki in-memory history se milaan)
 *   yaha nahi hai — ek-process app me chat screen seedha DB se
 *   padhti hai, isliye durable history hi authority hai.
 * - Compaction-carrier handoff (composite summary carrier ko
 *   bachana) yaha nahi hai — native app me Tier-2 summary aam
 *   message hai, carrier scaffold nahi banta; isliye hamesha
 *   poora target turn hat-ta hai.
 * - Turn lease / compression lock ki jaanch nahi hai — ek-process
 *   app me turn lease ka concept nahi (asal multi-process gateway
 *   ki pareshani thi).
 * - `requireRetryable` ka matlab: target user message ka text
 *   losslessly dobara bheja ja sake (khaali content par galti).
 */
class SessionRewind(private val dao: SessionDao, private val db: SessionDB? = null) {

    /** Rewind ka natija — prefix = target se pehle ki live history. */
    data class RewindOutcome(
        /** Target se pehle ki live history (caller ise nayi history manega). */
        val prefix: List<MessageEntity>,
        /** Target user turn ka text — dobara bhejne / prefill ke liye. */
        val liveText: String,
        /** Kitne message rows hataye (target samet). */
        val rewoundCount: Int,
        /** Kitne user turns peeche gaye. */
        val turnsUndone: Int,
        /** Target message ki row id. */
        val targetMessageId: Long
    )

    /**
     * User turn `userOrdinal` (0 = sabse purana; negative = aakhir
     * se peeche, `-1` = aakhri user turn — asal `/undo` jaisa) se
     * peeche jao. Range se bahar ya retryable-na-hone par
     * [RewindTargetUnavailableException].
     */
    suspend fun rewindToUserTurn(
        sessionId: String,
        userOrdinal: Int,
        requireRetryable: Boolean = false
    ): RewindOutcome {
        val live = dao.getMessages(sessionId)
        val userIndices = live.indices.filter { live[it].role == "user" }
        if (userIndices.isEmpty()) {
            throw RewindTargetUnavailableException(
                "session $sessionId me koi user turn nahi hai — rewind karne ko kuch nahi"
            )
        }
        var ordinal = userOrdinal
        if (ordinal < 0) ordinal = maxOf(userIndices.size + ordinal, 0)
        if (ordinal >= userIndices.size) {
            throw RewindTargetUnavailableException(
                "user turn $userOrdinal ab session history me nahi hai " +
                    "(kul ${userIndices.size} user turns)"
            )
        }
        val targetIndex = userIndices[ordinal]
        val target = live[targetIndex]
        val liveText = target.content.orEmpty()
        if (requireRetryable && liveText.isBlank()) {
            throw RewindTargetUnavailableException(
                "user turn $ordinal ka text khaali hai — losslessly dobara nahi bheja ja sakta"
            )
        }
        val rewound = rewindToMessage(sessionId, target.id)
        return RewindOutcome(
            prefix = live.subList(0, targetIndex),
            liveText = liveText,
            rewoundCount = rewound,
            turnsUndone = userIndices.size - ordinal,
            targetMessageId = target.id
        )
    }

    /**
     * Target message row (user role honi chahiye) se aage ke saare
     * live messages soft-delete karo. Hataye rows ki ginati lautata
     * hai. Transaction me: deactivate + counters + rewindCount.
     */
    suspend fun rewindToMessage(sessionId: String, targetMessageId: Long): Int {
        val target = dao.getMessageById(targetMessageId)
            ?: throw RewindTargetUnavailableException(
                "message $targetMessageId session $sessionId me nahi mila"
            )
        if (target.sessionId != sessionId) {
            throw RewindTargetUnavailableException(
                "message $targetMessageId session $sessionId ka nahi hai"
            )
        }
        if (target.role != "user") {
            throw RewindTargetUnavailableException(
                "rewind target 'user' message hona chahiye (mila role=${target.role})"
            )
        }
        val run = suspend {
            val rewound = dao.deactivateFromId(sessionId, targetMessageId)
            refreshSessionCounters(sessionId)
            dao.incrementRewindCount(sessionId)
            rewound
        }
        return if (db != null) db.withTransaction { run() } else run()
    }

    /** Session ke counters live history se dobara lagao. */
    private suspend fun refreshSessionCounters(sessionId: String) {
        val live = dao.getMessages(sessionId)
        val messageCount = live.size
        val toolCallCount = live.sumOf { countToolCalls(it.toolCalls) }
        dao.setCounts(sessionId, messageCount, toolCallCount)
    }

    /** Ek message row ke tool_calls JSON me kitne tool calls hain. */
    private fun countToolCalls(toolCallsJson: String?): Int {
        if (toolCallsJson.isNullOrBlank()) return 0
        return try {
            val parsed = Json.parseToJsonElement(toolCallsJson)
            if (parsed is JsonArray) parsed.size else 0
        } catch (e: Exception) {
            0
        }
    }
}

/** Rewind target galat/missing — caller isey "kuch undo karne ko nahi" dikhaye. */
class RewindTargetUnavailableException(message: String) : IllegalArgumentException(message)
