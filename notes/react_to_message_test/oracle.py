#!/usr/bin/env python3
"""react_to_message oracle — ASAL Python tool + ASAL SessionDB vs Kotlin.

Seed Main.kt jaisa (fresh DB par row ids 1..7):
  s1: 1=user "how do i center a div" (seeded: user ❤️)
      2=assistant "use flexbox"      (seeded: agent 🔥 + display_metadata {"foo":"bar"})
      3=user "thanks!"
      4=user "   "                   (whitespace — latestMessageRowId skip kare)
      5=user "old joke"              (raw SQL se active=0)
      7=user "broken meta"          (raw SQL se display_metadata corrupt)
  s2: 6=user "elsewhere"

Asal `react_to_message_tool.react_to_message_tool` hi chalaya jata hai —
sirf `_open_session_db` (asal DB lautaye), `get_session_env` (session key)
aur `release_or_close` (no-op — warna DB band ho jayega) monkeypatched hain.

Normalize (donon taraf barabar):
- `at` timestamps → 0 (Python time.time() har run alag hota hai).
- Galti: Python `tool_error` = {"error": msg}; Kotlin `ToolJson.error` =
  {"success": false, "error": msg} (ghar ka convention) — oracle Kotlin
  envelope me badal kar chhapta hai.
- JSON canonical: json.dumps(sort_keys=True, separators=(",", ":")).
"""
import json
import os
import sqlite3
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, "/home/hatch/workspace/own-app-lab/sources/hermes/repo")
os.environ.setdefault("TZ", "UTC")

TMP = tempfile.mkdtemp(prefix="react_oracle_")
os.environ["HERMES_HOME"] = TMP

from hermes_state import SessionDB  # noqa: E402
import hermes_state_registry  # noqa: E402
from tools import react_to_message_tool as reactions  # noqa: E402

DB_PATH = Path(TMP) / "state.db"
db = SessionDB(db_path=DB_PATH)

S1 = db.create_session("react-test", "test")
db.append_message(S1, "user", "how do i center a div")
db.append_message(S1, "assistant", "use flexbox", display_metadata={"foo": "bar"})
db.append_message(S1, "user", "thanks!")
db.append_message(S1, "user", "   ")
db.append_message(S1, "user", "old joke")
S2 = db.create_session("other", "test")
db.append_message(S2, "user", "elsewhere")

# Row ids — fresh DB par 1..6 hone chahiye; nahi toh seed hi alag hai.
rows = [m["_row_id"] for m in db.get_messages_as_conversation(S1, include_row_ids=True)]
rows2 = [m["_row_id"] for m in db.get_messages_as_conversation(S2, include_row_ids=True)]
assert rows == [1, 2, 3, 4, 5], f"unexpected s1 row ids: {rows}"
assert rows2 == [6], f"unexpected s2 row ids: {rows2}"

# Seed lock — deactivate se PEHLE capture karo (get_messages_as_conversation
# sirf active rows deta hai; row 5 baad me inactive hoti hai). Print
# cases ke saath neeche hota hai (case_raw tab tak defined hai).
s1_rows = [(m["_row_id"], m["role"]) for m in db.get_messages_as_conversation(S1, include_row_ids=True)]
seed_rows = sorted(s1_rows + [(6, "user")])

# Seed reactions (asal DB method se) + inactive row (raw SQL).
db.set_message_reaction(S1, 1, "❤️", author="user")
db.set_message_reaction(S1, 2, "🔥", author="agent")
conn = sqlite3.connect(DB_PATH)
conn.execute("UPDATE messages SET active = 0 WHERE id = 5")
conn.commit()
conn.close()

# Tool ke bahari dependencies stub karo (DB + session env asal hain).
reactions._open_session_db = lambda: db
SESSION_KEY = [S1]


def _session_env(name, default=""):
    return SESSION_KEY[0]


reactions.get_session_env = _session_env
hermes_state_registry.release_or_close = lambda _db: None


def canon(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def normalize(raw):
    """Tool ka natija Kotlin CASE value jaisa banao."""
    try:
        obj = json.loads(raw)
    except Exception:
        return raw
    if isinstance(obj, dict) and "error" in obj and "success" not in obj:
        obj = {"success": False, "error": obj["error"]}
    if isinstance(obj, dict) and isinstance(obj.get("reactions"), list):
        obj = dict(obj)
        obj["reactions"] = [
            {**r, "at": 0} if isinstance(r, dict) else r for r in obj["reactions"]
        ]
    return canon(obj)


def case(key, raw):
    print(f"CASE|react|{key}|{normalize(raw)}")


def case_raw(key, value):
    print(f"CASE|react|{key}|{value}")


def display_meta(row_id):
    conn = sqlite3.connect(DB_PATH)
    raw = conn.execute(
        "SELECT display_metadata FROM messages WHERE id = ?", (row_id,)
    ).fetchone()[0]
    conn.close()
    try:
        obj = json.loads(raw) if raw else {}
    except Exception:
        obj = {}
    if not isinstance(obj, dict):
        obj = {}
    if isinstance(obj.get("reactions"), list):
        obj = dict(obj)
        obj["reactions"] = [
            {**r, "at": 0} if isinstance(r, dict) else r for r in obj["reactions"]
        ]
    return canon(obj)


def call(emoji=None, message_row_id=None, messages_back=None, session=True):
    SESSION_KEY[0] = S1 if session else ""
    kwargs = {}
    if message_row_id is not None:
        kwargs["message_row_id"] = message_row_id
    if messages_back is not None:
        kwargs["messages_back"] = messages_back
    return reactions.react_to_message_tool(
        emoji if emoji is not None else "", **kwargs
    )


case_raw("seed", ",".join(f"{rid}:{role}" for rid, role in seed_rows))

case("default", call("👍"))
case("same-again", call("👍"))
case("replace", call("❤️"))
case("clear-empty", call(""))
case("missing-emoji", call(None))
case("back1", call("😂", messages_back=1))
case("back1-replace", call("🔥", messages_back=1))
case("back2", call("👍", messages_back=2))
case("back-neg", call("👍", messages_back=-1))
case("explicit-assistant", call("🎉", message_row_id=2))
case_raw("meta-row2", display_meta(2))
case("explicit-foreign", call("👍", message_row_id=6))
case("explicit-inactive", call("👍", message_row_id=5))
case("explicit-missing-row", call("👍", message_row_id=999))
case("no-session", call("👍", session=False))
# Broken-meta row abhi banti hai (is se pehle default cases me row 7
# latest user ban jata — isliye seed ke baad, aakhir me).
db.append_message(S1, "user", "broken meta")
conn = sqlite3.connect(DB_PATH)
conn.execute("UPDATE messages SET display_metadata = 'not-json{{{' WHERE id = 7")
conn.commit()
conn.close()
case("broken-meta", call("👍", message_row_id=7))
case_raw("meta-row7", display_meta(7))
