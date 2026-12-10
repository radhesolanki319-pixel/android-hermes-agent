package com.hermes.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * MCP wire protocol — JSON-RPC 2.0 + Model Context Protocol.
 *
 * Asal: `tools/mcp_tool.py` (SDK loader, `LATEST_PROTOCOL_VERSION`),
 * `tools/mcp_tool_transport.py` (handshake negotiation) aur MCP spec
 * (2025-03-26 handshake era; 2026-07-28 stateless era, `server/discover`).
 *
 * Android par koi Python `mcp` SDK nahi hai — yeh file wire format
 * khud banati/padhti hai (OkHttp ke upar, [McpTransport]).
 *
 * Protocol versions:
 * - [LATEST_PROTOCOL_VERSION] — handshake era ki nayi revision.
 * - [LATEST_HANDSHAKE_VERSION] — `initialize()` jo bolta hai; 2026-07-28
 *   se handshake per-request envelope me hai, isliye header isi se
 *   seed hota hai (asal `_ensure_mcp_sdk` waisa hi karta hai).
 * - [STATELESS_PROTOCOL_VERSION] — stateless server ka version.
 */

/** Handshake era ki nayi revision (asal fallback, SDK bina bhi). */
const val LATEST_PROTOCOL_VERSION: String = "2025-03-26"

/** `initialize()` ki boli — header isi se seed hota hai. */
const val LATEST_HANDSHAKE_VERSION: String = LATEST_PROTOCOL_VERSION

/** Stateless (2026-07-28) era ka version. */
const val STATELESS_PROTOCOL_VERSION: String = "2026-07-28"

/** JSON-RPC 2.0 "method not found" (asal `_JSONRPC_METHOD_NOT_FOUND`). */
const val JSONRPC_METHOD_NOT_FOUND: Int = -32601

/** Session header — Streamable HTTP `Mcp-Session-Id` (asal `_SESSION_ID_HEADER`). */
const val MCP_SESSION_ID_HEADER: String = "Mcp-Session-Id"

/** Response headers se session id nikalo (case-insensitive). */
fun extractSessionIdFromHeaders(headers: Map<String, List<String>>): String? {
    return headers.entries.firstOrNull {
        it.key.equals(MCP_SESSION_ID_HEADER, ignoreCase = true)
    }?.value?.firstOrNull()
}

/** SSE event ya response body se session id nikalo (`sessionId` field). */
fun extractSessionIdFromBody(body: String): String? {
    return try {
        val obj = mcpJsonLenient.parseToJsonElement(body) as? JsonObject ?: return null
        obj["sessionId"]?.jsonPrimitive?.contentOrNull
    } catch (e: Exception) {
        null
    }
}

/** Stateless server legacy `initialize` ko is code se mana karta hai. */
const val JSONRPC_UNSUPPORTED_PROTOCOL_VERSION: Int = -32022

/** JSON-RPC error codes (spec). */
const val JSONRPC_PARSE_ERROR: Int = -32700
const val JSONRPC_INVALID_REQUEST: Int = -32600
const val JSONRPC_INVALID_PARAMS: Int = -32602
const val JSONRPC_INTERNAL_ERROR: Int = -32603

/** `tools/list` pagination cap — hamesha-cursor ghumne se rok (asal 50 pages). */
const val MCP_LIST_MAX_PAGES: Int = 50

/** Handshake negotiation mode — asal `protocol` config key. */
enum class McpProtocolMode {
    /** Legacy pehle, modern signal par discover (asal default). */
    AUTO,

    /** Discover pehle, ek legacy retry. */
    STATELESS,

    /** Sirf legacy handshake. */
    LEGACY,
}

fun parseProtocolMode(raw: String?): McpProtocolMode = when (raw?.trim()?.lowercase()) {
    "stateless", "modern", "2026-07-28" -> McpProtocolMode.STATELESS
    "legacy", "handshake" -> McpProtocolMode.LEGACY
    else -> McpProtocolMode.AUTO
}

/** MCP client ki pehchan (asal `ClientInfo`: name hermes-agent). */
data class McpClientInfo(val name: String = "hermes-agent", val version: String = "0.1.0")

/** Server ki capabilities — `InitializeResult.capabilities` ka projection. */
data class McpServerCapabilities(
    val tools: Boolean = false,
    val resources: Boolean = false,
    val prompts: Boolean = false,
    val logging: Boolean = false,
    val sampling: Boolean = false,
    val elicitation: Boolean = false,
) {
    companion object {
        /** Capabilities object nahi mila — legacy fallback: sab mana jata hai. */
        val UNKNOWN: McpServerCapabilities? = null
    }
}

/** `initialize` ka natija — asal `InitializeResult` ka projection. */
data class McpInitializeResult(
    val protocolVersion: String,
    val capabilities: McpServerCapabilities?,
    val serverName: String = "",
    val serverVersion: String = "",
    val instructions: String? = null,
)

/** MCP tool (asal `mcp.types.Tool` ka projection). */
data class McpToolInfo(
    val name: String,
    val description: String = "",
    val inputSchema: JsonObject = buildJsonObject { },
    /** `annotations.readOnlyHint` — sirf exact `true` hi read-only hai. */
    val readOnlyHint: Boolean = false,
)

/** MCP resource (asal `mcp.types.Resource`). */
data class McpResourceInfo(
    val uri: String,
    val name: String = "",
    val description: String? = null,
    val mimeType: String? = null,
)

/** MCP prompt (asal `mcp.types.Prompt`). */
data class McpPromptInfo(
    val name: String,
    val description: String? = null,
    val arguments: List<McpPromptArgument> = emptyList(),
)

data class McpPromptArgument(
    val name: String,
    val description: String? = null,
    val required: Boolean = false,
)

/** MCP content block — `CallToolResult.content` ke roop. */
sealed class McpContentBlock {
    data class Text(val text: String) : McpContentBlock()
    data class Image(val data: String, val mimeType: String) : McpContentBlock()
    data class Audio(val data: String, val mimeType: String) : McpContentBlock()
    data class ResourceLink(val uri: String, val name: String = "", val mimeType: String = "") : McpContentBlock()
    data class EmbeddedResource(val uri: String, val text: String? = null, val blob: String? = null, val mimeType: String = "") : McpContentBlock()
    /** Naam se pehchana na ja sake — drop notice ke liye type rakho. */
    data class Unknown(val type: String, val mimeType: String? = null, val uri: String? = null, val size: Int? = null, val name: String? = null) : McpContentBlock()
}

/** `tools/call` ka natija (asal `CallToolResult` ka projection). */
data class McpCallToolResult(
    val content: List<McpContentBlock> = emptyList(),
    val structuredContent: JsonElement? = null,
    val isError: Boolean = false,
    val meta: JsonObject? = null,
)

/** Ek JSON-RPC request — wire par bhejne ke liye. */
data class McpJsonRpcRequest(
    val id: JsonElement,
    val method: String,
    val params: JsonObject? = null,
)

/** Ek JSON-RPC response — wire se padhne ke liye. */
data class McpJsonRpcResponse(
    val id: JsonElement?,
    val result: JsonElement?,
    val errorCode: Int?,
    val errorMessage: String?,
    val errorData: JsonElement?,
) {
    val isError: Boolean get() = errorCode != null
}

private val mcpJsonLenient = Json { ignoreUnknownKeys = true }

/** JSON-RPC request banao (asal SDK `send_request` ka wire roop). */
fun mcpBuildRequest(id: JsonElement, method: String, params: JsonObject? = null): String {
    val obj = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        if (params != null) put("params", params)
    }
    return mcpJsonLenient.encodeToString(JsonElement.serializer(), obj)
}

/** JSON-RPC notification banao (id nahi — asal `send_notification`). */
fun mcpBuildNotification(method: String, params: JsonObject? = null): String {
    val obj = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        if (params != null) put("params", params)
    }
    return mcpJsonLenient.encodeToString(JsonElement.serializer(), obj)
}

/** Wire JSON ko [McpJsonRpcResponse] me badlo; kharab JSON par null. */
fun mcpParseResponse(raw: String): McpJsonRpcResponse? {
    val el = try {
        mcpJsonLenient.parseToJsonElement(raw)
    } catch (e: Exception) {
        return null
    }
    val obj = el as? JsonObject ?: return null
    val errorObj = obj["error"] as? JsonObject
    return McpJsonRpcResponse(
        id = obj["id"],
        result = obj["result"],
        errorCode = errorObj?.get("code")?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
        errorMessage = errorObj?.get("message")?.jsonPrimitive?.contentOrNull,
        errorData = errorObj?.get("data"),
    )
}

/** Wire JSON ko request/notification me badlo; kharab JSON par null. */
fun mcpParseRequest(raw: String): McpJsonRpcRequest? {
    val el = try {
        mcpJsonLenient.parseToJsonElement(raw)
    } catch (e: Exception) {
        return null
    }
    val obj = el as? JsonObject ?: return null
    val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return null
    return McpJsonRpcRequest(
        id = obj["id"] ?: JsonNull,
        method = method,
        params = obj["params"] as? JsonObject,
    )
}

/** JSON-RPC success response banao (server side). */
fun mcpBuildResult(id: JsonElement?, result: JsonElement): String {
    val obj = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        put("result", result)
    }
    return mcpJsonLenient.encodeToString(JsonElement.serializer(), obj)
}

/** JSON-RPC error response banao (server side). */
fun mcpBuildError(id: JsonElement?, code: Int, message: String, data: JsonElement? = null): String {
    val obj = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
            if (data != null) put("data", data)
        })
    }
    return mcpJsonLenient.encodeToString(JsonElement.serializer(), obj)
}

/**
 * `initialize` params banao (asal SDK handshake body).
 * `protocolVersion` wahi jo client offer karta hai.
 */
fun mcpInitializeParams(protocolVersion: String, clientInfo: McpClientInfo, sampling: Boolean, elicitation: Boolean): JsonObject {
    return buildJsonObject {
        put("protocolVersion", protocolVersion)
        put("capabilities", buildJsonObject {
            if (sampling) put("sampling", buildJsonObject { })
            if (elicitation) put("elicitation", buildJsonObject { })
        })
        put("clientInfo", buildJsonObject {
            put("name", clientInfo.name)
            put("version", clientInfo.version)
        })
    }
}

/** `InitializeResult` wire JSON se padho. */
fun mcpParseInitializeResult(result: JsonElement?): McpInitializeResult? {
    val obj = result as? JsonObject ?: return null
    val capsObj = obj["capabilities"] as? JsonObject
    val caps = if (capsObj == null) {
        null
    } else {
        McpServerCapabilities(
            tools = capsObj["tools"] != null,
            resources = capsObj["resources"] != null,
            prompts = capsObj["prompts"] != null,
            logging = capsObj["logging"] != null,
            sampling = capsObj["sampling"] != null,
            elicitation = capsObj["elicitation"] != null,
        )
    }
    val info = obj["serverInfo"] as? JsonObject
    return McpInitializeResult(
        protocolVersion = obj["protocolVersion"]?.jsonPrimitive?.contentOrNull ?: "",
        capabilities = caps,
        serverName = info?.get("name")?.jsonPrimitive?.contentOrNull ?: "",
        serverVersion = info?.get("version")?.jsonPrimitive?.contentOrNull ?: "",
        instructions = obj["instructions"]?.jsonPrimitive?.contentOrNull,
    )
}

/** `tools/list` result se tools padho (snake_case + camelCase dono). */
fun mcpParseTools(result: JsonElement?): List<McpToolInfo> {
    val obj = result as? JsonObject ?: return emptyList()
    val arr = obj["tools"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val t = el as? JsonObject ?: return@mapNotNull null
        val name = t["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val annotations = t["annotations"] as? JsonObject
        val hint = annotations?.get("readOnlyHint") ?: annotations?.get("read_only_hint")
        McpToolInfo(
            name = name,
            description = t["description"]?.jsonPrimitive?.contentOrNull ?: "",
            inputSchema = (t["inputSchema"] as? JsonObject) ?: (t["input_schema"] as? JsonObject) ?: buildJsonObject { },
            readOnlyHint = hint?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true,
        )
    }
}

/** Paginated result se `nextCursor` padho (string hi cursor hai). */
fun mcpParseNextCursor(result: JsonElement?): String? {
    val obj = result as? JsonObject ?: return null
    val cursor = (obj["nextCursor"] ?: obj["next_cursor"])?.jsonPrimitive?.contentOrNull
    return cursor?.takeIf { it.isNotEmpty() }
}

/** `resources/list` result se resources padho. */
fun mcpParseResources(result: JsonElement?): List<McpResourceInfo> {
    val obj = result as? JsonObject ?: return emptyList()
    val arr = obj["resources"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val r = el as? JsonObject ?: return@mapNotNull null
        val uri = r["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        McpResourceInfo(
            uri = uri,
            name = r["name"]?.jsonPrimitive?.contentOrNull ?: "",
            description = r["description"]?.jsonPrimitive?.contentOrNull,
            mimeType = (r["mimeType"] ?: r["mime_type"])?.jsonPrimitive?.contentOrNull,
        )
    }
}

/** `prompts/list` result se prompts padho. */
fun mcpParsePrompts(result: JsonElement?): List<McpPromptInfo> {
    val obj = result as? JsonObject ?: return emptyList()
    val arr = obj["prompts"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val p = el as? JsonObject ?: return@mapNotNull null
        val name = p["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val args = (p["arguments"] as? JsonArray)?.mapNotNull { a ->
            val ao = a as? JsonObject ?: return@mapNotNull null
            val an = ao["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            McpPromptArgument(
                name = an,
                description = ao["description"]?.jsonPrimitive?.contentOrNull,
                required = ao["required"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
            )
        } ?: emptyList()
        McpPromptInfo(
            name = name,
            description = p["description"]?.jsonPrimitive?.contentOrNull,
            arguments = args,
        )
    }
}

/** `tools/call` result se content blocks padho. */
fun mcpParseCallToolResult(result: JsonElement?): McpCallToolResult? {
    val obj = result as? JsonObject ?: return null
    val blocks = (obj["content"] as? JsonArray)?.mapNotNull { el ->
        val b = el as? JsonObject ?: return@mapNotNull null
        val type = b["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        when (type) {
            "text" -> McpContentBlock.Text(b["text"]?.jsonPrimitive?.contentOrNull ?: "")
            "image" -> McpContentBlock.Image(
                data = b["data"]?.jsonPrimitive?.contentOrNull ?: "",
                mimeType = (b["mimeType"] ?: b["mime_type"])?.jsonPrimitive?.contentOrNull ?: "",
            )
            "audio" -> McpContentBlock.Audio(
                data = b["data"]?.jsonPrimitive?.contentOrNull ?: "",
                mimeType = (b["mimeType"] ?: b["mime_type"])?.jsonPrimitive?.contentOrNull ?: "",
            )
            "resource_link" -> McpContentBlock.ResourceLink(
                uri = b["uri"]?.jsonPrimitive?.contentOrNull ?: "",
                name = b["name"]?.jsonPrimitive?.contentOrNull ?: "",
                mimeType = (b["mimeType"] ?: b["mime_type"])?.jsonPrimitive?.contentOrNull ?: "",
            )
            "resource" -> {
                val res = b["resource"] as? JsonObject
                if (res == null) {
                    McpContentBlock.Unknown(type = type)
                } else {
                    McpContentBlock.EmbeddedResource(
                        uri = res["uri"]?.jsonPrimitive?.contentOrNull ?: "",
                        text = res["text"]?.jsonPrimitive?.contentOrNull,
                        blob = res["blob"]?.jsonPrimitive?.contentOrNull,
                        mimeType = (res["mimeType"] ?: res["mime_type"])?.jsonPrimitive?.contentOrNull ?: "",
                    )
                }
            }
            else -> McpContentBlock.Unknown(
                type = type,
                mimeType = (b["mimeType"] ?: b["mime_type"])?.jsonPrimitive?.contentOrNull,
                uri = b["uri"]?.jsonPrimitive?.contentOrNull,
                size = b["size"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    ?: b["sizeInBytes"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                name = b["name"]?.jsonPrimitive?.contentOrNull,
            )
        }
    } ?: emptyList()
    return McpCallToolResult(
        content = blocks,
        structuredContent = (obj["structuredContent"] ?: obj["structured_content"]),
        isError = obj["isError"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
            ?: obj["is_error"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
        meta = (obj["_meta"] as? JsonObject) ?: (obj["meta"] as? JsonObject),
    )
}

/**
 * SSE event parse karo — `data: {...}` lines se JSON nikalo.
 * Blank line event khatam karti hai (asal `_SSE_BOUNDARY_RE` ka roop).
 * Returns (events, leftover-buffer).
 */
fun mcpParseSseEvents(buffer: String): Pair<List<String>, String> {
    val events = mutableListOf<String>()
    var rest = buffer
    while (true) {
        val idx = rest.indexOf("\n\n")
        if (idx < 0) break
        val rawEvent = rest.substring(0, idx)
        rest = rest.substring(idx + 2)
        val data = rawEvent.lines()
            .filter { it.startsWith("data:") }
            .joinToString("\n") { it.removePrefix("data:").trimStart() }
        if (data.isNotEmpty() && data != "[DONE]") events.add(data)
    }
    return events to rest
}
