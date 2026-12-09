package com.hermes.agent.gateway.platforms.bluebubbles

import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.csvToSet
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraInt
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.truthyValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

// BlueBubbles adapter config — asal `gateway/platforms/bluebubbles.py`
// (`BlueBubblesAdapter.__init__`, 611 lines) ka Android roop.
//
// ZAROORI BAAT — Android form: iMessage ka koi local stack phone par
// nahi hota. Yeh adapter Mac par chalne wale BlueBubbles server ka
// CLIENT hai — REST API se bhejta hai, aur Mac server ke webhook
// events ko HermesApiServer ke route se leta hai. Mac relay ke bina
// iMessage nahi chalega; yeh koi kami nahi, asal design hi yahi hai
// (BlueBubbles server hamesha Mac par chalta hai).
//
// Token/secret kabhi code me nahi — server URL + password sirf
// user-saved config/Keystore se aate hain (HermesApp deta hai).

/** Asal `DEFAULT_WEBHOOK_HOST` — webhook sirf loopback par sunta tha. */
const val BLUEBUBBLES_DEFAULT_WEBHOOK_HOST = "127.0.0.1"

/** Asal `DEFAULT_WEBHOOK_PORT` 8645. */
const val BLUEBUBBLES_DEFAULT_WEBHOOK_PORT = 8645

/** Asal `DEFAULT_WEBHOOK_PATH`. */
const val BLUEBUBBLES_DEFAULT_WEBHOOK_PATH = "/bluebubbles-webhook"

/** Asal `MAX_TEXT_LENGTH` — iMessage bubble cap. */
const val BLUEBUBBLES_MAX_TEXT_LENGTH = 4000

/** Asal `_WEBHOOK_MAX_BODY_BYTES` — 1 MiB body cap. */
const val BLUEBUBBLES_WEBHOOK_MAX_BODY_BYTES = 1_048_576

/** Asal `_GUID_CACHE_SIZE` — chat-GUID LRU cap. */
const val BLUEBUBBLES_GUID_CACHE_SIZE = 500

/** Asal `_MESSAGE_EVENTS` — sirf yeh webhook event types message hain. */
val BLUEBUBBLES_MESSAGE_EVENTS: Set<String> = setOf("new-message", "message", "updated-message")

/** Asal tapback codes — 2000-2005 add, 3000-3005 remove (love, like, dislike, ...). */
val BLUEBUBBLES_TAPBACK_CODES: Set<Int> = (2000..2005).toSet() + (3000..3005).toSet()

/** Asal `DEFAULT_MENTION_PATTERNS` — iMessage me stable bot mention nahi, isliye Hermes wake words. */
val BLUEBUBBLES_DEFAULT_MENTION_PATTERNS: List<String> = listOf(
    """(?<![\w@])@?hermes\s+agent\b[,:\-]?""",
    """(?<![\w@])@?hermes\b[,:\-]?"""
)

/** Asal `SUPPORTS_MESSAGE_EDITING = False` — iMessage edit nahi hota is adapter se. */
const val BLUEBUBBLES_SUPPORTS_MESSAGE_EDITING = false

/** Asal `splits_long_messages = True`. */
const val BLUEBUBBLES_SPLITS_LONG_MESSAGES = true

/** Adapter config — asal `PlatformConfig.extra` + env wale keys. */
data class BlueBubblesAdapterConfig(
    /** BlueBubbles server URL (Mac) — Keystore/config se; kabhi code me nahi. */
    val serverUrl: String,
    /** BlueBubbles server password — Keystore/config se; kabhi code me nahi. */
    val password: String,
    /** Webhook host/port/path — asal defaults 127.0.0.1 / 8645 / /bluebubbles-webhook. */
    val webhookHost: String = BLUEBUBBLES_DEFAULT_WEBHOOK_HOST,
    val webhookPort: Int = BLUEBUBBLES_DEFAULT_WEBHOOK_PORT,
    val webhookPath: String = BLUEBUBBLES_DEFAULT_WEBHOOK_PATH,
    /** Aane wale message par read receipt bhejo (asal default true). */
    val sendReadReceipts: Boolean = true,
    /** Group me @mention/wake word zaroori (asal default false). */
    val requireMention: Boolean = false,
    /** Wake-word regex list — khaali = Hermes defaults. */
    val mentionPatterns: List<String> = emptyList(),
    /** Allowlist — `BLUEBUBBLES_ALLOWED_USERS` CSV; null = koi allowlist nahi. */
    val allowedUsersCsv: String? = null,
    /** `BLUEBUBBLES_ALLOW_ALL_USERS` — sabko allow (dev only). */
    val allowAllUsers: Boolean = false,
    /** Cron/notification delivery ka default chat (handle ya chat GUID). */
    val homeChannel: String? = null,
    /** Inbound attachment cache dir — null = HermesApp deta hai; null ho toh download skip. */
    val mediaCacheDir: File? = null,
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.bluebubbles`
         * section + Keystore (server URL / password) se banata hai.
         * Env-over-YAML ka asal niyam (`extra_or_secret`: env pehle,
         * phir YAML, phir default) yaha is roop me hai: HermesApp jo
         * value de wohi final hai; `extra` sirf fallback hai.
         */
        fun fromExtra(
            serverUrl: String,
            password: String,
            extra: Map<String, Any?>,
            mediaCacheDir: File? = null
        ): BlueBubblesAdapterConfig {
            val rawPath = extraString(extra, "webhook_path")
                ?: BLUEBUBBLES_DEFAULT_WEBHOOK_PATH
            val path = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
            val patternsRaw = extra["mention_patterns"]
            val patterns: List<String> = when (patternsRaw) {
                null -> emptyList()
                is Collection<*> -> patternsRaw.mapNotNull { it?.toString() }.filter { it.isNotBlank() }
                is String -> parseMentionPatternsString(patternsRaw)
                else -> listOf(patternsRaw.toString())
            }
            return BlueBubblesAdapterConfig(
                serverUrl = serverUrl.ifBlank { extraString(extra, "server_url").orEmpty() },
                password = password.ifBlank { extraString(extra, "password").orEmpty() },
                webhookHost = extraString(extra, "webhook_host") ?: BLUEBUBBLES_DEFAULT_WEBHOOK_HOST,
                webhookPort = extraInt(extra, "webhook_port", BLUEBUBBLES_DEFAULT_WEBHOOK_PORT),
                webhookPath = path,
                sendReadReceipts = extraBool(extra, "send_read_receipts", true),
                requireMention = extra["require_mention"]?.toString()?.let { truthyValue(it) }
                    ?: truthyValue(extraString(extra, "BLUEBUBBLES_REQUIRE_MENTION")),
                mentionPatterns = patterns,
                allowedUsersCsv = extraString(extra, "allowed_users", "BLUEBUBBLES_ALLOWED_USERS"),
                allowAllUsers = extraBool(extra, "allow_all_users", false) ||
                    truthyValue(extraString(extra, "BLUEBUBBLES_ALLOW_ALL_USERS")),
                homeChannel = extraString(extra, "home_channel"),
                mediaCacheDir = mediaCacheDir,
                extra = extra
            )
        }
    }
}

/**
 * Asal `compile_mention_patterns` ka string roop: JSON list ya
 * comma/newline-separated string se patterns nikalo; kharab ho toh
 * ek pattern ki tarah lo.
 */
fun parseMentionPatternsString(raw: String): List<String> {
    val text = raw.trim()
    if (text.isEmpty()) return emptyList()
    if (text.startsWith("[")) {
        return runCatching {
            val el = com.hermes.agent.plugins.platforms.PlatformJson.parseToJsonElement(text)
            if (el is kotlinx.serialization.json.JsonArray) {
                el.mapNotNull { it.jsonPrimitive.contentOrNull }.filter { it.isNotBlank() }
            } else listOf(text)
        }.getOrElse { listOf(text) }
    }
    return text.split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }
}

/** Asal `_normalize_server_url` — scheme na ho toh http://, trailing slash khatm. */
fun normalizeBlueBubblesServerUrl(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty()) return ""
    val withScheme = if (value.startsWith("http://", ignoreCase = true) ||
        value.startsWith("https://", ignoreCase = true)
    ) value else "http://$value"
    return withScheme.trimEnd('/')
}

/**
 * Asal `Platform.BLUEBUBBLES` allowlist env — `gateway/pairing.py`
 * `_PLATFORM_ALLOWLIST_ENV` me pehle se hai; MessagingAuthorizer
 * (`MessagingAuthz.kt`) isi naam se gate padhta hai.
 */
const val BLUEBUBBLES_ALLOWLIST_ENV = "BLUEBUBBLES_ALLOWED_USERS"

/** Asal allow-all env — allowlist naam se bana (`_ALLOWED_USERS` → `_ALLOW_ALL_USERS`). */
const val BLUEBUBBLES_ALLOW_ALL_ENV = "BLUEBUBBLES_ALLOW_ALL_USERS"

/** Config section — asal `platforms.bluebubbles`. */
const val BLUEBUBBLES_CONFIG_SECTION = "platforms.bluebubbles"

/** Gateway me is adapter ka id — asal `Platform.BLUEBUBBLES`. */
const val BLUEBUBBLES_PLATFORM_ID = "bluebubbles"

/** Allowlist CSV se set — `*` matlab sab (asal `_allows` jaisa). */
fun blueBubblesAllowedUsersSet(allowedUsersCsv: String?): Set<String> =
    csvToSet(allowedUsersCsv)
