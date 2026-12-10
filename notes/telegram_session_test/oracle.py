#!/usr/bin/env python3
"""Telegram session store oracle — asal Python vs Kotlin.

Asal code seedha import (sources/hermes/repo):
  hermes_state_telegram.SessionTelegramTopicsMixin (REAL mixin — tables,
  migration, enable/disable/bind/list/delete/unlinked)
  hermes_state_common._shape_preview / _sql_preview_raw /
  _sql_session_last_active (REAL — preview/last_active SQL + shaping)

FakeDB harness: mixin ke protocol methods (_execute_write/_read_one/
_read_all/_read_ctx/_rebuild_table/_rich_row) ko sqlite3 par implement
karta hai. `_rich_row` yaha transcribe hai (asal hermes_state.py:532
`_session_row_dict` + hermes_state_portability.py:195 `_rich_row` jaisa;
`_shape_preview` REAL hai) — mixin khud REAL hai, wahi jaancha ja raha hai.

CASE|tag|json lines — compare.py se Kotlin ke saath milti hain.
Ghaadi fixed hai (NOW) taaki timestamps akshar-ba-akshar milen.
Room-column rename map (Kotlin constants vs Python SQL): session_id->
sessionId, display_kind->displayKind, last_activity_at->lastActivityAt,
started_at->startedAt, user_id->userId, profile_name->profileName,
system_prompt_hash->systemPromptHash. `sql_fragments` CASE inhe normalize
karke print karta hai, taaki compare seedha barabar ho.
"""
import contextlib
import json
import os
import sqlite3
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                "..", "..", "..", "sources", "hermes", "repo"))

NOW = 1700000000.0
_orig_time = time.time
time.time = lambda: NOW

import hermes_state_common as C
from hermes_state_telegram import SessionTelegramTopicsMixin

ROOMIFY = [
    ("m.session_id", "m.sessionId"),
    ("m.display_kind", "m.displayKind"),
    ("s.last_activity_at", "s.lastActivityAt"),
    ("s.started_at", "s.startedAt"),
    ("_act_m.session_id", "_act_m.sessionId"),
]


def roomify(sql):
    for a, b in ROOMIFY:
        sql = sql.replace(a, b)
    return sql


def emit(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, ensure_ascii=False, sort_keys=True)))


def _rich_row(row):
    data = dict(row)
    for column in ("system_prompt", "tool_names"):
        rk = "_%s_resolved" % column
        if rk in data:
            resolved = data.pop(rk)
            if column in data:
                data[column] = resolved
    if not (data.get("_reset_from") and data.get("_branched_from")):
        raw = data.get("model_config")
        cfg = None
        if isinstance(raw, str) and raw:
            try:
                cfg = json.loads(raw)
            except (TypeError, ValueError):
                cfg = None
        elif isinstance(raw, dict):
            cfg = raw
        if isinstance(cfg, dict):
            if not data.get("_reset_from"):
                v = cfg.get("_reset_from")
                if isinstance(v, str) and v.strip():
                    data["_reset_from"] = v.strip()
            if not data.get("_branched_from"):
                v = cfg.get("_branched_from")
                if isinstance(v, str) and v.strip():
                    data["_branched_from"] = v.strip()
    s = data
    s["preview"] = C._shape_preview(s.pop("_preview_raw", ""))
    return s


class FakeDB(SessionTelegramTopicsMixin):
    def __init__(self, path):
        self.conn = sqlite3.connect(path)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA foreign_keys=ON")
        self.conn.executescript("""
            CREATE TABLE sessions (
                id TEXT PRIMARY KEY, source TEXT NOT NULL, user_id TEXT,
                profile_name TEXT, title TEXT, system_prompt TEXT,
                system_prompt_hash TEXT, model_config TEXT,
                started_at REAL NOT NULL, ended_at REAL, last_activity_at REAL,
                message_count INTEGER DEFAULT 0, tool_call_count INTEGER DEFAULT 0,
                input_tokens INTEGER DEFAULT 0, output_tokens INTEGER DEFAULT 0,
                metadata_json TEXT DEFAULT '{}'
            );
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY, session_id TEXT NOT NULL, role TEXT NOT NULL,
                content TEXT, display_kind TEXT, timestamp REAL NOT NULL,
                active INTEGER DEFAULT 1, tool_name TEXT, tool_calls TEXT
            );
            CREATE INDEX idx_messages_session ON messages(session_id, timestamp);
            CREATE TABLE system_prompts (
                hash TEXT PRIMARY KEY, prompt TEXT NOT NULL, created_at REAL NOT NULL);
            CREATE TABLE state_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
        """)
        self.conn.commit()

    def _execute_write(self, fn):
        self.conn.execute("BEGIN IMMEDIATE")
        try:
            result = fn(self.conn)
        except BaseException:
            self.conn.execute("ROLLBACK")
            raise
        self.conn.execute("COMMIT")
        return result

    @contextlib.contextmanager
    def _read_ctx(self):
        yield self.conn

    def _read_one(self, sql, params=()):
        return self.conn.execute(sql, params).fetchone()

    def _read_all(self, sql, params=()):
        return self.conn.execute(sql, params).fetchall()

    def _write_sql(self, sql, params=(), *, many=False):
        def _do(conn):
            (conn.executemany if many else conn.execute)(sql, params)
        self._execute_write(_do)

    def _rebuild_table(self, cursor, table, legacy_name, ddl, copy_sql, indexes=()):
        cursor.execute("ALTER TABLE %s RENAME TO %s" % (table, legacy_name))
        cursor.execute(ddl)
        cursor.execute(copy_sql)
        cursor.execute("DROP TABLE %s" % legacy_name)
        for sql in indexes:
            cursor.execute(sql)

    def _rich_row(self, row):
        return _rich_row(row)


def mode_row(db, chat, profile="default"):
    r = db._read_one(
        "SELECT * FROM telegram_dm_topic_mode WHERE profile_name=? AND chat_id=?",
        (profile, chat))
    return dict(r) if r else None


def bindings(db, chat, profile="default"):
    rows = db._read_all(
        "SELECT * FROM telegram_dm_topic_bindings WHERE profile_name=? AND chat_id=? ORDER BY thread_id",
        (profile, chat))
    return [dict(r) for r in rows]


def canon_unlinked(rows):
    out = []
    for r in rows:
        out.append({
            "id": r["id"],
            "preview": r["preview"],
            "last_active": r["last_active"],
            "system_prompt": r.get("system_prompt"),
        })
    return out


def main():
    # -- SQL fragments (roomified, taaki Kotlin constants se barabar milen) --
    emit("sql_preview_raw", roomify(C._sql_preview_raw()))
    emit("sql_last_active", roomify(C._sql_session_last_active("s")))

    # -- normalize profile --
    from hermes_state_telegram import _normalize_telegram_topic_profile_name as norm
    emit("normalize_profile", [norm(x) for x in ("", "  ", None, "work", "  prod  ", "default")])

    # -- shape preview --
    texts = [
        "", "   ", "hello world",
        "x" * 61, "x" * 60,
        "pehli line\ndusri line\rteesri",
        "[IMPORTANT: The user has invoked the \"work\" skill. The full skill content is loaded below.]"
        " body body " * 3 +
        " The user has provided the following instruction alongside the skill invocation: fix the title",
        "[IMPORTANT: The user has invoked the \"work\" skill. The full skill content is loaded below.] body",
        "[/initiate-setup] hello",
        "head part" + "\x1e" + "tail part",
        "a" * 100 + "\x1e" + "b" * 100,
    ]
    emit("shape_preview", [C._shape_preview(t) for t in texts])

    # -- fresh migration + enable/disable/bind/delete --
    db = FakeDB(":memory:")
    db.conn.executescript("""
        INSERT INTO sessions (id, source, user_id, started_at) VALUES
            ('s1', 'telegram', 'u1', 1000), ('s2', 'telegram', 'u1', 1100),
            ('s5', 'telegram', 'u1', 1200);
    """)
    db.conn.commit()
    emit("topic_read_absent_enabled", db.is_telegram_topic_mode_enabled(chat_id="c1", user_id="u1"))
    emit("topic_read_absent_binding", db.get_telegram_topic_binding(chat_id="c1", thread_id="t1"))
    emit("topic_read_absent_list", db.list_telegram_topic_bindings_for_chat(chat_id="c1"))
    emit("topic_read_absent_linked", db.is_telegram_session_linked_to_topic(session_id="s-x"))
    db.disable_telegram_topic_mode(chat_id="c1")  # absent tables = no-op
    emit("disable_absent_ok", True)

    db.enable_telegram_topic_mode(chat_id="c1", user_id="u1",
                                  has_topics_enabled=True, allows_users_to_create_topics=False)
    emit("enable_row", mode_row(db, "c1"))
    emit("is_enabled", db.is_telegram_topic_mode_enabled(chat_id="c1", user_id="u1"))
    emit("is_enabled_wrong_user", db.is_telegram_topic_mode_enabled(chat_id="c1", user_id="u2"))
    emit("is_enabled_wrong_chat", db.is_telegram_topic_mode_enabled(chat_id="c9", user_id="u1"))

    db.bind_telegram_topic(chat_id="c1", thread_id="11", user_id="u1",
                           session_key="k1", session_id="s1")
    db.bind_telegram_topic(chat_id="c1", thread_id="22", user_id="u1",
                           session_key="k2", session_id="s2", managed_mode="manual")
    emit("bindings_after_bind", bindings(db, "c1"))
    emit("get_binding", db.get_telegram_topic_binding(chat_id="c1", thread_id="11"))
    emit("get_binding_by_session", db.get_telegram_topic_binding_by_session(session_id="s2"))
    emit("is_linked_s1", db.is_telegram_session_linked_to_topic(session_id="s1"))
    # rebind same pair = idempotent
    db.bind_telegram_topic(chat_id="c1", thread_id="11", user_id="u1",
                           session_key="k1", session_id="s1")
    emit("rebind_same_ok", bindings(db, "c1"))
    # same session, different topic = ValueError
    try:
        db.bind_telegram_topic(chat_id="c1", thread_id="99", user_id="u1",
                               session_key="k9", session_id="s1")
        emit("bind_conflict", "NO-ERROR")
    except ValueError as e:
        emit("bind_conflict", str(e))

    emit("delete_one", db.delete_telegram_topic_binding(chat_id="c1", thread_id="11"))
    emit("bindings_after_delete_one", bindings(db, "c1"))
    emit("mode_still_enabled", mode_row(db, "c1")["enabled"])
    emit("delete_last", db.delete_telegram_topic_binding(chat_id="c1", thread_id="22"))
    emit("mode_after_last_delete", mode_row(db, "c1"))
    emit("delete_absent", db.delete_telegram_topic_binding(chat_id="c1", thread_id="22"))
    emit("is_linked_after_delete", db.is_telegram_session_linked_to_topic(session_id="s2"))

    # disable with clearBindings=False keeps bindings
    db.enable_telegram_topic_mode(chat_id="c2", user_id="u1")
    db.bind_telegram_topic(chat_id="c2", thread_id="5", user_id="u1",
                           session_key="k5", session_id="s5")
    db.disable_telegram_topic_mode(chat_id="c2", clear_bindings=False)
    emit("disable_keep_bindings", bindings(db, "c2"))
    emit("mode_after_disable", mode_row(db, "c2"))
    db.disable_telegram_topic_mode(chat_id="c2", clear_bindings=True)
    emit("disable_clear_bindings", bindings(db, "c2"))

    # -- pre-v3 migration heal --
    db2 = FakeDB(":memory:")
    db2.conn.executescript("""
        CREATE TABLE telegram_dm_topic_mode (
            chat_id TEXT NOT NULL, user_id TEXT NOT NULL,
            enabled INTEGER NOT NULL DEFAULT 1, activated_at REAL NOT NULL,
            updated_at REAL NOT NULL, has_topics_enabled INTEGER,
            allows_users_to_create_topics INTEGER, capability_checked_at REAL,
            intro_message_id TEXT, pinned_message_id TEXT,
            PRIMARY KEY (chat_id));
        CREATE TABLE telegram_dm_topic_bindings (
            chat_id TEXT NOT NULL, thread_id TEXT NOT NULL, user_id TEXT NOT NULL,
            session_key TEXT NOT NULL, session_id TEXT NOT NULL,
            managed_mode TEXT NOT NULL DEFAULT 'auto', linked_at REAL NOT NULL,
            updated_at REAL NOT NULL, PRIMARY KEY (chat_id, thread_id));
        INSERT INTO sessions (id, source, user_id, started_at) VALUES ('sx', 'telegram', 'u1', 1000);
        INSERT INTO telegram_dm_topic_mode (chat_id, user_id, enabled, activated_at, updated_at)
            VALUES ('old', 'u1', 1, 900, 900);
        INSERT INTO telegram_dm_topic_bindings (chat_id, thread_id, user_id, session_key, session_id, linked_at, updated_at)
            VALUES ('old', '7', 'u1', 'k7', 'sx', 900, 900);
        INSERT INTO telegram_dm_topic_bindings (chat_id, thread_id, user_id, session_key, session_id, linked_at, updated_at)
            VALUES ('old', '8', 'u1', 'k8', 'gone-session', 900, 900);
    """)
    db2.conn.commit()
    # heal via read path (pre-v3 "no such column: profile_name")
    emit("prev3_healed_enabled", db2.is_telegram_topic_mode_enabled(chat_id="old", user_id="u1"))
    emit("prev3_bindings", bindings(db2, "old"))
    emit("prev3_meta", db2._read_one(
        "SELECT value FROM state_meta WHERE key='telegram_dm_topic_schema_version'")["value"])

    # -- unlinked sessions --
    db3 = FakeDB(":memory:")
    db3.conn.executescript("""
        INSERT INTO system_prompts (hash, prompt, created_at) VALUES ('h1', 'Be helpful', 100);
        INSERT INTO sessions (id, source, user_id, profile_name, title, system_prompt_hash, started_at, last_activity_at)
            VALUES
            ('s1', 'telegram', 'u1', 'default', 'one', 'h1', 1000, 1500),
            ('s2', 'telegram', 'u1', 'default', 'two', NULL, 1100, NULL),
            ('s3', 'telegram', 'u1', 'work', 'three', NULL, 1200, NULL),
            ('s4', 'telegram', 'u2', 'default', 'four', NULL, 1300, NULL),
            ('s5', 'telegram', 'u1', 'default', 'five', NULL, 1400, NULL),
            ('s6', 'telegram', 'u1', 'default', 'six', NULL, 1500, NULL),
            ('s7', 'telegram', 'u1', 'default', 'seven', NULL, 1600, NULL),
            ('s8', 'cli', 'u1', 'default', 'eight', NULL, 1700, NULL),
            ('s9', 'telegram', 'u1', NULL, 'nine', NULL, 1800, NULL);
        INSERT INTO messages (session_id, role, content, display_kind, timestamp) VALUES
            ('s1', 'user', 'hello from s1', NULL, 1500),
            ('s1', 'assistant', 'reply', NULL, 1501),
            ('s2', 'user', 'hello from s2', NULL, 1200),
            ('s3', 'user', 'hello from s3', NULL, 1250),
            ('s4', 'user', 'hello from s4', NULL, 1350),
            ('s6', 'user', 'hidden first', 'hidden', 1500),
            ('s6', 'user', 'visible second', NULL, 1550),
            ('s7', 'user', '[CONTEXT SUMMARY]: old summary --- END OF CONTEXT SUMMARY — respond to the message below, not the summary above --- ask about s7', NULL, 1650),
            ('s8', 'user', 'hello from s8', NULL, 1750),
            ('s9', 'user', 'hello from s9 with a very long message that goes past sixty characters for preview truncation', NULL, 1850);
    """)
    db3.conn.commit()
    db3.enable_telegram_topic_mode(chat_id="c1", user_id="u1")
    db3.bind_telegram_topic(chat_id="c1", thread_id="1", user_id="u1",
                            session_key="k2", session_id="s2")
    emit("unlinked_default", canon_unlinked(db3.list_unlinked_telegram_sessions_for_user(
        chat_id="c1", user_id="u1", profile_name="default")))
    emit("unlinked_work_profile", canon_unlinked(db3.list_unlinked_telegram_sessions_for_user(
        chat_id="c1", user_id="u1", profile_name="work")))
    emit("unlinked_limit2", canon_unlinked(db3.list_unlinked_telegram_sessions_for_user(
        chat_id="c1", user_id="u1", profile_name="default", limit=2)))
    # bindings table absent -> fallback (sab unlinked)
    db4 = FakeDB(":memory:")
    db4.conn.executescript("""
        INSERT INTO sessions (id, source, user_id, profile_name, started_at)
            VALUES ('a1', 'telegram', 'u1', 'default', 1000), ('a2', 'telegram', 'u1', 'default', 1100);
        INSERT INTO messages (session_id, role, content, timestamp) VALUES
            ('a1', 'user', 'msg a1', 1000), ('a2', 'user', 'msg a2', 1100);
    """)
    db4.conn.commit()
    emit("unlinked_no_bindings_table", canon_unlinked(db4.list_unlinked_telegram_sessions_for_user(
        chat_id="c1", user_id="u1", profile_name="default")))


if __name__ == "__main__":
    main()
