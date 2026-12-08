package com.hermes.agent.persona

/**
 * Gemini-3-only niyam — FINAL_PLAN Kadam 7 (§2, §3).
 *
 * Asal roop: `agent/agent_init.py` me chhupa hua niyam (~2404):
 * Gemini 1.x ya 2.x model milte hi use 3-series me badal dena —
 * "pro" ho toh `gemini-3-pro-preview`, warna `gemini-3.8-flash`,
 * provider prefix (`provider/model`) waisa ka waisa.
 *
 * Yaha woh niyam code me chhupa NAHI hai: [Persona.geminiOnlyRuleEnabled]
 * ek saaf on/off setting hai (default BAND). Band ho toh model jaisa
 * hai waisa hi chalta hai — user ki pasand par koi zabardasti nahi.
 */
object GeminiModelRule {

    /**
     * Model ko niyam ke hisaab se badlo — badlaav ho toh naya model
     * naam, warna null (model jaisa hai waisa hi rahega).
     */
    fun upgradeIfNeeded(model: String): String? {
        val lower = model.lowercase()
        if (!lower.contains("gemini-1") && !lower.contains("gemini-2")) {
            return null
        }
        val upgraded = if (lower.contains("pro")) {
            "gemini-3-pro-preview"
        } else {
            "gemini-3.8-flash"
        }
        // Provider prefix (`openrouter/google/gemini-2.0-flash`) waisa hi rahe.
        return if ("/" in model) {
            "${model.substringBeforeLast("/")}/$upgraded"
        } else {
            upgraded
        }
    }
}
