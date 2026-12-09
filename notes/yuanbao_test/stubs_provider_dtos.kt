package com.hermes.agent.providers

/**
 * Test stub — oracle harness ke liye: HEAD ke `OpenAiClient.kt` se
 * DTO block ki hu-ba-hu copy (ToolCallDto … FAST_MODE_LIMIT_HEADERS).
 * Asal client class yaha nahi hai — working-copy `OpenAiClient.kt`
 * me is waqt loop ke uncommitted provider-kaam ki duplicate
 * declarations hain (compile nahi hota), isliye test DTO stub par
 * chalta hai; DTO aakaar HEAD jaisa hi hai.
 */
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

@Serializable
data class ToolCallDto(
    /** Streaming tukdo me id pehle tukde me hi aati hai — baad wale
     * tukdo me khaali hoti hai, isliye default "" (accumulator bharta hai). */
    val id: String = "",
    val type: String = "function",
    /** Streaming me parallel tool calls ki pehchan (delta ka `index`). */
    val index: Int? = null,
    val function: FunctionCallDto
)

@Serializable
data class FunctionCallDto(
    /** Streaming tukdo me naam/arguments adhoore aate hain — pehle
     * tukde me naam, baad walo me sirf arguments ka hissa. */
    val name: String = "",
    val arguments: String = ""
)

@Serializable
data class ChatMessageDto(
    /** Streaming delta me role sirf pehle chunk me aata hai — baad
     * wale chunks me role nahi hota, isliye default "assistant". */
    val role: String = "assistant",
    val content: String? = null,
    @SerialName("tool_calls") val toolCalls: List<ToolCallDto>? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    val name: String? = null,
    /** Provider ka structured refusal (choices[0].message.refusal) — micro-compaction ki jaanch ke liye; jawab me na ho toh null. */
    val refusal: String? = null,
    /**
     * Anthropic-style prompt-caching marker (§1 PromptCaching) —
     * top-level (tool/assistant messages) ya parts par. Request-local
     * hi; stored transcript me kabhi nahi. Null ho toh nahi bheja jata.
     */
    @SerialName("cache_control") val cacheControl: CacheControlDto? = null,
    /**
     * Content parts roop — `content` string ki jagah (system split /
     * scaffold split / marked text part). Serializer isse ignore karta
     * hai (Transient) — request JSON `encodeRequest` banata hai.
     */
    @Transient val contentParts: List<MessageContentPartDto>? = null
)

/** Anthropic `cache_control` marker — `{"type": "ephemeral"}` ya TTL ke saath. */
@Serializable
data class CacheControlDto(
    val type: String = "ephemeral",
    val ttl: String? = null
)

/** Message content ka ek part (text) — cache marker ke saath ya bina. */
@Serializable
data class MessageContentPartDto(
    val type: String = "text",
    val text: String? = null,
    @SerialName("cache_control") val cacheControl: CacheControlDto? = null
)

@Serializable
data class ChatCompletionRequest(
    val model: String,
    val messages: List<ChatMessageDto>,
    val stream: Boolean = false,
    val temperature: Double? = null,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    /** Profile se aaya top-level reasoning_effort (FreeLLMAPI wagairah). */
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    @SerialName("extra_body") val extraBody: JsonObject? = null,
    /** Model ko dikhane wale auzaar (Kadam 3 — ToolRegistry se). */
    val tools: List<ToolDefinitionDto>? = null,
    /**
     * Content-addressed cache routing key (§1 PromptCaching) — sirf
     * capable endpoint (exact api.openai.com host) par bheja jata hai.
     * Null ho toh nahi bheja jata.
     */
    @SerialName("prompt_cache_key") val promptCacheKey: String? = null,
    /**
     * OpenAI Priority Processing / Ultrafast (`service_tier`) — §1 fast
     * mode ka static/bounded override. Null ho toh nahi bheja jata.
     * Anthropic Fast Mode `speed` nahi — woh `extra_body` me jata hai.
     */
    @SerialName("service_tier") val serviceTier: String? = null,
    /**
     * Per-request extra headers (wire par nahi) — jaise slot-keyed
     * Grok routes par `x-grok-conv-id`. `encodeRequest` istemal nahi
     * karta; request builder lagata hai.
     */
    @Transient val extraHeaders: Map<String, String>? = null
)

/** Model ko bheja jane wala ek tool — OpenAI function-calling roop. */
@Serializable
data class ToolDefinitionDto(
    val type: String = "function",
    val function: FunctionDefinitionDto,
    /** Anthropic cache marker — sirf tool-cache-plan layout me aakhri tool par. */
    @SerialName("cache_control") val cacheControl: CacheControlDto? = null
)

@Serializable
data class FunctionDefinitionDto(
    val name: String,
    val description: String? = null,
    val parameters: JsonObject? = null
)

@Serializable
data class ChoiceDto(
    val index: Int = 0,
    val message: ChatMessageDto? = null,
    /** Streaming chunk me message ki jagah delta aata hai. */
    val delta: ChatMessageDto? = null,
    @SerialName("finish_reason") val finishReason: String? = null
)

@Serializable
data class UsageDto(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
    @SerialName("total_tokens") val totalTokens: Int? = null
)

@Serializable
data class ChatCompletionResponse(
    val id: String? = null,
    val choices: List<ChoiceDto> = emptyList(),
    val usage: UsageDto? = null
) {
    /** Pehle choice ka text — aam taur par yahi jawab hota hai. */
    fun firstContent(): String? = choices.firstOrNull()?.message?.content
}

/** Audio transcription ka jawab — OpenAI `/audio/transcriptions` roop. */
@Serializable
data class TranscriptionResponse(
    val text: String? = null,
    val language: String? = null,
    val duration: Double? = null
)

@Serializable
data class ModelDto(val id: String = "")

@Serializable
data class ModelListResponse(val data: List<ModelDto> = emptyList())

/** HTTP ya network ki gadbad — status code ke saath (retry neeti Kadam 3 me).
 * `headers`: error response ke headers (lowercase keys) — §1 fast mode
 * ko 429 par fast-limit headers chahiye hote hain (capacity 0 ki
 * pehchan); na ho toh khaali map. */
class OpenAiClientException(
    val statusCode: Int,
    message: String,
    val headers: Map<String, String> = emptyMap()
) : Exception(message)

/** Fast-mode rate-limit headers (asal `_FAST_LIMIT_HEADERS` — yahi ek
 * source of truth hai; `agent/FastMode.kt` bhi yahi list istemal karta
 * hai). 0 ka matlab org ke paas is model ke liye fast capacity nahi. */
val FAST_MODE_LIMIT_HEADERS: List<String> = listOf(
    "anthropic-fast-input-tokens-limit",
    "anthropic-fast-output-tokens-limit"
)
