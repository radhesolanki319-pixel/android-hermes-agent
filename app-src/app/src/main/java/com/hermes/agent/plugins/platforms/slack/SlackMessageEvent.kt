package com.hermes.agent.plugins.platforms.slack

// Andar aane wale message ka normalized roop — asal `MessageEvent`
// (gateway/platforms/event.py) ka Slack hissa.
//
// Adapter ka kaam: Socket Mode ka kachcha message is roop me badalna,
// phir gateway/agent ko dena. Session routing isi se hoti hai:
// session = `slack:<channel>` (+ `:thread:<threadTs>` jab thread ho).

/** Andar aane wale message ki kism — asal `MessageType`. */
enum class SlackInboundType { TEXT, COMMAND, PHOTO, VIDEO, AUDIO, VOICE, DOCUMENT, STICKER, LOCATION, EDITED, REACTION, OTHER }

/** Message ka source — asal `SessionSource` ka Slack hissa. */
data class SlackSource(
    val chatId: String,
    val chatName: String?,
    /** dm / group (channel, mpim). */
    val chatType: String,
    val userId: String?,
    val userName: String?,
    val threadId: String?,
    val messageId: String,
    val isBot: Boolean = false,
    /** Workspace id — asal `scope_id` (team_id). */
    val teamId: String? = null,
    val parentChatId: String? = null,
    val chatTopic: String? = null,
    val roleAuthorized: Boolean = false
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class SlackInboundEvent(
    /** Model ko dikhne wala text (mention strip + media injection ke baad). */
    val text: String,
    val type: SlackInboundType,
    val source: SlackSource,
    /** Slack `ts` — restart ke baad aage badhne ke liye. */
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
    /** Kachcha Slack event (debug / callback ke liye). */
    val rawMessage: SlackMessage,
    /** Epoch seconds — asal `message.created_at`. */
    val timestampSeconds: Long = 0,
    /** Asal `MessageEvent.reply_expected` — jawab ki ummeed hai ya nahi. */
    val replyExpected: Boolean? = null,
    /** Asal metadata — team/channel/thread ids. */
    val metadata: Map<String, String> = emptyMap()
) {
    /** Session id — asal routing: channel + thread. */
    val sessionId: String
        get() {
            val thread = source.threadId
            return if (thread != null) "slack:${source.chatId}:thread:$thread"
            else "slack:${source.chatId}"
        }
}

/** Asal `_resolve_slack_audio_ext` — STT ke liye sahi extension chuno. */
fun resolveSlackAudioExt(file: SlackFile, mimetype: String): String {
    val nameExt = file.name.orEmpty().trim().substringAfterLast(".", "").let {
        if (it.isNotEmpty() && it != file.name.orEmpty().trim()) ".$it".lowercase() else ""
    }
    if (nameExt in SLACK_STT_SUPPORTED_EXTS) return nameExt
    val mimeKey = mimetype.split(";", limit = 2)[0].trim().lowercase()
    return SLACK_AUDIO_MIME_TO_EXT[mimeKey] ?: ".m4a"
}

/** Asal `_slack_file_kind` — file ka message type. */
fun slackFileKind(file: SlackFile, mimetype: String): SlackInboundType {
    val mime = mimetype.lowercase()
    return when {
        file.isVoiceClip -> SlackInboundType.VOICE
        mime.startsWith("image/") -> SlackInboundType.PHOTO
        mime.startsWith("video/") -> SlackInboundType.VIDEO
        mime.startsWith("audio/") -> SlackInboundType.AUDIO
        else -> SlackInboundType.DOCUMENT
    }
}

/** Asal `_media_message_type` — pehle media type se message type. */
fun slackMediaMessageType(mediaTypes: List<String>): SlackInboundType {
    val first = mediaTypes.firstOrNull().orEmpty()
    return when {
        first.startsWith("image/") -> SlackInboundType.PHOTO
        first.startsWith("video/") -> SlackInboundType.VIDEO
        first.startsWith("audio/") -> SlackInboundType.AUDIO
        first.isNotEmpty() -> SlackInboundType.DOCUMENT
        else -> SlackInboundType.TEXT
    }
}

/** Bot ka @mention text se hatao — asal `_apply_bot_mention` ka strip hissa. */
fun slackStripBotMentions(content: String, botUserId: String?): String {
    if (botUserId.isNullOrBlank()) return content.trim()
    return content
        .replace("<@$botUserId>", "")
        .replace(Regex("<@$botUserId\\|[^>]*>"), "")
        .trim()
}

/** Asal `_slack_message_mentions_self` — text me bot ka @mention hai ya nahi. */
fun slackMessageMentionsSelf(text: String, selfUids: Set<String>): Boolean {
    if (text.isEmpty()) return false
    return selfUids.any { uid ->
        uid.isNotEmpty() && Regex("<@$uid(?:\\|[^>]*)?>").containsMatchIn(text)
    }
}

/** Asal `_slack_message_addressed_to_other_user` — pehla token kisi aur ka @mention. */
fun slackMessageAddressedToOtherUser(text: String, selfUids: Set<String>): Boolean {
    if (text.isEmpty()) return false
    val match = Regex("\\s*<@([^>|\\s]+)(?:\\|[^>]*)?>").find(text) ?: return false
    return match.groupValues[1] !in selfUids
}

/** Asal `_slack_is_free_channel` — channel me @mention ke bina jawab. */
fun slackIsFreeChannel(
    channelId: String,
    freeResponseChannels: Set<String>,
    requireMentionChannels: Set<String>,
    requireMention: Boolean
): Boolean {
    if (channelId in requireMentionChannels) return false
    return channelId in freeResponseChannels || !requireMention
}

/**
 * Asal `_slack_reply_expected` — admitted message ke liye reply_expected.
 * False sirf jab kisi aur ko @mention karke khola, ya free-response
 * channel me apna session khola; baaki follow-up None.
 */
fun slackReplyExpected(
    routingText: String,
    botUid: String?,
    selfUserId: String?,
    channelId: String,
    addressed: Boolean,
    opensOwnSession: Boolean,
    freeResponseChannels: Set<String>,
    requireMentionChannels: Set<String>,
    requireMention: Boolean
): Boolean? {
    val selfUids = setOfNotNull(botUid, selfUserId).filter { it.isNotEmpty() }.toSet()
    if (addressed || slackMessageMentionsSelf(routingText, selfUids)) return true
    if (slackMessageAddressedToOtherUser(routingText, selfUids)) return false
    return if (opensOwnSession &&
        slackIsFreeChannel(channelId, freeResponseChannels, requireMentionChannels, requireMention)
    ) false else null
}

/** Asal `_rewrite_known_bang_command` — `!cmd` ko `/cmd` me badlo (known commands hi). */
fun rewriteSlackKnownBangCommand(text: String, isKnownCommand: (String) -> Boolean): String {
    if (!text.startsWith("!")) return text
    val firstToken = text.substring(1).split(" ", limit = 2).firstOrNull().orEmpty()
    val cmdName = firstToken.split("@", limit = 2)[0].lowercase()
    if (cmdName.isNotEmpty() && "/" !in cmdName && isKnownCommand(cmdName)) {
        return "/" + text.substring(1)
    }
    return text
}

/** Asal `_slack_timestamp_sort_key` — `ts` ko sort key me badlo. */
fun slackTimestampSortKey(ts: String?): Triple<Long, Long, String> {
    if (ts.isNullOrBlank()) return Triple(0L, 0L, "")
    val parts = ts.split(".")
    val seconds = parts.getOrNull(0)?.toLongOrNull() ?: 0L
    val micros = parts.getOrNull(1)?.let { it.padEnd(6, '0').take(6).toLongOrNull() } ?: 0L
    return Triple(seconds, micros, ts)
}

/** Message se source banao — asal `_build_message_event` ka source hissa. */
fun buildSlackSource(
    event: SlackMessage,
    channelId: String,
    channelName: String?,
    teamId: String,
    userId: String,
    userName: String?,
    threadTs: String?,
    isDm: Boolean,
    chatTopic: String? = null
): SlackSource = SlackSource(
    chatId = channelId,
    chatName = channelName,
    chatType = if (isDm) "dm" else "group",
    userId = userId.ifBlank { null },
    userName = userName,
    threadId = threadTs,
    messageId = event.ts.orEmpty(),
    isBot = event.declaresBotSender,
    teamId = teamId.ifBlank { null },
    chatTopic = chatTopic
)

/**
 * Gateway message → normalized event. Text = mention-strip ke baad;
 * media wale message ka text caption hota hai. Asal `_build_message_event`
 * ka event hissa (media download adapter karta hai, yahan nahi).
 */
fun buildSlackInboundEvent(
    event: SlackMessage,
    text: String,
    type: SlackInboundType,
    source: SlackSource,
    mediaPaths: List<String> = emptyList(),
    mediaTypes: List<String> = emptyList(),
    mediaTextInlined: List<Boolean> = emptyList(),
    channelPrompt: String? = null,
    channelContext: String? = null,
    autoSkill: List<String>? = null,
    replyExpected: Boolean? = null,
    teamId: String = "",
    channelId: String = "",
    threadTs: String? = null
): SlackInboundEvent {
    val ts = event.ts.orEmpty()
    val seconds = ts.split(".").firstOrNull()?.toLongOrNull() ?: 0L
    return SlackInboundEvent(
        text = text,
        type = type,
        source = source,
        messageId = ts,
        mediaPaths = mediaPaths,
        mediaTypes = mediaTypes,
        mediaTextInlined = mediaTextInlined,
        replyToMessageId = if (threadTs != null && threadTs != ts) threadTs else null,
        replyToText = null,
        autoSkill = autoSkill,
        channelPrompt = channelPrompt,
        channelContext = channelContext,
        rawMessage = event,
        timestampSeconds = seconds,
        replyExpected = replyExpected,
        metadata = mapOf(
            "slack_team_id" to teamId,
            "slack_channel_id" to channelId,
            "slack_thread_ts" to (threadTs ?: "")
        )
    )
}

/** Channel prompt resolve — asal `resolve_channel_prompt`: exact channel pehle. */
fun resolveSlackChannelPrompt(
    channelPrompts: Map<String, String>,
    channelId: String
): String? = channelPrompts[channelId]

/** Channel skill bindings — asal `resolve_channel_skills`: exact channel pehle. */
fun resolveSlackChannelSkills(
    bindings: Map<String, List<String>>,
    channelId: String
): List<String>? = bindings[channelId]

/** Asal `_slack_file_marker` ka list roop — files ko text markers me badlo. */
fun slackFileMarkers(files: List<SlackFile>): List<String> = files.map { it.marker() }
