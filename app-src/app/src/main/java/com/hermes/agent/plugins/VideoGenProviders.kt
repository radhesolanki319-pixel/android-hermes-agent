package com.hermes.agent.plugins

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Video generation providers — PARITY_LIST §12 (fal / xai / deepinfra /
 * openrouter, `plugins/video_gen/`).
 *
 * Asal roop: `plugins/video_gen/fal/__init__.py`,
 * `plugins/video_gen/xai/__init__.py`,
 * `plugins/video_gen/deepinfra/__init__.py`,
 * `plugins/video_gen/openrouter/__init__.py` (+ ABC
 * `agent/video_gen_provider.py` — contract `VideoGenContract.kt` me).
 *
 * Android roop — teen badlav, saaf likhe:
 * - **Python SDKs ki jagah seedha REST** — `fal-client` / `requests` /
 *   `openai` SDK nahi; har provider wahi JSON bhejta/padh ta hai.
 *   FAL queue API seedha `queue.fal.run` se (image-gen wala roop).
 * - **Secrets sirf Keystore se** — `ImageGenSecrets.getKey(slot)`
 *   (fal/xai/deepinfra/openrouter) + xAI OAuth token; Nous managed
 *   gateway nahi (subscription chahiye hoti hai) — us rasta chune par
 *   saaf galti. Koi key code me nahi, koi default model/key nahi.
 * - **`FAL_VIDEO_MODEL` env nahi** — Android par env nahi hota;
 *   family ka chunav: tool `model=` → `video_gen.fal.model` →
 *   `video_gen.model` → default `pixverse-v6`.
 *
 * Test ke liye: koi `android.*` import nahi — pure JVM (kotlinc) se
 * compile hoti hai. HTTP `VideoGenHttp` se (fake lagakar oracle test).
 */

// ===========================================================================
// FAL (`plugins/video_gen/fal/`)
// ===========================================================================

/** FAL family — asal `_family()` ka roop. */
data class FalVideoFamily(
    val display: String,
    val speed: String,
    val tier: String,
    val strengths: String,
    val textEndpoint: String?,
    val imageEndpoint: String?,
    val aspectRatios: List<String>? = null,
    val resolutions: List<String>? = null,
    val durations: Pair<Int, Int>? = null,
    val durationEnum: List<Int>? = null,
    val durationCapByResolution: Map<String, Int> = emptyMap(),
    val durationInt: Boolean = false,
    val durationSuffix: String = "",
    val audio: Boolean = false,
    val audioNative: Boolean = false,
    val negative: Boolean = false,
    val seed: Boolean = false,
    val imageParamKey: String? = null,
    val imageDropKeys: List<String> = emptyList(),
    val audioParamKey: String? = null,
    val resolutionAliases: Map<String, String> = emptyMap(),
    val staticPayload: Map<String, Any?> = emptyMap()
)

private val FAL_SIX_ASPECTS: List<String> = listOf("21:9", "16:9", "4:3", "1:1", "3:4", "9:16")

private val FAL_H3_ALIASES: Map<String, String> = mapOf(
    "480p" to "768P", "540p" to "768P", "720p" to "768P", "768p" to "768P",
    "1080p" to "2K", "2k" to "2K", "4k" to "4K", "2160p" to "4K"
)
private val FAL_H3_MAX_ALIASES: Map<String, String> = mapOf(
    "480p" to "480P", "540p" to "480P", "720p" to "768P", "768p" to "768P",
    "1080p" to "768P", "2k" to "768P", "4k" to "768P", "2160p" to "768P"
)
private val FAL_H3_MAX_TURBO_ALIASES: Map<String, String> = mapOf(
    "480p" to "480P", "540p" to "480P", "720p" to "768P", "768p" to "768P",
    "1080p" to "1080P", "2k" to "1080P", "4k" to "1080P", "2160p" to "1080P"
)

/** Asal `FAL_FAMILIES` hu-ba-hu (20 families). */
val FAL_VIDEO_FAMILIES: Map<String, FalVideoFamily> = mapOf(
    "ltx-2.3" to FalVideoFamily(
        "LTX 2.3 (22B)", "~30-60s", "cheap",
        "22B model with native audio generation. Affordable.",
        "fal-ai/ltx-2.3-22b/text-to-video", "fal-ai/ltx-2.3-22b/image-to-video",
        audio = true, negative = true, seed = true
    ),
    "ltx-2.5" to FalVideoFamily(
        "LTX 2.5", "~30-90s", "cheap",
        "Lightricks open-source audio-video model. Native audio, up to 20s / 4K (i2v), camera-motion presets.",
        "lightricks/ltx-2.5/text-to-video/fast", "lightricks/ltx-2.5/image-to-video/fast",
        durationInt = true, aspectRatios = listOf("16:9", "9:16"),
        resolutions = listOf("720p", "1080p", "1440p", "2160p"),
        resolutionAliases = mapOf("2k" to "1440p", "4k" to "2160p"),
        durations = 6 to 20, durationEnum = (6..20 step 2).toList(),
        durationCapByResolution = mapOf("1440p" to 10, "2160p" to 10), audio = true
    ),
    "pixverse-v6" to FalVideoFamily(
        "Pixverse v6", "~30-90s", "cheap",
        "Affordable. Negative prompts. 1-15s durations.",
        "fal-ai/pixverse/v6/text-to-video", "fal-ai/pixverse/v6/image-to-video",
        resolutions = listOf("360p", "540p", "720p", "1080p"),
        durations = 1 to 15, audio = true, negative = true, seed = true
    ),
    "seedance-2.0-mini" to FalVideoFamily(
        "Seedance 2.0 Mini", "~30-90s", "cheap",
        "ByteDance. Faster/cheaper Seedance tier, audio + lip-sync, 4-15s.",
        "bytedance/seedance-2.0/mini/text-to-video", "bytedance/seedance-2.0/mini/image-to-video",
        aspectRatios = FAL_SIX_ASPECTS, resolutions = listOf("480p", "720p"),
        durations = 4 to 15, audio = true
    ),
    "veo3.1" to FalVideoFamily(
        "Veo 3.1", "~60-120s", "premium",
        "Google DeepMind. Cinematic, native audio, strong prompt adherence.",
        "fal-ai/veo3.1", "fal-ai/veo3.1/image-to-video",
        aspectRatios = listOf("16:9", "9:16"), resolutions = listOf("720p", "1080p", "4k"),
        durations = 4 to 8, durationEnum = listOf(4, 6, 8),
        durationSuffix = "s", audio = true, negative = true, seed = true
    ),
    "seedance-2.0" to FalVideoFamily(
        "Seedance 2.0", "~60-120s", "premium",
        "ByteDance. Cinematic, synchronized audio + lip-sync, 4-15s.",
        "bytedance/seedance-2.0/text-to-video", "bytedance/seedance-2.0/image-to-video",
        aspectRatios = FAL_SIX_ASPECTS, resolutions = listOf("480p", "720p", "1080p"),
        durations = 4 to 15, audio = true
    ),
    "seedance-2.5" to FalVideoFamily(
        "Seedance 2.5", "~60-180s", "premium",
        "ByteDance flagship. Native 30s single-pass, audio in the same latent space, lip-sync.",
        "bytedance/seedance-2.5/text-to-video", "bytedance/seedance-2.5/image-to-video",
        aspectRatios = FAL_SIX_ASPECTS, imageDropKeys = listOf("aspect_ratio"),
        resolutions = listOf("480p", "720p"), durations = 4 to 30, audio = true
    ),
    "minimax-h3" to FalVideoFamily(
        "MiniMax H3", "~60-180s", "premium",
        "MiniMax frontier. Native 2K (up to 4K), 5-15s, seven aspect ratios.",
        "minimax/h3/text-to-video", "minimax/h3/image-to-video",
        durationInt = true, imageDropKeys = listOf("aspect_ratio"),
        aspectRatios = FAL_SIX_ASPECTS, resolutions = listOf("768P", "2K", "4K"),
        resolutionAliases = FAL_H3_ALIASES, durations = 5 to 15, audioNative = true
    ),
    "minimax-h3-max" to FalVideoFamily(
        "MiniMax H3 Max (fal post-train)", "~5-30s", "premium",
        "fal's post-trained MiniMax H3. Top-ranked quality/prompt adherence/aesthetics, 768p in seconds, 5-15s.",
        "minimax/h3-max/text-to-video", "minimax/h3-max/image-to-video",
        durationInt = true, imageDropKeys = listOf("aspect_ratio"),
        aspectRatios = FAL_SIX_ASPECTS, resolutions = listOf("480P", "768P"),
        resolutionAliases = FAL_H3_MAX_ALIASES, durations = 5 to 15,
        staticPayload = mapOf("prompt_expansion_mode" to "balanced"),
        audioNative = true, seed = true
    ),
    "minimax-h3-max-turbo" to FalVideoFamily(
        "MiniMax H3 Max Turbo (fal post-train)", "~5-20s", "premium",
        "fal's throughput-tuned H3 Max variant. Near-Max quality at a fraction of the price/latency, 480P-1080P, 5-15s.",
        "minimax/h3-max-turbo/text-to-video", "minimax/h3-max-turbo/image-to-video",
        durationInt = true, imageDropKeys = listOf("aspect_ratio"),
        aspectRatios = FAL_SIX_ASPECTS, resolutions = listOf("480P", "768P", "1080P"),
        resolutionAliases = FAL_H3_MAX_TURBO_ALIASES, durations = 5 to 15,
        staticPayload = mapOf("prompt_expansion_mode" to "balanced"),
        audioNative = true, seed = true
    ),
    "flux-3" to FalVideoFamily(
        "FLUX 3 (via FAL)", "~60-120s", "premium",
        "Black Forest Labs frontier video. Native audio, 5-20s, 8 aspect ratios.",
        "blackforestlabs/flux-3/text-to-video", "blackforestlabs/flux-3/image-to-video",
        durationInt = true,
        aspectRatios = listOf("21:9", "2:1", "16:9", "4:3", "1:1", "3:4", "9:16"),
        resolutions = listOf("720p", "1080p"), durations = 5 to 20, audio = true
    ),
    "grok-imagine-1.5" to FalVideoFamily(
        "Grok Imagine 1.5 (via FAL)", "~30-90s", "premium",
        "xAI. Fast stylized video with audio, 1-15s, cheap per second.",
        "xai/grok-imagine-video/v1.5/text-to-video", "xai/grok-imagine-video/v1.5/image-to-video",
        durationInt = true, imageDropKeys = listOf("aspect_ratio"),
        aspectRatios = listOf("16:9", "4:3", "3:2", "1:1", "2:3", "3:4", "9:16"),
        resolutions = listOf("480p", "720p", "1080p"), durations = 1 to 15, audioNative = true
    ),
    "gemini-omni-flash" to FalVideoFamily(
        "Gemini Omni Flash 1.1 (via FAL)", "~60-120s", "premium",
        "Google. Text & image to video with native audio, physics-grounded motion, up to 4K, 3-10s.",
        "google/gemini-omni-flash/v1.1/text-to-video", "google/gemini-omni-flash/v1.1/image-to-video",
        durationInt = true, aspectRatios = listOf("16:9", "9:16"),
        resolutions = listOf("360p", "720p", "1080p", "4k"), durations = 3 to 10,
        audioNative = true
    ),
    "kling-v3" to FalVideoFamily(
        "Kling 3.0 (Standard)", "~60-180s", "premium",
        "Kuaishou frontier core model. Cinematic motion, native audio, 3-15s.",
        "fal-ai/kling-video/v3/standard/text-to-video", "fal-ai/kling-video/v3/standard/image-to-video",
        imageParamKey = "start_image_url", imageDropKeys = listOf("aspect_ratio"),
        aspectRatios = listOf("16:9", "9:16", "1:1"), durations = 3 to 15,
        audio = true, negative = true
    ),
    "kling-v3-pro" to FalVideoFamily(
        "Kling 3.0 Pro", "~60-180s", "premium",
        "Kling 3.0 top quality tier. Cinematic motion, native audio, 3-15s.",
        "fal-ai/kling-video/v3/pro/text-to-video", "fal-ai/kling-video/v3/pro/image-to-video",
        imageParamKey = "start_image_url", imageDropKeys = listOf("aspect_ratio"),
        aspectRatios = listOf("16:9", "9:16", "1:1"), durations = 3 to 15,
        audio = true, negative = true
    ),
    "kling-v3-4k" to FalVideoFamily(
        "Kling v3 4K", "~120-300s", "premium",
        "4K output, native audio (Chinese/English), 3-15s.",
        "fal-ai/kling-video/v3/4k/text-to-video", "fal-ai/kling-video/v3/4k/image-to-video",
        imageParamKey = "start_image_url", aspectRatios = listOf("16:9", "9:16", "1:1"),
        durations = 3 to 15, audio = true, negative = true, seed = true
    ),
    "kling-o3" to FalVideoFamily(
        "Kling O3 (Standard)", "~60-180s", "premium",
        "Kuaishou frontier. Multi-shot native storytelling, optional audio, 3-15s.",
        "fal-ai/kling-video/o3/standard/text-to-video", "fal-ai/kling-video/o3/standard/image-to-video",
        imageDropKeys = listOf("aspect_ratio"), aspectRatios = listOf("16:9", "9:16", "1:1"),
        durations = 3 to 15, audio = true
    ),
    "wan-3.0" to FalVideoFamily(
        "Wan 3.0", "~60-180s", "premium",
        "Alibaba latest gen. 2-30s clips, native audio, up to 1080p, lip-sync.",
        "alibaba/wan-3.0/text-to-video", "alibaba/wan-3.0/image-to-video",
        imageParamKey = "start_image_url", durationInt = true, audioParamKey = "audio",
        aspectRatios = listOf("16:9", "4:3", "1:1", "3:4", "9:16"),
        resolutions = listOf("480p", "720p", "1080p"), durations = 2 to 30,
        audio = true, seed = true
    ),
    "wan-3.0-prime" to FalVideoFamily(
        "Wan 3.0 Prime", "~60-180s", "premium",
        "Alibaba premium tier. Faster iteration, higher fidelity, 2-30s, native audio.",
        "alibaba/wan-3.0-prime/text-to-video", "alibaba/wan-3.0-prime/image-to-video",
        imageParamKey = "start_image_url", durationInt = true, audioParamKey = "audio",
        aspectRatios = listOf("16:9", "4:3", "1:1", "3:4", "9:16"),
        resolutions = listOf("480p", "720p", "1080p"), durations = 2 to 30,
        audio = true, seed = true
    ),
    "happy-horse" to FalVideoFamily(
        "Happy Horse 1.1", "~60-120s", "premium",
        "Alibaba flagship. 1080p, native audio + multilingual lip-sync, 3-15s, nine aspect ratios.",
        "alibaba/happy-horse/v1.1/text-to-video", "alibaba/happy-horse/v1.1/image-to-video",
        durationInt = true, imageDropKeys = listOf("aspect_ratio"),
        aspectRatios = listOf("16:9", "9:16", "1:1", "4:3", "3:4", "21:9", "9:21", "5:4", "4:5"),
        resolutions = listOf("720p", "1080p"), durations = 3 to 15,
        audioNative = true, seed = true
    )
)

/** Asal `DEFAULT_MODEL` — cheap, dono modalities, sane defaults. */
const val FAL_VIDEO_DEFAULT_MODEL: String = "pixverse-v6"

/**
 * Asal `_clamp_duration` — enum ho toh nearest snap, warna (min, max)
 * clamp; resolution cap aakhir me. `durations` null ho toh duration
 * jaisi ki waisi (asal `_build_payload` us case me duration bhejta hi
 * nahi — yaha clamp sirf tab chalta hai jab range ho).
 */
fun clampFalDuration(
    family: FalVideoFamily, duration: Int?, resolution: String? = null
): Int? {
    if (duration == null) return null
    val enum = family.durationEnum
    val clamped = if (!enum.isNullOrEmpty()) {
        enum.minByOrNull { kotlin.math.abs(it - duration) } ?: duration
    } else {
        val range = family.durations ?: return duration
        maxOf(range.first, minOf(range.second, duration))
    }
    val cap = family.durationCapByResolution[resolution]
    return if (cap == null) clamped else minOf(clamped, cap)
}

/** Asal `_normalize_family_key` — id / endpoint / stem / segment match. */
fun normalizeFalFamilyKey(c: String?): String? {
    val cleaned = c?.trim() ?: ""
    if (cleaned.isEmpty()) return null
    if (cleaned in FAL_VIDEO_FAMILIES) return cleaned
    val endpoints = FAL_VIDEO_FAMILIES.entries.flatMap { (fid, meta) ->
        listOfNotNull(meta.textEndpoint, meta.imageEndpoint).map { fid to it }
    }
    val exact = endpoints.firstOrNull { (_, ep) -> cleaned == ep }?.first
    if (exact != null) return exact
    val stem = endpoints.firstOrNull { (_, ep) ->
        ep.startsWith("$cleaned/") &&
            ep.substring(cleaned.length + 1).split("/", limit = 2)[0] in
            setOf("text-to-video", "image-to-video")
    }?.first
    if (stem != null) return stem
    val segments = cleaned.split("/")
    return FAL_VIDEO_FAMILIES.keys
        .filter { it in segments }
        .maxByOrNull { it.length }
}

/**
 * Asal `_resolve_family` — tool `model=` → `video_gen.fal.model` →
 * `video_gen.model` → default. (Asal `FAL_VIDEO_MODEL` env Android
 * par nahi hota — woh kadam yaha nahi hai.)
 */
fun resolveFalFamily(
    explicit: String?, config: ImageGenConfig
): Pair<String, FalVideoFamily> {
    for (candidate in listOf(explicit, config.string("fal", "model"), config.string(null, "model"))) {
        val fid = normalizeFalFamilyKey(candidate)
        if (fid != null) return fid to FAL_VIDEO_FAMILIES.getValue(fid)
    }
    return FAL_VIDEO_DEFAULT_MODEL to FAL_VIDEO_FAMILIES.getValue(FAL_VIDEO_DEFAULT_MODEL)
}

/**
 * Asal `_build_payload` — family jo declare nahi karti woh key kabhi
 * nahi bheji jati. Duration: family ki range na ho toh key bhejti hi
 * nahi (ltx-2.3); int family me JSON int, warna string (+ suffix).
 */
fun buildFalVideoPayload(
    family: FalVideoFamily,
    prompt: String,
    imageUrl: String?,
    duration: Int?,
    aspectRatio: String,
    resolution: String,
    negativePrompt: String?,
    audio: Boolean?,
    seed: Int?
): Map<String, Any?> {
    val resolved = (family.resolutionAliases[resolution.lowercase()] ?: resolution)
    val clamped = if (family.durations != null) clampFalDuration(family, duration, resolved) else null
    val payload = LinkedHashMap<String, Any?>()
    payload["prompt"] = prompt
    if (imageUrl != null) payload[family.imageParamKey ?: "image_url"] = imageUrl
    if (seed != null && family.seed) payload["seed"] = seed
    if (family.aspectRatios != null && aspectRatio in family.aspectRatios) {
        payload["aspect_ratio"] = aspectRatio
    }
    if (family.resolutions != null && resolved in family.resolutions) {
        payload["resolution"] = resolved
    }
    if (clamped != null) {
        payload["duration"] =
            if (family.durationInt) clamped else "$clamped${family.durationSuffix}"
    }
    if (family.audio && audio != null) {
        payload[family.audioParamKey ?: "generate_audio"] = audio
    }
    if (family.negative && !negativePrompt.isNullOrEmpty()) {
        payload["negative_prompt"] = negativePrompt
    }
    if (imageUrl != null) {
        for (key in family.imageDropKeys) payload.remove(key)
    }
    for ((k, v) in family.staticPayload) payload.putIfAbsent(k, v)
    return payload
}

/** FAL queue submit ka natija — `request_id` + status/response URLs. */
data class FalVideoQueueSubmission(
    val requestId: String,
    val statusUrl: String,
    val responseUrl: String
)

/**
 * FAL queue submit — asal `_submit_fal_video_request` ka direct-key
 * rasta (`POST https://queue.fal.run/{endpoint}`, `{"input": ...}`).
 * Managed gateway rasta Android par nahi hai.
 */
fun submitFalVideoQueue(
    http: VideoGenHttp, apiKey: String, endpoint: String, arguments: Map<String, Any?>
): FalVideoQueueSubmission {
    val headers = mapOf(
        "Authorization" to "Key ${apiKey.trim()}",
        "Content-Type" to "application/json",
        "x-idempotency-key" to UUID.randomUUID().toString()
    )
    val body = buildJsonObject {
        put("input", buildJsonObject {
            for ((k, v) in arguments) put(k, anyToVideoGenJson(v))
        })
    }
    val response = http.postJson(
        "https://queue.fal.run/$endpoint", headers,
        VideoGenJson.encodeToString(JsonObject.serializer(), body),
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
        ?: "https://queue.fal.run/$endpoint/requests/$requestId/status"
    val responseUrl = obj["response_url"]?.jsonPrimitive?.contentOrNull
        ?: "https://queue.fal.run/$endpoint/requests/$requestId/response"
    return FalVideoQueueSubmission(requestId, statusUrl, responseUrl)
}

/** FAL queue poll — status COMPLETED → response JSON; FAILED/CANCELLED → throw. */
suspend fun waitFalVideoResult(
    http: VideoGenHttp, apiKey: String, submission: FalVideoQueueSubmission,
    timeoutMs: Long = 900_000L, pollIntervalMs: Long = 5_000L, noSleep: Boolean = false
): JsonObject {
    val headers = mapOf(
        "Authorization" to "Key ${apiKey.trim()}",
        "Content-Type" to "application/json"
    )
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        val statusResp = http.get(submission.statusUrl, headers, timeoutMs = 30_000L)
        if (!statusResp.isSuccess) {
            throw IllegalStateException("FAL status check failed (HTTP ${statusResp.status})")
        }
        val statusObj = statusResp.jsonObject()
            ?: throw IllegalStateException("FAL status returned invalid JSON")
        val status = statusObj["status"]?.jsonPrimitive?.contentOrNull ?: ""
        when (status) {
            "COMPLETED" -> {
                val resp = http.get(submission.responseUrl, headers, timeoutMs = 60_000L)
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
                if (!noSleep) delay(pollIntervalMs)
            }
        }
    }
}

/** FAL result se video URL — `video` dict ka `url`, ya seedhi string. */
fun falVideoUrlFromResult(result: JsonObject): String? {
    val video = result["video"]
    if (video is JsonObject) {
        return video["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }
    if (video is kotlinx.serialization.json.JsonPrimitive) {
        return video.contentOrNull?.takeIf { it.isNotBlank() }
    }
    return null
}

private const val FAL_NO_BACKEND_MSG: String =
    "No FAL backend available. Either set FAL_KEY (run `hermes tools` → Video Generation → FAL to configure) " +
        "or sign in to Nous (`hermes setup`) for managed gateway access."

/** FAL video provider — `plugins/video_gen/fal/`. */
class FalVideoGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: VideoGenHttp,
    @Suppress("unused") private val store: VideoGenStore,
    private val noSleep: Boolean = false
) : VideoGenProvider {
    override val providerId: String = "fal"
    override val label: String = "FAL"

    override fun isAvailable(): Boolean = !secrets.getKey("fal").isNullOrBlank()

    override fun listModels(): List<Map<String, Any?>> {
        return FAL_VIDEO_FAMILIES.map { (fid, meta) ->
            val row = LinkedHashMap<String, Any?>()
            row["id"] = fid
            row["display"] = meta.display
            row["speed"] = meta.speed
            row["strengths"] = meta.strengths
            row["price"] = meta.tier
            row["tier"] = meta.tier
            row["modalities"] = modalitiesOf(meta)
            val durations = meta.durations
            if (durations != null) {
                row["min_duration"] = durations.first
                row["max_duration"] = durations.second
            }
            row
        }
    }

    override fun defaultModel(): String? = FAL_VIDEO_DEFAULT_MODEL

    override fun setupSchema(): Map<String, Any?> = mapOf(
        "name" to "FAL", "badge" to "paid",
        "env_vars" to listOf(
            mapOf(
                "key" to "FAL_KEY", "prompt" to "FAL.ai API key",
                "url" to "https://fal.ai/dashboard/keys"
            )
        ),
        "tag" to "LTX 2.3/2.5, Pixverse, Seedance 2.0/2.5/Mini, Veo 3.1, MiniMax H3, FLUX 3, Kling 3.0/4K/O3, Wan 3.0, Happy Horse, Grok Imagine, Gemini Omni — text-to-video & image-to-video"
    )

    override fun capabilities(): Map<String, Any?> {
        return try {
            val (_, family) = resolveFalFamily(null, config)
            val durations = family.durations ?: (1 to 1)
            mapOf(
                "modalities" to modalitiesOf(family),
                "aspect_ratios" to (family.aspectRatios ?: emptyList<String>()),
                "resolutions" to (family.resolutions ?: emptyList<String>()),
                "max_duration" to durations.second, "min_duration" to durations.first,
                "supports_audio" to family.audio,
                "audio_always_on" to family.audioNative,
                "supports_negative_prompt" to family.negative,
                "supports_seed" to family.seed,
                "supports_upscale" to true, "max_reference_images" to 0
            )
        } catch (e: Exception) {
            val spans = FAL_VIDEO_FAMILIES.values.mapNotNull { it.durations }
            mapOf(
                "modalities" to listOf("text", "image"),
                "aspect_ratios" to listOf("16:9", "9:16", "1:1"),
                "resolutions" to listOf("360p", "540p", "720p", "1080p"),
                "max_duration" to (spans.maxOfOrNull { it.second } ?: 1),
                "min_duration" to (spans.minOfOrNull { it.first } ?: 1),
                "supports_audio" to true, "supports_negative_prompt" to true,
                "supports_seed" to true, "supports_upscale" to true,
                "max_reference_images" to 0
            )
        }
    }

    private fun modalitiesOf(meta: FalVideoFamily): List<String> {
        return listOfNotNull(
            if (meta.textEndpoint != null) "text" else null,
            if (meta.imageEndpoint != null) "image" else null
        )
    }

    private fun fail(
        error: String, errorType: String, prompt: String,
        model: String = "", aspectRatio: String = ""
    ): VideoGenResult = VideoGenResult.error(
        error, errorType, "fal", model = model, prompt = prompt, aspectRatio = aspectRatio
    )

    override suspend fun generate(request: VideoGenRequest): VideoGenResult {
        val prompt = request.prompt.trim()
        val apiKey = secrets.getKey("fal")?.trim().orEmpty()
        if (apiKey.isBlank()) return fail(FAL_NO_BACKEND_MSG, "auth_required", prompt)
        val (familyId, family) = resolveFalFamily(request.model, config)
        val imageUrl = request.imageUrl?.trim()?.takeIf { it.isNotEmpty() }
        val modality = if (imageUrl != null) "image" else "text"
        val endpoint = if (modality == "image") family.imageEndpoint else family.textEndpoint
        if (endpoint.isNullOrBlank()) {
            val msg = if (modality == "image") {
                "FAL family $familyId has no image-to-video endpoint. Pick a family with image-to-video support via `hermes tools` → Video Generation."
            } else {
                "FAL family $familyId has no text-to-video endpoint. Pass an image_url to use its image-to-video endpoint, or pick a different family."
            }
            return fail(msg, "modality_unsupported", prompt, model = familyId)
        }
        if (prompt.isEmpty()) return fail("prompt is required.", "missing_prompt", prompt, model = familyId)
        val payload = buildFalVideoPayload(
            family, prompt = prompt, imageUrl = imageUrl, duration = request.duration,
            aspectRatio = request.aspectRatio, resolution = request.resolution,
            negativePrompt = request.negativePrompt, audio = request.audio, seed = request.seed
        )
        val submission: FalVideoQueueSubmission
        val result: JsonObject
        try {
            submission = submitFalVideoQueue(http, apiKey, endpoint, payload)
            result = waitFalVideoResult(http, apiKey, submission, noSleep = noSleep)
        } catch (e: Exception) {
            return fail(
                "FAL video generation failed: ${e.message ?: e::class.simpleName}",
                "api_error", prompt, model = familyId, aspectRatio = request.aspectRatio
            )
        }
        var url = falVideoUrlFromResult(result)
        if (url.isNullOrBlank()) {
            return fail(
                "FAL returned no video URL in response", "empty_response",
                prompt, model = familyId
            )
        }
        // Optional SeedVR2 pass — explicit opt-in, best-effort.
        var upscaled = false
        if (request.upscale == true) {
            val upscaledUrl = upscaleFalVideo(http, apiKey, url, noSleep)
            if (upscaledUrl != null) {
                url = upscaledUrl
                upscaled = true
            }
        }
        val extra = LinkedHashMap<String, Any?>()
        extra["endpoint"] = endpoint
        extra["upscaled"] = upscaled
        if (upscaled) extra["upscale_factor"] = FAL_UPSCALER_FACTOR
        val videoObj = result["video"] as? JsonObject
        if (videoObj != null) {
            if (upscaled) {
                // `content_type` string hoti hai; `file_size` number ho
                // sakta hai — asal roop waisa ka waisa (jsonToVideoGenAny).
                videoObj["content_type"]?.let { extra["content_type"] = jsonToVideoGenAny(it) }
            } else {
                videoObj["file_size"]?.let { extra["file_size"] = jsonToVideoGenAny(it) }
                videoObj["content_type"]?.let { extra["content_type"] = jsonToVideoGenAny(it) }
            }
        }
        val durationOut = if ("duration" in payload) {
            val raw = payload["duration"].toString()
            raw.filter { it.isDigit() }.toIntOrNull() ?: 0
        } else {
            0
        }
        return VideoGenResult.success(
            video = url, model = familyId, prompt = prompt, modality = modality,
            provider = "fal", extra = extra,
            aspectRatio = if ("aspect_ratio" in payload) request.aspectRatio else "",
            duration = durationOut
        )
    }

    /**
     * ByteDance SeedVR2 upscale — best-effort, kabhi throw nahi karta
     * (fail ho toh null — caller native video rakhta hai).
     */
    private suspend fun upscaleFalVideo(
        http: VideoGenHttp, apiKey: String, videoUrl: String, noSleep: Boolean
    ): String? {
        return try {
            val arguments = mapOf<String, Any?>(
                "video_url" to videoUrl,
                "upscale_mode" to "factor",
                "upscale_factor" to FAL_UPSCALER_FACTOR
            )
            val submission = submitFalVideoQueue(http, apiKey, FAL_UPSCALER_ENDPOINT, arguments)
            val result = waitFalVideoResult(http, apiKey, submission, noSleep = noSleep)
            falVideoUrlFromResult(result)
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** ByteDance SeedVR2 — asal `UPSCALER_ENDPOINT` / `UPSCALER_FACTOR`. */
        const val FAL_UPSCALER_ENDPOINT: String = "fal-ai/seedvr/upscale/video"
        const val FAL_UPSCALER_FACTOR: Int = 2
    }
}

// ===========================================================================
// xAI Grok Imagine (`plugins/video_gen/xai/`)
// ===========================================================================

const val XAI_VIDEO_DEFAULT_BASE_URL: String = "https://api.x.ai/v1"
const val XAI_VIDEO_DEFAULT_MODEL: String = "grok-imagine-video"
const val XAI_VIDEO_DEFAULT_IMAGE_MODEL: String = "grok-imagine-video-1.5"
const val XAI_VIDEO_DEFAULT_DURATION: Int = 8
const val XAI_VIDEO_DEFAULT_ASPECT_RATIO: String = "16:9"
const val XAI_VIDEO_DEFAULT_RESOLUTION: String = "720p"
const val XAI_VIDEO_TIMEOUT_SECONDS: Long = 240L
const val XAI_VIDEO_POLL_INTERVAL_MS: Long = 5_000L
const val XAI_VIDEO_MAX_REFERENCE_IMAGES: Int = 7

val XAI_VIDEO_VALID_ASPECT_RATIOS: Set<String> = setOf(
    "1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3"
)
val XAI_VIDEO_VALID_RESOLUTIONS: Set<String> = setOf("480p", "720p")
val XAI_VIDEO_TERMINAL_STATUSES: Set<String> = setOf(
    "done", "failed", "error", "expired", "cancelled"
)
val XAI_VIDEO_I2V_COMPAT_MODEL_IDS: Set<String> = setOf(
    "grok-imagine-video-1.5-preview", "grok-imagine-video-1.5-2026-05-30"
)
val XAI_VIDEO_MODELS: Map<String, Map<String, Any?>> = mapOf(
    "grok-imagine-video" to mapOf(
        "display" to "Grok Imagine Video", "speed" to "~60-240s",
        "strengths" to "Text-to-video; legacy image-to-video fallback.",
        "price" to "see https://docs.x.ai/developers/models/grok-imagine-video",
        "modalities" to listOf("text", "image")
    ),
    "grok-imagine-video-1.5" to mapOf(
        "display" to "Grok Imagine Video 1.5", "speed" to "~60-240s",
        "strengths" to "Latest xAI image-to-video model.",
        "price" to "see https://docs.x.ai/developers/pricing",
        "modalities" to listOf("image")
    )
)

/**
 * Asal `_clamp_duration` — `[1, max]` clamp; reference-to-video 10s
 * cap bhi. (Edit/extend wale default yaha nahi — woh `XaiVideoTools`
 * me hain.)
 */
fun clampXaiVideoDuration(
    duration: Int?, hasReferenceImages: Boolean = false,
    maxSeconds: Int = 15, default: Int = XAI_VIDEO_DEFAULT_DURATION
): Int {
    val clamped = maxOf(1, minOf(maxSeconds, duration ?: default))
    return minOf(clamped, if (hasReferenceImages) 10 else maxSeconds)
}

/**
 * Asal `_resolve_model_for_modality` — explicit `model=` jeet-ta hai;
 * image modality par i2v model; text par i2v id/config ho toh text
 * model (1.5 text-only reject karta hai).
 */
fun resolveXaiVideoModel(
    model: String?, modality: String, explicitModel: Boolean
): String {
    val requested = model?.trim() ?: ""
    if (explicitModel && requested.isNotEmpty()) return requested
    if (modality == "image") return XAI_VIDEO_DEFAULT_IMAGE_MODEL
    val isI2vId = requested == XAI_VIDEO_DEFAULT_IMAGE_MODEL ||
        requested in XAI_VIDEO_I2V_COMPAT_MODEL_IDS
    return if (isI2vId || requested.isEmpty()) XAI_VIDEO_DEFAULT_MODEL else requested
}

/** `~` ko home directory me badlo — asal `Path.expanduser()` ka roop. */
fun expandXaiUserPath(value: String): String {
    if (value == "~") return System.getProperty("user.home") ?: value
    if (value.startsWith("~/")) {
        return (System.getProperty("user.home") ?: "~") + value.substring(1)
    }
    return value
}

/**
 * Asal `_media_ref_to_xai_url` — remote/data URI waisi ki waisi; local
 * file sahi MIME class ki ho toh base64 data URI; warna waisi ki waisi
 * (caller phir reject karta hai). Unknown video extension par fallback
 * `video/mp4` (asal `fallback_mime`); image par `application/octet-stream`
 * (image class se bahar → waisa ka waisa).
 */
fun xaiMediaRefToUrl(value: String, kind: String, fallbackMime: String): String {
    val ref = value.trim()
    val lower = ref.lowercase()
    if (ref.isEmpty() || lower.startsWith("http://") || lower.startsWith("https://") ||
        lower.startsWith("data:$kind/")
    ) {
        return ref
    }
    val file = File(expandXaiUserPath(ref))
    if (!file.isFile) return ref
    val mime = when (kind) {
        "image" -> when (file.extension.lowercase()) {
            "jpg", "jpeg", "jfif", "jpe" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "tif", "tiff" -> "image/tiff"
            "avif" -> "image/avif"
            else -> return ref
        }
        "video" -> when (file.extension.lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            else -> fallbackMime
        }
        else -> return ref
    }
    if (!mime.startsWith("$kind/")) return ref
    return try {
        val b64 = Base64.getEncoder().encodeToString(file.readBytes())
        "data:$mime;base64,$b64"
    } catch (e: Exception) {
        ref
    }
}

/** xAI image input — remote/data URI waisi ki waisi; local file base64 data URI. */
fun xaiVideoImageInput(value: String): Map<String, String>? {
    val ref = xaiMediaRefToUrl(value, kind = "image", fallbackMime = "application/octet-stream")
    if (ref.isEmpty()) return null
    val lower = ref.lowercase()
    return if (lower.startsWith("http://") || lower.startsWith("https://") ||
        lower.startsWith("data:image/")
    ) {
        mapOf("url" to ref)
    } else {
        null
    }
}

/**
 * Asal `_video_input_from_public_url` (edit/extend ke liye) — local
 * file ho toh base64 data URI, remote HTTPS URL waisi ki waisi, warna
 * null (caller `missing_video` galti deta hai).
 */
fun xaiVideoInputFromPublicUrl(value: String): Map<String, String>? {
    val ref = (value).trim()
    if (ref.isEmpty()) return null
    val file = File(expandXaiUserPath(ref))
    if (file.isFile) {
        return mapOf("url" to xaiMediaRefToUrl(ref, kind = "video", fallbackMime = "video/mp4"))
    }
    val lower = ref.lowercase()
    return if (lower.startsWith("http://") || lower.startsWith("https://")) {
        mapOf("url" to ref)
    } else {
        null
    }
}

/** xAI video provider — `plugins/video_gen/xai/`. */
class XaiVideoGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: VideoGenHttp,
    @Suppress("unused") private val store: VideoGenStore,
    private val noSleep: Boolean = false
) : VideoGenProvider {
    override val providerId: String = "xai"
    override val label: String = "xAI"

    private fun credentials(): Pair<String, String> {
        // OAuth token pehle (asal `resolve_xai_http_credentials` ka pehla
        // rasta), warna `xai` slot ki key.
        val token = secrets.getXaiOAuthToken()?.trim().orEmpty()
        val key = if (token.isNotBlank()) token
            else secrets.getKey("xai")?.trim().orEmpty()
        val baseUrl = config.string("xai", "base_url")?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() } ?: XAI_VIDEO_DEFAULT_BASE_URL
        return key to baseUrl
    }

    override fun isAvailable(): Boolean = credentials().first.isNotBlank()

    override fun listModels(): List<Map<String, Any?>> {
        return XAI_VIDEO_MODELS.map { (id, meta) ->
            val row = LinkedHashMap<String, Any?>()
            row["id"] = id
            row["display"] = meta["display"] ?: id
            row["speed"] = meta["speed"] ?: ""
            row["strengths"] = meta["strengths"] ?: ""
            row["price"] = meta["price"] ?: ""
            row["modalities"] = meta["modalities"] ?: listOf("text")
            row
        }
    }

    override fun defaultModel(): String? = XAI_VIDEO_DEFAULT_MODEL

    override fun setupSchema(): Map<String, Any?> = mapOf(
        "name" to "xAI Grok Imagine", "badge" to "paid",
        "tag" to "grok-imagine-video for text/reference; grok-imagine-video-1.5 for image-to-video; " +
            "edit/extend: pass the stored public HTTPS MP4 (`video` / `public_url` from a prior Imagine result); " +
            "uses xAI Grok OAuth or XAI_API_KEY",
        "env_vars" to emptyList<Any?>(),
        "post_setup" to "xai_grok"
    )

    override fun capabilities(): Map<String, Any?> = mapOf(
        "modalities" to listOf("text", "image"),
        "aspect_ratios" to XAI_VIDEO_VALID_ASPECT_RATIOS.sorted(),
        "resolutions" to XAI_VIDEO_VALID_RESOLUTIONS.sorted(),
        "max_duration" to 15, "min_duration" to 1,
        "supports_audio" to false, "supports_negative_prompt" to false,
        "supports_seed" to true, "supports_upscale" to false,
        "max_reference_images" to XAI_VIDEO_MAX_REFERENCE_IMAGES
    )

    private fun fail(
        error: String, errorType: String, prompt: String,
        model: String = "", aspectRatio: String = ""
    ): VideoGenResult = VideoGenResult.error(
        error, errorType, "xai", model = model, prompt = prompt, aspectRatio = aspectRatio
    )

    override suspend fun generate(request: VideoGenRequest): VideoGenResult {
        val prompt = request.prompt.trim()
        val (apiKey, baseUrl) = credentials()
        if (apiKey.isBlank()) {
            return fail(
                "No xAI credentials found. Sign in via `hermes auth add xai-oauth` " +
                    "(SuperGrok / Premium+) or set XAI_API_KEY from https://console.x.ai/.",
                "auth_required", prompt
            )
        }
        val imageUrl = request.imageUrl?.trim()?.takeIf { it.isNotEmpty() }
        val imageInput = if (imageUrl != null) xaiVideoImageInput(imageUrl) else null
        val refs = (request.referenceImageUrls ?: emptyList())
            .mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
            .map { xaiVideoImageInput(it) }
        // Validation order — asal contract ka hissa hai.
        if (imageUrl != null && imageInput == null) {
            return fail(
                "image_url must be a public HTTPS URL or data URI " +
                    "(e.g. the `image`/`public_url` from a prior Imagine result)",
                "invalid_image_url", prompt
            )
        }
        if (refs.any { it == null }) {
            return fail(
                "reference_image_urls must be public HTTPS URLs or data URIs " +
                    "(e.g. the `image`/`public_url` from a prior Imagine result)",
                "invalid_reference_image_urls", prompt
            )
        }
        if (prompt.isEmpty()) {
            return fail("prompt is required for xAI video generation", "missing_prompt", prompt)
        }
        if (refs.size > XAI_VIDEO_MAX_REFERENCE_IMAGES) {
            return fail(
                "reference_image_urls supports at most $XAI_VIDEO_MAX_REFERENCE_IMAGES images on xAI",
                "too_many_references", prompt
            )
        }
        if (imageInput != null && refs.isNotEmpty()) {
            return fail(
                "image_url and reference_image_urls cannot be combined on xAI",
                "conflicting_inputs", prompt
            )
        }
        var aspectRatio = request.aspectRatio.trim()
        if (aspectRatio !in XAI_VIDEO_VALID_ASPECT_RATIOS) aspectRatio = XAI_VIDEO_DEFAULT_ASPECT_RATIO
        var resolution = request.resolution.trim().lowercase()
        if (resolution !in XAI_VIDEO_VALID_RESOLUTIONS) resolution = XAI_VIDEO_DEFAULT_RESOLUTION
        val modality = if (refs.isNotEmpty()) "reference"
            else if (imageInput != null) "image" else "text"
        // Asal `generate()` hamesha `explicit_model=False` bhejta hai
        // (#83080 — agent ke paas per-request override nahi; `model`
        // configured model hota hai). Isliye config model + reference
        // par text model me sudhaar hota hai, galti nahi.
        val explicitModel = false
        var resolvedModel = resolveXaiVideoModel(request.model, modality, explicitModel)
        if (refs.isNotEmpty() && resolvedModel != XAI_VIDEO_DEFAULT_MODEL) {
            if (explicitModel) {
                return fail(
                    "xAI reference-to-video requires $XAI_VIDEO_DEFAULT_MODEL; got $resolvedModel",
                    "unsupported_model", prompt, model = resolvedModel
                )
            }
            resolvedModel = XAI_VIDEO_DEFAULT_MODEL
        }
        val clampedDuration = clampXaiVideoDuration(request.duration, refs.isNotEmpty())
        val payload = buildJsonObject {
            put("model", resolvedModel)
            put("prompt", prompt)
            put("duration", clampedDuration)
            put("aspect_ratio", aspectRatio)
            put("resolution", resolution)
            if (imageInput != null) {
                put("image", buildJsonObject {
                    put("url", imageInput.getValue("url"))
                })
            }
            if (refs.isNotEmpty()) {
                put("reference_images", kotlinx.serialization.json.buildJsonArray {
                    for (ref in refs) {
                        add(buildJsonObject { put("url", ref!!.getValue("url")) })
                    }
                })
            }
        }
        return submitXaiVideoPayload(
            apiKey, baseUrl, "generations", payload, modality = modality,
            operation = "generate", aspectRatio = aspectRatio,
            duration = clampedDuration, resolution = resolution, noSleep = noSleep
        )
    }

    /**
     * Asal `run_xai_video_edit` — stored public HTTPS MP4 ko prompt se
     * badlo (`POST /videos/edits`; duration nahi bheji jati).
     */
    suspend fun editVideo(prompt: String, videoUrl: String, model: String? = null): VideoGenResult {
        return mutateXaiVideo(
            operation = "edit", endpoint = "edits", prompt = prompt, videoUrl = videoUrl,
            model = model, duration = XAI_VIDEO_DEFAULT_DURATION
        )
    }

    /**
     * Asal `run_xai_video_extend` — stored public HTTPS MP4 ko aage
     * badhao (`POST /videos/extensions`; duration 10s cap, default 6s).
     */
    suspend fun extendVideo(
        prompt: String, videoUrl: String, duration: Int? = null, model: String? = null
    ): VideoGenResult {
        return mutateXaiVideo(
            operation = "extend", endpoint = "extensions", prompt = prompt, videoUrl = videoUrl,
            model = model,
            duration = clampXaiVideoDuration(duration, maxSeconds = 10, default = 6)
        )
    }

    /** Asal `_mutate_xai_video_async` — edit/extend ka shared rasta. */
    private suspend fun mutateXaiVideo(
        operation: String, endpoint: String, prompt: String, videoUrl: String,
        model: String?, duration: Int
    ): VideoGenResult {
        val cleanPrompt = prompt.trim()
        val (apiKey, baseUrl) = credentials()
        if (apiKey.isBlank()) {
            return fail(
                "No xAI credentials found. Sign in via `hermes auth add xai-oauth` " +
                    "(SuperGrok / Premium+) or set XAI_API_KEY from https://console.x.ai/.",
                "auth_required", cleanPrompt
            )
        }
        val videoInput = xaiVideoInputFromPublicUrl(videoUrl)
        if (cleanPrompt.isEmpty()) {
            return fail(
                "prompt is required for xAI video edit/extend", "missing_prompt", cleanPrompt
            )
        }
        if (videoInput == null) {
            return fail(
                "video_url must be a public HTTPS MP4 URL (the `video`/`public_url` from a prior Imagine result)",
                "missing_video", cleanPrompt
            )
        }
        val payload = buildJsonObject {
            put("model", resolveXaiVideoModel(model, modality = "text", explicitModel = !model.isNullOrBlank()))
            put("prompt", cleanPrompt)
            put("video", buildJsonObject { put("url", videoInput.getValue("url")) })
            if (endpoint == "extensions") put("duration", duration)
        }
        return submitXaiVideoPayload(
            apiKey, baseUrl, endpoint, payload, modality = operation,
            operation = operation, aspectRatio = XAI_VIDEO_DEFAULT_ASPECT_RATIO,
            duration = duration, noSleep = noSleep
        )
    }

    /**
     * Asal `_submit_xai_video_payload` — `POST /videos/{endpoint}`, poll
     * `GET /videos/{request_id}` terminal status tak (deadline 240s),
     * `done` par `video.file_output.public_url` warna `video.url`.
     */
    suspend fun submitXaiVideoPayload(
        apiKey: String, baseUrl: String, endpoint: String, payload: JsonObject,
        modality: String, operation: String, aspectRatio: String, duration: Int,
        resolution: String? = null, noSleep: Boolean = false
    ): VideoGenResult {
        val prompt = payload["prompt"]?.jsonPrimitive?.contentOrNull ?: ""
        val resolvedModel = payload["model"]?.jsonPrimitive?.contentOrNull ?: XAI_VIDEO_DEFAULT_MODEL
        val headers = mapOf(
            "Authorization" to "Bearer $apiKey",
            "Content-Type" to "application/json",
            "User-Agent" to "hermes-agent/video_gen",
            "x-idempotency-key" to UUID.randomUUID().toString()
        )
        // Poll GETs par idempotency key nahi hoti (asal `_xai_headers`
        // sirf submit par key jodta hai).
        val pollHeaders = mapOf(
            "Authorization" to "Bearer $apiKey",
            "Content-Type" to "application/json",
            "User-Agent" to "hermes-agent/video_gen"
        )
        val submitResp = try {
            http.postJson(
                "$baseUrl/videos/$endpoint", headers,
                VideoGenJson.encodeToString(JsonObject.serializer(), payload),
                readTimeoutMs = 60_000L
            )
        } catch (e: Exception) {
            return fail(
                "xAI video $operation failed: ${e.message ?: e::class.simpleName}",
                "api_error", prompt, model = resolvedModel, aspectRatio = aspectRatio
            )
        }
        if (!submitResp.isSuccess) {
            return fail(
                "xAI submit failed (${submitResp.status}): ${submitResp.body.take(500)}",
                "api_error", prompt, model = resolvedModel
            )
        }
        val requestId = submitResp.jsonObject()
            ?.get("request_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return fail(
                "xAI video response did not include request_id",
                "api_error", prompt, model = resolvedModel
            )
        val deadlineMs = System.currentTimeMillis() + XAI_VIDEO_TIMEOUT_SECONDS * 1000L
        var status = "queued"
        var body: JsonObject = buildJsonObject {}
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                return fail(
                    "Timed out waiting for xAI video request after ${XAI_VIDEO_TIMEOUT_SECONDS}s",
                    "timeout", prompt, model = resolvedModel
                )
            }
            val pollResp = try {
                http.get("$baseUrl/videos/$requestId", pollHeaders, timeoutMs = 30_000L)
            } catch (e: Exception) {
                return fail(
                    "xAI video $operation failed: ${e.message ?: e::class.simpleName}",
                    "api_error", prompt, model = resolvedModel, aspectRatio = aspectRatio
                )
            }
            if (!pollResp.isSuccess) {
                return fail(
                    "xAI poll failed (HTTP ${pollResp.status}): ${pollResp.body.take(300)}",
                    "api_error", prompt, model = resolvedModel
                )
            }
            body = pollResp.jsonObject() ?: buildJsonObject {}
            status = (body["status"]?.jsonPrimitive?.contentOrNull ?: "").lowercase()
            if (status in XAI_VIDEO_TERMINAL_STATUSES) break
            if (!noSleep) delay(XAI_VIDEO_POLL_INTERVAL_MS)
        }
        if (status != "done") {
            val message = (body["error"] as? JsonObject)
                ?.get("message")?.jsonPrimitive?.contentOrNull
                ?: body["message"]?.jsonPrimitive?.contentOrNull
            return fail(
                message ?: "xAI video request ended with status '$status'",
                "xai_$status", prompt, model = resolvedModel
            )
        }
        val video = (body["video"] as? JsonObject) ?: buildJsonObject {}
        val fileOutput = (video["file_output"] as? JsonObject) ?: buildJsonObject {}
        val storedPublic = fileOutput["public_url"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        val temporary = video["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val publicVideoUrl = storedPublic ?: temporary.orEmpty()
        if (publicVideoUrl.isBlank()) {
            return fail(
                "xAI video request completed without a video URL", "empty_response",
                prompt, model = body["model"]?.jsonPrimitive?.contentOrNull ?: resolvedModel
            )
        }
        val extra = LinkedHashMap<String, Any?>()
        extra["request_id"] = requestId
        extra["operation"] = operation
        extra["storage_enabled"] = false
        if (resolution != null) extra["resolution"] = resolution
        if (storedPublic != null) extra["public_url"] = storedPublic
        if (storedPublic != null && temporary != null && temporary != storedPublic) {
            extra["temporary_url"] = temporary
        }
        for (key in listOf("filename", "expires_at", "public_url_expires_at", "public_url_error", "storage_error")) {
            fileOutput[key]?.let { extra[key] = jsonToVideoGenAny(it) }
        }
        (body["usage"] as? JsonObject)?.let { extra["usage"] = jsonToVideoGenAny(it) }
        return VideoGenResult.success(
            video = publicVideoUrl,
            model = body["model"]?.jsonPrimitive?.contentOrNull ?: resolvedModel,
            prompt = prompt, modality = modality, aspectRatio = aspectRatio,
            duration = video["duration"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: duration,
            provider = "xai", extra = extra
        )
    }
}

// ===========================================================================
// DeepInfra (`plugins/video_gen/deepinfra/`)
// ===========================================================================

const val DEEPINFRA_VIDEO_DEFAULT_BASE_URL: String = "https://api.deepinfra.com/v1/openai"
const val DEEPINFRA_VIDEO_MODELS_QUERY: String = "filter=true&sort_by=hermes"

/**
 * DeepInfra catalog se `video-gen` tag wale models — asal
 * `_fetch_deepinfra_models_by_tag("video-gen")` ka chhota roop
 * (metadata.tags me tag ho; metadata null = listed-but-not-served,
 * bahar; legacy id-regex sirf `chat` tag ke liye hai, video-gen par
 * nahi lagta).
 */
fun deepinfraVideoGenModels(catalog: JsonArray): List<Map<String, Any?>> {
    val rows = ArrayList<Map<String, Any?>>()
    for (item in catalog) {
        val obj = item as? JsonObject ?: continue
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
        val metadata = obj["metadata"] as? JsonObject ?: continue
        val tags = (metadata["tags"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        if ("video-gen" !in tags) continue
        val description = (metadata["description"]?.jsonPrimitive?.contentOrNull ?: "").take(80)
        rows.add(
            mapOf(
                "id" to id,
                "display" to id.substringAfterLast("/"),
                "strengths" to description
            )
        )
    }
    return rows
}

/** DeepInfra video provider — OpenAI-compatible engine par. */
class DeepInfraVideoGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: VideoGenHttp,
    private val store: VideoGenStore,
    private val noSleep: Boolean = false
) : VideoGenProvider {
    override val providerId: String = "deepinfra"
    override val label: String = "DeepInfra"

    private var catalogCache: Pair<List<Map<String, Any?>>, Long>? = null

    private fun baseUrl(): String =
        config.string("deepinfra", "base_url")?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() } ?: DEEPINFRA_VIDEO_DEFAULT_BASE_URL

    private fun apiKey(): String = secrets.getKey("deepinfra")?.trim().orEmpty()

    override fun isAvailable(): Boolean = apiKey().isNotBlank()

    override fun listModels(): List<Map<String, Any?>> {
        val cached = catalogCache
        if (cached != null && System.currentTimeMillis() - cached.second < 300_000L) {
            return cached.first
        }
        val rows = try {
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = "hermes-agent/video_gen"
            val key = apiKey()
            if (key.isNotBlank()) headers["Authorization"] = "Bearer $key"
            val resp = http.get(
                "${baseUrl()}/models?$DEEPINFRA_VIDEO_MODELS_QUERY", headers,
                timeoutMs = 5_000L
            )
            if (!resp.isSuccess) return emptyList()
            val parsed = try {
                VideoGenJson.parseToJsonElement(resp.body)
            } catch (e: Exception) {
                return emptyList()
            }
            val array = when (parsed) {
                is JsonArray -> parsed
                is JsonObject -> parsed["data"] as? JsonArray ?: return emptyList()
                else -> return emptyList()
            }
            deepinfraVideoGenModels(array)
        } catch (e: Exception) {
            emptyList()
        }
        catalogCache = rows to System.currentTimeMillis()
        return rows
    }

    override fun defaultModel(): String? = listModels().firstOrNull()?.get("id") as? String

    override fun setupSchema(): Map<String, Any?> = mapOf(
        "name" to "DeepInfra", "badge" to "paid",
        "tag" to "Wan, p-video, … — live catalog from api.deepinfra.com; text-to-video & image-to-video",
        "env_vars" to listOf(
            mapOf(
                "key" to "DEEPINFRA_API_KEY", "prompt" to "DeepInfra API key",
                "url" to "https://deepinfra.com/dash/api_keys"
            )
        )
    )

    override fun capabilities(): Map<String, Any?> = mapOf(
        "modalities" to listOf("text", "image"),
        "aspect_ratios" to listOf("16:9", "9:16", "1:1"),
        "resolutions" to listOf("480p", "720p", "1080p"),
        "max_duration" to 10, "min_duration" to 1,
        "supports_audio" to false, "supports_negative_prompt" to true,
        "supports_seed" to true, "supports_upscale" to false,
        "max_reference_images" to 0
    )

    override suspend fun generate(request: VideoGenRequest): VideoGenResult {
        // Asal engine ka order hu-ba-hu: prompt → key → model. Teenon
        // early galtiyon me model/prompt khaali hote hain (asal
        // `error_response` ko kuch nahi milta).
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) {
            return VideoGenResult.error(
                "prompt is required", "invalid_request", "deepinfra",
                model = "", prompt = ""
            )
        }
        val key = apiKey()
        if (key.isBlank()) {
            return VideoGenResult.error(
                "DEEPINFRA_API_KEY is not set", "missing_credentials", "deepinfra",
                model = "", prompt = ""
            )
        }
        val model = request.model?.trim()?.takeIf { it.isNotEmpty() } ?: defaultModel()
        if (model.isNullOrBlank()) {
            return VideoGenResult.error(
                "no deepinfra video model available (live catalog empty?)",
                "no_model", "deepinfra", model = "", prompt = ""
            )
        }
        return OpenAiCompatibleVideoGenEngine.generate(
            http, store, "deepinfra", baseUrl(), key, request, model, noSleep = noSleep
        )
    }
}

// ===========================================================================
// OpenRouter (`plugins/video_gen/openrouter/`)
// ===========================================================================

const val OPENROUTER_VIDEO_DEFAULT_MODEL: String = "minimax/hailuo-3-max"
const val OPENROUTER_VIDEO_DEFAULT_BASE_URL: String = "https://openrouter.ai/api/v1"
const val OPENROUTER_VIDEO_CATALOG_TTL_MS: Long = 300_000L
const val OPENROUTER_VIDEO_CATALOG_TIMEOUT_MS: Long = 10_000L
const val OPENROUTER_VIDEO_POLL_INTERVAL_MS: Long = 10_000L
const val OPENROUTER_VIDEO_POLL_DEADLINE_SECONDS: Long = 900L
const val OPENROUTER_VIDEO_REQUEST_TIMEOUT_MS: Long = 60_000L
const val OPENROUTER_VIDEO_MAX_REFERENCE_IMAGES: Int = 3

val OPENROUTER_VIDEO_RESOLUTION_HEIGHT: Map<String, Int> = mapOf(
    "480p" to 480, "540p" to 540, "720p" to 720, "768p" to 768,
    "1080p" to 1080, "1K" to 1024, "2K" to 1440, "4K" to 2160
)
val OPENROUTER_VIDEO_ALL_ASPECT_RATIOS: List<String> = listOf(
    "16:9", "9:16", "1:1", "4:3", "3:4", "3:2", "2:3", "21:9", "9:21"
)
val OPENROUTER_VIDEO_TERMINAL_STATUSES: Set<String> = setOf(
    "completed", "failed", "cancelled", "canceled", "expired"
)

/** Offline snapshot — picker/default pehle catalog fetch se pehle bhi kaam kare. */
val OPENROUTER_VIDEO_FALLBACK_CATALOG: List<Map<String, Any?>> = listOf(
    mapOf(
        "id" to OPENROUTER_VIDEO_DEFAULT_MODEL,
        "name" to "MiniMax: Hailuo 3 Max",
        "supported_durations" to (5..15).toList(),
        "supported_resolutions" to listOf("768p", "480p"),
        "supported_aspect_ratios" to listOf("21:9", "16:9", "4:3", "1:1", "3:4", "9:16"),
        "supported_frame_images" to listOf("first_frame", "last_frame"),
        "generate_audio" to false, "seed" to false,
        "pricing_skus" to mapOf(
            "duration_seconds_480p" to "0.05", "duration_seconds_768p" to "0.08"
        )
    )
)

/**
 * Asal `_price_label` — per-second price (`$0.10/s` ya `$0.05–0.28/s`);
 * token/megapixel priced SKU par "" (galat number se behtar hai koi nahi).
 */
fun openRouterVideoPriceLabel(skus: Any?): String {
    if (skus !is Map<*, *>) return ""
    val perSecond = ArrayList<Double>()
    for ((key, value) in skus) {
        val amount = (value as? Number)?.toDouble()
            ?: (value as? String)?.toDoubleOrNull() ?: continue
        val k = key.toString()
        when {
            k.startsWith("duration_seconds") -> perSecond.add(amount)
            k.startsWith("cents_per_second_output") ||
                k.startsWith("cents_per_video_output_second") -> perSecond.add(amount / 100.0)
        }
    }
    if (perSecond.isEmpty()) return ""
    val lo = perSecond.minOrNull() ?: return ""
    val hi = perSecond.maxOrNull() ?: return ""
    // Asal format: "$0.05–0.08/s" — hi par `$` nahi hota.
    return if (lo == hi) "\$${"%.2f".format(lo)}/s"
        else "\$${"%.2f".format(lo)}–${"%.2f".format(hi)}/s"
}

/**
 * Asal `_ratio` — "16:9" → 1.777...; na bane toh null (0 se bhaag par
 * bhi null — Python `ZeroDivisionError` pakadta hai).
 */
fun openRouterVideoRatio(value: Any?): Double? {
    return try {
        val parts = value.toString().split(":")
        if (parts.size != 2) return null
        val den = parts[1].toDouble()
        if (den == 0.0) return null
        parts[0].toDouble() / den
    } catch (e: Exception) {
        null
    }
}

/**
 * Asal `_nearest` — supported me ho toh wahi; resolutions pixel height
 * se, aspect ratios numeric ratio se, durations distance se (tie par
 * pehla / chhota).
 */
fun openRouterVideoNearest(
    value: Any?, supported: List<Any?>,
    height: Map<String, Int>? = null
): Any? {
    if (supported.isEmpty()) return value
    if (value in supported) return value
    if (height != null) {
        val target = height[value.toString()] ?: return supported[0]
        val scored = supported.mapIndexedNotNull { i, s ->
            val h = height[s.toString()] ?: return@mapIndexedNotNull null
            Triple(kotlin.math.abs(h - target), i, s)
        }
        return scored.minWithOrNull(
            compareBy<Triple<Int, Int, Any?>> { it.first }.thenBy { it.second }
        )?.third ?: supported[0]
    }
    if (":" in value.toString()) {
        val target = openRouterVideoRatio(value) ?: return supported[0]
        val scored = supported.mapIndexedNotNull { i, s ->
            val r = openRouterVideoRatio(s) ?: return@mapIndexedNotNull null
            Triple(kotlin.math.abs(r - target), i, s)
        }
        return scored.minWithOrNull(
            compareBy<Triple<Double, Int, Any?>> { it.first }.thenBy { it.second }
        )?.third ?: supported[0]
    }
    return try {
        supported.minWithOrNull(
            compareBy<Any?> { kotlin.math.abs(it.toString().toInt() - value.toString().toInt()) }
                .thenBy { (it as? Number)?.toInt() ?: it.toString().toIntOrNull() ?: Int.MAX_VALUE }
        )
    } catch (e: Exception) {
        supported[0]
    }
}

/** Asal `_is_generative` — durations declare kare wahi generative hai. */
fun openRouterVideoIsGenerative(entry: Map<String, Any?>): Boolean {
    val durations = entry["supported_durations"] as? List<*> ?: return false
    return durations.isNotEmpty()
}

/** Asal `_entry_capabilities` — catalog row se capabilities. */
fun openRouterVideoEntryCapabilities(entry: Map<String, Any?>): Map<String, Any?> {
    val durations = (entry["supported_durations"] as? List<*>)
        ?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
    val frameImages = entry["supported_frame_images"] as? List<*> ?: emptyList<Any?>()
    return mapOf(
        "modalities" to if (frameImages.isNotEmpty()) listOf("text", "image") else listOf("text"),
        "aspect_ratios" to ((entry["supported_aspect_ratios"] as? List<*>)
            ?.filterIsInstance<String>() ?: OPENROUTER_VIDEO_ALL_ASPECT_RATIOS),
        "resolutions" to ((entry["supported_resolutions"] as? List<*>)
            ?.filterIsInstance<String>() ?: OPENROUTER_VIDEO_RESOLUTION_HEIGHT.keys.toList()),
        "max_duration" to (durations.maxOrNull() ?: 30),
        "min_duration" to (durations.minOrNull() ?: 1),
        "supports_audio" to (entry["generate_audio"] as? Boolean ?: false),
        "supports_negative_prompt" to false,
        "supports_seed" to (entry["seed"] as? Boolean ?: false),
        "supports_upscale" to false,
        "max_reference_images" to OPENROUTER_VIDEO_MAX_REFERENCE_IMAGES
    )
}

/**
 * Asal `_build_payload` — unified inputs → OpenRouter body, model ki
 * live limits par clamped; unsupported toggles bheje hi nahi jate
 * (API 400 deta hai).
 */
fun buildOpenRouterVideoPayload(
    entry: Map<String, Any?>, model: String, prompt: String,
    imageUrl: String?, referenceImageUrls: List<String>?,
    duration: Int?, aspectRatio: String, resolution: String,
    audio: Boolean?, seed: Int?
): Map<String, Any?> {
    val payload = LinkedHashMap<String, Any?>()
    payload["model"] = model
    payload["prompt"] = prompt
    if (aspectRatio.isNotEmpty()) {
        payload["aspect_ratio"] = openRouterVideoNearest(
            aspectRatio,
            (entry["supported_aspect_ratios"] as? List<*>) ?: emptyList<Any?>()
        )
    }
    if (resolution.isNotEmpty()) {
        payload["resolution"] = openRouterVideoNearest(
            resolution,
            (entry["supported_resolutions"] as? List<*>) ?: emptyList<Any?>(),
            OPENROUTER_VIDEO_RESOLUTION_HEIGHT
        )
    }
    if (duration != null && duration != 0) {
        val nearest = openRouterVideoNearest(
            duration,
            (entry["supported_durations"] as? List<*>) ?: emptyList<Any?>()
        )
        payload["duration"] = (nearest as? Number)?.toInt() ?: duration
    }
    if (imageUrl != null) {
        payload["frame_images"] = listOf(
            mapOf(
                "type" to "image_url",
                "image_url" to mapOf("url" to imageUrl),
                "frame_type" to "first_frame"
            )
        )
    }
    if (!referenceImageUrls.isNullOrEmpty()) {
        payload["input_references"] = referenceImageUrls
            .take(OPENROUTER_VIDEO_MAX_REFERENCE_IMAGES)
            .map { mapOf("type" to "image_url", "image_url" to mapOf("url" to it)) }
    }
    if (audio != null && entry["generate_audio"] == true) payload["generate_audio"] = audio
    if (seed != null && entry["seed"] == true) payload["seed"] = seed
    return payload
}

/** Asal `_acceptable_image_ref` — OpenRouter khud fetch karta hai. */
fun openRouterVideoAcceptableImageRef(value: String): Boolean {
    val lowered = value.lowercase()
    return lowered.startsWith("https://") || lowered.startsWith("data:image/")
}

/** OpenRouter video provider — live catalog + limits. */
class OpenRouterVideoGenProvider(
    private val secrets: ImageGenSecrets,
    private val config: ImageGenConfig,
    private val http: VideoGenHttp,
    private val store: VideoGenStore,
    private val noSleep: Boolean = false
) : VideoGenProvider {
    override val providerId: String = "openrouter"
    override val label: String = "OpenRouter"

    private var catalogCache: Pair<List<Map<String, Any?>>, Long>? = null

    private fun baseUrl(): String =
        config.string("openrouter", "base_url")?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() } ?: OPENROUTER_VIDEO_DEFAULT_BASE_URL

    private fun apiKey(): String = secrets.getKey("openrouter")?.trim().orEmpty()

    private fun headers(key: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $key",
        "Content-Type" to "application/json",
        "HTTP-Referer" to "https://github.com/NousResearch/hermes-agent",
        "X-Title" to "Hermes Agent"
    )

    override fun isAvailable(): Boolean {
        return try {
            apiKey().isNotBlank()
        } catch (e: Exception) {
            false
        }
    }

    /** Live `/videos/models` (public), TTL cache; na mile toh snapshot. */
    fun catalog(): List<Map<String, Any?>> {
        val cached = catalogCache
        if (cached != null && System.currentTimeMillis() - cached.second < OPENROUTER_VIDEO_CATALOG_TTL_MS) {
            return cached.first
        }
        val entries = ArrayList<Map<String, Any?>>()
        try {
            val resp = http.get(
                "${baseUrl()}/videos/models", emptyMap(),
                timeoutMs = OPENROUTER_VIDEO_CATALOG_TIMEOUT_MS
            )
            if (resp.isSuccess) {
                val data = resp.jsonObject()?.get("data") as? JsonArray
                if (data != null) {
                    for (item in data) {
                        val obj = item as? JsonObject ?: continue
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.isNotBlank() } ?: continue
                        val row = LinkedHashMap<String, Any?>()
                        row["id"] = id
                        for ((k, v) in obj) {
                            if (k == "id") continue
                            row[k] = jsonToVideoGenAny(v)
                        }
                        entries.add(row)
                    }
                }
            }
        } catch (e: Exception) {
            // Neeche snapshot fallback hai.
        }
        if (entries.isEmpty()) return OPENROUTER_VIDEO_FALLBACK_CATALOG
        catalogCache = entries to System.currentTimeMillis()
        return entries
    }

    private fun entry(modelId: String): Map<String, Any?> {
        return catalog().firstOrNull { it["id"] == modelId } ?: emptyMap()
    }

    private fun configuredModel(): String {
        return config.string(null, "model")?.trim()?.takeIf { it.isNotEmpty() }
            ?: OPENROUTER_VIDEO_DEFAULT_MODEL
    }

    override fun listModels(): List<Map<String, Any?>> {
        val rows = ArrayList<Map<String, Any?>>()
        for (entry in catalog()) {
            if (!openRouterVideoIsGenerative(entry)) continue
            val caps = openRouterVideoEntryCapabilities(entry)
            val extras = ArrayList<String>()
            extras.add("${caps["min_duration"]}-${caps["max_duration"]}s")
            extras.add((caps["resolutions"] as? List<*>)?.joinToString("/") ?: "")
            if (caps["supports_audio"] == true) extras.add("audio")
            if ((caps["modalities"] as? List<*>)?.contains("image") == true) extras.add("i2v")
            rows.add(
                mapOf(
                    "id" to entry["id"],
                    "display" to ((entry["name"] as? String)?.takeIf { it.isNotBlank() } ?: entry["id"]),
                    "strengths" to extras.joinToString(", "),
                    "price" to openRouterVideoPriceLabel(entry["pricing_skus"]),
                    "modalities" to caps["modalities"],
                    "min_duration" to caps["min_duration"],
                    "max_duration" to caps["max_duration"]
                )
            )
        }
        return rows
    }

    override fun defaultModel(): String? = OPENROUTER_VIDEO_DEFAULT_MODEL

    override fun setupSchema(): Map<String, Any?> = mapOf(
        "name" to "OpenRouter", "badge" to "paid",
        "tag" to "Veo 3.1, Sora 2 Pro, Kling 3, Seedance 2, Wan 3, Hailuo 3, Grok Imagine & more — live catalog; " +
            "text-to-video, image-to-video & reference-to-video; uses OPENROUTER_API_KEY",
        "env_vars" to listOf(
            mapOf(
                "key" to "OPENROUTER_API_KEY", "prompt" to "OpenRouter API key",
                "url" to "https://openrouter.ai/settings/keys"
            )
        )
    )

    override fun capabilities(): Map<String, Any?> {
        val found = entry(configuredModel())
        if (found.isNotEmpty()) return openRouterVideoEntryCapabilities(found)
        return mapOf(
            "modalities" to listOf("text", "image"),
            "aspect_ratios" to OPENROUTER_VIDEO_ALL_ASPECT_RATIOS,
            "resolutions" to OPENROUTER_VIDEO_RESOLUTION_HEIGHT.keys.toList(),
            "max_duration" to 30, "min_duration" to 1,
            "supports_audio" to true, "supports_negative_prompt" to false,
            "supports_seed" to true, "supports_upscale" to false,
            "max_reference_images" to OPENROUTER_VIDEO_MAX_REFERENCE_IMAGES
        )
    }

    private fun fail(
        error: String, errorType: String, prompt: String,
        model: String = "", aspectRatio: String = ""
    ): VideoGenResult = VideoGenResult.error(
        error, errorType, "openrouter", model = model, prompt = prompt, aspectRatio = aspectRatio
    )

    override suspend fun generate(request: VideoGenRequest): VideoGenResult {
        val prompt = request.prompt.trim()
        val modelId = request.model?.trim()?.takeIf { it.isNotEmpty() } ?: configuredModel()
        if (prompt.isEmpty()) {
            return fail("prompt is required", "invalid_request", prompt, model = modelId, aspectRatio = request.aspectRatio)
        }
        val key = try {
            apiKey()
        } catch (e: Exception) {
            return fail(
                "Could not resolve OpenRouter credentials: ${e.message ?: e::class.simpleName}",
                "missing_credentials", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        if (key.isBlank()) {
            return fail(
                "No OpenRouter credential: set OPENROUTER_API_KEY or run `hermes auth add openrouter`",
                "missing_credentials", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        val headers = headers(key)
        val imageUrl = request.imageUrl?.trim()?.takeIf { it.isNotEmpty() }
        val refs = (request.referenceImageUrls ?: emptyList())
            .mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
        for (ref in listOfNotNull(imageUrl) + refs) {
            if (!openRouterVideoAcceptableImageRef(ref)) {
                return fail(
                    "image inputs must be public HTTPS URLs or data:image/ URLs (OpenRouter fetches them itself)",
                    "invalid_request", prompt, model = modelId, aspectRatio = request.aspectRatio
                )
            }
        }
        val foundEntry = entry(modelId)
        val payload = buildOpenRouterVideoPayload(
            foundEntry, model = modelId, prompt = prompt, imageUrl = imageUrl,
            referenceImageUrls = refs, duration = request.duration,
            aspectRatio = request.aspectRatio, resolution = request.resolution,
            audio = request.audio, seed = request.seed
        )
        val payloadJson = buildJsonObject {
            for ((k, v) in payload) put(k, anyToVideoGenJson(v))
        }
        val submitted = try {
            http.postJson(
                "${baseUrl()}/videos", headers,
                VideoGenJson.encodeToString(JsonObject.serializer(), payloadJson),
                readTimeoutMs = OPENROUTER_VIDEO_REQUEST_TIMEOUT_MS
            )
        } catch (e: Exception) {
            return fail(
                "OpenRouter video generation failed: ${e.message ?: e::class.simpleName}",
                "api_error", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        if (submitted.status >= 400) {
            var detail = ""
            try {
                val errObj = submitted.jsonObject()?.get("error") as? JsonObject
                detail = errObj?.get("message")?.jsonPrimitive?.contentOrNull ?: ""
            } catch (e: Exception) {
                detail = ""
            }
            return fail(
                "OpenRouter rejected the request (HTTP ${submitted.status}): " +
                    (detail.ifBlank { submitted.body.take(300) }),
                "api_error", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        val jobId = submitted.jsonObject()
            ?.get("id")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (jobId.isEmpty()) {
            return fail(
                "OpenRouter submit response did not contain a job id",
                "api_error", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        val job: JsonObject
        try {
            job = pollOpenRouterJob(jobId, headers)
        } catch (e: Exception) {
            return fail(
                "OpenRouter video generation failed: ${e.message ?: e::class.simpleName}",
                "api_error", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        val status = (job["status"]?.jsonPrimitive?.contentOrNull ?: "").lowercase()
        if (status != "completed") {
            val jobError = (job["error"] as? JsonObject)
                ?.get("message")?.jsonPrimitive?.contentOrNull
                ?: job["error"]?.jsonPrimitive?.contentOrNull
            return fail(
                jobError ?: "video job ended with status='$status'",
                "job_failed", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        val videoPath: String
        try {
            videoPath = saveOpenRouterContent(jobId, headers)
        } catch (e: Exception) {
            return fail(
                "OpenRouter video generation failed: ${e.message ?: e::class.simpleName}",
                "api_error", prompt, model = modelId, aspectRatio = request.aspectRatio
            )
        }
        val usage = job["usage"] as? JsonObject
        val extra = LinkedHashMap<String, Any?>()
        extra["job_id"] = jobId
        usage?.get("cost")?.let { extra["cost"] = jsonToVideoGenAny(it) }
        return VideoGenResult.success(
            video = videoPath, model = modelId, prompt = prompt,
            modality = if (imageUrl != null) "image" else "text",
            aspectRatio = (payload["aspect_ratio"] as? String) ?: "",
            duration = (payload["duration"] as? Number)?.toInt() ?: 0,
            provider = "openrouter", extra = extra
        )
    }

    /** Poll `GET /videos/{id}` terminal status tak (deadline 900s). */
    private suspend fun pollOpenRouterJob(jobId: String, headers: Map<String, String>): JsonObject {
        val deadlineMs = System.currentTimeMillis() + OPENROUTER_VIDEO_POLL_DEADLINE_SECONDS * 1000L
        val url = "${baseUrl()}/videos/$jobId"
        var lastStatus = "unknown"
        while (true) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0) {
                throw IllegalStateException(
                    "video job $jobId did not finish within ${OPENROUTER_VIDEO_POLL_DEADLINE_SECONDS}s " +
                        "(last status=$lastStatus)"
                )
            }
            val response = http.get(
                url, headers,
                timeoutMs = maxOf(1L, minOf(OPENROUTER_VIDEO_REQUEST_TIMEOUT_MS, remainingMs))
            )
            if (!response.isSuccess) {
                throw IllegalStateException(
                    "OpenRouter poll failed (HTTP ${response.status}): ${response.body.take(300)}"
                )
            }
            val payload = response.jsonObject()
                ?: throw IllegalStateException("OpenRouter poll returned invalid JSON")
            lastStatus = (payload["status"]?.jsonPrimitive?.contentOrNull ?: "").lowercase()
                .ifBlank { "unknown" }
            if (lastStatus in OPENROUTER_VIDEO_TERMINAL_STATUSES) return payload
            if (!noSleep) delay(
                minOf(OPENROUTER_VIDEO_POLL_INTERVAL_MS, maxOf(0L, deadlineMs - System.currentTimeMillis()))
            )
        }
    }

    /**
     * `GET /videos/{id}/content` — content endpoint configured origin se
     * hi banta hai (asal: bearer key sirf operator ke chune host ko).
     */
    private fun saveOpenRouterContent(jobId: String, headers: Map<String, String>): String {
        val resp = http.getBytes("${baseUrl()}/videos/$jobId/content", headers, timeoutMs = 300_000L)
        if (!resp.isSuccess || resp.bytes == null || resp.bytes.isEmpty()) {
            throw IllegalStateException(
                "OpenRouter video content download failed (HTTP ${resp.status})"
            )
        }
        if (resp.bytes.size > OpenAiCompatibleVideoGenEngine.MAX_DOWNLOAD_BYTES) {
            throw IllegalStateException("video bahut badi hai (${resp.bytes.size} bytes)")
        }
        return store.saveVideo(resp.bytes, "mp4", "openrouter")
    }
}

/** JsonElement → Any? (catalog rows ke liye). */
fun jsonToVideoGenAny(element: kotlinx.serialization.json.JsonElement): Any? {
    return when (element) {
        is JsonObject -> element.entries.associate { it.key to jsonToVideoGenAny(it.value) }
        is JsonArray -> element.map { jsonToVideoGenAny(it) }
        is kotlinx.serialization.json.JsonPrimitive -> {
            // String waisi ki waisi — "5" number 5 NAHI banta (Python
            // json.loads jaisa; warna `seconds: "5"` galat compare hota).
            if (element.isString) element.contentOrNull
            else element.booleanOrNull ?: element.intOrNull ?: element.longOrNull
                ?: element.doubleOrNull ?: element.contentOrNull
        }
        else -> null
    }
}
