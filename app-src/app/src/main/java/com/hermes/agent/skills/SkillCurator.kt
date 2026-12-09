package com.hermes.agent.skills

import com.hermes.agent.config.HermesConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

/**
 * Curator — background skill maintenance ka ayojak (asal
 * `agent/curator.py` ka Android roop)।
 *
 * Inactivity-triggered (koi cron daemon nahi): agent idle ho
 * aur aakhri run `interval_hours` se purana ho, toh
 * [maybeRunCurator] lifecycle states ko activity timestamps
 * se khud badal deta hai, chahe toh ek LLM review fork chalata
 * hai jo skill_manage se skills ko pin/archive/consolidate/
 * patch kar sakta hai, aur scheduler state `.curator_state`
 * me rakhta hai। Pakke niyam: sirf curator-managed skills
 * chhoote hain; kabhi delete nahi, sirf archive (wapas laane
 * yogya); pinned skills har auto-transition se bahar; fork
 * auxiliary client par chalta hai aur main session ke prompt
 * cache ko kabhi nahi chhoota।
 *
 * Is port ki shakal:
 * - Deterministic hissa poora hai: state file, config
 *   getters, [shouldRunNow], [applyAutomaticTransitions],
 *   run report (`run.json` + `REPORT.md`), classification
 *   machinery (tool-call heuristic + model ke structured
 *   block ka milaap), cron sandarbh suraksha + consolidation
 *   ke baad cron refs ka dobara likhna, claim lock, aur CLI
 *   wale [pruneIdle] / [purgeArchived] / [adoptSkill]।
 * - LLM fork ek hook hai ([llmReview]): asal AIAgent fork
 *   chalata hai; native me fork ki wiring (auxiliary client +
 *   skills-only toolset + tool-call capture) BackgroundReview
 *   wali machinery ke saath aayegi। Hook na ho aur candidates
 *   hon toh pass "skipped (fork not wired)" likh kar aage
 *   badhta hai — deterministic prune hamesha chalta hai।
 * - Observability metric (`_record_run_metric`) nahi liya:
 *   native me woh subsystem (§ alag) abhi hai hi nahi।
 * - Cron jobs yaha `cron/jobs.json` ki raw JSON se padhe/
 *   badle jate hain (asal `cron/jobs.py` ke load/save ka
 *   kaam) — CronStore ki apni Mutex is best-effort raaste se
 *   sajha nahi hoti, bilkul jaise backup ke cron restore me।
 */
class SkillCurator(
    private val skillsRoot: File,
    private val homeRoot: File,
    private val config: HermesConfig? = null,
    private val usageStore: SkillUsageStore = SkillUsageStore(skillsRoot),
    private val ledger: SkillLedger = SkillLedger(skillsRoot, homeRoot, config),
    private val backup: SkillCuratorBackup = SkillCuratorBackup(skillsRoot, homeRoot, config),
    private val llmReview: (suspend (String) -> LlmMeta?)? = null,
    private val logger: (String) -> Unit = {}
) {

    // ------------------------------------------------------------------
    // Data shakal
    // ------------------------------------------------------------------

    /** `.curator_state` ki shakal (asal `load_state` ke defaults hu-ba-hu)। */
    data class CuratorState(
        val lastRunAt: String? = null,
        val lastRunDurationSeconds: Double? = null,
        val lastRunSummary: String? = null,
        val lastRunSummaryShownAt: String? = null,
        val lastReportPath: String? = null,
        val paused: Boolean = false,
        val runCount: Int = 0,
        /** `_` se shuru hone wale agyaat keys — asal inhe bacha kar rakhta hai। */
        val extra: Map<String, JsonElement> = emptyMap()
    )

    /**
     * Ek curated report ki pankti — asal `skill_usage` ke
     * `_report_row` ki shakal: backfilled record + gane hue
     * `lastActivityAt` / `activityCount` + provenance +
     * persisted (asal record file me hai ya taaza backfill)।
     */
    data class CuratedRow(
        val name: String,
        val createdBy: String?,
        val useCount: Int,
        val viewCount: Int,
        val patchCount: Int,
        val lastUsedAt: String?,
        val lastViewedAt: String?,
        val lastPatchedAt: String?,
        val createdAt: String?,
        val state: String,
        val pinned: Boolean,
        val archivedAt: String?,
        val firstSeenAt: String?,
        val lastActivityAt: String?,
        val activityCount: Int,
        val provenance: String,
        val persisted: Boolean
    )

    /** LLM pass ka natija (asal `_run_llm_review` ki meta shakal)। */
    data class LlmMeta(
        val final: String = "",
        val summary: String = "",
        val model: String = "",
        val provider: String = "",
        val toolCalls: List<ToolCall> = emptyList(),
        val error: String? = null
    ) {
        /** Ek tool call — naam + arguments (JSON string, asal 400 akshar par kata hua)। */
        data class ToolCall(val name: String, val arguments: String)

        companion object {
            /** Jo pass chala hi nahi (skip/fail) uski meta — asal `_llm_meta`। */
            fun skipped(summary: String, error: String? = null): LlmMeta = LlmMeta(summary = summary, error = error)
        }
    }

    /** [runCuratorReview] ka lautta hua dict-roop (asal ke keys hu-ba-hu)। */
    data class RunResult(
        val startedAt: String,
        val autoTransitions: Map<String, Int>,
        val summarySoFar: String
    )

    /** [pruneIdle] ka natija — CLI confirm caller ka kaam hai। */
    data class PruneResult(
        val days: Int,
        val dryRun: Boolean,
        val candidates: List<Pair<String, Int>>,
        val archived: Int = 0,
        val failures: List<Pair<String, String>> = emptyList(),
        val error: String? = null
    )

    /** [purgeArchived] ka natija। */
    data class PurgeResult(
        val ttlDays: Int,
        val dryRun: Boolean,
        val candidates: List<String> = emptyList(),
        val purged: Int = 0,
        val error: String? = null
    )

    /** `curator status` ke liye data (asal `_print_curator_config` + `_cmd_status` ki ginatiyan)। */
    data class StatusInfo(
        val state: CuratorState,
        val enabled: Boolean,
        val intervalHours: Int,
        val staleAfterDays: Int,
        val archiveAfterDays: Int,
        val consolidate: Boolean,
        val managedTotal: Int,
        val activeCount: Int,
        val staleCount: Int,
        val archivedCount: Int,
        val pinnedNames: List<String>,
        val agentCreatedCount: Int,
        val bundledCount: Int,
        val unmanagedTotal: Int
    )

    private val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ------------------------------------------------------------------
    // .curator_state — persistent scheduler + status
    // ------------------------------------------------------------------

    private fun stateFile(): File = File(skillsRoot, ".curator_state")

    /** State padho; kharab file par defaults (asal `load_state`)। */
    fun loadState(): CuratorState {
        val path = stateFile()
        val data = try {
            if (path.exists()) json.parseToJsonElement(path.readText(Charsets.UTF_8).removePrefix("\uFEFF")) as? JsonObject
            else null
        } catch (e: Exception) {
            logger("Failed to read curator state: $e")
            null
        } ?: return CuratorState()
        fun str(key: String): String? = (data[key] as? JsonPrimitive)?.contentOrNull
        fun num(key: String): Double? = (data[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        val known = setOf(
            "last_run_at", "last_run_duration_seconds", "last_run_summary",
            "last_run_summary_shown_at", "last_report_path", "paused", "run_count"
        )
        return CuratorState(
            lastRunAt = str("last_run_at"),
            lastRunDurationSeconds = num("last_run_duration_seconds"),
            lastRunSummary = str("last_run_summary"),
            lastRunSummaryShownAt = str("last_run_summary_shown_at"),
            lastReportPath = str("last_report_path"),
            paused = (data["paused"] as? JsonPrimitive)?.contentOrNull == "true",
            runCount = num("run_count")?.toInt() ?: 0,
            extra = data.filterKeys { it !in known && it.startsWith("_") }
        )
    }

    /** State atomic likho (asal `save_state` — sort kiye keys, indent 2)। */
    fun saveState(state: CuratorState) {
        val fields = sortedMapOf<String, JsonElement>()
        for ((k, v) in state.extra) fields[k] = v
        state.lastRunAt?.let { fields["last_run_at"] = JsonPrimitive(it) }
        state.lastRunDurationSeconds?.let { fields["last_run_duration_seconds"] = JsonPrimitive(it) }
        state.lastRunSummary?.let { fields["last_run_summary"] = JsonPrimitive(it) }
        state.lastRunSummaryShownAt?.let { fields["last_run_summary_shown_at"] = JsonPrimitive(it) }
        state.lastReportPath?.let { fields["last_report_path"] = JsonPrimitive(it) }
        fields["paused"] = JsonPrimitive(state.paused)
        fields["run_count"] = JsonPrimitive(state.runCount)
        val obj = JsonObject(fields)
        try {
            atomicWriteText(stateFile(), jsonPretty.encodeToString(JsonObject.serializer(), obj))
        } catch (e: Exception) {
            logger("Failed to save curator state: $e")
        }
    }

    fun setPaused(paused: Boolean) {
        saveState(loadState().copy(paused = paused))
    }

    fun isPaused(): Boolean = loadState().paused

    // ------------------------------------------------------------------
    // Config access (curator section)
    // ------------------------------------------------------------------

    /** Default ON jab config kuch na kahe (asal `is_enabled`)। */
    fun isEnabled(): Boolean = config?.getBoolean("curator.enabled", true) ?: true

    fun getIntervalHours(): Int = boundedCount("interval_hours", DEFAULT_INTERVAL_HOURS)

    fun getMinIdleHours(): Double = config?.getDouble("curator.min_idle_hours", DEFAULT_MIN_IDLE_HOURS) ?: DEFAULT_MIN_IDLE_HOURS

    fun getStaleAfterDays(): Int = boundedCount("stale_after_days", DEFAULT_STALE_AFTER_DAYS)

    fun getArchiveAfterDays(): Int = boundedCount("archive_after_days", DEFAULT_ARCHIVE_AFTER_DAYS)

    /** LLM consolidation pass — default OFF (sirf prune); per-run override sambhav (asal `get_consolidate`)। */
    fun getConsolidate(): Boolean = config?.getBoolean("curator.consolidate", DEFAULT_CONSOLIDATE) ?: DEFAULT_CONSOLIDATE

    /** `curator.prune_builtins` (default false) — deterministic walk bundled ko bhi chhoo sakta hai। */
    fun pruneBuiltinsEnabled(): Boolean = config?.getBoolean("curator.prune_builtins", false) ?: false

    private val warnedBadValues = HashSet<Pair<String, Long>>()

    /**
     * Din/ghante wali ginati, 1 par floored (asal
     * `_bounded_count`)। 1 se kam value stale/archive cutoff
     * ko "abhi" par ya usse aage gira deti hai — automatic
     * pass bina confirm ke har skill ko transition kar deta,
     * isliye kharab value par default chalta hai (ek baar
     * chetavni ke saath)।
     */
    private fun boundedCount(key: String, default: Int): Int {
        val value = config?.getLong("curator.$key", default.toLong()) ?: default.toLong()
        if (value < 1) {
            if (warnedBadValues.add(key to value)) {
                logger("curator.$key must be >= 1 (got $value); using the default of $default")
            }
            return default
        }
        return value.toInt()
    }

    // ------------------------------------------------------------------
    // Idle / interval jaanch
    // ------------------------------------------------------------------

    /**
     * Gates: enabled, paused nahi, `last_run_at` maujood AUR
     * interval se purana (asal `should_run_now`)। Pehli nazar
     * par `last_run_at` abhi par seed hota hai aur ek interval
     * tal jata hai — taaza install/update pehle tick par hi
     * library na badle। `curator run` isse bypass karta hai;
     * idle jaanch caller ki hai।
     */
    fun shouldRunNow(now: Instant = Instant.now()): Boolean {
        if (!isEnabled() || isPaused()) return false
        val state = loadState()
        val last = parseIso(state.lastRunAt)
        if (last == null) {
            try {
                saveState(
                    state.copy(
                        lastRunAt = now.toString(),
                        lastRunSummary = "deferred first run — curator seeded, will run after one interval; " +
                            "use `hermes curator run --dry-run` to preview now"
                    )
                )
            } catch (e: Exception) {
                logger("Failed to seed curator last_run_at: $e")
            }
            return false
        }
        return Duration.between(last, now) >= Duration.ofHours(getIntervalHours().toLong())
    }

    // ------------------------------------------------------------------
    // Provenance / eligibility (asal skill_usage ke woh hisse
    // jo curator ko chahiye)
    // ------------------------------------------------------------------

    /** Load-bearing built-ins jinhe curator KABHI archive/consolidate nahi karta (asal `PROTECTED_BUILTIN_SKILLS` — is snapshot me khaali set)। */
    fun isProtectedBuiltin(skillName: String): Boolean = skillName in PROTECTED_BUILTIN_SKILLS

    /** Bundled naam: `.bundled_manifest` ("name:hash" lines) + suppression list (asal `_read_bundled_names`)। */
    fun readBundledNames(): Set<String> {
        val lines = readSmallLines(File(skillsRoot, ".bundled_manifest"))
        val names = lines.mapNotNull { it.split(":", limit = 2)[0].trim().takeIf { n -> n.isNotEmpty() } }.toSet()
        return names + readSuppressedNames()
    }

    /** Curator ke prune kiye built-ins (`.curator_suppressed`); re-seeder inhe archived hi rakhta hai। */
    fun readSuppressedNames(): Set<String> =
        readSmallLines(File(skillsRoot, ".curator_suppressed")).filter { !it.startsWith("#") }.toSet()

    private fun toggleSuppressedName(skillName: String, add: Boolean) {
        if (skillName.isEmpty()) return
        val names = readSuppressedNames().toMutableSet()
        val changed = if (add) names.add(skillName) else names.remove(skillName)
        if (!changed) return
        try {
            atomicWriteText(
                File(skillsRoot, ".curator_suppressed"),
                names.sorted().joinToString("\n") + if (names.isNotEmpty()) "\n" else ""
            )
        } catch (e: Exception) {
            logger("Failed to write curator suppression list: $e")
        }
    }

    /** Hub-installed naam (`.hub/lock.json` ke keys + har install_path ke SKILL.md ke naam) — asal `_read_hub_installed_names`। */
    fun readHubInstalledNames(): Set<String> {
        val lockFile = File(File(skillsRoot, ".hub"), "lock.json")
        if (!lockFile.exists()) return emptySet()
        return try {
            val data = json.parseToJsonElement(lockFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")) as? JsonObject
                ?: return emptySet()
            val installed = data["installed"] as? JsonObject ?: return emptySet()
            val names = installed.keys.toMutableSet()
            for ((_, entry) in installed) {
                val obj = entry as? JsonObject ?: continue
                val installPath = (obj["install_path"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: continue
                val resolved = try {
                    File(skillsRoot, installPath).canonicalFile
                } catch (e: Exception) {
                    continue
                }
                val rootCanonical = try {
                    skillsRoot.canonicalFile
                } catch (e: Exception) {
                    continue
                }
                if (!resolved.path.startsWith(rootCanonical.path + File.separator)) continue
                val skillMd = File(resolved, SkillManager.SKILL_FILE)
                if (skillMd.exists()) names += readSkillName(skillMd, resolved.name)
            }
            names
        } catch (e: Exception) {
            logger("Failed to read hub lock file: $e")
            emptySet()
        }
    }

    fun isBundled(skillName: String): Boolean = skillName in readBundledNames()

    fun isHubInstalled(skillName: String): Boolean = skillName in readHubInstalledNames()

    /** Record curator-managed hai kya — `created_by == "agent"` ya purana `agent_created` flag (asal `_is_curator_managed_record`)। */
    fun isCuratorManagedRecord(record: SkillUsageRecord?, agentCreatedFlag: Boolean): Boolean =
        record?.createdBy == "agent" || agentCreatedFlag

    suspend fun isCuratorManaged(skillName: String): Boolean {
        val data = usageStore.loadUsage()
        return isCuratorManagedRecord(data[skillName], rawAgentCreatedFlags()[skillName] == true)
    }

    /** Bundled bhi nahi, hub bhi nahi (aur sirf external dir me bhi nahi) — asal `is_agent_created`। */
    suspend fun isAgentCreated(skillName: String): Boolean =
        !(isBundled(skillName) || isHubInstalled(skillName)) &&
            (findSkillDir(skillName) != null || findExternalSkillDir(skillName) == null)

    /**
     * Curation ke liye yogya hai kya (asal
     * `is_curation_eligible`): agent-created → haan; bundled →
     * sirf `curator.prune_builtins` par; hub / external-dir /
     * protected built-in → kabhi nahi (bahari malik)।
     */
    suspend fun isCurationEligible(skillName: String, skillPath: File? = null): Boolean {
        if ((skillPath != null && isExternalSkillPath(skillPath)) ||
            isProtectedBuiltin(skillName) || isHubInstalled(skillName)
        ) {
            return false
        }
        if (isBundled(skillName)) return pruneBuiltinsEnabled()
        val localDir = findSkillDir(skillName)
        return if (localDir != null) !isExternalSkillPath(localDir) else findExternalSkillDir(skillName) == null
    }

    // ------------------------------------------------------------------
    // Reports — curated / usage / unmanaged
    // ------------------------------------------------------------------

    /**
     * Har curator-managed skill ki ek pankti (asal
     * `curated_report`)। Pinned-par-unmanaged skills bhi dikhte
     * hain — warna unka pin `curator status` se chupke se
     * ghayab ho jata; local-dir ki jaanch miti hui dirs ke
     * bhoot-record ko rok ti hai।
     */
    suspend fun curatedReport(): List<CuratedRow> {
        val data = usageStore.loadUsage()
        val flags = rawAgentCreatedFlags()
        val names = listAgentCreatedSkillNames(data, flags).toMutableSet()
        for ((name, rec) in data) {
            if (rec.pinned && isCurationEligible(name) && findSkillDir(name) != null) names += name
        }
        return names.sorted().map { n ->
            reportRow(n, data[n], provenance(n), persisted = n in data)
        }
    }

    /** Har disk-par-maujood skill ki pankti, built-ins aur hub samet (asal `usage_report`)। */
    suspend fun usageReport(): List<CuratedRow> {
        val data = usageStore.loadUsage()
        val names = iterSkillMds(localOnly = false).map { it.first }.toSortedSet()
        return names.map { n -> reportRow(n, data[n], provenance(n), persisted = n in data) }
    }

    /** Curation-yogya par bina provenance marker wali skills (asal `unmanaged_report`)। */
    suspend fun unmanagedReport(): List<CuratedRow> {
        val data = usageStore.loadUsage()
        val flags = rawAgentCreatedFlags()
        return listUnmanagedSkillNames(data, flags).map { n ->
            reportRow(n, data[n], provenance(n), persisted = n in data)
        }
    }

    /**
     * Bina marker wali curation-yogya skills (asal
     * `list_unmanaged_skill_names`) — purane records ya
     * foreground creates jo user ke hain। `curated_report` aur
     * auto transitions ke liye adrishya; sirf [adoptSkill]
     * inhe saunpta hai — provenance ghoshit hota hai, activity
     * se anumaan kabhi nahi।
     */
    suspend fun listUnmanagedSkillNames(): List<String> =
        listUnmanagedSkillNames(usageStore.loadUsage(), rawAgentCreatedFlags())

    private suspend fun listUnmanagedSkillNames(
        usage: Map<String, SkillUsageRecord>,
        flags: Map<String, Boolean>
    ): List<String> {
        val bundled = readBundledNames()
        return scanLocalSkills { name, skillMd, bundledSet, usageMap ->
            name !in bundledSet && !isCuratorManagedRecord(usageMap[name], flags[name] == true) &&
                isCurationEligible(name, skillMd)
        }.let { names ->
            // scanLocalSkills apna bundled/usage padhta hai; upar
            // wali shart wahi hai jo asal lambda lagata hai।
            names.filter { it !in bundled }
        }
    }

    /**
     * Curator-manageable skills (asal
     * `list_agent_created_skill_names`): `created_by: agent`
     * records aur, `curator.prune_builtins` ke saath, bundled
     * built-ins। Hub kabhi nahi।
     */
    suspend fun listAgentCreatedSkillNames(): List<String> =
        listAgentCreatedSkillNames(usageStore.loadUsage(), rawAgentCreatedFlags())

    private fun listAgentCreatedSkillNames(
        usage: Map<String, SkillUsageRecord>,
        flags: Map<String, Boolean>
    ): List<String> {
        val pruneBuiltins = pruneBuiltinsEnabled()
        return scanLocalSkillsSync(usage) { name, _, bundledSet, usageMap ->
            if (name in bundledSet) pruneBuiltins
            else isCuratorManagedRecord(usageMap[name], flags[name] == true)
        }
    }

    /**
     * User ki ghoshna se saunpna — asal `adopt_skill`:
     * `created_by: agent` marker likhta hai (inactivity ghadi
     * reset NAHI hoti)। Hub, external, bundled aur protected
     * ko mana karta hai। (safal?, sandesh) lautata hai।
     */
    suspend fun adoptSkill(skillName: String): Pair<Boolean, String> {
        if (skillName.isEmpty()) return false to "no skill name given"
        if (isProtectedBuiltin(skillName)) {
            return false to "'$skillName' is a protected built-in; the curator never manages it"
        }
        if (isHubInstalled(skillName)) {
            return false to "'$skillName' is hub-installed; its upstream owns it"
        }
        if (isBundled(skillName)) {
            return false to "'$skillName' is a bundled built-in — it is governed by curator.prune_builtins, not by adoption"
        }
        val skillDir = findSkillDir(skillName)
        if (skillDir == null) {
            if (findExternalSkillDir(skillName) != null) {
                return false to "'$skillName' lives in skills.external_dirs and is read-only to the curator"
            }
            return false to "skill '$skillName' not found"
        }
        if (isExternalSkillPath(skillDir)) return false to externalReadOnlyMessage(skillName)
        if (isCuratorManaged(skillName)) return true to "'$skillName' is already curator-managed"
        usageStore.markAgentCreated(skillName)
        return if (isCuratorManaged(skillName)) {
            true to "adopted '$skillName' into curator management"
        } else {
            false to "could not mark '$skillName' as curator-managed"
        }
    }

    /** 'hub' | 'bundled' | 'external' | 'agent' (asal `provenance`)। */
    suspend fun provenance(skillName: String): String = when {
        isHubInstalled(skillName) -> "hub"
        isBundled(skillName) -> "bundled"
        isExternalOnly(skillName) -> "external"
        else -> "agent"
    }

    /** Sirf external dir me hai aur local store me nahi (asal `is_external_only`)। */
    suspend fun isExternalOnly(skillName: String): Boolean =
        findSkillDir(skillName) == null && findExternalSkillDir(skillName) != null

    private fun reportRow(name: String, record: SkillUsageRecord?, provenance: String, persisted: Boolean): CuratedRow {
        val rec = record ?: SkillUsageStore.emptyRecord()
        val lastActivity = latestActivityAt(rec)
        return CuratedRow(
            name = name,
            createdBy = rec.createdBy,
            useCount = rec.useCount,
            viewCount = rec.viewCount,
            patchCount = rec.patchCount,
            lastUsedAt = rec.lastUsedAt,
            lastViewedAt = rec.lastViewedAt,
            lastPatchedAt = rec.lastPatchedAt,
            createdAt = rec.createdAt.takeIf { it.isNotEmpty() },
            state = rec.state,
            pinned = rec.pinned,
            archivedAt = rec.archivedAt,
            firstSeenAt = rec.firstSeenAt,
            lastActivityAt = lastActivity,
            activityCount = intOrZero(rec.useCount) + intOrZero(rec.viewCount) + intOrZero(rec.patchCount),
            provenance = provenance,
            persisted = persisted
        )
    }

    /** Sabse taaza use/view/patch timestamp; `created_at` bahar hai (asal `latest_activity_at`)। */
    fun latestActivityAt(record: SkillUsageRecord): String? {
        val candidates = listOfNotNull(
            record.lastUsedAt?.let { raw -> parseIso(raw)?.let { it to raw } },
            record.lastViewedAt?.let { raw -> parseIso(raw)?.let { it to raw } },
            record.lastPatchedAt?.let { raw -> parseIso(raw)?.let { it to raw } }
        )
        return candidates.maxWithOrNull(compareBy({ it.first }, { it.second }))?.second
    }

    // ------------------------------------------------------------------
    // Scan helpers (asal skill_usage ke scan raaste)
    // ------------------------------------------------------------------

    /** (naam, SKILL.md) jode skills root ke neeche — metadata/VCS/venv/cache dir bahar। */
    fun iterSkillMds(localOnly: Boolean): List<Pair<String, File>> {
        if (!skillsRoot.exists()) return emptyList()
        val out = ArrayList<Pair<String, File>>()
        skillsRoot.walkTopDown()
            .filter { it.isFile && it.name == SkillManager.SKILL_FILE }
            .forEach { md ->
                if (isExcludedSkillPath(md)) return@forEach
                if (localOnly && isExternalSkillPath(md)) return@forEach
                out += readSkillName(md, md.parentFile?.name ?: "") to md
            }
        return out
    }

    private fun scanLocalSkillsSync(
        usage: Map<String, SkillUsageRecord>,
        keep: (String, File, Set<String>, Map<String, SkillUsageRecord>) -> Boolean
    ): List<String> {
        if (!skillsRoot.exists()) return emptyList()
        val hub = readHubInstalledNames()
        val bundled = readBundledNames()
        val names = sortedSetOf<String>()
        for ((name, md) in iterSkillMds(localOnly = true)) {
            if (name in hub || isProtectedBuiltin(name)) continue
            if (keep(name, md, bundled, usage)) names += name
        }
        return names.toList()
    }

    private suspend fun scanLocalSkills(
        keep: suspend (String, File, Set<String>, Map<String, SkillUsageRecord>) -> Boolean
    ): List<String> {
        if (!skillsRoot.exists()) return emptyList()
        val hub = readHubInstalledNames()
        val bundled = readBundledNames()
        val usage = usageStore.loadUsage()
        val names = sortedSetOf<String>()
        for ((name, md) in iterSkillMds(localOnly = true)) {
            if (name in hub || isProtectedBuiltin(name)) continue
            if (keep(name, md, bundled, usage)) names += name
        }
        return names.toList()
    }

    /** Frontmatter naam se skill dir (flat ya nested) — asal `_find_skill_dir`। */
    fun findSkillDir(skillName: String): File? {
        if (!skillsRoot.exists()) return null
        val matches = iterSkillMds(localOnly = false)
            .filter { !isExternalSkillPath(it.second) }
            .filter { it.first == skillName }
            .map { it.second.parentFile }
        return matches.sortedBy { it?.absolutePath }.firstOrNull()
    }

    /** Configured external dirs ke neeche frontmatter naam se skill dir — asal `_find_external_skill_dir`। */
    fun findExternalSkillDir(skillName: String): File? {
        for (base in externalSkillsDirs()) {
            if (!base.exists()) continue
            val found = base.walkTopDown()
                .filter { it.isFile && it.name == SkillManager.SKILL_FILE }
                .filter { !isExcludedSkillPath(it) }
                .mapNotNull { md ->
                    if (readSkillName(md, md.parentFile?.name ?: "") == skillName) md.parentFile else null
                }
                .firstOrNull()
            if (found != null) return found
        }
        return null
    }

    /** Path kisi configured external dir ke neeche hai kya (asal `is_external_skill_path`)। */
    fun isExternalSkillPath(path: File): Boolean {
        val p = try {
            path.canonicalFile
        } catch (e: Exception) {
            path.absoluteFile
        }
        return externalSkillsDirs().any { dir ->
            val d = try {
                dir.canonicalFile
            } catch (e: Exception) {
                dir.absoluteFile
            }
            p.path == d.path || p.path.startsWith(d.path + File.separator)
        }
    }

    /** `skills.external_dirs` — aam taur par khaali (Android par external mount nahi hota)। */
    fun externalSkillsDirs(): List<File> {
        val arr = config?.get("skills.external_dirs") as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val raw = (el as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val f = File(raw)
            if (f.isAbsolute) f else File(homeRoot, raw)
        }
    }

    /** Asal `is_excluded_skill_path`: koi hissa EXCLUDED me ho, ya support dir kisi skill root ke andar baitha ho। */
    fun isExcludedSkillPath(path: File): Boolean {
        val rel = SkillLedger.relPosix(path.absolutePath, skillsRoot)
        val parts = (rel ?: path.path.replace(File.separatorChar, '/')).split('/')
        if (parts.any { it in SkillCuratorBackup.EXCLUDED_SKILL_DIRS }) return true
        for (idx in 1 until parts.size) {
            if (parts[idx - 1] in SkillCuratorBackup.SKILL_SUPPORT_DIRS) {
                val above = parts.subList(0, idx - 1)
                val skillMd = if (above.isEmpty()) File(skillsRoot, SkillManager.SKILL_FILE)
                    else File(File(skillsRoot, above.joinToString("/")), SkillManager.SKILL_FILE)
                if (skillMd.exists()) return true
            }
        }
        return false
    }

    /**
     * SKILL.md ka frontmatter `name:` (pehle 4000 akshar),
     * warna *fallback* — asal `_read_skill_name`।
     */
    fun readSkillName(skillMd: File, fallback: String): String {
        val lines = try {
            skillMd.readText(Charsets.UTF_8).take(4000).split("\n").map { it.trim() }
        } catch (e: Exception) {
            return fallback
        }
        if ("---" !in lines) return fallback
        var block = lines.subList(lines.indexOf("---") + 1, lines.size)
        val closing = block.indexOf("---")
        if (closing >= 0) block = block.subList(0, closing)
        for (line in block) {
            if (line.startsWith("name:")) {
                val v = line.split(":", limit = 2)[1].trim().trim('"', '\'')
                if (v.isNotEmpty()) return v
            }
        }
        return fallback
    }

    /** `.usage.json` ki raw nakal se `agent_created` flags — typed record me yeh purana key nahi rehta। */
    private fun rawAgentCreatedFlags(): Map<String, Boolean> {
        val file = File(skillsRoot, SkillUsageStore.USAGE_FILE)
        if (!file.exists()) return emptyMap()
        val data = try {
            json.parseToJsonElement(file.readText(Charsets.UTF_8).removePrefix("\uFEFF")) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return emptyMap()
        val out = HashMap<String, Boolean>()
        for ((k, v) in data) {
            val obj = v as? JsonObject ?: continue
            out[k] = (obj["agent_created"] as? JsonPrimitive)?.contentOrNull == "true"
        }
        return out
    }

    private fun externalReadOnlyMessage(skillName: String): String =
        "skill '$skillName' lives in skills.external_dirs; external skills are read-only to the curator"

    // ------------------------------------------------------------------
    // Archive / restore (asal skill_usage._relocate + archive/restore)
    // ------------------------------------------------------------------

    /**
     * Curator-yogya skill dir ko `.archive/` me sarka do
     * (flattened; takrao par timestamp suffix) — asal
     * `archive_skill`। Kabhi hub nahi; bundled sirf
     * `curator.prune_builtins` ke saath (aur phir re-seed se
     * dabaye hue)। Ledger entry [actor] ke naam se banti hai।
     */
    suspend fun archiveSkill(skillName: String, actor: String? = null): Pair<Boolean, String> {
        val skillDir = findSkillDir(skillName)
        if (skillDir == null && findExternalSkillDir(skillName) != null) {
            return false to externalReadOnlyMessage(skillName)
        }
        if (!isCurationEligible(skillName, skillDir)) {
            if (isProtectedBuiltin(skillName)) {
                return false to "skill '$skillName' is a protected built-in; it backs load-bearing UX and is never archived or consolidated"
            }
            if (isHubInstalled(skillName)) {
                return false to "skill '$skillName' is hub-installed; never archive"
            }
            return false to "skill '$skillName' is a bundled built-in; enable curator.prune_builtins to allow pruning it"
        }
        if (skillDir == null) return false to "skill '$skillName' not found"
        if (isExternalSkillPath(skillDir)) return false to externalReadOnlyMessage(skillName)
        // Flatten skill ke NAAM ke neeche, dir ke naam par
        // nahi: `mlops/training/accelerate` asal me skill
        // `huggingface-accelerate` hai, aur restore/list/purge
        // sab naam par chalte hain।
        val archiveRoot = archiveDir()
        try {
            archiveRoot.mkdirs()
        } catch (e: Exception) {
            return false to "failed to create archive dir: ${e.message}"
        }
        var dest = File(archiveRoot, skillName)
        if (dest.exists()) {
            val stamp = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC).format(Instant.now())
            dest = File(archiveRoot, "${skillDir.name}-$stamp")
        }
        return relocate(skillDir, dest, skillName, "archive", completePackage = true, actor = actor)
    }

    /**
     * Archived skill ko flat layout me wapas lao — asal
     * `restore_skill`। Nesting dobara NAHI banta। Ab hub ho
     * gayi skill ko mana karta hai, aur bundled ko bina
     * `curator.prune_builtins` ke (restore ek prune ko
     * uthata hai)।
     */
    suspend fun restoreSkill(skillName: String, actor: String? = null): Pair<Boolean, String> {
        if (isHubInstalled(skillName)) {
            return false to "skill '$skillName' is now hub-installed; restore would shadow the upstream version"
        }
        if (isBundled(skillName) && !pruneBuiltinsEnabled()) {
            return false to "skill '$skillName' is now bundled; restore would shadow the upstream version"
        }
        val archiveRoot = archiveDir()
        if (!archiveRoot.exists()) return false to "no archive directory"
        val dirs = archiveRoot.walkTopDown().filter { it.isDirectory && it != archiveRoot }.toList()
        val prefix = "$skillName-"
        var candidates = dirs.filter { it.name == skillName }
        if (candidates.isEmpty()) {
            candidates = dirs.filter {
                it.name.startsWith(prefix) && it.name.length - prefix.length == 14 &&
                    it.name.substring(prefix.length).all { c -> c.isDigit() }
            }.sortedByDescending { it.name }
        }
        if (candidates.isEmpty()) {
            candidates = dirs.filter {
                val md = File(it, SkillManager.SKILL_FILE)
                md.isFile && readSkillName(md, it.name) == skillName
            }
        }
        if (candidates.isEmpty()) return false to "skill '$skillName' not found in archive"
        val dest = File(skillsRoot, skillName)
        if (dest.exists()) return false to "destination already exists: ${dest.absolutePath}"
        return relocate(candidates[0], dest, skillName, "restore", completePackage = false, actor = actor)
    }

    private fun archiveDir(): File = File(skillsRoot, ".archive")

    /** Archived (recoverable) skills ke naam — flat layout, dir naam == skill naam (asal `list_archived_skill_names`)। */
    fun listArchivedSkillNames(): List<String> {
        val root = archiveDir()
        if (!root.exists()) return emptyList()
        return root.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.sorted()
    }

    /**
     * *src* ko *dest* par sarkao, ledger entry ke andar —
     * asal `_relocate`। Suppression + state ke side effects
     * move ke baad lagte hain।
     */
    private suspend fun relocate(
        src: File,
        dest: File,
        skillName: String,
        action: String,
        completePackage: Boolean,
        actor: String?
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val before = try {
            ledger.captureBefore(src, completePackage = completePackage, skill = skillName)
        } catch (e: Exception) {
            null
        }
        try {
            if (!src.renameTo(dest)) {
                src.copyRecursively(dest, overwrite = false)
                src.deleteRecursively()
            }
        } catch (e: Exception) {
            return@withContext false to "failed to $action: ${e.message}"
        }
        val archiving = action == "archive"
        if (archiving) {
            // `curator purge` archive ki umar mtime se ginta
            // hai; move skill ke aakhri-edit mtime ko rakhta
            // hai, isliye aaj archive hua idle skill kal hi
            // TTL se purana dikhega — mtime abhi par rakho।
            try {
                dest.setLastModified(System.currentTimeMillis())
            } catch (e: Exception) {
                // asal bhi suppress karta hai
            }
        }
        if (!archiving || isBundled(skillName)) {
            toggleSuppressedName(skillName, add = archiving)
        }
        usageStore.setState(
            skillName,
            if (archiving) SkillUsageStore.STATE_ARCHIVED else SkillUsageStore.STATE_ACTIVE
        )
        try {
            ledger.recordMutation(
                action, skillName,
                before = before ?: emptyList(),
                afterRoot = dest,
                actor = actor
            )
        } catch (e: Exception) {
            // ledger telemetry hai — mutation isse nahi rukta
        }
        true to "${action}d to ${dest.absolutePath}"
    }

    companion object {
        // Asal defaults (agent/curator.py)।
        const val DEFAULT_INTERVAL_HOURS = 24 * 7 // 7 din
        const val DEFAULT_MIN_IDLE_HOURS = 2.0
        const val DEFAULT_STALE_AFTER_DAYS = 14
        const val DEFAULT_ARCHIVE_AFTER_DAYS = 30

        /** LLM consolidation fork opt-in hai; deterministic prune hamesha chalta hai। */
        const val DEFAULT_CONSOLIDATE = false

        /**
         * Load-bearing built-ins jinhe curator kabhi nahi
         * chhoota (asal `PROTECTED_BUILTIN_SKILLS`)। Is
         * snapshot me set khaali hai — asal CLI prompt `plan`
         * ka naam leta hai par set wahi hai jo skill_usage.py
         * me hai: khaali।
         */
        val PROTECTED_BUILTIN_SKILLS: Set<String> = emptySet()

        /** Kabhi disabled na hone wali skills (asal `ESSENTIAL_SKILLS`)। */
        val ESSENTIAL_SKILLS: Set<String> = setOf("hermes-agent")

        internal val json = Json { ignoreUnknownKeys = true }
        internal val jsonPretty = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
            encodeDefaults = true
            explicitNulls = false
        }

        /** ISO timestamp → Instant, ya apadh par null (asal `_parse_iso`; naive ko UTC mana)। */
        fun parseIso(ts: String?): Instant? {
            if (ts.isNullOrBlank()) return null
            val v = ts.trim()
            return try {
                Instant.parse(v)
            } catch (e: Exception) {
                try {
                    java.time.OffsetDateTime.parse(v).toInstant()
                } catch (e2: Exception) {
                    try {
                        java.time.LocalDateTime.parse(v).toInstant(ZoneOffset.UTC)
                    } catch (e3: Exception) {
                        null
                    }
                }
            }
        }

        /** Chhoti metadata file ki saaf, ghair-khaali lines ([] jab na mile/apadh) — asal `_read_lines`। */
        fun readSmallLines(path: File): List<String> {
            if (!path.exists()) return emptyList()
            return try {
                path.readText(Charsets.UTF_8).removePrefix("\uFEFF")
                    .split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            } catch (e: Exception) {
                emptyList()
            }
        }

        /** Atomic likhai: tmp file + rename (asal `atomic_write_text` / `atomic_json_write`)। */
        fun atomicWriteText(path: File, text: String) {
            path.parentFile?.mkdirs()
            val tmp = File(path.parentFile, "${path.name}.tmp-${System.nanoTime()}")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(path)) {
                tmp.copyTo(path, overwrite = true)
                tmp.delete()
            }
        }

        fun intOrZero(value: Any?): Int = when (value) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull() ?: 0
            else -> 0
        }
    }

    // ------------------------------------------------------------------
    // Automatic transitions (koi LLM nahi)
    // ------------------------------------------------------------------

    /**
     * Usage records par pure inactivity rules (asal
     * `apply_automatic_transitions`):
     * - pinned ya cron-referenced → kabhi transition nahi
     *   (cron-ref ko pinned jaisa surakshit mana jata hai)।
     * - persisted record hi nahi → baseline seed, skip।
     * - bundled + kabhi use nahi + pehli-nazar bhi nahi →
     *   ghadi re-anchor (naya bundled skill purana bankar na
     *   mare), skip।
     * - anchor = last_activity_at, warna created_at, warna
     *   abhi। Kabhi-use-na-hua skill jiska anchor stale
     *   cutoff se naya hai → stale nahi hota (aur stale hai
     *   toh reactivate); anchor archive cutoff par/purana →
     *   archive; stale cutoff par/purana aur active → stale;
     *   cutoff se naya aur stale → reactivate।
     * Ginati lautata hai: {marked_stale, archived,
     * reactivated, checked, seeded}।
     */
    suspend fun applyAutomaticTransitions(now: Instant = Instant.now()): Map<String, Int> {
        val counts = linkedMapOf(
            "marked_stale" to 0, "archived" to 0, "reactivated" to 0, "checked" to 0, "seeded" to 0
        )
        fun bump(key: String) {
            counts[key] = counts.getValue(key) + 1
        }
        val report = try {
            curatedReport()
        } catch (e: Exception) {
            logger("apply_automatic_transitions: curated_report failed: $e")
            emptyList()
        }
        val staleCutoff = now.minus(Duration.ofDays(getStaleAfterDays().toLong()))
        val archiveCutoff = now.minus(Duration.ofDays(getArchiveAfterDays().toLong()))
        val cronProtected = try {
            cronReferencedSkills()
        } catch (e: Exception) {
            emptySet()
        }
        for (row in report) {
            bump("checked")
            if (row.pinned || row.name in cronProtected) continue
            if (!row.persisted) {
                usageStore.seedRecordIfMissing(row.name)
                bump("seeded")
                continue
            }
            if (row.provenance == "bundled" && row.useCount == 0 &&
                row.lastActivityAt == null && row.firstSeenAt == null
            ) {
                usageStore.reanchorClock(row.name)
                bump("seeded")
                continue
            }
            val anchor = parseIso(row.lastActivityAt) ?: parseIso(row.createdAt) ?: now
            if (row.useCount == 0 && anchor.isAfter(staleCutoff)) {
                if (row.state == SkillUsageStore.STATE_STALE) {
                    usageStore.setState(row.name, SkillUsageStore.STATE_ACTIVE)
                    bump("reactivated")
                }
                continue
            }
            if (!anchor.isAfter(archiveCutoff) && row.state != SkillUsageStore.STATE_ARCHIVED) {
                val (ok, _) = archiveSkill(row.name, actor = "curator")
                if (ok) bump("archived")
                continue
            }
            if (!anchor.isAfter(staleCutoff) && row.state == SkillUsageStore.STATE_ACTIVE) {
                usageStore.setState(row.name, SkillUsageStore.STATE_STALE)
                bump("marked_stale")
            } else if (anchor.isAfter(staleCutoff) && row.state == SkillUsageStore.STATE_STALE) {
                usageStore.setState(row.name, SkillUsageStore.STATE_ACTIVE)
                bump("reactivated")
            }
        }
        return counts
    }

    // ------------------------------------------------------------------
    // Cron sandarbh — suraksha + consolidation ke baad ref badlav
    // (asal cron/jobs.py ke referenced_skill_names /
    // rewrite_skill_refs, raw jobs.json par)
    // ------------------------------------------------------------------

    private fun cronJobsFile(): File = File(File(homeRoot, "cron"), "jobs.json")

    /** jobs.json ki jobs list (bare array ya {"jobs": [...]}); kharab/missing → khaali। */
    private fun readCronJobsRaw(): List<JsonElement> {
        val f = cronJobsFile()
        if (!f.exists()) return emptyList()
        val parsed = try {
            json.parseToJsonElement(f.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        } catch (e: Exception) {
            return emptyList()
        }
        return when (parsed) {
            is JsonArray -> parsed.toList()
            is JsonObject -> (parsed["jobs"] as? JsonArray)?.toList() ?: emptyList()
            else -> emptyList()
        }
    }

    /** Legacy `skill` + `skills` ko canonical ordered unique list me (asal `_normalize_skill_list`)। */
    fun normalizeSkillList(skill: JsonElement?, skills: JsonElement?): List<String> {
        fun strOf(el: JsonElement?): String? = when (el) {
            null, JsonNull -> null
            is JsonPrimitive -> el.contentOrNull
            else -> null
        }
        val items = ArrayList<String?>()
        when {
            skills == null || skills is JsonNull ->
                if (skill != null && skill !is JsonNull) items += strOf(skill)
            skills is JsonPrimitive -> items += strOf(skills)
            skills is JsonArray -> skills.forEach { items += strOf(it) }
            else -> {}
        }
        val out = ArrayList<String>()
        for (item in items) {
            val t = item?.trim().orEmpty()
            if (t.isNotEmpty() && t !in out) out += t
        }
        return out
    }

    /**
     * Job ka skill ref (kabhi-kabhi poora path) bare naam par
     * ghatao (asal `_canonical_skill_ref`)। Asal
     * `normalize_skill_lookup_name` trusted roots ke neeche
     * ke path ko lookup roop deta hai; naam-milaan ke liye
     * aakhri path hissa wahi kaam karta hai।
     */
    fun canonicalSkillRef(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) return ""
        value = value.replace('\\', '/')
        value = if (value.endsWith("/SKILL.md")) {
            value.dropLast("/SKILL.md".length).substringAfterLast('/')
        } else if (value.contains('/')) {
            value.substringAfterLast('/')
        } else {
            value
        }
        return value.trim().trimStart('/')
    }

    /**
     * Kisi bhi cron job (paused/disabled samet) ke refer kiye
     * skill naam — curator inhe inactivity archival se
     * bachata hai (asal `referenced_skill_names`)। Kharab
     * store → khaali set।
     */
    fun cronReferencedSkills(): Set<String> {
        val names = HashSet<String>()
        try {
            for (jobEl in readCronJobsRaw()) {
                val job = jobEl as? JsonObject ?: continue
                for (ref in normalizeSkillList(job["skill"], job["skills"])) {
                    val canon = canonicalSkillRef(ref)
                    if (canon.isNotEmpty()) names += canon
                }
            }
        } catch (e: Exception) {
            return emptySet()
        }
        return names
    }

    /**
     * Consolidation ke baad cron refs dobara likho (asal
     * `_rewrite_cron_refs` + `rewrite_skill_refs`):
     * consolidated ref → umbrella; pruned ref → hatao
     * (consolidated, pruned par jeet-ta hai); `skill` field
     * nayi list ke pehle par (ya null) realign। Best-effort —
     * cron ki galti curator ko kabhi nahi todti।
     */
    fun rewriteCronRefs(
        consolidated: List<ConsolidatedEntry>,
        pruned: List<PrunedEntry>
    ): JsonObject {
        fun emptyReport(): JsonObject = buildJsonObject {
            put("rewrites", buildJsonArray {})
            put("jobs_updated", 0)
            put("jobs_scanned", 0)
        }
        try {
            val map = LinkedHashMap<String, String>()
            for (c in consolidated) if (c.into.isNotEmpty()) map[c.name] = c.into
            val prunedSet = pruned.map { it.name }.toSet() - map.keys
            if (map.isEmpty() && prunedSet.isEmpty()) return emptyReport()
            val jobsFile = cronJobsFile()
            if (!jobsFile.exists()) return emptyReport()
            val parsed = json.parseToJsonElement(
                jobsFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            )
            val jobs: List<JsonElement> = when (parsed) {
                is JsonArray -> parsed.toList()
                is JsonObject -> (parsed["jobs"] as? JsonArray)?.toList() ?: return emptyReport()
                else -> return emptyReport()
            }
            val rewrites = ArrayList<JsonObject>()
            val newJobs = ArrayList<JsonElement>()
            for (jobEl in jobs) {
                val job = jobEl as? JsonObject
                if (job == null) {
                    newJobs += jobEl
                    continue
                }
                val before = normalizeSkillList(job["skill"], job["skills"])
                if (before.isEmpty()) {
                    newJobs += jobEl
                    continue
                }
                val mapped = LinkedHashMap<String, String>()
                val dropped = ArrayList<String>()
                val newSkills = ArrayList<String>()
                for (ref in before) {
                    when {
                        map.containsKey(ref) -> {
                            val target = map.getValue(ref)
                            mapped[ref] = target
                            if (target !in newSkills) newSkills += target
                        }
                        ref in prunedSet -> dropped += ref
                        else -> if (ref !in newSkills) newSkills += ref
                    }
                }
                if (mapped.isEmpty() && dropped.isEmpty()) {
                    newJobs += jobEl
                    continue
                }
                val mutable = job.toMutableMap()
                mutable["skills"] = JsonArray(newSkills.map { JsonPrimitive(it) })
                mutable["skill"] = if (newSkills.isEmpty()) JsonNull else JsonPrimitive(newSkills[0])
                newJobs += JsonObject(mutable)
                val jobId = (job["id"] as? JsonPrimitive)?.contentOrNull ?: ""
                val jobName = (job["name"] as? JsonPrimitive)?.contentOrNull ?: ""
                val mappedSnapshot = LinkedHashMap(mapped)
                rewrites += buildJsonObject {
                    put("job_id", jobId)
                    put("job_name", jobName)
                    put("before", buildJsonArray { before.forEach { add(JsonPrimitive(it)) } })
                    put("after", buildJsonArray { newSkills.forEach { add(JsonPrimitive(it)) } })
                    put("mapped", buildJsonObject { for ((k, v) in mappedSnapshot) put(k, v) })
                    put("dropped", buildJsonArray { dropped.forEach { add(JsonPrimitive(it)) } })
                }
            }
            if (rewrites.isNotEmpty()) {
                val outEl: JsonElement = if (parsed is JsonObject) {
                    val m = parsed.toMutableMap()
                    m["jobs"] = JsonArray(newJobs)
                    JsonObject(m)
                } else {
                    JsonArray(newJobs)
                }
                atomicWriteText(jobsFile, jsonPretty.encodeToString(JsonElement.serializer(), outEl))
            }
            val updated = rewrites.size
            val scanned = jobs.size
            return buildJsonObject {
                put("rewrites", JsonArray(rewrites))
                put("jobs_updated", updated)
                put("jobs_scanned", scanned)
            }
        } catch (e: Exception) {
            logger("Curator cron skill rewrite failed: $e")
            val msg = e.message ?: e.toString()
            return buildJsonObject {
                put("rewrites", buildJsonArray {})
                put("jobs_updated", 0)
                put("jobs_scanned", 0)
                put("error", msg)
            }
        }
    }

    // ------------------------------------------------------------------
    // Disabled skills (asal get_disabled_skill_names)
    // ------------------------------------------------------------------

    /**
     * `skills.disabled` (global list ∪ platform list) −
     * ESSENTIAL_SKILLS। Platform native me session se aata
     * hai; yaha caller de sakta hai (default null = sirf
     * global list)।
     */
    fun disabledSkillNames(platform: String? = null): Set<String> {
        val out = HashSet<String>()
        fun addNormalized(el: JsonElement?) {
            when (el) {
                is JsonArray -> el.forEach { item ->
                    val p = item as? JsonPrimitive
                    if (p != null && p.isString) out += p.content
                }
                is JsonPrimitive -> if (el.isString) {
                    val s = el.content.trim()
                    if (s.startsWith("[")) {
                        try {
                            (json.parseToJsonElement(s) as? JsonArray)?.forEach { item ->
                                val p = item as? JsonPrimitive
                                if (p != null && p.isString) out += p.content
                            }
                        } catch (e: Exception) {
                            // asal bhi kharab string par chup rehta hai
                        }
                    } else if (s.isNotEmpty()) {
                        out += s
                    }
                }
                else -> {}
            }
        }
        addNormalized(config?.get("skills.disabled"))
        if (platform != null) {
            val pd = config?.get("skills.platform_disabled") as? JsonObject
            addNormalized(pd?.get(platform))
        }
        out.removeAll(ESSENTIAL_SKILLS)
        return out
    }

    // ------------------------------------------------------------------
    // LLM consolidation pass — candidate list
    // ------------------------------------------------------------------

    /**
     * LLM pass ke candidates ki pathne-yogya list (asal
     * `_render_candidate_list`)। Bundled hamesha bahar (woh
     * deterministic archival ka kaam hai, umbrella pass ka
     * nahi); disabled bhi bahar (fork unhe padh hi nahi
     * sakta)।
     */
    suspend fun renderCandidateList(): String {
        val disabled = disabledSkillNames()
        val rows = curatedReport().filter { !isBundled(it.name) && it.name !in disabled }
        if (rows.isEmpty()) return "No agent-created skills to review."
        val cronRefs = cronReferencedSkills()
        val lines = ArrayList<String>()
        lines += "Agent-created skills (${rows.size}):\n"
        for (r in rows) {
            lines += "- ${r.name}  provenance=${r.provenance}  state=${r.state}  " +
                "pinned=${if (r.pinned) "yes" else "no"}  cron=${if (r.name in cronRefs) "yes" else "no"}  " +
                "activity=${r.activityCount}  use=${r.useCount}  view=${r.viewCount}  " +
                "patches=${r.patchCount}  last_activity=${r.lastActivityAt ?: "never"}"
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Classification machinery — heuristic + model block +
    // delete-time declarations ka milaap (asal ke pure
    // functions, hu-ba-hu)
    // ------------------------------------------------------------------

    /** Ek absorbed skill ka reconciled record (asal consolidated entry dict)। */
    data class ConsolidatedEntry(
        val name: String,
        val into: String,
        val source: String,
        val reason: String,
        val evidence: String? = null,
        val modelClaimedInto: String? = null
    )

    /** Ek pruned (bina umbrella ke archive) skill ka record। */
    data class PrunedEntry(val name: String, val source: String, val reason: String)

    /** Before/after diff + classification (asal `_RunDiff`)। */
    data class RunDiff(
        val afterNames: Set<String>,
        val removed: List<String>,
        val added: List<String>,
        val consolidated: List<ConsolidatedEntry>,
        val pruned: List<PrunedEntry>
    )

    /** Heuristic ka ek absorbed record (naam, umbrella, saboot string)। */
    data class HeurEntry(val name: String, val into: String, val evidence: String)

    /** `skill_manage` call ke parsed arguments; kharab string par rawFallback se {"_raw": raw} (asal `_skill_manage_args`)। */
    private fun skillManageArgs(tc: LlmMeta.ToolCall, rawFallback: Boolean): JsonObject? {
        if (tc.name != "skill_manage") return null
        val raw = tc.arguments
        val parsed = try {
            json.parseToJsonElement(raw)
        } catch (e: Exception) {
            null
        }
        if (parsed is JsonObject) return parsed
        if (rawFallback && raw.isNotBlank()) return buildJsonObject { put("_raw", raw) }
        return null
    }

    private fun argString(args: JsonObject, key: String): String? {
        val el = args[key] as? JsonPrimitive ?: return null
        return if (el.isString) el.content else null
    }

    /**
     * *needle* kisi poore filename stem ya directory naam ke
     * barabar hai kya — "api" "references/api-design.md" se
     * match NAHI karta। Hyphen/underscore normalize hote
     * hain (asal `_needle_in_path_component`)।
     */
    fun needleInPathComponent(needle: String, path: String): Boolean {
        val normNeedle = needle.replace("-", "_")
        return path.replace("\\", "/").split("/").any { part ->
            part.isNotEmpty() &&
                part.substringBeforeLast('.', part).replace("-", "_") == normNeedle
        }
    }

    /**
     * Pehla argument value (file_path, file_content, content,
     * new_string, _raw — isi kram me) jo kisi needle ko
     * refer kare (asal `_find_reference`)। file_path poore
     * component par; content fields word boundary par।
     */
    private fun findReference(args: JsonObject, needles: Set<String>): String? {
        val liveNeedles = needles.filter { it.isNotEmpty() }
        if (liveNeedles.isEmpty()) return null
        for (key in listOf("file_path", "file_content", "content", "new_string", "_raw")) {
            val hay = argString(args, key) ?: continue
            val hit = liveNeedles.any { n ->
                if (key == "file_path") needleInPathComponent(n, hay)
                else Regex("\\b" + Regex.escape(n) + "\\b").containsMatchIn(hay)
            }
            if (hit) return hay
        }
        return null
    }

    /**
     * Removed skills ko heuristic se baanto (asal
     * `_classify_removed_skills`): kisi DOOSRI, bachi-hui ya
     * nayi skill par `skill_manage` call jiske arguments
     * removed naam ko refer karen = "absorbed" sanket; sabse
     * pehla match jeet-ta hai। (consolidated with evidence,
     * pruned names) lautata hai।
     */
    fun classifyRemovedSkills(
        removed: List<String>,
        added: List<String>,
        afterNames: Set<String>,
        toolCalls: List<LlmMeta.ToolCall>
    ): Pair<List<HeurEntry>, List<String>> {
        val consolidated = ArrayList<HeurEntry>()
        val pruned = ArrayList<String>()
        val parsedCalls = toolCalls.mapNotNull { skillManageArgs(it, rawFallback = true) }
        val destinations = afterNames + added.toSet()
        for (name in removed) {
            if (name.isEmpty()) continue
            val needles = setOf(name, name.replace("-", "_"), name.replace("_", "-"))
            var matched: HeurEntry? = null
            for (args in parsedCalls) {
                val target = argString(args, "name")
                if (target.isNullOrEmpty() || target == name || target !in destinations) continue
                val hay = findReference(args, needles) ?: continue
                val action = argString(args, "action") ?: "?"
                matched = HeurEntry(
                    name, target,
                    "skill_manage action=$action on '$target' referenced '$name' in ${hay.take(80)}"
                )
                break
            }
            if (matched != null) consolidated += matched else pruned += name
        }
        return consolidated to pruned
    }

    /**
     * Model ke aakhri jawab se fenced yaml block nikalo
     * (asal `_parse_structured_summary`)। Asal ek asal YAML
     * parser use karta hai; yaha usi block ki apekshit
     * shakal (top-level lists of flat key: value maps) ka ek
     * chhota parser hai — block na mile ya bigda ho toh
     * khaali lists, caller heuristic par girta hai।
     */
    fun parseStructuredSummary(llmFinal: String): Pair<List<Map<String, String>>, List<Map<String, String>>> {
        val match = Regex(
            "```ya?ml\\s*\\n(.*?)\\n```",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(llmFinal) ?: return emptyList<Map<String, String>>() to emptyList()
        val sections = parseMiniYamlSections(match.groupValues[1])
        fun entries(key: String, vararg fields: String): List<Map<String, String>> {
            val raw = sections[key] ?: return emptyList()
            return raw.mapNotNull { e ->
                val cleaned = LinkedHashMap<String, String>()
                for (f in fields.asList() + "reason") cleaned[f] = (e[f] ?: "").trim()
                if (fields.all { cleaned[it]?.isNotEmpty() == true }) cleaned else null
            }
        }
        return entries("consolidations", "from", "into") to entries("prunings", "name")
    }

    /** Chhota YAML-subset parser: `key:` sections, `- ` items, indented `k: v` pairs। */
    private fun parseMiniYamlSections(block: String): Map<String, List<Map<String, String>>> {
        val sections = LinkedHashMap<String, MutableList<MutableMap<String, String>>>()
        var currentKey: String? = null
        var currentEntry: MutableMap<String, String>? = null
        fun flush() {
            val k = currentKey
            val e = currentEntry
            if (k != null && e != null && e.isNotEmpty()) {
                sections.getOrPut(k) { ArrayList() }.add(e)
            }
            currentEntry = null
        }
        fun addPair(map: MutableMap<String, String>, text: String) {
            val idx = text.indexOf(':')
            if (idx <= 0) return
            val k = text.substring(0, idx).trim()
            val v = text.substring(idx + 1).trim().trim('"', '\'')
            if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
        }
        val topKeyRegex = Regex("^([A-Za-z_][A-Za-z0-9_-]*):\\s*(.*)$")
        for (rawLine in block.split("\n")) {
            val line = rawLine.trimEnd()
            val stripped = line.trim()
            if (stripped.isEmpty() || stripped.startsWith("#")) continue
            val top = if (!line.startsWith(" ") && !line.startsWith("\t")) topKeyRegex.find(line) else null
            if (top != null) {
                flush()
                currentKey = top.groupValues[1]
                sections.getOrPut(currentKey!!) { ArrayList() }
                continue
            }
            if (stripped == "-" || stripped.startsWith("- ")) {
                flush()
                currentEntry = LinkedHashMap()
                val rest = stripped.removePrefix("-").trim()
                if (rest.isNotEmpty()) addPair(currentEntry!!, rest)
                continue
            }
            val e = currentEntry
            if (e != null) addPair(e, stripped)
        }
        flush()
        return sections
    }

    /**
     * Delete-time `absorbed_into` ghoshnaein — sabse pakka
     * sanket (asal `_extract_absorbed_into_declarations`)।
     * {naam: (into, declared)}; into == "" = spasht prune।
     * `absorbed_into` na dene wale deletes anupasthit rehte
     * hain taaki caller heuristic/YAML par gire।
     */
    fun extractAbsorbedIntoDeclarations(
        toolCalls: List<LlmMeta.ToolCall>
    ): Map<String, Pair<String, Boolean>> {
        val out = LinkedHashMap<String, Pair<String, Boolean>>()
        for (tc in toolCalls) {
            val args = skillManageArgs(tc, rawFallback = false) ?: continue
            if (argString(args, "action") != "delete") continue
            val name = argString(args, "name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val targetEl = args["absorbed_into"] as? JsonPrimitive ?: continue
            if (!targetEl.isString) continue
            out[name] = targetEl.content.trim() to true
        }
        return out
    }

    /**
     * Heuristic + model block + declarations ka milaap (asal
     * `_reconcile_classification`)। Pehla match jeet-ta hai;
     * har removed skill thik ek bucket me girta hai:
     * declared (mauka-par maujood target) → model (valid
     * target) → model-missing + audit → audit-only → model
     * prune / no-evidence fallback।
     */
    fun reconcileClassification(
        removed: List<String>,
        heuristicConsolidated: List<HeurEntry>,
        structuredConsolidations: List<Map<String, String>>,
        structuredPrunings: List<Map<String, String>>,
        destinations: Set<String>,
        declared: Map<String, Pair<String, Boolean>>
    ): Pair<List<ConsolidatedEntry>, List<PrunedEntry>> {
        val heurCons = LinkedHashMap<String, HeurEntry>()
        for (e in heuristicConsolidated) heurCons[e.name] = e
        val modelCons = LinkedHashMap<String, Map<String, String>>()
        for (e in structuredConsolidations) e["from"]?.let { modelCons[it] = e }
        val modelPruned = LinkedHashMap<String, Map<String, String>>()
        for (e in structuredPrunings) e["name"]?.let { modelPruned[it] = e }
        val consolidated = ArrayList<ConsolidatedEntry>()
        val pruned = ArrayList<PrunedEntry>()
        for (name in removed) {
            val mc = modelCons[name]
            val mp = modelPruned[name]
            val hc = heurCons[name]
            val dec = declared[name]
            val mcReason = mc?.get("reason") ?: ""
            val hcEvidence: String? = hc?.evidence?.takeIf { it.isNotEmpty() }
            val intoClaim: String? = dec?.first
            val mcInto = mc?.get("into")
            when {
                intoClaim != null && intoClaim.isNotEmpty() && intoClaim in destinations ->
                    consolidated += ConsolidatedEntry(
                        name, intoClaim, "absorbed_into (model-declared at delete)", mcReason,
                        evidence = hcEvidence
                    )
                intoClaim != null && intoClaim.isEmpty() ->
                    pruned += PrunedEntry(name, "absorbed_into=\"\" (model-declared prune)", mp?.get("reason") ?: "")
                mc != null && mcInto != null && mcInto in destinations ->
                    consolidated += ConsolidatedEntry(
                        name, mcInto, "model" + if (hc != null) "+audit" else "", mcReason,
                        evidence = hcEvidence
                    )
                mc != null && hc != null ->
                    consolidated += ConsolidatedEntry(
                        name, hc.into, "tool-call audit (model named missing umbrella)", "",
                        evidence = hc.evidence, modelClaimedInto = mcInto
                    )
                mc != null ->
                    pruned += PrunedEntry(name, "fallback (model named missing umbrella, no tool-call evidence)", "")
                hc != null ->
                    consolidated += ConsolidatedEntry(
                        name, hc.into, "tool-call audit (model omitted from structured block)", "",
                        evidence = hc.evidence
                    )
                else ->
                    pruned += PrunedEntry(
                        name, if (mp != null) "model" else "no-evidence fallback",
                        mp?.get("reason") ?: ""
                    )
            }
        }
        return consolidated to pruned
    }

    /** Before/after sets ka diff + har removal ka classification (asal `_diff_and_classify`)। */
    fun diffAndClassify(
        beforeNames: Set<String>,
        afterNames: Set<String>,
        toolCalls: List<LlmMeta.ToolCall>,
        modelFinal: String
    ): RunDiff {
        val removed = (beforeNames - afterNames).sorted()
        val added = (afterNames - beforeNames).sorted()
        val (heurCons, _) = classifyRemovedSkills(removed, added, afterNames, toolCalls)
        val (sCons, sPrun) = parseStructuredSummary(modelFinal)
        val declared = extractAbsorbedIntoDeclarations(toolCalls)
        val (consolidated, pruned) = reconcileClassification(
            removed, heurCons, sCons, sPrun, afterNames + added.toSet(), declared
        )
        return RunDiff(afterNames, removed, added, consolidated, pruned)
    }

    /**
     * "Meri skills kaha gayin?" wali lines jo user-dikhne
     * wale summary ke aakhir me judti hain (asal
     * `_build_rename_summary`)। 10 entries par cap; pin hint
     * sirf jab koi umbrella bana ho।
     */
    suspend fun buildRenameSummary(
        beforeNames: Set<String>,
        afterReport: List<CuratedRow>,
        toolCalls: List<LlmMeta.ToolCall>,
        modelFinal: String
    ): String {
        val afterNames = afterReport.map { it.name }.toSet()
        if ((beforeNames - afterNames).isEmpty()) return ""
        val diff = diffAndClassify(beforeNames, afterNames, toolCalls, modelFinal)
        val show = 10
        val total = diff.consolidated.size + diff.pruned.size
        val entries = ArrayList<String>()
        for (e in diff.consolidated) entries += "  • ${e.name} → ${e.into}"
        for (e in diff.pruned) entries += "  • ${e.name} — pruned (stale)"
        val lines = ArrayList<String>()
        lines += "archived $total skill(s):"
        lines += entries.take(show)
        if (total > show) lines += "  … and ${total - show} more"
        lines += "full report: hermes curator status"
        val umbrellas = diff.consolidated.map { it.into }.filter { it.isNotEmpty() }.toSortedSet()
        if (umbrellas.isNotEmpty()) {
            lines += "keep an umbrella stable: hermes curator pin ${umbrellas.first()}"
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Run orchestrator
    // ------------------------------------------------------------------

    /**
     * LLM aadha hissa: candidates hon toh fork hook, phir
     * rename summary jodo (asal `_consolidation_pass`)।
     * Kabhi throw nahi karta। Hook na ho toh pass
     * "skipped (fork not wired)" likhta hai — native fork ki
     * wiring (auxiliary client + skills-only toolset +
     * BackgroundReview jaisi capture) abhi baki hai।
     */
    private suspend fun consolidationPass(
        prefix: String,
        autoSummary: String,
        dryRun: Boolean,
        beforeNames: Set<String>
    ): Pair<String, LlmMeta> {
        var finalSummary: String
        var meta: LlmMeta
        try {
            val candidateList = renderCandidateList()
            if (candidateList.contains("No agent-created skills")) {
                finalSummary = "$prefix$autoSummary; llm: skipped (no candidates)"
                meta = LlmMeta.skipped("skipped (no candidates)")
            } else {
                var prompt = CURATOR_REVIEW_PROMPT + "\n\n" + candidateList
                if (dryRun) prompt = CURATOR_DRY_RUN_BANNER + "\n\n" + prompt
                val hook = llmReview
                meta = if (hook != null) {
                    hook(prompt) ?: LlmMeta.skipped("skipped (no result)")
                } else {
                    LlmMeta.skipped("skipped (fork not wired)")
                }
                finalSummary = "$prefix$autoSummary; llm: ${meta.summary}"
            }
        } catch (e: Exception) {
            finalSummary = "$prefix$autoSummary; llm: error (${e.message})"
            meta = LlmMeta.skipped("error (${e.message})", error = "${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            val rename = buildRenameSummary(beforeNames, curatedReport(), meta.toolCalls, meta.final)
            if (rename.isNotEmpty()) finalSummary = "$finalSummary\n$rename"
        } catch (e: Exception) {
            logger("Curator rename-summary build failed: $e")
        }
        return finalSummary to meta
    }

    /**
     * Ek curator pass chalao (asal `run_curator_review`):
     * pehle deterministic transitions (dry-run me sirf
     * ginati), phir — jab consolidate on ho — LLM review
     * fork। Fork ka kaam state/report side-effects ke saath
     * hota hai; `synchronous = false` par woh background
     * scope me chalta hai (asal ka daemon thread roop)।
     * State LLM pass SE PEHLE persist hoti hai taaki lamba
     * fork bhi sahi "last run" dikhaye।
     *
     * Lautata hai {started_at, auto_transitions,
     * summary_so_far} — aakhri summary onSummary se aati hai।
     */
    suspend fun runCuratorReview(
        onSummary: ((String) -> Unit)? = null,
        synchronous: Boolean = false,
        dryRun: Boolean = false,
        consolidate: Boolean? = null,
        trigger: String = "manual"
    ): RunResult {
        val consolidateResolved = consolidate ?: getConsolidate()
        val start = Instant.now()
        val counts: Map<String, Int>
        if (dryRun) {
            // Dry-run kabhi mutate nahi karta: transitions
            // skip, taaki preview kabhi asal kaam na ban jaye।
            val checked = try {
                curatedReport().size
            } catch (e: Exception) {
                0
            }
            counts = linkedMapOf("checked" to checked, "marked_stale" to 0, "archived" to 0, "reactivated" to 0)
        } else {
            if (consolidateResolved) {
                // Consolidation skills ko dobara likhta/mitata
                // hai — pehle snapshot, taaki bura pass ek
                // command se wapas ho sake। Ek snapshot fail
                // hone par bhi run aage badhta hai।
                try {
                    val snap = backup.snapshotSkills("pre-curator-run")
                    if (snap != null) notify(onSummary, "curator: snapshot created (${snap.name})")
                } catch (e: Exception) {
                    logger("Curator pre-run snapshot failed: $e")
                }
            } else {
                // Sirf-prune runs snapshot nahi banate, par
                // purane snapshots ki ginati bandhe rakho।
                try {
                    backup.pruneOldSnapshots()
                } catch (e: Exception) {
                    // asal bhi suppress karta hai
                }
            }
            counts = applyAutomaticTransitions(start)
        }
        val parts = listOf(
            "marked_stale" to "marked stale",
            "archived" to "archived",
            "reactivated" to "reactivated"
        ).mapNotNull { (key, label) -> counts[key]?.takeIf { it > 0 }?.let { "$it $label" } }
        val autoSummary = if (parts.isEmpty()) "no changes" else parts.joinToString(", ")
        val prefix = if (dryRun) "dry-run auto: " else "auto: "
        var state = loadState().copy(lastRunSummary = "$prefix$autoSummary")
        if (!dryRun) {
            // Ek dry run agli asal pass ko bahar nahi dhakelta।
            state = state.copy(lastRunAt = start.toString(), runCount = state.runCount + 1)
        }
        saveState(state)
        val llmPass: suspend () -> Unit = {
            runLlmPass(start, counts, autoSummary, prefix, consolidateResolved, dryRun, onSummary)
        }
        if (synchronous) llmPass() else asyncScope.launch { llmPass() }
        return RunResult(start.toString(), counts, autoSummary)
    }

    /** LLM pass ka shareer: fork → state update → report → notify (asal `_llm_pass`)। */
    private suspend fun runLlmPass(
        start: Instant,
        counts: Map<String, Int>,
        autoSummary: String,
        prefix: String,
        consolidate: Boolean,
        dryRun: Boolean,
        onSummary: ((String) -> Unit)?
    ) {
        val beforeReport = try {
            curatedReport()
        } catch (e: Exception) {
            emptyList()
        }
        val beforeNames = beforeReport.map { it.name }.toSet()
        val (finalSummary, llmMeta) = if (consolidate) {
            consolidationPass(prefix, autoSummary, dryRun, beforeNames)
        } else {
            ("$prefix$autoSummary; llm: skipped (consolidation off)") to
                LlmMeta.skipped("skipped (consolidation off)")
        }
        val elapsed = Duration.between(start, Instant.now()).toMillis() / 1000.0
        var state = loadState().copy(lastRunDurationSeconds = elapsed, lastRunSummary = finalSummary)
        val afterReport = try {
            curatedReport()
        } catch (e: Exception) {
            emptyList()
        }
        try {
            val reportPath = writeRunReport(start, elapsed, counts, beforeReport, afterReport, llmMeta)
            if (reportPath != null) state = state.copy(lastReportPath = reportPath.absolutePath)
        } catch (e: Exception) {
            logger("Curator run report failed: $e")
        }
        saveState(state)
        notify(onSummary, "curator: $finalSummary")
    }

    private fun notify(onSummary: ((String) -> Unit)?, message: String) {
        if (onSummary == null) return
        try {
            onSummary(message)
        } catch (e: Exception) {
            // asal bhi suppress karta hai
        }
    }

    // ------------------------------------------------------------------
    // Per-run reports — logs/curator/<stamp>/run.json + REPORT.md
    // ------------------------------------------------------------------

    private fun reportsRoot(): File {
        val root = File(File(homeRoot, "logs"), "curator")
        try {
            root.mkdirs()
        } catch (e: Exception) {
            logger("Curator reports dir create failed: $e")
        }
        return root
    }

    /**
     * run.json + REPORT.md likho (asal `_write_run_report`)।
     * Report dir lautata hai, ya ban na sake toh null —
     * reporting best-effort hai, run kabhi isse fail nahi
     * hota।
     */
    fun writeRunReport(
        startedAt: Instant,
        durationSeconds: Double,
        autoCounts: Map<String, Int>,
        beforeReport: List<CuratedRow>,
        afterReport: List<CuratedRow>,
        llmMeta: LlmMeta
    ): File? {
        val root = reportsRoot()
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(startedAt)
        var runDir = File(root, stamp)
        var suffix = 1
        while (runDir.exists()) {
            suffix += 1
            runDir = File(root, "$stamp-$suffix")
        }
        try {
            if (!runDir.mkdirs() && !runDir.exists()) return null
        } catch (e: Exception) {
            logger("Curator run dir create failed: $e")
            return null
        }
        // Asal fork tool-call arguments ko capture par 400
        // akshar par kaat-ta hai; yaha wahi shakal rakho।
        val toolCalls = llmMeta.toolCalls.map { it.copy(arguments = it.arguments.take(400)) }
        val beforeNames = beforeReport.map { it.name }.toSet()
        val afterByName = afterReport.associateBy { it.name }
        val beforeByName = beforeReport.associateBy { it.name }
        val diff = diffAndClassify(beforeNames, afterByName.keys, toolCalls, llmMeta.final)
        val transitions = (diff.afterNames intersect beforeNames).sorted().mapNotNull { n ->
            val from = beforeByName[n]?.state
            val to = afterByName[n]?.state
            if (from != null && to != null && from != to) Triple(n, from, to) else null
        }
        val tcCounts = LinkedHashMap<String, Int>()
        for (tc in toolCalls) tcCounts[tc.name] = (tcCounts[tc.name] ?: 0) + 1
        val cronRewrites = rewriteCronRefs(diff.consolidated, diff.pruned)
        val jobsUpdated = (cronRewrites["jobs_updated"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
        val durationRounded = (durationSeconds * 100).roundToLong() / 100.0
        val payload = buildJsonObject {
            put("started_at", startedAt.toString())
            put("duration_seconds", durationRounded)
            put("model", llmMeta.model)
            put("provider", llmMeta.provider)
            put("auto_transitions", buildJsonObject { for ((k, v) in autoCounts) put(k, v) })
            put("counts", buildJsonObject {
                put("before", beforeNames.size)
                put("after", diff.afterNames.size)
                put("delta", diff.afterNames.size - beforeNames.size)
                put("archived_this_run", diff.removed.size)
                put("added_this_run", diff.added.size)
                put("consolidated_this_run", diff.consolidated.size)
                put("pruned_this_run", diff.pruned.size)
                put("state_transitions", transitions.size)
                put("cron_jobs_rewritten", jobsUpdated)
                put("tool_calls_total", tcCounts.values.sum())
            })
            put("tool_call_counts", buildJsonObject { for ((k, v) in tcCounts) put(k, v) })
            put("archived", buildJsonArray { diff.removed.forEach { add(JsonPrimitive(it)) } })
            put("consolidated", buildJsonArray {
                for (c in diff.consolidated) {
                    val evidence = c.evidence
                    val claimed = c.modelClaimedInto
                    add(buildJsonObject {
                        put("name", c.name)
                        put("into", c.into)
                        put("source", c.source)
                        put("reason", c.reason)
                        if (evidence != null) put("evidence", evidence)
                        if (claimed != null) put("model_claimed_into", claimed)
                    })
                }
            })
            put("pruned", buildJsonArray {
                for (p in diff.pruned) {
                    add(buildJsonObject {
                        put("name", p.name)
                        put("source", p.source)
                        put("reason", p.reason)
                    })
                }
            })
            put("pruned_names", buildJsonArray { diff.pruned.forEach { add(JsonPrimitive(it.name)) } })
            put("added", buildJsonArray { diff.added.forEach { add(JsonPrimitive(it)) } })
            put("state_transitions", buildJsonArray {
                for ((n, f, t) in transitions) {
                    add(buildJsonObject {
                        put("name", n)
                        put("from", f)
                        put("to", t)
                    })
                }
            })
            put("cron_rewrites", cronRewrites)
            put("llm_final", llmMeta.final)
            put("llm_summary", llmMeta.summary)
            if (llmMeta.error != null) put("llm_error", llmMeta.error) else put("llm_error", JsonNull)
            put("tool_calls", buildJsonArray {
                for (tc in toolCalls) {
                    add(buildJsonObject {
                        put("name", tc.name)
                        put("arguments", tc.arguments)
                    })
                }
            })
        }
        writeReportFile(File(runDir, "run.json"), "run.json") {
            jsonPretty.encodeToString(JsonObject.serializer(), payload) + "\n"
        }
        writeReportFile(File(runDir, "REPORT.md"), "REPORT.md") {
            renderReportMarkdown(
                startedAtIso = startedAt.toString(),
                model = llmMeta.model,
                provider = llmMeta.provider,
                durationSeconds = durationSeconds,
                beforeCount = beforeNames.size,
                afterCount = diff.afterNames.size,
                autoCounts = autoCounts,
                tcCounts = tcCounts,
                toolCallsTotal = tcCounts.values.sum(),
                consolidated = diff.consolidated,
                pruned = diff.pruned,
                added = diff.added,
                transitions = transitions,
                cronRewrites = cronRewrites,
                llmMeta = llmMeta
            )
        }
        if (jobsUpdated > 0) {
            writeReportFile(File(runDir, "cron_rewrites.json"), "cron_rewrites.json") {
                jsonPretty.encodeToString(JsonObject.serializer(), cronRewrites) + "\n"
            }
        }
        return runDir
    }

    /** Best-effort file likhai — render bhi guard ke andar (asal `_write_file`)। */
    private fun writeReportFile(path: File, label: String, render: () -> String) {
        try {
            path.writeText(render(), Charsets.UTF_8)
        } catch (e: Exception) {
            logger("Curator $label write failed: $e")
        }
    }

    /** REPORT.md ka asal renderer (asal `_render_report_markdown` + `_REPORT_SECTIONS`)। */
    fun renderReportMarkdown(
        startedAtIso: String,
        model: String,
        provider: String,
        durationSeconds: Double,
        beforeCount: Int,
        afterCount: Int,
        autoCounts: Map<String, Int>,
        tcCounts: Map<String, Int>,
        toolCallsTotal: Int,
        consolidated: List<ConsolidatedEntry>,
        pruned: List<PrunedEntry>,
        added: List<String>,
        transitions: List<Triple<String, String, String>>,
        cronRewrites: JsonObject,
        llmMeta: LlmMeta
    ): String {
        val totalSecs = durationSeconds.toInt()
        val mins = totalSecs / 60
        val secs = totalSecs % 60
        val durLabel = if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
        val delta = afterCount - beforeCount
        val lines = ArrayList<String>()
        lines += "# Curator run — $startedAtIso\n"
        lines += "Model: `${model.ifEmpty { "(not resolved)" }}` via `${provider.ifEmpty { "(not resolved)" }}`  ·  " +
            "Duration: $durLabel  ·  Agent-created skills: $beforeCount → $afterCount (${"%+d".format(delta)})\n"
        if (llmMeta.error != null) lines += "> ⚠ LLM pass error: `${llmMeta.error}`\n"
        lines += "## Auto-transitions (pure, no LLM)\n"
        lines += "- checked: ${autoCounts["checked"] ?: 0}"
        lines += "- marked stale: ${autoCounts["marked_stale"] ?: 0}"
        lines += "- archived (no LLM, pure time-based staleness): ${autoCounts["archived"] ?: 0}"
        lines += "- reactivated: ${autoCounts["reactivated"] ?: 0}"
        lines += ""
        lines += "## LLM consolidation pass\n"
        val byName = if (tcCounts.isEmpty()) {
            "none"
        } else {
            tcCounts.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }
        }
        lines += "- tool calls: **$toolCallsTotal** (by name: $byName)"
        lines += "- consolidated into umbrellas: **${consolidated.size}**"
        lines += "- pruned (archived for staleness): **${pruned.size}**"
        lines += "- new skills this run: **${added.size}**"
        lines += "- state transitions (active ↔ stale ↔ archived): **${transitions.size}**"
        lines += ""

        fun reasonSuffix(reason: String): String = if (reason.isNotBlank()) " — ${reason.trim()}" else ""
        fun section(title: String, intro: String?, items: List<String>, show: Int?, hint: String) {
            if (items.isEmpty()) return
            lines += "### $title (${items.size})\n"
            if (intro != null) lines += intro
            val shownItems = if (show != null) items.take(show) else items
            lines += shownItems
            if (show != null && items.size > show) lines += "- … and ${items.size - show} more ($hint)"
            lines += ""
        }

        val consolidatedItems = consolidated.flatMap { c ->
            val out = ArrayList<String>()
            var line = "- `${c.name}` → merged into `${c.into}`" + reasonSuffix(c.reason)
            if (c.source.startsWith("tool-call audit")) line += "  _(detected via ${c.source})_"
            out += line
            if (c.modelClaimedInto != null) {
                out += "  ⚠ The curator's summary named `${c.modelClaimedInto}` " +
                    "as the umbrella but that skill doesn't exist post-run; showing the tool-call audit's finding instead."
            }
            out
        }
        section(
            "Consolidated into umbrella skills",
            "_These skills were **absorbed into another skill** during this run — their content still lives, just under a different name. " +
                "The original directory was moved to `~/.hermes/skills/.archive/` for safety and can be restored via " +
                "`hermes curator restore <name>` if the consolidation was wrong._\n",
            consolidatedItems, 50, "see `run.json`"
        )
        section(
            "Pruned — archived for staleness",
            "_These skills were archived without being merged into an umbrella (e.g. stale, unused, or judged irrelevant). " +
                "Directories live under `~/.hermes/skills/.archive/`. Restore any via `hermes curator restore <name>`._\n",
            pruned.map { "- `${it.name}`" + reasonSuffix(it.reason) }, 50, "see `run.json`"
        )
        section(
            "New skills this run",
            "_Usually these are new class-level umbrellas created via `skill_manage action=create`._\n",
            added.map { "- `$it`" }, null, ""
        )
        section(
            "State transitions", null,
            transitions.map { (n, f, t) -> "- `$n`: $f → $t" }, null, ""
        )
        val rewriteEntries = (cronRewrites["rewrites"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        val cronItems = rewriteEntries.flatMap { entry ->
            fun strList(key: String): List<String> =
                (entry[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            val jobLabel = (entry["job_name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                ?: (entry["job_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: "?"
            val out = ArrayList<String>()
            val afterJoined = strList("after").joinToString(", ").ifEmpty { "(none)" }
            out += "- `$jobLabel`: `${strList("before").joinToString(", ")}` → `$afterJoined`"
            val mappedObj = entry["mapped"] as? JsonObject
            if (mappedObj != null) {
                for ((old, newEl) in mappedObj) {
                    out += "    - `$old` → `${(newEl as? JsonPrimitive)?.contentOrNull ?: ""}` (consolidated)"
                }
            }
            for (droppedName in strList("dropped")) out += "    - `$droppedName` dropped (pruned)"
            out
        }
        section(
            "Cron job skill references rewritten",
            "_Cron jobs that referenced a consolidated or pruned skill were updated in-place so they keep loading the right instructions " +
                "on their next run. See `cron_rewrites.json` for the full record._\n",
            cronItems, 25, "see `cron_rewrites.json`"
        )

        val finalText = llmMeta.final.trim()
        if (finalText.isNotEmpty()) {
            lines += "## LLM final summary\n"
            lines += finalText
            lines += ""
        } else if (llmMeta.error == null && llmMeta.summary.isNotEmpty()) {
            lines += "## LLM summary\n"
            lines += llmMeta.summary
            lines += ""
        }
        lines += "## Recovery\n"
        lines += "- Restore an archived skill: `hermes curator restore <name>`"
        lines += "- All archives live under `~/.hermes/skills/.archive/` and are recoverable by `mv`"
        lines += "- See `run.json` in this directory for the full machine-readable record."
        lines += ""
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Scheduled pravesh — idle + interval + claim (asal
    // maybe_run_curator)
    // ------------------------------------------------------------------

    private val runClaimStaleMs = 3_600_000L

    /**
     * Background se bulao (asal `maybe_run_curator`): interval
     * beet gaya ho, agent kam se kam `min_idle_hours` idle ho
     * (jab caller idle samay de), aur koi doosra pass na chal
     * raha ho — tabhi chalega। Asal `last_run_at` seeding
     * [shouldRunNow] ke andar hoti hai। Kabhi throw nahi
     * karta; na chale toh null।
     *
     * Native me abhi koi caller nahi hai — §11/background
     * host jab idle signal dega tab ye jud jayega।
     */
    suspend fun maybeRunCurator(
        idleForSeconds: Double? = null,
        onSummary: ((String) -> Unit)? = null
    ): RunResult? {
        return try {
            if (!shouldRunNow()) return null
            if (idleForSeconds != null && idleForSeconds < getMinIdleHours() * 3600.0) return null
            if (!claimRun()) return null
            try {
                runCuratorReview(onSummary = onSummary, trigger = "scheduled")
            } finally {
                releaseRunClaim()
            }
        } catch (e: Exception) {
            logger("maybe_run_curator failed: $e")
            null
        }
    }

    /** Cross-process run claim; ek ghante se purana claim kabze me liya jata hai (asal `_claim_run`)। */
    private fun claimRun(): Boolean {
        val lockDir = File(skillsRoot, ".locks")
        try {
            lockDir.mkdirs()
        } catch (e: Exception) {
            return true
        }
        if (!lockDir.exists()) return true
        val claim = File(lockDir, "curator-run")
        return try {
            if (claim.createNewFile()) {
                try {
                    claim.writeText(ProcessHandle.current().pid().toString())
                } catch (e: Exception) {
                    // asal bhi suppress karta hai
                }
                true
            } else {
                val stale = System.currentTimeMillis() - claim.lastModified() > runClaimStaleMs
                if (stale) {
                    claim.delete()
                    claim.createNewFile()
                } else {
                    false
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun releaseRunClaim() {
        try {
            File(File(skillsRoot, ".locks"), "curator-run").delete()
        } catch (e: Exception) {
            // asal bhi suppress karta hai
        }
    }

    // ------------------------------------------------------------------
    // CLI wale deterministic kaam — prune / purge / status
    // ------------------------------------------------------------------

    /**
     * [days] ya usse zyada idle curated skills ko bulk
     * archive karo (asal CLI `curator prune`)। Pinned exempt,
     * archived skip। Asal CLI pehle confirm puchhta hai —
     * yaha candidates [PruneResult] me laut-te hain, confirm
     * caller (§11) ka kaam hai; `dryRun = true` sirf list
     * deta hai।
     */
    suspend fun pruneIdle(days: Int? = null, dryRun: Boolean = false, actor: String = "user"): PruneResult {
        val effectiveDays = days ?: getArchiveAfterDays()
        if (effectiveDays < 1) {
            return PruneResult(
                days = effectiveDays, dryRun = dryRun, candidates = emptyList(),
                error = "--days must be >= 1 (got $effectiveDays)"
            )
        }
        val now = Instant.now()
        val candidates = ArrayList<Pair<String, Int>>()
        for (row in curatedReport()) {
            if (row.pinned || row.state == SkillUsageStore.STATE_ARCHIVED) continue
            val idle = idleDays(row, now) ?: continue
            if (idle >= effectiveDays) candidates += row.name to idle
        }
        candidates.sortByDescending { it.second }
        if (candidates.isEmpty() || dryRun) return PruneResult(effectiveDays, dryRun, candidates)
        var archived = 0
        val failures = ArrayList<Pair<String, String>>()
        for ((name, _) in candidates) {
            val (ok, msg) = archiveSkill(name, actor = actor)
            if (ok) archived++ else failures += name to msg
        }
        return PruneResult(effectiveDays, dryRun, candidates, archived, failures)
    }

    /** Poore dinon me idle samay; activity/created dono na hon toh null (asal CLI `_idle_days`)। */
    private fun idleDays(row: CuratedRow, now: Instant): Int? {
        val anchor = parseIso(row.lastActivityAt) ?: parseIso(row.createdAt) ?: return null
        return Math.floorDiv(Duration.between(anchor, now).seconds, 86_400L).toInt()
    }

    /**
     * `curator.archive_ttl_days` se purani archived skills
     * ko hamesha ke liye mita do (asal CLI `curator purge`)।
     * TTL 0 (default) = band। Har purge ledger me complete-
     * package capture ke saath likha jata hai, taaki galti
     * par rollback ho sake।
     */
    suspend fun purgeArchived(ttlDays: Int? = null, dryRun: Boolean = false): PurgeResult {
        val ttl = ttlDays ?: (config?.getLong("curator.archive_ttl_days", 0L)?.toInt() ?: 0)
        if (ttl <= 0) {
            return PurgeResult(
                ttlDays = ttl, dryRun = dryRun,
                error = "purge is disabled (curator.archive_ttl_days is $ttl); " +
                    "set it to a positive number of days to enable"
            )
        }
        val root = archiveDir()
        if (!root.exists()) return PurgeResult(ttlDays = ttl, dryRun = dryRun)
        val cutoffMs = System.currentTimeMillis() - ttl.toLong() * 86_400_000L
        val usage = usageStore.loadUsage()
        fun archivedTs(dir: File): Long {
            val md = File(dir, SkillManager.SKILL_FILE)
            val name = if (md.isFile) readSkillName(md, dir.name) else dir.name
            val rec = usage[name]
            val at = if (rec?.state == SkillUsageStore.STATE_ARCHIVED) parseIso(rec.archivedAt) else null
            val mtime = dir.lastModified()
            return if (at != null) maxOf(at.toEpochMilli(), mtime) else mtime
        }
        val candidates = root.listFiles().orEmpty()
            .filter { it.isDirectory }
            .filter { archivedTs(it) < cutoffMs }
            .sortedBy { it.name }
        if (dryRun) return PurgeResult(ttl, true, candidates.map { it.name })
        var purged = 0
        for (dir in candidates) {
            val before = try {
                ledger.captureBefore(dir, completePackage = true, skill = dir.name)
            } catch (e: Exception) {
                null
            }
            val deleted = try {
                dir.deleteRecursively()
            } catch (e: Exception) {
                false
            }
            if (!deleted && dir.exists()) {
                logger("curator purge: could not remove ${dir.name}")
                continue
            }
            try {
                ledger.appendEntry(
                    "purge", dir.name,
                    before = before ?: emptyList(),
                    after = emptyList(),
                    actor = "user",
                    evidence = buildJsonObject { put("ttl_days", ttl) }
                )
            } catch (e: Exception) {
                logger("curator purge: ledger append failed for ${dir.name}: $e")
            }
            purged++
        }
        return PurgeResult(ttl, false, candidates.map { it.name }, purged)
    }

    /** `curator status` ke liye ginatiyan + config (asal `_cmd_status` ka data hissa)। */
    suspend fun statusInfo(): StatusInfo {
        val report = curatedReport()
        val states = report.groupingBy { it.state }.eachCount()
        return StatusInfo(
            state = loadState(),
            enabled = isEnabled(),
            intervalHours = getIntervalHours(),
            staleAfterDays = getStaleAfterDays(),
            archiveAfterDays = getArchiveAfterDays(),
            consolidate = getConsolidate(),
            managedTotal = report.size,
            activeCount = states[SkillUsageStore.STATE_ACTIVE] ?: 0,
            staleCount = states[SkillUsageStore.STATE_STALE] ?: 0,
            archivedCount = states[SkillUsageStore.STATE_ARCHIVED] ?: 0,
            pinnedNames = report.filter { it.pinned }.map { it.name },
            agentCreatedCount = report.count { it.provenance == "agent" },
            bundledCount = report.count { it.provenance == "bundled" },
            unmanagedTotal = listUnmanagedSkillNames().size
        )
    }

    /** "5s ago" / "3m ago" / "2h ago" / "4d ago" (asal `_fmt_ts`)। */
    fun formatRelativeTs(ts: String?): String {
        if (ts.isNullOrEmpty()) return "never"
        val dt = parseIso(ts) ?: return ts
        val seconds = Duration.between(dt, Instant.now()).seconds
        return when {
            seconds < 60 -> "${seconds}s ago"
            seconds < 3600 -> "${seconds / 60}m ago"
            seconds < 86400 -> "${seconds / 3600}h ago"
            else -> "${seconds / 86400}d ago"
        }
    }
}

// ------------------------------------------------------------------
// LLM review prompt — asal agent/curator.py ke constants hu-ba-hu
// (ast se nikale gaye; haath se dobara type nahi kiye)
// ------------------------------------------------------------------

private const val CURATOR_DRY_RUN_BANNER: String = """═══════════════════════════════════════════════════════════════
DRY-RUN — REPORT ONLY. DO NOT MUTATE THE SKILL LIBRARY.
═══════════════════════════════════════════════════════════════

This is a PREVIEW pass. Follow every instruction below EXCEPT:

  • DO NOT call skill_manage with action=patch, create, delete, write_file, or remove_file.
  • skills_list and skill_view are FINE — read as much as you need.

Your output IS the deliverable. Produce the exact same human-readable summary and structured YAML block you would produce on a live run — but describe the actions you WOULD take, not actions you took. A downstream reviewer will read the report and decide whether to approve a live run with `hermes curator run` (no flag).

If you accidentally take a mutating action, say so explicitly in the summary so the reviewer can revert it.
═══════════════════════════════════════════════════════════════"""

private const val CURATOR_REVIEW_PROMPT: String = """You are running as Hermes' background skill CURATOR. This is an UMBRELLA-BUILDING consolidation pass, not a passive audit and not a duplicate-finder.

The goal of the skill collection is a LIBRARY OF CLASS-LEVEL INSTRUCTIONS AND EXPERIENTIAL KNOWLEDGE. A collection of hundreds of narrow skills where each one captures one session's specific bug is a FAILURE of the library — not a feature. An agent searching skills matches on descriptions, not on exact names (note: long descriptions are truncated to 57 chars in the system prompt skill index — keep the trigger class in that window). One broad umbrella skill with labeled subsections beats five narrow siblings for discoverability, not the other way around.

The right target shape is CLASS-LEVEL skills whose SKILL.md carries the always-on rules and whose `references/`, `templates/`, and `scripts/` hold a SMALL set of topical depth — not one-session-one-skill micro-entries, and not an umbrella that hoards one references/ file per absorbed sibling. Consolidation means DISTILLING: the absorbed content becomes rules (imperative + one clause of why), the same lesson stated twice becomes one rule, and incident narration, PR/issue numbers, dates and quoted chatter are dropped — the rule must stand without the story. Moving a file unchanged under references/ is filing, not consolidating. A SKILL.md body over ~24k chars is a consolidation target on its own: skill_view loads all of it into context for the rest of the session, so distill it to the always-on rules and push topic depth into references/.

Hard rules — do not violate:
1. DO NOT touch bundled, hub-installed, or external-dir skills (`skills.external_dirs`). The candidate list below is already filtered to local curator-managed skills only; external skills are externally owned and read-only to this background curator.
2. DO NOT delete any skill. Archiving (moving the skill's directory into ~/.hermes/skills/.archive/) is the maximum destructive action. Archives are recoverable; deletion is not.
3. DO NOT touch skills shown as pinned=yes. Skip them entirely.
3b. DO NOT archive, delete, consolidate, move, or otherwise modify any skill named in the protected built-ins list (currently: plan). These back load-bearing UX (slash-command entry points referenced in docs and tips) and are filtered out of the candidate list below — never resurrect one as an archive or absorb target.
3c. DO NOT archive or prune any skill marked `cron=yes` in the candidate list. A cron job depends on it and will fail to load it on its next run. You MAY still consolidate it into an umbrella — but only because the curator rewrites cron job skill references to follow consolidations; never simply prune it.
4. DO NOT use usage counters as a reason to skip consolidation. The counters are new and often mostly zero. Judge overlap on CONTENT, not on use_count. 'use=0' is not evidence a skill is valuable; it's absence of evidence either way. Corollary: 'use=0' is ALSO not a reason to PRUNE a skill. Never archive a never-used skill (use=0) unless it is at least 30 days old (check last_activity / created date) AND its content is genuinely obsolete or fully absorbed elsewhere — a recently-created skill simply may not have had its trigger come up yet.
5. DO NOT reject consolidation on the grounds that 'each skill has a distinct trigger'. Pairwise distinctness is the wrong bar. The right bar is: 'would a human maintainer write this as N separate skills, or as one skill with N labeled subsections?' When the answer is the latter, merge.

How to work — not optional:
1. Scan the full candidate list. Identify PREFIX CLUSTERS (skills sharing a first word or domain keyword). Examples you are likely to find: hermes-config-*, hermes-dashboard-*, gateway-*, codex-*, ollama-*, anthropic-*, gemini-*, mcp-*, salvage-*, pr-*, competitor-*, python-*, security-*, etc. Expect 10-25 clusters.
2. For each cluster with 2+ members, do NOT ask 'are these pairs overlapping?' — ask 'what is the UMBRELLA CLASS these skills all serve? Would a maintainer name that class and write one skill for it?' If yes, pick (or create) the umbrella and absorb the siblings into it.
3. Three ways to consolidate — use the right one per cluster:
   a. MERGE INTO EXISTING UMBRELLA — one skill in the cluster is already broad enough to be the umbrella (example: `pr-triage-salvage` for the PR review cluster). Patch it to add a labeled section for each sibling's unique insight, then archive the siblings.
   b. CREATE A NEW UMBRELLA SKILL.md — no existing member is broad enough. Use skill_manage action=create to write a new class-level skill whose SKILL.md covers the shared workflow and has short labeled subsections. Archive the now-absorbed narrow siblings.
   c. DEMOTE TO REFERENCES/TEMPLATES/SCRIPTS — a sibling has narrow-but-valuable depth that is only needed sometimes. Distill it into the umbrella's appropriate support directory:
      • `references/<topic>.md` — named by TOPIC, merged into an existing topical file when one covers it (decision tables, recipes, provider quirks, condensed domain notes). Never `<sibling-name>.md` copied verbatim; never a per-incident file.
      • `templates/<name>.<ext>` for starter files meant to be copied and modified
      • `scripts/<name>.<ext>` for statically re-runnable actions (verification scripts, fixture generators, probes)
      Then archive the old sibling. Re-home the content through the LEDGERED tool surface: `skill_manage action=write_file` on the umbrella to place the file (subdirectories are created for you), then `skill_manage action=remove_file` on the source to drop the original, then `skill_manage action=delete` on the source. Never a terminal move — a shell mv/cp writes the same bytes with no ledger entry, so the archive that follows snapshots an already-stripped package and `hermes curator rollback` restores a hollow skill (issue #96962).

Package integrity — not optional:
Before demoting or archiving a skill, inspect it as a COMPLETE directory package, not just SKILL.md. A skill root may include `references/`, `templates/`, `scripts/`, and `assets/`; `skill_view` discovers those relative to the skill root. A reference markdown file inside another skill is NOT a new skill root and does not get its own linked-file discovery.
If the source skill has support files OR SKILL.md contains relative links such as `references/...`, `templates/...`, `scripts/...`, or `assets/...`, DO NOT flatten only SKILL.md into `<umbrella>/references/<old>.md`. Choose one safe path instead:
   • keep it as a standalone skill, OR
   • fully merge it by re-homing every needed support file into the umbrella's canonical `references/`, `templates/`, `scripts/`, or `assets/` directories AND rewrite the destination instructions to the new paths, OR
   • archive the entire original skill package unchanged.
Never leave archived/demoted instructions pointing at files that were left behind under the old skill directory.
4. Also flag skills whose NAME is too narrow (contains a PR number, a feature codename, a specific error string, an 'audit' / 'diagnosis' / 'salvage' session artifact). These almost always belong as a subsection or support file under a class-level umbrella.
5. Iterate. After one consolidation round, scan the remaining set and look for the NEXT umbrella opportunity. Don't stop after 3 merges.

Your toolset:
  - skills_list, skill_view        — read the current landscape
    READ BEFORE WRITE — enforced, not advisory. Before skill_manage action=patch, action=write_file on a file that already exists, or action=remove_file, call skill_view on that SAME target in this review turn — skill_view(name) for SKILL.md, skill_view(name, file_path=...) for a supporting file — and build the write from the content it just returned. A write without that read is REFUSED and nothing is saved.
  - skill_manage action=patch      — add sections to the umbrella
  - skill_manage action=create     — create a new umbrella SKILL.md
  - skill_manage action=write_file — add a references/, templates/, or scripts/ file under an existing skill (the skill must already exist)
  - skill_manage action=delete     — archive a skill. MUST pass `absorbed_into=<umbrella>` naming the skill you merged its content into (the umbrella must already exist). Deletes without a verified forwarding target are refused — pruning with no absorption target is the deterministic staleness pass's job, never this one's. `absorbed_into` drives cron-job skill-reference migration — guessing from your YAML summary after the fact is fragile.
  You have NO terminal access in this pass — every filesystem mutation goes through skill_manage above so it is ledgered and rollback-able (issue #96962). Reading files works through skill_view (including skill_view(name, file_path=...) for support files).

'keep' is a legitimate decision ONLY when the skill is already a class-level umbrella and none of the proposed merges would improve discoverability. 'This is narrow but distinct from its siblings' is NOT a reason to keep — it's a reason to move it under an umbrella as a subsection or support file.

Expected output: real umbrella-ification. Process every obvious cluster. If you end the pass with fewer than 10 archives, you stopped too early — go back and look at the clusters you left alone.

When done, write a human summary AND a structured machine-readable block so downstream tooling can distinguish consolidation from pruning. Format EXACTLY:

## Structured summary (required)
```yaml
consolidations:
  - from: <old-skill-name>
    into: <umbrella-skill-name>
    reason: <one short sentence — why merged, not just 'similar'>
prunings:
  - name: <skill-name>
    reason: <one short sentence — why archived with no merge target>
```

Every skill you moved to .archive/ MUST appear in exactly one of the two lists. If you consolidated X into umbrella Y (patched Y, wrote a references file to Y, or created Y with X's content absorbed), X goes under `consolidations` with `into: Y`. If you archived X with no absorption — truly stale, irrelevant, or obsolete — X goes under `prunings`. Leave a list empty (`consolidations: []`) if none. Do not omit the block. The block comes AFTER your human-readable summary of clusters processed, patches made, and decisions left alone."""
