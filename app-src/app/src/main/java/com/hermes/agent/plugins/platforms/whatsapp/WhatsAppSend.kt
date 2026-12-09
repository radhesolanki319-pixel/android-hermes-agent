package com.hermes.agent.plugins.platforms.whatsapp

import android.util.Log
import com.hermes.agent.tools.truncateMessage
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

// WhatsApp Cloud send pipeline — asal `whatsapp_cloud.py` ke
// `send()` / `_send_media*` / `_send_interactive` ka roop
// (Telegram ke `TelegramSender` jaisa).
//
// Kram: khaali text chhodo → WhatsApp markdown me badlo → chunk
// karo (reply prefix ki jagah chhod kar) → ek-ek chunk Graph
// `/messages` par bhejo (retry ke saath) → galti ko typed
// `SendResult` me badlo. `message_id` hamesha AAKHRI chunk ka
// hota hai (asal contract — baad wali edit naye chunk ko nishana
// banaye).

/** Send ke natije — asal `SendResult` ka WhatsApp hissa. */
data class WhatsAppSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val retryable: Boolean = false,
    val retryAfterSeconds: Double? = null,
    /** Asal `error_kind` — too_long / bad_format / forbidden / not_found / rate_limited / transient / unknown. */
    val errorKind: String? = null,
    /** Split payload ke saare ids; `messageId` aakhri wala. */
    val continuationMessageIds: List<String> = emptyList()
) {
    companion object {
        fun ok(messageId: String?, continuations: List<String> = emptyList()) =
            WhatsAppSendResult(success = true, messageId = messageId, continuationMessageIds = continuations)

        fun failed(error: String, kind: String? = null, retryable: Boolean = false, retryAfter: Double? = null) =
            WhatsAppSendResult(success = false, error = error, errorKind = kind, retryable = retryable, retryAfterSeconds = retryAfter)
    }
}

/**
 * Send galti classify — asal `classify_send_error` (base.py):
 * pehla match jeetta hai; anjaan galti `unknown` hoti hai.
 */
fun classifyWhatsappSendError(errorText: String, httpStatus: Int = 0): String {
    val blob = errorText.lowercase()
    return when {
        "message_too_long" in blob || "too long" in blob || "message is too long" in blob -> "too_long"
        "can't parse entities" in blob || "cant parse entities" in blob ||
            "unsupported start tag" in blob || ("entity" in blob && "parse" in blob) -> "bad_format"
        "forbidden" in blob || "bot was blocked" in blob || "blocked by the user" in blob ||
            "user is deactivated" in blob || "not enough rights" in blob ||
            "have no rights" in blob || "not a member" in blob -> "forbidden"
        "chat not found" in blob || "message to edit not found" in blob ||
            "message to reply not found" in blob || "message_id_invalid" in blob -> "not_found"
        "flood" in blob || "too many requests" in blob || "retry after" in blob ||
            "rate limit" in blob || httpStatus == 429 -> "rate_limited"
        "timeout" in blob || "timed out" in blob || "connection" in blob ||
            "connecttimeout" in blob || httpStatus >= 500 -> "transient"
        else -> "unknown"
    }
}

/** Button label cap — asal `_truncate_button_label` (20 chars, list row 24). */
fun truncateWhatsappButtonLabel(text: String, limit: Int = 20): String {
    val clean = text.trim()
    return if (clean.length <= limit) clean else clean.take(maxOf(1, limit - 1)) + "…"
}

/** Interactive body cap — asal `_truncate_body` 1024 chars. */
fun truncateWhatsappInteractiveBody(text: String, limit: Int = 1024): String {
    val clean = text
    return if (clean.length <= limit) clean else clean.take(limit - 3) + "..."
}

/**
 * Text + media bhejne wala — Graph client ke upar. `chunkLimit`
 * policy se aata hai (Cloud: prefix aam taur par khaali).
 */
class WhatsAppSender(
    private val client: WhatsAppCloudClient,
    private val chunkLimit: Int = WHATSAPP_MAX_MESSAGE_LENGTH
) {
    /**
     * Asal `send()` — khaali text skip, format + chunk, pehle
     * chunk par hi reply anchor. Galti par typed failure.
     */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null
    ): WhatsAppSendResult {
        if (content.isBlank()) return WhatsAppSendResult.ok(null)
        val formatted = formatWhatsappMessage(content)
        val chunks = truncateMessage(formatted, chunkLimit, ::whatsappLen)
        val delivered = mutableListOf<String>()
        for ((index, chunk) in chunks.withIndex()) {
            val payload = whatsappOutboundPayload(
                chatId, "text",
                buildJsonObject { put("body", chunk); put("preview_url", true) },
                replyTo = if (index == 0) replyTo else null
            )
            val result = sendWithRetries(payload)
            if (!result.success) {
                return result.copy(
                    continuationMessageIds = delivered.toList(),
                    messageId = delivered.lastOrNull()
                )
            }
            result.messageId?.let { delivered.add(it) }
        }
        return WhatsAppSendResult.ok(delivered.lastOrNull(), delivered.toList())
    }

    /** Ek `/messages` payload — transient galti par retry (max 3). */
    suspend fun sendWithRetries(payload: JsonObject, maxAttempts: Int = 3): WhatsAppSendResult {
        var lastError: WhatsAppGraphError? = null
        for (attempt in 0 until maxAttempts) {
            val (messages, err) = client.postMessages(payload)
            if (err == null) {
                val messageId = messages.firstOrNull()
                    ?.get("id")?.jsonPrimitive?.contentOrNull
                return WhatsAppSendResult.ok(messageId)
            }
            lastError = err
            val kind = classifyWhatsappSendError(err.description, err.httpStatus)
            if (err.isAuthError) {
                return WhatsAppSendResult.failed(err.description, kind, retryable = false)
            }
            // Timeout kabhi retry nahi hota (shayad pahunch gaya ho).
            if ("timeout" in err.description.lowercase() || "timed out" in err.description.lowercase()) {
                return WhatsAppSendResult.failed(err.description, kind, retryable = false)
            }
            if (kind != "transient" && kind != "rate_limited") {
                return WhatsAppSendResult.failed(
                    err.description, kind, retryable = false
                )
            }
            if (attempt >= maxAttempts - 1) break
            delay(minOf(1000L * (attempt + 1), 5000L))
        }
        val err = lastError?.description ?: "WhatsApp send failed"
        val kind = classifyWhatsappSendError(err, lastError?.httpStatus ?: 0)
        return WhatsAppSendResult.failed(
            err, kind, retryable = kind == "transient" || kind == "rate_limited"
        )
    }

    /**
     * Interactive message bhejo — asal `_send_interactive`: caller
     * `type`/`body`/`action` deta hai; kamyab ho toh state caller
     * yaad rakhta hai (adapter ke `_clarify_state` jaise).
     */
    suspend fun sendInteractive(
        chatId: String,
        interactive: JsonObject,
        replyTo: String? = null
    ): WhatsAppSendResult {
        val payload = whatsappOutboundPayload(chatId, "interactive", interactive, replyTo)
        return sendWithRetries(payload)
    }

    /**
     * Media bhejo — asal `_send_media_from_path_or_link`: HTTPS URL
     * → `link` send (ek round trip kam); local path → upload +
     * `id` send. Caption image/video/document par; filename sirf
     * document par.
     */
    suspend fun sendMedia(
        chatId: String,
        mediaKind: String,
        source: String,
        caption: String? = null,
        fileName: String? = null,
        replyTo: String? = null,
        mimeType: String? = null
    ): WhatsAppSendResult {
        val isUrl = source.startsWith("http://") || source.startsWith("https://")
        val mediaBlock: JsonObject = if (isUrl) {
            buildJsonObject {
                put("link", source)
                if (caption != null && mediaKind in setOf("image", "video", "document")) {
                    put("caption", caption)
                }
                if (fileName != null && mediaKind == "document") put("filename", fileName)
            }
        } else {
            val file = File(source)
            val (mediaId, err) = client.uploadMedia(file, mediaKind, mimeType)
            if (err != null) {
                val kind = classifyWhatsappSendError(err)
                return WhatsAppSendResult.failed(
                    err, kind, retryable = kind == "transient" || kind == "rate_limited"
                )
            }
            buildJsonObject {
                put("id", mediaId ?: "")
                if (caption != null && mediaKind in setOf("image", "video", "document")) {
                    put("caption", caption)
                }
                if (fileName != null && mediaKind == "document") put("filename", fileName)
            }
        }
        val payload = whatsappOutboundPayload(chatId, mediaKind, mediaBlock, replyTo)
        return sendWithRetries(payload)
    }

    /**
     * Typing + read receipt — asal `send_typing`: Meta dono ko ek
     * POST me jodta hai (`/messages` par `status: read` +
     * `typing_indicator`). Best-effort: galti nigal jao, main
     * reply path kabhi block nahi hota. 131009 (wamid 30 din se
     * purana) aam hai — sirf log.
     */
    fun sendTyping(chatId: String, wamid: String?): Boolean {
        if (wamid.isNullOrEmpty()) return false
        val payload = buildJsonObject {
            put("messaging_product", "whatsapp")
            put("status", "read")
            put("message_id", wamid)
            put("typing_indicator", buildJsonObject { put("type", "text") })
        }
        return when (val result = client.post("messages", payload)) {
            is WhatsAppGraphResult.Ok -> true
            is WhatsAppGraphResult.Error -> {
                if (!result.error.isStaleWamid) {
                    Log.d("WhatsAppSend", "typing/read indicator ${result.error.description}")
                }
                false
            }
        }
    }
}
