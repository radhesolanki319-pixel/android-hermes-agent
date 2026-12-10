#!/usr/bin/env python3
"""Kanban board system oracle — Python side (asal code).

Usage: oracle.py <rootSelf> <rootOther> <fs|interop>
- fs: pure cases + filesystem cases apne root par (HERMES_KANBAN_HOME=rootSelf).
- interop: doosre root ki "t-board" padh kar CASE emit karta hai.

NOTE: `ruamel.yaml` is VM par nahi hai — kanban import chain use
`utils -> hermes_yaml` se kheenchta hai. Yaha sirf stub hai (kanban
rasta YAML ko kabhi call nahi karta); asal code ko haath nahi lagaya.
"""
import hashlib
import importlib.abc
import importlib.machinery
import json
import os
import sqlite3
import sys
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

from hermes_cli import kanban_db as kb  # noqa: E402
from hermes_cli import kanban_db_boards as kbb  # noqa: E402
from hermes_cli import kanban_output as ko  # noqa: E402
from hermes_cli import kanban_workflow as kw  # noqa: E402

ROOT_SELF = sys.argv[1]
ROOT_OTHER = sys.argv[2]
PHASE = sys.argv[3] if len(sys.argv) > 3 else "fs"
os.environ["HERMES_KANBAN_HOME"] = ROOT_SELF


def norm(s):
    # Sirf root paths normalize hote hain. created_at / archive-ts
    # value-level sanitize hote hain (meta_out) — regex se "kb-001"
    # jaise fixed values bhi kat jate the.
    return s.replace(ROOT_SELF, "$ROOT").replace(ROOT_OTHER, "$ROOT")


def meta_out(meta):
    """Board metadata CASE ke liye: created_at (wall-clock) -> "<ts>"."""
    m = dict(meta)
    if isinstance(m.get("created_at"), int):
        m["created_at"] = "<ts>"
    return m


def archive_out(result):
    """remove_board result ke liye: archive new_path ka trailing ts -> "<ts>"."""
    import re
    m = dict(result)
    if isinstance(m.get("new_path"), str):
        m["new_path"] = re.sub(r"-\d+$", "-<ts>", m["new_path"])
    return m


def emit(tag, obj):
    print("CASE|%s|%s" % (tag, norm(json.dumps(obj, ensure_ascii=False, sort_keys=True))))


def emit_raw(tag, text):
    print("CASE|%s|%s" % (tag, norm(text)))


def err(e):
    return {"error": str(e)}


def task_dict(t):
    return {
        "id": t.id, "title": t.title, "body": t.body, "assignee": t.assignee,
        "status": t.status, "priority": t.priority, "created_by": t.created_by,
        "created_at": t.created_at, "started_at": t.started_at,
        "completed_at": t.completed_at, "workspace_kind": t.workspace_kind,
        "workspace_path": t.workspace_path, "claim_lock": t.claim_lock,
        "claim_expires": t.claim_expires, "tenant": t.tenant,
        "branch_name": t.branch_name, "project_id": t.project_id,
        "result": t.result, "idempotency_key": t.idempotency_key,
        "consecutive_failures": t.consecutive_failures, "worker_pid": t.worker_pid,
        "last_failure_error": t.last_failure_error,
        "max_runtime_seconds": t.max_runtime_seconds,
        "last_heartbeat_at": t.last_heartbeat_at,
        "current_run_id": t.current_run_id,
        "workflow_template_id": t.workflow_template_id,
        "current_step_key": t.current_step_key, "skills": t.skills,
        "model_override": t.model_override,
        "provider_override": t.provider_override,
        "reasoning_effort": t.reasoning_effort, "max_retries": t.max_retries,
        "goal_mode": t.goal_mode, "goal_max_turns": t.goal_max_turns,
        "session_id": t.session_id, "block_kind": t.block_kind,
        "block_recurrences": t.block_recurrences,
        "completion_contract": t.completion_contract,
    }


FIXED = {
    "id": "kb-001", "title": "Fix the thing", "body": "Do it well",
    "assignee": "alice", "status": "running", "priority": 2,
    "created_by": "radhe", "created_at": 1700000000,
    "started_at": 1700000100, "completed_at": None,
    "workspace_kind": "scratch", "workspace_path": None,
    "claim_lock": None, "claim_expires": None, "tenant": "acme",
    "branch_name": "kb-001-fix", "project_id": None,
    "result": None, "idempotency_key": "k1",
    "consecutive_failures": 0, "worker_pid": 1234,
    "last_failure_error": None, "max_runtime_seconds": 3600,
    "last_heartbeat_at": 1700000200, "current_run_id": 7,
    "workflow_template_id": None, "current_step_key": None,
    "skills": '["kotlin", "android"]',
    "model_override": "", "provider_override": None,
    "reasoning_effort": "high", "max_retries": None,
    "goal_mode": 1, "goal_max_turns": 5,
    "session_id": "s-1", "block_kind": None,
    "block_recurrences": 0, "completion_contract": "done when green",
}


def make_conn():
    conn = sqlite3.connect(":memory:")
    conn.row_factory = sqlite3.Row
    conn.executescript(kb.SCHEMA_SQL)
    # Migration column (kanban_db_connect._LATER_TASK_COLUMNS): base
    # SCHEMA_SQL me nahi hai, init_db ise ALTER TABLE se jodta hai.
    conn.execute("ALTER TABLE tasks ADD COLUMN completion_contract TEXT")
    return conn


def insert_task(conn, row):
    cols = ", ".join(row.keys())
    conn.execute(
        "INSERT INTO tasks (%s) VALUES (%s)" % (cols, ", ".join("?" * len(row))),
        list(row.values()),
    )
    conn.commit()


def select_task(conn, extra_cols=""):
    q = "SELECT * FROM tasks" if not extra_cols else "SELECT %s FROM tasks" % extra_cols
    return conn.execute(q).fetchone()


def _bad_json():
    try:
        json.loads('{"a":}')
        return False
    except Exception:
        return True


if PHASE == "fs":
    # ---------- pure cases ----------
    slug_inputs = [
        "default", "ATM10-Server", "  My_Board  ", "", "   ", "-bad", "_bad",
        "a" * 65, "a" * 64, "UPPER_case-1", "has space", "has.dot", "a/b", None,
    ]
    cases = []
    for inp in slug_inputs:
        try:
            out = kb._normalize_board_slug(inp)
        except Exception as e:
            out = err(e)
        cases.append({"in": inp, "out": out})
    emit("slug_normalize", {"cases": cases})

    name_inputs = ["atm10-server", "my_board", "a", "a--b", "ATM10-SERVER", "x_y-z", "a1-b2_c3"]
    emit("display_name", {"cases": [
        {"in": i, "out": kbb._default_board_display_name(i)} for i in name_inputs
    ]})

    statuses = ["triage", "todo", "scheduled", "ready", "running", "blocked",
                "review", "done", "archived"]
    pairs = []
    for src in statuses:
        for dst in statuses:
            pairs.append({"src": src, "dst": dst,
                          "can": kw.DEFAULT_WORKFLOW.can_move(src, dst)})
    for src, dst in (("todo", "nope"), ("nope", "todo")):
        try:
            can = kw.DEFAULT_WORKFLOW.can_move(src, dst)
        except Exception as e:
            can = err(e)
        pairs.append({"src": src, "dst": dst, "can": can})
    emit("can_move", {"pairs": pairs})

    emit_raw("workflow_dict",
             json.dumps(kw.DEFAULT_WORKFLOW.to_dict(), ensure_ascii=False, sort_keys=True))

    def _try_validate(name, workflow):
        try:
            workflow.validate()
            return {"name": name, "result": "ok"}
        except Exception as e:
            return {"name": name, "result": err(e)}

    emit("validate", {"cases": [
        _try_validate("default", kw.DEFAULT_WORKFLOW),
        _try_validate("dup", kw.Workflow(
            columns=(kw.Column("a", "A"), kw.Column("a", "A2")), manual={})),
        _try_validate("archived_col", kw.Workflow(
            columns=(kw.Column("archived", "Archived"),), manual={})),
        _try_validate("bad_src", kw.Workflow(
            columns=(kw.Column("todo", "Todo"),),
            manual={"nope": frozenset({"todo"})})),
        _try_validate("bad_dst", kw.Workflow(
            columns=(kw.Column("todo", "Todo"),),
            manual={"todo": frozenset({"nope"})})),
    ]})

    now = 1700000000
    age_cases = [
        (None, now), (now - 30, now), (now - 59, now), (now - 60, now),
        (now - 3599, now), (now - 3600, now), (now - 86399, now),
        (now - 86400, now), (now - 172800, now), (now + 100, now),
    ]
    emit("relative_age", {"cases": [
        {"ts": ts, "now": n, "out": kb._relative_age(ts, n)} for ts, n in age_cases
    ]})

    emit("fmt_counts", {"cases": [
        {"in": {"todo": 2, "done": 1}, "out": ko._fmt_counts({"todo": 2, "done": 1})},
        {"in": {}, "out": ko._fmt_counts({})},
        {"in": {}, "out": ko._fmt_counts({}, "(empty)")},
    ]})

    conn = make_conn()
    insert_task(conn, FIXED)
    task = kb.Task.from_row(select_task(conn))
    task2 = kb.Task(**{**task_dict(task), "status": "triage",
                       "assignee": None, "tenant": None})
    task3 = kb.Task(**{**task_dict(task), "status": "weird"})
    emit("fmt_task_line", {
        "line1": ko._fmt_task_line(task),
        "line2": ko._fmt_task_line(task2),
        "line3": ko._fmt_task_line(task3),
    })
    emit_raw("task_dict",
             json.dumps(ko._task_to_dict(task), ensure_ascii=False, sort_keys=True))
    emit_raw("task_from_row_full",
             json.dumps(task_dict(task), ensure_ascii=False, sort_keys=True))

    # legacy fallbacks: consecutive_failures/last_failure_error SELECT se bahar
    all_cols = [c for c in FIXED.keys()
                if c not in ("consecutive_failures", "last_failure_error")]
    legacy = select_task(conn, ", ".join(all_cols) + ", 4 AS spawn_failures, 'boom' AS last_spawn_error")
    legacy_task = kb.Task.from_row(legacy)
    emit("task_from_row_legacy", {
        "consecutive_failures": legacy_task.consecutive_failures,
        "last_failure_error": legacy_task.last_failure_error,
    })

    skill_variants = ['["x", "", 0, null, 5, true]', '{"a": 1}', "not json", None, "[]", '["only"]']
    skill_cases = []
    for s in skill_variants:
        if s is None:
            cols = ", ".join(c for c in FIXED.keys() if c != "skills")
            row = select_task(conn, cols)
        else:
            conn.execute("UPDATE tasks SET skills = ? WHERE id = 'kb-001'", (s,))
            conn.commit()
            row = select_task(conn)
        skill_cases.append({"in": s, "out": kb.Task.from_row(row).skills})
    emit("task_from_row_skills", {"cases": skill_cases})

    cols = ", ".join(c for c in FIXED.keys() if c != "title")
    try:
        kb.Task.from_row(select_task(conn, cols))
        emit("task_from_row_missing", {"result": "no-error"})
    except Exception:
        emit("task_from_row_missing", {"error": "ERROR"})

    conn.execute("UPDATE tasks SET body = ? WHERE id = 'kb-001'", (b"hi\xff",))
    conn.commit()
    emit("task_from_row_bytes", {"body": kb.Task.from_row(select_task(conn)).body})

    goal_cases = [
        {"goal_mode": 0, "goal_max_turns": 0, "model_override": ""},
        {"goal_mode": 1, "goal_max_turns": 3, "model_override": "gpt-x"},
        {"goal_mode": "yes", "goal_max_turns": None, "model_override": None},
        {"goal_mode": "", "goal_max_turns": None, "model_override": None},
    ]
    out_cases = []
    for g in goal_cases:
        conn.execute(
            "UPDATE tasks SET goal_mode = ?, goal_max_turns = ?, model_override = ? WHERE id = 'kb-001'",
            (g["goal_mode"], g["goal_max_turns"], g["model_override"]))
        conn.commit()
        t = kb.Task.from_row(select_task(conn))
        out_cases.append({
            "goal_mode": t.goal_mode, "goal_max_turns": t.goal_max_turns,
            "model_override": t.model_override,
        })
    emit("task_from_row_goal", {"cases": out_cases})

    run_row = {
        "id": 11, "task_id": "kb-001", "profile": "main",
        "step_key": None, "status": "running", "claim_lock": "lock-1",
        "claim_expires": 1700001000, "worker_pid": 99,
        "max_runtime_seconds": 600, "last_heartbeat_at": 1700000500,
        "started_at": 1700000100, "ended_at": None, "outcome": None,
        "summary": "working", "metadata": '{"step": 2}', "error": None,
    }
    conn.execute(
        "INSERT INTO task_runs (%s) VALUES (%s)" % (
            ", ".join(run_row.keys()), ", ".join("?" * len(run_row))),
        list(run_row.values()))
    conn.execute(
        "INSERT INTO task_comments (id, task_id, author, body, created_at) "
        "VALUES (3, 'kb-001', 'radhe', 'looks good', 1700000300)")
    conn.execute(
        "INSERT INTO task_attachments (id, task_id, filename, stored_path, content_type, size, uploaded_by, created_at) "
        "VALUES (5, 'kb-001', 'spec.pdf', '/tmp/spec.pdf', 'application/pdf', 0, 'radhe', 1700000400)")
    conn.execute(
        "INSERT INTO task_events (id, task_id, kind, payload, created_at, run_id) "
        "VALUES (9, 'kb-001', 'claimed', '{\"by\": \"worker\"}', 1700000200, 11)")
    conn.commit()
    run = kb.Run.from_row(conn.execute("SELECT * FROM task_runs").fetchone())
    comment = kb.Comment.from_row(conn.execute("SELECT * FROM task_comments").fetchone())
    # size NULL (schema NOT NULL hai — SELECT se NULL lao, asal `or 0` wahi jaanchta hai)
    attach = kb.Attachment.from_row(conn.execute(
        "SELECT id, task_id, filename, stored_path, content_type, NULL AS size, "
        "uploaded_by, created_at FROM task_attachments").fetchone())
    event = kb.Event.from_row(conn.execute("SELECT * FROM task_events").fetchone())
    emit("run_comment_attachment_event", {
        "run": {**{k: v for k, v in run.__dict__.items()}, "metadata": run.metadata},
        "comment": comment.__dict__,
        "attachment": attach.__dict__,
        "event": {**{k: v for k, v in event.__dict__.items()}, "payload": event.payload},
    })
    try:
        kb.Run.from_row(conn.execute(
            "SELECT id, task_id, profile, step_key, status, claim_lock, claim_expires, "
            "worker_pid, max_runtime_seconds, last_heartbeat_at, started_at, ended_at, "
            "outcome, summary, error FROM task_runs").fetchone())
        emit("run_missing_meta", {"result": "no-error"})
    except Exception:
        emit("run_missing_meta", {"error": "ERROR"})

    rt_obj = {"a": 1, "b": "x\ny", "c": [1, 2.5, True, None], "d": {"e": "ü"}}
    emit("json_roundtrip", {
        "dumps": json.dumps(rt_obj, indent=2, ensure_ascii=False),
        "parse_e9": json.loads('{"a": "\\u00e9\\ud83d\\ude00"}')["a"],
        "parse_bad": "ERROR" if _bad_json() else "no-error",
        "dumps_5_0": json.dumps(5.0),
        "dumps_5": json.dumps(5),
    })
    emit("schema", {
        "sha256": hashlib.sha256(kb.SCHEMA_SQL.encode()).hexdigest(),
        "tables": ["tasks", "task_links", "task_comments", "task_events",
                   "task_runs", "task_attachments", "kanban_notify_subs"],
    })

    # ---------- filesystem cases (apna root) ----------
    emit("paths", {
        "db_default": str(kb.kanban_db_path()),
        "db_board": str(kb.kanban_db_path("atm10-server")),
        "workspaces": str(kb.workspaces_root()),
        "attachments": str(kb.attachments_root("x")),
        "logs": str(kb.worker_logs_dir()),
        "task_attach": str(kb.task_attachments_dir("t1")),
    })
    emit("board_exists", {
        "default": kb.board_exists(),
        "nope": kb.board_exists("nope"),
    })

    created = kbb.create_board("t-board", name="T Board", icon="📌", description="test board")
    emit("create_board", meta_out(created))
    emit("read_board", meta_out(kbb.read_board_metadata("t-board")))
    created_at1 = kbb.read_board_metadata("t-board")["created_at"]
    created_again = kbb.create_board("t-board")
    emit("create_board_again", {
        "created_at_stable": created_at1 is not None and created_at1 == created_again["created_at"],
        "meta": meta_out(created_again),
    })
    written = kbb.write_board_metadata("t-board", name="   ", description="changed")
    emit("write_meta_empty_name", {
        "name": written["name"],
        "description": written["description"],
        "created_at_stable": written["created_at"] == created_at1,
    })

    kbb.create_board("t-old", name="Old Board")
    archived_old = kbb.remove_board("t-old", archive=True)
    emit("archive_old", {"action": archived_old["action"], "slug": archived_old["slug"]})
    kbb.create_board("t-zed")
    import pathlib
    (pathlib.Path(kb.boards_root()) / "JUNK!").mkdir(parents=True, exist_ok=True)
    (pathlib.Path(kb.boards_root()) / "notadir").write_text("x")
    emit("list_boards", {
        "all": [b["slug"] for b in kbb.list_boards(include_archived=True)],
        "active": [b["slug"] for b in kbb.list_boards(include_archived=False)],
    })

    before = kb.get_current_board()
    set_name = kb.set_current_board("t-zed").name
    after_set = kb.get_current_board()
    kb.clear_current_board()
    emit("current_board", {
        "before": before, "set": set_name, "after_set": after_set,
        "after_clear": kb.get_current_board(),
    })

    kbb.create_board("t-gone", name="Gone Board")
    removed = kbb.remove_board("t-gone", archive=True)
    tombstone = kbb.read_board_metadata("t-gone")
    emit("remove_archive", {
        "result": archive_out(removed),
        "tombstone_archived": tombstone["archived"],
        "tombstone_name": tombstone["name"],
        "still_listed_active": [b["slug"] for b in kbb.list_boards(include_archived=False)],
    })

    kbb.create_board("t-del")
    deleted = kbb.remove_board("t-del", archive=False)
    emit("remove_delete", {
        "result": deleted,
        "exists_after": kb.board_exists("t-del"),
    })

    def _try(fn):
        try:
            fn()
            return "no-error"
        except Exception as e:
            return err(e)

    emit("remove_errors", {
        "default": _try(lambda: kbb.remove_board("default")),
        "nope": _try(lambda: kbb.remove_board("nope")),
        "bad_slug": _try(lambda: kbb.create_board("-bad")),
        "bad_current": _try(lambda: kb.set_current_board("-bad")),
    })

    os.environ["HERMES_DELEGATED_CHILD_CONTEXT"] = "1"
    try:
        try:
            kbb.write_board_metadata("t-board", name="Nope")
            emit("fenced", {"result": "no-error"})
        except Exception as e:
            emit("fenced", err(e))
    finally:
        del os.environ["HERMES_DELEGATED_CHILD_CONTEXT"]
else:
    # ---------- interop: argv[1] wale root ki t-board padho ----------
    os.environ["HERMES_KANBAN_HOME"] = ROOT_SELF
    emit("read_board_interop", meta_out(kbb.read_board_metadata("t-board")))
    emit("paths_interop", {"db_board": str(kb.kanban_db_path("t-board"))})

