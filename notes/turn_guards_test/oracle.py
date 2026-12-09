#!/usr/bin/env python3
"""TurnGuards oracle — asal Hermes Python implementations ko wahi inputs
par chala kar wahi `naam: value` lines chhapta hai jo Kotlin test
chhapta hai. `run_test.sh` dono ka diff karta hai.

Sirf read-only import (sources/ ko chhua nahi jata; koi file nahi
badalti). `agent` package ke __init__ se bachne ke liye modules ko
file path se seedha load kiya jata hai.
"""
import importlib.util
import sys
import types
from types import SimpleNamespace

REPO = "/home/hatch/workspace/own-app-lab/sources/hermes/repo"

# `usage_pricing` ka chhota stub — asal module ke bina guard ki usage
# wali shakha test nahi ho pati. Stub sirf raw usage ko canonical
# roop deta hai (prompt/output/reasoning tokens); cost hamesha anjaan.
pricing = types.ModuleType("agent.usage_pricing")

def normalize_usage(raw, provider=None, api_mode=None):
    # Asal CanonicalUsage ke fields: prompt_tokens / output_tokens /
    # reasoning_tokens (raw completion_tokens -> output_tokens).
    c = SimpleNamespace()
    c.prompt_tokens = getattr(raw, "prompt_tokens", 0) or 0
    c.output_tokens = getattr(raw, "completion_tokens", 0) or 0
    c.reasoning_tokens = getattr(raw, "reasoning_tokens", 0) or 0
    return c

def estimate_usage_cost(model, canonical, provider=None, base_url=None, api_key=None):
    return SimpleNamespace(amount_usd=None)

pricing.normalize_usage = normalize_usage
pricing.estimate_usage_cost = estimate_usage_cost
sys.modules["agent"] = types.ModuleType("agent")
sys.modules["agent.usage_pricing"] = pricing


def load(name):
    spec = importlib.util.spec_from_file_location(name, f"{REPO}/agent/{name}.py")
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod  # dataclasses ko __module__ chahiye hota hai
    spec.loader.exec_module(mod)
    return mod


rep = load("repetition_guard")
scrub_mod = load("think_scrubber")
empty_mod = load("empty_response_guard")

out = []

# -- Repetition guard --
out.append(f"rep_short: {rep.is_repetition_dominated('hello world ' * 10)}")
echo = "The quick brown fox jumps over the lazy dog. " * 20
out.append(f"rep_echo: {rep.is_repetition_dominated(echo)}")
varied = " ".join(
    f"Sentence number {i} brings a completely different fact about topic {i} and river {i}."
    for i in range(1, 41)
)
out.append(f"rep_normal: {rep.is_repetition_dominated(varied)}")
batch_rows = "\n".join(
    f"INSERT INTO users (id, name, email) VALUES ({i}, 'User Number {i}', 'user{i}@example.com');"
    for i in range(1, 41)
)
out.append(f"rep_batch_runaway: {rep.is_runaway_repetition(batch_rows)}")
out.append(f"rep_batch_dominated: {rep.is_repetition_dominated(batch_rows)}")
same_line = "Error: connection reset by peer\n" * 100
out.append(f"rep_runaway: {rep.is_runaway_repetition(same_line)}")
unit200 = (
    "Unit of exactly two hundred characters, filled with varied words and numbers 1234567890, "
    "so the periodic scan has something real to find in this long repeating block of text here! "
)[:200]
periodic = unit200 * 8
out.append(f"rep_periodic: {rep.is_repetition_dominated(periodic)}")
out.append(f"rep_periodic_len: {len(periodic)}")
watch = rep.RunawayStreamWatch()
tripped = False
big_loop = "Error: connection reset by peer\n" * 600
for i in range(0, len(big_loop), 4000):
    if watch.feed(big_loop[i:i + 4000]):
        tripped = True
out.append(f"rep_watch_tripped: {tripped}")
watch2 = rep.RunawayStreamWatch()
tripped2 = False
for i in range(0, len(varied), 400):
    if watch2.feed(varied[i:i + 400]):
        tripped2 = True
out.append(f"rep_watch_normal: {tripped2}")

# -- Think scrubber --
def run_scrub(feeds):
    s = scrub_mod.StreamingThinkScrubber()
    parts = [s.feed(f) for f in feeds]
    return "".join(parts) + s.flush()

out.append("think_pair: [" + run_scrub(["Hello <think>secret reasoning</think> world"]) + "]")
out.append("think_unterminated: [" + run_scrub(["<think>reasoning here"]) + "]")
out.append("think_inline: [" + run_scrub(["I <think> therefore I am"]) + "]")
s4 = scrub_mod.StreamingThinkScrubber()
p1 = s4.feed("<th")
p2 = s4.feed("ink>hidden</think>visible")
out.append("think_split: [" + p1 + "|" + p2 + "|" + s4.flush() + "]")
out.append("think_orphan: [" + run_scrub(["done</think> now"]) + "]")
out.append("think_cjk: [" + run_scrub(["Hi <思考>reason</思考> there"]) + "]")
out.append("think_multiline: [" + run_scrub(["<think>\nline1\nline2\n</think>\nAnswer"]) + "]")
out.append("think_case: [" + run_scrub(["<THINK>reason</THINK> out"]) + "]")
out.append("think_after_newline: [" + run_scrub(["First line\n<think>hidden</think>\nSecond"]) + "]")
# static strip: asal me alag function hai (turn_final_response me regex);
# yaha scrubber se hi milao.
s10 = scrub_mod.StreamingThinkScrubber()
out.append("think_static: [" + s10.feed("A <thinking>x</thinking> B") + s10.flush() + "]")

# -- Empty-response guard (usage-absent path; usage-backed path me
# `usage_pricing` import fail hota hai, isliye oracle waha sirf
# signature/no-generation wali baat check karta hai) --
class FakeUsage:
    def __init__(self, prompt_tokens=None, completion_tokens=None):
        self.prompt_tokens = prompt_tokens
        self.completion_tokens = completion_tokens
        self.reasoning_tokens = 0

class FakeResponse:
    def __init__(self, usage=None):
        self.usage = usage

def new_agent():
    a = SimpleNamespace()
    a._empty_content_retries = 0
    a.model = "m"
    a.provider = "p"
    return a

def record(agent, finish, usage, observed):
    agent._empty_content_retries = len(getattr(agent, "_empty_attempt_history", []))
    empty_mod.record_empty_attempt(agent, finish_reason=finish,
                                   response=FakeResponse(usage),
                                   observed_generation=observed)

a1 = new_agent()
record(a1, "stop", FakeUsage(100, 0), False)
a1._empty_content_retries = 1
record(a1, "stop", FakeUsage(100, 0), False)
out.append(f"empty_det_usage: {empty_mod.deterministic_empty(a1)}")
a2 = new_agent()
record(a2, "stop", None, False)
a2._empty_content_retries = 1
record(a2, "stop", None, False)
out.append(f"empty_det_nousage: {empty_mod.deterministic_empty(a2)}")
a3 = new_agent()
record(a3, "stop", None, False)
a3._empty_content_retries = 1
record(a3, "length", None, False)
out.append(f"empty_diff_reason: {empty_mod.deterministic_empty(a3)}")
a4 = new_agent()
record(a4, "stop", None, False)
out.append(f"empty_one: {empty_mod.deterministic_empty(a4)}")
a5 = new_agent()
record(a5, "stop", FakeUsage(100, 5), False)
a5._empty_content_retries = 1
record(a5, "stop", FakeUsage(100, 5), False)
out.append(f"empty_output_present: {empty_mod.deterministic_empty(a5)}")
a6 = new_agent()
record(a6, "stop", None, True)
a6._empty_content_retries = 1
record(a6, "stop", None, True)
out.append(f"empty_observed: {empty_mod.deterministic_empty(a6)}")
a7 = new_agent()
record(a7, "stop", None, False)
a7._empty_content_retries = 1
record(a7, "stop", None, False)
# reset: naya streak (retry counter 0) — record karte hi purani history saaf
a7._empty_content_retries = 0
empty_mod.record_empty_attempt(a7, finish_reason="stop",
                               response=FakeResponse(None), observed_generation=False)
out.append(f"empty_reset: {empty_mod.deterministic_empty(a7)}")

for line in out:
    # Python True/False -> Kotlin true/false
    print(line.replace(": True", ": true").replace(": False", ": false"))
