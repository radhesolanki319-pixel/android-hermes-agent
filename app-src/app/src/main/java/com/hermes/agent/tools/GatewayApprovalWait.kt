package com.hermes.agent.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Blocking gateway approval wait (PARITY_LIST §6a: "Approval ke
 * dusre roop").
 *
 * Asal roop: `tools/approval_gateway_wait.py`
 * (`_await_gateway_decision` / `_await_coalesced_leader` /
 * `_poll_event` / `_ApprovalEntry`) + `tools/approval.py` ka
 * gateway queue hissa (`resolve_gateway_approval` /
 * `withdraw_gateway_approval` / `list_gateway_approvals` /
 * `ack_gateway_approval` / `has_blocking_approval` /
 * `pending_gateway_approval_count` /
 * `get_pending_gateway_approval` / `unregister_gateway_notify`).
 *
 * CLI ke synchronous `input()` flow ka aaina: agent thread pending
 * approval enqueue karke block hota hai jab tak user `/approve` /
 * `/deny` se use resolve na kare ya approval timeout na beet jaye.
 * Kai threads (parallel subagents, execute_code) ek saath block ho
 * sakte hain — har ek ka apna wait hota hai; `/approve` sabse purana
 * resolve karta hai, `/approve all` sabhi ko.
 *
 * Android roop ke farak (jaan-bujh kar):
 * - `threading.Event` ki jagah `CompletableDeferred` + 1s slices me
 *   poll (interrupt/timeout check) — coroutine ka raasta.
 * - Notify callback agent thread se UI/API tak approval pahunchata
 *   hai (gateway ka push nahi — app me pendingRequests flow hai).
 * - `preparing_terminal_approval` / `register_prepared_approval`
 *   (terminal batch) nahi hai — app me terminal batch nahi hai.
 * - `human_input_request` / approval hooks nahi hain — koi observer
 *   nahi hai. `settle` hook bhi nahi (tui_gateway ka withdraw
 *   yaha nahi hai).
 * - Heartbeat nahi hai — app me agent inactivity tracker nahi hai
 *   (gateway watchdog wala masla yaha nahi banta).
 */

/** Gateway approval ke chaar jawab — asal choice strings. */
const val GATEWAY_CHOICE_ONCE: String = "once"
const val GATEWAY_CHOICE_SESSION: String = "session"
const val GATEWAY_CHOICE_ALWAYS: String = "always"
const val GATEWAY_CHOICE_DENY: String = "deny"

/** Gateway approval ka default timeout (second) — asal `approvals.timeout` (300). */
const val GATEWAY_APPROVAL_TIMEOUT_SECONDS: Long = 300L

/** Ek pending approval ka data — asal `_ApprovalEntry.data`. */
data class GatewayApprovalData(
    val command: String,
    val description: String,
    val patternKey: String,
    val patternKeys: List<String>,
    val sessionKey: String,
    val surface: String = "gateway",
    /** Asal `uuid4().hex` — 32 hex chars, bina dash. */
    val requestId: String = UUID.randomUUID().toString().replace("-", "")
)

/** Wait ka natija — asal `_await_gateway_decision` ka dict roop. */
data class GatewayDecision(
    val resolved: Boolean,
    val choice: String?,
    val reason: String? = null,
    val cancelled: String? = null,
    val coalesced: Boolean = false,
    val notifyFailed: Boolean = false
)

/**
 * Observer-facing outcome — asal `_hook_choice`: cancel hua toh
 * "cancelled", warna choice ya "timeout".
 */
fun gatewayHookChoice(resolved: Boolean, choice: String?, cancelled: String?): String {
    if (cancelled != null) return "cancelled"
    return (choice ?: "timeout").takeIf { resolved } ?: "timeout"
}

/** Ek pending dangerous-command approval — asal `_ApprovalEntry`. */
class GatewayApprovalEntry(val data: GatewayApprovalData) {
    /** User ne prompt dekha (ack) — reconnecting client ke liye. */
    @Volatile
    var acknowledged: Boolean = false

    /** Jawab mile bina wait kyun khatm hua (interrupt/session end). */
    @Volatile
    var cancelled: String? = null

    /** User ka faisla: "once"|"session"|"always"|"deny" (null = abhi nahi). */
    @Volatile
    var result: String? = null

    /** `/deny <reason>` ka free-text reason — agent adapt kar sake. */
    @Volatile
    var reason: String? = null

    /** Wait karne wale ko jagane wala handle. */
    val deferred: CompletableDeferred<GatewayDecision> = CompletableDeferred()

    /** Replay-safe snapshot — asal `list_gateway_approvals` ka dict. */
    fun toMap(): Map<String, Any?> = mapOf(
        "request_id" to data.requestId,
        "command" to data.command,
        "description" to data.description,
        "pattern_key" to data.patternKey,
        "pattern_keys" to data.patternKeys,
        "session_key" to data.sessionKey,
        "surface" to data.surface
    )
}

/**
 * Gateway approval queue + blocking wait.
 *
 * Ek hi session ki ek jaisi concurrent approvals (wahi command +
 * pattern-key set) coalesce hoti hain: parallel tool calls warna N
 * ek jaise prompts bhejte jinhe user ko N baar approve karna padta.
 * Follower leader ka faisla apnata hai (`session`/`always`/`deny`/
 * timeout); `once` sirf leader ke execution ke liye hai, isliye
 * follower ko fresh prompt milta hai.
 */
class GatewayApprovalWait(
    var interruptBus: InterruptBus? = null,
    var timeoutSeconds: Long = GATEWAY_APPROVAL_TIMEOUT_SECONDS
) {
    private val lock = Any()
    private val queues = ConcurrentHashMap<String, MutableList<GatewayApprovalEntry>>()

    /**
     * Approval enqueue karo, notify karo, aur resolve/timeout/
     * interrupt tak block raho. `null` mile toh caller fresh prompt
     * de (leader ka `once` sirf leader ke liye tha).
     * Asal `_await_gateway_decision`.
     */
    suspend fun awaitDecision(
        sessionKey: String,
        data: GatewayApprovalData,
        notify: (Map<String, Any?>) -> Unit,
        /** Is wait ka timeout (second) — null ho toh gate ka default. */
        timeoutSeconds: Long? = null
    ): GatewayDecision? {
        val effectiveTimeout = timeoutSeconds ?: this.timeoutSeconds
        val leader = synchronized(lock) {
            queues[sessionKey]?.firstOrNull { entry ->
                entry.data.command == data.command &&
                    entry.data.patternKeys == data.patternKeys
            }
        }
        if (leader != null) {
            return awaitCoalescedLeader(sessionKey, leader, data, effectiveTimeout)
        }
        val entry = GatewayApprovalEntry(data)
        synchronized(lock) {
            queues.getOrPut(sessionKey) { ArrayList() }.add(entry)
        }
        try {
            notify(entry.toMap())
        } catch (_: Exception) {
            dropEntry(entry)
            return GatewayDecision(resolved = false, choice = null, notifyFailed = true)
        }
        return pollLeader(entry, sessionKey, effectiveTimeout)
    }

    /**
     * Pehle se pending ek jaisi approval ka intezaar karo — leader
     * ka faisla apnao. Asal `_await_coalesced_leader`.
     */
    private suspend fun awaitCoalescedLeader(
        sessionKey: String,
        leader: GatewayApprovalEntry,
        @Suppress("UNUSED_PARAMETER") data: GatewayApprovalData,
        timeoutSeconds: Long
    ): GatewayDecision? {
        val deadlineMs = System.currentTimeMillis() + timeoutSeconds * 1000
        while (true) {
            if (interruptBus?.isInterrupted(sessionKey) == true) {
                // Sirf apne follower ko deny — leader apna signal khud sambhalta hai.
                return GatewayDecision(
                    resolved = true, choice = GATEWAY_CHOICE_DENY,
                    cancelled = "turn interrupted", coalesced = true
                )
            }
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) {
                return GatewayDecision(resolved = false, choice = null, coalesced = true)
            }
            val done = withTimeoutOrNull(minOf(1000L, remaining)) {
                leader.deferred.await()
            }
            if (done != null) {
                if (done.choice == GATEWAY_CHOICE_ONCE) {
                    // Single-use consent sirf leader ke execution ke liye — fresh prompt chahiye.
                    return null
                }
                return done.copy(coalesced = true)
            }
        }
    }

    /**
     * Leader ka wait — 1s slices me interrupt/deadline check (asal
     * `_poll_event`). Deadline ke baad bhi entry.result padha jata
     * hai: deadline check aur queue se hatane ke beech aaya jawab
     * jawab hi hai, timeout nahi (#112548).
     */
    private suspend fun pollLeader(
        entry: GatewayApprovalEntry,
        sessionKey: String,
        timeoutSeconds: Long
    ): GatewayDecision {
        val deadlineMs = System.currentTimeMillis() + timeoutSeconds * 1000
        while (true) {
            if (interruptBus?.isInterrupted(sessionKey) == true) {
                val cause = "turn interrupted"
                synchronized(lock) {
                    entry.cancelled = cause
                    removeFromQueue(entry)
                }
                val decision = GatewayDecision(
                    resolved = true, choice = GATEWAY_CHOICE_DENY, cancelled = cause
                )
                entry.deferred.complete(decision)
                return decision
            }
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) {
                synchronized(lock) {
                    val lateChoice = entry.result
                    removeFromQueue(entry)
                    return if (lateChoice != null) {
                        GatewayDecision(
                            resolved = true, choice = lateChoice, reason = entry.reason
                        )
                    } else {
                        GatewayDecision(resolved = false, choice = null)
                    }
                }
            }
            val done = withTimeoutOrNull(minOf(1000L, remaining)) {
                entry.deferred.await()
            }
            if (done != null) return done
        }
    }

    private fun removeFromQueue(entry: GatewayApprovalEntry) {
        val queue = queues[entry.data.sessionKey] ?: return
        queue.remove(entry)
        if (queue.isEmpty()) queues.remove(entry.data.sessionKey)
    }

    private fun dropEntry(entry: GatewayApprovalEntry) {
        synchronized(lock) { removeFromQueue(entry) }
    }

    /**
     * Waiting agent thread(s) ko unblock karo — asal
     * `resolve_gateway_approval`. `resolveAll` sab pending resolve
     * karta hai (`/approve all`); warna sabse purana (FIFO) ya
     * `requestId` wala. Resolve hone walon ki ginati wapas do.
     */
    fun resolve(
        sessionKey: String,
        choice: String,
        resolveAll: Boolean = false,
        reason: String? = null,
        requestId: String? = null
    ): Int {
        val targets: List<GatewayApprovalEntry>
        synchronized(lock) {
            val queue = queues[sessionKey] ?: return 0
            if (requestId != null) {
                targets = queue.filter { it.data.requestId == requestId }
                if (targets.isEmpty()) return 0
                queue.removeAll(targets.toSet())
            } else if (resolveAll) {
                targets = queue.toList()
                queue.clear()
            } else {
                if (queue.isEmpty()) return 0
                targets = listOf(queue.removeAt(0))
            }
            if (queue.isEmpty()) queues.remove(sessionKey)
            // Entry hatana aur outcome commit karna ek hi critical
            // section hai: waiter deadline check ke baad `result`
            // padhta hai, isliye yaha ack hua choice kabhi
            // pop-and-lost timeout nahi banta (#112548).
            for (entry in targets) {
                entry.result = choice
                if (reason != null) entry.reason = reason
                entry.deferred.complete(
                    GatewayDecision(resolved = true, choice = choice, reason = entry.reason)
                )
            }
        }
        return targets.size
    }

    /** Kisi bhi session me `requestId` wala resolve karo (API/UI ke liye). */
    fun resolveById(requestId: String, choice: String, reason: String? = null): Boolean {
        val sessionKey = synchronized(lock) {
            queues.entries.firstOrNull { (_, queue) ->
                queue.any { it.data.requestId == requestId }
            }?.key
        } ?: return false
        return resolve(sessionKey, choice, reason = reason, requestId = requestId) > 0
    }

    /**
     * Ek pending approval wapas lo — koi jawab de hi nahi sakta
     * (client prompt render nahi kar sakta). Waiter turant `cancelled`
     * ke saath jagta hai — withdrawal hai, user deny nahi. Asal
     * `withdraw_gateway_approval`.
     */
    fun withdraw(sessionKey: String, requestId: String, cause: String): Boolean {
        synchronized(lock) {
            val queue = queues[sessionKey] ?: return false
            val entry = queue.firstOrNull { it.data.requestId == requestId } ?: return false
            queue.remove(entry)
            if (queue.isEmpty()) queues.remove(sessionKey)
            entry.cancelled = cause
            entry.deferred.complete(
                GatewayDecision(resolved = true, choice = null, cancelled = cause)
            )
        }
        return true
    }

    /** Kisi bhi session me `requestId` wala wapas lo. */
    fun withdrawById(requestId: String, cause: String): Boolean {
        val sessionKey = synchronized(lock) {
            queues.entries.firstOrNull { (_, queue) ->
                queue.any { it.data.requestId == requestId }
            }?.key
        } ?: return false
        return withdraw(sessionKey, requestId, cause)
    }

    /** Ek session ke unresolved approvals — replay-safe snapshots. */
    fun list(sessionKey: String): List<Map<String, Any?>> {
        synchronized(lock) {
            return queues[sessionKey]?.map { it.toMap() } ?: emptyList()
        }
    }

    /** Client ko mila — asal `ack_gateway_approval`. */
    fun ack(sessionKey: String, requestId: String): Boolean {
        synchronized(lock) {
            val entry = queues[sessionKey]?.firstOrNull { it.data.requestId == requestId }
                ?: return false
            entry.acknowledged = true
            return true
        }
    }

    /** Session par koi blocking approval intezaar kar raha hai? */
    fun hasBlocking(sessionKey: String): Boolean {
        synchronized(lock) { return !queues[sessionKey].isNullOrEmpty() }
    }

    /** Saare sessions me unresolved approvals ki kul ginati. */
    fun pendingCount(): Int {
        synchronized(lock) { return queues.values.sumOf { it.size } }
    }

    /** Sabse purana unresolved approval (reconnecting client ke liye). */
    fun oldest(sessionKey: String): Map<String, Any?>? {
        synchronized(lock) { return queues[sessionKey]?.firstOrNull()?.toMap() }
    }

    /**
     * Session ke saare waiters ko jagao (agent run khatm / interrupt)
     * taaki koi hamesha block na rahe — asal
     * `unregister_gateway_notify` ka wake-all hissa.
     */
    fun unregister(sessionKey: String) {
        val entries = synchronized(lock) {
            queues.remove(sessionKey) ?: emptyList()
        }
        for (entry in entries) {
            entry.deferred.complete(
                GatewayDecision(
                    resolved = true, choice = null,
                    cancelled = "the turn ended before the prompt was answered"
                )
            )
        }
    }
}
