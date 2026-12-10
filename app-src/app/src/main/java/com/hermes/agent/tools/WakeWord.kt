package com.hermes.agent.tools

import kotlin.math.abs

// Wake-word ("Hey Hermes") detection — asal `tools/wake_word.py` +
// `tools/wake_word_engines.py` ka Android roop (portable core).
//
// Asal me yeh hamesha-chalu hotword listener hai (CLI/TUI/desktop share
// karte hain); Android par ek hi app process hai, isliye process-wide
// singleton / file-lock wala hissa yaha nahi hai — detector ko HermesApp
// ek baar banakar rakhta hai (wiring baad me).
//
// ANDROID BADLAV (jaan-bujh kar):
// - Capture: PortAudio/sounddevice ki jagah Android AudioRecord hai —
//   is file me capture sirf ek seam hai ([WakeWordAudioSource] — frame
//   dene wala); `client` mode me frames [WakeWordDetector.feed] se aate
//   hain (asal `feed` jaisa), `local` mode me source se.
// - Engine: asal ke teen engines (OpenWakeWord/sherpa/Porcupine) native
//   scorer hain (TFLite/onnx/PV SDK). Yaha sirf contract hai
//   ([WakeWordEngine]) + score-threshold confirmation core
//   ([ScoreThresholdEngine] — OpenWakeWord wali); asal scorer
//   (bundled `hey_hermes.tflite`, `tools/wakewords/` me) TFLite runtime
//   se judne par aayega — uske bina detector `NoScorerEngine` par
//   `available=false` batata hai, kabhi false fire nahi karta.
// - Resample: numpy ki jagah saaf Kotlin ([resampleAudioFrame] —
//   window-average down, linear interp up, `Math.rint` banker's rounding).
// - `pm` (dependency installer) ki jagah [WakeDeps] seam hai —
//   requirements probe ([checkRequirements]) ka faisla waisa hi hai.
// - Ghadi: cooldown/monotonic ke liye [Clock] seam hai (test me fake).

object WakeWord {

    const val SAMPLE_RATE = 16000 // 16 kHz mono int16 — har engine yahi chahta hai.
    const val FIRE_COOLDOWN_SECONDS = 2.0
    const val START_TIMEOUT_SECONDS = 5.0
    const val READ_POLL_SECONDS = 0.05
    const val READ_STALL_FALLBACK_SECONDS = 2.0
    const val HALT_JOIN_SECONDS = 2.0
    const val DEFAULT_CONFIRMATION_FRAMES = 3
    const val SILENCE_PEAK = 10
    const val SILENCE_ALERT_SECONDS = 10
    const val DEFAULT_FRAME_LENGTH = 1280 // 80 ms at 16 kHz.

    // provider alias -> (engine kind, pm feature). Anjaan provider
    // openwakeword jaisa probe karta hai, par build par fail hota hai.
    val PROVIDERS: Map<String, Pair<String, String>> = mapOf(
        "porcupine" to ("PorcupineEngine" to "wake-porcupine"),
        "sherpa" to ("SherpaKwsEngine" to "wake-sherpa"),
        "sherpa-onnx" to ("SherpaKwsEngine" to "wake-sherpa"),
        "kws" to ("SherpaKwsEngine" to "wake-sherpa"),
        "open" to ("SherpaKwsEngine" to "wake-sherpa"),
        "openwakeword" to ("OpenWakeWordEngine" to "wake-openwakeword"),
        "oww" to ("OpenWakeWordEngine" to "wake-openwakeword"),
        "local" to ("OpenWakeWordEngine" to "wake-openwakeword"),
    )
    val PROVIDER_PREFERENCE = listOf("openwakeword", "sherpa", "porcupine")

    val DEFAULTS: Map<String, Any?> = mapOf(
        "enabled" to false,
        "surface" to "auto",
        "input_device" to null,
        "capture" to "auto",
        "provider" to "auto",
        "phrase" to "hey hermes",
        "sensitivity" to 0.6,
        "confirmation_frames" to DEFAULT_CONFIRMATION_FRAMES,
        "start_new_session" to true,
    )

    const val BUNDLED_MODEL_NAME = "hey_hermes"
    val BUNDLED_MODEL_ALIASES: Set<String> = setOf("", "hey_hermes", "hey hermes", "hermes")

    // ── Config ──

    /** Asal `_get` — null ho toh default. */
    fun get(cfg: Map<String, Any?>, key: String): Any? {
        val v = cfg[key]
        return if (v == null) DEFAULTS[key] else v
    }

    private fun toDoubleLenient(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is Boolean -> if (v) 1.0 else 0.0 // Python float(True) = 1.0.
        is String -> v.toDoubleOrNull()
        else -> null
    }

    private fun toIntLenient(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is Boolean -> if (v) 1 else 0 // Python int(True) = 1.
        is String -> v.toIntOrNull()
        else -> null
    }

    /**
     * Asal `_clamped` — cast karo, junk par default, lo..hi me bandho.
     * Python `int(3.5)` = 3 (truncate), `int("3")` = 3, `int("3.5")`
     * junk hai (default) — Kotlin wahi karta hai.
     */
    fun clampedDouble(cfg: Map<String, Any?>, key: String, lo: Double, hi: Double): Double {
        val n = toDoubleLenient(get(cfg, key)) ?: toDoubleLenient(DEFAULTS[key])!!
        return minOf(maxOf(n, lo), hi)
    }

    fun clampedInt(cfg: Map<String, Any?>, key: String, lo: Int, hi: Int): Int {
        val n = toIntLenient(get(cfg, key)) ?: toIntLenient(DEFAULTS[key])!!
        return minOf(maxOf(n, lo), hi)
    }

    /**
     * Asal `_provider` — explicit provider jaisa ka taisa (lowercase);
     * "auto" par preference kram me pehla supported feature.
     * `supported` null ho toh asal `pm.extras.extra_supported` hota hai;
     * Android par caller deta hai (TFLite/onnx maujoodgi).
     */
    fun provider(cfg: Map<String, Any?>, supported: ((String) -> Boolean)? = null): String {
        val raw = get(cfg, "provider")?.toString()?.trim()?.lowercase() ?: ""
        val name = raw.ifEmpty { "auto" }
        if (name != "auto") return name
        val isSupported = supported ?: { false }
        return PROVIDER_PREFERENCE.firstOrNull { isSupported(PROVIDERS[it]!!.second) } ?: "porcupine"
    }

    /** Asal `_input_device` — bool kabhi selector nahi hota (null). */
    fun inputDevice(cfg: Map<String, Any?>): Any? {
        val raw = get(cfg, "input_device")
        if (raw is Boolean) return null
        if (raw == null || raw is Int) return raw
        val s = raw.toString().trim()
        return if (s.isEmpty()) null else s
    }

    /** Asal `_sensitivity` — 0.0..1.0 me bandha. */
    fun sensitivity(cfg: Map<String, Any?>): Double = clampedDouble(cfg, "sensitivity", 0.0, 1.0)

    /** Asal `_confirmation_frames` — 1..10 me bandha (1 = single-frame). */
    fun confirmationFrames(cfg: Map<String, Any?>): Int = clampedInt(cfg, "confirmation_frames", 1, 10)

    /** Asal `wake_phrase` — sirf dikhane wala label; engine keys detection. */
    fun wakePhrase(cfg: Map<String, Any?>): String {
        val s = get(cfg, "phrase")?.toString() ?: ""
        return if (s.isEmpty()) "hey hermes" else s
    }

    /**
     * Asal `resolve_capture_mode` — `local` ya `client`.
     * `localInputReady` asal `_local_input_device_ready()` hai (Android
     * par AudioRecord ki maujoodgi — caller deta hai).
     */
    fun resolveCaptureMode(
        cfg: Map<String, Any?>,
        preferClient: Boolean = false,
        forceLocal: Boolean = false,
        localInputReady: Boolean = false,
    ): String {
        if (forceLocal) return "local"
        val raw = (get(cfg, "capture")?.toString() ?: "auto").ifEmpty { "auto" }.trim().lowercase()
        if (raw in setOf("client", "remote", "external")) return "client"
        return if (raw != "local" && preferClient && !localInputReady) "client" else "local"
    }

    /** Asal `wake_surface_enabled` — enabled + surface `auto` ya yahi. */
    fun wakeSurfaceEnabled(surface: String, cfg: Map<String, Any?>): Boolean {
        val want = (get(cfg, "surface")?.toString() ?: "auto").trim().lowercase().ifEmpty { "auto" }
        return isTruthy(cfg["enabled"]) && want in setOf("auto", surface.trim().lowercase())
    }

    fun isTruthy(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is Number -> v.toDouble() != 0.0
        is String -> v.isNotEmpty()
        else -> true
    }

    // ── Resample ──

    /**
     * Asal `_resample_audio_frame` — ek native-rate capture block ko
     * exact engine frame me badlo. Barabar ho toh copy; khaali ho toh
     * zeros; bada ho toh window-average (energy bani rehti hai);
     * chhota ho toh linear interpolate. `Math.rint` = numpy `rint`
     * (banker's rounding), phir -32768..32767 clip.
     */
    fun resampleAudioFrame(frame: ShortArray, outputLength: Int): ShortArray {
        if (frame.size == outputLength) return frame.copyOf()
        if (frame.isEmpty()) return ShortArray(outputLength)
        val source = DoubleArray(frame.size) { frame[it].toDouble() }
        val values: DoubleArray
        if (source.size > outputLength) {
            // edges = linspace(0, n, out+1) int64 me (floor — positive).
            val edges = LongArray(outputLength + 1) { i -> (i.toLong() * source.size) / outputLength }
            values = DoubleArray(outputLength) { i ->
                val from = edges[i].toInt()
                val to = edges[i + 1].toInt()
                var sum = 0.0
                for (j in from until to) sum += source[j]
                sum / (to - from)
            }
        } else {
            // np.interp(linspace(0, n-1, out), arange(n), source).
            values = DoubleArray(outputLength) { j ->
                val x = j.toDouble() * (source.size - 1) / (outputLength - 1)
                val lo = x.toInt()
                if (lo >= source.size - 1) source[source.size - 1]
                else {
                    val frac = x - lo
                    source[lo] * (1.0 - frac) + source[lo + 1] * frac
                }
            }
        }
        return ShortArray(outputLength) { i ->
            Math.rint(values[i]).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /**
     * Asal `silent_audio_hint` — khamosh mic ke liye platform-specific
     * salah. `platform`: "darwin" / "win32" / baaki (Android: "android").
     */
    fun silentAudioHint(details: Map<String, Any?>, platform: String): String {
        if (platform == "darwin") {
            return "Microphone delivers only silence. Grant the Hermes backend " +
                "microphone access in System Settings > Privacy & Security > " +
                "Microphone, then toggle the wake word."
        }
        val fix = if (platform == "win32") {
            "Set wake_word.input_device to a different PortAudio input device"
        } else {
            "Check the selected input device"
        }
        val selector = details["selector"]
        val label0 = details["name"]?.toString()?.trim().orEmpty()
            .ifEmpty { if (selector == null) "system default" else selector.toString() }
        val hostapi = details["hostapi"]?.toString()?.trim().orEmpty()
        val label = if (hostapi.isNotEmpty()) "$label0 ($hostapi)" else label0
        return "Microphone delivers only silence from $label. $fix, then toggle the wake word."
    }

    // ── Requirements probe ──

    /** Asal `check_wake_word_requirements` ke liye platform seam. */
    interface WakeDeps {
        /** pm feature maujood hai (install ho chuka). */
        fun featureAvailable(feature: String): Boolean
        /** pm extra is platform par supported hai. */
        fun featureSupported(feature: String): Boolean
        /** Lazy installs allowed hain (pehli use par install hoga). */
        fun lazyInstallsAllowed(): Boolean
        /** Audio libraries + device maujood hain (sounddevice/numpy jaisi). */
        fun audioAvailable(): Boolean
        /** Local input device maujood hai. */
        fun localInputReady(): Boolean
        /** STT configure + enabled hai (provider "none" nahi). */
        fun sttReady(): Boolean
        /** TTS chal sakta hai (ya pehli use par install hoga). */
        fun ttsReady(): Boolean
        /** Porcupine access key set hai. */
        fun porcupineKeySet(): Boolean
    }

    data class WakeRequirements(
        val available: Boolean,
        val provider: String,
        val depsAvailable: Boolean,
        val audioAvailable: Boolean,
        val localInputAvailable: Boolean,
        val capture: String,
        val accessKeySet: Boolean,
        val sttAvailable: Boolean,
        val ttsAvailable: Boolean,
        val phrase: String,
        val hint: String,
    )

    /**
     * Asal `check_wake_word_requirements` — faisla waisa hi hai:
     * platform/key/deps/audio/STT/TTS ka jod; hint me pehli kami.
     * Client capture ko server-side mic nahi chahiye (deps + lazy hi kaafi).
     */
    fun checkRequirements(cfg: Map<String, Any?>, deps: WakeDeps): WakeRequirements {
        val supported: (String) -> Boolean = { deps.featureSupported(it) }
        val providerName = provider(cfg, supported)
        val feature = when {
            providerName == "porcupine" -> "wake-porcupine"
            providerName in setOf("sherpa", "sherpa-onnx", "kws", "open") -> "wake-sherpa"
            else -> "wake-openwakeword"
        }
        val depsOk = deps.featureAvailable(feature)
        val platformOk = depsOk || supported(feature)
        val lazyOk = deps.lazyInstallsAllowed()
        val audioOk = if (depsOk) deps.audioAvailable() else false
        var keyOk = true
        val sttOk = deps.sttReady()
        val ttsOk = deps.ttsReady()
        var hint = ""
        if (!platformOk) {
            val alternatives = listOf("sherpa", "porcupine")
                .filter { supported(PROVIDERS[it]!!.second) }
            hint = "The $providerName wake engine is not supported on this platform."
            if (alternatives.isNotEmpty()) {
                hint += " Set wake_word.provider to ${alternatives.joinToString(" or ")}."
            }
        } else if (providerName == "porcupine" && !deps.porcupineKeySet()) {
            keyOk = false
            hint = "Set PORCUPINE_ACCESS_KEY (free key at https://console.picovoice.ai)."
        } else if (!depsOk && !lazyOk) {
            hint = "hermes pm install --extra $feature"
        } else if (depsOk && !audioOk && resolveCaptureMode(cfg, localInputReady = deps.localInputReady()) == "local") {
            hint = "Microphone capture needs sounddevice + numpy and a working audio device."
        } else if (!sttOk || !ttsOk) {
            val missing = listOf("speech-to-text" to sttOk, "text-to-speech" to ttsOk)
                .filter { !it.second }.map { it.first }.joinToString(" and ")
            hint = "Wake word needs $missing configured — run `hermes tools` " +
                "(Voice section) or see the voice-mode docs."
        }
        val captureMode = resolveCaptureMode(cfg, localInputReady = deps.localInputReady())
        val micOk: Boolean
        if (captureMode == "client") {
            micOk = depsOk || lazyOk
        } else {
            micOk = (depsOk && audioOk) || (!depsOk && lazyOk)
            if (depsOk && !audioOk && hint.isEmpty()) {
                hint = "No local microphone on this backend. Remote desktop can stream " +
                    "the client mic — set wake_word.capture: client or use a desktop " +
                    "build with client-capture wake support."
            }
        }
        return WakeRequirements(
            available = platformOk && keyOk && sttOk && ttsOk && micOk,
            provider = providerName,
            depsAvailable = depsOk,
            audioAvailable = audioOk,
            localInputAvailable = if (depsOk) deps.localInputReady() else false,
            capture = captureMode,
            accessKeySet = keyOk,
            sttAvailable = sttOk,
            ttsAvailable = ttsOk,
            phrase = wakePhrase(cfg),
            hint = hint,
        )
    }
}

/** Ghadi seam — cooldown ke liye monotonic time (test me fake). */
interface WakeClock {
    fun monotonicSeconds(): Double
}

/**
 * Hotword engine contract — asal `_Engine` (frame_length + process/reset/
 * close). `process` ek 16 kHz mono int16 frame lekar fire hone par true
 * deta hai. `lastMatch`: multi-phrase engines (sherpa) ka aakhri match
 * (phrase, profile); single-phrase engines null rakhte hain.
 */
interface WakeWordEngine {
    val frameLength: Int
    val lastMatch: Pair<String, String>?
    fun process(frame: ShortArray): Boolean
    fun reset()
    fun close()
}

/**
 * Score-threshold confirmation core — asal `_OpenWakeWordEngine.process`:
 * score >= threshold wale lagatar frames gino; N (confirmation_frames)
 * poore hote hi fire karo; ek bhi neeche wala frame streak tod deta hai.
 * Scorer (TFLite model) bahar se aata hai — yeh sirf ginati karta hai.
 */
class ScoreThresholdEngine(
    private val threshold: Double,
    private val confirmNeeded: Int,
    private val scorer: (ShortArray) -> Double,
) : WakeWordEngine {
    override val frameLength: Int = WakeWord.DEFAULT_FRAME_LENGTH
    override val lastMatch: Pair<String, String>? = null
    private var confirmStreak: Int = 0

    override fun process(frame: ShortArray): Boolean {
        val over = scorer(frame) >= threshold
        if (over) {
            confirmStreak++
            if (confirmStreak >= confirmNeeded) {
                confirmStreak = 0
                return true
            }
            return false
        }
        confirmStreak = 0
        return false
    }

    override fun reset() {
        confirmStreak = 0
    }

    override fun close() {
        reset()
    }
}

/** Koi scorer nahi — kabhi fire nahi karta (engine abhi juda nahi). */
class NoScorerEngine : WakeWordEngine {
    override val frameLength: Int = WakeWord.DEFAULT_FRAME_LENGTH
    override val lastMatch: Pair<String, String>? = null
    override fun process(frame: ShortArray): Boolean = false
    override fun reset() {}
    override fun close() {}
}

/**
 * Detector core — asal `WakeWordDetector` ka portable hissa (bina thread/
 * capture ke): frame khilao → resample (rate alag ho toh) → silence
 * track karo → engine → cooldown ke saath fire karo.
 *
 * - `feed(frame)`: client-capture wala rasta (asal `feed` jaisa — frame
 *   ko engine frame_length me kaatna/pad karna yaha nahi, caller karta
 *   hai; [WakeWordFeedQueue] woh kaam karta hai).
 * - `onFrame(frame, captureRate)`: local-capture wala rasta (rate alag
 *   ho toh resample).
 * - Pause/resume: asal me thread rukta hai, engine rehta hai — yaha
 *   `paused` flag hi kaafi hai (caller frames dena band kar deta hai);
 *   resume par [reset] stale audio saaf karta hai (asal `_run` jaisa).
 * - `audioSilent`: mic sirf khamoshi de raha ho toh true (status ke liye).
 */
class WakeWordDetector(
    private val engine: WakeWordEngine,
    private val onWake: () -> Unit,
    private val cooldownSeconds: Double = WakeWord.FIRE_COOLDOWN_SECONDS,
    private val onFailure: ((WakeWordDetector) -> Unit)? = null,
    private val clock: WakeClock = object : WakeClock {
        override fun monotonicSeconds(): Double = System.nanoTime() / 1e9
    },
) {
    var audioSilent: Boolean = false
        private set
    private var silentFrames: Int = 0
    private var lastFire: Double = -1e9
    private var callbackInflight: Boolean = false

    val silentAlertFrames: Int
        get() = maxOf(
            1,
            (WakeWord.SILENCE_ALERT_SECONDS * WakeWord.SAMPLE_RATE / maxOf(1, engine.frameLength)),
        )

    /** Engine frame jaisa ka taisa (client feed / pehle se 16 kHz). */
    fun feed(frame: ShortArray): Boolean = handleFrame(frame)

    /** Capture rate 16 kHz se alag ho toh resample karke. */
    fun onFrame(frame: ShortArray, captureRate: Int): Boolean {
        val ready = if (captureRate != WakeWord.SAMPLE_RATE) {
            WakeWord.resampleAudioFrame(frame, engine.frameLength)
        } else {
            frame
        }
        return handleFrame(ready)
    }

    private fun handleFrame(frame: ShortArray): Boolean {
        noteSilence(frame)
        return try {
            if (engine.process(frame)) {
                fire()
                true
            } else false
        } catch (e: Exception) {
            false
        }
    }

    fun noteSilence(frame: ShortArray?) {
        // numpy int16 abs: -32768 overflow karke -32768 hi rehta hai
        // (asal `int(abs(frame).max())` waisa hi hai) — yaha wahi.
        val peak = if (frame == null || frame.isEmpty()) 0
        else frame.maxOf {
            val x = it.toInt()
            if (x == -32768) x else abs(x)
        }
        if (peak <= WakeWord.SILENCE_PEAK) {
            silentFrames++
            if (silentFrames == silentAlertFrames) audioSilent = true
        } else if (silentFrames > 0) {
            silentFrames = 0
            audioSilent = false
        }
    }

    /** Asal `_fire` — cooldown, phir callback apne thread par (ek baar). */
    fun fire() {
        val now = clock.monotonicSeconds()
        if (now - lastFire < cooldownSeconds) return
        lastFire = now
        if (!callbackInflight) {
            callbackInflight = true
            kotlin.concurrent.thread(start = true, isDaemon = true, name = "wake-word-callback") {
                try {
                    onWake()
                } catch (e: Exception) {
                    // Asal `_dispatch_wake` warning log karta hai; yaha chup-chaap.
                } finally {
                    callbackInflight = false
                }
            }
        }
    }

    /** Resume jaisa — stale audio/buffer saaf (asal `_run` shuruaat). */
    fun reset() {
        engine.reset()
        silentFrames = 0
        audioSilent = false
    }

    fun stop() {
        engine.close()
    }

    fun reportFailure() {
        onFailure?.invoke(this)
    }
}

/**
 * Client-capture frame queue — asal `WakeWordDetector.feed` ka hissa:
 * frames ko engine frame_length me kaato, chhota ho toh zero-pad karo;
 * overflow par sabse purana hatao (real-time bane rehne ke liye).
 */
class WakeWordFeedQueue(
    private val frameLength: Int,
    private val maxFrames: Int = 64,
) {
    private val queue: ArrayDeque<ShortArray> = ArrayDeque()

    fun offer(frame: ShortArray) {
        if (frameLength <= 0) return
        var offset = 0
        while (offset < frame.size) {
            val end = minOf(offset + frameLength, frame.size)
            var chunk = frame.copyOfRange(offset, end)
            if (chunk.size < frameLength) {
                chunk = chunk + ShortArray(frameLength - chunk.size)
            }
            if (queue.size >= maxFrames) queue.removeFirst()
            queue.addLast(chunk)
            offset += frameLength
        }
    }

    fun poll(): ShortArray? = queue.removeFirstOrNull()

    fun drain() {
        queue.clear()
    }

    fun size(): Int = queue.size
}
