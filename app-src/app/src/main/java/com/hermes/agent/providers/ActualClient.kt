package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Actual Computer provider profile — asal
 * `plugins/model-providers/actual/__init__.py` ka Android roop.
 *
 * Asal profile ka koi band base URL nahi hai: inference endpoint
 * user ki config se aata hai (asal docstring: "inference opted
 * into via model.base_url in config.yaml") — isliye
 * [defaultBaseUrl] khaali hai aur bina user ke diye hue base URL
 * ke model list bhi nahi aayegi. Key sirf user ke saved
 * Settings/Keystore se aati hai; yaha koi key/default nahi hai.
 */
object ActualProfile : ProviderProfile {
    override val id = "actual"
    override val displayName = "Actual Computer"
    override val aliases = setOf("actual-computer", "actualcomputer", "aci")
    override val defaultBaseUrl = ""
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
