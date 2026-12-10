package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * `xai_video_edit` + `xai_video_extend` tools — PARITY_LIST §6a.
 *
 * Asal roop: `tools/xai_video_tools.py` + `plugins/video_gen/xai/` —
 * xAI Imagine ke video edit/extend auzaar. Yeh `video_generate` se
 * alag hain kyunki video editing provider-specific hai (asal
 * tippani hu-ba-hu). Wire roop asal jaisa:
 * `POST {base}/videos/edits` ya `/videos/extensions`
 * (`{model, prompt, video: {url}}`; extend me `duration` bhi,
 * 1..10s clamp, default 6s) → jawab me `request_id` →
 * `GET {base}/videos/{request_id}` har 5s poll (asal deadline 240s;
 * terminal: done/failed/error/expired/cancelled) → `done` par
 * `video.file_output.public_url` warna `video.url`.
 *
 * Android roop ki khaas baatein:
 * - Asal gate: `video_gen.provider == "xai"` config + xAI
 *   credentials. Android me usi ka roop: Settings me chuna provider
 *   xAI wala ho (uska base URL host `api.x.ai` ho — custom profile
 *   par xAI endpoint lagane se bhi chalega) aur key lagi ho, tabhi
 *   tool dikhega (`isAvailable`). Chuna provider xAI na ho toh
 *   execute par asal wali `provider_not_configured` galti.
 * - Model: asal plugin apna default (`grok-imagine-video`) leta
 *   tha; yaha code me koi model default NAHI hai (standing rule) —
 *   `model` arg ho toh wahi, warna Settings me chuna model, woh
 *   bhi na ho toh saaf galti.
 * - Natija URL hi rehta hai (asal bhi URL lautata hai — xAI ki
 *   storage/CDN wali vyavastha); video phone par download NAHI
 *   hoti. `video_url` sirf public http(s) MP4 URL chalega (asal
 *   tool layer wali jaanch) — local file ka data-URI roop yaha nahi.
 * - Key sirf Settings/Keystore se.
 *
 * Asal natija roop: success par `{"success", "video", "model",
 * "prompt", "modality", "aspect_ratio", "duration", "provider"}`;
 * galti par `{"success": false, "video": null, "error",
 * "error_type", "model", "prompt", "aspect_ratio", "provider"}`.
 */
class XaiVideoEditTool(
    providerKeyStore: ProviderKeyStore,
    providerConfigStore: ProviderConfigStore
) : ToolHandler {

    private val runner = XaiVideoRunner(providerKeyStore, providerConfigStore)

    override val name: String = "xai_video_edit"

    override val toolsets: Set<String> = setOf(Toolsets.VIDEO_GEN)

    override val description: String =
        "Edit an existing video with xAI Imagine. This is separate from " +
            "`video_generate` because video editing is provider-specific. " +
            "`video_url` must be the public HTTPS MP4 URL from a prior Imagine " +
            "result (`video` or `public_url` on files-cdn)."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "prompt": {"type": "string", "description": "Instruction for how xAI should modify the source video."},
            "video_url": {"type": "string", "description": "Public HTTPS MP4 URL of the source video — the `video` or `public_url` from a prior xAI Imagine result."},
            "model": {"type": "string", "description": "Optional xAI video model id (default: the model chosen in Settings; no model is set in code)."}
          },
          "required": ["prompt", "video_url"]
        }
    """.trimIndent()

    override fun isAvailable(): Boolean = runner.isAvailable()

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        runner.run(operation = "edit", endpoint = "edits", args = ToolJson.parseArgs(argsJson))
    }
}

/** `xai_video_extend` — upar wali file ki tippani dekho. */
class XaiVideoExtendTool(
    providerKeyStore: ProviderKeyStore,
    providerConfigStore: ProviderConfigStore
) : ToolHandler {

    private val runner = XaiVideoRunner(providerKeyStore, providerConfigStore)

    override val name: String = "xai_video_extend"

    override val toolsets: Set<String> = setOf(Toolsets.VIDEO_GEN)

    override val description: String =
        "Extend an existing video with xAI Imagine. This is separate from " +
            "`video_generate` because video extension is provider-specific. " +
            "`video_url` must be the public HTTPS MP4 URL from a prior Imagine " +
            "result (`video` or `public_url` on files-cdn)."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "prompt": {"type": "string", "description": "Instruction for how xAI should continue the source video."},
            "video_url": {"type": "string", "description": "Public HTTPS MP4 URL of the source video — the `video` or `public_url` from a prior xAI Imagine result."},
            "duration": {"type": "integer", "description": "Desired extension duration in seconds. xAI clamps this to its supported range."},
            "model": {"type": "string", "description": "Optional xAI video model id (default: the model chosen in Settings; no model is set in code)."}
          },
          "required": ["prompt", "video_url"]
        }
    """.trimIndent()

    override fun isAvailable(): Boolean = runner.isAvailable()

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        runner.run(operation = "extend", endpoint = "extensions", args = ToolJson.parseArgs(argsJson))
    }
}

/**
 * Dono xAI auzaaro ka saajha chalaak — asal `_submit_xai_video_payload`
 * + `_run_xai_video` ka Android roop (submit → poll → natija).
 */
private class XaiVideoRunner(
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore
) {

    fun isAvailable(): Boolean {
        if (!isXaiSelected()) return false
        val profile = selectedProfile() ?: return false
        return !providerKeyStore.getApiKey(profile.id).isNullOrBlank()
    }

    suspend fun run(operation: String, endpoint: String, args: JsonObject): String {
        val prompt = with(ToolJson) { args.string("prompt") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return ToolJson.error("prompt is required for xAI video $operation")
        val videoUrl = with(ToolJson) { args.string("video_url") }
            ?.trim()?.takeIf { it.isNotBlank() }
        if (videoUrl == null ||
            !(videoUrl.lowercase().startsWith("http://") ||
                videoUrl.lowercase().startsWith("https://"))
        ) {
            return ToolJson.error(
                "video_url must be a public HTTPS MP4 URL (the `video`/`public_url` " +
                    "from a prior Imagine result)"
            )
        }
        if (!isXaiSelected()) {
            return xaiError(
                error = "xAI video $operation tools require the selected provider to " +
                    "be xAI — Settings me xAI provider (api.x.ai wala endpoint) chuno",
                errorType = "provider_not_configured",
                prompt = prompt
            )
        }
        val profile = selectedProfile()
            ?: return xaiError(
                error = "Settings me provider chuno — xAI video $operation ke liye provider chahiye",
                errorType = "provider_not_configured",
                prompt = prompt
            )
        val apiKey = providerKeyStore.getApiKey(profile.id)
            ?: return xaiError(
                error = "xAI key Settings me nahi lagi — Settings me key lagao, phir dobara bulao",
                errorType = "auth_required",
                prompt = prompt
            )
        val baseUrl = providerConfigStore.resolveBaseUrl(profile).trimEnd('/')
        val model = with(ToolJson) { args.string("model") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: providerConfigStore.getSelectedModel()?.trim()?.takeIf { it.isNotBlank() }
            ?: return xaiError(
                error = "Settings me model chuno — xAI video $operation ke liye model chahiye",
                errorType = "no_model",
                prompt = prompt
            )
        // Extend ki duration asal clamp: 1..10s, default 6s. Edit me
        // duration body me jata hi nahi (natije ke fallback ke liye
        // asal DEFAULT_DURATION 8 rakha hai).
        val duration = if (endpoint == "extensions") {
            (with(ToolJson) { args.int("duration") } ?: DEFAULT_EXTEND_DURATION)
                .coerceIn(1, MAX_EXTEND_DURATION)
        } else {
            DEFAULT_DURATION
        }

        val payload = buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            put("video", buildJsonObject { put("url", videoUrl) })
            if (endpoint == "extensions") put("duration", duration)
        }
        val startedAt = System.currentTimeMillis()

        // Submit — asal POST /videos/{endpoint} (idempotency key ke saath).
        val submitBody = try {
            val httpRequest = Request.Builder()
                .url("$baseUrl/videos/$endpoint")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .header("x-idempotency-key", UUID.randomUUID().toString())
                .post(
                    json.encodeToString(JsonObject.serializer(), payload)
                        .toRequestBody(JSON_MEDIA_TYPE)
                )
                .build()
            httpClient.newCall(httpRequest).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return xaiError(
                        error = "xAI submit failed (${response.code}): " +
                            body.take(ERROR_BODY_PREVIEW_CHARS),
                        errorType = "api_error",
                        prompt = prompt,
                        model = model
                    )
                }
                body
            }
        } catch (e: Exception) {
            return xaiError(
                error = "xAI video $operation failed: ${e.message ?: e::class.simpleName}",
                errorType = "api_error",
                prompt = prompt,
                model = model
            )
        }
        val submitJson = parseObject(submitBody)
        val requestId = submitJson?.stringField("request_id")
            ?: return xaiError(
                error = "xAI video response did not include request_id",
                errorType = "api_error",
                prompt = prompt,
                model = model
            )

        // Poll — asal: har 5s, 240s deadline, terminal statuses par rukna.
        var elapsedSeconds = 0L
        var status = "queued"
        var body: JsonObject? = null
        while (true) {
            val pollBody = try {
                val httpRequest = Request.Builder()
                    .url("$baseUrl/videos/$requestId")
                    .header("Authorization", "Bearer ${apiKey.trim()}")
                    .get()
                    .build()
                httpClient.newCall(httpRequest).execute().use { response ->
                    val text = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        return xaiError(
                            error = "xAI video $operation failed: poll HTTP ${response.code}",
                            errorType = "api_error",
                            prompt = prompt,
                            model = model
                        )
                    }
                    text
                }
            } catch (e: Exception) {
                return xaiError(
                    error = "xAI video $operation failed: ${e.message ?: e::class.simpleName}",
                    errorType = "api_error",
                    prompt = prompt,
                    model = model
                )
            }
            body = parseObject(pollBody)
            status = body?.stringField("status")?.lowercase() ?: ""
            if (status in TERMINAL_POLL_STATUSES) break
            if (elapsedSeconds >= TIMEOUT_SECONDS) {
                return xaiError(
                    error = "Timed out waiting for xAI video request after ${TIMEOUT_SECONDS}s",
                    errorType = "timeout",
                    prompt = prompt,
                    model = model
                )
            }
            delay(POLL_INTERVAL_SECONDS * 1000L)
            elapsedSeconds += POLL_INTERVAL_SECONDS
        }

        val finalBody = body
            ?: return xaiError(
                error = "xAI video $operation failed: poll ka jawab JSON nahi tha",
                errorType = "api_error",
                prompt = prompt,
                model = model
            )
        if (status != "done") {
            val message = finalBody.errorMessage()
                ?: "xAI video request ended with status '$status'"
            return xaiError(
                error = message,
                errorType = "xai_$status",
                prompt = prompt,
                model = model
            )
        }

        val videoObj = finalBody["video"] as? JsonObject
        val fileOutput = videoObj?.get("file_output") as? JsonObject
        val storedPublic = fileOutput?.stringField("public_url")
        val temporary = videoObj?.stringField("url")
        val publicVideoUrl = storedPublic ?: temporary
            ?: return xaiError(
                error = "xAI video request completed without a video URL",
                errorType = "empty_response",
                prompt = prompt,
                model = finalBody.stringField("model") ?: model
            )
        val resultModel = finalBody.stringField("model") ?: model
        val resultDuration = videoObj?.intField("duration") ?: duration
        val latencyMs = System.currentTimeMillis() - startedAt
        return ToolJson.ok {
            put("video", publicVideoUrl)
            put("model", resultModel)
            put("prompt", prompt)
            put("modality", operation)
            put("aspect_ratio", DEFAULT_ASPECT_RATIO)
            put("duration", resultDuration)
            put("provider", "xai")
            put("request_id", requestId)
            put("operation", operation)
            if (storedPublic != null) put("public_url", storedPublic)
            if (storedPublic != null && temporary != null && temporary != storedPublic) {
                put("temporary_url", temporary)
            }
            put("latency_ms", latencyMs)
        }
    }

    private fun selectedProfile() =
        ProviderRegistry.find(providerConfigStore.getSelectedProviderId())

    /** Asal gate ka Android roop: chune provider ka base URL xAI wala ho. */
    private fun isXaiSelected(): Boolean {
        val profile = selectedProfile() ?: return false
        val host = hostOf(providerConfigStore.resolveBaseUrl(profile))
        return host == "api.x.ai" || host.endsWith(".api.x.ai")
    }

    private fun hostOf(baseUrl: String): String {
        return try {
            val raw = baseUrl.trim()
            val uri = URI(if ("://" in raw) raw else "//$raw")
            (uri.host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }

    private fun parseObject(body: String): JsonObject? = try {
        json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.intField(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.contentOrNull?.toIntOrNull()
    }

    /** Asal: `body.error.message` warna `body.message`. */
    private fun JsonObject.errorMessage(): String? {
        val errorObj = this["error"] as? JsonObject
        val fromError = errorObj?.stringField("message")
        if (fromError != null) return fromError
        return stringField("message")
    }

    /** Asal `error_response` roop hu-ba-hu (`video: null` ke saath). */
    private fun xaiError(
        error: String,
        errorType: String,
        prompt: String,
        model: String? = null
    ): String = Json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("success", false)
            put("video", JsonNull)
            put("error", error)
            put("error_type", errorType)
            put("model", model ?: "")
            put("prompt", prompt)
            put("aspect_ratio", DEFAULT_ASPECT_RATIO)
            put("provider", "xai")
        }
    )

    companion object {
        private const val ERROR_BODY_PREVIEW_CHARS = 500

        /** Asal `DEFAULT_ASPECT_RATIO` (natije me likha jata hai). */
        const val DEFAULT_ASPECT_RATIO = "16:9"

        /** Asal `DEFAULT_DURATION` / `DEFAULT_EXTEND_DURATION` /
         * extend ki gehri seema (10s) hu-ba-hu. */
        const val DEFAULT_DURATION = 8
        const val DEFAULT_EXTEND_DURATION = 6
        const val MAX_EXTEND_DURATION = 10

        /** Asal `DEFAULT_TIMEOUT_SECONDS` / `DEFAULT_POLL_INTERVAL_SECONDS`. */
        const val TIMEOUT_SECONDS = 240L
        const val POLL_INTERVAL_SECONDS = 5L

        /** Asal `_TERMINAL_POLL_STATUSES` hu-ba-hu. */
        val TERMINAL_POLL_STATUSES: Set<String> = setOf(
            "done", "failed", "error", "expired", "cancelled"
        )

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val json = Json { ignoreUnknownKeys = true }

        val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(75, TimeUnit.SECONDS)
                .build()
        }
    }
}
