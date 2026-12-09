package com.hermes.agent.agent

import com.hermes.agent.providers.ChatMessageDto
import java.util.Locale

/**
 * Default "compressor" engine — asal `agent/context_compressor.py` ka
 * `ContextCompressor`, Android roop me app ke pehle se port hue
 * [Tier2Compressor] ke upar.
 *
 * Asal compressor ~6000 lines ka hai (gateway-lease / commit-fence /
 * stall-fallback wala bahu-process dhancha, durable cooldown/breaker
 * rows, handoff scan, boundary alignment). Android app ek hi process
 * hai — Tier2Compressor me woh dhancha pehle hi chhoda ja chuka hai
 * (§1, `Tier2Compressor.kt` ka header dekho). Yeh adapter sirf contract
 * ka hissa port karta hai: usage tracking, threshold trigger, cooldown /
 * ineffective breaker, preflight defer, aur fail-open compress
 * (fail ho toh purani list waisi ki waisi + 10-min cooldown — asal
 * `_SUMMARY_FAILURE_COOLDOWN_SECONDS = 600`).
 *
 * Tier 1 (bina LLM ke tool-result kaatna) yaha nahi hai — woh alag
 * `TurnCompressor` me hai; isliye `pruneToolResultsOnly` base no-op
 * rehta hai.
 */
class CompressorContextEngine(
    private val compressor: CompressorFn,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) : ContextEngine() {

    override val name: String = "compressor"

    /** Compression ke turant baad real usage ka intezaar (preflight latch). */
    var awaitingRealUsageAfterCompression: Boolean = false

    /** Provider ne aakhri baar confirm kiya hua real prompt count. */
    var lastRealPromptTokens: Int = 0

    /** Provider usage deta hi nahi (toh preflight kabhi defer nahi hota). */
    var providerOmitsUsage: Boolean = false

    private var summaryFailureCooldownUntilMillis: Long = 0L
    private var ineffectiveCompressionCount: Int = 0

    companion object {
        /** Asal `_SUMMARY_FAILURE_COOLDOWN_SECONDS = 600`. */
        const val SUMMARY_FAILURE_COOLDOWN_MILLIS = 600_000L

        /** Asal `_tripped()`: 2 provider-confirmed ineffective compactions. */
        const val INEFFECTIVE_TRIP_COUNT = 2
    }

    override fun updateFromResponse(usage: Map<String, Any?>) {
        lastPromptTokens = (usage["prompt_tokens"] as? Number)?.toInt() ?: 0
        lastCompletionTokens = (usage["completion_tokens"] as? Number)?.toInt() ?: 0
        lastTotalTokens = (usage["total_tokens"] as? Number)?.toInt()
            ?: (lastPromptTokens + lastCompletionTokens)
        lastRealPromptTokens = lastPromptTokens
        // Real usage aa gaya — flag ek baar me consume ho jata hai.
        awaitingRealUsageAfterCompression = false
    }

    override fun shouldCompress(promptTokens: Int?): Boolean =
        shouldCompressInfo(promptTokens).first

    override fun shouldCompressInfo(promptTokens: Int?): Pair<Boolean, String?> {
        val tokens = promptTokens ?: lastPromptTokens
        if (tokens < thresholdTokens) return Pair(false, null)
        val blocked = compressionBlockReason()
        if (blocked != null) return Pair(false, blocked)
        return Pair(true, null)
    }

    /** Block reason: `"cooldown:<s>"`, `"ineffective"`, ya null. */
    fun compressionBlockReason(): String? {
        val remainingMillis = summaryFailureCooldownUntilMillis - nowMillis()
        if (remainingMillis > 0) {
            return "cooldown:" + String.format(
                Locale.US, "%.0f", remainingMillis / 1_000.0,
            )
        }
        return if (ineffectiveCompressionCount >= INEFFECTIVE_TRIP_COUNT) "ineffective" else null
    }

    override fun shouldDeferPreflightToRealUsage(roughTokens: Int): Boolean {
        if (roughTokens < thresholdTokens) return false
        if (awaitingRealUsageAfterCompression) return true
        if (lastRealPromptTokens >= thresholdTokens) return false
        return !providerOmitsUsage
    }

    override fun hasContentToCompress(messages: List<ChatMessageDto>): Boolean {
        // Middle region khaali na ho: head + tail se zyada messages hon.
        return messages.size > protectFirstN + protectLastN
    }

    override suspend fun compress(
        messages: List<ChatMessageDto>,
        currentTokens: Int?,
        focusTopic: String?,
        force: Boolean,
        memoryContext: String,
    ): List<ChatMessageDto> {
        if (force) summaryFailureCooldownUntilMillis = 0L
        return try {
            val result = compressor.compress(messages, focusTopic, force, memoryContext)
            compressionCount++
            // #36718 sentinel: "compression just ran, await real usage" —
            // getStatus() isse 0 par clamp karta hai.
            lastPromptTokens = -1
            awaitingRealUsageAfterCompression = true
            result
        } catch (e: Exception) {
            // Fail-open: turn kabhi nahi rukta; cooldown lagao taaki har
            // turn me dobara koshish na ho (asal: summary-LLM cooldown).
            summaryFailureCooldownUntilMillis = nowMillis() + SUMMARY_FAILURE_COOLDOWN_MILLIS
            messages
        }
    }

    /** Test/seam: ineffective count seed karo (breaker jaanch ke liye). */
    fun setIneffectiveCountForTest(count: Int) {
        ineffectiveCompressionCount = count
    }

    override fun newEmptyInstance(): ContextEngine =
        CompressorContextEngine(compressor, nowMillis)
}

/**
 * Asal saar-banane wale compressor ka seam — host (HermesApp wiring)
 * isme [Tier2Compressor.maybeCompress] bandhta hai (session ka
 * `ResolvedCall` wahi bandha rehta hai). Engine khud sessionId nahi
 * jaanta — compress() ke contract me session nahi hota.
 */
fun interface CompressorFn {
    suspend fun compress(
        messages: List<ChatMessageDto>,
        focusTopic: String?,
        force: Boolean,
        memoryContext: String,
    ): List<ChatMessageDto>
}
