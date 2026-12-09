package com.hermes.agent.providers

import java.net.URI

/**
 * Wire ka andaaz (api_mode) — FINAL_PLAN Kadam 2 ke aage ka hissa (§1).
 *
 * Asal roop: `agent/agent_init.py` ka `_resolve_api_mode` — ek ordered
 * ladder, pehla match jeet-ta hai:
 *   1. user/config ka explicit api_mode (provider plugin ki apni boli
 *      bhi explicit mani jati hai),
 *   2. provider `openai-codex` / `xai` / `xai-oauth` → `codex_responses`,
 *   3. host `chatgpt.com` + URL me `/backend-api/codex` → `codex_responses`,
 *   4. host `api.x.ai` → `codex_responses`,
 *   5. provider `anthropic` → `anthropic_messages`,
 *   6. host `api.anthropic.com` → `anthropic_messages`,
 *   7. URL ka aakhir `/anthropic` par → `anthropic_messages`
 *      (third-party Anthropic-compatible endpoints: MiniMax, DashScope),
 *   8. host-mandated wire (SABSE AAKHIR me — provider wale niyam
 *      hamesha pehle jeet-te hain): asal OpenAI host family
 *      (`api.openai.com` ya uska subdomain) aur Responses-native
 *      hosts (`api.meta.ai`, `api.router.com`) → `codex_responses`
 *      (asal `hermes_cli.providers.host_mandated_api_mode`),
 *   9. warna `chat_completions` (OpenAI-compatible wire).
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - Explicit `bedrock_converse` ka rasta app me abhi bana hi nahi
 *   hai (§1 ka alag hissa hai) — woh explicit value mile toh ladder
 *   aage badhta hai, zabardasti galat wire nahi banti.
 * - Python me host-wale niyam (3, 4, 6) sirf tab lagte hain jab
 *   provider naam na ho (seedha AIAgent construction). App me
 *   provider hamesha chuna hua hota hai, aur `custom` profile +
 *   asal host wala base URL hi woh rasta hai jisse user woh API
 *   chalayega — isliye host niyam yaha har profile par lagte hain.
 * - Python ka GPT-5.x auto-upgrade (model catalog dekh kar
 *   chat_completions → codex_responses) yaha NAHI hai — uska
 *   direct-OpenAI-URL wala hissa upar ke host-mandated niyam se
 *   dhak jata hai; model-catalog wala hissa §12 ke provider
 *   profiles ke saath aayega.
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
            ApiModes.CODEX_RESPONSES -> return ApiModes.CODEX_RESPONSES
            ApiModes.CHAT_COMPLETIONS -> return ApiModes.CHAT_COMPLETIONS
        }
        val provider = providerId?.trim()?.lowercase().orEmpty()
        val url = baseUrl?.trim().orEmpty()
        val host = hostOf(url)
        // 2) Codex/xAI provider khud.
        if (provider == "openai-codex" || provider == "xai" || provider == "xai-oauth") {
            return ApiModes.CODEX_RESPONSES
        }
        // 3) ChatGPT Codex backend ka URL.
        if (hostMatches(host, "chatgpt.com") && "/backend-api/codex" in url.lowercase()) {
            return ApiModes.CODEX_RESPONSES
        }
        // 4) xAI ka host.
        if (host == "api.x.ai") {
            return ApiModes.CODEX_RESPONSES
        }
        // 5) Anthropic provider khud.
        if (provider == "anthropic") {
            return ApiModes.ANTHROPIC_MESSAGES
        }
        // 6) Native Anthropic host.
        if (host == "api.anthropic.com") {
            return ApiModes.ANTHROPIC_MESSAGES
        }
        // 7) Third-party Anthropic-compatible endpoint (/anthropic par khatm).
        if (url.trimEnd('/').lowercase().endsWith("/anthropic")) {
            return ApiModes.ANTHROPIC_MESSAGES
        }
        // 8) Host-mandated wire — sabse aakhir me (asal
        // `host_mandated_api_mode` ka codex wala hissa): asal
        // OpenAI host family aur Responses-native hosts par
        // Responses hi ekmatra sahi wire hai.
        if (hostMatches(host, "api.openai.com") ||
            host == "api.meta.ai" || host == "api.router.com"
        ) {
            return ApiModes.CODEX_RESPONSES
        }
        // 9) Aam OpenAI-compatible wire.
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

    /** Exact host ya uska subdomain — lookalike host kabhi match nahi karta. */
    private fun hostMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")
}
