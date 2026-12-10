package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanOps.KanbanOpsDb
import com.hermes.agent.plugins.kanban.KanbanTasks.Task

/**
 * Kanban decompose — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_decompose.py`. Ek triage task ko
 * aux LLM se ya toh ek tight single task (fanout=false ->
 * specify) me badlo, ya baccho ke graph (fanout=true ->
 * `KanbanGraph.decomposeTriageTask`) me todo. LLM call
 * [KanbanSpecify.AuxCaller] seam se; roster/default/orchestrator
 * config [Routing] se aata hai (asal `_load_routing` config
 * padhta hai — Android par wiring deta hai, koi default profile
 * yaha hardcode nahi hai).
 */
object KanbanDecompose {

    data class DecomposeOutcome(
        val taskId: String,
        val ok: Boolean,
        val message: String,
        val fanout: Boolean? = null,
        val childIds: List<String>? = null,
        val newTitle: String? = null
    )

    /** Asal `_Routing`: roster + routing faisle. */
    data class Routing(
        /** (name, description) jode. */
        val roster: List<Pair<String, String>>,
        val validNames: Set<String>,
        val defaultAssignee: String,
        val orchestrator: String,
        val autoPromote: Boolean = true
    )

    // Asal _SYSTEM_PROMPT (akshar-ba-akshar).
    const val SYSTEM_PROMPT: String = """You are the Kanban decomposer for the Hermes Agent board.

A user dropped a rough idea into the Triage column. Your job is to break it
into a small graph of concrete child tasks and route each one to the best-
matching profile from the available roster.

You will be given:
  - The original task title and body
  - The list of available profiles (each with name + description)
  - The fallback "default_assignee" used when no profile fits

Output a single JSON object with this exact shape:

  {
    "fanout": true,
    "rationale": "<one sentence on why this decomposition>",
    "tasks": [
      {
        "title": "<concrete task title, imperative voice, <= 80 chars>",
        "body":  "<detailed spec for the worker on this child task>",
        "assignee": "<profile name from the roster, or null for default>",
        "parents": [<int>, ...]
      },
      ...
    ]
  }

Rules:
  - "parents" is a list of INDICES (0-based) into this same "tasks" list,
    expressing actual data dependencies. Tasks with no parents run in
    PARALLEL. Tasks with parents wait until every parent completes.
  - Prefer parallelism. If two tasks can be done independently, give
    them no parents so the dispatcher fans them out at once.
  - Use 2-6 tasks for normal work. Don't create 20 tiny tasks. Don't
    cram everything into 1 task.
  - Pick assignees from the roster by matching the task to the profile's
    DESCRIPTION (not just the name). When nothing matches well, use null
    and the system will route to the default_assignee.
  - Each child task body is what a fresh worker will read with no other
    context — be specific about goal, approach, and acceptance criteria.

When the task is genuinely a single unit of work (no useful decomposition),
return:

  {
    "fanout": false,
    "rationale": "<one sentence>",
    "title": "<tightened title>",
    "body":  "<concrete spec for a single worker>",
    "assignee": "<profile name from the roster, or null for default>"
  }

In that case the task stays as one work item, just with a tightened spec and
a concrete assignee. If no profile fits, use null and the system will route to
the default_assignee.

No preamble, no closing remarks, no code fences. Output only the JSON object."""

    /** Asal `_format_roster`. */
    fun formatRoster(roster: List<Pair<String, String>>): String =
        roster.joinToString("\n") { (name, desc) -> "- $name: $desc" }

    /** Asal `_USER_TEMPLATE`. */
    fun userPrompt(task: Task, routing: Routing): String =
        "Task id: ${task.id}\nTitle: ${task.title}\nBody:\n${task.body ?: ""}\n\n" +
            "Available profiles (assignees you may pick from):\n${formatRoster(routing.roster)}\n\n" +
            "Default assignee (used when no profile fits a task): ${routing.defaultAssignee}\n"

    /** Asal `_normalize_assignee_choice`: jaana hua naam hi; warna default. Kabhi null nahi. */
    fun normalizeAssigneeChoice(assignee: Any?, routing: Routing): String {
        if (assignee is String && assignee.trim() in routing.validNames) return assignee.trim()
        return routing.defaultAssignee
    }

    /**
     * Asal `_clean_children`: LLM ki tasks soochi saaf karo.
     * (children, "") ya (empty, wajah). Title 200 chars par kat-ti
     * hai (asal: code-point nahi, seedha slice — Python str slice
     * code points ginata hai; yaha bhi code-point hisaab).
     */
    fun cleanChildren(rawTasks: List<*>, routing: Routing): Pair<List<Map<String, Any?>>, String> {
        val children = mutableListOf<Map<String, Any?>>()
        for ((idx, entry) in rawTasks.withIndex()) {
            if (entry !is Map<*, *>) return emptyList<Map<String, Any?>>() to "tasks[$idx] is not an object"
            @Suppress("UNCHECKED_CAST")
            val e = entry as Map<String, Any?>
            val title = e["title"]
            if (title !is String || title.isBlank()) {
                return emptyList<Map<String, Any?>>() to "tasks[$idx].title is missing or empty"
            }
            val body = e["body"]
            val chosen = normalizeAssigneeChoice(e["assignee"], routing)
            val rawParents = e["parents"] as? List<*> ?: emptyList<Any?>()
            val parents = rawParents.mapNotNull { p ->
                val n = (p as? Number)?.toInt()
                if (n != null && n >= 0 && n < rawTasks.size && n != idx) n else null
            }
            val trimmedTitle = title.trim()
            val cutTitle = if (trimmedTitle.codePointCount(0, trimmedTitle.length) > 200) {
                trimmedTitle.substring(0, trimmedTitle.offsetByCodePoints(0, 200))
            } else trimmedTitle
            children.add(
                linkedMapOf(
                    "title" to cutTitle,
                    "body" to if (body is String) body.trim() else "",
                    "assignee" to chosen,
                    "parents" to parents
                )
            )
        }
        return children to ""
    }

    /**
     * Asal `decompose_task`. Aux caller na mile / galti de toh
     * ok=false — task triage me hi rehta hai.
     */
    fun decomposeTask(
        db: KanbanOpsDb,
        specifyDb: KanbanSpecify.SpecifyDb,
        aux: KanbanSpecify.AuxCaller?,
        taskId: String,
        routing: Routing,
        author: String? = null,
        timeoutSec: Int = 180,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): DecomposeOutcome {
        val task = KanbanOps.getTask(db, taskId)
            ?: return DecomposeOutcome(taskId, false, "task not found")
        if (task.status != "triage") {
            return DecomposeOutcome(taskId, false, "task is ${task.status}, not triage")
        }
        if (aux == null) {
            return DecomposeOutcome(taskId, false, "no auxiliary LLM client is configured")
        }
        val raw = when (val r = aux.callAux(taskId, SYSTEM_PROMPT, userPrompt(task, routing), 4000, timeoutSec)) {
            is KanbanSpecify.AuxResult.Reply -> r.text
            is KanbanSpecify.AuxResult.Error -> return DecomposeOutcome(taskId, false, r.reason)
        }
        val parsed = KanbanSpecify.extractJsonBlob(raw)
            ?: return DecomposeOutcome(taskId, false, "LLM returned malformed JSON")
        val auditAuthor = author ?: "decomposer"
        return if (parsed["fanout"] != true) {
            applySingle(specifyDb, task, parsed, routing, auditAuthor)
        } else {
            applyFanout(db, taskId, parsed, routing, auditAuthor, nowSec)
        }
    }

    /** Asal `_apply_single`: fanout=false -> specify wala promotion. */
    private fun applySingle(
        specifyDb: KanbanSpecify.SpecifyDb,
        task: Task,
        parsed: Map<String, Any?>,
        routing: Routing,
        author: String
    ): DecomposeOutcome {
        val (titleVal, bodyVal) = KanbanSpecify.titleBody(parsed)
        val assigneeVal = if (task.assignee == null) {
            normalizeAssigneeChoice(parsed["assignee"], routing)
        } else null
        if (titleVal == null && bodyVal == null) {
            return DecomposeOutcome(task.id, false, "decomposer returned fanout=false with no title/body")
        }
        val ok = KanbanSpecify.specifyTriageTask(
            specifyDb, task.id,
            title = titleVal, body = bodyVal, assignee = assigneeVal, author = author
        )
        if (!ok) return DecomposeOutcome(task.id, false, "task moved out of triage before promotion")
        return DecomposeOutcome(task.id, true, "single task (no fanout)", fanout = false, newTitle = titleVal)
    }

    /** Asal `_apply_fanout`: fanout=true -> graph decomposition. */
    private fun applyFanout(
        db: KanbanOpsDb,
        taskId: String,
        parsed: Map<String, Any?>,
        routing: Routing,
        author: String,
        nowSec: Long
    ): DecomposeOutcome {
        val rawTasks = parsed["tasks"] as? List<*>
        if (rawTasks.isNullOrEmpty()) {
            return DecomposeOutcome(taskId, false, "decomposer returned fanout=true with empty tasks list")
        }
        val (children, reason) = cleanChildren(rawTasks, routing)
        if (reason.isNotEmpty()) return DecomposeOutcome(taskId, false, reason)
        val childIds = try {
            KanbanGraph.decomposeTriageTask(
                db.graphDb(), taskId,
                rootAssignee = routing.orchestrator,
                children = children,
                author = author,
                autoPromote = routing.autoPromote,
                clock = { nowSec }
            )
        } catch (e: IllegalArgumentException) {
            return DecomposeOutcome(taskId, false, "DB rejected graph: ${e.message}")
        } catch (e: Exception) {
            return DecomposeOutcome(taskId, false, "DB error: ${e.javaClass.simpleName}")
        }
        if (childIds == null) {
            return DecomposeOutcome(taskId, false, "task already decomposed or moved out of triage")
        }
        return DecomposeOutcome(
            taskId, true, "decomposed into ${childIds.size} children",
            fanout = true, childIds = childIds
        )
    }

    /** Asal `list_triage_ids`. */
    fun listTriageIds(db: KanbanOpsDb, tenant: String? = null): List<String> =
        KanbanOps.listTasks(db, status = "triage", tenant = tenant, limit = 1000).map { it.id }
}
