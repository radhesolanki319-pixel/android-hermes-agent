package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * Native JinaAI provider profile — Android adaptation.
 * JinaAI provides multimodal and text embedding models.
 */
object JinaAIProfile : ProviderProfile {
    override val id = "jinaai"
    override val displayName = "JinaAI"
    override val aliases = setOf("jina", "jina-ai", "jinad")
    override val defaultBaseUrl = "https://api.jina.ai/v1"
    override val fallbackModels = listOf(
        "jina-clip-v1",
        "jina-embeddings-v2",
        "jina-llm-v1",
        "maria-embed-v1"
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