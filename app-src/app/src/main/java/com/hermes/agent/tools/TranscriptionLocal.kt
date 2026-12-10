package com.hermes.agent.tools

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * On-device (local) speech-to-text — PARITY_LIST §6, transcription
 * family ka local hissa.
 *
 * Asal roop: `tools/transcription_local.py` (faster-whisper +
 * local whisper CLI) aur `tools/transcription_whisper_cpp.py`
 * (managed whisper.cpp binary + ggml model, pehle istemal par
 * SHA-jaanch ke saath download). Natija envelope wahi hai:
 * success / transcript / provider / error.
 *
 * Android roop — imaandari se:
 * - faster-whisper (Python + ctranslate2) Android par chal hi
 *   nahi sakta; whisper.cpp ka binary app ke saath BUNDLED NAHI
 *   hai. Isliye local file-transcription ek seam hai
 *   ([LocalSttEngine]): [WhisperCppSttEngine] asal command wale
 *   raaste ko tab chalata hai jab binary + ggml model app ke
 *   files dir me rakhe hon; na hon to saaf "unavailable" galti —
 *   chup chaap cloud par nahi girta (asal bhi nahi girta).
 * - Phone par asal on-device STT Android ka apna
 *   [SpeechRecognizer] hai — [OnDeviceSpeechRecognizer] wahi
 *   seam hai: live mic se partial + final text, koi network
 *   zaroori nahi (device ke recognizer par nirbhar), koi key
 *   nahi. Yeh file nahi padh sakta — live bolna hi iska roop hai,
 *   bilkul waise hi jaise asal local path gateway ke voice
 *   messages ke liye tha.
 */

/** Local whisper model catalog — asal `STT_MODEL_CATALOG` ki local pankti (default pehle). */
val LOCAL_STT_MODELS: List<String> = listOf("base", "tiny", "small", "medium", "large-v3", "turbo")

/** Asal `DEFAULT_LOCAL_MODEL` — sirf normalize ke fallback ke liye (cloud default nahi). */
const val DEFAULT_LOCAL_STT_MODEL: String = "base"

/** Cloud-only model naam — local par aayein to asal fallback `base` par girta hai. */
private val CLOUD_ONLY_STT_MODELS: Set<String> = setOf(
    // OpenAI catalog
    "whisper-1", "gpt-4o-mini-transcribe", "gpt-4o-transcribe", "gpt-transcribe",
    // Groq catalog + retired
    "whisper-large-v3-turbo", "whisper-large-v3", "distil-whisper-large-v3-en"
)

/** Cheeni bhasha ke naam-roop — asal `_LOCAL_LANGUAGE_ALIASES`. */
private val LOCAL_LANGUAGE_ALIASES: Map<String, String> = mapOf(
    "繁體中文" to "zh",
    "繁体中文" to "zh",
    "简体中文" to "zh",
    "簡體中文" to "zh"
)

/** Teen-akshar wale manya whisper codes — asal `_THREE_LETTER_WHISPER_CODES`. */
private val THREE_LETTER_WHISPER_CODES: Set<String> = setOf("haw", "yue")

/**
 * Sahi faster-whisper model size do — asal `_normalize_local_model`:
 * khaali ya cloud-only naam par default `base` (asal chetaavni ke
 * saath girta hai; yahan chup chaap wahi fallback).
 */
fun normalizeLocalSttModel(model: String?): String {
    if (model.isNullOrBlank()) return DEFAULT_LOCAL_STT_MODEL
    if (model in CLOUD_ONLY_STT_MODELS) return DEFAULT_LOCAL_STT_MODEL
    return model
}

/**
 * Whisper language code saaf karo — asal
 * `_normalize_local_stt_language`: code jaisa na ho (ya supported
 * soochi me na ho) to null, taaki caller surakshit fallback le.
 * "en-US" se "en", cheeni naam-roopo se "zh".
 */
fun normalizeLocalSttLanguage(language: String?, supportedLanguages: Collection<String>? = null): String? {
    if (language.isNullOrBlank()) return null
    val raw = language.trim()
    val folded = raw.lowercase().replace('_', '-')
    val candidate = LOCAL_LANGUAGE_ALIASES[raw] ?: folded.split("-", limit = 2)[0]
    val shapeOk = candidate.length == 2 || candidate in THREE_LETTER_WHISPER_CODES
    if (!shapeOk || !candidate.all { it in 'a'..'z' }) return null
    if (supportedLanguages != null) {
        val supported = supportedLanguages.map { it.lowercase() }.toSet()
        if (candidate !in supported) return null
    }
    return candidate
}

/**
 * Local file-transcription ka seam. Natija hamesha [SttResult]
 * envelope me; engine na ho to `isAvailable()` false aur
 * `transcribe` saaf unavailable galti deta hai.
 */
interface LocalSttEngine {
    fun isAvailable(): Boolean
    suspend fun transcribe(audioFile: File, model: String?, language: String?, prompt: String?): SttResult
}

/**
 * whisper.cpp wala asal `local_command` raasta — binary + model
 * app ke files dir me hon tabhi chalta hai.
 *
 * Asal command (managed whisper.cpp): binary `-m` model `-f`
 * input `-l` language `-t 4 -bs 5 -bo 5 -ng -nt -otxt -of`
 * outDir/transcript `--vad -vm` vadModel `-vsd 500`; samay seema
 * 300s; natija `.txt` file se padha jata hai. Model sirf `base`
 * manya hai (asal `ensure_whisper_cpp_models` bhi yahi kehta
 * hai). Audio ko asal 16 kHz WAV me badalta hai (ffmpeg se) —
 * Android par woh badlav nahi hai, isliye sirf WAV input chalega,
 * baaki par saaf galti.
 *
 * Binary/model app ke saath bundled NAHI hain — yahi is item ki
 * asal seema hai, isliye default haal me `isAvailable()` false
 * rahega aur galti saaf kahegi ki kya ghata hai.
 */
class WhisperCppSttEngine(
    private val binaryFile: File?,
    private val modelDir: File?
) : LocalSttEngine {

    override fun isAvailable(): Boolean =
        binaryFile?.isFile == true && modelFile(DEFAULT_LOCAL_STT_MODEL)?.isFile == true

    private fun modelFile(model: String): File? =
        modelDir?.let { File(it, "ggml-$model.bin") }

    private fun vadModelFile(): File? = modelDir?.let { File(it, "ggml-silero-v6.2.0.bin") }

    /** Na milne wali cheez ka saaf naam — chup chaap nakami kabhi nahi. */
    fun unavailableReason(): String {
        val binary = binaryFile
        if (binary == null || !binary.isFile) {
            return "whisper.cpp binary nahi mila — binary app ke saath bundled nahi hai " +
                "(asal local_command raaste ko HERMES_LOCAL_STT_COMMAND ya whisper binary chahiye tha)"
        }
        val model = modelFile(DEFAULT_LOCAL_STT_MODEL)
        if (model == null || !model.isFile) {
            return "whisper.cpp model (ggml-base.bin) nahi mila — model app ke saath bundled nahi hai"
        }
        return ""
    }

    override suspend fun transcribe(
        audioFile: File,
        model: String?,
        language: String?,
        prompt: String?
    ): SttResult = withContext(Dispatchers.IO) {
        val provider = "local_command"
        if (!isAvailable()) {
            return@withContext SttResult.error(unavailableReason(), provider)
        }
        val normalizedModel = normalizeLocalSttModel(model)
        if (normalizedModel != DEFAULT_LOCAL_STT_MODEL) {
            return@withContext SttResult.error(
                "whisper.cpp abhi sirf stt.local.model: base samarthan karta hai; manga gaya '$normalizedModel'",
                provider
            )
        }
        if (audioFile.extension.lowercase() != "wav") {
            return@withContext SttResult.error(
                "Local whisper ke liye WAV chahiye — asal raasta audio ko 16 kHz WAV me badalta tha, " +
                    "Android par woh converter (ffmpeg) nahi hai",
                provider
            )
        }
        // Prompt local_command par lagu nahi — asal bhi use chhod deta hai.
        val lang = normalizeLocalSttLanguage(language) ?: "en"
        val modelPath = modelFile(normalizedModel)!!.absolutePath
        val vadPath = vadModelFile()?.takeIf { it.isFile }?.absolutePath
        val outDir = createTempDir(prefix = "hermes-local-stt-")
        try {
            val command = mutableListOf(
                binaryFile!!.absolutePath,
                "-m", modelPath,
                "-f", audioFile.absolutePath,
                "-l", lang,
                "-t", "4", "-bs", "5", "-bo", "5",
                "-ng", "-nt",
                "-otxt", "-of", File(outDir, "transcript").absolutePath
            )
            if (vadPath != null) {
                command.addAll(listOf("--vad", "-vm", vadPath, "-vsd", "500"))
            }
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext SttResult.error("Local STT command samay par khatm nahi hua (300s)", provider)
            }
            val txtFiles = outDir.listFiles { f -> f.extension == "txt" }?.sortedBy { it.name }.orEmpty()
            if (txtFiles.isEmpty()) {
                val output = try {
                    process.inputStream.bufferedReader().readText().trim().take(500)
                } catch (e: Exception) {
                    ""
                }
                val detail = if (output.isNotEmpty()) ": $output" else ""
                return@withContext SttResult.error(
                    "Local STT command khatm hua par .txt transcript nahi bani$detail", provider
                )
            }
            val text = txtFiles[0].readText(Charsets.UTF_8).trimStart('\uFEFF').trim()
            SttResult.ok(text, provider)
        } catch (e: Exception) {
            SttResult.error("Local transcription fail: ${e.message ?: e::class.simpleName}", provider)
        } finally {
            outDir.deleteRecursively()
        }
    }

    companion object {
        /** Asal local command ki samay seema — 300 second. */
        const val PROCESS_TIMEOUT_SECONDS: Long = 300L

        /**
         * App ke files dir se aam jagah khojo: `whisper.cpp`
         * naam ke folder me binary (`whisper-cli` ya `main`) aur
         * models. Kuch na mile to engine unavailable rahega.
         */
        fun fromFilesDir(filesDir: File): WhisperCppSttEngine {
            val root = File(filesDir, "whisper.cpp")
            val binary = listOf("whisper-cli", "main", "whisper")
                .map { File(root, it) }
                .firstOrNull { it.isFile }
            val models = File(root, "models").takeIf { it.isDirectory } ?: root
            return WhisperCppSttEngine(binary, models)
        }
    }
}

/**
 * Android ka apna on-device SpeechRecognizer — local STT ka
 * jeeta-jagta Android roop. Live mic se sunta hai: partial text
 * `onPartial` se, aakhri natija [SttResult] envelope me
 * (provider "local"). Koi key nahi, koi model arg nahi; bhasha
 * device ke recognizer par chhodi jati hai jab `language` na do.
 *
 * Seema imaandari se: yeh FILE nahi padh sakta — Android ka
 * recognizer sirf live mic sunta hai. File wale local raaste ke
 * liye [WhisperCppSttEngine] seam hai. Recognizer main thread par
 * banta hai (Android ki shart); saari calls main looper par
 * bheji jati hain.
 */
class OnDeviceSpeechRecognizer(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var recognizer: SpeechRecognizer? = null

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    /**
     * Sunna shuru karo. `onResult` ek hi baar aayega (safal ya
     * galti envelope ke saath). Pehle se chal raha session ho to
     * woh band karke naya banta hai.
     */
    fun start(
        language: String?,
        onPartial: (String) -> Unit,
        onResult: (SttResult) -> Unit
    ) {
        mainHandler.post {
            destroyInternal()
            if (!isAvailable()) {
                onResult(SttResult.error("Is device par on-device speech recognition uplabdh nahi hai", "local"))
                return@post
            }
            val rec = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = rec
            var delivered = false
            fun deliver(result: SttResult) {
                if (delivered) return
                delivered = true
                onResult(result)
            }
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = bestText(partialResults)
                    if (!text.isNullOrBlank()) onPartial(text.trim())
                }

                override fun onResults(results: Bundle?) {
                    val text = bestText(results)?.trim().orEmpty()
                    if (text.isEmpty()) {
                        deliver(SttResult.error("Kuch suna nahi gaya (koi match nahi)", "local"))
                    } else {
                        deliver(SttResult.ok(text, "local"))
                    }
                }

                override fun onError(error: Int) {
                    deliver(SttResult.error(errorMessage(error), "local"))
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                val lang = normalizeLocalSttLanguage(language) ?: language?.trim()?.takeIf { it.isNotEmpty() }
                if (lang != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            }
            try {
                rec.startListening(intent)
            } catch (e: Exception) {
                deliver(SttResult.error("Speech recognizer shuru nahi hua: ${e.message ?: e::class.simpleName}", "local"))
            }
        }
    }

    /** Sunna roko — recognizer aakhri natija dega. */
    fun stop() {
        mainHandler.post {
            try {
                recognizer?.stopListening()
            } catch (e: Exception) {
                // Band hote hue ki galti matlab nahi rakhti.
            }
        }
    }

    /** Session radd karo — koi natija nahi aayega. */
    fun cancel() {
        mainHandler.post {
            try {
                recognizer?.cancel()
            } catch (e: Exception) {
                // Band hote hue ki galti matlab nahi rakhti.
            }
        }
    }

    /** Recognizer hamesha ke liye band karo. */
    fun destroy() {
        mainHandler.post { destroyInternal() }
    }

    private fun destroyInternal() {
        try {
            recognizer?.destroy()
        } catch (e: Exception) {
            // Band hote hue ki galti matlab nahi rakhti.
        }
        recognizer = null
    }

    private fun bestText(bundle: Bundle?): String? {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return null
        return list.firstOrNull()
    }

    private fun errorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> "Kuch suna nahi gaya (koi match nahi)"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Bolna samay par shuru nahi hua (speech timeout)"
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording me galti"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Mic ki anumati nahi hai (RECORD_AUDIO permission chahiye)"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Recognizer ko network nahi mila"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer abhi vyast hai"
        SpeechRecognizer.ERROR_CLIENT -> "Recognizer client galti"
        SpeechRecognizer.ERROR_SERVER -> "Recognizer server galti"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Recognizer par bahut zyada maang hai"
        else -> "Speech recognizer galti ($error)"
    }
}
