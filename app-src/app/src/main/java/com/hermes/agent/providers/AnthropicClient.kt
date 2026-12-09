package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Anthropic-native client — §1 `anthropic_messages` api_mode ka taar.
 *
 * Asal roop: Hermes ke `agent/transports/anthropic.py` +
 * `agent/anthropic_adapter.py` (`build_anthropic_kwargs`,
 * `build_anthropic_client`) + `agent/anthropic_message_convert.py`
 * ka seedha Kotlin port — SDK nahi, kachcha HTTP (OkHttp), bilkul
 * [OpenAiClient] ki tarah. Wire: `POST {base}/v1/messages`
 * (base ke aakhir ka `/v1` pehle hat-ta hai — asal SDK bhi waisa
 * hi karta hai), header `anthropic-version: 2023-06-01`.
 *
 * Interface jaan-boojh kar [OpenAiClient] jaisa rakha hai
 * (`chatCompletion` / `chatCompletionChunkStream`, wahi
 * [ChatCompletionRequest] andar, wahi [ChatCompletionResponse]
 * bahar) taaki agent loop ka retry / empty-guard / credential-pool
 * / think-scrubber saara saajha rahe — loop sirf `ResolvedCall.apiMode`
 * dekh kar client chun-ta hai (asal transports ki
 * `normalize_response` wali soch).
 *
 * Pakke niyam:
 * - Key sirf caller deta hai (Settings/Keystore se) — yaha koi key
 *   rakhi/baked nahi hoti. Key na ho toh auth header hi nahi lagta.
 * - Model sirf user ke chune hue naam se — `normalizeModelName`
 *   sirf naam ki safai hai (prefix/dots), koi default model nahi.
 * - `max_tokens` Anthropic par lazmi hai — request me na ho toh
 *   model ki output ceiling wali table (asal
 *   `_ANTHROPIC_OUTPUT_LIMITS`) lagti hai; yeh "default model"
 *   nahi, sirf usi chune model ki seema hai.
 *
 * Auth ka andaaz (asal `_auth_style` ka kram):
 *   bearer wale endpoints (MiniMax, Azure, Nous Portal,
 *   Palantir, CommandCode) → `Authorization: Bearer`;
 *   OAuth/setup token (sk-ant-* par sk-ant-api* nahi) native
 *   route par → Bearer + OAuth betas; baaki sab → `x-api-key`.
 */
class AnthropicClient(
    private val okHttp: OkHttpClient = defaultAnthropicHttpClient(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
) {

    /** Ek poora (non-streaming) Messages call — HTTP error par exception. */
    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest
    ): ChatCompletionResponse = withContext(Dispatchers.IO) {
        val bodyJson = encodeRequest(request)
        val httpRequest = buildHttpRequest(baseUrl, apiKey, request, bodyJson)
        okHttp.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw errorException(response, body)
            }
            val root = try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: throw OpenAiClientException(
                response.code,
                "anthropic messages failed: jawab JSON nahi hai — " +
                    body.take(ERROR_BODY_PREVIEW_CHARS)
            )
            normalizeResponse(root)
        }
    }

    /**
     * Streaming Messages call — Anthropic SSE events ko OpenAI-chunk
     * roop me badal kar Flow me deta hai (agent loop ka accumulator
     * dono wires par ek jaisa chalta hai):
     * - `content_block_start` (tool_use) → id/naam wala tool delta,
     * - `content_block_delta` text_delta → content delta,
     *   input_json_delta → arguments ka tukda (wahi block index),
     * - `message_delta` → finish_reason + usage wala aakhri chunk.
     * Thinking deltas content me NAHI jate (asal transport reasoning
     * ko alag rakhta hai; is app ke DTO me reasoning ka khana hi
     * nahi hai — OpenAI wire par bhi reasoning_content nahi aata).
     * Beech me `error` event aaye toh [OpenAiClientException].
     */
    fun chatCompletionChunkStream(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest
    ): Flow<ChatCompletionResponse> = flow {
        val bodyJson = json.encodeToString(
            JsonObject.serializer(), buildRequestJson(request, stream = true)
        )
        val httpRequest = buildHttpRequest(baseUrl, apiKey, request, bodyJson)
        val response = okHttp.newCall(httpRequest).execute()
        if (!response.isSuccessful) {
            val body = response.body?.string() ?: ""
            val error = errorException(response, body)
            response.close()
            throw error
        }
        response.use {
            val reader = it.body?.charStream()?.buffered() ?: return@flow
            var inputTokens = 0
            var cacheReadTokens = 0
            var cacheCreationTokens = 0
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val text = line!!.trim()
                if (!text.startsWith("data:")) continue
                val data = text.removePrefix("data:").trim()
                if (data.isEmpty()) continue
                val obj = try {
                    json.parseToJsonElement(data) as? JsonObject
                } catch (e: Exception) {
                    continue // Adhoora/kharab event chhodo, stream chalta rahe.
                } ?: continue
                when (obj.stringField("type")) {
                    "message_start" -> {
                        val usage = (obj["message"] as? JsonObject)
                            ?.get("usage") as? JsonObject
                        if (usage != null) {
                            inputTokens = usage.intField("input_tokens") ?: 0
                            cacheReadTokens =
                                usage.intField("cache_read_input_tokens") ?: 0
                            cacheCreationTokens =
                                usage.intField("cache_creation_input_tokens") ?: 0
                        }
                    }
                    "content_block_start" -> {
                        val index = obj.intField("index") ?: 0
                        val block = obj["content_block"] as? JsonObject
                        if (block?.stringField("type") == "tool_use") {
                            emit(
                                chunk(
                                    toolCalls = listOf(
                                        ToolCallDto(
                                            id = block?.stringField("id") ?: "",
                                            index = index,
                                            function = FunctionCallDto(
                                                name = block?.stringField("name") ?: "",
                                                arguments = ""
                                            )
                                        )
                                    )
                                )
                            )
                        }
                    }
                    "content_block_delta" -> {
                        val index = obj.intField("index") ?: 0
                        val delta = obj["delta"] as? JsonObject
                        when (delta?.stringField("type")) {
                            "text_delta" -> {
                                val piece = delta?.stringField("text")
                                if (!piece.isNullOrEmpty()) {
                                    emit(chunk(content = piece))
                                }
                            }
                            "input_json_delta" -> {
                                val piece = delta?.stringField("partial_json")
                                if (!piece.isNullOrEmpty()) {
                                    emit(
                                        chunk(
                                            toolCalls = listOf(
                                                ToolCallDto(
                                                    index = index,
                                                    function = FunctionCallDto(
                                                        arguments = piece
                                                    )
                                                )
                                            )
                                        )
                                    )
                                }
                            }
                            // thinking_delta / signature_delta — content
                            // me nahi jate (upar wali note dekho).
                        }
                    }
                    "message_delta" -> {
                        val delta = obj["delta"] as? JsonObject
                        val usage = obj["usage"] as? JsonObject
                        val outputTokens = usage?.intField("output_tokens") ?: 0
                        // Kuch endpoints message_delta ke usage me input
                        // bhi dobara bhejte hain — ho toh wahi taaza hai.
                        usage?.intField("input_tokens")?.let { inputTokens = it }
                        usage?.intField("cache_read_input_tokens")
                            ?.let { cacheReadTokens = it }
                        usage?.intField("cache_creation_input_tokens")
                            ?.let { cacheCreationTokens = it }
                        val promptTotal =
                            inputTokens + cacheReadTokens + cacheCreationTokens
                        emit(
                            chunk(
                                finishReason = mapStopReason(
                                    delta?.stringField("stop_reason")
                                ),
                                usage = UsageDto(
                                    promptTokens = promptTotal,
                                    completionTokens = outputTokens,
                                    totalTokens = promptTotal + outputTokens
                                )
                            )
                        )
                    }
                    "error" -> {
                        val error = obj["error"] as? JsonObject
                        throw OpenAiClientException(
                            streamErrorStatus(error?.stringField("type")),
                            "anthropic messages (stream) failed: " +
                                (error?.stringField("message") ?: "anjaani galti")
                        )
                    }
                    // ping / content_block_stop / message_stop — kuch nahi.
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Request ka Anthropic-wire JSON (non-streaming roop) — jaanch
     * ke liye public, [OpenAiClient.encodeRequest] ki tarah.
     */
    fun encodeRequest(request: ChatCompletionRequest): String =
        json.encodeToString(JsonObject.serializer(), buildRequestJson(request, stream = false))

    // ------------------------------------------------------------------
    // Request banana — asal `build_anthropic_kwargs`
    // ------------------------------------------------------------------

    private fun buildRequestJson(
        request: ChatCompletionRequest,
        stream: Boolean
    ): JsonObject {
        val model = normalizeModelName(request.model)
        val (system, messages) = convertMessages(request.messages)
        val thinking = thinkingKwargs(request.reasoningEffort, model)
        var maxTokens = request.maxTokens?.takeIf { it > 0 }
            ?: anthropicMaxOutputTokens(model)
        val floor = thinking?.maxTokensFloor
        if (floor != null && floor > maxTokens) maxTokens = floor
        return buildJsonObject {
            put("model", model)
            put("max_tokens", maxTokens)
            if (stream) put("stream", true)
            system?.let { put("system", it) }
            putJsonArray("messages") { for (m in messages) add(m) }
            val tools = convertTools(request.tools)
            if (tools.isNotEmpty()) put("tools", tools)
            // Sampling: manual-thinking par temperature=1 lazmi hai
            // (asal kwargs); naye Claude sampling mana karte hain —
            // waha field bheja hi nahi jata (asal `_forbids_sampling_params`).
            val temperature = thinking?.temperatureOverride ?: request.temperature
            if (temperature != null && !forbidsSamplingParams(model)) {
                put("temperature", temperature)
            }
            thinking?.thinkingJson?.let { put("thinking", it) }
            thinking?.outputConfigEffort?.let { effort ->
                putJsonObject("output_config") { put("effort", effort) }
            }
            request.serviceTier?.let { put("service_tier", it) }
            // Fast mode ki `speed` — asal me SDK ke extra_body se
            // top-level field banti hai. Baaki extra_body (Ollama
            // options wagairah) OpenAI-wire ke hain, yaha nahi aate.
            speedFromExtraBody(request.extraBody)?.let { put("speed", it) }
        }
    }

    private fun speedFromExtraBody(extraBody: JsonObject?): String? {
        val raw = extraBody?.get("speed") as? JsonPrimitive ?: return null
        return raw.contentOrNull?.takeIf { it == "fast" }
    }

    // ------------------------------------------------------------------
    // Message conversion — asal `convert_messages_to_anthropic`
    //
    // Is app ke ChatMessageDto me reasoning/thinking blocks rakhe hi
    // nahi jate, isliye Python ke signature-replay wale hisse yaha
    // lagu nahi hote. Bacha hua saara kaam hu-ba-hu hai: system alag
    // param me, tool → tool_result (saath wale user message me
    // merge), tool_use/tool_result ki jodi ki safai, consecutive
    // same-role merge, pehla message user, khaali text ki safai.
    // ------------------------------------------------------------------

    /** Beech ka roop — role + blocks (merge/safai isi par hoti hai). */
    private class ConvMsg(val role: String, val blocks: MutableList<JsonObject>)

    private fun convertMessages(
        messages: List<ChatMessageDto>
    ): Pair<JsonElement?, List<JsonObject>> {
        var system: JsonElement? = null
        val out = mutableListOf<ConvMsg>()
        for (m in messages) {
            when (m.role) {
                "system" -> system = convertSystem(m)
                "assistant" -> out.add(ConvMsg("assistant", convertAssistantBlocks(m)))
                "tool" -> appendToolResult(out, m)
                else -> out.add(ConvMsg("user", convertUserBlocks(m)))
            }
        }
        stripOrphanedToolBlocks(out)
        val merged = mergeConsecutiveRoles(out)
        ensureLeadingUserTurn(merged)
        if (merged.isEmpty()) {
            merged.add(ConvMsg("user", mutableListOf(textBlock("(empty message)"))))
        }
        val wire = merged.map { cm ->
            buildJsonObject {
                put("role", cm.role)
                putJsonArray("content") { for (b in cm.blocks) add(b) }
            }
        }
        return Pair(system, wire)
    }

    /** System message → `system` param (string, ya markers hon toh block list). */
    private fun convertSystem(m: ChatMessageDto): JsonElement? {
        val parts = m.contentParts
        if (parts != null) {
            val blocks = blocksFromParts(parts)
            if (blocks.isNotEmpty()) {
                return buildJsonArray { for (b in blocks) add(b) }
            }
        }
        val content = m.content
        if (content.isNullOrBlank()) return null
        val marker = m.cacheControl
        if (marker != null) {
            return JsonArray(listOf(textBlock(content, marker)))
        }
        return JsonPrimitive(content)
    }

    private fun convertUserBlocks(m: ChatMessageDto): MutableList<JsonObject> {
        val blocks = mutableListOf<JsonObject>()
        val parts = m.contentParts
        if (parts != null) {
            blocks += blocksFromParts(parts)
        } else {
            val content = m.content
            blocks += textBlock(
                if (content.isNullOrBlank()) "(empty message)" else content
            )
        }
        applyTopLevelMarker(blocks, m.cacheControl)
        return blocks
    }

    private fun convertAssistantBlocks(m: ChatMessageDto): MutableList<JsonObject> {
        val blocks = mutableListOf<JsonObject>()
        val parts = m.contentParts
        if (parts != null) {
            blocks += blocksFromParts(parts)
        } else {
            val content = m.content
            if (!content.isNullOrBlank()) blocks += textBlock(content)
        }
        m.toolCalls?.forEach { tc ->
            blocks += buildJsonObject {
                put("type", "tool_use")
                put("id", sanitizeToolId(tc.id))
                put("name", tc.function.name)
                put("input", parseToolArguments(tc.function.arguments))
            }
        }
        applyTopLevelMarker(blocks, m.cacheControl)
        if (blocks.isEmpty()) blocks += textBlock("(empty)")
        return blocks
    }

    /** Tool message → tool_result block; pichhle tool_result wale user message me merge. */
    private fun appendToolResult(out: MutableList<ConvMsg>, m: ChatMessageDto) {
        val block = buildJsonObject {
            put("type", "tool_result")
            put("tool_use_id", sanitizeToolId(m.toolCallId ?: ""))
            val parts = m.contentParts
            if (parts != null) {
                val inner = blocksFromParts(parts)
                putJsonArray("content") {
                    if (inner.isEmpty()) {
                        add(textBlock("(no output)"))
                    } else {
                        for (b in inner) add(b)
                    }
                }
            } else {
                val content = m.content
                put("content", if (content.isNullOrBlank()) "(no output)" else content)
            }
            m.cacheControl?.let { put("cache_control", cacheControlJson(it)) }
        }
        val last = out.lastOrNull()
        if (last != null && last.role == "user" &&
            last.blocks.isNotEmpty() &&
            last.blocks.all { it.stringField("type") == "tool_result" }
        ) {
            last.blocks += block
        } else {
            out.add(ConvMsg("user", mutableListOf(block)))
        }
    }

    /**
     * Content parts → text blocks. Khaali part chhod diya jata hai;
     * us par marker ho toh marker aakhri bache hue block par ghisak
     * jata hai (asal blank-block relocation wali soch).
     */
    private fun blocksFromParts(
        parts: List<MessageContentPartDto>
    ): MutableList<JsonObject> {
        val blocks = mutableListOf<JsonObject>()
        var relocated: CacheControlDto? = null
        for (part in parts) {
            val text = part.text
            if (text.isNullOrBlank()) {
                if (part.cacheControl != null) relocated = part.cacheControl
                continue
            }
            blocks += textBlock(text, part.cacheControl)
        }
        val marker = relocated
        if (marker != null && blocks.isNotEmpty()) {
            val lastIdx = blocks.lastIndex
            val lastBlock = blocks[lastIdx]
            if (lastBlock["cache_control"] == null) {
                blocks[lastIdx] = buildJsonObject {
                    for ((k, v) in lastBlock) put(k, v)
                    put("cache_control", cacheControlJson(marker))
                }
            }
        }
        return blocks
    }

    /** Message-level marker → aakhri text/tool_use block par (asal adapter yahi karta hai). */
    private fun applyTopLevelMarker(
        blocks: MutableList<JsonObject>,
        marker: CacheControlDto?
    ) {
        if (marker == null) return
        val idx = blocks.indexOfLast {
            val t = it.stringField("type")
            t == "text" || t == "tool_use"
        }
        if (idx < 0) return
        val block = blocks[idx]
        if (block["cache_control"] != null) return
        blocks[idx] = buildJsonObject {
            for ((k, v) in block) put(k, v)
            put("cache_control", cacheControlJson(marker))
        }
    }

    /** Jodi tooti ho toh tool_use/tool_result saaf karo (asal `_strip_orphaned_tool_blocks`). */
    private fun stripOrphanedToolBlocks(out: MutableList<ConvMsg>) {
        // Pass 1: tool_use jiska natija theek agle user message me nahi.
        for (i in out.indices) {
            val msg = out[i]
            if (msg.role != "assistant") continue
            val useIds = msg.blocks
                .filter { it.stringField("type") == "tool_use" }
                .mapNotNull { it.stringField("id") }
                .toSet()
            if (useIds.isEmpty()) continue
            val next = out.getOrNull(i + 1)
            val resultIds = if (next != null && next.role == "user") {
                next.blocks
                    .filter { it.stringField("type") == "tool_result" }
                    .mapNotNull { it.stringField("tool_use_id") }
                    .toSet()
            } else {
                emptySet()
            }
            val orphaned = useIds - resultIds
            if (orphaned.isEmpty()) continue
            msg.blocks.removeAll {
                it.stringField("type") == "tool_use" &&
                    (it.stringField("id") ?: "") in orphaned
            }
            if (msg.blocks.isEmpty()) msg.blocks += textBlock("(tool call removed)")
        }
        // Pass 2: tool_result jiska tool_use kahin bacha hi nahi.
        val surviving = HashSet<String>()
        for (msg in out) {
            if (msg.role != "assistant") continue
            for (b in msg.blocks) {
                if (b.stringField("type") == "tool_use") {
                    b.stringField("id")?.let { surviving.add(it) }
                }
            }
        }
        for (msg in out) {
            if (msg.role != "user") continue
            val before = msg.blocks.size
            msg.blocks.removeAll {
                it.stringField("type") == "tool_result" &&
                    (it.stringField("tool_use_id") ?: "") !in surviving
            }
            if (msg.blocks.size != before && msg.blocks.isEmpty()) {
                msg.blocks += textBlock("(tool result removed)")
            }
        }
    }

    /** Consecutive same-role messages ek me (Anthropic alternation maangta hai). */
    private fun mergeConsecutiveRoles(out: List<ConvMsg>): MutableList<ConvMsg> {
        val merged = mutableListOf<ConvMsg>()
        for (msg in out) {
            val last = merged.lastOrNull()
            if (last != null && last.role == msg.role) {
                last.blocks += msg.blocks
            } else {
                merged.add(ConvMsg(msg.role, msg.blocks.toMutableList()))
            }
        }
        return merged
    }

    /** Pehla message user hi ho — warna placeholder user turn aage lagta hai. */
    private fun ensureLeadingUserTurn(out: MutableList<ConvMsg>) {
        if (out.isNotEmpty() && out[0].role != "user") {
            out.add(0, ConvMsg("user", mutableListOf(textBlock("(empty)"))))
        }
    }

    private fun textBlock(text: String, marker: CacheControlDto? = null): JsonObject =
        buildJsonObject {
            put("type", "text")
            put("text", text)
            marker?.let { put("cache_control", cacheControlJson(it)) }
        }

    private fun cacheControlJson(c: CacheControlDto): JsonObject = buildJsonObject {
        put("type", c.type)
        c.ttl?.let { put("ttl", it) }
    }

    /** Tool ke arguments (JSON string) → object; kharab/non-object par khaali object. */
    private fun parseToolArguments(raw: String): JsonObject {
        if (raw.isBlank()) return buildJsonObject {}
        return try {
            json.parseToJsonElement(raw) as? JsonObject ?: buildJsonObject {}
        } catch (e: Exception) {
            buildJsonObject {}
        }
    }

    // ------------------------------------------------------------------
    // Tool conversion — asal `convert_tools_to_anthropic`
    // ------------------------------------------------------------------

    private fun convertTools(tools: List<ToolDefinitionDto>?): JsonArray {
        if (tools.isNullOrEmpty()) return JsonArray(emptyList())
        val seen = HashSet<String>()
        val out = mutableListOf<JsonElement>()
        for (tool in tools) {
            val name = tool.function.name
            // Anthropic duplicate tool naam par hard-400 karta hai — dusra chhodo.
            if (name.isNotBlank() && !seen.add(name)) continue
            out += buildJsonObject {
                put("name", name)
                tool.function.description?.let { put("description", it) }
                put("input_schema", normalizeToolInputSchema(tool.function.parameters))
                tool.cacheControl?.let { put("cache_control", cacheControlJson(it)) }
            }
        }
        return JsonArray(out)
    }

    /**
     * Schema ki safai (asal `_normalize_tool_input_schema`):
     * nullable union (`anyOf`/`oneOf` me ek `{"type":"null"}` shakh)
     * ko asli shakh se badlo, upar ke oneOf/allOf/anyOf hatao,
     * object schema me `properties` pakka karo.
     */
    private fun normalizeToolInputSchema(schema: JsonObject?): JsonObject {
        if (schema == null) {
            return buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {}
            }
        }
        val collapsed = collapseNullableUnions(schema) as? JsonObject ?: schema
        val banned = setOf("oneOf", "allOf", "anyOf")
        val hasBanned = collapsed.keys.any { it in banned }
        return buildJsonObject {
            for ((k, v) in collapsed) {
                if (k in banned) continue
                put(k, v)
            }
            if (hasBanned && collapsed["type"] == null) put("type", "object")
            val type = (collapsed["type"] as? JsonPrimitive)?.contentOrNull
            if (type == "object" && collapsed["properties"] !is JsonObject) {
                putJsonObject("properties") {}
            }
        }
    }

    private fun collapseNullableUnions(element: JsonElement): JsonElement {
        return when (element) {
            is JsonArray -> JsonArray(element.map { collapseNullableUnions(it) })
            is JsonObject -> {
                val processed = LinkedHashMap<String, JsonElement>()
                for ((k, v) in element) processed[k] = collapseNullableUnions(v)
                for (unionKey in listOf("anyOf", "oneOf")) {
                    val branches = processed[unionKey] as? JsonArray ?: continue
                    if (branches.size != 2) continue
                    val nullBranch = branches.indexOfFirst {
                        (it as? JsonObject)?.get("type")?.let { t ->
                            (t as? JsonPrimitive)?.contentOrNull
                        } == "null"
                    }
                    if (nullBranch < 0) continue
                    val other = branches[if (nullBranch == 0) 1 else 0] as? JsonObject
                        ?: continue
                    val merged = LinkedHashMap<String, JsonElement>()
                    for ((k, v) in other) merged[k] = v
                    for ((k, v) in processed) {
                        if (k != unionKey) merged[k] = v
                    }
                    return JsonObject(merged)
                }
                JsonObject(processed)
            }
            else -> element
        }
    }

    // ------------------------------------------------------------------
    // Thinking — asal `_thinking_kwargs` + model pehchan ki talikaein
    // ------------------------------------------------------------------

    private class ThinkingPlan(
        val thinkingJson: JsonObject?,
        val outputConfigEffort: String?,
        val temperatureOverride: Double?,
        val maxTokensFloor: Int?
    )

    private fun thinkingKwargs(
        reasoningEffort: String?,
        model: String
    ): ThinkingPlan? {
        val raw = reasoningEffort?.trim()?.lowercase()
        if (raw.isNullOrEmpty()) return null
        if (raw == "none") {
            // Is app me reasoning_effort "none" = reasoning band ki
            // ichha (profile wahi bhejta hai jab enabled=false ya
            // effort none ho) — asal enabled=False wala rasta.
            if (modelMatches(model, BETWEEN_TOOLS_OFF_CLAUDE_SUBSTRINGS)) {
                return ThinkingPlan(
                    buildJsonObject { put("type", "between_tools") },
                    null, null, null
                )
            }
            if (acceptsThinkingDisable(model)) {
                return ThinkingPlan(
                    buildJsonObject { put("type", "disabled") },
                    null, null, null
                )
            }
            return null
        }
        // Haiku par extended thinking hai hi nahi — bilkul chhodo.
        if ("haiku" in model.lowercase()) return null
        if (supportsAdaptiveThinking(model)) {
            var effort = ADAPTIVE_EFFORT_MAP[raw] ?: "medium"
            if (effort == "xhigh" && !supportsXhighEffort(model)) effort = "max"
            return ThinkingPlan(
                buildJsonObject {
                    put("type", "adaptive")
                    put("display", "summarized")
                },
                effort, null, null
            )
        }
        val budget = THINKING_BUDGET[raw] ?: 8000
        return ThinkingPlan(
            buildJsonObject {
                put("type", "enabled")
                put("budget_tokens", budget)
            },
            null, 1.0, budget + 4096
        )
    }

    private fun isClaudeModel(model: String): Boolean =
        "claude" in model.lowercase()

    private fun modelMatches(model: String, substrings: List<String>): Boolean {
        val m = model.lowercase()
        return substrings.any { it in m }
    }

    /** Kimi/Moonshot family — asal pehchan (bare slug ke aakhir se). */
    private fun isKimiFamilyModel(model: String): Boolean {
        val m = model.trim().lowercase().substringAfterLast("/")
        if (m.isEmpty()) return false
        return m in KIMI_FAMILY_EXACT_SLUGS ||
            KIMI_FAMILY_MODEL_PREFIXES.any { m.startsWith(it) }
    }

    private fun supportsAdaptiveThinking(model: String): Boolean =
        isKimiFamilyModel(model) ||
            (isClaudeModel(model) &&
                !modelMatches(model, LEGACY_MANUAL_THINKING_CLAUDE_SUBSTRINGS))

    private fun supportsXhighEffort(model: String): Boolean =
        supportsAdaptiveThinking(model) &&
            !modelMatches(model, NO_XHIGH_CLAUDE_SUBSTRINGS)

    private fun acceptsThinkingDisable(model: String): Boolean =
        isClaudeModel(model) && supportsAdaptiveThinking(model) &&
            !modelMatches(
                model,
                MANDATORY_THINKING_CLAUDE_SUBSTRINGS + BETWEEN_TOOLS_OFF_CLAUDE_SUBSTRINGS
            )

    private fun forbidsSamplingParams(model: String): Boolean =
        isClaudeModel(model) && !modelMatches(
            model,
            NO_XHIGH_CLAUDE_SUBSTRINGS + LEGACY_MANUAL_THINKING_CLAUDE_SUBSTRINGS
        )

    // ------------------------------------------------------------------
    // Model naam + max_tokens — asal `normalize_model_name` /
    // `_get_anthropic_max_output`
    // ------------------------------------------------------------------

    private fun normalizeModelName(model: String, preserveDots: Boolean = false): String {
        var m = model
        if (m.lowercase().startsWith("anthropic/")) {
            m = m.substring("anthropic/".length)
        }
        val lower = m.lowercase()
        val isBedrockId = BEDROCK_REGION_PREFIXES.any { lower.startsWith(it) } ||
            lower.startsWith("anthropic.")
        if (!preserveDots && !isBedrockId &&
            (lower.startsWith("claude-") || lower.startsWith("anthropic/"))
        ) {
            m = m.replace(".", "-")
        }
        return m
    }

    private fun anthropicMaxOutputTokens(model: String): Int {
        val m = model.lowercase().replace(".", "-")
        val bestKey = ANTHROPIC_OUTPUT_LIMITS.keys
            .filter { it in m }
            .maxByOrNull { it.length }
        return if (bestKey != null) {
            ANTHROPIC_OUTPUT_LIMITS.getValue(bestKey)
        } else {
            ANTHROPIC_DEFAULT_OUTPUT_LIMIT
        }
    }

    // ------------------------------------------------------------------
    // Jawab ki safai — asal transport ki `normalize_response`
    // ------------------------------------------------------------------

    private fun normalizeResponse(root: JsonObject): ChatCompletionResponse {
        val textParts = mutableListOf<String>()
        val toolCalls = mutableListOf<ToolCallDto>()
        val content = root["content"] as? JsonArray
        if (content != null) {
            for (el in content) {
                val block = el as? JsonObject ?: continue
                when (block.stringField("type")) {
                    "text" -> block.stringField("text")?.let { textParts.add(it) }
                    "tool_use" -> toolCalls.add(
                        ToolCallDto(
                            id = block.stringField("id") ?: "",
                            function = FunctionCallDto(
                                name = block.stringField("name") ?: "",
                                arguments = block["input"]?.toString() ?: "{}"
                            )
                        )
                    )
                    // thinking / redacted_thinking — content me nahi
                    // jata (DTO me reasoning ka khana hi nahi hai).
                }
            }
        }
        val usageObj = root["usage"] as? JsonObject
        val usage = if (usageObj != null) {
            val prompt = (usageObj.intField("input_tokens") ?: 0) +
                (usageObj.intField("cache_read_input_tokens") ?: 0) +
                (usageObj.intField("cache_creation_input_tokens") ?: 0)
            val completion = usageObj.intField("output_tokens") ?: 0
            UsageDto(
                promptTokens = prompt,
                completionTokens = completion,
                totalTokens = prompt + completion
            )
        } else {
            null
        }
        return ChatCompletionResponse(
            id = root.stringField("id"),
            choices = listOf(
                ChoiceDto(
                    index = 0,
                    message = ChatMessageDto(
                        role = "assistant",
                        content = if (textParts.isEmpty()) {
                            null
                        } else {
                            textParts.joinToString("\n")
                        },
                        toolCalls = toolCalls.ifEmpty { null }
                    ),
                    finishReason = mapStopReason(root.stringField("stop_reason"))
                )
            ),
            usage = usage
        )
    }

    /** Anthropic stop_reason → OpenAI finish_reason (asal `_STOP_REASON_MAP`). */
    private fun mapStopReason(raw: String?): String? {
        if (raw == null) return null
        return when (raw) {
            "end_turn", "stop_sequence" -> "stop"
            "tool_use" -> "tool_calls"
            "max_tokens", "model_context_window_exceeded" -> "length"
            "refusal" -> "content_filter"
            else -> "stop"
        }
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
    // HTTP — URL, auth, betas (asal `build_anthropic_client`)
    // ------------------------------------------------------------------

    private fun buildHttpRequest(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        bodyJson: String
    ): Request {
        val style = authStyle(baseUrl, apiKey)
        val builder = Request.Builder()
            .url(messagesUrl(baseUrl))
            .header("anthropic-version", ANTHROPIC_VERSION)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
        val key = apiKey?.trim()
        if (!key.isNullOrEmpty()) {
            if (style == AuthStyle.API_KEY) {
                builder.header("x-api-key", key)
            } else {
                builder.header("Authorization", "Bearer $key")
            }
        }
        val betas = betaHeaders(baseUrl, style, speedFromExtraBody(request.extraBody) != null)
        if (betas.isNotEmpty()) {
            builder.header("anthropic-beta", betas.joinToString(","))
        }
        if (style == AuthStyle.OAUTH) {
            builder.header("x-app", "cli")
        }
        request.extraHeaders?.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    /** Asal SDK ki tarah: base ke aakhir ka `/v1` hata kar `/v1/messages` jodo. */
    private fun messagesUrl(baseUrl: String): String {
        var base = baseUrl.trim().trimEnd('/')
        if (base.lowercase().endsWith("/v1")) {
            base = base.dropLast(3).trimEnd('/')
        }
        return "$base/v1/messages"
    }

    private enum class AuthStyle { API_KEY, BEARER, OAUTH }

    private fun authStyle(baseUrl: String, apiKey: String?): AuthStyle {
        val normalized = baseUrl.trim().lowercase()
        if (normalized.startsWith("https://api.kimi.com/coding")) {
            return AuthStyle.BEARER
        }
        if (requiresBearerAuth(baseUrl)) return AuthStyle.BEARER
        val isThirdParty = normalized.isNotEmpty() && "anthropic.com" !in normalized
        if (isThirdParty) return AuthStyle.API_KEY
        if (isOAuthToken(apiKey)) return AuthStyle.OAUTH
        return AuthStyle.API_KEY
    }

    /** Bearer maangne wale endpoints (asal `_requires_bearer_auth`). */
    private fun requiresBearerAuth(baseUrl: String): Boolean {
        val normalized = baseUrl.trim().lowercase()
        if (normalized.isEmpty()) return false
        if (hostMatches(normalized, "inference-api.nousresearch.com")) return true
        if (MINIMAX_ANTHROPIC_PREFIXES.any { normalized.startsWith(it) }) return true
        if ("azure.com" in normalized) return true
        if (hostMatches(normalized, "palantirfoundry.com")) return true
        if (hostMatches(normalized, "api.commandcode.ai")) return true
        return false
    }

    /** OAuth/setup token ki pehchan (asal `_is_oauth_token`). */
    private fun isOAuthToken(key: String?): Boolean {
        val k = key?.trim()
        if (k.isNullOrEmpty() || k.startsWith("sk-ant-api")) return false
        return k.startsWith("sk-ant-") || k.startsWith("eyJ") || k.startsWith("cc-")
    }

    private fun betaHeaders(
        baseUrl: String,
        style: AuthStyle,
        fastSpeed: Boolean
    ): List<String> {
        val betas = mutableListOf<String>()
        val normalized = baseUrl.trim().lowercase()
        val isMinimax = MINIMAX_ANTHROPIC_PREFIXES.any { normalized.startsWith(it) }
        betas += "interleaved-thinking-2025-05-14"
        // MiniMax tool-streaming beta par tool-use fail karta hai — waha nahi.
        if (!isMinimax) betas += "fine-grained-tool-streaming-2025-05-14"
        if (style == AuthStyle.OAUTH) {
            betas += "claude-code-20250219"
            betas += "oauth-2025-04-20"
        }
        if (fastSpeed && hostOf(baseUrl) == "api.anthropic.com") {
            betas += "fast-mode-2026-02-01"
        }
        return betas
    }

    private fun hostOf(baseUrl: String): String {
        return try {
            val raw = baseUrl.trim()
            val uri = java.net.URI(if ("://" in raw) raw else "//$raw")
            (uri.host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }

    private fun hostMatches(baseUrl: String, host: String): Boolean {
        val h = hostOf(baseUrl)
        return h == host || h.endsWith(".$host")
    }

    // ------------------------------------------------------------------
    // Galtiyan
    // ------------------------------------------------------------------

    private fun errorException(
        response: okhttp3.Response,
        body: String
    ): OpenAiClientException {
        val detail = try {
            val root = json.parseToJsonElement(body) as? JsonObject
            val error = root?.get("error") as? JsonObject
            val type = error?.stringField("type")
            val message = error?.stringField("message")
            if (message != null) {
                if (type != null) "$type: $message" else message
            } else {
                body.take(ERROR_BODY_PREVIEW_CHARS)
            }
        } catch (e: Exception) {
            body.take(ERROR_BODY_PREVIEW_CHARS)
        }
        return OpenAiClientException(
            response.code,
            "anthropic messages failed: HTTP ${response.code} — $detail",
            fastLimitHeaders(response)
        )
    }

    /** Fast-mode rate-limit headers (lowercase keys) — [OpenAiClient] wali hi soch. */
    private fun fastLimitHeaders(response: okhttp3.Response): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in FAST_MODE_LIMIT_HEADERS) {
            response.header(name)?.let { out[name] = it }
        }
        return out
    }

    /** Stream ke beech wale `error` event ka HTTP-roop status. */
    private fun streamErrorStatus(type: String?): Int {
        return when (type) {
            "overloaded_error" -> 529
            "rate_limit_error" -> 429
            "authentication_error" -> 401
            "permission_error" -> 403
            "not_found_error" -> 404
            "invalid_request_error" -> 400
            else -> 500
        }
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.intField(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private const val ERROR_BODY_PREVIEW_CHARS = 300
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** Asal Anthropic client ka timeout andaaz (SDK default 900s read). */
        fun defaultAnthropicHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(900, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(900, TimeUnit.SECONDS)
            .build()

        // -- Thinking talikaein (asal anthropic_adapter.py) -----------

        private val THINKING_BUDGET = mapOf(
            "xhigh" to 32000, "high" to 16000, "medium" to 8000, "low" to 4000
        )

        private val ADAPTIVE_EFFORT_MAP = mapOf(
            "ultra" to "max", "max" to "max", "xhigh" to "xhigh",
            "high" to "high", "medium" to "medium", "low" to "low",
            "minimal" to "low"
        )

        private val LEGACY_MANUAL_THINKING_CLAUDE_SUBSTRINGS = listOf(
            "claude-3", "claude-opus-4-0", "claude-opus-4.0",
            "claude-opus-4-1", "claude-opus-4.1",
            "claude-sonnet-4-0", "claude-sonnet-4.0",
            "claude-opus-4-2025", "claude-sonnet-4-2025",
            "claude-opus-4-5", "claude-opus-4.5",
            "claude-sonnet-4-5", "claude-sonnet-4.5",
            "claude-haiku-4-5", "claude-haiku-4.5"
        )

        private val NO_XHIGH_CLAUDE_SUBSTRINGS = listOf(
            "claude-opus-4-6", "claude-opus-4.6",
            "claude-sonnet-4-6", "claude-sonnet-4.6"
        )

        private val MANDATORY_THINKING_CLAUDE_SUBSTRINGS = listOf(
            "claude-fable", "claude-opus-5-5", "claude-opus-5.5"
        )

        private val BETWEEN_TOOLS_OFF_CLAUDE_SUBSTRINGS = listOf(
            "claude-sonnet-5-5", "claude-sonnet-5.5"
        )

        private val KIMI_FAMILY_MODEL_PREFIXES = listOf(
            "kimi-", "kimi_", "moonshot-", "moonshot_",
            "k1.", "k1-", "k2.", "k2-", "k25", "k2.5", "k3.", "k3-"
        )

        private val KIMI_FAMILY_EXACT_SLUGS = setOf("k3")

        private val BEDROCK_REGION_PREFIXES = listOf(
            "global.", "us.", "eu.", "apac.", "ap.", "au.", "jp.",
            "ca.", "sa.", "me.", "af."
        )

        /** Model ki output ceiling (asal `_ANTHROPIC_OUTPUT_LIMITS`). */
        private val ANTHROPIC_OUTPUT_LIMITS = linkedMapOf(
            "claude-fable" to 128000,
            "claude-sonnet-5" to 128000,
            "claude-opus-4-8" to 128000,
            "claude-opus-4-7" to 128000,
            "claude-opus-4-6" to 128000,
            "claude-sonnet-4-6" to 64000,
            "claude-opus-4-5" to 64000,
            "claude-sonnet-4-5" to 64000,
            "claude-haiku-4-5" to 64000,
            "claude-opus-4" to 32000,
            "claude-sonnet-4" to 64000,
            "claude-3-7-sonnet" to 128000,
            "claude-3-5-sonnet" to 8192,
            "claude-3-5-haiku" to 8192,
            "claude-3-opus" to 4096,
            "claude-3-sonnet" to 4096,
            "claude-3-haiku" to 4096,
            "minimax" to 131072,
            "qwen3" to 65536
        )

        private const val ANTHROPIC_DEFAULT_OUTPUT_LIMIT = 128000

        private val MINIMAX_ANTHROPIC_PREFIXES = listOf(
            "https://api.minimax.io/anthropic",
            "https://api.minimaxi.com/anthropic"
        )

        private val TOOL_ID_UNSAFE = Regex("[^a-zA-Z0-9_-]")

        /** Anthropic ko id `[a-zA-Z0-9_-]` me hi chahiye — baaki badlo, khaali kabhi nahi. */
        fun sanitizeToolId(toolId: String): String {
            val cleaned = if (toolId.isEmpty()) {
                ""
            } else {
                TOOL_ID_UNSAFE.replace(toolId, "_")
            }
            return cleaned.ifEmpty { "tool_0" }
        }
    }
}
