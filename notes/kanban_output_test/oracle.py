#!/usr/bin/env python3
"""Kanban output oracle — Python side (asal code).

KanbanOutput.kt ke khilaf asal `hermes_cli/kanban_output.py` (+
`kanban_db.Run/Attachment.from_row`) ko chalata hai. TZ=Asia/Kolkata
(run_test.sh se; time.tzset() yaha bhi).
"""
import contextlib
import importlib.abc
import importlib.machinery
import io
import json
import os
import sqlite3
import sys
import time
import types

os.environ["TZ"] = "Asia/Kolkata"
time.tzset()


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
from hermes_cli import kanban_output as ko  # noqa: E402


def emit(tag, obj):
    print("CASE|%s|%s" % (tag, json.dumps(
        obj, ensure_ascii=False, sort_keys=True).replace("\n", "\\n")))


def capture(fn):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        ret = fn()
    return ret, out.getvalue(), err.getvalue()


emit("fmt_ts", {
    "null": ko._fmt_ts(None),
    "zero": ko._fmt_ts(0),
    "t": ko._fmt_ts(1780000000),
    "neg": ko._fmt_ts(-1),
    "epoch_day": ko._fmt_ts(86400),
})

nested = {
    "a": [1, "x\ny\t\"\\", True, None, 2.5, -3],
    "b": "héllo→😀",
    "c": {"d": {}, "e": []},
}
_, t_false, _ = capture(lambda: ko._print_json(nested, ascii=False))
_, t_true, _ = capture(lambda: ko._print_json(nested, ascii=True))
_, t_empty_obj, _ = capture(lambda: ko._print_json({}, ascii=False))
_, t_empty_arr, _ = capture(lambda: ko._print_json([], ascii=False))
_, t_str, _ = capture(lambda: ko._print_json("plain", ascii=False))
emit("dumps_ascii_false", {"v": t_false.rstrip("\n")})
emit("dumps_ascii_true", {"v": t_true.rstrip("\n")})
emit("dumps_empty", {
    "obj": t_empty_obj.rstrip("\n"),
    "arr": t_empty_arr.rstrip("\n"),
    "str": t_str.rstrip("\n"),
})

emit("quote_ascii", {
    "plain": json.dumps("abc", ensure_ascii=True),
    "unicode": json.dumps("héllo→😀", ensure_ascii=True),
    "controls": json.dumps("a\nb\tc\"d\\e\x01f", ensure_ascii=True),
})

r_false, _, _ = capture(lambda: ko._json_out(types.SimpleNamespace(json=False), nested))
r_true, t_out, _ = capture(lambda: ko._json_out(types.SimpleNamespace(json=True), nested))
r_ascii, t_ascii, _ = capture(
    lambda: ko._json_out(types.SimpleNamespace(json=True), {"u": "é"}, ascii=True))
emit("json_out", {
    "false_printed": r_false, "false_text": None,
    "true_printed": r_true, "true_text": t_out.rstrip("\n"),
    "ascii_printed": r_ascii, "ascii_text": t_ascii.rstrip("\n"),
})

rc1, _, err1 = capture(lambda: ko._err("boom"))
rc2, _, err2 = capture(lambda: ko._err("nope", 2))
emit("err", {"rc1": rc1, "line1": err1.rstrip("\n"),
             "rc2": rc2, "line2": err2.rstrip("\n")})

rc_b1, out_b1, err_b1 = capture(lambda: ko._bulk_apply(
    ["a", "b", "c"], lambda t: t != "b",
    lambda t: "ok %s" % t, lambda t: "fail %s" % t))
rc_b2, out_b2, err_b2 = capture(lambda: ko._bulk_apply(
    [], lambda t: True, lambda t: "ok %s" % t, lambda t: "fail %s" % t))
rc_b3, out_b3, err_b3 = capture(lambda: ko._bulk_apply(
    ["x"], lambda t: False, lambda t: "ok %s" % t, lambda t: "fail %s" % t))
emit("bulk", {
    "rc1": rc_b1, "out1": out_b1.splitlines(), "err1": err_b1.splitlines(),
    "rc2": rc_b2, "out2": out_b2.splitlines(), "err2": err_b2.splitlines(),
    "rc3": rc_b3, "out3": out_b3.splitlines(), "err3": err_b3.splitlines(),
})

emit("obj_dict", ko._obj_dict(types.SimpleNamespace(a=1, b="x", c=None), ("c", "a")))

conn = sqlite3.connect(":memory:")
conn.row_factory = sqlite3.Row
conn.executescript(kb.SCHEMA_SQL)
conn.execute(
    "INSERT INTO task_runs (id, task_id, profile, step_key, status, claim_lock, "
    "claim_expires, worker_pid, max_runtime_seconds, last_heartbeat_at, "
    "started_at, ended_at, outcome, summary, metadata, error) "
    "VALUES (7, 't_abc', 'main', 'build', 'done', NULL, NULL, 4242, 600, NULL, "
    "1780000000, 1780000600, 'completed', 'all good', '{\"k\": \"v\", \"n\": 2}', NULL)")
conn.execute(
    "INSERT INTO task_attachments (id, task_id, filename, stored_path, "
    "content_type, size, uploaded_by, created_at) "
    "VALUES (3, 't_abc', 'spec.pdf', '/b/t_abc/spec.pdf', 'application/pdf', "
    "12345, 'op', 1780000000)")
run = kb.Run.from_row(conn.execute("SELECT * FROM task_runs WHERE id = 7").fetchone())
att = kb.Attachment.from_row(
    conn.execute("SELECT * FROM task_attachments WHERE id = 3").fetchone())
emit("run_dict", {
    "show": ko._obj_dict(run, ko._SHOW_RUN_FIELDS),
    "runs": ko._obj_dict(run, ko._RUNS_RUN_FIELDS),
})
emit("attachment_dict", ko._obj_dict(att, ko._ATTACHMENT_FIELDS))

conn.execute(
    "INSERT INTO task_runs (id, task_id, profile, step_key, status, claim_lock, "
    "claim_expires, worker_pid, max_runtime_seconds, last_heartbeat_at, "
    "started_at, ended_at, outcome, summary, metadata, error) "
    "VALUES (8, 't_def', NULL, NULL, 'running', 'h:1', 1780001000, NULL, NULL, "
    "1780000100, 1780000000, NULL, NULL, NULL, 'not-json', NULL)")
run2 = kb.Run.from_row(conn.execute("SELECT * FROM task_runs WHERE id = 8").fetchone())
emit("run_dict_nulls", {"show": ko._obj_dict(run2, ko._SHOW_RUN_FIELDS)})
conn.close()
print("py_done", file=sys.stderr)
