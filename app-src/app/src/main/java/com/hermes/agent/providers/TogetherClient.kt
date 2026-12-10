package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * Native Together AI provider profile — Android adaptation.
 * Together AI provides access to various open-source models.
 */
object TogetherProfile : ProviderProfile {
    override val id = "together"
    override val displayName = "Together AI"
    override val aliases = setOf("together-ai", "together-model", "together-model-api")
    override val defaultBaseUrl = "https://api.together.xyz/v1"
    override val fallbackModels = listOf(
        "meta-llama/Llama-3-8B-Instruct",
        "meta-llama/Llama-3-70B-Instruct",
        "mistralai/Mistral-7B-Instruct-v0.1",
        "mistralai/Mistral-7B-Instruct-v0.2"
    )
    override val supportedReasoningEfforts = listOf("none", "low", "medium", "high", "max")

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
                    clampEffort(effort, listOf("low", "medium", "high"))?.let {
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
        return client.fetchModels(url, apiKey)
    }
}