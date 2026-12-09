package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Web providers oracle test — Kotlin vs asal Python (`plugins/web/`).
 *
 * Har CASE line: `CASE|<tag>|<json>`. oracle.py wahi tags, wahi
 * fixtures, asal Python functions se. `kt_*` lines Kotlin-only hain.
 */
private val JSON = Json

private fun emit(tag: String, value: JsonElement) {
    println("CASE|$tag|${JSON.encodeToString(JsonElement.serializer(), value)}")
}

private fun emitStr(tag: String, value: String) = emit(tag, JsonPrimitive(value))

private fun rows(hits: List<WebSearchHit>): JsonElement = buildJsonArray {
    hits.forEach { h ->
        add(buildJsonObject {
            put("title", h.title)
            put("url", h.url)
            put("description", h.description)
        })
    }
}

private fun docs(docs: List<WebExtractDoc>): JsonElement = buildJsonArray {
    docs.forEach { d ->
        add(buildJsonObject {
            put("url", d.url)
            put("title", d.title)
            put("content", d.content)
            if (d.error != null) put("error", d.error) else put("error", JsonNull)
        })
    }
}

private fun obj(json: String): JsonObject = JSON.parseToJsonElement(json).jsonObject

private fun arr(json: String): JsonArray = JSON.parseToJsonElement(json).jsonArray

fun main() {
    // ---- Tavily ----
    val tavilySearch = obj(
        """{"results": [
          {"title": "Kotlin Programming", "url": "https://kotlinlang.org/", "content": "Kotlin is a modern language."},
          {"title": "No content here", "url": "https://example.com/nocontent"},
          {"url": "https://example.com/notitle", "content": "Title missing."}
        ]}"""
    )
    emit("tavily_search", rows(tavilyNormalizeSearch(tavilySearch)))
    emit("tavily_search_empty", rows(tavilyNormalizeSearch(obj("{}"))))
    val tavilyDocs = obj(
        """{"results": [
          {"url": "https://a.example/", "title": "A page", "raw_content": "# A\nfull text", "content": "short"},
          {"url": "https://b.example/", "title": "B page", "content": "only content"},
          {"url": "https://c.example/", "title": "C page"}
        ],
        "failed_results": [
          {"url": "https://d.example/", "error": "timeout"},
          {"url": "https://e.example/"}
        ],
        "failed_urls": ["https://f.example/"]}"""
    )
    emit("tavily_docs", docs(tavilyNormalizeDocuments(tavilyDocs)))

    // ---- Perplexity ----
    val pplxSearch = obj(
        """{"results": [
          {"title": "Perplexity AI", "url": "https://www.perplexity.ai/", "snippet": "Answer engine."},
          {"title": "No snippet", "url": "https://example.com/x"},
          {"title": null, "url": "https://example.com/null", "snippet": null}
        ]}"""
    )
    emit("perplexity_search", rows(perplexityNormalizeSearch(pplxSearch)))
    val pplxSnippets = obj(
        """{"results": [
          {"url": "https://a.example/", "text": "Alpha text", "tokens_count": 10},
          {"url": "https://b.example/", "text": "", "error": "blocked"},
          {"url": "https://c.example/", "error": "fetch failed"},
          {"url": "https://a.example/", "text": "Alpha override"}
        ]}"""
    )
    val pplxUrls = listOf(
        "https://a.example/", "https://b.example/",
        "https://c.example/", "https://missing.example/"
    )
    emit("perplexity_snippets", docs(perplexityNormalizeSnippets(pplxSnippets, pplxUrls)))
    emitStr(
        "perplexity_query",
        perplexityQueryForUrls(
            listOf(
                "https://example.com/bloom-filter/guide",
                "https://docs.python.org/3/library/json.html",
                "https://example.com/",
                "https://x.example/a-b_c/d42/e"
            )
        )
    )
    emitStr("perplexity_query_empty", perplexityQueryForUrls(emptyList()))

    // ---- Firecrawl ----
    val fc1 = obj(
        """{"data": [
          {"title": "T1", "url": "https://1.example/", "description": "d1"},
          {"title": "T2", "url": "https://2.example/", "description": "d2"}
        ]}"""
    )
    emit("firecrawl_search_data_list", arrOfObjects(firecrawlExtractWebResults(fc1)))
    val fc2 = obj(
        """{"data": {"web": [{"title": "W", "url": "https://w.example/", "description": "wd"}],
                    "results": [{"title": "R", "url": "https://r.example/", "description": "rd"}]}}"""
    )
    emit("firecrawl_search_data_web", arrOfObjects(firecrawlExtractWebResults(fc2)))
    val fc3 = obj(
        """{"data": {"results": [{"title": "R", "url": "https://r.example/", "description": "rd"}]}}"""
    )
    emit("firecrawl_search_data_results", arrOfObjects(firecrawlExtractWebResults(fc3)))
    val fc4 = obj(
        """{"web": [{"title": "W", "url": "https://w.example/", "description": "wd"}]}"""
    )
    emit("firecrawl_search_top_web", arrOfObjects(firecrawlExtractWebResults(fc4)))
    val fc5 = obj(
        """{"results": [{"title": "R", "url": "https://r.example/", "description": "rd"}]}"""
    )
    emit("firecrawl_search_top_results", arrOfObjects(firecrawlExtractWebResults(fc5)))
    emit("firecrawl_search_data_str", arrOfObjects(firecrawlExtractWebResults(obj("""{"data": "notalist"}"""))))
    val fc7 = obj(
        """{"data": [{"title": "Only", "url": "https://o.example/", "description": "od"}, "str", 5]}"""
    )
    emit("firecrawl_search_mixed", arrOfObjects(firecrawlExtractWebResults(fc7)))
    emit(
        "firecrawl_scrape_data",
        firecrawlExtractScrapePayload(
            obj("""{"data": {"markdown": "# Hi", "metadata": {"title": "Hi"}}}""")
        )
    )
    emit(
        "firecrawl_scrape_plain",
        firecrawlExtractScrapePayload(obj("""{"markdown": "plain"}"""))
    )
    emit("firecrawl_scrape_list", firecrawlExtractScrapePayload(arr("[1, 2]")))
    emit(
        "firecrawl_scrape_data_str",
        firecrawlExtractScrapePayload(obj("""{"data": "str", "markdown": "m"}"""))
    )

    // ---- Exa ----
    val exaSearch = obj(
        """{"results": [
          {"url": "https://exa.example/a", "title": "Alpha", "highlights": ["first highlight", "second"]},
          {"url": "https://exa.example/b", "title": "Beta", "highlights": []},
          {"url": "https://exa.example/c", "title": "Gamma"}
        ]}"""
    )
    emit("exa_search", rows(exaNormalizeSearch(exaSearch)))
    val exaExtract = obj(
        """{"results": [
          {"url": "https://exa.example/a", "title": "Alpha", "text": "Alpha full text"},
          {"url": "https://exa.example/b", "title": "Beta", "text": ""}
        ]}"""
    )
    emit("exa_extract", docs(exaNormalizeExtract(exaExtract)))

    // ---- Parallel ----
    val parSearch = obj(
        """{"results": [
          {"url": "https://p.example/1", "title": "One", "excerpts": ["e1", "e2"]},
          {"url": "https://p.example/2", "title": "Two", "excerpts": []},
          {"url": "https://p.example/3", "title": "Three"}
        ]}"""
    )
    emit("parallel_search", rows(parallelNormalizeSearch(parSearch)))
    val parExtract = obj(
        """{"results": [
          {"url": "https://p.example/1", "title": "One", "full_content": "FULL ONE"},
          {"url": "https://p.example/2", "title": "Two", "excerpts": ["e1", "e2"]},
          {"url": "https://p.example/3", "title": "Three", "full_content": "", "excerpts": ["only"]}
        ],
        "errors": [
          {"url": "https://p.example/err", "content": "boom"},
          {"url": "https://p.example/err2", "error_type": "timeout"},
          {"url": "https://p.example/err3"}
        ]}"""
    )
    emit("parallel_extract", docs(parallelNormalizeExtract(parExtract)))

    // ---- Keenable ----
    val keeSearch = obj(
        """{"results": [
          {"title": "K1", "url": "https://k.example/1", "snippet": "s1"},
          {"title": "K2", "url": "https://k.example/2", "description": "d2"},
          {"title": "K3", "url": "https://k.example/3", "snippet": "", "description": "d3"},
          {"title": "K4", "url": "https://k.example/4"}
        ]}"""
    )
    emit("keenable_search", rows(keenableNormalizeSearch(keeSearch)))
    emit(
        "keenable_fetch",
        docs(
            listOf(
                keenableNormalizeFetch(
                    obj("""{"url": "https://k.example/1", "title": "T", "content": "C"}"""),
                    "https://k.example/1"
                )
            )
        )
    )
    emit(
        "keenable_fetch_nourl",
        docs(
            listOf(
                keenableNormalizeFetch(
                    obj("""{"title": "T", "content": "C"}"""),
                    "https://k.example/9"
                )
            )
        )
    )

    // ---- Brave / SearXNG (titled_rows) ----
    val braveRaw = arr(
        """[
          {"title": "B1", "url": "https://b.example/1", "description": "desc one"},
          {"title": 7, "url": "https://b.example/2", "description": true},
          {"title": "B3", "url": "https://b.example/3", "description": "desc three"}
        ]"""
    ).map { it.jsonObject }
    emit("brave_rows", rows(titledRows(braveRaw.take(2), "description")))
    val searxngRaw = arr(
        """[
          {"title": "Low", "url": "https://s.example/low", "content": "c-low", "score": 1.5},
          {"title": "High", "url": "https://s.example/high", "content": "c-high", "score": 9.25},
          {"title": "NoScore", "url": "https://s.example/none", "content": "c-none"},
          {"title": "Mid", "url": "https://s.example/mid", "content": "c-mid", "score": 5}
        ]"""
    ).map { it.jsonObject }
    emit("searxng_rows", rows(titledRows(searxngSortResults(searxngRaw).take(3), "content")))
    val titledDirect = arr(
        """[
          {"title": "T1", "url": "https://1.example/", "content": "c1"},
          {"title": 7, "url": "https://2.example/", "content": 3.5},
          {"title": true, "url": "https://3.example/", "content": "c3"}
        ]"""
    ).map { it.jsonObject }
    emit("titled_rows_direct", rows(titledRows(titledDirect, "content")))

    // ---- xAI ----
    emitStr("xai_prompt", xaiWebBuildPrompt("What is Kotlin?", 5))
    val xaiR1 = obj(
        """{"output": [{"type": "message", "content": [
          {"type": "output_text", "text": "{\"results\": [{\"title\": \"T\", \"url\": \"https://x.example/\", \"description\": \"D\"}, {\"title\": \"NoURL\", \"description\": \"skip me\"}, {\"url\": \"https://u.example/\", \"title\": \"U2\"}]}"}
        ]}]}"""
    )
    emit("xai_extract_json", rows(xaiWebExtractResults(xaiR1, 5)))
    val xaiR2 = obj(
        """{"output": [{"type": "message", "content": [
          {"type": "output_text", "text": "Here is what I found:\n{\"results\": [{\"title\": \"P\", \"url\": \"https://p.example/\", \"description\": \"PD\"}]}"}
        ]}]}"""
    )
    emit("xai_extract_prose_json", rows(xaiWebExtractResults(xaiR2, 5)))
    val xaiR3 = obj(
        """{"output": [{"type": "message", "content": [
          {"type": "output_text", "text": "Alpha beta https://a.example/ gamma https://b.example/ delta",
           "annotations": [
             {"type": "url_citation", "url": "https://a.example/", "start_index": 11, "end_index": 30},
             {"type": "url_citation", "url": "https://b.example/", "start_index": 37, "end_index": 56}
           ]}
        ]}]}"""
    )
    emit("xai_extract_annotations", rows(xaiWebExtractResults(xaiR3, 5)))
    val xaiR4 = obj(
        """{"citations": ["https://c1.example/", "https://c2.example/"]}"""
    )
    emit("xai_extract_citations", rows(xaiWebExtractResults(xaiR4, 5)))
    emit("xai_extract_empty", rows(xaiWebExtractResults(obj("{}"), 5)))
    val xaiR6 = obj(
        """{"output": [{"type": "message", "content": [
          {"type": "output_text", "text": "no json here at all"}
        ]}]}"""
    )
    emit("xai_extract_nojson", rows(xaiWebExtractResults(xaiR6, 5)))
    val xaiCollect = obj(
        """{"output": [
          {"type": "reasoning", "content": [{"type": "reasoning_text", "text": "thinking"}]},
          {"type": "message", "content": [
            {"type": "output_text", "text": "First block",
             "annotations": [{"type": "url_citation", "url": "https://a.example/", "start_index": 0, "end_index": 5}]},
            {"type": "other", "text": "skip"},
            {"type": "output_text", "text": "  ", "annotations": []},
            {"type": "output_text", "text": "Second block"}
          ]},
          {"type": "message", "content": "notalist"},
          {"type": "message"}
        ]}"""
    )
    val (texts, annotations) = xaiWebCollectOutputText(xaiCollect)
    emit(
        "xai_collect",
        buildJsonObject {
            put("texts", buildJsonArray { texts.forEach { add(JsonPrimitive(it)) } })
            put("annotations", buildJsonArray { annotations.forEach { add(it) } })
        }
    )
    val parse1 = xaiWebTryParseJsonResults(
        """{"results": [{"title": "A", "url": "https://a.example/", "description": "DA"}, {"title": "B", "url": "https://b.example/", "description": "DB"}]}""",
        1
    )
    emit("xai_parse_limit", if (parse1 == null) JsonNull else rows(parse1))
    val parse2 = xaiWebTryParseJsonResults(
        "Prose first\n{\"results\": [{\"title\": \"P\", \"url\": \"https://p.example/\", \"description\": \"PD\"}]}",
        5
    )
    emit("xai_parse_prose", if (parse2 == null) JsonNull else rows(parse2))
    emit(
        "xai_parse_noresults",
        if (xaiWebTryParseJsonResults("""{"noresults": []}""", 5) == null) JsonNull
        else rows(xaiWebTryParseJsonResults("""{"noresults": []}""", 5)!!)
    )
    emit(
        "xai_parse_notlist",
        if (xaiWebTryParseJsonResults("""{"results": "notalist"}""", 5) == null) JsonNull
        else rows(xaiWebTryParseJsonResults("""{"results": "notalist"}""", 5)!!)
    )
    val parse5 = xaiWebTryParseJsonResults(
        """{"results": [{"url": "  "}, {"url": "https://ok.example/", "title": "OK"}]}""",
        5
    )
    emit("xai_parse_skip_blank", if (parse5 == null) JsonNull else rows(parse5))
    val anns = listOf(
        obj("""{"type": "url_citation", "url": "https://a.example/", "start_index": 6, "end_index": 10}"""),
        obj("""{"type": "url_citation", "url": "https://a.example/", "start_index": 6, "end_index": 10}"""),
        obj("""{"type": "other", "url": "https://other.example/"}"""),
        obj("""{"type": "url_citation", "url": "https://b.example/", "start_index": 999, "end_index": 1000}"""),
        obj("""{"type": "url_citation", "url": "  ", "start_index": 0, "end_index": 1}""")
    )
    emit(
        "xai_annotations",
        rows(xaiWebResultsFromAnnotations(anns, "0123456789ABCDEF", 10))
    )

    // ---- Kotlin-only checks ----
    val ddgHtml = """
        <html><body>
        <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa&amp;rut=abc">First <b>Result</b></a>
        <a class="result__snippet" href="/x">Snippet &amp; one</a>
        <a class="result__a" href="https://example.com/b">Second Result</a>
        <a class="result__snippet" href="/y">Second &lt;snippet&gt;</a>
        <a class="result__a" href="">Empty href</a>
        </body></html>
    """.trimIndent()
    val ddgHits = parseDdgsHtmlEndpoint(ddgHtml, 10)
    check(ddgHits.size == 2) { "ddg html count ${ddgHits.size}" }
    check(ddgHits[0] == WebSearchHit("First Result", "https://example.com/a", "Snippet & one")) { "ddg hit0 $ddgHits" }
    check(ddgHits[1] == WebSearchHit("Second Result", "https://example.com/b", "Second <snippet>")) { "ddg hit1 $ddgHits" }
    println("kt_ddg_html_ok")
    val ddgLite = """
        <a href="/l/?uddg=https%3A%2F%2Fexample.com%2Fz&amp;rut=1">Zed &amp; Co</a>
        <a href="https://internal.example/">Internal</a>
        <a href="/l/?uddg=https%3A%2F%2Fexample.com%2Fz&amp;rut=2">Zed dup</a>
    """.trimIndent()
    val liteHits = parseDdgsLiteEndpoint(ddgLite, 10)
    check(liteHits.size == 1) { "ddg lite count ${liteHits.size}" }
    check(liteHits[0] == WebSearchHit("Zed & Co", "https://example.com/z", "")) { "ddg lite $liteHits" }
    println("kt_ddg_lite_ok")
    check(htmlToPlainText("<p>Hello <b>World</b></p>") == "Hello World")
    check(decodeHtmlEntities("&#65;&#x42;&amp;&lt;") == "AB&<")
    check(decodeHtmlEntities("&#x1F600;") == "\uD83D\uDE00")
    check(resolveDuckDuckGoUrl("//example.com/x") == "https://example.com/x")
    check(resolveDuckDuckGoUrl("https://a.example/") == "https://a.example/")
    println("kt_html_helpers_ok")
    val sortInput = listOf(
        obj("""{"title": "A", "score": 2}"""),
        obj("""{"title": "B", "score": 2}"""),
        obj("""{"title": "C", "score": 9}""")
    )
    val sorted = searxngSortResults(sortInput)
    check(sorted.map { it["title"].toString() } == listOf("\"C\"", "\"A\"", "\"B\"")) { "searxng stable sort $sorted" }
    println("kt_searxng_stable_sort_ok")
    check(xaiWebBuildPrompt("Q", 3).startsWith("Use the web_search tool"))
    check("Query: Q" in xaiWebBuildPrompt("Q", 3))
    check("Return at most 3 results" in xaiWebBuildPrompt("Q", 3))
    println("kt_xai_prompt_ok")
    val fcMixed = firecrawlExtractWebResults(
        obj("""{"data": [{"title": "A", "url": "u"}, "str", 5]}""")
    )
    check(fcMixed.size == 1 && fcMixed[0]["title"].toString() == "\"A\"")
    println("kt_firecrawl_skip_nondict_ok")
    check(perplexityQueryForUrls(emptyList()) == "")
    println("kt_perplexity_query_empty_ok")
    // Compile-time proof: `search`/`extract` dispatch maujud hain —
    // `WebSearchTool`/`WebExtractTool` inhe bulate hain, aur ek baar
    // yahi chhoot gaya tha (CI me `Unresolved reference: search`).
    // Yaha sirf reference liya jata hai — network nahi chalta.
    val testProviders = WebSearchProviders(
        android.content.Context(),
        com.hermes.agent.providers.ProviderKeyStore(),
        com.hermes.agent.providers.ProviderConfigStore()
    )
    check(testProviders.searchBackend().name == "ddgs") {
        "default backend ${testProviders.searchBackend().name}"
    }
    check(testProviders.extractBackend() == null) { "default extract backend maujud hai" }
    val searchRef = testProviders::search
    val extractRef = testProviders::extract
    check(searchRef.name == "search" && extractRef.name == "extract")
    println("kt_providers_dispatch_ok")
}

private fun arrOfObjects(list: List<JsonObject>): JsonElement = buildJsonArray {
    list.forEach { add(it) }
}
