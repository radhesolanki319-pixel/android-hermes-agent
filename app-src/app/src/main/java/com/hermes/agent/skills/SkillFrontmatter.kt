package com.hermes.agent.skills

/**
 * SKILL.md frontmatter ka chhota YAML-subset parser — FINAL_PLAN Kadam 6.
 *
 * Asal roop: `skills/<samoohe>/<naam>/SKILL.md` ke upar wala `---` block
 * (agentskills.io standard, notes/skills §2). Poora YAML parser lane ki
 * jagah yahi chhota parser kaafi hai — frontmatter me sirf yehi roop
 * milte hain: scalar `key: value`, inline list `key: [a, b]`, block list
 * (`- item`), nested map (`metadata:` → `hermes:` → `tags:`) aur
 * aage badhti hui plain-scalar line (folded description).
 *
 * Rin ki 3,786+ skills ka format jaancha gaya (2026-12-08): kul 3,787
 * SKILL.md files; zyada tar bilkul wahi standard format hai (name /
 * description / version / author / license / platforms /
 * metadata.hermes.tags). Sirf 4 files me alag roop hai (`id` /
 * `category` / `risk` / `source` / `date_added`, bina version/platforms
 * ke) — yeh parser woh bhi padh leta hai, aur `disable-model-invocation`
 * (Rin me 3,786 files par hai) ko bhi parse karta hai. Asal Hermes ke
 * prompt_builder me is flag par koi chhaant NAHI milti — isiliye yeh
 * INDEX se bahar nahi karti (warna Rin ki lagbhag saari skills bahar
 * ho jati); sirf prompt catalog (`SkillManager.buildSkillsBlock()`)
 * Rin ke `SkillStore.catalog()` wale niyam se inhe chhaant-ta hai —
 * `skill_view` naam se phir bhi load karta hai.
 *
 * Galat/khaali frontmatter par crash nahi — khaali natija milta hai.
 */
data class SkillFrontmatter(
    val name: String?,
    val id: String?,
    val description: String?,
    val version: String?,
    val author: String?,
    val category: String?,
    val platforms: List<String>,
    val tags: List<String>,
    val relatedSkills: List<String>,
    val prerequisiteCommands: List<String>,
    val disableModelInvocation: Boolean,
    val risk: String?,
    val source: String?
)

object SkillFrontmatterParser {

    /** File ka frontmatter block nikalo; na ho toh khaali map. */
    fun parse(text: String): SkillFrontmatter {
        val lines = text.lineSequence().toList()
        if (lines.isEmpty() || lines[0].trim() != "---") {
            return empty()
        }
        val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
        if (end < 0) return empty()
        val fmLines = lines.subList(1, 1 + end)
        val flat = parseLines(fmLines)
        return SkillFrontmatter(
            name = flat["name"] as? String,
            id = flat["id"] as? String,
            description = flat["description"] as? String,
            version = flat["version"] as? String,
            author = flat["author"] as? String,
            category = (flat["category"] as? String)
                ?: (flat["metadata.hermes.category"] as? String),
            platforms = flat.list("platforms"),
            tags = flat.list("metadata.hermes.tags"),
            relatedSkills = flat.list("metadata.hermes.related_skills"),
            prerequisiteCommands = flat.list("prerequisites.commands"),
            disableModelInvocation = (flat["disable-model-invocation"] as? String)
                ?.equals("true", ignoreCase = true) == true,
            risk = flat["risk"] as? String,
            source = flat["source"] as? String
        )
    }

    private fun empty() = SkillFrontmatter(
        name = null, id = null, description = null, version = null,
        author = null, category = null, platforms = emptyList(),
        tags = emptyList(), relatedSkills = emptyList(),
        prerequisiteCommands = emptyList(), disableModelInvocation = false,
        risk = null, source = null
    )

    private fun Map<String, Any>.list(key: String): List<String> =
        (this[key] as? List<*>)?.filterIsInstance<String>() ?: emptyList()

    /**
     * Frontmatter lines ko dotted-key map me badlo. Value String ya
     * List<String> hoti hai. Nested map (`metadata:` → `hermes:`) ka
     * rasta dotted key banta hai (`metadata.hermes.tags`).
     */
    private fun parseLines(lines: List<String>): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        // Har indent level par chalu key ka rasta (stack).
        val pathStack = ArrayDeque<Pair<Int, String>>()
        // Aakhri scalar key — folded continuation line usi me judti hai.
        var lastScalarKey: String? = null
        // Aakhri list key — `- item` lines usi me judti hain.
        var lastListKey: String? = null

        fun currentPath(indent: Int): String {
            while (pathStack.isNotEmpty() && pathStack.last().first >= indent) {
                pathStack.removeLast()
            }
            return pathStack.joinToString(".") { it.second }
        }

        for (raw in lines) {
            if (raw.isBlank()) continue
            val indent = raw.takeWhile { it == ' ' }.length
            val line = raw.trim()
            if (line.startsWith("#")) continue
            if (line == "---") break

            // Block list item: `- item` ya `- "item"`.
            if (line.startsWith("- ") || line == "-") {
                val item = unquote(line.removePrefix("-").trim())
                val key = lastListKey ?: continue
                val existing = out[key]
                if (existing is List<*>) {
                    @Suppress("UNCHECKED_CAST")
                    (existing as MutableList<String>).add(item)
                } else {
                    out[key] = mutableListOf(item)
                }
                continue
            }

            // `key: value` ya `key:` (block start).
            val colon = findKeyColon(line)
            if (colon >= 0) {
                val key = line.substring(0, colon).trim()
                if (key.isEmpty() || key.contains(' ')) {
                    // `key:` nahi hai — folded continuation samjho.
                    appendContinuation(out, lastScalarKey, line)
                    continue
                }
                val parent = currentPath(indent)
                val fullKey = if (parent.isEmpty()) key else "$parent.$key"
                val rest = line.substring(colon + 1).trim()
                if (rest.isEmpty()) {
                    // Block start — aage nested lines ya `- item` aayenge.
                    pathStack.addLast(indent to key)
                    lastScalarKey = null
                    lastListKey = fullKey
                    // List ho sakta hai; pehla `- item` aane par banegi.
                } else if (rest.startsWith("[")) {
                    out[fullKey] = parseInlineList(rest)
                    lastScalarKey = null
                    lastListKey = fullKey
                } else {
                    out[fullKey] = unquote(rest)
                    lastScalarKey = fullKey
                    lastListKey = null
                    // Scalar ke baad stack se is level ki purani key hatao.
                    while (pathStack.isNotEmpty() && pathStack.last().first >= indent) {
                        pathStack.removeLast()
                    }
                }
            } else {
                // Bina colon wali line — pichle scalar ki folded continuation.
                appendContinuation(out, lastScalarKey, line)
            }
        }
        return out
    }

    /** Pehla `:` jo key khatm karta hai — value ke andar ke `:` nahi. */
    private fun findKeyColon(line: String): Int {
        val idx = line.indexOf(':')
        if (idx < 0) return -1
        // `key:` ya `key: value` — colon ke baad space ya line khatm.
        return if (idx == line.length - 1 || line[idx + 1] == ' ') idx else -1
    }

    private fun appendContinuation(
        out: MutableMap<String, Any>,
        key: String?,
        line: String
    ) {
        if (key == null) return
        val prev = out[key] as? String ?: return
        out[key] = "$prev $line"
    }

    private fun parseInlineList(rest: String): List<String> {
        val inner = rest.removePrefix("[").substringBeforeLast("]").trim()
        if (inner.isEmpty()) return emptyList()
        return inner.split(",").map { unquote(it.trim()) }.filter { it.isNotEmpty() }
    }

    private fun unquote(value: String): String {
        val v = value.trim()
        if (v.length >= 2 &&
            ((v.startsWith("\"") && v.endsWith("\"")) ||
                (v.startsWith("'") && v.endsWith("'")))
        ) {
            return v.substring(1, v.length - 1)
        }
        return v
    }
}
