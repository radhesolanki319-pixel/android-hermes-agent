package com.hermes.agent.plugins.platforms.whatsapp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Andar aane wale WhatsApp message ka normalized roop — asal
// `MessageEvent` (gateway/platforms/event.py) ka WhatsApp hissa,
// Telegram ke `TelegramInboundEvent` jaisa.
//
// Adapter ka kaam: Cloud webhook ya Baileys bridge ka kachcha
// message is roop me badalna, phir gateway/agent ko dena. Session
// routing isi se hoti hai: session = `whatsapp:<wa_id>` (DM) ya
// `whatsapp:<group_jid>` (Baileys group).

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class WhatsAppInboundType { TEXT, PHOTO, VIDEO, VOICE, AUDIO, DOCUMENT, LOCATION, STICKER, OTHER }

/** Message ka source — asal `SessionSource` ka WhatsApp hissa. */
data class WhatsAppSource(
    val chatId: String,
    val chatName: String?,
    /** dm / group. */
    val chatType: String,
    val userId: String?,
    val userName: String?,
    val messageId: String,
    /** Owner-typed inbound (fromMe) — asal `whatsapp_from_owner`. */
    val fromOwner: Boolean = false
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class WhatsAppInboundEvent(
    /** Model ko dikhne wala text (caption / document inject samet). */
    val text: String,
    val type: WhatsAppInboundType,
    val source: WhatsAppSource,
    /** Cloud wamid ya bridge messageId — dedup + reply ke liye. */
    val messageId: String?,
    /** Local file paths (vision/audio tool ke liye) — download ke baad. */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    /** Kaun se media ka text body me inject hua (asal `media_text_inlined`). */
    val mediaTextInlined: List<Boolean> = emptyList(),
    val replyToMessageId: String? = null,
    val replyToText: String? = null,
    val replyToAuthorId: String? = null,
    val replyToIsOwnMessage: Boolean = false,
    /** Asal `metadata` — `whatsapp_native_type` / `whatsapp_native` / owner flag. */
    val metadata: Map<String, String> = emptyMap(),
    /** Kachcha webhook/bridge message (debug ke liye). */
    val rawMessage: JsonObject,
    /** Epoch seconds — webhook me `timestamp` ho toh. */
    val timestampSeconds: Long = 0
) {
    /** Session id — asal routing: `whatsapp:<chat_id>`. */
    val sessionId: String
        get() = "whatsapp:${source.chatId}"
}

// -- Cloud API message mapping (asal `whatsapp_cloud.py`) ----------------

/** Cloud inbound media kinds — asal `_INBOUND_MEDIA_KINDS`. */
val WHATSAPP_CLOUD_INBOUND_MEDIA_KINDS = setOf(
    "image", "video", "audio", "voice", "document", "sticker"
)

/**
 * Contentless envelopes — asal `_CONTENTLESS_KINDS`: koi user
 * utterance nahi; aage badhaya toh khaali agent turn shuru hota.
 */
val WHATSAPP_CLOUD_CONTENTLESS_KINDS = setOf(
    "system", "reaction", "unsupported", "unknown"
)

/** Asal `_MESSAGE_TYPE_BY_KIND`. */
fun whatsappTypeForCloudKind(kind: String): WhatsAppInboundType = when (kind) {
    "text", "button", "interactive", "location", "contacts" -> WhatsAppInboundType.TEXT
    "image" -> WhatsAppInboundType.PHOTO
    "video" -> WhatsAppInboundType.VIDEO
    "audio", "voice" -> WhatsAppInboundType.VOICE
    "document" -> WhatsAppInboundType.DOCUMENT
    "sticker" -> WhatsAppInboundType.PHOTO
    else -> WhatsAppInboundType.TEXT
}

/**
 * Cloud message se body text — asal `_BODY_BY_KIND`: text →
 * `text.body`, button → `button.text`, interactive → tap wale
 * button/list ka title, media kinds → caption.
 */
fun extractCloudMessageBody(raw: JsonObject): String {
    val kind = raw["type"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
    return when (kind) {
        "text" -> raw["text"]?.jsonObject?.get("body")?.jsonPrimitive?.contentOrNull
        "button" -> raw["button"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
        "interactive" -> {
            val inter = raw["interactive"]?.jsonObject
            val inner = inter?.get("button_reply")?.jsonObject
                ?: inter?.get("list_reply")?.jsonObject
            inner?.get("title")?.jsonPrimitive?.contentOrNull
        }
        in WHATSAPP_CLOUD_INBOUND_MEDIA_KINDS -> {
            raw[kind]?.jsonObject?.get("caption")?.jsonPrimitive?.contentOrNull
        }
        else -> null
    }.orEmpty()
}

/** Interactive tap ka inner — asal `_interactive_inner`. */
fun cloudInteractiveInner(raw: JsonObject): JsonObject? {
    val inter = raw["interactive"]?.jsonObject ?: return null
    return inter["button_reply"]?.jsonObject ?: inter["list_reply"]?.jsonObject
}

/** Cloud message ka media block (`image`/`video`/...) — id + mime + caption. */
data class WhatsAppCloudMediaRef(
    val mediaId: String,
    val mimeType: String,
    val caption: String?,
    val fileName: String?
)

fun cloudMediaRef(raw: JsonObject, kind: String): WhatsAppCloudMediaRef? {
    val inner = raw[kind]?.jsonObject ?: return null
    val mediaId = inner["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (mediaId.isEmpty()) return null
    return WhatsAppCloudMediaRef(
        mediaId = mediaId,
        mimeType = inner["mime_type"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        caption = inner["caption"]?.jsonPrimitive?.contentOrNull,
        fileName = if (kind == "document") {
            inner["filename"]?.jsonPrimitive?.contentOrNull
        } else null
    )
}

// -- Baileys bridge message mapping (asal `plugins/platforms/whatsapp/adapter.py`) --

/** Bridge native media type → event type — asal `_NATIVE_MEDIA_TYPES`. */
val WHATSAPP_BRIDGE_NATIVE_MEDIA_TYPES = mapOf(
    "location" to WhatsAppInboundType.LOCATION,
    "live_location" to WhatsAppInboundType.LOCATION,
    "sticker" to WhatsAppInboundType.STICKER
)

/**
 * Inbound mediaType substring → kind — asal `_MEDIA_NEEDLES`.
 * KRAM ZAROORI HAI: "ptt" (voice note) "audio" se pehle aana
 * chahiye, warna voice note audio ban jata hai.
 */
val WHATSAPP_BRIDGE_MEDIA_NEEDLES = listOf(
    "image" to WhatsAppInboundType.PHOTO,
    "video" to WhatsAppInboundType.VIDEO,
    "ptt" to WhatsAppInboundType.VOICE,
    "audio" to WhatsAppInboundType.AUDIO
)

/** MessageType → (bridge label, default mime) — asal `_MEDIA_INFO`. */
val WHATSAPP_BRIDGE_MEDIA_INFO = mapOf(
    WhatsAppInboundType.PHOTO to ("image" to "image/jpeg"),
    WhatsAppInboundType.VOICE to ("audio" to "audio/ogg"),
    WhatsAppInboundType.AUDIO to ("audio" to "audio/mpeg"),
    WhatsAppInboundType.VIDEO to ("video" to "video/mp4"),
    WhatsAppInboundType.DOCUMENT to ("document" to "")
)

/** Bridge kind → event type — asal `_MEDIA_TYPE_BY_BRIDGE_KIND`. */
val WHATSAPP_BRIDGE_KIND_TO_TYPE = mapOf(
    "image" to WhatsAppInboundType.PHOTO,
    "video" to WhatsAppInboundType.VIDEO,
    "audio" to WhatsAppInboundType.VOICE,
    "document" to WhatsAppInboundType.DOCUMENT
)

/** Quoted media kind → mime — asal `_QUOTED_MIME_BY_BRIDGE_KIND`. */
val WHATSAPP_BRIDGE_QUOTED_MIME = mapOf(
    "image" to "image/jpeg",
    "video" to "video/mp4",
    "gif" to "video/mp4",
    "audio" to "audio/ogg",
    "ptt" to "audio/ogg",
    "document" to "application/octet-stream",
    "sticker" to "image/webp"
)

/** Bridge se aaya kachcha message — `GET /messages` ka ek item. */
data class WhatsAppBridgeMessage(
    val chatId: String,
    val senderId: String,
    val senderName: String?,
    val chatName: String?,
    val isGroup: Boolean,
    val body: String,
    val mediaType: String,
    val hasMedia: Boolean,
    val mediaUrls: List<String>,
    val mime: String,
    val nativeType: String,
    val messageId: String?,
    val readReceiptKey: JsonObject?,
    val hasQuotedMessage: Boolean,
    val quotedMessageId: String?,
    val quotedText: String?,
    val quotedParticipant: String?,
    val quotedMediaType: String?,
    val quotedMediaUrls: List<String>,
    val fromOwner: Boolean,
    val botIds: List<String>,
    val mentionedIds: List<String>,
    val raw: JsonObject
) {
    companion object {
        fun fromJson(raw: JsonObject): WhatsAppBridgeMessage {
            fun str(key: String): String =
                raw[key]?.jsonPrimitive?.contentOrNull.orEmpty()
            fun strList(key: String): List<String> =
                (raw[key] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            return WhatsAppBridgeMessage(
                chatId = str("chatId"),
                senderId = str("senderId"),
                senderName = str("senderName").ifEmpty { null },
                chatName = str("chatName").ifEmpty { null },
                isGroup = raw["isGroup"]?.jsonPrimitive?.contentOrNull
                    ?.toBooleanStrictOrNull() ?: false,
                body = str("body"),
                mediaType = str("mediaType"),
                hasMedia = raw["hasMedia"]?.jsonPrimitive?.contentOrNull
                    ?.toBooleanStrictOrNull() ?: false,
                mediaUrls = strList("mediaUrls"),
                mime = str("mime"),
                nativeType = str("nativeType"),
                messageId = str("messageId").ifEmpty { null },
                readReceiptKey = raw["readReceiptKey"]?.jsonObject,
                hasQuotedMessage = raw["hasQuotedMessage"]?.jsonPrimitive?.contentOrNull
                    ?.toBooleanStrictOrNull() ?: false,
                quotedMessageId = str("quotedMessageId").ifEmpty { null },
                quotedText = str("quotedText").ifEmpty { null },
                quotedParticipant = str("quotedParticipant").ifEmpty { null },
                quotedMediaType = str("quotedMediaType").ifEmpty { null },
                quotedMediaUrls = strList("quotedMediaUrls"),
                fromOwner = raw["fromOwner"]?.jsonPrimitive?.contentOrNull
                    ?.toBooleanStrictOrNull() ?: false,
                botIds = strList("botIds"),
                mentionedIds = strList("mentionedIds"),
                raw = raw
            )
        }
    }

    /**
     * Asal `_classify_bridge_message` — native type pehle, phir
     * hasMedia, phir needle kram (ptt audio se pehle).
     */
    fun classifyType(): WhatsAppInboundType {
        WHATSAPP_BRIDGE_NATIVE_MEDIA_TYPES[mediaType]?.let { return it }
        if (!hasMedia) return WhatsAppInboundType.TEXT
        for ((needle, kind) in WHATSAPP_BRIDGE_MEDIA_NEEDLES) {
            if (needle in mediaType) return kind
        }
        return WhatsAppInboundType.DOCUMENT
    }

    /** Gating input banao (mention/reply/group niyam ke liye). */
    fun toGateInput(): WhatsAppGateInput = WhatsAppGateInput(
        chatId = chatId,
        senderId = senderId,
        isGroup = isGroup,
        body = body,
        botIds = botIds,
        mentionedIds = mentionedIds,
        quotedParticipant = quotedParticipant
    )
}

/** Local file → bridge `mediaType` — asal `_bridge_media_type`. */
fun bridgeMediaTypeForFile(filePath: String, isVoice: Boolean, forceDocument: Boolean): String {
    if (forceDocument) return "document"
    if (isVoice) return "audio"
    return when (filePath.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg", "png", "webp", "gif" -> "image"
        "mp4", "mov", "avi", "mkv", "webm", "3gp" -> "video"
        "ogg", "opus", "mp3", "wav", "m4a", "flac" -> "audio"
        else -> "document"
    }
}

/**
 * Outbound mention list saaf karo — asal `_normalize_outbound_mentions`:
 * valid participant JIDs, duplicate hatao, kram wahi.
 */
fun normalizeOutboundMentions(mentions: List<String>?): List<String> {
    val seen = LinkedHashSet<String>()
    for (m in mentions.orEmpty()) {
        val jid = normalizeWhatsappMentionJid(m)
        if (jid.isNotEmpty()) seen.add(jid)
    }
    return seen.toList()
}
