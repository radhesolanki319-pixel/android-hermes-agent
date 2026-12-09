package com.hermes.agent.agent

import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ToolCallDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * MoA — Mixture of Agents — PARITY_LIST §1.
 *
 * Asal roop: `agent/moa_loop.py` ka one-shot raasta
 * (`aggregate_moa_context`) + facade ki guidance-attach soch.
 * Flow wahi hai:
 * 1. Baat-cheet ka **advisory view** banta hai — system prompt
 *    hata kar, tool calls inline text bankar, tool results
 *    pichle assistant turn me preview (head+tail) bankar; view
 *    hamesha ek user turn par khatm hota hai.
 * 2. Har **reference (advisor) model** ko wahi view, ek khaas
 *    "tum acting agent NAHI ho" wale system prompt ke saath,
 *    parallel bheja jata hai. Fail hone wala advisor turn ko
 *    kabhi nahi rokta — uski jagah `[failed: …]` note aati hai.
 * 3. **Aggregator** call saare jawabon ko jod kar chhota,
 *    kaam-ka guidance banata hai (asal synthesis prompt
 *    hu-ba-hu). Synthesis fail ho toh guidance = jude hue
 *    reference jawab hi rehte hain; saare advisor fail hon
 *    toh aggregator call hoti hi nahi.
 * 4. Guidance block acting model ki request-copy ke aakhir me
 *    ek alag user message bankar judta hai — stored transcript
 *    me kabhi nahi (asal `_attach_reference_guidance` wala
 *    cache invariant: prefix byte-stable rehta hai). Turn ke
 *    baad ke iterations me wahi guidance "stale" note ke saath
 *    dobara judti hai (asal user_turn cadence).
 *
 * ⭐ Config ka pakka niyam (asal Python se jaan-boojh kar
 * alag): Python preset me baked default reference list aur
 * default aggregator hota hai — yaha **koi default list
 * NAHI hai**. Reference models sirf woh hain jo user ne
 * configure kiye ([ProviderConfigStore.getMoaReferenceModels]);
 * **2 se kam hon toh MoA poora band** rehta hai aur turn
 * bilkul purane single-model tareeke se chalta hai. Aggregator
 * model bhi user ka configure kiya hua; na ho toh session ka
 * apna model synthesis karta hai.
 *
 * Seemaein (saaf likhi):
 * - Saare MoA calls **session wale provider route** par hi
 *   chalte hain — sirf model badalta hai (auxiliary layer
 *   wali hi suraksha soch: ek provider ki key dusre endpoint
 *   par kabhi nahi jati). Python har slot ka apna provider
 *   runtime resolve karta hai; per-slot provider yaha nahi hai.
 * - Per-slot reasoning_effort, per-model context-window trim,
 *   reference timeout/max-tokens cap aur privacy filter
 *   (display/full redaction) yaha nahi laye gaye — advisor ka
 *   jawab sirf acting model ki request me jata hai, koi UI
 *   surface ya trace file yaha banti hi nahi. Window se bada
 *   view provider se 400 la sakta hai — woh advisor sirf
 *   `[failed: …]` note bankar reh jata hai, baaki chalte hain.
 * - Interrupt par fan-out coroutine cancellation se rukta
 *   hai; Python ke "late accounting" wale hisse ka yaha koi
 *   jod nahi (usage sirf poore hue calls ka judta hai).
 */
class Moa(
    private val openAiClient: OpenAiClient,
    private val configStore: ProviderConfigStore
) {

    /** User ke configure kiye reference models — saaf, dohre hata kar. */
    fun configuredReferenceModels(): List<String> =
        configStore.getMoaReferenceModels()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

    /** MoA tabhi chalega jab kam se kam 2 reference models configure hon. */
    fun isEnabled(): Boolean = configuredReferenceModels().size >= 2

    /**
     * Ek user turn ke liye MoA guidance banao. Configure na ho
     * (2 se kam models) toh null — bulane wala request bilkul
     * purani rakhta hai. Kabhi exception nahi phekta
     * ([CancellationException] ke siwa): fan-out ya synthesis ki
     * har gadbad ya toh note bankar aati hai ya guidance ke
     * fallback roop me; poori prakriya hi fail ho jaye toh bhi
     * guidance ka all-failed block banta hai, turn nahi rukta.
     */
    suspend fun guidanceForTurn(
        sessionCall: ResolvedCall,
        userPrompt: String,
        apiMessages: List<ChatMessageDto>
    ): MoaGuidance? {
        val referenceModels = configuredReferenceModels()
        if (referenceModels.size < 2) return null

        val refMessages = referenceMessages(apiMessages)
        val outputs = runReferencesParallel(referenceModels, refMessages, sessionCall)
        var inputTokens = outputs.sumOf { it.inputTokens }
        var outputTokens = outputs.sumOf { it.outputTokens }

        val successful = outputs.filter { !isFailedReference(it.text) }
        val failedLabels = outputs.filter { isFailedReference(it.text) }.map { it.label }
        val degraded = degradedNotice(failedLabels)
        val allLabels = outputs.joinToString(", ") { it.label }

        if (successful.isEmpty()) {
            // Saare advisor fail — aggregator call hi nahi hogi
            // (khaali par synthesis provider timeout tak atka
            // sakti hai; asal niyam bhi yahi hai).
            val notice = degraded.ifBlank { "[Reference models unavailable]" }
            return MoaGuidance(
                header = "[Mixture of Agents context — all reference models failed. " +
                    "Proceeding without aggregated guidance.]\n" +
                    "References: $allLabels",
                body = notice,
                referenceCount = outputs.size,
                inputTokens = inputTokens,
                outputTokens = outputTokens
            )
        }

        val joined = joinReferenceOutputs(successful, degraded)

        // Aggregator: user ka configure kiya model, warna session
        // ka apna. Route hamesha session wali (auxiliary layer
        // wali soch — sirf model badalta hai).
        val aggregatorModel = configStore.getMoaAggregatorModel()
            ?.trim()?.takeIf { it.isNotBlank() } ?: sessionCall.model
        val aggregatorLabel = slotLabel(sessionCall, aggregatorModel)
        val synthPrompt =
            "You are the aggregator in a Mixture of Agents process. Synthesize the " +
                "reference responses into concise, actionable guidance for the main " +
                "Hermes agent. Focus on next steps, tool-use strategy, risks, and any " +
                "disagreements. Do not answer the user directly unless that is all that " +
                "is needed; produce context the main agent should use in its normal loop.\n\n" +
                "Original user prompt:\n$userPrompt\n\n" +
                "Reference responses:\n$joined"

        var synthesis = ""
        try {
            val response = openAiClient.chatCompletion(
                baseUrl = sessionCall.baseUrl,
                apiKey = sessionCall.apiKey,
                request = ChatCompletionRequest(
                    model = aggregatorModel,
                    messages = listOf(ChatMessageDto(role = "user", content = synthPrompt)),
                    temperature = configStore.getMoaAggregatorTemperature(),
                    reasoningEffort = sessionCall.reasoningEffort,
                    extraBody = sessionCall.extraBody
                )
            )
            inputTokens += response.usage?.promptTokens?.toLong() ?: 0L
            outputTokens += response.usage?.completionTokens?.toLong() ?: 0L
            synthesis = response.firstContent()?.trim().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Synthesis fail — guidance jude hue jawab hi rahenge
            // (asal `(synthesis or joined)` wala fallback).
            synthesis = ""
        }

        val body = synthesis.ifBlank { joined }
        return MoaGuidance(
            header = "[Mixture of Agents context — use this as private guidance for the " +
                "normal Hermes agent loop. You may call tools, continue reasoning, or " +
                "finish normally.]\n" +
                "Aggregator: $aggregatorLabel\n" +
                "References: $allLabels",
            body = body,
            referenceCount = outputs.size,
            inputTokens = inputTokens,
            outputTokens = outputTokens
        )
    }

    /** Ek slot ka label — asal `provider:model` roop. */
    private fun slotLabel(sessionCall: ResolvedCall, model: String): String =
        "${sessionCall.profile.id}:$model"

    /** Fail hue advisors ki khabar — policy "silent" ho toh khaali. */
    private fun degradedNotice(failedLabels: List<String>): String {
        if (failedLabels.isEmpty()) return ""
        if (configStore.getMoaDegradedPolicy() == "silent") return ""
        return "[Reference models unavailable: ${failedLabels.joinToString(", ")}]"
    }

    /**
     * Saare reference models ko parallel bulana — slot ke order
     * me hi natije laute hain. Ek ki gadbad dusro ko nahi rokti.
     */
    private suspend fun runReferencesParallel(
        referenceModels: List<String>,
        refMessages: List<ChatMessageDto>,
        sessionCall: ResolvedCall
    ): List<MoaReferenceOutput> = coroutineScope {
        val semaphore = Semaphore(MAX_REFERENCE_WORKERS)
        val temperature = configStore.getMoaReferenceTemperature()
        referenceModels.map { model ->
            async {
                semaphore.withPermit {
                    runReference(model, refMessages, sessionCall, temperature)
                }
            }
        }.awaitAll()
    }

    /**
     * Ek advisor call — kabhi exception nahi; fail par
     * `[failed: …]` note. Advisor ko session ke reasoning/extra
     * body NAHI milte (asal niyam: reference models global
     * reasoning inherit nahi karte — warna har advisor par
     * kharcha guna ho jata hai).
     */
    private suspend fun runReference(
        model: String,
        refMessages: List<ChatMessageDto>,
        sessionCall: ResolvedCall,
        temperature: Double?
    ): MoaReferenceOutput {
        val label = slotLabel(sessionCall, model)
        val messages = ArrayList<ChatMessageDto>(refMessages.size + 1)
        messages += ChatMessageDto(role = "system", content = REFERENCE_SYSTEM_PROMPT)
        messages += refMessages
        return try {
            val response = openAiClient.chatCompletion(
                baseUrl = sessionCall.baseUrl,
                apiKey = sessionCall.apiKey,
                request = ChatCompletionRequest(
                    model = model,
                    messages = messages,
                    temperature = temperature
                )
            )
            val text = response.firstContent()?.trim()?.takeIf { it.isNotEmpty() }
                ?: "(empty response)"
            MoaReferenceOutput(
                label = label,
                text = text,
                inputTokens = response.usage?.promptTokens?.toLong() ?: 0L,
                outputTokens = response.usage?.completionTokens?.toLong() ?: 0L
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MoaReferenceOutput(
                label = label,
                text = "[failed: ${e.message ?: e::class.simpleName ?: "anjaani galti"}]"
            )
        }
    }

    companion object {
        /** Ek saath chalne wale advisor calls ki hadd (asal `_MAX_REFERENCE_WORKERS`). */
        const val MAX_REFERENCE_WORKERS = 8

        /** Advisory view me ek tool result ka char budget (head+tail preview). */
        const val REFERENCE_TOOL_RESULT_BUDGET = 4000

        /** Advisor ka system prompt — asal hu-ba-hu (framing ke bina advisor khud ko acting agent samajh kar mana kar deta hai). */
        val REFERENCE_SYSTEM_PROMPT: String = """
            You are a reference advisor in a Mixture of Agents (MoA) process. You are NOT the acting agent and you do NOT execute anything: you cannot call tools, run commands, browse, or access files, repositories, or URLs, and you should not try to or apologize for being unable to. A separate aggregator/orchestrator model holds those capabilities and will take the actual actions.

            CRITICAL: You must NEVER claim or imply that you have executed a command, downloaded a file, accessed a URL, or performed any action. You can only analyze and advise based on the conversation context. Examples of what to avoid:
            - Bad: "I ran curl and got 404."
            - Bad: "I downloaded the file successfully."
            - Bad: "I checked the repository and found..."
            - Good: "Based on the error pattern, a curl request to that URL would likely return 404."
            - Good: "The conversation suggests downloading this file may help."
            - Good: "From the context, checking the repository would reveal..."

            The conversation below is the current state of a task handled by that acting agent. Your job is to give your most intelligent analysis of that state: understand the goal, reason about the problem, and advise on what to do next. Surface the best approach, concrete next steps and tool-use strategy, likely pitfalls and risks, and anything the acting agent may have missed or gotten wrong. Assume any referenced files, URLs, or systems exist and reason about them from the context given rather than asking for access.

            Respond with your advice directly — no preamble, no disclaimers about tools or access. Advise in prose: never emit a tool call or a JSON tool-call object, because the aggregator replays what looks like one. Your response is private guidance handed to the aggregator, not an answer shown to the user. NEVER claim to have executed anything.
        """.trimIndent()

        /** Advisory view ke aakhir me judne wala synthetic user turn (asal `_ADVISORY_INSTRUCTION`). */
        const val ADVISORY_INSTRUCTION: String =
            "[The conversation above is the current state of the task. Give your " +
                "most intelligent judgement: what is going on, what should happen next, " +
                "what risks or mistakes you see, and how the acting agent should " +
                "proceed.]"

        /** Purani (isi turn ki shuru me bani) guidance ke saath judne wala note (asal `_STALE_GUIDANCE_NOTE`). */
        const val STALE_GUIDANCE_NOTE: String =
            "This guidance was produced earlier in this turn, before the tool results below it. " +
                "Check the transcript before acting on it: a step it suggests may already have run, and " +
                "repeating a completed tool call is never the next step."

        /** Advisor ka jawab fail/skip sentinel hai ya nahi. */
        fun isFailedReference(text: String): Boolean {
            val t = text.trimStart().lowercase()
            return t.startsWith("[failed:") || t.startsWith("[skipped:")
        }

        /** Numbered reference blocks — aggregator ke synthesis prompt ke liye. */
        fun joinReferenceOutputs(outputs: List<MoaReferenceOutput>, degraded: String = ""): String {
            val joined = outputs.mapIndexed { index, output ->
                "Reference ${index + 1} — ${output.label}:\n${output.text}"
            }.joinToString("\n\n")
            if (degraded.isBlank()) return joined
            return if (joined.isEmpty()) degraded else "$joined\n\n$degraded"
        }

        /** Tool result ka head+tail preview — beech ka hissa `[... N chars omitted ...]` se. */
        fun truncateToolResult(text: String, budget: Int = REFERENCE_TOOL_RESULT_BUDGET): String {
            if (text.length <= budget) return text
            val half = budget / 2
            val omitted = text.length - 2 * half
            return text.substring(0, half) +
                "\n[... $omitted chars omitted ...]\n" +
                text.substring(text.length - half)
        }

        /** Ek assistant turn ke tool calls ka inline text roop (asal `[called tool: name(args)]`). */
        fun renderToolCalls(toolCalls: List<ToolCallDto>?): String {
            if (toolCalls.isNullOrEmpty()) return ""
            return toolCalls.joinToString("\n") { call ->
                val name = call.function.name.ifBlank { "tool" }
                val args = call.function.arguments
                if (args.isNotBlank()) "[called tool: $name($args)]" else "[called tool: $name]"
            }
        }

        /** Message ka saada text — string content, warna parts ke text jod kar. */
        fun flattenText(message: ChatMessageDto): String {
            message.content?.let { return it }
            val parts = message.contentParts ?: return ""
            return parts.joinToString("") { it.text ?: "" }
        }

        /**
         * Baat-cheet ka advisory view (asal `_reference_messages`):
         * system prompt gayab; user/assistant sirf text; tool calls
         * inline; tool results pichle assistant turn me preview
         * bankar; khaali turn chhod diye jate hain; view hamesha
         * user turn par khatm hota hai (zaroorat par synthetic
         * maang judti hai). Kuch bhi render na ho toh aakhri user
         * turn hi fallback hai.
         */
        fun referenceMessages(messages: List<ChatMessageDto>): List<ChatMessageDto> {
            val rendered = ArrayList<ChatMessageDto>()
            var lastUserContent: String? = null
            for (msg in messages) {
                val text = flattenText(msg)
                when (msg.role) {
                    "user" -> {
                        var t = text
                        if (t.isBlank() && !msg.contentParts.isNullOrEmpty()) {
                            // Sirf-tasveer wala turn: khaali user message
                            // sakht providers 400 dete hain, aur chhodne
                            // se baari (alternation) toot ti hai.
                            t = "[user sent non-text content (e.g. an image attachment)]"
                        }
                        if (t.isBlank()) continue
                        lastUserContent = t
                        rendered += ChatMessageDto(role = "user", content = t)
                    }
                    "assistant" -> {
                        val parts = ArrayList<String>()
                        if (text.isNotBlank()) parts += text.trim()
                        val callsText = renderToolCalls(msg.toolCalls)
                        if (callsText.isNotEmpty()) parts += callsText
                        if (parts.isNotEmpty()) {
                            rendered += ChatMessageDto(
                                role = "assistant",
                                content = parts.joinToString("\n")
                            )
                        }
                    }
                    "tool" -> {
                        // Tool result alag role me NAHI — pichle
                        // assistant turn ke text me judta hai (sakht
                        // providers tool-role bina tool_calls ke 400
                        // dete hain). Aage koi assistant turn na ho
                        // toh naya khulta hai.
                        val block = "[tool result: ${truncateToolResult(text)}]"
                        val last = rendered.lastOrNull()
                        if (last != null && last.role == "assistant") {
                            rendered[rendered.lastIndex] =
                                last.copy(content = (last.content ?: "") + "\n" + block)
                        } else {
                            rendered += ChatMessageDto(role = "assistant", content = block)
                        }
                    }
                    // system aur baaki roles advisory view me nahi aate.
                }
            }
            // Sakht providers aakhri assistant turn ko prefill
            // man kar 400 dete hain — synthetic user maang jodo.
            if (rendered.isNotEmpty() && rendered.last().role == "assistant") {
                rendered += ChatMessageDto(role = "user", content = ADVISORY_INSTRUCTION)
            }
            if (rendered.isEmpty()) {
                if (lastUserContent != null) {
                    return listOf(ChatMessageDto(role = "user", content = lastUserContent))
                }
                for (msg in messages.asReversed()) {
                    if (msg.role != "user") continue
                    val t = flattenText(msg)
                    if (t.isNotBlank()) {
                        return listOf(ChatMessageDto(role = "user", content = t))
                    }
                }
            }
            return rendered
        }
    }
}

/** Ek advisor ka natija — label, jawab (ya `[failed: …]` note) aur usage. */
data class MoaReferenceOutput(
    val label: String,
    val text: String,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0
)

/**
 * Ek turn ki MoA guidance — [render] se request me judne wala
 * block banta hai. Turn ke baad ke iterations me wahi guidance
 * `stale = true` ke saath judti hai (asal user_turn cadence:
 * guidance turn ki shuru me banti hai, tool results ke baad
 * use dohrana khatarnak ho sakta hai — isiliye note).
 */
class MoaGuidance(
    val header: String,
    val body: String,
    val referenceCount: Int,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0
) {
    fun render(stale: Boolean): String {
        return if (stale) {
            header + "\n\n" + Moa.STALE_GUIDANCE_NOTE + "\n" + body
        } else {
            header + "\n\n" + body
        }
    }
}
