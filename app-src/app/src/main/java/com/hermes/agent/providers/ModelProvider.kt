package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/**
 * Provider layer — FINAL_PLAN Kadam 2.
 *
 * Asal roop: `providers/base.py` ka `ProviderProfile` (notes/providers §2)
 * + `plugins/model-providers/<naam>/` ke profile. Sirf profile ki soch
 * nahi, uska contract bhi utra hai — base_url, reasoning ka andaaz,
 * model list ki fallback-soch — warna model ka vyavhaar badal jayega.
 *
 * Pakke niyam:
 * - Registry BAND hai (compile-time list). Folder-scan/import wali
 *   discovery NAHI hai (suraksha; notes/providers §5).
 * - Pehle sirf `custom` + `freellmapi` + `openrouter` profiles.
 * - Koi provider/model/API key yaha DEFAULT nahi hai, aur koi key code me
 *   baked NAHI hai — key sirf Android Keystore se aayegi
 *   (`ProviderKeyStore`, FINAL_PLAN §3b). Asal freellmapi plugin ki
 *   hardcoded fallback key (`FREELLM_DEFAULT_API_KEY`) yaha **daal hi
 *   nahi** — naye app me aisi key bilkul nahi hogi.
 * - User ki saved provider/model/key kabhi reset nahi hogi.
 */

/** Reasoning ki setting — asal `default_reasoning_config` ka roop. */
data class ReasoningConfig(
    val enabled: Boolean = true,
    /** Wire effort: none/minimal/low/medium/high/xhigh/max (ultra → max). */
    val effort: String = "medium"
)

/**
 * Chat call ke liye profile ke hisaab se bane hue extra hisse.
 * - `topLevel`: request JSON ke upar wale hisse me jane wale fields
 *   (jaise FreeLLMAPI ke liye top-level `reasoning_effort`).
 * - `extraBody`: request ke `extra_body` hisse me jane wale fields
 *   (jaise Ollama ke liye `think: false` ya `options.num_ctx`).
 */
data class ChatExtras(
    val topLevel: JsonObject = buildJsonObject {},
    val extraBody: JsonObject = buildJsonObject {}
)

/** Wire efforts ka kram — neeche se upar (notes: `agent/reasoning_effort.py`). */
val OPENAI_COMPAT_WIRE_EFFORTS = listOf(
    "none", "minimal", "low", "medium", "high", "xhigh", "max"
)

/**
 * Effort ko wire set me clamp karo — asal `clamp_effort` ki soch:
 * "ultra" → "max"; anjaana effort → usse neeche wala sabse bada
 * supported effort; sabse neeche se bhi kam ho toh pehla supported.
 */
fun clampEffort(effort: String?, supported: List<String>): String? {
    val wanted = effort?.trim()?.lowercase() ?: return null
    if (wanted in supported) return wanted
    val order = OPENAI_COMPAT_WIRE_EFFORTS
    val normalized = if (wanted == "ultra") "max" else wanted
    val wantedIdx = order.indexOf(normalized)
    if (wantedIdx < 0) return supported.firstOrNull()
    // Neeche ki taraf sabse nazdeek wala supported effort.
    for (i in wantedIdx downTo 0) {
        if (order[i] in supported) return order[i]
    }
    return supported.firstOrNull()
}

interface ProviderProfile {
    /** Registry wala pakka naam, jaise "custom" ya "freellmapi". */
    val id: String

    /** Screen par dikhane wala naam. */
    val displayName: String

    /** Dusre naam jinse yahi profile mile (jaise freellmapi → freeapi). */
    val aliases: Set<String>

    /**
     * Is profile ka default base URL. Khali ho toh user ko khud dena
     * hoga (custom profile) — bina base URL ke `fetchModels` null deta hai.
     */
    val defaultBaseUrl: String

    /**
     * Server se model list na mile toh yahi list dikhegi (FreeLLMAPI ki
     * 15 flagship models). Khali ho toh koi fallback nahi — server hi
     * ekmatra srot hai.
     */
    val fallbackModels: List<String>

    /** Is profile par chalne wale reasoning efforts (wire set). */
    val supportedReasoningEfforts: List<String>

    /** Default reasoning config — model ke hisaab se badal sakta hai. */
    fun defaultReasoningConfig(model: String?): ReasoningConfig? =
        ReasoningConfig(enabled = true, effort = "medium")

    /**
     * Chat call ke extra hisse banao — reasoning config, base URL (host
     * dekh kar Mistral/Groq/Ollama wale khaas niyam) aur Ollama num_ctx
     * ke hisaab se. Asal `build_api_kwargs_extras` ka Kotlin roop.
     */
    fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int? = null
    ): ChatExtras

    /**
     * Server se model list lao — na mile ya base URL khali ho toh null
     * (caller phir `fallbackModels` istemal karega). Asal `fetch_models`
     * (timeout 8s default) ka roop; network ka kaam `OpenAiClient` karta hai.
     */
    suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>?
}

/**
 * Band registry — compile-time list, pehle sirf teen profiles.
 * `find` id ya alias se (case-insensitive) dhundhta hai.
 * Koi profile chupke se default nahi banti — chunav user ka hai.
 */
object ProviderRegistry {
    private val profiles: List<ProviderProfile> = listOf(
        CustomProfile,
        FreeLlmApiProfile,
        OpenRouterProfile
    )

    fun all(): List<ProviderProfile> = profiles

    fun find(id: String?): ProviderProfile? {
        val wanted = id?.trim()?.lowercase() ?: return null
        return profiles.firstOrNull {
            it.id.lowercase() == wanted || wanted in it.aliases.map { a -> a.lowercase() }
        }
    }
}
