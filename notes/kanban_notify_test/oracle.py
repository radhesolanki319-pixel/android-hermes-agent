#!/usr/bin/env python3
"""Kanban notify oracle — Python side (asal code).

KanbanNotify.kt ke khilaf asal `kanban_db_notify.py` ko asal sqlite3 par
chalata hai. Har scenario ek fresh in-memory DB par hota hai (count wale
cases me asal files); samay frozen (T) hai — Kotlin side (Main.kt) se
barabar hone chahiye.

Usage: oracle.py — har CASE line stdout par.
"""
import importlib.abc
import importlib.machinery
import json
import os
import sqlite3
import sys
import tempfile
import time
from pathlib import Path


class _StubLoader(importlib.abc.Loader):
    def create_module(self, spec):
        return None

    def exec_module(self, module):
        module.__path__ = []

        def __getattr__(name):
            return type(name, (Exception,), {"__init__": lambda self, *a, **k: None})

        module.__getattr__ = __getattr__


class _StubFinder(importlib.abc.MetaPathFinder):
    def find_spec(self, name, path, target=None):
        if name == "ruamel" or name.startswith("ruamel."):
            return importlib.machinery.ModuleSpec(name, _StubLoader(), is_package=True)
        return None


sys.meta_path.insert(0, _StubFinder())

REPO = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..",
                    "sources", "hermes", "repo")
sys.path.insert(0, os.path.normpath(REPO))

from hermes_cli import kanban_db as kb  # noqa: E402
from hermes_cli import kanban_db_notify as kbn  # noqa: E402

T = 1780000000

_real_time = time.time
time.time = lambda: T


def emit(tag, obj):
    print("CASE|%s|%s" % (tag, json.dumps(obj, ensure_ascii=False, sort_keys=True)))


def fresh_conn():
    conn = sqlite3.connect(":memory:")
    conn.row_factory = sqlite3.Row
    conn.isolation_level = None
    conn.executescript(kb.SCHEMA_SQL)
    return conn


def seed_task(conn, tid, status, created_at=T, completed_at=None):
    conn.execute(
        "INSERT INTO tasks (id, title, status, created_at, completed_at) "
        "VALUES (?,?,?,?,?)", (tid, tid, status, created_at, completed_at),
    )


def seed_event(conn, task_id, kind, payload=None, created_at=T):
    conn.execute(
        "INSERT INTO task_events (task_id, run_id, kind, payload, created_at) "
        "VALUES (?,?,?, ?,?)", (task_id, None, kind, payload, created_at),
    )


def seed_sub(conn, task_id, platform, chat_id, thread_id="", user_id=None,
             user_id_alt=None, chat_type=None, notifier_profile=None,
             delivery_mode=None, delivery_metadata=None, created_at=T,
             last_event_id=0, last_ping_event_id=0):
    conn.execute(
        "INSERT INTO kanban_notify_subs (task_id, platform, chat_id, thread_id, "
        "user_id, user_id_alt, chat_type, notifier_profile, delivery_mode, "
        "delivery_metadata, created_at, last_event_id, last_ping_event_id) "
        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (task_id, platform, chat_id, thread_id, user_id, user_id_alt, chat_type,
         notifier_profile, delivery_mode, delivery_metadata, created_at,
         last_event_id, last_ping_event_id),
    )


def dump(conn):
    tasks = [dict(r) for r in conn.execute(
        "SELECT id, status, created_at, completed_at FROM tasks ORDER BY id")]
    events = [dict(r) for r in conn.execute(
        "SELECT id, task_id, run_id, kind, payload, created_at FROM task_events ORDER BY id")]
    subs = [dict(r) for r in conn.execute(
        "SELECT task_id, platform, chat_id, thread_id, user_id, user_id_alt, "
        "chat_type, notifier_profile, delivery_mode, delivery_metadata, "
        "created_at, last_event_id, last_ping_event_id FROM kanban_notify_subs "
        "ORDER BY task_id, platform, chat_id, thread_id")]
    return {"events": events, "subs": subs, "tasks": tasks}


def sub_to_map(s):
    return dict(s)


def event_to_map(e):
    return {"created_at": e.created_at, "id": e.id, "kind": e.kind,
            "payload": e.payload, "run_id": e.run_id, "task_id": e.task_id}


# ---- Pure: encode ----
encode_cases = [
    ("enc_null", None),
    ("enc_list", [1, 2]),
    ("enc_empty", {}),
    ("enc_simple", {"b": "x", "a": 2}),
    ("enc_none_drop", {"a": None, "b": 1}),
    ("enc_nonscalar", {"a": [1], "b": {"c": 1}, "d": "x"}),
    ("enc_bool", {"a": True, "b": False}),
    ("enc_float", {"a": 2.0, "b": 2.5}),
    ("enc_unicode", {"héllo": "wörld→"}),
    ("enc_intkey", {1: "x", "a": 1}),
]
for tag, inp in encode_cases:
    emit(tag, {"v": kbn._encode_notify_delivery_metadata(inp)})

# ---- Pure: decode ----
decode_cases = [
    ("dec_null", None),
    ("dec_empty", ""),
    ("dec_bad", "not json"),
    ("dec_list", "[1,2]"),
    ("dec_mixed", '{"a": 1, "b": [1], "c": null, "d": "x", "e": true, "f": 2.5}'),
    ("dec_map", {"a": [1], "b": None, "c": "keep"}),
    ("dec_num", "5"),
    ("dec_true", "true"),
]
for tag, inp in decode_cases:
    emit(tag, {"v": kbn._decode_notify_delivery_metadata(inp)})

# ---- Pure: profile filter ----
filter_cases = [
    ("flt_null", None, False),
    ("flt_empty", [], False),
    ("flt_unowned", [], True),
    ("flt_profiles", ["b", "a", "a", " "], False),
    ("flt_both", ["x"], True),
]
for tag, profiles, unowned in filter_cases:
    sql, params = kbn._notify_profile_filter(profiles, include_unowned=unowned)
    emit(tag, {"params": params, "sql": sql})

# ---- Pure: sub key ----
emit("key_null_thread", {"v": list(kbn._sub_key("t", "telegram", "111", None))})
emit("key_thread", {"v": list(kbn._sub_key("t", "telegram", "111", "t1"))})

# ---- A. add new sub ----
conn = fresh_conn()
seed_event(conn, "t1", "created")
seed_event(conn, "t1", "started")
kbn.add_notify_sub(conn, task_id="t1", platform="telegram", chat_id="111")
emit("add_new", dump(conn))
conn.close()

# ---- B. api_server default ----
conn = fresh_conn()
kbn.add_notify_sub(conn, task_id="t1", platform="api_server", chat_id="999")
emit("add_api_server", dump(conn))
conn.close()

# ---- C. invalid mode ----
conn = fresh_conn()
kbn.add_notify_sub(conn, task_id="t1", platform="telegram", chat_id="111",
                   delivery_mode="bogus")
emit("add_invalid_mode", dump(conn))
conn.close()

# ---- D. valid wake ----
conn = fresh_conn()
kbn.add_notify_sub(conn, task_id="t1", platform="telegram", chat_id="111",
                   delivery_mode="wake")
emit("add_wake", dump(conn))
conn.close()

# ---- E. re-add (merge + fill-only + last-write-wins) ----
conn = fresh_conn()
seed_sub(conn, "t1", "telegram", "111", "", user_id="u1", chat_type="dm",
         delivery_mode="notify", delivery_metadata='{"a": 1}',
         created_at=T - 100, last_event_id=5)
kbn.add_notify_sub(
    conn, task_id="t1", platform="telegram", chat_id="111", user_id="u2",
    user_id_alt="alt1", chat_type="group", notifier_profile="p1",
    delivery_mode="wake", delivery_metadata={"b": 2, "a": None})
kbn.add_notify_sub(conn, task_id="t1", platform="telegram", chat_id="111",
                   user_id="u9")
emit("add_readd", dump(conn))
conn.close()

# ---- F. list ----
conn = fresh_conn()
seed_sub(conn, "t1", "telegram", "111", "", notifier_profile="p1", delivery_mode="notify")
seed_sub(conn, "t1", "telegram", "222", "", notifier_profile=None, delivery_mode="notify")
seed_sub(conn, "t2", "discord", "333", "", notifier_profile="p2", delivery_mode="notify")
emit("list_all", {"v": [sub_to_map(s) for s in kbn.list_notify_subs(conn)]})
emit("list_task", {"v": [sub_to_map(s) for s in kbn.list_notify_subs(conn, task_id="t1")]})
emit("list_owned", {"v": [sub_to_map(s) for s in kbn.list_notify_subs(conn, notifier_profiles=["p1"])]})
emit("list_owned_unowned", {"v": [sub_to_map(s) for s in kbn.list_notify_subs(conn, notifier_profiles=["p1"], include_unowned=True)]})
emit("list_empty_profiles", {"v": [sub_to_map(s) for s in kbn.list_notify_subs(conn, notifier_profiles=[])]})
emit("list_empty_unowned", {"v": [sub_to_map(s) for s in kbn.list_notify_subs(conn, notifier_profiles=[], include_unowned=True)]})
conn.close()

# ---- G. count (asal files) ----
with tempfile.TemporaryDirectory() as tmp:
    main_path = Path(tmp) / "main.db"
    c = sqlite3.connect(str(main_path))
    c.executescript(kb.SCHEMA_SQL)
    c.execute("INSERT INTO kanban_notify_subs (task_id, platform, chat_id, thread_id, delivery_mode, created_at, notifier_profile) VALUES ('t1','telegram','111','', 'notify', ?, 'p1')", (T,))
    c.execute("INSERT INTO kanban_notify_subs (task_id, platform, chat_id, thread_id, delivery_mode, created_at, notifier_profile) VALUES ('t1','Telegram','222','', 'notify', ?, NULL)", (T,))
    c.execute("INSERT INTO kanban_notify_subs (task_id, platform, chat_id, thread_id, delivery_mode, created_at, notifier_profile) VALUES ('t2','discord','333','th1', 'notify', ?, 'p2')", (T,))
    c.commit()
    c.close()
    notable_path = Path(tmp) / "notable.db"
    c = sqlite3.connect(str(notable_path))
    c.execute("CREATE TABLE tasks (id TEXT PRIMARY KEY, status TEXT)")
    c.commit()
    c.close()
    dir_path = Path(tmp) / "dir"
    dir_path.mkdir()
    missing_path = Path(tmp) / "missing.db"
    emit("count_missing", {"v": kbn.count_notify_subs(db_path=missing_path)})
    emit("count_notable", {"v": kbn.count_notify_subs(db_path=notable_path)})
    try:
        kbn.count_notify_subs(db_path=dir_path)
        emit("count_dir", {"error": False})
    except Exception:
        emit("count_dir", {"error": True})
    emit("count_all", {"v": kbn.count_notify_subs(db_path=main_path)})
    emit("count_platform", {"v": kbn.count_notify_subs(db_path=main_path, platform="Telegram")})
    emit("count_chat", {"v": kbn.count_notify_subs(db_path=main_path, chat_id="111")})
    emit("count_thread", {"v": kbn.count_notify_subs(db_path=main_path, thread_id="th1")})
    emit("count_owned", {"v": kbn.count_notify_subs(db_path=main_path, notifier_profiles=["p1"])})
    emit("count_owned_unowned", {"v": kbn.count_notify_subs(db_path=main_path, notifier_profiles=["p1"], include_unowned=True)})

# ---- H. remove ----
conn = fresh_conn()
seed_sub(conn, "t1", "telegram", "111", "", delivery_mode="notify")
first = kbn.remove_notify_sub(conn, task_id="t1", platform="telegram", chat_id="111")
second = kbn.remove_notify_sub(conn, task_id="t1", platform="telegram", chat_id="111")
emit("remove", {"db": dump(conn), "first": first, "second": second})
conn.close()

# ---- I. purge ----
def seed_purge_db():
    conn = fresh_conn()
    old = T - 40 * 86400
    recent = T - 86400
    seed_task(conn, "t_done_old", "done", created_at=old)
    seed_event(conn, "t_done_old", "done", created_at=old)
    seed_task(conn, "t_done_recent", "done", created_at=old)
    seed_event(conn, "t_done_recent", "done", created_at=recent)
    seed_task(conn, "t_blocked_old", "blocked", created_at=old, completed_at=old)
    seed_task(conn, "t_todo_old", "todo", created_at=old)
    seed_task(conn, "t_done_noact", "done", created_at=old)
    for tid in ["t_done_old", "t_done_recent", "t_blocked_old", "t_todo_old", "t_done_noact"]:
        seed_sub(conn, tid, "telegram", "111", "", delivery_mode="notify")
    return conn

conn = seed_purge_db()
n = kbn.purge_stale_done_notify_subs(conn, max_age_days=30)
emit("purge", {"db": dump(conn), "n": n})
conn.close()
conn = seed_purge_db()
n0 = kbn.purge_stale_done_notify_subs(conn, max_age_days=0)
emit("purge_disabled", {"db": dump(conn), "n": n0})
conn.close()
conn = seed_purge_db()
nx = kbn.purge_stale_done_notify_subs(conn, max_age_days="x")
emit("purge_bad_days", {"db": dump(conn), "n": nx})
conn.close()

# ---- J. cursor flow ----
conn = fresh_conn()
seed_sub(conn, "t1", "telegram", "111", "", delivery_mode="notify", last_event_id=0)
seed_event(conn, "t1", "created", '{"by": "seed"}')
seed_event(conn, "t1", "started", None)
seed_event(conn, "t1", "done", '{"ok": true}')
c1, evs1 = kbn.unseen_events_for_sub(conn, task_id="t1", platform="telegram", chat_id="111")
emit("unseen_all", {"cursor": c1, "events": [event_to_map(e) for e in evs1]})
c2, evs2 = kbn.unseen_events_for_sub(conn, task_id="t1", platform="telegram", chat_id="111", kinds=["done"])
emit("unseen_kinds", {"cursor": c2, "events": [event_to_map(e) for e in evs2]})
o1, n1, cevs1 = kbn.claim_unseen_events_for_sub(conn, task_id="t1", platform="telegram", chat_id="111")
emit("claim1", {"cursor": kbn._notify_cursor(conn, "t1", "telegram", "111", None), "events": [event_to_map(e) for e in cevs1], "new": n1, "old": o1})
o2, n2, cevs2 = kbn.claim_unseen_events_for_sub(conn, task_id="t1", platform="telegram", chat_id="111")
emit("claim2", {"events": [event_to_map(e) for e in cevs2], "new": n2, "old": o2})
rewound = kbn.rewind_notify_cursor(conn, task_id="t1", platform="telegram", chat_id="111", claimed_cursor=3, old_cursor=0)
rewound_again = kbn.rewind_notify_cursor(conn, task_id="t1", platform="telegram", chat_id="111", claimed_cursor=3, old_cursor=0)
kbn.advance_notify_cursor(conn, task_id="t1", platform="telegram", chat_id="111", new_cursor=2)
c3, evs3 = kbn.unseen_events_for_sub(conn, task_id="t1", platform="telegram", chat_id="111")
emit("unseen_after_advance", {"cursor": c3, "events": [event_to_map(e) for e in evs3]})
kbn.record_notify_ping(conn, task_id="t1", platform="telegram", chat_id="111", event_id=2)
kbn.record_notify_ping(conn, task_id="t1", platform="telegram", chat_id="111", event_id=1)
ping_after = conn.execute(
    "SELECT last_ping_event_id FROM kanban_notify_subs WHERE task_id='t1'").fetchone()[0]
emit("ping_rewind", {"cursor": kbn._notify_cursor(conn, "t1", "telegram", "111", None), "db": dump(conn), "ping": ping_after, "rewound": rewound, "rewound_again": rewound_again})
c9, evs9 = kbn.unseen_events_for_sub(conn, task_id="t_missing", platform="telegram", chat_id="111")
emit("unseen_missing_sub", {"cursor": c9, "events": [event_to_map(e) for e in evs9]})
o9, n9, cevs9 = kbn.claim_unseen_events_for_sub(conn, task_id="t_missing", platform="telegram", chat_id="111")
emit("claim_missing_sub", {"events": [event_to_map(e) for e in cevs9], "new": n9, "old": o9})
conn.close()
print("py_done", file=sys.stderr)
