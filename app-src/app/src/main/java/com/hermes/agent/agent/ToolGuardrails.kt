package com.hermes.agent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * Tool-call loop guardrails — §1 PARITY_LIST wala hissa.
 *
 * Asal roop: `agent/tool_guardrails.py` (poora controller) +
 * `agent/tool_result_classification.py` ke woh do sahayak jo
 * controller istemal karta hai (`file_mutation_result_landed`,
 * `is_guardrail_refusal`).
 *
 * Controller side-effect free hai: woh sirf per-turn tool-call
 * observations track karke faisle (decisions) deta hai — runtime
 * (HermesAgent ka tool round) faisla karta hai ki faisla warning
 * guidance bane, synthetic tool result bane, ya controlled turn
 * halt. Teen paratein:
 *
 * 1. **before_call** — call chalne se pehle: per-turn loop caps
 *    (web_search / delegate_task — hard stop setting se alag,
 *    hamesha lagu) aur, hard stop on ho toh, exact-failure /
 *    idempotent-no-progress wale BLOCK faisle. Block hui call
 *    chalti hi nahi; uski jagah synthetic result jata hai.
 * 2. **after_call** — call ke baad: fail streaks (exact-args aur
 *    same-tool) aur idempotent no-progress streak par warn / halt
 *    faisle. Warning kabhi execution nahi rokti — woh natije me
 *    guidance bankar judti hai.
 * 3. **observe_call** — identical-call stall guard: lagatar ek
 *    jaise (tool, args, result) calls par notice, 2nd byte-identical
 *    repeat se result ki jagah chhota reference stub, aur repeating
 *    multi-call cycles (A,B,A,B...) ki pehchan. Pollers
 *    (process_manage, *_get_result, *_poll) notice se exempt hain.
 *
 * ApprovalGate se iska koi lena-dena nahi: gate dispatch ke andar
 * apni jagah par hai; guardrails uske aas-paas ki ek aur parat hai
 * (asal me bhi guardrail `before_call` policy ke baad, dispatch se
 * pehle chalta hai, aur anumati wale faisle usse nahi badalte).
 *
 * Android wale farak (asal se, saaf likhe):
 * - Args yaha `JsonObject` (kotlinx) hain, Python ke Mapping ki
 *   jagah; canonical JSON (sorted keys, compact separators) aur
 *   SHA-256 hash ki soch wahi hai — hash sirf process ke andar
 *   istemal hota hai, isliye Python se byte-barabar hona zaroori
 *   nahi, sirf ek hi turn ke andar sthir hona chahiye.
 * - `file_mutation_result_landed` ka write_file niyam asal wala
 *   (`bytes_written` key) bhi rakhta hai aur app ke apne write_file
 *   natije ka roop bhi (`verified: true` + `bytes`) — app ka
 *   write_file on-disk hash verify karke hi success deta hai,
 *   isliye `verified` hi yaha landed ka saboot hai. patch ka niyam
 *   asal jaisa hi hai (`success == true`), jo app ke patch natije
 *   me pehle se hai.
 * - SHA-256 ke liye UTF-8 encode hota hai; Python surrogatepass
 *   bhejta hai — unpaired surrogate wale natije ka hash alag pad
 *   sakta hai, par streak pehchan ek turn ke andar dono baar ek
 *   hi encode se hoti hai, isliye vyavhaar nahi badalta.
 * - `recordPersistedResult` port hai, par app me tool results ka
 *   file-spillover abhi hai hi nahi, isliye stub me persisted-path
 *   wali line kabhi nahi judti (asal me bhi sirf spillover wale
 *   natijo par judti hai).
 */

// ===========================================================================
// Tool result classification — asal `agent/tool_result_classification.py`
// ===========================================================================

object ToolResultClassification {

    /** Harness refusal ka nishan key (asal `GUARDRAIL_REFUSAL_KEY`). */
    const val GUARDRAIL_REFUSAL_KEY = "guardrail_refusal"

    /** Sirf yehi do tool file mutation karte hain (asal set). */
    val FILE_MUTATING_TOOL_NAMES: Set<String> = setOf("write_file", "patch")

    /**
     * True jab natija harness ka refusal ho (redundant call par
     * roka gaya) — body me `"error"` hota hai taaki model ruke,
     * par kuch fail nahi hua; failure ginati me yeh NAHI aata.
     */
    fun isGuardrailRefusal(result: String?): Boolean {
        if (result == null) return false
        val data = safeJsonParse(result.trim()) as? JsonObject ?: return false
        return jsonBool(data[GUARDRAIL_REFUSAL_KEY]) == true
    }

    /**
     * True jab file mutation ka natija saabit kare ki likhai zameen
     * par utri (landed). Error wala natija kabhi landed nahi.
     */
    fun fileMutationResultLanded(toolName: String, result: String?): Boolean {
        if (toolName !in FILE_MUTATING_TOOL_NAMES || result == null) return false
        val data = safeJsonParse(result.trim()) as? JsonObject ?: return false
        if (jsonTruthy(data["error"])) return false
        return when (toolName) {
            // Asal: "bytes_written" in data. App ka roop: verified+bytes (upar note dekho).
            "write_file" -> data.containsKey("bytes_written") ||
                (jsonBool(data["verified"]) == true && data.containsKey("bytes"))
            "patch" -> jsonBool(data["success"]) == true
            else -> false
        }
    }
}

/** JSON primitive ko Boolean me padho — string ho toh null (asal `is True`/`is False` jaanch). */
private fun jsonBool(element: JsonElement?): Boolean? {
    val prim = element as? JsonPrimitive ?: return null
    if (prim is JsonNull || prim.isString) return null
    return prim.content.toBooleanStrictOrNull()
}

/** Python ki truthiness (error key ke liye): null/false/0/khaali-string jhooth, baaki sach. */
private fun jsonTruthy(element: JsonElement?): Boolean {
    if (element == null || element is JsonNull) return false
    if (element is JsonPrimitive) {
        if (element.isString) return element.content.isNotEmpty()
        return element.content != "false" && element.content != "0" && element.content != "0.0"
    }
    return true
}

/** Asal `utils.safe_json_loads` — kharab JSON par null, crash kabhi nahi. */
private fun safeJsonParse(text: String): JsonElement? = try {
    Json.parseToJsonElement(text)
} catch (e: Exception) {
    null
}

// ===========================================================================
// Tool-naamo ki soochiyan — asal ke frozensets, hu-ba-hu
// ===========================================================================

/** Bina side-effect wale tools — ek jaise natije ki streak "no progress" gini jati hai. */
val IDEMPOTENT_TOOL_NAMES: Set<String> = setOf(
    "read_file", "search_files", "web_search", "web_extract", "session_search", "skill_view", "skills_list",
    "browser_snapshot", "browser_console", "browser_get_images", "mcp_filesystem_read_file",
    "mcp_filesystem_read_text_file", "mcp_filesystem_read_multiple_files", "mcp_filesystem_list_directory",
    "mcp_filesystem_list_directory_with_sizes", "mcp_filesystem_directory_tree", "mcp_filesystem_get_file_info",
    "mcp_filesystem_search_files"
)

/** State badalne wale tools — yeh idempotent kabhi nahi gine jate. */
val MUTATING_TOOL_NAMES: Set<String> = setOf(
    "terminal", "execute_code", "write_file", "patch", "todo_list", "memory", "skill_manage",
    "browser_click", "browser_type", "browser_press", "browser_scroll", "browser_navigate",
    "send_message", "cronjob_manage", "delegate_task", "process_manage"
)

/** Pollers: sahi dhang se ek hi args se baar-baar bulaye jate hain; identical-call NOTICE inpar nahi lagta. */
val STALL_GUARD_REPEATABLE_TOOLS: Set<String> = setOf("process_manage")
private val STALL_GUARD_REPEATABLE_SUFFIXES = listOf("_get_result", "_poll")

/** Nth lagatar identical (tool, args, result) call par notice lagta hai; 3 = ek double-check ki chhoot. */
const val STALL_GUARD_IDENTICAL_CALL_THRESHOLD = 3

/** Repeating multi-call cycles ki sabse lambi period jo pakdi jati hai. */
const val STALL_GUARD_MAX_CYCLE_PERIOD = 4

/** Cycle pehchan ke liye rakhi gayi history (calls). */
const val STALL_GUARD_CYCLE_HISTORY = 64

/** 2nd byte-identical repeat se duplicate natija stub banta hai — isse chhote natijo par nahi, error par kabhi nahi. */
const val IDENTICAL_RESULT_STUB_MIN_CHARS = 512
private const val RESULT_STUB_ARGS_PREVIEW_CHARS = 120

/**
 * Jinke "failure" aam kaam ka output hain (red test run, khaali grep,
 * page timeout). same_tool_failure (ALAG commands) inhe kabhi halt
 * nahi karta; sirf exact-args replay ya identical-result streak kar
 * sakta hai.
 */
val FAILURE_TOLERANT_TOOL_NAMES: Set<String> = setOf(
    "terminal", "execute_code", "process_manage", "process", "browser_navigate", "web_extract"
)

/**
 * Inme se kisi ki safal call is turn ki har failing signature ke
 * liye progress saabit karti hai: agla retry naya experiment hai
 * (edit -> re-run), replay nahi.
 */
val PROGRESS_RESET_TOOL_NAMES: Set<String> = setOf(
    "write_file", "patch", "terminal", "execute_code", "browser_click", "browser_type", "browser_press",
    "browser_navigate", "process_manage", "process", "delegate_task", "send_message", "cronjob",
    "cronjob_manage", "todo", "todo_list", "memory", "skill_manage"
)

private const val DEFAULT_MAX_WEB_SEARCHES_PER_TURN = 50
private const val DEFAULT_MAX_SUBAGENTS_PER_TURN = 50

/** Interactive surfaces + bounded supervised loops — inpar warn-only default rehta hai. */
private val ATTENDED_PLATFORMS: Set<String> = setOf("cli", "tui", "desktop", "acp", "subagent", "api_server")

/** Kya yeh tool identical-call notice se exempt hai (poller hai)? */
fun isStallGuardRepeatable(toolName: String): Boolean =
    toolName in STALL_GUARD_REPEATABLE_TOOLS ||
        STALL_GUARD_REPEATABLE_SUFFIXES.any { toolName.endsWith(it) }

/** True gateway/cron jaise unattended platforms ke liye (asal `_is_non_interactive_platform`). */
private fun isNonInteractivePlatform(platform: String?): Boolean {
    val p = platform?.trim()?.lowercase()
    if (p.isNullOrEmpty()) return false
    return p !in ATTENDED_PLATFORMS
}

// ===========================================================================
// Config — asal `LoopCapConfig` + `ToolCallGuardrailConfig.from_mapping`
// ===========================================================================

/**
 * Per-turn sakht seemayein: web_search calls / subagent spawns ki
 * kul ginati (repeats nahi). `hard_stop_enabled` se alag hamesha
 * lagu; `0` = seema band.
 */
data class LoopCapConfig(
    val maxWebSearches: Int = DEFAULT_MAX_WEB_SEARCHES_PER_TURN,
    val maxSubagents: Int = DEFAULT_MAX_SUBAGENTS_PER_TURN
) {
    companion object {
        /** `tool_loop_guardrails.loop_caps` hisse se banao. */
        fun fromMapping(data: Map<String, Any?>?): LoopCapConfig {
            if (data == null) return LoopCapConfig()
            val d = LoopCapConfig()
            return LoopCapConfig(
                maxWebSearches = intAtLeast(data["max_web_searches"], d.maxWebSearches, 0),
                maxSubagents = intAtLeast(data["max_subagents"], d.maxSubagents, 0)
            )
        }
    }
}

/**
 * Per-turn tool-call loop pehchan ki thresholds. Warnings kabhi
 * execution nahi rokti; hard stops interactive platforms par
 * opt-in hain, unattended (gateway/cron) platforms par default on.
 */
data class ToolCallGuardrailConfig(
    val warningsEnabled: Boolean = true,
    val hardStopEnabled: Boolean = false,
    val nonInteractiveHardStopEnabled: Boolean = true,
    val exactFailureWarnAfter: Int = 2,
    val exactFailureBlockAfter: Int = 5,
    val sameToolFailureWarnAfter: Int = 3,
    val sameToolFailureHaltAfter: Int = 8,
    val noProgressWarnAfter: Int = 2,
    val noProgressBlockAfter: Int = 5,
    val idempotentTools: Set<String> = IDEMPOTENT_TOOL_NAMES,
    val mutatingTools: Set<String> = MUTATING_TOOL_NAMES,
    val loopCaps: LoopCapConfig = LoopCapConfig()
) {
    companion object {
        /**
         * `tool_loop_guardrails` config hisse se banao; nested
         * `warn_after` / `hard_stop_after` flat legacy keys par
         * jeet-te hain (asal `from_mapping`).
         */
        fun fromMapping(
            data: Map<String, Any?>?,
            platform: String? = null
        ): ToolCallGuardrailConfig {
            val map: Map<String, Any?> = data ?: emptyMap()
            val d = ToolCallGuardrailConfig()
            val warnings = asBool(map["warnings_enabled"], d.warningsEnabled)
            var hardStop = asBool(map["hard_stop_enabled"], d.hardStopEnabled)
            val nonInteractive =
                asBool(map["non_interactive_hard_stop_enabled"], d.nonInteractiveHardStopEnabled)
            if (nonInteractive && isNonInteractivePlatform(platform)) {
                hardStop = true
            }

            fun threshold(flatKey: String, sectionName: String, nestedKey: String, default: Int): Int {
                val section = map[sectionName] as? Map<*, *>
                val nested = if (section != null) {
                    val entry = section.entries.firstOrNull { it.key == nestedKey }
                    if (entry != null) entry.value else map[flatKey]
                } else {
                    map[flatKey]
                }
                return intAtLeast(nested, default, 1)
            }

            return ToolCallGuardrailConfig(
                warningsEnabled = warnings,
                hardStopEnabled = hardStop,
                nonInteractiveHardStopEnabled = nonInteractive,
                exactFailureWarnAfter = threshold("exact_failure_warn_after", "warn_after", "exact_failure", d.exactFailureWarnAfter),
                sameToolFailureWarnAfter = threshold("same_tool_failure_warn_after", "warn_after", "same_tool_failure", d.sameToolFailureWarnAfter),
                noProgressWarnAfter = threshold("no_progress_warn_after", "warn_after", "idempotent_no_progress", d.noProgressWarnAfter),
                exactFailureBlockAfter = threshold("exact_failure_block_after", "hard_stop_after", "exact_failure", d.exactFailureBlockAfter),
                sameToolFailureHaltAfter = threshold("same_tool_failure_halt_after", "hard_stop_after", "same_tool_failure", d.sameToolFailureHaltAfter),
                noProgressBlockAfter = threshold("no_progress_block_after", "hard_stop_after", "idempotent_no_progress", d.noProgressBlockAfter),
                loopCaps = LoopCapConfig.fromMapping(mapValueAsMap(map["loop_caps"]))
            )
        }
    }
}

/** Config ke nested hisse ko `Map<String, Any?>` me badlo (na ho toh null). */
private fun mapValueAsMap(value: Any?): Map<String, Any?>? {
    if (value !is Map<*, *>) return null
    val out = LinkedHashMap<String, Any?>()
    for ((k, v) in value) {
        if (k is String) out[k] = v
    }
    return out
}

private val BOOL_WORDS: Map<String, Boolean> = mapOf(
    "1" to true, "true" to true, "yes" to true, "on" to true, "enabled" to true,
    "0" to false, "false" to false, "no" to false, "off" to false, "disabled" to false
)

/** Asal `_as_bool` — bool/number seedha, string shabd-soochi se, baaki default. */
private fun asBool(value: Any?, default: Boolean): Boolean = when (value) {
    is Boolean -> value
    is Number -> value.toDouble() != 0.0
    is String -> BOOL_WORDS[value.trim().lowercase()] ?: default
    else -> default
}

/** Asal `_int_at_least` — junk/null/minimum se neeche ho toh default (caps ke liye minimum 0 = band). */
private fun intAtLeast(value: Any?, default: Int, minimum: Int): Int {
    val parsed: Int = when (value) {
        is Boolean -> if (value) 1 else 0
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull() ?: return default
        else -> return default
    }
    return if (parsed >= minimum) parsed else default
}

// ===========================================================================
// Signature + Decision — asal ke dataclasses
// ===========================================================================

/** Tool naam + canonical args ki sthir, na-ulti (non-reversible) pehchan. */
data class ToolCallSignature(
    val toolName: String,
    val argsHash: String
) {
    /** Raw argument values ke bina public metadata. */
    fun toMetadata(): Map<String, String> = mapOf("tool_name" to toolName, "args_hash" to argsHash)

    companion object {
        fun fromCall(toolName: String, args: JsonObject): ToolCallSignature =
            ToolCallSignature(toolName, sha256Hex(ToolGuardrails.canonicalToolArgs(args)))
    }
}

/** Guardrail controller ka faisla. */
data class ToolGuardrailDecision(
    /** allow | warn | block | halt */
    val action: String = "allow",
    val code: String = "allow",
    val message: String = "",
    val toolName: String = "",
    val count: Int = 0,
    val signature: ToolCallSignature? = null
) {
    val allowsExecution: Boolean
        get() = action == "allow" || action == "warn"

    val shouldHalt: Boolean
        get() = action == "block" || action == "halt"

    /** Asal `to_metadata()` — signature na ho toh woh key hi nahi aati. */
    fun toMetadata(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        out["action"] = action
        out["code"] = code
        out["message"] = message
        out["tool_name"] = toolName
        out["count"] = count
        if (signature != null) out["signature"] = signature.toMetadata()
        return out
    }
}

/**
 * Turn ke natije me jane wali halt jaankari — asal turn finalizer
 * ke `result["guardrail"]` ka Kotlin roop (metadata ka woh hissa
 * jo surface ko chahiye).
 */
data class GuardrailHaltInfo(
    val action: String,
    val code: String,
    val message: String,
    val toolName: String,
    val count: Int,
    val argsHash: String?
) {
    companion object {
        fun from(decision: ToolGuardrailDecision): GuardrailHaltInfo = GuardrailHaltInfo(
            action = decision.action,
            code = decision.code,
            message = decision.message,
            toolName = decision.toolName,
            count = decision.count,
            argsHash = decision.signature?.argsHash
        )
    }
}

/**
 * Identical-call observation: `notice` natije ke baad judta hai,
 * `stub` byte-identical duplicate natije ki jagah leta hai, `kind`
 * batata hai kis detector ne notice diya.
 */
data class IdenticalCallObservation(
    val notice: String? = null,
    val stub: String? = null,
    val kind: String? = null
)

// ===========================================================================
// Stateless sahayak — asal ke module-level functions
// ===========================================================================

object ToolGuardrails {

    /** Parsed tool arguments ka sorted compact JSON (asal `canonical_tool_args`). */
    fun canonicalToolArgs(args: JsonObject): String = canonicalJson(args)

    /** JsonElement ka canonical roop: object keys sorted, separators compact, string as-is (ensure_ascii=False jaisa). */
    fun canonicalJson(element: JsonElement): String {
        val sb = StringBuilder()
        writeCanonical(element, sb)
        return sb.toString()
    }

    private fun writeCanonical(element: JsonElement, sb: StringBuilder) {
        when (element) {
            is JsonNull -> sb.append("null")
            is JsonObject -> {
                sb.append('{')
                var first = true
                for (key in element.keys.sorted()) {
                    if (!first) sb.append(',')
                    first = false
                    writeJsonString(key, sb)
                    sb.append(':')
                    writeCanonical(element.getValue(key), sb)
                }
                sb.append('}')
            }
            is JsonArray -> {
                sb.append('[')
                element.forEachIndexed { index, item ->
                    if (index > 0) sb.append(',')
                    writeCanonical(item, sb)
                }
                sb.append(']')
            }
            is JsonPrimitive -> {
                if (element.isString) writeJsonString(element.content, sb) else sb.append(element.content)
            }
        }
    }

    private fun writeJsonString(value: String, sb: StringBuilder) {
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') {
                    sb.append("\\u")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    /**
     * Fallback failure classifier — sirf tab jab caller `failed`
     * na de. Asal `classify_tool_failure`: CLI ke `[error]` tag se
     * kabhi alag rai nahi deta.
     *
     * @return (failed, suffix) — suffix jaise " [error]" / " [exit 3]" / " [full]".
     */
    fun classifyToolFailure(toolName: String, result: String?): Pair<Boolean, String> {
        if (result == null || ToolResultClassification.fileMutationResultLanded(toolName, result)) {
            return false to ""
        }
        // Harness refusal "error" carry karta hai par fail nahi hua — ginati me nahi.
        if (ToolResultClassification.isGuardrailRefusal(result)) {
            return false to ""
        }
        if (toolName == "terminal") {
            val data = safeJsonParse(result) as? JsonObject
            val exitPrim = data?.get("exit_code") as? JsonPrimitive
            if (exitPrim != null && exitPrim !is JsonNull) {
                val asNumber = exitPrim.content.toDoubleOrNull()
                val nonZero = if (asNumber != null) asNumber != 0.0 else exitPrim.content.isNotEmpty()
                if (nonZero) return true to " [exit ${exitPrim.content}]"
            }
            return false to ""
        }
        if (toolName == "memory") {
            val data = safeJsonParse(result) as? JsonObject
            val errorText = (data?.get("error") as? JsonPrimitive)
                ?.let { if (it.isString) it.content else "" } ?: ""
            if (data != null && jsonBool(data["success"]) == false && "exceed the limit" in errorText) {
                return true to " [full]"
            }
        }
        val lower = result.take(500).lowercase()
        return if ("\"error\"" in lower || "\"failed\"" in lower || result.startsWith("Error")) {
            true to " [error]"
        } else {
            false to ""
        }
    }

    /** Block hui tool call ke liye synthetic role=tool content (asal `toolguard_synthetic_result`). */
    fun toolguardSyntheticResult(decision: ToolGuardrailDecision): String {
        val metadata = buildJsonObject {
            put("action", decision.action)
            put("code", decision.code)
            put("message", decision.message)
            put("tool_name", decision.toolName)
            put("count", decision.count)
            decision.signature?.let { sig ->
                put("signature", buildJsonObject {
                    put("tool_name", sig.toolName)
                    put("args_hash", sig.argsHash)
                })
            }
        }
        val root = buildJsonObject {
            put("error", decision.message)
            put("guardrail", metadata)
        }
        return Json.encodeToString(JsonElement.serializer(), root)
    }

    /** Runtime guidance ko current tool result ke aakhir me jodo (asal `append_toolguard_guidance`). */
    fun appendToolguardGuidance(result: String, decision: ToolGuardrailDecision): String {
        if (decision.action != "warn" && decision.action != "halt") return result
        if (decision.message.isEmpty()) return result
        val label = if (decision.action == "halt") "Tool loop hard stop" else "Tool loop warning"
        return result + "\n\n[$label: ${decision.code}; count=${decision.count}; ${decision.message}]"
    }

    /**
     * Guardrail halt par user ko dikhne wala aakhri jawab (asal
     * `run_agent._toolguard_controlled_halt_response`) — decision
     * codes yaha nahi aate, woh natije ke `guardrail` hisse me rehte
     * hain.
     */
    fun controlledHaltResponse(decision: ToolGuardrailDecision): String =
        "I stopped retrying because I kept running " +
            (decision.toolName.ifEmpty { "the same tool" }) +
            " ${decision.count} times without making progress. The last result above shows what " +
            "blocked it. Tell me how you'd like to proceed, or send `continue` and I'll try a " +
            "different approach."

    /** Ek delegate_task call kitne subagents spawn karti hai: batch ho toh tasks ki ginati, warna 1; control actions 0. */
    fun subagentSpawnCount(args: JsonObject): Int {
        val action = (args["action"] as? JsonPrimitive)
            ?.let { if (it.isString) it.content else null }
            ?.trim()?.lowercase() ?: ""
        if (action in setOf("list", "steer", "stop")) return 0
        val tasks = args["tasks"] as? JsonArray
        return if (tasks != null && tasks.isNotEmpty()) tasks.size else 1
    }

    /** Same-tool failure streak ke liye recovery hint (asal `_tool_failure_recovery_hint`). */
    fun toolFailureRecoveryHint(toolName: String, count: Int): String {
        val common = "$toolName has failed $count times this turn. This looks like a loop. " +
            "Do not switch to text-only replies; keep using tools, but diagnose before retrying. " +
            "First inspect the latest error/output and verify your assumptions. "
        return if (toolName == "terminal") {
            common + "For terminal failures, run a small diagnostic such as `pwd && ls -la` " +
                "in the same tool, then try an absolute path, a simpler command, a different " +
                "working directory, or a different tool such as read_file/write_file/patch."
        } else {
            common + "Try different arguments, a narrower query/path, an absolute path when relevant, " +
                "or a different tool that can make progress. If the blocker is external, report " +
                "the blocker after one diagnostic attempt instead of repeating the same failing path."
        }
    }

    /** Faisle ka sandesh — asal `_DECISION_MESSAGES` ke templates, hu-ba-hu. */
    fun decisionMessage(
        code: String,
        toolName: String,
        count: Int,
        period: Int? = null,
        cap: Int? = null
    ): String {
        val template = when (code) {
            "repeated_exact_failure_block" ->
                "Blocked {tool_name}: the same tool call failed {count} times with identical arguments. " +
                    "Stop retrying it unchanged; change strategy or explain the blocker."
            "idempotent_no_progress_block" ->
                "Blocked {tool_name}: this read-only call returned the same result {count} times. " +
                    "Stop repeating it unchanged; use the result already provided or try a different query."
            "same_tool_failure_halt" ->
                "Stopped {tool_name}: it failed {count} times this turn. " +
                    "Stop retrying the same failing tool path and choose a different approach."
            "repeated_exact_failure_warning" ->
                "{tool_name} has failed {count} times with identical arguments. This looks like a loop; " +
                    "inspect the error and change strategy instead of retrying it unchanged."
            "idempotent_no_progress_warning" ->
                "{tool_name} returned the same result {count} times. Use the result already provided " +
                    "or change the query instead of repeating it unchanged."
            "identical_call_streak_halt" ->
                "Stopped {tool_name}: the same call with identical arguments returned the same result " +
                    "{count} times in a row. Stop repeating it unchanged; use the result already provided or change strategy."
            "identical_cycle_halt" ->
                "Stopped {tool_name}: the same repeating cycle of tool calls (period {period}) with identical " +
                    "arguments and identical results has run {count} times. Repeating the batch unchanged is not " +
                    "progress; use the results already provided or change strategy."
            "loop_web_search_cap" ->
                "Blocked web_search: this turn has already made {cap} web searches, the per-turn limit. " +
                    "This looks like a runaway search loop. Work with the results you already have and give the user your answer."
            "loop_subagent_cap" ->
                "Blocked delegate_task: this turn has already spawned {count} subagents (limit {cap}). " +
                    "This looks like a runaway delegation loop. Finish the work with the results you have and answer the user."
            else -> ""
        }
        return template
            .replace("{tool_name}", toolName)
            .replace("{count}", count.toString())
            .replace("{period}", (period ?: 0).toString())
            .replace("{cap}", (cap ?: 0).toString())
    }

    internal const val IDENTICAL_CALL_NOTICE =
        "[hermes note: this is the {ordinal} consecutive identical call to " +
            "{tool_name} with identical arguments returning the same result. " +
            "Do not repeat it — change arguments, use a different tool, or " +
            "proceed with what you have.]"

    internal const val IDENTICAL_CYCLE_NOTICE =
        "[hermes note: the last {count} rounds repeated the same cycle of {period} tool calls " +
            "(ending with {tool_name}) with identical arguments and identical results. " +
            "Do not repeat the batch — change arguments, use a different tool, or " +
            "proceed with what you have.]"

    /** "1st" / "2nd" / "3rd" / "4th"... (asal `_ordinal`; 11–13 hamesha "th"). */
    fun ordinal(count: Int): String {
        val suffix = if (count % 100 in 11..13) {
            "th"
        } else {
            when (count % 10) {
                1 -> "st"
                2 -> "nd"
                3 -> "rd"
                else -> "th"
            }
        }
        return "$count$suffix"
    }
}

/** SHA-256 hex (UTF-8) — asal `_sha256` ka Kotlin roop. */
private fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/**
 * Natije ka hash — JSON parse ho toh canonical JSON ka, warna raw
 * string ka (asal `_result_hash`). execute_code ke natije se
 * per-call bookkeeping (kernel.execution_count, duration_seconds)
 * hash se pehle hat-ti hai — warna ek hi khaali probe ki replay
 * har baar nayi lagti aur streak kabhi banti hi nahi.
 */
private fun resultHash(result: String?, toolName: String): String {
    val raw = result ?: ""
    val parsed = safeJsonParse(raw)
    if (parsed == null || parsed is JsonNull) return sha256Hex(raw)
    val cleaned = if (toolName == "execute_code") withoutExecuteCodeMetadata(parsed) else parsed
    return sha256Hex(ToolGuardrails.canonicalJson(cleaned))
}

/** execute_code ke natije se sirf jaane hue bookkeeping keys hatao (asal `_without_execute_code_metadata`). */
private fun withoutExecuteCodeMetadata(parsed: JsonElement): JsonElement {
    val obj = parsed as? JsonObject ?: return parsed
    val out = LinkedHashMap<String, JsonElement>()
    for ((key, value) in obj) {
        if (key == "duration_seconds") continue
        if (key == "kernel" && value is JsonObject) {
            val kernel = LinkedHashMap<String, JsonElement>()
            for ((k, v) in value) {
                if (k != "execution_count") kernel[k] = v
            }
            out[key] = JsonObject(kernel)
        } else {
            out[key] = value
        }
    }
    return JsonObject(out)
}

// ===========================================================================
// Controller — asal `ToolCallGuardrailController`
// ===========================================================================

/**
 * Per-turn controller: repeated failed / non-progressing tool calls
 * ki pehchan. Ek turn = ek controller (asal me agent par rehta hai
 * aur har turn `resetForTurn()` hota hai; yaha HermesAgent har turn
 * naya banata hai — vyavhaar wahi).
 */
class ToolCallGuardrailController(
    val config: ToolCallGuardrailConfig = ToolCallGuardrailConfig()
) {
    private val exactFailureCounts = HashMap<ToolCallSignature, Int>()
    private val sameToolFailureCounts = HashMap<String, Int>()

    /** signature -> uski aakhri failure ke baad koi mutation safal hua. */
    private val progressSinceFailure = HashMap<ToolCallSignature, Boolean>()
    private val noProgress = HashMap<ToolCallSignature, Pair<String, Int>>()
    private var haltDecisionInternal: ToolGuardrailDecision? = null

    // Identical-call streak: LAGATAR ek jaise (tool, args, result) calls; alag call ya
    // alag natija streak tod deta hai — isliye edit ke baad ki re-reads aur badalti
    // polling kabhi flag nahi hoti.
    private var identicalStreakSig: ToolCallSignature? = null
    private var identicalStreakResultHash: String = ""
    private var identicalStreakCount: Int = 0
    private var identicalStreakFirstCallId: String = ""

    // Batch-cycle loop breaker: is turn ki har observed call ka (signature, result hash,
    // repeatable) kram, taaki A,B,A,B wala cycle bhi pakda jaye jo lagatar streak ko
    // har alternation par reset kar deta hai.
    private val callHistory = java.util.ArrayDeque<Triple<ToolCallSignature, String, Boolean>>()

    /** tool_call_id -> spillover path, taaki stub dangling na ho. */
    private val persistedResultPaths = HashMap<String, String>()

    private var turnWebSearchCount = 0
    private var turnSubagentCount = 0

    /** Is turn ka pehla block/halt faisla (runtime halt yahi se padhta hai). */
    val haltDecision: ToolGuardrailDecision?
        get() = haltDecisionInternal

    fun resetForTurn() {
        exactFailureCounts.clear()
        sameToolFailureCounts.clear()
        progressSinceFailure.clear()
        noProgress.clear()
        haltDecisionInternal = null
        identicalStreakSig = null
        identicalStreakResultHash = ""
        identicalStreakCount = 0
        identicalStreakFirstCallId = ""
        callHistory.clear()
        persistedResultPaths.clear()
        turnWebSearchCount = 0
        turnSubagentCount = 0
    }

    /** Warn/block/halt faisla banao; block/halt turn ke halt faisle ke roop me bhi darj hota hai. */
    private fun decide(
        action: String,
        code: String,
        toolName: String,
        count: Int,
        signature: ToolCallSignature,
        message: String? = null,
        period: Int? = null,
        cap: Int? = null
    ): ToolGuardrailDecision {
        val decision = ToolGuardrailDecision(
            action = action,
            code = code,
            message = message ?: ToolGuardrails.decisionMessage(code, toolName, count, period, cap),
            toolName = toolName,
            count = count,
            signature = signature
        )
        if (decision.shouldHalt) haltDecisionInternal = decision
        return decision
    }

    /**
     * Call chalne se PEHLE ka faisla. Loop caps `hard_stop_enabled`
     * se alag hamesha lagu hain; baaki blocks sirf hard stop on ho
     * toh.
     */
    fun beforeCall(toolName: String, args: JsonObject): ToolGuardrailDecision {
        val signature = ToolCallSignature.fromCall(toolName, args)
        val allow = ToolGuardrailDecision(toolName = toolName, signature = signature)

        val capBlock = checkLoopCap(toolName, args, signature)
        if (capBlock != null || !config.hardStopEnabled) {
            return capBlock ?: allow
        }
        // Pichli failure ke baad mutation hua ho toh retry naya experiment hai.
        val exactCount = if (progressSinceFailure[signature] == true) {
            0
        } else {
            exactFailureCounts[signature] ?: 0
        }
        if (exactCount >= config.exactFailureBlockAfter) {
            return decide("block", "repeated_exact_failure_block", toolName, exactCount, signature)
        }
        val record = if (isIdempotent(toolName)) noProgress[signature] else null
        if (record != null && record.second >= config.noProgressBlockAfter) {
            return decide("block", "idempotent_no_progress_block", toolName, record.second, signature)
        }
        return allow
    }

    /**
     * Call ke BAAD ka faisla. `failed` na diya jaye toh fallback
     * classifier lagta hai (asal `classify_tool_failure`).
     */
    fun afterCall(
        toolName: String,
        args: JsonObject,
        result: String?,
        failed: Boolean? = null
    ): ToolGuardrailDecision {
        val signature = ToolCallSignature.fromCall(toolName, args)
        val isFailed = failed ?: ToolGuardrails.classifyToolFailure(toolName, result).first
        val warnings = config.warningsEnabled

        if (isFailed) {
            // Ek jaise failing call ki replay tabhi hai jab beech me kuch landed na
            // hua ho; aakhri identical failure ke baad ka mutation streak restart
            // karta hai.
            if (progressSinceFailure.remove(signature) == true) {
                exactFailureCounts.remove(signature)
            }
            val exactCount = (exactFailureCounts[signature] ?: 0) + 1
            exactFailureCounts[signature] = exactCount
            val sameCount = (sameToolFailureCounts[toolName] ?: 0) + 1
            sameToolFailureCounts[toolName] = sameCount
            noProgress.remove(signature)
            if (config.hardStopEnabled &&
                toolName !in FAILURE_TOLERANT_TOOL_NAMES &&
                sameCount >= config.sameToolFailureHaltAfter
            ) {
                return decide("halt", "same_tool_failure_halt", toolName, sameCount, signature)
            }
            if (warnings && exactCount >= config.exactFailureWarnAfter) {
                return decide("warn", "repeated_exact_failure_warning", toolName, exactCount, signature)
            }
            if (warnings && sameCount >= config.sameToolFailureWarnAfter) {
                return decide(
                    "warn", "same_tool_failure_warning", toolName, sameCount, signature,
                    message = ToolGuardrails.toolFailureRecoveryHint(toolName, sameCount)
                )
            }
            return ToolGuardrailDecision(toolName = toolName, count = exactCount, signature = signature)
        }

        exactFailureCounts.remove(signature)
        sameToolFailureCounts.remove(toolName)
        // Safal mutation is turn ki har counted failing signature ke liye progress
        // hai. Pure loops beech me kabhi mutate nahi karte, isliye replay detector
        // ke daant bane rehte hain.
        if (toolName in PROGRESS_RESET_TOOL_NAMES ||
            ToolResultClassification.fileMutationResultLanded(toolName, result)
        ) {
            for (key in exactFailureCounts.keys.toList()) {
                progressSinceFailure[key] = true
            }
            sameToolFailureCounts.clear()
        }
        if (!isIdempotent(toolName)) {
            noProgress.remove(signature)
            return ToolGuardrailDecision(toolName = toolName, signature = signature)
        }

        val hash = resultHash(result, toolName)
        val previous = noProgress[signature]
        val repeatCount = if (previous != null && previous.first == hash) previous.second + 1 else 1
        noProgress[signature] = hash to repeatCount
        if (warnings && repeatCount >= config.noProgressWarnAfter) {
            return decide("warn", "idempotent_no_progress_warning", toolName, repeatCount, signature)
        }
        return ToolGuardrailDecision(toolName = toolName, count = repeatCount, signature = signature)
    }

    private fun isIdempotent(toolName: String): Boolean =
        toolName !in config.mutatingTools && toolName in config.idempotentTools

    /**
     * Lagatar identical calls ko track karo; notice + dedupe stub ki
     * jaankari do.
     *
     * `notice` threshold-th lagatar identical (tool, args, result)
     * call se lagta hai (observational, pollers exempt). `stub`
     * CURRENT natije ki jagah 2nd byte-identical repeat se leta
     * hai — tool chala tha, sirf context representation dedupe
     * hoti hai, isliye polling semantics bachti hai; pollers yaha
     * exempt NAHI hain kyunki unchaahe poll par hi sabse zyada
     * bachat hoti hai.
     */
    fun observeCall(
        toolName: String,
        args: JsonObject,
        result: String?,
        toolCallId: String = "",
        failed: Boolean = false
    ): IdenticalCallObservation {
        val isPlainStr = result != null
        val signature = ToolCallSignature.fromCall(toolName, args)
        val hash = if (isPlainStr) resultHash(result, toolName) else ""

        if (isPlainStr && signature == identicalStreakSig && hash == identicalStreakResultHash) {
            identicalStreakCount += 1
        } else {
            // Nayi streak; non-string (multimodal) natije kabhi streak nahi banate.
            identicalStreakSig = if (isPlainStr) signature else null
            identicalStreakResultHash = hash
            identicalStreakCount = if (isPlainStr) 1 else 0
            identicalStreakFirstCallId = toolCallId
        }
        val count = identicalStreakCount

        var notice: String? = null
        var kind: String? = null
        if (!isStallGuardRepeatable(toolName) && count >= STALL_GUARD_IDENTICAL_CALL_THRESHOLD) {
            notice = ToolGuardrails.IDENTICAL_CALL_NOTICE
                .replace("{ordinal}", ToolGuardrails.ordinal(count))
                .replace("{tool_name}", toolName)
            kind = "identical_call_streak"
            // No-progress BLOCK sirf idempotent tools ko cover karta hai; yeh streak
            // tool-agnostic hai, isliye hard stops on hon toh wahi threshold par halt.
            if (config.hardStopEnabled && count >= config.noProgressBlockAfter && haltDecisionInternal == null) {
                decide("halt", "identical_call_streak_halt", toolName, count, signature)
            }
        }

        // Batch-cycle pehchan: repeating multi-call cycle lagatar streak ko har
        // alternation par reset karta hai, isliye call history me period-p lap dekho.
        if (isPlainStr) {
            callHistory.addLast(Triple(signature, hash, isStallGuardRepeatable(toolName)))
            while (callHistory.size > STALL_GUARD_CYCLE_HISTORY) callHistory.removeFirst()
        } else {
            callHistory.clear()
        }
        if (notice == null && isPlainStr) {
            val cycle = detectIdenticalCycle()
            if (cycle != null) {
                val (period, laps) = cycle
                notice = ToolGuardrails.IDENTICAL_CYCLE_NOTICE
                    .replace("{count}", laps.toString())
                    .replace("{period}", period.toString())
                    .replace("{tool_name}", toolName)
                kind = "identical_cycle"
                if (config.hardStopEnabled && laps >= config.noProgressBlockAfter && haltDecisionInternal == null) {
                    decide("halt", "identical_cycle_halt", toolName, laps, signature, period = period)
                }
            }
        }

        var stub: String? = null
        if (isPlainStr && count >= 2 && !failed && (result?.length ?: 0) >= IDENTICAL_RESULT_STUB_MIN_CHARS) {
            stub = buildResultReferenceStub(toolName, args)
        }
        return IdenticalCallObservation(notice = notice, stub = stub, kind = kind)
    }

    /**
     * Aakhri observed call par khatm hone wala repeating identical
     * cycle pakdo. `(period, laps)` deta hai sabse chhoti period
     * 2..max ke liye jiski trailing laps notice threshold tak
     * pahunchein, warna null. Period 1 lagatar streak ka kaam hai.
     * Sirf poller-exempt tools se bana cycle exempt hai (unchaaaha
     * poll loop sahi intezaar hai); cycle me ek bhi non-exempt call
     * guard ko armed rakhta hai.
     */
    private fun detectIdenticalCycle(): Pair<Int, Int>? {
        val history = callHistory.toList()
        for (period in 2..STALL_GUARD_MAX_CYCLE_PERIOD) {
            if (history.size < period * STALL_GUARD_IDENTICAL_CALL_THRESHOLD) continue
            var laps = 1
            // Aakhri lap ke barabar kitni lagatar pichli laps hain, ginno.
            while (true) {
                val base = history.size - period * (laps + 1)
                if (base < 0) break
                var lapEqual = true
                for (i in 0 until period) {
                    val a = history[base + i]
                    val b = history[history.size - period + i]
                    if (a.first != b.first || a.second != b.second) {
                        lapEqual = false
                        break
                    }
                }
                if (!lapEqual) break
                laps += 1
            }
            if (laps >= STALL_GUARD_IDENTICAL_CALL_THRESHOLD) {
                val tail = (0 until period).map { history[history.size - period + it] }
                if (tail.all { it.third }) continue
                // Constant sub-cycle chhoti period par pehle hi fire ho chuka hota.
                return period to laps
            }
        }
        return null
    }

    /** Persisted (spillover) natije ka path yaad rakho. */
    fun recordPersistedResult(toolCallId: String, filePath: String) {
        if (toolCallId.isNotEmpty() && filePath.isNotEmpty()) {
            persistedResultPaths[toolCallId] = filePath
        }
    }

    /** Byte-identical duplicate natije ke liye reference stub (tool + args preview). */
    private fun buildResultReferenceStub(toolName: String, args: JsonObject): String {
        var argsPreview = ToolGuardrails.canonicalToolArgs(args)
        if (argsPreview.length > RESULT_STUB_ARGS_PREVIEW_CHARS) {
            argsPreview = argsPreview.substring(0, RESULT_STUB_ARGS_PREVIEW_CHARS) + "…"
        }
        val firstId = identicalStreakFirstCallId
        val ref = if (firstId.isNotEmpty()) " (tool_call_id $firstId)" else ""
        var stub = "[hermes note: this result is byte-identical to the $toolName " +
            "result earlier this turn$ref. Refer to that result; it has not " +
            "changed. Args: $argsPreview]"
        val spillPath = if (firstId.isNotEmpty()) persistedResultPaths[firstId] else null
        if (spillPath != null) {
            stub += "\n[The referenced result was persisted to: $spillPath — page through it with read_file if you need the full content.]"
        }
        return stub
    }

    /**
     * Per-turn cap poori ho toh BLOCK (call se PEHLE, taaki
     * (cap+1)-th call mana ho), warna counter badha kar null.
     * delegate_task ke control actions kuch spawn nahi karte — cap
     * ke baad bhi chalte rehte hain.
     */
    private fun checkLoopCap(
        toolName: String,
        args: JsonObject,
        signature: ToolCallSignature
    ): ToolGuardrailDecision? {
        val code: String
        val cap: Int
        val count: Int
        val increment: Int
        when (toolName) {
            "web_search" -> {
                code = "loop_web_search_cap"
                cap = config.loopCaps.maxWebSearches
                count = turnWebSearchCount
                increment = 1
            }
            "delegate_task" -> {
                code = "loop_subagent_cap"
                cap = config.loopCaps.maxSubagents
                count = turnSubagentCount
                increment = if (cap != 0) ToolGuardrails.subagentSpawnCount(args) else 0
            }
            else -> return null
        }
        if (increment != 0 && cap != 0 && count >= cap) {
            return decide("block", code, toolName, count, signature, cap = cap)
        }
        when (toolName) {
            "web_search" -> turnWebSearchCount = count + increment
            "delegate_task" -> turnSubagentCount = count + increment
        }
        return null
    }
}
