package com.hermes.agent.tts

/**
 * TTS providers — PARITY_LIST §11 "TTS ke providers".
 *
 * Asal roop: `tools/tts_tool.py` (dispatch table
 * `_BUILTIN_DISPATCH`) + `tools/tts_tool_providers.py`
 * (Edge/ElevenLabs/xAI/MiniMax/Mistral/Gemini generators) +
 * `tools/tts_tool_openai.py` (OpenAI/DeepInfra) +
 * `tools/tts_tool_local.py` (NeuTTS/KittenTTS/Piper) +
 * `tools/tts_command_provider.py` (custom command provider).
 *
 * Providers (asal order):
 * - edge (default, free, no key) — Edge Read Aloud websocket;
 *   Hindi text (Devanagari U+0900–U+097F) ho to hi-IN-SwaraNeural,
 *   warna en-US-JennyNeural. Speed `rate="+N%"` se.
 * - elevenlabs — key `ELEVENLABS_API_KEY`, voice Sarah
 *   (EXAVITQu4vr4xnSDxMaL), model eleven_multilingual_v2,
 *   streaming eleven_flash_v2_5; .ogg ho to opus_48000_64
 *   warna mp3_44100_128.
 * - openai — model gpt-4o-mini-tts, voice alloy,
 *   POST `{base}/audio/speech` (OpenAI-compatible shape).
 * - deepinfra — OpenAI SDK shape, voice "default".
 * - minimax — model speech-02-hd, voice
 *   English_expressive_narrator, `t2a_v2` (hex audio wala JSON)
 *   ya legacy endpoint (raw audio); GroupId query param.
 * - xai — dedicated `/v1/tts` (OpenAI audio shape NAHI);
 *   voice eve, 24kHz, 128kbps, speed 0.7–1.5; OAuth bearer
 *   metered endpoint par 403 deta hai — API key pehle.
 * - mistral — Voxtral `voxtral-mini-tts-2603`, voice Paul
 *   (c69964a6-...); base64 audio, native Opus.
 * - gemini — `gemini-3.1-flash-tts-preview`, voice Kore;
 *   generateContent AUDIO modality, base64 24kHz PCM -> WAV.
 * - neutts / kittentts / piper — local on-device (Python
 *   packages + espeak-ng; NeuTTS ~300MB model, KittenTTS ~25MB).
 * - android — phone ka built-in engine (pehle se
 *   `tools/TextToSpeechTool.kt` me hai; yahan sirf registry).
 * - command — user ka khud ka shell command (template).
 *
 * Android roop — imaandaar seema:
 * - Cloud providers (edge/elevenlabs/openai/deepinfra/minimax/
 *   xai/mistral/gemini) HTTP se chalte hain — request yahan
 *   banti hai, key Keystore/config se aati hai (code me kabhi nahi).
 * - Local providers (neutts/kittentts/piper) phone par NAHI
 *   chalte — Python packages + espeak-ng + bade models chahiye;
 *   yahan sirf unki pehchan + saaf "unavailable" hai.
 * - Command provider phone par NAHI chalta — shell nahi hai;
 *   template rendering (pure logic) port hai, execution nahi.
 * - Edge websocket (edge-tts SDK) phone par seedha nahi — host
 *   OkHttp websocket se `Communicate` protocol chalaye (seam);
 *   yahan voice chunaav + rate niyam hai.
 *
 * Opus: native (openai/elevenlabs/mistral/gemini) seedha .ogg
 * dete hain; baaki (edge/neutts/minimax/xai/kittentts/piper)
 * ko ffmpeg chahiye (phone par nahi — .ogg maango to saaf galti).
 */

/** TTS provider ki pehchan — asal dispatch keys + android. */
enum class TtsProviderId(val id: String) {
    EDGE("edge"),
    ELEVENLABS("elevenlabs"),
    OPENAI("openai"),
    DEEPINFRA("deepinfra"),
    MINIMAX("minimax"),
    XAI("xai"),
    MISTRAL("mistral"),
    GEMINI("gemini"),
    NEUTTS("neutts"),
    KITTENTTS("kittentts"),
    PIPER("piper"),
    ANDROID("android"),
    COMMAND("command");

    companion object {
        fun fromId(id: String?): TtsProviderId? {
            val n = id?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.id == n }
        }
    }
}

/** Provider kis tarah ka hai. */
enum class TtsProviderKind {
    /** HTTP API (key chahiye ho sakti hai). */
    CLOUD,
    /** On-device (Python/model chahiye — phone par nahi). */
    LOCAL,
    /** Phone ka built-in engine. */
    ANDROID_BUILTIN,
    /** User ka shell command (phone par nahi). */
    COMMAND
}

/** Ek provider ki paribhasha — asal dispatch table + defaults. */
data class TtsProviderDef(
    val id: TtsProviderId,
    val label: String,
    val kind: TtsProviderKind,
    /** Key ka env var (null = key nahi chahiye). */
    val keyEnvVar: String?,
    val defaultModel: String,
    val defaultVoice: String,
    val baseUrl: String,
    /** .ogg seedha de sakta hai (asal `_NATIVE_OPUS_PROVIDERS`). */
    val nativeOpus: Boolean,
    /** Ek request me zyada se zyada chars (null = pata nahi). */
    val maxCharsPerRequest: Int? = null
)

/** Poora provider table — asal defaults. */
object TtsProviders {
    /** Default provider — asal `DEFAULT_PROVIDER = "edge"`. */
    const val DEFAULT_PROVIDER_ID: String = "edge"

    /** Edge default voice — asal `DEFAULT_EDGE_VOICE`. */
    const val DEFAULT_EDGE_VOICE: String = "en-US-JennyNeural"
    /** Edge Hindi voice — asal `DEFAULT_EDGE_VOICE_HINDI`. */
    const val DEFAULT_EDGE_VOICE_HINDI: String = "hi-IN-SwaraNeural"
    const val DEFAULT_ELEVENLABS_VOICE_ID: String = "EXAVITQu4vr4xnSDxMaL"
    const val DEFAULT_ELEVENLABS_MODEL_ID: String = "eleven_multilingual_v2"
    const val DEFAULT_ELEVENLABS_STREAMING_MODEL_ID: String = "eleven_flash_v2_5"
    const val DEFAULT_OPENAI_MODEL: String = "gpt-4o-mini-tts"
    const val DEFAULT_OPENAI_VOICE: String = "alloy"
    const val DEFAULT_OPENAI_BASE_URL: String = "https://api.openai.com/v1"
    const val DEFAULT_DEEPINFRA_VOICE: String = "default"
    const val DEFAULT_MINIMAX_MODEL: String = "speech-02-hd"
    const val DEFAULT_MINIMAX_VOICE_ID: String = "English_expressive_narrator"
    const val DEFAULT_MINIMAX_BASE_URL: String = "https://api.minimax.io/v1/t2a_v2"
    const val DEFAULT_MINIMAX_CN_BASE_URL: String = "https://api.minimaxi.com/v1/t2a_v2"
    const val DEFAULT_MISTRAL_MODEL: String = "voxtral-mini-tts-2603"
    const val DEFAULT_MISTRAL_VOICE_ID: String = "c69964a6-ab8b-4f8a-9465-ec0925096ec8"
    const val DEFAULT_XAI_VOICE_ID: String = "eve"
    const val DEFAULT_XAI_LANGUAGE: String = "en"
    const val DEFAULT_XAI_SAMPLE_RATE: Int = 24000
    const val DEFAULT_XAI_BIT_RATE: Int = 128000
    const val DEFAULT_GEMINI_MODEL: String = "gemini-3.1-flash-tts-preview"
    const val DEFAULT_GEMINI_VOICE: String = "Kore"
    const val DEFAULT_GEMINI_BASE_URL: String = "https://generativelanguage.googleapis.com/v1beta"
    const val DEFAULT_KITTENTTS_MODEL: String = "KittenML/kitten-tts-nano-0.8-int8"
    const val DEFAULT_KITTENTTS_VOICE: String = "Jasper"
    const val DEFAULT_PIPER_VOICE: String = "en_US-lessac-medium"
    /** Response body cap — asal `TTS_RESPONSE_BODY_LIMIT_BYTES` (16 MiB). */
    const val RESPONSE_BODY_LIMIT_BYTES: Int = 16 * 1024 * 1024
    /** Command provider default timeout — asal 120s. */
    const val DEFAULT_COMMAND_TIMEOUT_SECONDS: Int = 120
    /** Command provider default max text — asal 5000 chars. */
    const val DEFAULT_COMMAND_MAX_TEXT_LENGTH: Int = 5000

    val DEFS: List<TtsProviderDef> = listOf(
        TtsProviderDef(TtsProviderId.EDGE, "Edge TTS", TtsProviderKind.CLOUD, null,
            "", DEFAULT_EDGE_VOICE, "", nativeOpus = false),
        TtsProviderDef(TtsProviderId.ELEVENLABS, "ElevenLabs", TtsProviderKind.CLOUD, "ELEVENLABS_API_KEY",
            DEFAULT_ELEVENLABS_MODEL_ID, DEFAULT_ELEVENLABS_VOICE_ID, "https://api.elevenlabs.io/v1",
            nativeOpus = true),
        TtsProviderDef(TtsProviderId.OPENAI, "OpenAI TTS", TtsProviderKind.CLOUD, "OPENAI_API_KEY",
            DEFAULT_OPENAI_MODEL, DEFAULT_OPENAI_VOICE, DEFAULT_OPENAI_BASE_URL,
            nativeOpus = true, maxCharsPerRequest = 4096),
        TtsProviderDef(TtsProviderId.DEEPINFRA, "DeepInfra TTS", TtsProviderKind.CLOUD, "DEEPINFRA_API_KEY",
            "", DEFAULT_DEEPINFRA_VOICE, "https://api.deepinfra.com/v1/openai",
            nativeOpus = false),
        TtsProviderDef(TtsProviderId.MINIMAX, "MiniMax TTS", TtsProviderKind.CLOUD, "MINIMAX_API_KEY",
            DEFAULT_MINIMAX_MODEL, DEFAULT_MINIMAX_VOICE_ID, DEFAULT_MINIMAX_BASE_URL,
            nativeOpus = false),
        TtsProviderDef(TtsProviderId.XAI, "xAI TTS", TtsProviderKind.CLOUD, "XAI_API_KEY",
            "", DEFAULT_XAI_VOICE_ID, "https://api.x.ai/v1",
            nativeOpus = false),
        TtsProviderDef(TtsProviderId.MISTRAL, "Mistral Voxtral TTS", TtsProviderKind.CLOUD, "MISTAL_API_KEY",
            DEFAULT_MISTRAL_MODEL, DEFAULT_MISTRAL_VOICE_ID, "https://api.mistral.ai/v1",
            nativeOpus = true),
        TtsProviderDef(TtsProviderId.GEMINI, "Google Gemini TTS", TtsProviderKind.CLOUD, "GEMINI_API_KEY",
            DEFAULT_GEMINI_MODEL, DEFAULT_GEMINI_VOICE, DEFAULT_GEMINI_BASE_URL,
            nativeOpus = true),
        TtsProviderDef(TtsProviderId.NEUTTS, "NeuTTS (local)", TtsProviderKind.LOCAL, null,
            "neuphonic/neutts-air-q4-gguf", "", "", nativeOpus = false),
        TtsProviderDef(TtsProviderId.KITTENTTS, "KittenTTS (local, ~25MB)", TtsProviderKind.LOCAL, null,
            DEFAULT_KITTENTTS_MODEL, DEFAULT_KITTENTTS_VOICE, "", nativeOpus = false),
        TtsProviderDef(TtsProviderId.PIPER, "Piper (local)", TtsProviderKind.LOCAL, null,
            "", DEFAULT_PIPER_VOICE, "", nativeOpus = false),
        TtsProviderDef(TtsProviderId.ANDROID, "Android built-in", TtsProviderKind.ANDROID_BUILTIN, null,
            "", "", "", nativeOpus = false, maxCharsPerRequest = 4000),
        TtsProviderDef(TtsProviderId.COMMAND, "Command TTS", TtsProviderKind.COMMAND, null,
            "", "", "", nativeOpus = false, maxCharsPerRequest = DEFAULT_COMMAND_MAX_TEXT_LENGTH)
    )

    private val byId: Map<String, TtsProviderDef> = DEFS.associateBy { it.id.id }

    fun def(id: TtsProviderId): TtsProviderDef = byId.getValue(id.id)
    fun defOrNull(id: String?): TtsProviderDef? = id?.trim()?.lowercase()?.let { byId[it] }

    /**
     * Config se provider chuno — asal `_get_provider`: `tts.provider`
     * (default "edge"); `nous-managed` ho to "openai" banta hai.
     */
    fun resolveProviderId(ttsConfig: Map<String, Any?>): String {
        val raw = (ttsConfig["provider"] as? String)?.trim()?.lowercase().orEmpty()
        if (raw.isEmpty()) return DEFAULT_PROVIDER_ID
        if (raw == "nous-managed" || raw == "nous_managed") return "openai"
        return if (byId.containsKey(raw)) raw else DEFAULT_PROVIDER_ID
    }

    /**
     * Is provider phone par chal sakta hai? Local + command nahi.
     * Wajah ke saath — host saaf galti dikhaye.
     */
    fun androidAvailability(id: TtsProviderId): Pair<Boolean, String> = when (def(id).kind) {
        TtsProviderKind.CLOUD -> true to ""
        TtsProviderKind.ANDROID_BUILTIN -> true to ""
        TtsProviderKind.LOCAL -> false to
            "Provider '${id.id}' phone par nahi chalta — Python package + bada model chahiye. " +
            "Edge ya OpenAI jaisa cloud provider chuno."
        TtsProviderKind.COMMAND -> false to
            "Command TTS phone par nahi chalta — shell nahi hai. Cloud provider chuno."
    }

    /** Output path se format — asal `_tts_response_format_from_path`. */
    fun responseFormatFromPath(outputPath: String): String {
        val ext = outputPath.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp3" -> "mp3"; "wav" -> "wav"; "ogg", "opus" -> "opus"
            "flac" -> "flac"; "m4a" -> "mp3"; "aac" -> "aac"; "amr" -> "amr"
            else -> "mp3"
        }
    }

    /** Kya is provider ko .ogg ke liye ffmpeg chahiye (asal `_FFMPEG_OPUS_PROVIDERS`)? */
    fun needsFfmpegForOpus(id: TtsProviderId): Boolean = !def(id).nativeOpus
}

/** JSON string escape (chhota helper — payload builders ke liye). */
fun jsonEscape(value: String): String {
    val sb = StringBuilder(value.length + 8)
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '' -> sb.append("\\f")
            else -> {
                if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code))
                else sb.append(ch)
            }
        }
    }
    return sb.toString()
}

/** Edge voice chuno — Devanagari dikhe to Hindi voice (asal `_generate_edge_tts`). */
fun edgeVoiceForText(text: String, configuredVoice: String?): String {
    if (!configuredVoice.isNullOrBlank()) return configuredVoice.trim()
    val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
    return if (hasDevanagari) TtsProviders.DEFAULT_EDGE_VOICE_HINDI else TtsProviders.DEFAULT_EDGE_VOICE
}

/**
 * Edge speed -> rate string — asal: `rate = f"{round((speed - 1.0) * 100):+d}%"`.
 * speed 1.0 ho to null (rate bheja hi nahi jata).
 */
fun edgeRateForSpeed(speed: Double): String? {
    if (speed == 1.0) return null
    val pct = Math.round((speed - 1.0) * 100).toInt()
    return if (pct >= 0) "+$pct%" else "$pct%"
}

/** OpenAI / DeepInfra audio/speech payload — asal `_generate_openai_tts`. */
fun openAiTtsPayload(
    text: String,
    model: String = TtsProviders.DEFAULT_OPENAI_MODEL,
    voice: String = TtsProviders.DEFAULT_OPENAI_VOICE,
    responseFormat: String = "mp3",
    speed: Double = 1.0,
    instructions: String? = null
): String {
    val sb = StringBuilder()
    sb.append("{\"model\":\"").append(jsonEscape(model)).append("\"")
    sb.append(",\"input\":\"").append(jsonEscape(text)).append("\"")
    sb.append(",\"voice\":\"").append(jsonEscape(voice)).append("\"")
    sb.append(",\"response_format\":\"").append(jsonEscape(responseFormat)).append("\"")
    if (speed != 1.0) sb.append(",\"speed\":").append(speed)
    if (!instructions.isNullOrBlank()) sb.append(",\"instructions\":\"").append(jsonEscape(instructions)).append("\"")
    sb.append("}")
    return sb.toString()
}

/** ElevenLabs output format — asal: .ogg ho to opus_48000_64 warna mp3_44100_128. */
fun elevenLabsOutputFormat(outputPath: String): String =
    if (outputPath.lowercase().endsWith(".ogg")) "opus_48000_64" else "mp3_44100_128"

/** ElevenLabs text-to-speech URL — asal SDK `convert(voice_id=...)`. */
fun elevenLabsUrl(voiceId: String, baseUrl: String = "https://api.elevenlabs.io/v1"): String =
    "${baseUrl.trimEnd('/')}/text-to-speech/${voiceId.trim()}"

/** ElevenLabs convert payload. */
fun elevenLabsPayload(
    text: String,
    modelId: String = TtsProviders.DEFAULT_ELEVENLABS_MODEL_ID,
    outputFormat: String = "mp3_44100_128"
): String =
    "{\"text\":\"${jsonEscape(text)}\",\"model_id\":\"${jsonEscape(modelId)}\"," +
        "\"output_format\":\"${jsonEscape(outputFormat)}\"}"

/** MiniMax t2a_v2 payload — asal `_generate_minimax_tts`. */
fun miniMaxPayload(
    text: String,
    model: String = TtsProviders.DEFAULT_MINIMAX_MODEL,
    voiceId: String = TtsProviders.DEFAULT_MINIMAX_VOICE_ID,
    speed: Double = 1.0,
    vol: Double = 1.0,
    pitch: Int = 0,
    emotion: String = "neutral",
    sampleRate: Int = 32000,
    bitrate: Int = 128000
): String =
    "{\"model\":\"${jsonEscape(model)}\",\"text\":\"${jsonEscape(text)}\"," +
        "\"voice_setting\":{\"voice_id\":\"${jsonEscape(voiceId)}\",\"speed\":$speed," +
        "\"vol\":$vol,\"pitch\":$pitch,\"emotion\":\"${jsonEscape(emotion)}\"}," +
        "\"audio_setting\":{\"sample_rate\":$sampleRate,\"bitrate\":$bitrate," +
        "\"format\":\"mp3\",\"channel\":1}}"

/** MiniMax GroupId — asal: `?GroupId=<id>` (sirf jab URL me na ho). */
fun miniMaxUrlWithGroupId(baseUrl: String, groupId: String?): String {
    val group = groupId?.trim().orEmpty()
    if (group.isEmpty() || "GroupId=" in baseUrl) return baseUrl
    return "$baseUrl${if ('?' in baseUrl) "&" else "?"}GroupId=$group"
}

/** xAI /v1/tts payload — asal `_generate_xai_tts` (dedicated endpoint). */
fun xAiTtsPayload(
    text: String,
    voiceId: String = TtsProviders.DEFAULT_XAI_VOICE_ID,
    language: String = TtsProviders.DEFAULT_XAI_LANGUAGE,
    speed: Double = 1.0,
    sampleRate: Int = TtsProviders.DEFAULT_XAI_SAMPLE_RATE,
    bitRate: Int = TtsProviders.DEFAULT_XAI_BIT_RATE,
    autoSpeechTags: Boolean = false,
    optimizeStreamingLatency: Int = 0
): String {
    val finalText = if (autoSpeechTags) applyXaiAutoSpeechTagsLocal(text) else text
    return "{\"model\":\"grok-tts\",\"input\":\"${jsonEscape(finalText)}\"," +
        "\"voice\":\"${jsonEscape(voiceId)}\",\"language\":\"${jsonEscape(language)}\"," +
        "\"speed\":$speed,\"sample_rate\":$sampleRate,\"bit_rate\":$bitRate," +
        "\"optimize_streaming_latency\":$optimizeStreamingLatency}"
}

/** xAI inline/wrapping speech tags — asal `_XAI_INLINE_SPEECH_TAGS` / `_XAI_WRAPPING_SPEECH_TAGS`. */
val XAI_INLINE_SPEECH_TAGS: List<String> = listOf(
    "pause", "long-pause", "hum-tune", "laugh", "chuckle", "giggle", "cry", "tsk",
    "tongue-click", "lip-smack", "breath", "inhale", "exhale", "sigh"
)
val XAI_WRAPPING_SPEECH_TAGS: List<String> = listOf(
    "soft", "whisper", "loud", "build-intensity", "decrease-intensity", "higher-pitch",
    "lower-pitch", "slow", "fast", "sing-song", "singing", "laugh-speak", "emphasis"
)

/**
 * xAI auto speech tags — sirf LOCAL pass (asal `_apply_xai_auto_speech_tags`
 * ka pehla hissa): paragraph ke beech `[pause]`, pehle jumle ke baad
 * `[pause]`. Auxiliary-model rewrite phone par nahi hota — agent
 * chahe to alag se rewrite karke bheje.
 */
fun applyXaiAutoSpeechTagsLocal(text: String): String {
    val clean = text.trim()
    if (clean.isEmpty()) return text
    var local = Regex("\\n\\s*\\n+").replace(clean, " [pause] ")
    local = Regex("\\s*\\n\\s*").replace(local, " ")
    val tagRe = Regex(
        "(\\[(?:${XAI_INLINE_SPEECH_TAGS.joinToString("|")})\\]|</?(?:${XAI_WRAPPING_SPEECH_TAGS.joinToString("|")})>)",
        RegexOption.IGNORE_CASE
    )
    if (!tagRe.containsMatchIn(local)) {
        local = Regex("^(.{12,120}?[.!?…])\\s+(?=\\S)", RegexOption.DOT_MATCHES_ALL)
            .replace(local, "$1 [pause] ")
    }
    local = Regex("\\s{2,}").replace(local, " ").trim()
    return local
}

/** Mistral Voxtral payload — asal `_generate_mistral_tts`. */
fun mistralTtsPayload(
    text: String,
    model: String = TtsProviders.DEFAULT_MISTRAL_MODEL,
    voiceId: String = TtsProviders.DEFAULT_MISTRAL_VOICE_ID,
    responseFormat: String = "mp3"
): String =
    "{\"model\":\"${jsonEscape(model)}\",\"input\":\"${jsonEscape(text)}\"," +
        "\"voice_id\":\"${jsonEscape(voiceId)}\",\"response_format\":\"${jsonEscape(responseFormat)}\"}"

/** Gemini generateContent (AUDIO) payload — asal `_generate_gemini_tts`. */
fun geminiTtsPayload(
    text: String,
    model: String = TtsProviders.DEFAULT_GEMINI_MODEL,
    voice: String = TtsProviders.DEFAULT_GEMINI_VOICE
): String =
    "{\"contents\":[{\"parts\":[{\"text\":\"${jsonEscape(text)}\"}]}]," +
        "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"]," +
        "\"speechConfig\":{\"voiceConfig\":{\"prebuiltVoiceConfig\":{\"voiceName\":\"${jsonEscape(voice)}\"}}}}}"

/** Gemini URL — asal: `{base}/models/{model}:generateContent`. */
fun geminiTtsUrl(model: String, baseUrl: String = TtsProviders.DEFAULT_GEMINI_BASE_URL): String =
    "${baseUrl.trimEnd('/')}/models/${model.trim()}:generateContent"

/** PCM bytes ko WAV me lapeto (asal `_wrap_pcm_as_wav`, 24kHz mono 16-bit). */
fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int = 24000): ByteArray {
    val out = ByteArray(44 + pcm.size)
    fun putStr(offset: Int, s: String) {
        for (i in s.indices) out[offset + i] = s[i].code.toByte()
    }
    fun putInt(offset: Int, v: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v shr 8) and 0xFF).toByte()
        out[offset + 2] = ((v shr 16) and 0xFF).toByte()
        out[offset + 3] = ((v shr 24) and 0xFF).toByte()
    }
    fun putShort(offset: Int, v: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }
    putStr(0, "RIFF"); putInt(4, 36 + pcm.size); putStr(8, "WAVE")
    putStr(12, "fmt "); putInt(16, 16); putShort(20, 1); putShort(22, 1)
    putInt(24, sampleRate); putInt(28, sampleRate * 2); putShort(32, 2); putShort(34, 16)
    putStr(36, "data"); putInt(40, pcm.size)
    pcm.copyInto(out, 44)
    return out
}

/**
 * Text ko provider-safe chunks me baanto — asal `text_to_speech_tool`
 * ka niyam (aur `tools/TextToSpeechTool.kt` jaisa): jumlo ki seema
 * par, 4000 chars cap, kabhi chupchaap kata nahi.
 */
fun splitTtsChunks(text: String, maxChars: Int = 4000): List<String> {
    val sentences = text.split(Regex("(?<=[.!?।\\n])\\s+"))
        .map { it.trim() }.filter { it.isNotEmpty() }
    val chunks = mutableListOf<String>()
    val current = StringBuilder()
    fun flush() {
        if (current.isNotBlank()) {
            chunks.add(current.toString().trim())
            current.clear()
        }
    }
    for (sentence in sentences) {
        if (sentence.length > maxChars) {
            flush()
            var start = 0
            while (start < sentence.length) {
                val end = minOf(start + maxChars, sentence.length)
                chunks.add(sentence.substring(start, end))
                start = end
            }
            continue
        }
        if (current.isNotEmpty() && current.length + 1 + sentence.length > maxChars) flush()
        if (current.isNotEmpty()) current.append(' ')
        current.append(sentence)
    }
    flush()
    return chunks.ifEmpty { listOf(text.take(maxChars)) }
}

/**
 * Command TTS template render — asal `render_command_template`
 * (`tools/tts_command_provider.py`): `{text}`, `{output}`, `{voice}`
 * jaise placeholders bharo. Sirf rendering hai — execution phone
 * par nahi hota (shell nahi hai).
 */
fun renderCommandTemplate(template: String, placeholders: Map<String, String>): String {
    var out = template
    for ((key, value) in placeholders) {
        out = out.replace("{$key}", value)
    }
    return out
}
