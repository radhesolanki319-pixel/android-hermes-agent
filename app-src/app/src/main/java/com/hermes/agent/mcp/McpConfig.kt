package com.hermes.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * MCP server config — `config.yaml` ka `mcp_servers.<name>` block.
 *
 * Asal: `tools/mcp_tool_config.py` (`_load_mcp_config`,
 * `_interpolate_env_vars`, `_build_safe_env`, `_resolve_stdio_command`,
 * `_require_rendered_remote`, `_warn_hidden_whitespace`) +
 * `tools/mcp_tool_common.py` (`mcp_server_enabled`, `_parse_boolish`,
 * `_resolve_tool_timeout`, `_get_lifecycle_seconds`) +
 * `tools/mcp_tool_schema.py` (`_normalize_name_filter`,
 * `matches_name_filter`) + `tools/mcp_tool_registration.py`
 * (`_normalize_server_trust`, `_make_tool_filter`).
 *
 * Config tree se `JsonObject` milta hai (native `ConfigTree`); yeh file
 * use [McpServerConfig] me badalti hai. Raaz (tokens/keys) kabhi yaha
 * nahi likhe jate — sirf `${VAR}` placeholder; asal value Keystore /
 * secret scope se aati hai.
 */

/** Per-server tool-call timeout — asal default 300s. */
const val DEFAULT_TOOL_TIMEOUT_SECONDS: Double = 300.0

/** Pehle connect ka timeout — asal 60s. */
const val DEFAULT_CONNECT_TIMEOUT_SECONDS: Double = 60.0

/** Keepalive default — asal 180s, floor 5s. */
const val DEFAULT_KEEPALIVE_INTERVAL_SECONDS: Double = 180.0
const val MIN_KEEPALIVE_INTERVAL_SECONDS: Double = 5.0

/** Transport ka roop — `url` ho toh HTTP, `command` ho toh stdio. */
enum class McpTransportKind { HTTP, STDIO }

/** Auth ka roop — asal `config.get("auth")` lowercase. */
enum class McpAuthKind { NONE, OAUTH, API_KEY, OTHER }

fun parseAuthKind(raw: String?): McpAuthKind = when (raw?.trim()?.lowercase()) {
    null, "", "none" -> McpAuthKind.NONE
    "oauth" -> McpAuthKind.OAUTH
    "api_key", "apikey", "api-key" -> McpAuthKind.API_KEY
    else -> McpAuthKind.OTHER
}

/** Trust tier — asal `_normalize_server_trust`: None → full, galat → untrusted. */
enum class McpTrust { FULL, UNTRUSTED }

fun normalizeTrust(raw: Any?): McpTrust {
    if (raw == null) return McpTrust.FULL
    return when (raw.toString().trim().lowercase()) {
        "full" -> McpTrust.FULL
        "untrusted" -> McpTrust.UNTRUSTED
        else -> McpTrust.UNTRUSTED
    }
}

/** `mcp_servers.<name>` ka poora block. */
data class McpServerConfig(
    val name: String,
    /** `url` — ho toh HTTP transport. */
    val url: String? = null,
    /** `command` — stdio transport (Android par unavailable — neeche dekho). */
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val cwd: String? = null,
    val headers: Map<String, String> = emptyMap(),
    /** `transport: sse` — legacy SSE; na ho toh Streamable HTTP. */
    val transport: String? = null,
    val auth: McpAuthKind = McpAuthKind.NONE,
    /** OAuth block — catalog ke [McpOAuthSpec] jaisa (reuse). */
    val oauth: McpOAuthSpec? = null,
    val enabled: Boolean = true,
    val trust: McpTrust = McpTrust.FULL,
    /** `tools.include` / `tools.exclude` — exact naam ya fnmatch glob. */
    val toolsInclude: Set<String>? = null,
    val toolsExclude: Set<String> = emptySet(),
    /** `tools.resources` / `tools.prompts` — utility tools on/off (default on). */
    val toolsResources: Boolean = true,
    val toolsPrompts: Boolean = true,
    val timeout: Double = DEFAULT_TOOL_TIMEOUT_SECONDS,
    val connectTimeout: Double = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    val keepaliveInterval: Double? = null,
    val idleTimeoutSeconds: Double? = null,
    val maxLifetimeSeconds: Double? = null,
    val protocol: McpProtocolMode = McpProtocolMode.AUTO,
    val sslVerify: Boolean = true,
    val clientCert: String? = null,
    val clientKey: String? = null,
    val strictRedirectHeaders: Boolean = false,
    val skipPreflight: Boolean = false,
    /** `lazy: true` — schema cache se register, pehle call par connect. */
    val lazy: Boolean = false,
    /** Sampling / elicitation config (asal `sampling:` / `elicitation:`). */
    val sampling: JsonObject? = null,
    val elicitation: JsonObject? = null,
) {
    val kind: McpTransportKind get() = if (url != null) McpTransportKind.HTTP else McpTransportKind.STDIO
    val isSse: Boolean get() = transport?.trim()?.lowercase() == "sse"
    val isHttp: Boolean get() = kind == McpTransportKind.HTTP

    /**
     * Tool filter — asal `_make_tool_filter`: include whitelist jeetta
     * hai (`[]` = kuch nahi); warna exclude blacklist; kuch nahi toh sab.
     */
    fun allowsTool(toolName: String): Boolean {
        if (toolsInclude != null) return matchesNameFilter(toolName, toolsInclude)
        if (toolsExclude.isNotEmpty()) return !matchesNameFilter(toolName, toolsExclude)
        return true
    }
}

private val mcpConfigJson = Json { ignoreUnknownKeys = true }

private fun JsonObject.optString(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull

private fun JsonObject.optBool(key: String, default: Boolean): Boolean {
    val v = this[key]?.jsonPrimitive?.contentOrNull ?: return default
    return parseBoolish(v, default)
}

private fun JsonObject.optDouble(key: String): Double? =
    this[key]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()

private fun JsonObject.optStringList(key: String): List<String>? {
    val arr = this[key] as? JsonArray ?: return null
    return arr.mapNotNull { it.jsonPrimitive.contentOrNull }
}

private fun JsonObject.optStringMap(key: String): Map<String, String> {
    val obj = this[key] as? JsonObject ?: return emptyMap()
    return obj.entries.mapNotNull { (k, v) ->
        v.jsonPrimitive.contentOrNull?.let { k to it }
    }.toMap()
}

/** `config.yaml` ke `mcp_servers.<name>` block se config banao. */
fun parseMcpServerConfig(name: String, raw: JsonObject): McpServerConfig {
    val toolsObj = raw["tools"] as? JsonObject
    val lifecycleObj = raw["lifecycle"] as? JsonObject
    val oauthObj = raw["oauth"] as? JsonObject
    val oauth = oauthObj?.let {
        McpOAuthSpec(
            clientId = it.optString("client_id"),
            clientSecret = it.optString("client_secret"),
            redirectHost = it.optString("redirect_host"),
            redirectPort = it.optString("redirect_port")?.toIntOrNull(),
            scope = it.optString("scope"),
        )
    }
    val includeRaw = toolsObj?.get("include")
    val include: Set<String>? = when (includeRaw) {
        null -> null
        is JsonArray -> includeRaw.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
        else -> includeRaw.jsonPrimitive.contentOrNull?.let { setOf(it) }
    }
    val exclude: Set<String> = when (val e = toolsObj?.get("exclude")) {
        null -> emptySet()
        is JsonArray -> e.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
        else -> e.jsonPrimitive.contentOrNull?.let { setOf(it) } ?: emptySet()
    }
    fun lifecycleSeconds(key: String): Double? {
        val direct = raw.optDouble(key)
        if (direct != null) return direct.takeIf { it > 0 }
        val nested = lifecycleObj?.optDouble(key)
        return nested?.takeIf { it > 0 }
    }
    return McpServerConfig(
        name = name,
        url = raw.optString("url"),
        command = raw.optString("command"),
        args = raw.optStringList("args") ?: emptyList(),
        env = raw.optStringMap("env"),
        cwd = raw.optString("cwd"),
        headers = raw.optStringMap("headers"),
        transport = raw.optString("transport"),
        auth = parseAuthKind(raw.optString("auth")),
        oauth = oauth,
        enabled = parseBoolish(raw["enabled"]?.jsonPrimitive?.contentOrNull, true),
        trust = normalizeTrust(raw["trust"]?.jsonPrimitive?.contentOrNull),
        toolsInclude = include,
        toolsExclude = exclude,
        toolsResources = toolsObj?.optBool("resources", true) ?: true,
        toolsPrompts = toolsObj?.optBool("prompts", true) ?: true,
        timeout = raw.optDouble("timeout") ?: DEFAULT_TOOL_TIMEOUT_SECONDS,
        connectTimeout = raw.optDouble("connect_timeout") ?: DEFAULT_CONNECT_TIMEOUT_SECONDS,
        keepaliveInterval = raw.optDouble("keepalive_interval"),
        idleTimeoutSeconds = lifecycleSeconds("idle_timeout_seconds"),
        maxLifetimeSeconds = lifecycleSeconds("max_lifetime_seconds"),
        protocol = parseProtocolMode(raw.optString("protocol")),
        sslVerify = raw.optBool("ssl_verify", true),
        clientCert = raw.optString("client_cert"),
        clientKey = raw.optString("client_key"),
        strictRedirectHeaders = raw.optBool("strict_redirect_headers", false),
        skipPreflight = raw.optBool("skip_preflight", false),
        lazy = raw.optBool("lazy", false),
        sampling = raw["sampling"] as? JsonObject,
        elicitation = raw["elicitation"] as? JsonObject,
    )
}

/** `mcp_servers` block (naam → config) poora parse karo. */
fun parseMcpServersConfig(raw: JsonObject?): Map<String, McpServerConfig> {
    if (raw == null) return emptyMap()
    return raw.entries.mapNotNull { (name, value) ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        name to parseMcpServerConfig(name, obj)
    }.toMap()
}

/**
 * Bool-jaisi value parse karo — asal `_parse_boolish`: YAML `0`/`1`
 * number bhi chalte hain; na samajh aaye toh default (warning ke saath
 * — yaha warning nahi, sirf default).
 */
fun parseBoolish(value: Any?, default: Boolean): Boolean {
    if (value == null) return default
    if (value is Boolean) return value
    if (value is Number) return value.toDouble() != 0.0
    if (value is String) {
        return when (value.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> default
        }
    }
    return default
}

/**
 * fnmatch glob match — asal `matches_name_filter`: exact pehle (O(1)),
 * phir `*`/`?`/`[` wale patterns case-sensitive glob.
 */
fun matchesNameFilter(toolName: String, patterns: Set<String>): Boolean {
    if (patterns.isEmpty()) return false
    if (toolName in patterns) return true
    return patterns.any { p ->
        ("*" in p || "?" in p || "[" in p) && fnmatchCase(toolName, p)
    }
}

/** Chhota fnmatch — `*` (koi bhi), `?` (ek char), `[abc]` / `[a-z]` / `[!a]`. */
fun fnmatchCase(name: String, pattern: String): Boolean {
    return fnmatchMatch(name, 0, pattern, 0)
}

private fun fnmatchMatch(name: String, ni: Int, pattern: String, pi: Int): Boolean {
    var n = ni
    var p = pi
    while (p < pattern.length) {
        when (val c = pattern[p]) {
            '*' -> {
                // `*` ke baad ke hisse se match karo — greedy nahi, pehla milta hua.
                var nextP = p + 1
                while (nextP < pattern.length && pattern[nextP] == '*') nextP++
                if (nextP == pattern.length) return true
                for (k in n..name.length) {
                    if (fnmatchMatch(name, k, pattern, nextP)) return true
                }
                return false
            }
            '?' -> {
                if (n >= name.length) return false
                n++; p++
            }
            '[' -> {
                if (n >= name.length) return false
                val close = pattern.indexOf(']', p + 1)
                if (close < 0) {
                    if (name[n] != c) return false
                    n++; p++
                } else {
                    var body = pattern.substring(p + 1, close)
                    val negated = body.startsWith("!")
                    if (negated) body = body.substring(1)
                    var matched = false
                    var i = 0
                    while (i < body.length) {
                        if (i + 2 < body.length && body[i + 1] == '-') {
                            if (name[n] in body[i]..body[i + 2]) matched = true
                            i += 3
                        } else {
                            if (name[n] == body[i]) matched = true
                            i++
                        }
                    }
                    if (matched == negated) return false
                    n++; p = close + 1
                }
            }
            else -> {
                if (n >= name.length || name[n] != c) return false
                n++; p++
            }
        }
    }
    return n == name.length
}

// ── Interpolation ────────────────────────────────────────────────────

/** `${VAR}` / `${env:VAR}` pattern — asal `_ENV_VAR_PATTERN`. */
private val ENV_REF_REGEX = Regex("\\\$\\{([^}]+)\\}")

/**
 * `${VAR}` / Cursor `${env:VAR}` / context vars (`${workspaceFolder}`,
 * `${userHome}`, `${pathSeparator}`) ko badlo. Unset var literal rehta
 * hai (asal `_interpolate_env_vars` waisa hi karta hai).
 *
 * `secretOf` — secret scope se value (Keystore/.env); na ho toh null.
 */
fun interpolateEnvVars(
    value: String,
    secretOf: (String) -> String?,
    contextVars: Map<String, String> = emptyMap(),
): String {
    return ENV_REF_REGEX.replace(value) { match ->
        val body = match.groupValues[1].trim()
        val context = contextVars[body]
        if (context != null) {
            context
        } else {
            val name = body.removePrefix("env:").trim()
            secretOf(name) ?: match.value
        }
    }
}

/** String / Map / List me recursively interpolate karo. */
fun interpolateEnvVarsDeep(
    value: Any?,
    secretOf: (String) -> String?,
    contextVars: Map<String, String> = emptyMap(),
): Any? {
    return when (value) {
        is String -> interpolateEnvVars(value, secretOf, contextVars)
        is Map<*, *> -> value.entries.associate { (k, v) -> k to interpolateEnvVarsDeep(v, secretOf, contextVars) }
        is List<*> -> value.map { interpolateEnvVarsDeep(it, secretOf, contextVars) }
        else -> value
    }
}

/**
 * Remote server ki `url`/`headers` me bacha hua `${VAR}` fail-closed hai
 * (asal `_require_rendered_remote`): bhejna pakka 401 hai, isliye yaha
 * galti banao — unresolved var ke naam ke saath.
 */
fun requireRenderedRemote(config: McpServerConfig): McpServerConfig {
    if (config.url == null) return config
    val values = listOf(config.url) + config.headers.values
    val unresolved = values.flatMap { v ->
        ENV_REF_REGEX.findAll(v).map { it.groupValues[1] }.toList()
    }.distinct().sorted()
    if (unresolved.isNotEmpty()) {
        val refs = unresolved.joinToString(", ") { "\${$it}" }
        throw IllegalStateException(
            "MCP server '${config.name}': $refs in url/headers is not set in this profile's .env or secret source"
        )
    }
    return config
}

/** Chhupa whitespace (aage/peeche space/newline) wale paths dhoondo — advisory only. */
fun findHiddenWhitespace(config: Map<String, Any?>, prefix: String = ""): List<String> {
    val flagged = mutableListOf<String>()
    fun walk(value: Any?, path: String) {
        when (value) {
            is String -> if (value != value.trim()) flagged.add(path)
            is Map<*, *> -> value.forEach { (k, v) -> walk(v, if (path.isEmpty()) "$k" else "$path.$k") }
            is List<*> -> value.forEachIndexed { i, v -> walk(v, "$path[$i]") }
        }
    }
    walk(config, prefix)
    return flagged
}

// ── Safe env (stdio — Android par spawn nahi hota, phir bhi model) ──

/** Stdio child ko dene layak safe env keys (asal `_SAFE_ENV_KEYS`). */
val SAFE_ENV_KEYS: Set<String> = setOf("PATH", "HOME", "USER", "LANG", "LC_ALL", "TERM", "SHELL", "TMPDIR")

/**
 * Stdio env banao — asal `_build_safe_env`: safe baseline + `XDG_*` +
 * server config ki apni `env`. Raaz kabhi baseline se nahi aate.
 * Android par stdio spawn nahi hota, isliye yeh sirf model hai.
 */
fun buildSafeEnv(userEnv: Map<String, String>, parentEnv: Map<String, String>): Map<String, String> {
    val env = parentEnv.filter { (k, _) ->
        k in SAFE_ENV_KEYS || k.startsWith("XDG_")
    }.toMutableMap()
    env.putAll(userEnv)
    return env
}

/** `${VAR}` body se bare env naam — Cursor `env:` prefix hatakar. */
fun envRefName(ref: String): String {
    val trimmed = ref.trim()
    return if (trimmed.startsWith("env:")) trimmed.removePrefix("env:").trim() else trimmed
}
