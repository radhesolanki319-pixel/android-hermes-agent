package com.hermes.agent.plugins.platforms.slack

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Slack entities — asal Slack Web API / Socket Mode payloads ka
// kotlinx.serialization roop. `JsonObject` kachcha payload hai jahan
// Slack bina bataye naye fields jodta hai (asal `_slack_response_payload`
// jaisa — `SlackResponse` dict nahi hota, isliye normalize karo).

/** Shared JSON — Discord sibling jaisa (lenient, unknown keys ignore). */
val SlackJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** `auth.test` ka jawab — asal `_authenticate_workspace`. */
@Serializable
data class SlackAuthTest(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("url") val url: String? = null,
    @SerialName("team") val team: String? = null,
    @SerialName("team_id") val teamId: String? = null,
    @SerialName("user") val user: String? = null,
    @SerialName("user_id") val userId: String? = null,
    @SerialName("bot_id") val botId: String? = null,
    @SerialName("is_enterprise_install") val isEnterpriseInstall: Boolean = false,
    @SerialName("enterprise_id") val enterpriseId: String? = null,
    @SerialName("error") val error: String? = null
)

/** Slack user — `users.info` + event `user` object. */
@Serializable
data class SlackUser(
    @SerialName("id") val id: String = "",
    @SerialName("team_id") val teamId: String? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("deleted") val deleted: Boolean = false,
    @SerialName("is_bot") val isBot: Boolean = false,
    @SerialName("is_app_user") val isAppUser: Boolean = false,
    @SerialName("real_name") val realName: String? = null,
    @SerialName("profile") val profile: SlackUserProfile? = null
) {
    /** Asal `_parse_users_info` — display name: real_name, warna name. */
    val effectiveDisplayName: String get() = profile?.displayName?.ifBlank { null }
        ?: realName?.ifBlank { null } ?: name ?: id
}

@Serializable
data class SlackUserProfile(
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("real_name") val realName: String? = null,
    @SerialName("image_72") val image72: String? = null
)

/** Slack channel — `conversations.info` + event `channel` object. */
@Serializable
data class SlackChannel(
    @SerialName("id") val id: String = "",
    @SerialName("name") val name: String? = null,
    @SerialName("is_channel") val isChannel: Boolean = false,
    @SerialName("is_group") val isGroup: Boolean = false,
    @SerialName("is_im") val isIm: Boolean = false,
    @SerialName("is_mpim") val isMpim: Boolean = false,
    @SerialName("is_private") val isPrivate: Boolean = false,
    @SerialName("is_archived") val isArchived: Boolean = false,
    @SerialName("topic") val topic: SlackChannelTopic? = null,
    @SerialName("purpose") val purpose: SlackChannelTopic? = null,
    @SerialName("num_members") val numMembers: Int? = null
) {
    /** Asal `channel_type`: im / mpim / group / channel. */
    val channelType: String
        get() = when {
            isIm -> "im"
            isMpim -> "mpim"
            isGroup -> "group"
            else -> "channel"
        }
    val topicText: String? get() = topic?.value
}

@Serializable
data class SlackChannelTopic(
    @SerialName("value") val value: String? = null
)

/** Slack file — event `files[]` + `files.info`. */
@Serializable
data class SlackFile(
    @SerialName("id") val id: String = "",
    @SerialName("name") val name: String? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("mimetype") val mimetype: String? = null,
    @SerialName("filetype") val filetype: String? = null,
    @SerialName("subtype") val subtype: String? = null,
    @SerialName("size") val size: Long? = null,
    @SerialName("url_private") val urlPrivate: String? = null,
    @SerialName("url_private_download") val urlPrivateDownload: String? = null,
    @SerialName("permalink") val permalink: String? = null,
    @SerialName("thumb_1024") val thumb1024: String? = null,
    @SerialName("original_w") val originalW: Int? = null,
    @SerialName("original_h") val originalH: Int? = null,
    @SerialName("duration") val duration: Double? = null
) {
    /** Asal `_slack_file_marker` — text-only context ke liye compact marker. */
    fun marker(): String {
        val cleanName = (name ?: title ?: id.ifBlank { "file" })
            .replace(Regex("[\\r\\n\\[\\]]+"), " ").trim().ifBlank { "file" }
        val mime = mimetype.orEmpty()
        for (kind in listOf("image", "video", "audio")) {
            if (mime.startsWith("$kind/")) return "[$kind: $cleanName]"
        }
        return if (mime.isNotEmpty()) "[file: $cleanName ($mime)]" else "[file: $cleanName]"
    }

    /** Asal `_is_slack_voice_clip` — audio-only voice clip. */
    val isVoiceClip: Boolean
        get() = subtype?.trim()?.lowercase() == "slack_audio" ||
            (name ?: "").trim().lowercase().startsWith("audio_message")
}

/** Slack attachment — legacy `attachments[]` (alert/CI bots). */
@Serializable
data class SlackAttachment(
    @SerialName("pretext") val pretext: String? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("text") val text: String? = null,
    @SerialName("fallback") val fallback: String? = null,
    @SerialName("is_msg_unfurl") val isMsgUnfurl: Boolean = false,
    @SerialName("fields") val fields: List<SlackAttachmentField> = emptyList(),
    @SerialName("blocks") val blocks: JsonArray? = null
)

@Serializable
data class SlackAttachmentField(
    @SerialName("title") val title: String? = null,
    @SerialName("value") val value: String? = null
)

/** Slack message — event `message` / `conversations.history` item. */
@Serializable
data class SlackMessage(
    @SerialName("type") val type: String? = null,
    @SerialName("subtype") val subtype: String? = null,
    @SerialName("text") val text: String? = null,
    @SerialName("user") val user: String? = null,
    @SerialName("bot_id") val botId: String? = null,
    @SerialName("app_id") val appId: String? = null,
    @SerialName("channel") val channel: String? = null,
    @SerialName("channel_type") val channelType: String? = null,
    @SerialName("ts") val ts: String? = null,
    @SerialName("thread_ts") val threadTs: String? = null,
    @SerialName("team") val team: String? = null,
    @SerialName("client_msg_id") val clientMsgId: String? = null,
    @SerialName("blocks") val blocks: JsonArray? = null,
    @SerialName("attachments") val attachments: List<SlackAttachment> = emptyList(),
    @SerialName("files") val files: List<SlackFile> = emptyList(),
    @SerialName("reactions") val reactions: JsonArray? = null,
    @SerialName("edited") val edited: JsonObject? = null,
    @SerialName("parent_user_id") val parentUserId: String? = null
) {
    /** Asal `_event_declares_bot_sender` — bot/app post ki pehchan. */
    val declaresBotSender: Boolean
        get() = botId != null || appId != null ||
            subtype in setOf("bot_message", "message_changed", "message_deleted") ||
            (subtype?.startsWith("bot_") == true)
    /** `message_changed` / `message_deleted` / `message_replied` jaisi subtype. */
    val isSubtypeMessage: Boolean get() = subtype != null
}

/** Slack reaction — `reactions.get` / reaction event. */
@Serializable
data class SlackReaction(
    @SerialName("name") val name: String = "",
    @SerialName("count") val count: Int = 0,
    @SerialName("users") val users: List<String> = emptyList()
)

/** Socket Mode envelope — asal `AsyncSocketModeHandler` ka frame. */
@Serializable
data class SlackSocketEnvelope(
    @SerialName("envelope_id") val envelopeId: String? = null,
    @SerialName("type") val type: String = "",
    @SerialName("payload") val payload: JsonObject? = null,
    @SerialName("accepts_response_payload") val acceptsResponsePayload: Boolean = false,
    @SerialName("retry_attempt") val retryAttempt: Int? = null,
    @SerialName("retry_reason") val retryReason: String? = null
)

/** Slash command payload — asal `_handle_slash_command` ka `command` dict. */
@Serializable
data class SlackSlashCommand(
    @SerialName("token") val token: String? = null,
    @SerialName("team_id") val teamId: String? = null,
    @SerialName("team_domain") val teamDomain: String? = null,
    @SerialName("channel_id") val channelId: String? = null,
    @SerialName("channel_name") val channelName: String? = null,
    @SerialName("user_id") val userId: String? = null,
    @SerialName("user_name") val userName: String? = null,
    @SerialName("command") val command: String = "",
    @SerialName("text") val text: String = "",
    @SerialName("response_url") val responseUrl: String = "",
    @SerialName("trigger_id") val triggerId: String? = null,
    @SerialName("api_app_id") val apiAppId: String? = null,
    @SerialName("is_enterprise_install") val isEnterpriseInstall: Boolean = false,
    @SerialName("enterprise_id") val enterpriseId: String? = null
)

/** Block Kit interaction — button/select click ka `body` + `action`. */
@Serializable
data class SlackBlockAction(
    @SerialName("action_id") val actionId: String = "",
    @SerialName("block_id") val blockId: String? = null,
    @SerialName("type") val type: String? = null,
    @SerialName("value") val value: String? = null,
    @SerialName("selected_option") val selectedOption: SlackSelectedOption? = null,
    @SerialName("selected_options") val selectedOptions: List<SlackSelectedOption> = emptyList(),
    @SerialName("text") val text: SlackBlockText? = null
)

@Serializable
data class SlackSelectedOption(
    @SerialName("value") val value: String = "",
    @SerialName("text") val text: SlackBlockText? = null
)

@Serializable
data class SlackBlockText(
    @SerialName("type") val type: String? = null,
    @SerialName("text") val text: String = ""
)

/** `chat.postMessage` / `chat.update` ka jawab. */
@Serializable
data class SlackPostResult(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("channel") val channel: String? = null,
    @SerialName("ts") val ts: String? = null,
    @SerialName("message") val message: SlackMessage? = null,
    @SerialName("error") val error: String? = null,
    @SerialName("warning") val warning: String? = null
)

/** `conversations.open` ka jawab — DM channel id. */
@Serializable
data class SlackOpenResult(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("channel") val channel: SlackChannel? = null,
    @SerialName("error") val error: String? = null
)

/** Asal `_slack_response_payload` — `SlackResponse` dict nahi hota; normalize karo. */
fun slackResponsePayload(element: JsonElement?): JsonObject {
    if (element is JsonObject) return element
    return JsonObject(emptyMap())
}

/** JsonObject se string field — khaali ho toh null. */
fun JsonObject.slackString(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull?.ifBlank { null }

/** JsonObject se bool field. */
fun JsonObject.slackBool(key: String): Boolean? =
    this[key]?.jsonPrimitive?.booleanOrNull

/** JsonObject se double field. */
fun JsonObject.slackDouble(key: String): Double? =
    this[key]?.jsonPrimitive?.doubleOrNull

/** JsonObject se nested object field. */
fun JsonObject.slackObject(key: String): JsonObject? =
    this[key]?.jsonObject

/** JsonObject se array field. */
fun JsonObject.slackArray(key: String): JsonArray? =
    this[key]?.jsonArray

/** JsonObject se string list field. */
fun JsonObject.slackStringList(key: String): List<String> =
    this[key]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()

/** Asal `_slack_permalink_path` — permalink ka tail (`archives/<ch>/p<ts>`). */
fun slackPermalinkPath(channelId: String?, messageTs: String?): String {
    if (channelId.isNullOrBlank() || messageTs.isNullOrBlank()) return ""
    return "archives/$channelId/p${messageTs.replace(".", "")}"
}

/** Asal `_slack_error_is` — structured `error` field se match karo, text se nahi. */
fun slackErrorIs(errorBody: JsonObject?, code: String): Boolean =
    errorBody?.get("error")?.jsonPrimitive?.contentOrNull == code

/** JsonObject builder helper — null values ko chhodo. */
fun buildSlackObject(block: MutableMap<String, JsonElement>.() -> Unit): JsonObject {
    val map = mutableMapOf<String, JsonElement>()
    map.block()
    return JsonObject(map)
}

/** String ko JsonPrimitive me badlo (null ho toh JsonNull nahi — caller chhode). */
fun String.json(): JsonPrimitive = JsonPrimitive(this)
