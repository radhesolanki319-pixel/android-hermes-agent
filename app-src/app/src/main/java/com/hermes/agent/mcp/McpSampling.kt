package com.hermes.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * MCP sampling + elicitation — server se model call / user input maangna.
 *
 * Asal: `tools/mcp_tool_sampling.py` (`_sampling_allowed`,
 * `_sampling_enabled`, `_sampling_mode`, `_sampling_model`,
 * `_sampling_max_tokens`, `_sampling_default_provider`,
 * `_build_sampling_params`, `_run_sampling`, `_sample_with_provider`,
 * `_sampling_result_to_mcp`, `_elicitation_allowed`,
 * `_elicitation_enabled`, `_elicitation_mode`, `_elicitation_timeout`,
 * `_run_elicitation`, `_elicitation_to_mcp`) +
 * `tools/mcp_tool_scope.py` (`_sampling_scope_allows`,
 * `_elicitation_scope_allows`, `_scope_allows_server`).
 *
 * Niyam (asal se):
 * - Sampling: server `sampling/createMessage` bhejta hai → client apne
 *   provider se model call karta hai → `sampling/message` result.
 *   Default mode `deny` — config me `sampling: {mode: allow}` ho toh hi.
 * - Elicitation: server `elicitation/create` bhejta hai → client user se
 *   input maangta hai (form) → `elicitation/create` result.
 *   Default mode `deny` — config me `elicitation: {mode: allow}` ho toh hi.
 * - Scope: `sampling.scope` / `elicitation.scope` — `all` ya server naam
 *   ki list; default `all` (asal `_scope_allows_server`).
 * - `maxTokens` default 1024; `model` hint config se ya default provider.
 * - Sampling result: `content` (text) + `model` + `stopReason`.
 */

private val samplingJson = Json { ignoreUnknownKeys = true }

/** Sampling mode — asal `deny` default. */
enum class McpSamplingMode { ALLOW, DENY }

fun parseSamplingMode(raw: String?): McpSamplingMode {
    return when (raw?.trim()?.lowercase()) {
        "allow" -> McpSamplingMode.ALLOW
        else -> McpSamplingMode.DENY
    }
}

/** Sampling config — `mcp_servers.<name>.sampling:` block. */
data class McpSamplingConfig(
    val mode: McpSamplingMode = McpSamplingMode.DENY,
    val model: String? = null,
    val maxTokens: Int = 1024,
    val defaultProvider: String? = null,
    val scope: List<String> = listOf("all"),
    val systemPrompt: String? = null,
    val temperature: Double? = null,
) {
    val enabled: Boolean get() = mode == McpSamplingMode.ALLOW
}

fun parseSamplingConfig(raw: JsonObject?): McpSamplingConfig {
    if (raw == null) return McpSamplingConfig()
    fun str(key: String): String? = raw[key]?.jsonPrimitive?.contentOrNull
    val scopeRaw = raw["scope"]
    val scope = when (scopeRaw) {
        is JsonArray -> scopeRaw.mapNotNull { it.jsonPrimitive.contentOrNull }
        is JsonPrimitive -> listOfNotNull(scopeRaw.contentOrNull)
        else -> listOf("all")
    }
    return McpSamplingConfig(
        mode = parseSamplingMode(str("mode")),
        model = str("model"),
        maxTokens = str("max_tokens")?.toIntOrNull() ?: 1024,
        defaultProvider = str("default_provider"),
        scope = scope.ifEmpty { listOf("all") },
        systemPrompt = str("system_prompt"),
        temperature = str("temperature")?.toDoubleOrNull(),
    )
}

/** Elicitation config — `mcp_servers.<name>.elicitation:` block. */
data class McpElicitationConfig(
    val mode: McpSamplingMode = McpSamplingMode.DENY,
    val timeoutSeconds: Double = 300.0,
    val scope: List<String> = listOf("all"),
) {
    val enabled: Boolean get() = mode == McpSamplingMode.ALLOW
}

fun parseElicitationConfig(raw: JsonObject?): McpElicitationConfig {
    if (raw == null) return McpElicitationConfig()
    fun str(key: String): String? = raw[key]?.jsonPrimitive?.contentOrNull
    val scopeRaw = raw["scope"]
    val scope = when (scopeRaw) {
        is JsonArray -> scopeRaw.mapNotNull { it.jsonPrimitive.contentOrNull }
        is JsonPrimitive -> listOfNotNull(scopeRaw.contentOrNull)
        else -> listOf("all")
    }
    return McpElicitationConfig(
        mode = parseSamplingMode(str("mode")),
        timeoutSeconds = str("timeout")?.toDoubleOrNull() ?: 300.0,
        scope = scope.ifEmpty { listOf("all") },
    )
}

/**
 * Scope check — asal `_scope_allows_server`: `all` ya server naam list
 * me ho toh allow; khaali list = deny.
 */
fun scopeAllowsServer(scope: List<String>, serverName: String): Boolean {
    if (scope.isEmpty()) return false
    if ("all" in scope) return true
    return serverName in scope
}

/** Sampling request — server se aaya `sampling/createMessage` params. */
data class McpSamplingRequest(
    val messages: List<JsonObject>,
    val modelPreferences: JsonObject?,
    val systemPrompt: String?,
    val maxTokens: Int,
    val temperature: Double?,
    val includeContext: String?,
    val stopSequences: List<String>,
)

/** `sampling/createMessage` params parse karo. */
fun parseSamplingRequest(params: JsonObject): McpSamplingRequest {
    val messages = (params["messages"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject } ?: emptyList()
    val stopSequences = (params["stopSequences"] as? JsonArray)
        ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
    return McpSamplingRequest(
        messages = messages,
        modelPreferences = params["modelPreferences"] as? JsonObject,
        systemPrompt = params["systemPrompt"]?.jsonPrimitive?.contentOrNull,
        maxTokens = params["maxTokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1024,
        temperature = params["temperature"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull(),
        includeContext = params["includeContext"]?.jsonPrimitive?.contentOrNull,
        stopSequences = stopSequences,
    )
}

/** Sampling result — provider se mila text → MCP `sampling/message`. */
data class McpSamplingResult(
    val role: String = "assistant",
    val contentText: String,
    val model: String,
    val stopReason: String? = null,
)

/** Sampling result → MCP result JSON (asal `_sampling_result_to_mcp`). */
fun samplingResultToMcp(result: McpSamplingResult): JsonObject {
    return buildJsonObject {
        put("role", result.role)
        put("content", buildJsonObject {
            put("type", "text")
            put("text", result.contentText)
        })
        put("model", result.model)
        if (result.stopReason != null) put("stopReason", result.stopReason)
    }
}

/**
 * Model call seam — asal `_sample_with_provider`: client apne provider
 * se model call karta hai. Gateway is seam ko HermesAgent se jodta hai.
 */
interface McpSamplingProvider {
    /** Model call karo → text + model naam + stop reason. */
    suspend fun sample(
        messages: List<JsonObject>,
        systemPrompt: String?,
        model: String?,
        maxTokens: Int,
        temperature: Double?,
        stopSequences: List<String>,
    ): McpSamplingResult
}

/**
 * Sampling request handle karo — asal `_run_sampling`:
 * deny ho toh JSON-RPC error; allow ho toh provider se sample karo.
 */
suspend fun runSampling(
    serverName: String,
    config: McpSamplingConfig,
    request: McpSamplingRequest,
    provider: McpSamplingProvider?,
): JsonObject {
    if (!config.enabled || !scopeAllowsServer(config.scope, serverName)) {
        return buildJsonObject {
            put("error", buildJsonObject {
                put("code", JSONRPC_METHOD_NOT_FOUND)
                put("message", "Sampling is not enabled for MCP server '$serverName'")
            })
        }
    }
    if (provider == null) {
        return buildJsonObject {
            put("error", buildJsonObject {
                put("code", JSONRPC_INTERNAL_ERROR)
                put("message", "No sampling provider available")
            })
        }
    }
    val model = request.modelPreferences
        ?.get("hints")?.let { (it as? JsonArray)?.firstOrNull() as? JsonObject }
        ?.get("name")?.jsonPrimitive?.contentOrNull
        ?: config.model
    val result = provider.sample(
        messages = request.messages,
        systemPrompt = request.systemPrompt ?: config.systemPrompt,
        model = model,
        maxTokens = request.maxTokens.coerceAtLeast(1),
        temperature = request.temperature ?: config.temperature,
        stopSequences = request.stopSequences,
    )
    return samplingResultToMcp(result)
}

// ── Elicitation ──────────────────────────────────────────────────────

/** Elicitation request — server se aaya `elicitation/create` params. */
data class McpElicitationRequest(
    val message: String,
    val requestedSchema: JsonObject,
)

/** `elicitation/create` params parse karo. */
fun parseElicitationRequest(params: JsonObject): McpElicitationRequest {
    return McpElicitationRequest(
        message = params["message"]?.jsonPrimitive?.contentOrNull ?: "",
        requestedSchema = (params["requestedSchema"] as? JsonObject) ?: buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { })
        },
    )
}

/** Elicitation result — user ne kya diya. */
data class McpElicitationResult(
    /** `accept` / `decline` / `cancel`. */
    val action: String,
    val content: JsonObject?,
)

/** Elicitation result → MCP result JSON (asal `_elicitation_to_mcp`). */
fun elicitationResultToMcp(result: McpElicitationResult): JsonObject {
    return buildJsonObject {
        put("action", result.action)
        if (result.content != null) put("content", result.content)
    }
}

/**
 * User-input seam — asal `_run_elicitation`: gateway user ko form
 * dikhata hai (chat me approval jaisa). Timeout par `cancel`.
 */
interface McpElicitationProvider {
    /** User se input maango → action + content (timeout par cancel). */
    suspend fun elicit(
        serverName: String,
        request: McpElicitationRequest,
        timeoutSeconds: Double,
    ): McpElicitationResult
}

/**
 * Elicitation request handle karo — asal `_run_elicitation`:
 * deny ho toh error; allow ho toh provider se user input lo.
 */
suspend fun runElicitation(
    serverName: String,
    config: McpElicitationConfig,
    request: McpElicitationRequest,
    provider: McpElicitationProvider?,
): JsonObject {
    if (!config.enabled || !scopeAllowsServer(config.scope, serverName)) {
        return buildJsonObject {
            put("error", buildJsonObject {
                put("code", JSONRPC_METHOD_NOT_FOUND)
                put("message", "Elicitation is not enabled for MCP server '$serverName'")
            })
        }
    }
    if (provider == null) {
        return buildJsonObject {
            put("error", buildJsonObject {
                put("code", JSONRPC_INTERNAL_ERROR)
                put("message", "No elicitation provider available")
            })
        }
    }
    val result = provider.elicit(serverName, request, config.timeoutSeconds)
    return elicitationResultToMcp(result)
}
