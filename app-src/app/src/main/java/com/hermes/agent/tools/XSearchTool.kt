package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.SocketTimeoutException
import java.net.URI
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

/**
 * `x_search` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/x_search_tool.py` + `tools/xai_http.py` — xAI ke
 * built-in `x_search` Responses API tool ke peeche X (Twitter) khojna.
 * POST `{base}/responses` (model default `grok-4.5`), tools me
 * `{"type": "x_search"}` + filters, 5xx/timeout par retry (2 baar).
 *
 * Android roop ke niyam (pakka):
 * - **Key sirf Settings se** — chuna hua provider xAI ho (uske base
 *   URL ka host `api.x.ai`) aur uski key `ProviderKeyStore` me ho.
 *   Asal OAuth rasta (SuperGrok) Android me nahi hai — sirf API key.
 *   `prefer_api_key=True` wala niyam yaha khud-ba-khud lagta hai.
 * - **Koi default model/config nahi** — model hamesha `grok-4.5`
 *   (asal default); `reasoning_effort` / timeout / retries ki config
 *   override §4 ke config system ke saath aayegi (abhi koi source
 *   nahi, isliye constant).
 * - Date filter client-side validate hote hain (asal jaisa) taaki
 *   galat window par billable call na jale.
 * - Natija asal aakaar me: `{success, provider: "xai",
 *   credential_source: "xai", tool: "x_search", model, query, answer,
 *   citations, inline_citations, degraded, degraded_reason}`.
 *   `degraded: true` jab narrowing filter laga ho AUR xAI ne dono
 *   citation channels me kuch na diya ho (jawab model knowledge se
 *   aaya, X index se nahi).
 */

const val DEFAULT_X_SEARCH_MODEL: String = "grok-4.5"
const val DEFAULT_X_SEARCH_TIMEOUT_SECONDS: Int = 180
const val DEFAULT_X_SEARCH_RETRIES: Int = 2
val X_SEARCH_REASONING_EFFORTS: Set<String> = setOf("low", "medium", "high", "xhigh")
const val X_SEARCH_MAX_HANDLES: Int = 10
const val XAI_BASE_URL: String = "https://api.x.ai/v1"

/** Handles saaf karo: trim, `@` hatao, khaali phenko; 10 se zyada par galti. */
internal fun xSearchNormalizeHandles(handles: List<String>?, fieldName: String): List<String> {
    val cleaned = (handles ?: emptyList())
        .map { it.trim().trimStart('@') }
        .filter { it.isNotEmpty() }
    if (cleaned.size > X_SEARCH_MAX_HANDLES) {
        throw IllegalArgumentException("$fieldName supports at most $X_SEARCH_MAX_HANDLES handles")
    }
    return cleaned
}

/**
 * Sakht YYYY-MM-DD (asal `_parse_iso_date`) — khaali ho toh null.
 * Python `strptime("%Y-%m-%d")` jaisa: 4-ank saal, 1-2 ank
 * mahina/din, galat tareekh (30 Feb) par galti.
 */
internal fun xSearchParseIsoDate(value: String, fieldName: String): LocalDate? {
    val raw = value.trim()
    if (raw.isEmpty()) return null
    val match = Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})$""").matchEntire(raw)
        ?: throw IllegalArgumentException("$fieldName must be YYYY-MM-DD (got '$raw')")
    val (year, month, day) = match.destructured
    return try {
        LocalDate.of(year.toInt(), month.toInt(), day.toInt())
    } catch (e: Exception) {
        throw IllegalArgumentException("$fieldName must be YYYY-MM-DD (got '$raw')")
    }
}

/** Dono tareekh parse hon; from <= to; from aaj (UTC) se aage na ho. */
internal fun xSearchValidateDateRange(fromDate: String, toDate: String, todayUtc: LocalDate) {
    val parsedFrom = xSearchParseIsoDate(fromDate, "from_date")
    val parsedTo = xSearchParseIsoDate(toDate, "to_date")
    if (parsedFrom != null && parsedTo != null && parsedFrom > parsedTo) {
        throw IllegalArgumentException(
            "from_date (${parsedFrom}) must be on or before to_date (${parsedTo})"
        )
    }
    if (parsedFrom != null && parsedFrom > todayUtc) {
        throw IllegalArgumentException(
            "from_date (${parsedFrom}) is in the future; " +
                "X Search only indexes past posts (today UTC is ${todayUtc})"
        )
    }
}

/**
 * `{"type": "x_search"}` tool def + active filters (asal
 * `_build_x_search_tool_def`) — galat filter par ValueError jaisi galti.
 */
internal fun xSearchBuildToolDef(
    allowedXHandles: List<String>?,
    excludedXHandles: List<String>?,
    fromDate: String,
    toDate: String,
    enableImageUnderstanding: Boolean,
    enableVideoUnderstanding: Boolean,
    todayUtc: LocalDate
): Pair<JsonObject, List<String>> {
    val allowed = xSearchNormalizeHandles(allowedXHandles, "allowed_x_handles")
    val excluded = xSearchNormalizeHandles(excludedXHandles, "excluded_x_handles")
    if (allowed.isNotEmpty() && excluded.isNotEmpty()) {
        throw IllegalArgumentException(
            "allowed_x_handles and excluded_x_handles cannot be used together"
        )
    }
    xSearchValidateDateRange(fromDate, toDate, todayUtc)
    val activeFilters = ArrayList<String>()
    val toolDef = buildJsonObject {
        put("type", "x_search")
        if (allowed.isNotEmpty()) {
            put("allowed_x_handles", buildJsonArray { allowed.forEach { add(JsonPrimitive(it)) } })
            activeFilters.add("allowed_x_handles")
        }
        if (excluded.isNotEmpty()) {
            put("excluded_x_handles", buildJsonArray { excluded.forEach { add(JsonPrimitive(it)) } })
            activeFilters.add("excluded_x_handles")
        }
        if (fromDate.trim().isNotEmpty()) {
            put("from_date", fromDate.trim())
            activeFilters.add("from_date")
        }
        if (toDate.trim().isNotEmpty()) {
            put("to_date", toDate.trim())
            activeFilters.add("to_date")
        }
        if (enableImageUnderstanding) put("enable_image_understanding", true)
        if (enableVideoUnderstanding) put("enable_video_understanding", true)
    }
    return toolDef to activeFilters
}

/** Responses payload se message chunks nikalo (type == "message"). */
private fun xSearchMessageContents(payload: JsonObject): List<JsonObject> {
    val out = ArrayList<JsonObject>()
    val output = payload["output"] as? JsonArray ?: return out
    for (item in output) {
        val itemObj = item as? JsonObject ?: continue
        if ((itemObj["type"] as? JsonPrimitive)?.contentOrNull != "message") continue
        val content = itemObj["content"] as? JsonArray ?: continue
        for (c in content) {
            (c as? JsonObject)?.let { out.add(it) }
        }
    }
    return out
}

/** Jawab ka text: `output_text` pehle, warna message parts se jod kar. */
internal fun xSearchExtractResponseText(payload: JsonObject): String {
    val outputText = (payload["output_text"] as? JsonPrimitive)?.contentOrNull
        ?.trim()?.takeIf { it.isNotEmpty() }
    if (outputText != null) return outputText
    val parts = ArrayList<String>()
    for (c in xSearchMessageContents(payload)) {
        val type = (c["type"] as? JsonPrimitive)?.contentOrNull
        if (type != "output_text" && type != "text") continue
        val text = (c["text"] as? JsonPrimitive)?.contentOrNull
            ?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        parts.add(text)
    }
    return parts.joinToString("\n\n").trim()
}

/** Inline `url_citation` annotations (asal `_extract_inline_citations`). */
internal fun xSearchExtractInlineCitations(payload: JsonObject): List<JsonObject> {
    val out = ArrayList<JsonObject>()
    for (content in xSearchMessageContents(payload)) {
        val annotations = content["annotations"] as? JsonArray ?: continue
        for (a in annotations) {
            val ann = a as? JsonObject ?: continue
            if ((ann["type"] as? JsonPrimitive)?.contentOrNull != "url_citation") continue
            out.add(buildJsonObject {
                put("url", (ann["url"] as? JsonPrimitive)?.contentOrNull ?: "")
                put("title", (ann["title"] as? JsonPrimitive)?.contentOrNull ?: "")
                val start = (ann["start_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                val end = (ann["end_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                if (start != null) put("start_index", start) else put("start_index", JsonNull)
                if (end != null) put("end_index", end) else put("end_index", JsonNull)
            })
        }
    }
    return out
}

/** Degraded: filter laga ho aur dono citation channels khaali hon. */
internal fun xSearchComputeDegraded(
    activeFilters: List<String>,
    citations: JsonArray?,
    inlineCitations: List<JsonObject>
): Boolean {
    return activeFilters.isNotEmpty() &&
        (citations == null || citations.isEmpty()) && inlineCitations.isEmpty()
}

/**
 * HTTP galti ka sandesh (asal `_http_error_message`) — JSON body ho
 * toh `{code}: {error}` (code pehle se message me ho toh sirf
 * message); JSON na ho toh body text (500 akshar tak); kuch na ho
 * toh fallback.
 */
internal fun xSearchHttpErrorMessage(body: String?, fallback: String): String {
    val text = body?.trim() ?: ""
    if (text.isEmpty()) return fallback
    val parsed = try {
        Json.parseToJsonElement(text).jsonObject
    } catch (e: Exception) {
        null
    }
    if (parsed != null) {
        val code = (parsed["code"] as? JsonPrimitive)?.contentOrNull?.trim() ?: ""
        val message = (parsed["error"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: text
        val combined = if (code.isNotEmpty() && !message.contains(code)) "$code: $message" else message
        return combined.ifEmpty { fallback }
    }
    return text.take(500).ifEmpty { fallback }
}

/** Asal `_error_json` — `{success: false, provider, tool, error, error_type}`. */
internal fun xSearchErrorJson(error: String, errorType: String): String {
    return Json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("success", false)
            put("provider", "xai")
            put("tool", "x_search")
            put("error", error)
            put("error_type", errorType)
        }
    )
}

/**
 * `x_search` tool — asal `X_SEARCH_SCHEMA` akshar-ba-akshar (schema +
 * description), handler asal `x_search_tool` ka Android roop.
 */
class XSearchTool(
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore
) : ToolHandler {

    override val name: String = "x_search"

    override val description: String =
        "Search X (Twitter) posts, profiles, and threads using xAI's built-in " +
            "X Search tool. Read-only discovery only: use this for current " +
            "discussion, reactions, or claims on public X rather than general web " +
            "pages. Do not use it to post, reply, like, DM, upload media, delete, " +
            "or inspect the user's authenticated X account — those require a " +
            "separate authenticated X API surface outside this tool. Available " +
            "when xAI credentials are configured (SuperGrok OAuth or XAI_API_KEY)."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "query": {"type": "string", "description": "What to look up on X."},
            "allowed_x_handles": {"type": "array", "items": {"type": "string"}, "description": "Optional list of X handles to include exclusively (max 10)."},
            "excluded_x_handles": {"type": "array", "items": {"type": "string"}, "description": "Optional list of X handles to exclude (max 10)."},
            "from_date": {"type": "string", "description": "Optional start date in YYYY-MM-DD format."},
            "to_date": {"type": "string", "description": "Optional end date in YYYY-MM-DD format."},
            "enable_image_understanding": {"type": "boolean", "description": "Whether xAI should analyze images attached to matching X posts.", "default": false},
            "enable_video_understanding": {"type": "boolean", "description": "Whether xAI should analyze videos attached to matching X posts.", "default": false}
          },
          "required": ["query"]
        }
    """.trimIndent()

    /** Asal toolset naam `x_search` hai. */
    override val toolsets: Set<String> = setOf(Toolsets.X_SEARCH)

    /** Asal `check_x_search_requirements` ka Android roop: xAI chuna ho + key ho. */
    override fun isAvailable(): Boolean {
        if (!isXaiSelected()) return false
        val profile = selectedProfile() ?: return false
        return !providerKeyStore.getApiKey(profile.id).isNullOrBlank()
    }

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val query = with(ToolJson) { args.string("query") }?.trim()
        if (query.isNullOrEmpty()) {
            return@withContext ToolJson.error("query is required for x_search")
        }
        // Asal kram: pehle bearer, phir filter validation (galat
        // filter + bina key dono hon toh key wali galti pehle aati hai).
        val profile = selectedProfile()
        val apiKey = profile?.let { providerKeyStore.getApiKey(it.id) }?.trim()
        if (apiKey.isNullOrBlank()) {
            return@withContext ToolJson.error(
                "No xAI credentials available. Settings me xAI provider " +
                    "chuno aur XAI_API_KEY lagao."
            )
        }
        val baseUrl = profile.let { providerConfigStore.resolveBaseUrl(it) }
            .trim().trimEnd('/').takeIf { it.isNotEmpty() } ?: XAI_BASE_URL
        val todayUtc = LocalDate.now(ZoneOffset.UTC)
        val (toolDef, activeFilters) = try {
            xSearchBuildToolDef(
                allowedXHandles = args["allowed_x_handles"]?.jsonArray
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                excludedXHandles = args["excluded_x_handles"]?.jsonArray
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                fromDate = with(ToolJson) { args.string("from_date") } ?: "",
                toDate = with(ToolJson) { args.string("to_date") } ?: "",
                enableImageUnderstanding = with(ToolJson) { args.bool("enable_image_understanding") },
                enableVideoUnderstanding = with(ToolJson) { args.bool("enable_video_understanding") },
                todayUtc = todayUtc
            )
        } catch (e: IllegalArgumentException) {
            return@withContext ToolJson.error(e.message ?: "invalid x_search arguments")
        }
        val payload = buildJsonObject {
            put("model", DEFAULT_X_SEARCH_MODEL)
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", query)
                })
            })
            put("tools", buildJsonArray { add(toolDef) })
            put("store", false)
        }
        val responseBody = try {
            postWithRetries("$baseUrl/responses", apiKey, payload)
        } catch (e: SocketTimeoutException) {
            return@withContext xSearchErrorJson(
                "xAI x_search timed out after $DEFAULT_X_SEARCH_TIMEOUT_SECONDS seconds",
                "ReadTimeout"
            )
        } catch (e: XSearchHttpException) {
            return@withContext xSearchErrorJson(
                xSearchHttpErrorMessage(e.body, e.message ?: "xAI x_search failed"),
                "HTTPError"
            )
        } catch (e: Exception) {
            return@withContext xSearchErrorJson(
                e.message ?: e::class.simpleName ?: "xAI x_search failed",
                e::class.simpleName ?: "Exception"
            )
        }
        val data = try {
            Json.parseToJsonElement(responseBody).jsonObject
        } catch (e: Exception) {
            return@withContext xSearchErrorJson(
                "Could not parse xAI Responses API reply as JSON",
                e::class.simpleName ?: "Exception"
            )
        }
        val citations = data["citations"] as? JsonArray ?: buildJsonArray {}
        val inlineCitations = xSearchExtractInlineCitations(data)
        val degraded = xSearchComputeDegraded(activeFilters, citations, inlineCitations)
        ToolJson.ok {
            put("provider", "xai")
            put("credential_source", "xai")
            put("tool", "x_search")
            put("model", DEFAULT_X_SEARCH_MODEL)
            put("query", query)
            put("answer", xSearchExtractResponseText(data))
            put("citations", citations)
            put("inline_citations", buildJsonArray {
                inlineCitations.forEach { add(it) }
            })
            put("degraded", degraded)
            if (degraded) {
                put(
                    "degraded_reason",
                    "no citations returned despite filters: ${activeFilters.joinToString(", ")}"
                )
            } else {
                put("degraded_reason", JsonNull)
            }
        }
    }

    /**
     * POST with retries (asal `_post_with_retries`): 5xx / timeout /
     * connection par dobara (2 retry), beech me
     * `min(5.0, 1.5 * (attempt + 1))` second ruk kar. 4xx par turant
     * `XSearchHttpException` (retry nahi). Kamyabi par body text.
     */
    private suspend fun postWithRetries(url: String, apiKey: String, payload: JsonObject): String {
        val jsonMediaType = "application/json; charset=utf-8".toMediaType()
        var lastFailure: Exception? = null
        for (attempt in 0..DEFAULT_X_SEARCH_RETRIES) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "Hermes-Agent/Android")
                    .post(Json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMediaType))
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    if (response.isSuccessful) return body
                    if (response.code >= 500 && attempt < DEFAULT_X_SEARCH_RETRIES) {
                        lastFailure = XSearchHttpException(response.code, body)
                    } else {
                        throw XSearchHttpException(response.code, body)
                    }
                }
            } catch (e: XSearchHttpException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e
                if (attempt >= DEFAULT_X_SEARCH_RETRIES) throw e
            }
            delay((minOf(5.0, 1.5 * (attempt + 1)) * 1000).toLong())
        }
        throw lastFailure ?: RuntimeException("x_search request did not return a response")
    }

    private fun selectedProfile() =
        ProviderRegistry.find(providerConfigStore.getSelectedProviderId())

    /** Asal gate ka Android roop: chune provider ka base URL xAI wala ho. */
    private fun isXaiSelected(): Boolean {
        val profile = selectedProfile() ?: return false
        val host = hostOf(providerConfigStore.resolveBaseUrl(profile))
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

    companion object {
        private val httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_X_SEARCH_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

/** 4xx/5xx jawab — body ke saath (retry faisle ke liye). */
private class XSearchHttpException(val code: Int, val body: String) :
    RuntimeException("xAI x_search failed (HTTP $code)")
