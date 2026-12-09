package com.hermes.agent.plugins.platforms.whatsapp

import java.io.File

// WhatsApp adapter config — asal `PlatformConfig.extra` + env keys
// ka Android roop.
//
// Token/secret kabhi code me nahi — HermesApp `platforms.whatsapp`
// / `platforms.whatsapp_cloud` section + Keystore se deta hai.
// Env var naam sirf `fromExtra` me fallback keys ke roop me hain
// (asal precedence: config.extra pehle, phir env).

/** Graph API default — asal `DEFAULT_API_VERSION` v20.0. */
const val WHATSAPP_CLOUD_DEFAULT_API_VERSION = "v20.0"

/** Webhook default port — asal `DEFAULT_WEBHOOK_PORT` 8090. */
const val WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PORT = 8090

/** Webhook default path — asal `DEFAULT_WEBHOOK_PATH`. */
const val WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PATH = "/whatsapp/webhook"

/** Webhook body cap — asal `WEBHOOK_MAX_BODY_BYTES` 3MB. */
const val WHATSAPP_CLOUD_WEBHOOK_MAX_BODY_BYTES = 3 * 1024 * 1024

/** Baileys bridge default port — asal 3000. */
const val WHATSAPP_BRIDGE_DEFAULT_PORT = 3000

/** Secondary profile bridge port range — asal 3001..3999. */
const val WHATSAPP_BRIDGE_SECONDARY_PORT_FIRST = 3001
const val WHATSAPP_BRIDGE_SECONDARY_PORT_LAST = 3999

/** WhatsApp Cloud API (Meta Graph) config — asal `WhatsAppCloudAdapter.__init__`. */
data class WhatsAppCloudConfig(
    /** Meta phone-number id — `WHATSAPP_CLOUD_PHONE_NUMBER_ID`. */
    val phoneNumberId: String,
    /** Graph access token — Keystore/config se; kabhi code/log me nahi. */
    val accessToken: String,
    /** Meta app id (optional). */
    val appId: String = "",
    /** HMAC key — `X-Hub-Signature-256` verify ke liye. */
    val appSecret: String = "",
    /** WABA id — set ho toh webhook ko match karna hi hoga. */
    val wabaId: String = "",
    /** Webhook verify token — `hub.verify_token`. */
    val verifyToken: String = "",
    val webhookHost: String? = null,
    val webhookPort: Int = WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PORT,
    val webhookPath: String = WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PATH,
    val healthPath: String = "/health",
    val apiVersion: String = WHATSAPP_CLOUD_DEFAULT_API_VERSION,
    val replyPrefix: String? = null,
    val dmPolicy: String = "open",
    val groupPolicy: String = "open",
    val allowFrom: Set<String> = emptySet(),
    val groupAllowFrom: Set<String> = emptySet(),
    val mentionPatterns: List<String> = emptyList(),
    val requireMention: Boolean = false,
    val freeResponseChats: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    /** Cron/notification delivery ka default chat (wa_id). */
    val homeChannel: String? = null,
    /** Inbound media cache dir — null = HermesApp deta hai. */
    val mediaCacheDir: File? = null,
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — env var naam fallback keys
         * hain (config pehle, env baad me — asal precedence).
         * Token yahan *value* ke roop me aata hai (Keystore se),
         * kabhi code me hardcoded nahi.
         */
        fun fromExtra(
            phoneNumberId: String,
            accessToken: String,
            extra: Map<String, Any?>,
            appSecret: String = "",
            verifyToken: String = ""
        ): WhatsAppCloudConfig {
            fun str(key: String): String? = extra[key]?.toString()?.takeIf { it.isNotBlank() }
            fun bool(key: String, default: Boolean): Boolean =
                (extra[key] as? Boolean) ?: (extra[key]?.toString()?.toBooleanStrictOrNull() ?: default)
            fun strSet(vararg keys: String): Set<String> {
                for (key in keys) {
                    val raw = extra[key] ?: continue
                    return coerceWhatsappAllowList(raw)
                }
                return emptySet()
            }
            val allowFrom = strSet(
                "allow_from", "allowFrom",
                "WHATSAPP_CLOUD_ALLOW_FROM", "WHATSAPP_CLOUD_ALLOWED_USERS",
                "WHATSAPP_ALLOWED_USERS"
            )
            val allowAll = bool("allow_all_users", false) ||
                (extra["WHATSAPP_CLOUD_ALLOW_ALL_USERS"]?.toString()
                    ?.trim()?.lowercase() in setOf("true", "1", "yes")) ||
                (extra["WHATSAPP_ALLOW_ALL_USERS"]?.toString()
                    ?.trim()?.lowercase() in setOf("true", "1", "yes"))
            // DM policy default (asal): allowlist set ho aur allow-all
            // na ho toh "allowlist", warna "open".
            val defaultDmPolicy =
                if (allowFrom.isNotEmpty() && !allowAll) "allowlist" else "open"
            return WhatsAppCloudConfig(
                phoneNumberId = phoneNumberId,
                accessToken = accessToken,
                appId = str("app_id") ?: str("WHATSAPP_CLOUD_APP_ID").orEmpty(),
                appSecret = appSecret.ifBlank { str("app_secret").orEmpty() },
                wabaId = str("waba_id") ?: str("WHATSAPP_CLOUD_WABA_ID").orEmpty(),
                verifyToken = verifyToken.ifBlank { str("verify_token").orEmpty() },
                webhookHost = str("webhook_host"),
                webhookPort = extra["webhook_port"]?.toString()?.toIntOrNull()
                    ?: WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PORT,
                webhookPath = normalizeWhatsappWebhookPath(
                    str("webhook_path") ?: WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PATH
                ),
                healthPath = normalizeWhatsappWebhookPath(
                    str("health_path") ?: "/health"
                ),
                apiVersion = str("api_version") ?: WHATSAPP_CLOUD_DEFAULT_API_VERSION,
                replyPrefix = str("reply_prefix"),
                dmPolicy = str("dm_policy") ?: str("WHATSAPP_CLOUD_DM_POLICY")
                    ?: str("WHATSAPP_DM_POLICY") ?: defaultDmPolicy,
                groupPolicy = str("group_policy") ?: str("WHATSAPP_CLOUD_GROUP_POLICY")
                    ?: str("WHATSAPP_GROUP_POLICY") ?: "open",
                allowFrom = allowFrom,
                groupAllowFrom = strSet(
                    "group_allow_from", "groupAllowFrom",
                    "WHATSAPP_CLOUD_GROUP_ALLOW_FROM", "WHATSAPP_GROUP_ALLOWED_USERS"
                ),
                mentionPatterns = (extra["mention_patterns"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() } ?: emptyList(),
                requireMention = bool("require_mention", false),
                freeResponseChats = strSet("free_response_chats"),
                allowAllUsers = allowAll,
                homeChannel = str("home_channel") ?: str("WHATSAPP_HOME_CHANNEL"),
                extra = extra
            )
        }
    }

    /** Config se behavior policy banao (Cloud defaults ke saath). */
    fun toPolicy(sessionDir: File? = null): WhatsAppPolicy = WhatsAppPolicy(
        dmPolicy = whatsappPolicyKind(dmPolicy),
        groupPolicy = whatsappPolicyKind(groupPolicy),
        allowFrom = allowFrom,
        groupAllowFrom = groupAllowFrom,
        mentionPatterns = mentionPatterns.mapNotNull {
            runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull()
        },
        replyPrefix = replyPrefix,
        requireMention = requireMention,
        freeResponseChats = freeResponseChats,
        allowAllUsers = allowAllUsers,
        dmAllowlistSource = "config",
        sessionDir = sessionDir,
        mode = "cloud"
    )
}

/** Baileys bridge config — asal `WhatsAppAdapter.__init__` ka hissa jo Android par bach sakta hai. */
data class WhatsAppBridgeConfig(
    /** Bridge HTTP port — asal default 3000; explicit > record > 3000. */
    val bridgePort: Int = WHATSAPP_BRIDGE_DEFAULT_PORT,
    /** Bridge script path — Android par node nahi chalta (doc dekho). */
    val bridgeScript: String? = null,
    /** Session dir — creds.json / bridge.pid / lid-mapping ki jagah. */
    val sessionPath: String? = null,
    val dmPolicy: String = "pairing",
    val groupPolicy: String = "pairing",
    val allowFrom: Set<String> = emptySet(),
    val groupAllowFrom: Set<String> = emptySet(),
    val mentionPatterns: List<String> = emptyList(),
    val requireMention: Boolean = false,
    val freeResponseChats: Set<String> = emptySet(),
    val sendReadReceipts: Boolean = false,
    val replyPrefix: String? = null,
    val homeChannel: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(extra: Map<String, Any?>): WhatsAppBridgeConfig {
            fun str(key: String): String? = extra[key]?.toString()?.takeIf { it.isNotBlank() }
            fun bool(key: String, default: Boolean): Boolean =
                (extra[key] as? Boolean) ?: (extra[key]?.toString()?.toBooleanStrictOrNull() ?: default)
            return WhatsAppBridgeConfig(
                bridgePort = extra["bridge_port"]?.toString()?.toIntOrNull()
                    ?: WHATSAPP_BRIDGE_DEFAULT_PORT,
                bridgeScript = str("bridge_script"),
                sessionPath = str("session_path"),
                dmPolicy = str("dm_policy") ?: "pairing",
                groupPolicy = str("group_policy") ?: "pairing",
                allowFrom = coerceWhatsappAllowList(extra["allow_from"] ?: extra["allowFrom"]),
                groupAllowFrom = coerceWhatsappAllowList(
                    extra["group_allow_from"] ?: extra["groupAllowFrom"]
                ),
                mentionPatterns = (extra["mention_patterns"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() } ?: emptyList(),
                requireMention = bool("require_mention", false),
                freeResponseChats = coerceWhatsappAllowList(extra["free_response_chats"]),
                sendReadReceipts = bool("send_read_receipts", false),
                replyPrefix = str("reply_prefix"),
                homeChannel = str("home_channel"),
                extra = extra
            )
        }
    }

    fun toPolicy(sessionDir: File? = null): WhatsAppPolicy = WhatsAppPolicy(
        dmPolicy = whatsappPolicyKind(dmPolicy),
        groupPolicy = whatsappPolicyKind(groupPolicy),
        allowFrom = allowFrom,
        groupAllowFrom = groupAllowFrom,
        mentionPatterns = mentionPatterns.mapNotNull {
            runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull()
        },
        replyPrefix = replyPrefix,
        requireMention = requireMention,
        freeResponseChats = freeResponseChats,
        dmAllowlistSource = "config",
        sessionDir = sessionDir,
        mode = "self-chat"
    )
}

/** Asal `_normalize_path` — `/` se shuru hona hi hoga. */
fun normalizeWhatsappWebhookPath(path: String?): String {
    val raw = path?.trim().orEmpty().ifEmpty { "/" }
    return if (raw.startsWith("/")) raw else "/$raw"
}
