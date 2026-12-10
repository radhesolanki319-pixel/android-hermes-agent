package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Groq Cloud provider profile — asal
 * `plugins/model-providers/groq/__init__.py` ka Android roop.
 *
 * Asal profile ki khaasiyat: uska `build_api_kwargs_extras`
 * hamesha khaali extras deta hai — "Groq rejects session_id and
 * unsupported reasoning_effort" — isliye yaha bhi koi
 * reasoning_effort nahi bheja jata. Aam OpenAI-compatible wire;
 * asal chat call [OpenAiClient] karta hai. Fallback models asal
 * `fallback_models` se hu-ba-hu. Key sirf user ke saved
 * Settings/Keystore se aati hai.
 */
object GroqProfile : ProviderProfile {
    override val id = "groq"
    override val displayName = "Groq Cloud"
    override val aliases = setOf("groq-cloud", "groqcloud")
    override val defaultBaseUrl = "https://api.groq.com/openai/v1"
    override val fallbackModels = listOf("openai/gpt-oss-20b", "openai/gpt-oss-120b")
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // Asal profile hamesha khaali extras deta hai (upar dekho).
        return ChatExtras()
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
