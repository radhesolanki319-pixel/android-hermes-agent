package com.hermes.agent.plugins.platforms.telegram

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// Andar aane wale message ka normalized roop — asal `MessageEvent`
// (gateway/platforms/event.py) ka Telegram hissa.
//
// Adapter ka kaam: Bot API ka kachcha message is roop me badalna,
// phir gateway/agent ko dena. Session routing isi se hoti hai:
// session = `telegram:<chatId>` (+ `:thread:<threadId>` jab topic ho).

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class TelegramInboundType { TEXT, COMMAND, MEDIA, LOCATION, STICKER, EDITED, REACTION, OTHER }

/** Message ka source — asal `SessionSource` ka Telegram hissa. */
data class TelegramSource(
    val chatId: String,
    val chatName: String?,
    /** dm / group / forum / channel. */
    val chatType: String,
    val userId: String?,
    val userName: String?,
    val threadId: String?,
    val messageId: String,
    val isBot: Boolean = false
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class TelegramInboundEvent(
    /** Model ko dikhne wala text (link expand samet). */
    val text: String,
    val type: TelegramInboundType,
    val source: TelegramSource,
    /** Telegram `update_id` — restart ke baad aage badhne ke liye. */
    val updateId: Long? = null,
    /** Local file paths (vision tool ke liye) — download ke baad. */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val replyToMessageId: String? = null,
    val replyToText: String? = null,
    /** Topic/channel se aaya auto-skill. */
    val autoSkill: String? = null,
    /** Per-channel ephemeral system prompt. */
    val channelPrompt: String? = null,
    /** Kachcha Bot API message (debug / callback ke liye). */
    val rawMessage: TelegramMessage,
    /** Epoch seconds — asal `message.date`. */
    val timestampSeconds: Long = 0
) {
    /**
     * Session id — asal routing: chat + thread. Forum General topic
     * (`message_thread_id` null) ko `"1"` mana jata hai, taaki jawab
     * General me hi wapas jaye (asal #22423).
     */
    val sessionId: String
        get() {
            val thread = source.threadId
            return if (thread != null) "telegram:${source.chatId}:thread:$thread"
            else "telegram:${source.chatId}"
        }
}

/** Asal `_GENERAL_TOPIC_THREAD_ID` — forum General = "1". */
const val TELEGRAM_GENERAL_TOPIC_THREAD_ID = "1"

/**
 * Asal `_effective_message_thread_id` — routable thread id: sirf
 * asal topic/forum message thread rakhta hai; saada reply anchor
 * chhoda jata hai (woh durable session nahi, send par
 * "Message thread not found" deta hai); General → "1".
 */
fun effectiveThreadId(message: TelegramMessage): String? {
    val raw = message.messageThreadId ?: return null
    val isForum = message.chat.isForum
    if (message.isTopicMessage || isForum) return raw.toString()
    // DM topic message bhi thread rakhta hai.
    if (message.chat.type == "private" && message.isTopicMessage) return raw.toString()
    return null
}

/** Chat type normalize — asal `_normalize_chat_type` + `_chat_type_str`. */
fun normalizeTelegramChatType(chat: TelegramChat, isForum: Boolean = false): String {
    return when (chat.type.lowercase()) {
        "group", "supergroup" -> if (isForum) "forum" else "group"
        "channel" -> "channel"
        else -> "dm"
    }
}

/** Message se source banao — asal `_build_message_event` ka source hissa. */
fun buildTelegramSource(message: TelegramMessage, threadId: String?): TelegramSource {
    val chat = message.chat
    val user = message.from
    val chatType = normalizeTelegramChatType(chat, chat.isForum)
    val userName = when {
        user != null -> user.fullName.ifEmpty { user.username }
        chatType == "dm" -> chat.fullName
        chatType == "channel" -> chat.title
        else -> null
    }
    return TelegramSource(
        chatId = chat.id.toString(),
        chatName = chat.title ?: chat.fullName,
        chatType = chatType,
        userId = user?.id?.toString() ?: if (chatType == "dm" || chatType == "channel") chat.id.toString() else null,
        userName = userName,
        threadId = threadId,
        messageId = message.messageId.toString(),
        isBot = user?.isBot == true
    )
}

/**
 * Reply context — asal `_reply_context`: reply wale message ka id +
 * text (model ke liye context).
 */
fun telegramReplyContext(message: TelegramMessage): Pair<String?, String?> {
    val reply = message.replyToMessage ?: return null to null
    val text = reply.text ?: reply.caption
    return reply.messageId.toString() to text
}

/**
 * Bot API message → normalized event. `expandLinkEntities` se
 * `text_link` URL inline hote hain; media wale message ka text
 * caption hota hai. Asal `_build_message_event`.
 */
fun buildTelegramInboundEvent(
    message: TelegramMessage,
    type: TelegramInboundType,
    updateId: Long? = null,
    botUsername: String = ""
): TelegramInboundEvent {
    val threadId = effectiveThreadId(message)
    val source = buildTelegramSource(message, threadId)
    val rawText = message.text ?: message.caption ?: ""
    val expanded = expandLinkEntitiesFromMessage(message, rawText)
    val (replyId, replyText) = telegramReplyContext(message)
    val chatType = source.chatType
    val identityLine = if ((chatType == "group" || chatType == "forum") && botUsername.isNotBlank()) {
        "Your Telegram bot username in this group: @$botUsername. " +
            "Mentions of other bots are not requests for you to relay the message."
    } else {
        null
    }
    return TelegramInboundEvent(
        text = expanded,
        type = type,
        source = source,
        updateId = updateId,
        replyToMessageId = replyId,
        replyToText = replyText,
        channelPrompt = identityLine,
        rawMessage = message,
        timestampSeconds = message.date
    )
}

/** Message ke entities (text ya caption) se link expand karo. */
fun expandLinkEntitiesFromMessage(message: TelegramMessage, rawText: String): String {
    val entities = if (message.text != null) {
        message.entities.map { entityToJson(it) }
    } else {
        message.captionEntities.map { entityToJson(it) }
    }
    return expandLinkEntities(rawText, entities)
}

/** Entity ko `expandLinkEntities` wale JsonObject roop me badlo. */
fun entityToJson(entity: TelegramMessageEntity): JsonObject = buildJsonObject {
    put("type", entity.type)
    put("offset", entity.offset)
    put("length", entity.length)
    entity.url?.let { put("url", it) }
}
