package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Gemini provider profile — asal
 * `plugins/model-providers/gemini/__init__.py` ka Android roop.
 * Asal profile ka api_mode `chat_completions` hi rehta hai;
 * native Gemini wire ka faisla base URL dekh kar [ApiModeResolver]
 * karta hai aur asal native call [GeminiNativeClient] karta hai
 * (asal `is_native_gemini_base_url` wali soch). Key sirf user ke
 * saved Settings/Keystore se aati hai.
 */
object GeminiProfile : ProviderProfile {
    override val id = "gemini"
    override val displayName = "Gemini"
    override val aliases = setOf("google", "google-gemini", "google-ai-studio")
    override val defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta"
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
