package fts5CjkWiringTest

import com.hermes.agent.core.CjkMessageRow
import com.hermes.agent.core.CjkRow
import com.hermes.agent.core.CjkSyncDb
import com.hermes.agent.core.Fts5Cjk
import com.hermes.agent.core.Fts5CjkSearch
import com.hermes.agent.core.Fts5CjkSync
import java.sql.Connection
import java.sql.DriverManager

// FTS5 CJK wiring oracle test — Fts5CjkSync (live sync + backfill + search
// routing) ko ASAL SQLite DB par chalakar oracle.py (Python sqlite3 +
// transliterated tokenizer + sync niyam) se milata hai.
//
//   bash run_test.sh
//
// Kotlin: core/Fts5Cjk.kt + core/Fts5CjkSync.kt (ASAL files) + Main.kt,
// kotlinc 2.0.20 + sqlite-jdbc 3.49.1.0 (~/android-tools).
// DB: har scenario ko taaza in-memory SQLite milta hai — messages table
// Room ke asal column naamo (camelCase) ke saath, taaki VIEW_SQL /
// TABLE_SQL wahi chalein jo app me chalte hain.

fun json(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Number -> v.toString()
    is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
    is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
        .joinToString(",") { (k, x) -> json(k.toString()) + ":" + json(x) } + "}"
    is List<*> -> "[" + v.joinToString(",") { json(it) } + "]"
    else -> json(v.toString())
}

fun case(tag: String, v: Any?) {
    println("CASE|$tag|${json(v)}")
}

var ktFailures = 0
fun check(name: String, cond: Boolean) {
    println("kt_$name|${if (cond) "PASS" else "FAIL"}")
    if (!cond) ktFailures++
}

class JdbcDb(private val conn: Connection) : CjkSyncDb {
    override fun execSql(sql: String, args: Array<out Any?>) {
        conn.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.execute()
        }
    }

    override fun queryLong(sql: String, args: Array<out Any?>): Long? {
        conn.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs ->
                return if (rs.next()) {
                    val o = rs.getObject(1)
                    if (o == null) null else (o as Number).toLong()
                } else null
            }
        }
    }

    override fun queryLongs(sql: String, args: Array<out Any?>): List<Long> {
        conn.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs ->
                val out = mutableListOf<Long>()
                while (rs.next()) out.add((rs.getObject(1) as Number).toLong())
                return out
            }
        }
    }

    override fun queryRows(sql: String, args: Array<out Any?>): List<CjkRow> {
        conn.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs ->
                val out = mutableListOf<CjkRow>()
                while (rs.next()) {
                    out.add(
                        CjkRow(
                            rowId = rs.getLong("id"),
                            content = rs.getString("content"),
                            toolName = rs.getString("toolName"),
                            toolCalls = rs.getString("toolCalls"),
                        )
                    )
                }
                return out
            }
        }
    }

    override fun queryString(sql: String, args: Array<out Any?>): String? {
        conn.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs ->
                return if (rs.next()) rs.getString(1) else null
            }
        }
    }

    fun execDirect(sql: String) {
        conn.createStatement().use { it.execute(sql) }
    }
}

fun newDb(): JdbcDb {
    val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    val db = JdbcDb(conn)
    db.execDirect(
        "CREATE TABLE messages (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, sessionId TEXT NOT NULL, " +
            "role TEXT NOT NULL, content TEXT, toolCallId TEXT, toolCalls TEXT, " +
            "toolName TEXT, timestamp REAL NOT NULL DEFAULT 0, tokenCount INTEGER NOT NULL DEFAULT 0, " +
            "reasoning TEXT, metadataJson TEXT NOT NULL DEFAULT '{}', active INTEGER NOT NULL DEFAULT 1)"
    )
    db.execDirect("CREATE TABLE state_meta (`key` TEXT PRIMARY KEY, value TEXT NOT NULL)")
    return db
}

fun JdbcDb.insertDirect(
    id: Long? = null,
    role: String,
    content: String?,
    toolName: String? = null,
    toolCalls: String? = null,
): Long {
    if (id != null) {
        execSql(
            "INSERT INTO messages (id, sessionId, role, content, toolName, toolCalls, timestamp) " +
                "VALUES (?, 's1', ?, ?, ?, ?, 0)",
            arrayOf(id, role, content, toolName, toolCalls),
        )
        return id
    }
    execSql(
        "INSERT INTO messages (sessionId, role, content, toolName, toolCalls, timestamp) " +
            "VALUES ('s1', ?, ?, ?, ?, 0)",
        arrayOf(role, content, toolName, toolCalls),
    )
    return queryLong("SELECT last_insert_rowid()") ?: -1L
}

fun JdbcDb.indexRowIds(): List<Long> = try {
    queryLongs("SELECT rowid FROM messagesFtsCjk ORDER BY rowid")
} catch (e: Exception) {
    listOf(-1L) // table hi nahi (drop ke baad) — probe ka jawab.
}

fun JdbcDb.markers(): Map<String, String> {
    val out = mutableMapOf<String, String>()
    for (k in listOf(Fts5Cjk.STALE_KEY, Fts5Cjk.HIGH_WATER_KEY, Fts5Cjk.PROGRESS_KEY)) {
        val v = queryString("SELECT value FROM state_meta WHERE `key` = ?", arrayOf(k))
        if (v != null) out[k] = v
    }
    return out
}

fun JdbcDb.tableExists(name: String): Boolean =
    queryLong("SELECT 1 FROM sqlite_master WHERE name = ?", arrayOf(name)) != null

fun row(role: String, content: String?, toolName: String? = null, toolCalls: String? = null) =
    CjkMessageRow(0L, role, content, toolName, toolCalls)

fun search(sync: Fts5CjkSync, query: String): List<Long> =
    sync.searchRowIds(Fts5Cjk.buildMatchExpression(query), null, 10)

fun main() {
    // ── 1. Routing pure functions ──
    case(
        "route_contains",
        listOf("hello", "你好", "캘린더", "abc日本def", "aé", "𐀀", "。", "ᄀ")
            .map { Fts5CjkSearch.containsCjk(it) },
    )
    case(
        "route_lone",
        listOf("你好", "你", "你好你", "a你b", "你a好", "hello", "日本語", "日", "", "a日b本")
            .map { Fts5CjkSearch.hasLoneCjkRun(it) },
    )
    case(
        "route_strip",
        listOf("nimb*", "日本*", "a* b*", "AND foo*", "***", "no star", "a*b", "  spaced*  query* ")
            .map { listOf(it, Fts5CjkSearch.stripCjkWildcards(it)) },
    )
    case(
        "route_quote",
        listOf("hello world", "a OR b", "say \"hi\"", "a  b", "x NOT y AND z")
            .map { listOf(it, Fts5CjkSearch.quoteFtsTokens(it)) },
    )

    // ── 2. Fresh schema + live sync + delete + update + disable ──
    val db = newDb()
    val sync = Fts5CjkSync(db)
    sync.ensureSchema(true)
    case(
        "db_schema_fresh",
        mapOf(
            "tables" to listOf("messagesFtsCjk", "messagesFtsCjkSrc")
                .filter { db.tableExists(it) },
            "available" to sync.available,
            "markers" to db.markers(),
        ),
    )
    val id1 = db.insertDirect(role = "user", content = "캘린더 일정 확인")
    val id2 = db.insertDirect(role = "user", content = "hello world")
    val id3 = db.insertDirect(role = "tool", content = "tool output 日本語")
    val id4 = db.insertDirect(role = "assistant", content = "项目进度更新")
    sync.onMessageInserted(row("user", "캘린더 일정 확인").copy(rowId = id1))
    sync.onMessageInserted(row("user", "hello world").copy(rowId = id2))
    sync.onMessageInserted(row("tool", "tool output 日本語").copy(rowId = id3))
    sync.onMessageInserted(row("assistant", "项目进度更新").copy(rowId = id4))
    case(
        "db_insert",
        mapOf(
            "index" to db.indexRowIds(),
            "search" to mapOf(
                "cal" to search(sync, "캘린더"),
                "proj" to search(sync, "项目"),
                "hello" to search(sync, "hello"),
                "jp" to search(sync, "日本"),
            ),
        ),
    )
    sync.onMessageDeleted(row("user", "캘린더 일정 확인").copy(rowId = id1))
    case(
        "db_delete",
        mapOf("index" to db.indexRowIds(), "search" to search(sync, "캘린더")),
    )
    sync.onMessageUpdated(
        row("user", "hello world").copy(rowId = id2),
        row("user", "goodbye world").copy(rowId = id2),
    )
    case(
        "db_update",
        mapOf(
            "index" to db.indexRowIds(),
            "hello" to search(sync, "hello"),
            "goodbye" to search(sync, "goodbye"),
        ),
    )
    sync.ensureSchema(false)
    val id5 = db.insertDirect(role = "user", content = "goodbye again")
    sync.onMessageInserted(row("user", "goodbye again").copy(rowId = id5))
    case(
        "db_disabled",
        mapOf(
            "table" to db.tableExists("messagesFtsCjk"),
            "stale" to (db.markers()["fts_cjk_stale"] ?: ""),
            "available" to sync.available,
            "search" to search(sync, "goodbye"),
        ),
    )

    // ── 3. Backfill (populated DB, markers, chunk engine) ──
    val db2 = newDb()
    val sync2 = Fts5CjkSync(db2)
    db2.insertDirect(id = 1, role = "user", content = "서울 날씨")
    db2.insertDirect(id = 2, role = "user", content = "北京 天气")
    db2.insertDirect(id = 3, role = "assistant", content = "hello again")
    db2.insertDirect(id = 4, role = "user", content = "東京 観光")
    db2.insertDirect(id = 5, role = "tool", content = "tool 日本語")
    sync2.ensureSchema(true)
    val status0 = sync2.rebuildStatus()
    case(
        "db_backfill_ensure",
        mapOf(
            "available" to sync2.available,
            "markers" to db2.markers(),
            "status" to if (status0 == null) null else mapOf(
                "total" to status0.total,
                "indexed" to status0.indexed,
                "percent" to status0.percent,
            ),
            "search_seoul" to search(sync2, "서울"),
        ),
    )
    val id6 = db2.insertDirect(role = "user", content = "부산 여행")
    sync2.onMessageInserted(row("user", "부산 여행").copy(rowId = id6))
    case("db_backfill_live6", mapOf("index" to db2.indexRowIds()))
    val more1 = sync2.rebuildStep(2)
    val st1 = sync2.rebuildStatus()
    case(
        "db_backfill_step1",
        mapOf(
            "more" to more1,
            "status" to if (st1 == null) null else mapOf(
                "total" to st1.total, "indexed" to st1.indexed, "percent" to st1.percent,
            ),
            "index" to db2.indexRowIds(),
        ),
    )
    val more2 = sync2.rebuildStep(2)
    val st2 = sync2.rebuildStatus()
    case(
        "db_backfill_step2",
        mapOf(
            "more" to more2,
            "status" to if (st2 == null) null else mapOf(
                "total" to st2.total, "indexed" to st2.indexed, "percent" to st2.percent,
            ),
            "index" to db2.indexRowIds(),
        ),
    )
    val more3 = sync2.rebuildStep(2)
    case(
        "db_backfill_step3",
        mapOf(
            "more" to more3,
            "markers" to db2.markers(),
            "available" to sync2.available,
            "index" to db2.indexRowIds(),
            "search" to mapOf(
                "seoul" to search(sync2, "서울"),
                "tokyo" to search(sync2, "東京"),
                "hello" to search(sync2, "hello"),
            ),
        ),
    )

    // ── 4. Id-gate (markers haath se) ──
    val db3 = newDb()
    val sync3 = Fts5CjkSync(db3)
    db3.execSql(
        "INSERT INTO state_meta (`key`, value) VALUES ('fts_cjk_rebuild_high_water', '10')",
    )
    db3.execSql(
        "INSERT INTO state_meta (`key`, value) VALUES ('fts_cjk_rebuild_progress', '4')",
    )
    case(
        "db_gate",
        mapOf(
            "3" to sync3.isSyncableRowId(3),
            "4" to sync3.isSyncableRowId(4),
            "5" to sync3.isSyncableRowId(5),
            "7" to sync3.isSyncableRowId(7),
            "10" to sync3.isSyncableRowId(10),
            "11" to sync3.isSyncableRowId(11),
        ),
    )

    // ── 5. Stale breadcrumb blocks serving ──
    val db4 = newDb()
    val sync4 = Fts5CjkSync(db4)
    sync4.ensureSchema(true)
    val sId = db4.insertDirect(role = "user", content = "stale test 大阪")
    sync4.onMessageInserted(row("user", "stale test 大阪").copy(rowId = sId))
    db4.execSql(
        "INSERT INTO state_meta (`key`, value) VALUES ('fts_cjk_stale', '1') " +
            "ON CONFLICT(`key`) DO UPDATE SET value = excluded.value",
    )
    sync4.ensureSchema(true)
    sync4.onMessageInserted(row("user", "never indexed").copy(rowId = sId + 1))
    case(
        "db_stale",
        mapOf(
            "available" to sync4.available,
            "stale" to (db4.markers()["fts_cjk_stale"] ?: ""),
            "index" to db4.indexRowIds(),
            "search" to search(sync4, "大阪"),
        ),
    )

    // ── Kotlin-only checks ──
    val db5 = newDb()
    val sync5 = Fts5CjkSync(db5)
    check("rebuild_no_markers", !sync5.rebuildStep())
    check("search_empty_expr", sync5.searchRowIds("", null, 10).isEmpty())
    check("search_no_db", Fts5CjkSync(null).searchRowIds("\"x\"", null, 10).isEmpty())
    sync5.ensureSchema(true)
    val kId = db5.insertDirect(role = "user", content = "same same")
    val same = row("user", "same same").copy(rowId = kId)
    sync5.onMessageInserted(same)
    val before = db5.indexRowIds()
    sync5.onMessageUpdated(same, same)
    check("update_same_noop", db5.indexRowIds() == before)
    val tId = db5.insertDirect(role = "tool", content = "tool secret")
    sync5.onMessageInserted(row("tool", "tool secret").copy(rowId = tId))
    check("tool_never_indexed", tId !in db5.indexRowIds())
    check("gate_no_markers", sync5.isSyncableRowId(999))
    if (ktFailures > 0) {
        println("KT FAILURES: $ktFailures")
    } else {
        println("ALL KT CHECKS PASSED")
    }
}
