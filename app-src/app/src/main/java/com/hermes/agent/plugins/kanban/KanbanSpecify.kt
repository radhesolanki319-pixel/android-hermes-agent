package com.hermes.agent.plugins.kanban

/**
 * Kanban triage specifier — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_specify.py` — `hermes kanban specify`
 * ek one-liner Triage task ko aux LLM se tightened title + concrete body
 * me badalta hai, phir `triage -> todo` promote karta hai.
 *
 * LLM call seam hai ([AuxCaller]) — Android par asal aux client judta
 * hai; yaha sirf reply-parse + promote ka flow hai. DB seam ([SpecifyDb])
 * me `kanban_db.specify_triage_task` ka port bhi hai (audit comment +
 * `specified` event + baad me `recompute_ready`).
 *
 * Oracle: notes/kanban_specify_test/ — asal Python (stubbed aux client +
 * stubbed board path) ke khilaf.
 */
object KanbanSpecify {

    /** Asal `HERMES_KANBAN_SPECIFY_MAX_TOKENS` — `max(1500, env(..., 6000))`. */
    fun resolveMaxTokens(envRaw: String?): Int {
        val v = envRaw?.trim()?.toIntOrNull() ?: 6000
        return maxOf(1500, v)
    }

    /** Asal `_SYSTEM_PROMPT` — akshar-ba-akshar. */
    val SYSTEM_PROMPT: String = """You are the Kanban triage specifier for the Hermes Agent board.
A user dropped a rough idea into the Triage column. Your job is to turn it
into a concrete, actionable task spec that an autonomous worker can pick up
and execute without further clarification.

Output a single JSON object with exactly two keys:

  {
    "title": "<tightened task title, <= 80 chars, imperative voice>",
    "body":  "<multi-line spec, see structure below>"
  }

The body MUST include these sections, each prefixed with a bold markdown
heading, in this order:

  **Goal** — one sentence, user-facing outcome.
  **Approach** — 2-5 bullets on how a worker should tackle it.
  **Acceptance criteria** — checklist of concrete, verifiable conditions.
  **Out of scope** — short list of things NOT to touch (omit if nothing
      obvious; never invent scope creep).

Rules:
  - Keep the tightened title close in meaning to the original idea — do
    NOT invent a different project.
  - If the original idea is already detailed, preserve its substance and
    just reformat into the sections above.
  - Never add invented requirements the user didn't hint at.
  - No preamble, no closing remarks, no code fences around the JSON.
  - Output only the JSON object and nothing else.
"""

    /** Asal `_USER_TEMPLATE` — akshar-ba-akshar. */
    const val USER_TEMPLATE: String = "Task id: {task_id}\nCurrent title: {title}\nCurrent body:\n{body}\n"

    /** Ek specify ka natija. */
    data class SpecifyOutcome(
        val taskId: String,
        val ok: Boolean,
        val reason: String = "",
        val newTitle: String? = null
    )

    /** `get_task` jaisi row — specify flow ko sirf yehi chahiye. */
    data class TaskRow(
        val id: String,
        val title: String,
        val body: String?,
        val status: String,
        val priority: Int = 0
    )

    /** `specify_triage_task` ki triage-row (status='triage' hone par hi). */
    data class TriageRow(
        val id: String,
        val title: String,
        val body: String?,
        val assignee: String?
    )

    /** Aux LLM call ka natija — `(reply, "")` ya `(None, reason)` ka roop. */
    sealed interface AuxResult {
        data class Reply(val text: String) : AuxResult
        data class Error(val reason: String) : AuxResult
    }

    /** Aux LLM call ka seam — Android par asal `call_llm` judta hai. */
    fun interface AuxCaller {
        fun callAux(taskId: String, system: String, user: String, maxTokens: Int, timeoutSec: Int): AuxResult
    }

    /** DB seam — har method asal ka ek statement / ek function hai. */
    interface SpecifyDb {
        /** `SELECT * FROM tasks WHERE id = ?`. */
        fun getTask(id: String): TaskRow?

        /** `SELECT title, body, assignee FROM tasks WHERE id = ? AND status = 'triage'`. */
        fun triageRow(id: String): TriageRow?

        /**
         * `UPDATE tasks SET status='todo' + naye title/body/assignee
         * WHERE id = ? AND status = 'triage'` — row badli toh true.
         */
        fun updateSpecified(id: String, title: String, body: String?, assignee: String?): Boolean

        /** `_insert_comment` — `INSERT INTO task_comments (...)`. */
        fun insertComment(taskId: String, author: String, body: String, createdAt: Long)

        /** `_append_event` — `INSERT INTO task_events (...)`. */
        fun appendEvent(taskId: String, kind: String, payloadJson: String?, createdAt: Long)

        /** `list_tasks(status='triage', tenant=...)` — priority DESC, created_at ASC. */
        fun listTriageIds(tenant: String?): List<String>

        /** `recompute_ready` — specify ke baad, apni txn ke bahar. */
        fun recomputeReady()

        /** IMMEDIATE write txn (nested bina opt-in ke galti — asal `write_txn` jaisa). */
        fun <T> writeTxn(block: () -> T): T
    }

    // ---- Pure helpers ----

    /**
     * Asal `_truncate`: code-point ginati par clamp — `limit-1` chars + "…".
     * (Kotlin `String.length` UTF-16 ginata hai; Python code points — isliye
     * code-point hisaab zaroori hai, warna astral char aadha kat jata hai.)
     */
    fun truncate(text: String, limit: Int): String {
        val cpCount = text.codePointCount(0, text.length)
        if (cpCount <= limit) return text
        val endIndex = text.offsetByCodePoints(0, limit - 1)
        return text.substring(0, endIndex) + "…"
    }

    /** Asal `_FENCE_RE`: shuru ki ```/```json fence ya aakhir ki ``` fence. */
    val FENCE_RE: Regex = Regex("""^\s*```(?:json)?\s*|\s*```\s*$""", RegexOption.IGNORE_CASE)

    /**
     * Asal `_extract_json_blob`: fence hatakar pehle `{` se aakhri `}` tak
     * ka hissa JSON dict ho toh wahi, warna null.
     */
    fun extractJsonBlob(raw: String?): Map<String, Any?>? {
        if (raw.isNullOrEmpty()) return null
        val stripped = FENCE_RE.replace(raw.trim(), "")
        val first = stripped.indexOf('{')
        val last = stripped.lastIndexOf('}')
        if (first == -1 || last == -1 || last <= first) return null
        val parsed = KanbanJson.parseOrNull(stripped.substring(first, last + 1)) ?: return null
        if (parsed !is KanbanJson.Value.Obj) return null
        return parsed.entries.mapValues { (_, v) -> jsonValueToAny(v) }
    }

    private fun jsonValueToAny(v: KanbanJson.Value): Any? = when (v) {
        is KanbanJson.Value.Str -> v.s
        is KanbanJson.Value.Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull() ?: v.raw
        is KanbanJson.Value.Bool -> v.b
        KanbanJson.Value.Null -> null
        is KanbanJson.Value.Arr -> v.items.map { jsonValueToAny(it) }
        is KanbanJson.Value.Obj -> v.entries.mapValues { (_, item) -> jsonValueToAny(item) }
    }

    private fun nonBlank(v: Any?): String? = if (v is String && v.isNotBlank()) v else null

    /**
     * Asal `_title_body`: title strip hota hai, body waisi ki waisi;
     * dono me se jo khaali/gair-string ho woh null.
     */
    fun titleBody(parsed: Map<String, Any?>): Pair<String?, String?> {
        val title = nonBlank(parsed["title"])?.trim()
        val body = nonBlank(parsed["body"])
        return title to body
    }

    /** Asal `_task_prompt_fields`: title 400, body 4000 par clamp; body na ho toh "(no body)". */
    fun taskPromptFields(task: TaskRow): Map<String, String> = mapOf(
        "task_id" to task.id,
        "title" to truncate(task.title, 400),
        "body" to truncate(if (task.body.isNullOrEmpty()) "(no body)" else task.body, 4000)
    )

    /**
     * Asal `_profile_author`: profile naam, phir `$USER`, phir default.
     * (Python `or` — khaali string bhi aage badhta hai, whitespace nahi.)
     */
    fun profileAuthor(profileName: String?, userEnv: String?, default: String = "specifier"): String =
        profileName?.takeIf { it.isNotEmpty() }
            ?: userEnv?.takeIf { it.isNotEmpty() }
            ?: default

    /** User prompt template bharo — ek hi pass (value ke andar ke `{...}` dobara nahi khulte). */
    fun renderUserPrompt(fields: Map<String, String>): String {
        val re = Regex("""\{(\w+)\}""")
        return re.replace(USER_TEMPLATE) { m -> fields[m.groupValues[1]] ?: m.value }
    }

    // ---- DB write: specify_triage_task ----

    /**
     * Asal `kanban_db.specify_triage_task`: title/body/assignee (diye ho toh)
     * badlo aur `triage -> todo` ek txn me; triage me na ho toh false.
     * Badle fields par audit comment, hamesha `specified` event, phir
     * apni txn ke bahar `recompute_ready` (parent-free task turant ready).
     */
    fun specifyTriageTask(
        db: SpecifyDb,
        taskId: String,
        title: String? = null,
        body: String? = null,
        assignee: String? = null,
        author: String? = null,
        clock: () -> Long = { System.currentTimeMillis() / 1000 }
    ): Boolean {
        if (title != null && title.isBlank()) throw IllegalArgumentException("title cannot be blank")
        val canonAssignee = KanbanGraph.canonicalAssignee(assignee)
        val ok = db.writeTxn {
            val existing = db.triageRow(taskId) ?: return@writeTxn false
            var newTitle = existing.title
            var newBody = existing.body
            var newAssignee = existing.assignee
            val changedFields = mutableListOf<String>()
            if (title != null && title.trim() != existing.title) {
                newTitle = title.trim()
                changedFields.add("title")
            }
            if (body != null && body != (existing.body ?: "")) {
                newBody = body
                changedFields.add("body")
            }
            if (canonAssignee != null && canonAssignee != existing.assignee) {
                newAssignee = canonAssignee
                changedFields.add("assignee")
            }
            if (!db.updateSpecified(taskId, newTitle, newBody, newAssignee)) return@writeTxn false
            if (changedFields.isNotEmpty() && !author.isNullOrBlank()) {
                db.insertComment(
                    taskId, author.trim(),
                    "Specified — updated " + changedFields.joinToString(", ") + " and promoted to todo.",
                    clock()
                )
            }
            val payloadJson = if (changedFields.isNotEmpty()) {
                KanbanGraph.pythonJson(mapOf("changed_fields" to changedFields))
            } else {
                null
            }
            db.appendEvent(taskId, "specified", payloadJson, clock())
            true
        }
        if (!ok) return false
        db.recomputeReady()
        return true
    }

    // ---- Flow: specify_task ----

    /**
     * Asal `kanban_specify.specify_task`: triage task load karo, aux LLM
     * se spec banao, promote karo. Expected failures `ok=False` ke saath
     * laut te hain taaki `--all` sweep chalta rahe.
     */
    fun specifyTask(
        db: SpecifyDb,
        aux: AuxCaller,
        taskId: String,
        author: String? = null,
        authorProvider: () -> String = { profileAuthor(null, null) },
        timeoutSec: Int? = null,
        maxTokens: Int = resolveMaxTokens(null),
        clock: () -> Long = { System.currentTimeMillis() / 1000 }
    ): SpecifyOutcome {
        val task = db.getTask(taskId)
            ?: return SpecifyOutcome(taskId, false, "unknown task id")
        if (task.status != "triage") {
            return SpecifyOutcome(taskId, false, "task is not in triage (status='${task.status}')")
        }
        val fields = taskPromptFields(task)
        val user = renderUserPrompt(fields)
        val auxResult = aux.callAux(taskId, SYSTEM_PROMPT, user, maxTokens, timeoutSec ?: 120)
        if (auxResult is AuxResult.Error) return SpecifyOutcome(taskId, false, auxResult.reason)
        val raw = (auxResult as AuxResult.Reply).text.trim()
        val parsed = extractJsonBlob(raw)
        val (newTitle, newBody) = if (parsed == null) {
            if (raw.isEmpty()) return SpecifyOutcome(taskId, false, "LLM returned an empty response")
            null to raw
        } else {
            val (t, b) = titleBody(parsed)
            if (t == null && b == null) {
                return SpecifyOutcome(taskId, false, "LLM response missing title and body")
            }
            t to b
        }
        val effectiveAuthor = author?.takeIf { it.isNotEmpty() } ?: authorProvider()
        val ok = specifyTriageTask(db, taskId, newTitle, newBody, null, effectiveAuthor, clock)
        if (!ok) return SpecifyOutcome(taskId, false, "task moved out of triage before promotion")
        return SpecifyOutcome(taskId, true, "specified", newTitle)
    }

    /** Asal `list_triage_ids` — triage column ke task ids. */
    fun listTriageIds(db: SpecifyDb, tenant: String? = null): List<String> =
        db.listTriageIds(tenant)
}
