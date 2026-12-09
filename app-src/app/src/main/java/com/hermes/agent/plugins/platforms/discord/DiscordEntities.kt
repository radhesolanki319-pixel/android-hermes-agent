package com.hermes.agent.plugins.platforms.discord

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// Discord Gateway + REST payload entities — asal discord.py ke
// `discord.User / Message / Channel / Interaction` shapes ka roop.
// Sirf wahi fields jo adapter padhta hai; baaki ignore hote hain.

/** Telegram sibling jaisa lenient JSON — unknown fields ignore. */
val DiscordJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Asal Discord snowflake epoch — 2015-01-01T00:00:00Z (ms). */
const val DISCORD_EPOCH_MILLIS = 1420070400000L

/** Snowflake se banne ka waqt (ms) — asal `_discord_snowflake_time`. */
fun discordSnowflakeTimeMillis(snowflake: Long): Long =
    (snowflake shr 22) + DISCORD_EPOCH_MILLIS

/** Discord user — `discord.User` / `discord.Member.user`. */
@Serializable
data class DiscordUser(
    val id: String,
    val username: String = "",
    @SerialName("global_name") val globalName: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    val bot: Boolean = false,
    val avatar: String? = null
) {
    /** Asal `display_name` — global name, warna username. */
    val effectiveDisplayName: String get() = displayName ?: globalName ?: username
}

/** Discord guild member — roles ke saath (allowlist role check). */
@Serializable
data class DiscordGuildMember(
    val user: DiscordUser? = null,
    val roles: List<String> = emptyList(),
    val nick: String? = null,
    @SerialName("joined_at") val joinedAt: String? = null
)

/** Discord channel type — asal `discord.ChannelType` ke int values. */
object DiscordChannelType {
    const val GUILD_TEXT = 0
    const val DM = 1
    const val GUILD_VOICE = 2
    const val GROUP_DM = 3
    const val GUILD_CATEGORY = 4
    const val GUILD_ANNOUNCEMENT = 5
    const val ANNOUNCEMENT_THREAD = 10
    const val PUBLIC_THREAD = 11
    const val PRIVATE_THREAD = 12
    const val GUILD_STAGE_VOICE = 13
    const val GUILD_DIRECTORY = 14
    const val GUILD_FORUM = 15
    const val GUILD_MEDIA = 16

    fun isThread(type: Int): Boolean = type in setOf(ANNOUNCEMENT_THREAD, PUBLIC_THREAD, PRIVATE_THREAD)
    fun isForum(type: Int): Boolean = type == GUILD_FORUM || type == GUILD_MEDIA
}

/** Discord channel — text / DM / thread / forum / voice. */
@Serializable
data class DiscordChannel(
    val id: String,
    val type: Int = DiscordChannelType.GUILD_TEXT,
    @SerialName("guild_id") val guildId: String? = null,
    val name: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
    val topic: String? = null,
    val recipients: List<DiscordUser> = emptyList(),
    @SerialName("thread_metadata") val threadMetadata: JsonObject? = null,
    @SerialName("message_count") val messageCount: Int? = null,
    @SerialName("member_count") val memberCount: Int? = null
) {
    val isThread: Boolean get() = DiscordChannelType.isThread(type)
    val isForum: Boolean get() = DiscordChannelType.isForum(type)
    val isDm: Boolean get() = type == DiscordChannelType.DM
    val isGroupDm: Boolean get() = type == DiscordChannelType.GROUP_DM
}

/** Discord attachment — asal `discord.Attachment`. */
@Serializable
data class DiscordAttachment(
    val id: String,
    val filename: String = "",
    val size: Long = 0,
    val url: String = "",
    @SerialName("proxy_url") val proxyUrl: String? = null,
    @SerialName("content_type") val contentType: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    @SerialName("duration_secs") val durationSecs: Double? = null,
    val waveform: String? = null,
    val flags: Int? = null,
    val description: String? = null
) {
    /** Asal `_is_discord_voice_message_attachment` — duration + waveform ho toh voice note. */
    val isVoiceMessage: Boolean get() = durationSecs != null && waveform != null
}

/** Discord message reference — reply anchor. */
@Serializable
data class DiscordMessageReference(
    @SerialName("message_id") val messageId: String? = null,
    @SerialName("channel_id") val channelId: String? = null,
    @SerialName("guild_id") val guildId: String? = null,
    @SerialName("fail_if_not_exists") val failIfNotExists: Boolean = false
)

/** Discord embed — sirf title/description/color (prompt cards ke liye). */
@Serializable
data class DiscordEmbed(
    val title: String? = null,
    val description: String? = null,
    val color: Int? = null
)

/** Discord message type — asal `discord.MessageType` ke int values. */
object DiscordMessageTypeValue {
    const val DEFAULT = 0
    const val RECIPIENT_ADD = 1
    const val RECIPIENT_REMOVE = 2
    const val CALL = 3
    const val CHANNEL_NAME_CHANGE = 4
    const val CHANNEL_ICON_CHANGE = 5
    const val PINS_ADD = 6
    const val NEW_MEMBER = 7
    const val PREMIUM_GUILD_SUBSCRIPTION = 8
    const val PREMIUM_GUILD_TIER_1 = 9
    const val PREMIUM_GUILD_TIER_2 = 10
    const val PREMIUM_GUILD_TIER_3 = 11
    const val CHANNEL_FOLLOW_ADD = 12
    const val GUILD_DISCOVERY_DISQUALIFIED = 14
    const val GUILD_DISCOVERY_REQUALIFIED = 15
    const val GUILD_DISCOVERY_GRACE_PERIOD_INITIAL = 16
    const val GUILD_DISCOVERY_GRACE_PERIOD_FINAL = 17
    const val THREAD_CREATED = 18
    const val REPLY = 19
    const val CHAT_INPUT_COMMAND = 20
    const val THREAD_STARTER_MESSAGE = 21
    const val GUILD_INVITE_REMINDER = 22
    const val CONTEXT_MENU_COMMAND = 23
    const val AUTO_MODERATION_ACTION = 24

    /** Asal admission — sirf default + reply dispatch hote hain. */
    fun isDispatchable(type: Int): Boolean = type == DEFAULT || type == REPLY
}

/** Discord message — asal `discord.Message`. */
@Serializable
data class DiscordMessage(
    val id: String,
    @SerialName("channel_id") val channelId: String,
    @SerialName("guild_id") val guildId: String? = null,
    val author: DiscordUser,
    val content: String = "",
    val timestamp: String = "",
    @SerialName("edited_timestamp") val editedTimestamp: String? = null,
    val tts: Boolean = false,
    @SerialName("mention_everyone") val mentionEveryone: Boolean = false,
    val mentions: List<DiscordUser> = emptyList(),
    @SerialName("mention_roles") val mentionRoles: List<String> = emptyList(),
    val attachments: List<DiscordAttachment> = emptyList(),
    val embeds: List<DiscordEmbed> = emptyList(),
    val reference: DiscordMessageReference? = null,
    @SerialName("referenced_message") val referencedMessage: DiscordMessage? = null,
    val type: Int = DiscordMessageTypeValue.DEFAULT,
    val flags: Int? = null,
    val thread: DiscordChannel? = null,
    @SerialName("message_snapshots") val messageSnapshots: List<DiscordMessageSnapshot> = emptyList()
)

/** Forwarded message snapshot — asal `message_snapshots`. */
@Serializable
data class DiscordMessageSnapshot(
    val message: DiscordMessage? = null
)

/** Discord guild — sirf wahi fields jo adapter padhta hai. */
@Serializable
data class DiscordGuild(
    val id: String,
    val name: String = "",
    @SerialName("filesize_limit") val filesizeLimit: Long? = null,
    @SerialName("approximate_member_count") val approximateMemberCount: Int? = null
)

/** Discord application — onboarding check (`GET /applications/@me`). */
@Serializable
data class DiscordApplication(
    val id: String,
    val name: String = "",
    val flags: Long? = null,
    val bot: DiscordUser? = null,
    val owner: DiscordUser? = null,
    val team: DiscordTeam? = null,
    @SerialName("approximate_guild_count") val approximateGuildCount: Int? = null
)

/** Discord team — owner list ke liye. */
@Serializable
data class DiscordTeam(
    val members: List<DiscordTeamMember> = emptyList()
)

@Serializable
data class DiscordTeamMember(
    @SerialName("membership_state") val membershipState: Int = 0,
    val user: DiscordUser? = null
)

/** Discord voice state — gateway `VOICE_STATE_UPDATE` se. */
@Serializable
data class DiscordVoiceState(
    @SerialName("guild_id") val guildId: String? = null,
    @SerialName("channel_id") val channelId: String? = null,
    @SerialName("user_id") val userId: String,
    @SerialName("session_id") val sessionId: String = "",
    val deaf: Boolean = false,
    val mute: Boolean = false,
    @SerialName("self_deaf") val selfDeaf: Boolean = false,
    @SerialName("self_mute") val selfMute: Boolean = false,
    val suppress: Boolean = false
)

/** Discord interaction — slash / button / select. */
@Serializable
data class DiscordInteraction(
    val id: String,
    @SerialName("application_id") val applicationId: String = "",
    val type: Int = 2,
    @SerialName("guild_id") val guildId: String? = null,
    val channel: DiscordChannel? = null,
    @SerialName("channel_id") val channelId: String? = null,
    val user: DiscordUser? = null,
    val member: DiscordGuildMember? = null,
    val token: String = "",
    val version: Int = 1,
    val data: DiscordInteractionData? = null,
    val message: DiscordMessage? = null
) {
    /** Interaction ka user — DM me `user`, guild me `member.user`. */
    val actor: DiscordUser? get() = user ?: member?.user
    /** Interaction type — 2 = slash, 3 = component, 4 = autocomplete, 5 = modal. */
    val isSlash: Boolean get() = type == 2
    val isComponent: Boolean get() = type == 3
}

/** Interaction data — command name / options / component custom_id. */
@Serializable
data class DiscordInteractionData(
    val id: String? = null,
    val name: String? = null,
    val type: Int? = null,
    val options: List<DiscordInteractionOption> = emptyList(),
    @SerialName("custom_id") val customId: String? = null,
    @SerialName("component_type") val componentType: Int? = null,
    val values: List<String> = emptyList(),
    /** Modal submit ke text inputs — action rows. */
    val components: List<DiscordActionRow> = emptyList()
)

/** Modal submit action row — andar text-input components hote hain. */
@Serializable
data class DiscordActionRow(
    val type: Int = 1,
    val components: List<DiscordModalComponent> = emptyList()
)

/** Modal text-input component — `value` hi jawab hota hai. */
@Serializable
data class DiscordModalComponent(
    val type: Int = 4,
    @SerialName("custom_id") val customId: String? = null,
    val value: String? = null
)

/** Interaction types — asal discord.py `InteractionType`. */
object DiscordInteractionType {
    const val PING = 1
    const val APPLICATION_COMMAND = 2
    const val MESSAGE_COMPONENT = 3
    const val APPLICATION_COMMAND_AUTOCOMPLETE = 4
    const val MODAL_SUBMIT = 5
}

/** Message flags — asal discord.py `MessageFlags`. */
object DiscordMessageFlag {
    /** Ephemeral — sirf click karne wale ko dikhta hai. */
    const val EPHEMERAL = 64
}

@Serializable
data class DiscordInteractionOption(
    val name: String,
    val type: Int = 3,
    val value: kotlinx.serialization.json.JsonElement? = null,
    val options: List<DiscordInteractionOption> = emptyList(),
    /** Autocomplete me focused option — Discord bhejta hai. */
    val focused: Boolean = false
) {
    val stringValue: String? get() = value?.jsonPrimitive?.contentOrNull
    val intValue: Long? get() = value?.jsonPrimitive?.contentOrNull?.toLongOrNull()
}

/** Discord application command — slash sync ke liye. */
@Serializable
data class DiscordApplicationCommand(
    val id: String? = null,
    @SerialName("application_id") val applicationId: String? = null,
    val name: String,
    val description: String = "",
    val options: List<DiscordCommandOption> = emptyList(),
    val type: Int = 1
)

@Serializable
data class DiscordCommandOption(
    val name: String,
    val description: String = "",
    val type: Int = 3,
    val required: Boolean = false,
    val choices: List<DiscordCommandChoice> = emptyList()
)

@Serializable
data class DiscordCommandChoice(
    val name: String,
    val value: String
)

/** Discord gateway event — op + dispatch type + data. */
data class DiscordGatewayEvent(
    val op: Int,
    val type: String?,
    val data: JsonObject?,
    val sequence: Long?
)
