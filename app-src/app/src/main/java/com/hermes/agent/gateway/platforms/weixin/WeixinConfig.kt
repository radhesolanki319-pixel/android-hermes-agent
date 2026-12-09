package com.hermes.agent.gateway.platforms.weixin

import com.hermes.agent.plugins.platforms.csvToSet
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraDouble
import com.hermes.agent.plugins.platforms.extraInt
import java.io.File

// Weixin adapter config — asal `gateway/platforms/weixin.py`
// (`WeixinAdapter.__init__`, 1243 lines) ka Android roop.
//
// ASAL TRANSPORT (dhyaan se padho — ye WeChat Official Account ya
// Work WeChat NAHI hai, aur isme koi XML / SHA1 signature check
// NAHI hota):
//  - WeChat PERSONAL account, Tencent ke iLink Bot API se:
//    `https://ilinkai.weixin.qq.com` (`ilink/bot/*`).
//  - Inbound: `ilink/bot/getupdates` long-poll (35s), `msgs` me
//    `item_list` wale message; koi webhook / public endpoint nahi.
//  - Login: `ilink/bot/get_bot_qrcode` + `get_qrcode_status` se QR
//    scan — isse `ilink_bot_id` (account_id) + `bot_token` milta hai.
//  - Outbound: `ilink/bot/sendmessage`; har reply me peer ka latest
//    `context_token` echo karna LAZMI hai, warna iLink send mana
//    kar deta hai (`-14` / `-2` stale-session).
//  - Media: AES-128-ECB encrypted CDN
//    (`novac2c.cdn.weixin.qq.com/c2c`) — `getuploadurl` se upload
//    URL, phir ciphertext POST, `x-encrypted-param` wapas.
//  - Auth: Bearer bot token + per-peer context_token; DM/group
//    policy `OwnAccessPolicyMixin` jaisi (neeche dekho).
//
// Android form: sirf HTTPS client (OkHttp) — koi desktop binary,
// koi local server, koi webhook socket phone par nahi chahiye.
// Polling loop foreground service ke andar chalta hai (Telegram
// precedent); WorkManager long-poll ke liye sahi nahi.
// Token/secret kabhi code me nahi — sirf user-saved config/Keystore se.

/** iLink API base — asal `ILINK_BASE_URL`. */
const val WEIXIN_ILINK_BASE_URL = "https://ilinkai.weixin.qq.com"

/** Media CDN base — asal `WEIXIN_CDN_BASE_URL`. */
const val WEIXIN_CDN_BASE_URL = "https://novac2c.cdn.weixin.qq.com/c2c"

/** iLink app id — asal `ILINK_APP_ID`. */
const val WEIXIN_ILINK_APP_ID = "bot"

/** Channel version — har POST body ke `base_info` me jata hai. */
const val WEIXIN_CHANNEL_VERSION = "2.2.0"

/** Client version — asal `(2 << 16) | (2 << 8) | 0` = 131584. */
const val WEIXIN_ILINK_APP_CLIENT_VERSION = (2 shl 16) or (2 shl 8) or 0

/** Endpoints — asal `EP_*`. */
const val WEIXIN_EP_GET_UPDATES = "ilink/bot/getupdates"
const val WEIXIN_EP_SEND_MESSAGE = "ilink/bot/sendmessage"
const val WEIXIN_EP_SEND_TYPING = "ilink/bot/sendtyping"
const val WEIXIN_EP_GET_CONFIG = "ilink/bot/getconfig"
const val WEIXIN_EP_GET_UPLOAD_URL = "ilink/bot/getuploadurl"
const val WEIXIN_EP_GET_BOT_QR = "ilink/bot/get_bot_qrcode"
const val WEIXIN_EP_GET_QR_STATUS = "ilink/bot/get_qrcode_status"

/** Timeout (ms) — asal `LONG_POLL_TIMEOUT_MS` etc. */
const val WEIXIN_LONG_POLL_TIMEOUT_MS = 35_000
const val WEIXIN_API_TIMEOUT_MS = 15_000
const val WEIXIN_CONFIG_TIMEOUT_MS = 10_000
const val WEIXIN_QR_TIMEOUT_MS = 35_000

/** Poll fail streak — asal `MAX_CONSECUTIVE_FAILURES` 3. */
const val WEIXIN_MAX_CONSECUTIVE_FAILURES = 3

/** Poll retry/backoff (seconds) — asal `RETRY_DELAY_SECONDS` / `BACKOFF_DELAY_SECONDS`. */
const val WEIXIN_RETRY_DELAY_SECONDS = 2L
const val WEIXIN_BACKOFF_DELAY_SECONDS = 30L

/** Session expired errcode — asal `SESSION_EXPIRED_ERRCODE` (-14). */
const val WEIXIN_SESSION_EXPIRED_ERRCODE = -14

/** Rate-limit / stale-session errcode — asal `RATE_LIMIT_ERRCODE` (-2). */
const val WEIXIN_RATE_LIMIT_ERRCODE = -2

/** Message dedup TTL (seconds) — asal `MESSAGE_DEDUP_TTL_SECONDS` 300. */
const val WEIXIN_MESSAGE_DEDUP_TTL_SECONDS = 300L

/** `getuploadurl` media_type — asal `MEDIA_*`. */
const val WEIXIN_MEDIA_IMAGE = 1
const val WEIXIN_MEDIA_VIDEO = 2
const val WEIXIN_MEDIA_FILE = 3
const val WEIXIN_MEDIA_VOICE = 4

/** `item_list` entry type — asal `ITEM_*`. */
const val WEIXIN_ITEM_TEXT = 1
const val WEIXIN_ITEM_IMAGE = 2
const val WEIXIN_ITEM_VOICE = 3
const val WEIXIN_ITEM_FILE = 4
const val WEIXIN_ITEM_VIDEO = 5

/** Outbound message shape — asal `MSG_TYPE_BOT` / `MSG_STATE_FINISH` (dono 2). */
const val WEIXIN_MSG_TYPE_BOT = 2
const val WEIXIN_MSG_STATE_FINISH = 2

/** Typing status — asal `TYPING_START` / `TYPING_STOP` (1 / 2). */
const val WEIXIN_TYPING_START = 1
const val WEIXIN_TYPING_STOP = 2

/** Max message length — asal `MAX_MESSAGE_LENGTH` 2000 (Weixin `splits_long_messages`). */
const val WEIXIN_MAX_MESSAGE_LENGTH = 2000

/** Chunk threshold — asal `_SPLIT_THRESHOLD` 1800 (iLink ~2048 par kaat-ta hai). */
const val WEIXIN_SPLIT_THRESHOLD = 1800

/** Copy-friendly wrap width — asal `WEIXIN_COPY_LINE_WIDTH` 120. */
const val WEIXIN_COPY_LINE_WIDTH = 120

/** Session-expired pause (seconds) — asal poll loop me 600s. */
const val WEIXIN_SESSION_EXPIRED_PAUSE_SECONDS = 600L

/** Typing ticket TTL (seconds) — asal `TypingTicketCache` 600. */
const val WEIXIN_TYPING_TICKET_TTL_SECONDS = 600L

/** QR login — asal `qr_login` defaults: bot_type "3", timeout 480s, max 3 refresh. */
const val WEIXIN_QR_DEFAULT_BOT_TYPE = "3"
const val WEIXIN_QR_DEFAULT_TIMEOUT_SECONDS = 480L
const val WEIXIN_QR_MAX_REFRESH = 3

/** QR poll interval — asal loop me 1s. */
const val WEIXIN_QR_POLL_INTERVAL_MS = 1000L

/** Media download timeout (seconds) — asal `_INBOUND_MEDIA`: image 30, video 120, file/voice 60. */
const val WEIXIN_MEDIA_DOWNLOAD_IMAGE_SECONDS = 30.0
const val WEIXIN_MEDIA_DOWNLOAD_VIDEO_SECONDS = 120.0
const val WEIXIN_MEDIA_DOWNLOAD_FILE_SECONDS = 60.0
const val WEIXIN_MEDIA_DOWNLOAD_VOICE_SECONDS = 60.0

/** CDN upload timeout (seconds) — asal `_upload_ciphertext` 120. */
const val WEIXIN_CDN_UPLOAD_TIMEOUT_SECONDS = 120.0

/** Media download timeout (seconds) — asal `_download_bytes` default 60. */
const val WEIXIN_DOWNLOAD_TIMEOUT_SECONDS = 60.0

/** `.silk` voice item fields — asal `_send_file` me set hote hain. */
const val WEIXIN_SILK_ENCODE_TYPE = 6
const val WEIXIN_SILK_SAMPLE_RATE = 24000
const val WEIXIN_SILK_BITS_PER_SAMPLE = 16

/** Media URL allowlist — asal `_WEIXIN_CDN_ALLOWLIST` (SSRF rokne ke liye). */
val WEIXIN_CDN_ALLOWLIST: Set<String> = setOf(
    "novac2c.cdn.weixin.qq.com",
    "ilinkai.weixin.qq.com",
    "wx.qlogo.cn",
    "thirdwx.qlogo.cn",
    "res.wx.qq.com",
    "mmbiz.qpic.cn",
    "mmbiz.qlogo.cn"
)

/** Outbound voice/image/video extensions — asal `_OUTBOUND_BY_EXT` (`.m2a` nahi). */
val WEIXIN_VOICE_EXTS: Set<String> = setOf(".ogg", ".opus", ".mp3", ".wav", ".m4a", ".flac")
val WEIXIN_VIDEO_EXTS: Set<String> = setOf(
    ".mp4", ".mov", ".avi", ".mkv", ".webm", ".m4v", ".3gp", ".flv", ".wmv", ".mpg", ".mpeg"
)
val WEIXIN_IMAGE_EXTS: Set<String> = setOf(
    ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic", ".heif", ".tiff", ".svg"
)

/** Seedha image bhejne wale extensions — asal `_DIRECT_IMAGE_EXTS`. */
val WEIXIN_DIRECT_IMAGE_EXTS: Set<String> = setOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp")

/** Gateway me is adapter ka id — asal `Platform.WEIXIN`. */
const val WEIXIN_PLATFORM_ID = "weixin"

/** Config section — asal `platforms.weixin`. */
const val WEIXIN_CONFIG_SECTION = "platforms.weixin"

/** Scoped secret prefix — asal `ALLOW_ALL_ENV_PREFIX = "WEIXIN"`. */
const val WEIXIN_ALLOW_ALL_ENV_PREFIX = "WEIXIN"

/**
 * Adapter config — asal `PlatformConfig.extra` + env wale keys.
 * Token/account sirf Keystore/config se aate hain — kabhi code me nahi.
 */
data class WeixinAdapterConfig(
    /** Bot token — QR login se mila `bot_token`; Keystore/config se. */
    val token: String,
    /** iLink bot id — QR login se mila `ilink_bot_id`. */
    val accountId: String,
    /** iLink base URL — QR confirm par `baseurl` se badal sakta hai. */
    val baseUrl: String = WEIXIN_ILINK_BASE_URL,
    /** Media CDN base URL. */
    val cdnBaseUrl: String = WEIXIN_CDN_BASE_URL,
    /** DM policy: `pairing` (default), `allowlist`, `open`, `disabled`. */
    val dmPolicy: String = "pairing",
    /** Group policy: `disabled` (default), `allowlist`, `open`. */
    val groupPolicy: String = "disabled",
    /** DM allowlist — `WEIXIN_ALLOWED_USERS` CSV ya `extra.allow_from`. */
    val allowFrom: Set<String> = emptySet(),
    /** Group allowlist — `WEIXIN_GROUP_ALLOWED_USERS` CSV ya `extra.group_allow_from`. */
    val groupAllowFrom: Set<String> = emptySet(),
    /**
     * `open` DM ke liye opt-in — asal `_open_dm_opted_in`:
     * `GATEWAY_ALLOW_ALL_USERS` ya `WEIXIN_ALLOW_ALL_USERS` truthy.
     * HermesApp scoped secret se bharta hai; yaha sirf boolean rakha
     * hai taaki adapter `System.getenv` na padhe (multiplex me galat
     * profile ka env leak hota hai — asal #93522).
     */
    val allowAllUsers: Boolean = false,
    /** Text chunk ke beech delay (seconds) — asal 1.5. */
    val sendChunkDelaySeconds: Double = 1.5,
    /** Ek chunk ke retries — asal 4. */
    val sendChunkRetries: Int = 4,
    /** Retry ke beech delay (seconds) — asal 1.0. */
    val sendChunkRetryDelaySeconds: Double = 1.0,
    /** Rate-limit circuit: kitne `-2` ek window me — asal 1. */
    val rateLimitCircuitThreshold: Int = 1,
    /** Rate-limit circuit window (seconds) — asal 30. */
    val rateLimitCircuitWindowSeconds: Double = 30.0,
    /** Circuit khula rehne ka waqt (seconds) — asal 30. */
    val rateLimitCircuitOpenSeconds: Double = 30.0,
    /** Per-line split mode — asal `extra.split_multiline_messages`. */
    val splitMultilineMessages: Boolean = false,
    /** Text batch delay (seconds) — Telegram precedent 0.3, cap 2.0. */
    val textBatchDelaySeconds: Double = 0.3,
    /** Media cache dir — null = inbound media download skip (HermesApp deta hai). */
    val mediaCacheDir: File? = null,
    /** Hermes home dir — account/sync/context-token JSON yahi rehte hain; null = sirf memory. */
    val hermesHomeDir: File? = null,
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.weixin`
         * section + Keystore token se banata hai.
         *
         * Precedence asal `_extra_or_secret` jaisi hai: `extra[key]`
         * pehle, phir scoped `WEIXIN_<KEY>` env, phir default.
         * `env` param test ke liye hai; asal me HermesApp scoped
         * secret reader se bharta hai (seedha `System.getenv` nahi).
         */
        fun fromExtra(
            token: String,
            extra: Map<String, Any?>,
            env: (String) -> String? = { System.getenv(it) }
        ): WeixinAdapterConfig {
            fun extraOrEnv(key: String, default: String = ""): String {
                val fromExtra = extra[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                if (fromExtra != null) return fromExtra
                return env("WEIXIN_${key.uppercase()}")?.trim()?.takeIf { it.isNotEmpty() } ?: default
            }
            fun coerceBool(raw: String?, default: Boolean): Boolean {
                if (raw == null) return default
                return when (raw.trim().lowercase()) {
                    "1", "true", "yes", "on" -> true
                    "0", "false", "no", "off" -> false
                    else -> default
                }
            }
            // `extra` me falsy list bhi jeet-ti hai (asal: explicit
            // khaali list env allowlist ko band kar deti hai).
            val allowFrom: Set<String> = when {
                extra.containsKey("allow_from") -> csvToSet(extra["allow_from"])
                else -> csvToSet(env("WEIXIN_ALLOWED_USERS"))
            }
            val groupAllowFrom: Set<String> = when {
                extra.containsKey("group_allow_from") -> csvToSet(extra["group_allow_from"])
                else -> csvToSet(env("WEIXIN_GROUP_ALLOWED_USERS"))
            }
            return WeixinAdapterConfig(
                token = token,
                accountId = extraOrEnv("account_id"),
                baseUrl = extraOrEnv("base_url", WEIXIN_ILINK_BASE_URL).trimEnd('/'),
                cdnBaseUrl = extraOrEnv("cdn_base_url", WEIXIN_CDN_BASE_URL).trimEnd('/'),
                dmPolicy = extraOrEnv("dm_policy", "pairing").lowercase(),
                groupPolicy = extraOrEnv("group_policy", "disabled").lowercase(),
                allowFrom = allowFrom,
                groupAllowFrom = groupAllowFrom,
                allowAllUsers = coerceBool(env("WEIXIN_ALLOW_ALL_USERS"), false) ||
                    coerceBool(env("GATEWAY_ALLOW_ALL_USERS"), false),
                sendChunkDelaySeconds = extraDouble(extra, "send_chunk_delay_seconds", 1.5),
                sendChunkRetries = extraInt(extra, "send_chunk_retries", 4),
                sendChunkRetryDelaySeconds = extraDouble(extra, "send_chunk_retry_delay_seconds", 1.0),
                rateLimitCircuitThreshold = maxOf(
                    1, extraInt(extra, "rate_limit_circuit_threshold", 1)
                ),
                rateLimitCircuitWindowSeconds = extraDouble(extra, "rate_limit_circuit_window_seconds", 30.0),
                rateLimitCircuitOpenSeconds = extraDouble(extra, "rate_limit_circuit_open_seconds", 30.0),
                splitMultilineMessages = extraBool(
                    extra, "split_multiline_messages",
                    coerceBool(env("WEIXIN_SPLIT_MULTILINE_MESSAGES"), false)
                ),
                textBatchDelaySeconds = extraDouble(extra, "text_batch_delay_seconds", 0.3)
                    .coerceIn(0.0, 2.0),
                extra = extra
            )
        }
    }
}

/** Adapter haal — gateway ko dikhta hai (Telegram precedent jaisa). */
enum class WeixinConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/** Send ka natija — asal `SendResult` (base.py) ka Weixin roop. */
data class WeixinSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null
) {
    companion object {
        fun ok(messageId: String?): WeixinSendResult = WeixinSendResult(true, messageId)
        fun failed(error: String): WeixinSendResult = WeixinSendResult(false, null, error)
    }
}

/** QR login se mile credentials — asal `qr_login` ka return dict. */
data class WeixinQrCredentials(
    val accountId: String,
    val token: String,
    val baseUrl: String,
    val userId: String = ""
)
