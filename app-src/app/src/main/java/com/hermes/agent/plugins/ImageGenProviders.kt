package com.hermes.agent.plugins

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
import java.net.URL
import java.util.Base64
import java.util.UUID

/**
 * Image generation providers — PARITY_LIST §12 (8 providers, `plugins/image_gen/`).
 *
 * Is file me 5 direct-HTTP providers hain (OpenAI, Meta-AI, DeepInfra,
 * xAI, OpenAI-Codex); Krea (`ImageGenKrea.kt`), OpenRouter + Nous
 * (`ImageGenOpenRouter.kt`) aur FAL (`FalImageGen.kt` + `FalImageCatalog.kt`)
 * alag files me hain. Contract + shared helpers `ImageGenContract.kt` me.
 *
 * Har provider ka wahi HTTP contract hai jo asal Python plugin ka hai
 * (endpoint + auth + request + natija-aakaar); badlav `ImageGenContract.kt`
 * ke header me likhe hain. Key/config kabhi code me nahi — `ImageGenSecrets`
 * (Keystore slots) aur `ImageGenConfig` (`image_gen.*`) se aate hain.
 */

// ---------------------------------------------------------------------------
// Shared helpers (asal `plugins/image_gen/openai/__init__.py::_load_image_bytes`
// + `tools/url_safety.py` ka halka roop).
// ---------------------------------------------------------------------------

/** Private/localhost host — asal SSRF niyam ka halka roop (WebTools jaisa). */
fun imageGenIsPrivateHost(host: String): Boolean {
    val h = host.lowercase()
    return h == "localhost" || h.endsWith(".localhost") || h == "0.0.0.0" ||
        h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("172.16.") ||
        h.startsWith("172.17.") || h.startsWith("172.18.") || h.startsWith("172.19.") ||
        h.startsWith("172.2") && h.split(".").getOrNull(1)?.toIntOrNull() in 16..31 ||
        h.startsWith("127.") || h == "::1" || h == "[::1]"
}

/** URL SSRF-safe hai ya nahi (http/https + public host). */
fun imageGenIsSafeUrl(url: String): Boolean {
    return try {
        val parsed = URL(url)
        (parsed.protocol == "http" || parsed.protocol == "https") &&
            !imageGenIsPrivateHost(parsed.host)
    } catch (e: Exception) {
        false
    }
}

/**
 * `filesRoot` ke andar local file — absolute path bhi chalta hai.
 * Unix par `File(parent, absoluteChild)` parent+child jod deta hai
 * (galat path ban jata hai), isliye absolute pehle alag karo.
 * Sandbox check (`filesRoot` ke andar) caller karta hai.
 */
fun resolveFilesRootFile(filesRoot: File, ref: String): File =
    if (File(ref).isAbsolute) File(ref).canonicalFile else File(filesRoot, ref).canonicalFile

/**
 * Asal `_load_image_bytes` — URL / data URI / local path se `(bytes, filename)`.
 * Local path sirf `filesRoot` ke andar allowed hai (sandbox; asal
 * `raise_if_read_blocked` ka Android roop).
 */
fun loadImageRefBytes(ref: String, filesRoot: File, http: ImageGenHttp): Pair<ByteArray, String> {
    val trimmed = ref.trim()
    val lower = trimmed.lowercase()
    if (lower.startsWith("http://") || lower.startsWith("https://")) {
        if (!imageGenIsSafeUrl(trimmed)) {
            throw IllegalArgumentException("Image reference URL failed the SSRF safety check: $trimmed")
        }
        val (status, bytes, _) = http.getBytes(trimmed, timeoutMs = 60_000L)
        if (status !in 200..299 || bytes == null) {
            throw IllegalArgumentException("Image reference URL download nahi hui: HTTP $status")
        }
        val name = trimmed.substringBefore("?").substringAfterLast("/").takeIf { it.isNotBlank() } ?: "image.png"
        return bytes to name
    }
    if (lower.startsWith("data:")) {
        val header = trimmed.substringBefore(",")
        val b64 = trimmed.substringAfter(",", "")
        val ext = (if ("image/" in header) header.split("image/", limit = 2)[1].split(";", limit = 2)[0] else "")
            .ifBlank { "png" }
        return Base64.getDecoder().decode(b64) to "image.$ext"
    }
    val file = resolveFilesRootFile(filesRoot, trimmed)
    if (!file.path.startsWith(filesRoot.canonicalFile.path)) {
        throw IllegalArgumentException("Image reference path sandbox ke bahar hai: $trimmed")
    }
    if (!file.isFile) throw IllegalArgumentException("Image input path does not exist or is not a file: $trimmed")
    return file.readBytes() to (file.name.ifBlank { "image.png" })
}

/** Data URI se MIME + bytes (Codex/xAI edit inputs ke liye). */
fun decodeDataUri(value: String): Pair<String, ByteArray> {
    val header = value.substringBefore(",")
    val b64 = value.substringAfter(",", "")
    val mime = header.substringAfter("data:", "").substringBefore(";", "")
    return mime to Base64.getDecoder().decode(b64)
}

// ---------------------------------------------------------------------------
// OpenAI — `plugins/image_gen/openai/__init__.py`
// ---------------------------------------------------------------------------

/** OpenAI catalog — gpt-image-2 tiers + gpt-image-2.5 Flare/Sunburst × qualities. */
fun openAiImageGenModels(): Map<String, Map<String, Any?>> {
    val models = LinkedHashMap<String, Map<String, Any?>>()
    for ((key, meta) in GPT_IMAGE_2_TIERS) {
        models[key] = meta + mapOf("api_model" to GPT_IMAGE_2_API_MODEL)
    }
    for ((model, displayName, speed, strengths) in listOf(
        listOf("gpt-image-2.5-flare", "Flare", "Fast", "Everyday image generation and editing"),
        listOf("gpt-image-2.5-sunburst", "Sunburst", "Slower", "Precision generation and editing")
    )) {
        for (quality in listOf("auto", "low", "medium", "high", "xhigh", "max")) {
            val id = if (quality == "auto") model else "$model-$quality"
            models[id] = mapOf(
                "display" to "GPT Image 2.5 $displayName (${quality.replaceFirstChar { it.uppercase() }})",
                "speed" to speed,
                "strengths" to strengths,
                "api_model" to model,
                "quality" to quality
            )
        }
    }
    return models
}

/**
 * OpenAI `images.generate` / `images.edit` backend.
 *
 * Selection: `model` kwarg → `OPENAI_IMAGE_MODEL` (Android par nahi —
 * config hi srot hai) → `image_gen.openai.model` → `image_gen.model` →
 * `gpt-image-2-medium`; catalog se bahar ki id verbatim jati hai
 * (passthrough, koi `quality` nahi). Endpoint: `image_gen.openai.base_url`
 * → chat profile ka base URL → `https://api.openai.com/v1`; key: Keystore
 * slot `openai`. gpt-image-2 `response_format` REJECT karta hai — bhejte hi nahi.
 */
class OpenAiImageGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: ImageGenHttp,
    private val store: ImageGenImageStore,
    private val filesRoot: File,
    private val chatBaseUrl: String? = null
) : StaticImageGenProvider(
    providerId = "openai",
    label = "OpenAI",
    models = openAiImageGenModels(),
    defaultModelId = GPT_IMAGE_2_DEFAULT,
    price = "varies",
    setup = apiKeySetupSchema(
        name = "OpenAI", badge = "paid",
        tag = "GPT Image 2 / 2.5 Flare / 2.5 Sunburst — text-to-image & image editing",
        key = "OPENAI_API_KEY", prompt = "OpenAI API key", url = "https://platform.openai.com/api-keys"
    )
) {
    override fun isAvailable(): Boolean = !secrets.getKey("openai").isNullOrBlank()

    override fun capabilities(): Map<String, Any?> =
        mapOf("modalities" to listOf("text", "image"), "max_reference_images" to 16)

    private fun resolveEndpoint(): Pair<String, String> {
        val cfg = config.section("openai")
        val baseUrl = (cfg["base_url"] as? String)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: chatBaseUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: "https://api.openai.com/v1"
        val apiKey = secrets.getKey("openai")?.trim() ?: ""
        return baseUrl to apiKey
    }

    private fun resolveModel(explicit: String?): Pair<String, Map<String, Any?>> {
        val cfg = config.topSection()
        return resolveStaticModel(
            models, GPT_IMAGE_2_DEFAULT, envVar = "OPENAI_IMAGE_MODEL", configKey = "openai",
            explicit = explicit, config = cfg, passthrough = true
        )
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        if (prompt.isEmpty()) return ImageGenErrorFactory("openai", aspect).promptRequired()
        val (baseUrl, apiKey) = resolveEndpoint()
        if (apiKey.isBlank()) {
            return ImageGenErrorFactory("openai", aspect).fail(
                "OPENAI_API_KEY not set. Run `hermes tools` → Image Generation → OpenAI to configure, " +
                    "or `hermes setup` to add the key.",
                "auth_required"
            )
        }
        val (tierId, meta) = resolveModel(request.model)
        val size = sizeFor(aspect)
        val sources = collectSourceImages(request.imageUrl, request.referenceImageUrls, limit = 16)
        val isEdit = sources.isNotEmpty()
        val fail = ImageGenErrorFactory("openai", aspect, model = tierId, prompt = prompt)
        val apiModel = (meta["api_model"] as? String) ?: GPT_IMAGE_2_API_MODEL
        val quality = meta["quality"] as? String

        val headers = mapOf("Authorization" to "Bearer $apiKey")
        val dataObj: JsonObject = try {
            if (isEdit) {
                val files = sources.map { ref ->
                    val (bytes, name) = try {
                        loadImageRefBytes(ref, filesRoot, http)
                    } catch (e: Exception) {
                        return fail.fail("Could not load source image for editing: ${e.message}", "io_error")
                    }
                    Triple("image", bytes, name)
                }
                val fields = LinkedHashMap<String, String>()
                fields["model"] = apiModel
                fields["prompt"] = prompt
                fields["size"] = size
                fields["n"] = "1"
                if (quality != null) fields["quality"] = quality
                val response = http.postMultipart("$baseUrl/images/edits", headers, fields, files, readTimeoutMs = 300_000L)
                if (!response.isSuccess) {
                    val message = response.jsonObject()?.get("error")?.jsonObject
                        ?.get("message")?.jsonPrimitive?.contentOrNull ?: response.body.take(300)
                    return fail.fail("OpenAI image editing failed: $message", "api_error")
                }
                response.jsonObject() ?: return fail.fail("OpenAI returned invalid JSON", "invalid_response")
            } else {
                val body = buildJsonObject {
                    put("model", apiModel)
                    put("prompt", prompt)
                    put("size", size)
                    put("n", 1)
                    if (quality != null) put("quality", quality)
                }
                val (parsed, failure) = http.postJsonOrFailure(
                    "$baseUrl/images/generations", headers, body,
                    timeoutMs = 300_000L, label = "OpenAI"
                )
                if (failure != null) return fail.fail(failure.error, failure.errorType)
                parsed ?: return fail.fail("OpenAI returned no image data", "empty_response")
            }
        } catch (e: Exception) {
            return fail.fail("OpenAI image ${if (isEdit) "editing" else "generation"} failed: ${e.message}", "api_error")
        }
        val data = dataObj["data"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: return fail.fail("OpenAI returned no image data", "empty_response")
        val imageRef: String?
        val err = materializeImage(
            data["b64_json"]?.jsonPrimitive?.contentOrNull,
            data["url"]?.jsonPrimitive?.contentOrNull,
            prefix = "openai_$tierId", label = "OpenAI", provider = "openai",
            model = tierId, prompt = prompt, aspect = aspect, store = store, http = http
        ).also { imageRef = it.first }
        if (err.second != null) return err.second!!
        val extra = LinkedHashMap<String, Any?>()
        extra["size"] = size
        extra["quality"] = quality
        data["revised_prompt"]?.jsonPrimitive?.contentOrNull?.let { extra["revised_prompt"] = it }
        return ImageGenResult.Success(
            image = imageRef!!, model = tierId, prompt = prompt, aspectRatio = aspect,
            provider = "openai", modality = if (isEdit) "image" else "text", extra = extra
        )
    }
}

// ---------------------------------------------------------------------------
// Meta-AI — `plugins/image_gen/meta-ai/__init__.py`
// ---------------------------------------------------------------------------

val META_IMAGE_GEN_MODELS: Map<String, Map<String, Any?>> = mapOf(
    "muse-image-1.0" to mapOf(
        "display" to "Muse Image 1.0",
        "speed" to "~10s",
        "strengths" to "Meta Model API image generation",
        "price" to "\$0.01/image"
    )
)
const val META_IMAGE_GEN_DEFAULT_MODEL: String = "muse-image-1.0"
const val META_IMAGE_GEN_DEFAULT_BASE_URL: String = "https://api.meta.ai/v1"

/** Asal `API_KEY_ENVS` — key priority (Kotlin me Keystore slot `meta-ai`). */
val META_IMAGE_GEN_API_KEY_ENVS: List<String> =
    listOf("MODEL_API_KEY", "META_API_KEY", "META_MODEL_API_KEY")

/**
 * Meta Model API (`muse-image`) — OpenAI-compatible wire, base URL
 * `https://api.meta.ai/v1`. Key slots priority: `meta-ai` (META_MODEL_API_KEY).
 * Text-to-image only; output base64 WebP → image cache.
 */
class MetaAiImageGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: ImageGenHttp,
    private val store: ImageGenImageStore
) : StaticImageGenProvider(
    providerId = "meta-ai",
    label = "Meta Model API",
    models = META_IMAGE_GEN_MODELS,
    defaultModelId = META_IMAGE_GEN_DEFAULT_MODEL,
    setup = apiKeySetupSchema(
        name = "Meta Model API", badge = "paid",
        tag = "Muse Image via Meta Model API (api.meta.ai)",
        key = "META_MODEL_API_KEY", prompt = "Meta Model API key (LLM|... token)", url = "https://api.meta.ai"
    )
) {
    override fun isAvailable(): Boolean = !secrets.getKey("meta-ai").isNullOrBlank()

    override fun capabilities(): Map<String, Any?> =
        mapOf("modalities" to listOf("text"), "max_reference_images" to 0)

    private fun resolveBaseUrl(): String {
        val cfg = config.section("meta-ai")
        return (cfg["base_url"] as? String)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: META_IMAGE_GEN_DEFAULT_BASE_URL
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        if (prompt.isEmpty()) return ImageGenErrorFactory("meta-ai", aspect).promptRequired()
        val apiKey = secrets.getKey("meta-ai")?.trim() ?: ""
        if (apiKey.isBlank()) {
            return ImageGenErrorFactory("meta-ai", aspect).fail(
                "META_MODEL_API_KEY not set. Run `hermes tools` -> Image Generation -> Meta Model API to configure.",
                "auth_required"
            )
        }
        val (modelId, _) = resolveStaticModel(
            META_IMAGE_GEN_MODELS, META_IMAGE_GEN_DEFAULT_MODEL,
            envVar = "META_IMAGE_MODEL", configKey = "meta-ai",
            explicit = request.model, config = config.topSection()
        )
        val size = sizeFor(aspect)
        val fail = ImageGenErrorFactory("meta-ai", aspect, model = modelId, prompt = prompt)
        val body = buildJsonObject {
            put("model", modelId)
            put("prompt", prompt)
            put("size", size)
            put("n", 1)
        }
        val (parsed, failure) = http.postJsonOrFailure(
            "${resolveBaseUrl()}/images/generations",
            mapOf("Authorization" to "Bearer $apiKey"), body,
            timeoutMs = 300_000L, label = "Meta"
        )
        if (failure != null) return fail.fail(failure.error, failure.errorType)
        val first = parsed?.get("data")?.jsonArray?.firstOrNull()?.jsonObject
            ?: return fail.fail("Meta response contained no image data", "empty_response")
        val imageRef: String = try {
            val b64 = first["b64_json"]?.jsonPrimitive?.contentOrNull
            val url = first["url"]?.jsonPrimitive?.contentOrNull
            when {
                !b64.isNullOrBlank() -> store.saveB64(b64, prefix = "meta", extension = "webp").absolutePath
                !url.isNullOrBlank() -> store.saveUrl(url, prefix = "meta", http = http).absolutePath
                else -> return fail.fail("Meta response contained neither b64_json nor URL", "empty_response")
            }
        } catch (e: Exception) {
            return fail.fail("Failed to save Meta image: ${e.message}", "io_error")
        }
        val extra = LinkedHashMap<String, Any?>()
        extra["size"] = size
        first["revised_prompt"]?.jsonPrimitive?.contentOrNull?.let { extra["revised_prompt"] = it }
        return ImageGenResult.Success(
            image = imageRef, model = modelId, prompt = prompt, aspectRatio = aspect,
            provider = "meta-ai", modality = "text", extra = extra
        )
    }
}

// ---------------------------------------------------------------------------
// DeepInfra — `plugins/image_gen/deepinfra/__init__.py`
// ---------------------------------------------------------------------------

/** Asal `_format_catalog_row` — picker row ek catalog item se. */fun formatDeepInfraCatalogRow(item: Map<String, Any?>): Map<String, Any?> {
    val mid = (item["id"] as? String) ?: ""
    val metadata = (item["metadata"] as? Map<*, *>)?.entries
        ?.associate { it.key.toString() to it.value } ?: emptyMap()
    val row = LinkedHashMap<String, Any?>()
    row["id"] = mid
    row["display"] = mid.substringAfter("/", mid)
    row["strengths"] = (metadata["description"] as? String) ?: ""
    val pricing = metadata["pricing"] as? Map<*, *>
    val perImage = pricing?.get("per_image_unit") as? Number
    if (perImage != null) {
        row["price"] = "\$${"%.4f".format(perImage.toDouble())}/image"
    }
    for (key in listOf("default_width", "default_height", "default_iterations")) {
        if (metadata[key] != null) row[key] = metadata[key]
    }
    return row
}

/** Asal `_resolve_model` — env > config > first live result, else None. */
fun resolveDeepInfraModel(
    catalog: List<Map<String, Any?>>,
    cfg: Map<String, Any?>,
    envOverride: String? = null
): String? {
    val env = envOverride?.trim()?.takeIf { it.isNotEmpty() }
    if (env != null) return env
    val cfgModel = (cfg["model"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    if (cfgModel != null) return cfgModel
    val first = catalog.firstOrNull()?.get("id") as? String
    return first?.takeIf { it.isNotEmpty() }
}

/**
 * DeepInfra `images.generations` backend (FLUX, Qwen-Image, …) — OpenAI-compatible
 * `/v1/openai/images/generations`. Catalog live hai (`image-gen`-tagged models
 * `GET {base}/models?filter=true&sort_by=hermes` se); model: env → config →
 * pehla live model; sab na ho toh `no_model_available` galti (guess nahi).
 * Text-to-image only.
 */
class DeepInfraImageGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: ImageGenHttp,
    private val store: ImageGenImageStore
) : StaticImageGenProvider(
    providerId = "deepinfra",
    label = "DeepInfra",
    setup = apiKeySetupSchema(
        name = "DeepInfra", badge = "paid",
        tag = "FLUX, Qwen-Image, … — live catalog from api.deepinfra.com",
        key = "DEEPINFRA_API_KEY", prompt = "DeepInfra API key", url = "https://deepinfra.com/dash/api_keys"
    )
) {
    override fun isAvailable(): Boolean = !secrets.getKey("deepinfra").isNullOrBlank()

    override fun capabilities(): Map<String, Any?> =
        mapOf("modalities" to listOf("text"), "max_reference_images" to 0)

    /** Live catalog (`image-gen` tag) — fail par khaali list. */
    fun liveModels(): List<Map<String, Any?>> {
        val apiKey = secrets.getKey("deepinfra")?.trim() ?: ""
        val base = deepInfraBaseUrl()
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = "Hermes-Agent/1.0"
        if (apiKey.isNotBlank()) headers["Authorization"] = "Bearer $apiKey"
        val response = try {
            http.get("$base/models?filter=true&sort_by=hermes", headers, timeoutMs = 10_000L)
        } catch (e: Exception) {
            return emptyList()
        }
        if (!response.isSuccess) return emptyList()
        val items = response.jsonObject()?.get("data")?.jsonArray ?: return emptyList()
        val matched = mutableListOf<Map<String, Any?>>()
        for (entry in items) {
            val obj = entry.jsonObject
            val mid = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
            val metadata = obj["metadata"]?.jsonObject ?: continue
            val tags = metadata["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            if ("image-gen" in tags) {
                matched.add(
                    mapOf(
                        "id" to mid,
                        "metadata" to metadata.entries.associate { it.key to jsonToAny(it.value) }
                    )
                )
            }
        }
        return matched
    }

    private fun deepInfraBaseUrl(): String {
        val cfg = config.section("deepinfra")
        return (cfg["base_url"] as? String)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: "https://api.deepinfra.com/v1/openai"
    }

    override fun listModels(): List<Map<String, Any?>> =
        liveModels().map { formatDeepInfraCatalogRow(it) }

    override fun defaultModel(): String? = listModels().firstOrNull()?.get("id") as? String

    private fun resolveModel(catalog: List<Map<String, Any?>>): String? {
        val cfg = config.section("deepinfra")
        return resolveDeepInfraModel(catalog, cfg)
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        val fail = ImageGenErrorFactory("deepinfra", aspect)
        if (!request.imageUrl.isNullOrBlank() || !request.referenceImageUrls.isNullOrEmpty()) {
            return fail.fail(
                "DeepInfra image generation is text-to-image only in this backend; " +
                    "image_url and reference_image_urls are unsupported.",
                "modality_unsupported", prompt = prompt
            )
        }
        if (prompt.isEmpty()) return ImageGenErrorFactory("deepinfra", aspect).promptRequired()
        val apiKey = secrets.getKey("deepinfra")?.trim() ?: ""
        if (apiKey.isBlank()) {
            return fail.fail(
                "DEEPINFRA_API_KEY not set. Run `hermes tools` → Image Generation → DeepInfra " +
                    "to configure, or `hermes setup` to add the key.",
                "auth_required"
            )
        }
        val modelId = resolveModel(liveModels())
            ?: return fail.fail(
                "No DeepInfra image-gen model available. Pin one in config.yaml under " +
                    "image_gen.deepinfra.model, set DEEPINFRA_IMAGE_MODEL, or check connectivity " +
                    "to api.deepinfra.com so the live catalog can be fetched.",
                "no_model_available", prompt = prompt
            )
        val size = sizeFor(aspect)
        val failWithModel = ImageGenErrorFactory("deepinfra", aspect, model = modelId, prompt = prompt)
        val body = buildJsonObject {
            put("model", modelId)
            put("prompt", prompt)
            put("size", size)
            put("n", 1)
        }
        val (parsed, failure) = http.postJsonOrFailure(
            "${deepInfraBaseUrl()}/images/generations",
            mapOf("Authorization" to "Bearer $apiKey"), body,
            timeoutMs = 300_000L, label = "DeepInfra"
        )
        if (failure != null) return failWithModel.fail(failure.error, failure.errorType)
        val first = parsed?.get("data")?.jsonArray?.firstOrNull()?.jsonObject
            ?: return failWithModel.fail("DeepInfra returned no image data", "empty_response")
        val prefix = "deepinfra_" + modelId.substringAfter("/", modelId).replace(":", "_")
        val (imageRef, err) = materializeImage(
            first["b64_json"]?.jsonPrimitive?.contentOrNull,
            first["url"]?.jsonPrimitive?.contentOrNull,
            prefix = prefix, label = "DeepInfra", provider = "deepinfra",
            model = modelId, prompt = prompt, aspect = aspect, store = store, http = http
        )
        if (err != null) return err
        return ImageGenResult.Success(
            image = imageRef!!, model = modelId, prompt = prompt, aspectRatio = aspect,
            provider = "deepinfra", extra = mapOf("size" to size)
        )
    }
}

/** JsonElement → plain Any? (catalog metadata ke liye). */
fun jsonToAny(element: JsonElement): Any? = when (element) {
    is JsonObject -> element.entries.associate { it.key to jsonToAny(it.value) }
    is JsonArray -> element.map { jsonToAny(it) }
    is JsonPrimitive -> when {
        element.contentOrNull == null -> null
        element.isString -> element.content
        else -> element.content.toBooleanStrictOrNull()
            ?: element.content.toLongOrNull()
            ?: element.content.toDoubleOrNull()
            ?: element.content
    }
    else -> null
}

// ---------------------------------------------------------------------------
// xAI — `plugins/image_gen/xai/__init__.py`
// ---------------------------------------------------------------------------

/** Asal `_resolve_resolution` — config resolution (1k/2k) warna "1k". */
fun resolveXaiResolution(configValue: Any?): String {
    return if (configValue is String && configValue in XAI_RESOLUTIONS) configValue else "1k"
}

val XAI_IMAGE_GEN_MODELS: Map<String, Map<String, Any?>> = mapOf(
    "grok-imagine-image" to mapOf(
        "display" to "Grok Imagine Image", "speed" to "~5-10s",
        "strengths" to "Fast, high-quality"
    ),
    "grok-imagine-image-2.0" to mapOf(
        "display" to "Grok Imagine Image 2.0", "speed" to "~10-20s",
        "strengths" to "Typography/layout-aware; legible small text; strongest quality."
    ),
    "grok-imagine-image-quality" to mapOf(
        "display" to "Grok Imagine Image (Quality)", "speed" to "~10-20s",
        "strengths" to "Higher fidelity / detail; slower than the standard model."
    )
)
const val XAI_IMAGE_GEN_DEFAULT_MODEL: String = "grok-imagine-image"
const val XAI_IMAGE_GEN_EDIT_FALLBACK_MODEL: String = "grok-imagine-image-quality"
const val XAI_IMAGE_GEN_DEFAULT_BASE_URL: String = "https://api.x.ai/v1"

/** Asal `_catalog` — live ids + curated metadata (unknown live → generic text). */
fun mergeXaiCatalog(
    live: Map<String, Map<String, Any?>>,
    curated: Map<String, Map<String, Any?>> = XAI_IMAGE_GEN_MODELS
): Map<String, Map<String, Any?>> {
    if (live.isEmpty()) return LinkedHashMap(curated)
    val merged = LinkedHashMap<String, Map<String, Any?>>()
    for ((modelId, liveMeta) in live) {
        val meta = curated[modelId] ?: mapOf(
            "display" to modelId, "speed" to "",
            "strengths" to "New xAI Imagine model (from live xAI catalog)"
        )
        merged[modelId] = meta + mapOf(
            "input_modalities" to (liveMeta["input_modalities"] ?: emptyList<String>())
        )
    }
    for ((modelId, meta) in curated) merged.putIfAbsent(modelId, LinkedHashMap(meta))
    return merged
}
val XAI_ASPECT_RATIOS: Map<String, String> = mapOf(
    "landscape" to "16:9", "square" to "1:1", "portrait" to "9:16",
    "4:3" to "4:3", "3:4" to "3:4", "3:2" to "3:2", "2:3" to "2:3"
)
val XAI_RESOLUTIONS: Set<String> = setOf("1k", "2k")

/**
 * xAI `grok-imagine-image` backend — text-to-image (`/v1/images/generations`)
 * aur editing (`/v1/images/edits`, JSON body — SDK wala multipart nahi).
 *
 * Live catalog `GET /image-generation-models` se (300s cache; offline
 * fallback curated table). Edit me zyada se zyada 3 source images.
 * Storage options Android par configured nahi hote — kabhi nahi bhejte
 * (asal me bhi configure na ho toh `None` rehta hai).
 */
class XaiImageGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: ImageGenHttp,
    private val store: ImageGenImageStore,
    private val filesRoot: File
) : StaticImageGenProvider(
    providerId = "xai",
    label = "xAI (Grok)"
) {
    private var liveCache: Pair<Map<String, Map<String, Any?>>, Long>? = null

    override fun isAvailable(): Boolean =
        !secrets.getKey("xai").isNullOrBlank() || secrets.getXaiOAuthToken() != null

    override fun capabilities(): Map<String, Any?> = mapOf(
        "modalities" to listOf("text", "image"), "max_reference_images" to 2,
        "max_source_images" to 3
    )

    private fun baseUrl(): String {
        val cfg = config.section("xai")
        return (cfg["base_url"] as? String)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: XAI_IMAGE_GEN_DEFAULT_BASE_URL
    }

    private fun apiKey(): String =
        secrets.getXaiOAuthToken()?.trim()?.takeIf { it.isNotEmpty() }
            ?: secrets.getKey("xai")?.trim() ?: ""

    /** Live catalog fetch — fail par khaali map. */
    fun fetchLiveModels(): Map<String, Map<String, Any?>> {
        val key = apiKey()
        if (key.isBlank()) return emptyMap()
        val response = try {
            http.get(
                "${baseUrl()}/image-generation-models",
                mapOf("Authorization" to "Bearer $key", "User-Agent" to "Hermes-Agent/1.0"),
                timeoutMs = 10_000L
            )
        } catch (e: Exception) {
            return emptyMap()
        }
        if (!response.isSuccess) return emptyMap()
        val payload = response.jsonObject() ?: return emptyMap()
        val entries = payload["models"]?.jsonArray ?: payload["data"]?.jsonArray ?: return emptyMap()
        val out = LinkedHashMap<String, Map<String, Any?>>()
        for (entry in entries) {
            val obj = entry.jsonObject
            val modelId = (obj["id"] ?: obj["name"])?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            out[modelId] = mapOf(
                "input_modalities" to (obj["input_modalities"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList<String>()),
                "aliases" to (obj["aliases"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList<String>())
            )
        }
        return out
    }

    /** Asal `_catalog` — live ids + curated metadata (unknown live → generic text). */
    fun catalog(): Map<String, Map<String, Any?>> {
        val cached = liveCache
        val live = if (cached != null && System.currentTimeMillis() - cached.second < 300_000L) {
            cached.first
        } else {
            val fetched = fetchLiveModels()
            liveCache = fetched to System.currentTimeMillis()
            fetched
        }
        if (live.isEmpty()) return LinkedHashMap(XAI_IMAGE_GEN_MODELS)
        return mergeXaiCatalog(live, XAI_IMAGE_GEN_MODELS)
    }

    override fun listModels(): List<Map<String, Any?>> =
        catalogRows(catalog(), listOf("display", "speed", "strengths"))

    override fun defaultModel(): String? = catalog().keys.firstOrNull()

    override fun getSetupSchema(): Map<String, Any?> = mapOf(
        "name" to "xAI Grok Imagine (image)", "badge" to "paid",
        "tag" to "grok-imagine-image - text-to-image & image editing; uses xAI Grok OAuth or XAI_API_KEY",
        "env_vars" to emptyList<Any>(), "post_setup" to "xai_grok"
    )

    private fun configuredModel(): String? {
        val value = config.section("xai")["model"]
        return (value as? String)?.takeIf { it.isNotBlank() }
    }

    private fun resolveModel(callerModel: String?): Pair<String, Map<String, Any?>> {
        val cat = catalog()
        for (candidate in listOf(callerModel, configuredModel())) {
            if (!candidate.isNullOrBlank() && candidate in cat) return candidate to cat.getValue(candidate)
        }
        return XAI_IMAGE_GEN_DEFAULT_MODEL to cat.getValue(XAI_IMAGE_GEN_DEFAULT_MODEL)
    }

    private fun resolveEditModel(callerModel: String?): String {
        val cat = catalog()
        val explicit = callerModel ?: configuredModel()
        if (!explicit.isNullOrBlank() && explicit in cat) {
            val modalities = (cat[explicit]?.get("input_modalities") as? List<*>) ?: emptyList<Any>()
            if ("image" in modalities) return explicit
        }
        return XAI_IMAGE_GEN_EDIT_FALLBACK_MODEL
    }

    private fun resolveResolution(): String =
        resolveXaiResolution(config.section("xai")["resolution"])

    /** Asal `_xai_image_field` — URL/data URI pass-through; local path data URI banta hai. */
    private fun xaiImageField(source: String): Map<String, String> {
        val trimmed = source.trim()
        val lower = trimmed.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("data:")) {
            return mapOf("url" to trimmed, "type" to "image_url")
        }
        val (bytes, name) = loadImageRefBytes(trimmed, filesRoot, http)
        val ext = name.substringAfterLast(".", "png").lowercase().let { if (it == "jpg") "jpeg" else it }
        val b64 = Base64.getEncoder().encodeToString(bytes)
        return mapOf("url" to "data:image/$ext;base64,$b64", "type" to "image_url")
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        val key = apiKey()
        if (key.isBlank()) {
            return ImageGenErrorFactory("xai", aspect).fail(
                "No xAI credentials found. Configure xAI OAuth in `hermes model` or set XAI_API_KEY.",
                "missing_api_key"
            )
        }
        val (modelId, _) = resolveModel(request.model)
        val xaiRes = resolveResolution()
        val sourceImages = collectSourceImages(request.imageUrl, request.referenceImageUrls)
        val editFail = ImageGenErrorFactory("xai", aspect, model = XAI_IMAGE_GEN_EDIT_FALLBACK_MODEL, prompt = prompt)
        if (sourceImages.size > 3) {
            return editFail.fail("xAI image editing supports at most 3 source images", "too_many_references")
        }
        for ((index, source) in sourceImages.withIndex()) {
            val lower = source.lowercase()
            val isRemote = lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("data:")
            val isFile = try {
                resolveFilesRootFile(filesRoot, source).let {
                    it.path.startsWith(filesRoot.canonicalFile.path) && it.isFile
                }
            } catch (e: Exception) {
                false
            }
            if (!isRemote && !isFile) {
                val isPrimary = index == 0 && !request.imageUrl.isNullOrBlank() && request.imageUrl.trim() == source
                val field = if (isPrimary) "image_url" else "reference_image_urls"
                return editFail.fail(
                    "$field must be a public HTTPS URL or data URI " +
                        "(e.g. the `image`/`public_url` from a prior Imagine result)",
                    "invalid_image_url"
                )
            }
        }
        val isEdit = sourceImages.isNotEmpty()
        val editModel = if (isEdit) resolveEditModel(request.model) else modelId
        val headers = mapOf(
            "Authorization" to "Bearer $key",
            "Content-Type" to "application/json",
            "User-Agent" to "Hermes-Agent/1.0"
        )
        val fail = ImageGenErrorFactory("xai", aspect, model = editModel, prompt = prompt)
        val payload: JsonObject
        val endpointUrl: String
        if (isEdit) {
            val imageFields = try {
                sourceImages.map { xaiImageField(it) }
            } catch (e: Exception) {
                return editFail.fail("Could not load source image for editing: ${e.message}", "io_error", model = editModel)
            }
            payload = buildJsonObject {
                put("model", editModel)
                put("prompt", prompt)
                if (imageFields.size == 1) {
                    put("image", imageFieldToJson(imageFields[0]))
                } else {
                    putJsonArray("images") { for (f in imageFields) add(imageFieldToJson(f)) }
                }
            }
            endpointUrl = "${baseUrl()}/images/edits"
        } else {
            payload = buildJsonObject {
                put("model", modelId)
                put("prompt", prompt)
                put("aspect_ratio", XAI_ASPECT_RATIOS[aspect] ?: "1:1")
                put("resolution", xaiRes)
            }
            endpointUrl = "${baseUrl()}/images/generations"
        }
        val (parsed, failure) = http.postJsonOrFailure(
            endpointUrl, headers, payload, timeoutMs = 120_000L, label = "xAI"
        )
        if (failure != null) return fail.fail(failure.error, failure.errorType)
        val data = parsed?.get("data")?.jsonArray?.firstOrNull()?.jsonObject
            ?: return fail.fail("xAI returned no image data", "empty_response")
        val fileOutput = data["file_output"]?.jsonObject
        val publicUrl = fileOutput?.get("public_url")?.jsonPrimitive?.contentOrNull
        val imageRef: String
        if (!publicUrl.isNullOrBlank()) {
            imageRef = publicUrl
        } else {
            // `imgen.x.ai/xai-tmp-*` URLs minutes me 404 ho jati hain — local cache karo.
            val (ref, err) = materializeImage(
                data["b64_json"]?.jsonPrimitive?.contentOrNull,
                data["url"]?.jsonPrimitive?.contentOrNull,
                prefix = "xai_$editModel", label = "xAI", provider = "xai",
                model = editModel, prompt = prompt, aspect = aspect, store = store, http = http
            )
            if (err != null) return err
            imageRef = ref!!
        }
        val extra = LinkedHashMap<String, Any?>()
        extra["storage_enabled"] = false
        if (!isEdit) extra["resolution"] = xaiRes
        if (!publicUrl.isNullOrBlank()) extra["public_url"] = publicUrl
        if (fileOutput != null) {
            for (key2 in listOf("filename", "expires_at", "public_url_expires_at", "public_url_error", "storage_error")) {
                fileOutput[key2]?.let { extra[key2] = jsonToAny(it) }
            }
        }
        parsed?.get("usage")?.let { extra["usage"] = jsonToAny(it) }
        return ImageGenResult.Success(
            image = imageRef, model = editModel, prompt = prompt, aspectRatio = aspect,
            provider = "xai", modality = if (isEdit) "image" else "text", extra = extra
        )
    }

    private fun imageFieldToJson(field: Map<String, String>): JsonObject = buildJsonObject {
        put("url", field.getValue("url"))
        put("type", field.getValue("type"))
    }
}

// ---------------------------------------------------------------------------
// OpenAI-Codex — `plugins/image_gen/openai-codex/__init__.py`
// ---------------------------------------------------------------------------

const val CODEX_IMAGE_GEN_MAX_REFERENCE_IMAGES: Int = 16
const val CODEX_IMAGE_GEN_MAX_INPUT_IMAGE_BYTES: Int = 25 * 1024 * 1024
val CODEX_IMAGE_GEN_ACCEPTED_MIMES: Set<String> =
    setOf("image/png", "image/jpeg", "image/gif", "image/webp")
const val CODEX_IMAGE_GEN_NO_AUTH: String =
    "No Codex/ChatGPT OAuth credentials available. Run `hermes auth add openai-codex` (or `hermes setup` → Codex) to sign in."

/** Asal `_summarize_error_body` — `error.message` prefer karo, 500 chars cap. */
fun summarizeCodexErrorBody(body: String): String {
    val text = body
    try {
        val payload = ImageGenJson.parseToJsonElement(text).jsonObject
        val message = payload["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
        if (!message.isNullOrBlank()) return message.trim().take(500)
    } catch (e: Exception) {
        // JSON nahi — neeche raw text.
    }
    return text.take(500)
}

/** Asal `_build_image_request` — `(endpoint_path, json_body)`. */
fun buildCodexImageRequest(
    prompt: String, size: String, quality: String,
    inputImages: List<Map<String, String>>? = null
): Pair<String, JsonObject> {
    val body = buildJsonObject {
        put("prompt", prompt)
        put("model", GPT_IMAGE_2_API_MODEL)
        put("n", 1)
        put("quality", quality)
        put("size", size)
        put("background", "opaque")
        if (!inputImages.isNullOrEmpty()) {
            putJsonArray("images") {
                for (img in inputImages) {
                    add(buildJsonObject { put("image_url", img.getValue("image_url")) })
                }
            }
        }
    }
    return if (!inputImages.isNullOrEmpty()) "images/edits" to body else "images/generations" to body
}

/** Asal `codex_cloudflare_headers` — official vs custom endpoint identity. */
fun codexImageHeaders(token: String, baseUrl: String): Map<String, String> {
    val official = try {
        val parsed = URL(baseUrl)
        parsed.protocol == "https" && parsed.host == "chatgpt.com" &&
            (parsed.port == -1 || parsed.port == 443) &&
            (parsed.path.trimEnd('/') == "/backend-api/codex" ||
                parsed.path.startsWith("/backend-api/codex/"))
    } catch (e: Exception) {
        false
    }
    val headers = LinkedHashMap<String, String>()
    if (official) {
        headers["User-Agent"] = "HermesAgent/1.0"
        headers["originator"] = "hermes-agent"
    } else {
        headers["User-Agent"] = "codex_cli_rs/0.0.0 (Hermes Agent)"
        headers["originator"] = "codex_cli_rs"
    }
    // Account headers — OAuth JWT se (`codex_account_headers`).
    try {
        val parts = token.split(".")
        if (parts.size >= 2) {
            val payloadB64 = parts[1] + "=".repeat((-parts[1].length) % 4)
            val payload = ImageGenJson.parseToJsonElement(
                String(Base64.getUrlDecoder().decode(payloadB64), Charsets.UTF_8)
            ).jsonObject
            val auth = payload["https://api.openai.com/auth"]?.jsonObject
            auth?.get("chatgpt_account_id")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { headers["ChatGPT-Account-ID"] = it }
            val residency = auth?.get("chatgpt_data_residency")?.jsonPrimitive?.contentOrNull
                ?: auth?.get("chatgpt_compute_residency")?.jsonPrimitive?.contentOrNull
            residency?.trim()?.takeIf { it.isNotEmpty() }?.let {
                headers["x-openai-internal-codex-residency"] = it
            }
        }
    } catch (e: Exception) {
        // Malformed token — headers chhod do, 401 aayega.
    }
    return headers
}

/**
 * OpenAI image generation — ChatGPT/Codex OAuth variant.
 *
 * Codex backend ke native `images/generations` / `images/edits` endpoints
 * par jata hai (official Codex client wala route). `OPENAI_API_KEY` nahi
 * chahiye — OAuth token `CodexOAuth` se. Backend `model`/`quality`/`size`
 * enforce nahi karta — catalog values bhejte hain aur wapas aayi
 * `reported_quality`/`reported_size` report karte hain.
 */
class OpenAiCodexImageGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: ImageGenHttp,
    private val store: ImageGenImageStore,
    private val filesRoot: File
) : StaticImageGenProvider(
    providerId = "openai-codex",
    label = "OpenAI (Codex auth)",
    models = GPT_IMAGE_2_TIERS,
    defaultModelId = GPT_IMAGE_2_DEFAULT,
    price = "varies"
) {
    override fun isAvailable(): Boolean = secrets.getCodexCredential() != null

    override fun capabilities(): Map<String, Any?> = mapOf(
        "modalities" to listOf("text", "image"),
        "max_reference_images" to CODEX_IMAGE_GEN_MAX_REFERENCE_IMAGES
    )

    override fun getSetupSchema(): Map<String, Any?> = mapOf(
        "name" to "OpenAI (Codex auth)",
        "badge" to "free",
        "tag" to "gpt-image-2 via ChatGPT/Codex OAuth — no API key required; supports text and image inputs",
        "env_vars" to emptyList<Any>(),
        "post_setup" to "openai_codex",
        "post_setup_hint" to "Sign in with `hermes auth add openai-codex` (or `hermes setup` → Codex) if you haven't already. No API key needed."
    )

    /** Raw bytes → size + MIME check ke baad canonical `data:` URL. */
    private fun encodeInputImage(raw: ByteArray, tooBig: String, unsupported: String): String {
        if (raw.size > CODEX_IMAGE_GEN_MAX_INPUT_IMAGE_BYTES) throw IllegalArgumentException(tooBig)
        val mime = sniffImageMime(raw)
            ?: throw IllegalArgumentException(unsupported)
        if (mime !in CODEX_IMAGE_GEN_ACCEPTED_MIMES) throw IllegalArgumentException(unsupported)
        return "data:$mime;base64,${Base64.getEncoder().encodeToString(raw)}"
    }

    /** Ek URL/data URL/local path → `images[]` entry. */
    private fun toInputImage(value: String): Map<String, String> {
        val candidate = value.trim()
        if (candidate.isBlank()) throw IllegalArgumentException("Blank image input")
        val lowered = candidate.lowercase()
        val imageUrl = when {
            lowered.startsWith("http://") || lowered.startsWith("https://") -> {
                if (!imageGenIsSafeUrl(candidate)) {
                    throw IllegalArgumentException("Image URL failed the SSRF safety check: $candidate")
                }
                val (status, bytes, _) = http.getBytes(candidate, timeoutMs = 60_000L)
                if (status !in 200..299 || bytes == null) {
                    throw IllegalArgumentException("Image URL download nahi hui: HTTP $status")
                }
                encodeInputImage(
                    bytes,
                    "Image URL exceeds 25MB cap: $candidate",
                    "Image URL did not return a supported image: $candidate"
                )
            }
            lowered.startsWith("data:") -> {
                if ("," !in candidate) throw IllegalArgumentException("Image data URL is missing a comma separator")
                val header = candidate.substringBefore(",")
                val data = candidate.substringAfter(",", "")
                val headerLc = header.lowercase()
                if (!headerLc.startsWith("data:image/") || ";base64" !in headerLc) {
                    throw IllegalArgumentException("Only base64 data:image URLs are supported as Codex image inputs")
                }
                encodeInputImage(
                    Base64.getDecoder().decode(data),
                    "Image data URL exceeds 25MB cap",
                    "Image data URL does not contain supported image bytes"
                )
            }
            else -> {
                val file = resolveFilesRootFile(filesRoot, candidate)
                if (!file.path.startsWith(filesRoot.canonicalFile.path)) {
                    throw IllegalArgumentException("Image input path sandbox ke bahar hai: $candidate")
                }
                if (!file.isFile) throw IllegalArgumentException("Image input path does not exist or is not a file: $candidate")
                if (file.length() <= 0) throw IllegalArgumentException("Image input path is empty: $candidate")
                encodeInputImage(
                    file.readBytes(),
                    "Image input path exceeds 25MB cap: $candidate",
                    "Image input path is not a supported image: $candidate"
                )
            }
        }
        return mapOf("image_url" to imageUrl)
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        if (prompt.isEmpty()) return ImageGenErrorFactory("openai-codex", aspect).promptRequired()
        val (token, baseUrl) = secrets.getCodexCredential()
            ?: return ImageGenErrorFactory("openai-codex", aspect).fail(CODEX_IMAGE_GEN_NO_AUTH, "auth_required")
        val (tierId, meta) = resolveStaticModel(
            GPT_IMAGE_2_TIERS, GPT_IMAGE_2_DEFAULT,
            envVar = "OPENAI_IMAGE_MODEL", configKey = "openai-codex",
            config = config.topSection()
        )
        val size = sizeFor(aspect)
        val quality = (meta["quality"] as? String) ?: "medium"
        val fail = ImageGenErrorFactory("openai-codex", aspect, model = tierId, prompt = prompt)
        val inputImages = try {
            collectSourceImages(request.imageUrl, request.referenceImageUrls, limit = CODEX_IMAGE_GEN_MAX_REFERENCE_IMAGES)
                .map { toInputImage(it) }
        } catch (e: Exception) {
            return fail.fail("Invalid image input for Codex image editing: ${e.message}", "invalid_image_input")
        }
        val (path, body) = buildCodexImageRequest(
            prompt = prompt, size = size, quality = quality,
            inputImages = inputImages.ifEmpty { null }
        )
        val headers = LinkedHashMap<String, String>()
        headers.putAll(codexImageHeaders(token, baseUrl))
        headers["Authorization"] = "Bearer $token"
        headers["Content-Type"] = "application/json"
        headers["x-codex-image-turn-id"] = UUID.randomUUID().toString()
        val response = try {
            http.postJson(
                "${baseUrl.trimEnd('/')}/$path", headers,
                ImageGenJson.encodeToString(JsonObject.serializer(), body),
                readTimeoutMs = 300_000L
            )
        } catch (e: java.net.SocketTimeoutException) {
            return fail.fail("OpenAI image generation via Codex auth failed: timed out", "api_error")
        } catch (e: Exception) {
            return fail.fail("OpenAI image generation via Codex auth failed: ${e.message}", "api_error")
        }
        if (!response.isSuccess) {
            return fail.fail(
                "OpenAI image generation via Codex auth failed: Codex images API returned HTTP " +
                    "${response.status}: ${summarizeCodexErrorBody(response.body)}",
                "api_error"
            )
        }
        val payload = response.jsonObject()
            ?: return fail.fail("OpenAI image generation via Codex auth failed: Codex images API returned a non-object body", "api_error")
        val b64 = payload["data"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("b64_json")?.jsonPrimitive?.contentOrNull
        if (b64.isNullOrBlank()) {
            return fail.fail("Codex images API response contained no image data", "empty_response")
        }
        val savedPath: String
        val pixelSize: String?
        try {
            val raw = Base64.getDecoder().decode(b64)
            pixelSize = pngPixelSize(raw)
            savedPath = store.saveB64(b64, prefix = "openai_codex_$tierId").absolutePath
        } catch (e: Exception) {
            return fail.fail("Could not save image to cache: ${e.message}", "io_error")
        }
        val extra = LinkedHashMap<String, Any?>()
        extra["size"] = size
        extra["quality"] = quality
        extra["input_image_count"] = inputImages.size
        extra["requested_size"] = size
        extra["pixel_size"] = pixelSize
        extra["reported_quality"] = payload["quality"]?.jsonPrimitive?.contentOrNull
        extra["reported_size"] = payload["size"]?.jsonPrimitive?.contentOrNull
        extra["imagegen_request_id"] = response.headers["x-codex-imagegen-request-id"]
            ?: response.headers["X-Codex-Imagegen-Request-Id"]
        return ImageGenResult.Success(
            image = savedPath, model = tierId, prompt = prompt, aspectRatio = aspect,
            provider = "openai-codex", modality = if (inputImages.isNotEmpty()) "image" else "text",
            extra = extra
        )
    }
}

// ---------------------------------------------------------------------------
// Registry — saare 8 providers (+ Nous) ek jagah.
// ---------------------------------------------------------------------------

/**
 * Image-gen provider registry — asal `PluginContext.register_image_gen_provider`
 * ka Android roop. `image_gen.provider` config se chuna jata hai (asal
 * `_read_configured_image_provider` jaisa: unset → FAL fallback bhi nahi —
 * `ImageGenerateTool` apna purana generic rasta chalata hai; `"fal"` →
 * FAL pipeline; `"nous"` → Nous Portal).
 */
class ImageGenRegistry(
    private val providers: List<ImageGenProvider>
) {
    fun find(providerId: String?): ImageGenProvider? {
        val id = providerId?.trim()?.lowercase() ?: return null
        return providers.firstOrNull { it.providerId == id }
    }

    fun all(): List<ImageGenProvider> = providers

    fun available(): List<ImageGenProvider> = providers.filter {
        try {
            it.isAvailable()
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        /** Saare provider ids — asal `plugins/image_gen/` ke 8 dirs + Nous. */
        val ALL_IDS: List<String> = listOf(
            "openai", "openai-codex", "xai", "fal", "krea", "deepinfra", "meta-ai", "openrouter", "nous"
        )
    }
}
