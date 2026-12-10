#!/usr/bin/env python3
"""Browser providers oracle — asal Python providers (plugins/browser/) vs Kotlin.

Stubbed: `requests` (scripted responses + call log), `agent.secret_scope`
(dict-backed get_secret), `agent.browser_provider` (minimal ABC),
`tools.managed_tool_gateway` (dict-backed), `tools.tool_backend_helpers`
(real `selection_error` source exec'd from the file + dict-backed
read_selection/managed_nous_tools_enabled). Real: `plugins/browser/_common.py`
aur teenon provider.py.

CASE lines: `CASE|<tag>|<canonical JSON>` (keys sorted). Random UUIDs
(session_name suffix, idempotency key) normalize hote hain.
"""
import json
import re
import sys
import types

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"
sys.path.insert(0, REPO)


# ---------------------------------------------------------------------------
# requests stub
# ---------------------------------------------------------------------------
class FakeResponse:
    def __init__(self, status, text="", json_data=None, headers=None):
        self.status_code = status
        # Asli server par text hi raw JSON body hota hai — json_data ho toh text usi ka compact JSON.
        if json_data is not None and not text:
            text = json.dumps(json_data, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
        self.text = text
        self._json = json_data
        self.headers = headers or {}

    @property
    def ok(self):
        return 200 <= self.status_code < 300

    def json(self):
        if self._json is None:
            raise ValueError("No JSON")
        return self._json


class FakeRequestsException(Exception):
    pass


REQUEST_LOG = []
RESPONSE_QUEUE = []


class _FakeRequests(types.ModuleType):
    def __init__(self):
        super().__init__("requests")
        self.RequestException = FakeRequestsException

    def _call(self, method, url, **kwargs):
        REQUEST_LOG.append({
            "method": method, "url": url,
            "headers": dict(kwargs.get("headers") or {}),
            "json": kwargs.get("json"),
            "timeout": kwargs.get("timeout"),
        })
        if not RESPONSE_QUEUE:
            raise AssertionError("no scripted response for %s %s" % (method, url))
        item = RESPONSE_QUEUE.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    def post(self, url, **kwargs):
        return self._call("post", url, **kwargs)

    def patch(self, url, **kwargs):
        return self._call("patch", url, **kwargs)

    def delete(self, url, **kwargs):
        return self._call("delete", url, **kwargs)


sys.modules["requests"] = _FakeRequests()

# ---------------------------------------------------------------------------
# agent stubs
# ---------------------------------------------------------------------------
SECRETS = {}


def _get_secret(name, default=None):
    return SECRETS.get(name, default)


agent_pkg = types.ModuleType("agent")
agent_pkg.__path__ = [REPO + "/agent"]
sys.modules["agent"] = agent_pkg
secret_scope = types.ModuleType("agent.secret_scope")
secret_scope.get_secret = _get_secret
sys.modules["agent.secret_scope"] = secret_scope
bp_mod = types.ModuleType("agent.browser_provider")


class BrowserProvider:
    pass


bp_mod.BrowserProvider = BrowserProvider
sys.modules["agent.browser_provider"] = bp_mod

# ---------------------------------------------------------------------------
# tools stubs (real selection_error source exec'd)
# ---------------------------------------------------------------------------
tools_pkg = types.ModuleType("tools")
tools_pkg.__path__ = [REPO + "/tools"]
sys.modules["tools"] = tools_pkg

MANAGED = {"resolve": None, "peek": None}
mtg = types.ModuleType("tools.managed_tool_gateway")


def _resolve_managed_tool_gateway(name, token_reader=None):
    if MANAGED["resolve"] is None:
        return None
    tok, origin = MANAGED["resolve"]
    return types.SimpleNamespace(nous_user_token=tok, gateway_origin=origin)


def _peek_nous_access_token():
    return MANAGED["peek"]


mtg.resolve_managed_tool_gateway = _resolve_managed_tool_gateway
mtg.peek_nous_access_token = _peek_nous_access_token
sys.modules["tools.managed_tool_gateway"] = mtg

SELECTION = {"value": None, "managed_enabled": False}
tbh = types.ModuleType("tools.tool_backend_helpers")
tbh.NOUS_MANAGED_PROVIDER = "nous"
tbh.read_selection = lambda section: SELECTION["value"]
tbh.managed_nous_tools_enabled = lambda: SELECTION["managed_enabled"]
# Real selection_error (+ removed_backend_note + REMOVED_BACKENDS) — file se exec.
_lines = open(REPO + "/tools/tool_backend_helpers.py", encoding="utf-8").read().splitlines()
_src = "\n".join(_lines[262:285])  # lines 263..285 (1-based)
_ns = {"Optional": __import__("typing").Optional}
exec(compile(_src, "tool_backend_helpers_selection_error", "exec"), _ns)
tbh.selection_error = _ns["selection_error"]
tbh.removed_backend_note = _ns["removed_backend_note"]
tbh.REMOVED_BACKENDS = _ns["REMOVED_BACKENDS"]
sys.modules["tools.tool_backend_helpers"] = tbh

# ---------------------------------------------------------------------------
# Real provider modules
# ---------------------------------------------------------------------------
from plugins.browser.browser_use import provider as bu_mod  # noqa: E402
from plugins.browser.browserbase import provider as bb_mod  # noqa: E402
from plugins.browser.firecrawl import provider as fc_mod  # noqa: E402

ENV = {}


def _norm(s):
    s = re.sub(r"hermes_(\S+?)_[0-9a-f]{8}", r"hermes_\1_XXXXXXXX", s)
    s = re.sub(r"browser-use-session-create:[0-9a-f]{32}", "browser-use-session-create:UUID", s)
    return s


def case(tag, value):
    print("CASE|%s|%s" % (tag, _norm(json.dumps(value, sort_keys=True, ensure_ascii=False))))


def reset(secrets=None, selection=None, managed_enabled=False, managed=None, env=None, responses=None):
    SECRETS.clear()
    SECRETS.update(secrets or {})
    SELECTION["value"] = selection
    SELECTION["managed_enabled"] = managed_enabled
    MANAGED["resolve"] = managed
    MANAGED["peek"] = None
    ENV.clear()
    ENV.update(env or {})
    REQUEST_LOG.clear()
    RESPONSE_QUEUE.clear()
    RESPONSE_QUEUE.extend(responses or [])
    bu_mod._pending_create_keys.clear()


def resp(status, text="", json_data=None, headers=None):
    return FakeResponse(status, text=text, json_data=json_data, headers=headers)


def session_map(d):
    return {
        "session_name": d["session_name"], "bb_session_id": d["bb_session_id"],
        "cdp_url": d["cdp_url"], "expires_at": d.get("expires_at"),
        "features": d.get("features", {}), "external_call_id": d.get("external_call_id"),
    }


def err(e):
    return {"error": "%s: %s" % (type(e).__name__, e) if str(e) else type(e).__name__}


# --- Browser Use: direct ----------------------------------------------------
reset(secrets={"BROWSER_USE_API_KEY": "key1"},
      responses=[resp(200, json_data={"id": "bu-1", "cdpUrl": "wss://cdp/use/1",
                                      "timeoutAt": "2026-12-10T05:00:00Z"})])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    case("bu_direct_create", {"session": session_map(p.create_session("task-1")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("bu_direct_create", err(e))

reset(secrets={"BROWSER_USE_API_KEY": "key1"},
      responses=[resp(200, json_data={"id": "bu-2", "connectUrl": "wss://cdp/use/2"})])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    case("bu_direct_create_connecturl", {"session": session_map(p.create_session("task-2")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("bu_direct_create_connecturl", err(e))

reset(secrets={"BROWSER_USE_API_KEY": "key1"},
      responses=[resp(401, text="unauthorized")])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    p.create_session("task-3")
    case("bu_direct_create_fail", {"error": "no raise"})
except Exception as e:
    case("bu_direct_create_fail", {"error": str(e), "requests": list(REQUEST_LOG)})

reset(secrets={}, responses=[])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    p.create_session("task-4")
    case("bu_direct_no_key_no_managed", {"error": "no raise"})
except Exception as e:
    case("bu_direct_no_key_no_managed", {"error": str(e)})

reset(secrets={}, selection="nous", responses=[])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    p.create_session("task-5")
    case("bu_nous_selected_no_gateway", {"error": "no raise"})
except Exception as e:
    case("bu_nous_selected_no_gateway", {"error": str(e)})

reset(secrets={}, selection="browserbase", responses=[])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    p.create_session("task-6")
    case("bu_other_selected_no_key", {"error": "no raise"})
except Exception as e:
    case("bu_other_selected_no_key", {"error": str(e)})

# --- Browser Use: managed ---------------------------------------------------
reset(secrets={}, managed=("nous-tok", "https://gw.example.com/"),
      responses=[resp(200, json_data={"id": "bu-7", "connectUrl": "wss://cdp/m/7"},
                      headers={"x-external-call-id": "ext-123"})])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    s = p.create_session("task-7")
    case("bu_managed_create", {"session": session_map(s), "requests": list(REQUEST_LOG),
                               "key_present_after": "task-7" in bu_mod._pending_create_keys})
except Exception as e:
    case("bu_managed_create", err(e))

for tag, status, payload, preserved in [
    ("bu_managed_409_inprogress", 409, {"error": {"message": "already in progress, try later"}}, True),
    ("bu_managed_409_other", 409, {"error": {"message": "conflict"}}, False),
    ("bu_managed_500", 500, None, True),
    ("bu_managed_400", 400, None, False),
]:
    reset(secrets={}, managed=("nous-tok", "https://gw.example.com/"),
          responses=[resp(status, text="" if payload else "err", json_data=payload)])
    try:
        p = bu_mod.BrowserUseBrowserProvider()
        p.create_session("task-8")
        case(tag, {"error": "no raise"})
    except Exception as e:
        case(tag, {"error": str(e), "key_preserved": "task-8" in bu_mod._pending_create_keys,
                   "requests": list(REQUEST_LOG)})

# --- Browser Use: close / setup / network -----------------------------------
reset(secrets={"BROWSER_USE_API_KEY": "key1"}, responses=[resp(204)])
p = bu_mod.BrowserUseBrowserProvider()
case("bu_close_ok", {"result": p.close_session("sess-1"), "requests": list(REQUEST_LOG)})

reset(secrets={"BROWSER_USE_API_KEY": "key1"}, responses=[resp(500, text="boom")])
p = bu_mod.BrowserUseBrowserProvider()
case("bu_close_fail", {"result": p.close_session("sess-1"), "requests": list(REQUEST_LOG)})

reset(secrets={}, selection="browserbase", responses=[])
p = bu_mod.BrowserUseBrowserProvider()
case("bu_close_no_creds", {"result": p.close_session("sess-1"), "requests": list(REQUEST_LOG)})

reset(secrets={"BROWSER_USE_API_KEY": "key1"})
p = bu_mod.BrowserUseBrowserProvider()
case("bu_setup_schema", {"schema": p.get_setup_schema(), "available": p.is_available()})

reset(secrets={"BROWSER_USE_API_KEY": "key1"},
      responses=[FakeRequestsException("boom")])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    p.create_session("task-9")
    case("bu_network_error_direct", {"error": "no raise"})
except Exception as e:
    case("bu_network_error_direct", {"error": str(e)})

reset(secrets={}, managed=("nous-tok", "https://gw.example.com/"),
      responses=[FakeRequestsException("boom")])
try:
    p = bu_mod.BrowserUseBrowserProvider()
    p.create_session("task-10")
    case("bu_network_error_managed", {"error": "no raise"})
except Exception as e:
    case("bu_network_error_managed", {"error": str(e)})

# --- Browserbase ------------------------------------------------------------
reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(200, json_data={"id": "bb-1", "connectUrl": "wss://cdp/bb/1"})])
try:
    p = bb_mod.BrowserbaseBrowserProvider()
    case("bb_create_full", {"session": session_map(p.create_session("task-11")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("bb_create_full", err(e))

# env knobs: os.environ ko seedha badlo (asal code os.environ padhta hai)
import os  # noqa: E402
os.environ["BROWSERBASE_PROXIES"] = "false"
os.environ["BROWSERBASE_ADVANCED_STEALTH"] = "true"
os.environ["BROWSERBASE_KEEP_ALIVE"] = "false"
os.environ["BROWSERBASE_SESSION_TIMEOUT"] = "3600"
reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(200, json_data={"id": "bb-2", "connectUrl": "wss://cdp/bb/2"})])
try:
    p = bb_mod.BrowserbaseBrowserProvider()
    case("bb_create_opts", {"session": session_map(p.create_session("task-12")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("bb_create_opts", err(e))
for k in ["BROWSERBASE_PROXIES", "BROWSERBASE_ADVANCED_STEALTH", "BROWSERBASE_KEEP_ALIVE", "BROWSERBASE_SESSION_TIMEOUT"]:
    os.environ.pop(k, None)

os.environ["BROWSERBASE_SESSION_TIMEOUT"] = "abc"
reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(200, json_data={"id": "bb-3", "connectUrl": "wss://cdp/bb/3"})])
try:
    p = bb_mod.BrowserbaseBrowserProvider()
    case("bb_create_bad_timeout", {"session": session_map(p.create_session("task-13")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("bb_create_bad_timeout", err(e))
os.environ.pop("BROWSERBASE_SESSION_TIMEOUT", None)

reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(402, text="pay"), resp(200, json_data={"id": "bb-4", "connectUrl": "wss://cdp/bb/4"})])
try:
    p = bb_mod.BrowserbaseBrowserProvider()
    case("bb_402_keepalive_drop", {"session": session_map(p.create_session("task-14")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("bb_402_keepalive_drop", err(e))

reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(402, text="pay"), resp(402, text="pay"),
                 resp(200, json_data={"id": "bb-5", "connectUrl": "wss://cdp/bb/5"})])
try:
    p = bb_mod.BrowserbaseBrowserProvider()
    case("bb_402_both_drop", {"session": session_map(p.create_session("task-15")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("bb_402_both_drop", err(e))

os.environ["BROWSERBASE_PROXIES"] = "false"
os.environ["BROWSERBASE_KEEP_ALIVE"] = "false"
reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(402, text="pay")])
try:
    p = bb_mod.BrowserbaseBrowserProvider()
    p.create_session("task-16")
    case("bb_402_no_paid_keys", {"error": "no raise"})
except Exception as e:
    case("bb_402_no_paid_keys", {"error": str(e), "requests": list(REQUEST_LOG)})
os.environ.pop("BROWSERBASE_PROXIES", None)
os.environ.pop("BROWSERBASE_KEEP_ALIVE", None)

reset(secrets={}, responses=[])
p = bb_mod.BrowserbaseBrowserProvider()
try:
    p.create_session("task-17")
    case("bb_missing_creds", {"error": "no raise"})
except Exception as e:
    case("bb_missing_creds", {"error": str(e), "available": p.is_available()})

reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(200)])
p = bb_mod.BrowserbaseBrowserProvider()
case("bb_close_ok", {"result": p.close_session("sess-9"), "requests": list(REQUEST_LOG)})

reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"},
      responses=[resp(500, text="boom")])
p = bb_mod.BrowserbaseBrowserProvider()
case("bb_close_fail", {"result": p.close_session("sess-9"), "requests": list(REQUEST_LOG)})

reset(secrets={"BROWSERBASE_API_KEY": "bb-key", "BROWSERBASE_PROJECT_ID": "proj-1"})
p = bb_mod.BrowserbaseBrowserProvider()
case("bb_setup_schema", {"schema": p.get_setup_schema(), "available": p.is_available()})

# --- Firecrawl --------------------------------------------------------------
reset(secrets={"FIRECRAWL_API_KEY": "fc-key"},
      responses=[resp(200, json_data={"id": "fc-1", "cdpUrl": "wss://cdp/fc/1"})])
try:
    p = fc_mod.FirecrawlBrowserProvider()
    case("fc_create", {"session": session_map(p.create_session("task-18")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("fc_create", err(e))

os.environ["FIRECRAWL_BROWSER_TTL"] = "600"
reset(secrets={"FIRECRAWL_API_KEY": "fc-key"},
      responses=[resp(200, json_data={"id": "fc-2", "cdpUrl": "wss://cdp/fc/2"})])
try:
    p = fc_mod.FirecrawlBrowserProvider()
    case("fc_create_ttl_env", {"session": session_map(p.create_session("task-19")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("fc_create_ttl_env", err(e))
os.environ.pop("FIRECRAWL_BROWSER_TTL", None)

os.environ["FIRECRAWL_BROWSER_TTL"] = "xyz"
reset(secrets={"FIRECRAWL_API_KEY": "fc-key"},
      responses=[resp(200, json_data={"id": "fc-3", "cdpUrl": "wss://cdp/fc/3"})])
try:
    p = fc_mod.FirecrawlBrowserProvider()
    case("fc_create_ttl_bad", {"session": session_map(p.create_session("task-20")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("fc_create_ttl_bad", err(e))
os.environ.pop("FIRECRAWL_BROWSER_TTL", None)

reset(secrets={"FIRECRAWL_API_KEY": "fc-key"}, responses=[resp(403, text="forbidden")])
try:
    p = fc_mod.FirecrawlBrowserProvider()
    p.create_session("task-21")
    case("fc_create_fail", {"error": "no raise"})
except Exception as e:
    case("fc_create_fail", {"error": str(e), "requests": list(REQUEST_LOG)})

reset(secrets={}, responses=[])
try:
    p = fc_mod.FirecrawlBrowserProvider()
    p.create_session("task-22")
    case("fc_no_key_create", {"error": "no raise"})
except Exception as e:
    case("fc_no_key_create", {"error": str(e), "available": p.is_available()})

reset(secrets={}, responses=[])
p = fc_mod.FirecrawlBrowserProvider()
case("fc_close_no_key", {"result": p.close_session("sess-3"), "requests": list(REQUEST_LOG)})

reset(secrets={"FIRECRAWL_API_KEY": "fc-key"}, responses=[resp(204)])
p = fc_mod.FirecrawlBrowserProvider()
case("fc_close_ok", {"result": p.close_session("sess-3"), "requests": list(REQUEST_LOG)})

reset(secrets={"FIRECRAWL_API_KEY": "fc-key"})
p = fc_mod.FirecrawlBrowserProvider()
case("fc_setup_schema", {"schema": p.get_setup_schema(), "available": p.is_available()})

reset(secrets={"FIRECRAWL_API_KEY": "fc-key", "FIRECRAWL_API_URL": "https://custom.example.com"},
      responses=[resp(200, json_data={"id": "fc-4", "cdpUrl": "wss://cdp/fc/4"})])
try:
    p = fc_mod.FirecrawlBrowserProvider()
    case("fc_custom_url", {"session": session_map(p.create_session("task-23")), "requests": list(REQUEST_LOG)})
except Exception as e:
    case("fc_custom_url", err(e))

# --- Common: close status + emergency cleanup + selection_error -------------
reset(secrets={"FIRECRAWL_API_KEY": "fc-key"}, responses=[resp(201)])
p = fc_mod.FirecrawlBrowserProvider()
case("common_close_201", {"result": p.close_session("sess-4"), "requests": list(REQUEST_LOG)})

reset(secrets={"FIRECRAWL_API_KEY": "fc-key"}, responses=[resp(404, text="nope")])
p = fc_mod.FirecrawlBrowserProvider()
case("common_close_404", {"result": p.close_session("sess-4"), "requests": list(REQUEST_LOG)})

reset(secrets={}, responses=[])
p = bb_mod.BrowserbaseBrowserProvider()
p.emergency_cleanup("sess-9")
case("emergency_cleanup_no_creds", {"requests": list(REQUEST_LOG)})

reset(secrets={"FIRECRAWL_API_KEY": "fc-key"}, responses=[resp(204)])
p = fc_mod.FirecrawlBrowserProvider()
p.emergency_cleanup("sess-3")
case("emergency_cleanup_ok", {"requests": list(REQUEST_LOG)})

case("selection_error_format", {
    "nous": tbh.selection_error("browser", "nous", "the Nous Tool Gateway is not available (not entitled or unreachable)"),
    "other": tbh.selection_error("browser", "browserbase", "BROWSER_USE_API_KEY is not set"),
})
