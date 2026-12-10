package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Kimi Coding provider profiles — asal
 * `plugins/model-providers/kimi-coding/__init__.py` ka Android
 * roop. Asal plugin do profiles darj karta hai: `kimi-coding`
 * (Moonshot global) aur `kimi-coding-cn` (Moonshot China).
 *
 * Reasoning ka andaaz asal se hu-ba-hu: Moonshot wire par
 * `extra_body.thinking` toggle aur top-level `reasoning_effort`
 * dono ek saath nahi ja sakte (400) — effort mile toh sirf
 * effort, warna toggle (asal `thinking_toggle_extras`).
 * Effort set `KIMI_K3_EFFORTS` (low/high/max) hai, overrides:
 * medium → high, xhigh → max. Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object KimiCodingProfile : ProviderProfile {
    override val id = "kimi-coding"
    override val displayName = "Kimi Coding"
    override val aliases = setOf("kimi", "moonshot", "kimi-for-coding")
    override val defaultBaseUrl = "https://api.moonshot.ai/v1"
    override val fallbackModels = emptyList<String>()

    /** Asal `KIMI_K3_EFFORTS`. */
    override val supportedReasoningEfforts = listOf("low", "high", "max")

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras = kimiThinkingExtras(reasoning, supportedReasoningEfforts)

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

/** Moonshot China wala dusra asal profile — upar wala hi andaaz, sirf endpoint alag. */
object KimiCodingCnProfile : ProviderProfile {
    override val id = "kimi-coding-cn"
    override val displayName = "Kimi Coding (China)"
    override val aliases = setOf("kimi-cn", "moonshot-cn")
    override val defaultBaseUrl = "https://api.moonshot.cn/v1"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = listOf("low", "high", "max")

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras = kimiThinkingExtras(reasoning, supportedReasoningEfforts)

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

/** Asal `thinking_toggle_extras` ka Kimi roop — effort mile toh toggle nahi jata. */
private fun kimiThinkingExtras(
    reasoning: ReasoningConfig?,
    efforts: List<String>
): ChatExtras {
    if (reasoning != null && !reasoning.enabled) {
        return ChatExtras(extraBody = buildJsonObject {
            putJsonObject("thinking") { put("type", "disabled") }
        })
    }
    val effort = reasoning?.effort?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val mapped = when (effort) {
        "medium" -> "high"
        "xhigh" -> "max"
        else -> effort
    }
    val clamped = if (mapped == null || mapped == "none") {
        null
    } else {
        clampEffort(mapped, efforts)
    }
    if (clamped != null && clamped in efforts) {
        return ChatExtras(topLevel = buildJsonObject {
            put("reasoning_effort", clamped)
        })
    }
    return ChatExtras(extraBody = buildJsonObject {
        putJsonObject("thinking") { put("type", "enabled") }
    })
}
