package com.hermes.agent.skills

import com.hermes.agent.config.HermesConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Tar.gz (ustar) padhna/likhna — curator backup aur ledger ke
 * complete-package fill ke liye। JVM ke stdlib me tar nahi
 * hai, isliye yaha chhota sa ustar reader/writer hai: aam
 * entries, GNU longname (`L`) aur PAX `path` override padh
 * leta hai (Python `tarfile` ke bane tar bhi), aur likhte
 * samay lambe naamo ke liye `L` entry khud jod deta hai।
 * Reader sirf FILES lautata hai (naam → bytes); directory
 * entries chhod di jati hain।
 */
internal object CuratorTarIO {

    private const val BLOCK = 512

    fun readTarGz(archive: File): LinkedHashMap<String, ByteArray> {
        val raw = GZIPInputStream(archive.inputStream().buffered()).use { it.readBytes() }
        val out = LinkedHashMap<String, ByteArray>()
        var offset = 0
        var longName: String? = null
        var paxPath: String? = null
        while (offset + BLOCK <= raw.size) {
            val header = raw.copyOfRange(offset, offset + BLOCK)
            if (header.all { it == 0.toByte() }) break
            val nameField = readString(header, 0, 100)
            val size = readOctal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val prefix = readString(header, 345, 155)
            var name = if (prefix.isNotEmpty()) "$prefix/$nameField" else nameField
            val dataStart = offset + BLOCK
            val data = if (size > 0) raw.copyOfRange(dataStart, minOf(raw.size, dataStart + size.toInt())) else ByteArray(0)
            when (type) {
                'L' -> longName = data.toString(Charsets.UTF_8).trimEnd('\u0000')
                'x' -> paxPath = parsePaxPath(data) ?: paxPath
                'g' -> Unit // global PAX header — data phenk do
                '5' -> Unit // directory entry
                else -> {
                    val effective = paxPath ?: longName ?: name
                    if (type == '0' || type == '\u0000') out[effective] = data
                    longName = null
                    paxPath = null
                }
            }
            if (type == '5' || type == 'g') {
                // directory/global entries ke baad bhi pending naam saaf nahi hote
                // (asal tar me aisi entries naam nahi le jati)
            }
            offset = dataStart + ((size + BLOCK - 1) / BLOCK * BLOCK).toInt()
        }
        return out
    }

    /** Entries (arcname POSIX, file) ko kram me likho — gzip ke andar ustar। */
    fun writeTarGz(dest: File, entries: List<Pair<String, File>>) {
        val buffer = ByteArrayOutputStream()
        for ((arcname, file) in entries) {
            val data = file.readBytes()
            if (arcname.toByteArray(Charsets.UTF_8).size > 100) {
                writeEntry(buffer, "././@LongLink", 'L', arcname.toByteArray(Charsets.UTF_8), 0L)
            }
            writeEntry(buffer, arcname, '0', data, file.lastModified() / 1000)
        }
        buffer.write(ByteArray(BLOCK * 2))
        GZIPOutputStream(dest.outputStream().buffered()).use { it.write(buffer.toByteArray()) }
    }

    private fun writeEntry(out: ByteArrayOutputStream, name: String, type: Char, data: ByteArray, mtimeSeconds: Long) {
        val header = ByteArray(BLOCK)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val truncated = if (nameBytes.size > 100) nameBytes.copyOf(100) else nameBytes
        truncated.copyInto(header, 0)
        writeOctal(header, 100, 8, 420) // 0644
        writeOctal(header, 108, 8, 0)
        writeOctal(header, 116, 8, 0)
        writeOctal(header, 124, 12, data.size.toLong())
        writeOctal(header, 136, 12, mtimeSeconds)
        header[156] = type.code.toByte()
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(header, 263)
        // Checksum: chksum field ko spaces maan kar jodo, phir octal me likho।
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        var sum = 0
        for (b in header) sum += b.toInt() and 0xFF
        val chk = java.lang.String.format("%06o\u0000 ", sum)
        chk.toByteArray(Charsets.US_ASCII).copyInto(header, 148)
        out.write(header)
        out.write(data)
        val pad = (BLOCK - (data.size % BLOCK)) % BLOCK
        if (pad > 0) out.write(ByteArray(pad))
    }

    private fun writeOctal(header: ByteArray, offset: Int, length: Int, value: Long) {
        val s = java.lang.String.format("%0${length - 1}o\u0000", value)
        s.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
    }

    private fun readString(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && header[end] != 0.toByte()) end++
        return header.copyOfRange(offset, end).toString(Charsets.UTF_8)
    }

    private fun readOctal(header: ByteArray, offset: Int, length: Int): Long {
        val s = readString(header, offset, length).trim().trim('\u0000').trim()
        if (s.isEmpty()) return 0
        // Base-256 (binary) size Python ke bade tar me aam nahi; octal hi kaafi hai।
        return s.toLongOrNull(8) ?: 0
    }

    private fun parsePaxPath(data: ByteArray): String? {
        // Records: "<len> <key>=<value>\n" — sirf `path` chahiye।
        var i = 0
        val text = data.toString(Charsets.UTF_8)
        while (i < text.length) {
            val space = text.indexOf(' ', i)
            if (space < 0) break
            val len = text.substring(i, space).toIntOrNull() ?: break
            if (len <= 0 || i + len > text.length) break
            val record = text.substring(space + 1, i + len).trimEnd('\n')
            if (record.startsWith("path=")) return record.substring(5)
            i += len
        }
        return null
    }
}

/**
 * Curator snapshot + rollback — asal `agent/curator_backup.py`
 * ka Android roop।
 *
 * Koi mutating curator pass chale, usse pehle poora skills
 * folder `skills/.curator_backups/<utc-iso>/` ke andar tar.gz
 * ho jata hai, saath me `manifest.json`। Rollback pehle
 * MAUJOODA tree ka safety snapshot leta hai (rollback khud
 * bhi undo ho sakta hai), phir chune hue snapshot ko jagah
 * par khol deta hai। Bahar rakha gaya: `.curator_backups/`,
 * `.hub/` (hub ka apna), `.git/`, `.locks/`, `.archive/` aur
 * `.curator_ledger.jsonl` — archive aur ledger ko purani
 * nakal se badalna unki entries/skills khota hai, isiliye
 * dono snapshot se bhi bahar hain aur rollback se bhi।
 * Har snapshot ke saath `cron/jobs.json` ki nakal
 * `cron-jobs.json` bankar jati hai: consolidation pass cron
 * ke `skills`/`skill` sandarbh badalta hai, isliye rollback
 * sirf wohi do field lautata hai — baaki live state hai।
 *
 * Farak: cron link restore asal me `cron.jobs` ke lock ke
 * andar hota hai; yaha jobs.json ki raw JSON tree par sirf
 * wahi do field badalte hain (CronStore apni Mutex rakhta
 * hai — yeh raasta best-effort hai, asal ki tarah kabhi
 * rollback ko fail nahi karta)।
 */
class SkillCuratorBackup(
    private val skillsRoot: File,
    private val homeRoot: File,
    private val config: HermesConfig? = null,
    private val logger: (String) -> Unit = {}
) {

    // ------------------------------------------------------------------
    // Config
    // ------------------------------------------------------------------

    /** Default ON — backup ka poora matlab hi safety-by-default hai (asal `is_enabled`)। */
    fun isEnabled(): Boolean = config?.getBoolean("curator.backup.enabled", true) ?: true

    /** Kitne snapshot rakhe jayein (asal `get_keep`, default 2, kam se kam 1)।
     */
    fun getKeep(): Int {
        val raw = config?.getLong("curator.backup.keep", DEFAULT_KEEP.toLong()) ?: DEFAULT_KEEP.toLong()
        return maxOf(1L, raw).toInt()
    }

    // ------------------------------------------------------------------
    // Snapshot
    // ------------------------------------------------------------------

    /**
     * Skills folder ka tar.gz snapshot banao aur purane
     * ghatao; snapshot dir lautao, ya skip par null (disabled,
     * skills dir na ho, IO galti) — asal `snapshot_skills`।
     * [protectIds] prune se bache rehte hain (rollback apne
     * nishane ko bachata hai)।
     */
    fun snapshotSkills(reason: String = "manual", protectIds: Set<String> = emptySet()): File? {
        if (!isEnabled()) {
            logger("Curator backup disabled by config; skipping snapshot")
            return null
        }
        val backups = backupsDir()
        if (!skillsRoot.exists()) {
            logger("No skills directory — nothing to back up")
            return null
        }
        if (!mkdirs(backups)) return null
        val baseId = utcId()
        var snapId = baseId
        var n = 0
        while (File(backups, snapId).exists()) {
            n++
            snapId = "%s-%02d".format(baseId, n)
        }
        val dest = File(backups, snapId)
        if (!mkdirs(dest, existOk = false)) return null
        val archive = File(dest, ARCHIVE_NAME)
        try {
            CuratorTarIO.writeTarGz(archive, collectEntries())
            val cronInfo = backupCronJobsInto(dest)
            writeManifest(dest, reason, archive, countSkillFiles(skillsRoot), cronInfo)
        } catch (e: Exception) {
            logger("Curator snapshot failed: $e")
            dest.deleteRecursively()
            return null
        }
        // Abhi bana snapshot apne hi prune ka shikaar kabhi na bane।
        pruneOld(keep = getKeep(), protect = protectIds + snapId)
        logger("Curator snapshot created: $snapId ($reason)")
        return dest
    }

    /** Bina naya snapshot liye `curator.backup.keep` lagao (asal `prune_old_snapshots`)। */
    fun pruneOldSnapshots(): List<String> = pruneOld(keep = getKeep())

    /**
     * Sabse naye *keep* ke aage ke aam snapshot hatao; hate
     * hue ids lautao (asal `_prune_old`)। [protect] wale kabhi
     * nahi hat-te। Atke hue `.rollback-staging-*` dir (crash
     * hua rollback) har baar saaf hote hain;
     * `.rollback-unrestored-*` jaan-boojh kar rehta hai।
     */
    fun pruneOld(keep: Int, protect: Set<String> = emptySet()): List<String> {
        val backups = backupsDir()
        if (!backups.exists()) return emptyList()
        val dirs = backups.listFiles().orEmpty().filter { it.isDirectory }
        val entries = dirs.filter { SkillLedger.BACKUP_ID_REGEX.matches(it.name) }
            .sortedByDescending { it.name }
        val doomed = ArrayList<Pair<File, String>>()
        for (p in entries.drop(keep)) {
            if (p.name !in protect) doomed += p to "prune"
        }
        for (p in dirs) {
            if (p.name.startsWith(STAGING_PREFIX)) doomed += p to "clean stale staging dir"
        }
        val deleted = ArrayList<String>()
        for ((path, what) in doomed) {
            try {
                path.deleteRecursively()
                if (what == "prune") deleted += path.name
            } catch (e: Exception) {
                logger("Failed to $what ${path.absolutePath}: $e")
            }
        }
        return deleted
    }

    // ------------------------------------------------------------------
    // List
    // ------------------------------------------------------------------

    /** Saare restorable snapshots (manifest), naye se purane (asal `list_backups`)। */
    fun listBackups(): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        for (child in restorableSnapshots()) {
            val mf = LinkedHashMap<String, JsonElement>()
            mf["id"] = JsonPrimitive(child.name)
            mf["path"] = JsonPrimitive(child.absolutePath)
            for ((k, v) in readManifest(child)) mf[k] = v
            if ("archive_bytes" !in mf) {
                val bytes = try {
                    File(child, ARCHIVE_NAME).length()
                } catch (e: Exception) {
                    0L
                }
                mf["archive_bytes"] = JsonPrimitive(bytes)
            }
            out += JsonObject(mf)
        }
        return out
    }

    /** Snapshot ki manifest; na mile/kharab ho toh khaali (asal `_read_manifest`)। */
    fun readManifest(snapDir: File): JsonObject {
        return try {
            json.parseToJsonElement(File(snapDir, "manifest.json").readText(Charsets.UTF_8)) as? JsonObject
                ?: JsonObject(emptyMap())
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
    }

    /** CLI ke liye maanav-saar (asal `summarize_backups`)। */
    fun summarizeBackups(): String {
        val rows = listBackups()
        if (rows.isEmpty()) return "No curator snapshots yet."
        val header = "${"id".padEnd(24)}  ${"reason".padEnd(40)}  ${"skills".padStart(6)}  ${"size".padStart(8)}"
        val lines = ArrayList<String>()
        lines += header
        lines += "─".repeat(header.length)
        for (r in rows) {
            val id = (r["id"] as? JsonPrimitive)?.content ?: "?"
            val reason = ((r["reason"] as? JsonPrimitive)?.content ?: "?").take(40)
            val skills = (r["skill_files"] as? JsonPrimitive)?.content ?: "0"
            val size = formatBytes(((r["archive_bytes"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L))
            lines += "${id.padEnd(24)}  ${reason.padEnd(40)}  ${skills.padStart(6)}  ${size.padStart(8)}"
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Rollback
    // ------------------------------------------------------------------

    /**
     * Skills folder ko snapshot se wapas lao (spasht id ya
     * sabse naya) — asal `rollback`: pehle maujooda tree ka
     * safety snapshot; maujooda upari entries ko staging me
     * rakho; tar kholo; fail par staged entries wapas।
     *
     * @return (safal?, sandesh, snapshot dir?)
     */
    suspend fun rollback(backupId: String? = null): Triple<Boolean, String, File?> {
        val target = resolveBackup(backupId)
            ?: return Triple(
                false,
                "no matching backup found" + (if (backupId != null) " for id '$backupId'" else "") +
                    " (use `hermes curator rollback --list` to see available snapshots)",
                null
            )
        val archive = File(target, ARCHIVE_NAME)
        if (!archive.exists()) {
            return Triple(false, "snapshot ${target.name} has no skills.tar.gz — corrupted?", null)
        }
        val backups = backupsDir()
        try {
            backups.mkdirs() // skillsRoot bhi saath ban jata hai
        } catch (e: Exception) {
            return Triple(false, "failed to create backups dir: ${e.message}", null)
        }
        // Safety snapshot PEHLE; fail ho toh roko — warna fail
        // extract user ko bina skills ke chhod sakta hai।
        // Nishana uske prune se surakshit rahe।
        val safetySnapshot = try {
            snapshotSkills(reason = "pre-rollback to ${target.name}", protectIds = setOf(target.name))
        } catch (e: Exception) {
            return Triple(false, "pre-rollback safety snapshot failed: ${e.message}", null)
        }
        if (safetySnapshot == null) {
            return Triple(
                false,
                "pre-rollback safety snapshot failed; backups may be disabled or unavailable, " +
                    "and current skills were not changed",
                null
            )
        }
        val staged = File(backups, "$STAGING_PREFIX${utcId()}")
        try {
            if (!staged.mkdirs() || !staged.isDirectory) throw java.io.IOException("mkdir failed")
        } catch (e: Exception) {
            return Triple(false, "failed to create staging dir: ${e.message}", null)
        }
        val moved = ArrayList<Pair<File, File>>()
        try {
            for (entry in skillsRoot.listFiles().orEmpty()) {
                if (entry.name !in EXCLUDE_TOP_LEVEL) {
                    val dest = File(staged, entry.name)
                    moveEntry(entry, dest)
                    moved += entry to dest
                }
            }
        } catch (e: Exception) {
            val unrestored = unstage(moved)
            if (unrestored.isNotEmpty()) {
                return retainStaging(staged, unrestored, "failed to stage current skills: ${e.message}")
            }
            staged.deleteRecursively()
            return Triple(false, "failed to stage current skills: ${e.message}", null)
        }
        try {
            val members = CuratorTarIO.readTarGz(archive)
            for (name in members.keys) {
                if (name.startsWith("/") || name.split('/').contains("..")) {
                    throw IllegalStateException("refusing to extract unsafe path: $name")
                }
            }
            for ((name, data) in members) {
                val dest = File(skillsRoot, name)
                dest.parentFile?.mkdirs()
                dest.writeBytes(data)
            }
        } catch (e: Exception) {
            // Aadha extract un entries ko chhod sakta hai jo
            // asal tree me kabhi thi hi nahi; unhe pehle girao,
            // warna "restored" tree skills + snapshot ka tukda hoga।
            val keep = EXCLUDE_TOP_LEVEL + moved.map { it.first.name }.toSet()
            for (entry in skillsRoot.listFiles().orEmpty()) {
                if (entry.name !in keep) {
                    try {
                        removeEntry(entry)
                    } catch (ignored: Exception) {
                    }
                }
            }
            val unrestored = unstage(moved)
            if (unrestored.isNotEmpty()) {
                return retainStaging(staged, unrestored, "snapshot extract failed: ${e.message}")
            }
            staged.deleteRecursively()
            return Triple(false, "snapshot extract failed (state restored): ${e.message}", null)
        }
        // Snapshots me excluded hisse kabhi nahi hote, isliye
        // woh staged live tree se uthaye jate hain। Phir staging
        // khatam; undo ka handle safety snapshot hai।
        val unrestored = restoreExcludedSubtrees(staged, skillsRoot)
        if (unrestored.isNotEmpty()) {
            return retainStaging(staged, unrestored, "snapshot extracted but excluded entries were not carried over")
        }
        staged.deleteRecursively()
        // Cron milaan fail ho toh bhi rollback fail nahi —
        // skills tree (asal guarantee) pehle hi wapas aa gaya।
        val cronReport = restoreCronSkillLinks(target)
        logger("Curator rollback: restored from ${target.name} (cron_report=$cronReport)")
        val parts = listOfNotNull("restored from snapshot ${target.name}", cronSummary(cronReport))
        return Triple(true, parts.joinToString("; "), target)
    }

    /** Chuna hua backup dir (id na ho toh sabse naya); na mile toh null (asal `_resolve_backup`)। */
    fun resolveBackup(backupId: String?): File? {
        if (backupId != null) {
            val target = File(backupsDir(), backupId)
            return if (SkillLedger.BACKUP_ID_REGEX.matches(backupId) && isRestorable(target)) target else null
        }
        return restorableSnapshots().firstOrNull()
    }

    // ------------------------------------------------------------------
    // Andar ke hisse
    // ------------------------------------------------------------------

    private fun backupsDir(): File = File(skillsRoot, ".curator_backups")

    private fun isRestorable(child: File): Boolean =
        child.isDirectory && SkillLedger.BACKUP_ID_REGEX.matches(child.name) && File(child, ARCHIVE_NAME).exists()

    /** Restorable snapshot dirs, naye se purane। */
    private fun restorableSnapshots(): List<File> {
        val backups = backupsDir()
        if (!backups.exists()) return emptyList()
        return backups.listFiles().orEmpty().filter { isRestorable(it) }.sortedByDescending { it.name }
    }

    /** Snapshot me jane wali entries (arcname, file) — upari excluded naam aur andar ke transient dir bahar। */
    private fun collectEntries(): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        for (entry in skillsRoot.listFiles().orEmpty().sortedBy { it.name }) {
            if (entry.name in EXCLUDE_TOP_LEVEL) continue
            if (entry.isFile) {
                out += entry.name to entry
            } else if (entry.isDirectory) {
                entry.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(skillsRoot).path.replace(File.separatorChar, '/')
                    val parts = rel.split('/')
                    val dirParts = parts.dropLast(1)
                    if (parts.any { it in EXCLUDE_TOP_LEVEL }) return@forEach
                    if (dirParts.any { it in SkillLedger.TRANSIENT_DIRS }) return@forEach
                    out += rel to f
                }
            }
        }
        return out.sortedBy { it.first }
    }

    private fun countSkillFiles(base: File): Int {
        if (!base.exists()) return 0
        return base.walkTopDown().count { f ->
            f.isFile && f.name == SkillManager.SKILL_FILE && !isExcludedSkillPath(f, base)
        }
    }

    /** Asal `is_excluded_skill_path` ka roop: koi bhi hissa EXCLUDED me ho, ya support dir kisi skill root ke andar ho। */
    private fun isExcludedSkillPath(path: File, root: File): Boolean {
        val rel = try {
            path.relativeTo(root).path.replace(File.separatorChar, '/')
        } catch (e: Exception) {
            path.path.replace(File.separatorChar, '/')
        }
        val parts = rel.split('/')
        if (parts.any { it in EXCLUDED_SKILL_DIRS }) return true
        // Support dir tabhi excluded hai jab uske upar kisi
        // hisse par SKILL.md baitha ho (skill root ke andar)।
        for (idx in 1 until parts.size) {
            if (parts[idx - 1] in SKILL_SUPPORT_DIRS) {
                val above = parts.subList(0, idx - 1)
                val skillMd = if (above.isEmpty()) File(root, SkillManager.SKILL_FILE)
                    else File(root, above.joinToString("/") + "/" + SkillManager.SKILL_FILE)
                if (skillMd.exists()) return true
            }
        }
        return false
    }

    private fun writeManifest(dest: File, reason: String, archive: File, skillsCounted: Int, cronInfo: JsonObject) {
        val backedUp = (cronInfo["backed_up"] as? JsonPrimitive)?.content == "true"
        val cronJobs = buildJsonObject {
            put("backed_up", JsonPrimitive(backedUp))
            put("jobs_count", JsonPrimitive((cronInfo["jobs_count"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0))
            if (!backedUp) put("reason", JsonPrimitive((cronInfo["reason"] as? JsonPrimitive)?.content ?: "not captured"))
            (cronInfo["parse_warning"] as? JsonPrimitive)?.let { put("parse_warning", it) }
        }
        val manifest = buildJsonObject {
            put("id", JsonPrimitive(dest.name))
            put("reason", JsonPrimitive(reason))
            put("created_at", JsonPrimitive(Instant.now().toString()))
            put("archive", JsonPrimitive(archive.name))
            put("archive_bytes", JsonPrimitive(archive.length()))
            put("skill_files", JsonPrimitive(skillsCounted))
            put("cron_jobs", cronJobs)
        }
        File(dest, "manifest.json").writeText(
            jsonPretty.encodeToString(JsonObject.serializer(), manifest), Charsets.UTF_8
        )
    }

    /**
     * Live `cron/jobs.json` ko snapshot me `cron-jobs.json`
     * bankar rakho — asal `_backup_cron_jobs_into`। Kabhi
     * exception nahi: file na mile/apadh ho toh backed_up=false
     * + wajah, aur snapshot aage badhta hai।
     */
    private fun backupCronJobsInto(dest: File): JsonObject {
        val src = File(File(homeRoot, "cron"), "jobs.json")
        fun info(backedUp: Boolean, count: Int, reason: String? = null, warning: String? = null) = buildJsonObject {
            put("backed_up", JsonPrimitive(backedUp))
            put("jobs_count", JsonPrimitive(count))
            if (reason != null) put("reason", JsonPrimitive(reason))
            if (warning != null) put("parse_warning", JsonPrimitive(warning))
        }
        if (!src.exists()) return info(false, 0, "no cron/jobs.json present")
        val raw = try {
            src.readBytes()
        } catch (e: Exception) {
            logger("Failed to read cron/jobs.json for backup: $e")
            return info(false, 0, "read error: ${e.message}")
        }
        var count = 0
        var warning: String? = null
        try {
            // jobs_count sirf jaanch ke liye hai — apadh file bhi
            // raw bankar rehti hai (asal ki tarah warning sirf
            // parse fail par)।
            val parsed = json.parseToJsonElement(raw.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
            count = jobsListOf(parsed)?.size ?: 0
        } catch (e: Exception) {
            warning = "jobs.json was not valid JSON at snapshot time"
        }
        return try {
            File(dest, CRON_JOBS_FILENAME).writeBytes(raw)
            info(true, count, warning = warning)
        } catch (e: Exception) {
            logger("Failed to write cron backup file: $e")
            info(false, 0, "write error: ${e.message}")
        }
    }

    /** jobs.json ki shakal: `{"jobs": [...]}` ya seedha bare list; dono ke alawa null (asal `_jobs_list`)। */
    private fun jobsListOf(parsed: JsonElement): JsonArray? {
        return when (parsed) {
            is JsonArray -> parsed
            is JsonObject -> parsed["jobs"] as? JsonArray
            else -> null
        }
    }

    /**
     * Snapshot ke cron skill-links ko live jobs.json me
     * milaao — asal `_restore_cron_skill_links`। Sirf
     * `skills`/`skill` laut-te hain, aur sirf un jobs par jo
     * live me ab bhi hain (id se milaan); baaki sab live
     * state hai। Kabhi exception nahi।
     */
    private fun restoreCronSkillLinks(snapshotDir: File): JsonObject {
        fun report(
            attempted: Boolean, restored: JsonArray, skipped: JsonArray, unchanged: Int, error: String?
        ) = buildJsonObject {
            put("attempted", JsonPrimitive(attempted))
            put("restored", restored)
            put("skipped_missing", skipped)
            put("unchanged", JsonPrimitive(unchanged))
            put("error", error?.let { JsonPrimitive(it) } ?: JsonNull)
        }
        val backupFile = File(snapshotDir, CRON_JOBS_FILENAME)
        if (!backupFile.exists()) {
            return report(false, JsonArray(emptyList()), JsonArray(emptyList()), 0, "snapshot has no $CRON_JOBS_FILENAME")
        }
        val backupJobs = try {
            jobsListOf(json.parseToJsonElement(backupFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")))
        } catch (e: Exception) {
            return report(false, JsonArray(emptyList()), JsonArray(emptyList()), 0, "failed to load backed-up jobs: ${e.message}")
        } ?: return report(false, JsonArray(emptyList()), JsonArray(emptyList()), 0, "backed-up cron-jobs.json has no jobs list")

        // Backup ki skill state, job id se — legacy single + modern list dono field।
        data class Bkp(val skills: JsonElement?, val skill: JsonElement?, val name: String)

        val backupById = LinkedHashMap<String, Bkp>()
        for (job in backupJobs) {
            val obj = job as? JsonObject ?: continue
            val id = (obj["id"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() } ?: continue
            val name = (obj["name"] as? JsonPrimitive)?.content ?: id
            backupById[id] = Bkp(obj["skills"], obj["skill"], name)
        }
        if (backupById.isEmpty()) {
            return report(true, JsonArray(emptyList()), JsonArray(emptyList()), 0, null)
        }
        return try {
            val liveFile = File(File(homeRoot, "cron"), "jobs.json")
            val liveParsed = json.parseToJsonElement(liveFile.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
            val liveJobs = jobsListOf(liveParsed)
                ?: return report(true, JsonArray(emptyList()), JsonArray(emptyList()), 0, "live cron-jobs.json has no jobs list")
            var changed = false
            var unchanged = 0
            val restored = ArrayList<JsonElement>()
            val liveIds = HashSet<String>()
            val newJobs = JsonArray(liveJobs.map { live ->
                val obj = live as? JsonObject ?: return@map live
                val jid = (obj["id"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() } ?: return@map live
                liveIds += jid
                val backup = backupById[jid] ?: return@map live
                val curSkills = obj["skills"]
                val curSkill = obj["skill"]
                if (curSkills == backup.skills && curSkill == backup.skill) {
                    unchanged++
                    return@map live
                }
                // Lautao, ghayabgi bachate hue (jo key backup me
                // nahi thi woh jodte nahi)।
                val rebuilt = LinkedHashMap<String, JsonElement>()
                for ((k, v) in obj) {
                    if (k != "skills" && k != "skill") rebuilt[k] = v
                }
                if (backup.skills != null && backup.skills !is JsonNull) rebuilt["skills"] = backup.skills
                if (backup.skill != null && backup.skill !is JsonNull) rebuilt["skill"] = backup.skill
                // Asal kram: skills phir skill — baaki keys pehle aayi hain; kram ka koi arth nahi।
                restored += buildJsonObject {
                    put("job_id", JsonPrimitive(jid))
                    put("job_name", JsonPrimitive(backup.name))
                    put("from", buildJsonObject {
                        put("skills", curSkills ?: JsonNull)
                        put("skill", curSkill ?: JsonNull)
                    })
                    put("to", buildJsonObject {
                        put("skills", backup.skills ?: JsonNull)
                        put("skill", backup.skill ?: JsonNull)
                    })
                }
                changed = true
                JsonObject(rebuilt)
            })
            val skipped = ArrayList<JsonElement>()
            for ((jid, b) in backupById) {
                if (jid !in liveIds) {
                    skipped += buildJsonObject {
                        put("job_id", JsonPrimitive(jid))
                        put("job_name", JsonPrimitive(b.name))
                    }
                }
            }
            if (changed) {
                val outElement: JsonElement = if (liveParsed is JsonObject) {
                    val copy = LinkedHashMap<String, JsonElement>()
                    for ((k, v) in liveParsed) copy[k] = if (k == "jobs") newJobs else v
                    JsonObject(copy)
                } else {
                    newJobs
                }
                liveFile.writeText(jsonPretty.encodeToString(JsonElement.serializer(), outElement), Charsets.UTF_8)
            }
            report(true, JsonArray(restored), JsonArray(skipped), unchanged, null)
        } catch (e: Exception) {
            logger("Cron skill-link restore failed: $e")
            report(true, JsonArray(emptyList()), JsonArray(emptyList()), 0, "restore failed mid-flight: ${e.message}")
        }
    }

    private fun cronSummary(cronReport: JsonObject): String? {
        val attempted = (cronReport["attempted"] as? JsonPrimitive)?.content == "true"
        if (!attempted) return null
        val error = (cronReport["error"] as? JsonPrimitive)?.content
        if (error != null) return "cron links: error — $error"
        val restored = (cronReport["restored"] as? JsonArray)?.size ?: 0
        val skipped = (cronReport["skipped_missing"] as? JsonArray)?.size ?: 0
        val unchanged = (cronReport["unchanged"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        val parts = ArrayList<String>()
        if (restored > 0) parts += "$restored job(s) had skill links restored"
        if (skipped > 0) parts += "$skipped backed-up job(s) no longer exist (skipped)"
        if (unchanged > 0) parts += "$unchanged already matched"
        return if (parts.isEmpty()) null else "cron links: " + parts.joinToString(", ")
    }

    /** Staged entries ko unki asal jagah wapas rakho; jo na laute unke naam lautao (asal `_unstage`)। */
    private fun unstage(moved: List<Pair<File, File>>): List<String> {
        val failed = ArrayList<String>()
        for ((orig, dest) in moved) {
            try {
                removeEntry(orig)
                moveEntry(dest, orig)
            } catch (e: Exception) {
                failed += orig.name
            }
        }
        return failed
    }

    /**
     * Jo staging dir akeli bachi hui nakal rakhta hai use
     * bacha kar rakho aur rollback ka fail natija banao —
     * asal `_retain_staging`।
     */
    private fun retainStaging(staged: File, unrestored: List<String>, reason: String): Triple<Boolean, String, File?> {
        val base = UNRESTORED_PREFIX + staged.name.removePrefix(STAGING_PREFIX)
        var kept = File(staged.parentFile, base)
        var n = 1
        while (kept.exists()) {
            kept = File(staged.parentFile, "$base-$n")
            n++
        }
        var note = ""
        try {
            if (!staged.renameTo(kept)) {
                staged.copyRecursively(kept, overwrite = false)
                staged.deleteRecursively()
            }
        } catch (e: Exception) {
            logger("Could not retain rollback staging dir ${staged.absolutePath}: $e")
            kept = staged
            note = " (rename failed: ${e.message}; move it before the next curator run or it will be pruned)"
        }
        return Triple(
            false,
            "$reason - could not restore ${unrestored.sorted().joinToString(", ")}; staged copies kept at $kept$note",
            null
        )
    }

    /**
     * Safal extract ke baad excluded entries (nested `.git`/
     * `.hub` aadi) ko staged live tree se skills ke neeche
     * wapas rakho — asal `_restore_excluded_subtrees`।
     * Snapshots me yeh kabhi hote hi nahi, isliye staged nakal
     * hi ekmatra srot hai। Entry sirf tab uthti hai jab uska
     * parent skill dir restore ho chuka ho aur nishane par
     * kuch na baitha ho। Jo entries na laute unke relative
     * path lautao (unki akeli nakal staging me rehti hai)।
     */
    private fun restoreExcludedSubtrees(staged: File, skills: File): List<String> {
        val failed = ArrayList<String>()
        if (!staged.exists()) return failed
        val carried = ArrayList<File>()
        staged.walkTopDown()
            .onEnter { dir ->
                if (dir != staged && (dir.name in EXCLUDE_TOP_LEVEL || dir.name in SkillLedger.TRANSIENT_DIRS)) {
                    carried += dir
                    false // andar mat jao — poora dir uthega
                } else {
                    true
                }
            }
            .forEach { f ->
                if (f.isFile && f.name in EXCLUDE_TOP_LEVEL) carried += f
            }
        for (src in carried) {
            val rel = src.relativeTo(staged)
            val dest = File(skills, rel.path)
            if (dest.parentFile?.isDirectory == true && !dest.exists()) {
                try {
                    moveEntry(src, dest)
                } catch (e: Exception) {
                    failed += rel.path.replace(File.separatorChar, '/')
                    logger("Could not restore excluded entry $src: $e")
                }
            }
        }
        return failed
    }

    private fun removeEntry(entry: File) {
        if (entry.isDirectory && !java.nio.file.Files.isSymbolicLink(entry.toPath())) {
            entry.deleteRecursively()
        } else if (entry.exists() || java.nio.file.Files.isSymbolicLink(entry.toPath())) {
            entry.delete()
        }
    }

    private fun moveEntry(src: File, dest: File) {
        dest.parentFile?.mkdirs()
        if (src.renameTo(dest)) return
        if (src.isDirectory && !java.nio.file.Files.isSymbolicLink(src.toPath())) {
            src.copyRecursively(dest, overwrite = false)
            src.deleteRecursively()
        } else {
            src.copyTo(dest, overwrite = false)
            src.delete()
        }
    }

    private fun mkdirs(path: File, existOk: Boolean = true): Boolean {
        return try {
            if (existOk) {
                path.mkdirs()
                path.isDirectory
            } else {
                path.mkdir() && path.isDirectory
            }
        } catch (e: Exception) {
            logger("Failed to create dir ${path.absolutePath}: $e")
            false
        }
    }

    companion object {
        const val DEFAULT_KEEP = 2
        const val ARCHIVE_NAME = "skills.tar.gz"
        const val CRON_JOBS_FILENAME = "cron-jobs.json"
        const val STAGING_PREFIX = ".rollback-staging-"
        const val UNRESTORED_PREFIX = ".rollback-unrestored-"

        /** Kabhi snapshot me na jane wale upari naam (asal `_EXCLUDE_TOP_LEVEL`)। */
        val EXCLUDE_TOP_LEVEL: Set<String> = setOf(
            ".curator_backups", ".hub", ".locks", ".git", ".archive", ".curator_ledger.jsonl"
        )

        /** Scanner se bahar wale dir naam (asal `EXCLUDED_SKILL_DIRS`, skill_utils)।
         */
        val EXCLUDED_SKILL_DIRS: Set<String> = setOf(
            ".git", ".github", ".hub", ".archive", ".curator_backups", ".locks",
            ".venv", "venv", "node_modules", "site-packages", "__pycache__",
            ".tox", ".nox", ".pytest_cache", ".mypy_cache", ".ruff_cache"
        )

        /** Skill root ke andar ke support dir (asal `SKILL_SUPPORT_DIRS`)। */
        val SKILL_SUPPORT_DIRS: Set<String> = setOf("references", "templates", "assets", "scripts")

        private val UTC_ID_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss'Z'").withZone(ZoneOffset.UTC)

        /** UTC ISO-jaisi filesystem-safe timestamp: `2026-05-01T13-05-42Z` (asal `_utc_id`)। */
        fun utcId(now: Instant = Instant.now()): String = UTC_ID_FORMAT.format(now)

        /** Chhota byte formatter (asal `hermes_cli.sizefmt.format_bytes` ka saadha roop)। */
        fun formatBytes(n: Long): String {
            if (n < 1024) return "$n B"
            val units = listOf("KB", "MB", "GB", "TB")
            var value = n.toDouble()
            var unit = "B"
            for (u in units) {
                value /= 1024.0
                unit = u
                if (value < 1024.0) break
            }
            return "%.1f %s".format(value, unit)
        }

        private val json = Json { ignoreUnknownKeys = true }
        private val jsonPretty = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
