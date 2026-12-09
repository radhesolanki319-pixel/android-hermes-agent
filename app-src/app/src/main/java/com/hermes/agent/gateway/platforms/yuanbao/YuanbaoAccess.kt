package com.hermes.agent.gateway.platforms.yuanbao

import com.hermes.agent.plugins.platforms.csvToSet
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraInt
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.truthyValue

// Config + access policy — asal `gateway/platforms/yuanbao.py` ka
// `YuanbaoAdapter.__init__` (config hissa) + `AccessPolicy`
// (asal `access_policy_mixin.OwnAccessPolicyMixin`).
//
// Config keys — asal `platforms.yuanbao.extra` (ya env):
// app_id/YUANBAO_APP_ID, app_secret/YUANBAO_APP_SECRET,
// bot_id/YUANBAO_BOT_ID (optional, sign-token se milta hai),
// ws_url/YUANBAO_WS_URL, api_domain/YUANBAO_API_DOMAIN.
// Secrets sirf user-saved config/Keystore se aate hain — kabhi code me nahi.
//
// Fail-closed niyam (asal `_shared.get_scoped_secret` / `profile_scoped`):
// multiplexed secondary profile ke scope me `os.environ` DEFAULT profile
// ka hota hai, isliye waha se allowlist/opt-in kabhi nahi lena. Android
// roop me env values HermesApp `gateEnv` lambda se deta hai (default:
// khaali = fail-closed); koi seedha `System.getenv` read nahi hai.

/** Default WS gateway URL — asal `DEFAULT_WS_GATEWAY_URL`. */
const val YUANBAO_DEFAULT_WS_GATEWAY_URL = "wss://bot-wss.yuanbao.tencent.com/wss/connection"

/** Default API domain — asal `DEFAULT_API_DOMAIN`. */
const val YUANBAO_DEFAULT_API_DOMAIN = "https://bot.yuanbao.tencent.com"

/** Gateway me adapter ka id — asal `Platform.YUANBAO`. */
const val YUANBAO_PLATFORM_ID = "yuanbao"

/** Config section — asal `platforms.yuanbao`. */
const val YUANBAO_CONFIG_SECTION = "platforms.yuanbao"

/** Adapter config — asal `PlatformConfig.extra` + env wale keys. */
data class YuanbaoAdapterConfig(
    /** Bot app id — Keystore/config se; kabhi code me nahi likha jata. */
    val appId: String,
    /** Bot app secret — Keystore/config se; kabhi code me nahi likha jata. */
    val appSecret: String,
    /** Bot id (optional — sign-token se milta hai, waha se overwrite hota hai). */
    val botId: String? = null,
    val wsUrl: String = YUANBAO_DEFAULT_WS_GATEWAY_URL,
    val apiDomain: String = YUANBAO_DEFAULT_API_DOMAIN,
    val routeEnv: String = "",
    /** DM policy: "pairing" (default) | "allowlist" | "open" | "disabled". */
    val dmPolicy: String = "pairing",
    val dmAllowFrom: Set<String> = emptySet(),
    /** Group policy: "pairing" (default) | "allowlist" | "open" | "disabled". */
    val groupPolicy: String = "pairing",
    val groupAllowFrom: Set<String> = emptySet(),
    /** Cron/notification delivery ka default chat (YUANBAO_HOME_CHANNEL). */
    val homeChannel: String? = null,
    /** Media resolve concurrency — asal default 6, clamp [1, 12]. */
    val mediaResolveConcurrency: Int = 6,
    /** Inbound media cache dir — null = cache band (sirf memory cache). */
    val mediaCacheDir: java.io.File? = null,
    /** `extra` se config banane ke liye — HermesApp wiring me use hota hai. */
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * Asal `config.extra` se config — HermesApp `platforms.yuanbao`
         * section + Keystore credentials se banata hai. Env values
         * (`gateEnv`) HermesApp deta hai; yaha sirf `extra` padha jata hai.
         */
        fun fromExtra(
            appId: String,
            appSecret: String,
            extra: Map<String, Any?>,
            gateEnv: (String) -> String = { "" }
        ): YuanbaoAdapterConfig {
            fun policy(kind: String): String {
                val fromExtra = extra["${kind}_policy"]?.toString()?.trim()?.lowercase()
                if (!fromExtra.isNullOrEmpty()) return fromExtra
                val fromEnv = gateEnv("YUANBAO_${kind.uppercase()}_POLICY").trim().lowercase()
                return fromEnv.ifEmpty { "pairing" }
            }
            fun allowFrom(kind: String): Set<String> {
                val fromExtra = extra["${kind}_allow_from"]?.let { csvToSet(it) } ?: emptySet()
                if (fromExtra.isNotEmpty()) return fromExtra
                return csvToSet(gateEnv("YUANBAO_${kind.uppercase()}_ALLOW_FROM"))
            }
            val concurrencyRaw = extraInt(extra, "media_resolve_concurrency", 6)
            return YuanbaoAdapterConfig(
                appId = appId.trim(),
                appSecret = appSecret.trim(),
                botId = extraString(extra, "bot_id"),
                wsUrl = extraString(extra, "ws_url")?.trim() ?: YUANBAO_DEFAULT_WS_GATEWAY_URL,
                apiDomain = (extraString(extra, "api_domain")?.trim() ?: YUANBAO_DEFAULT_API_DOMAIN).trimEnd('/'),
                routeEnv = extraString(extra, "route_env")?.trim().orEmpty(),
                dmPolicy = policy("dm"),
                dmAllowFrom = allowFrom("dm"),
                groupPolicy = policy("group"),
                groupAllowFrom = allowFrom("group"),
                homeChannel = extraString(extra, "home_channel")
                    ?: gateEnv("YUANBAO_HOME_CHANNEL").ifEmpty { null },
                mediaResolveConcurrency = concurrencyRaw.coerceIn(1, 12),
                extra = extra
            )
        }
    }
}

/**
 * DM/group access rules — asal `AccessPolicy` (OwnAccessPolicyMixin).
 *
 * - DM strict: pairing se access nahi milta; allowlist me hona ya
 *   `open` + allow-all opt-in (`GATEWAY_ALLOW_ALL_USERS` ya
 *   `YUANBAO_ALLOW_ALL_USERS` truthy) chahiye.
 * - DM intake: `pairing` policy har non-blank principal ko intake tak
 *   jaane deti hai (handshake chal sake); blank principal kabhi nahi.
 * - Group: asal Yuanbao rule — `open` group ko bhi allow-all opt-in
 *   chahiye (runner-side mention gate nahi hai, warna har member ka
 *   message forward hota); allowlist me group_code hona chahiye.
 * - `disabled`/`pairing`/unknown group policy kabhi group traffic forward nahi karti.
 *
 * `gateEnv` HermesApp ka scope-aware env reader hai (asal
 * `get_scoped_secret` / `platform_gate_env` ka Android roop). Default
 * lambda khaali deta hai = fail-closed, kabhi `System.getenv` nahi.
 */
class YuanbaoAccessPolicy(
    val dmPolicy: String,
    val dmAllowFrom: Set<String>,
    val groupPolicy: String,
    val groupAllowFrom: Set<String>,
    private val gateEnv: (String) -> String = { "" }
) {
    /** Asal `ALLOW_ALL_ENV_PREFIX = "YUANBAO"`. */
    fun allowAllEnvNames(): List<String> =
        listOf("GATEWAY_ALLOW_ALL_USERS", "YUANBAO_ALLOW_ALL_USERS")

    /** Open-DM opt-in hai ya nahi — asal `_open_dm_opted_in`. */
    fun isOpenDmOptedIn(): Boolean =
        allowAllEnvNames().any { truthyValue(gateEnv(it)) }

    /** Strict DM authorization — pairing se access nahi milta. */
    fun isDmAllowed(senderId: String): Boolean {
        val sender = senderId.trim()
        return when (dmPolicy.lowercase()) {
            "allowlist" -> sender in dmAllowFrom
            "open" -> isOpenDmOptedIn()
            else -> false
        }
    }

    /** DM intake tak ja sakta hai ya nahi — asal `_is_dm_intake_allowed`. */
    fun isDmIntakeAllowed(senderId: String): Boolean {
        val principal = senderId.trim()
        if (principal.isEmpty()) return false
        return dmPolicy.lowercase() == "pairing" || isDmAllowed(principal)
    }

    /** Group allowed hai ya nahi — asal `AccessPolicy.is_group_allowed`. */
    fun isGroupAllowed(groupCode: String): Boolean {
        val code = groupCode.trim()
        return when (groupPolicy.lowercase()) {
            "allowlist" -> code in groupAllowFrom
            "open" -> isOpenDmOptedIn()
            else -> false
        }
    }
}
