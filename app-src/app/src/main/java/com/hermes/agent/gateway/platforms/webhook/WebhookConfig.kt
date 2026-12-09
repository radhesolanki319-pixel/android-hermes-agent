package com.hermes.agent.gateway.platforms.webhook

import com.hermes.agent.plugins.platforms.extraInt
import com.hermes.agent.plugins.platforms.extraString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Webhook adapter config — asal `gateway/platforms/webhook.py`
// (`WebhookAdapter.__init__` + `platforms.webhook.extra`) ka Android
// roop. Config keys wahi hain jo asal config.yaml me hain; secret
// kabhi code me nahi — HermesApp ise user-saved config / Keystore
// se bharta hai (route secret ya global secret).
//
// Android form: phone public HTTPS endpoint nahi kholta, isliye
// `host`/`port` sirf batate hain ke asal listener kahan sunta tha
// (loopback check ke liye) — asli inbound `handleWebhook` entry
// point se aata hai, jo gateway route se judta hai (Telegram
// precedent). HermesApp wiring pending hai.

/** Asal default listen port — `DEFAULT_PORT = 8644`. */
const val WEBHOOK_DEFAULT_PORT = 8644

/** Asal default rate limit — 30 hits per route per minute. */
const val WEBHOOK_DEFAULT_RATE_LIMIT_PER_MINUTE = 30

/** Asal default body cap — 1 MB. */
const val WEBHOOK_DEFAULT_MAX_BODY_BYTES = 1_048_576

/** Asal default script timeout — `webhook_filters.py` se 30s. */
const val WEBHOOK_DEFAULT_SCRIPT_TIMEOUT_SECONDS = 30

/** Asal idempotency TTL — 1 ghanta. */
const val WEBHOOK_IDEMPOTENCY_TTL_SECONDS = 3600L

/** Asal rate-limit window — 60s. */
const val WEBHOOK_RATE_WINDOW_SECONDS = 60.0

/** Asal generic HMAC V2 replay window — 300s. */
const val WEBHOOK_V2_REPLAY_WINDOW_SECONDS = 300L

/** Asal `INSECURE_NO_AUTH` sentinel — sirf testing, sirf loopback. */
const val WEBHOOK_INSECURE_NO_AUTH = "INSECURE_NO_AUTH"

/** Asal `_BUILTIN_DELIVER_PLATFORMS` — cross-platform deliver targets. */
val WEBHOOK_BUILTIN_DELIVER_PLATFORMS: Set<String> = setOf(
    "telegram", "discord", "slack", "signal", "sms", "whatsapp", "matrix",
    "mattermost", "email", "dingtalk", "feishu", "wecom", "wecom_callback",
    "weixin", "bluebubbles", "qqbot", "yuanbao"
)

/** Asal `_LOOPBACK_HOSTS` — sirf in par `INSECURE_NO_AUTH` chalta hai. */
val WEBHOOK_LOOPBACK_HOSTS: Set<String> = setOf(
    "127.0.0.1", "localhost", "::1", "ip6-localhost", "ip6-loopback"
)

/** Coalesce block — asal `webhook_coalesce.py` ka config hissa. */
data class WebhookCoalesceConfig(
    /** Payload field ya `{template}` — jisse group banta hai. */
    val key: String,
    /** Quiet window — asal default 30s. */
    val windowSeconds: Double = WEBHOOK_COALESCE_DEFAULT_WINDOW_SECONDS,
    /** Pehle event se max wait — asal default 300s. */
    val maxWaitSeconds: Double = WEBHOOK_COALESCE_DEFAULT_MAX_WAIT_SECONDS
)

/** Asal `DEFAULT_WINDOW_SECONDS` — 30s. */
const val WEBHOOK_COALESCE_DEFAULT_WINDOW_SECONDS = 30.0

/** Asal `DEFAULT_MAX_WAIT_SECONDS` — 300s. */
const val WEBHOOK_COALESCE_DEFAULT_MAX_WAIT_SECONDS = 300.0

/**
 * Ek route — asal `platforms.webhook.extra.routes.<name>` ka ek entry.
 * Keys asal jaisi hain: `secret`, `events`, `prompt`, `skills`,
 * `deliver`, `deliver_extra`, `deliver_only`, `cron_job`,
 * `mirror_to_session`, `enabled`, `profile`, `coalesce`, `filters`,
 * `script`, `toolsets`.
 */
data class WebhookRoute(
    val name: String,
    /** Route secret; null = global secret istemal hota hai. */
    val secret: String? = null,
    /** Allowed event types; khaali = sab allowed. */
    val events: List<String> = emptyList(),
    /** Prompt template — `{dotted.key}` + `{__raw__}` + `{event_type}`. */
    val prompt: String = "",
    /** Pehle matching skill ka naam (asal `_apply_skills`). */
    val skills: List<String> = emptyList(),
    /** Deliver target — `log`, `github_comment`, ya platform naam. */
    val deliver: String = "log",
    /** Deliver ke liye template values (payload se render hote hain). */
    val deliverExtra: Map<String, String> = emptyMap(),
    /** True = rendered prompt hi message hai, agent run nahi. */
    val deliverOnly: Boolean = false,
    /** Existing cron job ka ref — agent run ki jagah job fire hota hai. */
    val cronJob: String? = null,
    /** True = delivered jawab target chat ke transcript me bhi likho. */
    val mirrorToSession: Boolean = false,
    /** Sirf explicit `enabled: false` route band karta hai. */
    val enabled: Boolean = true,
    /** Route kis profile se bandha hai; null = default. */
    val profile: String? = null,
    /** Opt-in debounce block; null = turant dispatch. */
    val coalesce: WebhookCoalesceConfig? = null,
    /** Declarative filters — asal `route_filters_match` wala spec. */
    val filters: JsonElement? = null,
    /** Optional transform script ka path — Android par kabhi shell se nahi chalta. */
    val script: String? = null,
    /** Per-route toolsets override (asal `toolsets_for_source`). */
    val toolsets: List<String> = emptyList()
) {
    /** Asal `_validate_route` + `_dynamic_route_allowed` ka secret hissa. */
    fun effectiveSecret(globalSecret: String): String? =
        secret ?: globalSecret.takeIf { it.isNotEmpty() }
}

/** Adapter config — asal `PlatformConfig.extra` (`platforms.webhook`). */
data class WebhookAdapterConfig(
    /** Bind host — khaali/null = asal `DEFAULT_HOST` (all families). */
    val host: String? = null,
    val port: Int = WEBHOOK_DEFAULT_PORT,
    /** Global secret — har route ka fallback. */
    val globalSecret: String = "",
    val routes: Map<String, WebhookRoute> = emptyMap(),
    val rateLimitPerMinute: Int = WEBHOOK_DEFAULT_RATE_LIMIT_PER_MINUTE,
    val maxBodyBytes: Int = WEBHOOK_DEFAULT_MAX_BODY_BYTES,
    val scriptTimeoutSeconds: Int = WEBHOOK_DEFAULT_SCRIPT_TIMEOUT_SECONDS,
    /** Poora `extra` map — HermesApp wiring / debugging ke liye. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.webhook`
         * section + Keystore secret se banata hai. Secret yahan sirf
         * us value se aata hai jo caller deta hai — code me koi
         * default secret nahi.
         */
        fun fromExtra(globalSecret: String, extra: Map<String, Any?>): WebhookAdapterConfig {
            val routesRaw = extra["routes"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
            val routes = routesRaw.entries.mapNotNull { (name, raw) ->
                val routeMap = raw as? Map<*, *> ?: return@mapNotNull null
                name?.toString()?.let { routeName ->
                    routeName to parseRoute(routeName, routeMap)
                }
            }.toMap()
            return WebhookAdapterConfig(
                host = extraString(extra, "host")?.takeIf { it.isNotEmpty() },
                port = extraInt(extra, "port", WEBHOOK_DEFAULT_PORT),
                globalSecret = globalSecret,
                routes = routes,
                rateLimitPerMinute = extraInt(extra, "rate_limit", WEBHOOK_DEFAULT_RATE_LIMIT_PER_MINUTE),
                maxBodyBytes = extraInt(extra, "max_body_bytes", WEBHOOK_DEFAULT_MAX_BODY_BYTES),
                scriptTimeoutSeconds = extraInt(
                    extra, "script_timeout_seconds", WEBHOOK_DEFAULT_SCRIPT_TIMEOUT_SECONDS
                ),
                extra = extra
            )
        }

        /** Ek route entry parse karo — tolerant, galat type fail-closed chhodo. */
        fun parseRoute(name: String, raw: Map<*, *>): WebhookRoute {
            fun str(key: String): String? = raw[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            fun strList(key: String): List<String> = when (val v = raw[key]) {
                is Collection<*> -> v.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
                is String -> v.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                else -> emptyList()
            }
            fun bool(key: String, default: Boolean): Boolean =
                (raw[key] as? Boolean) ?: (raw[key]?.toString()?.toBooleanStrictOrNull() ?: default)
            val deliverExtraRaw = raw["deliver_extra"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
            val deliverExtra = deliverExtraRaw.entries.mapNotNull { (k, v) ->
                val key = k?.toString() ?: return@mapNotNull null
                val value = v?.toString() ?: return@mapNotNull null
                key to value
            }.toMap()
            val coalesceRaw = raw["coalesce"] as? Map<*, *>
            val coalesce = coalesceRaw?.let {
                val key = it["key"]?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() }
                if (key == null) null else WebhookCoalesceConfig(
                    key = key,
                    windowSeconds = (it["window_seconds"] as? Number)?.toDouble()
                        ?: it["window_seconds"]?.toString()?.toDoubleOrNull()
                        ?: WEBHOOK_COALESCE_DEFAULT_WINDOW_SECONDS,
                    maxWaitSeconds = (it["max_wait_seconds"] as? Number)?.toDouble()
                        ?: it["max_wait_seconds"]?.toString()?.toDoubleOrNull()
                        ?: WEBHOOK_COALESCE_DEFAULT_MAX_WAIT_SECONDS
                )
            }
            val filters = raw["filters"]?.let { toJsonElement(it) }
            return WebhookRoute(
                name = name,
                secret = str("secret"),
                events = strList("events"),
                prompt = raw["prompt"]?.toString() ?: "",
                skills = strList("skills"),
                deliver = str("deliver") ?: "log",
                deliverExtra = deliverExtra,
                deliverOnly = bool("deliver_only", false),
                cronJob = str("cron_job"),
                mirrorToSession = bool("mirror_to_session", false),
                enabled = raw["enabled"] as? Boolean ?: true,
                profile = raw["profile"]?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                coalesce = coalesce,
                filters = filters,
                script = str("script"),
                toolsets = strList("toolsets")
            )
        }

        /** `extra` map ki value ko JsonElement banao (filters ke liye). */
        fun toJsonElement(value: Any?): JsonElement = when (value) {
            null -> JsonPrimitive(null as String?)
            is JsonElement -> value
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(
                value.entries.mapNotNull { (k, v) ->
                    k?.toString()?.let { it to toJsonElement(v) }
                }.toMap()
            )
            is Collection<*> -> JsonArray(value.map { toJsonElement(it) })
            else -> JsonPrimitive(value.toString())
        }
    }
}

/**
 * Asal `_is_usable_secret` — sirf non-blank string secret chalta
 * hai; whitespace-only wahi hai jo unset key jaisi dikhti hai.
 */
fun isUsableWebhookSecret(secret: Any?): Boolean =
    secret is String && secret.isNotBlank()

/** Asal `_is_loopback_host` — falsy host = public bind, loopback nahi. */
fun isLoopbackHost(host: String?): Boolean =
    !host.isNullOrBlank() && host.trim().lowercase() in WEBHOOK_LOOPBACK_HOSTS

/**
 * Asal `_validate_route` — startup validation, fail-closed.
 * Galat route par `IllegalArgumentException` (asal `ValueError`).
 */
fun validateWebhookRoute(name: String, route: WebhookRoute, config: WebhookAdapterConfig) {
    val secret = route.effectiveSecret(config.globalSecret)
    if (!isUsableWebhookSecret(secret)) {
        throw IllegalArgumentException(
            "[webhook] Route '$name' HMAC secret is missing, blank, or not a string. " +
                "Set 'secret' on the route or globally. " +
                "For testing without auth, set secret to '$WEBHOOK_INSECURE_NO_AUTH'."
        )
    }
    if (secret == WEBHOOK_INSECURE_NO_AUTH && !isLoopbackHost(config.host)) {
        throw IllegalArgumentException(
            "[webhook] Route '$name' uses INSECURE_NO_AUTH secret but is bound to non-loopback " +
                "host '${config.host}'. INSECURE_NO_AUTH is for local testing only."
        )
    }
    if (route.deliverOnly) {
        val deliver = route.deliver
        if (deliver.isBlank() || deliver == "log") {
            throw IllegalArgumentException(
                "[webhook] Route '$name' has deliver_only=true but deliver is '$deliver'. " +
                    "Direct delivery requires a real target."
            )
        }
        if (route.cronJob != null) {
            throw IllegalArgumentException(
                "[webhook] Route '$name' sets both deliver_only and cron_job. They are mutually exclusive."
            )
        }
    }
    validateCoalesceConfig(name, route)
}

/** Asal `validate_coalesce_config` — sirf agent-mode routes par. */
fun validateCoalesceConfig(routeName: String, route: WebhookRoute) {
    val coalesce = route.coalesce ?: return
    if (route.deliverOnly || route.cronJob != null) {
        throw IllegalArgumentException(
            "[webhook] Route '$routeName' combines " +
                (if (route.deliverOnly) "deliver_only" else "cron_job") +
                " with coalesce. Coalescing only applies to agent-mode routes."
        )
    }
    if (coalesce.key.isBlank()) {
        throw IllegalArgumentException(
            "[webhook] Route '$routeName' has a coalesce block without a non-empty string 'key'."
        )
    }
    if (coalesce.windowSeconds <= 0 || coalesce.maxWaitSeconds <= 0) {
        throw IllegalArgumentException(
            "[webhook] Route '$routeName' coalesce window/max_wait must be positive numbers."
        )
    }
}

/** Saare routes validate karo — asal `connect()` ka startup loop. */
fun validateWebhookConfig(config: WebhookAdapterConfig) {
    for ((name, route) in config.routes) validateWebhookRoute(name, route, config)
}

/** JsonObject se string nikalo — null/blank ho toh null. */
fun JsonObject.webhookString(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

/** JsonObject se int nikalo — na mile toh default. */
fun JsonObject.webhookInt(key: String, default: Int): Int =
    this[key]?.jsonPrimitive?.intOrNull ?: default

/** JsonObject se double nikalo — na mile toh default. */
fun JsonObject.webhookDouble(key: String, default: Double): Double =
    this[key]?.jsonPrimitive?.doubleOrNull ?: default

/** JsonObject se boolean nikalo — na mile toh default. */
fun JsonObject.webhookBool(key: String, default: Boolean): Boolean =
    this[key]?.jsonPrimitive?.booleanOrNull ?: default

/** JsonObject se string list nikalo (array ya comma CSV). */
fun JsonObject.webhookStringList(key: String): List<String> {
    val el = this[key] ?: return emptyList()
    if (el is JsonArray) {
        return el.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }.filter { it.isNotEmpty() }
    }
    val raw = el.jsonPrimitive.contentOrNull ?: return emptyList()
    return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

/** JsonObject ko `Map<String, String>` banao (deliver_extra ke liye). */
fun JsonObject.webhookStringMap(): Map<String, String> =
    entries.mapNotNull { (k, v) ->
        v.jsonPrimitive.contentOrNull?.let { k to it }
    }.toMap()

/** JsonObject se nested object nikalo. */
fun JsonObject.webhookObject(key: String): JsonObject? =
    this[key] as? JsonObject
