package fts5CjkTest

import com.hermes.agent.core.CjkFtsDb
import com.hermes.agent.core.CjkToken
import com.hermes.agent.core.Fts5Cjk

/** JSON string escape (compare.py CASE lines ke liye). */
fun jq(v: Any?): String = when (v) {
    null -> "null"
    is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        .replace("\r", "\\r").replace("\t", "\\t") + "\""
    is Number, is Boolean -> v.toString()
    is List<*> -> "[" + v.joinToString(",") { jq(it) } + "]"
    is Map<*, *> -> "{" + v.entries.joinToString(",") { (k, vv) -> jq(k.toString()) + ":" + jq(vv) } + "}"
    is Pair<*, *> -> "[" + jq(v.first) + "," + jq(v.second) + "]"
    else -> jq(v.toString())
}

fun case(tag: String, v: Any?) = println("CASE|$tag|${jq(v)}")
fun kt(tag: String, ok: Boolean, detail: Any? = null) =
    println("kt_$tag|${if (ok) "PASS" else "FAIL"}${if (detail != null) "|${jq(detail)}" else ""}")

class FakeDb(
    var meta: MutableMap<String, String> = mutableMapOf(),
) : CjkFtsDb {
    val execs = ArrayList<String>()
    val sets = LinkedHashMap<String, String>()
    override fun execSql(sql: String) {
        execs.add(sql)
    }
    override fun queryStateMeta(key: String): String? = meta[key]
    override fun setStateMeta(key: String, value: String) {
        sets[key] = value
        meta[key] = value
    }
}

fun tokList(tokens: List<CjkToken>): List<List<Any>> =
    tokens.map { listOf(it.text, it.startCp, it.endCp, it.group) }

fun main() {
    val tokCases = listOf(
        "hello world",
        "웅기가말했다",
        "일본",
        "캘린더",
        "한",
        "hello캘린더world",
        "abc日本語def",
        "こんにちは",
        "カタカナ",
        "你好世界",
        "2024년",
        "a日本b",
        "日本語x日",
        "hi 일본 bye",
        "don't stop",
        "email@example.com",
        "ABC Def",
        "Äpfel",
        "",
        "   !!!",
        "𠀀𠀁",
        "a_b",
        "项目",
        "우리",
        "구글",
        "hello123",
        "x𠀀y",
    )
    for ((i, text) in tokCases.withIndex()) {
        case("tok_%02d".format(i + 1), tokList(Fts5Cjk.tokenize(text)))
    }
    val idxCases: List<String?> = listOf("Hello 캘린더 world", "你好世界", "", "no cjk here", null)
    for ((i, text) in idxCases.withIndex()) {
        case("idx_%02d".format(i + 1), Fts5Cjk.indexText(text))
    }
    for ((i, q) in listOf("캘린더", "hello 캘린더", "", "일본", "你好", "a b").withIndex()) {
        case("m_%02d".format(i + 1), Fts5Cjk.buildMatchExpression(q))
    }
    val cfgCases: List<Any?> = listOf(null, "false", "0", "off", "no", "true", "YES", false, 0, "  False  ", "on", "1")
    for ((i, v) in cfgCases.withIndex()) {
        case("cfg_%02d".format(i + 1), Fts5Cjk.isEnabled(mapOf("cjk_fts" to v)))
    }
    case("ddl_view", Fts5Cjk.VIEW_SQL)
    case("ddl_table", Fts5Cjk.TABLE_SQL)
    case("ddl_insert", Fts5Cjk.INSERT_SQL)
    case("ddl_delete", Fts5Cjk.DELETE_SQL)
    case("ddl_update", Fts5Cjk.UPDATE_SQL)
    case("ddl_update_insert", Fts5Cjk.UPDATE_INSERT_SQL)
    // Schema scenarios — fake DB se recorded actions.
    val fresh = FakeDb()
    Fts5Cjk.ensureSchema(fresh, true)
    case("sch_enabled_fresh", mapOf("exec" to fresh.execs, "set" to fresh.sets))
    val stale = FakeDb(mutableMapOf(Fts5Cjk.STALE_KEY to "1"))
    Fts5Cjk.ensureSchema(stale, true)
    case("sch_enabled_stale", mapOf("exec" to stale.execs, "set" to stale.sets))
    val off = FakeDb()
    Fts5Cjk.ensureSchema(off, false)
    case("sch_disabled", mapOf("exec" to off.execs, "set" to off.sets))
    // tokenizedRow.
    val rows = listOf(
        Fts5Cjk.tokenizedRow(7, "你好世界", "search", null),
        Fts5Cjk.tokenizedRow(3, null, null, null),
        Fts5Cjk.tokenizedRow(9, "hello", "tool_x", "{\"a\":1}"),
    )
    for ((i, r) in rows.withIndex()) {
        case("row_%02d".format(i + 1), listOf(r.rowId, r.content, r.toolName, r.toolCalls))
    }

    // ── Kotlin-only checks ──
    val lone = Fts5Cjk.tokenize("x𠀀y")
    kt("utf16_lone", lone.size == 3 && lone[1].toUtf16Range("x𠀀y") == (1 until 3), lone.map { it.toUtf16Range("x𠀀y").toString() })
    val bigram = Fts5Cjk.tokenize("𠀀𠀁")
    kt("utf16_bigram", bigram.size == 1 && bigram[0].toUtf16Range("𠀀𠀁") == (0 until 4))
    val batch = Fts5Cjk.tokenizeBatch(
        listOf(
            com.hermes.agent.core.CjkRow(1, "你好", null, null),
            com.hermes.agent.core.CjkRow(2, "hello", null, null),
        ),
    )
    kt("batch", batch[0].content == "你好" && batch[1].content == "hello")
    val groups = Fts5Cjk.tokenize("a b")
    kt("groups", groups.map { it.group } == listOf(0, 1))
    kt(
        "isCjk_bounds",
        Fts5Cjk.isCjk(0xAC00) && Fts5Cjk.isCjk(0xD7A3) && !Fts5Cjk.isCjk(0xD7A4) &&
            Fts5Cjk.isCjk(0x4E00) && Fts5Cjk.isCjk(0x9FFF) && !Fts5Cjk.isCjk(0xA000) &&
            Fts5Cjk.isCjk(0x3040) && Fts5Cjk.isCjk(0x30FF) && !Fts5Cjk.isCjk(0x3100) &&
            Fts5Cjk.isCjk(0x20000) && Fts5Cjk.isCjk(0x2FA1F) && !Fts5Cjk.isCjk(0x2FA20) &&
            !Fts5Cjk.isCjk(0x41),
    )
    kt("empty_match", Fts5Cjk.buildMatchExpression("   ") == "")
    kt("keys", Fts5Cjk.STALE_KEY == "fts_cjk_stale" && Fts5Cjk.HIGH_WATER_KEY == "fts_cjk_rebuild_high_water" && Fts5Cjk.PROGRESS_KEY == "fts_cjk_rebuild_progress")
}
