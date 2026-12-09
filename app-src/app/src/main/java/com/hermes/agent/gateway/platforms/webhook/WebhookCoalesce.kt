package com.hermes.agent.gateway.platforms.webhook

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

// Event coalescing — asal `gateway/platforms/webhook_coalesce.py`
// (`WebhookCoalescer`, `PendingEvent`, `validate_coalesce_config`)
// ka Android roop.
//
// Ek hi logical entity par rapid events (PR par 5 push, ticket
// edits ki burst) — har event ka delivery id naya hota hai, isliye
// idempotency unhe rok nahi sakti. Coalescing payload-derived key
// se group karta hai aur debounce karta hai: quiet window guzarne
// par group ka SIRF LATEST event dispatch hota hai, `max_wait`
// group ke pehle event se cap karta hai taaki steady stream
// dispatch ko bhooka na rakhe. Settle hone par prompt me note
// judta hai ke kitne events coalesce hue.
//
// Android form: aiohttp task ki jagah coroutine `delay` job;
// `flush()` disconnect/reconnect par pending groups dispatch karta
// hai (drop nahi karta).

/** Placeholder regex — asal `_PLACEHOLDER_RE`. */
val WEBHOOK_COALESCE_PLACEHOLDER_REGEX = Regex("\\{[a-zA-Z0-9_.]+\\}")

/** Pending group — asal `PendingEvent` (newest event + bookkeeping). */
data class WebhookPendingEvent(
    val payload: JsonElement,
    val prompt: String,
    val deliveryId: String,
    val firstAtSeconds: Double,
    val count: Int,
    /** Dispatch ke liye route/profile/event context. */
    val routeName: String,
    val eventType: String,
    val profile: String?
) {
    /** Asal `prompt_with_note` — count > 1 ho toh note judta hai. */
    fun promptWithNote(): String {
        if (count <= 1) return prompt
        return "$prompt\n\n(Note: $count webhook events for this item arrived in quick succession " +
            "and were coalesced — this is the most recent one; earlier events are superseded.)"
    }
}

/**
 * Coalescer — asal `WebhookCoalescer`. `dispatch` adapter ka
 * agent-run spawner hai (coalesced settle par bulaya jata hai).
 * Sirf ek coroutine scope se chalaya jata hai (asal: sirf aiohttp
 * event loop se) — lock nahi, ek hi thread ka bharosa.
 */
class WebhookCoalescer(
    private val scope: CoroutineScope,
    private val dispatch: (pending: WebhookPendingEvent) -> Unit,
    private val render: (template: String, payload: JsonElement, eventType: String, routeName: String) -> String =
        ::renderWebhookPrompt
) {
    private val pending = LinkedHashMap<String, WebhookPendingEvent>()
    private val timers = HashMap<String, Job>()

    /** Test/inspection ke liye pending groups ki snapshot. */
    fun pendingGroups(): Map<String, WebhookPendingEvent> = pending.toMap()

    /**
     * Asal `group_key` — `"{route}|{rendered key}"`; bare dotted
     * field ya brace template dono chalte hain. Key resolve na ho
     * (placeholder bach jaye) toh null — unrelated entities ek
     * group me nahi milni chahiye, caller turant dispatch kare.
     */
    fun groupKey(
        routeName: String,
        keyTemplate: String,
        payload: JsonElement,
        eventType: String
    ): String? {
        var template = keyTemplate.trim()
        if ("{" !in template) template = "{$template}"
        val rendered = render(template, payload, eventType, routeName)
        if (WEBHOOK_COALESCE_PLACEHOLDER_REGEX.containsMatchIn(rendered)) return null
        return "$routeName|$rendered"
    }

    /**
     * Asal `enqueue` — event buffer karo; key resolve na ho toh
     * false (caller turant dispatch kare). Naya event purane ko
     * supersede karta hai; timer cancel karke naya lagta hai.
     * Delay = quiet window, par pehle event se `max_wait` cap.
     */
    fun enqueue(
        routeName: String,
        coalesce: WebhookCoalesceConfig,
        payload: JsonElement,
        eventType: String,
        prompt: String,
        deliveryId: String,
        nowSeconds: Double,
        profile: String?
    ): Boolean {
        val key = groupKey(routeName, coalesce.key, payload, eventType) ?: return false
        val existing = pending[key]
        val firstAt = existing?.firstAtSeconds ?: nowSeconds
        val count = (existing?.count ?: 0) + 1
        pending[key] = WebhookPendingEvent(
            payload = payload,
            prompt = prompt,
            deliveryId = deliveryId,
            firstAtSeconds = firstAt,
            count = count,
            routeName = routeName,
            eventType = eventType,
            profile = profile
        )
        timers.remove(key)?.cancel()
        val delaySeconds = minOf(
            coalesce.windowSeconds,
            maxOf(0.0, firstAt + coalesce.maxWaitSeconds - nowSeconds)
        )
        timers[key] = scope.launch {
            if (delaySeconds > 0) delay((delaySeconds * 1000).toLong())
            settle(key)
        }
        return true
    }

    /** Timer fire — group settle karke dispatch karo. */
    private fun settle(groupKey: String) {
        timers.remove(groupKey)
        val entry = pending.remove(groupKey) ?: return
        dispatch(entry)
    }

    /**
     * Asal `flush` — saare pending groups abhi dispatch karo
     * (disconnect/reconnect par drop nahi). Hard process kill par
     * bhi asal ki tarah current window ka buffer kho jata hai.
     */
    fun flush() {
        for (job in timers.values) job.cancel()
        timers.clear()
        val snapshot = pending.toMap()
        pending.clear()
        for ((_, entry) in snapshot) {
            runCatching { dispatch(entry) }
        }
    }

    /** Saaf karo bina dispatch kiye (test/shutdown ke liye). */
    fun clear() {
        for (job in timers.values) job.cancel()
        timers.clear()
        pending.clear()
    }
}
