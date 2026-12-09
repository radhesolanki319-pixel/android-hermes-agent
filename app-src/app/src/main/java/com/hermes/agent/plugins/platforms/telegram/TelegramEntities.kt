package com.hermes.agent.plugins.platforms.telegram

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// Telegram `text_link` expansion — asal `telegram_entities.py` ka roop.
//
// Rich-text hyperlink anchor text + chhupa URL (`text_link` entity) ke
// saath aata hai; model ko sirf anchor dikhta hai jab tak URL inline
// na kiya jaye (#31071). Entity offset UTF-16 code units me hote hain
// (emoji do ginte hain) — Kotlin String pehle se UTF-16 hai, isliye
// offset seedha index bante hain; bas surrogate pair ke beech me
// katne wali offset ko chhoda jata hai.

/** Ek `text_link` entity: (shuru, khatm, url) — index UTF-16 units me. */
private data class TelegramLinkSpan(val start: Int, val end: Int, val url: String)

/** Text ke UTF-16 index par surrogate pair tootta hai ya nahi. */
private fun splitsSurrogatePair(text: String, index: Int): Boolean {
    if (index <= 0 || index >= text.length) return false
    return text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()
}

/**
 * Message text (ya caption) jisme har chhupa `text_link` URL apne
 * anchor ke baad `(url)` roop me inline ho gaya ho. Kharab entity
 * chhod di jati hai; anchor jo khud apna URL ho, ya pehle se inline
 * roop ho, use chhooa nahi jata. Asal `expand_link_entities`.
 */
fun expandLinkEntities(text: String?, entities: List<JsonObject>?): String {
    val source = text ?: ""
    if (source.isEmpty() || entities.isNullOrEmpty()) return source
    val spans = mutableListOf<TelegramLinkSpan>()
    for (entity in entities) {
        val type = entity["type"]?.jsonPrimitive?.contentOrNull
            ?.substringAfterLast(".")?.lowercase() ?: continue
        if (type != "text_link") continue
        val url = entity["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (url.isEmpty()) continue
        val offset = entity["offset"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: continue
        val length = entity["length"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: continue
        if (offset < 0 || length <= 0 || offset + length > source.length) continue
        val start = offset
        val end = offset + length
        if (splitsSurrogatePair(source, start) || splitsSurrogatePair(source, end)) continue
        if (end <= start) continue
        if (source.substring(start, end).trim() == url) continue
        spans.add(TelegramLinkSpan(start, end, url))
    }
    var expanded = source
    // Peeche se aage: pehle wale span ke index nahi bigadte.
    for ((start, end, url) in spans.sortedByDescending { it.end }) {
        val inline = " ($url)"
        if (expanded.substring(end).startsWith(inline)) continue
        expanded = expanded.substring(0, end) + inline + expanded.substring(end)
    }
    return expanded
}
