#!/usr/bin/env python3
"""Doctor oracle — asal Python functions vs Kotlin port.

Asal `hermes_cli/doctor_report.py` (Finding, check_bool, ensure_dir,
warn_on_error, _print_summary), `doctor_live.py` (_classify_http,
_keyed_probe, _probe_audio), `doctor.py` (_login_row, DOCTOR_CHECKS order,
_PROVIDER_ENV_HINTS) aur `hermes_cli/sizefmt.py` (format_bytes) ke REAL
functions ko stubbed modules par chalata hai. Har case ka natija
`CASE|<tag>|<json>` line me print hota hai; `compare.py` ise Kotlin taraf
se milata hai.

Prints ko rows me badalne ke liye `color` stub identity hai; glyph se
severity milti hai (✓=OK, ⚠=WARN, ✗=FAIL, →=INFO).
"""
import contextlib
import importlib.util
import io
import json
import os
import sys
import tempfile
import types
from pathlib import Path
from types import SimpleNamespace

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"
CLI = os.path.join(REPO, "hermes_cli")

TMP = Path(tempfile.mkdtemp(prefix="doctor-oracle-"))
HOME = TMP / "home"
HOME.mkdir(parents=True, exist_ok=True)
os.environ["HOME"] = str(HOME)


def _stub_module(name, **attrs):
    mod = types.ModuleType(name)
    for key, value in attrs.items():
        setattr(mod, key, value)
    sys.modules[name] = mod
    return mod


def _load_real(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


def _dummy(*args, **kwargs):
    return None


# --- stubs ---
_stub_module("hermes_cli")
sys.modules["hermes_cli"].__path__ = [CLI]


class _Colors:
    GREEN = "GREEN"
    YELLOW = "YELLOW"
    RED = "RED"
    CYAN = "CYAN"
    DIM = "DIM"
    BOLD = "BOLD"


_stub_module("hermes_cli.colors", Colors=_Colors, color=lambda text, *a, **k: text)
_stub_module(
    "hermes_cli.config",
    get_env_path=lambda: HOME / ".env",
    get_hermes_home=lambda: HOME,
    get_project_root=lambda: Path(REPO),
)
_stub_module("hermes_cli.env_loader", load_hermes_dotenv=lambda **k: None)
_stub_module("hermes_constants", display_hermes_home=lambda: "~/.hermes")
_stub_module(
    "hermes_cli.doctor_connectivity",
    _has_healthy_oauth_fallback_for_apikey_provider=lambda label: False,
    build_probes=lambda: [],
    run_probes=lambda probes: [],
)
_stub_module("hermes_cli.doctor_tools", _safe_which=lambda name: None)
for _mod, _names in {
    "hermes_cli.doctor_config": [
        "_check_config_drift", "_check_config_file", "_check_env_file", "_check_mcp_security",
        "_check_relay_plugins", "_check_xai_retirement", "_check_retired_session_reset",
    ],
    "hermes_cli.doctor_platform": [
        "_check_certificates", "_check_command_installation", "_check_gateway_supervision",
        "_check_python_environment", "_check_required_packages", "_check_security_advisories",
        "_check_web_dashboard_import",
    ],
    "hermes_cli.doctor_tools": [
        "_safe_which", "_check_git_and_rg", "_check_node_and_browser", "_check_npm_audit",
        "_check_terminal_backend", "_check_tool_availability",
    ],
    "hermes_cli.doctor_state": [
        "_check_checkpoint_store", "_check_cron_store", "_check_directory_structure",
        "_check_memory_provider", "_check_profiles", "_check_skills_hub", "_check_state_db",
    ],
}.items():
    _stub_module(_mod, **{n: _dummy for n in _names})

# --- real modules (order matters: report -> doctor -> live) ---
report = _load_real("hermes_cli.doctor_report", os.path.join(CLI, "doctor_report.py"))
doctor = _load_real("hermes_cli.doctor", os.path.join(CLI, "doctor.py"))
_stub_module("utils", normalize_proxy_env_vars=lambda: None)
_stub_module("hermes_cli.browser_runtime", chromium_executable=lambda: None)
live = _load_real("hermes_cli.doctor_live", os.path.join(CLI, "doctor_live.py"))
sizefmt = _load_real("hermes_cli.sizefmt", os.path.join(CLI, "sizefmt.py"))

Finding = report.Finding


def case(tag, v):
    print("CASE|%s|%s" % (tag, json.dumps(v, ensure_ascii=False)))


def parse_printed(text):
    """Printed doctor rows -> [severity, text, detail] (color stub identity hai)."""
    rows = []
    for line in text.splitlines():
        if line.startswith("  ✓ "):
            rows.append(["OK"] + _split_row(line[4:]))
        elif line.startswith("  ⚠ "):
            rows.append(["WARN"] + _split_row(line[4:]))
        elif line.startswith("  ✗ "):
            rows.append(["FAIL"] + _split_row(line[4:]))
        elif line.startswith("    → "):
            rows.append(["INFO", line[6:], ""])
    return rows


def _split_row(rest):
    # text single-token, detail single-token (test strings aise hi hain);
    # detail " (...)" ho toh aakhri " (" se todo.
    if " (" in rest and rest.endswith(")"):
        text, detail = rest.rsplit(" (", 1)
        return [text, "(" + detail]
    if " " in rest:
        text, detail = rest.split(" ", 1)
        return [text, detail]
    return [rest, ""]


def capture(fn):
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        out = fn()
    return out, buf.getvalue()


# ── Finding merge + summary ──
a = Finding(issues=["fix me"], fixed=2)
b = Finding(manual_issues=["manual"], fixed=1)
a.merge(b)
case("finding_merge", {"issues": a.issues, "manual": a.manual_issues, "fixed": a.fixed})


def _summary(issues, manual, fixed, should_fix):
    total = Finding(issues=list(issues), manual_issues=list(manual), fixed=fixed)
    _, text = capture(lambda: doctor._print_summary(should_fix, total))
    return text


case("summary_fix_remaining", _summary(["a", "b"], ["c"], 2, True))
case("summary_fix_clean", _summary([], [], 2, True))
case("summary_found_tip", _summary(["a"], [], 0, False))
case("summary_found_nofix_tip", _summary(["a"], ["b"], 0, True))
case("summary_clean", _summary([], [], 0, False))

# ── check_bool ──
rows_buf = io.StringIO()
with contextlib.redirect_stdout(rows_buf):
    r1 = report.check_bool(True, ("ok-t", "ok-d"), ("bad-t", "bad-d"))
    r2 = report.check_bool(False, ("ok-t", "ok-d"), ("bad-t", "bad-d"))
    r3 = report.check_bool(False, ("ok-t", "ok-d"), ("bad-t", "bad-d"), fail=True)
case("check_bool", {"returns": [r1, r2, r3], "rows": parse_printed(rows_buf.getvalue())})

# ── ensure_dir ──
f = Finding()
rows_buf = io.StringIO()
d = TMP / "ensure"
d.mkdir(exist_ok=True)
with contextlib.redirect_stdout(rows_buf):
    report.ensure_dir(f, False, d, "exists", "created", "missing")
    report.ensure_dir(f, True, d / "new1", "exists", "created", "missing")
    report.ensure_dir(f, False, d / "new2", "exists", "created", "missing")
case("ensure_dir", {"fixed": f.fixed, "rows": parse_printed(rows_buf.getvalue())})

# ── warn_on_error ──
rows_buf = io.StringIO()


def _boom():
    raise RuntimeError("kaboom")


with contextlib.redirect_stdout(rows_buf):
    v = None
    with report.warn_on_error("oops {e}", "({e})"):
        v = 42
    v2 = None
    with report.warn_on_error("boom {e}", "({e})"):
        _boom()
    v3 = None
    with report.warn_on_error("", "({e})"):
        _boom()
case("warn_on_error", {"values": [v, v2, v3], "rows": parse_printed(rows_buf.getvalue())})

# ── classify_http ──
out = []
for code in (200, 201, 204, 301, 401, 403, 404, 429, 500):
    r = live._classify_http("N", SimpleNamespace(status_code=code), "K" if code not in (401, 403) else "MY_KEY")
    out.append([code, r.status, r.detail])
r = live._classify_http("N", SimpleNamespace(status_code=None), "K")
out.append([None, r.status, r.detail])
case("classify_http", out)

# ── keyed_probe (fake _http_get) ──
seen_headers = {}


def _fake_get(url, headers=None, timeout=None):
    seen_headers.clear()
    seen_headers.update(headers or {})
    return SimpleNamespace(status_code=_fake_get.codes.get(url))


_fake_get.codes = {"https://api.firecrawl.dev/v2/team/credit-usage": 200}
live._http_get = _fake_get
os.environ.pop("FAL_KEY", None)
os.environ["FIRECRAWL_API_KEY"] = "k123"
skip = live._keyed_probe("FAL", "https://fal.ai/api/models?page=1", "FAL_KEY", "Key", 10.0)
p = live._keyed_probe("Firecrawl", "https://api.firecrawl.dev/v2/team/credit-usage", "FIRECRAWL_API_KEY", "Bearer", 10.0)
auth = dict(seen_headers)
_fake_get.codes["https://api.firecrawl.dev/v2/team/credit-usage"] = 401
fl = live._keyed_probe("Firecrawl", "https://api.firecrawl.dev/v2/team/credit-usage", "FIRECRAWL_API_KEY", "Bearer", 10.0)
case(
    "keyed_probe",
    {
        "skip": [skip.status, skip.detail],
        "pass": [p.status, p.detail],
        "fail": [fl.status, fl.detail],
        "auth_header": auth,
    },
)

# ── audio_probe ──
os.environ["OPENAI_API_KEY"] = "sk-x"
os.environ["ELEVENLABS_API_KEY"] = "xi-k"
os.environ.pop("GROQ_API_KEY", None)
_fake_get.codes = {
    "https://api.openai.com/v1/models": 200,
    "https://api.elevenlabs.io/v1/voices": 401,
}
results = [
    live._probe_audio("tts", {}, 10.0),
    live._probe_audio("tts", {"tts": {"provider": "edge"}}, 10.0),
    live._probe_audio("tts", {"tts": {"provider": "piper"}}, 10.0),
    live._probe_audio("tts", {"tts": {"provider": "azure"}}, 10.0),
    live._probe_audio("tts", {"tts": {"provider": "openai"}}, 10.0),
    live._probe_audio("stt", {"stt": {"provider": "elevenlabs"}}, 10.0),
    live._probe_audio("tts", {"tts": {"provider": "groq"}}, 10.0),
]
case("audio_probe", [[r.name, r.status, r.detail] for r in results])
case("audio_probe_xi_header", dict(seen_headers))

# ── login_row ──
rows_buf = io.StringIO()
with contextlib.redirect_stdout(rows_buf):
    la = doctor._login_row("Nous Portal auth", {"logged_in": True})
    lb = doctor._login_row("OpenAI Codex auth", {"logged_in": False, "error": "token expired"}, show_error=True)
    lc = doctor._login_row("MiniMax OAuth", {"logged_in": False}, "(logged in, region=global)", show_error=True)
case("login_row", {"returns": [la, lb, lc], "rows": parse_printed(rows_buf.getvalue())})

# ── format_bytes ──
case(
    "format_bytes",
    [sizefmt.format_bytes(n) for n in (0, 1, 1023, 1024, 1536, 1234567, 2 * 1024**3, 3 * 1024**4)] + [sizefmt.format_bytes(None)],
)

# ── unpruned_cache_hogs (real doctor_state, chhoti files + min_bytes=100) ──
def _usage_bytes(p):
    total = 0
    for root, _dirs, files in os.walk(p):
        for fn in files:
            total += os.path.getsize(os.path.join(root, fn))
    return total


sys.modules["hermes_constants"].scratch_dir_usage_bytes = _usage_bytes
_stub_module("hermes_state_common", FTS_STORAGE_VERSION=1)
_stub_module("hermes_state_holders", read_only_db_uri=lambda p: "file:%s?mode=ro" % p)
state = _load_real("hermes_cli.doctor_state", os.path.join(CLI, "doctor_state.py"))
cache = TMP / "cache"
for name, size in (("scratch", 500), ("terminal", 500), ("campaign", 200), ("small", 50), ("big", 900), ("edge", 100)):
    d = cache / name
    d.mkdir(parents=True, exist_ok=True)
    (d / "f.bin").write_bytes(b"x" * size)
case("cache_hogs", [list(t) for t in state.unpruned_cache_hogs(TMP, min_bytes=100)])

# ── tables (verbatim) ──
case("provider_env_hints", list(doctor._PROVIDER_ENV_HINTS))
case("keyed_probes", [[k, v[0], v[1], v[2]] for k, v in sorted(live._KEYED_PROBES.items())])
case("local_audio_providers", sorted(live._LOCAL_AUDIO_PROVIDERS))
case("audio_probes", [[k, v[0], v[1], v[2]] for k, v in sorted(live._AUDIO_PROBES.items())])
case("check_titles", [t for t, _ in doctor.DOCTOR_CHECKS])
case("check_count", len(doctor.DOCTOR_CHECKS))
