"""Stub lark_oapi — sirf oracle harness ke liye.

Asal SDK (`lark_oapi`) VM par installed nahi hai; `tools/feishu_lark.py`
ka `build_request` isse lazily import karta hai. Yeh stub sirf wahi
surface deta hai jo `build_request` istemal karta hai
(`AccessTokenType`, `HttpMethod`, `BaseRequest.builder()`), aur request
ko record karke uska final URL banata hai (path substitution + query
string) — taaki Kotlin ke URL-building se milaya ja sake.
"""
import urllib.parse


class AccessTokenType:
    TENANT = "tenant"
    APP = "app"
    USER = "user"


class _BaseRequest:
    def __init__(self, method, uri, token_types, paths, queries, body):
        self.http_method = method
        self.uri = uri
        self.token_types = token_types
        self.paths = paths or {}
        self.queries = queries or []
        self.body = body

    def final_url(self, base="https://open.feishu.cn"):
        url = self.uri
        for key, value in (self.paths or {}).items():
            url = url.replace(
                ":" + key, urllib.parse.quote(str(value), safe=""))
        if self.queries:
            url += "?" + "&".join(
                urllib.parse.quote(str(k), safe="") + "=" +
                urllib.parse.quote(str(v), safe="")
                for k, v in self.queries)
        return base + url

    @classmethod
    def builder(cls):
        return _Builder()


class _Builder:
    def __init__(self):
        self._method = None
        self._uri = None
        self._token_types = None
        self._paths = None
        self._queries = None
        self._body = None

    def http_method(self, method):
        self._method = method
        return self

    def uri(self, uri):
        self._uri = uri
        return self

    def token_types(self, token_types):
        self._token_types = token_types
        return self

    def paths(self, paths):
        self._paths = paths
        return self

    def queries(self, queries):
        self._queries = queries
        return self

    def body(self, body):
        self._body = body
        return self

    def build(self):
        return _BaseRequest(
            self._method, self._uri, self._token_types,
            self._paths, self._queries, self._body)
