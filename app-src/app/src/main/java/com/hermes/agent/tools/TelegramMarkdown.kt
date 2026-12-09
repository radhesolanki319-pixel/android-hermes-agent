package com.hermes.agent.tools

/**
 * Telegram Markdown — PARITY_LIST §6a (`send_message` ke liye).
 *
 * Asal roop: `plugins/platforms/telegram/adapter.py` ka
 * `TelegramAdapter.format_message` (+ `_escape_mdv2`, `_strip_mdv2`,
 * `_escape_bare_bracket`, `_separate_chunk_indicator_from_fence`,
 * `_message_thread_id_for_send`), `gateway/platforms/helpers.py` ka
 * `convert_table_to_bullets` (+ `_render_table_block`,
 * `is_table_row` — `split_markdown_table_row` `MarkdownTables.kt` me hai) aur
 * `plugins/platforms/telegram/telegram_ids.py` (`normalize_telegram_chat_id`,
 * `looks_like_telegram_username`, `parse_telegram_username_target`).
 *
 * Android roop ke niyam (pakka):
 * - Markdown → MarkdownV2 conversion akshar-ba-akshar: code pehle
 *   placeholders ke peeche chhupata hai (kabhi badalta nahi), phir
 *   links/headers/bold/italic/strike/spoiler/blockquote, phir baaki
 *   text escape, phir placeholders ulta kram me wapas, aakhir me
 *   bare `( ) { }` ka safety net (code spans ke andar nahi).
 * - GFM pipe tables pehle bullet groups bante hain (MarkdownV2 me
 *   table syntax hai hi nahi).
 * - `formatMessage` sirf text ka kaam hai — koi network nahi.
 */

/** Asal `_MDV2_ESCAPE_RE` — MarkdownV2 ke khaas akshar. */
private val MDV2_ESCAPE_RE = Regex("([_*\\[\\]()~`>#\\+\\-=|{}.!\\\\])")

/** Asal `_escape_mdv2` — khaas aksharon ke aage backslash. */
fun escapeMdv2(text: String): String = MDV2_ESCAPE_RE.replace(text) { "\\${it.groupValues[1]}" }

/** Asal `_strip_mdv2` — MarkdownV2 escapes aur formatting markers hatana (plain-text fallback). */
fun stripMdv2(text: String): String {
    var cleaned = Regex("\\\\([_*\\[\\]()~`>#\\+\\-=|{}.!\\\\])").replace(text) { it.groupValues[1] }
    cleaned = Regex("\\*\\*([^*]+)\\*\\*").replace(cleaned) { it.groupValues[1] } // **bold** BEFORE *bold*
    cleaned = Regex("\\*([^*]+)\\*").replace(cleaned) { it.groupValues[1] }
    cleaned = Regex("(?<!\\w)_([^_]+)_(?!\\w)").replace(cleaned) { it.groupValues[1] } // italic; snake_case bachta hai
    cleaned = Regex("~([^~]+)~").replace(cleaned) { it.groupValues[1] }
    cleaned = Regex("\\|\\|([^|]+)\\|\\|").replace(cleaned) { it.groupValues[1] }
    return cleaned
}

/** Asal `is_table_row` — line table data row lagti hai ya nahi. */
fun isTableRow(line: String): Boolean = '|' in line.trim()

/** Asal `TABLE_SEPARATOR_RE` — `| --- | --- |` wali separator line. */
private val TABLE_SEPARATOR_RE =
    Regex("^\\s*\\|?\\s*:?-+:?\\s*(?:\\|\\s*:?-+:?\\s*){1,}\\|?\\s*\$")

/** Asal `_render_table_block` — GFM table → bold-heading + bullet groups. */
fun renderTableBlock(tableBlock: List<String>): String {
    val headers = if (tableBlock.size >= 3) splitMarkdownTableRow(tableBlock[0]) else emptyList()
    if (headers.size < 2) return tableBlock.joinToString("\n")
    val hasRowLabelCol = splitMarkdownTableRow(tableBlock[2]).size == headers.size + 1
    val renderedGroups = mutableListOf<String>()
    for ((index, row) in tableBlock.drop(2).withIndex()) {
        val rowIndex = index + 1
        val cells = splitMarkdownTableRow(row)
        val heading: String
        val dataCells: List<String>
        if (hasRowLabelCol) {
            heading = if (cells.isNotEmpty() && cells[0].isNotEmpty()) cells[0] else "Row $rowIndex"
            dataCells = cells.drop(1)
        } else {
            heading = cells.firstOrNull { it.isNotEmpty() } ?: "Row $rowIndex"
            dataCells = cells
        }
        val padded = (dataCells + List(headers.size) { "" }).take(headers.size)
        val bullets = headers.zip(padded)
            .filter { (header, value) -> hasRowLabelCol || value != heading }
            .map { (header, value) -> "• $header: $value" }
        renderedGroups.add((listOf("**$heading**") + bullets).joinToString("\n"))
    }
    return renderedGroups.joinToString("\n\n")
}

/** Asal `convert_table_to_bullets` — GFM pipe tables → bold-heading + bullet groups; fenced code chhoota nahi. */
fun convertTableToBullets(text: String): String {
    if ('|' !in text || '-' !in text) return text
    val lines = text.split("\n")
    val out = mutableListOf<String>()
    var inFence = false
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val isFenceLine = line.trimStart().startsWith("```")
        inFence = inFence xor isFenceLine
        if (!inFence && !isFenceLine && '|' in line && i + 1 < lines.size &&
            TABLE_SEPARATOR_RE.matches(lines[i + 1])
        ) {
            var j = i + 2
            while (j < lines.size && isTableRow(lines[j])) j++
            out.add(renderTableBlock(lines.subList(i, j)))
            i = j
        } else {
            out.add(line)
            i++
        }
    }
    return out.joinToString("\n")
}

/** Asal `_escape_bare_bracket` — bare `( ) { }` escape karo, pehle se escaped ya link wale nahi. */
fun escapeBareBracket(match: MatchResult, seg: String): String {
    val s = match.range.first
    val ch = match.value
    if (s > 0 && seg[s - 1] == '\\') return ch // pehle se escaped
    if (ch == "(" && s > 0 && seg[s - 1] == ']') return ch // link `[text](url)` kholta hai
    if (ch == ")") { // link URL band karta hai? peeche chal kar depth dekho
        val before = seg.substring(0, s)
        if ("](" in before || "](http" in before) {
            var depth = 0
            var j = s - 1
            while (j >= maxOf(s - 2000, 0)) {
                if (seg[j] == '(') {
                    depth--
                    if (depth < 0) {
                        if (j > 0 && seg[j - 1] == ']') return ch
                        break
                    }
                } else if (seg[j] == ')') {
                    depth++
                }
                j--
            }
        }
    }
    return "\\$ch"
}

private val CHUNK_INDICATOR_ON_FENCE_RE =
    Regex("^``` (?:\\\\)?\\(\\d+/\\d+(?:\\\\)?\\)\$", RegexOption.MULTILINE)

/** Asal `_separate_chunk_indicator_from_fence` — fence par chipka `(N/M)` marker apni line par. */
fun separateChunkIndicatorFromFence(text: String): String =
    CHUNK_INDICATOR_ON_FENCE_RE.replace(text) { "```\n${it.value.removePrefix("``` ")}" }

/**
 * Asal `TelegramAdapter.format_message` — standard markdown → Telegram
 * MarkdownV2: code placeholders ke peeche (kabhi badalta nahi), markdown
 * constructs MarkdownV2 syntax me, baaki sab escape.
 */
fun formatTelegramMessage(content: String): String {
    if (content.isEmpty()) return content
    val placeholders = LinkedHashMap<String, String>()
    var counter = 0
    fun ph(value: String): String {
        val key = "\u0000PH$counter\u0000"
        counter++
        placeholders[key] = value
        return key
    }
    fun phWrap(open: String, close: String): (MatchResult) -> String =
        { m -> ph("$open${escapeMdv2(m.groupValues[1])}$close") }

    // 0) GFM pipe tables pehle Telegram-friendly row groups me badlo.
    var text = convertTableToBullets(content)

    // 1) Fenced code blocks bachao (``` ... ```).
    val fencedRe = Regex(
        "^((?:(?!```)[^\n])*)(```[^`\n]*\n)([\\s\\S]*?)(^[ \t]*```)[ \t]*\r?\$",
        setOf(RegexOption.MULTILINE)
    )
    text = fencedRe.replace(text) { m ->
        val prefix = m.groupValues[1]
        val opening = m.groupValues[2]
        var body = m.groupValues[3]
        val closing = m.groupValues[4]
        body = body.replace("\\", "\\\\").replace("`", "\\`")
        prefix + ph(opening + body + closing)
    }

    // 2) Inline code (`...`) — andar `\` escape karo.
    text = Regex("(`[^`]+`)").replace(text) { m -> ph(m.groupValues[1].replace("\\", "\\\\")) }

    // 3) Markdown links — display text escape; URL me sirf `)` aur `\` escape.
    text = Regex("\\[([^\\]]+)\\]\\(([^()]*(?:\\([^()]*\\)[^()]*)*)\\)").replace(text) { m ->
        val url = m.groupValues[2].replace("\\", "\\\\").replace(")", "\\)")
        ph("[${escapeMdv2(m.groupValues[1])}]($url)")
    }
    // 4) Headers (## Title) → bold *Title*, andar ka ** hatakar.
    text = Regex("^#{1,6}\\s+(.+)\$", RegexOption.MULTILINE).replace(text) { m ->
        val inner = Regex("\\*\\*(.+?)\\*\\*").replace(m.groupValues[1].trim()) { it.groupValues[1] }
        ph("*${escapeMdv2(inner)}*")
    }
    // 5) Bold **text** → *text*; 6) Italic *text* → _text_; 7) Strike ~~text~~ → ~text~; 8) Spoiler ||text|| waisa hi.
    text = Regex("\\*\\*(.+?)\\*\\*").replace(text, phWrap("*", "*"))
    text = Regex("\\*([^*\n]+)\\*").replace(text, phWrap("_", "_"))
    text = Regex("~~(.+?)~~").replace(text, phWrap("~", "~"))
    text = Regex("\\|\\|(.+?)\\|\\|").replace(text, phWrap("||", "||"))
    // 9) Blockquotes — aage wala `>` escape se bachao; expandable quotes (**> ... ||).
    text = Regex("^((?:\\*\\*)?>{1,3}) (.+)\$", RegexOption.MULTILINE).replace(text) { m ->
        val prefix = m.groupValues[1]
        val content2 = m.groupValues[2]
        if (prefix.startsWith("**") && content2.endsWith("||")) {
            ph("$prefix ${escapeMdv2(content2.dropLast(2))}||")
        } else {
            ph("$prefix ${escapeMdv2(content2)}")
        }
    }
    // 10) Baaki khaas akshar escape karo.
    text = escapeMdv2(text)
    // 11) Placeholders ulta kram me wapas (nested placeholders sulajh jayein).
    for (key in placeholders.keys.reversed()) {
        text = text.replace(key, placeholders.getValue(key))
    }
    // 12) Safety net: bare ( ) { } escape karo, ``` ya ` spans ke andar nahi.
    val codeSpanRe = Regex("(```[\\s\\S]*?```|`[^`]+`)")
    val parts = mutableListOf<String>()
    var cursor = 0
    for (m in codeSpanRe.findAll(text)) {
        val before = text.substring(cursor, m.range.first)
        parts.add(Regex("[(){}]").replace(before) { escapeBareBracket(it, before) })
        parts.add(m.value) // code ke andar — chhoota nahi
        cursor = m.range.last + 1
    }
    val tail = text.substring(cursor)
    parts.add(Regex("[(){}]").replace(tail) { escapeBareBracket(it, tail) })
    return parts.joinToString("")
}

/** Asal `_message_thread_id_for_send` — forum "General" (thread "1") Bot API reject karta hai, isliye null. */
fun telegramThreadIdForSend(threadId: String?): Long? {
    if (threadId.isNullOrEmpty() || threadId == "1") return null
    return threadId.toLong()
}

private val TELEGRAM_USERNAME_RE = Regex("@[A-Za-z0-9_]{4,32}")

/**
 * Asal `normalize_telegram_chat_id` — numeric (negative channel IDs
 * samet) `Long`, baaki (jaise `@username`) stripped string; kabhi throw nahi.
 */
fun normalizeTelegramChatId(chatId: Any?): Any {
    val chatIdStr = chatId.toString().trim()
    return chatIdStr.toLongOrNull() ?: chatIdStr
}

/** Asal `looks_like_telegram_username` — `@username` roop hai ya nahi. */
fun looksLikeTelegramUsername(chatId: Any?): Boolean =
    TELEGRAM_USERNAME_RE.matches(chatId.toString().trim())

/** Asal `parse_telegram_username_target` — `@username` ho toh wahi, warna null. */
fun parseTelegramUsernameTarget(targetRef: Any?): String? {
    val value = targetRef.toString().trim()
    return if (looksLikeTelegramUsername(value)) value else null
}
