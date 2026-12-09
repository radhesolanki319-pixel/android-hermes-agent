package com.hermes.agent.plugins.platforms.whatsapp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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

// WhatsApp Cloud API (Meta Graph) client — asal `whatsapp_cloud.py`
// ke httpx hissa ka seedha OkHttp roop (Telegram ke
// `TelegramApiClient` jaisa).
//
// Base: `https://graph.facebook.com/<apiVersion>/<phoneNumberId>/`.
// Access token sirf memory me rehta hai — Keystore/config se aata
// hai, kabhi file ya log me nahi likha jata; galti wale text se
// token hata kar hi log kiya jata hai.

/** Graph API host — asal `GRAPH_API_BASE`. */
const val WHATSAPP_GRAPH_API_HOST = "graph.facebook.com"

/** Media size caps — asal `_MEDIA_SIZE_LIMITS` (local refuse, round-trip nahi). */
val WHATSAPP_CLOUD_MEDIA_SIZE_LIMITS = mapOf(
    "image" to 5L * 1024 * 1024,
    "video" to 16L * 1024 * 1024,
    "audio" to 16L * 1024 * 1024,
    "document" to 100L * 1024 * 1024,
    "sticker" to 100L * 1024
)

/** Mime guess na ho toh default — asal `_DEFAULT_MIME`. */
val WHATSAPP_CLOUD_DEFAULT_MIME = mapOf(
    "image" to "image/jpeg",
    "video" to "video/mp4",
    "audio" to "audio/mpeg",
    "document" to "application/octet-stream",
    "sticker" to "image/webp"
)

/** Graph call ka natija — kamyab JSON ya typed galti. */
sealed class WhatsAppGraphResult {
    data class Ok(val body: JsonObject) : WhatsAppGraphResult()
    data class Error(val error: WhatsAppGraphError) : WhatsAppGraphResult()
}

/** Graph galti — asal `_response_error` ka roop. */
data class WhatsAppGraphError(val httpStatus: Int, val code: Int?, val description: String) {
    companion object {
        /** Asal `_response_error`: `{"error": {"message", "code"}}` parse karo. */
        fun fromBody(status: Int, body: String): WhatsAppGraphError {
            val root = runCatching {
                WhatsAppJson.parseToJsonElement(body) as? JsonObject
            }.getOrNull()
            val err = root?.get("error")?.jsonObject
            val message = err?.get("message")?.jsonPrimitive?.contentOrNull
                ?: body.take(500).ifEmpty { "unknown error" }
            val code = err?.get("code")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val description = if (code != null) {
                "graph error $code (HTTP $status): $message"
            } else {
                "HTTP $status: $message"
            }
            return WhatsAppGraphError(status, code, description)
        }
    }

    /** 429 / 5xx = retry ke layak (transient). */
    val isRetryable: Boolean get() = httpStatus == 429 || httpStatus >= 500
    /** 401/403 = token/config galti — retry bekaar. */
    val isAuthError: Boolean get() = httpStatus == 401 || httpStatus == 403
    /** 131009 = wamid 30 din se purana (typing/read indicator). */
    val isStaleWamid: Boolean get() = code == 131009
}

/**
 * Graph API client. `phoneNumberId` + `accessToken` HermesApp se
 * aate hain (Keystore/config); `apiVersion` default v20.0.
 */
class WhatsAppCloudClient(
    private val phoneNumberId: String,
    private val accessToken: String,
    apiVersion: String = WHATSAPP_CLOUD_DEFAULT_API_VERSION,
    private val http: OkHttpClient = defaultWhatsAppHttpClient()
) {
    private val apiBase: String =
        "https://$WHATSAPP_GRAPH_API_HOST/${apiVersion.trim().trimStart('/')}/$phoneNumberId"

    /** Token ko galti/log text se hatao — kabhi leak nahi. */
    fun redact(text: String): String =
        if (accessToken.isEmpty()) text else text.replace(accessToken, "[REDACTED]")

    private fun authHeaders(jsonBody: Boolean): Map<String, String> {
        val headers = mutableMapOf("Authorization" to "Bearer $accessToken")
        if (jsonBody) headers["Content-Type"] = "application/json"
        return headers
    }

    /** Graph `POST <path>` — JSON body, kamyab JSON ya typed galti. */
    fun post(path: String, payload: JsonObject, timeoutSeconds: Long = 30): WhatsAppGraphResult {
        val body = WhatsAppJson.encodeToString(JsonObject.serializer(), payload)
            .toRequestBody("application/json".toMediaType())
        val requestBuilder = Request.Builder().url("$apiBase/${path.trimStart('/')}")
            .post(body)
        for ((key, value) in authHeaders(jsonBody = true)) {
            requestBuilder.header(key, value)
        }
        return execute(requestBuilder.build(), timeoutSeconds)
    }

    /** Graph `GET <absolute-url>` — media metadata / bytes ke liye. */
    fun getAbsolute(url: String, timeoutSeconds: Long = 30): WhatsAppGraphResult {
        val requestBuilder = Request.Builder().url(url)
        for ((key, value) in authHeaders(jsonBody = false)) {
            requestBuilder.header(key, value)
        }
        return execute(requestBuilder.build(), timeoutSeconds)
    }

    private fun execute(request: Request, timeoutSeconds: Long): WhatsAppGraphResult {
        val call = http.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
            .newCall(request)
        return try {
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return WhatsAppGraphResult.Error(
                        WhatsAppGraphError.fromBody(response.code, text)
                    )
                }
                val root = runCatching {
                    WhatsAppJson.parseToJsonElement(text) as? JsonObject
                }.getOrNull()
                if (root == null) {
                    return WhatsAppGraphResult.Error(
                        WhatsAppGraphError(response.code, null, "Graph API error ${response.code}")
                    )
                }
                WhatsAppGraphResult.Ok(root)
            }
        } catch (e: Exception) {
            WhatsAppGraphResult.Error(
                WhatsAppGraphError(0, null, "network error: ${redact(e.message ?: e.javaClass.simpleName)}")
            )
        }
    }

    /** `/messages` POST — asal `_post_messages`: `messages[]` ya typed galti. */
    fun postMessages(payload: JsonObject): Pair<List<JsonObject>, WhatsAppGraphError?> {
        return when (val result = post("messages", payload)) {
            is WhatsAppGraphResult.Ok -> {
                val messages = (result.body["messages"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it as? JsonObject } ?: emptyList()
                messages to null
            }
            is WhatsAppGraphResult.Error -> emptyList<JsonObject>() to result.error
        }
    }

    /**
     * Media upload — asal `_upload_media`: multipart `POST /media`
     * (file + messaging_product + type). `(media_id, null)` ya
     * `(null, galti)`. Size cap local check hoti hai.
     */
    fun uploadMedia(file: File, mediaKind: String, mimeType: String?): Pair<String?, String?> {
        if (!file.exists()) return null to "File not found: ${file.absolutePath}"
        val cap = WHATSAPP_CLOUD_MEDIA_SIZE_LIMITS[mediaKind]
            ?: WHATSAPP_CLOUD_MEDIA_SIZE_LIMITS.getValue("document")
        if (file.length() > cap) {
            return null to "File ${file.name} is ${file.length()} bytes; " +
                "Cloud API $mediaKind cap is $cap bytes"
        }
        val mime = mimeType ?: guessWhatsappMime(file) ?:
            WHATSAPP_CLOUD_DEFAULT_MIME[mediaKind] ?: "application/octet-stream"
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, file.asRequestBody(mime.toMediaType()))
            .addFormDataPart("messaging_product", "whatsapp")
            .addFormDataPart("type", mime)
            .build()
        val requestBuilder = Request.Builder().url("$apiBase/media").post(multipart)
        for ((key, value) in authHeaders(jsonBody = false)) {
            requestBuilder.header(key, value)
        }
        return when (val result = execute(requestBuilder.build(), 120)) {
            is WhatsAppGraphResult.Ok -> {
                val mediaId = result.body["id"]?.jsonPrimitive?.contentOrNull
                if (mediaId.isNullOrEmpty()) null to "Upload response missing 'id'"
                else mediaId to null
            }
            is WhatsAppGraphResult.Error -> null to result.error.description
        }
    }

    /** Media bytes download — signed temp URL se (auth header ke saath). */
    fun downloadMediaBytes(url: String, dest: File, maxBytes: Long = 100L * 1024 * 1024): Boolean {
        val requestBuilder = Request.Builder().url(url)
        for ((key, value) in authHeaders(jsonBody = false)) {
            requestBuilder.header(key, value)
        }
        return try {
            http.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                var written = 0L
                dest.outputStream().use { out ->
                    val buf = ByteArray(8192)
                    var read: Int
                    val stream = body.byteStream()
                    while (stream.read(buf).also { read = it } != -1) {
                        written += read
                        if (written > maxBytes) return false
                        out.write(buf, 0, read)
                    }
                }
                true
            }
        } catch (_: Exception) {
            runCatching { dest.delete() }
            false
        }
    }
}

/** File extension se mime guess — asal `mimetypes.guess_type` ka chhota roop. */
fun guessWhatsappMime(file: File): String? = when (file.extension.lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "mp4" -> "video/mp4"
    "mov" -> "video/quicktime"
    "webm" -> "video/webm"
    "3gp" -> "video/3gpp"
    "mp3" -> "audio/mpeg"
    "ogg", "opus" -> "audio/ogg"
    "wav" -> "audio/wav"
    "m4a" -> "audio/mp4"
    "flac" -> "audio/flac"
    "pdf" -> "application/pdf"
    "txt" -> "text/plain"
    else -> null
}

/** WhatsApp ke liye OkHttp defaults — Graph call 30s cap (asal httpx jaisa). */
fun defaultWhatsAppHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

/** Outbound `/messages` envelope — asal `_outbound_payload`. */
fun whatsappOutboundPayload(
    chatId: String,
    kind: String,
    block: JsonObject,
    replyTo: String? = null
): JsonObject = buildJsonObject {
    put("messaging_product", "whatsapp")
    put("recipient_type", "individual")
    put("to", chatId)
    put("type", kind)
    put(kind, block)
    if (replyTo != null) {
        put("context", buildJsonObject { put("message_id", replyTo) })
    }
}
