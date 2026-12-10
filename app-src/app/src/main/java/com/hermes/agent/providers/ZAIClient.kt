package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Z.AI (GLM) provider profile — asal
 * `plugins/model-providers/zai/__init__.py` ka Android roop.
 * Aam OpenAI-compatible wire; asal chat call [OpenAiClient]
 * karta hai. Fallback models asal `fallback_models` se
 * hu-ba-hu. Key sirf user ke saved Settings/Keystore se aati
 * hai.
 */
object ZAIProfile : ProviderProfile {
    override val id = "zai"
    override val displayName = "Z.AI (GLM)"
    override val aliases = setOf("glm", "z-ai", "z.ai", "zhipu")
    override val defaultBaseUrl = "https://api.z.ai/api/paas/v4"
    override val fallbackModels = listOf(
        "glm-5.2",
        "glm-5",
        "glm-4-9b"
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
