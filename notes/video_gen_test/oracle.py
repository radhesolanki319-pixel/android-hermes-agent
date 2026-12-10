#!/usr/bin/env python3
"""Video-gen providers oracle — asal Python (plugins/video_gen/) vs Kotlin.

Stubbed: `requests` (OpenRouter Session + catalog GET), `httpx` (xAI
AsyncClient), `openai` (DeepInfra engine client), `agent.provider_media`
(save fakes), `agent.provider_base` / `agent.secret_scope` /
`agent.process_bootstrap` / `agent.file_safety`, `tools.fal_common` /
`tools.managed_tool_gateway` / `tools.tool_backend_helpers` /
`tools.xai_http`, `hermes_cli.config` / `hermes_cli.runtime_provider` /
`hermes_cli.models`. Real: `agent/video_gen_provider.py` (exec'd — ABC +
success/error_response + OpenAICompatible engine) aur chaaro
`plugins/video_gen/<name>/` modules.

CASE lines: `CASE|<tag>|<canonical JSON>` (keys sorted). Random UUIDs
(idempotency keys) normalize hote hain; fake save paths fixed hain.
`time.sleep` no-op hai (poll loops turant chalte hain).
"""
import asyncio
import base64
import json
import os
import re
import sys
import time
import types

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"
sys.path.insert(0, REPO)
os.environ.setdefault("PYTHONDONTWRITEBYTECODE", "1")

SLEEP_CALLS = []
_real_sleep = time.sleep


def _no_sleep(s):
    SLEEP_CALLS.append(s)


time.sleep = _no_sleep


def case(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, sort_keys=True, ensure_ascii=False, default=str)))


def _norm_uuid(s):
    if isinstance(s, str):
        s = re.sub(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "UUID", s)
    return s


# ---------------------------------------------------------------------------
# Shared fixture state
# ---------------------------------------------------------------------------
SECRETS = {}          # get_secret_str / fal_key_is_configured
CONFIG = {}           # hermes_cli.config.load_config()
SELECTION = {}        # read_selection(section) -> value/None
RUNTIME = {}          # resolve_runtime_provider -> {"api_key","base_url"}
XAI_CREDS = {}        # resolve_xai_http_credentials -> {"api_key","base_url"}
DI_MODELS = []        # _fetch_deepinfra_models_by_tag -> list/None
FAL_SUBMITS = []      # fake fal_client.submit calls
FAL_QUEUE = []        # scripted fal handles (dict result / Exception)
HTTPX_QUEUE = []      # scripted httpx responses (FakeHttpxResponse / Exception)
HTTPX_LOG = []        # httpx calls
OPENAI_QUEUE = []     # scripted openai video objects
OPENAI_LOG = []       # openai client calls
SAVE_LOG = []         # provider_media save calls
REQ_LOG = []          # requests.Session calls
REQ_GET_RESPONSES = []  # scripted requests.get responses


def reset():
    SECRETS.clear()
    CONFIG.clear()
    SELECTION.clear()
    RUNTIME.clear()
    XAI_CREDS.clear()
    DI_MODELS.clear()
    FAL_SUBMITS.clear()
    FAL_QUEUE.clear()
    HTTPX_QUEUE.clear()
    HTTPX_LOG.clear()
    OPENAI_QUEUE.clear()
    OPENAI_LOG.clear()
    SAVE_LOG.clear()
    REQ_LOG.clear()
    REQ_GET_RESPONSES.clear()
    SLEEP_CALLS.clear()


def resp_json(status, data=None, text=""):
    return FakeHttpxResponse(status, json_data=data, text=text)


# ---------------------------------------------------------------------------
# agent stubs (package + provider_media / provider_base / secret_scope /
# process_bootstrap / file_safety) — real video_gen_provider.py exec'd
# ---------------------------------------------------------------------------
agent_pkg = types.ModuleType("agent")
agent_pkg.__path__ = [REPO + "/agent"]
sys.modules["agent"] = agent_pkg

provider_media = types.ModuleType("agent.provider_media")
provider_media.GENERATED_SUBDIR = "generated"


def _save_url(kind, url, **kw):
    path = "/tmp/vg-oracle/%s.mp4" % kw.get("prefix", "video")
    SAVE_LOG.append({"saved": path})
    return path


def _save_bytes(kind, raw, **kw):
    path = "/tmp/vg-oracle/%s.mp4" % kw.get("prefix", "video")
    SAVE_LOG.append({"saved": path})
    return path


def _save_b64(kind, b64, **kw):
    path = "/tmp/vg-oracle/%s.mp4" % kw.get("prefix", "video")
    SAVE_LOG.append({"saved": path})
    return path


provider_media.save_url = _save_url
provider_media.save_bytes = _save_bytes
provider_media.save_b64 = _save_b64
sys.modules["agent.provider_media"] = provider_media

provider_base = types.ModuleType("agent.provider_base")
import abc as _abc


class ProviderBase(_abc.ABC):
    @property
    def name(self):
        raise NotImplementedError

    @property
    def display_name(self):
        return self.name

    def get_setup_schema(self):
        return {"name": self.display_name, "badge": "", "tag": "", "env_vars": []}


class CatalogProviderBase(ProviderBase):
    @property
    def display_name(self):
        return self.name.title()

    def is_available(self):
        return True

    def list_models(self):
        return []

    def default_model(self):
        models = self.list_models()
        return models[0].get("id") if models else None


provider_base.ProviderBase = ProviderBase
provider_base.CatalogProviderBase = CatalogProviderBase
sys.modules["agent.provider_base"] = provider_base

secret_scope = types.ModuleType("agent.secret_scope")
secret_scope.get_secret_str = lambda name: str(SECRETS.get(name) or "")
secret_scope.get_secret = lambda name, default=None: SECRETS.get(name, default)
sys.modules["agent.secret_scope"] = secret_scope

process_bootstrap = types.ModuleType("agent.process_bootstrap")
process_bootstrap.build_keepalive_http_client = lambda base_url: None
sys.modules["agent.process_bootstrap"] = process_bootstrap

file_safety = types.ModuleType("agent.file_safety")
file_safety.raise_if_read_blocked = lambda ref: None
sys.modules["agent.file_safety"] = file_safety

# Real agent/video_gen_provider.py — stubbed imports ke saath exec.
_vgp_src = open(REPO + "/agent/video_gen_provider.py", encoding="utf-8").read()
_vgp_ns = {"__name__": "agent.video_gen_provider"}
exec(compile(_vgp_src, "agent/video_gen_provider.py", "exec"), _vgp_ns)
vgp_mod = types.ModuleType("agent.video_gen_provider")
vgp_mod.__dict__.update(_vgp_ns)
sys.modules["agent.video_gen_provider"] = vgp_mod

# ---------------------------------------------------------------------------
# openai stub (DeepInfra engine client)
# ---------------------------------------------------------------------------
class FakeVideoObj:
    def __init__(self, **kw):
        self.id = kw.get("id", "job-1")
        self.status = kw.get("status", "completed")
        self.data = kw.get("data")
        self.error = kw.get("error")
        self.model = kw.get("model")
        self.seconds = kw.get("seconds")
        self.duration = kw.get("duration")


class FakeReader:
    def __init__(self, data):
        self._data = data

    def read(self):
        return self._data


class FakeVideos:
    def create(self, **kw):
        OPENAI_LOG.append({"create": kw})
        item = OPENAI_QUEUE.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    def retrieve(self, vid):
        OPENAI_LOG.append({"retrieve": vid})
        item = OPENAI_QUEUE.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    def download_content(self, vid):
        OPENAI_LOG.append({"download_content": vid})
        item = OPENAI_QUEUE.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


class FakeOpenAI:
    def __init__(self, **kw):
        self.videos = FakeVideos()

    def close(self):
        pass


openai_mod = types.ModuleType("openai")
openai_mod.OpenAI = FakeOpenAI
sys.modules["openai"] = openai_mod

# ---------------------------------------------------------------------------
# httpx stub (xAI)
# ---------------------------------------------------------------------------
class FakeHTTPStatusError(Exception):
    def __init__(self, response):
        super().__init__("HTTP %s" % response.status_code)
        self.response = response


class FakeHttpxResponse:
    def __init__(self, status, json_data=None, text=""):
        self.status_code = status
        self._json = json_data
        self.text = text if text else (json.dumps(json_data) if json_data is not None else "")

    def json(self):
        if self._json is None:
            raise ValueError("No JSON")
        return self._json

    def raise_for_status(self):
        if self.status_code >= 400:
            raise FakeHTTPStatusError(self)


class FakeAsyncClient:
    def __init__(self, *a, **kw):
        pass

    async def __aenter__(self):
        return self

    async def __aexit__(self, *a):
        return False

    async def post(self, url, **kw):
        HTTPX_LOG.append({"method": "post", "url": url,
                          "json": kw.get("json"),
                          "headers": {k: _norm_uuid(v) for k, v in (kw.get("headers") or {}).items()}})
        item = HTTPX_QUEUE.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    async def get(self, url, **kw):
        HTTPX_LOG.append({"method": "get", "url": url,
                          "headers": {k: _norm_uuid(v) for k, v in (kw.get("headers") or {}).items()}})
        item = HTTPX_QUEUE.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


httpx_mod = types.ModuleType("httpx")
httpx_mod.AsyncClient = FakeAsyncClient
httpx_mod.HTTPStatusError = FakeHTTPStatusError
sys.modules["httpx"] = httpx_mod

# ---------------------------------------------------------------------------
# requests stub (OpenRouter Session + catalog GET)
# ---------------------------------------------------------------------------
class FakeReqResponse:
    def __init__(self, status, json_data=None, text=""):
        self.status_code = status
        self._json = json_data
        self.text = text if text else (json.dumps(json_data) if json_data is not None else "")

    def json(self):
        if self._json is None:
            raise ValueError("No JSON")
        return self._json

    def raise_for_status(self):
        if self.status_code >= 400:
            raise Exception("HTTP %s" % self.status_code)


class FakeSession:
    def __init__(self):
        pass

    def post(self, url, **kw):
        REQ_LOG.append({"method": "post", "url": url, "json": kw.get("json"),
                        "headers": kw.get("headers")})
        item = REQ_GET_RESPONSES.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    def get(self, url, **kw):
        REQ_LOG.append({"method": "get", "url": url, "headers": kw.get("headers")})
        item = REQ_GET_RESPONSES.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    def close(self):
        pass


class FakeRequestsExc(Exception):
    pass


requests_mod = types.ModuleType("requests")
requests_mod.Session = FakeSession
requests_mod.RequestException = FakeRequestsExc


def _req_get(url, **kw):
    REQ_LOG.append({"method": "get", "url": url, "headers": {}})
    item = REQ_GET_RESPONSES.pop(0)
    if isinstance(item, Exception):
        raise item
    return item


requests_mod.get = _req_get
sys.modules["requests"] = requests_mod

# ---------------------------------------------------------------------------
# tools stubs
# ---------------------------------------------------------------------------
tools_pkg = types.ModuleType("tools")
tools_pkg.__path__ = [REPO + "/tools"]
sys.modules["tools"] = tools_pkg


class FakeFalHandle:
    def __init__(self, request_id, result):
        self.request_id = request_id
        self._result = result

    def get(self):
        if isinstance(self._result, Exception):
            raise self._result
        return self._result


class FakeFalClient:
    def submit(self, endpoint, arguments=None, headers=None):
        FAL_SUBMITS.append({"endpoint": endpoint, "arguments": arguments})
        item = FAL_QUEUE.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


fal_common = types.ModuleType("tools.fal_common")
fal_common.import_fal_client = lambda: FakeFalClient()
fal_common._ManagedFalSyncClient = object
fal_common._extract_http_status = lambda exc: None
fal_common._managed_fal_billing_error = lambda exc, what: None
fal_common.submit_managed_fal_with_rate_limit_retry = lambda fn, what, name: fn({})
sys.modules["tools.fal_common"] = fal_common

mtg = types.ModuleType("tools.managed_tool_gateway")
mtg.resolve_managed_tool_gateway = lambda name, token_reader=None: None
mtg.peek_nous_access_token = lambda: None
sys.modules["tools.managed_tool_gateway"] = mtg

tbh = types.ModuleType("tools.tool_backend_helpers")
tbh.NOUS_MANAGED_PROVIDER = "nous"
tbh.read_selection = lambda section: SELECTION.get(section)
tbh.managed_nous_tools_enabled = lambda: False
tbh.fal_key_is_configured = lambda: bool(str(SECRETS.get("FAL_KEY") or "").strip())
_lines = open(REPO + "/tools/tool_backend_helpers.py", encoding="utf-8").read().splitlines()
_src = "\n".join(_lines[262:285])  # selection_error + removed_backend_note (1-based 263..285)
_ns = {"Optional": __import__("typing").Optional}
exec(compile(_src, "tool_backend_helpers_selection_error", "exec"), _ns)
tbh.selection_error = _ns["selection_error"]
tbh.removed_backend_note = _ns["removed_backend_note"]
tbh.REMOVED_BACKENDS = _ns["REMOVED_BACKENDS"]
sys.modules["tools.tool_backend_helpers"] = tbh

xai_http = types.ModuleType("tools.xai_http")
xai_http.resolve_xai_http_credentials = lambda: dict(XAI_CREDS)
xai_http.hermes_xai_user_agent = lambda: "hermes-agent/video_gen"
xai_http.build_xai_storage_options = lambda *a, **kw: None
xai_http.maybe_mark_xai_storage_notice_seen = lambda *a, **kw: None
xai_http.read_xai_imagine_storage_config = lambda *a, **kw: {"enabled": False}
xai_http.xai_storage_notice_text = lambda *a, **kw: ""
sys.modules["tools.xai_http"] = xai_http

# ---------------------------------------------------------------------------
# hermes_cli stubs
# ---------------------------------------------------------------------------
hermes_cli_pkg = types.ModuleType("hermes_cli")
hermes_cli_pkg.__path__ = [REPO + "/hermes_cli"]
sys.modules["hermes_cli"] = hermes_cli_pkg

cli_config = types.ModuleType("hermes_cli.config")
cli_config.load_config = lambda: dict(CONFIG)


def _cfg_get(cfg, *keys):
    cur = cfg
    for k in keys:
        if not isinstance(cur, dict):
            return None
        cur = cur.get(k)
    return cur


cli_config.cfg_get = _cfg_get
sys.modules["hermes_cli.config"] = cli_config

runtime_provider = types.ModuleType("hermes_cli.runtime_provider")
runtime_provider.resolve_runtime_provider = lambda requested=None: dict(RUNTIME)
sys.modules["hermes_cli.runtime_provider"] = runtime_provider

cli_models = types.ModuleType("hermes_cli.models")
cli_models._fetch_deepinfra_models_by_tag = lambda tag, **kw: (
    list(DI_MODELS) if DI_MODELS is not None else None)
sys.modules["hermes_cli.models"] = cli_models

# ---------------------------------------------------------------------------
# Real provider modules
# ---------------------------------------------------------------------------
plugins_pkg = types.ModuleType("plugins")
plugins_pkg.__path__ = [REPO + "/plugins"]
sys.modules["plugins"] = plugins_pkg
vg_pkg = types.ModuleType("plugins.video_gen")
vg_pkg.__path__ = [REPO + "/plugins/video_gen"]
sys.modules["plugins.video_gen"] = vg_pkg

import plugins.video_gen.fal as fal_mod  # noqa: E402
import plugins.video_gen.xai as xai_mod  # noqa: E402
import plugins.video_gen.deepinfra as di_mod  # noqa: E402
import plugins.video_gen.openrouter as or_mod  # noqa: E402

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def err(e):
    return {"error": "%s: %s" % (type(e).__name__, e) if str(e) else type(e).__name__}


def fal_handle(result, request_id="req-1"):
    return FakeFalHandle(request_id, result)


def result_json(d):
    """success/error_response dict — CASE ke liye seedha (sorted keys)."""
    return d


def result_core(d):
    """Sirf transport se azaad hisse — FAL ke do fail cases ke liye:
    fal_client SDK aur seedha REST alag galti sandesh dete hain
    ("boom" vs "FAL job FAILED: boom"), isliye sandesh compare nahi."""
    return {"success": d.get("success"), "error_type": d.get("error_type"),
            "provider": d.get("provider"), "model": d.get("model")}


# ===========================================================================
# FAL — pure functions
# ===========================================================================
F = fal_mod.FAL_FAMILIES
case("fal_families_count", {"count": len(F), "ids": sorted(F.keys())})
case("fal_clamp_enum", {
    "v5": fal_mod._clamp_duration(F["veo3.1"], 5),
    "v7": fal_mod._clamp_duration(F["veo3.1"], 7),
    "v20": fal_mod._clamp_duration(F["veo3.1"], 20),
    "vNone": fal_mod._clamp_duration(F["veo3.1"], None),
})
case("fal_clamp_range", {
    "p0": fal_mod._clamp_duration(F["pixverse-v6"], 0),
    "p20": fal_mod._clamp_duration(F["pixverse-v6"], 20),
    "p7": fal_mod._clamp_duration(F["pixverse-v6"], 7),
})
case("fal_clamp_cap", {
    "ltx20_1440": fal_mod._clamp_duration(F["ltx-2.5"], 20, "1440p"),
    "ltx20_720": fal_mod._clamp_duration(F["ltx-2.5"], 20, "720p"),
    "ltx7": fal_mod._clamp_duration(F["ltx-2.5"], 7),
})
case("fal_normalize", {
    "id": fal_mod._normalize_family_key("pixverse-v6"),
    "endpoint": fal_mod._normalize_family_key("fal-ai/pixverse/v6/text-to-video"),
    "stem": fal_mod._normalize_family_key("bytedance/seedance-2.0"),
    "veo_endpoint": fal_mod._normalize_family_key("fal-ai/veo3.1"),
    "unknown": fal_mod._normalize_family_key("unknown-thing"),
    "empty": fal_mod._normalize_family_key(""),
    "mini_segment": fal_mod._normalize_family_key("bytedance/seedance-2.0/mini/text-to-video"),
})
case("fal_payload_pixverse_t2v", {"payload": fal_mod._build_payload(
    F["pixverse-v6"], prompt="a cat", image_url=None, duration=7,
    aspect_ratio="16:9", resolution="720p", negative_prompt="bad",
    audio=True, seed=42)})
case("fal_payload_pixverse_i2v", {"payload": fal_mod._build_payload(
    F["pixverse-v6"], prompt="a cat", image_url="https://x/img.png", duration=7,
    aspect_ratio="9:16", resolution="1080p", negative_prompt=None,
    audio=None, seed=None)})
case("fal_payload_veo", {"payload": fal_mod._build_payload(
    F["veo3.1"], prompt="cinematic", image_url=None, duration=5,
    aspect_ratio="9:16", resolution="4k", negative_prompt="blur",
    audio=True, seed=7)})
case("fal_payload_ltx25", {"payload": fal_mod._build_payload(
    F["ltx-2.5"], prompt="fast", image_url=None, duration=20,
    aspect_ratio="16:9", resolution="2k", negative_prompt=None,
    audio=True, seed=3)})
case("fal_payload_minimax_max_i2v", {"payload": fal_mod._build_payload(
    F["minimax-h3-max"], prompt="hi", image_url="https://x/i.png", duration=8,
    aspect_ratio="16:9", resolution="1080p", negative_prompt=None,
    audio=None, seed=11)})
case("fal_payload_kling_i2v", {"payload": fal_mod._build_payload(
    F["kling-v3"], prompt="hi", image_url="https://x/i.png", duration=6,
    aspect_ratio="16:9", resolution="720p", negative_prompt="low",
    audio=False, seed=None)})
case("fal_payload_wan", {"payload": fal_mod._build_payload(
    F["wan-3.0"], prompt="hi", image_url="https://x/i.png", duration=12,
    aspect_ratio="9:16", resolution="720p", negative_prompt=None,
    audio=True, seed=5)})
case("fal_payload_seedance25_i2v", {"payload": fal_mod._build_payload(
    F["seedance-2.5"], prompt="hi", image_url="https://x/i.png", duration=10,
    aspect_ratio="16:9", resolution="720p", negative_prompt=None,
    audio=None, seed=None)})
case("fal_payload_ltx23", {"payload": fal_mod._build_payload(
    F["ltx-2.3"], prompt="hi", image_url=None, duration=9,
    aspect_ratio="21:9", resolution="1080p", negative_prompt="n",
    audio=True, seed=2)})
case("fal_payload_negative_ws", {"payload": fal_mod._build_payload(
    F["pixverse-v6"], prompt="hi", image_url=None, duration=5,
    aspect_ratio="16:9", resolution="720p", negative_prompt="   ",
    audio=None, seed=None)})
case("fal_payload_negative_empty", {"payload": fal_mod._build_payload(
    F["pixverse-v6"], prompt="hi", image_url=None, duration=5,
    aspect_ratio="16:9", resolution="720p", negative_prompt="",
    audio=None, seed=None)})
case("fal_list_models", {"rows": fal_mod.FALVideoGenProvider().list_models()})
case("fal_default_model", {"default": fal_mod.FALVideoGenProvider().default_model()})
case("fal_capabilities_default", {"caps": fal_mod.FALVideoGenProvider().capabilities()})
reset()
CONFIG["video_gen"] = {"model": "veo3.1"}
case("fal_capabilities_veo", {"caps": fal_mod.FALVideoGenProvider().capabilities()})
reset()
CONFIG["video_gen"] = {"fal": {"model": "minimax-h3-max"}}
case("fal_capabilities_h3max", {"caps": fal_mod.FALVideoGenProvider().capabilities()})
reset()
case("fal_setup_schema", {"schema": fal_mod.FALVideoGenProvider().get_setup_schema()})

# --- FAL generate (fake fal_client) ---
reset()
SECRETS["FAL_KEY"] = "fal-key"
FAL_QUEUE.append(fal_handle({"video": {"url": "https://cdn.fal/v.mp4", "file_size": 12345,
                                       "content_type": "video/mp4"}}))
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_t2v", {"result": result_json(p.generate(
        "a cat", duration=7, aspect_ratio="16:9", resolution="720p")),
        "submits": list(FAL_SUBMITS)})
except Exception as e:
    case("fal_generate_t2v", err(e))

reset()
SECRETS["FAL_KEY"] = "fal-key"
FAL_QUEUE.append(fal_handle({"video": {"url": "https://cdn.fal/v.mp4", "file_size": 999,
                                       "content_type": "video/mp4"}}))
FAL_QUEUE.append(fal_handle({"video": {"url": "https://cdn.fal/v-hd.mp4",
                                       "content_type": "video/mp4"}}))
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_upscale", {"result": result_json(p.generate(
        "a cat", model="pixverse-v6", upscale=True)),
        "submits": list(FAL_SUBMITS)})
except Exception as e:
    case("fal_generate_upscale", err(e))

reset()
SECRETS["FAL_KEY"] = "fal-key"
FAL_QUEUE.append(fal_handle({"video": {"url": "https://cdn.fal/v.mp4"}}))
FAL_QUEUE.append(fal_handle(RuntimeError("upscale boom")))
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_upscale_fail", {"result": result_json(p.generate(
        "a cat", upscale=True)), "submits": list(FAL_SUBMITS)})
except Exception as e:
    case("fal_generate_upscale_fail", err(e))

reset()
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_no_key", {"result": result_json(p.generate("a cat"))})
except Exception as e:
    case("fal_generate_no_key", err(e))

reset()
SECRETS["FAL_KEY"] = "fal-key"
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_no_prompt", {"result": result_json(p.generate("   "))})
except Exception as e:
    case("fal_generate_no_prompt", err(e))

reset()
SECRETS["FAL_KEY"] = "fal-key"
FAL_QUEUE.append(fal_handle(RuntimeError("boom")))
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_api_error", {"result": result_core(p.generate("a cat"))})
except Exception as e:
    case("fal_generate_api_error", err(e))

reset()
SECRETS["FAL_KEY"] = "fal-key"
FAL_QUEUE.append(fal_handle({}))
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_no_url", {"result": result_json(p.generate("a cat"))})
except Exception as e:
    case("fal_generate_no_url", err(e))

reset()
SECRETS["FAL_KEY"] = "fal-key"
FAL_QUEUE.append(RuntimeError("submit boom"))
try:
    p = fal_mod.FALVideoGenProvider()
    case("fal_generate_submit_fail", {"result": result_core(p.generate("a cat"))})
except Exception as e:
    case("fal_generate_submit_fail", err(e))

# ===========================================================================
# xAI — pure functions + generate (fake httpx)
# ===========================================================================
case("xai_clamp", {
    "none": xai_mod._clamp_duration(None),
    "zero": xai_mod._clamp_duration(0),
    "over": xai_mod._clamp_duration(20),
    "refs12": xai_mod._clamp_duration(12, has_reference_images=True),
    "refs8": xai_mod._clamp_duration(8, has_reference_images=True),
    "extend": xai_mod._clamp_duration(None, max_seconds=10, default=6),
})
case("xai_resolve_model", {
    "text_none": xai_mod._resolve_model_for_modality(None, modality="text", explicit_model=False),
    "image_none": xai_mod._resolve_model_for_modality(None, modality="image", explicit_model=False),
    "text_i2v": xai_mod._resolve_model_for_modality("grok-imagine-video-1.5", modality="text", explicit_model=False),
    "text_custom": xai_mod._resolve_model_for_modality("custom-1", modality="text", explicit_model=False),
    "text_custom_explicit": xai_mod._resolve_model_for_modality("custom-1", modality="text", explicit_model=True),
    "image_i2v_explicit": xai_mod._resolve_model_for_modality("grok-imagine-video-1.5", modality="image", explicit_model=True),
})
os.makedirs("/tmp/vg-oracle", exist_ok=True)
with open("/tmp/vg-oracle/pic.png", "wb") as f:
    f.write(b"\x89PNG" + b"\x00" * 10)
with open("/tmp/vg-oracle/note.txt", "w") as f:
    f.write("hello")
with open("/tmp/vg-oracle/clip.mp4", "wb") as f:
    f.write(b"\x00\x00\x00\x18ftyp" + b"\x00" * 10)
os.makedirs(os.path.expanduser("~/vg-oracle"), exist_ok=True)
with open(os.path.expanduser("~/vg-oracle/pic.png"), "wb") as f:
    f.write(b"\x89PNG" + b"\x00" * 10)
case("xai_image_input", {
    "https": xai_mod._image_ref_to_xai_input("https://x/i.png"),
    "data": xai_mod._image_ref_to_xai_input("data:image/png;base64,AAA"),
    "local_png": xai_mod._image_ref_to_xai_input("/tmp/vg-oracle/pic.png"),
    "local_txt": xai_mod._image_ref_to_xai_input("/tmp/vg-oracle/note.txt"),
    "missing": xai_mod._image_ref_to_xai_input("/tmp/vg-oracle/nope.png"),
    "empty": xai_mod._image_ref_to_xai_input(""),
    "tilde": xai_mod._image_ref_to_xai_input("~/vg-oracle/pic.png"),
})
case("xai_video_input", {
    "https": asyncio.run(xai_mod._video_input_from_public_url("https://x/v.mp4", api_key="k", base_url="https://api.x.ai/v1")),
    "local_mp4": asyncio.run(xai_mod._video_input_from_public_url("/tmp/vg-oracle/clip.mp4", api_key="k", base_url="https://api.x.ai/v1")),
    "bad": asyncio.run(xai_mod._video_input_from_public_url("notaurl", api_key="k", base_url="https://api.x.ai/v1")),
})
case("xai_models", {"models": xai_mod.XAIVideoGenProvider().list_models(),
                    "default": xai_mod.XAIVideoGenProvider().default_model(),
                    "caps": xai_mod.XAIVideoGenProvider().capabilities(),
                    "setup": xai_mod.XAIVideoGenProvider().get_setup_schema()})
case("xai_available", {
    "no_creds": xai_mod.has_xai_video_credentials(),
})


# --- xAI generate happy paths ---
reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r1"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "done", "model": "grok-imagine-video",
                                   "video": {"url": "https://temp/x.mp4", "duration": 8},
                                   "usage": {"cost": 0.5}}))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_t2v", {"result": result_json(p.generate("a cat")),
                              "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_t2v", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r2"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "done",
                                   "video": {"file_output": {"public_url": "https://cdn.x/v.mp4",
                                                             "filename": "v.mp4"},
                                             "url": "https://temp/x2.mp4"}}))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_i2v_stored", {"result": result_json(p.generate(
        "animate", image_url="https://x/i.png")), "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_i2v_stored", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r3"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "done", "video": {"url": "https://temp/x3.mp4"}}))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_refs", {"result": result_json(p.generate(
        "a cat", reference_image_urls=["https://x/a.png", "https://x/b.png"],
        duration=12)), "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_refs", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r4"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "done", "video": {"url": "https://temp/x4.mp4"}}))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_refs_i2v_model", {"result": result_json(p.generate(
        "a cat", model="grok-imagine-video-1.5",
        reference_image_urls=["https://x/a.png"])), "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_refs_i2v_model", err(e))

# --- xAI validation errors ---
reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_bad_image", {"result": result_json(p.generate("a cat", image_url="not-a-url"))})
except Exception as e:
    case("xai_generate_bad_image", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_too_many_refs", {"result": result_json(p.generate(
        "a cat", reference_image_urls=["https://x/%d.png" % i for i in range(8)]))})
except Exception as e:
    case("xai_generate_too_many_refs", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_conflict", {"result": result_json(p.generate(
        "a cat", image_url="https://x/i.png",
        reference_image_urls=["https://x/a.png"]))})
except Exception as e:
    case("xai_generate_conflict", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_no_prompt", {"result": result_json(p.generate("   "))})
except Exception as e:
    case("xai_generate_no_prompt", err(e))

reset()
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_no_creds", {"result": result_json(p.generate("a cat"))})
except Exception as e:
    case("xai_generate_no_creds", err(e))

# --- xAI submit / poll errors ---
reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(400, None, text="bad request"))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_submit_400", {"result": result_json(p.generate("a cat")),
                                     "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_submit_400", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r5"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "failed", "error": {"message": "bad render"}}))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_failed", {"result": result_json(p.generate("a cat")),
                                 "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_failed", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r6"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "expired"}))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_expired", {"result": result_json(p.generate("a cat")),
                                  "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_expired", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r7"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "done", "video": {}}))
try:
    p = xai_mod.XAIVideoGenProvider()
    case("xai_generate_no_url", {"result": result_json(p.generate("a cat")),
                                 "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_generate_no_url", err(e))

# --- xAI edit / extend ---
reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r8"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "done", "video": {"url": "https://temp/x8.mp4"}}))
try:
    case("xai_edit", {"result": result_json(xai_mod.run_xai_video_edit(
        prompt="make it rain", video_url="https://cdn.x/v.mp4")),
        "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_edit", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
HTTPX_QUEUE.append(resp_json(200, {"request_id": "r9"}))
HTTPX_QUEUE.append(resp_json(200, {"status": "done", "video": {"url": "https://temp/x9.mp4"}}))
try:
    case("xai_extend", {"result": result_json(xai_mod.run_xai_video_extend(
        prompt="continue", video_url="https://cdn.x/v.mp4", duration=12)),
        "requests": list(HTTPX_LOG)})
except Exception as e:
    case("xai_extend", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
try:
    case("xai_edit_bad_video", {"result": result_json(xai_mod.run_xai_video_edit(
        prompt="x", video_url="notaurl"))})
except Exception as e:
    case("xai_edit_bad_video", err(e))

reset()
XAI_CREDS.update({"api_key": "xai-key", "base_url": "https://api.x.ai/v1"})
try:
    case("xai_edit_no_prompt", {"result": result_json(xai_mod.run_xai_video_edit(
        prompt="  ", video_url="https://cdn.x/v.mp4"))})
except Exception as e:
    case("xai_edit_no_prompt", err(e))

# ===========================================================================
# DeepInfra — catalog filter + OpenAI-compatible engine (fake openai SDK)
# ===========================================================================
DI_FIXTURE = [
    {"id": "Wan-AI/Wan2.2-T2V-A14B", "metadata": {"tags": ["video-gen"],
     "description": "Wan text to video model with great motion and a very long description that goes on and on beyond eighty characters for sure yes"}},
    {"id": "owner/p-video", "metadata": {"tags": ["video-gen", "chat"], "description": "short"}},
    {"id": "owner/chat-only", "metadata": {"tags": ["chat"], "description": "chat"}},
    {"id": "owner/nostub", "metadata": None},
    {"id": "owner/notags", "metadata": {"description": "no tags here"}},
    {"metadata": {"tags": ["video-gen"]}},
]
reset()
DI_MODELS.extend([
    {"id": "Wan-AI/Wan2.2-T2V-A14B", "metadata": {"tags": ["video-gen"], "description": "Wan text to video"}},
    {"id": "owner/p-video", "metadata": {"tags": ["video-gen"], "description": "short"}},
    {"id": "owner/chat-only", "metadata": {"tags": ["chat"], "description": "chat"}},
    {"id": "owner/nostub", "metadata": None},
])
# _fetch_deepinfra_models_by_tag ka asal filter yaha seedha chalao (fixture catalog par).
_real_tag_fn = cli_models._fetch_deepinfra_models_by_tag
cli_models._fetch_deepinfra_models_by_tag = lambda tag, **kw: [
    {"id": i["id"], "metadata": i["metadata"]}
    for i in DI_FIXTURE
    if i.get("id") and i.get("metadata") is not None and "video-gen" in (i["metadata"].get("tags") or [])
]
case("di_models_filter", {"rows": di_mod.DeepInfraVideoGenProvider().list_models()})
cli_models._fetch_deepinfra_models_by_tag = _real_tag_fn
case("di_capabilities", {"caps": di_mod.DeepInfraVideoGenProvider().capabilities()})
case("di_setup_schema", {"schema": di_mod.DeepInfraVideoGenProvider().get_setup_schema()})

# --- DeepInfra generate via real engine ---
reset()
SECRETS["DEEPINFRA_API_KEY"] = "di-key"
DI_MODELS.extend([{"id": "Wan-AI/Wan2.2-T2V-A14B", "metadata": {"tags": ["video-gen"], "description": "Wan"}}])
OPENAI_QUEUE.append(FakeVideoObj(id="job-1", status="completed",
                                 data=[{"url": "https://cdn.di/v.mp4"}]))
try:
    p = di_mod.DeepInfraVideoGenProvider()
    case("di_generate", {"result": result_json(p.generate("a cat", duration=5)),
                         "create": OPENAI_LOG[0]["create"],
                         "openai_calls": list(OPENAI_LOG), "saves": list(SAVE_LOG)})
except Exception as e:
    case("di_generate", err(e))

reset()
SECRETS["DEEPINFRA_API_KEY"] = "di-key"
DI_MODELS.extend([{"id": "Wan-AI/Wan2.2-T2V-A14B", "metadata": {"tags": ["video-gen"], "description": "Wan"}}])
OPENAI_QUEUE.append(FakeVideoObj(id="job-1", status="queued"))
OPENAI_QUEUE.append(FakeVideoObj(id="job-1", status="completed",
                                 data=[{"url": "https://cdn.di/v2.mp4"}]))
try:
    p = di_mod.DeepInfraVideoGenProvider()
    case("di_generate_poll", {"result": result_json(p.generate("a cat", duration=5)),
                              "create": OPENAI_LOG[0]["create"],
                              "openai_calls": list(OPENAI_LOG), "saves": list(SAVE_LOG)})
except Exception as e:
    case("di_generate_poll", err(e))

reset()
SECRETS["DEEPINFRA_API_KEY"] = "di-key"
DI_MODELS.extend([{"id": "Wan-AI/Wan2.2-T2V-A14B", "metadata": {"tags": ["video-gen"], "description": "Wan"}}])
OPENAI_QUEUE.append(FakeVideoObj(id="job-1", status="failed", error="boom"))
try:
    p = di_mod.DeepInfraVideoGenProvider()
    case("di_generate_failed", {"result": result_json(p.generate("a cat")),
                                "create": OPENAI_LOG[0]["create"],
                                "openai_calls": list(OPENAI_LOG)})
except Exception as e:
    case("di_generate_failed", err(e))

reset()
SECRETS["DEEPINFRA_API_KEY"] = "di-key"
DI_MODELS.extend([{"id": "Wan-AI/Wan2.2-T2V-A14B", "metadata": {"tags": ["video-gen"], "description": "Wan"}}])
OPENAI_QUEUE.append(FakeVideoObj(id="job-1", status="completed", data=[]))
OPENAI_QUEUE.append(FakeReader(b"FAKEVIDEO"))
try:
    p = di_mod.DeepInfraVideoGenProvider()
    case("di_generate_content_fallback", {"result": result_json(p.generate("a cat")),
                                          "create": OPENAI_LOG[0]["create"],
                                          "openai_calls": list(OPENAI_LOG),
                                          "saves": list(SAVE_LOG)})
except Exception as e:
    case("di_generate_content_fallback", err(e))

reset()
SECRETS["DEEPINFRA_API_KEY"] = "di-key"
DI_MODELS.clear()
try:
    p = di_mod.DeepInfraVideoGenProvider()
    case("di_generate_no_model", {"result": result_json(p.generate("a cat"))})
except Exception as e:
    case("di_generate_no_model", err(e))

reset()
try:
    p = di_mod.DeepInfraVideoGenProvider()
    case("di_generate_no_key", {"result": result_json(p.generate("a cat"))})
except Exception as e:
    case("di_generate_no_key", err(e))

reset()
SECRETS["DEEPINFRA_API_KEY"] = "di-key"
DI_MODELS.extend([{"id": "Wan-AI/Wan2.2-T2V-A14B", "metadata": {"tags": ["video-gen"], "description": "Wan"}}])
try:
    p = di_mod.DeepInfraVideoGenProvider()
    case("di_generate_no_prompt", {"result": result_json(p.generate("   "))})
except Exception as e:
    case("di_generate_no_prompt", err(e))

# ===========================================================================
# OpenRouter — pure functions + generate (fake requests.Session)
# ===========================================================================
OR_ENTRY = {
    "id": "minimax/hailuo-3-max", "name": "MiniMax: Hailuo 3 Max",
    "supported_durations": [5, 6, 8, 10, 15],
    "supported_resolutions": ["768p", "480p"],
    "supported_aspect_ratios": ["21:9", "16:9", "4:3", "1:1", "3:4", "9:16"],
    "supported_frame_images": ["first_frame", "last_frame"],
    "generate_audio": False, "seed": False,
    "pricing_skus": {"duration_seconds_480p": "0.05", "duration_seconds_768p": "0.08"},
}
case("or_price_label", {
    "range": or_mod._price_label({"duration_seconds_480p": "0.05", "duration_seconds_768p": "0.08"}),
    "single": or_mod._price_label({"duration_seconds_480p": "0.10"}),
    "cents": or_mod._price_label({"cents_per_second_output": "5"}),
    "token": or_mod._price_label({"tokens": "1"}),
    "empty": or_mod._price_label({}),
    "nondict": or_mod._price_label("x"),
})
case("or_ratio", {
    "169": or_mod._ratio("16:9"),
    "bad": or_mod._ratio("bad"),
    "zero": or_mod._ratio("1:0"),
})
case("or_nearest", {
    "dur7": or_mod._nearest(7, [5, 6, 8, 10]),
    "dur9": or_mod._nearest(9, [5, 6, 8, 10]),
    "dur5": or_mod._nearest(5, [5, 6, 8, 10]),
    "res1080": or_mod._nearest("1080p", ["768p", "480p"], or_mod._RESOLUTION_HEIGHT),
    "res720": or_mod._nearest("720p", ["480p", "1080p"], or_mod._RESOLUTION_HEIGHT),
    "res_unknown": or_mod._nearest("9K", ["768p", "480p"], or_mod._RESOLUTION_HEIGHT),
    "ar43": or_mod._nearest("4:3", ["16:9", "1:1"]),
    "ar_empty": or_mod._nearest("16:9", []),
})
case("or_is_generative", {
    "yes": or_mod._is_generative({"supported_durations": [5]}),
    "no": or_mod._is_generative({}),
    "empty": or_mod._is_generative({"supported_durations": []}),
})
case("or_entry_caps", {
    "full": or_mod._entry_capabilities(OR_ENTRY),
    "empty": or_mod._entry_capabilities({}),
})
case("or_build_payload", {"payload": or_mod._build_payload(
    OR_ENTRY, model="minimax/hailuo-3-max", prompt="a cat",
    image_url="https://x/i.png",
    reference_image_urls=["https://x/a.png", "https://x/b.png", "https://x/c.png", "https://x/d.png"],
    duration=7, aspect_ratio="4:3", resolution="1080p", audio=True, seed=5)})
case("or_build_payload_text", {"payload": or_mod._build_payload(
    OR_ENTRY, model="minimax/hailuo-3-max", prompt="a cat",
    image_url=None, reference_image_urls=None,
    duration=None, aspect_ratio="16:9", resolution="720p", audio=None, seed=None)})
case("or_acceptable_ref", {
    "https": or_mod._acceptable_image_ref("https://x/i.png"),
    "data": or_mod._acceptable_image_ref("data:image/png;base64,AAA"),
    "http": or_mod._acceptable_image_ref("http://x/i.png"),
    "local": or_mod._acceptable_image_ref("/tmp/x.png"),
})
case("or_fallback_catalog", {"catalog": or_mod._FALLBACK_CATALOG})

# --- OpenRouter catalog / list_models (fake requests.get) ---
reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
REQ_GET_RESPONSES.append(Exception("network down"))
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_catalog_fallback", {"models": p.list_models()})
except Exception as e:
    case("or_catalog_fallback", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"data": [
    dict(OR_ENTRY),
    {"id": "google/veo-3.1", "name": "Veo 3.1",
     "supported_durations": [4, 6, 8], "supported_resolutions": ["720p", "1080p"],
     "supported_aspect_ratios": ["16:9", "9:16"], "supported_frame_images": ["first_frame"],
     "generate_audio": True, "seed": True,
     "pricing_skus": {"duration_seconds_720p": "0.20"}},
    {"id": "edit-only-model", "name": "Edit only",
     "supported_resolutions": ["720p"]},
]}))
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_list_models", {"models": p.list_models()})
except Exception as e:
    case("or_list_models", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
CONFIG["video_gen"] = {"model": "google/veo-3.1"}
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"data": [
    {"id": "google/veo-3.1", "name": "Veo 3.1",
     "supported_durations": [4, 6, 8], "supported_resolutions": ["720p", "1080p"],
     "supported_aspect_ratios": ["16:9", "9:16"], "supported_frame_images": ["first_frame"],
     "generate_audio": True, "seed": True,
     "pricing_skus": {"duration_seconds_720p": "0.20"}},
]}))
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_capabilities_known", {"caps": p.capabilities()})
except Exception as e:
    case("or_capabilities_known", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
CONFIG["video_gen"] = {"model": "brand-new/model"}
REQ_GET_RESPONSES.append(Exception("down"))
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_capabilities_unknown", {"caps": p.capabilities()})
except Exception as e:
    case("or_capabilities_unknown", err(e))

case("or_setup_schema", {"schema": or_mod.OpenRouterVideoGenProvider().get_setup_schema()})

# --- OpenRouter generate ---
reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"data": [dict(OR_ENTRY)]}))
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"id": "job-9"}))
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"status": "completed",
                                               "usage": {"cost": 0.25}}))
SAVE_LOG.clear()
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_generate", {"result": result_json(p.generate(
        "a cat", duration=7, aspect_ratio="16:9", resolution="720p")),
        "requests": list(REQ_LOG), "saves": list(SAVE_LOG)})
except Exception as e:
    case("or_generate", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"data": [dict(OR_ENTRY)]}))
REQ_GET_RESPONSES.append(FakeReqResponse(400, {"error": {"message": "bad model"}}))
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_generate_400", {"result": result_json(p.generate("a cat")),
                             "requests": list(REQ_LOG)})
except Exception as e:
    case("or_generate_400", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"data": [dict(OR_ENTRY)]}))
REQ_GET_RESPONSES.append(FakeReqResponse(200, {}))
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_generate_no_job_id", {"result": result_json(p.generate("a cat")),
                                   "requests": list(REQ_LOG)})
except Exception as e:
    case("or_generate_no_job_id", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"data": [dict(OR_ENTRY)]}))
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"id": "job-10"}))
REQ_GET_RESPONSES.append(FakeReqResponse(200, {"status": "failed", "error": "render fail"}))
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_generate_job_failed", {"result": result_json(p.generate("a cat")),
                                    "requests": list(REQ_LOG)})
except Exception as e:
    case("or_generate_job_failed", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_generate_bad_image", {"result": result_json(p.generate(
        "a cat", image_url="http://x/i.png"))})
except Exception as e:
    case("or_generate_bad_image", err(e))

reset()
RUNTIME.update({"api_key": "or-key", "base_url": "https://openrouter.ai/api/v1"})
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_generate_no_prompt", {"result": result_json(p.generate("   "))})
except Exception as e:
    case("or_generate_no_prompt", err(e))

reset()
try:
    p = or_mod.OpenRouterVideoGenProvider()
    case("or_generate_no_key", {"result": result_json(p.generate("a cat"))})
except Exception as e:
    case("or_generate_no_key", err(e))

# ===========================================================================
# Contract shapes (asal success/error_response)
# ===========================================================================
case("contract_success", {"out": vgp_mod.success_response(
    video="https://x/v.mp4", model="m", prompt="hi", modality="text",
    aspect_ratio="16:9", duration=5, provider="fal",
    extra={"endpoint": "e", "model": "ignored"})})
case("contract_error", {"out": vgp_mod.error_response(
    error="boom", error_type="api_error", provider="xai", model="m",
    prompt="hi", aspect_ratio="16:9")})
class _DummyVideoGenProvider(vgp_mod.VideoGenProvider):
    name = "dummy"

    def generate(self, prompt, **kw):
        raise NotImplementedError


case("contract_caps_default", {"caps": _DummyVideoGenProvider().capabilities()})
