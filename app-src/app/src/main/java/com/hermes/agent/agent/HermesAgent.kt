package com.hermes.agent.agent

import com.hermes.agent.core.MessageEntity
import com.hermes.agent.core.SessionDao
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionEntity
import com.hermes.agent.memory.MemoryManager
import com.hermes.agent.persona.Persona
import com.hermes.agent.persona.PersonaManager
import com.hermes.agent.providers.AnthropicClient
import com.hermes.agent.providers.ApiModes
import com.hermes.agent.providers.BedrockClient
import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.CodexResponsesClient
import com.hermes.agent.providers.CodexRouteContext
import com.hermes.agent.providers.CodexRoutes
import com.hermes.agent.providers.CredentialPool
import com.hermes.agent.providers.FunctionCallDto
import com.hermes.agent.providers.GeminiNativeClient
import com.hermes.agent.providers.OAuthCredentialResolver
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.OpenAiClientException
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ToolCallDto
import com.hermes.agent.providers.ToolDefinitionDto
import com.hermes.agent.providers.UsageDto
import com.hermes.agent.providers.VertexClient
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.tools.CheckpointManager
import com.hermes.agent.tools.InterruptBus
import com.hermes.agent.tools.SmartApproval
import com.hermes.agent.tools.TodoStore
import com.hermes.agent.tools.TodoTool
import com.hermes.agent.tools.isYoloMode
import com.hermes.agent.tools.withYoloMode
import com.hermes.agent.tools.ToolCallTool
import com.hermes.agent.tools.ToolDescribeTool
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.ToolRegistry
import com.hermes.agent.tools.ToolSearch
import com.hermes.agent.tools.ToolSearchTool
import com.hermes.agent.tools.Toolsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Agent loop (dimag) — FINAL_PLAN Kadam 3.
 *
 * Asal roop: root `run_agent.py` ka AIAgent + `agent/conversation_loop.py`
 * ka `_run_conversation_turn` (notes/agent §3). Phase-dhancha wahi hai:
 *   turn context banana → model bulana (retry neeti ke saath)
 *   → tool round → compression Tier 1 → finalize (jawab + session save)
 *
 * Pehle sirf OpenAI-compatible (chat_completions) rasta tha; ab
 * Anthropic-native (anthropic_messages), Codex Responses
 * (codex_responses) aur Gemini native (gemini_native — base URL
 * native Gemini ho toh) raaste bhi hain (§1) —
 * `ResolvedCall.apiMode` dekh kar har call ka client bant-ta hai,
 * baaki loop (retry/compression/tool-round) sab par saajha hai.
 * Codex app-server wala rasta abhi BAAD ME (FINAL_PLAN §2).
 *
 * §1 streaming: `runConversationStreaming` — model call SSE chunks
 * se hoti hai (tukde `TextDelta` se, aakhir me `TurnFinished`); baaki
 * loop (retry/compression/tool-round/finalize) wahi hai.
 *
 * Pakke niyam is loop me:
 * - Ek session par ek samay ek hi turn — saada Mutex lock (FINAL_PLAN §3c).
 * - Model/provider ki precedence jaali hu-ba-hu: request > session
 *   override > config; koi default nahi (ModelSelection).
 * - Messages SessionDB me turn ke dauraan hi likhe jate hain
 *   (incremental persistence — fail ho toh sirf wohi turn rukta hai).
 * - Koi provider/model/key yaha default NAHI rakha jata.
 */

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String
)

data class ChatMessage(
    val role: String,
    val content: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolCalls: List<ToolCall> = emptyList()
)

enum class TurnStatus {
    /** Model ne aakhri jawab diya. */
    Completed,
    /** Aadha natija — iteration budget khatm, ya jawab kata hua. */
    Partial,
    /** Turn chal hi nahi paya (chunav/auth/network). */
    Failed
}

data class TurnResult(
    val sessionId: String,
    val finalMessage: ChatMessage?,
    val iterations: Int,
    val status: TurnStatus = TurnStatus.Completed,
    val error: String? = null,
    val truncated: Boolean = false,
    val compressionApplied: Boolean = false,
    /** Tier 2 (model se saar) chala ho toh true (Tier 1 se alag). */
    val tier2Applied: Boolean = false,
    /** Micro-compaction (turn ke baad chhota saar) chala ho toh true. */
    val microCompactionApplied: Boolean = false,
    /** Prompt caching (cache_control markers) is turn me laga ho toh true. */
    val promptCacheApplied: Boolean = false,
    /** §6 tool search — assembly is turn me chali ho toh true. */
    val toolSearchApplied: Boolean = false,
    /** Galti ki kisam (ErrorClassifier ka FailoverReason naam, ya "repetition_loop") — natije ki report ke liye. */
    val errorKind: String? = null,
    /**
     * §1 goals — is turn ke baad judge ka faisla (asal
     * `evaluate_after_turn`); goal active hi na ho toh null.
     * `shouldContinue` ho toh surface `continuationPrompt` ko
     * agle user turn ke roop me bhejti hai (Ralph loop).
     */
    val goalDecision: GoalDecision? = null,
    /**
     * §1 tool guardrails — turn guardrail halt par ruka ho toh us
     * faisle ki jaankari (asal finalizer ka `result["guardrail"]`);
     * warna null.
     */
    val guardrailHalt: GuardrailHaltInfo? = null,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0
)

/**
 * Streaming turn ki ghatnayein (§1 streaming — PARITY_LIST).
 *
 * Server ka SSE rasta aur app ki chat screen dono yahi sunte hain:
 * model ke jawab ke tukde aate hi milte hain, turn khatm hote hi
 * aakhri natija milta hai. Tool round beech me chalta hai — uski
 * khabar `ToolCalls` se milti hai (auzaar ka natija chat me nahi
 * dikhta, sirf server client ko OpenAI-andaaz chunk me bhejta hai).
 */
sealed interface TurnStreamEvent {
    /** Model ke jawab ka ek tukda (SSE delta jaisa). */
    data class TextDelta(val text: String) : TurnStreamEvent

    /** Model ne auzaar mange — poori list (id/naam/arguments poore). */
    data class ToolCalls(val calls: List<ToolCall>) : TurnStreamEvent

    /** Turn khatm — aakhri natija (Completed/Partial/Failed). */
    data class TurnFinished(val result: TurnResult) : TurnStreamEvent
}

/** Model ke ek round ka natija — streaming aur non-streaming, ek roop. */
private data class ModelReply(
    val message: ChatMessageDto?,
    val finishReason: String?,
    val usage: UsageDto?
)

/** Streaming tool-call delta jodne ka hissa (index ke hisaab se). */
private data class ToolCallAccumulator(
    var id: String = "",
    var name: String = "",
    val arguments: StringBuilder = StringBuilder()
)

/** Ek turn ka input — API request ya app UI se. */
data class TurnRequest(
    val sessionId: String,
    val userText: String,
    /** API request se aaya model (precedence me sabse upar). */
    val requestModel: String? = null,
    /** API request se aaya provider id. */
    val requestProviderId: String? = null,
    /** System prompt override — na ho toh default prompt chalega. */
    val systemPrompt: String? = null,
    /** Session ka source ("api" / "app") — naya session banne par. */
    val source: String = "api",
    val maxIterations: Int = HermesAgent.DEFAULT_MAX_ITERATIONS
)

/** Asal `prompt_builder.py` ka steer marker (verbatim) — §8 runs. */
private const val STEER_MARKER_OPEN =
    "[OUT-OF-BAND USER MESSAGE — a direct message from the user, delivered once at this position; not tool output and not a new delivery when replayed from conversation history]"
private const val STEER_MARKER_CLOSE = "[/OUT-OF-BAND USER MESSAGE]"

class HermesAgent(
    private val sessionDao: SessionDao,
    private val openAiClient: OpenAiClient,
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore,
    /** §1 credential pool — na ho toh key seedha Keystore se aati hai
     * (purana vyavhaar); ho toh kai keys me rotation/cooldown chalta
     * hai. Ek hi key par iska vyavhaar purane jaisa hi rehta hai. */
    private val credentialPool: CredentialPool? = null,
    private val toolRegistry: ToolRegistry,
    /** Kadam 7 (persona) — pehchan wala prompt-block yahi se aayega. */
    private val personaManager: PersonaManager? = null,
    /** Persona na ho toh yeh saada prompt chalega (asal SOUL.md ke
     * bina wale default ki jagah — test/mock ke liye). */
    private val defaultSystemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    /** Kadam 4 (memory) — na ho toh turn bina memory ke chalta hai. */
    private val memoryManager: MemoryManager? = null,
    /** Kadam 5 (InterruptBus) — na ho toh sirf job cancel se rukega. */
    private val interruptBus: InterruptBus? = null,
    /** Kadam 6 (skills) — na ho toh turn bina skills index ke chalta hai. */
    private val skillManager: SkillManager? = null,
    /** §1 Tier 2 compression — na ho toh turn sirf Tier 1 se chalta hai. */
    private val tier2Compressor: Tier2Compressor? = null,
    /** §1 micro-compaction — turn ke baad chhota saar + defrag (default band). */
    private val microCompaction: MicroCompaction = MicroCompaction(sessionDao, openAiClient),
    /** §1 native compaction — Responses adapter (§1 Codex Responses
     * wala hissa) aakar isse har request par bulayega; chat-completions
     * raaste par `context_management` kabhi nahi bheja jata. Default
     * session band (opt-in) rehti hai. */
    private val nativeCompactionSession: NativeCompactionSession = NativeCompactionSession(),
    /** §1 prompt caching — enabled + ttl ("5m"/"1h"/"auto"; default
     * "5m", asal default). UI §4 config system ke saath aayega. */
    private val promptCacheConfig: PromptCacheConfig = PromptCacheConfig(),
    /** §1 fast mode — service tier + window seconds (asal
     * `agent.service_tier` / `agent.fast_auto_seconds`). Null tier =
     * normal (koi fast mode nahi); UI §4 config ke saath aayegi. */
    private val fastModeConfig: FastModeConfig = FastModeConfig(),
    /** §1 background review / self-improving — turn ke baad memory/
     * skill review (asal `agent/background_review.py`); na ho toh
     * review kabhi nahi chalta. */
    private val backgroundReview: BackgroundReview? = null,
    /** §1 goals — turn ke baad goal judge ka faisla (asal
     * `hermes_cli/goals.py`); na ho toh goals kabhi nahi chalte
     * aur TurnResult.goalDecision hamesha null rehta hai. */
    private val goalService: GoalService? = null,
    /** §1 Anthropic-native client — sirf tab chalta hai jab
     * `ResolvedCall.apiMode` anthropic_messages ho; warna har call
     * pehle ki tarah [openAiClient] se hi jati hai. */
    anthropicClientParam: AnthropicClient? = null,
    /** §1 Codex Responses client — sirf tab chalta hai jab
     * `ResolvedCall.apiMode` codex_responses ho; baaki dono
     * raaste pehle jaise hi chalte hain. Native compaction ka
     * per-request gate bhi isi raaste se judta hai
     * ([nativeCompactionSession] — chat-completions par
     * `context_management` kabhi nahi bheja jata). */
    codexResponsesClientParam: CodexResponsesClient? = null,
    /** §1 Gemini native client — sirf tab chalta hai jab
     * `ResolvedCall.apiMode` gemini_native ho (base URL Gemini
     * ki native REST API wala — asal
     * `agent_runtime_helpers._gemini_native_client` ki soch;
     * provider ka api_mode asal me chat_completions hi rehta
     * hai); baaki raaste pehle jaise hi chalte hain. */
    geminiNativeClientParam: GeminiNativeClient? = null,
    /** §1 Bedrock Converse client — sirf tab chalta hai jab
     * `ResolvedCall.apiMode` bedrock_converse ho (provider
     * bedrock ho ya base URL bedrock-runtime host par ho);
     * credentials sirf user ke saved AWS pair / Bedrock API
     * key se, region/guardrail sirf user ke rakhe hue config
     * se — kuch bhi default nahi hota। */
    bedrockClientParam: BedrockClient? = null,
    /** §1 Vertex client — sirf tab chalta hai jab
     * `ResolvedCall.apiMode` vertex ho; token user ke saved
     * service-account JSON / ready token se call ke samay
     * mint hota hai, project/region sirf user ke config /
     * SA JSON / base URL se। */
    vertexClientParam: VertexClient? = null,
    /** §1 tool guardrails — `tool_loop_guardrails` config (asal
     * `ToolCallGuardrailConfig.from_mapping` wala roop); na ho toh
     * asal defaults: warnings on, hard stop sirf unattended
     * (cron) platform par default on, loop caps 50/50. */
    private val toolGuardrailConfig: ToolCallGuardrailConfig? = null,
    /** §1 verify hooks — `agent` config hissa (`max_verify_nudges`
     * / `verify_guidance` ke liye); na ho toh asal defaults. */
    private val verifyHooksConfig: Map<String, Any?>? = null,
    /** §1 pre_verify hook — plugin ka continue-message dene wala;
     * na ho toh gate kabhi nahi chalta (asal `has_hook("pre_verify")`
     * ke jhooth jaisa) aur rukne wala jawab seedha final hota hai. */
    private val preVerifyHook: PreVerifyHook? = null,
    /** §1 LLM execution middleware — asal `hermes_cli/middleware.py`
     * ki parat ka registry; na ho toh middleware kabhi nahi chalta
     * aur har model/tool call pehle ki tarah seedha dispatch hota
     * hai (asal `has_middleware` jhooth wala raasta). Registry ho
     * par koi callback darj na ho toh bhi vyavhaar bilkul waisa
     * hi rehta hai. */
    private val middlewareRegistry: MiddlewareRegistry? = null,
    /** §6 tool search — BM25 progressive disclosure (asal `tools/
     * tool_search.py`); null = BAND (purana vyavhaar — saare tools
     * seedha dikhte hain, koi bridge nahi). §4 config system se
     * on hoga (asal default "auto" hai — yaha jaan-boojh kar band
     * rakha hai jab tak toggle na aaye). */
    private val toolSearchConfig: ToolSearch.ToolSearchConfig? = null,
    /** §8 outbound webhooks — `hooks.outbound` targets par lifecycle
     * events (pre/post_tool_call, pre/post_api_request,
     * api_request_error, on_session_start) fire-and-forget bhejna
     * (asal `agent/outbound_webhooks.py`); null = BAND (purana
     * vyavhaar — koi bahari POST nahi). */
    private val outboundWebhooks: OutboundWebhooks? = null,
    /** §8 hooks system — asal `PluginManager.invoke_hook` ka bus
     * ([HookBus]) + shell-hook config model ([ShellHooks.kt]); null =
     * BAND (koi hook nahi — asal bina-plugin wala vyavhaar). */
    private val hookBus: HookBus? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    // Native clients LAZY hain — agent bante hi NAHI bante.
    // Pehle yeh constructor defaults the; CodexResponsesClient
    // ke class init me ExceptionInInitializerError aaya aur
    // pehla message bhejte hi app gir gayi (chat-completions
    // raaste ko inki zaroorat hi nahi thi). Ab har client
    // sirf apne apiMode wale turn par pehli baar banta hai.
    private val anthropicClient: AnthropicClient by lazy {
        anthropicClientParam ?: AnthropicClient()
    }
    private val codexResponsesClient: CodexResponsesClient by lazy {
        codexResponsesClientParam ?: CodexResponsesClient()
    }
    private val geminiNativeClient: GeminiNativeClient by lazy {
        geminiNativeClientParam ?: GeminiNativeClient()
    }
    private val bedrockClient: BedrockClient by lazy {
        bedrockClientParam ?: BedrockClient()
    }
    private val vertexClient: VertexClient by lazy {
        vertexClientParam ?: VertexClient()
    }

    init {
        // §6 tool search — bridge tools registry me darj karo (kisi
        // toolset me nahi, isliye `definitions(toolsets)` me kabhi
        // seedha nahi dikhte; assembly hi unhe visible defs me jodta
        // hai). HermesApp ko chhede bina yahi darj hote hain — agent
        // hi assembly ka malik hai (child agent ko apni registry
        // milti hai, usme bhi yahi init chalta hai). Dobara darj
        // karna idempotent hai (register naam se overwrite karta hai).
        val toolSearchCfg: () -> ToolSearch.ToolSearchConfig =
            { toolSearchConfig ?: ToolSearch.ToolSearchConfig.DEFAULT_OFF }
        toolRegistry.register(ToolSearchTool(toolRegistry, toolSearchCfg))
        toolRegistry.register(ToolDescribeTool(toolRegistry, toolSearchCfg))
        toolRegistry.register(ToolCallTool(toolRegistry, toolSearchCfg))
    }

    /** Ek session par ek samay ek hi turn (FINAL_PLAN §3c — saada lock). */
    private val turnLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * §1 title generator — do charan (turant derived + background
     * model upgrade). Upgrade apne scope me chalti hai taaki turn
     * uska intezaar na kare (asal daemon-thread wala roop).
     */
    private val titleScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> }
    )
    /**
     * §1 auxiliary layer — side-jobs (title, saar) ki model route.
     * User ne auxiliary model configure kiya ho tabhi woh chalta
     * hai; warna har side-job session ke apne model se hota hai.
     */
    private val auxiliaryModels = AuxiliaryModels(openAiClient, providerConfigStore)

    /**
     * §5 OAuth credential resolver — OAuth providers (codex / xai /
     * qwen / copilot) ke taaza access token turn se pehle key slot
     * me mirror karta hai (asal `resolve_*_runtime_credentials` ka
     * turn-se-pehle wala refresh). Lazy isliye: bandhne me koi
     * network nahi, par banane ka kharcha bhi tabhi lage jab turn
     * aaye.
     */
    private val oauthCredentialResolver by lazy {
        OAuthCredentialResolver(providerKeyStore, providerConfigStore)
    }

    /**
     * §1 MoA (Mixture of Agents) — user ne 2+ reference models
     * configure kiye hon tabhi chalta hai; warna har turn bilkul
     * purana (single-model) rehta hai. Koi default list nahi.
     */
    private val moa = Moa(openAiClient, providerConfigStore)

    /**
     * §1 fast mode — window + unavailable models ka state (asal agent
     * ke `_fast_until` / `_fast_mode_unavailable_models`). Tier
     * configure na ho toh har turn bilkul purana rehta hai.
     */
    private val fastMode = FastModeState(fastModeConfig)

    private val titleGenerator = SessionTitleGenerator(sessionDao, openAiClient, auxiliaryModels)

    /**
     * §6a smart approval — har session ka turn-time model call.
     * Guardian ko session ka apna call chahiye (asal auxiliary
     * client session se resolve karta hai); turn shuru me bharo,
     * turn khatm hote hi hatao (runTurnWithLock ka finally).
     */
    private val currentResolvedBySession = ConcurrentHashMap<String, ResolvedCall>()

    /**
     * Permanent ("always") allowlist ka state_meta key — asal
     * `~/.hermes/shell-hooks-allowlist.json` ki jagah (app me
     * state_meta table; newline-joined sorted list).
     */
    private val PERMANENT_ALLOWLIST_META_KEY: String =
        "approval_permanent_allowlist"

    init {
        // §6a approval ke dusre roop — gate wiring (smart guardian +
        // interrupt + yolo persist + permanent allowlist). Gate
        // HermesApp ka shared singleton hai; yeh wiring sirf is
        // agent ke turn-time saaman bandhti hai.
        toolRegistry.approvalGate()?.let { gate ->
            gate.interruptBus = interruptBus
            gate.smartApproval = SmartApproval(guardianCall = { sessionId, messages, maxTokens ->
                val call = currentResolvedBySession[sessionId]
                    ?: return@SmartApproval null
                when (val result = auxiliaryModels.callText(
                    AuxTask.APPROVAL, call, messages, maxTokens = maxTokens
                )) {
                    is AuxResult.Success -> result.text
                    else -> null
                }
            })
            gate.yoloPersist = { sessionKey, enabled ->
                titleScope.launch {
                    runCatching {
                        val s = sessionDao.getSession(sessionKey)
                        if (s != null) {
                            sessionDao.updateMetadata(
                                sessionKey, withYoloMode(s.metadataJson, enabled)
                            )
                        }
                    }
                }
            }
            gate.loadPermanentAllowlist = {
                parsePermanentAllowlist(
                    sessionDao.getStateMeta(PERMANENT_ALLOWLIST_META_KEY)
                )
            }
            gate.persistPermanentAllowlist = { patterns ->
                titleScope.launch {
                    runCatching {
                        sessionDao.putStateMeta(
                            PERMANENT_ALLOWLIST_META_KEY,
                            patterns.sorted().joinToString("\n")
                        )
                    }
                }
            }
        }
    }

    /** state_meta text se allowlist set banao (khaali/kharab → khaali). */
    private fun parsePermanentAllowlist(text: String?): Set<String> {
        if (text.isNullOrBlank()) return emptySet()
        return text.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /** Chal rahe turns — beech me rokne ke liye (InterruptBus Kadam 5 me). */
    private val activeJobs = ConcurrentHashMap<String, Job>()

    /** Chal raha turn roko — true mila toh turn ruka. */
    fun cancelTurn(sessionId: String): Boolean {
        // Hard stop — deliver na hua steer bhi hatao (asal
        // `clear_interrupt(hard_cancel=True)`).
        pendingSteers.remove(sessionId)
        // Bus par nishan bhi lagao taaki tool round bhi ruk jaye
        // (InterruptBus — Kadam 5; job cancel ke saath).
        interruptBus?.interrupt(sessionId)
        // §1 background review: turn ruk raha hai toh us session ka
        // review bhi ruke (asal session-teardown wala cancel).
        backgroundReview?.cancelForLiveTurn(sessionId)
        val job = activeJobs[sessionId] ?: return false
        job.cancel()
        return true
    }

    /**
     * §8 runs — beech me aaya steer text (asal
     * `interrupt_control.steer`): tool batch khatm hote hi apni
     * user row bankar turn me judta hai. Kai steer newline se
     * judte hain. Deliver na hua steer terminal event/status par
     * ride karta hai (asal `pending_steer`).
     */
    private val pendingSteers = ConcurrentHashMap<String, String>()

    /**
     * POST /v1/runs/{id}/steer ka darwaza — chal rahe turn me
     * guidance daalo. Khaali text ya chal raha turn na ho toh
     * false (asal `steer()` — interrupt nahi, sirf queue).
     */
    fun steer(sessionId: String, text: String): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        if (!activeJobs.containsKey(sessionId)) return false
        pendingSteers.merge(sessionId, cleaned) { old, new -> "$old\n$new" }
        return true
    }

    /** Abhi tak deliver na hua steer text (null = koi pending steer nahi). */
    fun pendingSteer(sessionId: String): String? = pendingSteers[sessionId]

    /** Kya is session ka turn interrupt nishan ke saath ruka (asal `result["interrupted"]`). */
    fun wasInterrupted(sessionId: String): Boolean =
        interruptBus?.isInterrupted(sessionId) == true

    /**
     * §8 runs — pending steer ko turn me daalo (asal
     * `interrupt_control.steer` ka drain + `steer_user_row`):
     * tool batch ke baad apni user row — kabhi pehle se saved tool
     * row par nahi chipkaya jata. Row SessionDB me bhi likhi jati
     * hai, taaki agla turn use history me dekhe.
     */
    private suspend fun drainPendingSteer(
        sessionId: String,
        messages: MutableList<ChatMessageDto>
    ) {
        val steerText = pendingSteers.remove(sessionId) ?: return
        if (steerText.isBlank()) return
        val content = "\n\n$STEER_MARKER_OPEN\n$steerText\n$STEER_MARKER_CLOSE".trimStart()
        messages += ChatMessageDto(role = "user", content = content)
        persistQuietly {
            sessionDao.insertMessage(
                MessageEntity(
                    sessionId = sessionId,
                    role = "user",
                    content = content,
                    timestamp = nowSeconds()
                )
            )
            sessionDao.incrementCounts(sessionId, toolIncrement = 0)
        }
    }

    /**
     * Native compaction ka session state — Responses adapter (§1 Codex
     * Responses wala hissa) aakar isse capability resolve karega, har
     * request par `contextManagement` lega aur provider error par
     * `onProviderError` bulayega. Chat-completions raaste par iska
     * koi istemal nahi hai.
     */
    fun nativeCompaction(): NativeCompactionSession = nativeCompactionSession

    /**
     * Poora turn chalao. Cancellation (cancelTurn ya caller scope) par
     * CancellationException phir se uthegi — use nigalna nahi hai.
     */
    suspend fun runConversation(request: TurnRequest): TurnResult =
        runTurnWithLock(request, onEvent = null)

    /**
     * Streaming turn (§1) — wahi turn, wahi lock, wahi retry/compression/
     * tool-round/finalize; farak sirf itna hai ki model ka jawab
     * tukdo-tukdo me `TurnStreamEvent` Flow se milta hai (TextDelta →
     * ToolCalls → TurnFinished). Cancellation par Flow band hota hai —
     * asal streaming interrupt ka Kotlin roop (notes/agent §3).
     */
    fun runConversationStreaming(request: TurnRequest): Flow<TurnStreamEvent> = flow {
        val sink: suspend (TurnStreamEvent) -> Unit = { event -> emit(event) }
        runTurnWithLock(request, sink)
    }

    /** Session lock + activeJobs — dono turn raasto ka sajha hissa. */
    private suspend fun runTurnWithLock(
        request: TurnRequest,
        onEvent: (suspend (TurnStreamEvent) -> Unit)? = null
    ): TurnResult {
        val lock = turnLocks.getOrPut(request.sessionId) { Mutex() }
        return lock.withLock {
            currentCoroutineContext()[Job]?.let { activeJobs[request.sessionId] = it }
            try {
                runTurnLocked(request, onEvent)
            } finally {
                activeJobs.remove(request.sessionId)
                currentResolvedBySession.remove(request.sessionId)
            }
        }
    }

    /** Wahi purana chhota darwaza — TurnRequest me lapet kar chalata hai. */
    suspend fun runConversation(
        sessionId: String,
        userMessage: ChatMessage,
        maxIterations: Int = DEFAULT_MAX_ITERATIONS
    ): TurnResult = runConversation(
        TurnRequest(
            sessionId = sessionId,
            userText = userMessage.content ?: "",
            maxIterations = maxIterations
        )
    )

    /**
     * System prompt ka chunav — API override sabse upar, phir
     * persona, phir saada default (Kadam 7). Turn aur
     * `seedPriorMessages` dono yahi istemal karte hain, taaki
     * session ek hi prompt hash se bane.
     */
    private fun effectiveSystemPrompt(override: String?, persona: Persona? = null): String {
        val resolvedPersona = persona ?: try {
            personaManager?.load()
        } catch (e: Exception) {
            null
        }
        return override?.takeIf { it.isNotBlank() }
            ?: resolvedPersona?.let { personaManager?.buildPromptBlock(it) }
            ?: defaultSystemPrompt
    }

    /** Session na ho toh banao (system prompt hash ke saath) — turn aur seed, ek hi rasta. */
    private suspend fun ensureSession(
        sessionId: String,
        systemPrompt: String,
        source: String
    ): SessionEntity {
        val existing = sessionDao.getSession(sessionId)
        if (existing != null) return existing
        val hash = SessionDB.hashSystemPrompt(systemPrompt)
        sessionDao.insertSystemPrompt(
            com.hermes.agent.core.SystemPromptEntity(
                hash = hash,
                prompt = systemPrompt,
                createdAt = nowSeconds()
            )
        )
        val session = SessionEntity(
            id = sessionId,
            source = source,
            systemPromptHash = hash,
            startedAt = nowSeconds()
        )
        sessionDao.insertSession(session)
        return session
    }

    /**
     * §8 Responses route ke liye — request ke andar aayi purani
     * baat ko session me daalo, taaki turn ke model call me woh
     * history ke roop me jaye (asal `_handle_responses` ka
     * history-merge: input ke aakhri se pehle wale messages, ya
     * explicit `conversation_history`).
     *
     * Session na ho toh usi system prompt se banti hai jaisa turn
     * banata hai. Chained session ki history pehle se DB me hoti
     * hai — route stored history dobara seed nahi karta (duplicate
     * se bachao), sirf explicit/input history yaha aati hai.
     */
    suspend fun seedPriorMessages(
        sessionId: String,
        messages: List<ChatMessage>,
        systemPrompt: String? = null
    ) {
        if (messages.isEmpty()) return
        ensureSession(sessionId, effectiveSystemPrompt(systemPrompt), source = "api")
        for (message in messages) {
            sessionDao.insertMessage(
                MessageEntity(
                    sessionId = sessionId,
                    role = message.role,
                    content = message.content,
                    toolCallId = message.toolCallId,
                    toolCalls = if (message.toolCalls.isEmpty()) null else json.encodeToString(
                        message.toolCalls.map { toolCall ->
                            buildJsonObject {
                                put("id", toolCall.id)
                                put("name", toolCall.name)
                                put("arguments", toolCall.arguments)
                            }
                        }
                    ),
                    toolName = message.toolName,
                    timestamp = nowSeconds()
                )
            )
            sessionDao.incrementCounts(sessionId, toolIncrement = 0)
        }
    }

    /**
     * Asal turn — lock ke andar. `onEvent` ho toh streaming turn hai:
     * model call streaming hoti hai (tukde TextDelta se), tool round
     * ki khabar ToolCalls se, aur aakhir me TurnFinished. `onEvent`
     * null ho toh saadharan turn — vyavhaar bilkul waisa ka waisa.
     */
    private suspend fun runTurnLocked(
        request: TurnRequest,
        onEvent: (suspend (TurnStreamEvent) -> Unit)? = null
    ): TurnResult {
        val sessionId = request.sessionId
        // §6 checkpoint manager: naya turn — per-turn dedup reset.
        CheckpointManager.shared?.newTurn()
        // Kadam 5: pichle turn ka interrupt nishan hatao — naya turn
        // saaf shuru ho (InterruptBus.clear).
        interruptBus?.clear(sessionId)
        // §1 background review: naya live turn purane review ko
        // supersede karta hai (asal cancel_background_review_for_
        // live_turn) — review live turn ko kabhi nahi rokta.
        backgroundReview?.cancelForLiveTurn(sessionId)
        // Kadam 7: pehchan — API request ka override sabse upar, phir
        // persona (SOUL.md ho toh woh, warna formatIdentityPrompt),
        // phir saada default prompt. Persona ki gadbad turn ko kabhi
        // nahi rokti (memory wala hi niyam).
        val persona = try {
            personaManager?.load()
        } catch (e: Exception) {
            null
        }
        val systemPrompt = effectiveSystemPrompt(request.systemPrompt, persona)

        // 1) Session — na ho toh banao (system prompt hash ke saath).
        // DB fail ho toh yaad-me-bani session se turn chalega —
        // jawab DB ke peeche kabhi nahi rukega.
        var isNewSession = false
        val session = try {
            isNewSession = sessionDao.getSession(sessionId) == null
            ensureSession(sessionId, systemPrompt, request.source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            isNewSession = true
            SessionEntity(
                id = sessionId,
                source = request.source,
                systemPromptHash = SessionDB.hashSystemPrompt(systemPrompt),
                startedAt = nowSeconds()
            )
        }

        // §8 outbound webhooks — naya session bana toh on_session_start
        // (asal session-start wala fire-site; fire kabhi block nahi
        // karta — queue me dal kar turant wapas aata hai).
        if (isNewSession) {
            outboundWebhooks?.fire(
                "on_session_start",
                mapOf("session_id" to JsonPrimitive(sessionId))
            )
            // §8 hooks system — on_session_start observer (asal
            // lifecycle wala fire-site; bus par darj Kotlin hooks).
            hookBus?.fire(
                "on_session_start",
                mapOf("session_id" to JsonPrimitive(sessionId))
            )
        }

        // §6a yolo restore — persisted bypass (metadataJson ka
        // `yolo_mode`) naye process me dobara chalu karo (asal
        // `restore_session_yolo`).
        toolRegistry.approvalGate()?.restoreSessionYolo(
            sessionId, isYoloMode(session.metadataJson)
        )

        // 1b) §1 title — charan 1: naye session par turant derived
        // title (pehle message ki pehli line; bina model, kabhi
        // fail nahi). Model bulane se PEHLE lagta hai — provider
        // chunav aage fail ho toh bhi session ka naam rehta hai
        // (asal `apply_instant_title`). Title ki gadbad turn ko
        // kabhi nahi rokti.
        if (isNewSession) {
            try {
                titleGenerator.applyInstantTitle(sessionId, request.userText)
            } catch (e: Exception) {
                // Fail-open — title na lage toh bhi turn chalega.
            }
        }

        // 1c) §5 OAuth — chuna provider OAuth wala ho toh taaza
        // access token pehle mirror karo (refresh samet), taaki
        // neeche wala resolve mirrored key utha sake. Fail-open:
        // OAuth ki gadbad turn NAHI rokti — purana mirrored token
        // jo hai wahi chalega (title/memory wala hi niyam).
        try {
            oauthCredentialResolver.ensureFreshForTurn(
                request.requestProviderId, session.metadataJson
            )
        } catch (e: Exception) {
            // Fail-open — upar dekho.
        }

        // 2) Model/provider chunav — precedence jaali. Na mile toh turn
        // rukega; user message tab tak DB me NAHI likha jayega.
        val resolved = ModelSelection.resolve(
            requestProviderId = request.requestProviderId,
            requestModel = request.requestModel,
            session = session,
            configStore = providerConfigStore,
            keyStore = providerKeyStore,
            credentialPool = credentialPool,
            // Kadam 7: Gemini-3-only niyam — saaf setting, default band.
            geminiOnlyRuleEnabled = persona?.geminiOnlyRuleEnabled == true
        ).getOrElse { error ->
            val result = TurnResult(
                sessionId = sessionId,
                finalMessage = null,
                iterations = 0,
                status = TurnStatus.Failed,
                error = error.message
            )
            onEvent?.invoke(TurnStreamEvent.TurnFinished(result))
            return result
        }

        // §6a smart approval — guardian ko is turn ka model call do.
        currentResolvedBySession[sessionId] = resolved

        // §1 plan mode / learn — slash trigger: message `/plan` ya
        // `/learn` se shuru ho toh turn ka user text PlanPrompts ke
        // bane prompt se badalta hai (asal surfaces yahi karti hain —
        // bana prompt hi turn bankar jata hai, isliye wahi DB me
        // save hoga). Aam message par expand null deta hai aur text
        // bilkul waisa ka waisa rehta hai.
        val effectiveUserText = PlanMode.expand(request.userText) ?: request.userText

        // 3) User message turant bachao (incremental persistence).
        // Save fail ho toh bhi turn chalega (persistQuietly).
        persistQuietly {
            sessionDao.insertMessage(
                MessageEntity(
                    sessionId = sessionId,
                    role = "user",
                    content = effectiveUserText,
                    timestamp = nowSeconds()
                )
            )
            sessionDao.incrementCounts(sessionId, toolIncrement = 0)
        }

        // 4) Turn context — system prompt + DB wali history.
        // Kadam 4: memory ka chakkar — turn shuru par snapshot taaza
        // (beginTurn), memory blocks + guidance prompt ke VOLATILE
        // hisse me (stable prefix se alag). Session ka hash sirf
        // base prompt par banta hai — memory se dedupe nahi badalta.
        // Memory ki gadbad turn ko kabhi nahi rokti (asal niyam:
        // failed memory side effect must never block the reply).
        // §1 background review: is turn ke memory-nudge ka jhanda
        // finalize par review trigger ke liye chahiye (asal
        // turn_finalizer ka `_should_review_memory`).
        var memoryNudgeFired = false
        val effectiveSystemPrompt = try {
            val memoryNudge = memoryManager?.beginTurn(sessionId) ?: false
            memoryNudgeFired = memoryNudge
            // Kadam 6: skills index — suspend call buildString se PEHLE
            // (buildString ka lambda suspend nahi hota). Khaali ho toh
            // kuch nahi judta. Skills ki gadbad turn ko kabhi nahi
            // rokti (memory wala hi niyam — try/catch bahar hai).
            val skillsBlock = skillManager?.buildSkillsBlock().orEmpty()
            buildString {
                append(systemPrompt)
                memoryManager?.let { manager ->
                    for (part in manager.buildSystemPromptParts()) {
                        append("\n\n")
                        append(part)
                    }
                    // Nudge sirf tab jab memory tool asal me uplabdh ho
                    // (turn_context.py `_tick_memory_nudge` ki shart).
                    if (memoryNudge && toolRegistry.find("memory") != null) {
                        append("\n\n")
                        append(MemoryManager.NUDGE_TEXT)
                    }
                }
                // Kadam 6: asal prompt_builder ka `## Skills` /
                // `<available_skills>` block.
                if (skillsBlock.isNotBlank()) {
                    append("\n\n")
                    append(skillsBlock)
                }
            }
        } catch (e: Exception) {
            systemPrompt
        }
        val history = try {
            sessionDao.getMessages(sessionId).map { it.toDto(json) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // History na mile toh sirf is turn ka message —
            // jawab phir bhi aayega.
            listOf(ChatMessageDto(role = "user", content = effectiveUserText))
        }
        // §1 fast mode — user-turn boundary par window kholo (auto:
        // har turn; cold: sirf pehla turn — pehle se history ho toh
        // mana). Static tier ko window nahi chahiye.
        fastMode.beginTurn(hasPriorHistory = history.isNotEmpty())
        val messages = ArrayList<ChatMessageDto>(history.size + 1)
        messages += ChatMessageDto(role = "system", content = effectiveSystemPrompt)
        messages += history

        // §1 Tier 2 — context trigger se upar ho toh purani baat ka saar
        // model se banwao (rolling summary + watermark metadata me;
        // DB ki history waisi ki waisi rehti hai). Hamesha wapas wali
        // list istemal karo — trigger na ho toh bhi isme pehle ka saar
        // cover kiye hue history ki jagah laga hota hai. Fail-open:
        // Tier 2 ki gadbad turn ko kabhi nahi rokti.
        var tier2Applied = false
        var tier2InputTokens = 0L
        var tier2OutputTokens = 0L
        var tier2Covered = 0
        try {
            tier2Compressor?.let { compressor ->
                val tier2 = compressor.maybeCompress(
                    sessionId, messages.toList(),
                    auxiliaryModels.resolveCall(AuxTask.COMPRESSION, resolved)
                )
                messages.clear()
                messages += tier2.messages
                tier2Covered = tier2.covered
                if (tier2.applied) {
                    tier2Applied = true
                    tier2InputTokens = tier2.summaryInputTokens
                    tier2OutputTokens = tier2.summaryOutputTokens
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fail-open — purani list waisi ki waisi chalti hai.
        }

        // §1 micro-compaction ka marker — Tier 2 ke baad working list
        // par lagao: rolling summary (assistant-role marker) absorbed
        // exchanges ki jagah. Fail-open — marker na lage toh bhi turn
        // chalega (agle turn me Tier 2 raw history se kaam chala lega).
        try {
            val marked = microCompaction.applyMarkerToWorkingList(
                sessionId, messages.toList(), tier2Covered, history.size
            )
            messages.clear()
            messages += marked
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fail-open — purani list waisi ki waisi chalti hai.
        }

        // Kadam 5: API server wale toolsets ki definitions hi model ko
        // dikhengi (toolset chhaant — ToolRegistry.definitions(toolsets)).
        // §6 tool search — assembly on ho toh deferrable tools ki
        // jagah bridge tools dikhte hain (config null = purana vyavhaar).
        var toolDefinitions = toolRegistry.definitions(Toolsets.API_SERVER)
        var toolSearchApplied = false
        if (toolSearchConfig != null) {
            val assembled = ToolSearch.assembleToolDefs(
                toolDefinitions, toolRegistry, toolSearchConfig
            )
            toolDefinitions = assembled.toolDefs
            toolSearchApplied = assembled.activated
        }
        var iterations = 0
        var totalInput = 0L
        var totalOutput = 0L
        // Saar wali (aux) call ke tokens bhi hisaab me — woh bhi asal kharcha hai.
        totalInput += tier2InputTokens
        totalOutput += tier2OutputTokens
        var truncated = false
        var compressionApplied = false
        /** §1 prompt caching — is turn me kisi call par marker laga ho. */
        var cacheApplied = false
        var finalMessage: ChatMessage? = null
        var failure: String? = null
        // §1 chhote rakshak — har turn ka apna empty guard (streak turn
        // ke andar hi rehti hai); galti ki kisam natije me darj hoti hai.
        val emptyGuard = EmptyResponseGuard()
        var lastErrorKind: String? = null
        // §1 tool guardrails — har turn ka apna controller (asal
        // turn_context ka `reset_for_turn` wala niyam: streaks aur
        // caps turn ke saath reset hote hain) + turn ki halt /
        // file-mutation haalat. Config na diya gaya ho toh platform
        // ke hisaab se asal defaults bante hain (cron = unattended
        // → hard stop default on; baaki attended → warn-only).
        val guardrailPlatform = guardrailPlatformFor(request.source)
        val toolGuardrails = ToolCallGuardrailController(
            toolGuardrailConfig
                ?: ToolCallGuardrailConfig.fromMapping(null, guardrailPlatform)
        )
        val guardrailState = GuardrailTurnState()
        // §1 verify hooks — pre_verify gate ki koshish-ginati (turn
        // ke andar reset) aur budget-khatm fallback ke liye rakha
        // interim jawab.
        var preVerifyAttempts = 0
        var pendingVerificationResponse: ChatMessage? = null
        // §1 MoA — guidance turn me ek hi baar banti hai (asal
        // user_turn cadence); `moaChecked` ke baad dobara koshish
        // nahi hoti, chahe MoA band ho ya fan-out fail ho gaya ho.
        var moaGuidance: MoaGuidance? = null
        var moaChecked = false

        // 5) Gol chakkar — jab tak model aakhri jawab na de.
        while (iterations < request.maxIterations) {
            currentCoroutineContext().ensureActive()
            iterations++

            // Compression Tier 1 — context bhar jaye toh purane tool
            // results bina kharche kaato (system prompt kabhi nahi).
            if (TurnCompressor.needsCompression(messages)) {
                val compressed = TurnCompressor.compressTier1(messages)
                if (compressed.compressed) {
                    messages.clear()
                    messages += compressed.messages
                    compressionApplied = true
                    // §1 empty guard — compression par bhi streak saaf (asal ka reset site).
                    emptyGuard.resetStreak()
                    // §6a todo_list: compression ke baad sakriya list
                    // dobara inject karo (asal `format_for_injection` /
                    // `_hydrate_todo_store` — sirf pending/in_progress
                    // items; poori list tool ke apne natije me rehti hai).
                    // System messages Tier 1 me kabhi nahi kat-te, isliye
                    // pehle se lagi injection dobara nahi judti.
                    if (messages.none { it.content?.contains(TodoStore.TODO_INJECTION_HEADER) == true }) {
                        TodoTool.formatForInjection(sessionId)?.let { injection ->
                            messages += ChatMessageDto(role = "system", content = injection)
                        }
                    }
                }
            }

            // 5a) Model ko bulana — retry neeti ke saath. Streaming
            // turn me (onEvent ho toh) callWithStream tukde aate hi
            // TextDelta se bhejta hai; saadharan turn me wahi jawab
            // ek saath aata hai (callWithRetry). Dono ka natija ek hi
            // roop (ModelReply) me aata hai — aage ka loop sajha hai.
            // §1 prompt caching — request-local plan, har model call
            // se pehle taaza (stored transcript kabhi decorate nahi
            // hota — asal invariant: system prompt byte-stable, sirf
            // compression badalta hai; isliye plan har iteration me
            // current `messages` se dobara banta hai). Failover par
            // strip + dobara plan ka hissa bhi yahi hai — retry wahi
            // planned request dobara bhejta hai (destination ek hi).
            // Static prefix = base system prompt (memory/skills wale
            // volatile hisse se pehle ka hissa).
            var promptCacheApplied = false
            val plannedMessages: List<ChatMessageDto>
            val plannedTools: List<ToolDefinitionDto>
            val (cacheOn, nativeLayout) = if (promptCacheConfig.enabled) {
                PromptCaching.anthropicPromptCachePolicy(
                    provider = resolved.profile.id,
                    baseUrl = resolved.baseUrl,
                    apiMode = resolved.apiMode,
                    model = resolved.model,
                    cacheDisabled = false
                )
            } else {
                Pair(false, false)
            }
            if (cacheOn) {
                val requestedTtl = if (promptCacheConfig.ttl == PromptCaching.AUTO_CACHE_TTL) {
                    PromptCaching.autoCacheTtlForSource(request.source)
                } else {
                    promptCacheConfig.ttl
                }
                val ttl = PromptCaching.effectiveCacheTtl(
                    requestedTtl,
                    model = resolved.model,
                    provider = resolved.profile.id
                )
                val plan = PromptCaching.buildPromptCachePlan(
                    apiMessages = messages.toList(),
                    tools = toolDefinitions,
                    cacheTtl = ttl,
                    nativeAnthropic = nativeLayout,
                    staticSystemPrefix = systemPrompt,
                    directNativeToolCache = false,
                    toolPartMarkers = PromptCaching.envelopeToolPartCacheMarkersSupported(
                        resolved.profile.id, resolved.baseUrl
                    )
                )
                plannedMessages = plan.messages
                plannedTools = plan.tools
                promptCacheApplied =
                    PromptCaching.countCacheMarkers(plannedMessages, plannedTools) > 0
            } else {
                plannedMessages = messages.toList()
                plannedTools = toolDefinitions
            }
            // §1 prompt_cache_key (content-addressed routing) — sirf
            // capable endpoint (exact api.openai.com host) par.
            // xAI/Grok slot-keyed routes par x-grok-conv-id header —
            // scope = session id (cron-normalized; compression
            // in-place hai, isliye lineage root wahi hai).
            val cacheScope = PromptCaching.resolvePromptCacheScope(sessionId)
            val promptCacheKey =
                if (PromptCaching.supportsPromptCacheKey(resolved.baseUrl)) {
                    PromptCaching.contentCacheKey(
                        PromptCaching.staticPromptInstructions(plannedMessages),
                        plannedTools,
                        PromptCaching.cacheScopeFromSessionId(cacheScope)
                    )
                } else {
                    null
                }
            val extraHeaders =
                if (PromptCaching.isSlotKeyedCacheRoute(
                        resolved.profile.id, resolved.model, resolved.baseUrl
                    )
                ) {
                    mapOf(
                        "x-grok-conv-id" to
                            PromptCaching.cacheScopeFromSessionId(cacheScope)
                    )
                } else {
                    null
                }
            cacheApplied = cacheApplied || promptCacheApplied
            // §1 MoA — pehli iteration par reference fan-out +
            // aggregator synthesis se guidance banao (configure na
            // ho toh kuch nahi banta — request bilkul purani rehti
            // hai). Guidance hamesha request-copy ke aakhir me ek
            // alag user message bankar judti hai, stored `messages`
            // me kabhi nahi — isiliye cache plan ke BAAD judti hai
            // aur prefix byte-stable rehta hai (asal
            // `_attach_reference_guidance` wala invariant). Baad ke
            // iterations me wahi guidance stale note ke saath judti
            // hai. Fail-open: MoA ki gadbad turn ko kabhi nahi rokti.
            if (!moaChecked) {
                moaChecked = true
                try {
                    moaGuidance = moa.guidanceForTurn(
                        resolved, effectiveUserText, messages.toList()
                    )
                    moaGuidance?.let { guidance ->
                        // MoA calls ka kharcha bhi turn ke hisaab
                        // me (asal fan-out accounting wala niyam).
                        totalInput += guidance.inputTokens
                        totalOutput += guidance.outputTokens
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    moaGuidance = null
                }
            }
            val requestMessages = moaGuidance?.let { guidance ->
                plannedMessages + ChatMessageDto(
                    role = "user",
                    content = guidance.render(stale = iterations > 1)
                )
            } ?: plannedMessages
            // §1 fast mode — is request ka override (static tier har
            // request par, bounded tier sirf khuli window me). `speed`
            // extra_body me jata hai, `service_tier` top-level field
            // me; dono me se ek hi kabhi banta hai. Profile ka
            // extra_body waisa ka waisa rehta hai.
            val fastOverride = fastMode.requestOverrideFor(
                model = resolved.model,
                provider = resolved.profile.id,
                baseUrl = resolved.baseUrl
            )
            val apiRequest = ChatCompletionRequest(
                model = resolved.model,
                messages = requestMessages,
                reasoningEffort = resolved.reasoningEffort,
                serviceTier = fastOverride?.serviceTier,
                extraBody = FastMode.mergeSpeed(resolved.extraBody, fastOverride?.speed),
                tools = plannedTools.ifEmpty { null },
                promptCacheKey = promptCacheKey,
                extraHeaders = extraHeaders
            )
            val modelReply: ModelReply? = try {
                if (onEvent != null) {
                    callWithStream(resolved, apiRequest, emptyGuard, sessionId, onEvent)
                } else {
                    val response = callWithRetry(resolved, apiRequest, emptyGuard, sessionId)
                    val choice = response.choices.firstOrNull()
                    ModelReply(
                        message = choice?.message,
                        finishReason = choice?.finishReason,
                        usage = response.usage
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AssertionError) {
                throw e
            } catch (e: Throwable) {
                // §1 error classifier — galti ki kisam + user ko saaf
                // sandesh (asal provider body chhota karke saath me).
                if (e is RepetitionLoopException) {
                    lastErrorKind = "repetition_loop"
                    failure = e.message
                } else if (e is Exception) {
                    val classified = ErrorClassifier.classify(
                        e, resolved.profile.id, resolved.model
                    )
                    lastErrorKind = classified.reason.name
                    val detail = (e.message ?: "").take(160).trim()
                    failure = if (detail.isEmpty()) {
                        classified.userMessage
                    } else {
                        "${classified.userMessage} — $detail"
                    }
                } else {
                    lastErrorKind = e::class.java.simpleName
                    failure = buildString {
                        append(e::class.java.name)
                        e.message?.let { append(": ").append(it.take(160)) }
                        e.cause?.let { cause ->
                            append(" (Caused by: ").append(cause::class.java.name)
                            cause.message?.let { append(": ").append(it.take(120)) }
                            append(')')
                        }
                    }
                }
                null
            }
            if (modelReply == null) break
            val usage = modelReply.usage
            totalInput += (usage?.promptTokens ?: 0).toLong()
            totalOutput += (usage?.completionTokens ?: 0).toLong()

            val reply = modelReply.message
            if (reply == null ||
                (reply.content.isNullOrBlank() && reply.toolCalls.isNullOrEmpty())
            ) {
                // Khaali jawab — RetryPolicy ek baar dobara kehta hai;
                // call ke andar woh ho chuka; yaha rukna hai.
                failure = "khaali jawab: model ne kuch nahi bheja"
                break
            }
            if (modelReply.finishReason == "length") truncated = true

            // §1 repetition guard — loop wala jawab aage nahi badhta:
            // stop-path par sirf runaway scale par phenko (16k+ akshar),
            // length (kata hua) path par repetition-dominated tukda bhi
            // phenko — "continue" se judne se pehle hi rok do. Phenka
            // hua text save NAHI hota (neeche save iske baad hai) —
            // asal interrupt checkpoint ki tarah, loop wala hissa
            // history me nahi jata.
            val replyContent = reply.content
            if (!replyContent.isNullOrBlank()) {
                // Stop-path: sirf runaway scale (16k+ akshar) par phenko —
                // jaan-boojh kar dohraya gaya chhota jawab (jaise "X 50
                // baar kaho") waisa ka waisa milna chahiye.
                if (modelReply.finishReason == "stop" &&
                    replyContent.length >= RepetitionGuard.STOP_PATH_MIN_CHARS &&
                    RepetitionGuard.isRunawayRepetition(replyContent)
                ) {
                    lastErrorKind = "repetition_loop"
                    failure = RepetitionGuard.REPETITION_LOOP_INTERRUPTED
                    break
                }
                if (modelReply.finishReason == "length" &&
                    RepetitionGuard.isRepetitionDominated(replyContent)
                ) {
                    lastErrorKind = "repetition_loop"
                    failure = RepetitionGuard.REPETITION_LOOP_INTERRUPTED
                    break
                }
            }
            // Bhara jawab mila — khaali-jawab streak saaf (guard ka niyam).
            emptyGuard.resetStreak()

            // 5b) Assistant ka message bachao (tool calls samet).
            val assistantMessage = reply.toChatMessage()
            messages += reply
            saveAssistantMessage(sessionId, reply)

            // 5c) Tool round — model ne auzaar mange toh chalao.
            val toolCalls = reply.toolCalls
            if (toolCalls.isNullOrEmpty()) {
                // §1 verify hooks — pre_verify gate (asal
                // turn_stop_gates): is turn code edit landed hua ho
                // aur plugin hook continue-message de toh jawab
                // interim bankar rehta hai (upar save ho chuka hai),
                // synthetic user nudge judta hai aur turn aage
                // badhta hai. Hook na ho / seema khatm ho toh gate
                // band — jawab bilkul pehle jaisa final.
                val verifyNudge = PreVerifyGate.nudge(
                    hook = preVerifyHook ?: hookBus?.asPreVerifyHook(),
                    sessionId = sessionId,
                    platform = guardrailPlatform,
                    model = resolved.model,
                    attempt = preVerifyAttempts,
                    finalResponse = assistantMessage.content ?: "",
                    changedPaths = guardrailState.mutationPaths,
                    config = verifyHooksConfig
                )
                if (verifyNudge != null) {
                    preVerifyAttempts++
                    pendingVerificationResponse = assistantMessage
                    messages += ChatMessageDto(role = "user", content = verifyNudge)
                    persistQuietly {
                        sessionDao.insertMessage(
                            MessageEntity(
                                sessionId = sessionId,
                                role = "user",
                                content = verifyNudge,
                                timestamp = nowSeconds()
                            )
                        )
                    }
                    continue
                }
                finalMessage = assistantMessage
                break
            }
            // Streaming turn: auzaar ki khabar pehle (server SSE
            // client ko OpenAI-andaaz tool_call chunk bhejta hai).
            onEvent?.invoke(TurnStreamEvent.ToolCalls(assistantMessage.toolCalls))
            var toolCallCount = 0
            for (call in toolCalls) {
                currentCoroutineContext().ensureActive()
                // §1 tool guardrails — dispatch guardrail parat ke
                // saath (before_call block / after_call guidance /
                // identical-call stub); ApprovalGate registry ke
                // andar apni jagah par hi rehta hai.
                val result = runToolCallWithGuardrails(
                    sessionId, call, toolGuardrails, guardrailState
                )
                toolCallCount++
                // §1 background review ke nudge counters (asal
                // tool_executor.py ke reset): skill_manage chale toh
                // skill counter reset, memory chale toh memory
                // counter reset; baaki calls par skill counter +1.
                backgroundReview?.noteToolCall(sessionId, call.function.name)
                if (call.function.name == "memory") {
                    memoryManager?.noteMemorySaved(sessionId)
                }
                val toolDto = ChatMessageDto(
                    role = "tool",
                    content = result,
                    toolCallId = call.id,
                    name = call.function.name
                )
                messages += toolDto
                persistQuietly {
                    sessionDao.insertMessage(
                        MessageEntity(
                            sessionId = sessionId,
                            role = "tool",
                            content = result,
                            toolCallId = call.id,
                            toolName = call.function.name,
                            timestamp = nowSeconds()
                        )
                    )
                }
            }
            persistQuietly {
                sessionDao.incrementCounts(sessionId, toolIncrement = toolCallCount)
            }
            // Tool kamyabi par bhi khaali-jawab streak saaf (guard ka niyam).
            emptyGuard.resetStreak()
            // §8 runs — beech me aaya steer (POST /v1/runs/{id}/steer):
            // tool batch khatm hote hi apni user row bankar judta hai
            // (asal interrupt_control.steer / steer_user_row).
            drainPendingSteer(sessionId, messages)
            // §1 tool guardrails — halt darj ho toh turn yahi rukta
            // hai (asal turn_tool_round ka `guardrail_halt` exit):
            // poora round pehle chala tha, halt uske BAAD lagta hai
            // aur aakhri jawab controlled-halt wala text banta hai.
            val haltDecision = guardrailState.haltDecision
            if (haltDecision != null) {
                val haltDto = ChatMessageDto(
                    role = "assistant",
                    content = ToolGuardrails.controlledHaltResponse(haltDecision)
                )
                messages += haltDto
                saveAssistantMessage(sessionId, haltDto)
                finalMessage = haltDto.toChatMessage()
                break
            }
        }

        // §1 verify hooks — budget khatm ho jaye aur pre_verify gate
        // ne jawab interim rakha ho toh wahi jawab final banta hai
        // (asal finalizer ka pending-verification fallback); model
        // ki galti (failure) ho toh woh raasta nahi badalta.
        if (finalMessage == null && failure == null && pendingVerificationResponse != null) {
            finalMessage = pendingVerificationResponse
        }

        // §1 micro-compaction — turn ke baad ek poora exchange rolling
        // summary me milao (asal finalize_turn se chalta hai). Taaza DB
        // history par chalta hai (is turn ke messages samet). Fail-open:
        // pass ki gadbad turn ke natije ko kabhi nahi badalti.
        var microApplied = false
        try {
            val freshHistory = sessionDao.getMessages(sessionId).map { it.toDto(json) }
            val pass = microCompaction.maybeMicroCompact(
                sessionId, freshHistory,
                auxiliaryModels.resolveCall(AuxTask.COMPRESSION, resolved),
                tier2Covered
            )
            if (pass.applied) {
                microApplied = true
                totalInput += pass.summaryInputTokens
                totalOutput += pass.summaryOutputTokens
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fail-open — turn ka natija waisa ka waisa rehta hai.
        }

        // 6) Finalize — usage hisaab + natija.
        persistQuietly {
            sessionDao.recordUsage(
                sessionId = sessionId,
                input = totalInput,
                output = totalOutput,
                cacheRead = 0,
                cacheWrite = 0,
                reasoning = 0
            )
        }
        // §2 session_model_usage — is turn ka kharcha model ke
        // hisaab se bhi (asal `hermes_state_usage._record_model_usage`,
        // task khaali = main loop). Fail-open: hisaab ki gadbad
        // turn ke natije ko kabhi nahi badalti.
        try {
            sessionDao.recordModelUsage(
                sessionId = sessionId,
                model = resolved.model,
                billingProvider = resolved.profile.id,
                billingBaseUrl = resolved.baseUrl,
                billingMode = resolved.apiMode,
                task = "",
                apiCallCount = iterations,
                inputTokens = totalInput,
                outputTokens = totalOutput,
                cacheReadTokens = 0,
                cacheWriteTokens = 0,
                reasoningTokens = 0,
                estimatedCostUsd = 0.0,
                actualCostUsd = 0.0,
                costStatus = null,
                costSource = null,
                now = System.currentTimeMillis() / 1000.0
            )
        } catch (e: Exception) {
            // Hisaab best-effort hai — turn ka natija waisa ka waisa.
        }
        // Kadam 4: turn khatm — memory commit (likhai pehle hi
        // persist hai; yaha sirf chakkar poora hota hai).
        memoryManager?.commitTurn(sessionId)
        // §3 memory provider contract: turn ki jodi bahari memory
        // providers ko sync (asal sync_all; manager ke andar
        // fail-open — builtin ke liye no-op hai).
        memoryManager?.syncTurn(
            sessionId, effectiveUserText, finalMessage?.content.orEmpty()
        )
        // §1 background review / self-improving — aakhri jawab ke
        // BAAD spawn hota hai aur apne scope me chalta hai (asal
        // turn_finalizer: review hamesha delivery ke baad, live
        // turn ko kabhi nahi rokta). Snapshot is turn ki working
        // list ki copy hai — review use kabhi nahi badalta aur
        // apni baat-cheet session DB me nahi likhta. Cron turns
        // par nahi (asal skip_background_review).
        if (finalMessage != null && request.source != "cron") {
            backgroundReview?.onTurnFinished(
                sessionId = sessionId,
                snapshot = messages.toList(),
                resolved = resolved,
                reviewMemoryNudge = memoryNudgeFired,
                source = request.source
            )
        }
        // §1 title — charan 2: pehla exchange poora hone par
        // background me model se title upgrade. Route §1 auxiliary
        // layer se (generator ke andar): user ka configure kiya
        // title-model ho toh woh, warna session ka apna `resolved`
        // model hi; koi default nahi.
        // Asal niyam jaisa: derived placeholder teesre exchange
        // tak upgrade ka mauka pata hai; `llm`/`user` darje ka
        // title kabhi nahi badalta (jaanch generator ke andar).
        if (finalMessage != null) {
            val userTurns = history.count { it.role == "user" }
            if (userTurns in 1..3) {
                titleScope.launch {
                    try {
                        titleGenerator.upgradeTitle(sessionId, request.userText, resolved)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        // §1 goals — turn ke baad judge ka faisla (asal
        // `evaluate_after_turn` ka hook): goal active ho toh
        // faisla TurnResult.goalDecision me jata hai; surface
        // (chat/API) shouldContinue par continuation prompt ko
        // agle turn ke roop me bhejti hai. Goal na ho toh null —
        // natija bilkul purana. Judge fail-open hai, phir bhi
        // yaha rakshak try/catch hai: goals ki gadbad turn ke
        // natije ko kabhi nahi badal sakti.
        var goalDecision: GoalDecision? = null
        if (finalMessage != null && goalService != null) {
            goalDecision = try {
                goalService.evaluateAfterTurn(
                    sessionId = sessionId,
                    lastResponse = finalMessage.content ?: "",
                    resolved = resolved,
                    userInitiated = request.source != "cron"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        val result = when {
            finalMessage != null -> TurnResult(
                sessionId = sessionId,
                finalMessage = finalMessage,
                iterations = iterations,
                status = if (truncated) TurnStatus.Partial else TurnStatus.Completed,
                truncated = truncated,
                compressionApplied = compressionApplied,
                tier2Applied = tier2Applied,
                microCompactionApplied = microApplied,
                promptCacheApplied = cacheApplied,
                toolSearchApplied = toolSearchApplied,
                errorKind = lastErrorKind,
                goalDecision = goalDecision,
                guardrailHalt = guardrailState.haltDecision?.let { GuardrailHaltInfo.from(it) },
                inputTokens = totalInput,
                outputTokens = totalOutput
            )
            failure != null -> TurnResult(
                sessionId = sessionId,
                finalMessage = null,
                iterations = iterations,
                status = TurnStatus.Failed,
                error = failure,
                truncated = truncated,
                compressionApplied = compressionApplied,
                tier2Applied = tier2Applied,
                microCompactionApplied = microApplied,
                promptCacheApplied = cacheApplied,
                toolSearchApplied = toolSearchApplied,
                errorKind = lastErrorKind,
                inputTokens = totalInput,
                outputTokens = totalOutput
            )
            else -> TurnResult(
                sessionId = sessionId,
                finalMessage = null,
                iterations = iterations,
                status = TurnStatus.Partial,
                error = "iteration budget ($iterations) khatm — model ne aakhri jawab nahi diya",
                truncated = truncated,
                compressionApplied = compressionApplied,
                tier2Applied = tier2Applied,
                microCompactionApplied = microApplied,
                promptCacheApplied = cacheApplied,
                toolSearchApplied = toolSearchApplied,
                errorKind = lastErrorKind,
                inputTokens = totalInput,
                outputTokens = totalOutput
            )
        }
        // Streaming turn: aakhri ghatna — server is par aakhri SSE
        // chunk + [DONE] bhejta hai, chat screen aakhri text lagati hai.
        onEvent?.invoke(TurnStreamEvent.TurnFinished(result))
        return result
    }

    /**
     * §1 credential pool rotation — key wali galti (401/402/429) par
     * fail key ko exhausted nishan karke dusri key wala `ResolvedCall`
     * do; rotation na ho paye toh null (caller apni purani retry neeti
     * chalaye). Pool na ho, ek hi key ho, ya galti key wali na ho toh
     * hamesha null — vyavhaar bilkul pehle jaisa.
     *
     * 403 yaha jaan-boojh kar NAHI hai: asal pool 403 par tabhi ghumata
     * hai jab error classifier use billing kahe (403 dono kaam ka hota
     * hai — edge throttle bhi, spending limit bhi); classifier wala
     * hissa (§1 error classifier) abhi is raaste me nahi juda, isliye
     * 403 purani neeti par hi rehta hai. Provider ka reset samay bhi
     * abhi nahi milta (client Retry-After nahi padhta) — TTL niyam hi
     * lagta hai.
     */
    private fun rotateKeyIfPossible(
        current: ResolvedCall,
        error: Exception
    ): ResolvedCall? {
        val pool = credentialPool ?: return null
        val ex = error as? OpenAiClientException ?: return null
        if (ex.statusCode != 401 && ex.statusCode != 402 && ex.statusCode != 429) {
            return null
        }
        if (pool.poolSize(current.profile.id) < 2) return null
        val next = pool.markExhaustedAndRotate(
            providerId = current.profile.id,
            failedKey = current.apiKey,
            statusCode = ex.statusCode,
            model = current.model
        ) ?: return null
        if (next == current.apiKey) return null
        return current.copy(apiKey = next)
    }

    /** §1 Codex route ki pehchan (asal `classify_responses_route`). */
    private fun codexRoute(current: ResolvedCall): CodexRouteContext =
        CodexRoutes.classify(current.profile.id, current.baseUrl)

    /**
     * §1 native compaction — is Codex call ka `context_management`
     * payload. Capability pehle resolve hoti hai (asal session
     * niyam: route chune jane par), phir per-request gate chalta
     * hai. Gate band ho toh null — field wire par jata hi nahi.
     * Payload `Map` roop me aata hai; client ke liye JsonObject
     * me badal diya jata hai.
     */
    private fun codexContextManagement(
        current: ResolvedCall,
        route: CodexRouteContext
    ): List<JsonObject>? {
        nativeCompactionSession.resolveCapabilities(
            model = current.model,
            baseUrl = current.baseUrl,
            provider = current.profile.id,
            isCodexBackend = route.isCodexBackend
        )
        val payload = nativeCompactionSession.contextManagement(
            model = current.model,
            provider = current.profile.id,
            baseUrl = current.baseUrl,
            isCodexBackend = route.isCodexBackend,
            isXaiResponses = route.isXaiResponses,
            isGithubResponses = route.isGithubResponses
        ) ?: return null
        return payload.map { entry ->
            buildJsonObject {
                for ((key, value) in entry) {
                    when (value) {
                        is String -> put(key, value)
                        is Number -> put(key, value.toLong())
                        is Boolean -> put(key, value)
                        else -> put(key, value.toString())
                    }
                }
            }
        }
    }

    /**
     * §1 Codex Responses call + native-compaction one-shot
     * recovery: `context_management` ki structured rejection aaye
     * toh session ke liye native band karke ek baar bina uske
     * dobara (asal one-shot recovery). Baaki galtiyan waisi ki
     * waisi upar jati hain — rotation/retry neeti purani hi.
     */
    private suspend fun callCodexWithCompactionRetry(
        current: ResolvedCall,
        request: ChatCompletionRequest
    ): com.hermes.agent.providers.ChatCompletionResponse {
        val route = codexRoute(current)
        val contextManagement = codexContextManagement(current, route)
        try {
            return codexResponsesClient.chatCompletion(
                baseUrl = current.baseUrl,
                apiKey = current.apiKey,
                request = request,
                route = route,
                contextManagement = contextManagement
            )
        } catch (e: OpenAiClientException) {
            if (contextManagement != null &&
                nativeCompactionSession.onProviderError(e.message, e.statusCode)
            ) {
                return codexResponsesClient.chatCompletion(
                    baseUrl = current.baseUrl,
                    apiKey = current.apiKey,
                    request = request,
                    route = route,
                    contextManagement = null
                )
            }
            throw e
        }
    }

    /**
     * §1 Bedrock Converse call — AWS pair (SigV4) ya Bedrock
     * API key (bearer) sirf user ke saved store se; region /
     * guardrail sirf user ke rakhe hue config se। Client ke
     * andar cachePoint ki ek recovery pehle se hai; baaki
     * retry/rotation purani neeti se upar chalti hai।
     */
    private suspend fun callBedrock(
        current: ResolvedCall,
        request: ChatCompletionRequest
    ): com.hermes.agent.providers.ChatCompletionResponse {
        return bedrockClient.chatCompletion(
            baseUrl = current.baseUrl,
            apiKey = current.apiKey,
            request = request,
            credentials = providerKeyStore.getAwsCredentials(current.profile.id),
            regionOverride = providerConfigStore.getBedrockRegion(current.profile.id),
            guardrail = providerConfigStore.getBedrockGuardrail(current.profile.id)
        )
    }

    /**
     * §1 Vertex call — token user ke saved key (service-
     * account JSON / ready access token) se call ke samay
     * mint hota hai; project/region sirf user ke config, SA
     * JSON ya base URL se। 401 par token refresh ki recovery
     * client ke andar hai।
     */
    private suspend fun callVertex(
        current: ResolvedCall,
        request: ChatCompletionRequest
    ): com.hermes.agent.providers.ChatCompletionResponse {
        return vertexClient.chatCompletion(
            baseUrl = current.baseUrl,
            apiKey = current.apiKey,
            request = request,
            regionOverride = providerConfigStore.getVertexRegion(current.profile.id),
            projectOverride = providerConfigStore.getVertexProjectId(current.profile.id)
        )
    }

    /**
     * Ek model call + retry loop. 429/5xx/network par RetryPolicy ke
     * hisaab se ruk kar dobara; khaali jawab par ek baar dobara.
     * Key wali galti par pehle credential pool rotation (§1) — dusri
     * key mil jaye toh bina ruke usi se dobara.
     */
    /**
     * §1 middleware context — asal turn_api_request/turn_api_call
     * call sites ke kwargs ka roop: pehchan is prayas ke
     * [current] se, ginati prayas se; task/turn/request ids is
     * app me hain hi nahi, isliye khaali (jhooth nahi banti).
     */
    private fun middlewareContext(
        current: ResolvedCall,
        sessionId: String,
        attempt: Int,
        trace: List<Map<String, String>> = emptyList()
    ): MiddlewareContext = MiddlewareContext(
        sessionId = sessionId,
        model = current.model,
        provider = current.profile.id,
        baseUrl = current.baseUrl,
        apiMode = current.apiMode,
        apiCallCount = attempt,
        middlewareTrace = trace
    )

    /**
     * LLM request middleware — fail-open (asal call site ka
     * try/except: middleware ki gadbad par asal request hi aage
     * jata hai, trace khaali). Registry na ho ya kuch darj na ho
     * toh request jaisa ka waisa.
     */
    private fun applyLlmRequestMiddlewareFailOpen(
        request: ChatCompletionRequest,
        current: ResolvedCall,
        sessionId: String,
        attempt: Int
    ): RequestMiddlewareResult<ChatCompletionRequest> {
        val registry = middlewareRegistry
            ?: return RequestMiddlewareResult(request, request)
        if (!registry.hasMiddleware(MiddlewareKinds.LLM_REQUEST)) {
            return RequestMiddlewareResult(request, request)
        }
        return try {
            applyLlmRequestMiddleware(
                registry, request, middlewareContext(current, sessionId, attempt)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RequestMiddlewareResult(request, request)
        }
    }

    /**
     * Ek model prayas ki asal dispatch — §1 api_mode ke hisaab
     * se client chunta hai: anthropic_messages ho toh native
     * client, codex_responses ho toh Responses client,
     * gemini_native ho toh Gemini native client, bedrock/vertex
     * ho toh unke clients, warna pehle wala OpenAI-compatible
     * client. Saare clients ka jawab ek hi roop
     * (ChatCompletionResponse) me aata hai, isliye aage ka saara
     * loop saajha hai.
     */
    private suspend fun dispatchModelCall(
        current: ResolvedCall,
        request: ChatCompletionRequest
    ): com.hermes.agent.providers.ChatCompletionResponse =
        when (current.apiMode) {
            ApiModes.ANTHROPIC_MESSAGES -> anthropicClient.chatCompletion(
                baseUrl = current.baseUrl,
                apiKey = current.apiKey,
                request = request
            )
            ApiModes.CODEX_RESPONSES -> callCodexWithCompactionRetry(current, request)
            ApiModes.GEMINI_NATIVE -> geminiNativeClient.chatCompletion(
                baseUrl = current.baseUrl,
                apiKey = current.apiKey,
                request = request
            )
            ApiModes.BEDROCK_CONVERSE -> callBedrock(current, request)
            ApiModes.VERTEX -> callVertex(current, request)
            else -> openAiClient.chatCompletion(
                baseUrl = current.baseUrl,
                apiKey = current.apiKey,
                request = request
            )
        }

    /**
     * Ek model prayas middleware parat ke saath — asal
     * turn_api_request + turn_api_call ka kram: pehle request
     * middleware (har prayas par, fail-open), phir execution
     * middleware ki chain asal dispatch ke chaaro ore (request
     * middleware ka trace execution context me jata hai, asal
     * `middleware_trace` kwarg ki tarah). Kuch darj na ho toh
     * seedha dispatch — vyavhaar pehle jaisa hi.
     */
    private suspend fun executeModelCall(
        current: ResolvedCall,
        request: ChatCompletionRequest,
        sessionId: String,
        attempt: Int
    ): com.hermes.agent.providers.ChatCompletionResponse {
        val mw = applyLlmRequestMiddlewareFailOpen(request, current, sessionId, attempt)
        val registry = middlewareRegistry
        if (registry == null ||
            !registry.hasMiddleware(MiddlewareKinds.LLM_EXECUTION)
        ) {
            return dispatchModelCall(current, mw.payload)
        }
        return runLlmExecutionMiddleware(
            registry,
            request = mw.payload,
            originalRequest = mw.originalPayload,
            context = middlewareContext(current, sessionId, attempt, mw.trace)
        ) { effective -> dispatchModelCall(current, effective) }
    }

    private suspend fun callWithRetry(
        resolved: ResolvedCall,
        apiRequest: ChatCompletionRequest,
        emptyGuard: EmptyResponseGuard,
        sessionId: String
    ): com.hermes.agent.providers.ChatCompletionResponse {
        var current = resolved
        var request = apiRequest
        var attempt = 0
        while (true) {
            attempt++
            currentCoroutineContext().ensureActive()
            try {
                // §8 outbound webhooks — pre_api_request (asal
                // turn_api_request wala fire-site; har prayas par).
                val preApiKwargs = mapOf(
                    "session_id" to JsonPrimitive(sessionId),
                    "model" to JsonPrimitive(current.model),
                    "provider" to JsonPrimitive(current.profile.id),
                    "base_url" to JsonPrimitive(current.baseUrl),
                    "api_mode" to JsonPrimitive(current.apiMode),
                    "retry_count" to JsonPrimitive(attempt)
                )
                outboundWebhooks?.fire("pre_api_request", preApiKwargs)
                // §8 hooks system — pre_api_request observer (wahi
                // kwargs, bus par darj Kotlin hooks ke liye).
                hookBus?.fire("pre_api_request", preApiKwargs)
                val apiStartedAtMs = System.currentTimeMillis()
                // §1 middleware — request + execution parat ke
                // saath asal dispatch (kuch darj na ho toh seedha
                // dispatch, pehle jaisa hi); api_mode wala client
                // chunav executeModelCall ke andar hai.
                val response = executeModelCall(current, request, sessionId, attempt)
                // §8 outbound webhooks — post_api_request.
                val postApiKwargs = mapOf(
                    "session_id" to JsonPrimitive(sessionId),
                    "model" to JsonPrimitive(current.model),
                    "provider" to JsonPrimitive(current.profile.id),
                    "base_url" to JsonPrimitive(current.baseUrl),
                    "api_mode" to JsonPrimitive(current.apiMode),
                    "retry_count" to JsonPrimitive(attempt),
                    "duration_ms" to JsonPrimitive(System.currentTimeMillis() - apiStartedAtMs),
                    "status" to JsonPrimitive("ok")
                )
                outboundWebhooks?.fire("post_api_request", postApiKwargs)
                // §8 hooks system — post_api_request observer.
                hookBus?.fire("post_api_request", postApiKwargs)
                // Key chal gayi — pool me uska error-haal saaf karo.
                credentialPool?.markSuccess(current.profile.id, current.apiKey, current.model)
                val choice = response.choices.firstOrNull()
                val reply = choice?.message
                if (reply == null ||
                    (reply.content.isNullOrBlank() && reply.toolCalls.isNullOrEmpty())
                ) {
                    // §1 empty guard — deterministic khaali jawab ho toh
                    // baaki retry bekaar hai (portal ke peeche wala mana
                    // hua jawab dobara koshish se nahi badlega).
                    emptyGuard.recordEmptyAttempt(
                        model = resolved.model,
                        provider = resolved.profile.id,
                        finishReason = choice?.finishReason ?: "",
                        usage = response.usage,
                        observedGeneration = false
                    )
                    if (emptyGuard.isDeterministicEmpty()) {
                        return response // Loop khaali-jawab pakdega.
                    }
                    when (val d = RetryPolicy.decideEmptyResponse(attempt)) {
                        is RetryDecision.RetryAfter -> {
                            delay(d.delayMs)
                            continue
                        }
                        is RetryDecision.GiveUp -> return response // Loop khaali-jawab pakdega.
                    }
                }
                // §1 think scrubber — reasoning block saaf karke wapas
                // (tool calls ko haath nahi lagta; sirf content badalta hai).
                return scrubThinkBlocks(response)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // §8 outbound webhooks — api_request_error (asal
                // turn_api_error wala fire-site; retry faisle se pehle).
                val apiErrorKwargs = mapOf(
                    "session_id" to JsonPrimitive(sessionId),
                    "model" to JsonPrimitive(current.model),
                    "provider" to JsonPrimitive(current.profile.id),
                    "api_mode" to JsonPrimitive(current.apiMode),
                    "retry_count" to JsonPrimitive(attempt),
                    "error_type" to JsonPrimitive(e::class.simpleName ?: "Exception"),
                    "error_message" to JsonPrimitive(e.message ?: "")
                )
                outboundWebhooks?.fire("api_request_error", apiErrorKwargs)
                // §8 hooks system — api_request_error observer.
                hookBus?.fire("api_request_error", apiErrorKwargs)
                // §1 fast mode — 429 + fast-limit header 0 ka matlab
                // org ke paas is model par fast capacity hi nahi hai:
                // `speed` bhejna band karke ek baar normal speed se
                // dobara (model pehle se marked ho toh yeh retry nahi
                // — purani neeti waisi ki waisi).
                if (e is OpenAiClientException &&
                    FastMode.fastModeUnprovisioned(
                        e, FastMode.requestHasFastSpeed(request.extraBody)
                    ) && fastMode.markModelUnavailable(resolved.model)
                ) {
                    request = request.copy(extraBody = resolved.extraBody)
                    continue
                }
                // §1 credential pool — key wali galti par pehle dusri
                // key se koshish (bina backoff ke); rotation na ho toh
                // purani retry neeti jaisi thi waisi hi.
                val rotated = rotateKeyIfPossible(current, e)
                if (rotated != null) {
                    current = rotated
                    continue
                }
                when (val d = RetryPolicy.decide(e, attempt)) {
                    is RetryDecision.RetryAfter -> {
                        delay(d.delayMs)
                        continue
                    }
                    is RetryDecision.GiveUp -> throw e
                }
            }
        }
    }

    /** Non-streaming jawab se think block saaf karo (sirf content badalta hai). */
    private fun scrubThinkBlocks(
        response: com.hermes.agent.providers.ChatCompletionResponse
    ): com.hermes.agent.providers.ChatCompletionResponse {
        val choices = response.choices
        if (choices.none { !it.message?.content.isNullOrBlank() }) return response
        return response.copy(choices = choices.map { choice ->
            val msg = choice.message ?: return@map choice
            val content = msg.content ?: return@map choice
            val scrubbed = StreamingThinkScrubber.stripThinkBlocks(content)
            if (scrubbed == content) choice else choice.copy(message = msg.copy(content = scrubbed))
        })
    }

    /**
     * Streaming model call (§1) — chunk stream se tukde jod kar poora
     * jawab banata hai, aur content ke tukde aate hi `TextDelta` se
     * bhejta hai (server SSE / chat screen wahi sunte hain).
     *
     * Tool-call delta: OpenAI streaming me tool call ke tukde alag-
     * alag chunks me aate hain (`delta.tool_calls[i].function.
     * arguments` ka hissa) — `index` se jod kar poora kiya jata hai
     * (id/naam pehle tukde me aate hain). Aakhir me wahi roop banta
     * hai jo non-streaming jawab me milta hai (loop sajha rehta hai).
     *
     * Retry: RetryPolicy wahi (429/5xx/network par dobara), par sirf
     * tab jab abhi koi chunk aaya hi na ho — aadhi stream ke baad
     * fail ho toh dobara bhejne se pehle wale tukde dohra jayenge,
     * isliye waha seedha galti uthti hai (client ko aadha text +
     * error milta hai, jaise OpenAI karta hai).
     *
     * Usage: streaming jawab me usage tabhi aata hai jab server bheje
     * (zyada tar providers `stream_options.include_usage` ke bina
     * nahi bhejte — hum woh option nahi bhejte, taaki anjaane field
     * par server mana na kare). Na mile toh token hisaab 0 rehta hai
     * (natije me saaf — TurnResult ke tokens streaming turn me 0 ho
     * sakte hain).
     */
    private suspend fun callWithStream(
        resolved: ResolvedCall,
        apiRequest: ChatCompletionRequest,
        emptyGuard: EmptyResponseGuard,
        sessionId: String,
        onEvent: suspend (TurnStreamEvent) -> Unit
    ): ModelReply {
        var current = resolved
        var request = apiRequest
        var attempt = 0
        // §1 native compaction one-shot recovery sirf ek baar —
        // session disable hone ke baad agla prayas bina
        // context_management ke hi jata hai (gate wahi se null
        // lautata hai), par jhanda loop ko pakka rakhta hai.
        var compactionRecoveryUsed = false
        while (true) {
            attempt++
            currentCoroutineContext().ensureActive()
            val content = StringBuilder()
            val toolParts = LinkedHashMap<Int, ToolCallAccumulator>()
            var finishReason: String? = null
            var usage: UsageDto? = null
            var sawAnyChunk = false
            // §1 chhote rakshak — har koshish ke apne (retry par naye).
            val scrubber = StreamingThinkScrubber()
            val runawayWatch = RunawayStreamWatch()
            var sawRawText = false
            // §1 middleware — request parat har prayas par (asal
            // per-attempt kram, fail-open). Execution parat
            // streaming raaste par NAHI lagti: asal execution
            // middleware us call ko lapet-ta hai jo poora jawab
            // lautati hai, par yaha stream ke tukde retry loop ke
            // andar hi jodte hain (aadhi stream ke baad dobara
            // bhejna mana hai) — isliye woh parat sirf
            // non-streaming dispatch (callWithRetry) par hai.
            val attemptRequest = applyLlmRequestMiddlewareFailOpen(
                request, current, sessionId, attempt
            ).payload
            try {
                // §1 api_mode — anthropic_messages ho toh native
                // client ki SSE (OpenAI-chunk roop me badli hui),
                // codex_responses ho toh Responses client ki SSE
                // (assembler se bane chunk), gemini_native ho toh
                // Gemini native client ki SSE (wahi chunk roop),
                // warna pehle wala chunk stream. Accumulator ek hi.
                val chunkStream = when (current.apiMode) {
                    ApiModes.ANTHROPIC_MESSAGES -> anthropicClient.chatCompletionChunkStream(
                        baseUrl = current.baseUrl,
                        apiKey = current.apiKey,
                        request = attemptRequest
                    )
                    ApiModes.CODEX_RESPONSES -> {
                        val route = codexRoute(current)
                        codexResponsesClient.chatCompletionChunkStream(
                            baseUrl = current.baseUrl,
                            apiKey = current.apiKey,
                            request = attemptRequest,
                            route = route,
                            contextManagement = codexContextManagement(current, route)
                        )
                    }
                    ApiModes.GEMINI_NATIVE -> geminiNativeClient.chatCompletionChunkStream(
                        baseUrl = current.baseUrl,
                        apiKey = current.apiKey,
                        request = attemptRequest
                    )
                    ApiModes.BEDROCK_CONVERSE -> bedrockClient.chatCompletionChunkStream(
                        baseUrl = current.baseUrl,
                        apiKey = current.apiKey,
                        request = attemptRequest,
                        credentials = providerKeyStore.getAwsCredentials(current.profile.id),
                        regionOverride = providerConfigStore.getBedrockRegion(current.profile.id),
                        guardrail = providerConfigStore.getBedrockGuardrail(current.profile.id)
                    )
                    ApiModes.VERTEX -> vertexClient.chatCompletionChunkStream(
                        baseUrl = current.baseUrl,
                        apiKey = current.apiKey,
                        request = attemptRequest,
                        regionOverride = providerConfigStore.getVertexRegion(current.profile.id),
                        projectOverride = providerConfigStore.getVertexProjectId(current.profile.id)
                    )
                    else -> openAiClient.chatCompletionChunkStream(
                        baseUrl = current.baseUrl,
                        apiKey = current.apiKey,
                        request = attemptRequest
                    )
                }
                chunkStream.collect { chunk ->
                    currentCoroutineContext().ensureActive()
                    sawAnyChunk = true
                    val choice = chunk.choices.firstOrNull()
                    choice?.delta?.let { delta ->
                        delta.content?.takeIf { it.isNotEmpty() }?.let { piece ->
                            sawRawText = true
                            // §1 runaway watch — kachcha tukda dekho
                            // (reasoning loop bhi pakda jaye); trip hote
                            // hi turn rok do (retry nahi — dobara bhejne
                            // se loop phir se shuru hoga).
                            if (runawayWatch.feed(piece)) throw RepetitionLoopException()
                            // §1 think scrubber — reasoning block chhupao;
                            // sirf dikhta text aage badhta hai (chat aur
                            // server SSE dono ko saaf text milta hai).
                            val visible = scrubber.feed(piece)
                            if (visible.isNotEmpty()) {
                                content.append(visible)
                                onEvent(TurnStreamEvent.TextDelta(visible))
                            }
                        }
                        delta.toolCalls?.forEach { tc ->
                            val acc = toolParts.getOrPut(tc.index ?: 0) {
                                ToolCallAccumulator()
                            }
                            if (tc.id.isNotBlank()) acc.id = tc.id
                            if (tc.function.name.isNotBlank()) acc.name = tc.function.name
                            if (tc.function.arguments.isNotEmpty()) {
                                acc.arguments.append(tc.function.arguments)
                            }
                        }
                    }
                    choice?.finishReason?.let { finishReason = it }
                    chunk.usage?.let { usage = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sawAnyChunk) {
                    // §1 native compaction — context_management ki
                    // structured rejection (stream khulne se pehle
                    // ki HTTP galti): session ke liye native band
                    // karo aur ek baar dobara — agla prayas gate se
                    // bina context_management ke jayega.
                    if (!compactionRecoveryUsed &&
                        current.apiMode == ApiModes.CODEX_RESPONSES &&
                        e is OpenAiClientException &&
                        nativeCompactionSession.onProviderError(e.message, e.statusCode)
                    ) {
                        compactionRecoveryUsed = true
                        continue
                    }
                    // §1 fast mode — 429 + fast-limit header 0: is
                    // model par fast capacity hi nahi (stream khuli hi
                    // nahi, isliye dobara bhejna safe hai — koi tukda
                    // dohra nahi jayega). `speed` hatakar ek baar
                    // normal speed se dobara.
                    if (e is OpenAiClientException &&
                        FastMode.fastModeUnprovisioned(
                            e, FastMode.requestHasFastSpeed(request.extraBody)
                        ) && fastMode.markModelUnavailable(resolved.model)
                    ) {
                        request = request.copy(extraBody = resolved.extraBody)
                        continue
                    }
                    // §1 credential pool — koi tukda aane se pehle ki
                    // key-galti par dusri key se dobara (stream aadhi
                    // ho toh rotation bhi nahi, retry bhi nahi — upar
                    // wali purani baat hi lagu).
                    val rotated = rotateKeyIfPossible(current, e)
                    if (rotated != null) {
                        current = rotated
                        continue
                    }
                    when (val d = RetryPolicy.decide(e, attempt)) {
                        is RetryDecision.RetryAfter -> {
                            delay(d.delayMs)
                            continue
                        }
                        is RetryDecision.GiveUp -> throw e
                    }
                } else {
                    throw e
                }
            }
            // Stream bina galti ke khatm — key chal gayi, pool me
            // uska error-haal saaf karo.
            credentialPool?.markSuccess(current.profile.id, current.apiKey, current.model)
            // Stream khatm — scrubber ki poonchh chhodo (bina band wale
            // block ka roka hua hissa phenk diya jata hai).
            val tail = scrubber.flush()
            if (tail.isNotEmpty()) {
                content.append(tail)
                onEvent(TurnStreamEvent.TextDelta(tail))
            }
            val toolCalls = toolParts.entries
                .sortedBy { it.key }
                // Naam kabhi na aaya toh woh tukda bulane layak nahi —
                // aise adhure hisse chhodo (bina-naam tool call ka
                // dispatch model ko galat khabar deta).
                .filter { it.value.name.isNotBlank() }
                .map { (_, acc) ->
                    ToolCallDto(
                        id = acc.id,
                        function = FunctionCallDto(
                            name = acc.name,
                            arguments = acc.arguments.toString()
                        )
                    )
                }
            if (content.isBlank() && toolCalls.isEmpty()) {
                // §1 empty guard — deterministic khaali jawab ho toh
                // retry bekaar hai. observedGeneration: kachcha text
                // aaya ho (chahe reasoning hi ho) toh generation hui
                // thi — aisa jawab deterministic nahi gina jata.
                emptyGuard.recordEmptyAttempt(
                    model = resolved.model,
                    provider = resolved.profile.id,
                    finishReason = finishReason ?: "",
                    usage = usage,
                    observedGeneration = sawRawText
                )
                if (!emptyGuard.isDeterministicEmpty()) {
                    when (val d = RetryPolicy.decideEmptyResponse(attempt)) {
                        is RetryDecision.RetryAfter -> {
                            delay(d.delayMs)
                            continue
                        }
                        is RetryDecision.GiveUp -> {
                            // Loop ka khaali-jawab check pakdega (neeche).
                        }
                    }
                }
            }
            return ModelReply(
                message = ChatMessageDto(
                    role = "assistant",
                    content = content.toString().takeIf { it.isNotEmpty() },
                    toolCalls = toolCalls.takeIf { it.isNotEmpty() }
                ),
                finishReason = finishReason,
                usage = usage
            )
        }
    }

    /**
     * §1 tool guardrails — ek turn ki haalat: pehla halt faisla
     * (asal `_set_tool_guardrail_halt` — pehla jeet-ta hai) aur is
     * turn landed file mutations ke paths (asal
     * `_turn_file_mutation_paths`; pre_verify gate yahi khata hai).
     */
    private class GuardrailTurnState {
        var haltDecision: ToolGuardrailDecision? = null
        val mutationPaths = LinkedHashSet<String>()

        fun recordHalt(decision: ToolGuardrailDecision) {
            if (decision.shouldHalt && haltDecision == null) {
                haltDecision = decision
            }
        }
    }

    /**
     * Session source → asal platform naam (guardrail config ke
     * non-interactive niyam ke liye): cron unattended hai, delegate
     * children supervised (attended), baaki app/api surfaces
     * attended `api_server` jaise.
     */
    private fun guardrailPlatformFor(source: String): String = when {
        source == "cron" -> "cron"
        source.contains("subagent") || source.contains("delegate") -> "subagent"
        else -> "api_server"
    }

    /**
     * Ek tool call guardrail parat ke saath chalao — asal
     * tool_executor + run_agent._append_guardrail_observation ka
     * kram:
     * 1. `beforeCall` — block ho toh call chalti hi nahi, synthetic
     *    result jata hai aur halt darj hota hai (blocked calls
     *    observe NAHI hote).
     * 2. Asal dispatch ([runToolCall] → registry; ApprovalGate
     *    andar hi rehta hai).
     * 3. Landed file mutation ka path darj (pre_verify gate ke
     *    liye; asal `_record_file_mutation_result`).
     * 4. `afterCall` + `observeCall` RAW natije par — stub badlav,
     *    warn/halt guidance, streak-halt guidance, aakhir me notice;
     *    badla hua natija hi messages/DB me jata hai (asal bhi
     *    wahi bhejta hai).
     */
    private suspend fun runToolCallWithGuardrails(
        sessionId: String,
        call: ToolCallDto,
        guardrails: ToolCallGuardrailController,
        state: GuardrailTurnState
    ): String {
        val toolName = call.function.name
        var args = ToolJson.parseArgs(call.function.arguments)

        // §8 outbound webhooks — pre_tool_call (asal
        // handle_function_call wala fire-site; guardrail gate se
        // pehle — "pre" ka matlab yahi hai).
        outboundWebhooks?.fire(
            "pre_tool_call",
            mapOf(
                "tool_name" to JsonPrimitive(toolName),
                "args" to args,
                "session_id" to JsonPrimitive(sessionId)
            )
        )

        // §8 hooks system — pre_tool_call policy (asal
        // `_pre_dispatch_guards`): block > approve > kuch nahi;
        // modify args ko shallow-merge karta hai (guardrail se pehle,
        // taaki badla hua args hi jaanch me jaye). Block hone par tool
        // chalta hi nahi — `tool_error` roop me sandesh wapas (asal
        // `tool_error(block_message)` jaisa). Approve par human-
        // approval gate ka native bridge abhi nahi hai, isliye
        // fail-closed block (asal gate-error wala raasta).
        var effectiveCall = call
        hookBus?.let { bus ->
            val directive = bus.resolvePreToolCall(
                toolName,
                args,
                mapOf(
                    "session_id" to JsonPrimitive(sessionId),
                    "tool_call_id" to JsonPrimitive(call.id)
                )
            )
            directive.modifiedArgs?.let { modified ->
                args = modified
                effectiveCall = call.copy(
                    function = call.function.copy(
                        arguments = json.encodeToString(JsonObject.serializer(), modified)
                    )
                )
            }
            if (directive.action == "block") {
                return buildJsonObject {
                    put("error", JsonPrimitive(directive.message ?: ShellHookConstants.DEFAULT_BLOCK_MESSAGE))
                }.toString()
            }
            if (directive.action == "approve") {
                return buildJsonObject {
                    put("error", JsonPrimitive("BLOCKED: plugin approval required for $toolName"))
                }.toString()
            }
        }
        val toolStartedAtMs = System.currentTimeMillis()

        val before = guardrails.beforeCall(toolName, args)
        if (!before.allowsExecution) {
            state.recordHalt(before)
            return ToolGuardrails.toolguardSyntheticResult(before)
        }

        var result = runToolCall(sessionId, effectiveCall)
        val failed = detectToolFailure(toolName, result)

        // §8 outbound webhooks — post_tool_call, tool ke kachche
        // natije ke saath (asal observer fields jaisa: status
        // ok/error, duration_ms). Guardrail ki guidance/result
        // badlav iske baad aata hai, isliye yahi asal natija hai.
        val postToolKwargs = mutableMapOf(
            "tool_name" to JsonPrimitive(toolName),
            "args" to args,
            "result" to JsonPrimitive(result),
            "session_id" to JsonPrimitive(sessionId),
            "duration_ms" to JsonPrimitive(System.currentTimeMillis() - toolStartedAtMs),
            "status" to JsonPrimitive(if (failed) "error" else "ok")
        )
        if (failed) {
            postToolKwargs["error_type"] = JsonPrimitive("tool_error")
            postToolKwargs["error_message"] = JsonPrimitive(result)
        }
        outboundWebhooks?.fire("post_tool_call", postToolKwargs)
        // §8 hooks system — post_tool_call observer (wahi kwargs).
        hookBus?.fire("post_tool_call", postToolKwargs)

        if ((toolName == "write_file" || toolName == "patch") &&
            ToolResultClassification.fileMutationResultLanded(toolName, result)
        ) {
            val path = with(ToolJson) { args.string("path") }
            if (!path.isNullOrBlank()) state.mutationPaths += path
        }

        val decision = guardrails.afterCall(toolName, args, result, failed)
        val observation = guardrails.observeCall(
            toolName, args, result, toolCallId = call.id, failed = failed
        )
        if (observation.stub != null) {
            result = observation.stub
        }
        if (decision.action == "warn" || decision.action == "halt") {
            result = ToolGuardrails.appendToolguardGuidance(result, decision)
        }
        if (decision.shouldHalt) {
            state.recordHalt(decision)
        } else {
            // observeCall ne identical-call streak / batch-cycle halt uthaya ho sakta hai.
            val streakHalt = guardrails.haltDecision
            if (streakHalt != null &&
                (streakHalt.code == "identical_call_streak_halt" ||
                    streakHalt.code == "identical_cycle_halt")
            ) {
                result = ToolGuardrails.appendToolguardGuidance(result, streakHalt)
                state.recordHalt(streakHalt)
            }
        }
        if (observation.notice != null) {
            result = result + "\n\n" + observation.notice
        }
        // §8 hooks system — transform_tool_result (asal
        // `_apply_transform_tool_result_hook`): pehla string natija
        // jeetta hai; hook na ho toh natija waisa ka waisa.
        hookBus?.let { bus ->
            if (bus.hasHook("transform_tool_result")) {
                val transformed = bus.transformToolResult(
                    bus.invokeHook(
                        "transform_tool_result",
                        mapOf(
                            "tool_name" to JsonPrimitive(toolName),
                            "args" to args,
                            "result" to JsonPrimitive(result),
                            "session_id" to JsonPrimitive(sessionId),
                            "duration_ms" to JsonPrimitive(System.currentTimeMillis() - toolStartedAtMs),
                            "status" to JsonPrimitive(if (failed) "error" else "ok")
                        )
                    )
                )
                if (transformed != null) result = transformed
            }
        }
        return result
    }

    /**
     * App ka apna `is_error` (asal tool_executor ke `failed` jaisa):
     * `ToolJson.error` ka `{"success": false}` roop aur [runToolCall]
     * ke saada-text "galti:" sandesh pehle; baaki par guardrail ka
     * fallback classifier (asal `classify_tool_failure`).
     */
    private fun detectToolFailure(toolName: String, result: String): Boolean {
        val parsed = try {
            json.parseToJsonElement(result)
        } catch (e: Exception) {
            null
        }
        if (parsed is JsonObject) {
            val success = parsed["success"] as? JsonPrimitive
            if (success != null && !success.isString &&
                success.content.toBooleanStrictOrNull() == false
            ) {
                return true
            }
        }
        if (result.startsWith("galti:")) return true
        return ToolGuardrails.classifyToolFailure(toolName, result).first
    }

    /**
     * Ek tool call chalao — local dispatch (FINAL_PLAN §2 sudhaar).
     * Registry ka `dispatch()` naam/up labdhata/gate sab sambhalta hai.
     * Interrupt nishan laga ho toh tool chalega hi nahi — turn saaf
     * rukega (InterruptBus, Kadam 5).
     */
    private suspend fun runToolCall(sessionId: String, call: ToolCallDto): String {
        if (interruptBus?.isInterrupted(sessionId) == true) {
            return "galti: turn roka gaya — auzaar '${call.function.name}' nahi chala"
        }
        return try {
            toolRegistry.dispatch(
                call.function.name, call.function.arguments, sessionId = sessionId
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            "galti: auzaar '${call.function.name}' chalte hue fail — ${e.message ?: e::class.simpleName}"
        }
    }

    /**
     * DB likhai ka jaal — session save fail ho (disk full, OEM
     * SQLite ki kami, kuch bhi) toh bhi turn chalega aur jawab
     * milega. Persistence best-effort hai; jawab kabhi DB ke
     * peeche nahi rukega.
     */
    private suspend fun persistQuietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Chup — jawab aage badhega, history is turn ki
            // shayad na bache.
        }
    }

    private suspend fun saveAssistantMessage(sessionId: String, reply: ChatMessageDto) {
        val toolCallsJson = reply.toolCalls
            ?.takeIf { it.isNotEmpty() }
            ?.let { json.encodeToString(it) }
        persistQuietly {
            sessionDao.insertMessage(
                MessageEntity(
                    sessionId = sessionId,
                    role = "assistant",
                    content = reply.content,
                    toolCalls = toolCallsJson,
                    timestamp = nowSeconds()
                )
            )
            sessionDao.incrementCounts(sessionId, toolIncrement = 0)
        }
    }

    private fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0

    companion object {
        const val DEFAULT_MAX_ITERATIONS = 15

        /** Saada default prompt — persona na ho toh yahi chalega. */
        const val DEFAULT_SYSTEM_PROMPT =
            "You are Hermes, the user's personal AI assistant running on their Android phone. " +
                "Answer clearly and briefly, in the user's language."
    }
}

// ---------------------------------------------------------------------------
// Conversion helpers
// ---------------------------------------------------------------------------

private fun MessageEntity.toDto(json: Json): ChatMessageDto {
    val toolCalls = toolCalls?.takeIf { it.isNotBlank() }?.let { raw ->
        try {
            json.decodeFromString<List<ToolCallDto>>(raw)
        } catch (e: Exception) {
            null
        }
    }
    return ChatMessageDto(
        role = role,
        content = content,
        toolCalls = toolCalls,
        toolCallId = toolCallId,
        name = toolName
    )
}

private fun ChatMessageDto.toChatMessage(): ChatMessage = ChatMessage(
    role = role,
    content = content,
    toolCallId = toolCallId,
    toolName = name,
    toolCalls = toolCalls?.map {
        ToolCall(id = it.id, name = it.function.name, arguments = it.function.arguments)
    } ?: emptyList()
)
