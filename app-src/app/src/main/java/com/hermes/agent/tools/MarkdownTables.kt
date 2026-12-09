package com.hermes.agent.tools

/**
 * Markdown tables — PARITY_LIST §6a (`send_message` / Signal format ke liye).
 *
 * Asal roop: `agent/markdown_tables.py` (CJK/wide-character-aware
 * re-alignment; `wcwidth.wcswidth` se padding).
 *
 * Android roop ke niyam (pakka):
 * - `wcwidth` JVM par nahi hai — `displayWidth` uska chhota roop hai:
 *   East Asian Wide/Fullwidth = 2, combining marks / variation
 *   selectors / ZWJ = 0, control = -1 (poori string -1 ho toh 0 par
 *   clamp, asal `_disp_width` jaisa). ASCII + CJK + aam emoji par
 *   asal jaisa; anokhe emoji sequences par 1-cell ka fark ho sakta hai.
 * - `split_table_row` yahi ek jagah hai — `TelegramMarkdown.kt` ka
 *   `renderTableBlock` bhi isi ko bulata hai.
 */

/** Asal `_DIVIDER_CELL_RE` — `:---`, `---:`, `:---:` jaisi divider cell. */
private val DIVIDER_CELL_RE = Regex("^\\s*:?-{3,}:?\\s*\$")

/** Asal `_MIN_COL_WIDTH` — divider ki minimum dash run se milta hai. */
private const val MIN_COL_WIDTH = 3

/**
 * `wcwidth.wcswidth` ka chhota roop (code point ke hisaab se):
 * control → -1, combining/variation-selector/ZWJ → 0,
 * East Asian Wide/Fullwidth → 2, baaki → 1.
 */
fun wcWidth(codePoint: Int): Int {
    if (codePoint == 0x200D || codePoint == 0x200C) return 0 // ZWJ / ZWNJ
    if (codePoint in 0xFE00..0xFE0F) return 0 // variation selectors
    if (codePoint == 0x00AD) return 1 // soft hyphen: wcwidth 1
    val type = Character.getType(codePoint)
    if (type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() ||
        type == Character.PRIVATE_USE.toInt() || type == Character.SURROGATE.toInt() ||
        type == Character.UNASSIGNED.toInt()
    ) return -1
    if (type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt()
    ) return 0
    return if (isWideCodePoint(codePoint)) 2 else 1
}

/** East Asian Wide/Fullwidth ranges (wcwidth tables ka chhota roop). */
fun isWideCodePoint(codePoint: Int): Boolean {
    return codePoint in 0x1100..0x115F ||
        codePoint in 0x2329..0x232A ||
        codePoint in 0x2E80..0x303E ||
        codePoint in 0x3040..0x33FF ||
        codePoint in 0x3400..0x4DBF ||
        codePoint in 0x4E00..0x9FFF ||
        codePoint in 0xA000..0xA4CF ||
        codePoint in 0xAC00..0xD7A3 ||
        codePoint in 0xF900..0xFAFF ||
        codePoint in 0xFE10..0xFE19 ||
        codePoint in 0xFE30..0xFE6F ||
        codePoint in 0xFF00..0xFF60 ||
        codePoint in 0xFFE0..0xFFE6 ||
        codePoint in 0x1F300..0x1F64F ||
        codePoint in 0x1F680..0x1F6FF ||
        codePoint in 0x1F900..0x1F9FF ||
        codePoint in 0x20000..0x2FFFD ||
        codePoint in 0x30000..0x3FFFD
}

/** Asal `_disp_width` — `wcswidth` 0 se neeche clamp (control/unknown sequence par -1 → 0). */
fun displayWidth(s: String): Int {
    var width = 0
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val w = wcWidth(cp)
        if (w < 0) return 0
        width += w
        i += Character.charCount(cp)
    }
    return width
}

/** Asal `split_table_row` — `| a | b | c |` → `["a", "b", "c"]` (trims samet). */
fun splitMarkdownTableRow(row: String): List<String> =
    row.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

/** Asal `is_table_divider` — markdown table separator line hai ya nahi. */
fun isTableDivider(row: String): Boolean {
    val cells = splitMarkdownTableRow(row)
    return cells.size > 1 && cells.all { DIVIDER_CELL_RE.matches(it) }
}

/** Asal `looks_like_table_row` — line table row lagti hai ya nahi (jaan-bujh kar naram). */
fun looksLikeTableRow(row: String): Boolean {
    val stripped = row.trim()
    return stripped.isNotEmpty() && (stripped.startsWith("|") || stripped.count { it == '|' } >= 2)
}

private fun renderBlock(rows: List<List<String>>, availableWidth: Int?): List<String> {
    val ncols = rows.maxOf { it.size }
    val paddedRows = rows.map { r -> r + List(ncols - r.size) { "" } }
    val widths = (0 until ncols).map { c ->
        maxOf(MIN_COL_WIDTH, *paddedRows.map { displayWidth(it[c]) }.toIntArray())
    }
    // `| ` + cell + ` ` har column, aakhir me band `|`.
    if (availableWidth != null && widths.sum() + 3 * ncols + 1 > maxOf(availableWidth, 20)) {
        return renderVertical(paddedRows, ncols, availableWidth)
    }
    fun row(cells: List<String>): String =
        "| " + cells.mapIndexed { k, c -> c + " ".repeat(maxOf(0, widths[k] - displayWidth(c))) }
            .joinToString(" | ") + " |"
    val out = mutableListOf(row(paddedRows[0]), "|" + widths.joinToString("|") { "-".repeat(it + 2) } + "|")
    out.addAll(paddedRows.drop(1).map { row(it) })
    return out
}

/** Asal `_hard_break` — ek zyada-chauda shabd display-width `w` ke tukdon me. */
fun hardBreak(word: String, w: Int): List<String> {
    val out = mutableListOf<String>()
    var buf = ""
    var bw = 0
    for (ch in word) {
        val cw = displayWidth(ch.toString()).let { if (it == 0) 1 else it }
        if (bw + cw > w && buf.isNotEmpty()) {
            out.add(buf)
            buf = ch.toString()
            bw = cw
        } else {
            buf += ch
            bw += cw
        }
    }
    if (buf.isNotEmpty()) out.add(buf)
    return out
}

/** Asal `_wrap_to_width` — text ko word boundaries par `width` display cells me soft-wrap. */
fun wrapToWidth(text: String, width: Int): List<String> {
    if (width <= 0 || text.isEmpty()) return listOf(text)
    val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return listOf("")
    val lines = mutableListOf<String>()
    var current = ""
    var currentW = 0
    fun start(word: String, ww: Int) {
        if (ww <= width) {
            current = word
            currentW = ww
        } else {
            val pieces = hardBreak(word, width)
            lines.addAll(pieces.dropLast(1))
            current = pieces.lastOrNull() ?: ""
            currentW = displayWidth(current)
        }
    }
    for (word in words) {
        val ww = displayWidth(word)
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
    return if (lines.isEmpty()) listOf("") else lines
}

/** Asal `_render_vertical` — zyada-chaudi table `Header: value` blocks me. */
fun renderVertical(rows: List<List<String>>, ncols: Int, availableWidth: Int?): List<String> {
    if (rows.isEmpty()) return emptyList()
    val labels = (rows[0] + List(ncols - rows[0].size) { "" })
        .mapIndexed { i, h -> if (h.isEmpty()) "Column ${i + 1}" else h }
    val separator = "─".repeat(if (availableWidth != null) maxOf(20, minOf(40, availableWidth - 2)) else 30)
    val contBudget = maxOf(10, (availableWidth ?: 30) - 2)
    val out = mutableListOf<String>()
    for ((ri, row) in rows.drop(1).withIndex()) {
        if (ri > 0) out.add(separator)
        for ((ci, label) in labels.withIndex()) {
            val value = if (ci < row.size) row[ci] else ""
            if (value.isEmpty()) {
                out.add("$label:")
                continue
            }
            val wrapped = wrapToWidth(value, maxOf(10, (availableWidth ?: 30) - displayWidth(label) - 2))
            out.add("$label: ${wrapped[0]}")
            // Baaki text dobara chaudi continuation budget par.
            if (wrapped.size > 1) {
                for (cl in wrapToWidth(wrapped.drop(1).joinToString(" "), contBudget)) {
                    if (cl.trim().isNotEmpty()) out.add("  $cl")
                }
            }
        }
    }
    return out
}

/** Asal `realign_markdown_tables` — har `| ... |` + divider block ko wcwidth-aware padding se dobara likho. */
fun realignMarkdownTables(text: String, availableWidth: Int? = null): String {
    if ('|' !in text) return text
    val lines = text.split("\n")
    val out = mutableListOf<String>()
    var i = 0
    val n = lines.size
    while (i < n) {
        val line = lines[i]
        // Table header row se shuru hoti hai jiski agli line divider ho.
        if ('|' in line && i + 1 < n && isTableDivider(lines[i + 1])) {
            val header = splitMarkdownTableRow(line)
            val body = mutableListOf<List<String>>()
            var j = i + 2
            while (j < n && '|' in lines[j] && lines[j].trim().isNotEmpty()) {
                if (!isTableDivider(lines[j])) body.add(splitMarkdownTableRow(lines[j]))
                j++
            }
            if (header.any { it.isNotEmpty() } || body.isNotEmpty()) {
                out.addAll(renderBlock(listOf(header) + body, availableWidth))
                i = j
                continue
            }
        }
        out.add(line)
        i++
    }
    return out.joinToString("\n")
}
