package com.hermes.agent.agent.eval

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import kotlin.math.round

/**
 * Eval suites ka Android roop — PARITY_LIST §15.
 *
 * Asal roop: `evals/` folder — woh ek bada framework nahi, balki
 * chhote-chhote probe/benchmark scripts ka sangrah hai. Unme saajha
 * dhancha yahi hai (khaas taur par `evals/toolperf_abeval/ab_eval.py`):
 * naam-daar tasks ki battery, har task ko agent se chalwana, aur
 * har run ko in aankdon se napna — kaam bana ya nahi (success),
 * kitne LLM calls, kitne tool calls, kitni tool galtiya, tool
 * jawabon ka aakaar, aur samay. Natije resume-safe tarike se
 * `meta.jsonl` me judte rehte hain.
 *
 * Android roop: ek suite file (JSONL) jisme har line ek task hai —
 * `id`, `prompt`, aur ummeed (`expect_contains` / `expect_regex` /
 * `expect_exact`; kuch na ho toh sirf completion dekha jata hai,
 * bilkul asal probes ki "task success" wali kasauti). Scoring
 * `TrajectoryStats` se wohi tool ginati nikaalta hai jo batch
 * runner nikaalta hai. Koi nakli score NAHI — jo run hua, wohi
 * napaa gaya; agent na chale toh task nakam darj hota hai, wajah
 * ke saath.
 */

/** Ek task se ummeed — asal probes ki safalta-kasautiya. */
sealed interface Expectation {
    /** Aakhri jawab me yeh path hona chahiye. */
    data class Contains(val text: String, val ignoreCase: Boolean = false) : Expectation

    /** Aakhri jawab is regex se milna chahiye. */
    data class RegexMatch(val pattern: String) : Expectation

    /** Aakhri jawab (kinare kaat kar) bilkul yahi hona chahiye. */
    data class Exact(val text: String) : Expectation

    /** Sirf itna ki agent ne kaam poora kiya (asal task success). */
    data object CompletedOnly : Expectation
}

/** Suite ka ek task. */
data class EvalTask(
    val id: String,
    val prompt: String,
    val expectation: Expectation = Expectation.CompletedOnly,
    val tags: List<String> = emptyList()
)

/** Suite file padhna — JSONL, har line ek task. */
object EvalSuiteLoader {

    /**
     * Kharab lines chhod di jati hain (chetaavni `warnings` me).
     * Line ke kshetra: `id` (na ho toh `task_N`), `prompt` ya
     * `task`, aur ummeed wale kshetra upar likhe hue.
     */
    fun load(file: File, warnings: MutableList<String> = mutableListOf()): List<EvalTask> {
        if (!file.exists()) throw java.io.FileNotFoundException("Eval suite file not found: $file")
        val tasks = mutableListOf<EvalTask>()
        file.readLines(Charsets.UTF_8).forEachIndexed { idx, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEachIndexed
            val obj = parseJsonOrNull(line) as? JsonObject
            if (obj == null) {
                warnings.add("Invalid JSON on line ${idx + 1}")
                return@forEachIndexed
            }
            val prompt = ((obj["prompt"] as? JsonPrimitive)?.contentOrNull)
                ?: ((obj["task"] as? JsonPrimitive)?.contentOrNull)
            if (prompt.isNullOrBlank()) {
                warnings.add("Line ${idx + 1} missing 'prompt' field, skipping")
                return@forEachIndexed
            }
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["name"] as? JsonPrimitive)?.contentOrNull
                ?: "task_${tasks.size}"
            val expectation = when {
                obj["expect_exact"] is JsonPrimitive ->
                    Expectation.Exact((obj["expect_exact"] as JsonPrimitive).content)
                obj["expect_regex"] is JsonPrimitive ->
                    Expectation.RegexMatch((obj["expect_regex"] as JsonPrimitive).content)
                obj["expect_contains"] is JsonPrimitive -> Expectation.Contains(
                    (obj["expect_contains"] as JsonPrimitive).content,
                    ignoreCase = ((obj["expect_ignore_case"] as? JsonPrimitive)?.contentOrNull == "true")
                )
                else -> Expectation.CompletedOnly
            }
            val tags = (obj["tags"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            } ?: emptyList()
            tasks.add(EvalTask(id, prompt, expectation, tags))
        }
        return tasks
    }
}

/** Ek task ke run ka napaa hua natija (asal ab_eval ke metrics). */
data class EvalCaseResult(
    val taskId: String,
    val success: Boolean,
    /** Nakami ki wajah (safal ho toh khaali). */
    val reason: String,
    val llmCalls: Int,
    val toolCalls: Int,
    val toolErrors: Int,
    /** Tool jawabon ka kul aakaar (akshar) — asal trace bytes ka phone-paryapt nap. */
    val toolResultChars: Int,
    val durationMs: Long,
    val finalText: String
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("task", taskId)
        put("success", success)
        if (reason.isNotEmpty()) put("reason", reason)
        put("llm_calls", llmCalls)
        put("tool_calls", toolCalls)
        put("tool_errors", toolErrors)
        put("tool_result_chars", toolResultChars)
        put("duration_ms", durationMs)
        put("final_text", finalText)
    }
}

/** Poori suite ki report — summary + har task ka natija. */
data class EvalReport(
    val results: List<EvalCaseResult>,
    val modelLabel: String? = null
) {
    val total: Int get() = results.size
    val passed: Int get() = results.count { it.success }
    val passRate: Double
        get() = if (total > 0) round(passed.toDouble() / total * 100 * 100) / 100 else 0.0
    val totalToolErrors: Int get() = results.sumOf { it.toolErrors }
    val totalDurationMs: Long get() = results.sumOf { it.durationMs }

    fun toJson(): JsonObject = buildJsonObject {
        put("summary", buildJsonObject {
            put("total", total)
            put("passed", passed)
            put("pass_rate", passRate)
            put("total_tool_errors", totalToolErrors)
            put("total_duration_ms", totalDurationMs)
            if (modelLabel != null) put("model", modelLabel)
        })
        put("results", buildJsonArray {
            for (result in results) add(result.toJson())
        })
    }

    /** Asal report jaisa saar path. */
    fun summaryText(): String {
        val sb = StringBuilder()
        sb.append("EVAL REPORT: $passed/$total passed ($passRate%)\n")
        for (result in results) {
            val mark = if (result.success) "PASS" else "FAIL"
            sb.append("[$mark] ${result.taskId} llm_calls=${result.llmCalls} tool_calls=${result.toolCalls} tool_errors=${result.toolErrors} duration_ms=${result.durationMs}")
            if (result.reason.isNotEmpty()) sb.append(" — ${result.reason}")
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }
}

/**
 * Suite chalane wala. Agent `AgentRunner` seam se chalta hai —
 * wohi seam jo batch runner istemal karta hai, taaki dono ki
 * nap-jokh ek jaisi rahe.
 */
class EvalRunner(
    private val agentRunner: AgentRunner,
    private val modelLabel: String? = null,
    private val nanoTime: () -> Long = System::nanoTime
) {

    suspend fun runSuite(tasks: List<EvalTask>, maxIterations: Int = 10): EvalReport {
        val results = mutableListOf<EvalCaseResult>()
        for (task in tasks) {
            results.add(runTask(task, maxIterations))
        }
        return EvalReport(results, modelLabel)
    }

    suspend fun runTask(task: EvalTask, maxIterations: Int = 10): EvalCaseResult {
        val start = nanoTime()
        val outcome = try {
            agentRunner.run(task.prompt, "eval_${task.id}", maxIterations)
        } catch (e: Exception) {
            return EvalCaseResult(
                taskId = task.id,
                success = false,
                reason = "agent run failed: ${e.message ?: e.javaClass.simpleName}",
                llmCalls = 0,
                toolCalls = 0,
                toolErrors = 0,
                toolResultChars = 0,
                durationMs = (nanoTime() - start) / 1_000_000,
                finalText = ""
            )
        }
        val durationMs = (nanoTime() - start) / 1_000_000
        val toolStats = TrajectoryStats.extractToolStats(outcome.messages)
        val finalText = outcome.messages
            .lastOrNull { it.role == "assistant" && it.toolCalls.isEmpty() }
            ?.content
            ?: outcome.messages.lastOrNull { it.role == "assistant" }?.content
            ?: ""
        val (success, reason) = score(task.expectation, outcome.completed, finalText)
        return EvalCaseResult(
            taskId = task.id,
            success = success,
            reason = reason,
            llmCalls = outcome.apiCalls,
            toolCalls = toolStats.values.sumOf { it.count },
            toolErrors = toolStats.values.sumOf { it.failure },
            toolResultChars = outcome.messages
                .filter { it.role == "tool" }
                .sumOf { it.content?.length ?: 0 },
            durationMs = durationMs,
            finalText = finalText
        )
    }

    /** Ummeed ki kasauti — (safal?, nakami ki wajah). */
    fun score(expectation: Expectation, completed: Boolean, finalText: String): Pair<Boolean, String> {
        return when (expectation) {
            is Expectation.Contains -> {
                val found = if (expectation.ignoreCase) {
                    finalText.contains(expectation.text, ignoreCase = true)
                } else {
                    finalText.contains(expectation.text)
                }
                if (found) true to "" else false to "expected output to contain: ${expectation.text}"
            }
            is Expectation.RegexMatch -> {
                val regex = try {
                    Regex(expectation.pattern)
                } catch (e: Exception) {
                    return false to "invalid expect_regex: ${e.message}"
                }
                if (regex.containsMatchIn(finalText)) true to ""
                else false to "expected output to match regex: ${expectation.pattern}"
            }
            is Expectation.Exact ->
                if (finalText.trim() == expectation.text.trim()) true to ""
                else false to "expected exact output: ${expectation.text}"
            Expectation.CompletedOnly ->
                if (completed) true to "" else false to "agent did not complete the task"
        }
    }
}
