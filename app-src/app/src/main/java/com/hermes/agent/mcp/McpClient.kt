package com.hermes.agent.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.min
import kotlin.random.Random

/**
 * MCP client — ek server ka background event loop + state machine.
 *
 * Asal: `tools/mcp_tool.py` (`MCPServerTask`, `_mcp_connect`,
 * `_mcp_reconnect`, `_mcp_initialize`, `_mcp_discover`,
 * `_mcp_register_tools`, `_mcp_call_tool`, `_mcp_ping`,
 * `_mcp_keepalive_loop`, `_mcp_recovery_ladder`,
 * `_circuit_breaker_*`, `_backoff_seconds`, `_should_retry_mcp`,
 * `_mcp_tool_trust_gate`, `_mcp_status`, `_mcp_health`) +
 * `tools/mcp_tool_health.py` (`_run_http_connect_check`,
 * `_run_stdio_connect_check`, `_mcp_server_health`) +
 * `tools/mcp_tool_lifecycle.py` (`_lifecycle_should_stop`,
 * `_lifecycle_mark_activity`, `_lifecycle_mark_idle`) +
 * `tools/mcp_tool_registration.py` (`_register_mcp_tools`,
 * `_unregister_mcp_tools`, `_mcp_tool_filter`).
 *
 * Android form: HTTP/SSE transport only (stdio unavailable). Ek server =
 * ek `McpClient` + ek background coroutine loop (asal `MCPServerTask`).
 * Tool registry seam native `tools/ToolRegistry.kt` se judta hai.
 */

/** Client state — asal `MCPServerTask` ka lifecycle. */
enum class McpClientState {
    IDLE, CONNECTING, CONNECTED, RECONNECTING, PARKED, FAILED, STOPPED
}

/** Server status — asal `_mcp_status` ka row. */
data class McpServerStatus(
    val name: String,
    val state: McpClientState,
    val connected: Boolean,
    val tools: Int,
    val resources: Int,
    val prompts: Int,
    val lastError: String?,
    val lastConnectedAtMillis: Long?,
    val reconnectAttempts: Int,
    val circuitOpen: Boolean,
    val transport: String,
    val protocolVersion: String?,
)

/** Tool registry seam — native `tools/ToolRegistry.kt` se judta hai. */
interface McpToolRegistry {
    fun registerTool(schema: JsonObject, handler: (JsonObject) -> String)
    fun unregisterTool(name: String)
    fun hasTool(name: String): Boolean
}

/** No-op registry (tests / bina registry ke). */
class NoOpMcpToolRegistry : McpToolRegistry {
    private val tools = mutableMapOf<String, JsonObject>()
    override fun registerTool(schema: JsonObject, handler: (JsonObject) -> String) {
        val name = schema["name"]?.jsonPrimitive?.contentOrNull ?: return
        tools[name] = schema
    }
    override fun unregisterTool(name: String) { tools.remove(name) }
    override fun hasTool(name: String): Boolean = name in tools
    fun names(): Set<String> = tools.keys.toSet()
}

// ── Circuit breaker (asal `_circuit_breaker_*`) ──────────────────────

/** Circuit breaker — 3 failures / 60s (asal defaults). */
class McpCircuitBreaker(
    private val failureThreshold: Int = 3,
    private val windowMillis: Long = 60_000,
    private val openMillis: Long = 60_000,
) {
    private val failures = ArrayDeque<Long>()
    private var openedAtMillis: Long? = null

    fun recordFailure(nowMillis: Long = System.currentTimeMillis()) {
        failures.addLast(nowMillis)
        while (failures.isNotEmpty() && nowMillis - failures.first() > windowMillis) {
            failures.removeFirst()
        }
        if (failures.size >= failureThreshold) {
            openedAtMillis = nowMillis
        }
    }

    fun recordSuccess() {
        failures.clear()
        openedAtMillis = null
    }

    fun isOpen(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val opened = openedAtMillis ?: return false
        if (nowMillis - opened >= openMillis) {
            openedAtMillis = null
            failures.clear()
            return false
        }
        return true
    }
}

/** Backoff — 1s → 60s, jitter ±20% (asal `_backoff_seconds`). */
fun mcpBackoffSeconds(attempt: Int, baseSeconds: Double = 1.0, maxSeconds: Double = 60.0): Double {
    val exp = baseSeconds * (1 shl min(attempt, 10))
    val capped = min(exp, maxSeconds)
    val jitter = capped * 0.2 * (Random.nextDouble() * 2 - 1)
    return (capped + jitter).coerceAtLeast(0.1)
}

// ── Trust gate (asal `_mcp_tool_trust_gate`) ─────────────────────────

/**
 * Tool write-capable hai? `readOnlyHint` exact `true` ho toh read-only
 * (asal niyam); warna naam se heuristic (create/update/delete/write…).
 */
fun isMcpWriteTool(tool: McpToolInfo): Boolean {
    if (tool.readOnlyHint) return false
    val name = tool.name.lowercase()
    return name.startsWith("create") || name.startsWith("update") ||
        name.startsWith("delete") || name.startsWith("write") ||
        name.startsWith("post") || name.startsWith("set") ||
        name.startsWith("send") || name.startsWith("edit") ||
        name.startsWith("remove") || name.startsWith("add")
}

/**
 * Trust gate — asal `_mcp_tool_trust_gate`: untrusted server par
 * write-capable tool ke liye approval chahiye (caller `approve` deta hai).
 * Full trust ya read-only tool → seedha allow.
 */
fun mcpTrustGateAllows(
    config: McpServerConfig,
    tool: McpToolInfo,
    approved: Boolean,
): Boolean {
    if (config.trust == McpTrust.FULL) return true
    if (!isMcpWriteTool(tool)) return true
    return approved
}

// ── Client ───────────────────────────────────────────────────────────

/** Client callbacks — approval + events (gateway se judte hain). */
interface McpClientCallbacks {
    /** Untrusted write tool ke liye approval maango (suspend — user se). */
    suspend fun requestApproval(serverName: String, toolName: String, args: JsonObject): Boolean
    /** Status/event log (gateway log me). */
    fun onEvent(serverName: String, message: String)
    /** Tool call ke baad image paths (media cache) — optional. */
    fun onImages(serverName: String, imagePaths: List<String>) {}
}

/** No-op callbacks. */
class NoOpMcpClientCallbacks : McpClientCallbacks {
    override suspend fun requestApproval(serverName: String, toolName: String, args: JsonObject): Boolean = false
    override fun onEvent(serverName: String, message: String) {}
}

private val clientJson = Json { ignoreUnknownKeys = true }

/**
 * Ek MCP server ka client — asal `MCPServerTask`.
 *
 * Lifecycle: `start()` → connect → discover → register → keepalive loop.
 * `stop()` → unregister + transport close. `callTool()` → trust gate →
 * transport → render. Recovery ladder: reconnect → re-initialize →
 * re-discover → park (300s self-probe).
 */
class McpClient(
    val config: McpServerConfig,
    private val transport: McpTransport,
    private val registry: McpToolRegistry,
    private val schemaCache: McpSchemaCache? = null,
    private val tokenStore: McpTokenStore? = null,
    private val mediaCache: McpMediaCache? = null,
    private val callbacks: McpClientCallbacks = NoOpMcpClientCallbacks(),
    private val scope: CoroutineScope? = null,
    private val httpClient: OkHttpClient? = null,
) {
    var state: McpClientState = McpClientState.IDLE
        private set
    var lastError: String? = null
        private set
    var lastConnectedAtMillis: Long? = null
        private set
    var reconnectAttempts: Int = 0
        private set
    var protocolVersion: String? = null
        private set
    var sessionId: String? = null
        private set

    private val circuitBreaker = McpCircuitBreaker()
    private val tools = mutableMapOf<String, McpToolInfo>()
    private val resources = mutableListOf<McpResourceInfo>()
    private val prompts = mutableListOf<McpPromptInfo>()
    private val registeredNames = mutableListOf<String>()
    private var keepaliveJob: Job? = null
    private var nextRequestId = 1L
    private var pingLatchedToListTools = false
    private var handled401 = false
    private var oauthToken: McpOAuthToken? = null
    /** Discovered OAuth metadata (401 handling / DCR se bharta hai). */
    var oauthMetadata: McpOAuthMetadata? = null

    private fun nextId(): JsonElement = JsonPrimitive(nextRequestId++)

    fun toolCount(): Int = tools.size
    fun resourceCount(): Int = resources.size
    fun promptCount(): Int = prompts.size

    fun status(): McpServerStatus = McpServerStatus(
        name = config.name,
        state = state,
        connected = state == McpClientState.CONNECTED,
        tools = tools.size,
        resources = resources.size,
        prompts = prompts.size,
        lastError = lastError,
        lastConnectedAtMillis = lastConnectedAtMillis,
        reconnectAttempts = reconnectAttempts,
        circuitOpen = circuitBreaker.isOpen(),
        transport = if (config.isHttp) if (config.isSse) "sse" else "streamable-http" else "stdio",
        protocolVersion = protocolVersion,
    )

    // ── Connect / handshake ──────────────────────────────────────────

    /**
     * Connect karo — asal `_mcp_connect` + `_mcp_initialize`.
     * Mode (asal `McpProtocolMode`):
     * - AUTO: legacy initialize pehle; modern-reject par stateless.
     * - STATELESS: stateless initialize pehle; fail par ek legacy retry.
     * - LEGACY: sirf legacy initialize.
     */
    suspend fun connect(): Boolean {
        if (state == McpClientState.CONNECTED) return true
        state = McpClientState.CONNECTING
        lastError = null
        return try {
            if (transport is StreamableHttpMcpTransport) {
                transport.preflight()
            }
            val ok = when (resolveProtocolMode(config)) {
                McpProtocolMode.AUTO -> {
                    var done = initializeHandshake(LATEST_PROTOCOL_VERSION)
                    if (!done && lastError?.let { isHandshakeRejectedAsModern(McpError(it)) } == true) {
                        lastError = null
                        done = initializeHandshake(STATELESS_PROTOCOL_VERSION)
                    }
                    done
                }
                McpProtocolMode.STATELESS -> {
                    var done = initializeHandshake(STATELESS_PROTOCOL_VERSION)
                    if (!done) {
                        lastError = null
                        done = initializeHandshake(LATEST_PROTOCOL_VERSION)
                    }
                    done
                }
                McpProtocolMode.LEGACY -> initializeHandshake(LATEST_PROTOCOL_VERSION)
            }
            if (!ok) {
                state = McpClientState.FAILED
                return false
            }
            discover()
            registerTools()
            state = McpClientState.CONNECTED
            lastConnectedAtMillis = System.currentTimeMillis()
            circuitBreaker.recordSuccess()
            reconnectAttempts = 0
            startKeepalive()
            true
        } catch (e: Exception) {
            lastError = sanitizeError(formatConnectError(e))
            state = McpClientState.FAILED
            circuitBreaker.recordFailure()
            false
        }
    }

    private suspend fun initializeHandshake(offeredVersion: String): Boolean {
        val samplingConfig = parseSamplingConfig(config.sampling)
        val elicitationConfig = parseElicitationConfig(config.elicitation)
        val params = mcpInitializeParams(
            protocolVersion = offeredVersion,
            clientInfo = McpClientInfo(),
            sampling = samplingConfig.enabled,
            elicitation = elicitationConfig.enabled,
        )
        val request = mcpBuildRequest(nextId(), "initialize", params)
        val result = sendWithAuth(request) ?: return false
        val response = mcpParseResponse(result.bodyText)
        if (response == null) {
            lastError = "MCP initialize: invalid JSON-RPC response from ${config.name}"
            return false
        }
        if (response.isError) {
            lastError = "MCP initialize rejected by ${config.name}: " +
                (response.errorMessage ?: "code ${response.errorCode}")
            if (response.errorCode == JSONRPC_UNSUPPORTED_PROTOCOL_VERSION) {
                lastError = "unsupported protocol version from the server"
            }
            return false
        }
        val initResult = mcpParseInitializeResult(response.result)
        if (initResult == null) {
            lastError = "MCP initialize: invalid result from ${config.name}"
            return false
        }
        protocolVersion = initResult.protocolVersion
        sessionId = result.header(MCP_SESSION_ID_HEADER)
            ?: extractSessionIdFromHeaders(result.headers)
        // `notifications/initialized` — stateless me bhi bhejo (asal waisa hi).
        try {
            transport.notify(mcpBuildNotification("notifications/initialized"), sessionId)
        } catch (e: Exception) {
            // Notification fail = fatal nahi.
        }
        return true
    }

    /** Ek JSON-RPC request bhejo — 401 par OAuth refresh/retry (asal `handle_401`). */
    private suspend fun sendWithAuth(request: String): McpHttpResult? {
        return try {
            transport.request(request, sessionId)
        } catch (e: McpError) {
            if (e.httpStatus == 401 && config.auth == McpAuthKind.OAUTH && !handled401) {
                handled401 = true
                val refreshed = tryRefreshToken()
                if (refreshed != null) {
                    oauthToken = refreshed
                    tokenStore?.save(config.name, refreshed)
                    return try {
                        transport.request(request, sessionId)
                    } catch (e2: Exception) {
                        lastError = sanitizeError(e2.message ?: "MCP request failed after refresh")
                        null
                    }
                }
                tokenStore?.clear(config.name)
                lastError = "OAuth token rejected by ${config.name} — re-authorization required"
                null
            } else {
                lastError = sanitizeError(e.message ?: "MCP request failed")
                null
            }
        } catch (e: Exception) {
            lastError = sanitizeError(e.message ?: "MCP request failed")
            null
        }
    }

    /** Refresh token se naya access token lo (asal `_refresh_access_token`). */
    private suspend fun tryRefreshToken(): McpOAuthToken? {
        val stored = tokenStore?.load(config.name) ?: oauthToken ?: return null
        val refresh = stored.refreshToken ?: return null
        val tokenUrl = stored.tokenUrl ?: oauthMetadata?.tokenEndpoint ?: return null
        val clientId = stored.clientId ?: config.oauth?.clientId ?: return null
        val formBuilder = FormBody.Builder()
        for ((k, v) in buildRefreshBody(refresh, clientId, stored.scope, stored.clientSecret)) {
            formBuilder.add(k, v)
        }
        val client = httpClient ?: StreamableHttpMcpTransport.buildClient(
            McpTransportConfig(url = tokenUrl),
        )
        val request = Request.Builder().url(tokenUrl).post(formBuilder.build()).build()
        return try {
            withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) return@withContext null
                    val json = clientJson.parseToJsonElement(body).jsonObject
                    val parsed = parseTokenResponse(json)
                    parsed.copy(
                        clientId = clientId,
                        clientSecret = stored.clientSecret,
                        tokenUrl = tokenUrl,
                        refreshToken = parsed.refreshToken ?: refresh,
                    )
                }
            }
        } catch (e: Exception) {
            lastError = sanitizeError(e.message ?: "token refresh failed")
            null
        }
    }

    // ── Discovery ────────────────────────────────────────────────────

    /**
     * Discover karo — asal `_mcp_discover`: `tools/list`,
     * `resources/list`, `prompts/list` (capability ke hisab se).
     * Cache hit ho toh tools wahi se (lazy: pehle call par connect).
     */
    suspend fun discover() {
        // Schema cache — lazy mode me pehle yahi.
        val cached = schemaCache?.load(config)
        if (cached != null && config.lazy) {
            applyDiscovered(cached.tools, cached.resources, cached.prompts)
            return
        }
        val listedTools = listTools()
        val listedResources = if (config.toolsResources) listResources() else emptyList()
        val listedPrompts = if (config.toolsPrompts) listPrompts() else emptyList()
        applyDiscovered(listedTools, listedResources, listedPrompts)
        schemaCache?.save(
            config,
            McpCachedSchema(
                fingerprint = schemaCacheFingerprint(config),
                tools = listedTools,
                resources = listedResources,
                prompts = listedPrompts,
            ),
        )
    }

    private fun applyDiscovered(
        newTools: List<McpToolInfo>,
        newResources: List<McpResourceInfo>,
        newPrompts: List<McpPromptInfo>,
    ) {
        tools.clear()
        for (tool in newTools) {
            if (config.allowsTool(tool.name)) tools[tool.name] = tool
        }
        resources.clear()
        resources.addAll(newResources)
        prompts.clear()
        prompts.addAll(newPrompts)
    }

    private suspend fun listTools(): List<McpToolInfo> {
        val request = mcpBuildRequest(nextId(), "tools/list", buildJsonObject { })
        val result = sendWithAuth(request) ?: return emptyList()
        val response = mcpParseResponse(result.bodyText) ?: return emptyList()
        if (response.isError) return emptyList()
        return mcpParseTools(response.result)
    }

    private suspend fun listResources(): List<McpResourceInfo> {
        val request = mcpBuildRequest(nextId(), "resources/list", buildJsonObject { })
        val result = sendWithAuth(request) ?: return emptyList()
        val response = mcpParseResponse(result.bodyText) ?: return emptyList()
        if (response.isError) return emptyList()
        return mcpParseResources(response.result)
    }

    private suspend fun listPrompts(): List<McpPromptInfo> {
        val request = mcpBuildRequest(nextId(), "prompts/list", buildJsonObject { })
        val result = sendWithAuth(request) ?: return emptyList()
        val response = mcpParseResponse(result.bodyText) ?: return emptyList()
        if (response.isError) return emptyList()
        return mcpParsePrompts(response.result)
    }

    // ── Registration ─────────────────────────────────────────────────

    /** Tools registry me register karo (asal `_register_mcp_tools`). */
    fun registerTools() {
        unregisterTools()
        for ((_, tool) in tools) {
            val schema = convertMcpSchema(config.name, tool)
            val registryName = schema["name"]?.jsonPrimitive?.contentOrNull ?: continue
            registry.registerTool(schema) { _ ->
                // Registry handler sync hai — callTool suspend hai, isliye
                // gateway async adapter se call hota hai (pending wiring).
                toolErrorJson("MCP tool $registryName: use async callTool via McpClient")
            }
            registeredNames.add(registryName)
        }
        // Utility tools (resources/prompts) — capability ke hisab se.
        if (config.toolsResources || config.toolsPrompts) {
            for (spec in buildUtilitySchemas(config.name)) {
                val capability = UTILITY_CAPABILITY_ATTRS[spec.handlerKey] ?: continue
                if (capability == "resources" && !config.toolsResources) continue
                if (capability == "prompts" && !config.toolsPrompts) continue
                val schema = utilityToolSchema(config.name, spec)
                val registryName = schema["name"]?.jsonPrimitive?.contentOrNull ?: continue
                registry.registerTool(schema) { _ ->
                    toolErrorJson("MCP utility ${spec.handlerKey}: use async callTool via McpClient")
                }
                registeredNames.add(registryName)
            }
        }
    }

    fun unregisterTools() {
        for (name in registeredNames) registry.unregisterTool(name)
        registeredNames.clear()
    }

    // ── Tool call ────────────────────────────────────────────────────

    /**
     * Tool chalao — asal `_mcp_call_tool`: trust gate → `tools/call` →
     * render. `args` registry schema ke hisab se (registry naam se).
     */
    suspend fun callTool(registryName: String, args: JsonObject): String {
        val tool = tools.values.firstOrNull {
            mcpPrefixedToolName(config.name, it.name) == registryName
        }
        if (tool == null) {
            // Utility tool?
            return callUtilityTool(registryName, args)
        }
        if (!mcpTrustGateAllows(config, tool, approved = false)) {
            val approved = callbacks.requestApproval(config.name, tool.name, args)
            if (!approved) {
                return toolErrorJson(
                    "MCP tool '${tool.name}' on untrusted server '${config.name}' " +
                        "requires approval — write-capable tools are gated"
                )
            }
        }
        val request = mcpBuildRequest(
            nextId(), "tools/call",
            buildJsonObject {
                put("name", tool.name)
                put("arguments", args)
            },
        )
        val result = sendWithAuth(request)
            ?: return toolErrorJson(lastError ?: "MCP tool call failed")
        val response = mcpParseResponse(result.bodyText)
            ?: return toolErrorJson("MCP tool call returned invalid JSON-RPC response")
        if (response.isError) {
            return toolErrorJson(
                "MCP tool '${tool.name}' failed: ${response.errorMessage ?: "code ${response.errorCode}"}"
            )
        }
        val callResult = mcpParseCallToolResult(response.result)
            ?: return toolErrorJson("MCP tool call returned no result")
        val images = mutableListOf<String>()
        val rendered = renderCallToolResult(callResult, config.name, mediaCache, images)
        if (images.isNotEmpty()) callbacks.onImages(config.name, images)
        circuitBreaker.recordSuccess()
        return rendered
    }

    /** Utility tool call — `resources/list` / `read_resource` / prompts. */
    private suspend fun callUtilityTool(registryName: String, args: JsonObject): String {
        val handlerKey = registryName.removePrefix(MCP_TOOL_NAME_PREFIX)
            .substringAfter("__", "")
        return when (handlerKey) {
            "list_resources" -> {
                val list = resources.map { res ->
                    buildJsonObject {
                        put("uri", res.uri)
                        put("name", res.name)
                        if (res.description != null) put("description", res.description)
                        if (res.mimeType != null) put("mimeType", res.mimeType)
                    }
                }
                toolOkJson(clientJson.encodeToString(JsonElement.serializer(), JsonArray(list)))
            }
            "read_resource" -> {
                val uri = args["uri"]?.jsonPrimitive?.contentOrNull ?: ""
                val request = mcpBuildRequest(
                    nextId(), "resources/read",
                    buildJsonObject { put("uri", uri) },
                )
                val result = sendWithAuth(request)
                    ?: return toolErrorJson(lastError ?: "read_resource failed")
                val response = mcpParseResponse(result.bodyText)
                    ?: return toolErrorJson("read_resource returned invalid response")
                if (response.isError) {
                    return toolErrorJson(response.errorMessage ?: "read_resource failed")
                }
                val contents = (response.result as? JsonObject)?.get("contents") as? JsonArray
                val rendered = contents?.mapNotNull { el ->
                    val c = el as? JsonObject ?: return@mapNotNull null
                    c["text"]?.jsonPrimitive?.contentOrNull
                        ?: c["blob"]?.jsonPrimitive?.contentOrNull
                }?.joinToString("\n") ?: ""
                toolOkJson(rendered)
            }
            "list_prompts" -> {
                val list = prompts.map { p ->
                    buildJsonObject {
                        put("name", p.name)
                        if (p.description != null) put("description", p.description)
                    }
                }
                toolOkJson(clientJson.encodeToString(JsonElement.serializer(), JsonArray(list)))
            }
            "get_prompt" -> {
                val name = args["name"]?.jsonPrimitive?.contentOrNull ?: ""
                val promptArgs = (args["arguments"] as? JsonObject) ?: buildJsonObject { }
                val request = mcpBuildRequest(
                    nextId(), "prompts/get",
                    buildJsonObject {
                        put("name", name)
                        put("arguments", promptArgs)
                    },
                )
                val result = sendWithAuth(request)
                    ?: return toolErrorJson(lastError ?: "get_prompt failed")
                val response = mcpParseResponse(result.bodyText)
                    ?: return toolErrorJson("get_prompt returned invalid response")
                if (response.isError) {
                    return toolErrorJson(response.errorMessage ?: "get_prompt failed")
                }
                val messages = (response.result as? JsonObject)?.get("messages")
                toolOkJson(
                    clientJson.encodeToString(
                        JsonElement.serializer(),
                        messages ?: JsonPrimitive(""),
                    )
                )
            }
            else -> toolErrorJson("Unknown MCP tool: $registryName")
        }
    }

    // ── Keepalive / ping ─────────────────────────────────────────────

    /** Ping — asal `_mcp_ping`: -32601 latch → `tools/list` se recover. */
    suspend fun ping(): Boolean {
        val request = mcpBuildRequest(nextId(), "ping", buildJsonObject { })
        val result = try {
            transport.request(request, sessionId)
        } catch (e: Exception) {
            return false
        }
        val response = mcpParseResponse(result.bodyText) ?: return false
        if (response.isError) {
            if (response.errorCode == JSONRPC_METHOD_NOT_FOUND) {
                if (!pingLatchedToListTools) {
                    pingLatchedToListTools = true
                    listTools()
                }
                return true
            }
            return false
        }
        return true
    }

    /** Keepalive loop — asal `_mcp_keepalive_loop` (default 180s, floor 5s). */
    fun startKeepalive() {
        val jobScope = scope ?: return
        keepaliveJob?.cancel()
        val intervalSeconds = (config.keepaliveInterval ?: DEFAULT_KEEPALIVE_INTERVAL_SECONDS)
            .coerceAtLeast(MIN_KEEPALIVE_INTERVAL_SECONDS)
        keepaliveJob = jobScope.launch {
            while (isActive && state == McpClientState.CONNECTED) {
                delay((intervalSeconds * 1000).toLong())
                if (!isActive) break
                val ok = ping()
                if (!ok) {
                    callbacks.onEvent(config.name, "MCP keepalive ping failed — reconnecting")
                    reconnect()
                    break
                }
            }
        }
    }

    // ── Reconnect / recovery ladder ───────────────────────────────────

    /**
     * Reconnect — asal `_mcp_reconnect` + `_mcp_recovery_ladder`:
     * circuit open ho toh park; warna backoff ke saath 5 tries, phir park
     * (300s self-probe).
     */
    suspend fun reconnect() {
        if (state == McpClientState.STOPPED) return
        state = McpClientState.RECONNECTING
        if (circuitBreaker.isOpen()) {
            park()
            return
        }
        var attempt = 0
        while (attempt < 5) {
            val waitSeconds = mcpBackoffSeconds(attempt)
            delay((waitSeconds * 1000).toLong())
            attempt++
            reconnectAttempts = attempt
            if (connect()) return
            circuitBreaker.recordFailure()
            if (classifyMcpFailure(Exception(lastError ?: "")) == McpFailureClass.PERMANENT) {
                park()
                return
            }
        }
        park()
    }

    /** Park — asal parked state: 300s baad self-probe (caller `connect()` dobara). */
    fun park() {
        state = McpClientState.PARKED
        keepaliveJob?.cancel()
        callbacks.onEvent(
            config.name,
            "MCP server parked after failed reconnects — will self-probe in 300s",
        )
    }

    /** Stop — unregister + transport close (asal `_mcp_stop`). */
    fun stop() {
        keepaliveJob?.cancel()
        unregisterTools()
        transport.close()
        state = McpClientState.STOPPED
    }

    /** Health — asal `_mcp_server_health` (connect check, bina register ke). */
    suspend fun healthCheck(): Pair<Boolean, String> {
        return when (transport) {
            is StreamableHttpMcpTransport -> {
                // Preflight hi health hai (asal `_run_http_connect_check`).
                val ok = transport.preflight()
                ok to if (ok) "reachable" else "unreachable"
            }
            else -> false to "unsupported transport for health check"
        }
    }
}

/** Config se protocol mode resolve karo (asal `_resolve_protocol_mode`). */
fun resolveProtocolMode(config: McpServerConfig): McpProtocolMode {
    return config.protocol
}
