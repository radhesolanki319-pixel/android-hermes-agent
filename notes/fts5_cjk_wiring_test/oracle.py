#!/usr/bin/env python3
"""FTS5 CJK wiring oracle — Fts5CjkSync.kt ke khilaf Python sqlite3 simulation.

CASE lines: `CASE|<tag>|<json>` — compare.py inhe Main.kt ke output se milata hai.

Tokenizer (`is_cjk` / `unicode61_tokens` / `emit_token` / `tokenize` /
`index_text` / `build_match`): `notes/fts5_cjk_test/oracle.py` se liya —
waha asal C code (`native/fts5_cjk/fts5_cjk.c`) ke khilaf verify hai.

Search routing (`_is_cjk` / `_contains_cjk` / `_has_lone_cjk_run` /
`_strip_cjk_wildcards` / `_quote_fts_tokens`): `hermes_state_search.py`
se akshar-ba-akshar (ranges + logic wahi; `agent.skill_commands` wale
import ki wajah se module seedha import nahi hota, isliye yaha copy hai).

Sync simulation (`SyncSim`): `Fts5CjkSync.kt` ke niyam — schema/markers/
id-gate/chunk engine/stale — Python sqlite3 (asal FTS5) par dobara chalaye
gaye; tokenize wahi transliteration se hota hai.
"""
import json
import sqlite3
import sys

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"


def case(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, ensure_ascii=False)))


# ── Tokenizer — fts5_cjk_test/oracle.py se (C-verified) ──


def is_cjk(cp):
    return (
        0xAC00 <= cp <= 0xD7A3
        or 0x1100 <= cp <= 0x11FF
        or 0x3130 <= cp <= 0x318F
        or 0xA960 <= cp <= 0xA97F
        or 0xD7B0 <= cp <= 0xD7FF
        or 0x4E00 <= cp <= 0x9FFF
        or 0x3400 <= cp <= 0x4DBF
        or 0xF900 <= cp <= 0xFAFF
        or 0x20000 <= cp <= 0x2FA1F
        or 0x3040 <= cp <= 0x309F
        or 0x30A0 <= cp <= 0x30FF
        or 0x31F0 <= cp <= 0x31FF
    )


def unicode61_tokens(text):
    out = []
    group = 0
    i = 0
    while i < len(text):
        if not text[i].isalnum():
            i += 1
            continue
        s = i
        while i < len(text) and text[i].isalnum():
            i += 1
        out.append((text[s:i].lower(), s, i, group))
        group += 1
    return out


def emit_token(tok, out):
    text, start, _end, group = tok
    cps = list(text)
    if not any(is_cjk(ord(c)) for c in cps):
        out.append((text, start, start + len(cps), group))
        return
    i = 0
    while i < len(cps):
        seg = i
        if not is_cjk(ord(cps[i])):
            i += 1
            while i < len(cps) and not is_cjk(ord(cps[i])):
                i += 1
            out.append(("".join(cps[seg:i]), start + seg, start + i, group))
        else:
            b0 = seg
            b1 = seg + 1
            i += 1
            n = 1
            while i < len(cps) and is_cjk(ord(cps[i])):
                i += 1
                n += 1
                if n >= 2:
                    b2 = i
                    out.append(("".join(cps[b0:b2]), start + b0, start + b2, group))
                    b0, b1 = b1, b2
            if n == 1:
                out.append(("".join(cps[seg:b1]), start + seg, start + b1, group))


def tokenize(text):
    out = []
    for tok in unicode61_tokens(text):
        emit_token(tok, out)
    return out


def index_text(content):
    if content is None:
        return None
    return " ".join(t[0] for t in tokenize(content))


def build_match(query):
    toks = tokenize(query)
    if not toks:
        return ""
    groups = {}
    for t in toks:
        groups.setdefault(t[3], []).append(t[0])
    parts = []
    for g in sorted(groups):
        parts.append('"' + " ".join(x.replace('"', '""') for x in groups[g]) + '"')
    return " ".join(parts)


# ── Search routing — hermes_state_search.py se akshar-ba-akshar ──

_CJK_RANGES = (
    (0x4E00, 0x9FFF), (0x3400, 0x4DBF), (0x20000, 0x2A6DF), (0x3000, 0x303F), (0x3040, 0x309F),
    (0x30A0, 0x30FF), (0xAC00, 0xD7AF),
)


def _is_cjk(cp):
    return any(lo <= cp <= hi for lo, hi in _CJK_RANGES)


def _contains_cjk(text):
    return any(_is_cjk(ord(ch)) for ch in text)


def _has_lone_cjk_run(query):
    run = 0
    for ch in query:
        if _is_cjk(ord(ch)):
            run += 1
        else:
            if run == 1:
                return True
            run = 0
    return run == 1


_FTS_OPERATORS = {"AND", "OR", "NOT"}


def _strip_cjk_wildcards(raw_query):
    if "*" not in raw_query:
        return raw_query
    stripped = []
    for token in raw_query.split():
        if token.upper() in _FTS_OPERATORS:
            stripped.append(token)
        else:
            stripped.append(token.rstrip("*") or token)
    return " ".join(stripped) or raw_query


def _quote_fts_tokens(raw_query):
    return " ".join(
        tok if tok.upper() in _FTS_OPERATORS else '"' + tok.replace('"', '""') + '"'
        for tok in raw_query.split()
    )


# ── DDL — Fts5Cjk.kt se akshar-ba-akshar ──

VIEW_SQL = (
    "CREATE VIEW IF NOT EXISTS messagesFtsCjkSrc AS "
    "SELECT id, role, content, toolName, toolCalls FROM messages WHERE role <> 'tool'"
)
TABLE_SQL = (
    "CREATE VIRTUAL TABLE IF NOT EXISTS messagesFtsCjk USING fts5("
    "content, toolName, toolCalls, "
    "content='messagesFtsCjkSrc', content_rowid='id', tokenize='unicode61')"
)
INSERT_SQL = "INSERT INTO messagesFtsCjk(rowid, content, toolName, toolCalls) VALUES (?, ?, ?, ?)"
DELETE_SQL = (
    "INSERT INTO messagesFtsCjk(messagesFtsCjk, rowid, content, toolName, toolCalls) "
    "VALUES ('delete', ?, ?, ?, ?)"
)
STALE_KEY = "fts_cjk_stale"
HIGH_WATER_KEY = "fts_cjk_rebuild_high_water"
PROGRESS_KEY = "fts_cjk_rebuild_progress"
CHUNK_ROWS = 500


def tokenized_row(row_id, content, tool_name, tool_calls):
    return (row_id, index_text(content), index_text(tool_name), index_text(tool_calls))


class SyncSim:
    """Fts5CjkSync.kt ka Python roop — niyam wahi, engine sqlite3."""

    def __init__(self, conn):
        self.conn = conn
        self.enabled = True
        self.available = False
        self.table_live = False
        self.stale_known = False
        self.schema_ensured = False

    def get_meta(self, key):
        row = self.conn.execute(
            "SELECT value FROM state_meta WHERE `key` = ?", (key,)
        ).fetchone()
        return row[0] if row else None

    def put_meta(self, key, value):
        self.conn.execute(
            "INSERT INTO state_meta (`key`, value) VALUES (?, ?) "
            "ON CONFLICT(`key`) DO UPDATE SET value = excluded.value",
            (key, value),
        )
        self.conn.commit()

    def del_meta(self, key):
        self.conn.execute("DELETE FROM state_meta WHERE `key` = ?", (key,))
        self.conn.commit()

    def high_water(self):
        v = self.get_meta(HIGH_WATER_KEY)
        return int(v) if v is not None else None

    def progress(self):
        v = self.get_meta(PROGRESS_KEY)
        return int(v) if v is not None else 0

    def rebuild_status(self):
        hw = self.high_water()
        if hw is None or hw <= 0:
            return None
        prog = self.progress()
        return {"total": hw, "indexed": prog, "percent": min(100, int(100 * prog / hw))}

    def ensure_schema(self, enabled=True):
        self.enabled = enabled
        if not enabled:
            self.conn.execute("DROP TABLE IF EXISTS messagesFtsCjk")
            self.conn.commit()
            self.put_meta(STALE_KEY, "1")
            self.available = False
            self.table_live = False
            self.stale_known = True
            self.schema_ensured = True
            return
        present = self.conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
            ("messagesFtsCjk",),
        ).fetchone() is not None
        self.conn.execute(VIEW_SQL)
        self.conn.execute(TABLE_SQL)
        self.conn.commit()
        self.table_live = True
        if not present:
            self.del_meta(STALE_KEY)
            self.stale_known = False
            count = self.conn.execute(
                "SELECT COUNT(*) FROM messages WHERE role <> 'tool'"
            ).fetchone()[0]
            if count > 0:
                hw = self.conn.execute("SELECT COALESCE(MAX(id), 0) FROM messages").fetchone()[0]
                self.put_meta(HIGH_WATER_KEY, str(hw))
                self.put_meta(PROGRESS_KEY, "0")
        if self.get_meta(STALE_KEY) is not None:
            self.available = False
            self.stale_known = True
            self.schema_ensured = True
            return
        self.stale_known = False
        self.available = self.rebuild_status() is None
        self.schema_ensured = True

    def ensure_schema_once(self):
        if not self.schema_ensured:
            self.ensure_schema()

    def is_syncable(self, row_id):
        hw = self.high_water()
        if hw is None:
            return True
        return row_id > hw or row_id <= self.progress()

    def _mark_stale(self):
        self.put_meta(STALE_KEY, "1")
        self.stale_known = True
        self.available = False

    def can_sync(self, role, row_id):
        if not self.enabled or not self.table_live or self.stale_known:
            return False
        if role == "tool":
            return False
        return self.is_syncable(row_id)

    def on_insert(self, row):
        if not self.can_sync(row["role"], row["id"]):
            return
        try:
            rid, c, tn, tc = tokenized_row(row["id"], row["content"], row["toolName"], row["toolCalls"])
            self.conn.execute(INSERT_SQL, (rid, c, tn, tc))
            self.conn.commit()
        except Exception:
            self.conn.rollback()
            self._mark_stale()

    def on_delete(self, row):
        if not self.can_sync(row["role"], row["id"]):
            return
        try:
            rid, c, tn, tc = tokenized_row(row["id"], row["content"], row["toolName"], row["toolCalls"])
            self.conn.execute(DELETE_SQL, (rid, c, tn, tc))
            self.conn.commit()
        except Exception:
            self.conn.rollback()
            self._mark_stale()

    def on_update(self, old, new):
        if old == new:
            return
        self.on_delete(old)
        self.on_insert(new)

    def rebuild_step(self, chunk_rows=CHUNK_ROWS):
        hw = self.high_water()
        if hw is None:
            return False
        prog = self.progress()
        if prog >= hw:
            self.finish_rebuild()
            return False
        upper = min(prog + chunk_rows, hw)
        try:
            rows = self.conn.execute(
                "SELECT id, content, toolName, toolCalls FROM messages "
                "WHERE role <> 'tool' AND id > ? AND id <= ? ORDER BY id ASC",
                (prog, upper),
            ).fetchall()
            for r in rows:
                rid, c, tn, tc = tokenized_row(r[0], r[1], r[2], r[3])
                self.conn.execute(INSERT_SQL, (rid, c, tn, tc))
            self.put_meta(PROGRESS_KEY, str(upper))
            self.conn.commit()
            if upper < hw:
                return True
            self.finish_rebuild()
            return False
        except Exception:
            self.conn.rollback()
            return True

    def finish_rebuild(self):
        hw = self.high_water() or 0
        prog = self.progress()
        try:
            missing = self.conn.execute(
                "SELECT m.id, m.content, m.toolName, m.toolCalls FROM messages m "
                "WHERE m.role <> 'tool' AND m.id > ? AND m.id <= ? "
                "AND NOT EXISTS (SELECT 1 FROM messagesFtsCjk_docsize d WHERE d.id = m.id) "
                "ORDER BY m.id ASC",
                (prog, hw),
            ).fetchall()
            for r in missing:
                rid, c, tn, tc = tokenized_row(r[0], r[1], r[2], r[3])
                self.conn.execute(INSERT_SQL, (rid, c, tn, tc))
            self.conn.commit()
        except Exception:
            self.conn.rollback()
            return
        self.del_meta(HIGH_WATER_KEY)
        self.del_meta(PROGRESS_KEY)
        self.del_meta(STALE_KEY)
        self.stale_known = False
        self.available = True

    def search_row_ids(self, expr, session_id, limit):
        if not self.available or not expr or limit <= 0:
            return []
        sql = (
            "SELECT messagesFtsCjk.rowid FROM messagesFtsCjk "
            "JOIN messages ON messages.id = messagesFtsCjk.rowid "
            "WHERE messagesFtsCjk MATCH ? AND messages.active = 1 "
        )
        args = [expr]
        if session_id is not None:
            sql += "AND messages.sessionId = ? "
            args.append(session_id)
        sql += "ORDER BY rank LIMIT ?"
        args.append(limit)
        try:
            return [r[0] for r in self.conn.execute(sql, args).fetchall()]
        except Exception:
            return []


def new_db():
    conn = sqlite3.connect(":memory:")
    conn.execute(
        "CREATE TABLE messages ("
        "id INTEGER PRIMARY KEY AUTOINCREMENT, sessionId TEXT NOT NULL, "
        "role TEXT NOT NULL, content TEXT, toolCallId TEXT, toolCalls TEXT, "
        "toolName TEXT, timestamp REAL NOT NULL DEFAULT 0, tokenCount INTEGER NOT NULL DEFAULT 0, "
        "reasoning TEXT, metadataJson TEXT NOT NULL DEFAULT '{}', active INTEGER NOT NULL DEFAULT 1)"
    )
    conn.execute("CREATE TABLE state_meta (`key` TEXT PRIMARY KEY, value TEXT NOT NULL)")
    conn.commit()
    return conn


def insert_direct(conn, role, content, row_id=None, tool_name=None, tool_calls=None):
    if row_id is not None:
        conn.execute(
            "INSERT INTO messages (id, sessionId, role, content, toolName, toolCalls, timestamp) "
            "VALUES (?, 's1', ?, ?, ?, ?, 0)",
            (row_id, role, content, tool_name, tool_calls),
        )
        conn.commit()
        return row_id
    cur = conn.execute(
        "INSERT INTO messages (sessionId, role, content, toolName, toolCalls, timestamp) "
        "VALUES ('s1', ?, ?, ?, ?, 0)",
        (role, content, tool_name, tool_calls),
    )
    conn.commit()
    return cur.lastrowid


def index_row_ids(conn):
    try:
        return [r[0] for r in conn.execute(
            "SELECT rowid FROM messagesFtsCjk ORDER BY rowid"
        ).fetchall()]
    except Exception:
        return [-1]


def markers(conn):
    out = {}
    for k in (STALE_KEY, HIGH_WATER_KEY, PROGRESS_KEY):
        row = conn.execute(
            "SELECT value FROM state_meta WHERE `key` = ?", (k,)
        ).fetchone()
        if row:
            out[k] = row[0]
    return out


def table_exists(conn, name):
    return conn.execute(
        "SELECT 1 FROM sqlite_master WHERE name = ?", (name,)
    ).fetchone() is not None


def mkrow(row_id, role, content, tool_name=None, tool_calls=None):
    return {"id": row_id, "role": role, "content": content,
            "toolName": tool_name, "toolCalls": tool_calls}


def search(sync, query):
    return sync.search_row_ids(build_match(query), None, 10)


def main():
    # ── 1. Routing pure functions ──
    case("route_contains", [_contains_cjk(t) for t in
                            ["hello", "你好", "캘린더", "abc日本def", "aé", "𐀀", "。", "ᄀ"]])
    case("route_lone", [_has_lone_cjk_run(t) for t in
                        ["你好", "你", "你好你", "a你b", "你a好", "hello", "日本語", "日", "", "a日b本"]])
    case("route_strip", [[t, _strip_cjk_wildcards(t)] for t in
                         ["nimb*", "日本*", "a* b*", "AND foo*", "***", "no star", "a*b",
                          "  spaced*  query* "]])
    case("route_quote", [[t, _quote_fts_tokens(t)] for t in
                         ["hello world", "a OR b", 'say "hi"', "a  b", "x NOT y AND z"]])

    # ── 2. Fresh schema + live sync + delete + update + disable ──
    conn = new_db()
    sync = SyncSim(conn)
    sync.ensure_schema(True)
    case("db_schema_fresh", {
        "tables": [n for n in ("messagesFtsCjk", "messagesFtsCjkSrc") if table_exists(conn, n)],
        "available": sync.available,
        "markers": markers(conn),
    })
    id1 = insert_direct(conn, "user", "캘린더 일정 확인")
    id2 = insert_direct(conn, "user", "hello world")
    id3 = insert_direct(conn, "tool", "tool output 日本語")
    id4 = insert_direct(conn, "assistant", "项目进度更新")
    sync.on_insert(mkrow(id1, "user", "캘린더 일정 확인"))
    sync.on_insert(mkrow(id2, "user", "hello world"))
    sync.on_insert(mkrow(id3, "tool", "tool output 日本語"))
    sync.on_insert(mkrow(id4, "assistant", "项目进度更新"))
    case("db_insert", {
        "index": index_row_ids(conn),
        "search": {
            "cal": search(sync, "캘린더"),
            "proj": search(sync, "项目"),
            "hello": search(sync, "hello"),
            "jp": search(sync, "日本"),
        },
    })
    sync.on_delete(mkrow(id1, "user", "캘린더 일정 확인"))
    case("db_delete", {"index": index_row_ids(conn), "search": search(sync, "캘린더")})
    sync.on_update(mkrow(id2, "user", "hello world"), mkrow(id2, "user", "goodbye world"))
    case("db_update", {
        "index": index_row_ids(conn),
        "hello": search(sync, "hello"),
        "goodbye": search(sync, "goodbye"),
    })
    sync.ensure_schema(False)
    id5 = insert_direct(conn, "user", "goodbye again")
    sync.on_insert(mkrow(id5, "user", "goodbye again"))
    case("db_disabled", {
        "table": table_exists(conn, "messagesFtsCjk"),
        "stale": markers(conn).get("fts_cjk_stale", ""),
        "available": sync.available,
        "search": search(sync, "goodbye"),
    })

    # ── 3. Backfill ──
    conn2 = new_db()
    sync2 = SyncSim(conn2)
    insert_direct(conn2, "user", "서울 날씨", row_id=1)
    insert_direct(conn2, "user", "北京 天气", row_id=2)
    insert_direct(conn2, "assistant", "hello again", row_id=3)
    insert_direct(conn2, "user", "東京 観光", row_id=4)
    insert_direct(conn2, "tool", "tool 日本語", row_id=5)
    sync2.ensure_schema(True)
    st0 = sync2.rebuild_status()
    case("db_backfill_ensure", {
        "available": sync2.available,
        "markers": markers(conn2),
        "status": st0,
        "search_seoul": search(sync2, "서울"),
    })
    id6 = insert_direct(conn2, "user", "부산 여행")
    sync2.on_insert(mkrow(id6, "user", "부산 여행"))
    case("db_backfill_live6", {"index": index_row_ids(conn2)})
    more1 = sync2.rebuild_step(2)
    case("db_backfill_step1", {
        "more": more1,
        "status": sync2.rebuild_status(),
        "index": index_row_ids(conn2),
    })
    more2 = sync2.rebuild_step(2)
    case("db_backfill_step2", {
        "more": more2,
        "status": sync2.rebuild_status(),
        "index": index_row_ids(conn2),
    })
    more3 = sync2.rebuild_step(2)
    case("db_backfill_step3", {
        "more": more3,
        "markers": markers(conn2),
        "available": sync2.available,
        "index": index_row_ids(conn2),
        "search": {
            "seoul": search(sync2, "서울"),
            "tokyo": search(sync2, "東京"),
            "hello": search(sync2, "hello"),
        },
    })

    # ── 4. Id-gate ──
    conn3 = new_db()
    sync3 = SyncSim(conn3)
    conn3.execute(
        "INSERT INTO state_meta (`key`, value) VALUES ('fts_cjk_rebuild_high_water', '10')"
    )
    conn3.execute(
        "INSERT INTO state_meta (`key`, value) VALUES ('fts_cjk_rebuild_progress', '4')"
    )
    conn3.commit()
    case("db_gate", {
        "3": sync3.is_syncable(3),
        "4": sync3.is_syncable(4),
        "5": sync3.is_syncable(5),
        "7": sync3.is_syncable(7),
        "10": sync3.is_syncable(10),
        "11": sync3.is_syncable(11),
    })

    # ── 5. Stale breadcrumb blocks serving ──
    conn4 = new_db()
    sync4 = SyncSim(conn4)
    sync4.ensure_schema(True)
    sid = insert_direct(conn4, "user", "stale test 大阪")
    sync4.on_insert(mkrow(sid, "user", "stale test 大阪"))
    conn4.execute(
        "INSERT INTO state_meta (`key`, value) VALUES ('fts_cjk_stale', '1') "
        "ON CONFLICT(`key`) DO UPDATE SET value = excluded.value"
    )
    conn4.commit()
    sync4.ensure_schema(True)
    sync4.on_insert(mkrow(sid + 1, "user", "never indexed"))
    case("db_stale", {
        "available": sync4.available,
        "stale": markers(conn4).get("fts_cjk_stale", ""),
        "index": index_row_ids(conn4),
        "search": search(sync4, "大阪"),
    })


if __name__ == "__main__":
    main()
