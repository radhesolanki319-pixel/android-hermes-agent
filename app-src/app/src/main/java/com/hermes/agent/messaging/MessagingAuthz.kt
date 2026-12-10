package com.hermes.agent.messaging

import com.hermes.agent.plugins.platforms.whatsapp.expandWhatsappAliases
import com.hermes.agent.plugins.platforms.whatsapp.normalizeWhatsappIdentifier
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

// Messaging authorization — asal `gateway/authz_mixin.py`
// (`GatewayAuthorizationMixin`) ka Android roop.
//
// Sawal ek hi hai: kaun user/chat bot se jawab paane ka haqdaar
// hai? Faisla `_principal_authorized` ka kram hai (neeche
// `MessagingAuthorizer` me, asal ke order me):
// 1. Webhook / trusted-inbound platform — HMAC-verified, koi
//    human sender hi nahi, allowlist nahi lagti.
// 2. Chat-scoped grant — relay upstream delegation, group chat
//    allowlist, `{PLATFORM}_ALLOW_BOTS` (user-id se pehle, kyunki
//    bot traffic bina user-id ke bhi aata hai).
// 3. Bina user-id ke mana (chat grant ke baad).
// 4. Per-platform allow-all env.
// 5. Adapter-verified role auth (Discord roles).
// 6. Pairing store — operator ki approval; allowlist ke saath
//    UNION grant hai (ek bhi mile toh allowed).
// 7. Env/config allowlists (platform + group-user + group-chat +
//    global); ek bhi na ho toh own-policy adapter / adapter extra
//    allowlist / `GATEWAY_ALLOW_ALL_USERS`.
// 8. Group me chat allowlist; Telegram legacy `-` chat-id wali list.
// 9. Union allowlist par principal match (WhatsApp aliases,
//    Buzz npub/hex) — warna default-deny.
//
// Owner/admin: asal me koi alag owner-id/admin-id check NAHI hai —
// "owner" wahi operator hai jo allowlist likhta hai aur pairing
// approve karta hai. Android form wahi hai: phone ka owner hi
// admin hai — pairing Pairing screen par tap karke approve hoti
// hai, allowlist Settings me banti hai. Koi hardcoded owner-id
// nahi, koi credential code me nahi.
//
// Multiplex seam: asal me transport-owner / delivery-adapter /
// authorization-home ka poora matrix `MultiplexProfiles.kt` aur
// gateway transport layer me hai. Yaha authorizer us matrix ko
// `adapterPolicy(platform, profile)` provider se khata hai —
// HermesApp use delivery adapter (ya config-extra-backed policy)
// se jodega. `adapterProfileForSource` default `source.profile`
// hai; live transport-owner resolution aane par wahi seam badlega.
//
// Env reads: asal `platform_gate_env` yaha `AuthzGateEnv`
// interface hai — Android me `.env` nahi hota, isliye HermesApp
// use per-profile allowlist store (SharedPreferences / config
// extra) se jodega. Multiplex me doosre profile ki allowlist
// kabhi udhaar nahi li jati (fail-closed, asal #72348).

/** Group chat types — asal `_GROUP_CHAT_TYPES`. */
val AUTHZ_GROUP_CHAT_TYPES = setOf("group", "forum", "channel")

/** Group/forum types — asal `_GROUP_FORUM_TYPES`. */
val AUTHZ_GROUP_FORUM_TYPES = setOf("group", "forum")

/** Truthy env values — asal `_TRUTHY`. */
val AUTHZ_TRUTHY = setOf("true", "1", "yes")

/**
 * Group sender allowlist env — asal `_GROUP_USER_ENV`.
 * Telegram ki list group-scoped hai (DM access nahi deti).
 */
val AUTHZ_GROUP_USER_ENV: Map<String, String> = mapOf(
    "telegram" to "TELEGRAM_GROUP_ALLOWED_USERS"
)

/** Group chat allowlist env — asal `_GROUP_CHAT_ENV`. */
val AUTHZ_GROUP_CHAT_ENV: Map<String, String> = mapOf(
    "telegram" to "TELEGRAM_GROUP_ALLOWED_CHATS",
    "qqbot" to "QQ_GROUP_ALLOWED_USERS"
)

/**
 * Bots ko allowlist se chhoot — asal `_ALLOW_BOTS_ENV`.
 * `{PLATFORM}_ALLOW_BOTS` wale bot human allowlist bypass karte
 * hain (#4466); kuch platforms bot traffic bina user-id ke bhejte
 * hain, isliye yeh check no-user-id guard se pehle hota hai.
 */
val AUTHZ_ALLOW_BOTS_ENV: Map<String, String> = mapOf(
    "discord" to "DISCORD_ALLOW_BOTS",
    "feishu" to "FEISHU_ALLOW_BOTS",
    "telegram" to "TELEGRAM_ALLOW_BOTS",
    "slack" to "SLACK_ALLOW_BOTS"
)

/**
 * Platform ki allowlist env var — asal `_ALLOWED_USERS_ENV`
 * (PairingStore wali map reuse hoti hai) + plugin registry
 * fallback (asal `_allowlist_env_for_platform`).
 */
fun authzAllowlistEnvForPlatform(platform: String, registryAllowedUsersEnv: String = ""): String {
    val p = platform.trim().lowercase()
    return PAIRING_PLATFORM_ALLOWLIST_ENV[p] ?: registryAllowedUsersEnv
}

/**
 * Platform ki allow-all env var — asal `_ALLOW_ALL_ENV`
 * (`_ALLOWED_USERS` → `_ALLOW_ALL_USERS`) + registry fallback.
 */
fun authzAllowAllEnvForPlatform(platform: String, registryAllowAllEnv: String = ""): String {
    val p = platform.trim().lowercase()
    val base = PAIRING_PLATFORM_ALLOWLIST_ENV[p]
    if (base != null) return base.replace("_ALLOWED_USERS", "_ALLOW_ALL_USERS")
    return registryAllowAllEnv
}

// ---- Shuddh helpers (asal ke top-level functions) ----

private val authzJson = Json { ignoreUnknownKeys = true }

/**
 * Asal `decode_json_list_literal` — `hermes config set` wali
 * JSON list literal string ko list banao; kharab JSON waisi ki
 * waisi (comma-split raasta phir bhi chalta hai).
 */
fun decodeAuthzJsonListLiteral(raw: Any?): Any? {
    if (raw is String && raw.trimStart().startsWith("[")) {
        return try {
            val parsed = authzJson.parseToJsonElement(raw)
            if (parsed is JsonArray) parsed.map { it.jsonPrimitive.content } else raw
        } catch (e: Exception) {
            raw
        }
    }
    return raw
}

/**
 * Asal `_coerce_allow_set` — allowlist (YAML list, JSON literal
 * string, ya comma-separated scalar) ko strings ke set me badlo.
 */
fun coerceAllowSet(raw: Any?): Set<String> {
    if (raw == null) return emptySet()
    val decoded = decodeAuthzJsonListLiteral(raw)
    if (decoded is List<*>) {
        return decoded.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }.toSet()
    }
    return decoded.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/** Asal `_allows` — `*` matlab sab. */
fun authzAllows(allowed: Set<String>, candidate: String?): Boolean =
    "*" in allowed || candidate in allowed

/** Asal `_env_truthy`. */
fun authzEnvTruthy(raw: String?): Boolean =
    raw?.trim()?.lowercase() in AUTHZ_TRUTHY

// ---- Nostr npub (Buzz) — asal ke bech32 helpers, pure stdlib ----

private const val AUTHZ_BECH32_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
private val AUTHZ_BECH32_GENERATOR = intArrayOf(0x3B6A57B2, 0x26508E6D, 0x1EA119FA, 0x3D4233DD, 0x2A1462B3)

private fun authzBech32Polymod(values: List<Int>): Int {
    var chk = 1
    for (value in values) {
        val top = chk shr 25
        chk = (chk and 0x1FFFFFF) shl 5 xor value
        for (i in AUTHZ_BECH32_GENERATOR.indices) {
            if ((top shr i) and 1 != 0) chk = chk xor AUTHZ_BECH32_GENERATOR[i]
        }
    }
    return chk
}

private fun authzBech32HrpExpand(hrp: String): List<Int> =
    hrp.map { it.code shr 5 } + 0 + hrp.map { it.code and 31 }

private fun authzConvertBits(data: List<Int>, fromBits: Int, toBits: Int, pad: Boolean): List<Int>? {
    var acc = 0
    var bits = 0
    val ret = mutableListOf<Int>()
    val maxv = (1 shl toBits) - 1
    for (value in data) {
        if (value < 0 || (value shr fromBits) != 0) return null
        acc = (acc shl fromBits) or value
        bits += fromBits
        while (bits >= toBits) {
            bits -= toBits
            ret.add((acc shr bits) and maxv)
        }
    }
    if (pad && bits != 0) {
        ret.add((acc shl (toBits - bits)) and maxv)
    } else if (!pad && (bits >= fromBits || ((acc shl (toBits - bits)) and maxv) != 0)) {
        return null
    }
    return ret
}

/**
 * Asal `_npub_to_hex` — `npub1...` bech32 ko 64-char hex pubkey
 * me badlo; galat ho toh null.
 */
fun npubToHex(npub: String): String? {
    val clean = npub.trim().lowercase()
    if (!clean.startsWith("npub1")) return null
    val data = clean.substring(5).map { AUTHZ_BECH32_CHARSET.indexOf(it).takeIf { idx -> idx >= 0 } ?: return null }
    if (authzBech32Polymod(authzBech32HrpExpand("npub") + data) != 1) return null
    val decoded = authzConvertBits(data.dropLast(6), 5, 8, pad = false) ?: return null
    if (decoded.size != 32) return null
    return decoded.joinToString("") { "%02x".format(it) }
}

/**
 * Asal `_normalize_nostr_allow_entries` — har valid `npub1...`
 * entry ka hex roop bhi jodo; galat entries waisi ki waisi (woh
 * kabhi match nahi karti, #78428).
 */
fun normalizeNostrAllowEntries(entries: Set<String>): Set<String> {
    val extra = entries
        .filter { it.lowercase().startsWith("npub1") }
        .mapNotNull { npubToHex(it) }
        .toSet()
    return entries + extra
}

/**
 * Asal `_principal_matches_allowlist` — user-id apne kisi bhi
 * platform-specific alias se allowlist me ho toh true.
 *
 * WhatsApp (Baileys + Cloud): phone/LID/JID aliases ek hi
 * principal hain. Buzz: allowlist me npub ya hex ho sakta hai,
 * inbound pubkey hamesha hex. SimpleX: sirf stable numeric
 * contactId (user_id) milta hai — display naam attacker ke
 * control me hota hai, isliye woh yaha kabhi nahi milta (#44729).
 */
fun principalMatchesAllowlist(
    platform: String,
    userId: String,
    allowedIds: Set<String>,
    whatsappSessionDir: File? = null
): Boolean {
    val p = platform.trim().lowercase()
    var effectiveAllowed = allowedIds
    val checkIds = mutableSetOf(userId)
    if (p == "whatsapp" || p == "whatsapp_cloud") {
        val expanded = allowedIds.flatMap { expandWhatsappAliases(it, whatsappSessionDir) }.toSet()
        if (expanded.isNotEmpty()) effectiveAllowed = expanded
        checkIds += expandWhatsappAliases(userId, whatsappSessionDir)
        val normalized = normalizeWhatsappIdentifier(userId)
        if (normalized.isNotEmpty()) checkIds.add(normalized)
    }
    if (p == "buzz") {
        effectiveAllowed = normalizeNostrAllowEntries(effectiveAllowed)
        if (userId.startsWith("npub")) {
            npubToHex(userId)?.let { checkIds.add(it) }
        }
    }
    return checkIds.intersect(effectiveAllowed).isNotEmpty()
}

// ---- Source aur provider seams ----

/**
 * Inbound message ki pehchan — asal `SessionSource` ka woh hissa
 * jo authorization ko chahiye. `platform` lowercase string hai
 * (native code me platform strings hain, enum nahi).
 */
data class AuthzSource(
    /** Platform naam, jaise `telegram`, `whatsapp`, `webhook`. */
    val platform: String,
    /** Chat-id (group me chat allowlist isi par lagti hai). */
    val chatId: String,
    /** `dm`, `group`, `forum`, `channel`, `thread`. */
    val chatType: String = "dm",
    /** Sender ki user-id; null ho toh sirf chat grant chal sakta hai. */
    val userId: String? = null,
    val userName: String? = null,
    /** Message kisi bot/webhook ne likha ho. */
    val isBot: Boolean = false,
    /** Adapter ne role se access diya ho (Discord roles) — `is True` jaisa. */
    val roleAuthorized: Boolean = false,
    /** Authenticated relay WS se aaya ho (platform UNDERLYING hota hai, `relay` nahi). */
    val deliveredViaUpstreamRelay: Boolean = false,
    /** Multiplex profile jisme message route hota hai (null = default). */
    val profile: String? = null
)

/**
 * Gate env reader — asal `platform_gate_env` ka Android roop.
 * Android me `.env` nahi hota; HermesApp ise per-profile
 * allowlist store se jodega. Naam khaali ho toh khaali string.
 */
interface AuthzGateEnv {
    fun gateEnv(name: String): String
}

/** Test / in-memory gate env — map se padhta hai. */
class MapAuthzGateEnv(private val values: Map<String, String>) : AuthzGateEnv {
    override fun gateEnv(name: String): String = if (name.isEmpty()) "" else values[name].orEmpty()
}

/**
 * Live adapter ki authorization policy — asal adapter attributes
 * (`_dm_policy`, `_group_policy`, `enforces_own_access_policy`,
 * `authorization_is_upstream`, config `extra`, `_is_dm_allowed`,
 * `resolved_allowlist_user_ids`, `normalize_user_id`) + plugin
 * registry entry (`allowed_users_env`, `allow_all_env`,
 * `trusted_inbound`) ka seam.
 *
 * HermesApp ise delivery adapter se jodega; adapter na ho (par
 * platform config me ho) toh config-extra-backed policy do — yahi
 * woh raasta hai jisse bare runner bhi policy padh pata hai.
 */
interface AuthzAdapterPolicy {
    /**
     * Effective policy (`open`/`allowlist`/`disabled`/`pairing`),
     * lowercase — adapter attr, warna config extra; na pata ho toh "".
     */
    fun policy(kind: String): String

    /** Adapter intake par apni access policy khud lagata ho (WeCom, Weixin, Yuanbao, QQBot, WhatsApp). */
    val enforcesOwnAccessPolicy: Boolean

    /** Trusted upstream decide karta ho (relay) — seedha authorize. */
    val authorizationIsUpstream: Boolean

    /** `config.platforms[platform].extra` — allow_from, groups, dm_policy, unauthorized_dm_behavior... */
    val extra: Map<String, Any?>

    /** Adapter ka resolved groups config (`_groups` attr, warna extra `groups`); na ho toh null. */
    val groups: Any?

    /**
     * Adapter ka `_is_dm_allowed` — null matlab adapter ke paas yeh
     * check hi nahi hai (historical rubber-stamp: true).
     */
    fun isDmAllowed(userId: String): Boolean?

    /** Adapter ne username-roop wali entries se resolve kiye user-id (Discord). */
    fun resolvedAllowlistUserIds(): Set<String>

    /** Entry ko canonical roop me badlo (Buzz hex/npub); na ho toh null. */
    fun normalizeUserId(entry: String): String?

    /** Plugin registry: allowlist env var naam ("" = nahi). */
    val allowedUsersEnv: String

    /** Plugin registry: allow-all env var naam ("" = nahi). */
    val allowAllEnv: String

    /** Plugin registry: trusted inbound (senders log nahi hote). */
    val trustedInbound: Boolean

    /**
     * Yeh policy LIVE adapter ki hai ya sirf config-extra-backed
     * (adapter nahi hai, par platform config.yaml me hai).
     * Asal me `dm_policy`/`group_policy` jaisi setting-reads config
     * extra se bhi chalti hain (adapter na ho toh bhi), par
     * delivery-adapter wale faisle (`allow_from`, `group_allowed_chats`,
     * `allow_bots` ka YAML rung, `resolved_allowlist_user_ids`) sirf
     * live adapter par chalte hain — adapter na ho toh asal False
     * deta hai (fail-closed). Config-backed policy ise false rakhe;
     * default true hai (adapter-backed policies ke liye).
     */
    val hasLiveAdapter: Boolean get() = true
}

/** Adapter na ho toh policy — sab kuch "nahi pata" (fail-closed). */
object EmptyAuthzAdapterPolicy : AuthzAdapterPolicy {
    override fun policy(kind: String): String = ""
    override val enforcesOwnAccessPolicy: Boolean = false
    override val authorizationIsUpstream: Boolean = false
    override val extra: Map<String, Any?> = emptyMap()
    override val groups: Any? = null
    override fun isDmAllowed(userId: String): Boolean? = null
    override fun resolvedAllowlistUserIds(): Set<String> = emptySet()
    override fun normalizeUserId(entry: String): String? = null
    override val allowedUsersEnv: String = ""
    override val allowAllEnv: String = ""
    override val trustedInbound: Boolean = false
    override val hasLiveAdapter: Boolean = false
}

// ---- Authorizer ----

/**
 * Messaging authorization — asal `GatewayAuthorizationMixin` ka
 * faisla hissa.
 *
 * @param gateEnv gate env reader (per-profile allowlist store).
 * @param adapterPolicy live adapter (ya config-extra-backed)
 *   policy dene wala; null = adapter nahi (fail-closed policy).
 * @param pairingApproved pairing store ka grant — `(platform,
 *   userId) -> approved`; HermesApp `pairingStore::isApproved`
 *   jodega. Pairing allowlist ke saath UNION hai.
 * @param botLoopGuard bot message budget (asal `BotLoopGuard`).
 * @param globalUnauthorizedDmBehavior config.yaml
 *   `gateway.unauthorized_dm_behavior` (null = default `pair`).
 * @param whatsappSessionDir WhatsApp LID-mapping files ki jagah
 *   (null = sirf normalized input par alias rukta hai).
 * @param adapterProfileForSource source ka adapter-profile
 *   (default `source.profile`; live transport-owner resolution
 *   aane par yahi seam badlega).
 * @param logger warning logger (asal logger ki jagah; default chup).
 */
class MessagingAuthorizer(
    private val gateEnv: AuthzGateEnv,
    private val adapterPolicy: (platform: String, profile: String?) -> AuthzAdapterPolicy? = { _, _ -> null },
    private val pairingApproved: (platform: String, userId: String) -> Boolean = { _, _ -> false },
    private val botLoopGuard: BotLoopGuard = BotLoopGuard(),
    private val globalUnauthorizedDmBehavior: String? = null,
    private val whatsappSessionDir: File? = null,
    private val adapterProfileForSource: (AuthzSource) -> String? = { it.profile },
    private val logger: (String) -> Unit = {}
) {
    private val lock = Any()
    private var warnedTelegramGroupUsersLegacy = false

    private fun platformOf(source: AuthzSource): String = source.platform.trim().lowercase()

    private fun policyFor(platform: String, profile: String?): AuthzAdapterPolicy =
        adapterPolicy(platform, profile) ?: EmptyAuthzAdapterPolicy

    private fun configExtra(platform: String, profile: String?): Map<String, Any?> =
        policyFor(platform, profile).extra

    private fun adapterPolicyValue(platform: String, kind: String, profile: String?): String =
        policyFor(platform, profile).policy(kind)

    private fun adapterFlag(platform: String, name: String, profile: String?): Boolean {
        val policy = policyFor(platform, profile)
        return when (name) {
            "authorization_is_upstream" -> policy.authorizationIsUpstream
            "enforces_own_access_policy" -> policy.enforcesOwnAccessPolicy
            else -> false
        }
    }

    /**
     * Asal `_adapter_group_has_sender_allowlist` — group khud open
     * ho par senders par allowlist ho (WeCom `groups.<id>.allow_from`):
     * gateway tak pahuncha matlab adapter ne woh list pehle hi check
     * ki hai.
     */
    private fun adapterGroupHasSenderAllowlist(platform: String, chatId: String?, profile: String?): Boolean {
        if (chatId.isNullOrEmpty()) return false
        val groups = policyFor(platform, profile).groups as? Map<*, *> ?: return false
        val chatIdStr = chatId.toString()
        var groupCfg = groups[chatIdStr] as? Map<*, *>
        if (groupCfg == null) {
            val lowered = chatIdStr.lowercase()
            groupCfg = groups.entries.firstOrNull { (k, v) ->
                k is String && k.lowercase() == lowered && v is Map<*, *>
            }?.value as? Map<*, *> ?: groups["*"] as? Map<*, *>
        }
        if (groupCfg == null) return false
        val senderAllow = groupCfg["allow_from"] ?: groupCfg["allowFrom"] ?: return false
        if (senderAllow is String) return senderAllow.isNotBlank()
        if (senderAllow is Collection<*>) return senderAllow.any { it?.toString()?.trim()?.isNotEmpty() == true }
        return false
    }

    /**
     * Asal `_own_policy_authorizes` — koi env allowlist na ho toh
     * own-policy adapter ka faisla; null = koi faisla nahi.
     * Sirf `allowlist` policy par bharosa: `open` har sender ko
     * aage bhejta hai (fail-open mana hai), `disabled` kabhi nahi,
     * `pairing` unpaired DM handshake ke liye aage bhejta hai
     * (pairing-store check pehle hi mana kar chuka hota hai).
     */
    private fun ownPolicyAuthorizes(source: AuthzSource, userId: String, isGroup: Boolean, adapterProfile: String?): Boolean? {
        val platform = platformOf(source)
        if (isGroup && adapterGroupHasSenderAllowlist(platform, source.chatId, adapterProfile)) return true
        if (adapterPolicyValue(platform, if (isGroup) "group" else "dm", adapterProfile) != "allowlist") return null
        if (!isGroup) {
            val dmCheck = policyFor(platform, adapterProfile).isDmAllowed(userId)
            if (dmCheck != null) return dmCheck
        }
        return true
    }

    /**
     * Asal `_adapter_extra_allowlist_authorizes` — adapter
     * config.extra.allow_from / group_allow_from se gate karta ho
     * (Telegram), bina `enforces_own_access_policy` ke. Sirf LIVE
     * adapter par chalta hai — config-backed policy (adapter nahi)
     * par asal False deta hai.
     */
    private fun adapterExtraAllowlistAuthorizes(source: AuthzSource, userId: String, isGroup: Boolean): Boolean {
        val platform = platformOf(source)
        val policy = policyFor(platform, adapterProfileForSource(source))
        if (!policy.hasLiveAdapter) return false
        val extra = policy.extra
        var adapterAllow = extra[if (isGroup) "group_allow_from" else "allow_from"]
        val adapterAllowEmpty = adapterAllow == null ||
            (adapterAllow is String && adapterAllow.isBlank()) ||
            (adapterAllow is Collection<*> && adapterAllow.isEmpty())
        if (adapterAllowEmpty && policy.allowedUsersEnv.isNotEmpty()) {
            adapterAllow = extra["allowed_users"]
        }
        if (adapterAllow == null) return false
        var allowed = coerceAllowSet(adapterAllow)
        if (allowed.isEmpty()) return false
        allowed = allowed.map { policy.normalizeUserId(it) ?: it }.toSet()
        return authzAllows(allowed, userId)
    }

    /**
     * Asal `_adapter_resolved_allowlist_ids` — adapter ne
     * username-roop wali entries se resolve kiye id (Discord).
     * Sirf non-empty platform allowlist par bulaya jata hai. Live
     * adapter na ho toh khaali (asal delivery adapter se poochhta
     * hai — config-backed policy ke resolved ids kabhi nahi).
     */
    private fun adapterResolvedAllowlistIds(source: AuthzSource): Set<String> {
        return try {
            val policy = policyFor(platformOf(source), adapterProfileForSource(source))
            if (!policy.hasLiveAdapter) emptySet() else policy.resolvedAllowlistUserIds()
        } catch (e: Exception) {
            emptySet()
        }
    }

    /**
     * Asal `_legacy_telegram_chat_grant` — TELEGRAM_GROUP_ALLOWED_USERS
     * me kabhi chat-id (`-` se shuru) bhi daale jate the; woh aaj bhi
     * chat-id mane jate hain (ek baar warning ke saath).
     */
    private fun legacyTelegramChatGrant(source: AuthzSource, groupUserAllowlist: String): Boolean {
        val legacyChatIds = groupUserAllowlist.split(",").map { it.trim() }
            .filter { it.startsWith("-") }.toSet()
        if (legacyChatIds.isEmpty()) return false
        synchronized(lock) {
            if (!warnedTelegramGroupUsersLegacy) {
                logger(
                    "TELEGRAM_GROUP_ALLOWED_USERS contains chat-ID-shaped values " +
                        "(${legacyChatIds.sorted().joinToString(",")}). Treating them as chat IDs for " +
                        "backward compatibility. Move chat IDs to TELEGRAM_GROUP_ALLOWED_CHATS."
                )
                warnedTelegramGroupUsersLegacy = true
            }
        }
        return source.chatId in legacyChatIds
    }

    /**
     * Asal `_chat_scoped_grant` — user-id ke bina wale grant (no-user-id
     * guard se pehle): trusted-upstream delegation, chat-scoped group
     * allowlist, `{PLATFORM}_ALLOW_BOTS`.
     */
    private fun chatScopedGrant(source: AuthzSource, adapterProfile: String?, isGroup: Boolean, allowAdapterDelegation: Boolean): Boolean {
        val platform = platformOf(source)
        if (allowAdapterDelegation && (source.deliveredViaUpstreamRelay ||
                adapterFlag(platform, "authorization_is_upstream", adapterProfile))
        ) return true
        if (isGroup && source.chatId.isNotEmpty()) {
            val chatEnv = AUTHZ_GROUP_CHAT_ENV[platform].orEmpty()
            if (chatEnv.isNotEmpty() && authzAllows(coerceAllowSet(gateEnv.gateEnv(chatEnv)), source.chatId)) return true
            // `group_allowed_chats` asal me delivery adapter ke extra
            // se aata hai — live adapter na ho toh yeh rung band hai.
            if (policyFor(platform, adapterProfile).hasLiveAdapter) {
                val adapterGroupAllowed = configExtra(platform, adapterProfile)["group_allowed_chats"]
                if (adapterGroupAllowed != null && authzAllows(coerceAllowSet(adapterGroupAllowed), source.chatId)) return true
            }
        }
        if (source.isBot) {
            val allowBotsVar = AUTHZ_ALLOW_BOTS_ENV[platform]
            if (allowBotsVar != null) {
                val envMode = gateEnv.gateEnv(allowBotsVar).trim().lowercase()
                // Env rung hamesha chalta hai; YAML rung sirf live
                // adapter ka hai (asal `_extra_or_secret` ka extra
                // delivery adapter se aata hai).
                val mode = if (envMode.isNotEmpty()) envMode
                else if (policyFor(platform, adapterProfile).hasLiveAdapter) {
                    configExtra(platform, adapterProfile)["allow_bots"]?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "none"
                } else "none"
                if (mode == "mentions" || mode == "all") return true
            }
        }
        return false
    }

    /** Bot loop guard ki conversation key — asal `_bot_loop_guard_conversation`. */
    fun botLoopConversationFor(source: AuthzSource): BotLoopConversation =
        BotLoopConversation(
            profile = adapterProfileForSource(source).orEmpty(),
            platform = platformOf(source),
            chatId = source.chatId
        )

    /**
     * Asal `_admit_bot_message` — ek authorized bot message gino.
     * Budget trip ho ya chat cooling down ho toh false. Non-bot
     * hamesha true. Inbound handler prati message ek baar bulata
     * hai; `_is_user_authorized` sirf jhankta hai (count nahi).
     */
    fun admitBotMessage(source: AuthzSource): Boolean {
        if (!source.isBot) return true
        val (allowed, state) = botLoopGuard.admit(botLoopConversationFor(source))
        if (state == "tripped") {
            logger(
                "Bot loop guard is dropping bot messages in ${platformOf(source)} chat ${source.chatId}: " +
                    "bot ${source.userId} sent one message too many for the window, cooling down."
            )
        }
        return allowed
    }

    /**
     * Asal `_is_user_authorized` — user bot use kar sakta hai ya
     * nahi. Pehle allowlist faisla, phir bot loop guard: bot ka
     * message kisi grant se admit ho bhi toh cooling-down chat me
     * mana hota hai.
     */
    fun isUserAuthorized(source: AuthzSource, allowAdapterDelegation: Boolean = true): Boolean {
        if (!principalAuthorized(source, allowAdapterDelegation)) return false
        if (!source.isBot) return true
        return !botLoopGuard.blocked(botLoopConversationFor(source))
    }

    /**
     * Asal `_principal_authorized` — allowlist faisla akela, bot
     * loop guard se pehle. Kram upar file header me hai.
     */
    fun principalAuthorized(source: AuthzSource, allowAdapterDelegation: Boolean = true): Boolean {
        val platform = platformOf(source)
        val policy = policyFor(platform, adapterProfileForSource(source))
        if (platform == "webhook" || policy.trustedInbound) return true

        val adapterProfile = adapterProfileForSource(source)
        val isGroup = source.chatType in AUTHZ_GROUP_CHAT_TYPES
        val isGroupOrForum = source.chatType in AUTHZ_GROUP_FORUM_TYPES
        if (chatScopedGrant(source, adapterProfile, isGroup, allowAdapterDelegation)) return true
        val userId = source.userId
        if (userId.isNullOrEmpty()) return false

        val platformAllowEnv = authzAllowlistEnvForPlatform(platform, policy.allowedUsersEnv)
        val platformAllowAllVar = authzAllowAllEnvForPlatform(platform, policy.allowAllEnv)
        if (platformAllowAllVar.isNotEmpty() && authzEnvTruthy(gateEnv.gateEnv(platformAllowAllVar))) return true
        if (allowAdapterDelegation && source.roleAuthorized) return true
        if (pairingApproved(platform, userId)) return true

        val platformAllowlist = if (platformAllowEnv.isNotEmpty()) gateEnv.gateEnv(platformAllowEnv) else ""
        val groupUserAllowlist = if (isGroupOrForum) {
            gateEnv.gateEnv(AUTHZ_GROUP_USER_ENV[platform].orEmpty())
        } else ""
        val groupChatAllowlist = if (isGroupOrForum) {
            gateEnv.gateEnv(AUTHZ_GROUP_CHAT_ENV[platform].orEmpty())
        } else ""
        val globalAllowlist = gateEnv.gateEnv("GATEWAY_ALLOWED_USERS")

        if (platformAllowlist.isEmpty() && groupUserAllowlist.isEmpty() &&
            groupChatAllowlist.isEmpty() && globalAllowlist.isEmpty()
        ) {
            if (allowAdapterDelegation && adapterFlag(platform, "enforces_own_access_policy", adapterProfile)) {
                val verdict = ownPolicyAuthorizes(source, userId, isGroup, adapterProfile)
                if (verdict != null) return verdict
            }
            if (adapterExtraAllowlistAuthorizes(source, userId, isGroup)) return true
            return authzEnvTruthy(gateEnv.gateEnv("GATEWAY_ALLOW_ALL_USERS"))
        }

        if (isGroupOrForum && source.chatId.isNotEmpty()) {
            if (groupChatAllowlist.isNotEmpty() &&
                authzAllows(coerceAllowSet(groupChatAllowlist), source.chatId)
            ) return true
            if (platform == "telegram" && groupUserAllowlist.isNotEmpty() &&
                legacyTelegramChatGrant(source, groupUserAllowlist)
            ) return true
        }

        var allowedIds = coerceAllowSet(platformAllowlist) +
            coerceAllowSet(groupUserAllowlist) +
            coerceAllowSet(globalAllowlist)
        if (platformAllowlist.isNotEmpty()) {
            allowedIds = allowedIds + adapterResolvedAllowlistIds(source)
        }
        return "*" in allowedIds ||
            principalMatchesAllowlist(platform, userId, allowedIds, whatsappSessionDir)
    }

    /**
     * Asal `_get_unauthorized_dm_behavior` — anjaan DM se kya karna
     * hai (`pair` / `ignore` / `decline`). Kram
     * `resolveUnauthorizedDmBehavior` me hai (PairingHandshake.kt):
     * per-platform config → email ignore → explicit global →
     * adapter dm_policy → koi allowlist set ho toh ignore → pair.
     * Yuanbao allowlist-aware default se bahar hai (asal jaisa).
     */
    fun unauthorizedDmBehavior(platform: String, profile: String? = null): UnauthorizedDmBehavior {
        val p = platform.trim().lowercase()
        val policy = policyFor(p, profile)
        val perPlatform = policy.extra["unauthorized_dm_behavior"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val dmPolicy = policy.policy("dm")
        val envKey = if (p == "yuanbao") "" else authzAllowlistEnvForPlatform(p, policy.allowedUsersEnv)
        val allowlistKeys = listOf(
            envKey,
            AUTHZ_GROUP_USER_ENV[p].orEmpty(),
            AUTHZ_GROUP_CHAT_ENV[p].orEmpty(),
            "GATEWAY_ALLOWED_USERS"
        )
        val allowlistConfigured = allowlistKeys.any { it.isNotEmpty() && gateEnv.gateEnv(it).isNotBlank() }
        return resolveUnauthorizedDmBehavior(
            perPlatformBehavior = perPlatform,
            globalBehavior = globalUnauthorizedDmBehavior,
            platform = p,
            dmPolicy = dmPolicy.ifEmpty { null },
            allowlistConfigured = allowlistConfigured
        )
    }
}
