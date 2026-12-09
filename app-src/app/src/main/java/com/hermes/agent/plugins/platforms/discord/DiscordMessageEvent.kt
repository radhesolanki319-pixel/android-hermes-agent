package com.hermes.agent.plugins.platforms.discord

import kotlinx.serialization.json.JsonObject

// Andar aane wale message ka normalized roop — asal `MessageEvent`
// (gateway/platforms/event.py) ka Discord hissa.
//
// Adapter ka kaam: Gateway ka kachcha message is roop me badalna,
// phir gateway/agent ko dena. Session routing isi se hoti hai:
// session = `discord:<chatId>` (+ `:thread:<threadId>` jab thread ho).

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class DiscordInboundType { TEXT, COMMAND, PHOTO, VIDEO, AUDIO, VOICE, DOCUMENT, STICKER, LOCATION, EDITED, REACTION, OTHER }

/** Message ka source — asal `SessionSource` ka Discord hissa. */
data class DiscordSource(
    val chatId: String,
    val chatName: String?,
    /** dm / group / thread / forum. */
    val chatType: String,
    val userId: String?,
    val userName: String?,
    val threadId: String?,
    val messageId: String,
    val isBot: Boolean = false,
    val guildId: String? = null,
    val parentChatId: String? = null,
    val chatTopic: String? = null,
    val roleAuthorized: Boolean = false
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class DiscordInboundEvent(
    /** Model ko dikhne wala text (mention strip + media injection ke baad). */
    val text: String,
    val type: DiscordInboundType,
    val source: DiscordSource,
    /** Discord `MESSAGE_CREATE` — restart ke baad aage badhne ke liye. */
    val messageId: String,
    /** Local file paths (vision tool ke liye) — download ke baad. */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    /** Per-attachment text-inlining contract — asal `media_text_inlined`. */
    val mediaTextInlined: List<Boolean> = emptyList(),
    val replyToMessageId: String? = null,
    val replyToText: String? = null,
    /** Topic/channel se aaya auto-skill. */
    val autoSkill: List<String>? = null,
    /** Per-channel ephemeral system prompt. */
    val channelPrompt: String? = null,
    /** History-backfilled channel context — text se alag rakha jata hai. */
    val channelContext: String? = null,
    /** Kachcha gateway message (debug / callback ke liye). */
    val rawMessage: DiscordMessage,
    /** Epoch seconds — asal `message.created_at`. */
    val timestampSeconds: Long = 0
) {
    /** Session id — asal routing: chat + thread. */
    val sessionId: String
        get() {
            val thread = source.threadId
            return if (thread != null) "discord:${source.chatId}:thread:$thread"
            else "discord:${source.chatId}"
        }
}

/** Asal `_format_discord_markdown_link` — label URL na ho, `<url>` se unfurl roko. */
fun formatDiscordMarkdownLink(label: String, url: String): String {
    val labelNoScheme = label.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "")
    val escapedLabel = labelNoScheme.replace(Regex("([\\\\\\[\\]])"), "\\\\$1")
    val escapedUrl = url.replace(" ", "%20")
    return "[$escapedLabel](<$escapedUrl>)"
}

/** Asal `_image_ext_from_content_type` — png, warna jpeg/gif/webp. */
fun discordImageExtFromContentType(contentType: String): String {
    val lower = contentType.lowercase()
    return when {
        "jpeg" in lower || "jpg" in lower -> "jpg"
        "gif" in lower -> "gif"
        "webp" in lower -> "webp"
        else -> "png"
    }
}

/** Asal `_derive_auto_thread_name` — mention strip, 80 chars, `...` jodo. */
fun deriveDiscordAutoThreadName(content: String): String {
    var text = (content).trim()
    text = text.replace(Regex("<@[!&]?\\d+>"), "")
    text = text.replace(Regex("<#\\d+>"), "")
    text = text.replace(Regex("\\s+"), " ").trim()
    if (text.isEmpty()) return "Hermes thread"
    return if (text.length > 80) text.take(77) + "..." else text
}

/** Asal `_derive_forum_thread_name` — pehli line, 100 chars. */
fun deriveDiscordForumThreadName(content: String): String {
    val firstLine = content.trim().split("\n", limit = 2)[0].trim().trimStart('#').trim()
    if (firstLine.isEmpty()) return "Hermes post"
    return firstLine.take(100)
}

/** Asal `_attachment_message_type` — pehle attachment ke MIME se. */
fun discordAttachmentMessageType(att: DiscordAttachment): DiscordInboundType {
    val contentType = att.contentType.orEmpty()
    return when {
        contentType.startsWith("image/") -> DiscordInboundType.PHOTO
        contentType.startsWith("video/") -> DiscordInboundType.VIDEO
        contentType.startsWith("audio/") -> if (att.isVoiceMessage) DiscordInboundType.VOICE else DiscordInboundType.AUDIO
        else -> DiscordInboundType.DOCUMENT
    }
}

/** Asal `_DISCORD_NONCONVERSATIONAL_HISTORY_MESSAGE_PATTERNS`. */
private val DISCORD_NONCONVERSATIONAL_PATTERNS = listOf(
    Regex("^\\s*💾\\s*Self-improvement review:\\s+\\S[\\s\\S]*$", RegexOption.IGNORE_CASE),
    Regex("^\\s*💾\\s+Skill\\s+['\"].+?['\"]\\s+(?:created|updated|improved|patched)\\.?\\s*$", RegexOption.IGNORE_CASE),
    Regex("^\\s*⏳\\s+Working\\s+—\\s+\\d+\\s+min(?:\\s|$)", RegexOption.IGNORE_CASE),
    Regex("^\\s*\\[Background process\\s+\\S+\\s+(?:finished with exit code|is still running~)[\\s\\S]*\\]\\s*$", RegexOption.IGNORE_CASE),
    Regex("^\\s*(?:✅|❌)\\s+Hermes update\\s+(?:finished|failed|timed out)[\\s\\S]*$", RegexOption.IGNORE_CASE),
    Regex("^\\s*♻️?\\s+Gateway\\s+(?:restarted successfully|online\\b)[\\s\\S]*$", RegexOption.IGNORE_CASE)
)

/** Asal `_looks_like_nonconversational_history_message`. */
fun discordLooksLikeNonconversationalHistoryMessage(content: String): Boolean =
    DISCORD_NONCONVERSATIONAL_PATTERNS.any { it.containsMatchIn(content) }

/** Asal `_metadata_marks_nonconversational`. */
fun discordMetadataMarksNonconversational(metadata: Map<String, Any?>?): Boolean {
    if (metadata == null) return false
    return metadata["non_conversational"] == true || metadata["non_conversational_history"] == true
}

/** Bot ka @mention text se hatao — asal `_handle_message` wala strip. */
fun discordStripBotMentions(content: String, botUserId: String?): String {
    if (botUserId.isNullOrBlank()) return content.trim()
    return content
        .replace("<@$botUserId>", "")
        .replace("<@!$botUserId>", "")
        .trim()
}

/** Message se source banao — asal `_handle_message` ka source hissa. */
fun buildDiscordSource(
    message: DiscordMessage,
    channel: DiscordChannel?,
    parentChannel: DiscordChannel?,
    guildName: String?,
    renames: SemanticThreadRenames,
    roleAuthorized: Boolean = false
): DiscordSource {
    val isThread = channel?.isThread == true
    val isDm = channel?.isDm == true || message.guildId == null
    val chatId = channel?.id ?: message.channelId
    val (chatName, chatTopic) = when {
        isDm -> message.author.effectiveDisplayName to null
        isThread -> {
            val (name, topic) = discordGuildChannelLabels(channel!!, parentChannel, guildName, renames)
            name to topic
        }
        else -> {
            val name = channel?.name ?: chatId
            val fullName = if (guildName != null) "$guildName / #$name" else name
            fullName to channel?.topic
        }
    }
    val chatType = when {
        isDm -> "dm"
        isThread -> "thread"
        else -> "group"
    }
    return DiscordSource(
        chatId = chatId,
        chatName = chatName,
        chatType = chatType,
        userId = message.author.id,
        userName = message.author.effectiveDisplayName,
        threadId = if (isThread) chatId else null,
        messageId = message.id,
        isBot = message.author.bot,
        guildId = message.guildId,
        parentChatId = parentChannel?.id,
        chatTopic = chatTopic,
        roleAuthorized = roleAuthorized
    )
}

/**
 * Gateway message → normalized event. Text = mention-strip ke baad;
 * media wale message ka text caption hota hai. Asal `_handle_message`
 * ka event hissa (media download adapter karta hai, yahan nahi).
 */
fun buildDiscordInboundEvent(
    message: DiscordMessage,
    type: DiscordInboundType,
    channel: DiscordChannel?,
    parentChannel: DiscordChannel?,
    guildName: String?,
    renames: SemanticThreadRenames,
    botUserId: String?,
    roleAuthorized: Boolean = false,
    channelSkills: List<String>? = null,
    channelPrompt: String? = null,
    channelContext: String? = null,
    mediaPaths: List<String> = emptyList(),
    mediaTypes: List<String> = emptyList(),
    mediaTextInlined: List<Boolean> = emptyList(),
    pendingTextInjection: String? = null
): DiscordInboundEvent {
    val source = buildDiscordSource(message, channel, parentChannel, guildName, renames, roleAuthorized)
    var text = discordStripBotMentions(message.content.trim(), botUserId)
    if (!pendingTextInjection.isNullOrBlank()) {
        text = if (text.isBlank()) pendingTextInjection else "$pendingTextInjection\n\n$text"
    }
    val replyId = message.reference?.messageId
    val replyText = message.referencedMessage?.content?.ifBlank { null }
    val timestampSeconds = runCatching {
        java.time.Instant.parse(message.timestamp).epochSecond
    }.getOrDefault(0L)
    return DiscordInboundEvent(
        text = text,
        type = type,
        source = source,
        messageId = message.id,
        mediaPaths = mediaPaths,
        mediaTypes = mediaTypes,
        mediaTextInlined = mediaTextInlined,
        replyToMessageId = replyId,
        replyToText = replyText,
        autoSkill = channelSkills,
        channelPrompt = channelPrompt,
        channelContext = channelContext,
        rawMessage = message,
        timestampSeconds = timestampSeconds
    )
}

/** Channel prompt resolve — asal `resolve_channel_prompt`: exact channel pehle, phir parent. */
fun resolveDiscordChannelPrompt(
    channelPrompts: Map<String, String>,
    channelId: String,
    parentId: String?
): String? = channelPrompts[channelId] ?: parentId?.let { channelPrompts[it] }

/** Channel skill bindings — asal `resolve_channel_skills`: exact channel pehle, phir parent. */
fun resolveDiscordChannelSkills(
    bindings: Map<String, List<String>>,
    channelId: String,
    parentId: String?
): List<String>? = bindings[channelId] ?: parentId?.let { bindings[it] }
