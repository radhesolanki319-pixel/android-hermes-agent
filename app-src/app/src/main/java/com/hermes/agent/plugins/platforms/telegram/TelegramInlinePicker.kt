package com.hermes.agent.plugins.platforms.telegram

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Telegram inline command picker — asal `inline_picker.py` ka roop.
//
// BotCommand menu 100/scope par capped hai (Hermes 60 use karta hai),
// isliye inline mode (`@bot <query>`, 50/page) baaki sab dikhata hai.
// Result par tap karne se `/cmd args` user ki taraf se normal command
// path se jata hai. BotFather `/setinline` se on kiye bina inert hai.

// Telegram hard limit — ek answerInlineQuery me max 50 natije.
const val TELEGRAM_INLINE_PAGE_SIZE = 50

// Natije caller auth + installed skills par hain — kabhi share nahi, chhota cache.
const val TELEGRAM_INLINE_CACHE_TIME_SECONDS = 10

/** Catalog entry — `{name, description}`; pehli occurrence jeetti hai. */
data class TelegramInlineCatalogEntry(val name: String, val description: String)

/**
 * Catalog ko term se rank karo — asal `filter_catalog`:
 * prefix > naam-substring > description. Khaali term poora catalog
 * collection order me deta hai ("browse" view). Hyphen/underscore
 * barabar (command dispatch jaisa).
 */
fun filterTelegramInlineCatalog(
    catalog: List<TelegramInlineCatalogEntry>,
    term: String
): List<TelegramInlineCatalogEntry> {
    val clean = term.trim().lowercase().removePrefix("/")
    if (clean.isEmpty()) return catalog.toList()
    val normTerm = clean.replace("-", "_")
    val prefix = mutableListOf<TelegramInlineCatalogEntry>()
    val nameSub = mutableListOf<TelegramInlineCatalogEntry>()
    val descSub = mutableListOf<TelegramInlineCatalogEntry>()
    for (item in catalog) {
        val normName = item.name.lowercase().replace("-", "_")
        when {
            normName.startsWith(normTerm) -> prefix.add(item)
            normTerm in normName -> nameSub.add(item)
            clean in item.description.lowercase() -> descSub.add(item)
        }
    }
    return prefix + nameSub + descSub
}

/** Ek inline result — `answerInlineQuery` wala article roop. */
fun telegramInlineResultArticle(id: String, title: String, description: String, messageText: String): JsonObject =
    buildJsonObject {
        put("type", "article")
        put("id", id.take(64))
        put("title", title)
        put("description", description.take(100))
        put("input_message_content", buildJsonObject { put("message_text", messageText.take(4096)) })
    }

/**
 * Inline khoj ka ek page — asal `build_inline_results`: pehla token
 * catalog filter karta hai, baaki command argument banta hai
 * (`@bot plan migrate auth` → `/plan migrate auth`).
 * `nextOffset == ""` matlab aakhri page.
 */
fun buildTelegramInlineResults(
    catalog: List<TelegramInlineCatalogEntry>,
    query: String,
    offset: String = "",
    pageSize: Int = TELEGRAM_INLINE_PAGE_SIZE
): Pair<List<JsonObject>, String> {
    val parts = query.trim().split(Regex("\\s+"), limit = 2)
    val term = parts.getOrNull(0).orEmpty()
    val args = parts.getOrNull(1)?.trim().orEmpty()
    val matches = filterTelegramInlineCatalog(catalog, term)
    // Client wala offset — negative tail se slice na kare.
    val start = offset.toIntOrNull()?.coerceAtLeast(0) ?: 0
    val nextOffset = if (matches.size > start + pageSize) (start + pageSize).toString() else ""
    val results = matches.subList(start, minOf(start + pageSize, matches.size)).map { item ->
        val messageText = "/${item.name}" + if (args.isNotEmpty()) " $args" else ""
        telegramInlineResultArticle(
            id = "$start:${item.name}",
            title = "/${item.name}",
            description = item.description,
            messageText = messageText
        )
    }
    return results to nextOffset
}
