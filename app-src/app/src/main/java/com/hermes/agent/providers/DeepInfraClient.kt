package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * DeepInfra provider profile — asal
 * `plugins/model-providers/deepinfra/__init__.py` ka Android
 * roop. Aam OpenAI-compatible wire; asal chat call [OpenAiClient]
 * karta hai. Asal profile ki fallback list khaali hai — model
 * list sirf server se aayegi. Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object DeepInfraProfile : ProviderProfile {
    override val id = "deepinfra"
    override val displayName = "DeepInfra"
    override val aliases = setOf("deep-infra", "deepinfra-ai")
    override val defaultBaseUrl = "https://api.deepinfra.com/v1/openai"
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
