package com.hermes.agent.tools

import com.hermes.agent.providers.FunctionDefinitionDto
import com.hermes.agent.providers.ToolDefinitionDto
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Locale

/**
 * Tool-search oracle test — Kotlin (asal project files) vs asal Python
 * (`tools/tool_search.py` + `tools/tool_search_catalog.py` +
 * `tools/tool_search_validation.py`).
 *
 * Dono taraf WAHI fake tool defs, WAHI config, WAHI registry toolsets
 * hain; `CASE|...` lines byte-barabar honi chahiye (diff khaali).
 * `kt_` lines Kotlin-only hain (end-to-end dispatch check).
 *
 * Design notes (dono taraf same):
 * - Defer list explicit hai (default config par nirbhar nahi) taaki
 *   Python ka `load_config_readonly` monkeypatch aur Kotlin ka
 *   `fromRaw` ek hi set dein.
 * - `mcp__github__create_issue` Kotlin registry me toolsets
 *   {"mcp-github", "file"} se darj hai — "file" se woh API_SERVER
 *   defs me aata hai, "mcp-github" (pehla) se uska source "mcp"
 *   banta hai. Python registry me uska toolset "mcp-github" hai.
 * - Python side `hidden_declared_sources` ko [] (aur unavailable
 *   case me fixed rows) par monkeypatch karta hai — Android par
 *   declared MCP servers hote hi nahi.
 * - `validateDeferredCallArgs`: full jsonschema validation ke cases
 *   NAHI hain — JVM par jsonschema lib nahi hai (fail-open, asal
 *   bhi validator na hone par fail-open karta hai); required-field
 *   cases hi compare hote hain.
 * - `stringListArg` me number/bool items ka farak (Python `str(item
 *   or "")` falsy ko chhodta hai, Kotlin "0" rakhta hai) test nahi
 *   hai — model se aise args aate hi nahi.
 */
fun toolDef(name: String, description: String, props: List<String>, required: List<String>): ToolDefinitionDto {
    return ToolDefinitionDto(
        function = FunctionDefinitionDto(
            name = name,
            description = description,
            parameters = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    for (p in props) putJsonObject(p) { put("type", "string") }
                }
                putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
            }
        )
    )
}

class FakeHandler(
    override val name: String,
    override val toolsets: Set<String>,
    override val schemaJson: String,
    override val description: String = ""
) : ToolHandler {
    override fun isAvailable(): Boolean = true
    override suspend fun execute(argsJson: String): String =
        ToolJson.ok { put("echo", name) }
}

val DEFER_LIST = listOf(
    "todo_list", "session_search", "image_generate",
    "process_manage", "cronjob_manage", "mcp__github__create_issue"
)

val FAKE_DEFS: List<ToolDefinitionDto> = listOf(
    toolDef(
        "todo_list",
        "Create and manage todo items with priorities and due dates.",
        listOf("title", "due_date", "priority"), listOf("title")
    ),
    toolDef(
        "session_search",
        "Search past conversation sessions by keyword.",
        listOf("query", "limit"), listOf("query")
    ),
    toolDef(
        "image_generate",
        "Generate an image from a text prompt.",
        listOf("prompt", "size"), listOf("prompt")
    ),
    toolDef(
        "process_manage",
        "List and manage background processes.",
        listOf("action", "process_id"), listOf("action")
    ),
    toolDef(
        "cronjob_manage",
        "Create, list, update and remove scheduled cron jobs.",
        listOf("action", "job_id", "prompt", "schedule"), listOf("action")
    ),
    toolDef(
        "execute_code",
        "Execute code in a sandboxed environment.",
        listOf("code", "language"), listOf("code")
    ),
    toolDef(
        "kanban_show",
        "Show the kanban board with cards and columns.",
        listOf("board_id"), emptyList()
    ),
    toolDef(
        "mcp__github__create_issue",
        "Create a GitHub issue in a repository. Supports labels e.g. bug and enhancement.",
        listOf("title", "body", "labels"), listOf("title")
    ),
    toolDef(
        "read_file",
        "Read a file from disk.",
        listOf("path"), listOf("path")
    ),
    toolDef(
        "web_search",
        "Search the web for current information.",
        listOf("query"), listOf("query")
    )
)

val FAKE_TOOLSETS: Map<String, Set<String>> = mapOf(
    "todo_list" to setOf("todo"),
    "session_search" to setOf("session_search"),
    "image_generate" to setOf("image_gen"),
    "process_manage" to setOf("terminal"),
    "cronjob_manage" to setOf("cronjob"),
    "execute_code" to setOf("code_execution"),
    "kanban_show" to setOf("kanban"),
    "mcp__github__create_issue" to setOf("mcp-github", "file"),
    "read_file" to setOf("file"),
    "web_search" to setOf("web")
)

/** Asal registry ke REAL parameters (validate cases ke liye).
 *  `tools/read_file_tool.py` / `tools/session_search_tool.py` se
 *  (oracle bhi inhi ko padhta hai — validate real schema se hoti
 *  hai, fake minimal schema se nahi). FAKE_DEFS wale chhote
 *  schemas search/catalog cases ke liye wahi rehte hain. */
val REAL_PARAMS_READ_FILE: String = """{"properties": {"limit": {"default": 2000, "description": "Maximum number of lines to read (default: 2000, max: 2000). Reads are additionally capped at a ~100K-character budget with a next_offset continuation.", "maximum": 2000, "type": "integer"}, "offset": {"default": 1, "description": "Line number to start reading from (1-indexed, default: 1)", "minimum": 1, "type": "integer"}, "path": {"description": "Path to the file to read (absolute, relative, or ~/path)", "type": "string"}}, "required": ["path"], "type": "object"}"""
val REAL_PARAMS_SESSION_SEARCH: String = """{"properties": {"after": {"description": "Discovery shape only. Inclusive lower bound on session start time. ISO date/datetime (e.g. 2026-06-01) or relative duration (7d, 24h, 2w = within the last N). Use only when the user names a time frame. sort is a ranking bias, not a bound.", "type": "string"}, "around_message_id": {"description": "Scroll shape. Message id to center the window on — use match_message_id from a discovery result, or any id from a prior window.", "type": "integer"}, "before": {"description": "Discovery shape only. Exclusive upper bound on session start time. ISO date/datetime (a date-only value is midnight UTC that day) or relative duration (7d = older than a week). Use only when the user names a time frame.", "type": "string"}, "detail": {"default": "adaptive", "description": "Discovery shape only. 'adaptive' (default) fully hydrates the top-ranked result and returns only the exact anchor message for lower-ranked results. 'full' returns bookends and the complete anchored window for every result.", "enum": ["adaptive", "full"], "type": "string"}, "exclude_session_ids": {"description": "Discovery shape only. Session ids already inspected this task. Those sessions and their lineage are omitted so a later query explores instead of repeating the same hit. Cap 20.", "items": {"type": "string"}, "type": "array"}, "limit": {"default": 3, "description": "Discovery shape only. Max sessions to return (default 3, max 10). Bump to 5–10 when the topic likely spans several sessions and you want to pick the right one to scroll into.", "type": "integer"}, "profile": {"description": "Optional. Read sessions from another Hermes profile's database (read-only). Use when resolving an `@session:<profile>/<id>` link: pass the profile segment here with session_id as the id segment. Omit to use the current profile.", "type": "string"}, "query": {"description": "Search query (discovery shape). Keywords, phrases, or boolean expressions to find in past sessions. Omit to browse recent sessions. Ignored when session_id + around_message_id are set (scroll shape).", "type": "string"}, "role_filter": {"description": "Optional. Comma-separated roles to include. Discovery defaults to 'user,assistant' (tool output is usually noise). Pass 'user,assistant,tool' to include tool output (debugging tool behaviour) or 'tool' to search tool output only.", "type": "string"}, "session_id": {"description": "Scroll shape. Session to read inside. Use the session_id returned from a prior discovery call. Must be paired with around_message_id.", "type": "string"}, "sort": {"description": "Discovery shape only. Temporal bias on top of FTS5 ranking: omit for relevance-only (exploratory recall), 'newest' for \"where did we leave X\", 'oldest' for \"how did X start\".", "enum": ["newest", "oldest"], "type": "string"}, "window": {"default": 5, "description": "Scroll shape only. Messages to return on each side of the anchor (anchor itself always included). Clamped to [1, 20]. Default 5.", "type": "integer"}}, "required": [], "type": "object"}"""

fun fakeRegistry(): ToolRegistry {
    val registry = ToolRegistry()
    for (def in FAKE_DEFS) {
        val fn = def.function
        // schemaJson KHUD parameters object hai (asal ToolHandler
        // contract — validateDeferredCallArgs ise seedha padhta hai).
        // read_file / session_search ke liye ASAL parameters (upar
        // wale REAL_PARAMS_*) — oracle bhi validate me real schema
        // padhta hai; baaki tools ke fake chhote schemas wahi hain.
        // description ASAL wali (FAKE_DEFS se) — dispatch ke tools
        // map me oracle jaisi description aani chahiye.
        val schemaJson = when (fn.name) {
            "read_file" -> REAL_PARAMS_READ_FILE
            "session_search" -> REAL_PARAMS_SESSION_SEARCH
            else -> Json.Default.encodeToString(
                JsonObject.serializer(),
                fn.parameters ?: buildJsonObject { }
            )
        }
        registry.register(
            FakeHandler(
                fn.name, FAKE_TOOLSETS[fn.name] ?: emptySet(), schemaJson,
                fn.description ?: ""
            )
        )
    }
    return registry
}

fun fakeConfig(): ToolSearch.ToolSearchConfig = ToolSearch.ToolSearchConfig.fromRaw(
    mapOf(
        "enabled" to "auto",
        "threshold_pct" to 5,
        "search_default_limit" to 5,
        "max_search_limit" to 25,
        "listing" to "auto",
        "listing_max_tokens" to 4000,
        "defer" to DEFER_LIST
    )
)

/** DTO encode — cache_control:null nahi (asal dict me woh key nahi hoti). */
val ENC_JSON = Json { encodeDefaults = true; explicitNulls = false }

fun esc(s: String): String =
    s.replace("\\", "\\\\").replace("\n", "\\n").replace("|", "/")

fun case(test: String, key: String, value: String) {
    println("CASE|$test|$key|${esc(value)}")
}

fun canon(el: JsonElement): JsonElement = when (el) {
    is JsonObject -> buildJsonObject {
        el.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, canon(v)) }
    }
    is JsonArray -> buildJsonArray { el.forEach { add(canon(it)) } }
    else -> el
}

fun canonStr(json: String): String =
    Json.Default.encodeToString(
        JsonElement.serializer(),
        canon(Json.Default.parseToJsonElement(json))
    )

/**
 * Error string se "error" field — dispatch/normalize ki galtiyon ka
 * envelope dono taraf alag hai (Kotlin `ToolJson.error` me
 * `success:false` bhi hota hai, asal `tool_error` me nahi), par
 * message ek hai; isliye in cases me sirf message compare hota hai.
 * `validateDeferredCallArgs` ki galti isse alag hai (poora JSON
 * compare hota hai — uske fields asal jaisi hain).
 */
fun errField(json: String): String = try {
    Json.Default.parseToJsonElement(json).jsonObject["error"]
        ?.jsonPrimitive?.content ?: json
} catch (e: Exception) {
    json
}

fun dispatchLine(json: String): String {
    val el = Json.Default.parseToJsonElement(json)
    val obj = el as? JsonObject ?: return canonStr(json)
    return if ("error" in obj) "ERR|${errField(json)}" else canonStr(json)
}

/**
 * JSON parser ka message har implementation me alag hota hai
 * (Python `json` vs kotlinx) — "is not valid JSON:" ke baad ka
 * hissa compare nahi hota, sirf fixed prefix.
 */
fun normJsonErr(s: String): String {
    val marker = "is not valid JSON:"
    val idx = s.indexOf(marker)
    return if (idx >= 0) s.substring(0, idx + marker.length) else s
}

fun fmtScore(d: Double): String =
    if (d.isInfinite()) "inf" else String.format(Locale.US, "%.6f", d)

fun configStr(c: ToolSearch.ToolSearchConfig): String =
    listOf(
        c.enabled, c.thresholdPct.toString(), c.searchDefaultLimit.toString(),
        c.maxSearchLimit.toString(), c.listing, c.listingMaxTokens.toString(),
        // Raw defer (null = koi list nahi) — effective set yaha nahi,
        // kyunki Python aur Kotlin ke curated defaults jaan-boojh kar
        // alag hain (Android subset); effective set classify/assemble
        // cases me explicit config se napta hai.
        c.deferTools?.sorted()?.joinToString(",") ?: "null"
    ).joinToString("|")

fun searchLine(catalog: List<ToolSearch.CatalogEntry>, query: String, limit: Int): String {
    val hits = ToolSearch.searchCatalog(catalog, query, limit)
    val stats = ToolSearch.corpusStats(catalog)
    val exact = query.trim().lowercase()
    return hits.joinToString(",") { entry ->
        val score = if (entry.name.lowercase() == exact) Double.POSITIVE_INFINITY
        else ToolSearch.bm25Score(
            ToolSearch.tokenize(query), entry.tokens,
            stats.avgDl, stats.docFreq, stats.nDocs
        )
        "${entry.name}:${fmtScore(score)}"
    }
}

fun main() {
    val registry = fakeRegistry()
    val config = fakeConfig()
    val catalog = ToolSearch.buildCatalog(FAKE_DEFS, registry)
    val catalogNoReg = ToolSearch.buildCatalog(FAKE_DEFS, null)

    // ---- Stemmer battery (fixed words + catalog ke saare tokens) ----
    val words = listOf(
        "issues", "dying", "skies", "running", "relational", "generally",
        "communism", "arsenal", "skis", "lying", "tying", "idly", "gently",
        "ugly", "early", "only", "singly", "inning", "outing", "canning",
        "herring", "earring", "proceed", "exceed", "succeed", "andes",
        "atlas", "bias", "cosmos", "dyeing", "howe", "news", "sky", "cats",
        "caresses", "ponies", "ties", "caress", "feed", "agreed",
        "plastered", "bled", "motoring", "sing", "conflated", "troubled",
        "sized", "hopping", "tanned", "falling", "hissing", "fizzed",
        "failing", "filing", "happy", "conditional", "rational", "valenci",
        "hesitanci", "digitizer", "conformabli", "radicalli", "differentli",
        "vileli", "analogousli", "vietnamization", "predication", "operator",
        "feudalism", "decisiveness", "hopefulness", "callousness",
        "formaliti", "sensitiviti", "sensibiliti", "triplicate",
        "formative", "formalize", "electriciti", "electrical", "hopeful",
        "goodness", "revival", "allowance", "inference", "airliner",
        "gyroscopic", "adjustable", "defensible", "irritant", "replacement",
        "adjustment", "dependent", "adoption", "homologou", "activate",
        "angulariti", "homologous", "effective", "bowdlerize", "probate",
        "rate", "cease", "controll", "roll", "a", "an", "the", "is"
    )
    for (w in words) case("stem", w, EnglishStemmer.stem(w))
    case("stem", "", EnglishStemmer.stem(""))
    val catalogTokens = catalog.flatMap { it.tokens }.toSortedSet()
    for (t in catalogTokens) case("catoken", t, EnglishStemmer.stem(t))

    // ---- Tokenize / search-text ----
    for (text in listOf(
        "Create GitHub Issue!", "todo_list: manage TODOS", "e.g. test i.e. demo",
        "", "a-b_c.d:e"
    )) {
        case("tokenize", text, ToolSearch.tokenize(text).joinToString(","))
    }
    for (def in FAKE_DEFS) {
        case(
            "searchtext", def.function.name,
            ToolSearch.entrySearchText(def, ToolSearch.listingGroupLabel("mcp-github"))
        )
    }

    // ---- Config ----
    case("config", "default", configStr(fakeConfig()))
    case("config", "null", configStr(ToolSearch.ToolSearchConfig.fromRaw(null)))
    case("config", "empty", configStr(ToolSearch.ToolSearchConfig.fromRaw(emptyMap())))
    case(
        "config", "off",
        configStr(ToolSearch.ToolSearchConfig.fromRaw(mapOf("enabled" to "off")))
    )
    case(
        "config", "aliases",
        configStr(
            ToolSearch.ToolSearchConfig.fromRaw(
                mapOf("enabled" to "YES", "listing" to "0", "threshold_pct" to "250")
            )
        )
    )
    case(
        "config", "clamps",
        configStr(
            ToolSearch.ToolSearchConfig.fromRaw(
                mapOf(
                    "search_default_limit" to 99, "max_search_limit" to 10,
                    "listing_max_tokens" to 50, "threshold_pct" to -5
                )
            )
        )
    )
    case(
        "config", "badnumbers",
        configStr(
            ToolSearch.ToolSearchConfig.fromRaw(
                mapOf(
                    "max_search_limit" to "abc", "search_default_limit" to "x",
                    "threshold_pct" to "x", "listing_max_tokens" to "y"
                )
            )
        )
    )
    case(
        "config", "scalardefer",
        configStr(ToolSearch.ToolSearchConfig.fromRaw(mapOf("defer" to "todo_list")))
    )
    case(
        "config", "emptydefer",
        configStr(ToolSearch.ToolSearchConfig.fromRaw(mapOf("defer" to emptyList<String>())))
    )
    case(
        "config", "bogus",
        configStr(
            ToolSearch.ToolSearchConfig.fromRaw(
                mapOf("enabled" to "maybe", "listing" to "sometimes")
            )
        )
    )
    for (v in listOf("auto", "ON", "Yes", "TRUE", "1", "0", "no", "false", "bogus", "", " on ")) {
        case("tristate", v, ToolSearch.ToolSearchConfig.triState(v))
    }
    case(
        "clampedint", "cases",
        listOf(
            ToolSearch.ToolSearchConfig.clampedInt("5", 5, 1, 50),
            ToolSearch.ToolSearchConfig.clampedInt("abc", 5, 1, 50),
            ToolSearch.ToolSearchConfig.clampedInt(99, 5, 1, 50),
            ToolSearch.ToolSearchConfig.clampedInt(-3, 5, 1, 50),
            ToolSearch.ToolSearchConfig.clampedInt(7.9, 5, 1, 50),
            ToolSearch.ToolSearchConfig.clampedInt(null, 5, 1, 50)
        ).joinToString(",")
    )
    case(
        "safefloat", "cases",
        listOf(
            ToolSearch.ToolSearchConfig.safeFloat("2.5", 5.0),
            ToolSearch.ToolSearchConfig.safeFloat("x", 5.0),
            ToolSearch.ToolSearchConfig.safeFloat(7, 5.0),
            ToolSearch.ToolSearchConfig.safeFloat(null, 5.0)
        ).joinToString(",")
    )

    // ---- Catalog / BM25 ----
    for (entry in catalog) {
        case(
            "catalog", entry.name,
            "${entry.source}|${entry.sourceName}|${entry.tokens.joinToString(",")}"
        )
    }
    for (entry in catalogNoReg) {
        case(
            "catalog-noreg", entry.name,
            "${entry.source}|${entry.sourceName}|${entry.tokens.joinToString(",")}"
        )
    }
    val stats = ToolSearch.corpusStats(catalog)
    case("corpus", "stats", "${stats.docLengths.joinToString(",")}|${fmtScore(stats.avgDl)}|${stats.nDocs}")
    case(
        "corpus", "docfreq",
        stats.docFreq.entries.sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
    )
    case("gatetoken", "github create issue", ToolSearch.gateToken(ToolSearch.tokenize("github create issue"), stats.docFreq, stats.nDocs))
    case("gatetoken", "todo list", ToolSearch.gateToken(ToolSearch.tokenize("todo list"), stats.docFreq, stats.nDocs))
    for (n in listOf(0, 1, 3, 4, 5, 8, 10)) {
        case("coverage", n.toString(), ToolSearch.requiredTermCoverage(n).toString())
    }
    val queries = listOf(
        "github create issue" to 5, "todo list" to 5, "search sessions" to 5,
        "manage cron jobs" to 5, "execute code" to 5, "show kanban board" to 5,
        "create image" to 5, "list processes" to 5, "read file" to 5,
        "search web" to 5, "nonsense zzz" to 5, "todo" to 5, "github issue" to 5,
        "todo_list" to 5, "run shell command execute code python" to 5,
        "" to 5, "github create issue" to 1, "github create issue" to 0,
        "todo list" to 2, "manage cron jobs" to 10
    )
    for ((q, lim) in queries) case("search", "$q|$lim", searchLine(catalog, q, lim))
    case("search", "empty-catalog|5", searchLine(emptyList(), "todo list", 5))

    // ---- shortDesc / group label / clip ----
    for (d in listOf(
        "Short desc.",
        "Create a GitHub issue in a repository. Supports labels e.g. bug and enhancement.",
        "First sentence here! Second one follows. Third too?",
        "No sentence end at all just words words words words words words words words",
        "A very long description that keeps going and going and going and going and going and going past sixty chars.",
        ""
    )) {
        case("shortdesc", d.take(30), ToolSearch.shortDesc(d))
    }
    for (s in listOf("mcp-github", "kanban", "", "mcp-linear", "file")) {
        case("grouplabel", s, ToolSearch.listingGroupLabel(s))
    }
    case("clip", "short", ToolSearch.clipDescription("abc"))
    case("clip", "exact500", ToolSearch.clipDescription("x".repeat(500)))
    case("clip", "long", ToolSearch.clipDescription("y".repeat(600)).takeLast(5))
    case("clip", "longlen", ToolSearch.clipDescription("y".repeat(600)).length.toString())

    // ---- Listing ----
    val deferrable = ToolSearch.classifyTools(FAKE_DEFS, config.effectiveDeferTools, registry).second
    for (budget in listOf(4000, 100, 65, 60, 55, 50, 40, 20, 10, 1)) {
        val (text, form) = ToolSearch.buildCatalogListingWithForm(deferrable, registry, maxTokens = budget)
        case("listing", budget.toString(), "$form|${text ?: ""}")
    }
    val (emptyText, emptyForm) = ToolSearch.buildCatalogListingWithForm(emptyList(), registry)
    case("listing", "empty", "$emptyForm|${emptyText ?: ""}")
    val unavailable = listOf(
        mapOf<String, Any?>("name" to "linear", "tool_count" to 3, "unavailable" to "token expired")
    )
    val (unText, unForm) = ToolSearch.buildCatalogListingWithForm(
        deferrable, registry, maxTokens = 4000, unavailable = unavailable
    )
    case("listing", "unavailable", "$unForm|${unText ?: ""}")
    val (noRegText, noRegForm) = ToolSearch.buildCatalogListingWithForm(deferrable, null, maxTokens = 4000)
    case("listing", "noreg", "$noRegForm|${noRegText ?: ""}")

    // ---- Classify / tokens / activate / budget ----
    val (visible, defs) = ToolSearch.classifyTools(FAKE_DEFS, config.effectiveDeferTools, registry)
    case("classify", "visible", visible.map { it.function.name }.joinToString(","))
    case("classify", "deferrable", defs.map { it.function.name }.joinToString(","))
    val (vis2, def2) = ToolSearch.classifyTools(FAKE_DEFS, null, registry)
    case("classify", "nodefer-visible", vis2.map { it.function.name }.joinToString(","))
    case("classify", "nodefer-deferrable", def2.map { it.function.name }.joinToString(","))
    val bridgeDef = toolDef("tool_search", "bridge", listOf("queries"), listOf("queries"))
    val (vis3, def3) = ToolSearch.classifyTools(FAKE_DEFS + bridgeDef, config.effectiveDeferTools, registry)
    case("classify", "bridge-dropped-visible", vis3.map { it.function.name }.joinToString(","))
    case("classify", "bridge-dropped-deferrable", def3.map { it.function.name }.joinToString(","))
    case("tokens", "deferrable", ToolSearch.estimateTokensFromSchemas(defs).toString())
    case("tokens", "one", ToolSearch.estimateTokensFromSchemas(listOf(FAKE_DEFS[0])).toString())
    case("tokens", "empty", ToolSearch.estimateTokensFromSchemas(emptyList()).toString())
    for ((enabled, toks, conn) in listOf(
        Triple("off", 100, false), Triple("auto", 100, false), Triple("auto", 0, false),
        Triple("auto", 0, true), Triple("on", 0, false), Triple("off", 0, true)
    )) {
        val c = ToolSearch.ToolSearchConfig(enabled = enabled)
        case("activate", "$enabled|$toks|$conn", ToolSearch.shouldActivate(c, toks, 200000, conn).toString())
    }
    for (ctx in listOf<Int?>(null, 0, 1000, 100000, 200000, 1000000)) {
        case("budget", ctx.toString(), ToolSearch.listingTokenBudget(config, ctx).toString())
    }

    // ---- Bridge schemas / assemble ----
    for ((count, listing, form, conn) in listOf(
        listOf(6, null, "", false), listOf(0, null, "", false), listOf(6, "SOME LISTING", "full", false),
        listOf(6, "SOME LISTING", "groups", true), listOf(6, "SOME LISTING", "mixed", false)
    )) {
        val schemas = ToolSearch.bridgeToolSchemas(
            count as Int, listing as String?, form as String, conn as Boolean
        )
        val encoded = schemas.joinToString(",") { ENC_JSON.encodeToString(ToolDefinitionDto.serializer(), it) }
        case("bridge", "$count|$form|$conn", canonStr("[$encoded]"))
    }
    fun assembleLine(defsIn: List<ToolDefinitionDto>, cfg: ToolSearch.ToolSearchConfig, ctx: Int?): String {
        val r = ToolSearch.assembleToolDefs(defsIn, registry, cfg, ctx)
        return "${r.activated}|${r.tier}|${r.listingForm}|${r.deferredCount}|${r.deferredTokens}|" +
            "${r.thresholdTokens}|${r.toolDefs.map { it.function.name }.joinToString(",")}"
    }
    case("assemble", "auto-200k", assembleLine(FAKE_DEFS, config, 200000))
    case("assemble", "auto-nullctx", assembleLine(FAKE_DEFS, config, null))
    case("assemble", "auto-tinyctx", assembleLine(FAKE_DEFS, config, 1000))
    case(
        "assemble", "off",
        assembleLine(FAKE_DEFS, ToolSearch.ToolSearchConfig(enabled = "off"), 200000)
    )
    case(
        "assemble", "listing-off",
        assembleLine(
            FAKE_DEFS,
            ToolSearch.ToolSearchConfig.fromRaw(
                mapOf("enabled" to "auto", "defer" to DEFER_LIST, "listing" to "off")
            ),
            200000
        )
    )
    case("assemble", "visible-only", assembleLine(visible, config, 200000))
    case(
        "assemble", "with-bridge-in",
        assembleLine(
            FAKE_DEFS + ToolSearch.bridgeToolSchemas(6),
            config, 200000
        )
    )
    case("assemble", "empty", assembleLine(emptyList(), config, 200000))

    // ---- Dispatch: tool_search ----
    fun searchArgsJson(queries: JsonElement, limit: Int? = null): JsonObject = buildJsonObject {
        put("queries", queries)
        if (limit != null) put("limit", limit)
    }
    val searchCases = listOf(
        "two" to searchArgsJson(buildJsonArray {
            add(JsonPrimitive("github create issue")); add(JsonPrimitive("todo list"))
        }),
        "bare-string" to searchArgsJson(JsonPrimitive("todo list")),
        "limit2" to searchArgsJson(
            buildJsonArray { add(JsonPrimitive("todo list")) }, limit = 2
        ),
        "limit99" to searchArgsJson(
            buildJsonArray { add(JsonPrimitive("todo list")) }, limit = 99
        ),
        "empty-q" to searchArgsJson(buildJsonArray {}),
        "eight-q" to searchArgsJson(buildJsonArray {
            for (i in 1..8) add(JsonPrimitive("q$i"))
        }),
        "nomatch" to searchArgsJson(buildJsonArray { add(JsonPrimitive("nonsense zzz")) }),
        "noqueries" to buildJsonObject { put("limit", 5) },
        "numquery" to searchArgsJson(buildJsonArray { add(JsonPrimitive(123)) })
    )
    for ((key, args) in searchCases) {
        case("dispatch-search", key, dispatchLine(ToolSearch.dispatchToolSearch(args, registry, config)))
    }

    // ---- Dispatch: tool_describe ----
    fun describeArgsJson(names: JsonElement): JsonObject = buildJsonObject { put("names", names) }
    val describeCases = listOf(
        "two" to describeArgsJson(buildJsonArray {
            add(JsonPrimitive("todo_list")); add(JsonPrimitive("mcp__github__create_issue"))
        }),
        "bare-string" to describeArgsJson(JsonPrimitive("todo_list")),
        "notfound" to describeArgsJson(buildJsonArray { add(JsonPrimitive("nope_nonexistent")) }),
        "direct" to describeArgsJson(buildJsonArray { add(JsonPrimitive("execute_code")) }),
        "dedupe" to describeArgsJson(buildJsonArray {
            add(JsonPrimitive("todo_list")); add(JsonPrimitive("todo_list"))
        }),
        "empty" to describeArgsJson(buildJsonArray {}),
        "eleven" to describeArgsJson(buildJsonArray {
            for (i in 1..11) add(JsonPrimitive("n$i"))
        }),
        "suffix" to describeArgsJson(buildJsonArray { add(JsonPrimitive("create_issue")) }),
        "nonames" to buildJsonObject {}
    )
    for ((key, args) in describeCases) {
        case("dispatch-describe", key, dispatchLine(ToolSearch.dispatchToolDescribe(args, registry, config)))
    }

    // ---- normalize / localBatchError / notDeferrable / validate / resolve ----
    fun callArgsJson(vararg entries: Pair<String, String>): JsonObject = buildJsonObject {
        putJsonArray("calls") {
            for ((n, a) in entries) add(buildJsonObject {
                put("name", n)
                put("arguments", Json.Default.parseToJsonElement(a).jsonObject)
            })
        }
    }
    val normalizeCases = listOf(
        "batch2" to callArgsJson("todo_list" to """{"title":"x"}""", "session_search" to """{"query":"y"}"""),
        "legacy" to buildJsonObject {
            put("name", "todo_list")
            put("arguments", Json.Default.parseToJsonElement("""{"title":"x"}""").jsonObject)
        },
        "string-calls" to buildJsonObject {
            put("calls", """[{"name":"todo_list","arguments":{"title":"x"}}]""")
        },
        "dict-calls" to buildJsonObject {
            put("calls", buildJsonObject {
                put("name", "todo_list")
                put("arguments", Json.Default.parseToJsonElement("""{"title":"x"}""").jsonObject)
            })
        },
        "string-args" to buildJsonObject {
            putJsonArray("calls") {
                add(buildJsonObject {
                    put("name", "todo_list"); put("arguments", """{"title":"x"}""")
                })
            }
        },
        "empty-args" to buildJsonObject {
            putJsonArray("calls") {
                add(buildJsonObject { put("name", "todo_list"); put("arguments", "") })
            }
        },
        "no-name" to buildJsonObject {
            putJsonArray("calls") {
                add(buildJsonObject {
                    put("arguments", Json.Default.parseToJsonElement("""{"title":"x"}""").jsonObject)
                })
            }
        },
        "bridge-name" to callArgsJson("tool_search" to """{"queries":["x"]}"""),
        "empty-calls" to buildJsonObject { putJsonArray("calls") {} },
        "badjson-calls" to buildJsonObject { put("calls", "not json") },
        "badjson-args" to buildJsonObject {
            putJsonArray("calls") {
                add(buildJsonObject { put("name", "todo_list"); put("arguments", "not json") })
            }
        },
        "num-args" to buildJsonObject {
            putJsonArray("calls") {
                add(buildJsonObject { put("name", "todo_list"); put("arguments", 5) })
            }
        },
        "no-calls-no-name" to buildJsonObject { put("prompt", "x") }
    )
    for ((key, args) in normalizeCases) {
        val (entries, err) = ToolSearch.normalizeToolCallEntries(args)
        val value = if (err != null) "ERR|${normJsonErr(errField(err))}"
        else entries.joinToString(";") {
            "${it.name}=${canonStr(Json.Default.encodeToString(JsonObject.serializer(), it.arguments))}"
        }
        case("normalize", key, value)
    }
    val batchEntries = listOf(
        ToolSearch.ToolCallEntry(
            "todo_list",
            Json.Default.parseToJsonElement("""{"title":"x"}""").jsonObject
        ),
        ToolSearch.ToolCallEntry(
            "session_search",
            Json.Default.parseToJsonElement("""{"query":"y"}""").jsonObject
        )
    )
    case("localbatch", "two", ToolSearch.localBatchError(batchEntries).let { errField(it) })
    case(
        "localbatch", "bigargs",
        errField(
            ToolSearch.localBatchError(
                listOf(
                    ToolSearch.ToolCallEntry(
                        "todo_list",
                        buildJsonObject { put("title", "x".repeat(2000)) }
                    ),
                    batchEntries[1]
                )
            )
        )
    )
    for (name in listOf("execute_code", "nope_nonexistent", "create_issue", "todo_list")) {
        case("notdeferrable", name, errField(ToolSearch.notDeferrableError(name, registry)))
    }
    val validateCases = listOf(
        "todo-missing" to ("todo_list" to buildJsonObject {}),
        "todo-ok" to ("todo_list" to buildJsonObject { put("title", "x") }),
        "unknown" to ("nope" to buildJsonObject {}),
        "read-missing" to ("read_file" to buildJsonObject {}),
        "session-missing" to ("session_search" to buildJsonObject {}),
        "kanban-ok" to ("kanban_show" to buildJsonObject {})
    )
    for ((key, pair) in validateCases) {
        val (name, args) = pair
        val err = ToolSearch.validateDeferredCallArgs(name, args, registry)
        case("validate", key, if (err == null) "null" else canonStr(err))
    }
    val resolveCases = listOf(
        "ok" to callArgsJson("todo_list" to """{"title":"x"}"""),
        "batch" to callArgsJson(
            "todo_list" to """{"title":"x"}""",
            "session_search" to """{"query":"y"}"""
        ),
        "direct" to callArgsJson("execute_code" to """{"code":"x"}"""),
        "missing-req" to callArgsJson("todo_list" to """{}"""),
        "unknown" to callArgsJson("nope" to """{}"""),
        "legacy-ok" to buildJsonObject {
            put("name", "todo_list")
            put("arguments", Json.Default.parseToJsonElement("""{"title":"x"}""").jsonObject)
        }
    )
    for ((key, args) in resolveCases) {
        val (name, argsJson, err) = ToolSearch.resolveUnderlyingCall(args, registry, config)
        case(
            "resolve", key,
            if (err != null) "ERR|${errField(err)}" else "$name|${canonStr(argsJson!!)}"
        )
    }
    case(
        "scoped", "names",
        ToolSearch.scopedDeferrableNames(FAKE_DEFS, config.effectiveDeferTools, registry)
            .sorted().joinToString(",")
    )
    for ((name, defer, reg) in listOf(
        Triple("tool_search", config.effectiveDeferTools, registry),
        Triple("todo_list", config.effectiveDeferTools, registry),
        Triple("execute_code", config.effectiveDeferTools, registry),
        Triple("kanban_show", config.effectiveDeferTools, registry),
        Triple("mcp__github__create_issue", config.effectiveDeferTools, registry),
        Triple("read_file", config.effectiveDeferTools, registry),
        Triple("unregistered_xyz", config.effectiveDeferTools, registry),
        Triple("todo_list", null as Set<String>?, registry),
        Triple("mcp__github__create_issue", null as Set<String>?, registry),
        Triple("todo_list", config.effectiveDeferTools, null as ToolRegistry?)
    )) {
        case(
            "isdeferrable", "$name|${defer == null}|${reg == null}",
            ToolSearch.isDeferrableToolName(name, defer, reg).toString()
        )
    }
    case("isbridge", "tool_search", ToolSearch.isBridgeTool("tool_search").toString())
    case("isbridge", "todo_list", ToolSearch.isBridgeTool("todo_list").toString())
    case(
        "bounderror", "short",
        ToolSearch.boundErrorText("abc")
    )
    case(
        "bounderror", "long",
        ToolSearch.boundErrorText("z".repeat(3000)).takeLast(20)
    )
    case(
        "bounderror", "longlen",
        ToolSearch.boundErrorText("z".repeat(3000)).length.toString()
    )

    // ---- Kotlin-only: bridge tools registry dispatch se end-to-end ----
    val bridgeRegistry = ToolRegistry()
    for (def in FAKE_DEFS) {
        val fn = def.function
        bridgeRegistry.register(
            FakeHandler(fn.name, FAKE_TOOLSETS[fn.name] ?: emptySet(), "{}")
        )
    }
    val cfgProvider = { config }
    bridgeRegistry.register(ToolSearchTool(bridgeRegistry, cfgProvider))
    bridgeRegistry.register(ToolDescribeTool(bridgeRegistry, cfgProvider))
    bridgeRegistry.register(ToolCallTool(bridgeRegistry, cfgProvider))
    runBlocking {
        val out = bridgeRegistry.dispatch(
            "tool_search",
            """{"queries":["github create issue","todo list"]}"""
        )
        val parsed = Json.Default.parseToJsonElement(out).jsonObject
        val total = parsed["total_available"]?.jsonPrimitive?.content
        val firstMatches = parsed["results"]?.jsonArray?.get(0)
            ?.jsonObject?.get("matches")?.jsonArray?.joinToString(",") {
                it.jsonPrimitive.content
            }
        println("kt_dispatch_search|total=$total|first=$firstMatches")
        val desc = bridgeRegistry.dispatch(
            "tool_describe",
            """{"names":["todo_list"]}"""
        )
        println("kt_dispatch_describe|has_todo=${"todo_list" in desc}")
        val call = bridgeRegistry.dispatch(
            "tool_call",
            """{"calls":[{"name":"todo_list","arguments":{"title":"x"}}]}"""
        )
        println("kt_dispatch_call|echo=${"todo_list" in call}")
    }
}
