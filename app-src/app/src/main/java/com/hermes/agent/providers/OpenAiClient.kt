package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * OpenAI-compatible HTTP client — FINAL_PLAN Kadam 2.
 *
 * Asal roop: Hermes me model ko bulana (openai SDK + httpx) — Kotlin me
 * ek hi client: OkHttp + kotlinx-serialization (FINAL_PLAN §2).
 * Pehle sirf chat_completions rasta; Codex/Anthropic-native raaste BAAD ME.
 *
 * - `fetchModels`: GET `{base}/models` (asal `fetch_models`, timeout 8s);
 *   koi bhi gadbad par null — caller phir profile ki fallback list lega.
 * - `chatCompletion`: POST `{base}/chat/completions` (non-streaming).
 * - `chatCompletionStream`: wahi call, SSE se content ke tukde Flow me.
 *
 * Key yaha nahi rakhi jati — caller `ProviderKeyStore` se la kar deta hai.
 * Key khaali ho toh header hi nahi lagta (server mana karega; chupchaap
 * baked key kabhi nahi).
 */

// ------------------------------------------------------------------
// OpenAI wire shapes (sirf wahi fields jo hume chahiye; baaki ignore)
// ------------------------------------------------------------------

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

class OpenAiClient(
    private val okHttp: OkHttpClient = defaultHttpClient(),
    // encodeDefaults=true — zaroori hai: ChatMessageDto.role ka default
    // "assistant" hai (streaming delta me role aksar nahi aata), aur
    // encodeDefaults=false hota toh provider ko bheje gaye assistant
    // message se `role` hi gayab ho jata (galti se bhi default-baraabar
    // field chhup jati hai). Defaults ke saath bheje gaye extra fields
    // (stream:false, type:"function") OpenAI ke liye valid hain.
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
) {
    /**
     * Model list lao. Koi bhi gadbad (network, timeout, HTTP error,
     * kharab JSON) par null — caller fallback list istemal karega.
     * Asal `fetch_models` ka timeout: 8 second.
     */
    suspend fun fetchModels(
        baseUrl: String,
        apiKey: String?,
        timeoutSeconds: Long = FETCH_MODELS_TIMEOUT_SECONDS
    ): List<String>? = withContext(Dispatchers.IO) {
        val url = baseUrl.trimEnd('/') + "/models"
        val client = okHttp.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(url)
            .applyBearer(apiKey)
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                val parsed = try {
                    json.decodeFromString<ModelListResponse>(body)
                } catch (e: Exception) {
                    return@withContext null
                }
                val ids = parsed.data.map { it.id }.filter { it.isNotBlank() }
                if (ids.isEmpty()) null else ids
            }
        } catch (e: Exception) {
            // Network/timeout — caller fallback lega; yaha exception nahi.
            null
        }
    }

    /** Ek poora (non-streaming) chat completion — HTTP error par exception. */
    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest
    ): ChatCompletionResponse = withContext(Dispatchers.IO) {
        val bodyJson = encodeRequest(request)
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .applyBearer(apiKey)
            .applyExtraHeaders(request.extraHeaders)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        okHttp.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw OpenAiClientException(
                    response.code,
                    "chat completions failed: HTTP ${response.code} — " +
                        body.take(ERROR_BODY_PREVIEW_CHARS),
                    fastLimitHeaders(response)
                )
            }
            json.decodeFromString<ChatCompletionResponse>(body)
        }
    }

    /**
     * Ek tasveer ke saath chat completion — `vision_analyze` ke liye.
     *
     * Asal roop: `tools/vision_tools.py` ka native fast path — pixels
     * seedha main (vision-capable) model ko jate hain, alag aux model
     * ko nahi. Shared `ChatMessageDto` ka `content` sirf text hai,
     * isliye yaha request JSON haath se banta hai (`content` ek parts
     * array: text + image_url) — agent loop ke DTOs ko chheda nahi.
     * Jawab wahi `ChatCompletionResponse` roop me aata hai.
     */
    suspend fun chatCompletionWithImage(
        baseUrl: String,
        apiKey: String?,
        model: String,
        text: String,
        imageDataUrl: String,
        maxTokens: Int? = null
    ): ChatCompletionResponse = withContext(Dispatchers.IO) {
        val bodyJson = buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", text)
                        }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", imageDataUrl)
                            }
                        }
                    }
                }
            }
            if (maxTokens != null) put("max_tokens", maxTokens)
        }
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .applyBearer(apiKey)
            .post(
                json.encodeToString(JsonObject.serializer(), bodyJson)
                    .toRequestBody(JSON_MEDIA_TYPE)
            )
            .build()
        okHttp.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw OpenAiClientException(
                    response.code,
                    "chat completions (vision) failed: HTTP ${response.code} — " +
                        body.take(ERROR_BODY_PREVIEW_CHARS)
                )
            }
            json.decodeFromString<ChatCompletionResponse>(body)
        }
    }

    /**
     * Ek video ke saath chat completion — `video_analyze` ke liye.
     *
     * Asal roop: `tools/vision_tools.py` ka `video_analyze_tool` —
     * video base64 data URL ke roop me video-capable model ko jata
     * hai. `chatCompletionWithImage` jaisa haath se bana JSON
     * (`content` parts array: text + video_url) — agent loop ke DTOs
     * ko chheda nahi. Video badi hoti hai isliye call timeout 300s
     * hai (asal aux call ka min timeout 180s tha).
     * Part type `video_url` OpenAI/Gemini-compatible endpoints par
     * chalta hai; provider mana kare (400) toh saaf galti milegi.
     */
    suspend fun chatCompletionWithVideo(
        baseUrl: String,
        apiKey: String?,
        model: String,
        text: String,
        videoDataUrl: String,
        maxTokens: Int? = null
    ): ChatCompletionResponse = withContext(Dispatchers.IO) {
        val client = okHttp.newBuilder()
            .callTimeout(VIDEO_ANALYSIS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val bodyJson = buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", text)
                        }
                        addJsonObject {
                            put("type", "video_url")
                            putJsonObject("video_url") {
                                put("url", videoDataUrl)
                            }
                        }
                    }
                }
            }
            if (maxTokens != null) put("max_tokens", maxTokens)
        }
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .applyBearer(apiKey)
            .post(
                json.encodeToString(JsonObject.serializer(), bodyJson)
                    .toRequestBody(JSON_MEDIA_TYPE)
            )
            .build()
        client.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw OpenAiClientException(
                    response.code,
                    "chat completions (video) failed: HTTP ${response.code} — " +
                        body.take(ERROR_BODY_PREVIEW_CHARS)
                )
            }
            json.decodeFromString<ChatCompletionResponse>(body)
        }
    }

    /**
     * Audio transcription — `transcribe_audio` ke liye.
     *
     * OpenAI-compatible `/audio/transcriptions` (multipart: file +
     * model + optional language). Badi file par call timeout 300s
     * hai. HTTP error par exception; khaali text par khaali jawab.
     */
    suspend fun audioTranscription(
        baseUrl: String,
        apiKey: String?,
        model: String,
        audioFile: File,
        language: String? = null
    ): TranscriptionResponse = withContext(Dispatchers.IO) {
        val client = okHttp.newBuilder()
            .callTimeout(TRANSCRIPTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                audioFile.name,
                audioFile.asRequestBody(AUDIO_MEDIA_TYPE)
            )
            .addFormDataPart("model", model)
            .apply {
                if (!language.isNullOrBlank()) {
                    addFormDataPart("language", language.trim())
                }
            }
            .build()
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/audio/transcriptions")
            .applyBearer(apiKey)
            .post(body)
            .build()
        client.newCall(httpRequest).execute().use { response ->
            val raw = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw OpenAiClientException(
                    response.code,
                    "audio transcription failed: HTTP ${response.code} — " +
                        raw.take(ERROR_BODY_PREVIEW_CHARS)
                )
            }
            json.decodeFromString<TranscriptionResponse>(raw)
        }
    }

    /**
     * Streaming chat completion — SSE `data:` lines se poore chunk
     * (delta + finish_reason + usage) Flow me aate hain; `[DONE]` par
     * khatm. HTTP error par exception; kharab chunk chhoda jata hai
     * (purana vyavhaar — ek toota chunk stream nahi todta).
     *
     * Asal roop: `agent/turn_api_call.py` ka
     * `_interruptible_streaming_api_call` — Kotlin me Flow hi woh
     * rasta hai (cancellation = stream rokna).
     */
    fun chatCompletionChunkStream(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest
    ): Flow<ChatCompletionResponse> = flow {
        val streamRequest = request.copy(stream = true)
        val bodyJson = encodeRequest(streamRequest)
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .applyBearer(apiKey)
            .applyExtraHeaders(request.extraHeaders)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val response = okHttp.newCall(httpRequest).execute()
        if (!response.isSuccessful) {
            val body = response.body?.string() ?: ""
            val headers = fastLimitHeaders(response)
            response.close()
            throw OpenAiClientException(
                response.code,
                "chat completions (stream) failed: HTTP ${response.code} — " +
                    body.take(ERROR_BODY_PREVIEW_CHARS),
                headers
            )
        }
        response.use {
            val reader = it.body?.charStream()?.buffered()
                ?: return@flow
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val text = line!!.trim()
                if (!text.startsWith("data:")) continue
                val data = text.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val chunk = try {
                    json.decodeFromString<ChatCompletionResponse>(data)
                } catch (e: Exception) {
                    continue // Adhoora/kharab chunk chhodo, stream chalta rahe.
                }
                emit(chunk)
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Streaming chat completion — sirf content ke tukde (Flow<String>).
     * Pehle yahi ekmatra streaming rasta tha; ab yeh chunk stream ke
     * upar bana hai (vyavhaar waisa ka waisa — agent loop chunk stream
     * seedha istemal karta hai, kyunki use tool-call delta bhi chahiye).
     */
    fun chatCompletionStream(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest
    ): Flow<String> = flow {
        chatCompletionChunkStream(baseUrl, apiKey, request).collect { chunk ->
            val delta = chunk.choices.firstOrNull()?.delta?.content
            if (!delta.isNullOrEmpty()) emit(delta)
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Request JSON banao. Aam taur par serializer hi kaafi hai —
     * lekin jab kisi message par cache_control / content parts ho,
     * ya tools par marker ho, ya prompt_cache_key ho, toh JSON haath
     * se banta hai (serializer `content` ko sirf string samajhta hai
     * aur Transient parts ko chhupata hai). Haath se bana JSON
     * serializer ke output se byte-barabar hota hai (wahi fields,
     * wahi defaults — `stream:false`, tool `type:"function"`).
     */
    fun encodeRequest(request: ChatCompletionRequest): String {
        val needsManual = request.promptCacheKey != null ||
            request.messages.any { it.cacheControl != null || it.contentParts != null } ||
            request.tools?.any { it.cacheControl != null } == true
        if (!needsManual) return json.encodeToString(ChatCompletionRequest.serializer(), request)
        return json.encodeToString(JsonObject.serializer(), buildRequestJson(request))
    }

    private fun buildRequestJson(request: ChatCompletionRequest): JsonObject = buildJsonObject {
        put("model", request.model)
        putJsonArray("messages") { for (m in request.messages) add(messageToJson(m)) }
        put("stream", request.stream)
        request.temperature?.let { put("temperature", it) }
        request.maxTokens?.let { put("max_tokens", it) }
        request.reasoningEffort?.let { put("reasoning_effort", it) }
        request.serviceTier?.let { put("service_tier", it) }
        request.extraBody?.let { put("extra_body", it) }
        request.tools?.let { tools ->
            putJsonArray("tools") { for (t in tools) add(toolToJson(t)) }
        }
        request.promptCacheKey?.let { put("prompt_cache_key", it) }
    }

    private fun messageToJson(m: ChatMessageDto): JsonObject = buildJsonObject {
        put("role", m.role)
        val parts = m.contentParts
        when {
            parts != null -> putJsonArray("content") { for (p in parts) add(partToJson(p)) }
            m.content != null -> put("content", m.content)
        }
        m.toolCalls?.let { calls ->
            putJsonArray("tool_calls") { for (tc in calls) add(toolCallToJson(tc)) }
        }
        m.toolCallId?.let { put("tool_call_id", it) }
        m.name?.let { put("name", it) }
        m.refusal?.let { put("refusal", it) }
        m.cacheControl?.let { put("cache_control", cacheControlToJson(it)) }
    }

    private fun partToJson(p: MessageContentPartDto): JsonObject = buildJsonObject {
        put("type", p.type)
        p.text?.let { put("text", it) }
        p.cacheControl?.let { put("cache_control", cacheControlToJson(it)) }
    }

    private fun cacheControlToJson(c: CacheControlDto): JsonObject = buildJsonObject {
        put("type", c.type)
        c.ttl?.let { put("ttl", it) }
    }

    private fun toolToJson(t: ToolDefinitionDto): JsonObject = buildJsonObject {
        put("type", t.type)
        putJsonObject("function") {
            put("name", t.function.name)
            t.function.description?.let { put("description", it) }
            t.function.parameters?.let { put("parameters", it) }
        }
        t.cacheControl?.let { put("cache_control", cacheControlToJson(it)) }
    }

    private fun toolCallToJson(tc: ToolCallDto): JsonObject = buildJsonObject {
        put("id", tc.id)
        put("type", tc.type)
        tc.index?.let { put("index", it) }
        putJsonObject("function") {
            put("name", tc.function.name)
            put("arguments", tc.function.arguments)
        }
    }

    private fun Request.Builder.applyBearer(apiKey: String?): Request.Builder {
        if (!apiKey.isNullOrBlank()) {
            header("Authorization", "Bearer ${apiKey.trim()}")
        }
        return this
    }

    private fun Request.Builder.applyExtraHeaders(headers: Map<String, String>?): Request.Builder {
        headers?.forEach { (name, value) -> header(name, value) }
        return this
    }

    /** Error response se fast-limit headers nikaalo (lowercase keys) —
     * §1 fast mode ki unprovisioned pehchan ke liye (429 par capacity 0). */
    private fun fastLimitHeaders(response: okhttp3.Response): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in FAST_MODE_LIMIT_HEADERS) {
            response.header(name)?.let { out[name] = it }
        }
        return out
    }

    companion object {
        private const val FETCH_MODELS_TIMEOUT_SECONDS = 8L
        private const val TRANSCRIPTION_TIMEOUT_SECONDS = 300L
        private const val VIDEO_ANALYSIS_TIMEOUT_SECONDS = 300L
        private const val ERROR_BODY_PREVIEW_CHARS = 300
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val AUDIO_MEDIA_TYPE = "audio/*".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(120, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
