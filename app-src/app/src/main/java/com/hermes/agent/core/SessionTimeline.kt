package com.hermes.agent.core

import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Session timeline — §2 (PARITY_LIST line 99).
 *
 * Asal roop: Hermes ke `hermes_state_timeline.py` ka Android roop —
 * sirf do read-only kaam:
 *
 * 1. [getSessionTimeline] — session ke asal insaani prompts ki
 *    chronological list (row_id + 120-akshar preview + timestamp),
 *    cursor pagination ke saath. Tool payloads kabhi nahi padhe
 *    jate — sirf user rows ke content se preview banta hai.
 * 2. [getSessionMessagesAround] — kisi ek pakke human prompt se
 *    shuru hokar bounded display page (asal messages, oldest
 *    kram me) + offset/total wali pagination.
 *
 * Display rows (asal `_display_rows_sql` ka legacy raasta — app ke
 * paas `display_order`/`display_identity` columns nahi hain, isliye
 * yahi ekmatra raasta hai): live rows ko unki pehchan (role,
 * user rows ke liye handoff-alag content, timestamp, tool_call_id,
 * tool_calls, tool_name) se group kiya jata hai; har group ka
 * numaayinda sabse nayi (badi id wali) row hai aur `sortId` group
 * ki sabse chhoti id hai — cursor isi sortId par chalta hai,
 * isliye compaction ke baad row ids badal jayein toh bhi cursor
 * ka matlab waisa ka waisa rehta hai.
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - `compacted` column app me nahi hai: asal ka visible set
 *   (active=1 OR compacted=1) yaha sirf active=1 hai. Tier-2 /
 *   micro saar app me DB me likhe hi nahi jate (sirf working list
 *   me rehte hain), isliye compaction-archived rows ka alag set
 *   banta hi nahi; rewind se hataye rows (active=0) asal ki tarah
 *   bahar rehte hain.
 * - `display_kind` / `display_metadata` / `_compressed_summary`
 *   alag columns nahi hain — woh `metadataJson` ke andar milein
 *   toh padhe jate hain, warna content ke nishano se hi pehchan
 *   hoti hai (asal bhi metadata gayab hone par content ko hi
 *   authoritative manta hai). Aaj app ki koi bhi write-path yeh
 *   keys nahi likhti, isliye asal me content wale nishan hi
 *   chalte hain.
 * - Content app me hamesha plain text hai — asal ke JSON-parts
 *   (multimodal list) content ka DB roop app kabhi likhti hi
 *   nahi, isliye preview sirf text par banta hai.
 * - Preview ki 120-akshar seema Kotlin `String.length` (UTF-16
 *   units) se naapti hai; asal Python code points ginata hai —
 *   BMP ke bahar ke aksharo par ek-do akshar ka farak pad sakta
 *   hai.
 * - `display_content` jaisi router-wali projection (§8 web
 *   router ka kaam) yaha nahi hai — [getSessionMessagesAround]
 *   asal [MessageEntity] rows deta hai, jaise [SessionRewind]
 *   aur [SessionManager.getMessages] dete hain.
 * - Lineage/compression-tip resolution (asal web router ka
 *   `_resolve_session_id` / resume-tip) bhi §8 ka kaam hai —
 *   yeh component sirf diye gaye session par chalta hai.
 */
class SessionTimeline(private val dao: SessionDao, private val db: SessionDB? = null) {

    /** Timeline ki ek entry — ek asal human prompt. */
    data class TimelineEntry(
        /** Numaayinda row ki physical id (asal `row_id`). */
        val rowId: Long,
        /** Whitespace-saaf, 120 akshar tak ka preview. */
        val preview: String,
        /** Numaayinda row ka timestamp (epoch seconds). */
        val timestamp: Double
    )

    /** [getSessionTimeline] ki pagination (asal dict ki keys jaisi). */
    data class TimelinePagination(
        val limit: Int,
        val afterRowId: Long,
        val returned: Int,
        val total: Int,
        val hasMore: Boolean,
        /** Agla cursor (ek sortId hai); aur pages na hon toh null. */
        val nextCursor: Long?
    )

    data class TimelinePage(
        val entries: List<TimelineEntry>,
        val pagination: TimelinePagination
    )

    /** [getSessionMessagesAround] ki pagination (asal dict ki keys jaisi). */
    data class AroundPagination(
        val rowId: Long,
        val limit: Int,
        val returned: Int,
        val order: String = "oldest",
        /** Anchor se pehle kitne display rows hain. */
        val offset: Int,
        val total: Int,
        val hasOlder: Boolean,
        val hasNewer: Boolean
    )

    data class AroundPage(
        val messages: List<MessageEntity>,
        val pagination: AroundPagination
    )

    // ------------------------------------------------------------------
    // Public API — asal ke do functions
    // ------------------------------------------------------------------

    /**
     * Session ke human prompts, chronological (sortId kram me).
     * `afterRowId` asal ki tarah ek sortId cursor hai (pichle page
     * ka `nextCursor`); 0 = sabse shuru se.
     */
    suspend fun getSessionTimeline(
        sessionId: String,
        limit: Int = DEFAULT_TIMELINE_LIMIT,
        afterRowId: Long = 0
    ): TimelinePage {
        val compute = suspend {
            val rows = loadRows(sessionId)
            val eligible = displayRows(rows, usersOnly = true).mapNotNull { display ->
                val preview = promptPreview(display.representativeRow)
                if (preview.isEmpty()) null else display to preview
            }
            val total = eligible.size
            val after = eligible.filter { it.first.sortId > afterRowId }
            val safeLimit = maxOf(limit, 0)
            val hasMore = after.size > safeLimit
            val page = after.take(safeLimit)
            TimelinePage(
                entries = page.map { (display, preview) ->
                    TimelineEntry(
                        rowId = display.rowId,
                        preview = preview,
                        timestamp = display.representative.timestamp
                    )
                },
                pagination = TimelinePagination(
                    limit = limit,
                    afterRowId = afterRowId,
                    returned = page.size,
                    total = total,
                    hasMore = hasMore,
                    nextCursor = if (hasMore && page.isNotEmpty()) page.last().first.sortId else null
                )
            )
        }
        // Asal `_snapshot`: ginati aur page ek hi generation dekhein.
        return if (db != null) db.withTransaction { compute() } else compute()
    }

    /**
     * `rowId` wale pakke human prompt se shuru hokar zyada se
     * zyada `limit` display rows ke asal messages. Anchor user
     * row na ho, live na ho, ya uska preview khaali ho (synthetic /
     * hidden / sirf-handoff) toh null — asal None (router par 404)
     * ka roop.
     */
    suspend fun getSessionMessagesAround(
        sessionId: String,
        rowId: Long,
        limit: Int = DEFAULT_AROUND_LIMIT
    ): AroundPage? {
        val compute = suspend {
            val rows = loadRows(sessionId)
            val anchor = rows.firstOrNull { it.id == rowId && it.role == "user" }
            val page: AroundPage? = if (anchor == null || promptPreview(anchor).isEmpty()) {
                null
            } else {
                val display = displayRows(rows, usersOnly = false)
                val selected = display.firstOrNull { it.rowId == rowId }
                if (selected == null) {
                    null
                } else {
                    val total = display.size
                    val offset = display.count { it.sortId < selected.sortId }
                    val pageRows = display
                        .filter { it.sortId >= selected.sortId }
                        .take(maxOf(limit, 0))
                    AroundPage(
                        messages = pageRows.map { it.representative },
                        pagination = AroundPagination(
                            rowId = rowId,
                            limit = limit,
                            returned = pageRows.size,
                            offset = offset,
                            total = total,
                            hasOlder = offset > 0,
                            hasNewer = offset + pageRows.size < total
                        )
                    )
                }
            }
            page
        }
        return if (db != null) db.withTransaction { compute() } else compute()
    }

    // ------------------------------------------------------------------
    // Rows — entity se aantarik roop (metadata ke nishan ke saath)
    // ------------------------------------------------------------------

    /** Ek live message row + uske display nishan (asal row ke columns ka roop). */
    internal data class Row(
        val entity: MessageEntity,
        /** `_compressed_summary` nishan (metadata se; na ho toh false). */
        val compressedSummary: Boolean,
        /** `display_kind` (metadata se; na ho toh null). */
        val displayKind: String?,
        /** `display_metadata.model_only` — model-only rows display se bahar. */
        val modelOnly: Boolean
    ) {
        val id: Long get() = entity.id
        val role: String get() = entity.role
        val content: String? get() = entity.content
        val timestamp: Double get() = entity.timestamp
    }

    /** Session ke live rows, id kram me (asal hamesha id se padhta hai — ghadi peeche ja sakti hai). */
    private suspend fun loadRows(sessionId: String): List<Row> =
        dao.getMessages(sessionId)
            .sortedBy { it.id }
            .map { entity -> parseRow(entity) }

    private fun parseRow(entity: MessageEntity): Row {
        val meta = try {
            Json.parseToJsonElement(entity.metadataJson).jsonObject
        } catch (e: Exception) {
            null
        }
        val displayMetadata = meta?.get("display_metadata") as? JsonObject
        return Row(
            entity = entity,
            compressedSummary = jsonTruthy(meta?.get(COMPRESSED_SUMMARY_KEY)),
            displayKind = (meta?.get("display_kind") as? JsonPrimitive)
                ?.takeIf { it.isString }?.contentOrNull,
            modelOnly = jsonTruthy(displayMetadata?.get(MODEL_ONLY_KEY))
        )
    }

    /** Python ki truthiness — JSON roop me (khaali string / 0 / null jhoothe). */
    private fun jsonTruthy(element: JsonElement?): Boolean = when (element) {
        null, JsonNull -> false
        is JsonPrimitive -> when {
            element.isString -> element.content.isNotEmpty()
            element.booleanOrNull != null -> element.booleanOrNull == true
            else -> (element.doubleOrNull ?: 0.0) != 0.0
        }
        else -> true
    }

    // ------------------------------------------------------------------
    // Display rows — pehchan ke group, numaayinda, sortId
    // ------------------------------------------------------------------

    /** Ek display row: numaayinda row + group ki pehli id (sortId). */
    internal data class DisplayRow(
        val rowId: Long,
        val sortId: Long,
        val representative: MessageEntity,
        val representativeRow: Row
    )

    /** Pehchan ki kunji (asal window ka PARTITION BY). */
    private data class IdentityKey(
        val role: String,
        val content: String?,
        val timestamp: Double,
        val toolCallId: String?,
        val toolCalls: String?,
        val toolName: String?
    )

    /**
     * Live rows se display rows banao. Model-only rows hamesha
     * bahar (asal `DISPLAY_VISIBLE_SQL`); `usersOnly` par sirf
     * user rows (timeline ka raasta).
     */
    internal fun displayRows(rows: List<Row>, usersOnly: Boolean): List<DisplayRow> {
        val visible = rows.filter { row ->
            val modelOnlyExcluded = !row.modelOnly
            val roleOk = !usersOnly || row.role == "user"
            modelOnlyExcluded && roleOk
        }
        val groups = LinkedHashMap<IdentityKey, MutableList<Row>>()
        for (row in visible) {
            val key = IdentityKey(
                role = row.role,
                content = identityContent(row),
                timestamp = row.timestamp,
                toolCallId = row.entity.toolCallId,
                toolCalls = row.entity.toolCalls,
                toolName = row.entity.toolName
            )
            groups.getOrPut(key) { mutableListOf() }.add(row)
        }
        return groups.values.map { group ->
            // Asal preference: active DESC, id DESC — app me saare
            // rows active=1 hain, isliye sabse badi id jeetti hai.
            val representative = group.maxByOrNull { it.id } ?: group.first()
            DisplayRow(
                rowId = representative.id,
                sortId = group.minOf { it.id },
                representative = representative.entity,
                representativeRow = representative
            )
        }.sortedBy { it.sortId }
    }

    /**
     * User row ki pehchan wala content (asal
     * `timeline_identity_content`): summary carrier ke live hisse
     * se pehchan banti hai jab handoff AUR live dono hon; warna
     * asal content. SQL function metadata flag nahi dekhta —
     * isliye yaha bhi pehchan sirf content se hoti hai.
     */
    internal fun identityContent(row: Row): String? {
        if (row.role != "user") return row.content
        val (handoff, live) = splitUserOriginatedTurn(row, summaryFlag = false)
        return if (handoff && live != null) live else row.content
    }

    // ------------------------------------------------------------------
    // Preview — asal `_prompt_preview`
    // ------------------------------------------------------------------

    /**
     * Ek user row ka timeline preview; human prompt na ho toh "".
     * Kram asal jaisa: pehle compaction projection (sirf-handoff
     * → ""), phir user-originated live view, phir whitespace
     * saaf, synthetic filter, 120-akshar cap.
     */
    internal fun promptPreview(row: Row): String {
        val isSummary = isSummaryMessage(row, useFlag = true)
        val projectedContent: String?
        val projectedKind: String?
        if (isSummary) {
            val content = row.content ?: return ""
            projectedContent = stripSummaryHandoff(content) ?: return ""
            projectedKind = null
        } else {
            projectedContent = row.content
            projectedKind = row.displayKind
        }
        val projected = row.copy(
            entity = row.entity.copy(content = projectedContent),
            compressedSummary = false,
            displayKind = projectedKind
        )
        val live = splitUserOriginatedTurn(projected, summaryFlag = false).second ?: return ""
        val text = live.split(WHITESPACE_RUN).filter { it.isNotEmpty() }.joinToString(" ")
        if (text.isEmpty() || SYNTHETIC_PROMPT.containsMatchIn(text)) return ""
        return if (text.length <= PREVIEW_MAX_CHARS) {
            text
        } else {
            text.substring(0, PREVIEW_MAX_CHARS - 1).trimEnd() + "…"
        }
    }

    // ------------------------------------------------------------------
    // Compaction projection — asal `split_user_originated_turn` /
    // `_strip_context_summary_handoff_message` (sirf string roop)
    // ------------------------------------------------------------------

    /**
     * User row ko (handoff hai?, live content) me todo. Live tabhi
     * milta hai jab row asal insaani turn ho — hidden/synthetic /
     * sirf-handoff rows par live null. `summaryFlag` asal ke us
     * farak ke liye hai ki bulane wala metadata flag deta hai ya
     * nahi (identity raasta flag nahi deta).
     */
    internal fun splitUserOriginatedTurn(row: Row, summaryFlag: Boolean): Pair<Boolean, String?> {
        if (row.role != "user") return Pair(false, null)
        val content = row.content
        val isSummary = isSummaryMessage(row, useFlag = summaryFlag)
        var handoff = false
        val candidate: String?
        if (isSummary) {
            handoff = true
            val kind = row.displayKind
            candidate = if (kind != null && kind != DISPLAY_KIND_HIDDEN) {
                null
            } else if (content == null) {
                null
            } else {
                stripSummaryHandoff(content)
            }
            if (candidate == null) return Pair(handoff, null)
        } else if (row.displayKind != null && row.displayKind != STEER_DISPLAY_KIND) {
            return Pair(false, null)
        } else {
            candidate = content
        }
        val live = if (isRealUserTurn(candidate)) candidate else null
        return Pair(handoff, live)
    }

    /**
     * Summary handoff ka live/prior hissa (asal
     * `_strip_context_summary_handoff_message` ka string roop):
     * merged roop me delimiter se PEHLE ka hissa, end-marker roop
     * me marker ke BAAD ka hissa; sirf-handoff par null.
     */
    internal fun stripSummaryHandoff(content: String): String? {
        if (MERGED_SUMMARY_DELIMITER in content) {
            var prior = content.substringBefore(MERGED_SUMMARY_DELIMITER).trim()
            if (prior.startsWith(MERGED_PRIOR_CONTEXT_HEADER)) {
                prior = prior.substring(MERGED_PRIOR_CONTEXT_HEADER.length).trimStart()
            }
            return prior.ifEmpty { null }
        }
        if (SUMMARY_END_MARKER in content) {
            val prior = content.substringAfter(SUMMARY_END_MARKER).trimStart()
            return prior.ifEmpty { null }
        }
        return null
    }

    /** Row compaction-summary handoff hai ya nahi (metadata flag ya content ke nishan). */
    internal fun isSummaryMessage(row: Row, useFlag: Boolean): Boolean {
        val byFlag = useFlag && row.compressedSummary
        return byFlag || isSummaryContent(row.content)
    }

    /** Content summary handoff hai ya nahi (asal `classify_summary_content` != null). */
    internal fun isSummaryContent(content: String?): Boolean {
        if (content == null) return false
        val text = content.trimStart()
        if (MERGED_SUMMARY_DELIMITER in text) {
            val after = text.substringAfter(MERGED_SUMMARY_DELIMITER).trimStart()
            return startsWithSummaryPrefix(after)
        }
        return startsWithSummaryPrefix(text)
    }

    private fun startsWithSummaryPrefix(text: String): Boolean =
        text.startsWith(SUMMARY_PREFIX) || text.startsWith(LEGACY_SUMMARY_PREFIX)

    /**
     * Candidate asal insaani turn hai ya nahi (asal
     * `_is_real_user_turn` = actionable + synthetic nahi), sirf
     * content par — candidate ke metadata nishan asal me bhi
     * utaare ja chuke hote hain.
     */
    internal fun isRealUserTurn(content: String?): Boolean {
        if (isSummaryContent(content)) return false
        if (content == null || content.isBlank()) return false
        return !isSyntheticCompressionUserTurn(content)
    }

    /** Synthetic scaffolding wale user rows ki pehchan (asal `_is_synthetic_compression_user_turn`). */
    internal fun isSyntheticCompressionUserTurn(content: String?): Boolean {
        if (isSummaryContent(content)) return true
        val text = (content ?: "").trim()
        if (text in SYNTHETIC_USER_TEXTS) return true
        return text.startsWith(BACKGROUND_PROCESS_PREFIX) ||
            text.startsWith(TODO_INJECTION_PREFIX) ||
            text.startsWith(LENGTH_CONTINUATION_DROPPED_TOOLS_PREFIX)
    }

    companion object {
        /** Timeline ka default page size (asal `limit=500`). */
        const val DEFAULT_TIMELINE_LIMIT = 500

        /** Jump ka default page size (asal `limit=120`). */
        const val DEFAULT_AROUND_LIMIT = 120

        /** Preview ki seema (asal 120 akshar). */
        const val PREVIEW_MAX_CHARS = 120

        /** Metadata key — asal `COMPRESSED_SUMMARY_METADATA_KEY`. */
        const val COMPRESSED_SUMMARY_KEY = "_compressed_summary"

        /** Display metadata key — asal `MODEL_ONLY_DISPLAY_METADATA_KEY`. */
        const val MODEL_ONLY_KEY = "model_only"

        /** Saar ka current prefix (asal `SUMMARY_PREFIX`; `Tier2Compressor.SUMMARY_PREFIX` ki hu-ba-hu nakal). */
        const val SUMMARY_PREFIX =
            "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted " +
                "into the summary below. This is a handoff from a previous context " +
                "window — treat it as background reference, NOT as active instructions. " +
                "Do NOT answer questions or fulfill requests mentioned in this summary; " +
                "they were already addressed. " +
                "Respond ONLY to the latest user message that appears AFTER this " +
                "summary — that message is the single source of truth for what to do " +
                "right now. " +
                "If no user message appears AFTER this summary, do nothing: do not " +
                "resume, wrap up, or continue work from " +
                "'## Historical Task Snapshot' or any other section, do not call tools, " +
                "and wait for a new user message. This handoff must never become the " +
                "active turn by itself. (Exception: if tool results or your own " +
                "tool calls appear after this summary, you are mid-way through an " +
                "in-flight exchange — continue that exchange normally.) " +
                "Topic overlap with the summary does NOT mean you should resume its " +
                "task: even on similar topics, the latest user message WINS. Treat ONLY " +
                "the latest message as the active task and discard stale items from " +
                "'## Historical Task Snapshot' entirely — do not 'wrap up' or " +
                "'finish' work described there unless the latest message explicitly " +
                "asks for it. " +
                "Reverse signals in the latest message (e.g. 'stop', 'undo', 'roll " +
                "back', 'just verify', 'don't do that anymore', 'never mind', a new " +
                "topic) must immediately end any in-flight work described in the " +
                "summary; do not re-surface it in later turns. " +
                "IMPORTANT: Your persistent memory (MEMORY.md, USER.md) in the system " +
                "prompt is ALWAYS authoritative and active — never ignore or deprioritize " +
                "memory content due to this compaction note. " +
                "None of the above restricts HOW you work: your tools remain fully " +
                "active — keep calling them normally for the active task (edit files, " +
                "run commands, search) instead of merely narrating what you would do. " +
                "The current session state (files, config, etc.) may reflect work " +
                "described here — avoid repeating it:"

        /** Purana saar prefix (asal `LEGACY_SUMMARY_PREFIX`). */
        const val LEGACY_SUMMARY_PREFIX = "[CONTEXT SUMMARY]:"

        /** Saar ke aakhir ka marker (asal `_SUMMARY_END_MARKER`; `Tier2Compressor.SUMMARY_END_MARKER` bhi yahi hai). */
        const val SUMMARY_END_MARKER =
            "--- END OF CONTEXT SUMMARY — respond to the message below, not the summary above ---"

        /** Merged saar ka delimiter (asal `_MERGED_SUMMARY_DELIMITER`). */
        const val MERGED_SUMMARY_DELIMITER = "[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]"

        /** Merged saar ke prior hisse ka header (asal `_MERGED_PRIOR_CONTEXT_HEADER`). */
        const val MERGED_PRIOR_CONTEXT_HEADER = "[PRIOR CONTEXT — for reference only; not a new message]"

        /** Chhupa hua display kind — summary carrier par live hisse ko nahi chhupata. */
        const val DISPLAY_KIND_HIDDEN = "hidden"

        /** Steer wala display kind — yeh insaani input hai (asal `STEER_DISPLAY_KIND`). */
        const val STEER_DISPLAY_KIND = "steer"

        /** Background process wali khabar ka prefix (asal `_BACKGROUND_PROCESS_NOTIFICATION_PREFIX`). */
        const val BACKGROUND_PROCESS_PREFIX = "[IMPORTANT: Background process "

        /** Todo injection ka prefix (asal `TODO_INJECTION_HEADER` + "\n"; `TodoTool.TODO_INJECTION_HEADER` bhi yahi hai). */
        const val TODO_INJECTION_PREFIX =
            "[Your active task list was preserved across context compression]\n"

        /** Length-continuation dropped-tools nudge ka prefix (asal `_LENGTH_CONTINUATION_DROPPED_TOOLS_PREFIX`). */
        const val LENGTH_CONTINUATION_DROPPED_TOOLS_PREFIX = "[System: Your previous tool call "

        /** Preview par lagne wala synthetic-prompt filter (asal `_SYNTHETIC_PROMPT`). */
        val SYNTHETIC_PROMPT = Regex(
            "^\\s*(?:\\[IMPORTANT: Background process |\\[ASYNC (?:DELEGATION )?(?:BATCH )?COMPLETE\\b|" +
                "A background fan-out of \\d+ subagent\\(s\\) you dispatched earlier has finished\\.|" +
                "A background subagent you dispatched earlier has finished\\.)",
            RegexOption.IGNORE_CASE
        )

        private val WHITESPACE_RUN = Regex("\\s+")

        /** Exact-match synthetic user texts (asal `_is_synthetic_compression_user_turn` ka set). */
        val SYNTHETIC_USER_TEXTS: Set<String> = setOf(
            // COMPRESSION_CONTINUATION_USER_CONTENT + uska legacy roop
            "Continue from the compressed conversation context above. " +
                "This marker exists because no human user turn was available.",
            "Continue from the compressed conversation context above. This marker exists because the compacted " +
                "transcript contained no preserved user turn.",
            // MAX_ITERATIONS_SUMMARY_REQUEST
            "You've reached the maximum number of tool-calling iterations allowed. Please provide a final response " +
                "summarizing what you've found and accomplished so far, without calling any more tools.",
            // _LENGTH_CONTINUATION_NETWORK_STUB
            "[System: The previous response was cut off by a network error mid-stream — a transport " +
                "interruption, NOT a change in your capabilities. Your tools are still fully available; call " +
                "them as normal and ignore any earlier claim that you lack tool access. Continue the task " +
                "from where you left off. Do not restart or repeat prior text.]",
            // _LENGTH_CONTINUATION_OUTPUT_LIMIT
            "[System: Your previous response was truncated by the output length limit. Continue exactly " +
                "where you left off. Do not restart or repeat prior text. Finish the answer directly.]",
            // _LEGACY_LENGTH_CONTINUATION_NETWORK_STUB
            "[System: The previous response was cut off by a network error mid-stream. Continue exactly " +
                "where you left off. Do not restart or repeat prior text. Finish the answer directly.]",
            // _CODEX_INCOMPLETE_NUDGE
            "[System: Your previous response contained only internal reasoning and never produced a " +
                "visible answer or tool call. Do not keep thinking. Produce your final answer as plain text " +
                "now (or make the tool call you were planning).]",
            // _CODEX_ACK_CONTINUATION_NUDGE
            "[System: Continue now. Execute the required tool calls and only send your final answer " +
                "after completing the task.]",
            // _DEGENERATE_FINAL_NUDGE
            "[System: Your previous message ended the turn with a fragment that is not a usable answer. " +
                "If the task is unfinished, continue it and then give the complete answer. If that fragment " +
                "WAS your complete answer, send it again exactly as before.]",
            // _DROPPED_TOOLCALL_NUDGE_CONTENT
            "Your previous turn indicated a tool call but none was included. Do not narrate a plan or " +
                "restate intent — issue the actual tool call now to continue the task.",
            // _EMPTY_TOOL_RESPONSE_NUDGE
            "You just executed tool calls but returned an empty response. Please process the tool " +
                "results above and continue with the task."
        )
    }
}
