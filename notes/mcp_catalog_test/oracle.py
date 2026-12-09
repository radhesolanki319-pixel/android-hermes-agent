#!/usr/bin/env python3
"""MCP catalog oracle — asal Python (hermes_cli/mcp_catalog.py) vs Kotlin.

CASE lines: `CASE|<tag>|<json>` — compare.py structural compare karta hai.
- entry:<name>: REAL _parse_manifest ka canonical JSON (65 manifests).
- servercfg:<name>: REAL _build_server_config(entry, install_dir=None).
- installcfg:<name>: REAL card_install_config(entry) (koi install block
  nahi hai 65 me, isliye git nahi chalta; HERMES_HOME temp dir hai).
- validate:<id>: synthetic manifest par _parse_manifest — ok true/false
  (+ ok hone par entry JSON). Kotlin taraf validateManifest() wahi karega.
- search/suggest_*: REFERENCE implementations (asal me matching desktop
  client me hai; niyam manifest docstring se hai: case-insensitive
  whole-word keyword / host-suffix).
- envkey/expand/inline: REAL helpers (_env_key_for_server,
  _expand_install_dir, _inline_non_secret_value).
"""
import json
import os
import re
import sys
import tempfile
from pathlib import Path

REPO = Path("/home/hatch/workspace/own-app-lab/sources/hermes/repo")
sys.path.insert(0, str(REPO))

TMP_HOME = tempfile.mkdtemp(prefix="hermes-mcp-oracle-")
os.environ["HERMES_HOME"] = TMP_HOME

import hermes_cli.mcp_catalog as mc  # noqa: E402
import hermes_cli.mcp_config as mcfg  # noqa: E402


def canon_entry(e):
    t, a = e.transport, e.auth
    return {
        "name": e.name,
        "description": e.description,
        "source": e.source,
        "transport": {
            "type": t.type, "command": t.command, "args": list(t.args),
            "url": t.url, "version": t.version, "env": dict(t.env),
        },
        "auth": {
            "type": a.type,
            "env": [{"name": s.name, "prompt": s.prompt, "required": s.required,
                     "secret": s.secret, "default": s.default} for s in a.env],
            "provider": a.provider, "scopes": list(a.scopes),
            "env_var": a.env_var, "oauth": dict(a.oauth),
        },
        "connector_slug": e.connector_slug,
        "tools": {"default_enabled": e.tools.default_enabled,
                  "default_excluded": e.tools.default_excluded},
        "install": ({"type": e.install.type, "url": e.install.url,
                     "ref": e.install.ref, "bootstrap": list(e.install.bootstrap)}
                    if e.install else None),
        "post_install": e.post_install,
        "suggest": ({"keywords": list(e.suggest.keywords), "hosts": list(e.suggest.hosts),
                     "applications": list(e.suggest.applications),
                     "examples": list(e.suggest.examples),
                     "requires_app": e.suggest.requires_app}
                    if e.suggest else None),
    }


def case(tag, value):
    print(f"CASE|{tag}|{json.dumps(value, ensure_ascii=False, sort_keys=True)}")


def main():
    entries = mc.list_catalog()
    entries.sort(key=lambda e: e.name)
    for e in entries:
        case(f"entry:{e.name}", canon_entry(e))
        case(f"servercfg:{e.name}", mc._build_server_config(e, None))
        case(f"installcfg:{e.name}", mc.card_install_config(e))

    # ── search / suggest reference (niyams manifest docstring se) ──
    def search(q):
        q = q.strip().lower()
        if not q:
            return [e.name for e in entries]
        return [e.name for e in entries
                if q in e.name.lower() or q in e.description.lower()
                or (e.suggest and any(q in k for k in e.suggest.keywords))]

    def suggest_host(host):
        h = host.strip().lower().lstrip(".")
        if not h:
            return []
        return [e.name for e in entries if e.suggest and any(
            h == s or h.endswith("." + s) for s in e.suggest.hosts)]

    def suggest_text(text):
        out = []
        for e in entries:
            if not e.suggest:
                continue
            for kw in e.suggest.keywords:
                if re.search(r"(?<!\w)" + re.escape(kw) + r"(?!\w)", text.lower()):
                    out.append(e.name)
                    break
        return out

    for q in ["notion", "PAYMENTS", "stripe", "xyz-no-match", "", "mcp"]:
        case(f"search:{q}", search(q))
    for h in ["notion.so", "mail.notion.so", "NOTION.SO", "notion.so.evil.com",
              "dashboard.stripe.com", "stripe.com", "x.ai", ""]:
        case(f"suggest_host:{h}", suggest_host(h))
    for t in ["I use Notion daily", "notions are many", "pay with Stripe now",
              "stripefish", "LINEAR and jira", ""]:
        case(f"suggest_text:{t}", suggest_text(t))

    # ── chhote helpers ──
    for name in ["notion", "my-server", "n8n-official", "a--b"]:
        case(f"envkey:{name}", mcfg._env_key_for_server(name))
    for i, (value, d) in enumerate([("x/${INSTALL_DIR}/y", "/tmp/inst"),
                     ("plain", None), ("${INSTALL_DIR}", None)]):
        try:
            case(f"expand:{i}", {"ok": True, "value": mc._expand_install_dir(value, Path(d) if d else None)})
        except mc.CatalogError as exc:
            case(f"expand:{i}", {"ok": False, "error": str(exc)})
    tree = {"a": "${FOO}/x", "b": ["${FOO}", 1], "c": {"d": "pre ${FOO} post"}}
    case("inline", mc._inline_non_secret_value(tree, "FOO", "bar"))

    # ── synthetic manifests (validate + build) ──
    base = {
        "manifest_version": 1, "name": "synth", "description": "Synthetic entry",
        "source": "https://example.com",
        "transport": {"type": "http", "url": "https://mcp.example.com/mcp"},
        "auth": {"type": "none"}, "post_install": "",
    }

    def synth(**over):
        import copy
        d = copy.deepcopy(base)
        for k, v in over.items():
            if v is None:
                d.pop(k, None)
            else:
                d[k] = v
        return d

    synthetics = [
        ("stdio-ok", synth(transport={"type": "stdio", "command": "npx", "args": ["-y", "x"],
                                     "env": {"NO_TELEMETRY": "1"}},
                           install={"type": "git", "url": "https://github.com/x/y",
                                    "ref": "abc1234", "bootstrap": ["npm ci"]})),
        ("apikey-ok", synth(name="apikey-srv", auth={
            "type": "api_key",
            "env": [{"name": "MCP_APIKEY_SRV_API_KEY", "prompt": "Key", "secret": True}]})),
        ("apikey-badkey", synth(name="apikey-srv", auth={
            "type": "api_key",
            "env": [{"name": "WRONG_KEY", "prompt": "Key"}]})),
        ("tools-enabled-ok", synth(tools={"default_enabled": ["a", "b"]})),
        ("tools-both-bad", synth(tools={"default_enabled": ["a"], "default_excluded": ["b"]})),
        ("suggest-apps-ok", synth(suggest={"applications": ["Notion"], "examples": ["Find a page"],
                                           "requires_app": True})),
        ("suggest-empty-bad", synth(suggest={})),
        ("suggest-badlabel", synth(suggest={"applications": ["bad/label"]})),
        ("oauth-undeclared-bad", synth(auth={
            "type": "oauth",
            "oauth": {"client_id": "${MISSING_VAR}"}})),
        ("oauth-ok", synth(auth={
            "type": "oauth",
            "env": [{"name": "X_CLIENT_ID", "prompt": "id", "secret": False}],
            "oauth": {"client_id": "${X_CLIENT_ID}", "redirect_port": 1234}})),
        ("slug-bad", synth(connector_slug="Bad Slug!")),
        ("slug-ok", synth(connector_slug="my-connector_1")),
        ("version-bad", synth(manifest_version=2)),
        ("name-bad", synth(name="bad name!")),
        ("nodesc-bad", synth(description="   ")),
        ("transport-bad", synth(transport={"type": "grpc"})),
        ("http-nourl-bad", synth(transport={"type": "http"})),
        ("stdio-nocmd-bad", synth(transport={"type": "stdio"})),
        ("install-badtype", synth(install={"type": "zip", "url": "u", "ref": "r"})),
        ("auth-badtype", synth(auth={"type": "token"})),
    ]
    out_synthetics = []
    for sid, manifest in synthetics:
        try:
            entry = mc._parse_manifest(_write_tmp(sid, manifest))
            case(f"validate:{sid}", {"ok": True, "entry": canon_entry(entry)})
            case(f"servercfg-synth:{sid}", mc._build_server_config(entry, Path("/tmp/inst") if entry.install else None))
            # install block wala: card_install_config git clone chalata — yaha skip (dono taraf).
            if entry.install is None:
                case(f"installcfg-synth:{sid}", mc.card_install_config(entry))
            out_synthetics.append((sid, manifest, True))
        except mc.CatalogError as exc:
            # Path prefix (`/tmp/...yaml: `) hatao — Kotlin message me path nahi hota.
            err = re.sub(r"^[^:]+: ", "", str(exc), count=1)
            case(f"validate:{sid}", {"ok": False, "error": err})
            out_synthetics.append((sid, manifest, False))
        except Exception as exc:  # noqa: BLE001 — oracle ko kabhi crash nahi karna
            case(f"validate:{sid}", {"ok": False, "error": f"EXC {type(exc).__name__}: {exc}"})
            out_synthetics.append((sid, manifest, False))

    # Kotlin ke liye synthetic manifests likho (validateManifest khilayega).
    Path("synthetic.json").write_text(
        json.dumps([{"id": sid, "manifest": m} for sid, m, _ in out_synthetics],
                   ensure_ascii=False), encoding="utf-8")


_TMP = Path(tempfile.mkdtemp(prefix="mcp-manifest-"))


def _write_tmp(sid, manifest):
    import yaml
    p = _TMP / f"{sid}.yaml"
    p.write_text(yaml.safe_dump(manifest, allow_unicode=True, sort_keys=False),
                 encoding="utf-8")
    return p


if __name__ == "__main__":
    main()
