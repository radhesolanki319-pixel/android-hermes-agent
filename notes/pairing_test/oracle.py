#!/usr/bin/env python3
"""Pairing oracle — asal `gateway/pairing.py` (PairingStore) vs Kotlin.

Asal module ko REAL import kiya jata hai (stubbed deps ke saath); Kotlin
side `Main.kt` wahi scenario wahi ghadi par chalata hai. CASE lines ka
structural compare (compare.py) hota hai.

Stubs: hermes_constants (temp home + get_hermes_dir ka legacy niyam),
utils (atomic_json_write 0600 + file_signature), hermes_cli.config
(.env mirror — in-memory dict), gateway.platforms._shared (scoped secret
= wahi dict), gateway.platform_registry (koi plugin env nahi),
gateway.run (koi live runner nahi). WhatsApp identity REAL module hai.

Ghadi: `time.time` ko fake clock se badla gaya hai (T0 se shuru, kadam
dar kadam badhta hai) — dono taraf wahi values.

Random cheezein (code, salt, hash, entry-id) CASE lines me kabhi seedha
nahi aati: code ki sirf shape (8 chars, alphabet), pending file dump me
entry-id keys `<id>` aur hash/salt `<hash>`/`<salt>` se badle jate hain.

Jaani hui seema (oracle ke bahar, header me likha hai):
- Allowlist mirror ka `.env` wala hissa Android me callback hai; oracle
  dono taraf ke mirror ko ek hi fake env dict par chalata hai (add/remove
  ke niyam asal `_sync_allowlist_*` jaise).
- Approved file me kharab (non-dict) entry par asal `list_approved`
  TypeError se crash karta hai (`**info`) — Kotlin use ignore karta hai
  (behtar vyavhaar); woh case oracle me nahi hai.
- Approve ke baad kharab approved entries: asal unhe file me bacha kar
  rakhta hai, Kotlin drop kar deta hai (loadJson sirf objects leta hai);
  woh case bhi oracle se bahar hai.
"""
import importlib.util
import json
import os
import sys
import tempfile
import time
from pathlib import Path

REPO = Path("/home/hatch/workspace/own-app-lab/sources/hermes/repo")
HOME = Path(tempfile.mkdtemp(prefix="pairing-oracle-home-"))
HOME2 = Path(tempfile.mkdtemp(prefix="pairing-oracle-home2-"))
HOME3 = Path(tempfile.mkdtemp(prefix="pairing-oracle-home3-"))
CURRENT_HOME = {"home": HOME}
CLOCK = {"now": 1_700_000_000.0}
ENV = {"TELEGRAM_ALLOWED_USERS": "111"}

_real_time = time.time
time.time = lambda: CLOCK["now"]


def legacy_has_content(path):
    try:
        st = path.lstat()
        if os.path.islink(path):
            st = path.stat()
    except FileNotFoundError:
        return False
    except OSError:
        return True
    import stat as _stat

    if not _stat.S_ISDIR(st.st_mode):
        return True
    try:
        next(path.iterdir())
    except StopIteration:
        return False
    except OSError:
        pass
    return True


def _mod(name, **attrs):
    import types

    m = types.ModuleType(name)
    for k, v in attrs.items():
        setattr(m, k, v)
    sys.modules[name] = m
    return m


def _hermes_dir(new_subpath, old_name, home=None):
    home = home or CURRENT_HOME["home"]
    old_path = home / old_name
    return old_path if legacy_has_content(old_path) else home / new_subpath


_mod(
    "hermes_constants",
    get_hermes_home=lambda: CURRENT_HOME["home"],
    get_default_hermes_root=lambda home=None: CURRENT_HOME["home"],
    get_hermes_dir=_hermes_dir,
)


def _atomic_json_write(path, data, indent=2, mode=None, ensure_ascii=False, fsync_dir=False, **kw):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name("." + path.stem + "_tmp")
    tmp.write_text(json.dumps(data, indent=indent, ensure_ascii=ensure_ascii), encoding="utf-8")
    if mode is not None:
        os.chmod(tmp, mode)
    os.replace(tmp, path)


_mod(
    "utils",
    atomic_json_write=_atomic_json_write,
    file_signature=lambda st: (st.st_mtime_ns, st.st_size, st.st_ino, st.st_ctime_ns),
)

_cli = _mod("hermes_cli")
_cli.__path__ = []
_mod(
    "hermes_cli.config",
    save_env_value=lambda k, v: ENV.__setitem__(k, v),
    remove_env_value=lambda k: ENV.pop(k, None),
)

_gw = _mod("gateway")
_gw.__path__ = [str(REPO / "gateway")]
_plats = _mod("gateway.platforms")
_plats.__path__ = [str(REPO / "gateway" / "platforms")]
_mod("gateway.platforms._shared", get_scoped_secret=lambda name, default="": ENV.get(name, default))


class _Registry:
    allowed_users_env = None

    def get(self, platform):
        return self


_mod("gateway.platform_registry", platform_registry=_Registry())
_mod("gateway.run", _gateway_runner_ref=lambda: None)


def _load_real(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


_load_real("gateway.whatsapp_identity", REPO / "gateway" / "whatsapp_identity.py")
pairing = _load_real("gateway.pairing", REPO / "gateway" / "pairing.py")

ALPHABET = pairing.ALPHABET


def case(tag, v):
    print("CASE|%s|%s" % (tag, json.dumps(v, ensure_ascii=False)))


def norm_pending(data):
    if not isinstance(data, dict):
        return data
    out = []
    for _k, v in data.items():
        if isinstance(v, dict):
            v = {
                kk: ("<hash>" if kk == "hash" else "<salt>" if kk == "salt" else vv)
                for kk, vv in v.items()
            }
        out.append(v)
    return out


def norm_value(v):
    if isinstance(v, dict):
        return {
            k: ("<hash>" if k == "hash" else "<salt>" if k == "salt" else norm_value(x))
            for k, x in v.items()
        }
    if isinstance(v, list):
        return [norm_value(x) for x in v]
    return v


def dump_store(home):
    out = {}
    for sub in ("platforms/pairing", "pairing"):
        d = Path(home) / sub
        if not d.exists():
            continue
        for p in sorted(d.glob("*.json")):
            rel = sub + "/" + p.name
            try:
                data = json.loads(p.read_text(encoding="utf-8-sig"))
            except Exception:
                data = "<bad json>"
            if p.name.endswith("-pending.json"):
                out[rel] = norm_pending(data)
            else:
                out[rel] = norm_value(data)
    return out


def code_shape(code):
    if code is None:
        return None
    return [len(code) == 8, all(c in ALPHABET for c in code)]


def pending_shape(entries):
    return [
        [
            e.get("platform"),
            e.get("request_id", "")[:0] + ("<reqid>" if len(e.get("request_id", "")) == 16 and all(c in "0123456789abcdef" for c in e.get("request_id", "").lower()) else e.get("request_id", "")),
            e.get("user_id"),
            e.get("user_name"),
            e.get("age_minutes"),
        ]
        for e in entries
    ]


def approved_shape(entries):
    return [[e.get("platform"), e.get("user_id"), e.get("user_name")] for e in entries]


def main():
    T0 = 1_700_000_000.0
    # s01 — constants.
    case("s01_consts", [
        pairing.ALPHABET, pairing.CODE_LENGTH, pairing.CODE_TTL_SECONDS,
        pairing.RATE_LIMIT_SECONDS, pairing.LOCKOUT_SECONDS,
        pairing.MAX_PENDING_PER_PLATFORM, pairing.MAX_FAILED_ATTEMPTS,
        pairing.DECLINE_DEDUPE_SECONDS,
        [[k, v] for k, v in sorted(pairing._PLATFORM_ALLOWLIST_ENV.items())],
    ])
    # s02 — looks_like_request_id.
    vals = ["abcdef0123456789", "ABCDEF0123456789", "abc", "abcdef012345678",
            "abcdef01234567890", "abcdef012345678g", "", "ABCDEFGH"]
    case("s02_reqid", [pairing.PairingStore.looks_like_request_id(v) for v in vals])

    store = pairing.PairingStore()
    # s03 — generate + pending.
    code = store.generate_code("telegram", "u1", "Alice")
    case("s03_gen", code_shape(code))
    case("s03_pending", pending_shape(store.list_pending("telegram")))
    case("s03_dump", dump_store(HOME))
    # s04 — approve code.
    res = store.approve_code("telegram", code)
    case("s04_approve", [res["user_id"], res["user_name"]] if res else None)
    case("s04_is_approved", store.is_approved("telegram", "u1"))
    case("s04_list_approved", approved_shape(store.list_approved("telegram")))
    case("s04_pending", pending_shape(store.list_pending("telegram")))
    case("s04_env", ENV)
    case("s04_dump", dump_store(HOME))
    # s05 — dobara wahi code.
    case("s05_reapprove", store.approve_code("telegram", code))
    case("s05_dump", dump_store(HOME))
    # s06 — rate limit.
    case("s06_gen_limited", store.generate_code("telegram", "u1", "Alice"))
    CLOCK["now"] += 601
    code2 = store.generate_code("telegram", "u1", "Alice")
    case("s06_gen_after", code_shape(code2))
    # s07 — max pending 3.
    d = [store.generate_code("discord", "d%d" % i, "") for i in (1, 2, 3)]
    case("s07_three", [code_shape(c) for c in d])
    case("s07_fourth", store.generate_code("discord", "d4", ""))
    case("s07_pending", pending_shape(store.list_pending("discord")))
    # s08 — lockout (5 galat).
    scode = store.generate_code("slack", "s1", "")
    wrong = [store.approve_code("slack", "AAAAAAAA") for _ in range(5)]
    case("s08_wrong5", wrong)
    case("s08_locked", store._is_locked_out("slack"))
    lims = store._load_json(store._rate_limit_path())
    case("s08_remaining", max(0, int(lims.get("_lockout:slack", 0) - CLOCK["now"])) // 60)
    case("s08_correct_locked", store.approve_code("slack", scode))
    CLOCK["now"] += 3600  # bilkul lockout khatm (T0+4201): code bhi <= TTL par bacha hai
    res8 = store.approve_code("slack", scode)
    case("s08_correct_after", [res8["user_id"], res8["user_name"]] if res8 else None)
    case("s08_locked_after", store._is_locked_out("slack"))
    # s09 — approve_request.
    gcode = store.generate_code("signal", "g1", "")
    pend = store.list_pending("signal")
    rid = pend[0]["request_id"]
    res9 = store.approve_request("signal", rid)
    case("s09_by_reqid", [res9["user_id"], res9["user_name"]] if res9 else None)
    case("s09_again", store.approve_request("signal", rid))
    case("s09_garbage", [store.approve_request("signal", "0" * 16) for _ in range(3)])
    case("s09_locked", store._is_locked_out("signal"))
    # s10 — expiry.
    ecode = store.generate_code("email", "e1", "")
    CLOCK["now"] += 3601
    case("s10_expired_approve", store.approve_code("email", ecode))
    case("s10_pending", pending_shape(store.list_pending("email")))
    # s11 — legacy plaintext entry.
    mpath = Path(HOME) / "platforms" / "pairing" / "matrix-pending.json"
    mpath.parent.mkdir(parents=True, exist_ok=True)
    mpath.write_text(json.dumps({"legacy1": {"user_id": "old", "user_name": "", "created_at": CLOCK["now"]}}), encoding="utf-8")
    case("s11_legacy_list", pending_shape(store.list_pending("matrix")))
    case("s11_legacy_approve", store.approve_code("matrix", "XXXXXXXX"))
    CLOCK["now"] += 3601
    case("s11_pruned", pending_shape(store.list_pending("matrix")))
    # s12 — revoke (telegram u1, s04 se approved; mirror se ENV wapas "111").
    case("s12_revoke", store.revoke("telegram", "u1"))
    case("s12_is_approved", store.is_approved("telegram", "u1"))
    case("s12_revoke_again", store.revoke("telegram", "u1"))
    case("s12_env", ENV)
    # s13 — decline.
    case("s13_before", store.has_recent_decline("matrix", "m1"))
    store.record_decline("matrix", "m1")
    case("s13_after", store.has_recent_decline("matrix", "m1"))
    CLOCK["now"] += 86399
    case("s13_23h59", store.has_recent_decline("matrix", "m1"))
    CLOCK["now"] += 2
    case("s13_24h", store.has_recent_decline("matrix", "m1"))
    # s14 — WhatsApp aliases (lid-mapping files).
    sdir = Path(HOME) / "platforms" / "whatsapp" / "session"
    sdir.mkdir(parents=True, exist_ok=True)
    (sdir / "lid-mapping-6012.json").write_text('"15551234567"', encoding="utf-8")
    (sdir / "lid-mapping-15551234567_reverse.json").write_text('"6012"', encoding="utf-8")
    wcode = store.generate_code("whatsapp", "6012:47@s.whatsapp.net", "W")
    case("s14_gen", code_shape(wcode))
    case("s14_pending", pending_shape(store.list_pending("whatsapp")))
    res14 = store.approve_code("whatsapp", wcode)
    case("s14_approve", [res14["user_id"], res14["user_name"]] if res14 else None)
    case("s14_alias_jid", store.is_approved("whatsapp", "15551234567"))
    case("s14_alias_plus", store.is_approved("whatsapp", "+6012"))
    case("s14_alias_no", store.is_approved("whatsapp", "9999"))
    case("s14_list", approved_shape(store.list_approved("whatsapp")))
    # s15 — junk entries: raw count (clear_pending + max-pending).
    spath = Path(HOME) / "platforms" / "pairing" / "slack-pending.json"
    spath.write_text(json.dumps({"junk": "notanobject", "alsojunk": 42}), encoding="utf-8")
    case("s15_clear_junk", store.clear_pending("slack"))
    smpath = Path(HOME) / "platforms" / "pairing" / "sms-pending.json"
    smpath.write_text(json.dumps({
        "l1": {"user_id": "a", "created_at": CLOCK["now"]},
        "l2": {"user_id": "b", "created_at": CLOCK["now"]},
        "l3": {"user_id": "c", "created_at": CLOCK["now"]},
    }), encoding="utf-8")
    case("s15_gen_legacy_full", code_shape(store.generate_code("sms", "s9", "")))
    case("s15_dump", dump_store(HOME))
    # s16 — migration (alag homes; CURRENT_HOME badlo).
    ldir = HOME2 / "pairing"
    ldir.mkdir(parents=True, exist_ok=True)
    (ldir / "telegram-approved.json").write_text(
        json.dumps({"u9": {"user_name": "Nia", "approved_at": 1000.0}}), encoding="utf-8")
    ndir = HOME2 / "platforms" / "pairing"
    ndir.mkdir(parents=True, exist_ok=True)
    (ndir / "telegram-approved.json").write_text(
        json.dumps({"u8": {"user_name": "Otto", "approved_at": 1000.0}}), encoding="utf-8")
    CURRENT_HOME["home"] = HOME2
    store2 = pairing.PairingStore()
    case("s16_merged", approved_shape(store2.list_approved("telegram")))
    case("s16_dump", dump_store(HOME2))
    ldir3 = HOME3 / "pairing"
    ldir3.mkdir(parents=True, exist_ok=True)
    (ldir3 / "telegram-approved.json").write_text(
        json.dumps({"u8": {"user_name": "OLD", "approved_at": 1000.0}}), encoding="utf-8")
    ndir3 = HOME3 / "platforms" / "pairing"
    ndir3.mkdir(parents=True, exist_ok=True)
    (ndir3 / "telegram-approved.json").write_text(
        json.dumps({"u8": {"user_name": "NEW", "approved_at": 1000.0}}), encoding="utf-8")
    CURRENT_HOME["home"] = HOME3
    store3 = pairing.PairingStore()
    case("s16_conflict", approved_shape(store3.list_approved("telegram")))
    case("s16_conflict_dump", dump_store(HOME3))
    CURRENT_HOME["home"] = HOME
    # s17 — malformed files.
    apath = Path(HOME) / "platforms" / "pairing" / "telegram-approved.json"
    apath.write_text("[1,2]", encoding="utf-8")
    case("s17_approved_array", approved_shape(store.list_approved("telegram")))
    ppath = Path(HOME) / "platforms" / "pairing" / "telegram-pending.json"
    ppath.write_text("{bad json", encoding="utf-8")
    case("s17_pending_bad", pending_shape(store.list_pending("telegram")))
    case("s17_dump", dump_store(HOME))
    # s18 — NBSP whitespace in code (Python split() todta hai).
    ncode = store.generate_code("telegram", "u2", "Bee")
    spaced = "\u00a0".join(list(ncode))
    res18 = store.approve_code("telegram", spaced)
    case("s18_nbsp", [res18["user_id"], res18["user_name"]] if res18 else None)


if __name__ == "__main__":
    main()
