package com.hermes.agent.tools

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale

/**
 * `text_to_speech` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/tts_tool.py` (683 lines + `tts_*.py` family) —
 * text ko speech audio me badalna, lambi text ko provider-safe chunks
 * me baant kar (kabhi chupchaap kata nahi), phir file me dena
 * (Telegram par voice bubble jaisi delivery). Providers kai hain
 * (Edge, OpenAI, ElevenLabs, MiniMax, xAI, Piper, NeuTTS...).
 *
 * Android roop — built-in provider ke roop me phone ka apna
 * TextToSpeech engine:
 * - Engine: Android ka `TextToSpeech` (wahi jo `android_tts` tool
 *   bolne ke liye istemal karta hai) — `synthesizeToFile` se WAV
 *   file banti hai, `agent-files/audio/` me.
 * - Chunking asal jaisi: 4000 akshar se badi text jumlo ki seema par
 *   baanti jati hai (kabhi chupchaap kati nahi) — har chunk apni file.
 * - `speed` asal range me (0.25–4.0, default 1.0).
 * - `instructions` (voice-design guidance) local engine par lagu
 *   nahi hoti — natije me saaf likha jata hai (asal me bhi woh sirf
 *   un backends ko jati hai jo use samajhte hain).
 * - `provider` arg: sirf "android" (ya khaali) chalega. Cloud
 *   provider (OpenAI/ElevenLabs/Edge...) maange par saaf galti —
 *   woh §11 ke "TTS ke providers" wale alag hisse me baaki hain.
 * - `voice_compatible` hamesha false hai — local WAV file Telegram
 *   voice bubble nahi banti (asal ka matlab). File sunne ke liye
 *   `android_media` ka `play_audio` chalao, ya file kholo.
 * - Text ki safai halki hai (asal `prepare_spoken_text` jaisi soch):
 *   code fence, markdown nishan aur extra whitespace hataye jate
 *   hain — bolne layak saada text banta hai.
 */
class TextToSpeechTool(
    private val context: Context,
    private val fileRoot: File
) : ToolHandler {

    override val name: String = "text_to_speech"

    override val toolsets: Set<String> = setOf(Toolsets.TTS)

    override val description: String =
        "Convert text to speech audio and save it as a WAV file (returns the file path). " +
            "ANDROID FORM: uses the phone's built-in TextToSpeech engine — no cloud provider, " +
            "no voice choice; long text is split into ordered chunks (never silently cut) and " +
            "each chunk becomes its own file. 'instructions' (voice-design guidance) is accepted " +
            "but ignored by the local engine. To listen, play the file with android_media " +
            "play_audio. Cloud TTS providers (OpenAI, ElevenLabs, Edge) are a separate later part."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "text": {
              "type": "string",
              "description": "The text to convert to speech. Longer input is split into ordered chunks without silent truncation (4000 chars per chunk)."
            },
            "output_path": {
              "type": "string",
              "description": "Where to save the audio, inside the agent-files sandbox (default: audio/tts_<time>.wav). With several chunks, files get _part1, _part2 suffixes."
            },
            "speed": {
              "type": "number",
              "description": "Playback speed multiplier (0.25–4.0, default 1.0)."
            },
            "instructions": {
              "type": "string",
              "description": "Optional voice-design guidance (tone, emotion, pacing). Accepted but IGNORED by the local Android engine — only cloud backends use it."
            },
            "provider": {
              "type": "string",
              "description": "TTS provider. Only 'android' (the phone's built-in engine) is supported; any cloud provider name is refused with a clear error."
            }
          },
          "required": ["text"]
        }
    """.trimIndent()

    /** Ek hi engine poori app ke liye (baar-baar init mehenga hai). */
    private val ttsEngine: TtsFileEngine by lazy { TtsFileEngine(context.applicationContext) }

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val rawText = with(ToolJson) { args.string("text") }
        if (rawText.isNullOrBlank()) {
            return@withContext ToolJson.error("text_to_speech: 'text' chahiye — khaali text nahi bol sakte")
        }
        val provider = with(ToolJson) { args.string("provider") }
            ?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        if (provider != null && provider != "android") {
            return@withContext ToolJson.error(
                "text_to_speech: provider '$provider' abhi nahi hai — sirf phone ka built-in " +
                    "engine ('android') chalta hai. Cloud TTS providers (OpenAI, ElevenLabs, Edge) " +
                    "§11 me baaki hain"
            )
        }
        val speed = (with(ToolJson) { args.double("speed", 1.0) } ?: 1.0)
            .coerceIn(MIN_SPEED, MAX_SPEED)
        val instructions = with(ToolJson) { args.string("instructions") }
            ?.trim()?.takeIf { it.isNotBlank() }
        val text = prepareSpokenText(rawText)
        if (text.isBlank()) {
            return@withContext ToolJson.error(
                "text_to_speech: text safai ke baad khaali reh gaya — bolne layak text do"
            )
        }
        val chunks = splitIntoChunks(text, MAX_CHUNK_CHARS)
        // Output jagah — sandbox ke andar hi (default audio/tts_<time>.wav).
        val outputArg = with(ToolJson) { args.string("output_path") }
            ?.trim()?.takeIf { it.isNotBlank() }
        val baseFile = if (outputArg != null) {
            val resolved = FileSandbox.resolve(fileRoot, outputArg)
                ?: return@withContext ToolJson.error(
                    "text_to_speech: output_path sandbox ke bahar hai — sirf agent-files ke andar likha jata hai"
                )
            resolved
        } else {
            File(File(fileRoot, AUDIO_DIR_NAME), "tts_${System.currentTimeMillis()}.wav")
        }
        val audioDir = baseFile.parentFile ?: File(fileRoot, AUDIO_DIR_NAME)
        try {
            audioDir.mkdirs()
        } catch (ignored: Exception) {
        }
        val baseName = baseFile.nameWithoutExtension.takeIf { it.isNotBlank() } ?: "tts"
        val written = mutableListOf<File>()
        try {
            for ((index, chunk) in chunks.withIndex()) {
                val outFile = if (chunks.size == 1) {
                    ensureWavExtension(baseFile)
                } else {
                    File(audioDir, "${baseName}_part${index + 1}.wav")
                }
                val ok = ttsEngine.synthesizeToFile(chunk, outFile, speed.toFloat())
                    ?: return@withContext ToolJson.error(
                        "text_to_speech: TTS engine shuru nahi hua — phone me TTS data/voice jaanch lo"
                    )
                if (!ok) {
                    return@withContext ToolJson.error(
                        "text_to_speech: is bhasha ke liye TTS voice nahi mili — phone ki TTS settings jaanch lo"
                    )
                }
                if (!outFile.exists() || outFile.length() == 0L) {
                    return@withContext ToolJson.error(
                        "text_to_speech: audio file nahi bani (${outFile.name})"
                    )
                }
                written.add(outFile)
            }
        } catch (e: Exception) {
            // Adhoori files saaf karo — tooti file model ko na mile.
            written.forEach { try { it.delete() } catch (ignored: Exception) { } }
            return@withContext ToolJson.error(
                "text_to_speech fail: ${e.message ?: e::class.simpleName}"
            )
        }
        val relPaths = written.map { file ->
            file.relativeTo(fileRoot).path.replace(File.separatorChar, '/')
        }
        ToolJson.ok {
            put("file_path", relPaths.first())
            put("file_paths", buildJsonArray { relPaths.forEach { add(it) } })
            put("provider", "android")
            put("voice_compatible", false)
            put("chunk_count", chunks.size)
            put("chars", text.length)
            val note = buildString {
                append("WAV file save hui hai — sunne ke liye android_media play_audio chalao. ")
                if (chunks.size > 1) {
                    append("${chunks.size} chunks me baanti gayi (4000 chars cap, kram me suno). ")
                }
                if (instructions != null) {
                    append("instructions di gayi thi, par local engine use lagu nahi karta. ")
                }
            }.trim()
            put("note", note)
        }
    }

    /** .wav na ho toh extension lagao (engine WAV likhta hai). */
    private fun ensureWavExtension(file: File): File {
        return if (file.name.lowercase().endsWith(".wav")) file
        else File(file.parentFile, file.nameWithoutExtension + ".wav")
    }

    /**
     * Bolne layak saada text — asal `prepare_spoken_text` ki halki
     * soch: code fence, markdown nishan, extra whitespace saaf.
     */
    private fun prepareSpokenText(raw: String): String {
        var text = raw
        // Code fence wale hisse hataye (bolne layak nahi).
        text = text.replace(Regex("```.*?```", RegexOption.DOT_MATCHES_ALL), " ")
        // Markdown nishan hataye (heading, bold, italic, link text rakho).
        text = text.replace(Regex("""[#*_`>~]"""), "")
        text = text.replace(Regex("""\[([^\]]+)\]\([^)]+\)"""), "$1")
        // Think-block jaisi band cheezein hataye.
        text = text.replace(Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL), " ")
        return text.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Text ko jumlo ki seema par chunks me baanto (asal ki tarah —
     * kabhi chupchaap kata nahi). Ek jumla hi cap se bada ho toh use
     * seedha kaato.
     */
    private fun splitIntoChunks(text: String, maxChars: Int): List<String> {
        val sentences = text.split(Regex("(?<=[.!?।\n])\\s+"))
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
                // Lamba jumla — seedha kaato.
                flush()
                var start = 0
                while (start < sentence.length) {
                    val end = minOf(start + maxChars, sentence.length)
                    chunks.add(sentence.substring(start, end))
                    start = end
                }
                continue
            }
            if (current.isNotEmpty() && current.length + 1 + sentence.length > maxChars) {
                flush()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(sentence)
        }
        flush()
        return chunks.ifEmpty { listOf(text.take(maxChars)) }
    }

    /**
     * TextToSpeech ka file-wala wrapper — init async hota hai, isliye
     * latch; har chunk par UtteranceProgressListener se poora hone ka
     * intezaar (asal ke chunk-wise synthesis jaisa).
     */
    private class TtsFileEngine(appContext: Context) {
        private val ready = CompletableDeferred<Boolean>()
        private val tts = TextToSpeech(appContext) { status ->
            ready.complete(status == TextToSpeech.SUCCESS)
        }

        /**
         * Ek chunk ko file me likho.
         * `true` = file bani, `false` = bhasha/voice nahi mili,
         * `null` = engine hi nahi utha / timeout.
         */
        suspend fun synthesizeToFile(text: String, file: File, rate: Float): Boolean? {
            val started = withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) { ready.await() } ?: return null
            if (!started) return null
            val langResult = tts.setLanguage(Locale.getDefault())
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return false
            }
            tts.setSpeechRate(rate)
            tts.setPitch(1.0f)
            val done = CompletableDeferred<Boolean>()
            val utteranceId = "hermes_tts_${System.nanoTime()}"
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    done.complete(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    done.complete(false)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    done.complete(false)
                }
            })
            val result = tts.synthesizeToFile(text, Bundle(), file, utteranceId)
            if (result != TextToSpeech.SUCCESS) return false
            return withTimeoutOrNull(SYNTH_TIMEOUT_MS) { done.await() }
        }

        companion object {
            private const val TTS_INIT_TIMEOUT_MS = 8_000L
            /** Ek chunk ke liye zyada se zyada intezaar (4000 chars). */
            private const val SYNTH_TIMEOUT_MS = 120_000L
        }
    }

    companion object {
        /** Audio files ka folder (sandbox ke andar). */
        const val AUDIO_DIR_NAME: String = "audio"

        /** Ek chunk ki seema — OpenAI cap (4096) ke aas-paas. */
        const val MAX_CHUNK_CHARS: Int = 4000

        /** Speed range — asal (0.25–4.0). */
        const val MIN_SPEED: Double = 0.25
        const val MAX_SPEED: Double = 4.0
    }
}
