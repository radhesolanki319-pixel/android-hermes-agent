package com.hermes.agent.memory.holographic

import android.util.Log
import com.hermes.agent.agent.Tier2Compressor
import com.hermes.agent.agent.VerifyHooks
import com.hermes.agent.core.SessionTimeline
import com.hermes.agent.memory.MemoryProvider
import com.hermes.agent.memory.MemoryProviderConfigField
import com.hermes.agent.memory.MemoryProviderInit
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.tools.ToolJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale

/**
 * Holographic memory provider — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/holographic/__init__.py` ka
 * `HolographicMemoryProvider` — local SQLite fact store, FTS5
 * khoj, trust scoring, entity resolution aur HRR-based
 * compositional retrieval ([HolographicStore] /
 * [HolographicRetriever] / [Hrr]). Config asal me
 * `plugins.hermes-memory-store` ke neeche rehti hai (db_path,
 * auto_extract, default_trust, min_trust_threshold,
 * temporal_decay_half_life, hrr_dim, hrr_weight) — Android par
 * wohi values [ProviderConfigStore] se aati hain aur
 * construction par snapshot banti hain (asal bhi config
 * construction par hi padhta hai).
 *
 * Android farak (jaan-bujh kar):
 * - HRR hamesha uplabdh hai (shudh Kotlin phase algebra) —
 *   Python me numpy na ho toh probe/related/reason FTS par
 *   girte the aur contradict khaali deta tha; yaha saare
 *   asal (numpy wale) roop me chalte hain.
 * - db_path ka $HERMES_HOME initialize() par mile hermesHome
 *   (profile ka filesDir) se khulta hai — provider koi path
 *   khud nahi banata.
 * - Tool natije Python ke dict-roop me hi aate hain
 *   ({"results": [...], "count": n} aadi); galti par asal
 *   `tool_error` ka roop {"error": "..."} (2048 akshar bandha).
 */
class HolographicMemoryProvider(
    private val config: Map<String, String> = emptyMap(),
    private val configSaver: ((Map<String, String>) -> Unit)? = null
) : MemoryProvider {

    /** Config se aaya min_trust_threshold (asal default 0.3). */
    private val minTrust: Double = config["min_trust_threshold"]?.toDoubleOrNull() ?: 0.3

    @Volatile
    private var store: HolographicStore? = null

    @Volatile
    private var retriever: HolographicRetriever? = null

    @Volatile
    private var sessionId: String = ""

    override val name: String = "holographic"

    /** SQLite hamesha uplabdh hai — asal bhi yahi kehta hai. */
    override fun isAvailable(): Boolean = true

    override suspend fun initialize(sessionId: String, init: MemoryProviderInit) {
        this.sessionId = sessionId
        val dbFile = resolveDbFile(init.hermesHome)
        val hrrDim = config["hrr_dim"]?.toIntOrNull() ?: Hrr.DEFAULT_DIM
        val created = HolographicStore(
            dbPath = dbFile,
            defaultTrust = config["default_trust"]?.toDoubleOrNull() ?: 0.5,
            hrrDim = hrrDim
        )
        store = created
        retriever = HolographicRetriever(
            store = created,
            temporalDecayHalfLifeDays = config["temporal_decay_half_life"]?.toIntOrNull() ?: 0,
            hrrWeight = config["hrr_weight"]?.toDoubleOrNull() ?: 0.3,
            hrrDim = hrrDim
        )
    }

    /** db_path config ya default; $HERMES_HOME wala placeholder hermesHome se khulta hai. */
    private fun resolveDbFile(hermesHome: File): File {
        val raw = config["db_path"]?.takeIf { it.isNotBlank() }
            ?: return File(hermesHome, DEFAULT_DB_NAME)
        val expanded = raw
            .replace("\$HERMES_HOME", hermesHome.absolutePath)
            .replace("\${HERMES_HOME}", hermesHome.absolutePath)
        val file = File(expanded)
        return if (file.isAbsolute) file else File(hermesHome, expanded)
    }

    override fun systemPromptBlock(): String {
        val activeStore = store ?: return ""
        val total = try {
            activeStore.factCount()
        } catch (e: Exception) {
            0
        }
        val body = if (total == 0) {
            "Active. Empty fact store — proactively add facts the user would expect you to remember.\n" +
                "Use fact_store(action='add') to store durable structured facts about people, projects, preferences, decisions.\n"
        } else {
            "Active. $total facts stored with entity resolution and trust scoring.\n" +
                "Use fact_store to search, probe entities, reason across entities, or add facts.\n"
        }
        return "# Holographic Memory\n" + body +
            "Use fact_feedback to rate facts after using them (trains trust scores)."
    }

    override fun prefetch(query: String, sessionId: String): String {
        val activeRetriever = retriever ?: return ""
        if (query.isEmpty()) return ""
        return try {
            val results = activeRetriever.search(query, minTrust = minTrust, limit = 5)
            if (results.isEmpty()) {
                ""
            } else {
                val lines = results.map { hit ->
                    "- [${String.format(Locale.US, "%.1f", hit.record.trustScore)}] ${hit.record.content}"
                }
                "## Holographic Memory\n" + lines.joinToString("\n")
            }
        } catch (e: Exception) {
            Log.d(TAG, "Holographic prefetch fail: ${e.message}")
            ""
        }
    }

    override fun getToolSchemas(): List<String> = listOf(
        HolographicSchemas.factStoreSchemaJson,
        HolographicSchemas.factFeedbackSchemaJson
    )

    override suspend fun handleToolCall(toolName: String, argsJson: String): String {
        if (toolName != HolographicSchemas.FACT_STORE_NAME &&
            toolName != HolographicSchemas.FACT_FEEDBACK_NAME
        ) {
            return toolError("Unknown tool: $toolName")
        }
        val activeStore = store ?: return toolError("Holographic memory store is not initialized")
        val activeRetriever = retriever ?: return toolError("Holographic memory store is not initialized")
        val args = ToolJson.parseArgs(argsJson)
        return try {
            if (toolName == HolographicSchemas.FACT_STORE_NAME) {
                factStore(activeStore, activeRetriever, args)
            } else {
                factFeedback(activeStore, args)
            }
        } catch (e: MissingArgumentException) {
            toolError("Missing required argument: '${e.key}'")
        } catch (e: Exception) {
            toolError(e.message ?: e::class.simpleName ?: "error")
        }
    }

    // ------------------------------------------------------------------
    // Tool handlers — asal _TOOL_HANDLERS ka roop. Required argument
    // gayab ho toh MissingArgumentException (asal KeyError ka roop);
    // argument badalne ka kram bhi asal call-kram jaisa hai.
    // ------------------------------------------------------------------

    private fun factStore(
        activeStore: HolographicStore,
        activeRetriever: HolographicRetriever,
        args: JsonObject
    ): String {
        val action = requiredString(args, "action")
        return when (action) {
            "add" -> {
                val content = requiredString(args, "content")
                val category = stringArg(args, "category") ?: "general"
                val tags = stringArg(args, "tags") ?: ""
                val factId = activeStore.addFact(content, category = category, tags = tags)
                encodeJson(buildJsonObject {
                    put("fact_id", factId)
                    put("status", "added")
                })
            }
            "search" -> {
                val query = requiredString(args, "query")
                val results = activeRetriever.search(
                    query,
                    category = stringArg(args, "category"),
                    minTrust = doubleArg(args, "min_trust") ?: minTrust,
                    limit = limitArg(args)
                )
                resultsJson(results.map { hit -> scoredFactJson(hit) })
            }
            "probe" -> {
                val entity = requiredString(args, "entity")
                val results = activeRetriever.probe(
                    entity,
                    category = stringArg(args, "category"),
                    limit = limitArg(args)
                )
                resultsJson(results.map { hit -> scoredFactJson(hit) })
            }
            "related" -> {
                val entity = requiredString(args, "entity")
                val results = activeRetriever.related(
                    entity,
                    category = stringArg(args, "category"),
                    limit = limitArg(args)
                )
                resultsJson(results.map { hit -> scoredFactJson(hit) })
            }
            "reason" -> {
                val entities = stringListArg(args, "entities")
                if (entities.isNullOrEmpty()) {
                    toolError("reason requires 'entities' list")
                } else {
                    val results = activeRetriever.reason(
                        entities,
                        category = stringArg(args, "category"),
                        limit = limitArg(args)
                    )
                    resultsJson(results.map { hit -> scoredFactJson(hit) })
                }
            }
            "contradict" -> {
                val results = activeRetriever.contradict(
                    category = stringArg(args, "category"),
                    limit = limitArg(args)
                )
                resultsJson(results.map { pair -> contradictionJson(pair) })
            }
            "update" -> {
                val factId = requiredLong(args, "fact_id")
                val trustDelta = if (args.containsKey("trust_delta")) {
                    doubleArg(args, "trust_delta")
                } else {
                    null
                }
                val updated = activeStore.updateFact(
                    factId,
                    content = stringArg(args, "content"),
                    trustDelta = trustDelta,
                    tags = stringArg(args, "tags"),
                    category = stringArg(args, "category")
                )
                encodeJson(buildJsonObject { put("updated", updated) })
            }
            "remove" -> {
                val factId = requiredLong(args, "fact_id")
                val removed = activeStore.removeFact(factId)
                encodeJson(buildJsonObject { put("removed", removed) })
            }
            "list" -> {
                val facts = activeStore.listFacts(
                    category = stringArg(args, "category"),
                    minTrust = doubleArg(args, "min_trust") ?: 0.0,
                    limit = limitArg(args)
                )
                val payload = buildJsonObject {
                    put("facts", buildJsonArray {
                        for (record in facts) add(factJson(record, includeCounts = true))
                    })
                    put("count", facts.size)
                }
                encodeJson(payload)
            }
            else -> toolError("Unknown action: $action")
        }
    }

    private fun factFeedback(activeStore: HolographicStore, args: JsonObject): String {
        // Asal lambda me int(a["fact_id"]) pehle banta hai, phir
        // a["action"] — gayab argument ki galti ka kram wahi rakho.
        val factId = requiredLong(args, "fact_id")
        val action = requiredString(args, "action")
        val result = activeStore.recordFeedback(factId, helpful = action == "helpful")
        return encodeJson(buildJsonObject {
            put("fact_id", result.factId)
            put("old_trust", result.oldTrust)
            put("new_trust", result.newTrust)
            put("helpful_count", result.helpfulCount)
        })
    }

    // ------------------------------------------------------------------
    // Optional hooks
    // ------------------------------------------------------------------

    override fun onSessionEnd(messages: List<ChatMessageDto>) {
        // auto_extract string enum hai ("false"/"true") — saada
        // truthiness "false" ko bhi on maan legi, isliye asal ki
        // tarah is_truthy_value se jaancho.
        val enabled = VerifyHooks.isTruthyValue(config["auto_extract"], default = false)
        val activeStore = store
        if (enabled && activeStore != null && messages.isNotEmpty()) {
            autoExtractFacts(activeStore, messages)
        }
    }

    /** Built-in memory likhai ka aaina facts me (asal on_memory_write). */
    override fun onMemoryWrite(
        action: String,
        target: String,
        content: String,
        metadata: Map<String, String>
    ) {
        val activeStore = store ?: return
        if (action != "add" || content.isEmpty()) return
        try {
            activeStore.addFact(
                content,
                category = if (target == "user") "user_pref" else "general"
            )
        } catch (e: Exception) {
            Log.d(TAG, "Holographic memory_write mirror fail: ${e.message}")
        }
    }

    override fun shutdown() {
        // Band bulane wale ke thread par hi — shared connection
        // (aur uska write lock) GC par chhodna gateway ko latka
        // sakta hai (asal tippani).
        try {
            store?.close()
        } catch (e: Exception) {
            Log.d(TAG, "Holographic shutdown close() fail: ${e.message}")
        }
        store = null
        retriever = null
    }

    override fun getConfigSchema(): List<MemoryProviderConfigField> = listOf(
        MemoryProviderConfigField(
            key = "db_path",
            description = "SQLite database path",
            default = DEFAULT_DB_PATH_PLACEHOLDER
        ),
        MemoryProviderConfigField(
            key = "auto_extract",
            description = "Auto-extract facts at session end",
            default = "false",
            choices = listOf("true", "false")
        ),
        MemoryProviderConfigField(
            key = "default_trust",
            description = "Default trust score for new facts",
            default = "0.5"
        ),
        MemoryProviderConfigField(
            key = "hrr_dim",
            description = "HRR vector dimensions",
            default = "1024"
        )
    )

    override fun saveConfig(values: Map<String, String>, hermesHome: File) {
        val out = LinkedHashMap(values)
        // Is profile ki apni DB saaf-saaf likhi ho toh use
        // placeholder me badlo — pakka path profile clone/rename
        // ke baad purani profile ki DB ko dikhata rahega (asal
        // save_config ki wahi chaal).
        val dbPath = out["db_path"]
        if (dbPath != null) {
            val defaultFile = File(hermesHome, DEFAULT_DB_NAME)
            val given = try {
                File(dbPath).canonicalFile
            } catch (e: Exception) {
                null
            }
            val expected = try {
                defaultFile.canonicalFile
            } catch (e: Exception) {
                defaultFile
            }
            if (given != null && given == expected) {
                out["db_path"] = DEFAULT_DB_PATH_PLACEHOLDER
            }
        }
        configSaver?.invoke(out)
    }

    // ------------------------------------------------------------------
    // Auto-extraction (on_session_end) — asal _auto_extract_facts.
    // User ke pasandeeda bayaan -> user_pref, faisle -> project.
    // ------------------------------------------------------------------

    private fun autoExtractFacts(activeStore: HolographicStore, messages: List<ChatMessageDto>) {
        var extracted = 0
        for (msg in messages) {
            var content: String? = if (msg.role == "user") msg.content else null
            val raw = content
            // Compaction handoff summaries role="user" bankar aate
            // hain aur faisla-patterns se milte hain — compactor
            // ka apna natija kabhi fact na bane. Merge-into-tail
            // row me delimiter se PEHLE asal user text hota hai —
            // sirf wahi hissa kaato.
            val pre = if (raw != null && SessionTimeline.MERGED_SUMMARY_DELIMITER in raw) {
                raw.substringBefore(SessionTimeline.MERGED_SUMMARY_DELIMITER)
                    .removePrefix(SessionTimeline.MERGED_PRIOR_CONTEXT_HEADER)
                    .trim()
            } else {
                ""
            }
            if (pre.isNotEmpty()) {
                content = pre
            } else if (content == null || isCompactionSummaryMessage(msg)) {
                continue
            }
            val text = content ?: continue
            if (text.length < 10) continue
            for ((patterns, category) in EXTRACT_CATEGORIES) {
                val matched = patterns.any { pattern -> pattern.containsMatchIn(text) }
                if (matched) {
                    try {
                        activeStore.addFact(text.take(400), category = category)
                        extracted += 1
                    } catch (e: Exception) {
                        // Ek fact ki gadbad baaki ko na roke (asal bhi yahi).
                    }
                }
            }
        }
        if (extracted > 0) {
            Log.i(TAG, "Auto-extracted $extracted facts from conversation")
        }
    }

    /**
     * Compaction summary ki pehchan — asal
     * `is_compaction_summary_message` ka Android roop
     * (MicroCompaction.isSummaryMessage wali jaanch: summary
     * prefix se shuru hone wala content).
     */
    private fun isCompactionSummaryMessage(msg: ChatMessageDto): Boolean {
        val content = msg.content ?: return false
        return content.startsWith(Tier2Compressor.SUMMARY_PREFIX) ||
            content.startsWith(SessionTimeline.LEGACY_SUMMARY_PREFIX)
    }

    // ------------------------------------------------------------------
    // JSON sahayak — natije asal Python dict-roop me.
    // ------------------------------------------------------------------

    /** scored fact -> asal search/probe natije ka dict roop (hrr_vector kabhi nahi). */
    private fun scoredFactJson(hit: ScoredFact): JsonObject =
        factJson(hit.record, includeCounts = true, ftsRank = hit.ftsRank, score = hit.score)

    private fun factJson(
        record: FactRecord,
        includeCounts: Boolean,
        ftsRank: Double? = null,
        score: Double? = null
    ): JsonObject = buildJsonObject {
        put("fact_id", record.factId)
        put("content", record.content)
        put("category", record.category)
        put("tags", record.tags)
        put("trust_score", record.trustScore)
        if (includeCounts) {
            put("retrieval_count", record.retrievalCount)
            put("helpful_count", record.helpfulCount)
        }
        put("created_at", record.createdAt?.let { value -> JsonPrimitive(value) } ?: JsonNull)
        put("updated_at", record.updatedAt?.let { value -> JsonPrimitive(value) } ?: JsonNull)
        if (ftsRank != null) put("fts_rank", ftsRank)
        if (score != null) put("score", score)
    }

    private fun contradictionJson(pair: Contradiction): JsonObject = buildJsonObject {
        put("fact_a", factJson(pair.factA, includeCounts = false))
        put("fact_b", factJson(pair.factB, includeCounts = false))
        put("entity_overlap", pair.entityOverlap)
        put("content_similarity", pair.contentSimilarity)
        put("contradiction_score", pair.contradictionScore)
        put("shared_entities", buildJsonArray {
            for (entity in pair.sharedEntities) add(JsonPrimitive(entity))
        })
    }

    private fun resultsJson(items: List<JsonObject>): String = encodeJson(buildJsonObject {
        put("results", buildJsonArray {
            for (item in items) add(item)
        })
        put("count", items.size)
    })

    private fun encodeJson(element: JsonElement): String =
        Json.encodeToString(JsonElement.serializer(), element)

    /** Asal tool_error: {"error": "..."} — error body 2048 akshar par bandha. */
    private fun toolError(message: String): String {
        val bounded = if (message.length <= MAX_TOOL_ERROR_CHARS) {
            message
        } else {
            message.substring(0, MAX_TOOL_ERROR_CHARS) + "… [truncated]"
        }
        return encodeJson(buildJsonObject { put("error", bounded) })
    }

    // ------------------------------------------------------------------
    // Argument sahayak (ToolJson extensions with() scope me).
    // ------------------------------------------------------------------

    /** Gayab argument — asal KeyError ka roop ("Missing required argument: 'x'"). */
    private class MissingArgumentException(val key: String) : Exception(key)

    private fun stringArg(args: JsonObject, key: String): String? =
        with(ToolJson) { args.string(key) }

    private fun doubleArg(args: JsonObject, key: String): Double? =
        with(ToolJson) { args.double(key) }

    private fun limitArg(args: JsonObject): Int =
        with(ToolJson) { args.int("limit") } ?: 10

    private fun requiredString(args: JsonObject, key: String): String =
        stringArg(args, key) ?: throw MissingArgumentException(key)

    private fun requiredLong(args: JsonObject, key: String): Long =
        with(ToolJson) { args.long(key) } ?: throw MissingArgumentException(key)

    private fun stringListArg(args: JsonObject, key: String): List<String>? {
        val element = args[key] ?: return null
        if (element is JsonNull) return null
        val array = try {
            element.jsonArray
        } catch (e: Exception) {
            return null
        }
        val out = ArrayList<String>()
        for (item in array) {
            val primitive = item as? JsonPrimitive ?: continue
            val value = primitive.contentOrNull ?: continue
            out += value
        }
        return out
    }

    companion object {
        private const val TAG = "HolographicMemory"

        /** Default DB file naam (asal `$HERMES_HOME/memory_store.db`). */
        const val DEFAULT_DB_NAME: String = "memory_store.db"

        /** Config me rakha jaane wala placeholder path (asal _DEFAULT_DB_PATH). */
        const val DEFAULT_DB_PATH_PLACEHOLDER: String = "\$HERMES_HOME/memory_store.db"

        /** Asal _MAX_TOOL_ERROR_CHARS. */
        private const val MAX_TOOL_ERROR_CHARS: Int = 2048

        /** Auto-extraction patterns (asal _EXTRACT_CATEGORIES): (patterns, category). */
        private val EXTRACT_CATEGORIES: List<Pair<List<Regex>, String>> = listOf(
            listOf(
                Regex("""\bI\s+(?:prefer|like|love|use|want|need)\s+(.+)""", RegexOption.IGNORE_CASE),
                Regex("""\bmy\s+(?:favorite|preferred|default)\s+\w+\s+is\s+(.+)""", RegexOption.IGNORE_CASE),
                Regex("""\bI\s+(?:always|never|usually)\s+(.+)""", RegexOption.IGNORE_CASE)
            ) to "user_pref",
            listOf(
                Regex("""\bwe\s+(?:decided|agreed|chose)\s+(?:to\s+)?(.+)""", RegexOption.IGNORE_CASE),
                Regex("""\bthe\s+project\s+(?:uses|needs|requires)\s+(.+)""", RegexOption.IGNORE_CASE)
            ) to "project"
        )
    }
}
