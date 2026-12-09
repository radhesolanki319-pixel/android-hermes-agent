package com.hermes.agent.plugins.platforms.discord

import android.util.Log

// Discord auth gates — asal `adapter.py` ke `_is_allowed_user` /
// `_discord_message_admission` / `adapter_slash_auth.py` /
// `adapter_component_auth.py` ka Android roop.
//
// Fail-closed niyam: koi allowlist nahi + allow-all nahi + channel
// gate nahi → mana. Role check hamesha isi guild tak simit rehta hai
// (DM me `dm_role_auth_guild` ke bina role nahi chalta).

/** Asal `_clean_discord_id` — `<@123>` / `<@!123>` / `<@&123>` / `<#123>` saaf karo. */
fun discordCleanId(entry: String): String {
    var cleaned = entry.trim()
    if (cleaned.startsWith("<@") || cleaned.startsWith("<#")) {
        cleaned = cleaned.removePrefix("<@!").removePrefix("<@&").removePrefix("<@").removePrefix("<#")
            .removeSuffix(">")
    }
    return cleaned.trim()
}

/** CSV string se set — khaali entries hatao. */
fun discordCsvSet(raw: String?): Set<String> {
    if (raw.isNullOrBlank()) return emptySet()
    return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/** Username wali entries se numeric IDs — asal `_resolve_allowed_usernames` ka input. */
fun discordAllowedUserIds(rawCsv: String?): Set<String> =
    discordCsvSet(rawCsv).map { discordCleanId(it) }.filter { it.isNotEmpty() }.toSet()

/** Role IDs — sirf numeric entries. */
fun discordAllowedRoleIds(rawCsv: String?): Set<Long> =
    discordCsvSet(rawCsv).mapNotNull { it.trim().toLongOrNull() }.toSet()

/** Channel keys — asal `_discord_channel_keys_from_channel`: ID, naam, #naam, parent. */
fun discordChannelKeys(channel: DiscordChannel?, parentChannel: DiscordChannel? = null): Set<String> {
    val keys = mutableSetOf<String>()
    if (channel == null) return keys
    keys.add(channel.id)
    val name = channel.name?.trim().orEmpty()
    if (name.isNotEmpty()) {
        keys.add(name)
        keys.add("#$name")
    }
    val parentId = channel.parentId
    if (!parentId.isNullOrBlank()) keys.add(parentId)
    val parentName = parentChannel?.name?.trim().orEmpty()
    if (parentName.isNotEmpty()) {
        keys.add(parentName)
        keys.add("#$parentName")
    }
    return keys
}

/** Auth context — adapter apni config se banata hai; guild lookup inject hota hai. */
data class DiscordAuthContext(
    val allowedUsers: Set<String> = emptySet(),
    val allowedRoles: Set<Long> = emptySet(),
    val allowedChannels: Set<String> = emptySet(),
    val ignoredChannels: Set<String> = emptySet(),
    val freeResponseChannels: Set<String> = emptySet(),
    val noThreadChannels: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    val gatewayAllowAllUsers: Boolean = false,
    val gatewayAllowedUsers: Set<String> = emptySet(),
    val allowBots: String = DISCORD_ALLOW_BOTS_NONE,
    val dmRoleAuthGuild: String? = null,
    /** Pairing-store grant — HermesApp deta hai; null = koi pairing nahi. */
    val isPairingApproved: ((String) -> Boolean)? = null,
    /** Guild member role lookup — REST se; null = role check nahi hota. */
    val guildMemberHasRole: (suspend (guildId: String, userId: String, roles: Set<Long>) -> Boolean)? = null
) {
    /** Asal `_discord_channel_ids_allowed`. */
    fun channelIdsAllowed(channelIds: Set<String>): Boolean {
        if (channelIds.isEmpty() || allowedChannels.isEmpty()) return false
        if ("*" in allowedChannels) return true
        return channelIds.intersect(allowedChannels).isNotEmpty()
    }

    /** Asal `_is_allowed_user` — user/role OR; pairing pehle. */
    suspend fun isAllowedUser(
        userId: String,
        authorRoles: List<String> = emptyList(),
        guildId: String? = null,
        isDm: Boolean = false,
        channelIds: Set<String>? = null
    ): Boolean {
        val cleanId = userId.trim()
        if (cleanId.isEmpty()) return false
        if (isPairingApproved?.invoke(cleanId) == true) return true
        val hasUsers = allowedUsers.isNotEmpty()
        val hasRoles = allowedRoles.isNotEmpty()
        if (!hasUsers && !hasRoles) {
            if (allowAllUsers) return true
            if (gatewayAllowAllUsers) return true
            if (!isDm && channelIds != null && channelIdsAllowed(channelIds)) return true
            return false
        }
        if (hasUsers && ("*" in allowedUsers || cleanId in allowedUsers)) return true
        if (!hasRoles) return false
        if (isDm || guildId == null) {
            val dmGuild = dmRoleAuthGuild ?: return false
            val lookup = guildMemberHasRole ?: return false
            return lookup(dmGuild, cleanId, allowedRoles)
        }
        val roleIds = authorRoles.mapNotNull { it.toLongOrNull() }.toSet()
        if (roleIds.intersect(allowedRoles).isNotEmpty()) return true
        val lookup = guildMemberHasRole ?: return false
        return lookup(guildId, cleanId, allowedRoles)
    }

    /** Asal `_warn_if_fail_closed_default` — ek baar log karo. */
    private var warnedFailClosed = false
    fun warnIfFailClosedDefault() {
        if (warnedFailClosed) return
        if (allowedUsers.isNotEmpty() || allowedRoles.isNotEmpty()) return
        if (allowedChannels.isNotEmpty()) return
        if (allowAllUsers || gatewayAllowAllUsers) return
        warnedFailClosed = true
        Log.w(
            TAG,
            "Discord messages deny ho rahe hain — koi allowlist nahi hai. " +
                "DISCORD_ALLOWED_USERS, DISCORD_ALLOWED_ROLES, DISCORD_ALLOWED_CHANNELS " +
                "ya DISCORD_ALLOW_ALL_USERS=true set karo."
        )
    }

    companion object {
        private const val TAG = "DiscordAuth"
    }
}

/** Bot-tag debounce — asal `_bot_tag_debounce_*`: ek tagged bot ke continuation chunks. */
class DiscordBotTagDebounce(private val windowSeconds: Double = 2.0) {
    private val untilByKey = mutableMapOf<String, Long>()

    fun keyFor(message: DiscordMessage): String = "${message.author.id}:${message.channelId}"

    fun record(message: DiscordMessage) {
        untilByKey[keyFor(message)] = System.currentTimeMillis() + (windowSeconds * 1000).toLong()
    }

    fun isContinuation(message: DiscordMessage): Boolean {
        val until = untilByKey[keyFor(message)] ?: return false
        return System.currentTimeMillis() < until
    }
}

/** Asal `_self_is_explicitly_mentioned` — mentions list me bot ho. */
fun discordSelfIsExplicitlyMentioned(message: DiscordMessage, botUserId: String?): Boolean {
    if (botUserId.isNullOrBlank()) return false
    return message.mentions.any { it.id == botUserId }
}

/** Asal `_self_is_raw_mentioned` — text me `<@botId>` / `<@!botId>` ho. */
fun discordSelfIsRawMentioned(message: DiscordMessage, botUserId: String?): Boolean {
    if (botUserId.isNullOrBlank()) return false
    return "<@$botUserId>" in message.content || "<@!$botUserId>" in message.content
}

/** Admission ka natija — `(admitted, role_authorized)`. */
data class DiscordAdmission(val admitted: Boolean, val roleAuthorized: Boolean)

/**
 * Asal `_discord_message_admission` — ek Discord event ko andar aane do ya nahi.
 * Dedup claim, khud ka message, type, bot rules, allowlist, mention gates.
 */
suspend fun discordMessageAdmission(
    message: DiscordMessage,
    botUserId: String?,
    auth: DiscordAuthContext,
    channel: DiscordChannel?,
    parentChannel: DiscordChannel?,
    claimDuplicate: suspend (String) -> Boolean,
    botTagDebounce: DiscordBotTagDebounce,
    inBotThread: Boolean,
    botsRequireInlineMention: Boolean = true
): DiscordAdmission {
    val messageId = message.id
    if (!claimDuplicate(messageId)) return DiscordAdmission(false, false)
    if (message.author.id == botUserId) return DiscordAdmission(false, false)
    if (!DiscordMessageTypeValue.isDispatchable(message.type)) return DiscordAdmission(false, false)
    var roleAuthorized = false
    val isBotAuthor = message.author.bot
    if (isBotAuthor) {
        val allowBots = auth.allowBots
        val continuation = botTagDebounce.isContinuation(message)
        if (allowBots == DISCORD_ALLOW_BOTS_NONE) return DiscordAdmission(false, false)
        if (allowBots == DISCORD_ALLOW_BOTS_MENTIONS &&
            !discordSelfIsExplicitlyMentioned(message, botUserId) && !continuation
        ) return DiscordAdmission(false, false)
        // bots_require_inline_mention — asal default true.
        if (botsRequireInlineMention && !discordSelfIsRawMentioned(message, botUserId) && !continuation) {
            return DiscordAdmission(false, false)
        }
    } else {
        val isDm = channel?.isDm == true || message.guildId == null
        val channelIds: Set<String>? = if (isDm) null else buildSet {
            add(message.channelId)
            parentChannel?.id?.let { add(it) }
        }
        val allowed = auth.isAllowedUser(
            userId = message.author.id,
            authorRoles = emptyList(),
            guildId = message.guildId,
            isDm = isDm,
            channelIds = channelIds
        )
        if (!allowed) {
            auth.warnIfFailClosedDefault()
            return DiscordAdmission(false, false)
        }
        roleAuthorized = auth.allowedRoles.isNotEmpty()
    }
    val rawSelfMention = discordSelfIsExplicitlyMentioned(message, botUserId)
    if (channel?.isDm != true && (message.mentions.isNotEmpty() || rawSelfMention)) {
        val otherBotsMentioned = message.mentions.any { it.bot && it.id != botUserId }
        if (otherBotsMentioned && !rawSelfMention) return DiscordAdmission(false, false)
        // DISCORD_IGNORE_NO_MENTION default true — doosre ko mention, khud ko nahi.
        if (!rawSelfMention && !otherBotsMentioned && !inBotThread) {
            val freeChannels = auth.freeResponseChannels
            val keys = discordChannelKeys(channel, parentChannel)
            if ("*" !in freeChannels && keys.intersect(freeChannels).isEmpty()) {
                return DiscordAdmission(false, false)
            }
        }
    }
    return DiscordAdmission(true, roleAuthorized)
}

/** Slash authorization ka natija — asal `_evaluate_slash_authorization`. */
data class DiscordSlashAuthResult(val allowed: Boolean, val reason: String?)

/**
 * Asal `_evaluate_slash_authorization` — on_message gates ka slash roop.
 * Side-effect free; malformed payload fail-closed.
 */
suspend fun evaluateDiscordSlashAuthorization(
    interaction: DiscordInteraction,
    auth: DiscordAuthContext
): DiscordSlashAuthResult {
    val channel = interaction.channel
    val inDm = channel?.isDm == true || interaction.guildId == null
    if (!inDm) {
        val channelIds = mutableSetOf<String>()
        val chanId = interaction.channelId ?: channel?.id
        if (chanId != null) {
            channelIds.add(chanId)
            if (channel?.isThread == true) {
                channel.parentId?.let { channelIds.add(it) }
            }
        }
        val keys = discordChannelKeys(channel)
        if (auth.allowedChannels.isNotEmpty()) {
            if ("*" !in auth.allowedChannels) {
                if (channelIds.isEmpty()) {
                    return DiscordSlashAuthResult(false, "channel id missing with DISCORD_ALLOWED_CHANNELS configured")
                }
                if (keys.intersect(auth.allowedChannels).isEmpty()) {
                    return DiscordSlashAuthResult(false, "channel not in DISCORD_ALLOWED_CHANNELS")
                }
            }
        }
        if (auth.ignoredChannels.isNotEmpty() && channelIds.isNotEmpty()) {
            if ("*" in auth.ignoredChannels || keys.intersect(auth.ignoredChannels).isNotEmpty()) {
                return DiscordSlashAuthResult(false, "channel in DISCORD_IGNORED_CHANNELS")
            }
        }
    }
    val user = interaction.actor
    if (user == null || user.id.isBlank()) {
        return if (auth.allowedUsers.isNotEmpty() || auth.allowedRoles.isNotEmpty()) {
            DiscordSlashAuthResult(false, "missing interaction.user with allowlist configured")
        } else {
            DiscordSlashAuthResult(false, "missing interaction.user")
        }
    }
    val memberRoles = interaction.member?.roles ?: emptyList()
    val allowed = auth.isAllowedUser(
        userId = user.id,
        authorRoles = memberRoles,
        guildId = interaction.guildId,
        isDm = inDm,
        channelIds = if (inDm) null else discordChannelKeys(channel)
    )
    if (!allowed) {
        return DiscordSlashAuthResult(false, "user not in DISCORD_ALLOWED_USERS / DISCORD_ALLOWED_ROLES")
    }
    return DiscordSlashAuthResult(true, null)
}

/**
 * Asal `_component_check_auth` — button click ka user-or-role OR auth.
 * Role allowlist ho aur `roles` na ho (DM) toh fail-closed.
 */
fun discordComponentCheckAuth(
    userId: String?,
    userRoles: List<String>?,
    auth: DiscordAuthContext,
    liveAuth: ((String) -> Boolean?)? = null
): Boolean {
    if (userId.isNullOrBlank()) return false
    if (auth.allowAllUsers) return true
    if (auth.gatewayAllowAllUsers) return true
    val userSet = (auth.allowedUsers + auth.gatewayAllowedUsers).toSet()
    if (userSet.isNotEmpty()) {
        if (("*" in userSet || userId in userSet) && (liveAuth == null || liveAuth(userId) != false)) {
            return true
        }
    }
    if (auth.allowedRoles.isNotEmpty()) {
        if (userRoles == null) return false
        val roleIds = userRoles.mapNotNull { it.toLongOrNull() }.toSet()
        if (roleIds.intersect(auth.allowedRoles).isNotEmpty()) return true
    }
    if (auth.isPairingApproved?.invoke(userId) == true) return true
    return false
}

/** Asal `_unauthorized` — har refusal ek hi baat kehta hai. */
fun discordUnauthorizedNotice(): String =
    "Unauthorized — is Discord bot se baat karne ki ijazat nahi hai."
