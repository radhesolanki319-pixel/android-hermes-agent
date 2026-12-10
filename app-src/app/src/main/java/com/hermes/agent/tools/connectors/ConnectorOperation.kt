package com.hermes.agent.tools.connectors

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Connection operation — PARITY_LIST §6a `manage_connections`.
 *
 * Asal roop: `tools/connectors/operation.py` — ek `manage_connections`
 * call ke peeche ka operation. Sirf data, koi I/O nahi (asal docstring
 * bhi yahi kehti hai). Card/watcher wala live loop yaha nahi hai;
 * no-card wala detached result ([ManageConnectionsEngine]) isi
 * machine ko chalata hai.
 *
 * Threading: asal me lock + wake Event hain (card thread + watcher
 * thread); Android engine single-threaded chalta hai, isliye yaha
 * lock nahi — `transition`/`refresh`/`settle` wahi state machine
 * chalate hain.
 */
class IllegalTransition(message: String) : IllegalArgumentException(message)

/** Ek operation ki deadline — asal `OPERATION_DEADLINE_SECONDS` (config nahi). */
const val OPERATION_DEADLINE_SECONDS: Double = 300.0

data class ConnectorTarget(
    val name: String,
    val kind: String,
    val action: String,
    var state: TargetState = TargetState.PENDING,
    var detail: String = "",
    var instructions: String = "",
    var connectUrl: String? = null,
    /** Mint ne banaya/dekha vendor account. Desktop transport ki id nahi. */
    var connectionId: String? = null,
    var attempt: String? = null,
    /** Watcher dobara kab padh sakta hai (429 ke Retry-After se). */
    var nextReadAt: Double = 0.0,
    /** MCP install ko abhi chahiye credentials ({name, prompt, required}). */
    var requiredEnv: List<JsonObject> = emptyList(),
    /** Transition se aane wale extra fields (`tools` jaisi). */
    var extra: Map<String, JsonElement> = emptyMap(),
    /** Install ka charan — sirf `initiated` row par dikhta hai. */
    var phase: String? = null
) {
    val resolved: Boolean
        get() = resolves(kind, state)

    /** Asal `Target.snapshot` — key kram bhi wahi. */
    fun snapshot(withUrl: Boolean = true): JsonObject = buildJsonObject {
        put("name", name)
        put("kind", kind)
        put("action", action)
        put("state", state.value)
        put("resolved", resolved)
        if (phase != null && state == TargetState.INITIATED) put("phase", phase)
        if (detail.isNotEmpty()) put("detail", detail)
        if (instructions.isNotEmpty()) put("instructions", instructions)
        if (withUrl && connectUrl != null) put("connect_url", connectUrl)
        if (connectionId != null) put("connection_id", connectionId)
        if (attempt != null) put("attempt", attempt)
        if (requiredEnv.isNotEmpty()) {
            put("required_env", JsonArray(requiredEnv))
        }
        for ((key, value) in extra) put(key, value)
    }
}

class ConnectionOperation(
    val targets: List<ConnectorTarget>,
    val sessionKey: String = "",
    val toolCallId: String? = null,
    val opId: String = UUID.randomUUID().toString().replace("-", "").take(12),
    val createdAt: Double = System.currentTimeMillis() / 1000.0,
    val deadlineAt: Double = 0.0,
    /** Clock abhi — oracle test ke liye injectable. */
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 }
) {
    val deadline: Double = if (deadlineAt != 0.0) deadlineAt else createdAt + OPERATION_DEADLINE_SECONDS
    var settledAt: Double? = null
        private set
    var settledBy: SettleReason? = null
        private set
    var seq: Int = 0
        private set
    private var settledSnapshot: JsonObject? = null

    val settled: Boolean
        get() = settledAt != null

    val allResolved: Boolean
        get() = targets.isNotEmpty() && targets.all { it.resolved }

    fun remainingSeconds(now: Double? = null): Double =
        maxOf(0.0, deadline - (now ?: nowSeconds()))

    fun target(name: String): ConnectorTarget? = targets.firstOrNull { it.name == name }

    /**
     * Ek target ko badlo; contract tay karta hai actor ko ijazat hai
     * ya nahi. Pehle se wahi state ho toh kuch nahi hota (None) —
     * detail/connect_url bhi tab nahi badalte (asal wahi karta hai).
     * Settlement ke baad bhi chal sakta hai: frozen result waisa hi
     * rehta hai.
     */
    fun transition(
        name: String,
        to: TargetState,
        actor: Actor,
        detail: String? = null,
        connectUrl: String? = null,
        connectionId: String? = null,
        attempt: String? = null,
        extra: Map<String, JsonElement>? = null
    ): Map<String, String>? {
        val target = target(name) ?: throw IllegalTransition("unknown target '$name'")
        val from = target.state
        if (from == to) return null
        if (allowed(target.kind, from, to) != actor) {
            throw IllegalTransition(
                "${target.kind} $name: ${from.value} -> ${to.value} by ${actor.value}"
            )
        }
        target.state = to
        if (detail != null) target.detail = detail
        if (connectUrl != null) target.connectUrl = connectUrl
        if (connectionId != null) target.connectionId = connectionId
        if (attempt != null) target.attempt = attempt
        if (extra != null) target.extra = extra
        bumpLocked()
        // change["detail"] = lagoo hone ke BAAD wala detail (asal wahi karta hai).
        return mapOf(
            "target" to name,
            "from" to from.value,
            "to" to to.value,
            "actor" to actor.value,
            "detail" to target.detail
        )
    }

    /**
     * Link/detail/phase badlo bina state badle (dobara fail, ya install
     * ka agla charan). `actor` batata hai naya text kisne likha.
     */
    fun refresh(
        name: String,
        connectUrl: String?,
        detail: String,
        actor: Actor = Actor.USER,
        phase: String? = null
    ) {
        val target = target(name) ?: throw IllegalTransition("unknown target '$name'")
        target.connectUrl = connectUrl
        target.detail = detail
        target.phase = phase
        bumpLocked()
    }

    private fun bumpLocked(): JsonObject {
        if (settledSnapshot == null) seq += 1
        return resultLocked()
    }

    private fun snapshotLocked(withUrls: Boolean = true): JsonObject {
        return buildJsonObject {
            put("op_id", opId)
            put("seq", seq)
            put("deadline_at", deadline)
            settledAt?.let { put("settled_at", it) } ?: put("settled_at", JsonNull)
            settledBy?.let { put("settled_by", it.value) } ?: put("settled_by", JsonNull)
            put("targets", JsonArray(targets.map { it.snapshot(withUrl = withUrls) }))
        }
    }

    private fun resultLocked(withUrls: Boolean = true): JsonObject {
        val frozen = settledSnapshot
        if (frozen != null) {
            val targets = frozen["targets"] as JsonArray
            val pruned = targets.map { element ->
                val obj = element as JsonObject
                if (!withUrls) buildJsonObject {
                    for ((k, v) in obj) if (k != "connect_url") put(k, v)
                } else obj
            }
            return buildJsonObject {
                for ((k, v) in frozen) {
                    if (k != "targets") put(k, v)
                }
                put("targets", JsonArray(pruned))
            }
        }
        return snapshotLocked(withUrls = withUrls)
    }

    fun snapshot(withUrls: Boolean = true): JsonObject = resultLocked(withUrls = withUrls)

    /**
     * Asal `ConnectionOperation.result`: har target se `connection_id`
     * aur `resolved` hat jate hain (card ka flag; model state padhta
     * hai). Settle ho chuka ho toh har target se `instructions` bhi
     * hat jata hai (card ka text); MCP target ke `tools` hon toh
     * `tools_listing` judta hai ([toolsListingProvider] se).
     */
    fun result(
        withUrls: Boolean = true,
        toolsListingProvider: ((List<String>) -> String?)? = null
    ): JsonObject {
        val locked = resultLocked(withUrls = withUrls)
        val targets = (locked["targets"] as JsonArray).map { element ->
            val obj = element as JsonObject
            buildJsonObject {
                for ((k, v) in obj) {
                    if (k == "connection_id" || k == "resolved") continue
                    put(k, v)
                }
            }
        }
        val out = buildJsonObject {
            for ((k, v) in locked) {
                if (k != "targets") put(k, v)
            }
            put("targets", JsonArray(targets))
        }
        if (locked["settled_at"] !is JsonNull) {
            val settledTargets = targets.map { obj ->
                var target = buildJsonObject {
                    for ((k, v) in obj) if (k != "instructions") put(k, v)
                }
                val tools = (obj["tools"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (obj["kind"] is JsonPrimitive &&
                    (obj["kind"] as JsonPrimitive).contentOrNull == "mcp" &&
                    !tools.isNullOrEmpty()
                ) {
                    val listing = toolsListingProvider?.invoke(tools)
                    if (!listing.isNullOrEmpty()) {
                        target = buildJsonObject {
                            for ((k, v) in target) put(k, v)
                            put("tools_listing", listing)
                        }
                    }
                }
                target
            }
            return buildJsonObject {
                for ((k, v) in out) {
                    if (k != "targets") put(k, v)
                }
                put("targets", JsonArray(settledTargets))
            }
        }
        return out
    }

    /**
     * Compare-and-set: pehli baar hi jamta hai. Har unresolved target
     * `not_connected` ho jata hai; frozen snapshot uske baad ka hai.
     */
    fun settle(by: SettleReason, now: Double? = null): Boolean {
        if (settledAt != null) return false
        settledAt = now ?: nowSeconds()
        settledBy = by
        for (target in targets) {
            if (!target.resolved) target.state = TargetState.NOT_CONNECTED
        }
        settledSnapshot = bumpLocked()
        return true
    }

    fun settleIfAllResolved(): Boolean =
        allResolved && settle(SettleReason.ALL_RESOLVED)
}
