#!/usr/bin/env python3
"""Context engine oracle — asal Python vs Kotlin.

Asal: `agent/context_engine.py` (ABC + sanitize + status message),
`agent/context_compressor.py` ka `resolve_model_threshold` (+ rank helper,
AST se nikala — poora module heavy deps khinchta hai), aur
`plugins/context_engine/__init__.py` (discovery/registry — REAL module,
fake dir tree par chalaya).
Kotlin: `agent/ContextEngine.kt` + `ContextEngineRegistry.kt` +
`CompressorContextEngine.kt` (notes/context_engine_test/Main.kt).

Har case `CASE|tag|{json}` chhapta hai; compare.py Kotlin output se milata hai.
"""
import ast
import importlib.util
import json
import sys
import tempfile
import types
from pathlib import Path

REPO = Path("/home/hatch/workspace/own-app-lab/sources/hermes/repo")
sys.path.insert(0, str(REPO))
sys.dont_write_bytecode = True


def case(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, ensure_ascii=False, sort_keys=True)))


def load_by_path(name, path):
    spec = importlib.util.spec_from_file_location(name, str(path))
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


# ── Stubs (asal module load karne ke liye) ──
agent_pkg = types.ModuleType("agent")
agent_pkg.__path__ = [str(REPO / "agent")]
sys.modules["agent"] = agent_pkg

file_safety = types.ModuleType("agent.file_safety")
file_safety._BLOCKED_PROJECT_ENV_BASENAMES = set()
file_safety._hermes_dirs = lambda: []
sys.modules["agent.file_safety"] = file_safety

load_by_path("agent.compression_marker", REPO / "agent/compression_marker.py")
load_by_path("agent.redact", REPO / "agent/redact.py")
ce = load_by_path("agent.context_engine", REPO / "agent/context_engine.py")
ContextEngine = ce.ContextEngine
sanitize_memory_context = ce.sanitize_memory_context
automatic_compaction_status_message = ce.automatic_compaction_status_message

# resolve_model_threshold + rank helper — AST se nikalo (poora module heavy hai).
_src = (REPO / "agent/context_compressor.py").read_text(encoding="utf-8")
_tree = ast.parse(_src)
_ns = {}
for _node in _tree.body:
    if isinstance(_node, ast.FunctionDef) and _node.name in (
            "_model_threshold_key_rank", "resolve_model_threshold"):
        _code = compile(ast.Module(body=[_node], type_ignores=[]), "threshold", "exec")
        exec(_code, _ns)
resolve_model_threshold = _ns["resolve_model_threshold"]

# context_engine.update_model() lazy-import karta hai agent.context_compressor —
# stub me sirf resolve_model_threshold do (poora module heavy deps khinchta hai).
cc_stub = types.ModuleType("agent.context_compressor")
cc_stub.resolve_model_threshold = resolve_model_threshold
sys.modules["agent.context_compressor"] = cc_stub

# utils stub (read_plugin_description ke liye) + hermes_cli stub.
utils_mod = types.ModuleType("utils")


def _fast_safe_load(stream):
    from ruamel.yaml import YAML
    return YAML(typ="safe").load(stream)


utils_mod.fast_safe_load = _fast_safe_load
sys.modules["utils"] = utils_mod

hermes_cli_pkg = types.ModuleType("hermes_cli")
hermes_cli_pkg.__path__ = []
sys.modules["hermes_cli"] = hermes_cli_pkg
isolation_mod = types.ModuleType("hermes_cli.plugin_isolation")
isolation_mod.user_plugin_host = lambda: None
isolation_mod.in_process_import_refusal = lambda *a, **k: None
sys.modules["hermes_cli.plugin_isolation"] = isolation_mod

import plugins.context_engine as ce_plugins  # noqa: E402
import plugins.plugin_loader as _loader  # noqa: E402

# ── Test engine (base contract ka deterministic roop) ──
MESSAGES = [{"role": "user", "content": "m%d" % i} for i in range(1, 13)]


class TestEngine(ContextEngine):
    def __init__(self, name="test-engine", thresholds=None):
        self._name = name
        self.model_thresholds = thresholds or {}

    @property
    def name(self):
        return self._name

    def update_from_response(self, usage):
        self.last_prompt_tokens = usage.get("prompt_tokens", 0)
        self.last_completion_tokens = usage.get("completion_tokens", 0)
        self.last_total_tokens = usage.get(
            "total_tokens", self.last_prompt_tokens + self.last_completion_tokens)

    def should_compress(self, prompt_tokens=None):
        tokens = prompt_tokens if prompt_tokens is not None else self.last_prompt_tokens
        return tokens >= self.threshold_tokens

    def compress(self, messages, current_tokens=None, focus_topic=None, force=False,
                 memory_context=""):
        if len(messages) <= self.protect_first_n + self.protect_last_n:
            return messages
        head = messages[:self.protect_first_n]
        tail = messages[-self.protect_last_n:] if self.protect_last_n else []
        middle = messages[self.protect_first_n:len(messages) - self.protect_last_n]
        summary = "SUMMARY: %d messages compacted" % len(middle)
        if focus_topic:
            summary += " focus: " + focus_topic
        if memory_context.strip():
            summary += "\nMEMORY: " + sanitize_memory_context(memory_context)
        return head + [{"role": "user", "content": summary}] + tail


def msg_list(msgs):
    return [{"role": m.get("role"), "content": m.get("content")} for m in msgs]


# ══ A. sanitize_memory_context ══
case("sanitize:short", sanitize_memory_context("  hello world  "))
case("sanitize:exact6000", sanitize_memory_context("A" * 6000))
case("sanitize:over6000", sanitize_memory_context("A" * 6001))
case("sanitize:long7000", sanitize_memory_context("B" * 7000))
case("sanitize:empty", sanitize_memory_context("   "))

# ══ B. automatic_compaction_status_message ══
_e1 = TestEngine()
case("statusmsg:default",
     automatic_compaction_status_message(_e1, phase="compress", default_message="  Compacting…  "))
_e2 = TestEngine()
_e2.emit_automatic_compaction_status = False
case("statusmsg:suppressed",
     automatic_compaction_status_message(_e2, phase="compress", default_message="Compacting…"))


class CustomEngine(TestEngine):
    def __init__(self, ret):
        super().__init__("custom-engine")
        self._ret = ret

    def get_automatic_compaction_status_message(self, *, phase, default_message, **context):
        return self._ret


case("statusmsg:custom",
     automatic_compaction_status_message(CustomEngine("Custom: compress"),
                                         phase="compress", default_message="Compacting…"))
case("statusmsg:formatter-none",
     automatic_compaction_status_message(CustomEngine(None),
                                         phase="compress", default_message="Compacting…"))
case("statusmsg:blank",
     automatic_compaction_status_message(CustomEngine("   "),
                                         phase="compress", default_message="Compacting…"))

# ══ C. resolve_model_threshold ══
_TH = {"gpt": 0.8, "openai:gpt": 0.9, "claude": 0.7}
case("threshold:empty", resolve_model_threshold("gpt-4o", {}, 0.75, "openai"))
case("threshold:no-model", resolve_model_threshold("", _TH, 0.75, "openai"))
case("threshold:bare", resolve_model_threshold("gpt-4o", _TH, 0.75, "anthropic"))
case("threshold:scoped-wins", resolve_model_threshold("gpt-4o", _TH, 0.75, "openai"))
case("threshold:scoped-wrong-provider", resolve_model_threshold("gpt-4o", _TH, 0.75, "xai"))
case("threshold:provider-case", resolve_model_threshold("gpt-4o", _TH, 0.75, "OpenAI"))
case("threshold:tie-bigger-key", resolve_model_threshold("aaab", {"aaa": 0.1, "aab": 0.2}, 0.75, ""))
case("threshold:longest-substr", resolve_model_threshold("gpt-4o-mini", {"gpt": 0.8, "gpt-4o": 0.85}, 0.75, ""))
case("threshold:empty-substr-scoped", resolve_model_threshold("gpt-4o", {"openai:": 0.66}, 0.75, "openai"))
case("threshold:no-match", resolve_model_threshold("llama-3", _TH, 0.75, "openai"))

# ══ D. Base engine behaviours ══
_eng = TestEngine()
_eng.update_model("gpt-4o", 200000, provider="openai")
# thresholds abhi empty hain — pehle thresholdPercent snapshot (0.75) hona chahiye.
case("engine:update-model-default", {"threshold_tokens": _eng.threshold_tokens,
                                     "threshold_percent": _eng.threshold_percent})
_eng2 = TestEngine(thresholds={"gpt": 0.8, "openai:gpt": 0.9})
_eng2.update_model("gpt-4o", 200000, provider="openai")
case("engine:update-model-scoped", {"threshold_tokens": _eng2.threshold_tokens,
                                    "threshold_percent": _eng2.threshold_percent})
_eng2.update_model("claude-x", 100000, provider="anthropic")
case("engine:update-model-fallback-snapshot", {"threshold_tokens": _eng2.threshold_tokens,
                                              "threshold_percent": _eng2.threshold_percent})

_eng3 = TestEngine()
_eng3.update_model("m", 100000)
_eng3.last_prompt_tokens = 75000
_eng3.last_completion_tokens = 100
_eng3.last_total_tokens = 75100
_eng3.compression_count = 3
case("engine:status-75", _eng3.get_status())
_eng3.last_prompt_tokens = -1
case("engine:status-sentinel-minus1", _eng3.get_status())
_eng3.last_prompt_tokens = 150000
case("engine:status-over100", _eng3.get_status())
_eng3.context_length = 0
case("engine:status-no-context", _eng3.get_status())

_eng4 = TestEngine()
_eng4.update_model("m", 100000)
_eng4.last_prompt_tokens = 5000
_eng4.compression_count = 3
_eng4.threshold_tokens = 75000
_eng4.on_session_reset()
case("engine:reset", {"last_prompt_tokens": _eng4.last_prompt_tokens,
                      "last_completion_tokens": _eng4.last_completion_tokens,
                      "last_total_tokens": _eng4.last_total_tokens,
                      "compression_count": _eng4.compression_count,
                      "threshold_tokens": _eng4.threshold_tokens})

_eng5 = TestEngine()
_eng5.update_model("m", 100000)
case("engine:should-compress", {
    "above": _eng5.should_compress(80000),
    "below": _eng5.should_compress(10000),
    "none-uses-last": (lambda: (_eng5.__setattr__("last_prompt_tokens", 80000),
                                _eng5.should_compress())[1])(),
    "info-above": _eng5.should_compress_info(80000),
    "info-below": _eng5.should_compress_info(10000),
})
case("engine:compress", msg_list(_eng5.compress(MESSAGES)))
case("engine:compress-focus", msg_list(_eng5.compress(MESSAGES, focus_topic="billing")))
case("engine:compress-memory", msg_list(_eng5.compress(MESSAGES, memory_context="  hello world  ")))
case("engine:compress-small", msg_list(_eng5.compress(MESSAGES[:5])))
case("engine:prune-noop", [msg_list(_eng5.prune_tool_results_only(MESSAGES)[0]),
                           _eng5.prune_tool_results_only(MESSAGES)[1]])
case("engine:select-null", _eng5.select_context(MESSAGES))
case("engine:has-content", _eng5.has_content_to_compress(MESSAGES))
case("engine:tools", {"schemas": _eng5.get_tool_schemas(),
                      "unknown": _eng5.handle_tool_call("nope", {})})
_orig = TestEngine()
_orig.update_model("m", 100000)
_orig.last_prompt_tokens = 4242
_orig.compression_count = 2
_clone = _orig.clone_for_agent()
_clone.last_prompt_tokens = 1
_clone.compression_count = 9
case("engine:clone", {"orig_last": _orig.last_prompt_tokens,
                      "orig_count": _orig.compression_count,
                      "clone_last": _clone.last_prompt_tokens,
                      "clone_count": _clone.compression_count,
                      "clone_threshold": _clone.threshold_tokens,
                      "same_object": _clone is _orig})

# ══ E. Compressor adapter (Python mirror — Kotlin CompressorContextEngine jaisa) ══
CLOCK = [1_000_000]


class CompressorMirror(ContextEngine):
    def __init__(self, fn):
        self._fn = fn
        self._calls = []
        self.awaiting_real_usage_after_compression = False
        self.last_real_prompt_tokens = 0
        self.provider_omits_usage = False
        self._cooldown_until = 0
        self._ineffective = 0

    @property
    def name(self):
        return "compressor"

    def update_from_response(self, usage):
        self.last_prompt_tokens = usage.get("prompt_tokens", 0)
        self.last_completion_tokens = usage.get("completion_tokens", 0)
        self.last_total_tokens = usage.get(
            "total_tokens", self.last_prompt_tokens + self.last_completion_tokens)
        self.last_real_prompt_tokens = self.last_prompt_tokens
        self.awaiting_real_usage_after_compression = False

    def _block_reason(self):
        remaining = self._cooldown_until - CLOCK[0]
        if remaining > 0:
            return "cooldown:%d" % round(remaining / 1000)
        return "ineffective" if self._ineffective >= 2 else None

    def should_compress(self, prompt_tokens=None):
        return self.should_compress_info(prompt_tokens)[0]

    def should_compress_info(self, prompt_tokens=None):
        tokens = prompt_tokens if prompt_tokens is not None else self.last_prompt_tokens
        if tokens < self.threshold_tokens:
            return False, None
        reason = self._block_reason()
        if reason is not None:
            return False, reason
        return True, None

    def should_defer_preflight_to_real_usage(self, rough_tokens):
        if rough_tokens < self.threshold_tokens:
            return False
        if self.awaiting_real_usage_after_compression:
            return True
        if self.last_real_prompt_tokens >= self.threshold_tokens:
            return False
        return not self.provider_omits_usage

    def has_content_to_compress(self, messages):
        return len(messages) > self.protect_first_n + self.protect_last_n

    def compress(self, messages, current_tokens=None, focus_topic=None, force=False,
                 memory_context=""):
        if force:
            self._cooldown_until = 0
        try:
            result = self._fn(messages, focus_topic, force, memory_context)
            self.compression_count += 1
            self.last_prompt_tokens = -1
            self.awaiting_real_usage_after_compression = True
            return result
        except Exception:
            self._cooldown_until = CLOCK[0] + 600_000
            return messages


def _fake_fn(messages, focus_topic, force, memory_context):
    return messages[:1] + [{"role": "user", "content": "FAKE-SUMMARY"}] + messages[-1:]


def _failing_fn(messages, focus_topic, force, memory_context):
    raise RuntimeError("llm down")


_ad = CompressorMirror(_fake_fn)
_ad.update_model("m", 100000)
case("adapter:should-compress", {
    "above": _ad.should_compress_info(80000),
    "below": _ad.should_compress_info(10000),
    "none-last0": _ad.should_compress_info(),
})
_ad.update_from_response({"prompt_tokens": 100, "completion_tokens": 50})
case("adapter:update-no-total", {"last_total": _ad.last_total_tokens,
                                 "last_real": _ad.last_real_prompt_tokens})
_ad.update_from_response({"prompt_tokens": 100, "completion_tokens": 50, "total_tokens": 999})
case("adapter:update-with-total", {"last_total": _ad.last_total_tokens})
_ad2 = CompressorMirror(_fake_fn)
_ad2.update_model("m", 100000)
_res = _ad2.compress(MESSAGES, focus_topic="billing", memory_context="hello")
case("adapter:compress-ok", {"messages": msg_list(_res),
                             "count": _ad2.compression_count,
                             "last_prompt": _ad2.last_prompt_tokens,
                             "awaiting": _ad2.awaiting_real_usage_after_compression,
                             "status_last": _ad2.get_status()["last_prompt_tokens"]})
_ad3 = CompressorMirror(_failing_fn)
_ad3.update_model("m", 100000)
_res3 = _ad3.compress(MESSAGES)
case("adapter:compress-fail", {"messages": msg_list(_res3),
                               "info": _ad3.should_compress_info(80000)})
_ad4 = CompressorMirror(_fake_fn)
_ad4.update_model("m", 100000)
_ad4._ineffective = 2
case("adapter:ineffective", _ad4.should_compress_info(80000))
_ad5 = CompressorMirror(_fake_fn)
_ad5.update_model("m", 100000)
_ad5.awaiting_real_usage_after_compression = True
case("adapter:defer", {
    "below": _ad5.should_defer_preflight_to_real_usage(10000),
    "awaiting": _ad5.should_defer_preflight_to_real_usage(80000),
})
_ad5.awaiting_real_usage_after_compression = False
_ad5.last_real_prompt_tokens = 80000
case("adapter:defer-real-anchored", _ad5.should_defer_preflight_to_real_usage(80000))
_ad5.last_real_prompt_tokens = 0
_ad5.provider_omits_usage = True
case("adapter:defer-omits-usage", _ad5.should_defer_preflight_to_real_usage(80000))
_ad5.provider_omits_usage = False
case("adapter:defer-plain", _ad5.should_defer_preflight_to_real_usage(80000))
case("adapter:has-content", {"big": _ad5.has_content_to_compress(MESSAGES),
                             "small": _ad5.has_content_to_compress(MESSAGES[:5])})

# ══ F. Registry — REAL discovery, fake dir tree ══
TMP = Path(tempfile.mkdtemp(prefix="ce_oracle_"))
BUNDLED = TMP / "bundled"
USER = TMP / "user"
for _d, _name, _engine_name, _desc, _body in [
        (BUNDLED, "fake_one", "fake-one", "Fake one engine", None),
        (BUNDLED, "fake_two", "fake-two", "Fake two engine", "RAISE"),
        (USER, "fake_one", "fake-one-user", "User fake one", None),
        (USER, "fake_three", "fake-three", "Fake three engine", None),
        (USER, "not_engine", "not-engine", "Not an engine", "PLAIN")]:
    _dir = _d / _name
    _dir.mkdir(parents=True, exist_ok=True)
    (_dir / "plugin.yaml").write_text('description: "%s"\n' % _desc, encoding="utf-8")
    if _body == "RAISE":
        (_dir / "__init__.py").write_text(
            "# ContextEngine fake that fails to import (register_context_engine)\n"
            "raise RuntimeError('boom on import')\n", encoding="utf-8")
    elif _body == "PLAIN":
        (_dir / "__init__.py").write_text("X = 1\n", encoding="utf-8")
    else:
        (_dir / "__init__.py").write_text(
            "from agent.context_engine import ContextEngine\n\n\n"
            "class _Engine(ContextEngine):\n"
            "    @property\n"
            "    def name(self):\n"
            "        return %r\n\n"
            "    def update_from_response(self, usage):\n"
            "        pass\n\n"
            "    def should_compress(self, prompt_tokens=None):\n"
            "        return False\n\n"
            "    def compress(self, messages, current_tokens=None, focus_topic=None,\n"
            "                 force=False, memory_context=''):\n"
            "        return messages\n\n\n"
            "def register(ctx):\n"
            "    ctx.register_context_engine(_Engine())\n" % _engine_name, encoding="utf-8")

ce_plugins._CONTEXT_ENGINE_PLUGINS_DIR = BUNDLED
_loader.user_plugins_dir = lambda: USER

case("registry:discover", [
    {"name": n, "description": d, "is_available": a}
    for (n, d, a) in ce_plugins.discover_context_engines()])
case("registry:find", {
    "fake_one": ("bundled" if ce_plugins.find_engine_dir("fake_one") == BUNDLED / "fake_one" else
                 "user" if ce_plugins.find_engine_dir("fake_one") else None),
    "fake_three": ("user" if ce_plugins.find_engine_dir("fake_three") == USER / "fake_three" else
                   "bundled" if ce_plugins.find_engine_dir("fake_three") else None),
    "not_engine": ce_plugins.find_engine_dir("not_engine") is None,
    "missing": ce_plugins.find_engine_dir("missing") is None,
})
case("registry:load", {
    "fake_one": (lambda e: e.name if e else None)(ce_plugins.load_context_engine("fake_one")),
    "fake_two": ce_plugins.load_context_engine("fake_two") is None,
    "fake_three": (lambda e: e.name if e else None)(ce_plugins.load_context_engine("fake_three")),
    "not_engine": ce_plugins.load_context_engine("not_engine") is None,
    "missing": ce_plugins.load_context_engine("missing") is None,
})


def _select(name, compressor_fn, candidate=None):
    """agent_init.py::_select_context_engine ka chhota roop."""
    if name == "compressor":
        return {"name": compressor_fn().name, "source": "builtin"}
    selected = ce_plugins.load_context_engine(name)
    if selected is not None:
        return {"name": selected.name, "source": "plugin"}
    if candidate is not None and candidate.name == name:
        try:
            return {"name": candidate.clone_for_agent().name, "source": "plugin-clone"}
        except Exception:
            return {"name": compressor_fn().name, "source": "fallback-copy-failed"}
    return {"name": compressor_fn().name, "source": "fallback-not-found"}


def _compressor_fn():
    return CompressorMirror(_fake_fn)


class _CopyFailEngine(TestEngine):
    def __init__(self):
        super().__init__("fake_copyfail")

    def clone_for_agent(self):
        raise RuntimeError("cannot copy locks")


case("registry:select", {
    "compressor": _select("compressor", _compressor_fn),
    "fake_one": _select("fake_one", _compressor_fn),
    "missing": _select("missing", _compressor_fn),
    "fake_clone": _select("fake_clone", _compressor_fn, candidate=TestEngine("fake_clone")),
    "fake_copyfail": _select("fake_copyfail", _compressor_fn,
                             candidate=_CopyFailEngine()),
})
