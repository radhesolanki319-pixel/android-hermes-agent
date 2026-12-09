package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Local model server profiles — §5 (LM Studio / Ollama).
 *
 * Asal roop:
 * - `lmstudio`: `plugins/model-providers/lmstudio/__init__.py` ka
 *   profile + `hermes_cli/auth.py` ki registry row (default base
 *   `http://127.0.0.1:1234/v1`, key `LM_API_KEY` — optional).
 * - `ollama`: Python me alag profile NAHI hai — `ollama` naam
 *   `custom` par normalize hota hai (`hermes_cli/auth.py` ka alias
 *   naksha) aur chat custom/OpenAI-compatible wire se jati hai;
 *   local catalog ke liye native `/api/tags` pakki soochi hai
 *   (`hermes_cli/models_local.py`)। Android par yaha alag profile
 *   isliye hai taaki picker/discovery me Ollama apne naam se mile
 *   aur native catalog jud sake — chat ka vyavhaar
 *   [CustomProfile] ko hi delegate hai, bilkul Python jaisa
 *   (ollama = custom wire)।
 *
 * Pakke niyam:
 * - Dono servers par key LAZMI NAHI hai — key khaali ho toh call
 *   bina `Authorization` header ke jayegi (asal no-auth vyavhaar);
 *   key sirf user ki Keystore-wali hogi, code me baked kabhi nahi।
 * - Default base URL sirf server ka pata hai (loopback/LAN) — yeh
 *   provider/model ka chunav NAHI hai; chunav hamesha user ka
 *   rahega, profiles khud ko select nahi karte।
 */

// ------------------------------------------------------------------
// LM Studio
// ------------------------------------------------------------------

/**
 * LM Studio profile — reasoning top-level `reasoning_effort` me
 * jata hai, model ke published `allowed_options` se gated/clamped
 * (asal profile ki yahi ek khaasiyat hai)।
 *
 * Python me agent `/api/v1/models` probe karke options cache
 * karta hai aur profile ko deta hai. Android par wahi cache is
 * profile ke paas hai: `fetchModels` (picker ka rasta) har baar
 * cache garam karta hai, aur [warmReasoningOptions] alag se bhi
 * bulaya ja sakta hai. Cache me model na ho toh woh haal hai jo
 * Python me auxiliary calls ka hota hai — probe nahi, generic
 * nested `reasoning` extra_body।
 *
 * ⚠️ Python profile apna `base_url` jaan-boojh kar khaali rakhta
 * hai taaki URL→provider khoj har loopback endpoint ko LM Studio
 * na samjhe. Android par registry row wala default base URL hai,
 * aur usi hifazat ke liye `ProviderRegistry.findByBaseUrl` me
 * lmstudio auto-detect se bahar hai (asal
 * `_NO_AUTO_DETECT_PROVIDERS` ki tarah)।
 */
object LmStudioProfile : ProviderProfile {
    override val id = "lmstudio"
    override val displayName = "LM Studio"
    override val aliases = setOf("lm-studio", "lm_studio")
    override val defaultBaseUrl = LmStudioLocal.DEFAULT_RUNTIME_BASE_URL
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = LmStudioLocal.VALID_EFFORTS

    // Probe cache: "<serverRoot>|<model>" -> allowed_options (asal
    // agent ke `_lm_reasoning_opts_cache` ki soch — process ke
    // liye, server dobara probe nahi hota jab tak fetchModels phir
    // na chale)।
    private val reasoningOptionsCache = ConcurrentHashMap<String, List<String>>()

    private fun cacheKey(baseUrl: String, model: String): String {
        val root = LmStudioLocal.serverRoot(baseUrl) ?: baseUrl.trim()
        return "$root|$model"
    }

    /** Cache me rakhe hue reasoning options — probe na hua ho toh null। */
    fun cachedReasoningOptions(baseUrl: String, model: String): List<String>? {
        return reasoningOptionsCache[cacheKey(baseUrl, model)]
    }

    /**
     * Server se taaza probe karke is model ke reasoning options
     * cache karo aur lautao (asal `lmstudio_model_reasoning_options`
     * + agent cache ka mila roop)। Server na mile toh khaali list
     * cache hoti hai — Python ki cached probe bhi fail par `[]`
     * rakhti hai।
     */
    suspend fun warmReasoningOptions(
        apiKey: String?,
        baseUrl: String,
        model: String
    ): List<String> {
        val raw = LmStudioLocal.fetchRawModelsOrNull(
            localProbeHttpClient, apiKey, baseUrl
        )
        if (raw == null) {
            // Probe fail — Python ki cached probe bhi `[]` rakhti
            // hai, taaki har call par server dobara na thoke।
            reasoningOptionsCache[cacheKey(baseUrl, model)] = emptyList()
            return emptyList()
        }
        cacheReasoningOptions(baseUrl, raw)
        return reasoningOptionsCache[cacheKey(baseUrl, model)] ?: emptyList()
    }

    private fun cacheReasoningOptions(baseUrl: String, raw: List<JsonObject>) {
        for (entry in raw) {
            val keyPrim = (entry["key"] as? JsonPrimitive)
                ?.takeIf { it.isString && it.content.isNotBlank() }
                ?: (entry["id"] as? JsonPrimitive)?.takeIf { it.isString }
            val key = keyPrim?.content?.trim().orEmpty()
            if (key.isEmpty()) continue
            reasoningOptionsCache[cacheKey(baseUrl, key)] =
                LmStudioLocal.reasoningOptions(raw, key)
        }
    }

    /**
     * Bina model jaankari wale extras — Python ka woh rasta jab
     * probe maujood nahi (auxiliary calls): generic nested
     * `reasoning` extra_body (asal `generic_nested_reasoning`)।
     */
    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        if (reasoning == null) return ChatExtras()
        val extraBody = buildJsonObject {
            putJsonObject("reasoning") {
                if (!reasoning.enabled) {
                    put("enabled", false)
                } else {
                    put("enabled", true)
                    put(
                        "effort",
                        reasoning.effort.takeIf { it.isNotBlank() } ?: "medium"
                    )
                }
            }
        }
        return ChatExtras(extraBody = extraBody)
    }

    /**
     * Model-aware extras — asal profile ka pakka vyavhaar:
     * options cache me ho toh unhi se gate + clamp karke
     * top-level `reasoning_effort`; model reasoning de hi na
     * sakta ho (sirf "off" ya kuch nahi) toh kuch mat bhejo;
     * chuna hua effort model ke options me na ho toh bhi mat
     * bhejo (server apna default lega — 400 se bachav)।
     */
    override fun buildChatExtrasForModel(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        model: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val options = cachedReasoningOptions(baseUrl, model)
            ?: return buildChatExtras(reasoning, baseUrl, ollamaNumCtx)
        val supportsReasoning = options.any { it.isNotBlank() && it != "off" }
        if (!supportsReasoning) return ChatExtras()
        val effort = LmStudioLocal.resolveEffort(reasoning, options)
            ?: return ChatExtras()
        val topLevel = buildJsonObject { put("reasoning_effort", effort) }
        return ChatExtras(topLevel = topLevel)
    }

    /**
     * Model khoj LM Studio ke APNE native endpoint se hoti hai —
     * asal profile `supports_model_listing=False` kehta hai
     * (aam `/v1/models` listing iska rasta nahi); picker ki soochi
     * `models_local` ke `/api/v1/models` probe se aati hai
     * (embedding models chhod kar)। 401/403 par
     * [LocalServerAuthException] uthega — galat key aur band
     * server alag pehchane jayein (asal `AuthError`)।
     */
    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        val raw = LmStudioLocal.fetchRawModels(
            localProbeHttpClient, apiKey, url
        ) ?: return null
        cacheReasoningOptions(url, raw)
        return LmStudioLocal.chatModelKeys(raw)
    }
}

// ------------------------------------------------------------------
// Ollama (local)
// ------------------------------------------------------------------

/**
 * Ollama (local server) profile — chat [CustomProfile] wali hi
 * wire neeti (Python me `ollama` → `custom` normalize hota hai:
 * `think: false` sirf Ollama URL par, `options.num_ctx`,
 * reasoning_effort ka OpenAI-compat clamp), lekin model khoj
 * native `/api/tags` se — wahi local Ollama ki pakki soochi hai।
 *
 * Default base URL Ollama ke OpenAI-compatible runtime ka hai
 * (`http://localhost:11434/v1`); user LAN par chal rahe server ka
 * pata base-URL override se de sakta hai (`providers.ollama.base_url`
 * ka Android roop — ProviderConfigStore ka override)।
 */
object OllamaProfile : ProviderProfile {
    override val id = "ollama"
    override val displayName = "Ollama (local)"
    override val aliases = emptySet<String>()
    override val defaultBaseUrl = OllamaLocal.DEFAULT_OPENAI_BASE_URL
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // Python me ollama ki chat custom profile se hi jati hai —
        // yaha bhi wahi extras, ek hi jagah neeti rahe।
        return CustomProfile.buildChatExtras(reasoning, baseUrl, ollamaNumCtx)
    }

    override fun buildChatExtrasForModel(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        model: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        return CustomProfile.buildChatExtras(reasoning, baseUrl, ollamaNumCtx)
    }

    /**
     * Catalog: endpoint asal Ollama server ho toh native
     * `/api/tags` (asal `_ollama_local_catalog`), warna
     * OpenAI-style `/v1/models` fallback (± `/v1` khoj ke saath)।
     * Key na ho toh bhi probe chalega — local Ollama aam taur par
     * bina key ke chalta hai; key ho toh sirf header bankar jayegi।
     */
    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        return OllamaLocal.localCatalog(
            http = localProbeHttpClient,
            openAiClient = client,
            providerId = id,
            baseUrl = url,
            apiKey = apiKey,
            configuredBaseUrl = null
        )
    }
}
