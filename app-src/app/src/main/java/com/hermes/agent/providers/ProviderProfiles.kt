package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI

/**
 * Teen band profiles — FINAL_PLAN Kadam 2 (notes/providers §2, §5).
 *
 * Har profile ka vyavhaar asal Python profile se hu-ba-hu utra hai:
 * - `custom`: asal `plugins/model-providers/custom/__init__.py`
 * - `freellmapi`: asal `plugins/model-providers/freellmapi/__init__.py`
 * - `openrouter`: asal `plugins/model-providers/openrouter/__init__.py`
 *
 * ⚠️ FreeLLMAPI ki hardcoded fallback key yaha NAHI hai (FINAL_PLAN §3b).
 * Key sirf `ProviderKeyStore` (Keystore) se aayegi; key na ho toh call
 * bina key ke jayegi aur server mana karega — chupchaap baked key se
 * chalana band hai.
 */

// ------------------------------------------------------------------
// Host dekhne wale chhote sahayak (asal `base_url_host_matches` ki soch)
// ------------------------------------------------------------------

private fun hostOf(baseUrl: String): String {
    return try {
        val raw = baseUrl.trim()
        val uri = URI(if ("://" in raw) raw else "//$raw")
        (uri.host ?: "").lowercase().trimEnd('.')
    } catch (e: Exception) {
        ""
    }
}

private fun portOf(baseUrl: String): Int {
    return try {
        val raw = baseUrl.trim()
        val uri = URI(if ("://" in raw) raw else "//$raw")
        uri.port
    } catch (e: Exception) {
        -1
    }
}

private fun hostMatches(baseUrl: String, host: String): Boolean {
    val h = hostOf(baseUrl)
    return h == host || h.endsWith(".$host")
}

private fun looksLikeOllamaEndpoint(baseUrl: String): Boolean {
    if (portOf(baseUrl) == 11434) return true
    val h = hostOf(baseUrl)
    if (h.isEmpty()) return false
    return h == "ollama.com" || h.endsWith(".ollama.com") ||
        "ollama" in h.split(".")
}

/**
 * Custom / Ollama profile — koi bhi OpenAI-compatible endpoint
 * (Ollama, vLLM, llama.cpp, GLM-5.2 on ARK …).
 * Phone ki config asal me yahi istemal karti hai (notes/providers §2).
 */
object CustomProfile : ProviderProfile {
    override val id = "custom"
    override val displayName = "Custom (OpenAI-compatible)"
    override val aliases = setOf("ollama", "local", "vllm", "llamacpp", "llama.cpp", "llama-cpp")
    override val defaultBaseUrl = "" // User-configured — bina iske fetch nahi.
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val extraBody = buildJsonObject {
            if (ollamaNumCtx != null && ollamaNumCtx > 0) {
                putJsonObject("options") { put("num_ctx", ollamaNumCtx) }
            }
            if (reasoning != null &&
                (!reasoning.enabled || reasoning.effort.lowercase() == "none") &&
                looksLikeOllamaEndpoint(baseUrl)
            ) {
                // Ollama-native: think=False sirf Ollama URL par.
                put("think", false)
            }
        }
        // Mistral ke strict host par reasoning field bheja hi nahi jata (422).
        if (hostMatches(baseUrl, "api.mistral.ai")) {
            return ChatExtras(topLevel = buildJsonObject {}, extraBody = extraBody)
        }
        val topLevel = buildJsonObject {
            if (reasoning != null) {
                val effort = reasoning.effort.trim().lowercase()
                if (!reasoning.enabled || effort == "none") {
                    put("reasoning_effort", "none")
                } else if (hostMatches(baseUrl, "api.groq.com")) {
                    // Groq sirf low/medium/high leta hai.
                    clampEffort(effort, listOf("low", "medium", "high"))?.let {
                        put("reasoning_effort", it)
                    }
                } else {
                    clampEffort(effort, OPENAI_COMPAT_WIRE_EFFORTS)?.let {
                        put("reasoning_effort", it)
                    }
                }
            }
        }
        return ChatExtras(topLevel = topLevel, extraBody = extraBody)
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        // base_url user-configured hai; set hi nahi toh fetch bhi nahi.
        if (baseUrl.isBlank()) return null
        // Endpoint asal me Ollama ho (pakka port + /api/tags probe)
        // toh native soochi hi pakki hai — asal
        // `should_use_ollama_native_catalog` custom ke liye bhi
        // yahi kehta hai; warna aam OpenAI-style /models।
        if (OllamaLocal.shouldUseNativeCatalog(
                providerId = id,
                baseUrl = baseUrl,
                configuredBaseUrl = null,
                http = localProbeHttpClient,
                apiKey = apiKey
            )
        ) {
            val native = OllamaLocal.probeLocalModels(
                localProbeHttpClient, baseUrl, apiKey
            )
            if (native != null) return native
        }
        return client.fetchModels(baseUrl, apiKey)
    }
}

/**
 * FreeLLMAPI profile — user ka apna gateway
 * (plugin.yaml: author "Radhe Solanki (Boss)", version 1.0.0).
 * Default base: https://freellmapi-backup.onrender.com/v1
 * (2026-12-04 se backup hi MAIN FreeLLMAPI hai).
 */
object FreeLlmApiProfile : ProviderProfile {
    override val id = "freellmapi"
    override val displayName = "FreeLLM API (Flagship Router)"
    override val aliases = setOf("freeapi", "freellm", "omniroute", "flagship", "boss-router")
    override val defaultBaseUrl = "https://freellmapi-backup.onrender.com/v1"

    /** Asal `FREELLM_FLAGSHIP_MODELS` — 15 models, hu-ba-hu wahi kram. */
    override val fallbackModels = listOf(
        "auto",
        "gemini-3.8-flash",
        "claude-haiku-4.5",
        "gpt-5.1-codex",
        "qwen-3.8-27b",
        "llama-3.1-8b-instant",
        "claude-opus-5",
        "claude-sonnet-5.5",
        "gpt-5.5-fast",
        "grok-4.20-reasoning",
        "glm-5.3-flash",
        "deepseek-v4-flash",
        "deepseek-v4-pro",
        "command-a-03-2025",
        "Meta-Llama-3.3-70B-Instruct"
    )

    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // FreeLLMAPI: reasoning_effort top-level me jata hai (hu-ba-hu).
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
        // Pehle server se taaza list; na mile toh rakhi hui fallback list.
        return client.fetchModels(url, apiKey) ?: fallbackModels
    }
}

/**
 * OpenRouter profile — 200+ models ka unified API.
 * Reasoning passthrough: effort top-level me, wire set me clamp karke.
 */
object OpenRouterProfile : ProviderProfile {
    override val id = "openrouter"
    override val displayName = "OpenRouter"
    override val aliases = emptySet<String>()
    override val defaultBaseUrl = "https://openrouter.ai/api/v1"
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
        return client.fetchModels(url, apiKey)
    }
}
