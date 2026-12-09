package com.hermes.agent.i18n

/**
 * Locale YAML parser — PARITY_LIST §4 (asal `agent/i18n_layers.py`
 * ka `parse_locale_file` jo `hermes_yaml.safe_load` par khada hai).
 *
 * Android par koi YAML library bandhi nahi hai, isliye yaha woh
 * chhota YAML hissa likha hai jo asal catalogs (locales wali
 * .yaml files)
 * asal me istemaal karte hain:
 * - indentation se bane nested block mappings (sirf mappings —
 *   catalogs me lists nahi hain)
 * - plain / single-quoted / double-quoted scalars (double-quoted
 *   ke saare YAML escapes, single-quoted ka `''`)
 * - literal (`|`) aur folded (`>`) block scalars — chomping
 *   (`-`, `+`, clip) aur indentation indicator (`|2-`) samet
 * - comments aur khaali lines; UTF-8 BOM
 * - plain scalar ki YAML 1.1 type resolution (null/bool/int/
 *   float) — taaki [flatten] asal ki tarah gair-text leaves ko
 *   gira sake (asal `flatten` bhi sirf text rakhta hai)
 *
 * Kharab input par [LocaleYamlException] — asal strict roop
 * (`parse_locale_file` raise karta hai); jo pathak naram hona
 * chahta hai (bundled/overlay loader) woh khud pakad kar khaali
 * catalog deta hai, bilkul asal ki tarah.
 */
class LocaleYamlException(message: String) : Exception(message)

object LocaleYaml {

    /**
     * Ek locale YAML document ko nested tree me badlo.
     * Upar ka star mapping hona chahiye (asal bhi wahi maangta
     * hai); nahi ho toh [LocaleYamlException].
     */
    fun parse(text: String): Map<String, Any?> {
        return Parser(text).parseDocument()
    }

    /**
     * Asal `i18n_layers.flatten`: nested mapping ->
     * `{dotted.key: text}`. Gair-text leaves (sankhya, bool,
     * null, list) gir jaate hain — catalogs sirf text hain.
     */
    fun flatten(
        node: Any?,
        prefix: String = "",
        out: MutableMap<String, String> = LinkedHashMap()
    ): MutableMap<String, String> {
        when (node) {
            is Map<*, *> -> {
                for ((key, value) in node) {
                    val childPrefix = if (prefix.isEmpty()) key.toString() else "$prefix.$key"
                    flatten(value, childPrefix, out)
                }
            }
            is String -> out[prefix] = node
            else -> Unit
        }
        return out
    }

    /** Asal `i18n_layers.non_text_leaves` — validator ke liye. */
    fun nonTextLeaves(node: Any?, prefix: String = ""): List<String> {
        return when (node) {
            is Map<*, *> -> {
                val found = ArrayList<String>()
                for ((key, value) in node) {
                    val childPrefix = if (prefix.isEmpty()) key.toString() else "$prefix.$key"
                    found.addAll(nonTextLeaves(value, childPrefix))
                }
                found
            }
            is String -> emptyList()
            else -> listOf(prefix.ifEmpty { "<root>" })
        }
    }

    // ---------------------------------------------------------------
    // Parser
    // ---------------------------------------------------------------

    private class Parser(text: String) {
        private val lines: List<String>
        private var pos: Int = 0

        init {
            var body = text
            if (body.startsWith("\uFEFF")) body = body.substring(1)
            lines = body.split('\n').map { it.removeSuffix("\r") }
        }

        fun parseDocument(): Map<String, Any?> {
            val first = peekContentLine() ?: return LinkedHashMap()
            val (map, _) = parseBlock(indentOf(first))
            skipBlankAndComments()
            if (pos < lines.size) {
                throw LocaleYamlException("line ${pos + 1}: unexpected content after document")
            }
            return map
        }

        /** Agli khaali/comment line chhod kar asal line (ya null). */
        private fun peekContentLine(): String? {
            var i = pos
            while (i < lines.size) {
                val line = lines[i]
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    i++
                } else {
                    return line
                }
            }
            return null
        }

        private fun skipBlankAndComments() {
            while (pos < lines.size) {
                val trimmed = lines[pos].trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) pos++ else return
            }
        }

        private fun indentOf(line: String): Int {
            var n = 0
            while (n < line.length && line[n] == ' ') n++
            if (n < line.length && line[n] == '\t') {
                throw LocaleYamlException("line ${pos + 1}: tab indentation is not allowed")
            }
            return n
        }

        /**
         * Ek block mapping padho jiski saari keys ka indent
         * [minIndent] hai. Khatm hone par pos pehli na-belong
         * line par hota hai.
         */
        private fun parseBlock(minIndent: Int): Pair<LinkedHashMap<String, Any?>, Unit> {
            val map = LinkedHashMap<String, Any?>()
            while (true) {
                skipBlankAndComments()
                if (pos >= lines.size) break
                val line = lines[pos]
                val indent = indentOf(line)
                if (indent < minIndent) break
                if (indent > minIndent) {
                    throw LocaleYamlException("line ${pos + 1}: unexpected indentation")
                }
                val content = line.substring(indent)
                val (key, rest) = splitKey(content)
                pos++
                map[key] = parseValue(rest, indent)
            }
            return Pair(map, Unit)
        }

        /** `key: rest` ko (key, rest) me todo. Key plain ya quoted ho sakti hai. */
        private fun splitKey(content: String): Pair<String, String> {
            if (content.startsWith("\"") || content.startsWith("'")) {
                val quote = content[0]
                val sb = StringBuilder()
                var i = 1
                var closed = false
                while (i < content.length) {
                    val c = content[i]
                    if (quote == '"' && c == '\\' && i + 1 < content.length) {
                        sb.append(unescape(content, i))
                        i += escapeLength(content, i)
                        continue
                    }
                    if (c == quote) {
                        if (quote == '\'' && i + 1 < content.length && content[i + 1] == '\'') {
                            sb.append('\'')
                            i += 2
                            continue
                        }
                        closed = true
                        i++
                        break
                    }
                    sb.append(c)
                    i++
                }
                if (!closed) throw LocaleYamlException("line $pos: unterminated quoted key")
                val after = content.substring(i).trimStart()
                if (!after.startsWith(":")) {
                    throw LocaleYamlException("line $pos: expected ':' after quoted key")
                }
                return Pair(sb.toString(), after.substring(1))
            }
            // Plain key: pehla ": " ya aakhir ka ':'.
            var i = 0
            while (i < content.length) {
                if (content[i] == ':' && (i + 1 >= content.length || content[i + 1] == ' ')) {
                    return Pair(content.substring(0, i).trim(), content.substring(i + 1))
                }
                i++
            }
            throw LocaleYamlException("line $pos: expected 'key:' mapping line: $content")
        }

        /** Key ke baad ki value padho (usi line ka bacha hissa [rest]). */
        private fun parseValue(rest: String, keyIndent: Int): Any? {
            val trimmed = rest.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                // Khaali value: nested block ya null.
                val next = peekContentLine() ?: return null
                val nextIndent = indentOf(next)
                if (nextIndent <= keyIndent) return null
                val (child, _) = parseBlock(nextIndent)
                return child
            }
            val first = trimmed[0]
            return when {
                first == '|' || first == '>' ->
                    parseBlockScalar(first, trimmed, keyIndent)
                first == '"' -> parseDoubleQuoted(trimmed)
                first == '\'' -> parseSingleQuoted(trimmed)
                else -> parsePlainScalar(trimmed, keyIndent)
            }
        }

        // -----------------------------------------------------------
        // Block scalars (| aur >)
        // -----------------------------------------------------------

        private fun parseBlockScalar(
            style: Char,
            header: String,
            keyIndent: Int
        ): String {
            // Header: [|>] phir chomping (+/-) aur indent indicator
            // (1-9) kisi bhi kram me, phir optional comment.
            var chomping = ' ' // ' ' = clip, '-' = strip, '+' = keep
            var indentIndicator = 0
            var i = 1
            var headerDone = false
            while (i < header.length && !headerDone) {
                val c = header[i]
                when {
                    c == '+' || c == '-' -> chomping = c
                    c in '1'..'9' -> indentIndicator = c - '0'
                    c == ' ' || c == '\t' -> {
                        val tail = header.substring(i).trim()
                        if (tail.isNotEmpty() && !tail.startsWith("#")) {
                            throw LocaleYamlException("line $pos: bad block scalar header: $header")
                        }
                        headerDone = true
                    }
                    else -> throw LocaleYamlException("line $pos: bad block scalar header: $header")
                }
                i++
            }

            // Content indent: indicator ho toh keyIndent + woh,
            // warna pehli gair-khaali line ka indent.
            var blockIndent = if (indentIndicator > 0) keyIndent + indentIndicator else -1
            val rawLines = ArrayList<String>()
            var j = pos
            while (j < lines.size) {
                val line = lines[j]
                if (line.isBlank()) {
                    rawLines.add("")
                    j++
                    continue
                }
                val ind = indentOf(line)
                if (blockIndent < 0) blockIndent = ind
                if (ind < blockIndent) break
                rawLines.add(line.substring(minOf(blockIndent, line.length)))
                j++
            }
            if (blockIndent < 0) blockIndent = keyIndent + 1
            pos = j
            // Aakhir ki khaali lines chomping ke hisaab se
            // sambhali jayengi (neeche); beech wali asal content.
            var trailingBlanks = 0
            while (rawLines.isNotEmpty() && rawLines.last().isEmpty()) {
                rawLines.removeAt(rawLines.size - 1)
                trailingBlanks++
            }
            val bodyLines = rawLines
            val text = StringBuilder()
            if (style == '|') {
                for (line in bodyLines) {
                    text.append(line).append('\n')
                }
            } else {
                // Folded: akele newline space bante hain; khaali
                // line ya zyada-indent wali line par newline
                // rehta hai.
                for (idx in bodyLines.indices) {
                    val line = bodyLines[idx]
                    text.append(line)
                    if (idx == bodyLines.size - 1) {
                        text.append('\n')
                    } else {
                        val nextLine = bodyLines[idx + 1]
                        val moreIndented = line.startsWith(" ") || nextLine.startsWith(" ")
                        if (line.isEmpty() || nextLine.isEmpty() || moreIndented) {
                            text.append('\n')
                        } else {
                            text.append(' ')
                        }
                    }
                }
            }
            var result = text.toString()
            when (chomping) {
                '-' -> result = result.trimEnd('\n')
                '+' -> {
                    result = result + "\n".repeat(trailingBlanks)
                }
                else -> {
                    // clip: aakhir me exactly ek newline (content
                    // ho tab).
                    result = if (result.isEmpty()) result else result.trimEnd('\n') + "\n"
                }
            }
            return result
        }

        // -----------------------------------------------------------
        // Quoted scalars
        // -----------------------------------------------------------

        private fun parseDoubleQuoted(start: String): String {
            val sb = StringBuilder()
            var current = start
            var i = 1
            while (true) {
                var closed = false
                while (i < current.length) {
                    val c = current[i]
                    if (c == '\\' && i + 1 < current.length) {
                        sb.append(unescape(current, i))
                        i += escapeLength(current, i)
                        continue
                    }
                    if (c == '"') {
                        closed = true
                        i++
                        break
                    }
                    sb.append(c)
                    i++
                }
                if (closed) {
                    val tail = current.substring(i).trim()
                    if (tail.isNotEmpty() && !tail.startsWith("#")) {
                        throw LocaleYamlException("line $pos: trailing content after quoted scalar")
                    }
                    return sb.toString()
                }
                // Line khatm, quote band nahi — YAML folding:
                // agli line jodo (khaali line = newline, warna
                // space).
                if (pos >= lines.size) {
                    throw LocaleYamlException("unterminated double-quoted scalar")
                }
                val nextLine = lines[pos]
                pos++
                current = nextLine.trim()
                i = 0
                if (current.isEmpty()) {
                    sb.append('\n')
                } else if (sb.isNotEmpty() && !sb.endsWith("\n")) {
                    sb.append(' ')
                }
            }
        }

        private fun parseSingleQuoted(start: String): String {
            val sb = StringBuilder()
            var current = start
            var i = 1
            while (true) {
                var closed = false
                while (i < current.length) {
                    val c = current[i]
                    if (c == '\'') {
                        if (i + 1 < current.length && current[i + 1] == '\'') {
                            sb.append('\'')
                            i += 2
                            continue
                        }
                        closed = true
                        i++
                        break
                    }
                    sb.append(c)
                    i++
                }
                if (closed) {
                    val tail = current.substring(i).trim()
                    if (tail.isNotEmpty() && !tail.startsWith("#")) {
                        throw LocaleYamlException("line $pos: trailing content after quoted scalar")
                    }
                    return sb.toString()
                }
                if (pos >= lines.size) {
                    throw LocaleYamlException("unterminated single-quoted scalar")
                }
                val nextLine = lines[pos]
                pos++
                current = nextLine.trim()
                i = 0
                if (current.isEmpty()) {
                    sb.append('\n')
                } else if (sb.isNotEmpty() && !sb.endsWith("\n")) {
                    sb.append(' ')
                }
            }
        }

        // -----------------------------------------------------------
        // Plain scalars
        // -----------------------------------------------------------

        private fun parsePlainScalar(firstChunk: String, keyIndent: Int): Any? {
            var text = stripPlainComment(firstChunk).trim()
            // Continuation: zyada indent wali agli lines plain
            // scalar ka hissa hain (YAML folding) — par jo line
            // khud ek mapping line lagti hai woh scalar ko
            // khatm karti hai (asal YAML me bhi aisi line
            // continuation nahi banti jab woh parent star par
            // ho; zyada indent par woh hamesha hissa hai, is
            // saral parser me suraksha ke liye roka gaya hai —
            // catalogs me plain continuation hai hi nahi).
            while (true) {
                val next = peekContentLine() ?: break
                val nextIndent = indentOf(next)
                if (nextIndent <= keyIndent) break
                val nextContent = next.trim()
                if (looksLikeMappingLine(nextContent)) break
                while (pos < lines.size && lines[pos] != next) pos++
                if (pos < lines.size) pos++
                val piece = stripPlainComment(nextContent).trim()
                text = if (piece.isEmpty()) text else "$text $piece"
            }
            return resolvePlainScalar(text)
        }

        private fun looksLikeMappingLine(content: String): Boolean {
            var i = 0
            while (i < content.length) {
                if (content[i] == ':' && (i + 1 >= content.length || content[i + 1] == ' ')) {
                    return true
                }
                i++
            }
            return false
        }

        /** Plain scalar me ` #` se comment shuru hota hai. */
        private fun stripPlainComment(chunk: String): String {
            var i = 0
            while (i < chunk.length) {
                if (chunk[i] == '#' && i > 0 && chunk[i - 1] == ' ') {
                    return chunk.substring(0, i)
                }
                i++
            }
            return chunk
        }

        /**
         * YAML 1.1 plain scalar resolution (PyYAML jaisa) —
         * [flatten] gair-text ko girayega, isliye type sach
         * hona chahiye.
         */
        private fun resolvePlainScalar(text: String): Any? {
            when (text) {
                "", "~", "null", "Null", "NULL" -> return null
            }
            when (text) {
                "true", "True", "TRUE", "yes", "Yes", "YES",
                "on", "On", "ON" -> return true
                "false", "False", "FALSE", "no", "No", "NO",
                "off", "Off", "OFF" -> return false
            }
            // Sankhya (int / float) — PyYAML ke aam roop.
            if (INT_RE.matches(text)) {
                return text.toLongOrNull() ?: text
            }
            if (FLOAT_RE.matches(text) && (text.contains('.') || text.contains('e') || text.contains('E'))) {
                return text.toDoubleOrNull() ?: text
            }
            return text
        }

        companion object {
            private val INT_RE = Regex("^[+-]?[0-9]+$")
            private val FLOAT_RE =
                Regex("^[+-]?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)([eE][+-]?[0-9]+)?$")

            /** `\` par khade escape ko ek char (ya surrogate jodi) me badlo. */
            fun unescape(s: String, backslashIndex: Int): String {
                val c = s[backslashIndex + 1]
                return when (c) {
                    '0' -> "\u0000"
                    'a' -> "\u0007"
                    'b' -> "\b"
                    't' -> "\t"
                    'n' -> "\n"
                    'v' -> "\u000B"
                    'f' -> "\u000C"
                    'r' -> "\r"
                    'e' -> "\u001B"
                    '"' -> "\""
                    '/' -> "/"
                    '\\' -> "\\"
                    ' ' -> " "
                    'N' -> "\u0085"
                    '_' -> "\u00A0"
                    'L' -> "\u2028"
                    'P' -> "\u2029"
                    'x', 'u', 'U' -> {
                        val len = escapeLength(s, backslashIndex)
                        val hex = s.substring(backslashIndex + 2, backslashIndex + len)
                        val code = hex.toIntOrNull(16)
                            ?: throw LocaleYamlException("bad hex escape: \\$c$hex")
                        String(Character.toChars(code))
                    }
                    else -> throw LocaleYamlException("unknown escape character: \\$c")
                }
            }

            /** Escape ki kul lambai (backslash samet). */
            fun escapeLength(s: String, backslashIndex: Int): Int {
                return when (s[backslashIndex + 1]) {
                    'x' -> 4
                    'u' -> 6
                    'U' -> 10
                    else -> 2
                }
            }
        }
    }
}
