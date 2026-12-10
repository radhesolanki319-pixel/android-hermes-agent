package com.hermes.agent.tools

import android.util.Base64
import com.hermes.agent.plugins.ImageGenConfig
import com.hermes.agent.plugins.ImageGenHttp
import com.hermes.agent.plugins.ImageGenImageStore
import com.hermes.agent.plugins.ImageGenRequest
import com.hermes.agent.plugins.ImageGenSecrets
import com.hermes.agent.plugins.KeystoreImageGenSecrets
import com.hermes.agent.plugins.OkHttpImageGenHttp
import com.hermes.agent.plugins.buildImageGenRegistry
import com.hermes.agent.plugins.resolveAspectRatio
import com.hermes.agent.providers.CodexOAuth
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `image_generate` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/image_generation_tool.py` — `image_generate`
 * (default FAL + 8 plugin providers, `plugins/image_gen/`).
 *
 * Android roop:
 * - **Text-to-image hi** — chune hue provider ke OpenAI-compatible
 *   `/images/generations` endpoint se. Koi provider/model default
 *   set nahi hai (standing rule): `model` arg ho toh wahi, warna
 *   body me model bhejta hi nahi — provider apna default image
 *   model istemal kare; server model maange toh saaf galti batayi
 *   jati hai (model arg se image model do).
 * - **`image_gen.provider` set ho toh §12 provider** — us provider
 *   ka apna wire chalta hai (edit/reference samet — `plugins/`
 *   wale providers dekh lo); unset ho toh yahi generic rasta.
 * - Tasveer `agent-files/images/img_<time>_<n>.png` me save hoti
 *   hai (sandbox ke andar — model `read_file`/`vision_analyze` se
 *   use dekh sakta hai); `b64_json` mile toh seedha save, `url`
 *   mile toh download karke save (20 MB cap).
 * - Key sirf Settings/Keystore se; key na ho toh tool model ko
 *   dikhega hi nahi (`isAvailable`).
 *
 * Asal natija roop waisa ka waisa: `{"success", "image",
 * "modality", "error", "error_type"}` — yaha Kotlin ke `ToolJson`
 * wale `success` nishan ke saath.
 *
 * §12 providers (PARITY_LIST §12): `image_gen.provider` config me
 * set ho toh call us provider ko jati hai (OpenAI / OpenAI-Codex /
 * xAI / FAL / Krea / DeepInfra / Meta-AI / OpenRouter / Nous —
 * `plugins/ImageGen*.kt`); unset ho toh yahi purana generic
 * OpenAI-compatible rasta chalta hai (chune hue chat provider ke
 * `/images/generations` par).
 */
class ImageGenerateTool(
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore,
    private val fileToolsRoot: File,
    /** `image_gen.*` config — null ho toh §12 routing band (purana vyavhaar). */
    private val imageGenConfig: ImageGenConfig? = null,
    /** Keystore secrets — null ho toh Keystore se banaya jata hai. */
    private val imageGenSecrets: ImageGenSecrets? = null,
    private val imageGenHttp: ImageGenHttp = OkHttpImageGenHttp()
) : ToolHandler {

    override val name: String = "image_generate"

    override val toolsets: Set<String> = setOf(Toolsets.IMAGE_GEN)

    override val description: String =
        "Generate images from text prompts. The active model's edit/reference " +
            "capabilities are rendered at serving time."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "prompt": {"type": "string", "description": "Text description of the image to generate."},
            "model": {"type": "string", "description": "Optional image model id (default: provider default — no model is set in code)."},
            "aspect_ratio": {"type": "string", "enum": ["1:1", "16:9", "9:16", "4:3", "3:2"], "description": "Aspect ratio of the image (default: '1:1')."},
            "num_images": {"type": "integer", "description": "How many images to generate (default: 1, max: 4)."},
            "image_url": {"type": "string", "description": "Source image for editing — NOT supported yet, returns a clear error."},
            "reference_image_urls": {"type": "array", "items": {"type": "string"}, "description": "Reference images for editing — NOT supported yet, returns a clear error."}
          },
          "required": ["prompt"]
        }
    """.trimIndent()

    /**
     * Asal `check_fn` wala niyam: provider + key chune hon tabhi tool
     * dikhe — bina key ke model ise bula hi nahi sakta.
     */
    override fun isAvailable(): Boolean {
        val configured = imageGenConfig?.string(null, "provider")?.trim()?.takeIf { it.isNotEmpty() }
        if (configured != null) {
            val registry = imageGenRegistry() ?: return false
            return registry.find(configured)?.let {
                try {
                    it.isAvailable()
                } catch (e: Exception) {
                    false
                }
            } ?: false
        }
        val profile = selectedProfile() ?: return false
        return !providerKeyStore.getApiKey(profile.id).isNullOrBlank()
    }

    /** §12 registry (lazy) — config + secrets + store se banta hai. */
    private var cachedRegistry: com.hermes.agent.plugins.ImageGenRegistry? = null

    private fun imageGenRegistry(): com.hermes.agent.plugins.ImageGenRegistry? {
        val config = imageGenConfig ?: return null
        cachedRegistry?.let { return it }
        val secrets = imageGenSecrets ?: KeystoreImageGenSecrets(
            providerKeyStore, CodexOAuth(providerKeyStore)
        )
        val store = ImageGenImageStore(File(fileToolsRoot, "images"))
        val chatBaseUrls = mapOf(
            "openai" to (ProviderRegistry.find("openai")?.let {
                providerConfigStore.resolveBaseUrl(it)
            } ?: ""),
            "openrouter" to (ProviderRegistry.find("openrouter")?.let {
                providerConfigStore.resolveBaseUrl(it)
            } ?: ""),
            "nous" to (ProviderRegistry.find("nous")?.let {
                providerConfigStore.resolveBaseUrl(it)
            } ?: "")
        ).filterValues { it.isNotBlank() }
        val registry = buildImageGenRegistry(
            secrets, config, imageGenHttp, store, fileToolsRoot, chatBaseUrls = chatBaseUrls
        )
        cachedRegistry = registry
        return registry
    }

    /** Tool schema wala ratio ("1:1" jaisa) → semantic aspect (landscape/square/portrait). */
    private fun semanticAspect(ratio: String): String = when (ratio.trim()) {
        "1:1" -> "square"
        "16:9", "4:3", "3:2" -> "landscape"
        "9:16" -> "portrait"
        else -> resolveAspectRatio(ratio)
    }

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val prompt = with(ToolJson) { args.string("prompt") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error("prompt is required")
        // §12 provider chuna ho toh usi ko call jati hai (asal
        // `_dispatch_to_plugin_provider` jaisa).
        val configuredProvider = imageGenConfig?.string(null, "provider")
            ?.trim()?.takeIf { it.isNotEmpty() }
        if (configuredProvider != null) {
            val registry = imageGenRegistry()
            val provider = registry?.find(configuredProvider)
                ?: return@withContext ToolJson.error(
                    "image_gen.provider '$configuredProvider' pehchana nahi gaya — " +
                        "OpenAI / OpenAI-Codex / xAI / FAL / Krea / DeepInfra / Meta-AI / OpenRouter / Nous me se chuno"
                )
            val aspectRatio = with(ToolJson) { args.string("aspect_ratio", "1:1") }
                ?.trim()?.takeIf { it.isNotBlank() } ?: "1:1"
            val kwargs = LinkedHashMap<String, Any?>()
            with(ToolJson) { args.int("seed") }?.let { kwargs["seed"] = it }
            with(ToolJson) { args.bool("upscale", false) }.let { kwargs["upscale"] = it }
            with(ToolJson) { args.int("num_images", 1) }?.let { kwargs["num_images"] = it }
            val request = ImageGenRequest(
                prompt = prompt,
                aspectRatio = semanticAspect(aspectRatio),
                imageUrl = with(ToolJson) { args.string("image_url") }?.trim()?.takeIf { it.isNotBlank() },
                referenceImageUrls = (args["reference_image_urls"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?.filter { it.isNotBlank() },
                model = with(ToolJson) { args.string("model") }?.trim()?.takeIf { it.isNotBlank() },
                kwargs = kwargs
            )
            val result = try {
                provider.generate(request)
            } catch (e: Exception) {
                return@withContext ToolJson.error(
                    "Image generation fail: ${e.message ?: e::class.simpleName}"
                )
            }
            return@withContext result.toJsonString()
        }
        val numImages = (with(ToolJson) { args.int("num_images", 1) } ?: 1)
            .coerceIn(1, 4)
        val aspectRatio = with(ToolJson) { args.string("aspect_ratio", "1:1") }
            ?.trim()?.takeIf { it.isNotBlank() } ?: "1:1"
        val size = SIZE_BY_ASPECT[aspectRatio] ?: SIZE_BY_ASPECT.getValue("1:1")
        val sizeNote = if (aspectRatio in SIZE_BY_ASPECT) null
            else "aspect_ratio '$aspectRatio' nahi pehchana — 1:1 istemal hua"

        val profile = selectedProfile()
            ?: return@withContext ToolJson.error(
                "Settings me provider chuno — image generation ke liye provider chahiye"
            )
        val apiKey = providerKeyStore.getApiKey(profile.id)
            ?: return@withContext ToolJson.error(
                "Provider key Settings me nahi lagi — Settings me key lagao, phir dobara bulao"
            )
        val baseUrl = providerConfigStore.resolveBaseUrl(profile)
        val model = with(ToolJson) { args.string("model") }
            ?.trim()?.takeIf { it.isNotBlank() }

        // OpenAI-compatible /images/generations.
        val requestBody = buildJsonObject {
            put("prompt", prompt)
            put("size", size)
            put("n", numImages)
            put("response_format", "b64_json")
            if (model != null) put("model", model)
        }
        val startedAt = System.currentTimeMillis()
        val responseJson = try {
            val httpRequest = Request.Builder()
                .url(baseUrl.trimEnd('/') + "/images/generations")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .post(
                    json.encodeToString(JsonObject.serializer(), requestBody)
                        .toRequestBody(JSON_MEDIA_TYPE)
                )
                .build()
            httpClient.newCall(httpRequest).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return@withContext imageError(
                        response.code, body, startedAt
                    )
                }
                body
            }
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "Image generation fail: ${e.message ?: e::class.simpleName}"
            )
        }

        val saved = try {
            saveImages(responseJson)
        } catch (e: IllegalArgumentException) {
            return@withContext ToolJson.error(e.message ?: "tasveer save nahi hui")
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "tasveer save nahi hui: ${e.message ?: e::class.simpleName}"
            )
        }
        if (saved.isEmpty()) {
            return@withContext ToolJson.error(
                "Image generation fail: provider ne koi tasveer nahi lautayi"
            )
        }
        val latencyMs = System.currentTimeMillis() - startedAt
        ToolJson.ok {
            put("image", saved.first())
            putJsonArray("images") { for (path in saved) add(JsonPrimitive(path)) }
            put("modality", "text")
            put("count", saved.size)
            put("size", size)
            model?.let { put("model", it) }
            put("provider", profile.id)
            put("latency_ms", latencyMs)
            sizeNote?.let { put("size_note", it) }
        }
    }

    private fun selectedProfile() =
        ProviderRegistry.find(providerConfigStore.getSelectedProviderId())

    private fun imageError(statusCode: Int, body: String, startedAt: Long): String {
        val latencyMs = System.currentTimeMillis() - startedAt
        val preview = body.take(ERROR_BODY_PREVIEW_CHARS)
        val hint = when {
            statusCode == 404 -> " — provider ke images endpoint nahi mila; yeh provider image generation support nahi karta ho sakta hai"
            statusCode == 400 && preview.contains("model", ignoreCase = true) ->
                " — server ko image model chahiye; `model` arg se image model id do (koi default set nahi hai)"
            else -> ""
        }
        return ToolJson.error(
            "Image generation fail (HTTP $statusCode, ${latencyMs}ms): $preview$hint"
        )
    }

    /**
     * Provider ka jawab padh kar har tasveer save karo. `b64_json`
     * seedha, `url` mile toh download karke. Naam se pata chalta hai
     * kaun si file kis prompt ki hai — waqt + number se.
     */
    private fun saveImages(responseJson: String): List<String> {
        val parsed = try {
            json.parseToJsonElement(responseJson).jsonObject
        } catch (e: Exception) {
            throw IllegalArgumentException("provider ka jawab JSON nahi tha")
        }
        val data = parsed["data"] as? JsonArray
            ?: throw IllegalArgumentException("provider ke jawab me 'data' nahi mila")
        val imagesDir = File(fileToolsRoot, "images").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val saved = mutableListOf<String>()
        for ((index, item) in data.withIndex()) {
            val obj = item as? JsonObject ?: continue
            val bytes: ByteArray = obj["b64_json"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.let { b64 ->
                    try {
                        Base64.decode(b64, Base64.DEFAULT)
                    } catch (e: Exception) {
                        throw IllegalArgumentException("tasveer ka base64 kharab hai")
                    }
                }
                ?: obj["url"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let { url -> downloadImage(url) }
                ?: continue
            val ext = when {
                bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "png"
                bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpg"
                bytes.size >= 12 && bytes.slice(8..11) == listOf(
                    0x57.toByte(), 0x45.toByte(), 0x42.toByte(), 0x50.toByte()
                ) -> "webp"
                else -> "png"
            }
            val file = File(imagesDir, "img_${stamp}_$index.$ext")
            file.writeBytes(bytes)
            saved.add(file.absolutePath)
        }
        return saved
    }

    private fun downloadImage(url: String): ByteArray {
        val request = Request.Builder().url(url).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalArgumentException("tasveer URL download nahi hui: HTTP ${response.code}")
            }
            val bytes = response.body?.bytes()
                ?: throw IllegalArgumentException("tasveer URL khaali aayi")
            if (bytes.size > MAX_DOWNLOAD_BYTES) {
                throw IllegalArgumentException("tasveer bahut badi hai (${bytes.size} bytes)")
            }
            return bytes
        }
    }

    companion object {
        private const val ERROR_BODY_PREVIEW_CHARS = 300

        /** Download ki zyada se zyada size (20 MB). */
        const val MAX_DOWNLOAD_BYTES = 20 * 1024 * 1024

        /** Aspect ratio se OpenAI-compatible size (4:3/3:2 nazdeek wali). */
        val SIZE_BY_ASPECT: Map<String, String> = mapOf(
            "1:1" to "1024x1024",
            "16:9" to "1792x1024",
            "9:16" to "1024x1792",
            "4:3" to "1024x1024",
            "3:2" to "1792x1024"
        )

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val json = Json { ignoreUnknownKeys = true }

        val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .callTimeout(240, TimeUnit.SECONDS)
                .build()
        }
    }
}
