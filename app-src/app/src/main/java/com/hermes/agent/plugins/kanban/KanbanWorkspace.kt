package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanOps.KanbanOpsDb
import com.hermes.agent.plugins.kanban.KanbanTasks.Task
import java.io.File

/**
 * Kanban workspaces — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_db_workspace.py`. Har task ka ek
 * workspace hota hai:
 * - `scratch`: board ke `workspaces/<task_id>/` ke neeche managed
 *   directory — claim par banti hai, task terminal hone par saaf.
 * - `dir`: diya gaya maujooda path, jaisa hai waisa.
 * - `worktree`: kisi git repo ka alag checkout + branch.
 *
 * Android roop: scratch/dir poori tarah asal jaise (app ke files
 * ke andar). Worktree ke liye git binary chahiye jo Android par
 * aam taur par nahi hota — [GitWorktree] seam hai; koi impl wired
 * na ho toh [UnavailableGitWorktree] saaf error deta hai, jhoota
 * workspace kabhi nahi banta.
 */
object KanbanWorkspace {

    class WorkspaceException(message: String) : IllegalStateException(message)

    /** Board ke roots (KanbanBoards se aate hain wiring par). */
    data class Roots(val workspacesRoot: File)

    /** Git worktree seam — asal `_ensure_git_worktree` / `_anchored_worktree`. */
    interface GitWorktree {
        /** Repo ke andar task ke liye worktree banao; (path, branch) lautao. */
        fun ensureWorktree(repoRoot: File, target: File, branchName: String): Pair<File, String>
        /** Worktree hatao (cleanup). */
        fun removeWorktree(repoRoot: File, target: File)
    }

    /** Default: git uplabdh nahi — imaandar error. */
    object UnavailableGitWorktree : GitWorktree {
        override fun ensureWorktree(repoRoot: File, target: File, branchName: String): Pair<File, String> =
            throw WorkspaceException(
                "git worktree workspaces are not available on this device (no git runtime wired); " +
                    "use a scratch or dir workspace for task"
            )

        override fun removeWorktree(repoRoot: File, target: File) {
            throw WorkspaceException("git worktree removal is not available on this device (no git runtime wired)")
        }
    }

    private fun pathKey(path: File): String = try {
        path.canonicalPath
    } catch (e: Exception) {
        path.absolutePath
    }

    /** Asal `_scratch_workspace`: managed scratch ka pakka path (banana caller ka kaam hai yaha). */
    fun scratchPath(roots: Roots, taskId: String): File = File(roots.workspacesRoot, taskId)

    /** Asal `_is_managed_scratch_path`: path kisi board ke workspaces root ke seedha neeche hai? */
    fun isManagedScratchPath(roots: Roots, path: File): Boolean {
        val parent = path.parentFile ?: return false
        return pathKey(parent) == pathKey(roots.workspacesRoot) && path.name.isNotEmpty()
    }

    /** Managed scratch path se task id, ya null (asal `_managed_scratch_path_info` ka dusra hissa). */
    fun managedScratchTaskId(roots: Roots, path: File): String? =
        if (isManagedScratchPath(roots, path)) path.name else null

    /**
     * Asal `resolve_workspace`: task ke liye workspace path pakka
     * karo (scratch banakar). Worktree ke liye git seam; branch
     * naam task par likha jata hai jab seam naya banata hai.
     */
    fun resolveWorkspace(
        db: KanbanOpsDb,
        task: Task,
        roots: Roots,
        git: GitWorktree = UnavailableGitWorktree
    ): File {
        return when (task.workspaceKind) {
            "scratch" -> {
                val dir = scratchPath(roots, task.id)
                if (!dir.exists()) dir.mkdirs()
                if (task.workspacePath == null) {
                    db.updateTaskWhere(task.id, mapOf("workspace_path" to dir.absolutePath))
                }
                dir
            }
            "dir" -> {
                val p = task.workspacePath
                    ?: throw WorkspaceException("dir workspace for task ${task.id} has no workspace_path")
                File(p)
            }
            "worktree" -> {
                val existing = task.workspacePath
                if (!existing.isNullOrEmpty()) {
                    val f = File(existing)
                    if (f.exists()) return f
                }
                val repo = task.workspacePath?.let { File(it) }
                    ?: throw WorkspaceException("worktree workspace for task ${task.id} has no repo workspace_path")
                val target = File(repo, ".worktrees/${task.id}")
                val branch = task.branchName ?: "wt/${task.id}"
                val (path, branchName) = git.ensureWorktree(repo, target, branch)
                db.updateTaskWhere(
                    task.id,
                    mapOf("workspace_path" to path.absolutePath, "branch_name" to branchName)
                )
                path
            }
            else -> throw WorkspaceException("unknown workspace_kind ${task.workspaceKind} for task ${task.id}")
        }
    }

    /** Asal `_has_active_children`: koi child abhi terminal nahi hai? */
    fun hasActiveChildren(db: KanbanOpsDb, taskId: String): Boolean =
        db.childIds(taskId).any { cid ->
            val st = db.taskRow(cid)?.let { KanbanTasks.optText(it, "status") }
            st != "done" && st != "archived"
        }

    /** Asal `_workspace_in_use_by_other` ka saar: dusra non-terminal task wahi path use kar raha hai? */
    fun workspaceInUseByOther(db: KanbanOpsDb, taskId: String, path: File): Boolean {
        val key = pathKey(path)
        return db.allTaskRows().any { row ->
            val id = KanbanTasks.optText(row, "id")
            val st = KanbanTasks.optText(row, "status")
            id != taskId && st != "done" && st != "archived" &&
                KanbanTasks.optText(row, "workspace_path")?.let { pathKey(File(it)) } == key
        }
    }

    /**
     * Asal `_cleanup_workspace` ka faisla hissa: scratch workspace
     * kab hataya ja sakta hai — task terminal ho, active children
     * na hon, dusra task use na kar raha ho. Asli deletion
     * [deleteTree] seam se (default: java.io.File).
     */
    fun cleanupWorkspace(
        db: KanbanOpsDb,
        task: Task,
        roots: Roots,
        deleteTree: (File) -> Boolean = { it.deleteRecursively() }
    ): Boolean {
        if (task.status != "done" && task.status != "archived") return false
        val pathStr = task.workspacePath ?: return false
        val path = File(pathStr)
        if (task.workspaceKind != "scratch") return false
        if (!isManagedScratchPath(roots, path)) return false
        if (hasActiveChildren(db, task.id)) return false
        if (workspaceInUseByOther(db, task.id, path)) return false
        if (!path.exists()) return false
        return deleteTree(path)
    }
}
