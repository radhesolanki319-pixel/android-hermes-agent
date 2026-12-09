package com.hermes.agent.agent

/**
 * Verification hooks — §1 PARITY_LIST wala hissa (tool guardrails
 * ke saath joda hua).
 *
 * Asal roop: `agent/verify_hooks.py` (poora) + uska runtime roop
 * `agent/turn_stop_gates.py` ka `_pre_verify_nudge` gate.
 *
 * Do hisse:
 *
 * 1. **[VerifyHooks]** — asal file ke dono helpers: `pre_verify`
 *    round-end gate ki nudge-seema (`max_verify_nudges`) aur
 *    verification-stop nudge ke saath jane wali coding guidance
 *    (`coding_verify_guidance`). Dono `agent` config hisse se
 *    padhte hain; config na ho toh asal defaults (3 / on).
 *    Guidance ka asal consumer verification-stop nudge hai
 *    (`agent/verification_stop.py`) — woh gate git-workspace par
 *    chalta hai jo Android par hai hi nahi, isliye yaha sirf
 *    helper port hai; pre_verify gate (neeche) is file ka live
 *    consumer hai.
 *
 * 2. **[PreVerifyGate]** — turn ke aakhir me, jab model text
 *    jawab dekar rukne wala ho: is turn code edit hua ho (landed
 *    write_file/patch) aur koi plugin `pre_verify` hook darj ho,
 *    toh hook se continue-message manga jata hai. Message mile
 *    toh jawab interim bankar rehta hai, ek synthetic user nudge
 *    judta hai aur turn aage badhta hai — seema
 *    [VerifyHooks.maxVerifyNudges] tak. Hook na ho toh gate kabhi
 *    nahi chalta aur jawab bilkul pehle jaisa final hota hai
 *    (asal me bhi bina plugin ke `pre_verify` par koi default
 *    kharcha nahi hai).
 *
 * Android wale farak:
 * - Asal `has_hook("pre_verify")` + `get_pre_verify_continue_message`
 *   plugin/lifecycle system se aate hain. App ke PluginRegistry me
 *   hook dispatch abhi hai hi nahi (§12 ke plugins baaki hain),
 *   isliye hook ek saada [PreVerifyHook] interface hai —
 *   HermesAgent ko na diya jaye toh gate hamesha band, bilkul
 *   asal ke bina-plugin wale vyavhaar jaisa.
 * - Asal `coding` posture `is_coding_context(platform)` se aata
 *   hai (workspace/env jaanch) — Android par workspace detector
 *   nahi hai; gate sirf tabhi paramarsh hota hai jab is turn code
 *   edit landed hua ho, isliye context me `coding = true` wahi
 *   saboot hai.
 * - Config yaha `Map<String, Any?>` (asal config.yaml ke parsed
 *   roop ka Kotlin saathi) hai; app me abhi koi config-file loader
 *   nahi hai, isliye HermesAgent ko config na diya jaye toh
 *   defaults chalte hain — koi provider/model isse nahi judta.
 */
object VerifyHooks {

    /** Asal `DEFAULT_MAX_VERIFY_NUDGES`. */
    const val DEFAULT_MAX_VERIFY_NUDGES = 3

    /** Asal `CODING_VERIFY_GUIDANCE` — hu-ba-hu. */
    const val CODING_VERIFY_GUIDANCE =
        "[Coding] Before you run tests/linters or call this done: if this is " +
            "creative UI/visual work, hold off on tests and linters until the user says " +
            "they like the result or you're about to commit. And before every commit, " +
            "clean your work: keep it KISS/DRY, match the surrounding code style, and be " +
            "elitist, shorthand, clever, concise, efficient, and elegant."

    private val TRUTHY_STRINGS: Set<String> = setOf("1", "true", "yes", "on")

    /**
     * Ek turn me lagatar `pre_verify` continue directives ki seema
     * (>= 0). Config `agent.max_verify_nudges`; kharab/missing par
     * default 3 (asal `max_verify_nudges`).
     */
    fun maxVerifyNudges(config: Map<String, Any?>? = null): Int {
        val raw = agentCfg(config)["max_verify_nudges"]
        val parsed: Int = when (raw) {
            is Boolean -> if (raw) 1 else 0
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull() ?: return DEFAULT_MAX_VERIFY_NUDGES
            else -> return DEFAULT_MAX_VERIFY_NUDGES
        }
        return maxOf(0, parsed)
    }

    /**
     * Verification-stop nudge ke saath jane wali optional guidance;
     * config `agent.verify_guidance` band ho toh null (asal
     * `coding_verify_guidance`).
     */
    fun codingVerifyGuidance(config: Map<String, Any?>? = null): String? {
        val cfg = agentCfg(config)
        val value = if (cfg.containsKey("verify_guidance")) cfg["verify_guidance"] else true
        return if (isTruthyValue(value, default = true)) CODING_VERIFY_GUIDANCE else null
    }

    /** Asal `utils.is_truthy_value` — null par default, string par truthy-set, baaki bool roop. */
    fun isTruthyValue(value: Any?, default: Boolean = false): Boolean = when (value) {
        null -> default
        is String -> value.trim().lowercase() in TRUTHY_STRINGS
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        else -> true
    }

    /** Config ka `agent` hissa (asal `_agent_cfg`); na ho toh khaali. */
    private fun agentCfg(config: Map<String, Any?>?): Map<String, Any?> {
        val agent = config?.get("agent")
        if (agent !is Map<*, *>) return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in agent) {
            if (k is String) out[k] = v
        }
        return out
    }
}

/**
 * `pre_verify` hook ko mila hua sandarbh — asal
 * `get_pre_verify_continue_message(...)` ke arguments ka roop.
 */
data class PreVerifyContext(
    val sessionId: String,
    val platform: String,
    val model: String,
    /** Is turn code edit landed hua hai (upar note dekho). */
    val coding: Boolean,
    /** Is turn me ab tak kitne nudges diye gaye (0-based koshish). */
    val attempt: Int,
    /** Model ka rukne wala jawab jise hook jaanch raha hai. */
    val finalResponse: String,
    /** Is turn badle gaye file paths (sorted). */
    val changedPaths: List<String>
)

/**
 * Plugin ka `pre_verify` hook — asal
 * `hermes_cli.plugins.get_pre_verify_continue_message` ka Kotlin
 * saathi. Continue-message mile toh turn aage badhta hai; null
 * mile toh jawab final hota hai.
 */
fun interface PreVerifyHook {
    fun continueMessage(context: PreVerifyContext): String?
}

/**
 * Round-end `pre_verify` gate — asal
 * `turn_stop_gates._pre_verify_nudge` ka port. Fail-open: hook ki
 * koi bhi gadbad gate ko band kar deti hai, turn ko nahi rokti.
 */
object PreVerifyGate {

    /**
     * Nudge bane toh woh string, warna null. Shartein (asal kram
     * me): is turn kuch edit hua ho, hook darj ho, aur koshish
     * seema ke andar ho — tabhi hook se message manga jata hai.
     */
    fun nudge(
        hook: PreVerifyHook?,
        sessionId: String,
        platform: String,
        model: String,
        attempt: Int,
        finalResponse: String,
        changedPaths: Collection<String>,
        config: Map<String, Any?>? = null
    ): String? {
        val edited = changedPaths.sorted()
        if (edited.isEmpty() || hook == null) return null
        if (attempt >= VerifyHooks.maxVerifyNudges(config)) return null
        return try {
            hook.continueMessage(
                PreVerifyContext(
                    sessionId = sessionId,
                    platform = platform,
                    model = model,
                    coding = true,
                    attempt = attempt,
                    finalResponse = finalResponse,
                    changedPaths = edited
                )
            )
        } catch (e: Exception) {
            // Fail-open — hook ki gadbad par gate band, turn surakshit.
            null
        }
    }
}
