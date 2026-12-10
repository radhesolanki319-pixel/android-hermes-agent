package videoGenTest

import com.hermes.agent.plugins.DeepInfraVideoGenProvider
import com.hermes.agent.plugins.FalVideoGenProvider
import com.hermes.agent.plugins.ImageGenConfig
import com.hermes.agent.plugins.ImageGenSecrets
import com.hermes.agent.plugins.MapImageGenConfig
import com.hermes.agent.plugins.OpenRouterVideoGenProvider
import com.hermes.agent.plugins.VideoGenHttp
import com.hermes.agent.plugins.VideoGenProvider
import com.hermes.agent.plugins.VideoGenRegistry
import com.hermes.agent.plugins.VideoGenRequest
import com.hermes.agent.plugins.VideoGenResult
import com.hermes.agent.plugins.VideoGenStore
import com.hermes.agent.plugins.XaiVideoGenProvider
import com.hermes.agent.plugins.buildFalVideoPayload
import com.hermes.agent.plugins.buildOpenRouterVideoPayload
import com.hermes.agent.plugins.clampFalDuration
import com.hermes.agent.plugins.clampXaiVideoDuration
import com.hermes.agent.plugins.deepinfraVideoGenModels
import com.hermes.agent.plugins.jsonToVideoGenAny
import com.hermes.agent.plugins.normalizeFalFamilyKey
import com.hermes.agent.plugins.openRouterVideoAcceptableImageRef
import com.hermes.agent.plugins.openRouterVideoEntryCapabilities
import com.hermes.agent.plugins.openRouterVideoIsGenerative
import com.hermes.agent.plugins.openRouterVideoNearest
import com.hermes.agent.plugins.openRouterVideoPriceLabel
import com.hermes.agent.plugins.openRouterVideoRatio
import com.hermes.agent.plugins.resolveFalFamily
import com.hermes.agent.plugins.resolveXaiVideoModel
import com.hermes.agent.plugins.xaiVideoImageInput
import com.hermes.agent.plugins.xaiVideoInputFromPublicUrl
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** JSON writer — sorted keys, Python json.dumps(sort_keys=True) jaisa. */
fun toJson(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Number -> {
        if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()
    }
    is String -> "\"" + jsonEscape(v) + "\""
    is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
        .joinToString(",") { (k, vv) -> "\"${jsonEscape(k.toString())}\":${toJson(vv)}" } + "}"
    is List<*> -> "[" + v.joinToString(",") { toJson(it) } + "]"
    else -> "\"" + jsonEscape(v.toString()) + "\""
}

fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

fun norm(s: String): String = s.replace(
    Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "UUID")

fun case(tag: String, value: Any?) {
    println("CASE|$tag|${toJson(value)}")
}

fun ktCheck(name: String, ok: Boolean) {
    println("kt_$name|${if (ok) "PASS" else "FAIL"}")
}

/** VideoGenResult → CASE ke liye map (toJson parse karke). */
fun resultMap(r: VideoGenResult): Map<String, Any?> {
    val el = com.hermes.agent.plugins.VideoGenJson.parseToJsonElement(r.toJson())
    @Suppress("UNCHECKED_CAST")
    return jsonToVideoGenAny(el) as Map<String, Any?>
}

/** Sirf transport se azaad hisse (do fail cases ke liye — fal_client
 * SDK aur seedha REST alag-alag galti sandesh dete hain). */
fun resultCore(r: VideoGenResult): Map<String, Any?> = mapOf(
    "success" to r.success, "error_type" to r.errorType,
    "provider" to r.provider, "model" to r.model
)

// ---------------------------------------------------------------------------
// Fakes
// ---------------------------------------------------------------------------

sealed class Scripted {
    data class Resp(val status: Int, val body: String = "", val bytes: ByteArray? = null) : Scripted()
    data class Throw(val message: String) : Scripted()
}

class FakeHttp : VideoGenHttp {
    val requests = mutableListOf<Map<String, Any?>>()
    val downloads = mutableListOf<Map<String, Any?>>()
    val saves = mutableListOf<Map<String, Any?>>()
    val queue = ArrayDeque<Scripted>()

    private fun normHeaders(headers: Map<String, String>): Map<String, String> =
        headers.entries.associate { it.key to norm(it.value) }

    private fun pop(): Scripted =
        queue.removeFirstOrNull() ?: throw AssertionError("no scripted response")

    override fun postJson(
        url: String, headers: Map<String, String>, bodyJson: String,
        connectTimeoutMs: Long, readTimeoutMs: Long
    ): VideoGenHttp.Resp {
        val parsed = jsonToVideoGenAny(
            com.hermes.agent.plugins.VideoGenJson.parseToJsonElement(bodyJson))
        requests.add(mapOf("method" to "post", "url" to url, "json" to parsed,
            "headers" to normHeaders(headers)))
        val item = pop()
        if (item is Scripted.Throw) throw IllegalStateException(item.message)
        val resp = item as Scripted.Resp
        return VideoGenHttp.Resp(resp.status, resp.body, resp.bytes)
    }

    override fun get(
        url: String, headers: Map<String, String>, timeoutMs: Long
    ): VideoGenHttp.Resp {
        requests.add(mapOf("method" to "get", "url" to url,
            "headers" to normHeaders(headers)))
        val item = pop()
        if (item is Scripted.Throw) throw IllegalStateException(item.message)
        val resp = item as Scripted.Resp
        return VideoGenHttp.Resp(resp.status, resp.body, resp.bytes)
    }

    override fun getBytes(
        url: String, headers: Map<String, String>, timeoutMs: Long
    ): VideoGenHttp.Resp {
        downloads.add(mapOf("url" to url))
        val item = pop()
        if (item is Scripted.Throw) throw IllegalStateException(item.message)
        val resp = item as Scripted.Resp
        return VideoGenHttp.Resp(resp.status, resp.body, resp.bytes)
    }

    /** FAL queue submits — asal fal_client.submit(endpoint, arguments) jaisa. */
    fun falSubmits(): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        for (req in requests) {
            val url = req["url"] as? String ?: continue
            if (!url.startsWith("https://queue.fal.run/")) continue
            @Suppress("UNCHECKED_CAST")
            val body = req["json"] as? Map<String, Any?> ?: continue
            out.add(mapOf(
                "endpoint" to url.removePrefix("https://queue.fal.run/"),
                "arguments" to (body["input"] ?: emptyMap<String, Any?>())
            ))
        }
        return out
    }

    /** DeepInfra engine calls — asal openai SDK (create/retrieve/download) jaisa. */
    fun openAiCalls(): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        for (req in requests) {
            val url = req["url"] as? String ?: continue
            val method = req["method"] as? String ?: continue
            if (method == "post" && url.endsWith("/videos")) {
                out.add(mapOf("create" to (req["json"] ?: emptyMap<String, Any?>())))
            } else if (method == "get" && "/videos/" in url) {
                out.add(mapOf("retrieve" to url.substringAfterLast("/videos/")))
            }
        }
        for (dl in downloads) {
            val url = dl["url"] as? String ?: continue
            if (url.endsWith("/content")) {
                out.add(mapOf("download_content" to url.substringAfter("/videos/").removeSuffix("/content")))
            }
        }
        return out
    }
}

class FakeSecrets(
    var map: Map<String, String> = emptyMap(),
    var xaiOAuth: String? = null
) : ImageGenSecrets {
    override fun getKey(slot: String): String? = map[slot]
    override fun getCodexCredential(): Pair<String, String>? = null
    override fun getXaiOAuthToken(): String? = xaiOAuth
}

class FakeStore : VideoGenStore {
    val saves = mutableListOf<Map<String, Any?>>()
    override fun saveVideo(bytes: ByteArray, extension: String, prefix: String): String {
        val path = "/tmp/vg-oracle/$prefix.mp4"
        saves.add(mapOf("saved" to path))
        return path
    }
}

fun resp(status: Int, json: Map<String, Any?>? = null, text: String = ""): Scripted.Resp {
    val body = json?.let { toJson(it) } ?: text
    return Scripted.Resp(status, body)
}

fun respText(status: Int, text: String): Scripted.Resp = Scripted.Resp(status, text)

fun jsonObj(text: String): JsonObject =
    com.hermes.agent.plugins.VideoGenJson.parseToJsonElement(text).jsonObject

fun main() = runBlocking {
    val http = FakeHttp()
    val secrets = FakeSecrets()
    val store = FakeStore()
    var config: ImageGenConfig = MapImageGenConfig(emptyMap())

    fun reset(
        sec: Map<String, String> = emptyMap(), cfg: Map<String, Any?> = emptyMap(),
        responses: List<Scripted> = emptyList()
    ) {
        secrets.map = sec
        secrets.xaiOAuth = null
        config = MapImageGenConfig(cfg)
        http.requests.clear()
        http.downloads.clear()
        http.queue.clear()
        http.queue.addAll(responses)
        store.saves.clear()
    }

    fun falProvider() = FalVideoGenProvider(secrets, config, http, store, noSleep = true)
    fun xaiProvider() = XaiVideoGenProvider(secrets, config, http, store, noSleep = true)
    fun diProvider() = DeepInfraVideoGenProvider(secrets, config, http, store, noSleep = true)
    fun orProvider() = OpenRouterVideoGenProvider(secrets, config, http, store, noSleep = true)

    fun falQueueSubmit(requestId: String = "req-1") = resp(200, mapOf(
        "request_id" to requestId,
        "status_url" to "https://queue.fal.run/status/$requestId",
        "response_url" to "https://queue.fal.run/response/$requestId"))
    fun falCompleted(result: Map<String, Any?>) = listOf(
        resp(200, mapOf("status" to "COMPLETED")), resp(200, result))

    // =======================================================================
    // FAL — pure functions
    // =======================================================================
    val fams = com.hermes.agent.plugins.FAL_VIDEO_FAMILIES
    case("fal_families_count", mapOf("count" to fams.size, "ids" to fams.keys.sorted()))
    case("fal_clamp_enum", mapOf(
        "v5" to clampFalDuration(fams.getValue("veo3.1"), 5),
        "v7" to clampFalDuration(fams.getValue("veo3.1"), 7),
        "v20" to clampFalDuration(fams.getValue("veo3.1"), 20),
        "vNone" to clampFalDuration(fams.getValue("veo3.1"), null)))
    case("fal_clamp_range", mapOf(
        "p0" to clampFalDuration(fams.getValue("pixverse-v6"), 0),
        "p20" to clampFalDuration(fams.getValue("pixverse-v6"), 20),
        "p7" to clampFalDuration(fams.getValue("pixverse-v6"), 7)))
    case("fal_clamp_cap", mapOf(
        "ltx20_1440" to clampFalDuration(fams.getValue("ltx-2.5"), 20, "1440p"),
        "ltx20_720" to clampFalDuration(fams.getValue("ltx-2.5"), 20, "720p"),
        "ltx7" to clampFalDuration(fams.getValue("ltx-2.5"), 7)))
    case("fal_normalize", mapOf(
        "id" to normalizeFalFamilyKey("pixverse-v6"),
        "endpoint" to normalizeFalFamilyKey("fal-ai/pixverse/v6/text-to-video"),
        "stem" to normalizeFalFamilyKey("bytedance/seedance-2.0"),
        "veo_endpoint" to normalizeFalFamilyKey("fal-ai/veo3.1"),
        "unknown" to normalizeFalFamilyKey("unknown-thing"),
        "empty" to normalizeFalFamilyKey(""),
        "mini_segment" to normalizeFalFamilyKey("bytedance/seedance-2.0/mini/text-to-video")))
    case("fal_payload_pixverse_t2v", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("pixverse-v6"), prompt = "a cat", imageUrl = null, duration = 7,
        aspectRatio = "16:9", resolution = "720p", negativePrompt = "bad",
        audio = true, seed = 42)))
    case("fal_payload_pixverse_i2v", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("pixverse-v6"), prompt = "a cat", imageUrl = "https://x/img.png", duration = 7,
        aspectRatio = "9:16", resolution = "1080p", negativePrompt = null,
        audio = null, seed = null)))
    case("fal_payload_veo", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("veo3.1"), prompt = "cinematic", imageUrl = null, duration = 5,
        aspectRatio = "9:16", resolution = "4k", negativePrompt = "blur",
        audio = true, seed = 7)))
    case("fal_payload_ltx25", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("ltx-2.5"), prompt = "fast", imageUrl = null, duration = 20,
        aspectRatio = "16:9", resolution = "2k", negativePrompt = null,
        audio = true, seed = 3)))
    case("fal_payload_minimax_max_i2v", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("minimax-h3-max"), prompt = "hi", imageUrl = "https://x/i.png", duration = 8,
        aspectRatio = "16:9", resolution = "1080p", negativePrompt = null,
        audio = null, seed = 11)))
    case("fal_payload_kling_i2v", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("kling-v3"), prompt = "hi", imageUrl = "https://x/i.png", duration = 6,
        aspectRatio = "16:9", resolution = "720p", negativePrompt = "low",
        audio = false, seed = null)))
    case("fal_payload_wan", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("wan-3.0"), prompt = "hi", imageUrl = "https://x/i.png", duration = 12,
        aspectRatio = "9:16", resolution = "720p", negativePrompt = null,
        audio = true, seed = 5)))
    case("fal_payload_seedance25_i2v", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("seedance-2.5"), prompt = "hi", imageUrl = "https://x/i.png", duration = 10,
        aspectRatio = "16:9", resolution = "720p", negativePrompt = null,
        audio = null, seed = null)))
    case("fal_payload_ltx23", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("ltx-2.3"), prompt = "hi", imageUrl = null, duration = 9,
        aspectRatio = "21:9", resolution = "1080p", negativePrompt = "n",
        audio = true, seed = 2)))
    case("fal_payload_negative_ws", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("pixverse-v6"), prompt = "hi", imageUrl = null, duration = 5,
        aspectRatio = "16:9", resolution = "720p", negativePrompt = "   ",
        audio = null, seed = null)))
    case("fal_payload_negative_empty", mapOf("payload" to buildFalVideoPayload(
        fams.getValue("pixverse-v6"), prompt = "hi", imageUrl = null, duration = 5,
        aspectRatio = "16:9", resolution = "720p", negativePrompt = "",
        audio = null, seed = null)))
    case("fal_list_models", mapOf("rows" to falProvider().listModels()))
    case("fal_default_model", mapOf("default" to falProvider().defaultModel()))
    case("fal_capabilities_default", mapOf("caps" to falProvider().capabilities()))
    reset(cfg = mapOf("model" to "veo3.1"))
    case("fal_capabilities_veo", mapOf("caps" to falProvider().capabilities()))
    reset(cfg = mapOf("fal" to mapOf("model" to "minimax-h3-max")))
    case("fal_capabilities_h3max", mapOf("caps" to falProvider().capabilities()))
    reset()
    case("fal_setup_schema", mapOf("schema" to falProvider().setupSchema()))

    // --- FAL generate (fake queue API) ---
    val falVideo = mapOf("video" to mapOf(
        "url" to "https://cdn.fal/v.mp4", "file_size" to 12345, "content_type" to "video/mp4"))
    reset(sec = mapOf("fal" to "fal-key"),
        responses = listOf(falQueueSubmit()) + falCompleted(falVideo))
    run {
        val r = falProvider().generate(VideoGenRequest("a cat", duration = 7,
            aspectRatio = "16:9", resolution = "720p"))
        case("fal_generate_t2v", mapOf("result" to resultMap(r), "submits" to http.falSubmits()))
    }

    reset(sec = mapOf("fal" to "fal-key"),
        responses = listOf(falQueueSubmit("req-2")) + falCompleted(mapOf("video" to mapOf(
            "url" to "https://cdn.fal/v.mp4", "file_size" to 999, "content_type" to "video/mp4"))) +
            listOf(falQueueSubmit("req-3")) + falCompleted(mapOf("video" to mapOf(
                "url" to "https://cdn.fal/v-hd.mp4", "content_type" to "video/mp4"))))
    run {
        val r = falProvider().generate(VideoGenRequest("a cat", model = "pixverse-v6", upscale = true))
        case("fal_generate_upscale", mapOf("result" to resultMap(r), "submits" to http.falSubmits()))
    }

    reset(sec = mapOf("fal" to "fal-key"),
        responses = listOf(falQueueSubmit("req-4")) + falCompleted(mapOf("video" to mapOf(
            "url" to "https://cdn.fal/v.mp4"))) +
            listOf(falQueueSubmit("req-5"),
                resp(200, mapOf("status" to "FAILED", "error" to "upscale boom"))))
    run {
        val r = falProvider().generate(VideoGenRequest("a cat", upscale = true))
        case("fal_generate_upscale_fail", mapOf("result" to resultMap(r), "submits" to http.falSubmits()))
    }

    reset()
    run {
        val r = falProvider().generate(VideoGenRequest("a cat"))
        case("fal_generate_no_key", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("fal" to "fal-key"))
    run {
        val r = falProvider().generate(VideoGenRequest("   "))
        case("fal_generate_no_prompt", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("fal" to "fal-key"),
        responses = listOf(falQueueSubmit("req-6"),
            resp(200, mapOf("status" to "FAILED", "error" to "boom"))))
    run {
        val r = falProvider().generate(VideoGenRequest("a cat"))
        case("fal_generate_api_error", mapOf("result" to resultCore(r)))
    }

    reset(sec = mapOf("fal" to "fal-key"),
        responses = listOf(falQueueSubmit("req-7")) + falCompleted(emptyMap()))
    run {
        val r = falProvider().generate(VideoGenRequest("a cat"))
        case("fal_generate_no_url", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("fal" to "fal-key"),
        responses = listOf(respText(500, "submit boom")))
    run {
        val r = falProvider().generate(VideoGenRequest("a cat"))
        case("fal_generate_submit_fail", mapOf("result" to resultCore(r)))
    }

    // =======================================================================
    // xAI — pure functions + generate (fake HTTP)
    // =======================================================================
    case("xai_clamp", mapOf(
        "none" to clampXaiVideoDuration(null),
        "zero" to clampXaiVideoDuration(0),
        "over" to clampXaiVideoDuration(20),
        "refs12" to clampXaiVideoDuration(12, hasReferenceImages = true),
        "refs8" to clampXaiVideoDuration(8, hasReferenceImages = true),
        "extend" to clampXaiVideoDuration(null, maxSeconds = 10, default = 6)))
    case("xai_resolve_model", mapOf(
        "text_none" to resolveXaiVideoModel(null, "text", false),
        "image_none" to resolveXaiVideoModel(null, "image", false),
        "text_i2v" to resolveXaiVideoModel("grok-imagine-video-1.5", "text", false),
        "text_custom" to resolveXaiVideoModel("custom-1", "text", false),
        "text_custom_explicit" to resolveXaiVideoModel("custom-1", "text", true),
        "image_i2v_explicit" to resolveXaiVideoModel("grok-imagine-video-1.5", "image", true)))
    case("xai_image_input", mapOf(
        "https" to xaiVideoImageInput("https://x/i.png"),
        "data" to xaiVideoImageInput("data:image/png;base64,AAA"),
        "local_png" to xaiVideoImageInput("/tmp/vg-oracle/pic.png"),
        "local_txt" to xaiVideoImageInput("/tmp/vg-oracle/note.txt"),
        "missing" to xaiVideoImageInput("/tmp/vg-oracle/nope.png"),
        "empty" to xaiVideoImageInput(""),
        "tilde" to xaiVideoImageInput("~/vg-oracle/pic.png")))
    case("xai_video_input", mapOf(
        "https" to xaiVideoInputFromPublicUrl("https://x/v.mp4"),
        "local_mp4" to xaiVideoInputFromPublicUrl("/tmp/vg-oracle/clip.mp4"),
        "bad" to xaiVideoInputFromPublicUrl("notaurl")))
    case("xai_models", mapOf(
        "models" to xaiProvider().listModels(),
        "default" to xaiProvider().defaultModel(),
        "caps" to xaiProvider().capabilities(),
        "setup" to xaiProvider().setupSchema()))
    reset()
    case("xai_available", mapOf("no_creds" to xaiProvider().isAvailable()))

    fun xaiDone(video: Map<String, Any?>, extra: Map<String, Any?> = emptyMap(),
                requestId: String = "r1"): List<Scripted> {
        val body = LinkedHashMap<String, Any?>()
        body["status"] = "done"
        body["video"] = video
        body.putAll(extra)
        return listOf(resp(200, mapOf("request_id" to requestId)), resp(200, body))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = xaiDone(mapOf("url" to "https://temp/x.mp4", "duration" to 8),
            mapOf("model" to "grok-imagine-video", "usage" to mapOf("cost" to 0.5))))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat"))
        case("xai_generate_t2v", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = xaiDone(mapOf(
            "file_output" to mapOf("public_url" to "https://cdn.x/v.mp4", "filename" to "v.mp4"),
            "url" to "https://temp/x2.mp4"), requestId = "r2"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("animate", imageUrl = "https://x/i.png"))
        case("xai_generate_i2v_stored", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = xaiDone(mapOf("url" to "https://temp/x3.mp4"), requestId = "r3"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat",
            referenceImageUrls = listOf("https://x/a.png", "https://x/b.png"), duration = 12))
        case("xai_generate_refs", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = xaiDone(mapOf("url" to "https://temp/x4.mp4"), requestId = "r4"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat", model = "grok-imagine-video-1.5",
            referenceImageUrls = listOf("https://x/a.png")))
        case("xai_generate_refs_i2v_model", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat", imageUrl = "not-a-url"))
        case("xai_generate_bad_image", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("xai" to "xai-key"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat",
            referenceImageUrls = (0 until 8).map { "https://x/$it.png" }))
        case("xai_generate_too_many_refs", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("xai" to "xai-key"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat", imageUrl = "https://x/i.png",
            referenceImageUrls = listOf("https://x/a.png")))
        case("xai_generate_conflict", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("xai" to "xai-key"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("   "))
        case("xai_generate_no_prompt", mapOf("result" to resultMap(r)))
    }

    reset()
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat"))
        case("xai_generate_no_creds", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = listOf(respText(400, "bad request")))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat"))
        case("xai_generate_submit_400", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = listOf(resp(200, mapOf("request_id" to "r5")),
            resp(200, mapOf("status" to "failed", "error" to mapOf("message" to "bad render")))))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat"))
        case("xai_generate_failed", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = listOf(resp(200, mapOf("request_id" to "r6")),
            resp(200, mapOf("status" to "expired"))))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat"))
        case("xai_generate_expired", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = xaiDone(emptyMap(), requestId = "r7"))
    run {
        val r = xaiProvider().generate(VideoGenRequest("a cat"))
        case("xai_generate_no_url", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    // --- xAI edit / extend ---
    reset(sec = mapOf("xai" to "xai-key"),
        responses = xaiDone(mapOf("url" to "https://temp/x8.mp4"), requestId = "r8"))
    run {
        val r = xaiProvider().editVideo("make it rain", "https://cdn.x/v.mp4")
        case("xai_edit", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"),
        responses = xaiDone(mapOf("url" to "https://temp/x9.mp4"), requestId = "r9"))
    run {
        val r = xaiProvider().extendVideo("continue", "https://cdn.x/v.mp4", duration = 12)
        case("xai_extend", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("xai" to "xai-key"))
    run {
        val r = xaiProvider().editVideo("x", "notaurl")
        case("xai_edit_bad_video", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("xai" to "xai-key"))
    run {
        val r = xaiProvider().editVideo("  ", "https://cdn.x/v.mp4")
        case("xai_edit_no_prompt", mapOf("result" to resultMap(r)))
    }

    // =======================================================================
    // DeepInfra — catalog filter + OpenAI-compatible engine (fake HTTP)
    // =======================================================================
    val diCatalog = kotlinx.serialization.json.buildJsonArray {
        add(buildJsonObject {
            put("id", "Wan-AI/Wan2.2-T2V-A14B")
            put("metadata", buildJsonObject {
                put("tags", JsonArray(listOf(JsonPrimitive("video-gen"))))
                put("description", "Wan text to video model with great motion and a very long description that goes on and on beyond eighty characters for sure yes")
            })
        })
        add(buildJsonObject {
            put("id", "owner/p-video")
            put("metadata", buildJsonObject {
                put("tags", JsonArray(listOf(JsonPrimitive("video-gen"), JsonPrimitive("chat"))))
                put("description", "short")
            })
        })
        add(buildJsonObject {
            put("id", "owner/chat-only")
            put("metadata", buildJsonObject {
                put("tags", JsonArray(listOf(JsonPrimitive("chat"))))
                put("description", "chat")
            })
        })
        add(buildJsonObject {
            put("id", "owner/nostub")
            put("metadata", kotlinx.serialization.json.JsonNull)
        })
        add(buildJsonObject {
            put("id", "owner/notags")
            put("metadata", buildJsonObject { put("description", "no tags here") })
        })
        add(buildJsonObject {
            put("metadata", buildJsonObject {
                put("tags", JsonArray(listOf(JsonPrimitive("video-gen"))))
            })
        })
    }
    case("di_models_filter", mapOf("rows" to deepinfraVideoGenModels(diCatalog)))
    case("di_capabilities", mapOf("caps" to diProvider().capabilities()))
    case("di_setup_schema", mapOf("schema" to diProvider().setupSchema()))

    val diCatalogJson = mapOf("data" to listOf(
        mapOf("id" to "Wan-AI/Wan2.2-T2V-A14B",
            "metadata" to mapOf("tags" to listOf("video-gen"), "description" to "Wan"))))
    fun diEngineJob(status: String, data: Any? = null, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        val job = LinkedHashMap<String, Any?>()
        job["id"] = "job-1"
        job["status"] = status
        if (data != null) job["data"] = data
        job.putAll(extra)
        return job
    }

    reset(sec = mapOf("deepinfra" to "di-key"),
        responses = listOf(
            resp(200, diCatalogJson),
            resp(200, diEngineJob("completed", listOf(mapOf("url" to "https://cdn.di/v.mp4")))),
            Scripted.Resp(200, "", "FAKEVIDEO".toByteArray())))
    run {
        val r = diProvider().generate(VideoGenRequest("a cat", duration = 5))
        case("di_generate", mapOf("result" to resultMap(r),
            "create" to (http.requests.firstOrNull { (it["method"] as? String) == "post" }?.get("json")),
            "openai_calls" to http.openAiCalls(), "saves" to store.saves.toList()))
    }

    reset(sec = mapOf("deepinfra" to "di-key"),
        responses = listOf(
            resp(200, diCatalogJson),
            resp(200, diEngineJob("queued")),
            resp(200, diEngineJob("completed", listOf(mapOf("url" to "https://cdn.di/v2.mp4")))),
            Scripted.Resp(200, "", "FAKEVIDEO".toByteArray())))
    run {
        val r = diProvider().generate(VideoGenRequest("a cat", duration = 5))
        case("di_generate_poll", mapOf("result" to resultMap(r),
            "create" to (http.requests.firstOrNull { (it["method"] as? String) == "post" }?.get("json")),
            "openai_calls" to http.openAiCalls(), "saves" to store.saves.toList()))
    }

    reset(sec = mapOf("deepinfra" to "di-key"),
        responses = listOf(
            resp(200, diCatalogJson),
            resp(200, diEngineJob("failed", extra = mapOf("error" to "boom")))))
    run {
        val r = diProvider().generate(VideoGenRequest("a cat"))
        case("di_generate_failed", mapOf("result" to resultMap(r),
            "create" to (http.requests.firstOrNull { (it["method"] as? String) == "post" }?.get("json")),
            "openai_calls" to http.openAiCalls()))
    }

    reset(sec = mapOf("deepinfra" to "di-key"),
        responses = listOf(
            resp(200, diCatalogJson),
            resp(200, diEngineJob("completed", emptyList<Map<String, Any?>>())),
            Scripted.Resp(200, "", "FAKEVIDEO".toByteArray())))
    run {
        val r = diProvider().generate(VideoGenRequest("a cat"))
        case("di_generate_content_fallback", mapOf("result" to resultMap(r),
            "create" to (http.requests.firstOrNull { (it["method"] as? String) == "post" }?.get("json")),
            "openai_calls" to http.openAiCalls(), "saves" to store.saves.toList()))
    }

    reset(sec = mapOf("deepinfra" to "di-key"),
        responses = listOf(resp(200, mapOf("data" to emptyList<Map<String, Any?>>()))))
    run {
        val r = diProvider().generate(VideoGenRequest("a cat"))
        case("di_generate_no_model", mapOf("result" to resultMap(r)))
    }

    reset()
    run {
        val r = diProvider().generate(VideoGenRequest("a cat"))
        case("di_generate_no_key", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("deepinfra" to "di-key"),
        responses = listOf(resp(200, diCatalogJson)))
    run {
        val r = diProvider().generate(VideoGenRequest("   "))
        case("di_generate_no_prompt", mapOf("result" to resultMap(r)))
    }

    // =======================================================================
    // OpenRouter — pure functions + generate (fake HTTP)
    // =======================================================================
    val orEntry: Map<String, Any?> = mapOf(
        "id" to "minimax/hailuo-3-max",
        "name" to "MiniMax: Hailuo 3 Max",
        "supported_durations" to listOf(5, 6, 8, 10, 15),
        "supported_resolutions" to listOf("768p", "480p"),
        "supported_aspect_ratios" to listOf("21:9", "16:9", "4:3", "1:1", "3:4", "9:16"),
        "supported_frame_images" to listOf("first_frame", "last_frame"),
        "generate_audio" to false, "seed" to false,
        "pricing_skus" to mapOf("duration_seconds_480p" to "0.05", "duration_seconds_768p" to "0.08"))
    case("or_price_label", mapOf(
        "range" to openRouterVideoPriceLabel(mapOf("duration_seconds_480p" to "0.05", "duration_seconds_768p" to "0.08")),
        "single" to openRouterVideoPriceLabel(mapOf("duration_seconds_480p" to "0.10")),
        "cents" to openRouterVideoPriceLabel(mapOf("cents_per_second_output" to "5")),
        "token" to openRouterVideoPriceLabel(mapOf("tokens" to "1")),
        "empty" to openRouterVideoPriceLabel(emptyMap<String, Any?>()),
        "nondict" to openRouterVideoPriceLabel("x")))
    case("or_ratio", mapOf(
        "169" to openRouterVideoRatio("16:9"),
        "bad" to openRouterVideoRatio("bad"),
        "zero" to openRouterVideoRatio("1:0")))
    case("or_nearest", mapOf(
        "dur7" to openRouterVideoNearest(7, listOf(5, 6, 8, 10)),
        "dur9" to openRouterVideoNearest(9, listOf(5, 6, 8, 10)),
        "dur5" to openRouterVideoNearest(5, listOf(5, 6, 8, 10)),
        "res1080" to openRouterVideoNearest("1080p", listOf("768p", "480p"),
            com.hermes.agent.plugins.OPENROUTER_VIDEO_RESOLUTION_HEIGHT),
        "res720" to openRouterVideoNearest("720p", listOf("480p", "1080p"),
            com.hermes.agent.plugins.OPENROUTER_VIDEO_RESOLUTION_HEIGHT),
        "res_unknown" to openRouterVideoNearest("9K", listOf("768p", "480p"),
            com.hermes.agent.plugins.OPENROUTER_VIDEO_RESOLUTION_HEIGHT),
        "ar43" to openRouterVideoNearest("4:3", listOf("16:9", "1:1")),
        "ar_empty" to openRouterVideoNearest("16:9", emptyList<Any?>())))
    case("or_is_generative", mapOf(
        "yes" to openRouterVideoIsGenerative(mapOf("supported_durations" to listOf(5))),
        "no" to openRouterVideoIsGenerative(emptyMap()),
        "empty" to openRouterVideoIsGenerative(mapOf("supported_durations" to emptyList<Int>()))))
    case("or_entry_caps", mapOf(
        "full" to openRouterVideoEntryCapabilities(orEntry),
        "empty" to openRouterVideoEntryCapabilities(emptyMap())))
    case("or_build_payload", mapOf("payload" to buildOpenRouterVideoPayload(
        orEntry, model = "minimax/hailuo-3-max", prompt = "a cat",
        imageUrl = "https://x/i.png",
        referenceImageUrls = listOf("https://x/a.png", "https://x/b.png", "https://x/c.png", "https://x/d.png"),
        duration = 7, aspectRatio = "4:3", resolution = "1080p", audio = true, seed = 5)))
    case("or_build_payload_text", mapOf("payload" to buildOpenRouterVideoPayload(
        orEntry, model = "minimax/hailuo-3-max", prompt = "a cat",
        imageUrl = null, referenceImageUrls = null,
        duration = null, aspectRatio = "16:9", resolution = "720p", audio = null, seed = null)))
    case("or_acceptable_ref", mapOf(
        "https" to openRouterVideoAcceptableImageRef("https://x/i.png"),
        "data" to openRouterVideoAcceptableImageRef("data:image/png;base64,AAA"),
        "http" to openRouterVideoAcceptableImageRef("http://x/i.png"),
        "local" to openRouterVideoAcceptableImageRef("/tmp/x.png")))
    case("or_fallback_catalog", mapOf("catalog" to com.hermes.agent.plugins.OPENROUTER_VIDEO_FALLBACK_CATALOG))

    val orCatalogVeos = mapOf("data" to listOf(
        orEntry,
        mapOf("id" to "google/veo-3.1", "name" to "Veo 3.1",
            "supported_durations" to listOf(4, 6, 8),
            "supported_resolutions" to listOf("720p", "1080p"),
            "supported_aspect_ratios" to listOf("16:9", "9:16"),
            "supported_frame_images" to listOf("first_frame"),
            "generate_audio" to true, "seed" to true,
            "pricing_skus" to mapOf("duration_seconds_720p" to "0.20")),
        mapOf("id" to "edit-only-model", "name" to "Edit only",
            "supported_resolutions" to listOf("720p"))))

    reset(sec = mapOf("openrouter" to "or-key"),
        responses = listOf(Scripted.Throw("network down")))
    run {
        val p = orProvider()
        case("or_catalog_fallback", mapOf("models" to p.listModels()))
    }

    reset(sec = mapOf("openrouter" to "or-key"),
        responses = listOf(resp(200, orCatalogVeos)))
    run {
        val p = orProvider()
        case("or_list_models", mapOf("models" to p.listModels()))
    }

    reset(sec = mapOf("openrouter" to "or-key"), cfg = mapOf("model" to "google/veo-3.1"),
        responses = listOf(resp(200, mapOf("data" to listOf(
            mapOf("id" to "google/veo-3.1", "name" to "Veo 3.1",
                "supported_durations" to listOf(4, 6, 8),
                "supported_resolutions" to listOf("720p", "1080p"),
                "supported_aspect_ratios" to listOf("16:9", "9:16"),
                "supported_frame_images" to listOf("first_frame"),
                "generate_audio" to true, "seed" to true,
                "pricing_skus" to mapOf("duration_seconds_720p" to "0.20")))))))
    run {
        val p = orProvider()
        case("or_capabilities_known", mapOf("caps" to p.capabilities()))
    }

    reset(sec = mapOf("openrouter" to "or-key"), cfg = mapOf("model" to "brand-new/model"),
        responses = listOf(Scripted.Throw("down")))
    run {
        val p = orProvider()
        case("or_capabilities_unknown", mapOf("caps" to p.capabilities()))
    }

    case("or_setup_schema", mapOf("schema" to orProvider().setupSchema()))

    reset(sec = mapOf("openrouter" to "or-key"),
        responses = listOf(
            resp(200, mapOf("data" to listOf(orEntry))),
            resp(200, mapOf("id" to "job-9")),
            resp(200, mapOf("status" to "completed", "usage" to mapOf("cost" to 0.25))),
            Scripted.Resp(200, "", "FAKEVIDEO".toByteArray())))
    run {
        val r = orProvider().generate(VideoGenRequest("a cat", duration = 7,
            aspectRatio = "16:9", resolution = "720p"))
        case("or_generate", mapOf("result" to resultMap(r),
            "requests" to http.requests.toList(), "saves" to store.saves.toList()))
    }

    reset(sec = mapOf("openrouter" to "or-key"),
        responses = listOf(
            resp(200, mapOf("data" to listOf(orEntry))),
            resp(400, mapOf("error" to mapOf("message" to "bad model")))))
    run {
        val r = orProvider().generate(VideoGenRequest("a cat"))
        case("or_generate_400", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("openrouter" to "or-key"),
        responses = listOf(
            resp(200, mapOf("data" to listOf(orEntry))),
            resp(200, emptyMap())))
    run {
        val r = orProvider().generate(VideoGenRequest("a cat"))
        case("or_generate_no_job_id", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("openrouter" to "or-key"),
        responses = listOf(
            resp(200, mapOf("data" to listOf(orEntry))),
            resp(200, mapOf("id" to "job-10")),
            resp(200, mapOf("status" to "failed", "error" to "render fail"))))
    run {
        val r = orProvider().generate(VideoGenRequest("a cat"))
        case("or_generate_job_failed", mapOf("result" to resultMap(r), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("openrouter" to "or-key"))
    run {
        val r = orProvider().generate(VideoGenRequest("a cat", imageUrl = "http://x/i.png"))
        case("or_generate_bad_image", mapOf("result" to resultMap(r)))
    }

    reset(sec = mapOf("openrouter" to "or-key"))
    run {
        val r = orProvider().generate(VideoGenRequest("   "))
        case("or_generate_no_prompt", mapOf("result" to resultMap(r)))
    }

    reset()
    run {
        val r = orProvider().generate(VideoGenRequest("a cat"))
        case("or_generate_no_key", mapOf("result" to resultMap(r)))
    }

    // =======================================================================
    // Contract shapes
    // =======================================================================
    case("contract_success", mapOf("out" to resultMap(VideoGenResult.success(
        video = "https://x/v.mp4", model = "m", prompt = "hi", modality = "text",
        aspectRatio = "16:9", duration = 5, provider = "fal",
        extra = mapOf("endpoint" to "e", "model" to "ignored")))))
    case("contract_error", mapOf("out" to resultMap(VideoGenResult.error(
        error = "boom", errorType = "api_error", provider = "xai", model = "m",
        prompt = "hi", aspectRatio = "16:9"))))
    val dummyProvider = object : VideoGenProvider {
        override val providerId: String = "dummy"
        override val label: String = "Dummy"
        override fun isAvailable(): Boolean = true
        override suspend fun generate(request: VideoGenRequest): VideoGenResult {
            throw NotImplementedError()
        }
    }
    case("contract_caps_default", mapOf("caps" to dummyProvider.capabilities()))

    // =======================================================================
    // Kotlin-only checks
    // =======================================================================
    val registry = VideoGenRegistry(listOf(
        falProvider(), xaiProvider(), diProvider(), orProvider()))
    ktCheck("registry_ids", registry.providers.map { it.providerId } ==
        listOf("fal", "xai", "deepinfra", "openrouter"))
    ktCheck("registry_find", registry.find("FAL")?.providerId == "fal")
    ktCheck("registry_find_unknown", registry.find("nope") == null)
    ktCheck("registry_available_none", registry.available().isEmpty())
    ktCheck("fal_family_count_20", fams.size == 20)
    ktCheck("engine_terminal", com.hermes.agent.plugins.OpenAiCompatibleVideoGenEngine.TERMINAL_STATUSES ==
        setOf("completed", "succeeded", "failed", "error", "cancelled", "canceled"))
    ktCheck("engine_output_url_data", com.hermes.agent.plugins.OpenAiCompatibleVideoGenEngine.outputUrl(
        jsonObj("""{"data":[{"url":"https://x/v.mp4"}]}""")) == "https://x/v.mp4")
    ktCheck("engine_output_url_direct", com.hermes.agent.plugins.OpenAiCompatibleVideoGenEngine.outputUrl(
        jsonObj("""{"url":"https://x/v2.mp4"}""")) == "https://x/v2.mp4")
    ktCheck("engine_output_url_nested", com.hermes.agent.plugins.OpenAiCompatibleVideoGenEngine.outputUrl(
        jsonObj("""{"video":{"url":"https://x/v3.mp4"}}""")) == "https://x/v3.mp4")
    ktCheck("engine_output_url_none", com.hermes.agent.plugins.OpenAiCompatibleVideoGenEngine.outputUrl(
        jsonObj("""{"status":"completed"}""")) == null)
}
