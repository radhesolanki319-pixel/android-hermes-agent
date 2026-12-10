package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * Native Stability AI provider profile — Android adaptation.
 * Stability AI provides image and text generation models.
 */
object StabilityAIProfile : ProviderProfile {
    override val id = "stability-ai"
    override val displayName = "Stability AI"
    override val aliases = setOf("stability", "stability-ai-api", "stable-diffusion-api")
    override val defaultBaseUrl = "https://api.stability.ai/v1"
    override val fallbackModels = listOf(
        "stable-diffusion-xxl",
        "stable-diffusion-xl",
        "stabilityai/stable-diffusion-xxl",
        "stabilityai/stable-diffusion-xl"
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