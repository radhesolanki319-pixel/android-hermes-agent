package com.hermes.agent.plugins.platforms.telegram

import android.util.Log
import com.hermes.agent.tools.normalizeTelegramChatId
import com.hermes.agent.tools.telegramFormat
import com.hermes.agent.tools.telegramRetryDelay
import com.hermes.agent.tools.truncateMessage
import com.hermes.agent.tools.utf16Len
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Telegram send pipeline — asal adapter ke `send()` / `_send_chunks` /
// `_send_with_retry` / flood-cooldown / outbound-slot ka roop.
//
// Kram: khaali text chhodo → per-chat lock → flood cooldown dekho →
// shared slot ka intezaar → rich/MarkdownV2 chunk karo → ek-ek chunk
// bhejo (retry ke saath) → galti ko typed `SendResult` me badlo.
// `message_id` hamesha AAKHRI chunk ka hota hai, taaki baad wali edit
// sabse naye chunk ko nishana banaye (asal contract).

/** Asal `MAX_MESSAGE_LENGTH` — Telegram text cap 4096 (UTF-16 units). */
const val TELEGRAM_MAX_MESSAGE_LENGTH = 4096

/** Asal `_SPLIT_THRESHOLD` — isse lamba command text batching me jata hai. */
const val TELEGRAM_SPLIT_THRESHOLD = 4000

/** Caption cap — photo/video caption 1024 chars. */
const val TELEGRAM_CAPTION_LIMIT = 1024

/** Flood cooldown cap — asal `min(wait, 300)`; kam se kam 1s. */
const val TELEGRAM_FLOOD_COOLDOWN_MAX_SECONDS = 300.0

/** Inline retry wait cap — asal `_SEND_RETRY_INLINE_WAIT_CAP_SECS` 60s. */
const val TELEGRAM_SEND_RETRY_INLINE_WAIT_CAP_SECONDS = 60.0

/** Shared per-chat send+edit budget — asal `_TELEGRAM_CHAT_OUTBOUND_BUDGET_SECS` 1.0s. */
const val TELEGRAM_CHAT_OUTBOUND_BUDGET_SECONDS = 1.0

/** Send ke natije — asal `SendResult` ka Telegram hissa. */
data class TelegramSendResult(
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
            TelegramSendResult(success = true, messageId = messageId, continuationMessageIds = continuations)

        fun failed(error: String, kind: String? = null, retryable: Boolean = false, retryAfter: Double? = null) =
            TelegramSendResult(success = false, error = error, errorKind = kind, retryable = retryable, retryAfterSeconds = retryAfter)
    }
}

/** Caption ko 1024 par kato — asal `_caption_1024`. */
fun telegramCaption1024(caption: String?): String? = caption?.take(TELEGRAM_CAPTION_LIMIT)

/**
 * Text bhejne wala — per-chat lock, flood cooldown, shared slot,
 * chunking aur retry sab yahi. `client` se Bot API call hoti hai;
 * `parseModeOverride` ho toh MarkdownV2 ki jagah wahi chalta hai.
 */
class TelegramSender(
    private val client: TelegramApiClient,
    private val disableLinkPreviews: Boolean = false
) {
    private val chatLocks = ConcurrentHashMap<String, Mutex>()
    private val floodCooldownUntil = ConcurrentHashMap<String, Long>()
    private val outboundSlotUntil = ConcurrentHashMap<String, Long>()

    private fun chatLock(chatId: Any): Mutex =
        chatLocks.getOrPut(normalizeTelegramChatId(chatId).toString()) { Mutex() }

    /** Flood cooldown bacha ho toh seconds, warna null. */
    fun floodCooldownRemaining(chatId: Any): Double? {
        val key = normalizeTelegramChatId(chatId).toString()
        val until = floodCooldownUntil[key] ?: return null
        val remaining = (until - System.currentTimeMillis()) / 1000.0
        if (remaining > 0) return remaining
        floodCooldownUntil.remove(key)
        return null
    }

    /** 429 par cooldown lagao — asal `_record_send_flood_cooldown`. */
    fun recordFloodCooldown(chatId: Any, waitSeconds: Double): TelegramSendResult {
        val capped = waitSeconds.coerceIn(1.0, TELEGRAM_FLOOD_COOLDOWN_MAX_SECONDS)
        floodCooldownUntil[normalizeTelegramChatId(chatId).toString()] =
            System.currentTimeMillis() + (capped * 1000).toLong()
        return TelegramSendResult.failed(
            error = "flood_control:${capped.toLong()}",
            kind = "rate_limited",
            retryable = true,
            retryAfter = capped
        )
    }

    /** Shared slot bacha ho toh seconds — asal `_chat_outbound_slot_remaining`. */
    fun outboundSlotRemaining(chatId: Any): Double {
        val key = normalizeTelegramChatId(chatId).toString()
        val until = outboundSlotUntil[key] ?: return 0.0
        val remaining = (until - System.currentTimeMillis()) / 1000.0
        if (remaining <= 0) {
            outboundSlotUntil.remove(key)
            return 0.0
        }
        return remaining
    }

    /** Send/edit ke baad slot dobara lagao — asal `_hold_chat_outbound_slot`. */
    fun holdOutboundSlot(chatId: Any) {
        outboundSlotUntil[normalizeTelegramChatId(chatId).toString()] =
            System.currentTimeMillis() + (TELEGRAM_CHAT_OUTBOUND_BUDGET_SECONDS * 1000).toLong()
    }

    /**
     * Asal `send()` — khaali text skip, degraded nahi (adapter dekhta
     * hai), per-chat lock ke andar `_send_text_locked`.
     */
    suspend fun send(
        chatId: Any,
        content: String,
        replyToMessageId: Long? = null,
        messageThreadId: Long? = null,
        disableNotification: Boolean = false
    ): TelegramSendResult {
        if (content.isBlank()) return TelegramSendResult.ok(null)
        return chatLock(chatId).withLock {
            sendTextLocked(chatId, content, replyToMessageId, messageThreadId, disableNotification)
        }
    }

    private suspend fun sendTextLocked(
        chatId: Any,
        content: String,
        replyToMessageId: Long?,
        messageThreadId: Long?,
        disableNotification: Boolean
    ): TelegramSendResult {
        val cooldown = floodCooldownRemaining(chatId)
        if (cooldown != null) {
            Log.w("TelegramSend", "Flood cooldown chat $chatId (${cooldown.toLong()}s bache) — bina API call mana")
            return TelegramSendResult.failed(
                error = "flood_control:${cooldown.toLong()}",
                kind = "rate_limited",
                retryable = true,
                retryAfter = cooldown
            )
        }
        val slot = outboundSlotRemaining(chatId)
        if (slot > 0) delay((slot * 1000).toLong())
        holdOutboundSlot(chatId)
        // MarkdownV2 me badlo (HTML ho toh HTML) — tools wala formatter reuse.
        val (formatted, parseMode, _) = telegramFormat(content)
        val chunks = truncateMessage(formatted, TELEGRAM_MAX_MESSAGE_LENGTH, ::utf16Len)
        return sendChunks(chatId, chunks, parseMode, replyToMessageId, messageThreadId, disableNotification)
    }

    /** Chunk ek-ek karke bhejo — asal `_send_chunks`. */
    private suspend fun sendChunks(
        chatId: Any,
        chunks: List<String>,
        parseMode: String?,
        replyToMessageId: Long?,
        messageThreadId: Long?,
        disableNotification: Boolean
    ): TelegramSendResult {
        val delivered = mutableListOf<String>()
        for ((index, chunk) in chunks.withIndex()) {
            // Pehle chunk ke baad reply anchor sirf pehle par rehta hai.
            val replyTo = if (index == 0) replyToMessageId else null
            val result = sendChunkWithRetries(
                chatId, chunk, parseMode, replyTo, messageThreadId, disableNotification
            )
            if (!result.success) {
                return result.copy(
                    continuationMessageIds = delivered.toList(),
                    messageId = delivered.lastOrNull()
                )
            }
            result.messageId?.let { delivered.add(it) }
        }
        return TelegramSendResult.ok(delivered.lastOrNull(), delivered.toList())
    }

    /**
     * Ek chunk — transient galti par retry (asal `_send_chunk_with_retries`).
     * Timeout kabhi retry nahi hota (shayad pahunch gaya ho); 429 par
     * cooldown lagta hai aur wapas aata hai.
     */
    private suspend fun sendChunkWithRetries(
        chatId: Any,
        chunk: String,
        parseMode: String?,
        replyToMessageId: Long?,
        messageThreadId: Long?,
        disableNotification: Boolean,
        maxAttempts: Int = 3
    ): TelegramSendResult {
        var lastError: TelegramApiError? = null
        for (attempt in 0 until maxAttempts) {
            val result = client.sendMessage(
                chatId = chatId,
                text = chunk,
                parseMode = parseMode,
                replyToMessageId = replyToMessageId,
                messageThreadId = messageThreadId,
                disableNotification = disableNotification,
                disableWebPagePreview = disableLinkPreviews
            )
            when (result) {
                is TelegramApiResult.Ok -> {
                    val messageId = result.body["result"]?.jsonObject
                        ?.get("message_id")?.jsonPrimitive?.intOrNull?.toString()
                    return TelegramSendResult.ok(messageId)
                }
                is TelegramApiResult.Error -> {
                    val error = result.error
                    lastError = error
                    val kind = classifyTelegramSendError(error.description, error.code)
                    // MarkdownV2 galti — plain text se ek baar dobara (asal fallback).
                    if (kind == "bad_format" && parseMode != null) {
                        val plain = client.sendMessage(
                            chatId = chatId,
                            text = chunk,
                            parseMode = null,
                            replyToMessageId = replyToMessageId,
                            messageThreadId = messageThreadId,
                            disableNotification = disableNotification,
                            disableWebPagePreview = disableLinkPreviews
                        )
                        if (plain is TelegramApiResult.Ok) {
                            val messageId = plain.body["result"]?.jsonObject
                                ?.get("message_id")?.jsonPrimitive?.intOrNull?.toString()
                            return TelegramSendResult.ok(messageId)
                        }
                        if (plain is TelegramApiResult.Error) {
                            return failureFromError(plain.error)
                        }
                    }
                    if (error.isFlood) {
                        val wait = error.retryAfterSeconds ?: 1.0
                        return recordFloodCooldown(chatId, wait)
                    }
                    if (error.isAuthError) {
                        return TelegramSendResult.failed(error.description, kind, retryable = false)
                    }
                    val retryDelay = telegramRetryDelay(error.description, error.retryAfterSeconds, attempt)
                    if (retryDelay == null || attempt >= maxAttempts - 1) {
                        return failureFromError(error)
                    }
                    val capped = minOf(retryDelay, TELEGRAM_SEND_RETRY_INLINE_WAIT_CAP_SECONDS)
                    delay((capped * 1000).toLong())
                }
            }
        }
        return failureFromError(lastError ?: TelegramApiError(0, "Telegram send failed"))
    }

    private fun failureFromError(error: TelegramApiError): TelegramSendResult {
        val kind = classifyTelegramSendError(error.description, error.code)
        val retryable = kind == "transient" || kind == "rate_limited"
        return TelegramSendResult.failed(error.description, kind, retryable, error.retryAfterSeconds)
    }

    /** Message edit karo — streaming draft / final edit. */
    suspend fun editMessage(chatId: Any, messageId: Long, text: String): TelegramSendResult {
        val (formatted, parseMode, _) = telegramFormat(text)
        holdOutboundSlot(chatId)
        val result = client.editMessageText(chatId, messageId, formatted, parseMode)
        return when (result) {
            is TelegramApiResult.Ok -> TelegramSendResult.ok(messageId.toString())
            is TelegramApiResult.Error -> {
                if (classifyTelegramSendError(result.error.description, result.error.code) == "bad_format") {
                    val plain = client.editMessageText(chatId, messageId, text, null)
                    if (plain is TelegramApiResult.Ok) return TelegramSendResult.ok(messageId.toString())
                    if (plain is TelegramApiResult.Error) return failureFromError(plain.error)
                }
                failureFromError(result.error)
            }
        }
    }

    /** Message hatao. */
    suspend fun deleteMessage(chatId: Any, messageId: Long): Boolean {
        holdOutboundSlot(chatId)
        return client.deleteMessage(chatId, messageId)
    }

    /** Typing bubble — asal `send_typing` (cooldown adapter ke paas hai). */
    suspend fun sendTyping(chatId: Any, messageThreadId: Long? = null) {
        client.sendChatAction(chatId, "typing", messageThreadId)
    }

    /**
     * Media bhejo — asal `_send_media` + `send_image`/`send_video`/
     * `send_document`/`send_voice`/`send_animation` ka kram.
     * URL photo: pehle URL se (<5MB), fail ho toh download+upload
     * (≤10MB), phir plain text fallback — yahan sirf pehle do;
     * text fallback caller karta hai.
     */
    suspend fun sendMedia(
        chatId: Any,
        kind: String,
        file: File? = null,
        url: String? = null,
        caption: String? = null,
        replyToMessageId: Long? = null,
        messageThreadId: Long? = null,
        durationSeconds: Int? = null
    ): TelegramSendResult {
        if (file == null && url == null) {
            return TelegramSendResult.failed("no media source", "unknown")
        }
        val method = when (kind) {
            "photo" -> "sendPhoto"
            "video" -> "sendVideo"
            "document" -> "sendDocument"
            "voice" -> "sendVoice"
            "animation" -> "sendAnimation"
            else -> "sendDocument"
        }
        val field = when (kind) {
            "photo" -> "photo"
            "video" -> "video"
            "document" -> "document"
            "voice" -> "voice"
            "animation" -> "animation"
            else -> "document"
        }
        return chatLock(chatId).withLock {
            val cooldown = floodCooldownRemaining(chatId)
            if (cooldown != null) {
                return@withLock TelegramSendResult.failed(
                    error = "flood_control:${cooldown.toLong()}",
                    kind = "rate_limited",
                    retryable = true,
                    retryAfter = cooldown
                )
            }
            val slot = outboundSlotRemaining(chatId)
            if (slot > 0) delay((slot * 1000).toLong())
            holdOutboundSlot(chatId)
            val result: TelegramApiResult = if (file != null) {
                client.sendMediaFile(
                    method = method,
                    chatId = chatId,
                    fileField = field,
                    file = file,
                    caption = telegramCaption1024(caption),
                    replyToMessageId = replyToMessageId,
                    messageThreadId = messageThreadId,
                    durationSeconds = durationSeconds
                )
            } else {
                // URL media — Bot API seedha URL leta hai.
                client.call(
                    method,
                    mapOf(
                        "chat_id" to chatId,
                        field to (url ?: ""),
                        "caption" to telegramCaption1024(caption),
                        "reply_to_message_id" to replyToMessageId,
                        "message_thread_id" to messageThreadId,
                        "duration" to durationSeconds
                    )
                )
            }
            when (result) {
                is TelegramApiResult.Ok -> {
                    val messageId = result.body["result"]?.jsonObject
                        ?.get("message_id")?.jsonPrimitive?.intOrNull?.toString()
                    TelegramSendResult.ok(messageId)
                }
                is TelegramApiResult.Error -> {
                    if (result.error.isFlood) {
                        recordFloodCooldown(chatId, result.error.retryAfterSeconds ?: 1.0)
                    } else {
                        failureFromError(result.error)
                    }
                }
            }
        }
    }
}
