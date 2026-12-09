package com.hermes.agent.providers

import java.net.URI

/**
 * Wire ka andaaz (api_mode) — FINAL_PLAN Kadam 2 ke aage ka hissa (§1).
 *
 * Asal roop: `agent/agent_init.py` ka `_resolve_api_mode` — ek ordered
 * ladder, pehla match jeet-ta hai:
 *   1. user/config ka explicit api_mode (provider plugin ki apni boli
 *      bhi explicit mani jati hai),
 *   2. provider `anthropic` → `anthropic_messages`,
 *   3. host `api.anthropic.com` → `anthropic_messages`,
 *   4. URL ka aakhir `/anthropic` par → `anthropic_messages`
 *      (third-party Anthropic-compatible endpoints: MiniMax, DashScope),
 *   5. warna `chat_completions` (OpenAI-compatible wire).
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - Explicit `chat_completions` / `anthropic_messages` hi yaha mane
 *   jate hain. `codex_responses` / `bedrock_converse` ke raaste app me
 *   abhi bane hi nahi hain (§1 ke alag hisse hain) — woh explicit value
 *   mile toh ladder aage badhta hai, zabardasti galat wire nahi banti.
 * - Python me host-wala niyam sirf tab lagta hai jab provider naam
 *   na ho (seedha AIAgent construction). App me provider hamesha
 *   chuna hua hota hai, aur `custom` profile + `api.anthropic.com`
 *   base URL hi woh rasta hai jisse user Claude API chalayega —
 *   isliye host niyam yaha har profile par lagta hai.
 * - Koi default provider/model/key isse nahi banta — yeh sirf pehle
 *   se chune hue provider ke base URL ko dekh kar wire chun-ta hai.
 */
object ApiModes {
    const val CHAT_COMPLETIONS = "chat_completions"
    const val ANTHROPIC_MESSAGES = "anthropic_messages"
    const val CODEX_RESPONSES = "codex_responses"
    const val BEDROCK_CONVERSE = "bedrock_converse"
}

object ApiModeResolver {

    /**
     * Is call ka api_mode pakka karo. `explicitApiMode` —
     * `ProviderConfigStore.getApiMode(providerId)` se aaya user ka
     * rakha hua mode (na rakha ho toh null).
     */
    fun resolve(
        providerId: String?,
        baseUrl: String?,
        explicitApiMode: String?
    ): String {
        // 1) Explicit mode — sirf wahi jo app asal me chala sakti hai.
        when (explicitApiMode?.trim()?.lowercase()) {
            ApiModes.ANTHROPIC_MESSAGES -> return ApiModes.ANTHROPIC_MESSAGES
            ApiModes.CHAT_COMPLETIONS -> return ApiModes.CHAT_COMPLETIONS
        }
        // 2) Anthropic provider khud.
        if (providerId?.trim()?.lowercase() == "anthropic") {
            return ApiModes.ANTHROPIC_MESSAGES
        }
        val url = baseUrl?.trim().orEmpty()
        // 3) Native Anthropic host.
        if (hostOf(url) == "api.anthropic.com") {
            return ApiModes.ANTHROPIC_MESSAGES
        }
        // 4) Third-party Anthropic-compatible endpoint (/anthropic par khatm).
        if (url.trimEnd('/').lowercase().endsWith("/anthropic")) {
            return ApiModes.ANTHROPIC_MESSAGES
        }
        // 5) Aam OpenAI-compatible wire.
        return ApiModes.CHAT_COMPLETIONS
    }

    private fun hostOf(baseUrl: String): String {
        if (baseUrl.isBlank()) return ""
        return try {
            val raw = baseUrl.trim()
            val uri = URI(if ("://" in raw) raw else "//$raw")
            (uri.host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }
}
