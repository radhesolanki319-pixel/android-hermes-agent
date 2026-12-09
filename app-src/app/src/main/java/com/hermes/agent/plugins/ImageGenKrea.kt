package com.hermes.agent.plugins

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Krea image generation backend — PARITY_LIST §12 (`plugins/image_gen/krea/`).
 *
 * Krea 2 Medium / Large / Medium Turbo. API asynchronous hai: submit
 * `job_id` deta hai, `GET /jobs/{job_id}` par poll hota hai (2s se shuru,
 * 1.3x backoff, max 5s, 180s deadline); `generate()` yeh chhupata hai
 * (submit → poll → result URL local cache). Optional `upscale` pass
 * (Enhance, 2x) best-effort hai — fail ho toh original tasveer milti hai.
 *
 * Android badlav (saaf likhe):
 * - **Managed Nous gateway nahi** — uske liye Nous subscription chahiye;
 *   Android me sirf direct `KREA_API_KEY` rasta hai (Keystore slot `krea`).
 *   Managed chune par saaf galti milti hai (asal fail-fast sandesh jaisa).
 * - **Poll blocking hai** — asal `time.sleep` wala loop yaha bhi blocking
 *   hai (tool `Dispatchers.IO` par chalta hai); interrupt `Thread` level
 *   par nahi pakda jata (asal `is_interrupted` check app me `HermesAgent`
 *   ke cancel se hota hai — poll ke beech turn cancel hone par agla poll
 *   ruk jata hai kyunki `generate` suspend hai aur cancellation exception
 *   uthta hai).
 * - Local style refs data URI bante hain (kul 3 MB cap, asal jaisa).
 */

// Krea models — asal `_MODELS` (path = Krea URL segment).
val KREA_IMAGE_GEN_MODELS: Map<String, Map<String, Any?>> = mapOf(
    "krea-2-medium" to mapOf(
        "display" to "Krea 2 Medium", "speed" to "~15-25s",
        "strengths" to "Illustration, anime, painting, expressive styles. Faster + cheaper.",
        "price" to "\$0.030 (text) / \$0.035 (style refs) / \$0.040 (moodboards)",
        "path" to "medium", "upscale" to false
    ),
    "krea-2-large" to mapOf(
        "display" to "Krea 2 Large", "speed" to "~25-60s",
        "strengths" to "Photorealism, raw textured looks (motion blur, grain), expressive styles.",
        "price" to "\$0.060 (text) / \$0.065 (style refs) / \$0.070 (moodboards)",
        "path" to "large", "upscale" to false
    ),
    "krea-2-medium-turbo" to mapOf(
        "display" to "Krea 2 Medium Turbo", "speed" to "~8-15s",
        "strengths" to "Fastest Krea 2 — medium quality at lower latency / cost.",
        "price" to "\$0.015 (text) / \$0.0175 (style refs)",
        "path" to "medium-turbo", "upscale" to false
    )
)
const val KREA_IMAGE_GEN_DEFAULT_MODEL: String = "krea-2-medium"
const val KREA_IMAGE_GEN_BASE_URL: String = "https://api.krea.ai"

/** Asal `_ASPECT_MAP` (Hermes 3 ratios → Krea enum). */
val KREA_ASPECT_MAP: Map<String, String> = mapOf(
    "landscape" to "16:9", "square" to "1:1", "portrait" to "9:16"
)
const val KREA_DEFAULT_RESOLUTION: String = "1K"
const val KREA_DEFAULT_STYLE_REFERENCE_STRENGTH: Double = 0.6
const val KREA_MAX_STYLE_REFERENCES: Int = 10
const val KREA_MAX_LOCAL_REFERENCE_BYTES: Int = 3 * 1024 * 1024
val KREA_VALID_CREATIVITY: Set<String> = setOf("raw", "low", "medium", "high")
val KREA_SLIDERS: List<String> = listOf("intensity", "complexity", "movement")

// Polling — asal constants.
const val KREA_POLL_INITIAL_INTERVAL_MS: Long = 2000L
const val KREA_POLL_MAX_INTERVAL_MS: Long = 5000L
const val KREA_POLL_BACKOFF: Double = 1.3
const val KREA_POLL_TIMEOUT_SECONDS: Double = 180.0
val KREA_RETRYABLE_POLL_STATUSES: Set<Int> = setOf(408, 409, 425, 429, 500, 502, 503, 504)
val KREA_TERMINAL_STATES: Set<String> = setOf("completed", "failed", "cancelled")

const val KREA_ENHANCE_PATH: String = "/generate/enhance/krea/enhance"
const val KREA_ENHANCE_SCALE_FACTOR: Int = 2
const val KREA_USER_AGENT: String = "Hermes-Agent/1.0 (krea-image-gen)"

/** Asal `_POLL_FAILURES` — fatal poll outcome → (error_type, message). */
fun kreaPollFailureMessage(kind: String, jobId: String, detail: Any?): Pair<String, String> = when (kind) {
    "http" -> "api_error" to "Krea poll failed ($detail) for job $jobId"
    "timeout" -> "timeout" to "Krea poll timed out for job $jobId: $detail"
    "invalid_json" -> "invalid_response" to "Krea poll returned invalid JSON: $detail"
    else -> "timeout" to "Krea job $jobId did not complete within ${KREA_POLL_TIMEOUT_SECONDS.toInt()}s (last status: ${detail ?: "unknown"})"
}

/** Asal `_build_payload` — Krea generate payload. */
fun buildKreaPayload(
    prompt: String, kreaAspect: String, creativity: String,
    styleRefs: List<Any?>, kwargs: Map<String, Any?>
): JsonObject = buildJsonObject {
    put("prompt", prompt)
    put("aspect_ratio", kreaAspect)
    put("resolution", KREA_DEFAULT_RESOLUTION)
    put("creativity", creativity)
    (kwargs["seed"] as? Number)?.let { put("seed", it.toInt()) }
    for (slider in KREA_SLIDERS) {
        val value = kwargs[slider] as? Number
        if (value != null && value.toInt() in -100..100) put(slider, value.toInt())
    }
    val styles = kwargs["styles"] as? List<*>
    if (!styles.isNullOrEmpty()) {
        putJsonArray("styles") { for (s in styles) add(anyToJson(s)) }
    }
    if (styleRefs.isNotEmpty()) {
        putJsonArray("image_style_references") {
            for (ref in styleRefs) {
                if (ref is String) {
                    add(buildJsonObject {
                        put("url", ref)
                        put("strength", KREA_DEFAULT_STYLE_REFERENCE_STRENGTH)
                    })
                } else if (ref is Map<*, *>) {
                    add(buildJsonObject {
                        for ((k, v) in ref) put(k.toString(), anyToJson(v))
                    })
                }
            }
        }
    }
    val moodboards = kwargs["moodboards"] as? List<*>
    if (!moodboards.isNullOrEmpty()) {
        putJsonArray("moodboards") { add(anyToJson(moodboards.first())) }
    }
}

/** Asal `_collect_style_refs` — sources + legacy refs, dedupe, cap 10. */
fun collectKreaStyleRefs(
    imageUrl: String?,
    referenceImageUrls: List<String>?,
    legacyRefs: Any?
): List<Any?> {
    val refs = mutableListOf<Any?>()
    refs.addAll(collectSourceImages(imageUrl, referenceImageUrls))
    if (legacyRefs is List<*>) {
        for (ref in legacyRefs) {
            if (ref is String) {
                if (ref.isNotBlank()) refs.add(ref.trim())
            } else if (ref != null) {
                refs.add(ref)
            }
        }
    }
    val seen = HashSet<String>()
    val deduped = mutableListOf<Any?>()
    for (r in refs) {
        if (r is String) {
            if (r in seen) continue
            seen.add(r)
        }
        deduped.add(r)
    }
    return deduped.take(KREA_MAX_STYLE_REFERENCES)
}

/** Asal `_resolve_creativity` — kwarg → config → "medium". */
fun resolveKreaCreativity(value: Any?, configValue: Any?): String {
    for (candidate in listOf(value, configValue)) {
        if (candidate is String && candidate.trim().lowercase() in KREA_VALID_CREATIVITY) {
            return candidate.trim().lowercase()
        }
    }
    return "medium"
}

/** Asal `_extract_result_url` — `result.urls[]` pehle, phir `result.url`. */
fun extractKreaResultUrl(job: JsonObject?): String? {
    val result = job?.get("result")?.jsonObject ?: return null
    val urls = result["urls"]?.jsonArray
    val candidates = mutableListOf<String?>()
    if (urls != null) for (u in urls) candidates.add(u.jsonPrimitive.contentOrNull)
    candidates.add(result["url"]?.jsonPrimitive?.contentOrNull)
    return candidates.firstOrNull { !it.isNullOrBlank() }?.trim()
}

/** Asal `_is_terminal` — terminal status ya `completed_at` backstop. */
fun kreaJobIsTerminal(job: JsonObject?): Boolean {
    if (job == null) return false
    val status = job["status"]?.jsonPrimitive?.contentOrNull
    return status in KREA_TERMINAL_STATES || job["completed_at"]?.jsonPrimitive?.contentOrNull != null
}

class KreaImageGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: ImageGenHttp,
    private val store: ImageGenImageStore,
    private val filesRoot: File,
    /** Test me poll sleep band karne ke liye (production me hamesha false). */
    private val noSleep: Boolean = false
) : StaticImageGenProvider(
    providerId = "krea",
    label = "Krea",
    models = KREA_IMAGE_GEN_MODELS,
    defaultModelId = KREA_IMAGE_GEN_DEFAULT_MODEL,
    setup = apiKeySetupSchema(
        name = "Krea", badge = "paid",
        tag = "Krea 2 foundation model — Medium (\$0.03), Large (\$0.06), Medium Turbo (\$0.015). Style transfer, moodboards, reference-guided generation. Direct key or managed Nous Subscription gateway.",
        key = "KREA_API_KEY", prompt = "Krea API key", url = "https://www.krea.ai/settings/api-tokens"
    )
) {
    override fun isAvailable(): Boolean = !secrets.getKey("krea").isNullOrBlank()

    override fun capabilities(): Map<String, Any?> = mapOf(
        "modalities" to listOf("text", "image"),
        "max_reference_images" to KREA_MAX_STYLE_REFERENCES,
        "supports_upscale" to true,
        "creative_controls" to listOf("creativity") + KREA_SLIDERS
    )

    private fun headers(authToken: String, managed: Boolean, jsonBody: Boolean): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Authorization"] = "Bearer $authToken"
        headers["User-Agent"] = KREA_USER_AGENT
        if (jsonBody) headers["Content-Type"] = "application/json"
        if (managed) headers["x-idempotency-key"] = UUID.randomUUID().toString()
        return headers
    }

    /** Asal `_submit_error_message` — `error.message` / `message` / `detail` / raw 300. */
    private fun submitErrorMessage(response: ImageGenHttpResponse): String {
        val fallback = response.body.take(300)
        return try {
            val body = ImageGenJson.parseToJsonElement(response.body).jsonObject
            val error = body["error"]?.jsonObject
            val message = error?.get("message")?.jsonPrimitive?.contentOrNull
                ?: body["message"]?.jsonPrimitive?.contentOrNull
                ?: body["detail"]?.jsonPrimitive?.contentOrNull
            message ?: fallback
        } catch (e: Exception) {
            fallback
        }
    }

    /** Asal `_poll_krea_job` — terminal hone tak poll; fatal par `onError` ka natija. */
    fun pollKreaJob(
        baseUrl: String, authToken: String, jobId: String,
        timeoutSeconds: Double = KREA_POLL_TIMEOUT_SECONDS,
        onError: ((String, Any?) -> ImageGenResult.Failure?)? = null
    ): JsonObject? {
        val jobUrl = "$baseUrl/jobs/$jobId"
        val pollHeaders = headers(authToken, managed = false, jsonBody = false)
        var intervalMs = KREA_POLL_INITIAL_INTERVAL_MS
        val deadline = System.currentTimeMillis() + (timeoutSeconds * 1000).toLong()
        var lastStatus: String? = null
        val enhance = onError == null

        fun giveUp(kind: String, detail: Any?): JsonObject? {
            if (onError == null) return null
            onError(kind, detail)
            return null
        }

        while (true) {
            if (!noSleep) Thread.sleep(intervalMs)
            intervalMs = minOf((intervalMs * KREA_POLL_BACKOFF).toLong(), KREA_POLL_MAX_INTERVAL_MS)
            val response: ImageGenHttpResponse
            try {
                response = http.get(jobUrl, pollHeaders, timeoutMs = 30_000L)
            } catch (e: java.net.SocketTimeoutException) {
                if (System.currentTimeMillis() >= deadline) return giveUp("timeout", e.message)
                continue
            } catch (e: java.io.IOException) {
                if (System.currentTimeMillis() >= deadline) return giveUp("timeout", e.message)
                continue
            } catch (e: Exception) {
                if (enhance) throw e
                if (System.currentTimeMillis() >= deadline) return giveUp("timeout", e.message)
                continue
            }
            if (!response.isSuccess) {
                val status = response.status
                if (status !in KREA_RETRYABLE_POLL_STATUSES || System.currentTimeMillis() >= deadline) {
                    return giveUp("http", status)
                }
                continue
            }
            val job = try {
                response.jsonObject()
            } catch (e: Exception) {
                if (System.currentTimeMillis() >= deadline) return giveUp("invalid_json", e.message)
                continue
            }
            if (job == null) {
                if (System.currentTimeMillis() >= deadline) return giveUp("invalid_json", "null body")
                continue
            }
            job["status"]?.jsonPrimitive?.contentOrNull?.let { lastStatus = it }
            if (kreaJobIsTerminal(job)) return job
            if (System.currentTimeMillis() >= deadline) return giveUp("deadline", lastStatus)
        }
    }

    /** Asal `_enhance_image` — best-effort Enhance pass, fail par null. */
    private fun enhanceImage(baseUrl: String, authToken: String, imageUrl: String, prompt: String, managed: Boolean): String? {
        val payload = buildJsonObject {
            put("image_url", imageUrl)
            put("image_scaling_factor", KREA_ENHANCE_SCALE_FACTOR)
            put("prompt", prompt)
        }
        return try {
            val (parsed, failure) = http.postJsonOrFailure(
                "$baseUrl$KREA_ENHANCE_PATH",
                headers(authToken, managed, jsonBody = true), payload,
                timeoutMs = 30_000L, label = "Krea"
            )
            if (failure != null) return null
            val jobId = parsed?.get("job_id")?.jsonPrimitive?.contentOrNull
            if (jobId.isNullOrBlank()) return null
            val job = pollKreaJob(baseUrl, authToken, jobId)
            if (job == null || job["status"]?.jsonPrimitive?.contentOrNull in setOf("failed", "cancelled")) return null
            extractKreaResultUrl(job)
        } catch (e: Exception) {
            null
        }
    }

    /** Local style refs ko data URI banao (kul 3 MB cap) — asal `_inline_local_style_refs`. */
    private fun inlineLocalStyleRefs(
        styleRefs: List<Any?>,
        fail: ImageGenErrorFactory
    ): Pair<List<Any?>, ImageGenResult.Failure?> {
        val inlined = mutableListOf<Any?>()
        var totalBytes = 0
        for (ref in styleRefs) {
            val source = (ref as? Map<*, *>)?.get("url") as? String
            if (source == null || source.lowercase().startsWith("http://") ||
                source.lowercase().startsWith("https://") || source.lowercase().startsWith("data:")
            ) {
                inlined.add(ref)
                continue
            }
            val path = resolveFilesRootFile(filesRoot, source)
            if (!path.path.startsWith(filesRoot.canonicalFile.path)) {
                return emptyList<Any?>() to fail.fail("Style reference path sandbox ke bahar hai: $source", "invalid_image_url")
            }
            if (!path.isFile) {
                return emptyList<Any?>() to fail.fail("Style reference image not found: $source", "invalid_image_url")
            }
            val data = try {
                path.inputStream().use { it.readNBytes(KREA_MAX_LOCAL_REFERENCE_BYTES - totalBytes + 1) }
            } catch (e: Exception) {
                return emptyList<Any?>() to fail.fail("Style reference image unreadable: $source (${e.message})", "invalid_image_url")
            }
            totalBytes += data.size
            if (totalBytes > KREA_MAX_LOCAL_REFERENCE_BYTES) {
                return emptyList<Any?>() to fail.fail(
                    "Local style reference images total over ${KREA_MAX_LOCAL_REFERENCE_BYTES / 1024.0 / 1024.0} MB; " +
                        "resize them or pass public URLs",
                    "source_too_large"
                )
            }
            val mime = when (path.extension.lowercase()) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                else -> "image/png"
            }
            val newRef = LinkedHashMap<String, Any?>()
            for ((k, v) in (ref as Map<*, *>)) newRef[k.toString()] = v
            newRef["url"] = "data:$mime;base64,${Base64.getEncoder().encodeToString(data)}"
            inlined.add(newRef)
        }
        return inlined to null
    }

    private fun upscaleRequested(explicit: Any?, meta: Map<String, Any?>): Boolean {
        if (explicit is Boolean) return explicit
        val cfgUpscale = config.section("krea")["upscale"]
        return if (cfgUpscale is Boolean) cfgUpscale else (meta["upscale"] as? Boolean ?: false)
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        val kreaAr = KREA_ASPECT_MAP[aspect] ?: "1:1"
        val styleRefs = collectKreaStyleRefs(
            request.imageUrl, request.referenceImageUrls, request.kwargs["image_style_references"]
        )
        if (prompt.isEmpty()) return ImageGenErrorFactory("krea", aspect).promptRequired()

        // Managed gateway Android par nahi — direct key hi rasta hai.
        val managedSelected = config.string(null, "provider") == "nous" ||
            (config.section(null)["use_gateway"] as? Boolean == true)
        val authToken = secrets.getKey("krea")?.trim() ?: ""
        if (authToken.isBlank()) {
            return ImageGenErrorFactory("krea", aspect).fail(
                "KREA_API_KEY not set. Run `hermes tools` → Image Generation → Krea to configure, " +
                    "get a key at https://www.krea.ai/settings/api-tokens, or sign in to a Nous account " +
                    "with the managed Krea gateway enabled (`hermes setup`).",
                "auth_required"
            )
        }
        if (managedSelected) {
            // Config me managed chuna hai par Android par woh rasta nahi — saaf batao.
            return ImageGenErrorFactory("krea", aspect).fail(
                "Managed Krea (Nous Subscription) Android app me nahi chalta — direct KREA_API_KEY istemal karo.",
                "unsupported_argument"
            )
        }
        val baseUrl = KREA_IMAGE_GEN_BASE_URL
        val (modelId, meta) = resolveStaticModel(
            KREA_IMAGE_GEN_MODELS, KREA_IMAGE_GEN_DEFAULT_MODEL,
            envVar = "KREA_IMAGE_MODEL", configKey = "krea",
            explicit = request.model, config = config.topSection()
        )
        val creativity = resolveKreaCreativity(request.kwargs["creativity"], config.section("krea")["creativity"])
        val fail = ImageGenErrorFactory("krea", aspect, model = modelId, prompt = prompt)
        val payload = buildKreaPayload(prompt, kreaAr, creativity, styleRefs, request.kwargs)

        // LoRAs/moodboards managed gateway par reject hote hain — direct rasta par allowed hain.
        val inlinedRefs: List<Any?>
        if (payload.containsKey("image_style_references")) {
            val refs = payload["image_style_references"]?.jsonArray
                ?.map { element ->
                    val obj = element.jsonObject
                    obj.entries.associate { it.key to jsonToAny(it.value) }
                } ?: emptyList()
            val (inlined, err) = inlineLocalStyleRefs(refs, fail)
            if (err != null) return err
            inlinedRefs = inlined
        } else {
            inlinedRefs = emptyList()
        }
        val finalPayload = buildKreaPayload(prompt, kreaAr, creativity, inlinedRefs, request.kwargs)

        // 1. Submit job.
        val modelPath = (meta["path"] as? String) ?: "medium"
        val (submitBody, submitFailure) = http.postJsonOrFailure(
            "$baseUrl/generate/image/krea/krea-2/$modelPath",
            headers(authToken, managed = false, jsonBody = true), finalPayload,
            timeoutMs = 30_000L, label = "Krea",
            errorMessage = { resp -> submitErrorMessage(resp) }
        )
        if (submitFailure != null) {
            if (submitFailure.kind == "timeout") return fail.fail("Krea submit timed out (30s)", "timeout")
            if (submitFailure.kind == "invalid_json") {
                return fail.fail("Krea returned invalid JSON on submit: ${submitFailure.message}", "invalid_response")
            }
            return fail.fail(submitFailure.error, "api_error")
        }
        val jobId = submitBody?.get("job_id")?.jsonPrimitive?.contentOrNull
        if (jobId.isNullOrBlank()) {
            return fail.fail("Krea submit response missing job_id", "invalid_response")
        }

        // 2. Poll.
        var pollError: ImageGenResult.Failure? = null
        val job = pollKreaJob(baseUrl, authToken, jobId) { kind, detail ->
            val (errorType, message) = kreaPollFailureMessage(kind, jobId, detail)
            pollError = fail.fail(message, errorType)
            pollError
        }
        if (pollError != null) return pollError!!
        if (job == null) return fail.fail("Krea returned non-dict job body", "invalid_response")

        // 3. Terminal — result URL.
        if (job["status"]?.jsonPrimitive?.contentOrNull == "failed") {
            val err = job["result"]?.jsonObject?.get("error")?.jsonPrimitive?.contentOrNull
            return fail.fail("Krea job $jobId failed: ${err ?: "unknown error"}", "api_error")
        }
        if (job["status"]?.jsonPrimitive?.contentOrNull == "cancelled") {
            return fail.fail("Krea job $jobId was cancelled", "cancelled")
        }
        var resultImageUrl = extractKreaResultUrl(job)
            ?: return fail.fail("Krea result contained no image URL", "empty_response")

        // Krea Enhance pass — best-effort.
        var upscaled = false
        if (upscaleRequested(request.kwargs["upscale"], meta)) {
            val enhanced = enhanceImage(baseUrl, authToken, resultImageUrl, prompt, managed = false)
            if (enhanced != null) {
                resultImageUrl = enhanced
                upscaled = true
            }
        }

        val imageRef = try {
            store.saveUrl(resultImageUrl, prefix = "krea_$modelId", http = http).absolutePath
        } catch (e: Exception) {
            resultImageUrl
        }
        val extra = LinkedHashMap<String, Any?>()
        extra["krea_aspect_ratio"] = kreaAr
        extra["resolution"] = KREA_DEFAULT_RESOLUTION
        extra["creativity"] = creativity
        extra["job_id"] = jobId
        extra["upscaled"] = upscaled
        if (upscaled) extra["upscale_factor"] = KREA_ENHANCE_SCALE_FACTOR
        job["completed_at"]?.jsonPrimitive?.contentOrNull?.let { extra["completed_at"] = it }
        return ImageGenResult.Success(
            image = imageRef, model = modelId, prompt = prompt, aspectRatio = aspect,
            provider = "krea", modality = if (styleRefs.isNotEmpty()) "image" else "text", extra = extra
        )
    }
}
