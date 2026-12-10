package com.hermes.agent.tools

import android.content.Context
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderProfile
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Web search providers — PARITY_LIST §12 (11 providers, `plugins/web/`).
 *
 * Asal roop: `plugins/web/<name>/provider.py` + `plugins/web/_common.py`
 * + `agent/web_search_provider.py` (ABC + result shapes). Har provider
 * ka wahi HTTP contract hai (endpoint + auth + request + natija-aakaar);
 * sirf teen badlav hain, saaf likhe:
 * - **Exa / Parallel SDK ki jagah seedha REST** — dono vendors ka
 *   public REST API wahi JSON deta hai jo SDK deta hai (Exa:
 *   POST /search + /contents; Parallel: POST /v1beta/search +
 *   /v1beta/extract). Android par Python SDK nahi chalta.
 * - **Nous Tool Gateway / managed route nahi** — uske liye Nous
 *   subscription chahiye hoti hai; Android me woh rasta hai hi nahi
 *   (Firecrawl/Perplexity ke keyless/direct raste hain).
 * - **OpenAI native sirf marker hai** — asal me bhi uska `search()`
 *   hamesha wahi unsupported sandesh deta hai; Codex Responses
 *   transport par server-side tool lagta hai. Android par Codex
 *   OAuth nahi hai, isliye yeh backend kabhi available nahi hota.
 *
 * Niyam (pakka):
 * - **Koi key hardcode nahi.** Har key `ProviderKeyStore` me
 *   `web_<name>` id se rehti hai (jaise `web_tavily`) — Settings UI
 *   §4 ke config kaam ke saath aayegi; key tabhi padhi jati hai jab
 *   provider chuna jaye. SearXNG ka URL (secret nahi) is file ki
 *   SharedPreferences me rehta hai.
 * - **Chunaav config se hota hai** (asal `web.search_backend` jaisa):
 *   `selectedProviderName` — model per-call provider nahi chun sakta
 *   (asal schema me bhi `provider` arg nahi hai). Kuch chuna na ho
 *   toh **keyless DDGS** chalta hai (pehle wala vyavhaar).
 * - Natija hamesha asal aakaar me: search →
 *   `{success, data: {web: [{title, url, description, position}]}}`;
 *   extract → `[{url, title, content, raw_content?, metadata?, error?}]`.
 * - `SEARCH_LIMIT_CAP = 20` — har vendor server-side max 20 deta hai.
 */

const val WEB_SEARCH_LIMIT_CAP: Int = 20

/** Ek search natija (asal aakaar: title/url/description; position render par). */
data class WebSearchHit(val title: String, val url: String, val description: String)

/** Ek extract document (asal aakaar). */
data class WebExtractDoc(
    val url: String,
    val title: String,
    val content: String,
    val error: String? = null
)

/** Search ka natija — kamyabi ya saaf galti (asal `search_ok` / `search_fail`). */
sealed interface WebSearchOutcome {
    data class Ok(val hits: List<WebSearchHit>) : WebSearchOutcome
    data class Fail(val error: String) : WebSearchOutcome
}

/** Ek web provider (asal `WebSearchProvider` ABC ka Android roop). */
interface WebSearchBackend {
    /** Registry naam (jaise "tavily") — `web.search_backend` wala. */
    val name: String
    val displayName: String
    val supportsExtract: Boolean
        get() = false

    /** Cheap jaanch, bina network (asal `is_available`). */
    fun isAvailable(): Boolean

    /** Khoj — asal `search()` ka natija. */
    fun search(query: String, limit: Int): WebSearchOutcome

    /** Extract — sirf `supportsExtract` wale; baaki per-URL galti dete hain. */
    fun extract(urls: List<String>): List<WebExtractDoc> =
        urls.map { WebExtractDoc(it, "", "", "$name does not support extract") }
}

/** HTTP jawab (code + body text). */
internal data class WebHttpResult(val code: Int, val body: String)

/**
 * Saare 11 web providers + chunaav + key/URL storage.
 *
 * @param context SharedPreferences ke liye (selected provider + SearXNG URL).
 * @param providerKeyStore provider keys (`web_<name>` ids).
 * @param providerConfigStore xAI backend ke liye (chuna provider + base URL).
 */
class WebSearchProviders(
    context: Context,
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Chuna hua search backend (`web.search_backend` jaisa) — na ho toh null (DDGS). */
    fun selectedProviderName(): String? =
        prefs.getString(KEY_SELECTED_PROVIDER, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setSelectedProviderName(name: String?) {
        prefs.edit().putString(KEY_SELECTED_PROVIDER, name?.trim()).apply()
    }

    /** SearXNG instance ka URL (secret nahi — isiliye prefs me, keystore me nahi). */
    fun searxngUrl(): String? =
        prefs.getString(KEY_SEARXNG_URL, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setSearxngUrl(url: String?) {
        prefs.edit().putString(KEY_SEARXNG_URL, url?.trim()).apply()
    }

    /** Provider key — `ProviderKeyStore` me `web_<name>` id se. */
    fun keyFor(name: String): String? =
        providerKeyStore.getApiKey("web_$name")?.trim()?.takeIf { it.isNotEmpty() }

    /** xAI backend ke liye: chuna hua provider profile id. */
    fun selectedProviderId(): String? = providerConfigStore.getSelectedProviderId()

    /** xAI backend ke liye: profile ka base URL (custom base URL bhi). */
    fun baseUrlFor(profile: ProviderProfile): String =
        providerConfigStore.resolveBaseUrl(profile)

    /** xAI backend ke liye: chune hue profile ki key. */
    fun selectedProfileKey(profileId: String): String? =
        providerKeyStore.getApiKey(profileId)?.trim()?.takeIf { it.isNotEmpty() }

    /** Saare 11 backends, registry kram me. */
    fun backends(): List<WebSearchBackend> = listOf(
        TavilyBackend(this),
        ExaBackend(this),
        BraveBackend(this),
        PerplexityBackend(this),
        SearxngBackend(this),
        DdgsBackend(),
        FirecrawlBackend(this),
        ParallelBackend(this),
        OpenAiNativeBackend(),
        KeenableBackend(this),
        XaiWebBackend(this)
    )

    fun backend(name: String): WebSearchBackend? = backends().find { it.name == name }

    /** Uplabdh backends (Settings UI ke liye). */
    fun availableBackends(): List<WebSearchBackend> = backends().filter { it.isAvailable() }

    /** Search ke liye backend: chuna hua (uplabdh ho toh), warna keyless DDGS. */
    fun searchBackend(): WebSearchBackend {
        val selected = selectedProviderName()?.let { backend(it) }
        if (selected != null && selected.isAvailable()) return selected
        return DdgsBackend()
    }

    /** Extract ke liye backend: chuna hua (extract + uplabdh ho toh), warna null (direct fetch). */
    fun extractBackend(): WebSearchBackend? {
        val selected = selectedProviderName()?.let { backend(it) }
        if (selected != null && selected.supportsExtract && selected.isAvailable()) return selected
        return null
    }

    /** Khoj — chuna backend (uplabdh ho toh), warna keyless DDGS (asal dispatcher jaisa). */
    fun search(query: String, limit: Int): WebSearchOutcome =
        searchBackend().search(query, limit)

    /**
     * Extract — chuna backend (extract + uplabdh ho toh) se, warna
     * khaali list (caller tab seedha page fetch karta hai — isiliye
     * `WebExtractTool` aam taur par `extractBackend()` seedha bulata hai).
     */
    fun extract(urls: List<String>): List<WebExtractDoc> =
        extractBackend()?.extract(urls) ?: emptyList()

    companion object {
        const val PREFS_NAME: String = "web_search_providers"
        const val KEY_SELECTED_PROVIDER: String = "selected_provider"
        const val KEY_SEARXNG_URL: String = "searxng_url"

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

        /** GET — galti par exception (caller `Fail` banayega). */
        internal fun httpGet(
            url: String,
            headers: Map<String, String> = emptyMap(),
            readTimeoutSeconds: Long = 30
        ): WebHttpResult {
            val requestBuilder = Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
            headers.forEach { (k, v) -> requestBuilder.header(k, v) }
            val client = if (readTimeoutSeconds != 60L) {
                httpClient.newBuilder().readTimeout(readTimeoutSeconds, TimeUnit.SECONDS).build()
            } else httpClient
            client.newCall(requestBuilder.get().build()).execute().use { response ->
                return WebHttpResult(response.code, response.body?.string() ?: "")
            }
        }

        /** POST JSON — galti par exception (caller `Fail` banayega). */
        internal fun httpPostJson(
            url: String,
            payload: JsonObject,
            headers: Map<String, String> = emptyMap(),
            readTimeoutSeconds: Long = 60
        ): WebHttpResult {
            val jsonMediaType = "application/json; charset=utf-8".toMediaType()
            val requestBuilder = Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
            headers.forEach { (k, v) -> requestBuilder.header(k, v) }
            val client = if (readTimeoutSeconds != 60L) {
                httpClient.newBuilder().readTimeout(readTimeoutSeconds, TimeUnit.SECONDS).build()
            } else httpClient
            client.newCall(
                requestBuilder.post(
                    Json.encodeToString(JsonObject.serializer(), payload)
                        .toRequestBody(jsonMediaType)
                ).build()
            ).execute().use { response ->
                return WebHttpResult(response.code, response.body?.string() ?: "")
            }
        }

        /** Body ko JsonObject me badlo — na ban sake toh null. */
        internal fun parseBodyObject(body: String): JsonObject? = try {
            Json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            null
        }
    }
}

/** JSON field ko Python `str()` jaisa string banao (bool → "True"/"False"). */
internal fun JsonElement?.pyStr(): String = when (this) {
    null, JsonNull -> ""
    is JsonPrimitive -> if (isString) contentOrNull ?: ""
    else if (content == "true") "True"
    else if (content == "false") "False"
    else content
    else -> toString()
}

internal fun JsonObject?.str(key: String): String =
    (this?.get(key) as? JsonPrimitive)?.contentOrNull ?: ""

internal fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

internal fun JsonObject?.arr(key: String): JsonArray? = this?.get(key) as? JsonArray

/**
 * Brave/SearXNG row normalizer (asal `_common.titled_rows`): `str()`
 * har field, 1-based positions.
 */
internal fun titledRows(rawResults: List<JsonObject>, descriptionKey: String): List<WebSearchHit> =
    rawResults.map { r ->
        WebSearchHit(
            title = r["title"].pyStr(),
            url = r["url"].pyStr(),
            description = r[descriptionKey].pyStr()
        )
    }

/* ------------------------------------------------------------------ */
/* Tavily — `plugins/web/tavily/provider.py`                           */
/* ------------------------------------------------------------------ */

/** Tavily search natije (asal `_normalize_tavily_search_results`). */
internal fun tavilyNormalizeSearch(response: JsonObject): List<WebSearchHit> =
    (response.arr("results") ?: JsonArray(emptyList())).mapNotNull { el ->
        val r = el as? JsonObject ?: return@mapNotNull null
        WebSearchHit(title = r.str("title"), url = r.str("url"), description = r.str("content"))
    }

/** Tavily extract documents (asal `_normalize_tavily_documents`). */
internal fun tavilyNormalizeDocuments(response: JsonObject): List<WebExtractDoc> {
    val docs = ArrayList<WebExtractDoc>()
    (response.arr("results") ?: JsonArray(emptyList())).forEach { el ->
        val r = el as? JsonObject ?: return@forEach
        val content = r.str("raw_content").ifEmpty { r.str("content") }
        docs.add(WebExtractDoc(url = r.str("url"), title = r.str("title"), content = content))
    }
    (response.arr("failed_results") ?: JsonArray(emptyList())).forEach { el ->
        val f = el as? JsonObject ?: return@forEach
        docs.add(
            WebExtractDoc(
                url = f.str("url"), title = "", content = "",
                error = f.str("error").ifEmpty { "extraction failed" }
            )
        )
    }
    (response.arr("failed_urls") ?: JsonArray(emptyList())).forEach { el ->
        val u = (el as? JsonPrimitive)?.contentOrNull ?: return@forEach
        docs.add(
            WebExtractDoc(url = u, title = "", content = "", error = "extraction failed")
        )
    }
    return docs
}

/** Tavily — search + extract (keyed, ya opt-in keyless jab chuna gaya ho). */
internal class TavilyBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "tavily"
    override val displayName: String = "Tavily"
    override val supportsExtract: Boolean = true

    override fun isAvailable(): Boolean =
        providers.keyFor("tavily") != null || providers.selectedProviderName() == "tavily"

    private fun headers(): Map<String, String> {
        val key = providers.keyFor("tavily")
        return if (key != null) {
            mapOf("X-Client-Name" to "hermes-agent", "Authorization" to "Bearer $key")
        } else {
            mapOf("X-Client-Name" to "hermes-agent", "X-Tavily-Access-Mode" to "keyless")
        }
    }

    override fun search(query: String, limit: Int): WebSearchOutcome {
        val key = providers.keyFor("tavily")
        if (key == null && providers.selectedProviderName() != "tavily") {
            return WebSearchOutcome.Fail(
                "TAVILY_API_KEY is not set. Get a key at https://app.tavily.com/home " +
                    "or select Tavily in `hermes tools` for opt-in keyless search."
            )
        }
        return try {
            val payload = buildJsonObject {
                put("query", query)
                put("max_results", minOf(limit, WEB_SEARCH_LIMIT_CAP))
                put("include_raw_content", false)
                put("include_images", false)
            }
            val base = "https://api.tavily.com"
            val result = WebSearchProviders.httpPostJson("$base/search", payload, headers())
            if (result.code >= 400) {
                return WebSearchOutcome.Fail(result.body.trim().ifEmpty { "HTTP ${result.code}" })
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse Tavily response as JSON")
            WebSearchOutcome.Ok(tavilyNormalizeSearch(data))
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Tavily search failed: ${e.message ?: e::class.simpleName}")
        }
    }

    override fun extract(urls: List<String>): List<WebExtractDoc> {
        val key = providers.keyFor("tavily")
        if (key == null && providers.selectedProviderName() != "tavily") {
            val msg = "TAVILY_API_KEY is not set. Get a key at https://app.tavily.com/home " +
                "or select Tavily in `hermes tools` for opt-in keyless extract."
            return urls.map { WebExtractDoc(it, "", "", msg) }
        }
        return try {
            val payload = buildJsonObject {
                put("urls", buildJsonArray { urls.forEach { add(JsonPrimitive(it)) } })
                put("include_images", false)
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.tavily.com/extract", payload, headers()
            )
            if (result.code >= 400) {
                val msg = result.body.trim().ifEmpty { "HTTP ${result.code}" }
                return urls.map { WebExtractDoc(it, "", "", msg) }
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return urls.map {
                    WebExtractDoc(it, "", "", "Could not parse Tavily response as JSON")
                }
            tavilyNormalizeDocuments(data)
        } catch (e: Exception) {
            val msg = "Tavily extract failed: ${e.message ?: e::class.simpleName}"
            urls.map { WebExtractDoc(it, "", "", msg) }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Exa — `plugins/web/exa/provider.py` (SDK ki jagah seedha REST)      */
/* ------------------------------------------------------------------ */

/** Exa search natije (asal: `web_hit(url, title, highlights.join(" "))`). */
internal fun exaNormalizeSearch(response: JsonObject): List<WebSearchHit> =
    (response.arr("results") ?: JsonArray(emptyList())).mapNotNull { el ->
        val r = el as? JsonObject ?: return@mapNotNull null
        val highlights = (r.arr("highlights") ?: JsonArray(emptyList()))
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .joinToString(" ")
        WebSearchHit(title = r.str("title"), url = r.str("url"), description = highlights)
    }

/** Exa extract documents (asal: `document(url, title, text)`). */
internal fun exaNormalizeExtract(response: JsonObject): List<WebExtractDoc> =
    (response.arr("results") ?: JsonArray(emptyList())).mapNotNull { el ->
        val r = el as? JsonObject ?: return@mapNotNull null
        WebExtractDoc(url = r.str("url"), title = r.str("title"), content = r.str("text"))
    }

/** Exa — search + extract (REST; SDK wala `Exa(api_key)` yahi JSON deta hai). */
internal class ExaBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "exa"
    override val displayName: String = "Exa"
    override val supportsExtract: Boolean = true

    override fun isAvailable(): Boolean = providers.keyFor("exa") != null

    private fun headers(): Map<String, String> {
        val key = providers.keyFor("exa") ?: ""
        return mapOf("x-api-key" to key, "x-exa-integration" to "hermes-agent")
    }

    override fun search(query: String, limit: Int): WebSearchOutcome {
        val key = providers.keyFor("exa")
            ?: return WebSearchOutcome.Fail(
                "EXA_API_KEY environment variable not set. Get your API key at https://exa.ai"
            )
        return try {
            val payload = buildJsonObject {
                put("query", query)
                put("num_results", minOf(limit, WEB_SEARCH_LIMIT_CAP))
                put("contents", buildJsonObject { put("highlights", true) })
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.exa.ai/search", payload, headers()
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail(
                    "Exa search failed: ${result.body.trim().ifEmpty { "HTTP ${result.code}" }}"
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse Exa response as JSON")
            WebSearchOutcome.Ok(exaNormalizeSearch(data))
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Exa search failed: ${e.message ?: e::class.simpleName}")
        }
    }

    override fun extract(urls: List<String>): List<WebExtractDoc> {
        if (providers.keyFor("exa") == null) {
            return urls.map {
                WebExtractDoc(
                    it, "", "",
                    "EXA_API_KEY environment variable not set. Get your API key at https://exa.ai"
                )
            }
        }
        return try {
            val payload = buildJsonObject {
                put("urls", buildJsonArray { urls.forEach { add(JsonPrimitive(it)) } })
                put("text", true)
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.exa.ai/contents", payload, headers()
            )
            if (result.code >= 400) {
                val msg = "Exa extract failed: ${result.body.trim().ifEmpty { "HTTP ${result.code}" }}"
                return urls.map { WebExtractDoc(it, "", "", msg) }
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return urls.map {
                    WebExtractDoc(it, "", "", "Could not parse Exa response as JSON")
                }
            exaNormalizeExtract(data)
        } catch (e: Exception) {
            val msg = "Exa extract failed: ${e.message ?: e::class.simpleName}"
            urls.map { WebExtractDoc(it, "", "", msg) }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Brave (free) — `plugins/web/brave_free/provider.py`                */
/* ------------------------------------------------------------------ */

/** Brave Search — search-only (free-tier Data-for-Search API, 2k queries/mo). */
internal class BraveBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "brave-free"
    override val displayName: String = "Brave Search (Free)"

    override fun isAvailable(): Boolean = providers.keyFor("brave") != null

    override fun search(query: String, limit: Int): WebSearchOutcome {
        val key = providers.keyFor("brave")
            ?: return WebSearchOutcome.Fail("BRAVE_SEARCH_API_KEY is not set")
        return try {
            val url = "https://api.search.brave.com/res/v1/web/search" +
                "?q=${URLEncoder.encode(query, "UTF-8")}" +
                "&count=${minOf(maxOf(limit, 1), 20)}"
            val result = WebSearchProviders.httpGet(
                url,
                mapOf(
                    "X-Subscription-Token" to key,
                    "Accept" to "application/json"
                ),
                readTimeoutSeconds = 15
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail("Brave Search returned HTTP ${result.code}")
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse Brave Search response as JSON")
            val raw = (data.obj("web")?.arr("results") ?: JsonArray(emptyList()))
                .mapNotNull { it as? JsonObject }
            WebSearchOutcome.Ok(titledRows(raw.take(limit), "description"))
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Could not reach Brave Search: ${e.message ?: e::class.simpleName}")
        }
    }
}

/* ------------------------------------------------------------------ */
/* Perplexity — `plugins/web/perplexity/provider.py`                   */
/* ------------------------------------------------------------------ */

/** Perplexity search natije (asal `_normalize_search_results`). */
internal fun perplexityNormalizeSearch(response: JsonObject): List<WebSearchHit> =
    (response.arr("results") ?: JsonArray(emptyList())).mapNotNull { el ->
        val r = el as? JsonObject ?: return@mapNotNull null
        WebSearchHit(title = r.str("title"), url = r.str("url"), description = r.str("snippet"))
    }

/** Perplexity snippets (asal `_normalize_snippets`) — har URL ke liye ek doc, request order me. */
internal fun perplexityNormalizeSnippets(response: JsonObject, urls: List<String>): List<WebExtractDoc> {
    val byUrl = HashMap<String, JsonObject>()
    (response.arr("results") ?: JsonArray(emptyList())).forEach { el ->
        val r = el as? JsonObject ?: return@forEach
        byUrl[r.str("url")] = r
    }
    return urls.map { url ->
        val result = byUrl[url]
        val text = result?.str("text") ?: ""
        val error = result?.str("error")
        if (!error.isNullOrEmpty() || text.isEmpty()) {
            WebExtractDoc(url, "", text, error?.ifEmpty { null } ?: "no content returned")
        } else {
            WebExtractDoc(url, "", text)
        }
    }
}

/**
 * URL path words se relevance query (asal `_query_for_urls`):
 * `/bloom-filter` → `bloom filter`; khaali path par netloc.
 */
internal fun perplexityQueryForUrls(urls: List<String>): String {
    val words = ArrayList<String>()
    for (url in urls) {
        val parsed = try {
            URI(url)
        } catch (e: Exception) {
            null
        }
        val path = parsed?.path ?: ""
        for (token in path.replace("-", " ").replace("_", " ").replace("/", " ").split(" ")) {
            val lower = token.lowercase()
            if (lower.isNotEmpty() && lower !in words && !lower.all { it.isDigit() }) {
                words.add(lower)
            }
        }
        if (path.trim('/').isEmpty() && parsed?.host != null) {
            words.add(parsed.host)
        }
    }
    return words.joinToString(" ").take(500).ifEmpty { urls.joinToString(" ").take(500) }
}

/** Perplexity — search + snippets extract (managed gateway rasta Android me nahi). */
internal class PerplexityBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "perplexity"
    override val displayName: String = "Perplexity"
    override val supportsExtract: Boolean = true

    override fun isAvailable(): Boolean = providers.keyFor("perplexity") != null

    private fun headers(): Map<String, String> {
        val key = providers.keyFor("perplexity") ?: ""
        return mapOf(
            "Authorization" to "Bearer $key",
            "Content-Type" to "application/json",
            "HTTP-Referer" to "https://hermes-agent.nousresearch.com",
            "X-Title" to "Hermes Agent",
            "User-Agent" to "HermesAgent/Android",
            "X-Pplx-Integration" to "hermes-agent"
        )
    }

    override fun search(query: String, limit: Int): WebSearchOutcome {
        if (providers.keyFor("perplexity") == null) {
            return WebSearchOutcome.Fail(
                "PERPLEXITY_API_KEY is not set. Get a key at https://www.perplexity.ai/account/api"
            )
        }
        return try {
            val payload = buildJsonObject {
                put("query", query)
                put("max_results", minOf(maxOf(limit, 1), 20))
                put("search_context_size", "low")
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.perplexity.ai/search", payload, headers()
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail(
                    result.body.trim().ifEmpty { "HTTP ${result.code}" }
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse Perplexity response as JSON")
            WebSearchOutcome.Ok(perplexityNormalizeSearch(data))
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Perplexity search failed: ${e.message ?: e::class.simpleName}")
        }
    }

    override fun extract(urls: List<String>): List<WebExtractDoc> {
        if (providers.keyFor("perplexity") == null) {
            val msg = "PERPLEXITY_API_KEY is not set. Get a key at " +
                "https://www.perplexity.ai/account/api"
            return urls.map { WebExtractDoc(it, "", "", msg) }
        }
        return try {
            val payload = buildJsonObject {
                put("query", perplexityQueryForUrls(urls))
                put("urls", buildJsonArray { urls.forEach { add(JsonPrimitive(it)) } })
                put("max_tokens", 16384)
                put("max_tokens_per_page", 4096)
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.perplexity.ai/sdk/content/snippets", payload, headers()
            )
            if (result.code >= 400) {
                val msg = result.body.trim().ifEmpty { "HTTP ${result.code}" }
                return urls.map { WebExtractDoc(it, "", "", msg) }
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return urls.map {
                    WebExtractDoc(it, "", "", "Could not parse Perplexity response as JSON")
                }
            perplexityNormalizeSnippets(data, urls)
        } catch (e: Exception) {
            val msg = "Perplexity extract failed: ${e.message ?: e::class.simpleName}"
            urls.map { WebExtractDoc(it, "", "", msg) }
        }
    }
}

/* ------------------------------------------------------------------ */
/* SearXNG — `plugins/web/searxng/provider.py`                         */
/* ------------------------------------------------------------------ */

/** SearXNG — user-hosted instance par search-only (`/search?format=json`). */
internal class SearxngBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "searxng"
    override val displayName: String = "SearXNG"

    override fun isAvailable(): Boolean = providers.searxngUrl() != null

    override fun search(query: String, limit: Int): WebSearchOutcome {
        val base = providers.searxngUrl()?.trimEnd('/')
            ?: return WebSearchOutcome.Fail("SEARXNG_URL is not set")
        return try {
            val url = "$base/search?q=${URLEncoder.encode(query, "UTF-8")}&format=json&pageno=1"
            val result = WebSearchProviders.httpGet(
                url, mapOf("Accept" to "application/json"), readTimeoutSeconds = 15
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail("SearXNG returned HTTP ${result.code}")
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse SearXNG response as JSON")
            val raw = (data.arr("results") ?: JsonArray(emptyList()))
                .mapNotNull { it as? JsonObject }
            // Score se sort (descending), phir limit tak kaato (asal jaisa).
            WebSearchOutcome.Ok(titledRows(searxngSortResults(raw).take(limit), "content"))
        } catch (e: Exception) {
            WebSearchOutcome.Fail(
                "Could not reach SearXNG at $base: ${e.message ?: e::class.simpleName}"
            )
        }
    }
}

/**
 * SearXNG natije score se sort karo (descending, stable — asal jaisa).
 * Score na ho ya number na ban sake toh 0.0 (asal `float(...)` waha
 * galti karta hai; yaha poori search fail karne se behtar hai).
 */
internal fun searxngSortResults(raw: List<JsonObject>): List<JsonObject> =
    raw.sortedByDescending { r ->
        (r["score"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0
    }

/* ------------------------------------------------------------------ */
/* DDGS — `plugins/web/ddgs/provider.py` (yaha WebTools.kt se aaya)    */
/* ------------------------------------------------------------------ */

/** HTML entity decode + tag saaf karke saaf text (WebTools.kt se — dono jagah istemal). */
internal fun htmlToPlainText(fragment: String): String {
    var text = fragment.replace(Regex("<[^>]+>"), " ")
    text = decodeHtmlEntities(text)
    return text.replace(Regex("\\s+"), " ").trim()
}

/** Aam HTML entities decode karo (numeric pehle, `&amp;` sabse aakhir me). */
internal fun decodeHtmlEntities(text: String): String {
    // `Character.toChars` — astral-plane code point (emoji jaise,
    // `&#128512;`) ke liye surrogate pair chahiye; `toChar()` use
    // kaat deta hai (purani WebTools.kt wali kami).
    var out = Regex("&#(\\d+);").replace(text) { m ->
        val code = m.groupValues[1].toIntOrNull()
        if (code != null && code in 1..0x10FFFF) String(Character.toChars(code)) else " "
    }
    out = Regex("&#[xX]([0-9a-fA-F]+);").replace(out) { m ->
        val code = m.groupValues[1].toIntOrNull(16)
        if (code != null && code in 1..0x10FFFF) String(Character.toChars(code)) else " "
    }
    out = out.replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
    return out
}

/**
 * Kisi class nishaan wale `<a>` tag dhundo — (href, andar ka HTML)
 * jodiya lautao. `classMarker` khaali ho toh saare anchor.
 */
internal fun findAnchors(html: String, classMarker: String): List<Pair<String, String>> {
    val tagRegex = Regex("<a\\b[^>]*>")
    val hrefRegex = Regex("href=\"([^\"]+)\"")
    val out = ArrayList<Pair<String, String>>()
    for (match in tagRegex.findAll(html)) {
        val tag = match.value
        if (classMarker.isNotEmpty() && !tag.contains(classMarker)) continue
        val href = hrefRegex.find(tag)?.groupValues?.get(1) ?: continue
        val closeIdx = html.indexOf("</a>", match.range.last + 1)
        if (closeIdx < 0) continue
        val inner = html.substring(match.range.last + 1, closeIdx)
        out.add(href to inner)
    }
    return out
}

/** DDG ke redirect link (`uddg=`) ko asal URL me badlo. */
internal fun resolveDuckDuckGoUrl(href: String): String {
    val decoded = decodeHtmlEntities(href)
    val marker = decoded.indexOf("uddg=")
    if (marker >= 0) {
        var raw = decoded.substring(marker + 5)
        val amp = raw.indexOf('&')
        if (amp >= 0) raw = raw.substring(0, amp)
        return try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (e: Exception) {
            raw
        }
    }
    return if (decoded.startsWith("//")) "https:$decoded" else decoded
}

/** `html.duckduckgo.com` ke natije: `result__a` link + `result__snippet`. */
internal fun parseDdgsHtmlEndpoint(html: String, limit: Int): List<WebSearchHit> {
    val links = findAnchors(html, "result__a")
    val snippets = findAnchors(html, "result__snippet")
    val hits = ArrayList<WebSearchHit>()
    for ((index, link) in links.withIndex()) {
        val url = resolveDuckDuckGoUrl(link.first)
        val title = htmlToPlainText(link.second)
        if (url.isBlank() || title.isBlank()) continue
        val description = snippets.getOrNull(index)
            ?.let { htmlToPlainText(it.second) } ?: ""
        hits.add(WebSearchHit(title = title, url = url, description = description))
        if (hits.size >= limit) break
    }
    return hits
}

/** Lite endpoint rescue: sirf `uddg=` wale bahari link, snippet nahi milta. */
internal fun parseDdgsLiteEndpoint(html: String, limit: Int): List<WebSearchHit> {
    val anchors = findAnchors(html, "")
    val hits = ArrayList<WebSearchHit>()
    val seen = HashSet<String>()
    for (anchor in anchors) {
        if (!anchor.first.contains("uddg=")) continue
        val url = resolveDuckDuckGoUrl(anchor.first)
        val title = htmlToPlainText(anchor.second)
        if (url.isBlank() || title.isBlank()) continue
        if (!seen.add(url)) continue
        hits.add(WebSearchHit(title = title, url = url, description = ""))
        if (hits.size >= limit) break
    }
    return hits
}

/** DuckDuckGo keyless search (asal ddgs provider ka Android roop — HTML endpoints). */
internal class DdgsBackend : WebSearchBackend {
    override val name: String = "ddgs"
    override val displayName: String = "DuckDuckGo (ddgs)"

    /** Keyless rasta hamesha uplabdh hai. */
    override fun isAvailable(): Boolean = true

    override fun search(query: String, limit: Int): WebSearchOutcome {
        return try {
            val hits = searchDuckDuckGo(query, limit)
            if (hits.isEmpty()) {
                WebSearchOutcome.Fail(
                    "DuckDuckGo search failed: koi natija nahi mila — search backend " +
                        "se jawab nahi aaya (network band hai ya backend ne roka)."
                )
            } else {
                WebSearchOutcome.Ok(hits)
            }
        } catch (e: Exception) {
            WebSearchOutcome.Fail(
                "DuckDuckGo search failed: ${e.message ?: e::class.simpleName}"
            )
        }
    }

    /** HTML endpoint pehle, lite endpoint rescue ke roop me. */
    private fun searchDuckDuckGo(query: String, limit: Int): List<WebSearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val htmlBody = try {
            WebSearchProviders.httpGet(
                "https://html.duckduckgo.com/html/?q=$encoded", emptyMap(),
                readTimeoutSeconds = 30
            ).body
        } catch (e: Exception) {
            null
        }
        if (htmlBody != null) {
            val hits = parseDdgsHtmlEndpoint(htmlBody, limit)
            if (hits.isNotEmpty()) return hits
        }
        val liteBody = try {
            WebSearchProviders.httpGet(
                "https://lite.duckduckgo.com/lite/?q=$encoded", emptyMap(),
                readTimeoutSeconds = 30
            ).body
        } catch (e: Exception) {
            null
        }
        if (liteBody != null) {
            return parseDdgsLiteEndpoint(liteBody, limit)
        }
        return emptyList()
    }
}

/* ------------------------------------------------------------------ */
/* Firecrawl — `plugins/web/firecrawl/provider.py`                     */
/* ------------------------------------------------------------------ */

/**
 * Firecrawl search natije — SDK/direct/gateway response shapes
 * (asal `_extract_web_search_results`): `data` list, ya `data.web` /
 * `data.results`, ya `web` / `results`.
 */
internal fun firecrawlExtractWebResults(response: JsonElement): List<JsonObject> {
    fun normalizeList(values: JsonElement?): List<JsonObject> {
        val arr = values as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it as? JsonObject }
    }
    if (response is JsonObject) {
        val data = response["data"]
        if (data is JsonArray) return normalizeList(data)
        if (data is JsonObject) {
            val web = normalizeList(data["web"])
            if (web.isNotEmpty()) return web
            val results = normalizeList(data["results"])
            if (results.isNotEmpty()) return results
        }
        val web = normalizeList(response["web"])
        if (web.isNotEmpty()) return web
        val results = normalizeList(response["results"])
        if (results.isNotEmpty()) return results
    }
    return emptyList()
}

/** Firecrawl scrape payload (asal `_extract_scrape_payload`): `data` dict ho toh wahi. */
internal fun firecrawlExtractScrapePayload(scrapeResult: JsonElement): JsonObject {
    val plain = scrapeResult as? JsonObject ?: return buildJsonObject {}
    val data = plain["data"]
    return if (data is JsonObject) data else plain
}

/** Firecrawl — search + extract (keyed, self-hosted URL, ya opt-in keyless cloud). */
internal class FirecrawlBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "firecrawl"
    override val displayName: String = "Firecrawl"
    override val supportsExtract: Boolean = true

    override fun isAvailable(): Boolean =
        providers.keyFor("firecrawl") != null || providers.selectedProviderName() == "firecrawl"

    private fun apiUrl(): String = "https://api.firecrawl.dev"

    private fun headers(): Map<String, String> {
        val key = providers.keyFor("firecrawl")
        return if (key != null) {
            mapOf("Content-Type" to "application/json", "Authorization" to "Bearer $key")
        } else {
            mapOf("Content-Type" to "application/json")
        }
    }

    override fun search(query: String, limit: Int): WebSearchOutcome {
        if (providers.keyFor("firecrawl") == null &&
            providers.selectedProviderName() != "firecrawl"
        ) {
            return WebSearchOutcome.Fail(
                "Web tools are not configured. Set FIRECRAWL_API_KEY for cloud " +
                    "Firecrawl or select Firecrawl for keyless cloud search."
            )
        }
        return try {
            val payload = buildJsonObject {
                put("query", query)
                put("limit", minOf(limit, WEB_SEARCH_LIMIT_CAP))
            }
            val result = WebSearchProviders.httpPostJson(
                "${apiUrl()}/v2/search", payload, headers()
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail(
                    "Firecrawl search failed: HTTP ${result.code}: " +
                        result.body.trim().take(300)
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse Firecrawl response as JSON")
            val rows = firecrawlExtractWebResults(data)
            WebSearchOutcome.Ok(rows.map { r ->
                WebSearchHit(
                    title = r.str("title"), url = r.str("url"),
                    description = r.str("description").ifEmpty { r.str("content") }
                )
            })
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Firecrawl search failed: ${e.message ?: e::class.simpleName}")
        }
    }

    override fun extract(urls: List<String>): List<WebExtractDoc> {
        if (providers.keyFor("firecrawl") == null &&
            providers.selectedProviderName() != "firecrawl"
        ) {
            val msg = "Web tools are not configured. Set FIRECRAWL_API_KEY for cloud " +
                "Firecrawl or select Firecrawl for keyless cloud extract."
            return urls.map { WebExtractDoc(it, "", "", msg) }
        }
        return urls.map { url -> scrapeOne(url) }
    }

    /** Ek URL scrape karo (asal `_scrape_one` — 60s timeout, markdown pehle). */
    private fun scrapeOne(url: String): WebExtractDoc {
        return try {
            val payload = buildJsonObject {
                put("url", url)
                put("formats", buildJsonArray {
                    add(JsonPrimitive("markdown"))
                    add(JsonPrimitive("html"))
                })
                put("timeout", 60000)
            }
            val result = WebSearchProviders.httpPostJson(
                "${apiUrl()}/v2/scrape", payload, headers()
            )
            if (result.code >= 400) {
                // Asal SDK rasta bhi yahi deta hai: "HTTP <code>: <body[:300]>".
                return WebExtractDoc(
                    url, "", "",
                    "HTTP ${result.code}: ${result.body.trim().take(300)}"
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebExtractDoc(url, "", "", "Could not parse Firecrawl response as JSON")
            val scrapePayload = firecrawlExtractScrapePayload(data)
            val metadata = scrapePayload.obj("metadata") ?: buildJsonObject {}
            val title = metadata.str("title")
            val finalUrl = metadata.str("sourceURL").ifEmpty { url }
            if (isPrivateHostUrl(finalUrl)) {
                return WebExtractDoc(
                    finalUrl, title, "",
                    "Blocked: URL targets a private or internal network address"
                )
            }
            val markdown = scrapePayload.str("markdown")
            val html = scrapePayload.str("html")
            val content = markdown.ifEmpty { html }
            WebExtractDoc(finalUrl, title, content)
        } catch (e: Exception) {
            // Asal `_scrape_one` bhi raw exception text deta hai (koi prefix nahi).
            WebExtractDoc(url, "", "", e.message ?: e::class.simpleName ?: "unknown error")
        }
    }

    /** Private/internal host ki jaanch (WebTools.kt ke SSRF niyam jaisi). */
    private fun isPrivateHostUrl(url: String): Boolean {
        val host = try {
            URI(url).host
        } catch (e: Exception) {
            null
        } ?: return true
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h.endsWith(".local")) return true
        if (h == "::1" || h == "0.0.0.0") return true
        if (h.startsWith("127.") || h.startsWith("10.") ||
            h.startsWith("192.168.") || h.startsWith("169.254.") ||
            h.startsWith("0.")
        ) {
            return true
        }
        if (h.startsWith("172.")) {
            val second = h.split(".").getOrNull(1)?.toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        return false
    }
}

/* ------------------------------------------------------------------ */
/* Parallel — `plugins/web/parallel/provider.py` (SDK ki jagah REST)   */
/* ------------------------------------------------------------------ */

/** Parallel search natije (asal: `web_hit(url, title, excerpts.join(" "))`). */
internal fun parallelNormalizeSearch(response: JsonObject): List<WebSearchHit> =
    (response.arr("results") ?: JsonArray(emptyList())).mapNotNull { el ->
        val r = el as? JsonObject ?: return@mapNotNull null
        val excerpts = (r.arr("excerpts") ?: JsonArray(emptyList()))
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .joinToString(" ")
        WebSearchHit(title = r.str("title"), url = r.str("url"), description = excerpts)
    }

/** Parallel extract (asal: results + errors). */
internal fun parallelNormalizeExtract(response: JsonObject): List<WebExtractDoc> {
    val docs = ArrayList<WebExtractDoc>()
    (response.arr("results") ?: JsonArray(emptyList())).forEach { el ->
        val r = el as? JsonObject ?: return@forEach
        val excerpts = (r.arr("excerpts") ?: JsonArray(emptyList()))
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val content = r.str("full_content").ifEmpty { excerpts.joinToString("\n\n") }
        docs.add(WebExtractDoc(url = r.str("url"), title = r.str("title"), content = content))
    }
    (response.arr("errors") ?: JsonArray(emptyList())).forEach { el ->
        val e = el as? JsonObject ?: return@forEach
        val error = e.str("content").ifEmpty { e.str("error_type") }
            .ifEmpty { "extraction failed" }
        docs.add(WebExtractDoc(url = e.str("url"), title = "", content = "", error = error))
    }
    return docs
}

/** Parallel.ai — search + extract (REST; SDK wala `Parallel(api_key)` yahi JSON deta hai). */
internal class ParallelBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "parallel"
    override val displayName: String = "Parallel"
    override val supportsExtract: Boolean = true

    override fun isAvailable(): Boolean = providers.keyFor("parallel") != null

    private fun headers(): Map<String, String> {
        val key = providers.keyFor("parallel") ?: ""
        return mapOf("x-api-key" to key)
    }

    override fun search(query: String, limit: Int): WebSearchOutcome {
        if (providers.keyFor("parallel") == null) {
            return WebSearchOutcome.Fail(
                "PARALLEL_API_KEY environment variable not set. Get your API key at https://parallel.ai"
            )
        }
        return try {
            val payload = buildJsonObject {
                put("search_queries", buildJsonArray { add(JsonPrimitive(query)) })
                put("objective", query)
                put("mode", "agentic")
                put("max_results", minOf(limit, WEB_SEARCH_LIMIT_CAP))
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.parallel.ai/v1beta/search", payload, headers()
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail(
                    "Parallel search failed: ${result.body.trim().ifEmpty { "HTTP ${result.code}" }}"
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse Parallel response as JSON")
            WebSearchOutcome.Ok(parallelNormalizeSearch(data))
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Parallel search failed: ${e.message ?: e::class.simpleName}")
        }
    }

    override fun extract(urls: List<String>): List<WebExtractDoc> {
        if (providers.keyFor("parallel") == null) {
            return urls.map {
                WebExtractDoc(
                    it, "", "",
                    "PARALLEL_API_KEY environment variable not set. Get your API key at https://parallel.ai"
                )
            }
        }
        return try {
            val payload = buildJsonObject {
                put("urls", buildJsonArray { urls.forEach { add(JsonPrimitive(it)) } })
                put("full_content", true)
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.parallel.ai/v1beta/extract", payload, headers()
            )
            if (result.code >= 400) {
                val msg = "Parallel extract failed: ${result.body.trim().ifEmpty { "HTTP ${result.code}" }}"
                return urls.map { WebExtractDoc(it, "", "", msg) }
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return urls.map {
                    WebExtractDoc(it, "", "", "Could not parse Parallel response as JSON")
                }
            parallelNormalizeExtract(data)
        } catch (e: Exception) {
            val msg = "Parallel extract failed: ${e.message ?: e::class.simpleName}"
            urls.map { WebExtractDoc(it, "", "", msg) }
        }
    }
}

/* ------------------------------------------------------------------ */
/* OpenAI native — `plugins/web/openai_native/provider.py` (marker)    */
/* ------------------------------------------------------------------ */

/** OpenAI native — marker provider: `search()` hamesha wahi unsupported sandesh deta hai. */
internal class OpenAiNativeBackend : WebSearchBackend {
    override val name: String = "openai-native"
    override val displayName: String = "OpenAI Native Web Search (Codex Responses)"

    /** Android par openai-codex OAuth nahi hai — kabhi available nahi. */
    override fun isAvailable(): Boolean = false

    override fun search(query: String, limit: Int): WebSearchOutcome =
        WebSearchOutcome.Fail(OPENAI_NATIVE_UNSUPPORTED_MSG)
}

internal const val OPENAI_NATIVE_UNSUPPORTED_MSG: String =
    "openai-native declares OpenAI's server-side web_search tool; it cannot run as a " +
        "client-side search and requires the Codex Responses transport (provider " +
        "openai-codex). For client-side search use firecrawl (default) or another backend."

/* ------------------------------------------------------------------ */
/* Keenable — `plugins/web/keenable/provider.py`                       */
/* ------------------------------------------------------------------ */

/** Keenable search natije (asal: `web_hit(url, title, snippet or description)`). */
internal fun keenableNormalizeSearch(response: JsonObject): List<WebSearchHit> =
    (response.arr("results") ?: JsonArray(emptyList())).mapNotNull { el ->
        val r = el as? JsonObject ?: return@mapNotNull null
        WebSearchHit(
            title = r.str("title"), url = r.str("url"),
            description = r.str("snippet").ifEmpty { r.str("description") }
        )
    }

/** Keenable — search + fetch (keyed, ya keyless free tier bina key ke). */
internal class KeenableBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "keenable"
    override val displayName: String = "Keenable"
    override val supportsExtract: Boolean = true

    /** Keyless tier hamesha uplabdh hai (asal `KEYLESS = True`). */
    override fun isAvailable(): Boolean = true

    private fun headers(): Map<String, String> {
        val headers = HashMap<String, String>()
        headers["X-Keenable-Title"] = "hermes-agent"
        providers.keyFor("keenable")?.let { headers["Authorization"] = "Bearer $it" }
        return headers
    }

    override fun search(query: String, limit: Int): WebSearchOutcome {
        return try {
            val payload = buildJsonObject {
                put("query", query)
                put("max_results", minOf(maxOf(limit, 1), WEB_SEARCH_LIMIT_CAP))
            }
            val result = WebSearchProviders.httpPostJson(
                "https://api.keenable.ai/v1/search", payload, headers()
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail(
                    "Keenable search failed: ${result.body.trim().ifEmpty { "HTTP ${result.code}" }}"
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse Keenable response as JSON")
            WebSearchOutcome.Ok(keenableNormalizeSearch(data))
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Keenable search failed: ${e.message ?: e::class.simpleName}")
        }
    }

    override fun extract(urls: List<String>): List<WebExtractDoc> {
        return urls.map { url -> fetchOne(url) }
    }

    /** Ek URL fetch karo (asal: GET /v1/fetch). */
    private fun fetchOne(url: String): WebExtractDoc {
        return try {
            val encoded = URLEncoder.encode(url, "UTF-8")
            val result = WebSearchProviders.httpGet(
                "https://api.keenable.ai/v1/fetch?url=$encoded", headers()
            )
            if (result.code >= 400) {
                return WebExtractDoc(
                    url, "", "",
                    "Keenable extract failed: ${result.body.trim().ifEmpty { "HTTP ${result.code}" }}"
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebExtractDoc(url, "", "", "Could not parse Keenable response as JSON")
            keenableNormalizeFetch(data, url)
        } catch (e: Exception) {
            WebExtractDoc(
                url, "", "",
                "Keenable extract failed: ${e.message ?: e::class.simpleName}"
            )
        }
    }
}

/** Keenable fetch natija (asal: `document(data.url or url, title, content)`). */
internal fun keenableNormalizeFetch(data: JsonObject, requestUrl: String): WebExtractDoc =
    WebExtractDoc(
        url = data.str("url").ifEmpty { requestUrl },
        title = data.str("title"),
        content = data.str("content")
    )

/* ------------------------------------------------------------------ */
/* xAI — `plugins/web/xai/provider.py` (Grok web_search, Responses API) */
/* ------------------------------------------------------------------ */

/** xAI web prompt (asal `_build_prompt` — JSON object maango, prose/fence mana). */
internal fun xaiWebBuildPrompt(query: String, limit: Int): String {
    return "Use the web_search tool to find current information for the query below, then respond with ONLY a single " +
        "JSON object — no prose, no markdown fences, no inline citation links — matching this exact schema:\n\n" +
        "{\"results\": [{\"title\": \"string\", \"url\": \"string\", \"description\": \"1-2 sentence summary\"}]}\n\n" +
        "Return at most $limit results, ordered by relevance, with absolute https:// URLs. If no usable results exist, return " +
        "{\"results\": []}.\n\n" +
        "Query: $query"
}

/** Responses payload se (text blocks, annotations) nikalo (asal `_collect_output_text`). */
internal fun xaiWebCollectOutputText(responseData: JsonObject): Pair<List<String>, List<JsonObject>> {
    val textBlocks = ArrayList<String>()
    val annotations = ArrayList<JsonObject>()
    val output = responseData.arr("output") ?: JsonArray(emptyList())
    for (item in output) {
        val itemObj = item as? JsonObject ?: continue
        if (itemObj.str("type") != "message") continue
        val content = itemObj.arr("content") ?: continue
        for (chunk in content) {
            val chunkObj = chunk as? JsonObject ?: continue
            if (chunkObj.str("type") != "output_text") continue
            val text = chunkObj.str("text")
            if (text.isNotBlank()) textBlocks.add(text)
            (chunkObj.arr("annotations") ?: JsonArray(emptyList())).forEach { ann ->
                (ann as? JsonObject)?.let { annotations.add(it) }
            }
        }
    }
    return textBlocks to annotations
}

private val XAI_JSON_BLOCK_RE = Regex("""\{[\s\S]*\}""")

/**
 * Text block se `{"results": [...]}` parse karo (asal `_try_parse_json_results`):
 * pehle poori string, phir regex-matched block.
 */
internal fun xaiWebTryParseJsonResults(text: String, limit: Int): List<WebSearchHit>? {
    val match = XAI_JSON_BLOCK_RE.find(text)?.value
    val candidates = ArrayList<String>()
    candidates.add(text)
    if (match != null && match != text) candidates.add(match)
    for (candidate in candidates) {
        val parsed = try {
            Json.parseToJsonElement(candidate).jsonObject
        } catch (e: Exception) {
            continue
        }
        val results = parsed.arr("results") ?: continue
        val normalized = ArrayList<WebSearchHit>()
        for (row in results.take(limit)) {
            val rowObj = row as? JsonObject ?: continue
            val url = rowObj.str("url").trim()
            if (url.isNotEmpty()) {
                normalized.add(
                    WebSearchHit(
                        title = rowObj.str("title").trim(),
                        url = url,
                        description = rowObj.str("description").trim()
                    )
                )
            }
        }
        if (normalized.isNotEmpty()) return normalized
    }
    return null
}

/**
 * `url_citation` annotations se fallback rows (asal `_results_from_annotations`):
 * URL + ~200 chars pehle wala text description me.
 */
internal fun xaiWebResultsFromAnnotations(
    annotations: List<JsonObject>,
    joinedText: String,
    limit: Int
): List<WebSearchHit> {
    val seen = HashSet<String>()
    val results = ArrayList<WebSearchHit>()
    for (ann in annotations) {
        if (ann.str("type") != "url_citation") continue
        val url = ann.str("url").trim()
        if (url.isEmpty() || !seen.add(url)) continue
        var description = ""
        val start = (ann["start_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val end = (ann["end_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        if (start != null && end != null && start >= 0 && start < end && end <= joinedText.length) {
            description = joinedText.substring(maxOf(0, start - 200), start).trim()
            if (description.length > 200) description = description.takeLast(200).trim()
        }
        results.add(WebSearchHit(title = "", url = url, description = description))
        if (results.size >= limit) break
    }
    return results
}

/**
 * xAI natije — kram: (1) output_text me JSON object, (2) annotations,
 * (3) raw `citations` list (asal `_extract_results`).
 */
internal fun xaiWebExtractResults(responseData: JsonObject, limit: Int): List<WebSearchHit> {
    val (textBlocks, annotations) = xaiWebCollectOutputText(responseData)
    for (block in textBlocks) {
        val parsed = xaiWebTryParseJsonResults(block, limit)
        if (parsed != null) return parsed
    }
    if (annotations.isNotEmpty()) {
        val fromAnn = xaiWebResultsFromAnnotations(annotations, textBlocks.joinToString("\n"), limit)
        if (fromAnn.isNotEmpty()) return fromAnn
    }
    val citations = responseData.arr("citations") ?: JsonArray(emptyList())
    return citations.take(limit).mapNotNull { el ->
        val u = (el as? JsonPrimitive)?.contentOrNull?.trim()
        if (u.isNullOrEmpty()) null else WebSearchHit(title = "", url = u, description = "")
    }
}

/** xAI Web Search — Grok ke server-side `web_search` tool se (xAI key chahiye). */
internal class XaiWebBackend(private val providers: WebSearchProviders) : WebSearchBackend {
    override val name: String = "xai"
    override val displayName: String = "xAI Web Search (Grok)"

    /** xAI chuna ho + uski key ho — wahi niyam jo `XSearchTool` me hai. */
    override fun isAvailable(): Boolean = isXaiSelected() && xaiApiKey() != null

    override fun search(query: String, limit: Int): WebSearchOutcome {
        val apiKey = xaiApiKey()
            ?: return WebSearchOutcome.Fail(
                "No xAI credentials found. Run `hermes auth` to sign in with xAI Grok OAuth, " +
                    "or set XAI_API_KEY."
            )
        val safeLimit = minOf(maxOf(limit, 1), 100)
        val baseUrl = selectedProfile()?.let { providers.baseUrlFor(it) }
            ?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: XAI_BASE_URL
        return try {
            val payload = buildJsonObject {
                put("model", "grok-build-0.1")
                put("input", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", xaiWebBuildPrompt(query, safeLimit))
                    })
                })
                put("tools", buildJsonArray {
                    add(buildJsonObject { put("type", "web_search") })
                })
                put("include", buildJsonArray { add(JsonPrimitive("no_inline_citations")) })
            }
            val result = WebSearchProviders.httpPostJson(
                "$baseUrl/responses", payload,
                mapOf(
                    "Authorization" to "Bearer $apiKey",
                    "Content-Type" to "application/json",
                    "User-Agent" to "Hermes-Agent/Android"
                ),
                readTimeoutSeconds = 90
            )
            if (result.code >= 400) {
                return WebSearchOutcome.Fail(
                    "xAI web search returned HTTP ${result.code}: " +
                        result.body.trim().take(300)
                )
            }
            val data = WebSearchProviders.parseBodyObject(result.body)
                ?: return WebSearchOutcome.Fail("Could not parse xAI Responses API reply as JSON")
            val apiError = data.obj("error")
            if (apiError != null) {
                val msg = apiError.str("message").ifEmpty { apiError.str("code") }
                    .ifEmpty { "unknown error" }
                return WebSearchOutcome.Fail("xAI returned an error: $msg")
            }
            WebSearchOutcome.Ok(xaiWebExtractResults(data, safeLimit))
        } catch (e: Exception) {
            WebSearchOutcome.Fail("Could not reach xAI: ${e.message ?: e::class.simpleName}")
        }
    }

    /** Chune hue xAI profile ki key (x_search wale niyam jaisi). */
    private fun xaiApiKey(): String? {
        val profile = selectedProfile() ?: return null
        return providers.selectedProfileKey(profile.id)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun selectedProfile() =
        ProviderRegistry.find(providers.selectedProviderId())

    private fun isXaiSelected(): Boolean {
        val profile = selectedProfile() ?: return false
        val host = hostOf(providers.baseUrlFor(profile))
        return host == "api.x.ai" || host.endsWith(".api.x.ai")
    }

    private fun hostOf(baseUrl: String): String {
        return try {
            val raw = baseUrl.trim()
            val uri = URI(if ("://" in raw) raw else "//$raw")
            (uri.host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }
}
