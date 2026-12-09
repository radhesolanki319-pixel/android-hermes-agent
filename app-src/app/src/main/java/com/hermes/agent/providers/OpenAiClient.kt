package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
    val refusal: String? = null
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
    val tools: List<ToolDefinitionDto>? = null
)

/** Model ko bheja jane wala ek tool — OpenAI function-calling roop. */
@Serializable
data class ToolDefinitionDto(
    val type: String = "function",
    val function: FunctionDefinitionDto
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

/** HTTP ya network ki gadbad — status code ke saath (retry neeti Kadam 3 me). */
class OpenAiClientException(
    val statusCode: Int,
    message: String
) : Exception(message)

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
        val bodyJson = json.encodeToString(ChatCompletionRequest.serializer(), request)
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .applyBearer(apiKey)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        okHttp.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw OpenAiClientException(
                    response.code,
                    "chat completions failed: HTTP ${response.code} — " +
                        body.take(ERROR_BODY_PREVIEW_CHARS)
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
        val bodyJson = json.encodeToString(ChatCompletionRequest.serializer(), streamRequest)
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .applyBearer(apiKey)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val response = okHttp.newCall(httpRequest).execute()
        if (!response.isSuccessful) {
            val body = response.body?.string() ?: ""
            response.close()
            throw OpenAiClientException(
                response.code,
                "chat completions (stream) failed: HTTP ${response.code} — " +
                    body.take(ERROR_BODY_PREVIEW_CHARS)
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

    private fun Request.Builder.applyBearer(apiKey: String?): Request.Builder {
        if (!apiKey.isNullOrBlank()) {
            header("Authorization", "Bearer ${apiKey.trim()}")
        }
        return this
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
