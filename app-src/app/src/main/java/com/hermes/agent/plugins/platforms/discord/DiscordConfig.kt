package com.hermes.agent.plugins.platforms.discord

import java.io.File

// Discord adapter config — asal `plugins/platforms/discord/adapter.py`
// (`DiscordAdapter.__init__`, `plugin.yaml`) + `ConfigDefaults.kt` ke
// `discord` section ka Android roop.
//
// Asal discord.py par chalta hai; Android par koi discord.py nahi —
// Discord Gateway websocket + REST API seedha OkHttp se chalti hai
// (`DiscordGateway` + `DiscordApiClient`). Token sirf Keystore/config
// se aata hai — kabhi code me nahi likha jata.

/** Asal `MAX_MESSAGE_LENGTH` — Discord text cap 2000 chars. */
const val DISCORD_MAX_MESSAGE_LENGTH = 2000

/** Asal `_SPLIT_THRESHOLD` — iske paas split karo. */
const val DISCORD_SPLIT_THRESHOLD = 1900

/** Asal `MAX_SPLIT_MESSAGES` — ek jawab me zyada se zyada 8 tukde (#86581). */
const val DISCORD_MAX_SPLIT_MESSAGES = 8

/** Discord REST API base — asal discord.py `discord.http` ka base. */
const val DISCORD_API_BASE = "https://discord.com/api/v10"

/** Discord Gateway websocket — `?v=10&encoding=json`. */
const val DISCORD_GATEWAY_URL = "wss://gateway.discord.gg/?v=10&encoding=json"

/** Asal `VALID_THREAD_AUTO_ARCHIVE_MINUTES`. */
val DISCORD_VALID_THREAD_AUTO_ARCHIVE_MINUTES = setOf(60, 1440, 4320, 10080)

/** Asal `_DISCORD_MAX_APP_COMMANDS` — ek app par 100 slash commands. */
const val DISCORD_MAX_APP_COMMANDS = 100

/** Asal `_DISCORD_COMMAND_SYNC_MUTATION_INTERVAL_SECONDS` — sync ke beech 4.5s. */
const val DISCORD_COMMAND_SYNC_MUTATION_INTERVAL_SECONDS = 4.5

/** Asal `_DISCORD_COMMAND_SYNC_MAX_RATE_LIMIT_SLEEP_SECONDS` — 429 par zyada se zyada 30s. */
const val DISCORD_COMMAND_SYNC_MAX_RATE_LIMIT_SLEEP_SECONDS = 30.0

/** Asal `_DISCORD_DEFAULT_UPLOAD_LIMIT_BYTES` — 20 MiB (Sep 3 2026 se). */
const val DISCORD_DEFAULT_UPLOAD_LIMIT_BYTES = 20L * 1024 * 1024

/** Asal `VOICE_TIMEOUT` — voice auto-disconnect, 300s idle (0 = band). */
const val DISCORD_VOICE_TIMEOUT_SECONDS = 300

/** Asal `PLAYBACK_TIMEOUT` — ek playback ke liye kam se kam 120s. */
const val DISCORD_PLAYBACK_TIMEOUT_SECONDS = 120

/** Asal `PLAYBACK_TIMEOUT_PADDING` — playback limit par 30s jodo. */
const val DISCORD_PLAYBACK_TIMEOUT_PADDING_SECONDS = 30

/** Asal `_text_batch_delay_seconds` default — 0.6s. */
const val DISCORD_TEXT_BATCH_DELAY_SECONDS = 0.6

/** Asal `_text_batch_split_delay_seconds` default — 2.0s. */
const val DISCORD_TEXT_BATCH_SPLIT_DELAY_SECONDS = 2.0

/** Asal `_POLLING_STALL_TIMEOUT` jaisa — gateway liveness probe interval 15s. */
const val DISCORD_LIVENESS_INTERVAL_SECONDS = 15.0

/** Asal liveness failure threshold — 2 lagatar fail par fatal. */
const val DISCORD_LIVENESS_FAILURE_THRESHOLD = 2

/** Asal heartbeat ACK zyada se zyada purana — 60s. */
const val DISCORD_HEARTBEAT_ACK_MAX_AGE_SECONDS = 60.0

/** Asal max latency — 30s. */
const val DISCORD_MAX_LATENCY_SECONDS = 30.0

/** Asal event silence bound — 4h (#109521). */
const val DISCORD_EVENT_MAX_SILENCE_SECONDS = 14400.0

/** Asal ready timeout — 0 = band; upar se aata hai. */
const val DISCORD_READY_TIMEOUT_SECONDS = 0.0

/** Asal `DISCORD_APP_COMMAND_TEXT_LIMIT` — description/choice 100 UTF-16 units. */
const val DISCORD_APP_COMMAND_TEXT_LIMIT = 100

/** Asal `_DISCORD_SELECT_MAX_OPTIONS` — ek select me 25 options. */
const val DISCORD_SELECT_MAX_OPTIONS = 25

/** Asal `_DISCORD_SELECT_MAX_ROWS` — ek view me 5 rows. */
const val DISCORD_SELECT_MAX_ROWS = 5

/** Asal embed title cap — 256 chars. */
const val DISCORD_EMBED_TITLE_LIMIT = 256

/** Asal button label cap — 80 chars. */
const val DISCORD_BUTTON_LABEL_LIMIT = 80

/** Asal image redirect statuses + max redirects. */
val DISCORD_IMAGE_REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
const val DISCORD_IMAGE_MAX_REDIRECTS = 10

/** Asal `_DISCORD_COMMAND_SYNC_POLICIES`. */
val DISCORD_COMMAND_SYNC_POLICIES = setOf("safe", "bulk", "off")

/** Discord gateway intents — asal `connect()` wale (discord.py `Intents`). */
object DiscordIntents {
    const val GUILDS = 1
    const val GUILD_MEMBERS = 1 shl 1
    const val GUILD_VOICE_STATES = 1 shl 7
    const val GUILD_MESSAGES = 1 shl 9
    const val DIRECT_MESSAGES = 1 shl 12
    const val MESSAGE_CONTENT = 1 shl 15

    /** Asal default intents — members sirf jab allowlist ko lookup chahiye. */
    fun default(needMembers: Boolean): Int {
        var bits = GUILDS or GUILD_MESSAGES or DIRECT_MESSAGES or MESSAGE_CONTENT or GUILD_VOICE_STATES
        if (needMembers) bits = bits or GUILD_MEMBERS
        return bits
    }
}

/** Asal `_get_allow_bots` modes — none / mentions / all. */
const val DISCORD_ALLOW_BOTS_NONE = "none"
const val DISCORD_ALLOW_BOTS_MENTIONS = "mentions"
const val DISCORD_ALLOW_BOTS_ALL = "all"

/** Asal reply threading modes — off / first (default) / all. */
const val DISCORD_REPLY_TO_MODE_FIRST = "first"

/** Adapter config — asal `PlatformConfig.extra` + env wale keys. */
data class DiscordAdapterConfig(
    /** Bot token — Keystore/config se; kabhi code me nahi likha jata. */
    val token: String,
    /** Allowlist — `DISCORD_ALLOWED_USERS` CSV (username bhi ho sakte hain). */
    val allowedUsersCsv: String? = null,
    /** `DISCORD_ALLOWED_ROLES` — comma-separated role IDs; koi bhi match chalega. */
    val allowedRolesCsv: String? = null,
    val allowAllUsers: Boolean = false,
    /** Gateway-level allow-all (asal `GATEWAY_ALLOW_ALL_USERS`). */
    val gatewayAllowAllUsers: Boolean = false,
    /** Gateway-level allowed users (asal `GATEWAY_ALLOWED_USERS`). */
    val gatewayAllowedUsersCsv: String? = null,
    /** Cron/notification delivery ka default channel. */
    val homeChannel: String? = null,
    val homeChannelName: String? = null,
    /** `DISCORD_ALLOWED_CHANNELS` — sirf in channels me jawab. */
    val allowedChannelsCsv: String? = null,
    /** `DISCORD_IGNORED_CHANNELS` — in channels me kabhi jawab nahi. */
    val ignoredChannelsCsv: String? = null,
    /** `DISCORD_NO_THREAD_CHANNELS` — yahan auto-thread nahi. */
    val noThreadChannelsCsv: String? = null,
    /** `DISCORD_FREE_RESPONSE_CHANNELS` — yahan @mention ke bina jawab. */
    val freeResponseChannelsCsv: String? = null,
    /** Server channel me @mention zaroori (asal default true). */
    val requireMention: Boolean = true,
    /** @mention par auto-thread banao (asal default true). */
    val autoThread: Boolean = true,
    /** Free-response channel bhi auto-thread kare (asal default false). */
    val freeResponseAutoThread: Boolean = false,
    /** Thread me bhi @mention zaroori (asal default false). */
    val threadRequireMention: Boolean = false,
    /** Bot ko inline @mention chahiye (asal default true). */
    val botsRequireInlineMention: Boolean = true,
    /** `DISCORD_ALLOW_BOTS` — none (default) / mentions / all. */
    val allowBots: String = DISCORD_ALLOW_BOTS_NONE,
    /** History backfill on/off + limit (asal default true / 50). */
    val historyBackfill: Boolean = true,
    val historyBackfillLimit: Int = 50,
    /** Reactions on/off (asal default true). */
    val reactions: Boolean = true,
    /** Per-attachment byte cap — 0 = unlimited; default 32 MiB. */
    val maxAttachmentBytes: Long = 32L * 1024 * 1024,
    /** DM me role auth ke liye guild (asal `discord.dm_role_auth_guild`). */
    val dmRoleAuthGuild: String? = null,
    /** Approval prompts me user ko @mention karo (asal default false). */
    val approvalMentions: Boolean = false,
    /** Reply threading — off / first (default) / all. */
    val replyToMode: String = DISCORD_REPLY_TO_MODE_FIRST,
    /** Slash commands on/off (asal default true). */
    val slashCommands: Boolean = true,
    /** Command sync policy — safe (default) / bulk / off. */
    val commandSyncPolicy: String = "safe",
    /** Text batching delays. */
    val textBatchDelaySeconds: Double = DISCORD_TEXT_BATCH_DELAY_SECONDS,
    val textBatchSplitDelaySeconds: Double = DISCORD_TEXT_BATCH_SPLIT_DELAY_SECONDS,
    /** Liveness probe knobs. */
    val livenessIntervalSeconds: Double = DISCORD_LIVENESS_INTERVAL_SECONDS,
    val livenessFailureThreshold: Int = DISCORD_LIVENESS_FAILURE_THRESHOLD,
    val heartbeatAckMaxAgeSeconds: Double = DISCORD_HEARTBEAT_ACK_MAX_AGE_SECONDS,
    val maxLatencySeconds: Double = DISCORD_MAX_LATENCY_SECONDS,
    val eventMaxSilenceSeconds: Double = DISCORD_EVENT_MAX_SILENCE_SECONDS,
    /** Voice timeouts. */
    val voiceTimeoutSeconds: Int = DISCORD_VOICE_TIMEOUT_SECONDS,
    val playbackTimeoutSeconds: Int = DISCORD_PLAYBACK_TIMEOUT_SECONDS,
    /** Missed-message backfill (asal default band). */
    val missedMessageBackfillEnabled: Boolean = false,
    val missedMessageBackfillChannelsCsv: String? = null,
    val missedMessageBackfillWindowSeconds: Double = 3600.0,
    val missedMessageBackfillLimit: Int = 100,
    val missedMessageBackfillMaxDispatches: Int = 25,
    val missedMessageBackfillMaxAttempts: Int = 3,
    /** Channel skill bindings — `{channel_id: [skill...]}` (config se). */
    val channelSkillBindings: Map<String, List<String>> = emptyMap(),
    /** Per-channel prompts — `{channel_id: prompt}` (config se). */
    val channelPrompts: Map<String, String> = emptyMap(),
    /** Proxy URL (asal `DISCORD_PROXY`). */
    val proxyUrl: String? = null,
    /** Media download dir — null = cache dir (HermesApp deta hai). */
    val mediaCacheDir: File? = null,
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.discord`
         * section + Keystore token se banata hai. ConfigDefaults ke
         * `discord` section ke keys yahin padhe jate hain.
         */
        fun fromExtra(token: String, extra: Map<String, Any?>): DiscordAdapterConfig {
            fun bool(key: String, default: Boolean): Boolean =
                (extra[key] as? Boolean) ?: (extra[key]?.toString()?.toBooleanStrictOrNull() ?: default)
            fun str(key: String): String? = extra[key]?.toString()?.ifBlank { null }
            fun long(key: String, default: Long): Long =
                extra[key]?.toString()?.toLongOrNull() ?: default
            fun int(key: String, default: Int): Int =
                extra[key]?.toString()?.toIntOrNull() ?: default
            fun double(key: String, default: Double): Double =
                extra[key]?.toString()?.toDoubleOrNull() ?: default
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
            val backfill = extra["missed_message_backfill"] as? Map<*, *>
            return DiscordAdapterConfig(
                token = token,
                allowedUsersCsv = str("allowed_users") ?: str("DISCORD_ALLOWED_USERS"),
                allowedRolesCsv = str("allowed_roles") ?: str("DISCORD_ALLOWED_ROLES"),
                allowAllUsers = bool("allow_all_users", false),
                gatewayAllowAllUsers = bool("gateway_allow_all_users", false),
                gatewayAllowedUsersCsv = str("gateway_allowed_users") ?: str("GATEWAY_ALLOWED_USERS"),
                homeChannel = str("home_channel") ?: str("DISCORD_HOME_CHANNEL"),
                homeChannelName = str("home_channel_name") ?: str("DISCORD_HOME_CHANNEL_NAME"),
                allowedChannelsCsv = str("allowed_channels") ?: str("DISCORD_ALLOWED_CHANNELS"),
                ignoredChannelsCsv = str("ignored_channels") ?: str("DISCORD_IGNORED_CHANNELS"),
                noThreadChannelsCsv = str("no_thread_channels") ?: str("DISCORD_NO_THREAD_CHANNELS"),
                freeResponseChannelsCsv = str("free_response_channels") ?: str("DISCORD_FREE_RESPONSE_CHANNELS"),
                requireMention = bool("require_mention", true),
                autoThread = bool("auto_thread", true),
                freeResponseAutoThread = bool("free_response_auto_thread", false),
                threadRequireMention = bool("thread_require_mention", false),
                botsRequireInlineMention = bool("bots_require_inline_mention", true),
                allowBots = str("allow_bots")?.lowercase()?.trim() ?: DISCORD_ALLOW_BOTS_NONE,
                historyBackfill = bool("history_backfill", true),
                historyBackfillLimit = int("history_backfill_limit", 50),
                reactions = bool("reactions", true),
                maxAttachmentBytes = long("max_attachment_bytes", 32L * 1024 * 1024),
                dmRoleAuthGuild = str("dm_role_auth_guild"),
                approvalMentions = bool("approval_mentions", false),
                replyToMode = str("reply_to_mode") ?: DISCORD_REPLY_TO_MODE_FIRST,
                slashCommands = bool("slash_commands", true),
                commandSyncPolicy = str("command_sync_policy") ?: "safe",
                textBatchDelaySeconds = double("text_batch_delay_seconds", DISCORD_TEXT_BATCH_DELAY_SECONDS),
                textBatchSplitDelaySeconds = double("text_batch_split_delay_seconds", DISCORD_TEXT_BATCH_SPLIT_DELAY_SECONDS),
                livenessIntervalSeconds = double("websocket_liveness_interval_seconds", DISCORD_LIVENESS_INTERVAL_SECONDS),
                livenessFailureThreshold = int("websocket_liveness_failure_threshold", DISCORD_LIVENESS_FAILURE_THRESHOLD),
                heartbeatAckMaxAgeSeconds = double("websocket_heartbeat_ack_max_age_seconds", DISCORD_HEARTBEAT_ACK_MAX_AGE_SECONDS),
                maxLatencySeconds = double("websocket_max_latency_seconds", DISCORD_MAX_LATENCY_SECONDS),
                eventMaxSilenceSeconds = double("websocket_event_max_silence_seconds", DISCORD_EVENT_MAX_SILENCE_SECONDS),
                voiceTimeoutSeconds = int("voice_channel_inactivity_timeout_seconds", DISCORD_VOICE_TIMEOUT_SECONDS),
                playbackTimeoutSeconds = int("playback_timeout_seconds", DISCORD_PLAYBACK_TIMEOUT_SECONDS),
                missedMessageBackfillEnabled = (backfill?.get("enabled") as? Boolean)
                    ?: (backfill?.get("enabled")?.toString()?.lowercase() in setOf("true", "1", "yes", "on")),
                missedMessageBackfillChannelsCsv = backfill?.get("channels")?.toString(),
                missedMessageBackfillWindowSeconds = backfill?.get("window_seconds")?.toString()?.toDoubleOrNull() ?: 3600.0,
                missedMessageBackfillLimit = backfill?.get("limit")?.toString()?.toIntOrNull() ?: 100,
                missedMessageBackfillMaxDispatches = backfill?.get("max_dispatches")?.toString()?.toIntOrNull() ?: 25,
                missedMessageBackfillMaxAttempts = backfill?.get("max_attempts")?.toString()?.toIntOrNull() ?: 3,
                channelSkillBindings = skillBindings(),
                channelPrompts = prompts(),
                proxyUrl = str("proxy_url") ?: str("DISCORD_PROXY"),
                extra = extra
            )
        }
    }
}

/** Adapter haal — gateway ko dikhta hai. */
enum class DiscordConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/** Asal `classify_connect_exception` ka natija. */
data class DiscordConnectError(val code: String, val message: String, val retryable: Boolean)
