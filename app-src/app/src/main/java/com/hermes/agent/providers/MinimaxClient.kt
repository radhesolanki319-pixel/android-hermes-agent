package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * MiniMax provider profiles — asal
 * `plugins/model-providers/minimax/__init__.py` ka Android
 * roop. Asal plugin teen profiles darj karta hai: `minimax`,
 * `minimax-cn` aur `minimax-oauth` — teeno Anthropic-messages
 * wire par hain (base URL `/anthropic` par khatm hota hai;
 * [ApiModeResolver] wahi mode chunta hai aur asal call
 * [AnthropicClient] karta hai). Isliye in profiles se
 * OpenAI-wala `reasoning_effort` field nahi bheja jata —
 * extras khaali hain. Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object MinimaxProfile : ProviderProfile {
    override val id = "minimax"
    override val displayName = "MiniMax"
    override val aliases = setOf("mini-max")
    override val defaultBaseUrl = "https://api.minimax.io/anthropic"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // Anthropic-messages wire — OpenAI-wala reasoning field nahi jata.
        return ChatExtras()
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        if (url.isBlank()) return null
        return client.fetchModels(url, apiKey)
    }
}

/** MiniMax China endpoint wala asal dusra profile. */
object MinimaxCnProfile : ProviderProfile {
    override val id = "minimax-cn"
    override val displayName = "MiniMax (China)"
    override val aliases = setOf("minimax-china", "minimax_cn")
    override val defaultBaseUrl = "https://api.minimaxi.com/anthropic"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        return ChatExtras()
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        if (url.isBlank()) return null
        return client.fetchModels(url, apiKey)
    }
}

/** MiniMax OAuth wala asal teesra profile. */
object MinimaxOAuthProfile : ProviderProfile {
    override val id = "minimax-oauth"
    override val displayName = "MiniMax (OAuth)"
    override val aliases = setOf("minimax_oauth", "minimax-portal", "minimax-global", "minimax-oauth-io")
    override val defaultBaseUrl = "https://api.minimax.io/anthropic"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        return ChatExtras()
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        if (url.isBlank()) return null
        return client.fetchModels(url, apiKey)
    }
}
