package com.hermes.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * MCP schema cache — `~/.hermes/mcp-schema-cache/<server>.json`.
 *
 * Asal: `tools/mcp_tool_schema_cache.py` (`_schema_cache_path`,
 * `_schema_cache_fingerprint`, `_load_schema_cache`,
 * `_save_schema_cache`, `_evict_schema_cache`, `load_cached_schema`,
 * `save_cached_schema`, `invalidate_cached_schema`, `cached_schema_exists`).
 *
 * Niyam (asal se):
 * - Fingerprint: config ke meaningful fields ka sha256 (naam, url,
 *   command/args/env, tool filters, resources/prompts flags, trust).
 * - Cache file: `{fingerprint, version, tools: [...], resources, prompts}`.
 * - Write-through: save se pehle fingerprint se compare, alag ho toh
 *   purana cache hatao.
 * - Cache hit hone par bhi tool `kind`/`description`/`tags` server se
 *   refresh hote hain (asal `_load_schema_cache`).
 */

/** Cache format version (asal `_SCHEMA_CACHE_VERSION`). */
const val MCP_SCHEMA_CACHE_VERSION: Int = 1

private val schemaCacheJson = Json { ignoreUnknownKeys = true }

/** Cache entry — ek server ke tools + utility lists. */
data class McpCachedSchema(
    val fingerprint: String,
    val version: Int = MCP_SCHEMA_CACHE_VERSION,
    val tools: List<McpToolInfo> = emptyList(),
    val resources: List<McpResourceInfo> = emptyList(),
    val prompts: List<McpPromptInfo> = emptyList(),
)

/**
 * Config fingerprint — asal `_schema_cache_fingerprint`: naam, url,
 * command, args, env (sorted), tool filters, resources/prompts flags,
 * trust. Badla hua config = naya fingerprint = cache miss.
 */
fun schemaCacheFingerprint(config: McpServerConfig): String {
    val parts = buildString {
        append("name=").append(config.name).append('\n')
        append("url=").append(config.url ?: "").append('\n')
        append("command=").append(config.command ?: "").append('\n')
        append("args=").append(config.args.joinToString(" ")).append('\n')
        append("env=").append(config.env.entries.sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }).append('\n')
        append("cwd=").append(config.cwd ?: "").append('\n')
        append("transport=").append(config.transport ?: "").append('\n')
        append("include=").append(config.toolsInclude?.sorted()?.joinToString(",") ?: "").append('\n')
        append("exclude=").append(config.toolsExclude.sorted().joinToString(",")).append('\n')
        append("resources=").append(config.toolsResources).append('\n')
        append("prompts=").append(config.toolsPrompts).append('\n')
        append("trust=").append(config.trust.name).append('\n')
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(parts.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/** Cache file ka path — asal `~/.hermes/mcp-schema-cache/<server>.json`. */
fun schemaCachePath(cacheDir: String, serverName: String): String {
    return "$cacheDir/${sanitizeMcpNameComponent(serverName)}.json"
}

/** Cache JSON serialize karo. */
fun serializeCachedSchema(cached: McpCachedSchema): JsonObject {
    return kotlinx.serialization.json.buildJsonObject {
        put("fingerprint", cached.fingerprint)
        put("version", cached.version)
        put("tools", kotlinx.serialization.json.JsonArray(
            cached.tools.map { tool ->
                kotlinx.serialization.json.buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("inputSchema", tool.inputSchema)
                    put("readOnlyHint", tool.readOnlyHint)
                }
            }
        ))
        put("resources", kotlinx.serialization.json.JsonArray(
            cached.resources.map { res ->
                kotlinx.serialization.json.buildJsonObject {
                    put("uri", res.uri)
                    put("name", res.name)
                    if (res.description != null) put("description", res.description)
                    if (res.mimeType != null) put("mimeType", res.mimeType)
                }
            }
        ))
        put("prompts", kotlinx.serialization.json.JsonArray(
            cached.prompts.map { prompt ->
                kotlinx.serialization.json.buildJsonObject {
                    put("name", prompt.name)
                    if (prompt.description != null) put("description", prompt.description)
                    put("arguments", kotlinx.serialization.json.JsonArray(
                        prompt.arguments.map { arg ->
                            kotlinx.serialization.json.buildJsonObject {
                                put("name", arg.name)
                                if (arg.description != null) put("description", arg.description)
                                put("required", arg.required)
                            }
                        }
                    ))
                }
            }
        ))
    }
}

/** Cache JSON parse karo — fingerprint/version galat ho toh null. */
fun parseCachedSchema(json: JsonObject, expectedFingerprint: String): McpCachedSchema? {
    val fingerprint = json["fingerprint"]?.let {
        try { it.toString().trim('"') } catch (e: Exception) { null }
    } ?: return null
    if (fingerprint != expectedFingerprint) return null
    val version = json["version"]?.let {
        try { it.toString().toInt() } catch (e: Exception) { 0 }
    } ?: 0
    if (version != MCP_SCHEMA_CACHE_VERSION) return null
    val tools = (json["tools"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
        try {
            val obj = el.jsonObject
            val name = obj["name"]?.let { it.toString().trim('"') } ?: return@mapNotNull null
            val desc = obj["description"]?.let { it.toString().trim('"') } ?: ""
            val inputSchema = (obj["inputSchema"] as? JsonObject) ?: EMPTY_OBJECT_SCHEMA
            val readOnlyHint = obj["readOnlyHint"]?.let {
                it.toString().trim('"').toBooleanStrictOrNull()
            } ?: false
            McpToolInfo(name = name, description = desc, inputSchema = inputSchema, readOnlyHint = readOnlyHint)
        } catch (e: Exception) {
            null
        }
    } ?: emptyList()
    val resources = (json["resources"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
        try {
            val obj = el.jsonObject
            val uri = obj["uri"]?.let { it.toString().trim('"') } ?: return@mapNotNull null
            val name = obj["name"]?.let { it.toString().trim('"') } ?: uri
            McpResourceInfo(uri = uri, name = name)
        } catch (e: Exception) {
            null
        }
    } ?: emptyList()
    val prompts = (json["prompts"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
        try {
            val obj = el.jsonObject
            val name = obj["name"]?.let { it.toString().trim('"') } ?: return@mapNotNull null
            McpPromptInfo(name = name)
        } catch (e: Exception) {
            null
        }
    } ?: emptyList()
    return McpCachedSchema(
        fingerprint = fingerprint,
        version = version,
        tools = tools,
        resources = resources,
        prompts = prompts,
    )
}

/**
 * Schema cache seam — file IO caller (gateway) karta hai; yeh sirf
 * fingerprint + serialize/parse deta hai. Asal `_load_schema_cache` /
 * `_save_schema_cache` ka logic.
 */
class McpSchemaCache(
    private val cacheDir: String,
    private val readFile: (String) -> String?,
    private val writeFile: (String, String) -> Unit,
    private val deleteFile: (String) -> Unit,
) {
    /** Cache load karo — fingerprint match na ho toh null (evict bhi). */
    fun load(config: McpServerConfig): McpCachedSchema? {
        val path = schemaCachePath(cacheDir, config.name)
        val raw = readFile(path) ?: return null
        val json = try {
            schemaCacheJson.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            deleteFile(path)
            return null
        }
        val fingerprint = schemaCacheFingerprint(config)
        val parsed = parseCachedSchema(json, fingerprint)
        if (parsed == null) deleteFile(path)
        return parsed
    }

    /** Cache save karo — write-through (asal `_save_schema_cache`). */
    fun save(config: McpServerConfig, cached: McpCachedSchema) {
        val path = schemaCachePath(cacheDir, config.name)
        val toSave = cached.copy(fingerprint = schemaCacheFingerprint(config))
        val json = schemaCacheJson.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            serializeCachedSchema(toSave),
        )
        writeFile(path, json)
    }

    /** Cache hatao (asal `_evict_schema_cache`). */
    fun evict(serverName: String) {
        deleteFile(schemaCachePath(cacheDir, serverName))
    }

    /** Cache file hai? (asal `cached_schema_exists`). */
    fun exists(serverName: String): Boolean {
        return readFile(schemaCachePath(cacheDir, serverName)) != null
    }
}
