package com.hermes.agent.plugins.platforms.discord

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLEncoder

// Discord onboarding — asal `onboarding.py` ka Android roop.
//
// Developer Portal me setup aksar galat hota hai: galat page se token,
// Message Content Intent band (tab bot connect hi nahi hota), haath se
// bana invite URL. `GET /applications/@me` ek hi call me sab batata
// hai — token sahi hai, kaun se intents on hain, bot kitne servers me
// hai, owner kaun hai. CLI wizard aur settings check dono yahi padhte hain.

/** Asal `INVITE_PERMISSION_BITS` — adapter jitni permissions use karta hai. */
val DISCORD_INVITE_PERMISSION_BITS: Map<String, Int> = mapOf(
    "Add Reactions" to 6,
    "View Channels" to 10,
    "Send Messages" to 11,
    "Embed Links" to 14,
    "Attach Files" to 15,
    "Read Message History" to 16,
    "Connect" to 20,
    "Speak" to 21,
    "Create Public Threads" to 35,
    "Send Messages in Threads" to 38
)

/** Asal `INVITE_PERMISSIONS` — bits ka sum. */
val DISCORD_INVITE_PERMISSIONS: Long =
    DISCORD_INVITE_PERMISSION_BITS.values.fold(0L) { acc, bit -> acc or (1L shl bit) }

/** Asal application flags — `tools/discord_tool.py` se. */
const val DISCORD_APP_FLAG_GUILD_MEMBERS: Long = (1L shl 14) or (1L shl 15)
const val DISCORD_APP_FLAG_MESSAGE_CONTENT: Long = (1L shl 18) or (1L shl 19)

/** Asal `DiscordBotCheck`. */
data class DiscordBotCheck(
    val appId: String,
    val botName: String,
    /** (user_id, username) — owner ya owning team ke accepted members. */
    val owners: List<Pair<String, String>>,
    val messageContent: Boolean,
    val serverMembers: Boolean,
    val serverCount: Int?
) {
    /** Asal `invite_url` — integration_type=0 = server install. */
    val inviteUrl: String
        get() {
            val query = listOf(
                "client_id=" + URLEncoder.encode(appId, "UTF-8"),
                "scope=" + URLEncoder.encode("bot applications.commands", "UTF-8"),
                "permissions=$DISCORD_INVITE_PERMISSIONS",
                "integration_type=0"
            ).joinToString("&")
            return "https://discord.com/oauth2/authorize?$query"
        }

    /** Asal `bot_settings_url`. */
    val botSettingsUrl: String get() = "https://discord.com/developers/applications/$appId/bot"
}

/** Asal `_owners` — team members (accepted) warna owner. */
fun discordCheckOwners(app: DiscordApplication): List<Pair<String, String>> {
    val team = app.team
    if (team != null) {
        return team.members
            .filter { it.membershipState == 2 && it.user?.id != null }
            .map { it.user!!.id to (it.user.username.ifBlank { it.user.id }) }
    }
    val owner = app.owner ?: return emptyList()
    return listOf(owner.id to owner.username.ifBlank { owner.id })
}

/** Asal `check_bot_token` — token se application padho. 401 = galat token. */
suspend fun discordCheckBotToken(token: String, client: DiscordApiClient): DiscordBotCheck? =
    withContext(Dispatchers.IO) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return@withContext null
        val probe = DiscordApiClient(trimmed)
        val app = probe.getApplicationMe() ?: return@withContext null
        val flags = app.flags ?: 0L
        DiscordBotCheck(
            appId = app.id,
            botName = app.bot?.username ?: app.name,
            owners = discordCheckOwners(app),
            messageContent = (flags and DISCORD_APP_FLAG_MESSAGE_CONTENT) != 0L,
            serverMembers = (flags and DISCORD_APP_FLAG_GUILD_MEMBERS) != 0L,
            serverCount = app.approximateGuildCount
        )
    }

/**
 * Setup guidance — asal `_format_privileged_intents_guidance` ka chhota
 * roop: kaun sa intent band hai, kya karna hai.
 */
fun discordIntentsGuidance(needsMembers: Boolean): String {
    val needed = mutableListOf("Message Content")
    if (needsMembers) needed.add("Server Members")
    return "Discord Developer Portal me ${needed.joinToString(" aur ")} intent ON karo, " +
        "phir bot ko dobara invite karo: ${"https://discord.com/developers/applications"}"
}
