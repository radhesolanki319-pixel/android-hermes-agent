package com.hermes.agent.skills

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Skills Hub ke official sources — asal `tools/skills_hub_official.py`
 * ka Kotlin roop: repo ke saath aane wali optional skills aur
 * centralized Hermes index।
 *
 * Android par farq: asal `optional-skills/` repo checkout se padhta
 * hai; phone par checkout nahi hota, isliye [OptionalSkillSource]
 * ka local dir inject hota hai (null = local hissa khaali, live-repo
 * fallback GitHub se chalta rehta hai — asal ka remote rasta hi
 * phone par asal rasta hai)।
 */

private val INDEX_ID_PREFIXES = listOf("skills-sh/", "skills.sh/", "official/", "github/", "clawhub/")

internal fun hubStripPrefix(value: String, prefixes: List<String>): String {
    for (p in prefixes) if (value.startsWith(p)) return value.substring(p.length)
    return value
}

/** Relative path ko hisso me todo ('.'/khaali hatao); traversal ya khaali par null। */
internal fun hubCleanRelParts(path: String): List<String>? {
    val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
    return if (parts.isEmpty() || ".." in parts) null else parts
}

internal fun hubEntryProvider(entry: JsonObject): String {
    val extra = entry["extra"] as? JsonObject
    return (extra?.extraStr("provider") ?: "").lowercase()
}

class OptionalSkillSource(
    private val state: SkillsHubState,
    private val auth: GitHubAuth,
    /** Local optional-skills dir; phone par aam taur par null (checkout nahi)। */
    private val optionalDir: File? = null
) : SkillSource() {

    override val sourceId: String = "official"
    override val defaultTrustLevel: String = "builtin"

    companion object {
        const val OFFICIAL_REPO = "NousResearch/hermes-agent"
        const val OPTIONAL_SKILLS_PREFIX = "optional-skills"
    }

    private var github: GitHubSource? = null
    private var remoteDirs: Map<String, Boolean>? = null

    private fun getGithub(): GitHubSource {
        if (github == null) github = GitHubSource(state, auth)
        return github!!
    }

    private fun rel(identifier: String): String =
        if (identifier.startsWith("official/")) identifier.substringAfter('/') else identifier

    private fun meta(relDir: String, name: String, description: String, tags: List<String>): SkillMeta =
        SkillMeta(
            name = name, description = description, source = "official",
            identifier = "official/$relDir", trustLevel = "builtin", repo = OFFICIAL_REPO,
            path = "$OPTIONAL_SKILLS_PREFIX/$relDir", tags = tags
        )

    private fun remoteMeta(relDir: String): SkillMeta =
        meta(relDir, relDir.substringAfterLast('/'),
            "Official optional skill (from live repo; run install to fetch)", emptyList())

    private fun bundle(relId: String, files: Map<String, ByteArray>, trust: String = "builtin",
                       metadata: JsonObject = buildJsonObject { }): SkillBundle =
        SkillBundle(
            name = relId.substringAfterLast('/'), files = files, source = "official",
            identifier = "official/$relId", trustLevel = trust, metadata = metadata
        )

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            val results = ArrayList<SkillMeta>()
            val queryLower = query.lowercase()
            val localRels = HashSet<String>()
            for (meta in scanAll()) {
                localRels.add(meta.identifier.substringAfter('/'))
                if (hubMatchesQuery(queryLower, meta.name, meta.description, meta.tags)) {
                    results.add(meta)
                }
                if (results.size >= limit) break
            }
            if (results.size < limit) {
                for (relDir in listRemoteSkillDirs().keys.sorted()) {
                    if (relDir in localRels) continue
                    if (queryLower.isNotEmpty() && queryLower !in relDir.lowercase()) continue
                    results.add(remoteMeta(relDir))
                    if (results.size >= limit) break
                }
            }
            results
        }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        fetchBlocking(identifier)
    }

    internal fun fetchBlocking(identifier: String): SkillBundle? {
        val rel = rel(identifier)
        val root = optionalDir
        if (root != null && root.isDirectory) {
            // Traversal jaanch: resolved path optional root ke andar hi ho।
            val resolved = File(root, rel).canonicalFile
            if (!resolved.path.startsWith(root.canonicalFile.path + File.separator) &&
                resolved.path != root.canonicalFile.path
            ) {
                return null
            }
            val skillDir = if (resolved.isDirectory) resolved else findSkillDir(rel.substringAfterLast('/'))
            if (skillDir != null) {
                val relId = skillDir.relativeTo(root).path.replace(File.separatorChar, '/')
                val skillMdFile = File(skillDir, "SKILL.md")
                val skillMd = try {
                    if (skillMdFile.isFile) skillMdFile.readText(Charsets.UTF_8) else null
                } catch (e: Exception) {
                    null
                }
                if (skillMd != null) {
                    val upstream = upstreamPointerFromContent(skillMd)
                    if (upstream != null) return fetchFromUpstream(upstream, relId)
                }
                val files = LinkedHashMap<String, ByteArray>()
                skillDir.walkTopDown().forEach { f ->
                    if (f.isFile) {
                        val relPath = f.relativeTo(skillDir).path.replace(File.separatorChar, '/')
                        if (!hubSkipBundleFile(relPath)) {
                            try {
                                files[relPath] = f.readBytes()
                            } catch (e: Exception) {
                                // ek file ki haar baaki ko nahi rok-ti (asal bhi continue karta hai)
                            }
                        }
                    }
                }
                return if (files.isNotEmpty()) bundle(relId, files) else null
            }
        }
        return fetchFromLiveRepo(rel)
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        val skillName = rel(identifier).substringAfterLast('/')
        for (meta in scanAll()) {
            if (meta.name == skillName) return@withContext meta
        }
        val matches = remoteMatches(skillName)
        if (matches.size == 1) remoteMeta(matches[0]) else null
    }

    /** Local checkout ki har optional skill (dashboard/catalog ke liye) — asal `list_local`. */
    fun listLocal(): List<SkillMeta> = scanAll()

    private fun remoteMatches(name: String): List<String> =
        listRemoteSkillDirs().keys.filter { it.substringAfterLast('/') == name }

    /** Live default branch se seedha fetch — local install `main` se peeche ho toh bhi। */
    private fun fetchFromLiveRepo(relRaw: String): SkillBundle? {
        val parts = hubCleanRelParts(relRaw.trim('/')) ?: return null
        var rel = parts.joinToString("/")
        val github = getGithub()
        if (rel !in listRemoteSkillDirs()) {
            val matches = remoteMatches(parts.last())
            if (matches.size != 1) return null
            rel = matches[0]
        }
        val tree = github.getRepoTree(OFFICIAL_REPO) ?: return null
        val files = LinkedHashMap<String, ByteArray>()
        for ((relFile, itemPath, regular) in hubTreeMembers(tree.second, "$OPTIONAL_SKILLS_PREFIX/$rel/")) {
            if (!regular || hubSkipBundleFile(relFile)) continue
            val content = github.fetchFileBytes(OFFICIAL_REPO, itemPath) ?: return null
            files[relFile] = content
        }
        if ("SKILL.md" !in files) return null
        val skillMd = String(files.getValue("SKILL.md"), Charsets.UTF_8)
        val upstream = upstreamPointerFromContent(skillMd)
        if (upstream != null) return fetchFromUpstream(upstream, rel)
        return bundle(rel, files)
    }

    /** Live main par `category/skill` dirs — ek repo-tree call, disk cache ke saath (asal `_list_remote_skill_dirs`)। */
    internal fun listRemoteSkillDirs(): Map<String, Boolean> {
        remoteDirs?.let { return it }
        val computed = state.memoJson(
            "official_optional_dirs",
            compute = {
                val tree = getGithub().getRepoTree(OFFICIAL_REPO)
                if (tree == null) {
                    null
                } else {
                    val dirs = LinkedHashMap<String, Boolean>()
                    val prefix = "$OPTIONAL_SKILLS_PREFIX/"
                    val suffix = "/SKILL.md"
                    for (item in tree.second) {
                        val path = item.str("path")
                        if (item.str("type") == "blob" && path.startsWith(prefix) && path.endsWith(suffix)) {
                            val relDir = path.substring(prefix.length, path.length - suffix.length)
                            if (relDir.isNotEmpty()) {
                                val parts = (relDir + suffix).split('/')
                                val excluded = hubIsExcludedSkillPath(parts) { above ->
                                    val probe = (listOf(OPTIONAL_SKILLS_PREFIX) + above + listOf("SKILL.md"))
                                        .joinToString("/")
                                    tree.second.any { it.str("path") == probe }
                                }
                                if (!excluded) dirs[relDir] = true
                            }
                        }
                    }
                    if (dirs.isEmpty()) {
                        null
                    } else {
                        buildJsonObject {
                            for (k in dirs.keys) put(k, JsonPrimitive(true))
                        }
                    }
                }
            },
            valid = { c -> c is JsonObject && c.isNotEmpty() }
        )
        val out = LinkedHashMap<String, Boolean>()
        if (computed is JsonObject) {
            for (k in computed.keys) out[k] = true
        }
        remoteDirs = out
        return out
    }

    /** `metadata.hermes.upstream: {repo, path}` catalog stub se; vendored skill par null। */
    internal fun upstreamPointerFromContent(content: String): Pair<String, String>? {
        val fm = hubParseFrontmatter(content)
        val repo = (fm["metadata.hermes.upstream.repo"] as? String)?.trim()?.trim('/') ?: ""
        val pathRaw = (fm["metadata.hermes.upstream.path"] as? String)?.trim()?.trim('/') ?: ""
        if (repo.isEmpty() || repo.count { it == '/' } != 1 || pathRaw.isEmpty()) return null
        val parts = hubCleanRelParts(pathRaw) ?: return null
        return repo to parts.joinToString("/")
    }

    /** Upstream-maintained optional skill GitHubSource se lao, official label lagao (trust "trusted")। */
    private fun fetchFromUpstream(upstream: Pair<String, String>, relId: String): SkillBundle? {
        val upstreamBundle = getGithub().fetchBlockingForHub("${upstream.first}/${upstream.second}")
            ?: return null
        val newMeta = JsonObject(
            upstreamBundle.metadata + mapOf(
                "upstream_repo" to JsonPrimitive(upstream.first),
                "upstream_path" to JsonPrimitive(upstream.second)
            )
        )
        return SkillBundle(
            name = upstreamBundle.name, files = upstreamBundle.files, source = "official",
            identifier = "official/$relId", trustLevel = "trusted", metadata = newMeta
        )
    }

    private fun localSkillMds(): List<File> {
        val root = optionalDir ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val out = ArrayList<File>()
        root.walkTopDown().forEach { f ->
            if (f.isFile && f.name == "SKILL.md") {
                val relParts = f.relativeTo(root).path.replace(File.separatorChar, '/').split('/')
                val excluded = hubIsExcludedSkillPath(relParts) { above ->
                    val dir = if (above.isEmpty()) root else File(root, above.joinToString("/"))
                    File(dir, "SKILL.md").isFile
                }
                if (!excluded) out.add(f)
            }
        }
        return out.sortedBy { it.path }
    }

    private fun findSkillDir(name: String): File? =
        localSkillMds().firstOrNull { it.parentFile?.name == name }?.parentFile

    private fun scanAll(): List<SkillMeta> {
        val root = optionalDir ?: return emptyList()
        val results = ArrayList<SkillMeta>()
        for (skillMd in localSkillMds()) {
            val parent = skillMd.parentFile ?: continue
            val content = try {
                skillMd.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                continue
            }
            val fm = hubParseFrontmatter(content)
            val relDir = parent.relativeTo(root).path.replace(File.separatorChar, '/')
            results.add(
                meta(
                    relDir,
                    (fm["name"] as? String) ?: parent.name,
                    ((fm["description"] as? String) ?: "").take(200),
                    hubHermesTags(fm)
                )
            )
        }
        return results
    }
}

/**
 * GitHubSource.fetch ka blocking saathi — dusre adapters pehle se
 * IO context me hote hain, isliye runBlocking wahi thread rokta
 * hai (asal Python bhi blocking tha)।
 */
internal fun GitHubSource.fetchBlockingForHub(identifier: String): SkillBundle? =
    try {
        kotlinx.coroutines.runBlocking { fetch(identifier) }
    } catch (e: Exception) {
        null
    }

class HermesIndexSource(
    private val state: SkillsHubState,
    private val auth: GitHubAuth,
    private val indexLoader: () -> JsonObject?
) : SkillSource() {

    override val sourceId: String = "hermes-index"

    private var github: GitHubSource? = null
    private var loaded = false
    private var index: JsonObject? = null

    private fun getGithub(): GitHubSource {
        if (github == null) github = GitHubSource(state, auth)
        return github!!
    }

    private fun ensureLoaded(): JsonObject {
        if (!loaded) {
            index = indexLoader()
            loaded = true
        }
        return index ?: buildJsonObject { }
    }

    private fun skills(): List<JsonObject> {
        val arr = ensureLoaded()["skills"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it as? JsonObject }
    }

    val isAvailable: Boolean get() = skills().isNotEmpty()

    override fun trustLevelFor(identifier: String): String {
        val entry = skills().firstOrNull { it.str("identifier") == identifier }
        return entry?.str("trust_level")?.ifEmpty { "community" } ?: "community"
    }

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        search(query, limit, providerFilter = "")

    suspend fun search(query: String, limit: Int = 10, providerFilter: String = ""): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            var entries = skills()
            val want = providerFilter.trim().lowercase()
            if (want.isNotEmpty()) {
                entries = entries.filter { hubEntryProvider(it) == want }
            }
            if (entries.isEmpty()) return@withContext emptyList()
            if (query.isBlank()) {
                return@withContext entries.take(limit).map { toMeta(it) }
            }
            val queryLower = query.lowercase()
            val scored = ArrayList<Triple<Int, Int, JsonObject>>()
            entries.forEachIndexed { i, s ->
                val name = s.str("name").lowercase()
                val provider = hubEntryProvider(s)
                val tags = (s["tags"] as? JsonArray)?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull
                } ?: emptyList()
                val haystack = listOf(
                    name, s.str("description").lowercase(),
                    tags.joinToString(" ") { it.lowercase() },
                    s.str("identifier").lowercase(), provider
                ).joinToString(" ")
                if (queryLower !in haystack) return@forEachIndexed
                val ranks = listOf(
                    name == queryLower,
                    name.startsWith(queryLower),
                    provider == queryLower,
                    queryLower in name.split(Regex("\\s+")) || queryLower in provider.split(Regex("\\s+")),
                    queryLower in name,
                    true
                )
                scored.add(Triple(ranks.indexOfFirst { it }, i, s))
            }
            scored.sortWith(compareBy({ it.first }, { it.second }))
            scored.take(limit).map { toMeta(it.third) }
        }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val entry = findEntry(identifier) ?: return@withContext null
        val repo = entry.str("repo")
        val path = entry.str("path")
        val github = getGithub()
        val slug = path.trimEnd('/').substringAfterLast('/')
        val skillsSh = entry.str("source") in setOf("skills.sh", "skills-sh")
        val candidates = ArrayList<String>()
        entry.strOrNull("resolved_github_id")?.let { candidates.add(it) }
        if (repo.isNotEmpty() && path.isNotEmpty()) candidates.add("$repo/$path")
        var bundle: SkillBundle? = null
        for (githubId in candidates) {
            bundle = github.fetchBlockingForHub(githubId)
            if (bundle != null) break
        }
        if (bundle == null) {
            val found = if (skillsSh && repo.isNotEmpty() && slug.isNotEmpty()) {
                github.findSkillInRepoTree(repo, slug) ?: github.findRepoRootSkill(repo)
            } else {
                null
            }
            if (found != null) bundle = github.fetchBlockingForHub(found)
            if (bundle == null) return@withContext null
        }
        if (skillsSh && bundle.name == "skills") bundle.name = slug
        bundle.source = entry.str("source").ifEmpty { "hermes-index" }
        bundle.identifier = identifier
        bundle
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        val entry = findEntry(identifier) ?: return@withContext null
        toMeta(entry)
    }

    internal fun findEntry(identifier: String): JsonObject? {
        val entries = skills()
        val normalized = hubStripPrefix(identifier, INDEX_ID_PREFIXES)
        return entries.firstOrNull { it.str("identifier") == identifier }
            ?: entries.firstOrNull {
                hubStripPrefix(it.str("identifier"), INDEX_ID_PREFIXES) == normalized
            }
    }

    companion object {
        fun toMeta(entry: JsonObject): SkillMeta = SkillMeta(
            name = entry.str("name"),
            description = entry.str("description"),
            source = entry.str("source").ifEmpty { "hermes-index" },
            identifier = entry.str("identifier"),
            trustLevel = entry.str("trust_level").ifEmpty { "community" },
            repo = entry.strOrNull("repo"),
            path = entry.strOrNull("path"),
            tags = (entry["tags"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            } ?: emptyList(),
            extra = (entry["extra"] as? JsonObject) ?: buildJsonObject { }
        )
    }
}
