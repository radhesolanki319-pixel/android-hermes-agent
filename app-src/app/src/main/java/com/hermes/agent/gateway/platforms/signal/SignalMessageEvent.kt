package com.hermes.agent.gateway.platforms.signal

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.UUID

// Inbound event — asal `gateway/platforms/event.py` (`MessageEvent`,
// `MessageType`) ka Signal hissa + `signal.py::_handle_envelope`
// ka shuddh (network-free) hissa.
//
// Adapter ka kaam: signal-cli SSE envelope ko is roop me badalna,
// phir gateway/agent ko dena. Session routing isi se hoti hai:
// session = `signal:<chatId>` — DM me sender, group me
// `group:<groupId>` (asal `chat_id` wahi hai).

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class SignalInboundType { TEXT, PHOTO, VIDEO, VOICE, AUDIO, DOCUMENT, COMMAND, STICKER, EDITED, OTHER }

/** Message ka source — asal `SessionSource` ka Signal hissa. */
data class SignalSource(
    val chatId: String,
    val chatName: String?,
    /** `dm` ya `group`. */
    val chatType: String,
    val userId: String?,
    val userName: String?,
    /** DM me sender UUID, group me groupId (asal `user_id_alt` / `chat_id_alt`). */
    val userIdAlt: String? = null,
    val chatIdAlt: String? = null,
    val messageId: String? = null
)

/** Ek inbound attachment ka hawala — fetch se pehle ka roop. */
data class PendingSignalAttachment(
    val id: String,
    val contentType: String?,
    val sizeBytes: Long
)

/**
 * Normalized inbound event — agent ko yahi milta hai.
 *
 * `mediaPaths`/`mediaTypes` fetch ke baad bharte hain (asal
 * `_collect_attachments`); `pendingAttachments` usse pehle ka
 * hawala hai. `rawSender` + `rawTimestampMs` reaction target ke
 * liye hain (asal `raw_message` ka `sender` + `timestamp_ms`).
 */
data class SignalInboundEvent(
    val text: String,
    val type: SignalInboundType,
    val source: SignalSource,
    /** Local file paths (vision tool ke liye) — download ke baad. */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val replyToMessageId: String? = null,
    val replyToText: String? = null,
    val replyToAuthorId: String? = null,
    val replyToAuthorName: String? = null,
    val replyToIsOwnMessage: Boolean = false,
    /** Reaction target — asal `raw_message.sender`. */
    val rawSender: String? = null,
    /** Reaction target — asal `raw_message.timestamp_ms`. */
    val rawTimestampMs: Long? = null,
    /** Fetch se pehle ke attachments (adapter inhe download karta hai). */
    val pendingAttachments: List<PendingSignalAttachment> = emptyList(),
    /** Envelope timestamp, epoch ms (asal `timestamp`). */
    val timestampMs: Long = 0,
    /** "Note to Self" / sync-sent se aaya ho. */
    val isNoteToSelf: Boolean = false
) {
    /** Session id — asal routing: `signal:<chatId>`. */
    val sessionId: String get() = "signal:${source.chatId}"

    /** Media bharne ke baad ka aakhri roop — type media se dobara tay hota hai. */
    fun withMedia(paths: List<String>, types: List<String>): SignalInboundEvent =
        copy(mediaPaths = paths, mediaTypes = types, type = messageTypeForMediaTypes(types))
}

// ---- Shuddh helpers (asal signal.py ke top-level functions) ----

/** Asal `_is_signal_service_id` — PNI:/u: prefix ya UUID ho toh True. */
fun isSignalServiceId(value: String?): Boolean {
    if (value.isNullOrEmpty()) return false
    if (value.startsWith("PNI:") || value.startsWith("u:")) return true
    return try {
        UUID.fromString(value)
        true
    } catch (e: IllegalArgumentException) {
        false
    }
}

/** Asal `_looks_like_e164_number` — `+` phir 7–15 digits. */
fun looksLikeE164Number(value: String?): Boolean {
    if (value.isNullOrEmpty()) return false
    if (!value.startsWith("+")) return false
    val digits = value.substring(1)
    return digits.all { it.isDigit() } && digits.length in 7..15
}

/** Asal `redact_phone` (helpers.py) — log me number chhupao (pehle 4 + aakhri 4). */
fun redactSignalPhone(phone: String?): String {
    if (phone.isNullOrEmpty()) return "<none>"
    if (phone.length <= 8) return if (phone.length > 4) phone.take(2) + "****" + phone.takeLast(2) else "****"
    return phone.take(4) + "****" + phone.takeLast(4)
}

/** Asal `_render_mentions` — `\uFFFC` placeholder ko `@identifier` banao (aakhir se, taaki index na bigde). */
fun renderSignalMentions(text: String, mentions: List<JsonObject>): String {
    if (mentions.isEmpty() || '\uFFFC' !in text) return text
    var out = text
    val sorted = mentions.sortedByDescending { it["start"]?.jsonPrimitive?.longOrNull ?: 0L }
    for (mention in sorted) {
        val start = (mention["start"]?.jsonPrimitive?.longOrNull ?: 0L).toInt()
        val length = (mention["length"]?.jsonPrimitive?.longOrNull ?: 1L).toInt()
        val identifier = mention["number"]?.jsonPrimitive?.contentOrNull
            ?: mention["uuid"]?.jsonPrimitive?.contentOrNull
            ?: "user"
        if (start < 0 || start + length > out.length) continue
        out = out.substring(0, start) + "@$identifier" + out.substring(start + length)
    }
    return out
}

/** Asal `_QUOTE_AUTHOR_KEYS` — quote author ke liye key kram. */
private val SIGNAL_QUOTE_AUTHOR_KEYS = listOf(
    "author", "authorNumber", "authorUuid", "authorAci", "authorServiceId", "authorServiceIdString"
)

/** Asal `_extract_quote_author` — quote metadata se behtareen sender id. */
fun extractSignalQuoteAuthor(quoteData: JsonObject?): String? {
    if (quoteData == null) return null
    for (key in SIGNAL_QUOTE_AUTHOR_KEYS) {
        val v = quoteData[key]?.jsonPrimitive?.contentOrNull
        if (!v.isNullOrEmpty()) return v
    }
    return null
}

/** Asal `_handle_envelope` ka MIME rule — pehla matching prefix jeetta hai, warna DOCUMENT. */
fun messageTypeForMediaTypes(mediaTypes: List<String>): SignalInboundType {
    if (mediaTypes.isEmpty()) return SignalInboundType.TEXT
    val prefixes = listOf(
        "audio/" to SignalInboundType.VOICE,
        "image/" to SignalInboundType.PHOTO,
        "video/" to SignalInboundType.VIDEO
    )
    for ((prefix, type) in prefixes) {
        if (mediaTypes.any { it.startsWith(prefix) }) return type
    }
    return SignalInboundType.DOCUMENT
}

/** Asal `_guess_extension` — magic bytes se extension (audio sniffer ka chhota roop; poora `tools/audio_container.py` Android par nahi hai). */
fun guessSignalExtension(data: ByteArray): String {
    if (data.size >= 4 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() &&
        data[2] == 'N'.code.toByte() && data[3] == 'G'.code.toByte()
    ) return ".png"
    if (data.size >= 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) return ".jpg"
    if (data.size >= 4 && data[0] == 'G'.code.toByte() && data[1] == 'I'.code.toByte() &&
        data[2] == 'F'.code.toByte() && data[3] == '8'.code.toByte()
    ) return ".gif"
    if (data.size >= 4 && data[0] == '%'.code.toByte() && data[1] == 'P'.code.toByte() &&
        data[2] == 'D'.code.toByte() && data[3] == 'F'.code.toByte()
    ) return ".pdf"
    if (data.size >= 12 && data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() &&
        data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
        data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() &&
        data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte()
    ) return ".webp"
    if (data.size >= 12 && data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() &&
        data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
        data[8] == 'W'.code.toByte() && data[9] == 'A'.code.toByte() &&
        data[10] == 'V'.code.toByte() && data[11] == 'E'.code.toByte()
    ) return ".wav"
    if (data.size >= 3 && data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() &&
        data[2] == '3'.code.toByte()
    ) return ".mp3"
    if (data.size >= 2 && data[0] == 0xFF.toByte() && (data[1].toInt() and 0xF6) == 0xF0) return ".aac"
    if (data.size >= 4 && data[0] == 'O'.code.toByte() && data[1] == 'g'.code.toByte() &&
        data[2] == 'g'.code.toByte() && data[3] == 'S'.code.toByte()
    ) return ".ogg"
    if (data.size >= 8 && data[4] == 'f'.code.toByte() && data[5] == 't'.code.toByte() &&
        data[6] == 'y'.code.toByte() && data[7] == 'p'.code.toByte()
    ) return ".m4a"
    if (data.size >= 2 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()) return ".zip"
    return ".bin"
}

/** Asal `_is_image_ext`. */
fun isSignalImageExt(ext: String): Boolean = ext.lowercase() in setOf(".jpg", ".jpeg", ".png", ".gif", ".webp")

/** Asal `_is_audio_ext`. */
fun isSignalAudioExt(ext: String): Boolean = ext.lowercase() in setOf(".mp3", ".wav", ".ogg", ".m4a", ".aac")

/** Asal `_ext_to_mime` — chhota extension → MIME table (asal `mime_for_ext` ka Signal hissa). */
fun signalExtToMime(ext: String): String = when (ext.lowercase()) {
    ".jpg", ".jpeg" -> "image/jpeg"
    ".png" -> "image/png"
    ".gif" -> "image/gif"
    ".webp" -> "image/webp"
    ".mp3" -> "audio/mpeg"
    ".wav" -> "audio/wav"
    ".ogg" -> "audio/ogg"
    ".m4a" -> "audio/mp4"
    ".aac" -> "audio/aac"
    ".mp4" -> "video/mp4"
    ".mov" -> "video/quicktime"
    ".pdf" -> "application/pdf"
    ".zip" -> "application/zip"
    ".txt" -> "text/plain"
    else -> "application/octet-stream"
}

// ---- Envelope parsing (asal _handle_envelope, network-free hissa) ----

/**
 * Envelope parse karne ke liye adapter ki live state — parse
 * function is state ko padhta/badalta hai (asal adapter attributes
 * jaisa): number↔UUID cache, echo-filter timestamps, quote-match
 * ke liye bheje gaye timestamps.
 */
class SignalParseContext(
    val config: SignalAdapterConfig,
    /** Asal `_recipient_uuid_by_number` — number → UUID cache. */
    val recipientUuidByNumber: MutableMap<String, String> = mutableMapOf(),
    /** Asal `_recipient_number_by_uuid` — UUID → number cache. */
    val recipientNumberByUuid: MutableMap<String, String> = mutableMapOf(),
    /** Asal `_recent_sent_timestamps` — echo-filter (timestamp → monotonic seconds). */
    val recentSentTimestamps: LinkedHashMap<Long, Double> = LinkedHashMap(),
    /** Asal `_sent_message_timestamps` — quote-match ke liye bheje gaye timestamps. */
    val sentMessageTimestamps: LinkedHashSet<String> = LinkedHashSet()
) {
    /** Asal `_remember_recipient_identifiers`. */
    fun rememberRecipientIdentifiers(number: String?, serviceId: String?) {
        if (!number.isNullOrEmpty() && !serviceId.isNullOrEmpty() && isSignalServiceId(serviceId)) {
            recipientUuidByNumber[number] = serviceId
            recipientNumberByUuid[serviceId] = number
        }
    }

    /** Asal `_consume_sent_timestamp` — echo ho toh True (aur entry kha jao). */
    fun consumeSentTimestamp(ts: Long?): Boolean {
        if (ts == null) return false
        return recentSentTimestamps.remove(ts) != null
    }

    /** Asal `_quote_references_own_message` — quote apne bheje message ki taraf ho toh True. */
    fun quoteReferencesOwnMessage(replyToId: String?, replyToAuthor: String?): Boolean {
        if (replyToId != null && replyToId in sentMessageTimestamps) return true
        if (replyToAuthor.isNullOrEmpty()) return false
        val author = replyToAuthor.trim()
        val acct = config.accountNormalized
        if (acct.isEmpty()) return false
        return author == acct ||
            author == recipientUuidByNumber[acct] ||
            recipientNumberByUuid[author] == acct
    }
}

/** Envelope parse ka natija — ignore (wajah ke saath) ya event. */
sealed class SignalEnvelopeOutcome {
    /** Asal me drop — debug wajah (log ke liye). */
    data class Ignored(val reason: String) : SignalEnvelopeOutcome()

    /** Normalized event (attachments abhi pending hain — adapter fetch karega). */
    data class Event(val event: SignalInboundEvent) : SignalEnvelopeOutcome()
}

/**
 * Asal `_apply_group_mention_rules` — (1) `require_mention` ho toh
 * bot ka @mention na ho toh drop; (2) group message se bot ka
 * apna @mention hatao (taaki "@+155****4567 say hello" kisi
 * number ko contact karne ka order na lage).
 * Returns (mentioned, saaf text).
 */
fun applySignalGroupMentionRules(
    text: String,
    dataMessage: JsonObject,
    accountNormalized: String,
    botUuid: String?,
    requireMention: Boolean
): Pair<Boolean, String> {
    if (requireMention) {
        val mentionedInText = accountNormalized.isNotEmpty() && "@$accountNormalized" in (text)
        val mentions = dataMessage["mentions"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
        val mentionedInMetadata = mentions.any {
            accountNormalized.isNotEmpty() &&
                (accountNormalized == (it["number"]?.jsonPrimitive?.contentOrNull ?: "") ||
                    accountNormalized == (it["uuid"]?.jsonPrimitive?.contentOrNull ?: ""))
        }
        if (!mentionedInText && !mentionedInMetadata) return false to text
    }
    var out = text
    if (out.isNotEmpty() && accountNormalized.isNotEmpty()) {
        out = out.replace("@$accountNormalized", "")
        if (!botUuid.isNullOrEmpty()) out = out.replace("@$botUuid", "")
        out = out.replace("  ", " ").trim()
    }
    return true to out
}

/**
 * Asal `_unwrap_sync_message` — "Note to Self" / group sync-sent
 * ko dataMessage envelope banao; baaki sync events (read receipt,
 * typing, apne outbound echo) par null.
 */
private fun unwrapSignalSyncMessage(envelopeData: JsonObject, ctx: SignalParseContext): JsonObject? {
    val syncMsg = envelopeData["syncMessage"] as? JsonObject ?: return null
    val sentMsg = syncMsg["sentMessage"] as? JsonObject ?: return null
    val dest = sentMsg["destinationNumber"]?.jsonPrimitive?.contentOrNull
        ?: sentMsg["destination"]?.jsonPrimitive?.contentOrNull
    val groupInfo = sentMsg["groupInfo"] as? JsonObject
    if (dest != ctx.config.accountNormalized && groupInfo?.get("groupId") == null) return null
    val ts = sentMsg["timestamp"]?.jsonPrimitive?.longOrNull
    if (ctx.consumeSentTimestamp(ts)) return null
    val merged = envelopeData.toMutableMap()
    merged["dataMessage"] = sentMsg
    return JsonObject(merged)
}

/**
 * Asal `_handle_envelope` ka shuddh hissa — ek signal-cli SSE
 * envelope ko normalized event me badlo (attachments fetch NAHI
 * karta — woh adapter karta hai; `pendingAttachments` me hawala
 * rehta hai). Ignore hone wali cheez par `Ignored` (wajah ke
 * saath); contentless check attachment fetch ke BAAD adapter
 * karta hai (asal jaisa — khaali text + zero media = drop).
 */
fun parseSignalEnvelope(envelope: JsonObject, ctx: SignalParseContext): SignalEnvelopeOutcome {
    val config = ctx.config
    var envelopeData = envelope["envelope"] as? JsonObject ?: envelope
    val isNoteToSelf = envelopeData.containsKey("syncMessage")
    if (isNoteToSelf) {
        envelopeData = unwrapSignalSyncMessage(envelopeData, ctx) ?: return SignalEnvelopeOutcome.Ignored("sync (echo/other)")
    }
    val sender = envelopeData["sourceNumber"]?.jsonPrimitive?.contentOrNull
        ?: envelopeData["sourceUuid"]?.jsonPrimitive?.contentOrNull
        ?: envelopeData["source"]?.jsonPrimitive?.contentOrNull
    val senderName = envelopeData["sourceName"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val senderUuid = envelopeData["sourceUuid"]?.jsonPrimitive?.contentOrNull.orEmpty()
    ctx.rememberRecipientIdentifiers(sender, senderUuid)
    if (sender.isNullOrEmpty()) return SignalEnvelopeOutcome.Ignored("no sender")
    if (config.accountNormalized.isNotEmpty() && sender == config.accountNormalized && !isNoteToSelf) {
        return SignalEnvelopeOutcome.Ignored("self message")
    }
    if (config.ignoreStories && envelopeData.containsKey("storyMessage")) {
        return SignalEnvelopeOutcome.Ignored("story")
    }
    // Edited message ka updated dataMessage editMessage ke andar hota hai.
    val editMessage = envelopeData["editMessage"] as? JsonObject
    val dataMessage = envelopeData["dataMessage"] as? JsonObject
        ?: editMessage?.get("dataMessage") as? JsonObject
        ?: return SignalEnvelopeOutcome.Ignored("no dataMessage")
    val groupInfo = dataMessage["groupInfo"] as? JsonObject
    val groupId = groupInfo?.get("groupId")?.jsonPrimitive?.contentOrNull
    val isGroup = !groupId.isNullOrEmpty()
    if (isGroup && !isSignalGroupAllowed(groupId.orEmpty(), config.groupAllowFrom)) {
        return SignalEnvelopeOutcome.Ignored("group not allowed")
    }
    val chatId = if (isGroup) "group:$groupId" else sender
    var text = dataMessage["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val mentions = dataMessage["mentions"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
    if (text.isNotEmpty() && mentions.isNotEmpty()) text = renderSignalMentions(text, mentions)
    if (isGroup) {
        val (mentioned, cleaned) = applySignalGroupMentionRules(
            text, dataMessage, config.accountNormalized,
            ctx.recipientUuidByNumber[config.accountNormalized], config.requireMention
        )
        if (!mentioned) return SignalEnvelopeOutcome.Ignored("require_mention, bot not mentioned")
        text = cleaned
    }
    val quoteData = dataMessage["quote"] as? JsonObject ?: JsonObject(emptyMap())
    val hasQuote = dataMessage.containsKey("quote")
    val replyToId = quoteData["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
    val replyToAuthor = extractSignalQuoteAuthor(if (hasQuote) quoteData else null)
    val attachmentsData = dataMessage["attachments"]?.jsonArray.orEmpty()
    val pendingAttachments = mutableListOf<PendingSignalAttachment>()
    val mediaTypes = mutableListOf<String>()
    if (attachmentsData.isNotEmpty() && !config.ignoreAttachments) {
        for (att in attachmentsData) {
            val attObj = att as? JsonObject ?: continue
            val attId = attObj["id"]?.jsonPrimitive?.contentOrNull ?: continue
            val attSize = attObj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            if (attSize > SIGNAL_MAX_ATTACHMENT_SIZE_BYTES) continue
            pendingAttachments.add(PendingSignalAttachment(attId, attObj["contentType"]?.jsonPrimitive?.contentOrNull, attSize))
            // Type ka andaza — aakhri type fetch ke baad dobara tay hota hai (sirf safal fetch gine jate hain).
            val guessed = attObj["contentType"]?.jsonPrimitive?.contentOrNull
            if (!guessed.isNullOrEmpty()) mediaTypes.add(guessed)
        }
    }
    val tsMs = envelopeData["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
    val source = SignalSource(
        chatId = chatId,
        chatName = if (isGroup) groupInfo?.get("groupName")?.jsonPrimitive?.contentOrNull else senderName,
        chatType = if (isGroup) "group" else "dm",
        userId = sender,
        userName = senderName.ifEmpty { sender },
        userIdAlt = senderUuid.ifEmpty { null },
        chatIdAlt = if (isGroup) groupId else null
    )
    val event = SignalInboundEvent(
        text = text,
        type = messageTypeForMediaTypes(mediaTypes),
        source = source,
        replyToMessageId = replyToId,
        replyToText = quoteData["text"]?.jsonPrimitive?.contentOrNull,
        replyToAuthorId = replyToAuthor,
        replyToAuthorName = quoteData["authorName"]?.jsonPrimitive?.contentOrNull
            ?: quoteData["authorProfileName"]?.jsonPrimitive?.contentOrNull,
        replyToIsOwnMessage = ctx.quoteReferencesOwnMessage(replyToId, replyToAuthor),
        rawSender = sender,
        rawTimestampMs = if (tsMs != 0L) tsMs else null,
        pendingAttachments = pendingAttachments,
        timestampMs = tsMs,
        isNoteToSelf = isNoteToSelf
    )
    return SignalEnvelopeOutcome.Event(event)
}

/**
 * Asal `_group_allowed` — group policy: khaali = group band; IDs =
 * sirf woh group; `*` = saare group. DM auth iska hissa NAHI hai
 * (woh runner/MessagingAuthorizer ka kaam hai).
 */
fun isSignalGroupAllowed(groupId: String, groupAllowFrom: Set<String>): Boolean {
    if (groupAllowFrom.isEmpty()) return false
    if ("*" !in groupAllowFrom && groupId !in groupAllowFrom) return false
    return true
}

/** Asal `_extract_contact_uuid` — listContacts output se number ka Signal service ID. */
fun extractSignalContactUuid(contact: JsonObject?, phoneNumber: String): String? {
    if (contact == null) return null
    var serviceId = contact["uuid"]?.jsonPrimitive?.contentOrNull
        ?: contact["serviceId"]?.jsonPrimitive?.contentOrNull
    if (serviceId.isNullOrEmpty()) {
        val profile = contact["profile"] as? JsonObject
        serviceId = profile?.get("serviceId")?.jsonPrimitive?.contentOrNull
            ?: profile?.get("uuid")?.jsonPrimitive?.contentOrNull
    }
    if (!serviceId.isNullOrEmpty() && isSignalServiceId(serviceId) &&
        phoneNumber == (contact["number"]?.jsonPrimitive?.contentOrNull ?: contact["recipient"]?.jsonPrimitive?.contentOrNull)
    ) return serviceId
    return null
}
