#!/usr/bin/env python3
"""Chronos oracle — asal Python (plugins/cron_providers/chronos/) vs Kotlin.

CASE lines: `CASE|<tag>|<json>` — compare.py structural compare karta hai.
- client:<id>: REAL NasCronClient + scripted fake `requests`.
- sched:<id>: REAL ChronosCronScheduler + fake cron.jobs / fake requests /
  fake executions / fake config (temp HERMES_HOME nahi chahiye — config
  stub hai; jobs store in-memory fake hai).
- verify:<id>: REAL verify_nas_fire_token + PyJWT-minted tokens (RSA/EC
  keys openssl se); tokens.json Kotlin ke liye bhi likha jata hai.

Stubs: `cron.scheduler_provider` REAL hai (stdlib-only, file se load);
`cron.jobs`, `cron.scheduler`, `cron.executions`, `agent.memory_provider`,
`hermes_cli.auth`, `hermes_cli.config`, `requests` — fake modules.
"""
import copy
import importlib.util
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

REPO = Path("/home/hatch/workspace/own-app-lab/sources/hermes/repo")
CHRONOS_DIR = REPO / "plugins" / "cron_providers" / "chronos"
sys.path.insert(0, str(REPO))
sys.path.insert(0, str(CHRONOS_DIR.parent))

TMP = Path(tempfile.mkdtemp(prefix="chronos-oracle-"))
os.environ["HERMES_HOME"] = str(TMP)

NOW = int(time.time())
PORTAL = "https://portal.example.com"
CALLBACK = "https://agent.example.com/api/cron/fire"


def case(tag, value):
    print(f"CASE|{tag}|{json.dumps(value, ensure_ascii=False, sort_keys=True)}")


# ── fake requests ────────────────────────────────────────────────────
class FakeResponse:
    def __init__(self, status, text):
        self.status_code = status
        self.text = text
        self.content = text.encode("utf-8")

    def json(self):
        return json.loads(self.text)


class FakeRequests:
    """Scripted responses: list of ('ok', status, text) / ('raise', msg)."""

    def __init__(self):
        self.script = []
        self.calls = []

    def reset(self, script):
        self.script = list(script)
        self.calls = []

    def request(self, method, url, headers=None, timeout=None, **kwargs):
        self.calls.append({"method": method, "url": url, "headers": dict(headers or {}),
                           "json": kwargs.get("json"), "params": kwargs.get("params")})
        if not self.script:
            raise AssertionError(f"no scripted response for {method} {url}")
        kind, *rest = self.script.pop(0)
        if kind == "raise":
            raise ConnectionError(rest[0])
        return FakeResponse(rest[0], rest[1])


FAKE_REQUESTS = FakeRequests()


class FakeRequestsModule:
    def request(self, *a, **k):
        return FAKE_REQUESTS.request(*a, **k)

    class ConnectionError(Exception):
        pass


sys.modules["requests"] = FakeRequestsModule()

# ── fake config / auth / cron modules ────────────────────────────────
CONFIG = {"cron": {"chronos": {"portal_url": PORTAL, "callback_url": CALLBACK}}}


class FakeConfigModule:
    def load_config(self):
        return copy.deepcopy(CONFIG)

    def cfg_get(self, cfg, *keys, default=""):
        cur = cfg
        for k in keys:
            if not isinstance(cur, dict) or k not in cur:
                return default
            cur = cur[k]
        return cur


sys.modules["hermes_cli"] = type(sys)("hermes_cli")
sys.modules["hermes_cli"].__path__ = []
sys.modules["hermes_cli.config"] = FakeConfigModule()


class FakeAuthModule:
    def __init__(self):
        self.token = "tok-123"
        self.state = {"access_token": "tok-123"}

    def resolve_nous_access_token(self):
        if self.token is None:
            raise RuntimeError("no nous token")
        return self.token

    def get_provider_auth_state(self, name):
        return dict(self.state) if name == "nous" else {}


FAKE_AUTH = FakeAuthModule()
sys.modules["hermes_cli.auth"] = FAKE_AUTH

JOBS = {}


class FakeJobsModule:
    def load_jobs(self):
        return [copy.deepcopy(j) for j in JOBS.values()]

    def get_job(self, job_id):
        j = JOBS.get(job_id)
        return copy.deepcopy(j) if j else None


sys.modules["cron"] = type(sys)("cron")
sys.modules["cron"].__path__ = []
sys.modules["cron.jobs"] = FakeJobsModule()

RUN_ONE_JOB_CALLS = []


class FakeSchedulerModule:
    def run_one_job(self, claimed_job, adapters=None, loop=None, cancel_event=None):
        RUN_ONE_JOB_CALLS.append(copy.deepcopy(claimed_job))
        return None


sys.modules["cron.scheduler"] = FakeSchedulerModule()

RECOVER_CALLS = []


class FakeExecutionsModule:
    def recover_interrupted_executions(self):
        RECOVER_CALLS.append(True)
        return 2


sys.modules["cron.executions"] = FakeExecutionsModule()

SPAWN_CALLS = []


class FakeThread:
    def start(self):
        pass


class FakeMemoryProviderModule:
    def spawn_context_thread(self, target, name=None, args=(), kwargs=None):
        SPAWN_CALLS.append(name)
        return FakeThread()


sys.modules["agent"] = type(sys)("agent")
sys.modules["agent"].__path__ = []
sys.modules["agent.memory_provider"] = FakeMemoryProviderModule()

# ── real scheduler_provider (stdlib-only, file se load) ─────────────
_spec = importlib.util.spec_from_file_location(
    "cron.scheduler_provider", REPO / "cron" / "scheduler_provider.py")
_real_provider = importlib.util.module_from_spec(_spec)
sys.modules["cron.scheduler_provider"] = _real_provider
_spec.loader.exec_module(_real_provider)

# ── real chronos modules ─────────────────────────────────────────────
import chronos as chronos_pkg  # noqa: E402
from chronos import _nas_client as nas_client_mod  # noqa: E402
from chronos import verify as verify_mod  # noqa: E402

NasCronClient = nas_client_mod.NasCronClient
NasCronClientError = nas_client_mod.NasCronClientError
ChronosCronScheduler = chronos_pkg.ChronosCronScheduler


def b64url(data: bytes) -> str:
    import base64
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def main():
    # ══ A. NasCronClient ══
    def client_case(cid, script, fn, portal=PORTAL):
        FAKE_REQUESTS.reset(script)
        client = NasCronClient(portal)
        try:
            result = fn(client)
            case(f"client:{cid}", {"ok": True, "result": result, "calls": FAKE_REQUESTS.calls})
        except NasCronClientError as e:
            case(f"client:{cid}", {"ok": False,
                                   "error": {"message": str(e), "status": e.status,
                                             "error_code": e.error_code,
                                             "identity_rejected": e.identity_rejected},
                                   "calls": FAKE_REQUESTS.calls})
        except Exception as e:  # noqa: BLE001
            case(f"client:{cid}", {"ok": False, "error": {"message": f"EXC {type(e).__name__}: {e}"},
                                   "calls": FAKE_REQUESTS.calls})

    client_case("provision-ok", [("ok", 200, '{"schedule_id": "sch-1"}')],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:2026-12-10T01:00:00Z"))
    client_case("provision-403-invalid-client", [("ok", 403, '{"error": "invalid_client"}')],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:x"))
    client_case("provision-500", [("ok", 500, '{"error": "server_busy"}')],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:x"))
    client_case("provision-500-text", [("ok", 500, "oops")],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:x"))
    client_case("provision-transport", [("raise", "boom")],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:x"))
    client_case("cancel-ok", [("ok", 200, "{}")], lambda c: c.cancel(job_id="job1"))
    client_case("list-ok", [("ok", 200, '{"armed": [{"job_id": "a", "fire_at": "2026-12-10T01:00:00Z", "schedule_id": "s1"}, {"fire_at": "2026-12-10T02:00:00Z"}, {"job_id": "b"}]}')],
                lambda c: c.list_armed())
    client_case("list-nondict", [("ok", 200, "[1, 2]")], lambda c: c.list_armed())
    client_case("provision-empty-200", [("ok", 200, "")],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:x"))
    client_case("provision-badjson-200", [("ok", 200, "{bad")],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:x"))
    client_case("trailing-slash", [("ok", 200, "{}")],
                lambda c: c.provision(job_id="job1", fire_at="2026-12-10T01:00:00Z",
                                      agent_callback_url=CALLBACK, dedup_key="job1:x"),
                portal=PORTAL + "/")

    # ══ B. Scheduler ══
    def fresh_jobs():
        JOBS.clear()
        JOBS.update({
            "job1": {"id": "job1", "enabled": True, "next_run_at": "2026-12-10T01:00:00Z", "state": "scheduled"},
            "job2": {"id": "job2", "enabled": True, "next_run_at": "2026-12-10T02:00:00Z", "state": "paused"},
            "job3": {"id": "job3", "enabled": True, "next_run_at": None, "state": "scheduled"},
            "job4": {"id": "job4", "enabled": False, "next_run_at": "2026-12-10T03:00:00Z", "state": "scheduled"},
        })

    def sched_case(sid, script, fn):
        FAKE_REQUESTS.reset(script)
        RUN_ONE_JOB_CALLS.clear()
        RECOVER_CALLS.clear()
        SPAWN_CALLS.clear()
        sched = ChronosCronScheduler()
        try:
            out = fn(sched)
            case(f"sched:{sid}", {"ok": True, "out": out, "calls": FAKE_REQUESTS.calls,
                                  "armed": dict(sched._armed),
                                  "identity_rejected": sched._identity_rejected,
                                  "run_one_job": RUN_ONE_JOB_CALLS,
                                  "recover_calls": len(RECOVER_CALLS),
                                  "spawn_calls": SPAWN_CALLS})
        except Exception as e:  # noqa: BLE001
            case(f"sched:{sid}", {"ok": False, "error": f"{type(e).__name__}: {e}",
                                  "calls": FAKE_REQUESTS.calls,
                                  "armed": dict(sched._armed),
                                  "identity_rejected": sched._identity_rejected})

    import threading as _th
    fresh_jobs()
    sched_case("is-available-true", [], lambda s: s.is_available())
    FAKE_AUTH.state = {}
    sched_case("is-available-no-token", [], lambda s: s.is_available())
    FAKE_AUTH.state = {"access_token": "tok-123"}
    CONFIG["cron"]["chronos"]["callback_url"] = ""
    sched_case("is-available-no-callback", [], lambda s: s.is_available())
    CONFIG["cron"]["chronos"]["callback_url"] = CALLBACK

    fresh_jobs()
    sched_case("start-arms-job1", [("ok", 200, '{"armed": []}'), ("ok", 200, '{}')],
               lambda s: (s.start(_th.Event()), None)[1])
    fresh_jobs()
    sched_case("reconcile-warm-noop", [("ok", 200, '{"armed": []}'), ("ok", 200, '{}')],
               lambda s: (s.start(_th.Event()), s.reconcile(), None)[2])
    fresh_jobs()
    sched_case("register-job5", [("ok", 200, '{}')],
               lambda s: s.register_job({"id": "job5", "enabled": True,
                                        "next_run_at": "2026-12-10T04:00:00Z", "state": "scheduled"}))
    fresh_jobs()
    # start() ke baad _armed warm hai — orphan test ke liye thanda scheduler:
    fresh_jobs()
    FAKE_REQUESTS.reset([("ok", 200, '{"armed": [{"job_id": "job1", "fire_at": "2026-12-10T01:00:00Z"}, {"job_id": "jobX", "fire_at": "2026-12-10T09:00:00Z"}]}'),
                         ("ok", 200, '{}')])
    _s = ChronosCronScheduler()
    _s.reconcile()
    case("sched:reconcile-cold-orphan", {"ok": True, "out": None, "calls": FAKE_REQUESTS.calls,
                                         "armed": dict(_s._armed),
                                         "identity_rejected": _s._identity_rejected,
                                         "run_one_job": [], "recover_calls": 0, "spawn_calls": []})
    fresh_jobs()
    FAKE_REQUESTS.reset([("ok", 403, '{"error": "invalid_client"}')])
    _s2 = ChronosCronScheduler()
    try:
        _s2.register_job({"id": "job6", "enabled": True, "next_run_at": "2026-12-10T06:00:00Z", "state": "scheduled"})
        err = None
    except Exception as e:  # noqa: BLE001
        err = f"{type(e).__name__}: {e}"
    case("sched:identity-rejected", {"ok": True, "out": err, "calls": FAKE_REQUESTS.calls,
                                      "armed": dict(_s2._armed),
                                      "identity_rejected": _s2._identity_rejected,
                                      "run_one_job": [], "recover_calls": 0, "spawn_calls": []})
    # reject ke baad dobara arm ki koshish — koi NAS call nahi honi chahiye:
    n_before = len(FAKE_REQUESTS.calls)
    _s2.register_job({"id": "job7", "enabled": True, "next_run_at": "2026-12-10T07:00:00Z", "state": "scheduled"})
    case("sched:after-reject-noop", {"ok": True, "out": None,
                                     "calls": FAKE_REQUESTS.calls[n_before:],
                                     "armed": dict(_s2._armed),
                                     "identity_rejected": _s2._identity_rejected,
                                     "run_one_job": [], "recover_calls": 0, "spawn_calls": []})
    # fallback spawn: start() ke baad 403 aaye toh built-in ticker ko wapas do:
    JOBS.clear()
    FAKE_REQUESTS.reset([("ok", 200, '{"armed": []}'),
                         ("ok", 403, '{"error": "invalid_client"}')])
    RUN_ONE_JOB_CALLS.clear()
    RECOVER_CALLS.clear()
    SPAWN_CALLS.clear()
    _s4 = ChronosCronScheduler()
    _s4.start(_th.Event())
    _s4.register_job({"id": "job6", "enabled": True, "next_run_at": "2026-12-10T06:00:00Z", "state": "scheduled"})
    case("sched:reject-fallback-spawn", {"ok": True, "out": None, "calls": FAKE_REQUESTS.calls,
                                         "armed": dict(_s4._armed),
                                         "identity_rejected": _s4._identity_rejected,
                                         "run_one_job": [], "recover_calls": len(RECOVER_CALLS),
                                         "spawn_calls": SPAWN_CALLS})
    fresh_jobs()
    JOBS["job1"]["next_run_at"] = "2026-12-10T05:00:00Z"
    FAKE_REQUESTS.reset([("ok", 200, '{}')])
    RUN_ONE_JOB_CALLS.clear()
    _s3 = ChronosCronScheduler()
    ran = _s3.fire_claimed({"id": "job1", "enabled": True,
                            "next_run_at": "2026-12-10T05:00:00Z", "state": "scheduled"})
    case("sched:fire-claimed-rearm", {"ok": True, "out": ran, "calls": FAKE_REQUESTS.calls,
                                      "armed": dict(_s3._armed),
                                      "identity_rejected": _s3._identity_rejected,
                                      "run_one_job": RUN_ONE_JOB_CALLS,
                                      "recover_calls": 0, "spawn_calls": []})

    # ══ C. Verify (tokens + JWKS server) ══
    run_verify_cases()


def _openssl(*args):
    return subprocess.run(["openssl", *args], capture_output=True, text=True, check=True)


def _b64url_int(n: int) -> str:
    raw = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return b64url(raw)


def run_verify_cases():
    import jwt  # PyJWT (pip se lagaya)

    work = TMP / "keys"
    work.mkdir(exist_ok=True)
    _openssl("genrsa", "-out", str(work / "rsa.pem"), "2048")
    _openssl("rsa", "-in", str(work / "rsa.pem"), "-pubout", "-out", str(work / "rsa.pub"))
    _openssl("ecparam", "-genkey", "-name", "prime256v1", "-noout", "-out", str(work / "ec.pem"))
    _openssl("ec", "-in", str(work / "ec.pem"), "-pubout", "-out", str(work / "ec.pub"))

    rsa_priv = (work / "rsa.pem").read_text()
    rsa_pub_pem = (work / "rsa.pub").read_text()
    ec_priv = (work / "ec.pem").read_text()
    ec_pub_pem = (work / "ec.pub").read_text()

    modulus_hex = _openssl("rsa", "-pubin", "-in", str(work / "rsa.pub"),
                           "-modulus", "-noout").stdout.strip().split("=", 1)[1]
    modulus_hex = modulus_hex.replace(":", "").replace("\n", "").replace(" ", "").strip()
    jwks = {"keys": [{
        "kty": "RSA", "kid": "test-rsa-1", "use": "sig", "alg": "RS256",
        "n": _b64url_int(int(modulus_hex, 16)), "e": _b64url_int(65537),
    }]}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path == "/jwks.json":
                body = json.dumps(jwks).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            else:
                self.send_response(404)
                self.end_headers()

        def log_message(self, *a):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    jwks_url = f"http://127.0.0.1:{port}/jwks.json"

    aud = "hermes-cron"
    iss = "https://portal.example.com"

    def mint(key, alg, **claims):
        payload = {"aud": aud, "exp": NOW + 600, "purpose": "cron_fire", "iss": iss}
        payload.update(claims)
        return jwt.encode(payload, key, algorithm=alg, headers={"kid": "test-rsa-1"})

    tokens = {}

    def vcase(cid, token, jwks_or_key, issuer=iss, leeway=30):
        claims = verify_mod.verify_nas_fire_token(
            token=token, expected_audience=aud, jwks_or_key=jwks_or_key,
            issuer=issuer, leeway_seconds=leeway)
        case(f"verify:{cid}", {"ok": claims is not None, "claims": claims})
        tokens[cid] = {"token": token, "audience": aud, "jwks_or_key": jwks_or_key,
                       "issuer": issuer, "leeway": leeway, "now": NOW,
                       "jwks_json": json.dumps(jwks)}

    vcase("rs256-pem-ok", mint(rsa_priv, "RS256"), rsa_pub_pem)
    vcase("rs256-jwks-ok", mint(rsa_priv, "RS256"), jwks_url)
    vcase("rs256-jwks-wrongkid", jwt.encode(
        {"aud": aud, "exp": NOW + 600, "purpose": "cron_fire", "iss": iss},
        rsa_priv, algorithm="RS256", headers={"kid": "unknown-kid"}), jwks_url)
    vcase("rs256-wrong-aud", mint(rsa_priv, "RS256", aud="other"), rsa_pub_pem)
    vcase("rs256-expired", mint(rsa_priv, "RS256", exp=NOW - 40), rsa_pub_pem)
    vcase("rs256-exp-leeway", mint(rsa_priv, "RS256", exp=NOW - 5), rsa_pub_pem)
    vcase("rs256-nbf-future", mint(rsa_priv, "RS256", nbf=NOW + 120), rsa_pub_pem)
    vcase("rs256-no-purpose", jwt.encode(
        {"aud": aud, "exp": NOW + 600, "iss": iss}, rsa_priv, algorithm="RS256",
        headers={"kid": "test-rsa-1"}), rsa_pub_pem)
    vcase("rs256-wrong-purpose", mint(rsa_priv, "RS256", purpose="other"), rsa_pub_pem)
    vcase("hs256-reject", jwt.encode(
        {"aud": aud, "exp": NOW + 600, "purpose": "cron_fire", "iss": iss},
        "secret", algorithm="HS256"), rsa_pub_pem)
    good = mint(rsa_priv, "RS256")
    bad = good.rsplit(".", 1)[0] + ".AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    vcase("rs256-badsig", bad, rsa_pub_pem)
    vcase("rs256-noexp", jwt.encode(
        {"aud": aud, "purpose": "cron_fire", "iss": iss}, rsa_priv, algorithm="RS256",
        headers={"kid": "test-rsa-1"}), rsa_pub_pem)
    vcase("rs256-iss-mismatch", mint(rsa_priv, "RS256", iss="https://evil.example.com"), rsa_pub_pem)
    vcase("rs256-no-key", mint(rsa_priv, "RS256"), None)
    vcase("rs256-empty-token", "", rsa_pub_pem)
    vcase("es256-pem-ok", mint(ec_priv, "ES256"), ec_pub_pem)
    vcase("rs256-aud-list", mint(rsa_priv, "RS256", aud=["hermes-cron", "other"]), rsa_pub_pem)

    Path("tokens.json").write_text(json.dumps(tokens, ensure_ascii=False), encoding="utf-8")
    server.shutdown()


if __name__ == "__main__":
    main()
