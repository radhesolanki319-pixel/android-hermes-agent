package com.hermes.agent.skills

import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Skills Hub ke baaki adapters — asal `tools/skills_hub_sources.py`
 * ka Kotlin roop: well-known endpoints, direct URL, LobeHub aur
 * browse.sh। Saare network raaste guarded HTTP se jate hain
 * (asal GuardedFetchMixin)।
 */

// ---------------------------------------------------------------------------
// Well-known Agent Skills endpoint
// ---------------------------------------------------------------------------

class WellKnownSkillSource(private val state: SkillsHubState) : SkillSource() {

    override val sourceId: String = "well-known"

    companion object {
        const val BASE_PATH = "/.well-known/skills"

        fun wrapIdentifier(baseUrl: String, skillName: String): String =
            "well-known:${baseUrl.trimEnd('/')}/$skillName"
    }

    private fun meta(
        parsed: Map<String, String>, skillName: String, description: String,
        files: List<String>, extraEndpoint: String? = null
    ): SkillMeta {
        val extra = buildJsonObject {
            put("index_url", JsonPrimitive(parsed.getValue("index_url")))
            put("base_url", JsonPrimitive(parsed.getValue("base_url")))
            put("files", JsonArray(files.map { JsonPrimitive(it) }))
            if (extraEndpoint != null) put("endpoint", JsonPrimitive(extraEndpoint))
        }
        return SkillMeta(
            name = skillName, description = description, source = "well-known",
            identifier = wrapIdentifier(parsed.getValue("base_url"), skillName),
            trustLevel = "community", path = skillName, extra = extra
        )
    }

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            val indexUrl = queryToIndexUrl(query) ?: return@withContext emptyList()
            val parsed = parseIndex(indexUrl) ?: return@withContext emptyList()
            val results = ArrayList<SkillMeta>()
            val skills = parsed["skills"] as? List<*>
                ?: return@withContext emptyList()
            for (entry in skills.take(limit)) {
                val e = entry as? Map<*, *> ?: continue
                val name = e["name"] as? String ?: continue
                if (name.isEmpty()) continue
                @Suppress("UNCHECKED_CAST")
                val filesRaw = e["files"] as? List<String>
                results.add(
                    meta(parsedStrs(parsed), name, (e["description"] as? String) ?: "",
                        filesRaw ?: listOf("SKILL.md"))
                )
            }
            results
        }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        val parsed = parseIdentifier(identifier) ?: return@withContext null
        val entry = indexEntry(parsed.getValue("index_url"), parsed.getValue("skill_name"))
            ?: return@withContext null
        val skillMd = HubHttp.guardedText("${parsed.getValue("skill_url")}/SKILL.md")
            ?: return@withContext null
        val fm = hubParseFrontmatter(skillMd)
        @Suppress("UNCHECKED_CAST")
        val files = (entry["files"] as? List<String>) ?: listOf("SKILL.md")
        meta(
            parsed,
            (fm["name"] as? String) ?: parsed.getValue("skill_name"),
            (fm["description"] as? String) ?: (entry["description"] as? String) ?: "",
            files,
            extraEndpoint = parsed.getValue("skill_url")
        )
    }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val parsed = parseIdentifier(identifier) ?: return@withContext null
        val skillName = try {
            hubValidateSkillName(parsed.getValue("skill_name"))
        } catch (e: IllegalArgumentException) {
            return@withContext null
        }
        val entry = indexEntry(parsed.getValue("index_url"), parsed.getValue("skill_name"))
            ?: return@withContext null
        @Suppress("UNCHECKED_CAST")
        var files = (entry["files"] as? List<String>) ?: listOf("SKILL.md")
        if (files.isEmpty()) files = listOf("SKILL.md")
        val downloaded = LinkedHashMap<String, ByteArray>()
        for (relPath in files) {
            val safeRelPath = try {
                hubValidateBundleRelPath(relPath)
            } catch (e: IllegalArgumentException) {
                return@withContext null
            }
            val text = HubHttp.guardedText("${parsed.getValue("skill_url")}/$safeRelPath")
                ?: return@withContext null
            downloaded[safeRelPath] = text.toByteArray(Charsets.UTF_8)
        }
        if ("SKILL.md" !in downloaded) return@withContext null
        SkillBundle(
            name = skillName, files = downloaded, source = "well-known",
            identifier = wrapIdentifier(parsed.getValue("base_url"), skillName),
            trustLevel = "community",
            metadata = buildJsonObject {
                put("index_url", JsonPrimitive(parsed.getValue("index_url")))
                put("base_url", JsonPrimitive(parsed.getValue("base_url")))
                put("endpoint", JsonPrimitive(parsed.getValue("skill_url")))
                put("files", JsonArray(files.map { JsonPrimitive(it) }))
            }
        )
    }

    private fun parsedStrs(parsed: Map<String, Any>): Map<String, String> = mapOf(
        "index_url" to (parsed["index_url"] as String),
        "base_url" to (parsed["base_url"] as String)
    )

    internal fun queryToIndexUrl(query: String): String? {
        val q = query.trim()
        if (!q.startsWith("http://") && !q.startsWith("https://")) return null
        if (q.endsWith("/index.json")) return q
        if ("$BASE_PATH/" in q) return q.substringBefore("$BASE_PATH/") + "$BASE_PATH/index.json"
        return q.trimEnd('/') + "$BASE_PATH/index.json"
    }

    internal fun parseIdentifier(identifier: String): Map<String, String>? {
        val raw = identifier.removePrefix("well-known:")
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) return null
        val uri = try {
            URI(raw)
        } catch (e: Exception) {
            return null
        }
        val clean = raw.substringBefore('#')
        val fragment = uri.fragment ?: ""
        val baseUrl: String
        val skillName: String
        val skillUrl: String
        if (clean.endsWith("/index.json")) {
            if (fragment.isEmpty()) return null
            baseUrl = clean.dropLast("/index.json".length)
            skillName = fragment
            skillUrl = "$baseUrl/$skillName"
        } else {
            skillUrl = if (clean.endsWith("/SKILL.md")) {
                clean.dropLast("/SKILL.md".length)
            } else {
                clean.trimEnd('/')
            }
            if ("$BASE_PATH/" !in skillUrl) return null
            baseUrl = skillUrl.substringBeforeLast('/')
            skillName = skillUrl.substringAfterLast('/')
        }
        return mapOf(
            "index_url" to "$baseUrl/index.json", "base_url" to baseUrl,
            "skill_name" to skillName, "skill_url" to skillUrl
        )
    }

    private fun parseIndex(indexUrl: String): Map<String, Any>? {
        val key = "well_known_index_${hubMd5Hex(indexUrl)}"
        val data = state.memoJson(
            key,
            compute = {
                val resp = HubHttp.guardedGet(indexUrl, timeoutSec = 20)
                if (resp == null || resp.statusCode != 200) {
                    null
                } else {
                    val parsedJson = resp.jsonOrNull() as? JsonObject
                    val skills = parsedJson?.get("skills") as? JsonArray
                    if (parsedJson == null || skills == null) {
                        null
                    } else {
                        buildJsonObject {
                            put("index_url", JsonPrimitive(indexUrl))
                            put("base_url", JsonPrimitive(indexUrl.dropLast("/index.json".length)))
                            put("skills", skills)
                        }
                    }
                }
            },
            valid = { c ->
                c is JsonObject && (c["skills"] is JsonArray)
            }
        ) ?: return null
        val obj = data as JsonObject
        val skillsList = (obj["skills"] as JsonArray).map { el ->
            val o = el as? JsonObject ?: return@map emptyMap<String, Any>()
            val m = LinkedHashMap<String, Any>()
            m["name"] = o.str("name")
            m["description"] = o.str("description")
            val filesArr = o["files"] as? JsonArray
            if (filesArr != null) {
                m["files"] = filesArr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            }
            m
        }
        return mapOf(
            "index_url" to obj.str("index_url"), "base_url" to obj.str("base_url"),
            "skills" to skillsList
        )
    }

    private fun indexEntry(indexUrl: String, skillName: String): Map<String, Any>? {
        val parsed = parseIndex(indexUrl) ?: return null
        @Suppress("UNCHECKED_CAST")
        val skills = parsed["skills"] as? List<Map<String, Any>> ?: return null
        return skills.firstOrNull { it["name"] == skillName }
    }

}

// ---------------------------------------------------------------------------
// Direct URL
// ---------------------------------------------------------------------------

class UrlSource : SkillSource() {

    override val sourceId: String = "url"

    companion object {
        private val VALID_NAME_RE = Regex("""^[a-z][a-z0-9_-]*$""")

        fun isValidSkillName(name: String?): Boolean {
            if (name == null) return false
            val candidate = name.trim().lowercase()
            return candidate.isNotEmpty() &&
                candidate !in setOf("skill", "readme", "index", "unnamed-skill") &&
                VALID_NAME_RE.matches(candidate)
        }

        /** Frontmatter `name:` jab valid ho, warna URL-slug ummeedvaar; kuch na mile toh null। */
        fun resolveSkillName(fm: Map<String, Any>, url: String): String? {
            val fmName = fm["name"] as? String
            if (fmName != null && isValidSkillName(fmName)) return fmName.trim()
            val path = try {
                URI(url).path ?: ""
            } catch (e: Exception) {
                return null
            }
            val parts = path.split('/').filter { it.isNotEmpty() }
            if (parts.size >= 2 && parts.last().equals("skill.md", ignoreCase = true) &&
                isValidSkillName(parts[parts.size - 2])
            ) {
                return parts[parts.size - 2]
            }
            val candidate = if (parts.isNotEmpty()) {
                parts.last().replace(Regex("""\.md$""", RegexOption.IGNORE_CASE), "")
            } else {
                ""
            }
            return if (isValidSkillName(candidate)) candidate else null
        }
    }

    override suspend fun search(query: String, limit: Int): List<SkillMeta> = emptyList()

    /** Bare HTTP(S) `.md` URL ka daava; wrapped identifiers aur well-known URL dusro ke liye। */
    internal fun matches(identifier: String): Boolean {
        val ident = identifier.trim()
        if ((!ident.lowercase().startsWith("http://") && !ident.lowercase().startsWith("https://")) ||
            "/.well-known/skills/" in ident || ident.trimEnd('/').endsWith("/index.json")
        ) {
            return false
        }
        return try {
            (URI(ident).path ?: "").lowercase().endsWith(".md")
        } catch (e: Exception) {
            false
        }
    }

    private class Loaded(val url: String, val text: String, val fm: Map<String, Any>, val name: String?)

    private fun load(identifier: String): Loaded? {
        if (!matches(identifier)) return null
        val url = identifier.trim()
        val text = HubHttp.guardedText(url) ?: return null
        val fm = hubParseFrontmatter(text)
        return Loaded(url, text, fm, resolveSkillName(fm, url))
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        val loaded = load(identifier) ?: return@withContext null
        SkillMeta(
            name = loaded.name ?: "",
            description = (loaded.fm["description"] as? String) ?: "",
            source = "url", identifier = loaded.url, trustLevel = "community",
            path = loaded.name ?: "",
            tags = hubHermesTags(loaded.fm),
            extra = buildJsonObject {
                put("url", JsonPrimitive(loaded.url))
                put("awaiting_name", JsonPrimitive(loaded.name == null))
            }
        )
    }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val loaded = load(identifier) ?: return@withContext null
        val referenced = HubSupportPaths.referencedSupportPaths(loaded.text)
            ?: return@withContext null
        val files = LinkedHashMap<String, ByteArray>()
        files["SKILL.md"] = loaded.text.toByteArray(Charsets.UTF_8)
        val baseUrl = loaded.url.substringBeforeLast('/') + "/"
        val baseHost = try {
            URI(loaded.url).host
        } catch (e: Exception) {
            null
        }
        for (relPath in referenced.sorted()) {
            val supportUri = try {
                URI(baseUrl).resolve(percentEncodePath(relPath))
            } catch (e: Exception) {
                return@withContext null
            }
            if (supportUri.host != baseHost) return@withContext null
            val content = HubHttp.guardedBytes(supportUri.toString())
            if (content == null) {
                // 404 wali support file poori install nahi duboti (asal bhi skip karta hai)।
                continue
            }
            files[relPath] = content
        }
        var skillName = ""
        if (loaded.name != null) {
            skillName = try {
                hubValidateSkillName(loaded.name)
            } catch (e: IllegalArgumentException) {
                return@withContext null
            }
        }
        SkillBundle(
            name = skillName, files = files, source = "url", identifier = loaded.url,
            trustLevel = "community",
            metadata = buildJsonObject {
                put("url", JsonPrimitive(loaded.url))
                put("source_url", JsonPrimitive(loaded.url))
                put("awaiting_name", JsonPrimitive(skillName.isEmpty()))
            }
        )
    }

    private fun percentEncodePath(path: String): String {
        val sb = StringBuilder()
        for (c in path) {
            if (c.isLetterOrDigit() || c in "/._~-") {
                sb.append(c)
            } else {
                for (b in c.toString().toByteArray(Charsets.UTF_8)) {
                    sb.append('%').append("%02X".format(b))
                }
            }
        }
        return sb.toString()
    }
}

// ---------------------------------------------------------------------------
// LobeHub
// ---------------------------------------------------------------------------

class LobeHubSource(private val state: SkillsHubState) : SkillSource() {

    override val sourceId: String = "lobehub"

    companion object {
        const val INDEX_URL = "https://chat-agents.lobehub.com/index.json"
    }

    private fun agents(): List<JsonObject>? {
        val index = fetchIndex() ?: return null
        val arr = when (index) {
            is JsonObject -> (index["agents"] as? JsonArray)
            is JsonArray -> index
            else -> null
        } ?: return null
        return arr.mapNotNull { it as? JsonObject }
    }

    private fun agentId(identifier: String): String =
        if (identifier.startsWith("lobehub/")) identifier.substringAfter('/') else identifier

    private fun agentMeta(agent: JsonObject, name: String, description: String): SkillMeta {
        val meta = (agent["meta"] as? JsonObject) ?: agent
        val tagsArr = meta["tags"] as? JsonArray
        return SkillMeta(
            name = name, description = description, source = "lobehub",
            identifier = "lobehub/$name", trustLevel = "community",
            tags = tagsArr?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
        )
    }

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            val all = agents() ?: return@withContext emptyList()
            hubFirstMatching(
                query.lowercase(), all,
                fieldsOf = { agent ->
                    val meta = (agent["meta"] as? JsonObject) ?: agent
                    val tags = (meta["tags"] as? JsonArray)?.mapNotNull {
                        (it as? JsonPrimitive)?.contentOrNull
                    } ?: emptyList()
                    listOf(
                        meta.str("title").ifEmpty { agent.str("identifier") },
                        meta.str("description"), tags
                    )
                },
                toMeta = { agent ->
                    val meta = (agent["meta"] as? JsonObject) ?: agent
                    val title = meta.str("title").ifEmpty { agent.str("identifier") }
                    val identifier = agent.str("identifier")
                        .ifEmpty { title.lowercase().replace(' ', '-') }
                    agentMeta(agent, identifier, meta.str("description").take(200))
                },
                limit = limit
            )
        }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val id = agentId(identifier)
        val agentData = fetchAgent(id) ?: return@withContext null
        SkillBundle(
            name = id,
            files = mapOf("SKILL.md" to convertToSkillMd(agentData).toByteArray(Charsets.UTF_8)),
            source = "lobehub", identifier = "lobehub/$id", trustLevel = "community"
        )
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        val id = agentId(identifier)
        val agent = agents()?.firstOrNull { it.str("identifier") == id }
            ?: return@withContext null
        val meta = (agent["meta"] as? JsonObject) ?: agent
        agentMeta(agent, id, meta.str("description"))
    }

    private fun fetchIndex(): kotlinx.serialization.json.JsonElement? =
        state.memoJson("lobehub_index", compute = {
            HubHttp.getJson(INDEX_URL, timeoutSec = 30)
        })

    private fun fetchAgent(agentId: String): JsonObject? =
        HubHttp.getJson("https://chat-agents.lobehub.com/$agentId.json", timeoutSec = 15)
            as? JsonObject

    /** LobeHub agent JSON ko SKILL.md me badlo (asal `_convert_to_skill_md`)। */
    fun convertToSkillMd(agentData: JsonObject): String {
            val meta = (agentData["meta"] as? JsonObject) ?: agentData
            val identifier = agentData.str("identifier").ifEmpty { "lobehub-agent" }
            val title = meta.str("title").ifEmpty { identifier }
            val description = meta.str("description")
            val tags = (meta["tags"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            } ?: emptyList()
            val config = agentData["config"] as? JsonObject
            val systemRole = config?.str("systemRole") ?: ""
            val fmLines = listOf(
                "---", "name: $identifier", "description: ${description.take(500)}",
                "metadata:", "  hermes:",
                "    tags: [${tags.joinToString(", ")}]",
                "  lobehub:", "    source: lobehub", "---"
            )
            val bodyLines = listOf(
                "# $title", "", description, "", "## Instructions", "",
                systemRole.ifEmpty { "(No system role defined)" }
            )
            return fmLines.joinToString("\n") + "\n\n" + bodyLines.joinToString("\n") + "\n"
    }
}

// ---------------------------------------------------------------------------
// browse.sh
// ---------------------------------------------------------------------------

class BrowseShSource(private val state: SkillsHubState) : SkillSource() {

    override val sourceId: String = "browse-sh"

    companion object {
        const val CATALOG_URL = "https://browse.sh/api/skills"
        const val SKILL_DETAIL_URL = "https://browse.sh/api/skills/"
        const val CACHE_KEY = "browse_sh_catalog"

        /** 'browse-sh/airbnb.com/search-listings-abc' -> 'airbnb.com/search-listings-abc'। */
        fun slugFromIdentifier(identifier: String): String = identifier.removePrefix("browse-sh/")
    }

    private fun fetchCatalog(): List<JsonObject> {
        val data = state.memoJson(
            CACHE_KEY,
            compute = {
                val json = HubHttp.getJson(CATALOG_URL)
                val obj = json as? JsonObject
                val skills = obj?.get("skills") as? JsonArray
                if (skills != null) {
                    buildJsonObject { put("skills", skills) }
                } else {
                    null
                }
            },
            valid = { c -> c is JsonObject && (c["skills"] is JsonArray) }
        )
        val arr = (data as? JsonObject)?.get("skills") as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it as? JsonObject }
    }

    private fun itemToMeta(item: JsonObject): SkillMeta? {
        val slug = item.str("slug")
        val name = item.str("name")
        var description = item.str("description").ifEmpty { item.str("title").ifEmpty { name } }
        if (slug.isEmpty() || name.isEmpty()) return null
        if (description.length > 1024) description = description.take(1021) + "..."
        return SkillMeta(
            name = name, description = description, source = "browse-sh",
            identifier = "browse-sh/$slug", trustLevel = "community",
            tags = (item["tags"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            } ?: emptyList(),
            extra = buildJsonObject {
                put("slug", JsonPrimitive(slug))
                put("hostname", JsonPrimitive(item.str("hostname")))
                put("category", JsonPrimitive(item.str("category")))
                put("source_url", JsonPrimitive(item.str("sourceUrl")))
                put("recommended_method", JsonPrimitive(item.str("recommendedMethod")))
                put("proxies", (item["proxies"] as? JsonPrimitive) ?: JsonPrimitive(false))
                put("install_count", (item["installCount"] as? JsonPrimitive) ?: JsonPrimitive(0))
            }
        )
    }

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            hubFirstMatching(
                query.lowercase(), fetchCatalog(),
                fieldsOf = { item ->
                    listOf(
                        item.str("name"), item.str("title"), item.str("description"),
                        item.str("hostname"), item.str("category"),
                        (item["tags"] as? JsonArray)?.mapNotNull {
                            (it as? JsonPrimitive)?.contentOrNull
                        } ?: emptyList<String>()
                    )
                },
                toMeta = { itemToMeta(it) },
                limit = limit
            )
        }

    private fun catalogItem(identifier: String): JsonObject? {
        val slug = slugFromIdentifier(identifier)
        if (slug.isEmpty()) return null
        return fetchCatalog().firstOrNull { it.str("slug") == slug }
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        val item = catalogItem(identifier) ?: return@withContext null
        itemToMeta(item)
    }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val item = catalogItem(identifier) ?: return@withContext null
        val slug = item.str("slug")
        val mdUrl = resolveSkillMdUrl(slug, item) ?: return@withContext null
        val content = HubHttp.getText(mdUrl, followRedirects = true) ?: return@withContext null
        val meta = itemToMeta(item)
        SkillBundle(
            name = meta?.name ?: slug.substringAfterLast('/'),
            files = mapOf("SKILL.md" to content.toByteArray(Charsets.UTF_8)),
            source = "browse-sh", identifier = identifier, trustLevel = "community",
            metadata = buildJsonObject {
                put("slug", JsonPrimitive(slug))
                put("hostname", JsonPrimitive(item.str("hostname")))
                put("source_url", JsonPrimitive(item.str("sourceUrl")))
                put("skill_md_url", JsonPrimitive(mdUrl))
            }
        )
    }

    /** `skillMdUrl` detail API se; fallback raw.githubusercontent.com wala sourceUrl। */
    private fun resolveSkillMdUrl(slug: String, item: JsonObject): String? {
        val data = HubHttp.getJson(SKILL_DETAIL_URL + slug, followRedirects = true) as? JsonObject
        val mdUrl = data?.strOrNull("skillMdUrl")
        if (mdUrl != null && mdUrl.startsWith("http")) return mdUrl
        val sourceUrl = item.str("sourceUrl")
        if (sourceUrl.isEmpty()) return null
        val host = try {
            URI(sourceUrl).host
        } catch (e: Exception) {
            null
        }
        return if (host == "raw.githubusercontent.com") sourceUrl else null
    }
}
