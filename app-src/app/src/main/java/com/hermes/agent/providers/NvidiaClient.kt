package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * NVIDIA NIM provider profile — asal
 * `plugins/model-providers/nvidia/__init__.py` ka Android roop.
 * Aam OpenAI-compatible wire; asal chat call [OpenAiClient]
 * karta hai. Fallback models asal `fallback_models` se
 * hu-ba-hu. Asal profile ka khaas kaam tool messages se
 * `name`/`tool_name` field hatana hai (prepare_messages) —
 * Kotlin profile contract me us hook ki jagah nahi hai, woh
 * seema yaha saaf likhi hai. Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object NvidiaProfile : ProviderProfile {
    override val id = "nvidia"
    override val displayName = "NVIDIA NIM"
    override val aliases = setOf("nvidia-nim", "nim", "build-nvidia", "nemotron")
    override val defaultBaseUrl = "https://integrate.api.nvidia.com/v1"
    override val fallbackModels = listOf(
        "nvidia/llama-3.1-nemotron-70b-instruct",
        "nvidia/llama-3.3-70b-instruct"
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
