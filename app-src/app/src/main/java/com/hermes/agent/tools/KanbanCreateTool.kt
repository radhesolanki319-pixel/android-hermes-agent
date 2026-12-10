package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_create` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_create` — nayi
 * card; parents diye hon toh card `todo` (dependency gate) me
 * shuru hoti hai, warna `ready`. Schema ke hisaab se title
 * aur assignee zaroori hain. Idempotency key dobara bhejne par
 * wahi card wapas milti hai (asal `ON CONFLICT`).
 */
class KanbanCreateTool : ToolHandler {

    override val name: String = "kanban_create"

    override val description: String =
        "Create a new task on the kanban board. Use parents=[...] to declare dependencies: the new task starts in todo and auto-promotes to ready when all parents are done. title and assignee are required."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_create","description":"Create a new task on the kanban board. Use parents=[...] to declare dependencies: the new task starts in todo and auto-promotes to ready when all parents are done. title and assignee are required.","parameters":{"type":"object","properties":{"title":{"type":"string","description":"Short task title."},"body":{"type":"string","description":"Full task description / spec for the assignee."},"assignee":{"type":"string","description":"Profile name to assign the task to."},"parents":{"type":"array","items":{"type":"string"},"description":"Task ids that must complete before this task becomes ready."},"tenant":{"type":"string","description":"Optional tenant tag."},"priority":{"type":"integer","description":"Priority weight (higher = dispatched first)."},"workspace_kind":{"type":"string","enum":["scratch","dir","worktree"],"description":"Workspace kind. Default scratch."},"workspace_path":{"type":"string","description":"Path for dir/worktree workspaces."},"triage":{"type":"boolean","description":"Park in triage for specifier expansion instead of dispatching."},"idempotency_key":{"type":"string","description":"Dedup key: re-calling with the same key returns the existing task instead of duplicating."},"max_runtime_seconds":{"type":"integer","description":"Per-task runtime cap in seconds."},"initial_status":{"type":"string","enum":["ready","running","blocked","todo"],"description":"Force the starting status (running pre-claims the task for the assignee)."},"skills":{"type":"array","items":{"type":"string"},"description":"Skill names the worker should load."},"goal_mode":{"type":"boolean","description":"Run the worker in a goal loop until a judge verifies completion."},"goal_max_turns":{"type":"integer","description":"Turn budget for goal mode."},"model":{"type":"string","description":"Per-task model override."},"provider":{"type":"string","description":"Per-task provider override."},"completion_contract":{"type":"string","description":"PR-acceptance gate: 'local-only', an OWNER/REPO slug, or an exact GitHub PR URL. When set, completion routes the task to review until the PR acceptance gate passes."},"project_id":{"type":"string","description":"Project this task belongs to (optional)."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["title","assignee"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val title = with(ToolJson) { args.string("title") }?.trim()
        if (title.isNullOrEmpty()) return ToolJson.error("title is required")
        val assignee = with(ToolJson) { args.string("assignee") }?.trim()
        if (assignee.isNullOrEmpty()) return ToolJson.error("assignee is required")
        val parents = with(ToolJson) { args.strings("parents") }
        val skills = with(ToolJson) { args.strings("skills") }
        val workspaceKind = with(ToolJson) { args.string("workspace_kind") }
        if (workspaceKind != null && workspaceKind !in setOf("scratch", "dir", "worktree")) {
            return ToolJson.error("workspace_kind must be one of: scratch, dir, worktree")
        }
        // Kernel sirf "running"/"blocked" ko initial_status manta hai;
        // ready/todo kernel khud parents se nikaalta hai.
        val initialArg = with(ToolJson) { args.string("initial_status") }
        if (initialArg != null && initialArg !in setOf("ready", "running", "blocked", "todo")) {
            return ToolJson.error("initial_status must be one of: ready, running, blocked, todo")
        }
        val initialStatus = if (initialArg == "blocked") "blocked" else "running"
        val db = ctx.db
        return try {
            val id = KanbanOps.createTask(
                db,
                title = title,
                body = with(ToolJson) { args.string("body") },
                assignee = assignee,
                createdBy = ctx.author,
                tenant = with(ToolJson) { args.string("tenant") },
                priority = with(ToolJson) { args.long("priority") } ?: 0L,
                parents = parents,
                workspaceKind = workspaceKind ?: "scratch",
                workspacePath = with(ToolJson) { args.string("workspace_path") },
                branchName = null,
                triage = with(ToolJson) { args.boolean("triage") } ?: false,
                idempotencyKey = with(ToolJson) { args.string("idempotency_key") },
                maxRuntimeSeconds = with(ToolJson) { args.long("max_runtime_seconds") },
                skills = skills.ifEmpty { null },
                goalMode = with(ToolJson) { args.boolean("goal_mode") } ?: false,
                goalMaxTurns = with(ToolJson) { args.long("goal_max_turns") },
                modelOverride = with(ToolJson) { args.string("model") },
                providerOverride = with(ToolJson) { args.string("provider") },
                initialStatus = initialStatus,
                completionContract = with(ToolJson) { args.string("completion_contract") },
                projectId = with(ToolJson) { args.string("project_id") },
                nowSec = ctx.nowSec()
            )
            val task = KanbanOps.getTask(db, id)
            ToolJson.ok {
                put("task_id", id)
                put("status", task?.status ?: "ready")
                if (parents.isNotEmpty()) {
                    put("parents", with(KanbanToolSupport) { parents.toJsonElement() })
                }
            }
        } catch (e: IllegalArgumentException) {
            ToolJson.error(e.message ?: "create failed")
        } catch (e: IllegalStateException) {
            ToolJson.error(e.message ?: "create failed")
        }
    }
}
