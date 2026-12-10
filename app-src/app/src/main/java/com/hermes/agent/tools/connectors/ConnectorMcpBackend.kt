package com.hermes.agent.tools.connectors

import com.hermes.agent.mcp.LegacySseMcpTransport
import com.hermes.agent.mcp.McpAuthKind
import com.hermes.agent.mcp.McpCatalog
import com.hermes.agent.mcp.McpCatalogEntry
import com.hermes.agent.mcp.McpClient
import com.hermes.agent.mcp.McpOAuthMetadata
import com.hermes.agent.mcp.McpOAuthToken
import com.hermes.agent.mcp.McpServerConfig
import com.hermes.agent.mcp.McpTokenStore
import com.hermes.agent.mcp.McpTransportConfig
import com.hermes.agent.mcp.NoOpMcpToolRegistry
import com.hermes.agent.mcp.StreamableHttpMcpTransport
import com.hermes.agent.mcp.buildAuthorizationUrl
import com.hermes.agent.mcp.buildCodeExchangeBody
import com.hermes.agent.mcp.buildDynamicClientRegistrationBody
import com.hermes.agent.mcp.codeChallenge
import com.hermes.agent.mcp.interpolateEnvVarsDeep
import com.hermes.agent.mcp.isDynamicClientRegistrationSupported
import com.hermes.agent.mcp.loopbackRedirectUri
import com.hermes.agent.mcp.metadataUrls
import com.hermes.agent.mcp.newCodeVerifier
import com.hermes.agent.mcp.newOAuthState
import com.hermes.agent.mcp.parseDynamicClientRegistration
import com.hermes.agent.mcp.parseMcpServerConfig
import com.hermes.agent.mcp.parseOAuthMetadata
import com.hermes.agent.mcp.parseTokenResponse
import com.hermes.agent.mcp.requireRenderedRemote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * MCP backend — PARITY_LIST §6a `manage_connections` ke MCP actions
 * (install / enable / authorize) ke peeche ka asal kaam.
 *
 * Asal roop: `tools/connectors/mcp.py` ka `_CatalogBackend` (catalog,
 * installer, OAuth shuru karne wala) + `tools/connectors/mcp_oauth.py`
 * ka `start` / `OAuthAttempt`. Android roop ke faisle:
 *
 * - **Catalog asal wala hi hai** — §13 ka `McpCatalog` (65 entries,
 *   manifest se bana data). Config `mcp_servers` block bhi §13 ke
 *   `McpCatalog.installConfig` se banta hai (asal `card_install_config`).
 * - **Config store seam hai** — asal `load_config` / `save_config`
 *   (poora tree, lock ke saath) ka roop [McpServerConfigStore] hai;
 *   [HermesConfigMcpServerStore] use app ke kendriya config se
 *   jodta hai (sirf lambdas se, taaki yeh file config package par
 *   seedha nirbhar na ho).
 * - **Secrets sirf [McpSecretStore] se** — value kabhi is file se
 *   bahar nahi jata; sirf "hai / nahi hai" aur save hota hai. Asal
 *   `.env` ki jagah app ka secret store hai.
 * - **Probe = asal `_probe_single_server`** — §13 ke `McpClient` se
 *   ek temporary connection: connect + tools/list. Stdio transport
 *   Android par hai hi nahi (§13 ka faisla), isliye stdio entry ka
 *   install/authorize saaf mana hota hai — jhoothi kamyabi nahi.
 * - **OAuth = asal `mcp_oauth.start`** — metadata discovery, dynamic
 *   client registration (server de toh), PKCE, loopback receiver
 *   (phone par browser bhi isi device par hai, isliye 127.0.0.1
 *   callback asal jaisa hi chalta hai), token exchange, token store
 *   me save, phir probe. Install wala OAuth config + env sirf token
 *   milne par commit karta hai (asal `on_commit`).
 * - **Register = probe ka roop** — asal `_register_connected` server
 *   ko live registry me jodta hai; Android par §13 ke clients ki
 *   HermesApp wiring abhi baaki hai, isliye yaha register ka matlab
 *   hai saved config se dobara probe karke callable tool naam
 *   ginana. Wiring aane par yahi seam live client se jud jayega.
 */

/** Backend ki galti — sandesh seedha model ko dikhta hai (asal ke ValueError/RuntimeError jaisa). */
class McpBackendException(message: String) : Exception(message)

/** Ek OAuth attempt ki taaza haalat — asal `OAuthAttempt.poll()` ka aakaar. */
data class McpAttemptPoll(
    /** "pending" / "approved" / "error" */
    val status: String,
    val error: String = "",
    val tools: List<String> = emptyList(),
    val discoveryError: String = ""
)

/** Chal raha OAuth attempt — asal `OAuthAttempt` (auth_url + poll). */
interface McpOAuthAttempt {
    val authUrl: String
    val detail: String
    fun poll(): McpAttemptPoll
}

/**
 * `mcp_servers` config ka store — asal `hermes_cli.config` ke
 * load/save (poora block ek saath, taaki read-modify-write atke nahi).
 */
interface McpServerConfigStore {
    /** Ek server ka saved block; na ho toh null. */
    fun serverBlock(name: String): JsonObject?

    /** Configured server naam (asal `installed_servers`). */
    fun configuredNames(): Set<String>

    /** Ek server ka block likho (asal `_save_mcp_server`). */
    fun saveServer(name: String, block: JsonObject)

    /** `enabled` flip karo; server na ho toh false. */
    fun setEnabled(name: String, enabled: Boolean): Boolean
}

/**
 * [McpServerConfigStore] ka HermesConfig wala roop — `mcp_servers`
 * poora object padh/likh kar (asal load_config/save_config jaisa).
 * `writeServers` ki galti (config mana kare) aage phenki jati hai.
 */
class HermesConfigMcpServerStore(
    private val readServers: () -> JsonObject,
    private val writeServers: (JsonObject) -> Unit
) : McpServerConfigStore {
    private val lock = Any()

    override fun serverBlock(name: String): JsonObject? =
        readServers()[name] as? JsonObject

    override fun configuredNames(): Set<String> = readServers().keys

    override fun saveServer(name: String, block: JsonObject) {
        synchronized(lock) {
            val current = readServers()
            val next = buildJsonObject {
                for ((k, v) in current) put(k, v)
                put(name, block)
            }
            writeServers(next)
        }
    }

    override fun setEnabled(name: String, enabled: Boolean): Boolean {
        synchronized(lock) {
            val current = readServers()
            val block = current[name] as? JsonObject ?: return false
            val nextBlock = buildJsonObject {
                for ((k, v) in block) {
                    if (k != "enabled") put(k, v)
                }
                put("enabled", enabled)
            }
            val next = buildJsonObject {
                for ((k, v) in current) put(k, v)
                put(name, nextBlock)
            }
            writeServers(next)
            return true
        }
    }
}

/** Env/secret values ka store — asal `.env` + secret scope ka Android roop. */
interface McpSecretStore {
    /** Value hai ya nahi — install ki jaanch sirf maujoodgi dekhti hai. */
    fun value(name: String): String?

    /** Value save karo (sirf install ke commit par). */
    fun save(name: String, value: String)
}

/** Test / wiring-se-pehle wala memory store. */
class InMemoryMcpSecretStore : McpSecretStore {
    private val values = LinkedHashMap<String, String>()

    override fun value(name: String): String? = values[name]

    override fun save(name: String, value: String) {
        values[name] = value
    }
}

/** Probe ka natija — callable tool naam + sirf-discovery ki galti. */
data class McpProbeOutcome(
    val tools: List<String>,
    /** Server juda par tools nahi mile — asal `discovery_error`. */
    val discoveryError: String = ""
)

/** Ek server ko probe karne wala seam — asal `_probe_single_server`. */
interface McpProber {
    /**
     * Connect + initialize + tools/list. Connect/initialize fail ho
     * toh [McpBackendException] (kuch save nahi hota); sirf tool
     * discovery fail ho toh [McpProbeOutcome.discoveryError].
     */
    suspend fun probe(config: McpServerConfig, tokenStore: McpTokenStore?): McpProbeOutcome
}

/** [McpProber] ka asal roop — §13 `McpClient` se temporary connection. */
class McpClientProber(
    private val httpClient: OkHttpClient? = null
) : McpProber {
    override suspend fun probe(config: McpServerConfig, tokenStore: McpTokenStore?): McpProbeOutcome {
        if (!config.isHttp) {
            throw McpBackendException(
                "'${config.name}' is a stdio server: this phone has no stdio MCP transport, " +
                    "so the server cannot be probed or run here."
            )
        }
        val rendered = requireRenderedRemote(config)
        val transportConfig = McpTransportConfig(
            url = rendered.url ?: "",
            headers = rendered.headers,
            sslVerify = rendered.sslVerify,
            skipPreflight = rendered.skipPreflight,
            strictRedirectHeaders = rendered.strictRedirectHeaders
        )
        val transport = if (rendered.isSse) {
            LegacySseMcpTransport(transportConfig, httpClient)
        } else {
            StreamableHttpMcpTransport(transportConfig, httpClient)
        }
        val registry = NoOpMcpToolRegistry()
        val client = McpClient(
            config = rendered,
            transport = transport,
            registry = registry,
            tokenStore = tokenStore,
            httpClient = httpClient
        )
        try {
            if (!client.connect()) {
                throw McpBackendException(
                    client.lastError ?: "could not connect to '${config.name}'"
                )
            }
            client.discover()
            client.registerTools()
            val tools = registry.names().sorted()
            val discoveryError = if (tools.isEmpty()) client.lastError ?: "" else ""
            return McpProbeOutcome(tools, discoveryError)
        } finally {
            transport.close()
        }
    }
}

/**
 * OAuth flow shuru karne wala seam — asal `mcp_oauth.start`.
 * `onCommit` token milte hi chalta hai (install ka config + env
 * tabhi save hota hai, pehle kabhi nahi).
 */
interface McpOAuthFlowStarter {
    suspend fun start(
        serverName: String,
        config: McpServerConfig,
        onCommit: (() -> Unit)?
    ): McpOAuthAttempt
}

/**
 * [McpOAuthFlowStarter] ka asal roop — loopback callback receiver
 * ke saath (asal `mcp_oauth.py` ka `_start_loopback_receiver` roop;
 * phone ka browser isi device par hai, isliye callback 127.0.0.1
 * par hi aata hai). Saved token pehle se kaam ka ho toh browser
 * kadam hi nahi hota (asal `_reuse_saved_authorization`).
 */
class LoopbackMcpOAuthFlowStarter(
    private val tokenStore: McpTokenStore,
    private val prober: McpProber,
    httpClient: OkHttpClient? = null
) : McpOAuthFlowStarter {

    private val httpClient: OkHttpClient by lazy {
        httpClient ?: OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    private class LoopbackAttempt(
        override val authUrl: String,
        override val detail: String = ""
    ) : McpOAuthAttempt {
        @Volatile
        private var snapshot: McpAttemptPoll = McpAttemptPoll(status = "pending")

        override fun poll(): McpAttemptPoll = snapshot

        fun markApproved(tools: List<String>, discoveryError: String) {
            snapshot = McpAttemptPoll(
                status = "approved",
                tools = tools,
                discoveryError = discoveryError
            )
        }

        fun markError(message: String) {
            snapshot = McpAttemptPoll(status = "error", error = message)
        }
    }

    override suspend fun start(
        serverName: String,
        config: McpServerConfig,
        onCommit: (() -> Unit)?
    ): McpOAuthAttempt {
        val url = config.url
            ?: throw McpBackendException("'$serverName' is a stdio server: it takes env keys, not OAuth")
        // Saved authorization pehle — asal ka reuse rasta: browser
        // kadam nahi, commit + probe seedha.
        val saved = tokenStore.load(serverName)
        if (saved != null && !saved.isExpired()) {
            onCommit?.invoke()
            val outcome = prober.probe(config, tokenStore)
            return LoopbackAttempt(authUrl = "").apply {
                markApproved(outcome.tools, outcome.discoveryError)
            }
        }
        val metadata = discoverMetadata(url)
            ?: throw McpBackendException(
                "could not discover OAuth metadata for '$serverName' at $url"
            )
        val authorizeUrl = metadata.authorizationEndpoint
            ?: throw McpBackendException(
                "the OAuth metadata for '$serverName' names no authorization endpoint"
            )
        val tokenUrl = metadata.tokenEndpoint
            ?: throw McpBackendException(
                "the OAuth metadata for '$serverName' names no token endpoint"
            )
        // Redirect pehle tay hota hai — DCR ko wahi URI chahiye.
        val pinnedPort = config.oauth?.redirectPort
        val pinnedHost = config.oauth?.redirectHost ?: "127.0.0.1"
        val serverSocket = withContext(Dispatchers.IO) {
            if (pinnedPort != null) {
                ServerSocket(pinnedPort, 1, InetAddress.getByName(pinnedHost))
            } else {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            }
        }
        val redirectUri = if (pinnedPort != null) {
            loopbackRedirectUri(pinnedHost, pinnedPort, "/callback")
        } else {
            loopbackRedirectUri("127.0.0.1", serverSocket.localPort, "/callback")
        }
        var clientId = config.oauth?.clientId ?: saved?.clientId
        var clientSecret = config.oauth?.clientSecret ?: saved?.clientSecret
        if (clientId.isNullOrBlank()) {
            if (!isDynamicClientRegistrationSupported(metadata)) {
                serverSocket.close()
                throw McpBackendException(
                    "'$serverName' does not support dynamic client registration and no OAuth " +
                        "client_id is configured — this provider may require a manually-registered " +
                        "OAuth client."
                )
            }
            val registered = registerClient(metadata, redirectUri, serverName, config.oauth?.scope)
            clientId = registered.first
            clientSecret = registered.second
            if (clientId.isBlank()) {
                serverSocket.close()
                throw McpBackendException(
                    "dynamic client registration for '$serverName' returned no client_id"
                )
            }
        }
        val scope = config.oauth?.scope
            ?: metadata.scopesSupported.takeIf { it.isNotEmpty() }?.joinToString(" ")
        val state = newOAuthState()
        val verifier = newCodeVerifier()
        val authUrl = buildAuthorizationUrl(
            authorizeUrl, clientId, redirectUri, scope, state, codeChallenge(verifier)
        )
        val attempt = LoopbackAttempt(authUrl = authUrl)
        val previousToken = saved
        val worker = Thread {
            runCallback(
                serverSocket = serverSocket,
                serverName = serverName,
                config = config,
                tokenUrl = tokenUrl,
                clientId = clientId,
                clientSecret = clientSecret,
                redirectUri = redirectUri,
                state = state,
                verifier = verifier,
                previousToken = previousToken,
                onCommit = onCommit,
                attempt = attempt
            )
        }
        worker.isDaemon = true
        worker.name = "mcp-oauth-$serverName"
        worker.start()
        return attempt
    }

    /** Metadata discovery — PRM pehle, phir authorization-server wale URL (asal `metadataUrls`). */
    private suspend fun discoverMetadata(serverUrl: String): McpOAuthMetadata? =
        withContext(Dispatchers.IO) {
            val candidates = metadataUrls(serverUrl, serverUrl)
            var fallback: McpOAuthMetadata? = null
            for (candidate in candidates) {
                val parsed = fetchMetadata(candidate) ?: continue
                if (parsed.authorizationEndpoint != null) return@withContext parsed
                if (fallback == null) fallback = parsed
                // PRM ne sirf authorization servers ginaye — unke AS metadata bhi dekho.
                for (issuer in parsed.authorizationServers) {
                    val asMetadata = fetchMetadata(
                        issuer.trimEnd('/') + "/.well-known/oauth-authorization-server"
                    )
                    if (asMetadata?.authorizationEndpoint != null) return@withContext asMetadata
                    if (fallback == null && asMetadata != null) fallback = asMetadata
                }
            }
            fallback
        }

    private fun fetchMetadata(url: String): McpOAuthMetadata? {
        return try {
            val request = Request.Builder().url(url).header("Accept", "application/json").build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val parsed = json.parseToJsonElement(body) as? JsonObject ?: return null
                parseOAuthMetadata(parsed)
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun registerClient(
        metadata: McpOAuthMetadata,
        redirectUri: String,
        serverName: String,
        scope: String?
    ): Pair<String, String?> = withContext(Dispatchers.IO) {
        val endpoint = metadata.registrationEndpoint
            ?: throw McpBackendException(
                "the OAuth metadata for '$serverName' names no registration endpoint"
            )
        val body = buildDynamicClientRegistrationBody(
            redirectUris = listOf(redirectUri),
            clientName = "Hermes ($serverName)",
            scope = scope
        )
        val request = Request.Builder()
            .url(endpoint)
            .header("Content-Type", "application/json")
            .post(
                json.encodeToString(JsonObject.serializer(), body)
                    .toRequestBody("application/json".toMediaType())
            )
            .build()
        httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw McpBackendException(
                    "dynamic client registration for '$serverName' failed: HTTP ${response.code}"
                )
            }
            val parsed = json.parseToJsonElement(text) as? JsonObject
                ?: throw McpBackendException(
                    "dynamic client registration for '$serverName' returned an unreadable response"
                )
            parseDynamicClientRegistration(parsed)
        }
    }

    /**
     * Ek callback ka intezaar + token exchange + commit + probe.
     * Fail ho toh purana token wapas (asal `probe_with_rollback`
     * ka snapshot niyam): is koshish ka aadha grant nahi bachta.
     */
    private fun runCallback(
        serverSocket: ServerSocket,
        serverName: String,
        config: McpServerConfig,
        tokenUrl: String,
        clientId: String,
        clientSecret: String?,
        redirectUri: String,
        state: String,
        verifier: String,
        previousToken: McpOAuthToken?,
        onCommit: (() -> Unit)?,
        attempt: LoopbackAttempt
    ) {
        try {
            serverSocket.soTimeout = CALLBACK_TIMEOUT_MS
            val params = acceptCallback(serverSocket)
            if (params == null) {
                attempt.markError("the authorization callback was not readable")
                return
            }
            val errorParam = params["error"]
            if (!errorParam.isNullOrBlank()) {
                attempt.markError(params["error_description"] ?: errorParam)
                return
            }
            if (params["state"] != state) {
                attempt.markError("the OAuth callback state did not match; the attempt was dropped")
                return
            }
            val code = params["code"]
            if (code.isNullOrBlank()) {
                attempt.markError("the OAuth callback carried no authorization code")
                return
            }
            val token = exchangeCode(
                tokenUrl, code, redirectUri, clientId, verifier, clientSecret, serverName
            )
            tokenStore.save(serverName, token)
            try {
                onCommit?.invoke()
                val outcome = runBlocking { prober.probe(config, tokenStore) }
                attempt.markApproved(outcome.tools, outcome.discoveryError)
            } catch (e: Exception) {
                // Commit ke baad ki probe galti — asal me bhi grant
                // bacha rehta hai jab initialize ho chuka ho; yaha
                // probe hi initialize hai, isliye rollback.
                if (previousToken != null) {
                    tokenStore.save(serverName, previousToken)
                } else {
                    tokenStore.clear(serverName)
                }
                attempt.markError(e.message ?: "the authorization probe failed")
            }
        } catch (e: Exception) {
            attempt.markError(e.message ?: "the authorization flow failed")
        } finally {
            try {
                serverSocket.close()
            } catch (e: Exception) {
                // Band karna fail — koi asar nahi.
            }
        }
    }

    /** Ek HTTP request padho, chhota jawab do, query params lautao. */
    private fun acceptCallback(serverSocket: ServerSocket): Map<String, String>? {
        serverSocket.accept().use { socket ->
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val body = "<h1>Authorization received</h1>" +
                "<p>You can close this tab and return to Hermes.</p>"
            val response = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n$body"
            socket.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val target = requestLine.split(" ").getOrNull(1) ?: return null
            val query = target.substringAfter('?', "")
            if (query.isEmpty()) return emptyMap()
            val params = LinkedHashMap<String, String>()
            for (pair in query.split("&")) {
                if (pair.isEmpty()) continue
                val key = URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8.name())
                val value = URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8.name())
                params[key] = value
            }
            return params
        }
    }

    private fun exchangeCode(
        tokenUrl: String,
        code: String,
        redirectUri: String,
        clientId: String,
        verifier: String,
        clientSecret: String?,
        serverName: String
    ): McpOAuthToken {
        val form = buildCodeExchangeBody(code, redirectUri, clientId, verifier, clientSecret)
        val bodyBuilder = FormBody.Builder()
        for ((k, v) in form) bodyBuilder.add(k, v)
        val request = Request.Builder()
            .url(tokenUrl)
            .header("Accept", "application/json")
            .post(bodyBuilder.build())
            .build()
        httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw McpBackendException(
                    "the token exchange for '$serverName' failed: HTTP ${response.code}"
                )
            }
            val parsed = json.parseToJsonElement(text) as? JsonObject
                ?: throw McpBackendException(
                    "the token response for '$serverName' was unreadable"
                )
            val token = parseTokenResponse(parsed)
            return token.copy(clientId = clientId, clientSecret = clientSecret, tokenUrl = tokenUrl)
        }
    }

    companion object {
        /** Callback ka intezaar — operation ki deadline (300s) ke barabar. */
        const val CALLBACK_TIMEOUT_MS: Int = 300_000
    }
}

/** Engine jisse baat karta hai — asal `_CatalogBackend` ka aakaar. */
interface ConnectorMcpBackend {
    /** Catalog ke naam (asal `list_catalog()`). */
    fun catalogNames(): Set<String>

    /** Configured server ke naam (asal `installed_servers()`). */
    fun configuredNames(): Set<String>

    /** Catalog entry; na ho toh null (asal `get_entry`). */
    fun catalogEntry(name: String): McpCatalogEntry?

    /**
     * Woh declared credentials jinki value abhi nahi hai — har item
     * {name, prompt, required, secret, default} (asal `required_env`).
     */
    fun requiredEnv(name: String): List<JsonObject>

    /** Entry ka apna OAuth card-flow wala hai ya nahi (asal `installs_with_oauth`). */
    fun installsWithOAuth(name: String): Boolean

    /** Manifest ka `post_install` text; custom server par khaali. */
    fun postInstall(name: String): String

    /**
     * Probe karke config save karo; fail ho toh kuch save nahi
     * hota (asal `install`). Tool naam register kadam se aate hain.
     */
    suspend fun install(name: String, env: Map<String, String>)

    /** `enabled` true karo (asal `enable`) — configured na ho toh galti. */
    suspend fun enable(name: String)

    /** Saved config ke liye OAuth shuru karo (asal `start_oauth`). */
    suspend fun startOAuth(name: String): McpOAuthAttempt

    /** Catalog entry ke install ke saath OAuth (asal `start_install_oauth`). */
    suspend fun startInstallOAuth(name: String, env: Map<String, String>): McpOAuthAttempt

    /**
     * Saved config se probe karke callable naam lao — asal
     * `_register_connected` ka Android roop. Discovery ki galti
     * dusre hisse me aati hai, phenki nahi jati.
     */
    suspend fun registerConnected(name: String): McpProbeOutcome
}

/** [ConnectorMcpBackend] ka asal roop — §13 catalog/config/probe/OAuth se. */
class HermesMcpBackend(
    private val configStore: McpServerConfigStore,
    private val secretStore: McpSecretStore,
    private val prober: McpProber,
    private val tokenStore: McpTokenStore? = null,
    private val flowStarter: McpOAuthFlowStarter,
    private val installDir: String? = null
) : ConnectorMcpBackend {

    override fun catalogNames(): Set<String> =
        McpCatalog.entries.map { it.name }.toSet()

    override fun configuredNames(): Set<String> = configStore.configuredNames()

    override fun catalogEntry(name: String): McpCatalogEntry? = McpCatalog.getEntry(name)

    override fun requiredEnv(name: String): List<JsonObject> {
        val entry = catalogEntry(name)
            ?: throw McpBackendException("no catalog entry '$name'")
        return entry.auth.env
            .filter { secretStore.value(it.name) == null }
            .map { spec ->
                buildJsonObject {
                    put("name", spec.name)
                    put("prompt", spec.prompt)
                    put("required", spec.required)
                    put("secret", spec.secret)
                    put("default", if (spec.secret) "" else spec.default)
                }
            }
    }

    override fun installsWithOAuth(name: String): Boolean {
        val entry = catalogEntry(name) ?: return false
        return entry.auth.type == "oauth" && entry.auth.provider == null
    }

    override fun postInstall(name: String): String =
        catalogEntry(name)?.postInstall ?: ""

    override suspend fun install(name: String, env: Map<String, String>) {
        val entry = catalogEntry(name)
            ?: throw McpBackendException("no catalog entry '$name'")
        checkDeclared(name, entry, env)
        if (entry.transport.type == "stdio") {
            throw McpBackendException(
                "'$name' is a stdio MCP server: this phone has no stdio MCP transport " +
                    "(servers here are reached over HTTP), so it cannot be installed or run on this phone."
            )
        }
        var cfg: Map<String, Any> = McpCatalog.installConfig(
            entry = entry,
            installDir = installDir,
            enabled = true,
            priorInclude = priorTools(name, "include"),
            priorExclude = priorTools(name, "exclude")
        )
        val secretNames = entry.auth.env.filter { it.secret }.map { it.name }.toSet()
        for ((key, value) in env) {
            if (key !in secretNames && value.isNotEmpty()) {
                @Suppress("UNCHECKED_CAST")
                cfg = McpCatalog.inlineNonSecretValue(cfg, key, value) as? Map<String, Any> ?: cfg
            }
        }
        val block = anyToJsonObject(cfg)
        val serverConfig = parseMcpServerConfig(name, block)
        // Probe pehle — asal niyam: server jawab de tabhi save.
        // Rendered copy sirf probe ke liye hai; saved block me
        // raaz ke sirf reference rehte hain.
        val rendered = render(serverConfig, env)
        prober.probe(rendered, tokenStore)
        configStore.saveServer(name, block)
        for ((key, value) in env) {
            if (key in secretNames && value.isNotEmpty()) {
                secretStore.save(key, value)
            }
        }
    }

    override suspend fun enable(name: String) {
        if (configStore.serverBlock(name) == null) {
            throw McpBackendException("'$name' is not a configured MCP server")
        }
        if (!configStore.setEnabled(name, true)) {
            throw McpBackendException("'$name' is not a configured MCP server")
        }
    }

    override suspend fun startOAuth(name: String): McpOAuthAttempt {
        val block = configStore.serverBlock(name)
            ?: throw McpBackendException("'$name' is not a configured MCP server")
        val parsed = parseMcpServerConfig(name, block)
        if (parsed.url.isNullOrBlank()) {
            throw McpBackendException("'$name' is a stdio server: it takes env keys, not OAuth")
        }
        val config = if (parsed.auth == McpAuthKind.OAUTH) parsed else parsed.copy(
            auth = McpAuthKind.OAUTH
        )
        return flowStarter.start(name, render(config, emptyMap()), onCommit = null)
    }

    override suspend fun startInstallOAuth(
        name: String,
        env: Map<String, String>
    ): McpOAuthAttempt {
        val entry = catalogEntry(name)
            ?: throw McpBackendException("no catalog entry '$name'")
        checkDeclared(name, entry, env)
        val cfg: Map<String, Any> = McpCatalog.installConfig(
            entry = entry,
            installDir = installDir,
            enabled = true,
            priorInclude = priorTools(name, "include"),
            priorExclude = priorTools(name, "exclude")
        )
        val block = anyToJsonObject(cfg)
        val config = parseMcpServerConfig(name, block)
        val fresh = configStore.serverBlock(name) == null
        // Commit = token ke baad hi: env ke raaz + (naya ho toh)
        // install ka record. Flow shuru hi na ho toh kuch nahi
        // bachta (asal `start_install_oauth` ka niyam).
        val commit: () -> Unit = {
            for ((key, value) in env) {
                if (value.isNotEmpty()) secretStore.save(key, value)
            }
            if (fresh) configStore.saveServer(name, block)
        }
        return flowStarter.start(name, render(config, env), onCommit = commit)
    }

    override suspend fun registerConnected(name: String): McpProbeOutcome {
        val block = configStore.serverBlock(name)
            ?: throw McpBackendException("no configured MCP configuration for '$name'")
        val config = parseMcpServerConfig(name, block)
        return prober.probe(render(config, emptyMap()), tokenStore)
    }

    /** Pichhli config ke tools include/exclude — dobara install par bane rehte hain. */
    private fun priorTools(name: String, key: String): List<String>? {
        val tools = configStore.serverBlock(name)?.get("tools") as? JsonObject ?: return null
        val list = tools[key] as? JsonArray ?: return null
        return list.mapNotNull { it.jsonPrimitive.contentOrNull }
    }

    /**
     * Declared jaanch — asal `_check_declared`: ek bhi undeclared
     * key ho toh poora env mana, pehle write se pehle.
     */
    private fun checkDeclared(name: String, entry: McpCatalogEntry, env: Map<String, String>) {
        val declared = entry.auth.env.map { it.name }.toSet()
        for (key in env.keys) {
            if (key !in declared) {
                throw McpBackendException(
                    "'$name' does not declare the environment variable $key"
                )
            }
        }
    }

    /** Config ko probe ke liye render karo — raaz store/env se, saved block waisa hi rehta hai. */
    private fun render(config: McpServerConfig, env: Map<String, String>): McpServerConfig {
        val secretOf: (String) -> String? = { key -> env[key] ?: secretStore.value(key) }
        val url = config.url?.let { raw ->
            interpolateEnvVarsDeep(raw, secretOf) as? String ?: raw
        }
        val headers = config.headers.mapValues { (_, v) ->
            interpolateEnvVarsDeep(v, secretOf) as? String ?: v
        }
        return requireRenderedRemote(config.copy(url = url, headers = headers))
    }
}

/** Map/List/String/Number/Boolean wale config tree ko JsonObject me badlo. */
internal fun anyToJsonObject(map: Map<String, Any>): JsonObject =
    anyToJsonElement(map) as JsonObject

internal fun anyToJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) {
            if (k is String) put(k, anyToJsonElement(v))
        }
    }
    is List<*> -> JsonArray(value.map { anyToJsonElement(it) })
    else -> JsonPrimitive(value.toString())
}
