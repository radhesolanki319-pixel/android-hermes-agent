package com.hermes.agent.skills

import java.io.File

/**
 * Skill Linter — PARITY_LIST §7 (skills guard / linter ka linter hissa).
 *
 * Asal roop: `tools/skill_linter.py` ka hu-ba-hu Android roop —
 * SKILL.md files ke liye structural + convention linter.
 *
 * Sakht validator (skill_manage ki frontmatter jaanch) non-negotiables
 * ko rokta hai; yeh uska salah-kari (advisory) saathi hai jo
 * CONTRIBUTING.md ke "Skill authoring standards" ko encode karta hai —
 * woh baatein jo warna human reviewer pakadta. Findings akele kabhi
 * block nahi karti — [lintContent] [LintFinding] rows lautata hai aur
 * faisla bulane wale ka hai. Frontmatter parsing ke liye
 * [SkillFrontmatterParser] istemal hota hai taaki BOM handling aur
 * prompt description budget ek hi jagah rahe (asal me bhi
 * `agent.skill_utils.parse_frontmatter` wahi kaam karta tha).
 *
 * Python se chhota antar: lambaiyaan UTF-16 units me gini jati hain
 * (Python code points ginta tha).
 */
data class LintFinding(
    /** "error" | "warning" — salah-kari metadata, bulane wale ke liye. */
    val severity: String,
    val rule: String,
    val message: String
)

object SkillLinter {

    const val ERROR = "error"
    const val WARNING = "warning"

    /** Asal `agent/skill_utils.SKILL_PROMPT_DESC_LIMIT`. */
    const val SKILL_PROMPT_DESC_LIMIT = 60

    // Shell utilities jo pehle se native tools me lipte hain; unka naam
    // gadya me lene se model kachche shell call ki taraf jata hai.
    // banned token -> uski jagah naam lene wala native tool.
    private val SHELL_UTIL_TO_TOOL: Map<String, String> = linkedMapOf(
        "grep" to "search_files",
        "rg" to "search_files",
        "cat" to "read_file",
        "head" to "read_file",
        "tail" to "read_file",
        "sed" to "patch",
        "awk" to "patch",
        "find" to "search_files (target='files')",
        "ls" to "search_files (target='files')"
    )

    private val MARKETING_WORDS: List<String> = listOf(
        "powerful", "comprehensive", "seamless", "advanced", "cutting-edge",
        "state-of-the-art", "revolutionary", "robust"
    )

    // POSIX-only primitives jinhe bundled script use kare toh
    // `platforms:` chahiye. Yeh scripts/ me dekhe jate hain, gadya me
    // nahi.
    private val POSIX_PRIMITIVES: List<String> = listOf(
        "fcntl", "termios", "os.setsid", "signal.SIGKILL", "osascript",
        "/proc/", "apt-get", "systemctl"
    )

    // Scaffolding files jo skill ko bhejni nahi chahiye (shor hai,
    // skill content nahi).
    private val FORBIDDEN_FILES: List<String> = listOf(
        "README.md", "CHANGELOG.md", "install.sh", ".env", ".env.example", ".gitignore"
    )

    // Load-bearing section ki maujoodgi jaanchi jati hai, exact kram
    // nahi — isiliye linter change-detector nahi hai.
    private val EXPECTED_SECTIONS: List<String> = listOf("When to Use", "When to use")

    // incident-log-shape: kam se kam itne PR/issue refs AUR itni
    // density (gadya ke har 1k aksharon par).
    private const val INCIDENT_REF_MIN = 4
    private const val INCIDENT_REF_PER_KCHAR = 0.5

    // references-sprawl: isse zyada reference files wali skill
    // per-session notes jama kar rahi hai. Calibration: jaanboojh kar
    // curate ki gayi badi workflow skill ~50 topical files ke paas
    // rehti hai; jis aakar ko yeh pakadta hai woh 443 one-per-session
    // files thi.
    private const val MAX_REFERENCE_FILES = 60

    // oversized-body: SKILL.md skill_view se poora load hota hai aur
    // phir session ki har baad wali call ke context me rehta hai,
    // isiliye body ka aakar har turn par chukana padta hai, ek baar
    // nahi. Authoring standard ~200 lines hai; yeh budget uska ~3x hai
    // (bundled skills ka ausat ~20k akshar). skill_manage ki hard cap
    // (100k) safety stop hai, lakshya nahi.
    private const val BODY_SOFT_BUDGET_CHARS = 24_000

    private fun err(rule: String, message: String) = LintFinding(ERROR, rule, message)

    private fun warn(rule: String, message: String) = LintFinding(WARNING, rule, message)

    /** Python list repr: ['a', 'b'] — asal messages me yahi aata tha. */
    private fun pyList(items: List<String>): String =
        items.joinToString(", ", "[", "]") { "'$it'" }

    /** Python ke f"{n:,}" jaisi comma ginati. */
    private fun comma(n: Int): String {
        val neg = n < 0
        val digits = kotlin.math.abs(n).toString()
        val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
        return if (neg) "-$grouped" else grouped
    }

    // -----------------------------------------------------------------
    // Frontmatter split (asal `agent.skill_utils.parse_frontmatter`)
    // -----------------------------------------------------------------

    private val FRONTMATTER_END_RE = Regex("\n---\\s*\n")

    /**
     * Content ko (frontmatter yaml text, body) me baanto. Asal niyam:
     * aage ka UTF-8 BOM pehle hataya jata hai (warna `---` fence
     * jaanch fail hoti); fence na mile toh frontmatter null aur poora
     * content hi body hai.
     */
    private fun splitFrontmatter(content: String): Pair<String?, String> {
        val text = content.removePrefix("\uFEFF")
        if (!text.startsWith("---")) return null to text
        val rest = text.substring(3)
        val end = FRONTMATTER_END_RE.find(rest) ?: return null to text
        val yaml = rest.substring(0, end.range.first)
        val body = rest.substring(end.range.last + 1)
        return yaml to body
    }

    /**
     * Frontmatter yaml ke saare dotted key raaste (`metadata`,
     * `metadata.hermes`, `metadata.hermes.tags`, ...) — maujoodgi
     * jaanchon ke liye, asal ke parsed dict ke `"key" in frontmatter`
     * sawalo ka roop.
     */
    private fun frontmatterKeyPaths(yaml: String): Set<String> {
        val paths = HashSet<String>()
        val stack = ArrayDeque<Pair<Int, String>>()
        for (raw in yaml.split('\n')) {
            if (raw.isBlank()) continue
            val indent = raw.takeWhile { it == ' ' }.length
            val line = raw.trim()
            if (line.startsWith("#") || line.startsWith("- ")) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim()
            if (key.isEmpty() || key.contains(' ')) continue
            while (stack.isNotEmpty() && stack.last().first >= indent) {
                stack.removeLast()
            }
            val parent = stack.joinToString(".") { it.second }
            val full = if (parent.isEmpty()) key else "$parent.$key"
            paths.add(full)
            val rest = line.substring(colon + 1).trim()
            if (rest.isEmpty()) stack.addLast(indent to key)
        }
        return paths
    }

    // -----------------------------------------------------------------
    // Jaaanchein
    // -----------------------------------------------------------------

    private fun checkFrontmatter(
        content: String,
        yaml: String?,
        skillDir: File?
    ): List<LintFinding> {
        val out = ArrayList<LintFinding>()
        val fm = SkillFrontmatterParser.parse(content)
        val keyPaths = if (yaml != null) frontmatterKeyPaths(yaml) else emptySet()

        val name = (fm.name ?: "").trim()
        if (name.isNotEmpty() && !Regex("[a-z0-9][a-z0-9_-]*").matches(name)) {
            out.add(
                err(
                    "name-format",
                    "name '$name' must be lowercase letters, digits, hyphens, " +
                        "and underscores only."
                )
            )
        }
        if (skillDir != null && name.isNotEmpty() && name != skillDir.name) {
            out.add(
                err(
                    "name-dir-mismatch",
                    "frontmatter name '$name' does not match directory " +
                        "'${skillDir.name}'; they must be identical."
                )
            )
        }
        // Kachcha authored moolya naapo: prompt ke liye kata hua
        // description kabhi seema se upar ho hi nahi sakta.
        val desc = (fm.description ?: "").trim().trim('\'', '"')
        if (desc.length > SKILL_PROMPT_DESC_LIMIT) {
            out.add(
                warn(
                    "description-length",
                    "description is ${desc.length} chars; the skill index truncates past " +
                        "$SKILL_PROMPT_DESC_LIMIT chars + '...', losing routing " +
                        "signal. Keep it to one sentence."
                )
            )
        }
        val hits = MARKETING_WORDS.filter {
            Regex("\\b" + Regex.escape(it) + "\\b").containsMatchIn(desc.lowercase())
        }
        if (hits.isNotEmpty()) {
            out.add(
                warn(
                    "description-marketing",
                    "description contains marketing words ${pyList(hits)}; state the " +
                        "capability, not adjectives."
                )
            )
        }
        for (key in listOf("version", "author", "license")) {
            if (key !in keyPaths) {
                out.add(
                    warn(
                        "missing-metadata",
                        "frontmatter is missing '$key'; every peer skill has it."
                    )
                )
            }
        }
        val hermesPresent = keyPaths.any {
            it == "metadata.hermes" || it.startsWith("metadata.hermes.")
        }
        if (!hermesPresent) {
            out.add(
                warn(
                    "missing-metadata",
                    "frontmatter is missing metadata.hermes.{tags, related_skills}."
                )
            )
        } else if ("metadata.hermes.tags" !in keyPaths) {
            out.add(warn("missing-metadata", "metadata.hermes.tags is missing."))
        }
        val author = fm.author ?: ""
        if (author.isNotEmpty() &&
            author.trim().lowercase() in setOf("hermes", "agent", "hermes agent") &&
            author != "Hermes Agent"
        ) {
            out.add(
                warn(
                    "author-caps",
                    "author '$author' should be 'Hermes Agent' (proper caps) " +
                        "or a real contributor name."
                )
            )
        }
        val platforms = fm.platforms
        if (platforms.isNotEmpty()) {
            val valid = setOf("linux", "macos", "windows", "darwin")
            val bad = platforms.filter { it.lowercase() !in valid }
            if (bad.isNotEmpty()) {
                out.add(
                    warn(
                        "platforms-value",
                        "platforms contains unrecognized value(s) ${pyList(bad)}; " +
                            "expected a subset of ${pyList(valid.sorted())}."
                    )
                )
            }
        }
        return out
    }

    /** Fenced code blocks hatao taaki gadya-only jaaanchein examples
     *  par fire na hon. */
    private fun stripCodeBlocks(body: String): String =
        Regex("```.*?```", RegexOption.DOT_MATCHES_ALL).replace(body, "")

    private fun checkBody(body: String, skillDir: File?): List<LintFinding> {
        val out = ArrayList<LintFinding>()
        if (body.length > BODY_SOFT_BUDGET_CHARS) {
            out.add(
                warn(
                    "oversized-body",
                    "SKILL.md body is ${comma(body.length)} chars " +
                        "(~${comma(body.length / 4)} tokens); skill_view loads " +
                        "all of it and it stays in context for every later call of the " +
                        "session. Keep the " +
                        "always-on rules here (~200 lines) and move topic depth into " +
                        "references/<topic>.md, " +
                        "linked from the body."
                )
            )
        }
        // Sirf gadya me backtick-lipte zikr (fenced code me nahi): khaale
        // shabd bahut shor karte hain.
        val prose = stripCodeBlocks(body)
        for ((util, tool) in SHELL_UTIL_TO_TOOL) {
            if (prose.contains("`$util`")) {
                out.add(
                    warn(
                        "shell-utility-reference",
                        "prose references `$util`; name the native tool `$tool` instead."
                    )
                )
            }
        }
        val hasSection = EXPECTED_SECTIONS.any {
            Regex("^#+\\s+" + Regex.escape(it), RegexOption.MULTILINE).containsMatchIn(body)
        }
        if (!hasSection) {
            out.add(
                warn(
                    "missing-section",
                    "no '## When to Use' section found; skills need explicit " +
                        "trigger conditions near the top."
                )
            )
        }
        // Incident-log aakar: PR/issue numbers se ghani body niyam
        // bayan karne ki jagah itihaas suna rahi hai. Threshold har 1k
        // aksharon par hai taaki ek citation wali lambi body theek
        // rahe.
        val refs = Regex("(?<![\\w/])#\\d{3,6}\\b|\\b(?:PR|issue)\\s*#?\\d{3,6}\\b")
            .findAll(prose).count()
        if (refs >= INCIDENT_REF_MIN &&
            refs.toDouble() / maxOf(prose.length, 1) * 1000 >= INCIDENT_REF_PER_KCHAR
        ) {
            out.add(
                warn(
                    "incident-log-shape",
                    "$refs PR/issue references in prose; write the generalizable " +
                        "rule + why and drop the incident numbers — the rule must " +
                        "stand without the story."
                )
            )
        }
        if (skillDir == null) return out
        // Latke hue links. Sirf references/, templates/, assets/ hi
        // pakke taur par skill ke apne hain; `scripts/` bahar hai
        // kyunki dev skills vaidh roop se repo-root scripts ka
        // hawala deti hain.
        val seen = HashSet<String>()
        for (match in Regex("(references|templates|assets)/[\\w./-]+").findAll(body)) {
            val rel = match.value
            // Dohrana, placeholders, globs chhodo.
            if (rel in seen || "*" in rel || rel.endsWith("/")) continue
            seen.add(rel)
            if (!File(skillDir, rel).exists()) {
                out.add(
                    warn(
                        "dangling-reference",
                        "body references '$rel' but that file " +
                            "does not exist in the skill directory."
                    )
                )
            }
        }
        return out
    }

    /** Case-sensitive suffix (asal linter yaha `.lower()` NAHI karta). */
    private fun rawSuffix(name: String): String {
        val idx = name.lastIndexOf('.')
        return if (idx <= 0) "" else name.substring(idx)
    }

    private fun listFilesRecursive(root: File): List<File> {
        val out = ArrayList<File>()
        fun rec(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children.sortedBy { it.name }) {
                if (child.isDirectory) rec(child) else if (child.isFile) out.add(child)
            }
        }
        if (root.isDirectory) rec(root)
        return out
    }

    private fun checkFiles(fm: SkillFrontmatter, skillDir: File): List<LintFinding> {
        val out = ArrayList<LintFinding>()
        // Bundled scripts POSIX-only primitives use karein toh
        // `platforms:` ghoshna chahiye.
        val scriptsDir = File(skillDir, "scripts")
        val offenders = LinkedHashMap<String, List<String>>()
        if (fm.platforms.isEmpty() && scriptsDir.isDirectory) {
            for (script in listFilesRecursive(scriptsDir)) {
                if (rawSuffix(script.name) !in setOf(".py", ".sh", ".bash")) continue
                val text = try {
                    String(script.readBytes(), Charsets.UTF_8)
                } catch (e: Exception) {
                    continue
                }
                val hit = POSIX_PRIMITIVES.filter { it in text }
                if (hit.isNotEmpty()) offenders[script.name] = hit
            }
        }
        if (offenders.isNotEmpty()) {
            val detail = offenders.entries.joinToString("; ") { (k, v) -> "$k: ${pyList(v)}" }
            out.add(
                warn(
                    "platforms-gating",
                    "scripts use POSIX-only primitives ($detail) but no 'platforms:' " +
                        "frontmatter is " +
                        "declared. Fix cross-platform or gate with platforms: " +
                        "[linux, macos]."
                )
            )
        }
        for (fname in FORBIDDEN_FILES) {
            if (File(skillDir, fname).exists()) {
                out.add(
                    warn(
                        "forbidden-file",
                        "skill ships '$fname'; skills should not include " +
                            "scaffolding/config files."
                    )
                )
            }
        }
        val refsDir = File(skillDir, "references")
        if (refsDir.isDirectory) {
            val nRefs = listFilesRecursive(refsDir).count { p ->
                p.name.endsWith(".md") &&
                    p.absolutePath.split(File.separator).none { it.startsWith("_") }
            }
            if (nRefs > MAX_REFERENCE_FILES) {
                out.add(
                    warn(
                        "references-sprawl",
                        "$nRefs files under references/; that is a per-session log, " +
                            "not topical depth. " +
                            "Merge same-topic files into one rule set and drop " +
                            "incident narration."
                    )
                )
            }
        }
        return out
    }

    // -----------------------------------------------------------------
    // Public API (asal lint_content / lint_skill)
    // -----------------------------------------------------------------

    /**
     * Kachche SKILL.md *content* ko lint karo.
     *
     * *skillDir* on-disk jaaanchein chaalu karta hai (name/dir match,
     * latke links, POSIX gating, forbidden files); uske bina sirf
     * content jaaanchein chalti hain — create path ko file ke astitva
     * se pehle yahi chahiye.
     */
    fun lintContent(content: String, skillDir: File? = null): List<LintFinding> {
        val (yaml, body) = splitFrontmatter(content)
        val fm = SkillFrontmatterParser.parse(content)
        val findings = ArrayList<LintFinding>()
        findings.addAll(checkFrontmatter(content, yaml, skillDir))
        findings.addAll(checkBody(body, skillDir))
        if (skillDir != null) {
            findings.addAll(checkFiles(fm, skillDir))
        }
        return findings
    }

    /** Disk par rakhi SKILL.md file ko lint karo, saari on-disk
     *  jaaancho ke saath. */
    fun lintSkill(skillMdPath: File): List<LintFinding> {
        val content = String(skillMdPath.readBytes(), Charsets.UTF_8)
            .removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        return lintContent(content, skillMdPath.parentFile)
    }
}
