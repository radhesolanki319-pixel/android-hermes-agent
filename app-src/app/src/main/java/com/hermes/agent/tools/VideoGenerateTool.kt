package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `video_generate` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/video_generation_tool.py` — `video_generate`
 * (plugin-registered `VideoGenProvider` ko dispatch karta hai;
 * aam OpenAI-compatible rasta `agent/video_gen_provider.py` ka
 * `OpenAICompatibleVideoGenProvider` hai — DeepInfra / OpenAI-Sora /
 * OpenRouter wahi `POST /videos` async-job roop istemal karte hain).
 *
 * Android roop (Tier 1 — video_gen plugin providers §12 BAAD ME):
 * - **Text-to-video** (aur `image_url` ho toh image-to-video) —
 *   chune hue provider ke OpenAI-compatible video route se:
 *   `POST {baseUrl}/videos` se job banta hai, phir
 *   `GET {baseUrl}/videos/{id}` ko har 5s poll karke terminal
 *   status ka intezaar hota hai (asal deadline 900s hu-ba-hu).
 * - Provider ke paas video route hi na ho (404) toh saaf galti —
 *   fal/xAI/DeepInfra/OpenRouter ke plugin providers §12 me 🔨 hain;
 *   yaha sirf aam compatible rasta hai.
 * - Koi provider/model default code me set NAHI hai (standing rule):
 *   `model` arg ho toh wahi, warna Settings me chuna model, woh bhi
 *   na ho toh body me model bhejta hi nahi — server model maange
 *   toh saaf galti batayi jati hai (model arg se video model do).
 *   (Asal me bhi model user-config hota hai, agent ki pasand nahi.)
 * - Taiyaar video `agent-files/videos/video_<time>.<ext>` me save
 *   hoti hai (sandbox ke andar — model `video_analyze`/`read_file`
 *   se use dekh sakta hai): job ke jawab me URL mile toh download
 *   karke save (download fail ho toh URL hi natija hai — asal
 *   vyavhaar), URL na mile toh `GET /videos/{id}/content` se bytes.
 * - Key sirf Settings/Keystore se; key na ho toh tool model ko
 *   dikhega hi nahi (`isAvailable`).
 *
 * Asal natija roop waisa ka waisa: `{"success", "video", "model",
 * "prompt", "modality", "aspect_ratio", "duration", "provider"}` —
 * yaha Kotlin ke `ToolJson` wale `success` nishan ke saath.
 */
class VideoGenerateTool(
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore,
    private val fileToolsRoot: File
) : ToolHandler {

    override val name: String = "video_generate"

    override val toolsets: Set<String> = setOf(Toolsets.VIDEO_GEN)

    override val description: String =
        "Generate a video from a text prompt using the configured provider's " +
            "OpenAI-compatible video route (POST /videos — async job, polled to " +
            "completion). Optionally pass image_url (public HTTPS URL or data URI) " +
            "for image-to-video. The finished video is saved locally and its path " +
            "is returned. Providers without a /videos route return a clear error."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "prompt": {"type": "string", "description": "Text instruction describing the desired video, motion, subject, style, camera movement, etc."},
            "model": {"type": "string", "description": "Optional video model id (default: the model chosen in Settings; no model is set in code)."},
            "duration": {"type": "integer", "description": "Desired video duration in seconds. Providers clamp to their supported range. Omit for the provider default."},
            "aspect_ratio": {"type": "string", "enum": ["16:9", "9:16", "1:1", "4:3", "3:4", "3:2", "2:3", "21:9"], "description": "Output aspect ratio.", "default": "16:9"},
            "resolution": {"type": "string", "enum": ["480p", "540p", "720p", "768p", "1080p"], "description": "Output resolution.", "default": "720p"},
            "image_url": {"type": "string", "description": "Optional source image (public HTTPS URL or data URI) — its presence switches to image-to-video."},
            "negative_prompt": {"type": "string", "description": "Optional description of what to avoid in the video (only honored by providers that support it)."},
            "seed": {"type": "integer", "description": "Optional seed for reproducibility (only honored by providers that support it)."}
          },
          "required": ["prompt"]
        }
    """.trimIndent()

    /**
     * Asal `check_fn` wala niyam: provider + key chune hon tabhi tool
     * dikhe — bina key ke model ise bula hi nahi sakta.
     */
    override fun isAvailable(): Boolean {
        val profile = selectedProfile() ?: return false
        return !providerKeyStore.getApiKey(profile.id).isNullOrBlank()
    }

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val prompt = with(ToolJson) { args.string("prompt") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error("prompt is required")
        val imageUrl = with(ToolJson) { args.string("image_url") }
            ?.trim()?.takeIf { it.isNotBlank() }
        if (imageUrl != null &&
            !imageUrl.startsWith("http://") && !imageUrl.startsWith("https://") &&
            !imageUrl.startsWith("data:")
        ) {
            return@withContext ToolJson.error(
                "image_url must be a public HTTPS URL or data URI"
            )
        }
        val duration = with(ToolJson) { args.int("duration") }?.takeIf { it > 0 }
        val aspectRatioRaw = with(ToolJson) { args.string("aspect_ratio") }
            ?.trim()?.takeIf { it.isNotBlank() }
        val aspectRatio = if (aspectRatioRaw != null && aspectRatioRaw in COMMON_ASPECT_RATIOS) {
            aspectRatioRaw
        } else {
            DEFAULT_ASPECT_RATIO
        }
        val aspectNote = if (aspectRatioRaw != null && aspectRatioRaw !in COMMON_ASPECT_RATIOS) {
            "aspect_ratio '$aspectRatioRaw' nahi pehchana — $DEFAULT_ASPECT_RATIO istemal hua"
        } else {
            null
        }
        val resolutionRaw = with(ToolJson) { args.string("resolution") }
            ?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        val resolution = if (resolutionRaw != null && resolutionRaw in COMMON_RESOLUTIONS) {
            resolutionRaw
        } else {
            DEFAULT_RESOLUTION
        }
        val negativePrompt = with(ToolJson) { args.string("negative_prompt") }
            ?.trim()?.takeIf { it.isNotBlank() }
        val seed = with(ToolJson) { args.int("seed") }

        val profile = selectedProfile()
            ?: return@withContext ToolJson.error(
                "Settings me provider chuno — video generation ke liye provider chahiye"
            )
        val apiKey = providerKeyStore.getApiKey(profile.id)
            ?: return@withContext ToolJson.error(
                "Provider key Settings me nahi lagi — Settings me key lagao, phir dobara bulao"
            )
        val baseUrl = providerConfigStore.resolveBaseUrl(profile).trimEnd('/')
        val model = with(ToolJson) { args.string("model") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: providerConfigStore.getSelectedModel()?.trim()?.takeIf { it.isNotBlank() }

        // OpenAI-compatible POST /videos — asal call_kwargs hu-ba-hu:
        // model/prompt named, seconds = duration (string), size =
        // resolution; baaki (aspect_ratio, negative_prompt, image_url,
        // seed) asal me extra_body se body me ghuste hain.
        val requestBody = buildJsonObject {
            put("prompt", prompt)
            if (model != null) put("model", model)
            if (duration != null) put("seconds", duration.toString())
            put("size", resolution)
            put("aspect_ratio", aspectRatio)
            if (negativePrompt != null) put("negative_prompt", negativePrompt)
            if (imageUrl != null) put("image_url", imageUrl)
            if (seed != null) put("seed", seed)
        }
        val startedAt = System.currentTimeMillis()
        val createBody = try {
            val httpRequest = Request.Builder()
                .url("$baseUrl/videos")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .post(
                    json.encodeToString(JsonObject.serializer(), requestBody)
                        .toRequestBody(JSON_MEDIA_TYPE)
                )
                .build()
            apiClient.newCall(httpRequest).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return@withContext videoError(response.code, body, startedAt)
                }
                body
            }
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "Video generation fail: ${e.message ?: e::class.simpleName}"
            )
        }

        var job = parseJob(createBody)
            ?: return@withContext ToolJson.error(
                "Video generation fail: provider ke jawab me job nahi mila"
            )
        var jobId = job.stringField("id")
        var status: String = job.stringField("status")?.lowercase() ?: ""

        // Kuch gateways jawab me seedha taiyaar video de dete hain
        // (koi job id nahi) — URL mile toh wahi antim job hai.
        if (jobId.isNullOrBlank()) {
            if (outputUrl(job) != null) {
                status = "completed"
            } else {
                return@withContext ToolJson.error(
                    "Video generation fail: provider ke jawab me na job id mili na video URL"
                )
            }
        }

        // Poll — asal `_create_and_poll`: har 5s, hard deadline 900s,
        // terminal status par rukna (koi bhi terminal — pass/fail
        // ka faisla neeche hota hai).
        val deadlineMs = startedAt + POLL_DEADLINE_SECONDS * 1000L
        while (!jobId.isNullOrBlank() && status !in TERMINAL_STATUSES) {
            if (System.currentTimeMillis() >= deadlineMs) {
                return@withContext ToolJson.error(
                    "Video generation fail: video job $jobId did not reach a terminal " +
                        "status within ${POLL_DEADLINE_SECONDS}s (last status=$status)"
                )
            }
            delay(POLL_INTERVAL_SECONDS * 1000L)
            val pollBody = try {
                val httpRequest = Request.Builder()
                    .url("$baseUrl/videos/$jobId")
                    .header("Authorization", "Bearer ${apiKey.trim()}")
                    .get()
                    .build()
                apiClient.newCall(httpRequest).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        return@withContext videoError(response.code, body, startedAt)
                    }
                    body
                }
            } catch (e: Exception) {
                return@withContext ToolJson.error(
                    "Video generation fail (poll): ${e.message ?: e::class.simpleName}"
                )
            }
            val polled = parseJob(pollBody)
            if (polled != null) {
                job = polled
                status = job.stringField("status")?.lowercase() ?: status
            }
        }

        // DeepInfra "succeeded", OpenAI/Sora "completed" — dono chalega.
        if (status !in SUCCESS_STATUSES) {
            val jobError = jobErrorMessage(job)
            return@withContext ToolJson.error(
                "Video generation fail: " +
                    (jobError ?: "video job ended with status=$status")
            )
        }

        // Taiyaar video bachao — asal vyavhaar: URL mile toh download
        // karke save (fail ho toh URL hi natija), warna content
        // endpoint se bytes.
        val remoteUrl = outputUrl(job)
        var savedPath: String? = null
        var saveError: String? = null
        if (remoteUrl != null) {
            try {
                savedPath = saveVideoBytes(downloadVideo(remoteUrl), extensionFor(remoteUrl))
            } catch (e: Exception) {
                saveError = e.message ?: e::class.simpleName
            }
        }
        if (savedPath == null && remoteUrl == null && !jobId.isNullOrBlank()) {
            try {
                savedPath = saveVideoBytes(
                    downloadContent(baseUrl, jobId, apiKey), extensionFor(null)
                )
            } catch (e: Exception) {
                saveError = e.message ?: e::class.simpleName
            }
        }
        if (savedPath == null && remoteUrl == null) {
            return@withContext ToolJson.error(
                "Video generation fail: video job succeeded but no output could be " +
                    "retrieved: ${saveError ?: "koi URL/content nahi mila"}"
            )
        }

        val latencyMs = System.currentTimeMillis() - startedAt
        val resultModel = job.stringField("model") ?: model
        val resultDuration = job.intField("seconds") ?: job.intField("duration") ?: duration ?: 0
        ToolJson.ok {
            put("video", savedPath ?: remoteUrl ?: "")
            if (remoteUrl != null) put("video_url", remoteUrl)
            if (resultModel != null) put("model", resultModel)
            put("prompt", prompt)
            put("modality", if (imageUrl != null) "image" else "text")
            put("aspect_ratio", aspectRatio)
            put("resolution", resolution)
            put("duration", resultDuration)
            put("provider", profile.id)
            if (!jobId.isNullOrBlank()) put("job_id", jobId)
            put("latency_ms", latencyMs)
            if (savedPath != null && remoteUrl != null) {
                put("note", "video download karke save hui; video_url asal provider URL hai")
            }
            if (savedPath == null && remoteUrl != null) {
                put(
                    "note",
                    "video save nahi ho payi (${saveError ?: "anjaan wajah"}) — " +
                        "video_url se lo (yeh URL zyada der nahi rehti)"
                )
            }
            aspectNote?.let { put("aspect_note", it) }
        }
    }

    private fun selectedProfile() =
        ProviderRegistry.find(providerConfigStore.getSelectedProviderId())

    private fun videoError(statusCode: Int, body: String, startedAt: Long): String {
        val latencyMs = System.currentTimeMillis() - startedAt
        val preview = body.take(ERROR_BODY_PREVIEW_CHARS)
        val hint = when {
            statusCode == 404 ->
                " — provider ke paas video route (/videos) nahi mila; yeh provider " +
                    "video generation support nahi karta (video providers §12 baad me)"
            statusCode == 400 && preview.contains("model", ignoreCase = true) ->
                " — server ko video model chahiye; `model` arg se video model id do " +
                    "(koi default set nahi hai)"
            else -> ""
        }
        return ToolJson.error(
            "Video generation fail (HTTP $statusCode, ${latencyMs}ms): $preview$hint"
        )
    }

    private fun parseJob(body: String): JsonObject? = try {
        json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }

    private fun JsonObject.intField(key: String): Int? {
        val primitive = this[key] as? kotlinx.serialization.json.JsonPrimitive ?: return null
        return primitive.contentOrNull?.toIntOrNull()
    }

    /** Job ke jawab se taiyaar video ka URL — `data[].url` (DeepInfra
     * roop), seedha `url`, ya `video.url` (kuch gateways). */
    private fun outputUrl(job: JsonObject): String? {
        val data = job["data"] as? JsonArray
        if (data != null) {
            for (item in data) {
                val obj = item as? JsonObject ?: continue
                val url = obj.stringField("url")
                if (url != null) return url
            }
        }
        val direct = job.stringField("url")
        if (direct != null) return direct
        val videoObj = job["video"] as? JsonObject
        if (videoObj != null) {
            val nested = videoObj.stringField("url")
            if (nested != null) return nested
        }
        return null
    }

    /** Job ki galti ka sandesh — `error` object (`message` ke saath)
     * ya seedhi string, asal jaisa. */
    private fun jobErrorMessage(job: JsonObject): String? {
        val errorElement = job["error"] ?: return null
        val asObject = errorElement as? JsonObject
        if (asObject != null) {
            val message = asObject.stringField("message")
            if (message != null) return message
        }
        val asPrimitive = errorElement as? kotlinx.serialization.json.JsonPrimitive
        return asPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun downloadVideo(url: String): ByteArray {
        val request = Request.Builder().url(url).get().build()
        downloadClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalArgumentException("video URL download nahi hui: HTTP ${response.code}")
            }
            val bytes = response.body?.bytes()
                ?: throw IllegalArgumentException("video URL khaali aayi")
            if (bytes.size > MAX_DOWNLOAD_BYTES) {
                throw IllegalArgumentException("video bahut badi hai (${bytes.size} bytes)")
            }
            return bytes
        }
    }

    /** OpenAI/Sora roop: taiyaar video sirf content endpoint se milti hai. */
    private fun downloadContent(baseUrl: String, jobId: String, apiKey: String): ByteArray {
        val request = Request.Builder()
            .url("$baseUrl/videos/$jobId/content")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .get()
            .build()
        downloadClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalArgumentException("video content nahi mili: HTTP ${response.code}")
            }
            val bytes = response.body?.bytes()
                ?: throw IllegalArgumentException("video content khaali aaya")
            if (bytes.size > MAX_DOWNLOAD_BYTES) {
                throw IllegalArgumentException("video bahut badi hai (${bytes.size} bytes)")
            }
            return bytes
        }
    }

    private fun saveVideoBytes(bytes: ByteArray, extension: String): String {
        val videosDir = File(fileToolsRoot, "videos").apply { mkdirs() }
        val file = File(videosDir, "video_${System.currentTimeMillis()}.$extension")
        file.writeBytes(bytes)
        return file.absolutePath
    }

    /** URL ke suffix se extension — asal supported roop (mp4/webm/mov/mkv), warna mp4. */
    private fun extensionFor(url: String?): String {
        if (url == null) return "mp4"
        val clean = url.substringBefore('?').substringBefore('#')
        val suffix = clean.substringAfterLast('.', "").lowercase()
        return if (suffix in VIDEO_EXTENSIONS) suffix else "mp4"
    }

    companion object {
        private const val ERROR_BODY_PREVIEW_CHARS = 300

        /** Asal `COMMON_ASPECT_RATIOS` hu-ba-hu. */
        val COMMON_ASPECT_RATIOS: Set<String> = setOf(
            "16:9", "9:16", "1:1", "4:3", "3:4", "3:2", "2:3", "21:9"
        )

        /** Asal `COMMON_RESOLUTIONS` hu-ba-hu. */
        val COMMON_RESOLUTIONS: Set<String> = setOf(
            "480p", "540p", "720p", "768p", "1080p"
        )

        /** Asal `DEFAULT_ASPECT_RATIO` / `DEFAULT_RESOLUTION` (generation
         * parameters ke asal defaults — model defaults nahi). */
        const val DEFAULT_ASPECT_RATIO = "16:9"
        const val DEFAULT_RESOLUTION = "720p"

        /** Asal terminal statuses hu-ba-hu. */
        val TERMINAL_STATUSES: Set<String> = setOf(
            "completed", "succeeded", "failed", "error", "cancelled", "canceled"
        )

        /** Asal success statuses — DeepInfra "succeeded", OpenAI "completed". */
        val SUCCESS_STATUSES: Set<String> = setOf("completed", "succeeded")

        /** Asal `_poll_interval_s` / `_poll_deadline_s` hu-ba-hu. */
        const val POLL_INTERVAL_SECONDS = 5L
        const val POLL_DEADLINE_SECONDS = 900L

        /** Download ki zyada se zyada size (200 MB — video ke liye;
         * image wali 20 MB cap video par bahut chhoti padegi). */
        const val MAX_DOWNLOAD_BYTES = 200 * 1024 * 1024

        val VIDEO_EXTENSIONS: Set<String> = setOf("mp4", "webm", "mov", "mkv")

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val json = Json { ignoreUnknownKeys = true }

        /** Create/poll ke liye client — har call chhoti hai (job id/status). */
        val apiClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(75, TimeUnit.SECONDS)
                .build()
        }

        /** Taiyaar video download ke liye client (badi file ho sakti hai). */
        val downloadClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(300, TimeUnit.SECONDS)
                .callTimeout(360, TimeUnit.SECONDS)
                .build()
        }
    }
}
