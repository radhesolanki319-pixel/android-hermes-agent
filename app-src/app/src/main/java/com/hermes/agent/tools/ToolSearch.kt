package com.hermes.agent.tools

import com.hermes.agent.providers.FunctionDefinitionDto
import com.hermes.agent.providers.ToolDefinitionDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Tool search — PARITY_LIST §6: "Tool search (bohot saare tools me se
 * BM25 se sahi tool khojna — `tools/tool_search*.py`)".
 *
 * Asal roop: `tools/tool_search.py` + `tools/tool_search_catalog.py` +
 * `tools/tool_search_validation.py`. Progressive tool disclosure: jo
 * tools har turn me nahi chahiye (event-triggered / plugin / MCP),
 * woh model ko seedha nahi dikhte — unki jagah teen bridge tools
 * (`tool_search` / `tool_describe` / `tool_call`) dikhte hain, aur
 * model khoj karke zaroorat padne par schema mangwata hai, phir
 * `tool_call` se chalata hai.
 *
 * Niyam (asal, yaha bhi):
 * - Core tools kabhi defer nahi hote — sirf `defer` list wale, MCP
 *   tools, aur seedhe surface (API_SERVER) se bahar wale tools.
 * - Catalog stateless hai — har assembly/call par live tool-defs se
 *   dobara banta hai (session-keyed catalog drift karke tools gira
 *   deta hai — asal invariant).
 * - Bridge calls `model_tools.handle_function_call` se guzarte hain —
 *   yaha `ToolRegistry.dispatch` (gate + middleware + approval usi
 *   ke saath chalte hain, seedhe tools ki tarah).
 * - `clarify` jaan-boojh kar defer list me NAHI hai (asal A/B:
 *   defer karne par structured-clarify istemal 18/18 se 7/18 gir gaya).
 *
 * Android badlav (saaf likhe):
 * - Stemmer: asal Snowball (Porter2) English stemmer ka Kotlin port
 *   (koi JVM library nahi) — `EnglishStemmer`. Oracle test asal
 *   `snowballstemmer` se milata hai.
 * - Connector/remote tools (Gmail/Linear...) Android me nahi hain —
 *   `connections_granted` hamesha false; remote search/describe wale
 *   raaste nahi hain (na `connectors__` naam, na batch).
 * - `hidden_declared_sources` (band MCP servers) — Android me koi
 *   hidden server nahi; listing me `unavailable` khaali rehta hai.
 * - Argument validation: required-field jaanch poori hai; poora
 *   jsonschema validator JVM par nahi hai, isliye schema wali
 *   gehri jaanch fail-OPEN hai (asal bhi validator na hone par
 *   fail-open karta hai — `validate_deferred_call_args`).
 * - Assembly default BAND hai (HermesAgent me `toolSearchConfig`
 *   null = purana vyavhaar). Asal default "auto" (on) hai — yaha
 *   jaan-boojh kar band rakha hai jab tak §4 config system se
 *   on/off na aaye (micro-compaction wali misaal — naya subsystem
 *   pehle band, toggle §4 ke saath). Engine + bridge poore bane
 *   hain; chalu karna ek config line hai.
 */
object ToolSearch {

    const val TOOL_SEARCH_NAME = "tool_search"
    const val TOOL_DESCRIBE_NAME = "tool_describe"
    const val TOOL_CALL_NAME = "tool_call"
    val BRIDGE_TOOL_NAMES: Set<String> = setOf(TOOL_SEARCH_NAME, TOOL_DESCRIBE_NAME, TOOL_CALL_NAME)

    /** Chars-per-token rule of thumb (asal: 4.0 — thoda kam aanka jata hai). */
    const val CHARS_PER_TOKEN = 4.0

    /** Ek bridge call me zyada se zyada queries (asal: gateway limit 7). */
    const val MAX_QUERIES_PER_CALL = 7

    /** Ek describe call me zyada se zyada naam. */
    const val MAX_DESCRIBE_NAMES_PER_CALL = 10

    /** Relevance floor — lambi query ke answerable terms ka hissa. */
    const val MIN_QUERY_TERM_COVERAGE = 0.5
    const val MIN_ANSWERABLE_TERMS_FOR_COVERAGE = 4

    /** BM25 constants (asal `_bm25_score` defaults). */
    const val BM25_K1 = 1.5
    const val BM25_B = 0.75

    /**
     * Asal DEFAULT_CONFIG ka `defer` — sirf wohi naam jo Android me
     * maujood hain (`computer_use` + desktop GUI tools yaha 🚫 hain,
     * isliye list me nahi). Ek explicit list isko poora badal deti
     * hai ([] = kuch bhi defer nahi).
     */
    val DEFAULT_DEFER_TOOLS: Set<String> = setOf(
        "session_search", "image_generate", "todo_list",
        "process_manage", "cronjob_manage"
    )

    // ------------------------------------------------------------------
    // Config — asal `ToolSearchConfig.from_raw` ka port
    // ------------------------------------------------------------------

    data class ToolSearchConfig(
        /** "auto" | "on" | "off" — "auto" aaj "on" ka alias hai. */
        val enabled: String = "auto",
        /** Listing budget — context ka % (0..100). */
        val thresholdPct: Double = 5.0,
        /** Model `limit` na de toh har query par hits. */
        val searchDefaultLimit: Int = 5,
        /** Model `limit` se maang sake — hard cap. */
        val maxSearchLimit: Int = 25,
        /** "auto"/"on" = manifest embed karo; "off" = bare bridge. */
        val listing: String = "auto",
        /** Listing budget cap (tokens). */
        val listingMaxTokens: Int = 4000,
        /** null = curated default; explicit list poora badal deti hai. */
        val deferTools: Set<String>? = null
    ) {
        val effectiveDeferTools: Set<String>
            get() = deferTools ?: DEFAULT_DEFER_TOOLS

        companion object {
            /** Naya subsystem default BAND (upar dekho — §4 se on hoga). */
            val DEFAULT_OFF = ToolSearchConfig(enabled = "off")

            fun fromRaw(raw: Map<String, Any?>?): ToolSearchConfig {
                val map = raw ?: mapOf("enabled" to "auto")
                val maxSearchLimit = clampedInt(map["max_search_limit"], 25, 1, 50)
                val deferRaw = map["defer"]
                val defer: Set<String>? = when (deferRaw) {
                    null -> null
                    is List<*> -> deferRaw.mapNotNull { it?.toString()?.trim() }
                        .filter { it.isNotEmpty() }.toSet()
                    // Scalar defer = user ne shrink karna chaha, kuch
                    // mila nahi — asal warning + curated default.
                    else -> null
                }
                return ToolSearchConfig(
                    enabled = triState(map["enabled"] ?: "auto"),
                    thresholdPct = max(0.0, min(100.0, safeFloat(map["threshold_pct"], 5.0))),
                    searchDefaultLimit = clampedInt(
                        map["search_default_limit"], 5, 1, maxSearchLimit
                    ),
                    maxSearchLimit = maxSearchLimit,
                    listing = triState(map["listing"] ?: "auto"),
                    listingMaxTokens = clampedInt(map["listing_max_tokens"], 4000, 200, 60000),
                    deferTools = defer
                )
            }

            private val TRI_STATE_ALIASES = mapOf(
                "true" to "on", "1" to "on", "yes" to "on",
                "false" to "off", "0" to "off", "no" to "off"
            )

            fun triState(value: Any?): String {
                val text = value.toString().trim().lowercase()
                return TRI_STATE_ALIASES[text]
                    ?: if (text in setOf("auto", "on", "off")) text else "auto"
            }

            fun clampedInt(value: Any?, fallback: Int, lo: Int, hi: Int): Int {
                val parsed = when (value) {
                    is Number -> value.toInt()
                    is String -> value.trim().toIntOrNull() ?: fallback
                    else -> fallback
                }
                return max(lo, min(hi, parsed))
            }

            fun safeFloat(value: Any?, fallback: Double): Double {
                return when (value) {
                    is Number -> value.toDouble()
                    is String -> value.trim().toDoubleOrNull() ?: fallback
                    else -> fallback
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Catalog — asal `tool_search_catalog.py` ka port
    // ------------------------------------------------------------------

    data class CatalogEntry(
        val name: String,
        val description: String,
        val schema: ToolDefinitionDto,
        /** "mcp" | "plugin" | "other". */
        val source: String,
        /** Toolset naam (jaise "mcp-github" ya "kanban"). */
        val sourceName: String,
        /** Pehle se tokenized (BM25 ke liye). */
        val tokens: List<String> = emptyList()
    )

    private val TOKEN_RE = Regex("[A-Za-z0-9]+")

    /** Lowercase alphanumeric tokens, Snowball-stemmed (asal `_tokenize`). */
    fun tokenize(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        return TOKEN_RE.findAll(text).map { EnglishStemmer.stem(it.value.lowercase()) }.toList()
    }

    private fun fn(def: ToolDefinitionDto): FunctionDefinitionDto = def.function

    /** Registry se toolset (na mile ya gadbad ho toh null — kabhi fail nahi). */
    fun registryToolset(name: String, registry: ToolRegistry?): String? {
        return try {
            registry?.find(name)?.toolsets?.firstOrNull()
        } catch (e: Exception) {
            null
        }
    }

    private fun classifySource(name: String, registry: ToolRegistry?): Pair<String, String> {
        val toolset = registryToolset(name, registry) ?: return Pair("other", "")
        return Pair(if (toolset.startsWith("mcp-")) "mcp" else "plugin", toolset)
    }

    /**
     * Search-text blob: naam ke shabd + source label + description +
     * top-level parameter naam (schema bodies noise hain — recall
     * gain nahi). `mcp__` prefix hataya jata hai (har MCP document
     * me hai, IDF ~0).
     */
    fun entrySearchText(def: ToolDefinitionDto, sourceLabel: String = ""): String {
        val f = fn(def)
        val name = f.name.removePrefix("mcp__")
        val nameWords = name.replace(Regex("[_.:-]"), " ")
        val extra =
            if (sourceLabel.isNotEmpty() && sourceLabel !in nameWords.split(" ")) sourceLabel else ""
        val paramNames = f.parameters?.get("properties")?.jsonObject?.keys?.joinToString(" ") ?: ""
        return "$nameWords $extra ${f.description ?: ""} $paramNames"
    }

    /** Deferrable subset se deferred-tool catalog banao. */
    fun buildCatalog(toolDefs: List<ToolDefinitionDto>, registry: ToolRegistry?): List<CatalogEntry> {
        val catalog = ArrayList<CatalogEntry>()
        for (td in toolDefs) {
            val name = fn(td).name
            if (name.isEmpty()) continue
            val (source, sourceName) = classifySource(name, registry)
            val sourceLabel = if (sourceName.isNotEmpty()) listingGroupLabel(sourceName) else ""
            catalog.add(
                CatalogEntry(
                    name = name,
                    description = fn(td).description ?: "",
                    schema = td,
                    source = source,
                    sourceName = sourceName,
                    tokens = tokenize(entrySearchText(td, sourceLabel))
                )
            )
        }
        return catalog
    }

    // ---- BM25 (asal `_bm25_score` / `_corpus_stats` / `_gate_token`) ----

    data class CorpusStats(
        val docLengths: List<Int>,
        val avgDl: Double,
        val docFreq: Map<String, Int>,
        val nDocs: Int
    )

    fun corpusStats(catalog: List<CatalogEntry>): CorpusStats {
        val docLengths = catalog.map { it.tokens.size }
        val avgDl = docLengths.sum().toDouble() / max(docLengths.size, 1)
        val docFreq = HashMap<String, Int>()
        for (entry in catalog) {
            for (tok in entry.tokens.toSet()) {
                docFreq[tok] = (docFreq[tok] ?: 0) + 1
            }
        }
        return CorpusStats(docLengths, avgDl, docFreq, catalog.size)
    }

    private fun idf(token: String, docFreq: Map<String, Int>, nDocs: Int): Double {
        val df = docFreq[token] ?: 0
        return ln(1.0 + (nDocs - df + 0.5) / (df + 0.5))
    }

    fun bm25Score(
        queryTokens: List<String>,
        docTokens: List<String>,
        avgDl: Double,
        docFreq: Map<String, Int>,
        nDocs: Int,
        k1: Double = BM25_K1,
        b: Double = BM25_B
    ): Double {
        var score = 0.0
        val dl = docTokens.size
        val docTf = HashMap<String, Int>()
        for (tok in docTokens) docTf[tok] = (docTf[tok] ?: 0) + 1
        for (q in queryTokens) {
            val df = docFreq[q] ?: 0
            val tf = docTf[q] ?: 0
            if (df > 0 && tf > 0) {
                score += idf(q, docFreq, nDocs) * tf * (k1 + 1) /
                    (tf + k1 * (1 - b + b * dl / max(avgDl, 1.0)))
            }
        }
        return score
    }

    /** Query ka sabse rare token — wahi shabd jo iraada batata hai. */
    fun gateToken(queryTokens: List<String>, docFreq: Map<String, Int>, nDocs: Int): String {
        return queryTokens.maxByOrNull { idf(it, docFreq, nDocs) } ?: ""
    }

    fun requiredTermCoverage(answerableTermCount: Int): Int {
        if (answerableTermCount < MIN_ANSWERABLE_TERMS_FOR_COVERAGE) return 1
        return ceil(answerableTermCount * MIN_QUERY_TERM_COVERAGE).toInt()
    }

    /**
     * Top-`limit` entries, BM25 se (exact name match sabse pehle).
     * Admission rarest-token gate + term coverage se hoti hai, `score
     * > 0` se nahi (ek-token matches har slot bhar dete hain).
     */
    fun searchCatalog(
        catalog: List<CatalogEntry>,
        query: String,
        limit: Int = 5,
        stats: CorpusStats? = null
    ): List<CatalogEntry> {
        val queryTokens = if (catalog.isNotEmpty() && limit > 0) tokenize(query) else emptyList()
        if (queryTokens.isEmpty()) return emptyList()
        val corpus = stats ?: corpusStats(catalog)
        val docFreq = corpus.docFreq
        val gate = gateToken(queryTokens, docFreq, corpus.nDocs)
        val answerable = queryTokens.filter { (docFreq[it] ?: 0) > 0 }.toSet()
        val requiredTerms = requiredTermCoverage(answerable.size)
        val exactName = query.trim().lowercase()
        val scored = ArrayList<Pair<Double, CatalogEntry>>()
        for (entry in catalog) {
            val admitted = if (entry.name.lowercase() == exactName) {
                true
            } else {
                val tokens = entry.tokens.toSet()
                gate in tokens &&
                    answerable.count { it in tokens } >= requiredTerms
            }
            if (!admitted) continue
            val score = if (entry.name.lowercase() == exactName) {
                Double.POSITIVE_INFINITY
            } else {
                bm25Score(queryTokens, entry.tokens, corpus.avgDl, docFreq, corpus.nDocs)
            }
            scored.add(Pair(score, entry))
        }
        scored.sortByDescending { it.first }
        return scored.take(limit).map { it.second }
    }

    // ---- Catalog listing (asal `build_catalog_listing_with_form`) ----

    private val SENTENCE_END_RE =
        Regex("""(?<!\be\.g)(?<!\bi\.e)(?<!\betc)[.!?](?=\s|$)""")

    /** Description ki pehli jumla, 60 akshar par shabd-seema par kata. */
    fun shortDesc(description: String, maxChars: Int = 60): String {
        var text = description.split(Regex("\\s+")).joinToString(" ")
        val m = SENTENCE_END_RE.find(text)
        if (m != null) text = text.substring(0, m.range.last + 1)
        if (text.length <= maxChars) return text
        var clipped = text.substring(0, maxChars)
        if (" " in clipped) clipped = clipped.substringBeforeLast(" ")
        return clipped.trimEnd(',', ';', ':', ' ') + "…"
    }

    /** Group heading — `mcp-github` -> `github`. */
    fun listingGroupLabel(sourceName: String): String {
        val label = sourceName.ifEmpty { "other" }
        return label.removePrefix("mcp-")
    }

    /**
     * Deferred-catalog manifest: `- name: short desc` lines, source
     * ke hisaab se grouped. `(text, form)` — form "full" | "names" |
     * "mixed" | "groups" | "none". Byte-stable order (sorted groups
     * aur tools) taaki request prefix cacheable rahe. Degradation PER
     * SERVER, sabse bada pehle.
     */
    fun buildCatalogListingWithForm(
        deferrable: List<ToolDefinitionDto>,
        registry: ToolRegistry?,
        maxTokens: Int = 4000,
        unavailable: List<Map<String, Any?>> = emptyList()
    ): Pair<String?, String> {
        val groups = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        for (td in deferrable) {
            val name = fn(td).name
            if (name.isNotEmpty()) {
                val (_, sourceName) = classifySource(name, registry)
                val label = listingGroupLabel(sourceName)
                groups.getOrPut(label) { ArrayList() }
                    .add(Pair(name, shortDesc(fn(td).description ?: "")))
            }
        }
        if (groups.isEmpty() && unavailable.isEmpty()) return Pair(null, "none")

        fun renderGroup(label: String, mode: String): String {
            val tools = groups[label]!!.sortedBy { it.first }
            if (mode == "summary") {
                return "$label (${tools.size} tools — names not listed; " +
                    "discover via `$TOOL_SEARCH_NAME`)"
            }
            val lines = ArrayList<String>()
            lines.add("$label tools (${tools.size}):")
            if (mode == "full") {
                for ((name, desc) in tools) {
                    lines.add(if (desc.isNotEmpty()) "- $name: $desc" else "- $name")
                }
            } else {
                lines.add(tools.joinToString(", ") { it.first })
            }
            return lines.joinToString("\n")
        }

        val header = "Deferred tool catalog (call schemas via " +
            "`$TOOL_DESCRIBE_NAME`, invoke via `$TOOL_CALL_NAME`):"

        fun assembleIfFits(modes: Map<String, String>): String? {
            val blocks = ArrayList<String>()
            val allLabels = (groups.keys + unavailable.map { it["name"].toString() }).sorted()
            for (label in allLabels) {
                if (label in groups) {
                    blocks.add(renderGroup(label, modes[label] ?: "full"))
                } else {
                    val row = unavailable.first { it["name"].toString() == label }
                    val count = row["tool_count"]
                    blocks.add(
                        if (count != null) {
                            "$label ($count tools unavailable: ${row["unavailable"]})"
                        } else {
                            "$label (tools unavailable: ${row["unavailable"]})"
                        }
                    )
                }
            }
            val text = (listOf(header) + blocks).joinToString("\n")
            return if (ceil(text.length / CHARS_PER_TOKEN).toInt() <= maxTokens) text else null
        }

        for (mode in listOf("full", "names")) {
            val modes = groups.keys.associateWith { mode }
            val text = assembleIfFits(modes)
            if (text != null) return Pair(text, mode)
        }
        val modes = HashMap<String, String>()
        for (lbl in groups.keys.sortedWith(
            compareByDescending<String> { renderGroup(it, "names").length }.thenBy { it }
        )) {
            modes[lbl] = "summary"
            val text = assembleIfFits(modes)
            if (text != null) {
                return Pair(
                    text,
                    if (modes.values.all { it == "summary" }) "groups" else "mixed"
                )
            }
        }
        return Pair(null, "none")
    }

    // ------------------------------------------------------------------
    // Classify + assemble — asal `tool_search.py` ka port
    // ------------------------------------------------------------------

    fun isBridgeTool(name: String): Boolean = name in BRIDGE_TOOL_NAMES

    /**
     * Kya yeh tool defer ho sakta hai: bridge kabhi nahi; defer list
     * me ho toh haan; core (API_SERVER working set) kabhi nahi; MCP
     * toolset ya seedhe surface se bahar wala toolset — haan.
     * (Asal: core tools + session-gated GUI surfaces defer nahi
     * hote — Android me seedha surface = API_SERVER toolsets hai.)
     */
    fun isDeferrableToolName(
        name: String,
        deferTools: Set<String>? = null,
        registry: ToolRegistry? = null
    ): Boolean {
        if (name in BRIDGE_TOOL_NAMES) return false
        if (deferTools != null && name in deferTools) return true
        val toolset = registryToolset(name, registry) ?: return false
        return toolset.startsWith("mcp-") || toolset !in Toolsets.API_SERVER
    }

    /** Tool-defs ko (visible, deferrable) me baanto. */
    fun classifyTools(
        toolDefs: List<ToolDefinitionDto>,
        deferTools: Set<String>? = null,
        registry: ToolRegistry? = null
    ): Pair<List<ToolDefinitionDto>, List<ToolDefinitionDto>> {
        val visible = ArrayList<ToolDefinitionDto>()
        val deferrable = ArrayList<ToolDefinitionDto>()
        for (td in toolDefs) {
            val name = fn(td).name
            if (name in BRIDGE_TOOL_NAMES) continue
            if (isDeferrableToolName(name, deferTools, registry)) deferrable.add(td)
            else visible.add(td)
        }
        return Pair(visible, deferrable)
    }

    /** Schemas ki token cost — chars/4 rule (asal `estimate_tokens_from_schemas`). */
    fun estimateTokensFromSchemas(toolDefs: List<ToolDefinitionDto>): Int {
        // explicitNulls=false — `cache_control: null` encode na ho (asal
        // dict me woh key hoti hi nahi; na ho toh har def 20 chars
        // zyada gina jata hai).
        val json = Json { encodeDefaults = true; explicitNulls = false }
        var chars = 0
        for (td in toolDefs) {
            chars += try {
                json.encodeToString(ToolDefinitionDto.serializer(), td).length
            } catch (e: Exception) {
                td.toString().length
            }
        }
        return ceil(chars / CHARS_PER_TOKEN).toInt()
    }

    /** "off" kabhi activate nahi; "on"/"auto" — koi deferrable tool ho toh haan. */
    fun shouldActivate(
        config: ToolSearchConfig,
        deferrableTokens: Int,
        contextLength: Int? = null,
        connectionsGranted: Boolean = false
    ): Boolean {
        if (config.enabled == "off") return false
        if (deferrableTokens > 0) return true
        return connectionsGranted
    }

    /** `min(listing_max_tokens, threshold_pct% of context)`; context na ho toh 10K leg. */
    fun listingTokenBudget(config: ToolSearchConfig, contextLength: Int?): Int {
        val pctLeg = if (contextLength != null && contextLength > 0) {
            (contextLength * (config.thresholdPct / 100.0)).toInt()
        } else {
            10_000
        }
        return max(0, min(config.listingMaxTokens, pctLeg))
    }

    private fun bridgeSchema(
        name: String,
        description: String,
        properties: JsonObject,
        required: List<String>
    ): ToolDefinitionDto {
        val params = buildJsonObject {
            put("type", "object")
            put("properties", properties)
            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        }
        return ToolDefinitionDto(
            function = FunctionDefinitionDto(
                name = name,
                description = description,
                parameters = params
            )
        )
    }

    private fun searchDescription(
        deferredCount: Int,
        listing: String?,
        listingForm: String,
        connectionsGranted: Boolean = false
    ): String {
        val connectionsHint = " Names starting with `connectors__` are tools of remote " +
            "connector accounts (Gmail, Linear, Notion, ...); `manage_connections` checks " +
            "whether an account is connected and gets the authorization link when it is not."
        var desc = (
            if (deferredCount > 0) "Search $deferredCount additional tools that are loaded on demand. "
            else "Search remote connector tools (email, calendars, issue trackers, and more). "
            ) + "Takes a list of queries searched in parallel against the same " +
            "catalog; send one query per distinct capability you need. Queries are " +
            "keyword searches, not questions: the app or service name plus an action " +
            "and object, no filler words (`gmail send email`, `nvidia driver status`, " +
            "not `what's my GPU driver version?`); a word no tool contains makes the " +
            "query return nothing. Returns " +
            "matching tool names grouped per query plus a shared map with each " +
            "tool's description. Follow with " +
            "`$TOOL_DESCRIBE_NAME` to load full parameter schemas, " +
            "then `$TOOL_CALL_NAME` to invoke. Tools listed at the top of this " +
            "system prompt are already available and do not need to be searched." +
            if (connectionsGranted) connectionsHint else ""
        if (listing == null) return desc
        if (listingForm == "groups") {
            return desc + "\n\nThe servers below are connected and their tools ARE available " +
                "through this bridge. For any request in these domains, search " +
                "here FIRST — do not claim the capability is unavailable and do " +
                "not substitute a generic tool (terminal/browser) without " +
                "searching.\n\n" + listing
        }
        desc += "\n\nEvery deferred capability is listed below. If a tool name " +
            "appears here, do NOT claim it is unavailable — load it with " +
            "`$TOOL_DESCRIBE_NAME` (skip `$TOOL_SEARCH_NAME` when you " +
            "already see the exact name)."
        if (listingForm == "mixed") {
            desc += " For servers marked 'names not listed', the tools exist " +
                "too — find them with `$TOOL_SEARCH_NAME` before " +
                "concluding anything is missing."
        }
        return desc + "\n\n" + listing
    }

    /** Deferrable tools ki jagah lagne wale teen bridge schemas. */
    fun bridgeToolSchemas(
        deferredCount: Int,
        listing: String? = null,
        listingForm: String = "",
        connectionsGranted: Boolean = false
    ): List<ToolDefinitionDto> {
        val searchProps = buildJsonObject {
            putJsonObject("queries") {
                put("type", "array")
                putJsonObject("items") { put("type", "string") }
                put(
                    "description",
                    "Keyword queries, one per capability: app or service name + action + object " +
                        "(e.g. ['github create issue', 'slack send message', 'gmail fetch emails']). " +
                        "Not questions or sentences: every word must appear in tool text, or the " +
                        "query returns nothing. Searched in parallel; results come back grouped per " +
                        "query. A single string is accepted and treated as one query."
                )
            }
            putJsonObject("limit") {
                put("type", "integer")
                put(
                    "description",
                    "Maximum number of matches per query. Defaults to 5 and is clamped to the " +
                        "configured maximum (25 by default)."
                )
            }
        }
        val describeProps = buildJsonObject {
            putJsonObject("names") {
                put("type", "array")
                putJsonObject("items") { put("type", "string") }
                put(
                    "description",
                    "Exact tool names (as returned by tool_search). A single string is accepted " +
                        "and treated as one name."
                )
            }
        }
        val callProps = buildJsonObject {
            putJsonObject("calls") {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("name") {
                            put("type", "string")
                            put("description", "Exact tool name to invoke.")
                        }
                        putJsonObject("arguments") {
                            put("type", "object")
                            put("description", "Arguments matching the tool schema.")
                        }
                    }
                    putJsonArray("required") {
                        add(JsonPrimitive("name"))
                        add(JsonPrimitive("arguments"))
                    }
                }
                put("description", "One or more independent deferred tool invocations.")
            }
        }
        return listOf(
            bridgeSchema(
                TOOL_SEARCH_NAME,
                searchDescription(deferredCount, listing, listingForm, connectionsGranted),
                searchProps,
                listOf("queries")
            ),
            bridgeSchema(
                TOOL_DESCRIBE_NAME,
                "Load the full JSON schemas for tools returned by `$TOOL_SEARCH_NAME`. " +
                    "Required before `$TOOL_CALL_NAME` if a tool's parameters are unknown. " +
                    "Batch every schema you need into one call.",
                describeProps,
                listOf("names")
            ),
            bridgeSchema(
                TOOL_CALL_NAME,
                "Invoke deferred tools. Takes `calls`, an array of {name, arguments} " +
                    "— one entry per invocation; a single call is an array of one. " +
                    "Independent calls may be batched together. Local entries are split " +
                    "into individual tool calls by the agent and follow each tool's " +
                    "concurrency policy. Results are returned in input order. " +
                    "Argument shapes match each tool's schema (see `$TOOL_DESCRIBE_NAME`). " +
                    "Policy, hooks, and approvals run as for directly-listed tools.",
                callProps,
                listOf("calls")
            )
        )
    }

    data class AssemblyResult(
        val toolDefs: List<ToolDefinitionDto>,
        val activated: Boolean,
        val deferredCount: Int = 0,
        val deferredTokens: Int = 0,
        val thresholdTokens: Int = 0,
        /** 0 = passthrough; 1 = bridge + listing; 2 = bare bridge. */
        val tier: Int = 0,
        /** "full" | "names" | "mixed" | "groups" | "none". */
        val listingForm: String = "none"
    )

    /**
     * Model ko dikhne wale tool-defs: inactive ho toh passthrough,
     * warna deferrable tools ki jagah teen bridge tools. Idempotent —
     * pehle se maujood bridge tools pehle hataye jate hain.
     */
    fun assembleToolDefs(
        toolDefs: List<ToolDefinitionDto>,
        registry: ToolRegistry?,
        config: ToolSearchConfig,
        contextLength: Int? = null
    ): AssemblyResult {
        val incoming = toolDefs.filter { fn(it).name !in BRIDGE_TOOL_NAMES }
        val (visible, deferrable) = classifyTools(incoming, config.effectiveDeferTools, registry)
        val connectionsGranted = false // Android me koi connector nahi.
        if (deferrable.isEmpty()) {
            if (shouldActivate(config, 0, contextLength, connectionsGranted)) {
                return AssemblyResult(
                    toolDefs = incoming + bridgeToolSchemas(0, connectionsGranted = connectionsGranted),
                    activated = true,
                    tier = 2
                )
            }
            return AssemblyResult(toolDefs = incoming, activated = false)
        }
        val deferrableTokens = estimateTokensFromSchemas(deferrable)
        if (!shouldActivate(config, deferrableTokens, contextLength)) {
            return AssemblyResult(
                toolDefs = incoming,
                activated = false,
                deferredCount = deferrable.size,
                deferredTokens = deferrableTokens,
                thresholdTokens = ((contextLength ?: 0) * (config.thresholdPct / 100.0)).toInt(),
                tier = 0
            )
        }
        var listing: String? = null
        var listingForm = "none"
        val listingBudget = listingTokenBudget(config, contextLength)
        if (config.listing != "off") {
            val (text, form) = buildCatalogListingWithForm(
                deferrable, registry, maxTokens = listingBudget
            )
            listing = text
            listingForm = form
        }
        val bridge = bridgeToolSchemas(deferrable.size, listing = listing, listingForm = listingForm)
        val tier = if (listingForm in setOf("full", "names", "mixed")) 1 else 2
        return AssemblyResult(
            toolDefs = visible + bridge,
            activated = true,
            deferredCount = deferrable.size,
            deferredTokens = deferrableTokens,
            thresholdTokens = listingBudget,
            tier = tier,
            listingForm = listingForm
        )
    }

    // ------------------------------------------------------------------
    // Dispatch — bridge tools ke handlers
    // ------------------------------------------------------------------

    /** Description cap (asal `_clip_description` — 500 + "…"). */
    fun clipDescription(text: String, cap: Int = 500): String {
        return if (text.length <= cap) text else text.substring(0, cap) + "…"
    }

    private fun sharedToolRecord(entry: CatalogEntry): JsonObject {
        val required = try {
            entry.schema.function.parameters?.get("required")?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                // Asal: naam 64 chars par KAATTA hai (hatata nahi), pehle 32.
                ?.map { it.take(64) }?.take(32) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        return buildJsonObject {
            put("source", entry.source)
            put("source_name", entry.sourceName)
            put("description", clipDescription(entry.description))
            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        }
    }

    private fun availableSourceSummary(catalog: List<CatalogEntry>): List<JsonObject> {
        val counts = HashMap<String, Int>()
        for (entry in catalog) {
            val label = listingGroupLabel(entry.sourceName)
            counts[label] = (counts[label] ?: 0) + 1
        }
        return counts.keys.sorted().map { name ->
            buildJsonObject {
                put("name", name)
                put("tool_count", counts[name] ?: 0)
            }
        }
    }

    /**
     * List-of-strings bridge argument padho — bare string ek-item
     * list hai; non-list / khaali / zyada par galti wali JSON.
     */
    private fun stringListArg(
        args: JsonObject,
        key: String,
        dedupe: Boolean,
        maxItems: Int,
        retryHint: String
    ): Pair<List<String>?, String?> {
        val raw = args[key] ?: return Pair(
            null,
            ToolJson.error("$key is required and must be an array of strings")
        )
        val list: List<String> = when {
            raw is JsonPrimitive && raw.contentOrNull != null ->
                listOf(raw.contentOrNull!!)

            raw is JsonArray -> raw.mapNotNull { it.jsonPrimitive.contentOrNull }
            else -> return Pair(
                null,
                ToolJson.error("$key is required and must be an array of strings")
            )
        }
        val out = ArrayList<String>()
        for (item in list) {
            val text = item.trim()
            if (text.isNotEmpty() && (!dedupe || text !in out)) out.add(text)
        }
        if (out.isEmpty()) {
            return Pair(
                null,
                ToolJson.error("$key is required and must contain at least one non-empty string")
            )
        }
        if (out.size > maxItems) {
            return Pair(
                null,
                ToolJson.error("too many $key: ${out.size} > max $maxItems. $retryHint")
            )
        }
        return Pair(out, null)
    }

    /** Is session scope ke deferrable defs (bridge dispatch ka universe). */
    fun deferrableDefs(
        registry: ToolRegistry,
        config: ToolSearchConfig
    ): List<ToolDefinitionDto> {
        val all = registry.definitions(Toolsets.API_SERVER)
        return classifyTools(all, config.effectiveDeferTools, registry).second
    }

    /** `tool_search` chalao — har query par BM25 hits + shared tools map. */
    fun dispatchToolSearch(
        args: JsonObject,
        registry: ToolRegistry,
        config: ToolSearchConfig
    ): String {
        val (queries, err) = stringListArg(
            args, "queries", dedupe = false, maxItems = MAX_QUERIES_PER_CALL,
            retryHint = "Retry with fewer, more targeted queries."
        )
        if (err != null) return err
        val rawLimit = try {
            args["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        } catch (e: Exception) {
            null
        }
        val limit = rawLimit ?: config.searchDefaultLimit
        val clampedLimit = max(1, min(limit, config.maxSearchLimit))
        val catalog = buildCatalog(deferrableDefs(registry, config), registry)
        val results = ArrayList<JsonObject>()
        val toolsMap = LinkedHashMap<String, JsonObject>()
        val availableSources = availableSourceSummary(catalog)
        for (query in queries!!) {
            val hits = searchCatalog(catalog, query, limit = clampedLimit)
            for (h in hits) toolsMap.getOrPut(h.name) { sharedToolRecord(h) }
            val matches = hits.map { it.name }
            val group = buildJsonObject {
                put("query", query)
                putJsonArray("matches") { matches.forEach { add(JsonPrimitive(it)) } }
                if (matches.isEmpty() && availableSources.isNotEmpty()) {
                    putJsonArray("available_sources") {
                        availableSources.forEach { add(it) }
                    }
                    put(
                        "hint",
                        "This query returned no lexical matches, but the sources above " +
                            "are connected and their tools remain available. Retry " +
                            "tool_search with the service name plus a concrete action or " +
                            "object before concluding the capability is unavailable."
                    )
                }
            }
            results.add(group)
        }
        val payload = buildJsonObject {
            putJsonArray("queries") { queries.forEach { add(JsonPrimitive(it)) } }
            put("total_available", catalog.size)
            putJsonArray("results") { results.forEach { add(it) } }
            putJsonObject("tools") {
                for ((name, record) in toolsMap) put(name, record)
            }
        }
        return Json.Default.encodeToString(JsonObject.serializer(), payload)
    }

    /** `tool_describe` chalao — naam se poora schema. */
    fun dispatchToolDescribe(
        args: JsonObject,
        registry: ToolRegistry,
        config: ToolSearchConfig
    ): String {
        val (names, err) = stringListArg(
            args, "names", dedupe = true, maxItems = MAX_DESCRIBE_NAMES_PER_CALL,
            retryHint = "Retry with fewer names per call."
        )
        if (err != null) return err
        val deferrable = deferrableDefs(registry, config)
        val byName = HashMap<String, ToolDefinitionDto>()
        for (td in deferrable) byName[fn(td).name] = td
        val tools = LinkedHashMap<String, JsonObject>()
        val notFound = ArrayList<String>()
        val errors = LinkedHashMap<String, String>()
        for (name in names!!) {
            val def = byName[name]
            if (def != null) {
                tools[name] = buildJsonObject {
                    put("description", fn(def).description ?: "")
                    put(
                        "parameters",
                        fn(def).parameters ?: buildJsonObject { }
                    )
                }
            } else if (registry.find(name) != null &&
                !isDeferrableToolName(name, config.effectiveDeferTools, registry)
            ) {
                // Asal: errors map me saada sandesh hota hai, error
                // envelope nahi (dispatch_tool_describe).
                errors[name] = notDeferrableMessage(name, registry)
            } else {
                notFound.add(name)
            }
        }
        val result = buildJsonObject {
            putJsonObject("tools") {
                for ((name, schema) in tools) put(name, schema)
            }
            if (notFound.isNotEmpty()) {
                putJsonArray("not_found") { notFound.forEach { add(JsonPrimitive(it)) } }
                put(
                    "hint",
                    "Names in not_found are not currently available. Re-run tool_search to refresh."
                )
            }
            if (errors.isNotEmpty()) {
                putJsonObject("errors") {
                    for ((name, msg) in errors) put(name, msg)
                }
            }
        }
        return Json.Default.encodeToString(JsonObject.serializer(), result)
    }

    data class ToolCallEntry(val name: String, val arguments: JsonObject)

    /**
     * `tool_call` args ko `calls[]` list me badlo — advertised batch
     * shape ya legacy single shape; `arguments` string ho toh JSON
     * parse karo; bridge naam mana hai.
     */
    fun normalizeToolCallEntries(args: JsonObject): Pair<List<ToolCallEntry>, String?> {
        val rawCalls = args["calls"]
        val callList: List<JsonObject> = when {
            rawCalls == null -> {
                val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty()) {
                    return Pair(
                        emptyList(),
                        ToolJson.error("tool_call requires 'calls' (an array of {name, arguments})")
                    )
                }
                listOf(
                    buildJsonObject {
                        put("name", name)
                        args["arguments"]?.let { put("arguments", it) }
                    }
                )
            }
            rawCalls is JsonPrimitive && rawCalls.contentOrNull != null -> {
                try {
                    val parsed = Json.Default.parseToJsonElement(rawCalls.content).jsonArray
                    parsed.map { it.jsonObject }
                } catch (e: Exception) {
                    return Pair(
                        emptyList(),
                        ToolJson.error("tool_call 'calls' is not valid JSON: ${e.message}")
                    )
                }
            }
            rawCalls is JsonObject -> listOf(rawCalls)
            rawCalls is JsonArray -> rawCalls.mapNotNull {
                try {
                    it.jsonObject
                } catch (e: Exception) {
                    null
                }
            }
            else -> return Pair(
                emptyList(),
                ToolJson.error("tool_call 'calls' must be a non-empty array of {name, arguments}")
            )
        }
        if (callList.isEmpty()) {
            return Pair(
                emptyList(),
                ToolJson.error("tool_call 'calls' must be a non-empty array of {name, arguments}")
            )
        }
        val entries = ArrayList<ToolCallEntry>()
        for ((position, raw) in callList.withIndex()) {
            if (raw !is JsonObject) {
                return Pair(
                    emptyList(),
                    ToolJson.error("tool_call calls[$position] must be an object with 'name' and 'arguments'")
                )
            }
            val name = raw["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) {
                return Pair(
                    emptyList(),
                    ToolJson.error("tool_call calls[$position] requires a 'name'")
                )
            }
            if (name in BRIDGE_TOOL_NAMES) {
                return Pair(
                    emptyList(),
                    ToolJson.error("tool_call cannot invoke '$name' (it is itself a bridge tool)")
                )
            }
            val rawArgs = raw["arguments"]
            val parsedArgs: JsonObject = when {
                rawArgs == null -> buildJsonObject { }
                rawArgs is JsonPrimitive && (rawArgs.contentOrNull.isNullOrBlank()) ->
                    buildJsonObject { }
                rawArgs is JsonPrimitive && rawArgs.isString -> {
                    val parsed = try {
                        Json.Default.parseToJsonElement(rawArgs.content)
                    } catch (e: Exception) {
                        return Pair(
                            emptyList(),
                            ToolJson.error(
                                "tool_call calls[$position].arguments is not valid JSON: ${e.message}"
                            )
                        )
                    }
                    if (parsed !is JsonObject) {
                        return Pair(
                            emptyList(),
                            ToolJson.error("tool_call calls[$position].arguments must be an object")
                        )
                    }
                    parsed
                }
                rawArgs is JsonObject -> rawArgs
                else -> return Pair(
                    emptyList(),
                    ToolJson.error("tool_call calls[$position].arguments must be an object")
                )
            }
            entries.add(ToolCallEntry(name, parsedArgs))
        }
        return Pair(entries, null)
    }

    /** Multi-entry local batch ki mana — caller ki pehli entry echo ke saath. */
    fun localBatchError(entries: List<ToolCallEntry>): String {
        val first = entries[0]
        var args = Json.Default.encodeToString(JsonObject.serializer(), first.arguments)
        if (args.length > 1500) args = "{...}"
        val retry = "{\"calls\":[{\"name\":${JsonPrimitive(first.name)},\"arguments\":$args}]}"
        val remaining = if (entries.size > 1) {
            " then issue the remaining ${entries.size - 1} call(s) as separate tool_call invocations"
        } else ""
        return ToolJson.error(
            "tool_call takes exactly one entry for local tools; you sent ${entries.size}. " +
                "Retry with only: $retry$remaining. Only connectors__ names may be batched together."
        )
    }

    /**
     * `tool_call` me non-deferred naam ki galti — seedha-listed tool
     * ho toh seedha bulao; anjaana naam ho toh sahi naam dhoondhne ko kaho.
     * Saada sandesh ([notDeferrableMessage]) aur error-envelope wala
     * roop ([notDeferrableError]) alag hain: `tool_describe` ke
     * `errors` map me asal saada sandesh hi hota hai (envelope nahi),
     * jabki resolve/dispatch wale raaste envelope lautate hain.
     */
    fun notDeferrableMessage(name: String, registry: ToolRegistry?): String {
        val registered = registry?.find(name) != null
        if (registered) {
            return "'$name' is a directly-listed tool, not a deferred one. " +
                "Call it directly instead of via tool_call."
        }
        val suffix = "__$name"
        val candidates = try {
            registry?.available()?.map { it.name }
                ?.filter { it.endsWith(suffix) }?.sorted() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val hint = if (candidates.isNotEmpty()) {
            " Did you mean ${candidates.joinToString(", ") { "'$it'" }}?"
        } else {
            " Use tool_search to find the exact name."
        }
        return "'$name' is not a known tool name. Deferred tools must be invoked through tool_call " +
            "by the exact name tool_search returns (e.g. mcp__<server>__{tool}).$hint"
    }

    fun notDeferrableError(name: String, registry: ToolRegistry?): String =
        ToolJson.error(notDeferrableMessage(name, registry))

    /**
     * Deferred call ke args ki jaanch — required fields poori tarah;
     * gehri schema validation ke liye JVM par jsonschema nahi hai,
     * isliye uske baad fail-OPEN (asal bhi validator na hone par
     * fail-open karta hai). Galti ho toh JSON error string, warna null.
     *
     * Galti ka aakaar asal `tool_error(...)` jaisa hai (message +
     * path + constraint + parameters + hint) — app ke aam
     * `ToolJson.error` envelope jaisa NAHI, kyunki yeh galti asal
     * validation error ki hu-ba-hu copy hai (model ko parameters
     * bhi dikhte hain, taaki woh sahi retry kar sake).
     */
    fun validateDeferredCallArgs(
        name: String,
        args: JsonObject,
        registry: ToolRegistry?
    ): String? {
        return try {
            val handler = registry?.find(name) ?: return null
            // schemaJson KHUD parameters object hai (ToolHandler ka
            // contract — `definitions()` ise `FunctionDefinitionDto.
            // parameters` me dalta hai); wrapped {"function":
            // {"parameters": ...}} roop (asal registry schema jaisa)
            // bhi chalega. Pehle wala code yaha "parameters" key
            // dhoondhta tha jo kabhi hoti hi nahi — required check
            // kabhi chalti hi nahi thi (oracle ne pakda).
            val params = try {
                val root = Json.Default.parseToJsonElement(handler.schemaJson).jsonObject
                root["function"]?.jsonObject?.get("parameters")?.jsonObject ?: root
            } catch (e: Exception) {
                null
            } ?: return null
            val required = params["required"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            val missing = required.filter { it !in args }
            if (missing.isEmpty()) return null
            val message = "tool_call to '$name' is missing required argument(s): " +
                "${missing.joinToString(", ")}. The tool was NOT invoked."
            Json.Default.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("error", boundErrorText(message))
                    put("path", "arguments")
                    put("constraint", "required")
                    put("parameters", params)
                    put(
                        "hint",
                        "Retry tool_call with 'arguments' matching the parameters schema above."
                    )
                }
            )
        } catch (e: Exception) {
            null // Validator ki gadbad dispatch ko kabhi nahi rokti.
        }
    }

    /** Asal `tool_error` ki 2048-char cap (lambe error text par). */
    fun boundErrorText(text: String): String {
        return if (text.length <= 2048) text
        else text.substring(0, 2048) + "… [truncated]"
    }

    /**
     * `tool_call` ko (underlying_name, argsJson, error) me badlo.
     * Ek local entry hi chalti hai (batch sirf connectors ke liye
     * hota hai — Android me koi connector nahi). Asal
     * `resolve_underlying_call` required-args ki jaanch NAHI karta —
     * woh alag probe (`validateDeferredCallArgs`) hai, jo dispatch
     * se pehle chalti hai (model_tools.py / tool_executor.py) — isliye
     * yaha sirf normalize + deferrable jaanch hoti hai.
     */
    fun resolveUnderlyingCall(
        args: JsonObject,
        registry: ToolRegistry,
        config: ToolSearchConfig
    ): Triple<String?, String?, String?> {
        val (entries, err) = normalizeToolCallEntries(args)
        if (err != null) return Triple(null, null, err)
        if (entries.size > 1) {
            return Triple(null, null, localBatchError(entries))
        }
        val entry = entries[0]
        if (!isDeferrableToolName(entry.name, config.effectiveDeferTools, registry)) {
            return Triple(null, null, notDeferrableError(entry.name, registry))
        }
        return Triple(
            entry.name,
            Json.Default.encodeToString(JsonObject.serializer(), entry.arguments),
            null
        )
    }

    /** Is scope ke deferrable naam — bridge dispatch + executor dono ka gate. */
    fun scopedDeferrableNames(
        toolDefs: List<ToolDefinitionDto>,
        deferTools: Set<String>? = null,
        registry: ToolRegistry? = null
    ): Set<String> {
        return toolDefs.map { fn(it).name }
            .filter { it.isNotEmpty() && isDeferrableToolName(it, deferTools, registry) }
            .toSet()
    }
}

// ---------------------------------------------------------------------------
// Bridge handlers — registry me darj hote hain, par kisi toolset me
// nahi (isliye `definitions()` me kabhi seedha nahi dikhte — sirf
// assembly ke baad, jab ToolSearch unhe visible defs me jodta hai).
// Dispatch `ToolRegistry.dispatch` se hota hai (gate/middleware wahi).
// ---------------------------------------------------------------------------

/** `tool_search` — BM25 khoj deferrable tools par. */
class ToolSearchTool(
    private val registry: ToolRegistry,
    private val configProvider: () -> ToolSearch.ToolSearchConfig
) : ToolHandler {
    override val name: String = ToolSearch.TOOL_SEARCH_NAME
    override val description: String =
        "Search deferred tools by keyword (BM25). Follow with tool_describe, then tool_call."
    override val schemaJson: String = Json.Default.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("queries") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "string") }
                }
                putJsonObject("limit") { put("type", "integer") }
            }
            putJsonArray("required") { add(JsonPrimitive("queries")) }
        }
    )
    override val toolsets: Set<String> = emptySet()
    override fun isAvailable(): Boolean = true
    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        return ToolSearch.dispatchToolSearch(args, registry, configProvider())
    }
}

/** `tool_describe` — deferrable tool ka poora schema. */
class ToolDescribeTool(
    private val registry: ToolRegistry,
    private val configProvider: () -> ToolSearch.ToolSearchConfig
) : ToolHandler {
    override val name: String = ToolSearch.TOOL_DESCRIBE_NAME
    override val description: String =
        "Load the full JSON schemas for tools returned by tool_search."
    override val schemaJson: String = Json.Default.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("names") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "string") }
                }
            }
            putJsonArray("required") { add(JsonPrimitive("names")) }
        }
    )
    override val toolsets: Set<String> = emptySet()
    override fun isAvailable(): Boolean = true
    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        return ToolSearch.dispatchToolDescribe(args, registry, configProvider())
    }
}

/** `tool_call` — deferred tool chalao (gate + middleware andar wale dispatch se). */
class ToolCallTool(
    private val registry: ToolRegistry,
    private val configProvider: () -> ToolSearch.ToolSearchConfig
) : ToolHandler {
    override val name: String = ToolSearch.TOOL_CALL_NAME
    override val description: String = "Invoke deferred tools found via tool_search."
    override val schemaJson: String = Json.Default.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("calls") {
                    put("type", "array")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("name") { put("type", "string") }
                            putJsonObject("arguments") { put("type", "object") }
                        }
                        putJsonArray("required") {
                            add(JsonPrimitive("name"))
                            add(JsonPrimitive("arguments"))
                        }
                    }
                }
            }
            putJsonArray("required") { add(JsonPrimitive("calls")) }
        }
    )
    override val toolsets: Set<String> = emptySet()
    override fun isAvailable(): Boolean = true
    // Session-scoped inner tools (react_to_message) ko sessionId
    // chahiye — dispatch ne tool_call ke args me joda ho toh aage
    // badhao (asal me session key ambient env se milti thi).
    override val needsSessionId: Boolean = true
    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val (name, callArgsJson, err) =
            ToolSearch.resolveUnderlyingCall(args, registry, configProvider())
        if (err != null) return err
        // Asal dispatch kram (model_tools.py): resolve ke baad
        // schema probe — required args na hon toh tool chalta hi nahi.
        val callArgs = ToolJson.parseArgs(callArgsJson!!)
        val probeErr = ToolSearch.validateDeferredCallArgs(name!!, callArgs, registry)
        if (probeErr != null) return probeErr
        val sessionId = with(ToolJson) { args.string("session_id") } ?: ""
        return registry.dispatch(name, callArgsJson, sessionId = sessionId)
    }
}
