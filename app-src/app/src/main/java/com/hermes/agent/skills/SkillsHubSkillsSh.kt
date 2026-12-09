package com.hermes.agent.skills

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Skills Hub ka skills.sh adapter — asal
 * `tools/skills_hub_skillssh.py` ka Kotlin roop: khoj skills.sh
 * se, content asal GitHub repo se।
 */

internal fun hubStripHtml(value: String): String =
    value.replace(Regex("<[^>]+>"), "")

class SkillsShSource(
    private val state: SkillsHubState,
    val auth: GitHubAuth
) : SkillSource() {

    override val sourceId: String = "skills-sh"

    val github: GitHubSource = GitHubSource(state, auth)

    companion object {
        const val BASE_URL = "https://skills.sh"
        const val SEARCH_URL = "$BASE_URL/api/search"
        const val SITEMAP_INDEX_URL = "https://www.skills.sh/sitemap.xml"

        private val SITEMAP_HEADERS = mapOf("Accept-Encoding" to "gzip")
        private val SITEMAP_LOC_RE = Regex("<loc>([^<]+)</loc>", RegexOption.IGNORE_CASE)
        private val SITEMAP_SKILL_RE = Regex(
            """^https?://(?:www\.)?skills\.sh/(?<owner>[^/]+)/(?<repo>[^/]+)/(?<skill>[^/]+)/?$""",
            RegexOption.IGNORE_CASE
        )
        private val SKILL_LINK_RE = Regex(
            """href=["']/(?<id>(?!agents/|_next/|api/)[^"'/]+/[^"'/]+/[^"'/]+)["']"""
        )
        private val INSTALL_CMD_RE = Regex(
            """npx\s+skills\s+add\s+(?<repo>https?://github\.com/[^\s<]+|[^\s<]+)(?:\s+--skill\s+(?<skill>[^\s<]+))?""",
            RegexOption.IGNORE_CASE
        )
        private val PAGE_H1_RE = Regex(
            """<h1[^>]*>(?<title>.*?)</h1>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val PROSE_H1_RE = Regex(
            """<div[^>]*class=["'][^"']*prose[^"']*["'][^>]*>.*?<h1[^>]*>(?<title>.*?)</h1>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val PROSE_P_RE = Regex(
            """<div[^>]*class=["'][^"']*prose[^"']*["'][^>]*>.*?<p[^>]*>(?<body>.*?)</p>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val WEEKLY_INSTALLS_RE = Regex(
            """Weekly Installs.*?children\\":\\"(?<count>[0-9.,Kk]+)\\"""",
            RegexOption.DOT_MATCHES_ALL
        )
        private val ID_PREFIX_ALIASES = listOf("skills-sh/", "skills.sh/", "skils-sh/", "skils.sh/")
        private val STANDARD_BASE_PATHS = listOf("skills/", ".agents/skills/", ".claude/skills/")
    }

    override fun trustLevelFor(identifier: String): String =
        github.trustLevelFor(normalizeIdentifier(identifier))

    private fun meta(
        canonical: String, name: String, description: String, path: String,
        extra: JsonObject = buildJsonObject { }
    ): SkillMeta = SkillMeta(
        name = name, description = description, source = "skills.sh",
        identifier = wrapIdentifier(canonical),
        trustLevel = github.trustLevelFor(canonical),
        repo = canonical.split("/", limit = 3).take(2).joinToString("/"),
        path = path, extra = extra
    )

    private fun urlsFor(canonical: String, repo: String): JsonObject = buildJsonObject {
        put("detail_url", JsonPrimitive("$BASE_URL/$canonical"))
        put("repo_url", JsonPrimitive("https://github.com/$repo"))
    }

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) {
                return@withContext sitemapCatalog(limit)
            }
            val cacheKey = "skills_sh_search_${hubMd5Hex("$query|$limit")}"
            state.cachedMetas(cacheKey)?.let { return@withContext it.take(limit) }
            val data = HubHttp.getJson(SEARCH_URL, params = mapOf("q" to query, "limit" to limit.toString()))
                ?: return@withContext emptyList()
            val items = ((data as? JsonObject)?.get("skills") as? JsonArray)
                ?.mapNotNull { it as? JsonObject } ?: return@withContext emptyList()
            val results = items.take(limit).mapNotNull { metaFromSearchItem(it) }
            state.cacheMetas(cacheKey, results)
            results
        }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val canonical = normalizeIdentifier(identifier)
        val detail = fetchDetailPage(canonical)

        fun relabel(githubId: String?): SkillBundle? {
            if (githubId == null) return null
            val bundle = github.fetchBlockingForHub(githubId) ?: return null
            bundle.source = "skills.sh"
            bundle.identifier = wrapIdentifier(canonical)
            if (bundle.name == "skills") {
                bundle.name = canonical.trimEnd('/').substringAfterLast('/')
            }
            val merged = JsonObject(bundle.metadata + detailToMetadata(canonical, detail))
            return SkillBundle(
                name = bundle.name, files = bundle.files, source = bundle.source,
                identifier = bundle.identifier, trustLevel = bundle.trustLevel, metadata = merged
            )
        }

        for (candidate in candidateIdentifiers(canonical)) {
            val bundle = relabel(candidate)
            if (bundle != null) return@withContext bundle
        }
        relabel(discoverIdentifier(canonical, detail))
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        val canonical = normalizeIdentifier(identifier)
        val detail = fetchDetailPage(canonical)
        val meta = resolveGithubMeta(canonical, detail) ?: return@withContext null
        finalizeInspectMeta(meta, canonical, detail)
    }

    // ---------------------------------------------------------------
    // Sitemap catalog
    // ---------------------------------------------------------------

    internal fun sitemapCatalog(limit: Int): List<SkillMeta> {
        val cacheKey = "skills_sh_sitemap_v1"
        state.cachedMetas(cacheKey)?.let {
            return if (limit > 0) it.take(limit) else it
        }

        fun xml(url: String, timeout: Int): String? {
            val resp = HubHttp.guardedGet(url, timeoutSec = timeout, headers = SITEMAP_HEADERS)
            return if (resp != null && resp.statusCode == 200) resp.text() else null
        }

        val indexXml = xml(SITEMAP_INDEX_URL, 20)
        val skillSitemapUrls = SITEMAP_LOC_RE.findAll(indexXml ?: "")
            .map { it.groupValues[1].trim() }
            .filter { "sitemap-skills" in it }
            .toList()
        if (skillSitemapUrls.isEmpty()) return featuredSkills(limit)

        val seen = HashSet<String>()
        val results = ArrayList<SkillMeta>()
        var partial = false
        for (sitemapUrl in skillSitemapUrls) {
            var shardXml: String? = null
            var attempt = 1
            while (attempt <= SkillSource.CATALOG_PAGE_RETRIES) {
                shardXml = xml(sitemapUrl, 30)
                if (shardXml != null || attempt == SkillSource.CATALOG_PAGE_RETRIES) break
                try {
                    Thread.sleep(minOf(1 shl attempt, 8) * 1000L)
                } catch (e: InterruptedException) {
                    break
                }
                attempt++
            }
            if (shardXml == null) {
                partial = true
                continue
            }
            for (locMatch in SITEMAP_LOC_RE.findAll(shardXml)) {
                val m = SITEMAP_SKILL_RE.matchEntire(locMatch.groupValues[1].trim()) ?: continue
                val repo = "${m.groups["owner"]!!.value}/${m.groups["repo"]!!.value}"
                val skill = m.groups["skill"]!!.value
                val canonical = "$repo/$skill"
                if (seen.add(canonical)) {
                    results.add(
                        meta(canonical, name = skill,
                            description = "Indexed by skills.sh from $repo",
                            path = skill, extra = urlsFor(canonical, repo))
                    )
                }
            }
        }
        if (results.isEmpty()) return featuredSkills(limit)
        if (!partial) state.cacheMetas(cacheKey, results)
        return if (limit > 0) results.take(limit) else results
    }

    private fun featuredSkills(limit: Int): List<SkillMeta> {
        val cacheKey = "skills_sh_featured"
        state.cachedMetas(cacheKey)?.let { return it.take(limit) }
        val html = HubHttp.getText(BASE_URL) ?: return emptyList()
        val seen = HashSet<String>()
        val results = ArrayList<SkillMeta>()
        for (match in SKILL_LINK_RE.findAll(html)) {
            val canonical = match.groups["id"]!!.value
            val split = if (canonical in seen) null else hubSplitRepoId(canonical)
            seen.add(canonical)
            if (split == null) continue
            val (repo, skillPath) = split
            results.add(
                meta(canonical, name = skillPath.substringAfterLast('/'),
                    description = "Featured on skills.sh from $repo", path = skillPath)
            )
            if (results.size >= limit) break
        }
        state.cacheMetas(cacheKey, results)
        return results
    }

    // ---------------------------------------------------------------
    // Search item + detail page
    // ---------------------------------------------------------------

    private fun metaFromSearchItem(item: JsonObject): SkillMeta? {
        var canonical = item.strOrNull("id")
        val repoRaw = item.strOrNull("source")
        val skillId = item.strOrNull("skillId")
        if (canonical == null || canonical.count { it == '/' } < 2) {
            if (repoRaw == null || skillId == null) return null
            canonical = "$repoRaw/$skillId"
        }
        val split = hubSplitRepoId(canonical) ?: return null
        val (repo, skillPath) = split
        val installs = (item["installs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val installsLabel = if (installs != null) {
            " · %,d installs".format(installs)
        } else {
            ""
        }
        val extra = JsonObject(
            urlsFor(canonical, repo) + mapOf("installs" to (item["installs"] ?: JsonPrimitive(0)))
        )
        return meta(
            canonical,
            name = item.str("name").ifEmpty { skillPath.substringAfterLast('/') },
            description = "Indexed by skills.sh from $repo$installsLabel",
            path = skillPath, extra = extra
        )
    }

    internal fun fetchDetailPage(identifier: String): JsonObject? {
        val key = "skills_sh_detail_${hubMd5Hex(identifier)}"
        val cached = state.memoJson(
            key,
            compute = {
                val html = HubHttp.getText("$BASE_URL/$identifier") ?: return@memoJson null
                parseDetailPage(identifier, html)
            },
            valid = { c -> c is JsonObject }
        )
        return cached as? JsonObject
    }

    internal fun parseDetailPage(identifier: String, html: String): JsonObject? {
        val split = hubSplitRepoId(identifier) ?: return null
        var repo = split.first
        var installSkill = split.second
        var installCommand: String? = null
        val installMatch = INSTALL_CMD_RE.find(html)
        if (installMatch != null) {
            installCommand = installMatch.value.trim()
            installSkill = (installMatch.groups["skill"]?.value ?: installSkill).trim()
            repo = extractRepoSlug((installMatch.groups["repo"]?.value ?: "").trim()) ?: repo
        }
        return buildJsonObject {
            put("repo", JsonPrimitive(repo))
            put("install_skill", JsonPrimitive(installSkill))
            extractFirstMatch(PAGE_H1_RE, html)?.let { put("page_title", JsonPrimitive(it)) }
            extractFirstMatch(PROSE_H1_RE, html)?.let { put("body_title", JsonPrimitive(it)) }
            extractFirstMatch(PROSE_P_RE, html)?.let { put("body_summary", JsonPrimitive(it)) }
            extractWeeklyInstalls(html)?.let { put("weekly_installs", JsonPrimitive(it)) }
            installCommand?.let { put("install_command", JsonPrimitive(it)) }
            put("detail_url", JsonPrimitive("$BASE_URL/$identifier"))
            put("repo_url", JsonPrimitive("https://github.com/$repo"))
            val audits = extractSecurityAudits(html)
            if (audits.isNotEmpty()) {
                put("security_audits", buildJsonObject {
                    for ((k, v) in audits) put(k, JsonPrimitive(v))
                })
            }
        }
    }

    // ---------------------------------------------------------------
    // Discovery
    // ---------------------------------------------------------------

    internal fun discoverIdentifier(identifier: String, detail: JsonObject? = null): String? {
        val split = hubSplitRepoId(identifier) ?: return null
        val defaultRepo = split.first
        val skillPath = split.second
        val repo = detail?.str("repo")?.ifEmpty { defaultRepo } ?: defaultRepo
        val skillToken = skillPath.substringAfterLast('/')
        val tokens = ArrayList<String>()
        tokens.add(skillToken)
        if (detail != null) {
            for (k in listOf("install_skill", "page_title", "body_title")) {
                tokens.add(detail.str(k))
            }
        }

        fun matchIn(basePath: String): String? {
            val skills = try {
                github.listSkillsInRepo(repo, basePath)
            } catch (e: Exception) {
                return null
            }
            return skills.firstOrNull { matchesSkillTokens(it, tokens) }?.identifier
        }

        var found: String? = null
        for (base in STANDARD_BASE_PATHS) {
            found = matchIn(base)
            if (found != null) break
        }
        if (found == null) found = github.findSkillInRepoTree(repo, skillToken)
        if (found == null) found = github.findRepoRootSkill(repo)
        if (found != null) return found

        // Fallback: repo root ke dirs scan karo।
        try {
            val entries = HubHttp.getJson(
                "https://api.github.com/repos/$repo/contents/",
                headers = github.auth.getHeaders(), timeoutSec = 15, followRedirects = true
            ) as? JsonArray
            if (entries != null) {
                for (entryEl in entries) {
                    val entry = entryEl as? JsonObject ?: continue
                    if (entry.str("type") != "dir") continue
                    val dirName = entry.str("name")
                    if (dirName.startsWith(".") || dirName.startsWith("_") ||
                        dirName in setOf("skills", ".agents", ".claude")
                    ) {
                        continue
                    }
                    val meta = github.inspectBlocking("$repo/$dirName/$skillToken")
                    if (meta != null) return meta.identifier
                    val inner = matchIn("$dirName/")
                    if (inner != null) return inner
                }
            }
        } catch (e: Exception) {
            // best-effort (asal bhi pass karta hai)
        }
        return null
    }

    private fun resolveGithubMeta(identifier: String, detail: JsonObject? = null): SkillMeta? {
        for (candidate in candidateIdentifiers(identifier)) {
            val meta = github.inspectBlocking(candidate)
            if (meta != null) return meta
        }
        val resolved = discoverIdentifier(identifier, detail)
        return if (resolved != null) github.inspectBlocking(resolved) else null
    }

    private fun finalizeInspectMeta(meta: SkillMeta, canonical: String, detail: JsonObject?): SkillMeta {
        var description = meta.description
        if (detail != null) {
            val bodySummary = detail.strOrNull("body_summary")
            val weeklyInstalls = detail.strOrNull("weekly_installs")
            if (!bodySummary.isNullOrEmpty()) {
                description = bodySummary
            } else if (description.isNotEmpty() && !weeklyInstalls.isNullOrEmpty()) {
                description = "$description · $weeklyInstalls weekly installs on skills.sh"
            }
        }
        val mergedExtra = JsonObject(meta.extra + detailToMetadata(canonical, detail))
        return meta.copy(
            source = "skills.sh", identifier = wrapIdentifier(canonical),
            trustLevel = trustLevelFor(canonical), description = description, extra = mergedExtra
        )
    }

    // Sahayak functions (asal ke module-level helpers) — instance
    // methods ke roop me; companion ek hi rakha gaya hai upar।
    fun matchesSkillTokens(meta: SkillMeta, skillTokens: List<String>): Boolean {
            val candidates = HashSet<String>()
            candidates.addAll(tokenVariants(meta.name))
            candidates.addAll(tokenVariants(meta.path))
            val tail = if (meta.identifier.isNotEmpty()) {
                meta.identifier.split("/", limit = 3).getOrNull(2)
            } else {
                null
            }
            candidates.addAll(tokenVariants(tail))
            return skillTokens.any { tokenVariants(it).intersect(candidates).isNotEmpty() }
        }

        fun tokenVariants(value: String?): Set<String> {
            if (value.isNullOrEmpty()) return emptySet()
            val plain = hubStripHtml(value).trim().trim('/').lowercase()
            if (plain.isEmpty()) return emptySet()
            val base = plain.substringAfterLast('/')
            val sanitized = plain.replace(Regex("[^a-z0-9/_-]+"), "-").trim('-')
            val tail = base.removePrefix("@")
            val variants = setOf(
                plain, plain.replace('_', '-'), plain.replace('/', '-'), base,
                base.replace('_', '-'), sanitized, sanitized.replace('/', '-'),
                sanitized.substringAfterLast('/'), tail, tail.replace('_', '-')
            )
            return variants.filter { it.isNotEmpty() }.toSet()
        }

        fun extractRepoSlug(repoValue: String): String? {
            val parts = repoValue.trim()
                .removePrefix("https://github.com/").trim('/').split('/')
            return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else null
        }

        fun extractFirstMatch(pattern: Regex, text: String): String? {
            val match = pattern.find(text) ?: return null
            val value = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return null
            return hubStripHtml(value).trim().ifEmpty { null }
        }

        fun extractWeeklyInstalls(html: String): String? {
            val match = WEEKLY_INSTALLS_RE.find(html) ?: return null
            return match.groups["count"]?.value
        }

        fun extractSecurityAudits(html: String): Map<String, String> {
            val audits = LinkedHashMap<String, String>()
            for (audit in listOf("agent-trust-hub", "socket", "snyk")) {
                val idx = html.indexOf("/security/$audit")
                val match = if (idx != -1) {
                    Regex("(Pass|Warn|Fail)", RegexOption.IGNORE_CASE)
                        .find(html.substring(idx, minOf(idx + 500, html.length)))
                } else {
                    null
                }
                if (match != null) {
                    val raw = match.groupValues[1]
                    audits[audit] = raw.substring(0, 1).uppercase() + raw.substring(1).lowercase()
                }
            }
            return audits
        }

        fun normalizeIdentifier(identifier: String): String {
            for (p in ID_PREFIX_ALIASES) {
                if (identifier.startsWith(p)) return identifier.substring(p.length)
            }
            return identifier
        }

        fun candidateIdentifiers(identifier: String): List<String> {
            val split = hubSplitRepoId(identifier) ?: return listOf(identifier)
            val repo = split.first
            val path = split.second.trimStart('/')
            val out = ArrayList<String>()
            out.add("$repo/$path")
            for (b in STANDARD_BASE_PATHS) out.add("$repo/$b$path")
            return out.distinct()
        }

        fun wrapIdentifier(identifier: String): String = "skills-sh/$identifier"

    private fun detailToMetadata(canonical: String, detail: JsonObject?): Map<String, kotlinx.serialization.json.JsonElement> {
        val metadata = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        metadata["detail_url"] = JsonPrimitive("$BASE_URL/$canonical")
        val parts = canonical.split("/", limit = 3)
        if (parts.size >= 2) {
            metadata["repo_url"] = JsonPrimitive("https://github.com/${parts[0]}/${parts[1]}")
        }
        if (detail != null) {
            for (key in listOf("weekly_installs", "install_command", "repo_url", "detail_url", "security_audits")) {
                val v = detail[key]
                if (v != null && v !is kotlinx.serialization.json.JsonNull) {
                    val keep = when (v) {
                        is JsonPrimitive -> v.contentOrNull?.isNotEmpty() == true
                        else -> true
                    }
                    if (keep) metadata[key] = v
                }
            }
        }
        return metadata
    }
}
