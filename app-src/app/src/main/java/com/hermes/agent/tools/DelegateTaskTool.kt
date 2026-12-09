package com.hermes.agent.tools

import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.agent.SubagentHandle
import com.hermes.agent.agent.SubagentLifecycle
import com.hermes.agent.agent.SubagentRecord
import com.hermes.agent.agent.SubagentResultData
import com.hermes.agent.agent.SubagentState
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnResult
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionDao
import com.hermes.agent.core.SessionEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `delegate_task` tool + subagent jeevan — FINAL_PLAN §1
 * (PARITY_LIST §1: Subagent delegation).
 *
 * Asal roop: `tools/delegate_tool.py` (facade) + uske siblings
 * (config / tasks / toolsets / results / dispatch) +
 * `tools/async_delegation.py` + `agent/subagent_lifecycle.py`
 * (uska registry alag file me hai — [SubagentLifecycle]).
 *
 * Vyavhaar (asal ke jitna ho saka):
 * - Spawn: `tasks=[{goal, context}, ...]` batch ya purana
 *   single `goal`+`context` roop. Har task ek child agent hai —
 *   apna alag session (SessionDB me `parentSessionId` ke saath),
 *   apni focused system prompt (goal pehle user message me jata
 *   hai, asal jaisa), aur parent ke toolsets me se band auzaar
 *   hata kar. Parent ko sirf har child ka summary milta hai —
 *   beech ke tool calls/reasoning kabhi nahi (asal contract).
 * - Child wahi provider/model/key istemal karta hai jo user ne
 *   Settings me chuna hai: child turn bhi [HermesAgent] ka hi
 *   `runConversation` hai aur model chunav usi ka ModelSelection
 *   (request > session > config) — yaha koi default model/key
 *   NAHI rakha jata.
 * - Depth/iteration seemayein asal jaisi: parent depth 0;
 *   `max_spawn_depth` default 1 (asal MAX_DEPTH) — depth limit
 *   par spawn saaf mana hota hai. Role depth se derived hai
 *   (orchestrator sirf tab jab depth bachi ho), model ke `role`
 *   arg se nahi. Child ka iteration budget default 250
 *   (asal DEFAULT_MAX_ITERATIONS), arg aaye toh 1..250 me bandha.
 * - Batch seema: ek call me zyada se zyada
 *   [MAX_CONCURRENT_CHILDREN] (10, asal config default) tasks;
 *   ek saath [MAX_PARALLEL_CHILDREN] (3, asal async executor
 *   default) children chalte hain. Batch goal ki jaanch (placeholder
 *   / template marker / chhota goal) asal `_validate_batch_tasks`
 *   hu-ba-hu.
 * - Natija: har task ek entry — {task_index, subagent_id,
 *   session_id, status, summary, exit_reason, api_calls,
 *   duration_seconds, tokens} (asal `_build_result_entry` ka
 *   contract: completed / interrupted / failed; budget khatm
 *   par summary ho toh status completed + exit_reason
 *   max_iterations + truncated). Summary par asal budget lagta
 *   hai: [MAX_SUMMARY_CHARS] (24000) se lambi summary head+tail
 *   me katti hai.
 * - Background: `background=true` par call turant
 *   `delegation_id` deta hai; batch manager ke scope me chalta
 *   hai aur natije [SubagentLifecycle] + delegation ledger me
 *   rehte hain — `action='result'` (delegation_id) se milte
 *   hain. Khatm hue delegations [MAX_RETAINED_DELEGATIONS] (50,
 *   asal `_MAX_RETAINED_COMPLETED`) tak rehte hain.
 * - Control actions (asal list/steer/stop): `list` — chal rahe/
 *   haal ke subagents; `stop` — child ka turn cancel (uske apne
 *   HermesAgent ka cancelTurn + job cancel; aadha natija
 *   'interrupted' entry me aata hai, asal jaisa — summary child
 *   ka aakhri asal assistant text hota hai); `steer` — neeche
 *   seema dekho.
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - Child ke auzaar asal me parent ke registry se bante hain,
 *   yaha child ke liye alag [ToolRegistry] banta hai (HermesApp
 *   ka `buildChildAgent`): band auzaar ([BLOCKED_FOR_CHILDREN] +
 *   leaf ke liye `delegate_task` khud) us registry me hote hi
 *   nahi — model ko dikhte bhi nahi, dispatch bhi nahi hota.
 *   Kanban toolset asal me strip hota hai; yaha uska ekmatra
 *   tool `kanban_show` band hai.
 * - `steer` sirf un children par lagta hai jo abhi SHURU nahi
 *   hue (background queue me khade): sandesh unke context me
 *   jud kar launch hota hai. Chalte hue child ko steer NAHI
 *   mil sakta — asal woh sandesh agle tool result me ghusata
 *   hai, par is app ke agent loop me beech-turn ghusane ka koi
 *   raasta nahi hai (koi hook nahi); chalta child mile toh saaf
 *   galti milti hai, jhoothi kamyabi nahi.
 * - `action='result'` Android ka joda hua action hai: asal me
 *   background natije completion queue se naye message ke roop
 *   me parent ke paas khud aate hain; is app me woh queue abhi
 *   nahi hai, isliye parent natija khud mangta hai.
 * - Tool calls me caller ki pehchan (session) nahi aati
 *   (ToolRegistry.dispatch bina session ke hai — TodoTool/
 *   ClarifyTool wala hi pattern): depth sirf tab pata chalta
 *   hai jab caller apna `session_id` arg de. Orchestrator child
 *   ki system prompt me uski session id likhi hoti hai aur woh
 *   use arg me deta hai; top-level caller bina arg ke depth 0
 *   mana jata hai.
 * - Summary ka spill file (asal `cache/delegation` wala) yaha
 *   NAHI hai — kati summary ke footer me sirf ginati aati hai.
 * - Child ki anumati (ApprovalGate): asal CLI child ko
 *   auto-deny callback milta hai; yaha child parent wala hi
 *   gate istemal karta hai — anumati wale kaam user ke saamne
 *   wale approval raaste par jate hain (jawab na mile toh gate
 *   ka apna timeout mana kar deta hai). Gate ka BLOCKED darja
 *   child par bhi waisa hi lagta hai.
 * - `output_schema` / per-task `images` abhi NAHI hai (schema
 *   me advertise nahi kiya gaya).
 */
class DelegateTaskTool(
    private val sessionDao: SessionDao,
    private val lifecycle: SubagentLifecycle,
    /** Background delegations ka scope (HermesApp apna appScope deta hai). */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Child ke liye HermesAgent — chhaante hue registry ke saath (HermesApp banata hai). */
    private val childAgentFor: (orchestrator: Boolean) -> HermesAgent
) : ToolHandler {

    override val name: String = TOOL_NAME

    override val toolsets: Set<String> = setOf(Toolsets.DELEGATION)

    override val description: String =
        "Spawn subagents in isolated contexts; each gets its own conversation and toolset, " +
            "and only its final summary returns to you. Pass every task in `tasks` — one entry " +
            "spawns one subagent, several run in parallel (up to 10 per call, 3 at a time). " +
            "A single task can also be passed as top-level `goal`/`context`. With " +
            "background=true the call returns a delegation_id immediately and results are " +
            "fetched later with action='result'. While background children run, action='list' " +
            "shows them, action='stop' ends one early (its partial result still returns), and " +
            "action='steer' queues a course correction for a child that has not started yet.\n\n" +
            "USE FOR: reasoning-heavy subtasks, work that would flood your context, or " +
            "independent parallel workstreams.\n" +
            "DO NOT USE FOR: mechanical multi-step work with no reasoning needed; a single " +
            "tool call (call the tool directly); tasks needing user interaction — subagents " +
            "cannot ask questions.\n\n" +
            "RULES:\n" +
            "- Children know nothing of this conversation: pass everything needed via " +
            "'context', including any required output language, tone, or style.\n" +
            "- Child summaries are SELF-REPORTS, not verified facts: a child claiming a file " +
            "was written or something was uploaded may be wrong. For external side effects, " +
            "require a verifiable handle (URL, ID, absolute path) and verify it yourself " +
            "before telling the user it succeeded.\n" +
            "- Children cannot call delegate_task, clarify, memory, or cronjob_manage, and " +
            "cannot close tracked work: a child asked to close it returns findings instead; " +
            "you apply the transition.\n" +
            "- Children run on the same provider/model you are using (the user's Settings " +
            "selection) and each is capped at 250 iterations."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "tasks": {
              "type": "array",
              "minItems": 1,
              "description": "The task(s), up to 10 in parallel for this user. Each entry spawns one subagent with isolated context; a single task is a one-entry array. Required when spawning (or use top-level goal).",
              "items": {
                "type": "object",
                "properties": {
                  "goal": {"type": "string", "description": "What this subagent should accomplish. Be specific and self-contained — it knows nothing about your conversation history."},
                  "context": {"type": "string", "description": "Background THIS child needs: file paths, error messages, constraints. Each child sees only its own context — repeat shared background in every task that needs it."},
                  "role": {"type": "string", "enum": ["leaf", "orchestrator"], "description": "Legacy hint only: nesting capability is derived from depth automatically; with the current depth limit children are leaves."}
                },
                "required": ["goal"]
              }
            },
            "goal": {"type": "string", "description": "Single-task form: what the subagent should accomplish (use tasks for batches)."},
            "context": {"type": "string", "description": "Single-task form: background the child needs."},
            "background": {"type": "boolean", "description": "true: dispatch and return a delegation_id immediately; results are fetched with action='result'. false (default): wait and return the results in this call."},
            "max_iterations": {"type": "integer", "description": "Per-child iteration budget (1-250, default 250)."},
            "timeout_seconds": {"type": "integer", "description": "Optional per-child wall-clock cap in seconds (minimum 30). Omit for no cap."},
            "correlation_id": {"type": "string", "description": "Optional caller-chosen id for a single-task spawn; a second live spawn with the same id under the same parent session is rejected."},
            "action": {"type": "string", "enum": ["spawn", "list", "result", "steer", "stop"], "description": "Default 'spawn'. 'list' = running/recent subagents; 'result' = fetch a background delegation's results (delegation_id); 'steer' = queue a course correction for a not-yet-started child (subagent_id + message); 'stop' = end one child early (subagent_id; partial result still returns). Control actions return immediately; goal/tasks are ignored unless spawning."},
            "subagent_id": {"type": "string", "description": "Target for action='steer'/'stop' (ids from the spawn response or action='list')."},
            "delegation_id": {"type": "string", "description": "Target for action='result' (id from a background spawn response)."},
            "message": {"type": "string", "description": "For action='steer': the course correction, appended to the child's context when it starts."},
            "session_id": {"type": "string", "description": "Your own session id (orchestrator subagents: given in your system prompt) so the runtime can derive your delegation depth. Top-level callers omit it."}
          },
          "required": []
        }
    """.trimIndent()

    /** Asal `check_delegate_requirements` — koi bahari shart nahi, hamesha uplabdh. */
    override fun isAvailable(): Boolean = true

    private val json = Json { ignoreUnknownKeys = true }

    /** Chal rahe child ke agent (stop ke liye — cancelTurn wahi hota hai). */
    private val runningAgents = ConcurrentHashMap<String, HermesAgent>()

    /** Chal rahe child ke coroutine jobs (stop ke liye). */
    private val runningJobs = ConcurrentHashMap<String, Job>()

    /** Shuru hone se pehle ke steer sandesh (subagent_id → text). */
    private val pendingSteers = ConcurrentHashMap<String, String>()

    /** Background delegations: delegation_id → subagent ids (launch kram me). */
    private val delegations = LinkedHashMap<String, List<String>>()
    private val delegationsLock = Any()

    // ------------------------------------------------------------------
    // Dispatch
    // ------------------------------------------------------------------

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }
            ?.trim()?.lowercase().orEmpty()
        return when (action) {
            "", "spawn" -> spawn(args)
            "list" -> list()
            "result" -> result(args)
            "steer" -> steer(args)
            "stop" -> stop(args)
            else -> ToolJson.error(
                "Unknown action '$action'. Use spawn (default), list, result, steer, or stop."
            )
        }
    }

    // ------------------------------------------------------------------
    // Spawn
    // ------------------------------------------------------------------

    private suspend fun spawn(args: JsonObject): String {
        // Caller ki pehchan: session_id arg aaye toh lifecycle se
        // depth; na aaye toh top-level parent (depth 0).
        val callerSessionId = with(ToolJson) { args.string("session_id") }
            ?.takeIf { it.isNotBlank() }
        val callerRecord = callerSessionId?.let { lifecycle.recordForSession(it) }
        val callerDepth = callerRecord?.handle?.depth ?: 0
        val parentSessionId = callerSessionId

        if (callerDepth >= MAX_SPAWN_DEPTH) {
            return ToolJson.error(
                "Delegation depth limit reached (depth=$callerDepth, " +
                    "max_spawn_depth=$MAX_SPAWN_DEPTH). Raise MAX_SPAWN_DEPTH in " +
                    "DelegateTaskTool if deeper nesting is required (no hard ceiling, " +
                    "but each level multiplies API cost)."
            )
        }

        val (specs, parseError) = parseTasks(args)
        if (parseError != null) return ToolJson.error(parseError)
        val taskSpecs = specs ?: return ToolJson.error("tasks invalid")

        val background = with(ToolJson) { args.bool("background") }
        val maxIterations = (with(ToolJson) { args.int("max_iterations") }
            ?: DEFAULT_CHILD_MAX_ITERATIONS).coerceIn(1, DEFAULT_CHILD_MAX_ITERATIONS)
        val timeoutMs = parseTimeoutMs(with(ToolJson) { args.int("timeout_seconds") })
        val correlationId = with(ToolJson) { args.string("correlation_id") }
            ?.takeIf { it.isNotBlank() }
        if (correlationId != null && taskSpecs.size > 1) {
            return ToolJson.error("correlation_id sirf single-task spawn ke liye hai.")
        }

        val childDepth = callerDepth + 1
        val role = effectiveRole(childDepth)
        val orchestrator = role == ROLE_ORCHESTRATOR
        val delegationId = if (background) newDelegationId() else null

        // Records pehle bante hain (asal launch contract): koi
        // register fail (duplicate correlation) toh batch rollback.
        val prepared = ArrayList<PreparedChild>(taskSpecs.size)
        for ((index, spec) in taskSpecs.withIndex()) {
            val handle = SubagentHandle(
                subagentId = "sa-$index-" + UUID.randomUUID().toString().take(8),
                parentSessionId = parentSessionId,
                correlationId = correlationId,
                createdAt = nowSeconds(),
                role = role,
                depth = childDepth,
                childSessionId = SessionDB.newSessionId(),
                delegationId = delegationId,
                goalPreview = spec.goal.take(GOAL_PREVIEW_CHARS)
            )
            if (!lifecycle.register(handle)) {
                for (done in prepared) lifecycle.remove(done.handle.subagentId)
                return ToolJson.error(
                    "Duplicate correlation_id for this parent session."
                )
            }
            prepared += PreparedChild(spec, handle, maxIterations, timeoutMs)
        }

        if (background) {
            val ids = prepared.map { it.handle.subagentId }
            rememberDelegation(delegationId!!, ids)
            scope.launch {
                try {
                    runBatch(prepared, orchestrator)
                } catch (e: CancellationException) {
                    // Manager scope band — records apni haal me rehte hain.
                } catch (e: Exception) {
                    // Batch ki gadbad records me pehle se darj hai
                    // (har child apna natija khud likhta hai).
                }
            }
            return ToolJson.ok {
                put("background", true)
                put("delegation_id", delegationId)
                put("status", "dispatched")
                put("subagent_ids", buildJsonArray {
                    for (id in ids) add(JsonPrimitive(id))
                })
                put(
                    "note",
                    "Children are running in the background. Fetch their results with " +
                        "delegate_task action='result', delegation_id='$delegationId'. " +
                        "Do not wait or poll in a loop — finish other work first."
                )
            }
        }

        val started = System.nanoTime()
        val outcomes = runBatch(prepared, orchestrator)
        val totalSeconds = (System.nanoTime() - started) / 1_000_000_000.0
        return ToolJson.ok {
            put("background", false)
            put("results", buildJsonArray {
                for (outcome in outcomes) add(outcome.entryJson())
            })
            put("total_duration_seconds", totalSeconds)
        }
    }

    /** Timeout arg → ms; <= 0 ya na ho toh null (asal: koi cap nahi), floor 30s. */
    private fun parseTimeoutMs(rawSeconds: Int?): Long? {
        if (rawSeconds == null || rawSeconds <= 0) return null
        return maxOf(MIN_TIMEOUT_SECONDS, rawSeconds).toLong() * 1000L
    }

    /**
     * Role depth se derived hai (asal `_build_child_agent`): child
     * orchestrator sirf tab jab kill switch chalu ho aur depth
     * budget bacha ho; warna leaf.
     */
    private fun effectiveRole(childDepth: Int): String =
        if (ORCHESTRATOR_ENABLED && childDepth < MAX_SPAWN_DEPTH) {
            ROLE_ORCHESTRATOR
        } else {
            ROLE_LEAF
        }

    // ------------------------------------------------------------------
    // Task parsing + batch jaanch (asal delegate_tool_tasks)
    // ------------------------------------------------------------------

    private data class TaskSpec(
        val goal: String,
        val context: String?,
        val role: String?
    )

    private fun parseTasks(args: JsonObject): Pair<List<TaskSpec>?, String?> {
        var tasksEl = args["tasks"]
        // Asal `_recover_tasks_from_json_string`: tasks kabhi JSON
        // string ke roop me bhi aata hai (chhote models aisa karte hain).
        val rawEl = tasksEl
        if (rawEl is JsonPrimitive && rawEl.isString) {
            val raw = rawEl.content.trim()
            if (raw.isEmpty()) {
                tasksEl = null
            } else {
                val parsed = try {
                    json.parseToJsonElement(raw)
                } catch (e: Exception) {
                    return null to "tasks must be a JSON array of task objects; " +
                        "received a string that could not be parsed as JSON (${e.message})."
                }
                if (parsed !is JsonArray) {
                    return null to "tasks must be a JSON array of task objects; " +
                        "parsed ${parsed::class.simpleName} instead."
                }
                tasksEl = parsed
            }
        }

        val arr = tasksEl as? JsonArray
        if (arr != null && arr.isNotEmpty()) {
            if (arr.size > MAX_CONCURRENT_CHILDREN) {
                return null to "Too many tasks: ${arr.size} provided, but " +
                    "max_concurrent_children is $MAX_CONCURRENT_CHILDREN. Either reduce " +
                    "the task count, split into multiple delegate_task calls, or " +
                    "increase the limit in DelegateTaskTool."
            }
            val specs = ArrayList<TaskSpec>(arr.size)
            for ((index, el) in arr.withIndex()) {
                val obj = el as? JsonObject
                    ?: return null to "Task $index must be an object, " +
                        "got ${el::class.simpleName}."
                val goal = obj["goal"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (goal.isEmpty()) {
                    return null to "Task $index is missing a 'goal'."
                }
                specs += TaskSpec(
                    goal = goal,
                    context = obj["context"]?.jsonPrimitive?.contentOrNull,
                    role = obj["role"]?.jsonPrimitive?.contentOrNull
                )
            }
            validateBatch(specs)?.let { return null to it }
            return specs to null
        }

        // Purana single-goal roop (asal legacy shape).
        val goal = with(ToolJson) { args.string("goal") }?.trim().orEmpty()
        if (goal.isEmpty()) {
            return null to "No tasks provided. Pass tasks=[{goal: '...', " +
                "context: '...'}, ...] — one entry per subagent (a single task " +
                "is a one-entry array)."
        }
        return listOf(
            TaskSpec(
                goal = goal,
                context = with(ToolJson) { args.string("context") },
                role = with(ToolJson) { args.string("role") }
            )
        ) to null
    }

    /**
     * Batch-only quality gate (asal `_validate_batch_tasks`):
     * placeholder goal, unexpanded template marker, aur multi-task
     * me bahut chhota goal — teeno mana. Duplicate goals jaan-boojh
     * kar allowed hain (best-of-N fan-out asal me bhi chalta hai).
     */
    private fun validateBatch(tasks: List<TaskSpec>): String? {
        for ((index, task) in tasks.withIndex()) {
            val goal = task.goal
            val normalized = goal.lowercase().split(Regex("\\s+")).joinToString(" ")
            if (PLACEHOLDER_GOAL_RE.matches(normalized)) {
                return "Task $index has a placeholder goal ('$goal'). Replace it " +
                    "with a specific, self-contained description of what the " +
                    "subagent should accomplish."
            }
            val marker = TEMPLATE_MARKER_RE.find(goal)
            if (marker != null) {
                return "Task $index goal contains an unexpanded template marker " +
                    "('${marker.value}'). Substitute the real value before calling " +
                    "delegate_task — subagents cannot resolve placeholders."
            }
            if (goal.length < MIN_BATCH_GOAL_LEN && tasks.size >= 2) {
                return "Task $index goal is too short ('$goal'). Write a specific, " +
                    "self-contained goal of at least $MIN_BATCH_GOAL_LEN characters " +
                    "so the subagent knows exactly what to do."
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Batch + child chalana
    // ------------------------------------------------------------------

    private data class PreparedChild(
        val task: TaskSpec,
        val handle: SubagentHandle,
        val maxIterations: Int,
        val timeoutMs: Long?
    )

    private data class ChildOutcome(
        val taskIndex: Int,
        val subagentId: String,
        val childSessionId: String,
        /** "completed" | "interrupted" | "failed" */
        val status: String,
        val summary: String?,
        val error: String?,
        val failureReason: String?,
        /** "completed" | "max_iterations" | "interrupted" | "error" | "timeout" */
        val exitReason: String,
        val truncated: Boolean,
        val iterations: Int,
        val inputTokens: Long,
        val outputTokens: Long,
        val durationSeconds: Double,
        val startedAt: Double?
    ) {
        fun toResultData(completedAt: Double): SubagentResultData = SubagentResultData(
            taskIndex = taskIndex,
            status = status,
            summary = summary,
            errorMessage = error,
            failureReason = failureReason,
            exitReason = exitReason,
            truncated = truncated,
            iterations = iterations,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            durationSeconds = durationSeconds,
            startedAt = startedAt,
            completedAt = completedAt
        )

        /** Parent ko dikhne wala entry (asal `_build_result_entry` ka roop). */
        fun entryJson(): JsonObject = buildJsonObject {
            put("task_index", taskIndex)
            put("subagent_id", subagentId)
            put("session_id", childSessionId)
            put("status", status)
            summary?.let { put("summary", it) }
            error?.let { put("error", it) }
            failureReason?.let { put("failure_reason", it) }
            put("exit_reason", exitReason)
            put("truncated", truncated)
            put("api_calls", iterations)
            put("duration_seconds", durationSeconds)
            put("tokens", buildJsonObject {
                put("input", inputTokens)
                put("output", outputTokens)
            })
        }
    }

    /**
     * Poora batch — ek saath [MAX_PARALLEL_CHILDREN] children
     * (asal executor ki seema). Har child apna natija lifecycle me
     * khud darj karta hai; yaha sirf kram ke hisaab se entries
     * jodna hai.
     */
    private suspend fun runBatch(
        items: List<PreparedChild>,
        orchestrator: Boolean
    ): List<ChildOutcome> {
        val semaphore = Semaphore(MAX_PARALLEL_CHILDREN)
        return coroutineScope {
            items.map { item ->
                async {
                    try {
                        semaphore.withPermit { runChild(item, orchestrator) }
                    } catch (e: CancellationException) {
                        // Queue me khade child ko cancel mila —
                        // runChild chala hi nahi, isliye natija
                        // yahi darj karo (asal interrupted entry).
                        if (!lifecycle.isTerminal(item.handle.subagentId)) {
                            val outcome = ChildOutcome(
                                taskIndex = item.taskIndex(),
                                subagentId = item.handle.subagentId,
                                childSessionId = item.handle.childSessionId,
                                status = "interrupted",
                                summary = null,
                                error = "Subagent was cancelled before it could run.",
                                failureReason = null,
                                exitReason = "interrupted",
                                truncated = false,
                                iterations = 0,
                                inputTokens = 0,
                                outputTokens = 0,
                                durationSeconds = 0.0,
                                startedAt = null
                            )
                            lifecycle.complete(
                                item.handle.subagentId,
                                outcome.toResultData(nowSeconds())
                            )
                        }
                        throw e
                    }
                }
            }.awaitAll()
        }
    }

    private fun PreparedChild.taskIndex(): Int =
        subagentIdIndex(handle.subagentId)

    private fun subagentIdIndex(subagentId: String): Int =
        subagentId.removePrefix("sa-").substringBefore("-").toIntOrNull() ?: 0

    /**
     * Ek child ka poora jeevan: session row (lineage ke saath) →
     * child agent ka ek turn → natija lifecycle me. Har raaste
     * par (kamyabi / fail / cancel / timeout) record complete
     * hota hai; CancellationException darj karke phir uthti hai
     * taaki parent ka cancel parent ko bhi roke (asal interrupt
     * propagation).
     */
    private suspend fun runChild(
        item: PreparedChild,
        orchestrator: Boolean
    ): ChildOutcome {
        val handle = item.handle
        val taskIndex = item.taskIndex()
        currentCoroutineContext()[Job]?.let { runningJobs[handle.subagentId] = it }
        try {
            return runChildInner(item, taskIndex, orchestrator)
        } finally {
            runningJobs.remove(handle.subagentId)
            runningAgents.remove(handle.subagentId)
        }
    }

    private suspend fun runChildInner(
        item: PreparedChild,
        taskIndex: Int,
        orchestrator: Boolean
    ): ChildOutcome {
        val handle = item.handle
        val startNanos = System.nanoTime()
        val startedAtSec = nowSeconds()
        lifecycle.setState(handle.subagentId, SubagentState.STARTING)

        // Queued steer (shuru hone se pehle ka) context me judta hai.
        val steerText = pendingSteers.remove(handle.subagentId)
        val context = listOfNotNull(
            item.task.context?.takeIf { it.isNotBlank() },
            steerText?.let {
                "STEERING (course correction from the parent, queued before you started):\n$it"
            }
        ).joinToString("\n\n").ifBlank { null }

        // Child ka session pehle se banao — parentSessionId wali
        // lineage ke saath (HermesAgent maujud session ko waisa hi
        // istemal karta hai; na bane toh woh khud bana lega, bina
        // lineage ke — isliye fail-open).
        try {
            sessionDao.insertSession(
                SessionEntity(
                    id = handle.childSessionId,
                    source = SOURCE_SUBAGENT,
                    parentSessionId = handle.parentSessionId,
                    startedAt = startedAtSec,
                    metadataJson = buildJsonObject {
                        handle.parentSessionId?.let { put("delegate_from", it) }
                        put("subagent_id", handle.subagentId)
                        put("delegate_role", handle.role)
                        put("delegate_depth", handle.depth)
                        handle.delegationId?.let { put("delegation_id", it) }
                    }.toString()
                )
            )
        } catch (e: Exception) {
            // Fail-open — lineage na lage toh bhi child chalega.
        }

        val agent = childAgentFor(orchestrator)
        runningAgents[handle.subagentId] = agent
        lifecycle.setState(handle.subagentId, SubagentState.RUNNING, startedAt = startedAtSec)

        var outcome: ChildOutcome? = null
        try {
            val request = TurnRequest(
                sessionId = handle.childSessionId,
                userText = item.task.goal,
                systemPrompt = buildChildSystemPrompt(context, handle),
                source = SOURCE_SUBAGENT,
                maxIterations = item.maxIterations
            )
            var timedOut = false
            val result: TurnResult? = if (item.timeoutMs != null) {
                val r = withTimeoutOrNull(item.timeoutMs) { agent.runConversation(request) }
                if (r == null) timedOut = true
                r
            } else {
                agent.runConversation(request)
            }
            outcome = when {
                timedOut -> {
                    agent.cancelTurn(handle.childSessionId)
                    ChildOutcome(
                        taskIndex = taskIndex,
                        subagentId = handle.subagentId,
                        childSessionId = handle.childSessionId,
                        status = "failed",
                        summary = lastAssistantText(handle.childSessionId)
                            ?.let { trimSummary(it) },
                        error = "Subagent timed out after " +
                            "${(item.timeoutMs ?: 0) / 1000}s (delegation timeout).",
                        failureReason = "timeout",
                        exitReason = "timeout",
                        truncated = false,
                        iterations = 0,
                        inputTokens = 0,
                        outputTokens = 0,
                        durationSeconds = elapsedSeconds(startNanos),
                        startedAt = startedAtSec
                    )
                }
                result != null -> mapTurnResult(item, taskIndex, result, startNanos, startedAtSec)
                else -> failedOutcome(
                    item, taskIndex, "Subagent did not produce a response.",
                    null, startNanos, startedAtSec
                )
            }
        } catch (e: CancellationException) {
            // Stop / parent cancel: aadha natija DB se uthao (asal:
            // interrupted entry ki summary child ka aakhri asal
            // assistant text hoti hai). Cancel ke baad ke DB calls
            // NonCancellable me — warna woh khud cancel ho jayenge.
            val partial = withContext(NonCancellable) {
                lastAssistantText(handle.childSessionId)
            }
            val interrupted = ChildOutcome(
                taskIndex = taskIndex,
                subagentId = handle.subagentId,
                childSessionId = handle.childSessionId,
                status = "interrupted",
                summary = partial?.let { trimSummary(it) },
                error = "Operation interrupted.",
                failureReason = null,
                exitReason = "interrupted",
                truncated = false,
                iterations = 0,
                inputTokens = 0,
                outputTokens = 0,
                durationSeconds = elapsedSeconds(startNanos),
                startedAt = startedAtSec
            )
            withContext(NonCancellable) {
                lifecycle.complete(handle.subagentId, interrupted.toResultData(nowSeconds()))
                endChildSession(handle.childSessionId, "interrupted")
            }
            throw e
        } catch (e: Exception) {
            outcome = failedOutcome(
                item, taskIndex,
                e.message ?: e::class.simpleName ?: "unknown error",
                null, startNanos, startedAtSec
            )
        }

        val finalOutcome = outcome
            ?: failedOutcome(
                item, taskIndex, "Subagent did not produce a response.",
                null, startNanos, startedAtSec
            )
        lifecycle.complete(handle.subagentId, finalOutcome.toResultData(nowSeconds()))
        endChildSession(handle.childSessionId, finalOutcome.status)
        return finalOutcome
    }

    /** TurnResult → entry contract (asal `_run_single_child` + `_build_result_entry`). */
    private suspend fun mapTurnResult(
        item: PreparedChild,
        taskIndex: Int,
        result: TurnResult,
        startNanos: Long,
        startedAtSec: Double
    ): ChildOutcome {
        val handle = item.handle
        val duration = elapsedSeconds(startNanos)
        return when (result.status) {
            TurnStatus.Completed -> ChildOutcome(
                taskIndex = taskIndex,
                subagentId = handle.subagentId,
                childSessionId = handle.childSessionId,
                status = "completed",
                summary = trimSummary(result.finalMessage?.content.orEmpty()),
                error = null,
                failureReason = null,
                exitReason = "completed",
                truncated = result.truncated,
                iterations = result.iterations,
                inputTokens = result.inputTokens,
                outputTokens = result.outputTokens,
                durationSeconds = duration,
                startedAt = startedAtSec
            )
            TurnStatus.Partial -> {
                val direct = result.finalMessage?.content?.takeIf { it.isNotBlank() }
                if (direct != null) {
                    // Kata hua (length) aakhri jawab — asal me yeh
                    // completed + truncated hai.
                    ChildOutcome(
                        taskIndex = taskIndex,
                        subagentId = handle.subagentId,
                        childSessionId = handle.childSessionId,
                        status = "completed",
                        summary = trimSummary(direct),
                        error = null,
                        failureReason = null,
                        exitReason = "completed",
                        truncated = true,
                        iterations = result.iterations,
                        inputTokens = result.inputTokens,
                        outputTokens = result.outputTokens,
                        durationSeconds = duration,
                        startedAt = startedAtSec
                    )
                } else {
                    // Iteration budget khatm — summary DB ke aakhri
                    // assistant text se (asal interrupted/budget
                    // wala vyavhaar: jo kaam hua woh summary hai).
                    val partial = lastAssistantText(handle.childSessionId)
                    if (!partial.isNullOrBlank()) {
                        ChildOutcome(
                            taskIndex = taskIndex,
                            subagentId = handle.subagentId,
                            childSessionId = handle.childSessionId,
                            status = "completed",
                            summary = trimSummary(partial),
                            error = null,
                            failureReason = null,
                            exitReason = "max_iterations",
                            truncated = true,
                            iterations = result.iterations,
                            inputTokens = result.inputTokens,
                            outputTokens = result.outputTokens,
                            durationSeconds = duration,
                            startedAt = startedAtSec
                        )
                    } else {
                        ChildOutcome(
                            taskIndex = taskIndex,
                            subagentId = handle.subagentId,
                            childSessionId = handle.childSessionId,
                            status = "failed",
                            summary = null,
                            error = result.error ?: "Subagent did not produce a response.",
                            failureReason = result.errorKind,
                            exitReason = "max_iterations",
                            truncated = true,
                            iterations = result.iterations,
                            inputTokens = result.inputTokens,
                            outputTokens = result.outputTokens,
                            durationSeconds = duration,
                            startedAt = startedAtSec
                        )
                    }
                }
            }
            TurnStatus.Failed -> ChildOutcome(
                taskIndex = taskIndex,
                subagentId = handle.subagentId,
                childSessionId = handle.childSessionId,
                status = "failed",
                summary = null,
                error = result.error ?: "Subagent did not produce a response.",
                failureReason = result.errorKind,
                exitReason = "error",
                truncated = result.truncated,
                iterations = result.iterations,
                inputTokens = result.inputTokens,
                outputTokens = result.outputTokens,
                durationSeconds = duration,
                startedAt = startedAtSec
            )
        }
    }

    private fun failedOutcome(
        item: PreparedChild,
        taskIndex: Int,
        error: String,
        failureReason: String?,
        startNanos: Long,
        startedAtSec: Double
    ): ChildOutcome = ChildOutcome(
        taskIndex = taskIndex,
        subagentId = item.handle.subagentId,
        childSessionId = item.handle.childSessionId,
        status = "failed",
        summary = null,
        error = error,
        failureReason = failureReason,
        exitReason = "error",
        truncated = false,
        iterations = 0,
        inputTokens = 0,
        outputTokens = 0,
        durationSeconds = elapsedSeconds(startNanos),
        startedAt = startedAtSec
    )

    /** Child ke session ka aakhri asal assistant text (aadha natija). */
    private suspend fun lastAssistantText(sessionId: String): String? {
        return try {
            sessionDao.getMessages(sessionId)
                .lastOrNull { it.role == "assistant" && !it.content.isNullOrBlank() }
                ?.content
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun endChildSession(sessionId: String, reason: String) {
        try {
            sessionDao.endSession(sessionId, nowSeconds(), reason)
        } catch (e: Exception) {
            // Session band na ho toh bhi natija waisa hi rehta hai.
        }
    }

    private fun elapsedSeconds(startNanos: Long): Double =
        (System.nanoTime() - startNanos) / 1_000_000_000.0

    // ------------------------------------------------------------------
    // Child system prompt (asal `_build_child_system_prompt`)
    // ------------------------------------------------------------------

    private fun buildChildSystemPrompt(context: String?, handle: SubagentHandle): String {
        val parts = ArrayList<String>()
        parts += "You are a focused subagent working on a specific delegated task."
        if (!context.isNullOrBlank()) {
            parts += "\nCONTEXT:\n$context"
        }
        parts += COMPLETION_INSTRUCTIONS
        if (handle.role == ROLE_ORCHESTRATOR) {
            parts += ORCHESTRATOR_BLOCK +
                "NOTE: You are at depth ${handle.depth}. The delegation tree is capped " +
                "at max_spawn_depth=$MAX_SPAWN_DEPTH. Your own children will be leaves " +
                "(cannot delegate further) because they will reach the maximum nesting " +
                "depth. The system manages this automatically; no parameter override " +
                "is available.\n\n" +
                "Your session id is \"${handle.childSessionId}\". When you call " +
                "delegate_task, pass session_id=\"${handle.childSessionId}\" — the " +
                "runtime derives your delegation depth from it."
        }
        return parts.joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Control actions: list / result / steer / stop
    // ------------------------------------------------------------------

    private fun list(): String {
        lifecycle.cleanupTerminal()
        val records = lifecycle.list()
        return ToolJson.ok {
            put("count", records.size)
            put("subagents", buildJsonArray {
                for (rec in records) add(recordJson(rec))
            })
        }
    }

    private fun recordJson(rec: SubagentRecord): JsonObject = buildJsonObject {
        put("subagent_id", rec.handle.subagentId)
        put("session_id", rec.handle.childSessionId)
        rec.handle.parentSessionId?.let { put("parent_session_id", it) }
        rec.handle.delegationId?.let { put("delegation_id", it) }
        put("goal", rec.handle.goalPreview)
        put("state", rec.state.name.lowercase())
        put("role", rec.handle.role)
        put("depth", rec.handle.depth)
        rec.startedAt?.let { put("started_at", it) }
        rec.completedAt?.let { put("completed_at", it) }
        rec.result?.summary?.let { put("summary_preview", it.take(SUMMARY_PREVIEW_CHARS)) }
        rec.result?.errorMessage?.let { put("error", it) }
    }

    private fun result(args: JsonObject): String {
        val delegationId = with(ToolJson) { args.string("delegation_id") }
            ?.takeIf { it.isNotBlank() }
            ?: return ToolJson.error(
                "action='result' ko 'delegation_id' chahiye (background spawn ke jawab se)."
            )
        val ids = delegationSubagents(delegationId)
            ?: return ToolJson.error("delegation '$delegationId' nahi mila.")
        val records = ids.mapNotNull { lifecycle.record(it) }
        if (records.isEmpty()) {
            return ToolJson.error(
                "delegation '$delegationId' ke records saaf ho chuke hain (retention)."
            )
        }
        val done = records.count { it.state.isTerminal() }
        return if (done < records.size) {
            ToolJson.ok {
                put("delegation_id", delegationId)
                put("status", "running")
                put("total", records.size)
                put("completed", done)
                put("results", buildJsonArray {
                    for (rec in records) {
                        if (rec.state.isTerminal()) add(recordEntryJson(rec))
                    }
                })
            }
        } else {
            ToolJson.ok {
                put("delegation_id", delegationId)
                put("status", "completed")
                put("total", records.size)
                put("completed", done)
                put("results", buildJsonArray {
                    for (rec in records) add(recordEntryJson(rec))
                })
            }
        }
    }

    /** Khatm hue record se wahi entry jo sync spawn lautata hai. */
    private fun recordEntryJson(rec: SubagentRecord): JsonObject {
        val r = rec.result
        return buildJsonObject {
            put("task_index", r?.taskIndex ?: subagentIdIndex(rec.handle.subagentId))
            put("subagent_id", rec.handle.subagentId)
            put("session_id", rec.handle.childSessionId)
            put(
                "status",
                r?.status ?: if (rec.state.isTerminal()) "failed" else "running"
            )
            r?.summary?.let { put("summary", it) }
            r?.errorMessage?.let { put("error", it) }
            r?.failureReason?.let { put("failure_reason", it) }
            put("exit_reason", r?.exitReason ?: "error")
            put("truncated", r?.truncated ?: false)
            put("api_calls", r?.iterations ?: 0)
            put("duration_seconds", r?.durationSeconds ?: 0.0)
            put("tokens", buildJsonObject {
                put("input", r?.inputTokens ?: 0L)
                put("output", r?.outputTokens ?: 0L)
            })
        }
    }

    private fun steer(args: JsonObject): String {
        val subagentId = with(ToolJson) { args.string("subagent_id") }
            ?.takeIf { it.isNotBlank() }
            ?: return ToolJson.error("action='steer' ko 'subagent_id' chahiye.")
        val message = with(ToolJson) { args.string("message") }
            ?.takeIf { it.isNotBlank() }
            ?: return ToolJson.error("action='steer' ko 'message' chahiye.")
        val rec = lifecycle.record(subagentId)
            ?: return ToolJson.error("subagent '$subagentId' nahi mila.")
        return when (rec.state) {
            SubagentState.PENDING, SubagentState.STARTING -> {
                pendingSteers.merge(subagentId, message) { old, new -> old + "\n" + new }
                ToolJson.ok {
                    put("subagent_id", subagentId)
                    put("delivered", "queued")
                    put(
                        "note",
                        "Course correction queued — it will be added to the child's " +
                            "context when it starts."
                    )
                }
            }
            SubagentState.RUNNING -> ToolJson.error(
                "steer is child par nahi lag sakta: Android roop me child ek hi turn " +
                    "chalta hai aur beech me sandesh ghusane ka raasta agent loop me " +
                    "nahi hai. Child ko stop karke naye goal ke saath dobara delegate karo."
            )
            else -> ToolJson.error(
                "subagent '$subagentId' khatm ho chuka hai " +
                    "(state=${rec.state.name.lowercase()}) — steer nahi lag sakta."
            )
        }
    }

    private fun stop(args: JsonObject): String {
        val subagentId = with(ToolJson) { args.string("subagent_id") }
            ?.takeIf { it.isNotBlank() }
            ?: return ToolJson.error("action='stop' ko 'subagent_id' chahiye.")
        val rec = lifecycle.record(subagentId)
            ?: return ToolJson.error("subagent '$subagentId' nahi mila.")
        if (rec.state.isTerminal()) {
            return ToolJson.error(
                "subagent '$subagentId' pehle hi khatm hai " +
                    "(state=${rec.state.name.lowercase()})."
            )
        }
        lifecycle.setState(subagentId, SubagentState.CANCEL_REQUESTED)
        // Turn cancel (agent ke andar ka job + InterruptBus nishan)
        // aur manager ka coroutine job — dono raaste (asal hard
        // interrupt ka Android roop).
        runningAgents[subagentId]?.cancelTurn(rec.handle.childSessionId)
        runningJobs[subagentId]?.cancel()
        return ToolJson.ok {
            put("accepted", true)
            put("subagent_id", subagentId)
            put("state", "cancel_requested")
            put(
                "note",
                "Child is being stopped; its partial result returns as an " +
                    "'interrupted' entry (sync call me wahi entry, background me " +
                    "action='result' se)."
            )
        }
    }

    // ------------------------------------------------------------------
    // Background delegation ledger
    // ------------------------------------------------------------------

    private fun rememberDelegation(delegationId: String, subagentIds: List<String>) {
        synchronized(delegationsLock) {
            delegations[delegationId] = subagentIds
            // Asal `_MAX_RETAINED_COMPLETED` (50): sabse purane
            // KHATM delegations pehle hat-te hain; chal rahe kabhi nahi.
            while (delegations.size > MAX_RETAINED_DELEGATIONS) {
                val oldestDone = delegations.entries.firstOrNull { (_, ids) ->
                    ids.all { lifecycle.isTerminal(it) }
                } ?: break
                delegations.remove(oldestDone.key)
            }
        }
    }

    private fun delegationSubagents(delegationId: String): List<String>? =
        synchronized(delegationsLock) { delegations[delegationId] }

    private fun newDelegationId(): String =
        "deleg-" + UUID.randomUUID().toString().take(8)

    private fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0

    companion object {
        const val TOOL_NAME = "delegate_task"

        /** Child ke session rows ka source nishan. */
        const val SOURCE_SUBAGENT = "subagent"

        const val ROLE_LEAF = "leaf"
        const val ROLE_ORCHESTRATOR = "orchestrator"

        /**
         * Asal `delegation.max_spawn_depth` ka default (MAX_DEPTH):
         * parent (0) → child (1) flat; isse gehra abhi band hai.
         */
        const val MAX_SPAWN_DEPTH = 1

        /** Asal `delegation.orchestrator_enabled` default — chalu. */
        const val ORCHESTRATOR_ENABLED = true

        /** Asal `delegation.max_concurrent_children` config default. */
        const val MAX_CONCURRENT_CHILDREN = 10

        /** Asal async executor ka default — ek saath chalne wale children. */
        const val MAX_PARALLEL_CHILDREN = 3

        /** Asal DEFAULT_MAX_ITERATIONS — ek child ka iteration budget. */
        const val DEFAULT_CHILD_MAX_ITERATIONS = 250

        /** Asal DEFAULT_MAX_SUMMARY_CHARS — ek summary ki zyada se zyada lambai. */
        const val MAX_SUMMARY_CHARS = 24_000

        /** Asal `_parse_timeout` ka floor — timeout kam se kam 30s. */
        const val MIN_TIMEOUT_SECONDS = 30

        /** Asal `_MAX_RETAINED_COMPLETED` (async store) — khatm delegations ki seema. */
        const val MAX_RETAINED_DELEGATIONS = 50

        /** Batch goal ki kam se kam lambai (multi-task) — asal `_MIN_BATCH_GOAL_LEN`. */
        const val MIN_BATCH_GOAL_LEN = 10

        /** List me goal preview ki lambai. */
        const val GOAL_PREVIEW_CHARS = 160

        /** List me summary preview ki lambai. */
        const val SUMMARY_PREVIEW_CHARS = 200

        /**
         * Auzaar jo child ko KABHI nahi milte (asal
         * DELEGATE_BLOCKED_TOOLS ka Android hissa + kanban toolset
         * ki strip): `send_message`/`start_chat` is app me hain hi
         * nahi. `delegate_task` khud is list me hai — HermesApp ka
         * child-registry builder use sirf orchestrator child ke
         * liye chhodta hai.
         */
        val BLOCKED_FOR_CHILDREN: Set<String> = setOf(
            "delegate_task",
            "clarify",
            "memory",
            "cronjob_manage",
            "kanban_show"
        )

        private val PLACEHOLDER_GOAL_RE =
            Regex("^(todo|task\\s*\\d+)$", RegexOption.IGNORE_CASE)

        private val TEMPLATE_MARKER_RE =
            Regex("<[A-Za-z][A-Za-z0-9]*(?:[ _-][A-Za-z0-9]+)+>|\\{[A-Za-z][A-Za-z0-9]*(?:[ _-][A-Za-z0-9]+)+\\}")

        /** Asal `_COMPLETION_INSTRUCTIONS` (delegate_tool_progress) hu-ba-hu. */
        private const val COMPLETION_INSTRUCTIONS =
            "\nComplete this task using the tools available to you. When finished, " +
                "provide a clear, concise summary of:\n" +
                "- What you did\n" +
                "- What you found or accomplished\n" +
                "- Any files you created or modified\n" +
                "- Any issues encountered\n\n" +
                "Important workspace rule: Never assume a repository lives at " +
                "/workspace/... or any other container-style path unless the " +
                "task/context explicitly gives that path. If no exact local path is " +
                "provided, discover it first before issuing git/workdir-specific " +
                "commands.\n\n" +
                "Keep your final summary tight: lead with outcomes, prefer bullet " +
                "points over paragraphs, and don't replay your whole process. Your " +
                "response is returned to the parent agent as a summary, and overlong " +
                "summaries crowd out the parent's context window."

        /** Asal `_ORCHESTRATOR_BLOCK` (delegate_tool_progress) hu-ba-hu. */
        private const val ORCHESTRATOR_BLOCK =
            "\n## Subagent Spawning (Orchestrator Role)\n" +
                "You have access to the `delegate_task` tool and CAN spawn your own " +
                "subagents to parallelize independent work.\n\n" +
                "WHEN to delegate:\n" +
                "- The goal decomposes into 2+ independent subtasks that can run in " +
                "parallel (e.g. research A and B simultaneously).\n" +
                "- A subtask is reasoning-heavy and would flood your context with " +
                "intermediate data.\n\n" +
                "WHEN NOT to delegate:\n" +
                "- Single-step mechanical work — do it directly.\n" +
                "- Trivial tasks you can execute in one or two tool calls.\n" +
                "- Re-delegating your entire assigned goal to one worker (that's just " +
                "pass-through with no value added).\n\n" +
                "Coordinate your workers' results and synthesize them before reporting " +
                "back to your parent. You are responsible for the final summary, not " +
                "your workers.\n\n"
    }
}

// ---------------------------------------------------------------------------
// Summary budget — asal `_apply_summary_budget` ka static-ceiling
// hissa: ek summary [DelegateTaskTool.MAX_SUMMARY_CHARS] se lambi ho
// toh ~75% head / ~25% tail (line kinare par kata hua) + footer.
// Poora text disk par spill asal me hota hai; Android roop me spill
// NAHI hai (footer me sirf ginati).
// ---------------------------------------------------------------------------

private fun trimSummary(summary: String): String {
    val cap = DelegateTaskTool.MAX_SUMMARY_CHARS
    if (summary.length <= cap) return summary
    val headBudget = (cap * 0.75).toInt()
    val tailBudget = cap - headBudget
    var head = summary.substring(0, headBudget)
    var tail = summary.substring(summary.length - tailBudget)
    val headNl = head.lastIndexOf('\n')
    if (headNl > headBudget * 0.5) head = head.substring(0, headNl)
    val tailNl = tail.indexOf('\n')
    if (tailNl >= 0 && tailNl < tailBudget * 0.5) tail = tail.substring(tailNl + 1)
    return head +
        "\n\n[... middle omitted — see footer ...]\n\n" +
        tail +
        "\n\n──────── [SUMMARY TRUNCATED] ────────\n" +
        "Showing ${head.length} chars (head) + ${tail.length} chars (tail) " +
        "of ${summary.length} total — trimmed to protect the parent's context window.\n" +
        "─────────────────────────────────────"
}
