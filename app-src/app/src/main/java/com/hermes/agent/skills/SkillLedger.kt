package com.hermes.agent.skills

import com.hermes.agent.config.HermesConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Per-mutation skill audit ledger + single-edit rollback — asal
 * `tools/skill_ledger.py` ka Android roop.
 *
 * Har skill mutation (koi bhi actor) `skills/.curator_ledger.jsonl`
 * me ek JSONL entry jodta hai; entry ke before/after file manifests
 * ke contents content-addressed (sha256) blobs me rehte hain:
 * `<home>/.curator_backups/blobs/`। JSONL isliye: durable,
 * padhne-yogya, DB reset se bacha rehta hai।
 *
 * TELEMETRY HAI, GATE NAHI: har public write path galti ko nigal
 * kar aage badhta hai — sirf [rollbackEntry] FAIL-CLOSED hai
 * (uska safety capture fail ho toh rollback ruk jata hai)।
 *
 * Farak (Android ke hisaab se, jaan-boojh kar):
 * - Asal ka cross-process flock yaha ledger-file ke canonical
 *   path par sajha [ReentrantLock] hai — app ek hi process hai;
 *   thread ke andar re-entrant, bilkul asal ke `skill_file_lock`
 *   ki tarah (wahi lock compact/trim/GC ke paar bhi rehta hai)।
 * - Actor override asal me ContextVar hai; yaha [ThreadLocal] —
 *   curator apni archive chaal ko ek hi thread par set/reset
 *   karta hai, isliye barabar hai।
 * - API blocking hai (asal bhi sync hai) — IO dispatcher par
 *   chalana caller ki zimmedari hai।
 * - Timestamps `Instant.toString()` (Z suffix) hain; asal
 *   Python `isoformat()` (+00:00) deta hai — dono ISO-8601 hain
 *   aur dono taraf ke parser dono ko padh lete hain।
 */
class SkillLedger(
    private val skillsRoot: File,
    private val homeRoot: File,
    private val config: HermesConfig? = null,
    private val logger: (String) -> Unit = {}
) {

    /** Ek file ka manifest hissa — path (absolute string) + content hash। */
    data class FileRef(val path: String, val sha256: String)

    /** Ek ledger entry — file ki ek line ka parsed roop। */
    data class Entry(
        val id: String,
        val ts: String,
        val actor: String,
        val action: String,
        val skill: String,
        val evidence: JsonObject,
        val before: List<FileRef>,
        val after: List<FileRef>
    )

    private val lock: ReentrantLock = lockFor(ledgerFile())

    // ------------------------------------------------------------------
    // Raaste / config
    // ------------------------------------------------------------------

    fun ledgerFile(): File = File(skillsRoot, LEDGER_FILE_NAME)

    fun blobsDir(): File = File(File(homeRoot, ".curator_backups"), "blobs")

    /** Config gate `skills.ledger` (default true) — asal `ledger_enabled`। */
    fun ledgerEnabled(): Boolean = config?.getBoolean("skills.ledger", true) ?: true

    /** Config `skills.ledger_max_bytes` (default 5 MB, 0 = band) — asal `_max_ledger_bytes`। */
    fun maxLedgerBytes(): Long =
        config?.getLong("skills.ledger_max_bytes", DEFAULT_LEDGER_MAX_BYTES) ?: DEFAULT_LEDGER_MAX_BYTES

    // ------------------------------------------------------------------
    // Actor — kaun mutation kar raha hai
    // ------------------------------------------------------------------

    /**
     * spasht actor bandho; mila token [resetLedgerActor] ko do
     * (asal `set_ledger_actor`)। CLI "user" bandhta hai, curator
     * walk "curator"।
     */
    fun setLedgerActor(actor: String?): String? {
        val previous = actorOverride.get()
        actorOverride.set(actor)
        return previous
    }

    /** [setLedgerActor] ke token se purana actor wapas rakho। */
    fun resetLedgerActor(token: String?) {
        actorOverride.set(token)
    }

    /** Override, warna background-review pehchan → curator, warna agent (asal `derive_actor`)। */
    fun deriveActor(): String {
        val override = actorOverride.get()
        if (override != null && override in VALID_ACTORS) return override
        return if (SkillProvenance.isBackgroundReview()) ACTOR_CURATOR else ACTOR_AGENT
    }

    // ------------------------------------------------------------------
    // Blobs — content-addressed bhandaar
    // ------------------------------------------------------------------

    /** Data ko sha256 kunji par rakho (pehle se ho toh chhodo); hash lautao (asal `_store_blob`)। */
    fun storeBlob(data: ByteArray): String {
        val digest = sha256Hex(data)
        val dest = File(blobsDir(), digest)
        if (!dest.exists()) {
            dest.parentFile?.mkdirs()
            val tmp = File(blobsDir(), ".tmp-${UUID.randomUUID().toString().replace("-", "").take(8)}-$digest")
            tmp.writeBytes(data)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
        return digest
    }

    /** Blob ka content, ya null jab na mile / hash galat ho (asal `read_blob`)। */
    fun readBlob(sha256: String): ByteArray? {
        if (sha256.isEmpty() || !sha256.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val f = File(blobsDir(), sha256)
        return try {
            if (f.exists()) f.readBytes() else null
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Snapshot — kisi folder ki saari files ko blob bana kar manifest
    // ------------------------------------------------------------------

    /**
     * *root* ke neeche ki har file ka {path, sha256} — asal
     * `snapshot_paths`। Transient local artifacts (venv,
     * node_modules, caches, .git) jaha bhi hon, bahar rehte hain।
     * root null/na-ho toh khaali list (complete_package fill phir
     * bhi kuch la sakta hai)। IO galti par exception — faisla
     * caller ka hai (rollback ka safety capture fatal hai,
     * telemetry wala nigal jata hai)।
     */
    fun snapshotPaths(root: File?, completePackage: Boolean = false, skill: String? = null): List<FileRef> {
        if (root == null) return emptyList()
        val files: List<File> = when {
            root.isFile -> listOf(root)
            root.isDirectory -> root.walkTopDown()
                .filter { it.isFile }
                .filter { f ->
                    val relParts = f.relativeTo(root).path.split(File.separatorChar)
                    relParts.dropLast(1).none { it in TRANSIENT_DIRS }
                }
                .sortedBy { it.absolutePath }
                .toList()
            else -> emptyList()
        }
        val out = files.map { FileRef(it.absolutePath, storeBlob(it.readBytes())) }
        return if (completePackage) fillSnapshotFromCuratorBackup(root, out, skill) else out
    }

    /**
     * Best-effort pre-mutation capture; fail/disabled par null
     * (asal `capture_before`)। `completePackage=true`
     * delete/archive/purge ke liye।
     */
    fun captureBefore(root: File?, completePackage: Boolean = false, skill: String? = null): List<FileRef>? {
        if (!ledgerEnabled()) return null
        return try {
            val captured = snapshotPaths(root)
            if (completePackage) fillSnapshotFromCuratorBackup(root, captured, skill) else captured
        } catch (e: Exception) {
            logger("skill_ledger: before-capture failed ($e) — mutation unaffected")
            null
        }
    }

    // ------------------------------------------------------------------
    // Entry jodna
    // ------------------------------------------------------------------

    /**
     * Ek entry jodo → id, ya disabled/fail par null (kabhi
     * exception nahi) — asal `append_entry`। `pre-rollback` ke
     * alawa before/after se badle-hue-hi-bache hue path kat
     * jate hain (delta)।
     */
    fun appendEntry(
        action: String,
        skill: String,
        before: List<FileRef> = emptyList(),
        after: List<FileRef> = emptyList(),
        actor: String? = null,
        evidence: JsonObject = JsonObject(emptyMap())
    ): String? {
        if (!ledgerEnabled()) return null
        return try {
            val (b, a) = if (action != ACTION_PRE_ROLLBACK) delta(before, after) else (before to after)
            val entry = buildJsonObject {
                put("id", JsonPrimitive(UUID.randomUUID().toString().replace("-", "").take(12)))
                put("ts", JsonPrimitive(Instant.now().toString()))
                put("actor", JsonPrimitive(if (actor != null && actor in VALID_ACTORS) actor else deriveActor()))
                put("action", JsonPrimitive(action))
                put("skill", JsonPrimitive(skill))
                put("evidence", evidence)
                put("before", refsToJson(b))
                put("after", refsToJson(a))
            }
            val path = ledgerFile()
            path.parentFile?.mkdirs()
            lock.withLock {
                path.appendText(json.encodeToString(JsonObject.serializer(), entry) + "\n", Charsets.UTF_8)
                maintainSize()
            }
            (entry["id"] as? JsonPrimitive)?.content
        } catch (e: Exception) {
            logger("skill_ledger: failed to append entry ($e) — mutation unaffected")
            null
        }
    }

    /**
     * Mutation hook — asal `record_mutation`: after-state
     * *afterRoot* se, before ya toh pehle-capture ki hui list ya
     * *beforeRoot* se capture। Kabhi exception nahi।
     * delete/archive/purge COMPLETE package capture karte hain
     * (naye curator backup se bhara hua) taaki rollback kabhi
     * khaali-khol skill na lautaye।
     */
    fun recordMutation(
        action: String,
        skill: String,
        beforeRoot: File? = null,
        before: List<FileRef>? = null,
        afterRoot: File? = null,
        actor: String? = null,
        evidence: JsonObject = JsonObject(emptyMap())
    ): String? {
        if (!ledgerEnabled()) return null
        return try {
            val complete = action in PACKAGE_RESTORE_ACTIONS
            var beforeList = before ?: snapshotPaths(beforeRoot, completePackage = complete, skill = skill)
            if (before != null && complete) {
                beforeList = fillSnapshotFromCuratorBackup(beforeRoot, beforeList, skill)
            }
            appendEntry(action, skill, before = beforeList, after = snapshotPaths(afterRoot), actor = actor, evidence = evidence)
        } catch (e: Exception) {
            logger("skill_ledger: record_mutation failed ($e) — mutation unaffected")
            null
        }
    }

    // ------------------------------------------------------------------
    // Padhna
    // ------------------------------------------------------------------

    /** Ledger entries, nayi se purani kram me; kharab lines chhod di jati hain (asal `list_entries`)। */
    fun listEntries(skill: String? = null, limit: Int? = null): List<Entry> {
        val raw = readLedgerBytes(quietMissing = true) ?: return emptyList()
        val text = decodeUtf8(raw) ?: return emptyList()
        val rows = ArrayList<Entry>()
        for (line in text.split('\n')) {
            if (line.isBlank()) continue
            val entry = parseEntry(line) ?: continue
            if (skill == null || entry.skill == skill) rows += entry
        }
        rows.reverse()
        return if (limit != null && limit >= 0) rows.take(limit) else rows
    }

    /** Id se ek entry, ya null (asal `get_entry`)। */
    fun getEntry(entryId: String): Entry? =
        if (entryId.isEmpty()) null else listEntries().firstOrNull { it.id == entryId }

    // ------------------------------------------------------------------
    // Compact / trim / GC — ledger ko seema me rakhna
    // ------------------------------------------------------------------

    /**
     * Ledger ko dobara likho, har entry ke un-badle path gira
     * kar (ids, kram aur rollback ke maayne waisa hi) — asal
     * `compact_ledger`। (entries, bytesBefore, bytesAfter)
     * lautata hai। Kharab lines hu-ba-hu rehti hain। Iske baad
     * [gcBlobs] chalao: gire hue sandarbh ke blobs bekaar hain।
     */
    fun compactLedger(): Triple<Int, Long, Long> = lock.withLock { compactLedgerLocked() }

    /**
     * Koi entry sandarbh na de, un blobs ko hatao; (deleted,
     * bytesFreed) lautata hai — asal `gc_blobs`। Kharab ledger
     * line, ya apadh (unreadable) ledger, poori sweep rok deta
     * hai (blobs rehte hain) — jo entry hum padh nahi sakte
     * uske sandarbh ho sakte hain। [BLOB_GC_GRACE_SECS] se
     * naye blobs bhi bache rehte hain: snapshot unhe pehle
     * rakhta hai, sandarbh wali line baad me aati hai।
     */
    fun gcBlobs(): Pair<Int, Long> = lock.withLock { gcBlobsLocked() }

    private fun compactLedgerLocked(): Triple<Int, Long, Long> {
        val path = ledgerFile()
        val raw = readLedgerBytes() ?: return Triple(0, 0, 0)
        val text = decodeUtf8(raw) ?: return Triple(0, 0, 0)
        val out = ArrayList<String>()
        var kept = 0
        for (line in text.split('\n')) {
            if (line.isBlank()) continue
            val parsed = try {
                json.parseToJsonElement(line)
            } catch (e: Exception) {
                null
            }
            val row = parsed as? JsonObject
            out += if (row != null && (row["action"] as? JsonPrimitive)?.content != ACTION_PRE_ROLLBACK) {
                val (b, a) = delta(refsFromJson(row["before"]), refsFromJson(row["after"]))
                val rebuilt = buildJsonObject {
                    for ((k, v) in row) {
                        when (k) {
                            "before" -> put("before", refsToJson(b))
                            "after" -> put("after", refsToJson(a))
                            else -> put(k, v)
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), rebuilt)
            } else {
                line
            }
            kept++
        }
        val newBytes = if (out.isEmpty()) ByteArray(0)
            else (out.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
        if (newBytes.contentEquals(raw)) return Triple(kept, raw.size.toLong(), raw.size.toLong())
        rewriteLedger(path, newBytes, "compact")
        return Triple(kept, raw.size.toLong(), newBytes.size.toLong())
    }

    /** Ledger ko uski sabse purani lines gira kar *maxBytes* ke andar lao; giri lines ki ginati (asal `_trim_oldest`)। */
    fun trimOldest(maxBytes: Long): Int = lock.withLock { trimOldestLocked(maxBytes) }

    private fun trimOldestLocked(maxBytes: Long): Int {
        val path = ledgerFile()
        val raw = readLedgerBytes() ?: return 0
        // Sirf asal row-terminator (\n byte) par kaato:
        // str.splitlines U+2028/U+2029/U+0085 par bhi kaat deta,
        // jo ensure_ascii=False rows me jaayaz hain। Lines
        // byte-hu-ba-hu rehti hain — decode kabhi nahi।
        val lines = ArrayList<ByteArray>()
        var start = 0
        for (i in raw.indices) {
            if (raw[i] == '\n'.code.toByte()) {
                lines += raw.copyOfRange(start, i)
                start = i + 1
            }
        }
        if (start < raw.size) lines += raw.copyOfRange(start, raw.size)
        val kept = ArrayList<ByteArray>()
        var size = 0L
        for (line in lines.asReversed()) { // pehla iteration hamesha nayi entry rakhta hai
            val addition = line.size + 1L
            if (kept.isNotEmpty() && size + addition > maxBytes) break
            kept += line
            size += addition
        }
        kept.reverse()
        val dropped = lines.size - kept.size
        if (dropped == 0) return 0
        val data = if (kept.isEmpty()) ByteArray(0) else {
            val out = java.io.ByteArrayOutputStream()
            for ((idx, line) in kept.withIndex()) {
                if (idx > 0) out.write('\n'.code)
                out.write(line)
            }
            out.write('\n'.code)
            out.toByteArray()
        }
        rewriteLedger(path, data, "trim")
        return dropped
    }

    private fun gcBlobsLocked(): Pair<Int, Long> {
        val blobs = blobsDir()
        if (!blobs.isDirectory) return 0 to 0L
        val referenced = HashSet<String>()
        val raw = readLedgerBytes() ?: return 0 to 0L // apadh ledger ≠ bina-sandarbh ka saboot
        val text = decodeUtf8(raw) ?: return 0 to 0L
        for (line in text.split('\n')) {
            if (line.isBlank()) continue
            val parsed = try {
                json.parseToJsonElement(line)
            } catch (e: Exception) {
                null
            }
            val row = parsed as? JsonObject
            if (row == null) {
                logger("skill_ledger: malformed ledger line; blob GC skipped")
                return 0 to 0L
            }
            for (item in refsFromJson(row["before"]) + refsFromJson(row["after"])) {
                referenced += item.sha256
            }
        }
        var deleted = 0
        var freed = 0L
        val freshAfter = System.currentTimeMillis() - BLOB_GC_GRACE_SECS * 1000
        for (blob in blobs.listFiles().orEmpty()) {
            if (!blob.isFile || blob.name in referenced) continue
            try {
                if (blob.lastModified() > freshAfter) continue // in-flight capture (`.tmp-*` samet)
                val size = blob.length()
                if (blob.delete()) {
                    deleted++
                    freed += size
                }
            } catch (e: Exception) {
                continue
            }
        }
        return deleted to freed
    }

    /**
     * Ledger ko seema me rakho — asal `_maintain_size`: cap
     * paar ho toh pehle delta-dedup dobara-likhai, phir bhi
     * low-water (cap ka 80%) se upar ho toh sabse purani lines
     * girao। Trim sirf cap par rukta toh har agli entry phir
     * se poori sweep karati — isiliye low-water। GC sirf tab
     * jab trim ne asal me lines girayi hon (blobs bekaar sirf
     * wahi se hote hain)। Best-effort telemetry, kabhi gate
     * nahi।
     */
    private fun maintainSize() {
        val maxBytes = maxLedgerBytes()
        if (maxBytes <= 0) return
        try {
            val path = ledgerFile()
            if (!path.exists() || path.length() <= maxBytes) return
            val (_, _, sizeAfter) = compactLedgerLocked()
            val lowWater = (maxBytes * TRIM_LOW_WATER).toLong()
            val dropped = if (sizeAfter > lowWater) trimOldestLocked(lowWater) else 0
            if (dropped > 0) gcBlobsLocked()
        } catch (e: Exception) {
            logger("skill_ledger: maintenance sweep failed ($e) — ledger left as-is")
        }
    }

    // ------------------------------------------------------------------
    // Rollback — ek mutation ko ulta karna (FAIL-CLOSED)
    // ------------------------------------------------------------------

    /**
     * Entry *entryId* ki before-state wapas lao — asal
     * `rollback_entry`। FAIL-CLOSED (curator_backup.rollback
     * ki tarah): har zaroori blob pehle se jaancha jata hai,
     * aur chhooee hui har path ki MAUJOODA state ka
     * pre-rollback safety entry pehle banta hai — woh capture
     * fail ho toh rollback ruk jata hai, kuch nahi badalta।
     *
     * @return (safal?, sandesh)
     */
    fun rollbackEntry(entryId: String): Pair<Boolean, String> {
        val entry = getEntry(entryId)
            ?: return false to "no ledger entry with id '$entryId'"
        validateEntryPaths(entry)?.let { return false to "refusing rollback: $it" }
        var before = entry.before
        val after = entry.after
        // Purani khaali-khol delete/archive/purge entries
        // (sirf SKILL.md): naye curator backup se poora package
        // bharo। Entry ke hash jeette hain; sirf ghayab path
        // jude hain, aur bhara set dobara jaancha jata hai।
        if (entry.action in PACKAGE_RESTORE_ACTIONS) {
            val parent = before.firstOrNull { it.path.endsWith("/${SkillManager.SKILL_FILE}") || File(it.path).name == SkillManager.SKILL_FILE }
                ?.let { File(it.path).parentFile }
            before = fillSnapshotFromCuratorBackup(parent, before, entry.skill.ifEmpty { null })
            validateEntryPaths(Entry(entry.id, entry.ts, entry.actor, entry.action, entry.skill, entry.evidence, before, after))
                ?.let { return false to "refusing rollback: $it" }
        }
        // Har blob pehle jaancho — beech-restore me fail kabhi na ho।
        for (item in before) {
            if (readBlob(item.sha256) == null) {
                return false to "missing blob ${item.sha256} for ${item.path}; rollback aborted, nothing was changed"
            }
        }
        // Safety entry: chhooee hui har path ki maujooda state,
        // taaki rollback khud bhi undo ho sake।
        val touched = (before + after).map { it.path }.filter { it.isNotEmpty() }.toSet()
        val safetyId: String?
        val safetyBefore: List<FileRef>
        try {
            safetyBefore = touched.sorted()
                .mapNotNull { p -> File(p).takeIf { it.isFile }?.let { FileRef(p, storeBlob(it.readBytes())) } }
            safetyId = appendEntry(
                ACTION_PRE_ROLLBACK, entry.skill.ifEmpty { "?" },
                before = safetyBefore, after = safetyBefore,
                evidence = buildJsonObject { put("rollback_target", JsonPrimitive(entryId)) }
            )
        } catch (e: Exception) {
            return false to "pre-rollback safety capture failed ($e); rollback aborted and current skills were not changed"
        }
        if (safetyId == null) {
            return false to "pre-rollback safety capture failed (ledger disabled or unwritable); " +
                "rollback aborted and current skills were not changed"
        }
        // Restore: har before-file likho, mutation ki banayi files hatao।
        val beforePaths = before.map { it.path }.toSet()
        for (item in before) {
            val fp = File(item.path)
            fp.parentFile?.mkdirs()
            fp.writeBytes(readBlob(item.sha256)!!) // upar pre-check ho chuka hai
        }
        var removed = 0
        for (item in after) {
            if (item.path.isNotEmpty() && item.path !in beforePaths) {
                try {
                    val f = File(item.path)
                    if (f.isFile && f.delete()) removed++
                } catch (e: Exception) {
                    logger("skill_ledger: could not remove ${item.path} during rollback: $e")
                }
            }
        }
        appendEntry(
            ACTION_ROLLBACK, entry.skill.ifEmpty { "?" },
            before = safetyBefore, after = before,
            evidence = buildJsonObject {
                put("rollback_target", JsonPrimitive(entryId))
                put("restored", JsonPrimitive(before.size))
                put("removed", JsonPrimitive(removed))
            }
        )
        return true to "rolled back entry $entryId (${entry.action} on '${entry.skill}'): " +
            "${before.size} file(s) restored, $removed removed. " +
            "Safety entry $safetyId captured the pre-rollback state."
    }

    /** Har entry path HERMES_HOME ke andar hona chahiye — haath-edit ki ledger write-anywhere na bane (asal `_validate_entry_paths`)। */
    private fun validateEntryPaths(entry: Entry): String? {
        for (item in entry.before + entry.after) {
            if (relPosix(item.path, homeRoot) == null) {
                return "entry references a path outside ${homeRoot.absolutePath}: ${item.path}"
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Complete-package fill — naye curator backup se ghayab files
    // ------------------------------------------------------------------

    /**
     * Naye curator snapshot se ghayab skill-package files jodo
     * — asal `fill_snapshot_from_curator_backup`। Poornata
     * (completeness) ke liye hai, gate nahi: fail par *existing*
     * waisa hi lautta hai, aur sirf GHAYAB path bharte hain।
     * Bharne ki jagah wahi jaha rollback ko lautana hai:
     * *root* maloom ho toh uske neeche (purge ke liye woh
     * `.archive/<name>/` hai, live tree NAHI), warna live
     * skills dir; tar ke pehle package-dir hisse ko kaat dete
     * hain jab *root* khud package ko naam deta hai। Har jagah
     * skills/ aur home ke andar rehni chahiye।
     */
    fun fillSnapshotFromCuratorBackup(
        root: File?,
        existing: List<FileRef> = emptyList(),
        skill: String? = null
    ): List<FileRef> {
        val out = existing.toMutableList()
        val prefixes = packagePrefixes(root, skill, out)
        if (prefixes.isEmpty()) return out
        val extra = try {
            readPackageFilesFromLatestBackup(prefixes)
        } catch (e: Exception) {
            logger("skill_ledger: backup package fill failed: $e")
            return out
        }
        if (extra.isEmpty()) return out
        val pkgNames = if (root != null) setOf(root.name, stripArchiveTimestamp(root.name)) else emptySet()
        val have = out.mapNotNull { relPosix(it.path, skillsRoot) }.toMutableSet()
        for ((rel, data) in extra) {
            var parts = rel.split('/')
            if (root != null && parts.isNotEmpty() && parts[0] in pkgNames) parts = parts.drop(1)
            if (parts.isEmpty()) continue
            val dest = parts.fold(root ?: skillsRoot) { acc, part -> File(acc, part) }
            if (relPosix(dest.absolutePath, skillsRoot) == null || relPosix(dest.absolutePath, homeRoot) == null) continue
            val relKey = relPosix(dest.absolutePath, skillsRoot) ?: continue
            if (relKey in have) continue
            try {
                out += FileRef(dest.absolutePath, storeBlob(data))
            } catch (e: Exception) {
                logger("skill_ledger: backup blob store failed for ${dest.absolutePath}: $e")
                continue
            }
            have += relKey
        }
        return out
    }

    /**
     * Is skill package ke tar member prefixes: skills/ ke
     * neeche live jagah, before-state ke SKILL.md path se
     * package parent, khaali skill naam, aur naam bina archive
     * suffix ke (asal `package_prefixes`)।
     */
    fun packagePrefixes(root: File?, skill: String?, before: List<FileRef>?): List<String> {
        val candidates = ArrayList<String?>()
        candidates += if (root != null) packageRel(root) else null
        for (item in before.orEmpty()) {
            if (File(item.path).name == SkillManager.SKILL_FILE) {
                candidates += File(item.path).parentFile?.let { packageRel(it) }
            }
        }
        candidates += skill
        candidates += skill?.let { stripArchiveTimestamp(it) }
        val seen = LinkedHashSet<String>()
        for (c in candidates) {
            val v = c?.trim('/')?.takeIf { it.isNotEmpty() } ?: continue
            seen += v
        }
        return seen.toList()
    }

    /** skills/ ke neeche ka relative POSIX path; bahar ho ya metadata roots ke neeche ho toh null (asal `_package_rel`)। */
    private fun packageRel(root: File): String? {
        val posix = relPosix(root.absolutePath, skillsRoot)?.trim('/') ?: return null
        if (posix.isEmpty() || posix.split('/', limit = 2)[0] in NON_PACKAGE_TOPS) return null
        return posix
    }

    /**
     * Naye `skills/.curator_backups/<id>/skills.tar.gz` me
     * *prefixes* ke neeche ke {posix-relpath: bytes} — asal
     * `_read_package_files_from_latest_backup`। Kharab member
     * naam (absolute, `..` wali) mana hain।
     */
    private fun readPackageFilesFromLatestBackup(prefixes: List<String>): Map<String, ByteArray> {
        val backups = File(skillsRoot, ".curator_backups")
        if (prefixes.isEmpty() || !backups.isDirectory) return emptyMap()
        val candidates = backups.listFiles().orEmpty()
            .filter { it.isDirectory && BACKUP_ID_REGEX.matches(it.name) && File(it, "skills.tar.gz").isFile }
            .map { File(it, "skills.tar.gz") }
        if (candidates.isEmpty()) return emptyMap()
        // Parent dir ke naam lexicographic = chronological (id ki shakal ki wajah se)।
        val archive = candidates.maxByOrNull { it.parentFile!!.name } ?: return emptyMap()
        val prefixed = prefixes.map { if (it.endsWith("/")) it else "$it/" }
        val exact = prefixes.toSet()
        val out = LinkedHashMap<String, ByteArray>()
        try {
            for ((name, data) in CuratorTarIO.readTarGz(archive)) {
                val clean = name.replace('\\', '/').removePrefix("./")
                if (clean.isEmpty() || clean.startsWith("/") || clean.split('/').contains("..")) continue
                if (clean !in exact && prefixed.none { clean.startsWith(it) }) continue
                out[clean] = data
            }
        } catch (e: Exception) {
            logger("skill_ledger: could not read curator backup package: $e")
            return emptyMap()
        }
        return out
    }

    // ------------------------------------------------------------------
    // Chhote helpers
    // ------------------------------------------------------------------

    /** Dono taraf hash barabar wale path gira do (asal `_delta`)। */
    private fun delta(before: List<FileRef>, after: List<FileRef>): Pair<List<FileRef>, List<FileRef>> {
        val bSha = before.associate { it.path to it.sha256 }
        val aSha = after.associate { it.path to it.sha256 }
        val same = bSha.filter { (p, s) -> aSha[p] == s }.keys
        return before.filter { it.path !in same } to after.filter { it.path !in same }
    }

    private fun refsToJson(refs: List<FileRef>): JsonArray = buildJsonArray {
        for (r in refs) {
            add(buildJsonObject {
                put("path", JsonPrimitive(r.path))
                put("sha256", JsonPrimitive(r.sha256))
            })
        }
    }

    private fun refsFromJson(element: JsonElement?): List<FileRef> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val p = (obj["path"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val s = (obj["sha256"] as? JsonPrimitive)?.content ?: ""
            FileRef(p, s)
        }
    }

    private fun parseEntry(line: String): Entry? {
        val row = try {
            json.parseToJsonElement(line) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        fun str(key: String): String = (row[key] as? JsonPrimitive)?.content ?: ""
        return Entry(
            id = str("id"), ts = str("ts"), actor = str("actor"), action = str("action"), skill = str("skill"),
            evidence = row["evidence"] as? JsonObject ?: JsonObject(emptyMap()),
            before = refsFromJson(row["before"]), after = refsFromJson(row["after"])
        )
    }

    /**
     * Ledger ke raw bytes; padh na sake toh null (chetavni ke
     * saath) — asal `_read_ledger`। UTF-8 BOM hata kar aam
     * UTF-8 me badal dete hain taaki pehli line kharab na
     * gini jaye। `quietMissing` sirf-ghayab-file ko chup
     * rakhta hai (taaza install par aam hai)।
     */
    private fun readLedgerBytes(quietMissing: Boolean = false): ByteArray? {
        val path = ledgerFile()
        return try {
            val raw = path.readBytes()
            val text = decodeUtf8(raw) ?: throw IllegalStateException("ledger is not valid UTF-8")
            text.toByteArray(Charsets.UTF_8)
        } catch (e: Exception) {
            if (!(quietMissing && e is java.io.FileNotFoundException)) {
                logger("skill_ledger: ledger unreadable ($e)")
            }
            null
        }
    }

    /** Sakht UTF-8 decode (BOM sahit); kharab byte par null — asal Python ki UnicodeDecodeError wali chaal। */
    private fun decodeUtf8(raw: ByteArray): String? {
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(raw)).toString().removePrefix("\uFEFF")
        } catch (e: Exception) {
            null
        }
    }

    /** Ledger ko atomically badlo: `<name>.<op>.tmp` poora likho, phir rename (asal `_rewrite_ledger`)। */
    private fun rewriteLedger(path: File, data: ByteArray, op: String) {
        val tmp = File(path.parentFile, "${path.name}.$op.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(path)) {
            tmp.copyTo(path, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val LEDGER_FILE_NAME = ".curator_ledger.jsonl"

        const val ACTOR_CURATOR = "curator"
        const val ACTOR_AGENT = "agent"
        const val ACTOR_USER = "user"

        const val ACTION_PRE_ROLLBACK = "pre-rollback"
        const val ACTION_ROLLBACK = "rollback"

        val VALID_ACTORS: Set<String> = setOf(ACTOR_CURATOR, ACTOR_AGENT, ACTOR_USER)

        /** Asal `_DEFAULT_LEDGER_MAX_BYTES` — `skills.ledger_max_bytes` ka default (5 MB)। */
        const val DEFAULT_LEDGER_MAX_BYTES = 5L * 1024 * 1024

        /** Asal `_BLOB_GC_GRACE_SECS` — isse naye blob in-flight capture ke ho sakte hain, GC nahi hota। */
        const val BLOB_GC_GRACE_SECS = 3600L

        /** Asal `_TRIM_LOW_WATER` — trim ka nishana cap ke ansh ke roop me। */
        const val TRIM_LOW_WATER = 0.8

        /** Rollback par POORA package chahiye wale actions (asal `_PACKAGE_RESTORE_ACTIONS`)। */
        val PACKAGE_RESTORE_ACTIONS: Set<String> = setOf("delete", "archive", "purge")

        /** Kabhi package na banne wale upari hisse (asal `_NON_PACKAGE_TOPS`)। */
        val NON_PACKAGE_TOPS: Set<String> = setOf(".curator_backups", ".hub", ".archive", ".locks")

        /**
         * Transient/regeneratable local artifacts — snapshot me
         * kabhi nahi ghusne chahiye, skill dir ke neeche kitne
         * bhi gehre hon (asal `TRANSIENT_DIRS`; curator backup
         * ka whole-tree tar bhi yahi set istemal karta hai)।
         */
        val TRANSIENT_DIRS: Set<String> = setOf(
            ".venv", "venv", "env", ".env",
            "node_modules", "__pycache__",
            ".pytest_cache", ".mypy_cache", ".ruff_cache",
            ".git"
        )

        /** Snapshot-id ki shakal (curator backup se — import chakra se bachne ke liye yaha bhi, asal ki tarah)। */
        val BACKUP_ID_REGEX = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2}Z(-\d{2})?$""")

        /** `.archive/<name>-YYYYMMDDHHMMSS` ka takrao-suffix (asal `_ARCHIVE_TS_SUFFIX_RE`)। */
        private val ARCHIVE_TS_SUFFIX_REGEX = Regex("""^(.+)-\d{14}$""")

        fun stripArchiveTimestamp(name: String): String =
            ARCHIVE_TS_SUFFIX_REGEX.matchEntire(name)?.groupValues?.get(1) ?: name

        fun sha256Hex(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

        /**
         * *path* ka *root* ke saapeksh POSIX path (dono
         * normalized), bahar ho toh null — asal `_rel_posix`।
         */
        fun relPosix(path: String, root: File): String? {
            return try {
                val p = java.nio.file.Paths.get(path).normalize()
                val r = java.nio.file.Paths.get(root.absolutePath).normalize()
                if (!p.startsWith(r)) null else r.relativize(p).joinToString("/") { it.toString() }
            } catch (e: Exception) {
                null
            }
        }

        /** Ledger file ke hisaab se sajha lock (asal flock ka roop) — canonical path kunji। */
        private val fileLocks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()

        private fun lockFor(file: File): ReentrantLock {
            val key = try {
                file.canonicalPath
            } catch (e: Exception) {
                file.absolutePath
            }
            return fileLocks.getOrPut(key) { ReentrantLock() }
        }

        /** Actor override — asal ContextVar ka ThreadLocal roop। */
        private val actorOverride = ThreadLocal<String?>()

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
