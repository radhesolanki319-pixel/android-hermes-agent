#!/usr/bin/env python3
r"""Generate McpCatalogData.kt from optional-mcps/<name>/manifest.yaml (asal Hermes repo).

Run from notes/mcp_catalog_test/:
    python3 gen_data.py

Reads every manifest with the REAL parser in hermes_cli/mcp_catalog.py
(_parse_manifest) so the generated Kotlin data is exactly what Hermes
itself accepts — a manifest the Python loader rejects never lands in
the Kotlin catalog. Emits Kotlin data literals (strings via json.dumps
+ `$` -> `\$` so Kotlin string templates never fire).

Output: ../../app-src/app/src/main/java/com/hermes/agent/mcp/McpCatalogData.kt
"""
import json
import sys
from pathlib import Path

REPO = Path("/home/hatch/workspace/own-app-lab/sources/hermes/repo")
sys.path.insert(0, str(REPO))
sys.path.insert(0, str(REPO / "hermes_cli"))

# mcp_catalog imports hermes_cli.config etc. at module level; those import
# fine from the repo root, but _parse_manifest only needs hermes_yaml.
# Import the module the same way the repo does (package hermes_cli).
import importlib.util

spec = importlib.util.spec_from_file_location(
    "mcp_catalog_real", REPO / "hermes_cli" / "mcp_catalog.py")
# The module does `from hermes_cli.config import ...` etc. — load it as a
# package member instead so relative package imports work.
import hermes_cli.mcp_catalog as mc  # noqa: E402


def kstr(s):
    """Kotlin double-quoted string literal from a Python str."""
    if s is None:
        return "null"
    return json.dumps(s, ensure_ascii=False).replace("$", "\\$")


def kstr_list(items):
    return "listOf(" + ", ".join(kstr(x) for x in items) + ")"


def kstr_list_nullable(items):
    if items is None:
        return "null"
    return kstr_list(items)


def kstr_map_str_str(d):
    if not d:
        return "emptyMap()"
    return "mapOf(" + ", ".join(f"{kstr(k)} to {kstr(v)}" for k, v in d.items()) + ")"


def entry_literal(e):
    t = e.transport
    a = e.auth
    tools = e.tools
    sg = e.suggest
    lines = []
    lines.append(f"        name = {kstr(e.name)},")
    lines.append(f"        description = {kstr(e.description)},")
    lines.append(f"        source = {kstr(e.source)},")
    lines.append(
        "        transport = McpTransportSpec("
        f"type = {kstr(t.type)}, "
        f"command = {kstr(t.command)}, "
        f"args = {kstr_list(t.args)}, "
        f"url = {kstr(t.url)}, "
        f"version = {kstr(t.version)}, "
        f"env = {kstr_map_str_str(t.env)}),"
    )
    oauth = a.oauth or {}
    oauth_lit = (
        "McpOAuthSpec("
        f"clientId = {kstr(oauth.get('client_id'))}, "
        f"clientSecret = {kstr(oauth.get('client_secret'))}, "
        f"redirectHost = {kstr(oauth.get('redirect_host'))}, "
        f"redirectPort = {oauth.get('redirect_port') if isinstance(oauth.get('redirect_port'), int) else 'null'}, "
        f"scope = {kstr(oauth.get('scope'))})"
        if oauth else "null"
    )
    env_lit = "listOf(" + ", ".join(
        f"McpEnvVarSpec(name = {kstr(s.name)}, prompt = {kstr(s.prompt)}, "
        f"required = {'true' if s.required else 'false'}, "
        f"secret = {'true' if s.secret else 'false'}, default = {kstr(s.default)})"
        for s in a.env) + ")"
    lines.append(
        "        auth = McpAuthSpec("
        f"type = {kstr(a.type)}, env = {env_lit}, "
        f"provider = {kstr(a.provider)}, scopes = {kstr_list(a.scopes)}, "
        f"envVar = {kstr(a.env_var)}, oauth = {oauth_lit}),"
    )
    lines.append(f"        connectorSlug = {kstr(e.connector_slug)},")
    lines.append(
        "        tools = McpToolsSpec("
        f"defaultEnabled = {kstr_list_nullable(tools.default_enabled)}, "
        f"defaultExcluded = {kstr_list_nullable(tools.default_excluded)}),"
    )
    if e.install is None:
        lines.append("        install = null,")
    else:
        ins = e.install
        lines.append(
            "        install = McpInstallSpec("
            f"type = {kstr(ins.type)}, url = {kstr(ins.url)}, ref = {kstr(ins.ref)}, "
            f"bootstrap = {kstr_list(ins.bootstrap)}),"
        )
    lines.append(f"        postInstall = {kstr(e.post_install)},")
    if sg is None:
        lines.append("        suggest = null,")
    else:
        lines.append(
            "        suggest = McpSuggestSpec("
            f"keywords = {kstr_list(sg.keywords)}, hosts = {kstr_list(sg.hosts)}, "
            f"applications = {kstr_list(sg.applications)}, examples = {kstr_list(sg.examples)}, "
            f"requiresApp = {'true' if sg.requires_app else 'false'}),"
        )
    return "    McpCatalogEntry(\n" + "\n".join(lines) + "\n    ),"


def main():
    entries = mc.list_catalog()
    entries.sort(key=lambda e: e.name)
    diags = mc.catalog_diagnostics()
    out = []
    out.append("package com.hermes.agent.mcp")
    out.append("")
    out.append("/**")
    out.append(" * Nous-approved MCP catalog — `optional-mcps/<name>/manifest.yaml` se bana hua data.")
    out.append(" *")
    out.append(" * Asal Hermes me `hermes_cli/mcp_catalog.py::list_catalog()` manifests ko")
    out.append(" * parse karke yahi entries deta hai; Android par YAML parser nahi hai,")
    out.append(" * isliye data yaha Kotlin literals me baked hai. Dobara banane ke liye")
    out.append(" * `notes/mcp_catalog_test/gen_data.py` chalao — wohi REAL Python parser")
    out.append(" * (`_parse_manifest`) manifests ko padhta hai, isliye galat manifest")
    out.append(" * yaha kabhi nahi aata. Ginati: " + str(len(entries)) + " entries.")
    if diags:
        out.append(" * Diagnostics (chhooti hui manifests): " + str(diags))
    out.append(" *")
    out.append(" * NOTE: asal line '67 taiyaar servers' kehti thi — asal repo me sirf")
    out.append(" * " + str(len(entries)) + " manifest.yaml hain; ginati wahi hai jo files hain.")
    out.append(" */")
    out.append("internal val MCP_CATALOG_ENTRIES: List<McpCatalogEntry> = listOf(")
    for e in entries:
        out.append(entry_literal(e))
    out.append(")")
    out.append("")
    target = Path(__file__).resolve().parent.parent.parent / "app-src" / "app" / "src" / "main" / "java" / "com" / "hermes" / "agent" / "mcp" / "McpCatalogData.kt"
    target.write_text("\n".join(out), encoding="utf-8")
    print(f"Wrote {target} ({len(entries)} entries)")
    if diags:
        print("diagnostics:", diags)


if __name__ == "__main__":
    main()
