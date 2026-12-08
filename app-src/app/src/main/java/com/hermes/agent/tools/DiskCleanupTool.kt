package com.hermes.agent.tools

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * `disk_cleanup` tool — PARITY_LIST §12 (disk-cleanup plugin).
 *
 * Asal roop: `plugins/disk-cleanup/` (plugin v2.0.0) — session ke
 * dauraan bane ephemeral files (test scripts, temp outputs, cron
 * logs) ko hooks se track karke saaf karna; `/disk-cleanup` par
 * `status` (breakdown + sabse badi files) aur `quick`/`deep`
 * cleanup. Dairah sakht seemit: sirf `$HERMES_HOME` aur
 * `/tmp/hermes-*`; user ki asal files, sessions, memories ko haath
 * kabhi nahi.
 *
 * Android roop — wahi soch, app ke dairah me:
 * - `status`: app ke hisso ka storage hisaab — `cacheDir`,
 *   `filesDir` (andar ke bade folders ke saath), bahari files dir —
 *   aur phone ki kul/khaali jagah (`StatFs`).
 * - `cleanup`: sirf app ke APNE cache/temp folders saaf hote hain —
 *   `cacheDir`, `externalCacheDir`, aur agent ke output/temp
 *   folders (`terminal-output`, `tmp`, `temp`). User ki files,
 *   photos, sessions, memory, skills — kisi ko haath NAHI lagta;
 *   saaf hone wale raste code me band hain, model se path liya hi
 *   nahi jata (asal `is_safe_path` wali soch).
 * - `dry_run: true` ke saath cleanup sirf hisaab deta hai — kya
 *   saaf HOGA, kuch mit-ta nahi (asal `dry-run` jaisa).
 *
 * Asal ka hook-based auto-track (pre/post tool call par temp files
 * pakadna) is roop me nahi hai — woh agent loop ke hooks wale hisse
 * (§1) ke saath aayega; yaha tool seedha bulane par chalta hai.
 */
class DiskCleanupTool(
    private val context: Context,
    private val fileRoot: File
) : ToolHandler {

    override val name: String = "disk_cleanup"

    override val description: String =
        "Check the app's storage usage and clean up the app's own cache/temp files. " +
            "action 'status' (default): storage breakdown of the app's cache, files and " +
            "external-files areas plus the phone's total/free space. action 'cleanup': " +
            "deletes ONLY the app's own cache and agent temp/output folders — never user " +
            "files, photos, sessions or memory. Pass dry_run=true with 'cleanup' to preview " +
            "what would be removed without deleting anything."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["status", "cleanup"], "description": "What to do (default: 'status')."},
            "dry_run": {"type": "boolean", "description": "With action 'cleanup': only report what would be cleaned, delete nothing (default: false)."}
          },
          "required": []
        }
    """.trimIndent()

    override val toolsets: Set<String> = setOf(Toolsets.DISK_CLEANUP)

    /** Hamesha uplabdh — app ke apne folders par hi kaam hai. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action", "status") }
            ?.trim()?.lowercase() ?: "status"
        val dryRun = with(ToolJson) { args.bool("dry_run", false) }
        when (action) {
            "status" -> status()
            "cleanup" -> cleanup(dryRun)
            else -> ToolJson.error("action sirf 'status' ya 'cleanup' ho sakta hai (mila: '$action')")
        }
    }

    /**
     * Saaf ho sakne wale folders — SAB app ke apne cache/temp dairah
     * me hain. Yeh soochi code me band hai; bahar se koi path nahi
     * aata, isliye galti se bhi user ki file tak pahunch nahi banti.
     */
    private fun cleanupTargets(): List<Pair<String, File>> {
        val targets = mutableListOf<Pair<String, File>>()
        targets += "app_cache" to context.cacheDir
        context.externalCacheDir?.let { targets += "external_cache" to it }
        targets += "terminal_output" to File(context.filesDir, "terminal-output")
        targets += "agent_terminal_output" to File(fileRoot, "terminal-output")
        targets += "agent_tmp" to File(fileRoot, "tmp")
        targets += "agent_temp" to File(fileRoot, "temp")
        return targets
    }

    private fun status(): String {
        // Saara hisaab pehle — JSON builder ke andar koi kaam nahi.
        val cacheBytes = dirSize(context.cacheDir)
        val filesBytes = dirSize(context.filesDir)
        val externalDir = context.getExternalFilesDir(null)
        val externalBytes = externalDir?.let { dirSize(it) } ?: 0L
        val breakdown = context.filesDir.listFiles()
            ?.map { child -> child.name to dirSize(child) }
            ?.sortedByDescending { it.second }
            ?.take(10)
            ?: emptyList()
        val cleanableBytes = cleanupTargets().sumOf { dirSize(it.second) }
        val stat = try {
            StatFs(context.filesDir.path)
        } catch (e: Exception) {
            null
        }
        val totalBytes = stat?.let { it.blockCountLong * it.blockSizeLong } ?: 0L
        val freeBytes = stat?.let { it.availableBlocksLong * it.blockSizeLong } ?: 0L
        return ToolJson.ok {
            put("action", "status")
            put("cache_bytes", cacheBytes)
            put("cache_human", human(cacheBytes))
            put("files_bytes", filesBytes)
            put("files_human", human(filesBytes))
            put("external_files_bytes", externalBytes)
            put("external_files_human", human(externalBytes))
            put("cleanable_bytes", cleanableBytes)
            put("cleanable_human", human(cleanableBytes))
            put("phone_total_bytes", totalBytes)
            put("phone_total_human", human(totalBytes))
            put("phone_free_bytes", freeBytes)
            put("phone_free_human", human(freeBytes))
            put("files_breakdown", buildJsonArray {
                for ((childName, bytes) in breakdown) {
                    add(buildJsonObject {
                        put("name", childName)
                        put("bytes", bytes)
                        put("human", human(bytes))
                    })
                }
            })
        }
    }

    private fun cleanup(dryRun: Boolean): String {
        // Har target ka hisaab pehle gin lo; mitana bhi builder se
        // bahar hota hai — JSON me sirf taiyaar ankde jate hain.
        val results = cleanupTargets().map { (label, dir) ->
            if (dryRun) {
                Triple(label, countFiles(dir), dirSize(dir))
            } else {
                val (files, bytes) = clearDirContents(dir)
                Triple(label, files, bytes)
            }
        }
        val totalFiles = results.sumOf { it.second }
        val totalBytes = results.sumOf { it.third }
        return ToolJson.ok {
            put("action", "cleanup")
            put("dry_run", dryRun)
            put("files_removed", totalFiles)
            put("bytes_freed", totalBytes)
            put("freed_human", human(totalBytes))
            put("targets", buildJsonArray {
                for ((label, files, bytes) in results) {
                    add(buildJsonObject {
                        put("name", label)
                        put("files", files)
                        put("bytes", bytes)
                        put("human", human(bytes))
                    })
                }
            })
            put(
                "note",
                if (dryRun) {
                    "dry-run: kuch mitaya nahi gaya — yeh woh hai jo cleanup par saaf HOGA."
                } else {
                    "Sirf app ke apne cache/temp folders saaf hue — user ki files, " +
                        "sessions aur memory ko haath nahi laga."
                }
            )
        }
    }

    /** Folder ka kul size (bytes) — na ho toh 0. */
    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        try {
            dir.walkTopDown().forEach { f -> if (f.isFile) total += f.length() }
        } catch (e: Exception) {
            // Padte hue koi file gayab ho jaye toh hisaab wahi rukta
            // hai jo mila — tool crash nahi karta.
        }
        return total
    }

    /** Folder ke andar ki files ki ginati — na ho toh 0. */
    private fun countFiles(dir: File): Int {
        if (!dir.exists()) return 0
        var count = 0
        try {
            dir.walkTopDown().forEach { f -> if (f.isFile) count++ }
        } catch (e: Exception) {
            // Upar wali hi soch — crash nahi.
        }
        return count
    }

    /**
     * Folder ke ANDAR ki saari files mitata hai (folder khud rehta
     * hai). Lautata hai: (miti files ki ginati, kul bytes).
     * Sirf [cleanupTargets] ke band folders par chalta hai.
     */
    private fun clearDirContents(dir: File): Pair<Int, Long> {
        if (!dir.exists()) return 0 to 0L
        var files = 0
        var bytes = 0L
        val children = dir.listFiles() ?: return 0 to 0L
        for (child in children) {
            if (child.isDirectory) {
                val (f, b) = clearDirContents(child)
                files += f
                bytes += b
                child.delete()
            } else {
                val len = child.length()
                if (child.delete()) {
                    files++
                    bytes += len
                }
            }
        }
        return files to bytes
    }

    /** Bytes ko padhne layak roop (asal `fmt_size` jaisa). */
    private fun human(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = "B"
        for (u in units) {
            if (value < 1024.0) break
            value /= 1024.0
            unit = u
        }
        val rounded = (value * 10).toLong() / 10.0
        return "$rounded $unit"
    }
}
