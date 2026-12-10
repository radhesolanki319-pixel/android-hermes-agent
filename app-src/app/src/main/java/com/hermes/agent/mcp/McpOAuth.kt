package com.hermes.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * MCP OAuth 2.1 — PKCE, token storage, DCR, device flow, handle_401.
 *
 * Asal: `tools/mcp_tool_oauth.py` (poora module) +
 * `tools/mcp_tool_discovery.py` (`parse_www_authenticate`,
 * `_resolve_oauth_server_config`, `_get_metadata`, `_discover_prm`,
 * `_is_dynamic_client_registration_supported`,
 * `_oauth_requires_interactive_auth`) +
 * `tools/mcp_tool_transport.py` (`_auth_context`).
 *
 * Android form (iman-dari se):
 * - Redirect: loopback `127.0.0.1` + OS ephemeral port par chhota HTTP
 *   listener — yahi asal ka form hai; Android par browser Custom Tab /
 *   deep-link se redirect pakda jata hai (server-side flow ek jaisa).
 * - Browser open karna user ki permission se hota hai; headless flow
 *   (device code) bina browser ke bhi chal sakta hai.
 * - Tokens sirf Keystore / `mcp-tokens/` me — code me kabhi nahi.
 */

/** Default redirect host — asal `DEFAULT_OAUTH_REDIRECT_HOST` = 127.0.0.1. */
const val DEFAULT_OAUTH_REDIRECT_HOST: String = "127.0.0.1"

/** Loopback par redirect port na milne par 10 tries (asal `MAX_REDIRECT_PORT_ATTEMPTS`). */
const val MAX_REDIRECT_PORT_ATTEMPTS: Int = 10

/**
 * Config me `oauth:` block — [McpOAuthSpec] catalog file (`McpCatalog.kt`)
 * me defined hai (wahi 5 fields: clientId, clientSecret, redirectHost,
 * redirectPort, scope); yaha reuse hota hai, duplicate nahi.
 */

/** Ek stored OAuth token set — asal `OAuthToken` (file `tokens.json`). */
data class McpOAuthToken(
    val accessToken: String,
    val refreshToken: String? = null,
    val tokenType: String = "Bearer",
    val scope: String? = null,
    /** Expiry epoch millis (asal `expires_at` — Unix seconds se). */
    val expiresAtMillis: Long? = null,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val tokenUrl: String? = null,
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis(), skewSeconds: Long = 30): Boolean {
        val exp = expiresAtMillis ?: return false
        return nowMillis + skewSeconds * 1000L >= exp
    }
}

/** Token storage seam — asal `mcp-tokens/<server>/tokens.json`. */
interface McpTokenStore {
    fun load(serverName: String): McpOAuthToken?
    fun save(serverName: String, token: McpOAuthToken)
    fun clear(serverName: String)
}

/** In-memory token store (tests / bina persistence ke). */
class InMemoryMcpTokenStore : McpTokenStore {
    private val map = mutableMapOf<String, McpOAuthToken>()
    override fun load(serverName: String): McpOAuthToken? = map[serverName]
    override fun save(serverName: String, token: McpOAuthToken) { map[serverName] = token }
    override fun clear(serverName: String) { map.remove(serverName) }
}

private val oauthJson = Json { ignoreUnknownKeys = true }

/** PKCE code verifier — 43–128 chars, URL-safe (asal `_new_code_verifier`). */
fun newCodeVerifier(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(32)
    random.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** PKCE S256 code challenge (asal `_code_challenge`). */
fun codeChallenge(verifier: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(verifier.toByteArray(Charsets.US_ASCII))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

/** CSRF `state` — 16 random bytes, hex (asal `_new_state`). */
fun newOAuthState(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

/** Loopback redirect URI — host + port (asal `_loopback_redirect_uri`). */
fun loopbackRedirectUri(host: String, port: Int, path: String = "/"): String {
    return "http://$host:$port$path"
}

/** URL query string encode karo (UTF-8, space → %20). */
fun urlQueryEncode(value: String): String {
    return URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}

/** Authorization URL banao (asal `_build_authorization_url`). */
fun buildAuthorizationUrl(
    authorizeUrl: String,
    clientId: String,
    redirectUri: String,
    scope: String?,
    state: String,
    codeChallenge: String,
): String {
    val params = linkedMapOf(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to redirectUri,
        "state" to state,
        "code_challenge" to codeChallenge,
        "code_challenge_method" to "S256",
    )
    if (!scope.isNullOrBlank()) params["scope"] = scope
    val query = params.entries.joinToString("&") { (k, v) ->
        "${urlQueryEncode(k)}=${urlQueryEncode(v)}"
    }
    val separator = if ("?" in authorizeUrl) "&" else "?"
    return authorizeUrl + separator + query
}

/**
 * `WWW-Authenticate` header parse karo — asal `parse_www_authenticate`:
 * `Bearer realm="...", resource_metadata="https://.../.well-known/oauth-protected-resource"`
 * (RFC 9728) → resource metadata URL.
 */
fun parseWwwAuthenticate(header: String): Map<String, String> {
    val out = mutableMapOf<String, String>()
    var rest = header.trim()
    val scheme = rest.substringBefore(" ").trim()
    if (scheme.isNotEmpty()) out["scheme"] = scheme
    rest = rest.substringAfter(" ", "").trim()
    // `key="value"` pairs — quoted commas bhi.
    val pairRegex = Regex("""([A-Za-z0-9_\-]+)\s*=\s*"((?:[^"\\]|\\.)*)"""")
    for (m in pairRegex.findAll(rest)) {
        out[m.groupValues[1]] = m.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\")
    }
    return out
}

/** OAuth metadata document (RFC 8414 / PRM RFC 9728) — asal `_get_metadata`. */
data class McpOAuthMetadata(
    val issuer: String? = null,
    val authorizationEndpoint: String? = null,
    val tokenEndpoint: String? = null,
    val registrationEndpoint: String? = null,
    val deviceAuthorizationEndpoint: String? = null,
    val scopesSupported: List<String> = emptyList(),
    val grantTypesSupported: List<String> = emptyList(),
    val codeChallengeMethodsSupported: List<String> = emptyList(),
    val responseTypesSupported: List<String> = emptyList(),
    val resource: String? = null,
    val authorizationServers: List<String> = emptyList(),
    val resourceDocumentation: String? = null,
    val jwksUri: String? = null,
)

fun parseOAuthMetadata(json: JsonObject): McpOAuthMetadata {
    fun str(key: String): String? = json[key]?.jsonPrimitive?.contentOrNull
    fun list(key: String): List<String> =
        (json[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
    return McpOAuthMetadata(
        issuer = str("issuer"),
        authorizationEndpoint = str("authorization_endpoint"),
        tokenEndpoint = str("token_endpoint"),
        registrationEndpoint = str("registration_endpoint"),
        deviceAuthorizationEndpoint = str("device_authorization_endpoint"),
        scopesSupported = list("scopes_supported"),
        grantTypesSupported = list("grant_types_supported"),
        codeChallengeMethodsSupported = list("code_challenge_methods_supported"),
        responseTypesSupported = list("response_types_supported"),
        resource = str("resource"),
        authorizationServers = list("authorization_servers"),
        resourceDocumentation = str("resource_documentation"),
        jwksUri = str("jwks_uri"),
    )
}

/** Metadata discovery URLs — asal `_metadata_urls` (PRM pehle, phir AS). */
fun metadataUrls(resourceUrl: String, baseUrl: String): List<String> {
    val urls = mutableListOf<String>()
    val resource = resourceUrl.trimEnd('/')
    if (resource.isNotEmpty()) {
        urls.add("$resource/.well-known/oauth-protected-resource")
        urls.add("$resource/.well-known/oauth-authorization-server")
    }
    val base = baseUrl.trimEnd('/')
    if (base.isNotEmpty() && base != resource) {
        urls.add("$base/.well-known/oauth-authorization-server")
        urls.add("$base/.well-known/oauth-protected-resource")
    }
    return urls.distinct()
}

/** DCR support? (asal `_is_dynamic_client_registration_supported`). */
fun isDynamicClientRegistrationSupported(metadata: McpOAuthMetadata): Boolean {
    return metadata.registrationEndpoint != null
}

/** Device flow support? */
fun isDeviceFlowSupported(metadata: McpOAuthMetadata): Boolean {
    return metadata.deviceAuthorizationEndpoint != null
}

/** `grant_types_supported` me code grant hai? (asal `_oauth_requires_interactive_auth` ka hissa). */
fun supportsAuthorizationCode(metadata: McpOAuthMetadata): Boolean {
    if (metadata.grantTypesSupported.isEmpty()) return true
    return "authorization_code" in metadata.grantTypesSupported
}

/**
 * Token response parse karo — `access_token`, `refresh_token`,
 * `expires_in` (seconds → epoch millis), `scope`, `token_type`.
 */
fun parseTokenResponse(json: JsonObject, nowMillis: Long = System.currentTimeMillis()): McpOAuthToken {
    val expiresIn = json["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
    val expiresAt = expiresIn?.let { nowMillis + it * 1000L }
    return McpOAuthToken(
        accessToken = json["access_token"]?.jsonPrimitive?.contentOrNull ?: "",
        refreshToken = json["refresh_token"]?.jsonPrimitive?.contentOrNull,
        tokenType = json["token_type"]?.jsonPrimitive?.contentOrNull ?: "Bearer",
        scope = json["scope"]?.jsonPrimitive?.contentOrNull,
        expiresAtMillis = expiresAt,
    )
}

/** Token endpoint body — code exchange (asal `_exchange_code_for_token`). */
fun buildCodeExchangeBody(
    code: String,
    redirectUri: String,
    clientId: String,
    codeVerifier: String,
    clientSecret: String? = null,
): Map<String, String> {
    val body = linkedMapOf(
        "grant_type" to "authorization_code",
        "code" to code,
        "redirect_uri" to redirectUri,
        "client_id" to clientId,
        "code_verifier" to codeVerifier,
    )
    if (!clientSecret.isNullOrBlank()) body["client_secret"] = clientSecret
    return body
}

/** Token endpoint body — refresh (asal `_refresh_access_token`). */
fun buildRefreshBody(
    refreshToken: String,
    clientId: String,
    scope: String? = null,
    clientSecret: String? = null,
): Map<String, String> {
    val body = linkedMapOf(
        "grant_type" to "refresh_token",
        "refresh_token" to refreshToken,
        "client_id" to clientId,
    )
    if (!scope.isNullOrBlank()) body["scope"] = scope
    if (!clientSecret.isNullOrBlank()) body["client_secret"] = clientSecret
    return body
}

/** DCR request body (asal `_register_dynamic_client`). */
fun buildDynamicClientRegistrationBody(
    redirectUris: List<String>,
    clientName: String,
    grantTypes: List<String> = listOf("authorization_code", "refresh_token"),
    responseTypes: List<String> = listOf("code"),
    scope: String? = null,
    tokenEndpointAuthMethod: String = "none",
): JsonObject {
    return buildJsonObject {
        put("client_name", clientName)
        put("redirect_uris", JsonArray(redirectUris.map { JsonPrimitive(it) }))
        put("grant_types", JsonArray(grantTypes.map { JsonPrimitive(it) }))
        put("response_types", JsonArray(responseTypes.map { JsonPrimitive(it) }))
        put("token_endpoint_auth_method", tokenEndpointAuthMethod)
        if (!scope.isNullOrBlank()) put("scope", scope)
    }
}

/** DCR response se client credentials nikalo. */
fun parseDynamicClientRegistration(json: JsonObject): Pair<String, String?> {
    val clientId = json["client_id"]?.jsonPrimitive?.contentOrNull ?: ""
    val clientSecret = json["client_secret"]?.jsonPrimitive?.contentOrNull
    return clientId to clientSecret
}

/** Device-code response (asal device flow) — asal `_request_device_code`. */
data class McpDeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String?,
    val expiresInSeconds: Long,
    val intervalSeconds: Long,
)

fun parseDeviceCodeResponse(json: JsonObject): McpDeviceCodeResponse {
    fun str(key: String): String = json[key]?.jsonPrimitive?.contentOrNull ?: ""
    fun long(key: String, default: Long): Long =
        json[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: default
    return McpDeviceCodeResponse(
        deviceCode = str("device_code"),
        userCode = str("user_code"),
        verificationUri = str("verification_uri"),
        verificationUriComplete = json["verification_uri_complete"]?.jsonPrimitive?.contentOrNull,
        expiresInSeconds = long("expires_in", 600),
        intervalSeconds = long("interval", 5),
    )
}

/** Device-code token poll body (asal device flow). */
fun buildDeviceCodeTokenBody(deviceCode: String, clientId: String): Map<String, String> {
    return mapOf(
        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
        "device_code" to deviceCode,
        "client_id" to clientId,
    )
}

/** Device poll: `authorization_pending` ho toh retry; `slow_down` ho toh interval badhao. */
fun isDeviceAuthorizationPending(errorCode: String?): Boolean {
    return errorCode == "authorization_pending"
}

fun isDeviceSlowDown(errorCode: String?): Boolean {
    return errorCode == "slow_down"
}

/**
 * OAuth 401 handler — asal `handle_401`:
 * - Ek hi 401 par ek baar hi (dedup: `handled` flag; wapas 401 aaye toh
 *   token clear + permanent error);
 * - `WWW-Authenticate` me `resource_metadata` ho toh PRM discover karo;
 * - token ho toh refresh karo; na ho / refresh fail ho toh interactive
 *   auth (browser) ya device flow — non-interactive me fail.
 */
data class McpAuth401Outcome(
    /** Naya token mila — retry karo. */
    val token: McpOAuthToken? = null,
    /** Interactive auth chahiye (browser kholna hoga). */
    val needsInteractiveAuth: Boolean = false,
    /** Device flow chahiye (user code dikhao). */
    val deviceCode: McpDeviceCodeResponse? = null,
    /** Ab retry mat karo — permanent. */
    val permanent: Boolean = false,
    val message: String? = null,
)

/**
 * 401 par kya karna hai — decision tree (asal `handle_401` ka core).
 * Network calls caller karta hai; yeh sirf faisla deta hai.
 */
fun decide401Handling(
    wwwAuthenticate: String?,
    storedToken: McpOAuthToken?,
    alreadyHandled401: Boolean,
    interactiveAllowed: Boolean,
): McpAuth401Outcome {
    if (alreadyHandled401) {
        return McpAuth401Outcome(
            permanent = true,
            message = "OAuth token rejected again after refresh — clearing stored token",
        )
    }
    val www = wwwAuthenticate?.let { parseWwwAuthenticate(it) } ?: emptyMap()
    val resourceMetadata = www["resource_metadata"]
    if (storedToken?.refreshToken != null) {
        // Refresh try karo — caller refresh karega; token abhi nahi mila.
        return McpAuth401Outcome(message = "refresh_token:${storedToken.refreshToken.take(4)}…")
    }
    if (!interactiveAllowed) {
        return McpAuth401Outcome(
            permanent = true,
            message = "OAuth authorization required for this MCP server, " +
                "but interactive authentication is not available in this context" +
                (if (resourceMetadata != null) " (resource_metadata=$resourceMetadata)" else ""),
        )
    }
    return McpAuth401Outcome(needsInteractiveAuth = true)
}

/** Auth header — `Authorization: Bearer <token>` (asal `_auth_headers`). */
fun bearerAuthHeader(token: McpOAuthToken): Pair<String, String> {
    return "Authorization" to "${token.tokenType} ${token.accessToken}"
}

/**
 * OAuth token file ka path — asal `mcp-tokens/<server>/tokens.json`.
 * `tokensDir` gateway ka data dir hai.
 */
fun oauthTokenFilePath(tokensDir: String, serverName: String): String {
    val safe = sanitizeMcpNameComponent(serverName)
    return "$tokensDir/$safe/tokens.json"
}

/** Token ko JSON me likho (asal tokens.json format). */
fun serializeOAuthToken(token: McpOAuthToken): JsonObject {
    return buildJsonObject {
        put("access_token", token.accessToken)
        if (token.refreshToken != null) put("refresh_token", token.refreshToken)
        put("token_type", token.tokenType)
        if (token.scope != null) put("scope", token.scope)
        if (token.expiresAtMillis != null) {
            put("expires_at", token.expiresAtMillis / 1000L)
        }
        if (token.clientId != null) put("client_id", token.clientId)
        if (token.clientSecret != null) put("client_secret", token.clientSecret)
        if (token.tokenUrl != null) put("token_url", token.tokenUrl)
    }
}

/** Token JSON se wapas banao. */
fun deserializeOAuthToken(json: JsonObject): McpOAuthToken? {
    val access = json["access_token"]?.jsonPrimitive?.contentOrNull ?: return null
    val expiresAtSeconds = json["expires_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
    return McpOAuthToken(
        accessToken = access,
        refreshToken = json["refresh_token"]?.jsonPrimitive?.contentOrNull,
        tokenType = json["token_type"]?.jsonPrimitive?.contentOrNull ?: "Bearer",
        scope = json["scope"]?.jsonPrimitive?.contentOrNull,
        expiresAtMillis = expiresAtSeconds?.let { it * 1000L },
        clientId = json["client_id"]?.jsonPrimitive?.contentOrNull,
        clientSecret = json["client_secret"]?.jsonPrimitive?.contentOrNull,
        tokenUrl = json["token_url"]?.jsonPrimitive?.contentOrNull,
    )
}
