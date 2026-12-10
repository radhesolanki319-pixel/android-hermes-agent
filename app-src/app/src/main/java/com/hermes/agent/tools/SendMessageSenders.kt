package com.hermes.agent.tools

import com.hermes.agent.HermesApp
import com.hermes.agent.memory.EgressRedaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Send-message senders — PARITY_LIST §6a (`send_message` tool).
 *
 * Asal roop: `tools/send_message_senders.py` (standalone per-platform
 * senders + pure helpers), `tools/send_message_tool.py` ka routing
 * hissa (`_send_to_platform`, `_send_via_adapter`,
 * `_send_plugin_standalone`, `_send_live_adapter_media`, `_send_chunks`),
 * `gateway/platforms/signal_format.py` (Signal) aur Slack adapter ka
 * standalone sender + `format_message` (mrkdwn).
 *
 * Android roop ke niyam (pakka):
 * - **Live adapter pehle, standalone sender baad me** — asal kram
 *   waisa hi: gateway adapter ho toh usi se bhejo (E2EE/media native
 *   rehta hai); na ho toh platform ka standalone sender (seedha REST).
 *   Adapters §10 me aayenge — yaha `MessagingAdapter` interface hai;
 *   jab tak koi adapter register na ho, standalone rasta chalta hai.
 * - **python-telegram-bot SDK nahi** — Telegram Bot API seedha OkHttp
 *   REST se (sendMessage/sendPhoto/sendVideo/sendVoice/sendAudio/
 *   sendDocument); retry/fallback kram asal jaisa.
 * - **Signal** signal-cli JSON-RPC HTTP se (batches + token-bucket
 *   scheduler); **QQBot** seedha REST (token + chunked upload);
 *   **Slack** chat.postMessage + files_upload_v2 (3-step REST);
 *   **BlueBubbles** server REST (`/api/v1/message/text` + attachment).
 * - **Matrix / Weixin / Yuanbao / WeCom** sirf live adapter se (asal
 *   bhi yahi karta hai — ephemeral connect E2EE todta hai / WebSocket
 *   chahiye); adapter na ho toh saaf galti.
 * - Koi key/token code me nahi — token hamesha `PlatformConfig` se
 *   (Settings/Keystore), `get_secret` ka Android roop.
 * - Galti wale text se secrets scrub hote hain (asal
 *   `_sanitize_error_text` jaisa).
 */

// --- extension sets (asal `send_message_senders.py`) ---

val SEND_IMAGE_EXTS: Set<String> = setOf(".jpg", ".jpeg", ".png", ".webp", ".gif")
val SEND_VIDEO_EXTS: Set<String> = setOf(".mp4", ".mov", ".avi", ".mkv", ".webm", ".3gp")
val SEND_AUDIO_EXTS: Set<String> = setOf(".ogg", ".opus", ".mp3", ".m2a", ".wav", ".m4a", ".flac")
val SEND_VOICE_EXTS: Set<String> = setOf(".ogg", ".opus")
val TELEGRAM_SEND_AUDIO_EXTS: Set<String> = setOf(".mp3", ".m4a")
val SEND_CAPTIONABLE_EXTS: Set<String> =
    SEND_IMAGE_EXTS + SEND_VIDEO_EXTS + setOf(".pdf", ".doc", ".docx", ".txt", ".md", ".csv", ".xlsx", ".zip")

/** Asal `_TELEGRAM_CAPTION_LIMIT` — Telegram photo/video caption 1024 chars. */
const val TELEGRAM_CAPTION_LIMIT: Int = 1024

/** Asal `_DEFAULT_CAPTION_LIMIT` — baaki platforms ke liye shared ceiling. */
const val DEFAULT_CAPTION_LIMIT: Int = 4096

/** Asal `_NO_DELIVERABLE` — text ya media kuch bacha hi nahi. */
const val NO_DELIVERABLE: String = "No deliverable text or media remained after processing MEDIA tags"

/** Asal `_MEDIA_PLATFORMS_NOTE` — native media delivery wale platforms. */
const val MEDIA_PLATFORMS_NOTE: String =
    "telegram, discord, matrix, weixin, signal, yuanbao, feishu, whatsapp, slack and qqbot"

/** Asal `_TELEGRAM_TRANSIENT_MARKERS` — retry wale Telegram failures. */
private val TELEGRAM_TRANSIENT_MARKERS: List<String> = listOf(
    "bad gateway", "502", "too many requests", "429", "service unavailable", "503", "gateway timeout", "504"
)

private val URL_SECRET_QUERY_RE = Regex(
    "([?&](?:access_token|api[_-]?key|auth[_-]?token|token|signature|sig)=)([^&#\\s]+)",
    RegexOption.IGNORE_CASE
)
private val GENERIC_SECRET_ASSIGN_RE = Regex(
    "\\b(access_token|api[_-]?key|auth[_-]?token|signature|sig)\\s*=\\s*([^\\s,;]+)",
    RegexOption.IGNORE_CASE
)

/**
 * Asal `_media_caption_split` — text media bubble ki caption bane ya
 * alag sandesh: sirf ek captionable file (voice/audio note nahi) aur
 * text `max_caption_len` me sama jaye toh `(caption, "")`, warna
 * `(null, text)`. Lambai code points me (Telegram ke UTF-16 units ko
 * kabhi kam nahi ginta — Telegram sender formatted caption dobara jaanchta hai).
 */
fun mediaCaptionSplit(
    text: String?,
    mediaFiles: List<Pair<String, Boolean>>,
    maxCaptionLen: Int
): Pair<String?, String> {
    val stripped = (text ?: "").trim()
    val media = mediaFiles
    if (stripped.isEmpty() || media.size != 1 || stripped.codePointCount(0, stripped.length) > maxCaptionLen ||
        media[0].second || pythonSplitext(media[0].first).second.lowercase() !in SEND_CAPTIONABLE_EXTS
    ) {
        return null to (text ?: "")
    }
    return stripped to ""
}

/** Python `os.path.splitext` — aakhri `.` (aakhri separator ke baad; aage wale dots root ka hissa). */
fun pythonSplitext(path: String): Pair<String, String> {
    val sepIndex = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
    val dotIndex = path.lastIndexOf('.')
    if (dotIndex > sepIndex) {
        var filenameIndex = sepIndex + 1
        while (filenameIndex < dotIndex) {
            if (path[filenameIndex] != '.') return path.substring(0, dotIndex) to path.substring(dotIndex)
            filenameIndex++
        }
    }
    return path to ""
}

/**
 * Asal `_sanitize_error_text` — galti wale text se secrets hatana (pehle
 * asal `redact_sensitive_text`, phir URL query + assignment wale secrets).
 */
fun sanitizeErrorText(text: String?): String {
    val redacted = EgressRedaction.redactSensitiveText(text ?: "", force = true)
    val step1 = URL_SECRET_QUERY_RE.replace(redacted) { "${it.groupValues[1]}***" }
    return GENERIC_SECRET_ASSIGN_RE.replace(step1) { "${it.groupValues[1]}=***" }
}

/** Asal `_error` — redacted content wala standard error payload. */
fun sendError(message: String): Map<String, Any?> = mapOf("error" to sanitizeErrorText(message))

/** Asal `_success` — standard success payload; `warnings` sirf ho toh. */
fun sendSuccess(platform: String, chatId: Any?, warnings: List<String>? = null, vararg fields: Pair<String, Any?>): Map<String, Any?> {
    val out = linkedMapOf<String, Any?>("success" to true, "platform" to platform, "chat_id" to chatId)
    for ((k, v) in fields) out[k] = v
    if (!warnings.isNullOrEmpty()) out["warnings"] = warnings
    return out
}

/** Asal `_bounded_send_error` — adapter/plugin galti ka detail 900 chars par kaato. */
fun boundedSendError(detail: Any?, maxChars: Int = 900): String {
    val text = (detail?.toString() ?: "").ifEmpty { "send failed" }
    return if (text.length <= maxChars) text else text.substring(0, maxChars - 3) + "..."
}

/** Media kind — asal `_adapter_media_method` ka doosra hissa. */
enum class SendMediaKind { IMAGE, VIDEO, VOICE, DOCUMENT }

/**
 * Asal `_adapter_media_method` — `(adapter method, kind)`: force_document
 * ho toh document, warna image / video / voice (extension + voice flag se).
 */
fun adapterMediaMethod(ext: String, voice: Boolean, forceDocument: Boolean = false): Pair<String, SendMediaKind> {
    if (forceDocument) return "send_document" to SendMediaKind.DOCUMENT
    if (ext in SEND_IMAGE_EXTS) return "send_image_file" to SendMediaKind.IMAGE
    if (ext in SEND_VIDEO_EXTS) return "send_video" to SendMediaKind.VIDEO
    return if (voice) "send_voice" to SendMediaKind.VOICE else "send_document" to SendMediaKind.DOCUMENT
}

/** Lone surrogate code points ko U+FFFD se badlo — asal `_sanitize_surrogates` (sahi pairs chhoote nahi). */
fun sanitizeSurrogates(text: String): String {
    if (text.all { it.code < 0x80 }) return text
    val out = StringBuilder()
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch.isHighSurrogate()) {
            if (i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                out.append(ch)
                out.append(text[i + 1])
                i += 2
            } else {
                out.append('\uFFFD')
                i++
            }
        } else if (ch.isLowSurrogate()) {
            out.append('\uFFFD')
            i++
        } else {
            out.append(ch)
            i++
        }
    }
    return out.toString()
}

/**
 * Asal `_telegram_retry_delay` — retry delay seconds me, ya null jab
 * aakhri ho: `retry_after` ko maano; timeouts kabhi retry nahi (send ho
 * bhi sakta hai); 5xx/429 par exponential backoff.
 */
fun telegramRetryDelay(errorText: String, retryAfter: Double?, attempt: Int): Double? {
    if (retryAfter != null) {
        return try {
            maxOf(retryAfter, 0.0)
        } catch (e: Exception) {
            1.0
        }
    }
    val text = errorText.lowercase()
    if ("timed out" in text || "timeout" in text) return null
    return if (TELEGRAM_TRANSIENT_MARKERS.any { it in text }) Math.pow(2.0, attempt.toDouble()) else null
}

/** Asal `_telegram_thread_kwargs` — topic id → `message_thread_id` (forum "General" = 1 → koi thread nahi). */
fun telegramThreadKwargs(threadId: String?): Map<String, Any?> {
    val effective = telegramThreadIdForSend(threadId) ?: return emptyMap()
    return mapOf("message_thread_id" to effective)
}

// --- shared shapes ---

/** Ek platform ka config — asal `PlatformConfig` ke wahi hisse jo send istemal karta hai. */
data class SendPlatformConfig(
    val enabled: Boolean = false,
    /** Bot/API token — hamesha Settings/Keystore se; kabhi code/config file me nahi. */
    val token: String? = null,
    /** Home channel id — asal `home_channel.chat_id`. */
    val homeChannelId: String? = null,
    /** Platform-specific settings — asal `extra` dict. */
    val extra: Map<String, Any?> = emptyMap()
)

/** Adapter send ka natija — asal `SendResult` (gateway adapter) ka roop. */
data class AdapterSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null
)

/** Media kind jo adapter native bhej sakta hai — asal `BasePlatformAdapter` ke media methods. */
enum class AdapterMediaMethod { SEND_IMAGE_FILE, SEND_VIDEO, SEND_VOICE, SEND_DOCUMENT }

/**
 * Live gateway adapter seam — asal `BasePlatformAdapter` ka send hissa.
 * §10 adapters is interface ko implement karenge; jab tak koi adapter
 * register na ho, standalone rasta chalta hai (asal cron/standalone jaisa).
 */
interface MessagingAdapter {
    /** Adapter text bhej sakta hai (live connection). */
    suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>? = null): AdapterSendResult

    /** Kaun se media kinds native hain — asal me stub method ka hona batata tha (stub = unsupported, no-op nahi). */
    fun supportsMedia(method: AdapterMediaMethod): Boolean = false

    suspend fun sendImageFile(chatId: String, imagePath: String, caption: String? = null, replyTo: String? = null, metadata: Map<String, Any?>? = null): AdapterSendResult =
        AdapterSendResult(false, error = "Live adapter does not implement native image delivery")

    suspend fun sendVideo(chatId: String, videoPath: String, caption: String? = null, replyTo: String? = null, metadata: Map<String, Any?>? = null): AdapterSendResult =
        AdapterSendResult(false, error = "Live adapter does not implement native video delivery")

    suspend fun sendVoice(chatId: String, audioPath: String, caption: String? = null, replyTo: String? = null, metadata: Map<String, Any?>? = null): AdapterSendResult =
        AdapterSendResult(false, error = "Live adapter does not implement native voice delivery")

    suspend fun sendDocument(chatId: String, filePath: String, caption: String? = null, replyTo: String? = null, metadata: Map<String, Any?>? = null): AdapterSendResult =
        AdapterSendResult(false, error = "Live adapter does not implement native document delivery")

    suspend fun addReaction(chatId: String, messageId: String?, emoji: String): AdapterSendResult =
        AdapterSendResult(false, error = "Platform does not support message reactions")

    suspend fun removeReaction(chatId: String, messageId: String?): AdapterSendResult =
        AdapterSendResult(false, error = "Platform does not support message reactions")
}

/** Live adapter lookup — asal `_live_adapter` ka seam (gateway runner se; standalone me null). */
fun interface LiveAdapterLookup {
    fun adapter(platformName: String): MessagingAdapter?
}

/** Registry for messaging adapters — wired by HermesApp. */
class MessagingAdapterRegistry(private val app: HermesApp) {
    private val adapters = mutableMapOf<String, MessagingAdapter>()

    fun register(platform: String, adapter: MessagingAdapter) {
        adapters[platform.lowercase()] = adapter
    }

    fun get(platform: String): MessagingAdapter? = adapters[platform.lowercase()]
}

/** Plugin standalone sender seam — asal `PlatformEntry.standalone_sender_fn`. */
fun interface PluginStandaloneSender {
    // NOTE: fun interface ke abstract method par default values nahi chalti — sab params required hain.
    suspend fun send(
        config: SendPlatformConfig,
        chatId: String,
        message: String,
        threadId: String?,
        mediaFiles: List<Pair<String, Boolean>>,
        forceDocument: Boolean,
        caption: String?,
        mentions: List<String>?
    ): Map<String, Any?>
}

/** Telegram media probe seam — ffprobe ka Android roop (MediaMetadataRetriever; HermesApp deta hai). */
data class TelegramVideoGeometry(val width: Int, val height: Int, val durationSeconds: Int?)

// NOTE: teen abstract methods hain, isliye `fun interface` nahi chalega — saada interface hai.
interface TelegramMediaProbe {
    /** Voice note ki duration (seconds) — na mile toh null. */
    fun probeVoiceDurationSeconds(path: String): Int?

    /** Video geometry (width/height/duration) — na mile toh null. */
    fun probeVideoGeometry(path: String): TelegramVideoGeometry?

    /** Video thumbnail JPEG (temp file path) — na bane toh null. */
    fun videoThumbnailJpeg(path: String, durationSeconds: Int?): String?
}

// --- HTTP seams (asal call OkHttp se; jaanch me fake) ---

/** JSON HTTP ka chhota darwaza — `(status, body)` lautata hai. */
fun interface SendMessageHttp {
    fun call(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String>
}

/** Multipart upload ka darwaza — fields + files (field name → file). */
fun interface SendMessageMultipartHttp {
    fun postMultipart(
        url: String,
        headers: Map<String, String>,
        fields: Map<String, String>,
        files: Map<String, File>
    ): Pair<Int, String>
}

/** Raw bytes PUT ka darwaza (QQBot COS presigned PUT ke liye) — status lautata hai. */
fun interface SendMessagePutHttp {
    fun put(url: String, data: ByteArray, headers: Map<String, String>): Int
}

/** Asal OkHttp wala darwaza (JSON + multipart + PUT). */
class OkHttpSendMessageHttp(
    connectTimeoutSec: Long = 30,
    readTimeoutSec: Long = 120
) : SendMessageHttp, SendMessageMultipartHttp, SendMessagePutHttp {
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .build()
    }

    override fun call(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String> {
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) builder.header(k, v)
        val requestBody = body?.toRequestBody("application/json".toMediaType())
        builder.method(method, if (method == "GET") null else requestBody)
        client.newCall(builder.build()).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    override fun postMultipart(
        url: String,
        headers: Map<String, String>,
        fields: Map<String, String>,
        files: Map<String, File>
    ): Pair<Int, String> {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
        for ((k, v) in fields) multipart.addFormDataPart(k, v)
        for ((fieldName, file) in files) {
            multipart.addFormDataPart(fieldName, file.name, file.asRequestBody("application/octet-stream".toMediaType()))
        }
        val builder = Request.Builder().url(url).post(multipart.build())
        for ((k, v) in headers) builder.header(k, v)
        client.newCall(builder.build()).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    override fun put(url: String, data: ByteArray, headers: Map<String, String>): Int {
        val builder = Request.Builder().url(url).put(data.toRequestBody("application/octet-stream".toMediaType()))
        for ((k, v) in headers) builder.header(k, v)
        client.newCall(builder.build()).execute().use { resp ->
            resp.body?.close()
            return resp.code
        }
    }
}

private val sendJson = Json { ignoreUnknownKeys = true }

internal fun parseJsonObject(body: String): JsonObject? = try {
    sendJson.parseToJsonElement(body).jsonObject
} catch (e: Exception) {
    null
}

/** JSON element → Kotlin value (string primitives `content`, baaki raw JSON string). */
internal fun jsonElementToAny(v: JsonElement): Any? = when (v) {
    is JsonPrimitive -> if (v.contentOrNull == null) null else v.content
    is JsonNull -> null
    else -> v.toString()
}

/** JsonObject → flat map (values [jsonElementToAny] se). */
internal fun jsonObjectToMap(obj: JsonObject): Map<String, Any?> {
    val out = mutableMapOf<String, Any?>()
    for ((k, v) in obj) out[k] = jsonElementToAny(v)
    return out
}

/** Kotlin value → JsonElement (recursive — nested Map/List ke liye). */
internal fun jsonValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value.toLong())
    is List<*> -> buildJsonArray { for (item in value) add(jsonValue(item)) }
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) if (k is String) put(k, jsonValue(v))
    }
    is JsonElement -> value
    else -> JsonPrimitive(value.toString())
}

/** Map<String, Any?> → JsonObject ([jsonValue] se). */
internal fun mapToJsonObject(map: Map<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in map) put(k, jsonValue(v))
}

// --- Telegram standalone sender ---

/** Telegram API galti — `retry_after` (429) samet. */
class TelegramApiException(message: String, val retryAfter: Double? = null) : Exception(message)

/** Asal `_telegram_format` — HTML ho toh HTML, warna Markdown → MarkdownV2. */
fun telegramFormat(message: String): Triple<String, String?, Boolean> {
    if (Regex("<[a-zA-Z/][^>]*>").containsMatchIn(message)) {
        return Triple(message, "HTML", true)
    }
    return Triple(formatTelegramMessage(message), "MarkdownV2", false)
}

private fun telegramApiError(body: String, status: Int): TelegramApiException {
    val obj = parseJsonObject(body)
    val description = obj?.get("description")?.jsonPrimitive?.contentOrNull ?: "Telegram API error $status"
    val params = obj?.get("parameters")?.jsonObject
    val retryAfter = params?.get("retry_after")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
    return TelegramApiException(description, retryAfter)
}

/**
 * Asal `_send_telegram_message_with_retry` — `bot.send_message` bounded
 * retries ke saath (transient failures par; timeouts kabhi nahi).
 */
suspend fun telegramSendMessageWithRetry(
    http: SendMessageHttp,
    token: String,
    chatId: Any,
    text: String,
    parseMode: String?,
    extraParams: Map<String, Any?> = emptyMap(),
    attempts: Int = 3
): String {
    var lastError: TelegramApiException? = null
    for (attempt in 0 until attempts) {
        try {
            return telegramSendMessageOnce(http, token, chatId, text, parseMode, extraParams)
        } catch (e: TelegramApiException) {
            val delay = telegramRetryDelay(e.message ?: "", e.retryAfter, attempt)
            if (delay == null || attempt >= attempts - 1) throw e
            lastError = e
            kotlinx.coroutines.delay((delay * 1000).toLong())
        }
    }
    throw lastError ?: TelegramApiException("Telegram send failed")
}

private fun telegramSendMessageOnce(
    http: SendMessageHttp,
    token: String,
    chatId: Any,
    text: String,
    parseMode: String?,
    extraParams: Map<String, Any?>
): String {
    val body = buildJsonObject {
        put("chat_id", when (chatId) {
            is Long -> kotlinx.serialization.json.JsonPrimitive(chatId)
            is Number -> kotlinx.serialization.json.JsonPrimitive(chatId.toLong())
            else -> kotlinx.serialization.json.JsonPrimitive(chatId.toString())
        })
        put("text", text)
        if (parseMode != null) put("parse_mode", parseMode)
        for ((k, v) in extraParams) {
            when (v) {
                is Boolean -> put(k, v)
                is Number -> put(k, v.toLong())
                is String -> put(k, v)
                null -> Unit
                else -> put(k, v.toString())
            }
        }
    }
    val (status, respBody) = http.call(
        "POST", "https://api.telegram.org/bot$token/sendMessage",
        mapOf("Content-Type" to "application/json"),
        sendJson.encodeToString(JsonObject.serializer(), body)
    )
    if (status !in 200..299) throw telegramApiError(respBody, status)
    val obj = parseJsonObject(respBody)
    if (obj?.get("ok")?.jsonPrimitive?.contentOrNull != "true") throw telegramApiError(respBody, status)
    val result = obj["result"]?.jsonObject
    return result?.get("message_id")?.jsonPrimitive?.content ?: ""
}

/** Asal `_telegram_send_media` — extension se Bot API media method: photo / video / voice / audio / document. */
fun telegramSendMediaKind(
    ext: String,
    isVoice: Boolean,
    forceDocument: Boolean
): String {
    return when {
        !forceDocument && ext in SEND_IMAGE_EXTS -> "photo"
        ext in SEND_VIDEO_EXTS -> "video"
        isVoice && ext in SEND_VOICE_EXTS -> "voice"
        ext in TELEGRAM_SEND_AUDIO_EXTS -> "audio"
        else -> "document"
    }
}

private fun telegramSendMediaOnce(
    http: SendMessageMultipartHttp,
    token: String,
    chatId: Any,
    file: File,
    kind: String,
    fields: Map<String, String>
): String {
    val (status, respBody) = http.postMultipart(
        "https://api.telegram.org/bot$token/send${kind.replaceFirstChar { it.uppercaseChar() }}",
        emptyMap(),
        mapOf("chat_id" to chatId.toString()) + fields,
        mapOf(kind to file)
    )
    if (status !in 200..299) throw telegramApiError(respBody, status)
    val obj = parseJsonObject(respBody)
    if (obj?.get("ok")?.jsonPrimitive?.contentOrNull != "true") throw telegramApiError(respBody, status)
    val result = obj["result"]?.jsonObject
    return result?.get("message_id")?.jsonPrimitive?.content ?: ""
}

/**
 * Asal `_telegram_send_text_chunk` — ek text chunk; thread-not-found ho
 * toh bina `message_thread_id` dobara; parse fail ho toh plain text.
 */
suspend fun telegramSendTextChunk(
    http: SendMessageHttp,
    token: String,
    chatId: Any,
    chunk: String,
    parseMode: String?,
    hasHtml: Boolean,
    textKwargs: MutableMap<String, Any?>
): String {
    suspend fun send(text: String, mode: String?): String =
        telegramSendMessageWithRetry(http, token, chatId, text, mode, textKwargs)
    try {
        return send(chunk, parseMode)
    } catch (e: TelegramApiException) {
        val errText = (e.message ?: "").lowercase()
        if ("thread not found" in errText && textKwargs["message_thread_id"] != null) {
            textKwargs.remove("message_thread_id")
            return send(chunk, parseMode)
        }
        if ("parse" in errText || "markdown" in errText || "html" in errText) {
            return send(if (hasHtml) chunk else stripMdv2(chunk), null)
        }
        throw e
    }
}

/**
 * Asal `_telegram_send_one_media` — ek file upload; thread-not-found /
 * caption-parse fallback samet; retries file dobara seek kar ke.
 */
suspend fun telegramSendOneMedia(
    http: SendMessageMultipartHttp,
    token: String,
    chatId: Any,
    mediaPath: String,
    isVoice: Boolean,
    caption: String?,
    parseMode: String?,
    hasHtml: Boolean,
    threadKwargs: Map<String, Any?>,
    forceDocument: Boolean,
    probe: TelegramMediaProbe? = null
): String {
    val ext = pythonSplitext(mediaPath).second.lowercase()
    val voiceNote = ext in SEND_VOICE_EXTS && isVoice
    val mediaFields = mutableMapOf<String, String>()
    for ((k, v) in threadKwargs) mediaFields[k] = v.toString()
    if (caption != null && !voiceNote) {
        mediaFields["caption"] = caption
        if (parseMode != null) mediaFields["parse_mode"] = parseMode
    }
    if (voiceNote || ext in TELEGRAM_SEND_AUDIO_EXTS) {
        val duration = try {
            probe?.probeVoiceDurationSeconds(mediaPath)
        } catch (e: Exception) {
            null
        }
        if (duration != null) mediaFields["duration"] = duration.toString()
    }
    var thumbPath: String? = null
    if (ext in SEND_VIDEO_EXTS) {
        val geometry = try {
            probe?.probeVideoGeometry(mediaPath)
        } catch (e: Exception) {
            null
        }
        if (geometry != null) {
            mediaFields["width"] = geometry.width.toString()
            mediaFields["height"] = geometry.height.toString()
            if (geometry.durationSeconds != null) mediaFields["duration"] = geometry.durationSeconds.toString()
            thumbPath = try {
                probe?.videoThumbnailJpeg(mediaPath, geometry.durationSeconds)
            } catch (e: Exception) {
                null
            }
        }
    }
    val file = File(mediaPath)
    val kind = telegramSendMediaKind(ext, isVoice, forceDocument)
    try {
        // Thumbnail alag field hai (sendVideo par `thumbnail`); file map me doosri file ke roop me.
        return if (thumbPath != null && kind == "video") {
            val (status, respBody) = http.postMultipart(
                "https://api.telegram.org/bot$token/sendVideo",
                emptyMap(),
                mapOf("chat_id" to chatId.toString()) + mediaFields,
                mapOf("video" to file, "thumbnail" to File(thumbPath))
            )
            if (status !in 200..299) throw telegramApiError(respBody, status)
            val obj = parseJsonObject(respBody)
            if (obj?.get("ok")?.jsonPrimitive?.contentOrNull != "true") throw telegramApiError(respBody, status)
            obj["result"]?.jsonObject?.get("message_id")?.jsonPrimitive?.content ?: ""
        } else {
            telegramSendMediaOnce(http, token, chatId, file, kind, mediaFields)
        }
    } catch (e: TelegramApiException) {
        val errText = (e.message ?: "").lowercase()
        val retryFields = mediaFields.toMutableMap()
        var retry = false
        if ("thread not found" in errText && retryFields.containsKey("message_thread_id")) {
            retryFields.remove("message_thread_id")
            retry = true
        } else if (retryFields.containsKey("parse_mode") && ("parse" in errText || "caption" in errText)) {
            retryFields.remove("parse_mode")
            if (!hasHtml && retryFields.containsKey("caption")) {
                retryFields["caption"] = stripMdv2(retryFields.getValue("caption"))
            }
            retry = true
        }
        if (!retry) throw e
        return telegramSendMediaOnce(http, token, chatId, file, kind, retryFields)
    } finally {
        if (thumbPath != null) {
            try {
                File(thumbPath).delete()
            } catch (e: Exception) {
            }
        }
    }
}

/**
 * Asal `_send_telegram` — one-shot Telegram Bot API send; parse failures
 * plain text par girte hain.
 */
suspend fun sendTelegram(
    http: SendMessageHttp,
    multipartHttp: SendMessageMultipartHttp,
    token: String,
    chatId: String,
    message: String,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    threadId: String? = null,
    disableLinkPreviews: Boolean = false,
    forceDocument: Boolean = false,
    probe: TelegramMediaProbe? = null
): Map<String, Any?> {
    try {
        val (formatted, sendParseMode, hasHtml) = telegramFormat(message)
        val intChatId = normalizeTelegramChatId(chatId)
        val threadKwargs = telegramThreadKwargs(threadId)
        val textKwargs = mutableMapOf<String, Any?>()
        textKwargs.putAll(threadKwargs)
        if (disableLinkPreviews) textKwargs["disable_web_page_preview"] = true
        var lastMsg: String? = null
        val warnings = mutableListOf<String>()
        var tgCaption: String? = null
        // MEDIA caption bubble par *formatted* caption banta hai; formatting
        // raw <1024 string ko cap se upar le ja sakti hai — UTF-16 units me dobara jaancho.
        val (cap, _) = mediaCaptionSplit(message, mediaFiles, TELEGRAM_CAPTION_LIMIT)
        var formattedText = formatted
        if (cap != null && utf16Len(formatted) <= TELEGRAM_CAPTION_LIMIT) {
            tgCaption = formatted
            formattedText = "" // alag text send dabao
        }
        // Formatting ke BAAD chunk karo (UTF-16 units me — escaping 4096 se upar le ja sakta hai).
        if (formattedText.trim().isNotEmpty()) {
            for (chunk in truncateMessage(formattedText, 4096, ::utf16Len)) {
                lastMsg = telegramSendTextChunk(
                    http, token, intChatId, chunk, sendParseMode, hasHtml, textKwargs
                )
            }
        }
        for ((mediaPath, isVoice) in mediaFiles) {
            if (!File(mediaPath).exists()) {
                warnings.add("Media file not found, skipping: $mediaPath")
                // Caption mode ne text send dabaa diya; file gayab hai toh shabd akela bhejo.
                if (tgCaption != null && lastMsg == null) {
                    try {
                        lastMsg = telegramSendMessageWithRetry(
                            http, token, intChatId, tgCaption, sendParseMode, textKwargs
                        )
                        tgCaption = null
                    } catch (e: Exception) {
                        // Best-effort fallback — warning me darj hai.
                    }
                }
                continue
            }
            try {
                lastMsg = telegramSendOneMedia(
                    multipartHttp, token, intChatId, mediaPath, isVoice,
                    caption = tgCaption, parseMode = sendParseMode, hasHtml = hasHtml,
                    threadKwargs = threadKwargs, forceDocument = forceDocument, probe = probe
                )
            } catch (e: Exception) {
                warnings.add(sanitizeErrorText("Failed to send media $mediaPath: ${e.message}"))
            }
        }
        if (lastMsg == null) {
            return mapOf("error" to NO_DELIVERABLE) +
                (if (warnings.isNotEmpty()) mapOf("warnings" to warnings) else emptyMap())
        }
        return sendSuccess("telegram", chatId, warnings.ifEmpty { null }, "message_id" to lastMsg)
    } catch (e: Exception) {
        return sendError("Telegram send failed: ${e.message}")
    }
}

 // ===========================================================================
 // Slack standalone sender
 // ===========================================================================

/** Asal `_SLACK_SPECIAL_MENTION_RE` — broadcast mentions (`<!everyone>` aadi). */
private val SLACK_SPECIAL_MENTION_RE = Regex("<!(?:everyone|channel|here)(?:\\|[^>\\n]*)?>", RegexOption.IGNORE_CASE)

/** Asal `_SLACK_HTML_ENTITY_RE` / `_SLACK_HTML_ENTITIES`. */
private val SLACK_HTML_ENTITY_RE = Regex("&(amp|lt|gt);")
private val SLACK_HTML_ENTITIES: Map<String, String> = mapOf("amp" to "&", "lt" to "<", "gt" to ">")

/** Asal `_BOOL_WORDS` — string bools jo coerce hote hain. */
private val SLACK_BOOL_WORDS: Set<String> = setOf("1", "0", "true", "false", "yes", "no", "on", "off")

/** Asal `_WRONG_WORKSPACE_TOKEN_ERRORS` — in galtiyon par agla token try karo. */
val SLACK_WRONG_WORKSPACE_TOKEN_ERRORS: Set<String> = setOf(
    "invalid_auth", "not_authed", "token_revoked", "account_inactive", "not_in_channel", "channel_not_found"
)

/**
 * Asal `SlackAdapter.format_message` — standard markdown → Slack mrkdwn.
 * Tables pehle fence me; code baad ke passes se bachta hai; broadcast
 * mentions escape hote hain taaki output `@channel` ping na kare.
 */
fun formatSlackMrkdwn(content: String): String {
    if (content.isEmpty()) return content
    var text = convertTableToBullets(content)
    val placeholders = LinkedHashMap<String, String>()
    var counter = 0
    fun ph(value: String): String {
        val key = "\u0000SL$counter\u0000"
        counter++
        placeholders[key] = value
        return key
    }
    // <!everyone>/<!channel>/<!here> bots se bhi broadcast karte hain; aage wala `<` escape karo.
    text = SLACK_SPECIAL_MENTION_RE.replace(text) { it.value.replace("<", "&lt;") }

    fun protectFence(m: MatchResult): String {
        var block = m.value
        if (m.range.first == 0 || text[m.range.first - 1] == '\n') {
            // Slack language tag ko waise hi dikhata hai, isliye hatao — sirf line-start fence par.
            block = Regex("\\A```[^\\s`]+[ \\t]*(\\r?\\n)").replace(block) { "```${it.groupValues[1]}" }
        }
        return ph(block)
    }
    fun convertMarkdownLink(m: MatchResult): String {
        var url = m.groupValues[2].trim()
        if (url.startsWith("<") && url.endsWith(">")) url = url.substring(1, url.length - 1).trim()
        return ph("<$url|${m.groupValues[1]}>")
    }
    fun convertHeader(m: MatchResult): String {
        val inner = Regex("\\*\\*(.+?)\\*\\*").replace(m.groupValues[1].trim()) { it.groupValues[1] }
        return ph("*$inner*")
    }
    fun convertBold(m: MatchResult): String {
        val inner = m.groupValues[1]
        // Slack closing * ke baad non-word char ho toh sandesh chup-chaap kat deta hai; U+200B daalo.
        val zw = if (inner.isNotEmpty() && !(inner.last().isLetterOrDigit() || inner.last() == '_')) "\u200B" else ""
        return ph("*$inner$zw*")
    }
    // Ordered passes: code/links/entities/quotes bachao, escape karo, phir emphasis badlo.
    text = Regex("(```(?:[^\\n]*\\n)?[\\s\\S]*?```)").replace(text, ::protectFence)
    text = Regex("(`[^`]+`)").replace(text) { ph(it.value) }
    text = Regex("(?<!!)\\[([^\\]]+)\\]\\(([^()]*(?:\\([^()]*\\)[^()]*)*)\\)").replace(text, ::convertMarkdownLink)
    text = Regex("(<(?:[@#!]|(?:https?|mailto|tel):)[^>\\n]+>)").replace(text) { ph(it.groupValues[1]) }
    text = Regex("^(>+\\s)", RegexOption.MULTILINE).replace(text) { ph(it.value) }
    // Escape step: pehle entities decode karo (ek hi pass — sequential replace do baar decode karta),
    // phir &, <, > encode karo.
    text = SLACK_HTML_ENTITY_RE.replace(text) { SLACK_HTML_ENTITIES.getValue(it.groupValues[1]) }
    text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    text = Regex("^#{1,6}\\s+(.+)\$", RegexOption.MULTILINE).replace(text, ::convertHeader)
    text = Regex("\\*\\*\\*(.+?)\\*\\*\\*").replace(text) { ph("*_${it.groupValues[1]}_*") }
    text = Regex("\\*\\*(.+?)\\*\\*").replace(text, ::convertBold)
    text = Regex("(?<!\\*)\\*(\\S(?:[^*\\n]*?\\S)?)\\*(?!\\*)").replace(text) { ph("_${it.groupValues[1]}_") }
    text = Regex("~~(.+?)~~").replace(text) { ph("~${it.groupValues[1]}~") }
    for (key in placeholders.keys.reversed()) {
        text = text.replace(key, placeholders.getValue(key))
    }
    return text
}

/** Asal `_slack_unfurl_kwargs` — explicit link-preview controls (junk drop hota hai, False coerce nahi). */
fun slackUnfurlKwargs(extra: Map<String, Any?>?): Map<String, Boolean> {
    val settings = extra ?: return emptyMap()
    val kwargs = mutableMapOf<String, Boolean>()
    for (key in listOf("unfurl_links", "unfurl_media")) {
        val value = settings[key] ?: continue
        if (value is Boolean) {
            kwargs[key] = value
        } else if (value is String && value.trim().lowercase() in SLACK_BOOL_WORDS) {
            kwargs[key] = value.trim().lowercase() in setOf("1", "true", "yes", "on")
        }
    }
    return kwargs
}

/** Asal `_load_slack_bot_tokens` ka token-list hissa — comma-separated raw token (+ saved file app me Keystore se). */
fun loadSlackBotTokens(rawToken: String): List<String> =
    rawToken.split(",").map { it.trim() }.filter { it.isNotEmpty() }

/** Slack API POST — `https://slack.com/api/{method}`; `(ok, parsed-json)` ya error dict. */
fun slackJsonPost(
    http: SendMessageHttp,
    token: String,
    method: String,
    payload: Map<String, Any?>
): Map<String, Any?> {
    val body = mapToJsonObject(payload)
    return try {
        val (status, respBody) = http.call(
            "POST", "https://slack.com/api/$method",
            mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json"),
            sendJson.encodeToString(JsonObject.serializer(), body)
        )
        val obj = parseJsonObject(respBody)
        if (obj == null) return mapOf("error" to "Slack API error: HTTP $status")
        val out = jsonObjectToMap(obj).toMutableMap()
        // Nested structures (channel/member lists) dobara parse ke liye raw JSON bhi rakho.
        out["__raw"] = respBody
        out
    } catch (e: Exception) {
        mapOf("error" to "Slack send failed: ${e.message}")
    }
}

private fun slackRawJsonObject(result: Map<String, Any?>): JsonObject? {
    val raw = result["__raw"] as? String ?: return null
    return parseJsonObject(raw)
}

/**
 * Asal `_resolve_slack_user_target` — `user:U...` / `user_name:<handle>`
 * ko D... DM conversation me kholo; `user_name:` pehle users.list se
 * (stable handle match hi).
 */
fun resolveSlackUserTarget(
    http: SendMessageHttp,
    token: String,
    chatId: String
): Pair<String?, Map<String, Any?>?> {
    if (!chatId.startsWith("user:") && !chatId.startsWith("user_name:")) return chatId to null
    var target = chatId
    if (chatId.startsWith("user_name:")) {
        val name = chatId.removePrefix("user_name:")
        val query = name.trim().trimStart('@').lowercase()
        val matches = mutableListOf<Map<String, Any?>>()
        var cursor: String? = null
        for (page in 0 until 20) {
            val payload = mutableMapOf<String, Any?>("limit" to 200)
            if (cursor != null) payload["cursor"] = cursor
            val data = slackJsonPost(http, token, "users.list", payload)
            if (data["ok"] != "true" && data["ok"] != true) {
                return null to sendError("Slack users.list error: ${data["error"] ?: "unknown"}")
            }
            val raw = slackRawJsonObject(data)
            val members = raw?.get("members")?.jsonArray ?: emptyList()
            for (m in members) {
                val mo = m.jsonObject
                val deleted = mo["deleted"]?.jsonPrimitive?.contentOrNull == "true"
                val isBot = mo["is_bot"]?.jsonPrimitive?.contentOrNull == "true"
                val memberName = mo["name"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: ""
                if (!deleted && !isBot && memberName == query) {
                    matches.add(mapOf("id" to (mo["id"]?.jsonPrimitive?.contentOrNull ?: "")))
                }
            }
            cursor = raw?.get("response_metadata")?.jsonObject?.get("next_cursor")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotEmpty() }
            if (cursor == null) break
        }
        if (matches.isEmpty()) return null to sendError("Could not resolve Slack user '@$name'.")
        if (matches.size > 1) return null to sendError(
            "Slack user '@$name' matched multiple Slack users. Use a Slack user ID instead."
        )
        target = "user:${matches[0]["id"]}"
    }
    val opened = slackJsonPost(http, token, "conversations.open", mapOf("users" to target.removePrefix("user:")))
    if (opened["ok"] != "true" && opened["ok"] != true) {
        return null to sendError(
            "Slack conversations.open error: ${opened["error"] ?: "unknown"}. Check bot permissions (im:write)."
        )
    }
    val raw = slackRawJsonObject(opened)
    val dmId = raw?.get("channel")?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
    return if (dmId != null) dmId to null else null to sendError("Slack conversations.open did not return a DM channel ID")
}

/** Asal `_standalone_post_kwargs` — `chat.postMessage` kwargs (key order hi wire order hai). */
fun slackPostKwargs(chatId: String, text: String, unfurlKwargs: Map<String, Boolean>, threadId: String?): Map<String, Any?> {
    val kwargs = linkedMapOf<String, Any?>("channel" to chatId, "text" to text, "mrkdwn" to true)
    kwargs.putAll(unfurlKwargs)
    if (threadId != null) kwargs["thread_ts"] = threadId
    return kwargs
}

private fun slackPostText(
    http: SendMessageHttp,
    token: String,
    chatId: String,
    text: String,
    unfurlKwargs: Map<String, Boolean>,
    threadId: String?
): Map<String, Any?> {
    val data = slackJsonPost(http, token, "chat.postMessage", slackPostKwargs(chatId, text, unfurlKwargs, threadId))
    if (data["ok"] != "true" && data["ok"] != true) {
        return sendError("Slack API error: ${data["error"] ?: "unknown"}")
    }
    val raw = slackRawJsonObject(data)
    return mapOf("ok" to true, "ts" to (raw?.get("ts")?.jsonPrimitive?.contentOrNull ?: ""))
}

/**
 * Asal `_standalone_upload_file` — ek local file `files_upload_v2` se
 * (getUploadURLExternal → PUT → completeUploadExternal).
 */
fun slackUploadFile(
    http: SendMessageHttp,
    multipartHttp: SendMessageMultipartHttp,
    putHttp: SendMessagePutHttp,
    token: String,
    chatId: String,
    mediaPath: String,
    initialComment: String = "",
    threadId: String? = null
): Map<String, Any?> {
    val file = File(mediaPath)
    if (!file.exists()) return sendError("Slack upload failed: file not found: $mediaPath")
    val getUrl = slackJsonPost(
        http, token, "files.getUploadURLExternal",
        mapOf("filename" to file.name, "length" to file.length())
    )
    if (getUrl["ok"] != "true" && getUrl["ok"] != true) {
        return sendError("Slack API error: ${getUrl["error"] ?: "unknown"}")
    }
    val rawUrl = slackRawJsonObject(getUrl)
    val uploadUrl = rawUrl?.get("upload_url")?.jsonPrimitive?.contentOrNull
    val fileId = rawUrl?.get("file_id")?.jsonPrimitive?.contentOrNull
    if (uploadUrl == null || fileId == null) return sendError("Slack files.getUploadURLExternal did not return an upload URL")
    val status = try {
        putHttp.put(uploadUrl, file.readBytes(), mapOf("Content-Type" to "application/octet-stream"))
    } catch (e: Exception) {
        return sendError("Slack upload failed: ${e.message}")
    }
    if (status !in 200..299) return sendError("Slack upload failed: HTTP $status")
    val completePayload = mutableMapOf<String, Any?>(
        "files" to listOf(mapOf("id" to fileId, "title" to file.name)),
        "channel_id" to chatId
    )
    if (initialComment.isNotEmpty()) completePayload["initial_comment"] = initialComment
    if (threadId != null) completePayload["thread_ts"] = threadId
    val done = slackJsonPost(http, token, "files.completeUploadExternal", completePayload)
    if (done["ok"] != "true" && done["ok"] != true) {
        return sendError("Slack API error: ${done["error"] ?: "unknown"}")
    }
    // files_upload_v2 jawab SDK version ke hisaab se badalta hai; file timestamp ko tarjeeh do.
    val rawDone = slackRawJsonObject(done)
    var messageId: String? = null
    val fileObj = rawDone?.get("file")?.jsonObject
    val shares = fileObj?.get("shares")?.jsonObject
    if (shares != null) {
        outer@ for ((_, bucket) in shares) {
            val bucketObj = (bucket as? kotlinx.serialization.json.JsonObject) ?: continue
            for ((_, entries) in bucketObj) {
                val arr = entries as? kotlinx.serialization.json.JsonArray ?: continue
                if (arr.isNotEmpty()) {
                    messageId = arr[0].jsonObject["ts"]?.jsonPrimitive?.contentOrNull ?: messageId
                    if (messageId != null) break@outer
                }
            }
        }
    }
    messageId = messageId ?: fileObj?.get("timestamp")?.jsonPrimitive?.contentOrNull
        ?: rawDone?.get("ts")?.jsonPrimitive?.contentOrNull
    return mapOf("success" to true, "message_id" to messageId, "raw" to done)
}

/**
 * Asal `_standalone_send_media` — media branch: caption upload comment
 * banta hai (link-preview controls explicit hon toh alag caption post).
 */
fun slackSendMedia(
    http: SendMessageHttp,
    multipartHttp: SendMessageMultipartHttp,
    putHttp: SendMessagePutHttp,
    token: String,
    chatId: String,
    mediaFiles: List<Pair<String, Boolean>>,
    threadId: String?,
    formatted: String,
    formattedCaption: String?,
    unfurlKwargs: Map<String, Boolean>
): Map<String, Any?> {
    val warnings = mutableListOf<String>()
    val captionAsUploadComment = !formattedCaption.isNullOrEmpty() && unfurlKwargs.isEmpty()
    val textToSend = if (captionAsUploadComment) "" else (formattedCaption ?: formatted)
    var lastMessageId: String? = null
    if (textToSend.trim().isNotEmpty()) {
        val post = slackPostText(http, token, chatId, textToSend, unfurlKwargs, threadId)
        if (post["error"] != null) return post
        lastMessageId = post["ts"] as? String
    }
    var captionPending = captionAsUploadComment
    var uploadedAny = false
    for ((mediaPath, _) in mediaFiles) {
        if (!File(mediaPath).exists()) {
            val warning = "Media file not found, skipping: $mediaPath"
            warnings.add(warning)
            if (captionPending) {
                val fb = slackPostText(http, token, chatId, formattedCaption ?: "", unfurlKwargs, threadId)
                if (fb["error"] == null) {
                    lastMessageId = (fb["ts"] as? String) ?: lastMessageId
                    captionPending = false
                }
            }
            continue
        }
        val upload = slackUploadFile(
            http, multipartHttp, putHttp, token, chatId, mediaPath,
            initialComment = if (captionPending) (formattedCaption ?: "") else "", threadId = threadId
        )
        if (upload["error"] != null) {
            warnings.add("Failed to send media $mediaPath: ${upload["error"]}")
            continue
        }
        uploadedAny = true
        captionPending = false
        lastMessageId = (upload["message_id"] as? String) ?: lastMessageId
    }
    if (lastMessageId == null && !uploadedAny && textToSend.trim().isEmpty()) {
        return mapOf("error" to "No deliverable text or media remained after processing") +
            (if (warnings.isNotEmpty()) mapOf("warnings" to warnings) else emptyMap())
    }
    val result = mutableMapOf<String, Any?>(
        "success" to true, "platform" to "slack", "chat_id" to chatId, "message_id" to lastMessageId
    )
    if (warnings.isNotEmpty()) result["warnings"] = warnings
    return result
}

/**
 * Asal `_standalone_send` (Slack plugin) — text `chat.postMessage` se
 * (multi-workspace tokens, galat-workspace galti par agla token), media
 * `files_upload_v2` se.
 */
fun sendSlackStandalone(
    http: SendMessageHttp,
    multipartHttp: SendMessageMultipartHttp,
    putHttp: SendMessagePutHttp,
    tokens: List<String>,
    chatIdRaw: String,
    message: String,
    threadId: String? = null,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    caption: String? = null,
    unfurlKwargs: Map<String, Boolean> = emptyMap()
): Map<String, Any?> {
    if (tokens.isEmpty()) return sendError("Slack send failed: SLACK_BOT_TOKEN not configured")
    val token = tokens[0]
    var chatId = chatIdRaw
    // Slack bare user IDs (U.../W...) ko channel_not_found deta hai; pehle DM kholo.
    if (chatId.isNotEmpty() && (chatId[0] == 'U' || chatId[0] == 'W')) {
        var resolved: String? = null
        for (tok in tokens) {
            val (dmId, _) = resolveSlackUserTarget(http, tok, "user:$chatId")
            if (dmId != null) {
                resolved = dmId
                break
            }
        }
        if (resolved == null) {
            return sendError(
                "Slack user ID resolution failed for $chatId (conversations.open — check the bot's im:write scope)"
            )
        }
        chatId = resolved
    }
    val formatted = if (message.isNotEmpty()) formatSlackMrkdwn(message) else message
    val formattedCaption = if (!caption.isNullOrEmpty()) formatSlackMrkdwn(caption) else caption
    if (mediaFiles.isNotEmpty()) {
        return slackSendMedia(
            http, multipartHttp, putHttp, token, chatId, mediaFiles, threadId,
            formatted, formattedCaption, unfurlKwargs
        )
    }
    // --- Text-only path ---
    if (formatted.trim().isEmpty()) {
        return mapOf("success" to true, "platform" to "slack", "skipped" to "empty_text")
    }
    var lastError = "unknown"
    for (tok in tokens) {
        val data = slackJsonPost(http, tok, "chat.postMessage", slackPostKwargs(chatId, formatted, unfurlKwargs, threadId))
        if (data["ok"] == "true" || data["ok"] == true) {
            val raw = slackRawJsonObject(data)
            return mapOf(
                "success" to true, "platform" to "slack", "chat_id" to chatId,
                "message_id" to (raw?.get("ts")?.jsonPrimitive?.contentOrNull ?: "")
            )
        }
        lastError = (data["error"] as? String) ?: "unknown"
        if (lastError !in SLACK_WRONG_WORKSPACE_TOKEN_ERRORS) break
    }
    return sendError("Slack API error: $lastError")
}

// ===========================================================================
// Signal standalone sender (signal-cli JSON-RPC)
// ===========================================================================

/** Signal JSON-RPC POST — `(parsed-json, null)` ya `(null, error-dict)`. */
private fun signalRpcPost(
    http: SendMessageHttp,
    httpUrl: String,
    payload: Map<String, Any?>
): Map<String, Any?> {
    val body = mapToJsonObject(payload)
    val (status, respBody) = http.call(
        "POST", "$httpUrl/api/v1/rpc",
        mapOf("Content-Type" to "application/json"),
        sendJson.encodeToString(JsonObject.serializer(), body)
    )
    if (status !in 200..299) throw RuntimeException("Signal RPC HTTP $status: ${respBody.take(200)}")
    val obj = parseJsonObject(respBody) ?: return mapOf("error" to "Signal RPC: invalid JSON response")
    val out = jsonObjectToMap(obj).toMutableMap()
    out["__raw"] = respBody
    return out
}

/**
 * Asal `_signal_send_batch` — ek Signal batch scheduler ke neeche,
 * rate-limit retries samet: kamyabi par null, retries khatm hon par
 * False, non-rate-limit RPC galti par error dict.
 */
suspend fun signalSendBatch(
    post: suspend (List<String>, String) -> Map<String, Any?>,
    scheduler: SignalAttachmentScheduler,
    idx: Int,
    nBatches: Int,
    attBatch: List<String>,
    batchMessage: String
): Any? {
    val n = attBatch.size
    val maxAttempts = SIGNAL_RATE_LIMIT_MAX_ATTEMPTS
    for (attempt in 1..maxAttempts) {
        try {
            scheduler.acquire(n)
            val rpcT0 = System.nanoTime() / 1_000_000
            val data = post(attBatch, batchMessage)
            if (!data.containsKey("error")) {
                scheduler.reportRpcDuration((System.nanoTime() / 1_000_000 - rpcT0) / 1000.0, n)
                return null
            }
            val err = data["error"]
            if (!isSignalRateLimitError(err)) {
                return sendError("Signal RPC error on batch ${idx + 1}/$nBatches: $err")
            }
            val serverRetryAfter = extractRetryAfterSeconds(err)
            scheduler.feedback(serverRetryAfter, n)
            if (attempt >= maxAttempts) return false
        } catch (e: Exception) {
            if (attempt >= maxAttempts) return false
        }
    }
    return false
}

/**
 * Asal `_send_signal` — signal-cli JSON-RPC send; attachments
 * `SIGNAL_MAX_ATTACHMENTS_PER_MSG` ke batches me, scheduler se metered.
 */
suspend fun sendSignal(
    http: SendMessageHttp,
    extra: Map<String, Any?>,
    chatId: String,
    message: String,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    scheduler: SignalAttachmentScheduler = SignalSchedulerHolder.get()
): Map<String, Any?> {
    try {
        val httpUrl = (extra["http_url"] as? String ?: "http://127.0.0.1:8080").trimEnd('/')
        val account = (extra["account"] as? String) ?: ""
        if (account.isEmpty()) return sendError("Signal account not configured")
        val validMedia = mediaFiles
        val attachmentPaths = mutableListOf<String>()
        val missingWarnings = mutableListOf<String>()
        for ((mediaPath, _) in validMedia) {
            if (File(mediaPath).exists()) attachmentPaths.add(mediaPath)
            else missingWarnings.add("Signal media file not found, skipping: $mediaPath")
        }
        // Bina attachment bhi ek (text-only) batch banta hai; text sirf batch #0 par.
        val perBatch = SIGNAL_MAX_ATTACHMENTS_PER_MSG
        val attBatches = attachmentPaths.chunked(perBatch).ifEmpty { listOf(emptyList()) }
        val nBatches = attBatches.size
        val (plainText, textStyles) = markdownToSignal(message)
        val recipient: Map<String, Any?> = if (chatId.startsWith("group:")) {
            mapOf("groupId" to chatId.removePrefix("group:"))
        } else {
            mapOf("recipient" to listOf(chatId))
        }

        suspend fun rpcSend(text: String, idPrefix: String, attachments: List<String>? = null, styled: Boolean = false): Map<String, Any?> {
            val params = linkedMapOf<String, Any?>("account" to account, "message" to text)
            params.putAll(recipient)
            if (styled && text.isNotEmpty() && textStyles.isNotEmpty()) {
                if (textStyles.size == 1) params["textStyle"] = textStyles[0]
                else params["textStyles"] = textStyles
            }
            if (!attachments.isNullOrEmpty()) params["attachments"] = attachments
            val payload = mapOf<String, Any?>(
                "jsonrpc" to "2.0", "method" to "send", "params" to params,
                "id" to "${idPrefix}_${System.currentTimeMillis()}"
            )
            return signalRpcPost(http, httpUrl, payload)
        }

        suspend fun post(batchAttachments: List<String>, batchMessage: String): Map<String, Any?> {
            return rpcSend(batchMessage, "send", batchAttachments, styled = true)
        }

        val failedBatches = mutableListOf<Int>()
        for ((idx, attBatch) in attBatches.withIndex()) {
            val n = attBatch.size
            if (n > 0 && scheduler.estimateWait(n) >= SIGNAL_BATCH_PACING_NOTICE_THRESHOLD) {
                // User ko pacing notice (best-effort one-shot RPC).
                try {
                    rpcSend(
                        "(More images coming — pausing ~${formatSignalWait(scheduler.estimateWait(n))} " +
                            "for Signal rate limit, batch ${idx + 1}/$nBatches.)",
                        "notice"
                    )
                } catch (e: Exception) {
                }
            }
            val outcome = signalSendBatch({ a, m -> post(a, m) }, scheduler, idx, nBatches, attBatch, if (idx == 0) plainText else "")
            if (outcome === false) {
                failedBatches.add(idx + 1)
            } else if (outcome != null) {
                @Suppress("UNCHECKED_CAST")
                return outcome as Map<String, Any?>
            }
        }
        val warnings = mutableListOf<String>()
        if (attachmentPaths.size < validMedia.size) warnings.add("Some media files were skipped (not found on disk)")
        if (failedBatches.isNotEmpty()) {
            warnings.add("Signal rate-limited ${failedBatches.size} batch(es) (#${failedBatches.joinToString(", #")})")
        }
        if (failedBatches.isNotEmpty() && failedBatches.size == nBatches) {
            return sendError("Signal: every batch ($nBatches) hit rate limit; no attachments delivered")
        }
        // Tool transcripts/log consumers ke liye result-safe chat identifier.
        return sendSuccess(
            "signal",
            if (chatId.startsWith("group:")) "group:***" else chatId,
            warnings.ifEmpty { null }
        )
    } catch (e: Exception) {
        return sendError("Signal send failed: ${e.message}")
    }
}

 // ===========================================================================
 // BlueBubbles standalone sender (REST — BlueBubbles server)
 // ===========================================================================

const val BLUEBUBBLES_MAX_TEXT_LENGTH = 4000

/** Asal `_normalize_server_url` — trailing slash khatm, `http://` default. */
fun normalizeBlueBubblesServerUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "http://$trimmed"
}

private fun blueBubblesApiUrl(serverUrl: String, password: String, path: String): String {
    val sep = if ('?' in path) '&' else '?'
    return "$serverUrl$path$sep" + "password=" + java.net.URLEncoder.encode(password, "UTF-8")
}

/** BlueBubbles JSON POST — parsed dict; `data` field bhi khol kar dena. */
private fun blueBubblesApiPost(
    http: SendMessageHttp,
    serverUrl: String,
    password: String,
    path: String,
    payload: Map<String, Any?>
): Map<String, Any?> {
    val body = mapToJsonObject(payload)
    val (status, respBody) = http.call(
        "POST", blueBubblesApiUrl(serverUrl, password, path),
        mapOf("Content-Type" to "application/json"),
        sendJson.encodeToString(JsonObject.serializer(), body)
    )
    if (status !in 200..299) throw RuntimeException("BlueBubbles HTTP $status: ${respBody.take(200)}")
    val obj = parseJsonObject(respBody) ?: return mapOf("error" to "BlueBubbles: invalid JSON response")
    val out = jsonObjectToMap(obj).toMutableMap()
    out["__raw"] = respBody
    return out
}

/** BlueBubbles JSON GET — sirf query endpoint ke liye. */
private fun blueBubblesApiGet(
    http: SendMessageHttp,
    serverUrl: String,
    password: String,
    path: String
): Map<String, Any?> {
    val (status, respBody) = http.call(
        "GET", blueBubblesApiUrl(serverUrl, password, path),
        mapOf("Content-Type" to "application/json"), null
    )
    if (status !in 200..299) throw RuntimeException("BlueBubbles HTTP $status: ${respBody.take(200)}")
    val obj = parseJsonObject(respBody) ?: return mapOf("error" to "BlueBubbles: invalid JSON response")
    val out = jsonObjectToMap(obj).toMutableMap()
    out["__raw"] = respBody
    return out
}

/** Asal `BlueBubblesAdapter._resolve_chat_guid` — `/api/v1/chat/query` se pehle 500 me dhoondho. */
fun blueBubblesResolveChatGuid(http: SendMessageHttp, serverUrl: String, password: String, target: String): String? {
    var offset = 0
    while (offset < 500) {
        val resp = blueBubblesApiGet(
            http, serverUrl, password,
            "/api/v1/chat/query?limit=100&offset=$offset"
        )
        val raw = resp["__raw"] as? String ?: return null
        val data = parseJsonObject(raw)?.get("data")?.jsonArray ?: return null
        if (data.isEmpty()) return null
        for (chat in data) {
            val obj = chat.jsonObject
            val chatId = obj["chatIdentifier"]?.jsonPrimitive?.contentOrNull
                ?: obj["identifier"]?.jsonPrimitive?.contentOrNull
                ?: continue
            if (chatId == target) return obj["guid"]?.jsonPrimitive?.contentOrNull
        }
        offset += 100
    }
    return null
}

/**
 * Asal `_send_bluebubbles` — BlueBubbles REST se: pehle message text
 * paragraph-wise truncate, phir attachments multipart se.
 */
fun sendBlueBubbles(
    http: SendMessageHttp,
    multipartHttp: SendMessageMultipartHttp,
    extra: Map<String, Any?>,
    chatId: String,
    message: String,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    threadId: String? = null
): Map<String, Any?> {
    val serverUrlRaw = (extra["server_url"] as? String) ?: ""
    val password = (extra["password"] as? String) ?: ""
    if (serverUrlRaw.isEmpty() || password.isEmpty()) {
        return sendError("BlueBubbles server URL and password are required")
    }
    val serverUrl = normalizeBlueBubblesServerUrl(serverUrlRaw)
    return try {
        // Text: pehle paragraph boundary par, phir har paragraph MAX_TEXT_LENGTH par.
        // Adapter ka truncate pagination suffix `(i/N)` hata deta hai — bubbles khud flow karte hain.
        val paginationSuffix = Regex(" \\(\\d+/\\d+\\)\$")
        val allChunks = message.split(Regex("\\n\\s*\\n")).flatMap { para ->
            truncateMessage(para, BLUEBUBBLES_MAX_TEXT_LENGTH).map { paginationSuffix.replace(it, "") }
        }.filter { it.isNotEmpty() }
        var guid = blueBubblesResolveChatGuid(http, serverUrl, password, chatId)
        val warnings = mutableListOf<String>()
        var lastMessageId: String? = null
        var chunksToSend = allChunks
        if (guid == null) {
            val isAddress = (chatId.startsWith("+") && Regex("^\\+\\d+").containsMatchIn(chatId)) ||
                chatId.contains("@")
            if (isAddress && allChunks.isNotEmpty()) {
                // Naya chat banakar pehla chunk bhejo (asal `_create_chat_for_handle`);
                // baaki chunks ke liye guid dobara resolve karo.
                val created = blueBubblesApiPost(
                    http, serverUrl, password, "/api/v1/chat/new",
                    mapOf<String, Any?>(
                        "addresses" to listOf(chatId), "message" to allChunks[0],
                        "tempGuid" to "temp-${System.currentTimeMillis() / 1000.0}"
                    )
                )
                if (created["error"] != null) return created
                val raw = created["__raw"] as? String
                lastMessageId = parseJsonObject(raw ?: "")?.get("data")?.jsonObject
                    ?.get("guid")?.jsonPrimitive?.contentOrNull ?: lastMessageId
                chunksToSend = allChunks.drop(1)
                guid = blueBubblesResolveChatGuid(http, serverUrl, password, chatId)
                if (guid == null) {
                    // Chat ban gaya par guid abhi query me nahi dikha — pehla chunk deliver ho gaya.
                    if (mediaFiles.isEmpty()) {
                        return mapOf("success" to true, "platform" to "bluebubbles", "message_id" to lastMessageId)
                    }
                    return sendError("BlueBubbles chat not found for target: $chatId")
                }
            } else {
                return sendError("BlueBubbles chat not found for target: $chatId")
            }
        }
        val chatGuid = guid
        for (chunk in chunksToSend) {
            val payload = mapOf<String, Any?>(
                "chatGuid" to chatGuid, "tempGuid" to "temp-${System.currentTimeMillis() / 1000.0}", "message" to chunk
            )
            val posted = blueBubblesApiPost(http, serverUrl, password, "/api/v1/message/text", payload)
            if (posted["error"] != null) return posted
            val raw = posted["__raw"] as? String
            lastMessageId = parseJsonObject(raw ?: "")?.get("data")?.jsonObject
                ?.get("guid")?.jsonPrimitive?.contentOrNull ?: lastMessageId
        }
        for ((mediaPath, _) in mediaFiles) {
            if (!File(mediaPath).exists()) {
                warnings.add("Media file not found, skipping: $mediaPath")
                continue
            }
            val fields = mutableMapOf(
                "chatGuid" to chatGuid,
                "name" to File(mediaPath).name,
                "tempGuid" to java.util.UUID.randomUUID().toString().replace("-", "")
            )
            if (File(mediaPath).extension.lowercase() in setOf("mp3", "wav", "ogg", "m4a", "aac", "flac", "amr")) {
                fields["isAudioMessage"] = "true"
            }
            val (status, respBody) = multipartHttp.postMultipart(
                blueBubblesApiUrl(serverUrl, password, "/api/v1/message/attachment"),
                emptyMap(), fields, mapOf("attachment" to File(mediaPath))
            )
            if (status !in 200..299) {
                warnings.add("BlueBubbles media failed for $mediaPath: HTTP $status")
                continue
            }
            val raw = parseJsonObject(respBody)
            lastMessageId = raw?.get("data")?.jsonObject?.get("guid")?.jsonPrimitive?.contentOrNull ?: lastMessageId
        }
        val result = mutableMapOf<String, Any?>(
            "success" to true, "platform" to "bluebubbles", "chat_id" to chatId, "message_id" to lastMessageId
        )
        if (warnings.isNotEmpty()) result["warnings"] = warnings
        result
    } catch (e: Exception) {
        sendError("BlueBubbles send failed: ${e.message}")
    }
}

// ===========================================================================
// QQBot standalone sender (QQ Open Platform REST)
// ===========================================================================

const val QQBOT_API_BASE = "https://api.sgroup.qq.com"
const val QQBOT_FILE_UPLOAD_TIMEOUT = 120.0
const val QQBOT_MAX_MESSAGE_LENGTH = 4000
const val QQBOT_MSG_TYPE_MEDIA = 7
const val QQBOT_MD5_10M_BYTES = 10_002_432L

/** Asal `_QQBOT_FILE_TYPES` — IMAGE=1, VIDEO=2, VOICE=3, FILE=4. */
fun qqBotMediaFileType(ext: String, isVoice: Boolean): Int {
    val lower = ext.lowercase()
    return when {
        isVoice || lower in setOf("amr", "silk", "mp3") -> 3 // VOICE
        lower in setOf("jpg", "jpeg", "png", "gif", "webp") -> 1 // IMAGE
        lower in setOf("mp4", "mov", "avi", "mkv") -> 2 // VIDEO
        lower in setOf("wav", "ogg", "flac", "aac", "m4a") -> 3 // VOICE (audio → VOICE)
        else -> 4 // FILE
    }
}

/** QQBot API POST — 4xx+ par RuntimeError (asal `_qqbot_api_json`). */
private fun qqBotApiJson(
    http: SendMessageHttp,
    token: String,
    path: String,
    payload: Map<String, Any?>
): Map<String, Any?> {
    val body = mapToJsonObject(payload)
    val (status, respBody) = http.call(
        "POST", "$QQBOT_API_BASE$path",
        mapOf("Authorization" to "QQBot $token", "Content-Type" to "application/json"),
        sendJson.encodeToString(JsonObject.serializer(), body)
    )
    if (status >= 400) {
        val obj = parseJsonObject(respBody)
        val msg = obj?.get("message")?.jsonPrimitive?.contentOrNull ?: respBody.take(200)
        throw RuntimeException("QQ Bot API error [$status] $path: $msg")
    }
    val obj = parseJsonObject(respBody) ?: return emptyMap()
    val out = jsonObjectToMap(obj).toMutableMap()
    out["__raw"] = respBody
    return out
}

/** Asal `_qqbot_extract_file_info` — upload["file_info"] ya upload["data"]["file_info"]. */
private fun qqBotExtractFileInfo(upload: Map<String, Any?>): Map<String, Any?>? {
    val raw = upload["__raw"] as? String ?: return null
    val obj = parseJsonObject(raw) ?: return null
    val fileInfo = obj["file_info"]?.jsonObject ?: obj["data"]?.jsonObject?.get("file_info")?.jsonObject
    if (fileInfo == null) return null
    val out = mutableMapOf<String, Any?>()
    for ((k, v) in fileInfo) out[k] = v.toString()
    return out
}

/** Asal `_qqbot_upload_url` — server-hosted media URL upload. */
fun qqBotUploadUrl(
    http: SendMessageHttp,
    token: String,
    fileType: Int,
    fileName: String,
    url: String,
    isGroup: Boolean,
    peerId: String
): Map<String, Any?> {
    val path = if (isGroup) "/v2/groups/$peerId/files" else "/v2/users/$peerId/files"
    val payload = mutableMapOf<String, Any?>("file_type" to fileType, "srv_send_msg" to false, "url" to url)
    if (fileType == 4 && fileName.isNotEmpty()) payload["file_name"] = fileName
    return qqBotApiJson(http, token, path, payload)
}

/**
 * Asal `_QQBotChunkedUploader` — local file chunked upload:
 * upload_prepare → part PUT (presigned COS URLs) → upload_part_finish
 * → files endpoint par complete. MD5/SHA1 + 10M-window MD5.
 */
class QqBotChunkedUploader(
    private val http: SendMessageHttp,
    private val putHttp: SendMessagePutHttp,
    private val token: String,
    private val filePath: String,
    private val fileType: Int,
    private val isGroup: Boolean,
    private val peerId: String
) {
    private fun md5Hex(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun sha1Hex(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun readWhole(): ByteArray = File(filePath).readBytes()

    private fun parsePartInfo(raw: String): List<Map<String, Any?>> {
        val obj = parseJsonObject(raw) ?: return emptyList()
        val parts = obj["parts"]?.jsonArray ?: obj["data"]?.jsonObject?.get("parts")?.jsonArray ?: return emptyList()
        return parts.map { part ->
            val po = part.jsonObject
            val out = mutableMapOf<String, Any?>()
            for ((k, v) in po) out[k] = jsonElementToAny(v)
            out
        }
    }

    fun upload(): Map<String, Any?> {
        val file = File(filePath)
        if (!file.exists()) throw RuntimeException("QQBot: media file not found: $filePath")
        val fileBytes = readWhole()
        val fileName = file.name
        val fileSize = fileBytes.size.toLong()
        val preparePath = if (isGroup) "/v2/groups/$peerId/upload_prepare" else "/v2/users/$peerId/upload_prepare"
        val prepare = qqBotApiJson(
            http, token, preparePath,
            mapOf(
                "file_type" to fileType, "file_name" to fileName, "file_size" to fileSize,
                "md5" to md5Hex(fileBytes), "sha1" to sha1Hex(fileBytes),
                "md5_10m" to md5Hex(fileBytes.take(QQBOT_MD5_10M_BYTES.toInt()).toByteArray())
            )
        )
        val raw = prepare["__raw"] as? String ?: ""
        val prepareObj = parseJsonObject(raw) ?: throw RuntimeException("QQBot upload_prepare: invalid JSON")
        val uploadId = prepareObj["upload_id"]?.jsonPrimitive?.contentOrNull
            ?: prepareObj["data"]?.jsonObject?.get("upload_id")?.jsonPrimitive?.contentOrNull
            ?: throw RuntimeException("QQBot upload_prepare did not return an upload_id")
        val blockSize = (prepareObj["block_size"]?.jsonPrimitive?.contentOrNull
            ?: prepareObj["data"]?.jsonObject?.get("block_size")?.jsonPrimitive?.contentOrNull
            ?: "0").toLongOrNull() ?: 0L
        // NOTE: asal default concurrency 1 hai — part uploads sequential hote hain
        // (prepare.concurrency > 1 hone par bhi is port me sequential hi).
        val parts = parsePartInfo(raw)
        if (parts.isEmpty()) throw RuntimeException("QQBot upload_prepare did not return any parts")
        // Part uploads — asal default concurrency 1 (sequential); parallel path sirf prepare.concurrency > 1 par.
        for (part in parts) {
            val partIndex = (part["part_index"] ?: part["index"] ?: "0").toString().toIntOrNull() ?: 0
            val presignedUrl = part["presigned_url"] as? String ?: part["url"] as? String ?: ""
            val partBlockSize = (part["block_size"] as? String)?.toLongOrNull() ?: blockSize
            val offset = (partIndex - 1) * blockSize
            val length = minOf(partBlockSize, fileSize - offset)
            val chunk = fileBytes.copyOfRange(offset.toInt(), (offset + length).toInt())
            var lastErr: Exception? = null
            for (attempt in 0..2) {
                try {
                    val status = putHttp.put(
                        presignedUrl, chunk, mapOf("Content-Type" to "application/octet-stream")
                    )
                    if (status !in 200..299) throw RuntimeException("part PUT HTTP $status")
                    lastErr = null
                    break
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            if (lastErr != null) throw lastErr
            // upload_part_finish — biz code 40093001 par retry.
            val finishPath = if (isGroup) "/v2/groups/$peerId/upload_part_finish" else "/v2/users/$peerId/upload_part_finish"
            var finished = false
            var lastBizErr: Exception? = null
            for (attempt in 0..2) {
                try {
                    qqBotApiJson(
                        http, token, finishPath,
                        mapOf(
                            "upload_id" to uploadId, "part_index" to partIndex,
                            "block_size" to partBlockSize, "md5" to md5Hex(chunk)
                        )
                    )
                    finished = true
                    break
                } catch (e: RuntimeException) {
                    if ("40093001" in (e.message ?: "")) {
                        lastBizErr = e
                        continue
                    }
                    throw e
                }
            }
            if (!finished) throw (lastBizErr ?: RuntimeException("QQBot part finish failed"))
        }
        // Complete — asal: max 2 retries, base delay 2s.
        val completePath = if (isGroup) "/v2/groups/$peerId/files" else "/v2/users/$peerId/files"
        var lastErr: Exception? = null
        for (attempt in 0..2) {
            try {
                return qqBotApiJson(http, token, completePath, mapOf("upload_id" to uploadId))
            } catch (e: RuntimeException) {
                lastErr = e
            }
        }
        throw (lastErr ?: RuntimeException("QQBot complete upload failed"))
    }
}

/** Asal `_qqbot_send_text_message` — channel → c2c → group, pehli 2xx jeet. */
fun qqBotSendTextMessage(
    http: SendMessageHttp,
    token: String,
    chatId: String,
    message: String,
    threadId: String? = null
): Map<String, Any?> {
    val payload = mapOf<String, Any?>("content" to message.take(QQBOT_MAX_MESSAGE_LENGTH), "msg_type" to 0)
    val attempts = mutableListOf<String>()
    for ((label, path) in listOf(
        "channel" to "/channels/$chatId/messages",
        "c2c" to "/v2/users/$chatId/messages",
        "group" to "/v2/groups/$chatId/messages"
    )) {
        try {
            val resp = qqBotApiJson(http, token, path, payload)
            val raw = resp["__raw"] as? String ?: ""
            val messageId = parseJsonObject(raw)?.get("id")?.jsonPrimitive?.contentOrNull ?: ""
            return sendSuccess("qqbot", chatId, null, "message_id" to messageId)
        } catch (e: Exception) {
            attempts.add("$label=${e.message}")
        }
    }
    return sendError("QQBot send failed: ${attempts.joinToString(" ")}")
}

/** Asal `_qqbot_send_media_message` — msg_type 7 + file_info + caption (msg_seq millis % 1e9). */
fun qqBotSendMediaMessage(
    http: SendMessageHttp,
    token: String,
    fileInfo: Map<String, Any?>,
    caption: String? = null,
    isGroup: Boolean = false,
    peerId: String = ""
): Map<String, Any?> {
    val path = if (isGroup) "/v2/groups/$peerId/messages" else "/v2/users/$peerId/messages"
    val payload = mutableMapOf<String, Any?>(
        "msg_type" to QQBOT_MSG_TYPE_MEDIA,
        "media" to mapOf("file_info" to fileInfo),
        "msg_seq" to (System.currentTimeMillis() % 1_000_000_000).toInt()
    )
    if (!caption.isNullOrEmpty()) payload["content"] = caption.trim().take(QQBOT_MAX_MESSAGE_LENGTH)
    val resp = qqBotApiJson(http, token, path, payload)
    val raw = resp["__raw"] as? String ?: ""
    val messageId = parseJsonObject(raw)?.get("id")?.jsonPrimitive?.contentOrNull ?: ""
    return sendSuccess("qqbot", peerId, null, "message_id" to messageId)
}

/**
 * Asal `_send_qqbot` — token (getAppAccessToken), text pehle, phir
 * har media (URL ya chunked local upload) c2c-then-group.
 */
fun sendQqBot(
    http: SendMessageHttp,
    putHttp: SendMessagePutHttp,
    extra: Map<String, Any?>,
    chatId: String,
    message: String,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    caption: String? = null
): Map<String, Any?> {
    try {
        val appId = (extra["app_id"] as? String) ?: ""
        val secret = (extra["client_secret"] as? String) ?: ""
        if (appId.isEmpty() || secret.isEmpty()) {
            return sendError("QQBot: QQ_APP_ID / QQ_CLIENT_SECRET not configured.")
        }
        val (tokenStatus, tokenBody) = http.call(
            "POST", "https://bots.qq.com/app/getAppAccessToken",
            mapOf("Content-Type" to "application/json"),
            """{"appId":"$appId","clientSecret":"$secret"}"""
        )
        if (tokenStatus !in 200..299) return sendError("QQBot token request failed: $tokenStatus")
        val token = parseJsonObject(tokenBody)?.get("access_token")?.jsonPrimitive?.contentOrNull
            ?: return sendError("QQBot token request did not return an access_token")
        val warnings = mutableListOf<String>()
        val hasMedia = mediaFiles.isNotEmpty()
        if (hasMedia) {
            if (message.isNotEmpty() && caption.isNullOrEmpty()) {
                val textResult = qqBotSendTextMessage(http, token, chatId, message)
                if (textResult["error"] != null) return textResult
            }
            var lastResult: Map<String, Any?>? = null
            for ((index, media) in mediaFiles.withIndex()) {
                val (mediaPath, isVoice) = media
                val ext = File(mediaPath).extension
                val fileType = qqBotMediaFileType(ext, isVoice)
                try {
                    var upload: Map<String, Any?>? = null
                    val isUrl = mediaPath.startsWith("http://") || mediaPath.startsWith("https://")
                    if (isUrl) {
                        upload = qqBotUploadUrl(http, token, fileType, File(mediaPath).name, mediaPath, false, chatId)
                    } else {
                        if (!File(mediaPath).exists()) {
                            warnings.add("Media file not found, skipping: $mediaPath")
                            continue
                        }
                        upload = QqBotChunkedUploader(http, putHttp, token, mediaPath, fileType, false, chatId).upload()
                    }
                    val fileInfo = upload?.let { qqBotExtractFileInfo(it) }
                    if (fileInfo == null) {
                        warnings.add("QQBot upload did not return file_info for $mediaPath")
                        continue
                    }
                    val mediaCaption = if (index == 0) (caption ?: "") else ""
                    lastResult = qqBotSendMediaMessage(http, token, fileInfo, mediaCaption, false, chatId)
                    if (lastResult["error"] != null) {
                        warnings.add("QQBot media send failed for $mediaPath: ${lastResult["error"]}")
                        lastResult = null
                    }
                } catch (e: Exception) {
                    warnings.add("QQBot media send failed for $mediaPath: ${e.message}")
                }
            }
            if (lastResult == null) {
                val fallbackText = message.ifEmpty { caption ?: "" }
                if (fallbackText.isEmpty()) {
                    return sendError("QQBot: no deliverable media attachments") +
                        (if (warnings.isNotEmpty()) mapOf("warnings" to warnings) else emptyMap())
                }
                val textResult = qqBotSendTextMessage(http, token, chatId, fallbackText)
                if (textResult["error"] != null) {
                    return textResult + (if (warnings.isNotEmpty()) mapOf("warnings" to warnings) else emptyMap())
                }
                return textResult + (if (warnings.isNotEmpty()) mapOf("warnings" to warnings) else emptyMap())
            }
            return lastResult + (if (warnings.isNotEmpty()) mapOf("warnings" to warnings) else emptyMap())
        }
        return qqBotSendTextMessage(http, token, chatId, message)
    } catch (e: Exception) {
        return sendError("QQBot send failed: ${e.message}")
    }
}

// ===========================================================================
// Routing — _send_to_platform / _send_chunks / _send_live_adapter_media
// ===========================================================================

/** Asal `_PLUGIN_STANDALONE_MEDIA` — plugin standalone media delivery table. */
data class PluginStandaloneMediaSpec(
    val label: String,
    val discover: Boolean,
    val captionable: Boolean,
    val emptyMedia: List<Pair<String, Boolean>>?,
    val passForce: Boolean
)

val PLUGIN_STANDALONE_MEDIA: Map<String, PluginStandaloneMediaSpec> = mapOf(
    "discord" to PluginStandaloneMediaSpec("Discord", discover = false, captionable = true, emptyMedia = emptyList(), passForce = false),
    "feishu" to PluginStandaloneMediaSpec("Feishu", discover = true, captionable = false, emptyMedia = null, passForce = false),
    "slack" to PluginStandaloneMediaSpec("Slack", discover = true, captionable = true, emptyMedia = emptyList(), passForce = false),
    "whatsapp" to PluginStandaloneMediaSpec("WhatsApp", discover = true, captionable = true, emptyMedia = null, passForce = true)
)

/** Asal `_TEXT_SENDERS` — registry standalone ya dedicated senders se text-only bhejte hain. */
val TEXT_SENDERS: Set<String> = setOf(
    "whatsapp", "email", "sms", "dingtalk", "feishu", "wecom", "signal", "bluebubbles", "qqbot", "yuanbao"
)

/** Thread id ko adapter metadata me daalo — `MessagingAdapter.send` ka teesra arg metadata hai. */
fun threadMetadata(threadId: String?): Map<String, Any?>? =
    if (threadId != null) mapOf("thread_id" to threadId) else null

/**
 * Asal `_send_live_adapter_media` — live gateway adapter se media:
 * caption split → pehle alag text → har file adapter method se.
 * Adapter method stub ho (supportsMedia false) toh unsupported error, no-op nahi.
 */
suspend fun sendLiveAdapterMedia(
    adapter: MessagingAdapter,
    chatId: String,
    message: String,
    mediaFiles: List<Pair<String, Boolean>>,
    threadId: String? = null,
    forceDocument: Boolean = false
): Map<String, Any?> {
    val (caption, separateText) = mediaCaptionSplit(message, mediaFiles, maxCaptionLen = 4096)
    if (separateText.trim().isNotEmpty()) {
        val textResult = adapter.send(chatId, separateText, threadMetadata(threadId))
        if (textResult.success != true) {
            return sendError("Adapter send failed: ${textResult.error}")
        }
    }
    var lastResult: AdapterSendResult? = null
    for ((index, media) in mediaFiles.withIndex()) {
        val (mediaPath, isVoice) = media
        if (mediaPath.isEmpty()) return sendError("Media file not specified for ${index + 1}/${mediaFiles.size}")
        val mediaFile = File(mediaPath)
        if (!mediaFile.exists()) return sendError("Media file not found: $mediaPath")
        val ext = mediaFile.extension
        val (method, kind) = adapterMediaMethod(ext, isVoice, forceDocument)
        val methodEnum = when (method) {
            "send_image_file" -> AdapterMediaMethod.SEND_IMAGE_FILE
            "send_video" -> AdapterMediaMethod.SEND_VIDEO
            "send_voice" -> AdapterMediaMethod.SEND_VOICE
            else -> AdapterMediaMethod.SEND_DOCUMENT
        }
        if (!adapter.supportsMedia(methodEnum)) {
            return sendError("Live adapter does not implement native $kind delivery; media file ${index + 1}/${mediaFiles.size} was not sent")
        }
        val mediaCaption = if (index == 0) caption else null
        val result = when (methodEnum) {
            AdapterMediaMethod.SEND_IMAGE_FILE -> adapter.sendImageFile(chatId, mediaPath, mediaCaption, threadId)
            AdapterMediaMethod.SEND_VIDEO -> adapter.sendVideo(chatId, mediaPath, mediaCaption, threadId)
            AdapterMediaMethod.SEND_VOICE -> adapter.sendVoice(chatId, mediaPath, mediaCaption, threadId)
            AdapterMediaMethod.SEND_DOCUMENT -> adapter.sendDocument(chatId, mediaPath, mediaCaption, threadId)
        }
        if (result.success != true) {
            return sendError("Adapter media send failed after $index/${mediaFiles.size} files: ${result.error}")
        }
        lastResult = result
    }
    if (lastResult == null) return sendError(NO_DELIVERABLE)
    return mapOf("success" to true, "message_id" to lastResult.messageId, "media_delivered" to true)
}

/** Asal `_via_adapter_route` — live adapter, warna registry standalone, warna error. */
suspend fun sendViaAdapter(
    registry: SendMessagePlatformRegistry,
    liveLookup: LiveAdapterLookup?,
    pconfig: SendPlatformConfig,
    platform: String,
    chatId: String,
    message: String,
    threadId: String? = null,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    forceDocument: Boolean = false
): Map<String, Any?> {
    val liveAdapter = liveLookup?.adapter(platform)
    if (liveAdapter != null) {
        return if (mediaFiles.isEmpty()) {
            val result = liveAdapter.send(chatId, message, threadMetadata(threadId))
            if (result.success == true) sendSuccess(platform, chatId, null, "message_id" to result.messageId)
            else sendError(result.error ?: "Adapter send failed")
        } else {
            sendLiveAdapterMedia(liveAdapter, chatId, message, mediaFiles, threadId, forceDocument)
        }
    }
    val entry = registry.entry(platform)
    val sender = entry?.sendMessageHandler
    if (sender != null) {
        return try {
            sender(pconfig, chatId, message, threadId, mediaFiles, null, forceDocument)
        } catch (e: Exception) {
            sendError("Standalone send failed: ${e.message}")
        }
    }
    return sendError(
        "No live adapter for platform '$platform'. Is the gateway running with this platform connected? " +
            "For out-of-process delivery (e.g. cron in a separate process), the platform plugin must register a standalone_sender_fn on its PlatformEntry."
    )
}

/**
 * Asal `_send_plugin_standalone` — plugin standalone sender se:
 * captionable → pehle caption + media, warna chunk-wise.
 */
suspend fun sendPluginStandalone(
    registry: SendMessagePlatformRegistry,
    liveLookup: LiveAdapterLookup?,
    pconfig: SendPlatformConfig,
    platform: String,
    chatId: String,
    chunks: List<String>,
    threadId: String? = null,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    forceDocument: Boolean = false,
    mentions: List<String> = emptyList(),
    platformMaxLength: Int? = null
): Map<String, Any?> {
    val spec = PLUGIN_STANDALONE_MEDIA[platform]
        ?: return sendError("Unknown plugin standalone platform: $platform")
    val entry = registry.entry(platform)
    val sender = entry?.sendMessageHandler
        ?: return sendError("No standalone sender for platform '$platform'")

    fun sendOne(chunk: String, isLast: Boolean, caption: String? = null): Map<String, Any?> {
        val files = if (isLast) mediaFiles else (spec.emptyMedia ?: emptyList())
        return try {
            sender(pconfig, chatId, chunk, threadId, files, caption, forceDocument)
        } catch (e: Exception) {
            sendError("Standalone send failed: ${e.message}")
        }
    }

    if (spec.captionable) {
        val (caption, _) = mediaCaptionSplit(chunks.joinToString("\n"), mediaFiles, maxCaptionLen = platformMaxLength ?: 4096)
        if (caption != null) {
            return sendOne("", true, caption)
        }
    }
    return sendChunks(chunks) { chunk, isLast -> sendOne(chunk, isLast) }
}

/** Asal `_send_chunks` — chunks order se, pehli galti par ruko, warna aakhri result. */
suspend fun sendChunks(
    chunks: List<String>,
    sendOne: suspend (String, Boolean) -> Map<String, Any?>
): Map<String, Any?> {
    var lastResult: Map<String, Any?> = mapOf("success" to true)
    for ((index, chunk) in chunks.withIndex()) {
        val result = sendOne(chunk, index == chunks.lastIndex)
        if (result["error"] != null) return result
        lastResult = result
    }
    return lastResult
}

/** Asal `_platform_max_length` — Signal 8000 (fallback), warna registry max, warna null. */
fun platformMaxLength(
    registry: SendMessagePlatformRegistry,
    platform: String,
    extra: Map<String, Any?> = emptyMap()
): Int? {
    if (platform == "signal") return SIGNAL_MAX_MESSAGE_LENGTH
    val entry = registry.entry(platform)
    val max = entry?.maxMessageLength
    if (max != null && max > 0) return max
    return null
}

/** Asal `_CHUNKED_ROUTES` — (media_required, sender-kind) table. */
val CHUNKED_ROUTES: Map<String, Pair<Boolean, String>> = mapOf(
    "matrix" to (false to "matrix"),
    "signal" to (true to "signal"),
    "yuanbao" to (true to "yuanbao"),
    "slack" to (false to "slack"),
    "wecom" to (true to "wecom")
)

/**
 * Asal `_send_to_platform` — pura dispatch: weixin pehle, Telegram,
 * plugin standalone media, chunked routes, QQBot media, generic text-only.
 */
suspend fun sendToPlatform(
    registry: SendMessagePlatformRegistry,
    liveLookup: LiveAdapterLookup?,
    http: SendMessageHttp,
    multipartHttp: SendMessageMultipartHttp,
    putHttp: SendMessagePutHttp,
    pconfig: SendPlatformConfig,
    platform: String,
    chatId: String,
    message: String,
    threadId: String? = null,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    forceDocument: Boolean = false,
    mentions: List<String> = emptyList()
): Map<String, Any?> {
    val maxLen = platformMaxLength(registry, platform, pconfig.extra)
    val chunks = if (maxLen != null) truncateMessage(message, maxLen) else listOf(message)
    val hasMedia = mediaFiles.isNotEmpty()

    // --- Weixin: pehle (live adapter hi) ---
    if (platform == "weixin") {
        val adapter = liveLookup?.adapter("weixin")
        if (adapter == null) return sendError("Weixin adapter not available.")
        return if (hasMedia) sendLiveAdapterMedia(adapter, chatId, message, mediaFiles, threadId, forceDocument)
        else {
            val result = adapter.send(chatId, message, threadMetadata(threadId))
            if (result.success == true) sendSuccess("weixin", chatId, null, "message_id" to result.messageId)
            else sendError(result.error ?: "Weixin send failed")
        }
    }

    // --- Telegram: chunks khud bhejta hai ---
    if (platform == "telegram") {
        val token = pconfig.token
        if (token.isNullOrEmpty()) return sendError("Telegram send failed: TELEGRAM_BOT_TOKEN not configured")
        return sendTelegram(http, multipartHttp, token, chatId, message, mediaFiles, threadId, forceDocument = forceDocument)
    }

    // --- Plugin standalone media (Discord / WhatsApp+mentions / media wale plugins) ---
    if (platform == "discord" ||
        (platform == "whatsapp" && mentions.isNotEmpty()) ||
        (hasMedia && platform in PLUGIN_STANDALONE_MEDIA)
    ) {
        return sendPluginStandalone(
            registry, liveLookup, pconfig, platform, chatId, chunks, threadId,
            mediaFiles, forceDocument, mentions, maxLen
        )
    }

    // --- Chunked routes ---
    val route = CHUNKED_ROUTES[platform]
    if (route != null && (hasMedia || !route.first)) {
        val kind = route.second
        suspend fun sendOne(chunk: String, isLast: Boolean): Map<String, Any?> {
            val files = if (isLast) mediaFiles else emptyList()
            return when (kind) {
                "signal" -> sendSignal(http, pconfig.extra, chatId, chunk, files)
                "matrix" -> sendMatrixViaAdapter(registry, liveLookup, pconfig, chatId, chunk, threadId, files, forceDocument)
                "yuanbao" -> {
                    val adapter = liveLookup?.adapter("yuanbao")
                    if (adapter == null) sendError("Yuanbao adapter is not running. Start the gateway with yuanbao platform enabled first.")
                    else if (files.isEmpty()) {
                        val result = adapter.send(chatId, chunk, threadMetadata(threadId))
                        if (result.success == true) sendSuccess("yuanbao", chatId, null, "message_id" to result.messageId)
                        else sendError(result.error ?: "Yuanbao send failed")
                    } else sendLiveAdapterMedia(adapter, chatId, chunk, files, threadId, forceDocument)
                }
                "slack", "wecom" -> sendViaAdapter(registry, liveLookup, pconfig, kind, chatId, chunk, threadId, files, forceDocument)
                else -> sendError("Unknown chunked route: $kind")
            }
        }
        return sendChunks(chunks) { chunk, isLast -> sendOne(chunk, isLast) }
    }

    // --- QQBot + media ---
    if (platform == "qqbot" && hasMedia) {
        val (caption, _) = mediaCaptionSplit(message, mediaFiles, maxCaptionLen = 4096)
        if (caption != null) {
            return sendQqBot(http, putHttp, pconfig.extra, chatId, "", mediaFiles, caption)
        }
        return sendChunks(chunks) { chunk, isLast ->
            sendQqBot(http, putHttp, pconfig.extra, chatId, chunk, if (isLast) mediaFiles else emptyList())
        }
    }

    // --- Generic text-only ---
    val warnings = mutableListOf<String>()
    if (hasMedia && platform != "buzz") {
        if (message.trim().isEmpty()) {
            return sendError("send_message MEDIA delivery is currently only supported for ${PLUGIN_STANDALONE_MEDIA.keys.joinToString(", ")}; target $platform had only media attachments")
        }
        val note = when (platform) {
            "whatsapp" -> "whatsapp only supports media delivery via its live adapter or plugin standalone sender"
            "signal" -> "signal only supports media delivery via its JSON-RPC sender (is it configured?)"
            "bluebubbles" -> "bluebubbles only supports media delivery via its live adapter"
            "qqbot" -> "qqbot only supports media delivery via its REST sender"
            else -> "$platform does not support media delivery"
        }
        warnings.add(note)
    }
    val textResult: Map<String, Any?> = when (platform) {
        "signal" -> sendSignal(http, pconfig.extra, chatId, message, emptyList())
        "bluebubbles" -> sendBlueBubbles(http, multipartHttp, pconfig.extra, chatId, message, emptyList(), threadId)
        "qqbot" -> sendQqBot(http, putHttp, pconfig.extra, chatId, message)
        "yuanbao" -> {
            val adapter = liveLookup?.adapter("yuanbao")
            if (adapter == null) sendError("Yuanbao adapter is not running. Start the gateway with yuanbao platform enabled first.")
            else {
                val result = adapter.send(chatId, message, threadMetadata(threadId))
                if (result.success == true) sendSuccess("yuanbao", chatId, null, "message_id" to result.messageId)
                else sendError(result.error ?: "Yuanbao send failed")
            }
        }
        "whatsapp", "email", "sms", "dingtalk", "feishu", "wecom" -> {
            val entry = registry.entry(platform)
            val sender = entry?.sendMessageHandler
            if (sender == null) sendError("No standalone sender for platform '$platform'")
            else try {
                sender(pconfig, chatId, message, threadId, emptyList(), null, forceDocument)
            } catch (e: Exception) {
                sendError("Standalone send failed: ${e.message}")
            }
        }
        else -> {
            val entry = registry.entry(platform)
            val sender = entry?.sendMessageHandler
            if (sender != null) {
                try {
                    sender(pconfig, chatId, message, threadId, emptyList(), null, forceDocument)
                } catch (e: Exception) {
                    sendError("Standalone send failed: ${e.message}")
                }
            } else {
                sendViaAdapter(registry, liveLookup, pconfig, platform, chatId, message, threadId, emptyList(), forceDocument)
            }
        }
    }
    if (warnings.isNotEmpty() && textResult["success"] == true) {
        val withWarnings = textResult.toMutableMap()
        val existing = (textResult["warnings"] as? List<*>)?.map { it.toString() } ?: emptyList()
        withWarnings["warnings"] = existing + warnings
        return withWarnings
    }
    return textResult
}

/** Asal `_send_matrix_via_adapter` — live adapter, warna ephemeral connect (Android par nahi). */
suspend fun sendMatrixViaAdapter(
    registry: SendMessagePlatformRegistry,
    liveLookup: LiveAdapterLookup?,
    pconfig: SendPlatformConfig,
    chatId: String,
    message: String,
    threadId: String? = null,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    forceDocument: Boolean = false
): Map<String, Any?> {
    val adapter = liveLookup?.adapter("matrix")
    if (adapter == null) {
        return sendError("Matrix send requires a live gateway adapter (ephemeral E2EE connect is not available on Android)")
    }
    return if (mediaFiles.isEmpty()) {
        val result = adapter.send(chatId, message, threadMetadata(threadId))
        if (result.success == true) sendSuccess("matrix", chatId, null, "message_id" to result.messageId)
        else sendError(result.error ?: "Matrix send failed")
    } else {
        sendLiveAdapterMedia(adapter, chatId, message, mediaFiles, threadId, forceDocument)
    }
}
