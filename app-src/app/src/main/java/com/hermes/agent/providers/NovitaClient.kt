package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * NovitaAI provider profile — asal
 * `plugins/model-providers/novita/__init__.py` ka Android roop.
 * Aam OpenAI-compatible wire; asal chat call [OpenAiClient]
 * karta hai. Fallback models asal `fallback_models` se
 * hu-ba-hu. Key sirf user ke saved Settings/Keystore se aati
 * hai.
 */
object NovitaProfile : ProviderProfile {
    override val id = "novita"
    override val displayName = "NovitaAI"
    override val aliases = setOf("novita-ai", "novitaai")
    override val defaultBaseUrl = "https://api.novita.ai/openai/v1"
    override val fallbackModels = listOf(
        "moonshotai/kimi-k2.5",
        "minimax/minimax-m2.7",
        "zai-org/glm-5",
        "deepseek/deepseek-v3-0324",
        "deepseek/deepseek-r1-0528",
        "qwen/qwen3-235b-a22b-fp8"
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
