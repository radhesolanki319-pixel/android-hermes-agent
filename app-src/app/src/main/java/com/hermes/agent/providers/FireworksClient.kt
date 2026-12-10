package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Fireworks AI provider profile — asal
 * `plugins/model-providers/fireworks/__init__.py` ka Android
 * roop. Aam OpenAI-compatible wire; asal chat call [OpenAiClient]
 * karta hai. Fallback models asal `fallback_models` se hu-ba-hu.
 * Key sirf user ke saved Settings/Keystore se aati hai.
 */
object FireworksProfile : ProviderProfile {
    override val id = "fireworks"
    override val displayName = "Fireworks AI"
    override val aliases = setOf("fireworks-ai", "fw")
    override val defaultBaseUrl = "https://api.fireworks.ai/inference/v1"
    override val fallbackModels = listOf(
        "accounts/fireworks/models/kimi-k2p6",
        "accounts/fireworks/models/glm-5p2",
        "accounts/fireworks/models/kimi-k2p7-code"
    )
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
