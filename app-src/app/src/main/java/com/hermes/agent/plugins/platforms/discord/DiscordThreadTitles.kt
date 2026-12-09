package com.hermes.agent.plugins.platforms.discord

// Thread titles — asal `adapter_thread_titles.py` ka Android roop.
//
// Hermes ke auto-thread ka naam pehle turn ke baad LLM title se
// badalta hai; `chat_name` pinned prompt ki key hai, isliye rename ke
// beech me thread ka dikhne wala naam wahi rehta hai jo title ne
// badla tha. Records memory me rehte hain; restart ke baad har
// renamed thread ek baar dobara render hota hai.

/** Asal `_MAX_RECORDS` — 2000 rename records. */
const val DISCORD_THREAD_TITLE_MAX_RECORDS = 2000

/** Ek rename ka record — asal `_TitleRename`. */
private data class DiscordTitleRename(
    val replaced: String,
    val title: String,
    var lastEventName: String,
    var titleSeen: Boolean = false
)

/**
 * Asal `SemanticThreadRenames` — Hermes ke guarded title rename ka
 * per-thread record. `attempt` rename se pehle record banata hai
 * (REST edit se pehle, gateway events overtake kar sakte hain);
 * edit fail ho toh record hata do.
 */
class SemanticThreadRenames {
    private val records = LinkedHashMap<String, DiscordTitleRename>()

    /** Rename attempt — record banao, edit fail ho toh hatao. */
    fun <T> attempt(threadId: String, replaced: String, title: String, block: () -> T): T {
        val record = DiscordTitleRename(replaced, title, replaced)
        records.remove(threadId)
        records[threadId] = record
        while (records.size > DISCORD_THREAD_TITLE_MAX_RECORDS) {
            records.remove(records.keys.first())
        }
        try {
            return block()
        } catch (e: Exception) {
            if (records[threadId] === record) records.remove(threadId)
            throw e
        }
    }

    /** Ek gateway rename event lagao — sirf replaced -> title step record rakhta hai. */
    fun observeEvent(threadId: String, name: String) {
        val record = records[threadId] ?: return
        if (name == record.lastEventName) return
        if (record.lastEventName == record.replaced && name == record.title) {
            record.lastEventName = name
        } else {
            records.remove(threadId)
        }
    }

    /** Thread ko dikhane wala naam — title dikhe toh replaced naam dikhao. */
    fun displayName(threadId: String, name: String): String {
        val record = records[threadId] ?: return name
        if (name == record.title) {
            record.titleSeen = true
            return record.replaced
        }
        if (record.titleSeen || name != record.replaced) {
            records.remove(threadId)
        }
        return name
    }
}

/** Asal `_format_thread_chat_name` — thread ka padhne layak naam. */
fun formatDiscordThreadChatName(
    thread: DiscordChannel,
    parent: DiscordChannel?,
    guildName: String?,
    renames: SemanticThreadRenames
): String {
    val rawName = thread.name ?: thread.id
    val threadName = renames.displayName(thread.id, rawName)
    val parentName = parent?.name
    val isForumParent = parent?.isForum == true
    return when {
        isForumParent && guildName != null && parentName != null -> "$guildName / $parentName / $threadName"
        parentName != null && guildName != null -> "$guildName / #$parentName / $threadName"
        parentName != null -> "$parentName / $threadName"
        else -> threadName
    }
}

/** Asal `_guild_channel_labels` — `(chat_name, chat_topic)`. */
fun discordGuildChannelLabels(
    channel: DiscordChannel,
    parent: DiscordChannel?,
    guildName: String?,
    renames: SemanticThreadRenames
): Pair<String, String?> {
    return if (channel.isThread) {
        formatDiscordThreadChatName(channel, parent, guildName, renames) to channel.topic
    } else {
        val name = channel.name ?: channel.id
        val chatName = if (guildName != null) "$guildName / #$name" else name
        chatName to channel.topic
    }
}

/** Asal `_get_effective_topic` — thread ho toh parent ka topic bhi dekho. */
fun discordEffectiveTopic(channel: DiscordChannel?, parent: DiscordChannel?, isThread: Boolean = false): String? {
    if (channel == null) return null
    if (!channel.topic.isNullOrBlank()) return channel.topic
    if (isThread) return parent?.topic
    return null
}
