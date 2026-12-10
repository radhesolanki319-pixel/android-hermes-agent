package com.hermes.agent.mcp

/**
 * MCP connection/transport error classification.
 *
 * Asal: `tools/mcp_tool_errors.py` (`_classify_mcp_failure`,
 * `_is_auth_error`, `_is_session_expired_error`,
 * `_is_method_not_found_error`, `_handshake_rejected_as_modern`,
 * `_handshake_answered_with_unsupported_version`,
 * `_is_streamable_http_rejection`, `_describe_http_failure`,
 * `_validate_remote_mcp_url`, `_resolve_client_cert`,
 * `_apply_identity_header`, `_make_redirect_header_stripper`,
 * `_make_mcp_body_cap_transport`, `_format_connect_error`) +
 * `tools/mcp_tool_common.py` (`_sanitize_error`, `_exc_str`).
 */

/** Wire-body cap — asal 10 MiB (HTTP body ya ek SSE event). */
const val MCP_HTTP_MAX_BODY_BYTES: Int = 10 * 1024 * 1024

/** Failure class — asal `_classify_mcp_failure`. */
enum class McpFailureClass { PERMANENT, TRANSIENT }

/** Ek MCP galti — code + message + HTTP status (ho toh). */
data class McpError(
    override val message: String,
    val code: Int? = null,
    val httpStatus: Int? = null,
    val isAuth: Boolean = false,
    val isSessionExpired: Boolean = false,
    val isMethodNotFound: Boolean = false,
    val isStreamableRejection: Boolean = false,
) : Exception(message)

/** Non-MCP 2xx — asal `NonMcpEndpointError` (retryable nahi). */
class NonMcpEndpointError(message: String) : Exception(message)

/** Galat remote URL — asal `InvalidMcpUrlError` (fail fast). */
class InvalidMcpUrlError(message: String) : Exception(message)

/** OAuth non-interactive — asal `OAuthNonInteractiveError`. */
class OAuthNonInteractiveError(message: String) : Exception(message)

/** Node ABI mismatch — asal `NodeAbiMismatchError` (stdio only). */
class NodeAbiMismatchError(message: String) : Exception(message)

// ── Credential sanitization (asal `_sanitize_error`) ────────────────

private val CREDENTIAL_PATTERN = Regex(
    "(?:ghp_[A-Za-z0-9_]{1,255}|sk-[A-Za-z0-9_\\-](?:\\.?[A-Za-z0-9_\\-]){0,254}|Bearer\\s+\\S+" +
        "|(?:token|key|API_KEY|password|secret)=[^\\s&,;\"']{1,255})",
    RegexOption.IGNORE_CASE,
)

/** Galti wale text se credential-jaisi cheezein hatao — LLM tak jaane se pehle. */
fun sanitizeError(text: String): String {
    return CREDENTIAL_PATTERN.replace(text, "[REDACTED]")
}

// ── JSON-RPC error detection (asal `_jsonrpc_matches` family) ───────

private val SESSION_EXPIRED_MARKERS: List<String> = listOf(
    "invalid or expired session", "expired session", "session expired",
    "session not found", "unknown session", "session terminated",
    "closedresourceerror", "closed resource", "transport is closed",
    "connection closed", "broken pipe", "end of file",
)

/** Kya yeh galti JSON-RPC method-not-found (-32601) hai? */
fun isMethodNotFoundError(error: McpError): Boolean {
    if (error.code == JSONRPC_METHOD_NOT_FOUND) return true
    val lower = error.message.lowercase()
    return "-32601" in lower || "method not found" in lower ||
        "unknown method" in lower || "not found: ping" in lower
}

/** Kya failed `initialize` stateless-only server ka signal hai? */
fun isHandshakeRejectedAsModern(error: McpError): Boolean {
    if (error.code == JSONRPC_UNSUPPORTED_PROTOCOL_VERSION ||
        error.code == JSONRPC_METHOD_NOT_FOUND
    ) return true
    val lower = error.message.lowercase()
    return "unsupported protocol version" in lower ||
        "-32022" in lower || isMethodNotFoundError(error)
}

/**
 * Kya `initialize` wire par KAMYAB hua (HTTP 200, valid result) par SDK
 * ne server ka `protocolVersion` mana kar diya? (asal
 * `_handshake_answered_with_unsupported_version`.)
 */
fun isHandshakeAnsweredWithUnsupportedVersion(message: String): Boolean {
    return "unsupported protocol version from the server" in message.lowercase()
}

/** Kya yeh galti transport session expiry hai (token valid, session stale)? */
fun isSessionExpiredError(error: McpError): Boolean {
    val lower = error.message.lowercase()
    return SESSION_EXPIRED_MARKERS.any { it in lower }
}

/** Kya yeh galti auth (401) hai? */
fun isAuthError(error: McpError): Boolean {
    return error.isAuth || error.httpStatus == 401
}

/**
 * Kya Streamable-HTTP connect failure transport mismatch hai (SSE-only
 * server)? 400/405/406/411 ya -32603 "Server returned an error response"
 * (asal `_is_streamable_http_rejection`). Timeout/auth kabhi nahi.
 */
fun isStreamableHttpRejection(error: McpError): Boolean {
    if (error.httpStatus in setOf(400, 405, 406, 411)) return true
    return error.code == JSONRPC_INTERNAL_ERROR &&
        "server returned an error response" in error.message.lowercase()
}

// ── Failure classification (asal `_classify_mcp_failure`) ───────────

/**
 * `'permanent'` (park karo, retry ladder mat jalao: auth 401/403,
 * NonMcpEndpoint, InvalidMcpUrl, missing command, Node ABI) ya
 * `'transient'` (backoff retry).
 */
fun classifyMcpFailure(error: Throwable): McpFailureClass {
    val root = unwrapMcpError(error)
    val permanent = when (root) {
        is NonMcpEndpointError, is InvalidMcpUrlError, is NodeAbiMismatchError -> true
        is java.io.FileNotFoundException -> true
        is McpError -> root.isAuth || root.httpStatus in setOf(401, 403)
        else -> false
    }
    return if (permanent) McpFailureClass.PERMANENT else McpFailureClass.TRANSIENT
}

/** Exception chain se root MCP galti nikalo (asal `_unwrap_exception_group`). */
fun unwrapMcpError(error: Throwable): Throwable {
    var current: Throwable? = error
    var depth = 0
    while (current?.cause != null && current.cause !== current && depth < 20) {
        current = current.cause
        depth++
    }
    return current ?: error
}

// ── URL validation (asal `_validate_remote_mcp_url`) ────────────────

/** Remote MCP URL validate karo — valid http(s) ho toh stripped URL. */
fun validateRemoteMcpUrl(serverName: String, url: Any?): String {
    fun bad(detail: String): InvalidMcpUrlError {
        return InvalidMcpUrlError("Invalid MCP URL for '$serverName': $detail")
    }
    if (url !is String) throw bad("expected a string, got ${url?.let { it::class.simpleName } ?: "null"}")
    val stripped = url.trim()
    if (stripped.isEmpty()) throw bad("empty url")
    val scheme = stripped.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") {
        throw bad("scheme must be http or https, got '$scheme' ('$stripped')")
    }
    val afterScheme = stripped.substringAfter("://", "")
    val hostPort = afterScheme.substringBefore("/").substringBefore("?").substringBefore("#")
    val host = hostPort.substringBefore(":")
    if (host.isEmpty()) throw bad("missing hostname ('$stripped')")
    return stripped
}

// ── Identity header (asal `_resolve_identity_header`) ───────────────

/** `identity_header` config → (name, value) ya null (galat = ignore + warn). */
fun resolveIdentityHeader(
    serverName: String,
    raw: Map<String, Any?>?,
    profileName: () -> String,
): Pair<String, String>? {
    if (raw == null) return null
    val name = raw["name"] as? String
    if (name.isNullOrBlank()) return null
    val valueFrom = (raw["value_from"] as? String ?: "static").trim().lowercase()
    if (valueFrom == "profile") return name.trim() to profileName()
    if (valueFrom != "static") return null
    val value = raw["value"] as? String
    if (value.isNullOrBlank()) return null
    return name.trim() to value
}

/**
 * Identity header ko headers me milao — explicit entry (kisi bhi casing
 * me) jeetti hai, kabhi override nahi (asal `_apply_identity_header`).
 * `identityHeaderRaw` = config ka `identity_header` block (naam /
 * `value` ya `value_from: profile`).
 */
fun applyIdentityHeader(
    serverName: String,
    identityHeaderRaw: Map<String, Any?>?,
    headers: MutableMap<String, String>,
    profileName: () -> String,
): MutableMap<String, String> {
    val identity = resolveIdentityHeader(serverName, identityHeaderRaw, profileName)
        ?: return headers
    if (headers.keys.any { it.equals(identity.first, ignoreCase = true) }) return headers
    headers[identity.first] = identity.second
    return headers
}

// ── HTTP failure description (asal `_describe_http_failure`) ─────────

/** Connect failure ka actionable text — recorded rejection ke saath. */
fun describeHttpFailure(error: McpError, rejection: McpHttpRejection?): String {
    val opaque = error.code == JSONRPC_INTERNAL_ERROR &&
        "server returned an error response" in error.message.lowercase()
    if (!opaque || rejection == null) return error.message
    var detail = "HTTP ${rejection.status} from ${rejection.method} ${rejection.url}"
    if (rejection.body.isNotEmpty()) detail += ": ${rejection.body}"
    return "${error.message} ($detail)"
}

/** Last 4xx/5xx jo owned client ne dekha (asal rejection recorder). */
data class McpHttpRejection(
    val status: Int,
    val method: String,
    val url: String,
    val body: String,
)

/** Connect error ko actionable chhota message banao (asal `_format_connect_error`). */
fun formatConnectError(error: Throwable): String {
    val root = unwrapMcpError(error)
    val text = root.message?.trim().orEmpty()
    if (root is NodeAbiMismatchError) return sanitizeError(text)
    if (root is java.io.FileNotFoundException) {
        val missing = root.message ?: text
        val base = "missing executable '$missing'"
        val file = missing.substringAfterLast("/").substringAfterLast("\\")
        return if (file in setOf("npx", "npm", "node")) {
            sanitizeError(
                "$base (ensure Node.js is installed and PATH includes its bin directory, " +
                    "or set mcp_servers.<name>.command to an absolute path and include " +
                    "that directory in mcp_servers.<name>.env.PATH)"
            )
        } else {
            sanitizeError(base)
        }
    }
    return sanitizeError(text.ifEmpty { root::class.simpleName ?: "Unknown error" })
}

/**
 * Kya yeh galti "server ne jawab hi nahi diya" (timeout) hai —
 * reconnect ladder me timeout kabhi transport fallback nahi karta.
 */
fun isTimeoutError(error: Throwable): Boolean {
    val text = (error.message ?: "").lowercase()
    return error is java.util.concurrent.TimeoutException ||
        error is java.net.SocketTimeoutException ||
        "timed out" in text || "timeout" in text
}
