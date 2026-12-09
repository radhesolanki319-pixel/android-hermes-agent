package com.hermes.agent.agent

import com.hermes.agent.memory.EgressRedaction
import com.hermes.agent.providers.ChatMessageDto
import kotlin.math.max
import kotlin.math.min

/** JSON string escaping (Python `json.dumps` jaisa — ASCII tool-naam ke liye). */
internal fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '' -> sb.append("\\f")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

/**
 * Pluggable context engine ka base contract — asal `agent/context_engine.py`.
 *
 * Engine tay karta hai kab/kis tarah baat-cheet ka context token limit ke
 * paas compact ho, usage track karta hai, aur auzaar de sakta hai.
 * Lifecycle: onSessionStart() -> har API response par updateFromResponse()
 * -> har turn shouldCompress() / compress() -> asal session boundary par
 * hi onSessionEnd() (CLI exit, /reset, gateway expiry) — kabhi per-turn nahi.
 *
 * Asal `ContextCompressor` (agent/context_compressor.py, ~6000 lines) ka
 * pura port yaha nahi hai — default "compressor" engine
 * [CompressorContextEngine] hai, jo app ke pehle se port hue
 * [Tier2Compressor] (LLM saar) ko is contract ke peeche bandhta hai.
 * Prompt-caching invariant: system prompt byte-stable rehta hai; sirf
 * compression hi use badalti hai.
 */
abstract class ContextEngine {

    /** Chhota pehchan-naam (jaise "compressor", "lcm"). */
    abstract val name: String

    // Token state — engines ko yeh maintain karne hi hote hain.
    var lastPromptTokens: Int = 0
    var lastCompletionTokens: Int = 0
    var lastTotalTokens: Int = 0
    var thresholdTokens: Int = 0
    var contextLength: Int = 0
    var compressionCount: Int = 0

    /**
     * Compaction parameters. protectFirstN = system prompt ke ALAWA
     * verbatim rakhe jaane wale head messages (3 = historical head shape).
     */
    var thresholdPercent: Double = 0.75
    var protectFirstN: Int = 3
    var protectLastN: Int = 6

    /** False = successful automatic compaction passes silent rehte hain. */
    var emitAutomaticCompactionStatus: Boolean = true

    /** Per-model threshold overrides (subclass de sakta hai). */
    open val modelThresholds: Map<String, Double> get() = emptyMap()

    private var configThresholdPercent: Double? = null
    private var baseThresholdPercent: Double = thresholdPercent

    /** Har LLM call ke baad tracked token usage update karo. */
    abstract fun updateFromResponse(usage: Map<String, Any?>)

    /** Is turn me compaction chalni chahiye? */
    abstract fun shouldCompress(promptTokens: Int? = null): Boolean

    /** `(shouldCompress, reason)` — block wali wajah ke saath. */
    open fun shouldCompressInfo(promptTokens: Int? = null): Pair<Boolean, String?> =
        Pair(shouldCompress(promptTokens), null)

    /**
     * `messages` ko budget me fit hone wali valid OpenAI-format list me
     * compact karo. `focusTopic` manual `/compress <focus>` se aata hai;
     * `force` engine-owned cooldown bypass maangta hai; `memoryContext`
     * handoff prompt ke liye provider text hai.
     */
    abstract suspend fun compress(
        messages: List<ChatMessageDto>,
        currentTokens: Int? = null,
        focusTopic: String? = null,
        force: Boolean = false,
        memoryContext: String = "",
    ): List<ChatMessageDto>

    /**
     * Bina LLM call ke purane tool-result payloads deterministically
     * kaato. `(messages, nPruned)` — default no-op.
     */
    open fun pruneToolResultsOnly(
        messages: List<ChatMessageDto>,
        currentTokens: Int? = null,
    ): Pair<List<ChatMessageDto>, Int> = Pair(messages, 0)

    /**
     * Is request ke liye context *select* (replace) karo — pre-generation.
     * Null = request unchanged. Returned list request-only hai — persisted
     * transcript state NAHI badalti.
     */
    open fun selectContext(
        requestMessages: List<ChatMessageDto>,
        conversationMessages: List<ChatMessageDto>? = null,
        incomingMessage: ChatMessageDto? = null,
        budgetTokens: Int = 0,
    ): List<ChatMessageDto>? = null

    /** Finished turn observe karo (routing state update ke liye). */
    open fun onTurnComplete(
        messages: List<ChatMessageDto>,
        usage: Map<String, Any?>? = null,
    ) {
    }

    /** API call se pehle sasti rough check; default skip. */
    open fun shouldCompressPreflight(messages: List<ChatMessageDto>): Boolean = false

    /** Rough estimate ki jagah recent real usage par bharosa karo? */
    open fun shouldDeferPreflightToRealUsage(roughTokens: Int): Boolean = false

    /** Automatic compaction ka user-visible status, ya null = suppress. */
    open fun getAutomaticCompactionStatusMessage(
        phase: String,
        defaultMessage: String,
        context: Map<String, Any?> = emptyMap(),
    ): String? = if (emitAutomaticCompactionStatus) defaultMessage else null

    /** Gateway `/compress` ka preflight guard — False = "nothing to compress yet". */
    open fun hasContentToCompress(messages: List<ChatMessageDto>): Boolean = true

    /** Session shuru: persisted state load karo. */
    open fun onSessionStart(sessionId: String) {}

    /** Asal session boundary (CLI exit, /reset, gateway expiry) — kabhi per-turn nahi. */
    open fun onSessionEnd(sessionId: String, messages: List<ChatMessageDto>) {}

    /** `/new` ya `/reset`: per-session state reset karo. */
    open fun onSessionReset() {
        // Cross-call calibration state pichle model ki hoti hai — naye model
        // ke liye valid nahi. lastPromptTokens = 0 ("no real usage yet ->
        // use the rough estimate"); -1 ek alag sentinel hai ("compression
        // just ran, await real usage") aur yaha kabhi set nahi hota.
        lastPromptTokens = 0
        lastCompletionTokens = 0
        lastTotalTokens = 0
        compressionCount = 0
    }

    /** Engine ke auzaar (default: koi nahi). */
    open fun getToolSchemas(): List<Map<String, Any?>> = emptyList()

    /** Engine ke auzaar ka call handle karo — JSON string wapas. */
    open fun handleToolCall(name: String, args: Map<String, Any?>): String =
        "{\"error\": \"Unknown context engine tool: ${jsonEscape(name)}\"}"

    /** Status dict — wahi fields jo host padhta hai. */
    fun getStatus(): Map<String, Any?> {
        // -1 sentinel ("compression just ran, awaiting real usage") ko 0 par
        // clamp karo taaki koi reader negative usage_percent na dekhe.
        val lastPrompt = max(lastPromptTokens, 0)
        return mapOf(
            "last_prompt_tokens" to lastPrompt,
            "threshold_tokens" to thresholdTokens,
            "context_length" to contextLength,
            "usage_percent" to if (contextLength != 0) {
                min(100.0, lastPrompt.toDouble() / contextLength * 100)
            } else {
                0
            },
            "compression_count" to compressionCount,
        )
    }

    /**
     * Per-agent instance (plugin system ek shared instance rakhta hai; har
     * agent ko apni milti hai taaki child ka updateModel() parent ko na
     * badle). Default: taaza instance + mutable budget state ki copy.
     * Uncopyable state (locks, DB connections) wale engines override karein.
     */
    open fun cloneForAgent(): ContextEngine {
        val copy = newEmptyInstance()
        copy.copyBudgetStateFrom(this)
        return copy
    }

    /** Taaza khaali instance (durable backend share kare — subclass tay kare). */
    protected abstract fun newEmptyInstance(): ContextEngine

    private fun copyBudgetStateFrom(other: ContextEngine) {
        lastPromptTokens = other.lastPromptTokens
        lastCompletionTokens = other.lastCompletionTokens
        lastTotalTokens = other.lastTotalTokens
        thresholdTokens = other.thresholdTokens
        contextLength = other.contextLength
        compressionCount = other.compressionCount
        thresholdPercent = other.thresholdPercent
        protectFirstN = other.protectFirstN
        protectLastN = other.protectLastN
        emitAutomaticCompactionStatus = other.emitAutomaticCompactionStatus
        configThresholdPercent = other.configThresholdPercent
        baseThresholdPercent = other.baseThresholdPercent
    }

    /**
     * Model switch / fallback: thresholdTokens dobara gino.
     * Per-model threshold override (longest substring match), else raw
     * config percent — ONCE snapshot hota hai taaki repeated switches
     * pichle model ke override par na giren.
     */
    fun updateModel(
        model: String,
        contextLength: Int,
        baseUrl: String = "",
        apiKey: String = "",
        provider: String = "",
        apiMode: String = "",
    ) {
        this.contextLength = contextLength
        if (configThresholdPercent == null) {
            configThresholdPercent = thresholdPercent
        }
        baseThresholdPercent = resolveModelThreshold(
            model, modelThresholds, configThresholdPercent ?: thresholdPercent, provider,
        )
        thresholdPercent = baseThresholdPercent
        thresholdTokens = (contextLength * thresholdPercent).toInt()
    }
}

/** Memory-provider context ko context-engine/LLM egress boundary ke liye taiyaar karo. */
fun sanitizeMemoryContext(memoryContext: String): String {
    val sanitized = EgressRedaction.redactSensitiveText(memoryContext.trim(), force = true)
    if (sanitized.length <= MEMORY_CONTEXT_MAX_CHARS) return sanitized
    return MicroCompaction.elideMiddle(
        sanitized, MEMORY_CONTEXT_HEAD_CHARS, MEMORY_CONTEXT_TAIL_CHARS,
    )
}

const val MEMORY_CONTEXT_MAX_CHARS = 6_000
private const val MEMORY_CONTEXT_HEAD_CHARS = 4_000
private const val MEMORY_CONTEXT_TAIL_CHARS = 1_500

/**
 * Automatic compaction event ka host-visible status; null = kuch emit mat karo.
 * Engines `emitAutomaticCompactionStatus = false` se suppress karte hain ya
 * `getAutomaticCompactionStatusMessage(...)` se customize karte hain.
 */
fun automaticCompactionStatusMessage(
    engine: ContextEngine,
    phase: String,
    defaultMessage: String,
    context: Map<String, Any?> = emptyMap(),
): String? {
    if (!engine.emitAutomaticCompactionStatus) return null
    val message = engine.getAutomaticCompactionStatusMessage(phase, defaultMessage, context)
        ?: return null
    return message.trim().ifEmpty { null }
}

/**
 * Per-model threshold — asal `agent/context_compressor.py` ka
 * `resolve_model_threshold` (module-level taaki plugin engines reuse karein).
 * Longest matching `model_thresholds` key jeetta hai, else `default`. Keys
 * model naam ke substrings hain, optionally provider-scoped
 * `"<provider>:<substr>"` (scoped key, same substring par bare key se upar).
 */
fun resolveModelThreshold(
    model: String,
    modelThresholds: Map<String, Double>?,
    default: Double,
    provider: String = "",
): Double {
    if (modelThresholds.isNullOrEmpty() || model.isEmpty()) return default
    val prov = provider.trim().lowercase()
    var bestRank: Pair<Int, Int>? = null
    var bestKey: String? = null
    var bestValue = default
    for ((key, value) in modelThresholds) {
        val rank = modelThresholdKeyRank(key, model, prov) ?: continue
        // Python `max(((rank, key) ...))`: rank pehle (length, phir scoped),
        // phir key string (tie par lexicographically bada key jeetta hai).
        val better = when {
            bestRank == null -> true
            rank.first != bestRank.first -> rank.first > bestRank.first
            rank.second != bestRank.second -> rank.second > bestRank.second
            else -> bestKey != null && key > bestKey
        }
        if (better) {
            bestRank = rank
            bestKey = key
            bestValue = value
        }
    }
    return bestValue
}

/**
 * Ek `model_thresholds` key ka match rank, ya null jab apply na ho.
 * `"<provider>:<substr>"` keys sirf us provider par; bare keys har route par.
 * Rank = (substring length, scoped): sabse specific model match jeetta hai,
 * scope ties todta hai.
 */
fun modelThresholdKeyRank(key: String, model: String, provider: String): Pair<Int, Int>? {
    val idx = key.indexOf(':')
    if (idx < 0) {
        return if (key in model) Pair(key.length, 0) else null
    }
    val scope = key.substring(0, idx)
    val substr = key.substring(idx + 1)
    return if (scope.trim().lowercase() == provider && substr in model) {
        Pair(substr.length, 1)
    } else {
        null
    }
}
