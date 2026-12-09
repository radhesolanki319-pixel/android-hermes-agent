package com.hermes.agent.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Web tools — PARITY_LIST §6a: `web_search` + `web_extract`.
 *
 * Asal roop: `tools/web_tools.py` — waha search/extract **provider
 * plugins** ke peeche hain (Tavily, Exa, Firecrawl, ... — §12 ke 11
 * web providers), aur tool tabhi dikhta hai jab koi provider key ke
 * saath ya **keyless** uplabdh ho (`check_web_api_key`).
 *
 * Native roop ka niyam (pakka):
 * - **Koi key hardcode nahi, koi default provider/model nahi.**
 * - Search/extract `WebSearchProviders` (§12, `WebSearchProviders.kt`)
 *   se chalte hain: chuna hua backend (config se) uplabdh ho toh wahi,
 *   warna **keyless DDGS** (DuckDuckGo HTML endpoint, rescue lite).
 *   Kuch chuna na ho toh pehle wala vyavhaar hi rehta hai.
 * - Extract me chuna provider uplabdh na ho toh seedha page fetch
 *   (neeche wala rasta) chalta hai — wahi purana vyavhaar.
 * - Natije ka aakaar asal jaisa rakha hai:
 *   search → `{"success", "data": {"web": [{title, url,
 *   description, position}]}}`;
 *   extract → `{"success", "results": [{url, title, content,
 *   error?}]}`.
 * - Extract me asal wali suraksha bhi hai: private/internal network
 *   wale URL mana (SSRF), URL me secret wali query ho toh mana.
 *   PDF abhi native me nahi padh sakte — saaf galti aati hai.
 */

/** Dono web tools ka saajha HTTP client (OkHttp — Kadam 2 se maujud). */
private object WebHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    class FetchResult(val code: Int, val contentType: String, val body: String)

    /** GET karke body text lao; network galti par exception (caller sambhalega). */
    fun get(url: String, accept: String): FetchResult {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", accept)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val bodyText = response.body?.string() ?: ""
            val ct = response.header("Content-Type") ?: ""
            return FetchResult(response.code, ct, bodyText)
        }
    }
}

/**
 * `web_search` tool — PARITY_LIST §6a.
 *
 * `WebSearchProviders` se: chuna hua backend (config) uplabdh ho toh
 * wahi, warna keyless DDGS (DuckDuckGo HTML endpoint, rescue lite).
 * Kuch na mile toh saaf galti — jhootha natija kabhi nahi.
 */
class WebSearchTool(private val providers: WebSearchProviders) : ToolHandler {

    override val name: String = "web_search"
    override val description: String =
        "Search the web for information. Returns results with titles, URLs, and descriptions. " +
            "The query is passed through to the search backend, so operators such as " +
            "site:domain, filetype:pdf, intitle:word, -term, and \"exact phrase\" may work."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "query": {"type": "string", "description": "The search query to look up on the web. You may include backend-supported operators such as site:example.com, filetype:pdf, intitle:word, -term, or \"exact phrase\"."},
            "limit": {"type": "integer", "description": "Maximum number of results to return. Defaults to 5.", "minimum": 1, "maximum": 100, "default": 5}
          },
          "required": ["query"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    /** Keyless rasta hamesha uplabdh hai (asal `check_fn` ka keyless niyam). */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val query = with(ToolJson) { args.string("query") }?.trim()
        if (query.isNullOrEmpty()) {
            return@withContext ToolJson.error("query is required")
        }
        val limit = (with(ToolJson) { args.int("limit", 5) } ?: 5).coerceIn(1, 30)
        val outcome = try {
            providers.search(query, limit)
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "Error searching web: ${e.message ?: e::class.simpleName}"
            )
        }
        val hits = when (outcome) {
            is WebSearchOutcome.Ok -> outcome.hits
            is WebSearchOutcome.Fail -> return@withContext ToolJson.error(outcome.error)
        }
        if (hits.isEmpty()) {
            return@withContext ToolJson.error(
                "web_search: koi natija nahi mila — search backend se jawab nahi aaya " +
                    "(network band hai ya backend ne roka). Thodi der baad dobara koshish karo."
            )
        }
        // Saara data pehle se taiyaar hai — builder ke andar koi
        // network/suspend kaam nahi (purani build galtiyon se seekha).
        ToolJson.ok {
            put("data", buildJsonObject {
                put("web", buildJsonArray {
                    hits.forEachIndexed { index, hit ->
                        add(buildJsonObject {
                            put("title", hit.title)
                            put("url", hit.url)
                            put("description", hit.description)
                            put("position", index + 1)
                        })
                    }
                })
            })
        }
    }
}

/** Ek extract natija (asal aakaar: url/title/content/error). */
private data class ExtractEntry(
    val url: String,
    val title: String,
    val content: String,
    val error: String?
)

/**
 * `web_extract` tool — PARITY_LIST §6a.
 *
 * Page fetch karke uska asal text nikalo: script/style/nav/header/
 * footer/form hata kar, `<main>`/`<article>` ko pehle rakh kar,
 * block tag par nayi line. Bada page ho toh asal jaisa head+tail
 * kaata jata hai (`char_limit`, default 15000).
 *
 * Chuna hua provider (`WebSearchProviders.extractBackend()`) uplabdh
 * ho toh extract usi se hota hai (asal `_extract_via_provider`
 * jaisa); warna seedha page fetch (neeche wala rasta).
 */
class WebExtractTool(private val providers: WebSearchProviders) : ToolHandler {

    override val name: String = "web_extract"
    override val description: String =
        "Extract content from web page URLs. Returns clean page content in text form " +
            "(no summarization — fast). Pages within the char budget (default 15000) return " +
            "whole; larger pages return a head+tail window with a note. Inline images appear " +
            "as [IMAGE: alt] placeholders."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "urls": {"type": "array", "items": {"type": "string"}, "description": "List of URLs to extract content from (max 5 URLs per call)", "maxItems": 5},
            "char_limit": {"type": "integer", "description": "Optional per-page character budget sent back (default 15000). Pages larger than this are head+tail truncated.", "minimum": 2000}
          },
          "required": ["urls"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val urls = parseUrls(args)
        if (urls.isEmpty()) {
            return@withContext ToolJson.error("urls is required (kam se kam ek URL do)")
        }
        val charLimit = (with(ToolJson) { args.int("char_limit", 15000) } ?: 15000)
            .coerceIn(2000, 50000)
        // Saare page pehle fetch kar lo — builder ke andar koi
        // network/suspend kaam nahi.
        val backend = providers.extractBackend()
        val entries = if (backend != null) {
            extractViaProvider(backend, urls, charLimit)
        } else {
            urls.map { url -> extractOne(url, charLimit) }
        }
        ToolJson.ok {
            put("results", buildJsonArray {
                for (entry in entries) {
                    add(buildJsonObject {
                        put("url", entry.url)
                        put("title", entry.title)
                        put("content", entry.content)
                        val err = entry.error
                        if (err != null) put("error", err)
                    })
                }
            })
        }
    }

    /** `urls` array padho; ek akela string aaye toh use bhi maan lo. */
    private fun parseUrls(args: JsonObject): List<String> {
        val element = args["urls"]
        val raw: List<String> = when (element) {
            is JsonArray -> element.mapNotNull { item ->
                (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            is JsonPrimitive -> element.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { listOf(it) } ?: emptyList()
            else -> emptyList()
        }
        return raw.take(MAX_URLS)
    }

    /** Chune hue provider se extract (asal `_extract_via_provider` jaisa). */
    private fun extractViaProvider(
        backend: WebSearchBackend,
        urls: List<String>,
        charLimit: Int
    ): List<ExtractEntry> {
        // Suraksha jaanch pehle (seedha rasta jaisi) — provider ko
        // private/secret URL kabhi nahi bhejte.
        val safe = ArrayList<String>()
        val blocked = HashMap<String, ExtractEntry>()
        for (url in urls) {
            val reason = urlBlockReason(url)
            if (reason != null) blocked[url] = ExtractEntry(url, "", "", reason)
            else safe.add(url)
        }
        val docs = if (safe.isNotEmpty()) {
            try {
                backend.extract(safe)
            } catch (e: Exception) {
                safe.map {
                    WebExtractDoc(
                        it, "", "",
                        "Extract fail: ${e.message ?: e::class.simpleName}"
                    )
                }
            }
        } else emptyList()
        val byUrl = docs.associateBy { it.url }
        return urls.map { url ->
            blocked[url] ?: run {
                val doc = byUrl[url]
                if (doc == null) {
                    ExtractEntry(url, "", "", "Provider ne is URL ka natija nahi diya")
                } else {
                    ExtractEntry(
                        url, doc.title,
                        truncateHeadTail(doc.content, charLimit), doc.error
                    )
                }
            }
        }
    }

    /** URL ki suraksha jaanch — mana ho toh wajah, warna null. */
    private fun urlBlockReason(url: String): String? {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "Blocked: sirf http/https URL chalega"
        }
        val host = try {
            URI(url).host
        } catch (e: Exception) {
            null
        } ?: return "Blocked: URL samajh nahi aaya"
        if (isPrivateHost(host)) {
            return "Blocked: URL targets a private or internal network address"
        }
        if (hasSecretQuery(url)) {
            return "Blocked: URL me secret jaisi query hai — suraksha ke liye mana"
        }
        return null
    }

    /** Ek URL ka extract — galti par bhi entry banti hai, crash nahi. */
    private fun extractOne(url: String, charLimit: Int): ExtractEntry {
        urlBlockReason(url)?.let { reason ->
            return ExtractEntry(url, "", "", reason)
        }
        val lower = url.lowercase()
        val fetched = try {
            WebHttp.get(url, "text/html,application/xhtml+xml,text/plain")
        } catch (e: Exception) {
            return ExtractEntry(
                url, "", "",
                "Fetch fail: ${e.message ?: e::class.simpleName}"
            )
        }
        if (fetched.code !in 200..299) {
            return ExtractEntry(url, "", "", "HTTP ${fetched.code}")
        }
        val contentType = fetched.contentType.lowercase()
        if (contentType.contains("application/pdf") || lower.endsWith(".pdf")) {
            return ExtractEntry(
                url, "", "",
                "PDF hai — native web_extract abhi PDF nahi padh sakta"
            )
        }
        val body = fetched.body
        if (body.isBlank()) {
            return ExtractEntry(url, "", "", "Page khaali mila")
        }
        return if (contentType.contains("text/plain")) {
            ExtractEntry(url, "", truncateHeadTail(body.trim(), charLimit), null)
        } else {
            val title = extractTitle(body)
            val text = htmlToReadableText(body)
            if (text.isBlank()) {
                ExtractEntry(url, title, "", "Page se padhne layak text nahi mila")
            } else {
                ExtractEntry(url, title, truncateHeadTail(text, charLimit), null)
            }
        }
    }

    /** Private/internal host ki jaanch (asal SSRF niyam ka halka roop). */
    private fun isPrivateHost(host: String): Boolean {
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

    /** URL ki query me secret wale naam hon toh mana (asal niyam). */
    private fun hasSecretQuery(url: String): Boolean {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return false
        val query = url.substring(queryStart + 1).lowercase()
        val names = listOf(
            "api_key=", "apikey=", "access_token=", "auth_token=",
            "password=", "passwd=", "secret=", "private_key="
        )
        return names.any { query.contains(it) }
    }

    /** `<title>` se saaf title. */
    private fun extractTitle(html: String): String {
        val match = Regex(
            "<title[^>]*>(.*?)</title>",
            RegexOption.DOT_MATCHES_ALL
        ).find(html) ?: return ""
        return htmlToPlainText(match.groupValues[1])
    }

    /**
     * HTML se padhne layak text: pehle shor wale hisse (script/style/
     * nav/header/footer/form/aside) hatao, phir `<main>`/`<article>`
     * ko tarjeeh do, tasveerein `[IMAGE: alt]` banao, block tag par
     * nayi line, baaki tag saaf.
     */
    private fun htmlToReadableText(html: String): String {
        var doc = html
        val noiseRegex = Regex(
            "<(script|style|nav|header|footer|form|aside|iframe|noscript)\\b[^>]*>.*?</\\1>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        doc = noiseRegex.replace(doc, " ")
        val region = pickMainRegion(doc)
        var text = region.replace(
            Regex("<img[^>]*\\balt=\"([^\"]*)\"[^>]*>", RegexOption.IGNORE_CASE)
        ) { m ->
            val alt = m.groupValues[1].trim()
            if (alt.isNotEmpty()) "\n[IMAGE: $alt]\n" else "\n"
        }
        text = text.replace(Regex("<img[^>]*>", RegexOption.IGNORE_CASE), " ")
        text = text.replace(
            Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n"
        )
        text = text.replace(
            Regex(
                "</(p|div|li|h[1-6]|tr|section|article|main|blockquote|pre|ul|ol|table)>",
                RegexOption.IGNORE_CASE
            ),
            "\n"
        )
        text = text.replace(Regex("<[^>]+>"), "")
        text = decodeHtmlEntities(text)
        val lines = text.split("\n")
            .map { it.replace(Regex("[ \\t]+"), " ").trim() }
            .filter { it.isNotEmpty() }
        return lines.joinToString("\n")
    }

    /** `<main>` ho toh wahi, warna saare `<article>`, warna `<body>`, warna poora page. */
    private fun pickMainRegion(doc: String): String {
        val mainMatch = Regex(
            "<main\\b[^>]*>(.*?)</main>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(doc)
        if (mainMatch != null) return mainMatch.groupValues[1]
        val articles = Regex(
            "<article\\b[^>]*>(.*?)</article>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).findAll(doc).map { it.groupValues[1] }.toList()
        if (articles.isNotEmpty()) return articles.joinToString("\n")
        val bodyMatch = Regex(
            "<body\\b[^>]*>(.*?)</body>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(doc)
        if (bodyMatch != null) return bodyMatch.groupValues[1]
        return doc
    }

    /** Bada text ho toh head+tail rakho, beech me kata hua note (asal jaisa). */
    private fun truncateHeadTail(text: String, charLimit: Int): String {
        if (text.length <= charLimit) return text
        val half = charLimit / 2
        val head = text.substring(0, half)
        val tail = text.substring(text.length - half)
        return head +
            "\n\n[... beech ka hissa kata gaya — poora page ${text.length} akshar ka tha ...]\n\n" +
            tail
    }

    companion object {
        private const val MAX_URLS = 5
    }
}
