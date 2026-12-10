package com.hermes.agent.plugins.kanban

/**
 * Chhota JSON parser/writer — sirf Kanban board system ke liye.
 *
 * Asal Python `json` module jaisa vyavhaar (board.json + task JSON
 * columns ke liye): `json.dumps(..., indent=2, ensure_ascii=False)`
 * jaisa output (2-space indent, `": "` key separator, non-ASCII
 * raw, `"`/`\`/control chars escape), aur `json.loads` jaisa parse
 * (objects, arrays, strings `\uXXXX` samet, numbers, true/false/null).
 *
 * Yeh file isliye alag hai taaki oracle harness (kotlinc, bina
 * kotlinx-serialization) me bhi chal sake — app me Room/SQLite ke
 * saath bhi yahi use hota hai.
 */
object KanbanJson {

    sealed interface Value {
        data class Str(val s: String) : Value
        data class Num(val raw: String) : Value {
            val asLong: Long? get() = raw.toLongOrNull()
            val asDouble: Double? get() = raw.toDoubleOrNull()
        }
        data class Bool(val b: Boolean) : Value
        object Null : Value
        data class Arr(val items: List<Value>) : Value
        data class Obj(val entries: LinkedHashMap<String, Value>) : Value
    }

    class ParseException(message: String) : IllegalArgumentException(message)

    fun parse(text: String): Value {
        val p = Parser(text)
        val v = p.value()
        p.ws()
        if (p.pos != text.length) throw ParseException("trailing data at ${p.pos}")
        return v
    }

    /** Python `json.loads` jaisa: kharab/khaali value par [default]. */
    fun parseOrNull(text: String?): Value? {
        if (text.isNullOrBlank()) return null
        return try {
            parse(text)
        } catch (e: Exception) {
            null
        }
    }

    /** Kotlin value -> [Value]: String/Long/Int/Double/Boolean/null/List/Map. */
    fun of(value: Any?): Value = when (value) {
        null -> Value.Null
        is Value -> value
        is String -> Value.Str(value)
        is Boolean -> Value.Bool(value)
        is Long -> Value.Num(value.toString())
        is Int -> Value.Num(value.toString())
        is Double -> Value.Num(pythonDouble(value))
        is Float -> Value.Num(pythonDouble(value.toDouble()))
        is List<*> -> Value.Arr(value.map { of(it) })
        is Map<*, *> -> Value.Obj(LinkedHashMap<String, Value>().also { m ->
            value.forEach { (k, v) -> m[k.toString()] = of(v) }
        })
        else -> Value.Str(value.toString())
    }

    /** Python `json.dumps(value, indent=2, ensure_ascii=False)` jaisa. */
    fun dumps(value: Value): String = buildString { dump(value, 0) }

    fun dumps(value: Any?): String = dumps(of(value))

    /** Compact (ek line) dumps — CASE lines ke liye. */
    fun dumpsCompact(value: Value): String = buildString { dumpCompact(value) }

    fun dumpsCompact(value: Any?): String = dumpsCompact(of(value))

    private fun StringBuilder.dumpCompact(v: Value) {
        when (v) {
            is Value.Str -> append(quote(v.s))
            is Value.Num -> append(v.raw)
            is Value.Bool -> append(if (v.b) "true" else "false")
            Value.Null -> append("null")
            is Value.Arr -> {
                append("[")
                v.items.forEachIndexed { i, item ->
                    if (i > 0) append(",")
                    dumpCompact(item)
                }
                append("]")
            }
            is Value.Obj -> {
                append("{")
                v.entries.entries.forEachIndexed { i, (k, item) ->
                    if (i > 0) append(",")
                    append(quote(k))
                    append(":")
                    dumpCompact(item)
                }
                append("}")
            }
        }
    }

    private fun pythonDouble(d: Double): String = when {
        d.isNaN() || d.isInfinite() -> throw IllegalArgumentException("not a JSON number: $d")
        d == d.toLong().toDouble() && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble() ->
            "${d.toLong()}.0"
        else -> d.toString()
    }

    private fun StringBuilder.dump(v: Value, indent: Int) {
        when (v) {
            is Value.Str -> append(quote(v.s))
            is Value.Num -> append(v.raw)
            is Value.Bool -> append(if (v.b) "true" else "false")
            Value.Null -> append("null")
            is Value.Arr -> {
                if (v.items.isEmpty()) {
                    append("[]")
                } else {
                    append("[\n")
                    v.items.forEachIndexed { i, item ->
                        append("  ".repeat(indent + 1))
                        dump(item, indent + 1)
                        if (i < v.items.size - 1) append(",")
                        append("\n")
                    }
                    append("  ".repeat(indent))
                    append("]")
                }
            }
            is Value.Obj -> {
                if (v.entries.isEmpty()) {
                    append("{}")
                } else {
                    append("{\n")
                    val list = v.entries.entries.toList()
                    list.forEachIndexed { i, (k, item) ->
                        append("  ".repeat(indent + 1))
                        append(quote(k))
                        append(": ")
                        dump(item, indent + 1)
                        if (i < list.size - 1) append(",")
                        append("\n")
                    }
                    append("  ".repeat(indent))
                    append("}")
                }
            }
        }
    }

    /** Python `json.dumps` escaping (ensure_ascii=False: non-ASCII raw). */
    fun quote(s: String): String = buildString {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private class Parser(private val text: String) {
        var pos = 0

        fun ws() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        fun value(): Value {
            ws()
            if (pos >= text.length) throw ParseException("unexpected end at $pos")
            return when (text[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> Value.Str(string())
                't' -> literal("true", Value.Bool(true))
                'f' -> literal("false", Value.Bool(false))
                'n' -> literal("null", Value.Null)
                else -> number()
            }
        }

        private fun literal(word: String, v: Value): Value {
            if (!text.startsWith(word, pos)) throw ParseException("bad literal at $pos")
            pos += word.length
            return v
        }

        private fun obj(): Value {
            pos++ // {
            val map = LinkedHashMap<String, Value>()
            ws()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return Value.Obj(map)
            }
            while (true) {
                ws()
                if (pos >= text.length || text[pos] != '"') throw ParseException("expected key at $pos")
                val key = string()
                ws()
                if (pos >= text.length || text[pos] != ':') throw ParseException("expected ':' at $pos")
                pos++
                map[key] = value()
                ws()
                when {
                    pos < text.length && text[pos] == ',' -> pos++
                    pos < text.length && text[pos] == '}' -> {
                        pos++
                        return Value.Obj(map)
                    }
                    else -> throw ParseException("expected ',' or '}' at $pos")
                }
            }
        }

        private fun arr(): Value {
            pos++ // [
            val items = mutableListOf<Value>()
            ws()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return Value.Arr(items)
            }
            while (true) {
                items.add(value())
                ws()
                when {
                    pos < text.length && text[pos] == ',' -> pos++
                    pos < text.length && text[pos] == ']' -> {
                        pos++
                        return Value.Arr(items)
                    }
                    else -> throw ParseException("expected ',' or ']' at $pos")
                }
            }
        }

        private fun string(): String {
            // text[pos] == '"'
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) throw ParseException("bad escape at $pos")
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw ParseException("bad \\u at $pos")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw ParseException("bad \\u$hex")
                                pos += 4
                                if (code in 0xD800..0xDBFF && pos + 6 <= text.length &&
                                    text[pos] == '\\' && text[pos + 1] == 'u'
                                ) {
                                    val lo = text.substring(pos + 2, pos + 6).toIntOrNull(16)
                                    if (lo != null && lo in 0xDC00..0xDFFF) {
                                        pos += 6
                                        sb.appendCodePoint(
                                            0x10000 + ((code - 0xD800) shl 10) + (lo - 0xDC00)
                                        )
                                        continue
                                    }
                                }
                                sb.append(code.toChar())
                            }
                            else -> throw ParseException("bad escape \\$e at $pos")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw ParseException("unterminated string")
        }

        private fun number(): Value {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            if (pos < text.length && text[pos] == '.') {
                pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos == start) throw ParseException("bad number at $start")
            return Value.Num(text.substring(start, pos))
        }
    }
}
