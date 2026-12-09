package com.hermes.agent.gateway.platforms.weixin

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// Andar aane wale message ka normalized roop — asal `MessageEvent`
// (gateway/platforms/event.py) ka Weixin hissa.
//
// Adapter ka kaam: iLink `getupdates` ka kachcha message is roop
// me badalna, phir gateway/agent ko dena. Session routing isi se
// hoti hai: session = `weixin:<chatId>` (DM me chatId = sender id,
// group me room id).
//
// Auth yaha NAHI hoti — `WeixinAccessPolicy` (neeche) sirf intake
// gate hai; pairing ka faisla baad me `PairingStore` /
// `MessagingAuthorizer` se hota hai (HermesApp wiring).

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class WeixinInboundType { TEXT, COMMAND, PHOTO, VIDEO, VOICE, DOCUMENT }

/** Message ka source — asal `SessionSource` ka Weixin hissa. */
data class WeixinSource(
    val chatId: String,
    /** dm / group. */
    val chatType: String,
    val userId: String?,
    val userName: String?,
    val messageId: String?
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class WeixinInboundEvent(
    /** Model ko dikhne wala text (quote samet). */
    val text: String,
    val type: WeixinInboundType,
    val source: WeixinSource,
    /** iLink `message_id` — dedup / receipt ke liye. */
    val messageId: String?,
    /** Local file paths (vision / STT ke liye) — download ke baad. */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    /** Kachcha iLink message (debug ke liye). */
    val rawMessage: JsonObject,
    /** Epoch millis — asal `datetime.now()` receive waqt. */
    val timestampMillis: Long = System.currentTimeMillis()
) {
    /** Session id — asal routing: `weixin:<chatId>`. */
    val sessionId: String get() = "weixin:${source.chatId}"

    /** Asal `MessageEvent.is_command` — `/` se shuru ho toh command. */
    val isCommand: Boolean get() = text.trimStart().startsWith("/")
}

/** Inbound media item ka spec — asal `_INBOUND_MEDIA` table. */
data class WeixinInboundMediaSpec(
    /** `image_item` / `video_item` / `file_item` / `voice_item`. */
    val itemKey: String,
    val timeoutSeconds: Double,
    /** Cache file ka suffix / naam. */
    val cacheSuffix: String,
    /** Mime — null = file_name se guess karo. */
    val mime: String?,
    val label: String
)

/** Asal `_INBOUND_MEDIA`: item type → spec. */
fun weixinInboundMediaSpec(itemType: Int): WeixinInboundMediaSpec? = when (itemType) {
    WEIXIN_ITEM_IMAGE -> WeixinInboundMediaSpec(
        "image_item", WEIXIN_MEDIA_DOWNLOAD_IMAGE_SECONDS, ".jpg", "image/jpeg", "image"
    )
    WEIXIN_ITEM_VIDEO -> WeixinInboundMediaSpec(
        "video_item", WEIXIN_MEDIA_DOWNLOAD_VIDEO_SECONDS, "video.mp4", "video/mp4", "video"
    )
    WEIXIN_ITEM_FILE -> WeixinInboundMediaSpec(
        "file_item", WEIXIN_MEDIA_DOWNLOAD_FILE_SECONDS, "", null, "file"
    )
    WEIXIN_ITEM_VOICE -> WeixinInboundMediaSpec(
        "voice_item", WEIXIN_MEDIA_DOWNLOAD_VOICE_SECONDS, ".silk", "audio/silk", "voice"
    )
    else -> null
}

/** Outbound media builder — asal `_outbound_media_builder`: mime/ext se media_type + item kind. */
enum class WeixinOutboundMediaKind { IMAGE, VIDEO, VOICE, FILE }

fun weixinOutboundMediaKind(path: String, mime: String?, forceFileAttachment: Boolean = false): Pair<Int, WeixinOutboundMediaKind> {
    val lower = path.lowercase()
    if (mime?.startsWith("image/") == true) return WEIXIN_MEDIA_IMAGE to WeixinOutboundMediaKind.IMAGE
    if (mime?.startsWith("video/") == true) return WEIXIN_MEDIA_VIDEO to WeixinOutboundMediaKind.VIDEO
    if (lower.endsWith(".silk") && !forceFileAttachment) return WEIXIN_MEDIA_VOICE to WeixinOutboundMediaKind.VOICE
    val ext = lower.substringAfterLast('.', "")
    if (ext in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")) {
        return WEIXIN_MEDIA_IMAGE to WeixinOutboundMediaKind.IMAGE
    }
    if (ext in setOf("mp4", "mov", "mkv", "webm", "m4v", "3gp")) {
        return WEIXIN_MEDIA_VIDEO to WeixinOutboundMediaKind.VIDEO
    }
    return WEIXIN_MEDIA_FILE to WeixinOutboundMediaKind.FILE
}

/**
 * iLink message → normalized event (media download ke BINA — media
 * paths adapter bhar-ta hai, `WeixinAdapter` dekho). Text nikaalna,
 * chat-type guess aur type mapping yahi hota hai.
 */
fun buildWeixinInboundEvent(
    message: JsonObject,
    accountId: String,
    mediaPaths: List<String> = emptyList(),
    mediaTypes: List<String> = emptyList()
): WeixinInboundEvent? {
    val senderId = message["from_user_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (senderId.isEmpty()) return null
    val messageId = message["message_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val items = weixinItemList(message)
    val text = weixinExtractText(items)
    val (chatType, chatId) = weixinGuessChatType(message, accountId)
    val type = weixinMessageTypeFromMedia(mediaTypes, text)
    return WeixinInboundEvent(
        text = text,
        type = type,
        source = WeixinSource(
            chatId = chatId.ifEmpty { senderId },
            chatType = chatType,
            userId = senderId,
            userName = senderId,
            messageId = messageId
        ),
        messageId = messageId,
        mediaPaths = mediaPaths,
        mediaTypes = mediaTypes,
        rawMessage = message
    )
}

// -- Access policy -----------------------------------------------------------

/**
 * Asal `OwnAccessPolicyMixin` (`access_policy_mixin.py`) ka Weixin
 * roop — DM/group intake gate.
 *
 *  - DM `pairing` (default): pairing handshake chal sake, isliye
 *    har pehchan wale sender ko intake tak aane do; pairing gate
 *    baad me chalta hai (`PairingStore.isApproved("weixin", user)`).
 *    Khaali principal kabhi admit nahi hota.
 *  - DM `allowlist`: sirf `allowFrom` me ho toh.
 *  - DM `open`: sirf jab `allowAllUsers` opt-in ho
 *    (`WEIXIN_ALLOW_ALL_USERS` / `GATEWAY_ALLOW_ALL_USERS` truthy).
 *  - DM `disabled` / unknown: mana.
 *  - Group `allowlist`: sirf `groupAllowFrom` me ho toh (chat id se).
 *  - Group `open`: sab; `disabled` / `pairing` / unknown: mana.
 *
 * Fail-closed: scope me miss ho toh default (mana), kabhi doosre
 * profile ka env borrow nahi (asal #93522 / #86905).
 */
class WeixinAccessPolicy(
    val dmPolicy: String = "pairing",
    val groupPolicy: String = "disabled",
    val allowFrom: Set<String> = emptySet(),
    val groupAllowFrom: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false
) {
    /** Asal `_is_dm_allowed` — strict DM authorization (pairing access NAHI deta). */
    fun isDmAllowed(senderId: String): Boolean {
        if (dmPolicy == "allowlist") return senderId in allowFrom
        return dmPolicy == "open" && allowAllUsers
    }

    /** Asal `_is_dm_intake_allowed` — pairing admit karta hai taaki handshake chal sake. */
    fun isDmIntakeAllowed(senderId: String): Boolean {
        val principal = senderId.trim()
        if (principal.isEmpty()) return false
        return dmPolicy == "pairing" || isDmAllowed(principal)
    }

    /** Asal `_is_group_allowed` — `disabled` / `pairing` / unknown kabhi group traffic nahi bhejte. */
    fun isGroupAllowed(chatId: String): Boolean {
        if (groupPolicy == "allowlist") return chatId in groupAllowFrom
        return groupPolicy == "open"
    }
}
