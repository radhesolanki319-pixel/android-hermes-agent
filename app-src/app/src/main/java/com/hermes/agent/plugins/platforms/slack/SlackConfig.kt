package com.hermes.agent.plugins.platforms.slack

import java.io.File

// Slack adapter config — asal `plugins/platforms/slack/adapter.py`
// (`SlackAdapter`, 6944 lines) + `plugin.yaml` ka Android roop.
//
// Asal slack-bolt (Socket Mode) par chalta hai; Android par koi
// slack-bolt nahi — Slack Web API (`SlackApiClient`, OkHttp) +
// Socket Mode websocket (`SlackSocketMode`, OkHttp) seedha chalte hain.
// Token sirf Keystore/config se aata hai — kabhi code me nahi likha jata.

/** Asal `MAX_MESSAGE_LENGTH` — Slack 40,000 chars deta hai; margin chhodo. */
const val SLACK_MAX_MESSAGE_LENGTH = 39000

/** Slack Web API base — asal slack-sdk `AsyncWebClient` ka base. */
const val SLACK_API_BASE = "https://slack.com/api"

/** Socket Mode websocket — asal `AsyncSocketModeHandler` ka endpoint. */
const val SLACK_SOCKET_MODE_URL = "wss://wss-primary.slack.com/link"

/** Asal `_slack_dedup_ttl_seconds` default — 1 ghanta (reconnect replay). */
const val SLACK_DEDUP_TTL_SECONDS = 3600.0

/** Asal `_THREAD_CACHE_TTL` — thread context cache, 60s. */
const val SLACK_THREAD_CACHE_TTL_SECONDS = 60.0

/** Asal `_socket_watchdog_interval_s` — ping check har 15s. */
const val SLACK_SOCKET_WATCHDOG_INTERVAL_SECONDS = 15.0

/** Asal `_socket_ping_stale_factor` — 4 interval bina ping = wedged. */
const val SLACK_SOCKET_PING_STALE_FACTOR = 4

/** Asal `_socket_first_ping_grace_s` — pehle ping ke liye 60s grace. */
const val SLACK_SOCKET_FIRST_PING_GRACE_SECONDS = 60.0

/** Asal `_SOCKET_TASK_CANCEL_TIMEOUT_S` — teardown wait cap 3s. */
const val SLACK_SOCKET_TASK_CANCEL_TIMEOUT_SECONDS = 3.0

/** Asal `_SLACK_ERROR_BODY_LIMIT_BYTES` — galti body cap 8 KiB. */
const val SLACK_ERROR_BODY_LIMIT_BYTES = 8 * 1024

/** Asal `_THREAD_ROOT_IMAGE_MAX` — mid-thread cold start par 4 images. */
const val SLACK_THREAD_ROOT_IMAGE_MAX = 4

/** Asal `_SLACK_TABLE_MAX_CHARS` — pasted table projection cap 20k. */
const val SLACK_TABLE_MAX_CHARS = 20_000

/** Asal `_SLACK_UNFURL_BLOCKS_MAX_CHARS` — unfurl blocks cap 6k. */
const val SLACK_UNFURL_BLOCKS_MAX_CHARS = 6000

/** Asal `_STATUS_MESSAGE_IDS_MAX` — status bubble cache cap 2000. */
const val SLACK_STATUS_MESSAGE_IDS_MAX = 2000

/** Asal `_THREAD_CACHE_MAX` — thread cache cap 2500. */
const val SLACK_THREAD_CACHE_MAX = 2500

/** Asal `_MODEL_PICKER_STATE_MAX` — model picker state cap 100. */
const val SLACK_MODEL_PICKER_STATE_MAX = 100

/** Asal `_APPROVAL_RESOLVED_MAX` / `_CLARIFY_RESOLVED_MAX` — 1000. */
const val SLACK_RESOLVED_CACHE_MAX = 1000

/** Asal `_USER_NAME_CACHE_MAX` / `_CHANNEL_NAME_CACHE_MAX` — 5000. */
const val SLACK_NAME_CACHE_MAX = 5000

/** Asal `_PROCESSED_MESSAGE_TS_MAX` / `_BOT_TS_MAX` — 5000. */
const val SLACK_PROCESSED_TS_MAX = 5000

/** Asal `_CLARIFY_MESSAGE_MAX` — 1000. */
const val SLACK_CLARIFY_MESSAGE_MAX = 1000

/** Asal `_CHANNEL_TEAM_MAX` — 10000. */
const val SLACK_CHANNEL_TEAM_MAX = 10000

/** Asal `_SLACK_DM_CACHE_MAX` — standalone DM cache cap 5000. */
const val SLACK_DM_CACHE_MAX = 5000

/** Asal hook timeout — shell hook default 60s, clamp 1–300. */
const val SLACK_HOOK_TIMEOUT_DEFAULT_SECONDS = 60
const val SLACK_HOOK_TIMEOUT_MIN_SECONDS = 1
const val SLACK_HOOK_TIMEOUT_MAX_SECONDS = 300

/** Asal `_NATIVE_STREAM_UNSUPPORTED_MARKERS` — streaming na chale toh edit-based. */
val SLACK_NATIVE_STREAM_UNSUPPORTED_MARKERS = setOf(
    "not_allowed", "missing_scope", "feature_not_enabled", "invalid_method",
    "unknown_method", "method_deprecated", "not_authed", "streaming_not_allowed"
)

/** Asal `_SLACK_PERMISSION_ERRORS` — file access permission galtiyan. */
val SLACK_PERMISSION_ERRORS = setOf(
    "access_denied", "file_access_denied", "no_permission",
    "not_allowed_token_type", "restricted_action"
)

/** Asal `_TRANSIENT_UPLOAD_MARKERS` — retry layak upload galtiyan. */
val SLACK_TRANSIENT_UPLOAD_MARKERS = setOf(
    "rate_limited", "ratelimited", "429", "connection reset",
    "service unavailable", "temporarily unavailable"
)

/** Asal `_SLACK_PROXY_HOSTS` — proxy sirf in hosts ke liye. */
val SLACK_PROXY_HOSTS = setOf("slack.com", "files.slack.com", "wss-primary.slack.com")

/** Asal model picker action IDs — provider/model drill-down. */
const val SLACK_MODEL_PICKER_PROVIDER_ACTION = "hermes_model_provider"
const val SLACK_MODEL_PICKER_MODEL_ACTION = "hermes_model_model"
const val SLACK_MODEL_PICKER_BACK_ACTION = "hermes_model_back"
const val SLACK_MODEL_PICKER_CANCEL_ACTION = "hermes_model_cancel"
val SLACK_MODEL_PICKER_ACTION_IDS = setOf(
    SLACK_MODEL_PICKER_PROVIDER_ACTION, SLACK_MODEL_PICKER_MODEL_ACTION,
    SLACK_MODEL_PICKER_BACK_ACTION, SLACK_MODEL_PICKER_CANCEL_ACTION
)

/** Asal `_slack_allow_bots` modes — none / mentions / all. */
const val SLACK_ALLOW_BOTS_NONE = "none"
const val SLACK_ALLOW_BOTS_MENTIONS = "mentions"
const val SLACK_ALLOW_BOTS_ALL = "all"

/** Asal `typed_command_prefix` — Slack me "!" ko "/" me badlo. */
const val SLACK_TYPED_COMMAND_PREFIX = "!"

/** Asal `_SLACK_AUDIO_MIME_TO_EXT` — STT ke liye sahi extension. */
val SLACK_AUDIO_MIME_TO_EXT = mapOf(
    "audio/ogg" to ".ogg", "audio/opus" to ".ogg",
    "audio/mpeg" to ".mp3", "audio/mp3" to ".mp3",
    "audio/wav" to ".wav", "audio/x-wav" to ".wav",
    "audio/webm" to ".webm", "audio/mp4" to ".m4a",
    "audio/x-m4a" to ".m4a", "audio/m4a" to ".m4a",
    "audio/aac" to ".m4a", "audio/flac" to ".flac",
    "audio/x-flac" to ".flac"
)

/** Asal `_SLACK_STT_SUPPORTED_EXTS` — Whisper-family formats. */
val SLACK_STT_SUPPORTED_EXTS = setOf(
    ".mp3", ".mp4", ".mpeg", ".mpga", ".m4a", ".wav",
    ".webm", ".ogg", ".aac", ".flac"
)

/** Asal `_SLACK_EXT_TO_AUDIO_MIME` — video/mp4-mislabeled clip ke liye. */
val SLACK_EXT_TO_AUDIO_MIME = mapOf(
    ".mp4" to "audio/mp4", ".m4a" to "audio/mp4",
    ".mp3" to "audio/mpeg", ".mpeg" to "audio/mpeg",
    ".mpga" to "audio/mpeg", ".wav" to "audio/wav",
    ".webm" to "audio/webm", ".ogg" to "audio/ogg",
    ".aac" to "audio/aac", ".flac" to "audio/flac"
)

/** Asal `_IMAGE_CT_EXTS` — content-type se upload extension. */
val SLACK_IMAGE_CONTENT_TYPE_EXTS = listOf(
    "jpeg" to "jpg", "jpg" to "jpg", "gif" to "gif", "webp" to "webp"
)

/** Asal `_BOOL_WORDS` — string bool coerce (unfurl settings). */
val SLACK_BOOL_WORDS = setOf("1", "0", "true", "false", "yes", "no", "on", "off")

/** Adapter config — asal `PlatformConfig.extra` + env wale keys. */
data class SlackAdapterConfig(
    /** Bot token — Keystore/config se; kabhi code me nahi likha jata. */
    val botToken: String,
    /** App-level token (xapp-, scope connections:write) — Socket Mode. */
    val appToken: String,
    /** Allowlist — `SLACK_ALLOWED_USERS` CSV (Slack member IDs). */
    val allowedUsersCsv: String? = null,
    val allowAllUsers: Boolean = false,
    /** Gateway-level allow-all (asal `GATEWAY_ALLOW_ALL_USERS`). */
    val gatewayAllowAllUsers: Boolean = false,
    /** Gateway-level allowed users (asal `GATEWAY_ALLOWED_USERS`). */
    val gatewayAllowedUsersCsv: String? = null,
    /** Cron/notification delivery ka default channel. */
    val homeChannel: String? = null,
    val homeChannelName: String? = null,
    /** `SLACK_ALLOWED_CHANNELS` — sirf in channels me jawab. */
    val allowedChannelsCsv: String? = null,
    /** `SLACK_IGNORED_CHANNELS` — in channels me kabhi jawab nahi. */
    val ignoredChannelsCsv: String? = null,
    /** `SLACK_REQUIRE_MENTION_CHANNELS` — yahan @mention hamesha zaroori. */
    val requireMentionChannelsCsv: String? = null,
    /** `SLACK_FREE_RESPONSE_CHANNELS` — yahan @mention ke bina jawab. */
    val freeResponseChannelsCsv: String? = null,
    /** Server channel me @mention zaroori (asal default true). */
    val requireMention: Boolean = true,
    /** Thread me bhi @mention zaroori (asal default false). */
    val threadRequireMention: Boolean = false,
    /** Har thread message me explicit @mention (asal default false). */
    val strictMention: Boolean = false,
    /** Pehla token kisi aur user ko @mention kare toh chup raho. */
    val ignoreOtherUserMentions: Boolean = false,
    /** DMs band (asal default false). */
    val disableDms: Boolean = false,
    /** `SLACK_ALLOW_BOTS` — none (default) / mentions / all. */
    val allowBots: String = SLACK_ALLOW_BOTS_NONE,
    /** Reactions on/off (asal default true). */
    val reactions: Boolean = true,
    /** Wake-word regex list (asal `mention_patterns`). */
    val mentionPatterns: List<String> = emptyList(),
    /** Link preview controls (asal `unfurl_links` / `unfurl_media`). */
    val unfurlLinks: Boolean? = null,
    val unfurlMedia: Boolean? = null,
    /** Pehle chunk ko channel me bhi dikhao (asal `reply_broadcast`). */
    val replyBroadcast: Boolean = false,
    /** Block Kit render — asal `rich_blocks` flag (default false). */
    val richBlocks: Boolean = false,
    /** Native markdown blocks — asal `markdown_blocks` (default false). */
    val markdownBlocks: Boolean = false,
    /** Per-attachment byte cap — 0 = unlimited; default 32 MiB. */
    val maxAttachmentBytes: Long = 32L * 1024 * 1024,
    /** Channel skill bindings — `{channel_id: [skill...]}` (config se). */
    val channelSkillBindings: Map<String, List<String>> = emptyMap(),
    /** Per-channel prompts — `{channel_id: prompt}` (config se). */
    val channelPrompts: Map<String, String> = emptyMap(),
    /** Proxy URL (asal `SLACK_PROXY` / `resolve_proxy_url`). */
    val proxyUrl: String? = null,
    /** Media download dir — null = cache dir (HermesApp deta hai). */
    val mediaCacheDir: File? = null,
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.slack`
         * section + Keystore token se banata hai. ConfigDefaults ke
         * `slack` section ke keys yahin padhe jate hain.
         */
        fun fromExtra(botToken: String, appToken: String, extra: Map<String, Any?>): SlackAdapterConfig {
            fun bool(key: String, default: Boolean): Boolean =
                (extra[key] as? Boolean) ?: (extra[key]?.toString()?.toBooleanStrictOrNull() ?: default)
            fun str(key: String): String? = extra[key]?.toString()?.ifBlank { null }
            fun long(key: String, default: Long): Long =
                extra[key]?.toString()?.toLongOrNull() ?: default
            @Suppress("UNCHECKED_CAST")
            fun skillBindings(): Map<String, List<String>> {
                val raw = extra["channel_skill_bindings"] as? Collection<*> ?: return emptyMap()
                val out = mutableMapOf<String, List<String>>()
                for (entry in raw) {
                    val map = entry as? Map<*, *> ?: continue
                    val id = map["id"]?.toString() ?: continue
                    val skills = (map["skills"] as? Collection<*>)
                        ?.mapNotNull { it?.toString() } ?: emptyList()
                    out[id] = skills
                }
                return out
            }
            @Suppress("UNCHECKED_CAST")
            fun prompts(): Map<String, String> {
                val raw = extra["channel_prompts"] as? Map<*, *> ?: return emptyMap()
                val out = mutableMapOf<String, String>()
                for ((k, v) in raw) out[k.toString()] = v.toString()
                return out
            }
            @Suppress("UNCHECKED_CAST")
            fun patterns(): List<String> {
                val raw = extra["mention_patterns"] ?: return emptyList()
                if (raw is String) return raw.split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }
                if (raw is Collection<*>) return raw.mapNotNull { it?.toString() }.filter { it.isNotBlank() }
                return emptyList()
            }
            return SlackAdapterConfig(
                botToken = botToken,
                appToken = appToken,
                allowedUsersCsv = str("allowed_users") ?: str("SLACK_ALLOWED_USERS"),
                allowAllUsers = bool("allow_all_users", false),
                gatewayAllowAllUsers = bool("gateway_allow_all_users", false),
                gatewayAllowedUsersCsv = str("gateway_allowed_users") ?: str("GATEWAY_ALLOWED_USERS"),
                homeChannel = str("home_channel") ?: str("SLACK_HOME_CHANNEL"),
                homeChannelName = str("home_channel_name") ?: str("SLACK_HOME_CHANNEL_NAME"),
                allowedChannelsCsv = str("allowed_channels") ?: str("SLACK_ALLOWED_CHANNELS"),
                ignoredChannelsCsv = str("ignored_channels") ?: str("SLACK_IGNORED_CHANNELS"),
                requireMentionChannelsCsv = str("require_mention_channels") ?: str("SLACK_REQUIRE_MENTION_CHANNELS"),
                freeResponseChannelsCsv = str("free_response_channels") ?: str("SLACK_FREE_RESPONSE_CHANNELS"),
                requireMention = bool("require_mention", true),
                threadRequireMention = bool("thread_require_mention", false),
                strictMention = bool("strict_mention", false),
                ignoreOtherUserMentions = bool("ignore_other_user_mentions", false),
                disableDms = bool("disable_dms", false),
                allowBots = str("allow_bots")?.lowercase()?.trim() ?: SLACK_ALLOW_BOTS_NONE,
                reactions = bool("reactions", true),
                mentionPatterns = patterns(),
                unfurlLinks = (extra["unfurl_links"] as? Boolean)
                    ?: extra["unfurl_links"]?.toString()?.lowercase()?.let { it in setOf("1", "true", "yes", "on") },
                unfurlMedia = (extra["unfurl_media"] as? Boolean)
                    ?: extra["unfurl_media"]?.toString()?.lowercase()?.let { it in setOf("1", "true", "yes", "on") },
                replyBroadcast = bool("reply_broadcast", false),
                richBlocks = bool("rich_blocks", false),
                markdownBlocks = bool("markdown_blocks", false),
                maxAttachmentBytes = long("max_attachment_bytes", 32L * 1024 * 1024),
                channelSkillBindings = skillBindings(),
                channelPrompts = prompts(),
                proxyUrl = str("proxy_url"),
                extra = extra
            )
        }
    }
}

/** Adapter haal — gateway ko dikhta hai. */
enum class SlackConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/** Asal `classify_connect_exception` ka natija. */
data class SlackConnectError(val code: String, val message: String, val retryable: Boolean)
