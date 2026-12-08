package com.hermes.agent.agent

import com.hermes.agent.core.MessageEntity
import com.hermes.agent.core.SessionDao
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionEntity
import com.hermes.agent.memory.MemoryManager
import com.hermes.agent.persona.PersonaManager
import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ToolCallDto
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.tools.InterruptBus
import com.hermes.agent.tools.TodoStore
import com.hermes.agent.tools.TodoTool
import com.hermes.agent.tools.ToolRegistry
import com.hermes.agent.tools.Toolsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * Agent loop (dimag) — FINAL_PLAN Kadam 3.
 *
 * Asal roop: root `run_agent.py` ka AIAgent + `agent/conversation_loop.py`
 * ka `_run_conversation_turn` (notes/agent §3). Phase-dhancha wahi hai:
 *   turn context banana → model bulana (retry neeti ke saath)
 *   → tool round → compression Tier 1 → finalize (jawab + session save)
 *
 * Pehle sirf OpenAI-compatible (chat_completions) rasta; Codex/
 * Anthropic-native raaste BAAD ME (FINAL_PLAN §2).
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
    val inputTokens: Long = 0,
    val outputTokens: Long = 0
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

class HermesAgent(
    private val sessionDao: SessionDao,
    private val openAiClient: OpenAiClient,
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore,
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
    private val skillManager: SkillManager? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    /** Ek session par ek samay ek hi turn (FINAL_PLAN §3c — saada lock). */
    private val turnLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * §1 title generator — do charan (turant derived + background
     * model upgrade). Upgrade apne scope me chalti hai taaki turn
     * uska intezaar na kare (asal daemon-thread wala roop).
     */
    private val titleScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val titleGenerator = SessionTitleGenerator(sessionDao, openAiClient)

    /** Chal rahe turns — beech me rokne ke liye (InterruptBus Kadam 5 me). */
    private val activeJobs = ConcurrentHashMap<String, Job>()

    /** Chal raha turn roko — true mila toh turn ruka. */
    fun cancelTurn(sessionId: String): Boolean {
        // Bus par nishan bhi lagao taaki tool round bhi ruk jaye
        // (InterruptBus — Kadam 5; job cancel ke saath).
        interruptBus?.interrupt(sessionId)
        val job = activeJobs[sessionId] ?: return false
        job.cancel()
        return true
    }

    /**
     * Poora turn chalao. Cancellation (cancelTurn ya caller scope) par
     * CancellationException phir se uthegi — use nigalna nahi hai.
     */
    suspend fun runConversation(request: TurnRequest): TurnResult {
        val lock = turnLocks.getOrPut(request.sessionId) { Mutex() }
        return lock.withLock {
            currentCoroutineContext()[Job]?.let { activeJobs[request.sessionId] = it }
            try {
                runTurnLocked(request)
            } finally {
                activeJobs.remove(request.sessionId)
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

    private suspend fun runTurnLocked(request: TurnRequest): TurnResult {
        val sessionId = request.sessionId
        // Kadam 5: pichle turn ka interrupt nishan hatao — naya turn
        // saaf shuru ho (InterruptBus.clear).
        interruptBus?.clear(sessionId)
        // Kadam 7: pehchan — API request ka override sabse upar, phir
        // persona (SOUL.md ho toh woh, warna formatIdentityPrompt),
        // phir saada default prompt. Persona ki gadbad turn ko kabhi
        // nahi rokti (memory wala hi niyam).
        val persona = try {
            personaManager?.load()
        } catch (e: Exception) {
            null
        }
        val systemPrompt = request.systemPrompt?.takeIf { it.isNotBlank() }
            ?: persona?.let { personaManager?.buildPromptBlock(it) }
            ?: defaultSystemPrompt

        // 1) Session — na ho toh banao (system prompt hash ke saath).
        var session = sessionDao.getSession(sessionId)
        val isNewSession = session == null
        if (session == null) {
            val hash = SessionDB.hashSystemPrompt(systemPrompt)
            sessionDao.insertSystemPrompt(
                com.hermes.agent.core.SystemPromptEntity(
                    hash = hash,
                    prompt = systemPrompt,
                    createdAt = nowSeconds()
                )
            )
            session = SessionEntity(
                id = sessionId,
                source = request.source,
                systemPromptHash = hash,
                startedAt = nowSeconds()
            )
            sessionDao.insertSession(session)
        }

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

        // 2) Model/provider chunav — precedence jaali. Na mile toh turn
        // rukega; user message tab tak DB me NAHI likha jayega.
        val resolved = ModelSelection.resolve(
            requestProviderId = request.requestProviderId,
            requestModel = request.requestModel,
            session = session,
            configStore = providerConfigStore,
            keyStore = providerKeyStore,
            // Kadam 7: Gemini-3-only niyam — saaf setting, default band.
            geminiOnlyRuleEnabled = persona?.geminiOnlyRuleEnabled == true
        ).getOrElse { error ->
            return TurnResult(
                sessionId = sessionId,
                finalMessage = null,
                iterations = 0,
                status = TurnStatus.Failed,
                error = error.message
            )
        }

        // 3) User message turant bachao (incremental persistence).
        sessionDao.insertMessage(
            MessageEntity(
                sessionId = sessionId,
                role = "user",
                content = request.userText,
                timestamp = nowSeconds()
            )
        )
        sessionDao.incrementCounts(sessionId, toolIncrement = 0)

        // 4) Turn context — system prompt + DB wali history.
        // Kadam 4: memory ka chakkar — turn shuru par snapshot taaza
        // (beginTurn), memory blocks + guidance prompt ke VOLATILE
        // hisse me (stable prefix se alag). Session ka hash sirf
        // base prompt par banta hai — memory se dedupe nahi badalta.
        // Memory ki gadbad turn ko kabhi nahi rokti (asal niyam:
        // failed memory side effect must never block the reply).
        val effectiveSystemPrompt = try {
            val memoryNudge = memoryManager?.beginTurn(sessionId) ?: false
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
        val history = sessionDao.getMessages(sessionId).map { it.toDto(json) }
        val messages = ArrayList<ChatMessageDto>(history.size + 1)
        messages += ChatMessageDto(role = "system", content = effectiveSystemPrompt)
        messages += history

        // Kadam 5: API server wale toolsets ki definitions hi model ko
        // dikhengi (toolset chhaant — ToolRegistry.definitions(toolsets)).
        val toolDefinitions = toolRegistry.definitions(Toolsets.API_SERVER)
        var iterations = 0
        var totalInput = 0L
        var totalOutput = 0L
        var truncated = false
        var compressionApplied = false
        var finalMessage: ChatMessage? = null
        var failure: String? = null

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

            // 5a) Model ko bulana — retry neeti ke saath.
            val apiRequest = ChatCompletionRequest(
                model = resolved.model,
                messages = messages.toList(),
                reasoningEffort = resolved.reasoningEffort,
                extraBody = resolved.extraBody,
                tools = toolDefinitions.ifEmpty { null }
            )
            val response = try {
                callWithRetry(resolved, apiRequest)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "model call fail: ${e::class.simpleName}"
                break
            }
            val usage = response.usage
            totalInput += (usage?.promptTokens ?: 0).toLong()
            totalOutput += (usage?.completionTokens ?: 0).toLong()

            val choice = response.choices.firstOrNull()
            val reply = choice?.message
            if (reply == null ||
                (reply.content.isNullOrBlank() && reply.toolCalls.isNullOrEmpty())
            ) {
                // Khaali jawab — RetryPolicy ek baar dobara kehta hai;
                // callWithRetry ke andar woh ho chuka; yaha rukna hai.
                failure = "khaali jawab: model ne kuch nahi bheja"
                break
            }
            if (choice.finishReason == "length") truncated = true

            // 5b) Assistant ka message bachao (tool calls samet).
            val assistantMessage = reply.toChatMessage()
            messages += reply
            saveAssistantMessage(sessionId, reply)

            // 5c) Tool round — model ne auzaar mange toh chalao.
            val toolCalls = reply.toolCalls
            if (toolCalls.isNullOrEmpty()) {
                finalMessage = assistantMessage
                break
            }
            var toolCallCount = 0
            for (call in toolCalls) {
                currentCoroutineContext().ensureActive()
                val result = runToolCall(sessionId, call)
                toolCallCount++
                val toolDto = ChatMessageDto(
                    role = "tool",
                    content = result,
                    toolCallId = call.id,
                    name = call.function.name
                )
                messages += toolDto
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
            sessionDao.incrementCounts(sessionId, toolIncrement = toolCallCount)
        }

        // 6) Finalize — usage hisaab + natija.
        sessionDao.recordUsage(
            sessionId = sessionId,
            input = totalInput,
            output = totalOutput,
            cacheRead = 0,
            cacheWrite = 0,
            reasoning = 0
        )
        // Kadam 4: turn khatm — memory commit (likhai pehle hi
        // persist hai; yaha sirf chakkar poora hota hai).
        memoryManager?.commitTurn(sessionId)
        // §1 title — charan 2: pehla exchange poora hone par
        // background me model se title upgrade (session ke apne
        // chune provider/model se — `resolved`; koi default nahi).
        // Asal niyam jaisa: derived placeholder teesre exchange
        // tak upgrade ka mauka pata hai; `llm`/`user` darje ka
        // title kabhi nahi badalta (jaanch generator ke andar).
        if (finalMessage != null) {
            val userTurns = history.count { it.role == "user" }
            if (userTurns in 1..3) {
                titleScope.launch {
                    titleGenerator.upgradeTitle(sessionId, request.userText, resolved)
                }
            }
        }
        return when {
            finalMessage != null -> TurnResult(
                sessionId = sessionId,
                finalMessage = finalMessage,
                iterations = iterations,
                status = if (truncated) TurnStatus.Partial else TurnStatus.Completed,
                truncated = truncated,
                compressionApplied = compressionApplied,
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
                inputTokens = totalInput,
                outputTokens = totalOutput
            )
        }
    }

    /**
     * Ek model call + retry loop. 429/5xx/network par RetryPolicy ke
     * hisaab se ruk kar dobara; khaali jawab par ek baar dobara.
     */
    private suspend fun callWithRetry(
        resolved: ResolvedCall,
        apiRequest: ChatCompletionRequest
    ): com.hermes.agent.providers.ChatCompletionResponse {
        var attempt = 0
        while (true) {
            attempt++
            currentCoroutineContext().ensureActive()
            try {
                val response = openAiClient.chatCompletion(
                    baseUrl = resolved.baseUrl,
                    apiKey = resolved.apiKey,
                    request = apiRequest
                )
                val choice = response.choices.firstOrNull()
                val reply = choice?.message
                if (reply == null ||
                    (reply.content.isNullOrBlank() && reply.toolCalls.isNullOrEmpty())
                ) {
                    when (val d = RetryPolicy.decideEmptyResponse(attempt)) {
                        is RetryDecision.RetryAfter -> {
                            delay(d.delayMs)
                            continue
                        }
                        is RetryDecision.GiveUp -> return response // Loop khaali-jawab pakdega.
                    }
                }
                return response
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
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
            toolRegistry.dispatch(call.function.name, call.function.arguments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "galti: auzaar '${call.function.name}' chalte hue fail — ${e.message ?: e::class.simpleName}"
        }
    }

    private suspend fun saveAssistantMessage(sessionId: String, reply: ChatMessageDto) {
        val toolCallsJson = reply.toolCalls
            ?.takeIf { it.isNotEmpty() }
            ?.let { json.encodeToString(it) }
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
