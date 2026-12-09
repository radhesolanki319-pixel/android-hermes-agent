package com.hermes.agent.plugins

import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Langfuse observability — Hermes plugin tracing conversations, LLM calls aur
 * tool usage ko Langfuse bhejta hai.
 *
 * Asal roop: `plugins/observability/langfuse/__init__.py` (plugin.yaml 1.0.0).
 * PARITY_LIST §12: "Observability — Langfuse".
 *
 * Android roop / SDK farak:
 * - Asal Python `langfuse` SDK (OpenTelemetry) use karta hai; Android par woh
 *   SDK nahi hai — isliye yaha seedha Langfuse **v2 ingestion API**
 *   (`POST {base_url}/api/public/ingestion`, Basic auth `public:secret`) par
 *   events bheje jate hain. Trace/span/generation ka matlab wahi hai, sirf
 *   transport alag hai ([LangfuseHttpClient] seam ke peeche).
 * - Keys kabhi code me nahi — sirf profile secrets / env se ([LangfuseSecrets]).
 * - Telemetry kabhi agent turn ko block nahi karta: har hook fail-open hai
 *   (asal `_failsafe` jaisa); client na bane toh hooks no-op hain.
 * - Capture modes wahi teen: `metadata` (sirf shape/size) | `sanitized`
 *   (default — secret redaction + truncation) | `full` (truncated raw).
 */

// ---------- JSON helpers ----------

fun langfuseJ(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is Boolean -> JsonPrimitive(v)
    is Int -> JsonPrimitive(v)
    is Long -> JsonPrimitive(v)
    is Double -> JsonPrimitive(v)
    is Float -> JsonPrimitive(v.toDouble())
    is String -> JsonPrimitive(v)
    is List<*> -> JsonArray(v.map { langfuseJ(it) })
    is Array<*> -> JsonArray(v.map { langfuseJ(it) })
    is Map<*, *> -> JsonObject(v.entries.associate { (k, vv) -> k.toString() to langfuseJ(vv) })
    else -> JsonPrimitive(v.toString())
}

val LANGFUSE_JSON: Json = Json { encodeDefaults = false }

// ---------- Config ----------

val LANGFUSE_CAPTURE_MODES: Set<String> = setOf("metadata", "sanitized", "full")
const val LANGFUSE_DEFAULT_CAPTURE_MODE: String = "sanitized"
const val LANGFUSE_DEFAULT_BASE_URL: String = "https://cloud.langfuse.com"
const val LANGFUSE_DEFAULT_MAX_CHARS: Int = 12000
const val LANGFUSE_DEFAULT_MAX_DEPTH: Int = 4
const val LANGFUSE_MAX_TRACE_STATE: Int = 256
const val LANGFUSE_READ_FILE_HEAD_LINES: Int = 25
const val LANGFUSE_READ_FILE_TAIL_LINES: Int = 15

val LANGFUSE_KEY_PREFIXES: Map<String, String> = mapOf(
    "HERMES_LANGFUSE_PUBLIC_KEY" to "pk-lf-",
    "HERMES_LANGFUSE_SECRET_KEY" to "sk-lf-",
)

/** Langfuse usage key, canonical attr, pricing-entry rate attr. */
val LANGFUSE_USAGE_FIELDS: List<Triple<String, String, String?>> = listOf(
    Triple("input", "input_tokens", "input_cost_per_million"),
    Triple("output", "output_tokens", "output_cost_per_million"),
    Triple("cache_read_input_tokens", "cache_read_tokens", "cache_read_cost_per_million"),
    Triple("cache_creation_input_tokens", "cache_write_tokens", "cache_write_cost_per_million"),
    Triple("reasoning_tokens", "reasoning_tokens", null),
)

val LANGFUSE_READ_FILE_META_KEYS: List<String> = listOf(
    "total_lines", "file_size", "truncated", "is_binary", "is_image", "hint",
    "_warning", "mime_type", "dimensions", "similar_files", "error",
)

/** Secrets ka source — production me profile secret scope; test me fake map. */
fun interface LangfuseSecrets {
    fun getSecret(name: String): String?
}

/** Python `repr()` jaisa — chhoti strings ke liye single quotes. */
fun pythonRepr(value: String): String {
    val escaped = value.replace("\\", "\\\\").replace("'", "\\'")
    return "'$escaped'"
}

/**
 * Key prefix jaanch — galat prefix wali key ka log-ready error, ya null.
 * Asal `_validate_langfuse_key` verbatim (preview me poora secret kabhi nahi).
 */
fun validateLangfuseKey(envName: String, value: String): String? {
    val expected = LANGFUSE_KEY_PREFIXES[envName] ?: return null
    if (value.startsWith(expected)) return null
    val preview = if (value.isEmpty()) "<empty>" else if (value.length <= 12) pythonRepr(value) else pythonRepr(value.substring(0, 6) + "...")
    return "$envName=$preview (expected ${pythonRepr(expected)} prefix)"
}

class LangfuseConfig(
    env: Map<String, String> = System.getenv(),
    private val secrets: LangfuseSecrets? = null,
    private val warn: (String) -> Unit = {},
) {
    private val envMap: Map<String, String> = env
    private var warnedInvalidCapture: Boolean = false

    fun env(name: String, default: String = ""): String = (envMap[name] ?: default).trim()

    fun secret(name: String): String = (secrets?.getSecret(name) ?: "").trim()

    /** Capture mode — galat value ek baar warn karke default par lautata hai. */
    fun captureMode(): String {
        val value = env("HERMES_LANGFUSE_CAPTURE").lowercase()
        if (value.isEmpty() || value in LANGFUSE_CAPTURE_MODES) return value.ifEmpty { LANGFUSE_DEFAULT_CAPTURE_MODE }
        if (!warnedInvalidCapture) {
            warnedInvalidCapture = true
            warn(
                "Langfuse plugin: invalid HERMES_LANGFUSE_CAPTURE='$value', falling back " +
                    "to '$LANGFUSE_DEFAULT_CAPTURE_MODE' (valid: ${LANGFUSE_CAPTURE_MODES.joinToString(", ")})",
            )
        }
        return LANGFUSE_DEFAULT_CAPTURE_MODE
    }

    fun maxChars(): Int = env("HERMES_LANGFUSE_MAX_CHARS", LANGFUSE_DEFAULT_MAX_CHARS.toString()).toIntOrNull() ?: LANGFUSE_DEFAULT_MAX_CHARS

    fun maxDepth(): Int {
        val raw = env("HERMES_LANGFUSE_MAX_DEPTH", LANGFUSE_DEFAULT_MAX_DEPTH.toString())
        val parsed = raw.toIntOrNull()
        if (parsed != null && parsed >= 0) return parsed
        warn("Invalid HERMES_LANGFUSE_MAX_DEPTH='$raw'; use a non-negative integer. Falling back to 4.")
        return LANGFUSE_DEFAULT_MAX_DEPTH
    }

    fun debugEnabled(): Boolean = env("HERMES_LANGFUSE_DEBUG").lowercase() in setOf("1", "true", "yes", "on")

    /** Client banane layak settings, ya null (SDK/credentials unavailable — tracing band). */
    fun clientSettings(): LangfuseClientSettings? {
        val publicKey = secret("HERMES_LANGFUSE_PUBLIC_KEY").ifEmpty { secret("LANGFUSE_PUBLIC_KEY") }
        val secretKey = secret("HERMES_LANGFUSE_SECRET_KEY").ifEmpty { secret("LANGFUSE_SECRET_KEY") }
        if (publicKey.isEmpty() || secretKey.isEmpty()) return null
        val issues = listOfNotNull(
            validateLangfuseKey("HERMES_LANGFUSE_PUBLIC_KEY", publicKey),
            validateLangfuseKey("HERMES_LANGFUSE_SECRET_KEY", secretKey),
        )
        if (issues.isNotEmpty()) {
            warn(
                "Langfuse plugin: credentials look like placeholders, traces will " +
                    "NOT be emitted (${issues.joinToString("; ")}). Set real Langfuse keys (pk-lf-... / sk-lf-...) " +
                    "or unset HERMES_LANGFUSE_PUBLIC_KEY / HERMES_LANGFUSE_SECRET_KEY to silence this warning.",
            )
            return null
        }
        val baseUrl = secret("HERMES_LANGFUSE_BASE_URL").ifEmpty { secret("LANGFUSE_BASE_URL") }
            .ifEmpty { LANGFUSE_DEFAULT_BASE_URL }
        val environment = secret("HERMES_LANGFUSE_ENV").ifEmpty { secret("LANGFUSE_ENV") }
        val release = secret("HERMES_LANGFUSE_RELEASE").ifEmpty { secret("LANGFUSE_RELEASE") }
        val sampleRateRaw = secret("HERMES_LANGFUSE_SAMPLE_RATE")
        val sampleRate = sampleRateRaw.ifEmpty { null }?.toDoubleOrNull()?.also {
            if (sampleRateRaw.isNotEmpty() && sampleRateRaw.toDoubleOrNull() == null) {
                warn("Invalid HERMES_LANGFUSE_SAMPLE_RATE='$sampleRateRaw'")
            }
        }
        return LangfuseClientSettings(
            publicKey = publicKey,
            secretKey = secretKey,
            baseUrl = baseUrl,
            environment = environment.ifEmpty { null },
            release = release.ifEmpty { null },
            sampleRate = sampleRate,
        )
    }
}

data class LangfuseClientSettings(
    val publicKey: String,
    val secretKey: String,
    val baseUrl: String,
    val environment: String? = null,
    val release: String? = null,
    val sampleRate: Double? = null,
) {
    /** Ingestion Basic auth header — `public:secret` base64. */
    fun authHeader(): String {
        val raw = "$publicKey:$secretKey".toByteArray(Charsets.UTF_8)
        return "Basic " + Base64.getEncoder().encodeToString(raw)
    }
}

// ---------- Trace keys ----------

/** Ek agent turn ka in-process trace scope key (asal `_trace_key` verbatim). */
fun langfuseTraceKey(taskId: String, sessionId: String, turnId: String = "", apiRequestId: String = "", threadId: Long = Thread.currentThread().id): String {
    val scope = if (taskId.isNotEmpty()) "task:$taskId" else if (sessionId.isNotEmpty()) "session:$sessionId" else "thread:$threadId"
    if (turnId.isNotEmpty()) return "$scope:turn:$turnId"
    if (apiRequestId.isNotEmpty()) return "$scope:api:$apiRequestId"
    return taskId.ifEmpty { scope }
}

fun langfuseRequestKey(apiCallCount: Int?): String = (apiCallCount ?: 0).toString()

fun langfuseDurationMeta(apiDuration: Double?): Map<String, Any?> =
    if (apiDuration != null && apiDuration > 0) mapOf("api_duration_s" to round3(apiDuration)) else emptyMap()

private fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0

// ---------- Content capture ----------

/** Metadata-mode stand-in: shape aur size, kabhi payload nahi (asal `_describe_content`). */
fun describeContent(value: Any?): Any? {
    if (value == null || value is Boolean) return value
    val shape: Map<String, Any?> = when (value) {
        is Int, is Long, is Double, is Float -> mapOf("type" to "number")
        is ByteArray -> mapOf("type" to "bytes", "length" to value.size)
        is String -> mapOf("type" to "text", "chars" to value.length)
        is Map<*, *> -> mapOf("type" to "object", "keys" to value.keys.take(20).map { it.toString() })
        is List<*> -> mapOf("type" to "array", "items" to value.size)
        is Array<*> -> mapOf("type" to "array", "items" to value.size)
        is Set<*> -> mapOf("type" to "array", "items" to value.size)
        else -> mapOf("type" to value::class.simpleName.orEmpty())
    }
    return mapOf("omitted" to true) + shape
}

private val READ_FILE_LINE_RE: Regex = Regex("""^\s*(\d+)\|(.*)$""")

/** JSON string parse karo (asal `_maybe_parse_json_string` verbatim). */
fun maybeParseJsonString(value: String): Any? {
    val stripped = value.trim()
    if (stripped.length < 2 || stripped[0] !in "{[") return value
    val end = firstJsonValueEnd(stripped) ?: return value
    val parsed: JsonElement = try {
        LANGFUSE_JSON.parseToJsonElement(stripped.substring(0, end))
    } catch (_: Exception) {
        return value
    }
    if (parsed !is JsonObject && parsed !is JsonArray) return value
    val trailing = stripped.substring(end).trim()
    if (trailing.isEmpty()) return jsonToAny(parsed)
    val hintKey = if (trailing.startsWith("[Hint:")) "_hint" else "_trailing_text"
    if (parsed is JsonObject) {
        val map = parsed.entries.associate { (k, v) -> k to jsonToAny(v) }.toMutableMap()
        map[if (hintKey in map) "_trailing_text" else hintKey] = trailing
        return map
    }
    return mapOf("data" to jsonToAny(parsed), hintKey to trailing)
}

/** Pehle JSON value ka end index (strings/escapes/nesting ka khayal rakh kar). */
private fun firstJsonValueEnd(input: String): Int? {
    var i = 0
    while (i < input.length && input[i].isWhitespace()) i++
    if (i >= input.length || input[i] !in "{[") return null
    var depth = 0
    var inStr = false
    var esc = false
    var j = i
    while (j < input.length) {
        val c = input[j]
        if (inStr) {
            if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
        } else {
            when (c) {
                '"' -> inStr = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) return j + 1
                }
            }
        }
        j++
    }
    return null
}

/** JsonElement -> plain Kotlin Any? (Map/List/String/Number/Boolean/null). */
fun jsonToAny(el: JsonElement): Any? = when (el) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        el.isString -> el.content
        el.content == "true" -> true
        el.content == "false" -> false
        else -> el.content.toLongOrNull() ?: el.content.toDoubleOrNull() ?: el.content
    }
    is JsonArray -> el.map { jsonToAny(it) }
    is JsonObject -> el.entries.associate { (k, v) -> k to jsonToAny(v) }
}

/** Python falsy check (`not value.get("error")`) jaisa. */
private fun isFalsy(v: Any?): Boolean = when (v) {
    null, false, "", 0, 0L, 0.0 -> true
    is List<*> -> v.isEmpty()
    is Map<*, *> -> v.isEmpty()
    else -> false
}

/** read_file result ko compact preview me badlo (asal `_normalize_payload`). */
fun normalizePayload(value: Any?, toolName: String = "", args: Map<String, Any?>? = null): Any? {
    val isReadFile = value is Map<*, *> &&
        value["content"] is String &&
        listOf("total_lines", "file_size", "is_binary", "is_image").all { it in value } &&
        isFalsy(value["error"])
    if (!isReadFile) return value
    @Suppress("UNCHECKED_CAST")
    val dict = value as Map<String, Any?>
    val normalized = LinkedHashMap<String, Any?>()
    if (toolName == "read_file" && args != null) {
        val path = args["path"]
        if (path is String && path.isNotEmpty()) normalized["path"] = path
        for (key in listOf("offset", "limit")) {
            val v = args[key]
            if (v is Int) normalized[key] = v
        }
    }
    val content = dict["content"] as? String ?: ""
    val matches = if (content.isEmpty()) emptyList() else content.split("\n").map { READ_FILE_LINE_RE.matchEntire(it) }
    val lines = if (matches.isNotEmpty() && matches.all { it != null }) {
        matches.map { m -> mapOf("line" to m!!.groupValues[1].toInt(), "text" to m.groupValues[2]) }
    } else {
        emptyList()
    }
    if (lines.isNotEmpty()) {
        val first = lines.first()["line"] as Int
        val last = lines.last()["line"] as Int
        normalized["returned_lines"] = mapOf("start" to first, "end" to last, "count" to lines.size)
        normalized["content_preview"] = if (lines.size <= LANGFUSE_READ_FILE_HEAD_LINES + LANGFUSE_READ_FILE_TAIL_LINES) {
            mapOf("lines" to lines)
        } else {
            mapOf(
                "head" to lines.take(LANGFUSE_READ_FILE_HEAD_LINES),
                "tail" to lines.takeLast(LANGFUSE_READ_FILE_TAIL_LINES),
                "omitted_line_count" to lines.size - LANGFUSE_READ_FILE_HEAD_LINES - LANGFUSE_READ_FILE_TAIL_LINES,
            )
        }
    } else if (content.isNotEmpty()) {
        normalized["content_preview"] = mapOf("text" to content)
    }
    for (key in LANGFUSE_READ_FILE_META_KEYS) {
        if (key in dict) normalized[key] = dict[key]
    }
    val b64 = dict["base64_content"]
    if (b64 is String && b64.isNotEmpty()) normalized["base64_content"] = mapOf("omitted" to true, "length" to b64.length)
    return normalized
}

/**
 * Text truncate karo — data-URI poori redact hoti hai (kati hui invalid base64
 * SDK me shor karti hai); sanitized mode me redact PEHLE, truncate BAAD me
 * (asal `_truncate_text`).
 */
fun truncateText(value: String, maxChars: Int, captureMode: String, redact: (String) -> String): Any? {
    val prefix = value.take(200).lowercase()
    if (prefix.startsWith("data:") && ";base64," in prefix) {
        val header = if ("," in value) value.substringBefore(",") else "data:"
        val mediaType = if (header.startsWith("data:")) header.substring(5).substringBefore(";") else ""
        return mapOf("type" to "data_uri", "media_type" to mediaType.ifEmpty { null }, "omitted" to true, "length" to value.length)
    }
    var v = value
    if (captureMode == "sanitized") v = redact(v)
    val over = v.length - maxChars
    return if (over <= 0) v else v.substring(0, maxChars) + "... [truncated $over chars]"
}

/**
 * Capture mode ke hisaab se content value ko saaf karo (asal `_capture_content`).
 * `toolResultOf=(toolName, args)` par tool result pehle JSON-parse + normalize hota hai.
 */
fun captureContent(
    value: Any?,
    config: LangfuseConfig,
    redact: (String) -> String,
    parseJsonStrings: Boolean = false,
    toolResultOf: Pair<String, Map<String, Any?>?>? = null,
): Any? {
    if (config.captureMode() == "metadata") return describeContent(value)
    var v = value
    var parse = parseJsonStrings
    if (toolResultOf != null) {
        val (toolName, args) = toolResultOf
        if (v is String) v = maybeParseJsonString(v)
        v = normalizePayload(v, toolName = toolName, args = args)
        parse = true
    }
    return safeValue(v, config = config, redact = redact, parseJsonStrings = parse)
}

/** Depth/chars caps ke saath value ko safe banao (asal `_safe_value`). */
fun safeValue(
    value: Any?,
    config: LangfuseConfig,
    redact: (String) -> String,
    maxChars: Int? = null,
    depth: Int = 0,
    parseJsonStrings: Boolean = false,
    maxDepth: Int? = null,
): Any? {
    val chars = maxChars ?: config.maxChars()
    val md = maxDepth ?: config.maxDepth()
    if (depth > md) return "<max-depth>"
    if (value == null || value is Int || value is Long || value is Double || value is Float || value is Boolean) return value
    if (value is ByteArray) return mapOf("type" to "bytes", "len" to value.size)
    fun recurse(v: Any?, d: Int): Any? = safeValue(v, config, redact, chars, d, parseJsonStrings, md)
    if (value is String) {
        val parsed = if (parseJsonStrings) maybeParseJsonString(value) else value
        return if (parsed !== value) recurse(parsed, depth) else truncateText(value, chars, config.captureMode(), redact)
    }
    if (value is Map<*, *>) {
        val normalized = normalizePayload(value)
        if (normalized !== value) return recurse(normalized, depth)
        @Suppress("UNCHECKED_CAST")
        val map = value as Map<String, Any?>
        return map.entries.take(50).associate { (k, v) -> k.toString() to recurse(v, depth + 1) }
    }
    if (value is List<*> || value is Array<*> || value is Set<*>) {
        val list: List<*> = when (value) {
            is List<*> -> value
            is Array<*> -> value.toList()
            else -> (value as Set<*>).toList()
        }
        return list.take(50).map { recurse(it, depth + 1) }
    }
    return truncateText(value.toString(), chars, config.captureMode(), redact)
}

// ---------- Message serialization ----------

/** Anthropic/Bedrock `system` param ya OpenAI-style system content (asal `_serialize_system_prompt`). */
fun serializeSystemPrompt(systemPrompt: Any?, config: LangfuseConfig, redact: (String) -> String): Map<String, Any?>? {
    val text: String = when (systemPrompt) {
        is String -> systemPrompt.trim()
        is List<*> -> {
            val blocks = systemPrompt.map { b ->
                when {
                    b is Map<*, *> -> {
                        val type = b["type"]
                        if ((type == "text" || type == null) && "text" in b) b["text"] as? String else null
                    }
                    b is String -> b
                    else -> null
                }
            }
            blocks.filter { it is String && it.isNotEmpty() }.joinToString("\n\n")
        }
        else -> return null
    }
    if (text.isEmpty()) return null
    return mapOf("role" to "system", "content" to captureContent(text, config, redact))
}

/** Pehla list candidate lo (asal `_coerce_request_messages`). */
fun coerceRequestMessages(
    requestMessages: Any? = null,
    messages: Any? = null,
    conversationHistory: Any? = null,
    userMessage: Any? = null,
): List<Map<String, Any?>> {
    for (candidate in listOf(requestMessages, messages, conversationHistory)) {
        if (candidate is List<*>) {
            @Suppress("UNCHECKED_CAST")
            return candidate as List<Map<String, Any?>>
        }
    }
    return if (userMessage == null) emptyList() else listOf(mapOf("role" to "user", "content" to userMessage))
}

/** Ek message serialize karo (asal `_serialize_message`). */
fun serializeMessage(message: Map<String, Any?>, config: LangfuseConfig, redact: (String) -> String): Map<String, Any?> {
    val role = message["role"]
    val isTool = role == "tool"
    val out = LinkedHashMap<String, Any?>()
    out["role"] = role
    out["content"] = captureContent(message["content"], config, redact, parseJsonStrings = isTool)
    if (isTool && message["tool_call_id"] != null) out["tool_call_id"] = message["tool_call_id"]
    if (isTool && message["name"] != null) out["name"] = safeValue(message["name"], config, redact)
    if (message["tool_calls"] != null) out["tool_calls"] = captureContent(message["tool_calls"], config, redact, parseJsonStrings = true)
    return out
}

/** Aakhri 12 dict messages (asal `_serialize_messages`). */
fun serializeMessages(messages: Any?, config: LangfuseConfig, redact: (String) -> String): List<Map<String, Any?>> {
    if (messages !is List<*>) return emptyList()
    return messages.takeLast(12).filterIsInstance<Map<String, Any?>>().map { serializeMessage(it, config, redact) }
}

/** Generation input — system prompt aage jod kar (asal `_messages_for_langfuse_input`). */
fun messagesForLangfuseInput(
    requestMessages: Any? = null,
    messages: Any? = null,
    conversationHistory: Any? = null,
    userMessage: Any? = null,
    systemPrompt: Any? = null,
    config: LangfuseConfig,
    redact: (String) -> String,
): List<Map<String, Any?>> {
    val raw = coerceRequestMessages(requestMessages, messages, conversationHistory, userMessage)
    val firstIsSystem = raw.isNotEmpty() && raw[0]["role"] == "system"
    val systemMsg = if (firstIsSystem) null else serializeSystemPrompt(systemPrompt, config, redact)
    val serialized = serializeMessages(raw, config, redact)
    return if (systemMsg == null) serialized else listOf(systemMsg) + serialized
}

/** Tool call serialize karo (asal `_serialize_tool_call`). */
fun serializeToolCall(toolCall: Map<String, Any?>, config: LangfuseConfig, redact: (String) -> String): Map<String, Any?> {
    @Suppress("UNCHECKED_CAST")
    val fn = toolCall["function"] as? Map<String, Any?> ?: emptyMap()
    val name = fn["name"]
    val safeArgs = captureContent(fn["arguments"], config, redact)
    return mapOf(
        "id" to toolCall["id"],
        "type" to (toolCall["type"] ?: "function"),
        "name" to name,
        "arguments" to safeArgs,
        "function" to mapOf("name" to name, "arguments" to safeArgs),
    )
}

/** Assistant message serialize karo — reasoning fields samet (asal `_serialize_assistant_message`). */
fun serializeAssistantMessage(message: Map<String, Any?>, config: LangfuseConfig, redact: (String) -> String): Map<String, Any?> {
    var reasoning: Any? = null
    for (attr in listOf("reasoning", "reasoning_content", "reasoning_details")) {
        if (message[attr] != null) {
            reasoning = message[attr]
            break
        }
    }
    @Suppress("UNCHECKED_CAST")
    val toolCalls = (message["tool_calls"] as? List<*>)?.filterIsInstance<Map<String, Any?>>() ?: emptyList()
    return mapOf(
        "content" to captureContent(message["content"], config, redact),
        "reasoning" to if (reasoning == null) null else captureContent(reasoning, config, redact),
        "tool_calls" to toolCalls.map { serializeToolCall(it, config, redact) },
    )
}

// ---------- Usage / cost ----------

/** Canonical usage — provider usage ko Langfuse keys me badlo (usage_pricing ke bina ka hissa). */
data class CanonicalUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val requestCount: Int = 1,
)

/** Pricing ka nateeja — `amountUsd == null` matlab koi cost export nahi. */
data class UsageCost(val amountUsd: Double?, val status: String = "")

/** Ek pricing entry ki per-million rates. */
data class PricingEntry(
    val inputCostPerMillion: Double? = null,
    val outputCostPerMillion: Double? = null,
    val cacheReadCostPerMillion: Double? = null,
    val cacheWriteCostPerMillion: Double? = null,
)

interface UsagePricing {
    /** Subscription-included route hai? (Langfuse explicit cost ko authoritative maanta hai — isliye omit.) */
    fun isSubscriptionIncluded(model: String, provider: String, baseUrl: String): Boolean
    fun estimateCost(model: String, usage: CanonicalUsage, provider: String, baseUrl: String): UsageCost
    fun getPricingEntry(model: String, provider: String, baseUrl: String): PricingEntry?
}

/**
 * Canonical usage -> (usage_details, cost_details) (asal `_canonical_usage_and_cost`).
 * - input/output hamesha (0 bhi); baaki sirf jab tokens > 0.
 * - Subscription route ya amount==null -> koi cost nahi.
 * - Total sirf jab status != "included" aur amount > 0 (zero total kabhi export nahi).
 */
fun canonicalUsageAndCost(
    canonical: CanonicalUsage,
    provider: String,
    model: String,
    baseUrl: String,
    pricing: UsagePricing?,
): Pair<Map<String, Long>, Map<String, Double>> {
    val attrs = mapOf(
        "input_tokens" to canonical.inputTokens,
        "output_tokens" to canonical.outputTokens,
        "cache_read_tokens" to canonical.cacheReadTokens,
        "cache_write_tokens" to canonical.cacheWriteTokens,
        "reasoning_tokens" to canonical.reasoningTokens,
    )
    val usageDetails = LinkedHashMap<String, Long>()
    for ((key, attr, _) in LANGFUSE_USAGE_FIELDS) {
        val tokens = attrs[attr] ?: 0L
        if (tokens != 0L || key in listOf("input", "output")) usageDetails[key] = tokens
    }
    val costDetails = LinkedHashMap<String, Double>()
    if (pricing == null) return usageDetails to costDetails
    if (pricing.isSubscriptionIncluded(model, provider, baseUrl)) return usageDetails to costDetails
    val cost = try {
        pricing.estimateCost(model, canonical, provider, baseUrl)
    } catch (_: Exception) {
        return usageDetails to costDetails
    }
    if (cost.amountUsd == null) return usageDetails to costDetails
    if (cost.status != "included" && cost.amountUsd > 0) costDetails["total"] = cost.amountUsd
    val entry = try {
        pricing.getPricingEntry(model, provider, baseUrl)
    } catch (_: Exception) {
        null
    }
    if (entry != null) {
        val rates = mapOf(
            "input_cost_per_million" to entry.inputCostPerMillion,
            "output_cost_per_million" to entry.outputCostPerMillion,
            "cache_read_cost_per_million" to entry.cacheReadCostPerMillion,
            "cache_write_cost_per_million" to entry.cacheWriteCostPerMillion,
        )
        for ((key, attr, rateAttr) in LANGFUSE_USAGE_FIELDS) {
            val rate = if (rateAttr != null) rates[rateAttr] else null
            val tokens = attrs[attr] ?: 0L
            if (rate != null && tokens != 0L) costDetails[key] = tokens.toDouble() * rate / 1_000_000.0
        }
    }
    return usageDetails to costDetails
}

// ---------- Trace state ----------

/** Ek turn ka live trace state (asal `TraceState`). */
class LangfuseTraceState(
    val traceId: String,
    val traceKey: String,
    var lastUpdatedAt: Long = System.currentTimeMillis(),
) {
    val generations: MutableMap<String, String> = LinkedHashMap() // requestKey -> observationId
    val tools: MutableMap<String, String> = LinkedHashMap() // toolCallId -> observationId
    val pendingToolsByName: MutableMap<String, MutableList<String>> = LinkedHashMap()
    val turnToolCalls: MutableList<Map<String, Any?>> = mutableListOf()
    val subagents: MutableMap<String, String> = LinkedHashMap() // childSessionId -> observationId
    val moaEmitted: MutableSet<String> = LinkedHashSet()
}

/**
 * Live trace states — 256 ki ceiling; upar jaane par sabse purani
 * least-recently-updated evict hoti hain (asal `_get_or_start_state_locked`).
 */
class LangfuseTraceStore(private val maxStates: Int = LANGFUSE_MAX_TRACE_STATE) {
    private val states: MutableMap<String, LangfuseTraceState> = LinkedHashMap()

    fun getOrStart(key: String, traceId: String): Pair<LangfuseTraceState, List<String>> {
        val existing = states[key]
        if (existing != null) {
            existing.lastUpdatedAt = System.currentTimeMillis()
            return existing to emptyList()
        }
        val evicted = mutableListOf<String>()
        val over = states.size - (maxStates - 1)
        if (over > 0) {
            val sorted = states.entries.sortedBy { it.value.lastUpdatedAt }
            for ((k, _) in sorted.take(over)) {
                states.remove(k)
                evicted.add(k)
            }
        }
        val state = LangfuseTraceState(traceId = traceId, traceKey = key)
        states[key] = state
        return state to evicted
    }

    fun get(key: String): LangfuseTraceState? = states[key]

    fun stateForTurn(turnId: String): LangfuseTraceState? {
        if (turnId.isEmpty()) return null
        val suffix = ":turn:$turnId"
        return states.values.firstOrNull { it.traceKey.endsWith(suffix) }
    }

    fun pop(key: String): LangfuseTraceState? = states.remove(key)

    fun keys(): Set<String> = states.keys.toSet()

    fun size(): Int = states.size
}

/** MoA advisor fan-out ka fingerprint — dobara emit rokne ke liye (asal `_emit_moa_reference_generations`). */
fun moaFingerprint(references: List<Map<String, Any?>>): String {
    // Python json.dumps(..., sort_keys=True, default=str) jaisa — list of lists.
    fun j(v: Any?): String = when (v) {
        null -> "null"
        is Boolean -> if (v) "true" else "false"
        is Number -> v.toString()
        is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        is List<*> -> "[" + v.joinToString(", ") { j(it) } + "]"
        is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
            .joinToString(", ") { (k, vv) -> "\"$k\": ${j(vv)}" } + "}"
        else -> "\"" + v.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
    val rows = references.filterIsInstance<Map<String, Any?>>().map { r ->
        @Suppress("UNCHECKED_CAST")
        val usage = r["usage"] as? Map<String, Any?>
        listOf(r["label"], r["model"], usage?.get("output_tokens"))
    }
    return j(rows)
}

// ---------- Ingestion client (v2 API) ----------

/** Langfuse ingestion HTTP seam — test me fake, production me OkHttp. */
fun interface LangfuseHttpClient {
    /** `POST {baseUrl}/api/public/ingestion` — batch events; `false` = transport fail. */
    fun postBatch(settings: LangfuseClientSettings, bodyJson: String): Boolean
}

/** Ingestion event — trace/span/generation create/update. */
data class LangfuseEvent(val type: String, val body: Map<String, Any?>) {
    fun toJson(): String = LANGFUSE_JSON.encodeToString(JsonElement.serializer(), langfuseJ(body))
}

/** Trace id — seed se deterministic UUID (asal `create_trace_id(seed=...)` jaisa). */
fun langfuseTraceId(seed: String): String = UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()

/**
 * V2 ingestion events banao + bhejo. Har event: `{"id", "timestamp", "type", "body"}`.
 * Asal SDK `start_as_current_observation` / `update` / `end` ka HTTP roop hai.
 */
class LangfuseIngestion(
    private val settings: LangfuseClientSettings,
    private val http: LangfuseHttpClient,
) {
    private var counter: Long = 0

    private fun eventId(): String {
        counter++
        return "evt-$counter-${System.currentTimeMillis()}"
    }

    fun send(events: List<LangfuseEvent>): Boolean {
        if (events.isEmpty()) return true
        val batch = buildJsonObject {
            put("batch", JsonArray(events.map { e ->
                buildJsonObject {
                    put("id", e.type + "-" + eventId())
                    put("timestamp", java.time.Instant.now().toString())
                    put("type", e.type)
                    put("body", langfuseJ(e.body))
                }
            }))
        }
        val json = LANGFUSE_JSON.encodeToString(JsonElement.serializer(), batch)
        return try {
            http.postBatch(settings, json)
        } catch (_: Exception) {
            false
        }
    }

    fun traceCreate(traceId: String, name: String, input: Any?, metadata: Map<String, Any?>, sessionId: String?): LangfuseEvent {
        val body = LinkedHashMap<String, Any?>()
        body["id"] = traceId
        body["name"] = name
        body["timestamp"] = java.time.Instant.now().toString()
        if (input != null) body["input"] = input
        body["metadata"] = metadata
        if (!sessionId.isNullOrEmpty()) body["sessionId"] = sessionId
        return LangfuseEvent("trace-create", body)
    }

    fun observationCreate(
        type: String,
        traceId: String,
        observationId: String,
        name: String,
        input: Any?,
        metadata: Map<String, Any?>,
        model: String? = null,
        modelParameters: Map<String, Any?>? = null,
        parentObservationId: String? = null,
    ): LangfuseEvent {
        val body = LinkedHashMap<String, Any?>()
        body["id"] = observationId
        body["traceId"] = traceId
        body["type"] = type
        body["name"] = name
        body["startTime"] = java.time.Instant.now().toString()
        if (input != null) body["input"] = input
        body["metadata"] = metadata
        if (model != null) body["model"] = model
        if (modelParameters != null) body["modelParameters"] = modelParameters
        if (parentObservationId != null) body["parentObservationId"] = parentObservationId
        return LangfuseEvent("observation-create", body)
    }

    fun observationUpdate(
        traceId: String,
        observationId: String,
        output: Any? = null,
        metadata: Map<String, Any?>? = null,
        usageDetails: Map<String, Any?>? = null,
        costDetails: Map<String, Any?>? = null,
        level: String? = null,
        statusMessage: String? = null,
        endTime: String? = null,
    ): LangfuseEvent {
        val body = LinkedHashMap<String, Any?>()
        body["id"] = observationId
        body["traceId"] = traceId
        if (output != null) body["output"] = output
        if (metadata != null) body["metadata"] = metadata
        if (usageDetails != null) body["usageDetails"] = usageDetails
        if (costDetails != null) body["costDetails"] = costDetails
        if (level != null) body["level"] = level
        if (statusMessage != null) body["statusMessage"] = statusMessage
        body["endTime"] = endTime ?: java.time.Instant.now().toString()
        return LangfuseEvent("observation-update", body)
    }

    fun traceUpdate(traceId: String, output: Any?): LangfuseEvent {
        val body = LinkedHashMap<String, Any?>()
        body["id"] = traceId
        if (output != null) body["output"] = output
        return LangfuseEvent("trace-create", body)
    }
}

// ---------- Tracer (hooks) ----------

/**
 * Hook-level tracer — asal `on_pre_llm_request` / `on_post_llm_call` /
 * `on_pre_tool_call` / `on_post_tool_call` / `on_api_request_error` /
 * `on_session_finalize` / `on_subagent_start|stop` ka Android roop.
 * State machine wahi hai (generations/tools/pending/subagents/MoA dedup);
 * har step fail-open hai — client null ho toh sab no-op.
 */
class LangfuseTracer(
    private val config: LangfuseConfig,
    private val redact: (String) -> String,
    private val settings: LangfuseClientSettings?,
    http: LangfuseHttpClient? = null,
) {
    private val ingestion: LangfuseIngestion? = if (settings != null && http != null) LangfuseIngestion(settings, http) else null
    private val store = LangfuseTraceStore()
    private val lock = Any()

    fun store(): LangfuseTraceStore = store

    private fun clientAndKey(taskId: String, sessionId: String, turnId: String, apiRequestId: String): Pair<LangfuseIngestion?, String> {
        if (ingestion == null) return null to ""
        return ingestion to langfuseTraceKey(taskId, sessionId, turnId, apiRequestId)
    }

    private fun startRoot(
        taskKey: String,
        taskId: String,
        sessionId: String,
        platform: String,
        provider: String,
        model: String,
        apiMode: String,
        messages: List<Map<String, Any?>>,
    ): LangfuseTraceState {
        val seed = "${sessionId.ifEmpty { "sessionless" }}::${taskId.ifEmpty { taskKey }}"
        val traceId = langfuseTraceId(seed)
        val lastUser = messages.lastOrNull { it["role"] == "user" }
        val traceInput = lastUser?.let { mapOf("role" to "user", "content" to captureContent(it["content"], config, redact)) }
        val metadata = mapOf<String, Any?>(
            "source" to "hermes", "task_id" to taskId, "platform" to platform,
            "provider" to provider, "model" to model, "api_mode" to apiMode,
            "capture_mode" to config.captureMode(),
        )
        val (state, _) = synchronized(lock) { store.getOrStart(taskKey, traceId) }
        ingestion?.send(listOf(ingestion.traceCreate(traceId, "Hermes turn", traceInput, metadata, sessionId.ifEmpty { null })))
        return state
    }

    /** `pre_api_request` — generation kholo (asal `on_pre_llm_request`). */
    fun onPreLlmRequest(
        taskId: String = "", sessionId: String = "", platform: String = "", model: String = "",
        provider: String = "", baseUrl: String = "", apiMode: String = "", apiCallCount: Int = 0,
        requestMessages: Any? = null, messages: Any? = null, messageCount: Int = 0,
        approxInputTokens: Int = 0, conversationHistory: Any? = null, userMessage: Any? = null,
        turnId: String = "", apiRequestId: String = "", systemPrompt: Any? = null,
    ) {
        val (ing, taskKey) = clientAndKey(taskId, sessionId, turnId, apiRequestId)
        if (ing == null) return
        val inputMessages = coerceRequestMessages(requestMessages, messages, conversationHistory, userMessage)
        val langfuseInput = messagesForLangfuseInput(requestMessages = inputMessages, systemPrompt = systemPrompt, config = config, redact = redact)
        val hasSystem = langfuseInput.isNotEmpty() && langfuseInput[0]["role"] == "system"
        val systemChars = if (hasSystem) (langfuseInput[0]["content"] as? String)?.length ?: 0 else 0
        val reqKey = langfuseRequestKey(apiCallCount)
        val state = synchronized(lock) { store.get(taskKey) }
            ?: startRoot(taskKey, taskId, sessionId, platform, provider, model, apiMode, inputMessages)
        synchronized(lock) {
            // Pehle se khula generation band karo (asal: pop + end).
            state.generations.remove(reqKey)
            val genId = langfuseTraceId("$taskKey:gen:$reqKey:${System.nanoTime()}")
            val genMetadata = LinkedHashMap<String, Any?>(
                mapOf(
                    "provider" to provider, "platform" to platform, "api_mode" to apiMode,
                    "base_url" to baseUrl, "message_count" to messageCount,
                    "approx_input_tokens" to approxInputTokens,
                ),
            )
            if (systemChars > 0) genMetadata["system_prompt_chars"] = systemChars
            state.generations[reqKey] = genId
            ing.send(
                listOf(
                    ing.observationCreate(
                        "GENERATION", state.traceId, genId, "LLM call $apiCallCount",
                        langfuseInput, genMetadata, model = model,
                        modelParameters = mapOf("api_mode" to apiMode, "provider" to provider),
                    ),
                ),
            )
        }
    }

    /** `post_api_request` — generation band karo, usage/cost lagao (asal `on_post_llm_call`). */
    fun onPostLlmCall(
        taskId: String = "", sessionId: String = "", provider: String = "", baseUrl: String = "",
        apiMode: String = "", model: String = "", apiCallCount: Int = 0,
        assistantMessage: Map<String, Any?>? = null, apiDuration: Double = 0.0,
        finishReason: String = "", usage: CanonicalUsage? = null,
        assistantContentChars: Int = 0, assistantToolCallCount: Int = 0,
        assistantResponse: Any? = null, turnId: String = "", apiRequestId: String = "",
        moaReferences: List<Map<String, Any?>>? = null, pricing: UsagePricing? = null,
    ) {
        val (ing, taskKey) = clientAndKey(taskId, sessionId, turnId, apiRequestId)
        if (ing == null) return
        val state: LangfuseTraceState?
        val genId: String?
        synchronized(lock) {
            state = store.get(taskKey)
            genId = state?.generations?.remove(langfuseRequestKey(apiCallCount))
        }
        if (state == null || genId == null) return
        if (!moaReferences.isNullOrEmpty()) emitMoaReferences(state, ing, moaReferences)
        val output: Map<String, Any?> = when {
            assistantMessage != null -> serializeAssistantMessage(assistantMessage, config, redact)
            assistantResponse != null -> mapOf(
                "content" to captureContent(assistantResponse, config, redact),
                "reasoning" to null, "tool_calls" to emptyList<Any?>(),
            )
            else -> mapOf(
                "content" to if (assistantContentChars > 0) "[$assistantContentChars chars]" else null,
                "reasoning" to null,
                "tool_calls" to (0 until assistantToolCallCount).map { mapOf("id" to "tc_$it") },
            )
        }
        @Suppress("UNCHECKED_CAST")
        val toolCalls = (output["tool_calls"] as? List<Map<String, Any?>>) ?: emptyList()
        if (toolCalls.isNotEmpty()) {
            synchronized(lock) { state.turnToolCalls.addAll(toolCalls) }
        }
        val (usageDetails, costDetails) = if (usage != null) {
            canonicalUsageAndCost(usage, provider, model, baseUrl, pricing)
        } else {
            emptyMap<String, Long>() to emptyMap<String, Double>()
        }
        val genMetadata = LinkedHashMap<String, Any?>()
        genMetadata["tool_call_count"] = toolCalls.size.takeIf { it > 0 } ?: assistantToolCallCount
        genMetadata.putAll(langfuseDurationMeta(apiDuration))
        if (finishReason.isNotEmpty()) genMetadata["finish_reason"] = finishReason
        ing.send(
            listOf(
                ing.observationUpdate(
                    state.traceId, genId, output = output, metadata = genMetadata,
                    usageDetails = usageDetails.ifEmpty { null },
                    costDetails = costDetails.ifEmpty { null },
                ),
            ),
        )
        val hasTools = (assistantMessage?.get("tool_calls") as? List<*>)?.isNotEmpty() == true || assistantToolCallCount > 0
        if (!hasTools && output["content"] != null) finishTrace(taskKey, output)
    }

    private fun emitMoaReferences(state: LangfuseTraceState, ing: LangfuseIngestion, references: List<Map<String, Any?>>) {
        if (references.isEmpty()) return
        val fingerprint = moaFingerprint(references)
        synchronized(lock) {
            if (fingerprint in state.moaEmitted) return
            state.moaEmitted.add(fingerprint)
        }
        for (ref in references) {
            @Suppress("UNCHECKED_CAST")
            val usage = ref["usage"] as? Map<String, Any?>
            val usageDetails = LinkedHashMap<String, Any?>()
            if (usage != null) {
                for ((key, attr, _) in LANGFUSE_USAGE_FIELDS) {
                    val v = usage[attr]
                    if (v != null) usageDetails[key] = v
                }
            }
            val costUsd = ref["cost_usd"]
            val costDetails = if (costUsd is Number) mapOf<String, Any?>("total" to costUsd.toDouble()) else null
            val label = ref["label"] as? String ?: "advisor"
            val metadata = LinkedHashMap<String, Any?>(
                mapOf("moa_role" to "reference", "label" to label),
            )
            for (k in listOf("provider", "cost_status", "cost_source", "temperature")) {
                if (ref[k] != null) metadata[k] = ref[k]
            }
            val obsId = langfuseTraceId("${state.traceId}:moa:$label:${System.nanoTime()}")
            ing.send(
                listOf(
                    ing.observationCreate(
                        "GENERATION", state.traceId, obsId, "MoA advisor: $label",
                        null, metadata, model = ref["model"] as? String,
                    ),
                    ing.observationUpdate(
                        state.traceId, obsId,
                        output = captureContent(ref["output"], config, redact),
                        usageDetails = usageDetails.ifEmpty { null },
                        costDetails = costDetails, metadata = metadata,
                    ),
                ),
            )
        }
    }

    /** `pre_tool_call` — tool observation kholo. */
    fun onPreToolCall(
        toolName: String = "", args: Any? = null, taskId: String = "",
        sessionId: String = "", toolCallId: String = "",
        turnId: String = "", apiRequestId: String = "",
    ) {
        val (ing, taskKey) = clientAndKey(taskId, sessionId, turnId, apiRequestId)
        if (ing == null) return
        synchronized(lock) {
            val state = store.get(taskKey) ?: return
            val obsId = langfuseTraceId("$taskKey:tool:$toolName:${toolCallId.ifEmpty { System.nanoTime().toString() }}")
            val metadata = mapOf<String, Any?>("tool_name" to toolName, "tool_call_id" to toolCallId)
            if (toolCallId.isNotEmpty()) state.tools[toolCallId] = obsId
            else state.pendingToolsByName.getOrPut(toolName) { mutableListOf() }.add(obsId)
            ing.send(
                listOf(
                    ing.observationCreate(
                        "SPAN", state.traceId, obsId, "Tool: $toolName",
                        captureContent(args, config, redact), metadata,
                    ),
                ),
            )
        }
    }

    /** `post_tool_call` — tool observation band karo + result backfill. */
    fun onPostToolCall(
        toolName: String = "", args: Any? = null, result: Any? = null,
        taskId: String = "", sessionId: String = "", toolCallId: String = "",
        turnId: String = "", apiRequestId: String = "",
    ) {
        val (ing, taskKey) = clientAndKey(taskId, sessionId, turnId, apiRequestId)
        if (ing == null) return
        val state: LangfuseTraceState?
        val obsId: String?
        synchronized(lock) {
            state = store.get(taskKey)
            if (state == null) return
            obsId = if (toolCallId.isNotEmpty()) {
                state.tools.remove(toolCallId)
            } else {
                val queue = state.pendingToolsByName[toolName]
                val first = queue?.removeFirstOrNull()
                if (queue != null && queue.isEmpty()) state.pendingToolsByName.remove(toolName)
                first
            }
        }
        if (state == null || obsId == null) return
        val safeResult = captureContent(result, config, redact, toolResultOf = toolName to (args as? Map<String, Any?>))
        if (toolCallId.isNotEmpty()) {
            synchronized(lock) {
                val call = state.turnToolCalls.lastOrNull { it["id"] == toolCallId }
                @Suppress("UNCHECKED_CAST")
                (call as? MutableMap<String, Any?>)?.set("output", safeResult)
                @Suppress("UNCHECKED_CAST")
                ((call?.get("function")) as? MutableMap<String, Any?>)?.set("output", safeResult)
            }
        }
        ing.send(
            listOf(
                ing.observationUpdate(
                    state.traceId, obsId, output = safeResult,
                    metadata = mapOf(
                        "tool_name" to toolName,
                        "args" to captureContent(args, config, redact, parseJsonStrings = true),
                    ),
                ),
            ),
        )
    }

    /** `api_request_error` — generation ERROR band karo; non-retryable ho toh turn khatm. */
    fun onApiRequestError(
        taskId: String = "", sessionId: String = "", apiCallCount: Int = 0,
        apiDuration: Double = 0.0, statusCode: Any? = null, retryCount: Any? = null,
        maxRetries: Any? = null, retryable: Any? = null, reason: Any? = null, error: Map<String, Any?>? = null,
        turnId: String = "", apiRequestId: String = "",
    ) {
        val (ing, taskKey) = clientAndKey(taskId, sessionId, turnId, apiRequestId)
        if (ing == null) return
        val state: LangfuseTraceState?
        val genId: String?
        synchronized(lock) {
            state = store.get(taskKey)
            genId = state?.generations?.remove(langfuseRequestKey(apiCallCount))
        }
        if (state == null) return
        val errorType = error?.get("type")?.toString() ?: ""
        val errorMessage = error?.get("message")?.toString() ?: ""
        val errorMetadata = LinkedHashMap<String, Any?>()
        errorMetadata["error"] = true
        errorMetadata["error_type"] = errorType
        errorMetadata["error_message"] = captureContent(errorMessage, config, redact)
        if (statusCode != null) errorMetadata["status_code"] = statusCode
        if (retryCount != null) errorMetadata["retry_count"] = retryCount
        if (maxRetries != null) errorMetadata["max_retries"] = maxRetries
        if (retryable != null) errorMetadata["retryable"] = retryable
        if (reason != null) errorMetadata["reason"] = reason.toString()
        errorMetadata.putAll(langfuseDurationMeta(apiDuration))
        if (genId != null) {
            ing.send(
                listOf(
                    ing.observationUpdate(
                        state.traceId, genId, metadata = errorMetadata,
                        level = "ERROR", statusMessage = (errorType.ifEmpty { "api_request_error" }).take(200),
                    ),
                ),
            )
        }
        if (retryable == false) {
            finishTrace(taskKey, mapOf("error" to errorMetadata))
        } else {
            state.lastUpdatedAt = System.currentTimeMillis()
        }
    }

    /** Turn khatm karo — root trace output lagakar (asal `_finish_trace`). */
    fun finishTrace(taskKey: String, output: Any? = null) {
        val ing = ingestion ?: return
        val state = synchronized(lock) { store.pop(taskKey) } ?: return
        val finalOutput: Any? = if (state.turnToolCalls.isNotEmpty()) {
            when (output) {
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    val m = (output as Map<String, Any?>).toMutableMap()
                    m["tool_calls"] = state.turnToolCalls.toList()
                    m
                }
                else -> mapOf("content" to output, "tool_calls" to state.turnToolCalls.toList())
            }
        } else {
            output
        }
        if (finalOutput != null) {
            ing.send(listOf(ing.traceUpdate(state.traceId, finalOutput)))
        }
    }

    /** Session-end boundary — khule traces band karo (asal `on_session_finalize`). */
    fun onSessionFinalize(sessionId: String = "") {
        if (ingestion == null) return
        val fragments = listOf("session:$sessionId", "task:$sessionId")
        val keys = synchronized(lock) {
            store.keys().filter { sessionId.isEmpty() || it == sessionId || fragments.any { f -> f in it } }
        }
        for (key in keys) finishTrace(key)
    }
}
