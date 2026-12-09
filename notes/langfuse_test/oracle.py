#!/usr/bin/env python3
"""Langfuse oracle — Kotlin vs asal Python (plugins/observability/langfuse/).

Asal plugin ko importlib se load karta hai; bhari dependencies stub hain:
`langfuse` SDK absent (Langfuse=None), `agent.secret_scope.get_secret` fake
dict se, `agent.redact.redact_sensitive_text` deterministic fake (dono taraf
wahi lambda — redact ka asal port `memory/EgressRedaction.kt` me pehle se
verified hai), `hermes_constants`, `agent.usage_pricing` canned stubs.
Har case `CASE|name|json` print karta hai — wahi tags `Main.kt` bhi print karta hai.
"""
import importlib.util
import json
import os
import sys
import types

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "../../../sources/hermes/repo"))
sys.dont_write_bytecode = True


def emit(tag, value):
    print("CASE|" + tag + "|" + json.dumps(value, ensure_ascii=False, default=str))


def stub_module(name, **attrs):
    mod = types.ModuleType(name)
    for key, val in attrs.items():
        setattr(mod, key, val)
    sys.modules[name] = mod
    return mod


def make_pkg(name, path):
    mod = types.ModuleType(name)
    mod.__path__ = [path]
    sys.modules[name] = mod
    return mod


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


# --- stubs ---
FAKE_SECRETS = {}


def _fake_redact(text, force=False, **kw):
    return text.replace("sk-ant-secret", "[REDACTED]")


stub_module("agent", __path__=[])
make_pkg("agent", os.path.join(REPO, "agent"))
stub_module("agent.secret_scope", get_secret=lambda name: FAKE_SECRETS.get(name, ""))
stub_module("agent.redact", redact_sensitive_text=_fake_redact)
stub_module(
    "hermes_constants",
    get_hermes_home_override=lambda: None,
    hermes_home_key=lambda path=None: "home",
)

from dataclasses import dataclass


@dataclass
class CanonicalUsage:
    input_tokens: int = 0
    output_tokens: int = 0
    cache_read_tokens: int = 0
    cache_write_tokens: int = 0
    reasoning_tokens: int = 0
    request_count: int = 1


@dataclass
class _Route:
    billing_mode: str = "metered"


@dataclass
class _Cost:
    amount_usd: object = None
    status: str = ""


@dataclass
class _Entry:
    input_cost_per_million: object = None
    output_cost_per_million: object = None
    cache_read_cost_per_million: object = None
    cache_write_cost_per_million: object = None


def _normalize_usage(raw, provider="", api_mode=""):
    if raw is None:
        return CanonicalUsage()
    return CanonicalUsage(
        input_tokens=raw.get("input_tokens", 0) or 0,
        output_tokens=raw.get("output_tokens", 0) or 0,
        cache_read_tokens=raw.get("cache_read_tokens", 0) or 0,
        cache_write_tokens=raw.get("cache_write_tokens", 0) or 0,
        reasoning_tokens=raw.get("reasoning_tokens", 0) or 0,
    )


def _resolve_billing_route(model, provider="", base_url=""):
    return _Route(billing_mode="subscription_included" if model == "sub-model" else "metered")


def _estimate_usage_cost(model, canonical, provider="", base_url="", api_key=""):
    if model == "noprice-model":
        return _Cost(amount_usd=None, status="unknown")
    if model == "incl-model":
        return _Cost(amount_usd=0.009, status="included")
    return _Cost(amount_usd=0.0042, status="ok")


def _get_pricing_entry(model, provider="", base_url=""):
    # Asal rates Decimal hote hain (Decimal * float TypeError deta hai — stub me
    # float dene se breakdown chup-chaap gayab ho jata hai).
    from decimal import Decimal
    if model == "gpt-x":
        return _Entry(input_cost_per_million=Decimal("1.0"), output_cost_per_million=Decimal("2.0"),
                      cache_read_cost_per_million=Decimal("0.5"), cache_write_cost_per_million=Decimal("1.5"))
    return None


stub_module(
    "agent.usage_pricing",
    CanonicalUsage=CanonicalUsage,
    normalize_usage=_normalize_usage,
    estimate_usage_cost=_estimate_usage_cost,
    resolve_billing_route=_resolve_billing_route,
    get_pricing_entry=_get_pricing_entry,
)

lf = load("langfuse_plugin", os.path.join(REPO, "plugins/observability/langfuse/__init__.py"))

import re

THREAD_RE = re.compile(r"thread:\d+")


def norm(v):
    if isinstance(v, str):
        return THREAD_RE.sub("thread:THREAD", v)
    if isinstance(v, list):
        return [norm(x) for x in v]
    if isinstance(v, dict):
        return {k: norm(x) for k, x in v.items()}
    return v


def set_env(**kw):
    old = {}
    for k, v in kw.items():
        old[k] = os.environ.get(k)
        if v is None:
            os.environ.pop(k, None)
        else:
            os.environ[k] = v
    return old


def restore_env(old):
    for k, v in old.items():
        if v is None:
            os.environ.pop(k, None)
        else:
            os.environ[k] = v


def main():
    # --- capture mode ---
    old = set_env(HERMES_LANGFUSE_CAPTURE=None)
    emit("capture_default", lf._capture_mode())
    old = set_env(HERMES_LANGFUSE_CAPTURE="metadata")
    emit("capture_metadata", lf._capture_mode())
    restore_env(old)
    old = set_env(HERMES_LANGFUSE_CAPTURE="FULL")
    emit("capture_full_upper", lf._capture_mode())
    restore_env(old)
    old = set_env(HERMES_LANGFUSE_CAPTURE="bogus")
    emit("capture_invalid", lf._capture_mode())
    restore_env(old)

    # --- key validation ---
    emit("key_valid", [lf._validate_langfuse_key("HERMES_LANGFUSE_PUBLIC_KEY", "pk-lf-abc123"),
                       lf._validate_langfuse_key("HERMES_LANGFUSE_SECRET_KEY", "sk-lf-xyz")])
    emit("key_bad", [lf._validate_langfuse_key("HERMES_LANGFUSE_PUBLIC_KEY", "abc"),
                     lf._validate_langfuse_key("HERMES_LANGFUSE_SECRET_KEY", "short-secret-key"),
                     lf._validate_langfuse_key("HERMES_LANGFUSE_PUBLIC_KEY", ""),
                     lf._validate_langfuse_key("UNKNOWN_ENV", "whatever")])

    # --- trace key / request key / duration ---
    emit("trace_key", [norm(lf._trace_key("t1", "s1", turn_id="turn9")),
                       lf._trace_key("t1", "s1", api_request_id="api7"),
                       lf._trace_key("t1", "s1"),
                       lf._trace_key("", "s1"),
                       norm(lf._trace_key("", ""))])
    emit("request_key", [lf._request_key(0), lf._request_key(5), lf._request_key(None)])
    emit("duration_meta", [lf._duration_meta(1.23456), lf._duration_meta(0), lf._duration_meta(None),
                           lf._duration_meta(-1), lf._duration_meta(2.5)])

    # --- truncate ---
    old = set_env(HERMES_LANGFUSE_CAPTURE="sanitized")
    emit("truncate_short", lf._truncate_text("hello", 12000))
    emit("truncate_long", lf._truncate_text("abcdefghij" * 5, 20))
    emit("truncate_data_uri", lf._truncate_text("data:image/png;base64," + "A" * 100, 12000))
    emit("truncate_data_uri_plain", lf._truncate_text("data:text/plain,hello world", 12000))
    emit("truncate_redact_first", lf._truncate_text("prefix sk-ant-secret " + "x" * 30, 20))
    restore_env(old)
    old = set_env(HERMES_LANGFUSE_CAPTURE="full")
    emit("truncate_full_no_redact", lf._truncate_text("prefix sk-ant-secret " + "x" * 30, 20))
    restore_env(old)

    # --- maybe_parse_json_string ---
    emit("parse_json", [lf._maybe_parse_json_string('{"a": 1}'),
                        lf._maybe_parse_json_string('{"a": 1} trailing words'),
                        lf._maybe_parse_json_string('{"a": 1} [Hint: look here]'),
                        lf._maybe_parse_json_string('[1, 2] tail'),
                        lf._maybe_parse_json_string('not json'),
                        lf._maybe_parse_json_string('{"a": }'),
                        lf._maybe_parse_json_string('{"a": 1, "_hint": "x"} [Hint: y]'),
                        lf._maybe_parse_json_string('  {"a": 1}  '),
                        lf._maybe_parse_json_string('"just a string"'),
                        lf._maybe_parse_json_string('123')])

    # --- normalize_payload (read_file) ---
    lines60 = "\n".join(f"{i}|line {i}" for i in range(1, 61))
    rf = {"content": lines60, "total_lines": 60, "file_size": 500, "is_binary": False,
          "is_image": False, "mime_type": "text/plain"}
    emit("normalize_readfile_long", lf._normalize_payload(rf, tool_name="read_file",
                                                          args={"path": "/a/b.py", "offset": 0, "limit": 60}))
    lines5 = "\n".join(f"{i}|line {i}" for i in range(1, 6))
    rf5 = {"content": lines5, "total_lines": 5, "file_size": 50, "is_binary": False, "is_image": False}
    emit("normalize_readfile_short", lf._normalize_payload(rf5, tool_name="read_file", args={"path": "/a.py"}))
    rf_err = dict(rf5, error="boom")
    emit("normalize_readfile_error", lf._normalize_payload(rf_err, tool_name="read_file", args={}))
    emit("normalize_not_readfile", lf._normalize_payload({"x": 1}, tool_name="read_file", args={}))
    rf_b64 = dict(rf5, base64_content="QUJD" * 10)
    emit("normalize_readfile_b64", lf._normalize_payload(rf_b64, tool_name="read_file", args={}))
    rf_plain = {"content": "plain text no numbers", "total_lines": 1, "file_size": 21,
                "is_binary": False, "is_image": False}
    emit("normalize_readfile_plain", lf._normalize_payload(rf_plain, tool_name="read_file", args={}))

    # --- describe_content ---
    emit("describe", [lf._describe_content(None), lf._describe_content(True), lf._describe_content(5),
                      lf._describe_content(2.5), lf._describe_content(b"ab"),
                      lf._describe_content("hello"),
                      lf._describe_content({f"k{i}": i for i in range(25)}),
                      lf._describe_content([1, 2, 3]), lf._describe_content((1, 2)),
                      lf._describe_content({1, 2})])

    # --- safe_value ---
    old = set_env(HERMES_LANGFUSE_CAPTURE="sanitized", HERMES_LANGFUSE_MAX_CHARS="20",
                  HERMES_LANGFUSE_MAX_DEPTH="1")
    emit("safe_depth", lf._safe_value({"a": {"b": {"c": 1}}}))
    emit("safe_list_cap", lf._safe_value(list(range(55))))
    emit("safe_dict_cap", lf._safe_value({f"k{i}": i for i in range(55)}))
    emit("safe_json_str", lf._safe_value('{"a": 1}', parse_json_strings=True))
    emit("safe_bytes", lf._safe_value(b"abc"))
    emit("safe_long_str", lf._safe_value("x" * 50))
    emit("safe_data_uri", lf._safe_value("data:image/png;base64," + "A" * 50))
    restore_env(old)

    # --- capture_content modes ---
    old = set_env(HERMES_LANGFUSE_CAPTURE="metadata")
    emit("capture_metadata_mode", lf._capture_content({"a": "hello world this is long"}, parse_json_strings=False))
    restore_env(old)
    old = set_env(HERMES_LANGFUSE_CAPTURE="full")
    rf5_json = '{"content": "1|line 1\\n2|line 2\\n3|line 3\\n4|line 4\\n5|line 5", "total_lines": 5, "file_size": 50, "is_binary": false, "is_image": false}'
    emit("capture_tool_result", lf._capture_content(rf5_json, tool_result_of=("read_file", {"path": "/a.py"})))
    restore_env(old)

    # --- coerce / serialize system / messages ---
    emit("coerce", [lf._coerce_request_messages(request_messages=[{"role": "user", "content": "a"}],
                                                messages=[{"role": "user", "content": "b"}]),
                    lf._coerce_request_messages(messages=[{"role": "user", "content": "b"}]),
                    lf._coerce_request_messages(user_message="hi"),
                    lf._coerce_request_messages()])
    emit("serialize_system", [lf._serialize_system_prompt("  hello  "),
                              lf._serialize_system_prompt([{"type": "text", "text": "A"}, {"type": "text", "text": "B"}]),
                              lf._serialize_system_prompt([{"text": "C"}, "D"]),
                              lf._serialize_system_prompt(""),
                              lf._serialize_system_prompt(123)])
    msgs = [{"role": "system", "content": "sys"}, {"role": "user", "content": "hi"}]
    emit("messages_input_sys_first", lf._messages_for_langfuse_input(messages=msgs))
    emit("messages_input_prepend", lf._messages_for_langfuse_input(
        messages=[{"role": "user", "content": "hi"}], system_prompt="SYS"))
    many = [{"role": "user", "content": f"m{i}"} for i in range(14)]
    emit("messages_input_last12", [len(lf._messages_for_langfuse_input(messages=many)),
                                   lf._messages_for_langfuse_input(messages=many)[0]["content"]])
    emit("serialize_message_tool", lf._serialize_message(
        {"role": "tool", "content": '{"ok": true}', "tool_call_id": "tc1", "name": "read_file",
         "tool_calls": [{"id": "x", "function": {"name": "f", "arguments": "{}"}}]}, ))
    from types import SimpleNamespace
    emit("serialize_tool_call", lf._serialize_tool_call(
        SimpleNamespace(id="tc1", type="function",
                        function=SimpleNamespace(name="read_file", arguments='{"path": "/a"}'))))
    emit("serialize_assistant", [
        lf._serialize_assistant_message(SimpleNamespace(content="hi", reasoning_content="think",
                                                       reasoning=None, reasoning_details=None,
                                                       tool_calls=[])),
        lf._serialize_assistant_message(SimpleNamespace(
            content=None, reasoning="r", reasoning_content=None, reasoning_details=None,
            tool_calls=[SimpleNamespace(id="t", type="function",
                                        function=SimpleNamespace(name="f", arguments="{}"))])),
    ])

    # --- usage / cost (stub pricing) ---
    cu = CanonicalUsage(input_tokens=100, output_tokens=50, cache_read_tokens=10,
                        cache_write_tokens=5, reasoning_tokens=7)
    emit("usage_gptx", lf._canonical_usage_and_cost(cu, provider="openai", model="gpt-x", base_url=""))
    emit("usage_sub", lf._canonical_usage_and_cost(cu, provider="x", model="sub-model", base_url=""))
    emit("usage_noprice", lf._canonical_usage_and_cost(cu, provider="x", model="noprice-model", base_url=""))
    emit("usage_incl", lf._canonical_usage_and_cost(cu, provider="x", model="incl-model", base_url=""))
    emit("usage_zero", lf._canonical_usage_and_cost(CanonicalUsage(), provider="x", model="gpt-x", base_url=""))
    # post_api_request shape: usage dict wala rasta
    emit("usage_from_dict", lf._usage_and_cost(None, provider="x", model="gpt-x", base_url="",
                                               usage={"input_tokens": 10, "output_tokens": 4}))

    # --- MoA fingerprint (dedup key: label/model/output_tokens, key order se farak nahi) ---
    refs = [{"label": "a", "model": "m1", "usage": {"output_tokens": 5}},
            {"label": "b", "model": "m2", "usage": {"output_tokens": 3}}]
    refs_reordered = [{"model": "m1", "usage": {"output_tokens": 5}, "label": "a"},
                      {"usage": {"output_tokens": 3}, "label": "b", "model": "m2"}]
    refs_changed = [{"label": "a", "model": "m1", "usage": {"output_tokens": 6}},
                    {"label": "b", "model": "m2", "usage": {"output_tokens": 3}}]

    def _fp(rs):
        return json.dumps([[r.get("label"), r.get("model"), (r.get("usage") or {}).get("output_tokens")]
                           for r in rs if isinstance(r, dict)], sort_keys=True, default=str)

    emit("moa_fingerprint", [_fp(refs), _fp(refs_reordered), _fp(refs_changed)])
    emit("serialize_messages_nonlist", lf._serialize_messages("not a list"))


if __name__ == "__main__":
    main()
