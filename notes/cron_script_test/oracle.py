#!/usr/bin/env python3
"""Cron script oracle — asal Python functions vs Kotlin port.

Asal `cron/scheduler_script.py` (`_resolve_script_path`) aur
`cron/scheduler_prompt.py` (`_parse_wake_gate`, `_prepend_context_block`)
ke REAL functions ko stubbed modules par chalata hai (bhaari `cron`
package import nahi hota — `cron.env_settings`, `cron.jobs`,
`cron.scheduler`, `hermes_cli._subprocess_compat`, `hermes_time` stub
hain). Har case ka natija `CASE|<tag>|<json>` line me print hota hai;
`compare.py` ise Kotlin taraf se milata hai.

Normalization (dono taraf ek jaisi — Main.kt me bhi wahi):
- tmp root → "<ROOT>"
- not-found sandesh se " with `hermes cron edit`" hataya jata hai
  (CLI tail — Android par CLI hai hi nahi, Kotlin ne hata diya)
- NUL byte Python repr me `\x00` (4 chars) hota hai; Kotlin taraf
  norm() literal NUL ko wahi 4 chars banata hai, isliye milta hai.
"""
import importlib.util
import json
import os
import sys
import tempfile
import types
from pathlib import Path

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"
CRON_DIR = os.path.join(REPO, "cron")

TMP = Path(tempfile.mkdtemp(prefix="cron-script-oracle-"))
ROOT = str(TMP)
HOME = TMP / "home"
SCRIPTS = HOME / "cron" / "scripts"
SCRIPTS.mkdir(parents=True)
(HOME / "other.sh").write_text("echo other\n")
(SCRIPTS / "ok.sh").write_text("#!/bin/sh\necho hi\n")
(SCRIPTS / "sub").mkdir(exist_ok=True)
(SCRIPTS / "sub" / "inner.sh").write_text("echo inner\n")
os.symlink("/etc/hostname", SCRIPTS / "link_out.sh")
os.symlink(SCRIPTS / "ok.sh", SCRIPTS / "link_in.sh")

# "~" expanduser ke liye HOME ko test home banao (Kotlin appFilesDir jaisa).
os.environ["HOME"] = str(HOME)


def _stub_module(name, **attrs):
    mod = types.ModuleType(name)
    for key, value in attrs.items():
        setattr(mod, key, value)
    sys.modules[name] = mod
    return mod


# --- stubs (asal modules ki jagah) ---
_stub_module("cron")
sys.modules["cron"].__path__ = [CRON_DIR]
_stub_module("cron.env_settings", cron_env_setting=lambda name: "")
_stub_module(
    "cron.jobs",
    _ensure_cron_dir=lambda p: os.makedirs(p, exist_ok=True),
)
_stub_module(
    "cron.scheduler",
    # Asal `_get_hermes_home()` home deta hai, scripts dir `<home>/scripts`
    # hoti hai; Kotlin app me scripts `<profile>/cron/scripts/` me hain
    # (CronStore bhi wahi) — isliye yaha home `HOME/"cron"` hai taaki
    # dono taraf scripts dir ek hi bane. "~" ke liye HOME env alag se
    # HOME (bina /cron) rakha hai — Kotlin appFilesDir jaisa.
    _get_hermes_home=lambda: HOME / "cron",
    _DEFAULT_SCRIPT_TIMEOUT=3600,
    _SCRIPT_TIMEOUT=3600,
    _RUN_CLAIM_HEARTBEAT_SECONDS=60,
    load_config=lambda: {},
    Path=Path,
)
_stub_module("hermes_cli")
_stub_module("hermes_cli._subprocess_compat", windows_hide_flags=lambda: 0)
_stub_module("hermes_time", now=lambda *a, **k: None)


def _load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


sched_script = _load(
    "cron.scheduler_script", os.path.join(CRON_DIR, "scheduler_script.py"))
sched_prompt = _load(
    "cron.scheduler_prompt", os.path.join(CRON_DIR, "scheduler_prompt.py"))


def norm(msg):
    return msg.replace(ROOT, "<ROOT>").replace(" with `hermes cron edit`", "")


def kind_of(msg):
    if msg is None:
        return "ok"
    if msg.startswith("Blocked: script path contains a NUL byte"):
        return "nul"
    if msg.startswith("Blocked: script path is not a valid filesystem path"):
        return "invalid"
    if msg.startswith("Blocked: script path resolves outside"):
        return "outside"
    if msg.startswith("Script not found"):
        return "not_found"
    if msg.startswith("Script path is not a file"):
        return "not_file"
    return "other:" + msg


def case(tag, payload):
    print("CASE|%s|%s" % (tag, json.dumps(payload, ensure_ascii=False)))


def resolve_case(tag, raw):
    path, err = sched_script._resolve_script_path(raw)
    case(tag, {
        "ok": path is not None,
        "kind": kind_of(err),
        "msg": None if err is None else norm(err),
        "name": None if path is None else path.name,
    })


# ---- _resolve_script_path (Main.kt se wahi 14 cases) ----
resolve_case("rsp_ok_rel", "ok.sh")
resolve_case("rsp_ok_sub", "sub/inner.sh")
resolve_case("rsp_ok_abs", str(SCRIPTS / "ok.sh"))
resolve_case("rsp_ok_tilde", "~/cron/scripts/ok.sh")
resolve_case("rsp_missing", "missing.sh")
resolve_case("rsp_traversal", "../escape.sh")
resolve_case("rsp_abs_outside", "/etc/hostname")
resolve_case("rsp_tilde_outside", "~/other.sh")
resolve_case("rsp_nul", "a\x00b.sh")
resolve_case("rsp_dir", "sub")
resolve_case("rsp_symlink_out", "link_out.sh")
resolve_case("rsp_symlink_in", "link_in.sh")
resolve_case("rsp_tilde_root", "~")
resolve_case("rsp_empty", "")

# ---- _parse_wake_gate ----
for tag, text in [
    ("gate_empty", ""),
    ("gate_blank", "   \n  "),
    ("gate_false", "hello\n{\"wakeAgent\": false}"),
    ("gate_false_trail", "{\"wakeAgent\": false}\n\n"),
    ("gate_true", "{\"wakeAgent\": true}"),
    ("gate_false_not_last", "{\"wakeAgent\": false}\nmore text"),
    ("gate_not_json", "not json"),
    ("gate_array", "[1,2]"),
    ("gate_zero", "{\"wakeAgent\": 0}"),
    ("gate_str_false", "{\"wakeAgent\": \"false\"}"),
    ("gate_other_key", "{\"other\": 1}"),
    ("gate_false_spaces", "line1\n{\"wakeAgent\": false}   "),
    ("gate_false_compact", "{\"wakeAgent\":false}"),
]:
    case(tag, {"wake": sched_prompt._parse_wake_gate(text)})

# ---- _prepend_context_block ----
for tag, (prompt, heading, intro) in [
    ("block_ok", ("Do the thing", "Script Output",
                  "The following data was collected by a pre-run script. "
                  "Use it as context for your analysis.")),
    ("block_err", ("Report it", "Script Error",
                   "The data-collection script failed. "
                   "Report this to the user.")),
]:
    body = "line one\nline two"
    case(tag, {"text": sched_prompt._prepend_context_block(
        prompt, heading, intro, body)})
