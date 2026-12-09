package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * §5 OAuth providers ke profiles — asal `plugins/model-providers/`
 * ke chaaro plugin profiles (openai-codex, xai-oauth, qwen-oauth,
 * copilot) ka Android roop.
 *
 * Teeno baatein teeno profiles me saajhi:
 *  - Koi default model NAHI (fallbackModels khaali) — model user
 *    hi chunta hai, bilkul baaki profiles ki tarah.
 *  - "API key" asal me OAuth access token hai, jo
 *    [OAuthCredentialResolver] har turn se pehle Keystore ke aam
 *    key slot me mirror karta hai — isliye fetchModels/chat ka
 *    maujooda raasta bina badle chalta hai.
 *  - Reasoning effort top-level `reasoning_effort` me jata hai
 *    (Codex/xAI ke liye ApiModeResolver inhe CODEX_RESPONSES
 *    route par bhejta hai; wahan bhi yahi field banta hai).
 */

private fun oauthReasoningTopLevel(reasoning: ReasoningConfig?) = buildJsonObject {
    if (reasoning != null) {
        val effort = reasoning.effort.trim().lowercase()
        if (!reasoning.enabled || effort == "none") {
            put("reasoning_effort", "none")
        } else {
            clampEffort(effort, OPENAI_COMPAT_WIRE_EFFORTS)?.let {
                put("reasoning_effort", it)
            }
        }
    }
}

/**
 * OpenAI Codex (ChatGPT login) — asal plugin profile:
 * aliases codex/openai_codex (+ auth registry ke chatgpt naam),
 * inference base `chatgpt.com/backend-api/codex`, api_mode
 * codex_responses (ApiModeResolver sambhalta hai).
 */
object CodexOAuthProfile : ProviderProfile {
    override val id = "openai-codex"
    override val displayName = "OpenAI Codex (ChatGPT login)"
    override val aliases = setOf("codex", "openai_codex", "chatgpt", "chatgpt-codex")
    override val defaultBaseUrl = "https://chatgpt.com/backend-api/codex"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        return ChatExtras(topLevel = oauthReasoningTopLevel(reasoning))
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        return client.fetchModels(url, apiKey)
    }
}

/**
 * xAI OAuth (Grok login) — asal plugin profile:
 * aliases x-ai-oauth/grok-oauth/xai-grok-oauth, inference base
 * `api.x.ai/v1`. (Dhyaan: `xai` id API-key wale xAI profile ka
 * hai — yeh usse alag, OAuth wala hai, bilkul asal ki tarah.)
 */
object XaiOAuthProfile : ProviderProfile {
    override val id = "xai-oauth"
    override val displayName = "xAI Grok (OAuth login)"
    override val aliases = setOf("x-ai-oauth", "grok-oauth", "xai-grok-oauth")
    override val defaultBaseUrl = "https://api.x.ai/v1"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        return ChatExtras(topLevel = oauthReasoningTopLevel(reasoning))
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        return client.fetchModels(url, apiKey)
    }
}

/**
 * Qwen OAuth (Qwen CLI credentials) — asal plugin profile:
 * aliases qwen/qwen-portal/qwen-cli, base `portal.qwen.ai/v1`,
 * extra_body me `vl_high_resolution_images: true` (asal
 * `build_extra_body` ka seedha port).
 */
object QwenOAuthProfile : ProviderProfile {
    override val id = "qwen-oauth"
    override val displayName = "Qwen (OAuth / Qwen CLI)"
    override val aliases = setOf("qwen", "qwen-portal", "qwen-cli")
    override val defaultBaseUrl = "https://portal.qwen.ai/v1"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val extraBody = buildJsonObject {
            put("vl_high_resolution_images", true)
        }
        return ChatExtras(
            topLevel = oauthReasoningTopLevel(reasoning),
            extraBody = extraBody
        )
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        return client.fetchModels(url, apiKey)
    }
}

/**
 * GitHub Copilot — asal plugin profile:
 * aliases github-copilot/github-models/github-model/github,
 * base `api.githubcopilot.com`. Bearer asal me exchanged Copilot
 * token hota hai ([CopilotAuth] mirror karta hai).
 *
 * Seema: Copilot ke editor-attribution headers (Editor-Version
 * waghera) maujooda OpenAiClient se per-profile nahi lag sakte —
 * [CopilotAuth.copilotRequestHeaders] taiyaar hai, client support
 * aane par wiring bachegi.
 */
object CopilotProfile : ProviderProfile {
    override val id = "copilot"
    override val displayName = "GitHub Copilot"
    override val aliases = setOf("github-copilot", "github-models", "github-model", "github")
    override val defaultBaseUrl = "https://api.githubcopilot.com"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        return ChatExtras(topLevel = oauthReasoningTopLevel(reasoning))
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        return client.fetchModels(url, apiKey)
    }
}
