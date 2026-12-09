package com.hermes.agent.plugins.platforms.telegram

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

// Telegram Bot API update models — asal python-telegram-bot `Update` /
// `Message` / `Chat` / `User` ka JSON roop, kotlinx.serialization se.
//
// Asal adapter PTB objects par chalta hai; Android par koi PTB nahi —
// Bot API ka seedha JSON hi hamara sach hai. `JsonObject` se parse
// karna jaan-boojh kar chuna: Bot API naye fields jodta rehta hai aur
// sakht dataclass ek anjaan field par poora update gira deta.

/** Bot API JSON — anjaan fields chhode, null chhode. */
val TelegramJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Telegram chat — `type`: private, group, supergroup, channel. */
@Serializable
data class TelegramChat(
    val id: Long = 0,
    val type: String = "private",
    val title: String? = null,
    @SerialName("first_name") val firstName: String? = null,
    @SerialName("last_name") val lastName: String? = null,
    val username: String? = null,
    @SerialName("is_forum") val isForum: Boolean = false
) {
    /** Asal `chat.full_name` — DM me user ka poora naam. */
    val fullName: String?
        get() = listOfNotNull(firstName, lastName).joinToString(" ").ifEmpty { null }
}

/** Telegram user / bot. */
@Serializable
data class TelegramUser(
    val id: Long = 0,
    @SerialName("is_bot") val isBot: Boolean = false,
    @SerialName("first_name") val firstName: String = "",
    @SerialName("last_name") val lastName: String? = null,
    val username: String? = null
) {
    val fullName: String
        get() = listOfNotNull(firstName.ifEmpty { null }, lastName).joinToString(" ").ifEmpty { username ?: "" }
}

/** Message entity — offset/length UTF-16 code units me (asal jaisi). */
@Serializable
data class TelegramMessageEntity(
    val type: String = "",
    val offset: Int = 0,
    val length: Int = 0,
    val url: String? = null,
    val user: TelegramUser? = null
)

/** Photo size — album me sabse badi photo chuni jati hai. */
@Serializable
data class TelegramPhotoSize(
    @SerialName("file_id") val fileId: String = "",
    @SerialName("file_unique_id") val fileUniqueId: String = "",
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("file_size") val fileSize: Long? = null
)

/** Telegram message — text, caption, media, reply, topic sab yahi. */
@Serializable
data class TelegramMessage(
    @SerialName("message_id") val messageId: Long = 0,
    val date: Long = 0,
    val chat: TelegramChat = TelegramChat(),
    @SerialName("from") val from: TelegramUser? = null,
    @SerialName("sender_chat") val senderChat: TelegramChat? = null,
    val text: String? = null,
    val caption: String? = null,
    val entities: List<TelegramMessageEntity> = emptyList(),
    @SerialName("caption_entities") val captionEntities: List<TelegramMessageEntity> = emptyList(),
    val photo: List<TelegramPhotoSize> = emptyList(),
    val video: JsonObject? = null,
    val audio: JsonObject? = null,
    val voice: JsonObject? = null,
    val document: JsonObject? = null,
    val sticker: JsonObject? = null,
    val animation: JsonObject? = null,
    val location: JsonObject? = null,
    val venue: JsonObject? = null,
    @SerialName("reply_to_message") val replyToMessage: TelegramMessage? = null,
    @SerialName("message_thread_id") val messageThreadId: Long? = null,
    @SerialName("is_topic_message") val isTopicMessage: Boolean = false,
    @SerialName("media_group_id") val mediaGroupId: String? = null,
    @SerialName("new_chat_members") val newChatMembers: List<TelegramUser> = emptyList(),
    @SerialName("left_chat_member") val leftChatMember: TelegramUser? = null
) {
    /** Dikhta hua text — pehle text, phir caption. */
    val displayText: String? get() = text ?: caption
    /** Media kis kism ka hai — asal `_media_message_type` ka kram. */
    val mediaKind: String?
        get() = when {
            photo.isNotEmpty() -> "photo"
            video != null -> "video"
            audio != null -> "audio"
            voice != null -> "voice"
            document != null -> "document"
            sticker != null -> "sticker"
            animation != null -> "animation"
            location != null || venue != null -> "location"
            else -> null
        }
}

/** Inline button dabana — `callback_query`. */
@Serializable
data class TelegramCallbackQuery(
    val id: String = "",
    val from: TelegramUser = TelegramUser(),
    val message: TelegramMessage? = null,
    @SerialName("inline_message_id") val inlineMessageId: String? = null,
    val data: String? = null
)

/** Inline mode khoj — `@bot <query>`. */
@Serializable
data class TelegramInlineQuery(
    val id: String = "",
    val from: TelegramUser = TelegramUser(),
    val query: String = "",
    val offset: String = ""
)

/** Reaction badlav — `message_reaction`. */
@Serializable
data class TelegramMessageReaction(
    val user: TelegramUser? = null,
    @SerialName("actor_chat") val actorChat: TelegramChat? = null,
    val chat: TelegramChat = TelegramChat(),
    @SerialName("message_id") val messageId: Long = 0,
    @SerialName("old_reaction") val oldReaction: List<JsonObject> = emptyList(),
    @SerialName("new_reaction") val newReaction: List<JsonObject> = emptyList()
)

/** Ek Bot API update — `getUpdates` ya webhook se. */
@Serializable
data class TelegramUpdate(
    @SerialName("update_id") val updateId: Long = 0,
    val message: TelegramMessage? = null,
    @SerialName("edited_message") val editedMessage: TelegramMessage? = null,
    @SerialName("channel_post") val channelPost: TelegramMessage? = null,
    @SerialName("edited_channel_post") val editedChannelPost: TelegramMessage? = null,
    @SerialName("callback_query") val callbackQuery: TelegramCallbackQuery? = null,
    @SerialName("inline_query") val inlineQuery: TelegramInlineQuery? = null,
    @SerialName("message_reaction") val messageReaction: TelegramMessageReaction? = null,
    @SerialName("my_chat_member") val myChatMember: JsonObject? = null,
    @SerialName("chat_member") val chatMember: JsonObject? = null
) {
    /**
     * Asal `_effective_update_message` — handler jis message par kaam
     * karega: pehle message, phir edited, phir channel post.
     */
    val effectiveMessage: TelegramMessage?
        get() = message ?: editedMessage ?: channelPost ?: editedChannelPost
}

/** Update kis kism ka hai — handler chunne ke liye. */
enum class TelegramUpdateKind { TEXT, COMMAND, MEDIA, LOCATION, CALLBACK, INLINE_QUERY, REACTION, EDITED, OTHER }

/** Update ko uske handler wali kism me baanto. */
fun TelegramUpdate.kind(): TelegramUpdateKind {
    callbackQuery?.let { return TelegramUpdateKind.CALLBACK }
    inlineQuery?.let { return TelegramUpdateKind.INLINE_QUERY }
    messageReaction?.let { return TelegramUpdateKind.REACTION }
    val msg = effectiveMessage ?: return TelegramUpdateKind.OTHER
    if (editedMessage != null || editedChannelPost != null) return TelegramUpdateKind.EDITED
    val text = msg.text
    if (text != null && text.startsWith("/")) return TelegramUpdateKind.COMMAND
    if (msg.location != null || msg.venue != null) return TelegramUpdateKind.LOCATION
    if (msg.mediaKind != null) return TelegramUpdateKind.MEDIA
    if (text != null) return TelegramUpdateKind.TEXT
    return TelegramUpdateKind.OTHER
}

/** `getUpdates` jawab ko update list me badlo; galat JSON par khaali list. */
fun parseTelegramUpdates(body: String): List<TelegramUpdate> {
    return try {
        val root = TelegramJson.parseToJsonElement(body).jsonObject
        if (root["ok"]?.jsonPrimitive?.contentOrNull != "true") return emptyList()
        val arr = root["result"]?.jsonArray ?: return emptyList()
        arr.mapNotNull { el ->
            runCatching { TelegramJson.decodeFromJsonElement(TelegramUpdate.serializer(), el) }.getOrNull()
        }
    } catch (_: Exception) {
        emptyList()
    }
}

/** Bot API `getFile` jawab se file path nikalo. */
fun parseTelegramFilePath(body: String): String? {
    return try {
        val root = TelegramJson.parseToJsonElement(body).jsonObject
        if (root["ok"]?.jsonPrimitive?.contentOrNull != "true") return null
        root["result"]?.jsonObject?.get("file_path")?.jsonPrimitive?.contentOrNull
    } catch (_: Exception) {
        null
    }
}

/** Bot API error — `description` + `retry_after` (429) samet. */
data class TelegramApiError(val code: Int, val description: String, val retryAfterSeconds: Double? = null) {
    companion object {
        fun fromBody(status: Int, body: String): TelegramApiError {
            return try {
                val root = TelegramJson.parseToJsonElement(body).jsonObject
                val desc = root["description"]?.jsonPrimitive?.contentOrNull
                    ?: "Telegram API error $status"
                val params = root["parameters"]?.jsonObject
                val retry = params?.get("retry_after")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                    ?: params?.get("retry_after")?.jsonPrimitive?.intOrNull?.toDouble()
                TelegramApiError(status, desc, retry)
            } catch (_: Exception) {
                TelegramApiError(status, "Telegram API error $status")
            }
        }
    }
    /** 401/403 — token galat ya bot blocked; kabhi retry nahi. */
    val isAuthError: Boolean get() = code == 401 || code == 403
    /** 409 — doosri jagah polling chal rahi hai (do instance). */
    val isConflict: Boolean get() = code == 409
    /** 429 — FloodWait; `retry_after` hi sach hai. */
    val isFlood: Boolean get() = code == 429
}

/** Asal `classify_send_error` ka kram — pehla match jeetta hai. */
fun classifyTelegramSendError(errorText: String, code: Int = 0): String {
    val blob = errorText.lowercase()
    return when {
        "message_too_long" in blob || "message is too long" in blob || "too long" in blob -> "too_long"
        "can't parse entities" in blob || "cant parse entities" in blob || "can't find end" in blob ||
            "unsupported start tag" in blob || ("entity" in blob && "parse" in blob) -> "bad_format"
        "bot was blocked" in blob || "user is deactivated" in blob || "chat not found" in blob ||
            "bot was kicked" in blob || code == 403 -> "forbidden"
        "message to edit not found" in blob || "message to reply not found" in blob ||
            "thread not found" in blob || "topic_deleted" in blob ||
            "message_id_invalid" in blob -> "not_found"
        code == 429 || "flood" in blob || "retry after" in blob || "too many requests" in blob -> "rate_limited"
        "timed out" in blob || "timeout" in blob || "connection" in blob || "network" in blob -> "transient"
        else -> "unknown"
    }
}
