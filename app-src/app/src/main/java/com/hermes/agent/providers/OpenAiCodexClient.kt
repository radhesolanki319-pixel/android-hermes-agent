package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * Native OpenAICodex provider profile — Android adaptation.
 * OpenAI Codex provides code generation and reasoning capabilities.
 */
object OpenAiCodexProfile : ProviderProfile {
    override val id = "openai-codex"
    override val displayName = "OpenAICodex"
    override val aliases = setOf("codex", "codex-openai")
    override val defaultBaseUrl = "https://api.openai.com/v1"
    override val fallbackModels = listOf(
        "code-cushman-1",
        "code-davinci-2",
        "code-davinci-3",
        "text-davinci-4"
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