package com.hermes.agent.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Image generation provider contract — PARITY_LIST §12 (8 providers, `plugins/image_gen/`).
 *
 * Asal roop: `agent/image_gen_provider.py` (ABC + `success_response` /
 * `error_response` / `resolve_aspect_ratio` / `normalize_reference_images` /
 * `save_b64_image` / `save_url_image`) + `plugins/image_gen/_common.py`
 * (shared helpers: `size_for`, `resolve_static_model`, `collect_source_images`,
 * `catalog_rows`, `post_json`, `materialize_image`, `record_token_usage`).
 *
 * Android roop — teen badlav, saaf likhe:
 * - **Python SDKs ki jagah seedha REST (OkHttp)** — OpenAI SDK /
 *   `fal-client` / `requests` Android par nahi chalte; har provider
 *   wahi JSON bhejta/padh ta hai jo SDK bhejta tha.
 * - **Secrets sirf Keystore se** — `ProviderKeyStore` ke slots
 *   (`openai`, `xai`, `deepinfra`, `openrouter`, `fal`, `krea`,
 *   `meta-ai`); Codex OAuth token `CodexOAuth` se. Koi key code me
 *   nahi, koi default model/key nahi (standing rule).
 * - **Nous managed gateway nahi** — uske liye Nous subscription
 *   chahiye hoti hai; Android me woh rasta hai hi nahi. Jin
 *   providers ka managed rasta tha (FAL, Krea), unka direct-key
 *   rasta hi bana hai; managed chune par saaf galti milti hai.
 *
 * Test ke liye: is file me koi `android.*` import nahi hai — pure
 * JVM (kotlinc) se compile hoti hai. HTTP `ImageGenHttp` se jata
 * hai (fake lagakar oracle test chalta hai); secrets `ImageGenSecrets`
 * se; config `ImageGenConfig` se.
 */

/** Semantic aspect ratio — asal `VALID_ASPECT_RATIOS`. */
val IMAGE_GEN_VALID_ASPECTS: Set<String> = setOf("landscape", "square", "portrait")

/** Asal `DEFAULT_ASPECT_RATIO` = "landscape". */
const val IMAGE_GEN_DEFAULT_ASPECT: String = "landscape"

/** OpenAI-style `size` per semantic aspect — asal `OPENAI_SIZES`. */
val OPENAI_IMAGE_SIZES: Map<String, String> = mapOf(
    "landscape" to "1536x1024",
    "square" to "1024x1024",
    "portrait" to "1024x1536"
)

/** gpt-image-2 quality tiers — asal `GPT_IMAGE_2_TIERS` (+ API model). */
const val GPT_IMAGE_2_API_MODEL: String = "gpt-image-2"
const val GPT_IMAGE_2_DEFAULT: String = "gpt-image-2-medium"

val GPT_IMAGE_2_TIERS: Map<String, Map<String, String>> = mapOf(
    "gpt-image-2-low" to mapOf(
        "display" to "GPT Image 2 (Low)", "speed" to "~15s",
        "strengths" to "Fast iteration, lowest cost", "quality" to "low"
    ),
    "gpt-image-2-medium" to mapOf(
        "display" to "GPT Image 2 (Medium)", "speed" to "~40s",
        "strengths" to "Balanced — default", "quality" to "medium"
    ),
    "gpt-image-2-high" to mapOf(
        "display" to "GPT Image 2 (High)", "speed" to "~2min",
        "strengths" to "Highest fidelity, strongest prompt adherence", "quality" to "high"
    )
)

/** Asal `PROMPT_REQUIRED`. */
const val IMAGE_GEN_PROMPT_REQUIRED: String = "Prompt is required and must be a non-empty string"

/**
 * Asal `resolve_aspect_ratio` — galat value `landscape` ban jati hai
 * (tool surface agent ki galti maaf karta hai, reject nahi karta).
 */
fun resolveAspectRatio(value: String?): String {
    val v = value?.trim()?.lowercase() ?: ""
    return if (v in IMAGE_GEN_VALID_ASPECTS) v else IMAGE_GEN_DEFAULT_ASPECT
}

/**
 * Asal `normalize_reference_images` — string ya list ko saaf strings
 * ki list me badlo; kuch usable na ho toh `null` (ek hi sentinel).
 */
fun normalizeReferenceImages(value: Any?): List<String>? {
    val list: List<*> = when (value) {
        is String -> listOf(value)
        is List<*> -> value
        is Array<*> -> value.toList()
        else -> return null
    }
    val cleaned = list.filterIsInstance<String>().map { it.trim() }.filter { it.isNotEmpty() }
    return cleaned.ifEmpty { null }
}

/** Asal `size_for` — semantic aspect se OpenAI `size` (unknown → square). */
fun sizeFor(aspect: String): String = OPENAI_IMAGE_SIZES[aspect] ?: OPENAI_IMAGE_SIZES.getValue("square")

/**
 * Asal `collect_source_images` — pehle `image_url`, phir normalized
 * references, `limit` tak kaata hua.
 */
fun collectSourceImages(
    imageUrl: String?,
    referenceImageUrls: List<String>?,
    limit: Int? = null
): List<String> {
    val sources = mutableListOf<String>()
    if (!imageUrl.isNullOrBlank()) sources.add(imageUrl.trim())
    normalizeReferenceImages(referenceImageUrls)?.let { sources.addAll(it) }
    return if (limit != null) sources.take(limit) else sources
}

/** Picker row — asal `catalog_rows`. */
fun catalogRows(
    models: Map<String, Map<String, Any?>>,
    fields: List<String> = listOf("display", "speed", "strengths", "price"),
    price: String? = null
): List<Map<String, Any?>> = models.map { (modelId, meta) ->
    val row = LinkedHashMap<String, Any?>()
    row["id"] = modelId
    for (field in fields) {
        row[field] = meta[field] ?: if (field == "display") modelId else ""
    }
    if (price != null) row["price"] = price
    row
}

/**
 * Asal `resolve_static_model` — fixed catalog se `(model_id, meta)`:
 * explicit → env var → `image_gen.<config_key>.model` →
 * `image_gen.model` → default. `passthrough` par env/scoped-config
 * ki unknown id verbatim bhej di jati hai (koi `quality` nahi).
 */
fun resolveStaticModel(
    models: Map<String, Map<String, Any?>>,
    default: String,
    envVar: String,
    configKey: String,
    explicit: String? = null,
    includeTopLevel: Boolean = true,
    config: Map<String, Any?>? = null,
    envOverride: String? = null,
    passthrough: Boolean = false
): Pair<String, Map<String, Any?>> {
    if (explicit != null && explicit.trim() in models) {
        return explicit.trim() to models.getValue(explicit.trim())
    }
    val env = envOverride
    if (env != null && env in models) return env to models.getValue(env)
    val cfg = config ?: emptyMap()
    val scoped = cfg[configKey] as? Map<*, *>
    val candidates = mutableListOf<Any?>()
    candidates.add(scoped?.get("model"))
    if (includeTopLevel) candidates.add(cfg["model"])
    for (candidate in candidates) {
        if (candidate is String && candidate in models) {
            return candidate to models.getValue(candidate)
        }
    }
    if (passthrough) {
        val custom = listOf(env, candidates.firstOrNull())
            .filterIsInstance<String>().firstOrNull { it.isNotBlank() }?.trim() ?: ""
        if (custom.isNotEmpty()) {
            return custom to mapOf(
                "display" to custom, "api_model" to custom, "quality" to null
            )
        }
    }
    return default to models.getValue(default)
}

// ---------------------------------------------------------------------------
// Result shape — asal `success_response` / `error_response` (dicts).
// ---------------------------------------------------------------------------

/** Ek image-generation call ka natija — asal response dict ka Kotlin roop. */
sealed class ImageGenResult {
    /** Kamyabi — asal `success_response` wale fields. */
    data class Success(
        val image: String,
        val model: String,
        val prompt: String,
        val aspectRatio: String,
        val provider: String,
        val modality: String = "text",
        val extra: Map<String, Any?> = emptyMap()
    ) : ImageGenResult()

    /** Galti — asal `error_response` wale fields. */
    data class Failure(
        val error: String,
        val errorType: String = "provider_error",
        val provider: String = "",
        val model: String = "",
        val prompt: String = "",
        val aspectRatio: String = IMAGE_GEN_DEFAULT_ASPECT
    ) : ImageGenResult()

    /** Asal dict aakaar me badlo (tool result JSON ke liye). */
    fun toJsonObject(): JsonObject = when (this) {
        is Success -> buildJsonObject {
            put("success", true)
            put("image", image)
            put("model", model)
            put("prompt", prompt)
            put("aspect_ratio", aspectRatio)
            put("modality", modality)
            put("provider", provider)
            for ((k, v) in extra) {
                if (k in setOf("success", "image", "model", "prompt", "aspect_ratio", "modality", "provider")) continue
                put(k, anyToJson(v))
            }
        }
        is Failure -> buildJsonObject {
            put("success", false)
            put("image", JsonPrimitive(null as String?))
            put("error", error)
            put("error_type", errorType)
            put("model", model)
            put("prompt", prompt)
            put("aspect_ratio", aspectRatio)
            put("provider", provider)
        }
    }

    fun toJsonString(): String = ImageGenJson.encodeToString(JsonElement.serializer(), toJsonObject())
}

/** `Any?` → JsonElement (extra fields ke liye; asal `setdefault` jaisa). */
fun anyToJson(value: Any?): JsonElement = when (value) {
    null -> JsonPrimitive(null as String?)
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is JsonElement -> value
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) put(k.toString(), anyToJson(v))
    }
    is List<*> -> JsonArray(value.map { anyToJson(it) })
    else -> JsonPrimitive(value.toString())
}

val ImageGenJson: Json = Json { ignoreUnknownKeys = true }

/** Asal `error_factory` — is call ke context se bandha `fail(...)`. */
class ImageGenErrorFactory(
    private val provider: String,
    private val aspect: String,
    private val model: String = "",
    private val prompt: String = ""
) {
    fun fail(error: String, errorType: String, model: String = this.model, prompt: String = this.prompt): ImageGenResult.Failure =
        ImageGenResult.Failure(
            error = error, errorType = errorType, provider = provider,
            model = model, prompt = prompt, aspectRatio = aspect
        )

    fun promptRequired(): ImageGenResult.Failure =
        fail(IMAGE_GEN_PROMPT_REQUIRED, "invalid_argument")
}

// ---------------------------------------------------------------------------
// Secrets / config — production me Keystore + HermesConfig; test me map.
// ---------------------------------------------------------------------------

/** Secrets padhne ka darwaza (production: ProviderKeyStore + OAuth). */
interface ImageGenSecrets {
    /** Keystore slot ki key (jaise `openai`, `fal`, `krea`) — na ho toh null. */
    fun getKey(slot: String): String?

    /** Codex OAuth ka access token + base URL — login na ho toh null. */
    fun getCodexCredential(): Pair<String, String>?

    /** xAI OAuth token — na ho toh null (key slot se pehle aazmaya jata hai). */
    fun getXaiOAuthToken(): String? = null
}

/** Config padhne ka darwaza (production: HermesConfig — `image_gen.*`). */
interface ImageGenConfig {
    /** `image_gen.<sub>` section (na ho toh khaali map). */
    fun section(sub: String?): Map<String, Any?>

    /** Poora `image_gen` section. */
    fun topSection(): Map<String, Any?> = section(null)

    /** `image_gen.<sub>.<key>` string (na ho toh null). */
    fun string(sub: String?, key: String): String? {
        val value = section(sub)[key]
        return (value as? String)?.takeIf { it.isNotBlank() }
    }
}

/** Map-backed config (test + `resolveStaticModel` ke liye). */
class MapImageGenConfig(private val data: Map<String, Any?>) : ImageGenConfig {
    override fun section(sub: String?): Map<String, Any?> {
        if (sub == null) return data
        return (data[sub] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()
    }
}

// ---------------------------------------------------------------------------
// HTTP — asal `post_json` / `requests` ka OkHttp roop (fake lagakar test).
// ---------------------------------------------------------------------------

/** Ek HTTP jawab — status + body + headers. */
data class ImageGenHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap()
) {
    val isSuccess: Boolean get() = status in 200..299

    fun jsonObject(): JsonObject? = try {
        ImageGenJson.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        null
    }
}

/** HTTP transport — production OkHttp, test me fake. */
interface ImageGenHttp {
    fun postJson(
        url: String,
        headers: Map<String, String>,
        bodyJson: String,
        connectTimeoutMs: Long = 15_000L,
        readTimeoutMs: Long = 120_000L
    ): ImageGenHttpResponse

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 30_000L
    ): ImageGenHttpResponse

    /** Binary GET (tasveer download) — `(status, bytes, contentType)` ya fail par null bytes. */
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 60_000L
    ): Triple<Int, ByteArray?, String?> = Triple(0, null, null)

    /** Multipart POST (OpenAI `images/edits` jaisa) — file parts naam+bytes+mime. */
    fun postMultipart(
        url: String,
        headers: Map<String, String>,
        fields: Map<String, String>,
        files: List<Triple<String, ByteArray, String>>,
        connectTimeoutMs: Long = 15_000L,
        readTimeoutMs: Long = 120_000L
    ): ImageGenHttpResponse = postJson(url, headers, "{}", connectTimeoutMs, readTimeoutMs)
}

/** Asal `post_json` ka failure — kind ∈ http / timeout / connection / request / invalid_json. */
data class ImageGenHttpFailure(
    val kind: String,
    val error: String,
    val errorType: String,
    val status: Int = 0,
    val message: String = ""
)

/**
 * Asal `post_json` — POST karke `(json_body, null)` ya `(null, failure)`.
 * `errorMessage` HTTP galti ka sandesh nikaalta hai (asal
 * `requests_error_message`: `error.message` warna body ke pehle 300 chars).
 */
fun ImageGenHttp.postJsonOrFailure(
    url: String,
    headers: Map<String, String>,
    payload: JsonObject,
    timeoutMs: Long = 120_000L,
    label: String,
    errorMessage: (ImageGenHttpResponse) -> String = { resp ->
        resp.jsonObject()?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?: resp.body.take(300)
    }
): Pair<JsonObject?, ImageGenHttpFailure?> {
    val response = try {
        postJson(
            url, headers,
            ImageGenJson.encodeToString(JsonElement.serializer(), payload),
            readTimeoutMs = timeoutMs
        )
    } catch (e: java.net.SocketTimeoutException) {
        return null to ImageGenHttpFailure(
            "timeout", "$label image generation timed out (${timeoutMs / 1000}s)", "timeout"
        )
    } catch (e: java.io.IOException) {
        return null to ImageGenHttpFailure(
            "connection", "$label connection error: ${e.message}", "connection_error"
        )
    } catch (e: Exception) {
        return null to ImageGenHttpFailure(
            "request", "$label request failed: ${e.message}", "api_error"
        )
    }
    if (!response.isSuccess) {
        val message = errorMessage(response)
        return null to ImageGenHttpFailure(
            "http", "$label image generation failed (${response.status}): $message", "api_error",
            status = response.status, message = message
        )
    }
    val parsed = response.jsonObject()
        ?: return null to ImageGenHttpFailure(
            "invalid_json", "$label returned invalid JSON", "invalid_response", message = response.body.take(300)
        )
    return parsed to null
}

/** Production OkHttp transport. */
class OkHttpImageGenHttp(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .callTimeout(360, TimeUnit.SECONDS)
        .build()
) : ImageGenHttp {
    override fun postJson(
        url: String,
        headers: Map<String, String>,
        bodyJson: String,
        connectTimeoutMs: Long,
        readTimeoutMs: Long
    ): ImageGenHttpResponse {
        val request = Request.Builder().url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build().newCall(request).execute().use { response ->
            return ImageGenHttpResponse(
                status = response.code,
                body = response.body?.string() ?: "",
                headers = response.headers.toMultimap().mapValues { it.value.firstOrNull() ?: "" }
            )
        }
    }

    override fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Long
    ): ImageGenHttpResponse {
        val request = Request.Builder().url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get().build()
        client.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build().newCall(request).execute().use { response ->
            return ImageGenHttpResponse(
                status = response.code,
                body = response.body?.string() ?: "",
                headers = response.headers.toMultimap().mapValues { it.value.firstOrNull() ?: "" }
            )
        }
    }

    override fun getBytes(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Long
    ): Triple<Int, ByteArray?, String?> {
        val request = Request.Builder().url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get().build()
        client.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build().newCall(request).execute().use { response ->
            val bytes = response.body?.bytes()
            return Triple(response.code, bytes, response.header("Content-Type"))
        }
    }

    override fun postMultipart(
        url: String,
        headers: Map<String, String>,
        fields: Map<String, String>,
        files: List<Triple<String, ByteArray, String>>,
        connectTimeoutMs: Long,
        readTimeoutMs: Long
    ): ImageGenHttpResponse {
        val multipart = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
        for ((k, v) in fields) multipart.addFormDataPart(k, v)
        for ((name, bytes, filename) in files) {
            val mime = when {
                filename.endsWith(".png", ignoreCase = true) -> "image/png"
                filename.endsWith(".jpg", ignoreCase = true) || filename.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
                filename.endsWith(".webp", ignoreCase = true) -> "image/webp"
                filename.endsWith(".gif", ignoreCase = true) -> "image/gif"
                else -> "image/png"
            }
            multipart.addFormDataPart(
                name, filename, bytes.toRequestBody(mime.toMediaType())
            )
        }
        val request = Request.Builder().url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(multipart.build())
            .build()
        client.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build().newCall(request).execute().use { response ->
            return ImageGenHttpResponse(
                status = response.code,
                body = response.body?.string() ?: "",
                headers = response.headers.toMultimap().mapValues { it.value.firstOrNull() ?: "" }
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Image cache — asal `save_b64_image` / `save_url_image`
// (`$HERMES_HOME/cache/generated/images/` → app me `agent-files/images/`).
// ---------------------------------------------------------------------------

/** Tasveerein save karne ka store — asal `provider_media` ka Android roop. */
class ImageGenImageStore(private val imagesDir: File) {
    init {
        imagesDir.mkdirs()
    }

    /** Base64 tasveer save karo — asal `save_b64_image` (prefix + extension). */
    fun saveB64(b64: String, prefix: String = "image", extension: String = "png"): File {
        val bytes = try {
            Base64.getDecoder().decode(b64.trim())
        } catch (e: Exception) {
            throw IllegalArgumentException("tasveer ka base64 kharab hai")
        }
        if (bytes.isEmpty()) throw IllegalArgumentException("tasveer khaali aayi")
        val file = File(imagesDir, "${prefix}_${System.currentTimeMillis()}_${bytes.contentHashCode().toUInt()}.$extension")
        file.writeBytes(bytes)
        return file
    }

    /** URL wali tasveer download karke save karo — asal `save_url_image` (25 MB cap). */
    fun saveUrl(url: String, prefix: String = "image", http: ImageGenHttp): File {
        val (status, bytes, contentType) = http.getBytes(url, timeoutMs = 60_000L)
        if (status !in 200..299 || bytes == null) {
            throw IllegalArgumentException("tasveer URL download nahi hui: HTTP $status")
        }
        if (bytes.isEmpty()) throw IllegalArgumentException("tasveer URL khaali aayi")
        if (bytes.size > MAX_URL_IMAGE_BYTES) throw IllegalArgumentException("tasveer bahut badi hai (${bytes.size} bytes)")
        val ext = extensionForContentType(contentType)
        val file = File(imagesDir, "${prefix}_${System.currentTimeMillis()}.$ext")
        file.writeBytes(bytes)
        return file
    }

    companion object {
        /** Asal `save_url_image` ka cap — 25 MB. */
        const val MAX_URL_IMAGE_BYTES: Int = 25 * 1024 * 1024

        /** Asal `_URL_IMAGE_CONTENT_TYPES` map. */
        fun extensionForContentType(contentType: String?): String {
            val mime = contentType?.substringBefore(";")?.trim()?.lowercase() ?: ""
            return when (mime) {
                "image/png" -> "png"
                "image/jpeg", "image/jpg" -> "jpg"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "png"
            }
        }
    }
}

/**
 * Asal `materialize_image` — `(b64_json, url)` jode se `(image_ref, null)`
 * ya `(null, error)`. Base64 hamesha cache hoti hai (likhne me fail →
 * `io_error`); URL best-effort cache hoti hai, fail par bare URL laut ta hai.
 */
fun materializeImage(
    b64: String?,
    url: String?,
    prefix: String,
    label: String,
    provider: String,
    model: String,
    prompt: String,
    aspect: String,
    store: ImageGenImageStore,
    http: ImageGenHttp
): Pair<String?, ImageGenResult.Failure?> {
    val fail = ImageGenErrorFactory(provider, aspect, model = model, prompt = prompt)
    if (!b64.isNullOrBlank()) {
        return try {
            store.saveB64(b64, prefix = prefix).absolutePath to null
        } catch (e: Exception) {
            null to fail.fail("Could not save image to cache: ${e.message}", "io_error")
        }
    }
    if (!url.isNullOrBlank()) {
        return try {
            store.saveUrl(url, prefix = prefix, http = http).absolutePath to null
        } catch (e: Exception) {
            // Best-effort: cache fail par bare URL.
            url to null
        }
    }
    return null to fail.fail("$label response contained neither b64_json nor URL", "empty_response")
}

// ---------------------------------------------------------------------------
// Provider interface — asal `ImageGenProvider` ABC.
// ---------------------------------------------------------------------------

/** Ek image-generation call ke inputs — asal `generate(...)` ke args. */
data class ImageGenRequest(
    val prompt: String,
    val aspectRatio: String = IMAGE_GEN_DEFAULT_ASPECT,
    val imageUrl: String? = null,
    val referenceImageUrls: List<String>? = null,
    /** Model ka id (caller kwarg) — na ho toh provider apna resolve karta hai. */
    val model: String? = null,
    /** Extra kwargs (seed, quality, creativity, sliders, upscale, ...). */
    val kwargs: Map<String, Any?> = emptyMap()
)

/** Asal `ImageGenProvider` ABC ka Kotlin roop. */
interface ImageGenProvider {
    val providerId: String
    val label: String

    /** `is_available()` — key/credential maujood ho toh true. */
    fun isAvailable(): Boolean

    /** `capabilities()` — modalities + max_reference_images (+ supports_upscale / creative_controls). */
    fun capabilities(): Map<String, Any?> =
        mapOf("modalities" to listOf("text"), "max_reference_images" to 0)

    /** `list_models()` — picker rows (`id` + display/speed/strengths/price). */
    fun listModels(): List<Map<String, Any?>> = emptyList()

    /** `default_model()` — catalog default, na ho toh null. */
    fun defaultModel(): String? = null

    /** `get_setup_schema()` — setup ke liye (naam/badge/tag/env_vars). */
    fun getSetupSchema(): Map<String, Any?> = emptyMap()

    /** `generate(...)` — asal response dict ka Kotlin roop lautata hai. */
    suspend fun generate(request: ImageGenRequest): ImageGenResult
}

/**
 * Static catalog wala provider — asal `StaticImageGenProvider`:
 * identity + picker surface class attributes se (`provider_id`/`label`/
 * `models`/`default_model_id`/`price`/`setup`).
 */
abstract class StaticImageGenProvider(
    override val providerId: String,
    override val label: String,
    protected val models: Map<String, Map<String, Any?>> = emptyMap(),
    protected val defaultModelId: String? = null,
    protected val price: String? = null,
    protected val setup: Map<String, Any?> = emptyMap()
) : ImageGenProvider {
    override fun listModels(): List<Map<String, Any?>> =
        catalogRows(models, price = price)

    override fun defaultModel(): String? = defaultModelId

    override fun getSetupSchema(): Map<String, Any?> = setup
}

/** Ek env var se auth wale provider ka setup schema — asal `api_key_setup_schema`. */
fun apiKeySetupSchema(
    name: String, badge: String, tag: String, key: String, prompt: String, url: String
): Map<String, Any?> = mapOf(
    "name" to name, "badge" to badge, "tag" to tag,
    "env_vars" to listOf(mapOf("key" to key, "prompt" to prompt, "url" to url))
)

/** PNG bytes se `"{w}x{h}"` — asal `_png_pixel_size` (IHDR se). */
fun pngPixelSize(raw: ByteArray): String? {
    if (raw.size < 24) return null
    val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    if (!raw.copyOfRange(0, 8).contentEquals(sig)) return null
    if (!raw.copyOfRange(12, 16).contentEquals("IHDR".toByteArray())) return null
    val width = ((raw[16].toInt() and 0xFF) shl 24) or ((raw[17].toInt() and 0xFF) shl 16) or
        ((raw[18].toInt() and 0xFF) shl 8) or (raw[19].toInt() and 0xFF)
    val height = ((raw[20].toInt() and 0xFF) shl 24) or ((raw[21].toInt() and 0xFF) shl 16) or
        ((raw[22].toInt() and 0xFF) shl 8) or (raw[23].toInt() and 0xFF)
    return "${width}x$height"
}

/** Image bytes se MIME sniff karo (PNG/JPEG/GIF/WebP) — Codex input check ke liye. */
fun sniffImageMime(raw: ByteArray): String? = when {
    raw.size >= 8 && raw[0] == 0x89.toByte() && raw[1] == 0x50.toByte() &&
        raw[2] == 0x4E.toByte() && raw[3] == 0x47.toByte() -> "image/png"
    raw.size >= 3 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte() &&
        raw[2] == 0xFF.toByte() -> "image/jpeg"
    raw.size >= 6 && (raw.copyOfRange(0, 6).contentEquals("GIF87a".toByteArray()) ||
        raw.copyOfRange(0, 6).contentEquals("GIF89a".toByteArray())) -> "image/gif"
    raw.size >= 12 && raw.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) -> "image/webp"
    else -> null
}
