package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * Native Google AI provider profile — Android adaptation.
 * Google AI provides various models including embeddings and text generation.
 */
object GoogleAIProfile : ProviderProfile {
    override val id = "google-ai"
    override val displayName = "Google AI"
    override val aliases = setOf("google", "gemini-google", "generative-ai")
    override val defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta"
    override val fallbackModels = listOf(
        "text-bison",
        "text-bison-32k",
        "chat-bison",
        "embed-english"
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