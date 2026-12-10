package com.hermes.agent.gateway.platforms.webhook

import com.hermes.agent.plugins.platforms.PlatformJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Route filters — asal `gateway/platforms/webhook_filters.py`
// (`WebhookRouteProcessor`: `filter_matches`,
// `route_filters_match`, `resolve_filter_field`) ka Android roop.
//
// Filter spec: `all` / `any` / `not` combinators, phir field ops —
// precedence order me pehla present key jeetta hai: `exists`,
// `equals`, `not_equals`, `contains`, `in`, `in_file`, `regex`.
// `missing: true` (bina `exists` ke) matlab field absent ho.
// Field resolve: `payload` / `event` / `event_type` / `headers`
// context, phir dotted path (list index bhi chalta hai).
//
// DELIBERATE OMISSION — `run_route_script`: asal route script ko
// shell/python se chalata hai (payload stdin, stdout JSON ho toh
// naya payload). Android app kabhi arbitrary shell command nahi
// chalati, isliye yahan script execution NAHI hai. Route par
// `script` set ho toh adapter event ko `script` wajah se ignore
// karta hai (asal ka "script failed → drop" jaisa fail-closed),
// jab tak HermesApp ek safe in-app transform seam na jode —
// dekho `WebhookAdapterConfig` + `WebhookScriptRunner`.
// `in_file` values bhi ek seam se aati hain (`WebhookFilterFileValues`);
// seam na ho toh khaali list (asal: file read fail → khaali).

/** Missing field ka sentinel — asal `_MISSING`. */
object WebhookFilterMissing {
    override fun toString(): String = "<missing>"
}

/** `in_file` list ke values dene wala seam — HermesApp file store se jode. */
typealias WebhookFilterFileValues = (path: String) -> List<JsonElement>

/** Script transform seam — safe in-app transform; null = script routes drop. */
typealias WebhookScriptRunner = (script: String, payload: JsonObject) -> Pair<Boolean, JsonObject?>

/** Filter value ko string banao — asal `_stringify_filter_value`. */
fun stringifyFilterValue(value: Any?): String = when (value) {
    WebhookFilterMissing -> ""
    null -> "null"
    is JsonObject, is JsonArray ->
        PlatformJson.encodeToString(JsonElement.serializer(), value as JsonElement)
    is JsonPrimitive -> value.contentOrNull ?: value.toString()
    else -> value.toString()
}

/** `contains` op — asal `_op_contains`. */
fun webhookFilterContains(value: Any?, needle: JsonElement): Boolean {
    if (value === WebhookFilterMissing) return false
    val needleStr = stringifyFilterValue(needle)
    return when (value) {
        is JsonArray -> value.any { stringifyFilterValue(it) == needleStr || it == needle }
        is JsonObject -> value.keys.contains(needleStr)
        is JsonPrimitive -> stringifyFilterValue(value).contains(needleStr)
        else -> stringifyFilterValue(value).contains(needleStr)
    }
}

/** `regex` op — asal `_op_regex` (galat regex → false). */
fun webhookFilterRegex(value: Any?, pattern: JsonElement): Boolean {
    if (value === WebhookFilterMissing) return false
    return try {
        val regex = Regex(stringifyFilterValue(pattern))
        regex.containsMatchIn(stringifyFilterValue(value))
    } catch (e: Exception) {
        false
    }
}

/** JSON equality — number/string/bool sab `JsonElement ==` se. */
fun webhookJsonEquals(a: Any?, b: JsonElement): Boolean {
    if (a === WebhookFilterMissing) return false
    if (a is JsonElement) return a == b
    val aEl: JsonElement = when (a) {
        is String -> JsonPrimitive(a)
        is Boolean -> JsonPrimitive(a)
        is Number -> JsonPrimitive(a)
        else -> JsonPrimitive(a.toString())
    }
    // Number compare tolerant: "42" vs 42 bhi match (asal Python `==` nahi karta,
    // par config se aane wale string/number mix ko yahan tolerant rakha hai).
    if (aEl is JsonPrimitive && b is JsonPrimitive) {
        val aNum = aEl.contentOrNull?.toDoubleOrNull()
        val bNum = b.contentOrNull?.toDoubleOrNull()
        if (aNum != null && bNum != null) return aNum == bNum
    }
    return aEl == b
}

/**
 * Route filter processor — asal `WebhookRouteProcessor` ka
 * filter hissa (script execution chhod kar).
 */
class WebhookRouteFilterProcessor(
    /** `in_file` values ka seam; null = hamesha khaali list. */
    private val filterFileValues: WebhookFilterFileValues? = null
) {
    /**
     * Asal `resolve_filter_field` — dotted field resolve karo.
     * Context: `payload` (ya payload ka andar wala `payload`),
     * `event` / `event_type`, `headers`. Missing → sentinel.
     */
    fun resolveFilterField(
        field: Any?,
        payload: JsonElement,
        eventType: String,
        headers: Map<String, String>
    ): Any? {
        if (field !is String || field.isBlank()) return WebhookFilterMissing
        val parts = field.trim().split(".").filter { it.isNotEmpty() }
        if (parts.isEmpty()) return WebhookFilterMissing
        val payloadObj = payload as? JsonObject ?: JsonObject(emptyMap())
        val headersObj = JsonObject(
            headers.entries.associate { (k, v) -> k to JsonPrimitive(v) }
        )
        val context: Map<String, JsonElement> = mapOf(
            "payload" to (payloadObj["payload"] ?: payload),
            "event" to JsonPrimitive(eventType),
            "event_type" to JsonPrimitive(eventType),
            "headers" to headersObj
        )
        // Asal ka subtle rule: pehla part context key ho toh woh
        // consume hota hai (`parts.pop(0)`); warna poora path
        // payload se chalta hai (pehla part bhi walk hota hai).
        // Hamesha `drop(1)` karna `pull_request.number` ko todta hai.
        val firstIsContext = parts[0] in context
        var value: Any? = if (firstIsContext) context.getValue(parts[0]) else payload
        val remaining = if (firstIsContext) parts.drop(1) else parts
        for (part in remaining) {
            value = when (value) {
                is JsonObject -> value[part] ?: return WebhookFilterMissing
                is JsonArray -> {
                    val idx = part.toIntOrNull() ?: return WebhookFilterMissing
                    if (idx in value.indices) value[idx] else return WebhookFilterMissing
                }
                else -> return WebhookFilterMissing
            }
        }
        return value
    }

    /** Ek filter spec evaluate karo — asal `filter_matches`. */
    fun filterMatches(
        spec: JsonElement,
        payload: JsonElement,
        eventType: String,
        headers: Map<String, String>
    ): Boolean {
        val obj = spec as? JsonObject ?: return false
        // Combinators pehle — `all` / `any` / `not`.
        if ("all" in obj) {
            val items = obj["all"] as? JsonArray ?: return false
            return items.all { filterMatches(it, payload, eventType, headers) }
        }
        if ("any" in obj) {
            val items = obj["any"] as? JsonArray ?: return false
            return items.any { filterMatches(it, payload, eventType, headers) }
        }
        if ("not" in obj) {
            return !filterMatches(obj.getValue("not"), payload, eventType, headers)
        }
        val fieldName = (obj["field"] as? JsonPrimitive)?.contentOrNull
        val value = resolveFilterField(fieldName, payload, eventType, headers)
        if ("exists" !in obj && (obj["missing"] as? JsonPrimitive)?.booleanOrNull == true) {
            return value === WebhookFilterMissing
        }
        // Field ops — precedence order, pehla present key jeetta hai.
        if ("exists" in obj) {
            val arg = (obj.getValue("exists") as? JsonPrimitive)?.booleanOrNull ?: false
            return (value !== WebhookFilterMissing) == arg
        }
        if ("equals" in obj) return webhookJsonEquals(value, obj.getValue("equals"))
        if ("not_equals" in obj) {
            return value === WebhookFilterMissing || !webhookJsonEquals(value, obj.getValue("not_equals"))
        }
        if ("contains" in obj) return webhookFilterContains(value, obj.getValue("contains"))
        if ("in" in obj) {
            val list = obj.getValue("in") as? JsonArray ?: return false
            return list.any { webhookJsonEquals(value, it) }
        }
        if ("in_file" in obj) {
            val path = (obj.getValue("in_file") as? JsonPrimitive)?.contentOrNull ?: return false
            val values = filterFileValues?.invoke(path) ?: emptyList()
            return values.any { webhookJsonEquals(value, it) }
        }
        if ("regex" in obj) return webhookFilterRegex(value, obj.getValue("regex"))
        return false
    }

    /**
     * Asal `route_filters_match` — route ke saare filters (list
     * ho toh sab, object ho toh woh ek) match hone chahiye.
     * Koi filter nahi → true.
     */
    fun routeFiltersMatch(
        route: WebhookRoute,
        payload: JsonElement,
        eventType: String,
        headers: Map<String, String>
    ): Boolean {
        val filters = route.filters ?: return true
        if (filters is JsonNull) return true
        if (filters is JsonObject) return filterMatches(filters, payload, eventType, headers)
        if (filters is JsonArray) {
            return filters.all { filterMatches(it, payload, eventType, headers) }
        }
        return false
    }
}

/**
 * `in_file` file content se values nikalo — asal
 * `_load_filter_file_values`: JSON list, JSON object keys, ya
 * ek value per non-blank line.
 */
fun parseWebhookFilterFileValues(rawText: String): List<JsonElement> {
    return runCatching {
        val parsed = PlatformJson.parseToJsonElement(rawText)
        when (parsed) {
            is JsonArray -> parsed
            is JsonObject -> parsed.keys.map { JsonPrimitive(it) }
            else -> listOf(parsed)
        }
    }.getOrElse {
        rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { JsonPrimitive(it) }
    }
}
