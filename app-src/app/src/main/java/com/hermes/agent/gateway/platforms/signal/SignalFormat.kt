package com.hermes.agent.gateway.platforms.signal

// Signal formatting — asal `gateway/platforms/signal_format.py`
// (`markdown_to_signal` + helpers) aur `agent/markdown_tables.py`
// (`realign_markdown_tables`, `is_table_divider`) ka Android roop.
//
// Signal ke paas Markdown nahi — `bodyRanges` (signal-cli
// `textStyle` / `textStyles` params) hote hain:
// `"start:length:STYLE"`, positions UTF-16 code units me.
// Supported styles: BOLD, ITALIC, STRIKETHROUGH, MONOSPACE.
//
// Kotlin note: Python `str` indices code points hote hain, Kotlin
// `String` indices UTF-16 units — aur style offsets ko UTF-16 me
// hi chahiye, isliye yeh port seedha Kotlin indices par chalta
// hai (asal ka aakhri `_utf16_len` conversion yahan no-op hai).
// Ek farak: Java regex ka `\w` ASCII-only hai, Python ka Unicode
// — `_foo_` jaise edge case me italic match na bhi ho sakta hai.

/** Asal `_TABLE_WIDTH` — phone screen budget, 40 cells. */
const val SIGNAL_TABLE_WIDTH = 40

private val CODE_BLOCK_RE = Regex("```[a-zA-Z0-9_+\\-]*\\n?(.*?)```", RegexOption.DOT_MATCHES_ALL)
private val HEADING_RE = Regex("^#{1,6}\\s+", RegexOption.MULTILINE)
private val BULLET_RE = Regex("^([ \\t]{0,3})[-*+]\\s+", RegexOption.MULTILINE)
private val FENCE_RE = Regex("```.*?```", RegexOption.DOT_MATCHES_ALL)
private val TRIPLE_NEWLINE_RE = Regex("\n{3,}")
private val DIVIDER_CELL_RE = Regex("^\\s*:?-{3,}:?\\s*$")

/** Inline patterns — asal `_INLINE_PATTERNS` ka kram (pehle claim kare woh jeetta hai). */
private val SIGNAL_INLINE_PATTERNS: List<Pair<Regex, String>> = listOf(
    Regex("\\*\\*(.+?)\\*\\*", RegexOption.DOT_MATCHES_ALL) to "BOLD",
    Regex("__(.+?)__", RegexOption.DOT_MATCHES_ALL) to "BOLD",
    Regex("~~(.+?)~~", RegexOption.DOT_MATCHES_ALL) to "STRIKETHROUGH",
    Regex("`(.+?)`") to "MONOSPACE",
    Regex("(?<!\\*)\\*(?!\\*| )(.+?)(?<!\\*)\\*(?!\\*)") to "ITALIC",
    Regex("(?<!\\w)_(?!_)(.+?)(?<!_)_(?!\\w)") to "ITALIC"
)

// ---- Table helpers (asal agent/markdown_tables.py) ----

/** Ek code point ki display chaudai — asal `wcwidth.wcswidth` ka andaza (CJK/emoji = 2, combining = 0). */
fun signalCharDisplayWidth(codePoint: Int): Int {
    val type = Character.getType(codePoint)
    if (type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        codePoint == 0xFE0F || codePoint == 0x200D
    ) return 0
    return when (codePoint) {
        in 0x1100..0x115F, in 0x2E80..0x303E, in 0x3041..0x33FF,
        in 0x3400..0x4DBF, in 0x4E00..0x9FFF, in 0xA000..0xA4CF,
        in 0xAC00..0xD7A3, in 0xF900..0xFAFF, in 0xFE30..0xFE4F,
        in 0xFF00..0xFF60, in 0xFFE0..0xFFE6, in 0x1F300..0x1F64F,
        in 0x1F900..0x1F9FF, in 0x20000..0x3FFFD -> 2
        else -> 1
    }
}

/** Asal `_disp_width` — `wcswidth` clamp >= 0. */
fun signalDisplayWidth(s: String): Int {
    var w = 0
    val it = s.codePoints().iterator()
    while (it.hasNext()) w += signalCharDisplayWidth(it.nextInt())
    return w
}

/** Asal `split_table_row` — `| a | b |` ko `["a", "b"]` banao. */
fun signalSplitTableRow(row: String): List<String> {
    val stripped = row.trim().removePrefix("|").removeSuffix("|")
    return stripped.split("|").map { it.trim() }
}

/** Asal `is_table_divider` — divider line pehchano. */
fun signalIsTableDivider(row: String): Boolean {
    val cells = signalSplitTableRow(row)
    return cells.size > 1 && cells.all { DIVIDER_CELL_RE.matches(it) }
}

private fun signalHardBreak(word: String, w: Int): List<String> {
    val out = mutableListOf<String>()
    var buf = StringBuilder()
    var bw = 0
    var i = 0
    while (i < word.length) {
        val cp = word.codePointAt(i)
        val cw = signalCharDisplayWidth(cp).coerceAtLeast(1)
        val chLen = Character.charCount(cp)
        if (bw + cw > w && buf.isNotEmpty()) {
            out.add(buf.toString())
            buf = StringBuilder()
            bw = 0
        }
        buf.append(word, i, i + chLen)
        bw += cw
        i += chLen
    }
    if (buf.isNotEmpty()) out.add(buf.toString())
    return out
}

private fun signalWrapToWidth(text: String, width: Int): List<String> {
    if (width <= 0 || text.isEmpty()) return listOf(text)
    val words = text.split(" ").filter { it.isNotEmpty() }
    if (words.isEmpty()) return listOf("")
    val lines = mutableListOf<String>()
    var current = ""
    var currentW = 0
    fun start(word: String, ww: Int) {
        if (ww <= width) {
            current = word
            currentW = ww
        } else {
            val pieces = signalHardBreak(word, width)
            lines.addAll(pieces.dropLast(1))
            current = pieces.lastOrNull() ?: ""
            currentW = signalDisplayWidth(current)
        }
    }
    for (word in words) {
        val ww = signalDisplayWidth(word)
        if (current.isEmpty()) {
            start(word, ww)
        } else if (currentW + 1 + ww <= width) {
            current += " $word"
            currentW += 1 + ww
        } else {
            lines.add(current)
            start(word, ww)
        }
    }
    if (current.isNotEmpty()) lines.add(current)
    return lines.ifEmpty { listOf("") }
}

private fun signalRenderVertical(rows: List<List<String>>, ncols: Int, availableWidth: Int): List<String> {
    if (rows.isEmpty()) return emptyList()
    val labels = (0 until ncols).map { i ->
        val h = if (i < rows[0].size) rows[0][i] else ""
        if (h.isEmpty()) "Column ${i + 1}" else h
    }
    val separator = "─".repeat(maxOf(20, minOf(40, availableWidth - 2)))
    val contBudget = maxOf(10, availableWidth - 2)
    val out = mutableListOf<String>()
    for ((ri, row) in rows.drop(1).withIndex()) {
        if (ri > 0) out.add(separator)
        for ((ci, label) in labels.withIndex()) {
            val value = if (ci < row.size) row[ci] else ""
            if (value.isEmpty()) {
                out.add("$label:")
                continue
            }
            val wrapped = signalWrapToWidth(value, maxOf(10, availableWidth - signalDisplayWidth(label) - 2))
            out.add("$label: ${wrapped[0]}")
            if (wrapped.size > 1) {
                for (cl in signalWrapToWidth(wrapped.drop(1).joinToString(" "), contBudget)) {
                    if (cl.isNotBlank()) out.add("  $cl")
                }
            }
        }
    }
    return out
}

private fun signalRenderBlock(rows: List<List<String>>, availableWidth: Int?): List<String> {
    val ncols = rows.maxOf { it.size }
    val padded = rows.map { it + List(maxOf(0, ncols - it.size)) { "" } }
    val widths = (0 until ncols).map { c ->
        maxOf(3, padded.maxOf { signalDisplayWidth(it[c]) })
    }
    if (availableWidth != null && widths.sum() + 3 * ncols + 1 > maxOf(availableWidth, 20)) {
        return signalRenderVertical(padded, ncols, availableWidth)
    }
    fun rowLine(cells: List<String>): String {
        val parts = cells.mapIndexed { k, c ->
            c + " ".repeat(maxOf(0, widths[k] - signalDisplayWidth(c)))
        }
        return "| " + parts.joinToString(" | ") + " |"
    }
    val out = mutableListOf<String>()
    out.add(rowLine(padded[0]))
    out.add("|" + widths.joinToString("|") { "-".repeat(it + 2) } + "|")
    for (r in padded.drop(1)) out.add(rowLine(r))
    return out
}

/**
 * Asal `realign_markdown_tables(text, available_width)` — har
 * `| ... |` + divider block ko display-width ke hisaab se dobara
 * align karo; zyada chauda ho toh vertical Key: value roop.
 */
fun signalRealignMarkdownTables(text: String, availableWidth: Int? = null): String {
    if ("|" !in text) return text
    val lines = text.split("\n")
    val out = mutableListOf<String>()
    var i = 0
    val n = lines.size
    while (i < n) {
        val line = lines[i]
        if ("|" in line && i + 1 < n && signalIsTableDivider(lines[i + 1])) {
            val header = signalSplitTableRow(line)
            val body = mutableListOf<List<String>>()
            var j = i + 2
            while (j < n && "|" in lines[j] && lines[j].isNotBlank()) {
                if (!signalIsTableDivider(lines[j])) body.add(signalSplitTableRow(lines[j]))
                j++
            }
            if (header.any { it.isNotEmpty() } || body.isNotEmpty()) {
                out.addAll(signalRenderBlock(listOf(header) + body, availableWidth))
                i = j
                continue
            }
        }
        out.add(line)
        i++
    }
    return out.joinToString("\n")
}

// ---- markdown_to_signal ----

/** Fenced / unfenced hisson me baanto (fence hissa `true`). */
private fun splitKeepingFences(source: String): List<Pair<String, Boolean>> {
    val out = mutableListOf<Pair<String, Boolean>>()
    var last = 0
    for (m in FENCE_RE.findAll(source)) {
        if (m.range.first > last) out += source.substring(last, m.range.first) to false
        out += m.value to true
        last = m.range.last + 1
    }
    if (last < source.length) out += source.substring(last) to false
    if (out.isEmpty()) out += "" to false
    return out
}

/** Asal `_normalize_bullet_markers` — `-`/`*`/`+` ko `•` banao (code fence ke andar nahi). */
private fun normalizeBulletMarkers(source: String): String =
    splitKeepingFences(source).joinToString("") { (part, isFence) ->
        if (isFence) part else BULLET_RE.replace(part, "$1• ")
    }

/** Asal `_fence_unfenced_tables` — ek unfenced hisse ki tables ko fence me lapeto. */
private fun fenceUnfencedTables(text: String): String {
    if ("|" !in text) return text
    val lines = text.split("\n")
    val out = mutableListOf<String>()
    var i = 0
    val n = lines.size
    while (i < n) {
        if ("|" in lines[i] && i + 1 < n && signalIsTableDivider(lines[i + 1])) {
            var j = i + 2
            while (j < n && "|" in lines[j] && lines[j].isNotBlank()) j++
            out += "```"
            out += signalRealignMarkdownTables(lines.subList(i, j).joinToString("\n"), SIGNAL_TABLE_WIDTH)
            out += "```"
            i = j
            continue
        }
        out.add(lines[i])
        i++
    }
    return out.joinToString("\n")
}

/** Asal `_fence_tables` — code fence ke bahar wali tables ko fence me lapeto. */
private fun fenceTables(source: String): String =
    splitKeepingFences(source).joinToString("") { (part, isFence) ->
        if (isFence) part else fenceUnfencedTables(part)
    }

/**
 * Asal `markdown_to_signal(text)` — Markdown ko plain text + Signal
 * `textStyles` list me badlo (`"start:length:STYLE"`, UTF-16 units).
 * Code block → MONOSPACE, heading → BOLD, `**`/`__` → BOLD,
 * `~~` → STRIKETHROUGH, `` ` `` → MONOSPACE, `*`/`_` → ITALIC.
 */
fun markdownToSignal(text: String): Pair<String, List<String>> {
    var working = fenceTables(normalizeBulletMarkers(TRIPLE_NEWLINE_RE.replace(text.trim(), "\n\n")))
    val styles = mutableListOf<Triple<Int, Int, String>>()
    // Code blocks — fence hatakar andar ka text MONOSPACE range banao.
    while (true) {
        val match = CODE_BLOCK_RE.find(working) ?: break
        val inner = match.groupValues[1].trimEnd('\n')
        styles.add(Triple(match.range.first, inner.length, "MONOSPACE"))
        working = working.substring(0, match.range.first) + inner + working.substring(match.range.last + 1)
    }
    // Headings — `#` marker hatakar line BOLD banao.
    var newText = StringBuilder()
    var lastEnd = 0
    for (match in HEADING_RE.findAll(working)) {
        newText.append(working, lastEnd, match.range.first)
        val eol = working.indexOf('\n', match.range.last + 1).let { if (it == -1) working.length else it }
        val headingText = working.substring(match.range.last + 1, eol)
        styles.add(Triple(newText.length, headingText.length, "BOLD"))
        newText.append(headingText)
        lastEnd = eol
    }
    working = newText.toString() + working.substring(lastEnd)
    // Inline markers — pehle claim kare woh jeetta hai, overlap drop.
    data class InlineMatch(val ms: Int, val me: Int, val g1s: Int, val g1e: Int, val style: String)
    val allMatches = mutableListOf<InlineMatch>()
    val occupied = mutableListOf<IntRange>()
    for ((pattern, style) in SIGNAL_INLINE_PATTERNS) {
        for (match in pattern.findAll(working)) {
            val ms = match.range.first
            val me = match.range.last + 1
            if (occupied.any { ms < it.last + 1 && me > it.first }) continue
            val g1 = match.groups[1] ?: continue
            allMatches.add(InlineMatch(ms, me, g1.range.first, g1.range.last + 1, style))
            occupied.add(ms until me)
        }
    }
    allMatches.sortBy { it.ms }
    // Marker hatakar ranges shift karo; inline styles naye text me.
    val result = StringBuilder()
    lastEnd = 0
    val removals = mutableListOf<Pair<Int, Int>>()
    val inlineStyles = mutableListOf<Triple<Int, Int, String>>()
    for (m in allMatches) {
        if (m.g1s > m.ms) removals.add(m.ms to (m.g1s - m.ms))
        if (m.me > m.g1e) removals.add(m.g1e to (m.me - m.g1e))
        result.append(working, lastEnd, m.ms)
        val inner = working.substring(m.g1s, m.g1e)
        inlineStyles.add(Triple(result.length, inner.length, m.style))
        result.append(inner)
        lastEnd = m.me
    }
    removals.sortBy { it.first }
    fun adjust(pos: Int): Int {
        var shift = 0
        for ((removePos, removeLen) in removals) {
            if (removePos >= pos) break
            shift += minOf(removeLen, pos - removePos)
        }
        return pos - shift
    }
    val adjustedPrior = styles.mapNotNull { (start, length, style) ->
        val adjStart = adjust(start)
        val adjLen = adjust(start + length) - adjStart
        if (adjust(start + length) > adjStart) Triple(adjStart, adjLen, style) else null
    }
    val finalText = result.toString() + working.substring(lastEnd)
    val styleStrings = mutableListOf<String>()
    for ((cpStart, cpLen, styleType) in (adjustedPrior + inlineStyles).sortedWith(
        compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second }
    )) {
        // Kotlin indices pehle se UTF-16 units hain — asal ka aakhri
        // `_utf16_len` conversion yahan kuch nahi karta.
        if (cpStart >= 0 && cpStart + cpLen <= finalText.length) {
            styleStrings.add("$cpStart:$cpLen:$styleType")
        }
    }
    return finalText to styleStrings
}
