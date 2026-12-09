package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Checkpoint manager — PARITY_LIST §6: "Checkpoint manager (file badlav
 * ke checkpoint, galti par undo — `tools/checkpoint_*.py`)".
 *
 * Asal roop: `tools/checkpoint_manager.py` (CheckpointManager) +
 * `tools/checkpoint_pruning.py` (prune/store-lock) +
 * `tools/checkpoint_maintenance.py`. Agent ke turn ke shuru me
 * [newTurn], kisi bhi file badlav se pehle [ensureCheckpoint], safal
 * likhai ke baad [recordAgentWrite]; galti par [restore] se wapas.
 *
 * Android badlav (saaf likhe):
 * - Asal store ek chhupa hua **git repo** hai (per-project ref +
 *   index); phone app ke paas git CLI nahi hai, isliye yaha store
 *   **file-copy snapshot** hai: har checkpoint ek folder
 *   (`cp_<id>/`) jisme badli hui files ki copy + `manifest.json`
 *   (har file ka sha256 + size) hoti hai. List/restore/diff ka
 *   bahari aakaar wahi hai (id/reason/timestamp/files_changed).
 * - `unsupported_backend_reason` (container backend) Android me
 *   lagu nahi — yaha koi container backend hai hi nahi; hamesha null.
 * - Agent-write ledger asal jaisa hai (file → sha256 + ts), par
 *   per-project key ki jagah **ek global ledger** hai — app ka ek
 *   hi writable workspace (`agent-files`) hota hai.
 * - Skip niyam: chhupi files/dirs (`.` se shuru), `build/`,
 *   `node_modules/`, `__pycache__`, `.gradle` — asal git-add ke
 *   .gitignore excludes ka Android roop. Symlink follow nahi hote.
 * - `diff` git diff text ki jagah per-file stat + chhoti text
 *   files ke liye saada line-diff deta hai (stat/diff keys wahi).
 * - Sab kuch blocking IO hai — caller IO dispatcher par bulaye
 *   (ToolHandler.execute pehle se IO par chalta hai). Koi bhi
 *   public function kabhi throw nahi karti (asal "never raises"
 *   niyam): galti par false/khaali natija + log.
 *
 * Store layout (baseDir = `<profile-home>/checkpoints`):
 * - `projects.json` — registered projects [{dirHash, workdir, lastTouched}]
 * - `ledger.json` — agent-write ledger {absPath: {sha256, ts}}
 * - `<dirHash>/cp_<id>/manifest.json` + `files/<rel-path...>`
 * - `<dirHash>/` me `latest.json` — aakhri checkpoint id (prune ke liye)
 */

data class CheckpointEntry(
    val id: String,
    val workingDir: String,
    val reason: String,
    val timestampEpoch: Long,
    val timestampIso: String,
    val filesChanged: Int,
    val insertions: Int = 0,
    val deletions: Int = 0,
    val totalBytes: Long = 0
)

data class CheckpointFileEntry(val rel: String, val sha256: String, val size: Long)

data class CheckpointManifest(
    val id: String,
    val workingDir: String,
    val reason: String,
    val timestampEpoch: Long,
    val timestampIso: String,
    val files: List<CheckpointFileEntry>,
    val oversize: List<String>,
    val filesChanged: Int,
    val totalBytes: Long
)

data class SafeRestorePlan(
    val success: Boolean,
    val restore: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val ledgerEmpty: Boolean = false,
    val error: String? = null
)

data class RestoreOutcome(
    val success: Boolean,
    val restored: List<String> = emptyList(),
    val skippedUserEdits: List<String> = emptyList(),
    val skippedOversize: List<String> = emptyList(),
    val failedDeletes: List<String> = emptyList(),
    val error: String? = null
)

data class CheckpointDiff(
    val success: Boolean,
    val stat: String = "",
    val diff: String = "",
    val empty: Boolean = false,
    val baseline: String? = null,
    val error: String? = null
)

class CheckpointManager(
    val baseDir: File,
    var enabled: Boolean = true,
    var maxSnapshots: Int = 20,
    var maxTotalSizeMb: Int = 500,
    var maxFileSizeMb: Int = 10
) {
    companion object {
        /** Asal `_MAX_FILES` — isse zyada files wali dir ka snapshot nahi. */
        const val MAX_FILES = 50_000

        /** Asal `uuid.uuid4().hex[:12]` wali id. */
        fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)

        fun isValidId(id: String): Boolean =
            id.length == 12 && id.all { it in '0'..'9' || it in 'a'..'f' }

        /** Asal `_project_hash` — working dir path ka sha256 (pehle 16 hex). */
        fun dirHash(workingDir: String): String =
            sha256String(workingDir).take(16)

        fun sha256String(text: String): String =
            sha256Bytes(text.toByteArray(Charsets.UTF_8))

        fun sha256Bytes(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(bytes).joinToString("") { "%02x".format(it) }
        }

        fun sha256File(file: File): String? {
            if (!file.isFile) return null
            return try {
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        digest.update(buffer, 0, read)
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            } catch (e: Exception) {
                null
            }
        }

        fun isoNow(epochMillis: Long): String {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return format.format(Date(epochMillis))
        }

        /** App bhar me ek sajha manager — HermesApp onCreate me attach karta hai. */
        @Volatile
        var shared: CheckpointManager? = null
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val checkpointedDirs = mutableSetOf<String>()
    private val ledgerFile: File get() = File(baseDir, "ledger.json")
    private val projectsFile: File get() = File(baseDir, "projects.json")

    // ------------------------------------------------------------------
    // Turn lifecycle (asal: new_turn / unsupported_backend_reason)
    // ------------------------------------------------------------------

    /** Naye turn ki shuruaat — per-turn dedup reset (asal `new_turn`). */
    fun newTurn() {
        synchronized(checkpointedDirs) { checkpointedDirs.clear() }
    }

    /** Android me koi container backend nahi — hamesha null (asal se alag nahi, waha bhi host par null). */
    fun unsupportedBackendReason(taskId: String = "default"): String? = null

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Agent ke likhne ke baad file ka hash ledger me darj karo (asal
     * `record_agent_write`). Kabhi throw nahi karta — ledger best-effort hai.
     */
    fun recordAgentWrite(filePath: String) {
        if (!enabled) return
        try {
            val file = File(filePath)
            val digest = sha256File(file) ?: return
            val ledger = loadLedger().toMutableMap()
            ledger[file.absolutePath] = digest to System.currentTimeMillis()
            saveLedger(ledger)
        } catch (e: Exception) {
            // Best-effort bookkeeping — asal jaisa debug-log (yaha chup).
        }
    }

    /**
     * Checkpoint lo — enabled ho aur is turn me is dir ka na liya gaya
     * ho toh (asal `ensure_checkpoint`). `/` aur khaali dir mana hai.
     * Galti par false, kabhi throw nahi.
     */
    fun ensureCheckpoint(workingDir: String, reason: String = "auto"): Boolean {
        if (!enabled) return false
        val absDir = try {
            File(workingDir).canonicalFile
        } catch (e: Exception) {
            return false
        }
        if (absDir.absolutePath == "/" || absDir.absolutePath.isBlank()) return false
        if (!absDir.isDirectory) return false
        synchronized(checkpointedDirs) {
            if (!checkpointedDirs.add(absDir.absolutePath)) return false
        }
        return try {
            take(absDir, reason)
        } catch (e: Exception) {
            false
        }
    }

    /** Is dir ke checkpoints — taaza pehle (asal `list_checkpoints`). */
    fun listCheckpoints(workingDir: String): List<CheckpointEntry> {
        return try {
            val absDir = File(workingDir).canonicalFile
            val hash = dirHash(absDir.absolutePath)
            val dir = File(baseDir, hash)
            if (!dir.isDirectory) return emptyList()
            dir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("cp_") }
                ?.mapNotNull { loadManifest(it) }
                ?.sortedByDescending { it.timestampEpoch }
                ?.take(maxOf(1, maxSnapshots))
                ?.map { manifestToEntry(it) }
                ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Saare registered projects ke checkpoints — taaza pehle (asal `list_all_checkpoints`). */
    fun listAllCheckpoints(): List<CheckpointEntry> {
        return try {
            val out = mutableListOf<CheckpointEntry>()
            for (project in loadProjects()) {
                val workdir = project.first
                for (entry in listCheckpoints(workdir)) {
                    out.add(entry)
                }
            }
            out.sortedByDescending { it.timestampEpoch }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Checkpoint aur aaj ke ped ke beech ka farak (asal `diff`).
     * `stat` per-file status hai; `diff` chhoti text files ka saada line-diff.
     */
    fun diff(workingDir: String, checkpointId: String): CheckpointDiff {
        if (!isValidId(checkpointId)) {
            return CheckpointDiff(success = false, error = "Checkpoint id galat hai: $checkpointId")
        }
        return try {
            val absDir = File(workingDir).canonicalFile
            val manifest = loadManifestFor(absDir, checkpointId)
                ?: return CheckpointDiff(success = false, error = "Checkpoint '$checkpointId' nahi mila")
            buildDiff(absDir, manifest, baseline = checkpointId)
        } catch (e: Exception) {
            CheckpointDiff(success = false, error = e.message ?: "diff nahi bana")
        }
    }

    /**
     * Session ka kul farak — sabse purane rakhe checkpoint se aaj tak
     * (asal `session_diff`, `/diff session` ka engine). Kuch badla hi
     * nahi toh success + empty=true.
     */
    fun sessionDiff(workingDir: String): CheckpointDiff {
        val checkpoints = listCheckpoints(workingDir)
        if (checkpoints.isEmpty()) {
            return CheckpointDiff(success = true, empty = true)
        }
        val baseline = checkpoints.last().id
        val result = diff(workingDir, baseline)
        if (!result.success) return result
        val isEmpty = result.stat.isBlank() && result.diff.isBlank()
        return result.copy(baseline = baseline, empty = isEmpty)
    }

    /**
     * Files ko checkpoint wali haalat me wapas lao (asal `restore`).
     * `safe=true` (poori dir, file_path nahi) par user ke haath se
     * badli files chhooti hain (ledger se pehchan) — sirf Hermes ki
     * likhi badlav wapas hote hain. Koi file delete nahi hoti — jo
     * checkpoint ke baad bani, woh waisi ki waisi rehti hai (asal git
     * restore jaisa: untracked files ko haath nahi).
     */
    fun restore(
        workingDir: String,
        checkpointId: String,
        filePath: String? = null,
        safe: Boolean = false
    ): RestoreOutcome {
        if (!isValidId(checkpointId)) {
            return RestoreOutcome(success = false, error = "Checkpoint id galat hai: $checkpointId")
        }
        return try {
            val absDir = File(workingDir).canonicalFile
            val manifest = loadManifestFor(absDir, checkpointId)
                ?: return RestoreOutcome(success = false, error = "Checkpoint '$checkpointId' nahi mila")
            var targetRels: List<String>? = null
            if (filePath != null) {
                val rel = validateFilePath(filePath, absDir)
                    ?: return RestoreOutcome(success = false, error = "file_path working dir ke andar hona chahiye: $filePath")
                val found = manifest.files.any { it.rel == rel }
                if (!found) {
                    return RestoreOutcome(
                        success = false,
                        error = "Restore selection matched no files in checkpoint: $filePath"
                    )
                }
                targetRels = listOf(rel)
            }
            val skippedUserEdits = mutableListOf<String>()
            val skippedOversize = mutableListOf<String>()
            val restored = mutableListOf<String>()
            if (safe && filePath == null) {
                val plan = safeRestorePlan(workingDir, checkpointId)
                if (!plan.success) {
                    return RestoreOutcome(success = false, error = plan.error ?: "Safe-restore plan fail hua")
                }
                if (plan.ledgerEmpty) {
                    // Ledger khaali — poora restore (asal fallback).
                    targetRels = null
                } else {
                    targetRels = plan.restore
                    skippedUserEdits.addAll(plan.skipped)
                }
            }
            val snapshotDir = snapshotFilesDir(absDir, checkpointId)
            for (entry in manifest.files) {
                if (targetRels != null && entry.rel !in targetRels) continue
                val src = File(snapshotDir, entry.rel)
                val dest = File(absDir, entry.rel)
                try {
                    if (!src.isFile) continue
                    dest.parentFile?.mkdirs()
                    src.copyTo(dest, overwrite = true)
                    restored.add(entry.rel)
                } catch (e: Exception) {
                    // Ek file fail — baaki chalte hain; failed list me nahi
                    // (asal failed_deletes sirf delete-fail ke liye hai).
                }
            }
            for (rel in manifest.oversize) {
                if (targetRels == null || rel in targetRels) skippedOversize.add(rel)
            }
            RestoreOutcome(
                success = true,
                restored = restored,
                skippedUserEdits = skippedUserEdits,
                skippedOversize = skippedOversize
            )
        } catch (e: Exception) {
            RestoreOutcome(success = false, error = e.message ?: "restore nahi hua")
        }
    }

    /**
     * Safe-restore ki yojana (asal `_safe_restore_plan`): checkpoint ke
     * baad badli files ko `restore` (wapas lao) ya `skipped` (user ne
     * haath se badli — chhodo) me baanto. Ledger khaali ho toh
     * `ledgerEmpty=true` — caller poora restore kare (asal fallback).
     */
    fun safeRestorePlan(workingDir: String, checkpointId: String): SafeRestorePlan {
        if (!isValidId(checkpointId)) {
            return SafeRestorePlan(success = false, error = "Checkpoint id galat hai: $checkpointId")
        }
        return try {
            val absDir = File(workingDir).canonicalFile
            val manifest = loadManifestFor(absDir, checkpointId)
                ?: return SafeRestorePlan(success = false, error = "Checkpoint '$checkpointId' nahi mila")
            val ledger = loadLedger()
            if (ledger.isEmpty()) {
                return SafeRestorePlan(success = true, ledgerEmpty = true)
            }
            val restore = mutableListOf<String>()
            val skipped = mutableListOf<String>()
            for (entry in manifest.files) {
                val recorded = ledger[File(absDir, entry.rel).absolutePath]?.first
                if (recorded == null) {
                    // Hermes ne yeh file kabhi likhi hi nahi — safe mode me haath nahi.
                    skipped.add(entry.rel)
                    continue
                }
                val current = File(absDir, entry.rel)
                if (!current.isFile) {
                    // Hermes ke likhne ke baad delete hui — wapas lana safe hai.
                    restore.add(entry.rel)
                    continue
                }
                val currentHash = sha256File(current)
                if (currentHash == entry.sha256) continue // Checkpoint se badli hi nahi.
                if (currentHash == recorded) restore.add(entry.rel)
                else skipped.add(entry.rel)
            }
            SafeRestorePlan(success = true, restore = restore, skipped = skipped)
        } catch (e: Exception) {
            SafeRestorePlan(success = false, error = e.message ?: "plan nahi bana")
        }
    }

    /** Ek checkpoint mitana (asal prune/maintenance ka hissa). */
    fun deleteCheckpoint(workingDir: String, checkpointId: String): Boolean {
        if (!isValidId(checkpointId)) return false
        return try {
            val absDir = File(workingDir).canonicalFile
            val dir = File(File(baseDir, dirHash(absDir.absolutePath)), "cp_$checkpointId")
            if (!dir.isDirectory) return false
            dir.deleteRecursively()
        } catch (e: Exception) {
            false
        }
    }

    /** Store ki haalat — kul checkpoints, kul size, projects. */
    fun status(): CheckpointStatus {
        return try {
            var total = 0
            var bytes = 0L
            val projects = loadProjects()
            for ((workdir, _) in projects) {
                total += listCheckpoints(workdir).size
            }
            baseDir.walkTopDown().forEach { if (it.isFile) bytes += it.length() }
            CheckpointStatus(total, bytes, projects.size)
        } catch (e: Exception) {
            CheckpointStatus(0, 0L, 0)
        }
    }

    // ------------------------------------------------------------------
    // Snapshot lena + prune (asal _take / _prune)
    // ------------------------------------------------------------------

    private data class CaptureResult(
        val files: List<CheckpointFileEntry>,
        val oversize: List<String>,
        val totalBytes: Long,
        val fileCount: Int
    )

    private fun take(workingDir: File, reason: String): Boolean {
        val hash = dirHash(workingDir.absolutePath)
        val projectDir = File(baseDir, hash)
        val previous = listCheckpoints(workingDir.absolutePath).firstOrNull()
            ?.let { loadManifestFor(workingDir, it.id) }
        val capture = captureFiles(workingDir)
        if (capture.fileCount > MAX_FILES) return false
        // Pehla snapshot khaali ho toh kuch nahi; baad wale tabhi jab badlav ho.
        val previousMap = previous?.files?.associate { it.rel to it.sha256 } ?: emptyMap()
        val currentMap = capture.files.associate { it.rel to it.sha256 }
        val changed = (previousMap.keys + currentMap.keys).count { previousMap[it] != currentMap[it] }
        if (previous == null && capture.files.isEmpty()) return false
        if (previous != null && changed == 0 && capture.oversize.isEmpty()) return false
        val id = newId()
        val now = System.currentTimeMillis()
        val manifest = CheckpointManifest(
            id = id,
            workingDir = workingDir.absolutePath,
            reason = reason,
            timestampEpoch = now,
            timestampIso = isoNow(now),
            files = capture.files,
            oversize = capture.oversize,
            filesChanged = changed,
            totalBytes = capture.totalBytes
        )
        val snapDir = File(projectDir, "cp_$id")
        val filesDir = File(snapDir, "files")
        try {
            filesDir.mkdirs()
            for (entry in capture.files) {
                val src = File(workingDir, entry.rel)
                val dest = File(filesDir, entry.rel)
                dest.parentFile?.mkdirs()
                src.copyTo(dest, overwrite = true)
            }
            saveManifest(snapDir, manifest)
            registerProject(workingDir)
            prune(hash)
            pruneTotalSize()
        } catch (e: Exception) {
            try { snapDir.deleteRecursively() } catch (ignored: Exception) { }
            return false
        }
        return true
    }

    private fun captureFiles(workingDir: File): CaptureResult {
        val files = mutableListOf<CheckpointFileEntry>()
        val oversize = mutableListOf<String>()
        var totalBytes = 0L
        var count = 0
        val maxBytes = maxFileSizeMb.toLong() * 1024L * 1024L
        val skipDirs = setOf("build", "node_modules", "__pycache__", ".gradle")
        fun walk(dir: File, relBase: String) {
            if (count > MAX_FILES) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    if (child.name in skipDirs) continue
                    if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                    walk(child, if (relBase.isEmpty()) child.name else "$relBase/${child.name}")
                    continue
                }
                if (!child.isFile) continue
                if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                count++
                if (count > MAX_FILES) return
                val rel = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                val size = child.length()
                if (maxBytes > 0 && size > maxBytes) {
                    oversize.add(rel)
                    continue
                }
                val digest = sha256File(child) ?: continue
                files.add(CheckpointFileEntry(rel, digest, size))
                totalBytes += size
            }
        }
        walk(workingDir, "")
        return CaptureResult(files.sortedBy { it.rel }, oversize.sorted(), totalBytes, count)
    }

    private fun prune(dirHash: String) {
        try {
            val dir = File(baseDir, dirHash)
            val snaps = dir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("cp_") }
                ?.mapNotNull { loadManifest(it) }
                ?.sortedByDescending { it.timestampEpoch }
                ?: return
            val keep = maxOf(1, maxSnapshots)
            for (extra in snaps.drop(keep)) {
                File(dir, "cp_${extra.id}").deleteRecursively()
            }
        } catch (e: Exception) {
            // Prune best-effort hai.
        }
    }

    private fun pruneTotalSize() {
        if (maxTotalSizeMb <= 0) return
        try {
            val cap = maxTotalSizeMb.toLong() * 1024L * 1024L
            var size = storeSizeBytes()
            if (size <= cap) return
            val all = listAllCheckpoints().sortedBy { it.timestampEpoch }
            for (entry in all) {
                if (size <= cap) break
                val dir = File(File(baseDir, dirHash(entry.workingDir)), "cp_${entry.id}")
                val freed = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                if (dir.deleteRecursively()) size -= freed
            }
        } catch (e: Exception) {
            // Prune best-effort hai.
        }
    }

    private fun storeSizeBytes(): Long {
        var bytes = 0L
        try {
            baseDir.walkTopDown().forEach { if (it.isFile) bytes += it.length() }
        } catch (e: Exception) {
            // Ignore.
        }
        return bytes
    }

    // ------------------------------------------------------------------
    // Diff (asal diff / session_diff ka text hissa)
    // ------------------------------------------------------------------

    private fun buildDiff(workingDir: File, manifest: CheckpointManifest, baseline: String?): CheckpointDiff {
        val statLines = mutableListOf<String>()
        val diffParts = mutableListOf<String>()
        val currentMap = mutableMapOf<String, File>()
        fun collect(dir: File, relBase: String) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    collect(child, if (relBase.isEmpty()) child.name else "$relBase/${child.name}")
                    continue
                }
                if (child.isFile) {
                    currentMap[if (relBase.isEmpty()) child.name else "$relBase/${child.name}"] = child
                }
            }
        }
        collect(workingDir, "")
        val snapshotFiles = manifest.files.associate { it.rel to it }
        for (rel in (snapshotFiles.keys + currentMap.keys).sorted()) {
            val snap = snapshotFiles[rel]
            val cur = currentMap[rel]
            when {
                snap == null && cur != null -> {
                    statLines.add("added: $rel")
                    diffParts.add("--- /dev/null\n+++ $rel\n(added, ${cur.length()} bytes)")
                }
                snap != null && cur == null -> {
                    statLines.add("deleted: $rel")
                    diffParts.add("--- $rel\n+++ /dev/null\n(deleted, was ${snap.size} bytes)")
                }
                snap != null && cur != null -> {
                    val curHash = sha256File(cur)
                    if (curHash != snap.sha256) {
                        statLines.add("modified: $rel")
                        simpleLineDiff(File(snapshotFilesDir(workingDir, manifest.id), rel), cur, rel)
                            ?.let { diffParts.add(it) }
                    }
                }
            }
            if (diffParts.size >= 20) break
        }
        val stat = statLines.joinToString("\n")
        val diffText = diffParts.joinToString("\n").take(20_000)
        return CheckpointDiff(
            success = true,
            stat = stat,
            diff = diffText,
            empty = stat.isBlank(),
            baseline = baseline
        )
    }

    /** Chhoti text files ke liye saada line-diff (common prefix/suffix + badla hissa). */
    private fun simpleLineDiff(oldFile: File, newFile: File, rel: String): String? {
        return try {
            if (!oldFile.isFile || !newFile.isFile) return null
            if (oldFile.length() > 100_000 || newFile.length() > 100_000) return null
            val oldLines = oldFile.readText(Charsets.UTF_8).lines()
            val newLines = newFile.readText(Charsets.UTF_8).lines()
            var prefix = 0
            while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) prefix++
            var suffix = 0
            while (suffix < oldLines.size - prefix && suffix < newLines.size - prefix &&
                oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
            ) suffix++
            val removed = oldLines.subList(prefix, oldLines.size - suffix)
            val added = newLines.subList(prefix, newLines.size - suffix)
            if (removed.isEmpty() && added.isEmpty()) return null
            val out = StringBuilder()
            out.append("--- $rel\n+++ $rel\n")
            for (line in removed) out.append("-").append(line).append("\n")
            for (line in added) out.append("+").append(line).append("\n")
            out.toString().take(2000)
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Persistence (manual JsonObject — serialization plugin par nirbhar nahi)
    // ------------------------------------------------------------------

    private fun manifestDir(absDir: File, id: String): File =
        File(File(baseDir, dirHash(absDir.absolutePath)), "cp_$id")

    private fun snapshotFilesDir(absDir: File, id: String): File =
        File(manifestDir(absDir, id), "files")

    private fun manifestToEntry(manifest: CheckpointManifest): CheckpointEntry =
        CheckpointEntry(
            id = manifest.id,
            workingDir = manifest.workingDir,
            reason = manifest.reason,
            timestampEpoch = manifest.timestampEpoch,
            timestampIso = manifest.timestampIso,
            filesChanged = manifest.filesChanged,
            totalBytes = manifest.totalBytes
        )

    private fun loadManifest(dir: File): CheckpointManifest? {
        return try {
            val file = File(dir, "manifest.json")
            if (!file.isFile) return null
            val obj = json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val filesArray = obj["files"]?.jsonArray ?: JsonArray(emptyList())
            val files = filesArray.mapNotNull { element ->
                try {
                    val o = element.jsonObject
                    CheckpointFileEntry(
                        rel = o["rel"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                        sha256 = o["sha256"]?.jsonPrimitive?.content ?: "",
                        size = o["size"]?.jsonPrimitive?.longOrNull ?: 0L
                    )
                } catch (e: Exception) {
                    null
                }
            }
            val oversize = obj["oversize"]?.jsonArray
                ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                ?: emptyList()
            CheckpointManifest(
                id = obj["id"]?.jsonPrimitive?.content ?: dir.name.removePrefix("cp_"),
                workingDir = obj["workingDir"]?.jsonPrimitive?.content ?: "",
                reason = obj["reason"]?.jsonPrimitive?.content ?: "",
                timestampEpoch = obj["timestampEpoch"]?.jsonPrimitive?.longOrNull ?: 0L,
                timestampIso = obj["timestampIso"]?.jsonPrimitive?.content ?: "",
                files = files,
                oversize = oversize,
                filesChanged = obj["filesChanged"]?.jsonPrimitive?.content?.toIntOrNull() ?: files.size,
                totalBytes = obj["totalBytes"]?.jsonPrimitive?.longOrNull ?: 0L
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun loadManifestFor(absDir: File, id: String): CheckpointManifest? =
        loadManifest(manifestDir(absDir, id))

    private fun saveManifest(dir: File, manifest: CheckpointManifest) {
        val obj = buildJsonObject {
            put("id", manifest.id)
            put("workingDir", manifest.workingDir)
            put("reason", manifest.reason)
            put("timestampEpoch", manifest.timestampEpoch)
            put("timestampIso", manifest.timestampIso)
            put("filesChanged", manifest.filesChanged)
            put("totalBytes", manifest.totalBytes)
            putJsonArray("files") {
                for (file in manifest.files) {
                    add(buildJsonObject {
                        put("rel", file.rel)
                        put("sha256", file.sha256)
                        put("size", file.size)
                    })
                }
            }
            putJsonArray("oversize") {
                for (rel in manifest.oversize) add(JsonPrimitive(rel))
            }
        }
        dir.mkdirs()
        File(dir, "manifest.json").writeText(
            json.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8
        )
    }

    /** Agent-write ledger: absPath -> (sha256, ts). */
    private fun loadLedger(): Map<String, Pair<String, Long>> {
        return try {
            val file = ledgerFile
            if (!file.isFile) return emptyMap()
            val obj = json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val entries = obj["entries"]?.jsonObject ?: return emptyMap()
            entries.mapNotNull { (key, value) ->
                try {
                    val o = value.jsonObject
                    val sha = o["sha256"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val ts = o["ts"]?.jsonPrimitive?.longOrNull ?: 0L
                    key to (sha to ts)
                } catch (e: Exception) {
                    null
                }
            }.toMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun saveLedger(ledger: Map<String, Pair<String, Long>>) {
        try {
            val obj = buildJsonObject {
                put("entries", buildJsonObject {
                    for ((path, pair) in ledger) {
                        put(path, buildJsonObject {
                            put("sha256", pair.first)
                            put("ts", pair.second)
                        })
                    }
                })
            }
            baseDir.mkdirs()
            ledgerFile.writeText(json.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8)
        } catch (e: Exception) {
            // Ledger best-effort hai.
        }
    }

    /** Registered projects: (workdir, lastTouchedEpoch). */
    private fun loadProjects(): List<Pair<String, Long>> {
        return try {
            val file = projectsFile
            if (!file.isFile) return emptyList()
            val obj = json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            obj["projects"]?.jsonArray?.mapNotNull { element ->
                try {
                    val o = element.jsonObject
                    val workdir = o["workdir"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val touched = o["lastTouched"]?.jsonPrimitive?.longOrNull ?: 0L
                    workdir to touched
                } catch (e: Exception) {
                    null
                }
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun registerProject(workingDir: File) {
        try {
            val now = System.currentTimeMillis()
            val hash = dirHash(workingDir.absolutePath)
            val current = loadProjects().toMutableList()
            val index = current.indexOfFirst { dirHash(it.first) == hash }
            if (index >= 0) current[index] = workingDir.absolutePath to now
            else current.add(workingDir.absolutePath to now)
            val obj = buildJsonObject {
                putJsonArray("projects") {
                    for ((workdir, touched) in current) {
                        add(buildJsonObject {
                            put("dirHash", dirHash(workdir))
                            put("workdir", workdir)
                            put("lastTouched", touched)
                        })
                    }
                }
            }
            baseDir.mkdirs()
            projectsFile.writeText(json.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8)
        } catch (e: Exception) {
            // Best-effort.
        }
    }

    /** `file_path` working dir ke andar hona chahiye (`..` se bahar nahi). */
    private fun validateFilePath(filePath: String, absDir: File): String? {
        return try {
            val target = File(absDir, filePath).canonicalFile
            val base = absDir.canonicalFile.absolutePath
            val absolute = target.absolutePath
            if (absolute != base && !absolute.startsWith("$base/")) return null
            if (absolute == base) return null
            absolute.removePrefix("$base/")
        } catch (e: Exception) {
            null
        }
    }
}

data class CheckpointStatus(
    val totalCheckpoints: Int,
    val totalBytes: Long,
    val projectCount: Int
)

/**
 * `checkpoint` tool — agent checkpoint banaye, list kare, restore kare.
 *
 * Actions: `create` (ensure_checkpoint), `list`, `list_all`, `restore`,
 * `diff`, `session_diff`, `delete`, `status`. `working_dir` na diya ho
 * toh agent workspace root (constructor me diya) chalta hai.
 */
class CheckpointTool(
    private val manager: CheckpointManager,
    private val workspaceRoot: File
) : ToolHandler {
    override val name: String = "checkpoint"
    override val description: String =
        "Filesystem checkpoints: snapshot the workspace before risky edits, list them, " +
            "diff against one, or roll back (restore) files to a checkpoint. " +
            "Safe restore leaves files the user hand-edited untouched."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "description": "create, list, list_all, restore, diff, session_diff, delete, status"},
            "working_dir": {"type": "string", "description": "Directory to checkpoint (default: agent workspace)"},
            "checkpoint_id": {"type": "string", "description": "12-hex checkpoint id (for restore/diff/delete)"},
            "file_path": {"type": "string", "description": "Single file to restore (default: whole checkpoint)"},
            "safe": {"type": "boolean", "description": "Safe restore: skip files the user hand-edited (default true for full restore)"},
            "reason": {"type": "string", "description": "Reason recorded with the checkpoint"}
          },
          "required": ["action"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.FILE)

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim().orEmpty()
        val workingDir = with(ToolJson) { args.string("working_dir") }
            ?.takeIf { it.isNotBlank() } ?: workspaceRoot.absolutePath
        return when (action) {
            "create" -> {
                val reason = with(ToolJson) { args.string("reason") } ?: "manual"
                val taken = manager.ensureCheckpoint(workingDir, reason)
                if (taken) {
                    val latest = manager.listCheckpoints(workingDir).firstOrNull()
                    ToolJson.ok {
                        put("checkpointed", true)
                        put("id", latest?.id ?: "")
                        put("reason", reason)
                    }
                } else {
                    ToolJson.ok {
                        put("checkpointed", false)
                        put("reason", "already checkpointed this turn, disabled, or no changes")
                    }
                }
            }
            "list" -> {
                val entries = manager.listCheckpoints(workingDir)
                ToolJson.ok {
                    put("working_dir", workingDir)
                    putJsonArray("checkpoints") {
                        for (entry in entries) add(checkpointEntryJson(entry))
                    }
                }
            }
            "list_all" -> {
                val entries = manager.listAllCheckpoints()
                ToolJson.ok {
                    putJsonArray("checkpoints") {
                        for (entry in entries) add(checkpointEntryJson(entry))
                    }
                }
            }
            "restore" -> {
                val id = with(ToolJson) { args.string("checkpoint_id") }.orEmpty()
                if (id.isBlank()) return ToolJson.error("restore ke liye 'checkpoint_id' chahiye")
                val filePath = with(ToolJson) { args.string("file_path") }
                val safe = with(ToolJson) { args.bool("safe") } ?: true
                val outcome = manager.restore(workingDir, id, filePath, safe)
                if (!outcome.success) return ToolJson.error(outcome.error ?: "restore nahi hua")
                ToolJson.ok {
                    put("restored", outcome.restored.size)
                    putJsonArray("restored_files") {
                        for (rel in outcome.restored) add(JsonPrimitive(rel))
                    }
                    putJsonArray("skipped_user_edits") {
                        for (rel in outcome.skippedUserEdits) add(JsonPrimitive(rel))
                    }
                    putJsonArray("skipped_oversize") {
                        for (rel in outcome.skippedOversize) add(JsonPrimitive(rel))
                    }
                }
            }
            "diff" -> {
                val id = with(ToolJson) { args.string("checkpoint_id") }.orEmpty()
                if (id.isBlank()) return ToolJson.error("diff ke liye 'checkpoint_id' chahiye")
                val result = manager.diff(workingDir, id)
                if (!result.success) return ToolJson.error(result.error ?: "diff nahi bana")
                ToolJson.ok {
                    put("stat", result.stat)
                    put("diff", result.diff)
                    put("empty", result.empty)
                }
            }
            "session_diff" -> {
                val result = manager.sessionDiff(workingDir)
                if (!result.success) return ToolJson.error(result.error ?: "session diff nahi bana")
                ToolJson.ok {
                    put("stat", result.stat)
                    put("diff", result.diff)
                    put("empty", result.empty)
                    put("baseline", result.baseline ?: "")
                }
            }
            "delete" -> {
                val id = with(ToolJson) { args.string("checkpoint_id") }.orEmpty()
                if (id.isBlank()) return ToolJson.error("delete ke liye 'checkpoint_id' chahiye")
                val deleted = manager.deleteCheckpoint(workingDir, id)
                ToolJson.ok { put("deleted", deleted) }
            }
            "status" -> {
                val status = manager.status()
                ToolJson.ok {
                    put("total_checkpoints", status.totalCheckpoints)
                    put("total_bytes", status.totalBytes)
                    put("projects", status.projectCount)
                }
            }
            else -> ToolJson.error("checkpoint: unknown action '$action' (create/list/list_all/restore/diff/session_diff/delete/status)")
        }
    }

    private fun checkpointEntryJson(entry: CheckpointEntry) = buildJsonObject {
        put("id", entry.id)
        put("working_dir", entry.workingDir)
        put("reason", entry.reason)
        put("timestamp", entry.timestampIso)
        put("files_changed", entry.filesChanged)
        put("total_bytes", entry.totalBytes)
    }
}
