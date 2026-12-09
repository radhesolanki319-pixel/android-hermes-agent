package com.hermes.agent.gateway.platforms.signal

import com.hermes.agent.messaging.AuthzAdapterPolicy
import com.hermes.agent.plugins.platforms.csvToSet
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.truthyValue

// Signal adapter config — asal `gateway/platforms/signal.py`
// (`SignalAdapter.__init__`, `validate_signal_config`,
// `check_signal_requirements`) ka Android roop.
//
// Transport (asal jaisa hi, badla nahi): signal-cli ka apna HTTP
// daemon (`signal-cli daemon --http 127.0.0.1:8080`) — inbound SSE
// (`GET /api/v1/events?account=...`), outbound JSON-RPC 2.0
// (`POST /api/v1/rpc`), health (`GET /api/v1/check`). Yeh
// signal-cli-rest-api project NAHI hai; endpoints signal-cli ke
// apne HTTP mode ke hain.
//
// Android form — seedhi baat: signal-cli binary phone par NAHI
// chal sakta, isliye daemon kisi doosre host (PC/server, hamesha
// on) par chalta hai aur yeh adapter usse HTTP client ki tarah
// judta hai (`httpUrl` us host ka URL hai). Phone par sirf client
// hai; koi CLI, koi local daemon, koi shell command nahi.
// Attachment wale `send` RPC me file path daemon host par hona
// chahiye — phone ki local file ka path daemon ko nahi dikhta
// (dekho SignalAdapter KDoc, "Attachment wali seema").
//
// Secret/config — token/secret kabhi code me nahi: `httpUrl` aur
// `account` user-saved config/Keystore se aate hain (HermesApp
// wiring). Neeche wale env var NAAM sirf asal ke config keys hain
// (gateway `config.yaml` / `.env` se aane par HermesApp inhe
// `extra` me bharta hai); adapter khud `System.getenv` nahi
// padhta — Android me `.env` nahi hota aur multiplex me doosre
// profile ka secret udhaar lena fail-closed niyam ke khilaf hai
// (asal `_shared.get_scoped_secret` wahi karta hai).

/** Asal `SIGNAL_HTTP_URL` — signal-cli HTTP daemon ka base URL. */
const val SIGNAL_ENV_HTTP_URL = "SIGNAL_HTTP_URL"

/** Asal `SIGNAL_ACCOUNT` — Signal account (phone number, E.164). */
const val SIGNAL_ENV_ACCOUNT = "SIGNAL_ACCOUNT"

/** Asal `SIGNAL_ALLOWED_USERS` — DM allowlist CSV; `*` = sab khula. */
const val SIGNAL_ENV_ALLOWED_USERS = "SIGNAL_ALLOWED_USERS"

/** Asal `SIGNAL_GROUP_ALLOWED_USERS` — group policy CSV; khaali = group band. */
const val SIGNAL_ENV_GROUP_ALLOWED_USERS = "SIGNAL_GROUP_ALLOWED_USERS"

/** Asal `SIGNAL_REQUIRE_MENTION` — group me bot ka @mention zaroori ho. */
const val SIGNAL_ENV_REQUIRE_MENTION = "SIGNAL_REQUIRE_MENTION"

/** Asal `SIGNAL_REACTIONS` — processing reactions (👀/✅/❌) on/off. */
const val SIGNAL_ENV_REACTIONS = "SIGNAL_REACTIONS"

/** Asal `SIGNAL_MAX_ATTACHMENT_SIZE` — 100 MB. */
const val SIGNAL_MAX_ATTACHMENT_SIZE_BYTES: Long = 100L * 1024 * 1024

/** Asal `MAX_MESSAGE_LENGTH` — Signal message size limit, 8000. */
const val SIGNAL_MAX_MESSAGE_LENGTH = 8000

/** Asal `SSE_RETRY_DELAY_INITIAL` — SSE reconnect pehli wait, 2s. */
const val SIGNAL_SSE_RETRY_DELAY_INITIAL_SECONDS = 2.0

/** Asal `SSE_RETRY_DELAY_MAX` — SSE reconnect cap, 60s. */
const val SIGNAL_SSE_RETRY_DELAY_MAX_SECONDS = 60.0

/** Asal `HEALTH_CHECK_INTERVAL` — health monitor tick, 30s. */
const val SIGNAL_HEALTH_CHECK_INTERVAL_SECONDS = 30L

/** Asal `HEALTH_CHECK_STALE_THRESHOLD` — itne second bina SSE activity ke chinta, 120s. */
const val SIGNAL_HEALTH_CHECK_STALE_THRESHOLD_SECONDS = 120L

/** Asal `_max_recent_timestamps` — echo-filter LRU cap, 512. */
const val SIGNAL_RECENT_SENT_TIMESTAMPS_CAP = 512

/** Asal `_recent_sent_ttl_seconds` — echo-filter TTL, 300s. */
const val SIGNAL_RECENT_SENT_TTL_SECONDS = 300.0

/** Asal `_max_sent_message_timestamps` — quote-match cache cap, 500. */
const val SIGNAL_SENT_MESSAGE_TIMESTAMPS_CAP = 500

/** Asal `MAX_MESSAGE_LENGTH` — `splits_long_messages = True`. */
const val SIGNAL_SPLITS_LONG_MESSAGES = true

/** Asal `SUPPORTS_MESSAGE_EDITING = False` — Signal me edit API nahi hai. */
const val SIGNAL_SUPPORTS_MESSAGE_EDITING = false

/**
 * Adapter config — asal `PlatformConfig.extra` + scoped env wale keys.
 *
 * @param httpUrl signal-cli daemon ka base URL (default asal jaisa
 *   `http://127.0.0.1:8080` — Android par yeh sidecar host ka URL
 *   hota hai, localhost nahi).
 * @param account Signal account (E.164 phone number).
 * @param ignoreStories asal default True — story messages ignore.
 * @param requireMention group me bot ka @mention zaroori (asal
 *   default False — Telegram se ulta, dhyaan rakho).
 * @param dmAllowFrom DM allowlist — asal `SIGNAL_ALLOWED_USERS`
 *   (default `*` = khula). Adapter khud DM drop NAHI karta (asal
 *   me run.py ka auth gate karta hai); yeh set reaction hook aur
 *   authz policy seam ke liye hai.
 * @param groupAllowFrom group policy — asal
 *   `SIGNAL_GROUP_ALLOWED_USERS`: khaali = saare group band; IDs =
 *   sirf woh group; `*` = saare group. Adapter khud lagata hai.
 * @param reactionsEnabled asal `SIGNAL_REACTIONS` (default True).
 * @param ignoreAttachments asal `ignore_attachments` (default False).
 * @param extra poora `extra` map (authz policy seam ke liye).
 */
data class SignalAdapterConfig(
    val httpUrl: String,
    val account: String,
    val ignoreStories: Boolean = true,
    val requireMention: Boolean = false,
    val dmAllowFrom: Set<String> = setOf("*"),
    val groupAllowFrom: Set<String> = emptySet(),
    val reactionsEnabled: Boolean = true,
    val ignoreAttachments: Boolean = false,
    val extra: Map<String, Any?> = emptyMap()
) {
    /** Asal `_account_normalized` — account trim kiya hua. */
    val accountNormalized: String get() = account.trim()

    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.signal`
         * section + Keystore/config se banata hai. Env-over-YAML
         * precedence asal `extra_or_secret` jaisa: `extra` me di gayi
         * value pehle, warna default.
         */
        fun fromExtra(
            httpUrl: String,
            account: String,
            extra: Map<String, Any?> = emptyMap()
        ): SignalAdapterConfig {
            val dmRaw = extraString(extra, "allowed_users", SIGNAL_ENV_ALLOWED_USERS)
            val groupRaw = extraString(extra, "group_allowed_users", SIGNAL_ENV_GROUP_ALLOWED_USERS)
            return SignalAdapterConfig(
                httpUrl = extraString(extra, "http_url", SIGNAL_ENV_HTTP_URL) ?: httpUrl,
                account = extraString(extra, "account", SIGNAL_ENV_ACCOUNT) ?: account,
                ignoreStories = extraBool(extra, "ignore_stories", true),
                requireMention = extra["require_mention"] as? Boolean
                    ?: truthyValue(extraString(extra, "require_mention", SIGNAL_ENV_REQUIRE_MENTION)),
                dmAllowFrom = dmRaw?.let { csvToSet(it) }?.takeIf { it.isNotEmpty() } ?: setOf("*"),
                groupAllowFrom = groupRaw?.let { csvToSet(it) } ?: emptySet(),
                reactionsEnabled = extra["reactions"] as? Boolean
                    ?: extraString(extra, "reactions", SIGNAL_ENV_REACTIONS)
                        ?.let { it.trim().lowercase() !in setOf("false", "0", "no") } ?: true,
                ignoreAttachments = extraBool(extra, "ignore_attachments", false),
                extra = extra
            )
        }
    }
}

/**
 * Asal `check_signal_requirements()` — hamesha True (koi native
 * dependency nahi; sirf HTTP client chahiye jo OkHttp se hai).
 */
fun checkSignalRequirements(): Boolean = true

/**
 * Asal `validate_signal_config(config)` — http_url + account dono
 * hon toh True.
 */
fun validateSignalConfig(config: SignalAdapterConfig): Boolean =
    config.httpUrl.trim().isNotEmpty() && config.account.trim().isNotEmpty()

/**
 * Signal ki authz policy — `MessagingAuthorizer` ka
 * `AuthzAdapterPolicy` seam (asal `authz_mixin.py` + pairing map,
 * jisme `signal` → `SIGNAL_ALLOWED_USERS` pehle se hai).
 *
 * Dhyaan rakho: DM auth asal me gateway runner ka kaam hai, adapter
 * ka nahi — isliye `enforcesOwnAccessPolicy = false`. Group policy
 * adapter khud lagata hai (`isGroupAllowed`), DM allowlist yahan
 * sirf policy seam + reaction gate ke liye hai.
 */
class SignalAuthzPolicy(private val config: SignalAdapterConfig) : AuthzAdapterPolicy {
    override fun policy(kind: String): String = when (kind.lowercase()) {
        "dm" -> when {
            "*" in config.dmAllowFrom -> "open"
            config.dmAllowFrom.isNotEmpty() -> "allowlist"
            else -> ""
        }
        "group" -> when {
            config.groupAllowFrom.isEmpty() -> "disabled"
            "*" in config.groupAllowFrom -> "open"
            else -> "allowlist"
        }
        else -> ""
    }

    override val enforcesOwnAccessPolicy: Boolean = false
    override val authorizationIsUpstream: Boolean = false
    override val extra: Map<String, Any?> = config.extra
    override val groups: Any? = null

    /** Asal `_is_dm_allowed` jaisa — `*` ya list me ho toh True. */
    override fun isDmAllowed(userId: String): Boolean =
        "*" in config.dmAllowFrom || userId in config.dmAllowFrom

    override fun resolvedAllowlistUserIds(): Set<String> = emptySet()
    override fun normalizeUserId(entry: String): String? = null
    override val allowedUsersEnv: String = SIGNAL_ENV_ALLOWED_USERS
    override val allowAllEnv: String = "SIGNAL_ALLOW_ALL_USERS"
    override val trustedInbound: Boolean = false
}
