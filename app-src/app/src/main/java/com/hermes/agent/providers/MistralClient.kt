package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Mistral AI provider profile — asal
 * `plugins/model-providers/mistral/__init__.py` ka Android roop.
 *
 * Reasoning field: is app ka pakka niyam (CustomProfile me
 * likha hai) — Mistral ka strict host `reasoning_effort` par
 * 422 deta hai, isliye is profile se reasoning field bheja hi
 * nahi jata. Aam OpenAI-compatible wire; asal chat call
 * [OpenAiClient] karta hai. Fallback models asal
 * `fallback_models` se hu-ba-hu. Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object MistralProfile : ProviderProfile {
    override val id = "mistral"
    override val displayName = "Mistral AI"
    override val aliases = setOf("mistralai", "mistral-ai")
    override val defaultBaseUrl = "https://api.mistral.ai/v1"
    override val fallbackModels = listOf(
        "codestral-latest",
        "mistral-large-4",
        "ministral-8b-latest"
    )
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // Mistral host reasoning field leta hi nahi (upar dekho).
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
