package com.hermes.agent.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * ACP JSON-RPC 2.0 framing — asal `acp` Python SDK ka taar-roop.
 *
 * ACP stdio transport newline-delimited JSON-RPC hai: har message ek line,
 * ek JSON object. Yahi roop loopback TCP par bhi chalta hai (dekho
 * AcpEntry.kt) — taar par kuch nahi badalta, sirf transport badalta hai.
 *
 * Error codes JSON-RPC 2.0 wale hi hain, jaise asal SDK deta hai:
 * -32700 parse error, -32600 invalid request, -32601 method not found,
 * -32602 invalid params, -32603 internal error.
 */
object AcpJsonRpc {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603

    /** ACP protocol version — asal `acp.PROTOCOL_VERSION` (unstable v1). */
    const val PROTOCOL_VERSION = 1

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        encodeDefaults = false
    }

    /** Ek JSON-RPC request/notification — asal SDK ka wire shape. */
    data class Request(
        val id: JsonElement?,
        val method: String,
        val params: JsonObject?,
    ) {
        /** Id ho toh request hai, na ho toh notification. */
        val isNotification: Boolean get() = id == null || id is JsonNull
    }

    /** Ek line (NDJSON) ko request me badlo; galat line par null. */
    fun parseLine(line: String): Request? {
        val element = try {
            json.parseToJsonElement(line)
        } catch (e: Exception) {
            return null
        }
        if (element !is JsonObject) return null
        val method = element["method"]?.jsonPrimitive?.contentOrNull ?: return null
        val params = element["params"] as? JsonObject
        val id = element["id"]
        return Request(id = id, method = method, params = params)
    }

    /** Id ko wapas wire roop me likho (string/number/null). */
    fun idJson(id: JsonElement?): JsonElement = id ?: JsonNull

    /** Kamyaab jawab — `{"jsonrpc":"2.0","id":...,"result":...}`. */
    fun successResponse(id: JsonElement?, result: JsonElement): String {
        val obj = buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            put("id", idJson(id))
            put("result", result)
        }
        return json.encodeToString(JsonElement.serializer(), obj)
    }

    /** Galti wala jawab — `{"jsonrpc":"2.0","id":...,"error":{"code":...,"message":...}}`. */
    fun errorResponse(id: JsonElement?, code: Int, message: String, data: JsonElement? = null): String {
        val error = buildJsonObject {
            put("code", JsonPrimitive(code))
            put("message", JsonPrimitive(message))
            if (data != null) put("data", data)
        }
        val obj = buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            put("id", idJson(id))
            put("error", error)
        }
        return json.encodeToString(JsonElement.serializer(), obj)
    }

    /** Client ko bheji jaane wali notification (id nahi hoti). */
    fun notification(method: String, params: JsonElement): String {
        val obj = buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            put("method", JsonPrimitive(method))
            put("params", params)
        }
        return json.encodeToString(JsonElement.serializer(), obj)
    }

    /** Server se client ko bheja gaya request (jawab ka intezaar hota hai). */
    fun clientRequest(id: String, method: String, params: JsonElement): String {
        val obj = buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            put("id", JsonPrimitive(id))
            put("method", JsonPrimitive(method))
            put("params", params)
        }
        return json.encodeToString(JsonElement.serializer(), obj)
    }

    /** Params se string nikalo (na ho ya khali ho toh null). */
    fun JsonObject?.stringParam(name: String): String? {
        val value = this?.get(name)?.jsonPrimitive?.contentOrNull?.trim()
        return value?.takeIf { it.isNotEmpty() }
    }

    /** Params se int nikalo (na ho toh default). */
    fun JsonObject?.intParam(name: String, default: Int): Int {
        return this?.get(name)?.jsonPrimitive?.intOrNull ?: default
    }

    /** Params se boolean nikalo (na ho toh default). */
    fun JsonObject?.boolParam(name: String, default: Boolean): Boolean {
        return this?.get(name)?.jsonPrimitive?.booleanOrNull ?: default
    }

    /** Params se double nikalo (na ho toh null). */
    fun JsonObject?.doubleParam(name: String): Double? {
        return this?.get(name)?.jsonPrimitive?.doubleOrNull
    }

    /** Params se long nikalo (na ho toh null). */
    fun JsonObject?.longParam(name: String): Long? {
        return this?.get(name)?.jsonPrimitive?.longOrNull
    }

    /** Params se string list nikalo (na ho toh khali list). */
    fun JsonObject?.stringListParam(name: String): List<String> {
        val array = this?.get(name) as? JsonArray ?: return emptyList()
        return array.mapNotNull { it.jsonPrimitive.contentOrNull }
    }

    /** Params se object list nikalo (na ho toh khali list). */
    fun JsonObject?.objectListParam(name: String): List<JsonObject> {
        val array = this?.get(name) as? JsonArray ?: return emptyList()
        return array.mapNotNull { it as? JsonObject }
    }

    /** Kisi bhi JsonElement ko string me badlo (string ho toh seedha, warna JSON). */
    fun elementToText(element: JsonElement?): String? {
        if (element == null || element is JsonNull) return null
        if (element is JsonPrimitive) return element.contentOrNull
        return json.encodeToString(JsonElement.serializer(), element)
    }
}
