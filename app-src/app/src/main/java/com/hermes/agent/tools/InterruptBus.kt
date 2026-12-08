package com.hermes.agent.tools

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * InterruptBus — chal rahe turn ko beech me rokna (FINAL_PLAN Kadam 5).
 *
 * Asal roop: turn loop ka interrupt + gateway ke `/stop` raaste aur
 * `async_delegation.interrupt_for_session` wali soch (tools/AGENTS.md
 * § Delegation — "Stop fan-out"). Yaha ek-process app ke liye saada
 * roop: ek session ka interrupt nishan + sabko dikhne wala event flow.
 *
 * Kaam:
 * - `HermesAgent.cancelTurn(sessionId)` yahi bulata hai (job cancel ke
 *   saath) — turn ke andar tool round se pehle `isInterrupted` jaancha
 *   jata hai, aur lambi tool (file search) beech me bhi jaanch sakti hai.
 * - UI / API server aage chal kar isi bus se "roko" dabayega; turn khatm
 *   hote hi nishan saaf ho jata hai (`clear`).
 * - Interrupt kabhi galti nahi hai — turn saaf rukta hai, session aur
 *   uski history waisi ki waisi rehti hai.
 */
sealed interface InterruptEvent {
    val sessionId: String

    /** Kisi ne is session ka turn rokne ko kaha. */
    data class Interrupted(override val sessionId: String) : InterruptEvent

    /** Interrupt nishan hata — naya turn shuru ho sakta hai. */
    data class Cleared(override val sessionId: String) : InterruptEvent
}

class InterruptBus {
    private val interrupted = ConcurrentHashMap<String, Boolean>()

    private val _events = MutableSharedFlow<InterruptEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<InterruptEvent> = _events.asSharedFlow()

    /** Is session ka turn roko (nishan lagao + event bhejo). */
    fun interrupt(sessionId: String) {
        interrupted[sessionId] = true
        _events.tryEmit(InterruptEvent.Interrupted(sessionId))
    }

    /** Saare chal rahe turns ko ek saath roko. */
    fun interruptAll(sessionIds: Collection<String>) {
        for (id in sessionIds) interrupt(id)
    }

    /** Nishan hatao — aam taur par naya turn shuru hone par. */
    fun clear(sessionId: String) {
        if (interrupted.remove(sessionId) != null) {
            _events.tryEmit(InterruptEvent.Cleared(sessionId))
        }
    }

    /** Kya is session par abhi interrupt nishan laga hai? */
    fun isInterrupted(sessionId: String): Boolean = interrupted[sessionId] == true
}
