package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * x_search oracle harness — Kotlin vs asal Python (`tools/x_search_tool.py`).
 *
 * `CASE|...` lines Python oracle.py se byte-barabar milni chahiye.
 * `kt_...` lines Kotlin-only hain — inke liye check() hai.
 *
 * Cover: handles normalize, ISO date parse, date-range validate,
 * tool-def build, response-text extract, inline citations, degraded
 * flag, HTTP error message, error JSON.
 */
fun esc(value: String): String =
    value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

fun case(tag: String, value: String) = println("CASE|$tag|${esc(value)}")
fun kt(tag: String, value: String) = println("kt_$tag|$value")

fun check(cond: Boolean, label: String) {
    if (!cond) throw AssertionError("Kotlin-only check FAIL: $label")
    kt("check", "$label=ok")
}

/** Canonical JSON — Python json.dumps(sort_keys=True, separators) jaisa. */
fun canon(el: JsonElement): String = when (el) {
    is JsonObject -> el.entries.sortedBy { it.key }.joinToString(
        ",", "{", "}"
    ) { (k, v) -> "${Json.encodeToString(k)}:${canon(v)}" }
    is JsonArray -> el.joinToString(",", "[", "]") { canon(it) }
    is JsonPrimitive -> if (el.isString) Json.encodeToString(el.content) else el.content
    else -> "null"
}

fun parseObj(text: String): JsonObject = Json.parseToJsonElement(text).let {
    it as JsonObject
}

fun main() {
    val today = LocalDate.now(ZoneOffset.UTC)

    // --- handles ---
    case("handles1", canon(buildJsonArray {
        xSearchNormalizeHandles(listOf("@alice", " bob ", "", "@", "carol"), "allowed_x_handles")
            .forEach { add(JsonPrimitive(it)) }
    }))
    try {
        xSearchNormalizeHandles((1..11).map { "h$it" }, "allowed_x_handles")
        case("handles2", "NO-ERROR")
    } catch (e: IllegalArgumentException) {
        case("handles2", "ERR:${e.message}")
    }
    case("handles3", canon(buildJsonArray {
        xSearchNormalizeHandles(emptyList(), "allowed_x_handles").forEach { add(JsonPrimitive(it)) }
    }))
    case("handles4", canon(buildJsonArray {
        xSearchNormalizeHandles(null, "allowed_x_handles").forEach { add(JsonPrimitive(it)) }
    }))

    // --- dates ---
    fun dateCase(tag: String, value: String) {
        try {
            val d = xSearchParseIsoDate(value, "from_date")
            case(tag, d?.toString() ?: "null")
        } catch (e: IllegalArgumentException) {
            case(tag, "ERR:${e.message}")
        }
    }
    dateCase("date1", "2026-12-09")
    dateCase("date2", "2026-2-3")
    dateCase("date3", "2026-02-30")
    dateCase("date4", "abc")
    dateCase("date5", "")
    dateCase("date6", "  ")
    dateCase("date7", "2026-13-01")
    dateCase("date8", "2026-12-09T00:00:00")
    dateCase("date9", "26-12-09")

    // --- range ---
    fun rangeCase(tag: String, from: String, to: String) {
        try {
            xSearchValidateDateRange(from, to, today)
            case(tag, "OK")
        } catch (e: IllegalArgumentException) {
            case(tag, "ERR:${e.message}")
        }
    }
    rangeCase("range1", "2026-01-01", "2026-01-02")
    rangeCase("range2", "2026-01-02", "2026-01-01")
    rangeCase("range3", "2999-01-01", "")
    rangeCase("range4", "2026-01-01", "")
    rangeCase("range5", "", "2026-01-01")
    rangeCase("range6", "", "")

    // --- tool def ---
    fun defCase(
        tag: String, allowed: List<String>?, excluded: List<String>?,
        from: String, to: String, img: Boolean, vid: Boolean
    ) {
        try {
            val (def, filters) = xSearchBuildToolDef(allowed, excluded, from, to, img, vid, today)
            case(tag, "${canon(def)}|${filters.joinToString(",")}")
        } catch (e: IllegalArgumentException) {
            case(tag, "ERR:${e.message}")
        }
    }
    defCase("def1", listOf("a", "b"), emptyList(), "2026-01-01", "2026-01-31", true, false)
    defCase("def2", listOf("a"), listOf("b"), "", "", false, false)
    defCase("def3", null, null, "2026-02-01", "2026-01-01", false, false)
    defCase("def4", null, null, "", "", false, false)
    defCase("def5", null, null, "", "", true, true)

    // --- response text ---
    case("text1", xSearchExtractResponseText(parseObj("""{"output_text": " hi "}""")))
    case("text2", xSearchExtractResponseText(parseObj(
        """{"output":[{"type":"message","content":[{"type":"output_text","text":"one"},{"type":"text","text":"two"},{"type":"output_text","text":"  "},{"type":"other","text":"no"}]}]}"""
    )))
    case("text3", xSearchExtractResponseText(parseObj("""{"output":[]}""")))
    case("text4", xSearchExtractResponseText(parseObj(
        """{"output_text":"  ","output":[{"type":"message","content":[{"type":"text","text":"fallback"}]}]}"""
    )))
    case("text5", xSearchExtractResponseText(parseObj(
        """{"output":[{"type":"notmessage","content":[{"type":"output_text","text":"skip"}]}]}"""
    )))

    // --- inline citations ---
    val citePayload = parseObj(
        """{"output":[{"type":"message","content":[
          {"type":"output_text","text":"t","annotations":[
            {"type":"url_citation","url":"https://x.com/a","title":"A","start_index":0,"end_index":5},
            {"type":"url_citation","url":"https://x.com/b"},
            {"type":"image","url":"https://x.com/c"}]},
          {"type":"text","text":"u","annotations":[
            {"type":"url_citation","url":"https://x.com/d","title":"D","start_index":2,"end_index":9}]}]},
          {"type":"other","content":[{"type":"output_text","text":"skip","annotations":[
            {"type":"url_citation","url":"https://x.com/e"}]}]}]}"""
    )
    val cites = xSearchExtractInlineCitations(citePayload)
    case("cite1", canon(buildJsonArray { cites.forEach { add(it) } }))
    case("cite2", canon(buildJsonArray {
        xSearchExtractInlineCitations(parseObj("""{"output":[]}""")).forEach { add(it) }
    }))

    // --- degraded ---
    fun degCase(tag: String, filters: List<String>, cites: JsonArray?, inline: List<JsonObject>) {
        case(tag, xSearchComputeDegraded(filters, cites, inline).toString())
    }
    val oneCite = buildJsonArray { add(buildJsonObject { put("url", "https://x.com/a") }) }
    val oneInline = listOf(buildJsonObject { put("url", "https://x.com/a") })
    degCase("deg1", emptyList(), buildJsonArray {}, emptyList())
    degCase("deg2", listOf("from_date"), buildJsonArray {}, emptyList())
    degCase("deg3", listOf("from_date"), oneCite, emptyList())
    degCase("deg4", listOf("from_date"), buildJsonArray {}, oneInline)
    degCase("deg5", listOf("from_date"), null, emptyList())

    // --- http error message ---
    case("err1", xSearchHttpErrorMessage("""{"code":"invalid_api_key","error":"bad key"}""", "fallback-msg"))
    case("err2", xSearchHttpErrorMessage("""{"code":"x","error":"x failed"}""", "fallback-msg"))
    case("err3", xSearchHttpErrorMessage("""{"error":"oops"}""", "fallback-msg"))
    case("err4", xSearchHttpErrorMessage("Service Unavailable", "fallback-msg"))
    case("err5", xSearchHttpErrorMessage("x".repeat(600), "fallback-msg"))
    case("err6", xSearchHttpErrorMessage("", "fallback-msg"))
    case("err7", xSearchHttpErrorMessage("not json {", "fallback-msg"))
    case("err8", xSearchHttpErrorMessage("""{"code":"","error":"e"}""", "fallback-msg"))

    // --- error json ---
    case("json1", canon(Json.parseToJsonElement(xSearchErrorJson("boom", "HTTPError"))))

    // --- Kotlin-only checks ---
    check(DEFAULT_X_SEARCH_MODEL == "grok-4.5", "default-model")
    check(DEFAULT_X_SEARCH_TIMEOUT_SECONDS == 180, "timeout-180")
    check(DEFAULT_X_SEARCH_RETRIES == 2, "retries-2")
    check(XAI_BASE_URL == "https://api.x.ai/v1", "base-url")
    check(X_SEARCH_MAX_HANDLES == 10, "max-handles-10")
    check(X_SEARCH_REASONING_EFFORTS == setOf("low", "medium", "high", "xhigh"), "efforts")
    val tool = XSearchTool(ProviderKeyStore(), ProviderConfigStore())
    check(tool.name == "x_search", "tool-name")
    check(tool.toolsets == setOf(Toolsets.X_SEARCH), "toolset")
    check(!tool.isAvailable(), "unavailable-without-key")
    val schema = Json.parseToJsonElement(tool.schemaJson) as JsonObject
    val required = (schema["required"] as JsonArray).map { (it as JsonPrimitive).content }
    check(required == listOf("query"), "schema-required-query")
    val props = schema["properties"] as JsonObject
    check(props.keys == setOf("query", "allowed_x_handles", "excluded_x_handles", "from_date", "to_date", "enable_image_understanding", "enable_video_understanding"), "schema-props")
}
