package com.hermes.agent.plugins.kanban

import java.io.File

/**
 * Kanban board transfer — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_transfer.py`. Board ko dusri
 * machine par le jana: export = DB snapshot (local state scrub
 * karke) + board.json + attachments + manifest, ek tar.gz me;
 * import = naya board (slug takraaye toh -2, -3...), rows ko is
 * machine ke hisaab se relocate (attachment paths, workspace
 * saaf, dir/worktree dispatchable tasks triage me park).
 *
 * Android roop: archive tar.gz ki jagah ek bundle directory hai
 * (manifest.json + board.json + rows.json + attachments/) — phone
 * par yahi share/backup ka vyavhaarik roop hai; andar ka data,
 * manifest format aur relocation niyam asal jaise hi hain.
 * Workspaces kabhi shamil nahi hote.
 */
object KanbanTransfer {

    const val ARCHIVE_FORMAT: String = "hermes-kanban-board"
    const val ARCHIVE_FORMAT_VERSION: Int = 1

    /** Ginati wali tables (asal _COUNTED_TABLES ka saar). */
    val COUNTED_TABLES: List<String> = listOf(
        "tasks", "task_links", "task_comments", "task_events", "task_runs", "task_attachments"
    )

    private val DISPATCHABLE_STATUSES: Set<String> = setOf("ready", "running", "todo", "scheduled")

    /** Transfer ke liye board-store seam (KanbanBoards + DB impl wiring par). */
    interface TransferStore {
        fun boardExists(slug: String): Boolean
        fun normalizeSlug(slug: String?): String?
        fun readBoardMetadata(slug: String): Map<String, Any?>
        fun writeBoardMetadata(slug: String, name: String, description: String, icon: String, color: String, archived: Boolean)
        fun attachmentsRoot(slug: String): File
        fun openDb(slug: String): TransferDb
    }

    /** Imported/exported board ki rows par statement-level seam. */
    interface TransferDb {
        fun <T> writeTxn(block: () -> T): T
        fun rows(table: String): List<Map<String, Any?>>
        fun insertRow(table: String, values: Map<String, Any?>)
        /** Asal `_scrub_local_state` ki saari UPDATEs ek saath. */
        fun scrubLocalState(nowSec: Long)
        fun updateAttachmentPath(id: Long, storedPath: String)
        fun deleteAttachment(id: Long)
        /** workspace_kind IN (dir, worktree) + dispatchable status wale task ids. */
        fun dispatchableDirWorktreeTaskIds(): List<String>
        fun clearAllWorkspacePaths()
        fun parkTasks(ids: List<String>)
        fun appendImportedEvent(taskId: String, payloadJson: String, nowSec: Long)
        fun allTaskIds(): List<String>
    }

    // ---- slug ----

    /** Asal `_available_slug`: preferred ya pehla khaali <preferred>-N (64-char slug seema ke andar). */
    fun availableSlug(store: TransferStore, preferred: String): String {
        if (!store.boardExists(preferred)) return preferred
        val stem = preferred.take(58).trimEnd('-', '_').ifEmpty { "board" }
        var n = 2
        while (store.boardExists("$stem-$n")) n++
        return "$stem-$n"
    }

    // ---- manifest ----

    /** Asal `_read_manifest`: format + version ki pakki jaanch. */
    fun readManifest(bundleDir: File): Map<String, Any?> {
        val path = File(bundleDir, "manifest.json")
        if (!path.exists()) {
            throw IllegalArgumentException("archive is not a Hermes kanban board export (no manifest.json)")
        }
        val parsed = try {
            KanbanJson.parse(path.readText(Charsets.UTF_8).removePrefix("﻿"))
        } catch (e: Exception) {
            throw IllegalArgumentException("archive manifest is not valid JSON: ${e.message}")
        }
        val obj = parsed as? KanbanJson.Value.Obj
            ?: throw IllegalArgumentException("archive is not a Hermes kanban board export (format=null)")
        val map = valueToMap(obj)
        if (map["format"] != ARCHIVE_FORMAT) {
            throw IllegalArgumentException(
                "archive is not a Hermes kanban board export (format=${map["format"]})"
            )
        }
        val version = (map["format_version"] as? Number)?.toInt()
        if (version == null || version > ARCHIVE_FORMAT_VERSION) {
            throw IllegalArgumentException(
                "archive format version ${map["format_version"]} is newer than this Hermes " +
                    "understands (max $ARCHIVE_FORMAT_VERSION) — update Hermes and retry"
            )
        }
        return map
    }

    /** Asal `_read_board_metadata`: tooti/missing file par khaali map. */
    fun readBoardMetadataFile(bundleDir: File): Map<String, Any?> {
        val path = File(bundleDir, "board.json")
        return try {
            val parsed = KanbanJson.parse(path.readText(Charsets.UTF_8).removePrefix("﻿"))
            (parsed as? KanbanJson.Value.Obj)?.let { valueToMap(it) } ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun valueToMap(obj: KanbanJson.Value.Obj): LinkedHashMap<String, Any?> {
        val m = linkedMapOf<String, Any?>()
        for ((k, v) in obj.entries) m[k] = valueToAny(v)
        return m
    }

    private fun valueToAny(v: KanbanJson.Value?): Any? = when (v) {
        null, KanbanJson.Value.Null -> null
        is KanbanJson.Value.Str -> v.s
        is KanbanJson.Value.Bool -> v.b
        is KanbanJson.Value.Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull()
        is KanbanJson.Value.Arr -> v.items.map { valueToAny(it) }
        is KanbanJson.Value.Obj -> valueToMap(v)
    }

    // ---- scrub (export copy par, asal _scrub_local_state ke barabar) ----

    /**
     * Export hone wali rows ki copy par local state saaf karo:
     * notify subs poori tarah bahar, claims/PIDs/session/project
     * saaf, running -> ready, open runs released. Live board ko
     * haath nahi lagta (asal snapshot par karta hai; yaha rows ki
     * copy par wahi asar).
     */
    fun scrubbedExportRows(db: TransferDb, nowSec: Long): LinkedHashMap<String, List<Map<String, Any?>>> {
        val out = linkedMapOf<String, List<Map<String, Any?>>>()
        for (table in COUNTED_TABLES) {
            out[table] = db.rows(table).map { row -> LinkedHashMap(row) }
        }
        for (row in out["tasks"] ?: emptyList()) {
            @Suppress("UNCHECKED_CAST")
            val r = row as MutableMap<String, Any?>
            r["claim_lock"] = null
            r["claim_expires"] = null
            r["worker_pid"] = null
            r["worker_started_at"] = null
            r["current_run_id"] = null
            r["last_heartbeat_at"] = null
            r["session_id"] = null
            r["project_id"] = null
            r["consecutive_failures"] = 0L
            r["last_failure_error"] = null
            if (r["status"] == "running") r["status"] = "ready"
        }
        for (row in out["task_runs"] ?: emptyList()) {
            @Suppress("UNCHECKED_CAST")
            val r = row as MutableMap<String, Any?>
            if (r["status"] == "running") {
                r["status"] = "released"
                if (r["outcome"] == null) r["outcome"] = "reclaimed"
                if (r["ended_at"] == null) r["ended_at"] = nowSec
            }
            r["last_heartbeat_at"] = null
            r["claim_lock"] = null
            r["worker_pid"] = null
        }
        return out
    }

    private fun countRows(rows: Map<String, List<Map<String, Any?>>>): Map<String, Any?> {
        val counts = linkedMapOf<String, Any?>()
        for (t in COUNTED_TABLES) counts[t] = (rows[t]?.size ?: 0).toLong()
        return counts
    }

    private fun writeJson(path: File, payload: Any?) {
        path.parentFile?.mkdirs()
        path.writeText(KanbanJson.dumps(payload) + "\n", Charsets.UTF_8)
    }

    private fun copyRegularFiles(src: File, dst: File): Int {
        if (!src.isDirectory) return 0
        var n = 0
        src.walkTopDown().forEach { f ->
            if (f.isFile) {
                val target = File(dst, f.relativeTo(src).path)
                target.parentFile?.mkdirs()
                f.copyTo(target, overwrite = true)
                n++
            }
        }
        return n
    }

    /**
     * Asal `export_board` ka Android roop: bundle directory banao,
     * summary lautao. Board na ho toh error — jhooti bundle nahi.
     */
    fun exportBoard(
        store: TransferStore,
        board: String?,
        outputDir: File,
        includeAttachments: Boolean = true,
        includeLogs: Boolean = false,
        hermesVersion: String,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Map<String, Any?> {
        val slug = store.normalizeSlug(board) ?: throw IllegalArgumentException("board slug is required")
        if (!store.boardExists(slug)) throw IllegalArgumentException("board '$slug' does not exist")
        val db = store.openDb(slug)
        val rows = scrubbedExportRows(db, nowSec)
        val bundle = File(outputDir, slug)
        bundle.mkdirs()
        writeJson(File(bundle, "rows.json"), rows)
        val meta = LinkedHashMap(store.readBoardMetadata(slug))
        meta.remove("db_path")
        meta["default_workdir"] = null
        meta["project_id"] = null
        writeJson(File(bundle, "board.json"), meta)
        val attachmentFiles = if (includeAttachments) {
            copyRegularFiles(store.attachmentsRoot(slug), File(bundle, "attachments"))
        } else 0
        val counts = LinkedHashMap(countRows(rows))
        counts["attachment_files"] = attachmentFiles.toLong()
        counts["log_files"] = 0L
        val manifest = linkedMapOf<String, Any?>(
            "format" to ARCHIVE_FORMAT,
            "format_version" to ARCHIVE_FORMAT_VERSION.toLong(),
            "board" to slug,
            "board_name" to (meta["name"] as? String ?: slug),
            "exported_at" to nowSec,
            "hermes_version" to hermesVersion,
            "includes" to mapOf("attachments" to includeAttachments, "logs" to includeLogs),
            "counts" to counts
        )
        writeJson(File(bundle, "manifest.json"), manifest)
        return linkedMapOf(
            "board" to slug,
            "archive" to bundle.absolutePath,
            "counts" to counts
        )
    }

    /**
     * Asal `_relocate_imported_rows`: imported rows ko is machine
     * ke hisaab se theek karo. (stats, warnings) lautata hai.
     */
    fun relocateImportedRows(
        db: TransferDb,
        slug: String,
        attachmentsRoot: File,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Pair<Map<String, Any?>, List<String>> {
        val warnings = mutableListOf<String>()
        var rehomed = 0
        var dropped = 0
        var parked: List<String> = emptyList()
        db.writeTxn {
            db.scrubLocalState(nowSec)
            for (row in db.rows("task_attachments")) {
                val id = (row["id"] as? Number)?.toLong() ?: continue
                val taskId = row["task_id"] as? String ?: continue
                val stored = row["stored_path"] as? String ?: continue
                val landed = File(File(attachmentsRoot, taskId), File(stored).name)
                if (landed.isFile) {
                    db.updateAttachmentPath(id, landed.absolutePath)
                    rehomed++
                } else {
                    db.deleteAttachment(id)
                    dropped++
                }
            }
            if (dropped > 0) {
                warnings.add("$dropped attachment record(s) dropped — the files were not in the archive")
            }
            parked = db.dispatchableDirWorktreeTaskIds()
            db.clearAllWorkspacePaths()
            if (parked.isNotEmpty()) {
                db.parkTasks(parked)
                warnings.add(
                    "${parked.size} task(s) moved to triage — their workspace was a directory or git " +
                        "worktree on the exporting machine and needs to be pointed somewhere on this one"
                )
            }
            val parkedSet = parked.toSet()
            for (taskId in db.allTaskIds()) {
                db.appendImportedEvent(
                    taskId,
                    KanbanJson.dumpsCompact(mapOf("board" to slug, "parked" to (taskId in parkedSet))),
                    nowSec
                )
            }
        }
        return mapOf("attachments" to rehomed.toLong(), "parked" to parked.size.toLong()) to warnings
    }

    /**
     * Asal `import_board` ka Android roop: bundle se naya board.
     * Rows pehle naye board ki DB me daali jati hain (store seam
     * `createBoardDb`), phir relocate.
     */
    fun importBoard(
        store: TransferStore,
        createBoardDb: (String) -> TransferDb,
        bundleDir: File,
        slug: String? = null,
        attachmentsTargetRoot: (String) -> File,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Map<String, Any?> {
        if (!bundleDir.isDirectory) throw IllegalArgumentException("archive not found: ${bundleDir.path}")
        val manifest = readManifest(bundleDir)
        val rowsFile = File(bundleDir, "rows.json")
        if (!rowsFile.exists()) throw IllegalArgumentException("archive is missing rows.json")
        val requested = store.normalizeSlug(slug ?: (manifest["board"] as? String) ?: bundleDir.name)
            ?: throw IllegalArgumentException(
                "cannot determine a board name from the archive — pass one explicitly"
            )
        val target = availableSlug(store, requested)
        val stagedMeta = readBoardMetadataFile(bundleDir)
        // Rows daalo
        val parsedRows = KanbanJson.parse(rowsFile.readText(Charsets.UTF_8)) as? KanbanJson.Value.Obj
            ?: throw IllegalArgumentException("archive rows.json is not a JSON object")
        val db = createBoardDb(target)
        db.writeTxn {
            for (table in COUNTED_TABLES) {
                val arr = parsedRows.entries[table] as? KanbanJson.Value.Arr ?: continue
                for (item in arr.items) {
                    val obj = item as? KanbanJson.Value.Obj ?: continue
                    db.insertRow(table, valueToMap(obj))
                }
            }
        }
        // Attachments copy (bundle se board ke tree me)
        val bundleAttachments = File(bundleDir, "attachments")
        if (bundleAttachments.isDirectory) {
            copyRegularFiles(bundleAttachments, attachmentsTargetRoot(target))
        }
        val name = (stagedMeta["name"] as? String) ?: (manifest["board_name"] as? String) ?: target
        store.writeBoardMetadata(
            target,
            name = name,
            description = stagedMeta["description"] as? String ?: "",
            icon = stagedMeta["icon"] as? String ?: "",
            color = stagedMeta["color"] as? String ?: "",
            archived = false
        )
        val (stats, warnings) = relocateImportedRows(db, target, attachmentsTargetRoot(target), nowSec)
        val counts = linkedMapOf<String, Any?>()
        for (t in COUNTED_TABLES) counts[t] = db.rows(t).size.toLong()
        return linkedMapOf(
            "board" to target,
            "requested_board" to requested,
            "renamed" to (target != requested),
            "name" to name,
            "source" to mapOf(
                "board" to manifest["board"],
                "exported_at" to manifest["exported_at"],
                "hermes_version" to manifest["hermes_version"]
            ),
            "counts" to counts,
            "attachments_restored" to stats["attachments"],
            "tasks_parked" to stats["parked"],
            "warnings" to warnings
        )
    }
}
