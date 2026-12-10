package com.hermes.agent.skills

import com.hermes.agent.config.HermesConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Skill slash commands + bundles ka darwaza — §7 "Skill bundles aur
 * skill commands (skill ko seedha bulana)".
 *
 * Asal roop: `agent/skill_commands.py` (901 lines) + `agent/skill_bundles.py`
 * (206 lines) + `agent/skill_preprocessing.py` (template vars / inline shell).
 * Asal me yeh CLI aur gateway dono se `/skill-name` bulata hai; Android
 * par chat aur API dono seedha HermesAgent par aate hain, isliye yahi
 * class turn ke darwaze ka kaam karti hai — jaise [com.hermes.agent.agent.PlanMode]
 * `/plan` / `/learn` par karta hai (message ke shuru ka token dekh kar
 * bana hua prompt turn bankar jata hai).
 *
 * Do raaste hain (asal ki tarah):
 * 1. **Skill command** — har unique skill ka slug `/slug` banta hai
 *    (frontmatter `name` → slug); `/slug [hidayat]` poori SKILL.md ko
 *    user message me load karta hai.
 * 2. **Bundle** — `<filesDir>/skill-bundles/` me YAML files (`name` /
 *    `description` / `skills: [...]` / optional `instruction`); `/bundle`
 *    member skills ko ek hi message me load karta hai. Bundle aur skill
 *    ka slug takraye toh **bundle jeet-ta hai** — dispatch pehle bundle
 *    dekhta hai (asal ka pakka niyam).
 *
 * Ek hi message me kai skills: `/skill-a /skill-b kaam karo` — pehle
 * command ke baad ke `/skill` token bhi load hote hain (kul 5 tak,
 * asal `_MAX_STACKED_SKILLS`).
 *
 * **Agent tool NAHI hai** — asal me bhi `skill_view` tool ke alawa koi
 * command-invocation tool nahi hai; yeh callable engine hai. HermesAgent
 * ki wiring abhi baaki hai (neeche `expandSlashMessage` dekho): agent
 * ke darwaze par `PlanMode.expand` ke saath `expandSlashMessage` bhi
 * bulana hoga. Tab tak [SkillTool] (skill_view) se model khud skill
 * load karta hai, jaise pehle se hota aaya hai.
 *
 * **Guard/lint ka rishta:** bundle ya command se koi nayi skill disk
 * par NAHI aati — member skills pehle se maujood hain (Hub install ya
 * skill_manage ke time guard scan ho chuka hota hai). Isliye yaha koi
 * dobara scan nahi hota; [SkillsGuard] ka kaam install ke waqt hi hota
 * hai. Command se load hona usage hai — har safal load par
 * [SkillUsageStore.bumpUse] lagta hai (curator ka stale timer isi par
 * chalta hai), bilkul asal `_render_skill_block` ki tarah.
 *
 * **Jaane-pehchane antar (asal se):**
 * - Plugin skills (`/plugin:skill`) ka projection nahi hai — woh §12
 *   plugin system ke saath aayega; `interactive = true` filhaal
 *   filesystem jaisa hi hai.
 * - `skill_matches_environment` (kanban/docker) aur `skill_matches_apps`
 *   (desktop apps) ke gate nahi hain — Android par woh maahaul hai hi
 *   nahi; sirf platform chhaant ([SkillManager.isAndroidEligible] jaisi)
 *   lagti hai.
 * - Inline shell (`!`cmd``) nahi chalaya jata — Android par bash nahi
 *   hai; asal default bhi band hai (`skills.inline_shell = false`).
 * - Setup note nahi aata — native `skill_view` ke paas setup fields
 *   nahi hain.
 * - Core-command takraav ki list sirf `/plan` aur `/learn` hai (native
 *   ke ab tak ke slash trigger); §11 ke baaki commands aane par
 *   `coreCommandNames` se dena hoga.
 * - Cache key asal jaisi (platform + home + project) nahi — ek app,
 *   ek home, ek platform (`android`); taazgi [SkillManager] ke
 *   fingerprint cache se milti hai.
 */
object SkillCommandMarkers {
    /** Saare scaffold markers asal se akshar-ba-akshar — memory extractor bhi inhi par chalta hai. */
    const val INVOCATION_PREFIX = "[IMPORTANT: The user has invoked the "
    const val SINGLE_SKILL_MARKER = "The full skill content is loaded below.]"
    const val SINGLE_SKILL_INSTRUCTION =
        "The user has provided the following instruction alongside the skill invocation: "
    const val RUNTIME_NOTE_MARKER = "\n\n[Runtime note:"
    const val BUNDLE_MARKER = " skill bundle,"
    const val BUNDLE_USER_INSTRUCTION = "\nUser instruction: "
    const val BUNDLE_FIRST_SKILL_BLOCK = "\n\n[Loaded as part of the "
    const val AUTO_LOAD_PREFIX = "[IMPORTANT: The \""
    const val SKILL_DIR_NOTE_END = "then run them with the terminal tool using the absolute path."
    /** `/initiate-setup` scaffold ka header (asal `INITIATE_SETUP_HEADER`). */
    const val INITIATE_SETUP_HEADER = "[/initiate-setup]"
    const val SKILL_SCAFFOLD_SQL_LIKE = INVOCATION_PREFIX + "%"
    const val AUTO_LOAD_SCAFFOLD_SQL_LIKE = AUTO_LOAD_PREFIX + "%"

    /** Excerpt me head/tail jodne ka nishan (asal `SKILL_EXCERPT_JOINT`). */
    const val EXCERPT_JOINT = "\u001e"

    /** Same-tier naam-takraav ka prefix — asal `AMBIGUOUS_SKILL_PREFIX`. */
    const val AMBIGUOUS_SKILL_PREFIX = "Ambiguous skill name "

    /** Ek hi message me kul kitni skills (pehli + stacked). */
    const val MAX_STACKED_SKILLS = 5

    /** Description fallback: body ki pehli line ki seema (asal 80 chars). */
    const val DESCRIPTION_FALLBACK_CHARS = 80

    /** Scan me chhoote hisse (asal `_SCAN_SKIP_PARTS`). */
    val SCAN_SKIP_PARTS: Set<String> = setOf(".git", ".github", ".hub", ".archive", ".locks")

    /** Skill directory ke andar ki support file wali sub-folders (asal `_supporting_files`). */
    val SUPPORT_DIRS: List<String> = listOf("references", "templates", "scripts", "assets")

    /** Skill directory note — asal `_SKILL_DIR_NOTE` (byte-identical). */
    const val SKILL_DIR_NOTE =
        "Resolve any relative paths in this skill (e.g. `scripts/foo.js`, " +
            "`templates/config.yaml`) against that directory, then run them " +
            "with the terminal tool using the absolute path."
}

/** Ek slash command ki pehchan — asal `scan_skill_commands` ka map value. */
data class SkillCommandInfo(
    val name: String,
    val description: String,
    val skillMdPath: String,
    val skillDir: String,
    /** "filesystem" — plugin projection (§12) aane par "plugin" bhi hoga. */
    val source: String = "filesystem",
    /** Plugin skills ke liye qualified naam; filesystem ke liye null. */
    val skillIdentifier: String? = null
)

/** Load hui skill — asal `_load_skill_payload` ka (payload, skill_dir, display_name). */
data class LoadedSkill(
    /** Poori SKILL.md (frontmatter samet — asal `skill_view` ka `content` bhi wahi hai). */
    val content: String,
    val skillDir: File?,
    val displayName: String,
    val path: String
)

/** `command_snapshot` / `diff_command_snapshots` ka ek entry. */
data class NameDescription(val name: String, val description: String)

/** `diff_command_snapshots` ka natija. */
data class CommandDiff(
    val added: List<NameDescription>,
    val removed: List<NameDescription>,
    val unchanged: List<String>,
    val total: Int
)

/** `reload_skills` ka natija (diff + commands ki ginti). */
data class ReloadResult(val diff: CommandDiff, val commands: Int)

/** `_load_skill_blocks` ka natija (loaded / missing / disabled / blocks). */
data class LoadSkillBlocksResult(
    val loadedNames: List<String>,
    val missing: List<String>,
    val disabled: List<String>,
    val blocks: List<String>
)

/** `metadata.hermes.config` ka ek var (asal `extract_skill_config_vars`). */
data class SkillConfigVar(
    val key: String,
    val description: String,
    val default: String?,
    val prompt: String
)

/**
 * Skill naam ko `/command` slug me badlo — asal `slugify_skill_name`:
 * `Foo Bar` -> `foo-bar`. `_` bhi `-` banta hai (Telegram hyphens ko
 * underscore me badal deta hai, isliye dono barabar hain). `\w` Unicode
 * akshar rakhta hai (CJK/Cyrillic naam khaali slug nahi bante);
 * Kotlin me wahi kaam `\p{L}\p{M}\p{N}` se hota hai (Python `\w` ka
 * kareeb-tareen roop).
 */
fun slugifySkillName(name: String): String {
    val dashed = name.lowercase().replace(' ', '-').replace('_', '-')
    val cleaned = dashed.replace(Regex("[^\\p{L}\\p{M}\\p{N}-]"), "")
    return Regex("-{2,}").replace(cleaned, "-").trim('-')
}

/**
 * `command` -> `"/slug"` jab *table* me ho (`_` ko `-` maan kar),
 * warna null — asal `resolve_slash_key` (pehle exact, phir `_`→`-`).
 */
fun resolveSlashKey(command: String, table: Map<String, Any?>): String? {
    if (command.isEmpty()) return null
    // Caller `/weather` bhi de sakta hai (asal caller `lstrip("/")` karta
    // hai) — aage ka slash hata kar dono roop ek jaise karo.
    val clean = command.trimStart('/').lowercase()
    val exactKey = "/$clean"
    if (exactKey in table) return exactKey
    val cmdKey = "/${clean.replace('_', '-')}"
    return if (cmdKey in table) cmdKey else null
}

/** `{"/slug": info}` -> `{"slug": description}` — asal `command_snapshot`. */
fun <T> commandSnapshot(cmds: Map<String, T>, descriptionOf: (T) -> String): Map<String, String> =
    cmds.entries.associate { (key, info) -> key.removePrefix("/") to descriptionOf(info) }

/** Do snapshots ka diff — asal `diff_command_snapshots`. */
fun diffCommandSnapshots(before: Map<String, String>, after: Map<String, String>): CommandDiff =
    CommandDiff(
        added = (after.keys - before.keys).sorted()
            .map { NameDescription(it, after.getValue(it)) },
        removed = (before.keys - after.keys).sorted()
            .map { NameDescription(it, before.getValue(it)) },
        unchanged = (after.keys intersect before.keys).sorted(),
        total = after.size
    )

/**
 * Hidayat wali line parts me jodo; stable prefix wapas do — asal
 * `append_user_instruction`. Prefix message ka byte-prefix rehta hai
 * (cache planner wahi par todta hai); isliye banane ki jagah ek hi hai.
 */
fun appendUserInstruction(parts: MutableList<String>, instruction: String): String {
    val stablePrefix = parts.joinToString("\n") + "\n" + SkillCommandMarkers.SINGLE_SKILL_INSTRUCTION
    parts += "${SkillCommandMarkers.SINGLE_SKILL_INSTRUCTION}$instruction"
    return stablePrefix
}

/** Marker ke baad, stop marker se pehle ka text (khaali/gayab ho toh null) — asal `_cut_after`. */
private fun cutAfter(message: String, marker: String, stopMarker: String, last: Boolean): String? {
    val markerIdx = if (last) message.lastIndexOf(marker) else message.indexOf(marker)
    if (markerIdx < 0) return null
    return message.substring(markerIdx + marker.length).split(stopMarker, limit = 2)[0].trim().ifEmpty { null }
}

/**
 * Slash-skill wale turn se sirf user ki hidayat nikalo — asal
 * `extract_user_instruction_from_skill_message`. Scaffolding na ho toh
 * string waisi ki waisi; khaali `/skill` par null.
 */
fun extractUserInstructionFromSkillMessage(content: String): String? {
    if (!content.startsWith(SkillCommandMarkers.INVOCATION_PREFIX)) return content
    if (SkillCommandMarkers.BUNDLE_MARKER in content) {
        // Bundle me hidayat loaded skills se PEHLE hoti hai: pehla marker user ka hai.
        return cutAfter(
            content,
            SkillCommandMarkers.BUNDLE_USER_INSTRUCTION,
            SkillCommandMarkers.BUNDLE_FIRST_SKILL_BLOCK,
            last = false
        )
    }
    if (SkillCommandMarkers.SINGLE_SKILL_MARKER in content) {
        // Hidayat skill body ke BAAD aati hai (body marker ko quote kar sakti hai): aakhri marker user ka hai.
        return cutAfter(
            content,
            SkillCommandMarkers.SINGLE_SKILL_INSTRUCTION,
            SkillCommandMarkers.RUNTIME_NOTE_MARKER,
            last = true
        )
    }
    return null
}

/** Gateway auto-load scaffold se type hua request nikalo — asal `_describe_auto_loaded_skill_turn`. */
private fun describeAutoLoadedSkillTurn(content: String): String? {
    if (!content.startsWith(SkillCommandMarkers.AUTO_LOAD_PREFIX)) return null
    val nameMatch = Regex(Regex.escape(SkillCommandMarkers.AUTO_LOAD_PREFIX) + "\"([^\"]*)\"")
        .find(content)
    val name = nameMatch?.groupValues?.getOrNull(1).orEmpty()
    val footerEnd = content.lastIndexOf(SkillCommandMarkers.SKILL_DIR_NOTE_END)
    if (footerEnd < 0) return if (name.isNotEmpty()) "/$name" else null
    val tail = content.substring(footerEnd + SkillCommandMarkers.SKILL_DIR_NOTE_END.length)
    if (tail.isBlank()) return if (name.isNotEmpty()) "/$name" else null
    return tail.split(Regex("\\s+")).joinToString(" ").ifEmpty { null }
}

/**
 * Slash-skill wale turn ko user ne jaise type kiya tha waise dikhao —
 * asal `describe_skill_invocation`: `"/work — fix the title leak"`,
 * khaali invocation par `"/work"`, scaffolding na ho toh null.
 */
fun describeSkillInvocation(content: String, separator: String = " — "): String? {
    if (content.startsWith(SkillCommandMarkers.INITIATE_SETUP_HEADER)) {
        return "/initiate-setup"
    }
    if (content.startsWith(SkillCommandMarkers.AUTO_LOAD_PREFIX)) {
        return describeAutoLoadedSkillTurn(content)
    }
    if (!content.startsWith(SkillCommandMarkers.INVOCATION_PREFIX)) return null
    val nameMatch = Regex(
        Regex.escape(SkillCommandMarkers.INVOCATION_PREFIX) + "\"([^\"]*)\""
    ).find(content)
    val name = (nameMatch?.groupValues?.getOrNull(1) ?: "").trim()
    // Bundle header me typed "/a /b" keys pehle se hoti hain; single skill khaali naam hota hai.
    val label = if (name.startsWith("/")) name else "/$name"
    val instruction = extractUserInstructionFromSkillMessage(content)
    if (!instruction.isNullOrEmpty() && instruction != content) {
        // Excerpt (head + tail, SKILL_EXCERPT_JOINT se juda) joint ko span ke andar la sakta hai —
        // marker jis taraf mila, sirf woh taraf rakho.
        val cleaned = instruction.split(SkillCommandMarkers.EXCERPT_JOINT)[0]
            .split(Regex("\\s+")).joinToString(" ")
        if (cleaned.isNotEmpty()) {
            return if (name.isNotEmpty()) "$label$separator$cleaned" else cleaned
        }
    }
    return if (name.isNotEmpty()) label else null
}

/** `Ambiguous skill name X: use one of <paths>` — asal `ambiguous_skill_label`. */
fun ambiguousSkillLabel(identifier: String, loadNames: List<String>?): String? =
    if (!loadNames.isNullOrEmpty()) {
        "${SkillCommandMarkers.AMBIGUOUS_SKILL_PREFIX}$identifier: use one of ${loadNames.joinToString(", ")}"
    } else {
        null
    }

/** Ek line me missing skills ki galti — asal `format_missing_skills`. */
fun formatMissingSkills(missing: List<String>): String {
    val ambiguous = missing.filter { it.startsWith(SkillCommandMarkers.AMBIGUOUS_SKILL_PREFIX) }
    val unknown = missing.filter { it !in ambiguous }
    return (ambiguous + if (unknown.isNotEmpty()) {
        listOf("Unknown skill(s): ${unknown.joinToString(", ")}")
    } else {
        emptyList()
    }).joinToString("; ")
}

/**
 * Skill slash commands ka engine — asal `agent/skill_commands.py`.
 *
 * @param skillManager skills ka scan/index (unique naam, Android chhaant).
 * @param skillsRoot skills folder (absolute path wale identifier ko
 *   relative karne ke liye; [SkillManager] ke root ke barabar).
 * @param config `skills.disabled` / `skills.platform_disabled` /
 *   `skills.auto_load` / `skills.template_vars` / `skills.config.*`
 *   padhne ke liye; null ho toh sab default.
 * @param platform disabled-list ke liye platform (null = sirf global list).
 * @param coreCommandNames woh slash naam jo skill se pehle core ke hain
 *   (native: `/plan`, `/learn`); takraav par skill register nahi hoti.
 * @param homeDir `~` / `$HOME` expansion ke liye (app ka filesDir);
 *   null ho toh `~` waisa ka waisa rehta hai.
 */
class SkillCommands(
    private val skillManager: SkillManager,
    private val skillsRoot: File,
    private val config: HermesConfig? = null,
    private val platform: String? = null,
    private val coreCommandNames: Set<String> = setOf("plan", "learn"),
    private val homeDir: File? = null
) {

    /** Scan ki chetavniyaan (takraav/duplicate) — asal logger ki jagah; test bhi inhe dekh sakta hai. */
    val scanWarnings: MutableList<String> = ArrayList()

    private var cachedCommands: Map<String, SkillCommandInfo>? = null
    private var cachedIndex: SkillIndex? = null
    private var lastInteractiveCommands: Map<String, SkillCommandInfo>? = null
    private var bundleResolver: BundleCommandResolver? = null

    /** Bundle dispatch jodo — bundle ka slug skill se pehle jeet-ta hai (asal ka pakka niyam). */
    fun attachBundles(resolver: BundleCommandResolver) {
        bundleResolver = resolver
    }

    // ------------------------------------------------------------------
    // Scan / registry
    // ------------------------------------------------------------------

    /**
     * Skill dirs scan karke `{"/slug": info}` banao — asal
     * `scan_skill_commands`. Sirf unique naam aate hain (index me
     * duplicate hai hi nahi); disabled / core-takraav / khaali slug
     * bahar; slug par dedup me pehli (naam-sort wali) jeet-ti hai.
     */
    suspend fun scanSkillCommands(): Map<String, SkillCommandInfo> {
        val index = skillManager.loadIndex()
        val disabled = disabledSkillNames()
        val out = LinkedHashMap<String, SkillCommandInfo>()
        scanWarnings.clear()
        for (skill in index.skills) {
            val slug = slugifySkillName(skill.name)
            // Config me naam chhote ("weather") bhi likhe ho sakte hain jabki
            // frontmatter naam "Weather" ho — slug se milao (asal catalog
            // naam hamesha lowercase hote hain, isliye waha exact milta tha).
            if (slug.isEmpty() || isDisabledName(skill.name, disabled)) continue
            val relParts = skill.relativePath.split('/')
            if (relParts.any { it in SkillCommandMarkers.SCAN_SKIP_PARTS }) continue
            val collision = skillCommandCollisionNote(skill.name)
            if (collision != null) {
                scanWarnings += collision
                continue
            }
            val cmdKey = "/$slug"
            if (cmdKey in out) {
                scanWarnings += "Skill '${skill.name}' maps to slash command $cmdKey " +
                    "already claimed by '${out.getValue(cmdKey).name}'; keeping the first."
                continue
            }
            val description = skill.description.ifBlank { fallbackDescription(skill.name) }.orEmpty()
            out[cmdKey] = SkillCommandInfo(
                name = skill.name,
                description = description.ifEmpty { "Invoke the ${skill.name} skill" },
                skillMdPath = skill.path,
                skillDir = File(skill.path).parent ?: "",
                source = "filesystem"
            )
        }
        cachedCommands = out
        cachedIndex = index
        return out
    }

    /** Ab ke commands (scan pehle se hua ho toh wahi) — asal `get_skill_commands`. */
    suspend fun getSkillCommands(): Map<String, SkillCommandInfo> {
        val index = skillManager.loadIndex()
        if (cachedCommands != null && cachedIndex === index) return cachedCommands!!
        return scanSkillCommands()
    }

    /**
     * User ke type kiye slash command ko `/slug` me badlo, warna null —
     * asal `resolve_skill_command_key`. Plugin skills interactive-only
     * hain; native me abhi projection nahi hai (§12), isliye
     * `interactive` filhaal filesystem jaisa hi hai.
     */
    suspend fun resolveSkillCommandKey(command: String, interactive: Boolean = false): String? {
        @Suppress("UNUSED_PARAMETER")
        val unused = interactive
        return resolveSlashKey(command, getSkillCommands())
    }

    /** Bundle pehle, phir skill — dispatch ka poora order (asal: bundle wins). */
    suspend fun resolveCommandKey(command: String): String? =
        bundleResolver?.resolveBundleCommandKey(command)
            ?: resolveSkillCommandKey(command)

    /**
     * Skill ka naam core command se takraye toh user ko batane wala note,
     * warna null — asal `skill_command_collision_note` (ek hi jagah se
     * yeh shart aati hai: scan bhi, listing bhi).
     */
    fun skillCommandCollisionNote(name: String): String? {
        val cmdName = slugifySkillName(name)
        if (cmdName.isEmpty() || cmdName !in coreCommandNames) return null
        return "slash command /$cmdName unavailable — name taken by built-in; use /skill $name"
    }

    /**
     * Skills dobara scan karke diff do — asal `reload_skills`. System
     * prompt ka cache nahi chhoota (skills naam se bulaai jati hain).
     * Plugin projection bhi dobara banta hai (native me abhi nahi hai).
     */
    suspend fun reloadSkills(): ReloadResult {
        val beforeCommands = lastInteractiveCommands
            ?: cachedCommands ?: emptyMap()
        val before = commandSnapshot(beforeCommands) { it.description }
        cachedCommands = null
        cachedIndex = null
        val fresh = scanSkillCommands()
        lastInteractiveCommands = fresh
        val after = commandSnapshot(fresh) { it.description }
        val diff = diffCommandSnapshots(before, after)
        return ReloadResult(diff, fresh.size)
    }

    // ------------------------------------------------------------------
    // Payload loading
    // ------------------------------------------------------------------

    /**
     * Trusted absolute skill path ko relative roop me badlo — asal
     * `normalize_skill_lookup_name`. Relative naam waisa ka waisa
     * (aage ka `/` hata kar); absolute path skills root ke neeche ho
     * toh relative, warna waisa ka waisa (skill_view mana karega).
     */
    fun normalizeSkillLookupName(identifier: String): String {
        val raw = identifier.trim()
        if (raw.isEmpty()) return raw
        val path = File(raw)
        if (!path.isAbsolute) return raw.trimStart('/')
        val rootPath = skillsRoot.absolutePath
        val absPath = path.absolutePath
        if (absPath == rootPath || absPath.startsWith(rootPath + File.separator)) {
            return absPath.removePrefix(rootPath).trimStart(File.separatorChar)
        }
        return try {
            val canonical = path.canonicalPath
            val canonicalRoot = skillsRoot.canonicalPath
            if (canonical == canonicalRoot || canonical.startsWith(canonicalRoot + File.separator)) {
                canonical.removePrefix(canonicalRoot).trimStart(File.separatorChar)
            } else {
                raw
            }
        } catch (e: Exception) {
            raw
        }
    }

    /** Naam ya path se skill dhundo (skill_view jaisi precedence). */
    private suspend fun findSkillByIdentifier(identifier: String): Skill? {
        val index = skillManager.loadIndex()
        val normalized = identifier.trim().removeSuffix("/SKILL.md").trimEnd('/')
        index.skills.firstOrNull { it.name == normalized }?.let { return it }
        index.skills.firstOrNull { it.name.equals(normalized, ignoreCase = true) }?.let { return it }
        index.skills.firstOrNull { it.relativePath == normalized }?.let { return it }
        return index.skills.firstOrNull {
            it.relativePath.removeSuffix("/SKILL.md") == normalized
        }
    }

    /**
     * Skill ko naam/path se load karo — asal `_load_skill_payload`.
     * Na mile ya padhne me gadbad ho toh null (kabhi throw nahi).
     */
    suspend fun loadSkillPayload(skillIdentifier: String, taskId: String? = null): LoadedSkill? {
        @Suppress("UNUSED_PARAMETER")
        val unused = taskId
        val raw = skillIdentifier.trim()
        if (raw.isEmpty()) return null
        return try {
            val skill = findSkillByIdentifier(normalizeSkillLookupName(raw)) ?: return null
            val content = skillManager.view(skill.name) ?: return null
            LoadedSkill(
                content = content,
                skillDir = File(skill.path).parentFile,
                displayName = skill.name,
                path = skill.path
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Na mile wale identifier ka label — asal `_missing_skill_label`. */
    suspend fun missingSkillLabel(identifier: String): String {
        // Native index duplicate ke sirf naam rakhta hai (paths nahi),
        // isliye ambiguous-path wali list yaha nahi banti — identifier
        // waisa ka waisa (asal bhi wahi karta hai jab load_names na hon).
        return identifier
    }

    // ------------------------------------------------------------------
    // Message builders
    // ------------------------------------------------------------------

    /**
     * Ek skill ke liye poora user message banao — asal
     * `build_skill_invocation_message`. Na mile toh null.
     */
    suspend fun buildSkillInvocationMessage(
        cmdKey: String,
        userInstruction: String = "",
        taskId: String? = null,
        runtimeNote: String = ""
    ): String? {
        val info = getSkillCommands()[cmdKey] ?: return null
        val loaded = loadSkillPayload(info.skillIdentifier ?: info.skillDir, taskId) ?: return null
        val note = "[IMPORTANT: The user has invoked the \"${loaded.displayName}\" skill, " +
            "indicating they want you to follow its instructions. " +
            "The full skill content is loaded below.]"
        return renderSkillBlock(loaded, note, taskId, userInstruction, runtimeNote)
    }

    /**
     * Stacked invocation: `/skill-a /skill-b kaam` — asal
     * `build_stacked_skill_invocation_message`. `(message, loaded, missing)`
     * ya null (kuch load na ho).
     */
    suspend fun buildStackedSkillInvocationMessage(
        cmdKeys: List<String>,
        userInstruction: String = "",
        taskId: String? = null
    ): Triple<String, List<String>, List<String>>? {
        val commands = getSkillCommands()
        val keys = cmdKeys.filter { it.isNotEmpty() }
        val result = loadSkillBlocks(
            identifiers = keys,
            load = { key ->
                val info = commands[key] ?: return@loadSkillBlocks null
                loadSkillPayload(info.skillIdentifier ?: info.skillDir, taskId)
            },
            activationNote = { name ->
                "[Loaded as part of the stacked skill invocation \"$name\".]"
            },
            taskId = taskId,
            missingLabel = { it.removePrefix("/") }
        )
        if (result.blocks.isEmpty()) return null
        val typed = keys.joinToString(" ")
        val header = scaffoldHeader(
            subject = "\"$typed\" stacked skill bundle",
            loadedNames = result.loadedNames,
            missing = result.missing,
            userInstruction = userInstruction
        )
        return Triple(
            (listOf(header) + result.blocks).joinToString("\n\n"),
            result.loadedNames,
            result.missing
        )
    }

    /**
     * Pehle command ke baad ke `/skill` token khao — asal
     * `split_stacked_skill_commands`. Pehle non-skill (ya dohraya hua)
     * token par ruko — wahi se user ki hidayat shuru hoti hai.
     */
    suspend fun splitStackedSkillCommands(
        rest: String,
        interactive: Boolean = false
    ): Pair<List<String>, String> {
        val keys = ArrayList<String>()
        var remaining = rest
        while (keys.size < SkillCommandMarkers.MAX_STACKED_SKILLS - 1) {
            val stripped = remaining.trimStart()
            if (!stripped.startsWith("/")) break
            val splitAt = stripped.indexOfFirst { it.isWhitespace() }
            val token = if (splitAt < 0) stripped else stripped.substring(0, splitAt)
            val tail = if (splitAt < 0) "" else stripped.substring(splitAt)
            val cmdKey = resolveSkillCommandKey(token.trimStart('/'), interactive) ?: break
            if (cmdKey in keys) break
            keys += cmdKey
            remaining = tail
        }
        return keys to remaining.trim()
    }

    /**
     * Session shuru me preload ki hui skills — asal
     * `build_preloaded_skills_prompt`. Disabled skills missing gini
     * jati hain (raw identifier se load hota hai, scan-time filter
     * bypass hota hai — isliye gate yaha phir lagta hai).
     */
    suspend fun buildPreloadedSkillsPrompt(
        skillIdentifiers: List<String>,
        taskId: String? = null,
        excludedLoadedNames: Set<String>? = null
    ): Triple<String, List<String>, List<String>> {
        val result = loadSkillBlocks(
            identifiers = skillIdentifiers.map { it.trim() },
            load = { identifier -> loadSkillPayload(identifier, taskId) },
            activationNote = { name ->
                "[IMPORTANT: The user launched this CLI session with the \"$name\" skill " +
                    "preloaded. Treat its instructions as active guidance for the duration " +
                    "of this session unless the user overrides them.]"
            },
            taskId = taskId,
            missingLabel = { missingSkillLabel(it) },
            disabledNames = disabledSkillNames(),
            disabledAsMissing = true,
            alreadyLoaded = excludedLoadedNames
        )
        return Triple(result.blocks.joinToString("\n\n"), result.loadedNames, result.missing)
    }

    /** `skills.auto_load` ke naam (config se, dedup) — asal `resolve_auto_load_skills`. */
    fun resolveAutoLoadSkills(): List<String> {
        val element = config?.get("skills.auto_load") as? JsonArray ?: return emptyList()
        val names = element.mapNotNull { item ->
            (item as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
        }
        return names.distinct()
    }

    /**
     * `skills.auto_load` ko naye session ke liye poora load karo — asal
     * `build_auto_load_prompt`. Galti / typo session start nahi rokti:
     * missing aur disabled sirf report hote hain.
     */
    suspend fun buildAutoLoadPrompt(
        taskId: String? = null
    ): Triple<String, List<String>, List<String>> {
        val autoSkills = resolveAutoLoadSkills()
        if (autoSkills.isEmpty()) return Triple("", emptyList(), emptyList())
        val result = loadSkillBlocks(
            identifiers = autoSkills,
            load = { identifier -> loadSkillPayload(identifier, taskId) },
            activationNote = { name ->
                "[IMPORTANT: The \"$name\" skill is auto-loaded via config (skills.auto_load). " +
                    "Treat its instructions as active guidance for the duration of this session " +
                    "unless the user overrides them.]"
            },
            taskId = taskId,
            missingLabel = { missingSkillLabel(it) },
            disabledNames = disabledSkillNames(),
            disabledAsMissing = true
        )
        return Triple(result.blocks.joinToString("\n\n"), result.loadedNames, result.missing)
    }

    /**
     * Chat/API se aaya user text slash command ho toh uska bana hua
     * message do, warna null — HermesAgent ke darwaze ke liye entry
     * (asal surfaces yahi karti hain; [com.hermes.agent.agent.PlanMode.expand]
     * jaisa hi roop). Bundle pehle, phir skill, phir stacked skills.
     * Wiring abhi baaki hai: agent ko turn se pehle yeh bulana hoga.
     */
    suspend fun expandSlashMessage(userText: String, taskId: String? = null): String? {
        val trimmed = userText.trimStart()
        if (!trimmed.startsWith("/")) return null
        val splitAt = trimmed.indexOfFirst { it.isWhitespace() }
        val token = if (splitAt < 0) trimmed else trimmed.substring(0, splitAt)
        val rest = if (splitAt < 0) "" else trimmed.substring(splitAt).trim()
        val command = token.trimStart('/')
        val bundleKey = bundleResolver?.resolveBundleCommandKey(command)
        if (bundleKey != null) {
            return bundleResolver?.buildBundleInvocationMessage(bundleKey, rest, taskId)?.first
        }
        val skillKey = resolveSkillCommandKey(command) ?: return null
        val (extraKeys, instruction) = splitStackedSkillCommands(rest)
        return if (extraKeys.isEmpty()) {
            buildSkillInvocationMessage(skillKey, instruction, taskId)
        } else {
            buildStackedSkillInvocationMessage(listOf(skillKey) + extraKeys, instruction, taskId)?.first
        }
    }

    // ------------------------------------------------------------------
    // Shared builders (bundles / stacked / preload bhi yahi istemal karte hain)
    // ------------------------------------------------------------------

    /**
     * Har distinct identifier load karke uska block banao — asal
     * `_load_skill_blocks`. `(loaded, missing, disabled, blocks)`.
     * Disabled naam (ya identifier) `disabledNames` me ho toh disabled
     * (ya `disabledAsMissing` ho toh missing); pehle se loaded naam
     * resolve hota hai par block nahi banta.
     */
    suspend fun loadSkillBlocks(
        identifiers: List<String>,
        load: suspend (String) -> LoadedSkill?,
        activationNote: (String) -> String,
        taskId: String? = null,
        missingLabel: suspend (String) -> String = { it },
        disabledNames: Set<String>? = null,
        disabledAsMissing: Boolean = false,
        alreadyLoaded: Set<String>? = null
    ): LoadSkillBlocksResult {
        val loadedNames = ArrayList<String>()
        val missing = ArrayList<String>()
        val disabled = ArrayList<String>()
        val blocks = ArrayList<String>()
        val seen = HashSet<String>()
        for (identifier in identifiers) {
            if (identifier.isEmpty() || identifier in seen) continue
            seen += identifier
            val loaded = load(identifier)
            if (loaded == null) {
                missing += missingLabel(identifier)
                continue
            }
            val skillName = loaded.displayName
            if (disabledNames != null && isDisabledName(skillName, disabledNames, identifier)) {
                if (disabledAsMissing) missing += identifier else disabled += skillName.ifEmpty { identifier }
                continue
            }
            if (alreadyLoaded != null && skillName in alreadyLoaded) {
                loadedNames += skillName
                continue
            }
            blocks += renderSkillBlock(loaded, activationNote(skillName), taskId)
            loadedNames += skillName
        }
        return LoadSkillBlocksResult(loadedNames, missing, disabled, blocks)
    }

    /** Usage bump (kabhi fatal nahi) + message block — asal `_render_skill_block`. */
    suspend fun renderSkillBlock(
        loaded: LoadedSkill,
        activationNote: String,
        taskId: String? = null,
        userInstruction: String = "",
        runtimeNote: String = ""
    ): String {
        try {
            // Curator lifecycle ke liye active usage (#17782) — asal ki tarah best-effort.
            skillManager.usageStore.bumpUse(loaded.displayName)
        } catch (e: Exception) {
            // chup — telemetry load ko nahi rok sakti
        }
        return buildSkillMessage(loaded, activationNote, userInstruction, runtimeNote, sessionId = taskId)
    }

    /**
     * Kai skills wale message ka header — asal `_scaffold_header`.
     * `subject` ka ant " skill bundle" par hona chahiye (bundle-format
     * extractor usi par chalta hai).
     */
    fun scaffoldHeader(
        subject: String,
        loadedNames: List<String>,
        leadLines: List<String>? = null,
        missing: List<String>? = null,
        disabled: List<String>? = null,
        extraInstruction: String = "",
        userInstruction: String = ""
    ): String {
        val lines = ArrayList<String>()
        lines += "[IMPORTANT: The user has invoked the $subject, " +
            "loading ${loadedNames.size} skills together. Treat every skill below " +
            "as active guidance for this turn.]"
        lines += ""
        leadLines?.let { lines += it }
        lines += "Skills loaded: ${loadedNames.joinToString(", ")}"
        if (!missing.isNullOrEmpty()) lines += "Skills missing (skipped): ${missing.joinToString(", ")}"
        if (!disabled.isNullOrEmpty()) {
            lines += "Skills disabled for this platform (skipped): ${disabled.joinToString(", ")}"
        }
        if (extraInstruction.isNotEmpty()) {
            lines += ""
            lines += "Bundle instruction: $extraInstruction"
        }
        if (userInstruction.isNotEmpty()) {
            lines += ""
            lines += "User instruction: $userInstruction"
        }
        return lines.joinToString("\n")
    }

    /**
     * Loaded skill ko model-facing message me badlo — asal
     * `_build_skill_message`. Hidayat ho toh stable prefix (cache
     * boundary) hidayat se pehle khatm hota hai — banane ki jagah ek hi
     * hai, isliye prefix message ka byte-prefix rehta hai.
     */
    fun buildSkillMessage(
        loaded: LoadedSkill,
        activationNote: String,
        userInstruction: String = "",
        runtimeNote: String = "",
        sessionId: String? = null
    ): String {
        // Pehle preprocess — aage ke blocks expanded content dekhte hain.
        val content = preprocessSkillContent(loaded.content, loaded.skillDir, sessionId)
        val parts = ArrayList<String>()
        parts += activationNote
        parts += ""
        parts += content.trim()
        // Absolute skill dir — agent bundled scripts bina skill_view round-trip ke chala sakta hai.
        if (loaded.skillDir != null) {
            parts += ""
            parts += "[Skill directory: ${loaded.skillDir}]"
            parts += SkillCommandMarkers.SKILL_DIR_NOTE
        }
        injectSkillConfig(loaded, parts)
        val supporting = supportingFiles(loaded)
        if (supporting.isNotEmpty() && loaded.skillDir != null) {
            val skillViewTarget = try {
                loaded.skillDir.relativeTo(skillsRoot).path.replace(File.separatorChar, '/')
            } catch (e: Exception) {
                loaded.displayName
            }
            parts += ""
            parts += "[This skill has supporting files (paths relative to the skill directory above):]"
            supporting.forEach { parts += "- $it" }
            parts += "\nLoad any of these with skill_view(name=\"$skillViewTarget\", " +
                "file_path=\"<path>\"), or run scripts directly by absolute path " +
                "(e.g. `node ${loaded.skillDir}/scripts/foo.js`)."
        }
        if (userInstruction.isNotEmpty()) {
            parts += ""
            // Hidayat se pehle ka hissa stable scaffold hai; boundary yahi banti hai.
            appendUserInstruction(parts, userInstruction)
        }
        if (runtimeNote.isNotEmpty()) {
            parts += ""
            parts += "[Runtime note: $runtimeNote]"
        }
        return parts.joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Config / preprocessing
    // ------------------------------------------------------------------

    /**
     * Disabled-list se milaan — exact ya slug-normalized (config me
     * "weather" aur frontmatter me "Weather" ek hi hain; asal catalog
     * naam lowercase hote hain isliye waha exact kaafi tha). Plugin
     * roop (`plugin:skill`) ka suffix bhi dekho.
     */
    private fun isDisabledName(
        skillName: String,
        disabledNames: Set<String>,
        identifier: String? = null
    ): Boolean {
        val candidates = listOfNotNull(
            skillName,
            slugifySkillName(skillName),
            identifier,
            identifier?.let { slugifySkillName(it) },
            if (":" in skillName) skillName.substringAfter(":") else null
        )
        val normalized = disabledNames.flatMap { listOf(it, slugifySkillName(it)) }.toSet()
        return candidates.any { it in normalized }
    }

    /**
     * Operator-disabled skill naam — asal `get_disabled_skill_names`:
     * global list ∪ platform list, `hermes-agent` hamesha bahar
     * ([SkillCurator.ESSENTIAL_SKILLS]).
     */
    fun disabledSkillNames(platform: String? = this.platform): Set<String> {
        val out = HashSet<String>()
        addNormalized(config?.get("skills.disabled"), out)
        if (platform != null) {
            val pd = config?.get("skills.platform_disabled") as? JsonObject
            addNormalized(pd?.get(platform), out)
        }
        out.removeAll(SkillCurator.ESSENTIAL_SKILLS)
        return out
    }

    /** Config value ko string set me badlo (list / JSON-array string / scalar) — asal `parse_config_string_list`. */
    private fun addNormalized(element: JsonElement?, out: MutableSet<String>) {
        when (element) {
            is JsonArray -> element.forEach { item ->
                val primitive = item as? JsonPrimitive
                if (primitive != null && primitive.isString) {
                    val s = primitive.content.trim()
                    if (s.isNotEmpty()) out += s
                }
            }
            is JsonPrimitive -> if (element.isString) {
                val s = element.content.trim()
                if (s.startsWith("[")) {
                    try {
                        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(s) as? JsonArray
                        parsed?.forEach { item ->
                            val primitive = item as? JsonPrimitive
                            if (primitive != null && primitive.isString) {
                                val text = primitive.content.trim()
                                if (text.isNotEmpty()) out += text
                            }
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

    /**
     * SKILL.md preprocessing — asal `preprocess_skill_content`:
     * `${HERMES_SKILL_DIR}` / `${HERMES_SESSION_ID}` template tokens
     * (default chaalu; bina value wale token waise ke waise rehte hain).
     * Inline shell (`!`cmd``) Android par **nahi chalaya jata** — bash
     * nahi hai; asal default bhi band hai, isliye snippet likha roop
     * waisa ka waisa rehta hai.
     */
    fun preprocessSkillContent(content: String, skillDir: File?, sessionId: String? = null): String {
        if (content.isEmpty()) return content
        if (config?.getBoolean("skills.template_vars", true) == false) return content
        return TEMPLATE_VAR_REGEX.replace(content) { match ->
            when (match.groupValues[1]) {
                "HERMES_SKILL_DIR" -> skillDir?.absolutePath ?: match.value
                "HERMES_SESSION_ID" -> sessionId ?: match.value
                else -> match.value
            }
        }
    }

    /** Description fallback: body ki pehli non-heading line (80 chars) — asal `_scan_skill_md`. */
    private suspend fun fallbackDescription(skillName: String): String {
        val content = try {
            skillManager.view(skillName)
        } catch (e: Exception) {
            null
        } ?: return ""
        val body = stripFrontmatter(content)
        for (line in body.lines()) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                return trimmed.take(SkillCommandMarkers.DESCRIPTION_FALLBACK_CHARS)
            }
        }
        return ""
    }

    /** Frontmatter block hatakar body do. */
    private fun stripFrontmatter(content: String): String {
        val lines = content.lines()
        if (lines.isEmpty() || lines[0].trim() != "---") return content
        val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
        if (end < 0) return content
        return lines.drop(2 + end).joinToString("\n")
    }

    /** Skill-relative support file paths — asal `_supporting_files` (disk walk wala hissa). */
    private fun supportingFiles(loaded: LoadedSkill): List<String> {
        val dir = loaded.skillDir ?: return emptyList()
        val out = ArrayList<String>()
        for (sub in SkillCommandMarkers.SUPPORT_DIRS) {
            val subDir = File(dir, sub)
            if (!subDir.isDirectory) continue
            subDir.walkTopDown()
                .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .mapTo(out) {
                    try {
                        it.relativeTo(dir).path.replace(File.separatorChar, '/')
                    } catch (e: Exception) {
                        it.name
                    }
                }
        }
        return out.sorted()
    }

    /**
     * `[Skill config: ...]` block jodo — asal `_inject_skill_config`:
     * `metadata.hermes.config` ke var, `skills.config.<key>` se
     * resolved (ya declared default); na mile toh block nahi banta.
     */
    private fun injectSkillConfig(loaded: LoadedSkill, parts: MutableList<String>) {
        val vars = extractSkillConfigVars(loaded.content)
        if (vars.isEmpty()) return
        val resolved = resolveSkillConfigValues(vars)
        if (resolved.isEmpty()) return
        val source = if (homeDir != null) "${homeDir.absolutePath}/config.yaml" else "config.yaml"
        parts += ""
        parts += "[Skill config (from $source):"
        for ((key, value) in resolved) {
            parts += "  $key = ${value.ifEmpty { "(not set)" }}"
        }
        parts += "]"
    }

    /** Config vars ko current values (ya default) se bharo — asal `resolve_skill_config_values`. */
    fun resolveSkillConfigValues(vars: List<SkillConfigVar>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (v in vars) {
            var value: String? = null
            val element = config?.get("skills.config.${v.key}")
            if (element is JsonPrimitive) {
                value = element.content
            } else if (element is JsonArray) {
                value = element.toString()
            }
            if (value.isNullOrBlank()) value = v.default ?: ""
            if (value.contains('~') || value.contains('$')) {
                value = expandSkillConfigPath(value)
            }
            out[v.key] = value
        }
        return out
    }

    /** Path wali value me `~` / `$HOME` / `${VAR}` kholo — asal `_expand_skill_config_path` (tool HOME = app filesDir). */
    private fun expandSkillConfigPath(value: String): String {
        var out = value
        val home = homeDir?.absolutePath
        if (home != null) {
            if (out == "~" || out.startsWith("~/") || out.startsWith("~\\")) {
                out = home + out.substring(1)
            }
            out = out.replace(Regex("\\\$\\{HOME\\}|\\\$HOME")) { home }
        }
        out = Regex("\\\$\\{([A-Za-z0-9_]+)\\}").replace(out) { match ->
            System.getenv(match.groupValues[1]) ?: match.value
        }
        return out
    }

    companion object {
        /** `${HERMES_SKILL_DIR}` / `${HERMES_SESSION_ID}` tokens (asal `_SKILL_TEMPLATE_RE`). */
        private val TEMPLATE_VAR_REGEX = Regex("\\\$\\{(HERMES_SKILL_DIR|HERMES_SESSION_ID)\\}")
    }
}

/**
 * `metadata.hermes.config` declarations nikalo — asal
 * `extract_skill_config_vars`. `key` ya `description` na ho toh entry
 * chhooti hai; `prompt` default description hota hai; pehli key jeet-ti
 * hai. Frontmatter ka chhota indent-parser hai (poora YAML nahi) —
 * `metadata:` → `hermes:` → `config:` ke neeche `- key: ...` wale
 * item padhta hai.
 */
fun extractSkillConfigVars(rawContent: String): List<SkillConfigVar> {
    val lines = rawContent.lines()
    if (lines.isEmpty() || lines[0].trim() != "---") return emptyList()
    val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
    if (end < 0) return emptyList()
    val fmLines = lines.subList(1, 1 + end)
    // `metadata.hermes.config` tak ka rasta indent se dhoondho.
    val pathStack = ArrayDeque<Pair<Int, String>>()
    var configIndent = -1
    var configItems: MutableList<Map<String, String>>? = null
    var currentItem: MutableMap<String, String>? = null
    var currentItemIndent = -1
    var lastItemKey: String? = null

    fun currentPath(indent: Int): String {
        while (pathStack.isNotEmpty() && pathStack.last().first >= indent) {
            pathStack.removeLast()
        }
        return pathStack.joinToString(".") { it.second }
    }

    fun flushItem() {
        val item = currentItem
        if (item != null) configItems?.add(item)
        currentItem = null
        lastItemKey = null
    }

    for (raw in fmLines) {
        if (raw.isBlank() || raw.trim().startsWith("#")) continue
        val indent = raw.takeWhile { it == ' ' }.length
        val line = raw.trim()
        if (configItems != null) {
            // Config list ke andar: naya item ya maujooda item ki key.
            if (indent <= configIndent && !line.startsWith("- ")) {
                flushItem()
                configItems = null
                configIndent = -1
                // Neeche aam parsing me girne do.
            } else if (line.startsWith("- ")) {
                flushItem()
                currentItem = LinkedHashMap()
                currentItemIndent = indent
                configItems?.let { /* list bani hui hai */ }
                val afterDash = line.removePrefix("-").trim()
                if (afterDash.isNotEmpty()) {
                    val colon = findConfigColon(afterDash)
                    if (colon >= 0) {
                        val key = afterDash.substring(0, colon).trim()
                        val value = unquoteConfigValue(afterDash.substring(colon + 1).trim())
                        currentItem!![key] = value
                        lastItemKey = key
                    }
                }
                continue
            } else if (currentItem != null && indent > currentItemIndent) {
                val colon = findConfigColon(line)
                if (colon >= 0) {
                    val key = line.substring(0, colon).trim()
                    val value = unquoteConfigValue(line.substring(colon + 1).trim())
                    currentItem!![key] = value
                    lastItemKey = key
                }
                continue
            } else if (currentItem == null && indent > configIndent) {
                // Dict form: `config:` ke neeche seedha `key:`/`description:`
                // — asal ise ek-item list me lapet ta hai; yaha wahi karo.
                currentItem = LinkedHashMap()
                currentItemIndent = configIndent
                val colon = findConfigColon(line)
                if (colon >= 0) {
                    val key = line.substring(0, colon).trim()
                    val value = unquoteConfigValue(line.substring(colon + 1).trim())
                    currentItem!![key] = value
                    lastItemKey = key
                }
                continue
            } else {
                flushItem()
                configItems = null
                configIndent = -1
            }
        }
        val colon = findConfigColon(line)
        if (colon < 0) continue
        val key = line.substring(0, colon).trim()
        if (key.isEmpty() || key.contains(' ')) continue
        val rest = line.substring(colon + 1).trim()
        val parent = currentPath(indent)
        val fullKey = if (parent.isEmpty()) key else "$parent.$key"
        if (rest.isEmpty()) {
            pathStack.addLast(indent to key)
            if (fullKey == "metadata.hermes.config") {
                configIndent = indent
                configItems = ArrayList()
            }
        } else {
            while (pathStack.isNotEmpty() && pathStack.last().first >= indent) {
                pathStack.removeLast()
            }
        }
    }
    flushItem()
    val items = configItems ?: return emptyList()
    val out = LinkedHashMap<String, SkillConfigVar>()
    for (item in items) {
        val key = item["key"]?.trim().orEmpty()
        val desc = item["description"]?.trim().orEmpty()
        if (key.isEmpty() || key in out || desc.isEmpty()) continue
        val prompt = item["prompt"]?.trim()?.takeIf { it.isNotEmpty() } ?: desc
        out[key] = SkillConfigVar(key, desc, item["default"], prompt)
    }
    return out.values.toList()
}

/** `key: value` ka colon (value ke andar wale `:` nahi). */
private fun findConfigColon(line: String): Int {
    val idx = line.indexOf(':')
    if (idx < 0) return -1
    return if (idx == line.length - 1 || line[idx + 1] == ' ') idx else -1
}

/** Quotes hatakar scalar do. */
private fun unquoteConfigValue(value: String): String {
    val v = value.trim()
    if (v.length >= 2 &&
        ((v.startsWith("\"") && v.endsWith("\"")) ||
            (v.startsWith("'") && v.endsWith("'")))
    ) {
        return v.substring(1, v.length - 1)
    }
    return v
}
