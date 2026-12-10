package com.hermes.agent.agent.eval

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import kotlin.math.round

/**
 * Batch runner ka Android roop — PARITY_LIST §15.
 *
 * Asal roop: `batch_runner.py` ka `BatchRunner`. Kaam ek hi hai:
 * JSONL dataset ke har prompt par agent chalao, trajectory
 * (from/value format) banao, aur natije batch files +
 * `trajectories.jsonl` + `statistics.json` me likho — beech me
 * ruk jaye toh checkpoint/content-scan se resume.
 *
 * Android badlav (imaandari se):
 * - Multiprocessing pool NAHI hai — prompt ek ke baad ek chalte
 *   hain. Batch files, checkpoint aur resume ka barabar wohi hai.
 * - AIAgent ki jagah `AgentRunner` seam hai — wiring app ke
 *   `HermesAgent` ko isse jodegi. Model/provider/key seam ke us
 *   paar Settings/Keystore se aate hain; yaha koi default NAHI.
 * - Toolset "distribution" se chunav asal me sampling tha; yaha
 *   woh chunav seam ke andar hai — runner sirf istemal hue
 *   toolsets darj karta hai. `distribution` naam statistics me
 *   asal format ki khaatir rehta hai.
 * - Container image wala pehle-jaanch (Docker pull) Android par
 *   nahi banta — dataset ki `image` field upekshit rehti hai,
 *   kyunki phone par koi container runtime hai hi nahi.
 */

/** Ek prompt chalane ka seam — wiring asal agent ko jodti hai. */
fun interface AgentRunner {
    /**
     * Agent ko `prompt` par chalao. Galti par exception phenko —
     * runner use nakami darj karke aage badhta hai (asal
     * `_process_single_prompt` ki tarah).
     */
    suspend fun run(prompt: String, taskId: String, maxIterations: Int): AgentRunOutcome
}

/** Ek prompt ke agent-run ka natija (asal result dict ka saar). */
data class AgentRunOutcome(
    /** Poori message history (pehla message user prompt). */
    val messages: List<EvalMessage>,
    /** Agent ne kaam poora kiya ya nahi (asal `completed`). */
    val completed: Boolean,
    /** Aadha ruka (asal `partial`). */
    val partial: Boolean = false,
    /** Model ko kitni baar bulaya (asal `api_calls`). */
    val apiCalls: Int,
    /** Is run me chune hue toolsets (asal `toolsets_used`). */
    val toolsetsUsed: List<String> = emptyList(),
    /** Trajectory system turn ke liye tool definitions ka JSON. */
    val toolsJson: String = "[]"
)

/** Poore batch run ka aakhri hisaab (asal summary + statistics.json). */
data class BatchRunResult(
    val processed: Int,
    val skipped: Int,
    val discardedNoReasoning: Int,
    val keptTrajectories: Int,
    val batchFilesFound: Int,
    val totalPrompts: Int,
    val durationSeconds: Double,
    /** Resume me sab pehle se poora tha — kuch chalaya hi nahi. */
    val alreadyComplete: Boolean,
    val outputDir: File,
    val toolStats: Map<String, TrajectoryStats.ToolStat>,
    val reasoningStats: TrajectoryStats.ReasoningStats,
    val summaryText: String
)

class BatchRunner(
    private val datasetFile: File,
    /** Run ki output jad — asal `data` folder jaisi. */
    outputRoot: File,
    private val runName: String,
    private val batchSize: Int = 10,
    private val maxIterations: Int = 10,
    private val maxSamples: Int? = null,
    private val distribution: String = "default",
    /**
     * App ke saare jaane hue tool naam (registry se) — asal
     * `ALL_POSSIBLE_TOOLS` ki jagah. Kharab entry (anjaan tool
     * wala) merge ke samay isise pakda jata hai.
     */
    private val knownTools: Set<String> = emptySet(),
    /** Bina reasoning wale sample fekne ka asal niyam (default on). */
    private val discardNoReasoning: Boolean = true,
    /** Statistics/metadata me darj model naam — Settings se aata hai, yaha default NAHI. */
    private val modelLabel: String? = null,
    private val agentRunner: AgentRunner,
    private val nowIso: () -> String = { LocalDateTime.now().toString() },
    private val nanoTime: () -> Long = System::nanoTime
) {
    val outputDir: File = File(outputRoot, runName)
    val checkpointFile: File = File(outputDir, "checkpoint.json")
    val statsFile: File = File(outputDir, "statistics.json")

    /** Dataset padhne ki chetaavniya (asal print wali warnings). */
    val loadWarnings: MutableList<String> = mutableListOf()

    /** (asal index, entry) — index dataset ki asal jagah hai. */
    private var entries: List<Pair<Int, JsonObject>>

    val datasetSize: Int get() = entries.size

    init {
        require(batchSize > 0) { "batch_size must be positive" }
        outputDir.mkdirs()
        var loaded = loadDataset()
        if (maxSamples != null && maxSamples < loaded.size) {
            loaded = loaded.take(maxSamples)
        }
        entries = loaded
    }

    /** Asal `_load_dataset`: sirf `prompt` wali sahi JSON lines. */
    private fun loadDataset(): List<Pair<Int, JsonObject>> {
        if (!datasetFile.exists()) {
            throw java.io.FileNotFoundException("Dataset file not found: $datasetFile")
        }
        val dataset = mutableListOf<Pair<Int, JsonObject>>()
        datasetFile.readLines(Charsets.UTF_8).forEachIndexed { idx, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEachIndexed
            val element = parseJsonOrNull(line)
            if (element !is JsonObject) {
                loadWarnings.add("Invalid JSON on line ${idx + 1}")
                return@forEachIndexed
            }
            if (element["prompt"] !is JsonPrimitive) {
                loadWarnings.add("Line ${idx + 1} missing 'prompt' field, skipping")
                return@forEachIndexed
            }
            dataset.add(dataset.size to element)
        }
        if (dataset.isEmpty()) {
            throw IllegalArgumentException("No valid entries found in dataset file: $datasetFile")
        }
        return dataset
    }

    // ── Checkpoint (asal checkpoint.json) ─────────────────────────────

    private data class Checkpoint(
        val completedPrompts: MutableSet<Int> = mutableSetOf(),
        val batchStats: MutableMap<String, JsonObject> = mutableMapOf()
    )

    private fun loadCheckpoint(): Checkpoint {
        val checkpoint = Checkpoint()
        if (!checkpointFile.exists()) return checkpoint
        val obj = try {
            parseJsonOrNull(checkpointFile.readText(Charsets.UTF_8)) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return checkpoint
        if ((obj["run_name"] as? JsonPrimitive)?.contentOrNull != runName) return Checkpoint()
        val completed = obj["completed_prompts"] as? JsonArray
        if (completed != null) {
            for (item in completed) {
                (item as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.let { checkpoint.completedPrompts.add(it) }
            }
        }
        val batchStats = obj["batch_stats"] as? JsonObject
        if (batchStats != null) {
            for ((key, value) in batchStats) {
                if (value is JsonObject) checkpoint.batchStats[key] = value
            }
        }
        return checkpoint
    }

    /** Asal `_save_checkpoint` — atomic (temp + rename) likhna. */
    private fun saveCheckpoint(checkpoint: Checkpoint) {
        val obj = buildJsonObject {
            put("run_name", runName)
            put("completed_prompts", buildJsonArray {
                for (idx in checkpoint.completedPrompts.sorted()) add(JsonPrimitive(idx))
            })
            put("batch_stats", buildJsonObject {
                for ((key, value) in checkpoint.batchStats) put(key, value)
            })
            put("last_updated", nowIso())
        }
        val tmp = File(outputDir, "checkpoint.json.tmp")
        tmp.writeText(pyJsonDumps(obj), Charsets.UTF_8)
        tmp.renameTo(checkpointFile)
    }

    // ── Resume ki content-scan (asal `_scan_completed_prompts_by_content`) ──

    private fun batchFiles(): List<File> =
        (outputDir.listFiles { f -> Regex("batch_\\d+\\.jsonl").matches(f.name) } ?: emptyArray())
            .sortedBy { it.name }

    /** Batch files me pehle se maujood prompt texts (nakami wale nahi). */
    fun scanCompletedPromptsByContent(): Set<String> {
        val completed = mutableSetOf<String>()
        for (file in batchFiles()) {
            try {
                for (line in file.readLines(Charsets.UTF_8)) {
                    val element = parseJsonOrNull(line.trim()) as? JsonObject ?: continue
                    val failed = (element["failed"] as? JsonPrimitive)
                        ?.let { !it.isString && it.content == "true" } ?: false
                    if (failed) continue
                    val text = TrajectoryStats.entryPromptText(element)
                    if (text.isNotEmpty()) completed.add(text)
                }
            } catch (e: Exception) {
                loadWarnings.add("Error reading ${file.name}: ${e.message}")
            }
        }
        return completed
    }

    // ── Ek prompt (asal `_process_single_prompt` + worker ka hissa) ──

    private sealed interface PromptOutcome {
        data class Row(val row: JsonObject) : PromptOutcome
        data class Tombstone(val row: JsonObject) : PromptOutcome
        object Failed : PromptOutcome
    }

    private suspend fun processPrompt(
        promptIndex: Int,
        entry: JsonObject,
        batchNum: Int,
        totals: Totals
    ): PromptOutcome {
        val prompt = (entry["prompt"] as? JsonPrimitive)?.contentOrNull ?: ""
        val outcome = try {
            agentRunner.run(prompt, "task_$promptIndex", maxIterations)
        } catch (e: Exception) {
            return PromptOutcome.Failed
        }
        val toolStats = TrajectoryStats.extractToolStats(outcome.messages)
        val reasoningStats = TrajectoryStats.extractReasoningStats(outcome.messages)
        val trajectory = TrajectoryFormat.convert(outcome.messages, prompt, outcome.toolsJson)

        if (discardNoReasoning && !reasoningStats.hasAnyReasoning) {
            // Asal tombstone (#93527): resume content-scan ise poora
            // mana leta hai, merge use trajectories se bahar rakhta hai.
            return PromptOutcome.Tombstone(buildJsonObject {
                put("prompt_index", promptIndex)
                put("discarded", "no_reasoning")
                put("prompt", TrajectoryStats.entryPromptText(entry))
            })
        }
        // Asal worker feke hue sample ke aankde kul me NAHI jodta
        // (discard wala `continue` merge se pehle aata hai).
        totals.merge(toolStats, reasoningStats)
        val errorCounts = toolStats.mapValues { it.value.failure }
        val row = buildJsonObject {
            put("prompt_index", promptIndex)
            put("conversations", buildJsonArray {
                for (turn in trajectory) add(turn.toJson())
            })
            put("metadata", buildJsonObject {
                put("batch_num", batchNum)
                put("timestamp", nowIso())
                if (modelLabel != null) put("model", modelLabel)
            })
            put("completed", outcome.completed)
            put("partial", outcome.partial)
            put("api_calls", outcome.apiCalls)
            put("toolsets_used", buildJsonArray {
                for (toolset in outcome.toolsetsUsed) add(JsonPrimitive(toolset))
            })
            put("tool_stats", toolStatsJson(TrajectoryStats.normalizeToolStats(toolStats, knownTools)))
            put(
                "tool_error_counts",
                buildJsonObject {
                    for ((tool, count) in TrajectoryStats.normalizeToolErrorCounts(errorCounts, knownTools)) {
                        put(tool, count)
                    }
                }
            )
        }
        return PromptOutcome.Row(row)
    }

    private fun toolStatsJson(stats: Map<String, TrajectoryStats.ToolStat>): JsonObject =
        buildJsonObject {
            for ((tool, stat) in stats) {
                put(tool, buildJsonObject {
                    put("count", stat.count)
                    put("success", stat.success)
                    put("failure", stat.failure)
                })
            }
        }

    /** Batch files ki ek line jodna — asal `_append_jsonl` (fsync ke saath). */
    private fun appendJsonl(path: File, row: JsonObject) {
        FileOutputStream(path, true).use { out ->
            out.write((pyJsonDumps(row) + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    private class Totals {
        val toolStats: MutableMap<String, TrajectoryStats.ToolStat> = LinkedHashMap()
        var totalAssistantTurns: Int = 0
        var turnsWithReasoning: Int = 0
        var turnsWithoutReasoning: Int = 0

        fun merge(stats: Map<String, TrajectoryStats.ToolStat>, reasoning: TrajectoryStats.ReasoningStats) {
            TrajectoryStats.mergeToolStats(toolStats, stats)
            totalAssistantTurns += reasoning.totalAssistantTurns
            turnsWithReasoning += reasoning.turnsWithReasoning
            turnsWithoutReasoning += reasoning.turnsWithoutReasoning
        }

        fun reasoningJson(): JsonObject = buildJsonObject {
            put("total_assistant_turns", totalAssistantTurns)
            put("turns_with_reasoning", turnsWithReasoning)
            put("turns_without_reasoning", turnsWithoutReasoning)
        }
    }

    // ── Merge (asal `_combine_batch_files`) ───────────────────────────

    /** Saari batch files ko `trajectories.jsonl` me jodo; (kept, filesFound) lautao. */
    fun combineBatchFiles(): Pair<Int, Int> {
        val files = batchFiles()
        val combined = File(outputDir, "trajectories.jsonl")
        var totalEntries = 0
        var filtered = 0
        var tombstones = 0
        combined.bufferedWriter(Charsets.UTF_8).use { out ->
            for (file in files) {
                for (line in file.readLines(Charsets.UTF_8)) {
                    if (line.isBlank()) continue
                    totalEntries++
                    val element = parseJsonOrNull(line.trim())
                    if (element !is JsonObject) {
                        filtered++
                        continue
                    }
                    val discarded = element["discarded"]
                    if (discarded != null && discarded !is kotlinx.serialization.json.JsonNull &&
                        !(discarded is JsonPrimitive && discarded.content == "false")
                    ) {
                        tombstones++
                        continue
                    }
                    if (knownTools.isNotEmpty()) {
                        val statsObj = element["tool_stats"] as? JsonObject
                        val invalid = statsObj?.keys?.filter { it !in knownTools } ?: emptyList()
                        if (invalid.isNotEmpty()) {
                            filtered++
                            continue
                        }
                    }
                    out.write(line)
                    out.write("\n")
                }
            }
        }
        return (totalEntries - filtered - tombstones) to files.size
    }

    // ── Poora run (asal `run`) ────────────────────────────────────────

    suspend fun run(resume: Boolean = false): BatchRunResult {
        val startNano = nanoTime()
        val checkpoint = loadCheckpoint()
        var workEntries = entries
        var resumeSkipped = 0
        if (resume) {
            val completedTexts = scanCompletedPromptsByContent()
            if (completedTexts.isNotEmpty()) {
                val filtered = workEntries.filter { (idx, entry) ->
                    val text = TrajectoryStats.entryPromptText(entry)
                    val done = text.isNotEmpty() && text in completedTexts
                    if (done) resumeSkipped++
                    !done
                }
                if (filtered.isEmpty()) {
                    return BatchRunResult(
                        processed = 0,
                        skipped = resumeSkipped,
                        discardedNoReasoning = 0,
                        keptTrajectories = 0,
                        batchFilesFound = batchFiles().size,
                        totalPrompts = entries.size,
                        durationSeconds = 0.0,
                        alreadyComplete = true,
                        outputDir = outputDir,
                        toolStats = emptyMap(),
                        reasoningStats = TrajectoryStats.ReasoningStats(0, 0, 0, false),
                        summaryText = "All prompts have already been processed!"
                    )
                }
                workEntries = filtered
            }
        }

        val totals = Totals()
        var processed = 0
        var skipped = resumeSkipped
        var discarded = 0
        val batches = workEntries.chunked(batchSize)
        for ((batchNum, batch) in batches.withIndex()) {
            val batchFile = File(outputDir, "batch_$batchNum.jsonl")
            var batchProcessed = 0
            var batchSkipped = 0
            var batchDiscarded = 0
            for ((promptIndex, entry) in batch) {
                if (promptIndex in checkpoint.completedPrompts) {
                    batchSkipped++
                    continue
                }
                batchProcessed++
                when (val result = processPrompt(promptIndex, entry, batchNum, totals)) {
                    is PromptOutcome.Row -> {
                        appendJsonl(batchFile, result.row)
                        checkpoint.completedPrompts.add(promptIndex)
                    }
                    is PromptOutcome.Tombstone -> {
                        appendJsonl(batchFile, result.row)
                        checkpoint.completedPrompts.add(promptIndex)
                        batchDiscarded++
                    }
                    PromptOutcome.Failed -> {
                        // Asal: nakam prompt batch file me nahi jata —
                        // resume par dobara koshish hoti hai.
                    }
                }
            }
            processed += batchProcessed
            skipped += batchSkipped
            discarded += batchDiscarded
            checkpoint.batchStats[batchNum.toString()] = buildJsonObject {
                put("processed", batchProcessed)
                put("skipped", batchSkipped)
                put("discarded_no_reasoning", batchDiscarded)
            }
            try {
                saveCheckpoint(checkpoint)
            } catch (e: Exception) {
                loadWarnings.add("Failed to save checkpoint: ${e.message}")
            }
        }

        val (kept, filesFound) = combineBatchFiles()
        val durationSeconds = round(((nanoTime() - startNano) / 1_000_000_000.0) * 100) / 100
        val reasoningStats = TrajectoryStats.ReasoningStats(
            totals.totalAssistantTurns, totals.turnsWithReasoning,
            totals.turnsWithoutReasoning, totals.turnsWithReasoning > 0
        )
        val statistics = buildJsonObject {
            put("run_name", runName)
            put("distribution", distribution)
            put("total_prompts", entries.size)
            put("total_batches", batches.size)
            put("batch_size", batchSize)
            if (modelLabel != null) put("model", modelLabel)
            put("completed_at", nowIso())
            put("duration_seconds", durationSeconds)
            put("tool_statistics", toolStatsJson(totals.toolStats))
            put("reasoning_statistics", totals.reasoningJson())
            put("discarded_no_reasoning", discarded)
        }
        statsFile.writeText(
            kotlinx.serialization.json.Json { prettyPrint = true }
                .encodeToString(JsonElement.serializer(), statistics),
            Charsets.UTF_8
        )
        val summary = buildSummary(
            processed, kept, filesFound, durationSeconds,
            totals, reasoningStats, discarded
        )
        return BatchRunResult(
            processed = processed,
            skipped = skipped,
            discardedNoReasoning = discarded,
            keptTrajectories = kept,
            batchFilesFound = filesFound,
            totalPrompts = entries.size,
            durationSeconds = durationSeconds,
            alreadyComplete = false,
            outputDir = outputDir,
            toolStats = totals.toolStats,
            reasoningStats = reasoningStats,
            summaryText = summary
        )
    }

    /** Safalta dar ke saath tool aankde (asal `_print_summary` ki table). */
    fun successRate(stat: TrajectoryStats.ToolStat): Double {
        val total = stat.success + stat.failure
        return if (total > 0) round(stat.success.toDouble() / total * 100 * 100) / 100 else 0.0
    }

    /** Asal `_print_summary` ka saar path. */
    private fun buildSummary(
        processed: Int,
        kept: Int,
        filesFound: Int,
        durationSeconds: Double,
        totals: Totals,
        reasoningStats: TrajectoryStats.ReasoningStats,
        discarded: Int
    ): String {
        val sb = StringBuilder()
        sb.append("BATCH PROCESSING COMPLETE\n")
        sb.append("Prompts processed this run: $processed\n")
        sb.append("Total trajectories in merged file: $kept\n")
        sb.append("Total batch files merged: $filesFound\n")
        sb.append("Total duration: ${durationSeconds}s\n")
        sb.append("\nTool Usage Statistics:\n")
        if (totals.toolStats.isNotEmpty()) {
            val sorted = totals.toolStats.entries.sortedByDescending { it.value.count }
            for ((name, stat) in sorted) {
                sb.append("$name count=${stat.count} success=${stat.success} failure=${stat.failure} success_rate=${successRate(stat)}%\n")
            }
        } else {
            sb.append("No tool calls were made during this run.\n")
        }
        sb.append("\nReasoning Coverage:\n")
        if (reasoningStats.totalAssistantTurns > 0) {
            val pctWith = round(reasoningStats.turnsWithReasoning.toDouble() / reasoningStats.totalAssistantTurns * 100 * 10) / 10
            val pctWithout = round(reasoningStats.turnsWithoutReasoning.toDouble() / reasoningStats.totalAssistantTurns * 100 * 10) / 10
            sb.append("Total assistant turns: ${reasoningStats.totalAssistantTurns}\n")
            sb.append("With reasoning: ${reasoningStats.turnsWithReasoning} ($pctWith%)\n")
            sb.append("Without reasoning: ${reasoningStats.turnsWithoutReasoning} ($pctWithout%)\n")
        } else {
            sb.append("No assistant turns recorded.\n")
        }
        if (discarded > 0) {
            sb.append("Samples discarded (zero reasoning): $discarded\n")
        }
        sb.append("\nResults saved to: $outputDir\n")
        sb.append("- Trajectories: trajectories.jsonl (combined)\n")
        sb.append("- Individual batches: batch_N.jsonl (for debugging)\n")
        sb.append("- Statistics: statistics.json\n")
        sb.append("- Checkpoint: checkpoint.json")
        return sb.toString()
    }
}
