package com.hermes.agent.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `clarify` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/clarify_tool.py` (schema + validation + dispatcher;
 * UI platform ke callback me rehta hai) + `tools/clarify_gateway.py`
 * (gateway par pending sawal + intezaar). Android roop teen hisso me:
 *
 * 1. [ClarifyTool] — validation aur natija hu-ba-hu asal jaisa:
 *    ek call me 1–5 sawal; har sawal ya toh 4 choices tak wala
 *    single/multi-select, ya open-ended (choices na do). Pehle choice
 *    par "(Recommended)" nishan (asal `mark_recommended`), jawab se
 *    woh nishan utar kar aata hai (asal `_clean_answer`) — presentation
 *    kabhi `user_response` me nahi ghusti.
 * 2. [ClarifyStore] — intezaar ka dhancha [ApprovalGate] wala:
 *    pending sawal StateFlow me (chat/API padh sakta hai), jawab
 *    CompletableDeferred se. Timeout asal gateway ke default jaisa
 *    3600s (`clarify_gateway.resolve_clarify_timeout`); turn cancel
 *    (InterruptBus/job) par intezaar CancellationException se tut-ta
 *    hai — turn saaf rukta hai.
 * 3. API raaste (`gateway/HermesApiServer.kt`): pending sawal padhna
 *    aur jawab/cancel bhejna — yahi is app ka "callback" hai.
 *
 * ⚠️ WAITING_UI: app ki chat screen par sawal wala dialog abhi nahi
 * bana — chat ke andar ke turn ka jawab abhi API se hi mil sakta
 * hai. Dialog UI bante hi woh isi store ko padhega.
 *
 * Natija asal `_result` jaisa: `{responses: [...], outcome}` —
 * har response me `status` (answered/skipped/unanswered) aur
 * `user_response` (answered par hi, warna null); `outcome` batata
 * hai intezaar kaisa khatm hua (submitted/cancelled/timed_out).
 */
class ClarifyTool(
    private val store: ClarifyStore
) : ToolHandler {

    override val name: String = "clarify"

    override val toolsets: Set<String> = setOf(Toolsets.CLARIFY)

    override val description: String =
        "Ask the user one or more questions when you need a decision, " +
            "clarification, or feedback before proceeding. Pass every question " +
            "in `questions` (1-5 entries) — a single question is a " +
            "one-entry array, and several INDEPENDENT questions belong in ONE " +
            "call (one form beats a chain of clarify calls; if one answer would " +
            "change another question, ask separately). Per question: " +
            "single-select (up to 4 choices — put your recommended " +
            "option FIRST, the UI marks it '(Recommended)' and auto-appends an " +
            "'Other' free-text row), multi-select (multi_select=true), or " +
            "open-ended (omit choices). Options go ONLY in `choices`, never " +
            "enumerated inside the question text (choices render as pickable " +
            "rows; options written into the question are dead prose the user " +
            "can't click). Result: {responses: [...], outcome} in question order. " +
            "Each response has status answered, skipped or unanswered " +
            "(user_response is null unless answered); outcome is submitted, " +
            "cancelled, timed_out or undelivered, with a notice saying why " +
            "when the wait ended without a submit. Prefer deciding " +
            "low-stakes questions yourself; don't use this for dangerous-command " +
            "confirmation (the terminal tool handles that)."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "questions": {
              "type": "array",
              "minItems": 1,
              "maxItems": 5,
              "description": "The question(s). Each: question text (options excluded), optional choices (recommended first; omit for free-text), optional multi_select. Responses come back in question order with the question text echoed.",
              "items": {
                "type": "object",
                "properties": {
                  "question": {"type": "string"},
                  "choices": {
                    "type": "array",
                    "items": {"type": "string"},
                    "maxItems": 4
                  },
                  "multi_select": {"type": "boolean"}
                },
                "required": ["question"]
              }
            },
            "session_id": {
              "type": "string",
              "description": "Session id to scope the pending question to (optional; shown with the pending question so surfaces can match it to the conversation)."
            }
          },
          "required": ["questions"]
        }
    """.trimIndent()

    /** Asal `check_clarify_requirements` — koi bahari shart nahi, hamesha uplabdh. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val (questions, error) = normalizeQuestions(args["questions"])
        if (error != null) return ToolJson.error(error)
        val normalized = questions ?: return ToolJson.error("clarify: questions invalid")
        val sessionId = with(ToolJson) { args.string("session_id") }

        // Intezaar suspend hai — natija JSON banane se PEHLE (buildJsonObject
        // ke lambda me suspend call nahi chalti).
        val reply = store.ask(sessionId, normalized)

        // Jawab saaf karna shudh hisaab hai (asal `_clean_answer` +
        // `_response_status`) — JSON banane se pehle poora gin lo.
        val responses = normalized.map { entry ->
            val (status, value) = responseStatus(entry, reply.answers)
            CleanedResponse(
                question = entry.question,
                choicesOffered = entry.choicesOffered,
                status = status,
                userResponse = value
            )
        }
        return ToolJson.ok {
            put("responses", buildJsonArray {
                for (r in responses) {
                    add(buildJsonObject {
                        put("question", r.question)
                        val offered = r.choicesOffered
                        if (offered == null) {
                            put("choices_offered", JsonNull)
                        } else {
                            put("choices_offered", buildJsonArray { for (c in offered) add(JsonPrimitive(c)) })
                        }
                        put("status", r.status)
                        val value = r.userResponse
                        when (value) {
                            null -> put("user_response", JsonNull)
                            is List<*> -> put("user_response", buildJsonArray {
                                for (item in value) add(JsonPrimitive(item as String))
                            })
                            else -> put("user_response", JsonPrimitive(value as String))
                        }
                    })
                }
            })
            put("outcome", reply.outcome)
            reply.notice?.let { put("notice", it) }
        }
    }

    private data class CleanedResponse(
        val question: String,
        val choicesOffered: List<String>?,
        val status: String,
        /** String (single) ya List<String> (multi); null = jawab nahi. */
        val userResponse: Any?
    )

    companion object {
        const val MAX_CHOICES = 4
        const val MAX_QUESTIONS = 5
        const val MAX_CHOICE_CHARS = 8000
        const val RECOMMENDED_LABEL = "(Recommended)"
        private const val SHAPE =
            "Pass questions=[{question, choices?, multi_select?}]; a single question is a one-entry array."

        /** Pehle choice par sifarish ka nishan (asal `mark_recommended` — idempotent). */
        fun markRecommended(choices: List<String>): List<String> {
            if (choices.size < 2) return choices
            val first = choices[0].trim()
            if (first != stripRecommended(first)) return choices
            return listOf("$first $RECOMMENDED_LABEL") + choices.drop(1)
        }

        /** Jawab se sifarish ka nishan utaro (asal `strip_recommended`). */
        fun stripRecommended(text: String): String {
            val stripped = text.trim()
            return if (stripped.lowercase().endsWith(RECOMMENDED_LABEL.lowercase())) {
                stripped.dropLast(RECOMMENDED_LABEL.length).trim()
            } else {
                stripped
            }
        }

        /**
         * Asal `_normalize_questions` — (normalized, error) joda.
         * Entries me `qid` (q<index>), sajaya hua `choices`, nange
         * `choices_offered` aur `multiSelect` rehte hain.
         */
        fun normalizeQuestions(raw: JsonElement?): Pair<List<ClarifyQuestion>?, String?> {
            val arr = raw as? JsonArray
                ?: return null to "questions must be a non-empty array. $SHAPE"
            if (arr.isEmpty()) return null to "questions must be a non-empty array. $SHAPE"
            if (arr.size > MAX_QUESTIONS) {
                return null to "questions supports at most $MAX_QUESTIONS items."
            }
            val normalized = mutableListOf<ClarifyQuestion>()
            for ((index, el) in arr.withIndex()) {
                val item = el as? JsonObject
                    ?: return null to "questions[$index] must be an object. $SHAPE"
                val text = (item["question"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (text.isEmpty()) {
                    return null to "questions[$index].question must be non-empty text."
                }
                var choices: List<String>? = null
                val choicesEl = item["choices"]
                if (choicesEl != null && choicesEl !is JsonNull) {
                    val choicesArr = choicesEl as? JsonArray
                        ?: return null to "questions[$index].choices must be a list of strings."
                    val rawChoices = mutableListOf<String>()
                    for (choiceEl in choicesArr) {
                        val choice = (choiceEl as? JsonPrimitive)?.contentOrNull
                            ?: return null to "questions[$index].choices must be a list of strings."
                        rawChoices += choice
                    }
                    for ((pos, choice) in rawChoices.withIndex()) {
                        if (choice.trim().length > MAX_CHOICE_CHARS) {
                            return null to "questions[$index].choices[$pos] is ${choice.trim().length} characters; " +
                                "the limit is $MAX_CHOICE_CHARS. Move detail into the question text and resend."
                        }
                    }
                    val cleaned = rawChoices.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_CHOICES)
                    if (rawChoices.isNotEmpty() && cleaned.isEmpty()) {
                        return null to "questions[$index].choices has ${rawChoices.size} entries but all are blank. " +
                            "Send real labels, or omit choices to ask open-ended."
                    }
                    choices = cleaned.takeIf { it.isNotEmpty() }
                }
                val multi = ((item["multi_select"] as? JsonPrimitive)?.contentOrNull
                    ?.toBooleanStrictOrNull() ?: false) && choices != null
                normalized += ClarifyQuestion(
                    qid = "q$index",
                    question = text,
                    choices = choices?.let { markRecommended(it) },
                    choicesOffered = choices,
                    multiSelect = multi
                )
            }
            return normalized to null
        }

        /**
         * Asal `_clean_answer` — locked jawab se presentation utaro.
         * Single: saaf string; multi: saaf shabdo ki list. Khaali
         * natija = jawab nahi mana jayega.
         */
        fun cleanAnswer(raw: JsonElement?, multi: Boolean): Any? {
            if (raw == null || raw is JsonNull) return null
            if (!multi) {
                val text = (raw as? JsonPrimitive)?.contentOrNull ?: return null
                return stripRecommended(text)
            }
            val items: List<String> = when (raw) {
                is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> {
                    val text = raw.contentOrNull ?: return null
                    val parsed = try {
                        Json.parseToJsonElement(text) as? JsonArray
                    } catch (e: Exception) {
                        null
                    }
                    if (parsed != null) {
                        parsed.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    } else {
                        listOf(text)
                    }
                }
                else -> return null
            }
            return items.map { stripRecommended(it) }.filter { it.isNotBlank() }
        }

        /** Asal `_response_status` — (status, saaf jawab ya null). */
        fun responseStatus(
            entry: ClarifyQuestion,
            answers: Map<String, JsonElement?>
        ): Pair<String, Any?> {
            val hasKey = answers.containsKey(entry.qid)
            val raw = answers[entry.qid]
            val cleaned: Any? = if (raw == null || raw is JsonNull ||
                (raw is JsonPrimitive && raw.contentOrNull == "")
            ) {
                null
            } else {
                cleanAnswer(raw, entry.multiSelect)
            }
            val answered = when (cleaned) {
                is String -> cleaned.isNotEmpty()
                is List<*> -> cleaned.isNotEmpty()
                else -> false
            }
            return if (answered) {
                "answered" to cleaned
            } else {
                (if (hasKey) "skipped" else "unanswered") to null
            }
        }
    }
}

/** Ek saaf kiya hua sawal — store aur API dono yahi dikhate hain. */
data class ClarifyQuestion(
    /** Pakka wire id — `q<index>`; jawab isi key se aata hai. */
    val qid: String,
    val question: String,
    /** Saja hua roop (pehle par "(Recommended)") — UI yahi dikhaye; null = open-ended. */
    val choices: List<String>?,
    /** Nange labels — natije ke `choices_offered` ke liye; null = open-ended. */
    val choicesOffered: List<String>?,
    val multiSelect: Boolean
)

/** Intezaar karta hua clarify call — chat/API isi ko padhta hai. */
data class PendingClarify(
    val id: String,
    val sessionId: String?,
    val questions: List<ClarifyQuestion>,
    val createdAtMs: Long = System.currentTimeMillis()
)

/** Surface se aaya jawab — asal callback reply ka roop. */
data class ClarifyReply(
    /** qid -> kachcha jawab (string / string-list / null = skip). */
    val answers: Map<String, JsonElement?>,
    /** submitted / cancelled / timed_out / undelivered. */
    val outcome: String,
    val notice: String? = null
)

/**
 * Pending sawalo ka store — [ApprovalGate] wala intezaar-dhancha.
 *
 * Tool yaha sawal daal kar rukta hai; koi surface (API route, aage
 * chal kar chat dialog) `answer`/`cancel` se use jagata hai. Koi
 * jawab na aaye toh timeout par outcome `timed_out` — **kabhi khud
 * jawab nahi banta** (ApprovalGate ka hi niyam).
 */
class ClarifyStore {

    private val _pendingQuestions = MutableStateFlow<List<PendingClarify>>(emptyList())
    /** Abhi jawab ka intezaar karte sawal — surfaces isi ko dekhenge. */
    val pendingQuestions: StateFlow<List<PendingClarify>> = _pendingQuestions.asStateFlow()

    private val waiting = ConcurrentHashMap<String, CompletableDeferred<ClarifyReply>>()

    companion object {
        /**
         * Asal gateway ka default clarify timeout 3600s hai
         * (`clarify_gateway.resolve_clarify_timeout`) — wahi rakha.
         * Turn cancel par intezaar isse pehle bhi tut sakta hai.
         */
        const val DEFAULT_TIMEOUT_MS: Long = 3600 * 1000L
    }

    /**
     * Sawal poochho — jawab, cancel ya timeout tak ruko.
     * Cancellation (turn roka gaya) phir se uthegi — nigalni nahi.
     */
    suspend fun ask(
        sessionId: String?,
        questions: List<ClarifyQuestion>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): ClarifyReply {
        val pending = PendingClarify(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            questions = questions
        )
        val deferred = CompletableDeferred<ClarifyReply>()
        waiting[pending.id] = deferred
        _pendingQuestions.value = _pendingQuestions.value + pending
        try {
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: ClarifyReply(
                    answers = emptyMap(),
                    outcome = "timed_out",
                    notice = "Timed out waiting for the user's answer."
                )
        } finally {
            waiting.remove(pending.id)
            _pendingQuestions.value = _pendingQuestions.value.filter { it.id != pending.id }
        }
    }

    /** Pending sawal ka jawab do — true mila toh intezaar khatm. */
    fun answer(clarifyId: String, answers: Map<String, JsonElement?>): Boolean {
        val deferred = waiting[clarifyId] ?: return false
        return deferred.complete(ClarifyReply(answers = answers, outcome = "submitted"))
    }

    /** Pending sawal ko radd karo (surface band / user ne mana kiya). */
    fun cancel(clarifyId: String, notice: String? = null): Boolean {
        val deferred = waiting[clarifyId] ?: return false
        return deferred.complete(
            ClarifyReply(
                answers = emptyMap(),
                outcome = "cancelled",
                notice = notice ?: "The user cancelled the question."
            )
        )
    }

    /** Saare pending sawalo ko radd kar do (jaise app band hote hue). */
    fun cancelAllPending() {
        for ((_, deferred) in waiting) {
            deferred.complete(
                ClarifyReply(
                    answers = emptyMap(),
                    outcome = "cancelled",
                    notice = "The question was cancelled."
                )
            )
        }
    }

    /** Is id ka pending sawal abhi hai ya nahi (API ki 404 jaanch). */
    fun hasPending(clarifyId: String): Boolean = waiting.containsKey(clarifyId)
}
