#!/usr/bin/env python3
"""Tool-search oracle — asal Python vs Kotlin (Main.kt).

Asal modules seedha import hote hain (read-only): tools.tool_search,
tools.tool_search_catalog, tools.tool_search_validation (via tool_search).
`snowballstemmer` test dir ke symlink se aata hai (hermes_spike venv
ki copy — pip install is VM par Python-write block ki wajah se nahi
chalta, aur egress proxy wheel download nahi de raha).

Monkeypatches (sirf is test ke liye):
- `tool_search.load_config_readonly` -> fixed test config (explicit
  defer list, taaki Kotlin ke fromRaw se mile).
- `tool_search_catalog.hidden_declared_sources` -> [] (Android par
  declared MCP servers hote hi nahi); unavailable case me fixed rows.
- `tool_search_catalog._registry_toolset` -> None (sirf "noreg" cases
  ke liye — Kotlin ke registry=null ka equivalent).

Jaani hui seemaen (CASE lines me nahi):
- `validate_deferred_call_args` ki gehri jsonschema validation:
  is venv me jsonschema installed nahi hai, isliye Python bhi
  required-only karta hai (jaise Kotlin).
- Error envelopes: Kotlin `ToolJson.error` me `success:false` bhi
  hota hai, asal `tool_error` me nahi — isliye dispatch/normalize/
  localBatch/notDeferrable/resolve ki galtiyon me sirf "error"
  field compare hota hai (validate ki galti poori JSON hai — uske
  fields asal jaisi hain).
- JSON parser messages alag hote hain (CPython vs kotlinx) — "is
  not valid JSON:" ke baad ka hissa compare nahi hota.
"""
import json
import logging
import math
import sys

# Discovery/plugin loader ki warnings ("Could not import tool module
# ...", "Failed to load plugin ... No module named 'requests'" — is
# venv me `requests` nahi hai) CASE lines me ghus kar diff kharab
# karti hain — sirf is oracle ke liye saari logging chup karo. Inse
# kisi case ka natija nahi badalta (import fail non-fatal hai).
logging.getLogger().setLevel(logging.CRITICAL)

sys.path.insert(0, "/home/hatch/workspace/own-app-lab/sources/hermes/repo")

import snowballstemmer
from tools import tool_search as ts
from tools import tool_search_catalog as cat
from tools.registry import _bound_error_text, registry

STEMMER = snowballstemmer.stemmer("english")

DEFER_LIST = [
    "todo_list", "session_search", "image_generate",
    "process_manage", "cronjob_manage", "mcp__github__create_issue",
]
DEFER_SET = frozenset(DEFER_LIST)

CONFIG_RAW = {
    "enabled": "auto",
    "threshold_pct": 5,
    "search_default_limit": 5,
    "max_search_limit": 25,
    "listing": "auto",
    "listing_max_tokens": 4000,
    "defer": list(DEFER_LIST),
}
CONFIG = ts.ToolSearchConfig.from_raw(dict(CONFIG_RAW))
# _deferrable_in / resolve / scoped / describe andar se
# load_config_readonly() bulate hain — fixed config do.
ts.load_config_readonly = lambda: CONFIG
cat.hidden_declared_sources = lambda: []


def tool_def(name, description, props, required):
    return {
        "type": "function",
        "function": {
            "name": name,
            "description": description,
            "parameters": {
                "type": "object",
                "properties": {p: {"type": "string"} for p in props},
                "required": list(required),
            },
        },
    }


FAKE_DEFS = [
    tool_def("todo_list", "Create and manage todo items with priorities and due dates.",
             ["title", "due_date", "priority"], ["title"]),
    tool_def("session_search", "Search past conversation sessions by keyword.",
             ["query", "limit"], ["query"]),
    tool_def("image_generate", "Generate an image from a text prompt.",
             ["prompt", "size"], ["prompt"]),
    tool_def("process_manage", "List and manage background processes.",
             ["action", "process_id"], ["action"]),
    tool_def("cronjob_manage", "Create, list, update and remove scheduled cron jobs.",
             ["action", "job_id", "prompt", "schedule"], ["action"]),
    tool_def("execute_code", "Execute code in a sandboxed environment.",
             ["code", "language"], ["code"]),
    tool_def("kanban_show", "Show the kanban board with cards and columns.",
             ["board_id"], []),
    tool_def("mcp__github__create_issue",
             "Create a GitHub issue in a repository. Supports labels e.g. bug and enhancement.",
             ["title", "body", "labels"], ["title"]),
    tool_def("read_file", "Read a file from disk.", ["path"], ["path"]),
    tool_def("web_search", "Search the web for current information.", ["query"], ["query"]),
]

FAKE_TOOLSETS = {
    "todo_list": "todo",
    "session_search": "session_search",
    "image_generate": "image_gen",
    "process_manage": "terminal",
    "cronjob_manage": "cronjob",
    "execute_code": "code_execution",
    "kanban_show": "kanban",
    "mcp__github__create_issue": "mcp-github",
    "read_file": "file",
    "web_search": "web",
}


def _dummy_handler(*args, **kwargs):
    return '{"success": true}'


for _td in FAKE_DEFS:
    _fn = _td["function"]
    registry.register(
        name=_fn["name"], toolset=FAKE_TOOLSETS[_fn["name"]],
        schema=_td, handler=_dummy_handler,
    )


def esc(s):
    return s.replace("\\", "\\\\").replace("\n", "\\n").replace("|", "/")


def case(test, key, value):
    print(f"CASE|{test}|{key}|{esc(str(value))}")


def canon(obj):
    return json.dumps(obj, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def canon_str(s):
    return canon(json.loads(s))


def err_field(s):
    try:
        return json.loads(s).get("error", s)
    except Exception:
        return s


def dispatch_line(s):
    r = json.loads(s)
    if isinstance(r, dict) and "error" in r:
        return "ERR|" + str(r["error"])
    return canon(r)


def norm_json_err(s):
    marker = "is not valid JSON:"
    idx = s.find(marker)
    return s[: idx + len(marker)] if idx >= 0 else s


def fmt_score(d):
    if d == float("inf"):
        return "inf"
    return "%.6f" % d


def config_str(c):
    # Raw defer (None = koi list nahi) — effective set yaha nahi,
    # kyunki Python aur Kotlin ke curated defaults jaan-boojh kar
    # alag hain (Android subset); effective set classify/assemble
    # cases me explicit config se napta hai.
    raw_defer = (",".join(sorted(c.defer_tools))
                 if c.defer_tools is not None else "null")
    return "|".join([
        c.enabled, str(float(c.threshold_pct)), str(c.search_default_limit),
        str(c.max_search_limit), c.listing, str(c.listing_max_tokens),
        raw_defer,
    ])


def search_line(catalog, query, limit):
    hits = cat.search_catalog(catalog, query, limit=limit)
    stats = cat._corpus_stats(catalog)
    exact = query.strip().lower()
    out = []
    for entry in hits:
        if entry.name.lower() == exact:
            score = float("inf")
        else:
            score = cat._bm25_score(cat._tokenize(query), entry._tokens, *stats)
        out.append(f"{entry.name}:{fmt_score(score)}")
    return ",".join(out)


def main():
    catalog = cat.build_catalog(FAKE_DEFS)
    orig_toolset = cat._registry_toolset
    cat._registry_toolset = lambda name: None
    catalog_noreg = cat.build_catalog(FAKE_DEFS)
    cat._registry_toolset = orig_toolset

    # ---- Stemmer battery ----
    words = [
        "issues", "dying", "skies", "running", "relational", "generally",
        "communism", "arsenal", "skis", "lying", "tying", "idly", "gently",
        "ugly", "early", "only", "singly", "inning", "outing", "canning",
        "herring", "earring", "proceed", "exceed", "succeed", "andes",
        "atlas", "bias", "cosmos", "dyeing", "howe", "news", "sky", "cats",
        "caresses", "ponies", "ties", "caress", "feed", "agreed",
        "plastered", "bled", "motoring", "sing", "conflated", "troubled",
        "sized", "hopping", "tanned", "falling", "hissing", "fizzed",
        "failing", "filing", "happy", "conditional", "rational", "valenci",
        "hesitanci", "digitizer", "conformabli", "radicalli", "differentli",
        "vileli", "analogousli", "vietnamization", "predication", "operator",
        "feudalism", "decisiveness", "hopefulness", "callousness",
        "formaliti", "sensitiviti", "sensibiliti", "triplicate",
        "formative", "formalize", "electriciti", "electrical", "hopeful",
        "goodness", "revival", "allowance", "inference", "airliner",
        "gyroscopic", "adjustable", "defensible", "irritant", "replacement",
        "adjustment", "dependent", "adoption", "homologou", "activate",
        "angulariti", "homologous", "effective", "bowdlerize", "probate",
        "rate", "cease", "controll", "roll", "a", "an", "the", "is",
    ]
    for w in words:
        case("stem", w, STEMMER.stemWord(w))
    case("stem", "", STEMMER.stemWord(""))
    catalog_tokens = sorted({t for e in catalog for t in e._tokens})
    for t in catalog_tokens:
        case("catoken", t, STEMMER.stemWord(t))

    # ---- Tokenize / search-text ----
    for text in ["Create GitHub Issue!", "todo_list: manage TODOS",
                 "e.g. test i.e. demo", "", "a-b_c.d:e"]:
        case("tokenize", text, ",".join(cat._tokenize(text)))
    for td in FAKE_DEFS:
        case("searchtext", td["function"]["name"],
             cat._entry_search_text(td, cat._listing_group_label("mcp-github")))

    # ---- Config ----
    case("config", "default", config_str(CONFIG))
    case("config", "null", config_str(ts.ToolSearchConfig.from_raw(None)))
    case("config", "empty", config_str(ts.ToolSearchConfig.from_raw({})))
    case("config", "off", config_str(ts.ToolSearchConfig.from_raw({"enabled": "off"})))
    case("config", "aliases", config_str(ts.ToolSearchConfig.from_raw(
        {"enabled": "YES", "listing": "0", "threshold_pct": "250"})))
    case("config", "clamps", config_str(ts.ToolSearchConfig.from_raw(
        {"search_default_limit": 99, "max_search_limit": 10,
         "listing_max_tokens": 50, "threshold_pct": -5})))
    case("config", "badnumbers", config_str(ts.ToolSearchConfig.from_raw(
        {"max_search_limit": "abc", "search_default_limit": "x",
         "threshold_pct": "x", "listing_max_tokens": "y"})))
    case("config", "scalardefer", config_str(
        ts.ToolSearchConfig.from_raw({"defer": "todo_list"})))
    case("config", "emptydefer", config_str(
        ts.ToolSearchConfig.from_raw({"defer": []})))
    case("config", "bogus", config_str(ts.ToolSearchConfig.from_raw(
        {"enabled": "maybe", "listing": "sometimes"})))
    for v in ["auto", "ON", "Yes", "TRUE", "1", "0", "no", "false", "bogus", "", " on "]:
        case("tristate", v, ts._tri_state(v))
    case("clampedint", "cases", ",".join(str(x) for x in [
        ts._clamped_int("5", 5, 1, 50), ts._clamped_int("abc", 5, 1, 50),
        ts._clamped_int(99, 5, 1, 50), ts._clamped_int(-3, 5, 1, 50),
        ts._clamped_int(7.9, 5, 1, 50), ts._clamped_int(None, 5, 1, 50)]))
    case("safefloat", "cases", ",".join(str(x) for x in [
        ts._safe_float("2.5", 5.0), ts._safe_float("x", 5.0),
        ts._safe_float(7, 5.0), ts._safe_float(None, 5.0)]))

    # ---- Catalog / BM25 ----
    for entry in catalog:
        case("catalog", entry.name,
             f"{entry.source}|{entry.source_name}|{','.join(entry._tokens)}")
    for entry in catalog_noreg:
        case("catalog-noreg", entry.name,
             f"{entry.source}|{entry.source_name}|{','.join(entry._tokens)}")
    stats = cat._corpus_stats(catalog)
    case("corpus", "stats",
         f"{','.join(str(x) for x in stats[0])}|{fmt_score(stats[1])}|{stats[3]}")
    case("corpus", "docfreq",
         ",".join(f"{k}={v}" for k, v in sorted(stats[2].items())))
    case("gatetoken", "github create issue",
         cat._gate_token(cat._tokenize("github create issue"), stats[2], stats[3]))
    case("gatetoken", "todo list",
         cat._gate_token(cat._tokenize("todo list"), stats[2], stats[3]))
    for n in [0, 1, 3, 4, 5, 8, 10]:
        case("coverage", str(n), str(cat._required_term_coverage(n)))
    queries = [
        ("github create issue", 5), ("todo list", 5), ("search sessions", 5),
        ("manage cron jobs", 5), ("execute code", 5), ("show kanban board", 5),
        ("create image", 5), ("list processes", 5), ("read file", 5),
        ("search web", 5), ("nonsense zzz", 5), ("todo", 5), ("github issue", 5),
        ("todo_list", 5), ("run shell command execute code python", 5),
        ("", 5), ("github create issue", 1), ("github create issue", 0),
        ("todo list", 2), ("manage cron jobs", 10),
    ]
    for q, lim in queries:
        case("search", f"{q}|{lim}", search_line(catalog, q, lim))
    case("search", "empty-catalog|5", search_line([], "todo list", 5))

    # ---- shortDesc / group label / clip ----
    for d in [
        "Short desc.",
        "Create a GitHub issue in a repository. Supports labels e.g. bug and enhancement.",
        "First sentence here! Second one follows. Third too?",
        "No sentence end at all just words words words words words words words words",
        "A very long description that keeps going and going and going and going and going and going past sixty chars.",
        "",
    ]:
        case("shortdesc", d[:30], cat._short_desc(d))
    for s in ["mcp-github", "kanban", "", "mcp-linear", "file"]:
        case("grouplabel", s, cat._listing_group_label(s))
    case("clip", "short", ts._clip_description("abc"))
    case("clip", "exact500", ts._clip_description("x" * 500))
    case("clip", "long", ts._clip_description("y" * 600)[-5:])
    case("clip", "longlen", str(len(ts._clip_description("y" * 600))))

    # ---- Listing ----
    _, deferrable = ts.classify_tools(FAKE_DEFS, DEFER_SET)
    for budget in [4000, 100, 65, 60, 55, 50, 40, 20, 10, 1]:
        text, form = cat.build_catalog_listing_with_form(deferrable, max_tokens=budget)
        case("listing", str(budget), f"{form}|{text or ''}")
    text, form = cat.build_catalog_listing_with_form([], max_tokens=4000)
    case("listing", "empty", f"{form}|{text or ''}")
    cat.hidden_declared_sources = lambda: [
        {"name": "linear", "tool_count": 3, "unavailable": "token expired"}]
    text, form = cat.build_catalog_listing_with_form(deferrable, max_tokens=4000)
    case("listing", "unavailable", f"{form}|{text or ''}")
    cat.hidden_declared_sources = lambda: []
    cat._registry_toolset = lambda name: None
    text, form = cat.build_catalog_listing_with_form(deferrable, max_tokens=4000)
    case("listing", "noreg", f"{form}|{text or ''}")
    cat._registry_toolset = orig_toolset

    # ---- Classify / tokens / activate / budget ----
    visible, defs = ts.classify_tools(FAKE_DEFS, DEFER_SET)
    case("classify", "visible", ",".join(ts._fn(t).get("name", "") for t in visible))
    case("classify", "deferrable", ",".join(ts._fn(t).get("name", "") for t in defs))
    vis2, def2 = ts.classify_tools(FAKE_DEFS, None)
    case("classify", "nodefer-visible", ",".join(ts._fn(t).get("name", "") for t in vis2))
    case("classify", "nodefer-deferrable", ",".join(ts._fn(t).get("name", "") for t in def2))
    bridge_td = tool_def("tool_search", "bridge", ["queries"], ["queries"])
    vis3, def3 = ts.classify_tools(FAKE_DEFS + [bridge_td], DEFER_SET)
    case("classify", "bridge-dropped-visible",
         ",".join(ts._fn(t).get("name", "") for t in vis3))
    case("classify", "bridge-dropped-deferrable",
         ",".join(ts._fn(t).get("name", "") for t in def3))
    case("tokens", "deferrable", str(ts.estimate_tokens_from_schemas(defs)))
    case("tokens", "one", str(ts.estimate_tokens_from_schemas([FAKE_DEFS[0]])))
    case("tokens", "empty", str(ts.estimate_tokens_from_schemas([])))
    for enabled, toks, conn in [
        ("off", 100, False), ("auto", 100, False), ("auto", 0, False),
        ("auto", 0, True), ("on", 0, False), ("off", 0, True),
    ]:
        c = ts.ToolSearchConfig(
            enabled=enabled, threshold_pct=5.0,
            search_default_limit=5, max_search_limit=25)
        case("activate", f"{enabled}|{toks}|{str(conn).lower()}",
             str(ts.should_activate(c, toks, 200000, connections_granted=conn)).lower())
    for ctx in [None, 0, 1000, 100000, 200000, 1000000]:
        case("budget", "null" if ctx is None else str(ctx),
             str(ts.listing_token_budget(CONFIG, ctx)))

    # ---- Bridge schemas / assemble ----
    for count, listing, form, conn in [
        (6, None, "", False), (0, None, "", False), (6, "SOME LISTING", "full", False),
        (6, "SOME LISTING", "groups", True), (6, "SOME LISTING", "mixed", False),
    ]:
        schemas = ts.bridge_tool_schemas(
            count, listing=listing, listing_form=form, connections_granted=conn)
        case("bridge", f"{count}|{form}|{str(conn).lower()}", canon(schemas))

    def assemble_line(defs_in, cfg, ctx):
        r = ts.assemble_tool_defs(defs_in, context_length=ctx, config=cfg)
        names = ",".join(ts._fn(t).get("name", "") for t in r.tool_defs)
        return (f"{str(r.activated).lower()}|{r.tier}|{r.listing_form}|"
                f"{r.deferred_count}|{r.deferred_tokens}|{r.threshold_tokens}|{names}")

    case("assemble", "auto-200k", assemble_line(FAKE_DEFS, CONFIG, 200000))
    case("assemble", "auto-nullctx", assemble_line(FAKE_DEFS, CONFIG, None))
    case("assemble", "auto-tinyctx", assemble_line(FAKE_DEFS, CONFIG, 1000))
    case("assemble", "off",
         assemble_line(FAKE_DEFS, ts.ToolSearchConfig(
            enabled="off", threshold_pct=5.0,
            search_default_limit=5, max_search_limit=25), 200000))
    case("assemble", "listing-off", assemble_line(
        FAKE_DEFS,
        ts.ToolSearchConfig.from_raw(
            {"enabled": "auto", "defer": list(DEFER_LIST), "listing": "off"}),
        200000))
    case("assemble", "visible-only", assemble_line(visible, CONFIG, 200000))
    case("assemble", "with-bridge-in", assemble_line(
        FAKE_DEFS + ts.bridge_tool_schemas(6), CONFIG, 200000))
    case("assemble", "empty", assemble_line([], CONFIG, 200000))

    # ---- Dispatch: tool_search ----
    search_cases = [
        ("two", {"queries": ["github create issue", "todo list"]}),
        ("bare-string", {"queries": "todo list"}),
        ("limit2", {"queries": ["todo list"], "limit": 2}),
        ("limit99", {"queries": ["todo list"], "limit": 99}),
        ("empty-q", {"queries": []}),
        ("eight-q", {"queries": [f"q{i}" for i in range(1, 9)]}),
        ("nomatch", {"queries": ["nonsense zzz"]}),
        ("noqueries", {"limit": 5}),
        ("numquery", {"queries": [123]}),
    ]
    for key, args in search_cases:
        out = ts.dispatch_tool_search(args, current_tool_defs=FAKE_DEFS, config=CONFIG)
        case("dispatch-search", key, dispatch_line(out))

    # ---- Dispatch: tool_describe ----
    describe_cases = [
        ("two", {"names": ["todo_list", "mcp__github__create_issue"]}),
        ("bare-string", {"names": "todo_list"}),
        ("notfound", {"names": ["nope_nonexistent"]}),
        ("direct", {"names": ["execute_code"]}),
        ("dedupe", {"names": ["todo_list", "todo_list"]}),
        ("empty", {"names": []}),
        ("eleven", {"names": [f"n{i}" for i in range(1, 12)]}),
        ("suffix", {"names": ["create_issue"]}),
        ("nonames", {}),
    ]
    for key, args in describe_cases:
        out = ts.dispatch_tool_describe(args, current_tool_defs=FAKE_DEFS, config=CONFIG)
        case("dispatch-describe", key, dispatch_line(out))

    # ---- normalize / localBatchError / notDeferrable / validate / resolve ----
    def calls_args(*entries):
        return {"calls": [{"name": n, "arguments": json.loads(a)} for n, a in entries]}

    normalize_cases = [
        ("batch2", calls_args(("todo_list", '{"title":"x"}'),
                              ("session_search", '{"query":"y"}'))),
        ("legacy", {"name": "todo_list", "arguments": {"title": "x"}}),
        ("string-calls", {"calls": '[{"name":"todo_list","arguments":{"title":"x"}}]'}),
        ("dict-calls", {"calls": {"name": "todo_list", "arguments": {"title": "x"}}}),
        ("string-args", {"calls": [{"name": "todo_list", "arguments": '{"title":"x"}'}]}),
        ("empty-args", {"calls": [{"name": "todo_list", "arguments": ""}]}),
        ("no-name", {"calls": [{"arguments": {"title": "x"}}]}),
        ("bridge-name", calls_args(("tool_search", '{"queries":["x"]}'))),
        ("empty-calls", {"calls": []}),
        ("badjson-calls", {"calls": "not json"}),
        ("badjson-args", {"calls": [{"name": "todo_list", "arguments": "not json"}]}),
        ("num-args", {"calls": [{"name": "todo_list", "arguments": 5}]}),
        ("no-calls-no-name", {"prompt": "x"}),
    ]
    for key, args in normalize_cases:
        from tools.tool_search_validation import normalize_tool_call_entries
        entries, err = normalize_tool_call_entries(args)
        if err is not None:
            value = "ERR|" + norm_json_err(err_field(err))
        else:
            value = ";".join(f"{e['name']}={canon(e['arguments'])}" for e in entries)
        case("normalize", key, value)

    from tools.tool_search_validation import (
        local_batch_error, not_deferrable_error, validate_deferred_call_args)
    batch_entries = [
        {"name": "todo_list", "arguments": {"title": "x"}},
        {"name": "session_search", "arguments": {"query": "y"}},
    ]
    case("localbatch", "two", err_field(local_batch_error(batch_entries)))
    big_entries = [
        {"name": "todo_list", "arguments": {"title": "x" * 2000}},
        {"name": "session_search", "arguments": {"query": "y"}},
    ]
    case("localbatch", "bigargs", err_field(local_batch_error(big_entries)))
    for name in ["execute_code", "nope_nonexistent", "create_issue", "todo_list"]:
        case("notdeferrable", name, err_field(not_deferrable_error(name)))
    validate_cases = [
        ("todo-missing", "todo_list", {}),
        ("todo-ok", "todo_list", {"title": "x"}),
        ("unknown", "nope", {}),
        ("read-missing", "read_file", {}),
        ("session-missing", "session_search", {}),
        ("kanban-ok", "kanban_show", {}),
    ]
    for key, name, args in validate_cases:
        err = validate_deferred_call_args(name, args)
        case("validate", key, "null" if err is None else canon_str(err))
    resolve_cases = [
        ("ok", calls_args(("todo_list", '{"title":"x"}'))),
        ("batch", calls_args(("todo_list", '{"title":"x"}'),
                             ("session_search", '{"query":"y"}'))),
        ("direct", calls_args(("execute_code", '{"code":"x"}'))),
        ("missing-req", calls_args(("todo_list", '{}'))),
        ("unknown", calls_args(("nope", '{}'))),
        ("legacy-ok", {"name": "todo_list", "arguments": {"title": "x"}}),
    ]
    for key, args in resolve_cases:
        name, out_args, err = ts.resolve_underlying_call(args)
        if err is not None:
            value = "ERR|" + err_field(err)
        else:
            value = f"{name}|{canon(out_args)}"
        case("resolve", key, value)
    case("scoped", "names",
         ",".join(sorted(ts.scoped_deferrable_names(FAKE_DEFS))))
    for name, defer, reg in [
        ("tool_search", DEFER_SET, True), ("todo_list", DEFER_SET, True),
        ("execute_code", DEFER_SET, True), ("kanban_show", DEFER_SET, True),
        ("mcp__github__create_issue", DEFER_SET, True),
        ("read_file", DEFER_SET, True), ("unregistered_xyz", DEFER_SET, True),
        ("todo_list", None, True),
        ("mcp__github__create_issue", None, True),
        ("todo_list", DEFER_SET, False),
    ]:
        # reg=False == Kotlin registry=null: defer path short-circuits,
        # isliye registry ka farak nahi padta (todo_list defer list me hai).
        case("isdeferrable",
             f"{name}|{str(defer is None).lower()}|{str(not reg).lower()}",
             str(ts.is_deferrable_tool_name(name, defer)).lower())
    case("isbridge", "tool_search", str(ts.is_bridge_tool("tool_search")).lower())
    case("isbridge", "todo_list", str(ts.is_bridge_tool("todo_list")).lower())
    case("bounderror", "short", _bound_error_text("abc"))
    case("bounderror", "long", _bound_error_text("z" * 3000)[-20:])
    case("bounderror", "longlen", str(len(_bound_error_text("z" * 3000))))


if __name__ == "__main__":
    main()
