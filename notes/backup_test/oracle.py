#!/usr/bin/env python3
"""Backup/restore oracle — asal Python functions vs Kotlin port.

Asal `hermes_cli/backup.py` (_should_exclude, _in_excluded_root_dir,
is_zeroed_sqlite_file, verify_sqlite_integrity, _iter_backup_files,
_newest_first, _prune_oldest, _prune_prefixed_zips, _prune_incomplete_zips),
`backup_restore.py` (_validate_backup_zip, _detect_prefix, _import_skipped,
_import_member_rel), `archive_safe.py` (normalize_archive_parts) aur
`home_data_layout.py` (profile_root_entry) ke REAL functions ko stubbed
modules par chalata hai. Har case ka natija `CASE|<tag>|<json>` line me
print hota hai; `compare.py` ise Kotlin taraf se milata hai.

Zip round-trip: Kotlin ne `kotlin.zip` likha hai (run_test.sh pehle Kotlin
chalata hai) — yeh use Python `zipfile` se padhta hai aur `oracle.zip`
likh kar khud padhta hai; doosra Kotlin run `oracle.zip` padhega.
"""
import importlib.util
import io
import json
import os
import sqlite3
import sys
import tempfile
import types
import zipfile
from pathlib import Path

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"
CLI = os.path.join(REPO, "hermes_cli")

TMP = Path(tempfile.mkdtemp(prefix="backup-oracle-"))
HOME = TMP / "home"
HOME.mkdir(parents=True, exist_ok=True)
os.environ["HOME"] = str(HOME)

RETURN_NONE = [False]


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


# --- stubs ---
_stub_module("hermes_cli")
sys.modules["hermes_cli"].__path__ = [CLI]
_stub_module("agent")
sys.modules["agent"].__path__ = [os.path.join(REPO, "agent")]
_stub_module("agent.provider_media", GENERATED_SUBDIR="generated")
_stub_module(
    "hermes_constants",
    LOCAL_RUNTIME_ROOT_DIRS=frozenset({"models", "runtimes", "node"}),
    get_default_hermes_root=lambda: HOME,
    get_hermes_home=lambda: HOME,
    display_hermes_home=lambda: "~/.hermes",
    _get_platform_default_hermes_home=lambda: HOME,
)
_stub_module("hermes_state_dbfile", RETIRED_GENERATION_DIR_SUFFIX=".retired-wal-")
_stub_module("hermes_state_holders", read_only_db_uri=lambda p: "file:%s?mode=ro" % p)
_stub_module("hermes_state_common", FTS_STORAGE_VERSION=1)


def _read_header(path, length=100, force=False):
    if RETURN_NONE[0]:
        return None
    try:
        with open(path, "rb") as f:
            return f.read(length)
    except OSError:
        return None


_stub_module(
    "hermes_cli.sqlite_safe_read",
    has_live_connection=lambda p: False,
    read_header_bytes_preopen=_read_header,
)
_stub_module(
    "utils",
    _preserve_file_mode=lambda *a, **k: None,
    _preserve_file_owner=lambda *a, **k: None,
    _restore_file_mode=lambda *a, **k: None,
    _restore_file_owner=lambda *a, **k: None,
    atomic_replace=lambda *a, **k: None,
    mkstemp_beside=lambda *a, **k: None,
    normalize_proxy_env_vars=lambda: None,
)

# --- real modules ---
archive_safe = _load_real("hermes_cli.archive_safe", os.path.join(CLI, "archive_safe.py"))
layout = _load_real("hermes_cli.home_data_layout", os.path.join(CLI, "home_data_layout.py"))
_load_real("hermes_cli.sizefmt", os.path.join(CLI, "sizefmt.py"))
_load_real("hermes_cli.backup_sqlite", os.path.join(CLI, "backup_sqlite.py"))
restore = _load_real("hermes_cli.backup_restore", os.path.join(CLI, "backup_restore.py"))
backup = _load_real("hermes_cli.backup", os.path.join(CLI, "backup.py"))

MAGIC = b"SQLite format 3\x00"


def case(tag, v):
    print("CASE|%s|%s" % (tag, json.dumps(v, ensure_ascii=False)))


# ── should_exclude ──
exclude_cases = [
    "hermes-agent/x.py", "skills/foo/hermes-agent/y.py", "__pycache__/a.pyc",
    "backups/a.zip", "state-snapshots/s.json", "checkpoints/x", "browser-profiles/x",
    "browser-profile/x", ".venv/lib/x.py", "cache/foo.bin", "cache/images/a.png",
    "cache/generated/x", "profiles/coder/cache/models/x", "profiles/coder/cache/images/x",
    "models/x", "installs/x", "tools/x", "node/x", "runtimes/x",
    "skills/m/models/x", "a.db-wal", "a.db-shm", "a.db-journal", "a.pyc", "a.pyo",
    "x.pyc", ".backup.lock", "gateway.pid", "cron.pid",
    "state.db.pre-update-emergency-123.bak", "state.db.retired-wal-123-456",
    "config.yaml", "state.db", "sessions/a.json", "cron/jobs.json",
    "memories/MEMORY.md", "skills/.archive/x", "a.bak", "gateway_state.json",
    "cache/citations/c1.json", "cache/audio/a.mp3", "profiles/coder/tools/x",
    "profiles/coder/installs/x", "profiles/coder/models/x",
]
case("should_exclude", [[p, backup._should_exclude(Path(p))] for p in exclude_cases])

# ── normalize_archive_parts ──
norm_cases = [
    "a/b/c", "./a", "a/./b", "a//b", "/abs", "C:/x", "C:\\x", "../x", "a/../b",
    "", ".", "a/", "a\\b", "\\\\server\\share", "a/b/", ".hermes/config.yaml",
]
out = []
for m in norm_cases:
    try:
        out.append([m, archive_safe.normalize_archive_parts(m)])
    except ValueError:
        out.append([m, "ERR"])
case("normalize_parts", out)

# ── profile_root_entry ──
case(
    "profile_root_entry",
    [
        [[], layout.profile_root_entry(())],
        [["x"], layout.profile_root_entry(("x",))],
        [["profiles", "coder", "cache", "a"], layout.profile_root_entry(("profiles", "coder", "cache", "a"))],
        [["profiles", "coder"], layout.profile_root_entry(("profiles", "coder"))],
        [["models", "x"], layout.profile_root_entry(("models", "x"))],
    ],
)

# ── import_skipped / import_member_rel ──
skip_cases = [
    "gateway_state.json", "gateway.pid", "sub/gateway.pid", "installs/x", "cache/x",
    "tools/x", "models/x", "a.db-wal", "state.db", "profiles/coder/installs/x",
    "config.yaml", "processes.json", "gateway.lock",
]
case("import_skipped", [[p, backup._import_skipped(p)] for p in skip_cases])
case(
    "import_member_rel",
    [
        ["_external/home/a.txt", "", list(backup._import_member_rel("_external/home/a.txt", ""))],
        [".hermes/config.yaml", ".hermes/", list(backup._import_member_rel(".hermes/config.yaml", ".hermes/"))],
        ["hermes/state.db", "hermes/", list(backup._import_member_rel("hermes/state.db", "hermes/"))],
        ["config.yaml", "", list(backup._import_member_rel("config.yaml", ""))],
        ["x/gateway.pid", "", list(backup._import_member_rel("x/gateway.pid", ""))],
        ["_external/a.db-wal", "", list(backup._import_member_rel("_external/a.db-wal", ""))],
    ],
)

# ── validate / detect_prefix (real zips) ──
def _make_zip(path, names):
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as zf:
        for n in names:
            zf.writestr(n, b"x")


def _validate(names):
    p = TMP / "v.zip"
    _make_zip(p, names)
    with zipfile.ZipFile(p) as zf:
        return list(restore._validate_backup_zip(zf))


case(
    "validate_zip",
    [
        [[], _validate([])],
        [["a.txt"], _validate(["a.txt"])],
        [["config.yaml"], _validate(["config.yaml"])],
        [["sub/.env"], _validate(["sub/.env"])],
        [["x/state.db"], _validate(["x/state.db"])],
        [["a.txt", "b/c.txt"], _validate(["a.txt", "b/c.txt"])],
    ],
)


def _prefix(names):
    p = TMP / "p.zip"
    _make_zip(p, names)
    with zipfile.ZipFile(p) as zf:
        return restore._detect_prefix(zf)


case(
    "detect_prefix",
    [
        [[], _prefix([])],
        [["config.yaml"], _prefix(["config.yaml"])],
        [[".hermes/config.yaml", ".hermes/state.db"], _prefix([".hermes/config.yaml", ".hermes/state.db"])],
        [["hermes/config.yaml", "hermes/x/y"], _prefix(["hermes/config.yaml", "hermes/x/y"])],
        [["a/config.yaml", "b/state.db"], _prefix(["a/config.yaml", "b/state.db"])],
        [["foo/bar", "foo/baz"], _prefix(["foo/bar", "foo/baz"])],
        [["x/", ".hermes/a"], _prefix(["x/", ".hermes/a"])],
    ],
)

# ── retention (real dirs) ──
def _names_in(d):
    return sorted(p.name for p in Path(d).iterdir())


ret = TMP / "ret"
ret.mkdir(exist_ok=True)
for n in ("b.zip", "a.zip", "c.zip"):
    (ret / n).write_bytes(b"x")
newest = backup._newest_first(ret, lambda p: p.suffix == ".zip")
case("newest_first", [p.name for p in newest])

for name in ("c.zip", "b.zip", "a.zip"):
    (ret / name).write_bytes(b"x")
paths = [ret / n for n in ("c.zip", "b.zip", "a.zip")]
before = {p.name for p in paths}
backup._prune_oldest(paths, 2, Path.unlink, "x")
case("prune_oldest", [n for n in ("c.zip", "b.zip", "a.zip") if n in before and n not in _names_in(ret)])
for name in ("c.zip", "b.zip"):
    (ret / name).write_bytes(b"x")
paths = [ret / n for n in ("c.zip", "b.zip")]
before = {p.name for p in paths}
backup._prune_oldest(paths, 0, Path.unlink, "x")
case("prune_oldest_keep0", [n for n in ("c.zip", "b.zip") if n in before and n not in _names_in(ret)])

pre = TMP / "pre"
pre.mkdir(exist_ok=True)
pre_names = [
    "pre-update-2026-12-09-010000.zip", "pre-update-2026-12-09-020000.zip",
    "pre-update-2026-12-09-030000.zip", "pre-update-2026-12-09-030000.incomplete.zip",
    "other.zip", "pre-update-2026-12-09-040000.ZIP",
]
for n in pre_names:
    (pre / n).write_bytes(b"x")
backup._prune_prefixed_zips(pre, "pre-update-", 2, "backup")
case("prune_prefixed", [n for n in sorted(pre_names, reverse=True) if n not in _names_in(pre)])
for n in pre_names:
    if not (pre / n).exists():
        (pre / n).write_bytes(b"x")
for n in ("pre-update-2026-12-09-010000.incomplete.zip", "pre-update-2026-12-09-020000.incomplete.zip"):
    (pre / n).write_bytes(b"x")
backup._prune_incomplete_zips(pre, "pre-update-", "backup")
case(
    "prune_incomplete",
    [n for n in sorted(pre_names + ["pre-update-2026-12-09-010000.incomplete.zip", "pre-update-2026-12-09-020000.incomplete.zip"], reverse=True) if n not in _names_in(pre)],
)
case(
    "preupdate_names",
    [
        backup._PRE_UPDATE_PREFIX + "2026-12-09-120000" + ".zip",
        backup._PRE_MIGRATION_PREFIX + "2026-12-09-120000" + ".zip",
        backup._PRE_UPDATE_PREFIX + "2026-12-09-120000" + backup._INCOMPLETE_ZIP_SUFFIX,
    ],
)

# ── is_zeroed (real files, force=True) ──
def _write(name, data):
    p = TMP / name
    p.write_bytes(data)
    return p


def _is_zeroed(p):
    return backup.is_zeroed_sqlite_file(p, force=True)


case(
    "is_zeroed",
    [
        ["null", False],  # Kotlin null-input case — Python me koi file nahi; neeche dekho
        ["empty", _is_zeroed(_write("z_empty", b""))],
        ["zeros100", _is_zeroed(_write("z_zeros", bytes(100)))],
        ["magic", _is_zeroed(_write("z_magic", MAGIC + bytes(84)))],
        ["garbage", _is_zeroed(_write("z_garbage", b"hello world, not sqlite"))],
        ["zeros_then_data", _is_zeroed(_write("z_mixed", bytes(99) + b"\x01"))],
    ],
)

# ── verify_sqlite_integrity (ek hi CASE — compare.py me tag unique hona chahiye) ──
verify_cases = []


def _vresult(r):
    return [r["valid"], r["message"], r["size"]]


missing = TMP / "missing.db"
_missing_msg = backup.verify_sqlite_integrity(missing)["message"].replace(str(missing), "<DB>")
verify_cases.append(["not_found", [False, _missing_msg, None]])
verify_cases.append(["too_small", _vresult(backup.verify_sqlite_integrity(_write("v_small", bytes(50))))])
verify_cases.append(["header_mismatch", _vresult(backup.verify_sqlite_integrity(_write("v_bad", b"\xff" * 16 + bytes(4984))))])
RETURN_NONE[0] = True
verify_cases.append(["header_unreadable", _vresult(backup.verify_sqlite_integrity(_write("v_noread", MAGIC + bytes(4984))))])
RETURN_NONE[0] = False
good = _write("v_good", MAGIC + bytes(4984))
verify_cases.append(["header_ok_no_pragma", _vresult(backup.verify_sqlite_integrity(good, run_pragma=False))])
_orig_query = backup._query_ro_sqlite


def _patch(fn):
    backup._query_ro_sqlite = fn


_patch(lambda path, fn: (["ok"], None))
verify_cases.append(["pragma_ok", _vresult(backup.verify_sqlite_integrity(good))])
_patch(lambda path, fn: (["*** in database main ***", "foo"], None))
verify_cases.append(["pragma_rows_bad", _vresult(backup.verify_sqlite_integrity(good))])
_patch(lambda path, fn: (None, sqlite3.DatabaseError("file is not a database")))
verify_cases.append(["pragma_db_error", _vresult(backup.verify_sqlite_integrity(good))])
_patch(lambda path, fn: (None, OSError("disk I/O error")))
verify_cases.append(["pragma_other_error", _vresult(backup.verify_sqlite_integrity(good))])
_patch(lambda path, fn: (None, None))
verify_cases.append(["huge_schema_ok", _vresult(backup.verify_sqlite_integrity(good, max_bytes=1000))])
_patch(lambda path, fn: (None, Exception("synthetic probe failure")))
verify_cases.append(["huge_schema_fail", _vresult(backup.verify_sqlite_integrity(good, max_bytes=1000))])
_patch(lambda path, fn: (None, sqlite3.DatabaseError("database disk image is malformed")))
verify_cases.append(["huge_schema_db_fail", _vresult(backup.verify_sqlite_integrity(good, max_bytes=1000))])
backup._query_ro_sqlite = _orig_query
case("verify_sqlite", verify_cases)

# ── manifest ──
manifest = {"file_count": 2, "total_size": 30, "files": {"a.txt": 10, "b.txt": 20}}
case("manifest_build", manifest)
parsed = json.loads('{"files": {"b.txt": 20, "a.txt": 10}, "total_size": 30, "file_count": 2}')
case("manifest_parse", {"file_count": parsed["file_count"], "total_size": parsed["total_size"], "files": parsed["files"]})
try:
    json.loads("{not json")
    bad = False
except Exception:
    bad = True
case("manifest_parse_bad", bad)
def _entry_safe(rel):
    try:
        archive_safe.normalize_archive_parts(rel)
        return True
    except ValueError:
        return False


case("manifest_entry_safe", [[rel, _entry_safe(rel)] for rel in ("a/b.txt", "../x", "/abs", "C:\\x", "a/./b", "a//b")])

# ── zip round-trip: kotlin.zip ko Python se padho; oracle.zip likho + padho ──
import hashlib


def _zip_entries(path):
    with zipfile.ZipFile(path) as zf:
        out = []
        for info in sorted(zf.infolist(), key=lambda i: i.filename):
            if info.is_dir():
                continue
            data = zf.read(info.filename)
            out.append([info.filename, hashlib.sha256(data).hexdigest()])
        return out


case("zip_roundtrip_kotlin", _zip_entries("kotlin.zip"))
oracle_entries = [
    ("config.yaml", b"model:\n  provider: x\n"),
    ("state.db", bytes(range(256))),
    ("sessions/a.json", b"{}"),
    ("sub/dir/file.txt", b"hello"),
]
with zipfile.ZipFile("oracle.zip", "w", zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
    for name, data in sorted(oracle_entries):
        zf.writestr(name, data)
case("zip_roundtrip_oracle", _zip_entries("oracle.zip"))

# ── collect (real _iter_backup_files, Kotlin jaisa tree) ──
root = TMP / "collect"
root.mkdir(parents=True, exist_ok=True)


def _put(rel, content):
    f = root / rel
    f.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(content, bytes):
        f.write_bytes(content)
    else:
        f.write_text(content)


_put("config.yaml", "model:\n  provider: x\n")
_put(".env", "OPENAI_API_KEY=x\n")
_put("state.db", MAGIC + bytes(84))
_put("state.db-wal", "wal")
_put("sessions/a.json", "{}")
_put("cron/jobs.json", "[]")
_put("skills/x/SKILL.md", "# x\n")
_put("skills/hermes-agent/nested.py", "x=1\n")
_put("backups/old.zip", "zip")
_put(".venv/lib/a.py", "x")
_put("cache/images/i.png", "png")
_put("cache/blobs/b.bin", "bin")
_put("models/m.bin", "m")
_put("profiles/coder/cache/images/p.png", "p")
_put("profiles/coder/cache/other/o.bin", "o")
_put("hermes-agent/code.py", "c")
_put("__pycache__/a.pyc", "pyc")
_put(".git/config", "git")
_put("node_modules/x.js", "js")
_put("checkpoints/c1", "c")
_put("state-snapshots/s.json", "s")
_put("browser-profiles/p/x", "x")
_put("gateway.pid", "1")
_put(".backup.lock", "")
_put("state.db.pre-update-emergency-1.bak", "bak")
_put("state.db.retired-wal-1-2", "retired-file")
_put("state.db.retired-wal-9-9/image.db", "img")
out_zip = root / "out.zip"
out_zip.write_bytes(b"")
for link, target in (("link_out", "/etc/hostname"), ("link_in", "config.yaml")):
    try:
        os.symlink(target, root / link)
    except OSError:
        pass
collected = sorted(str(rel) for _, rel in backup._iter_backup_files(root, out_zip))
case("collect_files", collected)
