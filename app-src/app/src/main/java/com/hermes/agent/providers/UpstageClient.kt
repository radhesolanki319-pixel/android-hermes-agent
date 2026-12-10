package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Upstage Solar provider profile — asal
 * `plugins/model-providers/upstage/__init__.py` ka Android
 * roop. (Yeh file pehle SolarClient.kt naam se thi — asal
 * Hermes me "solar" Upstage profile ka alias hai, alag
 * provider nahi; isliye profile ab asal naam `upstage` se
 * hai.) Aam OpenAI-compatible wire; asal chat call
 * [OpenAiClient] karta hai. Fallback models asal
 * `fallback_models` se hu-ba-hu. Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object UpstageProfile : ProviderProfile {
    override val id = "upstage"
    override val displayName = "Upstage Solar"
    override val aliases = setOf("solar")
    override val defaultBaseUrl = "https://api.upstage.ai/v1"
    override val fallbackModels = listOf("solar-pro3")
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
