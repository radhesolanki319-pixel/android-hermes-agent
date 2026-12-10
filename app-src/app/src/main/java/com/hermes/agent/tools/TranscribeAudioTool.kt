package com.hermes.agent.tools

import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.OpenAiClientException
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import java.io.File

/**
 * `transcribe_audio` tool — PARITY_LIST §6a (transcription family,
 * cloud rasta).
 *
 * Asal roop: `tools/transcription_tools.py` (603 lines +
 * `transcription_*.py` ki poori family) — `transcribe_audio(path)`
 * audio file ko text me badalta hai. Provider kai hain: local
 * faster-whisper, whisper.cpp, command providers, aur cloud
 * (OpenAI, Groq, Mistral, DeepInfra, ElevenLabs, xAI). Asal me yeh
 * model tool ke roop me registered nahi hai — voice mode / gateway
 * ka helper hai; native app me ise model tool banaya gaya hai taaki
 * model audio files ko padh sake.
 *
 * Android roop — sirf CLOUD rasta:
 * - Chune hue provider (ya `provider` arg) ke OpenAI-compatible
 *   `/audio/transcriptions` endpoint par multipart upload — model
 *   arg se (jaise `whisper-1`). **Koi default model nahi** — model
 *   dena hi padega (standing rule).
 * - Key sirf Settings/Keystore se (FreellmQueryTool jaisa); key na
 *   ho toh tool model ko dikhega hi nahi (`isAvailable`).
 * - File sirf sandbox ke andar (`agent-files/...` — jaise TTS se
 *   bani audio, ya camera/recording se aayi file); 25 MB cap
 *   (OpenAI upload seema; asal me bhi provider-scoped cap hai).
 *   Local raaste par upload cap nahi lagta (asal me bhi local
 *   provider cap se mukt hai).
 * - `provider="local"`: [LocalSttEngine] seam laga ho aur
 *   uplabdh ho (whisper.cpp binary + model rakhe hon) to file
 *   on-device transcribe hoti hai; warna saaf galti — binary
 *   app ke saath bundled nahi hai, aur chup chaap cloud par
 *   nahi gira jata. Live streaming is file tool me nahi hai —
 *   woh `TranscriptionStreaming.kt` me hai (voice surfaces ke
 *   liye); yahan poori file ek baar me jati hai.
 */
class TranscribeAudioTool(
    private val openAiClient: OpenAiClient,
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore,
    private val fileRoot: File,
    private val localEngine: LocalSttEngine? = null
) : ToolHandler {

    override val name: String = "transcribe_audio"

    override val toolsets: Set<String> = setOf(Toolsets.TRANSCRIPTION)

    override val description: String =
        "Transcribe an audio file to text using the selected provider's speech-to-text " +
            "model (OpenAI-compatible /audio/transcriptions). The audio file must be inside " +
            "the agent-files sandbox (max 25 MB). 'model' is required (e.g. 'whisper-1') — " +
            "there is no default model. provider='local' transcribes on-device only when a " +
            "whisper.cpp binary + model have been placed in the app files; no binary is " +
            "bundled, so 'local' otherwise fails with a clear unavailable error."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "file_path": {
              "type": "string",
              "description": "Audio file path inside the agent-files sandbox (e.g. 'audio/tts_....wav'). Max 25 MB."
            },
            "model": {
              "type": "string",
              "description": "Speech-to-text model ID (required, e.g. 'whisper-1'). No default — the model must be given."
            },
            "language": {
              "type": "string",
              "description": "Optional ISO language code of the audio (e.g. 'hi', 'en'). Helps accuracy; omit to auto-detect."
            },
            "provider": {
              "type": "string",
              "description": "Optional provider id to use instead of the Settings-selected provider. 'local' is refused (no on-device whisper on Android)."
            }
          },
          "required": ["file_path", "model"]
        }
    """.trimIndent()

    /**
     * Asal `check_fn` wala niyam: chune hue provider ki key lagi ho
     * tabhi tool dikhe — bina key ke model ise bula hi nahi sakta.
     */
    override fun isAvailable(): Boolean {
        val selectedId = providerConfigStore.getSelectedProviderId() ?: return false
        return providerKeyStore.hasApiKey(selectedId)
    }

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val filePath = with(ToolJson) { args.string("file_path") }
            ?: return@withContext ToolJson.error("transcribe_audio: 'file_path' chahiye")
        val model = with(ToolJson) { args.string("model") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: return@withContext ToolJson.error(
                "transcribe_audio: 'model' chahiye — jaise 'whisper-1'; koi default model set nahi hai"
            )
        val language = with(ToolJson) { args.string("language") }
            ?.trim()?.takeIf { it.isNotBlank() }
        val providerArg = with(ToolJson) { args.string("provider") }
            ?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        if (providerArg == "local") {
            val engine = localEngine
            if (engine == null || !engine.isAvailable()) {
                val reason = (engine as? WhisperCppSttEngine)?.unavailableReason()
                    ?: "faster-whisper / whisper.cpp ke liye koi on-device binary nahi hai"
                return@withContext ToolJson.error(
                    "transcribe_audio: local transcription uplabdh nahi hai — $reason. " +
                        "Cloud model do (provider + model, jaise whisper-1)"
                )
            }
            val localFile = FileSandbox.resolve(fileRoot, filePath)
                ?: return@withContext ToolJson.error(
                    "transcribe_audio: file sandbox ke bahar hai — sirf agent-files ke andar ki file chalegi"
                )
            if (!localFile.exists() || !localFile.isFile) {
                return@withContext ToolJson.error(
                    "transcribe_audio: file '$filePath' nahi mili"
                )
            }
            val localStartedMs = System.currentTimeMillis()
            val localResult = engine.transcribe(localFile, model, language, prompt = null)
            if (!localResult.success) {
                return@withContext ToolJson.error(
                    "transcribe_audio fail (local): ${localResult.error ?: "anjaan galti"}"
                )
            }
            val localText = localResult.transcript.trim()
            if (localText.isBlank()) {
                return@withContext ToolJson.error(
                    "transcribe_audio: local engine ne khaali text diya"
                )
            }
            return@withContext ToolJson.ok {
                put("text", localText)
                put("model", normalizeLocalSttModel(model))
                put("provider", localResult.provider)
                put("file", filePath)
                put("latency_ms", System.currentTimeMillis() - localStartedMs)
            }
        }
        val providerId = providerArg ?: providerConfigStore.getSelectedProviderId()
            ?: return@withContext ToolJson.error(
                "transcribe_audio: Settings me koi provider chuna nahi hai — pehle Settings " +
                    "me provider/key lagao, ya 'provider' arg do"
            )
        val profile = ProviderRegistry.find(providerId)
            ?: return@withContext ToolJson.error(
                "transcribe_audio: provider '$providerId' nahi mila"
            )
        val apiKey = providerKeyStore.getApiKey(profile.id)
            ?: return@withContext ToolJson.error(
                "transcribe_audio: provider '${profile.id}' ki key Settings me nahi lagi — " +
                    "Settings me key lagao, phir dobara bulao"
            )
        val baseUrl = providerConfigStore.resolveBaseUrl(profile)
        val audioFile = FileSandbox.resolve(fileRoot, filePath)
            ?: return@withContext ToolJson.error(
                "transcribe_audio: file sandbox ke bahar hai — sirf agent-files ke andar ki file chalegi"
            )
        if (!audioFile.exists() || !audioFile.isFile) {
            return@withContext ToolJson.error(
                "transcribe_audio: file '$filePath' nahi mili"
            )
        }
        if (audioFile.length() > MAX_FILE_BYTES) {
            return@withContext ToolJson.error(
                "transcribe_audio: file bahut badi hai (${audioFile.length() / (1024 * 1024)} MB, " +
                    "max 25 MB) — chhota tukda do"
            )
        }
        val ext = audioFile.extension.lowercase()
        if (ext !in SUPPORTED_EXTENSIONS) {
            return@withContext ToolJson.error(
                "transcribe_audio: '.$ext' audio format nahi chalega — chalne wale: " +
                    SUPPORTED_EXTENSIONS.sorted().joinToString(", ")
            )
        }
        val startedMs = System.currentTimeMillis()
        val result = try {
            openAiClient.audioTranscription(
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                audioFile = audioFile,
                language = language
            )
        } catch (e: OpenAiClientException) {
            return@withContext ToolJson.error(
                "transcribe_audio fail (HTTP ${e.statusCode}): ${e.message ?: "anjaan galti"}"
            )
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "transcribe_audio fail: ${e.message ?: e::class.simpleName}"
            )
        }
        val text = result.text?.trim().orEmpty()
        if (text.isBlank()) {
            return@withContext ToolJson.error(
                "transcribe_audio: server ne khaali text diya (model '$model', provider '${profile.id}')"
            )
        }
        ToolJson.ok {
            put("text", text)
            put("model", model)
            put("provider", profile.id)
            result.language?.let { put("language", it) }
            result.duration?.let { put("duration_seconds", it) }
            put("file", filePath)
            put("latency_ms", System.currentTimeMillis() - startedMs)
        }
    }

    companion object {
        /** Upload seema — OpenAI standard (25 MB). */
        const val MAX_FILE_BYTES: Long = 25L * 1024L * 1024L

        /** OpenAI-compatible transcription formats. */
        val SUPPORTED_EXTENSIONS: Set<String> = setOf(
            "flac", "m4a", "mp3", "mp4", "mpeg", "mpga", "oga", "ogg", "wav", "webm"
        )
    }
}
