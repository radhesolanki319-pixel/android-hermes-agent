#!/usr/bin/env python3
"""Yuanbao oracle — asal Python tools + sticker fns vs Kotlin port.

Asal `tools/yuanbao_tools.py` ke REAL handlers (fake YuanbaoAdapter +
fake session env par) + asal `gateway/platforms/yuanbao_sticker.py` ke
REAL fns + asal `gateway/platforms/base.py` ke REAL `extract_media` /
`filter_media_delivery_paths` / `validate_media_delivery_path` ko
chalata hai; har case ka natija `CASE|<tag>|<json>` line me print karta
hai. Kotlin taraf `Main.kt` wahi cases wahi canned data par chalata hai;
`compare.py` dono ko structural JSON se milata hai.

Seams (donon taraf barabar): fake adapter, session env dict, media
validation ke liye asli temp files (/tmp/yuanbao_test_media).
Random sticker case CASE me nahi hai (random) — sirf kt_ check.
"""
import asyncio
import json
import os
import sys
import tempfile

sys.path.insert(0, "/home/hatch/workspace/own-app-lab/sources/hermes/repo")

from tools import yuanbao_tools  # noqa: E402
from gateway.platforms import yuanbao_sticker  # noqa: E402
from gateway.platforms.base import BasePlatformAdapter  # noqa: E402

TMPDIR = "/tmp/yuanbao_test_media"
os.makedirs(TMPDIR, exist_ok=True)
for name in ("pic.png", "doc.pdf", "song.mp3"):
    open(os.path.join(TMPDIR, name), "wb").close()

ENV = {"HERMES_SESSION_CHAT_ID": "group:328306697", "HERMES_SESSION_PLATFORM": ""}

MEMBERS = [
    {"user_id": "u1", "nickname": "Alice", "user_type": 1},
    {"user_id": "u2", "nickname": "Bob", "user_type": 1},
    {"user_id": "u3", "nickname": "Yuanbao", "user_type": 2},
    {"user_id": "u4", "nick_name": "HelperBot", "role": 3},
    {"user_id": "u5", "nickname": "Bobby", "user_type": 1},
]
GROUP_INFO = {"group_name": "Pai Group", "member_count": 5, "owner_id": "u1", "owner_nickname": "Alice"}


class FakeSendResult:
    def __init__(self, success, message_id=None, error=None):
        self.success = success
        self.message_id = message_id
        self.error = error


class FakeAdapter:
    def __init__(self):
        self.calls = []

    async def query_group_info(self, group_code):
        if group_code == "fail":
            return None
        return dict(GROUP_INFO)

    async def get_group_member_list(self, group_code, offset=0, limit=200):
        if group_code == "fail":
            return None
        if group_code == "empty":
            return {"members": []}
        return {"members": [dict(m) for m in MEMBERS]}

    async def send_sticker(self, chat_id, sticker_name=None, face_index=None, reply_to=None, **kw):
        self.calls.append(["send_sticker", chat_id, sticker_name, reply_to])
        if chat_id == "group:fail":
            return FakeSendResult(False, error="sticker send failed (test)")
        return FakeSendResult(True, message_id="m-sticker")

    async def send_dm(self, user_id, text, group_code=""):
        self.calls.append(["send_dm", user_id, text, group_code])
        if text.startswith("FAIL"):
            return FakeSendResult(False, error="dm send failed (test)")
        return FakeSendResult(True, message_id="m-dm")

    async def send_image_file(self, chat_id, image_path, caption=None, reply_to=None, metadata=None, **kw):
        self.calls.append(["send_image_file", chat_id, image_path])
        return FakeSendResult(True, message_id="m-img")

    async def send_document(self, chat_id, file_path, filename=None, caption=None, reply_to=None, metadata=None, **kw):
        self.calls.append(["send_document", chat_id, file_path])
        return FakeSendResult(True, message_id="m-doc")


FAKE = FakeAdapter()
yuanbao_tools._get_active_adapter = lambda: FAKE
yuanbao_tools._session_env = lambda name: ENV.get(name, "")

HANDLERS = {schema["name"]: handler for schema, handler, _ in yuanbao_tools._TOOLS}


def emit(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, ensure_ascii=False, sort_keys=True)))


def run_tool(name, args, env=None, adapter="__keep__"):
    global ENV
    saved_env = ENV
    saved_adapter = yuanbao_tools._get_active_adapter
    if env is not None:
        ENV = env
        yuanbao_tools._session_env = lambda n: ENV.get(n, "")
    if adapter == "none":
        yuanbao_tools._get_active_adapter = lambda: None
    elif adapter != "__keep__":
        yuanbao_tools._get_active_adapter = lambda: adapter
    FAKE.calls.clear()
    try:
        out = asyncio.run(HANDLERS[name](args))
        return {"result": json.loads(out), "calls": list(FAKE.calls)}
    finally:
        ENV = saved_env
        yuanbao_tools._session_env = lambda n: ENV.get(n, "")
        yuanbao_tools._get_active_adapter = saved_adapter


# --- Sticker catalogue (pure fns) ---
emit("sticker_search_666", {"results": yuanbao_sticker.search_stickers("666", limit=10)})
emit("sticker_search_cool", {"results": yuanbao_sticker.search_stickers("cool", limit=10)})
emit("sticker_search_empty", {"results": yuanbao_sticker.search_stickers("", limit=10)})
emit("sticker_search_id278", {"results": yuanbao_sticker.search_stickers("278", limit=10)})
emit("sticker_search_bixin", {"results": yuanbao_sticker.search_stickers("比心", limit=10)})
emit("sticker_search_nomatch", {"results": yuanbao_sticker.search_stickers("zzz-no-match", limit=10)})
emit("sticker_by_name_bixin", yuanbao_sticker.get_sticker_by_name("比心"))
emit("sticker_by_name_666", yuanbao_sticker.get_sticker_by_name("666"))
emit("sticker_by_name_missing", yuanbao_sticker.get_sticker_by_name("zzz-nope"))
emit("sticker_by_id_278", yuanbao_sticker.get_sticker_by_id("278"))
emit("sticker_by_id_999", yuanbao_sticker.get_sticker_by_id("999"))
emit("sticker_face_body", yuanbao_sticker.build_face_msg_body(3, data="x"))
emit("sticker_msg_body", yuanbao_sticker.build_sticker_msg_body(yuanbao_sticker.STICKER_MAP["比心"]))

# --- Tools: group info / members ---
emit("group_info_ok", run_tool("yb_query_group_info", {"group_code": "328306697"}))
emit("group_info_missing", run_tool("yb_query_group_info", {}))
emit("group_info_fail", run_tool("yb_query_group_info", {"group_code": "fail"}))
emit("members_list_all", run_tool("yb_query_group_members", {"group_code": "328306697", "action": "list_all"}))
emit("members_find_bob", run_tool("yb_query_group_members", {"group_code": "328306697", "action": "find", "name": "bob"}))
emit("members_find_alice", run_tool("yb_query_group_members", {"group_code": "328306697", "action": "find", "name": "alice"}))
emit("members_find_nomatch", run_tool("yb_query_group_members", {"group_code": "328306697", "action": "find", "name": "zzz"}))
emit("members_list_bots", run_tool("yb_query_group_members", {"group_code": "328306697", "action": "list_bots"}))
emit("members_mention", run_tool("yb_query_group_members", {"group_code": "328306697", "action": "list_all", "mention": True}))
emit("members_empty", run_tool("yb_query_group_members", {"group_code": "empty", "action": "list_all"}))
emit("members_fail", run_tool("yb_query_group_members", {"group_code": "fail", "action": "list_all"}))
emit("members_no_adapter", run_tool("yb_query_group_members", {"group_code": "328306697", "action": "list_all"}, adapter="none"))

# --- Tools: stickers via tool ---
emit("send_sticker_name", run_tool("yb_send_sticker", {"sticker": "比心", "chat_id": "group:328306697"}))
emit("send_sticker_id", run_tool("yb_send_sticker", {"sticker": "278", "chat_id": "group:328306697"}))
emit("send_sticker_default_chat", run_tool("yb_send_sticker", {"sticker": "ok"}))
emit("send_sticker_unknown", run_tool("yb_send_sticker", {"sticker": "zzz-nope", "chat_id": "group:328306697"}))
emit("send_sticker_no_chat", run_tool("yb_send_sticker", {"sticker": "ok"}, env={}))
emit("send_sticker_fail", run_tool("yb_send_sticker", {"sticker": "ok", "chat_id": "group:fail"}))

# --- Tools: DM ---
emit("send_dm_by_name", run_tool("yb_send_dm", {"group_code": "328306697", "name": "Alice", "message": "hello"}))
emit("send_dm_by_id", run_tool("yb_send_dm", {"user_id": "u2", "message": "hi there"}))
emit("send_dm_multi_match", run_tool("yb_send_dm", {"group_code": "328306697", "name": "bob", "message": "hi"}))
emit("send_dm_no_match", run_tool("yb_send_dm", {"group_code": "328306697", "name": "zzz", "message": "hi"}))
emit("send_dm_empty", run_tool("yb_send_dm", {"group_code": "328306697", "name": "Alice", "message": ""}))
emit("send_dm_text_fail", run_tool("yb_send_dm", {"group_code": "328306697", "name": "Alice", "message": "FAIL boom"}))
emit("send_dm_media_png", run_tool("yb_send_dm", {
    "group_code": "328306697", "name": "Alice",
    "message": "see this MEDIA:%s/pic.png" % TMPDIR}))
emit("send_dm_media_missing", run_tool("yb_send_dm", {
    "group_code": "328306697", "name": "Alice",
    "message": "see this MEDIA:%s/nope.png" % TMPDIR}))
emit("send_dm_media_files", run_tool("yb_send_dm", {
    "group_code": "328306697", "name": "Alice", "message": "",
    "media_files": [{"path": "%s/doc.pdf" % TMPDIR, "is_voice": False}]}))
emit("send_dm_media_voice", run_tool("yb_send_dm", {
    "group_code": "328306697", "name": "Alice",
    "message": "[[audio_as_voice]] listen MEDIA:%s/song.mp3" % TMPDIR}))

# --- MEDIA extraction (asal base.py) ---
PIC = "%s/pic.png" % TMPDIR
DOC = "%s/doc.pdf" % TMPDIR
SONG = "%s/song.mp3" % TMPDIR


def extract_case(tag, content):
    media, cleaned = BasePlatformAdapter.extract_media(content)
    emit(tag, {"media": [[p, v] for p, v in media], "cleaned": cleaned})


extract_case("extract_plain", "see this MEDIA:%s and more" % PIC)
extract_case("extract_fenced", "```\nMEDIA:%s\n```\nreal MEDIA:%s" % (PIC, DOC))
extract_case("extract_inline", "example `MEDIA:%s` and real MEDIA:%s" % (PIC, DOC))
extract_case("extract_dedupe", "MEDIA:%s then MEDIA:%s again" % (PIC, PIC))
extract_case("extract_voice", "[[audio_as_voice]] hear MEDIA:%s" % SONG)
extract_case("extract_blockquote", "> MEDIA:%s\nreal MEDIA:%s" % (PIC, DOC))
extract_case("extract_none", "no tags here at all")


def filter_case(tag, files):
    emit(tag, {"filtered": [[p, v] for p, v in BasePlatformAdapter.filter_media_delivery_paths(files)]})


filter_case("filter_ok", [(PIC, False), (DOC, False)])
filter_case("filter_missing", [(PIC, False), ("%s/nope.png" % TMPDIR, False)])
filter_case("filter_denied", [("/etc/passwd", False), (PIC, False)])


def validate_case(tag, path):
    emit(tag, {"validated": BasePlatformAdapter.validate_media_delivery_path(path)})


validate_case("validate_ok", PIC)
validate_case("validate_missing", "%s/nope.png" % TMPDIR)
validate_case("validate_denied", "/etc/passwd")
validate_case("validate_relative", "relative/pic.png")
