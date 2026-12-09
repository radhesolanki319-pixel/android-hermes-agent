package com.hermes.agent.plugins.platforms.telegram

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// Held-inbound queue — asal `telegram_held_inbound.py` ka roop.
//
// PTB update ko ack karke offset aage badha deta hai; agar event
// us waqt dispatch nahi ho sakta (disconnect), toh use phenkna
// permanent loss hai — Telegram dobara nahi bhejega. Isliye event
// roka jata hai aur reconnect par dobara bheja jata hai.

/** Held queue cap — asal `HELD_INBOUND_MAX` 64; sabse purana pehle girta hai. */
const val TELEGRAM_HELD_INBOUND_MAX = 64

/**
 * Roke hue inbound events. `dispatch` caller deta hai (adapter ka
 * `handle_message`); fail hone par event dobara roka jata hai, par
 * turant dobara schedule nahi hota (poison event tight-loop na kare).
 */
class TelegramHeldInbound(
    private val scope: CoroutineScope,
    private val dispatch: suspend (TelegramInboundEvent) -> Unit,
    private val isPermanentFatal: () -> Boolean = { false },
    private val shouldDropDelayed: () -> Boolean = { false }
) {
    private val held = ArrayDeque<TelegramInboundEvent>()
    private var redispatchRunning = false

    val size: Int get() = held.size

    /** Event roko — cap par sabse purana girta hai. */
    fun hold(event: TelegramInboundEvent, where: String) {
        if (isPermanentFatal()) {
            Log.w("TelegramHeld", "Fatal ke neeche inbound phenka ($where, ${event.text.length} chars)")
            return
        }
        if (held.any { it === event }) return
        while (held.size >= TELEGRAM_HELD_INBOUND_MAX) {
            val dropped = held.removeFirst()
            Log.w("TelegramHeld", "Queue bhari ($TELEGRAM_HELD_INBOUND_MAX) — sabse purana gira (${dropped.text.length} chars)")
        }
        held.addLast(event)
        Log.w("TelegramHeld", "Inbound roka ($where, ${event.text.length} chars, queue=${held.size})")
        scheduleRedispatch()
    }

    /** Drain chalao — reconnect ya live-path hold ke baad. */
    fun scheduleRedispatch() {
        if (isPermanentFatal() || shouldDropDelayed()) return
        if (held.isEmpty() || redispatchRunning) return
        redispatchRunning = true
        scope.launch {
            try {
                redispatch()
            } finally {
                redispatchRunning = false
            }
        }
    }

    private suspend fun redispatch() {
        if (isPermanentFatal()) {
            val n = held.size
            held.clear()
            Log.w("TelegramHeld", "Redispatch ruka; fatal ke neeche $n held inbound phenke")
            return
        }
        if (held.isEmpty()) return
        val events = held.toList()
        held.clear()
        Log.w("TelegramHeld", "${events.size} held inbound dobara bhej rahe hain")
        for ((index, event) in events.withIndex()) {
            if (isPermanentFatal() || shouldDropDelayed()) {
                reholdFrom(events, index, "redispatch-ruka")
                return
            }
            try {
                dispatch(event)
            } catch (e: kotlinx.coroutines.CancellationException) {
                reholdFrom(events, index, "redispatch-cancel")
                throw e
            } catch (e: Exception) {
                Log.e("TelegramHeld", "Held inbound dobara bhejna fail (${event.text.length} chars); dobara roka", e)
                reholdFrom(events, index, "redispatch-fail")
                return
            }
        }
        // Drain ke beech me aaye events ke liye ek aur pass.
        if (held.isNotEmpty() && !shouldDropDelayed() && !isPermanentFatal()) {
            scheduleRedispatch()
        }
    }

    private fun reholdFrom(events: List<TelegramInboundEvent>, index: Int, where: String) {
        for (i in index until events.size) {
            val event = events[i]
            if (held.any { it === event }) continue
            while (held.size >= TELEGRAM_HELD_INBOUND_MAX) held.removeFirst()
            held.addLast(event)
            Log.w("TelegramHeld", "Dobara roka ($where)")
        }
    }
}
