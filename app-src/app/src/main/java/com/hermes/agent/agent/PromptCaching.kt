package com.hermes.agent.agent

import com.hermes.agent.providers.CacheControlDto
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.MessageContentPartDto
import com.hermes.agent.providers.ToolDefinitionDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * Prompt caching ki bareeki — PARITY_LIST §1.
 *
 * Asal roop: `agent/prompt_caching.py` (cache-control nishan + plan +
 * strip + TTL) + `agent/prompt_cache_boundary.py` (stable-prefix
 * registry) + `agent/prompt_cache_scope.py` (rotation-stable cache
 * scope + `prompt_cache_key`) + `agent/agent_runtime_helpers.py` ka
 * `anthropic_prompt_cache_policy` + `agent/transports/
 * chat_completions.py` / `codex.py` ka `prompt_cache_key` hissa.
 *
 * Asal invariant (repo AGENTS.md — sabse upar): **per-conversation
 * prompt caching sacred hai** — system prompt baat ke dauraan
 * byte-stable rehta hai; context ka ekmatra badlav compression hai.
 * Isiliye yeh planner **request-local** hai: stored transcript
 * (DB + working list) kabhi decorate nahi hota — har model call se
 * pehle taaza plan banta hai, aur failover par strip + dobara plan.
 *
 * Default layout (asal docstring): 4 cache_control breakpoints —
 * static system prefix, poora system prompt, aur aakhri 2 non-system
 * messages (static prefix na ho toh: ek system breakpoint + aakhri
 * 3 messages). Saare nishan ek hi TTL share karte hain (5m ya 1h).
 *
 * Android badlav:
 * - Do transports hain: chat_completions aur anthropic_messages
 *   (§1 Anthropic-native client). `native_anthropic` ab asal route
 *   par nirbhar hai — HermesAgent policy ko `resolved.apiMode`
 *   deta hai, aur native route par plan ke markers inner content
 *   blocks par lagte hain, jinhe `AnthropicClient` ka converter
 *   hu-ba-hu wire par le jata hai. Direct tool-cache layout
 *   (`directNativeToolCache`) abhi bhi band hai — asal transport
 *   bhi aam rasta (markers wala) hi istemal karta hai.
 * - Scope: app me compression session id nahi badalti (in-place),
 *   gateway_session_key nahi hai (koi messaging platform nahi), fork
 *   nahi hote — isliye scope = session id (cron-normalized). Declared
 *   `gwk_` scope / lineage root ke liye param hain (§9 aane par).
 * - Config: `PromptCacheConfig` (enabled + ttl) — UI §4 config
 *   system ke saath aayega; tab tak default: caching ON, ttl "5m"
 *   (asal default). Koi provider/model default nahi — policy sirf
 *   route (provider/base_url/model) dekh kar faisla karti hai.
 */

data class PromptCacheConfig(
    /** Operator disable — asal `_cache_disabled`. */
    val enabled: Boolean = true,
    /** "5m" / "1h" / "auto" — asal `prompt_caching.cache_ttl`. */
    val ttl: String = "5m"
)

/** Ek request ke liye plan kiye hue messages + tools (dono copies). */
data class PromptCachePlan(
    val messages: List<ChatMessageDto>,
    val tools: List<ToolDefinitionDto>
)

object PromptCaching {
    // -- TTL ---------------------------------------------------------

    /** `prompt_caching.cache_ttl: auto` ka maan (asal `AUTO_CACHE_TTL`). */
    const val AUTO_CACHE_TTL = "auto"

    /** Machine-paced sources — `auto` in par hamesha 5m deta hai. */
    val MACHINE_PACED_SOURCES = setOf(
        "subagent", "cron", "oneshot", "webhook", "kanban", "api", "tool", "batch"
    )

    /** Alibaba-family providers (Qwen routes): 5m context cache, 1h tier rejected. */
    val ALIBABA_FAMILY_PROVIDERS = setOf("opencode", "opencode-go", "opencode-zen", "alibaba")

    /** 1h-tier ALLOW-list: sirf wahi routes jin par 1h naapa gaya hai. */
    val MEASURED_1H_PROVIDERS = setOf("opencode-go")

    /** MEASURED_1H_PROVIDERS par bhi 1h tier ignore karne wale models. */
    val NO_1H_TIER_MODELS = setOf("minimax-m2.5")

    /** Kimi / Moonshot family model-naam prefixes (asal `anthropic_endpoints.py`). */
    val KIMI_FAMILY_MODEL_PREFIXES = listOf(
        "kimi-", "kimi_", "moonshot-", "moonshot_", "k1.", "k1-",
        "k2.", "k2-", "k25", "k2.5", "k3.", "k3-"
    )

    /** Bare release slugs (exact-match — prefix se galat match nahi). */
    val KIMI_FAMILY_EXACT_SLUGS = setOf("k3")

    /** Aggregator slugs jo xAI Grok ke aage hain (OpenRouter aur dost). */
    val GROK_AGGREGATOR_MODEL_PREFIXES = listOf("x-ai/grok-", "xai/grok-")

    /** Fork scope ka separator — double colon (asal `FORK_SCOPE_SEPARATOR`). */
    const val FORK_SCOPE_SEPARATOR = "::"

    /** Declared scope ka prefix — `gwk_<sha256[:24]>`. */
    const val DECLARED_SCOPE_PREFIX = "gwk_"

    private val CRON_SESSION_ID_REGEX = Regex("^(cron_.+)_\\d{8}_\\d{6}$")

    /** Canonical JSON — Python `json.dumps(sort_keys=True,
     * ensure_ascii=False, separators=(",", ":"))` jaisa. 1.8.1 me
     * `sortKeys` option hai hi nahi, isliye keys haath se sort hoti
     * hain (neeche `sortJsonKeys`). */
    private val canonicalJson = Json {
        explicitNulls = false
        encodeDefaults = true
    }

    /** JsonElement ki keys recursive sort karo (object keys sorted,
     * array order waisa ka waisa) — Python sort_keys jaisa. */
    private fun sortJsonKeys(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> buildJsonObject {
            for ((k, v) in element.entries.sortedBy { it.key }) put(k, sortJsonKeys(v))
        }
        is JsonArray -> JsonArray(element.map { sortJsonKeys(it) })
        else -> element
    }

    /** Canonical JSON string — sorted keys, compact separators. */
    private fun canonicalEncode(element: JsonElement): String =
        canonicalJson.encodeToString(JsonElement.serializer(), sortJsonKeys(element))

    private fun cacheControlToJsonElement(c: CacheControlDto): JsonObject = buildJsonObject {
        put("type", c.type)
        c.ttl?.let { put("ttl", it) }
    }

    private fun partToJsonElement(p: MessageContentPartDto): JsonObject = buildJsonObject {
        put("type", p.type)
        p.text?.let { put("text", it) }
        p.cacheControl?.let { put("cache_control", cacheControlToJsonElement(it)) }
    }

    private fun toolToJsonElement(t: ToolDefinitionDto): JsonObject = buildJsonObject {
        put("type", t.type)
        put("function", buildJsonObject {
            put("name", t.function.name)
            t.function.description?.let { put("description", it) }
            t.function.parameters?.let { put("parameters", it) }
        })
        t.cacheControl?.let { put("cache_control", cacheControlToJsonElement(it)) }
    }

    // -- Marker + TTL ------------------------------------------------

    /** Diye gaye TTL ke liye cache_control marker dict. */
    fun buildMarker(ttl: String): CacheControlDto =
        if (ttl == "1h") CacheControlDto(type = "ephemeral", ttl = "1h")
        else CacheControlDto(type = "ephemeral")

    /** Bare model id — aggregator prefix (`vendor/model`) hata kar. */
    fun flatModel(model: String): String =
        model.trim().substringAfterLast("/").lowercase()

    /** True jab model Qwen-family ka naam ho. */
    fun isQwenModel(model: String): Boolean = "qwen" in model.lowercase()

    /**
     * `auto` TTL ka source ke hisaab se hal: machine-paced sources
     * par 5m (1h ka retention kabhi milta hi nahi — har kuch second
     * me call), insaan ke type karne wale sources par 1h.
     */
    fun autoCacheTtlForSource(source: String?): String =
        if ((source ?: "").trim().lowercase() in MACHINE_PACED_SOURCES) "5m" else "1h"

    /**
     * Maanga gaya TTL destination route ke hisaab se clamp karo
     * (`None` → "5m"). Qwen/Alibaba routes 1h gira kar 5m karte hain
     * — MEASURED_1H_PROVIDERS minus NO_1H_TIER_MODELS ko chhod kar;
     * yeh jaanch generic Qwen clamp se PEHLE chalti hai.
     */
    fun effectiveCacheTtl(ttl: String?, model: String = "", provider: String = ""): String {
        if (ttl != "1h") return ttl ?: "5m"
        val providerLower = provider.lowercase()
        if (providerLower in MEASURED_1H_PROVIDERS) {
            return if (flatModel(model) in NO_1H_TIER_MODELS) "5m" else "1h"
        }
        return if (isQwenModel(model) || providerLower in ALIBABA_FAMILY_PROVIDERS) "5m" else "1h"
    }

    // -- Host helpers (asal `utils.base_url_hostname` /
    // `base_url_host_matches`) ----------------------------------------

    /** Base URL ka lowercased hostname, ya "" (bare host bhi chalta hai). */
    fun baseUrlHostname(baseUrl: String): String {
        val raw = baseUrl.trim()
        if (raw.isEmpty()) return ""
        val withScheme = if ("://" in raw) raw else "//$raw"
        return try {
            (java.net.URI(withScheme).host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }

    /** True jab base URL ka hostname `domain` ho ya uska subdomain. */
    fun baseUrlHostMatches(baseUrl: String, domain: String): Boolean {
        val hostname = baseUrlHostname(baseUrl)
        val d = domain.trim().lowercase().trimEnd('.')
        return hostname.isNotEmpty() && d.isNotEmpty() &&
            (hostname == d || hostname.endsWith(".$d"))
    }

    /** True jab `value` me `litellm` poora delimited token ho. */
    fun hasLitellmToken(value: String, delimiters: String): Boolean {
        if (value.isEmpty()) return false
        val translated = value.map { c -> if (c in delimiters) ' ' else c }.joinToString("")
        return translated.split(Regex("\\s+")).any { it == "litellm" }
    }

    /** True jab route LiteLLM proxy ho (provider id ya host me token). */
    fun isLitellmRoute(providerLower: String, baseUrl: String): Boolean =
        hasLitellmToken(providerLower, ":-_/") ||
            hasLitellmToken(baseUrlHostname(baseUrl), ".-")

    /** True jab model Kimi/Moonshot family ka ho. */
    fun isKimiFamilyModel(model: String?): Boolean {
        if (model == null) return false
        val m = model.trim().lowercase().substringAfterLast("/")
        return m.isNotEmpty() &&
            (m in KIMI_FAMILY_EXACT_SLUGS ||
                KIMI_FAMILY_MODEL_PREFIXES.any { m.startsWith(it) })
    }

    /** MiniMax M3 — server-side automatic prefix caching; explicit markers dead weight. */
    fun modelNameSuggestsMinimaxM3(model: String): Boolean =
        "minimax-m3" in model.lowercase()

    /**
     * Custom-provider capability lookup chalane layak route? App me
     * capability store abhi nahi hai (§4 config ke saath aayega) —
     * isliye sirf `custom` / `custom:<route>` ko custom maano; lookup
     * (null) phir fall-through karta hai.
     */
    fun routeMayBeCustom(provider: String, baseUrl: String): Boolean {
        val p = provider.trim().lowercase()
        return p == "custom" || p.startsWith("custom:")
    }

    /**
     * MoA virtual provider: asal policy preset ke REAL aggregator slot
     * se resolve karti hai. App me MoA preset config abhi nahi hai
     * (§1 MoA hissa aane par yeh aggregator se resolve hoga) —
     * tab tak (false, false).
     */
    fun moaAggregatorCachePolicy(): Pair<Boolean, Boolean> = Pair(false, false)

    /**
     * Anthropic prompt caching lagani hai ya nahi — `(should_cache,
     * use_native_layout)` lautata hai. Native layout markers ko inner
     * content blocks par lagata hai (Anthropic wire), warna message
     * envelope par (OpenRouter / OpenAI-wire proxies; Qwen/Alibaba bhi).
     * Branch ORDER load-bearing hai (asal jaisa).
     *
     * @param customPromptCaching configured route ki per-model
     * `prompt_caching` capability (explicit false bhi) — null = koi
     * declaration nahi (app me abhi hamesha null).
     */
    fun anthropicPromptCachePolicy(
        provider: String?,
        baseUrl: String?,
        apiMode: String?,
        model: String?,
        cacheDisabled: Boolean,
        customPromptCaching: Boolean? = null
    ): Pair<Boolean, Boolean> {
        if (cacheDisabled) return Pair(false, false)
        val effProvider = provider ?: ""
        val effBaseUrl = baseUrl ?: ""
        val effApiMode = apiMode ?: ""
        val effModel = model ?: ""
        if (effProvider.trim().lowercase() == "moa") return moaAggregatorCachePolicy()
        val modelLower = effModel.lowercase()
        val providerLower = effProvider.lowercase()
        val isClaude = "claude" in modelLower
        // Kimi/Moonshot via OpenRouter — Claude jaisa envelope cache_control.
        val isKimi = isKimiFamilyModel(effModel) || "moonshot" in modelLower
        val isOpenRouter = baseUrlHostMatches(effBaseUrl, "openrouter.ai")
        // Nous Portal OpenRouter ke barabar hai (cache layout ke liye).
        val isNousPortal = baseUrlHostMatches(effBaseUrl, "nousresearch.com")
        val isAnthropicWire = effApiMode == "anthropic_messages"
        val isNativeAnthropic = isAnthropicWire &&
            (effProvider == "anthropic" || baseUrlHostname(effBaseUrl) == "api.anthropic.com")
        // Configured route ki per-model capability — sirf in do
        // transports ke liye, Responses/Bedrock ke liye nahi.
        val supportsCacheMarkers = effApiMode in setOf("anthropic_messages", "chat_completions")
        val litellmOpenaiWire = effApiMode == "chat_completions" && isClaude &&
            isLitellmRoute(providerLower, effBaseUrl)
        if (supportsCacheMarkers &&
            (isAnthropicWire || litellmOpenaiWire || routeMayBeCustom(effProvider, effBaseUrl))
        ) {
            if (customPromptCaching != null) {
                // Layout transport ke hisaab se: native Messages →
                // inner blocks; OpenAI wire → envelope.
                return Pair(customPromptCaching, customPromptCaching && isAnthropicWire)
            }
        }
        // MiniMax-M3 server-side automatic prefix caching istemal karta
        // hai; explicit markers dead weight hain. Native-Anthropic
        // return se PEHLE jaancho (provider="anthropic" MiniMax proxy
        // bhi ho sakta hai).
        val isMinimaxRoute = providerLower in setOf("minimax", "minimax-cn") ||
            baseUrlHostMatches(effBaseUrl, "api.minimax.io") ||
            baseUrlHostMatches(effBaseUrl, "api.minimaxi.com")
        if (isAnthropicWire && isMinimaxRoute) {
            if (modelNameSuggestsMinimaxM3(effModel)) return Pair(false, false)
        }
        if (isNativeAnthropic) return Pair(true, true)
        // Envelope layout sirf OpenAI-wire par; Portal Claude native
        // Messages par is shakha se nahi guzarta.
        if ((isOpenRouter || isNousPortal) && (isClaude || isKimi) && !isAnthropicWire) {
            return Pair(true, false)
        }
        // Nous Portal Qwen bhi envelope rasta leta hai.
        if (isNousPortal && "qwen" in modelLower) return Pair(true, false)
        if (isAnthropicWire && isClaude) return Pair(true, true)
        // LiteLLM Claude ko OpenAI wire par cache_control deta hai —
        // Claude-only (strict relays dusre models par block format 400 karte hain).
        if (litellmOpenaiWire) return Pair(true, false)
        // MiniMax ke apne models (M2.x) apne Anthropic-compatible
        // endpoint par cache_control support karte hain (M3 upar bahar).
        if (isAnthropicWire && isMinimaxRoute) return Pair(true, true)
        // Qwen/Alibaba OpenCode aur DashScope par envelope cache_control
        // lete hain (OpenAI wire). DeepSeek OpenCode bahar hai: uska
        // relay block-array content par 400 karta hai.
        if (providerLower in ALIBABA_FAMILY_PROVIDERS && isQwenModel(modelLower)) {
            return Pair(true, false)
        }
        return Pair(false, false)
    }

    /**
     * Envelope-layout route part-level markers ko role:tool par
     * maanta hai ya nahi. OpenRouter/Nous Portal part-level
     * `cache_control` ko `tool_result` block par le jate hain;
     * LiteLLM-style proxies parts ko verbatim copy karte hain, toh
     * woh `tool_result.content[0]` par gir kar non-retryable 400
     * karta hai — waha role:tool par koi part marker nahi, aur budget
     * dobara banta hai.
     */
    fun envelopeToolPartCacheMarkersSupported(provider: String?, baseUrl: String?): Boolean =
        !isLitellmRoute((provider ?: "").trim().lowercase(), baseUrl ?: "")

    // -- Marker lagana -------------------------------------------------

    private fun textPart(text: String, cacheMarker: CacheControlDto? = null) =
        MessageContentPartDto(type = "text", text = text, cacheControl = cacheMarker)

    /**
     * Ek message par cache_control lagao — saare format variations
     * sambhal kar. Naya message lautata hai (copy-on-write — stored
     * transcript kabhi nahi badalta).
     */
    fun applyCacheMarker(
        msg: ChatMessageDto,
        cacheMarker: CacheControlDto,
        nativeAnthropic: Boolean = false,
        toolPartMarkers: Boolean = true
    ): ChatMessageDto {
        val role = msg.role
        val content = msg.content
        val parts = msg.contentParts
        if (role == "tool" && !nativeAnthropic && !toolPartMarkers) {
            // LiteLLM-style envelope: part marker → tool_result.content[0] → 400.
            return msg
        }
        if ((role == "tool" && nativeAnthropic) ||
            (content == null && parts == null) || content == ""
        ) {
            // Native role:tool: top-level marker (adapter use tool_result
            // ke andar le jata hai). Khaali content: koi part marker nahi
            // utha sakta, aur OpenRouter role:tool par top-level marker
            // reject karta hai (silent hang) — envelope par skip karo.
            if (!(role in setOf("tool", "assistant") && !nativeAnthropic)) {
                return msg.copy(cacheControl = cacheMarker)
            }
            return msg
        }
        if (content != null) {
            // Builder-declared boundary: scaffold par breakpoint, volatile
            // tail bina nishan ke. Request-local hi — stored message string rehta hai.
            val scaffold = scaffoldParts(msg, cacheMarker)
            if (scaffold != null) return msg.copy(content = null, contentParts = scaffold)
            return msg.copy(content = null, contentParts = listOf(textPart(content, cacheMarker)))
        }
        if (parts != null && parts.isNotEmpty()) {
            val newParts = parts.toMutableList()
            val last = newParts[newParts.lastIndex]
            newParts[newParts.lastIndex] = last.copy(cacheControl = cacheMarker)
            return msg.copy(contentParts = newParts)
        }
        return msg
    }

    /**
     * String user message ke `[scaffold, tail]` parts — registered
     * scaffold ho toh marker (agar diya ho) scaffold par; tail kabhi
     * blank nahi hota (`findStablePrefix` ki shart).
     */
    fun scaffoldParts(
        msg: ChatMessageDto,
        cacheMarker: CacheControlDto? = null
    ): List<MessageContentPartDto>? {
        val content = msg.content ?: return null
        if (msg.role != "user") return null
        val prefix = StablePrefixRegistry.find(content) ?: return null
        return listOf(
            textPart(prefix, cacheMarker),
            textPart(content.substring(prefix.length))
        )
    }

    /**
     * Har registered scaffold message ko [scaffold, tail] parts me
     * bhejo — marked ho ya na ho. Provider cache content par key karta
     * hai, aur do text parts ek string se alag content hain: jis skill
     * message par kabhi breakpoint tha, marker window aage badhne ke
     * baad bhi wahi parts rehne chahiye, warna agla request poora
     * scaffold dobara likhta hai.
     */
    fun splitUnmarkedScaffolds(messages: List<ChatMessageDto>): List<ChatMessageDto> {
        return messages.map { msg ->
            val parts = scaffoldParts(msg)
            if (parts != null) msg.copy(content = null, contentParts = parts) else msg
        }
    }

    /**
     * True jab is message par laga marker provider asal me maane.
     * Native Anthropic har message manta hai; envelope layout sirf
     * content parts ke andar wale markers manta hai (khaali content
     * breakpoint bekaar karta hai) aur `tool_part_markers=False`
     * role:tool ko bhi bahar karta hai (400). `applyCacheMarker`
     * (aakhri part par nishan) se agree karna chahiye.
     */
    fun canCarryMarker(
        msg: ChatMessageDto,
        nativeAnthropic: Boolean,
        toolPartMarkers: Boolean = true
    ): Boolean {
        if (nativeAnthropic) return true
        if (msg.role == "tool" && !toolPartMarkers) return false
        val parts = msg.contentParts
        if (parts != null) return parts.isNotEmpty()
        val content = msg.content
        return content != null && content != ""
    }

    /**
     * Static system prefix (aur optional poora prompt) par nishan
     * lagao — kitne markers lage, woh lautao. Stored system prompt ek
     * string rehta hai, split sirf request me hota hai.
     * `markSuffix=false` tool-cache-plan layout hai (suffix ka budget
     * tools array par kharch hota hai); `fallbackToWhole=false` par
     * split na ho toh kuch nahi lagta. Prompt HI prefix ho toh poora
     * message ek block hai — kabhi khaali text block nahi (400).
     */
    fun applySystemCacheMarkers(
        message: ChatMessageDto,
        cacheMarker: CacheControlDto,
        staticSystemPrefix: String?,
        nativeAnthropic: Boolean,
        markSuffix: Boolean = true,
        fallbackToWhole: Boolean = true
    ): Pair<ChatMessageDto, Int> {
        val content = message.content
        if (staticSystemPrefix != null && staticSystemPrefix.isNotEmpty() &&
            content != null && content.startsWith(staticSystemPrefix)
        ) {
            val suffix = content.substring(staticSystemPrefix.length)
            if (suffix.isNotBlank()) {
                val parts = listOf(
                    textPart(staticSystemPrefix, cacheMarker),
                    textPart(suffix, if (markSuffix) cacheMarker else null)
                )
                return Pair(
                    message.copy(content = null, contentParts = parts),
                    if (markSuffix) 2 else 1
                )
            }
            // Suffix blank: poore message par ek nishan (neeche).
        } else if (!fallbackToWhole) {
            return Pair(message, 0)
        }
        return Pair(applyCacheMarker(message, cacheMarker, nativeAnthropic = nativeAnthropic), 1)
    }

    private fun hasPartMarker(parts: List<MessageContentPartDto>?): Boolean =
        parts != null && parts.any { it.cacheControl != null }

    /**
     * `cache_control` markers hatao aur decoration wale list shapes ko
     * wapas string karo. Failover ke baad dobara decorate karne se
     * pehle chalta hai. String me flatten sirf wahi shapes karte hain
     * jo `applyAnthropicCacheControl` string content se banata hai
     * (single text part, two-part system split, two-part skill split)
     * — taaki `""`-join byte-exact rahe. Marker hatana part dicts par
     * copy-on-write hai: parts caller ki lists se alias ho sakte hain,
     * strip stored transcript kabhi nahi badalta.
     */
    fun stripAnthropicCacheControl(apiMessages: List<ChatMessageDto>): List<ChatMessageDto> {
        return apiMessages.map { msg ->
            val m = if (msg.cacheControl != null) msg.copy(cacheControl = null) else msg
            val parts = m.contentParts ?: return@map m
            // Skill split hi user message ke PEHLE part par nishan
            // lagata hai, isliye marked shape use pehchan leta hai —
            // registry se entry evict hone ke baad bhi.
            val userPair = m.role == "user" && parts.size == 2
            val firstPartMarked = userPair &&
                parts[0].cacheControl != null && parts[1].cacheControl == null
            val stripped = if (hasPartMarker(parts)) {
                parts.map { if (it.cacheControl != null) it.copy(cacheControl = null) else it }
            } else {
                parts
            }
            val plainTextParts = stripped.all { it.type == "text" && it.text != null }
            if (!plainTextParts) return@map m.copy(contentParts = stripped)
            val joined = stripped.joinToString("") { it.text ?: "" }
            // Bina-nishan split (marker window ke bahar) ko asli two-part
            // user message se sirf registry bata sakti hai.
            val skillSplit = firstPartMarked ||
                (userPair && StablePrefixRegistry.find(joined) == stripped[0].text)
            if (stripped.size == 1 ||
                (m.role == "system" && stripped.size == 2) || skillSplit
            ) {
                m.copy(content = joined, contentParts = null)
            } else {
                m.copy(contentParts = stripped)
            }
        }
    }

    /** Pehle ki decoration dobara plan karne se pehle hatao (per-message copy). */
    fun stripPriorDecoration(messages: List<ChatMessageDto>): List<ChatMessageDto> {
        return messages.map { msg ->
            if (msg.cacheControl != null || msg.contentParts != null) {
                stripAnthropicCacheControl(listOf(msg))[0]
            } else {
                msg
            }
        }
    }

    /** Tools ki copies bina request-local Anthropic cache markers ke. */
    fun stripAnthropicToolCacheControl(tools: List<ToolDefinitionDto>?): List<ToolDefinitionDto> {
        return (tools ?: emptyList()).map { if (it.cacheControl != null) it.copy(cacheControl = null) else it }
    }

    /** Request-local plan me wire par dikhte cache markers gino. */
    fun countCacheMarkers(
        messages: List<ChatMessageDto>,
        tools: List<ToolDefinitionDto>
    ): Int {
        var count = 0
        for (m in messages) {
            if (m.cacheControl != null) count++
            m.contentParts?.forEach { if (it.cacheControl != null) count++ }
        }
        for (t in tools) if (t.cacheControl != null) count++
        return count
    }

    /**
     * Poore hue tool runs aur aam turns ke legal ends chuno (sirf
     * tool-cache-plan layout ke liye — native Anthropic).
     */
    fun completedTransactionEndpointIndexes(
        messages: List<ChatMessageDto>,
        nativeAnthropic: Boolean
    ): List<Int> {
        fun toolRunEnd(start: Int): Int {
            var end = start
            while (end < messages.size && messages[end].role == "tool") end++
            return end
        }
        val endpoints = mutableListOf<Int>()
        var index = 0
        while (index < messages.size) {
            val message = messages[index]
            if (message.role == "system") {
                index++
                continue
            }
            val role = message.role
            if (role == "assistant" && !message.toolCalls.isNullOrEmpty()) {
                val resultEnd = toolRunEnd(index + 1)
                if (resultEnd > index + 1 &&
                    canCarryMarker(messages[resultEnd - 1], nativeAnthropic)
                ) {
                    endpoints.add(resultEnd - 1)
                }
                index = resultEnd
                continue
            }
            if (role == "tool") {
                index = toolRunEnd(index)
                continue
            }
            val contentEmpty = (message.content == null && message.contentParts == null) ||
                message.content == ""
            val openTurn = (role == "user" && index + 1 < messages.size) ||
                (role == "assistant" && contentEmpty)
            if (!openTurn && canCarryMarker(message, nativeAnthropic)) {
                endpoints.add(index)
            }
            index++
        }
        return endpoints
    }

    /**
     * Ek resolved request destination ke liye copy-on-write cache
     * sections banao (`tool_part_markers=false` LiteLLM-style routes
     * par role:tool parts se markers hatata hai).
     */
    fun buildPromptCachePlan(
        apiMessages: List<ChatMessageDto>,
        tools: List<ToolDefinitionDto>?,
        cacheTtl: String = "5m",
        nativeAnthropic: Boolean = false,
        staticSystemPrefix: String? = null,
        directNativeToolCache: Boolean = false,
        toolPartMarkers: Boolean = true
    ): PromptCachePlan {
        val plannedTools = stripAnthropicToolCacheControl(tools)
        if (!directNativeToolCache || plannedTools.isEmpty()) {
            // applyAnthropicCacheControl pehle ki decoration khud hata leta hai.
            val plannedMessages = applyAnthropicCacheControl(
                apiMessages.toList(),
                cacheTtl = cacheTtl,
                nativeAnthropic = nativeAnthropic,
                staticSystemPrefix = staticSystemPrefix,
                toolPartMarkers = toolPartMarkers
            )
            return PromptCachePlan(messages = plannedMessages, tools = plannedTools)
        }
        var messages = stripPriorDecoration(apiMessages.toList())
        val marker = buildMarker(cacheTtl)
        if (messages.isNotEmpty() && messages[0].role == "system") {
            // Tool-cache layout: system side par sirf static prefix par
            // nishan; volatile suffix ka budget tools array par hai.
            val (m0, _) = applySystemCacheMarkers(
                messages[0], marker, staticSystemPrefix,
                nativeAnthropic = true, markSuffix = false, fallbackToWhole = false
            )
            messages = messages.toMutableList().also { it[0] = m0 }
        }
        val toolsWithMarker = plannedTools.toMutableList().also {
            it[it.lastIndex] = it.last().copy(cacheControl = marker)
        }
        for (endpoint in completedTransactionEndpointIndexes(messages, nativeAnthropic = true).takeLast(2)) {
            messages = messages.toMutableList().also {
                it[endpoint] = applyCacheMarker(messages[endpoint], marker, nativeAnthropic = true)
            }
        }
        messages = splitUnmarkedScaffolds(messages)
        return PromptCachePlan(messages = messages, tools = toolsWithMarker)
    }

    /**
     * API messages par Anthropic cache-control markers lagao.
     *
     * Matching `staticSystemPrefix` ho toh prefix aur poora system
     * prompt — dono par nishan, baaki do aakhri cacheable non-system
     * messages par; warna legacy system-and-3 layout. Idempotent:
     * pehle ki decoration per-message copy se hatayi jati hai, isliye
     * dobara call (ya pehle se planned messages) kabhi 4 se zyada
     * markers nahi jod sakta. Badle hue messages ki deep copies wali
     * shallow list copy lautata hai.
     */
    fun applyAnthropicCacheControl(
        apiMessages: List<ChatMessageDto>,
        cacheTtl: String = "5m",
        nativeAnthropic: Boolean = false,
        staticSystemPrefix: String? = null,
        toolPartMarkers: Boolean = true
    ): List<ChatMessageDto> {
        if (apiMessages.isEmpty()) return apiMessages
        var messages = stripPriorDecoration(apiMessages.toList())
        val marker = buildMarker(cacheTtl)
        var breakpointsUsed = 0
        if (messages[0].role == "system") {
            val (m0, used) = applySystemCacheMarkers(
                messages[0], marker, staticSystemPrefix,
                nativeAnthropic = nativeAnthropic
            )
            messages = messages.toMutableList().also { it[0] = m0 }
            breakpointsUsed = used
        }
        val nonSys = messages.indices.filter { i ->
            messages[i].role != "system" &&
                canCarryMarker(messages[i], nativeAnthropic = nativeAnthropic, toolPartMarkers = toolPartMarkers)
        }
        val budget = maxOf(0, 4 - breakpointsUsed)
        for (idx in nonSys.takeLast(budget)) {
            messages = messages.toMutableList().also {
                it[idx] = applyCacheMarker(
                    messages[idx], marker,
                    nativeAnthropic = nativeAnthropic, toolPartMarkers = toolPartMarkers
                )
            }
        }
        messages = splitUnmarkedScaffolds(messages)
        return messages
    }

    // -- Stable-prefix registry (asal `prompt_cache_boundary.py`) ---

    /**
     * Builder-declared stable prefixes — skill/webhook/cron builders
     * ek bada static scaffold + chhota volatile tail ek user-message
     * string me jodte hain. Sirf builder janta hai tail kaha se shuru
     * hota hai, isliye woh stable prefix yaha register karta hai aur
     * cache planner breakpoint us boundary par lagata hai. Request ke
     * waqt marker strings dobara parse karna jaan-boojh kar nahi kiya
     * jata: markers skill bodies ke andar bhi ho sakte hain, aur koi
     * delimiter heuristic phir cached prefix chhota kar deta ya
     * volatile bytes nigal leta. Process-local hi hai: miss hone par
     * poore-message wali policy lagti hai.
     */
    object StablePrefixRegistry {
        private const val MAX_ENTRIES = 32
        private const val MAX_CHARS = 4 * 1024 * 1024
        private val lock = Any()

        /** Access-order LRU — get/put (existing key) slot taaza karta hai. */
        private val prefixes = LinkedHashMap<String, Unit>(32, 0.75f, true)

        /** Abhi bana message ka stable scaffold record karo. */
        fun register(prefix: String) {
            if (prefix.isEmpty()) return
            synchronized(lock) {
                prefixes[prefix] = Unit
                while (prefixes.size > MAX_ENTRIES) {
                    prefixes.keys.firstOrNull()?.let { prefixes.remove(it) }
                }
                while (prefixes.size > 1 &&
                    prefixes.keys.sumOf { it.length } > MAX_CHARS
                ) {
                    prefixes.keys.firstOrNull()?.let { prefixes.remove(it) }
                }
            }
        }

        /**
         * `content` ka sabse lamba registered *proper* prefix, jiska
         * tail non-whitespace ho (split kabhi khaali text block na de —
         * Anthropic use HTTP 400 karta hai). Hit hone par entry ka LRU
         * slot taaza hota hai — har minute chalne wala cron scaffold
         * ek-off skill calls ki bheed se evict nahi hota.
         */
        fun find(content: String): String? {
            synchronized(lock) {
                var best: String? = null
                for (prefix in prefixes.keys) {
                    if (content.startsWith(prefix) &&
                        content.substring(prefix.length).isNotBlank() &&
                        (best == null || prefix.length > best.length)
                    ) {
                        best = prefix
                    }
                }
                if (best != null) prefixes[best]
                return best
            }
        }

        /** Test/maintenance ke liye registry khaali karo. */
        fun reset() {
            synchronized(lock) { prefixes.clear() }
        }
    }

    // -- Scope + prompt_cache_key -------------------------------------

    /**
     * Physical session_id ko stable logical cache scope me badlo.
     * Cron session ids (`cron_<job>_YYYYMMDD_HHMMSS`) apne job wale
     * hisse par normalize hote hain — ek hi job ki dobara fires ek
     * hi bucket share karti hain.
     */
    fun cacheScopeFromSessionId(sessionId: String?): String {
        val sid = sessionId ?: ""
        return CRON_SESSION_ID_REGEX.matchEntire(sid)?.groupValues?.getOrNull(1) ?: sid
    }

    /** True jab scope fork-derived ho (`<scope>::<tag>`). */
    fun isForkCacheScope(scope: Any?): Boolean =
        scope is String && FORK_SCOPE_SEPARATOR in scope

    /**
     * True jab cache key ek conversation ke liye ONE server-side slot
     * chune. xAI (provider `xai`/`xai-oauth`, `api.x.ai`, ya OpenRouter
     * se Grok `x-ai/grok-*`) apna prompt cache `x-grok-conv-id` /
     * `prompt_cache_key` se chune gaye server par pin karta hai: ek
     * key ke neeche do alag request streams ek dusre ko evict karte
     * hain. Anthropic, DeepSeek aur Gemini ke cache content-addressed
     * hain aur OpenAI ka `prompt_cache_key` sirf prefix match par
     * route karta hai — waha shared scope jeet hi rehta hai.
     */
    fun isSlotKeyedCacheRoute(provider: Any?, model: Any?, baseUrl: Any? = ""): Boolean {
        if ((provider?.toString() ?: "").trim().lowercase() in setOf("xai", "xai-oauth")) return true
        if (baseUrlHostname(baseUrl?.toString() ?: "") == "api.x.ai") return true
        val m = (model?.toString() ?: "").trim().lowercase()
        return GROK_AGGREGATOR_MODEL_PREFIXES.any { m.startsWith(it) }
    }

    private fun applyForkTag(
        scope: String,
        forkTag: String?,
        compressionCount: Int,
        provider: String,
        model: String,
        baseUrl: String
    ): String {
        if (scope.isEmpty() || forkTag.isNullOrEmpty()) return scope
        // Fork ka apna compaction commit hone se pehle woh parent ka
        // prefix badhata hai (warm read); uske baad rewritten stream
        // parent ka xAI slot evict kar dega — isliye tag tabhi lagta hai.
        if (compressionCount < 1) return scope
        if (!isSlotKeyedCacheRoute(provider, model, baseUrl)) return scope
        return "$scope$FORK_SCOPE_SEPARATOR$forkTag"
    }

    /**
     * Host-declared logical conversation scope (`gwk_<sha256[:24]>`) —
     * (source, gateway_session_key, generation) ka hash. App me
     * gateway key kabhi nahi hoti (koi messaging platform nahi) —
     * §9 messaging aane par `resolvePromptCacheScope` ko
     * `declaredScope` ke roop me milega.
     */
    fun declaredConversationScope(source: String, gatewaySessionKey: String, generation: String): String {
        val carrier = "$source|$gatewaySessionKey|$generation"
        return DECLARED_SCOPE_PREFIX + sha256Hex(carrier).substring(0, 24)
    }

    /**
     * Rotation-stable cache-scope id: declared scope (gateway key —
     * app me kabhi nahi, §9 messaging aane par), warna compression
     * lineage root (app me compression in-place hai — root = session
     * id), warna physical id. Fork tag slot-keyed routes par lagta hai.
     */
    fun resolvePromptCacheScope(
        sessionId: String,
        declaredScope: String? = null,
        lineageRoot: String? = null,
        forkTag: String? = null,
        compressionCount: Int = 0,
        provider: String = "",
        model: String = "",
        baseUrl: String = ""
    ): String {
        if (sessionId.isEmpty()) return ""
        val scope = when {
            declaredScope != null && declaredScope.startsWith(DECLARED_SCOPE_PREFIX) -> declaredScope
            lineageRoot != null -> lineageRoot
            else -> sessionId
        }
        return applyForkTag(scope, forkTag, compressionCount, provider, model, baseUrl)
    }

    /** Static leading system/developer prefix — cache routing ke liye (baad ke messages conversation state hain). */
    fun staticPromptInstructions(messages: List<ChatMessageDto>): String {
        val first = messages.firstOrNull() ?: return ""
        if (first.role !in setOf("system", "developer")) return ""
        val content = first.content
        if (content != null) return content
        val parts = first.contentParts ?: return ""
        return canonicalEncode(JsonArray(parts.map { partToJsonElement(it) }))
    }

    /**
     * `pck_<sha256[:24]>` — (scope_id, instructions, naam-sorted
     * tools) ka hash, ya None jab kuch static hi nahi. Sirf routing
     * hint; scope_id alag sessions ko ek bucket par nahi aane deta.
     * Tools ka sort-key top-level `name` ya `type` hai (asal jaisa —
     * OpenAI-roop tools par woh hamesha "function" hota hai, isliye
     * sort stable rehta hai aur asal order bachta hai).
     */
    fun contentCacheKey(
        instructions: String,
        tools: List<ToolDefinitionDto>?,
        scopeId: String = ""
    ): String? {
        if (instructions.isEmpty() && tools.isNullOrEmpty()) return null
        var toolsPart = ""
        if (!tools.isNullOrEmpty()) {
            val sortedTools = tools.filterNotNull().sortedBy { it.type }
            toolsPart = canonicalEncode(JsonArray(sortedTools.map { toolToJsonElement(it) }))
        }
        // \x00 separators — boundary content ke bytes se forge nahi ho sakti.
        val content = "$scopeId\u0000$instructions\u0000$toolsPart"
        return "pck_" + sha256Hex(content).substring(0, 24)
    }

    /** Caller-supplied key ko provider-safe (<=64 char) banao. */
    fun boundedPromptCacheKey(value: Any?): String? {
        val key = if (value == null) "" else value.toString().trim()
        if (key.isEmpty()) return null
        return if (key.length <= 64) key
        else "pck_" + sha256Hex(key).substring(0, 24)
    }

    /**
     * `prompt_cache_key` support: exact `api.openai.com` host hi
     * (implies support). Azure / strict compat endpoints opt-in se
     * bahar rehte hain — substring match nahi.
     */
    fun supportsPromptCacheKey(baseUrl: String): Boolean =
        baseUrlHostname(baseUrl) == "api.openai.com"

    /** SHA-256 hex (lowercase) — UTF-8 bytes par. */
    fun sha256Hex(content: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
        // Byte ko `and 0xFF` ke bina "%02x" sign-extend karke
        // "ffffff80" jaisa deta hai — high bytes ke liye galat hash.
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
