package com.hermes.agent.assets

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import com.hermes.agent.skills.SkillLinter
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.skills.SkillsGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.InputStream

/**
 * Kadam 6 / §7: Assets se filesDir me skills seed karna.
 *
 * Asal roop (Rin ki `SkillLibrarySeed.kt` + Hermes `skills/AGENTS.md`):
 * - **`skills/` (58, 12 samoohe)** — built-in, default active; `filesDir/skills/`
 *   me seed hoti hain (category/name layout waise ka waisa).
 * - **`optional-skills/` (154)** — shipped par NOT active (asal: `hermes skills
 *   install official/<category>/<skill>` se install hoti hain); sirf
 *   `filesDir/skills-optional/` me seed hoti hain, active skills dir me NAHI.
 *   SkillsHub ka `OptionalSkillSource` yahi dir padhta hai (wiring:
 *   `SkillsHub(skillsRoot, keyStore, optionalSkillsDir)` — HermesApp se).
 * - **`rin-skills/` (3,786 skill dirs, 3,787 SKILL.md files)** — Rin app ki
 *   Tier-2 library (`skill-library/` se byte-identical); `filesDir/skills/rin/`
 *   ke neeche seed hoti hain. Inki frontmatter me `disable-model-invocation:
 *   true` hai, isliye ye prompt catalog me NAHI aati — sirf `skill_view`
 *   (naam se) se load hoti hain (Rin ke `SkillStore.catalog()` wala niyam).
 *
 * Seed ke niyam (Rin jaisa, ek-shot + marker):
 * - Har set ka apna marker file hota hai (`filesDir/.seed-<set>-v<version>`);
 *   marker ho toh seed dobara NAHI chalta (startup par dobara 77 MB copy nahi).
 * - Marker na ho (pehli baar, ya version badha) toh copy-if-absent: jo file
 *   pehle se hai woh chhooti NAHI jati (user ki edit surakshit), sirf
 *   kami poori hoti hai. Isiliye beech me ruka seed agle run me poora hota hai.
 * - `skills/index-cache/` (Hub index cache JSON) copy NAHI hota — woh
 *   `SkillsHubState` ke apne `index-cache` dir ka kaam hai, skills ka nahi.
 * - Copy binary-safe hai (streams, byte-for-byte) — skill ki scripts,
 *   images aur zips kharab nahi hoti.
 *
 * `seedAllSkills` turant laut-ta hai — copy background thread par hota hai,
 * startup kabhi nahi rukta (Rin bhi aise hi karta hai). Pehle turn me
 * skills index khaali mil sakta hai; SkillManager ka fingerprint badlav
 * dekh kar agle turn me dobara scan karta hai.
 *
 * NOTE (purani file): yaha pehle loop ki likhi `AssetSkillSeeder.kt` thi jo
 * compile hi nahi hoti thi (`expect object`, `copy` modifier, `assetsDir`
 * naam ki cheez hi nahi, `targetDir.delete()` se poora skillsDir mit jata,
 * optional skills active dir me copy hoti thi, har launch par dobara copy,
 * `FileReader.readText()` se binary kharab hoti thi). Usi file ko dobara
 * likha gaya hai — public API (`seedAllSkills(context, skillsDir)`) wahi
 * hai, isliye HermesApp ka call badle bina kaam karta hai.
 */
object AssetSkillSeeder {

    private const val TAG = "AssetSkillSeeder"

    /** Seed format ka version — badhe toh marker badal kar gap-fill dobara chalega. */
    const val SEED_VERSION = 1

    const val BUNDLED_ASSET_ROOT = "skills"
    const val OPTIONAL_ASSET_ROOT = "optional-skills"
    const val RIN_ASSET_ROOT = "rin-skills"

    /** Optional skills ka filesDir dir (active skills dir se ALAG). */
    const val OPTIONAL_DIR_NAME = "skills-optional"

    /** Bundled seed me top level par chhoone wale dir (Hub cache, skill nahi). */
    private val BUNDLED_SKIP_TOP_LEVEL = setOf("index-cache")

    /**
     * Asset padhne ka chhota seam — Android AssetManager ya JVM fixture
     * (File) dono. `list` khaali list de toh path ko file samjho; `open`
     * null de toh path hai hi nahi.
     */
    interface SkillAssetSource {
        fun list(path: String): List<String>?
        fun open(path: String): InputStream?
    }

    class AndroidSkillAssets(private val assets: AssetManager) : SkillAssetSource {
        override fun list(path: String): List<String>? = try {
            assets.list(path)?.toList()
        } catch (e: Exception) {
            null
        }

        override fun open(path: String): InputStream? = try {
            assets.open(path)
        } catch (e: Exception) {
            null
        }
    }

    class FileSkillAssets(private val root: File) : SkillAssetSource {
        override fun list(path: String): List<String>? {
            val f = File(root, path)
            return if (f.isDirectory) f.list()?.toList() else null
        }

        override fun open(path: String): InputStream? {
            val f = File(root, path)
            return if (f.isFile) f.inputStream() else null
        }
    }

    data class SeedReport(
        val set: String,
        val assetRoot: String,
        val targetDir: String,
        /** Is run me copy hui files. */
        val copiedFiles: Int,
        val copiedBytes: Long,
        /** Pehle se maujood hone par chhooti gayi files. */
        val skippedExisting: Int,
        /** Copy na ho payi files (path list). */
        val failed: List<String>,
        val durationMs: Long,
        val version: Int,
        /** Marker pehle se tha — kuch nahi kiya. */
        val alreadySeeded: Boolean = false
    )

    /**
     * HermesApp.onCreate se — turant laut-ta hai; teeno set background
     * thread par seed hote hain. Koi gadbad seed ko kabhi crash nahi
     * karne deti — galti sirf Log me jati hai.
     */
    fun seedAllSkills(context: Context, skillsDir: File) {
        val source = AndroidSkillAssets(context.assets)
        Thread({
            try {
                val reports = seedAll(source, skillsDir)
                for (r in reports) {
                    Log.i(
                        TAG,
                        "seed ${r.set}: copied=${r.copiedFiles} skipped=${r.skippedExisting} " +
                            "failed=${r.failed.size} alreadySeeded=${r.alreadySeeded} -> ${r.targetDir}"
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "skill seed failed: ${e.message}")
            }
        }, "skill-seed").apply { isDaemon = true; start() }
    }

    /**
     * Teeno set seed karo (synchronous — caller background par bulaye).
     * `skillsDir` profile-wise ho sakta hai; optional/Rin dirs uske
     * parent (profile home / filesDir) se nikale jate hain.
     */
    fun seedAll(source: SkillAssetSource, skillsDir: File): List<SeedReport> {
        val filesDir = skillsDir.parentFile
        val reports = ArrayList<SeedReport>(3)
        reports += seedSet(
            source = source,
            setName = "bundled",
            assetRoot = BUNDLED_ASSET_ROOT,
            targetDir = skillsDir,
            markerDir = filesDir ?: skillsDir,
            skipTopLevel = BUNDLED_SKIP_TOP_LEVEL
        )
        if (filesDir != null) {
            reports += seedSet(
                source = source,
                setName = "optional",
                assetRoot = OPTIONAL_ASSET_ROOT,
                targetDir = File(filesDir, OPTIONAL_DIR_NAME),
                markerDir = filesDir
            )
            reports += seedSet(
                source = source,
                setName = "rin",
                assetRoot = RIN_ASSET_ROOT,
                targetDir = File(skillsDir, SkillManager.LIBRARY_SUBDIR),
                markerDir = filesDir
            )
        } else {
            reports += SeedReport(
                set = "optional", assetRoot = OPTIONAL_ASSET_ROOT, targetDir = "",
                copiedFiles = 0, copiedBytes = 0, skippedExisting = 0,
                failed = listOf("skillsDir ka parent nahi — filesDir nahi mila"),
                durationMs = 0, version = SEED_VERSION
            )
            reports += SeedReport(
                set = "rin", assetRoot = RIN_ASSET_ROOT, targetDir = "",
                copiedFiles = 0, copiedBytes = 0, skippedExisting = 0,
                failed = listOf("skillsDir ka parent nahi — filesDir nahi mila"),
                durationMs = 0, version = SEED_VERSION
            )
        }
        return reports
    }

    /**
     * Ek set seed karo. Marker ho toh turant `alreadySeeded` report.
     * Warna copy-if-absent chalao, phir marker likho (purane version
     * wale marker hata kar).
     */
    fun seedSet(
        source: SkillAssetSource,
        setName: String,
        assetRoot: String,
        targetDir: File,
        markerDir: File,
        skipTopLevel: Set<String> = emptySet()
    ): SeedReport {
        val started = System.currentTimeMillis()
        val marker = File(markerDir, ".seed-$setName-v$SEED_VERSION")
        if (marker.exists()) {
            return SeedReport(
                set = setName, assetRoot = assetRoot,
                targetDir = targetDir.absolutePath,
                copiedFiles = 0, copiedBytes = 0, skippedExisting = 0,
                failed = emptyList(),
                durationMs = System.currentTimeMillis() - started,
                version = SEED_VERSION, alreadySeeded = true
            )
        }
        val counts = CopyCounts()
        val rootExists = try {
            val listing = source.list(assetRoot)
            listing != null || try {
                source.open(assetRoot)?.close()
                true
            } catch (e: Exception) {
                false
            }
        } catch (e: Exception) {
            false
        }
        if (!rootExists) {
            // Asset root hi nahi hai (APK build me dir chhooti ho) — marker
            // NAHI likhte, warna seed hamesha ke liye chup-chaap ruk jata.
            return SeedReport(
                set = setName, assetRoot = assetRoot,
                targetDir = targetDir.absolutePath,
                copiedFiles = 0, copiedBytes = 0, skippedExisting = 0,
                failed = listOf("asset root missing: $assetRoot"),
                durationMs = System.currentTimeMillis() - started,
                version = SEED_VERSION
            )
        }
        copyTree(source, assetRoot, assetRoot, targetDir, skipTopLevel, counts)
        // Purane version ke marker hatao, naya likho.
        markerDir.listFiles()
            ?.filter { it.name.startsWith(".seed-$setName-v") && it != marker }
            ?.forEach { runCatching { it.delete() } }
        runCatching { marker.writeText(SEED_VERSION.toString()) }
        return SeedReport(
            set = setName, assetRoot = assetRoot,
            targetDir = targetDir.absolutePath,
            copiedFiles = counts.copiedFiles, copiedBytes = counts.copiedBytes,
            skippedExisting = counts.skippedExisting, failed = counts.failed,
            durationMs = System.currentTimeMillis() - started,
            version = SEED_VERSION
        )
    }

    private class CopyCounts {
        var copiedFiles: Int = 0
        var copiedBytes: Long = 0L
        var skippedExisting: Int = 0
        val failed: ArrayList<String> = ArrayList()
    }

    /**
     * Asset tree ko recursive copy karo. `list` khaali ho toh path ko
     * file samjho (Rin ke `copyAssetDir` jaisa — AssetManager file par
     * khaali list deta hai). Jo file pehle se hai woh chhooti nahi jati.
     */
    private fun copyTree(
        source: SkillAssetSource,
        assetPath: String,
        assetRoot: String,
        dest: File,
        skipTopLevel: Set<String>,
        counts: CopyCounts
    ) {
        val children = try {
            source.list(assetPath)
        } catch (e: Exception) {
            counts.failed += assetPath
            return
        }
        if (children.isNullOrEmpty()) {
            if (dest.exists()) {
                counts.skippedExisting++
                return
            }
            val input = try {
                source.open(assetPath)
            } catch (e: Exception) {
                null
            } ?: return // na file na dir — chhodo (jaise khaali folder)
            try {
                dest.parentFile?.mkdirs()
                input.use { ins ->
                    dest.outputStream().use { outs -> ins.copyTo(outs) }
                }
                counts.copiedFiles++
                counts.copiedBytes += dest.length()
            } catch (e: Exception) {
                counts.failed += assetPath
                runCatching { dest.delete() }
            }
            return
        }
        dest.mkdirs()
        for (child in children) {
            if (assetPath == assetRoot && child in skipTopLevel) continue
            copyTree(source, "$assetPath/$child", assetRoot, File(dest, child), skipTopLevel, counts)
        }
    }

    // -----------------------------------------------------------------
    // Seed ki guard/linter jaanch
    // -----------------------------------------------------------------

    data class SeedGuardReport(
        /** Jaanchi gayi skills (SKILL.md wali dirs). */
        val scannedSkills: Int,
        /** Guard verdict "dangerous" — hard-block wali skills ke naam. */
        val dangerous: List<String>,
        /** Guard verdict "caution" wali skills ke naam. */
        val caution: List<String>,
        /** Linter ERROR wali skills — naam -> error ginti. */
        val lintErrors: Map<String, Int>,
        val durationMs: Long
    )

    /**
     * Seeded skills par guard + linter chalao (background par bulana —
     * 3,800+ skills par kuch waqt lagta hai). Index se naam/path lo
     * (SkillManager ka discovery niyam hi chalta hai — nested support
     * SKILL.md isme nahi aati), phir har skill dir par `scanSkill` +
     * `lintSkill`. Report JSON `filesDir/.seed-guard-report.json` me
     * bhi likhi jati hai; naam-sirf lists yaha laut-ti hain (poori
     * findings file me hain).
     *
     * Koi skill "dangerous" mile toh bhi seed nahi rukti — report me
     * darj hoti hai; rokna/curate karna HermesApp/UI ka kaam hai
     * (pending wiring — SkillManager ko report se jodna baaki).
     */
    suspend fun verifySeeded(
        skillManager: SkillManager,
        optionalDir: File?,
        filesDir: File
    ): SeedGuardReport = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val dangerous = ArrayList<String>()
        val caution = ArrayList<String>()
        val lintErrors = LinkedHashMap<String, Int>()
        var scanned = 0

        val index = skillManager.loadIndex()
        for (skill in index.skills) {
            val dir = File(skill.path).parentFile ?: continue
            val source = if (skill.fromLibrary) "community" else "official"
            scanned++
            checkOne(dir, skill.name, source, dangerous, caution, lintErrors)
        }
        // Optional dir index me nahi hai — alag se walk karo.
        if (optionalDir != null && optionalDir.isDirectory) {
            optionalDir.walkTopDown()
                .onEnter { d -> !d.name.startsWith(".") }
                .filter { it.isFile && it.name == SkillManager.SKILL_FILE }
                .sortedBy { it.absolutePath }
                .forEach { skillMd ->
                    val dir = skillMd.parentFile ?: return@forEach
                    scanned++
                    val name = dir.name
                    checkOne(dir, name, "official", dangerous, caution, lintErrors)
                }
        }

        val report = SeedGuardReport(
            scannedSkills = scanned,
            dangerous = dangerous.sorted(),
            caution = caution.sorted(),
            lintErrors = lintErrors,
            durationMs = System.currentTimeMillis() - started
        )
        runCatching {
            val json = buildJsonObject {
                put("scannedSkills", report.scannedSkills)
                put("durationMs", report.durationMs)
                putJsonArray("dangerous") { report.dangerous.forEach { add(JsonPrimitive(it)) } }
                putJsonArray("caution") { report.caution.forEach { add(JsonPrimitive(it)) } }
                putJsonArray("lintErrors") {
                    report.lintErrors.forEach { (name, count) ->
                        add(buildJsonObject { put("name", name); put("errors", count) })
                    }
                }
            }
            File(filesDir, ".seed-guard-report.json")
                .writeText(json.toString(), Charsets.UTF_8)
        }
        report
    }

    private fun checkOne(
        dir: File,
        name: String,
        source: String,
        dangerous: MutableList<String>,
        caution: MutableList<String>,
        lintErrors: MutableMap<String, Int>
    ) {
        try {
            when (SkillsGuard.scanSkill(dir, source).verdict) {
                "dangerous" -> dangerous += name
                "caution" -> caution += name
            }
        } catch (e: Exception) {
            // Ek skill ki jaanch ki haar poori jaanch nahi rokti.
        }
        try {
            val errors = SkillLinter.lintSkill(File(dir, SkillManager.SKILL_FILE))
                .count { it.severity == SkillLinter.ERROR }
            if (errors > 0) lintErrors[name] = errors
        } catch (e: Exception) {
            // Jaise upar — ek ki haar baaki ko nahi rokti.
        }
    }
}
