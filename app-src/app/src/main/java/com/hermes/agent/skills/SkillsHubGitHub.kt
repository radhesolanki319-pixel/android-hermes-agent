package com.hermes.agent.skills

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Skills Hub ka GitHub adapter — asal `tools/skills_hub_github.py`
 * ka Kotlin roop: API auth, tap providers, Contents/Trees source.
 *
 * Auth ka kram (asal): GITHUB_TOKEN/GH_TOKEN (PAT) → `gh` CLI →
 * GitHub App → anonymous. Android par na CLI hai na App-flow ka
 * raasta, isliye token sirf [GitHubAuth.tokenProvider] se aata hai
 * (facade use ProviderKeyStore ke "github_token"/"gh_token" slot
 * se jodta hai — koi token hardcode NAHI hota)। Token na ho toh
 * anonymous (60 req/hr, sirf public repos) — asal bhi yahi girta hai।
 * 401 mile toh woh credential rejected maan kar chain aage badhti
 * hai (asal #98725 wala vyavhaar)।
 */

val GITHUB_TAP_PROVIDERS: Map<String, String> = mapOf(
    "openai/skills" to "OpenAI",
    "anthropics/skills" to "Anthropic",
    "huggingface/skills" to "HuggingFace",
    "nvidia/skills" to "NVIDIA",
    "voltagent/awesome-agent-skills" to "VoltAgent",
    "garrytan/gstack" to "gstack",
    "minimax-ai/cli" to "MiniMax"
)

private val PROVIDER_FILTER_VALUES: Set<String> =
    GITHUB_TAP_PROVIDERS.values.map { it.lowercase() }.toSet()

/** Tap (owner/repo) ke liye provider label (case-insensitive), ya null. */
fun githubProviderFor(repo: String): String? =
    if (repo.isEmpty()) null else GITHUB_TAP_PROVIDERS[repo.trim().lowercase()]

/** Sirf woh results jinki `extra.provider` filter se mile (asal `_filter_results_by_provider`). */
fun hubFilterResultsByProvider(results: List<SkillMeta>, provider: String): List<SkillMeta> {
    val want = provider.trim().lowercase()
    return results.filter { (it.extra.extraStr("provider") ?: "").lowercase() == want }
}

/** `--source` koi provider naam ho toh uska normalized roop, warna "" (asal `_provider_filter_of`). */
fun hubProviderFilterOf(sourceFilter: String): String {
    val value = sourceFilter.trim().lowercase()
    return if (value in PROVIDER_FILTER_VALUES) value else ""
}

internal fun hubTapCacheKey(repo: String, path: String, bucket: String? = null): String =
    "${repo}_${path}_${bucket ?: ""}".replace("/", "_").replace(" ", "_")

internal fun hubIsRateLimitResponse(resp: HubHttpResponse): Boolean =
    resp.statusCode == 429 ||
        (resp.statusCode == 403 && (resp.header("X-RateLimit-Remaining") ?: "") == "0")

/** Retry-After header (seconds ya HTTP-date) → seconds, warna null. */
internal fun hubParseRetryAfterSeconds(headers: Map<String, String>): Double? {
    val raw = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value
        ?: return null
    raw.trim().toDoubleOrNull()?.let { return it }
    return try {
        val date = java.time.ZonedDateTime.parse(
            raw.trim(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
        )
        val delta = java.time.Duration.between(java.time.ZonedDateTime.now(date.zone), date).seconds
        if (delta > 0) delta.toDouble() else 0.0
    } catch (e: Exception) {
        null
    }
}

class GitHubAuth(
    /** Token dene wala — facade ProviderKeyStore se jodta hai. Null = anonymous. */
    val tokenProvider: () -> String? = { null }
) {
    private var cachedToken: String? = null
    private var cachedMethod: String? = null
    private val rejectedTokens = HashSet<String>()

    /** Human labels — install error me dikhte hain. */
    val rejected: MutableList<String> = ArrayList()

    fun getHeaders(): Map<String, String> {
        val token = resolveToken()
        val out = LinkedHashMap<String, String>()
        out["Accept"] = "application/vnd.github.v3+json"
        if (token != null) out["Authorization"] = "token $token"
        return out
    }

    fun isAuthenticated(): Boolean = resolveToken() != null

    /** 'pat' ya 'anonymous' (Android par gh-cli/github-app nahi hain). */
    fun authMethod(): String {
        resolveToken()
        return cachedMethod ?: "anonymous"
    }

    private fun resolveToken(): String? {
        cachedToken?.let { return it }
        if (cachedMethod == "anonymous") return null
        val token = try {
            tokenProvider()
        } catch (e: Exception) {
            null
        }
        if (!token.isNullOrEmpty() && token !in rejectedTokens) {
            cachedToken = token
            cachedMethod = "pat"
            return token
        }
        cachedMethod = "anonymous"
        return null
    }

    /** GitHub ne is token ko 401 diya: ab se mat bhejo, chain anonymous par gire. */
    fun reject(token: String) {
        if (!rejectedTokens.add(token)) return
        if (token == cachedToken && cachedMethod != null) {
            val label = if (cachedMethod == "pat") "GITHUB_TOKEN/GH_TOKEN" else "the GitHub token"
            rejected.add(label)
            cachedToken = null
            cachedMethod = null
        }
    }
}

/** `owner/repo/path/to/skill` -> (owner/repo, path/to/skill); chhota ho toh null. */
internal fun hubSplitRepoId(identifier: String): Pair<String, String>? {
    val parts = identifier.split("/", limit = 3)
    return if (parts.size >= 3) "${parts[0]}/${parts[1]}" to parts[2] else null
}

/** Skill dir ke andar file ka path; khaali skill_path = repo root hi skill dir hai. */
internal fun hubSkillFilePath(skillPath: String, filename: String = "SKILL.md"): String =
    if (skillPath.isNotEmpty()) "$skillPath/$filename" else filename

/** Dotfiles, bytecode aur __pycache__ bundle me kabhi nahi jate (asal `_skip_bundle_file`). */
fun hubSkipBundleFile(relPath: String): Boolean {
    val base = relPath.substringAfterLast('/')
    return base.startsWith(".") || base.endsWith(".pyc") || "__pycache__" in relPath.split('/')
}

/**
 * Git tree entries me se `prefix` ke neeche wale:
 * (relPath, itemPath, isRegularBlob)। Symlink (mode 120000) aur
 * non-blob regular nahi maane jate (asal `_tree_members`)।
 */
internal fun hubTreeMembers(
    entries: List<JsonObject>, prefix: String
): List<Triple<String, String, Boolean>> {
    val out = ArrayList<Triple<String, String, Boolean>>()
    for (item in entries) {
        val itemPath = item.str("path")
        if (itemPath.startsWith(prefix)) {
            val regular = item.str("type") == "blob" && item.str("mode") != "120000"
            out.add(Triple(itemPath.substring(prefix.length), itemPath, regular))
        }
    }
    return out
}

data class HubTap(val repo: String, val path: String = "", val bucket: String? = null)

class GitHubSource(
    private val state: SkillsHubState,
    val auth: GitHubAuth,
    extraTaps: List<HubTap> = emptyList()
) : SkillSource() {

    override val sourceId: String = "github"

    companion object {
        const val API = "https://api.github.com/repos"
        const val ACCEPT_JSON = "application/vnd.github.v3+json"

        val DEFAULT_TAPS: List<HubTap> = ArrayList<HubTap>().apply {
            add(HubTap("openai/skills", "skills/.curated/"))
            add(HubTap("openai/skills", "skills/.system/"))
            add(HubTap("anthropics/skills", "skills/"))
            add(HubTap("huggingface/skills", "skills/"))
            add(HubTap("NVIDIA/skills", "skills/"))
            add(HubTap("garrytan/gstack", ""))
            // Science bucket — dono repo ek hub category sajha karte
            // hain; jaan-bujh kar community trust (TRUSTED_REPOS me
            // NAHI) — asal ki wahi neeti।
            add(HubTap("K-Dense-AI/scientific-agent-skills", "skills/", "science"))
            for (cat in listOf(
                "biology", "chemistry", "cloud-compute", "coding", "data-engineering", "databases",
                "document-parsing", "llm-tools", "ml-inference", "ml-training", "other", "physics",
                "quantum", "research", "scholar-evaluation", "visualization", "writing"
            )) {
                add(HubTap("synthetic-sciences/openscience", "backend/cli/skills/$cat/", "science"))
            }
        }
    }

    val taps: List<HubTap> = DEFAULT_TAPS + extraTaps

    // Per-instance repo -> (defaultBranch, tree entries); ek
    // search/install flow ke liye rehta hai।
    private val treeCache = HashMap<String, Pair<String, List<JsonObject>>?>()
    private val treeRevisions = HashMap<String, String>()
    private val skillshGroupings = HashMap<String, Map<String, String>?>()

    var isRateLimited: Boolean = false
        private set

    override fun trustLevelFor(identifier: String): String {
        val parts = identifier.split("/", limit = 3)
        return if (parts.size >= 2 && "${parts[0]}/${parts[1]}" in SkillsGuard.TRUSTED_REPOS) {
            "trusted"
        } else {
            "community"
        }
    }

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        search(query, limit, providerFilter = "")

    suspend fun search(query: String, limit: Int = 10, providerFilter: String = ""): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            val results = ArrayList<SkillMeta>()
            val queryLower = query.lowercase()
            val want = providerFilter.trim().lowercase()
            for (tap in taps) {
                if (want.isNotEmpty() &&
                    (githubProviderFor(tap.repo) ?: "").lowercase() != want
                ) {
                    continue
                }
                try {
                    for (skill in listSkillsInRepo(tap.repo, tap.path, tap.bucket)) {
                        if (hubMatchesQuery(queryLower, skill.name, skill.description, skill.tags)) {
                            results.add(skill)
                        }
                    }
                } catch (e: Exception) {
                    // Ek tap ki haar baaki ko nahi rok-ti (asal bhi debug-log karke aage badhta hai)।
                }
            }
            HubTrust.dedupeByTrust(results).take(limit)
        }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val split = hubSplitRepoId(identifier) ?: return@withContext null
        val (repo, rawPath) = split
        val skillDir = rawPath.trimEnd('/')
        // Tree PEHLE resolve karo taaki har byte fetch — SKILL.md
        // samet — usi revision par pin ho (TOCTOU se bachaav)।
        val tree = getRepoTree(repo)
        val pinnedRef = treeRevisions[repo]
        val skillMd = fetchFileContent(repo, hubSkillFilePath(skillDir), ref = pinnedRef)
            ?: return@withContext null
        val referenced = HubSupportPaths.referencedSupportPaths(skillMd)
            ?: return@withContext null
        val files = LinkedHashMap<String, ByteArray>()
        files["SKILL.md"] = skillMd.toByteArray(Charsets.UTF_8)
        val revision: String
        if (tree != null) {
            val collected = collectTreeFiles(repo, skillDir, tree.second, pinnedRef, referenced, files)
                ?: return@withContext null
            revision = if (collected) (pinnedRef ?: tree.first) else ""
        } else {
            for (relPath in referenced) {
                addSupportFile(repo, hubSkillFilePath(skillDir, relPath), relPath, files, relPath)
            }
            revision = ""
        }
        val url = if (revision.isNotEmpty()) {
            "https://github.com/$repo/tree/$revision" + if (skillDir.isNotEmpty()) "/$skillDir" else ""
        } else {
            "https://github.com/$repo/$skillDir"
        }
        SkillBundle(
            name = skillDir.substringAfterLast('/').ifEmpty { repo.substringAfterLast('/') },
            files = files,
            source = "github",
            identifier = identifier,
            trustLevel = trustLevelFor(identifier),
            metadata = buildJsonObject {
                put("source_url", JsonPrimitive(url))
                put("source_revision", JsonPrimitive(revision))
            }
        )
    }

    override fun currentRevision(identifier: String): String {
        // Blocking probe (asal bhi sync tha) — caller IO par ho।
        val split = hubSplitRepoId(identifier) ?: return ""
        val repo = split.first
        getRepoTree(repo) // treeRevisions bhar jata hai
        return treeRevisions[repo] ?: ""
    }

    /** Ek support file `files` me lao; fail par warn karke chhodo, false wapas. */
    private fun addSupportFile(
        repo: String, itemPath: String, relPath: String,
        files: MutableMap<String, ByteArray>, shown: String, ref: String? = null
    ): Boolean {
        val content = fetchFileBytes(repo, itemPath, ref = ref)
        if (content == null) {
            // Asal yaha warning deta hai; native me chup-chaap chhodna
            // theek hai — bundle aadha nahi, sirf support file kam hai।
            return false
        }
        files[relPath] = content
        return true
    }

    /**
     * Poori skill directory pinned tree se `files` me download karo।
     * null = bundle reject (unsafe path ya SKILL.md-linked symlink);
     * true/false = poora hua ya koi blob fail hua (asal
     * `_collect_tree_files`)।
     */
    private fun collectTreeFiles(
        repo: String, skillPath: String, entries: List<JsonObject>, ref: String?,
        referenced: Set<String>, files: MutableMap<String, ByteArray>
    ): Boolean? {
        val prefix = if (skillPath.isNotEmpty()) "$skillPath/" else ""
        val symlinked = HashSet<String>()
        var complete = true
        for ((relRaw, itemPath, regular) in hubTreeMembers(entries, prefix)) {
            if (!regular) {
                symlinked.add(relRaw)
                continue
            }
            if (relRaw == "SKILL.md" || hubSkipBundleFile(relRaw)) continue
            val relPath = try {
                hubValidateBundleRelPath(relRaw)
            } catch (e: IllegalArgumentException) {
                return null
            }
            val ok = addSupportFile(repo, itemPath, relPath, files, itemPath, ref = ref)
            complete = complete && ok
        }
        for (relPath in referenced.sorted()) {
            if (relPath in symlinked) return null
            // Tree me na ho toh dangling link — warn karke aage (asal bhi)।
        }
        return complete
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        inspectBlocking(identifier)
    }

    internal fun inspectBlocking(identifier: String): SkillMeta? {
        val split = hubSplitRepoId(identifier) ?: return null
        val repo = split.first
        val skillPath = split.second.trimEnd('/')
        val content = fetchFileContent(repo, hubSkillFilePath(skillPath)) ?: return null
        val fm = hubParseFrontmatter(content)
        val hermesTags = hubHermesTags(fm)
        @Suppress("UNCHECKED_CAST")
        val fmTags = fm["tags"] as? List<String>
        val tags = if (hermesTags.isNotEmpty()) hermesTags else (fmTags ?: emptyList())
        val provider = githubProviderFor(repo)
        return SkillMeta(
            name = (fm["name"] as? String)
                ?: skillPath.substringAfterLast('/').ifEmpty { repo.substringAfterLast('/') },
            description = (fm["description"] as? String) ?: "",
            source = "github",
            identifier = identifier,
            trustLevel = trustLevelFor(identifier),
            repo = repo,
            path = skillPath,
            tags = tags,
            extra = if (provider != null) {
                buildJsonObject { put("provider", JsonPrimitive(provider)) }
            } else {
                buildJsonObject { }
            }
        )
    }

    // ---------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------

    /**
     * Ek repo path me skill directories ki list (cached index ke
     * saath)। `bucket` tap-level category hai jab repo ke paas
     * skills.sh.json grouping na ho।
     */
    internal fun listSkillsInRepo(repo: String, path: String, bucket: String? = null): List<SkillMeta> {
        val cacheKey = hubTapCacheKey(repo, path, bucket)
        state.cachedMetas(cacheKey)?.let { return it }
        val resp = githubGet("$API/$repo/contents/${path.trimEnd('/')}")
        if (resp == null || resp.statusCode != 200) return emptyList()
        val entries = resp.jsonOrNull() as? JsonArray ?: return emptyList()
        val skills = ArrayList<SkillMeta>()
        val groupings = getSkillshGroupings(repo)
        val prefix = path.trimEnd('/')
        for (entryEl in entries) {
            val entry = entryEl as? JsonObject ?: continue
            if (entry.str("type") != "dir") continue
            val dirName = entry.str("name")
            if (dirName.startsWith(".") || dirName.startsWith("_")) continue
            val meta = inspectBlocking(
                if (prefix.isNotEmpty()) "$repo/$prefix/$dirName" else "$repo/$dirName"
            ) ?: continue
            val category = (groupings?.get(meta.name) ?: groupings?.get(dirName)) ?: bucket
            if (category != null) {
                val newExtra = JsonObject(meta.extra + ("category" to JsonPrimitive(category)))
                skills.add(meta.copy(extra = newExtra))
            } else {
                skills.add(meta)
            }
        }
        state.cacheMetas(cacheKey, skills)
        return skills
    }

    /** Cached (defaultBranch, tree entries) ek repo ke liye, ya null (miss bhi cache hota hai)। */
    internal fun getRepoTree(repo: String): Pair<String, List<JsonObject>>? {
        if (treeCache.containsKey(repo)) return treeCache[repo]
        treeCache[repo] = null
        val repoData = githubJson("$API/$repo") ?: return null
        val defaultBranch = repoData.str("default_branch").ifEmpty { "main" }
        val treeData = githubJson(
            "$API/$repo/git/trees/$defaultBranch",
            params = mapOf("recursive" to "1"), timeoutSec = 30.0
        ) ?: return null
        if (treeData["truncated"]?.jsonPrimitive?.contentOrNull == "true") return null
        val sha = treeData.str("sha")
        if (sha.isNotEmpty()) treeRevisions[repo] = sha
        val treeArr = (treeData["tree"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        val tree = defaultBranch to treeArr
        treeCache[repo] = tree
        return tree
    }

    private fun githubJson(
        url: String, params: Map<String, String>? = null, timeoutSec: Double = 15.0
    ): JsonObject? {
        val resp = githubGet(url, params = params, timeoutSec = timeoutSec)
        if (resp == null || resp.statusCode != 200) return null
        return resp.jsonOrNull() as? JsonObject
    }

    /**
     * GitHub API GET — transient fail par retry/backoff (asal
     * `_github_get`): rate-limit 403/429 (Retry-After /
     * X-RateLimit-Reset ka intezaar, 60s seema), 5xx aur transport
     * galtiyon par exponential backoff। Aakhri response wapas
     * (caller status dekhta hai); har koshish transport par fail
     * ho toh null।
     */
    internal fun githubGet(
        url: String,
        params: Map<String, String>? = null,
        headers: Map<String, String>? = null,
        timeoutSec: Double = 15.0,
        maxRetries: Int = 3
    ): HubHttpResponse? {
        val hdrs = headers ?: auth.getHeaders()
        var backoff = 1.0
        var lastResp: HubHttpResponse? = null
        var attempt = 0
        while (attempt < maxRetries) {
            val lastAttempt = attempt >= maxRetries - 1
            var wait = backoff
            val resp = HubHttp.get(
                url, timeoutSec = timeoutSec.toInt(), headers = hdrs,
                params = params, followRedirects = true
            )
            if (resp == null) {
                if (lastAttempt) return null
            } else {
                lastResp = resp
                if (resp.statusCode == 200) return resp
                val sent = hdrs["Authorization"] ?: ""
                if (resp.statusCode == 401 && sent.isNotEmpty()) {
                    // Kharab credential: agle credential se, phir anonymous।
                    auth.reject(sent.substringAfter(' '))
                    val retry = LinkedHashMap<String, String>()
                    for ((k, v) in hdrs) if (k != "Authorization") retry[k] = v
                    val fresh = auth.getHeaders()
                    if (fresh.containsKey("Authorization")) retry["Authorization"] = fresh.getValue("Authorization")
                    return githubGet(url, params, retry, timeoutSec, maxRetries)
                }
                if (resp.statusCode == 403 || resp.statusCode == 429) {
                    val limited = hubIsRateLimitResponse(resp)
                    if (!limited || lastAttempt) {
                        if (limited) {
                            isRateLimited = true
                        }
                        return resp
                    }
                    val retryAfter = hubParseRetryAfterSeconds(resp.headers)
                    val reset = resp.header("X-RateLimit-Reset") ?: ""
                    if (retryAfter != null) {
                        wait = minOf(retryAfter, 60.0)
                    } else if (reset.isNotEmpty() && reset.all { it.isDigit() }) {
                        val delta = reset.toDouble() - (System.currentTimeMillis() / 1000.0)
                        if (delta > 0 && delta <= 60.0) wait = delta
                    }
                } else if (resp.statusCode !in 500..599 || lastAttempt) {
                    return resp
                }
            }
            try {
                Thread.sleep((wait * 1000).toLong())
            } catch (e: InterruptedException) {
                return lastResp
            }
            backoff = minOf(backoff * 2, 30.0)
            attempt++
        }
        return lastResp
    }

    /** `<skill_name>/SKILL.md` poore tree me dhundo (ek API call); poora identifier ya null। */
    internal fun findSkillInRepoTree(repo: String, skillName: String): String? {
        val cached = getRepoTree(repo) ?: return null
        val suffix = "/$skillName/SKILL.md"
        val skillDirs = ArrayList<String>()
        for (entry in cached.second) {
            val path = entry.str("path")
            if (entry.str("type") != "blob" || entry.str("mode") == "120000" ||
                !"/$path".endsWith("/SKILL.md")
            ) {
                continue
            }
            if (path.endsWith(suffix) || path == suffix.substring(1)) {
                return "$repo/${path.dropLast("/SKILL.md".length)}"
            }
            skillDirs.add(path.dropLast("SKILL.md".length).trimEnd('/'))
        }
        // Akele generic dir wali repo (skills/SKILL.md) hi yaha girti hai।
        return if (skillDirs == listOf("skills") || skillDirs == listOf(".agents/skills") ||
            skillDirs == listOf(".claude/skills")
        ) {
            "$repo/${skillDirs[0]}"
        } else {
            null
        }
    }

    /** Single-skill repo jiska SKILL.md repo ROOT par ho — identifier `owner/repo/`। */
    internal fun findRepoRootSkill(repo: String): String? {
        val tree = getRepoTree(repo) ?: return null
        val skillMds = tree.second
            .filter {
                it.str("type") == "blob" && it.str("mode") != "120000" &&
                    (it.str("path") == "SKILL.md" || it.str("path").endsWith("/SKILL.md"))
            }
            .map { it.str("path") }
        return if (skillMds == listOf("SKILL.md")) "$repo/" else null
    }

    /** Ek text file GitHub se (miss ya non-UTF-8 par null)। */
    internal fun fetchFileContent(repo: String, path: String, ref: String? = null): String? {
        val bytes = fetchFileBytes(repo, path, ref) ?: return null
        return try {
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    /** Exact file bytes। `ref` tree SHA par pin karta hai (TOCTOU); null = purana unpinned vyavhaar। */
    internal fun fetchFileBytes(repo: String, path: String, ref: String? = null): ByteArray? {
        val encoded = java.net.URLEncoder.encode(path, "UTF-8")
            .replace("+", "%20").replace("%2F", "/")
        val headers = LinkedHashMap<String, String>()
        headers.putAll(auth.getHeaders())
        headers["Accept"] = "application/vnd.github.v3.raw"
        val resp = githubGet(
            "$API/$repo/contents/$encoded",
            params = if (ref != null) mapOf("ref" to ref) else null,
            headers = headers
        )
        return if (resp != null && resp.statusCode == 200) resp.body else null
    }

    /** Repo-root `skills.sh.json` groupings `{skill_name: title}` me samekti hui; na ho toh null। */
    internal fun getSkillshGroupings(repo: String): Map<String, String>? {
        if (!skillshGroupings.containsKey(repo)) {
            val content = fetchFileContent(repo, "skills.sh.json")
            skillshGroupings[repo] = if (content != null) hubParseSkillshGroupings(content) else null
        }
        return skillshGroupings[repo]
    }

}

/** `{"groupings": [{"title", "skills": [...]}]}` ko samekto; kaam ka na ho toh null। */
internal fun hubParseSkillshGroupings(content: String): Map<String, String>? {
    val data = try {
        hubJson.parseToJsonElement(content)
    } catch (e: Exception) {
        return null
    }
    val obj = data as? JsonObject ?: return null
    val groupings = obj["groupings"] as? JsonArray ?: return null
    val mapping = LinkedHashMap<String, String>()
    for (group in groupings) {
        val g = group as? JsonObject ?: continue
        val title = g.str("title")
        val members = g["skills"] as? JsonArray ?: continue
        if (title.isEmpty()) continue
        for (member in members) {
            val m = (member as? JsonPrimitive)?.contentOrNull ?: continue
            if (m.isNotEmpty()) mapping.putIfAbsent(m, title)
        }
    }
    return mapping
}
