#!/usr/bin/env python3
"""Security-guidance oracle — asal Python plugin vs cases.json.

Asal `plugins/security-guidance/__init__.py` + `patterns.py` ko importlib se
load karta hai (relative import ko shim karke: `from . import patterns`
-> `import sg_patterns`). Har case ke liye env flags (DISABLE/BLOCK)
set karke asal functions chalata hai aur `CASE|name|json` print karta hai.
"""
import importlib.util
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
PLUGIN_DIR = os.path.abspath(os.path.join(
    HERE, "../../../sources/hermes/repo/plugins/security-guidance"))

spec_p = importlib.util.spec_from_file_location(
    "sg_patterns", os.path.join(PLUGIN_DIR, "patterns.py"))
sg_patterns = importlib.util.module_from_spec(spec_p)
sys.modules["sg_patterns"] = sg_patterns
spec_p.loader.exec_module(sg_patterns)

src = open(os.path.join(PLUGIN_DIR, "__init__.py"), encoding="utf-8").read()
src = src.replace("from . import patterns as _patterns",
                  "import sg_patterns as _patterns")
spec_m = importlib.util.spec_from_file_location("sg_plugin", os.path.join(PLUGIN_DIR, "__init__.py"))
sg = importlib.util.module_from_spec(spec_m)
sys.modules["sg_plugin"] = sg
spec_m.loader.exec_module(sg)

RULES = {r["ruleName"]: r["reminder"] for r in sg_patterns.SECURITY_PATTERNS}


def expand(content):
    return "x" * 300000 if content == "__BIG_300K__" else content


def findings_json(findings):
    return {"findings": [{"rule": n, "reminder": r} for n, r in findings]}


def set_env(case):
    for var in ("SECURITY_GUIDANCE_DISABLE", "SECURITY_GUIDANCE_BLOCK"):
        os.environ.pop(var, None)
    if case.get("disabled"):
        os.environ["SECURITY_GUIDANCE_DISABLE"] = "1"
    if case.get("block"):
        os.environ["SECURITY_GUIDANCE_BLOCK"] = "1"


def main():
    cases = json.load(open(os.path.join(HERE, "cases.json"), encoding="utf-8"))
    for case in cases:
        set_env(case)
        kind = case["kind"]
        name = case["name"]
        if kind == "scan":
            out = findings_json(sg._scan_content(case["path"], expand(case["content"])))
        elif kind == "scan_args":
            out = findings_json(sg._scan_args(case["tool"], case["args"]))
        elif kind == "format":
            f = [(r, RULES[r]) for r in case["rules"]]
            out = {"text": sg._format_warning_block(f)}
        elif kind == "pre":
            res = sg._on_pre_tool_call(case["tool"], case["args"])
            out = {"message": res["message"] if res else None}
        elif kind == "transform":
            res = sg._on_transform_tool_result(case["tool"], case["args"], case["result"])
            out = {"result": res}
        else:
            raise ValueError("unknown kind: " + kind)
        print("CASE|" + name + "|" + json.dumps(out, ensure_ascii=False))


if __name__ == "__main__":
    main()
