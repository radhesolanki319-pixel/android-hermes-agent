package com.hermes.agent.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `desktop_project` tool — PARITY_LIST §11.
 *
 * Asal roop: `tools/project_tools.py` — first-class Projects
 * (named workspaces) par agent ka jaan-bujh kar banaya gaya
 * handle. Create/switch hamesha ek explicit tool call hai,
 * `cd` ka side effect kabhi nahi. Ek live session ka
 * create/switch sirf usi session ko re-anchor karta hai —
 * profile-global pointer (jo dusri chats saajha karti hain)
 * tabhi hilta hai jab session khud na hil sake.
 *
 * Android roop: store app ke apne data me (`FileProjectsStore`);
 * "live session ka workspace hilna" ek callback seam hai
 * (`ProjectWorkspaceCallback`) jo wiring lagata hai — seam na
 * ho toh DB write hota hai aur pointer badalta hai, bilkul
 * asal CLI/messaging vyavhaar jaisa. Session ki pehchaan
 * dispatch wale session id se aati hai (asal ka task_id).
 */

/** Live session ko naye workspace par le jaane wala seam. */
fun interface ProjectWorkspaceCallback {
    fun onWorkspace(sessionId: String, primaryPath: String, projectName: String)
}

/** Ek session ka darj cwd (asal terminal overrides ka roop). */
data class SessionCwd(val cwd: String?)

/**
 * Calling session ke project-scope ka seam (asal
 * _calling_session_project_id): null = session kabhi darj hi
 * nahi hua (unscoped — profile-global pointer chalega);
 * non-null = scoped, cwd jis project me aata hai wahi us
 * session ka project hai.
 */
fun interface SessionCwdProvider {
    fun cwdFor(sessionId: String): SessionCwd?
}

class DesktopProjectTool(
    private val store: ProjectsStore,
    private val paths: ProjectPaths = ProjectPaths(),
    private val workspaceCallback: () -> ProjectWorkspaceCallback? = { null },
    private val sessionCwdProvider: SessionCwdProvider = SessionCwdProvider { null }
) : ToolHandler {

    override val name: String = "desktop_project"

    override val toolsets: Set<String> = setOf(Toolsets.PROJECT)

    override val needsSessionId: Boolean = true

    override val description: String =
        "Create or switch desktop Projects (named workspaces). create: one and switch " +
            "this chat into it — pass path to anchor it to a repo/folder (the " +
            "chat's workspace moves there, the sidebar follows). switch: move " +
            "this chat into an existing project by name/slug/id — the " +
            "intentional way to move the session, not `cd`. list: all projects + which one this chat is in."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["create", "switch", "list"]},
            "name": {"type": "string", "description": "create: human name. switch: name, slug, or id."},
            "path": {"type": "string", "description": "create: repo/folder to anchor to."}
          },
          "required": ["action"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim().orEmpty()
        val sessionId = with(ToolJson) { args.string("session_id") }?.takeIf { it.isNotBlank() }
        return when (action) {
            "list" -> projectList(sessionId)
            "create" -> projectCreate(
                name = with(ToolJson) { args.string("name") } ?: "",
                path = with(ToolJson) { args.string("path") },
                sessionId = sessionId
            )
            "switch" -> projectSwitch(
                project = with(ToolJson) { args.string("name") } ?: "",
                sessionId = sessionId
            )
            else -> ToolJson.error("action must be one of: create, switch, list.")
        }
    }

    /** Asal project_list. */
    private fun projectList(sessionId: String?): String {
        // Dusri tab ka switch profile-global pointer hilata hai;
        // is chat ka project uske apne cwd se banta hai.
        var active: String? = null
        var scoped = false
        if (sessionId != null) {
            val sessionCwd = sessionCwdProvider.cwdFor(sessionId)
            if (sessionCwd != null) {
                scoped = true
                active = sessionCwd.cwd?.let { store.projectForPath(it)?.id }
            }
        }
        if (!scoped) {
            active = store.getActiveId()
        }
        val projects = store.listProjects()
        val result = buildJsonObject {
            if (active != null) put("active_id", active) else put("active_id", JsonNull)
            put("projects", buildJsonArray {
                for (project in projects) {
                    add(buildJsonObject {
                        put("id", project.id)
                        put("slug", project.slug)
                        put("name", project.name)
                        val primary = projectPrimaryPath(project)
                        if (primary != null) put("primary_path", primary) else put("primary_path", JsonNull)
                        put("active", project.id == active)
                    })
                }
            })
        }
        return encodeJsonElement(result)
    }

    /** Asal project_create. */
    private fun projectCreate(name: String, path: String?, sessionId: String?): String {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            return ToolJson.error("name is required")
        }
        var folder = path?.trim().orEmpty()
        if (folder.isNotEmpty()) {
            folder = paths.normalizePath(folder)
        }
        val project: Project
        try {
            // Idempotent create: folder pehle se kisi project ka
            // ho toh wahi dobara istemal — duplicate banna galat.
            val existing = if (folder.isNotEmpty()) store.findByPrimaryPath(folder) else null
            project = if (existing != null) {
                existing
            } else {
                val pid = store.createProject(
                    name = cleanName,
                    folders = if (folder.isNotEmpty()) listOf(folder) else emptyList(),
                    primaryPath = folder.ifEmpty { null }
                )
                store.getProject(pid)
                    ?: return ToolJson.error("project vanished after create")
            }
            // Jo live session hil sakta hai woh apna workspace
            // khud rakhta hai — profile-global pointer ko haath
            // nahi lagata. Jo na hil sake (koi callback nahi,
            // pathless project) pointer se switch karta hai.
            if (!movesSession(sessionId, projectPrimaryPath(project))) {
                store.setActive(project.id)
            }
        } catch (e: IllegalArgumentException) {
            return ToolJson.error(e.message ?: "invalid project")
        }
        return activated(project, sessionId)
    }

    /** Asal project_switch. */
    private fun projectSwitch(project: String, sessionId: String?): String {
        val resolved = resolve(project)
            ?: return ToolJson.error("no project matching '$project'")
        if (!movesSession(sessionId, projectPrimaryPath(resolved))) {
            store.setActive(resolved.id)
        }
        return activated(resolved, sessionId)
    }

    /** Asal _resolve: pehle exact id/slug/name, phir case-insensitive slug/name. */
    private fun resolve(token: String): Project? {
        val cleaned = token.trim()
        if (cleaned.isEmpty()) return null
        val projects = store.listProjects(includeArchived = true)
        for (project in projects) {
            if (cleaned == project.id || cleaned == project.slug || cleaned == project.name) {
                return project
            }
        }
        val low = cleaned.lowercase()
        for (project in projects) {
            if (project.slug.lowercase() == low || project.name.lowercase() == low) {
                return project
            }
        }
        return null
    }

    /** Asal _moves_session ka gate: callback + session + path teeno hon. */
    private fun movesSession(sessionId: String?, path: String?): Boolean =
        workspaceCallback() != null && !sessionId.isNullOrEmpty() && !path.isNullOrEmpty()

    /** Asal _apply_workspace: callback ki galti chup-chaap nigalti hai. */
    private fun applyWorkspace(sessionId: String?, path: String?, name: String) {
        val callback = workspaceCallback() ?: return
        if (sessionId.isNullOrEmpty() || path.isNullOrEmpty()) return
        try {
            callback.onWorkspace(sessionId, path, name)
        } catch (e: Exception) {
            // Asal vyavhaar: workspace move ki galti tool ko nahi rokti.
        }
    }

    /** Asal _activated natija. */
    private fun activated(project: Project, sessionId: String?): String {
        val primary = projectPrimaryPath(project)
        applyWorkspace(sessionId, primary, project.name)
        return ToolJson.ok {
            put("id", project.id)
            put("slug", project.slug)
            put("name", project.name)
            if (primary != null) put("primary_path", primary) else put("primary_path", JsonNull)
        }
    }
}
