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
import java.net.URLDecoder
import java.net.URLEncoder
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
 * - Search ka pehla rasta **keyless** hai — DuckDuckGo ka HTML
 *   endpoint (asal Hermes ke DDGS/keyless rescue jaisa khayal).
 *   Provider-key wale backend (Tavily/Exa aadi) §12 ke plugin kaam
 *   ke saath baad me aayenge; yaha sirf woh rasta hai jo bina key
 *   ke sach me chalta hai.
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

/** HTML entity decode + tag saaf karke saaf text. */
private fun htmlToPlainText(fragment: String): String {
    var text = fragment.replace(Regex("<[^>]+>"), " ")
    text = decodeHtmlEntities(text)
    return text.replace(Regex("\\s+"), " ").trim()
}

/** Aam HTML entities decode karo (numeric pehle, `&amp;` sabse aakhir me). */
private fun decodeHtmlEntities(text: String): String {
    var out = Regex("&#(\\d+);").replace(text) { m ->
        val code = m.groupValues[1].toIntOrNull()
        if (code != null && code in 1..0x10FFFF) code.toChar().toString() else " "
    }
    out = Regex("&#[xX]([0-9a-fA-F]+);").replace(out) { m ->
        val code = m.groupValues[1].toIntOrNull(16)
        if (code != null && code in 1..0x10FFFF) code.toChar().toString() else " "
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

/** Ek search natija (asal aakaar: title/url/description/position). */
private data class SearchHit(val title: String, val url: String, val description: String)

/**
 * `web_search` tool — PARITY_LIST §6a.
 *
 * Keyless rasta: DuckDuckGo HTML endpoint (`html.duckduckgo.com`),
 * woh fail ho toh lite endpoint (`lite.duckduckgo.com`) rescue.
 * Dono se kuch na mile toh saaf galti — jhootha natija kabhi nahi.
 */
class WebSearchTool : ToolHandler {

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
        val hits = try {
            searchDuckDuckGo(query, limit)
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "Error searching web: ${e.message ?: e::class.simpleName}"
            )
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

    /** HTML endpoint pehle, lite endpoint rescue ke roop me. */
    private fun searchDuckDuckGo(query: String, limit: Int): List<SearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val htmlBody = try {
            WebHttp.get("https://html.duckduckgo.com/html/?q=$encoded", "text/html").body
        } catch (e: Exception) {
            null
        }
        if (htmlBody != null) {
            val hits = parseHtmlEndpoint(htmlBody, limit)
            if (hits.isNotEmpty()) return hits
        }
        val liteBody = try {
            WebHttp.get("https://lite.duckduckgo.com/lite/?q=$encoded", "text/html").body
        } catch (e: Exception) {
            null
        }
        if (liteBody != null) {
            return parseLiteEndpoint(liteBody, limit)
        }
        return emptyList()
    }

    /** `html.duckduckgo.com` ke natije: `result__a` link + `result__snippet`. */
    private fun parseHtmlEndpoint(html: String, limit: Int): List<SearchHit> {
        val links = findAnchors(html, "result__a")
        val snippets = findAnchors(html, "result__snippet")
        val hits = ArrayList<SearchHit>()
        for ((index, link) in links.withIndex()) {
            val url = resolveDuckDuckGoUrl(link.first)
            val title = htmlToPlainText(link.second)
            if (url.isBlank() || title.isBlank()) continue
            val description = snippets.getOrNull(index)
                ?.let { htmlToPlainText(it.second) } ?: ""
            hits.add(SearchHit(title = title, url = url, description = description))
            if (hits.size >= limit) break
        }
        return hits
    }

    /** Lite endpoint rescue: sirf `uddg=` wale bahari link, snippet nahi milta. */
    private fun parseLiteEndpoint(html: String, limit: Int): List<SearchHit> {
        val anchors = findAnchors(html, "")
        val hits = ArrayList<SearchHit>()
        val seen = HashSet<String>()
        for (anchor in anchors) {
            if (!anchor.first.contains("uddg=")) continue
            val url = resolveDuckDuckGoUrl(anchor.first)
            val title = htmlToPlainText(anchor.second)
            if (url.isBlank() || title.isBlank()) continue
            if (!seen.add(url)) continue
            hits.add(SearchHit(title = title, url = url, description = ""))
            if (hits.size >= limit) break
        }
        return hits
    }

    /**
     * Kisi class nishaan wale `<a>` tag dhundo — (href, andar ka HTML)
     * jodiya lautao. `classMarker` khaali ho toh saare anchor.
     */
    private fun findAnchors(html: String, classMarker: String): List<Pair<String, String>> {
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
    private fun resolveDuckDuckGoUrl(href: String): String {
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
 */
class WebExtractTool : ToolHandler {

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
        val entries = urls.map { url -> extractOne(url, charLimit) }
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

    /** Ek URL ka extract — galti par bhi entry banti hai, crash nahi. */
    private fun extractOne(url: String, charLimit: Int): ExtractEntry {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return ExtractEntry(url, "", "", "Blocked: sirf http/https URL chalega")
        }
        val host = try {
            URI(url).host
        } catch (e: Exception) {
            null
        } ?: return ExtractEntry(url, "", "", "Blocked: URL samajh nahi aaya")
        if (isPrivateHost(host)) {
            return ExtractEntry(
                url, "", "",
                "Blocked: URL targets a private or internal network address"
            )
        }
        if (hasSecretQuery(url)) {
            return ExtractEntry(
                url, "", "",
                "Blocked: URL me secret jaisi query hai — suraksha ke liye mana"
            )
        }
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
