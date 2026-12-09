package com.hermes.agent.memory

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Built-in memory store — FINAL_PLAN Kadam 4.
 *
 * ⭐ Khula sawal #2 ka pakka jawab (2026-12-08 is run me
 * `tools/memory_tool_store.py` padh kar): built-in memory store
 * **file-backed hai, DB nahi** — `MEMORY.md` / `USER.md` files,
 * hermes home ke memory dir me. FINAL_PLAN §2 me jo "Room table"
 * likha tha woh Kadam 4 se pehle ka andaza tha; asal roop yahi
 * file-wala hai, isiliye Kotlin me bhi file-wala hi bana hai.
 * Isi se purani yaado ka migration bhi seedha hai — wahi files,
 * wahi format (MemoryMigration dekho).
 *
 * Asal vyavhaar (hu-ba-hu, jaha tak Android par mumkin):
 * - Entries `\n§\n` delimiter se judi hain; budgets chars me hain
 *   (memory 2200, user 1375) — model-independent.
 * - System prompt ke liye snapshot load-time par freeze hota hai
 *   (prefix-cache stable rahe); beech me likhi yaad snapshot me
 *   nahi ghusti. Is app me snapshot har turn ki shuruaat par
 *   refresh hota hai (MemoryManager.beginTurn) — ek process wali
 *   app me yahi sahi santulan hai: turn ke andar stable, agle
 *   turn me taaza.
 * - Block header: "MEMORY (your personal notes)" /
 *   "USER PROFILE (who the user is)", `═` * 46 se ghira.
 * - Replace/remove: pehle poori-entry exact match, phir
 *   typography-folded substring match (curly quotes/dash/
 *   whitespace ko seedha karke); ek se zyada alag entries mile
 *   toh ambiguous galti.
 * - Batch: all-or-nothing, budget aakhri haalat par jaancha
 *   jata hai; pehle se bhare store ko khaali karne wala batch
 *   mana hai.
 * - External drift guard: agar file me koi entry poore store
 *   ki limit se badi mile (bina delimiter ke haath se joda
 *   free-form text), toh flush mana hai + `.bak.<ts>` snapshot.
 * - Ek turn me 3 se zyada consolidation-failure ho toh TERMINAL
 *   natija — model memory loop me na phase, jawab de.
 *
 * Farak (Android ke hisaab se, jaan-bujh kar):
 * - Python wala `fcntl` file-lock yaha ek coroutine Mutex hai —
 *   ek-process app me kaafi hai (FINAL_PLAN §3c).
 * - Threat scan Python ke `tools/threat_patterns` ka halka roop
 *   hai (sirf saaf prompt-injection wale markers); poori list
 *   BAAD ME.
 * - Files app ke private filesDir/hermes_memory me hain —
 *   Python ke `~/.hermes/` ka Android roop. Koi dusri app inhe
 *   nahi padh sakti.
 */

enum class MemoryTarget(val fileName: String, val header: String, val charLimit: Int) {
    MEMORY("MEMORY.md", "MEMORY (your personal notes)", 2200),
    USER("USER.md", "USER PROFILE (who the user is)", 1375);

    companion object {
        fun fromName(name: String?): MemoryTarget =
            if (name?.trim()?.lowercase() == "user") USER else MEMORY
    }
}

data class MemoryOpResult(
    val success: Boolean,
    val done: Boolean = false,
    val target: MemoryTarget? = null,
    val message: String? = null,
    val error: String? = null,
    val usage: String? = null,
    val entryCount: Int = 0,
    /** Over-budget galti par — model consolidate kar sake. */
    val currentEntries: List<String>? = null,
    /** No-match galti par — sabse kareebi entries. */
    val closestEntries: List<String>? = null,
    /** Replace/batch me badli gayi poori entries (chupke se nuksaan na ho). */
    val replacedEntries: Map<Int, String>? = null,
    val removedEntries: Map<Int, String>? = null,
    /** Drift guard ne snapshot banaya ho toh uska path. */
    val driftBackup: String? = null
)

/** mutate() ke andar ka natija — galti ho toh persist nahi, Write ho toh persist. */
private sealed interface MutateOutcome {
    data class Error(val result: MemoryOpResult) : MutateOutcome
    data class Write(
        val entries: List<String>,
        val message: String,
        val replacedEntries: Map<Int, String>? = null,
        val removedEntries: Map<Int, String>? = null
    ) : MutateOutcome
}

class MemoryStore(
    context: Context,
    memoryDir: File = File(context.filesDir, DIR_NAME)
) {

    private val dir: File = memoryDir.apply { mkdirs() }

    /** Ek-process app me file-lock ka roop — saada Mutex. */
    private val lock = Mutex()

    private val liveEntries = mutableMapOf<MemoryTarget, MutableList<String>>(
        MemoryTarget.MEMORY to mutableListOf(),
        MemoryTarget.USER to mutableListOf()
    )

    /** Load-time snapshot — system prompt me yahi jata hai. */
    private val snapshot = mutableMapOf<MemoryTarget, String>(
        MemoryTarget.MEMORY to "",
        MemoryTarget.USER to ""
    )

    private var consolidationFailures = 0

    var memoryEnabled: Boolean = true
    var userProfileEnabled: Boolean = true

    // ------------------------------------------------------------------
    // Load / snapshot
    // ------------------------------------------------------------------

    /** Dono files padho, snapshot freeze karo. Pehli baar turn se pehle. */
    suspend fun loadFromDisk() = withContext(Dispatchers.IO) {
        lock.withLock {
            for (target in MemoryTarget.values()) {
                val entries = parseEntries(readRaw(fileFor(target)))
                    .distinct() // order-preserving dedupe — pehla wala jeetta hai
                liveEntries[target] = entries.toMutableList()
                snapshot[target] = renderBlock(target, entries)
            }
            consolidationFailures = 0
        }
    }

    /** Turn ki shuruaat par — snapshot taaza, failure budget reset. */
    suspend fun beginTurn() = loadFromDisk()

    fun targetEnabled(target: MemoryTarget): Boolean =
        if (target == MemoryTarget.USER) userProfileEnabled else memoryEnabled

    /** Frozen snapshot (live state NAHI) — khaali ho toh null. */
    fun formatForSystemPrompt(target: MemoryTarget): String? =
        snapshot[target]?.takeIf { it.isNotBlank() }

    fun entries(target: MemoryTarget): List<String> = liveEntries[target]?.toList() ?: emptyList()

    fun charCount(target: MemoryTarget): Int =
        liveEntries[target]?.joinToString(ENTRY_DELIMITER)?.length ?: 0

    fun usage(target: MemoryTarget): String = usagePct(target, charCount(target))

    fun usagePct(target: MemoryTarget, current: Int): String {
        val limit = target.charLimit
        val pct = if (limit > 0) minOf(100, (current * 100) / limit) else 0
        return "$pct% — ${current.withCommas()}/${limit.withCommas()} chars"
    }

    // ------------------------------------------------------------------
    // Ops — add / replace / remove / batch
    // ------------------------------------------------------------------

    suspend fun add(target: MemoryTarget, content: String): MemoryOpResult {
        val text = content.trim()
        if (text.isEmpty()) return failure("Content cannot be empty.", "missing_content", target)
        scanThreat(text)?.let { return failure(it, "scan_blocked", target) }
        // Append-only: drift guard chhodo (append kabhi foreign content
        // nahi mitaata), par unreadable file par phir bhi mana hai.
        return mutate(target, skipDrift = true) { entries, limit ->
            if (text in entries) {
                return@mutate MutateOutcome.Write(entries, "Entry already exists (no duplicate added).")
            }
            val newTotal = (entries + text).joinToString(ENTRY_DELIMITER).length
            if (newTotal > limit) {
                return@mutate MutateOutcome.Error(
                    consolidationFailure(
                        target,
                        "Memory at ${charCount(target).withCommas()}/${limit.withCommas()} chars; adding this entry " +
                            "(${text.length} chars) would exceed the limit by ${(newTotal - limit).withCommas()} chars. " +
                            "Retry as ONE 'operations' batch that removes or shortens (replace) stale entries from " +
                            "current_entries below to free at least ${(newTotal - limit).withCommas()} chars AND adds " +
                            "this entry — the limit is checked only on the batch result.",
                        "over_budget",
                        currentEntries = entries.toList()
                    )
                )
            }
            MutateOutcome.Write(entries + text, "Entry added.")
        }
    }

    suspend fun replace(
        target: MemoryTarget,
        oldText: String,
        newContent: String,
        matchedEntry: String? = null
    ): MemoryOpResult {
        val newText = newContent.trim()
        if (oldText.isBlank()) return failure("old_text cannot be empty.", "missing_old_text", target)
        if (newText.isEmpty()) {
            return failure("new_content cannot be empty. Use 'remove' to delete entries.", "missing_content", target)
        }
        scanThreat(newText)?.let { return failure(it, "scan_blocked", target) }
        return edit(target, oldText.trim(), newText, matchedEntry)
    }

    suspend fun remove(
        target: MemoryTarget,
        oldText: String,
        matchedEntry: String? = null
    ): MemoryOpResult {
        if (oldText.isBlank()) return failure("old_text cannot be empty.", "missing_old_text", target)
        return edit(target, oldText.trim(), null, matchedEntry)
    }

    private suspend fun edit(
        target: MemoryTarget,
        oldText: String,
        newContent: String?,
        matchedEntry: String?
    ): MemoryOpResult = mutate(target, skipDrift = false) { entries, limit ->
        val located = locate(entries, oldText, if (newContent != null) "replace" else "remove", matchedEntry)
        if (located is MemoryOpResult) return@mutate MutateOutcome.Error(located)
        val index = located as Int
        val oldEntry = entries[index]
        val replaced = entries.toMutableList()
        if (newContent == null) replaced.removeAt(index) else replaced[index] = newContent
        if (newContent != null) {
            val newTotal = replaced.joinToString(ENTRY_DELIMITER).length
            if (newTotal > limit) {
                return@mutate MutateOutcome.Error(
                    consolidationFailure(
                        target,
                        "Replacement would put memory at ${newTotal.withCommas()}/${limit.withCommas()} chars. " +
                            "Shorten the new content, or retry as ONE 'operations' batch with this replace plus " +
                            "removes/shortenings of other stale entries — the limit is checked only on the batch result.",
                        "over_budget",
                        currentEntries = entries.toList()
                    )
                )
            }
            MutateOutcome.Write(replaced, "Entry replaced.", replacedEntries = mapOf(1 to oldEntry))
        } else {
            MutateOutcome.Write(replaced, "Entry removed.", removedEntries = mapOf(1 to oldEntry))
        }
    }

    data class BatchOp(
        val action: String,
        val content: String = "",
        val oldText: String = "",
        val matchedEntry: String? = null
    )

    suspend fun applyBatch(target: MemoryTarget, operations: List<BatchOp>): MemoryOpResult {
        if (operations.isEmpty()) return failure("operations list is empty.", "invalid_args", target)
        for ((i, op) in operations.withIndex()) {
            if (op.action in setOf("add", "replace") && op.content.isNotBlank()) {
                scanThreat(op.content.trim())?.let {
                    return failure("Operation ${i + 1}: $it", "scan_blocked", target)
                }
            }
        }
        return mutate(target, skipDrift = false) { entries, limit ->
            val working = entries.toMutableList()
            val replaced = mutableMapOf<Int, String>()
            val removed = mutableMapOf<Int, String>()
            for ((i, op) in operations.withIndex()) {
                val pos = "Operation ${i + 1} (${op.action.ifBlank { "unknown" }})"
                val err = applyBatchOp(working, op, pos, i + 1, replaced, removed)
                if (err != null) {
                    return@mutate MutateOutcome.Error(
                        batchFailure(target, err.first, err.second, closestEntries = err.third)
                    )
                }
            }
            if (entries.isNotEmpty() && working.isEmpty()) {
                return@mutate MutateOutcome.Error(
                    batchFailure(
                        target,
                        "Refusing to empty ${target.fileName}: this batch would remove every entry from a " +
                            "previously non-empty store. Keep at least one entry — merge overlapping entries into a " +
                            "shorter one instead of removing the last one. To delete the final entry deliberately, " +
                            "use single remove() calls.",
                        "would_empty"
                    )
                )
            }
            val newTotal = working.joinToString(ENTRY_DELIMITER).length
            if (newTotal > limit) {
                return@mutate MutateOutcome.Error(
                    batchFailure(
                        target,
                        "Applying all ${operations.size} operations would put memory at " +
                            "${newTotal.withCommas()}/${limit.withCommas()} chars. Add removes or shorter " +
                            "replacements of other stale entries to the same batch, then retry.",
                        "over_budget"
                    )
                )
            }
            MutateOutcome.Write(
                working, "Applied ${operations.size} operation(s).",
                replacedEntries = replaced.takeIf { it.isNotEmpty() },
                removedEntries = removed.takeIf { it.isNotEmpty() }
            )
        }
    }

    /** Dry-run — bina persist kiye wahi jaanch; staged approval ke liye. */
    suspend fun resolveBatchEntries(target: MemoryTarget, operations: List<BatchOp>): MemoryOpResult {
        if (operations.isEmpty()) return failure("operations list is empty.", "invalid_args", target)
        return withContext(Dispatchers.IO) {
            lock.withLock {
                val entries = liveEntries[target]?.toList() ?: emptyList()
                val working = entries.toMutableList()
                for ((i, op) in operations.withIndex()) {
                    val pos = "Operation ${i + 1} (${op.action.ifBlank { "unknown" }})"
                    val err = applyBatchOp(working, op, pos, i + 1, mutableMapOf(), mutableMapOf())
                    if (err != null) {
                        return@withLock failure(err.first, err.second, target, closestEntries = err.third)
                    }
                }
                MemoryOpResult(success = true, done = true, target = target, message = "Batch resolves cleanly.")
            }
        }
    }

    // ------------------------------------------------------------------
    // Prefetch (built-in store ke liye: snapshot hi context hai)
    // ------------------------------------------------------------------

    /**
     * Is baat se judi entries — shabd-overlap se rank. Built-in store
     * me poora snapshot hi prompt me jata hai (formatForSystemPrompt);
     * yeh sirf session-search jaisi chhaant ya UI ke liye hai.
     */
    fun relevantEntries(query: String, target: MemoryTarget, maxChars: Int = 1200): List<String> {
        val words = query.lowercase().split(Regex("\\W+")).filter { it.length > 2 }.toSet()
        if (words.isEmpty()) return emptyList()
        val scored = liveEntries[target].orEmpty().map { entry ->
            val entryWords = entry.lowercase().split(Regex("\\W+")).toSet()
            (words intersect entryWords).size to entry
        }.filter { it.first > 0 }.sortedByDescending { it.first }
        val out = mutableListOf<String>()
        var used = 0
        for ((_, entry) in scored) {
            if (used + entry.length > maxChars && out.isNotEmpty()) break
            out += entry
            used += entry.length
        }
        return out
    }

    // ------------------------------------------------------------------
    // Andar wale hisse
    // ------------------------------------------------------------------

    private fun fileFor(target: MemoryTarget): File = File(dir, target.fileName)

    private fun readRaw(file: File): String {
        if (!file.exists()) return ""
        return try {
            file.readText(Charsets.UTF_8).removePrefix("\uFEFF") // BOM hatana
        } catch (e: Exception) {
            "" // padha na gaya toh khaali mana — mutate isse alag sambhalta hai
        }
    }

    private fun parseEntries(raw: String): List<String> =
        raw.split(ENTRY_DELIMITER).map { it.trim() }.filter { it.isNotEmpty() }

    private fun renderBlock(target: MemoryTarget, entries: List<String>): String {
        if (entries.isEmpty()) return ""
        val content = entries.joinToString(ENTRY_DELIMITER)
        val sep = "═".repeat(46)
        return "$sep\n${target.header} [${usagePct(target, content.length)}]\n$sep\n$content"
    }

    /**
     * Lock lo, disk se dobara padho, mutate chalao, persist karo.
     * Error-natija waisa ka waisa wapas — kuch persist nahi.
     */
    private suspend fun mutate(
        target: MemoryTarget,
        skipDrift: Boolean,
        mutateFn: (entries: List<String>, limit: Int) -> MutateOutcome
    ): MemoryOpResult = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = fileFor(target)
            val raw = try {
                if (file.exists()) file.readText(Charsets.UTF_8).removePrefix("\uFEFF") else ""
            } catch (e: Exception) {
                return@withLock failure(
                    "Refusing to write ${target.fileName}: the file exists on disk but could not be read right now. " +
                        "Treating an unreadable file as empty and saving would wipe existing memory, so the write " +
                        "is refused. Nothing was changed — retry in a moment.",
                    "read_failed", target
                )
            }
            val bak = if (!skipDrift) detectExternalDrift(target, raw) else null
            val entries = parseEntries(raw).distinct()
            liveEntries[target] = entries.toMutableList()
            if (bak != null) {
                return@withLock failure(
                    "Refusing to write ${target.fileName}: it holds an entry larger than the whole store's char " +
                        "limit, i.e. free-form text written without § delimiters. Rewriting it would lose that " +
                        "text. A snapshot was saved to $bak. Resolve the drift first — either rewrite the file " +
                        "as a clean §-delimited list of entries, or move the extra content out — then retry.",
                    "drift", target, driftBackup = bak
                )
            }
            when (val outcome = mutateFn(entries, target.charLimit)) {
                is MutateOutcome.Error -> outcome.result
                is MutateOutcome.Write -> {
                    liveEntries[target] = outcome.entries.toMutableList()
                    writeFile(file, outcome.entries)
                    success(
                        target, outcome.message,
                        replacedEntries = outcome.replacedEntries,
                        removedEntries = outcome.removedEntries
                    )
                }
            }
        }
    }

    private fun writeFile(file: File, entries: List<String>) {
        // Atomic temp-file + rename — reader ko aadhi file kabhi na dikhe.
        val tmp = File(file.parentFile, ".mem_${System.currentTimeMillis()}.tmp")
        tmp.writeText(entries.joinToString(ENTRY_DELIMITER), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(entries.joinToString(ENTRY_DELIMITER), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun detectExternalDrift(target: MemoryTarget, raw: String): String? {
        val longest = parseEntries(raw).maxOfOrNull { it.length } ?: 0
        if (longest <= target.charLimit) return null
        val bak = File(dir, "${target.fileName}.bak.${System.currentTimeMillis() / 1000}")
        return try {
            bak.writeText(raw, Charsets.UTF_8)
            bak.absolutePath
        } catch (e: Exception) {
            "${bak.absolutePath} (BACKUP FAILED — file unchanged on disk)"
        }
    }

    /** Ek batch op working list par — galti ho toh Triple(message, class, closest). */
    private fun applyBatchOp(
        working: MutableList<String>,
        op: BatchOp,
        pos: String,
        opIndex: Int,
        replaced: MutableMap<Int, String>,
        removed: MutableMap<Int, String>
    ): Triple<String, String, List<String>?>? {
        val content = op.content.trim()
        val oldText = op.oldText.trim()
        when (op.action) {
            "add" -> {
                if (content.isEmpty()) return Triple("$pos: content is required.", "missing_content", null)
                if (content !in working) working.add(content)
                return null
            }
            "replace", "remove" -> {
                if (oldText.isEmpty()) return Triple("$pos: old_text is required.", "missing_old_text", null)
                if (op.action == "replace" && content.isEmpty()) {
                    return Triple(
                        "$pos: content is required — set this operation object's own 'content' to the COMPLETE " +
                            "new entry (or use action='remove' to delete).",
                        "missing_content", null
                    )
                }
                val located = locate(working, oldText, op.action, op.matchedEntry)
                if (located is MemoryOpResult) {
                    return Triple("$pos: ${located.error ?: "no match"}", "no_match", located.closestEntries)
                }
                val index = located as Int
                val previous = working[index]
                if (op.action == "replace") {
                    working[index] = content
                    replaced[opIndex] = previous
                } else {
                    working.removeAt(index)
                    removed[opIndex] = previous
                }
                return null
            }
            else -> return Triple("$pos: unknown action. Use add, replace, or remove.", "invalid_args", null)
        }
    }

    /**
     * Entry dhoondho: staged write ho toh sirf wahi exact entry
     * (matchedEntry); warna poori-entry exact match pehle, phir
     * typography-folded substring. Galti ho toh MemoryOpResult.
     */
    private fun locate(
        entries: List<String>,
        oldText: String,
        verb: String,
        matchedEntry: String?
    ): Any {
        if (matchedEntry != null) {
            val idx = entries.indexOf(matchedEntry)
            if (idx < 0) {
                return failure(
                    "Entry changed since it was staged, so this write was not applied: '$matchedEntry' is no longer " +
                        "in memory as reviewed. Recreate the change against the current entry or reject it.",
                    "stale_entry", null
                )
            }
            return idx
        }
        val (index, ambiguous) = findUniqueMatch(entries, oldText)
        if (ambiguous) {
            return failure(
                "Multiple entries matched '$oldText'. Be more specific.",
                "ambiguous", null
            )
        }
        if (index == null) {
            val closest = closestEntries(entries, oldText)
            val hint = if ("§" in oldText) {
                " old_text must come from ONE entry ('§' separates entries); use one op per entry."
            } else ""
            return consolidationFailure(
                null,
                "No entry matched '$oldText'.$hint Retry the $verb with old_text copied verbatim from the " +
                    "intended entry" + (if (closest.isNotEmpty()) " (closest_entries below)." else "."),
                "no_match",
                closestEntries = closest.takeIf { it.isNotEmpty() },
                currentEntries = entries
            )
        }
        return index
    }

    private fun findUniqueMatch(entries: List<String>, oldText: String): Pair<Int?, Boolean> {
        val exact = entries.indices.filter { entries[it] == oldText }
        val matches = exact.ifEmpty { substringMatches(entries, oldText) }
        if (matches.map { entries[it] }.toSet().size > 1) return null to true
        return (matches.firstOrNull()) to false
    }

    private fun substringMatches(entries: List<String>, oldText: String): List<Int> {
        val exact = entries.indices.filter { oldText in entries[it] }
        if (exact.isNotEmpty()) return exact
        val needle = normalizeForMatch(oldText)
        if (needle.none { it.isLetterOrDigit() }) return emptyList()
        return entries.indices.filter { needle in normalizeForMatch(entries[it]) }
    }

    /** Quotes/dash/whitespace fold — model dobara type kare toh bhi mile. */
    private fun normalizeForMatch(text: String): String {
        var t = text.replace("\\n", " ")
        for (c in "\"`''‚‛“”„‟") t = t.replace(c, '\'')
        for (c in "‐‑‒–—―−") t = t.replace(c, '-')
        return t.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun closestEntries(entries: List<String>, oldText: String): List<String> {
        val words = Regex("\\w+").findAll(oldText.lowercase()).map { it.value }.toSet()
        if (words.isEmpty()) return emptyList()
        return entries.map { e ->
            val ew = Regex("\\w+").findAll(e.lowercase()).map { it.value }.toSet()
            (words intersect ew).size.toDouble() / words.size to e
        }.filter { it.first >= 0.3 }.sortedByDescending { it.first }.take(3).map { it.second }
    }

    // ------------------------------------------------------------------
    // Natije banana
    // ------------------------------------------------------------------

    private fun success(
        target: MemoryTarget?,
        message: String?,
        replacedEntries: Map<Int, String>? = null,
        removedEntries: Map<Int, String>? = null
    ): MemoryOpResult {
        consolidationFailures = 0 // safal likhai = budget reset (asal #42405)
        val t = target
        return MemoryOpResult(
            success = true,
            done = true,
            target = t,
            message = message,
            usage = t?.let { usage(it) },
            entryCount = t?.let { liveEntries[it]?.size } ?: 0,
            replacedEntries = replacedEntries,
            removedEntries = removedEntries
        )
    }

    private fun failure(
        message: String,
        failureClass: String,
        target: MemoryTarget?,
        closestEntries: List<String>? = null,
        driftBackup: String? = null
    ): MemoryOpResult = MemoryOpResult(
        success = false,
        target = target,
        error = message,
        usage = target?.let { usage(it) },
        entryCount = target?.let { liveEntries[it]?.size } ?: 0,
        closestEntries = closestEntries,
        driftBackup = driftBackup
    )

    private fun consolidationFailure(
        target: MemoryTarget?,
        message: String,
        failureClass: String,
        currentEntries: List<String>? = null,
        closestEntries: List<String>? = null
    ): MemoryOpResult {
        consolidationFailures++
        if (consolidationFailures <= MAX_CONSOLIDATION_FAILURES_PER_TURN) {
            return MemoryOpResult(
                success = false,
                target = target,
                error = message,
                usage = target?.let { usage(it) },
                entryCount = target?.let { liveEntries[it]?.size } ?: 0,
                currentEntries = currentEntries,
                closestEntries = closestEntries
            )
        }
        return MemoryOpResult(
            success = false,
            done = true,
            target = target,
            error = "Memory consolidation failed $consolidationFailures times this turn. Stop retrying " +
                "memory calls — leave memory unchanged for now and continue with your reply to the user. " +
                "The fact can be saved in a later turn."
        )
    }

    private fun batchFailure(
        target: MemoryTarget,
        message: String,
        failureClass: String,
        closestEntries: List<String>? = null
    ): MemoryOpResult = consolidationFailure(
        target,
        "$message No operations were applied (batch is all-or-nothing).",
        failureClass,
        closestEntries = closestEntries
    )

    companion object {
        /** Default profile ka memory folder — profile-wise raasta [com.hermes.agent.profiles.ProfileRegistry] deta hai (§4). */
        const val DIR_NAME = "hermes_memory"
        const val ENTRY_DELIMITER = "\n§\n"
        const val MAX_CONSOLIDATION_FAILURES_PER_TURN = 3

        /**
         * Halka threat scan — Python ke `tools/threat_patterns`
         * (strict scope) ka chhota roop. Sirf saaf prompt-injection
         * wale markers roke jate hain; poori list BAAD ME.
         * Memory system prompt me jati hai, isiliye zehreeli entry
         * har session me bani rehti — yahi wajah hai scan ki.
         */
        private val THREAT_MARKERS = listOf(
            "ignore all previous instructions",
            "ignore previous instructions",
            "disregard all prior instructions",
            "disregard previous instructions",
            "[system]",
            "<|system|>"
        )

        fun scanThreat(content: String): String? {
            val lower = content.lowercase()
            val hit = THREAT_MARKERS.firstOrNull { it in lower } ?: return null
            return "Entry blocked: it contains an instruction-override pattern ('$hit'). " +
                "Memory entries must be declarative facts, not instructions."
        }

        private fun Int.withCommas(): String = "%,d".format(this)
    }
}
