package com.hermes.agent.messaging

// DM pairing handshake — asal `gateway/run_inbound.py`
// (`_hm_offer_pairing_code`, `_hm_send_unauthorized_decline`,
// `_hm_report_ignored_dm`, `_hm_admit_event` ka unauthorized
// hissa), `gateway/run_inbound_unauthorized.py` (copy + owner
// notice) aur `gateway/authz_mixin.py`
// (`_get_unauthorized_dm_behavior`) ka Android roop.
//
// Flow (asal jaisa):
// 1. Anjaan user ka DM aata hai; auth fail hoti hai.
// 2. Behavior `pair` ho toh user ko 8-char pairing code DM hota
//    hai; owner app me code ya request-id se approve karta hai.
// 3. `decline` ho toh 24 ghante me ek baar polite mana kiya jata hai.
// 4. `ignore` ho toh sender ko kuch nahi — owner ko log + (pehli
//    baar) home channel par hint milta hai.
// 5. Group/bot/no-user-id kabhi pair nahi hote.
//
// Android form: yeh file sirf faisla + text banati hai; bhejna
// caller ka kaam hai (adapter ka `send`). Approval app ke andar
// hoti hai — owner Pairing screen par pending request dekh kar
// tap karke approve/revoke karta hai (asal CLI `hermes pairing
// approve` ki jagah; HermesApp wiring pending). Isliye yaha koi
// CLI, koi terminal command execution nahi hai.
//
// Reply texts asal `locales/en.yaml` se shabd-shah hain
// (`gateway.pairing.*`, `gateway.unauthorized.*`); i18n wiring
// pending hai (native `t()` aane par yahi keys use hongi).

/** Asal default decline message (`gateway/config.py`). */
const val PAIRING_DEFAULT_DECLINE_MESSAGE =
    "Hi! I'm a personal assistant and can only chat with my owner, so I can't help you directly. Sorry!"

/** Asal `UNAUTHORIZED_ACTION_NOTICE` (base.py) — 200 chars se kam, Telegram callback ke liye. */
const val PAIRING_UNAUTHORIZED_ACTION_NOTICE_TEMPLATE =
    "This bot is private and you're not on its allowed list. If you own it, run " +
        "`hermes pairing approve {platform} <request-id>` on the host " +
        "(`hermes pairing list` shows the id)."

/** Anjaan DM se kya karna hai — asal `UNAUTHORIZED_DM_BEHAVIORS`. */
enum class UnauthorizedDmBehavior {
    /** Pairing code DM karo. */
    PAIR,
    /** Chup-chaap chhodo; owner ko hint do. */
    IGNORE,
    /** Ek baar polite mana karo, phir chup. */
    DECLINE
}

/** Behavior parse — anjaan value default banti hai (fail-closed nahi, asal `_normalize_choice` jaisa). */
fun parseUnauthorizedDmBehavior(raw: String?, default: UnauthorizedDmBehavior = UnauthorizedDmBehavior.PAIR): UnauthorizedDmBehavior =
    when (raw?.trim()?.lowercase()) {
        "pair" -> UnauthorizedDmBehavior.PAIR
        "ignore" -> UnauthorizedDmBehavior.IGNORE
        "decline" -> UnauthorizedDmBehavior.DECLINE
        else -> default
    }

/**
 * Anjaan DM ka behavior tay karo — asal `_get_unauthorized_dm_behavior`
 * ka kram (pehla match jeetta hai):
 * 1. Per-platform config override.
 * 2. Email hamesha `ignore` (inbox me kisi ko bhi code bhejna leak hai).
 * 3. Explicit global override (jo `pair` nahi hai).
 * 4. Adapter dm_policy: `pairing` → pair; `allowlist`/`disabled` → ignore.
 * 5. Koi allowlist configured ho → `ignore` (owner ne jaan kar
 *    roka hai; anjaan ko code bhejna shor + info-leak hai, #9337).
 * 6. Warna `pair`.
 *
 * @param perPlatformBehavior per-platform config ka behavior (null = nahi set).
 * @param globalBehavior global config ka behavior (null = default `pair`).
 * @param platform platform naam (jaise `telegram`).
 * @param dmPolicy adapter ki dm_policy (`pairing`/`allowlist`/`disabled`/null).
 * @param allowlistConfigured koi allowlist (platform/group/global) set hai ya nahi.
 */
fun resolveUnauthorizedDmBehavior(
    perPlatformBehavior: String? = null,
    globalBehavior: String? = null,
    platform: String,
    dmPolicy: String? = null,
    allowlistConfigured: Boolean = false
): UnauthorizedDmBehavior {
    if (perPlatformBehavior != null) return parseUnauthorizedDmBehavior(perPlatformBehavior)
    if (platform.trim().lowercase() == "email") return UnauthorizedDmBehavior.IGNORE
    val global = globalBehavior?.trim()?.lowercase()
    if (global != null && global != "pair") return parseUnauthorizedDmBehavior(global)
    when (dmPolicy?.trim()?.lowercase()) {
        "pairing" -> return UnauthorizedDmBehavior.PAIR
        "allowlist", "disabled" -> return UnauthorizedDmBehavior.IGNORE
    }
    if (allowlistConfigured) return UnauthorizedDmBehavior.IGNORE
    return UnauthorizedDmBehavior.PAIR
}

/** Profile arg — non-default profile ke liye `-p <profile> ` (asal `pairing_profile_arg`). */
fun pairingProfileArg(profile: String?): String =
    if (profile != null && profile.isNotBlank() && profile != "default") "-p $profile " else ""

/**
 * Pehli baar wale sender ko DM — asal `pairing_code_reply`
 * (`locales/en.yaml` → `gateway.pairing.code_reply`, shabd-shah).
 * Owner ho ya guest, dono ko batata hai: kya hua, code kitne der
 * valid hai, approve kaise kare, approve ke baad message dobara bheje.
 */
fun pairingCodeReply(platform: String, code: String, profileArg: String = ""): String {
    val hours = maxOf(1, (PAIRING_CODE_TTL_SECONDS / 3600).toInt())
    val validity = if (hours == 1) "$hours hour" else "$hours hours"
    val approveCmd = "hermes ${profileArg}pairing approve $platform $code"
    return "Hi! I don't recognize you yet, so I can't reply until the person running this bot approves you.\n\n" +
        "Your pairing code: `$code` (valid for $validity)\n\n" +
        "If you run this bot, open a terminal and run: `$approveCmd`. Otherwise send that command to the bot owner. " +
        "After approval, send your message again."
}

/** Rate-limit reply — asal `gateway.pairing.rate_limited`. */
fun pairingRateLimitedReply(): String =
    "Too many pairing requests right now. Wait a few minutes, then send your message again."

/** Mana hua action par notice — asal `unauthorized_action_notice` (base.py). */
fun unauthorizedActionNotice(platform: String): String =
    PAIRING_UNAUTHORIZED_ACTION_NOTICE_TEMPLATE.replace("{platform}", platform)

/**
 * Owner ke liye hint — asal `unauthorized_owner_hint` (asal
 * `gateway.unauthorized.owner_notice`, shabd-shah).
 * Sender ka naam 64 chars tak, mention/link wale nishan hatakar.
 */
fun unauthorizedOwnerHint(
    platform: String,
    userId: String,
    userName: String = "",
    hermesHome: String = "~/.hermes"
): String {
    val safeName = userName
        .take(64)
        .filter { it !in "@<>[]()`*_~#" }
        .trim()
    val who = if (safeName.isNotEmpty()) "$safeName ($userId)" else userId
    val envVar = pairingAllowlistEnvForPlatform(platform)
    val allowlist = if (envVar != null) {
        "add the ID to $envVar in $hermesHome/.env and restart the gateway"
    } else {
        "add the ID to this platform's allowed-users list and restart the gateway"
    }
    return "Dropped a message from unrecognized $platform user $who. If that is you or someone you trust, $allowlist; " +
        "or set `unauthorized_dm_behavior: pair` for $platform in $hermesHome/config.yaml so unknown senders receive " +
        "a pairing code you can approve with `hermes pairing approve $platform <code>`."
}

/**
 * Owner ko pehli drop ki khabar — asal `UnauthorizedOwnerNotifier`.
 * Ek (platform, user) par ek hi baar; 2048 se zyada sender hon toh
 * sabse purana bhool jao (stranger home channel ko spam na kare).
 */
class UnauthorizedOwnerNotifier(private val maxSeen: Int = PAIRING_MAX_SEEN_SENDERS) {
    private val seen = LinkedHashMap<Pair<String, String>, Unit>()

    /** Pehli baar hai toh true (aur yaad rakho); dobara ho toh false. */
    fun firstTime(platform: String, userId: String): Boolean {
        val key = platform to userId
        if (key in seen) return false
        seen[key] = Unit
        while (seen.size > maxSeen) {
            val oldest = seen.keys.first()
            seen.remove(oldest)
        }
        return true
    }
}

/** Anjaan inbound message par handshake ka natija. */
sealed class UnauthorizedDmOutcome {
    /** Sender ko pairing code DM karo (text). */
    data class OfferCode(val text: String) : UnauthorizedDmOutcome()

    /** Code nahi bana (rate-limit/max-pending/lockout) — rate-limit reply DM karo. */
    data class RateLimited(val text: String) : UnauthorizedDmOutcome()

    /** Polite decline DM karo (text). */
    data class Decline(val text: String) : UnauthorizedDmOutcome()

    /** Sender ko kuch nahi; owner ko hint do (log / home channel). */
    data class Ignore(val ownerHint: String) : UnauthorizedDmOutcome()

    /** Kuch nahi karna (group, bot, bina user-id, ya pehle se rate-limited). */
    object Drop : UnauthorizedDmOutcome()
}

/**
 * Anjaan DM ka handshake — asal `_hm_admit_event` ka unauthorized
 * hissa + `_hm_offer_pairing_code` + `_hm_send_unauthorized_decline`
 * + `_hm_report_ignored_dm`, bina adapter ke (sirf faisla + text).
 *
 * Caller (gateway inbound) natije par `send(chatId, text)` chalata
 * hai; `Ignore` par owner hint log/home channel me jata hai.
 *
 * @param platform platform naam (jaise `telegram`).
 * @param userId sender ki user-id; khaali ho toh Drop.
 * @param userName sender ka display naam.
 * @param chatType `dm` ho toh hi pairing; group kabhi nahi.
 * @param isBot bot kabhi pair nahi kar sakta.
 * @param behavior pehle se tay kiya behavior (`resolveUnauthorizedDmBehavior` se).
 * @param store pairing store; null ho toh code/decline nahi — Drop
 *   (asal me store na ho toh error log hota hai; yaha Drop + caller log kare).
 * @param declineMessage `decline` reply ka custom text; khaali ho toh default.
 * @param hermesHome owner hint me dikhane wala home path.
 */
fun handleUnauthorizedDm(
    platform: String,
    userId: String?,
    userName: String = "",
    chatType: String = "dm",
    isBot: Boolean = false,
    behavior: UnauthorizedDmBehavior,
    store: PairingStore?,
    declineMessage: String = "",
    hermesHome: String = "~/.hermes"
): UnauthorizedDmOutcome {
    if (userId.isNullOrBlank()) return UnauthorizedDmOutcome.Drop
    // Sirf DM pair ho sakta hai; group ignore, bot kabhi nahi.
    if (chatType != "dm" || isBot) return UnauthorizedDmOutcome.Drop
    if (store == null) return UnauthorizedDmOutcome.Drop
    return when (behavior) {
        UnauthorizedDmBehavior.PAIR -> offerPairingCode(platform, userId, userName, store)
        UnauthorizedDmBehavior.DECLINE -> sendDecline(platform, userId, store, declineMessage)
        UnauthorizedDmBehavior.IGNORE -> UnauthorizedDmOutcome.Ignore(
            unauthorizedOwnerHint(platform, userId, userName, hermesHome)
        )
    }
}

/** Asal `_hm_offer_pairing_code` — rate-limit wale saare jawab (code ya mana) rate-limited hain. */
private fun offerPairingCode(
    platform: String,
    userId: String,
    userName: String,
    store: PairingStore
): UnauthorizedDmOutcome {
    // Burst of DMs se spam na ho — pehle se rate-limited ho toh chup.
    if (store.isRateLimited(platform, userId)) return UnauthorizedDmOutcome.Drop
    val code = store.generateCode(platform, userId, userName)
    if (code != null) {
        return UnauthorizedDmOutcome.OfferCode(
            pairingCodeReply(platform, code, pairingProfileArg(store.storeProfile))
        )
    }
    // Code nahi bana — rate limit stamp karo taaki agle message chup-chaap ignore hon.
    store.recordRateLimit(platform, userId)
    return UnauthorizedDmOutcome.RateLimited(pairingRateLimitedReply())
}

/** Asal `_hm_send_unauthorized_decline` — stamp bhejne se PEHLE lagta hai. */
private fun sendDecline(
    platform: String,
    userId: String,
    store: PairingStore,
    declineMessage: String
): UnauthorizedDmOutcome {
    if (store.hasRecentDecline(platform, userId)) return UnauthorizedDmOutcome.Drop
    store.recordDecline(platform, userId)
    val text = declineMessage.trim().ifEmpty { PAIRING_DEFAULT_DECLINE_MESSAGE }
    return UnauthorizedDmOutcome.Decline(text)
}
