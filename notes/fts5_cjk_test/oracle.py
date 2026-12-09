#!/usr/bin/env python3
"""FTS5 CJK oracle — asal C code (native/fts5_cjk/fts5_cjk.c) ka Python
transliteration + `hermes_state_fts.py` ke DDL/config niyam.

CASE lines: `CASE|<tag>|<json>` — compare.py inhe Main.kt ke output se milata hai.
Corpus me diacritics/combining marks aur No/Nl digits (², ½) JAAN-BUJH KAR
nahi hain: un par Python `str.isalnum()`/`lower()` aur JVM ke
`isLetterOrDigit`/`toLowerCase` alag ho sakte hain (Fts5Cjk.kt header dekho).
"""
import json
import sys

# ── CJK classification — fts5_cjk.c ke cjk_is_cjk se akshar-ba-akshar ──


def is_cjk(cp):
    return (
        0xAC00 <= cp <= 0xD7A3
        or 0x1100 <= cp <= 0x11FF
        or 0x3130 <= cp <= 0x318F
        or 0xA960 <= cp <= 0xA97F
        or 0xD7B0 <= cp <= 0xD7FF
        or 0x4E00 <= cp <= 0x9FFF
        or 0x3400 <= cp <= 0x4DBF
        or 0xF900 <= cp <= 0xFAFF
        or 0x20000 <= cp <= 0x2FA1F
        or 0x3040 <= cp <= 0x309F
        or 0x30A0 <= cp <= 0x30FF
        or 0x31F0 <= cp <= 0x31FF
    )


# ── unicode61 jaisi segmentation (approximation — header dekho) ──


def unicode61_tokens(text):
    out = []
    group = 0
    i = 0
    while i < len(text):
        if not text[i].isalnum():
            i += 1
            continue
        s = i
        while i < len(text) and text[i].isalnum():
            i += 1
        out.append((text[s:i].lower(), s, i, group))
        group += 1
    return out


# ── cjk_emit — C code ka transliteration (code-point units) ──


def emit_token(tok, out):
    text, start, _end, group = tok
    cps = list(text)
    if not any(is_cjk(ord(c)) for c in cps):
        out.append((text, start, start + len(cps), group))
        return
    i = 0
    while i < len(cps):
        seg = i
        if not is_cjk(ord(cps[i])):
            i += 1
            while i < len(cps) and not is_cjk(ord(cps[i])):
                i += 1
            out.append(("".join(cps[seg:i]), start + seg, start + i, group))
        else:
            b0 = seg
            b1 = seg + 1
            i += 1
            n = 1
            while i < len(cps) and is_cjk(ord(cps[i])):
                i += 1
                n += 1
                if n >= 2:
                    b2 = i
                    out.append(("".join(cps[b0:b2]), start + b0, start + b2, group))
                    b0, b1 = b1, b2
            if n == 1:
                out.append(("".join(cps[seg:b1]), start + seg, start + b1, group))


def tokenize(text):
    out = []
    for tok in unicode61_tokens(text):
        emit_token(tok, out)
    return out


def index_text(content):
    if content is None:
        return None
    return " ".join(t[0] for t in tokenize(content))


def build_match(query):
    toks = tokenize(query)
    if not toks:
        return ""
    groups = {}
    for t in toks:
        groups.setdefault(t[3], []).append(t[0])
    parts = []
    for g in sorted(groups):
        parts.append('"' + " ".join(x.replace('"', '""') for x in groups[g]) + '"')
    return " ".join(parts)


# ── Config gate — _cjk_fts_config_enabled ──


def is_enabled(cfg):
    v = cfg.get("cjk_fts")
    if v is None:
        return True
    return str(v).strip().lower() not in ("0", "false", "off", "no")


# ── DDL — Fts5Cjk.kt ke constants se akshar-ba-akshar milna chahiye ──

VIEW_SQL = (
    "CREATE VIEW IF NOT EXISTS messagesFtsCjkSrc AS "
    "SELECT id, role, content, toolName, toolCalls FROM messages WHERE role <> 'tool'"
)
TABLE_SQL = (
    "CREATE VIRTUAL TABLE IF NOT EXISTS messagesFtsCjk USING fts5("
    "content, toolName, toolCalls, "
    "content='messagesFtsCjkSrc', content_rowid='id', tokenize='unicode61')"
)
INSERT_SQL = "INSERT INTO messagesFtsCjk(rowid, content, toolName, toolCalls) VALUES (?, ?, ?, ?)"
DELETE_SQL = (
    "INSERT INTO messagesFtsCjk(messagesFtsCjk, rowid, content, toolName, toolCalls) "
    "VALUES ('delete', ?, ?, ?, ?)"
)
UPDATE_SQL = DELETE_SQL
UPDATE_INSERT_SQL = INSERT_SQL


def case(tag, v):
    print("CASE|%s|%s" % (tag, json.dumps(v, ensure_ascii=False)))


def main():
    tok_cases = [
        "hello world",
        "웅기가말했다",
        "일본",
        "캘린더",
        "한",
        "hello캘린더world",
        "abc日本語def",
        "こんにちは",
        "カタカナ",
        "你好世界",
        "2024년",
        "a日本b",
        "日本語x日",
        "hi 일본 bye",
        "don't stop",
        "email@example.com",
        "ABC Def",
        "Äpfel",
        "",
        "   !!!",
        "𠀀𠀁",
        "a_b",
        "项目",
        "우리",
        "구글",
        "hello123",
        "x𠀀y",
    ]
    for n, text in enumerate(tok_cases, 1):
        case("tok_%02d" % n, [[t, s, e, g] for (t, s, e, g) in tokenize(text)])
    for n, text in enumerate(
        ["Hello 캘린더 world", "你好世界", "", "no cjk here", None], 1
    ):
        case("idx_%02d" % n, index_text(text))
    for n, q in enumerate(["캘린더", "hello 캘린더", "", "일본", "你好", "a b"], 1):
        case("m_%02d" % n, build_match(q))
    cfg_cases = [None, "false", "0", "off", "no", "true", "YES", False, 0, "  False  ", "on", "1"]
    for n, v in enumerate(cfg_cases, 1):
        case("cfg_%02d" % n, is_enabled({"cjk_fts": v}))
    case("ddl_view", VIEW_SQL)
    case("ddl_table", TABLE_SQL)
    case("ddl_insert", INSERT_SQL)
    case("ddl_delete", DELETE_SQL)
    case("ddl_update", UPDATE_SQL)
    case("ddl_update_insert", UPDATE_INSERT_SQL)
    # Schema scenarios: fresh enabled / stale enabled / disabled.
    case("sch_enabled_fresh", {"exec": [VIEW_SQL, TABLE_SQL], "set": {}})
    case("sch_enabled_stale", {"exec": [VIEW_SQL, TABLE_SQL], "set": {"fts_cjk_stale": "0"}})
    case(
        "sch_disabled",
        {"exec": ["DROP TABLE IF EXISTS messagesFtsCjk"], "set": {"fts_cjk_stale": "1"}},
    )
    # tokenizedRow.
    for n, (rid, c, tn, tc) in enumerate(
        [
            (7, "你好世界", "search", None),
            (3, None, None, None),
            (9, "hello", "tool_x", '{"a":1}'),
        ],
        1,
    ):
        case("row_%02d" % n, [rid, index_text(c), index_text(tn), index_text(tc)])


if __name__ == "__main__":
    main()
