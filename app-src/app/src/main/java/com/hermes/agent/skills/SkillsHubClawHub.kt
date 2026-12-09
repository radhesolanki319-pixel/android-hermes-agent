package com.hermes.agent.skills

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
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
 * Skills Hub ka ClawHub adapter — asal `tools/skills_hub_clawhub.py`
 * ka Kotlin roop (clawhub.ai HTTP API)। Har skill community trust
 * ki hai — ClawHavoc ghatna (341 malicious skills, Feb 2026) ne
 * dikhaya ki unki jaanch kaafi nahi; isliye install hamesha
 * SkillsGuard se guzarta hai।
 *
 * Asal se farq: `enrich_owners`/`_fetch_owner_handle` nahi liye —
 * woh sirf offline index-builder ke liye hain, interactive
 * search/fetch/inspect unhe kabhi nahi bulata। ZIP download
 * streaming ki jagah bounded memory download hai (25 MB seema
 * wahi hai; usse badi ZIP waise bhi reject hoti thi)।
 */

internal fun hubQueryTerms(query: String): List<String> =
    query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

/** Lowercased identifier (naam fallback) se dedupe, pehla jeet-ta hai। */
internal fun hubDedupeClawResults(results: List<SkillMeta>): List<SkillMeta> {
    val seen = LinkedHashMap<String, SkillMeta>()
    for (result in results) {
        seen.putIfAbsent((result.identifier.ifEmpty { result.name }).lowercase(), result)
    }
    return seen.values.toList()
}

/** ClawHub ki khoj-anka vyavastha (asal `_search_score` ke wahi ank)। */
internal fun hubClawSearchScore(query: String, meta: SkillMeta): Int {
    val queryNorm = query.trim().lowercase()
    if (queryNorm.isEmpty()) return 1
    val identifier = meta.identifier.lowercase()
    val name = meta.name.lowercase()
    val description = meta.description.lowercase()
    val queryTerms = hubQueryTerms(queryNorm)
    val identifierTerms = hubQueryTerms(identifier)
    val nameTerms = hubQueryTerms(name)
    val normalizedIdentifier = identifierTerms.joinToString(" ")
    val normalizedName = nameTerms.joinToString(" ")
    val checks = listOf(
        140 to (queryNorm == identifier),
        130 to (queryNorm == name),
        125 to (normalizedIdentifier == queryNorm),
        120 to (normalizedName == queryNorm),
        95 to normalizedIdentifier.startsWith(queryNorm),
        90 to normalizedName.startsWith(queryNorm),
        70 to (queryTerms.isNotEmpty() && identifierTerms.take(queryTerms.size) == queryTerms),
        65 to (queryTerms.isNotEmpty() && nameTerms.take(queryTerms.size) == queryTerms),
        40 to (queryNorm in identifier),
        35 to (queryNorm in name),
        10 to (queryNorm in description)
    )
    var score = checks.sumOf { (points, hit) -> if (hit) points else 0 }
    for (term in queryTerms) {
        score += 15 * (if (term in identifierTerms) 1 else 0) +
            12 * (if (term in nameTerms) 1 else 0) +
            3 * (if (term in description) 1 else 0)
    }
    return score
}

private fun hubFirstStr(vararg values: Any?): String? =
    values.firstOrNull { it is String && it.isNotEmpty() } as String?

class ClawHubSource(private val state: SkillsHubState) : SkillSource() {

    override val sourceId: String = "clawhub"

    companion object {
        const val BASE_URL = "https://clawhub.ai/api/v1"
        const val CATALOG_WALK_BUDGET_MS = 12_000L
        const val ZIP_DOWNLOAD_MAX_BYTES = 25 * 1024 * 1024

        private val SLUG_RE = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*$""")

        fun normalizeTags(tags: Any?): List<String> = when (tags) {
            is JsonArray -> tags.mapNotNull {
                when (it) {
                    is JsonPrimitive -> it.contentOrNull
                    else -> it.toString()
                }
            }
            is JsonObject -> tags.keys.filter { it != "latest" }
            else -> emptyList()
        }
    }

    // ---------------------------------------------------------------
    // Payload sahayak
    // ---------------------------------------------------------------

    /** `{"skill": {...}, "latestVersion", "owner"}` wale aakaar ko samekto। */
    private fun coerceSkillPayload(data: JsonObject?): JsonObject? {
        if (data == null) return null
        val nested = data["skill"] as? JsonObject ?: return data
        val merged = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        for ((k, v) in nested) merged[k] = v
        if (data["latestVersion"] != null && "latestVersion" !in merged) {
            merged["latestVersion"] = data.getValue("latestVersion")
        }
        if ("owner" in data && "owner" !in merged) {
            merged["owner"] = data.getValue("owner")
        }
        return JsonObject(merged)
    }

    private fun ownerFromPayload(data: JsonObject?): String? {
        var owner: Any? = data?.get("owner")
        if (owner is JsonObject) owner = owner.strOrNull("handle")
        val s = owner as? String
        return if (!s.isNullOrBlank()) s.trim() else null
    }

    private fun ownerMatches(expectedOwner: String?, data: JsonObject?): Boolean {
        if (expectedOwner.isNullOrEmpty()) return true
        val actual = ownerFromPayload(data)
        return actual == null || actual.equals(expectedOwner, ignoreCase = true)
    }

    private fun itemToMeta(item: JsonObject): SkillMeta? {
        val slug = item.strOrNull("slug") ?: return null
        if (slug.isEmpty()) return null
        val owner = ownerFromPayload(item)
        return SkillMeta(
            name = item.str("displayName").ifEmpty { item.str("name").ifEmpty { slug } },
            description = item.str("summary").ifEmpty { item.str("description") },
            source = "clawhub", identifier = slug, trustLevel = "community",
            tags = normalizeTags(item["tags"]),
            extra = if (owner != null) {
                buildJsonObject { put("owner", JsonPrimitive(owner)) }
            } else {
                buildJsonObject { }
            }
        )
    }

    // ---------------------------------------------------------------
    // Identifier + detail
    // ---------------------------------------------------------------

    /**
     * (slug, expectedOwner) — bare slug, `clawhub/<slug>`,
     * `@owner/slug`, ya URL path `owner/skills/slug` ke liye।
     * GitHub-aakaar ke `owner/repo/skill` ClawHub ke NAHI hain।
     */
    internal fun parseIdentifier(identifier: String): Pair<String, String?>? {
        val raw = identifier.trim()
        if (raw.isEmpty()) return null
        var hadAt = raw.startsWith("@")
        var stripped = raw.removePrefix("@").removePrefix("clawhub/")
        if (stripped.startsWith("@")) {
            hadAt = true
            stripped = stripped.removePrefix("@")
        }
        val parts = stripped.split('/').filter { it.isNotEmpty() }
        val owner: String?
        val slug: String
        when {
            parts.size == 1 -> {
                owner = null
                slug = parts[0]
            }
            (parts.size == 2 && hadAt) || (parts.size == 3 && parts[1].lowercase() == "skills") -> {
                owner = parts[0]
                slug = parts.last()
            }
            else -> return null
        }
        if (!SLUG_RE.matches(slug)) return null
        if (owner != null && !SLUG_RE.matches(owner)) return null
        return slug to owner
    }

    private fun skillDetail(identifier: String): Pair<String, JsonObject>? {
        val (slug, expectedOwner) = parseIdentifier(identifier) ?: return null
        val params = if (expectedOwner != null) mapOf("owner" to expectedOwner) else null
        val data = coerceSkillPayload(
            HubHttp.getJson("$BASE_URL/skills/$slug", params = params) as? JsonObject
        )
        if (data == null || !ownerMatches(expectedOwner, data)) return null
        return slug to data
    }

    private fun exactSlugMeta(query: String): SkillMeta? {
        val q = query.trim()
        val parsed = parseIdentifier(q)
        val queryTerms = hubQueryTerms(q)
        val candidates = ArrayList<String>()
        if (parsed != null) {
            candidates.add(parsed.first)
        } else if ('/' !in q && SLUG_RE.matches(q)) {
            candidates.add(q)
        }
        if (queryTerms.isNotEmpty()) {
            val baseSlug = queryTerms.joinToString("-")
            if (queryTerms.size >= 2) {
                for (s in listOf("agent", "skill", "tool", "assistant", "playbook")) {
                    candidates.add("$baseSlug-$s")
                }
            }
            candidates.add(baseSlug)
        }
        for (candidate in candidates.distinct()) {
            val meta = inspectBlocking(candidate)
            if (meta != null) return meta
        }
        return null
    }

    private fun finalizeSearchResults(query: String, results: List<SkillMeta>, limit: Int): List<SkillMeta> {
        val queryNorm = query.trim()
        if (queryNorm.isEmpty()) return hubDedupeClawResults(results).take(limit)
        var filtered = results.filter { hubClawSearchScore(queryNorm, it) > 0 }
        filtered = filtered.sortedWith(
            compareBy({ -hubClawSearchScore(queryNorm, it) }, { it.name.lowercase() }, { it.identifier.lowercase() })
        )
        filtered = hubDedupeClawResults(filtered)
        val exact = exactSlugMeta(queryNorm)
        if (exact != null) {
            filtered = hubDedupeClawResults(
                listOf(exact) + filtered.filter { hubClawSearchScore(queryNorm, it) >= 20 }
            )
        }
        if (filtered.isNotEmpty() || Regex("""[A-Za-z0-9][A-Za-z0-9._/-]*""").matches(queryNorm)) {
            return filtered.take(limit)
        }
        return hubDedupeClawResults(results).take(limit)
    }

    // ---------------------------------------------------------------
    // SkillSource
    // ---------------------------------------------------------------

    override suspend fun search(query: String, limit: Int): List<SkillMeta> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isNotEmpty()) {
                if (hubQueryTerms(q).size >= 2) {
                    val direct = exactSlugMeta(q)
                    if (direct != null) return@withContext listOf(direct)
                }
                val results = searchCatalog(q, limit)
                if (results.isNotEmpty()) return@withContext results
            } else {
                val catalog = loadCatalogIndex(maxItems = maxOf(limit, 0))
                if (catalog.isNotEmpty()) {
                    val deduped = hubDedupeClawResults(catalog)
                    return@withContext if (limit > 0) deduped.take(limit) else deduped
                }
            }
            // Catalog miss / walker fail: halki listing API, best-effort।
            val cacheKey = "clawhub_search_listing_v1_${hubMd5Hex(q)}_$limit"
            val cached = state.cachedMetas(cacheKey)
            if (cached != null) return@withContext finalizeSearchResults(q, cached, limit)
            val data = HubHttp.getJson(
                "$BASE_URL/skills", timeoutSec = 15,
                params = mapOf("search" to q, "limit" to limit.toString())
            )
            val skillsData = when (data) {
                is JsonObject -> (data["items"] as? JsonArray) ?: data
                is JsonArray -> data
                else -> null
            }
            val items = (skillsData as? JsonArray)?.mapNotNull { it as? JsonObject }
                ?: return@withContext emptyList()
            val results = items.take(limit).mapNotNull { itemToMeta(it) }
            val finalResults = finalizeSearchResults(q, results, limit)
            state.cacheMetas(cacheKey, finalResults)
            finalResults
        }

    override suspend fun fetch(identifier: String): SkillBundle? = withContext(Dispatchers.IO) {
        val (slug, skillData) = skillDetail(identifier) ?: return@withContext null
        val owner = parseIdentifier(identifier)?.second ?: ownerFromPayload(skillData)
        val latestVersion = resolveLatestVersion(slug, skillData, owner)
        if (latestVersion.isNullOrEmpty()) return@withContext null
        var files = downloadZip(slug, latestVersion, owner)
        if ("SKILL.md" !in files) {
            val params = if (owner != null) mapOf("owner" to owner) else null
            val versionData = HubHttp.getJson(
                "$BASE_URL/skills/$slug/versions/$latestVersion", params = params
            ) as? JsonObject
            if (versionData != null && ownerMatches(owner, versionData)) {
                files = extractFiles(versionData).ifEmpty { files }
                val nested = versionData["version"] as? JsonObject
                if ("SKILL.md" !in files && nested != null) {
                    files = extractFiles(nested).ifEmpty { files }
                }
            }
        }
        if ("SKILL.md" !in files) return@withContext null
        SkillBundle(
            name = slug, files = files, source = "clawhub",
            identifier = if (owner != null) "@$owner/$slug" else slug,
            trustLevel = "community"
        )
    }

    override suspend fun inspect(identifier: String): SkillMeta? = withContext(Dispatchers.IO) {
        inspectBlocking(identifier)
    }

    internal fun inspectBlocking(identifier: String): SkillMeta? {
        val (slug, data) = skillDetail(identifier) ?: return null
        val merged = JsonObject(data + ("slug" to JsonPrimitive(data.str("slug").ifEmpty { slug })))
        val meta = itemToMeta(merged) ?: return null
        val owner = parseIdentifier(identifier)?.second ?: ownerFromPayload(data)
        return if (owner != null) {
            meta.copy(
                identifier = "@$owner/$slug",
                extra = JsonObject(meta.extra + ("owner" to JsonPrimitive(owner)))
            )
        } else {
            meta
        }
    }

    // ---------------------------------------------------------------
    // Catalog walk
    // ---------------------------------------------------------------

    private fun searchCatalog(query: String, limit: Int): List<SkillMeta> {
        val cacheKey = "clawhub_search_catalog_v1_${hubMd5Hex("$query|$limit")}"
        state.cachedMetas(cacheKey)?.let { return it.take(limit) }
        val catalog = loadCatalogIndex()
        if (catalog.isEmpty()) return emptyList()
        val results = finalizeSearchResults(query, catalog, limit)
        state.cacheMetas(cacheKey, results)
        return results
    }

    /**
     * Cursor pagination se poora catalog. Sirf POORA walk hi
     * `clawhub_catalog_v1` cache me likha jata hai — aadha walk
     * cache ko zehreela kar dega (asal bhi yahi karta hai)।
     */
    internal fun loadCatalogIndex(maxItems: Int = 0): List<SkillMeta> {
        val cacheKey = "clawhub_catalog_v1"
        state.cachedMetas(cacheKey)?.let { return it }
        var cursor: String? = null
        val results = ArrayList<SkillMeta>()
        val seen = HashSet<String>()
        val deadline = if (maxItems > 0) {
            System.currentTimeMillis() + CATALOG_WALK_BUDGET_MS
        } else {
            null
        }
        var partial = false
        var fetchFailures = 0
        var page = 0
        while (page < 750) {
            page++
            if (deadline != null && System.currentTimeMillis() > deadline) {
                partial = true
                break
            }
            val params = LinkedHashMap<String, String>()
            params["limit"] = "200"
            if (cursor != null) params["cursor"] = cursor
            val data = HubHttp.getJson("$BASE_URL/skills", timeoutSec = 30, params = params)
                as? JsonObject
            if (data == null) {
                fetchFailures++
                if (fetchFailures >= SkillSource.CATALOG_PAGE_RETRIES) {
                    partial = true
                    break
                }
                try {
                    Thread.sleep(if (deadline != null) 500 else minOf(1 shl fetchFailures, 8) * 1000L)
                } catch (e: InterruptedException) {
                    partial = true
                    break
                }
                continue
            }
            fetchFailures = 0
            val items = (data["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                ?: emptyList()
            if (items.isEmpty()) break
            for (item in items) {
                val slug = item.strOrNull("slug")
                if (!slug.isNullOrEmpty() && seen.add(slug)) {
                    itemToMeta(item)?.let { results.add(it) }
                }
            }
            cursor = data.strOrNull("nextCursor")
            if (cursor.isNullOrEmpty()) break
            if (maxItems > 0 && results.size >= maxItems) {
                partial = true
                break
            }
        }
        if (!partial) state.cacheMetas(cacheKey, results)
        return results
    }

    // ---------------------------------------------------------------
    // Version + files
    // ---------------------------------------------------------------

    private fun resolveLatestVersion(slug: String, skillData: JsonObject, owner: String?): String? {
        val latest = skillData["latestVersion"] as? JsonObject
        val tags = skillData["tags"] as? JsonObject
        val version = hubFirstStr(
            latest?.strOrNull("version"),
            tags?.strOrNull("latest")
        )
        if (version != null) return version
        val params = if (owner != null) mapOf("owner" to owner) else null
        var vd = HubHttp.getJson("$BASE_URL/skills/$slug/versions", params = params)
        if (vd is JsonObject) vd = vd["items"]
        val arr = vd as? JsonArray ?: return null
        val first = arr.firstOrNull() as? JsonObject ?: return null
        return hubFirstStr(first.strOrNull("version"))
    }

    private fun extractFiles(versionData: JsonObject): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        val fileList = versionData["files"]
        if (fileList is JsonObject) {
            for ((k, v) in fileList) {
                val s = (v as? JsonPrimitive)?.contentOrNull
                if (s != null) files[k] = s.toByteArray(Charsets.UTF_8)
            }
            return files
        }
        if (fileList is JsonArray) {
            for (fileMetaEl in fileList) {
                val fileMeta = fileMetaEl as? JsonObject ?: continue
                val fname = fileMeta.strOrNull("path") ?: fileMeta.strOrNull("name") ?: continue
                val inline = fileMeta.strOrNull("content")
                val rawUrl = fileMeta.strOrNull("rawUrl") ?: fileMeta.strOrNull("downloadUrl")
                    ?: fileMeta.strOrNull("url")
                if (inline != null) {
                    files[fname] = inline.toByteArray(Charsets.UTF_8)
                } else if (rawUrl != null && rawUrl.startsWith("http")) {
                    val content = HubHttp.guardedText(rawUrl)
                    if (content != null) files[fname] = content.toByteArray(Charsets.UTF_8)
                }
            }
        }
        return files
    }

    /** /download se ZIP (bounded, guarded) — text files ka naksha (asal `_download_zip`)। */
    private fun downloadZip(slug: String, version: String, owner: String?): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        val params = LinkedHashMap<String, String>()
        params["slug"] = slug
        params["version"] = version
        if (owner != null) params["owner"] = owner
        var attempt = 0
        while (attempt < 3) {
            val resp = HubHttp.guardedGet("$BASE_URL/download", timeoutSec = 30, params = params)
                ?: return files
            if (resp.statusCode == 429) {
                val parsed = hubParseRetryAfterSeconds(resp.headers)
                val retryAfter = minOf((parsed?.toInt() ?: 5), 15)
                if (attempt < 2) {
                    try {
                        Thread.sleep(retryAfter * 1000L)
                    } catch (e: InterruptedException) {
                        return files
                    }
                }
                attempt++
                continue
            }
            if (resp.statusCode != 200) return files
            val declared = resp.header("Content-Length")?.toLongOrNull() ?: 0
            if (declared > ZIP_DOWNLOAD_MAX_BYTES) return files
            if (resp.body.size > ZIP_DOWNLOAD_MAX_BYTES) return files
            try {
                ZipInputStream(ByteArrayInputStream(resp.body)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val name = try {
                            hubValidateBundleRelPath(entry.name)
                        } catch (e: IllegalArgumentException) {
                            continue
                        }
                        if (entry.size > 500_000) continue
                        val bytes = zis.readBytes()
                        val text = try {
                            String(bytes, Charsets.UTF_8)
                        } catch (e: Exception) {
                            continue
                        }
                        // UTF-8 jaanch: asal decode error par file chhodta
                        // hai; String() U+FFFD daal deta hai, isliye
                        // round-trip se jaancho।
                        if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) continue
                        files[name] = bytes
                    }
                }
            } catch (e: Exception) {
                return files
            }
            return files
        }
        return files
    }
}
