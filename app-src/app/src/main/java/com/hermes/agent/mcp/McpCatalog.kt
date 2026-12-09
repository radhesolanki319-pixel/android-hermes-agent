package com.hermes.agent.mcp

/**
 * MCP catalog — Nous-approved, taiyaar MCP servers ki soochi.
 *
 * Asal: `hermes_cli/mcp_catalog.py` + `optional-mcps/<name>/manifest.yaml`.
 * Android par YAML parser nahi hai, isliye 65 entries ka data
 * [McpCatalogData.kt] me Kotlin literals me baked hai (generator:
 * `notes/mcp_catalog_test/gen_data.py` — REAL Python parser se bana).
 *
 * Yaha ka logic:
 * - [McpCatalog.entries] — naam se sorted (asal `list_catalog()` jaisa);
 *   `getEntry` me `official/` prefix bhi chalta hai.
 * - [McpCatalog.search] / [suggestForHost] / [suggestForText] — manifest ke
 *   `suggest` block ke niyam (case-insensitive whole-word keyword,
 *   host-suffix) par.
 * - [McpCatalog.buildServerConfig] — asal `_build_server_config` jaisa
 *   `mcp_servers.<name>` block; [McpCatalog.installConfig] —
 *   `card_install_config` ki tool-filter priority
 *   (prior include > prior exclude > manifest default_excluded >
 *   manifest default_enabled > koi filter nahi).
 * - [McpCatalog.validateManifest] — asal `_parse_manifest` ke saare
 *   validation niyam (parsed map par, taaki oracle JSON se khila sake).
 *
 * Install ka CLI wala hissa (git clone, prompt, probe, curses checklist)
 * yaha nahi hai — woh desktop/CLI ka kaam hai; Android par install ka
 * matlab hai server-config block ko config store me likhna (MCP client
 * §13 ka alag hissa hai).
 */

/** Manifest parse/validation ya install ki galti (asal `CatalogError`). */
class McpCatalogError(message: String) : Exception(message)

data class McpEnvVarSpec(
    val name: String,
    val prompt: String,
    val required: Boolean = true,
    val secret: Boolean = true,
    val default: String = "",
)

data class McpOAuthSpec(
    val clientId: String? = null,
    val clientSecret: String? = null,
    val redirectHost: String? = null,
    val redirectPort: Int? = null,
    val scope: String? = null,
) {
    fun toMap(): Map<String, Any> {
        val out = linkedMapOf<String, Any>()
        clientId?.let { out["client_id"] = it }
        clientSecret?.let { out["client_secret"] = it }
        redirectHost?.let { out["redirect_host"] = it }
        redirectPort?.let { out["redirect_port"] = it }
        scope?.let { out["scope"] = it }
        return out
    }
}

data class McpAuthSpec(
    val type: String, // "api_key" | "oauth" | "none"
    val env: List<McpEnvVarSpec> = emptyList(),
    val provider: String? = null,
    val scopes: List<String> = emptyList(),
    val envVar: String? = null,
    // Pre-registered OAuth client block — sirf yahi 5 keys allowed hain.
    val oauth: McpOAuthSpec? = null,
)

data class McpTransportSpec(
    val type: String, // "stdio" | "http"
    val command: String? = null,
    val args: List<String> = emptyList(),
    val url: String? = null,
    val version: String? = null,
    // Static env (stdio subprocess ke liye) — raaz ke liye NAHI.
    val env: Map<String, String> = emptyMap(),
)

data class McpInstallSpec(
    val type: String, // "git"
    val url: String,
    val ref: String, // commit/tag/branch — pinned, kabhi float nahi
    val bootstrap: List<String> = emptyList(),
)

data class McpToolsSpec(
    /** Pehle se checked (probe fail par seedha lagu); null = sab checked. */
    val defaultEnabled: List<String>? = null,
    /** Exclude-mode counterpart — `tools.exclude` me likha jata hai. */
    val defaultExcluded: List<String>? = null,
)

data class McpSuggestSpec(
    val keywords: List<String> = emptyList(), // lowercase whole-word triggers
    val hosts: List<String> = emptyList(), // hostname suffixes ("atlassian.net")
    val applications: List<String> = emptyList(),
    val examples: List<String> = emptyList(),
    val requiresApp: Boolean = false,
)

data class McpCatalogEntry(
    val name: String,
    val description: String,
    val source: String,
    val transport: McpTransportSpec,
    val auth: McpAuthSpec,
    val connectorSlug: String? = null,
    val tools: McpToolsSpec = McpToolsSpec(),
    val install: McpInstallSpec? = null,
    val postInstall: String = "",
    val suggest: McpSuggestSpec? = null,
)

object McpCatalog {
    /** Saari valid entries, naam se sorted (asal `list_catalog()` jaisa). */
    val entries: List<McpCatalogEntry> = MCP_CATALOG_ENTRIES.sortedBy { it.name }

    /** Naam se khojo — `official/<name>` prefix bhi chalta hai (asal `get_entry`). */
    fun getEntry(name: String): McpCatalogEntry? {
        val bare = name.removePrefix("official/")
        return entries.firstOrNull { it.name == bare }
    }

    /** Naam / description / suggest keywords me case-insensitive khoj. */
    fun search(query: String): List<McpCatalogEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return entries
        return entries.filter { e ->
            e.name.lowercase().contains(q) ||
                e.description.lowercase().contains(q) ||
                (e.suggest?.keywords?.any { it.contains(q) } == true)
        }
    }

    /**
     * Host se sujhaav — host-suffix match, case-insensitive (asal niyam:
     * manifest ke `suggest.hosts` lowercase suffix hain).
     * `mail.notion.so` → notion (suffix `notion.so`); `notion.so.evil.com` nahi.
     */
    fun suggestForHost(host: String): List<McpCatalogEntry> {
        val h = host.trim().lowercase().trimStart('.')
        if (h.isEmpty()) return emptyList()
        return entries.filter { e ->
            e.suggest?.hosts?.any { suffix -> h == suffix || h.endsWith(".$suffix") } == true
        }
    }

    /**
     * Text se sujhaav — keyword whole-word/phrase match, case-insensitive.
     * `notion` "I use Notion daily" me milta hai, "notions" me nahi.
     */
    fun suggestForText(text: String): List<McpCatalogEntry> {
        val lower = text.lowercase()
        if (lower.isBlank()) return emptyList()
        return entries.filter { e ->
            e.suggest?.keywords?.any { kw -> matchesWholeWord(lower, kw) } == true
        }
    }

    internal fun matchesWholeWord(textLower: String, keyword: String): Boolean {
        val kw = keyword.lowercase()
        if (kw.isEmpty()) return false
        var start = 0
        while (true) {
            val idx = textLower.indexOf(kw, start)
            if (idx < 0) return false
            val beforeOk = idx == 0 || !isWordChar(textLower[idx - 1])
            val afterIdx = idx + kw.length
            val afterOk = afterIdx >= textLower.length || !isWordChar(textLower[afterIdx])
            if (beforeOk && afterOk) return true
            start = idx + 1
        }
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    // ── Server config ────────────────────────────────────────────────

    /** `${INSTALL_DIR}` ko install dir se badlo (asal `_expand_install_dir`). */
    fun expandInstallDir(value: String, installDir: String?): String {
        if (INSTALL_DIR_VAR !in value) return value
        if (installDir == null) {
            throw McpCatalogError(
                "manifest references $INSTALL_DIR_VAR but no install block exists"
            )
        }
        return value.replace(INSTALL_DIR_VAR, installDir)
    }

    /**
     * Manifest → `mcp_servers.<name>` block (asal `_build_server_config`).
     * http: `url` + oauth par `auth: oauth` (+ `oauth` block) ya api_key par
     * `Authorization: Bearer ${MCP_<NAME>_API_KEY}` header. stdio: command/args/env.
     */
    fun buildServerConfig(entry: McpCatalogEntry, installDir: String?): Map<String, Any> {
        val cfg = linkedMapOf<String, Any>()
        val t = entry.transport
        if (t.type == "stdio") {
            cfg["command"] = expandInstallDir(t.command ?: "", installDir)
            if (t.args.isNotEmpty()) {
                cfg["args"] = t.args.map { expandInstallDir(it, installDir) }
            }
            if (t.env.isNotEmpty()) cfg["env"] = t.env.toMap()
        } else if (t.type == "http") {
            cfg["url"] = t.url ?: ""
            if (entry.auth.type == "oauth") {
                cfg["auth"] = "oauth"
                entry.auth.oauth?.let { cfg["oauth"] = it.toMap() }
            } else if (entry.auth.type == "api_key") {
                cfg["headers"] = mapOf(
                    "Authorization" to "Bearer \${${envKeyForServer(entry.name)}}"
                )
            }
        }
        return cfg
    }

    /**
     * Install ke liye poora `mcp_servers.<name>` block (asal
     * `card_install_config` — bina prompt/probe ke hissa). Tool filter ki
     * priority: prior include > prior exclude > manifest default_excluded >
     * manifest default_enabled > koi filter nahi.
     */
    fun installConfig(
        entry: McpCatalogEntry,
        installDir: String?,
        enabled: Boolean = true,
        priorInclude: List<String>? = null,
        priorExclude: List<String>? = null,
    ): Map<String, Any> {
        val cfg = buildServerConfig(entry, installDir).toMutableMap()
        cfg["enabled"] = enabled
        val tools: Map<String, List<String>>? = when {
            priorInclude != null -> mapOf("include" to priorInclude)
            priorExclude != null -> mapOf("exclude" to priorExclude)
            entry.tools.defaultExcluded != null ->
                mapOf("exclude" to entry.tools.defaultExcluded)
            entry.tools.defaultEnabled != null ->
                mapOf("include" to entry.tools.defaultEnabled)
            else -> null
        }
        if (tools != null) cfg["tools"] = tools
        return cfg
    }

    /** Non-secret env value ko config tree me inline karo (asal `_inline_non_secret_value`). */
    fun inlineNonSecretValue(obj: Any?, name: String, value: String): Any? {
        return when (obj) {
            is String -> obj.replace("\${$name}", value)
            is Map<*, *> -> obj.entries.associate { (k, v) -> k to inlineNonSecretValue(v, name, value) }
            is List<*> -> obj.map { inlineNonSecretValue(it, name, value) }
            else -> obj
        }
    }

    /** Asal `hermes_cli/mcp_config._env_key_for_server`: `MCP_<NAME>_API_KEY`. */
    fun envKeyForServer(name: String): String {
        val suffix = name.uppercase().replace(Regex("[^A-Za-z0-9_]"), "_").trim('_')
        return "MCP_${suffix}_API_KEY"
    }

    // ── Manifest validation (asal `_parse_manifest` family) ──────────

    /**
     * Parsed manifest (YAML → Map, jaise oracle JSON se deta hai) ko validate
     * karke [McpCatalogEntry] banao. Galti par [McpCatalogError].
     * Validation ka kram asal jaisa hai: transport → auth → tools →
     * suggest → connector_slug → install.
     */
    @Suppress("UNCHECKED_CAST")
    fun validateManifest(raw: Map<String, Any?>): McpCatalogEntry {
        val mv = raw["manifest_version"]
        if (mv != 1 && mv != 1L && mv != 1.0) {
            throw McpCatalogError(
                "manifest_version $mv unsupported (this Hermes understands version 1)"
            )
        }
        val name = raw["name"] as? String ?: ""
        if (name.isEmpty() || !NAME_RE.matches(name)) {
            throw McpCatalogError("invalid or missing 'name'")
        }
        val description = (raw["description"] as? String ?: "").trim()
        if (description.isEmpty()) {
            throw McpCatalogError("'description' required")
        }
        val transport = parseTransport(raw["transport"])
        val auth = parseAuth(raw["auth"], name, transport.type == "http")
        val tools = parseTools(raw["tools"])
        val suggest = parseSuggest(raw["suggest"])
        val connectorSlug = parseConnectorSlug(raw["connector_slug"])
        val install = parseInstall(raw["install"])
        return McpCatalogEntry(
            name = name,
            description = description,
            source = (raw["source"] as? String ?: "").trim(),
            transport = transport,
            auth = auth,
            connectorSlug = connectorSlug,
            tools = tools,
            install = install,
            postInstall = (raw["post_install"] as? String ?: ""),
            suggest = suggest,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseTransport(raw: Any?): McpTransportSpec {
        if (raw != null && raw !is Map<*, *>) {
            throw McpCatalogError("'transport' must be a mapping")
        }
        val map = raw as? Map<String, Any?> ?: emptyMap()
        val type = map["type"] as? String
        if (type != "stdio" && type != "http") {
            throw McpCatalogError("transport.type must be 'stdio' or 'http'")
        }
        val argsRaw = map["args"] ?: emptyList<Any?>()
        if (argsRaw !is List<*>) throw McpCatalogError("transport.args must be a list")
        val envRaw = map["env"] ?: emptyMap<String, Any?>()
        if (envRaw !is Map<*, *> || envRaw.any { (k, v) -> k !is String || v !is String }) {
            throw McpCatalogError("transport.env must be a mapping of string to string")
        }
        val transport = McpTransportSpec(
            type = type,
            command = map["command"] as? String,
            args = argsRaw.map { it.toString() },
            url = map["url"] as? String,
            version = map["version"] as? String,
            env = (envRaw as Map<String, String>).toMap(),
        )
        if (type == "stdio" && transport.command.isNullOrEmpty()) {
            throw McpCatalogError("stdio transport requires 'command'")
        }
        if (type == "http" && transport.url.isNullOrEmpty()) {
            throw McpCatalogError("http transport requires 'url'")
        }
        return transport
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseAuth(raw: Any?, name: String, http: Boolean): McpAuthSpec {
        val map = (raw as? Map<String, Any?>) ?: mapOf("type" to "none")
        val type = (map["type"] as? String)?.ifEmpty { "none" } ?: "none"
        if (type != "api_key" && type != "oauth" && type != "none") {
            throw McpCatalogError("auth.type must be 'api_key'|'oauth'|'none'")
        }
        val envRaw = map["env"] ?: emptyList<Any?>()
        if (envRaw !is List<*>) throw McpCatalogError("auth.env must be a list")
        val env = envRaw.map { parseEnvSpec(it) }
        if (http && type == "api_key") {
            val requiredKey = envKeyForServer(name)
            if (env.none { it.name == requiredKey }) {
                throw McpCatalogError(
                    "http + api_key auth requires auth.env to declare " +
                        "'$requiredKey' (the key the Authorization header references)"
                )
            }
        }
        val oauthRaw = (map["oauth"] as? Map<String, Any?>) ?: emptyMap()
        if (oauthRaw.isNotEmpty() && type != "oauth") {
            throw McpCatalogError("auth.oauth is only valid with auth.type 'oauth'")
        }
        val unknown = (oauthRaw.keys - MANIFEST_OAUTH_KEYS).sorted()
        val badValues = oauthRaw.values.any { v ->
            v !is String && v !is Int && v !is Long
        }
        if (unknown.isNotEmpty() || badValues) {
            throw McpCatalogError(
                "auth.oauth allows string/int values for ${MANIFEST_OAUTH_KEYS.sorted()} only" +
                    if (unknown.isNotEmpty()) " (unknown: $unknown)" else ""
            )
        }
        val declared = env.map { it.name }.toSet()
        val undeclared = oauthRaw.values.filterIsInstance<String>()
            .flatMap { ENV_REF_RE.findAll(it).map { m -> m.groupValues[1] } }
            .filter { it !in declared }.distinct().sorted()
        if (undeclared.isNotEmpty()) {
            // Python jaisa list repr: ['A', 'B'] (asal message waisa hi hai).
            val shown = undeclared.joinToString(", ", "[", "]") { "'$it'" }
            throw McpCatalogError(
                "auth.oauth references env vars not declared in auth.env: $shown"
            )
        }
        val oauth = if (oauthRaw.isEmpty()) null else McpOAuthSpec(
            clientId = oauthRaw["client_id"] as? String,
            clientSecret = oauthRaw["client_secret"] as? String,
            redirectHost = oauthRaw["redirect_host"] as? String,
            redirectPort = (oauthRaw["redirect_port"] as? Number)?.toInt(),
            scope = oauthRaw["scope"] as? String,
        )
        return McpAuthSpec(
            type = type,
            env = env,
            provider = map["provider"] as? String,
            scopes = ((map["scopes"] as? List<*>) ?: emptyList<Any?>()).map { it.toString() },
            envVar = map["env_var"] as? String,
            oauth = oauth,
        )
    }

    private fun parseEnvSpec(raw: Any?): McpEnvVarSpec {
        val map = raw as? Map<String, Any?>
            ?: throw McpCatalogError("env entry must be a mapping, got ${raw?.let { it::class.simpleName } ?: "null"}")
        val envName = map["name"] as? String ?: ""
        if (envName.isEmpty() || !ENV_NAME_RE.matches(envName)) {
            throw McpCatalogError("invalid env var name: '$envName'")
        }
        return McpEnvVarSpec(
            name = envName,
            prompt = (map["prompt"] as? String)?.ifEmpty { envName } ?: envName,
            required = (map["required"] as? Boolean) ?: true,
            secret = (map["secret"] as? Boolean) ?: true,
            default = when (val d = map["default"]) {
                null -> ""
                is String -> d
                is Boolean -> if (d) "True" else ""
                is Number -> if (d.toDouble() == 0.0) "" else d.toString()
                else -> d.toString()
            },
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseTools(raw: Any?): McpToolsSpec {
        if (raw != null && raw !is Map<*, *>) {
            throw McpCatalogError("'tools' must be a mapping")
        }
        val map = (raw as? Map<String, Any?>) ?: emptyMap()
        val enabled = map["default_enabled"] as? List<*>
        val excluded = map["default_excluded"] as? List<*>
        if (enabled != null && enabled.any { it !is String }) {
            throw McpCatalogError("tools.default_enabled must be a list of strings")
        }
        if (excluded != null && excluded.any { it !is String }) {
            throw McpCatalogError("tools.default_excluded must be a list of strings")
        }
        if (enabled != null && excluded != null) {
            throw McpCatalogError(
                "tools.default_enabled and tools.default_excluded are mutually exclusive"
            )
        }
        return McpToolsSpec(
            defaultEnabled = enabled?.filterIsInstance<String>(),
            defaultExcluded = excluded?.filterIsInstance<String>(),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseSuggest(raw: Any?): McpSuggestSpec? {
        if (raw == null) return null
        val map = raw as? Map<String, Any?>
            ?: throw McpCatalogError("'suggest' must be a mapping")
        val keywords = requireStrList(map["keywords"], "suggest.keywords", nonEmpty = true)
        val hosts = requireStrList(map["hosts"], "suggest.hosts", nonEmpty = true)
        val applications = try {
            validateApplications(map["applications"] ?: emptyList<Any?>())
        } catch (e: IllegalArgumentException) {
            throw McpCatalogError(e.message ?: "bad suggest.applications")
        }
        val examples = requireStrList(map["examples"], "suggest.examples", nonEmpty = true)
        if (examples.size > 6 || examples.any { it.length > 240 || it.any { c -> c.isISOControl() } }) {
            throw McpCatalogError(
                "suggest.examples allows at most 6 single-line examples of 240 characters"
            )
        }
        val requiresApp = map["requires_app"] ?: false
        if (requiresApp !is Boolean || (requiresApp && applications.isEmpty())) {
            throw McpCatalogError(
                "suggest.requires_app must be a boolean, with applications when true"
            )
        }
        if (keywords.isEmpty() && hosts.isEmpty() && applications.isEmpty()) {
            throw McpCatalogError("'suggest' requires at least one keyword, host or application")
        }
        // Matching case-insensitive hai — lowercase me store karo.
        return McpSuggestSpec(
            keywords = keywords.map { it.trim().lowercase() },
            hosts = hosts.map { it.trim().lowercase().trimStart('.') },
            applications = applications,
            examples = examples,
            requiresApp = requiresApp,
        )
    }

    private fun requireStrList(raw: Any?, field: String, nonEmpty: Boolean): List<String> {
        val list = (raw as? List<*>) ?: emptyList<Any?>()
        val ok = list.all { it is String && (!nonEmpty || (it as String).isNotBlank()) }
        if (!ok) {
            val kind = if (nonEmpty) "non-empty strings" else "strings"
            throw McpCatalogError("$field must be a list of $kind")
        }
        return list.filterIsInstance<String>()
    }

    private fun validateApplications(raw: Any?): List<String> {
        val labels = raw as? List<*>
            ?: throw IllegalArgumentException("suggest.applications must be a list of at most 16 app labels")
        if (labels.size > MAX_APPLICATIONS) {
            throw IllegalArgumentException("suggest.applications must be a list of at most 16 app labels")
        }
        for (label in labels) {
            if (label !is String || !APP_LABEL_RE.matches(label) ||
                label != label.trim() || ".." in label || " --" in label
            ) {
                throw IllegalArgumentException(
                    "suggest.applications must contain safe app labels (1–80 characters)"
                )
            }
        }
        return labels.filterIsInstance<String>()
    }

    private fun parseConnectorSlug(raw: Any?): String? {
        if (raw == null) return null
        if (raw !is String || !SLUG_RE.matches(raw)) {
            throw McpCatalogError("connector_slug must be a hosted connector slug")
        }
        return raw
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseInstall(raw: Any?): McpInstallSpec? {
        if (raw == null) return null
        val map = raw as? Map<String, Any?>
            ?: throw McpCatalogError("'install' must be a mapping")
        val type = map["type"] as? String
        if (type != "git") {
            throw McpCatalogError("install.type must be 'git' (got '$type')")
        }
        val url = (map["url"] as? String) ?: ""
        val ref = (map["ref"] as? String) ?: ""
        if (url.isEmpty() || ref.isEmpty()) {
            throw McpCatalogError("install.url and install.ref are required")
        }
        val bootstrapRaw = map["bootstrap"] ?: emptyList<Any?>()
        if (bootstrapRaw !is List<*>) throw McpCatalogError("install.bootstrap must be a list")
        return McpInstallSpec(
            type = type, url = url, ref = ref,
            bootstrap = bootstrapRaw.map { it.toString() },
        )
    }

    private val NAME_RE = Regex("^[A-Za-z0-9_-]+$")
    private val ENV_NAME_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    private val SLUG_RE = Regex("[a-z0-9][a-z0-9_-]*")
    private val APP_LABEL_RE = Regex("[A-Za-z0-9][A-Za-z0-9 ._+-]{0,79}")
    private val ENV_REF_RE = Regex("\\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}")

    private const val INSTALL_DIR_VAR = "\${INSTALL_DIR}"
    private const val MAX_APPLICATIONS = 16
    private val MANIFEST_OAUTH_KEYS = setOf(
        "client_id", "client_secret", "redirect_host", "redirect_port", "scope"
    )
}
