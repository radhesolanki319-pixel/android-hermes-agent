package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * DeepSeek provider profile — asal
 * `plugins/model-providers/deepseek/__init__.py` ka Android
 * roop.
 *
 * Reasoning ka andaaz asal se hu-ba-hu: DeepSeek wire par
 * `extra_body.thinking` toggle har request par jana chahiye
 * (asal `thinking_toggle_extras(..., always_emit_toggle=True)`)
 * aur effort `DEEPSEEK_V4_EFFORTS` (low/medium/high/max,
 * xhigh → max) par clamp hota hai. Toggle sirf thinking-capable
 * models par jata hai — versioned v4+ (`deepseek-v` se shuru,
 * `deepseek-v3` nahi) ya `deepseek-flash` (asal
 * `_THINKING_CAPABLE_IDS`); model-gating [buildChatExtrasForModel]
 * me hai, bina model wale raaste par toggle hamesha jata hai
 * (asal default vyavhaar). Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object DeepseekProfile : ProviderProfile {
    override val id = "deepseek"
    override val displayName = "DeepSeek"
    override val aliases = setOf("deepseek-chat", "deep-seek")
    override val defaultBaseUrl = "https://api.deepseek.com/v1"
    override val fallbackModels = listOf("deepseek-v4-pro", "deepseek-flash")

    /** Asal `DEEPSEEK_V4_EFFORTS`. */
    override val supportedReasoningEfforts = listOf("low", "medium", "high", "max")

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras = deepseekThinkingExtras(reasoning)

    override fun buildChatExtrasForModel(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        model: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val m = model.trim().lowercase()
        val capable = (m.startsWith("deepseek-v") && !m.startsWith("deepseek-v3")) ||
            m == "deepseek-flash"
        if (!capable) return ChatExtras()
        return deepseekThinkingExtras(reasoning)
    }

    /** Asal `thinking_toggle_extras` ka DeepSeek roop (toggle hamesha jata hai). */
    private fun deepseekThinkingExtras(reasoning: ReasoningConfig?): ChatExtras {
        if (reasoning != null) {
            val effortRaw = reasoning.effort.trim().lowercase()
            if (!reasoning.enabled || effortRaw in setOf("none", "false", "disabled")) {
                return ChatExtras(extraBody = buildJsonObject {
                    putJsonObject("thinking") { put("type", "disabled") }
                })
            }
        }
        val extraBody = buildJsonObject {
            putJsonObject("thinking") { put("type", "enabled") }
        }
        val effort = reasoning?.effort?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val mapped = if (effort == "xhigh") "max" else effort
        val clamped = if (mapped == null) null else clampEffort(mapped, supportedReasoningEfforts)
        val topLevel = buildJsonObject {
            if (clamped != null && clamped in supportedReasoningEfforts) {
                put("reasoning_effort", clamped)
            }
        }
        return ChatExtras(topLevel = topLevel, extraBody = extraBody)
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
