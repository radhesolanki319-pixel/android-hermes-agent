#!/usr/bin/env python3
"""Self-update oracle — Kotlin vs Python reference.

Asal desktop updater (`hermes update`) git/docker/nix se update karta hai —
usme version-compare jaisa koi function hai hi nahi. Isliye:
- channel naam validation (`release_channels.validate_name`) ASAL function
  ke khilaf jaancha jata hai (true oracle);
- baaki sab (semver compare, build-N tags, asset selection, checksum,
  state machine, backup mode) ke liye oracle.py me wahi spec dobara likha
  hai jo `SelfUpdate.kt` ke docstring me darj hai (spec reference) — dono
  taraf ek hi niyam, alag implementation. Checksum ke liye `hashlib` (real).
Har case ka natija `CASE|<tag>|<json>` line me print hota hai; `compare.py`
ise Kotlin taraf se milata hai.
"""
import hashlib
import importlib.util
import json
import os
import re
import sys

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"
CLI = os.path.join(REPO, "hermes_cli")


def _load_real(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


channels = _load_real("hermes_cli.release_channels", os.path.join(CLI, "release_channels.py"))


def case(tag, v):
    print("CASE|%s|%s" % (tag, json.dumps(v, ensure_ascii=False)))


# ── semver (spec reference — semver.org §11) ──
SEMVER_RE = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+([0-9A-Za-z.-]+))?$")


def parse_semver(text):
    if text is None:
        return None
    m = SEMVER_RE.match(text.strip())
    if not m:
        return None
    pre = m.group(4) or ""
    if pre:
        for ident in pre.split("."):
            if not ident:
                return None
            if ident.isdigit() and len(ident) > 1 and ident.startswith("0"):
                return None
    return {
        "major": int(m.group(1)), "minor": int(m.group(2)), "patch": int(m.group(3)),
        "pre": pre.split(".") if pre else [], "build": m.group(5) or None,
    }


def cmp_semver(a, b):
    va, vb = parse_semver(a), parse_semver(b)
    if va is None or vb is None:
        return None
    for k in ("major", "minor", "patch"):
        if va[k] != vb[k]:
            return -1 if va[k] < vb[k] else 1
    pa, pb = va["pre"], vb["pre"]
    if not pa and not pb:
        return 0
    if not pa:
        return 1
    if not pb:
        return -1
    for x, y in zip(pa, pb):
        if x == y:
            continue
        xn, yn = x.isdigit(), y.isdigit()
        if xn and yn:
            return -1 if int(x) < int(y) else 1
        if xn:
            return -1
        if yn:
            return 1
        return -1 if x < y else 1
    return (len(pa) > len(pb)) - (len(pa) < len(pb))


chain = [
    "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta",
    "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0",
]
case(
    "semver_order",
    [[a, b, cmp_semver(a, b)] for a, b in zip(chain, chain[1:])] + [
        ["1.0.0+build.5", "1.0.0", cmp_semver("1.0.0+build.5", "1.0.0")],
        ["v1.2.3", "1.2.3", cmp_semver("v1.2.3", "1.2.3")],
        ["1.0.0-alpha", "1.0.0-alpha", cmp_semver("1.0.0-alpha", "1.0.0-alpha")],
        ["2.0.0", "1.9.9", cmp_semver("2.0.0", "1.9.9")],
        ["1.10.0", "1.9.0", cmp_semver("1.10.0", "1.9.0")],
        ["1.0.0-1", "1.0.0-alpha", cmp_semver("1.0.0-1", "1.0.0-alpha")],
        ["1.0.0-alpha.1", "1.0.0-alpha.beta", cmp_semver("1.0.0-alpha.1", "1.0.0-alpha.beta")],
    ],
)
case(
    "semver_invalid",
    [[t, parse_semver(t) is None] for t in
     ("1.2", "1.2.3.4", "1.0.0-01", "1.0.0-", "1.0.0-alpha..1", "abc", "", "1.0.0-00", "v", "1.2.x")],
)


def _fmt(v):
    if v is None:
        return None
    s = "%d.%d.%d" % (v["major"], v["minor"], v["patch"])
    if v["pre"]:
        s += "-" + ".".join(v["pre"])
    if v["build"]:
        s += "+" + v["build"]
    return s


case(
    "semver_parse",
    [
        ["v1.2.3-rc.1+build.5", _fmt(parse_semver("v1.2.3-rc.1+build.5"))],
        ["1.0.0", _fmt(parse_semver("1.0.0"))],
        [" 1.2.3 ", _fmt(parse_semver(" 1.2.3 "))],
    ],
)

# ── build tags ──
BUILD_RE = re.compile(r"^build-(\d+)$")


def parse_build(tag):
    if tag is None:
        return None
    m = BUILD_RE.match(tag.strip())
    return int(m.group(1)) if m else None


case(
    "build_number",
    [[t, parse_build(t)] for t in ("build-48371", "build-0", "build-x", "v1.2.3", " build-12 ", "build-007", "build-", "BUILD-5")],
)

# ── decide_update (spec reference — reason templates Kotlin jaisi) ──
def decide(version, build, tag, channel):
    if channel == "MAIN":
        return ["MAIN_CHANNEL_UNSUPPORTED", "main channel tracks the branch tip — not installable as an APK"]
    latest_build = parse_build(tag)
    if latest_build is not None:
        if build is None:
            return ["UNKNOWN", "installed build number unknown — record it after the first check"]
        if latest_build > build:
            return ["AVAILABLE", "build %d > installed build %d" % (latest_build, build)]
        return ["UP_TO_DATE", "installed build %d is current" % build]
    c = cmp_semver(version, tag)
    if c is None:
        return ["UNKNOWN", "cannot compare installed '%s' with tag '%s'" % ("null" if version is None else version, tag)]
    if c < 0:
        return ["AVAILABLE", "version %s > installed %s" % (tag, version)]
    return ["UP_TO_DATE", "installed %s is current" % version]


def _dec(version, build, tag, channel):
    d, reason = decide(version, build, tag, channel)
    return [version, build, tag, channel, d, reason]


case(
    "decide_update",
    [
        _dec(None, 100, "build-101", "STABLE"),
        _dec(None, 101, "build-101", "STABLE"),
        _dec(None, None, "build-101", "STABLE"),
        _dec("0.1.0", None, "0.2.0", "STABLE"),
        _dec("0.2.0", None, "0.1.0", "STABLE"),
        _dec("1.0.0", None, "1.0.0", "STABLE"),
        _dec("0.1.0", None, "nightly", "STABLE"),
        _dec(None, 100, "build-99", "STABLE"),
        _dec("0.1.0", None, "v0.2.0", "STABLE"),
        _dec("0.1.0", None, "build-5", "MAIN"),
        _dec(None, None, "0.2.0", "STABLE"),
        _dec("0.1.0", 100, "build-101", "CANARY"),
    ],
)

# ── asset selection ──
ASSETS = [
    ("app-arm64-v8a-debug.apk", 10000000, "https://example.com/a1"),
    ("app-armeabi-v7a-debug.apk", 9000000, "https://example.com/a2"),
    ("app-universal-debug.apk", 20000000, "https://example.com/a3"),
    ("app-x86_64-debug.apk", 11000000, "https://example.com/a4"),
    ("notes.txt", 100, "https://example.com/n"),
]


def select_asset(assets, abis):
    apks = [a for a in assets if a[0].lower().endswith(".apk")]
    if not apks:
        return None
    for abi in abis:
        for a in apks:
            if abi.lower() in a[0].lower():
                return a[0]
    for a in apks:
        if "universal" in a[0].lower():
            return a[0]
    return apks[0][0]


case(
    "select_asset",
    [
        [["arm64-v8a", "armeabi-v7a"], select_asset(ASSETS, ["arm64-v8a", "armeabi-v7a"])],
        [["x86_64"], select_asset(ASSETS, ["x86_64"])],
        [["mips"], select_asset(ASSETS, ["mips"])],
        [["mips"], select_asset([a for a in ASSETS if "universal" not in a[0]], ["mips"])],
        [["arm64-v8a"], select_asset([a for a in ASSETS if not a[0].endswith(".apk")], ["arm64-v8a"])],
        [["ARM64-V8A"], select_asset([("APP-ARM64-V8A-DEBUG.APK", 1, "u")], ["arm64-v8a"])],
    ],
)

# ── checksum (hashlib — real) ──
case(
    "checksum",
    [
        ["abc", hashlib.sha256(b"abc").hexdigest()],
        ["", hashlib.sha256(b"").hexdigest()],
        ["verify_ok", hashlib.sha256(b"abc").hexdigest() == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".lower()],
        ["verify_bad", hashlib.sha256(b"abc").hexdigest() == ("00" + "00" * 31).lower()],
        ["verify_null", False],
    ],
)

# ── channel validation (ASAL validate_name) ──
def _valid(v):
    if v is None:
        return False
    try:
        channels.validate_name(v)
        return True
    except Exception:
        return False


case(
    "channel_valid",
    [[t, _valid(t)] for t in (
        "stable", "canary-release", "a", "a-b-c-1", "Stable", "", "a" * 33, "a" * 32,
        "con", "prn", "aux", "nul", "com1", "com9", "lpt1", "lpt9", "com10", "lpt10",
        "a--b", "a-", "-a", "a_b", "a b", "a.b",
    )] + [[None, _valid(None)]],
)

# ── parseChannel + api URL (spec reference) ──
def parse_channel(value):
    if value is None or (isinstance(value, str) and value.lower() == "stable"):
        return ["STABLE", "stable"]
    low = value.lower()
    if low == "canary":
        return ["CANARY", "canary"]
    if low == "main":
        return ["MAIN", "main"]
    if _valid(value):
        return ["CUSTOM", value]
    return ["STABLE", None]


case(
    "parse_channel",
    [[v, parse_channel(v)[0], parse_channel(v)[1]] for v in
     (None, "stable", "STABLE", "canary", "CANARY", "main", "my-channel", "BAD NAME", "con")],
)
BASE = "https://api.github.com/repos/radhesolanki319-pixel/android-hermes-agent"
case(
    "releases_url",
    [
        ["STABLE", BASE + "/releases/latest"],
        ["CANARY", BASE + "/releases"],
        ["MAIN", None],
        ["CUSTOM", BASE + "/releases"],
    ],
)

# ── backup mode (spec reference) ──
def backup_mode(no_backup, force_backup, default):
    if no_backup:
        return "NONE"
    if force_backup:
        return "FULL"
    return default


case(
    "backup_mode",
    [
        [False, False, "QUICK", backup_mode(False, False, "QUICK")],
        [True, False, "QUICK", backup_mode(True, False, "QUICK")],
        [False, True, "QUICK", backup_mode(False, True, "QUICK")],
        [False, False, "FULL", backup_mode(False, False, "FULL")],
        [False, False, "NONE", backup_mode(False, False, "NONE")],
        [True, True, "QUICK", backup_mode(True, True, "QUICK")],
    ],
)

# ── state machine (spec reference) ──
TABLE = {
    ("IDLE", "START_CHECK"): "CHECKING",
    ("CHECKING", "FOUND_UPDATE"): "AVAILABLE",
    ("CHECKING", "NO_UPDATE"): "IDLE",
    ("CHECKING", "CHECK_FAILED"): "FAILED",
    ("AVAILABLE", "START_DOWNLOAD"): "DOWNLOADING",
    ("AVAILABLE", "RESET"): "IDLE",
    ("DOWNLOADING", "DOWNLOAD_DONE"): "READY",
    ("DOWNLOADING", "DOWNLOAD_FAILED"): "FAILED",
    ("READY", "START_INSTALL"): "INSTALLING",
    ("READY", "RESET"): "IDLE",
    ("INSTALLING", "INSTALL_DONE"): "DONE",
    ("INSTALLING", "INSTALL_FAILED"): "FAILED",
    ("FAILED", "RESET"): "IDLE",
    ("FAILED", "START_CHECK"): "CHECKING",
    ("DONE", "RESET"): "IDLE",
}


def transition(state, event):
    nxt = TABLE.get((state, event))
    if nxt is not None:
        return [state, event, nxt, None]
    return [state, event, state, "illegal transition: %s + %s" % (state, event)]


case(
    "transitions",
    [transition(s, e) for s, e in [
        ("IDLE", "START_CHECK"), ("CHECKING", "FOUND_UPDATE"), ("CHECKING", "NO_UPDATE"),
        ("CHECKING", "CHECK_FAILED"), ("AVAILABLE", "START_DOWNLOAD"), ("AVAILABLE", "RESET"),
        ("DOWNLOADING", "DOWNLOAD_DONE"), ("DOWNLOADING", "DOWNLOAD_FAILED"),
        ("READY", "START_INSTALL"), ("READY", "RESET"), ("INSTALLING", "INSTALL_DONE"),
        ("INSTALLING", "INSTALL_FAILED"), ("FAILED", "RESET"), ("FAILED", "START_CHECK"),
        ("DONE", "RESET"), ("IDLE", "FOUND_UPDATE"), ("READY", "DOWNLOAD_DONE"),
        ("DONE", "START_CHECK"), ("CHECKING", "START_DOWNLOAD"), ("IDLE", "RESET"),
    ]],
)
