package com.hermes.agent.gateway.platforms.weixin

import com.hermes.agent.plugins.platforms.splitTextChunks
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Weixin text / delivery helpers — asal `weixin.py` ke pure
// functions ka Android roop: markdown normalize, copy-friendly
// wrap, delivery splitting, text nikaalna, chat-type guess,
// session-error pehchaan, CDN allowlist. Sab pure hain (koi IO
// nahi) — fixture test inhi par chalta hai.
//
// Do baatein dhyaan me rakhna:
//  - `format_message` = normalize + 120-col wrap (asal
//    `WeixinAdapter.format_message`).
//  - Voice ka Tencent STT kabhi bharosa layak nahi (asal #27300 —
//    Russian audio ka English gibberish transcript aaya tha), isliye
//    raw audio ho toh text khaali chhodo taaki central STT dobara
//    transcribe kare; raw audio na ho toh hi Tencent transcript
//    istemal karo, `[Voice transcription provided by Weixin]` tag ke saath.

private val fenceRegex = Regex("^```([^\\n`]*)\$")
private val headerRegex = Regex("^(#{1,6})\\s+(.+?)\\s*\$")
private val tableRuleRegex = Regex("^\\s*\\|?(?:\\s*:?-{3,}:?\\s*\\|)+\\s*:?-{3,}:?\\s*\\|?\\s*\$")
private val chattyBoldRegex = Regex("^\\*\\*[^*]+\\*\\*\$")
private val numberedRegex = Regex("^\\d+\\.\\s")

/** Ek line: (rstripped line, fence hai?, fence se pehle code block me the?). */
private data class WalkedLine(val line: String, val isFence: Boolean, val inCodeBlock: Boolean)

/** Asal `_walk_markdown_lines`. */
private fun walkMarkdownLines(content: String): List<WalkedLine> {
    var inCodeBlock = false
    val out = mutableListOf<WalkedLine>()
    for (rawLine in content.split("\n")) {
        val line = rawLine.trimEnd()
        val isFence = fenceRegex.matches(line.trim())
        out.add(WalkedLine(line, isFence, inCodeBlock))
        if (isFence) inCodeBlock = !inCodeBlock
    }
    return out
}

/** Asal `_normalize_markdown_blocks`: line rstrip, blank run ek me, code block chhoo mat. */
fun weixinNormalizeMarkdownBlocks(content: String): String {
    val result = mutableListOf<String>()
    var blankRun = 0
    for ((line, isFence, inCodeBlock) in walkMarkdownLines(content)) {
        if (!isFence && !inCodeBlock && line.isBlank()) {
            blankRun++
            if (blankRun <= 1) result.add("")
            continue
        }
        if (isFence || !inCodeBlock) blankRun = 0
        result.add(line)
    }
    return result.joinToString("\n").trim()
}

/** Simple word wrap — asal `textwrap.wrap(..., break_long_words=False, break_on_hyphens=False)`. */
private fun wrapLine(line: String, width: Int): List<String> {
    if (line.length <= width) return listOf(line)
    val out = mutableListOf<String>()
    var rest = line
    while (rest.length > width) {
        val cut = rest.substring(0, width)
        val space = cut.lastIndexOf(' ')
        if (space <= 0) {
            // Ek bhi space nahi — lamba word toote bina poora rakho.
            out.add(rest)
            return out
        }
        out.add(rest.substring(0, space))
        rest = rest.substring(space).trimStart()
    }
    if (rest.isNotEmpty()) out.add(rest)
    return out
}

/** Asal `_wrap_copy_friendly_lines_for_weixin`: lambi display line 120 col par lapeto (code/table nahi). */
fun weixinWrapCopyFriendlyLines(content: String): String {
    if (content.isEmpty()) return content
    val wrapped = mutableListOf<String>()
    for ((line, isFence, inCodeBlock) in walkMarkdownLines(content)) {
        val stripped = line.trim()
        val keep = isFence || inCodeBlock || line.length <= WEIXIN_COPY_LINE_WIDTH ||
            stripped.isEmpty() || stripped.startsWith("|")
        if (keep || tableRuleRegex.matches(stripped)) {
            wrapped.add(line)
        } else {
            wrapped.addAll(wrapLine(line, WEIXIN_COPY_LINE_WIDTH))
        }
    }
    return wrapped.joinToString("\n").trim()
}

/** Asal `WeixinAdapter.format_message`. */
fun weixinFormatMessage(content: String?): String {
    if (content == null) return ""
    return weixinWrapCopyFriendlyLines(weixinNormalizeMarkdownBlocks(content))
}

/** Asal `_split_markdown_blocks`: fence apna block, khaali line block todti hai. */
fun weixinSplitMarkdownBlocks(content: String): List<String> {
    val blocks = mutableListOf<String>()
    val current = mutableListOf<String>()
    fun flush() {
        if (current.isNotEmpty()) {
            blocks.add(current.joinToString("\n").trim())
            current.clear()
        }
    }
    for ((line, isFence, inCodeBlock) in walkMarkdownLines(content)) {
        if (isFence && !inCodeBlock) flush() // khulne wala fence naya block shuru karta hai
        if (isFence || inCodeBlock || line.isNotBlank()) current.add(line) else flush()
        if (isFence && inCodeBlock) flush() // band hone wala fence block khatm karta hai
    }
    flush()
    return blocks.filter { it.isNotEmpty() }
}

/** Asal `_split_delivery_units_for_weixin`: top-level line alag unit; indented line pichhli se judti hai. */
fun weixinSplitDeliveryUnits(content: String): List<String> {
    val units = mutableListOf<String>()
    for (block in weixinSplitMarkdownBlocks(content)) {
        val firstLine = block.split("\n").firstOrNull()?.trim().orEmpty()
        if (fenceRegex.matches(firstLine)) {
            units.add(block)
            continue
        }
        val current = mutableListOf<String>()
        for (rawLine in block.split("\n")) {
            val line = rawLine.trimEnd()
            if (current.isNotEmpty() && line.isNotBlank() && (rawLine.startsWith(" ") || rawLine.startsWith("\t"))) {
                current.add(line)
                continue
            }
            units.add(current.joinToString("\n").trim())
            current.clear()
            if (line.isNotBlank()) current.add(line)
        }
        units.add(current.joinToString("\n").trim())
    }
    return units.filter { it.isNotEmpty() }
}

/** Asal `_looks_like_chatty_line_for_weixin` (48 char tak, koi marker nahi). */
private fun looksLikeChattyLine(line: String): Boolean {
    val stripped = line.trim()
    return stripped.isNotEmpty() && stripped.length <= 48 &&
        !line.startsWith(" ") && !line.startsWith("\t") &&
        !stripped.startsWith(">") && !stripped.startsWith("-") && !stripped.startsWith("*") &&
        !stripped.startsWith("【") && !stripped.startsWith("#") && !stripped.startsWith("|") &&
        !tableRuleRegex.matches(stripped) &&
        !chattyBoldRegex.matches(stripped) &&
        !numberedRegex.containsMatchIn(stripped)
}

/** Asal `_should_split_short_chat_block_for_weixin`: 2-6 chatty lines alag bubbles. */
private fun shouldSplitShortChatBlock(block: String): Boolean {
    val lines = block.split("\n").filter { it.isNotBlank() }
    if (lines.size !in 2..6) return false
    val first = lines[0].trim()
    if (headerRegex.matches(first)) return false
    if (first.length <= 24 && (first.endsWith(":") || first.endsWith("："))) return false
    return lines.all { looksLikeChattyLine(it) }
}

/** Block-aware greedy pack — asal `greedy_pack_blocks` ka Weixin istemal. */
private fun packMarkdownBlocks(content: String, maxLength: Int): List<String> {
    val chunks = mutableListOf<String>()
    var current = StringBuilder()
    fun flush() {
        if (current.isNotEmpty()) {
            chunks.add(current.toString().trim())
            current = StringBuilder()
        }
    }
    for (block in weixinSplitMarkdownBlocks(content)) {
        // Bada block: asal `overflow=truncate_message(block, max_length)`
        // use tukdon me kaat-ta hai (kaat-ta nahi) — shared helper se.
        val pieces = if (block.length <= maxLength) listOf(block) else splitTextChunks(block, maxLength)
        for (piece in pieces) {
            if (current.isEmpty()) {
                current.append(piece)
            } else if (current.length + 1 + piece.length <= maxLength) {
                current.append("\n\n").append(piece)
            } else {
                flush()
                current.append(piece)
            }
        }
    }
    flush()
    return chunks.filter { it.isNotEmpty() }
}

/**
 * Asal `_split_text_for_weixin_delivery`:
 * compact (default) — fit ho toh ek message, chhota chatty exchange
 * ho toh alag bubbles; bada ho toh block-aware pack. Per-line mode
 * (legacy `split_multiline_messages`) — top-level line alag message.
 */
fun weixinSplitTextForDelivery(content: String, maxLength: Int, splitPerLine: Boolean = false): List<String> {
    if (content.isEmpty()) return emptyList()
    if (splitPerLine) {
        if (content.length <= maxLength && "\n" !in content) return listOf(content)
        val chunks = mutableListOf<String>()
        for (unit in weixinSplitDeliveryUnits(content)) {
            if (unit.length <= maxLength) chunks.add(unit) else chunks.addAll(packMarkdownBlocks(unit, maxLength))
        }
        return chunks.filter { it.isNotEmpty() }.ifEmpty { listOf(content) }
    }
    if (content.length > maxLength) {
        return packMarkdownBlocks(content, maxLength).ifEmpty { listOf(content) }
    }
    return if (shouldSplitShortChatBlock(content)) weixinSplitDeliveryUnits(content) else listOf(content)
}

// -- Inbound text nikaalna -------------------------------------------------

private fun JsonObject.str(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun JsonObject.obj(key: String): JsonObject? =
    this[key] as? JsonObject

private fun JsonObject.intOrNull(key: String): Int? =
    this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

/** Asal `_extract_text` — item_list se text; ref_msg (quote) samet. */
fun weixinExtractText(itemList: List<JsonObject>): String {
    for (item in itemList) {
        if (item.intOrNull("type") != WEIXIN_ITEM_TEXT) continue
        val text = item.obj("text_item")?.str("text").orEmpty()
        val ref = item.obj("ref_msg")
        if (ref != null) {
            val refItem = ref.obj("message_item")
            val refType = refItem?.intOrNull("type")
            if (refType != null && refType in setOf(
                    WEIXIN_ITEM_IMAGE, WEIXIN_ITEM_VIDEO, WEIXIN_ITEM_FILE, WEIXIN_ITEM_VOICE
                )
            ) {
                val title = ref.str("title")
                val prefix = if (title.isNotEmpty()) "[引用媒体: $title]" else "[引用媒体]"
                return "$prefix\n$text".trim()
            }
            if (refItem != null) {
                val parts = listOfNotNull(
                    ref.str("title").takeIf { it.isNotEmpty() },
                    weixinExtractText(listOf(refItem)).takeIf { it.isNotEmpty() }
                )
                if (parts.isNotEmpty()) return "[引用: ${parts.joinToString(" | ")}]\n$text".trim()
            }
        }
        return text
    }
    // Voice: Tencent STT sirf tab jab raw audio hi na ho (neeche
    // `_download_media` hamesha audio download karta hai, isliye asal
    // me yeh raasta tabhi chalta hai jab media block khaali ho).
    for (item in itemList) {
        if (item.intOrNull("type") != WEIXIN_ITEM_VOICE) continue
        val voiceItem = item.obj("voice_item") ?: continue
        val voiceText = voiceItem.str("text")
        val hasMedia = voiceItem.obj("media") != null
        if (!hasMedia && voiceText.isNotEmpty()) {
            return "[Voice transcription provided by Weixin]\n$voiceText"
        }
    }
    return ""
}

/** Asal `_message_type_from_media` — mime prefix se type; text `/` se shuru ho toh COMMAND. */
fun weixinMessageTypeFromMedia(mediaTypes: List<String>, text: String): WeixinInboundType {
    for (mime in mediaTypes) {
        when {
            mime.startsWith("image/") -> return WeixinInboundType.PHOTO
            mime.startsWith("video/") -> return WeixinInboundType.VIDEO
            mime.startsWith("audio/") -> return WeixinInboundType.VOICE
        }
    }
    if (mediaTypes.isNotEmpty()) return WeixinInboundType.DOCUMENT
    if (text.startsWith("/")) return WeixinInboundType.COMMAND
    return WeixinInboundType.TEXT
}

/**
 * Asal `_guess_chat_type`: room_id ho ya (to_user_id apna account
 * na ho aur msg_type 1 ho) toh group; warna DM. Group chat id =
 * room_id / to_user_id / from_user_id; DM chat id = from_user_id.
 */
fun weixinGuessChatType(message: JsonObject, accountId: String): Pair<String, String> {
    val roomId = message.str("room_id").ifEmpty { message.str("chat_room_id") }.trim()
    val toUserId = message.str("to_user_id").trim()
    val fromUserId = message.str("from_user_id").trim()
    val msgType = message.intOrNull("msg_type")
    if (roomId.isNotEmpty() || (toUserId.isNotEmpty() && accountId.isNotEmpty() && toUserId != accountId && msgType == 1)) {
        val chatId = roomId.ifEmpty { toUserId }.ifEmpty { fromUserId }
        return "group" to chatId
    }
    return "dm" to fromUserId
}

// -- Session / rate-limit error pehchaan ------------------------------------

/** Asal `_is_stale_session_ret`: `-2` + `unknown error` / `prepare failed` = stale session, rate limit NAHI. */
fun weixinIsStaleSessionRet(ret: Int?, errcode: Int?, errmsg: String?): Boolean {
    if (ret != WEIXIN_RATE_LIMIT_ERRCODE && errcode != WEIXIN_RATE_LIMIT_ERRCODE) return false
    return (errmsg.orEmpty().lowercase()) in setOf("unknown error", "prepare failed")
}

/** Asal `_is_session_expired`: `-14` ya stale `-2`. */
fun weixinIsSessionExpired(resp: JsonObject, ret: Int?, errcode: Int?): Boolean {
    if (ret == WEIXIN_SESSION_EXPIRED_ERRCODE || errcode == WEIXIN_SESSION_EXPIRED_ERRCODE) return true
    val errmsg = resp.str("errmsg").ifEmpty { resp.str("msg") }
    return weixinIsStaleSessionRet(ret, errcode, errmsg)
}

/**
 * Asal `_session_not_ready_error`: stale `-2` jo tokenless re-send
 * ke baad bhi bacha — user ko pehle bot ko message bhejna hoga.
 * Text me "rate limit" NAHI aana chahiye, warna `classify_send_error`
 * ise rate-limited lane me bhej deta hai (asal #80125).
 */
fun weixinSessionNotReadyMessage(ret: Int?, errcode: Int?, errmsg: String?): String =
    "iLink sendmessage session not ready: ret=$ret errcode=$errcode errmsg=${errmsg?.ifEmpty { "unknown error" } ?: "unknown error"}" +
        " — the user must send the bot a message first (or re-pair)"

// -- Media URL allowlist ----------------------------------------------------

/** Asal `_assert_weixin_cdn_url`: sirf http/https + allowlisted host, warna SSRF rokne ke liye mana. */
fun weixinAssertCdnUrl(url: String) {
    val parsed = runCatching { java.net.URI(url) }.getOrNull()
        ?: throw IllegalArgumentException("Unparseable media URL: $url")
    val scheme = (parsed.scheme ?: "").lowercase()
    if (scheme != "http" && scheme != "https") {
        throw IllegalArgumentException("Media URL has disallowed scheme '$scheme'; only http/https are permitted.")
    }
    val host = parsed.host.orEmpty().lowercase()
    if (host !in WEIXIN_CDN_ALLOWLIST) {
        throw IllegalArgumentException("Media URL host '$host' is not in the WeChat CDN allowlist. Refusing to fetch to prevent SSRF.")
    }
}

/** Asal `_safe_id` — log me id ka pehla hissa (default 8). */
fun weixinSafeId(value: String?, keep: Int = 8): String {
    val raw = value?.trim().orEmpty()
    return if (raw.isEmpty()) "?" else raw.take(keep)
}

/** `item_list` JsonArray → JsonObject list (helper, pure). */
fun weixinItemList(message: JsonObject): List<JsonObject> =
    runCatching {
        message["item_list"]?.jsonArray?.mapNotNull { it as? JsonObject } ?: emptyList()
    }.getOrDefault(emptyList())
