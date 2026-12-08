package com.hermes.agent.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.OpenAiClientException
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * `vision_analyze` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/vision_tools.py` — `vision_analyze` (aur uska
 * native fast path `_vision_analyze_native`): tasveer seedha main
 * vision-capable model ko dikhti hai, alag aux model ko nahi.
 *
 * Android roop:
 * - Source: http(s) URL (download, 10 MB cap), local file path
 *   (app ke `filesDir` ke andar hi — `agent-files/` ya camera wali
 *   `photos/`; `..`/symlink se bahar nikalna `FileSandbox` se BLOCKED),
 *   ya `data:` URL (base64 seedha).
 * - Tasveer ko model ko bhejne se pehle taiyaar kiya jata hai:
 *   `region` [x1, y1, x2, y2] (asal pixel coordinates) se crop, phir
 *   sabse badi side 1568px tak downscale, JPEG q85, base64 data URL.
 *   (Asal me bhi embed ka size naapa jata hai —
 *   `vision_tools_history_budget.py`; har turn me poori tasveer
 *   dobara bhejne ka kharcha model ke hisaab me aata hai, isliye
 *   natija sirf TEXT hai — pixels history me nahi ghusaye jate.)
 * - Model: `model` arg ho toh wahi, warna Settings me chuna hua model
 *   (turn ka model aam taur par wahi hota hai); koi default model
 *   code me set nahi hai — standing rule.
 * - Key sirf Settings/Keystore se; key na ho toh tool model ko
 *   dikhega hi nahi (`isAvailable`).
 *
 * Seema (saaf likhi): sirf wahi model dekh sakta hai jo vision
 * support karta ho — 400 aaye toh saaf galti batayi jati hai.
 * `video_analyze` ab ban gaya hai (`tools/VideoAnalyzeTool.kt`).
 */
class VisionTool(
    private val context: Context,
    private val openAiClient: OpenAiClient,
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore
) : ToolHandler {

    override val name: String = "vision_analyze"

    override val toolsets: Set<String> = setOf(Toolsets.VISION)

    override val description: String =
        "Load an image into the conversation so you can see it. Call it " +
            "any time the user references an image — then answer from what " +
            "you see."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "image_url": {"type": "string", "description": "Image URL (http/https), local file path inside the app files (agent-files/ or photos/), or data: URL to load."},
            "question": {"type": "string", "description": "Your question or request about the image."},
            "region": {"type": "array", "items": {"type": "integer"}, "minItems": 4, "maxItems": 4, "description": "Optional [x1, y1, x2, y2] crop in ORIGINAL-image pixel coordinates, applied before any downscaling — the crop keeps full resolution. Load the full image first, then re-call with a region to zoom into small text or fine detail."},
            "model": {"type": "string", "description": "Optional vision-capable model id (default: the model chosen in Settings)."},
            "max_tokens": {"type": "integer", "description": "Maximum response tokens (default: 1024, max: 4096)."}
          },
          "required": ["image_url", "question"]
        }
    """.trimIndent()

    /**
     * Asal `check_fn` wala niyam (native fast path): provider + key +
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
        val imageUrl = with(ToolJson) { args.string("image_url") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error("image_url is required")
        val question = with(ToolJson) { args.string("question") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error("question is required")
        val region = parseRegion(args["region"])
            ?: return@withContext ToolJson.error(
                "region must be [x1, y1, x2, y2] integers"
            )
        val maxTokens = (with(ToolJson) { args.int("max_tokens", 1024) } ?: 1024)
            .coerceIn(1, 4096)

        val profile = selectedProfile()
            ?: return@withContext ToolJson.error(
                "Settings me provider chuno — vision ke liye provider chahiye"
            )
        val apiKey = providerKeyStore.getApiKey(profile.id)
            ?: return@withContext ToolJson.error(
                "Provider key Settings me nahi lagi — Settings me key lagao, phir dobara bulao"
            )
        val model = with(ToolJson) { args.string("model") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: providerConfigStore.getSelectedModel()?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error(
                "Settings me model chuno — vision ke liye model chahiye"
            )
        val baseUrl = providerConfigStore.resolveBaseUrl(profile)

        // 1) Tasveer ke bytes lao — URL / file / data: URL.
        val (rawBytes, source) = try {
            loadImageBytes(imageUrl)
        } catch (e: IllegalArgumentException) {
            return@withContext ToolJson.error(e.message ?: "tasveer load nahi hui")
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "tasveer load nahi hui: ${e.message ?: e::class.simpleName}"
            )
        }

        // 2) Crop + downscale + JPEG base64 data URL.
        val prepared = try {
            prepareImage(rawBytes, region)
        } catch (e: IllegalArgumentException) {
            return@withContext ToolJson.error(e.message ?: "tasveer taiyaar nahi hui")
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "tasveer taiyaar nahi hui: ${e.message ?: e::class.simpleName}"
            )
        }

        // 3) Model ko dikhao (native fast path).
        val startedAt = System.currentTimeMillis()
        try {
            val response = openAiClient.chatCompletionWithImage(
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                text = question,
                imageDataUrl = prepared.dataUrl,
                maxTokens = maxTokens
            )
            val latencyMs = System.currentTimeMillis() - startedAt
            val answer = response.firstContent()?.trim() ?: ""
            ToolJson.ok {
                put("answer", answer)
                put("model", model)
                put("provider", profile.id)
                put("source", source)
                put("width", prepared.width)
                put("height", prepared.height)
                put("latency_ms", latencyMs)
                put("note", "native fast path — tasveer seedha model ko dikhi; natija sirf text hai")
            }
        } catch (e: OpenAiClientException) {
            val latencyMs = System.currentTimeMillis() - startedAt
            val hint = if (e.statusCode == 400) {
                " — yeh model shayad vision support nahi karta; Settings me vision-capable model chuno"
            } else {
                ""
            }
            ToolJson.error(
                "Vision query fail (HTTP ${e.statusCode}, ${latencyMs}ms): ${e.message ?: "anjaan galti"}$hint"
            )
        } catch (e: Exception) {
            val latencyMs = System.currentTimeMillis() - startedAt
            ToolJson.error(
                "Vision query fail (${latencyMs}ms): ${e.message ?: e::class.simpleName}"
            )
        }
    }

    private fun selectedProfile() =
        ProviderRegistry.find(providerConfigStore.getSelectedProviderId())

    private fun parseRegion(el: kotlinx.serialization.json.JsonElement?): IntArray? {
        if (el == null) return intArrayOf()
        val arr = try { el as JsonArray } catch (e: Exception) { return null }
        if (arr.size != 4) return null
        val values = IntArray(4)
        for (i in 0 until 4) {
            values[i] = arr[i].jsonPrimitive.intOrNull ?: return null
        }
        return values
    }

    /**
     * Tasveer ke bytes lao. Source teen tarah ka ho sakta hai (asal
     * schema jaisa): http(s) URL, local file path, ya data: URL.
     */
    private fun loadImageBytes(imageUrl: String): Pair<ByteArray, String> {
        if (imageUrl.startsWith("data:")) {
            val comma = imageUrl.indexOf(',')
            if (comma < 0 || !imageUrl.substring(0, comma).contains("base64")) {
                throw IllegalArgumentException("data: URL base64 honi chahiye (data:image/...;base64,...)")
            }
            val bytes = try {
                Base64.decode(imageUrl.substring(comma + 1), Base64.DEFAULT)
            } catch (e: Exception) {
                throw IllegalArgumentException("data: URL ka base64 kharab hai")
            }
            if (bytes.size > MAX_DOWNLOAD_BYTES) {
                throw IllegalArgumentException("tasveer bahut badi hai (${bytes.size} bytes, max $MAX_DOWNLOAD_BYTES)")
            }
            return bytes to "data_url"
        }
        if (imageUrl.startsWith("http://") || imageUrl.startsWith("https://")) {
            val request = Request.Builder().url(imageUrl).get().build()
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalArgumentException(
                        "tasveer download nahi hui: HTTP ${response.code}"
                    )
                }
                val bytes = response.body?.bytes()
                    ?: throw IllegalArgumentException("tasveer download khaali aayi")
                if (bytes.size > MAX_DOWNLOAD_BYTES) {
                    throw IllegalArgumentException(
                        "tasveer bahut badi hai (${bytes.size} bytes, max $MAX_DOWNLOAD_BYTES)"
                    )
                }
                return bytes to "url"
            }
        }
        // Local path — sirf app ke filesDir ke andar (agent-files/ ya
        // photos/); bahar ka rasta FileSandbox rok deta hai.
        val file = FileSandbox.resolve(context.filesDir, imageUrl)
            ?: throw IllegalArgumentException(
                "local path app ke files ke andar hona chahiye (agent-files/ ya photos/)"
            )
        if (!file.isFile) {
            throw IllegalArgumentException("tasveer file nahi mili: $imageUrl")
        }
        if (file.length() > MAX_DOWNLOAD_BYTES) {
            throw IllegalArgumentException(
                "tasveer bahut badi hai (${file.length()} bytes, max $MAX_DOWNLOAD_BYTES)"
            )
        }
        return file.readBytes() to "file"
    }

    /**
     * Crop (region ho toh, asal pixel coordinates me) + downscale +
     * JPEG base64 data URL. Badi tasveer pehle sample karke decode
     * hoti hai taaki memory na phate.
     */
    private fun prepareImage(rawBytes: ByteArray, region: IntArray): PreparedImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val origW = bounds.outWidth
        val origH = bounds.outHeight
        if (origW <= 0 || origH <= 0) {
            throw IllegalArgumentException("tasveer decode nahi hui — format support nahi karta ho sakta hai")
        }
        if (origW.toLong() * origH.toLong() > MAX_DECODE_PIXELS) {
            throw IllegalArgumentException(
                "tasveer bahut badi hai (${origW}x${origH}) — chhoti tasveer do"
            )
        }
        val hasRegion = region.size == 4
        if (hasRegion) {
            val (x1, y1, x2, y2) = region
            if (x1 < 0 || y1 < 0 || x2 <= x1 || y2 <= y1 || x2 > origW || y2 > origH) {
                throw IllegalArgumentException(
                    "region galat hai: [x1, y1, x2, y2] tasveer ke andar hona chahiye (tasveer ${origW}x${origH})"
                )
            }
        }
        // Sample karke decode karo (region ho toh poora chahiye — crop
        // asal coordinates me hota hai; tab pixel-cap hi raksha hai).
        val sampleSize = if (hasRegion) {
            1
        } else {
            var s = 1
            while (origW / s > MAX_DECODE_SIDE || origH / s > MAX_DECODE_SIDE) s *= 2
            s
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        var bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
            ?: throw IllegalArgumentException("tasveer decode nahi hui — format support nahi karta ho sakta hai")
        try {
            if (hasRegion) {
                val (x1, y1, x2, y2) = region
                val cropped = Bitmap.createBitmap(bitmap, x1, y1, x2 - x1, y2 - y1)
                if (cropped !== bitmap) bitmap.recycle()
                bitmap = cropped
            }
            val scaled = downscale(bitmap, MAX_SEND_SIDE)
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
            var quality = JPEG_QUALITY
            var encoded = encodeJpeg(bitmap, quality)
            // Base64 bahut bada ho toh aur chhota karo (embed budget).
            if (Base64.encodeToString(encoded, Base64.NO_WRAP).length > MAX_DATA_URL_CHARS) {
                quality = JPEG_QUALITY_SMALL
                val smaller = downscale(bitmap, MAX_SEND_SIDE_SMALL)
                if (smaller !== bitmap) bitmap.recycle()
                bitmap = smaller
                encoded = encodeJpeg(bitmap, quality)
            }
            val dataUrl = "data:image/jpeg;base64," +
                Base64.encodeToString(encoded, Base64.NO_WRAP)
            return PreparedImage(dataUrl, bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun downscale(bitmap: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxSide) return bitmap
        val scale = maxSide.toFloat() / longest.toFloat()
        val newW = maxOf(1, (bitmap.width * scale).toInt())
        val newH = maxOf(1, (bitmap.height * scale).toInt())
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    private fun encodeJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    private data class PreparedImage(
        val dataUrl: String,
        val width: Int,
        val height: Int
    )

    companion object {
        /** Download/file ki zyada se zyada size (10 MB). */
        const val MAX_DOWNLOAD_BYTES = 10 * 1024 * 1024

        /** Decode karne layak zyada se zyada pixels (64 MP). */
        const val MAX_DECODE_PIXELS = 64_000_000L

        /** Sample karke decode karne par bhi itni side se zyada nahi. */
        const val MAX_DECODE_SIDE = 2048

        /** Model ko bheji tasveer ki sabse badi side. */
        const val MAX_SEND_SIDE = 1568

        /** Base64 zyada bada ho toh dobara itni side par. */
        const val MAX_SEND_SIDE_SMALL = 1024

        const val JPEG_QUALITY = 85
        const val JPEG_QUALITY_SMALL = 75

        /** Data URL ki zyada se zyada lambai (~2 MB base64). */
        const val MAX_DATA_URL_CHARS = 2_000_000

        val downloadClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
    }
}
