package com.hermes.agent.plugins.platforms.whatsapp

import java.io.File

// WhatsApp shared behavior — asal `gateway/platforms/whatsapp_common.py`
// (`WhatsAppBehaviorMixin`) + `gateway/platforms/access_policy_mixin.py`
// (`OwnAccessPolicyMixin`) ka Android roop.
//
// Dono WhatsApp transports (Baileys bridge plugin aur Cloud API)
// yahi gating / mention / formatting share karte hain; isliye yeh
// file transport-agnostic hai — koi HTTP, koi Node, koi Graph nahi.
//
// Android form: env vars nahi hote — config `extra` map hi sach
// hai (HermesApp `platforms.whatsapp` / `platforms.whatsapp_cloud`
// section + Keystore se banata hai). Pairing approve/revoke bina
// restart laagu ho, isliye env-seeded allowlist ke liye
// `liveAllowlistReader` diya ja sakta hai (asal `_live_dm_allow_from`).

/** Asal `MAX_MESSAGE_LENGTH` — UX limit, protocol max ~65K nahi. */
const val WHATSAPP_MAX_MESSAGE_LENGTH = 4096

/** Baileys adapter ka split threshold — WhatsApp ~65K deta hai. */
const val WHATSAPP_SPLIT_THRESHOLD = 6000

/** Text-readable document inject — asal `_TEXT_INJECT_EXTS`. */
val WHATSAPP_TEXT_INJECT_EXTS = setOf(
    ".txt", ".md", ".csv", ".json", ".xml", ".yaml", ".yml", ".log",
    ".py", ".js", ".ts", ".html", ".css"
)

/** Document text inject cap — asal `_MAX_TEXT_INJECT_BYTES` 100KB. */
const val WHATSAPP_MAX_TEXT_INJECT_BYTES = 100 * 1024

/** Self-chat mode me outgoing reply prefix — asal `DEFAULT_REPLY_PREFIX`. */
const val WHATSAPP_DEFAULT_REPLY_PREFIX = "☤ *Hermes Agent*\n────────────\n"

/** DM / group policy — asal `open|allowlist|disabled|pairing`. */
enum class WhatsAppPolicyKind { OPEN, ALLOWLIST, DISABLED, PAIRING }

/** Policy kind parse — anjaan value `open` nahi, `disabled` banti hai (fail-closed). */
fun whatsappPolicyKind(raw: String?): WhatsAppPolicyKind = when (raw?.trim()?.lowercase()) {
    "open" -> WhatsAppPolicyKind.OPEN
    "allowlist" -> WhatsAppPolicyKind.ALLOWLIST
    "pairing" -> WhatsAppPolicyKind.PAIRING
    else -> WhatsAppPolicyKind.DISABLED
}

/**
 * WhatsApp behavior policy — mixin contract attributes ka Kotlin
 * roop. `extra` se `whatsappPolicyFromExtra` banata hai.
 *
 * @param sessionDir lid-mapping files ki jagah (alias expansion);
 *   null = files nahi (expansion sirf normalized input).
 * @param liveAllowlistReader env-seeded DM allowlist ko live
 *   padhne wala (pairing revoke bina restart); null = in-memory
 *   set hi sach (config-seeded adapters ka niyam).
 */
data class WhatsAppPolicy(
    val dmPolicy: WhatsAppPolicyKind = WhatsAppPolicyKind.PAIRING,
    val groupPolicy: WhatsAppPolicyKind = WhatsAppPolicyKind.PAIRING,
    val allowFrom: Set<String> = emptySet(),
    val groupAllowFrom: Set<String> = emptySet(),
    val mentionPatterns: List<Regex> = emptyList(),
    val replyPrefix: String? = null,
    val requireMention: Boolean = false,
    val freeResponseChats: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    /** DM allowlist ka source — "config" ya env key ka naam. */
    val dmAllowlistSource: String? = null,
    val liveAllowlistReader: ((String) -> Set<String>?)? = null,
    val sessionDir: File? = null,
    /** Bridge mode — "self-chat" (default) ya koi aur. */
    val mode: String = "self-chat"
) {
    /** Asal `_live_dm_allow_from` — env-seeded list live padho. */
    fun liveDmAllowFrom(): Set<String> {
        val source = dmAllowlistSource
        if (source != null && source != "config") {
            val live = liveAllowlistReader?.invoke(source) ?: return emptySet()
            return live
        }
        return allowFrom.toSet()
    }

    /** Asal `_effective_reply_prefix` (Baileys) — Cloud override neeche. */
    fun effectiveReplyPrefix(): String {
        if (mode != "self-chat") return ""
        val explicit = replyPrefix
        if (explicit != null) return explicit.replace("\\n", "\n")
        return WHATSAPP_DEFAULT_REPLY_PREFIX
    }

    /** Asal `_outgoing_chunk_limit` — prefix ke liye jagah chhodo. */
    fun outgoingChunkLimit(): Int =
        maxOf(1024, WHATSAPP_MAX_MESSAGE_LENGTH - effectiveReplyPrefix().length)
}

/** Cloud API ka reply prefix — self-chat concept nahi, default khaali. */
fun WhatsAppPolicy.cloudEffectiveReplyPrefix(): String =
    replyPrefix?.replace("\\n", "\n") ?: ""

/** Cloud ka chunk limit — prefix aam taur par khaali hota hai. */
fun WhatsAppPolicy.cloudOutgoingChunkLimit(): Int =
    maxOf(1024, WHATSAPP_MAX_MESSAGE_LENGTH - cloudEffectiveReplyPrefix().length)

/**
 * Allowlist parse — asal `_coerce_allow_list`: config list ya
 * JSON-list string, warna CSV string; khaali entries chhodo.
 */
fun coerceWhatsappAllowList(raw: Any?): Set<String> {
    if (raw == null) return emptySet()
    val parts: List<String> = when (raw) {
        is Collection<*> -> raw.mapNotNull { it?.toString() }
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.startsWith("[")) {
                runCatching {
                    val el = WhatsAppJson.parseToJsonElement(trimmed)
                    (el as? kotlinx.serialization.json.JsonArray)
                        ?.mapNotNull { it.toString().trim().trim('"') }
                }.getOrNull() ?: trimmed.split(",")
            } else trimmed.split(",")
        }
        else -> listOf(raw.toString())
    }
    return parts.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/**
 * Allowlist source chunao — asal `_select_allowlist`: config key
 * ki *maujoodgi* jeetti hai (khaali list bhi authoritative),
 * phir pehli truthy env carrier; kuch na ho toh `(null, null)`.
 * Android par env carrier ki jagah `extra` ke legacy keys hain.
 */
fun selectWhatsappAllowlist(
    extra: Map<String, Any?>,
    configKeys: List<String>,
    envKeys: List<String>,
    readEnv: (String) -> Any?
): Pair<String?, Any?> {
    for (key in configKeys) {
        if (key in extra) return "config" to extra[key]
    }
    for (env in envKeys) {
        val raw = readEnv(env)
        if (raw != null && raw.toString().isNotBlank()) return env to raw
    }
    return null to null
}

/** Device-qualified id (`<user>:<device>@lid`) ko bare roop me lao. */
fun normalizeWhatsappId(value: String?): String {
    if (value.isNullOrEmpty()) return ""
    return value.trim().replace(Regex(":\\d+(?=@)"), "")
}

/** Status/Channel broadcast — kabhi jawab nahi (asal `_is_broadcast_chat`). */
fun isWhatsappBroadcastChat(chatId: String?): Boolean {
    val cid = (chatId ?: "").trim().lowercase()
    return cid == "status@broadcast" || cid.endsWith("@broadcast") || cid.endsWith("@newsletter")
}

/**
 * Allowlist match — asal `_matches_whatsapp_allowlist`: seedha
 * match, `*` wildcard, phir phone/LID alias expansion dono taraf.
 */
fun matchesWhatsappAllowlist(
    candidate: String,
    allowFrom: Set<String>,
    sessionDir: File? = null
): Boolean {
    if (allowFrom.isEmpty()) return false
    if (candidate in allowFrom) return true
    val candidateAliases = expandWhatsappAliases(candidate, sessionDir)
    if (candidateAliases.isEmpty()) return false
    return allowFrom.any { entry ->
        entry == "*" ||
            normalizeWhatsappIdentifier(entry) in candidateAliases ||
            expandWhatsappAliases(entry, sessionDir).intersect(candidateAliases).isNotEmpty()
    }
}

/** Asal `_is_dm_allowed` — strict auth; pairing ka matlab access nahi. */
fun WhatsAppPolicy.isDmAllowed(senderId: String): Boolean {
    if (dmPolicy == WhatsAppPolicyKind.ALLOWLIST) {
        return matchesWhatsappAllowlist(senderId, liveDmAllowFrom(), sessionDir)
    }
    return dmPolicy == WhatsAppPolicyKind.OPEN && allowAllUsers
}

/**
 * Asal `_is_dm_intake_allowed` — pairing sabko andar aane deta hai
 * (handshake baad me); khaali principal kabhi nahi.
 */
fun WhatsAppPolicy.isDmIntakeAllowed(senderId: String): Boolean {
    val principal = senderId.trim()
    if (principal.isEmpty()) return false
    return dmPolicy == WhatsAppPolicyKind.PAIRING || isDmAllowed(principal)
}

/**
 * Asal `_is_group_allowed` — `disabled`/`pairing`/anjaan kabhi
 * group traffic forward nahi karte.
 */
fun WhatsAppPolicy.isGroupAllowed(chatId: String): Boolean {
    if (groupPolicy == WhatsAppPolicyKind.ALLOWLIST) {
        return matchesWhatsappAllowlist(chatId, groupAllowFrom, sessionDir)
    }
    return groupPolicy == WhatsAppPolicyKind.OPEN
}

/** Gating ke liye inbound message ka zaroori hissa. */
data class WhatsAppGateInput(
    val chatId: String,
    val senderId: String,
    val isGroup: Boolean,
    val body: String,
    /** Bridge ke `botIds` — Cloud webhook me nahi hote. */
    val botIds: List<String> = emptyList(),
    val mentionedIds: List<String> = emptyList(),
    val quotedParticipant: String? = null
)

/** Asal `_bot_ids_from_message` — device suffix hata kar set banao. */
fun WhatsAppGateInput.botIdSet(): Set<String> =
    botIds.mapNotNull { normalizeWhatsappId(it).takeIf { id -> id.isNotEmpty() } }.toSet()

/** Asal `_message_is_reply_to_bot`. */
fun WhatsAppGateInput.isReplyToBot(): Boolean {
    val quoted = normalizeWhatsappId(quotedParticipant)
    return quoted.isNotEmpty() && quoted in botIdSet()
}

/** Asal `_message_mentions_bot` — id match ya body me `@bare` / bare id. */
fun WhatsAppGateInput.mentionsBot(): Boolean {
    val botIds = botIdSet()
    if (botIds.isEmpty()) return false
    val mentioned = mentionedIds.mapNotNull {
        normalizeWhatsappId(it).takeIf { id -> id.isNotEmpty() }
    }.toSet()
    if (mentioned.intersect(botIds).isNotEmpty()) return true
    val lowerBody = body.lowercase()
    return botIds.any { botId ->
        val bare = botId.substringBefore("@").lowercase()
        bare.isNotEmpty() && ("@$bare" in lowerBody || bare in lowerBody)
    }
}

/** Asal `_message_matches_mention_patterns`. */
fun WhatsAppGateInput.matchesMentionPatterns(patterns: List<Regex>): Boolean =
    patterns.any { it.containsMatchIn(body) }

/**
 * Asal `_clean_bot_mention_text` — group body se apna @handle hatao.
 * Kuch na bache toh asal text wapas (khaali body nahi bhejte).
 */
fun WhatsAppGateInput.cleanBotMentionText(text: String): String {
    if (text.isEmpty()) return text
    var cleaned = text
    for (botId in botIdSet()) {
        val bareId = botId.substringBefore("@")
        if (bareId.isNotEmpty()) {
            cleaned = cleaned.replace(Regex("@${Regex.escape(bareId)}\\b[, :\\-]*\\s*"), "")
        }
    }
    return cleaned.trim().ifEmpty { text }
}

/**
 * Asal `_should_process_message` — broadcast kabhi nahi; DM me
 * intake gate; group me allowlist phir mention / free-response.
 */
fun WhatsAppPolicy.shouldProcessMessage(input: WhatsAppGateInput): Boolean {
    if (isWhatsappBroadcastChat(input.chatId)) return false
    if (!input.isGroup) {
        return isDmIntakeAllowed(input.senderId)
    }
    if (!isGroupAllowed(input.chatId)) return false
    if (input.chatId in freeResponseChats || !requireMention) return true
    return input.body.trim().startsWith("/") ||
        input.isReplyToBot() ||
        input.mentionsBot() ||
        input.matchesMentionPatterns(mentionPatterns)
}

// -- Outbound formatting (asal `format_message` / `_sanitize_outbound_text`) --

private val WHATSAPP_INVISIBLE_CHARS_RE = Regex("[\\u200B\\u2060\\u2063\\uFEFF]")
private val WHATSAPP_ODD_SPACE_RE = Regex("[\\u00A0\\u1680\\u180E\\u2000-\\u200A\\u202F\\u205F\\u3000]")

/**
 * Asal `_sanitize_outbound_text` — zero-width format chars hatao,
 * ajeeb unicode spaces ko saada space banao (WhatsApp unhe
 * mojibake prefix ki tarah dikhata hai). Emoji joiner rehte hain.
 */
fun sanitizeWhatsappOutboundText(content: String): String {
    if (content.isEmpty()) return content
    return WHATSAPP_ODD_SPACE_RE.replace(
        WHATSAPP_INVISIBLE_CHARS_RE.replace(content, ""),
        " "
    )
}

private fun stashWhatsappPattern(text: String, pattern: Regex, tag: String): Pair<String, List<String>> {
    val saved = mutableListOf<String>()
    val replaced = pattern.replace(text) { match ->
        saved.add(match.value)
        "\u0000$tag${saved.size - 1}\u0000"
    }
    return replaced to saved
}

private fun headerToWhatsappBold(match: MatchResult): String {
    var inner = match.groupValues[1].trim()
    while (inner.length > 1 && inner.startsWith("*") && inner.endsWith("*")) {
        inner = inner.substring(1, inner.length - 1).trim()
    }
    return "*$inner*"
}

/**
 * Markdown → WhatsApp syntax (`*bold*`, `_italic_`, `~strike~`) —
 * asal `format_message`. Fenced aur inline code placeholder se
 * bachaye jate hain; italic bold se PEHLE (warna `**bold**`
 * italic ban jata hai).
 */
fun formatWhatsappMessage(content: String): String {
    if (content.isEmpty()) return content
    val (fenced, fences) = stashWhatsappPattern(
        sanitizeWhatsappOutboundText(content),
        Regex("```[\\s\\S]*?```"), "FENCE"
    )
    val (coded, codes) = stashWhatsappPattern(fenced, Regex("`[^`\n]+`"), "CODE")
    var result = coded
    result = Regex("(?<!\\*)\\*(?!\\s|\\*)([^*\\n]*?\\S[^*\\n]*?)\\*(?!\\*)")
        .replace(result, "_$1_")
    result = Regex("\\*\\*(.+?)\\*\\*").replace(result, "*$1*")
    result = Regex("__(.+?)__").replace(result, "*$1*")
    result = Regex("~~(.+?)~~").replace(result, "~$1~")
    result = Regex("^#{1,6}\\s+(.+)$", RegexOption.MULTILINE)
        .replace(result, ::headerToWhatsappBold)
    result = Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)").replace(result, "$1 ($2)")
    for ((tag, saved) in listOf("FENCE" to fences, "CODE" to codes)) {
        for ((i, original) in saved.withIndex()) {
            result = result.replace("\u0000$tag$i\u0000", original)
        }
    }
    return result
}

/** WhatsApp codepoint length — Python `len()` jaisi (UTF-16 nahi). */
fun whatsappLen(s: String): Int = s.codePointCount(0, s.length)
