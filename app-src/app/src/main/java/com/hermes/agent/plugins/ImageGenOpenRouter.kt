package com.hermes.agent.plugins

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File

/**
 * OpenRouter-compatible image generation backend — PARITY_LIST §12
 * (`plugins/image_gen/openrouter/__init__.py` — OpenRouter + Nous Portal).
 *
 * Dono `/chat/completions` image protocol bolte hain (`modalities:
 * ["image","text"]`, references `image_url` parts, output
 * `choices[0].message.images[].image_url.url`); sirf `(base_url, api_key)`
 * alag hai. OpenRouter ke paas Dedicated Image API bhi hai
 * (`POST /images/generations`, apna catalog, exact ratios, 16 refs tak).
 *
 * Model chain: quality-first default chain (OpenAI gpt-5.4-image-2 →
 * Gemini 3 Pro Image fallback); explicit override exact hai — koi auto
 * fallback nahi. Chat aur Image API surfaces interchange nahi hain:
 * routing hai, preference nahi.
 *
 * Android badlav: runtime provider resolution (`resolve_runtime_provider`)
 * ki jagah Keystore slots (`openrouter` / `nous`) + config base URL;
 * Nous Portal ka base URL config `image_gen.nous.base_url` se (na ho toh
 * chat profile `nous` ka base URL).
 */

const val OPENROUTER_IMAGE_DEFAULT_MODEL: String = "openai/gpt-5.4-image-2"
const val OPENROUTER_IMAGE_FALLBACK_MODEL: String = "google/gemini-3-pro-image"
val OPENROUTER_IMAGE_DEFAULT_CHAIN: List<String> =
    listOf(OPENROUTER_IMAGE_DEFAULT_MODEL, OPENROUTER_IMAGE_FALLBACK_MODEL)
const val OPENROUTER_IMAGE_MAX_REFERENCE_IMAGES: Int = 3
const val OPENROUTER_IMAGE_REQUEST_TIMEOUT_MS: Long = 300_000L
const val OPENROUTER_IMAGE_API_CONNECT_TIMEOUT_MS: Long = 20_000L
const val OPENROUTER_IMAGE_LIVE_CACHE_TTL_MS: Long = 300_000L
const val OPENROUTER_IMAGE_CATALOG_TTL_MS: Long = 900_000L

val OPENROUTER_KNOWN_MODEL_META: Map<String, Map<String, String>> = mapOf(
    OPENROUTER_IMAGE_DEFAULT_MODEL to mapOf(
        "display" to "OpenAI GPT-5.4 Image 2",
        "strengths" to "Highest fidelity; best prompt adherence; slower on OpenRouter"
    ),
    OPENROUTER_IMAGE_FALLBACK_MODEL to mapOf(
        "display" to "Gemini 3 Pro Image",
        "strengths" to "Fast, reliable fallback with good layout adherence"
    )
)
val OPENROUTER_EXCLUDED_MODEL_PREFIXES: List<String> = listOf("openrouter/auto")

/** Semantic aspect → OpenRouter `image_config.aspect_ratio`. */
val OPENROUTER_ASPECT_RATIOS: Map<String, String> = mapOf(
    "square" to "1:1", "landscape" to "16:9", "portrait" to "9:16"
)

/** Image API model entry — asal `_image_api_model` (knobs default "not supported"). */
data class OpenRouterImageApiModelMeta(
    val display: String,
    val strengths: String,
    val aspectRatios: List<String> = emptyList(),
    val resolutions: List<String> = emptyList(),
    val quality: List<String> = emptyList(),
    val background: List<String> = emptyList(),
    val outputFormat: List<String> = emptyList(),
    val compression: Boolean = false,
    val seed: Boolean = false,
    val maxN: Int = 1,
    val maxRefs: Int = 16
)

val OPENROUTER_GEMINI_RATIOS: List<String> = listOf(
    "1:1", "1:4", "1:8", "2:3", "3:2", "3:4", "4:1", "4:3", "4:5", "5:4", "8:1", "9:16", "16:9", "21:9"
)
val OPENROUTER_MAI_RATIOS: List<String> = listOf("1:1", "4:3", "3:4", "16:9", "9:16", "3:2", "2:3", "auto")
val OPENROUTER_KREA_RATIOS: List<String> =
    listOf("1:1", "4:3", "3:2", "16:9", "4:5", "2:3", "9:16")
val OPENROUTER_OPENAI_QUALITY: List<String> = listOf("auto", "low", "medium", "high")

/** Curated Image API models — asal `_IMAGE_API_MODELS`. */
val OPENROUTER_IMAGE_API_MODELS: Map<String, OpenRouterImageApiModelMeta> = mapOf(
    "google/gemini-3.1-flash-lite-image" to OpenRouterImageApiModelMeta(
        display = "Nano Banana 2 Lite (Gemini 3.1 Flash Lite Image)",
        strengths = "Cheap and fast; 14 exact aspect ratios; 14 reference images",
        aspectRatios = OPENROUTER_GEMINI_RATIOS, resolutions = listOf("1K"), maxN = 1, maxRefs = 14
    ),
    "google/gemini-3.1-flash-image" to OpenRouterImageApiModelMeta(
        display = "Nano Banana 2 (Gemini 3.1 Flash Image)",
        strengths = "Same ratios as Lite plus resolution control (512/1K/2K/4K)",
        aspectRatios = OPENROUTER_GEMINI_RATIOS, resolutions = listOf("512", "1K", "2K", "4K"), maxN = 1, maxRefs = 14
    ),
    "openai/gpt-image-2" to OpenRouterImageApiModelMeta(
        display = "OpenAI GPT Image 2",
        strengths = "Best editing fidelity; up to 16 references; strongest prompt adherence",
        aspectRatios = listOf("1:1", "3:2", "2:3", "4:3", "3:4", "16:9", "9:16", "21:9", "auto"),
        quality = OPENROUTER_OPENAI_QUALITY, background = listOf("auto", "opaque"),
        compression = true, maxN = 10, maxRefs = 16
    ),
    "openai/gpt-image-1-mini" to OpenRouterImageApiModelMeta(
        display = "OpenAI GPT Image 1 Mini",
        strengths = "The only model here with background=transparent (cut-out PNG)",
        aspectRatios = listOf("1:1", "3:2", "2:3", "auto"),
        quality = OPENROUTER_OPENAI_QUALITY, background = listOf("auto", "transparent", "opaque"),
        compression = true, maxN = 10, maxRefs = 16
    ),
    "microsoft/mai-image-2.5" to OpenRouterImageApiModelMeta(
        display = "Microsoft MAI-Image-2.5",
        strengths = "Standard ratios; a good second opinion next to Gemini",
        aspectRatios = OPENROUTER_MAI_RATIOS, maxN = 1, maxRefs = 1
    ),
    "microsoft/mai-image-2.5-pro" to OpenRouterImageApiModelMeta(
        display = "Microsoft MAI-Image-2.5 Pro",
        strengths = "Reach for it when gpt-image-2 misses the brief",
        aspectRatios = OPENROUTER_MAI_RATIOS, maxN = 1, maxRefs = 1
    ),
    "x-ai/grok-imagine-image-quality" to OpenRouterImageApiModelMeta(
        display = "Grok Imagine (Image Quality)",
        strengths = "Photoreal; widest exotic-ratio set (9:19.5, 20:9, 2:1 …); 1K/2K",
        aspectRatios = listOf(
            "1:1", "3:4", "4:3", "9:16", "16:9", "2:3", "3:2", "9:19.5", "19.5:9",
            "9:20", "20:9", "1:2", "2:1", "auto"
        ),
        resolutions = listOf("1K", "2K"), maxN = 1, maxRefs = 3
    ),
    "krea/krea-2-medium" to OpenRouterImageApiModelMeta(
        display = "Krea 2 Medium",
        strengths = "Realistic, expressive styles; deterministic via seed",
        aspectRatios = OPENROUTER_KREA_RATIOS, resolutions = listOf("1K"), seed = true, maxN = 1, maxRefs = 1
    ),
    "krea/krea-2-medium-turbo" to OpenRouterImageApiModelMeta(
        display = "Krea 2 Medium Turbo",
        strengths = "Cheapest here — bulk content, cards, thumbnails; seed support",
        aspectRatios = OPENROUTER_KREA_RATIOS, resolutions = listOf("1K"), seed = true, maxN = 1, maxRefs = 1
    ),
    "qwen/qwen-image-3-pro" to OpenRouterImageApiModelMeta(
        display = "Qwen Image 3 Pro",
        strengths = "Precise small text and detail rendering; n up to 6; 1K/2K; seed",
        aspectRatios = listOf(
            "1:1", "1:2", "1:4", "2:1", "2:3", "3:2", "3:4", "4:1", "4:3", "4:5", "5:4", "9:16", "16:9"
        ),
        resolutions = listOf("1K", "2K"), seed = true, maxN = 6, maxRefs = 4
    )
)

val OPENROUTER_UNKNOWN_IMAGE_API_MODEL: OpenRouterImageApiModelMeta =
    OpenRouterImageApiModelMeta(display = "", strengths = "", aspectRatios = emptyList(), maxN = 1, maxRefs = 16)

/** Saare exact ratios ka union — asal `_ENDPOINT_ASPECT_RATIOS`. */
val OPENROUTER_ENDPOINT_ASPECT_RATIOS: Set<String> = setOf(
    "1:1", "1:2", "1:4", "1:8", "2:1", "2:3", "3:2", "3:4", "4:1", "4:3", "4:5", "5:4",
    "8:1", "9:16", "16:9", "9:19.5", "19.5:9", "9:20", "20:9", "9:21", "21:9", "auto"
)

/** Semantic ratio → exact ratios, best first — asal `_ASPECT_PREFERENCES`. */
val OPENROUTER_ASPECT_PREFERENCES: Map<String, List<String>> = mapOf(
    "landscape" to listOf("16:9", "3:2", "4:3", "5:4", "21:9", "2:1", "19.5:9", "20:9", "4:1", "8:1"),
    "portrait" to listOf("9:16", "2:3", "3:4", "4:5", "9:21", "1:2", "9:19.5", "9:20", "1:4", "1:8"),
    "square" to listOf("1:1")
)

val OPENROUTER_IMAGE_API_FALLBACK_STATUSES: Set<Int> =
    setOf(402, 404, 408, 409, 425, 429, 500, 502, 503, 504)
val OPENROUTER_CHAT_ONLY_MODELS: Set<String> =
    setOf(OPENROUTER_IMAGE_DEFAULT_MODEL, OPENROUTER_IMAGE_FALLBACK_MODEL)
val OPENROUTER_MEDIA_TYPE_EXTENSIONS: Map<String, String> = mapOf(
    "image/png" to "png", "image/jpeg" to "jpg", "image/jpg" to "jpg",
    "image/webp" to "webp", "image/gif" to "gif", "image/svg+xml" to "svg"
)

/** Asal `_to_image_url_part` — URLs pass-through; local files base64 data URI (unreadable → null). */
fun openRouterToImageUrlPart(ref: String, filesRoot: File): String? {
    val trimmed = ref.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("data:")) {
        return trimmed
    }
    val file = resolveFilesRootFile(filesRoot, trimmed)
    if (!file.path.startsWith(filesRoot.canonicalFile.path)) return null
    return try {
        val raw = file.readBytes()
        val mime = when (file.extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/png"
        }
        "data:$mime;base64,${java.util.Base64.getEncoder().encodeToString(raw)}"
    } catch (e: Exception) {
        null
    }
}

/** Asal `_extract_images` — `choices[].message.images[].image_url.url`. */
fun openRouterExtractImages(payload: JsonObject): List<String> {
    val out = mutableListOf<String>()
    val choices = payload["choices"]?.jsonArray ?: return out
    for (choice in choices) {
        val images = choice.jsonObject["message"]?.jsonObject?.get("images")?.jsonArray ?: continue
        for (image in images) {
            val url = image.jsonObject["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            if (!url.isNullOrBlank()) out.add(url.trim())
        }
    }
    return out
}

/** Asal `_access_error_hint` — access-gated OpenAI image model ka hint. */
fun openRouterAccessErrorHint(display: String, modelId: String, envVar: String, status: Int, errMsg: String): String? {
    if (!modelId.startsWith("openai/")) return null
    val low = (errMsg ?: "").lowercase()
    val gated = status in setOf(402, 403, 404) || listOf(
        "no endpoints", "no allowed", "not a valid model", "data policy"
    ).any { it in low }
    if (!gated) return null
    return "$display can't reach image model '$modelId' ($status) — enable OpenAI image access " +
        "in your $display account, or set $envVar=$OPENROUTER_IMAGE_FALLBACK_MODEL."
}

/** Asal `_extract_image_api_error` — Image API galti ka ek-line sandesh. */
fun extractOpenRouterImageApiError(body: String, fallback: String): String {
    if (body.isBlank()) return fallback
    return try {
        val parsed = ImageGenJson.parseToJsonElement(body).jsonObject
        val error = parsed["error"]
        if (error is kotlinx.serialization.json.JsonPrimitive && error.contentOrNull?.isNotBlank() == true) {
            return error.content.trim()
        }
        val errorObj = error?.jsonObject ?: return ImageGenJson.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(), parsed
        ).take(300).ifBlank { fallback }
        val message = errorObj["message"]?.jsonPrimitive?.contentOrNull
        if (errorObj["name"]?.jsonPrimitive?.contentOrNull == "ZodError" && message != null) {
            try {
                val issues = ImageGenJson.parseToJsonElement(message).jsonArray
                val parts = issues.mapNotNull { issue ->
                    val obj = issue.jsonObject
                    val path = obj["path"]?.jsonArray
                        ?.joinToString(".") { it.jsonPrimitive.contentOrNull ?: "" }
                        ?.takeIf { it.isNotEmpty() } ?: "request"
                    val msg = obj["message"]?.jsonPrimitive?.contentOrNull ?: "invalid"
                    "$path: $msg"
                }
                parts.joinToString("; ").take(400).ifBlank { message.take(300) }
            } catch (e: Exception) {
                message.take(300)
            }
        } else if (!message.isNullOrBlank()) {
            message.trim().take(300)
        } else {
            ImageGenJson.encodeToString(
                kotlinx.serialization.json.JsonElement.serializer(), errorObj
            ).take(300)
        }
    } catch (e: Exception) {
        body.take(300).ifBlank { fallback }
    }
}

/** Asal `_pick_exact_aspect_ratio` — exact ratio ya null (omit). */
fun openRouterPickExactAspectRatio(
    semantic: String, meta: OpenRouterImageApiModelMeta, forced: String?, notes: MutableList<String>
): String? {
    val supported = meta.aspectRatios
    if (!forced.isNullOrBlank()) {
        val value = forced.trim()
        if ((supported.isNotEmpty() && value in supported) ||
            (supported.isEmpty() && value in OPENROUTER_ENDPOINT_ASPECT_RATIOS)
        ) {
            return value
        }
        notes.add(
            "requested aspect_ratio '$value' is unsupported by this model; " +
                "used the '$semantic' mapping instead"
        )
    }
    if (supported.isEmpty()) {
        notes.add(
            "model is not in this backend's catalog, so its aspect_ratio enum is " +
                "unknown; the field was omitted and '$semantic' was not applied"
        )
        return null
    }
    for (candidate in OPENROUTER_ASPECT_PREFERENCES[semantic] ?: emptyList()) {
        if (candidate in supported) return candidate
    }
    return if ("auto" in supported) "auto" else supported.first()
}

/** Asal `_coerce_int` — best-effort int (bool → null). */
fun openRouterCoerceInt(value: Any?): Int? {
    if (value is Boolean) return null
    if (value is Number) return value.toInt()
    if (value is String) return value.trim().toIntOrNull()
    return null
}

/** Asal `_model_slug` — filename-safe fragment. */
fun openRouterModelSlug(modelId: String): String =
    modelId.map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_' }.joinToString("")

/**
 * OpenRouter / Nous Portal image provider — asal `OpenRouterCompatImageProvider`.
 * Ek instance per backend; sirf runtime provider / config namespace / Image API
 * support alag hai.
 */
open class OpenRouterCompatImageProvider(
    protected val providerName: String,
    protected val displayName: String,
    protected val runtimeName: String,
    protected val configKey: String,
    protected val modelEnvVar: String,
    protected val setupSchemaMap: Map<String, Any?>?,
    protected val supportsImageApi: Boolean = false,
    protected val secrets: ImageGenSecrets,
    protected val config: ImageGenConfig,
    protected val http: ImageGenHttp,
    protected val store: ImageGenImageStore,
    protected val filesRoot: File,
    /** Chat profile ka base URL (Nous ke liye fallback) — production se milta hai. */
    protected val chatBaseUrl: String? = null
) : ImageGenProvider {
    override val providerId: String get() = providerName
    override val label: String get() = displayName

    private var liveModelsCache: Pair<List<Map<String, Any?>>, Long>? = null
    private var imageApiModelsCache: Pair<List<Map<String, Any?>>, Long>? = null
    private var imageApiCatalogCache: Pair<Long, Set<String>>? = null

    protected fun credentials(): Pair<String, String> {
        val apiKey = secrets.getKey(runtimeName)?.trim() ?: ""
        val baseUrl = config.string(configKey, "base_url")?.trim()?.trimEnd('/')
            ?: chatBaseUrl?.trim()?.trimEnd('/')
            ?: if (runtimeName == "openrouter") "https://openrouter.ai/api/v1" else ""
        return apiKey to baseUrl
    }

    override fun isAvailable(): Boolean {
        return try {
            credentials().first.isNotBlank()
        } catch (e: Exception) {
            false
        }
    }

    override fun capabilities(): Map<String, Any?> {
        var maxRefs = OPENROUTER_IMAGE_MAX_REFERENCE_IMAGES
        if (supportsImageApi) {
            val resolved = resolveModelChain()[0]
            OPENROUTER_IMAGE_API_MODELS[resolved]?.let { maxRefs = it.maxRefs }
        }
        return mapOf("modalities" to listOf("text", "image"), "max_reference_images" to maxRefs)
    }

    /** Asal `_image_api_setting` — kwarg → env → scoped config; blank = unset. */
    protected fun imageApiSetting(name: String, explicit: Any?): Any? {
        if (explicit != null && !(explicit is String && explicit.isBlank())) return explicit
        val value = config.section(configKey)[name]
        return if (value is String) value.trim().ifBlank { null } else value
    }

    private fun fetchCatalog(baseUrl: String, apiKey: String, path: String): List<Pair<String, JsonObject>> {
        val response = http.get(
            "$baseUrl$path",
            if (apiKey.isNotBlank()) mapOf("Authorization" to "Bearer $apiKey") else emptyMap(),
            timeoutMs = 10_000L
        )
        if (!response.isSuccess) throw IllegalStateException("HTTP ${response.status}")
        val out = mutableListOf<Pair<String, JsonObject>>()
        val data = response.jsonObject()?.get("data")?.jsonArray ?: return out
        for (entry in data) {
            val obj = entry.jsonObject
            val modelId = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()
            if (!modelId.isNullOrBlank()) out.add(modelId to obj)
        }
        return out
    }

    /** Asal `_fetch_catalog` — picker rows live catalog se. */
    private fun fetchCatalogRows(path: String, meta: Map<String, Map<String, String>>, generic: String, imageOutputOnly: Boolean): List<Map<String, Any?>> {
        val (apiKey, baseUrl) = credentials()
        val out = mutableListOf<Map<String, Any?>>()
        for ((modelId, entry) in fetchCatalog(baseUrl, apiKey, path)) {
            val arch = entry["architecture"]?.jsonObject
            if (imageOutputOnly) {
                if (OPENROUTER_EXCLUDED_MODEL_PREFIXES.any { modelId.startsWith(it) }) continue
                val outputModalities = arch?.get("output_modalities")?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                if ("image" !in outputModalities) continue
            }
            val known = meta[modelId] ?: emptyMap()
            out.add(
                mapOf(
                    "id" to modelId,
                    "display" to (known["display"] ?: entry["name"]?.jsonPrimitive?.contentOrNull ?: modelId),
                    "strengths" to (known["strengths"] ?: generic),
                    "input_modalities" to (arch?.get("input_modalities")?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList<String>())
                )
            )
        }
        return out
    }

    private fun cachedCatalog(attr: String, fetch: () -> List<Map<String, Any?>>): List<Map<String, Any?>> {
        val cached = if (attr == "image_api") imageApiModelsCache else liveModelsCache
        if (cached != null && System.currentTimeMillis() - cached.second < OPENROUTER_IMAGE_LIVE_CACHE_TTL_MS) {
            return cached.first
        }
        val models = try {
            fetch()
        } catch (e: Exception) {
            emptyList()
        }
        val entry = models to System.currentTimeMillis()
        if (attr == "image_api") imageApiModelsCache = entry else liveModelsCache = entry
        return models
    }

    private fun imageApiLiveModels(): List<Map<String, Any?>> = cachedCatalog("image_api") {
        fetchCatalogRows(
            "/images/models", OPENROUTER_IMAGE_API_MODELS.mapValues { mapOf("display" to it.value.display, "strengths" to it.value.strengths) },
            "Image API model (from live OpenRouter catalog)", imageOutputOnly = false
        )
    }

    private fun liveModels(): List<Map<String, Any?>> = cachedCatalog("live") {
        fetchCatalogRows(
            "/models", OPENROUTER_KNOWN_MODEL_META,
            "Image-output model (from live OpenRouter catalog)", imageOutputOnly = true
        )
    }

    override fun listModels(): List<Map<String, Any?>> {
        val merged = LinkedHashMap<String, Map<String, Any?>>()
        if (supportsImageApi) {
            for (entry in imageApiLiveModels()) merged[entry["id"] as String] = entry
        }
        for (entry in liveModels()) merged.putIfAbsent(entry["id"] as String, entry)
        if (merged.isNotEmpty()) {
            val priority = mapOf(
                OPENROUTER_IMAGE_DEFAULT_MODEL to 0, OPENROUTER_IMAGE_FALLBACK_MODEL to 1
            )
            return merged.values.sortedWith(
                compareBy({ priority[it["id"] as String] ?: 2 }, { it["id"] as String })
            )
        }
        val models = OPENROUTER_KNOWN_MODEL_META.map { (id, meta) ->
            mapOf("id" to id) + meta
        }.toMutableList()
        if (supportsImageApi) {
            for ((id, meta) in OPENROUTER_IMAGE_API_MODELS) {
                models.add(
                    mapOf(
                        "id" to id, "display" to meta.display,
                        "strengths" to "${meta.strengths} (Image API)"
                    )
                )
            }
        }
        return models
    }

    override fun defaultModel(): String? = OPENROUTER_IMAGE_DEFAULT_MODEL

    override fun getSetupSchema(): Map<String, Any?> = setupSchemaMap ?: emptyMap()

    /** Asal `_resolve_model_chain` — kwarg → env → config → default chain. */
    fun resolveModelChain(explicit: String? = null): List<String> {
        for (candidate in listOf(explicit)) {
            if (!candidate.isNullOrBlank()) return listOf(candidate.trim())
        }
        val cfg = config.topSection()
        val scoped = (cfg[configKey] as? Map<*, *>)?.get("model") as? String
        for (candidate in listOf(scoped, cfg["model"] as? String)) {
            if (!candidate.isNullOrBlank()) return listOf(candidate.trim())
        }
        return OPENROUTER_IMAGE_DEFAULT_CHAIN
    }

    private fun fetchImageApiCatalog(baseUrl: String, apiKey: String): Set<String> {
        val cached = imageApiCatalogCache
        if (cached != null && System.currentTimeMillis() - cached.first < OPENROUTER_IMAGE_CATALOG_TTL_MS) {
            return cached.second
        }
        val ids = try {
            fetchCatalog(baseUrl, apiKey, "/images/models").map { it.first }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
        imageApiCatalogCache = System.currentTimeMillis() to ids
        return ids
    }

    /** Asal `_select_surface` — "images" ya "chat". */
    fun selectSurface(modelId: String, baseUrl: String, apiKey: String): String {
        if (modelId.isBlank()) return "chat"
        val forced = imageApiSetting("surface", null)
        if (forced is String && forced.trim().lowercase() in setOf("images", "chat")) {
            return forced.trim().lowercase()
        }
        if (modelId in OPENROUTER_CHAT_ONLY_MODELS) return "chat"
        if (modelId in OPENROUTER_IMAGE_API_MODELS ||
            modelId in fetchImageApiCatalog(baseUrl, apiKey)
        ) {
            return "images"
        }
        return "chat"
    }

    /** Asal `_build_image_api_payload` — `(payload, notes)`. */
    fun buildImageApiPayload(
        modelId: String, prompt: String, semanticAspect: String,
        references: List<String>, kwargs: Map<String, Any?>
    ): Pair<JsonObject, List<String>> {
        val meta = OPENROUTER_IMAGE_API_MODELS[modelId] ?: OPENROUTER_UNKNOWN_IMAGE_API_MODEL
        val notes = mutableListOf<String>()
        val forcedRatio = imageApiSetting("aspect_ratio", kwargs["aspect_ratio_exact"]) as? String
        val ratio = openRouterPickExactAspectRatio(semanticAspect, meta, forcedRatio, notes)
        val mutablePayload = LinkedHashMap<String, Any?>()
        mutablePayload["model"] = modelId
        mutablePayload["prompt"] = prompt
        if (ratio != null) mutablePayload["aspect_ratio"] = ratio
        // Enum knobs.
        for ((enumName, metaKey) in listOf(
            "resolution" to "resolutions", "quality" to "quality",
            "background" to "background", "output_format" to "outputFormat"
        )) {
            val value = imageApiSetting(enumName, kwargs[enumName])
            if (value !is String || value.isBlank()) continue
            val allowed: List<String> = when (metaKey) {
                "resolutions" -> meta.resolutions
                "quality" -> meta.quality
                "background" -> meta.background
                "outputFormat" -> meta.outputFormat
                else -> emptyList()
            }
            if (allowed.isEmpty()) {
                notes.add("'$enumName' is not supported by this model; dropped")
                continue
            }
            if (value.trim() !in allowed) {
                notes.add("'$enumName=$value' is not valid for this model (accepts ${allowed.joinToString(", ")}); dropped")
                continue
            }
            mutablePayload[enumName] = value.trim()
        }
        // Integer knobs.
        for ((name, gate, clamp) in listOf(
            Triple("output_compression", "compression") { v: Int -> maxOf(0, minOf(100, v)) },
            Triple("seed", "seed") { v: Int -> v }
        )) {
            val value = openRouterCoerceInt(imageApiSetting(name, kwargs[name]))
            if (value == null) continue
            val allowed = if (gate == "compression") meta.compression else meta.seed
            if (allowed) mutablePayload[name] = clamp(value)
            else notes.add("'$name' is not supported by this model; dropped")
        }
        val count = openRouterCoerceInt(imageApiSetting("n", kwargs["n"]))
        if (count != null && count > 1) {
            if (count > meta.maxN) notes.add("'n=$count' exceeds this model's cap of ${meta.maxN}; clamped")
            mutablePayload["n"] = maxOf(1, minOf(count, meta.maxN))
        }
        if (references.isNotEmpty()) {
            val usable = references.take(meta.maxRefs)
            if (references.size > usable.size) {
                notes.add(
                    "${references.size} reference image(s) supplied but this model " +
                        "accepts ${meta.maxRefs}; extras dropped"
                )
            }
            if (usable.isNotEmpty()) {
                mutablePayload["input_references"] = usable.map { url ->
                    mapOf("type" to "image_url", "image_url" to mapOf("url" to url))
                }
            }
        }
        val jsonPayload = buildJsonObject {
            for ((k, v) in mutablePayload) put(k, anyToJson(v))
        }
        return jsonPayload to notes
    }

    private fun saveImageApiEntry(entry: JsonObject, prefix: String): String? {
        val b64 = entry["b64_json"]?.jsonPrimitive?.contentOrNull
        if (!b64.isNullOrBlank()) {
            val ext = OPENROUTER_MEDIA_TYPE_EXTENSIONS[
                entry["media_type"]?.jsonPrimitive?.contentOrNull
                    ?.substringBefore(";")?.trim()?.lowercase()
            ] ?: "png"
            return store.saveB64(b64, prefix = prefix, extension = ext).absolutePath
        }
        val url = entry["url"]?.jsonPrimitive?.contentOrNull
        if (!url.isNullOrBlank()) {
            return store.saveUrl(url.trim(), prefix = prefix, http = http).absolutePath
        }
        return null
    }

    private fun imageApiExtra(
        payload: JsonObject, saved: List<String>, usableRefs: List<String>,
        notes: List<String>, body: JsonObject
    ): Map<String, Any?> {
        val extra = LinkedHashMap<String, Any?>()
        extra["endpoint"] = "images/generations"
        extra["exact_aspect_ratio"] = payload["aspect_ratio"]?.jsonPrimitive?.contentOrNull
        for (key in listOf("resolution", "quality", "background", "output_format", "seed", "n")) {
            payload[key]?.let { extra[key] = jsonToAny(it) }
        }
        if (saved.size > 1) extra["additional_images"] = saved.drop(1)
        if (usableRefs.isNotEmpty()) {
            extra["reference_images_used"] = payload["input_references"]?.jsonArray?.size ?: 0
        }
        if (notes.isNotEmpty()) extra["notes"] = notes
        val usage = body["usage"]?.jsonObject
        usage?.get("cost")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.let { extra["cost_usd"] = it }
        usage?.get("total_tokens")?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let { extra["total_tokens"] = it }
        return extra
    }

    /** Asal `_generate_via_image_api` — ek Image API attempt; `_retryable` flag ke saath. */
    private fun generateViaImageApi(
        modelId: String, prompt: String, semanticAspect: String, references: List<String>,
        baseUrl: String, headers: Map<String, String>, kwargs: Map<String, Any?>
    ): ImageGenResult {
        val baseFail = ImageGenErrorFactory(providerName, semanticAspect, model = modelId, prompt = prompt)
        val usableRefs = mutableListOf<String>()
        val unreadable = mutableListOf<String>()
        for (ref in references) {
            val part = openRouterToImageUrlPart(ref, filesRoot)
            if (part != null) usableRefs.add(part) else unreadable.add(ref)
        }
        if (unreadable.isNotEmpty() && usableRefs.isEmpty()) {
            return baseFail.fail(
                "Could not read the reference image(s) requested for editing: " +
                    unreadable.joinToString(", ") + ". Refusing to silently fall back to text-to-image.",
                "io_error"
            )
        }
        val (payload, notes) = buildImageApiPayload(
            modelId = modelId, prompt = prompt, semanticAspect = semanticAspect,
            references = usableRefs, kwargs = kwargs
        )
        val allNotes = notes.toMutableList()
        if (unreadable.isNotEmpty()) {
            allNotes.add(0, "dropped unreadable reference image(s): ${unreadable.joinToString(", ")}")
        }
        var timeoutMs = OPENROUTER_IMAGE_REQUEST_TIMEOUT_MS
        val configured = imageApiSetting("timeout", kwargs["timeout"])
        try {
            val value = when (configured) {
                is Number -> configured.toDouble()
                is String -> configured.trim().toDoubleOrNull()
                else -> null
            }
            if (value != null) timeoutMs = maxOf(1000.0, value * 1000).toLong()
        } catch (e: Exception) {
            // Non-numeric timeout ignore karo.
        }
        val (body, failure) = http.postJsonOrFailure(
            "$baseUrl/images/generations", headers, payload,
            timeoutMs = timeoutMs, label = displayName,
            errorMessage = { resp -> extractOpenRouterImageApiError(resp.body, resp.body.take(300)) }
        )
        if (failure != null) {
            if (failure.kind != "http") {
                val retryable = failure.kind == "timeout"
                val result = baseFail.fail(failure.error, failure.errorType)
                return if (retryable) result.copyWithRetryable() else result
            }
            val status = failure.status
            val message = failure.message
            if (status in setOf(401, 403)) {
                return baseFail.fail("$displayName rejected the API key ($status): $message", "auth_error")
            }
            if (status == 404) {
                return baseFail.fail(
                    "Model '$modelId' does not exist on the OpenRouter Image API " +
                        "(its catalog is separate from chat-completions — check GET $baseUrl/images/models).",
                    "model_access"
                ).copyWithRetryable()
            }
            return baseFail.fail(failure.error, "api_error")
                .let { if (status in OPENROUTER_IMAGE_API_FALLBACK_STATUSES) it.copyWithRetryable() else it }
        }
        val entries = body?.get("data")?.jsonArray?.mapNotNull { it.jsonObject } ?: emptyList()
        if (entries.isEmpty()) {
            return baseFail.fail(
                "$displayName returned no image data for '$modelId'.", "empty_response"
            ).copyWithRetryable()
        }
        val prefix = "${providerName}_${openRouterModelSlug(modelId)}"
        val saved = try {
            entries.mapNotNull { saveImageApiEntry(it, prefix) }
        } catch (e: Exception) {
            return baseFail.fail("Could not save generated image: ${e.message}", "io_error")
        }
        if (saved.isEmpty()) {
            return baseFail.fail("$displayName response carried neither b64_json nor url.", "empty_response")
        }
        return ImageGenResult.Success(
            image = saved[0], model = modelId, prompt = prompt, aspectRatio = semanticAspect,
            provider = providerName, modality = if (usableRefs.isNotEmpty()) "image" else "text",
            extra = imageApiExtra(payload, saved, usableRefs, allNotes, body!!)
        )
    }

    /** Asal `_generate_via_chat` — ek `/chat/completions` attempt: `(result, retry_reason)`. */
    private fun generateViaChat(
        modelId: String, prompt: String, aspect: String, content: List<JsonObject>,
        baseUrl: String, headers: Map<String, String>
    ): Pair<ImageGenResult, String?> {
        val fail = ImageGenErrorFactory(providerName, aspect, model = modelId, prompt = prompt)
        val payload = buildJsonObject {
            put("model", modelId)
            putJsonArray("modalities") { add(JsonPrimitive("image")); add(JsonPrimitive("text")) }
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") { for (c in content) add(c) }
                })
            }
            put("image_config", buildJsonObject {
                put("aspect_ratio", OPENROUTER_ASPECT_RATIOS[aspect] ?: "1:1")
            })
        }
        val (result, failure) = http.postJsonOrFailure(
            "$baseUrl/chat/completions", headers, payload,
            timeoutMs = OPENROUTER_IMAGE_REQUEST_TIMEOUT_MS, label = displayName
        )
        if (failure != null) {
            if (failure.kind != "http") {
                val reason = if (failure.kind == "timeout") "timed out" else null
                return fail.fail(failure.error, failure.errorType) to reason
            }
            val status = failure.status
            val message = failure.message
            val hint = openRouterAccessErrorHint(displayName, modelId, modelEnvVar, status, message)
            if (hint != null) return fail.fail(hint, "model_access") to "unavailable"
            return fail.fail(failure.error, "api_error") to null
        }
        val images = openRouterExtractImages(result!!)
        if (images.isEmpty()) {
            return fail.fail(
                "$displayName returned no image. Ensure the model '$modelId' supports image output.",
                "empty_response"
            ) to "returned no image"
        }
        val first = images[0]
        val savedPath = try {
            if (first.startsWith("data:")) {
                val b64 = if ("," in first) first.substringAfter(",", "") else ""
                store.saveB64(b64, prefix = "${providerName}_gen").absolutePath
            } else {
                store.saveUrl(first, prefix = "${providerName}_gen", http = http).absolutePath
            }
        } catch (e: Exception) {
            return fail.fail("Could not save generated image: ${e.message}", "io_error") to null
        }
        return ImageGenResult.Success(
            image = savedPath, model = modelId, prompt = prompt, aspectRatio = aspect,
            provider = providerName
        ) to null
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        val fail = ImageGenErrorFactory(providerName, aspect)
        val (apiKey, baseUrl) = try {
            credentials()
        } catch (e: Exception) {
            return fail.fail("Could not resolve $displayName credentials: ${e.message}", "missing_api_key")
        }
        if (apiKey.isBlank() || baseUrl.isBlank()) {
            return fail.fail(
                "No $displayName credentials found. Configure $displayName in `hermes tools` → Image Generation.",
                "missing_api_key"
            )
        }
        val modelChain = resolveModelChain(request.model)
        val references = mutableListOf<String>()
        (request.kwargs["reference_images"] as? List<*>)?.filterIsInstance<String>()?.let { references.addAll(it) }
        if (!request.imageUrl.isNullOrBlank()) references.add(request.imageUrl.trim())
        request.referenceImageUrls?.let { references.addAll(it) }
        val content = mutableListOf<JsonObject>()
        content.add(buildJsonObject {
            put("type", "text")
            put("text", prompt)
        })
        for (ref in references.take(OPENROUTER_IMAGE_MAX_REFERENCE_IMAGES)) {
            val part = openRouterToImageUrlPart(ref, filesRoot)
            if (part != null) {
                content.add(buildJsonObject {
                    put("type", "image_url")
                    put("image_url", buildJsonObject { put("url", part) })
                })
            }
        }
        val headers = mapOf(
            "Authorization" to "Bearer $apiKey",
            "Content-Type" to "application/json",
            "HTTP-Referer" to "https://github.com/NousResearch/hermes-agent",
            "X-Title" to "Hermes Agent"
        )
        var lastError: ImageGenResult? = null
        for ((i, modelId) in modelChain.withIndex()) {
            val surface = if (supportsImageApi) selectSurface(modelId, baseUrl, apiKey) else "chat"
            val outcome: ImageGenResult
            val reason: String?
            if (surface == "images") {
                outcome = generateViaImageApi(
                    modelId = modelId, prompt = prompt, semanticAspect = aspect,
                    references = references, baseUrl = baseUrl, headers = headers, kwargs = request.kwargs
                )
                reason = if (outcome is ImageGenResult.Failure && outcome.isRetryable()) {
                    "failed on the image API"
                } else null
                val cleanOutcome = if (outcome is ImageGenResult.Failure) outcome.withoutRetryable() else outcome
                if (cleanOutcome is ImageGenResult.Success || reason == null || i == modelChain.size - 1) {
                    return cleanOutcome
                }
                lastError = cleanOutcome
            } else {
                val (result, r) = generateViaChat(
                    modelId = modelId, prompt = prompt, aspect = aspect, content = content,
                    baseUrl = baseUrl, headers = headers
                )
                outcome = result
                reason = r
                if (outcome is ImageGenResult.Success || reason == null || i == modelChain.size - 1) {
                    return outcome
                }
                lastError = outcome
            }
        }
        return lastError ?: ImageGenResult.Failure(
            error = "$displayName image generation failed after trying all candidate models.",
            errorType = "api_error", provider = providerName,
            model = modelChain.lastOrNull() ?: "", prompt = prompt, aspectRatio = aspect
        )
    }
}

/** Retryable flag — Image API chain retry ke liye (asal `_retryable` private key). */
private fun ImageGenResult.Failure.copyWithRetryable(): ImageGenResult.Failure =
    copy(errorType = "$errorType\u0000retryable")

private fun ImageGenResult.Failure.withoutRetryable(): ImageGenResult.Failure =
    copy(errorType = errorType.removeSuffix("\u0000retryable"))

private fun ImageGenResult.Failure.isRetryable(): Boolean = errorType.endsWith("\u0000retryable")

/** OpenRouter + Nous providers banao — asal `_build_providers`. */
fun buildOpenRouterImageProviders(
    secrets: ImageGenSecrets,
    config: ImageGenConfig,
    http: ImageGenHttp,
    store: ImageGenImageStore,
    filesRoot: File,
    chatBaseUrls: Map<String, String> = emptyMap()
): List<OpenRouterCompatImageProvider> = listOf(
    OpenRouterCompatImageProvider(
        providerName = "openrouter", displayName = "OpenRouter", runtimeName = "openrouter",
        configKey = "openrouter", modelEnvVar = "OPENROUTER_IMAGE_MODEL", supportsImageApi = true,
        setupSchemaMap = mapOf(
            "name" to "OpenRouter (image)",
            "badge" to "paid",
            "tag" to "Gemini Flash Image, gpt-image-2, Krea 2, Qwen Image 3 & more via OpenRouter; uses OPENROUTER_API_KEY",
            "env_vars" to listOf(
                mapOf("key" to "OPENROUTER_API_KEY", "prompt" to "OpenRouter API key", "url" to "https://openrouter.ai/keys")
            )
        ),
        secrets = secrets, config = config, http = http, store = store, filesRoot = filesRoot,
        chatBaseUrl = chatBaseUrls["openrouter"]
    ),
    OpenRouterCompatImageProvider(
        providerName = "nous", displayName = "Nous Portal", runtimeName = "nous",
        configKey = "nous", modelEnvVar = "NOUS_IMAGE_MODEL", supportsImageApi = false,
        setupSchemaMap = null,
        secrets = secrets, config = config, http = http, store = store, filesRoot = filesRoot,
        chatBaseUrl = chatBaseUrls["nous"]
    )
)
