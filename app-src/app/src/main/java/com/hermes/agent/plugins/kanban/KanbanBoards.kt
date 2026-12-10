package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanJson.Value
import java.io.File
import java.io.IOException

/**
 * Kanban board filesystem layer — PARITY_LIST §12 (Kanban board
 * system).
 *
 * Asal roop: `hermes_cli/kanban_db.py` ka paths hissa (kanban_home,
 * boards_root, current pointer, slug normalize, `_board_path`
 * resolver, kanban_db_path/workspaces/attachments/logs) +
 * `hermes_cli/kanban_db_boards.py` poora (board.json metadata,
 * create/list/remove) + `hermes_cli/kanban_boards.py` ka boards
 * command hissa (list/create/rm/switch/show/rename ka board layer).
 *
 * Layout (asal jaisa):
 * - `default` board ki DB `<root>/kanban.db` par (back-compat);
 *   baaki boards `<root>/kanban/boards/<slug>/kanban.db` par.
 * - `board.json` hi board ki pehchan hai: DB-only directory stub
 *   hai, board nahi (#43243). `default` hamesha maujood hai.
 * - Active board: scoped override -> `HERMES_KANBAN_BOARD` ->
 *   `<root>/kanban/current` (sirf jab woh board maujood ho) ->
 *   `default`. Archived tombstone kabhi active nahi banta.
 *
 * Android roop — seams (asal ke Python-only hisso ki jagah):
 * - `home`: `kanban_home()` ka root — app `filesDir` deti hai;
 *   `HERMES_KANBAN_HOME` env override jeet-ta hai (asal jaisa).
 * - `env`: `System.getenv()` (tests ke liye injectable).
 * - `mutationGuard`: asal `agent.delegation_context.
 *   kanban_path_is_fenced` — delegate_task child contexts board
 *   mutate nahi kar sakte. Default env-marker rule implement karta
 *   hai (`HERMES_DELEGATED_CHILD_CONTEXT` == "1" -> sab fenced;
 *   warna pinned DB / marker root ke andar); in-process child wala
 *   hissa constructor se inject hota hai.
 * - `explicitBoardIntentPinned`: asal dispatcher fence — machine
 *   flows (pin_first_board_resolution / dispatched workers) me
 *   explicit `board=` bhi env pin se resolve hota hai.
 * - `dbInit`: asal `init_db` (schema banata hai) — app Room se
 *   jodegi; default sirf khaali DB file banata hai (SQLite khaali
 *   file ko valid khaali DB manta hai; schema `KanbanDb` me hai).
 *
 * Baaki hissa (tasks/dispatch/graph/notify/workspace/swarm/
 * decompose/specify/diagnostics/transfer/workflow/PR-acceptance)
 * is slice me nahi hai — woh alag hisso me aayega; line tabhi ✅
 * hogi jab poora system ban jaye.
 */
class KanbanBoards(
    private val home: File,
    private val env: Map<String, String> = System.getenv(),
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val mutationGuard: (File) -> Boolean = { path ->
        // Asal `agent.delegation_context.kanban_path_is_fenced` ka env
        // hissa: marker "1" = sab fenced; warna path == pinned
        // HERMES_KANBAN_DB ya marker root ke andar ho toh fenced.
        // (In-process child wala ContextVar hissa is seam se aata hai.)
        val marker = (env["HERMES_DELEGATED_CHILD_CONTEXT"] ?: "").trim()
        when {
            marker.isEmpty() -> false
            marker == "1" -> true
            else -> {
                val pinned = (env["HERMES_KANBAN_DB"] ?: "").trim()
                val target = try {
                    path.canonicalPath
                } catch (e: IOException) {
                    path.absolutePath
                }
                val pinnedMatch = pinned.isNotEmpty() && target ==
                    try {
                        File(pinned).canonicalPath
                    } catch (e: IOException) {
                        File(pinned).absolutePath
                    }
                val markerRoot = try {
                    File(marker).canonicalPath
                } catch (e: IOException) {
                    File(marker).absolutePath
                }
                pinnedMatch || target.startsWith(markerRoot + File.separator)
            }
        }
    },
    private val explicitBoardIntentPinned: () -> Boolean = { false },
    private val dbInit: (File) -> Unit = { dbFile ->
        dbFile.parentFile?.mkdirs()
        if (!dbFile.exists()) dbFile.createNewFile()
    }
) {
    class FencedException : IllegalStateException(
        "delegate_task child contexts cannot mutate Kanban tasks or boards"
    )

    private val scopedBoardOverride = ThreadLocal<String?>()
    private val pinFirstBoardResolution = ThreadLocal.withInitial { false }
    private val initializedPaths = mutableSetOf<String>()

    /** Asal `scoped_current_board` — sirf is thread/context ke liye active board pin karo. */
    fun <T> withScopedBoard(slug: String, block: () -> T): T {
        val prev = scopedBoardOverride.get()
        scopedBoardOverride.set(slug)
        try {
            return block()
        } finally {
            scopedBoardOverride.set(prev)
        }
    }

    /** Asal `pin_first_board_resolution` — machine flows ke liye env-pin-first resolution. */
    fun <T> withPinFirstBoardResolution(block: () -> T): T {
        val prev = pinFirstBoardResolution.get()
        pinFirstBoardResolution.set(true)
        try {
            return block()
        } finally {
            pinFirstBoardResolution.set(prev)
        }
    }

    // --- slug ---

    companion object {
        const val DEFAULT_BOARD: String = "default"

        private val BOARD_SLUG_RE = Regex("^[a-z0-9][a-z0-9\\-_]{0,63}$")

        /**
         * Asal `_normalize_board_slug`: lowercase + strip; khaali par
         * null; galat par ValueError (yaha IllegalArgumentException,
         * wahi sandesh).
         */
        fun normalizeBoardSlug(slug: String?): String? {
            val s = slug?.trim()?.lowercase().orEmpty()
            if (s.isEmpty()) return null
            if (!BOARD_SLUG_RE.matches(s)) {
                throw IllegalArgumentException(
                    "invalid board slug '$slug': must be 1-64 chars, lowercase " +
                        "alphanumerics / hyphens / underscores, not starting with '-' or '_'"
                )
            }
            return s
        }

        fun slugOrDefault(board: String?): String = normalizeBoardSlug(board) ?: DEFAULT_BOARD

        fun requireSlug(slug: String?): String =
            normalizeBoardSlug(slug) ?: throw IllegalArgumentException("board slug is required")

        /** Asal `_default_board_display_name`: `atm10-server` -> `Atm10 Server`. */
        fun defaultBoardDisplayName(slug: String): String {
            val name = slug.replace('_', '-').split('-')
                .filter { it.isNotEmpty() }
                .joinToString(" ") { part ->
                    part.lowercase().replaceFirstChar { it.titlecase() }
                }
            return name.ifEmpty { slug }
        }
    }

    private fun assertNotDelegatedChildMutation() {
        if (mutationGuard(home)) throw FencedException()
    }

    private fun expandUser(file: File): File {
        val path = file.path
        val userHome = System.getProperty("user.home") ?: return file
        return when {
            path == "~" -> File(userHome)
            path.startsWith("~/") -> File(userHome, path.substring(2))
            else -> file
        }
    }

    // --- paths ---

    /** Asal `kanban_home()`: `HERMES_KANBAN_HOME` else app root. */
    fun kanbanHome(): File {
        val override = (env["HERMES_KANBAN_HOME"] ?: "").trim()
        if (override.isNotEmpty()) return expandUser(File(override))
        return home
    }

    /** `<root>/kanban/boards` — `default` jaan-bujh kar yaha nahi hai. */
    fun boardsRoot(): File = File(File(kanbanHome(), "kanban"), "boards")

    /** `<root>/kanban/current` — ek line wala slug. */
    fun currentBoardPath(): File = File(File(kanbanHome(), "kanban"), "current")

    /** `<root>/kanban/boards/<slug>/` (`default` ke liye bhi — sirf metadata). */
    fun boardDir(board: String? = null): File = File(boardsRoot(), slugOrDefault(board))

    /** Asal `board_metadata_path`: board.json ka path. */
    fun boardMetadataPath(board: String? = null): File =
        File(boardDir(slugOrDefault(board)), "board.json")

    /** Board ki `board.json` maujood hai; `default` hamesha maujood hai. */
    fun boardExists(board: String? = null): Boolean {
        val slug = slugOrDefault(board)
        if (slug == DEFAULT_BOARD) return true
        return File(boardDir(slug), "board.json").exists()
    }

    private fun explicitBoardSlug(board: String?): String? {
        if (board != null) return normalizeBoardSlug(board)
        val ctx = (scopedBoardOverride.get() ?: "").trim()
        if (ctx.isNotEmpty()) {
            return try {
                normalizeBoardSlug(ctx)
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        return null
    }

    /**
     * Asal `_board_path`: explicit `board=` (ya scoped `--board`)
     * env pin ko sirf tab haraata hai jab koi fence na ho; bina
     * explicit intent ke env pin jeet-ta hai; `default` legacy
     * path par, baaki board dir me.
     */
    private fun boardPath(
        envVar: String?,
        board: String?,
        defaultParts: List<String>,
        leaf: String
    ): File {
        val pin = if (envVar != null) (env[envVar] ?: "").trim() else ""
        val slug = explicitBoardSlug(board)
        if (pin.isNotEmpty() && (slug == null || explicitBoardIntentPinned())) {
            return expandUser(File(pin))
        }
        val resolved = slug ?: getCurrentBoard()
        if (resolved == DEFAULT_BOARD) {
            var f = kanbanHome()
            for (part in defaultParts) f = File(f, part)
            return f
        }
        return File(boardDir(resolved), leaf)
    }

    /** Asal `kanban_db_path`: `HERMES_KANBAN_DB` pin, `default` -> `<root>/kanban.db`. */
    fun kanbanDbPath(board: String? = null): File =
        boardPath("HERMES_KANBAN_DB", board, listOf("kanban.db"), "kanban.db")

    /** Asal `workspaces_root`: `default` legacy `<root>/kanban/workspaces/`. */
    fun workspacesRoot(board: String? = null): File =
        boardPath("HERMES_KANBAN_WORKSPACES_ROOT", board, listOf("kanban", "workspaces"), "workspaces")

    /** Asal `attachments_root`. */
    fun attachmentsRoot(board: String? = null): File =
        boardPath("HERMES_KANBAN_ATTACHMENTS_ROOT", board, listOf("kanban", "attachments"), "attachments")

    /** Asal `task_attachments_dir`: `<attachments>/<task_id>/`. */
    fun taskAttachmentsDir(taskId: String, board: String? = null): File =
        File(attachmentsRoot(board), taskId)

    /** Asal `worker_logs_dir`. */
    fun workerLogsDir(board: String? = null): File =
        boardPath(null, board, listOf("kanban", "logs"), "logs")

    // --- current board ---

    /**
     * Asal `get_current_board`: scoped override -> `HERMES_KANBAN_BOARD`
     * -> `<root>/kanban/current` (sirf jab board maujood ho) ->
     * `default`. Kharab/stale slug gir jata hai; archived tombstone
     * (override/env wale raaste par) kabhi active nahi banta.
     */
    fun getCurrentBoard(): String {
        fun existing(candidate: String): String? {
            if (candidate.isEmpty()) return null
            val normed = try {
                normalizeBoardSlug(candidate)
            } catch (e: IllegalArgumentException) {
                return null
            } ?: return null
            if (!boardExists(normed)) return null
            if (readBoardMetadata(normed)["archived"] == true) return null
            return normed
        }
        for (candidate in listOf(
            (scopedBoardOverride.get() ?: "").trim(),
            (env["HERMES_KANBAN_BOARD"] ?: "").trim()
        )) {
            val found = existing(candidate)
            if (found != null) return found
        }
        try {
            val f = currentBoardPath()
            if (f.exists()) {
                // utf-8-sig read: BOM wali current file bhi chalti hai.
                val text = String(f.readBytes(), Charsets.UTF_8)
                    .removePrefix("\uFEFF").trim()
                if (text.isNotEmpty()) {
                    try {
                        val normed = normalizeBoardSlug(text)
                        if (normed != null && boardExists(normed)) return normed
                    } catch (e: IllegalArgumentException) {
                        // gir jao — dispatcher hand-edited file par crash nahi karta
                    }
                }
            }
        } catch (e: IOException) {
            // gir jao
        }
        return DEFAULT_BOARD
    }

    /** Asal `set_current_board`: slug likho; board maujood hai ya nahi — caller jaanchta hai. */
    fun setCurrentBoard(slug: String): File {
        assertNotDelegatedChildMutation()
        val normed = requireSlug(slug)
        val path = currentBoardPath()
        path.parentFile?.mkdirs()
        path.writeText(normed + "\n", Charsets.UTF_8)
        return path
    }

    /** Asal `clear_current_board`: current file hatao -> active `default` ho jata hai. */
    fun clearCurrentBoard() {
        assertNotDelegatedChildMutation()
        try {
            currentBoardPath().delete()
        } catch (e: IOException) {
            // FileNotFoundError jaisa — chup-chaap
        }
    }

    // --- board.json metadata ---

    private fun valueToKotlin(v: Value): Any? = when (v) {
        is Value.Str -> v.s
        is Value.Num -> v.asLong ?: v.asDouble
        is Value.Bool -> v.b
        Value.Null -> null
        else -> v
    }

    /**
     * Asal `read_board_metadata`: defaults par file merge + `slug`
     * + `db_path`. Kabhi throw nahi karta — missing/kharab file par
     * synthesized entry milti hai.
     */
    fun readBoardMetadata(board: String? = null): LinkedHashMap<String, Any?> {
        val slug = slugOrDefault(board)
        val meta = LinkedHashMap<String, Any?>()
        meta["slug"] = slug
        meta["name"] = defaultBoardDisplayName(slug)
        meta["description"] = ""
        meta["icon"] = ""
        meta["color"] = ""
        meta["default_workdir"] = null
        meta["project_id"] = null
        meta["created_at"] = null
        meta["archived"] = false
        try {
            val p = boardMetadataPath(slug)
            if (p.exists()) {
                val raw = String(p.readBytes(), Charsets.UTF_8).removePrefix("\uFEFF")
                val parsed = KanbanJson.parse(raw)
                if (parsed is Value.Obj) {
                    // File apne directory se alag slug claim nahi kar sakti.
                    for ((k, v) in parsed.entries) {
                        if (k == "slug") continue
                        meta[k] = valueToKotlin(v)
                    }
                }
            }
        } catch (e: Exception) {
            // OSError / JSONDecodeError — defaults hi rehte hain
        }
        meta["db_path"] = kanbanDbPath(slug).path
        return meta
    }

    /**
     * Asal `write_board_metadata`: board.json banao/update karo;
     * bina zikr wale fields bachte hain, `created_at` pehli baar
     * set hota hai. `db_path` kabhi file me persist nahi hota.
     * `project_id`/`default_workdir`: null = unchanged, "" = clear.
     */
    fun writeBoardMetadata(
        board: String?,
        name: String? = null,
        description: String? = null,
        icon: String? = null,
        color: String? = null,
        archived: Boolean? = null,
        defaultWorkdir: String? = null,
        projectId: String? = null
    ): LinkedHashMap<String, Any?> {
        assertNotDelegatedChildMutation()
        val slug = slugOrDefault(board)
        val meta = readBoardMetadata(slug)
        meta.remove("db_path")
        if (name != null) {
            val stripped = name.trim()
            meta["name"] = if (stripped.isEmpty()) defaultBoardDisplayName(slug) else stripped
        }
        for ((key, value) in listOf(
            "description" to description, "icon" to icon, "color" to color
        )) {
            if (value != null) meta[key] = value
        }
        if (archived != null) meta["archived"] = archived
        for ((key, value) in listOf(
            "default_workdir" to defaultWorkdir, "project_id" to projectId
        )) {
            if (value != null) meta[key] = if (value.isEmpty()) null else value
        }
        if (isFalsy(meta["created_at"])) meta["created_at"] = nowSeconds()
        val path = boardMetadataPath(slug)
        path.parentFile?.mkdirs()
        path.writeText(KanbanJson.dumps(KanbanJson.of(meta)) + "\n", Charsets.UTF_8)
        meta["db_path"] = kanbanDbPath(slug).path
        return meta
    }

    private fun isFalsy(v: Any?): Boolean = when (v) {
        null -> true
        is Boolean -> !v
        is Number -> v.toDouble() == 0.0
        is String -> v.isEmpty()
        else -> false
    }

    /**
     * Asal `create_board`: board dir + DB + metadata (`mkdir -p`
     * semantics — maujood board apna metadata lautata hai).
     * Archived tombstone saaf ho jata hai.
     */
    fun createBoard(
        slug: String,
        name: String? = null,
        description: String? = null,
        icon: String? = null,
        color: String? = null,
        defaultWorkdir: String? = null,
        projectId: String? = null
    ): LinkedHashMap<String, Any?> {
        val normed = requireSlug(slug)
        val meta = writeBoardMetadata(
            normed, name = name, description = description, icon = icon, color = color,
            defaultWorkdir = defaultWorkdir, projectId = projectId, archived = false
        )
        // DB ko chhoo lo taaki list_boards() use turant dekhe.
        dbInit(kanbanDbPath(normed))
        return meta
    }

    /**
     * Asal `list_boards`: `default` pehle (hamesha), phir
     * `boards/<slug>/` dirs jinme board.json ho — sorted. Junk dirs
     * skip; archived sirf `includeArchived` par.
     */
    fun listBoards(includeArchived: Boolean = true): List<LinkedHashMap<String, Any?>> {
        val entries = mutableListOf(readBoardMetadata(DEFAULT_BOARD))
        val seen = mutableSetOf(DEFAULT_BOARD)
        val root = boardsRoot()
        if (root.isDirectory) {
            val children = root.listFiles()?.sortedBy { it.name.lowercase() } ?: emptyList()
            for (child in children) {
                if (!child.isDirectory) continue
                val normed = try {
                    normalizeBoardSlug(child.name)
                } catch (e: IllegalArgumentException) {
                    continue
                } ?: continue
                if (normed in seen) continue
                if (!File(child, "board.json").exists()) continue
                val meta = readBoardMetadata(normed)
                if (meta["archived"] == true && !includeArchived) continue
                entries.add(meta)
                seen.add(normed)
            }
        }
        return entries
    }

    /**
     * Asal `remove_board`: archive (`boards/_archived/<slug>-<ts>/`)
     * ya delete; `default` kabhi remove nahi hota. Archive par
     * original slug par `archived` tombstone chhodta hai (#43243).
     */
    fun removeBoard(slug: String, archive: Boolean = true): Map<String, Any?> {
        assertNotDelegatedChildMutation()
        val normed = requireSlug(slug)
        if (normed == DEFAULT_BOARD) {
            throw IllegalArgumentException("the 'default' board cannot be removed")
        }
        val d = boardDir(normed)
        if (!d.exists()) {
            throw IllegalArgumentException("board '$normed' does not exist")
        }
        if (getCurrentBoard() == normed) clearCurrentBoard()
        initializedPaths.remove(File(d, "kanban.db").canonicalPath)
        if (archive) {
            val priorMeta = readBoardMetadata(normed)
            val archiveRoot = File(boardsRoot(), "_archived")
            archiveRoot.mkdirs()
            val ts = nowSeconds()
            var target = File(archiveRoot, "$normed-$ts")
            var suffix = 1
            while (target.exists()) {
                target = File(archiveRoot, "$normed-$ts-$suffix")
                suffix++
            }
            if (!d.renameTo(target)) {
                throw IOException("could not archive board '$normed'")
            }
            writeBoardMetadata(
                normed,
                name = priorMeta["name"] as? String,
                description = priorMeta["description"] as? String,
                icon = priorMeta["icon"] as? String,
                color = priorMeta["color"] as? String,
                defaultWorkdir = priorMeta["default_workdir"] as? String,
                projectId = priorMeta["project_id"] as? String,
                archived = true
            )
            return mapOf("slug" to normed, "action" to "archived", "new_path" to target.path)
        }
        d.deleteRecursively()
        return mapOf("slug" to normed, "action" to "deleted", "new_path" to "")
    }
}
