package com.hermes.agent.skills

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant

/**
 * Skill usage ka hisaab — `.usage.json` (skills folder ke andar).
 *
 * Asal roop: `tools/skill_usage.py` ki sidecar file + uske woh
 * operation jo learning graph (§1) aur journey mutations ko
 * chahiye: record padhna/likhna, view/use/patch ke counter,
 * creation ki pehchan (`created_by`), lifecycle state
 * (active/stale/archived), pin, aur archive (skill folder ko
 * `.archive/` me sarka dena).
 *
 * Record ki shakal asal `_empty_record()` hu-ba-hu hai — file
 * ka format bhi wahi (snake_case keys, JSON, atomic likhai),
 * taaki kal ko curator (§7) aaye toh wahi file padh sake.
 *
 * Farak (Android ke hisaab se, jaan-boojh kar):
 * - Python ka cross-process `flock` yaha path-wise SAJHA coroutine
 *   Mutex hai (companion me canonical path se) — app me is store
 *   ke kai instance bante hain (HermesApp ka apna, SkillManager
 *   ke andar wala), aur asal flock ki tarah lock file par hai,
 *   instance par nahi; warna do instance ek dusre ki likhai
 *   kaat sakte the।
 * - Curator wali eligibility jaanch (hub/bundled/external/
 *   protected-builtin) yaha NAHI hai — Android par abhi saari
 *   skills profile folder ki local skills hain; woh jaanch
 *   curator (§7) ke saath aayegi. Isiliye `setState`/`setPinned`
 *   yaha bina gate ke likhte hain; user-initiated mutations
 *   (LearningMutations) pin ki jaanch khud karti hain, asal
 *   `learning_mutations.py` ki tarah.
 * - Telemetry (bump) kabhi fail nahi karta — asal bhi sirf
 *   debug-log karta hai; yaha galti par chup-chaap chhod dete
 *   hain taaki ek counter turn ko na roke.
 * - `seed_record_if_missing` / `reanchor_clock` curator (§7)
 *   ke saath yaha aa gaye hain — neeche dekho; eligibility ki
 *   jaanch ab bhi curator (SkillCurator) ki hai, store sirf
 *   record-level primitive deta hai.
 */
@Serializable
data class SkillUsageRecord(
    @SerialName("created_by") val createdBy: String? = null,
    @SerialName("use_count") val useCount: Int = 0,
    @SerialName("view_count") val viewCount: Int = 0,
    @SerialName("last_used_at") val lastUsedAt: String? = null,
    @SerialName("last_viewed_at") val lastViewedAt: String? = null,
    @SerialName("patch_count") val patchCount: Int = 0,
    @SerialName("patch_generation") val patchGeneration: Int = 0,
    @SerialName("last_reused_patch_generation") val lastReusedPatchGeneration: Int = 0,
    @SerialName("last_patched_at") val lastPatchedAt: String? = null,
    @SerialName("created_at") val createdAt: String = "",
    val state: String = SkillUsageStore.STATE_ACTIVE,
    val pinned: Boolean = false,
    @SerialName("archived_at") val archivedAt: String? = null,
    @SerialName("first_seen_at") val firstSeenAt: String? = null
)

class SkillUsageStore(private val skillsRoot: File) {

    private val usageFile: File = File(skillsRoot, USAGE_FILE)

    /** Asal flock ka roop — is file ke saare instance ek hi lock sajha karte hain। */
    private val lock: Mutex = lockFor(usageFile)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    init {
        skillsRoot.mkdirs()
    }

    // ------------------------------------------------------------------
    // Padhna
    // ------------------------------------------------------------------

    /** Poora usage map — file na ho ya kharab ho toh khaali map (asal `load_usage`)। */
    suspend fun loadUsage(): Map<String, SkillUsageRecord> = withContext(Dispatchers.IO) {
        lock.withLock { loadLocked() }
    }

    /** Ek skill ka record — na ho toh taaza default record (asal `get_record`)। */
    suspend fun getRecord(skillName: String): SkillUsageRecord =
        loadUsage()[skillName] ?: emptyRecord()

    private fun loadLocked(): Map<String, SkillUsageRecord> {
        if (!usageFile.exists()) return emptyMap()
        return try {
            json.decodeFromString<Map<String, SkillUsageRecord>>(
                usageFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            )
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun saveLocked(data: Map<String, SkillUsageRecord>): Boolean {
        return try {
            val tmp = File(skillsRoot, "$USAGE_FILE.tmp")
            tmp.writeText(json.encodeToString(data), Charsets.UTF_8)
            if (!tmp.renameTo(usageFile)) {
                tmp.copyTo(usageFile, overwrite = true)
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Lock ke andar: map load karo, ek record par [block] chalao,
     * save karo. Natija naya record; IO fail ho toh null (asal
     * `_mutate` ki tarah — telemetry chup rehta hai).
     */
    private suspend fun mutate(
        skillName: String,
        block: (SkillUsageRecord) -> SkillUsageRecord
    ): SkillUsageRecord? {
        if (skillName.isBlank()) return null
        return withContext(Dispatchers.IO) {
            lock.withLock {
                try {
                    val data = loadLocked().toMutableMap()
                    val updated = block(data[skillName] ?: emptyRecord())
                    data[skillName] = updated
                    if (saveLocked(data)) updated else null
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Counter — telemetry, har skill ke liye (asal bump_*)
    // ------------------------------------------------------------------

    /** Skill dekhi gayi (skill_view) — asal `bump_view`। */
    suspend fun bumpView(skillName: String) {
        mutate(skillName) { rec ->
            rec.copy(viewCount = nonNegative(rec.viewCount) + 1, lastViewedAt = nowIso())
        }
    }

    /** Skill asal me istemal hui (prompt path me load) — asal `bump_use`। */
    suspend fun bumpUse(skillName: String) {
        mutate(skillName) { rec ->
            val uses = nonNegative(rec.useCount)
            val gen = nonNegative(rec.patchGeneration)
            val lastReused = minOf(nonNegative(rec.lastReusedPatchGeneration), gen)
            val reuseAfterPatch = uses > 0 && gen > lastReused
            rec.copy(
                useCount = uses + 1,
                lastUsedAt = nowIso(),
                patchGeneration = gen,
                lastReusedPatchGeneration = if (reuseAfterPatch) gen else lastReused
            )
        }
    }

    /** Skill patch/edit hui (skill_manage) — asal `bump_patch`। */
    suspend fun bumpPatch(skillName: String) {
        mutate(skillName) { rec ->
            rec.copy(
                patchCount = nonNegative(rec.patchCount) + 1,
                lastPatchedAt = nowIso(),
                patchGeneration = nonNegative(rec.patchGeneration) + 1
            )
        }
    }

    // ------------------------------------------------------------------
    // Pehchan / lifecycle
    // ------------------------------------------------------------------

    /**
     * Nayi skill bani — record reset hokar provenance lagta hai
     * (asal `record_created`): agent ne khud banayi ho toh
     * `created_by = "agent"` (curator-management ka opt-in),
     * user ne /learn se sikhayi ho toh `"learn"` (sirf
     * learning-signal ka nishan, curator ka nahi)।
     */
    suspend fun recordCreated(skillName: String, agentCreated: Boolean) {
        mutate(skillName) {
            emptyRecord().copy(createdBy = if (agentCreated) "agent" else "learn")
        }
    }

    /** Skills Hub se install hui — asal `record_installed`। */
    suspend fun recordInstalled(skillName: String) {
        mutate(skillName) { rec ->
            rec.copy(createdBy = "installed", state = STATE_ACTIVE, archivedAt = null)
        }
    }

    /**
     * Skill ko curator ki dekh-rekh me daalo — asal
     * `mark_agent_created`: sirf `created_by = "agent"` lagta
     * hai, record reset NAHI hota। Asal me yeh curation-gated
     * `_set_field` se likhta hai; yaha gate nahi hai (upar ki
     * note dekho — baaki lifecycle likhaiyon ki tarah)।
     */
    suspend fun markAgentCreated(skillName: String) {
        mutate(skillName) { rec -> rec.copy(createdBy = "agent") }
    }

    /** Lifecycle state badlo — asal `set_state` (galat state par no-op)। */
    suspend fun setState(skillName: String, state: String): Boolean {
        if (state !in VALID_STATES) return false
        return mutate(skillName) { rec ->
            if (rec.state == state) {
                rec
            } else {
                rec.copy(
                    state = state,
                    archivedAt = when (state) {
                        STATE_ARCHIVED -> nowIso()
                        STATE_STALE -> rec.archivedAt
                        else -> null
                    }
                )
            }
        } != null
    }

    /** Pin/unpin — asal `set_pinned` (likhai lagi toh true)। */
    suspend fun setPinned(skillName: String, pinned: Boolean): Boolean =
        mutate(skillName) { it.copy(pinned = pinned) } != null

    /** Record hi mita do — asal `forget`। */
    suspend fun forget(skillName: String) {
        if (skillName.isBlank()) return
        withContext(Dispatchers.IO) {
            lock.withLock {
                try {
                    val data = loadLocked().toMutableMap()
                    if (data.remove(skillName) != null) saveLocked(data)
                } catch (e: Exception) {
                    // chup — asal bhi debug-log karke aage badhta hai
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Curator ki inactivity-clock (§7 — SkillCurator inhe bulata hai)
    // ------------------------------------------------------------------

    /**
     * Record na ho toh baseline record banao, `first_seen_at`
     * abhi par — asal `seed_record_if_missing`: skill ki
     * inactivity ghadi pehli nazar se shuru hoti hai, epoch se
     * nahi. Record pehle se ho toh kuch nahi hota. Asal wali
     * curation-eligibility jaanch yaha nahi hai (store ke upar
     * wali note dekho) — caller (curator) sirf eligible skills
     * par bulata hai।
     */
    suspend fun seedRecordIfMissing(skillName: String) {
        if (skillName.isBlank()) return
        withContext(Dispatchers.IO) {
            lock.withLock {
                try {
                    val data = loadLocked().toMutableMap()
                    if (skillName !in data) {
                        data[skillName] = emptyRecord().copy(firstSeenAt = nowIso())
                        saveLocked(data)
                    }
                } catch (e: Exception) {
                    // chup — telemetry hai
                }
            }
        }
    }

    /**
     * Inactivity ghadi ABHI se dobara bandho, sirf ek baar ke
     * iraade se (caller ek-baar-wali shart khud dekhta hai) —
     * asal `reanchor_clock`: `created_at` aur `first_seen_at`
     * dono abhi ke ho jate hain, aur record galti se stale
     * pada ho toh wapas active ho jata hai (asal: woh staleness
     * usi ghadi-bug ki paidayish thi)।
     */
    suspend fun reanchorClock(skillName: String) {
        val now = nowIso()
        mutate(skillName) { rec ->
            rec.copy(
                createdAt = now,
                firstSeenAt = now,
                state = if (rec.state == STATE_STALE) STATE_ACTIVE else rec.state
            )
        }
    }

    // ------------------------------------------------------------------
    // Archive
    // ------------------------------------------------------------------

    /**
     * Skill folder ko `.archive/<name>` me sarka do — asal
     * `archive_skill` ka Android roop. Naam takraye toh
     * timestamp suffix. Move ke baad state `archived` lagta hai
     * aur folder ka mtime abhi ka ho jata hai (asal bhi yahi
     * karta hai — purge archive ki umar move se ginta hai)।
     *
     * Hub/bundled/external wali rok yaha nahi hai (upar dekho) —
     * caller (LearningMutations) pin ki rok khud lagata hai।
     *
     * @return (safal?, sandesh)
     */
    suspend fun archiveSkill(skillName: String, skillDir: File?): Pair<Boolean, String> {
        if (skillDir == null || !skillDir.isDirectory) {
            return false to "skill '$skillName' not found"
        }
        return withContext(Dispatchers.IO) {
            val archiveDir = File(skillsRoot, ARCHIVE_DIR_NAME)
            try {
                archiveDir.mkdirs()
            } catch (e: Exception) {
                return@withContext false to "failed to create archive dir: ${e.message}"
            }
            var dest = File(archiveDir, skillName)
            if (dest.exists()) {
                dest = File(archiveDir, "$skillName-${System.currentTimeMillis() / 1000}")
                if (dest.exists()) {
                    return@withContext false to "failed to archive: destination exists"
                }
            }
            val moved = try {
                skillDir.renameTo(dest)
            } catch (e: Exception) {
                false
            }
            if (!moved) {
                // Dusri device par rename fail hota hai — copy + delete (asal shutil.move)।
                try {
                    skillDir.copyRecursively(dest, overwrite = false)
                    skillDir.deleteRecursively()
                } catch (e: Exception) {
                    return@withContext false to "failed to archive: ${e.message}"
                }
            }
            dest.setLastModified(System.currentTimeMillis())
            setState(skillName, STATE_ARCHIVED)
            true to "archived to ${dest.absolutePath}"
        }
    }

    companion object {
        const val USAGE_FILE = ".usage.json"
        const val ARCHIVE_DIR_NAME = ".archive"

        const val STATE_ACTIVE = "active"
        const val STATE_STALE = "stale"
        const val STATE_ARCHIVED = "archived"

        val VALID_STATES: Set<String> = setOf(STATE_ACTIVE, STATE_STALE, STATE_ARCHIVED)

        /** Asal `_now_iso()` — UTC ISO-8601। */
        fun nowIso(): String = Instant.now().toString()

        /** Asal `_empty_record()` — created_at abhi ka। */
        fun emptyRecord(): SkillUsageRecord = SkillUsageRecord(createdAt = nowIso())

        private fun nonNegative(value: Int): Int = if (value < 0) 0 else value

        /**
         * Usage file ke hisaab se sajha lock (asal flock ka roop) —
         * canonical path kunji hai, taaki ek hi `.usage.json` ke
         * saare store instance ek hi kram me likhein।
         */
        private val fileLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

        private fun lockFor(file: File): Mutex {
            val key = try {
                file.canonicalPath
            } catch (e: Exception) {
                file.absolutePath
            }
            return fileLocks.getOrPut(key) { Mutex() }
        }
    }
}
