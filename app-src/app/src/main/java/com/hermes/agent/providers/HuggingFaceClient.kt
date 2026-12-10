package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * HuggingFace provider profile — asal
 * `plugins/model-providers/huggingface/__init__.py` ka Android
 * roop. Aam OpenAI-compatible wire (HF router); asal chat call
 * [OpenAiClient] karta hai. Fallback models asal
 * `fallback_models` se hu-ba-hu. Key (HF_TOKEN) sirf user ke
 * saved Settings/Keystore se aati hai.
 */
object HuggingFaceProfile : ProviderProfile {
    override val id = "huggingface"
    override val displayName = "HuggingFace"
    override val aliases = setOf("hf", "hugging-face", "huggingface-hub")
    override val defaultBaseUrl = "https://router.huggingface.co/v1"
    override val fallbackModels = listOf(
        "Qwen/Qwen3.5-72B-Instruct",
        "deepseek-ai/DeepSeek-V3.2"
    )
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
