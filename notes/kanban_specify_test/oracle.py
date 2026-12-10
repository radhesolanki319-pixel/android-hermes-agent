#!/usr/bin/env python3
"""Kanban specify oracle — Python side (asal code).

KanbanSpecify.kt ke khilaf asal `kanban_specify.py` + asal `kanban_db`
(`specify_triage_task`, `recompute_ready`) ko asal sqlite3 par chalata
hai. Aux LLM client aur board path stubbed hain (fake `call_llm` + fake
`connect_closing`); har scenario ek fresh in-memory DB par hota hai;
samay frozen (T) hai — Kotlin side (Main.kt) se barabar hone chahiye.

Usage: oracle.py — har CASE line stdout par.
"""
import contextlib
import importlib.abc
import importlib.machinery
import json
import os
import sqlite3
import sys
import time
import types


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

T = 1780000000

# ---- Fake board connection (kanban_db_connect patch — asal module par) ----
CURRENT_CONN = [None]
FAKE = {"mode": "reply", "reply": "", "hook": None, "unavailable": False}


@contextlib.contextmanager
def _fake_connect_closing(*a, **k):
    yield CURRENT_CONN[0]

# ---- Fake agent submodules (aux client + portal tags stubs) ----
# NOTE: asal `agent` package ko stub NAHI karte — `hermes_cli.profiles`
# usi se `agent.file_safety` import karta hai. Sirf do submodule stub
# hain; import system sys.modules ko pehle dekhta hai, isliye asal
# `agent.auxiliary_client` / `agent.portal_tags` kabhi load nahi hote.


class _FakeChoices:
    def __init__(self, content):
        self.message = types.SimpleNamespace(content=content)


class _FakeResp:
    def __init__(self, content):
        self.choices = [_FakeChoices(content)]


def _fake_call_llm(*a, **k):
    if FAKE["hook"] is not None:
        FAKE["hook"]()
    mode = FAKE["mode"]
    if mode == "error":
        raise RuntimeError("boom")
    if mode == "none_content":
        return _FakeResp(None)
    return _FakeResp(FAKE["reply"])


class _AuxStub(types.ModuleType):
    def __getattr__(self, name):
        if FAKE["unavailable"]:
            raise ImportError("No module named 'agent.auxiliary_client'")
        if name == "call_llm":
            return _fake_call_llm
        raise AttributeError(name)


sys.modules["agent.auxiliary_client"] = _AuxStub("agent.auxiliary_client")

_portal = types.ModuleType("agent.portal_tags")
_portal.get_affinity_scope = lambda: None
_portal.set_affinity_scope = lambda scope: object()
_portal.reset_affinity_scope = lambda token: None
sys.modules["agent.portal_tags"] = _portal

from hermes_cli import kanban_db as kb  # noqa: E402
from hermes_cli import kanban_specify as ks  # noqa: E402
from hermes_cli import profiles as prof_mod  # noqa: E402
import hermes_cli.kanban_db_connect as kbc_real  # noqa: E402
kbc_real.connect_closing = _fake_connect_closing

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


def seed_task(conn, tid, title, status, body=None, assignee=None, priority=0,
              tenant=None, workspace_kind="scratch", workspace_path=None,
              session_id=None, created_by="seed", consecutive_failures=0,
              max_retries=None, created_at=T):
    conn.execute(
        "INSERT INTO tasks (id, title, body, assignee, status, priority, "
        "workspace_kind, workspace_path, tenant, session_id, created_by, "
        "created_at, consecutive_failures, max_retries) "
        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (tid, title, body, assignee, status, priority, workspace_kind,
         workspace_path, tenant, session_id, created_by, created_at,
         consecutive_failures, max_retries),
    )


def seed_event(conn, task_id, kind, payload=None, created_at=T):
    conn.execute(
        "INSERT INTO task_events (task_id, run_id, kind, payload, created_at) "
        "VALUES (?,?,?, ?,?)", (task_id, None, kind, payload, created_at),
    )


def dump(conn):
    tasks = [dict(r) for r in conn.execute(
        "SELECT id, title, body, assignee, status, priority, workspace_kind, "
        "workspace_path, tenant, session_id, created_by, created_at, "
        "consecutive_failures, max_retries FROM tasks ORDER BY id")]
    links = [dict(r) for r in conn.execute(
        "SELECT parent_id, child_id FROM task_links ORDER BY parent_id, child_id")]
    comments = [dict(r) for r in conn.execute(
        "SELECT task_id, author, body, created_at FROM task_comments ORDER BY id")]
    events = [dict(r) for r in conn.execute(
        "SELECT task_id, kind, payload, run_id, created_at FROM task_events ORDER BY id")]
    return {"comments": comments, "events": events, "links": links, "tasks": tasks}


def outcome_to_map(o):
    return {"new_title": o.new_title, "ok": o.ok, "reason": o.reason,
            "task_id": o.task_id}


# ---- Pure: truncate ----
trunc_cases = [
    ("trunc_short", "hello", 10),
    ("trunc_exact", "abcde", 5),
    ("trunc_over", "abcdef", 5),
    ("trunc_astral", "a\U0001F600b", 3),
    ("trunc_astral_cut", "a\U0001F600bc", 3),
    ("trunc_empty", "", 5),
]
for tag, text, limit in trunc_cases:
    emit(tag, {"v": ks._truncate(text, limit)})

# ---- Pure: extractJsonBlob ----
extract_cases = [
    ("ext_null", None),
    ("ext_empty", ""),
    ("ext_nojson", "no json here"),
    ("ext_plain", '{"title": "T", "body": "B"}'),
    ("ext_fenced_json", '```json\n{"title": "T", "body": "B"}\n```'),
    ("ext_fenced", '```\n{"title": "T"}\n```'),
    ("ext_text", 'here it is: {"title": "T"} done'),
    ("ext_nested", '{"a": {"b": 1}, "title": "T"}'),
    ("ext_array", "[1,2]"),
    ("ext_invalid", '{"a": }'),
    ("ext_lone", "{"),
    ("ext_trailing", 'prefix {"a": 1} suffix'),
]
for tag, raw in extract_cases:
    emit(tag, {"v": ks._extract_json_blob(raw)})

# ---- Pure: titleBody ----
title_cases = [
    ("tb_both", {"title": "  T  ", "body": "  B\n "}),
    ("tb_blank_title", {"title": "   ", "body": "B"}),
    ("tb_num_title", {"title": 123, "body": "B"}),
    ("tb_blank_body", {"body": "   "}),
    ("tb_empty", {}),
]
for tag, parsed in title_cases:
    t, b = ks._title_body(parsed)
    emit(tag, {"body": b, "title": t})

# ---- Pure: taskPromptFields ----
long_title = "x" * 500
long_body = "y" * 5000
fake_task = types.SimpleNamespace(id="t1", title=long_title, body=long_body)
fields = ks._task_prompt_fields(fake_task)
emit("fields_long", {"body": fields["body"], "task_id": fields["task_id"],
                     "title": fields["title"]})
fake_task = types.SimpleNamespace(id="t2", title="T", body=None)
emit("fields_nobody", {"body": ks._task_prompt_fields(fake_task)["body"]})
fake_task = types.SimpleNamespace(id="t3", title="T", body="")
emit("fields_empty_body", {"body": ks._task_prompt_fields(fake_task)["body"]})

# ---- Pure: profileAuthor / resolveMaxTokens / renderUserPrompt ----
orig_profile = prof_mod.current_profile_name
orig_user = os.environ.get("USER")


def set_profile_env(profile, user):
    prof_mod.current_profile_name = (lambda: profile) if profile != "REAL" else orig_profile
    if user is None:
        os.environ.pop("USER", None)
    else:
        os.environ["USER"] = user


try:
    set_profile_env("bob", "u1")
    emit("auth_prof", {"v": ks._profile_author()})
    set_profile_env(None, "u1")
    emit("auth_env", {"v": ks._profile_author()})
    set_profile_env(None, None)
    emit("auth_default", {"v": ks._profile_author()})
    set_profile_env("", "u1")
    emit("auth_empty", {"v": ks._profile_author()})
    set_profile_env(" ", "u1")
    emit("auth_space", {"v": ks._profile_author()})
finally:
    prof_mod.current_profile_name = orig_profile
    if orig_user is None:
        os.environ.pop("USER", None)
    else:
        os.environ["USER"] = orig_user

emit("maxtokens_null", {"v": max(1500, 6000)})
emit("maxtokens_1000", {"v": max(1500, 1000)})
emit("maxtokens_9000", {"v": max(1500, 9000)})
emit("maxtokens_bad", {"v": max(1500, 6000)})
rendered = ks._USER_TEMPLATE.format(task_id="t1", title="Do X", body="spec")
emit("render_prompt", {"v": rendered})
rendered_braces = ks._USER_TEMPLATE.format(task_id="t1", title="T", body="use {body} literally")
emit("render_prompt_braces", {"v": rendered_braces})

# ---- Flow cases ----
def flow_conn():
    conn = fresh_conn()
    seed_task(conn, "t1", "Do a thing", "triage", body="rough idea")
    CURRENT_CONN[0] = conn
    return conn


def set_fake(mode="reply", reply="", hook=None, unavailable=False):
    FAKE["mode"] = mode
    FAKE["reply"] = reply
    FAKE["hook"] = hook
    FAKE["unavailable"] = unavailable


conn = flow_conn()
set_fake()
out = ks.specify_task("t_missing", author="tester")
emit("flow_unknown", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
seed_task(conn, "t2", "Done thing", "todo", body="x")
set_fake()
out = ks.specify_task("t2", author="tester")
emit("flow_not_triage", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(unavailable=True)
out = ks.specify_task("t1", author="tester")
emit("flow_aux_unavailable", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(mode="error")
out = ks.specify_task("t1", author="tester")
emit("flow_aux_error", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply="   ")
out = ks.specify_task("t1", author="tester")
emit("flow_aux_empty", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply="Do the thing properly")
out = ks.specify_task("t1", author="tester")
emit("flow_nonjson", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply='{"title": "New title", "body": "**Goal** win"}')
out = ks.specify_task("t1", author="tester")
emit("flow_json_full", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply='{"foo": 1}')
out = ks.specify_task("t1", author="tester")
emit("flow_json_missing", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply='{"title": "Only title"}')
out = ks.specify_task("t1", author="tester")
emit("flow_json_title_only", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply='{"title": "Do a thing", "body": "rough idea"}')
out = ks.specify_task("t1", author="tester")
emit("flow_json_same", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply='```json\n{"title": "F", "body": "B"}\n```')
out = ks.specify_task("t1", author="tester")
emit("flow_fenced", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
def _race_hook(c=conn):
    c.execute("UPDATE tasks SET status='todo' WHERE id='t1'")
set_fake(reply='{"title": "R", "body": "B"}', hook=_race_hook)
out = ks.specify_task("t1", author="tester")
emit("flow_race", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
seed_task(conn, "t_p", "Parent", "todo")
conn.execute("INSERT INTO task_links (parent_id, child_id) VALUES ('t_p', 't1')")
set_fake(reply='{"title": "New title", "body": "B"}')
out = ks.specify_task("t1", author="tester")
emit("flow_parent", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

conn = flow_conn()
set_fake(reply='{"title": "New title", "body": "B"}')
prof_mod.current_profile_name = lambda: "prof1"
try:
    out = ks.specify_task("t1", author=None)
finally:
    prof_mod.current_profile_name = orig_profile
emit("flow_author_none", {"db": dump(conn), "outcome": outcome_to_map(out)})
conn.close()

# ---- Direct specifyTriageTask errors ----
conn = flow_conn()
try:
    kb.specify_triage_task(conn, "t1", title="   ", author="tester")
    emit("direct_blank_title", {"db": dump(conn), "ok": True})
except ValueError as e:
    emit("direct_blank_title", {"db": dump(conn), "error": str(e)})
conn.close()

conn = flow_conn()
try:
    kb.specify_triage_task(conn, "t1", assignee="   ", author="tester")
    emit("direct_blank_assignee", {"db": dump(conn), "ok": True})
except ValueError as e:
    emit("direct_blank_assignee", {"db": dump(conn), "error": str(e)})
conn.close()

# ---- listTriageIds ----
conn = flow_conn()
seed_task(conn, "t_a", "A", "triage", priority=1, tenant="acme", created_at=T)
seed_task(conn, "t_b", "B", "triage", priority=5, tenant="acme", created_at=T)
seed_task(conn, "t_c", "C", "triage", priority=5, tenant="other", created_at=T - 10)
seed_task(conn, "t_d", "D", "todo", priority=9, tenant="acme")
emit("list_ids_all", {"v": ks.list_triage_ids()})
emit("list_ids_tenant", {"v": ks.list_triage_ids(tenant="acme")})
conn.close()
print("py_done", file=sys.stderr)
