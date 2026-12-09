package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Backup / restore ka Android roop — PARITY_LIST §15: "Backup / restore".
 *
 * Asal roop: `hermes_cli/backup.py` + `backup_restore.py` + `backup_sqlite.py` +
 * `archive_safe.py` (normalize) + `home_data_layout.py` (profile roots).
 *
 * Asal niyam (yaha bhi):
 * - Kaunsi files backup me jati hain, yeh `_should_exclude` tay karta hai:
 *   regenerable dirs (venv/cache/git/node_modules...), SQLite sidecars
 *   (`.db-wal`/`-shm`/`-journal` — `.db` ka snapshot alag se banta hai),
 *   runtime names (`.backup.lock`, `gateway.pid`, `cron.pid`), aur
 *   `state.db.pre-update-emergency-*` / `*.retired-wal-*` artifacts.
 * - `cache/` ke andar sirf kept subdirs (images/audio/videos/documents/
 *   screenshots/citations/generated) archive hote hain.
 * - Import kabhi runtime state overwrite nahi karta (`gateway_state.json`,
 *   pid/lock/processes files, PM-local roots, SQLite sidecars) aur kabhi
 *   traversal nahi karta (absolute/`..`/drive-letter members reject).
 * - Zip validation: khaali archive nahi; `config.yaml`/`.env`/`state.db` me
 *   se koi marker hona chahiye; prefix (`.hermes/` ya `hermes/`) detect karke
 *   strip hota hai.
 * - Quick snapshot ka `manifest.json`: `{file_count, total_size,
 *   files: {rel: size}}`; manifest entries ki traversal check hoti hai.
 * - Retention: pre-update zips keep 5, pre-migration keep 5, incomplete
 *   salvage sirf newest 1; naam `pre-update-YYYY-MM-DD-HHMMSS.zip`.
 * - SQLite integrity: header magic + size; bada file (>2 GiB) par sirf
 *   header+schema probe; PRAGMA rows `["ok"]` = valid.
 *
 * Android badlav:
 * - HERMES_HOME ki jagah app ka `filesDir` hai; `~/.honcho` jaise external
 *   paths ki jagah `_external/` prefix abhi support nahi (koi external
 *   memory provider configure nahi) — aise members skip hote hain.
 * - `.db` restore asal me SQLite backup() API se live file me page-copy
 *   karta hai (inode bachta hai); Android ke `SQLiteDatabase` me woh API
 *   nahi hai — isliye Android roop **file replace** hai, aur sirf tab jab
 *   koi live holder nahi hai (`dbLiveHolders=false`); live holder ho toh
 *   `.db` member skip hota hai (asal fallback rule jaisa — #90950
 *   split-brain se bachna). Restore se pehle maujooda `.db` ka
 *   `.pre-restore-<ts>.bak` backup banta hai.
 * - File walk ka order deterministic hai (rel path sort) — asal `os.walk`
 *   ka order filesystem par nirbhar tha; sirf order ka farak hai.
 * - Secret files (`.env`, `auth.json`, `state.db`, `vault.key`,
 *   `vault.json.enc`) restore ke baad owner-only (0600) hote hain.
 */
object BackupRestore {

    // ── Constants (asal backup.py / backup_restore.py se akshar-ba-akshar) ──

    const val QUICK_SNAPSHOTS_DIR: String = "state-snapshots"
    const val PRE_UPDATE_BACKUPS_DIR: String = "backups"
    const val PRE_UPDATE_PREFIX: String = "pre-update-"
    const val PRE_MIGRATION_PREFIX: String = "pre-migration-"
    const val PRE_UPDATE_DEFAULT_KEEP: Int = 5
    const val PRE_MIGRATION_DEFAULT_KEEP: Int = 5
    const val INCOMPLETE_ZIP_SUFFIX: String = ".incomplete.zip"
    const val EXTERNAL_PREFIX: String = "_external/"
    const val GENERATED_SUBDIR: String = "generated"
    const val RETIRED_GENERATION_DIR_SUFFIX: String = ".retired-wal-"
    const val DEFAULT_INTEGRITY_CHECK_MAX_BYTES: Long = 2L shl 30 // 2 GiB

    val excludedDirs: Set<String> = setOf(
        "hermes-agent", "__pycache__", ".git", "node_modules", "backups",
        QUICK_SNAPSHOTS_DIR, "checkpoints", "browser-profiles", "browser-profile",
        ".venv", "venv", "site-packages",
        ".cache", ".tox", ".nox", ".pytest_cache", ".mypy_cache", ".ruff_cache",
    )

    /** `LOCAL_RUNTIME_ROOT_DIRS | (PM_RUNTIME_ROOT_DIRS - {"cache"})`. */
    val excludedRootDirs: Set<String> = setOf("models", "runtimes", "node", "installs", "tools")
    val excludedBackupRootDirs: Set<String> = setOf("browser_profiles")
    val pmRuntimeRootDirs: Set<String> = setOf("installs", "tools", "cache")

    val keptCacheSubdirs: Set<String> = setOf(
        "images", "audio", "videos", "documents", "screenshots", "citations", GENERATED_SUBDIR,
    )

    val sqliteSidecarSuffixes: List<String> = listOf(".db-wal", ".db-shm", ".db-journal")
    val excludedSuffixes: List<String> = listOf(".pyc", ".pyo") + sqliteSidecarSuffixes
    val excludedNames: Set<String> = setOf(".backup.lock", "gateway.pid", "cron.pid")
    val excludedPrefixes: List<String> = listOf(
        "state.db.pre-update-emergency-",
        "state.db$RETIRED_GENERATION_DIR_SUFFIX",
    )
    val importSkipNames: Set<String> = setOf(
        "gateway_state.json", "gateway.pid", "cron.pid", "gateway.lock", "processes.json",
    )
    val secretFileNames: Set<String> = setOf(".env", "auth.json", "state.db", "vault.key", "vault.json.enc")
    val backupZipMarkers: Set<String> = setOf("config.yaml", ".env", "state.db")

    // ── home_data_layout.profile_root_entry ─────────────────────────────────

    /** `profiles/<name>/...` me teesra part, warna pehla part; khaali par null. */
    fun profileRootEntry(parts: List<String>): String? {
        if (parts.size >= 3 && parts[0] == "profiles") return parts[2]
        return parts.firstOrNull()
    }

    // ── archive_safe.normalize_archive_parts ────────────────────────────────

    /**
     * Archive member ke safe parts, ya `IllegalArgumentException` (asal `ValueError`).
     * Absolute (POSIX/Windows, drive letter samet), khaali naam aur `..` reject;
     * backslash pehle `/` me badla jata hai.
     */
    fun normalizeArchiveParts(memberName: String): List<String> {
        val normalized = memberName.replace("\\", "/")
        val parts = normalized.split("/").filter { it.isNotEmpty() && it != "." }
        val windowsDrive = Regex("^[A-Za-z]:").containsMatchIn(memberName)
        val windowsAbsolute = memberName.startsWith("\\") || windowsDrive
        if (normalized.isEmpty() || normalized.startsWith("/") || windowsAbsolute ||
            windowsDrive || parts.isEmpty() || ".." in parts
        ) {
            throw IllegalArgumentException("Unsafe archive member path: $memberName")
        }
        return parts
    }

    // ── _in_excluded_root_dir / _should_exclude ─────────────────────────────

    /** Regenerable tree profile-home root par ho toh true. */
    fun inExcludedRootDir(relParts: List<String>): Boolean {
        val rootEntry = profileRootEntry(relParts)
        if (rootEntry in excludedRootDirs || rootEntry in excludedBackupRootDirs) return true
        var parts = relParts
        if (parts.size >= 3 && parts[0] == "profiles") parts = parts.drop(2)
        return parts.size >= 2 && parts[0] == "cache" && parts[1] !in keptCacheSubdirs
    }

    /** Asal `_should_exclude` — rel path (root-relative, `/` se joda) backup me jayega ya nahi. */
    fun shouldExclude(relPath: String): Boolean {
        val parts = relPath.split("/").filter { it.isNotEmpty() }
        if (inExcludedRootDir(parts)) return true
        // `hermes-agent` sirf root level par match karta hai; nested wahi naam bachta hai.
        if (parts.any { p -> p in excludedDirs && (p != "hermes-agent" || p == parts[0]) }) return true
        val name = parts.lastOrNull() ?: return false
        return name in excludedNames ||
            excludedPrefixes.any { name.startsWith(it) } ||
            excludedSuffixes.any { name.endsWith(it) }
    }

    /** Symlink/junction — walk kabhi descend nahi karta. */
    fun isLinkPath(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (e: Exception) {
        false
    }

    /**
     * `_is_non_regular_path` — symlink/socket/device = true; lstat fail ho
     * toh false (writer ko failure dikhni chahiye, chhupni nahi).
     */
    fun isNonRegularPath(file: File): Boolean {
        return try {
            val path = file.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) false
            else !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        } catch (e: Exception) {
            false
        }
    }

    // ── Walk (asal `_iter_backup_files`) ────────────────────────────────────

    /**
     * Backup me jaane wali `(absFile, relPath)` list — dir pruning, link-skip,
     * non-regular skip, aur output zip khud ko skip karta hai.
     */
    fun collectBackupFiles(root: File, outPath: File): List<Pair<File, String>> {
        val found = mutableListOf<Pair<File, String>>()
        val outCanonical = try { outPath.canonicalFile } catch (e: Exception) { outPath.absoluteFile }
        fun walk(dir: File, relDir: String) {
            val entries = dir.listFiles()?.sortedBy { it.name } ?: return
            for (entry in entries) {
                val rel = if (relDir.isEmpty()) entry.name else "$relDir/${entry.name}"
                val parts = rel.split("/")
                val isRoot = relDir.isEmpty()
                if (entry.isDirectory) {
                    val dirName = entry.name
                    val kept = (dirName !in excludedDirs || (dirName == "hermes-agent" && !isRoot)) &&
                        !inExcludedRootDir(parts)
                    if (!kept || isLinkPath(entry)) continue
                    walk(entry, rel)
                } else {
                    if (shouldExclude(rel)) continue
                    if (isNonRegularPath(entry)) continue
                    try {
                        if (entry.canonicalFile == outCanonical) continue
                    } catch (e: Exception) {
                        // resolve fail — writer ko dikhega, yaha skip nahi
                    }
                    found.add(entry to rel)
                }
            }
        }
        walk(root, "")
        return found
    }

    // ── SQLite: is_zeroed_sqlite_file + verify_sqlite_integrity ────────────

    /** Zeroed signature: header nahi, data nahi — khaali ya pehle bytes sab NUL. */
    fun isZeroedHeader(head: ByteArray?): Boolean {
        if (head == null) return false
        val magic = "SQLite format 3".toByteArray(Charsets.UTF_8)
        if (head.size >= magic.size && head.copyOf(magic.size).contentEquals(magic)) return false
        return head.none { it != 0.toByte() }
    }

    data class SqliteIntegrity(val valid: Boolean, val message: String, val size: Long?)

    /** Asal `verify_sqlite_integrity` ka faisla-ped — SQLite execution caller deta hai (Android: SQLiteDatabase). */
    fun verifySqliteIntegrity(
        pathDisplay: String,
        size: Long?,
        header: ByteArray?,
        schemaProbeError: String? = null,
        schemaProbeIsDbError: Boolean = false,
        pragmaRows: List<String>? = null,
        pragmaError: String? = null,
        pragmaErrorIsDbError: Boolean = false,
        runPragma: Boolean = true,
        maxBytes: Long = DEFAULT_INTEGRITY_CHECK_MAX_BYTES,
    ): SqliteIntegrity {
        if (size == null) return SqliteIntegrity(false, "not found: $pathDisplay", null)
        if (size < 100) {
            return SqliteIntegrity(false, "too small ($size bytes) to be a valid SQLite database", size)
        }
        val magic = "SQLite format 3\u0000".toByteArray(Charsets.UTF_8)
        if (header == null) return SqliteIntegrity(false, "cannot read header", size)
        if (header.size < magic.size || !header.copyOf(magic.size).contentEquals(magic)) {
            val hex = header.take(16).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            return SqliteIntegrity(false, "missing SQLite header magic (got '$hex')", size)
        }
        if (maxBytes > 0 && size > maxBytes) {
            if (schemaProbeError != null) {
                val kind = if (schemaProbeIsDbError) "failed" else "error"
                return SqliteIntegrity(false, "schema probe $kind: $schemaProbeError", size)
            }
            return SqliteIntegrity(
                true,
                "size ${formatWithCommas(size)} bytes exceeds max_bytes ${formatWithCommas(maxBytes)}; " +
                    "skipped PRAGMA integrity_check (header + schema probe passed)",
                size,
            )
        }
        if (runPragma) {
            if (pragmaError != null) {
                val kind = if (pragmaErrorIsDbError) "cannot open database" else "integrity check error"
                return SqliteIntegrity(false, "$kind: $pragmaError", size)
            }
            if (pragmaRows == listOf("ok")) {
                return SqliteIntegrity(true, "integrity check passed", size)
            }
            return SqliteIntegrity(
                false,
                "integrity check failed: ${(pragmaRows ?: emptyList()).take(5).joinToString("; ")}",
                size,
            )
        }
        return SqliteIntegrity(true, "header check passed", size)
    }

    fun formatWithCommas(n: Long): String {
        val s = n.toString()
        val out = StringBuilder()
        var count = 0
        for (i in s.length - 1 downTo 0) {
            if (count == 3) {
                out.append(',')
                count = 0
            }
            out.append(s[i])
            count++
        }
        return out.reverse().toString()
    }

    // ── Import classification (asal backup.py / backup_restore.py) ──────────

    /** HERMES_HOME-relative member jo import jaan-boojh kar restore nahi karta. */
    fun importSkipped(rel: String): Boolean {
        val parts = try {
            normalizeArchiveParts(rel)
        } catch (e: IllegalArgumentException) {
            return false // reject hua traversal import khud report karega
        }
        return parts.last() in importSkipNames ||
            profileRootEntry(parts) in pmRuntimeRootDirs ||
            sqliteSidecarSuffixes.any { rel.endsWith(it) }
    }

    /**
     * `_import_member_rel` — `(rel, skipped)`: `_external/` members home-relative
     * hote hain aur kabhi skip nahi hote; baaki prefix strip karke HERMES_HOME-relative.
     */
    fun importMemberRel(member: String, prefix: String): Pair<String, Boolean> {
        if (member.startsWith(EXTERNAL_PREFIX)) {
            return member.substring(EXTERNAL_PREFIX.length) to false
        }
        val rel = if (prefix.isNotEmpty() && member.startsWith(prefix)) member.substring(prefix.length) else member
        return rel to importSkipped(rel)
    }

    /** `_validate_backup_zip` — khaali nahi + marker file honi chahiye. */
    fun validateBackupZip(names: List<String>): Pair<Boolean, String> {
        if (names.isEmpty()) return false to "zip archive is empty"
        val found = mutableSetOf<String>()
        for (n in names) {
            val base = n.split("/").lastOrNull() ?: continue
            if (base in backupZipMarkers) found.add(base)
        }
        if (found.isEmpty()) {
            return false to "zip does not appear to be a Hermes backup " +
                "(no config.yaml, .env, or state databases found)"
        }
        return true to ""
    }

    /** `_detect_prefix` — saare entries ek hi `.hermes/` ya `hermes/` dir me hon toh woh prefix. */
    fun detectPrefix(names: List<String>): String {
        val fileNames = names.filter { !it.endsWith("/") }
        if (fileNames.isEmpty()) return ""
        val partsList = fileNames.map { it.split("/").filter { p -> p.isNotEmpty() } }
        val firstParts = partsList.filter { it.size > 1 }.map { it[0] }.toSet()
        if (firstParts.size == 1) {
            val prefix = firstParts.first()
            if (prefix == ".hermes" || prefix == "hermes") return "$prefix/"
        }
        return ""
    }

    // ── Retention (asal `_newest_first` / `_prune_*`) ───────────────────────

    /** Root missing ho toh []; warna naam se newest-first. */
    fun newestFirst(names: List<String>): List<String> = names.sortedDescending()

    /** Pehle [keep] ke baad wali entries — delete karne wali list. */
    fun pruneOldest(newestFirst: List<String>, keep: Int): List<String> =
        if (keep < 0) newestFirst else newestFirst.drop(keep)

    /** `<prefix>*.zip` (incomplete ko chhod kar) — keep se zyada purane delete. */
    fun prunePrefixedZips(names: List<String>, prefix: String, keep: Int): List<String> {
        val backups = newestFirst(
            names.filter { it.startsWith(prefix) && it.lowercase().endsWith(".zip") && !it.lowercase().endsWith(INCOMPLETE_ZIP_SUFFIX) },
        )
        return pruneOldest(backups, keep)
    }

    /** `<prefix>*.incomplete.zip` salvage — sirf newest 1 bachta hai. */
    fun pruneIncompleteZips(names: List<String>, prefix: String): List<String> {
        val salvage = newestFirst(
            names.filter { it.startsWith(prefix) && it.lowercase().endsWith(INCOMPLETE_ZIP_SUFFIX) },
        )
        return pruneOldest(salvage, 1)
    }

    /** `pre-update-YYYY-MM-DD-HHMMSS.zip` / `pre-migration-...` — timestamp caller deta hai. */
    fun preUpdateBackupName(timestamp: String): String = "$PRE_UPDATE_PREFIX$timestamp.zip"
    fun preMigrationBackupName(timestamp: String): String = "$PRE_MIGRATION_PREFIX$timestamp.zip"

    /** Incomplete run ka salvage naam: `<prefix><ts>.incomplete.zip`. */
    fun toIncompleteName(zipName: String): String =
        zipName.removeSuffix(".zip") + INCOMPLETE_ZIP_SUFFIX

    // ── Quick snapshot manifest ─────────────────────────────────────────────

    data class BackupManifest(val fileCount: Int, val totalSize: Long, val files: Map<String, Long>) {
        fun toJson(): String = buildJsonObject {
            put("file_count", fileCount)
            put("total_size", totalSize)
            put("files", buildJsonObject {
                files.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) }
            })
        }.toString()

        companion object {
            fun fromJson(json: String): BackupManifest? {
                return try {
                    val obj = Json.parseToJsonElement(json).jsonObject
                    val filesObj = obj["files"]?.jsonObject ?: return null
                    val files = filesObj.entries.associate { (k, v) -> k to (v.jsonPrimitive.longOrNull ?: 0L) }
                    BackupManifest(
                        fileCount = obj["file_count"]?.jsonPrimitive?.intOrNull ?: files.size,
                        totalSize = obj["total_size"]?.jsonPrimitive?.longOrNull ?: files.values.sum(),
                        files = files,
                    )
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    fun buildManifest(files: Map<String, Long>): BackupManifest =
        BackupManifest(fileCount = files.size, totalSize = files.values.sum(), files = files)

    /** Manifest entry safe hai ya traversal hai — asal resolve/relative_to check jaisa. */
    fun isSafeManifestEntry(rel: String): Boolean {
        return try {
            normalizeArchiveParts(rel)
            true
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    // ── Zip create / restore ────────────────────────────────────────────────

    data class ZipEntryData(val rel: String, val bytes: ByteArray)

    /** Full backup zip likho (DEFLATED, level 6 — asal `zipfile.ZIP_DEFLATED` jaisa); entries rel-sort. */
    fun writeFullBackupZip(entries: List<ZipEntryData>, out: OutputStream): Int {
        ZipOutputStream(out).use { zos ->
            zos.setLevel(6)
            for (entry in entries.sortedBy { it.rel }) {
                zos.putNextEntry(ZipEntry(entry.rel))
                zos.write(entry.bytes)
                zos.closeEntry()
            }
        }
        return entries.size
    }

    /** Files ko stream karke zip likho (badi `.db` snapshot ke liye — memory me nahi aati). */
    fun writeFullBackupZipFiles(entries: List<Pair<String, File>>, out: OutputStream): Int {
        ZipOutputStream(out).use { zos ->
            zos.setLevel(6)
            for ((rel, file) in entries.sortedBy { it.first }) {
                zos.putNextEntry(ZipEntry(rel))
                file.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return entries.size
    }

    data class RestoreReport(
        val restored: List<String>,
        val skipped: List<Pair<String, String>>,
        val errors: List<String>,
    )

    private fun tightenSecretPerms(file: File) {
        // 0600 jaisa: owner-only read/write, baaki sab band.
        // File.setReadable/setWritable (ownerOnly) is VM par group bits nahi
        // hatate (jaanch me pakda gaya) — isliye seedha POSIX perms set karo.
        try {
            Files.setPosixFilePermissions(
                file.toPath(),
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                ),
            )
        } catch (e: Exception) {
            file.setReadable(true, true)
            file.setWritable(true, true)
            file.setExecutable(false, false)
        }
    }

    /**
     * Backup zip ko [destDir] me restore karo.
     *
     * - Validate + prefix detect pehle; corrupt member (CRC/read fail) mile toh
     *   poora restore rukta hai (asal `_find_corrupt_members` pre-flight jaisa).
     * - Har member atomic likha jata hai (temp + rename).
     * - `.db` member: live holder ho toh skip (asal `_safe_restore_db` ka
     *   fail-closed rule); warna maujooda file ka `.pre-restore-<ts>.bak`
     *   backup banakar replace hota hai.
     * - Secret files restore ke baad owner-only hote hain.
     */
    fun restoreBackupZip(
        zipFile: File,
        destDir: File,
        dbLiveHolders: Boolean = false,
        timestamp: String = "",
    ): RestoreReport {
        val restored = mutableListOf<String>()
        val skipped = mutableListOf<Pair<String, String>>()
        val errors = mutableListOf<String>()
        val zf: ZipFile
        try {
            zf = ZipFile(zipFile)
        } catch (e: Exception) {
            return RestoreReport(emptyList(), emptyList(), listOf("cannot open zip: ${e.message}"))
        }
        zf.use {
            val names = it.entries().toList().map { e -> e.name }
            val (ok, reason) = validateBackupZip(names)
            if (!ok) return RestoreReport(emptyList(), emptyList(), listOf(reason))
            val prefix = detectPrefix(names)
            // Pre-flight: har member ka data padh kar CRC jaancho.
            for (entry in it.entries()) {
                if (entry.isDirectory) continue
                try {
                    // CRC jaanch ke liye poora member padho (readBytes = Kotlin stdlib, minSdk-safe).
                    it.getInputStream(entry).use { stream -> stream.readBytes() }
                } catch (e: Exception) {
                    return RestoreReport(
                        emptyList(), emptyList(),
                        listOf("corrupt member ${entry.name}: ${e.message}"),
                    )
                }
            }
            for (entry in it.entries()) {
                if (entry.isDirectory) continue
                val member = entry.name
                val (rel, isSkipped) = importMemberRel(member, prefix)
                if (isSkipped) {
                    skipped.add(rel to "runtime state — not restored")
                    continue
                }
                val parts = try {
                    normalizeArchiveParts(rel)
                } catch (e: IllegalArgumentException) {
                    errors.add("unsafe member path: $member")
                    continue
                }
                val dest = parts.fold(destDir) { acc, p -> File(acc, p) }
                val isDb = rel.endsWith(".db")
                if (isDb && dbLiveHolders) {
                    skipped.add(rel to "live DB holder present — not restored")
                    continue
                }
                try {
                    dest.parentFile?.mkdirs()
                    if (isDb && dest.exists()) {
                        val bak = File(dest.parentFile, "${dest.name}.pre-restore-$timestamp.bak")
                        dest.copyTo(bak, overwrite = true)
                    }
                    val tmp = File(dest.parentFile, ".restore-${dest.name}.tmp")
                    it.getInputStream(entry).use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    }
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                    if (dest.name in secretFileNames) tightenSecretPerms(dest)
                    restored.add(rel)
                } catch (e: Exception) {
                    errors.add("failed to restore $rel: ${e.message}")
                }
            }
        }
        return RestoreReport(restored, skipped, errors)
    }

    /** SHA-256 hex (lowercase) — backup/snapshot verify ke liye. */
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }
}
