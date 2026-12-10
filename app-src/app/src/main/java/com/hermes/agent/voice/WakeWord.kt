package com.hermes.agent.voice

/**
 * Wake word ("Hey Hermes" sunkar jagna) — PARITY_LIST §11 "Wake word".
 *
 * Asal roop: `tools/wake_word.py` (937 lines) + `tools/
 * wake_word_engines.py` (281 lines).
 *
 * Asal ke pakke tathya:
 * - Sample rate 16000 Hz mono int16 — Whisper-native; har engine
 *   yahi chahta hai.
 * - Provider preference: openwakeword > sherpa > porcupine
 *   (`_PROVIDER_PREFERENCE`); "auto" pehla available chunta hai.
 * - Bundled model "hey_hermes" (`tools/wakewords/hey_hermes.tflite`)
 *   — pyopen-wakeword TFLite hi chalata hai; alias "" / "hey_hermes"
 *   / "hey hermes" / "hermes" isi ko kehte hain.
 * - Fire cooldown 2.0s — ek "hey hermes" kai frames me dobara
 *   fire na kare.
 * - Confirmation frames default 3 — lagatar 3 over-threshold
 *   frames chahiye (ek stray phoneme spike se fire nahi hota).
 * - Sensitivity default 0.6 (0.0..1.0, clamp).
 * - Dead-mic detection: peak <= 10 int16, lagatar 10s -> silent alert.
 * - Capture modes: "local" (device mic), "client" (frames bhar se
 *   aate hain — desktop/TUI `wake.feed`), "auto" (device ho to local,
 *   warna client).
 * - Surface: "auto" / "cli" / "tui" / "gui" — sirf ek claimant
 *   listener le sakta hai (lock — `WakeWordInUse`).
 * - `start_new_session` default true — wake par naya session.
 * - Porcupine keyword default "jarvis" (uske built-in keyword ka naam).
 *
 * Android roop — imaandaar seema:
 * - Phone par PortAudio/sounddevice nahi hai; mic `AudioRecord`
 *   (16 kHz mono int16) se aata hai — host [WakeWordAudioSource]
 *   lagata hai.
 * - Engine (openwakeword/sherpa/porcupine) ke Python packages
 *   phone par nahi chalte. Engine yahan seam hai: host TFLite
 *   (bundled `hey_hermes.tflite` asset) ya on-device KWS lagaye;
 *   bina engine ke detector saaf "unavailable" batata hai — koi
 *   nakli detection nahi.
 * - Hamesha-on mic ke liye foreground service chahiye (Android
 *   background mic rule) — listener sirf service ke andar chalta
 *   hai; band hote hi mic chhod deta hai.
 */

/** Wake word sample rate — asal `SAMPLE_RATE = 16000`. */
const val WAKE_WORD_SAMPLE_RATE: Int = 16000

/** Wake word config — asal `wake_word` section + `_DEFAULTS`. */
data class WakeWordConfig(
    val enabled: Boolean = false,
    val surface: String = "auto",
    val inputDevice: Any? = null,
    val capture: String = "auto",
    val provider: String = "auto",
    val phrase: String = "hey hermes",
    val sensitivity: Double = 0.6,
    val confirmationFrames: Int = 3,
    val startNewSession: Boolean = true,
    val profileRouting: Boolean = true,
    val openWakeWordModel: String = "hey_hermes",
    val sherpaModelDir: String = "",
    val porcupineKeyword: String = "jarvis"
) {
    companion object {
        /** Config map se banao — kharab values default/clamp (asal `_clamped`). */
        fun fromMap(map: Map<String, Any?>): WakeWordConfig {
            fun str(key: String, default: String): String =
                (map[key] as? String)?.takeIf { it.isNotBlank() } ?: default
            fun bool(key: String, default: Boolean): Boolean =
                when (val v = map[key]) {
                    is Boolean -> v
                    is String -> v.lowercase() in setOf("1", "true", "yes", "on", "enabled")
                    is Number -> v.toInt() != 0
                    else -> default
                }
            fun clampedDouble(key: String, default: Double, lo: Double, hi: Double): Double {
                val n = (map[key] as? Number)?.toDouble() ?: default
                return n.coerceIn(lo, hi)
            }
            fun clampedInt(key: String, default: Int, lo: Int, hi: Int): Int {
                val n = (map[key] as? Number)?.toInt() ?: default
                return n.coerceIn(lo, hi)
            }
            val openwakeword = (map["openwakeword"] as? Map<*, *>)?.get("model") as? String
            val sherpa = (map["sherpa"] as? Map<*, *>)?.get("model_dir") as? String
            val porcupine = (map["porcupine"] as? Map<*, *>)?.get("keyword") as? String
            return WakeWordConfig(
                enabled = bool("enabled", false),
                surface = str("surface", "auto"),
                inputDevice = map["input_device"],
                capture = str("capture", "auto"),
                provider = str("provider", "auto"),
                phrase = str("phrase", "hey hermes"),
                sensitivity = clampedDouble("sensitivity", 0.6, 0.0, 1.0),
                confirmationFrames = clampedInt("confirmation_frames", 3, 1, 10),
                startNewSession = bool("start_new_session", true),
                profileRouting = bool("profile_routing", true),
                openWakeWordModel = openwakeword?.takeIf { it.isNotBlank() } ?: "hey_hermes",
                sherpaModelDir = sherpa ?: "",
                porcupineKeyword = porcupine?.takeIf { it.isNotBlank() } ?: "jarvis"
            )
        }
    }
}

/** Wake word engine — asal `_PROVIDERS` (alias -> engine). */
enum class WakeWordEngineKind(val aliases: List<String>) {
    OPEN_WAKE_WORD(listOf("openwakeword", "oww", "local")),
    SHERPA(listOf("sherpa", "sherpa-onnx", "kws", "open")),
    PORCUPINE(listOf("porcupine"));

    companion object {
        /** Provider preference — asal `_PROVIDER_PREFERENCE`. */
        val PREFERENCE: List<WakeWordEngineKind> =
            listOf(OPEN_WAKE_WORD, SHERPA, PORCUPINE)

        /** Naam/alias se engine pehchano; anjaan "auto" jaisa treat hota hai. */
        fun fromName(name: String?): WakeWordEngineKind? {
            val n = name?.trim()?.lowercase() ?: return null
            if (n == "auto") return null
            return entries.firstOrNull { n in it.aliases }
        }

        /** "auto" ho to pehla available engine chuno (asal `_provider`). */
        fun resolveAuto(configured: String?, isAvailable: (WakeWordEngineKind) -> Boolean): WakeWordEngineKind {
            val explicit = fromName(configured)
            if (explicit != null) return explicit
            return PREFERENCE.firstOrNull { isAvailable(it) } ?: PORCUPINE
        }
    }
}

/** Bundled "hey hermes" model — asal `_BUNDLED_MODEL_NAME`. */
const val BUNDLED_WAKE_WORD_MODEL: String = "hey_hermes"

/** Bundled model ke alias — asal `_BUNDLED_MODEL_ALIASES`. */
val BUNDLED_WAKE_WORD_ALIASES: Set<String> = setOf("", "hey_hermes", "hey hermes", "hermes")

/** Kya yeh naam bundled model ko kehta hai? */
fun isBundledWakeWordModel(name: String?): Boolean =
    name?.trim()?.lowercase() in BUNDLED_WAKE_WORD_ALIASES

/**
 * KWS engine ka seam — host TFLite ya on-device engine lagata hai.
 * `process(frame)` ek 16 kHz mono int16 frame leta hai aur batata
 * hai ki is frame me wake word dikha ya nahi. Asal engines frame
 * ko score karte hain; threshold/sensitivity engine ke andar hoti hai.
 */
interface WakeWordEngine {
    val kind: WakeWordEngineKind
    fun process(frame: ShortArray): Boolean
    fun reset()
    fun close()
}

/** Mic frames ka seam — host `AudioRecord` se 16 kHz int16 deta hai. */
interface WakeWordAudioSource {
    /** Agla frame lo (null = source band / timeout). */
    fun readFrame(): ShortArray?
    fun close()
}

/** Doosri surface/process pehle se listener chala raha ho — asal `WakeWordInUse`. */
class WakeWordInUseException(message: String) : RuntimeException(message)

/**
 * Wake word detector — asal `WakeWordDetector` (state machine).
 * - `feed(frame)`: engine ko frame do; confirmation frames poore
 *   hone par `onWake` fire karo (cooldown 2.0s ke andar dobara nahi).
 * - `pause()` / `resume()`: TTS/turn ke dauraan sunna band karo.
 * - Dead-mic: lagatar 10s peak <= 10 ho to `onSilentMic` fire karo.
 */
class WakeWordDetector(
    private val engine: WakeWordEngine,
    private val config: WakeWordConfig = WakeWordConfig(),
    private val onWake: () -> Unit,
    private val onSilentMic: ((String) -> Unit)? = null,
    private val cooldownSeconds: Double = FIRE_COOLDOWN_SECONDS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    var running: Boolean = false
        private set
    var paused: Boolean = false
        private set

    private var consecutiveHits: Int = 0
    private var lastFireMs: Long = 0
    private var silentSinceMs: Long = 0
    private var silentAlerted: Boolean = false

    /** Listener shuru karo (asal `start`). */
    fun start() {
        running = true
        paused = false
        consecutiveHits = 0
        silentSinceMs = clockMs()
        silentAlerted = false
    }

    /** Sunna band karo (TTS/turn ke liye) — asal `pause`. */
    fun pause() {
        paused = true
    }

    /** Phir suno — asal `resume`. */
    fun resume() {
        paused = false
        consecutiveHits = 0
    }

    /** Poora band karo — asal `stop`. */
    fun stop() {
        running = false
        paused = false
        consecutiveHits = 0
        try {
            engine.reset()
        } catch (e: Exception) {
        }
    }

    /**
     * Ek audio frame do. Returns true = is frame par wake fire hua.
     * Asal: engine score -> confirmation frames -> cooldown check -> fire.
     */
    fun feed(frame: ShortArray): Boolean {
        if (!running || paused) return false
        val now = clockMs()
        // Dead-mic check — asal `_SILENCE_PEAK` / `_SILENCE_ALERT_SECONDS`.
        val peak = frame.maxOfOrNull { v -> if (v < 0) -v.toInt() else v.toInt() } ?: 0
        if (peak <= SILENCE_PEAK) {
            if (silentSinceMs == 0L) silentSinceMs = now
            if (!silentAlerted && now - silentSinceMs >= SILENCE_ALERT_SECONDS_MS) {
                silentAlerted = true
                onSilentMic?.invoke(
                    "Mic se awaaz nahi aa rahi (10s se khaamosh) — input device jaanch lo"
                )
            }
        } else {
            silentSinceMs = now
            silentAlerted = false
        }
        val hit = try {
            engine.process(frame)
        } catch (e: Exception) {
            false
        }
        if (!hit) {
            consecutiveHits = 0
            return false
        }
        consecutiveHits += 1
        if (consecutiveHits < config.confirmationFrames) return false
        consecutiveHits = 0
        if (now - lastFireMs < (cooldownSeconds * 1000).toLong()) return false
        lastFireMs = now
        onWake()
        return true
    }

    companion object {
        /** Fire cooldown — asal `_FIRE_COOLDOWN_SECONDS = 2.0`. */
        const val FIRE_COOLDOWN_SECONDS: Double = 2.0
        /** Start timeout — asal `_START_TIMEOUT_SECONDS = 5.0`. */
        const val START_TIMEOUT_SECONDS: Double = 5.0
        /** Dead-mic peak — asal `_SILENCE_PEAK = 10` (int16). */
        const val SILENCE_PEAK: Int = 10
        /** Dead-mic alert — asal `_SILENCE_ALERT_SECONDS = 10`. */
        const val SILENCE_ALERT_SECONDS: Long = 10
        const val SILENCE_ALERT_SECONDS_MS: Long = 10_000
        /** Default confirmation frames — asal `_DEFAULT_CONFIRMATION_FRAMES = 3`. */
        const val DEFAULT_CONFIRMATION_FRAMES: Int = 3
    }
}

/**
 * Kya is surface par wake word chalna chahiye? Asal
 * `wake_surface_enabled`: enabled ho aur surface "auto" ya yahi ho.
 * "auto" sirf eligible banata hai — lock ek hi claimant ko deta hai.
 */
fun wakeSurfaceEnabled(surface: String, config: WakeWordConfig): Boolean {
    val want = config.surface.trim().lowercase().ifBlank { "auto" }
    return config.enabled && want in setOf("auto", surface.trim().lowercase())
}

/** Dikhane wala wake phrase — asal `wake_phrase` (sirf cosmetic). */
fun wakePhrase(config: WakeWordConfig): String =
    config.phrase.trim().ifBlank { "hey hermes" }

/** Capture mode — asal `resolve_capture_mode` (local/client/auto). */
fun resolveCaptureMode(config: WakeWordConfig, preferClient: Boolean = false, forceLocal: Boolean = false): String {
    if (forceLocal) return "local"
    val raw = config.capture.trim().lowercase().ifBlank { "auto" }
    if (raw in setOf("client", "remote", "external")) return "client"
    return if (raw != "local" && preferClient) "client" else "local"
}
