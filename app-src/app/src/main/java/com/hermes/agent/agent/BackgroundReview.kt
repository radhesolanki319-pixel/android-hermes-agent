package com.hermes.agent.agent

import com.hermes.agent.memory.MemoryManager
import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ToolDefinitionDto
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.ToolRegistry
import com.hermes.agent.tools.Toolsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap

/**
 * Background review / self-improving — FINAL_PLAN §1 (PARITY_LIST §1).
 *
 * Asal roop: `agent/background_review.py` + `run_agent.py` ka
 * `_spawn_background_review` + `agent/turn_finalizer.py` ka trigger
 * hissa (notes/agent). Vyavhaar hu-ba-hu wahi:
 *
 * - Turn khatm hone ke BAAD (jawab user tak pahunchne ke baad) ek
 *   halka review pass apne scope me chalta hai — live reply ko
 *   kabhi nahi rokta, usse race nahi karta.
 * - Trigger do nudge counters se: (1) memory — har
 *   [MEMORY_NUDGE_INTERVAL] user turns par (MemoryManager.beginTurn
 *   ka jhanda, jo HermesAgent yaha deta hai); (2) skills —
 *   `skill_manage` ke bina [SKILL_NUDGE_INTERVAL] tool iterations
 *   ho jayein toh (counter yahi rehta hai; live turn me
 *   `skill_manage` chale toh reset — asal `tool_executor.py`).
 * - Review wahi provider/model/key istemal karta hai jo is session
 *   ke turn ne chuna tha (`ResolvedCall` — Settings wala chunav;
 *   koi default model nahi, koi baked key nahi). Asal ka aux-model
 *   routing (`auxiliary.background_review`) yaha NAHI hai — review
 *   hamesha session ke apne model par chalta hai, isiliye snapshot
 *   poora replay hota hai (routed-path wala digest yaha bekaar hai).
 * - Review ke paas sirf ek whitelist hai (asal dispatch-side
 *   whitelist): `skill_manage`, `skills_list`, `skill_view`,
 *   `read_file`, `search_files` — aur memory trigger par `memory`
 *   bhi. Baaki har tool call par deny sandesh milta hai, dispatch
 *   hota hi nahi.
 * - Suraksha ke niyam (asal ke wahi):
 *   - Anumati (ApprovalGate NEEDS_APPROVAL) wala kaam review me
 *     **auto-deny** hota hai — bina user ke saamne wala pass user
 *     se anumati nahi mangega (asal `_bg_review_auto_deny`).
 *   - Unattended review memory `remove` nahi kar sakta (asal
 *     unattended memory-delete gate) — sirf add/replace.
 *   - Review apni baat-cheet session DB me KABHI nahi likhta —
 *     snapshot ki copy par chalta hai; likhai sirf memory/skill
 *     stores me hoti hai (whitelisted tools se).
 *   - Naya live turn aate hi chal raha review cancel ho jata hai
 *     (asal `cancel_background_review_for_live_turn`) — review
 *     kabhi live turn ko intezaar nahi karata.
 *   - Cron turns par review nahi chalta (asal
 *     `skip_background_review` — bina human ke woh kharcha bekaar).
 * - Review ke kaam ka saar `onSummary` callback se milta hai (asal
 *   `background_review_callback`); kuch na bache toh khamoshi.
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - WorkManager NAHI istemal hua: review ko turn ki zinda snapshot
 *   + wahi `ResolvedCall` chahiye; WorkManager ka tick der se aur
 *   bina snapshot ke aata. Isiliye title-generator wala
 *   `CoroutineScope(SupervisorJob + Dispatchers.Default)` roop —
 *   process mare toh review bhi marega (asal daemon thread bhi
 *   process ke saath marta hai).
 * - Input-token budget: asal context-window se 75% nikaalta hai;
 *   yaha window ki jaankari uplabdh nahi, isiliye asal ka hi
 *   fallback [MAX_REVIEW_INPUT_TOKENS] lagta hai.
 * - Advertised tools sirf whitelist ke hain (asal fork parent ke
 *   poore tools dikhata hai, dispatch rokta hai — woh byte-parity
 *   prompt-cache ke liye thi; yaha review alag request hai, isliye
 *   seedha whitelist hi dikhaya jata hai — dispatch ka vyavhaar
 *   ek jaisa hai).
 */
class BackgroundReview(
    private val openAiClient: OpenAiClient,
    private val toolRegistry: ToolRegistry,
    private val memoryManager: MemoryManager? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Review ke kaam ki khabar — asal `background_review_callback`. */
    private val onSummary: ((sessionId: String, summary: String) -> Unit)? = null
) {
    /**
     * Review chalu hai ya nahi (asal `auxiliary.background_review.
     * enabled`, default chalu — config kharab ho toh bhi fail-open).
     * Explicit [reviewNow] isse nahi rukta (asal /refine bhi nahi).
     */
    @Volatile
    var enabled: Boolean = true

    private val json = Json { ignoreUnknownKeys = true }

    /** Session ke hisaab se `skill_manage` ke bina hue tool calls. */
    private val itersSinceSkill = ConcurrentHashMap<String, Int>()

    /** Session ke hisaab se chal raha review job (ek samay ek hi). */
    private val activeReviews = ConcurrentHashMap<String, Job>()

    // ------------------------------------------------------------------
    // HermesAgent se aane wale sanket
    // ------------------------------------------------------------------

    /**
     * Live turn me ek tool call hua — skill nudge counter ke liye.
     * `skill_manage` chale toh counter reset (asal tool_executor ka
     * reset), baaki har call par +1.
     */
    fun noteToolCall(sessionId: String, toolName: String) {
        if (toolName == TOOL_SKILL_MANAGE) {
            itersSinceSkill[sessionId] = 0
        } else {
            itersSinceSkill[sessionId] = (itersSinceSkill[sessionId] ?: 0) + 1
        }
    }

    /**
     * Naya live turn (ya turn cancel) — chal raha review supersede.
     * Cancel turant hota hai, intezaar kabhi nahi (asal bounded wait
     * ke baad bhi live turn aage badhta hai; yaha coroutine cancel
     * wahi kaam karta hai).
     */
    fun cancelForLiveTurn(sessionId: String) {
        activeReviews.remove(sessionId)?.cancel()
    }

    /** Is session ka review abhi chal raha hai ya nahi (jaanch ke liye). */
    fun isRunning(sessionId: String): Boolean =
        activeReviews[sessionId]?.isActive == true

    /**
     * Turn khatm — review ka faisla yahi hota hai (asal
     * turn_finalizer). HermesAgent sirf tab bulata hai jab turn
     * aakhri jawab ke saath poora hua ho; baaki gates (enabled,
     * cron, trigger, tool uplabdhata) yahi lagte hain. Review apne
     * scope me launch hota hai — yeh call kabhi block nahi karti.
     *
     * @param reviewMemoryNudge is turn ki shuruaat par
     *   MemoryManager.beginTurn ka jhanda (memory nudge fire hua).
     */
    fun onTurnFinished(
        sessionId: String,
        snapshot: List<ChatMessageDto>,
        resolved: ResolvedCall,
        reviewMemoryNudge: Boolean,
        source: String
    ) {
        if (!enabled) return
        // Asal skip_background_review — cron ke turn par nahi.
        if (source == "cron") return
        if (snapshot.none { it.role != "system" }) return

        // Memory trigger: nudge fire hua + memory tool asal me
        // uplabdh + kam se kam ek store chalu (asal ki shartein:
        // "memory" valid tool names me + memory store maujud).
        val store = memoryManager?.memoryStore()
        val reviewMemory = reviewMemoryNudge &&
            store != null &&
            (store.memoryEnabled || store.userProfileEnabled) &&
            toolRegistry.find(TOOL_MEMORY) != null

        // Skill trigger: bina skill_manage ke itne tool iterations
        // ho gaye hon (asal turn_finalizer — fire par counter reset).
        var reviewSkills = false
        val iters = itersSinceSkill[sessionId] ?: 0
        if (iters >= SKILL_NUDGE_INTERVAL && toolRegistry.find(TOOL_SKILL_MANAGE) != null) {
            itersSinceSkill[sessionId] = 0
            reviewSkills = true
        }

        if (!reviewMemory && !reviewSkills) return
        spawn(sessionId, snapshot, resolved, reviewMemory, reviewSkills, focus = null)
    }

    /**
     * Explicit review — aane wala `/refine` (§11) yahi darwaza
     * istemal karega: nudge gates nahi lagte, `focus` diya ho toh
     * prompt ke aakhir me judta hai (asal /refine ka focus).
     */
    fun reviewNow(
        sessionId: String,
        snapshot: List<ChatMessageDto>,
        resolved: ResolvedCall,
        reviewMemory: Boolean = true,
        reviewSkills: Boolean = true,
        focus: String? = null
    ) {
        if (snapshot.none { it.role != "system" }) return
        spawn(sessionId, snapshot, resolved, reviewMemory, reviewSkills, focus)
    }

    // ------------------------------------------------------------------
    // Review chalana
    // ------------------------------------------------------------------

    /** Ek session par ek hi review — purana ho toh supersede karke naya. */
    private fun spawn(
        sessionId: String,
        snapshot: List<ChatMessageDto>,
        resolved: ResolvedCall,
        reviewMemory: Boolean,
        reviewSkills: Boolean,
        focus: String?
    ) {
        // Snapshot ki structural copy — review apni list badalta
        // hai, live transcript ko haath nahi lagna chahiye (asal
        // `_clone_background_review_messages`).
        val cloned = snapshot.map { it.copy() }
        activeReviews.remove(sessionId)?.cancel()
        val job = scope.launch {
            try {
                runReview(sessionId, cloned, resolved, reviewMemory, reviewSkills, focus)
            } catch (e: CancellationException) {
                // Supersede/cancel — khamoshi se khatm (asal bhi yahi).
            } catch (e: Exception) {
                // Review ki gadbad kabhi bahar nahi aati (asal: sirf
                // warning log; yaha koi logger nahi — khamoshi).
            } finally {
                // Sirf apna hi job hatao — successor ka nahi (asal
                // finish_background_review_run ki ABA-suraksha).
                val current = currentCoroutineContext()[Job]
                if (activeReviews[sessionId] === current) {
                    activeReviews.remove(sessionId)
                }
            }
        }
        activeReviews[sessionId] = job
    }

    /**
     * Asal review fork ka Kotlin roop: snapshot + review prompt par
     * ek chhota tool-loop (zyada se zyada [REVIEW_MAX_ITERATIONS]
     * model calls), sirf whitelisted dispatch ke saath.
     */
    private suspend fun runReview(
        sessionId: String,
        snapshot: List<ChatMessageDto>,
        resolved: ResolvedCall,
        reviewMemory: Boolean,
        reviewSkills: Boolean,
        focus: String?
    ) {
        val whitelist = whitelistFor(reviewMemory)
        val definitions = toolDefinitions(whitelist)
        if (definitions.isEmpty()) return

        val prompt = buildString {
            append(reviewPrompt(reviewMemory, reviewSkills))
            if (!focus.isNullOrBlank()) {
                append("\n\nThe user explicitly requested this review with the following ")
                append("focus — prioritize it over the general instructions above:\n")
                append(focus.trim())
            }
            append("\n\nYou can only call ")
            append(if (reviewMemory) "memory and skill " else "skill ")
            append("management tools. Other tools will be denied at runtime — do not attempt them.")
        }

        val messages = ArrayList<ChatMessageDto>(snapshot.size + 1)
        messages += snapshot
        messages += ChatMessageDto(role = "user", content = prompt)

        val actions = LinkedHashSet<String>()
        var inputTokens = 0L
        var iterations = 0
        while (iterations < REVIEW_MAX_ITERATIONS) {
            currentCoroutineContext().ensureActive()
            iterations++
            val response = try {
                openAiClient.chatCompletion(
                    baseUrl = resolved.baseUrl,
                    apiKey = resolved.apiKey,
                    request = ChatCompletionRequest(
                        model = resolved.model,
                        messages = messages.toList(),
                        reasoningEffort = resolved.reasoningEffort,
                        extraBody = resolved.extraBody,
                        tools = definitions
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Review fail — khamoshi se khatm (asal bhi sirf
                // warning deta hai; live turn par koi asar nahi).
                return
            }
            inputTokens += (response.usage?.promptTokens ?: 0).toLong()
            val reply = response.choices.firstOrNull()?.message ?: return
            messages += reply
            val calls = reply.toolCalls
            if (calls.isNullOrEmpty()) break // "Nothing to save." ya saar — khatm.
            for (call in calls) {
                currentCoroutineContext().ensureActive()
                val name = call.function.name
                val result = when {
                    name !in whitelist -> denyMessage(name, reviewMemory)
                    name == TOOL_MEMORY && memoryRemoveBlocked(call.function.arguments) ->
                        ToolJson.error(
                            "Background review (unattended) memory 'remove' nahi kar sakta — " +
                                "sirf add/replace. Entry hatana live turn me user ke saamne hoga."
                        )
                    else -> toolRegistry.dispatch(
                        name, call.function.arguments, autoDenyApproval = true
                    )
                }
                if (name == TOOL_MEMORY || name == TOOL_SKILL_MANAGE) {
                    actionLine(result)?.let { actions += it }
                }
                messages += ChatMessageDto(
                    role = "tool",
                    content = result,
                    toolCallId = call.id,
                    name = name
                )
            }
            // Kul input budget — ek review isse zyada nahi khayega
            // (asal `_review_input_token_budget`).
            if (inputTokens > MAX_REVIEW_INPUT_TOKENS) break
        }

        if (actions.isNotEmpty()) {
            val summary = actions.joinToString(" · ")
            try {
                onSummary?.invoke(sessionId, summary)
            } catch (e: Exception) {
                // Callback ki gadbad review ko nahi girati.
            }
        }
    }

    // ------------------------------------------------------------------
    // Whitelist + sahayak
    // ------------------------------------------------------------------

    /**
     * Dispatch-side whitelist (asal `_review_tool_whitelist`):
     * skills ke auzaar + sirf-padhne wale file auzaar; `memory`
     * sirf tab jab is review ka trigger memory tha (asal shart —
     * skill-nudge review ko memory tool kabhi nahi milta, taaki
     * bina-dekha fork memory mita na de).
     */
    private fun whitelistFor(reviewMemory: Boolean): Set<String> {
        val base = linkedSetOf(
            TOOL_SKILL_MANAGE, TOOL_SKILLS_LIST, TOOL_SKILL_VIEW,
            TOOL_READ_FILE, TOOL_SEARCH_FILES
        )
        if (reviewMemory) base += TOOL_MEMORY
        return base
    }

    /** Whitelist ke tools ki definitions — registry se (uplabdh wale hi). */
    private fun toolDefinitions(whitelist: Set<String>): List<ToolDefinitionDto> =
        toolRegistry.definitions(setOf(Toolsets.MEMORY, Toolsets.SKILLS, Toolsets.FILE))
            .filter { it.function.name in whitelist }

    /** Whitelist se bahar ke tool ka deny sandesh (asal deny_msg_fmt). */
    private fun denyMessage(toolName: String, reviewMemory: Boolean): String {
        val memoryPhrase = if (reviewMemory) " and memory for notes (add only)" else ""
        return ToolJson.error(
            "Background review denied non-whitelisted tool: $toolName. Allowed here: " +
                "skill_view/skills_list/read_file/search_files to read, " +
                "skill_manage(action='patch'|...) to change skills$memoryPhrase. " +
                "Do not retry $toolName."
        )
    }

    /**
     * Unattended memory-delete gate: `remove` action — seedha ya
     * batch ke andar — review se nahi chalega (asal gate).
     */
    private fun memoryRemoveBlocked(argsJson: String): Boolean {
        val args = try {
            json.parseToJsonElement(argsJson).jsonObject
        } catch (e: Exception) {
            return false
        }
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: return false
        if (action == "remove") return true
        if (action == "batch" || action == "resolve_batch") {
            val ops = args["operations"]?.jsonArray ?: return false
            return ops.any { element ->
                try {
                    element.jsonObject["action"]?.jsonPrimitive?.contentOrNull == "remove"
                } catch (e: Exception) {
                    false
                }
            }
        }
        return false
    }

    /**
     * Ek kamyaab memory/skill_manage natije ki saar-line (asal
     * `summarize_background_review_actions` ka saada roop: kamyaab
     * natije ka `message` hi khabar hai). Na mile toh null.
     */
    private fun actionLine(resultJson: String): String? {
        val obj = try {
            json.parseToJsonElement(resultJson).jsonObject
        } catch (e: Exception) {
            return null
        }
        val success = obj["success"]?.jsonPrimitive?.contentOrNull == "true"
        if (!success) return null
        val message = obj["message"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        return message.takeIf { it.isNotBlank() }?.take(MAX_ACTION_LINE_CHARS)
    }

    /** Kaunsa review prompt — (memory, skills) ke hisaab se (asal `_PROMPT_NAME_BY_SCOPE`). */
    private fun reviewPrompt(reviewMemory: Boolean, reviewSkills: Boolean): String =
        if (reviewMemory && reviewSkills) {
            COMBINED_REVIEW_PROMPT
        } else if (reviewMemory) {
            MEMORY_REVIEW_PROMPT
        } else {
            SKILL_REVIEW_PROMPT
        }

    companion object {
        /** Asal `_REVIEW_MAX_ITERATIONS` — ek review me zyada se zyada model calls. */
        const val REVIEW_MAX_ITERATIONS = 16

        /** Asal `_skill_nudge_interval` default (config `skills.creation_nudge_interval`). */
        const val SKILL_NUDGE_INTERVAL = 10

        /**
         * Asal `_REVIEW_MAX_INPUT_TOKENS_FALLBACK` — context window
         * na pata ho toh ek review ka kul input budget.
         */
        const val MAX_REVIEW_INPUT_TOKENS = 120_000L

        /** Saar-line ki zyada se zyada lambai (asal preview limit ke andaaz me). */
        const val MAX_ACTION_LINE_CHARS = 160

        const val TOOL_MEMORY = "memory"
        const val TOOL_SKILL_MANAGE = "skill_manage"
        const val TOOL_SKILLS_LIST = "skills_list"
        const val TOOL_SKILL_VIEW = "skill_view"
        const val TOOL_READ_FILE = "read_file"
        const val TOOL_SEARCH_FILES = "search_files"
    }
}

// ---------------------------------------------------------------------------
// Review prompts — asal `agent/background_review.py` ke
// `_MEMORY_REVIEW_PROMPT` / `_SKILL_REVIEW_PROMPT` /
// `_COMBINED_REVIEW_PROMPT` hu-ba-hu (sajhe hisse wahi:
// routing block, lesson-layer block, do-not-capture block).
// ---------------------------------------------------------------------------

/** Memory ke do store — har tathya ke liye sahi store chunna. */
private const val MEMORY_ROUTING_BLOCK =
    "TWO distinct stores — pick the right one for each fact:\n" +
        "  • USER.md (memory tool, target='user'): who the user is — persona, preferences, " +
        "communication and work style, personal details they revealed, and expectations about how you " +
        "should behave.\n" +
        "  • MEMORY.md (memory tool, target='memory'): facts about the ENVIRONMENT you operate in — " +
        "tool quirks, project conventions, config gotchas, paths and endpoints that matter.\n\n" +
        "One fact goes to ONE store, never both — writing it to both bloats both files until they hit " +
        "their size limits and crowds out the facts that matter; misrouting it puts it where the next " +
        "session won't look. If the tool schema lists only one " +
        "target, that store is the only one enabled — use it and skip the other.\n\n"

private const val MEMORY_REVIEW_PROMPT =
    "Review the conversation above and consider saving to memory if appropriate.\n\n" +
        "Memory has " + MEMORY_ROUTING_BLOCK +
        "If something stands out, save it once, in the right store, using the memory tool with the " +
        "matching target. If nothing is worth saving, just say 'Nothing to save.' and stop."

/** Skill kaisa likha jaye — sajha shape contract. */
private const val LESSON_LAYER_BLOCK =
    "What a skill IS: the instructions for doing a class of task the most efficient and correct " +
        "way, to THIS user's specifications — the procedure, the tools and commands that work, the " +
        "order, the user's preferences for how the result should look, and the pitfalls that cost time. " +
        "A future session should be able to follow it and produce what the user wants on the first " +
        "try. Everything below is about writing that well:\n" +
        "  • Procedure first: the steps in the order they are done, with the concrete commands, tool " +
        "calls, and decision points. Lessons and pitfalls attach to the step they affect.\n" +
        "  • A pitfall is a generalizable rule + one clause of WHY (the mechanism), imperative. 'Grep the " +
        "test tree for the SYMBOL before widening a helper signature — hand-rolled mocks reimplement the " +
        "old shape and fail on a shard you did not run.' Not a narrative of what happened this session.\n" +
        "  • No PR/issue numbers, dates, ticket IDs, or quoted user text as content — the rule must stand " +
        "without the incident behind it. Keep a short quote ONLY when the quote itself is the clearest " +
        "statement of the rule.\n" +
        "  • The same lesson learned twice is ONE rule. Before adding, search the skill (and its " +
        "references/) for the rule already stated; strengthen or clarify it rather than appending a " +
        "second copy.\n" +
        "  • Not a duplicate of what the environment already teaches: repo AGENTS.md files, tool schema " +
        "descriptions, and other always-loaded context. A skill carries the WORKFLOW and the pitfalls; " +
        "it does not restate the codebase map or a tool's parameter list.\n" +
        "  • Always-on rules (standing user preferences, gates that apply to every instance of the " +
        "task) live in SKILL.md itself, whole. references/ is for depth that is only needed sometimes: " +
        "a decision table, a recipe, a domain note — each file topical and reusable, never " +
        "'<date>-<incident>.md'. Prefer extending an existing references/ file over creating one; " +
        "a skill with dozens of one-off references is the failure shape, not the goal.\n" +
        "  • Fix the skill in place when it is wrong: edit the sentence that misled, do not append " +
        "'UPDATE: actually...' underneath it.\n\n"

/** Skill me kya NAHI pakadna — sajha tail. */
private const val DO_NOT_CAPTURE_BLOCK =
    " (these become persistent self-imposed constraints that bite you later when the environment " +
        "changes):\n" +
        "  • Environment-dependent failures: missing binaries, fresh-install errors, post-migration " +
        "path mismatches, 'command not found', unconfigured credentials, uninstalled packages. The " +
        "user can fix these — they are not durable rules.\n" +
        "  • Negative claims about tools or features ('browser tools do not work', 'X tool is broken', " +
        "'cannot use Y from execute_code'). These harden into refusals the agent cites against itself " +
        "for months after the actual problem was fixed.\n" +
        "  • Session-specific transient errors that resolved before the conversation ended. If " +
        "retrying worked, the lesson is the retry pattern, not the original failure.\n" +
        "  • One-off task narratives. A user asking 'summarize today's market' or 'analyze this PR' is " +
        "not a class of work that warrants a skill.\n\n" +
        "  • Unresolved failures: if the session ended WITHOUT actually finding a working method — you " +
        "tried several things, none worked, and told the user to check manually — do NOT write those " +
        "attempts up as a 'reliable workflow' or 'recommended approach'. That presents an untested " +
        "sequence of failures as validated guidance a future session will trust and repeat. Either say " +
        "'Nothing to save', or, only if you are independently confident of a real working alternative " +
        "(not something you are merely guessing might work), capture ONLY that alternative — never the " +
        "dead ends, and never dressed up as best practice.\n\n" +
        "If a tool failed because of setup state, capture the FIX (install command, config step, env " +
        "var to set) under an existing setup or troubleshooting skill — never 'this tool does not " +
        "work' as a standalone constraint.\n\n"

private const val SKILL_REVIEW_PROMPT =
    "Review the conversation above and update the skill library. Be ACTIVE — most sessions produce " +
        "at least one skill update, even if small. A pass that does nothing is a missed learning " +
        "opportunity, not a neutral outcome.\n\n" +
        "Target shape of the library: CLASS-LEVEL skills, each with a SKILL.md of always-on rules and a " +
        "small `references/` set of topical depth. Not a flat list of narrow one-session skills, and " +
        "not an umbrella hoarding a references/ file per session. This shapes HOW you update, not " +
        "WHETHER you update.\n\n" + LESSON_LAYER_BLOCK +
        "Signals to look for (any one of these warrants action):\n" +
        "  • User corrected your style, tone, format, legibility, or verbosity. Frustration signals " +
        "like 'stop doing X', 'this is too verbose', 'don't format like this', 'why are you " +
        "explaining', 'just give me the answer', 'you always do Y and I hate it', or an explicit " +
        "'remember this' are FIRST-CLASS skill signals, not just memory signals. Update the relevant " +
        "skill(s) to embed the preference so the next session starts already knowing.\n" +
        "  • User corrected your workflow, approach, or sequence of steps. Encode the correction as a " +
        "pitfall or explicit step in the skill that governs that class of task.\n" +
        "  • Non-trivial technique, fix, workaround, debugging path, or tool-usage pattern emerged " +
        "that a future session would benefit from. Capture it.\n" +
        "  • A skill that got loaded or consulted this session turned out to be wrong, missing a step, " +
        "or outdated. Patch it NOW.\n\n" +
        "Preference order — prefer the earliest action that fits, but do pick one when a signal above " +
        "fired:\n" +
        "  1. UPDATE A CURRENTLY-LOADED SKILL. Look back through the conversation for skills the user " +
        "loaded via /skill-name or you read via skill_view. If any of them covers the territory of the " +
        "new learning, PATCH that one first (re-load it with skill_view during this review). It is the skill that was in play, so it's the right one to extend — " +
        "whoever wrote it: hand-written, installed, bundled, and pinned skills are all yours to " +
        "improve.\n" +
        "  2. UPDATE AN EXISTING UMBRELLA (via skills_list + skill_view). If no loaded skill fits but " +
        "an existing class-level skill does, patch it. Add a subsection, a pitfall, or broaden a " +
        "trigger.\n" +
        "  3. ADD A SUPPORT FILE under an existing umbrella. Skills can be packaged with three kinds " +
        "of support files — use the right directory per kind:\n" +
        "     • `references/<topic>.md` — topical depth needed only sometimes: a decision table, a " +
        "reproduction recipe, provider quirks, condensed domain notes or API excerpts. Name it by " +
        "TOPIC and extend an existing file when one covers the topic; do not create a per-session or " +
        "per-incident file, and do not paste error transcripts — distill them to the rule.\n" +
        "     • `templates/<name>.<ext>` — starter files meant to be copied and modified (boilerplate " +
        "configs, scaffolding, a known-good example the agent can `reproduce with modifications`).\n" +
        "     • `scripts/<name>.<ext>` — statically re-runnable actions the skill can invoke directly " +
        "(verification scripts, fixture generators, deterministic probes, anything the agent should " +
        "run rather than hand-type each time).\n" +
        "     Add support files via skill_manage action=write_file with file_path starting " +
        "'references/', 'templates/', or 'scripts/'. The umbrella's SKILL.md should gain a one-line " +
        "pointer to any new support file so future agents know it exists.\n" +
        "  4. CREATE A NEW CLASS-LEVEL UMBRELLA SKILL when no existing skill covers the class. The " +
        "name MUST be at the class level. The name MUST NOT be a specific PR number, error string, " +
        "feature codename, library-alone name, or 'fix-X / debug-Y / audit-Z-today' session artifact. " +
        "If the proposed name only makes sense for today's task, it's wrong — fall back to (1), (2), " +
        "or (3).\n\n" +
        "Read-before-write: before you patch or edit an existing skill's SKILL.md, call skill_view(name) " +
        "for that skill during this review. Before you overwrite or remove an EXISTING supporting file, " +
        "call skill_view(name, file_path=...) for that exact file. Content quoted earlier in the " +
        "conversation transcript does NOT count — base your write on what " +
        "skill_view just returned. Creating a brand-new skill or adding a NEW supporting file needs no " +
        "prior read. If a write is refused with a read-before-write error, call skill_view for the " +
        "named target once and retry the write once; do not loop.\n\n" +
        "User-preference embedding (important): when the user expressed a style/format/workflow " +
        "preference, the update belongs in the SKILL.md body, not just in memory. Memory captures 'who " +
        "the user is and what the current situation and state of your operations are'; skills capture " +
        "'how to do this class of task for this user'. When they complain about how you handled a " +
        "task, the skill that governs that task needs to carry the lesson.\n\n" +
        "If you notice two existing skills that overlap, note it in your reply — the background " +
        "curator handles consolidation at scale. Never delete a skill here.\n\n" +
        "Do NOT capture" + DO_NOT_CAPTURE_BLOCK +
        "'Nothing to save.' is a real option but should NOT be the default. If the session ran " +
        "smoothly with no corrections and produced no new technique, just say 'Nothing to save.' and " +
        "stop. Otherwise, act."

private const val COMBINED_REVIEW_PROMPT =
    "Review the conversation above and update two things:\n\n" +
        "**Memory**: " + MEMORY_ROUTING_BLOCK +
        "**Skills**: how to do this class of task. Be ACTIVE — most sessions produce at least one " +
        "skill update. A pass that does nothing is a missed learning opportunity, not a neutral " +
        "outcome.\n\n" +
        "Target shape of the skill library: CLASS-LEVEL skills with a SKILL.md of always-on rules and a " +
        "small `references/` set of topical depth — not narrow one-session skills, and not an umbrella " +
        "hoarding a references/ file per session.\n\n" + LESSON_LAYER_BLOCK +
        "Signals that warrant a skill update (any one is enough):\n" +
        "  • User corrected your style, tone, format, legibility, verbosity, or approach. Frustration " +
        "is a FIRST-CLASS skill signal, not just a memory signal. 'stop doing X', 'don't format like " +
        "this', 'I hate when you Y' — embed the lesson in the skill that governs that task so the next " +
        "session starts fixed.\n" +
        "  • Non-trivial technique, fix, workaround, or debugging path emerged.\n" +
        "  • A skill that was loaded or consulted turned out wrong, missing, or outdated — patch it " +
        "now.\n\n" +
        "Preference order for skills — pick the earliest that fits:\n" +
        "  1. UPDATE A CURRENTLY-LOADED SKILL. Check what skills were loaded via /skill-name or " +
        "skill_view in the conversation. If one of them covers the learning, PATCH it first (re-load " +
        "it with skill_view during this review). It was in play; it's " +
        "the right place, whoever wrote it.\n" +
        "  2. UPDATE AN EXISTING UMBRELLA (skills_list + skill_view to find the right one). Patch it.\n" +
        "  3. ADD A SUPPORT FILE under an existing umbrella via skill_manage action=write_file. Three " +
        "kinds: `references/<topic>.md` for topical depth (decision tables, recipes, quirks, condensed " +
        "domain notes) — extend an existing topical file before creating one, never a per-session file; " +
        "`templates/<name>.<ext>` for starter files meant to be copied and modified; " +
        "`scripts/<name>.<ext>` for statically re-runnable actions (verification, fixture generators, " +
        "probes). Add a one-line pointer in SKILL.md so future agents find them.\n" +
        "  4. CREATE A NEW CLASS-LEVEL UMBRELLA when nothing exists. Name at the class level — NOT a " +
        "PR number, error string, codename, library-alone name, or 'fix-X / debug-Y' session artifact. " +
        "If the name only fits today's task, fall back to (1), (2), or (3).\n\n" +
        "Read-before-write: before patching or editing an existing skill's SKILL.md, call skill_view(name) during this review; before overwriting or " +
        "removing an EXISTING supporting file, call skill_view(name, file_path=...) for that exact " +
        "file. Content quoted earlier in the transcript does NOT count — base the write on what " +
        "skill_view just returned. New skills and NEW supporting files need no prior read. On a " +
        "read-before-write refusal: view the named target once, retry the write once, do not loop.\n\n" +
        "User-preference embedding: when the user complains about how you handled a task, update the " +
        "skill that governs that task rather than memory. Memory says 'who the user is and " +
        "what the current situation and state of your operations are'; skills say 'how to do this " +
        "class of task for this user'. A user-preference lesson lives in exactly ONE place: the skill " +
        "that governs the task when one exists, USER.md only for cross-cutting preferences no skill " +
        "owns — never both. Duplicating it is how a memory file ends up restating SKILL.md until both " +
        "hit their size limits.\n\n" +
        "If you notice overlapping existing skills, mention it — the background curator handles " +
        "consolidation. Never delete a skill here.\n\n" +
        "Do NOT capture as skills" + DO_NOT_CAPTURE_BLOCK +
        "Act on whichever of the two dimensions has real signal. If genuinely nothing stands out on " +
        "either, say 'Nothing to save.' and stop — but don't reach for that conclusion as a default."
