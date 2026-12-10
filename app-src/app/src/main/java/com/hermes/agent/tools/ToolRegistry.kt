package com.hermes.agent.tools

import com.hermes.agent.agent.MiddlewareContext
import com.hermes.agent.agent.MiddlewareKinds
import com.hermes.agent.agent.MiddlewareRegistry
import com.hermes.agent.agent.applyToolRequestMiddleware
import com.hermes.agent.agent.runToolExecutionMiddleware
import com.hermes.agent.providers.FunctionDefinitionDto
import com.hermes.agent.providers.ToolDefinitionDto
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Tool registry — FINAL_PLAN Kadam 5.
 *
 * Asal roop: `tools/registry.py` + `model_tools.py` + `toolsets.py`
 * (notes/tools §3). Har tool ka wohi khayal rahega: naam + JSON schema +
 * handler + uplabdhata-jaanch (check_fn), aur toolset wali chhaant.
 *
 * ⭐ FINAL_PLAN §2 ki sudhaar: dispatch LOCAL handler chalata hai —
 * OkHttp se nahi. OkHttp sirf un tools ke ANDAR lagega jo khud network
 * par jate hain.
 *
 * Niyam (tools/AGENTS.md):
 * - Har handler JSON string lautata hai — galti par bhi, crash nahi.
 * - Ek tool model ko sirf tab dikhta hai jab uska toolset chuna gaya
 *   ho (asal: "a tool is only exposed if a toolset names it").
 * - `check_fn` (yaha `isAvailable()`) reachability/opt-in batata hai,
 *   surface nahi — `definitions(toolsets)` me dono jaanch lagti hain.
 * - `dispatch()` ek hi jagah hai jaha ApprovalGate lagta hai.
 */
interface ToolHandler {
    /** Model ko dikhne wala naam. */
    val name: String

    /** Model ko dikhane wala chhota bayan (na ho toh khaali). */
    val description: String
        get() = ""

    /** Tool ke arguments ka JSON schema (model ko bhejne ke liye). */
    val schemaJson: String

    /** Jin toolsets me yeh tool aata hai (chhaant ke liye). */
    val toolsets: Set<String>
        get() = emptySet()

    /** Phone par yeh tool asal me uplabdh hai ya nahi (asal check_fn). */
    fun isAvailable(): Boolean

    /**
     * Is handler ko dispatch ka sessionId args me chahiye (default
     * false). Session-scoped tools (jaise `react_to_message`, jise
     * pata hona chahiye kis conversation par react karna hai) yeh
     * true karte hain — dispatch tab args me `"session_id"` jod
     * deta hai (na ho toh; model ne de diya ho toh wahi rehta hai).
     * Asal me session key ambient env (`HERMES_SESSION_KEY`) se
     * milti thi; Android me dispatch ke paas wahi sessionId hota
     * hai (HermesAgent.runToolCall se).
     */
    val needsSessionId: Boolean
        get() = false

    /** Asal kaam — local chalega. Args JSON string me aayenge. */
    suspend fun execute(argsJson: String): String
}

/** execute_code gate ki description — asal `_EXECUTE_CODE_DESCRIPTION` akshar-ba-akshar. */
const val EXECUTE_CODE_DESCRIPTION: String =
    "execute_code script execution. The script can spawn subprocesses or " +
        "mutate files without passing through terminal command approval; approval is one-shot for this run."

class ToolRegistry(
    /** Khatarnak kaam se pehle anumati — na ho toh gate nahi lagta. */
    private val approvalGate: ApprovalGate? = null,
    /** File tools ka sandbox root — gate ki BLOCKED jaanch ke liye. */
    private val fileRoot: File? = null,
    /** §1 middleware registry (asal `hermes_cli/middleware.py` ki
     * parat) — na ho toh tool middleware kabhi nahi chalta aur
     * dispatch pehle ki tarah seedha chalta hai. */
    private val middlewareRegistry: MiddlewareRegistry? = null
) {
    private val tools = LinkedHashMap<String, ToolHandler>()

    /** Gate (HermesAgent wiring ke liye — smart approval / yolo / interrupt). */
    fun approvalGate(): ApprovalGate? = approvalGate

    fun register(tool: ToolHandler) {
        tools[tool.name] = tool
    }

    fun registerAll(handlers: Iterable<ToolHandler>) {
        for (handler in handlers) register(handler)
    }

    fun find(name: String): ToolHandler? = tools[name]

    private fun isToolAvailable(handler: ToolHandler): Boolean = try {
        handler.isAvailable()
    } catch (_: Throwable) {
        false
    }

    fun available(): List<ToolHandler> = tools.values.filter { isToolAvailable(it) }

    /** Chune hue toolsets ke uplabdh tools (toolset + check_fn dono). */
    fun availableIn(toolsets: Set<String>): List<ToolHandler> =
        tools.values.filter { handler ->
            handler.toolsets.intersect(toolsets).isNotEmpty() && isToolAvailable(handler)
        }

    /**
     * Model ko bhejne wale tool definitions (OpenAI function-calling
     * roop) — Kadam 3 ka agent loop yahi bhejta hai. Khaali ho toh
     * khaali list (loop phir `tools` field hi nahi bhejta).
     */
    fun definitions(): List<ToolDefinitionDto> = definitionsFor(available())

    /** Chune hue toolsets ki definitions (API server yahi istemal karta hai). */
    fun definitions(toolsets: Set<String>): List<ToolDefinitionDto> =
        definitionsFor(availableIn(toolsets))

    private fun definitionsFor(handlers: List<ToolHandler>): List<ToolDefinitionDto> =
        handlers.map { handler ->
            val params = try {
                Json.Default.parseToJsonElement(handler.schemaJson).jsonObject
            } catch (e: Exception) {
                null
            }
            ToolDefinitionDto(
                function = FunctionDefinitionDto(
                    name = handler.name,
                    description = handler.description.takeIf { it.isNotBlank() },
                    parameters = params
                )
            )
        }

    /**
     * Ek tool call chalao — local dispatch (FINAL_PLAN §2 sudhaar).
     * Naam na mile ya tool uplabdh na ho toh galti wali JSON string;
     * gate BLOCKED/NEEDS_APPROVAL (mana/timeout) par bhi wahi.
     * Cancellation (turn roka gaya) phir se uthegi — nigalni nahi hai.
     *
     * `autoDenyApproval` (§1 background review): bina user ke saamne
     * chalne wale pass ke liye — NEEDS_APPROVAL wala kaam anumati
     * maange bina khud mana ho jata hai (asal background_review ka
     * `_bg_review_auto_deny`); live turn ka vyavhaar nahi badalta.
     */
    suspend fun dispatch(
        name: String,
        argsJson: String,
        autoDenyApproval: Boolean = false,
        sessionId: String = ""
    ): String {
        val handler = tools[name]
            ?: return ToolJson.error("galti: auzaar '$name' nahi mila")
        if (!isToolAvailable(handler)) {
            return ToolJson.error("galti: auzaar '$name' is phone par uplabdh nahi hai")
        }
        // §1 tool request middleware — badle hue args hi aage
        // gate aur execution ko dikhte hain (asal
        // `apply_tool_request_middleware` ka kram: rewrite hooks/
        // guardrails/approvals/execution se PEHLE hota hai; asal
        // call site ki tarah yaha bhi fail-open — middleware ki
        // gadbad par asal args hi aage jate hain).
        var effectiveArgsJson = argsJson
        val mwRegistry = middlewareRegistry
        if (mwRegistry != null &&
            mwRegistry.hasMiddleware(MiddlewareKinds.TOOL_REQUEST)
        ) {
            val parsed = ToolJson.parseArgs(argsJson)
            val result = try {
                applyToolRequestMiddleware(
                    mwRegistry,
                    name,
                    parsed,
                    MiddlewareContext(sessionId = sessionId)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (result != null && result.changed) {
                effectiveArgsJson = result.payload.toString()
            }
        }
        // §1 tool execution middleware — asal dispatch (gate +
        // execute) ko lapet-ta hai (asal `run_tool_execution_
        // middleware` authorized dispatch ko lapet-ta hai); kuch
        // darj na ho toh seedha wahi dispatch.
        if (mwRegistry != null &&
            mwRegistry.hasMiddleware(MiddlewareKinds.TOOL_EXECUTION)
        ) {
            val parsedArgs = ToolJson.parseArgs(effectiveArgsJson)
            return runToolExecutionMiddleware(
                mwRegistry,
                name,
                parsedArgs,
                ToolJson.parseArgs(argsJson),
                MiddlewareContext(sessionId = sessionId)
            ) { effectiveArgs ->
                gatedExecute(handler, name, effectiveArgs.toString(), autoDenyApproval, sessionId)
            }
        }
        return gatedExecute(handler, name, effectiveArgsJson, autoDenyApproval, sessionId)
    }

    /**
     * Gate + asal execute — dispatch ka andar wala hissa (tool
     * execution middleware isiliye lapet-ta hai taaki anumati
     * wala raasta bhi chain ke andar rahe, asal ki tarah).
     */
    private suspend fun gatedExecute(
        handler: ToolHandler,
        name: String,
        argsJson: String,
        autoDenyApproval: Boolean,
        sessionId: String = ""
    ): String {
        val gate = approvalGate
        if (gate != null) {
            when (gate.classify(name, argsJson, fileRoot)) {
                ApprovalRisk.BLOCKED -> return ToolJson.error(
                    "galti: auzaar '$name' yeh kaam nahi kar sakta (mana hua kaam)"
                )
                ApprovalRisk.NEEDS_APPROVAL -> {
                    if (autoDenyApproval) {
                        return ToolJson.error(
                            "galti: auzaar '$name' ko anumati chahiye — background review me " +
                                "anumati khud se mana hoti hai (auto-deny), kaam nahi hoga"
                        )
                    }
                    // Smart gate + human wait ke liye command/description/
                    // pattern — asal `check_dangerous_command` /
                    // `check_execute_code_guard` ke jaise.
                    val parsed = ToolJson.parseArgs(argsJson)
                    var command: String? = null
                    var description: String? = null
                    var patternKey: String = ""
                    when (name) {
                        "terminal" -> {
                            command = with(ToolJson) { parsed.string("command") }
                            val finding = command?.let { gate.detectDangerous(it) }
                            description = finding?.description
                            patternKey = finding?.patternKey ?: ""
                        }
                        "execute_code" -> {
                            command = with(ToolJson) { parsed.string("code") }
                            description = EXECUTE_CODE_DESCRIPTION
                            patternKey = "execute_code"
                        }
                    }
                    val outcome = gate.requestApproval(
                        toolName = name,
                        summary = approvalSummary(name, argsJson),
                        argsJson = argsJson,
                        sessionId = sessionId,
                        command = command,
                        description = description,
                        patternKey = patternKey,
                        patternKeys = listOf(patternKey).filter { it.isNotEmpty() },
                        autoDeny = autoDenyApproval
                    )
                    if (!outcome.approved) {
                        return ToolJson.error(deniedMessage(name, outcome, description))
                    }
                }
                ApprovalRisk.ALLOWED -> { /* seedha chalega */ }
            }
        }
        return try {
            // Session-scoped handler: dispatch ka sessionId args me
            // jodo (na ho toh) — handler ko conversation ka pata
            // chale (react_to_message jaisi tools ke liye).
            var executeArgsJson = argsJson
            if (handler.needsSessionId && sessionId.isNotBlank()) {
                val parsed = ToolJson.parseArgs(argsJson)
                if (parsed["session_id"] == null) {
                    executeArgsJson = Json.Default.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject {
                            for ((key, value) in parsed) put(key, value)
                            put("session_id", sessionId)
                        }
                    )
                }
            }
            handler.execute(executeArgsJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            ToolJson.error(
                "galti: auzaar '$name' chalte hue fail — ${e.message ?: e::class.simpleName}"
            )
        }
    }

    /**
     * Mana hui approval ka model-facing sandesh — asal gate ke
     * BLOCKED texts ke jaise (smart-denied / withdrawn / notify-fail
     * / timeout alag-alag batate hain, taaki agent adapt kar sake).
     * `/deny <reason>` ka reason bhi judta hai.
     */
    private fun deniedMessage(
        name: String,
        outcome: ApprovalOutcome,
        description: String?
    ): String {
        val reasonPart = outcome.reason?.takeIf { it.isNotBlank() }
            ?.let { " (wajah: $it)" } ?: ""
        val breaker = outcome.breakerAddendum
        return when {
            outcome.notifyFailed ->
                "BLOCKED: Failed to send approval request to user. Do NOT retry."
            outcome.cancelled != null ->
                "galti: auzaar '$name' ki anumati wapas le li gayi (${outcome.cancelled}) — user deny nahi hai; kaam ruka$reasonPart"
            outcome.smartDenied ->
                "BLOCKED by smart approval: ${description ?: name}. The command was assessed as genuinely " +
                    "dangerous. Do NOT retry.$breaker$reasonPart"
            else ->
                "galti: auzaar '$name' ke liye anumati nahi mili — kaam ruka$breaker$reasonPart"
        }
    }

    /** Approval dialog me dikhne wala ek-line bayan. */
    private fun approvalSummary(name: String, argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val detail = when (name) {
            "write_file", "patch" ->
                with(ToolJson) { args.string("path") }?.let { "file: $it" } ?: ""
            "memory" ->
                with(ToolJson) { args.string("action") }?.let { "memory $it" } ?: "memory"
            "terminal" ->
                with(ToolJson) { args.string("command") }?.take(80)?.let { "terminal: $it" } ?: "terminal"
            else -> ""
        }
        return listOf(name, detail).filter { it.isNotBlank() }.joinToString(" — ")
    }
}
