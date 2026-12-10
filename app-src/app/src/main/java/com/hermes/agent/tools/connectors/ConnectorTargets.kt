package com.hermes.agent.tools.connectors

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Connector targets — PARITY_LIST §6a `manage_connections`.
 *
 * Asal roop: `tools/connectors/targets.py` (normalize/validate/misroute)
 * + `tools/connectors/catalog.py` ka `_display` (plugin row ka naam).
 * Pure functions — koi I/O nahi, oracle se seedha milaye jate hain.
 */

val CONNECTOR_ACTIONS: List<String> = listOf("status", "connect", "reconnect")
val MCP_ACTIONS: List<String> = listOf("install", "enable", "authorize")
val ALL_ACTIONS: List<String> = CONNECTOR_ACTIONS + MCP_ACTIONS

private val TARGET_FIELDS: Set<String> = setOf("name", "mcp")

/** Python `str(x or "")` ka roop: falsy (null/false/0/"") -> "". */
internal fun pythonStr(value: JsonElement?): String {
    if (value == null || value is JsonNull) return ""
    val prim = value as? JsonPrimitive ?: return ""
    if (prim.isString) return prim.contentOrNull ?: ""
    val text = prim.contentOrNull ?: return ""
    // bool/number: Python str() — True/False, 123; falsy 0/False -> "".
    return when (text) {
        "false", "0", "0.0" -> ""
        "true" -> "True"
        else -> text
    }
}

/** Python `bool(x)` ka roop JSON values par. */
internal fun pythonBool(value: JsonElement?): Boolean {
    if (value == null || value is JsonNull) return false
    val prim = value as? JsonPrimitive ?: return true
    if (prim.isString) return (prim.contentOrNull ?: "").isNotEmpty()
    val text = prim.contentOrNull ?: return false
    return text != "false" && text != "0" && text != "0.0"
}

data class NormalizedTargets(
    val managed: List<String>,
    val mcp: List<String>,
    /** null = theek; na ho toh galti sandesh. */
    val error: String?
)

/**
 * `connectors` arg ko managed (hosted account) aur mcp (local server)
 * me baanto. Asal `normalize_targets` akshar-ba-akshar: ek string/dict
 * bhi list banta hai; naam lowercase + trim; har bucket me dedupe.
 */
fun normalizeTargets(raw: JsonElement?): NormalizedTargets {
    if (raw == null || raw is JsonNull) return NormalizedTargets(emptyList(), emptyList(), null)
    // Asal: sirf string/dict single-item list bante hain; number/bool
    // seedha galti hai (Python: isinstance(raw, (str, dict))).
    val items: List<JsonElement> = when {
        raw is JsonPrimitive && raw.isString -> listOf(raw)
        raw is JsonObject -> listOf(raw)
        raw is kotlinx.serialization.json.JsonArray -> raw.toList()
        else -> return NormalizedTargets(
            emptyList(), emptyList(),
            "'connectors' must be a list of names or {name, mcp} objects."
        )
    }
    val managed = mutableListOf<String>()
    val mcp = mutableListOf<String>()
    for (item in items) {
        val name: String
        val isMcp: Boolean
        if (item is JsonObject) {
            val unknown = (item.keys - TARGET_FIELDS).sorted()
            if (unknown.isNotEmpty()) {
                return NormalizedTargets(
                    emptyList(), emptyList(),
                    "unknown target field(s) ${unknown.joinToString(", ")}: a target is " +
                        "{\"name\": \"<slug>\"} or {\"name\": \"<server>\", \"mcp\": true}. Transport, " +
                        "URLs and credentials come from the catalog manifest, never from the call."
                )
            }
            name = pythonStr(item["name"]).trim().lowercase()
            isMcp = pythonBool(item["mcp"])
        } else {
            name = pythonStr(item).trim().lowercase()
            isMcp = false
        }
        if (name.isEmpty()) {
            return NormalizedTargets(emptyList(), emptyList(), "every target needs a non-empty 'name'.")
        }
        val bucket = if (isMcp) mcp else managed
        if (name !in bucket) bucket.add(name)
    }
    return NormalizedTargets(managed, mcp, null)
}

/**
 * Action/target mel ki jaanch — asal `validate_action` akshar-ba-akshar.
 * Disconnect ka zikr bhi wahi: user khud portal/dashboard me karta hai.
 */
fun validateAction(action: String, managed: List<String>, mcp: List<String>): String? {
    if (action !in ALL_ACTIONS) {
        return "action must be one of ${ALL_ACTIONS.joinToString(", ")}. " +
            "${MCP_ACTIONS.joinToString(", ")} apply to local MCP servers " +
            "(targets {\"name\": ..., \"mcp\": true}); the rest apply to managed connectors. " +
            "Disconnecting an account is done by the user in the Nous Portal dashboard, not " +
            "through this tool."
    }
    if (action in MCP_ACTIONS) {
        if (managed.isNotEmpty()) {
            return "'$action' is an MCP action: every target must carry \"mcp\": true " +
                "(got managed connector(s) ${managed.joinToString(", ")}). Managed connectors use " +
                "connect / reconnect / status."
        }
        if (mcp.isEmpty()) {
            return "'$action' requires 'connectors': the MCP server name(s), e.g. " +
                "[{\"name\": \"linear\", \"mcp\": true}]."
        }
    } else if (mcp.isNotEmpty()) {
        return "'$action' is a managed-connector action; MCP targets (${mcp.joinToString(", ")}) use " +
            "${MCP_ACTIONS.joinToString(", ")}."
    }
    return null
}

fun misroutedToHostedError(name: String): String =
    "$name is a local MCP server, not a hosted connector account. " +
        "Call manage_connections with action install and connectors " +
        "[{\"name\": \"$name\", \"mcp\": true}]."

fun misroutedToMcpError(action: String, name: String): String =
    "$name is a hosted connector account, not a local MCP server, so '$action' " +
        "does not apply. Call manage_connections with action connect and connectors [\"$name\"]."

/**
 * Catalog id ka display naam — asal `_display`: aakhri `/` ke baad
 * wala hissa, `-`/`_` par todo, har tukda capitalize, space se jodo.
 */
fun displayIdentifier(identifier: String): String {
    val leaf = identifier.trimEnd('/').substringAfterLast('/')
    val parts = leaf.split(Regex("[-_]+")).filter { it.isNotEmpty() }
    val display = parts.joinToString(" ") { part ->
        part.replaceFirstChar { it.uppercaseChar() }
    }
    return display.ifEmpty { identifier }
}
