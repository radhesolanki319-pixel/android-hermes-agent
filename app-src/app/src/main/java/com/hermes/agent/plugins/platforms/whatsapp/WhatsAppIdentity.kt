package com.hermes.agent.plugins.platforms.whatsapp

import java.io.File

// WhatsApp pehchan helpers — asal `gateway/whatsapp_identity.py` ka
// Android roop.
//
// Bridge ek hi insaan ko do roop me dikhata hai: phone JID
// (`1555...@s.whatsapp.net`) ya LID (`999...@lid`). Allowlist,
// session key aur auth teeno ko ek hi pehchan par milna chahiye,
// isliye yahi helpers canonical roop dete hain.
//
// Android form: `lid-mapping-*.json` files session dir ke andar
// padhi jati hain (Hermes home / `platforms/whatsapp/session`);
// `sessionDir` null ho toh alias expansion sirf normalized input
// par ruk jata hai (asal me bhi files na hon toh wahi hota hai).

/** JID/LID me sirf ye chars allowed — path traversal se bachao. */
private val WHATSAPP_SAFE_IDENTIFIER_RE = Regex("^[A-Za-z0-9@.+\\-]+$")

/** "Sirf phone number": optional `+`, phir digits aur separators. */
private val WHATSAPP_BARE_PHONE_RE = Regex("^\\+?[\\d\\s().\\-]+$")

/**
 * JID/LID/device/`+` syntax hata kar sirf number bachaao — asal
 * `normalize_whatsapp_identifier`: `"6012:47@s.whatsapp.net"`,
 * `"6012@lid"` aur `"+6012"` teeno `"6012"` bante hain.
 */
fun normalizeWhatsappIdentifier(value: String?): String {
    if (value.isNullOrEmpty()) return ""
    return value.trim().replaceFirst("+", "")
        .substringBefore(":").substringBefore("@")
}

/**
 * Bahar bhejne wale target ko bridge-safe JID banao — asal
 * `to_whatsapp_jid` (iska ulta). Baileys ka `jidDecode` nange
 * phone par crash karta hai, isliye nanga phone
 * `<digits>@s.whatsapp.net` banta hai; `user:device@domain`
 * `user@domain` hota hai; baaki waisa ka waisa (bridge asal
 * galti dikhaye). Khaali input par `""`.
 */
fun toWhatsappJid(value: String?): String {
    if (value.isNullOrEmpty()) return ""
    var normalized = value.trim()
    if (":" in normalized && "@" in normalized) {
        val domain = normalized.substringAfter("@")
        val prefix = normalized.substringBefore("@").substringBefore(":")
        normalized = "$prefix@$domain"
    }
    if ("@" in normalized) return normalized
    if (WHATSAPP_BARE_PHONE_RE.matches(normalized)) {
        val digits = normalized.filter { it.isDigit() }
        if (digits.isNotEmpty()) return "$digits@s.whatsapp.net"
    }
    return normalized
}

/**
 * Bahar wale mention ke liye valid participant JID, ya `""` — asal
 * `normalize_whatsapp_mention_jid`. Sirf digits wala user aur
 * `s.whatsapp.net` / `lid` domain hi chalta hai.
 */
fun normalizeWhatsappMentionJid(value: String?): String {
    val jid = toWhatsappJid(value)
    val user = jid.substringBefore("@")
    val domain = jid.substringAfter("@", "")
    return if ("@" in jid && user.isNotEmpty() && user.all { it.isDigit() } &&
        domain in setOf("s.whatsapp.net", "lid")
    ) jid else ""
}

/**
 * `lid-mapping-*.json` files se transitively reachable saare
 * identifiers — asal `expand_whatsapp_aliases`. Hamesha normalized
 * input khud bhi shamil hota hai (khaali ho toh khaali set).
 * `sessionDir` null ho toh sirf input wapas (files nahi hain).
 */
fun expandWhatsappAliases(identifier: String?, sessionDir: File? = null): Set<String> {
    val normalized = normalizeWhatsappIdentifier(identifier)
    if (normalized.isEmpty()) return emptySet()
    val resolved = mutableSetOf<String>()
    val queue = ArrayDeque<String>().apply { add(normalized) }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        if (current.isEmpty() || current in resolved ||
            !WHATSAPP_SAFE_IDENTIFIER_RE.matches(current)
        ) continue
        resolved.add(current)
        if (sessionDir == null) continue
        for (suffix in listOf("", "_reverse")) {
            val mappingPath = File(sessionDir, "lid-mapping-$current$suffix.json")
            if (!mappingPath.exists()) continue
            val mapped = runCatching {
                val text = mappingPath.readText(Charsets.UTF_8)
                    .removePrefix("\uFEFF")
                val parsed = WhatsAppJson.parseToJsonElement(text)
                val raw = parsed.toString().trim().trim('"')
                normalizeWhatsappIdentifier(raw)
            }.getOrNull() ?: continue
            if (mapped.isNotEmpty() && mapped !in resolved) queue.add(mapped)
        }
    }
    return resolved
}

/**
 * DM `chat_id` aur group `participant_id` dono ke liye sthir
 * pehchan — asal `canonical_whatsapp_identifier`: aliases me
 * sabse chhota (files na hon toh normalized input hi).
 */
fun canonicalWhatsappIdentifier(identifier: String?, sessionDir: File? = null): String {
    val normalized = normalizeWhatsappIdentifier(identifier)
    if (normalized.isEmpty()) return ""
    val aliases = expandWhatsappAliases(normalized, sessionDir)
    return aliases.minWithOrNull(compareBy({ it.length }, { it })) ?: normalized
}

/** WhatsApp JSON — anjaan fields chhode, null chhode (Telegram jaisa). */
val WhatsAppJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
