package com.hermes.agent.skills

import java.io.File
import java.io.FileNotFoundException

/**
 * Skill bundles — ek slash command se kai skills ek saath — §7.
 *
 * Asal roop: `agent/skill_bundles.py` (206 lines). YAML files
 * `<HERMES_HOME>/skill-bundles/` me: `name`, `description`,
 * `skills: [...]`, optional `instruction`; file stem = fallback naam.
 * `/<bundle>` member skills ko ek hi user message me load karta hai.
 *
 * Native jagah: `<filesDir>/skill-bundles/` (skills root ka parent —
 * asal `HERMES_HOME` ka barabar). Bundle CRUD `hermes bundles`
 * CLI ke barabar hai (yaha callable entries ke roop me; CLI surface
 * §11 ke saath aayega).
 *
 * **Guard ka rishta:** bundle khud sirf YAML hai — koi nayi skill
 * disk par nahi aati, isliye save par guard scan nahi hota (member
 * skills apne install ke waqt hi scan ho chuki hoti hain). Load ke
 * waqt member wahi rasta lete hain jo skill command leta hai
 * ([SkillCommands.loadSkillPayload] + usage bump).
 *
 * **Cache:** asal ki tarah mtime fingerprint (bundle files + dir ki
 * mtime — dir mtime deletion pakadta hai); badla toh dobara scan.
 */
data class SkillBundleInfo(
    val name: String,
    val slug: String,
    val skills: List<String>,
    val path: String,
    val description: String,
    val instruction: String
)

/** Bundle dispatch ka seam — [SkillCommands] bundle ko skill se pehle dekhta hai. */
interface BundleCommandResolver {
    /** User ke type kiye command ko `/slug` key me badlo, warna null. */
    fun resolveBundleCommandKey(command: String): String?

    /** Bundle invocation ka message banao: `(message, loaded, missing)` ya null. */
    suspend fun buildBundleInvocationMessage(
        cmdKey: String,
        userInstruction: String = "",
        taskId: String? = null,
        platform: String? = null
    ): Triple<String, List<String>, List<String>>?
}

class SkillBundles(
    private val bundlesDir: File,
    private val skillCommands: SkillCommands
) : BundleCommandResolver {

    private var cachedBundles: Map<String, SkillBundleInfo>? = null
    private var cachedMtime: Long? = null

    companion object {
        /** Default bundles dir — skills root ka parent (asal `<HERMES_HOME>/skill-bundles`). */
        fun defaultBundlesDir(skillsRoot: File): File = File(skillsRoot.parentFile, "skill-bundles")
    }

    init {
        bundlesDir.mkdirs()
    }

    // ------------------------------------------------------------------
    // Discovery / cache
    // ------------------------------------------------------------------

    /** Bundle files dobara padho — asal `scan_bundles` (duplicate slug: pehli alphabetical jeet-ti hai). */
    fun scanBundles(): Map<String, SkillBundleInfo> {
        val files = iterBundleFiles()
        val out = LinkedHashMap<String, SkillBundleInfo>()
        for (file in files) {
            val info = loadBundleFile(file) ?: continue
            val key = "/${info.slug}"
            if (key in out) {
                // Asal warning log karta hai; yaha chup — pehli wali rehti hai.
                continue
            }
            out[key] = info
        }
        cachedBundles = out
        cachedMtime = maxMtime(files)
        return out
    }

    /** Ab ke bundles (mtime badla ho toh dobara scan) — asal `get_skill_bundles`. */
    fun getSkillBundles(): Map<String, SkillBundleInfo> {
        val files = iterBundleFiles()
        val current = maxMtime(files)
        if (cachedBundles == null || cachedMtime != current) {
            return scanBundles()
        }
        return cachedBundles!!
    }

    /** User ke type kiye command ko `/slug` key me badlo — asal `resolve_bundle_command_key`. */
    override fun resolveBundleCommandKey(command: String): String? =
        resolveSlashKey(command, getSkillBundles())

    /**
     * Dobara scan karke diff do — asal `reload_bundles`
     * (`added`/`removed`/`unchanged`/`total`, `reload_skills` jaisa roop).
     */
    fun reloadBundles(): ReloadResult {
        val before = commandSnapshot(cachedBundles ?: emptyMap()) { it.description }
        val fresh = scanBundles()
        val after = commandSnapshot(fresh) { it.description }
        val diff = diffCommandSnapshots(before, after)
        return ReloadResult(diff, fresh.size)
    }

    /** Slug-sort wali bundle list (display ke liye) — asal `list_bundles`. */
    fun listBundles(): List<SkillBundleInfo> =
        getSkillBundles().values.sortedBy { it.slug }

    // ------------------------------------------------------------------
    // Invocation
    // ------------------------------------------------------------------

    /**
     * Bundle invocation ka user message banao — asal
     * `build_bundle_invocation_message`: `(message, loaded, missing)`
     * ya null (bundle na mile ya koi skill load na ho). Missing
     * member chhoot jate hain (note ke saath); disabled bhi
     * (platform list yaha phir lagti hai — load seedha payload se
     * hota hai, scan-time filter bypass hota hai).
     */
    override suspend fun buildBundleInvocationMessage(
        cmdKey: String,
        userInstruction: String,
        taskId: String?,
        platform: String?
    ): Triple<String, List<String>, List<String>>? {
        val info = getSkillBundles()[cmdKey] ?: return null
        val result = skillCommands.loadSkillBlocks(
            identifiers = info.skills.map { it.trim() },
            load = { identifier -> skillCommands.loadSkillPayload(identifier, taskId) },
            activationNote = { name ->
                "[Loaded as part of the \"${info.name}\" skill bundle.]"
            },
            taskId = taskId,
            disabledNames = skillCommands.disabledSkillNames(platform)
        )
        if (result.blocks.isEmpty()) return null
        val header = skillCommands.scaffoldHeader(
            subject = "\"${info.name}\" skill bundle",
            loadedNames = result.loadedNames,
            leadLines = listOf("Bundle: ${info.name}"),
            missing = result.missing,
            disabled = result.disabled,
            extraInstruction = info.instruction,
            userInstruction = userInstruction
        )
        return Triple(
            (listOf(header) + result.blocks).joinToString("\n\n"),
            result.loadedNames,
            result.missing
        )
    }

    // ------------------------------------------------------------------
    // File CRUD (`hermes bundles` ke barabar)
    // ------------------------------------------------------------------

    /** Bundle naam se uska canonical path — asal `bundle_path_for`. */
    fun bundlePathFor(name: String): File {
        val slug = slugifySkillName(name)
        if (slug.isEmpty()) {
            throw IllegalArgumentException("Bundle name '$name' normalizes to an empty slug")
        }
        return File(bundlesDir, "$slug.yaml")
    }

    /**
     * Bundle disk par likho aur cache taaza karo — asal `save_bundle`.
     * Pehle se ho aur `overwrite` na ho toh [FileAlreadyExistsException];
     * khaali naam/skills par [IllegalArgumentException].
     */
    fun saveBundle(
        name: String,
        skills: List<String>,
        description: String = "",
        instruction: String = "",
        overwrite: Boolean = false
    ): File {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) throw IllegalArgumentException("Bundle name is required")
        val cleanedSkills = skills.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanedSkills.isEmpty()) throw IllegalArgumentException("Bundle must reference at least one skill")
        val path = bundlePathFor(cleanName)
        if (path.exists() && !overwrite) {
            throw FileAlreadyExistsException(path, reason = "Bundle already exists at $path")
        }
        path.parentFile?.mkdirs()
        val lines = ArrayList<String>()
        lines += "name: ${yamlScalar(cleanName)}"
        lines += "skills:"
        cleanedSkills.forEach { lines += "- ${yamlScalar(it)}" }
        if (description.isNotBlank()) lines += "description: ${yamlScalar(description.trim())}"
        if (instruction.isNotBlank()) lines += "instruction: ${yamlScalar(instruction.trim())}"
        path.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
        scanBundles()
        return path
    }

    /** Bundle mitakar uska path do — asal `delete_bundle` (na ho toh [FileNotFoundException]). */
    fun deleteBundle(name: String): File {
        val path = bundlePathFor(name)
        if (!path.exists()) throw FileNotFoundException("No bundle at $path")
        path.delete()
        scanBundles()
        return path
    }

    /** Naam (slug-normalized) se bundle dhoondho — asal `get_bundle`. */
    fun getBundle(name: String): SkillBundleInfo? =
        getSkillBundles()["/${slugifySkillName(name)}"]

    // ------------------------------------------------------------------
    // YAML (chhota subset — bundle format flat hai)
    // ------------------------------------------------------------------

    /** Ek bundle YAML padho; gadbad par null (log karke chhodo — ek toota bundle discovery nahi todta). */
    private fun loadBundleFile(path: File): SkillBundleInfo? {
        val text = try {
            path.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        val data = parseBundleYaml(text) ?: return null
        val name = (data["name"] as? String)?.trim().orEmpty().ifEmpty { path.nameWithoutExtension }
        if (name.isEmpty()) return null
        val rawSkills = data["skills"] as? List<*> ?: return null
        val skills = rawSkills.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
        if (skills.isEmpty()) return null
        val slug = slugifySkillName(name)
        if (slug.isEmpty()) return null
        return SkillBundleInfo(
            name = name,
            slug = slug,
            skills = skills,
            path = path.absolutePath,
            description = ((data["description"] as? String)?.trim().orEmpty())
                .ifEmpty { "Load ${skills.size} skills as a bundle" },
            instruction = (data["instruction"] as? String)?.trim().orEmpty()
        )
    }

    /**
     * Bundle YAML ka chhota parser: flat `key: value` + `skills:` ke
     * neeche `- item` lines. Quoted scalar kholte hain; nested map
     * nahi hota (bundle format flat hai).
     */
    private fun parseBundleYaml(text: String): Map<String, Any>? {
        val out = LinkedHashMap<String, Any>()
        var skillsList: MutableList<String>? = null
        for (rawLine in text.lines()) {
            if (rawLine.isBlank() || rawLine.trim().startsWith("#")) continue
            val line = rawLine.trim()
            if (line.startsWith("- ")) {
                val item = unquoteYaml(line.removePrefix("-").trim())
                if (skillsList != null && item.isNotEmpty()) skillsList.add(item)
                continue
            }
            val colon = line.indexOf(':')
            if (colon < 0) continue
            val key = line.substring(0, colon).trim()
            if (key.isEmpty() || key.contains(' ')) continue
            val rest = line.substring(colon + 1).trim()
            if (rest.isEmpty()) {
                if (key == "skills") {
                    skillsList = ArrayList()
                    out[key] = skillsList
                }
                continue
            }
            skillsList = null
            out[key] = unquoteYaml(rest)
        }
        return out
    }

    /** YAML scalar se quotes hatakar do. */
    private fun unquoteYaml(value: String): String {
        val v = value.trim()
        if (v.length >= 2 &&
            ((v.startsWith("\"") && v.endsWith("\"")) ||
                (v.startsWith("'") && v.endsWith("'")))
        ) {
            return v.substring(1, v.length - 1)
                .replace("\\\"", "\"").replace("\\\\", "\\")
        }
        return v
    }

    /** YAML dump ke liye scalar — zaroorat par double-quote karo. */
    private fun yamlScalar(value: String): String {
        val needsQuote = value.isEmpty() || value != value.trim() ||
            value.contains(':') || value.contains('#') || value.contains('\n') ||
            value.startsWith("- ") || value.startsWith("\"") || value.startsWith("'")
        if (!needsQuote) return value
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n")
        return "\"$escaped\""
    }

    private fun iterBundleFiles(): List<File> {
        if (!bundlesDir.isDirectory) return emptyList()
        return bundlesDir.listFiles { file ->
            file.isFile && (file.name.endsWith(".yaml") || file.name.endsWith(".yml"))
        }?.sortedBy { it.absolutePath } ?: emptyList()
    }

    /** Bundle files + dir ki sabse badi mtime (dir mtime deletion pakadta hai) — asal `_max_mtime`. */
    private fun maxMtime(files: List<File>): Long {
        var max = 0L
        for (file in listOf(bundlesDir) + files) {
            try {
                val mtime = file.lastModified()
                if (mtime > max) max = mtime
            } catch (e: Exception) {
                continue
            }
        }
        return max
    }
}
