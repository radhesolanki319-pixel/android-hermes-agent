package com.hermes.agent.skills

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Skills Hub ki khoj vyavastha — asal `tools/skills_hub_search.py`
 * ka Kotlin roop: centralized Hermes index (cached, stale-fallback),
 * source router, aur parallel/unified search।
 *
 * Index fetch par note: asal brotli se bachne ke liye Accept-Encoding
 * haath se ghumata hai। OkHttp gzip khud sambhalta hai (header na
 * bhejo toh transparent decompression), isliye pehli koshish wahi
 * hai; body JSON na bane toh `identity` retry — asal ke do-raaste
 * wala vyavhaar hi banta hai।
 */

const val HERMES_INDEX_URL = "https://hermes-agent.nousresearch.com/docs/api/skills-index.json"
const val HERMES_INDEX_TTL_SEC = 6 * 3600L // 6 ghante

private fun hermesIndexCacheFile(state: SkillsHubState): File =
    File(state.paths.indexCacheDir, "hermes-index.json")

/** Centralized index lao: taaza cache → network → purana (stale) cache (asal `_load_hermes_index`)। */
fun hubLoadHermesIndex(state: SkillsHubState): JsonObject? {
    val cacheFile = hermesIndexCacheFile(state)
    state.readJsonIfFresh(cacheFile, HERMES_INDEX_TTL_SEC)?.let {
        return it as? JsonObject
    }
    var data: JsonObject? = null
    // Pehli koshish: OkHttp ki transparent gzip। Dusri: identity
    // (proxy brotli de toh JSON parse fail hoga — asal ki wahi seekh)।
    val headerVariants: List<Map<String, String>?> = listOf(null, mapOf("Accept-Encoding" to "identity"))
    for (headers in headerVariants) {
        val resp = HubHttp.get(
            HERMES_INDEX_URL, timeoutSec = 15, headers = headers, followRedirects = true
        )
        if (resp == null) return hubLoadStaleIndexCache(state)
        if (resp.statusCode != 200) return hubLoadStaleIndexCache(state)
        val parsed = resp.jsonOrNull() as? JsonObject
        if (parsed != null) {
            data = parsed
            break
        }
        // Decode/parse fail — identity retry (asal DecodingError wala rasta)।
    }
    if (data == null || "skills" !in data) return hubLoadStaleIndexCache(state)
    try {
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText(hubJson.encodeToString(JsonObject.serializer(), data), Charsets.UTF_8)
    } catch (e: Exception) {
        // Cache likhna best-effort hai।
    }
    return data
}

/** Network fail ho toh cache chahe kitni bhi purani ho (asal `_load_stale_index_cache`)। */
fun hubLoadStaleIndexCache(state: SkillsHubState): JsonObject? =
    state.readJsonIfFresh(hermesIndexCacheFile(state), Long.MAX_VALUE / 1000) as? JsonObject

// Index jin external API sources ko cover karta hai; index uplabdh
// ho aur koi source filter na ho toh yeh skip hote hain।
private val API_SOURCE_IDS = setOf("github", "skills-sh", "clawhub", "lobehub", "well-known")

// Index ke khaali jawab par sirf yahi registries poochi jati hain
// (GitHub jaan-bujh kar bahar — ek miss poora budget kha jayega)।
private val INDEX_MISS_FALLBACK_IDS = API_SOURCE_IDS - "github"
private const val INDEX_MISS_FALLBACK_BUDGET_MS = 8_000L

/** Saare configured source adapters, priority kram me (asal `create_source_router`)। */
fun hubCreateSourceRouter(
    state: SkillsHubState,
    auth: GitHubAuth,
    optionalDir: File? = null
): List<SkillSource> {
    val taps = TapsManager(state.paths).listTaps().map { tap ->
        HubTap(
            repo = tap.str("repo"),
            path = tap.str("path").ifEmpty { "skills/" },
            bucket = tap.strOrNull("bucket")
        )
    }
    return listOf(
        OptionalSkillSource(state, auth, optionalDir),
        HermesIndexSource(state, auth) { hubLoadHermesIndex(state) },
        SkillsShSource(state, auth),
        WellKnownSkillSource(state),
        UrlSource(),
        GitHubSource(state, auth, extraTaps = taps),
        ClawHubSource(state),
        LobeHubSource(state),
        BrowseShSource(state)
    )
}

private suspend fun searchOneSource(
    src: SkillSource, query: String, limit: Int, providerFilter: String
): Pair<String, List<SkillMeta>> {
    return try {
        val results = when {
            providerFilter.isNotEmpty() && src is HermesIndexSource ->
                src.search(query, limit, providerFilter)
            providerFilter.isNotEmpty() && src is GitHubSource ->
                src.search(query, limit, providerFilter)
            else -> src.search(query, limit)
        }
        src.sourceId to results
    } catch (e: Exception) {
        src.sourceId to emptyList()
    }
}

/**
 * `sourceFilter` ke liye sakriya sources। Provider filter
 * (nvidia/openai/...) source id nahi hai — woh "all" jaisa chalta
 * hai। "official" har explicit filter ke saath bhi poochha jata hai।
 */
internal fun hubSelectActiveSources(
    sources: List<SkillSource>, sourceFilter: String
): List<SkillSource> {
    val effective = if (hubProviderFilterOf(sourceFilter).isNotEmpty()) "all" else sourceFilter
    val indexAvailable = effective == "all" && sources.any {
        it.sourceId == "hermes-index" && (it as? HermesIndexSource)?.isAvailable == true
    }
    val active = ArrayList<SkillSource>()
    for (src in sources) {
        val sid = src.sourceId
        if (effective != "all" && sid != effective && sid != "official") continue
        if (indexAvailable && sid in API_SOURCE_IDS) continue
        active.add(src)
    }
    return active
}

private fun indexMissFallbackSources(
    sources: List<SkillSource>, active: List<SkillSource>, query: String,
    sourceCounts: Map<String, Int>, providerFilter: String
): List<SkillSource> {
    if (query.isBlank() || providerFilter.isNotEmpty()) return emptyList()
    if (active.none { it.sourceId == "hermes-index" }) return emptyList()
    if (sourceCounts["hermes-index"] != 0) return emptyList()
    return sources.filter { it.sourceId in INDEX_MISS_FALLBACK_IDS && it !in active }
}

data class HubSearchOutcome(
    val results: List<SkillMeta>,
    val sourceCounts: Map<String, Int>,
    val timedOutIds: List<String>
)

private suspend fun fanOut(
    active: List<SkillSource>, query: String, perSourceLimits: Map<String, Int>,
    providerFilter: String, deadlineMs: Long,
    onSourceDone: ((String, Int) -> Unit)?,
    allResults: MutableList<SkillMeta>, sourceCounts: MutableMap<String, Int>,
    timedOutIds: MutableList<String>
) {
    val remaining = deadlineMs - System.currentTimeMillis()
    if (remaining <= 0) {
        timedOutIds.addAll(active.map { it.sourceId })
        return
    }
    coroutineScope {
        val deferreds = active.map { src ->
            async(Dispatchers.IO) {
                searchOneSource(src, query, perSourceLimits[src.sourceId] ?: 50, providerFilter)
            } to src.sourceId
        }
        for ((deferred, sid) in deferreds) {
            val left = deadlineMs - System.currentTimeMillis()
            if (left <= 0) {
                timedOutIds.add(sid)
                deferred.cancel()
                continue
            }
            val outcome = withTimeoutOrNull(left) { deferred.await() }
            if (outcome == null) {
                timedOutIds.add(sid)
                deferred.cancel()
                continue
            }
            var results = outcome.second
            if (providerFilter.isNotEmpty()) {
                results = hubFilterResultsByProvider(results, providerFilter)
            }
            sourceCounts[sid] = results.size
            allResults.addAll(results)
            onSourceDone?.invoke(sid, results.size)
        }
    }
}

/**
 * Saare sources parallel me khojo, overall timeout ke saath
 * (asal `parallel_search_sources`)। Index khaali jawab de toh
 * registries ko usi timeout ke andar — 8s ki seema ke saath —
 * dobara poochha jata hai।
 */
suspend fun hubParallelSearchSources(
    sources: List<SkillSource>,
    query: String = "",
    perSourceLimits: Map<String, Int> = emptyMap(),
    sourceFilter: String = "all",
    overallTimeoutMs: Long = 30_000,
    onSourceDone: ((String, Int) -> Unit)? = null
): HubSearchOutcome {
    val active = hubSelectActiveSources(sources, sourceFilter)
    val providerFilter = hubProviderFilterOf(sourceFilter)
    val allResults = ArrayList<SkillMeta>()
    val sourceCounts = LinkedHashMap<String, Int>()
    val timedOutIds = ArrayList<String>()
    if (active.isEmpty()) return HubSearchOutcome(allResults, sourceCounts, timedOutIds)

    val deadline = System.currentTimeMillis() + overallTimeoutMs
    fanOut(active, query, perSourceLimits, providerFilter, deadline, onSourceDone,
        allResults, sourceCounts, timedOutIds)
    val fallback = indexMissFallbackSources(sources, active, query, sourceCounts, providerFilter)
    if (fallback.isNotEmpty()) {
        val fallbackDeadline = minOf(deadline, System.currentTimeMillis() + INDEX_MISS_FALLBACK_BUDGET_MS)
        fanOut(fallback, query, perSourceLimits, providerFilter, fallbackDeadline, onSourceDone,
            allResults, sourceCounts, timedOutIds)
    }
    return HubSearchOutcome(allResults, sourceCounts, timedOutIds)
}

/** Parallel khoj + trust-dedupe + trust-kram sort + limit (asal `unified_search`)। */
suspend fun hubUnifiedSearch(
    query: String,
    sources: List<SkillSource>,
    sourceFilter: String = "all",
    limit: Int = 10
): List<SkillMeta> {
    val outcome = hubParallelSearchSources(
        sources, query = query, sourceFilter = sourceFilter, overallTimeoutMs = 30_000
    )
    val deduped = HubTrust.dedupeByTrust(outcome.results)
    // Stable sort: limit cut kabhi builtin/official ko bahar na kare
    // kyunki koi high-volume community source pehle khatm ho gaya।
    val sorted = deduped.sortedBy { -(HubTrust.RANK[it.trustLevel] ?: 0) }
    return sorted.take(limit)
}

// ---------------------------------------------------------------------------
// Browse (CLI ke _BROWSE_LIMITS + _rank_and_page ka roop)
// ---------------------------------------------------------------------------

val HUB_BROWSE_LIMITS: Map<String, Int> = mapOf(
    "hermes-index" to 1_000_000, "official" to 200, "skills-sh" to 200, "well-known" to 50,
    "github" to 200, "clawhub" to 500, "lobehub" to 500, "browse-sh" to 500
)

val HUB_BROWSE_API_LIMITS: Map<String, Int> = mapOf(
    "hermes-index" to 5000, "official" to 100, "skills-sh" to 100, "well-known" to 25,
    "github" to 100, "clawhub" to 50, "lobehub" to 50, "browse-sh" to 500
)

data class HubBrowsePage(
    val items: List<SkillMeta>,
    val page: Int,
    val totalPages: Int,
    val total: Int,
    val sourceCounts: Map<String, Int>,
    val timedOutIds: List<String>
)

/**
 * Dedupe (zyada trust jeet-ta hai) → official-pehle sort → ek page
 * (asal `_rank_and_page`)।
 */
fun hubRankAndPage(
    allResults: List<SkillMeta>, pageIn: Int, pageSizeIn: Int
): Triple<List<SkillMeta>, HubBrowsePage, Int> {
    val pageSize = pageSizeIn.coerceIn(1, 100)
    val seen = LinkedHashMap<String, SkillMeta>()
    for (r in allResults) {
        val kept = seen[r.identifier]
        if (kept == null ||
            (HubTrust.RANK[r.trustLevel] ?: 0) > (HubTrust.RANK[kept.trustLevel] ?: 0)
        ) {
            seen[r.identifier] = r
        }
    }
    val deduped = seen.values.sortedWith(
        compareBy(
            { -(HubTrust.RANK[it.trustLevel] ?: 0) },
            { if (it.source == "official") 0 else 1 },
            { it.name.lowercase() }
        )
    )
    val totalPages = maxOf(1, (deduped.size + pageSize - 1) / pageSize)
    val page = pageIn.coerceIn(1, totalPages)
    val start = (page - 1) * pageSize
    val items = deduped.subList(start, minOf(start + pageSize, deduped.size))
    return Triple(
        deduped,
        HubBrowsePage(items, page, totalPages, deduped.size, emptyMap(), emptyList()),
        start
    )
}

/** Paginated hub browse — programmatic callers ke liye (asal `browse_skills`)। */
suspend fun hubBrowseSkills(
    sources: List<SkillSource>,
    page: Int = 1,
    pageSize: Int = 20,
    sourceFilter: String = "all",
    apiLimits: Boolean = true
): HubBrowsePage {
    val limits = if (apiLimits) HUB_BROWSE_API_LIMITS else HUB_BROWSE_LIMITS
    val outcome = hubParallelSearchSources(
        sources, query = "", perSourceLimits = limits,
        sourceFilter = sourceFilter, overallTimeoutMs = 30_000
    )
    if (outcome.results.isEmpty()) {
        return HubBrowsePage(emptyList(), 1, 1, 0, outcome.sourceCounts, outcome.timedOutIds)
    }
    val (_, browsePage, _) = hubRankAndPage(outcome.results, page, pageSize)
    return browsePage.copy(
        sourceCounts = outcome.sourceCounts, timedOutIds = outcome.timedOutIds
    )
}
