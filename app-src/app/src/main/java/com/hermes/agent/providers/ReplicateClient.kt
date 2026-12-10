package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * Native Replicate provider profile — Android adaptation.
 * Replicate provides easy deployment of open-source ML models.
 */
object ReplicateProfile : ProviderProfile {
    override val id = "replicate"
    override val displayName = "Replicate"
    override val aliases = setOf("replicate-ai", "replicate-api", "rep-api")
    override val defaultBaseUrl = "https://api.replicate.com/v1"
    override val fallbackModels = listOf(
        "meta/meta-llama-3-8b-instruct",
        "jinaai/jina-clip-v1",
        "zgibheet/stable-diffusion",
        "fireworks-ai/mlp"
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