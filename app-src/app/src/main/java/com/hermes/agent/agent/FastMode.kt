package com.hermes.agent.agent

import com.hermes.agent.providers.FAST_MODE_LIMIT_HEADERS
import com.hermes.agent.providers.OpenAiClientException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.net.URI

/**
 * Fast mode (PARITY_LIST §1; asal `agent/fast_mode.py` +
 * `hermes_cli/models.py` ke fast-mode hisso ka port).
 *
 * `agent.service_tier`: null (normal), `"priority"` / `"ultrafast"`
 * (static tier — har request par), `"auto"` (har user turn par
 * `fast_auto_seconds` ki window khulti hai) ya `"cold"` (sirf session
 * ka pehla turn, pehle se history na ho, window khulti hai).
 *
 * Provider ka fast override request kwargs par hi lagta hai — sirf
 * per-request params (`service_tier` / `speed`) badalte hain, isliye
 * request body byte-identical rehti hai. Anthropic har speed ke liye
 * alag prompt cache rakhta hai, isliye har Anthropic window boundary
 * par prefix nayi speed se dobara likha jata hai.
 *
 * Static tier asal me `agent.request_overrides` me build time par pin
 * hota hai; yaha wahi asar `requestOverrideFor` se har request par
 * nikalta hai (model/route har turn badal sakta hai, isliye resolve
 * har request par hota hai — natija wahi).
 *
 * Koi default nahi: serviceTier null ho toh fast mode kabhi nahi
 * chalta (config §4 system ke saath aayegi; tab tak ctor param).
 */
object FastMode {

    /** Bounded modes — inke liye window khulti hai (`beginTurn`). */
    val BOUNDED_MODES: Set<String> = setOf("auto", "cold")

    /** `fast_auto_seconds` ka default (asal `DEFAULT_WINDOW_SECONDS`). */
    const val DEFAULT_WINDOW_SECONDS: Double = 60.0

    /** Har request par lagne wale static tiers. */
    val STATIC_TIERS: Set<String> = setOf("priority", "ultrafast")

    /** User/config shabd jo normal (koi fast mode nahi) ke barabar hain. */
    val NORMAL_TIER_WORDS: Set<String> =
        setOf("", "normal", "default", "standard", "off", "none")

    /** User/config shabd -> agent.service_tier (ek hi table — asal
     * `SERVICE_TIER_WORDS`; naya tier ek hi edit hai). */
    val SERVICE_TIER_WORDS: Map<String, String> = mapOf(
        "fast" to "priority",
        "priority" to "priority",
        "on" to "priority",
        "ultrafast" to "ultrafast",
        "auto" to "auto",
        "cold" to "cold"
    )

    /** Fast-mode rate-limit headers — 0 ka matlab org ke paas is model
     * ke liye fast capacity hi nahi hai (asal `_FAST_LIMIT_HEADERS`;
     * source of truth `providers/FAST_MODE_LIMIT_HEADERS` hai). */
    val FAST_LIMIT_HEADERS: List<String> = FAST_MODE_LIMIT_HEADERS

    /** OpenAI flagship jo Priority Processing le sakte hain (prefix —
     * asal `_OPENAI_FAST_MODE_PREFIXES`). Codex-series bahar hai —
     * Codex Responses API `service_tier` leta hi nahi. */
    val OPENAI_FAST_MODE_PREFIXES: List<String> = listOf("gpt-", "o1", "o3", "o4")

    /** OpenAI Ultrafast — family nahi, per-model list (asal
     * `_OPENAI_ULTRAFAST_MODELS`). */
    val OPENAI_ULTRAFAST_MODELS: Set<String> = setOf("gpt-6-astra")

    /** Claude models jo `speed: "fast"` lete hain (asal
     * `_ANTHROPIC_FAST_MODE_MODELS` — exact ids, family prefix nahi:
     * Opus 4.7 param par error deta hai, Opus 4.6 chup-chaap standard
     * speed par chal kar bill karta hai). */
    val ANTHROPIC_FAST_MODE_MODELS: Set<String> =
        setOf("claude-opus-4-8", "claude-opus-5", "claude-opus-5-5")

    /** `-900k` context-variant ke eligible base (asal
     * `_CODEX_900K_ELIGIBLE_BASES` — sirf ultrafast jaanch ke liye
     * suffix strip karne me kaam aata hai). */
    val CODEX_900K_ELIGIBLE_BASES: Set<String> = setOf(
        "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
        "gpt-6-sol", "gpt-6-luna", "gpt-5.4",
        "gpt-daybreak-blue-latest", "gpt-6-astra", "gpt-6.1-sol"
    )
    val CODEX_900K_SNAPSHOT_BASES: List<String> = listOf(
        "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna", "gpt-6-sol", "gpt-6-luna"
    )
    const val CODEX_CONTEXT_VARIANT_SUFFIX: String = "-900k"

    /**
     * Provider aliases — sirf fast-mode route gate ke liye chahiye
     * wale (asal `_PROVIDER_ALIASES` ka chhota hissa; poori table
     * §5 providers me hai).
     */
    val PROVIDER_ALIASES: Map<String, String> = mapOf(
        "claude" to "anthropic",
        "claude-code" to "anthropic",
        "grok" to "xai",
        "x-ai" to "xai",
        "x.ai" to "xai",
        "chatgpt" to "openai-codex",
        "chatgpt-codex" to "openai-codex"
    )

    /** `agent.service_tier` user/config shabd se; normal aur anjaan shabd par null. */
    fun parseServiceTier(raw: Any?): String? {
        val value = raw?.toString()?.trim()?.lowercase() ?: ""
        if (value in NORMAL_TIER_WORDS) return null
        return SERVICE_TIER_WORDS[value]
    }

    /**
     * Sakht roop — `""` normal pin karta hai, anjaan shabd par
     * IllegalArgumentException (chup-chaap normal padhne ke bajay).
     */
    fun parseExactServiceTier(raw: Any?): String {
        val value = raw?.toString()?.trim()?.lowercase() ?: ""
        if (value !in NORMAL_TIER_WORDS && value !in SERVICE_TIER_WORDS) {
            throw IllegalArgumentException("unknown service tier: $value")
        }
        return parseServiceTier(value) ?: ""
    }

    /** Stored tier ka user-facing shabd (`priority` -> `fast`, null/"" -> `normal`). */
    fun serviceTierWord(tier: String?): String = when (tier) {
        "priority" -> "fast"
        null, "" -> "normal"
        else -> tier
    }

    /** Lowercase karke `vendor/` prefix hatana (asal `_strip_vendor_prefix`). */
    fun stripVendorPrefix(modelId: String): String {
        val raw = modelId.trim().lowercase()
        return if ("/" in raw) raw.substringAfter("/", raw) else raw
    }

    /** Grok 4.6 family hai ya nahi (asal `is_grok_46_family`). */
    fun isGrok46Family(model: String): Boolean {
        val name = model.trim().lowercase().replace("_", "-").substringAfterLast("/")
        return name == "grok-4.6" || name.startsWith("grok-4.6-")
    }

    /** Anthropic Fast Mode wala Claude model hai ya nahi (asal
     * `is_anthropic_fast_mode_model` — vendor prefix, dotted aur
     * dated spelling sab chalti hain). */
    fun isAnthropicFastModeModel(model: String?): Boolean {
        var name = (model ?: "").trim().lowercase().substringBefore(":")
            .substringAfterLast("/")
        // `claude-opus-4.8` jaisi dotted spelling -> `claude-opus-4-8`.
        name = name.replace(Regex("(\\d)\\.(\\d)"), "$1-$2")
        // Aakhri `-YYYYMMDD` date suffix hatana.
        name = name.replace(Regex("-\\d{8}$"), "")
        return name in ANTHROPIC_FAST_MODE_MODELS
    }

    /** OpenAI flagship Priority Processing ke layak hai ya nahi (asal
     * `_is_openai_fast_model`). */
    fun isOpenAiFastModel(modelId: String?): Boolean {
        val base = stripVendorPrefix(modelId ?: "").substringBefore(":")
        return base.isNotEmpty() && "codex" !in base &&
            OPENAI_FAST_MODE_PREFIXES.any { base.startsWith(it) }
    }

    /** Is model ke liye `/fast` toggle dikhana chahiye ya nahi (asal
     * `model_supports_fast_mode`). */
    fun modelSupportsFastMode(modelId: String?): Boolean =
        isAnthropicFastModeModel(modelId) ||
            isOpenAiFastModel(modelId) ||
            isGrok46Family(modelId ?: "")

    /** Provider id ko canonical roop me (asal `normalize_provider` —
     * yaha sirf gate ke liye chahiye wale aliases). */
    fun normalizeProvider(provider: String?): String {
        val raw = if (provider.isNullOrEmpty()) "openrouter" else provider
        val normalized = raw.trim().lowercase()
        return PROVIDER_ALIASES[normalized] ?: normalized
    }

    /**
     * Sirf pehli-party endpoint jo fast mode ka bill deti hai, usi ko
     * fast params milte hain — proxy ko kabhi nahi (asal
     * `_fast_mode_route_supported`).
     */
    fun fastModeRouteSupported(
        modelId: String?,
        provider: String?,
        baseUrl: String?
    ): Boolean {
        val allowed: Map<String, String> = when {
            isAnthropicFastModeModel(modelId) -> mapOf("anthropic" to "api.anthropic.com")
            isGrok46Family(modelId ?: "") -> mapOf("xai" to "api.x.ai")
            else -> mapOf(
                "openai" to "api.openai.com",
                "openai-api" to "api.openai.com",
                "openai-codex" to "chatgpt.com"
            )
        }
        if (!provider.isNullOrEmpty() && normalizeProvider(provider) !in allowed) return false
        val host = try {
            URI(baseUrl ?: "").host?.lowercase() ?: ""
        } catch (e: Exception) {
            ""
        }
        return host.isEmpty() || host in allowed.values
    }

    /** Lowercase slug bina `vendor/` ke (asal `_bare_codex_slug`). */
    fun bareCodexSlug(model: String?): String =
        (model ?: "").trim().lowercase().substringAfterLast("/")

    /** `-900k` variant ka eligible base, warna null (asal
     * `_codex_variant_base`). */
    fun codexVariantBase(model: String?): String? {
        val slug = bareCodexSlug(model)
        val base = if (slug.endsWith(CODEX_CONTEXT_VARIANT_SUFFIX)) {
            slug.dropLast(CODEX_CONTEXT_VARIANT_SUFFIX.length)
        } else {
            null
        }
        return if (base != null && isCodex900kBase(base)) base else null
    }

    /** `-900k` eligibility ka ek source of truth (asal
     * `is_codex_900k_base`). */
    fun isCodex900kBase(model: String?): Boolean {
        val slug = bareCodexSlug(model)
        if (slug.isEmpty() || slug.endsWith(CODEX_CONTEXT_VARIANT_SUFFIX)) return false
        if (slug in CODEX_900K_ELIGIBLE_BASES) return true
        val dateRe = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        return CODEX_900K_SNAPSHOT_BASES.any { base ->
            slug.startsWith("$base-") && dateRe.matches(slug.substring(base.length + 1))
        }
    }

    /** Valid `-900k` suffix hatana (asal
     * `strip_codex_context_variant_suffix`); galat alias waisa ka
     * waisa rehta hai taaki API par imaandari se fail ho. */
    fun stripCodexContextVariantSuffix(model: String?): String {
        val raw = (model ?: "").trim()
        return if (codexVariantBase(raw) != null) {
            raw.dropLast(CODEX_CONTEXT_VARIANT_SUFFIX.length)
        } else {
            raw
        }
    }

    /** OpenAI Ultrafast is model par hai ya nahi (asal
     * `model_supports_ultrafast` — per-model, family nahi). */
    fun modelSupportsUltrafast(modelId: String?): Boolean {
        val base = stripVendorPrefix(stripCodexContextVariantSuffix(modelId ?: ""))
            .substringBefore(":")
        return base in OPENAI_ULTRAFAST_MODELS
    }

    /**
     * Ek request ka fast override — `{"speed": "fast"}` (Anthropic
     * Fast Mode) ya `{"service_tier": "priority"}` (OpenAI / xAI
     * Priority Processing) — ya null jab unsupported ho. `tier =
     * "ultrafast"` OpenAI Ultrafast maangta hai (sirf ultrafast model
     * par, warna null — kabhi chup-chaap dusre paid tier par downgrade
     * nahi). (Asal `resolve_fast_mode_overrides`.)
     */
    data class FastOverride(val serviceTier: String? = null, val speed: String? = null)

    fun resolveFastModeOverrides(
        modelId: String?,
        provider: String? = null,
        baseUrl: String? = null,
        tier: String? = null
    ): FastOverride? {
        if (!modelSupportsFastMode(modelId)) return null
        if ((!provider.isNullOrEmpty() || !baseUrl.isNullOrEmpty()) &&
            !fastModeRouteSupported(modelId, provider, baseUrl)
        ) return null
        if (tier == "ultrafast") {
            return if (modelSupportsUltrafast(modelId)) {
                FastOverride(serviceTier = "ultrafast")
            } else {
                null
            }
        }
        return if (isAnthropicFastModeModel(modelId)) {
            FastOverride(speed = "fast")
        } else {
            FastOverride(serviceTier = "priority")
        }
    }

    /**
     * 429 wali galti fast-mode ki wajah se hai ya nahi: `speed:
     * "fast"` wale request par fast-limit header 0 ho (org ke paas is
     * model ke liye fast capacity hi nahi — wait ya key rotation se
     * nahi badlega). (Asal `fast_mode_unprovisioned` — header
     * `OpenAiClientException.headers` se aate hain.)
     */
    fun fastModeUnprovisioned(
        error: OpenAiClientException,
        requestHadFastSpeed: Boolean
    ): Boolean {
        if (error.statusCode != 429 || !requestHadFastSpeed) return false
        return FAST_LIMIT_HEADERS.any { name ->
            error.headers.entries.any { (k, v) ->
                k.equals(name, ignoreCase = true) && v.trim() == "0"
            }
        }
    }

    /**
     * `extra_body` me `speed` jodna (fast override) — profile ka
     * extra_body waisa ka waisa rehta hai, sirf speed judta hai.
     */
    fun mergeSpeed(extraBody: JsonObject?, speed: String?): JsonObject? {
        if (speed == null) return extraBody
        return buildJsonObject {
            extraBody?.entries?.forEach { (k, v) -> put(k, v) }
            put("speed", JsonPrimitive(speed))
        }
    }

    /** Request ke extra_body me `speed: "fast"` hai ya nahi. */
    fun requestHasFastSpeed(extraBody: JsonObject?): Boolean {
        val speed = extraBody?.get("speed") as? JsonPrimitive ?: return false
        return speed.content == "fast"
    }
}

/** Fast mode ki setting (asal `agent.service_tier` +
 * `agent.fast_auto_seconds` — koi default tier nahi, null = normal). */
data class FastModeConfig(
    /** Parsed tier: null (normal), "priority", "ultrafast", "auto",
     * "cold" — user/config shabd ko `FastMode.parseServiceTier` se
     * parse karke rakho (UI §4 config ke saath aayegi). */
    val serviceTier: String? = null,
    val fastAutoSeconds: Double = FastMode.DEFAULT_WINDOW_SECONDS
)

/**
 * Ek agent instance ka fast-mode state — window + woh models jin par
 * fast capacity nahi hai (session bhar). (Asal agent ke `_fast_until`
 * aur `_fast_mode_unavailable_models`.)
 *
 * `nowMs` test ke liye injectable hai (asal `time.monotonic`).
 */
class FastModeState(
    private val config: FastModeConfig = FastModeConfig(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    /** Window kab tak khuli hai (monotonic ms; 0 = band). */
    private var fastUntilMs: Long = 0L

    /** Jin models par fast capacity nahi hai — un par `speed` dobara
     * kabhi nahi bheja jata (session bhar). */
    private val unavailableModels = mutableSetOf<String>()

    /** User-turn boundary par window kholo ya mana karo (asal
     * `begin_turn` — `hasPriorHistory` = session me pehle se koi
     * user/assistant/tool message hai). */
    fun beginTurn(hasPriorHistory: Boolean) {
        fastUntilMs = 0L
        val mode = config.serviceTier
        if (mode !in FastMode.BOUNDED_MODES) return
        if (mode == "cold" && hasPriorHistory) return
        val window = config.fastAutoSeconds.coerceAtLeast(0.0)
        fastUntilMs = nowMs() + (window * 1000).toLong()
    }

    /** Window khuli hai ya nahi. */
    fun isWindowOpen(): Boolean =
        config.serviceTier in FastMode.BOUNDED_MODES && nowMs() < fastUntilMs

    /**
     * Is request ka fast override (asal `effective_request_overrides`
     * ka fast hissa): static tier har request par, bounded tier sirf
     * khuli window me. `speed` wala override us model par kabhi nahi
     * jata jise unavailable mark kiya gaya ho (asal `speed` pop kar
     * deta hai — Anthropic override sirf speed hi hota hai, isliye
     * uska natija koi override nahi; OpenAI/xAI ka `service_tier`
     * wala override speed se alag hai aur bana rehta hai).
     */
    fun requestOverrideFor(
        model: String?,
        provider: String?,
        baseUrl: String?
    ): FastMode.FastOverride? {
        val tier = config.serviceTier ?: return null
        val inWindow = when (tier) {
            in FastMode.STATIC_TIERS -> true
            in FastMode.BOUNDED_MODES -> isWindowOpen()
            else -> false
        }
        if (!inWindow) return null
        val resolved = FastMode.resolveFastModeOverrides(
            modelId = model,
            provider = provider,
            baseUrl = baseUrl,
            tier = if (tier == "ultrafast") "ultrafast" else null
        ) ?: return null
        if (resolved.speed != null && model != null && model in unavailableModels) {
            return null
        }
        return resolved
    }

    /**
     * Is model par `speed` bhejna band karo (session bhar). False
     * mila toh model pehle se marked tha — caller ek model par ek se
     * zyada baar retry na kare (asal `mark_fast_mode_unavailable`).
     */
    fun markModelUnavailable(model: String?): Boolean {
        if (model.isNullOrEmpty()) return false
        if (model in unavailableModels) return false
        unavailableModels.add(model)
        return true
    }

    /** Test/jaanch ke liye — model unavailable marked hai ya nahi. */
    fun isModelUnavailable(model: String): Boolean = model in unavailableModels
}
