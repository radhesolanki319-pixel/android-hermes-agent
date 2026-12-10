package com.hermes.agent.tts

/**
 * TTS ke liye text safai — PARITY_LIST §11 "TTS ke providers" (hissa).
 *
 * Asal roop: `tools/tts_text_normalize.py` (300 lines) — deterministic
 * cleanup jo assistant ke Markdown ko bolne layak script banata hai.
 * Explicit TTS calls, gateway auto-TTS, voice-mode streaming aur web
 * dashboard — sab yahi pipeline istemal karte hain.
 *
 * Pipeline (asal `prepare_spoken_text` ka order — badlo mat):
 * 1. `stripNonspokenBlocks` — `<think>` reasoning + file-mutation
 *    verifier footer hataye (sunna nahi, dekhna hai).
 * 2. `stripMarkdownForTts` — code fence, link, URL, MEDIA: path,
 *    bold/italic, heading (agali line me fold), list, table pipe.
 * 3. `normalizeSymbolsForTts` — temperature/unit/currency/%/emoji
 *    ko bolne layak shabdon me badlo.
 * 4. `pruneIdentifierTokensForTts` — file naam, hash, UUID, dense
 *    model ID khaamosh karo (voice akshar-akshar padhta hai).
 * 5. `smoothWhitespaceForTts` — line ko jumlo me baanto, heading
 *    ko lead-in banao ("Weather, it will be sunny").
 * 6. `flattenNewlinesForPayload` — newline-sensitive providers
 *    (jaise Kokoro) pehle newline par kat dete hain — ek line banao.
 * Phir `maxChars` cap (default 4000).
 *
 * Note: yeh sirf safai hai — koi rewrite nahi. Jo text diya gaya,
 * usi ke shabd bole jate hain.
 */

/** Heading sentinel — asal `_HEAD = "\x00"` (heading agali line me fold hoti hai). */
private const val HEAD: Char = '\u0000'

private val MD_CODE_BLOCK_RE = Regex("```[\\s\\S]*?```")
private val MD_LINK_RE = Regex("\\[([^\\]]+)\\]\\((?:[^()]|\\([^)]*\\))*\\)")
private val MD_IMAGE_RE = Regex("!\\[([^\\]]*)\\]\\((?:[^()]|\\([^)]*\\))*\\)")
private val MD_INLINE_CODE_RE = Regex("`([^`]+)`")
private val MD_BOLD_RE = Regex("\\*\\*(.+?)\\*\\*", RegexOption.DOT_MATCHES_ALL)
private val MD_UNDERSCORE_BOLD_RE = Regex("__(.+?)__", RegexOption.DOT_MATCHES_ALL)
private val MD_ITALIC_RE = Regex("(?<!\\*)\\*(?!\\*)(.+?)(?<!\\*)\\*(?!\\*)", RegexOption.DOT_MATCHES_ALL)
private val MD_UNDERSCORE_ITALIC_RE = Regex("(?<!_)_(?!_)(.+?)(?<!_)_(?!_)", RegexOption.DOT_MATCHES_ALL)
private val MD_STRIKE_RE = Regex("~~(.+?)~~", RegexOption.DOT_MATCHES_ALL)
private val MD_HEADING_LINE_RE = Regex("^[ \\t]{0,3}#{1,6}[ \\t]+(.+?)[ \\t]*#*[ \\t]*\$", RegexOption.MULTILINE)
private val MD_BLOCKQUOTE_RE = Regex("^\\s*>\\s?", RegexOption.MULTILINE)
private val MD_LIST_ITEM_RE = Regex("^\\s*(?:[-*+]|\\d+[.)])\\s+", RegexOption.MULTILINE)
private val MD_HR_RE = Regex("^\\s*[-*_]{3,}\\s*\$", RegexOption.MULTILINE)
private val MD_TABLE_PIPE_RE = Regex("\\s*\\|\\s*")
private val URL_RE = Regex("https?://\\S+")
private val MEDIA_PATH_RE = Regex("MEDIA:\\S+?(?=[.,;:!?)\\]]*(?:\\s|\$))")

private val VARIATION_SELECTOR_RE = Regex("[\\uFE0E\\uFE0F]")

/**
 * Emoji/pictograph hataye — asal `_EMOJI_RE` ke ranges (code point
 * se). Regex me surrogate-pair range likhna Java me crash karta
 * hai, isliye code point scan hai.
 */
fun stripEmoji(text: String): String {
    if (text.isEmpty()) return ""
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val len = Character.charCount(cp)
        if (!isEmojiCodePoint(cp)) out.append(text, i, i + len)
        i += len
    }
    return out.toString()
}

/** Asal `_EMOJI_RE` ke ranges (☀ U+2600 se ➿ U+27BF tak bhi). */
fun isEmojiCodePoint(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF ||
    cp in 0x1F300..0x1F5FF || cp in 0x1F600..0x1F64F || cp in 0x1F680..0x1F6FF ||
    cp in 0x1F700..0x1F77F || cp in 0x1F780..0x1F7FF || cp in 0x1F800..0x1F8FF ||
    cp in 0x1F900..0x1F9FF || cp in 0x1FA00..0x1FAFF || cp in 0x2600..0x27BF

private val THINK_BLOCK_RE = Regex("<think[\\s>].*?</think>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
private val THINK_BLOCK_OPEN_RE = Regex("<think[\\s>].*\\z", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
private val VERIFIER_FOOTER_RE = Regex("^\\s*⚠️?\\s*File-mutation verifier:.*(?:\\n[ \\t]+•.*)*", RegexOption.MULTILINE)

/** Markdown/Telegram formatting hatakar padhne layak shabd rakho. */
fun stripMarkdownForTts(text: String): String {
    if (text.isEmpty()) return ""
    var t = htmlUnescape(text)
    t = MD_CODE_BLOCK_RE.replace(t, " ")
    t = MD_IMAGE_RE.replace(t) { m -> if (m.groupValues[1].isNotEmpty()) " ${m.groupValues[1]} " else " " }
    t = MD_LINK_RE.replace(t, "$1")
    t = URL_RE.replace(t, "")
    t = MEDIA_PATH_RE.replace(t, " ")
    t = MD_INLINE_CODE_RE.replace(t, "$1")
    t = MD_BOLD_RE.replace(t, "$1")
    t = MD_UNDERSCORE_BOLD_RE.replace(t, "$1")
    t = MD_ITALIC_RE.replace(t, "$1")
    t = MD_UNDERSCORE_ITALIC_RE.replace(t, "$1")
    t = MD_STRIKE_RE.replace(t, "$1")
    // Heading ko mark karo (sirf delete mat karo): dekho HEAD.
    t = MD_HEADING_LINE_RE.replace(t) { m -> m.groupValues[1].trimEnd() + HEAD }
    t = MD_BLOCKQUOTE_RE.replace(t, "")
    t = MD_LIST_ITEM_RE.replace(t, "")
    t = MD_HR_RE.replace(t, "")
    // Bache hue table pipe pause bante hain, "vertical bar" nahi bola jata.
    return MD_TABLE_PIPE_RE.replace(t, "; ")
}

/** Chhota HTML unescape (asal `html.unescape` ka kaam — aam entities). */
fun htmlUnescape(text: String): String {
    var t = text
    t = t.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&nbsp;", " ")
    // Numeric entities (&#123; / &#x7b;).
    t = Regex("&#(\\d+);").replace(t) { m ->
        val code = m.groupValues[1].toIntOrNull()
        if (code != null && code in 1..0x10FFFF) code.toChar().toString() else m.value
    }
    t = Regex("&#x([0-9a-fA-F]+);").replace(t) { m ->
        val code = m.groupValues[1].toIntOrNull(16)
        if (code != null && code in 1..0x10FFFF) code.toChar().toString() else m.value
    }
    return t
}

private val DEGREE_UNITS: List<Pair<String, String>> = listOf("C" to "Celsius", "F" to "Fahrenheit")
private val UNIT_WORDS: List<Pair<String, String>> = listOf(
    "km\\s*/\\s*h" to "kilometres per hour", "km/h" to "kilometres per hour",
    "mm" to "millimetres", "cm" to "centimetres", "m" to "metres"
)
private val CURRENCY_WORDS: List<Triple<String, String, Boolean>> = listOf(
    Triple("NZ\\\$", "New Zealand dollars", true),
    Triple("A\\\$", "Australian dollars", true),
    Triple("US\\\$", "US dollars", true),
    Triple("€", "euros", false),
    Triple("£", "pounds", false),
    Triple("\\\$", "dollars", false)
)

private fun normalizeTemperatureRanges(text: String): String {
    var t = text
    val number = "([-+−]?\\d+(?:\\.\\d+)?)"
    for ((unit, word) in DEGREE_UNITS) {
        t = Regex("(?<!\\w)$number\\s*[–—-]\\s*$number\\s*°\\s*$unit\\b", RegexOption.IGNORE_CASE)
            .replace(t) { m ->
                "${m.groupValues[1].replace("−", "-")} to ${m.groupValues[2].replace("−", "-")} degrees $word"
            }
    }
    return t
}

/** Aam symbols/shorthand ko bolne layak shabdon me badlo. */
fun normalizeSymbolsForTts(text: String): String {
    if (text.isEmpty()) return ""
    var t = text.replace(Regex("[   ]"), " ")
    t = t.replace("−", "-").replace("…", "...")
    t = normalizeTemperatureRanges(t)
    for ((unit, word) in DEGREE_UNITS) {
        t = Regex("(?<!\\w)([-+]?\\d+(?:\\.\\d+)?)\\s*°\\s*$unit\\b", RegexOption.IGNORE_CASE)
            .replace(t, "$1 degrees $word")
    }
    for ((unit, word) in DEGREE_UNITS) {
        t = Regex("°\\s*$unit\\b", RegexOption.IGNORE_CASE).replace(t, "degrees $word")
    }
    t = Regex("(?<!\\w)([-+]?\\d+(?:\\.\\d+)?)\\s*°").replace(t, "$1 degrees").replace("°", " degrees")
    for ((pattern, word) in UNIT_WORDS) {
        t = Regex("(?<=\\d)\\s*$pattern\\b", RegexOption.IGNORE_CASE).replace(t, " $word")
    }
    // Numeric rates ("5/month" -> "5 per month").
    t = Regex("(?<=\\d)\\s*/\\s*(?=[A-Za-z])").replace(t, " per ")
    // Paisa aur percent.
    for ((symbol, word, ignoreCase) in CURRENCY_WORDS) {
        val opts = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        t = Regex(symbol + "\\s*([\\d,]*\\d(?:\\.\\d+)?)", opts).replace(t, "$1 $word")
    }
    t = Regex("(?<=\\d)\\s*%").replace(t, " percent")
    t = Regex("[•◦▪▫]").replace(t.replace("&", " and "), " ")
    for ((symbol, word) in listOf("→" to " to ", "⇒" to " to ", "≈" to " about ", "~" to " about ")) {
        t = t.replace(symbol, word)
    }
    return stripEmoji(VARIATION_SELECTOR_RE.replace(t, ""))
}

// --- Identifier-dense tokens (asal #119207) ---

private val FILENAME_EXT_RE = Regex(
    "[\\w.-]{0,60}\\.(?:wav|ogg|mp3|flac|m4a|aac|py|pyc|ts|tsx|js|jsx|mjs|cjs|json|yaml|yml|toml|" +
        "md|mdx|txt|csv|xlsx|xls|pdf|png|jpg|jpeg|gif|webp|svg|log|sql|sh|bash|zsh|rs|go|java|rb|php|" +
        "html|css|lock|tar|gz|zip|db|sqlite|sqlite3|onnx|pt|bin|env|ini|conf|cfg|xml)\\b",
    RegexOption.IGNORE_CASE
)
private val UUID_RE = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val HASH_PREFIX_HEX_RE = Regex(
    "\\b(?:sha(?:-?256|-?512|-?1|3)?|blake2[ab]?|md5|crc32?)[:\\s]+[0-9a-fA-F]{7,64}",
    RegexOption.IGNORE_CASE
)
private val HEX_RUN_RE = Regex("(?<![0-9a-fA-F])[0-9a-fA-F]{7,64}(?![0-9a-fA-F])")
private val IDENTIFIER_TOKEN_RE = Regex("[A-Za-z0-9_./~@-]+")
private val DATE_TOKEN_RE = Regex("\\d{4}[-/]\\d{1,2}(?:[-/]\\d{1,2})?")

/** Kya token machine-token hai (voice akshar-akshar padhega)? */
fun isDenseIdentifier(token: String): Boolean {
    if ("@" in token || DATE_TOKEN_RE.matches(token)) return false
    if (token.startsWith("~/") || token.startsWith("./") || token.startsWith("../") || token.startsWith("/")) return true
    if ("/" in token && (FILENAME_EXT_RE.containsMatchIn(token) || token.any { it.isDigit() })) return true
    if (FILENAME_EXT_RE.containsMatchIn(token) || UUID_RE.containsMatchIn(token)) return true
    if (HEX_RUN_RE.matches(token) && token.any { it.isDigit() }) return true
    val digits = token.any { it.isDigit() }
    if (!digits) return false
    val seps = "_./".count { token.contains(it) }
    val hyphens = token.count { it == '-' }
    if (seps >= 2 || hyphens >= 2) return true
    return "/" in token || (hyphens >= 1 && seps >= 1)
}

/** Identifier-dense tokens khaamosh karo; aam prose waisi hi rakho. */
fun pruneIdentifierTokensForTts(text: String): String {
    if (text.isEmpty()) return ""
    var t = HASH_PREFIX_HEX_RE.replace(text, " ")
    t = IDENTIFIER_TOKEN_RE.replace(t) { m -> if (isDenseIdentifier(m.value)) " " else m.value }
    return t
}

/** Visual formatting ko shaant bole hue paragraphs me badlo. */
fun smoothWhitespaceForTts(text: String): String {
    if (text.isEmpty()) return ""
    val rawLines = text.lines()
    val addSentencePauses = rawLines.count { it.replace(HEAD.toString(), "").isNotBlank() } > 1
    val lines = mutableListOf<String>()
    var pendingHeading: String? = null
    fun flushPending() {
        if (pendingHeading != null) {
            lines.add(pendingHeading!!.trimEnd('.', ':', ';', ',') + ".")
            pendingHeading = null
        }
    }
    for (rawLine in rawLines) {
        val isHeading = rawLine.trimEnd().endsWith(HEAD)
        val line = rawLine.replace(HEAD.toString(), "").trim()
        if (line.isEmpty()) {
            if (pendingHeading == null && lines.isNotEmpty() && lines.last() != "") lines.add("")
            continue
        }
        if (isHeading) {
            flushPending()
            pendingHeading = line.trimEnd('.', ':', ';', ',')
            continue
        }
        var out = line
        if (pendingHeading != null) {
            out = "${pendingHeading!!.trimEnd('.', ':', ';', ',')}, $line"
            pendingHeading = null
        }
        if (addSentencePauses) {
            if (out.last() in ":;") {
                out = out.trimEnd(':', ';').trimEnd() + "."
            } else if (out.last() !in ".!?") {
                out += "."
            }
        }
        lines.add(out)
    }
    flushPending()
    var t = lines.joinToString("\n")
    for ((pattern, repl) in listOf(
        "\\n{3,}" to "\n\n", "[ \\t]{2,}" to " ", "\\s+([,.;:!?])" to "$1",
        "(?<![A-Za-z0-9])[,.;:!?](?=[A-Za-z])" to "\$0 ",
        "\\.{4,}" to "..."
    )) {
        t = Regex(pattern).replace(t, repl)
    }
    t = Regex("([^0-9])(?:[:;]\\s*)+\$").replace(t, "$1.")
    return t.trim()
}

/** `<think>` blocks aur verifier footer hataye (sunna nahi, dekhna hai). */
fun stripNonspokenBlocks(text: String): String {
    if (text.isEmpty()) return ""
    var t = THINK_BLOCK_RE.replace(text, " ")
    t = THINK_BLOCK_OPEN_RE.replace(t, " ")
    t = VERIFIER_FOOTER_RE.replace(t, " ")
    return t
}

/** Newlines ko sentence break me badlo (newline-sensitive providers ke liye). */
fun flattenNewlinesForPayload(text: String): String {
    if (text.isEmpty()) return ""
    var t = text
    for ((pattern, repl) in listOf(
        "\\n{2,}" to ". ", "(?<=[.!?;:,])\\n" to " ", "\\n" to ". ",
        "\\.\\s*\\." to ".", "[ \\t]{2,}" to " "
    )) {
        t = Regex(pattern).replace(t, repl)
    }
    t = Regex("([^0-9])(?:[:;]\\s*)+\$").replace(t, "$1.")
    return t.trim()
}

/**
 * Assistant text se TTS-friendly script banao (asal `prepare_spoken_text`).
 * `maxChars` cap default 4000 (null = bina cap).
 */
fun prepareSpokenText(text: String, maxChars: Int? = 4000): String {
    var spoken = text
    spoken = stripNonspokenBlocks(spoken)
    spoken = stripMarkdownForTts(spoken)
    spoken = normalizeSymbolsForTts(spoken)
    spoken = pruneIdentifierTokensForTts(spoken)
    spoken = smoothWhitespaceForTts(spoken)
    spoken = flattenNewlinesForPayload(spoken)
    if (maxChars != null && maxChars > 0 && spoken.length > maxChars) {
        spoken = spoken.substring(0, maxChars).trimEnd()
    }
    return spoken
}
