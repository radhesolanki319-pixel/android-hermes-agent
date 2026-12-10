package com.hermes.agent.plugins

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

/**
 * Cloud browser providers — PARITY_LIST §12 (3 providers, `plugins/browser/`).
 *
 * Asal Python (`plugins/browser/_common.py` + `browser_use/`, `browserbase/`,
 * `firecrawl/` provider.py) ka port. Har provider ka wahi HTTP contract hai
 * (endpoint + auth + request + natija-aakaar); secrets/config kabhi code me
 * nahi — `BrowserProviderSecrets` (Keystore slots) aur `BrowserProviderEnv`
 * (`BROWSERBASE_*` / `FIRECRAWL_*` knobs) se aate hain.
 *
 * Android badlav:
 * - `requests` ki jagah injectable `CloudBrowserHttp` (OkHttp se chalega;
 *   test me fake) — network code pure core se alag hai.
 * - Browser Use ka managed (Nous Tool Gateway) rasta injectable
 *   `BrowserUseManagedGateway` resolver ke peeche hai; Android me Nous
 *   gateway nahi hai, isliye default resolver `null` lautata hai.
 * - `read_selection("browser")` / `managed_nous_tools_enabled()` injectable
 *   `BrowserUseSelection` ke peeche hain (config.yaml se aayenge).
 * - HermesApp wiring baaki hai (browser_* tools §6 ke saath judenge;
 *   `HermesApp.kt` is waqt mission loop ke paas hai).
 *
 * Oracle: `notes/browser_providers_test/` (asal Python providers ke khilaf,
 * stubbed `requests` + secrets + managed gateway).
 */

// ---------------------------------------------------------------------------
// Seams (injectable: HTTP, secrets, env, managed gateway, selection)
// ---------------------------------------------------------------------------

/** HTTP natija — asal `requests.Response` ka chhota roop. */
data class CloudBrowserHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    val ok: Boolean get() = status in 200..299
    val text: String get() = body

    /** Case-insensitive header lookup (`requests` ke `CaseInsensitiveDict` jaisa). */
    fun header(name: String): String? {
        val lower = name.lowercase()
        for ((k, v) in headers) if (k.lowercase() == lower) return v
        return null
    }

    fun jsonObject(): JsonObject = try {
        kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        throw IllegalStateException("Response JSON parse nahi hua: ${e.message}")
    }
}

/** Network layer — asal `requests.<method>` ka roop. */
interface CloudBrowserHttp {
    fun post(url: String, headers: Map<String, String>, jsonBody: Map<String, Any?>, timeoutMs: Long = 30_000L): CloudBrowserHttpResponse
    fun patch(url: String, headers: Map<String, String>, jsonBody: Map<String, Any?>?, timeoutMs: Long = 10_000L): CloudBrowserHttpResponse
    fun delete(url: String, headers: Map<String, String>, jsonBody: Map<String, Any?>?, timeoutMs: Long = 10_000L): CloudBrowserHttpResponse
}

/** Network fail — asal `requests.RequestException` ka roop. */
class CloudBrowserHttpException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Secrets — asal `agent.secret_scope.get_secret` ka roop (Keystore se). */
interface BrowserProviderSecrets {
    fun getSecret(name: String): String?
    fun getSecret(name: String, default: String): String
}

/** Env knobs — asal `os.environ.get` ka roop. */
interface BrowserProviderEnv {
    fun getEnv(name: String): String?
    fun getEnv(name: String, default: String): String
}

/** Browser Use managed gateway — asal `tools.managed_tool_gateway` ka roop. */
data class ManagedBrowserGateway(val nousUserToken: String, val gatewayOrigin: String)

/** Asal `resolve_managed_tool_gateway("browser-use", token_reader=...)` ka roop. */
interface BrowserUseManagedGateway {
    fun resolve(tokenReader: (() -> String?)?): ManagedBrowserGateway?
    fun peekToken(): String?
}

/** Asal `tools.tool_backend_helpers.read_selection` / `managed_nous_tools_enabled` ka roop. */
interface BrowserUseSelection {
    /** Stored `browser` selection (`"nous"`, koi aur provider, ya `null` = kabhi set nahi). */
    fun readSelection(): String?
    fun managedNousToolsEnabled(): Boolean
}

// ---------------------------------------------------------------------------
// Shared base — asal `plugins/browser/_common.py::CloudBrowserProvider`
// ---------------------------------------------------------------------------

/** Cloud browser session — asal `agent/browser_provider.py` ka metadata contract. */
data class CloudBrowserSession(
    val sessionName: String,
    val bbSessionId: String,
    val cdpUrl: String,
    val expiresAt: String? = null,
    val features: Map<String, Boolean> = emptyMap(),
    val externalCallId: String? = null,
)

private val CLOSE_OK = setOf(200, 201, 204)

/** Canonical JSON (sorted keys) — oracle CASE lines ke liye. */
fun cloudBrowserCanonicalJson(value: Any?): String = when (value) {
    null -> "null"
    is Boolean, is Number -> value.toString()
    is String -> JsonPrimitive(value).toString()
    is Map<*, *> -> "{" + value.entries.sortedBy { (k, _) -> k.toString() }
        .joinToString(",") { (k, v) -> cloudBrowserCanonicalJson(k.toString()) + ":" + cloudBrowserCanonicalJson(v) } + "}"
    is List<*> -> "[" + value.joinToString(",") { cloudBrowserCanonicalJson(it) } + "]"
    else -> cloudBrowserCanonicalJson(value.toString())
}

/** Map<String, Any?> → JsonObject (HTTP body ke liye). */
fun cloudBrowserJsonObject(map: Map<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in map) {
        when (v) {
            null -> put(k, JsonNull)
            is Boolean -> put(k, v)
            is Number -> put(k, v.toString())
            is String -> put(k, v)
            is Map<*, *> -> putJsonObject(k) {
                @Suppress("UNCHECKED_CAST")
                for ((k2, v2) in (v as Map<String, Any?>)) put(k2, cloudBrowserJsonElement(v2))
            }
            is List<*> -> put(k, kotlinx.serialization.json.buildJsonArray {
                for (item in v) add(cloudBrowserJsonElement(item))
            })
            else -> put(k, v.toString())
        }
    }
}

private fun cloudBrowserJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value.toString())
    is String -> JsonPrimitive(value)
    is Map<*, *> -> cloudBrowserJsonObject(@Suppress("UNCHECKED_CAST") (value as Map<String, Any?>))
    is List<*> -> kotlinx.serialization.json.buildJsonArray {
        for (item in value) add(cloudBrowserJsonElement(item))
    }
    else -> JsonPrimitive(value.toString())
}

abstract class CloudBrowserProvider(
    protected val http: CloudBrowserHttp,
    protected val secrets: BrowserProviderSecrets,
    protected val env: BrowserProviderEnv,
) {
    abstract val providerId: String
    abstract val label: String
    abstract val releaseMethod: String // "post" | "patch" | "delete"
    abstract val releasePath: String // "{session_id}" placeholder
    open val missingCredentialsError: String = ""
    open val setupTag: String? = null
    open val setupEnvVars: List<Map<String, String>> = emptyList()
    open val createLabelSuffix: String = ""
    open val closeFailFmt: String? = null

    val name: String get() = providerId
    val displayName: String get() = label

    /** Log lines — asal `_log` (subclass module logger) ka halka roop; caller sink me daale. */
    var logSink: ((String) -> Unit)? = null
    protected fun logWarning(msg: String) { logSink?.invoke("WARN $label: $msg") }
    protected fun logError(msg: String) { logSink?.invoke("ERROR $label: $msg") }
    protected fun logDebug(msg: String) { logSink?.invoke("DEBUG $label: $msg") }
    protected fun logInfo(msg: String) { logSink?.invoke("INFO $label: $msg") }

    abstract fun isAvailable(): Boolean
    protected abstract fun getConfigOrNull(): Map<String, Any?>?
    protected open fun getConfig(): Map<String, Any?> {
        return getConfigOrNull() ?: throw IllegalArgumentException(missingCredentialsError)
    }

    protected abstract fun headers(config: Map<String, Any?>): Map<String, String>
    protected open fun releaseHeaders(config: Map<String, Any?>): Map<String, String> = headers(config)
    protected open fun releaseBody(config: Map<String, Any?>): Map<String, Any?>? = null

    private fun release(config: Map<String, Any?>, sessionId: String, timeoutMs: Long): CloudBrowserHttpResponse {
        val url = "${config["base_url"]}${releasePath.replace("{session_id}", sessionId)}"
        val hdrs = releaseHeaders(config)
        val body = releaseBody(config)
        return when (releaseMethod.lowercase()) {
            "post" -> http.post(url, hdrs, body ?: emptyMap(), timeoutMs)
            "patch" -> http.patch(url, hdrs, body, timeoutMs)
            "delete" -> http.delete(url, hdrs, body, timeoutMs)
            else -> throw IllegalStateException("Unknown release_method: $releaseMethod")
        }
    }

    companion object {
        fun sessionName(taskId: String): String =
            "hermes_${taskId}_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    }

    protected fun postCreate(
        url: String, headers: Map<String, String>, payload: Map<String, Any?>, wrapErrors: Boolean = true,
    ): CloudBrowserHttpResponse {
        return try {
            http.post(url, headers, payload, 30_000L)
        } catch (e: CloudBrowserHttpException) {
            if (!wrapErrors) throw e
            throw RuntimeException("$label API connection failed: ${e.message}", e)
        }
    }

    protected fun checkCreated(response: CloudBrowserHttpResponse) {
        if (!response.ok) {
            throw RuntimeException(
                "Failed to create $label$createLabelSuffix session: ${response.status} ${response.text}")
        }
    }

    abstract fun createSession(taskId: String): CloudBrowserSession

    fun closeSession(sessionId: String): Boolean {
        val config = try {
            getConfig()
        } catch (e: IllegalArgumentException) {
            logWarning("Cannot close $label session $sessionId — missing credentials")
            return false
        }
        return try {
            val response = release(config, sessionId, 10_000L)
            if (response.status in CLOSE_OK) {
                logDebug("Successfully closed $label session $sessionId")
                true
            } else {
                val fmt = closeFailFmt ?: "Failed to close $label session %s: HTTP %s - %s"
                logWarning(String.format(fmt, sessionId, response.status, response.text.take(200)))
                false
            }
        } catch (e: Exception) {
            logError("Exception closing $label session $sessionId: ${e.message}")
            false
        }
    }

    fun emergencyCleanup(sessionId: String) {
        val config = getConfigOrNull()
        if (config == null) {
            logWarning("Cannot emergency-cleanup $label session $sessionId — missing credentials")
            return
        }
        try {
            release(config, sessionId, 5_000L)
        } catch (e: Exception) {
            logDebug("Emergency cleanup failed for $label session $sessionId: ${e.message}")
        }
    }

    fun getSetupSchema(): Map<String, Any?>? {
        val tag = setupTag ?: return null
        return mapOf(
            "name" to label,
            "badge" to "paid",
            "tag" to tag,
            "env_vars" to setupEnvVars.map { it.toMap() },
            // Cloud-scoped hook: installs the agent-browser CLI only (the vendor hosts Chromium).
            "post_setup" to "browserbase",
        )
    }
}

// ---------------------------------------------------------------------------
// Browser Use — `plugins/browser/browser_use/provider.py`
// ---------------------------------------------------------------------------

private const val BROWSER_USE_BASE_URL = "https://api.browser-use.com/api/v3"
private const val DEFAULT_MANAGED_TIMEOUT_MINUTES = 5
private const val DEFAULT_MANAGED_PROXY_COUNTRY_CODE = "us"
private const val NOUS_MANAGED_PROVIDER = "nous"

/** Asal `tools.tool_backend_helpers.selection_error` — `REMOVED_BACKENDS` khaali hai, isliye format seedha hai. */
fun browserSelectionError(section: String, selectionName: String, failure: String): String =
    "$section is configured to use $selectionName (set via hermes tools), but $failure. Run 'hermes tools' to change it."

/** Managed-mode create idempotency keys — asal module-global `_pending_create_keys` ka roop. */
class BrowserUsePendingKeys {
    private val keys = LinkedHashMap<String, String>()
    @Synchronized fun getOrCreate(taskId: String): String {
        return keys.getOrPut(taskId) { "browser-use-session-create:${UUID.randomUUID().toString().replace("-", "")}" }
    }
    @Synchronized fun clear(taskId: String) { keys.remove(taskId) }
    @Synchronized fun contains(taskId: String): Boolean = taskId in keys
}

class BrowserUseProvider(
    http: CloudBrowserHttp,
    secrets: BrowserProviderSecrets,
    env: BrowserProviderEnv,
    private val managedGateway: BrowserUseManagedGateway?,
    private val selection: BrowserUseSelection?,
    private val pendingKeys: BrowserUsePendingKeys = BrowserUsePendingKeys(),
) : CloudBrowserProvider(http, secrets, env) {
    override val providerId = "browser-use"
    override val label = "Browser Use"
    override val releaseMethod = "patch"
    override val releasePath = "/browsers/{session_id}"
    // Hidden from the picker (its "Browser Use" row activates tools/browser_use_cli.py); stays
    // registered for the Nous gateway path and legacy cloud_provider configs.
    override val setupTag: String? = null

    override fun isAvailable(): Boolean = getConfigOrNull(refreshToken = false) != null

    private fun managedConfig(refreshToken: Boolean): Map<String, Any?>? {
        val gw = managedGateway ?: return null
        val managed = gw.resolve(if (refreshToken) null else ({ gw.peekToken() }))
        if (managed == null) return null
        return mapOf(
            "api_key" to managed.nousUserToken,
            "base_url" to managed.gatewayOrigin.trimEnd('/'),
            "managed_mode" to true,
        )
    }

    /** Asal `_get_config_or_none(refresh_token=...)` — lazy managed import yaha interface hai. */
    fun getConfigOrNull(refreshToken: Boolean = true): Map<String, Any?>? {
        val apiKey = secrets.getSecret("BROWSER_USE_API_KEY")
        val selected = selection?.readSelection()
        val direct = mapOf<String, Any?>("api_key" to apiKey, "base_url" to BROWSER_USE_BASE_URL, "managed_mode" to false)
        // Strict: "nous" (or legacy use_gateway: true) → managed ONLY; any other stored selection →
        // direct ONLY (no silent managed fallback); never-configured → direct if present, else managed.
        if (selected == NOUS_MANAGED_PROVIDER) return managedConfig(refreshToken)
        if (selected != null) return if (apiKey != null) direct else null
        return if (apiKey != null) direct else managedConfig(refreshToken)
    }

    override fun getConfigOrNull(): Map<String, Any?>? = getConfigOrNull(refreshToken = true)

    override fun getConfig(): Map<String, Any?> {
        val config = getConfigOrNull()
        if (config != null) return config
        val selected = selection?.readSelection()
        if (selected == NOUS_MANAGED_PROVIDER) {
            throw IllegalArgumentException(browserSelectionError(
                "browser", NOUS_MANAGED_PROVIDER,
                "the Nous Tool Gateway is not available (not entitled or unreachable)"))
        }
        if (selected != null) {
            throw IllegalArgumentException(browserSelectionError(
                "browser", selected, "BROWSER_USE_API_KEY is not set"))
        }
        if (selection?.managedNousToolsEnabled() == true) {
            throw IllegalArgumentException(
                "Browser Use requires either a direct BROWSER_USE_API_KEY credential or a " +
                    "managed Browser Use gateway configuration.")
        }
        throw IllegalArgumentException("Browser Use requires a direct BROWSER_USE_API_KEY credential.")
    }

    override fun headers(config: Map<String, Any?>): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "X-Browser-Use-API-Key" to (config["api_key"] as? String ?: ""),
    )

    override fun releaseBody(config: Map<String, Any?>): Map<String, Any?> = mapOf("action" to "stop")

    /** Test seam: managed create key abhi bhi pending hai ya nahi. */
    fun hasPendingCreateKey(taskId: String): Boolean = pendingKeys.contains(taskId)

    /** 5xx, ya 409 jisme "already in progress" ho — key bachi rehti hai (retry par wahi key). */
    fun shouldPreservePendingCreateKey(response: CloudBrowserHttpResponse): Boolean {
        if (response.status >= 500) return true
        if (response.status != 409) return false
        return try {
            val payload = response.jsonObject()
            val error = payload["error"] as? JsonObject
            val message = (error?.get("message") as? JsonPrimitive)?.contentOrNull ?: ""
            "already in progress" in message.lowercase()
        } catch (e: Exception) {
            false
        }
    }

    override fun createSession(taskId: String): CloudBrowserSession {
        val config = getConfig()
        val managedMode = config["managed_mode"] as? Boolean ?: false
        val headers = headers(config).toMutableMap()
        if (managedMode) {
            headers["X-Idempotency-Key"] = pendingKeys.getOrCreate(taskId)
        }
        // Short gateway sessions: billing authorization must not default to a long Browser-Use timeout.
        val payload: Map<String, Any?> = if (managedMode) {
            mapOf("timeout" to DEFAULT_MANAGED_TIMEOUT_MINUTES, "proxyCountryCode" to DEFAULT_MANAGED_PROXY_COUNTRY_CODE)
        } else {
            emptyMap()
        }
        // Managed mode propagates network errors raw (retry with the preserved key); direct wraps them.
        val response = postCreate(
            "${config["base_url"]}/browsers", headers, payload, wrapErrors = !managedMode)
        if (!response.ok && managedMode && !shouldPreservePendingCreateKey(response)) {
            pendingKeys.clear(taskId)
        }
        checkCreated(response)
        val sessionData = response.jsonObject()
        if (managedMode) pendingKeys.clear(taskId)
        val sessionName = sessionName(taskId)
        logInfo("Created Browser Use session $sessionName")
        val cdpUrl = (sessionData["cdpUrl"] as? JsonPrimitive)?.contentOrNull
            ?: (sessionData["connectUrl"] as? JsonPrimitive)?.contentOrNull ?: ""
        return CloudBrowserSession(
            sessionName = sessionName,
            bbSessionId = (sessionData["id"] as? JsonPrimitive)?.contentOrNull ?: "",
            cdpUrl = cdpUrl,
            // Fixed server-side lifetime: keep the API's authority so an expired CDP endpoint is retired.
            expiresAt = (sessionData["timeoutAt"] as? JsonPrimitive)?.contentOrNull,
            features = mapOf("browser_use" to true),
            externalCallId = if (managedMode) response.header("x-external-call-id") else null,
        )
    }
}

// ---------------------------------------------------------------------------
// Browserbase — `plugins/browser/browserbase/provider.py`
// ---------------------------------------------------------------------------

/** 402 fallbacks, retry order me: (session_config key, drop par warning). */
val BROWSERBASE_PAID_FEATURE_FALLBACKS: List<Pair<String, String>> = listOf(
    "keepAlive" to "keepAlive may require paid plan (402), retrying without it. Sessions may timeout during long operations.",
    "proxies" to "Proxies unavailable (402), retrying without proxies. Bot detection may be less effective.",
)

class BrowserbaseProvider(
    http: CloudBrowserHttp,
    secrets: BrowserProviderSecrets,
    env: BrowserProviderEnv,
) : CloudBrowserProvider(http, secrets, env) {
    override val providerId = "browserbase"
    override val label = "Browserbase"
    override val releaseMethod = "post"
    override val releasePath = "/v1/sessions/{session_id}"
    override val missingCredentialsError =
        "Browserbase requires BROWSERBASE_API_KEY and BROWSERBASE_PROJECT_ID environment variables."
    override val closeFailFmt = "Failed to close session %s: HTTP %s - %s"
    override val setupTag = "Cloud browser with stealth and proxies"
    override val setupEnvVars = listOf(
        mapOf("key" to "BROWSERBASE_API_KEY", "prompt" to "Browserbase API key", "url" to "https://browserbase.com"),
        mapOf("key" to "BROWSERBASE_PROJECT_ID", "prompt" to "Browserbase project ID"),
    )

    override fun isAvailable(): Boolean = getConfigOrNull() != null

    override fun getConfigOrNull(): Map<String, Any?>? {
        val apiKey = secrets.getSecret("BROWSERBASE_API_KEY")
        val projectId = secrets.getSecret("BROWSERBASE_PROJECT_ID")
        if (apiKey.isNullOrEmpty() || projectId.isNullOrEmpty()) return null
        return mapOf(
            "api_key" to apiKey,
            "project_id" to projectId,
            // Per-profile like the key: the scoped key must not be sent to the default profile's endpoint.
            "base_url" to (secrets.getSecret("BROWSERBASE_BASE_URL", "").ifEmpty { "https://api.browserbase.com" }.trimEnd('/')),
        )
    }

    override fun headers(config: Map<String, Any?>): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "X-BB-API-Key" to (config["api_key"] as? String ?: ""),
    )

    override fun releaseHeaders(config: Map<String, Any?>): Map<String, String> = mapOf(
        "X-BB-API-Key" to (config["api_key"] as? String ?: ""),
        "Content-Type" to "application/json",
    )

    override fun releaseBody(config: Map<String, Any?>): Map<String, Any?> = mapOf(
        "projectId" to config["project_id"],
        "status" to "REQUEST_RELEASE",
    )

    override fun createSession(taskId: String): CloudBrowserSession {
        val config = getConfig()
        val enableProxies = env.getEnv("BROWSERBASE_PROXIES", "true").lowercase() != "false"
        val enableAdvancedStealth = env.getEnv("BROWSERBASE_ADVANCED_STEALTH", "false").lowercase() == "true"
        val enableKeepAlive = env.getEnv("BROWSERBASE_KEEP_ALIVE", "true").lowercase() != "false"
        val customTimeoutMs = env.getEnv("BROWSERBASE_SESSION_TIMEOUT")

        val sessionConfig = LinkedHashMap<String, Any?>()
        sessionConfig["projectId"] = config["project_id"]
        if (enableKeepAlive) sessionConfig["keepAlive"] = true
        if (!customTimeoutMs.isNullOrEmpty()) {
            val timeoutVal = customTimeoutMs.trim().toIntOrNull()
            if (timeoutVal == null) {
                logWarning("Invalid BROWSERBASE_SESSION_TIMEOUT value: $customTimeoutMs")
            } else if (timeoutVal > 0) {
                sessionConfig["timeout"] = timeoutVal
            }
        }
        if (enableProxies) sessionConfig["proxies"] = true
        if (enableAdvancedStealth) sessionConfig["browserSettings"] = mapOf("advancedStealth" to true)

        val url = "${config["base_url"]}/v1/sessions"
        val headers = headers(config)
        var response = postCreate(url, headers, sessionConfig)

        // 402 — paid features unavailable: drop keepAlive, then proxies, and retry.
        val dropped = mutableSetOf<String>()
        for ((key, warning) in BROWSERBASE_PAID_FEATURE_FALLBACKS) {
            if (response.status == 402 && key in sessionConfig) {
                dropped.add(key)
                logWarning(warning)
                sessionConfig.remove(key)
                response = postCreate(url, headers, sessionConfig)
            }
        }
        checkCreated(response)

        val sessionData = response.jsonObject()
        val sessionName = sessionName(taskId)
        val featuresEnabled = mapOf(
            "basic_stealth" to true,
            "proxies" to (enableProxies && "proxies" !in dropped),
            "advanced_stealth" to enableAdvancedStealth,
            "keep_alive" to (enableKeepAlive && "keepAlive" !in dropped),
            "custom_timeout" to (customTimeoutMs != null && "timeout" in sessionConfig),
        )
        val featureStr = featuresEnabled.entries.filter { it.value }.joinToString(", ") { it.key }
        logInfo("Created Browserbase session $sessionName with features: $featureStr")
        return CloudBrowserSession(
            sessionName = sessionName,
            bbSessionId = (sessionData["id"] as? JsonPrimitive)?.contentOrNull ?: "",
            cdpUrl = (sessionData["connectUrl"] as? JsonPrimitive)?.contentOrNull ?: "",
            features = featuresEnabled,
        )
    }
}

// ---------------------------------------------------------------------------
// Firecrawl — `plugins/browser/firecrawl/provider.py`
// ---------------------------------------------------------------------------

private const val FIRECRAWL_BASE_URL = "https://api.firecrawl.dev"

class FirecrawlProvider(
    http: CloudBrowserHttp,
    secrets: BrowserProviderSecrets,
    env: BrowserProviderEnv,
) : CloudBrowserProvider(http, secrets, env) {
    override val providerId = "firecrawl"
    override val label = "Firecrawl"
    override val releaseMethod = "delete"
    override val releasePath = "/v2/browser/{session_id}"
    override val createLabelSuffix = " browser"
    override val setupTag = "Cloud browser with remote execution"
    override val setupEnvVars = listOf(
        mapOf("key" to "FIRECRAWL_API_KEY", "prompt" to "Firecrawl API key", "url" to "https://firecrawl.dev"),
    )

    fun apiUrl(): String {
        // Per-profile like the key: the scoped key must not be sent to the default profile's endpoint.
        return secrets.getSecret("FIRECRAWL_API_URL", "").ifEmpty { FIRECRAWL_BASE_URL }
    }

    override fun isAvailable(): Boolean = getConfigOrNull() != null

    override fun getConfigOrNull(): Map<String, Any?>? {
        return if (secrets.getSecret("FIRECRAWL_API_KEY") != null) {
            mapOf("base_url" to apiUrl())
        } else {
            null
        }
    }

    override fun getConfig(): Map<String, Any?> {
        // Never raises: a missing key surfaces from headers() inside the request try-block, so
        // close_session logs it as an exception (legacy behaviour).
        return mapOf("base_url" to apiUrl())
    }

    override fun headers(config: Map<String, Any?>): Map<String, String> {
        val apiKey = secrets.getSecret("FIRECRAWL_API_KEY")
        if (apiKey.isNullOrEmpty()) {
            throw IllegalArgumentException(
                "FIRECRAWL_API_KEY environment variable is required. Get your key at https://firecrawl.dev")
        }
        return mapOf("Content-Type" to "application/json", "Authorization" to "Bearer $apiKey")
    }

    override fun createSession(taskId: String): CloudBrowserSession {
        val ttl = try {
            env.getEnv("FIRECRAWL_BROWSER_TTL", "300").toInt()
        } catch (e: NumberFormatException) {
            300
        }
        val response = postCreate("${apiUrl()}/v2/browser", headers(emptyMap()), mapOf("ttl" to ttl))
        checkCreated(response)
        val data = response.jsonObject()
        val sessionName = sessionName(taskId)
        logInfo("Created Firecrawl browser session $sessionName")
        return CloudBrowserSession(
            sessionName = sessionName,
            bbSessionId = (data["id"] as? JsonPrimitive)?.contentOrNull ?: "",
            cdpUrl = (data["cdpUrl"] as? JsonPrimitive)?.contentOrNull ?: "",
            features = mapOf("firecrawl" to true),
        )
    }
}

// ---------------------------------------------------------------------------
// Registry — asal `PluginContext.register_browser_provider` ka Android roop
// ---------------------------------------------------------------------------

/** Teenon bundled cloud browser provider (asal `plugins/browser/<name>/`). */
fun cloudBrowserProviders(
    http: CloudBrowserHttp,
    secrets: BrowserProviderSecrets,
    env: BrowserProviderEnv,
    managedGateway: BrowserUseManagedGateway? = null,
    selection: BrowserUseSelection? = null,
): List<CloudBrowserProvider> = listOf(
    BrowserUseProvider(http, secrets, env, managedGateway, selection),
    BrowserbaseProvider(http, secrets, env),
    FirecrawlProvider(http, secrets, env),
)

/** `browser.cloud_provider` value se provider chunna (na mile toh `null`). */
fun findCloudBrowserProvider(providers: List<CloudBrowserProvider>, cloudProvider: String?): CloudBrowserProvider? {
    if (cloudProvider.isNullOrBlank()) return null
    return providers.firstOrNull { it.providerId == cloudProvider.trim().lowercase() }
}

