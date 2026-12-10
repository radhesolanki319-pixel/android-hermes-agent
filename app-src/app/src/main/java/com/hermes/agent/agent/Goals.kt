package com.hermes.agent.agent

import android.content.Context
import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.tools.BackgroundProcess
import com.hermes.agent.tools.ProcessRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Goals system — PARITY_LIST §1 (asal line: "Goals system
 * (`/goal`, subgoal, heartbeat — `hermes_cli/goals.py`)").
 *
 * Asal roop: `hermes_cli/goals.py` (is fork me module wahi hai;
 * parity list ka `agent/goals.py` naam purana hai) + uska command
 * parser `hermes_cli/goal_command.py` + gateway ka subgoal handler
 * (`gateway/slash_commands_goals.py`). Ek goal = free-form lakshya
 * jo session ke kai turns tak active rehta hai ("Ralph loop"):
 * har turn ke baad ek judge model call faisla karti hai — done /
 * blocked / continue / wait — aur continue par continuation prompt
 * agle turn ke user message ke roop me jata hai (system prompt
 * kabhi nahi badalta — prompt caching salamat).
 *
 * Android roop ke faisle (saaf likhe):
 * - **Persistence:** asal SessionDB `state_meta` me
 *   `goal:<session_id>` key par JSON rakhta hai. Is app ke
 *   SessionDB me state_meta table NAHI hai aur v1 Room schema
 *   chhedna mana hai, isliye [GoalStore] CronStore wale pattern
 *   par hai — `filesDir/goals/goals.json`, Mutex + atomic rename.
 *   GoalState ka JSON aakaar Python ke `asdict` jaisa hi hai
 *   (snake_case keys), taaki dono ka data ek dusre ko samajh aaye.
 * - **Judge ki route:** turn ke apne [ResolvedCall] se — §1
 *   auxiliary layer ka `goal_judge` task ([AuxTask.GOAL_JUDGE]):
 *   user ne us task ke liye auxiliary model configure kiya ho toh
 *   sirf model badalta hai; warna session ka apna chuna model.
 *   **Koi default model kabhi set nahi hota, koi key hardcode
 *   nahi hai** — key hamesha Settings/Keystore wali resolved
 *   call se aati hai (asal `auxiliary.goal_judge` config ka
 *   Android roop; uske provider/key wale hisse yaha route nahi
 *   badalte — AuxiliaryModels wali wahi suraksha seema).
 * - **Quality gates:** asal shell commands hain jo judge se
 *   pehle chalte hain. Android par app ka apna shell hai
 *   (`/system/bin/sh`, TerminalTool wala), isliye [ShellGateRunner]
 *   wahi chalata hai; cwd = app ka filesDir (Android par session
 *   workspace jaisi cheez nahi hoti — asal `_gate_workspace` ka
 *   refusal path isliye yaha nahi hai).
 * - **Wait barriers:** pid/session asal `process_registry` ke
 *   background processes hain — yaha [ProcessRegistry] ke apne
 *   sessions (app ke bahar ke pid is app me dikhte hi nahi,
 *   isliye barrier sirf registry wale pid/session par lagta hai;
 *   na mile toh `wait_on` asal ki tarah saaf galti deta hai).
 * - **Judge fail-open:** parse/transport galti par verdict
 *   `continue` — asal jaisa; ginati alag rakhi hai taaki tuta
 *   judge poora budget na khaye (auto-pause).
 *
 * Seema (saaf likhi):
 * - Gateway wala goal heartbeat/drain (`gateway/run_goals.py`) —
 *   jo parked goals ko samay par dobara jagata hai — yaha NAHI
 *   hai; woh gateway surface (§8) ka driver hai, yeh component
 *   wahi hai jise woh bulayega. `/heartbeat` aur `/loop` asal me
 *   alag managers hain (`hermes_cli/heartbeat.py` aadi) — goals
 *   ka hissa nahi.
 * - Judge ke `timeout`/`max_tokens` asal `auxiliary.goal_judge`
 *   config se aate hain; Android par woh config keys abhi nahi
 *   hain (§4 config surface), isliye module constants chalte
 *   hain (30s / 4096 — asal defaults hu-ba-hu).
 * - Auto-pause ke sandesh asal config.yaml ki taraf ishara karte
 *   hain; yaha wohi sandesh Settings ke auxiliary model ki taraf
 *   mod diya gaya hai (Android par config.yaml hai hi nahi).
 */

// ── Constants (asal goals.py ke defaults, hu-ba-hu) ─────────────────

const val GOAL_DEFAULT_MAX_TURNS = 20
const val GOAL_DEFAULT_JUDGE_TIMEOUT_SECONDS = 30.0
const val GOAL_DEFAULT_JUDGE_MAX_TOKENS = 4096
private const val JUDGE_RESPONSE_SNIPPET_CHARS = 4000
const val GOAL_DEFAULT_MAX_CONSECUTIVE_PARSE_FAILURES = 3
const val GOAL_DEFAULT_MAX_CONSECUTIVE_TRANSPORT_FAILURES = 5
const val GOAL_DEFAULT_GATE_TIMEOUT_SECONDS = 300
const val GOAL_DEFAULT_GATE_MAX_RETRIES = 3
private const val MAX_BARRIER_WAIT_SECONDS = 30 * 60
private const val GATE_OUTPUT_TAIL_CHARS = 3000

private fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0

private fun truncateText(text: String?, limit: Int): String {
    if (text.isNullOrEmpty()) return ""
    return if (text.length <= limit) text else text.substring(0, limit) + "… [truncated]"
}

// ── Prompt templates (asal se hu-ba-hu; sirf jagah-bhar badalta hai) ──

private const val CONTINUATION_PROMPT_TEMPLATE =
    "[Continuing toward your standing goal]\n" +
        "Goal: {goal}\n\n" +
        "Continue working toward this goal. Take the next concrete step. " +
        "If you believe the goal is complete, state so explicitly and stop. " +
        "If you are blocked and need input from the user, say so clearly and stop."

private const val CONTINUATION_PROMPT_WITH_CONTRACT_TEMPLATE =
    "[Continuing toward your standing goal]\n" +
        "Goal: {goal}\n\n" +
        "Completion contract:\n" +
        "{contract_block}\n\n" +
        "Continue working toward the outcome above. Take the next concrete step. " +
        "Stay within the stated boundaries and do not violate the constraints. " +
        "Before claiming the goal is done, satisfy the Verification criterion and " +
        "show the concrete evidence (command output, file contents, test result). " +
        "If you hit the stated stop condition or are otherwise blocked and need " +
        "user input, say so clearly and stop."

private const val CONTINUATION_PROMPT_WITH_SUBGOALS_TEMPLATE =
    "[Continuing toward your standing goal]\n" +
        "Goal: {goal}\n\n" +
        "Additional criteria the user added mid-loop:\n" +
        "{subgoals_block}\n\n" +
        "Continue working toward the goal AND all additional criteria. Take " +
        "the next concrete step. If you believe the goal and every " +
        "additional criterion are complete, state so explicitly and stop. " +
        "If you are blocked and need input from the user, say so clearly " +
        "and stop."

private const val CONTINUATION_PROMPT_GATE_FAILED_TEMPLATE =
    "[Continuing toward your standing goal — a quality gate failed]\n" +
        "Goal: {goal}\n\n" +
        "The quality gate command below must pass before this goal can be " +
        "declared done, and it just failed (attempt {attempt}/{max_retries}):\n" +
        "  \$ {command}\n" +
        "Exit code: {exit_code}\n" +
        "Output (tail):\n" +
        "```\n" +
        "{output}\n" +
        "```\n\n" +
        "Fix the underlying problem so this gate passes, then re-run it to " +
        "confirm. Do not declare the goal complete while any gate fails. If the " +
        "gate itself is wrong or cannot pass, say so clearly and stop."

private val JUDGE_SYSTEM_PROMPT =
    "You are a strict judge evaluating whether an autonomous agent has " +
        "achieved a user's stated goal. You receive the goal text, the agent's " +
        "most recent response, and — when present — a list of background " +
        "processes the agent has running. Decide one of four verdicts.\n\n" +
        "DONE — the goal is fully satisfied:\n" +
        "- The response explicitly confirms the goal was completed, OR\n" +
        "- The response clearly shows the final deliverable was produced.\n" +
        "DONE requires the deliverable to actually exist. If the response only " +
        "explains why the goal cannot be reached, the verdict is BLOCKED, not " +
        "DONE.\n\n" +
        "BLOCKED — the goal cannot be satisfied as stated:\n" +
        "- The response explains the goal is genuinely unachievable (impossible, " +
        "out of scope, no valid path to the deliverable), or refuses to " +
        "fabricate a deliverable that cannot exist, OR\n" +
        "- The response explains progress is blocked and the next step needs " +
        "user input to proceed.\n" +
        "Return BLOCKED with the reason describing what is blocking. BLOCKED is " +
        "a refusal, not a completion — never return BLOCKED for a goal that " +
        "was achieved.\n" +
        "When the block is an error the agent hit (an HTTP status, an API, " +
        "sign-in or token failure), quote the error text verbatim in the reason " +
        "and attribute it only to a provider, service or credential the response " +
        "itself names. Never infer one the response does not name — an unnamed " +
        "401 belongs to the model provider the agent was calling, not to some " +
        "other service's token.\n\n" +
        "WAIT — the goal is NOT done, but the next step is to wait for async " +
        "work to finish rather than act again. Choose this ONLY when the agent's " +
        "progress is genuinely gated on something running on its own:\n" +
        "- A background process listed below is still running AND the response " +
        "shows the agent is waiting on its result (e.g. a CI poller, build, " +
        "test run, deploy). If the process has a session id, return it in " +
        "``wait_on_session`` — that releases when the process exits OR its " +
        "watch_patterns trigger fires (use this for a long-lived watcher that " +
        "signals mid-run and may never exit). Otherwise return its pid in " +
        "``wait_on_pid`` (releases on exit only).\n" +
        "- The agent says it is rate-limited / backing off / must wait a fixed " +
        "period — return seconds in ``wait_for_seconds``.\n" +
        "- The agent has delegated subagents still running (stated below as " +
        "active delegations) and the response says it is waiting on them with " +
        "nothing else dispatchable — return ``wait_for_seconds`` between 600 and " +
        "1800. Their results wake the agent on their own; re-poking it now only " +
        "produces a status recap.\n" +
        "Picking WAIT parks the loop without burning a turn; it resumes " +
        "automatically when the pid exits or the time elapses. Do NOT pick WAIT " +
        "just because work remains — only when re-poking now would be pure " +
        "busy-work because the agent can't progress until the async thing " +
        "finishes.\n\n" +
        "CONTINUE — not done, and there is a concrete next step the agent can " +
        "take right now. This is the default when in doubt.\n\n" +
        "Reply ONLY with a single JSON object on one line. Shapes:\n" +
        "{\"verdict\": \"done\", \"reason\": \"<one sentence>\"}\n" +
        "{\"verdict\": \"blocked\", \"reason\": \"<one sentence>\"}\n" +
        "{\"verdict\": \"continue\", \"reason\": \"<one sentence>\"}\n" +
        "{\"verdict\": \"wait\", \"wait_on_session\": \"<id>\", \"reason\": \"<one sentence>\"}\n" +
        "{\"verdict\": \"wait\", \"wait_on_pid\": <int>, \"reason\": \"<one sentence>\"}\n" +
        "{\"verdict\": \"wait\", \"wait_for_seconds\": <int>, \"reason\": \"<one sentence>\"}\n" +
        "The legacy shape {\"done\": <true|false>, \"reason\": \"...\"} is still " +
        "accepted (true=done, false=continue)."

private const val JUDGE_DELEGATIONS_BLOCK_TEMPLATE =
    "Active delegations: the agent has {count} delegated subagent batch(es) still running; " +
        "their results are delivered to it automatically when they finish.\n\n"

private const val JUDGE_BACKGROUND_BLOCK_TEMPLATE =
    "Background processes the agent currently has running (it may be waiting " +
        "on one of these):\n{background_lines}\n\n"

private const val JUDGE_USER_PROMPT_TEMPLATE =
    "Goal:\n{goal}\n\n" +
        "Agent's most recent response:\n{response}\n\n" +
        "{background_block}" +
        "Current time: {current_time}\n\n" +
        "Is the goal satisfied — done, blocked, continue, or wait?"

private const val JUDGE_USER_PROMPT_WITH_SUBGOALS_TEMPLATE =
    "Goal:\n{goal}\n\n" +
        "Additional criteria the user added mid-loop (all must also be " +
        "satisfied for the goal to be DONE):\n{subgoals_block}\n\n" +
        "Agent's most recent response:\n{response}\n\n" +
        "{background_block}" +
        "Current time: {current_time}\n\n" +
        "Decision: For each numbered criterion above, find concrete " +
        "evidence in the agent's response that the criterion is " +
        "satisfied. Do not accept generic phrases like 'all requirements " +
        "met' or 'implying it was done' — require specific evidence (a " +
        "file contents excerpt, an output line, a command result). If " +
        "ANY criterion lacks specific evidence in the response, the goal " +
        "is NOT done — return CONTINUE (or WAIT if blocked on a listed " +
        "background process).\n\n" +
        "Is the goal AND every additional criterion satisfied?"

private const val JUDGE_USER_PROMPT_WITH_CONTRACT_TEMPLATE =
    "Goal:\n{goal}\n\n" +
        "Completion contract (the authoritative definition of done):\n" +
        "{contract_block}\n\n" +
        "Agent's most recent response:\n{response}\n\n" +
        "{background_block}" +
        "Current time: {current_time}\n\n" +
        "Decision rules:\n" +
        "- The goal is DONE only when the Verification criterion is satisfied AND " +
        "the response shows concrete evidence of it (a command result, file " +
        "contents excerpt, test/benchmark output) — not a claim like 'done' or " +
        "'all tests pass' without evidence.\n" +
        "- If any stated Constraint was violated, the goal is NOT done — CONTINUE.\n" +
        "- If the response shows the agent is waiting on a listed background " +
        "process to satisfy the Verification criterion (e.g. CI is the " +
        "verification and it's still running), return WAIT on that process " +
        "instead of re-poking — re-poking now would be pure busy-work.\n" +
        "- If the response explains the work is genuinely unachievable or hits " +
        "the stated Stop condition and needs user input, the goal is NOT done — " +
        "return BLOCKED with the reason describing the block.\n" +
        "- Otherwise the goal is NOT done — CONTINUE.\n\n" +
        "Is the goal satisfied per its completion contract — done, blocked, continue, or wait?"

private val DRAFT_CONTRACT_SYSTEM_PROMPT =
    "You turn a user's plain-language objective into a structured completion " +
        "contract for an autonomous coding agent. The contract has five fields:\n" +
        "- outcome: the single end state that must be true when done\n" +
        "- verification: the specific test / command / artifact that PROVES the " +
        "outcome (must be concrete and checkable)\n" +
        "- constraints: what must NOT change or regress\n" +
        "- boundaries: which files, dirs, tools, or systems are in scope\n" +
        "- stop_when: the condition under which the agent should stop and ask " +
        "for human input instead of pushing on\n\n" +
        "Infer sensible, specific values from the objective and any project " +
        "context implied by it. Prefer concrete verification (a named test " +
        "command, a build, a benchmark) over vague phrases. Keep each field to " +
        "one or two sentences. If a field genuinely cannot be inferred, use an " +
        "empty string for it.\n\n" +
        "Reply ONLY with a single JSON object on one line:\n" +
        "{\"outcome\": \"...\", \"verification\": \"...\", \"constraints\": \"...\", " +
        "\"boundaries\": \"...\", \"stop_when\": \"...\"}"

/**
 * Template me `{naam}` wali jagah ek hi pass me bharo — asal
 * Python `.format()` jaisa: bhari hui value ke andar `{...}` phir
 * se nahi badalta (goal text me braces ho sakte hain).
 */
private fun fillTemplate(template: String, values: Map<String, String>): String {
    val pattern = Regex("\\{([a-z_]+)\\}")
    return pattern.replace(template) { match ->
        values[match.groupValues[1]] ?: match.value
    }
}

// ── Completion contract (asal GoalContract) ─────────────────────────

val GOAL_CONTRACT_FIELDS = listOf("outcome", "verification", "constraints", "boundaries", "stop_when")

private val GOAL_CONTRACT_LABELS = mapOf(
    "outcome" to "Outcome",
    "verification" to "Verification",
    "constraints" to "Constraints",
    "boundaries" to "Boundaries",
    "stop_when" to "Stop when blocked"
)

private val GOAL_CONTRACT_ALIASES = mapOf(
    "outcome" to "outcome", "goal" to "outcome", "done" to "outcome", "done when" to "outcome",
    "verification" to "verification", "verify" to "verification", "verified by" to "verification",
    "evidence" to "verification", "proof" to "verification",
    "constraints" to "constraints", "constraint" to "constraints", "preserve" to "constraints",
    "must not" to "constraints", "do not change" to "constraints",
    "boundaries" to "boundaries", "boundary" to "boundaries", "scope" to "boundaries",
    "allowed" to "boundaries", "files" to "boundaries",
    "stop when" to "stop_when", "stop_when" to "stop_when", "blocked" to "stop_when",
    "stop if blocked" to "stop_when", "give up when" to "stop_when"
)

/** Optional structured completion contract; khaali fields har jagah chhupte hain. */
@Serializable
data class GoalContract(
    val outcome: String = "",
    val verification: String = "",
    val constraints: String = "",
    val boundaries: String = "",
    @SerialName("stop_when") val stopWhen: String = ""
) {
    fun field(name: String): String = when (name) {
        "outcome" -> outcome
        "verification" -> verification
        "constraints" -> constraints
        "boundaries" -> boundaries
        else -> stopWhen
    }

    fun isEmpty(): Boolean = GOAL_CONTRACT_FIELDS.none { field(it).isNotBlank() }

    /** Label wala block; khaali contract → khaali string. */
    fun renderBlock(): String =
        GOAL_CONTRACT_FIELDS
            .filter { field(it).isNotBlank() }
            .joinToString("\n") { "- ${GOAL_CONTRACT_LABELS[it]}: ${field(it).trim()}" }

    companion object {
        fun fromMap(data: Map<String, String>?): GoalContract {
            if (data == null) return GoalContract()
            fun pick(name: String): String = (data[name] ?: "").trim()
            return GoalContract(
                outcome = pick("outcome"),
                verification = pick("verification"),
                constraints = pick("constraints"),
                boundaries = pick("boundaries"),
                stopWhen = pick("stop_when")
            )
        }
    }
}

/**
 * User ke likhe goal text ko headline + contract me baanto —
 * inline `field: value` wali lines (asal `parse_contract`).
 * Bina `outcome:` wali headline khud hi outcome hai — woh
 * contract block me dohra nahi jati.
 */
fun parseGoalContract(text: String?): Pair<String, GoalContract> {
    if (text.isNullOrEmpty()) return "" to GoalContract()
    val headlineParts = mutableListOf<String>()
    val fields = GOAL_CONTRACT_FIELDS.associateWith { mutableListOf<String>() }
    for (rawLine in text.split("\n")) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        var consumed = false
        val colon = line.indexOf(':')
        if (colon >= 0) {
            val key = GOAL_CONTRACT_ALIASES[line.substring(0, colon).trim().lowercase()]
            val value = line.substring(colon + 1).trim()
            if (key != null && value.isNotEmpty()) {
                fields.getValue(key).add(value)
                consumed = true
            }
        }
        if (!consumed) headlineParts.add(line)
    }
    val contract = GoalContract(
        outcome = fields.getValue("outcome").joinToString(" ").trim(),
        verification = fields.getValue("verification").joinToString(" ").trim(),
        constraints = fields.getValue("constraints").joinToString(" ").trim(),
        boundaries = fields.getValue("boundaries").joinToString(" ").trim(),
        stopWhen = fields.getValue("stop_when").joinToString(" ").trim()
    )
    return headlineParts.joinToString(" ").trim() to contract
}

private fun renderExtraCriteria(subgoals: List<String>): String =
    subgoals.mapIndexed { i, text -> "- Extra criterion ${i + 1}: $text" }.joinToString("\n")

// ── Quality gates (asal GoalGate) ───────────────────────────────────

/** Ek pakki shell command jo judge ke DONE kehne se pehle pass honi chahiye. */
@Serializable
data class GoalGate(
    val command: String,
    @SerialName("timeout_seconds") val timeoutSeconds: Int = GOAL_DEFAULT_GATE_TIMEOUT_SECONDS,
    @SerialName("max_retries") val maxRetries: Int = GOAL_DEFAULT_GATE_MAX_RETRIES,
    val attempts: Int = 0,
    @SerialName("last_exit_code") val lastExitCode: Int? = null,
    @SerialName("last_output_tail") val lastOutputTail: String = ""
)

/** Ek gate chalane ka natija (asal `run_gate` ki tuple). */
data class GateRunResult(
    val passed: Boolean,
    val exitCode: Int,
    val outputTail: String
)

/** Gate chalane wala — asal `run_gate` ka seam (test/wiring ke liye alag rakhne layak). */
fun interface GateRunner {
    suspend fun run(gate: GoalGate): GateRunResult
}

/**
 * Asal gate runner ka Android roop: app ka apna shell
 * (`/system/bin/sh -c`, TerminalTool wala) [cwd] me chalata hai;
 * timeout par process maara jata hai aur exit code -1 banta hai
 * (asal jaisa). Output = stdout+stderr mila kar aakhri 3000 chars.
 */
class ShellGateRunner(private val cwd: File) : GateRunner {

    override suspend fun run(gate: GoalGate): GateRunResult = withContext(Dispatchers.IO) {
        try {
            val proc = ProcessBuilder(SHELL_PATH, "-c", gate.command)
                .directory(cwd)
                .redirectErrorStream(true)
                .start()
            // Output saath-saath padho — pipe bhar jane par process
            // atak jata hai (asal subprocess.run ka communicate()
            // bhi yahi karta hai); sirf waitFor ke baad padhna
            // bade output par deadlock ban jata.
            val outputFuture = java.util.concurrent.CompletableFuture.supplyAsync {
                try {
                    proc.inputStream.readBytes().toString(Charsets.UTF_8)
                } catch (e: Exception) {
                    ""
                }
            }
            val timeoutSeconds = maxOf(1, gate.timeoutSeconds).toLong()
            val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                try {
                    proc.destroyForcibly()
                } catch (ignored: Exception) {
                }
                val out = try {
                    outputFuture.get(2, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    ""
                }
                GateRunResult(
                    false, -1,
                    (out + "\n[gate timed out after ${gate.timeoutSeconds}s]")
                        .takeLast(GATE_OUTPUT_TAIL_CHARS)
                )
            } else {
                val out = try {
                    outputFuture.get(5, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    ""
                }
                val exit = try {
                    proc.exitValue()
                } catch (e: Exception) {
                    -1
                }
                GateRunResult(exit == 0, exit, out.takeLast(GATE_OUTPUT_TAIL_CHARS))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GateRunResult(false, -1, "[gate could not run: ${e::class.simpleName}: ${e.message}]")
        }
    }

    companion object {
        const val SHELL_PATH: String = "/system/bin/sh"
    }
}

// ── Goal state (asal GoalState — JSON aakaar Python jaisa) ──────────

/**
 * Ek session ka goal state. Samay epoch **seconds** (Double) me
 * hai — asal Python ke float jaisa, taaki stored JSON dono taraf
 * ek jaisa rahe.
 */
@Serializable
data class GoalState(
    val goal: String,
    /** active | paused | done | cleared */
    val status: String = STATUS_ACTIVE,
    @SerialName("turns_used") val turnsUsed: Int = 0,
    @SerialName("max_turns") val maxTurns: Int = GOAL_DEFAULT_MAX_TURNS,
    @SerialName("created_at") val createdAt: Double = 0.0,
    @SerialName("last_turn_at") val lastTurnAt: Double = 0.0,
    @SerialName("last_verdict") val lastVerdict: String? = null,
    @SerialName("last_reason") val lastReason: String? = null,
    @SerialName("paused_reason") val pausedReason: String? = null,
    @SerialName("consecutive_parse_failures") val consecutiveParseFailures: Int = 0,
    @SerialName("consecutive_transport_failures") val consecutiveTransportFailures: Int = 0,
    val subgoals: List<String> = emptyList(),
    @SerialName("waiting_on_pid") val waitingOnPid: Long? = null,
    @SerialName("waiting_on_session") val waitingOnSession: String? = null,
    @SerialName("waiting_until") val waitingUntil: Double = 0.0,
    @SerialName("waiting_on_delegations") val waitingOnDelegations: Int = 0,
    @SerialName("waiting_reason") val waitingReason: String? = null,
    @SerialName("waiting_since") val waitingSince: Double = 0.0,
    val contract: GoalContract = GoalContract(),
    val gates: List<GoalGate> = emptyList()
) {
    fun hasContract(): Boolean = !contract.isEmpty()

    /** Numbered `- N. text` block; subgoals na hon toh khaali. */
    fun renderSubgoalsBlock(): String =
        subgoals.mapIndexed { i, text -> "- ${i + 1}. $text" }.joinToString("\n")

    /** Wait barrier ke saare nishan saaf (asal `clear_wait`). */
    fun clearedWait(): GoalState = copy(
        waitingOnPid = null,
        waitingOnSession = null,
        waitingUntil = 0.0,
        waitingOnDelegations = 0,
        waitingReason = null,
        waitingSince = 0.0
    )

    companion object {
        const val STATUS_ACTIVE = "active"
        const val STATUS_PAUSED = "paused"
        const val STATUS_DONE = "done"
        const val STATUS_CLEARED = "cleared"
    }
}

// ── Persistence (asal SessionDB state_meta ka Android roop) ─────────

/**
 * Goals ka store — `filesDir/goals/goals.json` (sessionId →
 * [GoalState] ka map), Mutex + atomic temp/rename (CronStore
 * wala pakka pattern). Asal `load_goal`/`save_goal`/`clear_goal`
 * ke fail-soft niyam: DB na mile toh load null, save chup-chaap
 * chhod diya jata hai — goal kabhi turn ko crash nahi karta.
 */
class GoalStore(
    context: Context,
    goalsDir: File = File(context.filesDir, DIR_NAME)
) {

    private val dir = goalsDir.apply { mkdirs() }
    private val file = File(dir, GOALS_FILE)
    private val lock = Mutex()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    /** Session ka goal, ya null (asal `load_goal`). */
    suspend fun load(sessionId: String): GoalState? {
        if (sessionId.isBlank()) return null
        return lock.withLock { loadAllLocked()[sessionId] }
    }

    /** Goal persist karo (asal `save_goal`). Fail ho toh chup — in-memory state chalta rehta hai. */
    suspend fun save(sessionId: String, state: GoalState) {
        if (sessionId.isBlank()) return
        try {
            lock.withLock {
                val all = loadAllLocked().toMutableMap()
                all[sessionId] = state
                saveAllLocked(all)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Asal save_goal bhi DB galti par sirf log karta hai.
        }
    }

    /** Goal ko cleared nishan ke saath rakho — audit ke liye record rehta hai (asal `clear_goal`). */
    suspend fun clear(sessionId: String) {
        val state = load(sessionId) ?: return
        save(sessionId, state.copy(status = GoalState.STATUS_CLEARED))
    }

    private fun loadAllLocked(): Map<String, GoalState> {
        if (!file.exists()) return emptyMap()
        return try {
            json.decodeFromString<Map<String, GoalState>>(file.readText())
        } catch (e: Exception) {
            // Kharab file — khaali se shuru (CronStore jaisa self-heal);
            // purani file backup naam se rakho taaki data kho na jaye.
            try {
                file.renameTo(File(dir, "$GOALS_FILE.broken-${System.currentTimeMillis()}"))
            } catch (ignored: Exception) {
            }
            emptyMap()
        }
    }

    private fun saveAllLocked(all: Map<String, GoalState>) {
        val tmp = File(dir, "$GOALS_FILE.tmp")
        tmp.writeText(json.encodeToString(all))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val DIR_NAME = "goals"
        const val GOALS_FILE = "goals.json"

        /** Asal state_meta wali key — sirf jaankari ke liye (Android store file-based hai). */
        fun metaKey(sessionId: String): String = "goal:$sessionId"
    }
}

// ── Background processes (judge ke liye snapshot) ───────────────────

/**
 * Judge ko dikhaya jane wala ek background process — asal
 * `process_registry.list_sessions()` wali dict ka saaf roop.
 */
data class GoalBackgroundProcess(
    val pid: Long?,
    val sessionId: String?,
    val command: String,
    val uptimeSeconds: Long?,
    val watchPatterns: List<String> = emptyList(),
    val watchHit: Boolean = false,
    val notifyOnComplete: Boolean = false,
    val outputPreview: String = "",
    /** Abhi chal raha hai (exited wale judge ko nahi dikhte). */
    val running: Boolean = true,
    /**
     * Session barrier abhi bandha hai ya nahi — chal raha hai
     * AUR uska apna trigger (exit ya watch pattern match) abhi
     * fire nahi hua (asal `is_session_waiting`).
     */
    val waiting: Boolean = false
)

/** Background snapshot banane wale — wiring (HermesApp) inhe asal registry se jodta hai. */
object GoalBackgrounds {

    /** [ProcessRegistry] ke zinda sessions ka snapshot (asal `gather_background_processes`). */
    fun fromProcessRegistry(registry: ProcessRegistry): List<GoalBackgroundProcess> {
        val now = System.currentTimeMillis()
        return registry.list()
            .filter { it.isRunning() }
            .map { session: BackgroundProcess ->
                val tail = readOutputTail(session, 120)
                GoalBackgroundProcess(
                    pid = session.pid,
                    sessionId = session.id,
                    command = session.command,
                    uptimeSeconds = maxOf(0L, (now - session.startedAtMs) / 1000L),
                    watchPatterns = session.watchPatterns,
                    watchHit = session.matchedPatterns.isNotEmpty(),
                    notifyOnComplete = session.notifyOnComplete,
                    outputPreview = tail,
                    running = true,
                    waiting = session.watchPatterns.isEmpty() ||
                        session.matchedPatterns.isEmpty()
                )
            }
    }

    /** Log file ki aakhri [chars] characters ki ek-line jhalak (asal `output_preview`). */
    private fun readOutputTail(session: BackgroundProcess, chars: Int): String {
        val text = synchronized(session.fileLock) {
            try {
                if (session.logFile.exists()) session.logFile.readText(Charsets.UTF_8) else ""
            } catch (e: Exception) {
                ""
            }
        }
        val tail = if (text.length > chars) text.substring(text.length - chars) else text
        return tail.replace("\n", " ").trim()
    }
}

// ── Judge (asal judge_goal + _parse_judge_response) ─────────────────

/** Judge ke WAIT faisle ka nishana (asal wait_directive dict ka roop). */
sealed interface GoalWaitDirective {
    data class OnSession(val sessionId: String) : GoalWaitDirective
    data class OnPid(val pid: Long) : GoalWaitDirective
    data class ForSeconds(val seconds: Long) : GoalWaitDirective
}

/**
 * Judge ka natija — asal tuple `(verdict, reason, parse_failed,
 * wait_directive, transport_failed)` ka roop. Verdict: done /
 * blocked / continue / wait / skipped.
 */
data class GoalJudgeOutcome(
    val verdict: String,
    val reason: String,
    val parseFailed: Boolean = false,
    val waitDirective: GoalWaitDirective? = null,
    val transportFailed: Boolean = false
)

/**
 * Goal judge — har turn ke baad session ke apne chune
 * provider/model par ek chhoti call (asal `judge_goal`, jo
 * `auxiliary.goal_judge` task se jati hai). Android route §1
 * auxiliary layer se: [AuxTask.GOAL_JUDGE] ke liye user ka
 * configure kiya model ho toh sirf model badalta hai, warna
 * session ka apna model — **koi default nahi**.
 *
 * Fail-open asal jaisa: judge ki har gadbad `continue` banti
 * hai; parse aur transport galtiya alag ginati me jati hain
 * taaki [GoalManager] tuta judge pehchan kar auto-pause kare.
 */
class GoalJudge(
    private val openAiClient: OpenAiClient,
    private val auxiliaryModels: AuxiliaryModels? = null,
    private val timeoutSeconds: Double = GOAL_DEFAULT_JUDGE_TIMEOUT_SECONDS,
    private val maxTokens: Int = GOAL_DEFAULT_JUDGE_MAX_TOKENS
) {

    /**
     * Judge se poochho: goal poora hua kya? [resolved] = is turn
     * ki session-wali resolved call (provider/base URL/key/model
     * sab usi ke — judge kabhi apni key nahi lata).
     */
    suspend fun judge(
        goal: String,
        lastResponse: String,
        resolved: ResolvedCall,
        subgoals: List<String> = emptyList(),
        backgroundProcesses: List<GoalBackgroundProcess> = emptyList(),
        contract: GoalContract? = null,
        activeDelegations: Int = 0
    ): GoalJudgeOutcome {
        if (goal.isBlank()) return GoalJudgeOutcome("skipped", "empty goal")
        if (lastResponse.isBlank()) {
            return GoalJudgeOutcome("continue", "empty response (nothing to evaluate)")
        }
        val cleanSubgoals = subgoals.map { it.trim() }.filter { it.isNotEmpty() }
        val backgroundBlock = renderBackgroundBlock(backgroundProcesses) +
            if (activeDelegations > 0) {
                fillTemplate(
                    JUDGE_DELEGATIONS_BLOCK_TEMPLATE,
                    mapOf("count" to activeDelegations.toString())
                )
            } else {
                ""
            }
        val common = mapOf(
            "goal" to truncateText(goal, 2000),
            "response" to truncateText(lastResponse, JUDGE_RESPONSE_SNIPPET_CHARS),
            "background_block" to backgroundBlock,
            "current_time" to currentTimeText()
        )
        val prompt = when {
            contract != null && !contract.isEmpty() -> {
                var contractBlock = contract.renderBlock()
                if (cleanSubgoals.isNotEmpty()) {
                    contractBlock += "\n" + renderExtraCriteria(cleanSubgoals)
                }
                fillTemplate(
                    JUDGE_USER_PROMPT_WITH_CONTRACT_TEMPLATE,
                    common + ("contract_block" to truncateText(contractBlock, 2500))
                )
            }
            cleanSubgoals.isNotEmpty() -> {
                val block = cleanSubgoals
                    .mapIndexed { i, text -> "- ${i + 1}. $text" }
                    .joinToString("\n")
                fillTemplate(
                    JUDGE_USER_PROMPT_WITH_SUBGOALS_TEMPLATE,
                    common + ("subgoals_block" to truncateText(block, 2000))
                )
            }
            else -> fillTemplate(JUDGE_USER_PROMPT_TEMPLATE, common)
        }

        val raw = try {
            callJudgeModel(resolved, JUDGE_SYSTEM_PROMPT, prompt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Asal: API/transport galti fail-open `continue` +
            // transport_failed — tuti key har turn judge par
            // kharch na kare, isliye ginati alag hai.
            return GoalJudgeOutcome(
                "continue", "judge error: ${e::class.simpleName ?: "Exception"}",
                transportFailed = true
            )
        }
        if (raw == null) {
            // Timeout — asal me call_llm ka exception, transport ginati.
            return GoalJudgeOutcome("continue", "judge error: Timeout", transportFailed = true)
        }
        return parseJudgeResponse(raw)
    }

    /**
     * `/goal draft` — saada objective ko completion contract me
     * badlo (asal `draft_contract`, wahi `goal_judge` route).
     * Na bane toh null (goal free-form chalta hai).
     */
    suspend fun draftContract(objective: String, resolved: ResolvedCall): GoalContract? {
        val text = objective.trim()
        if (text.isEmpty()) return null
        val raw = try {
            callJudgeModel(
                resolved, DRAFT_CONTRACT_SYSTEM_PROMPT,
                "Objective:\n" + truncateText(text, 4000)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        } ?: return null
        val data = extractJsonObject(raw) ?: return null
        val values = HashMap<String, String>()
        for (fieldName in GOAL_CONTRACT_FIELDS) {
            values[fieldName] = data[fieldName]?.jsonPrimitive?.contentOrNull ?: ""
        }
        val contract = GoalContract.fromMap(values)
        return if (contract.isEmpty()) null else contract
    }

    /**
     * Judge route par ek call — raw jawab, timeout par null,
     * transport galti par exception (bulane wala ginati karta
     * hai). Temperature 0 (asal jaisa), output budget
     * [maxTokens] (reasoning models ke chhupe tokens ke liye
     * 4096 — asal comment wahi kehta hai).
     */
    private suspend fun callJudgeModel(
        sessionCall: ResolvedCall,
        systemPrompt: String,
        userPrompt: String
    ): String? {
        val call = auxiliaryModels?.resolveCall(AuxTask.GOAL_JUDGE, sessionCall) ?: sessionCall
        val timeoutMillis = (timeoutSeconds * 1000).toLong().coerceAtLeast(1)
        val response = withTimeoutOrNull(timeoutMillis) {
            openAiClient.chatCompletion(
                baseUrl = call.baseUrl,
                apiKey = call.apiKey,
                request = ChatCompletionRequest(
                    model = call.model,
                    messages = listOf(
                        ChatMessageDto(role = "system", content = systemPrompt),
                        ChatMessageDto(role = "user", content = userPrompt)
                    ),
                    temperature = 0.0,
                    maxTokens = maxTokens,
                    reasoningEffort = call.reasoningEffort,
                    extraBody = call.extraBody
                )
            )
        } ?: return null
        return response.firstContent() ?: ""
    }

    /** Asal `safe_strftime(now, "%Y-%m-%d %H:%M:%S %Z")` — judge prompt ke liye. */
    private fun currentTimeText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())

    companion object {

        /**
         * Judge ke jawab ko parse karo — fail-open (asal
         * `_parse_judge_response`). `{"verdict": ...}` aur purana
         * `{"done": <bool>}` dono chalte hain; target-bina WAIT
         * `continue` ban jata hai.
         */
        fun parseJudgeResponse(raw: String?): GoalJudgeOutcome {
            if (raw.isNullOrEmpty()) {
                return GoalJudgeOutcome("continue", "judge returned empty response", parseFailed = true)
            }
            val data = extractJsonObject(raw)
                ?: return GoalJudgeOutcome(
                    "continue",
                    "judge reply was not JSON: ${truncateText(raw, 200).replace("\n", " ")}",
                    parseFailed = true
                )
            val reason = (data["reason"]?.jsonPrimitive?.contentOrNull ?: "")
                .trim().ifEmpty { "no reason provided" }
            val verdictRaw = data["verdict"]?.jsonPrimitive?.contentOrNull
            val verdict = if (verdictRaw != null) {
                verdictRaw.trim().lowercase()
            } else {
                val doneEl = data["done"]?.jsonPrimitive
                val done = when {
                    doneEl == null -> false
                    doneEl.booleanOrNull != null -> doneEl.booleanOrNull!!
                    else -> (doneEl.contentOrNull ?: "").trim().lowercase() in
                        setOf("true", "yes", "1", "done")
                }
                if (done) "done" else "continue"
            }
            if (verdict !in setOf("done", "blocked", "continue", "wait")) {
                return GoalJudgeOutcome("continue", reason)
            }
            if (verdict != "wait") return GoalJudgeOutcome(verdict, reason)

            fun firstLong(vararg keys: String): Long? {
                for (key in keys) {
                    val el = data[key]?.jsonPrimitive ?: continue
                    val value = el.contentOrNull?.trim()?.toLongOrNull() ?: continue
                    if (value > 0) return value
                }
                return null
            }
            // Pehle session (apne trigger par chhut-ta hai), phir
            // pid (sirf exit), phir seconds — asal kram wahi.
            val session = listOf("wait_on_session", "session_id", "wait_session")
                .firstNotNullOfOrNull { key ->
                    data[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
            if (session != null) {
                return GoalJudgeOutcome("wait", reason, waitDirective = GoalWaitDirective.OnSession(session))
            }
            val pid = firstLong("wait_on_pid", "pid", "wait_pid")
            if (pid != null) {
                return GoalJudgeOutcome("wait", reason, waitDirective = GoalWaitDirective.OnPid(pid))
            }
            val seconds = firstLong("wait_for_seconds", "seconds", "wait_seconds")
            if (seconds != null) {
                return GoalJudgeOutcome("wait", reason, waitDirective = GoalWaitDirective.ForSeconds(seconds))
            }
            return GoalJudgeOutcome(
                "continue", "$reason (wait verdict had no target — continuing)"
            )
        }

        /**
         * Best-effort JSON object nikalo: code fence hatao, seedha
         * parse karo, warna pehla `{...}` tukda (asal
         * `_extract_json_object`).
         */
        fun extractJsonObject(raw: String?): JsonObject? {
            if (raw.isNullOrEmpty()) return null
            var text = raw.trim()
            if (text.startsWith("```")) {
                text = text.trim('`')
                val nl = text.indexOf('\n')
                if (nl != -1) text = text.substring(nl + 1)
            }
            parseJsonObject(text)?.let { return it }
            val match = Regex("\\{.*?\\}", RegexOption.DOT_MATCHES_ALL).find(text) ?: return null
            return parseJsonObject(match.value)
        }

        private fun parseJsonObject(text: String): JsonObject? = try {
            val el = Json.parseToJsonElement(text)
            el as? JsonObject
        } catch (e: Exception) {
            null
        }

        /**
         * Chal rahe background processes ki judge-block lines
         * (asal `_render_background_block`) — pid na ho ya
         * process khatm ho toh line nahi banti; kuch na ho toh
         * block khaali (prompt bina-background wale jaisa hi).
         */
        fun renderBackgroundBlock(processes: List<GoalBackgroundProcess>?): String {
            val lines = mutableListOf<String>()
            for (p in processes ?: emptyList()) {
                if (!p.running) continue
                val pid = p.pid ?: continue
                val cmd = truncateText(p.command.replace("\n", " ").trim(), 120)
                val tail = truncateText(p.outputPreview.replace("\n", " ").trim(), 120)
                val line = StringBuilder("- pid $pid")
                if (!p.sessionId.isNullOrEmpty()) line.append(" / session ${p.sessionId}")
                line.append(": ").append(cmd)
                if (p.uptimeSeconds != null) line.append(" (running ${p.uptimeSeconds}s)")
                if (p.watchPatterns.isNotEmpty()) {
                    line.append(" | watch_patterns=").append(p.watchPatterns.toString())
                    if (p.watchHit) line.append(" [already matched]")
                } else if (p.notifyOnComplete) {
                    line.append(" | notify_on_complete")
                }
                if (tail.isNotEmpty()) line.append(" | recent output: ").append(tail)
                lines.add(line.toString())
            }
            if (lines.isEmpty()) return ""
            return fillTemplate(
                JUDGE_BACKGROUND_BLOCK_TEMPLATE,
                mapOf("background_lines" to lines.joinToString("\n"))
            )
        }
    }
}

// ── Decision (asal evaluate_after_turn ka dict) ─────────────────────

/**
 * Ek turn ke baad ka goal faisla — surfaces (chat/API/cron) isse
 * agla kadam tay karti hain: [shouldContinue] ho toh
 * [continuationPrompt] ko agle user turn ke roop me bhejo.
 */
data class GoalDecision(
    /** active | paused | done | cleared | null (koi goal hi nahi) */
    val status: String?,
    val shouldContinue: Boolean,
    val continuationPrompt: String?,
    /** done | blocked | continue | wait | waiting | gate_failed | inactive */
    val verdict: String,
    val reason: String,
    val message: String
)

// ── GoalManager (asal GoalManager ka Android roop) ──────────────────

/**
 * Ek session ka goal manager — state + har turn ke baad ka
 * faisla. State memory me rehta hai aur har badlav par
 * [GoalStore] me persist hota hai (asal jaisa). Saare mutating
 * kaam suspend hain kyunki store file-IO hai; pehle istemal se
 * pehle [ensureLoaded] khud chal jata hai.
 *
 * Judge har faisle me turn ki apni [ResolvedCall] mangta hai —
 * manager ke paas apni koi key/model nahi hoti (pakka niyam).
 */
class GoalManager(
    val sessionId: String,
    private val store: GoalStore,
    private val judge: GoalJudge,
    private val gateRunner: GateRunner,
    private val backgroundProvider: () -> List<GoalBackgroundProcess> = { emptyList() },
    private val delegationsProvider: (String) -> Int = { 0 },
    private val defaultMaxTurns: Int = GOAL_DEFAULT_MAX_TURNS
) {
    private var current: GoalState? = null

    @Volatile
    private var loaded = false

    /** Store se state uthao (pehli baar); baad me memory wala hi chalta hai. */
    suspend fun ensureLoaded() {
        if (!loaded) {
            current = store.load(sessionId)
            loaded = true
        }
    }

    val state: GoalState?
        get() = current

    fun isActive(): Boolean = current?.status == GoalState.STATUS_ACTIVE

    fun hasGoal(): Boolean =
        current?.status == GoalState.STATUS_ACTIVE || current?.status == GoalState.STATUS_PAUSED

    fun hasContract(): Boolean = current?.hasContract() == true

    // ── background jaanch (asal _pid_alive / _session_waiting) ──

    /** Registry me is pid ka koi process abhi chal raha hai? (asal `_pid_alive` ka Android roop) */
    private fun pidAlive(pid: Long): Boolean =
        backgroundProvider().any { it.pid == pid && it.running }

    /** Session abhi bandha hai: chal raha hai aur trigger fire nahi hua (asal `_session_waiting`). */
    private fun sessionWaiting(sessionId: String): Boolean =
        backgroundProvider().any { it.sessionId == sessionId && it.waiting }

    fun statusLine(): String {
        val s = current
        if (s == null || s.status == GoalState.STATUS_CLEARED) {
            return "No active goal. Set one with /goal <text>."
        }
        val turns = "${s.turnsUsed}/${s.maxTurns} turns"
        val sub = if (s.subgoals.isNotEmpty()) {
            ", ${s.subgoals.size} subgoal${if (s.subgoals.size != 1) "s" else ""}"
        } else {
            ""
        }
        val con = if (s.hasContract()) ", contract" else ""
        val gat = if (s.gates.isNotEmpty()) {
            ", ${s.gates.size} gate${if (s.gates.size != 1) "s" else ""}"
        } else {
            ""
        }
        val meta = "$turns$sub$con$gat"
        return when (s.status) {
            GoalState.STATUS_ACTIVE -> {
                val now = nowSeconds()
                when {
                    s.waitingOnSession != null && sessionWaiting(s.waitingOnSession) ->
                        "⏳ Goal (parked on ${s.waitingReason ?: "session ${s.waitingOnSession}"}, $meta): ${s.goal}"
                    s.waitingOnPid != null && pidAlive(s.waitingOnPid) ->
                        "⏳ Goal (parked on ${s.waitingReason ?: "pid ${s.waitingOnPid}"}, $meta): ${s.goal}"
                    s.waitingUntil > 0.0 && now < s.waitingUntil -> {
                        val remaining = (s.waitingUntil - now).toInt()
                        val wr = s.waitingReason ?: "${remaining}s"
                        "⏳ Goal (parked ${remaining}s — $wr, $meta): ${s.goal}"
                    }
                    else -> "⊙ Goal (active, $meta): ${s.goal}"
                }
            }
            GoalState.STATUS_PAUSED -> {
                val extra = if (!s.pausedReason.isNullOrEmpty()) " — ${s.pausedReason}" else ""
                "⏸ Goal (paused, $meta$extra): ${s.goal}"
            }
            GoalState.STATUS_DONE -> "✓ Goal done ($meta): ${s.goal}"
            else -> "Goal (${s.status}, $meta): ${s.goal}"
        }
    }

    // ── mutation ──

    private suspend fun save(): GoalState? {
        val s = current ?: return null
        store.save(sessionId, s)
        return s
    }

    private fun requireGoal(): GoalState {
        val s = current
        if (s == null || !hasGoal()) throw IllegalStateException("no active goal")
        return s
    }

    private fun requireActive(): GoalState {
        val s = current
        if (s == null || s.status != GoalState.STATUS_ACTIVE) {
            throw IllegalStateException("no active goal to park")
        }
        return s
    }

    private suspend fun pauseState(reason: String) {
        val s = current ?: return
        current = s.copy(status = GoalState.STATUS_PAUSED, pausedReason = reason)
        save()
    }

    private suspend fun pauseDecision(
        pausedReason: String,
        verdict: String,
        reason: String,
        message: String
    ): GoalDecision {
        pauseState(pausedReason)
        return GoalDecision(GoalState.STATUS_PAUSED, false, null, verdict, reason, message)
    }

    /** Naya goal rakho (purana ho toh uski jagah) — asal `set`. */
    suspend fun set(
        goal: String,
        maxTurns: Int? = null,
        contract: GoalContract? = null
    ): GoalState {
        ensureLoaded()
        val text = goal.trim()
        if (text.isEmpty()) throw IllegalArgumentException("goal text is empty")
        current = GoalState(
            goal = text,
            status = GoalState.STATUS_ACTIVE,
            turnsUsed = 0,
            createdAt = nowSeconds(),
            lastTurnAt = 0.0,
            maxTurns = if (maxTurns != null && maxTurns != 0) maxTurns else defaultMaxTurns,
            contract = contract ?: GoalContract()
        )
        loaded = true
        save()
        return current!!
    }

    /** Active goal par contract lagao/badlo — asal `set_contract`. */
    suspend fun setContract(contract: GoalContract): GoalState? {
        ensureLoaded()
        val s = current ?: return null
        current = s.copy(contract = contract)
        return save()
    }

    suspend fun pause(reason: String = "user-paused"): GoalState? {
        ensureLoaded()
        val s = current ?: return null
        current = s.copy(
            status = GoalState.STATUS_PAUSED, pausedReason = reason
        ).clearedWait()
        return save()
    }

    /** Resume — default budget reset ke saath (asal `resume`). */
    suspend fun resume(resetBudget: Boolean = true): GoalState? {
        ensureLoaded()
        val s = current ?: return null
        var next = s.copy(status = GoalState.STATUS_ACTIVE, pausedReason = null).clearedWait()
        if (resetBudget) next = next.copy(turnsUsed = 0)
        current = next
        return save()
    }

    suspend fun clear() {
        ensureLoaded()
        val s = current ?: return
        current = s.copy(status = GoalState.STATUS_CLEARED)
        save()
        current = null
    }

    suspend fun markDone(reason: String) {
        ensureLoaded()
        val s = current ?: return
        current = s.copy(
            status = GoalState.STATUS_DONE, lastVerdict = "done", lastReason = reason
        )
        save()
    }

    // ── /subgoal ──

    /** User ka joda criterion — goal na ho toh [IllegalStateException] (asal RuntimeError). */
    suspend fun addSubgoal(text: String): String {
        ensureLoaded()
        val s = requireGoal()
        val clean = text.trim()
        if (clean.isEmpty()) throw IllegalArgumentException("subgoal text is empty")
        current = s.copy(subgoals = s.subgoals + clean)
        save()
        return clean
    }

    private suspend fun <T> popItem(
        items: List<T>,
        index1Based: Int,
        apply: suspend (List<T>) -> Unit
    ): T {
        val idx = index1Based - 1
        if (idx < 0 || idx >= items.size) {
            throw IndexOutOfBoundsException("index out of range (1..${items.size})")
        }
        val removed = items[idx]
        apply(items.toMutableList().apply { removeAt(idx) })
        return removed
    }

    /** 1-based index se subgoal hatao; hata text lautta hai. */
    suspend fun removeSubgoal(index1Based: Int): String {
        ensureLoaded()
        val s = requireGoal()
        return popItem(s.subgoals, index1Based) { next ->
            current = s.copy(subgoals = next)
            save()
        }
    }

    /** Saare subgoals saaf; pehle kitne the woh ginati lautti hai. */
    suspend fun clearSubgoals(): Int {
        ensureLoaded()
        val s = requireGoal()
        val prev = s.subgoals.size
        current = s.copy(subgoals = emptyList())
        save()
        return prev
    }

    fun renderSubgoals(): String {
        val s = current ?: return "(no active goal)"
        return s.renderSubgoalsBlock()
            .ifEmpty { "(no subgoals — use /subgoal <text> to add criteria)" }
    }

    // ── /goal gate ──

    /** Quality gate jodo — goal na ho toh [IllegalStateException]. */
    suspend fun addGate(
        command: String,
        timeoutSeconds: Int? = null,
        maxRetries: Int? = null
    ): GoalGate {
        ensureLoaded()
        val s = requireGoal()
        val cmd = command.trim()
        if (cmd.isEmpty()) throw IllegalArgumentException("gate command is empty")
        val gate = GoalGate(
            command = cmd,
            timeoutSeconds = if (timeoutSeconds != null && timeoutSeconds != 0) {
                timeoutSeconds
            } else {
                GOAL_DEFAULT_GATE_TIMEOUT_SECONDS
            },
            maxRetries = if (maxRetries != null && maxRetries != 0) {
                maxRetries
            } else {
                GOAL_DEFAULT_GATE_MAX_RETRIES
            }
        )
        current = s.copy(gates = s.gates + gate)
        save()
        return gate
    }

    /** 1-based index se gate hatao; hata command lautta hai. */
    suspend fun removeGate(index1Based: Int): String {
        ensureLoaded()
        val s = requireGoal()
        return popItem(s.gates, index1Based) { next ->
            current = s.copy(gates = next)
            save()
        }.command
    }

    /** Saare gates saaf; pehle kitne the woh ginati lautti hai. */
    suspend fun clearGates(): Int {
        ensureLoaded()
        val s = requireGoal()
        val prev = s.gates.size
        current = s.copy(gates = emptyList())
        save()
        return prev
    }

    fun renderGates(): String {
        val s = current ?: return "(no active goal)"
        if (s.gates.isEmpty()) {
            return "(no quality gates — use /goal gate add <command> to require one)"
        }
        return s.gates.mapIndexed { i, g ->
            val status = when {
                g.lastExitCode == 0 -> " ✓ passing"
                g.lastExitCode != null ->
                    " ✗ failing (exit ${g.lastExitCode}, attempt ${g.attempts}/${g.maxRetries})"
                else -> ""
            }
            "- ${i + 1}. \$ ${g.command}$status"
        }.joinToString("\n")
    }

    /**
     * Gates kram se chalao; fail par faisla, sab pass toh null
     * (asal `_check_gates`). Fail hua gate har boundary par
     * dobara chalta hai — retry ginati hi ekmatra bandish hai.
     */
    private suspend fun checkGates(): GoalDecision? {
        val state = current ?: return null
        if (state.gates.isEmpty()) return null
        val gates = state.gates.toMutableList()
        for (i in gates.indices) {
            var gate = gates[i]
            val result = gateRunner.run(gate)
            gate = gate.copy(lastExitCode = result.exitCode, lastOutputTail = result.outputTail)
            if (result.passed) {
                gates[i] = gate.copy(attempts = 0)
                continue
            }
            gate = gate.copy(attempts = gate.attempts + 1)
            gates[i] = gate
            if (gate.attempts > gate.maxRetries) {
                current = state.copy(gates = gates)
                return pauseDecision(
                    "quality gate exhausted ${gate.attempts - 1} retries: \$ ${gate.command}",
                    "gate_failed",
                    "gate exhausted retries: \$ ${gate.command}",
                    "⏸ Goal paused — quality gate still failing after " +
                        "${gate.maxRetries} retries: \$ ${gate.command} " +
                        "(exit ${result.exitCode}). Fix it manually or /goal gate remove it, " +
                        "then /goal resume."
                )
            }
            current = state.copy(gates = gates)
            save()
            val prompt = fillTemplate(
                CONTINUATION_PROMPT_GATE_FAILED_TEMPLATE,
                mapOf(
                    "goal" to state.goal,
                    "command" to gate.command,
                    "exit_code" to result.exitCode.toString(),
                    "attempt" to gate.attempts.toString(),
                    "max_retries" to gate.maxRetries.toString(),
                    "output" to result.outputTail.ifEmpty { "(no output)" }
                )
            )
            return GoalDecision(
                GoalState.STATUS_ACTIVE, true, prompt, "gate_failed",
                "gate failed (exit ${result.exitCode}): \$ ${gate.command}",
                "✗ Quality gate failed (${state.turnsUsed}/${state.maxTurns} turns, " +
                    "attempt ${gate.attempts}/${gate.maxRetries}): \$ ${gate.command}"
            )
        }
        current = state.copy(gates = gates)
        save()
        return null
    }

    // ── /goal wait barrier ──

    private suspend fun park(reason: String, update: (GoalState) -> GoalState): GoalState {
        val base = requireActive().clearedWait()
        val parked = update(base).copy(
            waitingReason = reason.trim().ifEmpty { null },
            waitingSince = nowSeconds()
        )
        current = parked
        save()
        return parked
    }

    /**
     * Goal loop ko is pid ke exit tak park karo (asal `wait_on`).
     * Android seema: pid [ProcessRegistry] ka hona chahiye — bahar
     * ka pid yaha dikhta hi nahi, isliye asal ki "not alive" wali
     * galti hi milegi.
     */
    suspend fun waitOn(pid: Long, reason: String = ""): GoalState {
        ensureLoaded()
        requireActive()
        if (pid <= 0) throw IllegalArgumentException("pid must be a positive integer")
        if (!pidAlive(pid)) throw IllegalArgumentException("pid is not alive on this host")
        return park(reason) { it.copy(waitingOnPid = pid) }
    }

    /** Process session ke apne trigger (exit ya watch match) tak park karo (asal `wait_on_session`). */
    suspend fun waitOnSession(sessionId: String, reason: String = ""): GoalState {
        ensureLoaded()
        requireActive()
        val sid = sessionId.trim()
        if (sid.isEmpty()) throw IllegalArgumentException("session_id must be a non-empty string")
        return park(reason) { it.copy(waitingOnSession = sid) }
    }

    /**
     * Samay tak park karo (asal `wait_for_seconds`).
     * [onDelegations] > 0 ho toh barrier delegation ginati ghatte
     * hi uth jata hai (natija hath me hote hi dobara judge).
     */
    suspend fun waitForSeconds(seconds: Long, reason: String = "", onDelegations: Int = 0): GoalState {
        ensureLoaded()
        requireActive()
        if (seconds <= 0) throw IllegalArgumentException("seconds must be a positive integer")
        val until = nowSeconds() + seconds
        return park(reason) {
            it.copy(waitingUntil = until, waitingOnDelegations = maxOf(0, onDelegations))
        }
    }

    /** Barrier saaf karo; ek saaf hua toh true (asal `stop_waiting`). */
    suspend fun stopWaiting(): Boolean {
        ensureLoaded()
        val s = current ?: return false
        if (s.waitingOnPid == null && s.waitingOnSession == null && s.waitingUntil == 0.0) {
            return false
        }
        current = s.clearedWait()
        save()
        return true
    }

    /**
     * Barrier bandha hai AUR abhi poora nahi hua? Poora hua
     * barrier yahi lazily saaf ho jata hai. pid/session barrier
     * [MAX_BARRIER_WAIT_SECONDS] ke baad khud uth jata hai —
     * kabhi na marne wala watcher goal ko hamesha ke liye
     * park na kar de (asal wali hi seekh).
     */
    suspend fun isWaiting(): Boolean {
        ensureLoaded()
        val s = current ?: return false
        var still: Boolean
        when {
            s.waitingOnSession != null -> still = sessionWaiting(s.waitingOnSession)
            s.waitingOnPid != null -> still = pidAlive(s.waitingOnPid)
            s.waitingUntil > 0.0 -> {
                still = nowSeconds() < s.waitingUntil
                if (still && s.waitingOnDelegations > 0) {
                    // Delegations ke liye laga tha: ek bhi batch
                    // laut aaye toh barrier uth jata hai.
                    if (delegationsProvider(sessionId) < s.waitingOnDelegations) still = false
                }
            }
            else -> return false
        }
        if (still && s.waitingSince > 0.0 && s.waitingUntil == 0.0 &&
            nowSeconds() - s.waitingSince > MAX_BARRIER_WAIT_SECONDS
        ) {
            still = false
        }
        if (!still) stopWaiting()
        return still
    }

    // ── har turn ke baad ka mukhya pravesh (asal evaluate_after_turn) ──

    private fun waitingDecision(state: GoalState): GoalDecision {
        val target = when {
            state.waitingOnSession != null -> "session ${state.waitingOnSession}"
            state.waitingOnPid != null -> "pid ${state.waitingOnPid}"
            else -> "${maxOf(0, (state.waitingUntil - nowSeconds()).toInt())}s remaining"
        }
        val reason = state.waitingReason ?: target
        return GoalDecision(
            GoalState.STATUS_ACTIVE, false, null, "waiting", reason,
            "⏳ Goal parked — waiting on $target: $reason"
        )
    }

    private suspend fun applyWaitDirective(
        directive: GoalWaitDirective,
        reason: String,
        activeDelegations: Int
    ): GoalDecision? {
        val target: String = when (directive) {
            is GoalWaitDirective.OnSession -> {
                val parked = waitOnSession(directive.sessionId, reason)
                "session ${parked.waitingOnSession}"
            }
            is GoalWaitDirective.OnPid -> {
                try {
                    val parked = waitOn(directive.pid, reason)
                    "pid ${parked.waitingOnPid}"
                } catch (e: IllegalArgumentException) {
                    // Is host par na dikhne wala pid barrier kabhi
                    // uthte hue dikhega hi nahi — judge har turn
                    // wahi pid dega aur loop hamesha park rahega.
                    // Asal jaisa: park na karo, continue karo.
                    return null
                }
            }
            is GoalWaitDirective.ForSeconds -> {
                waitForSeconds(directive.seconds, reason, onDelegations = activeDelegations)
                "${directive.seconds}s"
            }
        }
        return GoalDecision(
            GoalState.STATUS_ACTIVE, false, null, "wait", reason,
            "⏳ Goal parked (judge) — waiting on $target: $reason"
        )
    }

    private suspend fun budgetPause(state: GoalState, verdict: String, reason: String, note: String = ""): GoalDecision =
        pauseDecision(
            "turn budget exhausted (${state.turnsUsed}/${state.maxTurns})",
            verdict, reason,
            "⏸ Goal paused — ${state.turnsUsed}/${state.maxTurns} turns used$note. " +
                "Use /goal resume to keep going, or /goal clear to stop."
        )

    /**
     * Turn ke baad gates + judge chalao aur state taza karo
     * (asal `evaluate_after_turn`). [resolved] is turn ki apni
     * resolved call hai — judge usi route se jata hai.
     * [userInitiated] asal signature ki wafadari ke liye hai
     * (asal body bhi use nahi karti — dono tarah ke turn budget
     * khate hain).
     */
    suspend fun evaluateAfterTurn(
        lastResponse: String,
        resolved: ResolvedCall,
        userInitiated: Boolean = true
    ): GoalDecision {
        ensureLoaded()
        val initial = current
        if (initial == null || initial.status != GoalState.STATUS_ACTIVE) {
            return GoalDecision(
                initial?.status, false, null, "inactive", "no active goal", ""
            )
        }
        // Parked hai: turn jalaye bina chup raho.
        if (isWaiting()) return waitingDecision(current!!)

        var state = initial.copy(
            turnsUsed = initial.turnsUsed + 1,
            lastTurnAt = nowSeconds()
        )
        current = state

        // Gates judge se PEHLE: fail gate = pakka saboot ki goal
        // poora nahi — judge skip, gate ki output hi agla prompt.
        val gateDecision = checkGates()
        if (gateDecision != null) {
            state = current!!
            if (gateDecision.shouldContinue && state.turnsUsed >= state.maxTurns) {
                return budgetPause(
                    state, "gate_failed", gateDecision.reason,
                    note = " (a quality gate is still failing)"
                )
            }
            return gateDecision
        }
        // Gates pass hue — unke taza nishan (attempts reset,
        // last_exit_code) current me hain; aage ka kaam usi
        // taaza state par ho warna judge-wali likhai unhe
        // purane mulyo se kuchal degi (asal me state ek hi
        // object hota hai, yaha copy usi ka kaam karti hai).
        state = current ?: state

        val backgrounds = backgroundProvider()
        val delegations = delegationsProvider(sessionId)
        val outcome = judge.judge(
            goal = state.goal,
            lastResponse = lastResponse,
            resolved = resolved,
            subgoals = state.subgoals,
            backgroundProcesses = backgrounds,
            contract = if (state.hasContract()) state.contract else null,
            activeDelegations = delegations
        )
        state = state.copy(
            lastVerdict = outcome.verdict,
            lastReason = outcome.reason,
            consecutiveParseFailures =
                if (outcome.parseFailed) state.consecutiveParseFailures + 1 else 0,
            consecutiveTransportFailures =
                if (outcome.transportFailed) state.consecutiveTransportFailures + 1 else 0
        )
        current = state

        if (outcome.verdict == "wait" && outcome.waitDirective != null) {
            val parked = applyWaitDirective(outcome.waitDirective, outcome.reason, delegations)
            if (parked != null) return parked
        }

        // BLOCKED ≠ done: pause taaki user judge ki wajah dekh
        // kar dobara scope kare ya override kare.
        if (outcome.verdict == "blocked") {
            return pauseDecision(
                "judged unachievable: ${outcome.reason}",
                "blocked", outcome.reason,
                "🚫 Goal judged unachievable — paused: ${outcome.reason} " +
                    "Re-scope with /goal set, or override with /goal resume."
            )
        }

        if (outcome.verdict == "done") {
            current = state.copy(status = GoalState.STATUS_DONE)
            save()
            return GoalDecision(
                GoalState.STATUS_DONE, false, null, "done", outcome.reason,
                "✓ Goal achieved: ${outcome.reason}"
            )
        }

        // Judge lagatar tute toh auto-pause — tuta judge poora
        // budget na kha jaye. Sandesh Settings ke auxiliary
        // (goal_judge) model ki taraf ishara karta hai (asal
        // config.yaml wale hint ka Android roop).
        val nTx = state.consecutiveTransportFailures
        val nParse = state.consecutiveParseFailures
        if (nTx >= GOAL_DEFAULT_MAX_CONSECUTIVE_TRANSPORT_FAILURES) {
            return pauseDecision(
                "judge API unreachable $nTx turns in a row " +
                    "(check the auxiliary goal_judge model in Settings)",
                "continue", outcome.reason,
                "⏸ Goal paused — judge API returned errors ($nTx turns). " +
                    "Check the auxiliary (goal_judge) model in Settings, then /goal resume."
            )
        }
        if (nParse >= GOAL_DEFAULT_MAX_CONSECUTIVE_PARSE_FAILURES) {
            return pauseDecision(
                "judge model returned unparseable output $nParse turns in a row",
                "continue", outcome.reason,
                "⏸ Goal paused — the judge model ($nParse turns) isn't returning the " +
                    "required JSON verdict. Route the judge to a stricter model in " +
                    "Settings (auxiliary goal_judge model), then /goal resume."
            )
        }

        if (state.turnsUsed >= state.maxTurns) {
            return budgetPause(state, "continue", outcome.reason)
        }

        save()
        return GoalDecision(
            GoalState.STATUS_ACTIVE, true, nextContinuationPrompt(), "continue", outcome.reason,
            "↻ Continuing toward goal (${state.turnsUsed}/${state.maxTurns}): ${outcome.reason}"
        )
    }

    /** Agle turn ka user-role continuation prompt (asal `next_continuation_prompt`). */
    fun nextContinuationPrompt(): String? {
        val s = current ?: return null
        if (s.status != GoalState.STATUS_ACTIVE) return null
        if (s.hasContract()) {
            var contractBlock = s.contract.renderBlock()
            if (s.subgoals.isNotEmpty()) {
                contractBlock += "\n" + renderExtraCriteria(s.subgoals)
            }
            return fillTemplate(
                CONTINUATION_PROMPT_WITH_CONTRACT_TEMPLATE,
                mapOf("goal" to s.goal, "contract_block" to contractBlock)
            )
        }
        if (s.subgoals.isNotEmpty()) {
            return fillTemplate(
                CONTINUATION_PROMPT_WITH_SUBGOALS_TEMPLATE,
                mapOf("goal" to s.goal, "subgoals_block" to s.renderSubgoalsBlock())
            )
        }
        return fillTemplate(CONTINUATION_PROMPT_TEMPLATE, mapOf("goal" to s.goal))
    }

    /** `/goal show` ke liye contract block (asal `render_contract`). */
    fun renderContract(): String {
        val s = current ?: return "(no active goal)"
        return if (s.hasContract()) {
            s.contract.renderBlock()
        } else {
            "(no completion contract — set one with /goal draft <objective> or inline field: value lines)"
        }
    }
}

// ── GoalService — app-wide factory + HermesAgent ka pravesh ─────────

/**
 * Goals ka app-wide dhaaran: per-session [GoalManager] banata/
 * rakhta hai aur [HermesAgent] ke turn-finalize hook ko ek saaf
 * pravesh deta hai. Saare bhaari hisse (store, judge, gate
 * runner, background/delegation jaankari) wiring (HermesApp)
 * se aate hain — is class ke paas apni koi key/model nahi.
 */
class GoalService(
    private val store: GoalStore,
    private val judge: GoalJudge,
    private val gateRunner: GateRunner,
    private val backgroundProvider: () -> List<GoalBackgroundProcess> = { emptyList() },
    private val delegationsProvider: (String) -> Int = { 0 },
    private val defaultMaxTurns: Int = GOAL_DEFAULT_MAX_TURNS
) {
    private val managers = ConcurrentHashMap<String, GoalManager>()

    /** Session ka manager (bana hua rakha jata hai — state memory me rehta hai). */
    fun manager(sessionId: String): GoalManager =
        managers.getOrPut(sessionId) {
            GoalManager(
                sessionId = sessionId,
                store = store,
                judge = judge,
                gateRunner = gateRunner,
                backgroundProvider = backgroundProvider,
                delegationsProvider = delegationsProvider,
                defaultMaxTurns = defaultMaxTurns
            )
        }

    /** Session khatm ho toh manager chhodo (store wala state rehta hai). */
    fun forget(sessionId: String) {
        managers.remove(sessionId)
    }

    /**
     * Turn ke baad ka hook — goal active hi na ho toh null
     * (HermesAgent ka natija bilkul purana rehta hai). Judge ki
     * koi bhi gadbad yaha exception nahi banti: faisla fail-open
     * `continue` ke roop me pehle hi judge/manager me band hai.
     */
    suspend fun evaluateAfterTurn(
        sessionId: String,
        lastResponse: String,
        resolved: ResolvedCall,
        userInitiated: Boolean = true
    ): GoalDecision? {
        val mgr = manager(sessionId)
        mgr.ensureLoaded()
        if (!mgr.hasGoal()) return null
        return mgr.evaluateAfterTurn(lastResponse, resolved, userInitiated)
    }

    /**
     * Goal ko parent session se naye session par le jao (asal
     * `migrate_goal_to_session`) — context rotation par goal
     * chup-chaap mar na jaye. Purani row `cleared` ho jati hai
     * taaki ek logical baat-cheet par ek hi active goal rahe.
     * Best-effort: fail ho toh false, kabhi exception nahi.
     */
    suspend fun migrateGoalToSession(
        oldSessionId: String,
        newSessionId: String,
        reason: String = ""
    ): Boolean {
        if (oldSessionId.isBlank() || newSessionId.isBlank() || oldSessionId == newSessionId) {
            return false
        }
        return try {
            val state = store.load(oldSessionId) ?: return false
            if (state.status == GoalState.STATUS_CLEARED) return false
            if (store.load(newSessionId) != null) return false
            store.save(newSessionId, state)
            store.save(oldSessionId, state.copy(status = GoalState.STATUS_CLEARED))
            // Memory wale managers ko bhi taza karo.
            managers.remove(oldSessionId)
            managers.remove(newSessionId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }
}

// ── Kick helpers (asal goal_kick_prompt) ────────────────────────────

const val GOAL_ALREADY_SEEN_KICK =
    "[Goal set] Continue with the goal you were just given; there is no need to re-read it."

private const val GOAL_REPASTE_MIN_CHARS = 400
private const val GOAL_REPASTE_MIN_SHARE = 0.8

/**
 * Kickoff prompt: goal text hi, ya — jab pichla user message
 * lagbhag wahi goal text ho (paste kiya handoff/plan) — chhota
 * pointer, taaki agent ek turn "yeh toh replay hai" sochne me
 * na kharch kare (asal `goal_kick_prompt`).
 */
fun goalKickPrompt(goal: String, lastUserMessage: Any?): String {
    val content = when (lastUserMessage) {
        is List<*> -> lastUserMessage.filterIsInstance<Map<*, *>>()
            .joinToString(" ") { (it["text"] as? String) ?: "" }
        null -> ""
        else -> lastUserMessage.toString()
    }
    fun normalize(s: String): String =
        s.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    val goalNorm = normalize(goal)
    val lastNorm = normalize(content)
    return if (
        goalNorm.length >= GOAL_REPASTE_MIN_CHARS &&
        lastNorm.contains(goalNorm) &&
        goalNorm.length >= GOAL_REPASTE_MIN_SHARE * lastNorm.length
    ) {
        GOAL_ALREADY_SEEN_KICK
    } else {
        goal
    }
}

/** History me sabse naye user message ka content, ya "" (asal `last_user_message_content`). */
fun lastUserMessageContent(history: List<ChatMessage>?): String {
    if (history.isNullOrEmpty()) return ""
    for (msg in history.asReversed()) {
        if (msg.role == "user") return msg.content ?: ""
    }
    return ""
}

// ── /goal + /subgoal command surface (asal goal_command.py) ─────────

/**
 * Ek goal command ka natija — asal `GoalCommandResult`:
 * [output] user ko dikhane wala text; [prompt] ho toh surface
 * use agle turn ke roop me enqueue kare; [clearPending] ho toh
 * pending continuations saaf kare.
 */
data class GoalCommandResult(
    val output: String,
    val prompt: String? = null,
    val kickoff: Boolean = false,
    val clearPending: String? = null,
    val error: Boolean = false
)

/**
 * `/goal` aur `/subgoal` ka parser + mutation — asal
 * `hermes_cli/goal_command.py::dispatch_goal_command` aur
 * gateway ke subgoal handler ka Android roop. Har surface
 * (chat, API, aane wala slash layer §11) YAHI bulayegi — apna
 * alag parser koi nahi banayega (asal niyam bhi yahi hai).
 *
 * Drafting (`/goal draft`) ke liye [judge] + us turn ki
 * [ResolvedCall] chahiye; dono na hon toh goal free-form banta
 * hai aur output me woh saaf likha jata hai (asal "aux model
 * unavailable" wala rasta).
 *
 * Sandesh asal i18n defaults ke English roop hain (Android par
 * locale file nahi hai — §11 surface apni bhasha baad me de
 * sakta hai).
 */
class GoalCommandDispatcher(private val judge: GoalJudge? = null) {

    suspend fun dispatch(
        mgr: GoalManager,
        arg: String,
        authorizeGate: () -> String?,
        lastUserMessage: Any? = null,
        draftCall: ResolvedCall? = null
    ): GoalCommandResult {
        mgr.ensureLoaded()
        val trimmed = arg.trim()
        val tokens = trimmed.split(Regex("\\s+"), 2)
        val verb = if (trimmed.isEmpty()) "" else tokens[0].lowercase()
        val rest = if (tokens.size > 1) tokens[1].trim() else ""
        var prefix = "Invalid goal"
        return try {
            when {
                verb == "--" -> setGoal(mgr, rest, drafting = false, lastUserMessage)
                EXACT_HANDLERS.containsKey(trimmed.lowercase()) ->
                    EXACT_HANDLERS.getValue(trimmed.lowercase())(mgr)
                verb in BARE_CONTROL_VERBS -> {
                    val result = EXACT_HANDLERS.getValue(verb)(mgr)
                    result.copy(
                        output = result.output +
                            "\n(ignored '$rest': a control command never sets goal text — " +
                            "use /goal -- <text> when the goal really starts with a control word.)"
                    )
                }
                verb == "wait" -> {
                    prefix = "/goal wait"
                    waitCommand(mgr, rest)
                }
                verb == "gate" -> {
                    prefix = "/goal gate"
                    gateCommand(mgr, rest, authorizeGate)
                }
                else -> setGoal(
                    mgr, if (verb == "draft") rest else trimmed,
                    drafting = verb == "draft", lastUserMessage, draftCall
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            when (e) {
                is IllegalStateException, is IllegalArgumentException, is IndexOutOfBoundsException -> {
                    val output = if (prefix == "Invalid goal") {
                        "Invalid goal: ${e.message}"
                    } else {
                        "$prefix: ${e.message}"
                    }
                    GoalCommandResult(output, error = true)
                }
                else -> throw e
            }
        }
    }

    /** `/subgoal` — asal gateway handler ka roop (add / remove / clear / list). */
    suspend fun dispatchSubgoal(mgr: GoalManager, arg: String): String {
        mgr.ensureLoaded()
        val trimmed = arg.trim()
        if (!mgr.hasGoal()) return "No goal set."
        if (trimmed.isEmpty()) return "${mgr.statusLine()}\n${mgr.renderSubgoals()}"
        val tokens = trimmed.split(Regex("\\s+"), 2)
        val verb = tokens[0].lowercase()
        val rest = if (tokens.size > 1) tokens[1].trim() else ""
        return try {
            when (verb) {
                "remove" -> {
                    if (rest.isEmpty()) {
                        "Usage: /subgoal remove <number>"
                    } else {
                        val idxText = rest.split(Regex("\\s+"))[0]
                        val idx = idxText.toIntOrNull()
                            ?: return "/subgoal remove: '$idxText' is not a number."
                        val removed = mgr.removeSubgoal(idx)
                        "✓ Subgoal $idx removed: $removed"
                    }
                }
                "clear" -> {
                    val prev = mgr.clearSubgoals()
                    if (prev == 0) {
                        "No subgoals to clear."
                    } else {
                        "✓ Cleared $prev subgoal${if (prev != 1) "s" else ""}."
                    }
                }
                else -> {
                    val text = mgr.addSubgoal(trimmed)
                    val idx = mgr.state?.subgoals?.size ?: 0
                    "✓ Subgoal $idx added: $text"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            when (e) {
                is IllegalStateException, is IllegalArgumentException, is IndexOutOfBoundsException ->
                    "/subgoal: ${e.message}"
                else -> throw e
            }
        }
    }

    // ── handlers (asal _status/_show/_pause/... ke roop) ──

    private suspend fun status(mgr: GoalManager): GoalCommandResult =
        GoalCommandResult(mgr.statusLine())

    private suspend fun show(mgr: GoalManager): GoalCommandResult =
        GoalCommandResult("${mgr.statusLine()}\n${mgr.renderContract()}")

    private suspend fun pause(mgr: GoalManager): GoalCommandResult {
        val state = mgr.pause(reason = "user-paused")
        return if (state != null) {
            GoalCommandResult("⏸ Goal paused: ${state.goal}", clearPending = "pause")
        } else {
            GoalCommandResult("No goal set.")
        }
    }

    private suspend fun resume(mgr: GoalManager): GoalCommandResult {
        val state = mgr.resume() ?: return GoalCommandResult("No goal to resume.")
        return GoalCommandResult(
            "▶ Goal resumed: ${state.goal}",
            prompt = mgr.nextContinuationPrompt()
        )
    }

    private suspend fun clear(mgr: GoalManager): GoalCommandResult {
        val had = mgr.hasGoal()
        mgr.clear()
        return GoalCommandResult(
            if (had) "✓ Goal cleared." else "No active goal.",
            clearPending = "clear"
        )
    }

    private suspend fun unwait(mgr: GoalManager): GoalCommandResult =
        GoalCommandResult(
            if (mgr.stopWaiting()) {
                "▶ Wait barrier cleared — goal loop resumes."
            } else {
                "No wait barrier set."
            }
        )

    private suspend fun waitCommand(mgr: GoalManager, arg: String): GoalCommandResult {
        if (arg.isEmpty()) {
            return GoalCommandResult("Usage: /goal wait <pid> [reason]", error = true)
        }
        val tokens = arg.split(Regex("\\s+"), 2)
        val pid = tokens[0].toLongOrNull()
            ?: return GoalCommandResult(
                "/goal wait: <pid> must be an integer process id.", error = true
            )
        val reason = if (tokens.size > 1) tokens[1].trim() else ""
        mgr.waitOn(pid, reason)
        val suffix = if (reason.isNotEmpty()) " ($reason)" else ""
        return GoalCommandResult(
            "⏳ Goal parked on pid $pid$suffix. Loop pauses until it exits."
        )
    }

    private suspend fun gateCommand(
        mgr: GoalManager,
        arg: String,
        authorizeGate: () -> String?
    ): GoalCommandResult {
        if (arg.isEmpty() || arg.lowercase() == "list") {
            return GoalCommandResult(mgr.renderGates())
        }
        val tokens = arg.split(Regex("\\s+"), 2)
        val verb = tokens[0].lowercase()
        val rest = if (tokens.size > 1) tokens[1].trim() else ""
        val known = verb in GATE_VERBS
        if (!known || (verb == "clear" && rest.isNotEmpty()) ||
            (verb != "clear" && rest.isEmpty())
        ) {
            return GoalCommandResult(
                "Usage: /goal gate [list | add <command> | remove <N> | clear]",
                error = true
            )
        }
        // Gates bina baad-approval ke shell chalate hain — banane
        // ki anumati surface ko saaf deni hoti hai (asal niyam).
        if (verb == "add") {
            val denial = authorizeGate()
            if (denial != null) return GoalCommandResult(denial, error = true)
        }
        return when (verb) {
            "add" -> {
                val gate = mgr.addGate(rest)
                GoalCommandResult(
                    "⚿ Gate added: \$ ${gate.command} (${gate.maxRetries} retries, " +
                        "${gate.timeoutSeconds}s timeout). " +
                        "It must pass before the goal can complete."
                )
            }
            "remove", "rm" -> GoalCommandResult("✓ Gate removed: \$ ${mgr.removeGate(rest.toInt())}")
            else -> {
                val count = mgr.clearGates()
                GoalCommandResult("✓ Cleared $count gate${if (count != 1) "s" else ""}.")
            }
        }
    }

    private suspend fun setGoal(
        mgr: GoalManager,
        arg: String,
        drafting: Boolean,
        lastUserMessage: Any?,
        draftCall: ResolvedCall? = null
    ): GoalCommandResult {
        val headline: String
        var contract: GoalContract?
        if (drafting) {
            if (arg.isEmpty()) {
                return GoalCommandResult(
                    "Usage: /goal draft <objective in plain language>", error = true
                )
            }
            contract = if (judge != null && draftCall != null) {
                judge.draftContract(arg, draftCall)
            } else {
                null
            }
            headline = arg
        } else {
            val parsed = parseGoalContract(arg)
            headline = parsed.first
            contract = parsed.second.takeIf { !it.isEmpty() }
        }
        val previous = if (mgr.hasGoal()) mgr.state?.goal ?: "" else ""
        val state = mgr.set(headline.ifEmpty { arg }, contract = contract)
        val out = StringBuilder("⊙ Goal set (${state.maxTurns}-turn budget): ${state.goal}")
        if (previous.isNotEmpty() && previous != state.goal) {
            out.append("\n(replaced the previous goal)\n  was: $previous")
        }
        if (state.hasContract()) {
            out.append("\n")
            out.append(if (drafting) "Drafted completion contract:" else "Completion contract:")
            out.append("\n").append(state.contract.renderBlock())
        }
        if (drafting) {
            out.append(
                if (state.hasContract()) {
                    "\nTighten any field by re-setting the goal with inline lines " +
                        "(e.g. verify: <command>), then /goal resume. Use /goal show to review."
                } else {
                    "\nCouldn't draft a contract (aux model unavailable) — running as a " +
                        "free-form goal. The per-turn judge still applies."
                }
            )
        } else {
            val against = if (state.hasContract()) " against the contract above" else ""
            out.append(
                "\nAfter each turn, a judge model checks if the goal is done$against. " +
                    "Hermes keeps working until it is, you pause/clear it, or the budget is " +
                    "exhausted. Use /goal status, /goal show, /goal pause, /goal resume, /goal clear."
            )
        }
        return GoalCommandResult(
            out.toString(),
            prompt = goalKickPrompt(state.goal, lastUserMessage),
            kickoff = true
        )
    }

    companion object {
        private val GATE_VERBS = setOf("add", "remove", "rm", "clear")

        /** Control verbs jo akele aayein toh wahi chalte hain (asal _EXACT_HANDLERS). */
        private val EXACT_KEYS = setOf(
            "", "status", "show", "pause", "resume", "continue", "unpause",
            "clear", "stop", "done", "unwait"
        )

        /** Bina-badlav wale control verbs — peeche shabd hon toh bhi verb jeet-ta hai. */
        private val BARE_CONTROL_VERBS = setOf(
            "resume", "continue", "unpause", "pause", "status", "show", "unwait"
        )

        private val CONTROL_FIRST_WORDS = BARE_CONTROL_VERBS + setOf("wait", "gate")

        /**
         * Yeh command maujooda goal ko control karti hai ya naya
         * goal rakhti hai? (asal `is_goal_control` — gateway ka
         * busy-path isse faisla karta hai.)
         */
        fun isGoalControl(arg: String): Boolean {
            val normalized = arg.trim().lowercase()
            val first = normalized.split(Regex("\\s+")).firstOrNull() ?: ""
            return normalized in EXACT_KEYS || first in CONTROL_FIRST_WORDS
        }
    }

    /** Exact-verb handlers ka table (asal _EXACT_HANDLERS) — dispatch ke andar bhara jata hai. */
    private val EXACT_HANDLERS: Map<String, suspend (GoalManager) -> GoalCommandResult> = mapOf(
        "" to { mgr -> status(mgr) },
        "status" to { mgr -> status(mgr) },
        "show" to { mgr -> show(mgr) },
        "pause" to { mgr -> pause(mgr) },
        "resume" to { mgr -> resume(mgr) },
        "continue" to { mgr -> resume(mgr) },
        "unpause" to { mgr -> resume(mgr) },
        "clear" to { mgr -> clear(mgr) },
        "stop" to { mgr -> clear(mgr) },
        "done" to { mgr -> clear(mgr) },
        "unwait" to { mgr -> unwait(mgr) }
    )
}

// ── Kanban worker goal loop (asal run_kanban_goal_loop) ─────────────

private const val KANBAN_GOAL_CONTINUATION_TEMPLATE =
    "[Continuing toward this kanban task — judge says it is not done yet]\n" +
        "Reason: {reason}\n\n" +
        "Take the next concrete step toward completing the task. When the work " +
        "is genuinely finished, call kanban_complete with a summary. If it is a " +
        "code change that needs same-card review before counting as done, call " +
        "kanban_request_review with a summary instead. If you are blocked and " +
        "need human input, call kanban_block with a reason. Do not stop without " +
        "calling one of them."

private const val KANBAN_GOAL_FINALIZE_TEMPLATE =
    "[The work looks complete, but the task is still open]\n" +
        "Reason: {reason}\n\n" +
        "If the task is genuinely done, call kanban_complete now with a short " +
        "summary of what you did. If it is a code change awaiting same-card review, " +
        "call kanban_request_review with that summary instead. If something still " +
        "blocks completion, call kanban_block with the reason instead."

data class KanbanTurnOutcome(
    val response: String = "",
    val failed: Boolean = false,
    val failureReason: String? = null
)

data class KanbanGoalLoopResult(
    val outcome: String,
    val turnsUsed: Int,
    val reason: String
)

/** Worker ke terminal statuses → loop outcome (asal _KANBAN_TERMINAL_STATUSES). */
private val KANBAN_TERMINAL_STATUSES = mapOf(
    "done" to Triple("completed_by_worker", "worker completed the task", "task {task_id} completed by worker after {turns} turn(s)"),
    "blocked" to Triple("blocked_by_worker", "worker blocked the task", "task {task_id} blocked by worker after {turns} turn(s)"),
    "review" to Triple("review_requested_by_worker", "worker requested review", "task {task_id} handed off for review by worker after {turns} turn(s)"),
    "changes_requested" to Triple("changes_requested_by_reviewer", "reviewer requested changes", "reviewer returned task {task_id} for changes after {turns} turn(s)")
)

/**
 * Kanban goal-mode worker ka Ralph loop (asal
 * `run_kanban_goal_loop`) — har chakkar: worker ne task
 * terminal kiya ho toh ruk jao; warna judge se poochho aur
 * continuation/finalize nudge do. WAIT yaha CONTINUE banta hai
 * (worker kanban tools se khatm karta hai, park karke nahi).
 * Asal ke portal affinity-scope wale hisse ka Android me koi
 * roop nahi (ek-process app) — woh chhoda gaya hai.
 */
suspend fun runKanbanGoalLoop(
    taskId: String,
    goalText: String,
    judge: GoalJudge,
    resolved: ResolvedCall,
    runTurn: suspend (String) -> KanbanTurnOutcome,
    taskStatus: suspend () -> String,
    block: suspend (String) -> Unit,
    maxTurns: Int = GOAL_DEFAULT_MAX_TURNS,
    firstResponse: String = "",
    log: ((String) -> Unit)? = null
): KanbanGoalLoopResult {
    fun logLine(msg: String) {
        try {
            log?.invoke(msg)
        } catch (ignored: Exception) {
        }
    }

    suspend fun safeBlock(message: String) {
        try {
            block(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logLine("kanban goal loop: block failed (${e.message})")
        }
    }

    var budget = maxTurns
    if (budget < 1) budget = GOAL_DEFAULT_MAX_TURNS
    var lastResponse = firstResponse
    var turnsUsed = 1 // pehla turn pehle hi ek budget kha chuka hai
    var nudgedToFinalize = false

    while (true) {
        val status = try {
            taskStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logLine("kanban goal loop: status check failed (${e.message}); stopping")
            return KanbanGoalLoopResult("stopped", turnsUsed, "status check failed")
        }
        val terminal = KANBAN_TERMINAL_STATUSES[status]
        if (terminal != null) {
            logLine(
                "kanban goal loop: " + fillTemplate(
                    terminal.third,
                    mapOf("task_id" to taskId, "turns" to turnsUsed.toString())
                )
            )
            return KanbanGoalLoopResult(terminal.first, turnsUsed, terminal.second)
        }
        if (status != "running" && status != "ready") {
            logLine("kanban goal loop: task $taskId status=$status; stopping")
            return KanbanGoalLoopResult("stopped", turnsUsed, "status=$status")
        }

        val outcome = judge.judge(goalText, lastResponse, resolved)
        var verdict = outcome.verdict
        val reason = outcome.reason
        if (outcome.transportFailed) {
            logLine("kanban goal loop: judge transport failed on turn $turnsUsed; stopping")
            return KanbanGoalLoopResult("stopped", turnsUsed, "judge transport failure")
        }
        if (verdict == "wait") verdict = "continue"
        logLine(
            "kanban goal loop: turn $turnsUsed/$budget verdict=$verdict " +
                "reason=${truncateText(reason, 120)}"
        )

        if (verdict == "blocked") {
            logLine("kanban goal loop: task $taskId judged unachievable; blocking")
            safeBlock("Goal-mode judge ruled the goal unachievable: $reason")
            return KanbanGoalLoopResult(
                "blocked_unachievable", turnsUsed, "judge verdict blocked: $reason"
            )
        }

        val prompt: String
        if (verdict == "done") {
            if (nudgedToFinalize) {
                logLine(
                    "kanban goal loop: task $taskId judged done but worker won't finalize; blocking"
                )
                safeBlock(
                    "Goal-mode worker's output looked complete but it never " +
                        "called kanban_complete after a finalize nudge ($reason)."
                )
                return KanbanGoalLoopResult(
                    "blocked_budget", turnsUsed, "judged done, never finalized"
                )
            }
            prompt = fillTemplate(
                KANBAN_GOAL_FINALIZE_TEMPLATE,
                mapOf("reason" to truncateText(reason, 400))
            )
            nudgedToFinalize = true
        } else {
            prompt = fillTemplate(
                KANBAN_GOAL_CONTINUATION_TEMPLATE,
                mapOf("reason" to truncateText(reason, 400))
            )
        }

        // Budget jaanch — ek aur turn kharch karne se PEHLE.
        if (turnsUsed >= budget) {
            logLine("kanban goal loop: task $taskId exhausted $turnsUsed/$budget turns; blocking")
            safeBlock(
                "Goal-mode worker exhausted its turn budget " +
                    "($turnsUsed/$budget) without completing the task. " +
                    "Last judge verdict: ${truncateText(reason, 300)}"
            )
            return KanbanGoalLoopResult("blocked_budget", turnsUsed, "turn budget exhausted")
        }

        val result = try {
            runTurn(prompt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logLine("kanban goal loop: run_turn failed (${e.message}); stopping")
            return KanbanGoalLoopResult(
                "stopped", turnsUsed, "run_turn error: ${e::class.simpleName}"
            )
        }
        if (result.failed) {
            val failureReason = result.failureReason ?: "unknown"
            logLine(
                "kanban goal loop: worker failed on turn $turnsUsed (reason=$failureReason); stopping"
            )
            return KanbanGoalLoopResult("stopped", turnsUsed, "worker failed: $failureReason")
        }
        lastResponse = result.response
        turnsUsed += 1
    }
}
