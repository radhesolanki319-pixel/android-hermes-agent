#!/usr/bin/env python3
"""Oracle: asal dashboard-auth providers (plugins/dashboard_auth/*) ko stubs par chalakar
har CASE tag ke liye `CASE|<tag>|<json>` likhta hai. Kotlin side (Main.kt) wahi tags
wahi values se emit karta hai; compare.py structural JSON compare karta hai.

Stubs: httpx (VM me nahi hai) sys.modules me fake; JWKS client fake (PyJWT-signed
tokens, cryptography se bani RSA/EC keys); time.time fixed (FIXED_NOW) taaki
Basic ke HMAC tokens byte-identical rahen.
"""
import base64
import hashlib
import hmac
import json
import math
import sys
import time
import types

sys.path.insert(0, "/home/hatch/workspace/own-app-lab/sources/hermes/repo")

# ---- httpx stub (sirf post/get + RequestError chahiye) ----
FAKE_HTTP = {"post": None, "get": None}


class _FakeResponse:
    def __init__(self, status_code, body, content_type="application/json", url=""):
        self.status_code = status_code
        self.text = body if isinstance(body, str) else json.dumps(body)
        self.headers = {"content-type": content_type}
        self.url = url

    def json(self):
        return json.loads(self.text)


class _RequestError(Exception):
    pass


_httpx = types.ModuleType("httpx")
_httpx.RequestError = _RequestError
_httpx.post = lambda url, **kw: FAKE_HTTP["post"](url, kw)
_httpx.get = lambda url, **kw: FAKE_HTTP["get"](url, kw)
sys.modules["httpx"] = _httpx

import jwt  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import rsa, ec  # noqa: E402
from cryptography.hazmat.primitives import serialization  # noqa: E402

from hermes_cli.dashboard_auth import base as b  # noqa: E402
from plugins.dashboard_auth import _shared as sh  # noqa: E402
from plugins.dashboard_auth import basic as basic_mod  # noqa: E402
from plugins.dashboard_auth import drain as drain_mod  # noqa: E402
from plugins.dashboard_auth import nous as nous_mod  # noqa: E402
from plugins.dashboard_auth import self_hosted as self_mod  # noqa: E402

FIXED_NOW = 1780000000
_orig_time = time.time
time.time = lambda: FIXED_NOW
# PyJWT time-claim jaanch datetime.now() se karta hai (time.time se nahi) —
# isliye jwt.api_jwt.datetime bhi fixed now par patch karo, warna FIXED_NOW
# wale tokens asal waqt (Dec 2026) ke hisaab se expired dikhenge.
import datetime as _dt


class _FixedDatetime(_dt.datetime):
    @classmethod
    def now(cls, tz=None):
        return _dt.datetime.fromtimestamp(FIXED_NOW, tz=tz or _dt.timezone.utc)


jwt.api_jwt.datetime = _FixedDatetime


def emit(tag, v):
    print("CASE|%s|%s" % (tag, json.dumps(v, default=str, ensure_ascii=False)))


def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


# ---- keys: RSA + EC (PyJWT sign; Kotlin apni keys se wahi claims sign karta hai) ----
RSA_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
RSA_PUB = RSA_KEY.public_key()
RSA_PEM = RSA_KEY.private_bytes(serialization.Encoding.PEM,
                                serialization.PrivateFormat.PKCS8,
                                serialization.NoEncryption())
EC_KEY = ec.generate_private_key(ec.SECP256R1())
EC_PUB = EC_KEY.public_key()
EC_PEM = EC_KEY.private_bytes(serialization.Encoding.PEM,
                              serialization.PrivateFormat.PKCS8,
                              serialization.NoEncryption())

JWKS = {"keys": [{
    "kty": "RSA", "kid": "test-kid-1", "use": "sig", "alg": "RS256",
    "n": b64u(RSA_PUB.public_numbers().n.to_bytes(256, "big")),
    "e": b64u(RSA_PUB.public_numbers().e.to_bytes(3, "big")),
}, {
    "kty": "EC", "kid": "test-kid-ec", "use": "sig", "alg": "ES256", "crv": "P-256",
    "x": b64u(EC_PUB.public_numbers().x.to_bytes(32, "big")),
    "y": b64u(EC_PUB.public_numbers().y.to_bytes(32, "big")),
}]}


class FakeJwksClient:
    """PyJWT ke PyJWKClient jaisa: kid se key; mode se error injection."""

    def __init__(self, mode="ok"):
        self.mode = mode

    def get_signing_key_from_jwt(self, token):
        if self.mode == "connection":
            raise jwt.PyJWKClientConnectionError("JWKS down")
        if self.mode == "client_error":
            raise jwt.PyJWKClientError("bad jwks shape")
        if self.mode == "other":
            raise RuntimeError("weird")
        try:
            header = jwt.get_unverified_header(token)
        except Exception as exc:
            raise jwt.DecodeError(str(exc))
        kid = header.get("kid")
        for k in JWKS["keys"]:
            if k["kid"] == kid:
                if k["kty"] == "RSA":
                    key = jwt.algorithms.RSAAlgorithm.from_jwk(json.dumps(k))
                else:
                    key = jwt.algorithms.ECAlgorithm.from_jwk(json.dumps(k))
                return types.SimpleNamespace(key=key)
        raise jwt.PyJWKSetError("no key for kid %r" % kid)


def sign_rs256(claims, kid="test-kid-1"):
    return jwt.encode(claims, RSA_PEM, algorithm="RS256", headers={"kid": kid})


def sign_es256(claims, kid="test-kid-ec"):
    return jwt.encode(claims, EC_PEM, algorithm="ES256", headers={"kid": kid})


def session_dict(s):
    return {"user_id": s.user_id, "email": s.email, "display_name": s.display_name,
            "org_id": s.org_id, "provider": s.provider, "expires_at": s.expires_at,
            "access_token": s.access_token, "refresh_token": s.refresh_token}


def err_outcome(fn):
    """fn() chalao: natija ya exception ka [type, message]."""
    try:
        return ["OK", fn()]
    except Exception as exc:  # noqa: BLE001
        return [type(exc).__name__, str(exc)]


# ---- shared: b64url / leeway / env-or-cfg / redirect ----
emit("b64url", [sh.b64url_no_pad(b""), sh.b64url_no_pad(b"\xfb\xff"), sh.b64url_no_pad(b"hello")])
emit("parse_leeway", [sh.parse_leeway(v) for v in
                      (None, "", "30", "0", "-5", "abc", "nan", "inf", "  45.5  ", 60, "60.0")])
import os as _os
_os.environ["DA_TEST_X"] = "  envval  "
_os.environ["DA_TEST_EMPTY"] = "   "
emit("resolve_env_or_cfg", [
    sh.resolve_env_or_cfg("DA_TEST_X", "cfgval"),
    sh.resolve_env_or_cfg("DA_TEST_EMPTY", "cfgval"),
    sh.resolve_env_or_cfg("DA_TEST_MISSING", "cfgval"),
    sh.resolve_env_or_cfg("DA_TEST_MISSING", ""),
    sh.resolve_env_or_cfg("DA_TEST_MISSING", None),
])
emit("validate_redirect_uri", [
    err_outcome(lambda: sh.validate_redirect_uri("https://dash.example.com/auth/callback")),
    err_outcome(lambda: sh.validate_redirect_uri("http://192.168.1.5:8080/auth/callback")),
    err_outcome(lambda: sh.validate_redirect_uri("ftp://x/auth/callback")),
    err_outcome(lambda: sh.validate_redirect_uri("https://x/other")),
    err_outcome(lambda: sh.validate_redirect_uri("https://x")),
])

# ---- PKCE: structural properties (random values — sirf properties compare hongi) ----
start = sh.pkce_login_start("https://idp.example.com/oauth/authorize", client_id="cid1",
                            scope="openid profile", redirect_uri="https://dash.example.com/auth/callback")
_cookie = start.cookie_payload["hermes_session_pkce"]
_verifier = _cookie.split("verifier=")[1]
_state = _cookie.split(";")[0].split("state=")[1]
_params = dict(p.split("=", 1) for p in start.redirect_url.split("?", 1)[1].split("&"))
_challenge_ok = _params["code_challenge"] == b64u(hashlib.sha256(_verifier.encode("ascii")).digest())
emit("pkce_props", {
    "verifier_len": len(_verifier), "state_len": len(_state),
    "challenge_ok": _challenge_ok, "method": _params.get("code_challenge_method"),
    "response_type": _params.get("response_type"), "client_id": _params.get("client_id"),
    "cookie_has_state": _cookie.startswith("state="), "cookie_has_verifier": ";verifier=" in _cookie,
})

# ---- parse_json_body / exchange_token / refresh_token_from / session_from_claims ----
class _Resp:
    def __init__(self, headers, body):
        self.headers = headers
        self._body = body

    def json(self):
        return json.loads(self._body)


emit("parse_json_body", [
    sh.parse_json_body(_Resp({"content-type": "application/json"}, '{"a": 1}')),
    sh.parse_json_body(_Resp({"content-type": "text/plain"}, '{"a": 1}')),
    sh.parse_json_body(_Resp({"content-type": "application/json"}, '[1, 2]')),
    sh.parse_json_body(_Resp({"content-type": "application/json"}, '{bad')),
    sh.parse_json_body(_Resp({}, '{"a": 1}')),
])


def _fake_post_factory(status, body, content_type="application/json"):
    def _post(url, kw):
        return _FakeResponse(status, body, content_type)
    return _post


def _exchange_ok():
    FAKE_HTTP["post"] = _fake_post_factory(200, {"id_token": "tok123", "refresh_token": "rt1", "token_type": "Bearer"})
    return sh.exchange_token("https://idp/token", {"grant_type": "x"}, bad_request_exc=b.InvalidCodeError,
                             idp="IDP", endpoint="OIDC token endpoint", token_key="id_token",
                             missing_msg="missing id_token")


def _exchange_case(status, body, exc):
    FAKE_HTTP["post"] = _fake_post_factory(status, body)
    return sh.exchange_token("https://idp/token", {"grant_type": "x"}, bad_request_exc=exc,
                             idp="IDP", endpoint="OIDC token endpoint", token_key="id_token",
                             missing_msg="missing id_token")


emit("exchange_token", [
    err_outcome(lambda: _exchange_ok()),
    err_outcome(lambda: _exchange_case(400, {"error": "invalid_grant"}, b.InvalidCodeError)),
    err_outcome(lambda: _exchange_case(400, {"error": "invalid_grant"}, b.RefreshExpiredError)),
    err_outcome(lambda: _exchange_case(500, "boom", b.InvalidCodeError)),
    err_outcome(lambda: _exchange_case(200, {"token_type": "Bearer"}, b.InvalidCodeError)),
    err_outcome(lambda: _exchange_case(200, {"id_token": "tok", "token_type": "mac"}, b.InvalidCodeError)),
])


emit("refresh_token_from", [
    sh.refresh_token_from({"refresh_token": "rt1"}),
    sh.refresh_token_from({}),
    sh.refresh_token_from({}, "prev"),
    sh.refresh_token_from({"refresh_token": 5}, "prev"),
    sh.refresh_token_from({"refresh_token": ""}, "prev"),
])
emit("session_from_claims", [
    err_outcome(lambda: session_dict(sh.session_from_claims(
        "nous", {"sub": "u1", "exp": FIXED_NOW + 100}, access_token="at", refresh_token="rt"))),
    err_outcome(lambda: sh.session_from_claims(
        "nous", {"exp": FIXED_NOW + 100}, access_token="at", refresh_token="rt")),
    err_outcome(lambda: session_dict(sh.session_from_claims(
        "self-hosted", {"sub": "u2", "exp": FIXED_NOW + 50}, access_token="at2", refresh_token="",
        email="a@b.c", display_name="Ann", org_id="org1"))),
])

# ---- classify_jwks_lookup_error ----
emit("classify_jwks", [
    [type(sh.classify_jwks_lookup_error(e)).__name__, str(sh.classify_jwks_lookup_error(e))]
    for e in (jwt.PyJWKClientConnectionError("down"),
              jwt.DecodeError("not a jwt"),
              jwt.PyJWKSetError("no key"),
              jwt.PyJWKClientError("bad shape"),
              jwt.InvalidTokenError("bad token"),
              RuntimeError("weird"))])

# ---- scrypt vectors (hashlib.scrypt vs Kotlin pure scrypt) ----
emit("scrypt_vectors", [
    hashlib.scrypt(b"", salt=b"", n=16, r=1, p=1, dklen=64).hex(),
    hashlib.scrypt(b"password", salt=b"NaCl", n=1024, r=8, p=16, dklen=64).hex(),
    hashlib.scrypt(b"pleaseletmein", salt=b"SodiumChloride", n=16384, r=8, p=1, dklen=64).hex(),
    hashlib.scrypt(b"pw", salt=b"salt1234", n=16384, r=8, p=1, dklen=32).hex(),
])

# Fixed-salt hash: dono taraf wahi salt se banega — string barabar honi chahiye.
_FIXED_SALT = bytes(range(16))
_fixed_dk = hashlib.scrypt(b"pw", salt=_FIXED_SALT, n=16384, r=8, p=1, dklen=32, maxmem=0)
FIXED_HASH = "scrypt$16384$8$1$%s$%s" % (
    base64.b64encode(_FIXED_SALT).decode(), base64.b64encode(_fixed_dk).decode())
emit("hash_password_fixed_salt", FIXED_HASH)
emit("verify_password", [
    basic_mod._verify_password("pw", FIXED_HASH),
    basic_mod._verify_password("no", FIXED_HASH),
    basic_mod._verify_password("pw", "scrypt$16384$8$1$AAAAAAAAAAAAAAAAAAAAAA==$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
    basic_mod._verify_password("pw", "bcrypt$1$2"),
    basic_mod._verify_password("pw", "scrypt$abc$8$1$AAAAAAAAAAAAAAAAAAAAAA==$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
    basic_mod._verify_password("pw", "scrypt$16384$8$1$!!!$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
    basic_mod._verify_password("pw", "short"),
])
_h = basic_mod.hash_password("pw")
_parts = _h.split("$")
emit("hash_password_format", [
    _parts[0], _parts[1], _parts[2], _parts[3],
    len(base64.b64decode(_parts[4])), len(base64.b64decode(_parts[5])),
    basic_mod._verify_password("pw", _h),
])

# ---- Basic: sign/unsign round-trip (fixed secret + fixed now -> byte-identical tokens) ----
SECRET = bytes(range(32))
emit("basic_sign", [
    basic_mod._sign({"sub": "u1", "kind": "access", "exp": FIXED_NOW + 3600}, SECRET),
    basic_mod._sign({"sub": "u1", "kind": "refresh", "exp": FIXED_NOW + 30 * 24 * 3600}, SECRET),
])
_good_tok = basic_mod._sign({"sub": "u1", "kind": "access", "exp": FIXED_NOW + 3600}, SECRET)
_expired_tok = basic_mod._sign({"sub": "u1", "kind": "access", "exp": FIXED_NOW - 10}, SECRET)
_refresh_tok = basic_mod._sign({"sub": "u1", "kind": "refresh", "exp": FIXED_NOW + 3600}, SECRET)
_tampered = _good_tok[:-4] + ("AAAA" if _good_tok[-4:] != "AAAA" else "BBBB")
emit("basic_unsign", [
    basic_mod._unsign(_good_tok, SECRET, "access"),
    basic_mod._unsign(_good_tok, SECRET, "refresh"),
    basic_mod._unsign(_expired_tok, SECRET, "access"),
    basic_mod._unsign(_refresh_tok, SECRET, "access"),
    basic_mod._unsign(_tampered, SECRET, "access"),
    basic_mod._unsign("not-a-token", SECRET, "access"),
    basic_mod._unsign(_good_tok, b"wrong-secret-0123456789abcdef", "access"),
])

# ---- BasicAuthProvider flow (fixed now/secret/hash -> deterministic sessions) ----
_basic = basic_mod.BasicAuthProvider(username="alice", password_hash=FIXED_HASH, secret=SECRET)
emit("basic_login", [
    err_outcome(lambda: session_dict(_basic.complete_password_login(username="alice", password="pw"))),
    err_outcome(lambda: _basic.complete_password_login(username="alice", password="no")),
    err_outcome(lambda: _basic.complete_password_login(username="mallory", password="pw")),
    err_outcome(lambda: _basic.complete_password_login(username="", password="pw")),
])
_sess = _basic.complete_password_login(username="alice", password="pw")
emit("basic_session_flow", [
    err_outcome(lambda: session_dict(_basic.verify_session(access_token=_sess.access_token)) if _basic.verify_session(access_token=_sess.access_token) else None),
    _basic.verify_session(access_token="garbage"),
    err_outcome(lambda: session_dict(_basic.refresh_session(refresh_token=_sess.refresh_token))),
    err_outcome(lambda: _basic.refresh_session(refresh_token="garbage")),
    err_outcome(lambda: _basic.refresh_session(refresh_token="")),
    err_outcome(lambda: _basic.revoke_session(refresh_token="anything")),
])
_short_ttl = basic_mod.BasicAuthProvider(username="alice", password_hash=FIXED_HASH, secret=SECRET, ttl_seconds=10)
_s2 = _short_ttl.complete_password_login(username="alice", password="pw")
emit("basic_ttl_clamp", _s2.expires_at - FIXED_NOW)
emit("basic_ctor_errors", [
    err_outcome(lambda: basic_mod.BasicAuthProvider(username="", password_hash=FIXED_HASH, secret=SECRET)),
    err_outcome(lambda: basic_mod.BasicAuthProvider(username="a", password_hash="", secret=SECRET)),
    err_outcome(lambda: basic_mod.BasicAuthProvider(username="a", password_hash=FIXED_HASH, secret=b"short")),
    err_outcome(lambda: basic_mod.BasicAuthProvider(username="a", password_hash=FIXED_HASH, secret=SECRET).start_login(redirect_uri="https://x/auth/callback")),
])
# _resolve_secret env-or-cfg padhta hai — seedha cases:
import os as _os2
_os2.environ["DA_BASIC_SECRET_B64"] = base64.b64encode(bytes(range(32))).decode()
_os2.environ["DA_BASIC_SECRET_HEX"] = bytes(range(16, 48)).hex()
_os2.environ["DA_BASIC_SECRET_RAW"] = "my raw secret text here!!"
from plugins.dashboard_auth._shared import resolve_env_or_cfg as _rec
emit("resolve_basic_secret", [
    basic_mod._resolve_secret({"secret": _rec("DA_BASIC_SECRET_B64", None)}).hex(),
    basic_mod._resolve_secret({"secret": _rec("DA_BASIC_SECRET_HEX", None)}).hex(),
    basic_mod._resolve_secret({"secret": _rec("DA_BASIC_SECRET_RAW", None)}).hex(),
    len(basic_mod._resolve_secret({"secret": ""})),
])

# ---- Drain: shannon / assess / verify_token ----
STRONG = "K7fQ2xZ9mN4pL8wR3tY6vB1hJ5dG0sA9cE2kM7nP4qR5"
emit("drain_shannon", [
    drain_mod._shannon_bits(""),
    drain_mod._shannon_bits("aaaa"),
    drain_mod._shannon_bits("ab"),
    drain_mod._shannon_bits(STRONG),
])
emit("drain_assess", [
    drain_mod.assess_secret_strength(""),
    drain_mod.assess_secret_strength("short"),
    drain_mod.assess_secret_strength("a" * 50),
    drain_mod.assess_secret_strength("abcdefghij" * 5),
    drain_mod.assess_secret_strength(STRONG),
])
_drain = drain_mod.DrainSecretProvider(secret=STRONG)
emit("drain_verify_token", [
    (_drain.verify_token(token=STRONG).principal, _drain.verify_token(token=STRONG).provider,
     list(_drain.verify_token(token=STRONG).scopes)) if _drain.verify_token(token=STRONG) else None,
    _drain.verify_token(token="wrong"),
    _drain.verify_token(token=""),
    _drain.verify_session(access_token="x"),
    err_outcome(lambda: _drain.refresh_session(refresh_token="x")),
    err_outcome(lambda: drain_mod.DrainSecretProvider(secret="weak")),
])

# ---- Nous: claims + grant (fake token endpoint + fake JWKS) ----
def _nous_claims(**over):
    c = {"sub": "user-1", "aud": "agent:inst1", "iss": "https://portal.nousresearch.com",
         "exp": FIXED_NOW + 3600, "iat": FIXED_NOW - 10,
         "agent_instance_id": "inst1", "oauth_contract_version": 1, "org_id": "org-9"}
    c.update(over)
    return c


_nous = nous_mod.NousDashboardAuthProvider(client_id="agent:inst1", portal_url="https://portal.nousresearch.com")
_nous._jwks_client = FakeJwksClient()
emit("nous_claims_for", [
    err_outcome(lambda: _nous._claims_for(sign_rs256(_nous_claims()))),
    err_outcome(lambda: _nous._claims_for(sign_rs256(_nous_claims(agent_instance_id="other")))),
    err_outcome(lambda: _nous._claims_for(sign_rs256(_nous_claims(oauth_contract_version=2)))),
    err_outcome(lambda: _nous._claims_for(sign_rs256({k: v for k, v in _nous_claims().items() if k != "oauth_contract_version"}))),
    err_outcome(lambda: _nous._claims_for(sign_rs256(_nous_claims(exp=FIXED_NOW - 3600)))),
    err_outcome(lambda: _nous._claims_for(sign_rs256(_nous_claims(aud="agent:other")))),
    err_outcome(lambda: _nous._claims_for("not-a-jwt")),
])
emit("nous_start_login", [
    err_outcome(lambda: _nous.start_login(redirect_uri="https://dash.example.com/auth/callback").redirect_url.split("?")[0]),
    err_outcome(lambda: _nous.start_login(redirect_uri="https://x/other")),
])
emit("nous_ctor", [
    err_outcome(lambda: nous_mod.NousDashboardAuthProvider(client_id="bad-id", portal_url="https://portal.nousresearch.com")),
])
# grant: fake token endpoint access_token (RS256) + rotating refresh token deta hai
_FAKE_AT = sign_rs256(_nous_claims())
FAKE_HTTP["post"] = _fake_post_factory(200, {"access_token": _FAKE_AT, "refresh_token": "rt-new", "token_type": "Bearer"})
_sess_nous = _nous.complete_login(code="c1", state="s1", code_verifier="v1",
                                  redirect_uri="https://dash.example.com/auth/callback")
emit("nous_grant", {k: v for k, v in session_dict(_sess_nous).items() if k not in ("access_token",)})
emit("nous_grant_token_is_jwt", _sess_nous.access_token == _FAKE_AT)
FAKE_HTTP["post"] = _fake_post_factory(200, {"access_token": _FAKE_AT, "token_type": "Bearer"})
_sess_nous2 = _nous.refresh_session(refresh_token="rt-old")
emit("nous_refresh_no_rt_in_payload", _sess_nous2.refresh_token)
_nous_bad = nous_mod.NousDashboardAuthProvider(client_id="agent:inst1", portal_url="https://portal.nousresearch.com")
_nous_bad._jwks_client = FakeJwksClient(mode="connection")
emit("nous_verify_session_jwks_down", [
    err_outcome(lambda: _nous_bad.verify_session(access_token=_FAKE_AT)),
])
_nous_none = nous_mod.NousDashboardAuthProvider(client_id="agent:inst1", portal_url="https://portal.nousresearch.com")
_nous_none._jwks_client = FakeJwksClient()
emit("nous_verify_session", [
    err_outcome(lambda: session_dict(_nous_none.verify_session(access_token=_FAKE_AT))["user_id"] if _nous_none.verify_session(access_token=_FAKE_AT) else None),
    _nous_none.verify_session(access_token=sign_rs256(_nous_claims(exp=FIXED_NOW - 3600))),
])

# ---- Self-hosted: discovery + token_endpoint_auth + session mapping ----
DISCO = {"issuer": "https://idp.example.com", "authorization_endpoint": "https://idp.example.com/oauth/authorize",
         "token_endpoint": "https://idp.example.com/oauth/token",
         "jwks_uri": "https://idp.example.com/.well-known/jwks.json",
         "revocation_endpoint": "https://idp.example.com/oauth/revoke",
         "token_endpoint_auth_methods_supported": ["client_secret_basic", "client_secret_post"]}


def _fake_get_ok(url, kw):
    return _FakeResponse(200, DISCO, url="https://idp.example.com/.well-known/openid-configuration")


FAKE_HTTP["get"] = _fake_get_ok
_sh = self_mod.SelfHostedOIDCProvider(issuer="https://idp.example.com", client_id="cid123")
emit("selfhosted_discovery", [
    err_outcome(lambda: _sh._get_discovery()),
    err_outcome(lambda: _sh.start_login(redirect_uri="https://dash.example.com/auth/callback").redirect_url.split("?")[0]),
    err_outcome(lambda: _sh.start_login(redirect_uri="https://x/other")),
])


def _disco_with(**over):
    d = dict(DISCO)
    d.update(over)
    return d


def _sh_with_disco(disco_doc, final_url="https://idp.example.com/.well-known/openid-configuration"):
    def _get(url, kw):
        return _FakeResponse(200, disco_doc, url=final_url)
    FAKE_HTTP["get"] = _get
    p = self_mod.SelfHostedOIDCProvider(issuer="https://idp.example.com", client_id="cid123")
    return p


emit("selfhosted_discovery_errors", [
    err_outcome(lambda: _sh_with_disco(_disco_with(issuer="https://evil.example.com"))._get_discovery()),
    err_outcome(lambda: _sh_with_disco(_disco_with(token_endpoint=""), )._get_discovery()),
    err_outcome(lambda: _sh_with_disco(DISCO, final_url="https://evil.example.com/.well-known/openid-configuration")._get_discovery()),
    err_outcome(lambda: _sh_with_disco({"issuer": "https://idp.example.com"})._get_discovery()),
])
emit("selfhosted_token_endpoint_auth", [
    _sh._token_endpoint_auth({"token_endpoint_auth_methods_supported": []}),
    self_mod.SelfHostedOIDCProvider(issuer="https://idp.example.com", client_id="cid123",
                                    client_secret="s3cret:with:colons")._token_endpoint_auth(
        {"token_endpoint_auth_methods_supported": ["client_secret_post"]}),
    self_mod.SelfHostedOIDCProvider(issuer="https://idp.example.com", client_id="cid123",
                                    client_secret="s3cret:with:colons")._token_endpoint_auth(
        {"token_endpoint_auth_methods_supported": ["client_secret_basic", "client_secret_post"]}),
    self_mod.SelfHostedOIDCProvider(issuer="https://idp.example.com", client_id="cid123",
                                    client_secret="s3cret:with:colons")._token_endpoint_auth(
        {"token_endpoint_auth_methods_supported": []}),
])
emit("selfhosted_origin", [
    list(self_mod._origin("https://h")),
    list(self_mod._origin("https://h:443")),
    list(self_mod._origin("http://h:80")),
    list(self_mod._origin("https://h:8443")),
])
emit("selfhosted_require_https", [
    err_outcome(lambda: self_mod._require_https_or_loopback("https://idp.example.com", field="issuer")),
    err_outcome(lambda: self_mod._require_https_or_loopback("http://localhost:8080", field="issuer")),
    err_outcome(lambda: self_mod._require_https_or_loopback("http://idp.example.com", field="issuer")),
])
# ID token verify (ES256) + session mapping
_ID_CLAIMS = {"sub": "u9", "aud": "cid123", "iss": "https://idp.example.com",
              "exp": FIXED_NOW + 3600, "iat": FIXED_NOW - 10,
              "email": "ann@example.com", "name": "Ann", "groups": ["team-a", "team-b"]}
_ID_TOKEN = sign_es256(_ID_CLAIMS)
FAKE_HTTP["get"] = _fake_get_ok
_sh2 = self_mod.SelfHostedOIDCProvider(issuer="https://idp.example.com", client_id="cid123")
_sh2._get_discovery()  # pehle discovery cache karo — fresh fetch _jwks_client=None kar deta hai
_sh2._jwks_client = FakeJwksClient()
emit("selfhosted_verify_id_token", [
    err_outcome(lambda: _sh2._verify_id_token(_ID_TOKEN)),
    err_outcome(lambda: _sh2._verify_id_token(sign_rs256(_ID_CLAIMS))),
])
emit("selfhosted_session", [
    err_outcome(lambda: {k: v for k, v in session_dict(_sh2._session(_ID_TOKEN, "rt1", _ID_CLAIMS)).items() if k != "access_token"}),
    err_outcome(lambda: {k: v for k, v in session_dict(_sh2._session(
        _ID_TOKEN, "rt1", {"sub": "u10", "exp": FIXED_NOW + 10, "preferred_username": "bob"})).items() if k != "access_token"}),
    err_outcome(lambda: {k: v for k, v in session_dict(_sh2._session(
        _ID_TOKEN, "rt1", {"sub": "u11", "exp": FIXED_NOW + 10, "email": "c@d.e", "org_id": "o7"})).items() if k != "access_token"}),
])
# grant: fake token endpoint id_token deta hai
FAKE_HTTP["post"] = _fake_post_factory(200, {"id_token": _ID_TOKEN, "refresh_token": "rt9", "token_type": "Bearer"})
_gsess = _sh2.complete_login(code="c9", state="s9", code_verifier="v9",
                             redirect_uri="https://dash.example.com/auth/callback")
emit("selfhosted_grant", {k: v for k, v in session_dict(_gsess).items() if k != "access_token"})
FAKE_HTTP["post"] = _fake_post_factory(200, {"id_token": _ID_TOKEN, "token_type": "Bearer"})
_gsess2 = _sh2.refresh_session(refresh_token="rt-prev")
emit("selfhosted_refresh_keeps_prev_rt", _gsess2.refresh_token)

# ---- verify_jwt direct (fake JWKS client, saare branches) ----
def _verify_case(token, algs, aud, iss, mode="ok", leeway=60.0):
    return err_outcome(lambda: sh.verify_jwt(
        token, FakeJwksClient(mode=mode), algorithms=algs, audience=aud, issuer=iss,
        label="access token", leeway=leeway))


_GOOD = {"sub": "u1", "aud": "agent:inst1", "iss": "https://portal.nousresearch.com",
         "exp": FIXED_NOW + 3600, "iat": FIXED_NOW - 10}
emit("verify_jwt", [
    _verify_case(sign_rs256(_GOOD), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(dict(_GOOD, exp=FIXED_NOW - 30)), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(dict(_GOOD, exp=FIXED_NOW - 3600)), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(dict(_GOOD, nbf=FIXED_NOW + 3600)), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(dict(_GOOD, iat=FIXED_NOW + 3600)), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(dict(_GOOD, aud="agent:other")), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(dict(_GOOD, iss="https://other.example.com")), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256({k: v for k, v in _GOOD.items() if k != "sub"}), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(dict(_GOOD, exp=FIXED_NOW + 3600), ), ["ES256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_es256(_GOOD), ["RS256", "ES256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case("not-a-jwt", ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(_GOOD, kid="unknown-kid"), ["RS256"], "agent:inst1", "https://portal.nousresearch.com"),
    _verify_case(sign_rs256(_GOOD), ["RS256"], "agent:inst1", "https://portal.nousresearch.com", mode="connection"),
    _verify_case(sign_rs256(_GOOD), ["RS256"], "agent:inst1", "https://portal.nousresearch.com", mode="client_error"),
    _verify_case(sign_rs256(_GOOD), ["RS256"], "agent:inst1", "https://portal.nousresearch.com", mode="other"),
])
# tampered payload (signature fail)
_parts_t = sign_rs256(_GOOD).split(".")
_tampered_payload = _parts_t[0] + "." + b64u(json.dumps(
    dict(_GOOD, sub="mallory")).encode()) + "." + _parts_t[2]
emit("verify_jwt_tampered", _verify_case(_tampered_payload, ["RS256"], "agent:inst1", "https://portal.nousresearch.com"))

# ---- protocol compliance (good path) ----
emit("protocol_compliance", [
    err_outcome(lambda: b.assert_protocol_compliance(_basic.__class__)),
    err_outcome(lambda: b.assert_protocol_compliance(_drain.__class__)),
    err_outcome(lambda: b.assert_protocol_compliance(_nous.__class__)),
])

time.time = _orig_time
