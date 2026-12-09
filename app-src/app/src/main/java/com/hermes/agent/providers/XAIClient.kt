package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.net.URI

/**
 * Native XAI provider profile — Android adaptation.
 * XAI provides Grok models with advanced reasoning capabilities.
 */
object XAIProfile : ProviderProfile {
    override val id = "xai"
    override val displayName = "xAI (Grok)"
    override val aliases = setOf("grok", "grok-2", "grok-vision")
    override val defaultBaseUrl = "https://api.x.ai/v1"
    override val fallbackModels = listOf(
        "grok-beta",
        "grok-2-vision",
        "grok-2"
    )
    override val supportedReasoningEfforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val topLevel = buildJsonObject {
            if (reasoning != null) {
                val effort = reasoning.effort.trim().lowercase()
                if (!reasoning.enabled || effort == "none") {
                    put("reasoning_effort", JsonPrimitive("none"))
                } else {
                    // XAI wire effort mapping
                    clampEffort(effort, supportedReasoningEfforts)?.let {
                        put("reasoning_effort", JsonPrimitive(it))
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
        return if (apiKey.isNullOrBlank()) null else client.fetchModels(url, apiKey)
    }
}