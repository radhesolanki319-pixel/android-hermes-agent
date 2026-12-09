package com.hermes.agent.tools

/**
 * Message chunking — PARITY_LIST §6a (`send_message` ke liye).
 *
 * Asal roop: `gateway/platforms/base.py` ka `truncate_message` (+
 * `utf16_len`, `_custom_unit_to_cp`, `_prefix_within_utf16_limit`) aur
 * `gateway/platforms/helpers.py` ka `fence_state_after`.
 *
 * Android roop ke niyam (pakka):
 * - Python `len()` code points ginta hai; Kotlin `String.length`
 *   UTF-16 units ginta hai — isliye default lambai **code-point
 *   count** hai (`codePointCount`), aur `utf16Len` wahi hai jo
 *   `String.length` deta hai (sahi strings par).
 * - Chunking ka har kadam asal jaisa: indicator reserve 10, fence
 *   close/reopen (bhasha tag samet), `(1/3)` indicators, backtick
 *   guard (inline code ke andar split nahi), natural split (pehle
 *   newline, phir space), `max(1, ...)` floor (kabhi atakna nahi).
 * - `truncateMessage` sirf pure text ka kaam hai — koi network nahi.
 */

/** Asal `utf16_len` — UTF-16 code units (Telegram ki 4096 limit inhi me ginti hai). */
fun utf16Len(s: String): Int = s.length

/** Asal default lambai — Python `len()`: code points. */
fun codePointLen(s: String): Int = s.codePointCount(0, s.length)

/**
 * Asal `_custom_unit_to_cp` — sabse bada code-point offset `n` jiske
 * liye `lenFn(s[:n]) <= budget` (binary search).
 */
fun customUnitToCodePoints(s: String, budget: Int, lenFn: (String) -> Int): Int {
    if (lenFn(s) <= budget) return s.codePointCount(0, s.length)
    var lo = 0
    var hi = s.codePointCount(0, s.length)
    while (lo < hi) {
        val mid = (lo + hi + 1) / 2
        val prefix = s.substring(0, s.offsetByCodePoints(0, mid))
        if (lenFn(prefix) <= budget) lo = mid else hi = mid - 1
    }
    return lo
}

/** Asal `_prefix_within_utf16_limit` — UTF-16 limit ke andar sabse lamba prefix (surrogate pair kabhi aadha nahi). */
fun prefixWithinUtf16Limit(s: String, limit: Int): String {
    val n = customUnitToCodePoints(s, limit, ::utf16Len)
    return s.substring(0, s.offsetByCodePoints(0, n))
}

/**
 * Asal `fence_state_after` (`gateway/platforms/helpers.py`) — text ko
 * line-by-line chal kar ``` lines par toggle; aakhri `(in_code, lang)`.
 */
fun fenceStateAfter(text: String, inCode: Boolean = false, lang: String = ""): Pair<Boolean, String> {
    var code = inCode
    var language = lang
    for (line in text.split("\n")) {
        val stripped = line.trim()
        if (stripped.startsWith("```")) {
            val tag = stripped.substring(3).split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (code) {
                code = false
                language = ""
            } else {
                code = true
                language = if (tag.isNotEmpty()) tag[0] else ""
            }
        }
    }
    return code to language
}

private fun codePointSubstring(s: String, startCp: Int, endCp: Int = s.codePointCount(0, s.length)): String {
    val start = s.offsetByCodePoints(0, startCp)
    val end = s.offsetByCodePoints(0, endCp.coerceAtMost(s.codePointCount(0, s.length)))
    return s.substring(start, end)
}

/**
 * Asal `BasePlatformAdapter.truncate_message` — lamba sandesh tukdon me
 * baantna, code fence bachakar: fence ke andar split ho toh chunk ke
 * aakhir me fence band aur agle me wahi bhasha tag se dobara kholo;
 * ek se zyada chunk hon toh har ek par `(i/N)` indicator.
 * `lenFn` na ho toh Python `len()` (code points); Telegram ke liye
 * `::utf16Len` do.
 */
fun truncateMessage(content: String, maxLength: Int = 4096, lenFn: ((String) -> Int)? = null): List<String> {
    val len: (String) -> Int = lenFn ?: ::codePointLen
    if (len(content) <= maxLength) return listOf(content)
    val indicatorReserve = 10 // " (XX/XX)" ke liye jagah
    val fenceClose = "\n```"
    val chunks = mutableListOf<String>()
    var remaining = content
    var carryLang: String? = null // pichle chunk se chali aa rahi khuli fence ki bhasha ("" bhi ho sakti hai)
    while (remaining.isNotEmpty()) {
        val prefix = if (carryLang != null) "```$carryLang\n" else ""
        // Prefix/fence/indicator ke baad body ka budget; chhota maxLength kabhi atakne na de.
        var headroom = maxLength - indicatorReserve - len(prefix) - len(fenceClose)
        if (headroom < 1) headroom = maxOf(1, maxLength / 2)
        // Baaki ek aakhri chunk me sama jaye; khuli fence ho toh band karo.
        if (len(prefix) + len(remaining) <= maxLength - indicatorReserve) {
            var finalChunk = prefix + remaining
            if (carryLang != null && fenceStateAfter(remaining, true, carryLang).first) {
                finalChunk += fenceClose
            }
            chunks.add(finalChunk)
            break
        }
        // Natural split (pehle newline, phir space); custom _len budget code-point offset me badlo.
        val cpLimit = if (lenFn != null) customUnitToCodePoints(remaining, headroom, len) else headroom
        val region = codePointSubstring(remaining, 0, cpLimit)
        var splitAt = region.lastIndexOf("\n")
        if (splitAt < cpLimit / 2) splitAt = region.lastIndexOf(" ")
        if (splitAt < 1) {
            // Ek code point par floor: zero _cp_limit (max_length 0/1, ya utf16
            // budget se chauda surrogate pair) kabhi `remaining` ko chhota na karta;
            // overshoot hang se behtar hai.
            splitAt = maxOf(1, cpLimit)
        }
        // Inline code span ke andar split mat karo: bejoda backtick MarkdownV2 tod deta hai.
        val candidate = codePointSubstring(remaining, 0, splitAt)
        val backtickCount = candidate.count { it == '`' } - candidate.windowed(2).count { it == "\\`" }
        if (backtickCount % 2 == 1) {
            var lastBt = candidate.lastIndexOf("`")
            while (lastBt > 0 && candidate[lastBt - 1] == '\\') {
                lastBt = candidate.lastIndexOf("`", lastBt - 1)
            }
            if (lastBt > 0) {
                val safeSplit = maxOf(
                    candidate.lastIndexOf(" ", lastBt),
                    candidate.lastIndexOf("\n", lastBt)
                )
                if (safeSplit > cpLimit / 4) splitAt = safeSplit
            }
        }
        val chunkBody = codePointSubstring(remaining, 0, splitAt)
        remaining = codePointSubstring(remaining, splitAt).trimStart { it.isWhitespace() }
        val fullChunk = prefix + chunkBody
        // Sirf chunk_body (prepended prefix nahi) par fence state dekho.
        val (inCode, lang) = fenceStateAfter(chunkBody, carryLang != null, carryLang ?: "")
        carryLang = if (inCode) lang else null
        // Orphaned fence band karo taaki chunk akela khada ho sake.
        chunks.add(if (inCode) fullChunk + fenceClose else fullChunk)
    }
    if (chunks.size > 1) {
        return chunks.mapIndexed { i, chunk -> "$chunk (${i + 1}/${chunks.size})" }
    }
    return chunks
}
