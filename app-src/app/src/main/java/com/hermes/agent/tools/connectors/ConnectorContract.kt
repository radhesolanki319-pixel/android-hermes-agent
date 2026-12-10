package com.hermes.agent.tools.connectors

/**
 * Connection contract — PARITY_LIST §6a `manage_connections`.
 *
 * Asal roop: `tools/connectors/contract.py` — woh states jinse ek
 * target guzarta hai, kaun sa actor kaun sa kadam utha sakta hai, aur
 * operation kis wajah se settle hota hai. `operation.py` ise lagu
 * karta hai; desktop iski generated copy padhta hai.
 *
 * Android roop: card/watcher wala live loop yaha nahi hai (koi desktop
 * card surface nahi) — sirf no-card wala detached result
 * ([ManageConnectionsEngine]) chalta hai. Contract wahi hai, taaki
 * kal card aane par yahi machine kaam aaye.
 */
enum class TargetState(val value: String) {
    PENDING("pending"),
    INITIATED("initiated"),
    CONNECTED("connected"),
    SKIPPED("skipped"),
    FAILED("failed"),
    EXPIRED("expired"),
    /** settle() har unresolved target par lagata hai; kabhi transition target nahi. */
    NOT_CONNECTED("not_connected");

    companion object {
        fun fromValue(value: String): TargetState? =
            entries.firstOrNull { it.value == value }
    }
}

enum class Actor(val value: String) {
    USER("user"),
    BACKEND_WATCHER("backend_watcher"),
    CLOCK("clock")
}

enum class SettleReason(val value: String) {
    ALL_RESOLVED("all_resolved"),
    CONTINUE("continue"),
    DEADLINE("deadline"),
    INTERRUPT("interrupt")
}

val CONNECTOR_KINDS: List<String> = listOf("connector", "mcp", "plugin", "skill")

val RESOLVED_STATES: Set<TargetState> = setOf(TargetState.CONNECTED, TargetState.SKIPPED)

/**
 * Ek failed catalog row bhi done hai: host install chala chuka hai aur
 * row me wajah likhi hai. Use khula ginna model ka turn deadline tak
 * rok deta tha jabki koi click karne wala tha hi nahi.
 */
fun resolves(kind: String, state: TargetState): Boolean {
    if (kind == "plugin" || kind == "skill") {
        return state == TargetState.CONNECTED || state == TargetState.SKIPPED ||
            state == TargetState.FAILED
    }
    return state in RESOLVED_STATES
}

private typealias Edge = Triple<String, TargetState, TargetState>

/** (kind, from) -> {to: use uthane wala ekmatra actor}. */
private val TRANSITIONS: Map<Pair<String, TargetState>, Map<TargetState, Actor>> =
    buildMap {
        val connectorEdges: Map<TargetState, Map<TargetState, Actor>> = mapOf(
            TargetState.PENDING to mapOf(
                TargetState.INITIATED to Actor.BACKEND_WATCHER,
                TargetState.FAILED to Actor.BACKEND_WATCHER,
                TargetState.SKIPPED to Actor.USER
            ),
            TargetState.INITIATED to mapOf(
                TargetState.CONNECTED to Actor.BACKEND_WATCHER,
                TargetState.FAILED to Actor.BACKEND_WATCHER,
                TargetState.EXPIRED to Actor.CLOCK,
                TargetState.SKIPPED to Actor.USER
            ),
            TargetState.FAILED to mapOf(
                TargetState.INITIATED to Actor.USER,
                TargetState.SKIPPED to Actor.USER
            ),
            TargetState.EXPIRED to mapOf(
                TargetState.INITIATED to Actor.USER,
                TargetState.SKIPPED to Actor.USER
            )
        )
        for ((from, edges) in connectorEdges) {
            put("connector" to from, edges)
        }
        // MCP entry: connector jaisi hi edges.
        val mcpEdges: Map<TargetState, Map<TargetState, Actor>> = mapOf(
            TargetState.PENDING to mapOf(
                TargetState.INITIATED to Actor.BACKEND_WATCHER,
                TargetState.FAILED to Actor.BACKEND_WATCHER,
                TargetState.SKIPPED to Actor.USER
            ),
            TargetState.INITIATED to mapOf(
                TargetState.CONNECTED to Actor.BACKEND_WATCHER,
                TargetState.FAILED to Actor.BACKEND_WATCHER,
                TargetState.SKIPPED to Actor.USER
            ),
            TargetState.FAILED to mapOf(
                TargetState.INITIATED to Actor.USER,
                TargetState.SKIPPED to Actor.USER
            )
        )
        for ((from, edges) in mcpEdges) {
            put("mcp" to from, edges)
        }
        // `manage_catalog` ki rows MCP entry ki tarah install hoti hain.
        for (kind in listOf("plugin", "skill")) {
            for ((from, edges) in mcpEdges) {
                put(kind to from, edges)
            }
        }
    }

/** Is kadam ko kaun utha sakta hai (na ho toh null = mana). */
fun allowed(kind: String, current: TargetState, to: TargetState): Actor? =
    TRANSITIONS[kind to current]?.get(to)
