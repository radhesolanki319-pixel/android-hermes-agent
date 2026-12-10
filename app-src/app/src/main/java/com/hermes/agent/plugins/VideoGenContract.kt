package com.hermes.agent.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Video generation provider contract — PARITY_LIST §12 (4 providers,
 * `plugins/video_gen/`).
 *
 * Asal roop: `agent/video_gen_provider.py` (ABC `VideoGenProvider` +
 * `success_response` / `error_response` / `save_b64_video` /
 * `save_bytes_video` / `save_url_video` + `OpenAICompatibleVideoGenProvider`)
 * + `plugins/video_gen/<name>/` (fal / xai / deepinfra / openrouter).
 *
 * Android roop — teen badlav, saaf likhe (image-gen wale hi):
 * - **Python SDKs ki jagah seedha REST (OkHttp)** — `fal-client` /
 *   `requests` / `openai` SDK Android par nahi chalte; har provider
 *   wahi JSON bhejta/padh ta hai jo SDK bhejta tha. FAL queue API
 *   seedha `queue.fal.run` se (image-gen wala roop).
 * - **Secrets sirf Keystore se** — `ImageGenSecrets.getKey(slot)`
 *   (fal/xai/deepinfra/openrouter) + xAI OAuth token; Nous managed
 *   gateway nahi (subscription chahiye hoti hai). Koi key code me
 *   nahi, koi default model/key nahi (standing rule).
 * - **Config `video_gen.*`** — `ImageGenConfig` interface hi (section
 *   padhta hai); production me `video_gen` section (tool ke andar
 *   ProviderConfigStore se, HermesApp chhede bina).
 *
 * Test ke liye: is file me koi `android.*` import nahi hai — pure
 * JVM (kotlinc) se compile hoti hai. HTTP `VideoGenHttp` se jata hai
 * (fake lagakar oracle test chalta hai); secrets `ImageGenSecrets`
 * se; config `ImageGenConfig` se; files `VideoGenStore` se.
 */

/** Asal `COMMON_ASPECT_RATIOS` hu-ba-hu. */
val VIDEO_GEN_COMMON_ASPECT_RATIOS: Set<String> = setOf(
    "16:9", "9:16", "1:1", "4:3", "3:4", "3:2", "2:3", "21:9"
)

/** Asal `DEFAULT_ASPECT_RATIO` / `DEFAULT_RESOLUTION`. */
const val VIDEO_GEN_DEFAULT_ASPECT_RATIO: String = "16:9"
const val VIDEO_GEN_DEFAULT_RESOLUTION: String = "720p"

/** Asal `COMMON_RESOLUTIONS` hu-ba-hu. */
val VIDEO_GEN_COMMON_RESOLUTIONS: Set<String> = setOf(
    "480p", "540p", "720p", "768p", "1080p"
)

/** Video generate ki request — asal `generate()` ke kwargs hu-ba-hu. */
data class VideoGenRequest(
    val prompt: String,
    val model: String? = null,
    val imageUrl: String? = null,
    val referenceImageUrls: List<String>? = null,
    val duration: Int? = null,
    val aspectRatio: String = VIDEO_GEN_DEFAULT_ASPECT_RATIO,
    val resolution: String = VIDEO_GEN_DEFAULT_RESOLUTION,
    val negativePrompt: String? = null,
    val audio: Boolean? = null,
    val seed: Int? = null,
    val upscale: Boolean? = null
)

/**
 * Video generate ka natija — asal `success_response` / `error_response`
 * ka roop hu-ba-hu (`success`, `video`, `model`, `prompt`, `modality`,
 * `aspect_ratio`, `duration`, `provider`, + galti par `error` /
 * `error_type`; `extra` keys standard keys ko override nahi karte).
 */
data class VideoGenResult(
    val success: Boolean,
    val video: String?,
    val model: String,
    val prompt: String,
    val modality: String = "text",
    val aspectRatio: String = "",
    val duration: Int = 0,
    val provider: String,
    val error: String? = null,
    val errorType: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    fun toJson(): String {
        val payload = buildJsonObject {
            put("success", success)
            if (video != null) put("video", video) else put("video", kotlinx.serialization.json.JsonNull)
            put("model", model)
            put("prompt", prompt)
            // Asal `error_response` me `modality` / `duration` keys hoti
            // hi nahi — woh sirf success me hain (image-gen wala roop).
            if (success) {
                put("modality", modality)
                put("aspect_ratio", aspectRatio)
                put("duration", duration)
            } else {
                put("aspect_ratio", aspectRatio)
            }
            put("provider", provider)
            if (!success) {
                put("error", error ?: "")
                put("error_type", errorType ?: "provider_error")
            }
            for ((k, v) in extra) {
                if (k in STANDARD_VIDEO_GEN_KEYS) continue
                put(k, anyToVideoGenJson(v))
            }
        }
        return VideoGenJson.encodeToString(JsonObject.serializer(), payload)
    }

    companion object {
        val STANDARD_VIDEO_GEN_KEYS: Set<String> = setOf(
            "success", "video", "model", "prompt", "modality",
            "aspect_ratio", "duration", "provider", "error", "error_type"
        )

        fun success(
            video: String, model: String, prompt: String, modality: String = "text",
            aspectRatio: String = "", duration: Int = 0, provider: String,
            extra: Map<String, Any?> = emptyMap()
        ): VideoGenResult = VideoGenResult(
            success = true, video = video, model = model, prompt = prompt,
            modality = modality, aspectRatio = aspectRatio, duration = duration,
            provider = provider, extra = extra
        )

        fun error(
            error: String, errorType: String = "provider_error", provider: String = "",
            model: String = "", prompt: String = "", aspectRatio: String = ""
        ): VideoGenResult = VideoGenResult(
            success = false, video = null, model = model, prompt = prompt,
            modality = "text", aspectRatio = aspectRatio, duration = 0,
            provider = provider, error = error, errorType = errorType
        )
    }
}

val VideoGenJson: Json = Json { ignoreUnknownKeys = true }

/** `Any?` → JsonElement (image-gen wale `anyToJson` jaisa, yaha chhota roop). */
fun anyToVideoGenJson(value: Any?): kotlinx.serialization.json.JsonElement {
    return when (value) {
        null -> kotlinx.serialization.json.JsonNull
        is Boolean -> kotlinx.serialization.json.JsonPrimitive(value)
        is Number -> kotlinx.serialization.json.JsonPrimitive(value)
        is String -> kotlinx.serialization.json.JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject {
            for ((k, v) in value) put(k.toString(), anyToVideoGenJson(v))
        }
        is List<*> -> kotlinx.serialization.json.buildJsonArray {
            for (v in value) add(anyToVideoGenJson(v))
        }
        else -> kotlinx.serialization.json.JsonPrimitive(value.toString())
    }
}

/** HTTP ka darwaza (production: OkHttp; test: fake). */
interface VideoGenHttp {
    data class Resp(val status: Int, val body: String, val bytes: ByteArray? = null) {
        val isSuccess: Boolean get() = status in 200..299
        fun jsonObject(): JsonObject? = try {
            VideoGenJson.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            null
        }
    }

    fun postJson(
        url: String,
        headers: Map<String, String>,
        bodyJson: String,
        connectTimeoutMs: Long = 15_000L,
        readTimeoutMs: Long = 120_000L
    ): Resp

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 30_000L
    ): Resp

    /** Taiyaar video download — bytes `Resp.bytes` me. */
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 300_000L
    ): Resp
}

/** OkHttp wala `VideoGenHttp` — production. */
class OkHttpVideoGenHttp(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .callTimeout(360, TimeUnit.SECONDS)
        .build()
) : VideoGenHttp {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    override fun postJson(
        url: String, headers: Map<String, String>, bodyJson: String,
        connectTimeoutMs: Long, readTimeoutMs: Long
    ): VideoGenHttp.Resp {
        val request = Request.Builder()
            .url(url)
            .apply { for ((k, v) in headers) header(k, v) }
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            return VideoGenHttp.Resp(response.code, response.body?.string() ?: "")
        }
    }

    override fun get(
        url: String, headers: Map<String, String>, timeoutMs: Long
    ): VideoGenHttp.Resp {
        val request = Request.Builder()
            .url(url)
            .apply { for ((k, v) in headers) header(k, v) }
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            return VideoGenHttp.Resp(response.code, response.body?.string() ?: "")
        }
    }

    override fun getBytes(
        url: String, headers: Map<String, String>, timeoutMs: Long
    ): VideoGenHttp.Resp {
        val request = Request.Builder()
            .url(url)
            .apply { for ((k, v) in headers) header(k, v) }
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val bytes = response.body?.bytes()
            return VideoGenHttp.Resp(
                response.code,
                "",
                bytes
            )
        }
    }
}

/** Taiyaar video save karne ka darwaza (asal `save_url_video` / `save_bytes_video`). */
interface VideoGenStore {
    /** Video bytes save karo, path lautao. */
    fun saveVideo(bytes: ByteArray, extension: String, prefix: String): String
}

/** `agent-files/videos/` me save — production. */
class FileVideoGenStore(private val filesRoot: File) : VideoGenStore {
    override fun saveVideo(bytes: ByteArray, extension: String, prefix: String): String {
        val videosDir = File(filesRoot, "videos").apply { mkdirs() }
        val ext = extension.lowercase().takeIf { it in VIDEO_EXTENSIONS } ?: "mp4"
        val file = File(videosDir, "${prefix}_${System.currentTimeMillis()}.$ext")
        file.writeBytes(bytes)
        return file.absolutePath
    }

    companion object {
        val VIDEO_EXTENSIONS: Set<String> = setOf("mp4", "webm", "mov", "mkv")
    }
}

/** Video provider ka contract — asal `VideoGenProvider` ABC. */
interface VideoGenProvider {
    val providerId: String
    val label: String

    /** `is_available()` — key/credential maujood ho toh true. */
    fun isAvailable(): Boolean

    /** `list_models()` — picker rows (`id` + display/speed/strengths/price). */
    fun listModels(): List<Map<String, Any?>> = emptyList()

    /** `default_model()` — na ho toh null (koi default set nahi). */
    fun defaultModel(): String? = null

    /** `capabilities()` — modalities + limits (default: text-only, fail-closed). */
    fun capabilities(): Map<String, Any?> = mapOf(
        "modalities" to listOf("text"),
        "aspect_ratios" to VIDEO_GEN_COMMON_ASPECT_RATIOS.toList(),
        "resolutions" to VIDEO_GEN_COMMON_RESOLUTIONS.toList(),
        "max_duration" to 10, "min_duration" to 1,
        "supports_audio" to false, "supports_negative_prompt" to false,
        "supports_seed" to false, "supports_upscale" to false,
        "max_reference_images" to 0
    )

    /** `get_setup_schema()` — setup UI ke liye (naam/badge/tag/env_vars). */
    fun setupSchema(): Map<String, Any?> = mapOf(
        "name" to label, "badge" to "paid", "tag" to "", "env_vars" to emptyList<Any?>()
    )

    /** `generate()` — video banao; galti par `VideoGenResult.error`. */
    suspend fun generate(request: VideoGenRequest): VideoGenResult
}

/** Saare video-gen providers ek registry me — asal `register(ctx)` calls ka roop. */
class VideoGenRegistry(val providers: List<VideoGenProvider>) {
    fun find(name: String?): VideoGenProvider? {
        val wanted = name?.trim()?.lowercase() ?: return null
        return providers.firstOrNull { it.providerId.lowercase() == wanted }
    }

    fun available(): List<VideoGenProvider> = providers.filter { it.isAvailable() }
}

/** `video_gen.provider` config se provider chuno (na ho toh null). */
fun resolveVideoGenProviderName(config: ImageGenConfig): String? =
    config.string(null, "provider")?.trim()?.takeIf { it.isNotEmpty() }

/** `video_gen.model` config (na ho toh null — koi default set nahi). */
fun resolveVideoGenModel(config: ImageGenConfig): String? =
    config.string(null, "model")?.trim()?.takeIf { it.isNotEmpty() }

// ---------------------------------------------------------------------------
// OpenAI-compatible video engine (DeepInfra + generic rasta)
// ---------------------------------------------------------------------------

/**
 * Asal `OpenAICompatibleVideoGenProvider` (`agent/video_gen_provider.py`):
 * `POST {base}/videos` (model/prompt, `seconds` = duration string,
 * `size` = resolution, `extra_body` me negative_prompt/aspect_ratio/
 * image_url/seed) → har 5s `GET {base}/videos/{id}` poll (hard deadline
 * 900s; terminal: completed/succeeded/failed/error/cancelled/canceled)
 * → `data[].url` mile toh download karke save, warna
 * `GET {base}/videos/{id}/content` se bytes (save fail ho toh URL hi
 * natija — asal vyavhaar).
 *
 * DeepInfra isi engine par chalta hai (uska plugin sirf identity +
 * live catalog deta hai). `VideoGenerateTool` ka generic rasta abhi
 * apna alag engine rakhta hai (usme tool-specific Hinglish galtiyan
 * aur latency/note fields hain) — yeh engine provider wale roop ke
 * liye hai.
 */
object OpenAiCompatibleVideoGenEngine {
    /** Asal terminal statuses hu-ba-hu. */
    val TERMINAL_STATUSES: Set<String> = setOf(
        "completed", "succeeded", "failed", "error", "cancelled", "canceled"
    )

    /** Asal success statuses — DeepInfra "succeeded", OpenAI "completed". */
    val SUCCESS_STATUSES: Set<String> = setOf("completed", "succeeded")

    const val POLL_INTERVAL_MS: Long = 5_000L
    const val POLL_DEADLINE_SECONDS: Long = 900L
    const val MAX_DOWNLOAD_BYTES: Int = 200 * 1024 * 1024

    suspend fun generate(
        http: VideoGenHttp,
        store: VideoGenStore,
        providerId: String,
        baseUrl: String,
        apiKey: String,
        request: VideoGenRequest,
        model: String,
        noSleep: Boolean = false
    ): VideoGenResult {
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) {
            // Asal engine bhi yaha model/prompt khaali chhodta hai
            // (early return me `error_response` ko kuch nahi milta).
            return VideoGenResult.error(
                "prompt is required", "invalid_request", providerId,
                model = "", prompt = ""
            )
        }
        val headers = mapOf(
            "Authorization" to "Bearer ${apiKey.trim()}",
            "Content-Type" to "application/json"
        )
        val extraBody = buildJsonObject {
            if (request.negativePrompt != null) put("negative_prompt", request.negativePrompt)
            put("aspect_ratio", request.aspectRatio)
            if (request.imageUrl != null) put("image_url", request.imageUrl)
            if (request.seed != null) put("seed", request.seed)
        }
        val callBody = buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            if (request.duration != null) put("seconds", request.duration.toString())
            put("size", request.resolution)
            if (extraBody.isNotEmpty()) put("extra_body", extraBody)
        }
        val createResp = try {
            http.postJson(
                "$baseUrl/videos", headers,
                VideoGenJson.encodeToString(JsonObject.serializer(), callBody),
                readTimeoutMs = 60_000L
            )
        } catch (e: Exception) {
            return VideoGenResult.error(
                "$providerId video generation failed: ${e.message ?: e::class.simpleName}",
                "api_error", providerId, model = model, prompt = prompt,
                aspectRatio = request.aspectRatio
            )
        }
        if (!createResp.isSuccess) {
            return VideoGenResult.error(
                "$providerId video generation failed (HTTP ${createResp.status}): " +
                    createResp.body.take(300),
                "api_error", providerId, model = model, prompt = prompt,
                aspectRatio = request.aspectRatio
            )
        }
        var job = createResp.jsonObject()
            ?: return VideoGenResult.error(
                "$providerId video generation failed: provider ke jawab me job nahi mila",
                "api_error", providerId, model = model, prompt = prompt,
                aspectRatio = request.aspectRatio
            )
        var jobId = job["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        var status = job["status"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: ""
        // Kuch gateways seedha taiyaar video de dete hain (koi job id nahi).
        if (jobId.isNullOrBlank() && outputUrl(job) == null) {
            return VideoGenResult.error(
                "$providerId video generation failed: provider ke jawab me na job id mili na video URL",
                "api_error", providerId, model = model, prompt = prompt,
                aspectRatio = request.aspectRatio
            )
        }
        if (!jobId.isNullOrBlank() && status !in TERMINAL_STATUSES) {
            val deadlineMs = System.currentTimeMillis() + POLL_DEADLINE_SECONDS * 1000L
            while (status !in TERMINAL_STATUSES) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    return VideoGenResult.error(
                        "video job $jobId did not reach a terminal status within " +
                            "${POLL_DEADLINE_SECONDS}s (last status=$status)",
                        "timeout", providerId, model = model, prompt = prompt,
                        aspectRatio = request.aspectRatio
                    )
                }
                if (!noSleep) kotlinx.coroutines.delay(POLL_INTERVAL_MS)
                val pollResp = try {
                    http.get("$baseUrl/videos/$jobId", headers, timeoutMs = 30_000L)
                } catch (e: Exception) {
                    return VideoGenResult.error(
                        "$providerId video generation failed (poll): ${e.message ?: e::class.simpleName}",
                        "api_error", providerId, model = model, prompt = prompt,
                        aspectRatio = request.aspectRatio
                    )
                }
                if (!pollResp.isSuccess) {
                    return VideoGenResult.error(
                        "$providerId video generation failed (poll HTTP ${pollResp.status}): " +
                            pollResp.body.take(300),
                        "api_error", providerId, model = model, prompt = prompt,
                        aspectRatio = request.aspectRatio
                    )
                }
                val polled = pollResp.jsonObject()
                if (polled != null) {
                    job = polled
                    status = job["status"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: status
                }
            }
        } else if (!jobId.isNullOrBlank() && status in TERMINAL_STATUSES) {
            // Pehle hi terminal — poll nahi chahiye.
        } else {
            status = "completed"
        }
        if (status !in SUCCESS_STATUSES) {
            val jobError = jobErrorMessage(job)
            return VideoGenResult.error(
                jobError ?: "video job ended with status=$status",
                "job_failed", providerId, model = model, prompt = prompt,
                aspectRatio = request.aspectRatio
            )
        }
        val remoteUrl = outputUrl(job)
        var savedPath: String? = null
        var saveError: String? = null
        if (remoteUrl != null) {
            try {
                savedPath = saveDownloadedVideo(http, store, providerId, remoteUrl)
            } catch (e: Exception) {
                saveError = e.message ?: e::class.simpleName
            }
        }
        if (savedPath == null && remoteUrl == null && !jobId.isNullOrBlank()) {
            try {
                val contentResp = http.getBytes(
                    "$baseUrl/videos/$jobId/content", headers, timeoutMs = 300_000L
                )
                if (!contentResp.isSuccess || contentResp.bytes == null) {
                    throw IllegalStateException(
                        "video content nahi mili: HTTP ${contentResp.status}"
                    )
                }
                if (contentResp.bytes.size > MAX_DOWNLOAD_BYTES) {
                    throw IllegalStateException(
                        "video bahut badi hai (${contentResp.bytes.size} bytes)"
                    )
                }
                savedPath = store.saveVideo(contentResp.bytes, "mp4", providerId)
            } catch (e: Exception) {
                saveError = e.message ?: e::class.simpleName
            }
        }
        if (savedPath == null && remoteUrl == null) {
            return VideoGenResult.error(
                "$providerId video job succeeded but no output could be retrieved: " +
                    (saveError ?: "koi URL/content nahi mila"),
                "empty_response", providerId, model = model, prompt = prompt,
                aspectRatio = request.aspectRatio
            )
        }
        val resultModel = model
        val resultDuration = request.duration ?: 0
        return VideoGenResult.success(
            video = savedPath ?: remoteUrl ?: "",
            model = resultModel, prompt = prompt,
            modality = if (request.imageUrl != null) "image" else "text",
            aspectRatio = request.aspectRatio, duration = resultDuration,
            provider = providerId,
            // Asal engine `success_response` me koi `extra` nahi bhejta —
            // model/duration bhi request wale hi hote hain (job ke echo
            // nahi); `job_id`/`video_url` yaha nahi aate.
            extra = emptyMap()
        )
    }

    /** Job ke jawab se taiyaar video ka URL — `data[].url`, seedha `url`, ya `video.url`. */
    fun outputUrl(job: JsonObject): String? {
        val data = job["data"] as? kotlinx.serialization.json.JsonArray
        if (data != null) {
            for (item in data) {
                val obj = item as? JsonObject ?: continue
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                if (url != null) return url
            }
        }
        val direct = job["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (direct != null) return direct
        val videoObj = job["video"] as? JsonObject
        if (videoObj != null) {
            val nested = videoObj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            if (nested != null) return nested
        }
        return null
    }

    /** Job ke jawab se download karke save karo (URL mile toh). */
    fun saveDownloadedVideo(
        http: VideoGenHttp, store: VideoGenStore, prefix: String, url: String
    ): String {
        val resp = http.getBytes(url, emptyMap(), timeoutMs = 300_000L)
        if (!resp.isSuccess || resp.bytes == null) {
            throw IllegalStateException("video URL download nahi hui: HTTP ${resp.status}")
        }
        if (resp.bytes.isEmpty()) throw IllegalStateException("video URL khaali aayi")
        if (resp.bytes.size > MAX_DOWNLOAD_BYTES) {
            throw IllegalStateException("video bahut badi hai (${resp.bytes.size} bytes)")
        }
        val ext = url.substringBefore('?').substringBefore('#')
            .substringAfterLast('.', "").lowercase()
            .takeIf { it in FileVideoGenStore.VIDEO_EXTENSIONS } ?: "mp4"
        return store.saveVideo(resp.bytes, ext, prefix)
    }

    private fun jobErrorMessage(job: JsonObject): String? {
        val errorElement = job["error"] ?: return null
        val asObject = errorElement as? JsonObject
        if (asObject != null) {
            val message = asObject["message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            if (message != null) return message
        }
        return (errorElement as? kotlinx.serialization.json.JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
    }
}
