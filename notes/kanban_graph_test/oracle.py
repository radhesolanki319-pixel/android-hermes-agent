#!/usr/bin/env python3
"""Kanban graph oracle — Python side (asal code).

KanbanGraph.kt / KanbanOutput.kt ke khilaf asal `kanban_db_graph.py` +
`kanban_db.recompute_ready` ko asal sqlite3 par chalata hai. Har scenario
ek fresh in-memory DB par hota hai; samay frozen (T) aur ids deterministic
(t_00000001...) hain — Kotlin side (Main.kt) se barabar hone chahiye.

Usage: oracle.py — har CASE line stdout par.
"""
import importlib.abc
import importlib.machinery
import json
import os
import sqlite3
import sys
import time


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
from hermes_cli import kanban_db_graph as kbg  # noqa: E402

T = 1780000000
_counter = [0]


def _fake_new_id():
    _counter[0] += 1
    return "t_%08x" % _counter[0]


kb._new_task_id = _fake_new_id
_real_time = time.time
time.time = lambda: T


def emit(tag, obj):
    print("CASE|%s|%s" % (tag, json.dumps(obj, ensure_ascii=False, sort_keys=True)))


def fresh_conn():
    conn = sqlite3.connect(":memory:")
    conn.row_factory = sqlite3.Row
    # Autocommit: seed INSERTs khula txn na chhodein, warna asal write_txn
    # "already inside a transaction" keh kar mana kar dega (Python sqlite3
    # default implicit txn khula rehta hai jab tak commit() na ho).
    conn.isolation_level = None
    conn.executescript(kb.SCHEMA_SQL)
    return conn


def seed_task(conn, tid, title, status, tenant=None, workspace_kind="scratch",
              workspace_path=None, session_id=None, assignee=None,
              consecutive_failures=0, max_retries=None, created_by="seed", body=None):
    conn.execute(
        "INSERT INTO tasks (id, title, body, assignee, status, workspace_kind, "
        "workspace_path, tenant, session_id, created_by, created_at, "
        "consecutive_failures, max_retries) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (tid, title, body, assignee, status, workspace_kind, workspace_path,
         tenant, session_id, created_by, T, consecutive_failures, max_retries),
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
        "SELECT id, title, body, assignee, status, workspace_kind, workspace_path, "
        "tenant, session_id, created_by, created_at, consecutive_failures, "
        "max_retries FROM tasks ORDER BY id")]
    links = [dict(r) for r in conn.execute(
        "SELECT parent_id, child_id FROM task_links ORDER BY parent_id, child_id")]
    comments = [dict(r) for r in conn.execute(
        "SELECT task_id, author, body, created_at FROM task_comments ORDER BY id")]
    events = [dict(r) for r in conn.execute(
        "SELECT task_id, kind, payload, run_id, created_at FROM task_events ORDER BY id")]
    subs = [dict(r) for r in conn.execute(
        "SELECT task_id, platform, chat_id, thread_id, user_id, user_id_alt, "
        "chat_type, notifier_profile, delivery_mode, delivery_metadata, "
        "created_at, last_event_id, last_ping_event_id FROM kanban_notify_subs "
        "ORDER BY task_id, platform, chat_id, thread_id")]
    return {"comments": comments, "events": events, "links": links,
            "subs": subs, "tasks": tasks}


def reset_ids():
    _counter[0] = 0


# ---- Pure cases ----
try:
    kbg._validate_children_graph([{"title": "A"}, {"title": "B", "parents": [0]}])
    emit("pure_validate_ok", {"ok": True})
except ValueError as e:
    emit("pure_validate_ok", {"error": str(e)})

validate_cases = [
    ("pure_validate_not_dict", [{"title": 5}]),
    ("pure_validate_no_title", [{"body": "x"}]),
    ("pure_validate_blank_title", [{"title": "   "}]),
    ("pure_validate_parents_not_list", [{"title": "A", "parents": "0"}]),
    ("pure_validate_parent_oob", [{"title": "A"}, {"title": "B", "parents": [2]}]),
    ("pure_validate_parent_negative", [{"title": "A", "parents": [-1]}]),
    ("pure_validate_self_parent", [{"title": "A", "parents": [0]}]),
    ("pure_validate_cycle", [{"title": "A", "parents": [1]}, {"title": "B", "parents": [0]}]),
    ("pure_validate_cycle3", [{"title": "A", "parents": [2]}, {"title": "B"},
                              {"title": "C", "parents": [0]}]),
]
for tag, children in validate_cases:
    try:
        kbg._validate_children_graph(children)
        emit(tag, {"ok": True})
    except ValueError as e:
        emit(tag, {"error": str(e)})

canon_cases = [
    ("pure_canon_null", None),
    ("pure_canon_alice", "Alice"),
    ("pure_canon_default", "  DEFAULT "),
    ("pure_canon_mixed", "Hermes-Worker_2"),
    ("pure_canon_empty", ""),
    ("pure_canon_blank", "   "),
]
for tag, inp in canon_cases:
    try:
        emit(tag, {"v": kb._canonical_assignee(inp)})
    except ValueError as e:
        emit(tag, {"error": str(e)})

emit("pure_json_nested", {"v": json.dumps(
    {"a": [1, "x\ny", True, None], "b": "héllo→", "c": {"d": 2.5}},
    ensure_ascii=False)})
emit("pure_json_or_null", {
    "null": kb._json_or_null(None),
    "empty_map": kb._json_or_null({}),
    "empty_list": kb._json_or_null([]),
    "empty_str": kb._json_or_null(""),
    "zero": kb._json_or_null(0),
    "false": kb._json_or_null(False),
    "dict": kb._json_or_null({"a": 1}),
    "list": kb._json_or_null([1, "x"]),
})

# ---- initialTaskState ----
conn = fresh_conn()
seed_task(conn, "t_p1", "P1", "done", tenant="acme")
seed_task(conn, "t_p2", "P2", "todo", tenant=None)
seed_task(conn, "t_p3", "P3", "done", tenant="other")
init_cases = [
    ("init_blocked", [], "blocked", False, None),
    ("init_triage", [], "x", True, None),
    ("init_ready_noparents", [], "x", False, None),
    ("init_ready_alldone", ["t_p1", "t_p3"], "x", False, None),
    ("init_todo_parent", ["t_p1", "t_p2"], "x", False, None),
    ("init_tenant_explicit", ["t_p1"], "x", False, "mine"),
    ("init_tenant_second", ["t_p2", "t_p3"], "x", False, None),
]
for tag, parents, initial, triage, tenant in init_cases:
    try:
        st, tn = kbg.initial_task_state(conn, tuple(parents), initial, triage, tenant)
        emit(tag, {"status": st, "tenant": tn})
    except ValueError as e:
        emit(tag, {"error": str(e)})
try:
    kbg.initial_task_state(conn, ("t_nope", "t_p1", "t_missing"), "x", False, None)
    emit("init_missing", {"ok": True})
except ValueError as e:
    emit("init_missing", {"error": str(e)})
conn.close()

# ---- inheritCreatorOrigin ----
conn = fresh_conn()
seed_task(conn, "t_root", "Root", "todo", session_id="s1")
seed_task(conn, "t_kid", "Kid", "todo", session_id=None)
seed_task(conn, "t_kid2", "Kid2", "todo", session_id="keep")
seed_sub(conn, "t_root", "telegram", "111", "t1", user_id="u1",
         chat_type=None, delivery_mode="notify")
seed_sub(conn, "t_root", "telegram", "111", "t2", user_id="u1",
         chat_type="dm", delivery_mode="notify")
seed_event(conn, "t_kid", "created", '{"by": "seed"}')
seed_sub(conn, "t_kid", "telegram", "111", "t1", user_id="other",
         chat_type="group", delivery_mode="dm")
kbg.inherit_creator_origin(conn, "t_kid", "t_root", created_at=T)
kbg.inherit_creator_origin(conn, "t_kid2", "t_root", created_at=T)
kbg.inherit_creator_origin(conn, "t_kid", None, created_at=T)
kbg.inherit_creator_origin(conn, "t_kid", "", created_at=T)
seed_task(conn, "t_other", "Other", "todo")
seed_sub(conn, "t_other", "discord", "222", "", user_id="u2", delivery_mode="notify")
kb._inherit_notify_subs(conn, "t_kid", ["t_root", "t_root", "t_other"], created_at=T)
emit("inherit_origin", dump(conn))
conn.close()

# ---- decompose happy (auto-promote on) ----
conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage", tenant="acme", workspace_kind="dir",
          workspace_path="/w", session_id="s1")
seed_sub(conn, "t_root", "telegram", "111", "", user_id="u1",
         chat_type=None, delivery_mode="notify")
ids = kbg.decompose_triage_task(
    conn, "t_root", root_assignee="Op",
    children=[{"title": "  Child A  ", "body": "do A"},
              {"title": "Child B", "parents": [0], "workspace_kind": "worktree"}],
    author="op", auto_promote=True)
emit("decompose_happy", {"ids": ids, "db": dump(conn)})
conn.close()

# ---- decompose no-promote ----
conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage", tenant="acme")
ids = kbg.decompose_triage_task(
    conn, "t_root", root_assignee=None,
    children=[{"title": "A"}], author=None, auto_promote=False)
emit("decompose_no_promote", {"ids": ids, "db": dump(conn)})
conn.close()

# ---- decompose guards ----
conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "todo")
ids = kbg.decompose_triage_task(conn, "t_root", root_assignee=None,
                                children=[{"title": "A"}])
emit("decompose_not_triage", {"ids": ids, "db": dump(conn)})
conn.close()

conn = fresh_conn()
reset_ids()
ids = kbg.decompose_triage_task(conn, "t_missing", root_assignee=None,
                                children=[{"title": "A"}])
emit("decompose_missing_root", {"ids": ids, "db": dump(conn)})
conn.close()

conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage")
seed_event(conn, "t_root", "decomposed", '{"child_ids": []}')
ids = kbg.decompose_triage_task(conn, "t_root", root_assignee=None,
                                children=[{"title": "A"}])
emit("decompose_already", {"ids": ids, "db": dump(conn)})
conn.close()

conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage")
try:
    kbg.decompose_triage_task(
        conn, "t_root", root_assignee=None,
        children=[{"title": "A"}, {"title": "   "}])
    emit("decompose_bad_child", {"ok": True, "db": dump(conn)})
except ValueError as e:
    emit("decompose_bad_child", {"error": str(e), "db": dump(conn)})
conn.close()

conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage")
try:
    kbg.decompose_triage_task(
        conn, "t_root", root_assignee=None,
        children=[{"title": "A", "parents": [1]}, {"title": "B", "parents": [0]}])
    emit("decompose_cycle", {"ok": True, "db": dump(conn)})
except ValueError as e:
    emit("decompose_cycle", {"error": str(e), "db": dump(conn)})
conn.close()

conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage", workspace_kind="worktree",
          workspace_path="/r/wt")
ids = kbg.decompose_triage_task(
    conn, "t_root", root_assignee=None,
    children=[{"title": "W1"},
              {"title": "W2", "workspace_kind": "dir"},
              {"title": "W3", "workspace_kind": "dir", "workspace_path": "/x"},
              {"title": "W4", "workspace_kind": "scratch", "workspace_path": "/y"}])
emit("decompose_workspace", {"ids": ids, "db": dump(conn)})
conn.close()

conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage", assignee="old-one")
ids = kbg.decompose_triage_task(
    conn, "t_root", root_assignee=None,
    children=[{"title": "A"}], author="  ", auto_promote=False)
emit("decompose_no_assignee_blank_author", {"ids": ids, "db": dump(conn)})
conn.close()

conn = fresh_conn()
reset_ids()
seed_task(conn, "t_root", "Root", "triage")
ids = kbg.decompose_triage_task(conn, "t_root", root_assignee=None, children=[])
emit("decompose_empty_children", {"ids": ids, "db": dump(conn)})
conn.close()

# ---- recomputeReady matrix ----
conn = fresh_conn()
seed_task(conn, "t_done", "Done", "done")
seed_task(conn, "t_arch", "Arch", "archived")
seed_task(conn, "t1", "T1", "todo")
seed_task(conn, "t2", "T2", "todo")
kb._link(conn, "t_done", "t2")
seed_task(conn, "t3", "T3", "todo")
seed_task(conn, "t_open", "Open", "todo")
kb._link(conn, "t_open", "t3")
seed_task(conn, "t4", "T4", "blocked")
kb._link(conn, "t_done", "t4")
seed_task(conn, "t5", "T5", "blocked")
kb._link(conn, "t_done", "t5")
seed_event(conn, "t5", "blocked", None)
seed_task(conn, "t6", "T6", "blocked")
kb._link(conn, "t_done", "t6")
seed_event(conn, "t6", "unblocked", None)
seed_event(conn, "t6", "gave_up", '{"sticky": true}')
seed_task(conn, "t7", "T7", "blocked")
kb._link(conn, "t_done", "t7")
seed_event(conn, "t7", "gave_up", '{"sticky": false}')
seed_task(conn, "t8", "T8", "blocked", consecutive_failures=2)
kb._link(conn, "t_done", "t8")
seed_task(conn, "t9", "T9", "blocked", consecutive_failures=1, max_retries=1)
kb._link(conn, "t_done", "t9")
seed_task(conn, "t10", "T10", "todo")
kb._link(conn, "t_done", "t10")
seed_event(conn, "t10", "changes_requested", '{"resume_status": "review"}')
seed_task(conn, "t11", "T11", "todo")
kb._link(conn, "t_arch", "t11")
seed_task(conn, "t12", "T12", "blocked")
kb._link(conn, "t_done", "t12")
seed_event(conn, "t12", "blocked", None)
seed_event(conn, "t12", "unblocked", None)
seed_task(conn, "t13", "T13", "todo")
kb._link(conn, "t_arch", "t13")
kb._link(conn, "t_done", "t13")
n = kb.recompute_ready(conn)
emit("recompute_matrix", {"promoted": n, "db": dump(conn)})
conn.close()

# ---- recompute with explicit limit ----
conn = fresh_conn()
seed_task(conn, "t_done", "Done", "done")
seed_task(conn, "t8", "T8", "blocked", consecutive_failures=2)
kb._link(conn, "t_done", "t8")
seed_task(conn, "t9", "T9", "blocked", consecutive_failures=4, max_retries=3)
kb._link(conn, "t_done", "t9")
n = kb.recompute_ready(conn, failure_limit=5)
emit("recompute_limit5", {"promoted": n, "db": dump(conn)})
conn.close()

# ---- hasStickyBlock / resumeStatus direct ----
conn = fresh_conn()
seed_task(conn, "t_a", "A", "blocked")
seed_event(conn, "t_a", "gave_up", '{"sticky": 1}')
seed_task(conn, "t_b", "B", "blocked")
seed_event(conn, "t_b", "gave_up", "not-json")
seed_task(conn, "t_c", "C", "blocked")
seed_event(conn, "t_c", "unblocked", None)
seed_event(conn, "t_c", "gave_up", '{"sticky": true}')
seed_event(conn, "t_c", "unblocked", None)
seed_task(conn, "t_d", "D", "todo")
seed_event(conn, "t_d", "status", '{"retry_status": "review"}')
seed_event(conn, "t_d", "blocked", '{"source_status": "done"}')
emit("sticky_resume", {
    "a": kb._has_sticky_block(conn, "t_a"),
    "b": kb._has_sticky_block(conn, "t_b"),
    "c": kb._has_sticky_block(conn, "t_c"),
    "d": kb._resume_status_from_events(conn, "t_d"),
    "none": kb._resume_status_from_events(conn, "t_missing"),
})
conn.close()
print("py_done", file=sys.stderr)
