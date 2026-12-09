#!/usr/bin/env python3
"""Web providers oracle — asal Python (`plugins/web/`) vs Kotlin.

Main.kt ke wahi tags, wahi fixtures. Pure functions seedhe bulaye
jate hain; jin providers ki mapping method ke andar inline hai
(exa / parallel / keenable / brave / searxng) unke liye client ya
HTTP helper monkeypatch karke asal `search()` / `extract()` chalaya
jata hai. `httpx` aur `hermes_yaml` stub hain (system python3 me
nahi hain) — sirf import ke liye; koi network nahi chalta.
"""
import asyncio
import json
import os
import sys
import types
from types import SimpleNamespace

sys.path.insert(0, "/home/hatch/workspace/own-app-lab/sources/hermes/repo")

# --- stubs (imports se PEHLE) ---
_httpx = types.ModuleType("httpx")


class _HttpErr(Exception):
    def __init__(self, *a, **k):
        super().__init__(*a)
        self.response = None


_httpx.HTTPStatusError = _HttpErr
_httpx.RequestError = _HttpErr
_httpx.post = lambda *a, **k: None
_httpx.get = lambda *a, **k: None
sys.modules["httpx"] = _httpx

_hy = types.ModuleType("hermes_yaml")
_hy.YAML = type("YAML", (), {"__init__": lambda s, *a, **k: None})
_hy.load = lambda *a, **k: {}
_hy.dump = lambda *a, **k: ""
_hy.YAMLError = type("YAMLError", (Exception,), {})
sys.modules["hermes_yaml"] = _hy

os.environ["TAVILY_API_KEY"] = "test-key"
os.environ["KEENABLE_API_KEY"] = "test-key"
os.environ["BRAVE_SEARCH_API_KEY"] = "test-key"
os.environ["SEARXNG_URL"] = "http://localhost:8080"

import plugins.web._common as common
import plugins.web.brave_free.provider as brv
import plugins.web.exa.provider as exa
import plugins.web.firecrawl.provider as fir
import plugins.web.keenable.provider as kee
import plugins.web.parallel.provider as par
import plugins.web.perplexity.provider as per
import plugins.web.searxng.provider as sxg
import plugins.web.tavily.provider as tav
import plugins.web.xai.provider as xai_mod


def emit(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, ensure_ascii=False, separators=(",", ":"))))


def rows_of(search_ok_dict):
    return [
        {"title": r.get("title", ""), "url": r.get("url", ""), "description": r.get("description", "")}
        for r in search_ok_dict["data"]["web"]
    ]


def docs_of(docs):
    return [
        {"url": d.get("url", ""), "title": d.get("title", ""), "content": d.get("content", ""), "error": d.get("error")}
        for d in docs
    ]


# ---------------- Tavily ----------------
TAVILY_SEARCH = {"results": [
    {"title": "Kotlin Programming", "url": "https://kotlinlang.org/", "content": "Kotlin is a modern language."},
    {"title": "No content here", "url": "https://example.com/nocontent"},
    {"url": "https://example.com/notitle", "content": "Title missing."},
]}
emit("tavily_search", rows_of(tav._normalize_tavily_search_results(TAVILY_SEARCH)))
emit("tavily_search_empty", rows_of(tav._normalize_tavily_search_results({})))
TAVILY_DOCS = {"results": [
    {"url": "https://a.example/", "title": "A page", "raw_content": "# A\nfull text", "content": "short"},
    {"url": "https://b.example/", "title": "B page", "content": "only content"},
    {"url": "https://c.example/", "title": "C page"},
],
    "failed_results": [
        {"url": "https://d.example/", "error": "timeout"},
        {"url": "https://e.example/"},
    ],
    "failed_urls": ["https://f.example/"]}
emit("tavily_docs", docs_of(tav._normalize_tavily_documents(TAVILY_DOCS)))

# ---------------- Perplexity ----------------
PPLX_SEARCH = {"results": [
    {"title": "Perplexity AI", "url": "https://www.perplexity.ai/", "snippet": "Answer engine."},
    {"title": "No snippet", "url": "https://example.com/x"},
    {"title": None, "url": "https://example.com/null", "snippet": None},
]}
emit("perplexity_search", rows_of(per._normalize_search_results(PPLX_SEARCH)))
PPLX_SNIPPETS = {"results": [
    {"url": "https://a.example/", "text": "Alpha text", "tokens_count": 10},
    {"url": "https://b.example/", "text": "", "error": "blocked"},
    {"url": "https://c.example/", "error": "fetch failed"},
    {"url": "https://a.example/", "text": "Alpha override"},
]}
PPLX_URLS = ["https://a.example/", "https://b.example/", "https://c.example/", "https://missing.example/"]
emit("perplexity_snippets", docs_of(per._normalize_snippets(PPLX_SNIPPETS, PPLX_URLS)))
emit("perplexity_query", per._query_for_urls([
    "https://example.com/bloom-filter/guide",
    "https://docs.python.org/3/library/json.html",
    "https://example.com/",
    "https://x.example/a-b_c/d42/e",
]))
emit("perplexity_query_empty", per._query_for_urls([]))

# ---------------- Firecrawl ----------------
emit("firecrawl_search_data_list", fir._extract_web_search_results({"data": [
    {"title": "T1", "url": "https://1.example/", "description": "d1"},
    {"title": "T2", "url": "https://2.example/", "description": "d2"},
]}))
emit("firecrawl_search_data_web", fir._extract_web_search_results({"data": {
    "web": [{"title": "W", "url": "https://w.example/", "description": "wd"}],
    "results": [{"title": "R", "url": "https://r.example/", "description": "rd"}],
}}))
emit("firecrawl_search_data_results", fir._extract_web_search_results({"data": {
    "results": [{"title": "R", "url": "https://r.example/", "description": "rd"}],
}}))
emit("firecrawl_search_top_web", fir._extract_web_search_results(
    {"web": [{"title": "W", "url": "https://w.example/", "description": "wd"}]}))
emit("firecrawl_search_top_results", fir._extract_web_search_results(
    {"results": [{"title": "R", "url": "https://r.example/", "description": "rd"}]}))
emit("firecrawl_search_data_str", fir._extract_web_search_results({"data": "notalist"}))
emit("firecrawl_search_mixed", fir._extract_web_search_results({"data": [
    {"title": "Only", "url": "https://o.example/", "description": "od"}, "str", 5,
]}))
emit("firecrawl_scrape_data", fir._extract_scrape_payload(
    {"data": {"markdown": "# Hi", "metadata": {"title": "Hi"}}}))
emit("firecrawl_scrape_plain", fir._extract_scrape_payload({"markdown": "plain"}))
emit("firecrawl_scrape_list", fir._extract_scrape_payload([1, 2]))
emit("firecrawl_scrape_data_str", fir._extract_scrape_payload({"data": "str", "markdown": "m"}))

# ---------------- Exa (fake SDK client) ----------------
exa.use_keyless = lambda *a, **k: False
EXA_SEARCH_ROWS = [
    {"url": "https://exa.example/a", "title": "Alpha", "highlights": ["first highlight", "second"]},
    {"url": "https://exa.example/b", "title": "Beta", "highlights": []},
    {"url": "https://exa.example/c", "title": "Gamma"},
]
EXA_EXTRACT_ROWS = [
    {"url": "https://exa.example/a", "title": "Alpha", "text": "Alpha full text"},
    {"url": "https://exa.example/b", "title": "Beta", "text": ""},
]


class FakeExa:
    def search(self, query, num_results=None, contents=None):
        return SimpleNamespace(results=[
            SimpleNamespace(url=r["url"], title=r["title"], highlights=r.get("highlights"))
            for r in EXA_SEARCH_ROWS
        ])

    def get_contents(self, urls, text=None):
        return SimpleNamespace(results=[
            SimpleNamespace(url=r["url"], title=r["title"], text=r["text"])
            for r in EXA_EXTRACT_ROWS
        ])


exa._get_exa_client = lambda: FakeExa()
emit("exa_search", rows_of(exa.ExaWebSearchProvider().search("q", 5)))
emit("exa_extract", docs_of(exa.ExaWebSearchProvider().extract(
    ["https://exa.example/a", "https://exa.example/b"])))

# ---------------- Parallel (fake SDK clients) ----------------
par.use_keyless = lambda *a, **k: False
PAR_SEARCH_ROWS = [
    {"url": "https://p.example/1", "title": "One", "excerpts": ["e1", "e2"]},
    {"url": "https://p.example/2", "title": "Two", "excerpts": []},
    {"url": "https://p.example/3", "title": "Three"},
]
PAR_EXTRACT = {"results": [
    {"url": "https://p.example/1", "title": "One", "full_content": "FULL ONE"},
    {"url": "https://p.example/2", "title": "Two", "excerpts": ["e1", "e2"]},
    {"url": "https://p.example/3", "title": "Three", "full_content": "", "excerpts": ["only"]},
],
    "errors": [
        {"url": "https://p.example/err", "content": "boom"},
        {"url": "https://p.example/err2", "error_type": "timeout"},
        {"url": "https://p.example/err3"},
    ]}


class FakeBeta:
    def search(self, search_queries=None, objective=None, mode=None, max_results=None):
        return SimpleNamespace(results=[
            SimpleNamespace(url=r["url"], title=r["title"], excerpts=r.get("excerpts"))
            for r in PAR_SEARCH_ROWS
        ])

    async def extract(self, urls=None, full_content=None):
        return SimpleNamespace(
            results=[SimpleNamespace(
                url=r["url"], title=r["title"],
                full_content=r.get("full_content"), excerpts=r.get("excerpts"),
            ) for r in PAR_EXTRACT["results"]],
            errors=[SimpleNamespace(
                url=e["url"], content=e.get("content"), error_type=e.get("error_type"),
            ) for e in PAR_EXTRACT["errors"]],
        )


class FakeParallel:
    beta = FakeBeta()


par._get_sync_client = lambda: FakeParallel()
par._get_async_client = lambda: FakeParallel()
emit("parallel_search", rows_of(par.ParallelWebSearchProvider().search("q", 5)))
emit("parallel_extract", docs_of(asyncio.run(
    par.ParallelWebSearchProvider().extract(
        ["https://p.example/1", "https://p.example/2", "https://p.example/3"]))))

# ---------------- Keenable (stubbed requests) ----------------
kee.use_keyless = lambda *a, **k: False
KEE_SEARCH = {"results": [
    {"title": "K1", "url": "https://k.example/1", "snippet": "s1"},
    {"title": "K2", "url": "https://k.example/2", "description": "d2"},
    {"title": "K3", "url": "https://k.example/3", "snippet": "", "description": "d3"},
    {"title": "K4", "url": "https://k.example/4"},
]}


class FakeResp:
    def __init__(self, code, payload):
        self.status_code = code
        self._p = payload
        self.text = json.dumps(payload)

    def json(self):
        return self._p


_req = types.ModuleType("requests")
_req.post = lambda url, json=None, headers=None, timeout=None: FakeResp(200, KEE_SEARCH)
_req.get = lambda url, params=None, headers=None, timeout=None: FakeResp(
    200, {"url": "https://k.example/1", "title": "T", "content": "C"})
sys.modules["requests"] = _req
emit("keenable_search", rows_of(kee.KeenableWebSearchProvider().search("q", 5)))
emit("keenable_fetch", docs_of(kee.KeenableWebSearchProvider().extract(["https://k.example/1"])))


def _kee_get_nourl(url, params=None, headers=None, timeout=None):
    return FakeResp(200, {"title": "T", "content": "C"})


_req.get = _kee_get_nourl
emit("keenable_fetch_nourl", docs_of(kee.KeenableWebSearchProvider().extract(["https://k.example/9"])))

# ---------------- Brave / SearXNG (stubbed http_get_json) ----------------
BRAVE_RAW = {"web": {"results": [
    {"title": "B1", "url": "https://b.example/1", "description": "desc one"},
    {"title": 7, "url": "https://b.example/2", "description": True},
    {"title": "B3", "url": "https://b.example/3", "description": "desc three"},
]}}
brv.http_get_json = lambda label, url, **kw: (BRAVE_RAW, None)
emit("brave_rows", rows_of(brv.BraveFreeWebSearchProvider().search("q", 2)))
SEARXNG_RAW = {"results": [
    {"title": "Low", "url": "https://s.example/low", "content": "c-low", "score": 1.5},
    {"title": "High", "url": "https://s.example/high", "content": "c-high", "score": 9.25},
    {"title": "NoScore", "url": "https://s.example/none", "content": "c-none"},
    {"title": "Mid", "url": "https://s.example/mid", "content": "c-mid", "score": 5},
]}
sxg.http_get_json = lambda label, url, **kw: (SEARXNG_RAW, None)
emit("searxng_rows", rows_of(sxg.SearXNGWebSearchProvider().search("q", 3)))
emit("titled_rows_direct", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in common.titled_rows([
        {"title": "T1", "url": "https://1.example/", "content": "c1"},
        {"title": 7, "url": "https://2.example/", "content": 3.5},
        {"title": True, "url": "https://3.example/", "content": "c3"},
    ], "content")
])

# ---------------- xAI ----------------
XAI = xai_mod.XAIWebSearchProvider
emit("xai_prompt", XAI._build_prompt("What is Kotlin?", 5))
XAI_R1 = {"output": [{"type": "message", "content": [
    {"type": "output_text", "text": json.dumps({"results": [
        {"title": "T", "url": "https://x.example/", "description": "D"},
        {"title": "NoURL", "description": "skip me"},
        {"url": "https://u.example/", "title": "U2"},
    ]})},
]}]}
emit("xai_extract_json", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in XAI._extract_results(XAI_R1, limit=5)
])
XAI_R2 = {"output": [{"type": "message", "content": [
    {"type": "output_text", "text": "Here is what I found:\n" + json.dumps({"results": [
        {"title": "P", "url": "https://p.example/", "description": "PD"},
    ]})},
]}]}
emit("xai_extract_prose_json", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in XAI._extract_results(XAI_R2, limit=5)
])
XAI_R3 = {"output": [{"type": "message", "content": [
    {"type": "output_text",
     "text": "Alpha beta https://a.example/ gamma https://b.example/ delta",
     "annotations": [
         {"type": "url_citation", "url": "https://a.example/", "start_index": 11, "end_index": 30},
         {"type": "url_citation", "url": "https://b.example/", "start_index": 37, "end_index": 56},
     ]},
]}]}
emit("xai_extract_annotations", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in XAI._extract_results(XAI_R3, limit=5)
])
emit("xai_extract_citations", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in XAI._extract_results(
        {"citations": ["https://c1.example/", "https://c2.example/"]}, limit=5)
])
emit("xai_extract_empty", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in XAI._extract_results({}, limit=5)
])
XAI_R6 = {"output": [{"type": "message", "content": [
    {"type": "output_text", "text": "no json here at all"},
]}]}
emit("xai_extract_nojson", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in XAI._extract_results(XAI_R6, limit=5)
])
XAI_COLLECT = {"output": [
    {"type": "reasoning", "content": [{"type": "reasoning_text", "text": "thinking"}]},
    {"type": "message", "content": [
        {"type": "output_text", "text": "First block",
         "annotations": [{"type": "url_citation", "url": "https://a.example/", "start_index": 0, "end_index": 5}]},
        {"type": "other", "text": "skip"},
        {"type": "output_text", "text": "  ", "annotations": []},
        {"type": "output_text", "text": "Second block"},
    ]},
    {"type": "message", "content": "notalist"},
    {"type": "message"},
]}
_texts, _anns = XAI._collect_output_text(XAI_COLLECT)
emit("xai_collect", {"texts": _texts, "annotations": _anns})


def _parse_or_null(text, limit):
    rows = XAI._try_parse_json_results(text, limit=limit)
    if rows is None:
        return None
    return [{"title": r["title"], "url": r["url"], "description": r["description"]} for r in rows]


emit("xai_parse_limit", _parse_or_null(json.dumps({"results": [
    {"title": "A", "url": "https://a.example/", "description": "DA"},
    {"title": "B", "url": "https://b.example/", "description": "DB"},
]}), 1))
emit("xai_parse_prose", _parse_or_null("Prose first\n" + json.dumps({"results": [
    {"title": "P", "url": "https://p.example/", "description": "PD"},
]}), 5))
emit("xai_parse_noresults", _parse_or_null('{"noresults": []}', 5))
emit("xai_parse_notlist", _parse_or_null('{"results": "notalist"}', 5))
emit("xai_parse_skip_blank", _parse_or_null(json.dumps({"results": [
    {"url": "  "}, {"url": "https://ok.example/", "title": "OK"},
]}), 5))
emit("xai_annotations", [
    {"title": r["title"], "url": r["url"], "description": r["description"]}
    for r in XAI._results_from_annotations([
        {"type": "url_citation", "url": "https://a.example/", "start_index": 6, "end_index": 10},
        {"type": "url_citation", "url": "https://a.example/", "start_index": 6, "end_index": 10},
        {"type": "other", "url": "https://other.example/"},
        {"type": "url_citation", "url": "https://b.example/", "start_index": 999, "end_index": 1000},
        {"type": "url_citation", "url": "  ", "start_index": 0, "end_index": 1},
    ], "0123456789ABCDEF", limit=10)
])
