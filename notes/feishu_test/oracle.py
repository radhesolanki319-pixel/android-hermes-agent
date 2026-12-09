#!/usr/bin/env python3
"""Feishu oracle — asal Python handlers vs Kotlin port.

Asal `tools/feishu_doc_tool.py` / `tools/feishu_drive_tool.py` ke REAL
handlers ko fake lark client (stub `lark_oapi`, `py/` me) par chalata
hai; har case ka natija + banaya hua request (`method`/`url`/`body`)
`CASE|<tag>|<json>` line me print karta hai. Kotlin taraf `Main.kt`
wahi cases wahi canned jawabon par chalata hai; `compare.py` dono ko
structural JSON se milata hai.

NOTE — error envelope ka farak (jaan-bujh kar, header me likha hai):
asal `tool_error` `{"error": ...}` deta hai, Kotlin app-convention se
`{"success": false, "error": ...}`. Yaha Python ke error-natije ko
wahi envelope diya jata hai taaki *sandesh ka text* milaya ja sake.
"""
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "py"))
sys.path.insert(0, "/home/hatch/workspace/own-app-lab/sources/hermes/repo")

from tools import feishu_doc_tool, feishu_drive_tool, feishu_lark  # noqa: E402


class FakeRaw:
    def __init__(self, content: bytes):
        self.content = content


class FakeResponse:
    def __init__(self, code, msg, body_dict):
        self.code = code
        self.msg = msg
        self.raw = FakeRaw(json.dumps(body_dict).encode("utf-8"))
        self.data = body_dict.get("data")


class FakeClient:
    def __init__(self):
        self.next = None
        self.last_request = None

    def request(self, req):
        self.last_request = {
            "method": req.http_method,
            "url": req.final_url(),
            "body": req.body,
        }
        resp = self.next
        self.next = None
        return resp


CLIENT = FakeClient()


def set_canned(code, msg, body_dict):
    CLIENT.next = FakeResponse(code, msg, body_dict)


def norm(result_str):
    """tool_error wale natije ko Kotlin envelope me badlo (text wahi)."""
    obj = json.loads(result_str)
    if "error" in obj and "success" not in obj:
        return {"success": False, "error": obj["error"]}
    return obj


def case(tag, result_str):
    payload = {"result": norm(result_str), "request": CLIENT.last_request}
    print("CASE|%s|%s" % (tag, json.dumps(payload, ensure_ascii=False)))
    CLIENT.last_request = None


def case_pure(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, ensure_ascii=False)))


def main():
    feishu_lark.set_client(CLIENT)

    # --- doc read ---
    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {"content": "Hello doc"}})
    case("doc_read_ok", feishu_doc_tool._handle_feishu_doc_read({"doc_token": "doctoken123"}))

    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {"content": ""}})
    case("doc_read_empty", feishu_doc_tool._handle_feishu_doc_read({"doc_token": "  doctoken123  "}))

    set_canned(230002, "document not found", {"code": 230002, "msg": "document not found"})
    case("doc_read_api_error", feishu_doc_tool._handle_feishu_doc_read({"doc_token": "nope"}))

    case("doc_read_missing_token", feishu_doc_tool._handle_feishu_doc_read({}))

    feishu_lark.set_client(None)
    case("doc_read_no_client", feishu_doc_tool._handle_feishu_doc_read({"doc_token": "x"}))
    feishu_lark.set_client(CLIENT)

    # --- list comments ---
    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {
        "items": [{"comment_id": "c1"}], "has_more": False, "page_token": ""}})
    case("list_comments_ok", feishu_drive_tool._handle_list_comments({"file_token": "tok123"}))

    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {"items": [], "has_more": True, "page_token": "nxt"}})
    case("list_comments_paged", feishu_drive_tool._handle_list_comments(
        {"file_token": "tok123", "page_size": 50, "page_token": "tok 123", "is_whole": True}))

    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {"items": []}})
    case("list_comments_filetype", feishu_drive_tool._handle_list_comments(
        {"file_token": "tok123", "file_type": "doc", "page_size": "25"}))

    case("list_comments_missing", feishu_drive_tool._handle_list_comments({}))
    feishu_lark.set_client(None)
    case("list_comments_no_client", feishu_drive_tool._handle_list_comments({"file_token": "tok123"}))
    feishu_lark.set_client(CLIENT)

    set_canned(1254001, "file not found", {"code": 1254001, "msg": "file not found"})
    case("list_comments_api_error", feishu_drive_tool._handle_list_comments({"file_token": "tok123"}))

    # --- list replies ---
    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {"items": [{"comment_id": "r1"}]}})
    case("list_replies_ok", feishu_drive_tool._handle_list_replies(
        {"file_token": "tok123", "comment_id": "c1"}))

    case("list_replies_missing", feishu_drive_tool._handle_list_replies({"file_token": "tok123"}))

    # --- reply comment ---
    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {"comment_id": "r1"}})
    case("reply_ok", feishu_drive_tool._handle_reply_comment(
        {"file_token": "tok123", "comment_id": "c1", "content": "  thanks!  "}))

    case("reply_missing_content", feishu_drive_tool._handle_reply_comment(
        {"file_token": "tok123", "comment_id": "c1", "content": "   "}))

    set_canned(1069302, "not a local comment", {"code": 1069302, "msg": "not a local comment"})
    case("reply_api_error", feishu_drive_tool._handle_reply_comment(
        {"file_token": "tok123", "comment_id": "c1", "content": "hi"}))

    # --- add comment ---
    set_canned(0, "ok", {"code": 0, "msg": "ok", "data": {"comment_id": "c9"}})
    case("add_ok", feishu_drive_tool._handle_add_comment(
        {"file_token": "tok123", "content": "hello"}))

    case("add_missing", feishu_drive_tool._handle_add_comment({"content": "x"}))

    # --- schemas (description + parameters) ---
    for name, schema in (
        ("doc", feishu_doc_tool.FEISHU_DOC_READ_SCHEMA),
        ("list", feishu_drive_tool.FEISHU_DRIVE_LIST_COMMENTS_SCHEMA),
        ("replies", feishu_drive_tool.FEISHU_DRIVE_LIST_REPLIES_SCHEMA),
        ("reply", feishu_drive_tool.FEISHU_DRIVE_REPLY_SCHEMA),
        ("add", feishu_drive_tool.FEISHU_DRIVE_ADD_COMMENT_SCHEMA),
    ):
        case_pure("schema_%s" % name, {
            "description": schema["description"],
            "parameters": schema["parameters"],
        })

    # --- pure helpers ---
    case_pure("paged_default", feishu_drive_tool._paged_queries({"file_token": "x"}))
    case_pure("paged_whole_token", feishu_drive_tool._paged_queries(
        {"file_token": "x", "page_size": 50, "page_token": "tok 123", "is_whole": True},
        ("is_whole", "true")))
    case_pure("paged_string_size", feishu_drive_tool._paged_queries(
        {"file_token": "x", "page_size": "25"}))
    case_pure("filetype_missing", feishu_drive_tool._file_type({}))
    case_pure("filetype_empty", feishu_drive_tool._file_type({"file_type": ""}))
    case_pure("filetype_doc", feishu_drive_tool._file_type({"file_type": "doc"}))
    case_pure("pagesize_missing", str({}.get("page_size", 100)))
    case_pure("pagesize_int", str({"page_size": 50}.get("page_size", 100)))
    case_pure("pagesize_str", str({"page_size": "25"}.get("page_size", 100)))
    set_canned(None, "file not found", {"code": None, "msg": "file not found"})
    case("list_comments_none_code", feishu_drive_tool._handle_list_comments({"file_token": "tok123"}))


if __name__ == "__main__":
    main()
