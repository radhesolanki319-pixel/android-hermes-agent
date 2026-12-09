package com.hermes.agent.gateway.platforms.qqbot

import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import java.io.File

// Config — asal `QQAdapter.__init__` (config.extra) + ADDING_A_PLATFORM
// ke env-seeding keys ka Android roop.
//
// Config keys (asal `platforms.qq.extra`):
//   app_id / client_secret — ya QQ_APP_ID / QQ_CLIENT_SECRET (scoped
//   secret read; fail-closed: multiplex me doosre profile ki value
//   kabhi udhaar nahi li jati, asal `_shared.get_scoped_secret`).
//   markdown_support (default true), dm_policy / group_policy
//   (default `pairing`), allow_from / group_allow_from,
//   stt {provider, baseUrl, apiKey, model} ya QQ_STT_* env.
// Token/secret kabhi code me nahi — sirf user-saved config/Keystore se.

/** Gateway me is adapter ka id — asal `Platform.QQBOT`. */
const val QQBOT_PLATFORM_ID = "qqbot"

/** Config section — asal `platforms.qq`. */
const val QQBOT_CONFIG_SECTION = "platforms.qq"

/** Scoped secret env keys — asal `_resolve_qq_secret(...)` calls. */
const val QQBOT_ENV_APP_ID = "QQ_APP_ID"
const val QQBOT_ENV_CLIENT_SECRET = "QQ_CLIENT_SECRET"
const val QQBOT_ENV_STT_API_KEY = "QQ_STT_API_KEY"
const val QQBOT_ENV_STT_BASE_URL = "QQ_STT_BASE_URL"
const val QQBOT_ENV_STT_MODEL = "QQ_STT_MODEL"

/** Allow-all opt-in env — asal `OwnAccessPolicyMixin` (`QQ` prefix). */
const val QQBOT_ENV_ALLOW_ALL_USERS = "QQ_ALLOW_ALL_USERS"
const val QQBOT_ENV_GATEWAY_ALLOW_ALL_USERS = "GATEWAY_ALLOW_ALL_USERS"

/** Allowlist env — asal pairing map (`qqbot` → `QQ_ALLOWED_USERS`). */
const val QQBOT_ENV_ALLOWED_USERS = "QQ_ALLOWED_USERS"

/** Group allowlist env — asal `AUTHZ_GROUP_CHAT_ENV` (`qqbot` → `QQ_GROUP_ALLOWED_USERS`). */
const val QQBOT_ENV_GROUP_ALLOWED_USERS = "QQ_GROUP_ALLOWED_USERS"

/**
 * Scoped secret reader — asal `gateway.platforms._shared.get_scoped_secret`
 * ka Android seam. HermesApp ise per-profile secret store se jodega;
 * default reader khaali deta hai (fail-closed — kabhi `System.getenv`
 * se doosre profile ki value udhaar nahi li jati).
 */
typealias QQBotSecretReader = (name: String) -> String

/** Fail-closed default secret reader — kuch nahi deta (HermesApp override karega). */
val qqBotNoSecrets: QQBotSecretReader = { "" }

/** STT provider config — asal `_resolve_stt_config` ka natija. */
data class QQBotSttConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val timeoutSeconds: Long = 60
)

/** STT provider base URLs — asal `_STT_PROVIDER_BASE_URLS`. */
val QQBOT_STT_PROVIDER_BASE_URLS: Map<String, String> = mapOf(
    "zai" to "https://open.bigmodel.cn/api/coding/paas/v4",
    "openai" to "https://api.openai.com/v1",
    "glm" to "https://open.bigmodel.cn/api/coding/paas/v4"
)

/** Adapter config — asal `PlatformConfig.extra` + env wale keys. */
data class QQBotAdapterConfig(
    /** Bot app id — Keystore/config se; kabhi code me nahi. */
    val appId: String,
    /** Bot client secret — Keystore/config se; kabhi code me nahi. */
    val clientSecret: String,
    /** Markdown support — asal default true. */
    val markdownSupport: Boolean = true,
    /** DM policy — asal default `pairing` (open | allowlist | disabled | pairing). */
    val dmPolicy: String = "pairing",
    /** DM allowlist — `allow_from` / `allowFrom`. */
    val allowFrom: List<String> = emptyList(),
    /** Group policy — asal default `pairing`. */
    val groupPolicy: String = "pairing",
    /** Group allowlist — `group_allow_from` / `groupAllowFrom`. */
    val groupAllowFrom: List<String> = emptyList(),
    /** STT config — `extra.stt` map se (provider/baseUrl/apiKey/model). */
    val stt: QQBotSttConfig? = null,
    /** Media download cache dir — null = cache nahi (sirf URL pass-through). */
    val mediaCacheDir: File? = null,
    /** Update-prompt jawab file — null = HermesApp ka default (`.update_response`). */
    val updateResponseFile: File? = null,
    /** Multiplex profile namespace (session key) — default `main`. */
    val profile: String = "main",
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.qq`
         * section + Keystore credentials + scoped secret reader se banata hai.
         * Env-over-YAML: scoped secret (QQ_APP_ID / QQ_CLIENT_SECRET)
         * pehle, phir `extra` — asal `extra_or_secret` ka kram.
         */
        fun fromExtra(
            extra: Map<String, Any?>,
            secretReader: QQBotSecretReader = qqBotNoSecrets
        ): QQBotAdapterConfig {
            val appId = extraString(extra, "app_id")
                ?: secretReader(QQBOT_ENV_APP_ID).trim().takeIf { it.isNotEmpty() }.orEmpty()
            val secret = extraString(extra, "client_secret")
                ?: secretReader(QQBOT_ENV_CLIENT_SECRET).trim().takeIf { it.isNotEmpty() }.orEmpty()
            val sttMap = extra["stt"] as? Map<*, *>
            val stt = resolveSttConfig(sttMap, secretReader)
            return QQBotAdapterConfig(
                appId = appId,
                clientSecret = secret,
                markdownSupport = extraBool(extra, "markdown_support", true),
                dmPolicy = extraString(extra, "dm_policy")?.lowercase() ?: "pairing",
                allowFrom = qqBotCoerceList(extra["allow_from"] ?: extra["allowFrom"]),
                groupPolicy = extraString(extra, "group_policy")?.lowercase() ?: "pairing",
                groupAllowFrom = qqBotCoerceList(extra["group_allow_from"] ?: extra["groupAllowFrom"]),
                stt = stt,
                profile = extraString(extra, "profile") ?: "main",
                extra = extra
            )
        }

        /**
         * STT config resolve karo — asal `_resolve_stt_config`:
         * `extra.stt` pehle, phir `QQ_STT_*` env; kuch na ho toh null
         * (QQ ka free `asr_refer_text` phir bhi chalta hai).
         */
        fun resolveSttConfig(sttMap: Map<*, *>?, secretReader: QQBotSecretReader): QQBotSttConfig? {
            if (sttMap != null) {
                val enabled = sttMap["enabled"]
                if (enabled is Boolean && !enabled) return null
                val baseUrl = (sttMap["baseUrl"] ?: sttMap["base_url"])?.toString().orEmpty()
                val apiKey = (sttMap["apiKey"] ?: sttMap["api_key"])?.toString().orEmpty()
                val model = sttMap["model"]?.toString().orEmpty()
                val timeout = (sttMap["timeout"] as? Number)?.toLong()
                    ?: sttMap["timeout"]?.toString()?.toLongOrNull() ?: 60L
                if (baseUrl.isNotEmpty() && apiKey.isNotEmpty()) {
                    return QQBotSttConfig(baseUrl.trimEnd('/'), apiKey, model.ifEmpty { "whisper-1" }, timeout)
                }
                if (apiKey.isNotEmpty()) {
                    val provider = sttMap["provider"]?.toString().orEmpty().ifEmpty { "zai" }
                    val resolvedBase = QQBOT_STT_PROVIDER_BASE_URLS[provider]
                    if (resolvedBase != null) {
                        val defaultModel = if (provider == "zai" || provider == "glm") "glm-asr" else "whisper-1"
                        return QQBotSttConfig(resolvedBase, apiKey, model.ifEmpty { defaultModel }, timeout)
                    }
                }
            }
            val envKey = secretReader(QQBOT_ENV_STT_API_KEY).trim()
            if (envKey.isNotEmpty()) {
                val baseUrl = secretReader(QQBOT_ENV_STT_BASE_URL).trim()
                    .ifEmpty { QQBOT_STT_PROVIDER_BASE_URLS.getValue("zai") }
                val model = secretReader(QQBOT_ENV_STT_MODEL).trim().ifEmpty { "glm-asr" }
                return QQBotSttConfig(baseUrl.trimEnd('/'), envKey, model, 60L)
            }
            return null
        }
    }
}

/**
 * Env-enable check — asal `_shared.env_is_connected` jaisa: dono
 * credentials non-blank hon toh connected mana jata hai.
 */
fun qqBotIsConfigured(config: QQBotAdapterConfig): Boolean =
    config.appId.isNotBlank() && config.clientSecret.isNotBlank()
