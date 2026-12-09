package com.hermes.agent.plugins

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.UUID

/**
 * FAL.ai image generation backend — PARITY_LIST §12
 * (`plugins/image_gen/fal/__init__.py` + `tools/image_generation_tool.py`
 * + `tools/image_generation_catalog.py`).
 *
 * FAL plugin asal `tools.image_generation_tool` ko delegate karta hai
 * (ek hi FAL code path); yaha wahi pipeline Kotlin me hai: catalog →
 * payload → queue submit → poll → format (+ Clarity upscale chain).
 *
 * Android badlav (saaf likhe):
 * - **`fal-client` SDK ki jagah seedha queue REST API** —
 *   `POST https://queue.fal.run/{model}` (submit) →
 *   `GET …/requests/{id}/status` (poll) →
 *   `GET …/requests/{id}/response` (natija). `Key <FAL_KEY>` auth.
 * - **Managed Nous gateway nahi** — direct `FAL_KEY` hi rasta hai
 *   (Keystore slot `fal`).
 * - **Natija local save hota hai** — asal FAL plugin bare URL lautata
 *   hai; Android par URL expire ho jati hai, isliye pehli tasveer
 *   `agent-files/images/` me save hoti hai (fail par bare URL).
 * - Poll `delay` se hai (cancellable) — asal `_wait_fal_result` ka
 *   interrupt-aware wait.
 */

/** Asal `_SIZE_KEY_BY_STYLE`. */
val FAL_SIZE_KEY_BY_STYLE: Map<String, String> = mapOf(
    "image_size_preset" to "image_size",
    "gpt_literal" to "image_size",
    "aspect_ratio" to "aspect_ratio"
)

/** Asal `_PASSTHROUGH_KWARGS` (FAL plugin se tool tak). */
val FAL_PASSTHROUGH_KWARGS: List<String> = listOf(
    "num_inference_steps", "guidance_scale", "num_images", "output_format", "seed", "upscale"
)

/**
 * Asal `_build_payload` — text-to-image / edit payload (`image_urls`
 * select karta hai edit mode): defaults + native size spec + overrides,
 * model whitelist se filter. `prompt` (aur edit par source-image key)
 * whitelist gap se bach jate hain — har FAL endpoint ko woh chahiye.
 */
fun buildFalPayload(
    modelId: String,
    prompt: String,
    aspectRatio: String,
    seed: Int? = null,
    overrides: Map<String, Any?> = emptyMap(),
    imageUrls: List<String>? = null
): Map<String, Any?> {
    val meta = FAL_MODELS[modelId] ?: throw IllegalArgumentException("Unknown FAL model '$modelId'")
    val edit = imageUrls != null
    val supports = if (edit) (meta.editSupports ?: emptySet()) else meta.supports
    val sizes = meta.sizes
    val aspect = (aspectRatio.lowercase().trim()).let { if (it in sizes) it else IMAGE_GEN_DEFAULT_ASPECT }
    val payload = LinkedHashMap<String, Any?>()
    payload.putAll(meta.defaults)
    payload["prompt"] = prompt.trim()
    val required = HashSet<String>()
    required.add("prompt")
    if (edit) {
        val imageParam = meta.editImageParam ?: "image_urls"
        val urls = imageUrls ?: emptyList()
        payload[imageParam] = if (imageParam != "image_urls") urls.first() else urls.toList()
        required.add(imageParam)
    }
    val sizeKey = FAL_SIZE_KEY_BY_STYLE[meta.sizeStyle]
    if (sizeKey == null && !edit) throw IllegalArgumentException("Unknown size_style: '${meta.sizeStyle}'")
    if (sizeKey != null && (!edit || sizeKey in supports)) {
        payload[sizeKey] = sizes[aspect]
    }
    if (seed != null) payload["seed"] = seed
    for ((k, v) in overrides) {
        if (v != null) payload[k] = v
    }
    return payload.filterKeys { it in supports || it in required }
}

/** Asal `_build_fal_payload` / `_build_fal_edit_payload` (thin wrappers). */
fun buildFalTextPayload(
    modelId: String, prompt: String, aspectRatio: String = IMAGE_GEN_DEFAULT_ASPECT,
    seed: Int? = null, overrides: Map<String, Any?> = emptyMap()
): Map<String, Any?> = buildFalPayload(modelId, prompt, aspectRatio, seed, overrides, imageUrls = null)

fun buildFalEditPayload(
    modelId: String, prompt: String, imageUrls: List<String>,
    aspectRatio: String = IMAGE_GEN_DEFAULT_ASPECT,
    seed: Int? = null, overrides: Map<String, Any?> = emptyMap()
): Map<String, Any?> = buildFalPayload(modelId, prompt, aspectRatio, seed, overrides, imageUrls = imageUrls)

/**
 * Asal `_prepare_fal_request` — validate karke `(endpoint, arguments)`;
 * galti par user-facing sandesh ke saath `IllegalArgumentException`.
 */
fun prepareFalRequest(
    modelId: String,
    prompt: String,
    aspectRatio: String,
    seed: Int?,
    overrides: Map<String, Any?>,
    sourceImages: List<String>,
    hasBackend: Boolean
): Pair<String, Map<String, Any?>> {
    val meta = FAL_MODELS[modelId] ?: throw IllegalArgumentException("Unknown FAL model '$modelId'")
    if (prompt.isBlank()) throw IllegalArgumentException(IMAGE_GEN_PROMPT_REQUIRED)
    if (!hasBackend) {
        throw IllegalArgumentException(
            "Image generation is unavailable in this environment.\n\nMissing requirements:\n" +
                "  - FAL_KEY is not set"
        )
    }
    val editEndpoint = meta.editEndpoint
    if (sourceImages.isNotEmpty() && editEndpoint == null) {
        throw IllegalArgumentException(
            "Model '${meta.display}' ($modelId) is not capable of image-to-image / editing. " +
                "Provide a text-only prompt (omit image_url), or switch to an edit-capable model " +
                "via `hermes tools` → Image Generation."
        )
    }
    val aspectLc = aspectRatio.lowercase().trim().let {
        if (it in setOf("landscape", "square", "portrait")) it else IMAGE_GEN_DEFAULT_ASPECT
    }
    val cleanOverrides = overrides.filterValues { it != null }
    if (sourceImages.isNotEmpty()) {
        val maxRefs = meta.maxReferenceImages ?: 1
        val clamped = if (maxRefs > 0) sourceImages.take(maxRefs) else sourceImages
        val arguments = buildFalEditPayload(modelId, prompt, clamped, aspectLc, seed = seed, overrides = cleanOverrides)
        return editEndpoint!! to arguments
    }
    val arguments = buildFalTextPayload(modelId, prompt, aspectLc, seed = seed, overrides = cleanOverrides)
    return modelId to arguments
}

/** FAL queue submit ka natija — `request_id` + status/response URLs. */
data class FalQueueSubmission(
    val requestId: String,
    val statusUrl: String,
    val responseUrl: String
)

/** Asal `_resolve_fal_model` — config model, unknown → warn + default. */
fun resolveFalModelId(configModel: String?): Pair<String, FalModelEntry> {
    var modelId = configModel?.trim()?.takeIf { it.isNotEmpty() }
    if (modelId != null && modelId !in FAL_MODELS) modelId = null
    modelId = modelId ?: FAL_DEFAULT_MODEL
    return modelId to FAL_MODELS.getValue(modelId)
}

class FalImageGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: ImageGenHttp,
    private val store: ImageGenImageStore,
    /** Test me poll sleep band karne ke liye. */
    private val noSleep: Boolean = false
) : StaticImageGenProvider(
    providerId = "fal",
    label = "FAL.ai",
    setup = apiKeySetupSchema(
        name = "FAL.ai", badge = "paid",
        tag = "Pick from flux-2-klein, flux-2-pro, gpt-image, nano-banana-2, nano-banana-pro, etc. — text-to-image & image editing",
        key = "FAL_KEY", prompt = "FAL API key", url = "https://fal.ai/dashboard/keys"
    )
) {
    override fun isAvailable(): Boolean = !secrets.getKey("fal").isNullOrBlank()

    override fun listModels(): List<Map<String, Any?>> {
        val models = LinkedHashMap<String, Map<String, Any?>>()
        for ((id, meta) in FAL_MODELS) {
            models[id] = mapOf(
                "display" to meta.display, "speed" to meta.speed,
                "strengths" to meta.strengths, "price" to meta.price
            )
        }
        return catalogRows(models)
    }

    override fun defaultModel(): String? = FAL_DEFAULT_MODEL

    override fun capabilities(): Map<String, Any?> {
        val (modelId, meta) = resolveFalModel()
        return try {
            if (meta.editEndpoint != null) {
                mapOf(
                    "modalities" to listOf("text", "image"),
                    "max_reference_images" to (meta.maxReferenceImages ?: 1),
                    "supports_upscale" to true
                )
            } else {
                mapOf(
                    "modalities" to listOf("text"), "max_reference_images" to 0,
                    "supports_upscale" to true
                )
            }
        } catch (e: Exception) {
            mapOf("modalities" to listOf("text"), "max_reference_images" to 0)
        }
    }

    /** Asal `_resolve_fal_model` — config model, unknown → warn + default. */
    fun resolveFalModel(): Pair<String, FalModelEntry> =
        resolveFalModelId(config.string(null, "model"))

    private fun falHeaders(): Map<String, String> {
        val key = secrets.getKey("fal")?.trim() ?: ""
        return mapOf(
            "Authorization" to "Key $key",
            "Content-Type" to "application/json",
            "x-idempotency-key" to UUID.randomUUID().toString()
        )
    }

    /** Queue submit — asal `_submit_fal_request` (direct-key rasta). */
    fun submitFalRequest(model: String, arguments: Map<String, Any?>): FalQueueSubmission {
        val body = buildJsonObject {
            put("input", buildJsonObject {
                for ((k, v) in arguments) put(k, anyToJson(v))
            })
        }
        val response = http.postJson(
            "https://queue.fal.run/$model", falHeaders(),
            ImageGenJson.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), body),
            readTimeoutMs = 60_000L
        )
        if (!response.isSuccess) {
            val message = response.jsonObject()?.get("detail")?.jsonPrimitive?.contentOrNull
                ?: response.body.take(300)
            throw IllegalStateException("FAL submit failed (HTTP ${response.status}): $message")
        }
        val obj = response.jsonObject()
            ?: throw IllegalStateException("FAL submit returned invalid JSON")
        val requestId = obj["request_id"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("FAL submit response missing request_id")
        val statusUrl = obj["status_url"]?.jsonPrimitive?.contentOrNull
            ?: "https://queue.fal.run/$model/requests/$requestId/status"
        val responseUrl = obj["response_url"]?.jsonPrimitive?.contentOrNull
            ?: "https://queue.fal.run/$model/requests/$requestId/response"
        return FalQueueSubmission(requestId, statusUrl, responseUrl)
    }

    /** Queue poll — asal `_wait_fal_result` (status COMPLETED → response). */
    suspend fun waitFalResult(submission: FalQueueSubmission, timeoutMs: Long = 300_000L): JsonObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val statusResp = http.get(submission.statusUrl, falHeaders(), timeoutMs = 30_000L)
            if (!statusResp.isSuccess) {
                throw IllegalStateException("FAL status check failed (HTTP ${statusResp.status})")
            }
            val statusObj = statusResp.jsonObject()
                ?: throw IllegalStateException("FAL status returned invalid JSON")
            val status = statusObj["status"]?.jsonPrimitive?.contentOrNull ?: ""
            when (status) {
                "COMPLETED" -> {
                    val resp = http.get(submission.responseUrl, falHeaders(), timeoutMs = 60_000L)
                    if (!resp.isSuccess) {
                        throw IllegalStateException("FAL response fetch failed (HTTP ${resp.status})")
                    }
                    return resp.jsonObject()
                        ?: throw IllegalStateException("FAL response was invalid JSON")
                }
                "FAILED", "CANCELLED" -> {
                    val reason = statusObj["error"]?.jsonPrimitive?.contentOrNull
                        ?: statusObj["logs"]?.jsonArray?.joinToString("\n") {
                            it.jsonObject["message"]?.jsonPrimitive?.contentOrNull ?: ""
                        } ?: status
                    throw IllegalStateException("FAL job $status: $reason")
                }
                else -> {
                    if (System.currentTimeMillis() >= deadline) {
                        throw IllegalStateException("FAL job did not complete within ${timeoutMs / 1000}s")
                    }
                    if (!noSleep) delay(2000L)
                }
            }
        }
    }

    /** Asal `_upscale_image` — Clarity Upscaler; fail par null (caller original rakhta hai). */
    private suspend fun upscaleImage(imageUrl: String, originalPrompt: String): Map<String, Any?>? {
        return try {
            val arguments = mapOf<String, Any?>(
                "image_url" to imageUrl,
                "prompt" to "$FAL_UPSCALER_DEFAULT_PROMPT, ${originalPrompt.trim()}",
                "upscale_factor" to FAL_UPSCALER_FACTOR,
                "negative_prompt" to FAL_UPSCALER_NEGATIVE_PROMPT,
                "creativity" to FAL_UPSCALER_CREATIVITY,
                "resemblance" to FAL_UPSCALER_RESEMBLANCE,
                "guidance_scale" to FAL_UPSCALER_GUIDANCE_SCALE,
                "num_inference_steps" to FAL_UPSCALER_NUM_INFERENCE_STEPS,
                "enable_safety_checker" to FAL_UPSCALER_SAFETY_CHECKER
            )
            val submission = submitFalRequest(FAL_UPSCALER_MODEL, arguments)
            val result = waitFalResult(submission)
            val image = result["image"]?.jsonObject ?: return null
            val url = image["url"]?.jsonPrimitive?.contentOrNull ?: return null
            mapOf(
                "url" to url,
                "width" to (image["width"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0),
                "height" to (image["height"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0),
                "upscaled" to true,
                "upscale_factor" to FAL_UPSCALER_FACTOR
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Asal `_format_images` — natija normalize + optional upscale chain. */
    private suspend fun formatImages(
        images: List<JsonObject>, shouldUpscale: Boolean, prompt: String
    ): List<Map<String, Any?>> {
        val formatted = mutableListOf<Map<String, Any?>>()
        for (img in images) {
            val url = img["url"]?.jsonPrimitive?.contentOrNull ?: continue
            if (shouldUpscale) {
                val upscaled = upscaleImage(url, prompt)
                if (upscaled != null) {
                    formatted.add(upscaled)
                    continue
                }
            }
            formatted.add(
                mapOf(
                    "url" to url,
                    "width" to (img["width"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0),
                    "height" to (img["height"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0),
                    "upscaled" to false
                )
            )
        }
        return formatted
    }

    override suspend fun generate(request: ImageGenRequest): ImageGenResult {
        val prompt = request.prompt.trim()
        val aspect = resolveAspectRatio(request.aspectRatio)
        val fail = ImageGenErrorFactory("fal", aspect)
        if (prompt.isEmpty()) return fail.promptRequired()
        val (modelId, meta) = resolveFalModel()
        val failWithModel = ImageGenErrorFactory("fal", aspect, model = modelId, prompt = prompt)
        val refs = mutableListOf<String>()
        if (!request.imageUrl.isNullOrBlank()) refs.add(request.imageUrl.trim())
        request.referenceImageUrls?.let { refs.addAll(it.filter { s -> s.isNotBlank() }.map { s -> s.trim() }) }
        val useEdit = refs.isNotEmpty() && meta.editEndpoint != null
        val modality = if (useEdit) "image" else "text"
        val overrides = LinkedHashMap<String, Any?>()
        for (key in FAL_PASSTHROUGH_KWARGS) {
            if (key == "upscale") continue
            val value = request.kwargs[key]
            if (value != null) overrides[key] = value
        }
        val seed = (request.kwargs["seed"] as? Number)?.toInt()
        val endpoint: String
        val arguments: Map<String, Any?>
        try {
            val prepared = prepareFalRequest(
                modelId, prompt, aspect, seed, overrides, refs, hasBackend = isAvailable()
            )
            endpoint = prepared.first
            arguments = prepared.second
        } catch (e: IllegalArgumentException) {
            return failWithModel.fail(e.message ?: "Invalid FAL request", "invalid_argument")
        }
        val result: JsonObject
        try {
            val submission = submitFalRequest(endpoint, arguments)
            result = waitFalResult(submission)
        } catch (e: Exception) {
            return failWithModel.fail("Error generating image: ${e.message}", e::class.simpleName ?: "api_error")
        }
        val images = result["images"]?.jsonArray?.mapNotNull {
            try {
                it.jsonObject
            } catch (e: Exception) {
                null
            }
        } ?: return failWithModel.fail("Invalid response from FAL.ai API — no images returned", "invalid_response")
        if (images.isEmpty()) {
            return failWithModel.fail("No images were generated", "empty_response")
        }
        val upscaleArg = request.kwargs["upscale"] as? Boolean
        val shouldUpscale = if (upscaleArg != null) upscaleArg else (meta.upscale && !useEdit)
        val formatted = formatImages(images, shouldUpscale, prompt)
        if (formatted.isEmpty()) {
            return failWithModel.fail("No valid image URLs returned from API", "empty_response")
        }
        val first = formatted[0]
        val firstUrl = first["url"] as String
        val imageRef = try {
            store.saveUrl(firstUrl, prefix = "fal_$modelId", http = http).absolutePath
        } catch (e: Exception) {
            firstUrl
        }
        val extra = LinkedHashMap<String, Any?>()
        extra["upscaled"] = (first["upscaled"] as? Boolean) ?: false
        extra["modality"] = modality
        if (formatted.size > 1) {
            extra["additional_images"] = formatted.drop(1).mapNotNull { it["url"] as? String }
        }
        return ImageGenResult.Success(
            image = imageRef, model = modelId, prompt = prompt, aspectRatio = aspect,
            provider = "fal", modality = modality, extra = extra
        )
    }
}
