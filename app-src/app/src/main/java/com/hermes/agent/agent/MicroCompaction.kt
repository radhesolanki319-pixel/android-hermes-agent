package com.hermes.agent.agent

import com.hermes.agent.core.SessionDao
import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.OpenAiClient
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.text.NumberFormat
import java.util.Locale

/**
 * Micro-compaction — turn ke baad chhote saar + defrag
 * (PARITY_LIST §1; asal `agent/micro_compaction.py` ka
 * `MicroCompactionMixin` + `agent/context_compressor.py` ke woh hisse
 * jinhe woh chhoota hai).
 *
 * Asal kaam: har turn ke baad (finalize) ek poora exchange
 * (assistant + uske tool rows) lekar use rolling summary me milana —
 * ek assistant-role marker ki jagah. User turns kabhi absorb nahi
 * hote (alternation safety, verbatim user text). Saar bada ho jaye
 * toh defrag — rolling summary ko khud dobara summarize karna.
 *
 * **Android roop — asal se farak (jaan-boojh kar, saaf likhe):**
 * 1. **OFF by default** — asal jaisa (`_micro_compact_enabled =
 *    False`): har pass prompt prefix dobara likhta hai aur provider
 *    prompt cache todta hai, isliye default band hai. `setEnabled`
 *    se on hota hai (toggle §4 config system ke saath aayega).
 * 2. **Ek process, koi lease/fence nahi** — asal ka watermark /
 *    `archive_and_compact` / stale-generation wala bahu-process
 *    dhancha yaha nahi hai (app ek hi process hai — wahi wajah jis
 *    se §2 ki lease wali tables bhi 🚫 hain). DB hi archive hai:
 *    absorbed rows DB me waisi ki waisi rehti hain; rolling summary
 *    + cursor session ke `metadataJson` me rehte hain (Tier 2 wala
 *    hi pattern). Isliye `_sync_micro_compact_to_db`,
 *    `_micro_start_watermark` aur `_DB_PERSISTED_MARKER` / flush-scan
 *    wala hissa yaha hai hi nahi.
 * 3. **Marker DB me nahi likha jata** — har turn ke shuru me working
 *    list dobara banti hai (Tier 2 ke baad, `applyMarkerToWorkingList`):
 *    [system] + [Tier 2 saar (user)] + [micro marker (assistant)] +
 *    baaki history. Isliye defrag sirf state badalta hai (marker
 *    agle turn me state se dobara render hota hai) aur marker se
 *    rehydration ki zaroorat nahi (metadata restart ke paar bachta
 *    hai; metadata kho jaye toh Tier 2 raw history se saar dobara
 *    banata hai).
 * 4. **Merge-adjacent-user-turns nahi chahiye** — marker hamesha
 *    assistant-role hota hai aur exchange boundary par lagta hai
 *    (uske baad user message aata hai); usse pehle Tier 2 saar
 *    (user) ya system hota hai — kabhi do user messages aas-paas
 *    nahi aate.
 * 5. **Tail cut saada hai** — asal token-budget walk
 *    (`protect_last_n` = 20 + `tail_token_budget`) ki jagah aakhri
 *    10 messages + tool-group boundary alignment + aakhri user turn
 *    ka anchor (Tier 2 ke TAIL_KEEP jaisa).
 * 6. **Saar wali call wahi session ke chune provider/model se**
 *    hoti hai (asal `auxiliary.compression` model ki jagah — yaha
 *    koi alag aux config nahi, Tier 2 jaisa; koi default nahi).
 * 7. **Token andaza** `NativeCompaction.estimateTokensRough` se
 *    (asal `estimate_tokens_rough` jaisa — oracle 94/94); per-image
 *    cost aur stale-thinking wala hissa nahi (Android DTOs me woh
 *    alag se nahi rehta).
 * 8. **Redaction** `redact_sensitive_text` ka chhota roop hai
 *    (jaane-pehchane token prefix, PEM block, credential-named
 *    assignment, Authorization header, URL userinfo/query) — poora
 *    Python engine yaha nahi hai; saar ke prompt me [REDACTED] ka
 *    niyam waisa ka waisa hai.
 *
 * Fail-open: micro pass ki koi gadbad turn ko kabhi nahi rokti —
 * `HermesAgent` use try/catch me chalata hai.
 */
class MicroCompaction(
    private val sessionDao: SessionDao,
    private val openAiClient: OpenAiClient
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    /** Ek micro pass ka natija (telemetry — content-free, asal `_emit_micro_compaction_telemetry` jaisa). */
    data class MicroPassResult(
        /** Outcome: absorbed | defrag | defrag_failed | summarize_failed | exchange_skipped | skipped:<wajah>. */
        val outcome: String,
        /** Rolling summary ya cursor badla ho toh true. */
        val applied: Boolean,
        /** Saar wali call ke tokens (usage hisaab ke liye; na mile toh 0). */
        val summaryInputTokens: Long = 0,
        val summaryOutputTokens: Long = 0,
        val messagesBefore: Int = 0,
        val messagesAfter: Int? = null,
        val tokensBefore: Int? = null,
        val tokensAfter: Int? = null,
        val exchangeTokens: Int? = null,
        val durationMs: Long = 0,
        val cursor: Int = 0,
        val passesTotal: Int = 0,
        val tokensSavedTotal: Long = 0
    )

    /**
     * Turn ke shuru me chalao — Tier 2 ke BAAD, working list par.
     * Rolling summary ka marker lagata hai (absorbed exchanges ki
     * jagah). Tier 2 ne cursor se aage cover kar liya ho toh micro
     * state reset ho jati hai (saar ab Tier 2 saar me sama gaya —
     * Tier 2 ne wahi exchanges raw text se summarize kiye hain).
     * `historySize` = DB history ki kul messages (cursor ki validity
     * ke liye — history chhoti ho gayi ho toh state reset).
     */
    suspend fun applyMarkerToWorkingList(
        sessionId: String,
        working: List<ChatMessageDto>,
        tier2Covered: Int,
        historySize: Int
    ): List<ChatMessageDto> {
        val state = readState(sessionId)
        val summary = state.rollingSummary
        if (summary.isNullOrBlank()) return working
        if (tier2Covered > state.cursor || state.cursor > historySize) {
            // Tier 2 ne aage cover kar liya, ya history chhoti ho gayi
            // (fork/delete) — purana saar bharose layak nahi.
            writeState(
                sessionId,
                state.copy(
                    rollingSummary = null,
                    cursor = tier2Covered,
                    consecutiveFailures = 0,
                    lastFailureCursor = -1
                )
            )
            return working
        }
        val systemCount = working.takeWhile { it.role == "system" }.size
        val summarySlot =
            if (working.size > systemCount && working[systemCount].role == "user" &&
                isSummaryMessage(working[systemCount])
            ) {
                1
            } else {
                0
            }
        val absorbed = state.cursor - tier2Covered
        if (absorbed <= 0) return working
        val historyStart = systemCount + summarySlot
        val available = (working.size - historyStart).coerceAtLeast(0)
        if (available <= 0) return working
        val drop = minOf(absorbed, available, (historySize - tier2Covered).coerceAtLeast(0))
        if (drop <= 0) return working
        val marker = ChatMessageDto(
            role = "assistant",
            content = renderMicroMarkerContent(summary)
        )
        return working.take(historyStart) + marker + working.drop(historyStart + drop)
    }

    /**
     * Ek micro pass — turn ke aakhir (finalize) me chalao.
     * `history` = DB history (system ke bina). `tier2Covered` = is
     * turn me Tier 2 ne kitne history messages cover kiye (0 bhi ho
     * sakta hai).
     */
    suspend fun maybeMicroCompact(
        sessionId: String,
        history: List<ChatMessageDto>,
        resolved: ResolvedCall,
        tier2Covered: Int
    ): MicroPassResult {
        val startedAt = System.currentTimeMillis()
        fun done(
            outcome: String,
            applied: Boolean,
            state: MicroState,
            summaryIn: Long = 0,
            summaryOut: Long = 0,
            messagesAfter: Int? = null,
            tokensBefore: Int? = null,
            tokensAfter: Int? = null,
            exchangeTokens: Int? = null
        ) = MicroPassResult(
            outcome = outcome,
            applied = applied,
            summaryInputTokens = summaryIn,
            summaryOutputTokens = summaryOut,
            messagesBefore = history.size,
            messagesAfter = messagesAfter,
            tokensBefore = tokensBefore,
            tokensAfter = tokensAfter,
            exchangeTokens = exchangeTokens,
            durationMs = System.currentTimeMillis() - startedAt,
            cursor = state.cursor,
            passesTotal = state.passes,
            tokensSavedTotal = state.tokensSavedTotal
        )

        var state = readState(sessionId)
        if (!state.enabled) {
            return done("skipped:disabled", false, state)
        }

        // Cadence gate — har pass prompt cache todta hai, isliye har
        // N turn me ek baar (asal `_micro_compact_every_n_turns`).
        val everyN = maxOf(1, state.everyNTurns)
        if (everyN > 1) {
            state = state.copy(turnsSincePass = state.turnsSincePass + 1)
            if (state.turnsSincePass < everyN) {
                writeState(sessionId, state)
                return done("skipped:cadence", false, state)
            }
            state = state.copy(turnsSincePass = 0)
        }

        // Tier 2 ne cursor se aage cover kar liya — micro saar ab
        // Tier 2 saar me sama gaya; naye cursor se aage badho.
        if (tier2Covered > state.cursor) {
            state = state.copy(
                rollingSummary = null,
                cursor = tier2Covered,
                consecutiveFailures = 0,
                lastFailureCursor = -1
            )
            writeState(sessionId, state)
        }

        if (history.size < MIN_MESSAGES) {
            return done("skipped:history_chhoti", false, state)
        }
        val headEnd = alignBoundaryForward(history, 0)
        val tailStart = findTailCut(history, headEnd)
        if (headEnd >= tailStart) {
            return done("skipped:window_nahi", false, state)
        }
        val cursor = resolveCursor(headEnd, tailStart, state)
        if (cursor != state.cursor) {
            state = state.copy(cursor = cursor)
            writeState(sessionId, state)
        }
        val exchange = findOneExchange(history, cursor, tailStart)
            ?: return done("skipped:exchange_nahi", false, state)
        val (exchangeStart, exchangeEnd) = exchange

        val tokensBefore = estimateMessagesTokensRough(history)

        // Defrag — rolling summary bada ho gaya ho toh use khud
        // dobara summarize karo (koi splice nahi, cursor nahi hilta).
        if (needsDefrag(state.rollingSummary)) {
            val oldSummary = state.rollingSummary ?: ""
            val fresh = microSummarizeOne(oldSummary, "", resolved)
            if (fresh != null) {
                state = state.copy(
                    rollingSummary = fresh.text,
                    passes = state.passes + 1
                )
                writeState(sessionId, state)
                return done(
                    "defrag", true, state,
                    summaryIn = fresh.inputTokens,
                    summaryOut = fresh.outputTokens,
                    tokensBefore = tokensBefore,
                    tokensAfter = estimateMessagesTokensRough(history)
                )
            }
            return done("defrag_failed", false, state, tokensBefore = tokensBefore)
        }

        val exchangeText = serializeForSummary(history.subList(exchangeStart, exchangeEnd))
        val exchangeTokens = NativeCompaction.estimateTokensRough(exchangeText)
        val summarized = microSummarizeOne(exchangeText, state.rollingSummary, resolved)
        if (summarized == null) {
            val (newState, outcome) = recordFailure(state, exchangeStart, exchangeEnd)
            writeState(sessionId, newState)
            return done(
                outcome, outcome == "exchange_skipped", newState,
                tokensBefore = tokensBefore, exchangeTokens = exchangeTokens
            )
        }

        state = state.copy(
            rollingSummary = summarized.text,
            cursor = exchangeEnd,
            consecutiveFailures = 0,
            lastFailureCursor = -1,
            passes = state.passes + 1
        )
        val spliced = spliceWithMarker(history, exchangeStart, exchangeEnd, summarized.text)
        val tokensAfter = estimateMessagesTokensRough(spliced)
        state = state.copy(
            tokensSavedTotal = state.tokensSavedTotal + (tokensBefore - tokensAfter)
        )
        writeState(sessionId, state)
        return done(
            "absorbed", true, state,
            summaryIn = summarized.inputTokens,
            summaryOut = summarized.outputTokens,
            messagesAfter = spliced.size,
            tokensBefore = tokensBefore,
            tokensAfter = tokensAfter,
            exchangeTokens = exchangeTokens
        )
    }

    /** Micro-compaction on/off — toggle §4 config system ke saath aayega; default band (asal jaisa). */
    suspend fun setEnabled(sessionId: String, enabled: Boolean) {
        val state = readState(sessionId)
        if (state.enabled != enabled) {
            writeState(sessionId, state.copy(enabled = enabled))
        }
    }

    // ------------------------------------------------------------------
    // Saar wali call (asal `_micro_summarize_one`)
    // ------------------------------------------------------------------

    private data class Summarized(val text: String, val inputTokens: Long, val outputTokens: Long)

    private suspend fun microSummarizeOne(
        exchangeText: String,
        existingSummary: String?,
        resolved: ResolvedCall
    ): Summarized? {
        val prompt = buildMicroSummaryPrompt(existingSummary, exchangeText)
        val response = try {
            openAiClient.chatCompletion(
                baseUrl = resolved.baseUrl,
                apiKey = resolved.apiKey,
                request = ChatCompletionRequest(
                    model = resolved.model,
                    messages = prompt,
                    maxTokens = MAX_SUMMARY_TOKENS,
                    temperature = SUMMARY_TEMPERATURE,
                    reasoningEffort = resolved.reasoningEffort,
                    extraBody = resolved.extraBody
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        val choice = response.choices.firstOrNull() ?: return null
        // Length stop = aadha saar — use phenk do, exchange unabsorbed
        // rehta hai taaki agla pass dobara koshish kare.
        if ((choice.finishReason ?: "").lowercase() == "length") return null
        // Explicit provider refusal (message.refusal) prose se pehle.
        val refusalText = choice.message?.refusal
        if (!refusalText.isNullOrBlank()) return null
        var content = choice.message?.content ?: return null
        content = StreamingThinkScrubber.stripThinkBlocks(content).trim()
        if (content.isBlank()) return null
        if (isSummaryRefusal(content)) return null
        val usage = response.usage
        return Summarized(
            text = content,
            inputTokens = (usage?.promptTokens ?: 0).toLong(),
            outputTokens = (usage?.completionTokens ?: 0).toLong()
        )
    }

    // ------------------------------------------------------------------
    // Persisted state (sessions.metadataJson — Tier 2 wala hi pattern)
    // ------------------------------------------------------------------

    /** Micro-compaction ki persisted state (sessions.metadataJson me). */
    data class MicroState(
        val enabled: Boolean = false,
        val rollingSummary: String? = null,
        val cursor: Int = 0,
        val everyNTurns: Int = 1,
        val turnsSincePass: Int = 0,
        val consecutiveFailures: Int = 0,
        val lastFailureCursor: Int = -1,
        val passes: Int = 0,
        val tokensSavedTotal: Long = 0
    )

    private suspend fun readState(sessionId: String): MicroState {
        val raw = try {
            sessionDao.getSession(sessionId)?.metadataJson ?: "{}"
        } catch (e: Exception) {
            "{}"
        }
        return try {
            val obj = json.parseToJsonElement(raw).jsonObject
            MicroState(
                enabled = obj[KEY_ENABLED]?.jsonPrimitive?.booleanOrNull ?: false,
                rollingSummary = obj[KEY_SUMMARY]?.jsonPrimitive?.contentOrNull,
                cursor = obj[KEY_CURSOR]?.jsonPrimitive?.intOrNull ?: 0,
                everyNTurns = obj[KEY_EVERY_N]?.jsonPrimitive?.intOrNull ?: 1,
                turnsSincePass = obj[KEY_TURNS_SINCE]?.jsonPrimitive?.intOrNull ?: 0,
                consecutiveFailures = obj[KEY_FAILURES]?.jsonPrimitive?.intOrNull ?: 0,
                lastFailureCursor = obj[KEY_LAST_FAILURE_CURSOR]?.jsonPrimitive?.intOrNull ?: -1,
                passes = obj[KEY_PASSES]?.jsonPrimitive?.intOrNull ?: 0,
                tokensSavedTotal = obj[KEY_TOKENS_SAVED]?.jsonPrimitive?.longOrNull ?: 0L
            )
        } catch (e: Exception) {
            MicroState()
        }
    }

    private suspend fun writeState(sessionId: String, state: MicroState) {
        try {
            val session = sessionDao.getSession(sessionId) ?: return
            val parsed = try {
                json.parseToJsonElement(session.metadataJson).jsonObject
            } catch (e: Exception) {
                buildJsonObject { }
            }
            val merged = buildJsonObject {
                for ((key, value) in parsed) {
                    if (key !in MICRO_KEYS) put(key, value)
                }
                if (state.enabled) put(KEY_ENABLED, JsonPrimitive(true))
                if (state.rollingSummary != null) put(KEY_SUMMARY, JsonPrimitive(state.rollingSummary))
                if (state.cursor > 0) put(KEY_CURSOR, JsonPrimitive(state.cursor))
                if (state.everyNTurns != 1) put(KEY_EVERY_N, JsonPrimitive(state.everyNTurns))
                if (state.turnsSincePass > 0) put(KEY_TURNS_SINCE, JsonPrimitive(state.turnsSincePass))
                if (state.consecutiveFailures > 0) put(KEY_FAILURES, JsonPrimitive(state.consecutiveFailures))
                if (state.lastFailureCursor >= 0) put(KEY_LAST_FAILURE_CURSOR, JsonPrimitive(state.lastFailureCursor))
                if (state.passes > 0) put(KEY_PASSES, JsonPrimitive(state.passes))
                if (state.tokensSavedTotal != 0L) put(KEY_TOKENS_SAVED, JsonPrimitive(state.tokensSavedTotal))
            }
            sessionDao.updateMetadata(sessionId, json.encodeToString(JsonObject.serializer(), merged))
        } catch (e: Exception) {
            // Metadata na likh paye toh bhi turn chalega — agle turn me
            // pass dobara chalega (fail-open; koi message nahi khota).
        }
    }

    companion object {
        /** Saar wali call par model ko itne tokens tak likhne do (asal: min(1500, max_summary_tokens or 1500)). */
        const val MAX_SUMMARY_TOKENS = 1500

        /** Saar wali call ka temperature (asal 0.1). */
        const val SUMMARY_TEMPERATURE = 0.1

        /** Rolling summary itne andaza tokens se bada ho toh defrag (asal `_micro_compact_defrag_threshold_tokens`). */
        const val DEFRAG_THRESHOLD_TOKENS = 2000

        /** Ek hi cursor par lagatar itni fail ke baad exchange skip (asal `_MICRO_COMPACT_MAX_CONSECUTIVE_FAILURES`). */
        const val MAX_CONSECUTIVE_FAILURES = 3

        /** Pass chalne ke liye history me kam se kam itni messages (asal `n_messages >= 4`). */
        const val MIN_MESSAGES = 4

        /** Tail — aakhri itni messages kabhi absorb nahi hoti (asal token-budget walk ka saada roop). */
        const val TAIL_KEEP = 10

        /** Serialize: ek message ka content itne chars se zyada ho toh beech elide (asal `_CONTENT_MAX`/`_CONTENT_HEAD`/`_CONTENT_TAIL`). */
        const val CONTENT_MAX = 6000
        const val CONTENT_HEAD = 4000
        const val CONTENT_TAIL = 1500

        /** Tool-call args serialize me itne chars tak (asal `_TOOL_ARGS_MAX`/`_TOOL_ARGS_HEAD`). */
        const val TOOL_ARGS_MAX = 1500
        const val TOOL_ARGS_HEAD = 1200

        /** Saar ke andar ka heading (asal `HISTORICAL_TASK_HEADING`). */
        const val HISTORICAL_TASK_HEADING = "## Historical Task Snapshot"

        // -- Metadata keys (sessions.metadataJson) --
        private const val KEY_ENABLED = "micro_enabled"
        private const val KEY_SUMMARY = "micro_summary"
        private const val KEY_CURSOR = "micro_cursor"
        private const val KEY_EVERY_N = "micro_every_n_turns"
        private const val KEY_TURNS_SINCE = "micro_turns_since_pass"
        private const val KEY_FAILURES = "micro_consecutive_failures"
        private const val KEY_LAST_FAILURE_CURSOR = "micro_last_failure_cursor"
        private const val KEY_PASSES = "micro_passes"
        private const val KEY_TOKENS_SAVED = "micro_tokens_saved_total"
        private val MICRO_KEYS = setOf(
            KEY_ENABLED, KEY_SUMMARY, KEY_CURSOR, KEY_EVERY_N, KEY_TURNS_SINCE,
            KEY_FAILURES, KEY_LAST_FAILURE_CURSOR, KEY_PASSES, KEY_TOKENS_SAVED
        )

        // ------------------------------------------------------------------
        // Shuddh (pure) hisse — oracle test inhe asal Python se milata hai
        // ------------------------------------------------------------------

        /** Kya yeh message saar/marker hai (asal `_is_context_summary_message` ka saada roop). */
        fun isSummaryMessage(msg: ChatMessageDto): Boolean {
            val content = msg.content ?: return false
            return content.startsWith(Tier2Compressor.SUMMARY_PREFIX) ||
                content.startsWith("[CONTEXT SUMMARY]:")
        }

        /** Cursor: memory wala valid ho toh wahi, warna headEnd (asal `_resolve_compact_cursor` ka Android roop — marker se rehydration nahi, metadata me saar rehta hai). */
        fun resolveCursor(headEnd: Int, tailStart: Int, state: MicroState): Int {
            if (headEnd < state.cursor && state.cursor < tailStart) return state.cursor
            return headEnd
        }

        /** Ek poora exchange (assistant + tool rows, agle user message tak) — asal `_find_one_exchange`. */
        fun findOneExchange(
            messages: List<ChatMessageDto>,
            start: Int,
            tailStart: Int
        ): Pair<Int, Int>? {
            val limit = minOf(tailStart, messages.size)
            fun isExchangeRow(idx: Int, vararg roles: String): Boolean {
                val msg = messages[idx]
                return msg.role in roles && !isSummaryMessage(msg)
            }
            var idx = start
            while (idx < limit && !isExchangeRow(idx, "assistant")) idx++
            if (idx >= limit) return null
            val exchangeStart = idx
            idx++
            while (idx < limit && isExchangeRow(idx, "assistant", "tool")) idx++
            // Boundary band hona chahiye: beech me ruka turn absorb nahi
            // hota (marker assistant/tool rows ke bagal me na aaye).
            val boundary = if (idx < messages.size) messages[idx] else null
            if (boundary == null || boundary.role == "assistant" || boundary.role == "tool") {
                return null
            }
            return exchangeStart to idx
        }

        /** Tail cut — aakhri TAIL_KEEP messages + group boundary + aakhri user anchor (asal `_find_tail_cut_by_tokens`, allow_split_turn=false ka saada roop). */
        fun findTailCut(messages: List<ChatMessageDto>, headEnd: Int): Int {
            val n = messages.size
            var cut = maxOf(headEnd + 1, n - TAIL_KEEP)
            // Sabse naya message hamesha tail me rehta hai.
            if (n - 1 > headEnd) cut = minOf(cut, n - 1)
            cut = alignBoundaryBackward(messages, cut)
            // Aakhri user turn (active task) hamesha tail me rehta hai.
            val lastUser = (n - 1 downTo headEnd).firstOrNull { messages[it].role == "user" }
            if (lastUser != null && lastUser < cut) {
                cut = alignBoundaryBackward(messages, lastUser)
            }
            return maxOf(cut, headEnd + 1)
        }

        /** Boundary ko aage badhao — orphan tool results ke paar (asal `_align_boundary_forward`). */
        fun alignBoundaryForward(messages: List<ChatMessageDto>, idx: Int): Int {
            var i = idx
            while (i < messages.size && messages[i].role == "tool") i++
            return i
        }

        /** Boundary ko peeche lao — tool group aadha na kate (asal `_align_boundary_backward`). */
        fun alignBoundaryBackward(messages: List<ChatMessageDto>, idx: Int): Int {
            if (idx <= 0 || idx >= messages.size) return idx
            val check = (idx - 1 downTo 0).firstOrNull { messages[it].role != "tool" } ?: -1
            if (check >= 0 && messages[check].role == "assistant" &&
                !messages[check].toolCalls.isNullOrEmpty()
            ) {
                return check
            }
            return idx
        }

        /** Rolling summary bada ho gaya ho toh defrag (asal `_needs_defrag`). */
        fun needsDefrag(rollingSummary: String?): Boolean =
            NativeCompaction.estimateTokensRough(rollingSummary ?: "") >= DEFRAG_THRESHOLD_TOKENS

        /** Fail gino; ek hi cursor par 3 lagatar fail ke baad exchange skip (asal `_record_micro_failure`). */
        fun recordFailure(
            state: MicroState,
            exchangeStart: Int,
            exchangeEnd: Int
        ): Pair<MicroState, String> {
            val sameCursor = exchangeStart == state.lastFailureCursor
            val failures = if (sameCursor) state.consecutiveFailures + 1 else 1
            if (failures < MAX_CONSECUTIVE_FAILURES) {
                return state.copy(
                    consecutiveFailures = failures,
                    lastFailureCursor = exchangeStart
                ) to "summarize_failed"
            }
            return state.copy(
                cursor = exchangeEnd,
                consecutiveFailures = 0,
                lastFailureCursor = -1
            ) to "exchange_skipped"
        }

        /** Marker ka content — saar ko wrapper me (asal `_render_micro_marker_content`). */
        fun renderMicroMarkerContent(summaryText: String): String =
            Tier2Compressor.SUMMARY_PREFIX + "\n\n" + HISTORICAL_TASK_HEADING + "\n" +
                summaryText.trim() + "\n\n" + Tier2Compressor.SUMMARY_END_MARKER

        /** Marker se rolling summary wapas nikalo (asal `_rolling_summary_from_marker`). */
        fun rollingSummaryFromMarker(content: String?): String {
            if (content.isNullOrBlank()) return ""
            val idx = content.lastIndexOf(HISTORICAL_TASK_HEADING)
            val body =
                if (idx != -1) content.substring(idx + HISTORICAL_TASK_HEADING.length) else content
            val end = body.indexOf(Tier2Compressor.SUMMARY_END_MARKER)
            return (if (end != -1) body.substring(0, end) else body).trim()
        }

        /** Exchange ko marker se badlo (asal `_splice_micro_compact_result` ka saada roop — DB history me marker nahi rehta, isliye purana marker drop karne wala hissa nahi). */
        fun spliceWithMarker(
            messages: List<ChatMessageDto>,
            spliceStart: Int,
            spliceEnd: Int,
            summaryText: String
        ): List<ChatMessageDto> {
            if (summaryText.isBlank()) return messages
            val marker = ChatMessageDto(
                role = "assistant",
                content = renderMicroMarkerContent(summaryText)
            )
            return messages.take(spliceStart) + marker + messages.drop(spliceEnd)
        }

        /** Micro-summary ka prompt (asal `_build_micro_summary_prompt` — strings hu-ba-hu). */
        fun buildMicroSummaryPrompt(
            existingSummary: String?,
            exchangeText: String
        ): List<ChatMessageDto> {
            val summaryBlock =
                if (!existingSummary.isNullOrBlank()) existingSummary else "(No previous summary yet.)"
            val userPrompt =
                "You are a summarization agent creating a compact record of an " +
                    "ongoing conversation.  You are given a running summary and the " +
                    "next exchange from the conversation.  Merge the exchange's key " +
                    "decisions, requirements, file paths, and open questions into the " +
                    "summary.  Preserve the summary's structure.  Drop resolved details " +
                    "that are no longer relevant.  Add new decisions, file paths, and " +
                    "open questions.\n\n" +
                    "NEVER include API keys, tokens, passwords, secrets, credentials, " +
                    "or connection strings in the summary — replace any that appear " +
                    "with [REDACTED].\n\n" +
                    "## Current Running Summary\n$summaryBlock\n\n" +
                    "## Next Exchange to Merge\n$exchangeText\n\n" +
                    "Return ONLY the updated summary text, no preamble or explanation. " +
                    "Do not include this instruction block in your output."
            return listOf(
                ChatMessageDto(role = "system", content = "You are a conversation summarization assistant."),
                ChatMessageDto(role = "user", content = userPrompt)
            )
        }

        /** Kya poora jawab refusal hai, saar nahi (asal `_is_summary_refusal`). */
        fun isSummaryRefusal(content: String): Boolean {
            val normalized = content.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            if (SUMMARY_REFUSAL_PREFIX_RE.matchAt(normalized, 0) == null) return false
            // Refusal-only body me template ke "## " headings kabhi nahi hote.
            if (Regex("(?m)^##\\s").containsMatchIn(content)) return false
            val head = normalized.take(400).lowercase()
            return "summar" in head || "checkpoint" in head
        }

        private val SUMMARY_REFUSAL_PREFIX_RE = Regex(
            """^\s*(?:(?:sorry|i(?:['’]m| am)\s+sorry|i\s+apologi[sz]e|as\s+an\s+ai)\s*[,;:]?\s*(?:but\s+)?)?(?:i|we)\s+(?:can(?:\s*not|['’]t)|could\s*not|couldn['’]t|won['’]t|will\s+not|must\s+decline|refuse\s+to|am\s+unable\s+to|am\s+not\s+able\s+to)\b|^\s*(?:i['’]?m|i\s+am)\s+(?:unable|not\s+able)\b""",
            RegexOption.IGNORE_CASE
        )

        /** Messages ka andaza token hisaab (asal `estimate_messages_tokens_rough` ka saada roop — content + tool-call naam/args). */
        fun estimateMessagesTokensRough(messages: List<ChatMessageDto>): Int {
            var total = 0
            for (msg in messages) {
                msg.content?.let { total += NativeCompaction.estimateTokensRough(it) }
                msg.toolCalls?.forEach { call ->
                    total += NativeCompaction.estimateTokensRough(call.function.name)
                    total += NativeCompaction.estimateTokensRough(call.function.arguments)
                }
            }
            return total
        }

        /** Turns ko labeled, redacted text banao (asal `_serialize_for_summary` / `_serialize_records_for_summary`). */
        fun serializeForSummary(turns: List<ChatMessageDto>): String =
            turns.joinToString("\n\n") { serializeRecord(it) }

        private fun serializeRecord(msg: ChatMessageDto): String {
            var content = msg.content ?: ""
            content = redactSecrets(content)
            content = MEDIA_DIRECTIVE_RE.replace(content, "[media attachment]")
            // Assistant ke <think> blocks saar me nahi jate (scratch work).
            if (msg.role == "assistant" && content.isNotEmpty()) {
                content = StreamingThinkScrubber.stripThinkBlocks(content)
            }
            if (content.length > CONTENT_MAX) {
                content = elideMiddle(content, CONTENT_HEAD, CONTENT_TAIL)
            }
            if (msg.role == "tool") {
                return "[TOOL RESULT ${msg.toolCallId ?: ""}]: $content"
            }
            if (msg.role == "assistant" && !msg.toolCalls.isNullOrEmpty()) {
                content += "\n[Tool calls:\n" +
                    msg.toolCalls.joinToString("\n") { renderToolCallForSummary(it) } + "\n]"
            }
            return "[${msg.role.uppercase()}]: $content"
        }

        private fun renderToolCallForSummary(call: com.hermes.agent.providers.ToolCallDto): String {
            var args = redactSecrets(call.function.arguments)
            if (args.length > TOOL_ARGS_MAX) args = args.take(TOOL_ARGS_HEAD) + "..."
            return "  ${call.function.name}($args)"
        }

        /** Beech elide karo (asal `elide_middle` + `_elision_marker`). */
        fun elideMiddle(text: String, head: Int, tail: Int): String {
            if (text.length <= head + tail) return text
            val marker = elisionMarker(omitted = text.length - head - tail, total = text.length)
            return text.take(head) + marker + text.takeLast(tail)
        }

        fun elisionMarker(omitted: Int, total: Int): String {
            val fmt = NumberFormat.getInstance(Locale.US)
            return "⟪HERMES-CONTEXT-COMPRESSION: ${fmt.format(omitted)} of ${fmt.format(total)} " +
                "chars omitted here by Hermes's context compressor.⟫"
        }

        private val MEDIA_DIRECTIVE_RE = Regex("MEDIA:\\S+")

        /**
         * Raaz redact karo — asal `redact_sensitive_text(force=True,
         * redact_url_credentials=True)` ka chhota roop. Poora Python
         * engine yaha nahi hai; yeh patterns saar ki seema par raaz
         * ko rokne ke liye kaafi hain: jaane-pehchane token prefix,
         * PEM block, credential-named assignment, Authorization
         * header, URL userinfo aur credential query params.
         */
        fun redactSecrets(text: String): String {
            var out = text
            // PEM block (poora block ek saath — kata hua tukda raaz chhod sakta hai).
            out = PEM_BLOCK_RE.replace(out, "[REDACTED]")
            // Jaane-pehchane token prefix (sk-, ghp_, sk-ant-, xox*, AIza, hf_, AKIA...).
            out = TOKEN_PREFIX_RE.replace(out, "[REDACTED]")
            // URL userinfo (user:pass@) aur credential query params —
            // assignment se PEHLE, warna `api_key=zzz&ok=1` ka `&ok=1`
            // bhi value me kha jata hai.
            out = URL_USERINFO_RE.replace(out, "$1***:***@")
            out = URL_QUERY_CRED_RE.replace(out, "$1[REDACTED]")
            // Credential-named assignment: key=value / "key": "value" / key: value.
            out = ASSIGNMENT_RE.replace(out, "$1[REDACTED]")
            // Authorization header ka token hissa.
            out = AUTH_HEADER_RE.replace(out, "$1[REDACTED]")
            return out
        }

        private val PEM_BLOCK_RE = Regex(
            "-----BEGIN [A-Z0-9 ]+-----.*?-----END [A-Z0-9 ]+-----",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )
        private val TOKEN_PREFIX_RE = Regex(
            "(?:sk-[A-Za-z0-9_\\-]{8,}|sk-ant-[A-Za-z0-9_\\-]{8,}|ghp_[A-Za-z0-9]{8,}|gho_[A-Za-z0-9]{8,}|github_pat_[A-Za-z0-9_]{8,}|xox[baprs]-[A-Za-z0-9\\-]{8,}|AIza[A-Za-z0-9_\\-]{10,}|hf_[A-Za-z0-9]{8,}|AKIA[A-Z0-9]{16})"
        )
        private val ASSIGNMENT_RE = Regex(
            """(?i)((?:api[_-]?key|secret|password|passwd|token|auth|credential)\s*["']?\s*[:=]\s*["']?)[^\s"'&}]+""",
            RegexOption.IGNORE_CASE
        )
        private val AUTH_HEADER_RE = Regex(
            """(?i)(Authorization:\s*\S+\s+)\S+""",
            RegexOption.IGNORE_CASE
        )
        private val URL_USERINFO_RE = Regex("(://)([^/@:\\s]+):([^/@\\s]+)@")
        private val URL_QUERY_CRED_RE = Regex(
            """(?i)([?&](?:api[_-]?key|token|secret|password)=)[^&\s]*""",
            RegexOption.IGNORE_CASE
        )
    }
}
