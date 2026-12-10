package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Live (streaming) speech-to-text — PARITY_LIST §6, transcription
 * family ka streaming hissa.
 *
 * Asal roop: `tools/transcription_streaming.py` (543 lines). Har
 * caller 16 kHz mono s16le PCM deta hai (kisi bhi tukde ke size me),
 * bolte waqt partial text `onPartial` se milta hai, aur aakhir me
 * `finalize()` wahi standard envelope deta hai jo file wale raste
 * ka hai: success / transcript / provider / error. Streaming
 * opt-in hai (`stt.streaming: true`); session na khule ya fail ho
 * to caller file wale raste par girta hai — asal vyavhaar bhi yahi
 * hai.
 *
 * Android roop: teeno asal wires OkHttp WebSocket par —
 * - `openai`: Realtime transcription session. Endpoint ko kam se
 *   kam 24 kHz chahiye, isliye PCM yahan 16k se 24k resample hota
 *   hai (asal bhi yahi karta hai).
 * - `xai`: `wss` STT socket, `interim_results=true`; audio binary
 *   frames me, `transcript.created` se pehle ke tukde backlog me.
 * - `elevenlabs`: realtime Scribe socket, JSON chunks, VAD commit.
 *
 * Key sirf Settings/Keystore se (ProviderKeyStore); provider
 * Settings se chuna hua ya arg se; model koi default nahi —
 * factory model ke bina session nahi kholti (elevenlabs wire ka
 * model wire se bandha hai, asal ki tarah `scribe_v2_realtime`).
 * Socket ka transport ek seam hai taaki fixtures nakli transport
 * se poori wire jaanch saken (koi asli network nahi).
 */

/** STT ka standard natija envelope — asal `_ok_result` / `_error_result`. */
data class SttResult(
    val success: Boolean,
    val transcript: String,
    val provider: String,
    val error: String? = null
) {
    companion object {
        fun ok(transcript: String, provider: String): SttResult =
            SttResult(success = true, transcript = transcript, provider = provider)

        fun error(message: String, provider: String): SttResult =
            SttResult(success = false, transcript = "", provider = provider, error = message)
    }
}

/** Har caller jis rate par PCM deta hai — asal `INPUT_RATE`. */
const val STT_INPUT_RATE: Int = 16000

/** Finalize ka default intezaar — asal `_FINALIZE_TIMEOUT_S` (20s). */
const val STT_FINALIZE_TIMEOUT_MS: Long = 20_000L

/** Socket khulne ka intezaar — asal `_CONNECT_TIMEOUT_S` (10s). */
const val STT_CONNECT_TIMEOUT_SECONDS: Long = 10L

/** OpenAI realtime wire ka bandha model — asal `DEFAULT_OPENAI_STREAMING_MODEL`. */
const val OPENAI_STREAMING_MODEL_LIVE: String = "gpt-live-transcribe"

/** ElevenLabs realtime wire ka bandha model — asal `ELEVENLABS_REALTIME_MODEL`. */
const val ELEVENLABS_REALTIME_MODEL: String = "scribe_v2_realtime"

/**
 * Stateful s16le mono rate converter — asal `Resampler` ka port:
 * integer downsampling par box-average, baaki par linear
 * interpolation; tukdo ke beech carry + fractional position
 * bacha rehta hai taaki kata hua PCM bhi sahi bane.
 */
class PcmResampler(private val srcRate: Int, private val dstRate: Int) {
    private var pos: Double = 0.0
    private var carry: ShortArray = ShortArray(0)

    operator fun invoke(pcm: ByteArray): ByteArray {
        if (srcRate == dstRate || pcm.isEmpty()) return pcm
        val sampleCount = pcm.size / 2
        val samples = ShortArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            samples[i] = ((hi shl 8) or lo).toShort()
        }
        val out: ShortArray
        if (srcRate % dstRate == 0) {
            val step = srcRate / dstRate
            val data = carry + samples
            val usable = data.size - data.size % step
            out = ShortArray(usable / step)
            for (i in out.indices) {
                var sum = 0
                for (j in 0 until step) sum += data[i * step + j]
                out[i] = Math.floorDiv(sum, step).toShort()
            }
            carry = data.copyOfRange(usable, data.size)
        } else {
            val data = carry + samples
            val ratio = srcRate.toDouble() / dstRate.toDouble()
            val buf = ArrayList<Short>()
            var p = pos
            val last = data.size - 1
            while (p < last) {
                val i = p.toInt()
                val frac = p - i
                buf.add((data[i] + (data[i + 1] - data[i]) * frac).toInt().toShort())
                p += ratio
            }
            val keep = p.toInt()
            carry = if (keep <= data.size) data.copyOfRange(keep, data.size) else ShortArray(0)
            pos = p - keep
            out = ShortArray(buf.size) { buf[it] }
        }
        val bytes = ByteArray(out.size * 2)
        for (i in out.indices) {
            val v = out[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }
}

/** Ek khula hua STT socket — transport seam ka handle. */
interface SttSocket {
    fun sendText(text: String)
    fun sendBytes(bytes: ByteArray)
    fun close(code: Int = 1000, reason: String = "")
}

/** Socket ki ghatnayein session tak pahunchane wala seam. */
interface SttSocketListener {
    fun onOpen(socket: SttSocket)
    fun onText(socket: SttSocket, text: String)
    fun onFailure(socket: SttSocket?, message: String)
    fun onClosed(socket: SttSocket)
}

/** Socket kholne wala — asal me OkHttp, fixtures me nakli. */
interface SttSocketTransport {
    fun connect(url: String, headers: Map<String, String>, listener: SttSocketListener): SttSocket
}

/** OkHttp par asal transport — connect timeout asal ke 10s jaisa. */
class OkHttpSttSocketTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(STT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
) : SttSocketTransport {

    override fun connect(url: String, headers: Map<String, String>, listener: SttSocketListener): SttSocket {
        val requestBuilder = Request.Builder().url(url)
        for ((name, value) in headers) requestBuilder.header(name, value)
        val socket = OkHttpSttSocket()
        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket.attach(webSocket)
                listener.onOpen(socket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                listener.onText(socket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                // Asal wire binary frames ko nazarandaaz karta hai.
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onFailure(socket, t.message ?: t::class.simpleName ?: "socket failure")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed(socket)
            }
        }
        socket.attach(client.newWebSocket(requestBuilder.build(), wsListener))
        return socket
    }

    private class OkHttpSttSocket : SttSocket {
        @Volatile
        private var ws: WebSocket? = null

        fun attach(webSocket: WebSocket) {
            ws = webSocket
        }

        override fun sendText(text: String) {
            ws?.send(text)
        }

        override fun sendBytes(bytes: ByteArray) {
            ws?.send(bytes.toByteString())
        }

        override fun close(code: Int, reason: String) {
            ws?.close(code, reason)
        }
    }
}

/**
 * Ek live STT session — asal `StreamingSession` ka Android roop.
 * Thread-safe `pushAudio`; session ek hi baar kaam ka hai.
 * Audio queue yahan sambhalti hai: socket khulne / wire ready
 * hone se pehle ke tukde backlog me rehte hain, asal ki tarah.
 */
abstract class StreamingSttSession(
    protected val transport: SttSocketTransport,
    private val onPartial: ((String) -> Unit)? = null
) {
    abstract val provider: String

    protected abstract val url: String
    protected abstract val headers: Map<String, String>

    private val lock = Any()
    private val pending = ArrayDeque<ByteArray>()
    private val backlog = mutableListOf<ByteArray>()
    private var socket: SttSocket? = null
    private var opened = false
    private var ending = false
    private var endSent = false
    private var done = false
    private var cancelled = false
    private var partialText: String = ""
    private var inputResampler: PcmResampler? = null
    private val resultDeferred = CompletableDeferred<SttResult>()

    private val listener = object : SttSocketListener {
        override fun onOpen(socket: SttSocket) {
            synchronized(lock) {
                opened = true
                wireOpen(socket)
            }
            drain()
        }

        override fun onText(socket: SttSocket, text: String) {
            val event = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                return
            }
            val result = synchronized(lock) { wireEvent(event) }
            flushBacklogIfReady()
            if (result != null) finish(result)
        }

        override fun onFailure(socket: SttSocket?, message: String) {
            finish(errorResult("live transcription failed: $message"))
        }

        override fun onClosed(socket: SttSocket) {
            synchronized(lock) {
                if (!done) finish(errorResult("live transcription failed: connection closed"))
            }
        }
    }

    /** Mic ka rate 16k se alag ho to yahan batao — asal `set_input_rate`. */
    fun setInputRate(rate: Int) {
        synchronized(lock) {
            inputResampler = if (rate != STT_INPUT_RATE) PcmResampler(rate, STT_INPUT_RATE) else null
        }
    }

    /** Session shuru karo (socket khulta hai) — asal `start()`. */
    fun start(): StreamingSttSession {
        synchronized(lock) {
            if (socket == null) socket = transport.connect(url, headers, listener)
        }
        return this
    }

    /** 16 kHz mono s16le PCM ka ek tukda do — asal `push_audio`. */
    fun pushAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        synchronized(lock) {
            if (done || cancelled) return
            pending.addLast(pcm)
        }
        drain()
    }

    /** Bolna khatm — provider ko flush sanket jayega, intezaar nahi. */
    fun endAudio() {
        synchronized(lock) { ending = true }
        drain()
    }

    /**
     * Aakhri natija — asal `finalize`: end-of-audio bhej kar
     * envelope ka intezaar; samay khatm ho to cancel + timeout
     * wali galti.
     */
    suspend fun finalize(timeoutMs: Long = STT_FINALIZE_TIMEOUT_MS): SttResult {
        endAudio()
        val result = withTimeoutOrNull(timeoutMs) { resultDeferred.await() }
        if (result != null) return result
        cancel()
        return errorResult("live transcription timed out")
    }

    /** Session radd karo — asal `cancel`. */
    fun cancel() {
        val toClose: SttSocket?
        synchronized(lock) {
            cancelled = true
            toClose = socket
        }
        finish(errorResult("cancelled"))
        toClose?.close()
    }

    /** Ab tak ka partial text — asal `partial_transcript`. */
    fun partialTranscript(): String = synchronized(lock) { partialText }

    protected fun errorResult(message: String): SttResult = SttResult.error(message, provider)

    /** Partial text update — asal `_set_partial` (badla ho tabhi callback). */
    protected fun setPartial(text: String) {
        val cleaned = text.trim()
        val callback: ((String) -> Unit)?
        synchronized(lock) {
            if (cleaned.isEmpty() || cleaned == partialText) return
            partialText = cleaned
            callback = onPartial
        }
        if (callback != null) {
            try {
                callback(cleaned)
            } catch (e: Exception) {
                // Asal callback ki galti ko chup chaap nigal jata hai.
            }
        }
    }

    /** Natija pakka karo — pehla natija hi jeet-ta hai; pehle publish, phir socket band. */
    protected fun finish(result: SttResult) {
        val toClose: SttSocket?
        synchronized(lock) {
            if (done) return
            done = true
            toClose = socket
        }
        resultDeferred.complete(result)
        toClose?.close()
    }

    protected fun isCancelled(): Boolean = synchronized(lock) { cancelled }

    protected fun isDone(): Boolean = synchronized(lock) { done }

    /** Backlog saaf karo (xAI: `transcript.created` aaye bina end ho to asal tukde phenk deta hai). */
    protected fun clearBacklog() {
        synchronized(lock) { backlog.clear() }
    }

    private fun drain() {
        val current: SttSocket?
        synchronized(lock) { current = socket }
        if (current == null) return
        while (true) {
            var chunk: ByteArray? = null
            var sendEnd = false
            synchronized(lock) {
                if (done || cancelled) return
                if (!opened) return
                if (pending.isNotEmpty()) {
                    var next = pending.removeFirst()
                    val resampler = inputResampler
                    if (resampler != null) next = resampler(next)
                    chunk = next
                } else if (ending && !endSent) {
                    endSent = true
                    sendEnd = true
                } else {
                    return
                }
            }
            if (chunk != null) {
                val ready = synchronized(lock) { wireReady() }
                if (ready) {
                    synchronized(lock) { wireSendAudio(current, chunk!!) }
                } else {
                    synchronized(lock) { backlog.add(chunk!!) }
                }
            } else if (sendEnd) {
                synchronized(lock) { wireEnd(current) }
                return
            }
        }
    }

    private fun flushBacklogIfReady() {
        val current: SttSocket? = synchronized(lock) { socket }
        if (current == null) return
        val toSend: List<ByteArray>
        synchronized(lock) {
            if (!wireReady() || backlog.isEmpty()) return
            toSend = backlog.toList()
            backlog.clear()
        }
        for (chunk in toSend) {
            synchronized(lock) { wireSendAudio(current, chunk) }
        }
        // Backlog ke baad agar end pehle se manga gaya tha to flush bhi bhejo.
        drain()
    }

    /** Socket khulne par wire ki pehli baat (session.update aadi). */
    protected open fun wireOpen(socket: SttSocket) {}

    /** Wire audio lene ke liye taiyaar hai? (xAI `transcript.created` ka intezaar karta hai.) */
    protected open fun wireReady(): Boolean = true

    protected abstract fun wireSendAudio(socket: SttSocket, chunk: ByteArray)

    protected abstract fun wireEnd(socket: SttSocket)

    /** Ek provider event; aakhri natija bane to wapas karo, warna null. */
    protected abstract fun wireEvent(event: JsonObject): SttResult?

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        internal fun encodeJson(element: JsonElement): String =
            json.encodeToString(JsonElement.serializer(), element)

        internal fun wsUrl(baseUrl: String, pathSuffix: String, query: Map<String, String>): String {
            val uri = URI(baseUrl.trim().trimEnd('/'))
            val scheme = if (uri.scheme == "https") "wss" else "ws"
            val basePath = (uri.path ?: "").trimEnd('/')
            val port = if (uri.port > 0) ":${uri.port}" else ""
            val sb = StringBuilder()
            sb.append(scheme).append("://").append(uri.host ?: "").append(port)
            sb.append(basePath).append(pathSuffix)
            if (query.isNotEmpty()) {
                sb.append('?')
                sb.append(
                    query.entries.joinToString("&") { (k, v) ->
                        "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
                    }
                )
            }
            return sb.toString()
        }
    }
}

/** JsonObject se string field — missing/JsonNull/khaali par null. */
internal fun JsonObject.sttString(key: String): String? {
    val prim = this[key] as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (prim is kotlinx.serialization.json.JsonNull) return null
    return prim.content.takeIf { it.isNotEmpty() }
}

/** JsonObject se boolean field — missing par false. */
internal fun JsonObject.sttBool(key: String): Boolean =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"

/** OpenAI Realtime transcription wire — asal `OpenAIRealtimeSession`. */
class OpenAiRealtimeSttSession(
    transport: SttSocketTransport,
    apiKey: String,
    baseUrl: String,
    private val model: String,
    private val language: String?,
    private val prompt: String?,
    onPartial: ((String) -> Unit)? = null
) : StreamingSttSession(transport, onPartial) {

    override val provider: String = "openai"
    override val url: String = wsUrl(baseUrl, "/realtime", mapOf("intent" to "transcription"))
    override val headers: Map<String, String> = mapOf("Authorization" to "Bearer $apiKey")

    private val resampler = PcmResampler(STT_INPUT_RATE, 24000)
    private var text: String = ""
    private var sentAudio: Boolean = false

    override fun wireOpen(socket: SttSocket) {
        val transcription = buildJsonObject {
            put("model", model)
            val lang = language?.takeIf { it.isNotBlank() }
            if (lang != null) {
                if (model == OPENAI_STREAMING_MODEL_LIVE) {
                    // gpt-live-transcribe ko `languages` soochi chahiye, ekla field mana hai.
                    put("languages", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(lang)) })
                } else {
                    put("language", lang)
                }
            }
            prompt?.takeIf { it.isNotBlank() }?.let { put("prompt", it) }
        }
        val session = buildJsonObject {
            put("type", "transcription")
            put("audio", buildJsonObject {
                put("input", buildJsonObject {
                    put("format", buildJsonObject {
                        put("type", "audio/pcm")
                        put("rate", 24000)
                    })
                    put("transcription", transcription)
                    put("turn_detection", kotlinx.serialization.json.JsonNull)
                })
            })
        }
        val event = buildJsonObject {
            put("type", "session.update")
            put("session", session)
        }
        socket.sendText(encodeJson(event))
    }

    override fun wireSendAudio(socket: SttSocket, chunk: ByteArray) {
        val pcm = resampler(chunk)
        if (pcm.isEmpty()) return
        sentAudio = true
        val event = buildJsonObject {
            put("type", "input_audio_buffer.append")
            put("audio", Base64.getEncoder().encodeToString(pcm))
        }
        socket.sendText(encodeJson(event))
    }

    override fun wireEnd(socket: SttSocket) {
        if (!sentAudio) {
            // Kuch bola hi nahi — khaali safal natija, asal jaisa.
            finish(SttResult.ok("", provider))
            return
        }
        val event = buildJsonObject { put("type", "input_audio_buffer.commit") }
        socket.sendText(encodeJson(event))
    }

    override fun wireEvent(event: JsonObject): SttResult? {
        val kind = event.sttString("type") ?: ""
        return when {
            kind.endsWith("input_audio_transcription.delta") -> {
                text += event.sttString("delta") ?: ""
                setPartial(text)
                null
            }
            kind.endsWith("input_audio_transcription.completed") -> {
                val transcript = (event.sttString("transcript") ?: text).trim()
                SttResult.ok(transcript, provider)
            }
            kind == "error" -> {
                val message = (event["error"] as? JsonObject)?.sttString("message") ?: "provider error"
                // 100ms se kam ki audio par commit = "buffer too small": user ne kuch bola hi nahi.
                if (message.lowercase().contains("buffer too small")) {
                    SttResult.ok("", provider)
                } else {
                    errorResult(message)
                }
            }
            else -> null
        }
    }
}

/** xAI live STT wire — asal `XAIStreamingSession`. */
class XaiSttSession(
    transport: SttSocketTransport,
    apiKey: String,
    baseUrl: String,
    model: String,
    language: String?,
    onPartial: ((String) -> Unit)? = null
) : StreamingSttSession(transport, onPartial) {

    override val provider: String = "xai"
    override val url: String = wsUrl(
        baseUrl, "/stt",
        buildMap {
            put("sample_rate", STT_INPUT_RATE.toString())
            put("encoding", "pcm")
            put("interim_results", "true")
            put("model", model)
            language?.takeIf { it.isNotBlank() }?.let { put("language", it) }
        }
    )
    override val headers: Map<String, String> = mapOf("Authorization" to "Bearer $apiKey")

    private var created: Boolean = false
    private val utterances = mutableListOf<String>()
    private val chunks = mutableListOf<String>()
    private var interim: String = ""

    override fun wireReady(): Boolean = created

    override fun wireSendAudio(socket: SttSocket, chunk: ByteArray) {
        socket.sendBytes(chunk)
    }

    override fun wireEnd(socket: SttSocket) {
        if (!created) clearBacklog()
        val event = buildJsonObject { put("type", "audio.done") }
        socket.sendText(encodeJson(event))
    }

    private fun stitchedText(): String =
        (utterances + chunks + listOf(interim))
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()

    override fun wireEvent(event: JsonObject): SttResult? {
        return when (event.sttString("type")) {
            "transcript.created" -> {
                created = true
                null
            }
            "transcript.partial" -> {
                val text = (event.sttString("text") ?: "").trim()
                val speechFinal = event.sttBool("speech_final")
                val isFinal = event.sttBool("is_final")
                when {
                    speechFinal -> {
                        utterances.add(text)
                        chunks.clear()
                        interim = ""
                    }
                    isFinal -> {
                        chunks.add(text)
                        interim = ""
                    }
                    else -> interim = text
                }
                setPartial(stitchedText())
                null
            }
            "transcript.done" -> SttResult.ok(stitchedText(), provider)
            "error" -> errorResult(event.sttString("message") ?: "provider error")
            else -> null
        }
    }
}

/** ElevenLabs realtime Scribe wire — asal `ElevenLabsRealtimeSession`. */
class ElevenLabsSttSession(
    transport: SttSocketTransport,
    apiKey: String,
    baseUrl: String,
    language: String?,
    onPartial: ((String) -> Unit)? = null
) : StreamingSttSession(transport, onPartial) {

    override val provider: String = "elevenlabs"
    override val url: String = wsUrl(
        baseUrl, "/speech-to-text/realtime",
        buildMap {
            put("model_id", ELEVENLABS_REALTIME_MODEL)
            put("audio_format", "pcm_$STT_INPUT_RATE")
            put("commit_strategy", "vad")
            language?.takeIf { it.isNotBlank() }?.let { put("language_code", it) }
        }
    )
    override val headers: Map<String, String> = mapOf("xi-api-key" to apiKey)

    private val committed = mutableListOf<String>()
    private var interim: String = ""
    private var ending: Boolean = false

    private fun chunkEvent(pcm: ByteArray, commit: Boolean): String {
        val event = buildJsonObject {
            put("message_type", "input_audio_chunk")
            put("audio_base_64", Base64.getEncoder().encodeToString(pcm))
            put("commit", commit)
            put("sample_rate", STT_INPUT_RATE)
        }
        return encodeJson(event)
    }

    override fun wireSendAudio(socket: SttSocket, chunk: ByteArray) {
        socket.sendText(chunkEvent(chunk, commit = false))
    }

    override fun wireEnd(socket: SttSocket) {
        ending = true
        socket.sendText(chunkEvent(ByteArray(0), commit = true))
    }

    private fun stitchedText(): String =
        (committed + listOf(interim)).filter { it.isNotEmpty() }.joinToString(" ").trim()

    override fun wireEvent(event: JsonObject): SttResult? {
        val kind = event.sttString("message_type")
        return when (kind) {
            "partial_transcript" -> {
                interim = (event.sttString("text") ?: "").trim()
                setPartial(stitchedText())
                null
            }
            "committed_transcript" -> {
                val text = (event.sttString("text") ?: "").trim()
                if (text.isNotEmpty()) committed.add(text)
                interim = ""
                setPartial(stitchedText())
                if (ending) SttResult.ok(stitchedText(), provider) else null
            }
            "insufficient_audio_activity", "commit_throttled" -> {
                if (ending) SttResult.ok(stitchedText(), provider) else null
            }
            "session_started", "committed_transcript_with_timestamps", "warning" -> null
            else -> {
                if (kind != null && event.containsKey("error")) {
                    errorResult("$kind: ${event.sttString("error") ?: ""}")
                } else {
                    null
                }
            }
        }
    }
}

/**
 * Streaming session kholne wala — asal `open_streaming_session`:
 * session bane to wapas, na bane (key nahi, model nahi, wire nahi)
 * to null — caller file wale raste par girta hai. `stt.streaming`
 * config ki jaanch caller/wiring ki hai, asal me bhi wahi hoti hai.
 * Model koi default nahi: openai/xai wire ke liye model dena hi
 * padega; elevenlabs ka model wire se bandha hai (asal jaisa).
 */
class StreamingSttFactory(
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore,
    private val transport: SttSocketTransport = OkHttpSttSocketTransport()
) {

    /** Session khul sakta hai ya nahi — bina jode jaanch (asal `streaming_available`). */
    fun streamingAvailable(providerId: String? = null, model: String? = null): Boolean {
        val resolved = resolve(providerId) ?: return false
        return when (resolved.first) {
            "elevenlabs" -> true
            else -> !model.isNullOrBlank()
        }
    }

    fun openSession(
        providerId: String? = null,
        model: String? = null,
        language: String? = null,
        prompt: String? = null,
        onPartial: ((String) -> Unit)? = null
    ): StreamingSttSession? {
        val (id, apiKey, baseUrl) = resolve(providerId) ?: return null
        val session: StreamingSttSession = when (id) {
            "xai" -> {
                val m = model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                XaiSttSession(transport, apiKey, baseUrl, m, language, onPartial)
            }
            "elevenlabs" -> ElevenLabsSttSession(transport, apiKey, baseUrl, language, onPartial)
            else -> {
                val m = model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                OpenAiRealtimeSttSession(transport, apiKey, baseUrl, m, language, prompt, onPartial)
            }
        }
        return session.start()
    }

    /** (provider id, key, baseUrl) — key na ho to null. */
    private fun resolve(providerId: String?): Triple<String, String, String>? {
        val id = providerId ?: providerConfigStore.getSelectedProviderId() ?: return null
        val profile = ProviderRegistry.find(id) ?: return null
        val apiKey = providerKeyStore.getApiKey(profile.id) ?: return null
        val baseUrl = providerConfigStore.resolveBaseUrl(profile)
        return Triple(profile.id, apiKey, baseUrl)
    }
}
