package com.hermes.agent.gateway.platforms.bluebubbles

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.hermes.agent.plugins.platforms.PlatformJson
import java.net.URLDecoder

// Andar aane wale message ka normalized roop — asal `MessageEvent`
// (gateway/platforms/event.py) ka BlueBubbles hissa, aur webhook
// body ko is roop me badalne wale shuddh helpers.
//
// Adapter ka kaam: BlueBubbles server ke webhook JSON ko is roop
// me badalna, phir gateway/agent ko dena. Session routing isi se
// hoti hai: session = `bluebubbles:<chatGuid ya chatIdentifier>`.
//
// iMessage ki khaas baatein jo asal adapter sambhalta hai:
//  - chat GUID (`iMessage;-;+91...` ya `iMessage;+;...` group),
//    handle (phone/email), chatIdentifier
//  - attachments (photo/voice/video/document) — REST se download
//  - tapbacks (reactions) — message ki tarah aate hain, ignore hote hain
//  - read receipts / typing — sirf private API + helper se

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class BlueBubblesInboundType { TEXT, COMMAND, PHOTO, VIDEO, VOICE, DOCUMENT, OTHER }

/** Message ka source — asal `SessionSource` ka BlueBubbles hissa. */
data class BlueBubblesSource(
    /** Chat GUID (asal `session_chat_id`) — group me `;+;` wala. */
    val chatId: String,
    /** Chat ka naam — chatIdentifier ya sender (asal `chat_name`). */
    val chatName: String?,
    /** dm / group (asal `chat_type`). */
    val chatType: String,
    /** Sender handle — phone ya email (asal `user_id`). */
    val userId: String?,
    val userName: String?,
    /** Alt chat id — asal `chat_id_alt` (chatIdentifier). */
    val chatIdAlt: String?,
    /** Message GUID (asal `message_id`). */
    val messageId: String?
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class BlueBubblesInboundEvent(
    /** Model ko dikhne wala text (attachment ho toh "(attachment)"). */
    val text: String,
    val type: BlueBubblesInboundType,
    val source: BlueBubblesSource,
    /** Message GUID — dedup / restart ke liye. */
    val messageId: String? = null,
    /** Local file paths (vision tool ke liye) — download ke baad. */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    /** Reply anchor — asal `reply_to_message_id` (threadOriginatorGuid / associatedMessageGuid). */
    val replyToMessageId: String? = null,
    /** Kachcha webhook payload (debug ke liye). */
    val rawMessage: JsonObject? = null,
    /** Epoch millis — asal `timestamp`. */
    val timestampMillis: Long = System.currentTimeMillis()
) {
    /** Session id — asal routing: `bluebubbles:<chatGuid ya chatIdentifier>`. */
    val sessionId: String get() = "bluebubbles:${source.chatId}"
}

/** Ek inbound attachment ka kachcha roop (webhook record se). */
data class BlueBubblesAttachmentMeta(
    val guid: String,
    val mimeType: String,
    val transferName: String?,
    val uti: String?
)

// ---- Shuddh helpers (asal ke top-level / static helpers) ----

private val phoneRedactRe = Regex("""\+?\d{7,15}""")
private val emailRedactRe = Regex("""[\w.+-]+@[\w-]+\.[\w.]+""")

/** Asal `_redact` — log me phone/email chhupao. */
fun redactBlueBubblesLog(text: String): String =
    emailRedactRe.replace(phoneRedactRe.replace(text, "[REDACTED]"), "[REDACTED]")

/**
 * Asal `_value(*candidates)` — pehli non-blank string; kuch na
 * mile toh null.
 */
fun blueBubblesFirstValue(vararg candidates: Any?): String? {
    for (c in candidates) {
        if (c is String && c.isNotBlank()) return c.trim()
    }
    return null
}

/** JsonObject se string field — blank ho toh null. */
fun JsonObject.blueBubblesString(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

fun JsonObject.blueBubblesBool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

fun JsonObject.blueBubblesInt(key: String): Int? =
    this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

/**
 * Asal `_parse_webhook_body` — JSON, warna form-encoded jisme koi
 * field (payload/data/message) JSON rakhta hai. Dono fail ho toh
 * khaali object.
 */
fun parseBlueBubblesWebhookBody(raw: ByteArray): JsonObject {
    val body = raw.toString(Charsets.UTF_8)
    runCatching {
        val parsed = PlatformJson.parseToJsonElement(body)
        if (parsed is JsonObject) return parsed
    }
    // Form-encoded: `payload={...}&...` — pehle JSON wala field dhoondho.
    val form = parseFormEncoded(body)
    for (key in listOf("payload", "data", "message")) {
        val field = form[key] ?: continue
        runCatching {
            val parsed = PlatformJson.parseToJsonElement(field)
            if (parsed is JsonObject) return parsed
        }
    }
    return buildJsonObject {}
}

/** `a=1&b=2` form body ko map banao (URL-decode ke saath). */
fun parseFormEncoded(body: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (pair in body.split("&")) {
        if (pair.isBlank()) continue
        val idx = pair.indexOf('=')
        val key = if (idx >= 0) pair.substring(0, idx) else pair
        val value = if (idx >= 0) pair.substring(idx + 1) else ""
        runCatching {
            out[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
        }.getOrElse {
            out[key] = value
        }
    }
    return out
}

/**
 * Asal `_extract_payload_record` — asal message record nikalo:
 * `data` dict, ya `data` list ka pehla dict, ya `message` dict,
 * warna payload khud.
 */
fun extractBlueBubblesPayloadRecord(payload: JsonObject): JsonObject? {
    val data = payload["data"]
    if (data is JsonObject) return data
    if (data is JsonArray) {
        for (item in data) {
            if (item is JsonObject) return item
        }
    }
    val message = payload["message"]
    if (message is JsonObject) return message
    return payload
}

/** Webhook event type — `type` ya `event` field. */
fun blueBubblesEventType(payload: JsonObject): String =
    payload.blueBubblesString("type") ?: payload.blueBubblesString("event") ?: ""

/** Asal tapback check — `associatedMessageType` 2000-2005 / 3000-3005. */
fun isBlueBubblesTapback(record: JsonObject): Boolean {
    val code = record.blueBubblesInt("associatedMessageType") ?: return false
    return code in BLUEBUBBLES_TAPBACK_CODES
}

/** Asal self-message check — `isFromMe` / `fromMe` / `is_from_me`. */
fun isBlueBubblesFromMe(record: JsonObject): Boolean =
    record.blueBubblesBool("isFromMe") == true ||
        record.blueBubblesBool("fromMe") == true ||
        record.blueBubblesBool("is_from_me") == true

/**
 * Asal `_resolve_chat_and_sender` — payload ke kai roopon se
 * `(chatGuid, chatIdentifier, sender)` nikalo. BlueBubbles v1.9+
 * me top-level chatGuid nahi hota — `data.chats[0].guid` me hota hai.
 */
data class BlueBubblesChatAndSender(
    val chatGuid: String?,
    val chatIdentifier: String?,
    val sender: String?
)

fun resolveBlueBubblesChatAndSender(payload: JsonObject, record: JsonObject): BlueBubblesChatAndSender {
    var chatGuid = blueBubblesFirstValue(
        record.blueBubblesString("chatGuid"),
        payload.blueBubblesString("chatGuid"),
        record.blueBubblesString("chat_guid"),
        payload.blueBubblesString("chat_guid"),
        payload.blueBubblesString("guid")
    )
    if (chatGuid == null) {
        val chats = record["chats"] as? JsonArray
        val first = chats?.firstOrNull() as? JsonObject
        if (first != null) {
            chatGuid = first.blueBubblesString("guid") ?: first.blueBubblesString("chatGuid")
        }
    }
    val chatIdentifier = blueBubblesFirstValue(
        record.blueBubblesString("chatIdentifier"),
        record.blueBubblesString("identifier"),
        payload.blueBubblesString("chatIdentifier"),
        payload.blueBubblesString("identifier")
    )
    val handle = record["handle"] as? JsonObject
    val sender = blueBubblesFirstValue(
        handle?.blueBubblesString("address"),
        record.blueBubblesString("sender"),
        record.blueBubblesString("from"),
        record.blueBubblesString("address")
    ) ?: chatIdentifier ?: chatGuid
    // Na chatGuid na chatIdentifier ho toh sender hi chat hai (DM).
    val resolvedIdentifier = if (chatGuid == null && chatIdentifier == null) sender else chatIdentifier
    return BlueBubblesChatAndSender(chatGuid, resolvedIdentifier, sender)
}

/** Group pehchano — asal: `isGroup` ya chatGuid me `;+;`. */
fun isBlueBubblesGroup(record: JsonObject, chatGuid: String?): Boolean =
    record.blueBubblesBool("isGroup") == true || (chatGuid?.contains(";+;") == true)

/** Record se text — `text` / `message` / `body`. */
fun blueBubblesRecordText(record: JsonObject): String =
    blueBubblesFirstValue(
        record.blueBubblesString("text"),
        record.blueBubblesString("message"),
        record.blueBubblesString("body")
    ) ?: ""

/** Record se attachments ki list. */
fun blueBubblesRecordAttachments(record: JsonObject): List<BlueBubblesAttachmentMeta> {
    val arr = record["attachments"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        val guid = obj.blueBubblesString("guid") ?: return@mapNotNull null
        BlueBubblesAttachmentMeta(
            guid = guid,
            mimeType = (obj.blueBubblesString("mimeType") ?: "").lowercase(),
            transferName = obj.blueBubblesString("transferName"),
            uti = obj.blueBubblesString("uti")
        )
    }
}

/**
 * Asal `_collect_attachments` ka type hissa — mime se message type.
 * Koi image ho toh poora event PHOTO (asal: kai attachments me
 * koi image ho toh PHOTO).
 */
fun classifyBlueBubblesAttachments(
    attachments: List<BlueBubblesAttachmentMeta>,
    downloaded: List<String>
): BlueBubblesInboundType {
    if (downloaded.isEmpty()) return BlueBubblesInboundType.TEXT
    val mimes = attachments.map { it.mimeType }
    if (mimes.any { it.startsWith("image/") }) return BlueBubblesInboundType.PHOTO
    val first = attachments.firstOrNull() ?: return BlueBubblesInboundType.DOCUMENT
    val isVoice = first.mimeType.startsWith("audio/") ||
        (first.uti ?: "").endsWith("caf")
    return when {
        isVoice -> BlueBubblesInboundType.VOICE
        first.mimeType.startsWith("video/") -> BlueBubblesInboundType.VIDEO
        first.mimeType.startsWith("audio/") -> BlueBubblesInboundType.VOICE
        else -> BlueBubblesInboundType.DOCUMENT
    }
}

// ---- Mention patterns (asal `compile_mention_patterns`, wakeword-style) ----

/**
 * Asal `_compile_mention_patterns` — raw list / JSON string /
 * comma-separated string / null (defaults) se compiled patterns.
 * Kharab regex chup-chaap chhodo (asal warning + skip).
 */
fun compileBlueBubblesMentionPatterns(raw: Any?): List<Regex> {
    val patterns: List<String> = when (raw) {
        null -> BLUEBUBBLES_DEFAULT_MENTION_PATTERNS
        is Collection<*> -> raw.mapNotNull { it?.toString() }.filter { it.isNotBlank() }
        is String -> parseMentionPatternsString(raw).ifEmpty { listOf(raw) }
        else -> listOf(raw.toString())
    }
    return patterns.mapNotNull { pattern ->
        runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
    }
}

/** Asal `_message_matches_mention_patterns` — koi pattern text me mile. */
fun blueBubblesMatchesMentionPatterns(text: String, patterns: List<Regex>): Boolean =
    text.isNotEmpty() && patterns.any { it.containsMatchIn(text) }

/**
 * Asal `_clean_mention_text` — sirf shuru wala wake word hatao.
 * Pattern regex hai, isliye beech me milne wala shabd kabhi na
 * hatao. Kuch na bache toh asal text wapas.
 */
fun cleanBlueBubblesMentionText(text: String, patterns: List<Regex>): String {
    val stripped = text.trimStart()
    for (pattern in patterns) {
        val match = pattern.matchAt(stripped, 0) ?: continue
        val rest = stripped.substring(match.range.last + 1).trimStart(' ', ',', ':', '-')
        return rest.ifEmpty { text }
    }
    return text
}

// ---- Markdown strip (asal `helpers.strip_markdown`, keep_link_targets=True) ----

/**
 * Asal `strip_markdown(keep_link_targets=True)` — iMessage bare
 * URL khud link bana deta hai, isliye `[label](url)` → `label`
 * newline `url` hota hai; non-http target par sirf label.
 * Rules ka kram asal `_STRIP_RULES` jaisa hai.
 */
fun stripMarkdownForIMessage(text: String): String {
    var out = text
    out = Regex("""\*\*(.+?)\*\*""", setOf(RegexOption.DOT_MATCHES_ALL)).replace(out, "$1")
    out = Regex("""\*(.+?)\*""", setOf(RegexOption.DOT_MATCHES_ALL)).replace(out, "$1")
    out = Regex("""\b__(?![\s_])(.+?)(?<![\s_])__\b""", setOf(RegexOption.DOT_MATCHES_ALL)).replace(out, "$1")
    out = Regex("""\b_(?![\s_])(.+?)(?<![\s_])_\b""", setOf(RegexOption.DOT_MATCHES_ALL)).replace(out, "$1")
    out = Regex("""```[a-zA-Z0-9_+-]*\n?""").replace(out, "")
    out = Regex("""`(.+?)`""").replace(out, "$1")
    out = Regex("""^#{1,6}\s+""", RegexOption.MULTILINE).replace(out, "")
    out = Regex("""\[([^\]]+)\]\(([^)]+)\)""").replace(out) { match ->
        val label = match.groupValues[1].trim()
        val target = match.groupValues[2].trim()
        if (!target.startsWith("http://", ignoreCase = true) &&
            !target.startsWith("https://", ignoreCase = true)
        ) {
            label
        } else if (label == target) {
            target
        } else {
            "$label\n$target"
        }
    }
    out = Regex("""\n{3,}""").replace(out, "\n\n")
    return out.trim()
}

// ---- Mime → ext (asal closed maps, `media_cache.ext_for_mime` overrides) ----

/**
 * Asal closed image map — unlisted mime `.jpg` par girta hai
 * (historical: heic/heif/tiff bhi `.jpg`).
 */
fun blueBubblesImageExt(mime: String): String = when (mime.lowercase()) {
    "image/jpeg" -> ".jpg"
    "image/png" -> ".png"
    "image/gif" -> ".gif"
    "image/webp" -> ".webp"
    "image/heic", "image/heif", "image/tiff" -> ".jpg"
    else -> ".jpg"
}

/**
 * Asal closed audio map — unlisted mime `.mp3` par girta hai
 * (historical: x-caf → `.mp3`, aac/mp4 → `.m4a`).
 */
fun blueBubblesAudioExt(mime: String): String = when (mime.lowercase()) {
    "audio/mp3", "audio/mpeg" -> ".mp3"
    "audio/ogg" -> ".ogg"
    "audio/wav" -> ".wav"
    "audio/x-caf" -> ".mp3"
    "audio/mp4" -> ".m4a"
    "audio/aac" -> ".m4a"
    else -> ".mp3"
}

/** Asal `_closed_ext` — video/document ke liye transferName ya fallback naam. */
fun blueBubblesDocumentName(transferName: String?, fallbackGuid: String): String {
    val name = transferName?.trim().orEmpty()
    if (name.isNotEmpty()) return name
    return "file_${fallbackGuid.take(8)}"
}

/** Asal `_looks_like_image` (base.py) — image magic bytes check. */
fun blueBubblesLooksLikeImage(data: ByteArray): Boolean {
    if (data.size < 4) return false
    val png = data.size >= 8 && data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
        data[2] == 0x4E.toByte() && data[3] == 0x47.toByte()
    val jpeg = data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte()
    val gif = data.size >= 6 && (data.copyOfRange(0, 6).toString(Charsets.US_ASCII) == "GIF87a" ||
        data.copyOfRange(0, 6).toString(Charsets.US_ASCII) == "GIF89a")
    val bmp = data[0] == 0x42.toByte() && data[1] == 0x4D.toByte()
    val webp = data.size >= 12 && data.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
        data.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"
    return png || jpeg || gif || bmp || webp
}

/** Webhook auth token — asal `_webhook_token`: query password/guid ya header. */
fun blueBubblesWebhookToken(query: Map<String, String>, headers: Map<String, String>): String? {
    val lowerHeaders = headers.entries.associate { it.key.lowercase() to it.value }
    return query["password"]?.takeIf { it.isNotEmpty() }
        ?: query["guid"]?.takeIf { it.isNotEmpty() }
        ?: lowerHeaders["x-password"]?.takeIf { it.isNotEmpty() }
        ?: lowerHeaders["x-guid"]?.takeIf { it.isNotEmpty() }
        ?: lowerHeaders["x-bluebubbles-guid"]?.takeIf { it.isNotEmpty() }
}

/** Asal `truncate_message` ka BlueBubbles roop — `(1/3)` suffix hatao. */
fun stripBlueBubblesPaginationSuffix(chunk: String): String =
    Regex("""\s*\(\d+/\d+\)$""").replace(chunk, "")

/** Chat GUID jaisa target — asal: `;` wala raw GUID seedha pass-through. */
fun isBlueBubblesRawChatGuid(target: String): Boolean = ";" in target

/** Address jaisa target — email ya `+` phone (asal `_create_chat_for_handle` gate). */
fun isBlueBubblesAddressTarget(target: String): Boolean =
    "@" in target || Regex("""^\+\d+""").containsMatchIn(target)
