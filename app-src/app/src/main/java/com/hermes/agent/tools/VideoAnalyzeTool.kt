package com.hermes.agent.tools

import android.content.Context
import android.util.Base64
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.OpenAiClientException
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * `video_analyze` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/vision_tools.py` — `video_analyze` (schema +
 * `video_analyze_tool`): video ko base64 data URL bana kar
 * video-capable model ko bheja jata hai; model poori video dekh kar
 * batata hai usme kya ho raha hai aur sawal ka jawab deta hai.
 * Asal me model aux vision client se aata tha (`check_video_requirements`
 * aux-only gate — handler ka koi native path nahi tha). Android me
 * aux model ka concept hi nahi hai, isliye yaha `vision_analyze`
 * wala native path hai: video seedha chune hue model ko jati hai
 * (arg `model` ho toh wahi, warna Settings me chuna hua model —
 * koi default model code me set nahi hai, standing rule).
 *
 * Android roop:
 * - Source: http(s) URL (download, asal hard cap — base64 string
 *   50 MB; isliye raw video zyada se zyada ~37 MB) ya local file
 *   path (app ke `filesDir` ke andar hi — `agent-files/` ya camera
 *   wali `photos/`; `..`/symlink se bahar nikalna `FileSandbox` se
 *   BLOCKED). `data:` URL nahi — asal schema me woh hai hi nahi,
 *   aur 50 MB ka base64 args me bhejna bekaar hai.
 * - Format: mp4, webm, mov, avi, mkv, mpeg/mpg (asal MIME map
 *   hu-ba-hu — avi/mkv `video/mp4` me badalte hain). Aur format
 *   par saaf galti, supported list ke saath.
 * - Prompt asal jaisa hu-ba-hu: pehle poori video ka varnan
 *   (visual, motion, audio cues, text overlays, scene transitions),
 *   phir sawal ka jawab.
 * - Natija sirf TEXT hai — video history me nahi ghusayi jati
 *   (vision wali history-budget wali baat yaha bhi lagu hai).
 * - Download ki gayi video seedha memory me aati hai (cap ke saath);
 *   koi temp file nahi banti; user ki local file ko haath nahi lagaya jata.
 * - Key sirf Settings/Keystore se; key na ho toh tool model ko
 *   dikhega hi nahi (`isAvailable`).
 *
 * Seema (saaf likhi): sirf wahi model/provider video dekh sakta hai
 * jo video input support karta ho — 400 aaye toh saaf galti batayi
 * jati hai. 20 MB se badi video par asal wali chetavni natije me
 * likhi jati hai (dheere ho sakti hai).
 */
class VideoAnalyzeTool(
    private val context: Context,
    private val openAiClient: OpenAiClient,
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore
) : ToolHandler {

    override val name: String = "video_analyze"

    override val toolsets: Set<String> = setOf(Toolsets.VIDEO)

    override val description: String =
        "Analyze a video from a URL or local file path using a multimodal AI model. " +
            "Sends the video to a video-capable model (e.g. Gemini) for understanding. " +
            "Use this for video files — for images, use vision_analyze instead. " +
            "Supports mp4, webm, mov, avi, mkv, mpeg formats. " +
            "Note: large videos (>20 MB) may be slow; max ~50 MB."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "video_url": {"type": "string", "description": "Video URL (http/https) or local file path to analyze."},
            "question": {"type": "string", "description": "Your specific question about the video. The AI will describe what happens in the video and answer your question."},
            "model": {"type": "string", "description": "Optional video-capable model id (default: the model chosen in Settings)."},
            "max_tokens": {"type": "integer", "description": "Maximum response tokens (default: 1024, max: 4096)."}
          },
          "required": ["video_url", "question"]
        }
    """.trimIndent()

    /**
     * Asal `check_fn` wala niyam (Android roop): provider + key +
     * model chune hon tabhi tool dikhe — bina key ke model ise bula
     * hi nahi sakta.
     */
    override fun isAvailable(): Boolean {
        val profile = selectedProfile() ?: return false
        if (providerKeyStore.getApiKey(profile.id).isNullOrBlank()) return false
        if (providerConfigStore.getSelectedModel().isNullOrBlank()) return false
        return true
    }

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val videoUrl = with(ToolJson) { args.string("video_url") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error("video_url is required")
        val question = with(ToolJson) { args.string("question") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error("question is required")
        val maxTokens = (with(ToolJson) { args.int("max_tokens", 1024) } ?: 1024)
            .coerceIn(1, 4096)

        val profile = selectedProfile()
            ?: return@withContext ToolJson.error(
                "Settings me provider chuno — video ke liye provider chahiye"
            )
        val apiKey = providerKeyStore.getApiKey(profile.id)
            ?: return@withContext ToolJson.error(
                "Provider key Settings me nahi lagi — Settings me key lagao, phir dobara bulao"
            )
        val model = with(ToolJson) { args.string("model") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: providerConfigStore.getSelectedModel()?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error(
                "Settings me model chuno — video ke liye model chahiye"
            )
        val baseUrl = providerConfigStore.resolveBaseUrl(profile)

        // 1) Video ke bytes lao — URL (download) ya local file.
        val (videoBytes, mimeType, source) = try {
            val loaded = loadVideoBytes(videoUrl)
            Triple(loaded.bytes, loaded.mimeType, loaded.source)
        } catch (e: IllegalArgumentException) {
            return@withContext ToolJson.error(e.message ?: "video load nahi hui")
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "video load nahi hui: ${e.message ?: e::class.simpleName}"
            )
        }

        // 2) Base64 data URL (asal `_video_to_base64_data_url` jaisa).
        val dataUrl = "data:$mimeType;base64," +
            Base64.encodeToString(videoBytes, Base64.NO_WRAP)
        if (dataUrl.length > MAX_BASE64_CHARS) {
            return@withContext ToolJson.error(
                "Video too large for API: base64 payload is ${dataUrl.length / (1024 * 1024)} MB " +
                    "(limit ${MAX_BASE64_CHARS / (1024 * 1024)} MB). " +
                    "Compress or trim the video and retry."
            )
        }

        // 3) Model ko dikhao (native path) — prompt asal jaisa hu-ba-hu.
        val fullPrompt = "Fully describe and explain everything happening in this video, " +
            "including visual content, motion, audio cues, text overlays, and scene " +
            "transitions. Then answer the following question:\n\n$question"
        val startedAt = System.currentTimeMillis()
        try {
            val response = openAiClient.chatCompletionWithVideo(
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                text = fullPrompt,
                videoDataUrl = dataUrl,
                maxTokens = maxTokens
            )
            val latencyMs = System.currentTimeMillis() - startedAt
            val answer = response.firstContent()?.trim() ?: ""
            val sizeMb = videoBytes.size.toDouble() / (1024 * 1024)
            val note = buildString {
                append("native path — video seedha model ko gayi; natija sirf text hai")
                if (videoBytes.size > VIDEO_SIZE_WARN_BYTES) {
                    append("; video %.1f MB hai — badi video dheere ho sakti hai".format(sizeMb))
                }
            }
            ToolJson.ok {
                put("analysis", answer)
                put("model", model)
                put("provider", profile.id)
                put("source", source)
                put("video_size_bytes", videoBytes.size)
                put("mime_type", mimeType)
                put("latency_ms", latencyMs)
                put("note", note)
            }
        } catch (e: OpenAiClientException) {
            val latencyMs = System.currentTimeMillis() - startedAt
            val hint = if (e.statusCode == 400) {
                " — yeh model/provider shayad video input support nahi karta; Settings me video-capable model chuno"
            } else {
                ""
            }
            ToolJson.error(
                "Video query fail (HTTP ${e.statusCode}, ${latencyMs}ms): ${e.message ?: "anjaan galti"}$hint"
            )
        } catch (e: Exception) {
            val latencyMs = System.currentTimeMillis() - startedAt
            ToolJson.error(
                "Video query fail (${latencyMs}ms): ${e.message ?: e::class.simpleName}"
            )
        }
    }

    private fun selectedProfile() =
        ProviderRegistry.find(providerConfigStore.getSelectedProviderId())

    private data class LoadedVideo(
        val bytes: ByteArray,
        val mimeType: String,
        val source: String
    )

    /**
     * Video ke bytes lao. URL ho toh download (temp file me nahi —
     * seedha bytes, cap ke saath); local path ho toh filesDir ke
     * andar se padho. Asal `_materialize_video` + `_video_to_base64_data_url`
     * ka mila hua roop (terminal-backend wala hissa Android par nahi hai).
     */
    private fun loadVideoBytes(videoUrl: String): LoadedVideo {
        val lowered = videoUrl.trim().lowercase()
        if (lowered.startsWith("http://") || lowered.startsWith("https://")) {
            // Format pehle jaancho — galat format ho toh download hi nahi.
            val mime = mimeTypeFor(videoUrl)
                ?: throw IllegalArgumentException(unsupportedFormat(videoUrl))
            val request = Request.Builder().url(videoUrl).get()
                .header("Accept", "video/*,*/*;q=0.8")
                .build()
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalArgumentException(
                        "video download nahi hui: HTTP ${response.code}"
                    )
                }
                val declared = response.header("Content-Length")?.toLongOrNull()
                if (declared != null && declared > MAX_VIDEO_BYTES) {
                    throw IllegalArgumentException(
                        "Video too large for API: video is ${declared / (1024 * 1024)} MB " +
                            "(limit ~${MAX_VIDEO_BYTES / (1024 * 1024)} MB). " +
                            "Compress or trim the video and retry."
                    )
                }
                val bytes = response.body?.bytes()
                    ?: throw IllegalArgumentException("video download khaali aayi")
                if (bytes.size > MAX_VIDEO_BYTES) {
                    throw IllegalArgumentException(
                        "Video too large for API: video is ${bytes.size / (1024 * 1024)} MB " +
                            "(limit ~${MAX_VIDEO_BYTES / (1024 * 1024)} MB). " +
                            "Compress or trim the video and retry."
                    )
                }
                return LoadedVideo(bytes, mime, "url")
            }
        }
        // Local path — `file://` prefix asal jaisa hataya jata hai;
        // sirf app ke filesDir ke andar (FileSandbox rok deta hai bahar).
        val stripped = videoUrl.removePrefix("file://")
        val mime = mimeTypeFor(stripped)
            ?: throw IllegalArgumentException(unsupportedFormat(stripped))
        val file = FileSandbox.resolve(context.filesDir, stripped)
            ?: throw IllegalArgumentException(
                "local path app ke files ke andar hona chahiye (agent-files/ ya photos/)"
            )
        if (!file.isFile) {
            throw IllegalArgumentException("video file nahi mili: $videoUrl")
        }
        if (file.length() > MAX_VIDEO_BYTES) {
            throw IllegalArgumentException(
                "Video too large for API: video is ${file.length() / (1024 * 1024)} MB " +
                    "(limit ~${MAX_VIDEO_BYTES / (1024 * 1024)} MB). " +
                    "Compress or trim the video and retry."
            )
        }
        return LoadedVideo(file.readBytes(), mime, "file")
    }

    /** Extension se MIME type — asal `_VIDEO_MIME_TYPES` map hu-ba-hu.
     * URL ki query/fragment (`?token=...`) pehle hatayi jati hai. */
    private fun mimeTypeFor(path: String): String? {
        val clean = path.substringBefore('?').substringBefore('#')
        val suffix = clean.substringAfterLast('.', "").lowercase()
        if (suffix.isEmpty()) return null
        return VIDEO_MIME_TYPES[".$suffix"]
    }

    private fun unsupportedFormat(path: String): String {
        val clean = path.substringBefore('?').substringBefore('#')
        val suffix = clean.substringAfterLast('.', "")
        return "Unsupported video format: '$suffix'. Supported: " +
            VIDEO_MIME_TYPES.keys.sorted().joinToString(", ")
    }

    companion object {
        /** Asal MIME map hu-ba-hu — avi/mkv `video/mp4` me badalte hain. */
        val VIDEO_MIME_TYPES: Map<String, String> = mapOf(
            ".mp4" to "video/mp4",
            ".webm" to "video/webm",
            ".mov" to "video/mov",
            ".avi" to "video/mp4",
            ".mkv" to "video/mp4",
            ".mpeg" to "video/mpeg",
            ".mpg" to "video/mpeg"
        )

        /** Base64 payload ki asal hard cap (50 MB) — wahi number. */
        const val MAX_BASE64_CHARS = 50 * 1024 * 1024

        /**
         * Raw video ki cap (~37 MB): itne bytes ka base64 + prefix
         * 50 MB se neeche rehta hai, isliye encode se pehle hi roka
         * jata hai (phone ki memory bachti hai).
         */
        const val MAX_VIDEO_BYTES = 37 * 1024 * 1024

        /** Isse badi video par asal wali chetavni (20 MB). */
        const val VIDEO_SIZE_WARN_BYTES = 20 * 1024 * 1024

        /** Download ke liye client (asal download timeout 60s tha; phone
         * network par badi file ke liye 180s call timeout). */
        val downloadClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .callTimeout(180, TimeUnit.SECONDS)
                .build()
        }
    }
}
