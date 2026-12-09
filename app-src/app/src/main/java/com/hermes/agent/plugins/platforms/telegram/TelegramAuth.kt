package com.hermes.agent.plugins.platforms.telegram

// Telegram auth + group trigger niyam — asal adapter ke
// `_is_user_authorized_from_message`, `_env_allowlist_decision`,
// `_should_process_message` aur mention wale helpers ka roop.
//
// Do parat:
//  1. Auth — kaun bol sakta hai (allowlist / allow-all / pairing).
//  2. Trigger — group me kab jawab dena hai (mention / reply / free chat).
// DM me trigger nahi lagta; group me dono parat lagti hain.

/** Auth faisla — asal chain ka aakhri sach. */
sealed class TelegramAuthDecision {
    /** Bol sakta hai. */
    object Allowed : TelegramAuthDecision()
    /** Nahi bol sakta — gateway pairing ke liye DM aage badhega. */
    object Denied : TelegramAuthDecision()
    /** Koi allowlist nahi — pairing wale DM ko aage jaane do. */
    object PassThroughForPairing : TelegramAuthDecision()
}

/**
 * `TELEGRAM_ALLOWED_USERS` faisla — `*` matlab sab; khaali matlab
 * koi allowlist nahi (null). Asal `_env_allowlist_decision`.
 */
fun telegramAllowlistDecision(allowedUsersCsv: String?, userId: String): Boolean? {
    val csv = allowedUsersCsv?.trim().orEmpty()
    if (csv.isEmpty()) return null
    val allowed = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    return "*" in allowed || userId in allowed
}

/**
 * Ek user ke liye auth faisla — asal `_is_user_authorized_from_message`
 * ka seedha hissa (runner callback ke bina wala raasta).
 *
 * - `adapterAllowFrom` (DM) / `groupAllowFrom` (group) set ho toh wahi
 *   ekmatra sach hai.
 * - Phir env allowlist; na ho toh pairing ke liye pass-through.
 * - `allowAllUsers` (dev only) sabko jaane deta hai.
 * - Pairing mode me mana hua DM bhi aage badhta hai (pairing code /
 *   ek baar mana karna), warna mana hota hai.
 */
fun telegramAuthorizeUser(
    userId: String?,
    chatType: String,
    adapterAllowFrom: Set<String>? = null,
    allowedUsersCsv: String? = null,
    allowAllUsers: Boolean = false,
    unauthorizedDmBehavior: String = "ignore"
): TelegramAuthDecision {
    if (userId.isNullOrBlank()) return TelegramAuthDecision.Allowed // pehchan nahi — gating par chhodo
    if (adapterAllowFrom != null) {
        return if (userId in adapterAllowFrom || "*" in adapterAllowFrom) {
            TelegramAuthDecision.Allowed
        } else {
            TelegramAuthDecision.Denied
        }
    }
    if (allowAllUsers) return TelegramAuthDecision.Allowed
    val envDecision = telegramAllowlistDecision(allowedUsersCsv, userId)
    if (envDecision == null) {
        // Koi allowlist nahi — pairing wale DM ko aage jaane do.
        return if (chatType == "dm" && unauthorizedDmBehavior.lowercase() in setOf("pair", "decline")) {
            TelegramAuthDecision.PassThroughForPairing
        } else {
            TelegramAuthDecision.Allowed
        }
    }
    if (envDecision) return TelegramAuthDecision.Allowed
    if (chatType == "dm" && unauthorizedDmBehavior.lowercase() in setOf("pair", "decline")) {
        return TelegramAuthDecision.PassThroughForPairing
    }
    return TelegramAuthDecision.Denied
}

/** Inline button dabane wale ki auth — asal `_is_callback_user_authorized`. */
fun telegramAuthorizeCallbackUser(
    userId: String?,
    allowedUsersCsv: String? = null,
    allowAllUsers: Boolean = false
): Boolean {
    val normalized = userId?.trim().orEmpty()
    if (normalized.isEmpty()) return false
    if (allowAllUsers) return true
    // Fail-closed: allowlist na ho toh mana (asal #24457).
    return telegramAllowlistDecision(allowedUsersCsv, normalized) ?: false
}

/** Group trigger config — asal `extra` wale flags. */
data class TelegramTriggerConfig(
    /** Group me sirf @mention par jawab (asal default: DM me nahi, group me haan). */
    val requireMention: Boolean = true,
    /** In chats/topics me mention ke bina bhi jawab. */
    val freeResponseChats: Set<String> = emptySet(),
    val freeResponseTopics: Set<String> = emptySet(),
    /** Guest mode — bahar wale chat me bhi @mention par jawab. */
    val guestMode: Boolean = false,
    /** Sirf apne bot ke mention gino, doosre bot ke nahi. */
    val exclusiveBotMentions: Boolean = false,
    /** `bots_require_mention` — doosre bot ko bhi mention chahiye. */
    val botsRequireMention: Boolean = true,
    /** Jin chats me group ke niyam lagte hi nahi. */
    val allowedChats: Set<String> = emptySet(),
    /** Jin threads ko ignore karna hai. */
    val ignoredThreads: Set<Long> = emptySet(),
    /** Wake words — inme se koi mile toh trigger. */
    val mentionPatterns: List<Regex> = emptyList()
)

/** Message me bot ka @mention hai ya nahi (entity ya saada text). */
fun telegramMessageMentionsBot(
    message: TelegramMessage,
    botUsername: String,
    botId: Long? = null
): Boolean {
    if (botUsername.isBlank()) return false
    val handle = "@" + botUsername.lowercase()
    val text = message.text ?: message.caption ?: ""
    for (entity in message.entities + message.captionEntities) {
        when (entity.type.lowercase().substringAfterLast(".")) {
            "mention" -> {
                val span = text.substringOrNull(entity.offset, entity.offset + entity.length) ?: continue
                if (span.trim().lowercase() == handle) return true
            }
            "text_mention" -> {
                if (botId != null && entity.user?.id == botId) return true
            }
        }
    }
    // Entity na ho toh saada text me @handle dhoondho.
    if (Regex("(?i)(^|\\s)${Regex.escape(handle)}([\\s.,!?:;]|$)").containsMatchIn(text)) return true
    return false
}

/** UTF-16 offset par safe substring; surrogate pair toote toh null. */
private fun String.substringOrNull(start: Int, end: Int): String? {
    if (start < 0 || end > length || end < start) return null
    if (start > 0 && start < length && this[start - 1].isHighSurrogate() && this[start].isLowSurrogate()) return null
    if (end > 0 && end < length && this[end - 1].isHighSurrogate() && this[end].isLowSurrogate()) return null
    return substring(start, end)
}

/** Doosre bot ko @mention kiya gaya ho (khud ko chhod kar). */
fun telegramMentionsOtherParticipants(message: TelegramMessage, botUsername: String): Boolean {
    val text = message.text ?: message.caption ?: ""
    for (entity in message.entities + message.captionEntities) {
        if (entity.type.lowercase().substringAfterLast(".") != "mention") continue
        val span = text.substringOrNull(entity.offset, entity.offset + entity.length) ?: continue
        val handle = span.trim().removePrefix("@").lowercase()
        if (handle.isNotEmpty() && handle != botUsername.lowercase()) return true
    }
    return false
}

/**
 * Trigger text saaf karo — apna handle tabhi hatao jab hum hi ekmatra
 * addressee hon. Asal `group_trigger_text` / `_clean_bot_trigger_text`.
 */
fun telegramCleanTriggerText(text: String?, botUsername: String, isGroup: Boolean, mentionsOthers: Boolean): String? {
    if (text == null) return null
    if (isGroup && mentionsOthers) return text
    if (botUsername.isBlank()) return text
    val handle = "@" + botUsername
    var cleaned = text.trim()
    // Shuru me `@bot` ya `@bot,` hatao; beech me bhi saaf karo.
    cleaned = Regex("(?i)^${Regex.escape(handle)}[,\\s]*").replaceFirst(cleaned, "")
    cleaned = Regex("(?i)\\s${Regex.escape(handle)}(?=[\\s.,!?:;]|$)").replace(cleaned, "")
    return cleaned.trim().ifEmpty { text.trim() }
}

/**
 * Group trigger faisla — asal `_should_process_message`.
 *
 * DM hamesha pass; group me kram: topic gate → exclusive-mention →
 * allowed_chats (hard gate; guest @mention hi paar karta hai) →
 * free chat/topic → doosre bot ka dabav → require_mention off /
 * bot ko reply / @mention / wake word.
 */
fun telegramShouldProcessMessage(
    message: TelegramMessage,
    isGroup: Boolean,
    botUsername: String,
    botId: Long? = null,
    isCommand: Boolean = false,
    config: TelegramTriggerConfig = TelegramTriggerConfig()
): Boolean {
    val senderIsBot = message.from?.isBot == true
    val senderIsSelf = botId != null && message.from?.id == botId
    if (senderIsSelf) return false // apna khud ka message kabhi nahi
    if (!isGroup) return true
    val chatIdStr = message.chat.id.toString()
    val threadId = message.messageThreadId
    if (threadId != null && threadId in config.ignoredThreads) return false
    if (config.exclusiveBotMentions && telegramMentionsOtherParticipants(message, botUsername)) return false
    val guestMention = config.guestMode && telegramMessageMentionsBot(message, botUsername, botId)
    if (config.allowedChats.isNotEmpty() && chatIdStr !in config.allowedChats) {
        return guestMention
    }
    if (guestMention) return true
    if (chatIdStr in config.freeResponseChats) return true
    if (threadId != null && threadId.toString() in config.freeResponseTopics) return true
    // Bot-to-bot loop breaker: doosra bot sirf @mention se trigger kare.
    if (senderIsBot && config.botsRequireMention && !telegramMessageMentionsBot(message, botUsername, botId)) {
        return false
    }
    if (!config.requireMention) return true
    if (isReplyToBot(message, botId)) return true
    if (telegramMessageMentionsBot(message, botUsername, botId)) return true
    val text = message.text ?: message.caption ?: ""
    if (config.mentionPatterns.any { it.containsMatchIn(text) }) return true
    return isCommand && telegramMessageMentionsBot(message, botUsername, botId)
}

/** Message bot ke kisi message ka reply hai ya nahi. */
fun isReplyToBot(message: TelegramMessage, botId: Long?): Boolean {
    val reply = message.replyToMessage ?: return false
    return botId != null && reply.from?.id == botId
}
