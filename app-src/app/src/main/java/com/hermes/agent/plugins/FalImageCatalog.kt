package com.hermes.agent.plugins

/**
 * FAL image model catalog — PARITY_LIST §12 (`tools/image_generation_catalog.py`).
 *
 * Har entry unified inputs (prompt + aspect_ratio) ko model ke native
 * payload me badalti hai. `size_style`: `image_size_preset` (FAL preset
 * enum), `aspect_ratio` (ratio enum), `gpt_literal` (literal "WxH").
 * `supports` / `edit_supports` whitelists hain — baaki keys strip ho
 * jati hain. `upscale` har jagah False hai: Clarity redraw karta hai,
 * isliye upscale sirf per-call opt-in hai. Pricing strings drift kar
 * sakti hain.
 */

/** Ek FAL catalog entry — asal `_model(...)` ka Kotlin roop. */
data class FalModelEntry(
    val display: String,
    val speed: String,
    val strengths: String,
    val price: String,
    val sizeStyle: String = "image_size_preset",
    /** aspect → size spec (String preset/ratio ya ImageSize dict). */
    val sizes: Map<String, Any?>,
    val defaults: Map<String, Any?>,
    val supports: Set<String>,
    val editEndpoint: String? = null,
    val editSupports: Set<String>? = null,
    val maxReferenceImages: Int? = null,
    /** Edit endpoint singular `image_url` leta ho toh iska naam (Kling). */
    val editImageParam: String? = null,
    val upscale: Boolean = false
)

private val PRESET_SIZES: Map<String, String> = mapOf(
    "landscape" to "landscape_16_9", "square" to "square_hd", "portrait" to "portrait_16_9"
)
private val ASPECT_SIZES: Map<String, String> = mapOf(
    "landscape" to "16:9", "square" to "1:1", "portrait" to "9:16"
)
private val GPT_LITERAL_SIZES: Map<String, String> = mapOf(
    "landscape" to "1536x1024", "square" to "1024x1024", "portrait" to "1024x1536"
)
private val GPT2_PRESET_SIZES: Map<String, String> = mapOf(
    "landscape" to "landscape_4_3", "square" to "square_hd", "portrait" to "portrait_4_3"
)

/** Asal `FAL_MODELS` — 25 entries. */
val FAL_MODELS: Map<String, FalModelEntry> = mapOf(
    "fal-ai/flux-2/klein/9b" to FalModelEntry(
        display = "FLUX 2 Klein 9B", speed = "<1s", strengths = "Fast, crisp text", price = "\$0.006/MP",
        sizes = PRESET_SIZES,
        defaults = mapOf("num_inference_steps" to 4, "output_format" to "png", "enable_safety_checker" to false),
        supports = setOf("prompt", "image_size", "num_inference_steps", "seed", "output_format", "enable_safety_checker"),
        editEndpoint = "fal-ai/flux-2/klein/9b/edit",
        editSupports = setOf("prompt", "image_urls", "num_inference_steps", "seed", "output_format", "enable_safety_checker"),
        maxReferenceImages = 9
    ),
    "fal-ai/flux-2-pro" to FalModelEntry(
        display = "FLUX 2 Pro", speed = "~6s", strengths = "Studio photorealism", price = "\$0.03/MP",
        sizes = PRESET_SIZES,
        defaults = mapOf(
            "num_inference_steps" to 50, "guidance_scale" to 4.5, "num_images" to 1,
            "output_format" to "png", "enable_safety_checker" to false, "safety_tolerance" to "5",
            "sync_mode" to true
        ),
        supports = setOf(
            "prompt", "image_size", "num_inference_steps", "guidance_scale", "num_images", "output_format",
            "enable_safety_checker", "safety_tolerance", "sync_mode", "seed"
        ),
        editEndpoint = "fal-ai/flux-2-pro/edit",
        editSupports = setOf(
            "prompt", "image_urls", "num_inference_steps", "guidance_scale", "num_images", "output_format",
            "enable_safety_checker", "safety_tolerance", "sync_mode", "seed"
        ),
        maxReferenceImages = 9
    ),
    "fal-ai/z-image/turbo" to FalModelEntry(
        display = "Z-Image Turbo", speed = "~2s", strengths = "Bilingual EN/CN, 6B", price = "\$0.005/MP",
        sizes = PRESET_SIZES,
        defaults = mapOf(
            "num_inference_steps" to 8, "num_images" to 1, "output_format" to "png",
            "enable_safety_checker" to false, "enable_prompt_expansion" to false
        ),
        supports = setOf(
            "prompt", "image_size", "num_inference_steps", "num_images", "seed", "output_format",
            "enable_safety_checker", "enable_prompt_expansion"
        )
    ),
    "fal-ai/nano-banana-pro" to FalModelEntry(
        display = "Nano Banana Pro (Gemini 3 Pro Image)", speed = "~8s",
        strengths = "Gemini 3 Pro, reasoning depth, text rendering", price = "\$0.15/image (1K)",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf(
            "num_images" to 1, "output_format" to "png", "safety_tolerance" to "5",
            "resolution" to "1K"
        ),
        supports = setOf(
            "prompt", "aspect_ratio", "num_images", "output_format", "safety_tolerance", "seed", "sync_mode",
            "resolution", "enable_web_search", "limit_generations"
        ),
        editEndpoint = "fal-ai/nano-banana-pro/edit",
        editSupports = setOf(
            "prompt", "image_urls", "aspect_ratio", "num_images", "output_format", "safety_tolerance", "seed",
            "sync_mode", "resolution", "enable_web_search", "limit_generations"
        ),
        maxReferenceImages = 2
    ),
    "fal-ai/nano-banana-2" to FalModelEntry(
        display = "Nano Banana 2 (Gemini 3.1 Flash Image)", speed = "~3s",
        strengths = "Fast reasoning, multilingual text, infographics", price = "Lower-cost Flash tier",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf(
            "num_images" to 1, "output_format" to "png", "safety_tolerance" to "4",
            "resolution" to "1K", "limit_generations" to true
        ),
        supports = setOf(
            "prompt", "aspect_ratio", "num_images", "output_format", "safety_tolerance", "seed", "sync_mode",
            "system_prompt", "resolution", "enable_web_search", "limit_generations", "thinking_level"
        ),
        editEndpoint = "fal-ai/nano-banana-2/edit",
        editSupports = setOf(
            "prompt", "image_urls", "aspect_ratio", "num_images", "output_format", "safety_tolerance", "seed",
            "sync_mode", "system_prompt", "resolution", "enable_web_search", "limit_generations",
            "thinking_level"
        ),
        maxReferenceImages = 14
    ),
    "fal-ai/gpt-image-1.5" to FalModelEntry(
        display = "GPT Image 1.5", speed = "~15s", strengths = "Prompt adherence", price = "\$0.034/image",
        sizeStyle = "gpt_literal", sizes = GPT_LITERAL_SIZES,
        defaults = mapOf("quality" to "medium", "num_images" to 1, "output_format" to "png"),
        supports = setOf(
            "prompt", "image_size", "quality", "num_images", "output_format", "background", "sync_mode"
        ),
        editEndpoint = "fal-ai/gpt-image-1.5/edit",
        editSupports = setOf(
            "prompt", "image_urls", "image_size", "quality", "num_images", "output_format", "sync_mode"
        ),
        maxReferenceImages = 16
    ),
    "fal-ai/gpt-image-2" to FalModelEntry(
        display = "GPT Image 2", speed = "~20s",
        strengths = "SOTA text rendering + CJK, world-aware photorealism", price = "\$0.04–0.06/image",
        sizeStyle = "image_size_preset", sizes = GPT2_PRESET_SIZES,
        defaults = mapOf("quality" to "medium", "num_images" to 1, "output_format" to "png"),
        supports = setOf(
            "prompt", "image_size", "quality", "num_images", "output_format", "sync_mode"
        ),
        editEndpoint = "openai/gpt-image-2/edit",
        editSupports = setOf(
            "prompt", "image_urls", "quality", "num_images", "output_format", "sync_mode", "mask_image_url"
        ),
        maxReferenceImages = 16
    ),
    "openai/gpt-image-2.5/flare/text-to-image" to FalModelEntry(
        display = "GPT Image 2.5 Flare", speed = "Fast",
        strengths = "Everyday creation, natural lighting and textures", price = "Token-based pricing",
        sizeStyle = "image_size_preset", sizes = GPT2_PRESET_SIZES,
        defaults = mapOf("quality" to "medium", "num_images" to 1, "output_format" to "png"),
        supports = setOf(
            "prompt", "image_size", "quality", "num_images", "output_format", "background",
            "output_compression", "sync_mode"
        ),
        editEndpoint = "openai/gpt-image-2.5/flare/edit",
        editSupports = setOf(
            "prompt", "image_urls", "image_size", "quality", "num_images", "output_format",
            "background", "output_compression", "sync_mode", "mask_url", "input_fidelity"
        ),
        maxReferenceImages = 16
    ),
    "openai/gpt-image-2.5/sunburst/text-to-image" to FalModelEntry(
        display = "GPT Image 2.5 Sunburst", speed = "Slower",
        strengths = "Precision editing, subject and composition consistency", price = "Token-based pricing",
        sizeStyle = "image_size_preset", sizes = GPT2_PRESET_SIZES,
        defaults = mapOf("quality" to "medium", "num_images" to 1, "output_format" to "png"),
        supports = setOf(
            "prompt", "image_size", "quality", "num_images", "output_format", "background",
            "output_compression", "sync_mode"
        ),
        editEndpoint = "openai/gpt-image-2.5/sunburst/edit",
        editSupports = setOf(
            "prompt", "image_urls", "image_size", "quality", "num_images", "output_format",
            "background", "output_compression", "sync_mode", "mask_url", "input_fidelity"
        ),
        maxReferenceImages = 16
    ),
    "fal-ai/ideogram/v3" to FalModelEntry(
        display = "Ideogram V3", speed = "~5s", strengths = "Best typography", price = "\$0.03-0.09/image",
        sizes = PRESET_SIZES,
        defaults = mapOf("rendering_speed" to "BALANCED", "expand_prompt" to true, "style" to "AUTO"),
        supports = setOf(
            "prompt", "image_size", "rendering_speed", "expand_prompt", "style", "seed"
        ),
        editEndpoint = "fal-ai/ideogram/v3/edit",
        editSupports = setOf(
            "prompt", "image_urls", "rendering_speed", "expand_prompt", "style", "seed"
        ),
        maxReferenceImages = 1
    ),
    "fal-ai/recraft/v4/pro/text-to-image" to FalModelEntry(
        display = "Recraft V4 Pro", speed = "~8s",
        strengths = "Design, brand systems, production-ready", price = "\$0.25/image",
        sizes = PRESET_SIZES,
        defaults = mapOf("enable_safety_checker" to false),
        supports = setOf(
            "prompt", "image_size", "enable_safety_checker", "colors", "background_color"
        )
    ),
    "fal-ai/qwen-image" to FalModelEntry(
        display = "Qwen Image", speed = "~12s", strengths = "LLM-based, complex text", price = "\$0.02/MP",
        sizes = PRESET_SIZES,
        defaults = mapOf(
            "num_inference_steps" to 30, "guidance_scale" to 2.5, "num_images" to 1,
            "output_format" to "png", "acceleration" to "regular"
        ),
        supports = setOf(
            "prompt", "image_size", "num_inference_steps", "guidance_scale", "num_images", "output_format",
            "acceleration", "seed", "sync_mode"
        ),
        editEndpoint = "fal-ai/qwen-image-2/pro/edit",
        editSupports = setOf(
            "prompt", "image_urls", "num_inference_steps", "guidance_scale", "num_images", "output_format",
            "acceleration", "seed", "sync_mode"
        ),
        maxReferenceImages = 3
    ),
    "fal-ai/krea/v2/medium/text-to-image" to FalModelEntry(
        display = "Krea 2 Medium", speed = "~15-25s",
        strengths = "Illustration, anime, painting, expressive/artistic styles",
        price = "\$0.030 (text) / \$0.035 (style refs)",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf("creativity" to "medium"),
        supports = setOf(
            "prompt", "aspect_ratio", "creativity", "seed", "image_style_references"
        )
    ),
    "fal-ai/krea/v2/large/text-to-image" to FalModelEntry(
        display = "Krea 2 Large", speed = "~25-60s",
        strengths = "Photorealism, raw textured looks (motion blur, grain, film)",
        price = "\$0.060 (text) / \$0.065 (style refs)",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf("creativity" to "medium"),
        supports = setOf(
            "prompt", "aspect_ratio", "creativity", "seed", "image_style_references"
        )
    ),
    "bytedance/seedream/v5/pro/text-to-image" to FalModelEntry(
        display = "Seedream 5.0 Pro", speed = "~10s",
        strengths = "ByteDance flagship, dense layouts, native text in 14 languages",
        price = "\$0.0675/image (≤1536²)",
        sizeStyle = "image_size_preset",
        sizes = mapOf(
            "landscape" to mapOf("width" to 2048, "height" to 1152),
            "square" to mapOf("width" to 1536, "height" to 1536),
            "portrait" to mapOf("width" to 1152, "height" to 2048)
        ),
        defaults = mapOf(
            "num_images" to 1, "output_format" to "png", "enable_safety_checker" to false
        ),
        supports = setOf(
            "prompt", "image_size", "num_images", "output_format", "sync_mode", "enable_safety_checker"
        ),
        editEndpoint = "bytedance/seedream/v5/pro/edit",
        editSupports = setOf(
            "prompt", "image_urls", "image_size", "num_images", "output_format", "sync_mode",
            "enable_safety_checker"
        ),
        maxReferenceImages = 10
    ),
    "bytedance/seedream/v5/lite/text-to-image" to FalModelEntry(
        display = "Seedream 5.0 Lite", speed = "~5s",
        strengths = "Fast/cheap Seedream tier, high-res output", price = "\$0.035/image",
        sizeStyle = "image_size_preset", sizes = PRESET_SIZES,
        defaults = mapOf("num_images" to 1, "enable_safety_checker" to false),
        supports = setOf(
            "prompt", "image_size", "num_images", "max_images", "sync_mode", "enable_safety_checker"
        )
    ),
    "ideogram/v4/instant" to FalModelEntry(
        display = "Ideogram V4 (Instant)", speed = "<1s",
        strengths = "Latest Ideogram typography, posters/logos, instant", price = "\$0.0075/MP",
        sizeStyle = "image_size_preset", sizes = PRESET_SIZES,
        defaults = mapOf(
            "expansion_model" to "Medium", "output_format" to "png",
            "enable_safety_checker" to false
        ),
        supports = setOf(
            "prompt", "image_size", "expansion_model", "num_images", "seed", "sync_mode",
            "enable_safety_checker", "output_format"
        )
    ),
    "ideogram/v4/fast" to FalModelEntry(
        display = "Ideogram V4 (Fast)", speed = "~1s",
        strengths = "Ideogram V4 quality tiers via rendering_speed", price = "\$0.005-0.018/MP",
        sizeStyle = "image_size_preset", sizes = PRESET_SIZES,
        defaults = mapOf("expansion_model" to "Medium", "rendering_speed" to "BALANCED"),
        supports = setOf(
            "prompt", "image_size", "expansion_model", "rendering_speed", "num_images", "seed", "sync_mode"
        )
    ),
    "alibaba/qwen-image-3/text-to-image" to FalModelEntry(
        display = "Qwen Image 3", speed = "~8s",
        strengths = "Complex CN/EN text rendering, prompt-guided resolution",
        price = "\$0.04 (1K) / \$0.075 (2K) per image",
        sizeStyle = "image_size_preset", sizes = PRESET_SIZES,
        defaults = mapOf(
            "num_images" to 1, "output_format" to "png", "enable_prompt_expansion" to false,
            "enable_safety_checker" to false
        ),
        supports = setOf(
            "prompt", "negative_prompt", "image_size", "num_images", "seed", "sync_mode", "output_format",
            "enable_prompt_expansion", "enable_safety_checker"
        ),
        editEndpoint = "alibaba/qwen-image-3/edit",
        editSupports = setOf(
            "prompt", "image_urls", "negative_prompt", "num_images", "seed", "sync_mode", "output_format",
            "enable_prompt_expansion", "enable_safety_checker"
        ),
        maxReferenceImages = 3
    ),
    "microsoft/mai-image-2.5-pro" to FalModelEntry(
        display = "MAI Image 2.5 Pro", speed = "~10s",
        strengths = "Microsoft flagship, hero imagery, precise typography", price = "~\$0.17/image",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf("num_images" to 1, "output_format" to "png"),
        supports = setOf("prompt", "aspect_ratio", "num_images", "output_format", "sync_mode")
    ),
    "google/nano-banana-2-lite" to FalModelEntry(
        display = "Nano Banana 2 Lite", speed = "<2s",
        strengths = "Gemini image family, sub-2s, 14 aspect ratios incl. extreme",
        price = "~\$0.04/image (1K fixed)",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf("num_images" to 1, "output_format" to "png", "safety_tolerance" to "5"),
        supports = setOf(
            "prompt", "aspect_ratio", "num_images", "seed", "output_format", "safety_tolerance", "sync_mode",
            "system_prompt", "limit_generations", "thinking_level"
        ),
        editEndpoint = "google/nano-banana-2-lite/edit",
        editSupports = setOf(
            "prompt", "image_urls", "aspect_ratio", "num_images", "seed", "output_format", "safety_tolerance",
            "sync_mode", "system_prompt"
        ),
        maxReferenceImages = 4
    ),
    "fal-ai/recraft/v4.1/text-to-image" to FalModelEntry(
        display = "Recraft V4.1", speed = "~8s",
        strengths = "Design-first raster, brand systems, editorial", price = "\$0.035/image",
        sizeStyle = "image_size_preset", sizes = PRESET_SIZES,
        defaults = mapOf("enable_safety_checker" to false),
        supports = setOf(
            "prompt", "image_size", "enable_safety_checker", "colors", "background_color"
        )
    ),
    "xai/grok-imagine-image/v2.0/text-to-image" to FalModelEntry(
        display = "Grok Imagine Image 2.0", speed = "~5s",
        strengths = "xAI. Design-grade typography/layout, instruction following",
        price = "\$0.06/image (1K medium)",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf(
            "num_images" to 1, "output_format" to "png", "resolution" to "1k", "quality" to "medium"
        ),
        supports = setOf(
            "prompt", "aspect_ratio", "num_images", "output_format", "resolution", "quality", "sync_mode"
        ),
        editEndpoint = "xai/grok-imagine-image/v2.0/edit",
        editSupports = setOf(
            "prompt", "image_urls", "num_images", "output_format", "resolution", "quality", "sync_mode"
        ),
        maxReferenceImages = 3
    ),
    "fal-ai/kling-image/v3/text-to-image" to FalModelEntry(
        display = "Kling Image v3", speed = "~10s",
        strengths = "Kuaishou. Realistic detail, cheap native 2K, wide AR set", price = "\$0.028/image",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf("num_images" to 1, "output_format" to "png", "resolution" to "2K"),
        supports = setOf(
            "prompt", "aspect_ratio", "num_images", "output_format", "resolution", "negative_prompt", "sync_mode"
        ),
        editEndpoint = "fal-ai/kling-image/v3/image-to-image",
        editSupports = setOf(
            "prompt", "image_url", "aspect_ratio", "num_images", "output_format", "resolution", "sync_mode"
        ),
        maxReferenceImages = 1, editImageParam = "image_url"
    ),
    "meta/muse-image/text-to-image" to FalModelEntry(
        display = "Meta Muse Image", speed = "~5s",
        strengths = "Meta. Realism + typography at commodity price", price = "\$0.01/image",
        sizeStyle = "aspect_ratio", sizes = ASPECT_SIZES,
        defaults = mapOf("num_images" to 1, "output_format" to "png"),
        supports = setOf("prompt", "aspect_ratio", "num_images", "output_format", "sync_mode"),
        editEndpoint = "meta/muse-image/edit",
        editSupports = setOf("prompt", "image_urls", "num_images", "output_format", "sync_mode"),
        maxReferenceImages = 10
    )
)

/** Asal `DEFAULT_MODEL` — fastest reasonable option. */
const val FAL_DEFAULT_MODEL: String = "fal-ai/flux-2/klein/9b"

/** Clarity Upscaler settings — asal constants. */
const val FAL_UPSCALER_MODEL: String = "fal-ai/clarity-upscaler"
const val FAL_UPSCALER_FACTOR: Int = 2
const val FAL_UPSCALER_SAFETY_CHECKER: Boolean = false
const val FAL_UPSCALER_DEFAULT_PROMPT: String = "masterpiece, best quality, highres"
const val FAL_UPSCALER_NEGATIVE_PROMPT: String = "(worst quality, low quality, normal quality:2)"
const val FAL_UPSCALER_CREATIVITY: Double = 0.35
const val FAL_UPSCALER_RESEMBLANCE: Double = 0.6
const val FAL_UPSCALER_GUIDANCE_SCALE: Int = 4
const val FAL_UPSCALER_NUM_INFERENCE_STEPS: Int = 18
