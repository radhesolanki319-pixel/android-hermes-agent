package com.hermes.agent.tools

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Tool args/paratein ke chhote sahayak — FINAL_PLAN Kadam 5.
 *
 * Asal niyam (tools/AGENTS.md): har handler **JSON string** lautata
 * hai — galti par bhi, crash kabhi nahi. Isiliye har tool apna natija
 * yahi se banata hai: `okJson` / `errorJson`.
 */
object ToolJson {
    private val json = Json { ignoreUnknownKeys = true }

    /** Args JSON string ko object me badlo; kharab JSON par khaali object. */
    fun parseArgs(argsJson: String): JsonObject = try {
        json.parseToJsonElement(argsJson).jsonObject
    } catch (e: Exception) {
        buildJsonObject { }
    }

    fun JsonObject.string(key: String, default: String? = null): String? =
        this[key]?.jsonPrimitive?.contentOrNull ?: default

    fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
        this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: default

    fun JsonObject.int(key: String, default: Int? = null): Int? =
        this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: default

    fun JsonObject.long(key: String, default: Long? = null): Long? =
        this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: default

    fun JsonObject.double(key: String, default: Double? = null): Double? =
        this[key]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: default

    /** Kamyabi wala natija — hamesha `success: true` ke saath. */
    fun ok(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        Json.encodeToString(
            JsonElement.serializer(),
            buildJsonObject {
                put("success", true)
                build()
            }
        )

    /** Galti wala natija — hamesha `success: false` ke saath, crash nahi. */
    fun error(message: String): String =
        Json.encodeToString(
            JsonElement.serializer(),
            buildJsonObject {
                put("success", false)
                put("error", message)
            }
        )
}
