package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Arcee AI provider profile — asal
 * `plugins/model-providers/arcee/__init__.py` ka Android roop.
 * Aam OpenAI-compatible wire; asal chat call [OpenAiClient] karta
 * hai. Key sirf user ke saved Settings/Keystore se aati hai.
 */
object ArceeProfile : ProviderProfile {
    override val id = "arcee"
    override val displayName = "Arcee"
    override val aliases = setOf("arcee-ai", "arceeai")
    override val defaultBaseUrl = "https://api.arcee.ai/api/v1"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val topLevel = buildJsonObject {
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
        return ChatExtras(topLevel = topLevel)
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
