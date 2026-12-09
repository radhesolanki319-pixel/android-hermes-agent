package mcpCatalogTest

import com.hermes.agent.mcp.McpAuthSpec
import com.hermes.agent.mcp.McpCatalog
import com.hermes.agent.mcp.McpCatalogEntry
import com.hermes.agent.mcp.McpCatalogError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** JSON writer — sorted keys, Python json.dumps(sort_keys=True) jaisa. */
fun toJson(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Number -> {
        if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()
    }
    is String -> "\"" + jsonEscape(v) + "\""
    is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
        .joinToString(",") { (k, vv) -> "\"${jsonEscape(k.toString())}\":${toJson(vv)}" } + "}"
    is List<*> -> "[" + v.joinToString(",") { toJson(it) } + "]"
    else -> "\"" + jsonEscape(v.toString()) + "\""
}

fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '' -> sb.append("\\f")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

fun case(tag: String, value: Any?) {
    println("CASE|$tag|${toJson(value)}")
}

fun ktCheck(name: String, ok: Boolean) {
    println("kt_$name|${if (ok) "PASS" else "FAIL"}")
}

/** Oracle ke canon_entry jaisa canonical JSON (wahi field layout). */
fun canonEntry(e: McpCatalogEntry): Map<String, Any?> {
    val t = e.transport
    val a = e.auth
    return mapOf(
        "name" to e.name,
        "description" to e.description,
        "source" to e.source,
        "transport" to mapOf(
            "type" to t.type, "command" to t.command, "args" to t.args,
            "url" to t.url, "version" to t.version, "env" to t.env,
        ),
        "auth" to mapOf(
            "type" to a.type,
            "env" to a.env.map {
                mapOf(
                    "name" to it.name, "prompt" to it.prompt,
                    "required" to it.required, "secret" to it.secret,
                    "default" to it.default,
                )
            },
            "provider" to a.provider, "scopes" to a.scopes,
            "env_var" to a.envVar, "oauth" to a.oauth?.toMap().orEmpty(),
        ),
        "connector_slug" to e.connectorSlug,
        "tools" to mapOf(
            "default_enabled" to e.tools.defaultEnabled,
            "default_excluded" to e.tools.defaultExcluded,
        ),
        "install" to e.install?.let {
            mapOf(
                "type" to it.type, "url" to it.url, "ref" to it.ref,
                "bootstrap" to it.bootstrap,
            )
        },
        "post_install" to e.postInstall,
        "suggest" to e.suggest?.let {
            mapOf(
                "keywords" to it.keywords, "hosts" to it.hosts,
                "applications" to it.applications, "examples" to it.examples,
                "requires_app" to it.requiresApp,
            )
        },
    )
}

fun JsonElement.toAny(): Any? = when (this) {
    is JsonObject -> entries.associate { (k, v) -> k to v.toAny() }
    is JsonArray -> map { it.toAny() }
    is JsonPrimitive -> {
        if (this is JsonNull) null
        else if (isString) content
        else when (content) {
            "true" -> true
            "false" -> false
            else -> content.toLongOrNull() ?: content.toDoubleOrNull() ?: content
        }
    }
    else -> null
}

fun main(args: Array<String>) {
    val entries = McpCatalog.entries
    for (e in entries) {
        case("entry:${e.name}", canonEntry(e))
        case("servercfg:${e.name}", McpCatalog.buildServerConfig(e, null))
        case("installcfg:${e.name}", McpCatalog.installConfig(e, null))
    }

    for (q in listOf("notion", "PAYMENTS", "stripe", "xyz-no-match", "", "mcp")) {
        case("search:$q", McpCatalog.search(q).map { it.name })
    }
    for (h in listOf("notion.so", "mail.notion.so", "NOTION.SO", "notion.so.evil.com",
        "dashboard.stripe.com", "stripe.com", "x.ai", "")) {
        case("suggest_host:$h", McpCatalog.suggestForHost(h).map { it.name })
    }
    for (t in listOf("I use Notion daily", "notions are many", "pay with Stripe now",
        "stripefish", "LINEAR and jira", "")) {
        case("suggest_text:$t", McpCatalog.suggestForText(t).map { it.name })
    }
    for (name in listOf("notion", "my-server", "n8n-official", "a--b")) {
        case("envkey:$name", McpCatalog.envKeyForServer(name))
    }
    val expands = listOf(
        "x/\${INSTALL_DIR}/y" to "/tmp/inst",
        "plain" to null,
        "\${INSTALL_DIR}" to null,
    )
    for ((i, pair) in expands.withIndex()) {
        val (value, dir) = pair
        try {
            case("expand:$i", mapOf("ok" to true, "value" to McpCatalog.expandInstallDir(value, dir)))
        } catch (e: McpCatalogError) {
            case("expand:$i", mapOf("ok" to false, "error" to (e.message ?: "")))
        }
    }
    val tree: Map<String, Any?> = mapOf(
        "a" to "\${FOO}/x",
        "b" to listOf("\${FOO}", 1),
        "c" to mapOf("d" to "pre \${FOO} post"),
    )
    case("inline", McpCatalog.inlineNonSecretValue(tree, "FOO", "bar"))

    // ── synthetic manifests (oracle.py ne synthetic.json likha) ──
    val synthFile = File(if (args.isNotEmpty()) args[0] else "synthetic.json")
    if (synthFile.exists()) {
        val parsed = Json.parseToJsonElement(synthFile.readText())
        val items = (parsed as JsonArray).map { it.toAny() as Map<String, Any?> }
        for (item in items) {
            val sid = item["id"] as String
            @Suppress("UNCHECKED_CAST")
            val manifest = item["manifest"] as Map<String, Any?>
            try {
                val entry = McpCatalog.validateManifest(manifest)
                case("validate:$sid", mapOf("ok" to true, "entry" to canonEntry(entry)))
                val dir = if (entry.install != null) "/tmp/inst" else null
                case("servercfg-synth:$sid", McpCatalog.buildServerConfig(entry, dir))
                if (entry.install == null) {
                    case("installcfg-synth:$sid", McpCatalog.installConfig(entry, null))
                }
            } catch (e: McpCatalogError) {
                case("validate:$sid", mapOf("ok" to false, "error" to (e.message ?: "")))
            }
        }
    }

    // ── Kotlin-only checks ──
    ktCheck("count_65", entries.size == 65)
    ktCheck("sorted_by_name", entries.map { it.name } == entries.map { it.name }.sorted())
    ktCheck("names_unique", entries.map { it.name }.toSet().size == entries.size)
    ktCheck("all_http_with_url", entries.all { it.transport.type == "http" && !it.transport.url.isNullOrEmpty() })
    ktCheck("all_desc_nonempty", entries.all { it.description.isNotBlank() })
    ktCheck("all_auth_known", entries.all { it.auth.type == "oauth" || it.auth.type == "none" })
    ktCheck("official_prefix", McpCatalog.getEntry("official/notion")?.name == "notion")
    ktCheck("keywords_lowercase", entries.all { e ->
        (e.suggest?.keywords ?: emptyList()).all { it == it.lowercase() } &&
            (e.suggest?.hosts ?: emptyList()).all { it == it.lowercase() }
    })
    val attio = McpCatalog.getEntry("attio")!!
    ktCheck(
        "tool_filter_priority",
        McpCatalog.installConfig(attio, null, priorInclude = listOf("x"))["tools"] == mapOf("include" to listOf("x")) &&
            McpCatalog.installConfig(attio, null, priorExclude = listOf("y"))["tools"] == mapOf("exclude" to listOf("y")) &&
            McpCatalog.installConfig(attio, null)["tools"] == mapOf("exclude" to listOf("whoami", "query-particle-sql")),
    )
    ktCheck(
        "no_install_blocks",
        entries.all { it.install == null },
    )
}
