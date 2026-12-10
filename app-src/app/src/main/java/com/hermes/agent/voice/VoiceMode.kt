package com.hermes.agent.voice

/**
 * Voice mode — PARITY_LIST §11 "Voice mode (bol kar baat karna)".
 *
 * Asal roop: `hermes_cli/voice.py` (681 lines) + `hermes_cli/
 * cli_voice_mixin.py` (CLIVoiceMixin) + `tools/voice_mode.py`
 * (recorder/STT/TTS) + `tools/voice_mode_transcript.py`.
 *
 * Do tareeke (asal jaisi hi):
 * 1. **Push-to-talk** — dabao -> bolo -> chhodo -> transcribe
 *    (`start_recording` / `stop_and_transcribe`).
 * 2. **Continuous (VAD)** — khud sunta rehta hai; khaamoshi par
 *    ruk kar transcribe karta hai aur agla turn shuru karta hai
 *    (`start_continuous` / `stop_continuous`).
 *
 * Asal ke pakke niyam (sab yahan hain):
 * - 3 lagatar khaamosh cycles -> voice chat band (`on_silent_limit`).
 * - Agent kaam kar raha ho ya TTS baj raha ho, to khaamosh cycle
 *   gina hi nahi jata (busy probe) — lamba tool run voice chat
 *   ko khatm nahi karta.
 * - Bola hua "stop" (poora utterance) agent ko nahi jata — voice
 *   chat band hota hai (`on_stop_phrase`).
 * - TTS bajte waqt mic band rehta hai (feedback loop rokne ke
 *   liye); TTS khatm hone ke 0.3s baad mic wapas chalta hai.
 * - Beep: shuru par 880 Hz ek baar, rukne par 660 Hz do baar
 *   (`voice.beep_enabled`, default on).
 * - Whisper hallucination ("thank you" jaisi) khaamoshi par
 *   chhanti jati hai — [isWhisperHallucination].
 *
 * Android roop: mic/STT/TTS yahan seam hain — host (HermesApp)
 * Android ka `SpeechRecognizer` (STT) aur `TextToSpeech` (bolna)
 * lagata hai; state machine, beep, silence-ginati aur guard sab
 * yahi chalte hain. TTS provider (Edge/OpenAI/...) ka audio
 * [com.hermes.agent.tts.TtsProviders] se aata hai; bolna hamesha
 * phone ke speaker se hota hai.
 *
 * Config keys (asal `voice:` section — ConfigDefaults me hain):
 * `voice_chat_mode` ("chained"), `record_key` ("ctrl+b"),
 * `max_recording_seconds` (120), `auto_tts`, `beep_enabled`,
 * `silence_threshold` (200), `silence_duration` (3.0),
 * `barge_in`, `stop_phrases` (["stop"]).
 */

/** Voice mode ki halat. */
enum class VoiceModeState {
    /** Band hai. */
    OFF,
    /** Push-to-talk: dabakar bol rahe hain. */
    RECORDING,
    /** Continuous: sun raha hai. */
    LISTENING,
    /** Transcript ho raha hai. */
    TRANSCRIBING,
    /** Jawaab bol raha hai (mic band). */
    SPEAKING,
    /** Ruka hua (idle). */
    IDLE
}

/** Voice mode ki settings — asal `voice:` config section. */
data class VoiceConfig(
    val voiceChatMode: String = "chained",
    val recordKey: String = "ctrl+b",
    val submitMode: String = "direct",
    val maxRecordingSeconds: Double = 120.0,
    val autoTts: Boolean = false,
    val clientDirect: Boolean = true,
    val beepEnabled: Boolean = true,
    val beepVolume: Double = 0.3,
    val thinkingSound: Boolean = true,
    val silenceThreshold: Int = 200,
    val silenceDuration: Double = 3.0,
    val bargeIn: Boolean = true,
    val bargeInGraceSeconds: Double = 0.5,
    val bargeInThresholdMultiplier: Double = 3.0,
    val stopPhrases: List<String> = DEFAULT_VOICE_STOP_PHRASES
) {
    companion object {
        /** Config map (jaise ConfigDefaults se mile) se banao. */
        fun fromMap(map: Map<String, Any?>): VoiceConfig {
            fun str(key: String, default: String): String =
                (map[key] as? String)?.takeIf { it.isNotBlank() } ?: default
            fun bool(key: String, default: Boolean): Boolean =
                when (val v = map[key]) {
                    is Boolean -> v
                    is String -> v.lowercase() in setOf("1", "true", "yes", "on", "enabled")
                    is Number -> v.toInt() != 0
                    else -> default
                }
            fun num(key: String, default: Double): Double =
                (map[key] as? Number)?.toDouble() ?: default
            fun int(key: String, default: Int): Int =
                (map[key] as? Number)?.toInt() ?: default
            return VoiceConfig(
                voiceChatMode = str("voice_chat_mode", "chained"),
                recordKey = str("record_key", "ctrl+b"),
                submitMode = str("submit_mode", "direct"),
                maxRecordingSeconds = num("max_recording_seconds", 120.0),
                autoTts = bool("auto_tts", false),
                clientDirect = bool("client_direct", true),
                beepEnabled = bool("beep_enabled", true),
                beepVolume = num("beep_volume", 0.3),
                thinkingSound = bool("thinking_sound", true),
                silenceThreshold = int("silence_threshold", 200),
                silenceDuration = num("silence_duration", 3.0),
                bargeIn = bool("barge_in", true),
                bargeInGraceSeconds = num("barge_in_grace_seconds", 0.5),
                bargeInThresholdMultiplier = num("barge_in_threshold_multiplier", 3.0),
                stopPhrases = loadVoiceStopPhrases(map["stop_phrases"])
            )
        }
    }
}

/**
 * Mic recorder ka seam — host Android ka recorder lagata hai
 * (asal `tools/voice_mode.py` ka `create_audio_recorder`).
 * `stop()` WAV file ka path deta hai (ya null); `cancel()`
 * buffer phenk deta hai (transcribe nahi hota).
 */
interface VoiceRecorder {
    val isRecording: Boolean
    fun start(onSilenceStop: (() -> Unit)? = null)
    /** Recording roko, WAV path do (null = kuch record nahi hua). */
    fun stop(): String?
    /** Buffer phenko, kuch transcribe mat karo. */
    fun cancel()
}

/** STT ka seam — WAV path -> transcript (asal `transcribe_recording`). */
interface VoiceTranscriber {
    suspend fun transcribe(wavPath: String): String?
}

/** TTS playback ka seam — text bolo (asal `speak_text` ka andar). */
interface VoiceSpeaker {
    /** Text bolo; rukne par true. `stopSignal` aaye to beech me roko. */
    suspend fun speak(text: String, stopSignal: () -> Boolean = { false }): Boolean
    fun stop()
}

/** Beep ka seam — host system beep bajata hai (asal `play_beep`). */
interface VoiceBeeper {
    fun beep(frequencyHz: Int, count: Int = 1)
}

/** Voice mode ke callbacks (asal `start_continuous` ke arguments). */
data class VoiceCallbacks(
    val onTranscript: (String) -> Unit,
    val onStatus: ((String) -> Unit)? = null,
    val onSilentLimit: (() -> Unit)? = null,
    val onStopPhrase: ((String) -> Unit)? = null,
    val onPartial: ((String) -> Unit)? = null
)

/**
 * Voice mode state machine — asal `hermes_cli/voice.py` ka dil.
 * Thread-safe nahi hai — ek hi (main) thread se chalao, jaise
 * asal me CLI loop se chalta tha.
 */
class VoiceMode(
    private val config: VoiceConfig = VoiceConfig(),
    private val recorderFactory: () -> VoiceRecorder,
    private val transcriber: VoiceTranscriber,
    private val speaker: VoiceSpeaker,
    private val beeper: VoiceBeeper? = null,
    /** Agent abhi turn me hai ya nahi (asal `set_voice_busy_probe`). */
    private val busyProbe: (() -> Boolean)? = null
) {
    /** Lagatar khaamosh cycles ki seema — asal `_CONTINUOUS_NO_SPEECH_LIMIT = 3`. */
    var noSpeechLimit: Int = 3

    var state: VoiceModeState = VoiceModeState.OFF
        private set

    private var recorder: VoiceRecorder? = null
    private var continuousActive: Boolean = false
    private var continuousAutoRestart: Boolean = true
    private var continuousStopping: Boolean = false
    private var callbacks: VoiceCallbacks? = null
    private var noSpeechCount: Int = 0
    private var ttsPlaying: Boolean = false
    private var stopRequested: Boolean = false

    val isContinuousActive: Boolean get() = continuousActive
    val isVoiceModeOn: Boolean get() = state != VoiceModeState.OFF

    // ---- Push-to-talk (asal start_recording / stop_and_transcribe) ----

    /** Recording shuru karo (dabakar bolo). Pehle se chal rahi ho to no-op. */
    fun startRecording() {
        if (recorder?.isRecording == true) return
        val rec = recorderFactory()
        rec.start()
        recorder = rec
        state = VoiceModeState.RECORDING
    }

    /**
     * Recording roko aur transcribe karo. Null = kuch suna nahi /
     * hallucination tha / recorder hi nahi tha.
     */
    suspend fun stopAndTranscribe(): String? {
        val rec = recorder
        recorder = null
        if (rec == null) return null
        val wavPath = rec.stop()
        state = VoiceModeState.IDLE
        if (wavPath == null) return null
        return transcribeWav(wavPath)
    }

    /** Push-to-talk recording bina transcribe kiye phenko. */
    fun cancelRecording() {
        recorder?.cancel()
        recorder = null
        if (state == VoiceModeState.RECORDING) state = VoiceModeState.IDLE
    }

    // ---- Continuous (VAD) loop (asal start_continuous / stop_continuous) ----

    /**
     * VAD loop shuru karo. Pehle se chal raha ho to true (no-op);
     * rukne ki prakriya chal rahi ho to false (busy).
     * Asal: beep *pehle* (880 Hz), phir stream khulta hai.
     */
    fun startContinuous(
        callbacks: VoiceCallbacks,
        silenceThreshold: Int = config.silenceThreshold,
        silenceDuration: Double = config.silenceDuration,
        autoRestart: Boolean = true,
        maxRecordingSeconds: Double = config.maxRecordingSeconds,
        onStopPhrase: ((String) -> Unit)? = null
    ): Boolean {
        if (continuousActive) return true
        if (continuousStopping) return false
        continuousActive = true
        continuousAutoRestart = autoRestart
        this.callbacks = callbacks.copy(onStopPhrase = onStopPhrase ?: callbacks.onStopPhrase)
        if (autoRestart) noSpeechCount = 0
        val rec = recorder ?: recorderFactory()
        recorder = rec
        playBeep(BEEP_START_HZ, 1)
        state = VoiceModeState.LISTENING
        callbacks.onStatus?.invoke("listening")
        // silenceThreshold/silenceDuration/maxRecordingSeconds recorder
        // ko host deta hai (Android recorder ke apne settings); yahan
        // sirf loop ki halat chalti hai.
        rec.start(onSilenceStop = { onSilence() })
        return true
    }

    /**
     * Continuous loop roko. `forceTranscribe` = buffer transcribe
     * karke bhejo, warna phenk do (asal jaisa).
     */
    suspend fun stopContinuous(forceTranscribe: Boolean = false) {
        if (!continuousActive) return
        continuousActive = false
        val rec = recorder
        val cb = callbacks
        callbacks = null
        if (forceTranscribe && rec != null && cb != null) {
            cb.onStatus?.invoke("transcribing")
            val wavPath = rec.stop()
            val transcript = wavPath?.let { transcribeWav(it) }
            handleTurnTranscript(transcript, cb)
        } else {
            rec?.cancel()
            noSpeechCount = 0
        }
        finishStop()
    }

    /** Khaamoshi par recorder ka callback — asal `_continuous_on_silence`. */
    fun onSilence() {
        if (!continuousActive) return
        val rec = recorder ?: return
        val cb = callbacks ?: return
        cb.onStatus?.invoke("transcribing")
        playBeep(BEEP_STOP_HZ, 2)
        val wavPath = rec.stop()
        // NOTE: transcribe yahan sync nahi ho sakta (suspend hai) —
        // host `deliverSilenceTurn` ko coroutine se bulata hai.
        pendingSilenceWav = wavPath
        pendingSilenceCallback = cb
    }

    /** `onSilence` ke baad host bulata hai — transcribe + tally + re-arm. */
    suspend fun deliverSilenceTurn() {
        val wavPath = pendingSilenceWav
        val cb = pendingSilenceCallback
        pendingSilenceWav = null
        pendingSilenceCallback = null
        if (cb == null || !continuousActive) return
        val transcript = wavPath?.let { transcribeWav(it) }
        handleTurnTranscript(transcript, cb)
    }

    private var pendingSilenceWav: String? = null
    private var pendingSilenceCallback: VoiceCallbacks? = null

    /**
     * Ek turn ka transcript sambhalo: stop phrase ho to halt,
     * transcript ho to bhejo, khaamoshi gino (busy/TTS me nahi),
     * seema paar ho to halt, warna dobara suno.
     * Asal `_turn_transcript` + `_tally_silence` + `_rearm_after_turn`.
     */
    private suspend fun handleTurnTranscript(transcript: String?, cb: VoiceCallbacks) {
        val stopPhrase = transcript != null && isVoiceStopPhrase(transcript, config.stopPhrases)
        if (stopPhrase) {
            haltLoop(stopPhraseText = transcript, cb = cb)
            return
        }
        if (transcript != null) {
            cb.onTranscript(transcript)
        }
        // Khaamoshi ginna: bola ho to reset; agent busy ya TTS baj
        // raha ho to ignore; warna badhao.
        val held = transcript == null && activityHeld()
        val limitHit = tallySilence(spoke = transcript != null || stopPhrase, held = held)
        if (limitHit) {
            haltLoop(stopPhraseText = null, cb = cb)
            return
        }
        if (!continuousAutoRestart) {
            continuousActive = false
            state = VoiceModeState.IDLE
            cb.onStatus?.invoke("idle")
            return
        }
        // Dobara suno — TTS baj raha ho to uske khatm hone ka intezaar
        // (host `waitForTtsThenRearm` se karta hai; yahan turant).
        rearm(cb)
    }

    /** Mic dobara chalao (TTS khatm hone ke baad). */
    fun rearm(cb: VoiceCallbacks? = null) {
        val callbacks = cb ?: this.callbacks ?: return
        if (!continuousActive) return
        playBeep(BEEP_START_HZ, 1)
        state = VoiceModeState.LISTENING
        recorder?.start(onSilenceStop = { onSilence() })
        callbacks.onStatus?.invoke("listening")
    }

    private fun haltLoop(stopPhraseText: String?, cb: VoiceCallbacks) {
        continuousActive = false
        noSpeechCount = 0
        recorder?.cancel()
        if (stopPhraseText != null) {
            if (cb.onStopPhrase != null) cb.onStopPhrase.invoke(stopPhraseText)
            else cb.onSilentLimit?.invoke()
        } else {
            cb.onSilentLimit?.invoke()
        }
        state = VoiceModeState.IDLE
        cb.onStatus?.invoke("idle")
    }

    private fun finishStop() {
        continuousStopping = false
        playBeep(BEEP_STOP_HZ, 2)
        state = VoiceModeState.IDLE
        callbacks?.onStatus?.invoke("idle")
    }

    /** Khaamoshi tally — asal `_tally_silence`. Returns true = seema paar. */
    fun tallySilence(spoke: Boolean, held: Boolean): Boolean {
        if (spoke) {
            noSpeechCount = 0
            return false
        }
        if (held) return false
        noSpeechCount += 1
        if (noSpeechCount >= noSpeechLimit) {
            noSpeechCount = 0
            return true
        }
        return false
    }

    /** Agent busy ya TTS baj raha ho to khaamoshi nahi gini jati. */
    fun activityHeld(): Boolean {
        if (ttsPlaying) return true
        return try {
            busyProbe?.invoke() == true
        } catch (e: Exception) {
            false
        }
    }

    /** WAV transcribe karo — hallucination/khaali chhant kar. */
    private suspend fun transcribeWav(wavPath: String): String? {
        return try {
            val text = transcriber.transcribe(wavPath)?.trim().orEmpty()
            if (text.isEmpty() || isWhisperHallucination(text)) null else text
        } catch (e: Exception) {
            null
        }
    }

    // ---- TTS (asal speak_text) ----

    /**
     * Jawaab bolo. Bolte waqt mic band (feedback loop rokne ke
     * liye); khatm hone ke baad mic wapas (continuous ho to).
     * Asal: pehle live capture cancel, phir bolo, phir 0.3s gap.
     */
    suspend fun speakText(text: String): Boolean {
        if (text.isBlank()) return false
        val wasRecording = continuousActive && recorder?.isRecording == true
        if (wasRecording) recorder?.cancel()
        ttsPlaying = true
        state = VoiceModeState.SPEAKING
        stopRequested = false
        val ok = try {
            speaker.speak(text) { stopRequested }
        } catch (e: Exception) {
            false
        } finally {
            ttsPlaying = false
        }
        if (wasRecording && continuousActive) {
            // 0.3s gap — speaker ki poonch mic me na aaye.
            try {
                kotlinx.coroutines.delay(300)
            } catch (e: Exception) {
            }
            rearm()
        } else if (state == VoiceModeState.SPEAKING) {
            state = if (continuousActive) VoiceModeState.LISTENING else VoiceModeState.IDLE
        }
        return ok
    }

    /** Bolna beech me roko (barge-in / stop). */
    fun stopSpeaking() {
        stopRequested = true
        speaker.stop()
        ttsPlaying = false
    }

    /** Voice mode poora band karo (asal `_disable_voice_mode`). */
    suspend fun disable() {
        stopSpeaking()
        cancelRecording()
        if (continuousActive) stopContinuous(forceTranscribe = false)
        state = VoiceModeState.OFF
    }

    private fun playBeep(frequencyHz: Int, count: Int) {
        if (!config.beepEnabled) return
        try {
            beeper?.beep(frequencyHz, count)
        } catch (e: Exception) {
        }
    }

    /**
     * Status text — asal `_show_voice_status` / `/voice status`:
     * mode, TTS, record key, stop hint.
     */
    fun statusText(ttsEnabled: Boolean): String {
        val mode = when (state) {
            VoiceModeState.OFF -> "off"
            VoiceModeState.RECORDING -> "recording"
            VoiceModeState.LISTENING -> "listening"
            VoiceModeState.TRANSCRIBING -> "transcribing"
            VoiceModeState.SPEAKING -> "speaking"
            VoiceModeState.IDLE -> "idle"
        }
        val key = formatVoiceRecordKey(config.recordKey)
        val stopHint = voiceStopHint(config.stopPhrases)
        return "Voice: $mode · TTS: ${if (ttsEnabled) "on" else "off"} · " +
            "record key: $key" + if (stopHint.isNotEmpty()) " · $stopHint" else ""
    }

    companion object {
        /** Beep: shuru — asal 880 Hz ek baar. */
        const val BEEP_START_HZ: Int = 880
        /** Beep: ruko — asal 660 Hz do baar. */
        const val BEEP_STOP_HZ: Int = 660
        /** TTS khatm hone ke baad mic se pehle gap — asal 0.3s. */
        const val TTS_REARM_GAP_MS: Long = 300
        /** TTS ka intezaar — asal 60s cap. */
        const val TTS_WAIT_TIMEOUT_MS: Long = 60_000
    }
}

/**
 * Record key normalize — asal `normalize_voice_record_key_for_prompt_toolkit`.
 * Galat/khaali/reserved/super-wali value -> default "c-b".
 * Terminal ka niyam hai (prompt_toolkit `c-x` / `a-x`); Android par
 * yeh sirf status me dikhane aur hardware keyboard shortcut ke liye
 * hai — touch par record button hi kaam karta hai.
 */
fun normalizeVoiceRecordKey(raw: Any?): String {
    if (raw !is String) return DEFAULT_VOICE_RECORD_KEY
    val parts = raw.trim().lowercase().split("+").map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.size != 2) return DEFAULT_VOICE_RECORD_KEY
    val modifier = VOICE_MOD_ALIASES[parts[0]] ?: return DEFAULT_VOICE_RECORD_KEY
    val keyToken = parts[1]
    if (keyToken.length == 1) {
        val reserved = modifier == "c-" && keyToken in VOICE_RESERVED_CHARS
        return if (reserved) DEFAULT_VOICE_RECORD_KEY else "$modifier$keyToken"
    }
    val named = VOICE_NAMED_KEYS[keyToken] ?: return DEFAULT_VOICE_RECORD_KEY
    return "$modifier$named"
}

/** Default record key — asal `_DEFAULT_PT_KEY = "c-b"` (Ctrl+B). */
const val DEFAULT_VOICE_RECORD_KEY: String = "c-b"

private val VOICE_MOD_ALIASES: Map<String, String> = mapOf(
    "ctrl" to "c-", "control" to "c-", "alt" to "a-", "option" to "a-", "opt" to "a-"
)

private val VOICE_NAMED_KEYS: Map<String, String> = mapOf(
    "space" to "space", "spc" to "space", "enter" to "enter", "return" to "enter",
    "ret" to "enter", "tab" to "tab", "escape" to "escape", "esc" to "escape",
    "backspace" to "backspace", "bs" to "backspace", "delete" to "delete", "del" to "delete"
)

/** Reserved chars — ctrl+c/d/l (interrupt/quit/clear) kabhi bind nahi hote. */
private val VOICE_RESERVED_CHARS: Set<String> = setOf("c", "d", "l")

/**
 * Status me dikhane wala record key — asal
 * `format_voice_record_key_for_status`: "Ctrl+B" / "Alt+Space".
 */
fun formatVoiceRecordKey(raw: Any?): String {
    val normalized = normalizeVoiceRecordKey(raw)
    val prefix = if (normalized.startsWith("a-")) "Alt+" else "Ctrl+"
    val key = normalized.substring(2)
    if (key.isEmpty()) return prefix
    return prefix + key[0].uppercaseChar() + key.substring(1)
}
