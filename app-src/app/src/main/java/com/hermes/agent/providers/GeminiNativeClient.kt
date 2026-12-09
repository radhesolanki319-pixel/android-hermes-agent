package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Gemini native adapter — §1 `gemini_native` wala hissa.
 *
 * Asal roop: Hermes ke `agent/gemini_native_adapter.py` +
 * `agent/gemini_schema.py` ka seedha Kotlin port — SDK nahi,
 * kachcha HTTP (OkHttp), bilkul [AnthropicClient] /
 * [CodexResponsesClient] ki tarah. Wire:
 * `POST {base}/models/{model}:generateContent` (streaming:
 * `:streamGenerateContent?alt=sse`), header `x-goog-api-key`.
 *
 * ⭐ Routing ki asal soch (Python se hu-ba-hu): `gemini` provider
 * apna api_mode `chat_completions` hi rakhta hai — agent loop
 * OpenAI-roop me hi rehta hai; native client sirf tab badal kar
 * lagta hai jab base URL Gemini ki native REST API wala ho
 * (`generativelanguage.googleapis.com`, `/openai` suffix ke bina,
 * ya Vertex AI express-mode `aiplatform.googleapis.com` bina
 * `/projects/` ke) — asal `is_native_gemini_base_url` +
 * `agent_runtime_helpers._gemini_native_client`. Is app me wahi
 * faisla [ApiModeResolver] ki ladder ke aakhir me hota hai
 * (chat_completions nikalne wali har jagah par) aur natija
 * [ApiModes.GEMINI_NATIVE] bankar [ResolvedCall.apiMode] me aata
 * hai; loop sirf wahi dekh kar client chun-ta hai.
 *
 * Interface jaan-boojh kar [OpenAiClient] jaisa rakha hai
 * (`chatCompletion` / `chatCompletionChunkStream`, wahi
 * [ChatCompletionRequest] andar, wahi [ChatCompletionResponse]
 * bahar) taaki agent loop ka retry / empty-guard /
 * credential-pool / think-scrubber saara saajha rahe.
 *
 * Pakke niyam:
 * - Key sirf caller deta hai (Settings/Keystore se) — yaha koi
 *   key rakhi/baked nahi hoti. Key na ho toh call wahi rukti hai
 *   (asal client bhi bina key ke banta hi nahi —
 *   `_MISSING_KEY_ERROR`); baked key kabhi nahi.
 * - Model sirf user ke chune hue naam se — [GeminiNativeRoutes
 *   .bareGeminiModelId] sirf `google/` / `gemini/` prefix ki
 *   safai hai, koi default model nahi.
 * - `max_tokens` na ho toh Gemini ki published ceiling (65535)
 *   lagti hai — asal `GEMINI_DEFAULT_MAX_OUTPUT_TOKENS` (native
 *   API ka apna default bahut chhota hai aur jawab kaat deta
 *   hai); yeh "default model" nahi, sirf token seema hai.
 */

// ------------------------------------------------------------------
// Base URL pehchan + safai — asal module-level functions
// ------------------------------------------------------------------

object GeminiNativeRoutes {

    /** Asal `DEFAULT_GEMINI_BASE_URL` (Google AI Studio native). */
    const val DEFAULT_GEMINI_BASE_URL =
        "https://generativelanguage.googleapis.com/v1beta"

    /** Asal `VERTEX_EXPRESS_BASE_URL` — sirf pehchan ke liye. */
    const val VERTEX_EXPRESS_BASE_URL =
        "https://aiplatform.googleapis.com/v1beta1/publishers/google"

    private val API_VERSION_SEGMENT =
        Regex("^v\\d+(?:alpha|beta)?\\d*$", RegexOption.IGNORE_CASE)

    private val OPENAI_SUFFIX = Regex("/openai$", RegexOption.IGNORE_CASE)

    /**
     * Vertex AI express-mode base ki pehchan (asal
     * `is_vertex_express_base_url`): aiplatform host, par
     * `/projects/` wala rasta NAHI — woh OAuth Vertex provider
     * ka OpenAI-compatible endpoint hai aur native adapter se
     * bahar rehta hai.
     */
    fun isVertexExpressBaseUrl(baseUrl: String?): Boolean {
        val normalized = (baseUrl ?: "").trim().lowercase()
        return "aiplatform.googleapis.com" in normalized &&
            "/projects/" !in normalized
    }

    /**
     * Native base URL ki safai (asal `normalize_gemini_base_url`):
     * trailing slash aur `/openai` suffix hat-ta hai; aakhir me
     * API version segment (`v1` / `v1beta` / `v1alpha` ...) na ho
     * toh `/v1beta` judta hai; khaali input par default base.
     * Vertex express base `.../publishers/google` roop me poora
     * hota hai. Key kabhi routing nahi tay karti — express key
     * aiplatform tak sirf is base config se pahunchti hai.
     */
    fun normalizeGeminiBaseUrl(baseUrl: String?): String {
        var trimmed = (baseUrl ?: "").trim().trimEnd('/')
        trimmed = trimmed.replace(OPENAI_SUFFIX, "").trimEnd('/')
        if (trimmed.isEmpty()) trimmed = DEFAULT_GEMINI_BASE_URL
        if (isVertexExpressBaseUrl(trimmed)) {
            if (trimmed.lowercase().endsWith("/publishers/google")) {
                return trimmed
            }
            val last = trimmed.substringAfterLast("/")
            if (!API_VERSION_SEGMENT.matches(last)) {
                trimmed = "$trimmed/v1beta1"
            }
            return "$trimmed/publishers/google"
        }
        val last = trimmed.substringAfterLast("/")
        if (API_VERSION_SEGMENT.matches(last)) return trimmed
        return "$trimmed/v1beta"
    }

    /**
     * Endpoint Gemini ki native REST API bolta hai ya nahi
     * (asal `is_native_gemini_base_url`) — `/openai` par khatm
     * hone wala roop hamesha OpenAI-compatible hai.
     */
    fun isNativeGeminiBaseUrl(baseUrl: String?): Boolean {
        val normalized = (baseUrl ?: "").trim().trimEnd('/').lowercase()
        if (normalized.endsWith("/openai")) return false
        return "generativelanguage.googleapis.com" in normalized ||
            isVertexExpressBaseUrl(normalized)
    }

    /**
     * `parametersJsonSchema` sirf generativelanguage ke `v1beta`
     * surface par hai (asal
     * `gemini_accepts_parameters_json_schema`); baaki versions /
     * proxies ko legacy `parameters` subset milta hai.
     */
    fun geminiAcceptsParametersJsonSchema(baseUrl: String?): Boolean {
        val normalized = (baseUrl ?: "").trim().trimEnd('/').lowercase()
        return normalized.endsWith("/v1beta")
    }

    /** Aggregator-style model id se Gemini ka apna prefix hatao (asal `bare_gemini_model_id`). */
    fun bareGeminiModelId(model: String?): String {
        val name = (model ?: "").trim()
        for (prefix in listOf("google/", "gemini/")) {
            if (name.lowercase().startsWith(prefix)) {
                return name.substring(prefix.length).trim().ifEmpty { name }
            }
        }
        return name
    }

    /**
     * Gemini 3+ ko replayed tool calls ke liye saaf
     * functionCall/functionResponse `id` chahiye; 2.x us field
     * ko mana karta hai (asal `gemini_requires_tool_call_ids`).
     * Gemini 3+ multimodal functionResponse parts bhi leta hai.
     */
    fun geminiRequiresToolCallIds(model: String?): Boolean {
        val match = Regex("^gemini-(\\d+)").find(bareGeminiModelId(model).lowercase())
            ?: return false
        val major = match.groupValues[1].toIntOrNull() ?: return false
        return major >= 3
    }
}

// ------------------------------------------------------------------
// Tool schema ki safai — asal `agent/gemini_schema.py`
// ------------------------------------------------------------------

object GeminiSchema {

    /** Gemini `Schema` object ke allowed keys (asal `_GEMINI_SCHEMA_ALLOWED_KEYS`). */
    private val ALLOWED_KEYS = setOf(
        "type", "format", "title", "description", "nullable", "enum",
        "maxItems", "minItems", "properties", "required",
        "minProperties", "maxProperties", "minLength", "maxLength",
        "pattern", "example", "anyOf", "propertyOrdering",
        "default", "items", "minimum", "maximum"
    )

    /** Type ke hisaab se branch par rehne wale structural keys (asal `_GEMINI_STRUCTURAL_KEYS`). */
    private val STRUCTURAL_KEYS: Map<String, Set<String>> = linkedMapOf(
        "array" to setOf("items", "minItems", "maxItems"),
        "object" to setOf(
            "properties", "required", "minProperties", "maxProperties",
            "propertyOrdering"
        )
    )

    private val EMPTY_OBJECT_SCHEMA: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
    }

    /** `$ref` fail hone ka sanket — pakadne par asal schema jaisa hai waisa jata hai. */
    private class RefInlineException : Exception()

    /** `$ref` vistaar ka budget (asal `_MAX_REF_EXPANSIONS` = 256). */
    private class RefBudget(var remaining: Int = MAX_REF_EXPANSIONS)

    /**
     * Legacy `parameters` ke liye safai (asal
     * `sanitize_gemini_tool_parameters`): Gemini-compatible
     * subset; khaali natije par khaali object schema.
     */
    fun sanitizeToolParameters(parameters: JsonObject): JsonObject {
        val cleaned = sanitizeSchema(parameters)
        return if (cleaned.isEmpty()) EMPTY_OBJECT_SCHEMA else cleaned
    }

    /**
     * Ek schema node ki safai (asal `sanitize_gemini_schema`):
     * sirf documented subset bachta hai, `properties` / `items`
     * / `anyOf` andar tak saaf hote hain, `type: [...]` array
     * anyOf/nullable me badalta hai, integer/number/boolean
     * `enum` ke entries string bante hain, aur `required` sirf
     * unhi naamo ka rehta hai jo `properties` me sach me hain
     * (ek kharab tool schema poori request 400 kar deta hai).
     */
    fun sanitizeSchema(schema: JsonElement): JsonObject {
        if (schema !is JsonObject) return JsonObject(emptyMap())
        val cleaned = LinkedHashMap<String, JsonElement>()
        for ((key, value) in schema) {
            if (key !in ALLOWED_KEYS) continue
            when (key) {
                "properties" -> {
                    if (value is JsonObject) {
                        val props = LinkedHashMap<String, JsonElement>()
                        for ((name, sub) in value) {
                            props[name] = sanitizeSchema(sub)
                        }
                        cleaned[key] = JsonObject(props)
                    }
                }
                "items" -> cleaned[key] = sanitizeSchema(value)
                "anyOf" -> {
                    if (value is JsonArray) {
                        cleaned[key] = JsonArray(
                            value.filterIsInstance<JsonObject>()
                                .map { sanitizeSchema(it) }
                        )
                    }
                }
                else -> cleaned[key] = value
            }
        }
        // `type: [...]` union array — Gemini array type nahi leta.
        val typeValue = cleaned["type"]
        if (typeValue is JsonArray) {
            cleaned.remove("type")
            normalizeGeminiTypeArray(typeValue, cleaned)
        }
        // Enum entries hamesha string (declared type waisa hi rehta hai).
        val enumValue = cleaned["enum"]
        val typeAfter = (cleaned["type"] as? JsonPrimitive)?.contentOrNull
        if (enumValue is JsonArray &&
            (typeValue is JsonArray || typeAfter in ENUM_STRINGIFY_TYPES)
        ) {
            val stringified = enumValue.mapNotNull { stringifyEnumValue(it) }
                .distinct()
            if (stringified.isNotEmpty()) {
                cleaned["enum"] = JsonArray(stringified.map { JsonPrimitive(it) })
            } else {
                cleaned.remove("enum")
            }
        }
        // `required` ki jaanch `properties` ke khilaf.
        val requiredValue = cleaned["required"]
        if (requiredValue is JsonArray) {
            val propNames = (cleaned["properties"] as? JsonObject)?.keys
                ?: emptySet()
            val valid = requiredValue.filter { el ->
                val p = el as? JsonPrimitive
                p != null && p.isString && p.content in propNames
            }
            if (valid.isEmpty()) {
                cleaned.remove("required")
            } else if (valid.size != requiredValue.size) {
                cleaned["required"] = JsonArray(valid)
            }
        }
        return JsonObject(cleaned)
    }

    /**
     * `type: [...]` ko Gemini roop me badlo (asal
     * `_normalize_gemini_type_array` + `tools/schema_sanitizer`
     * ka `_normalize_type_array`): ek non-null type → `type: X`
     * (+ `null` ho toh nullable); kai → har branch ke saath
     * `anyOf`, aur branch-local structural constraints branch
     * par hi rehte hain (typeless parent par Gemini mana
     * karta hai).
     */
    private fun normalizeGeminiTypeArray(
        typeArray: JsonArray,
        cleaned: LinkedHashMap<String, JsonElement>
    ) {
        val derived = LinkedHashMap<String, JsonElement>()
        normalizeTypeArray(typeArray, derived)
        val derivedAnyOf = derived["anyOf"] as? JsonArray
        if (derivedAnyOf != null) {
            val constraints = LinkedHashMap<String, JsonElement>()
            (cleaned["anyOf"] as? JsonArray)?.let { constraints["anyOf"] = it }
            val structural = LinkedHashMap<String, JsonElement>()
            for (keys in STRUCTURAL_KEYS.values) {
                for (key in keys) {
                    cleaned.remove(key)?.let { structural[key] = it }
                }
            }
            cleaned["anyOf"] = JsonArray(derivedAnyOf.map { branchEl ->
                val branch = branchEl as? JsonObject ?: JsonObject(emptyMap())
                val branchType =
                    (branch["type"] as? JsonPrimitive)?.contentOrNull
                val merged = LinkedHashMap<String, JsonElement>()
                for ((k, v) in branch) merged[k] = v
                for ((k, v) in constraints) merged[k] = v
                val allowed = STRUCTURAL_KEYS[branchType] ?: emptySet()
                for ((k, v) in structural) {
                    if (k in allowed) merged[k] = v
                }
                sanitizeSchema(JsonObject(merged))
            })
        } else {
            derived["type"]?.let { cleaned["type"] = it }
        }
        val nullable = derived["nullable"] as? JsonPrimitive
        if (nullable?.booleanOrNull == true) {
            cleaned["nullable"] = JsonPrimitive(true)
        }
    }

    /** Seedha type-array normalization (asal `_normalize_type_array`). */
    private fun normalizeTypeArray(
        value: JsonArray,
        out: LinkedHashMap<String, JsonElement>
    ) {
        val hasNull = value.any { el ->
            val p = el as? JsonPrimitive
            p != null && p.isString && p.content == "null"
        }
        val nonNull = value.mapNotNull { el ->
            val p = el as? JsonPrimitive
            if (p == null || !p.isString) {
                null
            } else {
                p.content.takeIf { it != "null" }
            }
        }
        if (nonNull.isEmpty()) {
            out["type"] = JsonPrimitive(if (hasNull) "null" else "object")
            return
        }
        if (nonNull.size == 1) {
            out["type"] = JsonPrimitive(nonNull[0])
        } else {
            out["anyOf"] = JsonArray(nonNull.map { t ->
                buildJsonObject { put("type", t) }
            })
        }
        if (hasNull && "nullable" !in out) {
            out["nullable"] = JsonPrimitive(true)
        }
    }

    /** Enum entry ka Gemini-safe string roop; na bane toh null (asal `_stringify_enum_value`). */
    private fun stringifyEnumValue(item: JsonElement): String? {
        if (item is JsonNull) return null
        val p = item as? JsonPrimitive ?: return null
        return when {
            p.booleanOrNull != null -> if (p.booleanOrNull == true) "true" else "false"
            p.isString -> p.content
            else -> p.content // number ka kachcha literal (Python str(int/float) ke barabar)
        }
    }

    /**
     * Full JSON Schema `parametersJsonSchema` ke liye (asal
     * `prepare_gemini_tool_parameters`): root `$schema` hat-ta
     * hai, same-document `$ref` inline hote hain (Google
     * reference indirection mana karta hai), object root pakka
     * rehta hai. Jin references ka hal na nikle, woh schema
     * jaisa hai waisa jata hai taaki provider asal pareshani
     * ka naam le.
     */
    fun prepareToolParameters(parameters: JsonElement?): JsonObject {
        if (parameters !is JsonObject || parameters.isEmpty()) {
            return EMPTY_OBJECT_SCHEMA
        }
        val working = LinkedHashMap<String, JsonElement>()
        for ((k, v) in parameters) {
            if (k != "\$schema") working[k] = v
        }
        val workingObj = JsonObject(working)
        val inlined = try {
            inlineRefs(workingObj, workingObj, RefBudget(), emptyList())
        } catch (e: RefInlineException) {
            return workingObj
        }
        var result = inlined as? JsonObject ?: return workingObj
        val withoutDefs = LinkedHashMap<String, JsonElement>()
        for ((k, v) in result) {
            if (k != "\$defs" && k != "definitions") withoutDefs[k] = v
        }
        result = JsonObject(withoutDefs)
        if (result.isEmpty()) return EMPTY_OBJECT_SCHEMA
        val type = (result["type"] as? JsonPrimitive)?.contentOrNull
        if (type == "object" && "properties" !in result) {
            val withProps = LinkedHashMap<String, JsonElement>()
            for ((k, v) in result) withProps[k] = v
            withProps["properties"] = JsonObject(emptyMap())
            result = JsonObject(withProps)
        }
        return result
    }

    /** Same-document JSON pointer (`#/$defs/Foo`) ka hal (asal `_resolve_local_ref`). */
    private fun resolveLocalRef(root: JsonObject, ref: String): JsonObject? {
        if (!ref.startsWith("#/")) return null
        var node: JsonElement = root
        for (rawPart in ref.substring(2).split("/")) {
            val part = rawPart.replace("~1", "/").replace("~0", "~")
            val obj = node as? JsonObject ?: return null
            node = obj[part] ?: return null
        }
        return node as? JsonObject
    }

    /**
     * `$ref` nodes ko recursively inline karo (asal
     * `_inline_refs`): circular reference, anjaan pointer ya
     * budget khatm hone par [RefInlineException] — caller asal
     * schema hi bhej deta hai. `$ref` ke sibling keys (description,
     * default ...) referenced schema par jeet-te hain.
     */
    private fun inlineRefs(
        node: JsonElement,
        root: JsonObject,
        budget: RefBudget,
        stack: List<String>
    ): JsonElement {
        return when (node) {
            is JsonArray -> JsonArray(node.map { inlineRefs(it, root, budget, stack) })
            is JsonObject -> {
                val refPrimitive = node["\$ref"] as? JsonPrimitive
                val ref = if (refPrimitive != null && refPrimitive.isString) {
                    refPrimitive.content
                } else {
                    null
                }
                if (ref == null) {
                    val out = LinkedHashMap<String, JsonElement>()
                    for ((k, v) in node) out[k] = inlineRefs(v, root, budget, stack)
                    JsonObject(out)
                } else {
                    if (ref in stack) throw RefInlineException()
                    budget.remaining -= 1
                    if (budget.remaining < 0) throw RefInlineException()
                    val target = resolveLocalRef(root, ref)
                        ?: throw RefInlineException()
                    val inlinedTarget =
                        inlineRefs(target, root, budget, stack + ref)
                    val siblings = LinkedHashMap<String, JsonElement>()
                    for ((k, v) in node) {
                        if (k != "\$ref") siblings[k] = v
                    }
                    if (siblings.isEmpty()) {
                        inlinedTarget
                    } else {
                        val siblingInlined = inlineRefs(
                            JsonObject(siblings), root, budget, stack
                        )
                        val merged = LinkedHashMap<String, JsonElement>()
                        if (inlinedTarget is JsonObject) {
                            for ((k, v) in inlinedTarget) merged[k] = v
                        }
                        if (siblingInlined is JsonObject) {
                            for ((k, v) in siblingInlined) merged[k] = v
                        }
                        JsonObject(merged)
                    }
                }
            }
            else -> node
        }
    }

    private const val MAX_REF_EXPANSIONS = 256

    private val ENUM_STRINGIFY_TYPES = setOf("integer", "number", "boolean")
}

// ------------------------------------------------------------------
// Asli client — asal `GeminiNativeClient`
// ------------------------------------------------------------------

class GeminiNativeClient(
    private val okHttp: OkHttpClient = defaultGeminiHttpClient(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
) {

    /** Ek poora (non-streaming) generateContent call — HTTP error par exception. */
    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest
    ): ChatCompletionResponse = withContext(Dispatchers.IO) {
        val key = requireApiKey(apiKey)
        val base = GeminiNativeRoutes.normalizeGeminiBaseUrl(baseUrl)
        val model = GeminiNativeRoutes.bareGeminiModelId(request.model)
        val bodyJson = json.encodeToString(
            JsonObject.serializer(), buildRequestJson(baseUrl, request, stream = false)
        )
        val httpRequest = buildHttpRequest(
            "$base/models/$model:$GENERATE_METHOD", key, request, bodyJson,
            stream = false
        )
        okHttp.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw errorException(response, body, key, base)
            }
            val root = try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: throw OpenAiClientException(
                response.code,
                "Invalid JSON from Gemini native API: " +
                    body.take(ERROR_BODY_PREVIEW_CHARS)
            )
            normalizeResponse(root, model)
        }
    }

    /**
     * Streaming generateContent call — Gemini SSE events ko
     * OpenAI-chunk roop me badal kar Flow me deta hai (agent loop
     * ka accumulator teeno wires par ek jaisa chalta hai):
     * text parts → content delta; functionCall parts → tool-call
     * delta (Gemini har event me poore args dobara bhejta hai —
     * sirf naya suffix aage jata hai, asal `_tool_call_slot` ki
     * slot pehchan ke saath); finishReason wala event →
     * finish_reason + usage wala aakhri chunk. Thought parts
     * content me NAHI jate (is app ke DTO me reasoning ka khana
     * hi nahi hai — OpenAI wire par bhi reasoning_content nahi
     * aata; asal adapter unhe alag reasoning channel me rakhta
     * hai).
     */
    fun chatCompletionChunkStream(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest
    ): Flow<ChatCompletionResponse> = flow {
        val key = requireApiKey(apiKey)
        val base = GeminiNativeRoutes.normalizeGeminiBaseUrl(baseUrl)
        val model = GeminiNativeRoutes.bareGeminiModelId(request.model)
        val bodyJson = json.encodeToString(
            JsonObject.serializer(), buildRequestJson(baseUrl, request, stream = true)
        )
        val httpRequest = buildHttpRequest(
            "$base/models/$model:$STREAM_METHOD?alt=sse", key, request,
            bodyJson, stream = true
        )
        val response = okHttp.newCall(httpRequest).execute()
        if (!response.isSuccessful) {
            val body = response.body?.string() ?: ""
            val error = errorException(response, body, key, base)
            response.close()
            throw error
        }
        response.use {
            val reader = it.body?.charStream()?.buffered() ?: return@flow
            val state = StreamState()
            var done = false
            var line: String? = null
            while (!done && reader.readLine().also { line = it } != null) {
                when (val parsed = parseSseLine(line!!)) {
                    SseLine.Done -> done = true
                    is SseLine.Event -> {
                        for (chunk in translateStreamEvent(parsed.payload, model, state)) {
                            emit(chunk)
                        }
                    }
                    SseLine.Skip -> Unit
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Request ka Gemini-wire JSON — jaanch ke liye public,
     * [OpenAiClient.encodeRequest] ki tarah. `stream` wire par
     * nahi jata (method naam hi streaming tay karta hai), isliye
     * yeh hamesha non-streaming roop hai.
     */
    fun encodeRequest(baseUrl: String, request: ChatCompletionRequest): String =
        json.encodeToString(
            JsonObject.serializer(), buildRequestJson(baseUrl, request, stream = false)
        )

    // ------------------------------------------------------------------
    // Request banana — asal `build_gemini_request`
    // ------------------------------------------------------------------

    private fun buildRequestJson(
        baseUrl: String,
        request: ChatCompletionRequest,
        @Suppress("UNUSED_PARAMETER") stream: Boolean
    ): JsonObject {
        val normalizedBase = GeminiNativeRoutes.normalizeGeminiBaseUrl(baseUrl)
        // Gemini 3+ tool-call ids bhi maangta hai aur multimodal
        // functionResponse parts bhi leta hai.
        val isGemini3 = GeminiNativeRoutes.geminiRequiresToolCallIds(request.model)
        val (contents, systemInstruction) =
            buildGeminiContents(request.messages, isGemini3)
        val toolsJson = translateTools(
            request.tools,
            jsonSchema = GeminiNativeRoutes
                .geminiAcceptsParametersJsonSchema(normalizedBase)
        )
        val thinking = thinkingConfigFor(request)
        return buildJsonObject {
            putJsonArray("contents") { for (c in contents) add(c) }
            systemInstruction?.let { put("systemInstruction", it) }
            toolsJson?.let { put("tools", it) }
            // toolConfig: is app ke ChatCompletionRequest me
            // tool_choice hai hi nahi — asal
            // `_translate_tool_choice_to_gemini` ka input hi
            // nahi banta, isliye field bheja hi nahi jata.
            putJsonObject("generationConfig") {
                request.temperature?.let { put("temperature", it) }
                put(
                    "maxOutputTokens",
                    effectiveMaxOutputTokens(request.maxTokens, thinking)
                )
                // topP / stopSequences: request DTO me woh
                // fields hi nahi hain — nahi bheje jate.
                thinking?.let { put("thinkingConfig", it) }
            }
        }
    }

    /**
     * Is call ka thinkingConfig: pehle `extra_body` ka saaf
     * `thinking_config` / `thinkingConfig` (asal client sirf
     * wahi padhta hai — baaki OpenAI-wire extra_body keys native
     * Gemini par 400 karte hain, isliye woh yaha aate hi nahi),
     * warna profile ke reasoning_effort se bana hua (asal
     * `GeminiProfile.build_extra_body` → transports ka
     * `_build_gemini_thinking_config`)। Natija hamesha
     * `_normalize_thinking_config` se guzarta hai.
     */
    private fun thinkingConfigFor(request: ChatCompletionRequest): JsonObject? {
        val raw = extractExtraThinking(request.extraBody)
            ?: buildGeminiThinkingConfig(request.model, request.reasoningEffort)
            ?: return null
        return normalizeThinkingConfig(raw)
    }

    /** extra_body se thinking config — khaali object `or` se aage badhta hai (asal vyavhaar). */
    private fun extractExtraThinking(extraBody: JsonObject?): JsonObject? {
        if (extraBody == null) return null
        for (key in listOf("thinking_config", "thinkingConfig")) {
            val candidate = extraBody[key] as? JsonObject
            if (candidate != null && candidate.isNotEmpty()) return candidate
        }
        return null
    }

    /**
     * Reasoning effort → Gemini thinkingConfig (asal
     * `_build_gemini_thinking_config`): sirf `gemini*` models
     * par (Gemma/PaLM usi provider par field ko 400 karte
     * hain — polite `includeThoughts: false` roop me bhi)।
     * Effort "none" / band reasoning → soch sach me band
     * (thinkingBudget 0 un families par jaha documented hai),
     * warna thought tokens maxOutputTokens kha jate hain.
     */
    private fun buildGeminiThinkingConfig(
        model: String,
        reasoningEffort: String?
    ): JsonObject? {
        if (reasoningEffort == null) return null
        val normalizedModel = model.trim().lowercase().removePrefix("google/")
        if (!normalizedModel.startsWith("gemini")) return null
        var effort = reasoningEffort.trim().lowercase()
        if (effort.isEmpty()) effort = "medium"
        val enabled = effort != "none"
        if (!enabled) {
            return buildJsonObject {
                put("includeThoughts", false)
                if (normalizedModel == "gemini-flash-latest" ||
                    normalizedModel.startsWith("gemini-2.5-") ||
                    normalizedModel.startsWith("gemini-3")
                ) {
                    put("thinkingBudget", 0)
                }
            }
        }
        val base = buildJsonObject { put("includeThoughts", true) }
        // Gemini 2.5 thinkingBudget leta hai; mota effort se
        // budget ka andaza nahi lagaya jata.
        if (normalizedModel.startsWith("gemini-2.5-")) return base
        if (effort !in KNOWN_EFFORTS) effort = "medium"
        if (normalizedModel.startsWith("gemini-3")) {
            // Gemini 3 Flash: low/medium/high; Pro: sirf low/high —
            // Hermes ke chaude effort set ko documented levels
            // par clamp karo.
            if ("flash" in normalizedModel) {
                val level = when {
                    effort in setOf("minimal", "low") -> "low"
                    effort in HIGH_EFFORTS -> "high"
                    else -> "medium"
                }
                return buildJsonObject {
                    put("includeThoughts", true)
                    put("thinkingLevel", level)
                }
            }
            if ("pro" in normalizedModel) {
                return buildJsonObject {
                    put("includeThoughts", true)
                    put("thinkingLevel", if (effort in HIGH_EFFORTS) "high" else "low")
                }
            }
        }
        return base
    }

    /**
     * Thinking config ki safai (asal `_normalize_thinking_config`):
     * camelCase / snake_case dono keys, type ki jaanch ke saath;
     * thinkingLevel chhota + saaf.
     */
    private fun normalizeThinkingConfig(config: JsonObject): JsonObject? {
        val out = LinkedHashMap<String, JsonElement>()
        val budgetRaw = config["thinkingBudget"] ?: config["thinking_budget"]
        val budget = (budgetRaw as? JsonPrimitive)?.takeIf { !it.isString }
            ?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
        if (budget != null) out["thinkingBudget"] = JsonPrimitive(budget)
        val thoughtsRaw = config["includeThoughts"] ?: config["include_thoughts"]
        val thoughts = (thoughtsRaw as? JsonPrimitive)?.booleanOrNull
        if (thoughts != null) out["includeThoughts"] = JsonPrimitive(thoughts)
        val levelRaw = config["thinkingLevel"] ?: config["thinking_level"]
        val level = (levelRaw as? JsonPrimitive)?.takeIf { it.isString }
            ?.content?.trim()?.lowercase()
        if (!level.isNullOrEmpty()) out["thinkingLevel"] = JsonPrimitive(level)
        return if (out.isEmpty()) null else JsonObject(out)
    }

    /**
     * Soch output tokens khayegi ya nahi (asal
     * `_thinking_requests_output_headroom`): thought tokens
     * `maxOutputTokens` ke khilaf bill hote hain, isliye soch
     * on ho toh chhota cap jawab ko bhooka rakh deta hai.
     */
    private fun thinkingRequestsOutputHeadroom(thinkingConfig: JsonObject?): Boolean {
        val normalized = thinkingConfig?.let { normalizeThinkingConfig(it) }
            ?: return false
        val budget = (normalized["thinkingBudget"] as? JsonPrimitive)
            ?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
        val hasLevel = "thinkingLevel" in normalized
        val includeThoughts =
            (normalized["includeThoughts"] as? JsonPrimitive)?.booleanOrNull
        if (includeThoughts == false) {
            return hasLevel || (budget != null && budget != 0)
        }
        return normalized.isNotEmpty() &&
            !(budget != null && budget <= 0 && !hasLevel)
    }

    /**
     * Native `maxOutputTokens` (asal
     * `_effective_gemini_max_output_tokens`): cap na ho toh
     * published ceiling (Gemini ka apna default jawab kaat
     * deta hai); saaf cap soch on hone par ceiling tak uthta
     * hai taaki thoughts jawab ko na khayein.
     */
    private fun effectiveMaxOutputTokens(
        maxTokens: Int?,
        thinkingConfig: JsonObject?
    ): Int {
        val requested = maxTokens ?: 0
        return if (requested <= 0 || thinkingRequestsOutputHeadroom(thinkingConfig)) {
            maxOf(requested, GEMINI_DEFAULT_MAX_OUTPUT_TOKENS)
        } else {
            requested
        }
    }

    // ------------------------------------------------------------------
    // Message conversion — asal `_build_gemini_contents` aur saathi
    // ------------------------------------------------------------------

    /**
     * OpenAI-roop messages → Gemini `contents` + alag
     * `systemInstruction` (asal `_build_gemini_contents`):
     * system text alag param me, tool jawab `functionResponse`
     * bankar user role me, assistant `model` role me, aur
     * aakhir me alternation ki safai ([mergeAlternating])।
     */
    private fun buildGeminiContents(
        messages: List<ChatMessageDto>,
        isGemini3: Boolean
    ): Pair<List<JsonObject>, JsonObject?> {
        val systemTextParts = mutableListOf<String>()
        val contents = mutableListOf<JsonObject>()
        val toolNameByCallId = LinkedHashMap<String, String>()
        for (msg in messages) {
            when (msg.role) {
                "system" -> systemTextParts.add(coerceContentToText(msg))
                "tool", "function" -> {
                    val part = translateToolResultToGemini(
                        msg, toolNameByCallId, includeIds = isGemini3,
                        isGemini3 = isGemini3
                    )
                    contents.add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") { add(part) }
                    })
                }
                else -> {
                    val parts = extractMultimodalParts(msg).toMutableList()
                    msg.toolCalls?.forEach { tc ->
                        val toolName = tc.function.name
                        if (tc.id.isNotEmpty() && toolName.isNotEmpty()) {
                            toolNameByCallId[tc.id] = toolName
                        }
                        parts.add(
                            translateToolCallToGemini(tc, includeIds = isGemini3)
                        )
                    }
                    if (parts.isNotEmpty()) {
                        contents.add(buildJsonObject {
                            put(
                                "role",
                                if (msg.role == "assistant") "model" else "user"
                            )
                            putJsonArray("parts") { for (p in parts) add(p) }
                        })
                    }
                }
            }
        }
        val joinedSystem = systemTextParts.filter { it.isNotEmpty() }
            .joinToString("\n").trim()
        val systemInstruction = if (joinedSystem.isNotEmpty()) {
            buildJsonObject {
                put("role", "system")
                putJsonArray("parts") {
                    addJsonObject { put("text", joinedSystem) }
                }
            }
        } else {
            null
        }
        return Pair(mergeAlternating(contents), systemInstruction)
    }

    /** Content ka saada text roop (asal `_coerce_content_to_text`). */
    private fun coerceContentToText(msg: ChatMessageDto): String {
        val parts = msg.contentParts
        if (parts != null) {
            return parts.mapNotNull { part ->
                if (part.type == "text") part.text else null
            }.joinToString("\n")
        }
        return msg.content ?: ""
    }

    /**
     * Content parts → Gemini parts (asal
     * `_extract_multimodal_parts`): is app ke DTO me parts sirf
     * text wale hain — `image_url` / data-URL wala
     * `inlineData` roop DTO me banta hi nahi (asal
     * `_inline_data_part` ka input hi nahi hai; seema report
     * me likhi hai)।
     */
    private fun extractMultimodalParts(msg: ChatMessageDto): List<JsonObject> {
        val parts = msg.contentParts
        if (parts != null) {
            val out = mutableListOf<JsonObject>()
            for (part in parts) {
                val text = part.text
                if (part.type == "text" && !text.isNullOrEmpty()) {
                    out.add(buildJsonObject { put("text", text) })
                }
            }
            return out
        }
        val text = msg.content ?: ""
        return if (text.isNotEmpty()) {
            listOf(buildJsonObject { put("text", text) })
        } else {
            emptyList()
        }
    }

    /**
     * Ek tool call → `functionCall` part (asal
     * `_translate_tool_call_to_gemini`): arguments JSON string
     * se object; kharab JSON `{"_raw": ...}`, non-object
     * `{"_value": ...}`। `thoughtSignature`: is app ke DTO me
     * replayed signature rakha hi nahi jata, isliye hamesha
     * asal cross-provider sentinel
     * (`skip_thought_signature_validator`) — bina iske Gemini
     * 3 thinking models replayed history ko 400 karte hain।
     */
    private fun translateToolCallToGemini(
        toolCall: ToolCallDto,
        includeIds: Boolean
    ): JsonObject {
        val raw = toolCall.function.arguments
        val args: JsonElement = if (raw.isBlank()) {
            JsonObject(emptyMap())
        } else {
            try {
                when (val parsed = json.parseToJsonElement(raw)) {
                    is JsonObject -> parsed
                    else -> buildJsonObject { put("_value", parsed) }
                }
            } catch (e: Exception) {
                buildJsonObject { put("_raw", raw) }
            }
        }
        return buildJsonObject {
            putJsonObject("functionCall") {
                put("name", toolCall.function.name)
                put("args", args)
                if (includeIds && toolCall.id.isNotEmpty()) {
                    put("id", toolCall.id)
                }
            }
            put("thoughtSignature", SKIP_SIGNATURE)
        }
    }

    /**
     * Tool jawab → `functionResponse` part (asal
     * `_translate_tool_result_to_gemini`): naam matching
     * functionCall se (call-id mapping natije ke apne naam par
     * jeet-ta hai); JSON-roop natija structured `response`
     * bankar jata hai — par woh natija khud ek JSON Schema ho
     * (`$ref` wala) toh opaque text bankar, kyunki Gemini 3
     * functionResponse ke andar `$ref` resolve karke anjaan
     * pointer par 400 karta hai।
     */
    private fun translateToolResultToGemini(
        msg: ChatMessageDto,
        toolNameByCallId: Map<String, String>,
        includeIds: Boolean,
        @Suppress("UNUSED_PARAMETER") isGemini3: Boolean
    ): JsonObject {
        val toolCallId = msg.toolCallId ?: ""
        val name = toolNameByCallId[toolCallId]?.takeIf { it.isNotEmpty() }
            ?: msg.name?.takeIf { it.isNotEmpty() }
            ?: toolCallId.takeIf { it.isNotEmpty() }
            ?: "tool"
        val content = coerceContentToText(msg)
        val trimmed = content.trim()
        val parsed: JsonElement? =
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                try {
                    json.parseToJsonElement(content)
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
        val structured = parsed is JsonObject && !looksLikeJsonSchema(parsed)
        return buildJsonObject {
            putJsonObject("functionResponse") {
                put("name", name)
                // `structured` sirf tab true hai jab `parsed` JsonObject ho —
                // explicit cast (smart cast is builder lambda me nahi lagta,
                // CI 48259523359 ki galti wahi thi).
                if (structured) {
                    put("response", parsed as JsonObject)
                } else {
                    putJsonObject("response") { put("output", content) }
                }
                if (includeIds && toolCallId.isNotEmpty()) {
                    put("id", toolCallId)
                }
                // Gemini 3 ke multimodal functionResponse parts:
                // is app ke tool natije me inlineData banta hi
                // nahi (DTO text-only hai) — asal ka woh hissa
                // yaha lagu nahi hota.
            }
        }
    }

    /**
     * Kahin bhi `#/...` wala `$ref` dikhe toh true (asal
     * `_looks_like_json_schema`) — jhooti pehchan par sirf
     * structured roop chhodta hai, content kabhi nahi।
     */
    private fun looksLikeJsonSchema(node: JsonElement): Boolean {
        return when (node) {
            is JsonObject -> node.entries.any { (k, v) ->
                (k == "\$ref" && (v as? JsonPrimitive)?.let {
                    it.isString && it.content.startsWith("#/")
                } == true) || looksLikeJsonSchema(v)
            }
            is JsonArray -> node.any { looksLikeJsonSchema(it) }
            else -> false
        }
    }

    /** Content me functionResponse hai ya nahi (asal `_has_function_response`). */
    private fun hasFunctionResponse(content: JsonObject): Boolean {
        val parts = content["parts"] as? JsonArray ?: return false
        return parts.any { (it as? JsonObject)?.containsKey("functionResponse") == true }
    }

    /**
     * Alternation ki safai (asal `_merge_alternating`):
     * 1) bagal ke same-role contents merge hote hain (warna
     *    400 "multiturn requests must alternate");
     * 2) PAR kabhi bhi human user text ko pichhle sirf-
     *    functionResponse wale user content me NAHI ghuseda
     *    jata (ya ulta) — Gemini 3 use tool natije ka
     *    continuation padh kar khaali candidate deta hai;
     * 3) us tooti jodi ko API-valid rakhne ke liye beech me
     *    placeholder model turn aata hai (asal
     *    `_INTERRUPTED_RESPONSE_PLACEHOLDER` repair)।
     */
    private fun mergeAlternating(
        contents: List<JsonObject>
    ): List<JsonObject> {
        val merged = mutableListOf<JsonObject>()
        val mergedParts = mutableListOf<MutableList<JsonObject>>()
        fun appendContent(role: String, parts: List<JsonObject>) {
            merged.add(buildJsonObject {
                put("role", role)
                putJsonArray("parts") { for (p in parts) add(p) }
            })
            mergedParts.add(parts.toMutableList())
        }
        for (content in contents) {
            val role = content.stringField("role") ?: "user"
            val parts = (content["parts"] as? JsonArray)
                ?.filterIsInstance<JsonObject>() ?: emptyList()
            val prev = merged.lastOrNull()
            var sameRole = prev != null &&
                (prev.stringField("role") ?: "user") == role
            if (sameRole && role == "user" && prev != null &&
                hasFunctionResponse(prev) != hasFunctionResponse(content)
            ) {
                sameRole = false
                appendContent(
                    "model",
                    listOf(buildJsonObject {
                        put("text", INTERRUPTED_RESPONSE_PLACEHOLDER)
                    })
                )
            }
            if (sameRole) {
                val target = mergedParts.last()
                target.addAll(parts)
                val lastIdx = merged.lastIndex
                val prevRole = merged[lastIdx].stringField("role") ?: "user"
                merged[lastIdx] = buildJsonObject {
                    put("role", prevRole)
                    putJsonArray("parts") { for (p in target) add(p) }
                }
            } else {
                appendContent(role, parts)
            }
        }
        return merged
    }

    // ------------------------------------------------------------------
    // Tools conversion — asal `_translate_tools_to_gemini`
    // ------------------------------------------------------------------

    /**
     * Tools → ek `functionDeclarations` wala array; khaali ho
     * toh null (field bheja hi nahi jata)। `parametersJsonSchema`
     * (poora JSON Schema) sirf v1beta surface par, warna legacy
     * `parameters` subset — dono wire par ek saath kabhi nahi।
     */
    private fun translateTools(
        tools: List<ToolDefinitionDto>?,
        jsonSchema: Boolean
    ): JsonArray? {
        if (tools.isNullOrEmpty()) return null
        val declarations = mutableListOf<JsonObject>()
        for (tool in tools) {
            val fn = tool.function
            if (fn.name.isBlank()) continue
            declarations.add(buildJsonObject {
                put("name", fn.name)
                fn.description?.takeIf { it.isNotEmpty() }
                    ?.let { put("description", it) }
                fn.parameters?.let { params ->
                    if (jsonSchema) {
                        put(
                            "parametersJsonSchema",
                            GeminiSchema.prepareToolParameters(params)
                        )
                    } else {
                        put(
                            "parameters",
                            GeminiSchema.sanitizeToolParameters(params)
                        )
                    }
                }
            })
        }
        if (declarations.isEmpty()) return null
        return buildJsonArray {
            addJsonObject {
                putJsonArray("functionDeclarations") {
                    for (d in declarations) add(d)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Jawab ki safai — asal `translate_gemini_response`
    // ------------------------------------------------------------------

    /**
     * Gemini jawab → OpenAI-roop (asal
     * `translate_gemini_response`): pehle candidate ke text
     * pieces (thought pieces DTO me jagah na hone se nahi
     * aate) + functionCall parts tool calls bankar; finish
     * reason ka map; usage me thought tokens completion me
     * ghule hue (asal `_usage_from_metadata` — warna soch
     * wala turn asal output ka kuch hissa hi bill hota)।
     */
    private fun normalizeResponse(
        root: JsonObject,
        model: String
    ): ChatCompletionResponse {
        val candidates = root["candidates"] as? JsonArray
        val cand = candidates?.firstOrNull() as? JsonObject
        val parts = (cand?.get("content") as? JsonObject)
            ?.get("parts") as? JsonArray
        val textPieces = mutableListOf<String>()
        val toolCalls = mutableListOf<ToolCallDto>()
        if (parts != null) {
            for ((index, el) in parts.withIndex()) {
                val part = el as? JsonObject ?: continue
                val (text, isThought) = partText(part)
                if (text != null) {
                    if (!isThought) textPieces.add(text)
                } else {
                    val fc = partFunctionCall(part)
                    if (fc != null) {
                        toolCalls.add(
                            ToolCallDto(
                                id = newCallId(fc),
                                index = index,
                                function = FunctionCallDto(
                                    name = fc.stringField("name") ?: "",
                                    arguments = dumpCallArgs(fc, sortKeys = false)
                                )
                            )
                        )
                    }
                }
            }
        }
        val finishReason = if (toolCalls.isNotEmpty()) {
            "tool_calls"
        } else {
            FINISH_REASON_MAP[
                (cand?.stringField("finishReason") ?: "").uppercase()
            ] ?: "stop"
        }
        val usage = if (cand != null) {
            usageFromMetadata(root["usageMetadata"] as? JsonObject)
        } else {
            UsageDto(promptTokens = 0, completionTokens = 0, totalTokens = 0)
        }
        val content: String? = when {
            textPieces.isNotEmpty() -> textPieces.joinToString("")
            cand == null -> ""
            else -> null
        }
        return ChatCompletionResponse(
            id = "chatcmpl-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 12),
            choices = listOf(
                ChoiceDto(
                    index = 0,
                    message = ChatMessageDto(
                        role = "assistant",
                        content = content,
                        toolCalls = toolCalls.ifEmpty { null }
                    ),
                    finishReason = finishReason
                )
            ),
            usage = usage
        )
    }

    /** Part ka text + thought jhanda (asal `_part_text`); text na ho toh (null, false)। */
    private fun partText(part: JsonObject): Pair<String?, Boolean> {
        val text = (part["text"] as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        return if (text != null) {
            Pair(text, (part["thought"] as? JsonPrimitive)?.booleanOrNull == true)
        } else {
            Pair(null, false)
        }
    }

    /** Part ka functionCall — naam wala ho tabhi (asal `_part_function_call`)। */
    private fun partFunctionCall(part: JsonObject): JsonObject? {
        val fc = part["functionCall"] as? JsonObject ?: return null
        return if (!fc.stringField("name").isNullOrEmpty()) fc else null
    }

    /** functionCall ka provider id — ho toh wahi (asal `_provider_call_id`)। */
    private fun providerCallId(fc: JsonObject): String? =
        fc.stringField("id")?.takeIf { it.isNotEmpty() }

    /** Call id: provider wala, warna naya OpenAI-style (asal `_new_call_id`)। */
    private fun newCallId(fc: JsonObject): String =
        providerCallId(fc) ?: ("call_" + UUID.randomUUID().toString()
            .replace("-", "").substring(0, 12))

    /**
     * functionCall ke args ka JSON string roop (asal
     * `_dump_call_args`): args na ho toh `{}`; streaming me
     * keys sorted (asal `sort_keys=True` wali tulna ke liye)।
     */
    private fun dumpCallArgs(fc: JsonObject, sortKeys: Boolean): String {
        var args: JsonElement = fc["args"] ?: return "{}"
        if (args is kotlinx.serialization.json.JsonNull) args = JsonObject(emptyMap())
        if (sortKeys && args is JsonObject) {
            val sorted = LinkedHashMap<String, JsonElement>()
            for (key in args.keys.sorted()) {
                args[key]?.let { sorted[key] = it }
            }
            args = JsonObject(sorted)
        }
        return args.toString()
    }

    /** Gemini `usageMetadata` → OpenAI-roop usage (asal `_usage_from_metadata`)। */
    private fun usageFromMetadata(meta: JsonObject?): UsageDto {
        fun count(key: String): Int {
            val p = meta?.get(key) as? JsonPrimitive ?: return 0
            if (p.isString) return 0
            return p.intOrNull ?: p.doubleOrNull?.toInt() ?: 0
        }
        val reasoningTokens = count("thoughtsTokenCount")
        return UsageDto(
            promptTokens = count("promptTokenCount"),
            completionTokens = count("candidatesTokenCount") + reasoningTokens,
            totalTokens = count("totalTokenCount")
        )
    }

    // ------------------------------------------------------------------
    // Streaming — asal `_iter_sse_events` + `translate_stream_event`
    // ------------------------------------------------------------------

    /** SSE line ka natija (asal `_parse_sse_line` ke teen roop)। */
    private sealed class SseLine {
        object Done : SseLine()
        object Skip : SseLine()
        class Event(val payload: JsonObject) : SseLine()
    }

    /**
     * Ek SSE line → payload / [DONE] / skip (asal
     * `_parse_sse_line`): sirf `data: ` se shuru hone wali
     * lines; kharab JSON chup chaap chhodi jati hai।
     * OkHttp ka readLine aakhri bina-newline wali line bhi
     * deta hai — asal ke EOF-residual flush ke barabar।
     */
    private fun parseSseLine(line: String): SseLine {
        val trimmed = line.trimEnd('\r')
        if (!trimmed.startsWith("data: ")) return SseLine.Skip
        val data = trimmed.substring("data: ".length)
        if (data == "[DONE]") return SseLine.Done
        val payload = try {
            json.parseToJsonElement(data) as? JsonObject
        } catch (e: Exception) {
            null
        }
        return if (payload != null) SseLine.Event(payload) else SseLine.Skip
    }

    /** Stream bhar ke tool-call slots (asal `tool_call_indices`)। */
    private class ToolCallSlot(
        val index: Int,
        val id: String,
        var lastArguments: String
    )

    private class StreamState {
        val toolCallIndices = LinkedHashMap<String, ToolCallSlot>()
    }

    /**
     * Streamed functionCall ke liye `(slot key, maujooda slot ya
     * null)` (asal `_tool_call_slot`): Gemini 3 har call ko id
     * deta hai — wahi slot ki pehchan hai। Gemini 2.5 id nahi
     * deta aur `part_index` har event me 0 se shuru hota hai,
     * isliye bina id wale do alag calls ek hi slot me ghus
     * sakte hain: Gemini poore args dobara bhejta hai, isliye
     * jo payload slot ke jama args ka prefix-extension (ya
     * resend) na ho, woh naya call hai aur use apna `key#N`
     * slot milta hai।
     */
    private fun toolCallSlot(
        fc: JsonObject,
        part: JsonObject,
        partIndex: Int,
        argsStr: String,
        slots: LinkedHashMap<String, ToolCallSlot>
    ): Pair<String, ToolCallSlot?> {
        val fcId = providerCallId(fc)
        if (fcId != null) {
            val key = "pid:$fcId"
            return Pair(key, slots[key])
        }
        val thoughtSignature =
            (part["thoughtSignature"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content ?: ""
        val baseKey = "pi:$partIndex|${fc.stringField("name") ?: ""}|$thoughtSignature"
        val slot = slots[baseKey]
        if (slot == null || argsStr.startsWith(slot.lastArguments)) {
            return Pair(baseKey, slot)
        }
        for ((otherKey, other) in slots) {
            if (otherKey.startsWith("$baseKey#") &&
                argsStr.startsWith(other.lastArguments)
            ) {
                return Pair(otherKey, other)
            }
        }
        return Pair("$baseKey#${slots.size}", null)
    }

    /**
     * Ek SSE event → OpenAI-chunk(s) (asal
     * `translate_stream_event`): har part ka apna chunk;
     * functionCall par sirf args ka naya suffix delta bankar
     * jata hai (Gemini poore args dobara bhejta hai);
     * finishReason wale event par finish chunk + usage।
     * Thought parts yaha bhi content me nahi jate (DTO me
     * reasoning khana nahi hai)।
     */
    private fun translateStreamEvent(
        event: JsonObject,
        model: String,
        state: StreamState
    ): List<ChatCompletionResponse> {
        val candidates = event["candidates"] as? JsonArray
        if (candidates.isNullOrEmpty()) return emptyList()
        val cand = candidates.firstOrNull() as? JsonObject
            ?: return emptyList()
        val parts = (cand["content"] as? JsonObject)
            ?.get("parts") as? JsonArray ?: JsonArray(emptyList())
        val chunks = mutableListOf<ChatCompletionResponse>()
        for ((partIndex, el) in parts.withIndex()) {
            val part = el as? JsonObject ?: continue
            val (text, isThought) = partText(part)
            if (isThought) continue
            if (!text.isNullOrEmpty()) {
                chunks.add(chunk(content = text))
            }
            val fc = partFunctionCall(part)
            if (fc != null) {
                val name = fc.stringField("name") ?: ""
                val argsStr = dumpCallArgs(fc, sortKeys = true)
                val (key, existing) = toolCallSlot(
                    fc, part, partIndex, argsStr, state.toolCallIndices
                )
                val slot = existing ?: ToolCallSlot(
                    index = state.toolCallIndices.size,
                    id = newCallId(fc),
                    lastArguments = ""
                ).also { state.toolCallIndices[key] = it }
                val lastArguments = slot.lastArguments
                slot.lastArguments = argsStr
                val deltaArgs = if (argsStr.startsWith(lastArguments)) {
                    argsStr.substring(lastArguments.length)
                } else {
                    argsStr
                }
                chunks.add(
                    chunk(
                        toolCalls = listOf(
                            ToolCallDto(
                                id = slot.id,
                                index = slot.index,
                                function = FunctionCallDto(
                                    name = name,
                                    arguments = deltaArgs
                                )
                            )
                        )
                    )
                )
            }
        }
        val finishRaw = cand.stringField("finishReason") ?: ""
        if (finishRaw.isNotEmpty()) {
            val finishReason = if (state.toolCallIndices.isNotEmpty()) {
                "tool_calls"
            } else {
                FINISH_REASON_MAP[finishRaw.uppercase()] ?: "stop"
            }
            val usageMeta = event["usageMetadata"] as? JsonObject
            chunks.add(
                chunk(
                    finishReason = finishReason,
                    usage = if (usageMeta != null && usageMeta.isNotEmpty()) {
                        usageFromMetadata(usageMeta)
                    } else {
                        null
                    }
                )
            )
        }
        return chunks
    }

    private fun chunk(
        content: String? = null,
        toolCalls: List<ToolCallDto>? = null,
        finishReason: String? = null,
        usage: UsageDto? = null
    ): ChatCompletionResponse = ChatCompletionResponse(
        choices = listOf(
            ChoiceDto(
                index = 0,
                delta = ChatMessageDto(
                    role = "assistant",
                    content = content,
                    toolCalls = toolCalls
                ),
                finishReason = finishReason
            )
        ),
        usage = usage
    )

    // ------------------------------------------------------------------
    // HTTP — URL, auth, headers (asal client ke `_headers`)
    // ------------------------------------------------------------------

    private fun buildHttpRequest(
        url: String,
        apiKey: String,
        request: ChatCompletionRequest,
        bodyJson: String,
        stream: Boolean
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", if (stream) "text/event-stream" else "application/json")
            .header("x-goog-api-key", apiKey)
            .header("User-Agent", "$API_CLIENT (gemini-native)")
            .header("X-Goog-Api-Client", API_CLIENT)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
        request.extraHeaders?.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    /**
     * Key pakki karo (asal client bina key ke banta hi nahi):
     * key na ho toh call yahi rukti hai — baked key kabhi
     * nahi, bina key ke aadhi call bhi nahi।
     */
    private fun requireApiKey(apiKey: String?): String {
        val key = apiKey?.trim()
        if (key.isNullOrEmpty()) {
            throw OpenAiClientException(401, MISSING_KEY_ERROR)
        }
        return key
    }

    // ------------------------------------------------------------------
    // Galtiyan — asal `gemini_http_error` + saathi
    // ------------------------------------------------------------------

    /**
     * HTTP galti → [OpenAiClientException] (asal
     * `gemini_http_error`): Google ke error body se
     * status/message; 429 par free-tier ki salaah, purani
     * "Standard" (AIza) key par migration ki salaah, aur 403
     * PERMISSION_DENIED par galat-surface (AI Studio ↔ Vertex
     * express) ki salaah — asal shabdon me। `Retry-After`
     * header exception ke headers me jata hai।
     */
    private fun errorException(
        response: okhttp3.Response,
        bodyText: String,
        apiKey: String,
        normalizedBase: String
    ): OpenAiClientException {
        val errObj = errorObject(bodyText)
        val errStatus = errObj?.stringField("status")?.trim() ?: ""
        val errMessage = errObj?.stringField("message")?.trim() ?: ""
        val reason = errorInfoReason(errObj)
        var message = if (errMessage.isNotEmpty()) {
            "Gemini HTTP ${response.code} " +
                "(${errStatus.ifEmpty { "error" }}): $errMessage"
        } else {
            "Gemini returned HTTP ${response.code}: " +
                bodyText.take(ERROR_BODY_PREVIEW_CHARS)
        }
        val detailText = errMessage.ifEmpty { bodyText }
        if (response.code == 429 && isFreeTierQuotaError(detailText)) {
            message += FREE_TIER_GUIDANCE
        }
        if (isStandardKeyAuthError(response.code, detailText, reason, apiKey)) {
            message += STANDARD_KEY_GUIDANCE
        }
        if (response.code == 403) {
            message += wrongGeminiSurfaceGuidance(
                normalizedBase, apiKey, errStatus
            )
        }
        val headers = LinkedHashMap<String, String>()
        response.header("Retry-After")?.let { headers["retry-after"] = it }
        return OpenAiClientException(response.code, message, headers)
    }

    /** Google JSON error body ka `error` object, na mile toh null (asal `_error_object`)। */
    private fun errorObject(bodyText: String): JsonObject? {
        if (bodyText.isEmpty()) return null
        val parsed = try {
            json.parseToJsonElement(bodyText)
        } catch (e: Exception) {
            return null
        }
        val root = parsed as? JsonObject ?: return null
        return root["error"] as? JsonObject
    }

    /** Pehle `google.rpc.ErrorInfo` detail se reason (asal `_error_info` — reason khaali ho toh aage ke details bhar sakte hain)। */
    private fun errorInfoReason(errObj: JsonObject?): String {
        val details = errObj?.get("details") as? JsonArray ?: return ""
        var reason = ""
        for (detail in details) {
            if (reason.isNotEmpty()) break
            val obj = detail as? JsonObject ?: continue
            val type = obj.stringField("@type") ?: ""
            if (type.endsWith("/google.rpc.ErrorInfo")) {
                reason = obj.stringField("reason") ?: ""
            }
        }
        return reason
    }

    /** 429 ka sandesh free-tier khatm hone ka hai ya nahi (asal `is_free_tier_quota_error`)। */
    private fun isFreeTierQuotaError(errorMessage: String): Boolean =
        errorMessage.isNotEmpty() &&
            "free_tier" in errorMessage.lowercase()

    /**
     * Purani "Standard" (AIza) Cloud key ki manahi (asal
     * `is_standard_key_auth_error`): 401 +
     * ACCESS_TOKEN_TYPE_UNSUPPORTED, ya September 2026 ke
     * baad wala 400 API_KEY_INVALID — sirf tab jab pesh ki
     * gayi key abhi bhi AIza-roop ki ho (galat likhi `AQ.` key
     * par kachcha sandesh hi rehta hai)।
     */
    private fun isStandardKeyAuthError(
        status: Int,
        errorMessage: String,
        reason: String,
        apiKey: String
    ): Boolean {
        val msg = errorMessage.lowercase()
        if (status == 401 &&
            (reason == "ACCESS_TOKEN_TYPE_UNSUPPORTED" ||
                "expected oauth 2 access token" in msg)
        ) {
            return true
        }
        return status == 400 && apiKey.startsWith("AIza") &&
            (reason == "API_KEY_INVALID" || "api key not valid" in msg)
    }

    /**
     * 403 PERMISSION_DENIED par key/host ki galat jodi ki
     * salaah (asal `wrong_gemini_surface_guidance`): Google
     * `AQ.` keys dono surfaces (AI Studio + Vertex express)
     * ke liye deta hai aur har surface sirf apni key leta
     * hai — express key Studio host par hamesha 403 deti hai,
     * aur Studio key express base par bhi।
     */
    private fun wrongGeminiSurfaceGuidance(
        baseUrl: String,
        apiKey: String,
        errStatus: String
    ): String {
        if (errStatus.trim().uppercase() != "PERMISSION_DENIED") return ""
        val normalized = baseUrl.trim().lowercase()
        if (GeminiNativeRoutes.isVertexExpressBaseUrl(normalized)) {
            return STUDIO_KEY_ON_EXPRESS_GUIDANCE
        }
        if ("generativelanguage.googleapis.com" in normalized &&
            apiKey.trim().uppercase().startsWith("AQ.")
        ) {
            return EXPRESS_KEY_ON_STUDIO_GUIDANCE
        }
        return ""
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val GENERATE_METHOD = "generateContent"
        private const val STREAM_METHOD = "streamGenerateContent"
        private const val ERROR_BODY_PREVIEW_CHARS = 500
        private val JSON_MEDIA_TYPE =
            "application/json; charset=utf-8".toMediaType()

        /** Gemini ki partner-integration pehchan (asal `_API_CLIENT` ka roop)। */
        private const val API_CLIENT = "hermes-agent/android"

        /**
         * Published max output-token ceiling — har maujooda
         * Gemini text model par saajha (asal
         * `GEMINI_DEFAULT_MAX_OUTPUT_TOKENS`); `max_tokens` na
         * ho toh yahi lagta hai kyunki native API ka apna
         * default jawab kaat deta hai।
         */
        private const val GEMINI_DEFAULT_MAX_OUTPUT_TOKENS = 65535

        /** Cross-provider tool call ke liye thought-signature sentinel (asal `_SKIP_SIGNATURE`)। */
        private const val SKIP_SIGNATURE = "skip_thought_signature_validator"

        /** Tool-jawab turn ke baad human text aane par beech ka placeholder model turn (asal `_INTERRUPTED_RESPONSE_PLACEHOLDER`)। */
        private const val INTERRUPTED_RESPONSE_PLACEHOLDER =
            "[The previous response was interrupted before it completed.]"

        /** Asal `_MISSING_KEY_ERROR` ka Android roop — key Settings se aati hai। */
        private const val MISSING_KEY_ERROR =
            "Gemini native client ko API key chahiye, par koi key mili nahi. " +
                "Settings me chune hue provider ki Gemini key bharo " +
                "(https://aistudio.google.com/app/apikey se milegi), phir dobara koshish karo."

        private const val FREE_TIER_GUIDANCE =
            "\n\nYour Google API key is on the free tier (a few hundred requests/day for Gemini Flash models). " +
                "Hermes typically makes 3-10 API calls per user turn, so the free tier is exhausted in a handful of " +
                "messages and cannot sustain an agent session. Enable billing on your Google Cloud project and " +
                "regenerate the key in a billing-enabled project: https://aistudio.google.com/apikey"

        private const val STANDARD_KEY_GUIDANCE =
            "\n\nGoogle Gemini rejected this API key's type — you do NOT need OAuth. Google began rejecting legacy " +
                "'Standard' Google Cloud keys for the Gemini API on June 19, 2026, and all Standard keys stop working in " +
                "September 2026. Open https://aistudio.google.com/api-keys, check the key's type and status, and create a " +
                "replacement Gemini API key (or, as a temporary bridge, restrict the Standard key to " +
                "generativelanguage.googleapis.com). Then update the Gemini key in Settings and restart. " +
                "Details: https://ai.google.dev/gemini-api/docs/api-key"

        private const val EXPRESS_KEY_ON_STUDIO_GUIDANCE =
            "\n\nGoogle issues 'AQ.' keys for both Google AI Studio and Vertex AI express mode, and each surface " +
                "only accepts its own keys: a Vertex express key always gets 403 PERMISSION_DENIED on " +
                "generativelanguage.googleapis.com. If this key came from Google Cloud / Vertex (express mode), point " +
                "the provider at the express surface, e.g. set base_url to " +
                "https://aiplatform.googleapis.com/v1beta1."

        private const val STUDIO_KEY_ON_EXPRESS_GUIDANCE =
            "\n\nIf this 'AQ.' key came from Google AI Studio (https://aistudio.google.com/apikey), it only works " +
                "on the default generativelanguage.googleapis.com host — remove the explicit aiplatform base_url so " +
                "the default surface is used."

        /** Gemini finishReason → OpenAI finish_reason (asal `_FINISH_REASON_MAP`)। */
        private val FINISH_REASON_MAP = mapOf(
            "STOP" to "stop",
            "MAX_TOKENS" to "length",
            "SAFETY" to "content_filter",
            "RECITATION" to "content_filter",
            "OTHER" to "stop"
        )

        private val HIGH_EFFORTS = setOf("high", "xhigh", "max", "ultra")

        private val KNOWN_EFFORTS =
            setOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra")

        /** Asal client ke timeout (httpx: connect 15s, read 600s, write 30s)। */
        fun defaultGeminiHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(600, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
