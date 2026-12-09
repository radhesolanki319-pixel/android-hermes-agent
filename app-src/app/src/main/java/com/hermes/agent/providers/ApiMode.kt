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
 *   8. provider `bedrock` (ya uske aliases `aws`, `aws-bedrock`,
 *      `amazon-bedrock`, `amazon`) ya host `bedrock-runtime.*`
 *      + `amazonaws.com` → `bedrock_converse` (asal
 *      `_resolve_api_mode` ka bedrock wala kadam; route
 *      [BedrockClient] hai — raw HTTPS Converse wire,
 *      SigV4/bearer auth),
 *   9. provider `vertex` (ya uske aliases `google-vertex`,
 *      `vertex-ai`, `gcp-vertex`, `vertexai`) → `vertex`:
 *      asal Python me Vertex ka api_mode `chat_completions`
 *      hi rehta hai (`vertex_adapter` sirf OAuth2 token +
 *      asal base URL deta hai), par Android par token call
 *      ke samay mint hota hai isliye loop ko alag naam
 *      chahiye taaki woh [VertexClient] chun sake — wire
 *      OpenAI-compatible hi hai,
 *   10. host-mandated wire (SABSE AAKHIR me — provider wale niyam
 *      hamesha pehle jeet-te hain): asal OpenAI host family
 *      (`api.openai.com` ya uska subdomain) aur Responses-native
 *      hosts (`api.meta.ai`, `api.router.com`) → `codex_responses`
 *      (asal `hermes_cli.providers.host_mandated_api_mode`),
 *   11. warna `chat_completions` (OpenAI-compatible wire) — PAR
 *      base URL Vertex ke OpenAI-compatible endpoint wala ho
 *      (`aiplatform.googleapis.com` + `/endpoints/openapi`)
 *      toh `vertex`, PAR base URL Gemini ki native REST API wala ho
 *      (`generativelanguage.googleapis.com` bina `/openai`
 *      suffix ke, ya Vertex express `aiplatform.googleapis.com`
 *      bina `/projects/` ke) toh `gemini_native`: asal
 *      `gemini` provider apna api_mode `chat_completions` hi
 *      rakhta hai aur native client base URL dekh kar badal
 *      kar lagta hai (asal `is_native_gemini_base_url` +
 *      `agent_runtime_helpers._gemini_native_client`) — is app
 *      me wahi faisla ladder ke chat_completions wale dono
 *      darwazo (explicit + default) par hota hai, taaki loop
 *      ek hi `apiMode` dekh kar client chun sake. Explicit
 *      anthropic/codex mode Gemini base par bhi wahi rehte
 *      hain (asal me bhi transport pehle tay hota hai).
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - `bedrock_converse` aur `vertex` ke route ab bane hue
 *   hain ([BedrockClient] / [VertexClient], HermesAgent ke
 *   call branch me jude) — credentials sirf user ke saved
 *   Settings/Keystore se aate hain (AWS pair ya Bedrock API
 *   key; Vertex par service-account JSON / ready token),
 *   kuch bhi baked ya default nahi hota।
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

    /**
     * Gemini native wire — asal Python me yeh alag api_mode
     * NAHI hai (`gemini` provider `chat_completions` hi kehta
     * hai; native client base URL dekh kar lagta hai)। Is app
     * me loop `apiMode` se client chun-ta hai, isliye wahi
     * base-URL faisla is naam se `ResolvedCall.apiMode` me
     * aata hai — vyavhaar asal jaisa hi hai।
     */
    const val GEMINI_NATIVE = "gemini_native"

    /**
     * Vertex AI route — asal Python me yeh alag api_mode
     * NAHI hai (`vertex` provider `chat_completions` hi
     * kehta hai; `vertex_adapter` sirf OAuth2 token + base
     * URL deta hai)। Is app me token call ke samay mint
     * hota hai, isliye loop ko client chunne ke liye alag
     * naam chahiye — vyavhaar asal jaisa hi hai (wire
     * OpenAI-compatible)।
     */
    const val VERTEX = "vertex"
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
            ApiModes.BEDROCK_CONVERSE -> return ApiModes.BEDROCK_CONVERSE
            ApiModes.GEMINI_NATIVE -> return ApiModes.GEMINI_NATIVE
            ApiModes.VERTEX -> return ApiModes.VERTEX
            ApiModes.CHAT_COMPLETIONS -> return chatCompletionsAware(baseUrl)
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
        // 8) Bedrock — provider bedrock/aliases ho ya runtime
        // host amazonaws.com par ho (asal bedrock wala kadam,
        // host-mandated se pehle)।
        if (provider in BEDROCK_PROVIDERS || isBedrockRuntimeHost(host)) {
            return ApiModes.BEDROCK_CONVERSE
        }
        // 9) Vertex — provider vertex/aliases ho।
        if (provider in VERTEX_PROVIDERS) {
            return ApiModes.VERTEX
        }
        // 10) Host-mandated wire — sabse aakhir me (asal
        // `host_mandated_api_mode` ka codex wala hissa): asal
        // OpenAI host family aur Responses-native hosts par
        // Responses hi ekmatra sahi wire hai.
        if (hostMatches(host, "api.openai.com") ||
            host == "api.meta.ai" || host == "api.router.com"
        ) {
            return ApiModes.CODEX_RESPONSES
        }
        // 11) Aam OpenAI-compatible wire — par base URL
        // Vertex wala ho toh Vertex route, Gemini native ho
        // toh native client (upar wali note dekho)।
        return chatCompletionsAware(baseUrl)
    }

    /**
     * chat_completions ka darwaza: pehle Vertex (uska
     * OpenAI-compatible URL token-mint mangta hai), phir
     * Gemini-aware (asal `is_native_gemini_base_url` par
     * client badalne wali soch — key is faisle me kabhi
     * nahi aati)। Vertex express (bina `/projects/` wala)
     * Gemini native ke paas hi rehta hai — dono ki pehchan
     * alag hai isliye takraav nahi hota।
     */
    private fun chatCompletionsAware(baseUrl: String?): String =
        if (VertexRoutes.isVertexOpenAiBaseUrl(baseUrl)) {
            ApiModes.VERTEX
        } else {
            geminiAware(baseUrl)
        }

    /**
     * chat_completions ka darwaza: base URL Gemini ki native
     * REST API wala ho toh [ApiModes.GEMINI_NATIVE], warna
     * [ApiModes.CHAT_COMPLETIONS] (asal
     * `is_native_gemini_base_url` par client badalne wali
     * soch — key is faisle me kabhi nahi aati)।
     */
    private fun geminiAware(baseUrl: String?): String =
        if (GeminiNativeRoutes.isNativeGeminiBaseUrl(baseUrl)) {
            ApiModes.GEMINI_NATIVE
        } else {
            ApiModes.CHAT_COMPLETIONS
        }

    /** Asal `bedrock` plugin ke naam + aliases (`plugins/model-providers/bedrock`)। */
    private val BEDROCK_PROVIDERS = setOf("bedrock", "aws", "aws-bedrock", "amazon-bedrock", "amazon")

    /** Asal `vertex` plugin ke naam + aliases (`plugins/model-providers/vertex`)। */
    private val VERTEX_PROVIDERS = setOf("vertex", "google-vertex", "vertex-ai", "gcp-vertex", "vertexai")

    /**
     * Asal host-niyam: host `bedrock-runtime.` se shuru ho
     * AUR `amazonaws.com` rakhta ho।
     */
    private fun isBedrockRuntimeHost(host: String): Boolean =
        host.startsWith("bedrock-runtime.") && "amazonaws.com" in host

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
