package com.hermes.agent.plugins

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64

/**
 * Image-gen providers oracle — Kotlin vs asal Python (oracle.py).
 * `CASE|name|json` lines compare.py se milti hain; `kt_` lines Kotlin-only
 * flow checks hain (fake HTTP + temp dir). `generate()` suspend hai, isliye
 * runBlocking me chalti hai.
 */
fun check(name: String, cond: Boolean) {
    println("kt_$name ${if (cond) "PASS" else "FAIL"}")
    if (!cond) throw AssertionError("kt check failed: $name")
}

fun emit(name: String, value: JsonElement) {
    println("CASE|$name|${ImageGenJson.encodeToString(JsonElement.serializer(), value)}")
}

fun emitAny(name: String, value: Any?) = emit(name, anyToJson(value))

fun obj(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in pairs) put(k, anyToJson(v))
}

class FakeSecrets(
    private val keys: Map<String, String> = emptyMap(),
    private val codex: Pair<String, String>? = null,
    private val xaiOAuth: String? = null
) : ImageGenSecrets {
    override fun getKey(slot: String): String? = keys[slot]
    override fun getCodexCredential(): Pair<String, String>? = codex
    override fun getXaiOAuthToken(): String? = xaiOAuth
}

/** Fake HTTP — handler list se (method, url-substring) match karke jawab deta hai. */
class FakeHttp : ImageGenHttp {
    val calls = mutableListOf<Triple<String, String, String>>()
    val handlers = mutableListOf<(String, String, String) -> ImageGenHttpResponse?>()
    val byteHandlers = mutableListOf<(String) -> Triple<Int, ByteArray?, String?>?>()

    private fun route(method: String, url: String, body: String): ImageGenHttpResponse {
        calls.add(Triple(method, url, body))
        for (h in handlers) {
            val r = h(method, url, body)
            if (r != null) return r
        }
        return ImageGenHttpResponse(404, "{}")
    }

    override fun postJson(
        url: String, headers: Map<String, String>, bodyJson: String,
        connectTimeoutMs: Long, readTimeoutMs: Long
    ): ImageGenHttpResponse = route("POST", url, bodyJson)

    override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): ImageGenHttpResponse =
        route("GET", url, "")

    override fun getBytes(
        url: String, headers: Map<String, String>, timeoutMs: Long
    ): Triple<Int, ByteArray?, String?> {
        for (h in byteHandlers) {
            val r = h(url)
            if (r != null) return r
        }
        return Triple(404, null, null)
    }

    override fun postMultipart(
        url: String, headers: Map<String, String>, fields: Map<String, String>,
        files: List<Triple<String, ByteArray, String>>,
        connectTimeoutMs: Long, readTimeoutMs: Long
    ): ImageGenHttpResponse {
        calls.add(Triple("MULTIPART", url, fields.toString()))
        for (h in handlers) {
            val r = h("MULTIPART", url, fields.toString())
            if (r != null) return r
        }
        return ImageGenHttpResponse(404, "{}")
    }
}

fun okJson(body: String) = ImageGenHttpResponse(200, body)

fun main() {
    val filesRoot = File("out/files").apply { mkdirs() }
    val store = ImageGenImageStore(File("out/images").apply { mkdirs() })
    val emptyCfg = MapImageGenConfig(emptyMap())
    val fakeSecrets = FakeSecrets(
        mapOf(
            "openai" to "k-openai", "xai" to "k-xai", "deepinfra" to "k-di",
            "openrouter" to "k-or", "fal" to "k-fal", "krea" to "k-krea",
            "meta-ai" to "k-meta"
        ),
        codex = "tok-codex" to "https://chatgpt.com/backend-api",
        xaiOAuth = "tok-xai-oauth"
    )

    // --- contract helpers ---------------------------------------------------
    val aspectCases: List<Pair<String?, String>> = listOf(
        "landscape" to "aspect:'landscape'", "square" to "aspect:'square'",
        "portrait" to "aspect:'portrait'", "bogus" to "aspect:'bogus'",
        "" to "aspect:''", null to "aspect:None",
        "LANDSCAPE" to "aspect:'LANDSCAPE'", "  square  " to "aspect:'  square  '"
    )
    for ((inp, tag) in aspectCases) {
        emit(tag, obj("in" to inp, "out" to resolveAspectRatio(inp)))
    }
    for (inp in listOf("landscape", "square", "portrait", "bogus", "")) {
        emit("size_for:$inp", obj("in" to inp, "out" to sizeFor(inp)))
    }
    val normCases: List<Pair<Any?, String>> = listOf(
        " a , ,b " to "norm_refs:' a , ,b '",
        listOf("a", " ", "b", "", 3, null) to "norm_refs:['a', ' ', 'b', '', 3, None]",
        "single" to "norm_refs:'single'",
        emptyList<String>() to "norm_refs:[]",
        null to "norm_refs:None",
        42 to "norm_refs:42"
    )
    for ((inp, tag) in normCases) {
        emit(tag, obj("in" to inp, "out" to normalizeReferenceImages(inp)))
    }

    // --- resolve_static_model ----------------------------------------------
    val models = mapOf<String, Map<String, Any?>>(
        "m1" to mapOf("display" to "M1", "quality" to "low"),
        "m2" to mapOf("display" to "M2", "quality" to "high")
    )
    val cfgMap = mapOf<String, Any?>("prov" to mapOf("model" to "m2"), "model" to "m1")
    fun resolveCase(tag: String, explicit: String? = null, env: String? = null, config: Map<String, Any?>? = null, passthrough: Boolean = false) {
        val (id, meta) = resolveStaticModel(
            models, "m1", "X", "prov", explicit = explicit,
            config = config, envOverride = env, passthrough = passthrough
        )
        emit("resolve_static:$tag", obj("id" to id, "meta" to meta))
    }
    resolveCase("explicit", explicit = "m2")
    resolveCase("env", env = "m1", config = cfgMap)
    resolveCase("scoped", config = cfgMap)
    resolveCase("toplevel", config = mapOf("model" to "m2"))
    resolveCase("default", config = emptyMap())
    resolveCase("passthrough", env = null, config = mapOf("prov" to mapOf("model" to "custom-9")), passthrough = true)
    resolveCase("passthrough_env", env = "custom-9", config = emptyMap(), passthrough = true)
    resolveCase("unknown_explicit", explicit = "nope", config = cfgMap)

    // --- collect_source_images / catalog_rows -------------------------------
    emit("collect:basic", obj("out" to collectSourceImages("http://x/y.png", listOf(" a ", "", "b"))))
    emit("collect:limit", obj("out" to collectSourceImages("http://x/y.png", listOf("a", "b", "c"), limit = 2)))
    emit("collect:none", obj("out" to collectSourceImages(null, null)))
    val rowsModels = mapOf<String, Map<String, Any?>>(
        "a" to mapOf("display" to "A", "speed" to "~1s", "strengths" to "fast", "price" to "$1"),
        "b" to mapOf("speed" to "~2s")
    )
    emit("catalog_rows:default", obj("out" to catalogRows(rowsModels)))
    emit("catalog_rows:price", obj("out" to catalogRows(rowsModels, price = "varies")))

    // --- success / error response -------------------------------------------
    val succ = ImageGenResult.Success(
        image = "p.png", model = "m", prompt = "hi", aspectRatio = "square",
        provider = "openai", modality = "text",
        extra = mapOf("size" to "1024x1024", "model" to "ignored")
    )
    emit("success_resp", obj("out" to succ.toJsonObject()))
    val fail = ImageGenResult.Failure(
        error = "boom", errorType = "api_error", provider = "xai", model = "m",
        prompt = "hi", aspectRatio = "portrait"
    )
    emit("error_resp", obj("out" to fail.toJsonObject()))

    // --- OpenAI catalog ------------------------------------------------------
    val openaiModels = openAiImageGenModels()
    emit("openai:catalog_ids", obj("ids" to openaiModels.keys.sorted()))
    emit(
        "openai:tiers",
        obj("tiers" to listOf("gpt-image-2-low", "gpt-image-2-medium", "gpt-image-2-high").associateWith { k ->
            mapOf("api_model" to openaiModels[k]?.get("api_model"), "quality" to openaiModels[k]?.get("quality"))
        })
    )
    emit("openai:flare", obj("entry" to openaiModels["gpt-image-2.5-flare-low"]))
    emit("openai:sunburst_auto", obj("entry" to openaiModels["gpt-image-2.5-sunburst"]))

    // --- Meta-AI catalog -----------------------------------------------------
    emit("meta:models", obj("ids" to META_IMAGE_GEN_MODELS.keys.sorted()))
    emit("meta:default", obj("default" to META_IMAGE_GEN_DEFAULT_MODEL, "base" to META_IMAGE_GEN_DEFAULT_BASE_URL))
    emit("meta:key_envs", obj("envs" to META_IMAGE_GEN_API_KEY_ENVS))

    // --- DeepInfra -----------------------------------------------------------
    val diRowFull = formatDeepInfraCatalogRow(mapOf(
        "id" to "black-forest-labs/FLUX.1-dev",
        "metadata" to mapOf(
            "description" to "d",
            "pricing" to mapOf("per_image_unit" to 0.025),
            "default_width" to 1024, "default_height" to 1024
        )
    ))
    emit("di:row_full", obj("out" to diRowFull))
    emit("di:row_bare", obj("out" to formatDeepInfraCatalogRow(mapOf("id" to "x/y", "metadata" to emptyMap<String, Any?>()))))
    emit("di:row_nometa", obj("out" to formatDeepInfraCatalogRow(mapOf("id" to "x/y"))))
    emit("di:resolve:env", obj("out" to resolveDeepInfraModel(
        listOf(mapOf("id" to "a/b")), mapOf("model" to "c/d"), envOverride = "env-model")))
    emit("di:resolve:cfg", obj("out" to resolveDeepInfraModel(
        listOf(mapOf("id" to "a/b")), mapOf("model" to "c/d"))))
    emit("di:resolve:first", obj("out" to resolveDeepInfraModel(
        listOf(mapOf("id" to "a/b"), mapOf("id" to "e/f")), emptyMap())))
    emit("di:resolve:none", obj("out" to resolveDeepInfraModel(emptyList(), emptyMap())))

    // --- xAI ----------------------------------------------------------------
    emit("xai:aspects", obj("map" to XAI_ASPECT_RATIOS))
    emit("xai:models", obj("ids" to XAI_IMAGE_GEN_MODELS.keys.sorted()))
    val xaiLive: Map<String, Map<String, Any?>> = mapOf(
        "grok-imagine-image" to mapOf("input_modalities" to listOf("text", "image"), "aliases" to emptyList<String>()),
        "grok-imagine-image-9" to mapOf("input_modalities" to listOf("text"), "aliases" to listOf("g9"))
    )
    val xaiMerged = mergeXaiCatalog(xaiLive)
    emit("xai:catalog_merged", obj("out" to xaiMerged.mapValues { (_, v) ->
        mapOf("display" to v["display"], "modalities" to v["input_modalities"])
    }))
    emit("xai:resolution_2k", obj("out" to resolveXaiResolution("2k")))
    emit("xai:resolution_bad", obj("out" to resolveXaiResolution("4k")))

    // --- Codex ---------------------------------------------------------------
    val (codexPathText, codexBodyText) = buildCodexImageRequest(
        prompt = "hi", size = "1024x1024", quality = "medium", inputImages = null
    )
    emit("codex:build_text", obj("path" to codexPathText, "body" to codexBodyText))
    val (codexPathEdit, codexBodyEdit) = buildCodexImageRequest(
        prompt = "hi", size = "1024x1536", quality = "high",
        inputImages = listOf(mapOf("image_url" to "data:image/png;base64,AAA"))
    )
    emit("codex:build_edit", obj("path" to codexPathEdit, "body" to codexBodyEdit))
    emit("codex:err_json", obj("out" to summarizeCodexErrorBody(
        """{"error": {"message": "${"nope ".repeat(200)}"}}""")))
    emit("codex:err_raw", obj("out" to summarizeCodexErrorBody("plain ".repeat(200))))
    emit("codex:err_empty", obj("out" to summarizeCodexErrorBody("")))
    val pngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x03,
        0x08, 0x02, 0x00, 0x00, 0x00
    ) + ByteArray(10)
    emit("codex:png_size", obj("out" to pngPixelSize(pngBytes)))
    emit("codex:png_not", obj("out" to pngPixelSize("not a png at all........".toByteArray())))

    // --- Krea ----------------------------------------------------------------
    val kreaPayloadFull = buildKreaPayload(
        prompt = "a cat", kreaAspect = "16:9", creativity = "medium",
        styleRefs = listOf(mapOf("url" to "http://x/i.png", "strength" to 0.6)),
        kwargs = mapOf(
            "seed" to 7, "intensity" to 50, "complexity" to -101, "movement" to 200,
            "styles" to listOf("s1"), "moodboards" to listOf("m1", "m2")
        )
    )
    emit("krea:payload_full", obj("out" to kreaPayloadFull))
    emit("krea:payload_plain", obj("out" to buildKreaPayload(
        prompt = "hi", kreaAspect = "1:1", creativity = "raw",
        styleRefs = emptyList(), kwargs = emptyMap()
    )))
    emit("krea:creativity:kwarg", obj("out" to resolveKreaCreativity("high", null)))
    emit("krea:creativity:cfg", obj("out" to resolveKreaCreativity(null, "low")))
    emit("krea:creativity:bad", obj("out" to resolveKreaCreativity("wild", null)))
    emit("krea:creativity:none", obj("out" to resolveKreaCreativity(null, null)))
    emit("krea:collect_refs", obj("out" to collectKreaStyleRefs(
        "http://x/a.png", listOf("b", "http://x/a.png", "c"),
        listOf("d", mapOf("url" to "http://x/e.png"))
    )))
    fun kreaJob(json: String): JsonObject? =
        ImageGenJson.parseToJsonElement(json).jsonObject
    emit("krea:extract_url_list", obj("out" to extractKreaResultUrl(kreaJob(
        """{"result": {"urls": ["", "http://x/r.png"], "url": "http://x/fallback.png"}}"""))))
    emit("krea:extract_url_single", obj("out" to extractKreaResultUrl(kreaJob(
        """{"result": {"url": "http://x/only.png"}}"""))))
    emit("krea:extract_url_none", obj("out" to extractKreaResultUrl(kreaJob(
        """{"result": {}}"""))))
    emit("krea:terminal:completed", obj("out" to kreaJobIsTerminal(kreaJob("""{"status": "completed"}"""))))
    emit("krea:terminal:failed", obj("out" to kreaJobIsTerminal(kreaJob("""{"status": "failed"}"""))))
    emit("krea:terminal:pending", obj("out" to kreaJobIsTerminal(kreaJob("""{"status": "processing"}"""))))
    emit("krea:terminal:completed_at", obj("out" to kreaJobIsTerminal(
        kreaJob("""{"status": "weird", "completed_at": "2026-01-01"}"""))))
    emit("krea:terminal:none", obj("out" to kreaJobIsTerminal(null)))
    val pollFailCases = listOf(
        "http" to 500, "timeout" to "x", "invalid_json" to "y", "deadline" to "processing"
    )
    for ((kind, detail) in pollFailCases) {
        val (etype, msg) = kreaPollFailureMessage(kind, "job-1", detail)
        emit("krea:pollfail:$kind", obj("type" to etype, "msg" to msg))
    }

    // --- OpenRouter -----------------------------------------------------------
    emit("or:known_meta", obj("meta" to OPENROUTER_KNOWN_MODEL_META))
    emit("or:image_api_ids", obj("ids" to OPENROUTER_IMAGE_API_MODELS.keys.sorted()))
    emit("or:aspect_prefs", obj("prefs" to OPENROUTER_ASPECT_PREFERENCES))
    val orProvider = buildOpenRouterImageProviders(
        fakeSecrets, emptyCfg, FakeHttp(), store, filesRoot
    ).first()
    fun pickCase(tag: String, model: String, forced: String?) {
        val notes = mutableListOf<String>()
        val meta = OPENROUTER_IMAGE_API_MODELS[model] ?: OPENROUTER_UNKNOWN_IMAGE_API_MODEL
        val out = openRouterPickExactAspectRatio("landscape", meta, forced, notes)
        emit("or:pick_ratio:$tag", obj("out" to out, "notes" to notes))
    }
    pickCase("known", "google/gemini-3.1-flash-image", null)
    pickCase("forced_ok", "openai/gpt-image-2", "4:3")
    pickCase("forced_bad", "openai/gpt-image-2", "9:99")
    pickCase("unknown_model", "someone/unknown-1", null)
    pickCase("unknown_forced_ok", "someone/unknown-1", "16:9")
    runBlocking {
        val (payloadGpt2, notesGpt2) = orProvider.buildImageApiPayload(
            modelId = "openai/gpt-image-2", prompt = "hi", semanticAspect = "landscape",
            references = listOf("http://x/a.png", "http://x/b.png"),
            kwargs = mapOf(
                "quality" to "high", "background" to "transparent", "seed" to 5, "n" to 99,
                "aspect_ratio_exact" to "21:9", "resolution" to "2K"
            )
        )
        emit("or:payload_gpt2", obj("payload" to payloadGpt2, "notes" to notesGpt2))
        val (payloadGemini, notesGemini) = orProvider.buildImageApiPayload(
            modelId = "google/gemini-3.1-flash-image", prompt = "hi", semanticAspect = "portrait",
            references = emptyList(), kwargs = emptyMap()
        )
        emit("or:payload_gemini", obj("payload" to payloadGemini, "notes" to notesGemini))
    }
    emit("or:extract_images", obj("out" to openRouterExtractImages(
        ImageGenJson.parseToJsonElement(
            """{"choices": [{"message": {"images": [{"image_url": {"url": "http://x/1.png"}}, {"image_url": {"url": ""}}, {"image_url": {}}]}}, {"message": {}}]}"""
        ).jsonObject
    )))
    emit("or:access_hint_gated", obj("out" to openRouterAccessErrorHint(
        "OpenRouter", "openai/gpt-5.4-image-2", "OPENROUTER_IMAGE_MODEL", 402, "No endpoints found")))
    emit("or:access_hint_ok", obj("out" to openRouterAccessErrorHint(
        "OpenRouter", "google/gemini-3-pro-image", "OPENROUTER_IMAGE_MODEL", 500, "boom")))
    emit("or:api_err_zod", obj("out" to extractOpenRouterImageApiError(
        """{"error": {"name": "ZodError", "message": "[{\"path\": [\"model\"], \"message\": \"bad\"}]"}}""", "fb")))
    emit("or:api_err_msg", obj("out" to extractOpenRouterImageApiError(
        """{"error": {"message": "auth failed"}}""", "fb")))
    emit("or:slug", obj("out" to openRouterModelSlug("openai/gpt-image-2")))
    val coerceCases: List<Pair<String, Any?>> = listOf(
        "int" to 3, "float" to 2.7, "str" to " 42 ", "bool" to true, "bad" to "x", "none" to null
    )
    for ((tag, v) in coerceCases) {
        emit("or:coerce:$tag", obj("out" to openRouterCoerceInt(v)))
    }
    val orFake = FakeHttp()
    orFake.handlers.add { method, url, _ ->
        if (method == "GET" && url.contains("/images/models")) {
            okJson("""{"data": [{"id": "someone/new-model"}]}""")
        } else null
    }
    val orProvider2 = buildOpenRouterImageProviders(
        fakeSecrets, emptyCfg, orFake, store, filesRoot
    ).first()
    for ((tag, model) in listOf(
        "chat_only" to OPENROUTER_IMAGE_DEFAULT_MODEL,
        "curated" to "openai/gpt-image-2",
        "live" to "someone/new-model",
        "unknown" to "someone/else"
    )) {
        emit("or:surface:$tag", obj("out" to orProvider2.selectSurface(
            model, "https://openrouter.ai/api/v1", "k")))
    }

    // --- FAL ------------------------------------------------------------------
    emit("fal:catalog_count", obj("count" to FAL_MODELS.size, "default" to FAL_DEFAULT_MODEL))
    fun falEntry(e: FalModelEntry): Map<String, Any?> = mapOf(
        "display" to e.display, "speed" to e.speed, "strengths" to e.strengths,
        "price" to e.price, "size_style" to e.sizeStyle, "sizes" to e.sizes,
        "defaults" to e.defaults, "supports" to e.supports.sorted(),
        "edit_endpoint" to e.editEndpoint,
        "edit_supports" to e.editSupports?.sorted(),
        "max_reference_images" to e.maxReferenceImages,
        "edit_image_param" to e.editImageParam
    )
    emit("fal:catalog_all", obj("models" to FAL_MODELS.mapValues { (_, v) -> falEntry(v) }))
    emit("fal:upscaler", obj(
        "model" to FAL_UPSCALER_MODEL, "factor" to FAL_UPSCALER_FACTOR,
        "creativity" to FAL_UPSCALER_CREATIVITY, "resemblance" to FAL_UPSCALER_RESEMBLANCE,
        "guidance" to FAL_UPSCALER_GUIDANCE_SCALE, "steps" to FAL_UPSCALER_NUM_INFERENCE_STEPS
    ))
    val falPayloadCases = listOf(
        Triple("flux_text", "fal-ai/flux-2/klein/9b", null) to
            { buildFalPayload("fal-ai/flux-2/klein/9b", "a cat", "landscape") },
        Triple("flux_seed", "fal-ai/flux-2/klein/9b", null) to
            { buildFalPayload("fal-ai/flux-2/klein/9b", "a cat", "square", seed = 42,
                overrides = mapOf("num_inference_steps" to 8, "bogus" to 1)) },
        Triple("flux_edit", "fal-ai/flux-2/klein/9b", null) to
            { buildFalPayload("fal-ai/flux-2/klein/9b", "edit it", "portrait",
                imageUrls = listOf("http://x/a.png", "http://x/b.png")) },
        Triple("banana_text", "fal-ai/nano-banana-pro", null) to
            { buildFalPayload("fal-ai/nano-banana-pro", "hi", "portrait") },
        Triple("gpt2_text", "fal-ai/gpt-image-2", null) to
            { buildFalPayload("fal-ai/gpt-image-2", "hi", "landscape") },
        Triple("gpt2_edit", "fal-ai/gpt-image-2", null) to
            { buildFalPayload("fal-ai/gpt-image-2", "hi", "landscape",
                imageUrls = listOf("http://x/a.png")) },
        Triple("seedream", "bytedance/seedream/v5/pro/text-to-image", null) to
            { buildFalPayload("bytedance/seedream/v5/pro/text-to-image", "hi", "square") },
        Triple("kling_edit", "fal-ai/kling-image/v3/text-to-image", null) to
            { buildFalPayload("fal-ai/kling-image/v3/text-to-image", "hi", "square",
                imageUrls = listOf("http://x/a.png", "http://x/b.png")) },
        Triple("krea_fal", "fal-ai/krea/v2/medium/text-to-image", null) to
            { buildFalPayload("fal-ai/krea/v2/medium/text-to-image", "hi", "square") }
    )
    for ((tagTriple, fn) in falPayloadCases) {
        emit("fal:payload:${tagTriple.first}", obj("out" to fn()))
    }
    val falPrepareCases = listOf(
        "ok_text" to { prepareFalRequest("fal-ai/flux-2/klein/9b", "hi", "landscape", null, emptyMap(), emptyList(), true) },
        "ok_edit" to { prepareFalRequest("fal-ai/flux-2/klein/9b", "hi", "landscape", null, emptyMap(), List(12) { "http://x/a.png" }, true) },
        "no_edit_model" to { prepareFalRequest("fal-ai/z-image/turbo", "hi", "landscape", null, emptyMap(), listOf("http://x/a.png"), true) },
        "bad_aspect" to { prepareFalRequest("fal-ai/flux-2/klein/9b", "hi", "weird", null, emptyMap(), emptyList(), true) },
        "blank_prompt" to { prepareFalRequest("fal-ai/flux-2/klein/9b", "  ", "landscape", null, emptyMap(), emptyList(), true) }
    )
    for ((tag, fn) in falPrepareCases) {
        try {
            val (endpoint, args) = fn()
            emit("fal:prepare:$tag", obj("endpoint" to endpoint, "args" to args))
        } catch (e: IllegalArgumentException) {
            emit("fal:prepare:$tag", obj("error" to (e.message ?: "")))
        }
    }
    emit("fal:resolve:known", obj("id" to resolveFalModelId("fal-ai/flux-2-pro").first))
    emit("fal:resolve:unknown", obj("id" to resolveFalModelId("nope/model").first))

    // --- sniff ---------------------------------------------------------------
    val pngB = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(20)
    val jpgB = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(20)
    val gifB = "GIF89a".toByteArray() + ByteArray(20)
    val webpB = "RIFF".toByteArray() + ByteArray(4) + "WEBPVP8 ".toByteArray() + ByteArray(10)
    for ((tag, raw) in listOf(
        "png" to pngB, "jpg" to jpgB, "gif" to gifB, "webp" to webpB,
        "junk" to "hello world........".toByteArray()
    )) {
        emit("sniff:$tag", obj("out" to sniffImageMime(raw)))
    }

    // --- Kotlin-only flow checks (fake HTTP + temp dir) -----------------------
    runBlocking {
        val b64 = Base64.getEncoder().encodeToString("fake-png-bytes".toByteArray())
        val fake = FakeHttp()
        fake.handlers.add { method, url, _ ->
            when {
                url.contains("images/generations") -> okJson("""{"data": [{"b64_json": "$b64"}]}""")
                url.contains("images/edits") -> okJson("""{"data": [{"b64_json": "$b64"}]}""")
                url.contains("api.deepinfra.com") && url.contains("/models") ->
                    okJson("""{"data": [{"id": "black-forest-labs/FLUX.1-dev", "metadata": {"description": "d", "pricing": {"per_image_unit": 0.025}, "tags": ["image-gen"]}}]}""")
                url.contains("api.deepinfra.com") -> okJson("""{"data": [{"b64_json": "$b64"}]}""")
                url.contains("api.meta.ai") -> okJson("""{"data": [{"b64_json": "$b64"}]}""")
                url.contains("api.x.ai") && url.contains("/images/generations") -> okJson("""{"data": [{"b64_json": "$b64"}]}""")
                url.contains("api.x.ai") && url.contains("/models") ->
                    okJson("""{"data": [{"id": "grok-imagine-image", "input_modalities": ["text", "image"]}]}""")
                url.contains("chatgpt.com/backend-api/images") -> okJson("""{"data": [{"b64_json": "$b64"}]}""")
                url.contains("api.krea.ai") && url.contains("/generate/image/krea/") ->
                    okJson("""{"job_id": "job-1", "status": "processing"}""")
                url.contains("api.krea.ai") && url.contains("/jobs/job-1") ->
                    okJson("""{"job_id": "job-1", "status": "completed", "result": {"url": "http://x/r.png"}}""")
                method == "POST" && url.contains("queue.fal.run") ->
                    okJson("""{"request_id": "req-1", "status_url": "https://queue.fal.run/fal-ai/flux-2/requests/req-1/status", "response_url": "https://queue.fal.run/fal-ai/flux-2/requests/req-1/response"}""")
                url.contains("/status") ->
                    okJson("""{"status": "COMPLETED", "response_url": "https://queue.fal.run/fal-ai/flux-2/requests/req-1/response"}""")
                url.contains("/response") -> okJson("""{"images": [{"url": "http://x/fal.png"}]}""")
                url.contains("openrouter.ai") && url.contains("/images/generations") ->
                    okJson("""{"data": [{"b64_json": "$b64"}]}""")
                else -> null
            }
        }
        fake.byteHandlers.add { url ->
            if (url == "http://x/r.png" || url == "http://x/fal.png") {
                Triple(200, "img-bytes".toByteArray(), "image/png")
            } else null
        }

        val openai = OpenAiImageGenProvider(fakeSecrets, emptyCfg, fake, store, filesRoot)
        check("openai_available", openai.isAvailable())
        val r1 = openai.generate(ImageGenRequest(prompt = "a cat", aspectRatio = "landscape", model = "gpt-image-2-medium"))
        check("openai_text", r1 is ImageGenResult.Success && File((r1 as ImageGenResult.Success).image).exists())
        val refFile = File(filesRoot, "ref.png").apply { writeBytes("ref".toByteArray()) }
        val r2 = openai.generate(ImageGenRequest(
            prompt = "edit", aspectRatio = "square", model = "gpt-image-2-low",
            imageUrl = refFile.absolutePath
        ))
        check("openai_edit", r2 is ImageGenResult.Success)

        val meta = MetaAiImageGenProvider(fakeSecrets, emptyCfg, fake, store)
        val r3 = meta.generate(ImageGenRequest(prompt = "hi", aspectRatio = "square"))
        check("meta_text", r3 is ImageGenResult.Success)

        val di = DeepInfraImageGenProvider(fakeSecrets, emptyCfg, fake, store)
        val r4 = di.generate(ImageGenRequest(prompt = "hi", aspectRatio = "square"))
        check("di_text", r4 is ImageGenResult.Success)
        val diNoKey = DeepInfraImageGenProvider(FakeSecrets(emptyMap()), emptyCfg, fake, store)
        check("di_no_key", !diNoKey.isAvailable())

        val xai = XaiImageGenProvider(fakeSecrets, emptyCfg, fake, store, filesRoot)
        val r5 = xai.generate(ImageGenRequest(prompt = "hi", aspectRatio = "landscape"))
        check("xai_text", r5 is ImageGenResult.Success)

        val codex = OpenAiCodexImageGenProvider(fakeSecrets, emptyCfg, fake, store, filesRoot)
        check("codex_available", codex.isAvailable())
        val r6 = codex.generate(ImageGenRequest(prompt = "hi", aspectRatio = "square"))
        check("codex_text", r6 is ImageGenResult.Success)

        val krea = KreaImageGenProvider(fakeSecrets, emptyCfg, fake, store, filesRoot, noSleep = true)
        val r7 = krea.generate(ImageGenRequest(prompt = "hi", aspectRatio = "landscape"))
        check("krea_text", r7 is ImageGenResult.Success)

        val fal = FalImageGenProvider(fakeSecrets, emptyCfg, fake, store, noSleep = true)
        val r8 = fal.generate(ImageGenRequest(prompt = "hi", aspectRatio = "landscape"))
        check("fal_text", r8 is ImageGenResult.Success)

        val orP = buildOpenRouterImageProviders(fakeSecrets, emptyCfg, fake, store, filesRoot).first()
        val r9 = orP.generate(ImageGenRequest(prompt = "hi", aspectRatio = "square", model = "openai/gpt-image-2"))
        check("or_image_api", r9 is ImageGenResult.Success)

        val reg = ImageGenRegistry(listOf(openai, meta, di, xai, codex, krea, fal, orP))
        check("registry_find", reg.find("fal")?.providerId == "fal")
        check("registry_all_ids", reg.all().map { it.providerId }.toSet().size == 8)
        check("registry_unknown", reg.find("nope") == null)
    }
    println("KOTLIN DONE")
}
