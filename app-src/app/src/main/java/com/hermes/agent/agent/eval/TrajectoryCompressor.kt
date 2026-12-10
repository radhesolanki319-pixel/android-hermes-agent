package com.hermes.agent.agent.eval

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.LocalDateTime
import java.util.Locale
import kotlin.math.pow
import kotlin.math.round

/**
 * Trajectory compressor ka Android roop — PARITY_LIST §15.
 *
 * Asal roop: `trajectory_compressor.py` ka `TrajectoryCompressor`.
 * Kaam: lambi trajectories (from/value format) ko token budget ke
 * andar laana — shuru aur aakhir ke turn surakshit rakh kar, beech
 * ke purane turn ek `[CONTEXT SUMMARY]:` saar se badal kar.
 * Suraksha ke niyam asal wale hi hain: pehla system/human/gpt/tool
 * turn kabhi nahi kat-ta, aakhri N turn kabhi nahi kat-te, aur
 * seema (boundary) kabhi gpt ke `<tool_call>` ko uske tool
 * `<tool_response>` se alag nahi karti.
 *
 * Android badlav (imaandari se):
 * - HF tokenizer phone par nahi hai — `TokenCounter` seam hai;
 *   default asal ka apna fallback hai (akshar / 4).
 * - Saar banane wala model `TrajectorySummarizer` seam se aata
 *   hai — wiring app ke auxiliary-model raste ko jodegi. Yaha
 *   koi model/provider default NAHI hai (asal config me
 *   OpenRouter/Gemini default tha; phone par woh niyam nahi
 *   chalega — key/model sirf Settings se).
 * - Seam hi na ho, ya saari koshishe nakam hon, toh asal wala
 *   fallback saar lagta hai aur galti ginati me darj hoti hai —
 *   nakli saar kabhi nahi banta.
 * - File chalan kram-baari (sequential) hai; asal wala parallel
 *   tha aur timeout par entry gira deta tha — yaha timeout wala
 *   girana nahi hai, galti par asal entry bachi rehti hai.
 */

/** Token ginati ka seam (asal tokenizer ki jagah). */
fun interface TokenCounter {
    fun count(text: String): Int
}

/** Asal fallback: khaali path par 0, warna code points / 4. */
object CharFallbackTokenCounter : TokenCounter {
    override fun count(text: String): Int {
        if (text.isEmpty()) return 0
        return text.codePointCount(0, text.length) / 4
    }
}

/**
 * Saar banane ka seam. Wiring asal model call jodegi.
 * Kata hua (truncated) saar ho toh `SummaryTruncatedException`
 * phenko — asal `_finish_summary` use nakami manta hai.
 */
fun interface TrajectorySummarizer {
    suspend fun summarize(prompt: String): String
}

/** Saar output-token seema par kata — asal finish_reason=length wali nakami. */
class SummaryTruncatedException :
    Exception("trajectory summarization hit the output token cap (finish_reason=length); summary is incomplete")

/**
 * Asal `CompressionConfig` ke kshetra aur default — siwaye
 * summarization model/base-url ke, jinka phone par koi default
 * nahi hai (seam se aata hai).
 */
data class CompressionConfig(
    val targetMaxTokens: Int = 15250,
    val summaryTargetTokens: Int = 750,
    val protectFirstSystem: Boolean = true,
    val protectFirstHuman: Boolean = true,
    val protectFirstGpt: Boolean = true,
    val protectFirstTool: Boolean = true,
    val protectLastNTurns: Int = 4,
    val temperature: Double = 0.3,
    val maxRetries: Int = 3,
    val retryDelaySeconds: Double = 2.0,
    val addSummaryNotice: Boolean = true,
    val summaryNoticeText: String =
        "\n\nSome of your previous tool responses may be summarized to preserve context.",
    val outputSuffix: String = "_compressed",
    val skipUnderTarget: Boolean = true,
    val saveOverLimit: Boolean = true,
    val perTrajectoryTimeoutSeconds: Int = 300,
    val metricsEnabled: Boolean = true,
    val metricsPerTrajectory: Boolean = true,
    val metricsOutputFile: String = "compression_metrics.json"
)

/** Ek trajectory ke compression ke aankde (asal `TrajectoryMetrics`). */
class TrajectoryMetrics {
    var originalTokens: Int = 0
    var compressedTokens: Int = 0
    var tokensSaved: Int = 0
    var compressionRatio: Double = 1.0
    var originalTurns: Int = 0
    var compressedTurns: Int = 0
    var turnsRemoved: Int = 0
    var turnsCompressedStartIdx: Int = -1
    var turnsCompressedEndIdx: Int = -1
    var turnsInCompressedRegion: Int = 0
    var wasCompressed: Boolean = false
    var stillOverLimit: Boolean = false
    var skippedUnderTarget: Boolean = false
    var summarizationApiCalls: Int = 0
    var summarizationErrors: Int = 0

    /** Asal `to_dict` — kunji kram aur compression_region ki jagah sameet. */
    fun toJson(): JsonObject = buildJsonObject {
        put("original_tokens", originalTokens)
        put("compressed_tokens", compressedTokens)
        put("tokens_saved", tokensSaved)
        put("compression_ratio", roundTo(compressionRatio, 4))
        put("original_turns", originalTurns)
        put("compressed_turns", compressedTurns)
        put("turns_removed", turnsRemoved)
        put("compression_region", buildJsonObject {
            put("start_idx", turnsCompressedStartIdx)
            put("end_idx", turnsCompressedEndIdx)
            put("turns_count", turnsInCompressedRegion)
        })
        put("was_compressed", wasCompressed)
        put("still_over_limit", stillOverLimit)
        put("skipped_under_target", skippedUnderTarget)
        put("summarization_api_calls", summarizationApiCalls)
        put("summarization_errors", summarizationErrors)
    }
}

/** Saari trajectories ke kul aankde (asal `AggregateMetrics`). */
class AggregateMetrics {
    var totalTrajectories: Int = 0
    var trajectoriesCompressed: Int = 0
    var trajectoriesSkippedUnderTarget: Int = 0
    var trajectoriesStillOverLimit: Int = 0
    var trajectoriesFailed: Int = 0
    var totalTokensBefore: Int = 0
    var totalTokensAfter: Int = 0
    var totalTokensSaved: Int = 0
    var totalTurnsBefore: Int = 0
    var totalTurnsAfter: Int = 0
    var totalTurnsRemoved: Int = 0
    var totalSummarizationCalls: Int = 0
    var totalSummarizationErrors: Int = 0
    val compressionRatios: MutableList<Double> = mutableListOf()
    val tokensSavedList: MutableList<Int> = mutableListOf()
    val turnsRemovedList: MutableList<Int> = mutableListOf()
    var processingStartTime: String = ""
    var processingEndTime: String = ""
    var processingDurationSeconds: Double = 0.0

    /** Asal `add_trajectory_metrics`. */
    fun addTrajectoryMetrics(metrics: TrajectoryMetrics) {
        totalTrajectories++
        totalTokensBefore += metrics.originalTokens
        totalTokensAfter += metrics.compressedTokens
        totalTokensSaved += metrics.tokensSaved
        totalTurnsBefore += metrics.originalTurns
        totalTurnsAfter += metrics.compressedTurns
        totalTurnsRemoved += metrics.turnsRemoved
        totalSummarizationCalls += metrics.summarizationApiCalls
        totalSummarizationErrors += metrics.summarizationErrors
        if (metrics.wasCompressed) {
            trajectoriesCompressed++
            compressionRatios.add(metrics.compressionRatio)
            tokensSavedList.add(metrics.tokensSaved)
            turnsRemovedList.add(metrics.turnsRemoved)
        }
        if (metrics.skippedUnderTarget) trajectoriesSkippedUnderTarget++
        if (metrics.stillOverLimit) trajectoriesStillOverLimit++
    }

    /** Asal `to_dict` ka dhancha. */
    fun toJson(): JsonObject = buildJsonObject {
        put("summary", buildJsonObject {
            put("total_trajectories", totalTrajectories)
            put("trajectories_compressed", trajectoriesCompressed)
            put("trajectories_skipped_under_target", trajectoriesSkippedUnderTarget)
            put("trajectories_still_over_limit", trajectoriesStillOverLimit)
            put("trajectories_failed", trajectoriesFailed)
            put(
                "compression_rate",
                roundTo(trajectoriesCompressed.toDouble() / maxOf(totalTrajectories, 1), 4)
            )
        })
        put("tokens", buildJsonObject {
            put("total_before", totalTokensBefore)
            put("total_after", totalTokensAfter)
            put("total_saved", totalTokensSaved)
            put(
                "overall_compression_ratio",
                roundTo(totalTokensAfter.toDouble() / maxOf(totalTokensBefore, 1), 4)
            )
        })
        put("turns", buildJsonObject {
            put("total_before", totalTurnsBefore)
            put("total_after", totalTurnsAfter)
            put("total_removed", totalTurnsRemoved)
        })
        put("averages", buildJsonObject {
            put("avg_compression_ratio", roundTo(mean(compressionRatios, 1.0), 4))
            put("avg_tokens_saved_per_compressed", roundTo(mean(tokensSavedList.map { it.toDouble() }, 0.0), 1))
            put("avg_turns_removed_per_compressed", roundTo(mean(turnsRemovedList.map { it.toDouble() }, 0.0), 2))
        })
        put("summarization", buildJsonObject {
            put("total_api_calls", totalSummarizationCalls)
            put("total_errors", totalSummarizationErrors)
            put(
                "success_rate",
                roundTo(1.0 - totalSummarizationErrors.toDouble() / maxOf(totalSummarizationCalls, 1), 4)
            )
        })
        put("processing", buildJsonObject {
            put("start_time", processingStartTime)
            put("end_time", processingEndTime)
            put("duration_seconds", roundTo(processingDurationSeconds, 2))
        })
    }

    private fun mean(values: List<Double>, default: Double): Double =
        if (values.isEmpty()) default else values.sum() / values.size
}

internal fun roundTo(value: Double, places: Int): Double {
    val factor = 10.0.pow(places)
    return round(value * factor) / factor
}

/**
 * Asal `_elision_marker` (agent/compression_marker.py) — ginati
 * ke saath wala nishan, taaki nakal kiya hua nishan pehchana jaye.
 */
fun elisionMarker(omitted: Int, total: Int): String =
    "⟪HERMES-CONTEXT-COMPRESSION: ${formatThousands(omitted)} of ${formatThousands(total)} " +
        "chars omitted here by Hermes's context compressor.⟫"

private fun formatThousands(value: Int): String = String.format(Locale.US, "%,d", value)

/** Asal `elide_middle`: shuru ke `head` aur aakhir ke `tail` akshar bache rehte hain. */
fun elideMiddle(text: String, head: Int, tail: Int): String {
    if (text.length <= head + tail) return text
    val marker = elisionMarker(text.length - head - tail, text.length)
    return text.substring(0, head) + marker + text.substring(text.length - tail)
}

class TrajectoryCompressor(
    private val config: CompressionConfig = CompressionConfig(),
    private val tokenCounter: TokenCounter = CharFallbackTokenCounter,
    private val summarizer: TrajectorySummarizer? = null,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val nowIso: () -> String = { LocalDateTime.now().toString() },
    private val nanoTime: () -> Long = System::nanoTime
) {

    /** File chalan ki chetaavniya (asal logger warnings ki jagah). */
    val warnings: MutableList<String> = mutableListOf()

    companion object {
        /** Asal `_SUMMARY_FALLBACK` akshar-ba-akshar. */
        const val SUMMARY_FALLBACK: String =
            "[CONTEXT SUMMARY]: [Summary generation failed - previous turns contained tool calls " +
                "and responses that have been compressed to save context space.]"
    }

    fun countTokens(text: String): Int = tokenCounter.count(text)

    fun countTrajectoryTokens(trajectory: List<TrajectoryTurn>): Int =
        trajectory.sumOf { countTokens(it.value) }

    fun countTurnTokens(trajectory: List<TrajectoryTurn>): List<Int> =
        trajectory.map { countTokens(it.value) }

    /** Asal `_find_protected_indices` — (surakshit set, shuru, aakhir). */
    fun findProtectedIndices(trajectory: List<TrajectoryTurn>): Triple<Set<Int>, Int, Int> {
        val n = trajectory.size
        val firstSeen = HashMap<String, Int>()
        trajectory.forEachIndexed { index, turn -> firstSeen.putIfAbsent(turn.from, index) }
        val protected = mutableSetOf<Int>()
        val flags = listOf(
            "system" to config.protectFirstSystem,
            "human" to config.protectFirstHuman,
            "gpt" to config.protectFirstGpt,
            "tool" to config.protectFirstTool
        )
        for ((role, flag) in flags) {
            if (flag) firstSeen[role]?.let { protected.add(it) }
        }
        for (i in maxOf(0, n - config.protectLastNTurns) until n) protected.add(i)
        val headProtected = protected.filter { it < n / 2 }
        val tailProtected = protected.filter { it >= n / 2 }
        val start = if (headProtected.isNotEmpty()) headProtected.max() + 1 else 0
        val end = if (tailProtected.isNotEmpty()) tailProtected.min() else n
        return Triple(protected, start, end)
    }

    /** Asal `_snap_boundary` — seema tool turn par na ruke. */
    fun snapBoundary(trajectory: List<TrajectoryTurn>, idx: Int, minIdx: Int, maxIdx: Int): Int {
        fun clean(i: Int): Boolean = i >= trajectory.size || trajectory[i].from != "tool"
        var forward = idx
        while (forward < maxIdx && !clean(forward)) forward++
        if (clean(forward)) return forward
        var backward = idx
        while (backward > minIdx && !clean(backward)) backward--
        return backward
    }

    /** Asal `_extract_turn_content_for_summary`. */
    fun extractTurnContentForSummary(trajectory: List<TrajectoryTurn>, start: Int, end: Int): String {
        val parts = mutableListOf<String>()
        for (i in start until end) {
            val turn = trajectory[i]
            var value = turn.value
            if (value.length > 3000) value = elideMiddle(value, 1500, 500)
            parts.add("[Turn $i - ${turn.from.uppercase(Locale.US)}]:\n$value")
        }
        return parts.joinToString("\n\n")
    }

    /** Asal `_summary_prompt` akshar-ba-akshar. */
    fun summaryPrompt(content: String): String =
        "Summarize the following agent conversation turns concisely. This summary will replace these turns in the conversation history.\n" +
            "\n" +
            "Write the summary from a neutral perspective describing what the assistant did and learned. Include:\n" +
            "1. What actions the assistant took (tool calls, searches, file operations)\n" +
            "2. Key information or results obtained\n" +
            "3. Any important decisions or findings\n" +
            "4. Relevant data, file names, values, or outputs\n" +
            "\n" +
            "Keep the summary factual and informative. Target approximately ${config.summaryTargetTokens} tokens.\n" +
            "\n" +
            "---\n" +
            "TURNS TO SUMMARIZE:\n" +
            content + "\n" +
            "---\n" +
            "\n" +
            "Write only the summary, starting with \"[CONTEXT SUMMARY]:\" prefix."

    /** Asal `_finish_summary` — upashirshak bilkul ek baar. */
    fun finishSummary(rawText: String): String {
        val text = rawText.trim()
        if (text.startsWith("[CONTEXT SUMMARY]:")) return text
        return if (text.isEmpty()) "[CONTEXT SUMMARY]:" else "[CONTEXT SUMMARY]: $text"
    }

    /** Asal `_generate_summary` — koshishe, ginati, aakhir me fallback. */
    suspend fun generateSummary(content: String, metrics: TrajectoryMetrics): String {
        val activeSummarizer = summarizer
        if (activeSummarizer == null) {
            // Koi saar-model joda hi nahi gaya — asal ke "saari
            // koshishe nakam" wale raste par seedha fallback.
            metrics.summarizationErrors += 1
            return SUMMARY_FALLBACK
        }
        val prompt = summaryPrompt(content)
        val attempts = maxOf(config.maxRetries, 1)
        var attempt = 0
        while (attempt < attempts) {
            try {
                metrics.summarizationApiCalls++
                return finishSummary(activeSummarizer.summarize(prompt))
            } catch (e: Exception) {
                metrics.summarizationErrors++
                if (attempt < attempts - 1) {
                    sleep((config.retryDelaySeconds * 1000).toLong())
                }
            }
            attempt++
        }
        return SUMMARY_FALLBACK
    }

    /** Asal `_plan_compression` — (shuru, aakhir) ya null. */
    fun planCompression(trajectory: List<TrajectoryTurn>, metrics: TrajectoryMetrics): Pair<Int, Int>? {
        val turnTokens = countTurnTokens(trajectory)
        val totalTokens = turnTokens.sum()
        metrics.originalTurns = trajectory.size
        metrics.compressedTurns = trajectory.size
        metrics.originalTokens = totalTokens
        metrics.compressedTokens = totalTokens
        if (totalTokens <= config.targetMaxTokens) {
            metrics.skippedUnderTarget = true
            return null
        }
        metrics.stillOverLimit = true
        val (_, rawStart, end) = findProtectedIndices(trajectory)
        val start = snapBoundary(trajectory, rawStart, rawStart, end)
        if (start >= end) return null
        val targetTokensToCompress = totalTokens - config.targetMaxTokens + config.summaryTargetTokens
        var accumulated = 0
        var until = start
        for (i in start until end) {
            accumulated += turnTokens[i]
            until = i + 1
            if (accumulated >= targetTokensToCompress) break
        }
        if (accumulated < targetTokensToCompress && until < end) until = end
        until = snapBoundary(trajectory, until, start, end)
        if (until <= start) return null
        if (turnTokens.subList(start, until).sum() <= config.summaryTargetTokens) return null
        metrics.turnsCompressedStartIdx = start
        metrics.turnsCompressedEndIdx = until
        metrics.turnsInCompressedRegion = until - start
        return start to until
    }

    /** Asal `_assemble_compressed`. */
    fun assembleCompressed(
        trajectory: List<TrajectoryTurn>,
        start: Int,
        until: Int,
        summary: String,
        metrics: TrajectoryMetrics
    ): List<TrajectoryTurn> {
        val compressed = mutableListOf<TrajectoryTurn>()
        for (turn in trajectory.subList(0, start)) {
            if (turn.from == "system" && config.addSummaryNotice) {
                compressed.add(TrajectoryTurn(turn.from, turn.value + config.summaryNoticeText))
            } else {
                compressed.add(turn)
            }
        }
        compressed.add(TrajectoryTurn("human", summary))
        compressed.addAll(trajectory.subList(until, trajectory.size))
        metrics.compressedTurns = compressed.size
        metrics.compressedTokens = countTrajectoryTokens(compressed)
        metrics.turnsRemoved = metrics.originalTurns - metrics.compressedTurns
        metrics.tokensSaved = metrics.originalTokens - metrics.compressedTokens
        metrics.compressionRatio = metrics.compressedTokens.toDouble() / maxOf(metrics.originalTokens, 1)
        metrics.wasCompressed = true
        metrics.stillOverLimit = metrics.compressedTokens > config.targetMaxTokens
        return compressed
    }

    /** Asal `compress_trajectory`. */
    suspend fun compressTrajectory(
        trajectory: List<TrajectoryTurn>
    ): Pair<List<TrajectoryTurn>, TrajectoryMetrics> {
        val metrics = TrajectoryMetrics()
        val region = planCompression(trajectory, metrics) ?: return trajectory to metrics
        val summary = generateSummary(
            extractTurnContentForSummary(trajectory, region.first, region.second),
            metrics
        )
        return assembleCompressed(trajectory, region.first, region.second, summary, metrics) to metrics
    }

    /** Asal `process_entry_async` (bina async ke) — entry ki conversations dabao. */
    suspend fun processEntry(entry: JsonObject): Pair<JsonObject, TrajectoryMetrics> {
        val conversations = entry["conversations"] as? JsonArray
            ?: return entry to TrajectoryMetrics()
        val trajectory = conversations.map { element ->
            val obj = element as? JsonObject
                ?: throw IllegalArgumentException("malformed trajectory turn")
            TrajectoryTurn.fromJson(obj)
                ?: throw IllegalArgumentException("malformed trajectory turn")
        }
        val (compressed, metrics) = compressTrajectory(trajectory)
        val result = buildJsonObject {
            for ((key, value) in entry) {
                if (key == "conversations") {
                    put(key, buildJsonArray {
                        for (turn in compressed) add(turn.toJson())
                    })
                } else {
                    put(key, value)
                }
            }
            if (config.metricsPerTrajectory && metrics.wasCompressed) {
                put("compression_metrics", metrics.toJson())
            }
        }
        return result to metrics
    }

    /**
     * Ek JSONL file ki saari entries dabaa kar output file me
     * likho (asal file mode). Galti wali entry asal roop me
     * rehti hai aur `trajectories_failed` me gini jati hai
     * (asal `_process_one` ka error rasta). Metrics file
     * (config.metricsOutputFile) output ke saath wali jagah
     * banti hai, jab metricsEnabled ho.
     */
    suspend fun processFile(input: File, output: File): AggregateMetrics {
        val aggregate = AggregateMetrics()
        aggregate.processingStartTime = nowIso()
        val startNano = nanoTime()
        val outLines = mutableListOf<String>()
        input.readLines(Charsets.UTF_8).forEachIndexed { idx, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEachIndexed
            val entry = parseJsonOrNull(line) as? JsonObject
            if (entry == null) {
                warnings.add("Skipping invalid JSON at ${input.name}:${idx + 1}")
                return@forEachIndexed
            }
            try {
                val (processed, metrics) = processEntry(entry)
                aggregate.addTrajectoryMetrics(metrics)
                outLines.add(pyJsonDumps(processed))
            } catch (e: Exception) {
                aggregate.trajectoriesFailed++
                outLines.add(line)
            }
        }
        output.parentFile?.mkdirs()
        output.writeText(
            if (outLines.isEmpty()) "" else outLines.joinToString("\n") + "\n",
            Charsets.UTF_8
        )
        aggregate.processingEndTime = nowIso()
        aggregate.processingDurationSeconds = (nanoTime() - startNano) / 1_000_000_000.0
        if (config.metricsEnabled) {
            val metricsFile = File(output.parentFile ?: File("."), config.metricsOutputFile)
            metricsFile.writeText(
                kotlinx.serialization.json.Json { prettyPrint = true }
                    .encodeToString(JsonElement.serializer(), aggregate.toJson()),
                Charsets.UTF_8
            )
        }
        return aggregate
    }
}
