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
 * - Registry compile-time hai; folder-scan/Python-import wali
 *   discovery ka Android roop `ProviderRegistry.discover()` hai —
 *   bundled profile modules ki band soochi hi "scan" hai
 *   (PARITY_LIST §5, 🚫 #3 ka Android roop).
 * - Bundled profiles ki band soochi neeche hai — asal 44 plugin
 *   folders ke saare profiles (kuch folders ke kai variants ke
 *   saath); sirf `copilot-acp` (ACP transport, HTTP API nahi)
 *   aur `solstice` (asal me bhi hidden) darj nahi hain.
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
     * Model-aware extras — kuch profiles (LM Studio) ko reasoning
     * ke liye model ki published jaankari chahiye hoti hai, isliye
     * agent ([com.hermes.agent.agent.ModelSelection]) model ke
     * saath yahi bulata hai. Default roop aam [buildChatExtras] hi
     * hai — jin profiles ko model se farak nahi padta, unka
     * vyavhaar bilkul waisa ka waisa rahega।
     */
    fun buildChatExtrasForModel(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        model: String,
        ollamaNumCtx: Int? = null
    ): ChatExtras = buildChatExtras(reasoning, baseUrl, ollamaNumCtx)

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
 * Provider discovery ka natija — ek profile ka bayan (asal
 * `list_providers()` + manifest introspection ka roop). Picker/UI/API
 * yahi istemal karte hain; isme koi key nahi hoti, sirf pehchan.
 */
data class ProviderDescriptor(
    val id: String,
    val displayName: String,
    /** Dusre naam jinse yahi profile milti hai. */
    val aliases: List<String>,
    /** Discovery ka srot: "bundled" (app ke saath aaya) ya "runtime". */
    val source: String,
    val defaultBaseUrl: String,
    /** Sach ho toh base URL user ko khud dena hoga (jaise `custom`). */
    val requiresUserBaseUrl: Boolean,
    /** Server se list na mile toh dikhne wale rakhe hue models. */
    val fallbackModels: List<String>
)

/**
 * Provider registry + discovery — PARITY_LIST §5 (🚫 #3 ka Android roop).
 *
 * Asal roop: `providers/__init__.py` — `_discover_providers()` pehle
 * `plugins/model-providers/<naam>/` folders scan karke har plugin ko
 * import karta hai; har plugin module-level par `register_provider()`
 * bulata hai; registry naam/alias se bharti hai, baad wala likhne wala
 * pehle wale ko hata sakta hai (last-writer-wins), aur har profile ka
 * srot (`bundled`/`user`/`entrypoint`) yaad rehta hai
 * (`provider_source()`).
 *
 * Android par Python plugin import chal hi nahi sakta — isliye yaha
 * discovery ka roop hai: **compile-time registry**. "Folder scan" ki
 * jagah app ke andar likhe hue profile modules ki band soochi hai
 * ([bundledProfiles]); `discover()` wahi "scan" hai — har profile ko
 * registry me darj karke uska descriptor deta hai. Runtime par
 * `register()` se naya Kotlin profile bhi darj ho sakta hai (asal
 * `register_provider()` ki tarah, last-writer-wins + srot ke saath).
 *
 * Pakke niyam barkarar:
 * - Koi profile chupke se default nahi banti — chunav user ka hai.
 * - Koi key yaha nahi hai; key sirf `ProviderKeyStore` (Keystore) se.
 */
object ProviderRegistry {
    /**
     * Bundled profiles — compile-time "plugin folders" ka Android roop.
     * Naya profile Kotlin me likh kar yaha jodna hi "discovery" hai;
     * kram wahi hai jo asal bundled scan ka tha (naam ke hisaab se).
     */
    private val bundledProfiles: List<ProviderProfile> = listOf(
        ActualProfile,
        AiGatewayProfile,
        AlibabaProfile,
        AlibabaCnProfile,
        AlibabaCodingPlanProfile,
        AlibabaCodingPlanCnProfile,
        AlibabaTokenPlanProfile,
        AlibabaTokenPlanCnProfile,
        AnthropicProfile,
        ArceeProfile,
        AzureFoundryProfile,
        BedrockProfile,
        CommandCodeProfile,
        CommandCodeAnthropicProfile,
        CopilotProfile,
        CustomProfile,
        DeepInfraProfile,
        DeepseekProfile,
        FireworksProfile,
        FreeLlmApiProfile,
        GeminiProfile,
        GmiProfile,
        GroqProfile,
        HuggingFaceProfile,
        KiloCodeProfile,
        KimiCodingProfile,
        KimiCodingCnProfile,
        LmStudioProfile,
        MetaAiProfile,
        MinimaxProfile,
        MinimaxCnProfile,
        MinimaxOAuthProfile,
        MistralProfile,
        NebiusProfile,
        NousProfile,
        NovitaProfile,
        NvidiaProfile,
        OllamaProfile,
        OllamaCloudProfile,
        CodexOAuthProfile,
        OpenCodeGoProfile,
        OpenCodeZenProfile,
        OpenRouterProfile,
        QwenOAuthProfile,
        RouterProfile,
        StepFunProfile,
        TencentTokenHubProfile,
        UpstageProfile,
        VertexProfile,
        XAIProfile,
        XaiOAuthProfile,
        XiaomiProfile,
        ZAIProfile
    )

    /**
     * URL se khud pehchane na jane wale providers — asal
     * `_NO_AUTO_DETECT_PROVIDERS` (auth.py): `lmstudio` ka default
     * base loopback hai; host-milan se use chunna har
     * 127.0.0.1/localhost endpoint (Ollama, llama.cpp, vLLM) ko
     * LM Studio bana dega aur local-server khoj band ho jayegi।
     */
    private val NO_AUTO_DETECT_IDS = setOf("lmstudio")

    private val registry = LinkedHashMap<String, ProviderProfile>()
    private val sources = HashMap<String, String>()
    private val aliasToId = HashMap<String, String>()
    private var discovered = false

    /**
     * Discovery chalao (asal `_discover_providers`) — pehli baar me
     * bundled profiles darj hote hain; dobara bulane par kuch nahi
     * badalta. Natija: saare profiles ke descriptors, registry kram me.
     */
    @Synchronized
    fun discover(): List<ProviderDescriptor> {
        ensureDiscovered()
        return descriptors()
    }

    /** Discovery ho chuki hai ya nahi (jaanch ke liye). */
    @Synchronized
    fun isDiscovered(): Boolean = discovered

    /**
     * Naya profile darj karo — asal `register_provider()`: ek hi naam
     * dobara aaye toh naya wala jeet-ta hai, aur uska srot badal jata
     * hai. Alias bhi usi ke naam se jud jate hain.
     */
    @Synchronized
    fun register(profile: ProviderProfile, source: String = "runtime") {
        ensureDiscovered()
        registerInternal(profile, source)
    }

    private fun registerInternal(profile: ProviderProfile, source: String) {
        registry[profile.id] = profile
        sources[profile.id] = source
        for (alias in profile.aliases) {
            aliasToId[alias.trim().lowercase()] = profile.id
        }
    }

    @Synchronized
    private fun ensureDiscovered() {
        if (discovered) return
        // Pehle discovered flag lagao — asal Python bhi discovery ke
        // beech wali registration ko isi tarah sambhalta hai.
        discovered = true
        for (profile in bundledProfiles) {
            registerInternal(profile, source = "bundled")
        }
    }

    /** Saare profiles — ek prati canonical naam (asal `list_providers()`). */
    @Synchronized
    fun all(): List<ProviderProfile> {
        ensureDiscovered()
        return registry.values.toList()
    }

    /** Saare profiles ke descriptors — discovery ki report. */
    @Synchronized
    fun descriptors(): List<ProviderDescriptor> {
        ensureDiscovered()
        return registry.values.map { profile ->
            ProviderDescriptor(
                id = profile.id,
                displayName = profile.displayName,
                aliases = profile.aliases.sorted(),
                source = sources[profile.id] ?: "runtime",
                defaultBaseUrl = profile.defaultBaseUrl,
                requiresUserBaseUrl = profile.defaultBaseUrl.isBlank(),
                fallbackModels = profile.fallbackModels
            )
        }
    }

    /** Profile ka discovery srot (asal `provider_source()`) — na mile toh null. */
    @Synchronized
    fun sourceOf(idOrAlias: String?): String? {
        ensureDiscovered()
        val profile = findLocked(idOrAlias) ?: return null
        return sources[profile.id]
    }

    /**
     * Id ya alias se profile dhundho (case-insensitive) — asal
     * `get_provider_profile()` ki soch ke saath:
     * - `custom:<route>` wala naam na mile toh generic `custom`
     *   profile hi uska jawab hai (asal me bhi named custom routes
     *   generic wire policy sajha karte hain).
     */
    @Synchronized
    fun find(id: String?): ProviderProfile? {
        ensureDiscovered()
        return findLocked(id)
    }

    private fun findLocked(id: String?): ProviderProfile? {
        val wanted = id?.trim()?.lowercase() ?: return null
        if (wanted.isEmpty()) return null
        registry[wanted]?.let { return it }
        aliasToId[wanted]?.let { canonical -> registry[canonical]?.let { return it } }
        // Asal custom-route fallback: "custom:<kuch bhi>" → generic custom.
        if (wanted.startsWith("custom:")) {
            return registry["custom"]
        }
        return null
    }

    /**
     * Base URL se discovery — diye hue endpoint ko kaunsa profile
     * pehchanta hai? Host ka milan profile ke default base URL ke
     * host se; Ollama wale nishan (port 11434 / ollama host) mile toh
     * `custom` profile (asal runtime bhi Ollama ko custom se jodta
     * hai). Kuch na mile toh null — koi zabardasti default nahi.
     */
    @Synchronized
    fun findByBaseUrl(baseUrl: String?): ProviderProfile? {
        ensureDiscovered()
        val raw = baseUrl?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val host = hostOfUrl(raw)
        if (host.isNotEmpty()) {
            for (profile in registry.values) {
                if (profile.id in NO_AUTO_DETECT_IDS) continue
                val defaultHost = hostOfUrl(profile.defaultBaseUrl)
                if (defaultHost.isNotEmpty() &&
                    (host == defaultHost || host.endsWith(".$defaultHost"))
                ) {
                    return profile
                }
            }
        }
        if (portOfUrl(raw) == 11434 || host == "ollama.com" ||
            host.endsWith(".ollama.com") || "ollama" in host.split(".")
        ) {
            return registry["custom"]
        }
        return null
    }

    private fun hostOfUrl(url: String): String {
        return try {
            val uri = java.net.URI(if ("://" in url) url else "//$url")
            (uri.host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }

    private fun portOfUrl(url: String): Int {
        return try {
            val uri = java.net.URI(if ("://" in url) url else "//$url")
            uri.port
        } catch (e: Exception) {
            -1
        }
    }
}
