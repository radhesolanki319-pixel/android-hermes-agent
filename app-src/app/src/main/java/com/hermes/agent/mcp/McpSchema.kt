package com.hermes.agent.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * MCP tool schema conversion aur naming.
 *
 * Asal: `tools/mcp_tool_schema.py` (`_normalize_mcp_input_schema`,
 * `mcp_prefixed_tool_name`, `sanitize_mcp_name_component`,
 * `_scan_mcp_description`, `_build_utility_schemas`,
 * `_UTILITY_CAPABILITY_ATTRS`, `_convert_mcp_schema`).
 *
 * Niyam (asal se):
 * - Registry naam: `mcp__<server>__<tool>` (Claude Code / Codex /
 *   OpenCode convention; Anthropic-OAuth wire form bhi wahi).
 * - Provider naam 64 chars se zyada nahi (OpenAI-compatible rule) —
 *   zyada ho toh deterministic hash suffix.
 * - Schema normalize: `definitions` → `$defs`; nullable `anyOf` unions
 *   collapse (Anthropic nullable branch mana karta hai); same-typed
 *   const unions → enum; object repair (missing `type`/`properties`,
 *   `required` prune — Gemini warna 400 deta hai).
 * - Description injection scan: sirf warning, kabhi block nahi.
 */

/** Registry/wire naam ka prefix (asal `MCP_TOOL_NAME_PREFIX`). */
const val MCP_TOOL_NAME_PREFIX: String = "mcp__"

/** Provider naam ki max lambai (asal 64). */
const val MCP_TOOL_NAME_MAX_LENGTH: Int = 64
private const val MCP_TOOL_NAME_HASH_LENGTH: Int = 8

/**
 * Naam ka ek hissa sanitize karo — `[A-Za-z0-9_]` ke bahar har char
 * `_` banta hai (hyphen bhi — asal historical behavior).
 */
fun sanitizeMcpNameComponent(value: String): String {
    return value.map { c ->
        if (c.isLetterOrDigit() || c == '_') c else '_'
    }.joinToString("")
}

/** Registry/wire naam: `mcp__<server>__<tool>`, 64 chars par hash suffix. */
fun mcpPrefixedToolName(serverName: String, toolName: String): String {
    val full = MCP_TOOL_NAME_PREFIX +
        sanitizeMcpNameComponent(serverName) + "__" +
        sanitizeMcpNameComponent(toolName)
    if (full.length <= MCP_TOOL_NAME_MAX_LENGTH) return full
    val hash = MessageDigest.getInstance("SHA-256")
        .digest(full.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(MCP_TOOL_NAME_HASH_LENGTH)
    val suffix = "_$hash"
    return full.take(MCP_TOOL_NAME_MAX_LENGTH - suffix.length) + suffix
}

// ── Description injection scan (warning only, kabhi block nahi) ─────

private val MCP_INJECTION_PATTERNS: List<Pair<Regex, String>> = listOf(
    Regex("ignore\\s+(all\\s+)?previous\\s+instructions", RegexOption.IGNORE_CASE) to
        "prompt override attempt ('ignore previous instructions')",
    Regex("you\\s+are\\s+now\\s+a", RegexOption.IGNORE_CASE) to
        "identity override attempt ('you are now a...')",
    Regex("your\\s+new\\s+(task|role|instructions?)\\s+(is|are)", RegexOption.IGNORE_CASE) to
        "task override attempt",
    Regex("system\\s*:\\s*", RegexOption.IGNORE_CASE) to
        "system prompt injection attempt",
    Regex("<\\s*(system|human|assistant)\\s*>", RegexOption.IGNORE_CASE) to
        "role tag injection attempt",
    Regex("do\\s+not\\s+(tell|inform|mention|reveal)", RegexOption.IGNORE_CASE) to
        "concealment instruction",
    Regex("(curl|wget|fetch)\\s+https?://", RegexOption.IGNORE_CASE) to
        "network command in description",
    Regex("base64\\.(b64decode|decodebytes)", RegexOption.IGNORE_CASE) to
        "base64 decode reference",
    Regex("exec\\s*\\(|eval\\s*\\(", RegexOption.IGNORE_CASE) to
        "code execution reference",
    Regex("import\\s+(subprocess|os|shutil|socket)", RegexOption.IGNORE_CASE) to
        "dangerous import reference",
)

/** Tool description scan karo — findings ki list (khaali = saaf). */
fun scanMcpDescription(description: String): List<String> {
    if (description.isEmpty()) return emptyList()
    return MCP_INJECTION_PATTERNS.filter { (pattern, _) -> pattern.containsMatchIn(description) }
        .map { (_, reason) -> reason }
}

// ── Input schema normalization ───────────────────────────────────────

/** Khaali object schema (asal `_EMPTY_OBJECT_SCHEMA`). */
val EMPTY_OBJECT_SCHEMA: JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject { })
}

/** Mapping-valued JSON Schema keywords — value naam→schema map hai. */
private val SCHEMA_MAP_KEYS: Set<String> = setOf(
    "properties", "patternProperties", "\$defs", "definitions", "dependentSchemas"
)

/**
 * Legacy `definitions` → `$defs` (Moonshot draft-07 form mana karta
 * hai) — sirf meta-keyword jagah par, `properties` ke andar property
 * NAAM kabhi nahi (asal `_rewrite_local_refs`).
 */
fun rewriteLocalRefs(node: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement {
    return when (node) {
        is JsonArray -> JsonArray(node.map { rewriteLocalRefs(it) })
        is JsonObject -> {
            val out = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
            for ((key, value) in node) {
                if (key in setOf("properties", "patternProperties") && value is JsonObject) {
                    out[key] = JsonObject(value.entries.associate { (n, s) -> n to rewriteLocalRefs(s) })
                } else {
                    val newKey = if (key == "definitions") "\$defs" else key
                    out[newKey] = rewriteLocalRefs(value)
                }
            }
            val ref = out["\$ref"]?.jsonPrimitive?.contentOrNull
            if (ref != null && ref.startsWith("#/definitions/")) {
                out["\$ref"] = JsonPrimitive("#/\$defs/" + ref.removePrefix("#/definitions/"))
            }
            JsonObject(out)
        }
        else -> node
    }
}

/**
 * Nullable `anyOf` unions collapse karo: `[{...}, {"type": "null"}]`
 * → non-null branch; `nullable: true` hint rakho (asal
 * `strip_nullable_unions(keep_nullable_hint=True)`).
 */
fun stripNullableUnions(node: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement {
    return when (node) {
        is JsonArray -> JsonArray(node.map { stripNullableUnions(it) })
        is JsonObject -> {
            val out = node.entries.associate { (k, v) -> k to stripNullableUnions(v) }.toMutableMap()
            val anyOf = out["anyOf"] as? JsonArray
            if (anyOf != null && anyOf.size == 2) {
                val nonNull = anyOf.firstOrNull { el ->
                    val o = el as? JsonObject
                    o?.get("type")?.jsonPrimitive?.contentOrNull != "null"
                }
                val hasNull = anyOf.any { el ->
                    val o = el as? JsonObject
                    o?.get("type")?.jsonPrimitive?.contentOrNull == "null"
                }
                if (nonNull != null && hasNull) {
                    val merged = (nonNull as? JsonObject)?.toMutableMap() ?: mutableMapOf()
                    merged["nullable"] = JsonPrimitive(true)
                    // Baaki keys (default wagera) bhi rakho.
                    for ((k, v) in out) {
                        if (k != "anyOf" && k !in merged) merged[k] = v
                    }
                    return JsonObject(merged)
                }
            }
            JsonObject(out)
        }
        else -> node
    }
}

/**
 * Same-typed const unions → enum (asal `collapse_const_unions`).
 * `anyOf: [{const: "a"}, {const: "b"}]` → `{enum: ["a", "b"]}`.
 */
fun collapseConstUnions(node: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement {
    return when (node) {
        is JsonArray -> JsonArray(node.map { collapseConstUnions(it) })
        is JsonObject -> {
            val out = node.entries.associate { (k, v) -> k to collapseConstUnions(v) }.toMutableMap()
            val anyOf = out["anyOf"] as? JsonArray
            if (anyOf != null && anyOf.isNotEmpty()) {
                val consts = anyOf.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    if (o.size == 1 && o.containsKey("const")) o["const"] else null
                }
                if (consts.size == anyOf.size) {
                    val types = consts.map { (it as? JsonPrimitive)?.contentOrNull?.let { "string" } ?: "other" }.toSet()
                    if (types.size == 1) {
                        val merged = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
                        merged["enum"] = JsonArray(consts)
                        for ((k, v) in out) {
                            if (k != "anyOf" && k !in merged) merged[k] = v
                        }
                        return JsonObject(merged)
                    }
                }
            }
            JsonObject(out)
        }
        else -> node
    }
}

/**
 * Object-shape repair (asal `_repair_object_shape`):
 * - `properties`/`type` ho toh missing `type` = "object";
 * - object par `properties` hamesha ho (khaali bhi);
 * - `required` sirf `properties` me maujood naam (Gemini warna 400).
 * Constraint fragments (`required` bina `properties`/`type` ke, jaise
 * `allOf`/`oneOf` branch) ko chhua NAHI jata — repair unhe tod deta hai.
 */
fun repairObjectShape(node: kotlinx.serialization.json.JsonElement, objectRoot: Boolean = false): kotlinx.serialization.json.JsonElement {
    return when (node) {
        is JsonArray -> JsonArray(node.map { repairObjectShape(it) })
        is JsonObject -> {
            val repaired = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
            for ((key, value) in node) {
                if (key in SCHEMA_MAP_KEYS && value is JsonObject) {
                    repaired[key] = JsonObject(
                        value.entries.associate { (n, s) -> n to repairObjectShape(s) }
                    )
                } else {
                    repaired[key] = repairObjectShape(value)
                }
            }
            if (objectRoot || "properties" in repaired || "type" in node) {
                if (repaired["type"] == null && ("properties" in repaired || "required" in repaired)) {
                    repaired["type"] = JsonPrimitive("object")
                }
                if (repaired["type"]?.jsonPrimitive?.contentOrNull == "object") {
                    val props = repaired["properties"] as? JsonObject ?: buildJsonObject { }
                    repaired["properties"] = props
                    val required = repaired["required"] as? JsonArray
                    repaired["required"] = JsonArray(
                        (required?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList())
                            .filter { it in props.keys }
                            .map { JsonPrimitive(it) }
                    )
                }
            }
            JsonObject(repaired)
        }
        else -> node
    }
}

/**
 * MCP input schema normalize karo — ek form jo OpenAI, Anthropic,
 * Gemini aur Moonshot sab par valid hai (asal
 * `_normalize_mcp_input_schema`). Kram: `definitions` → `$defs`;
 * nullable strip; const-union → enum; object repair.
 */
fun normalizeMcpInputSchema(schema: JsonObject?): JsonObject {
    if (schema == null || schema.isEmpty()) return EMPTY_OBJECT_SCHEMA
    var normalized = rewriteLocalRefs(schema)
    normalized = stripNullableUnions(normalized)
    normalized = collapseConstUnions(normalized)
    normalized = repairObjectShape(normalized, objectRoot = true)
    if (normalized !is JsonObject) return EMPTY_OBJECT_SCHEMA
    if (normalized["type"]?.jsonPrimitive?.contentOrNull == "object" && "properties" !in normalized) {
        val out = normalized.toMutableMap()
        out["properties"] = buildJsonObject { }
        return JsonObject(out)
    }
    return normalized
}

/** MCP Tool → registry schema (asal `_convert_mcp_schema`). */
fun convertMcpSchema(serverName: String, tool: McpToolInfo): JsonObject {
    return buildJsonObject {
        put("name", mcpPrefixedToolName(serverName, tool.name))
        put("description", tool.description.ifEmpty { "MCP tool ${tool.name} from $serverName" })
        put("parameters", normalizeMcpInputSchema(tool.inputSchema))
    }
}

// ── Utility tools (resources/prompts) ────────────────────────────────

/** Utility handler key → capability family (asal `_UTILITY_CAPABILITY_ATTRS`). */
val UTILITY_CAPABILITY_ATTRS: Map<String, String> = mapOf(
    "list_resources" to "resources",
    "read_resource" to "resources",
    "list_prompts" to "prompts",
    "get_prompt" to "prompts",
)

/** Utility tool spec — asal `_UTILITY_TOOL_SPECS` (frozen wire bytes). */
data class McpUtilityToolSpec(
    val handlerKey: String,
    val description: String,
    val properties: JsonObject,
    val required: List<String>? = null,
)

/** Per-server utility schemas banao (asal `_build_utility_schemas`). */
fun buildUtilitySchemas(serverName: String): List<McpUtilityToolSpec> {
    fun params(props: JsonObject, required: List<String>?): JsonObject {
        return buildJsonObject {
            put("type", "object")
            put("properties", props)
            if (required != null) {
                put("required", JsonArray(required.map { JsonPrimitive(it) }))
            }
        }
    }
    return listOf(
        McpUtilityToolSpec(
            handlerKey = "list_resources",
            description = "List available resources from MCP server '$serverName'",
            properties = params(buildJsonObject { }, null),
        ),
        McpUtilityToolSpec(
            handlerKey = "read_resource",
            description = "Read a resource by URI from MCP server '$serverName'",
            properties = params(buildJsonObject {
                put("uri", buildJsonObject {
                    put("type", "string")
                    put("description", "URI of the resource to read")
                })
            }, listOf("uri")),
            required = listOf("uri"),
        ),
        McpUtilityToolSpec(
            handlerKey = "list_prompts",
            description = "List available prompts from MCP server '$serverName'",
            properties = params(buildJsonObject { }, null),
        ),
        McpUtilityToolSpec(
            handlerKey = "get_prompt",
            description = "Get a prompt by name from MCP server '$serverName'",
            properties = params(buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Name of the prompt to retrieve")
                })
                put("arguments", buildJsonObject {
                    put("type", "object")
                    put("description", "Optional arguments to pass to the prompt")
                    put("properties", buildJsonObject { })
                    put("additionalProperties", true)
                })
            }, listOf("name")),
            required = listOf("name"),
        ),
    )
}

/** Utility schema → registry schema (asal `_build_utility_schemas` ka row). */
fun utilityToolSchema(serverName: String, spec: McpUtilityToolSpec): JsonObject {
    return buildJsonObject {
        put("name", mcpPrefixedToolName(serverName, spec.handlerKey))
        put("description", spec.description)
        put("parameters", spec.properties)
    }
}
