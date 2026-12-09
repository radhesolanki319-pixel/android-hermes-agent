#!/usr/bin/env python3
"""x_search oracle — asal `tools/x_search_tool.py` ke REAL functions.

CASE lines Main.kt se byte-barabar milni chahiye.
Jaani hui seema (test nahi, note): `_http_error_message` jab body ek
JSON dict ho jisme `error` field hi na ho, toh Python `str(payload)`
(dict repr, single quotes) deta hai — Kotlin waha raw body text deta
hai. Woh edge battery me nahi hai.
"""
import json
import sys
from datetime import date

sys.path.insert(0, "/home/hatch/workspace/own-app-lab/sources/hermes/repo")

import tools.x_search_tool as m


def esc(v):
    return v.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")


def case(tag, value):
    print(f"CASE|{tag}|{esc(value)}")


def canon(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


# --- handles ---
case("handles1", canon(m._normalize_handles(["@alice", " bob ", "", "@", "carol"], "allowed_x_handles")))
try:
    m._normalize_handles([f"h{i}" for i in range(1, 12)], "allowed_x_handles")
    case("handles2", "NO-ERROR")
except ValueError as e:
    case("handles2", f"ERR:{e}")
case("handles3", canon(m._normalize_handles([], "allowed_x_handles")))
case("handles4", canon(m._normalize_handles(None, "allowed_x_handles")))

# --- dates ---
def date_case(tag, value):
    try:
        d = m._parse_iso_date(value, "from_date")
        case(tag, d.isoformat() if d else "null")
    except ValueError as e:
        case(tag, f"ERR:{e}")

date_case("date1", "2026-12-09")
date_case("date2", "2026-2-3")
date_case("date3", "2026-02-30")
date_case("date4", "abc")
date_case("date5", "")
date_case("date6", "  ")
date_case("date7", "2026-13-01")
date_case("date8", "2026-12-09T00:00:00")
date_case("date9", "26-12-09")

# --- range ---
def range_case(tag, frm, to):
    try:
        m._validate_date_range(frm, to)
        case(tag, "OK")
    except ValueError as e:
        case(tag, f"ERR:{e}")

range_case("range1", "2026-01-01", "2026-01-02")
range_case("range2", "2026-01-02", "2026-01-01")
range_case("range3", "2999-01-01", "")
range_case("range4", "2026-01-01", "")
range_case("range5", "", "2026-01-01")
range_case("range6", "", "")

# --- tool def ---
def def_case(tag, allowed, excluded, frm, to, img, vid):
    try:
        tool_def, filters = m._build_x_search_tool_def(allowed, excluded, frm, to, img, vid)
        case(tag, f"{canon(tool_def)}|{','.join(filters)}")
    except ValueError as e:
        case(tag, f"ERR:{e}")

def_case("def1", ["a", "b"], [], "2026-01-01", "2026-01-31", True, False)
def_case("def2", ["a"], ["b"], "", "", False, False)
def_case("def3", None, None, "2026-02-01", "2026-01-01", False, False)
def_case("def4", None, None, "", "", False, False)
def_case("def5", None, None, "", "", True, True)

# --- response text ---
case("text1", m._extract_response_text({"output_text": " hi "}))
case("text2", m._extract_response_text({"output": [{"type": "message", "content": [
    {"type": "output_text", "text": "one"}, {"type": "text", "text": "two"},
    {"type": "output_text", "text": "  "}, {"type": "other", "text": "no"}]}]}))
case("text3", m._extract_response_text({"output": []}))
case("text4", m._extract_response_text({"output_text": "  ", "output": [{"type": "message", "content": [
    {"type": "text", "text": "fallback"}]}]}))
case("text5", m._extract_response_text({"output": [{"type": "notmessage", "content": [
    {"type": "output_text", "text": "skip"}]}]}))

# --- inline citations ---
cite_payload = {"output": [{"type": "message", "content": [
    {"type": "output_text", "text": "t", "annotations": [
        {"type": "url_citation", "url": "https://x.com/a", "title": "A", "start_index": 0, "end_index": 5},
        {"type": "url_citation", "url": "https://x.com/b"},
        {"type": "image", "url": "https://x.com/c"}]},
    {"type": "text", "text": "u", "annotations": [
        {"type": "url_citation", "url": "https://x.com/d", "title": "D", "start_index": 2, "end_index": 9}]}]},
    {"type": "other", "content": [{"type": "output_text", "text": "skip", "annotations": [
        {"type": "url_citation", "url": "https://x.com/e"}]}]}]}
case("cite1", canon(m._extract_inline_citations(cite_payload)))
case("cite2", canon(m._extract_inline_citations({"output": []})))

# --- degraded ---
def deg_case(tag, filters, citations, inline):
    degraded = bool(filters) and not citations and not inline
    case(tag, str(degraded).lower())

deg_case("deg1", [], [], [])
deg_case("deg2", ["from_date"], [], [])
deg_case("deg3", ["from_date"], [{"url": "https://x.com/a"}], [])
deg_case("deg4", ["from_date"], [], [{"url": "https://x.com/a"}])
deg_case("deg5", ["from_date"], None, [])


# --- http error message ---
class FakeResp:
    def __init__(self, body):
        self._body = body
        self.text = body
    def json(self):
        return json.loads(self._body)


class FakeHTTPError(Exception):
    def __init__(self, body):
        super().__init__("fallback-msg")
        self.response = FakeResp(body)


def err_case(tag, body):
    exc = FakeHTTPError(body)
    case(tag, m._http_error_message(exc))

err_case("err1", '{"code":"invalid_api_key","error":"bad key"}')
err_case("err2", '{"code":"x","error":"x failed"}')
err_case("err3", '{"error":"oops"}')
err_case("err4", "Service Unavailable")
err_case("err5", "x" * 600)
err_case("err6", "")
err_case("err7", "not json {")
err_case("err8", '{"code":"","error":"e"}')

# --- error json ---
import requests
case("json1", canon(json.loads(m._error_json("boom", requests.HTTPError("boom")))))
