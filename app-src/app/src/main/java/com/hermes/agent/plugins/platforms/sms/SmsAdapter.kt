package com.hermes.agent.plugins.platforms.sms

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.hmacSha1Base64
import com.hermes.agent.plugins.platforms.platformPostJson
import com.hermes.agent.plugins.platforms.splitTextChunks
import com.hermes.agent.plugins.platforms.stripMarkdownBasic
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

// SMS adapter (Twilio) — asal `plugins/platforms/sms/adapter.py`
// (`SmsAdapter`, 342 lines) ka Android roop.
//
// Transport: inbound Twilio webhook POST `/webhooks/twilio`
// (form-encoded, `X-Twilio-Signature` HMAC-SHA1 se verify); outbound
// Twilio REST API 2010-04-01 `Messages.json` (Basic auth).
// Phone par sunne wala socket nahi — `handleWebhook` entry point
// gateway route se judta hai (HermesApp wiring pending); jawab hamesha
// REST API se jata hai, inline TwiML se kabhi nahi.
//
// Android form: webhook entry point + REST send. Token/config sirf
// user-saved jagah se.

/** Twilio API base — asal `TWILIO_API_BASE`. */
const val SMS_TWILIO_API_BASE = "https://api.twilio.com/2010-04-01/Accounts"

/** Max SMS length — asal `MAX_SMS_LENGTH = 1600` (~10 segments). */
const val SMS_MAX_MESSAGE_LENGTH = 1600

/** Webhook body cap — asal `_TWILIO_WEBHOOK_MAX_BODY_BYTES = 65_536`. */
const val SMS_WEBHOOK_MAX_BODY_BYTES = 65_536

/** Default webhook port/host — asal `DEFAULT_WEBHOOK_PORT/HOST`. */
const val SMS_DEFAULT_WEBHOOK_PORT = 8080
const val SMS_DEFAULT_WEBHOOK_HOST = "127.0.0.1"

/** Adapter config — asal env wale keys (koi `extra` key nahi padhta). */
data class SmsAdapterConfig(
    val accountSid: String,
    val authToken: String,
    /** E.164 from-number — required (`TWILIO_PHONE_NUMBER`). */
    val phoneNumber: String,
    val webhookPort: Int = SMS_DEFAULT_WEBHOOK_PORT,
    val webhookHost: String = SMS_DEFAULT_WEBHOOK_HOST,
    /** Public webhook URL — signature check ke liye required. */
    val webhookUrl: String? = null,
    /** Dev only — signature check band (`SMS_INSECURE_NO_SIGNATURE`). */
    val insecureNoSignature: Boolean = false,
    val allowedUsers: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false
)

/** Inbound SMS — asal `_handle_webhook` ka `MessageEvent`. */
data class SmsInboundEvent(
    val text: String,
    val chatId: String,
    val userId: String,
    val messageId: String,
    val rawForm: Map<String, String>
)

/** Basic auth header — asal `_basic_auth`. */
fun smsBasicAuth(accountSid: String, authToken: String): String {
    val raw = "$accountSid:$authToken".toByteArray(Charsets.US_ASCII)
    return "Basic " + Base64.getEncoder().encodeToString(raw)
}

/** Messages endpoint — asal `_messages_endpoint`. */
fun smsMessagesEndpoint(accountSid: String): String =
    "$SMS_TWILIO_API_BASE/$accountSid/Messages.json"

/**
 * Twilio signature check — asal `_check_signature`: data = url +
 * sorted(key + value) sab params ka; HMAC-SHA1, base64, compare_digest.
 * Port variant bhi try hota hai (443/80 jodna/hatana).
 */
fun validateTwilioSignature(
    url: String,
    postParams: Map<String, String>,
    signature: String?,
    authToken: String
): Boolean {
    if (signature.isNullOrEmpty() || authToken.isBlank()) return false
    val data = url + postParams.keys.sorted().joinToString("") { k -> k + (postParams[k] ?: "") }
    val computed = hmacSha1Base64(authToken.toByteArray(Charsets.UTF_8), data.toByteArray(Charsets.UTF_8))
    return computed == signature
}

/** Port variant URL — asal `_port_variant_url`. */
fun twilioPortVariantUrl(url: String): String? = try {
    val u = java.net.URL(url)
    val defaultPort = if (u.protocol == "https") 443 else 80
    when {
        u.port == -1 -> "${u.protocol}://${u.host}:$defaultPort${u.path}"
        u.port == defaultPort -> "${u.protocol}://${u.host}${u.path}"
        else -> null
    }
} catch (e: Exception) {
    null
}

/** Empty TwiML jawab — asal `_twiml_response`. */
fun smsEmptyTwiml(): String =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response></Response>"

/** SMS ke liye markdown strip — asal `_strip_markdown_for_sms`. */
fun stripMarkdownForSms(text: String): String = stripMarkdownBasic(text)

/** Form-encoded body parse — asal `parse_qs(..., keep_blank_values=True)`. */
fun parseTwilioForm(raw: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (pair in raw.split("&")) {
        if (pair.isEmpty()) continue
        val idx = pair.indexOf('=')
        val key = URLDecoder.decode(if (idx < 0) pair else pair.substring(0, idx), "UTF-8")
        val value = if (idx < 0) "" else URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        out.putIfAbsent(key, value)
    }
    return out
}

class SmsAdapter(
    private val config: SmsAdapterConfig,
    private val onMessage: suspend (SmsInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    /**
     * Asal `connect()` — phone number na ho toh fatal; webhook URL na
     * ho aur insecure mode na ho toh bhi fatal (signature check ke
     * bina webhook khada nahi hota).
     */
    fun connect(): Boolean {
        if (config.phoneNumber.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "sms_missing_phone_number"
            return false
        }
        if (config.webhookUrl.isNullOrBlank() && !config.insecureNoSignature) {
            state = PlatformConnectionState.FATAL
            fatalError = "sms_missing_webhook_url"
            return false
        }
        state = PlatformConnectionState.CONNECTED
        return true
    }

    fun disconnect() {
        state = PlatformConnectionState.DISCONNECTED
    }

    /**
     * Asal `_handle_webhook` — POST `/webhooks/twilio`.
     * Returns (httpStatus, twimlBody). Agent ka jawab REST se jata hai.
     */
    suspend fun handleWebhook(rawBody: String, signature: String?): Pair<Int, String> {
        if (rawBody.toByteArray(Charsets.UTF_8).size > SMS_WEBHOOK_MAX_BODY_BYTES) {
            return 413 to ""
        }
        val form = runCatching { parseTwilioForm(rawBody) }.getOrNull()
            ?: return 400 to ""
        if (!config.insecureNoSignature) {
            val url = config.webhookUrl.orEmpty()
            val ok = validateTwilioSignature(url, form, signature, config.authToken) ||
                (twilioPortVariantUrl(url)?.let {
                    validateTwilioSignature(it, form, signature, config.authToken)
                } == true)
            if (!ok) return 403 to ""
        }
        val from = form["From"]?.trim().orEmpty()
        val body = form["Body"]?.trim().orEmpty()
        val sid = form["MessageSid"]?.trim().orEmpty()
        if (from.isEmpty() || body.isEmpty()) return 200 to smsEmptyTwiml()
        // Echo rokna — apne hi number se aaya message ignore.
        if (from == config.phoneNumber) return 200 to smsEmptyTwiml()
        if (config.allowedUsers.isNotEmpty() && from !in config.allowedUsers && !config.allowAllUsers) {
            return 200 to smsEmptyTwiml()
        }
        val event = SmsInboundEvent(
            text = body,
            chatId = from,
            userId = from,
            messageId = sid,
            rawForm = form
        )
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) send(from, reply)
        return 200 to smsEmptyTwiml()
    }

    /** Asal `send()` — markdown strip, 1600 par kaatna, chunks. */
    suspend fun send(chatId: String, content: String): Boolean {
        val clean = stripMarkdownForSms(content)
        var ok = true
        for (chunk in splitTextChunks(clean, SMS_MAX_MESSAGE_LENGTH)) {
            if (!sendOne(chatId, chunk)) ok = false
        }
        return ok
    }

    /** Asal `_send_one` — POST Messages.json, form fields From/To/Body. */
    suspend fun sendOne(chatId: String, chunk: String): Boolean {
        val form = FormBody.Builder()
            .add("From", config.phoneNumber)
            .add("To", chatId)
            .add("Body", chunk)
            .build()
        val req = okhttp3.Request.Builder()
            .url(smsMessagesEndpoint(config.accountSid))
            .header("Authorization", smsBasicAuth(config.accountSid, config.authToken))
            .post(form)
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = runCatching {
                        PlatformJson.parseToJsonElement(text) as? JsonObject
                    }.getOrNull()?.get("message")?.jsonPrimitive?.contentOrNull ?: text.take(200)
                    Log.w("SmsAdapter", "Twilio ${resp.code}: $msg")
                    false
                } else {
                    true
                }
            }
        } catch (e: Exception) {
            Log.w("SmsAdapter", "Twilio send fail: ${e.message}")
            false
        }
    }

    fun getChatInfo(chatId: String): Map<String, String> =
        mapOf("name" to chatId, "type" to "dm")
}
