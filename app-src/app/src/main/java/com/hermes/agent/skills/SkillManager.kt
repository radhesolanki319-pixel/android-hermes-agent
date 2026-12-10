package com.hermes.agent.skills

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Skills reader — FINAL_PLAN Kadam 6 (pehle sirf PADHNA).
 *
 * Asal roop: `skills/` ka SKILL.md format (agentskills.io standard,
 * notes/skills §2–§5). Format NAHI badlega — is repo ki skills aur Rin
 * ki 3,786 skills waise ki waise chalengi. Har turn me:
 *   1. Skills folder ka scan → frontmatter padhna → index banana.
 *   2. Index system prompt ke `## Skills` / `<available_skills>` block
 *      me jata hai (asal `agent/prompt_builder.py` ka roop hu-ba-hu).
 *   3. Model ko skill chahiye ho toh `skill_view(name)` tool se poori
 *      SKILL.md padhta hai (SkillTool).
 *
 * Skill khud banana/sudhaarna BAAD ME hai, user ki saaf anumati ke
 * saath — isiliye yaha sirf padhne wale raaste hain.
 *
 * Skills app ke private folder (`filesDir/skills`) me rehti hain —
 * asal Hermes me `~/.hermes/skills/` wali jagah (notes/skills §3).
 * Seed `AssetSkillSeeder` se hota hai (assets package): Hermes ki 58
 * sakriya skills seedha root me, Rin ki 3,786 library skills `rin/`
 * subdir me, optional 154 alag `skills-optional/` dir me (Hub se
 * install hone par hi active dir me aati hain).
 */
data class Skill(
    val name: String,
    val description: String,
    val version: String?,
    val author: String?,
    val category: String,
    val platforms: List<String>,
    val tags: List<String>,
    val relatedSkills: List<String>,
    val prerequisiteCommands: List<String>,
    /** Asal flag — sirf metadata; index se bahar NAHI karta (§ neeche). */
    val disableModelInvocation: Boolean,
    /** SKILL.md ka poora path phone par. */
    val path: String,
    /** Skills root ke andar ka relative path (category ke liye). */
    val relativePath: String,
    /** Rin library (`rin/` subdir) se aayi skill — catalog me nahi aati,
     * par naam se `skill_view` se load hoti hai. */
    val fromLibrary: Boolean = false
)

data class SkillIndex(
    /** Android par chalne wali skills (chhaant ke baad), naam se sort. */
    val skills: List<Skill>,
    /** Ek hi naam ki doosri copy — index me nahi aayi (asal: unloadable). */
    val duplicateNames: List<String>,
    /** Chhaant se bahar hui skills ki ginti (jaanch/report ke liye). */
    val excludedCount: Int
)

class SkillManager(private val skillsRoot: File) {

    private val mutex = Mutex()
    private var cached: SkillIndex? = null
    private var cachedFingerprint: String? = null

    /**
     * Skill usage ka hisaab (`.usage.json`) — isi skills root par।
     * HermesApp ka apna instance bhi yahi file khata hai; store ke
     * andar lock file-wise sajha hai (asal flock), isliye do
     * instance surakshit hain। Tools (skill_view / skill_manage)
     * telemetry yahi se lagate hain।
     */
    val usageStore: SkillUsageStore by lazy { SkillUsageStore(skillsRoot) }

    init {
        // Folder na ho toh banao — pehli baar khaali index milega.
        skillsRoot.mkdirs()
    }

    /**
     * Skills index — folder badla ho toh dobara scan, warna cache.
     * Scan ki gadbad (folder na mile, file na padhe) turn ko kabhi
     * nahi rokti: khaali index milta hai.
     */
    suspend fun loadIndex(): SkillIndex = mutex.withLock {
        val fingerprint = fingerprint()
        if (cached != null && cachedFingerprint == fingerprint) {
            return cached!!
        }
        val index = scan()
        cached = index
        cachedFingerprint = fingerprint
        index
    }

    /**
     * Naam se skill dhundo — pehle exact, phir case-insensitive
     * (asal skill_view ka canonical naam yahi se milta hai;
     * usage telemetry bhi isi naam par lagti hai)।
     */
    suspend fun findSkill(name: String): Skill? {
        val index = loadIndex()
        return index.skills.firstOrNull { it.name == name }
            ?: index.skills.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    /** Ek skill ki poori SKILL.md — naam na mile toh null. */
    suspend fun view(name: String): String? {
        val skill = findSkill(name) ?: return null
        return withContext(Dispatchers.IO) { readCapped(File(skill.path)) }
    }

    /**
     * System prompt ka `## Skills` block — asal `prompt_builder.py`
     * (lines 1478–1498) ka roop. Koi skill na ho toh khaali string
     * (asal bhi wahi karta hai: "Render the ## Skills block; '' when
     * there is nothing to list").
     *
     * Rin wala niyam (Hermes ke asal prompt_builder me is flag par koi
     * chhaant nahi — waha ye flag hai hi nahi — par Rin ke `SkillStore.
     * catalog()` me hai, aur usi library ke 3,786 skills yaha seed hain):
     * `disable-model-invocation: true` wali skills catalog me NAHI
     * aati — warna har prompt me 3,786 naam bhar jate. Ye sirf catalog
     * ki chhaant hai: skill index me rehti hai, `findSkill`/`view` se
     * naam le kar load hoti hai (Rin ka `view` bhi aise hi karta hai).
     *
     * Do asal jumle yaha NAHI liye gaye — unke auzaar abhi nahi hain:
     * "fix it with skill_manage(action='patch')" aur "offer to save as
     * a skill" (skill likhna BAAD ME, Kadam 6 ke baad). Model ko aise
     * tool ka naam nahi dikhana jo hai hi nahi.
     */
    suspend fun buildSkillsBlock(): String {
        val index = loadIndex()
        val listed = index.skills.filter { !it.disableModelInvocation }
        if (listed.isEmpty()) return ""
        val lines = ArrayList<String>()
        for ((category, entries) in listed.groupBy { it.category }
            .toSortedMap()) {
            lines += "  $category:"
            for (skill in entries.sortedBy { it.name }) {
                val desc = truncateDescription(skill.description)
                lines += if (desc.isNotEmpty()) "    - ${skill.name}: $desc"
                else "    - ${skill.name}"
            }
        }
        val hiddenNote = if (index.duplicateNames.isNotEmpty()) {
            "\n(A copy of ${index.duplicateNames.sorted().joinToString(", ")} " +
                "is not listed: it shares its name with another skill in the " +
                "same skills directory, so skill_view cannot load it — " +
                "rename one.)"
        } else ""
        return buildString {
            append("## Skills\n")
            append(
                "Before replying, scan the skills below. If a skill matches or is " +
                    "even partially relevant to your task, you MUST load it with " +
                    "skill_view(name) and follow its instructions. Err on the side of " +
                    "loading — it is always better to have context you don't need than " +
                    "to miss critical steps, pitfalls, or established workflows. " +
                    "Skills contain specialized knowledge — API endpoints, tool-specific " +
                    "commands, and proven workflows that outperform general-purpose " +
                    "approaches. Load the skill even if you think you could handle the " +
                    "task with basic tools like terminal. Skills also encode the user's " +
                    "preferred approach, conventions, and quality standards for tasks " +
                    "like code review, planning, and testing — load them even for tasks " +
                    "you already know how to do, because the skill defines how it " +
                    "should be done here.\n"
            )
            append("\n<available_skills>\n")
            append(lines.joinToString("\n"))
            append("\n</available_skills>\n\n")
            append("Only proceed without loading a skill if genuinely none are relevant to the task.")
            append(hiddenNote)
        }
    }

    /** Folder ka fingerprint — badla toh dobara scan. */
    private fun fingerprint(): String {
        var count = 0
        var maxModified = 0L
        var totalSize = 0L
        collectSkillFiles().forEach { file ->
            count++
            if (file.lastModified() > maxModified) maxModified = file.lastModified()
            totalSize += file.length()
        }
        return "$count:$maxModified:$totalSize"
    }

    private suspend fun scan(): SkillIndex = withContext(Dispatchers.IO) {
        val files = collectSkillFiles()
        val byName = LinkedHashMap<String, Skill>()
        val duplicates = ArrayList<String>()
        var excluded = 0
        for (file in files) {
            val skill = parseSkillFile(file) ?: continue
            if (!isAndroidEligible(skill.platforms)) {
                excluded++
                continue
            }
            val existing = byName[skill.name]
            if (existing != null) {
                // Naam ki takkar: library (`rin/`) wali copy kabhi
                // bundled/user wali ko nahi haraati — Hermes ki apni
                // skill hamesha jeetti hai (37 naam dono me hain).
                // Warna pehli copy (sorted path wali) jeetti hai — asal
                // ka "stable: first entry per name wins" (prompt_builder).
                if (existing.fromLibrary && !skill.fromLibrary) {
                    byName[skill.name] = skill
                }
                if (skill.name !in duplicates) duplicates += skill.name
                continue
            }
            byName[skill.name] = skill
        }
        SkillIndex(
            skills = byName.values.sortedBy { it.name },
            duplicateNames = duplicates,
            excludedCount = excluded
        )
    }

    /**
     * Saare SKILL.md — recursive, chhupa folder nahi, sort order pakka.
     * Asal `_build_skills_manifest` (prompt_builder) wala niyam: excluded
     * dirs (`.git`, `node_modules`, ...) me nahi jhakte, aur kisi skill
     * root ke andar ke support dirs (`references`, `templates`, `assets`,
     * `scripts`) me pada SKILL.md alag skill NAHI hota (jaise Rin ki
     * `app-builder/templates/SKILL.md` — woh `app-builder` ka template
     * hai, apni skill nahi).
     */
    private fun collectSkillFiles(): List<File> {
        if (!skillsRoot.isDirectory) return emptyList()
        val found = ArrayList<File>()
        skillsRoot.walkTopDown()
            .onEnter { dir ->
                if (found.size >= MAX_SKILL_FILES) return@onEnter false
                if (dir.name.startsWith(".")) return@onEnter false
                if (dir != skillsRoot && dir.name in EXCLUDED_SKILL_DIRS) return@onEnter false
                if (dir != skillsRoot && dir.name in SKILL_SUPPORT_DIRS &&
                    File(dir.parentFile, SKILL_FILE).isFile
                ) return@onEnter false
                true
            }
            .forEach { file ->
                if (found.size >= MAX_SKILL_FILES) return@forEach
                if (file.isFile && file.name == SKILL_FILE) found += file
            }
        return found.sortedBy { it.absolutePath }
    }

    /** Ek SKILL.md → Skill; naam/description na ho toh chhodo. */
    private fun parseSkillFile(file: File): Skill? {
        val head = try {
            readCapped(file, FRONTMATTER_READ_CHARS)
        } catch (e: Exception) {
            return null
        }
        val fm = SkillFrontmatterParser.parse(head)
        val name = fm.name?.takeIf { it.isNotBlank() }
            ?: file.parentFile?.name?.takeIf { it.isNotBlank() }
            ?: return null
        val description = fm.description?.trim().orEmpty()
        val relative = try {
            file.relativeTo(skillsRoot).path.replace(File.separatorChar, '/')
        } catch (e: Exception) {
            file.name
        }
        // Category: frontmatter pehle; warna root ke neeche pehla hissa
        // (Hermes layout `apple/apple-notes/SKILL.md` → "apple"). Rin
        // layout (`rin/<naam>/SKILL.md`) me pehla hissa "rin" hota hai —
        // library skills ki category wahi hai. Seedha root ke neeche
        // (`<naam>/SKILL.md`) koi samooha nahi hota, isliye "general".
        val segments = relative.split('/')
        val category = fm.category
            ?: if (segments.size >= 3) segments[0] else DEFAULT_CATEGORY
        return Skill(
            name = name,
            description = description,
            version = fm.version,
            author = fm.author,
            category = category,
            platforms = fm.platforms,
            tags = fm.tags,
            relatedSkills = fm.relatedSkills,
            prerequisiteCommands = fm.prerequisiteCommands,
            disableModelInvocation = fm.disableModelInvocation,
            path = file.absolutePath,
            relativePath = relative,
            fromLibrary = segments.firstOrNull() == LIBRARY_SUBDIR
        )
    }

    /**
     * Android chhaant (notes/skills §5 — platforms/prerequisites):
     * - `platforms` khaali ho toh skill aam hai — chalegi.
     * - `android` ya `linux` ho toh chalegi (Android Linux par hi hai;
     *   skill ke andar ki shartein model skill_view se padh lega).
     * - Sirf desktop OS ho (jaise `[macos]` wali apple-notes, ya
     *   `[windows]`) toh model ko dikhegi hi nahi.
     * `prerequisites.commands` (jaise `memo`, `brew`) ki gehraai wali
     * jaanch abhi nahi — terminal tool aane par (Kadam 5 follow-up)
     * command ki uplabdhata se jodegi.
     */
    private fun isAndroidEligible(platforms: List<String>): Boolean {
        if (platforms.isEmpty()) return true
        val lower = platforms.map { it.lowercase() }
        return "android" in lower || "linux" in lower
    }

    private fun truncateDescription(description: String): String {
        val oneLine = description.replace(Regex("\\s+"), " ").trim()
        return if (oneLine.length <= INDEX_DESCRIPTION_MAX_CHARS) oneLine
        else oneLine.take(INDEX_DESCRIPTION_MAX_CHARS).trimEnd() + "…"
    }

    /** File padho, seema se upar ho toh kaato + nishan jodo. Poori file
     * kabhi memory me nahi aati — badi file par bhi sirf head padhta hai. */
    private fun readCapped(file: File, maxChars: Int = MAX_SKILL_CONTENT_CHARS): String {
        val sb = StringBuilder()
        file.bufferedReader().use { reader ->
            val buf = CharArray(8192)
            var remaining = maxChars + 1
            while (remaining > 0) {
                val n = reader.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                sb.append(buf, 0, n)
                remaining -= n
            }
        }
        val text = sb.toString()
        return if (text.length <= maxChars) text
        else text.take(maxChars) + "\n\n[... skill content truncated at $maxChars characters ...]"
    }

    companion object {
        /** App ke filesDir ke andar skills folder ka naam. */
        const val DIR_NAME = "skills"

        /** Rin library ka subdir — `skills/rin/<naam>/SKILL.md`
         * (AssetSkillSeeder yahi seed karta hai). */
        const val LIBRARY_SUBDIR = "rin"

        /** Scanner se bahar wale dir naam (asal `EXCLUDED_SKILL_DIRS`,
         * agent/skill_utils.py — `SkillCuratorBackup` me bhi wahi set hai). */
        private val EXCLUDED_SKILL_DIRS: Set<String> = setOf(
            ".git", ".github", ".hub", ".archive", ".curator_backups", ".locks",
            ".venv", "venv", "node_modules", "site-packages", "__pycache__",
            ".tox", ".nox", ".pytest_cache", ".mypy_cache", ".ruff_cache"
        )

        /** Skill root ke andar ke support dir (asal `SKILL_SUPPORT_DIRS`).
         * Inke andar pada SKILL.md alag skill nahi hota. */
        private val SKILL_SUPPORT_DIRS: Set<String> =
            setOf("references", "templates", "assets", "scripts")

        /** Ek SKILL.md file ka naam (agentskills.io standard). */
        const val SKILL_FILE = "SKILL.md"

        /** Scan ki seema — Rin ki library (~3,800) se upar kaafi hai. */
        const val MAX_SKILL_FILES = 10_000

        /** Asal `skill_manager_tool.py` ka MAX_SKILL_CONTENT_CHARS. */
        const val MAX_SKILL_CONTENT_CHARS = 100_000

        /** Index scan me frontmatter ke liye kitna padhna hai. */
        const val FRONTMATTER_READ_CHARS = 64 * 1024

        /** Index me description ki seema (asal bhi kaat-ta hai). */
        const val INDEX_DESCRIPTION_MAX_CHARS = 200

        /** Category na mile toh. */
        const val DEFAULT_CATEGORY = "general"
    }
}
