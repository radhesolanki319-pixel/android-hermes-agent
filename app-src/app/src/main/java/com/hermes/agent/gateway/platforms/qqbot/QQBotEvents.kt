package com.hermes.agent.gateway.platforms.qqbot

import java.util.Random
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

// Inbound mapping — asal adapter.py ka `_on_message` / `_handle_*` /
// `_ingest` / `_process_quoted_context` hissa, shuddh (pure) roop me.
// Network / file I/O yahan nahi hai — woh adapter me hai, taaki yeh
// functions fixture-test ho sakein bina server ke.

// ---- Normalized event (asal `MessageEvent` ka QQ hissa) ----

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class QQBotMessageType { TEXT, PHOTO, VIDEO, VOICE, DOCUMENT }

/** Message ka source — asal `SessionSource` ka QQ hissa. */
data class QQBotSource(
    /** QQ chat id: c2c me user openid, group me group openid, guild me channel id, dm me guild id. */
    val chatId: String,
    /** Asal `build_source` chat_type: `dm` ya `group`. */
    val chatType: String,
    /** QQ chat kind: `c2c` | `group` | `guild` | `dm` — send path isi se chunta hai. */
    val qqChatType: String,
    val userId: String?,
    val userName: String?,
    val messageId: String
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class QQBotInboundEvent(
    val text: String,
    val type: QQBotMessageType,
    val source: QQBotSource,
    /** QQ message id (dedup + typing + reply anchor). */
    val messageId: String,
    /** Cached local image paths (vision ke liye). */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    /** Kachcha WS dispatch `d` (debug ke liye). */
    val rawMessage: JsonObject,
    /** Epoch millis — asal `_parse_qq_timestamp`. */
    val timestampMillis: Long = 0,
    /** Original WS dispatch type, jaise `C2C_MESSAGE_CREATE`. */
    val eventType: String = ""
) {
    /** Session key — asal `_source_session_key` (namespace `main` default; multiplex me HermesApp profile deta hai). */
    fun sessionKey(profile: String = "main"): String =
        qqBotSessionKey(profile, source.chatType, source.chatId, source.userId)
}

// ---- JSON chhote helpers (yahi file ke andar, duplicate naam se bacho) ----

fun JsonObject.qqStr(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

fun JsonObject.qqInt(key: String): Int =
    this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0

fun JsonObject.qqObj(key: String): JsonObject? =
    this[key]?.jsonObject

fun JsonObject.qqLong(key: String): Long? =
    this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()

// ---- Session key (asal `build_session_key` layout) ----

/**
 * Session key — asal layout `agent:<ns>:qqbot:<chat_type>:<chat_id>[:<user_id>]`.
 * DM me user slot nahi hota (chat hi user hai); group me participant
 * judta hai (asal `group_sessions_per_user = True`).
 */
fun qqBotSessionKey(profile: String, chatType: String, chatId: String, userId: String? = null): String {
    val ns = profile.ifEmpty { "main" }
    val base = "agent:$ns:qqbot:$chatType:$chatId"
    return if (chatType == "dm" || userId.isNullOrEmpty()) base else "$base:$userId"
}

/**
 * Session key parse karo — asal `_parse_gateway_session_key`.
 * Namespace slot koi bhi non-empty ho sakta hai (multiplex profile);
 * authorization me woh kabhi nahi padha jata.
 */
fun qqBotParseGatewaySessionKey(sessionKey: String?): Map<String, String>? {
    val parts = (sessionKey.orEmpty()).split(":")
    if (parts.size < 5 || parts[0] != "agent" || parts[1].isEmpty()) return null
    val parsed = mutableMapOf(
        "platform" to parts[2],
        "chat_type" to parts[3],
        "chat_id" to parts[4]
    )
    if (parts.size > 5) parsed["user_id"] = parts[5]
    return parsed
}

/**
 * Interaction authorization — asal `_is_authorized_interaction_for_session`.
 * c2c/dm: operator hi chat hona chahiye. group/guild: event chat ==
 * session chat aur operator == session user.
 */
fun qqBotIsAuthorizedInteractionForSession(event: QQBotInteractionEvent, sessionKey: String): Boolean {
    val parsed = qqBotParseGatewaySessionKey(sessionKey) ?: return false
    val operator = event.operatorOpenid.trim()
    if (parsed["platform"] != "qqbot" || operator.isEmpty()) return false
    val chatType = parsed["chat_type"].orEmpty()
    val chatId = parsed["chat_id"].orEmpty()
    if (chatType == "c2c" || chatType == "dm") {
        return chatId.isNotEmpty() && operator == chatId
    }
    if (chatType == "group" || chatType == "guild") {
        val eventChat = (event.groupOpenid.ifEmpty { event.guildId }).trim()
        if (eventChat.isEmpty() || eventChat != chatId) return false
        val sessionUser = parsed["user_id"].orEmpty().trim()
        return sessionUser.isNotEmpty() && operator == sessionUser
    }
    return false
}

/** Update-prompt click ki session key — asal `_update_prompt_session_key` (scene = chat_type). */
fun qqBotUpdatePromptSessionKey(event: QQBotInteractionEvent, profile: String = "main"): String {
    val chat = event.groupOpenid.ifEmpty { event.guildId.ifEmpty { event.userOpenid } }
    return qqBotSessionKey(profile, event.scene, chat)
}

// ---- Text helpers (asal `_strip_at_mention`, `_append_block`, `_merge_quote_into`) ----

/** Group message se shuru wala @mention hatao — asal `_strip_at_mention`. */
fun qqBotStripAtMention(content: String): String =
    content.trim().replace(Regex("^@\\S+\\s*"), "")

/** Block ko blank line ke baad jodo — asal `_append_block`. */
fun qqBotAppendBlock(text: String, block: String): String =
    if (text.isBlank()) block else (text + "\n\n" + block).trim()

/** Quote block ko text ke upar jodo — asal `_merge_quote_into`. */
fun qqBotMergeQuoteInto(text: String, quoteBlock: String): String {
    if (quoteBlock.isEmpty()) return text
    return if (text.isBlank()) quoteBlock else "$quoteBlock\n\n$text".trim()
}

// ---- Message type / attachment classification ----

/** Media type se MessageType — asal `_detect_message_type`. */
fun qqBotDetectMessageType(mediaPaths: List<String>, mediaTypes: List<String>): QQBotMessageType {
    if (mediaPaths.isEmpty()) return QQBotMessageType.TEXT
    if (mediaTypes.isEmpty()) return QQBotMessageType.PHOTO
    val first = mediaTypes[0].lowercase()
    if ("audio" in first || "voice" in first || "silk" in first) return QQBotMessageType.VOICE
    if ("video" in first) return QQBotMessageType.VIDEO
    if ("image" in first || "photo" in first) return QQBotMessageType.PHOTO
    return QQBotMessageType.TEXT
}

/** Attachment ki kism — asal `_process_attachments` ka faisla hissa. */
enum class QQBotAttachmentKind { IMAGE, VOICE, OTHER }

/** Voice pehchan — asal `_is_voice_content_type` (content_type=file kabhi STT me nahi jata). */
fun qqBotIsVoiceContentType(contentType: String, filename: String): Boolean {
    val ct = contentType.trim().lowercase()
    if (ct == "voice" || ct.startsWith("audio/")) return true
    if (ct == "file") return false
    val lower = filename.trim().lowercase()
    return QQBOT_VOICE_EXTENSIONS.any { lower.endsWith(it) }
}

/** Attachment classify karo: voice > image > baaki file. */
fun qqBotClassifyAttachment(contentType: String, filename: String): QQBotAttachmentKind {
    if (qqBotIsVoiceContentType(contentType, filename)) return QQBotAttachmentKind.VOICE
    return if (contentType.trim().lowercase().startsWith("image/")) QQBotAttachmentKind.IMAGE
    else QQBotAttachmentKind.OTHER
}

// ---- Magic bytes (asal `_MAGIC_EXTS` / `_guess_ext_from_data`) ----

private val QQBOT_MAGIC_EXTS: List<Pair<ByteArray, String>> = listOf(
    "#!SILK".toByteArray() to ".silk",
    byteArrayOf(0x02, 0x21) to ".silk",
    "RIFF".toByteArray() to ".wav",
    "fLaC".toByteArray() to ".flac",
    byteArrayOf(0xFF.toByte(), 0xFB.toByte()) to ".mp3",
    byteArrayOf(0xFF.toByte(), 0xF3.toByte()) to ".mp3",
    byteArrayOf(0xFF.toByte(), 0xF2.toByte()) to ".mp3",
    byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75) to ".ogg",
    "OggS".toByteArray() to ".ogg"
)

/** Magic bytes se extension andazo — asal `_guess_ext_from_data` (na pata ho toh .amr, QQ ka sabse aam). */
fun qqBotGuessExtFromData(data: ByteArray): String {
    for ((magic, ext) in QQBOT_MAGIC_EXTS) {
        if (data.size >= magic.size && data.copyOfRange(0, magic.size).contentEquals(magic)) return ext
    }
    return ".amr"
}

/** SILK lagta hai ya nahi — asal `_looks_like_silk`. */
fun qqBotLooksLikeSilk(data: ByteArray): Boolean = qqBotGuessExtFromData(data) == ".silk"

// ---- Timestamp / msg_seq ----

/**
 * QQ timestamp parse karo — asal `_parse_qq_timestamp`: ISO 8601
 * string (aaj) ya integer ms (legacy). Na bane toh ab ka waqt.
 * Returns epoch millis.
 */
fun qqBotParseTimestampMillis(raw: String?): Long {
    if (!raw.isNullOrBlank()) {
        runCatching {
            return java.time.Instant.parse(raw.trim()).toEpochMilli()
        }
        runCatching {
            // `fromisoformat` jaisi bina-Z wali ISO bhi chal jani chahiye.
            return java.time.OffsetDateTime.parse(raw.trim()).toInstant().toEpochMilli()
        }
        runCatching {
            return raw.trim().toLong()
        }
    }
    return System.currentTimeMillis()
}

/** Message sequence 0..65535 — asal `_next_msg_seq` (time xor random). */
fun qqBotNextMsgSeq(seed: String = ""): Int {
    val timePart = (System.currentTimeMillis() / 1000 % 100_000_000).toInt()
    val rand = Random(System.nanoTime() xor seed.hashCode().toLong()).nextInt(65536)
    return (timePart xor rand) % 65536
}

// ---- REST paths / text body (asal `_rest_path`, `_messages_path`, `_build_text_body`) ----

/** `/v2/{users|groups}/{id}/{endpoint}` — asal `_rest_path`. */
fun qqBotRestPath(chatType: String, targetId: String, endpoint: String): String {
    val kind = if (chatType == "c2c") "users" else "groups"
    return "/v2/$kind/$targetId/$endpoint"
}

/** Messages path — asal `_messages_path`. */
fun qqBotMessagesPath(chatType: String, targetId: String): String =
    qqBotRestPath(chatType, targetId, "messages")

/**
 * Text body — asal `_build_text_body`. Markdown support ho toh
 * `markdown.content` (msg_type 2), warna saada `content` (msg_type 0)
 * + reply par `message_reference` (sirf plain-text branch me, asal jaisa).
 */
fun qqBotBuildTextBody(content: String, replyTo: String?, markdownSupport: Boolean, msgSeq: Int): JsonObject {
    val text = content.take(QQBOT_MAX_MESSAGE_LENGTH)
    return if (markdownSupport) {
        buildJsonObject {
            put("markdown", buildJsonObject { put("content", text) })
            put("msg_type", QQBOT_MSG_TYPE_MARKDOWN)
            put("msg_seq", msgSeq)
        }
    } else {
        buildJsonObject {
            put("content", text)
            put("msg_type", QQBOT_MSG_TYPE_TEXT)
            put("msg_seq", msgSeq)
            if (replyTo != null) {
                put("message_reference", buildJsonObject { put("message_id", replyTo) })
            }
        }
    }
}

// ---- URL / entry helpers ----

/** http(s) URL hai ya local path — asal `_is_url`. */
fun qqBotIsUrl(source: String): Boolean {
    val scheme = source.trim().substringBefore("://").lowercase()
    return scheme == "http" || scheme == "https"
}

/**
 * Media download ke liye safe URL — asal `is_safe_url` ka chhota
 * Android roop: sirf http(s), localhost / private IP range mana.
 * (Asal poora SSRF guard `tools/url_safety` me hai; yeh uska
 * fail-closed hissa hai.)
 */
fun qqBotIsSafeMediaUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (!qqBotIsUrl(trimmed)) return false
    val host = runCatching { java.net.URI(trimmed).host.orEmpty().lowercase() }.getOrDefault("")
    if (host.isEmpty()) return false
    if (host == "localhost" || host.endsWith(".localhost")) return false
    if (host == "127.0.0.1" || host == "::1" || host == "[::1]") return false
    if (host.startsWith("10.") || host.startsWith("192.168.")) return false
    if (host.startsWith("172.")) {
        val second = host.split(".").getOrNull(1)?.toIntOrNull()
        if (second != null && second in 16..31) return false
    }
    return true
}

/** Allowlist entry match — asal QQ override `_entry_matches` (case-insensitive, `*` = sab). */
fun qqBotEntryMatches(entries: Collection<String>, target: String): Boolean {
    val normalized = target.trim().lowercase()
    return entries.any { it.trim().lowercase() == "*" || it.trim().lowercase() == normalized }
}

/** Comma string / list / scalar ko list me badlo — asal `coerce_list`. */
fun qqBotCoerceList(value: Any?): List<String> {
    if (value == null) return emptyList()
    val items: List<Any?> = when (value) {
        is String -> value.split(",")
        is Collection<*> -> value.toList()
        else -> listOf(value)
    }
    return items.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
}

// ---- Quoted message (asal `_process_quoted_context`, pure hissa) ----

/** Quote se nikla hua context — text parts + quoted attachments. */
data class QQBotQuotedParts(
    val textParts: List<String>,
    val attachments: List<JsonObject>
)

/**
 * Quoted message nikalo — asal `_process_quoted_context` ka pure
 * hissa: `message_type == 103` aur `msg_elements` list ho toh quoted
 * text + attachments. STT / download adapter me hota hai.
 */
fun qqBotExtractQuotedParts(d: JsonObject): QQBotQuotedParts {
    val empty = QQBotQuotedParts(emptyList(), emptyList())
    val isQuote = (d["message_type"]?.jsonPrimitive?.intOrNull ?: 0) == 103
    val elements = runCatching { d["msg_elements"]?.jsonArray }.getOrNull() ?: return empty
    if (!isQuote || elements.isEmpty()) return empty
    val dicts = elements.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
    val textParts = dicts.mapNotNull { it.qqStr("content").trim().takeIf { s -> s.isNotEmpty() } }
    val attachments = dicts.flatMap { el ->
        runCatching { el["attachments"]?.jsonArray }.getOrNull()
            ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }.orEmpty()
    }
    return QQBotQuotedParts(textParts, attachments)
}

/** Quote block banao — asal `_process_quoted_context` ka text hissa (image-only quote par bhi marker). */
fun qqBotBuildQuoteBlock(textParts: List<String>, voiceTranscripts: List<String>, attachmentInfo: String, hasImages: Boolean): String {
    val lines = mutableListOf<String>()
    if (textParts.isNotEmpty()) lines.add(textParts.joinToString(" "))
    lines.addAll(voiceTranscripts)
    if (attachmentInfo.isNotEmpty()) lines.add(attachmentInfo)
    if (lines.isEmpty() && !hasImages) return ""
    return if (lines.isEmpty()) "[Quoted message]: (image)" else "[Quoted message]:\n" + lines.joinToString("\n")
}

// ---- WS gateway payload routing (asal `_dispatch_payload`, pure faisla) ----

/** Dispatch ka natija — adapter is par action leta hai. */
sealed class QQBotGatewayAction {
    /** Hello: Resume (session ho) ya Identify. */
    data class Hello(val heartbeatIntervalMillis: Long, val resume: Boolean) : QQBotGatewayAction()

    /** Dispatch event: READY / RESUMED / inbound message / interaction. */
    data class Dispatch(val eventType: String, val data: JsonObject) : QQBotGatewayAction()

    /** Heartbeat ACK — kuch nahi karna. */
    object HeartbeatAck : QQBotGatewayAction()

    /** Server ne reconnect bola (op 7) — WS band karo, listener dobara jodega. */
    object ServerReconnect : QQBotGatewayAction()

    /** Invalid session (op 9) — `resumable` false ho toh session saaf karo. */
    data class InvalidSession(val resumable: Boolean) : QQBotGatewayAction()

    /** Unknown op — ignore (debug log). */
    data class Unknown(val op: Int?) : QQBotGatewayAction()
}

/**
 * Gateway payload route karo — asal `_dispatch_payload` ka pure
 * faisla hissa (seq update + op switch). Side effects (send /
 * task) adapter karta hai.
 */
fun qqBotRouteGatewayPayload(
    payload: JsonObject,
    hasSession: Boolean,
    lastSeq: Int?
): Pair<QQBotGatewayAction, Int?> {
    val op = payload["op"]?.jsonPrimitive?.intOrNull
    val t = payload["t"]?.jsonPrimitive?.contentOrNull
    val s = payload["s"]?.jsonPrimitive?.intOrNull
    val d = runCatching { payload["d"]?.jsonObject }.getOrNull()
    val newSeq = if (s != null && (lastSeq == null || s > lastSeq)) s else lastSeq
    val action: QQBotGatewayAction = when (op) {
        QQBOT_OP_HELLO -> {
            val intervalMs = d?.get("heartbeat_interval")?.jsonPrimitive?.longOrNull ?: 30000L
            // Asal: heartbeat interval ka 80% par heartbeat bhejo.
            val sendEvery = (intervalMs * 0.8).toLong()
            QQBotGatewayAction.Hello(sendEvery, hasSession)
        }
        QQBOT_OP_DISPATCH -> {
            if (t.isNullOrEmpty()) QQBotGatewayAction.Unknown(op)
            else QQBotGatewayAction.Dispatch(t, d ?: buildJsonObject {})
        }
        QQBOT_OP_HEARTBEAT_ACK -> QQBotGatewayAction.HeartbeatAck
        QQBOT_OP_RECONNECT -> QQBotGatewayAction.ServerReconnect
        QQBOT_OP_INVALID_SESSION -> {
            val resumable = runCatching {
                payload["d"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
            }.getOrNull() ?: false
            QQBotGatewayAction.InvalidSession(resumable)
        }
        else -> QQBotGatewayAction.Unknown(op)
    }
    return action to newSeq
}

// ---- Inbound message mapping (asal `_handle_*` + `_ingest` ka pure hissa) ----

/**
 * Ek inbound dispatch (`d` + event type) ko normalized event me
 * badlo — asal `_handle_c2c_message` / `_handle_group_message` /
 * `_handle_guild_message` / `_handle_dm_message` ka mapping hissa.
 * ACL yahan NAHI hai (adapter `isDmIntakeAllowed` / `isGroupAllowed`
 * se pehle check karta hai). Text/attachments ka aakhri jod
 * (`_ingest`) adapter karta hai — yahan sirf pehchan + saaf text.
 * Returns null jab chat/user id hi na ho.
 */
fun qqBotMapInboundMessage(eventType: String, d: JsonObject): QQBotInboundEvent? {
    val msgId = d.qqStr("id")
    if (msgId.isEmpty()) return null
    val author = d.qqObj("author") ?: buildJsonObject {}
    val rawContent = d.qqStr("content").trim()
    val timestamp = qqBotParseTimestampMillis(d.qqStr("timestamp").ifEmpty { null })
    return when (eventType) {
        "C2C_MESSAGE_CREATE" -> {
            val userOpenid = author.qqStr("user_openid")
            if (userOpenid.isEmpty()) return null
            QQBotInboundEvent(
                text = rawContent,
                type = QQBotMessageType.TEXT,
                source = QQBotSource(userOpenid, "dm", "c2c", userOpenid, null, msgId),
                messageId = msgId, rawMessage = d, timestampMillis = timestamp, eventType = eventType
            )
        }
        "GROUP_AT_MESSAGE_CREATE" -> {
            val groupOpenid = d.qqStr("group_openid")
            if (groupOpenid.isEmpty()) return null
            val member = author.qqStr("member_openid")
            QQBotInboundEvent(
                text = qqBotStripAtMention(rawContent),
                type = QQBotMessageType.TEXT,
                source = QQBotSource(groupOpenid, "group", "group", member.ifEmpty { null }, null, msgId),
                messageId = msgId, rawMessage = d, timestampMillis = timestamp, eventType = eventType
            )
        }
        "GUILD_MESSAGE_CREATE", "GUILD_AT_MESSAGE_CREATE" -> {
            val channelId = d.qqStr("channel_id")
            if (channelId.isEmpty()) return null
            val authorId = author.qqStr("id")
            val member = d.qqObj("member")
            val nick = member?.qqStr("nick").orEmpty().ifEmpty { author.qqStr("username") }
            QQBotInboundEvent(
                text = rawContent,
                type = QQBotMessageType.TEXT,
                source = QQBotSource(
                    channelId, "group", "guild",
                    authorId.ifEmpty { null }, nick.ifEmpty { null }, msgId
                ),
                messageId = msgId, rawMessage = d, timestampMillis = timestamp, eventType = eventType
            )
        }
        "DIRECT_MESSAGE_CREATE" -> {
            val guildId = d.qqStr("guild_id")
            if (guildId.isEmpty()) return null
            val authorId = author.qqStr("id")
            QQBotInboundEvent(
                text = rawContent,
                type = QQBotMessageType.TEXT,
                source = QQBotSource(guildId, "dm", "dm", authorId.ifEmpty { null }, null, msgId),
                messageId = msgId, rawMessage = d, timestampMillis = timestamp, eventType = eventType
            )
        }
        else -> null
    }
}

/** Guild message ka ACL target — asal `_handle_guild_message` (`guild_id` warna `channel_id`). */
fun qqBotGuildAclTarget(d: JsonObject): String =
    d.qqStr("guild_id").ifEmpty { d.qqStr("channel_id") }

/** User-Agent — asal `build_user_agent` (Python ki jagah Android/JVM). */
fun qqBotBuildUserAgent(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val jvm = System.getProperty("java.version").orEmpty()
    return "QQBotAdapter/$QQBOT_VERSION (JVM/$jvm; $os; Hermes/$QQBOT_VERSION)"
}
