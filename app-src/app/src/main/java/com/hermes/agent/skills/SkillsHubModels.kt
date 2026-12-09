package com.hermes.agent.skills

import java.io.File
import java.net.URI
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Skills Hub ke data model, path jaanch aur SKILL.md sahayak —
 * asal `tools/skills_hub_models.py` ka Kotlin roop.
 *
 * Yeh leaf module hai: koi bhi source adapter isse istemal kar
 * sakta hai bina chakra (cycle) ke. Hub ki haalat (cache/HTTP/lock)
 * [SkillsHubState] me hai; adapters waha se call-time par dekhte
 * hain (asal `hub()` wala tareeka).
 *
 * Asal se farq jo jaan-bujh kar hai:
 * - Bundle files `ByteArray` me rehti hain (asal str|bytes); text
 *   chahiye toh [SkillBundle.textFile] UTF-8 decode karta hai.
 * - Frontmatter ke liye poora YAML parser nahi hai — chhota
 *   indentation-wala subset parser hai jo hub ko chahiye hue
 *   hisse (name/description/tags/`metadata.hermes.*`) nikaalta
 *   hai; kharaab frontmatter par khaali map (asal bhi wahi).
 */

data class SkillMeta(
    val name: String,
    val description: String,
    /** "official" | "github" | "clawhub" | "lobehub" | "skills.sh" | "well-known" | "url" | "browse-sh" | "hermes-index" */
    val source: String,
    val identifier: String,
    /** "builtin" | "trusted" | "community" */
    val trustLevel: String,
    val repo: String? = null,
    val path: String? = null,
    val tags: List<String> = emptyList(),
    val extra: JsonObject = buildJsonObject { }
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", JsonPrimitive(name))
        put("description", JsonPrimitive(description))
        put("source", JsonPrimitive(source))
        put("identifier", JsonPrimitive(identifier))
        put("trust_level", JsonPrimitive(trustLevel))
        repo?.let { put("repo", JsonPrimitive(it)) }
        path?.let { put("path", JsonPrimitive(it)) }
        put("tags", JsonArray(tags.map { JsonPrimitive(it) }))
        put("extra", extra)
    }

    companion object {
        fun fromJson(o: JsonObject): SkillMeta = SkillMeta(
            name = o.str("name"),
            description = o.str("description"),
            source = o.str("source"),
            identifier = o.str("identifier"),
            trustLevel = o.str("trust_level").ifEmpty { "community" },
            repo = o["repo"]?.jsonPrimitive?.contentOrNull,
            path = o["path"]?.jsonPrimitive?.contentOrNull,
            tags = (o["tags"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
            extra = (o["extra"] as? JsonObject) ?: buildJsonObject { }
        )
    }
}

/** Download hua skill — quarantine/scan/install ke liye taiyaar. */
data class SkillBundle(
    var name: String,
    val files: Map<String, ByteArray>,
    var source: String,
    var identifier: String,
    val trustLevel: String,
    val metadata: JsonObject = buildJsonObject { }
) {
    /** Ek file ka UTF-8 text roop (bad bytes U+FFFD ban jate hain); file na ho toh null. */
    fun textFile(relPath: String): String? =
        files[relPath]?.let { String(it, Charsets.UTF_8) }
}

/** JsonObject se surakshit string nikaalna (asal dict.get ka roop). */
internal fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.contentOrNull ?: ""

internal fun JsonObject.strOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

/** extra/metadata se string value (number bhi string ban jata hai — asal `str(...)` jaisa). */
internal fun JsonObject.extraStr(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

object HubTrust {
    val RANK: Map<String, Int> = mapOf("builtin" to 2, "trusted" to 1, "community" to 0)

    /**
     * Identifier se dedupe — zyada trust wali copy jeet-ti hai,
     * barabari par pehli. Identifier har skill ke liye anokha hai;
     * naam nahi (do taps ek-naam wali skills chhaap sakte hain).
     */
    fun dedupeByTrust(results: Iterable<SkillMeta>): List<SkillMeta> {
        val seen = LinkedHashMap<String, SkillMeta>()
        for (r in results) {
            val kept = seen[r.identifier]
            if (kept == null ||
                (RANK[r.trustLevel] ?: 0) > (RANK[kept.trustLevel] ?: 0)
            ) {
                seen[r.identifier] = r
            }
        }
        return seen.values.toList()
    }
}

/** Case-insensitive substring match — jode hue fields par (list space se juda; khaali query sabse match). */
fun hubMatchesQuery(queryLower: String, vararg fields: Any?): Boolean {
    val parts = fields.map { f ->
        when (f) {
            is List<*> -> f.joinToString(" ") { it.toString() }
            null -> "None"
            else -> f.toString()
        }
    }
    return queryLower in parts.joinToString(" ").lowercase()
}

/** Kram se substring khoj — hit ko meta me badlo jab tak limit na bhar jaye. */
fun <T> hubFirstMatching(
    queryLower: String,
    items: Iterable<T>,
    fieldsOf: (T) -> List<Any?>,
    toMeta: (T) -> SkillMeta?,
    limit: Int
): List<SkillMeta> {
    val results = ArrayList<SkillMeta>()
    for (item in items) {
        if (hubMatchesQuery(queryLower, *fieldsOf(item).toTypedArray())) {
            val meta = toMeta(item)
            if (meta != null) results.add(meta)
        }
        if (results.size >= limit) break
    }
    return results
}

/**
 * Har skill registry adapter ka aadhar. [sourceId] anokha id hai
 * (jaise 'github', 'clawhub'); [defaultTrustLevel] woh trust hai
 * jo har identifier ko milta hai jab tak [trustLevelFor] alag na kahe.
 *
 * Saare tareeqe suspend hain — network ka kaam IO dispatcher par
 * hota hai (asal Python blocking tha; natija wahi hai).
 */
abstract class SkillSource {
    abstract val sourceId: String
    open val defaultTrustLevel: String = "community"

    /** Ek catalog page/shard ki lagatar fail koshishon ki seema — iske baad walk aadha rukta hai. */
    companion object {
        const val CATALOG_PAGE_RETRIES = 5
    }

    abstract suspend fun search(query: String, limit: Int = 10): List<SkillMeta>
    abstract suspend fun fetch(identifier: String): SkillBundle?
    abstract suspend fun inspect(identifier: String): SkillMeta?

    open fun trustLevelFor(identifier: String): String = defaultTrustLevel

    /**
     * Upstream revision jis par skill abhi milega; "" jab registry
     * ke paas sasta revision probe nahi (update jaanch tab poora
     * fetch wala rasta leti hai).
     */
    open fun currentRevision(identifier: String): String = ""
}

// ---------------------------------------------------------------------------
// SKILL.md frontmatter (chhota YAML subset)
// ---------------------------------------------------------------------------

/**
 * SKILL.md ke frontmatter ka kaccha naksha (asal `_parse_frontmatter`).
 * Nested blocks dotted key se milte hain — jaise
 * `metadata.hermes.tags`, `metadata.hermes.upstream.repo`.
 * Values: String, List<String>, ya nested map ke liye kuch nahi
 * (sirf dotted bacche milte hain). Na mile/kharaab ho toh khaali.
 */
fun hubParseFrontmatter(content: String): Map<String, Any> {
    val text = content.removePrefix("\uFEFF")
    if (!text.startsWith("---")) return emptyMap()
    val rest = text.substring(3)
    val endMatch = Regex("""(?m)^---\s*$""").find(rest) ?: return emptyMap()
    val block = rest.substring(0, endMatch.range.first)
    return HubYamlSubset.parseBlock(block)
}

/** `metadata.hermes.tags` parsed frontmatter se, ya khaali list (asal `_hermes_tags`). */
fun hubHermesTags(fm: Map<String, Any>): List<String> {
    @Suppress("UNCHECKED_CAST")
    return (fm["metadata.hermes.tags"] as? List<String>) ?: emptyList()
}

/**
 * Bahut chhota indentation-YAML pathak: `key: value`, nested map
 * (indent se), inline `[a, b]` list aur `- item` block list.
 * Hub ko sirf yahi aakaar chahiye; isse bahar ki cheez surakshit
 * roop se chhod di jati hai (asal YAML error par {} deta tha).
 */
internal object HubYamlSubset {
    fun parseBlock(block: String): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        // (indent, dotted prefix) ka stack
        val stack = ArrayDeque<Pair<Int, String>>()
        val lines = block.lines()
        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            i++
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = raw.length - raw.trimStart().length
            while (stack.isNotEmpty() && stack.last().first >= indent) stack.removeLast()
            val prefix = stack.lastOrNull()?.second ?: ""
            if (trimmed.startsWith("- ")) {
                // Block list item — pichli key ke neeche jodo.
                val key = prefix
                if (key.isNotEmpty()) {
                    @Suppress("UNCHECKED_CAST")
                    val list = out[key] as? MutableList<String>
                    if (list != null) list.add(unquote(trimmed.substring(2).trim()))
                }
                continue
            }
            val colon = trimmed.indexOf(':')
            if (colon < 0) continue
            val key = trimmed.substring(0, colon).trim()
            val value = trimmed.substring(colon + 1).trim()
            val dotted = if (prefix.isEmpty()) key else "$prefix.$key"
            when {
                value.isEmpty() -> {
                    // Nested map ya block list ki shuruaat ho sakti hai:
                    // pehle list maan kar rakho; baccha key aaye toh stack badlega.
                    out[dotted] = ArrayList<String>()
                    stack.addLast(indent to dotted)
                }
                value.startsWith("[") && value.endsWith("]") -> {
                    val inner = value.substring(1, value.length - 1).trim()
                    out[dotted] = if (inner.isEmpty()) emptyList<String>()
                    else inner.split(',').map { unquote(it.trim()) }
                }
                else -> out[dotted] = unquote(value)
            }
        }
        // Jo "list" asal me nested map nikli (uske bacche hain) use hatao.
        val parents = out.keys.filter { k -> out.keys.any { it.startsWith("$k.") } }
        for (p in parents) {
            val v = out[p]
            if (v is List<*> && v.isEmpty()) out.remove(p)
        }
        return out
    }

    private fun unquote(s: String): String {
        if (s.length >= 2) {
            if (s.first() == '"' && s.last() == '"') return s.substring(1, s.length - 1)
            if (s.first() == '\'' && s.last() == '\'') return s.substring(1, s.length - 1)
        }
        return s
    }
}

// ---------------------------------------------------------------------------
// Bundle provenance + path jaanch
// ---------------------------------------------------------------------------

/** Bundle ke liye sabse achha manav-dikhne wala immutable-source URL (asal `source_url_for_bundle`). */
fun hubSourceUrlForBundle(bundle: SkillBundle): String {
    val explicit = bundle.metadata.extraStr("source_url") ?: bundle.metadata.extraStr("url")
    if (!explicit.isNullOrEmpty()) return explicit
    if (bundle.source == "github") {
        val parts = bundle.identifier.split("/", limit = 3)
        if (parts.size >= 2) {
            val suffix = if (parts.size == 3) "/tree/main/${parts[2]}" else ""
            return "https://github.com/${parts[0]}/${parts[1]}$suffix"
        }
    }
    return bundle.identifier
}

/**
 * Bundle-se-aaye raaste ko disk chhune se pehle normalize + jaanch
 * (asal `_normalize_bundle_path`). Kharabi par IllegalArgumentException —
 * asal ValueError ka roop (caller `catch (IllegalArgumentException)`)।
 */
fun hubNormalizeBundlePath(pathValue: String, fieldName: String, allowNested: Boolean): String {
    val raw = pathValue.trim()
    require(raw.isNotEmpty()) { "Unsafe $fieldName: empty path" }
    val normalized = raw.replace('\\', '/')
    val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
    require(
        !normalized.startsWith("/") && parts.isNotEmpty() &&
            parts.none { it == ".." } &&
            parts.none { ':' in it } &&
            (allowNested || parts.size == 1)
    ) { "Unsafe $fieldName: $pathValue" }
    return parts.joinToString("/")
}

fun hubValidateSkillName(name: String): String =
    hubNormalizeBundlePath(name, "skill name", allowNested = false)

fun hubValidateInstallParentPath(category: String): String =
    hubNormalizeBundlePath(category, "install parent path", allowNested = true)

fun hubValidateBundleRelPath(relPath: String): String =
    hubNormalizeBundlePath(relPath, "bundle file path", allowNested = true)

/**
 * Lock-file `install_path` ki jaanch (asal `_normalize_lock_install_path`) —
 * relative, traversal-mukt, aur aakhir me `<skill_name>` par khatm hona
 * chahiye, warna uninstall ka rmtree poore skills ped ko udaa sakta hai.
 */
fun hubNormalizeLockInstallPath(installPath: String, skillName: String): String {
    val safeSkillName = hubValidateSkillName(skillName)
    val normalized = hubNormalizeBundlePath(installPath, "install path", allowNested = true)
    require(normalized.split('/').last() == safeSkillName) { "Unsafe install path: $installPath" }
    return normalized
}

// ---------------------------------------------------------------------------
// SKILL.md se referenced support files
// ---------------------------------------------------------------------------

object HubSupportPaths {
    private val ALLOWED_SUPPORT_DIRS = setOf("references", "templates", "scripts", "assets", "examples")
    private val LOCAL_LINK_RE = Regex(
        """(?:\]\(|`|(?:^|[\s"']))((?:references|templates|scripts|assets|examples)/[^\s)`"'<>]+)""",
        RegexOption.MULTILINE
    )
    private val SUSPICIOUS_LOCAL_REF_RE = Regex(
        """(?:references|templates|scripts|assets|examples)/(?:[^\s)`"'<>]*/)?\.\.(?:/|$)"""
    )
    private val VALUELESS_QUERY_FLAG_RE = Regex("""(?:[A-Za-z0-9_~-]|%[0-9A-Fa-f]{2})+\z""")
    private val SAMEDIR_LINK_RE = Regex("""\]\(([^)\s"'<>]+)""")
    private val SAMEDIR_NAME_RE = Regex("""^(?:\./)?[A-Za-z0-9][A-Za-z0-9._-]*$""")

    /** URL query asal URL syntax hai ya glob prose — asal `_query_is_concrete`. */
    private fun queryIsConcrete(query: String): Boolean =
        query.split('&').all { part ->
            (('=' in part) && part.substringBefore('=').isNotEmpty()) ||
                VALUELESS_QUERY_FLAG_RE.matches(part)
        }

    /**
     * Surakshit referenced raaste nikalo; traversal ki koshish par
     * null (fail closed) — asal `_referenced_support_paths` ka roop.
     */
    fun referencedSupportPaths(skillMd: String): Set<String>? {
        val normalized = skillMd.replace('\\', '/')
        if (SUSPICIOUS_LOCAL_REF_RE.containsMatchIn(normalized)) return null
        val paths = LinkedHashSet<String>()
        for (match in LOCAL_LINK_RE.findAll(normalized)) {
            val candidate = match.groupValues[1].trimEnd('.', ',', ';', ':')
            val parsed = try {
                URI(candidate)
            } catch (e: Exception) {
                null
            }
            val rawPath = parsed?.rawPath ?: candidate.substringBefore('?').substringBefore('#')
            val raw = percentDecode(rawPath)
            val query = parsed?.rawQuery
            if (candidate.endsWith("?") || raw.any { it in "*?[]" } ||
                (query != null && !queryIsConcrete(query))
            ) {
                continue
            }
            val safe = try {
                hubValidateBundleRelPath(raw)
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (safe.substringBefore('/') in ALLOWED_SUPPORT_DIRS) {
                // Prose placeholder (references/type-<name>.md) file nahi
                // hota: basename separator par khatm ho toh chhodo.
                val base = safe.substringAfterLast('/')
                if (Regex("""[*?<>]""").containsMatchIn(safe) ||
                    !Regex("""[A-Za-z0-9]$""").containsMatchIn(base)
                ) {
                    continue
                }
                paths.add(safe)
            }
        }
        for (match in SAMEDIR_LINK_RE.findAll(normalized)) {
            val rawLink = match.groupValues[1].trimEnd('.', ',', ';', ':')
            var name = percentDecode(rawLink.substringBefore('?').substringBefore('#'))
            name = name.removePrefix("./")
            if (name.isEmpty() || "://" in rawLink ||
                rawLink.startsWith("mailto:") || rawLink.startsWith("#") || rawLink.startsWith("/")
            ) {
                continue
            }
            if (name.startsWith("..")) {
                // Skill dir se bahar ka repo-relative link prose hai —
                // bundle path kabhi nahi; dangling chhod do (asal bhi).
                continue
            }
            if ('/' in name || name.equals("skill.md", ignoreCase = true) ||
                '.' !in name.trimStart('.') || !SAMEDIR_NAME_RE.matches(name)
            ) {
                continue
            }
            val safe = try {
                hubValidateBundleRelPath(name)
            } catch (e: IllegalArgumentException) {
                return null
            }
            paths.add(safe)
        }
        // Case-fold takraav wale jode hatao (macOS/Windows par takraate).
        val folded = HashMap<String, MutableList<String>>()
        for (p in paths.sorted()) folded.getOrPut(p.lowercase()) { ArrayList() }.add(p)
        for (group in folded.values) {
            if (group.size > 1) paths.removeAll(group.toSet())
        }
        return paths
    }

    private fun percentDecode(s: String): String {
        if ('%' !in s) return s
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hex = s.substring(i + 1, i + 3)
                val v = hex.toIntOrNull(16)
                if (v != null) {
                    bytes.write(v)
                    i += 3
                    continue
                }
            }
            bytes.write(c.code and 0xFF)
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }
}

// ---------------------------------------------------------------------------
// Bahar rakhe gaye raaste (asal agent/skill_utils.is_excluded_skill_path)
// ---------------------------------------------------------------------------

/**
 * Koi hissa EXCLUDED_SKILL_DIRS me ho, ya koi support dir kisi
 * skill root (jiske upar SKILL.md ho) ke andar baitha ho toh true।
 * [relParts] root se relative hisse hain; [skillMdAt] batata hai
 * ki diye gaye prefix-dir par SKILL.md hai ya nahi।
 */
fun hubIsExcludedSkillPath(relParts: List<String>, skillMdAt: (List<String>) -> Boolean): Boolean {
    if (relParts.any { it in SkillCuratorBackup.EXCLUDED_SKILL_DIRS }) return true
    for (idx in 1 until relParts.size) {
        if (relParts[idx - 1] in SkillCuratorBackup.SKILL_SUPPORT_DIRS) {
            val above = relParts.subList(0, idx - 1)
            if (skillMdAt(above)) return true
        }
    }
    return false
}

// ---------------------------------------------------------------------------
// Hash sahayak
// ---------------------------------------------------------------------------

fun hubMd5Hex(text: String): String =
    MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

fun hubSha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/** File ki POSIX-style relative kunji (bundle hash ke liye). */
internal fun File.posixRelTo(root: File): String =
    relativeTo(root).path.replace(File.separatorChar, '/')
