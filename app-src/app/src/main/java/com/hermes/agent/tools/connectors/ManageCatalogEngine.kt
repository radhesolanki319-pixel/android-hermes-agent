package com.hermes.agent.tools.connectors

import com.hermes.agent.tools.ToolJson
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

/**
 * `manage_catalog` engine — PARITY_LIST §6a (`manage_connections` ka
 * saathi tool, `tools/connectors/tool.py` me saath darj).
 *
 * Asal roop: `tools/connectors/catalog_tool.py` — desktop chat ki
 * catalog search aur card se install. `search` plugin catalog (Plugins
 * tab ka resolver) + skills hub padhta hai aur batata hai is chat ke
 * profile me kya installed hai; `install` wahi connection operation
 * kholta hai jo `manage_connections` kholta hai (rows: plugin/skill).
 *
 * Android roop ke niyam (pakka):
 * - **Search asal jaisa** — plugin rows app ke bundled manifests se
 *   (`PluginRegistry`), skill rows Skills Hub ki khoj se; row ka aakaar
 *   (id/kind/display/tier/platforms/installed) asal jaisa, `installed`
 *   is profile ka hai.
 * - **Install card ke bina nahi** — asal me install user ke approval
 *   card par hota hai; app abhi card nahi banta (WAITING_UI — clarify
 *   ke dialog jaisa follow-up), isliye install hamesha saaf galti
 *   deta hai. Model khud se install approve nahi kar sakta.
 * - Galti ka sandesh asal jaisa (check_args); envelope app ka aam
 *   `ToolJson.error`. Kamyabi par raw JSON (asal `tool_result` jaisa).
 */
data class PluginCatalogEntry(
    val name: String,
    val description: String = "",
    val providesTools: List<String> = emptyList(),
    /** Catalog tier — app ke bundled manifests par "bundled". */
    val tier: String = "bundled",
    val platforms: List<String> = listOf("android"),
    val installed: Boolean = true
)

data class SkillCatalogEntry(
    val identifier: String,
    val name: String,
    /** "official" ya koi aur srot — asal: official ho toh official, warna community. */
    val source: String = "",
    val installed: Boolean = false
)

class ManageCatalogEngine(
    /** Plugin catalog — app me bundled manifests (filter + limit yahi lagta hai). */
    private val pluginCatalog: () -> List<PluginCatalogEntry> = { emptyList() },
    /** Skill khoj — Skills Hub (query -> hits, limit yahi lagta hai). */
    private val skillSearch: suspend (String) -> List<SkillCatalogEntry> = { emptyList() },
    /** `installed_in` — is chat ka profile naam (asal `profile_name_for_home`). */
    private val installedIn: String = "default"
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun execute(argsJson: String): String {
        val args = try {
            json.parseToJsonElement(argsJson).jsonObject
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
        val argError = checkArgs(args)
        if (argError != null) return ToolJson.error(argError)
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: ""
        if (action == "search") {
            val query = args["query"]?.jsonPrimitive?.contentOrNull ?: ""
            val kind = args["kind"]?.jsonPrimitive?.contentOrNull
            return Json.encodeToString(
                JsonObject.serializer(), search(query, kind)
            )
        }
        // install — card surface nahi hai, isliye kabhi nahi chalta.
        return ToolJson.error(NOT_HERE_ANDROID)
    }

    /**
     * Asal `_check_args` akshar-ba-akshar. Model sirf catalog id +
     * action bhejta hai: pin/scan/profile/activation host ke hain.
     */
    fun checkArgs(args: JsonObject): String? {
        val topKeys = setOf("action", "kind", "query", "items", "reason")
        val unknown = (args.keys - topKeys).sorted()
        if (unknown.isNotEmpty()) {
            return "unknown parameter(s) ${unknown.joinToString(", ")}: manage_catalog takes action, kind, query, " +
                "items and reason. The host decides source, version, profile and settings."
        }
        val action = args["action"]?.jsonPrimitive?.contentOrNull
        if (action !in ACTIONS) {
            return "action must be one of ${ACTIONS.joinToString(", ")}."
        }
        val kind = args["kind"]?.jsonPrimitive?.contentOrNull
        if (kind != null && kind !in ITEM_KINDS) {
            return "kind must be one of ${ITEM_KINDS.joinToString(", ")}."
        }
        if (action == "search") return null
        val items = args["items"] as? JsonArray
        if (items == null || items.isEmpty()) {
            return "install needs 'items': [{\"kind\": \"plugin\", \"id\": \"<catalog id>\"}, ...]."
        }
        for (item in items) {
            val obj = item as? JsonObject
                ?: return "every item is an object {kind, id}."
            val extra = (obj.keys - ITEM_KEYS).sorted()
            if (extra.isNotEmpty()) {
                return "unknown item field(s) ${extra.joinToString(", ")}: an item is {kind, id}. The host decides " +
                    "source, version, profile and settings."
            }
            val itemKind = obj["kind"]?.jsonPrimitive?.contentOrNull
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim() ?: ""
            if (itemKind !in ITEM_KINDS || id.isEmpty()) {
                return "every item needs kind (plugin or skill) and a non-empty id."
            }
        }
        return null
    }

    /**
     * Asal `search`: plugin rows hamesha (query khaali ho toh sab),
     * skill rows sirf query ho toh; har kism par SEARCH_LIMIT.
     */
    suspend fun search(query: String, kind: String?): JsonObject {
        val rows = mutableListOf<JsonObject>()
        if (kind == null || kind == "plugin") rows += pluginRows(query)
        if ((kind == null || kind == "skill") && query.trim().isNotEmpty()) {
            rows += skillRows(query)
        }
        return buildJsonObject {
            put("results", JsonArray(rows))
            put("installed_in", installedIn)
        }
    }

    /** Asal `filter_entries`: naam/description/tools par case-insensitive substring. */
    private fun pluginRows(query: String): List<JsonObject> {
        val entries = filterPluginEntries(pluginCatalog(), query).take(SEARCH_LIMIT)
        return entries.map { entry ->
            buildJsonObject {
                put("id", entry.name)
                put("kind", "plugin")
                put("display", displayIdentifier(entry.name))
                put("tier", entry.tier)
                put("platforms", JsonArray(entry.platforms.map { JsonPrimitive(it) }))
                put("installed", entry.installed)
            }
        }
    }

    private suspend fun skillRows(query: String): List<JsonObject> {
        val hits = skillSearch(query).take(SEARCH_LIMIT)
        return hits.map { hit ->
            buildJsonObject {
                put("id", hit.identifier)
                put("kind", "skill")
                put("display", hit.name)
                put("tier", if (hit.source == "official") "official" else "community")
                put("platforms", JsonArray(emptyList()))
                put("installed", hit.installed)
            }
        }
    }

    companion object {
        val ACTIONS: List<String> = listOf("search", "install")
        val ITEM_KINDS: List<String> = listOf("plugin", "skill")
        val ITEM_KEYS: Set<String> = setOf("kind", "id")
        const val SEARCH_LIMIT: Int = 10

        /**
         * Install ki galti — asal `NOT_HERE` ka Android roop. Asal me
         * terminal ka `hermes plugins install` bataya jata hai; phone
         * par woh terminal hai hi nahi, aur card bane bina install
         * approve nahi ho sakta — isliye seedha mana (WAITING_UI:
         * card aane par install ka operation chalega).
         */
        const val NOT_HERE_ANDROID: String =
            "manage_catalog install is not available on this phone: it needs the approval card, " +
                "which the app does not draw yet, so installs cannot be approved here."

        /** Schema description — asal `MANAGE_CATALOG_SCHEMA` akshar-ba-akshar. */
        const val DESCRIPTION: String =
            "Find and install Hermes catalog plugins and hub skills for the user. 'search' lists matches " +
                "(id, kind, display, tier, platforms, installed) and changes nothing. 'install' shows the user " +
                "one approval card with a row per item and blocks until every row is installed, skipped or " +
                "failed, or the card is closed; the host installs each approved row into this chat's profile at " +
                "the catalog's reviewed version, and turns on a catalog plugin that is installed but not " +
                "enabled. Pass only catalog ids exactly as 'search' returns them; the " +
                "host decides the source, version, profile and settings, and the user can change them on the " +
                "card. Offer an install only for something the user asked for or agreed to."

        /** Parameters — asal schema akshar-ba-akshar. */
        val PARAMETERS_JSON: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["search", "install"]},
                "kind": {"type": "string", "enum": ["plugin", "skill"],
                         "description": "search only: limit results to plugins or skills."},
                "query": {"type": "string", "description": "search only: words to match; empty lists plugins."},
                "items": {
                  "type": "array",
                  "description": "install only: the catalog items to offer, one card row each.",
                  "items": {
                    "type": "object",
                    "properties": {
                      "kind": {"type": "string", "enum": ["plugin", "skill"]},
                      "id": {"type": "string", "description": "Catalog id as 'search' returns it."}
                    },
                    "required": ["kind", "id"],
                    "additionalProperties": false
                  }
                },
                "reason": {"type": "string", "description": "install only: one line on why these are offered."}
              },
              "required": ["action"],
              "additionalProperties": false
            }
        """.trimIndent()
    }
}

/** Asal `filter_entries` (plugin_catalog.py): khaali query = sab; warna naam/description/tools par case-insensitive substring. */
internal fun filterPluginEntries(
    entries: List<PluginCatalogEntry>,
    query: String
): List<PluginCatalogEntry> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return entries
    return entries.filter { entry ->
        listOf(entry.name, entry.description, *entry.providesTools.toTypedArray())
            .any { q in it.lowercase() }
    }
}
