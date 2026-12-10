package com.hermes.agent.gateway

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import com.hermes.agent.agent.ChatMessage
import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnResult
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.agent.TurnStreamEvent

/**
 * `/v1/responses` — OpenAI Responses API ka rasta (PARITY_LIST §8).
 *
 * Asal roop: `gateway/platforms/api_server_openai_routes.py` ka
 * `OpenAICompatRoutesMixin` (`_handle_responses`,
 * `_handle_get_response`, `_handle_delete_response`) + `_ResponsesStream`
 * SSE writer + `api_server.py` ka `ResponseStore`.
 *
 * Teen endpoints — asal me sirf yehi teen hain (koi list, koi
 * cancel, koi background nahi):
 * - POST /v1/responses — turn chalao (stream ya ek JSON jawab),
 *   `store` (default true) ho toh snapshot `ResponseStore` me.
 * - GET /v1/responses/{id} — stored response wapas do (404 na mile toh).
 * - DELETE /v1/responses/{id} — stored response hatao (404 na mile toh).
 *
 * Chaining: `previous_response_id` pichli stored response ki
 * transcript + session + instructions uthata hai; `conversation`
 * naam ko taaza response se jodta hai (dono ek saath 400);
 * explicit `conversation_history` chaining se upar hai.
 * Turn wahi agent loop chalata hai jo `/v1/chat/completions`
 * chalata hai (`runConversationStreaming` hi ek engine hai —
 * non-streaming bhi usi se ikattha karke jawab deta hai, taaki
 * output items dono roop me ek jaise banein).
 *
 * Deviations (jaankaar, KDoc me darj):
 * - function_call_output items nahi bante — native turn events me
 *   tool natija nahi aata (sirf ToolCalls); function_call items
 *   terminal par completed ke roop me band hote hain (asal
 *   non-streaming roop jaisa).
 * - reasoning output items nahi bante — native turn events me
 *   reasoning burst nahi aata.
 * - Text delta batching (asal 50ms) nahi — native chat SSE ki
 *   tarah har TextDelta turant jata hai.
 * - `truncation: "auto"` alag se nahi kata jata — agent ki
 *   built-in compression (Tier 1/2) hi context sambhalti hai.
 * - Multimodal input (image parts) 400 hai — native TurnRequest
 *   sirf text leta hai (chat route jaisa).
 * - Idempotency-Key / concurrency cap nahi — alag §8 hisse hain.
 * - Session-key header (X-Hermes-Session-Key) nahi — native
 *   server me session-key ka concept hi nahi; body `session_id`
 *   ya `X-Hermes-Session-Id` header chalta hai (chat route jaisa).
 */
private val responsesJson = Json { ignoreUnknownKeys = true }

/** JsonElement se string nikaalo — primitive na ho (object/array) toh null, throw nahi. */
private fun JsonElement?.safeContent(): String? =
    runCatching { this?.jsonPrimitive }.getOrNull()?.contentOrNull

// ---------------------------------------------------------------------------
// IDs — asal `resp_` + 28 hex, `msg_`/`rs_`/`fc_`/`fco_` + 24 hex
// ---------------------------------------------------------------------------

private fun newHexId(prefix: String, hexChars: Int): String {
    val hex = UUID.randomUUID().toString().replace("-", "")
    return prefix + hex.take(hexChars)
}

private fun newResponseId(): String = newHexId("resp_", 28)
private fun newMessageId(): String = newHexId("msg_", 24)
private fun newReasoningId(): String = newHexId("rs_", 24)
private fun newFunctionCallId(): String = newHexId("fc_", 24)
private fun newFunctionCallOutputId(): String = newHexId("fco_", 24)

// ---------------------------------------------------------------------------
// Output items + envelope (asal ke `_message_item`, `_reasoning_item`,
// `_extract_output_items`, `terminal_envelope` ke roop)
// ---------------------------------------------------------------------------

/** Responses `message` output item — ek `output_text` part ke saath. */
fun responsesMessageItem(text: String): JsonObject = buildJsonObject {
    put("type", "message")
    put("role", "assistant")
    putJsonArray("content") {
        add(
            buildJsonObject {
                put("type", "output_text")
                put("text", text)
            }
        )
    }
}

/** Completed `reasoning` output item (asal `_reasoning_item`). */
fun responsesReasoningItem(text: String): JsonObject = buildJsonObject {
    put("id", newReasoningId())
    put("type", "reasoning")
    put("status", "completed")
    putJsonArray("summary") {
        add(
            buildJsonObject {
                put("type", "summary_text")
                put("text", text)
            }
        )
    }
}

/** `function_call` output item — asal `_extract_output_items` jaisa (completed). */
fun responsesFunctionCallItem(
    name: String,
    arguments: String,
    callId: String,
    itemId: String = newFunctionCallId()
): JsonObject =
    buildJsonObject {
        put("id", itemId)
        put("type", "function_call")
        put("status", "completed")
        put("name", name)
        put("arguments", arguments)
        put("call_id", callId)
    }

/** `function_call_output` output item (asal `_extract_output_items` jaisa). */
fun responsesFunctionCallOutputItem(callId: String, outputText: String): JsonObject =
    buildJsonObject {
        put("id", newFunctionCallOutputId())
        put("type", "function_call_output")
        put("status", "completed")
        put("call_id", callId)
        putJsonArray("output") {
            add(
                buildJsonObject {
                    put("type", "input_text")
                    put("text", outputText)
                }
            )
        }
    }

/** OpenAI Responses `usage` block — sirf teen token keys (asal `_USAGE_TOKEN_KEYS`). */
fun responsesUsagePayload(inputTokens: Long, outputTokens: Long): JsonObject = buildJsonObject {
    put("input_tokens", inputTokens)
    put("output_tokens", outputTokens)
    put("total_tokens", inputTokens + outputTokens)
}

/**
 * Envelope — wire key order asal jaisi: id, object, status,
 * created_at, model, output, [error], usage.
 */
fun responsesEnvelope(
    responseId: String,
    status: String,
    createdAt: Long,
    model: String,
    output: List<JsonObject>,
    usage: JsonObject,
    error: String? = null
): JsonObject = buildJsonObject {
    put("id", responseId)
    put("object", "response")
    put("status", status)
    put("created_at", createdAt)
    put("model", model)
    putJsonArray("output") {
        output.forEach { add(it) }
    }
    if (error != null) {
        putJsonObject("error") {
            put("message", error)
            put("type", "server_error")
        }
    }
    put("usage", usage)
}

/** Text ka head + kata hua hissa batane wala marker (asal `_cap_text`). */
fun responsesCapText(text: String, keep: Int): String =
    text.take(keep) + "...[" + (text.length - keep).toString() + " more chars]"

/**
 * Terminal payload ko ~100KB ke andar rakho — bade tool payload
 * kaato (asal `_trim_tool_items`; clients ko poori detail
 * incremental events se mil chuki hoti hai).
 */
fun responsesTrimToolItems(items: List<JsonObject>): List<JsonObject> = items.map { item ->
    when (item["type"].safeContent()) {
        "function_call" -> {
            val argsRaw = item["arguments"].safeContent() ?: return@map item
            val args = runCatching { responsesJson.parseToJsonElement(argsRaw).jsonObject }.getOrNull()
                ?: return@map item
            var changed = false
            val trimmed = buildJsonObject {
                args.entries.forEach { (key, value) ->
                    val text = value.safeContent()
                    if (key in setOf("content", "query", "pattern", "old_string", "new_string") &&
                        text != null && text.length > 500
                    ) {
                        put(key, "[${text.length} chars — truncated for response.completed]")
                        changed = true
                    } else {
                        put(key, value)
                    }
                }
            }
            if (!changed) item else buildJsonObject {
                item.entries.forEach { (key, value) ->
                    if (key == "arguments") put(key, responsesJson.encodeToString(JsonObject.serializer(), trimmed))
                    else put(key, value)
                }
            }
        }
        "function_call_output" -> {
            val output = item["output"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@map item
            if (output["type"].safeContent() != "input_text") return@map item
            val text = output["text"].safeContent() ?: return@map item
            if (text.length <= 1000) return@map item
            val capped = buildJsonObject {
                output.entries.forEach { (key, value) ->
                    if (key == "text") put(key, responsesCapText(text, 500)) else put(key, value)
                }
            }
            buildJsonObject {
                item.entries.forEach { (key, value) ->
                    if (key == "output") {
                        putJsonArray(key) { add(capped) }
                    } else put(key, value)
                }
            }
        }
        else -> item
    }
}

/**
 * Stored transcript me tool outputs / tool-call argument blobs
 * kaato (asal `_cap_history_tool_outputs`; max_chars <= 0 ho toh
 * verbatim — asal config ka default bhi 0 hai).
 */
fun responsesCapHistoryToolOutputs(history: List<JsonObject>, maxChars: Int): List<JsonObject> {
    if (maxChars <= 0) return history
    return history.map { msg ->
        var out: JsonObject = msg
        val content = msg["content"].safeContent()
        if (msg["role"].safeContent() == "tool" &&
            content != null && content.length > maxChars
        ) {
            out = buildJsonObject {
                msg.entries.forEach { (key, value) ->
                    if (key == "content") put(key, responsesCapText(content, maxChars))
                    else put(key, value)
                }
            }
        }
        val toolCalls = msg["tool_calls"]?.jsonArray
        if (msg["role"].safeContent() == "assistant" && toolCalls != null) {
            val cappedCalls = buildJsonArray {
                toolCalls.forEach { callElement ->
                    val call = callElement.jsonObject
                    val fn = call["function"]?.jsonObject
                    val rawArgs = fn?.get("arguments").safeContent()
                    if (fn == null || rawArgs == null) {
                        add(callElement)
                    } else {
                        val args = runCatching {
                            responsesJson.parseToJsonElement(rawArgs).jsonObject
                        }.getOrNull()
                        if (args == null) {
                            add(callElement)
                        } else {
                            var changed = false
                            val trimmedArgs = buildJsonObject {
                                args.entries.forEach { (key, value) ->
                                    val text = value.safeContent()
                                    if (text != null && text.length > maxChars) {
                                        put(key, responsesCapText(text, maxChars))
                                        changed = true
                                    } else put(key, value)
                                }
                            }
                            if (!changed) {
                                add(callElement)
                            } else {
                                add(
                                    buildJsonObject {
                                        call.entries.forEach { (key, value) ->
                                            if (key == "function") {
                                                putJsonObject(key) {
                                                    fn.entries.forEach { (fnKey, fnValue) ->
                                                        if (fnKey == "arguments") {
                                                            put(
                                                                fnKey,
                                                                responsesJson.encodeToString(
                                                                    JsonObject.serializer(), trimmedArgs
                                                                )
                                                            )
                                                        } else put(fnKey, fnValue)
                                                    }
                                                }
                                            } else put(key, value)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
            out = buildJsonObject {
                out.entries.forEach { (key, value) ->
                    if (key == "tool_calls") put(key, cappedCalls) else put(key, value)
                }
            }
        }
        out
    }
}

// ---------------------------------------------------------------------------
// Request parsing (shuddh — fixture se jaancha ja sakta hai)
// ---------------------------------------------------------------------------

/** Route se wapas aane wali HTTP galti (asal `_error_response` / `_invalid_request` jaisi). */
class ResponsesHttpError(val status: HttpStatusCode, message: String) : Exception(message)

/** `input` ka ek message — role + saada text (native TurnRequest sirf text leta hai). */
data class ResponsesInputMessage(val role: String, val content: String)

/** POST /v1/responses ki parse ki hui request. */
data class ResponsesRequest(
    /** Saare input messages (aakhri hi user message hai). */
    val inputMessages: List<ResponsesInputMessage>,
    val instructions: String?,
    val previousResponseId: String?,
    val conversation: String?,
    val conversationHistory: List<ResponsesInputMessage>,
    val store: Boolean,
    val stream: Boolean,
    val model: String?,
    val providerId: String?,
    val sessionId: String?,
    val truncationAuto: Boolean
)

/** Asal `_coerce_request_bool` — "false" string bhi false hi hai. */
fun responsesCoerceBool(value: JsonElement?, default: Boolean): Boolean {
    if (value == null || value is kotlinx.serialization.json.JsonNull) return default
    val primitive = runCatching { value.jsonPrimitive }.getOrNull() ?: return default
    primitive.booleanOrNull?.let { return it }
    primitive.intOrNull?.let { return it != 0 }
    val text = primitive.contentOrNull ?: return default
    return when (text.lowercase().trim()) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> default
    }
}

/** Echoed-back `reasoning` output item — input me aaye toh chhodo (asal #99552). */
fun isResponsesReasoningItem(item: JsonElement): Boolean {
    val obj = runCatching { item.jsonObject }.getOrNull() ?: return false
    return obj["type"].safeContent() == "reasoning"
}

/**
 * Content se saada text nikaalo: string waisi ki waisi; parts list
 * ho toh text/input_text parts jodo. Image part mile toh 400
 * (native agent text-only hai).
 */
fun responsesNormalizeContent(raw: JsonElement?, param: String): String {
    if (raw == null) return ""
    val primitive = runCatching { raw.jsonPrimitive }.getOrNull()
    if (primitive != null) return primitive.contentOrNull ?: ""
    val parts = runCatching { raw.jsonArray }.getOrNull()
        ?: throw ResponsesHttpError(
            HttpStatusCode.BadRequest,
            "'$param' ka content string ya parts list hona chahiye"
        )
    val texts = mutableListOf<String>()
    for (part in parts) {
        val obj = runCatching { part.jsonObject }.getOrNull() ?: continue
        when (obj["type"].safeContent()) {
            "text", "input_text" -> obj["text"].safeContent()?.let { texts.add(it) }
            "image_url", "input_image" -> throw ResponsesHttpError(
                HttpStatusCode.BadRequest,
                "image content '$param' me support nahi hai — sirf text bhejo"
            )
            else -> Unit
        }
    }
    return texts.joinToString("")
}

/** Kya content me dikhne layak payload hai (asal `_content_has_visible_payload`). */
fun responsesHasVisiblePayload(raw: JsonElement?): Boolean {
    if (raw == null) return false
    val primitive = runCatching { raw.jsonPrimitive }.getOrNull()
    if (primitive != null) return !(primitive.contentOrNull.isNullOrBlank())
    val parts = runCatching { raw.jsonArray }.getOrNull() ?: return false
    for (part in parts) {
        val obj = runCatching { part.jsonObject }.getOrNull() ?: continue
        val type = obj["type"].safeContent()?.lowercase()?.trim() ?: continue
        if (type == "image_url" || type == "input_image") return true
        if (type == "text" || type == "input_text") {
            if (!(obj["text"].safeContent().isNullOrBlank())) return true
        }
    }
    return false
}

private fun parseResponsesInputItem(
    item: JsonElement,
    index: Int,
    param: String
): ResponsesInputMessage? {
    val primitive = runCatching { item.jsonPrimitive }.getOrNull()
    if (primitive != null && primitive.isString) {
        return ResponsesInputMessage("user", primitive.contentOrNull ?: "")
    }
    if (isResponsesReasoningItem(item)) return null
    val obj = runCatching { item.jsonObject }.getOrNull()
        ?: throw ResponsesHttpError(
            HttpStatusCode.BadRequest,
            "'$param' ke items string ya message object hone chahiye"
        )
    val content = responsesNormalizeContent(obj["content"], "$param[$index].content")
    return ResponsesInputMessage(
        role = obj["role"].safeContent()?.takeIf { it.isNotBlank() } ?: "user",
        content = content
    )
}

/**
 * POST /v1/responses ki body parse karo — asal `_handle_responses`
 * ki validation wahi (Missing 'input', input ka roop,
 * conversation + previous_response_id takraav,
 * conversation_history ka roop, khaali user message).
 */
fun parseResponsesRequest(body: JsonObject): ResponsesRequest {
    val rawInput = body["input"]
        ?: throw ResponsesHttpError(HttpStatusCode.BadRequest, "Missing 'input' field")
    val instructions = body["instructions"].safeContent()
    val previousResponseId = body["previous_response_id"].safeContent()
    val conversation = body["conversation"].safeContent()
    val store = responsesCoerceBool(body["store"], default = true)
    val stream = responsesCoerceBool(body["stream"], default = false)
    if (conversation != null && previousResponseId != null) {
        throw ResponsesHttpError(
            HttpStatusCode.BadRequest,
            "Cannot use both 'conversation' and 'previous_response_id'"
        )
    }
    val inputMessages = mutableListOf<ResponsesInputMessage>()
    val inputPrimitive = runCatching { rawInput.jsonPrimitive }.getOrNull()
    if (inputPrimitive != null && inputPrimitive.isString) {
        inputMessages.add(ResponsesInputMessage("user", inputPrimitive.contentOrNull ?: ""))
    } else {
        val inputList = runCatching { rawInput.jsonArray }.getOrNull()
            ?: throw ResponsesHttpError(
                HttpStatusCode.BadRequest,
                "'input' must be a string or array"
            )
        inputList.forEachIndexed { idx, item ->
            parseResponsesInputItem(item, idx, "input")?.let { inputMessages.add(it) }
        }
    }
    val conversationHistory = mutableListOf<ResponsesInputMessage>()
    val rawHistory = body["conversation_history"]
    if (rawHistory != null) {
        val historyList = runCatching { rawHistory.jsonArray }.getOrNull()
            ?: throw ResponsesHttpError(
                HttpStatusCode.BadRequest,
                "'conversation_history' must be an array of message objects"
            )
        historyList.forEachIndexed { idx, entry ->
            if (isResponsesReasoningItem(entry)) return@forEachIndexed
            val obj = runCatching { entry.jsonObject }.getOrNull()
            if (obj == null || obj["role"] == null || obj["content"] == null) {
                throw ResponsesHttpError(
                    HttpStatusCode.BadRequest,
                    "conversation_history[$idx] must have 'role' and 'content' fields"
                )
            }
            val content = responsesNormalizeContent(obj["content"], "conversation_history[$idx].content")
            conversationHistory.add(
                ResponsesInputMessage(
                    role = obj["role"].safeContent() ?: "user",
                    content = content
                )
            )
        }
    }
    if (inputMessages.isEmpty()) {
        throw ResponsesHttpError(HttpStatusCode.BadRequest, "No user message found in input")
    }
    val lastContent = inputMessages.last().content
    if (lastContent.isBlank()) {
        throw ResponsesHttpError(HttpStatusCode.BadRequest, "No user message found in input")
    }
    return ResponsesRequest(
        inputMessages = inputMessages,
        instructions = instructions,
        previousResponseId = previousResponseId,
        conversation = conversation,
        conversationHistory = conversationHistory,
        store = store,
        stream = stream,
        model = body["model"].safeContent()?.takeIf { it.isNotBlank() },
        providerId = body["provider"].safeContent()?.takeIf { it.isNotBlank() },
        sessionId = body["session_id"].safeContent()?.takeIf { it.isNotBlank() },
        truncationAuto = body["truncation"].safeContent() == "auto"
    )
}

/** ResponsesInputMessage ko store ki transcript row (JsonObject) me badlo. */
fun ResponsesInputMessage.toHistoryJson(): JsonObject = buildJsonObject {
    put("role", role)
    put("content", content)
}

// ---------------------------------------------------------------------------
// Handler — POST /v1/responses, GET /v1/responses/{id},
// DELETE /v1/responses/{id} (asal ke teen handlers)
// ---------------------------------------------------------------------------

/** Ek turn ka ikattha natija — streaming aur non-streaming, ek roop. */
private data class CollectedTurn(
    val result: TurnResult,
    /** Terminal payload wale output items (trim kiye hue). */
    val outputItems: List<JsonObject>,
    val finalText: String,
    val agentError: String?
)

/**
 * Streaming turn ki state — asal `_ResponsesStream` ka Kotlin
 * roop. Har event me monotonic `sequence_number` (canonical
 * Responses SSE schema). `sink` null ho toh koi SSE nahi likha
 * jata (non-streaming ikattha karna) — state aur terminal payload
 * dono roop me ek jaise bante hain.
 */
private class ResponsesStreamState(
    val responseId: String,
    val model: String,
    val createdAt: Long,
    val sessionId: String,
    val store: ResponseStore?,
    val shouldStore: Boolean,
    val instructions: String?,
    val conversation: String?,
    /** Snapshot ke liye base history (stored/explicit + input[:-1]). */
    val baseHistory: List<JsonObject>,
    val userMessage: String,
    private val sink: (suspend (String) -> Unit)?
) {
    var sequenceNumber = 0
    var outputIndex = 0
    var messageItemId: String = newMessageId()
    var messageOutputIndex: Int? = null
    var messageOpened = false
    val finalTextParts = StringBuilder()
    val emittedItems = mutableListOf<JsonObject>()
    private val pendingToolCalls = mutableListOf<PendingToolCall>()
    var callCounter = 0
    var finalResponseText = ""
    var agentError: String? = null
    var usageInputTokens: Long = 0
    var usageOutputTokens: Long = 0
    var terminalPersisted = false
    var result: TurnResult? = null

    private data class PendingToolCall(
        val callId: String,
        val name: String,
        val arguments: String,
        val itemId: String,
        val outputIndex: Int
    )

    private suspend fun writeEvent(eventType: String, data: JsonObject) {
        val sinkFn = sink ?: return
        val withSequence = buildJsonObject {
            data.entries.forEach { (key, value) -> put(key, value) }
            put("sequence_number", sequenceNumber)
        }
        sequenceNumber += 1
        val frame = "event: $eventType\ndata: " +
            responsesJson.encodeToString(JsonObject.serializer(), withSequence) + "\n\n"
        sinkFn(frame)
    }

    fun envelope(status: String, output: List<JsonObject>, error: String? = null): JsonObject =
        responsesEnvelope(
            responseId = responseId,
            status = status,
            createdAt = createdAt,
            model = model,
            output = output,
            usage = responsesUsagePayload(usageInputTokens, usageOutputTokens),
            error = error
        )

    suspend fun emitCreated() {
        val env = envelope("in_progress", emptyList())
        writeEvent("response.created", buildJsonObject {
            put("type", "response.created")
            put("response", env)
        })
        persistSnapshot(env)
    }

    private suspend fun openMessageItem() {
        if (messageOpened) return
        messageOpened = true
        messageOutputIndex = outputIndex
        outputIndex += 1
        val index = messageOutputIndex ?: 0
        writeEvent("response.output_item.added", buildJsonObject {
            put("type", "response.output_item.added")
            put("output_index", index)
            putJsonObject("item") {
                put("id", messageItemId)
                put("type", "message")
                put("status", "in_progress")
                put("role", "assistant")
                putJsonArray("content") {}
            }
        })
    }

    suspend fun emitTextDelta(delta: String) {
        openMessageItem()
        finalTextParts.append(delta)
        val index = messageOutputIndex ?: 0
        writeEvent("response.output_text.delta", buildJsonObject {
            put("type", "response.output_text.delta")
            put("item_id", messageItemId)
            put("output_index", index)
            put("content_index", 0)
            put("delta", delta)
            putJsonArray("logprobs") {}
        })
    }

    suspend fun emitToolCalls(calls: List<com.hermes.agent.agent.ToolCall>) {
        for (call in calls) {
            callCounter += 1
            val callId = call.id.ifBlank { "call_${responseId.removePrefix("resp_")}_$callCounter" }
            val itemId = newFunctionCallId()
            val index = outputIndex
            outputIndex += 1
            pendingToolCalls.add(
                PendingToolCall(
                    callId = callId,
                    name = call.name,
                    arguments = call.arguments,
                    itemId = itemId,
                    outputIndex = index
                )
            )
            emittedItems.add(
                responsesFunctionCallItem(call.name, call.arguments, callId, itemId = itemId)
            )
            writeEvent("response.output_item.added", buildJsonObject {
                put("type", "response.output_item.added")
                put("output_index", index)
                putJsonObject("item") {
                    put("id", itemId)
                    put("type", "function_call")
                    put("status", "in_progress")
                    put("name", call.name)
                    put("call_id", callId)
                    put("arguments", call.arguments)
                }
            })
        }
    }

    /** Khule function_call items ko terminal par completed band karo (asal non-streaming roop jaisa). */
    suspend fun closeToolCalls() {
        for (pending in pendingToolCalls) {
            writeEvent("response.output_item.done", buildJsonObject {
                put("type", "response.output_item.done")
                put("output_index", pending.outputIndex)
                putJsonObject("item") {
                    put("id", pending.itemId)
                    put("type", "function_call")
                    put("status", "completed")
                    put("name", pending.name)
                    put("call_id", pending.callId)
                    put("arguments", pending.arguments)
                }
            })
        }
        pendingToolCalls.clear()
    }

    suspend fun closeMessageItem() {
        val text = finalResponseText.ifBlank { finalTextParts.toString() }
        finalResponseText = text
        if (!messageOpened) return
        val index = messageOutputIndex ?: 0
        writeEvent("response.output_text.done", buildJsonObject {
            put("type", "response.output_text.done")
            put("item_id", messageItemId)
            put("output_index", index)
            put("content_index", 0)
            put("text", text)
            putJsonArray("logprobs") {}
        })
        writeEvent("response.output_item.done", buildJsonObject {
            put("type", "response.output_item.done")
            put("output_index", index)
            putJsonObject("item") {
                put("id", messageItemId)
                put("type", "message")
                put("status", "completed")
                put("role", "assistant")
                putJsonArray("content") {
                    add(
                        buildJsonObject {
                            put("type", "output_text")
                            put("text", text)
                        }
                    )
                }
            }
        })
    }

    /** Terminal payload — emitted items (trim) + aakhri message item (asal `_final_items`). */
    fun finalItems(): List<JsonObject> {
        val items = responsesTrimToolItems(emittedItems.toList()).toMutableList()
        val text = finalResponseText.ifBlank { agentError ?: "" }
        items.add(responsesMessageItem(text))
        return items
    }

    /** Poori stored transcript (asal `_build_response_conversation_history` ka fallback roop). */
    fun fullHistory(): List<JsonObject> {
        val out = baseHistory.toMutableList()
        out.add(
            buildJsonObject {
                put("role", "user")
                put("content", userMessage)
            }
        )
        val text = finalResponseText.ifBlank { agentError ?: "" }
        out.add(
            buildJsonObject {
                put("role", "assistant")
                put("content", text)
            }
        )
        return responsesCapHistoryToolOutputs(out, maxChars = 0)
    }

    /** Snapshot store karo (store=true ho toh) — asal `persist_snapshot`. */
    fun persistSnapshot(env: JsonObject, history: List<JsonObject>? = null) {
        val storeRef = store ?: return
        if (!shouldStore) return
        val historyToStore = history ?: run {
            val out = baseHistory.toMutableList()
            out.add(
                buildJsonObject {
                    put("role", "user")
                    put("content", userMessage)
                }
            )
            out
        }
        storeRef.put(
            responseId,
            StoredResponse(
                response = env,
                conversationHistory = historyToStore,
                instructions = instructions,
                sessionId = sessionId
            )
        )
        if (conversation != null) {
            storeRef.setConversation(conversation, responseId)
        }
    }

    /** Terminal snapshot nahi bana toh `incomplete` snapshot likho (disconnect/cancel — asal jaisa). */
    fun persistIncompleteIfNeeded() {
        if (!shouldStore || terminalPersisted) return
        val text = finalTextParts.toString().ifBlank { finalResponseText }
        val items = emittedItems.toMutableList()
        if (text.isNotBlank()) items.add(responsesMessageItem(text))
        persistSnapshot(envelope("incomplete", responsesTrimToolItems(items)), history = fullHistory())
    }

    suspend fun emitCompleted() {
        val env = envelope("completed", finalItems())
        persistSnapshot(env, history = fullHistory())
        terminalPersisted = true
        writeEvent("response.completed", buildJsonObject {
            put("type", "response.completed")
            put("response", env)
        })
    }

    suspend fun emitFailed() {
        val error = agentError ?: "turn fail ho gaya"
        val env = envelope("failed", finalItems(), error = error)
        persistSnapshot(env, history = fullHistory())
        terminalPersisted = true
        writeEvent("response.failed", buildJsonObject {
            put("type", "response.failed")
            put("response", env)
        })
    }

    suspend fun emitCrash(error: String) {
        val env = envelope("failed", emittedItems.toList(), error = error)
        writeEvent("response.failed", buildJsonObject {
            put("type", "response.failed")
            put("response", env)
        })
    }

    /** Turn ka natija ikattha karo — streaming aur non-streaming dono ke liye ek engine. */
    suspend fun collectTurn(turnResult: TurnResult): CollectedTurn {
        result = turnResult
        usageInputTokens = turnResult.inputTokens
        usageOutputTokens = turnResult.outputTokens
        if (turnResult.finalMessage?.content?.isNotBlank() == true) {
            finalResponseText = turnResult.finalMessage.content
        }
        if (turnResult.status == TurnStatus.Failed && finalResponseText.isBlank()) {
            agentError = turnResult.error ?: "turn fail ho gaya"
        }
        return CollectedTurn(
            result = turnResult,
            outputItems = finalItems(),
            finalText = finalResponseText.ifBlank { agentError ?: "" },
            agentError = agentError
        )
    }
}

/**
 * `/v1/responses` ka handler — route blocks isey bulate hain.
 * `agent` null ho toh POST 501 deta hai (chat route jaisa);
 * `store` null ho toh in-memory store banta hai (HermesApp
 * file-backed store de — pending wiring; tab tak restart ke
 * paar snapshot nahi tikte).
 */
class ResponsesHandler(
    private val agent: HermesAgent?,
    responseStore: ResponseStore?,
    /** Agent der se bane — sirf asal turn par bulaya jata hai. */
    private val agentProvider: () -> HermesAgent? = { agent }
) {
    private val store: ResponseStore by lazy { responseStore ?: ResponseStore.inMemory() }

    /** POST /v1/responses — turn chalao, stream ya ek JSON jawab. */
    suspend fun handleCreate(call: ApplicationCall) {
        // Local val me pakdo — member property ka smart cast
        // suspend call ke paar nahi tikta.
        val agentRef = try {
            agentProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(
                    ErrorBody(
                        "agent taiyaar nahi ho saka: ${e.javaClass.name}: ${e.message ?: ""}",
                        "server_error"
                    )
                )
            )
            return
        }
        if (agentRef == null) {
            call.respond(
                HttpStatusCode.NotImplemented,
                ErrorResponse(ErrorBody("Responses abhi nahi bana — agent nahi juda.", "not_implemented"))
            )
            return
        }
        val body = try {
            responsesJson.parseToJsonElement(call.receiveText()).jsonObject
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorBody(
                        "request body JSON nahi padha ja saka: ${e.message ?: ""}",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        val request = try {
            parseResponsesRequest(body)
        } catch (e: ResponsesHttpError) {
            call.respond(
                e.status,
                ErrorResponse(ErrorBody(e.message ?: "invalid request", "invalid_request_error"))
            )
            return
        }
        // Chaining resolve karo — asal `_handle_responses` ka kram.
        var previousResponseId = request.previousResponseId
        if (request.conversation != null) {
            previousResponseId = store.getConversation(request.conversation)
        }
        var stored: StoredResponse? = null
        var effectiveInstructions = request.instructions
        var sessionId = request.sessionId
            ?: call.request.header("X-Hermes-Session-Id")?.takeIf { it.isNotBlank() }
        if (request.conversationHistory.isEmpty() && previousResponseId != null) {
            stored = store.get(previousResponseId)
            if (stored == null) {
                call.respond(
                    HttpStatusCode.NotFound,
                    ErrorResponse(
                        ErrorBody(
                            "Previous response not found: $previousResponseId",
                            "invalid_request_error"
                        )
                    )
                )
                return
            }
            if (effectiveInstructions == null) effectiveInstructions = stored.instructions
            sessionId = stored.sessionId
        }
        if (sessionId == null) sessionId = UUID.randomUUID().toString()
        val finalSessionId: String = sessionId

        // Base history — stored (chain) ya explicit, phir input[:-1].
        // Chained session ki history pehle se SessionDB me hai, isliye
        // stored history dobara seed nahi hoti (duplicate se bachao);
        // explicit history aur input[:-1] seed hote hain.
        val seedMessages = mutableListOf<ChatMessage>()
        val baseHistory = mutableListOf<JsonObject>()
        if (request.conversationHistory.isNotEmpty()) {
            request.conversationHistory.forEach { msg ->
                seedMessages.add(ChatMessage(role = msg.role, content = msg.content))
                baseHistory.add(msg.toHistoryJson())
            }
        } else if (stored != null) {
            baseHistory.addAll(stored.conversationHistory)
        }
        val priorInputs = request.inputMessages.dropLast(1)
        priorInputs.forEach { msg ->
            seedMessages.add(ChatMessage(role = msg.role, content = msg.content))
            baseHistory.add(msg.toHistoryJson())
        }
        val userMessage = request.inputMessages.last().content
        if (seedMessages.isNotEmpty()) {
            runCatching {
                agentRef.seedPriorMessages(finalSessionId, seedMessages, effectiveInstructions)
            }
        }

        val responseId = newResponseId()
        val createdAt = System.currentTimeMillis() / 1000
        val model = request.model ?: ""

        if (request.stream) {
            // Streaming — SSE likho, turn ikattha karo (asal `_write_sse_responses`).
            call.response.header("X-Hermes-Session-Id", finalSessionId)
            call.respondTextWriter(ContentType.Text.EventStream) {
                val state = ResponsesStreamState(
                    responseId = responseId,
                    model = model,
                    createdAt = createdAt,
                    sessionId = finalSessionId,
                    store = store,
                    shouldStore = request.store,
                    instructions = effectiveInstructions,
                    conversation = request.conversation,
                    baseHistory = baseHistory,
                    userMessage = userMessage,
                    sink = { frame -> write(frame); flush() }
                )
                try {
                    state.emitCreated()
                    agentRef.runConversationStreaming(
                        TurnRequest(
                            sessionId = finalSessionId,
                            userText = userMessage,
                            requestModel = request.model,
                            requestProviderId = request.providerId,
                            systemPrompt = effectiveInstructions
                        )
                    ).collect { event ->
                        when (event) {
                            is TurnStreamEvent.TextDelta -> state.emitTextDelta(event.text)
                            is TurnStreamEvent.ToolCalls -> state.emitToolCalls(event.calls)
                            is TurnStreamEvent.TurnFinished -> {
                                val collected = state.collectTurn(event.result)
                                if (collected.result.finalMessage?.content?.isNotBlank() == true &&
                                    state.finalTextParts.isEmpty()
                                ) {
                                    // Provider ne aakhri text ek saath diya (koi delta
                                    // nahi aaya) — ek fallback delta (asal
                                    // `collect_result` jaisa).
                                    state.emitTextDelta(collected.finalText)
                                }
                                state.closeToolCalls()
                                state.closeMessageItem()
                                if (state.agentError != null) state.emitFailed() else state.emitCompleted()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    // Client disconnect / server cancel — incomplete
                    // snapshot likho, agent ko roko, phir dobara uthao
                    // (asal disconnect/cancel rasta).
                    state.persistIncompleteIfNeeded()
                    agentRef.cancelTurn(finalSessionId)
                    throw e
                } catch (e: Throwable) {
                    state.persistIncompleteIfNeeded()
                    state.agentError = e.message ?: "turn fail ho gaya"
                    runCatching { state.emitCrash(state.agentError ?: "turn fail ho gaya") }
                }
            }
            return
        }

        // Non-streaming — wahi streaming engine, ikattha karke ek JSON jawab.
        val state = ResponsesStreamState(
            responseId = responseId,
            model = model,
            createdAt = createdAt,
            sessionId = finalSessionId,
            store = store,
            shouldStore = request.store,
            instructions = effectiveInstructions,
            conversation = request.conversation,
            baseHistory = baseHistory,
            userMessage = userMessage,
            sink = null
        )
        var collected: CollectedTurn? = null
        try {
            agentRef.runConversationStreaming(
                TurnRequest(
                    sessionId = finalSessionId,
                    userText = userMessage,
                    requestModel = request.model,
                    requestProviderId = request.providerId,
                    systemPrompt = effectiveInstructions
                )
            ).collect { event ->
                when (event) {
                    is TurnStreamEvent.TextDelta -> state.emitTextDelta(event.text)
                    is TurnStreamEvent.ToolCalls -> state.emitToolCalls(event.calls)
                    is TurnStreamEvent.TurnFinished -> collected = state.collectTurn(event.result)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            state.agentError = e.message ?: "turn fail ho gaya"
        }
        val done = collected
        if (done == null) {
            call.respond(
                HttpStatusCode.BadGateway,
                ErrorResponse(ErrorBody(state.agentError ?: "turn fail ho gaya", "agent_error"))
            )
            return
        }
        // Asal non-streaming: status hamesha "completed", fail par bhi
        // (aakhri message me error text aata hai).
        val finalText = done.finalText
        val env = state.envelope("completed", done.outputItems)
        state.persistSnapshot(env, history = state.fullHistory())
        state.terminalPersisted = true
        call.response.header("X-Hermes-Session-Id", finalSessionId)
        call.respond(env)
    }

    /** GET /v1/responses/{id} — stored response wapas do. */
    suspend fun handleGet(call: ApplicationCall) {
        val responseId = call.parameters["id"].orEmpty()
        val stored = store.get(responseId)
        if (stored == null) {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse(
                    ErrorBody("Response not found: $responseId", "invalid_request_error")
                )
            )
            return
        }
        call.respond(stored.response)
    }

    /** DELETE /v1/responses/{id} — stored response hatao. */
    suspend fun handleDelete(call: ApplicationCall) {
        val responseId = call.parameters["id"].orEmpty()
        if (!store.delete(responseId)) {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse(
                    ErrorBody("Response not found: $responseId", "invalid_request_error")
                )
            )
            return
        }
        call.respond(
            buildJsonObject {
                put("id", responseId)
                put("object", "response")
                put("deleted", true)
            }
        )
    }
}
