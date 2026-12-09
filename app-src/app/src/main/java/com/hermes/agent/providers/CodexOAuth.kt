package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * §5 — OpenAI Codex OAuth (asal `hermes_cli/auth_codex.py` +
 * `auth_codex_browser.py` ka Android port).
 *
 * Do login raaste, bilkul asal jaise:
 *  1. **Device-code flow (default)** — POST usercode, user
 *     browser me `https://auth.openai.com/codex/device` khol kar
 *     code daalta hai, hum token endpoint poll karte hain, phir
 *     authorization_code + PKCE verifier exchange hota hai.
 *  2. **Browser PKCE flow (opt-in)** — authorize URL banta hai,
 *     jawab `http://localhost:1455/auth/callback` par aata hai.
 *     Asal CLI isi fixed port par apna loopback server chalata
 *     hai (client registration me port bandha hai, badla nahi ja
 *     sakta). Android par yahi raasta SIRF tab kaam karta hai jab
 *     browser isi device par ho — [CodexLoopbackReceiver] 127.0.0.1
 *     par sunta hai. Port busy ho toh `codex_browser_port_busy`
 *     error, aur caller device flow par gir sakta hai — asal
 *     vyavhaar bhi yahi hai.
 *
 * Token jodi SIRF [ProviderKeyStore] ke encrypted OAuth bundle me
 * rehti hai; current access token aam key slot me mirror hota hai
 * taaki maujooda clients (CodexResponsesClient samet) bina badle
 * chal sakein.
 */
class CodexOAuth(
    private val keyStore: ProviderKeyStore,
    private val http: OkHttpClient = localProbeHttpClient
) {
    companion object {
        const val PROVIDER_ID = "openai-codex"
        const val ISSUER = "https://auth.openai.com"
        /** Asal CLI ka public OAuth client id (secret nahi — device/PKCE public client). */
        const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        const val TOKEN_URL = "https://auth.openai.com/oauth/token"
        const val DEFAULT_BASE_URL = "https://chatgpt.com/backend-api/codex"
        const val AUTH_MODE = "chatgpt"
        const val REFRESH_SKEW_SECONDS = 120
        const val USER_AGENT = "hermes-cli/0.1.0"
        const val DEVICE_VERIFICATION_URL = "$ISSUER/codex/device"
        const val DEVICE_REDIRECT_URI = "$ISSUER/deviceauth/callback"
        const val AUTHORIZE_URL = "https://auth.openai.com/oauth/authorize"
        const val BROWSER_REDIRECT_URI = "http://localhost:1455/auth/callback"
        const val BROWSER_SCOPE = "openid profile email offline_access"
        const val LOOPBACK_PORT = 1455
        const val LOOPBACK_PATH = "/auth/callback"
        private const val LOGIN_TIMEOUT_SECONDS = 15L
        private const val DEVICE_POLL_MAX_MS = 15 * 60 * 1000L
        private const val MAX_TRANSIENT_BLIPS = 6
    }

    data class CodexDeviceCode(
        val userCode: String,
        val deviceAuthId: String,
        val intervalSeconds: Int,
        val verificationUrl: String = DEVICE_VERIFICATION_URL
    )

    data class CodexRuntimeCredentials(
        val provider: String,
        val baseUrl: String,
        val apiKey: String,
        val source: String,
        val lastRefresh: String?
    )

    private fun loginHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT
    )

    private fun isTransient(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is IOException) return true
            current = current.cause
        }
        return false
    }

    /**
     * Login POST — asal ki tarah transient transport galti par 3
     * koshish (15s timeout). HTTP error status exception nahi hai;
     * woh jawab ke roop me wapas aata hai.
     */
    private suspend fun loginPost(
        failureMessage: String,
        failureCode: String,
        block: suspend () -> OAuthHttpResponse
    ): OAuthHttpResponse {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: OAuthException) {
                throw e
            } catch (e: Exception) {
                if (attempt >= 3 || !isTransient(e)) {
                    throw OAuthException(
                        "$failureMessage: ${e.message}",
                        PROVIDER_ID, failureCode
                    )
                }
                delay(attempt * 1000L)
                attempt++
            }
        }
    }

    // ---------------------------------------------------------------
    // Device-code flow (default)
    // ---------------------------------------------------------------

    /** User code mango — 429 par Retry-After ke saath 4 koshish tak (asal vyavhaar). */
    suspend fun requestDeviceCode(): CodexDeviceCode {
        val body = buildJsonObject { put("client_id", CLIENT_ID) }.toString()
        var attempt = 1
        var response = loginPost("Codex device code request failed", "codex_device_code_failed") {
            oauthHttpJsonPost(
                http, "$ISSUER/api/accounts/deviceauth/usercode",
                body, loginHeaders(), LOGIN_TIMEOUT_SECONDS
            )
        }
        while (response.statusCode == 429 && attempt < 4) {
            val waitSeconds = response.retryAfterSeconds() ?: (attempt * 2L)
            delay(minOf(maxOf(waitSeconds, 1L), 60L) * 1000L)
            attempt++
            response = loginPost("Codex device code request failed", "codex_device_code_failed") {
                oauthHttpJsonPost(
                    http, "$ISSUER/api/accounts/deviceauth/usercode",
                    body, loginHeaders(), LOGIN_TIMEOUT_SECONDS
                )
            }
        }
        if (response.statusCode == 429) {
            throw OAuthException(
                "Codex device login is rate limited. Thodi der baad phir koshish karo.",
                PROVIDER_ID, "codex_rate_limited",
                reloginRequired = false,
                retryAfterSeconds = response.retryAfterSeconds()
            )
        }
        if (response.statusCode != 200) {
            throw OAuthException(
                "Codex device code request failed with status ${response.statusCode}.",
                PROVIDER_ID, "codex_device_code_failed"
            )
        }
        val payload = response.jsonObjectOrNull()
            ?: throw OAuthException(
                "Codex device code response samajh nahi aaya.",
                PROVIDER_ID, "codex_device_code_failed"
            )
        val userCode = (payload["user_code"] as? JsonPrimitive)?.contentOrNull
        val deviceAuthId = (payload["device_auth_id"] as? JsonPrimitive)?.contentOrNull
        if (userCode.isNullOrBlank() || deviceAuthId.isNullOrBlank()) {
            throw OAuthException(
                "Codex device code response me user_code/device_auth_id nahi mila.",
                PROVIDER_ID, "codex_device_code_failed"
            )
        }
        val intervalRaw = (payload["interval"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val interval = maxOf(3, intervalRaw ?: 5)
        return CodexDeviceCode(userCode, deviceAuthId, interval)
    }

    /**
     * Authorization code ka intezaar — 403/404 = abhi pending;
     * beech-beech ke transport blip 6 tak bardaasht (asal vyavhaar).
     * 15 minute me na mile toh timeout error.
     */
    suspend fun pollAuthorizationCode(device: CodexDeviceCode): Pair<String, String> {
        val body = buildJsonObject {
            put("device_auth_id", device.deviceAuthId)
            put("user_code", device.userCode)
        }.toString()
        val deadline = System.currentTimeMillis() + DEVICE_POLL_MAX_MS
        var blips = 0
        while (System.currentTimeMillis() < deadline) {
            delay(device.intervalSeconds * 1000L)
            val response = try {
                oauthHttpJsonPost(
                    http, "$ISSUER/api/accounts/deviceauth/token",
                    body, loginHeaders(), LOGIN_TIMEOUT_SECONDS
                )
            } catch (e: Exception) {
                if (!isTransient(e)) {
                    throw OAuthException(
                        "Codex device polling failed: ${e.message}",
                        PROVIDER_ID, "codex_device_poll_failed"
                    )
                }
                blips++
                if (blips >= MAX_TRANSIENT_BLIPS) {
                    throw OAuthException(
                        "Codex device polling baar-baar fail ho raha hai: ${e.message}",
                        PROVIDER_ID, "codex_device_poll_failed"
                    )
                }
                continue
            }
            blips = 0
            when (response.statusCode) {
                200 -> {
                    val payload = response.jsonObjectOrNull()
                        ?: throw OAuthException(
                            "Codex device token response samajh nahi aaya.",
                            PROVIDER_ID, "codex_device_poll_failed"
                        )
                    val code = (payload["authorization_code"] as? JsonPrimitive)?.contentOrNull
                    val verifier = (payload["code_verifier"] as? JsonPrimitive)?.contentOrNull
                    if (code.isNullOrBlank() || verifier.isNullOrBlank()) {
                        throw OAuthException(
                            "Codex device token response me authorization_code/code_verifier nahi mila.",
                            PROVIDER_ID, "codex_device_poll_failed"
                        )
                    }
                    return Pair(code, verifier)
                }
                403, 404 -> {
                    // Abhi user ne approve nahi kiya — poll jaari.
                }
                else -> throw OAuthException(
                    "Codex device polling returned status ${response.statusCode}.",
                    PROVIDER_ID, "codex_device_poll_failed"
                )
            }
        }
        throw OAuthException(
            "Codex device login ka samay khatm (15 minute).",
            PROVIDER_ID, "codex_device_timeout"
        )
    }

    /** Authorization code → token jodi (device flow wala exchange). */
    suspend fun exchangeAuthorizationCode(code: String, codeVerifier: String): OAuthTokens {
        val response = loginPost("Codex token exchange failed", "codex_token_exchange_failed") {
            oauthHttpFormPost(
                http, TOKEN_URL,
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to DEVICE_REDIRECT_URI,
                    "client_id" to CLIENT_ID,
                    "code_verifier" to codeVerifier
                ),
                loginHeaders(), LOGIN_TIMEOUT_SECONDS
            )
        }
        return parseTokenResponse(response, fallbackRefreshToken = null, source = "device_code")
    }

    /**
     * Poora device login: code mango → [onDeviceCode] ko code +
     * verification URL do (UI wahan user ko dikhayegi) → poll →
     * exchange → store + mirror.
     */
    suspend fun loginWithDeviceCode(
        onDeviceCode: suspend (CodexDeviceCode) -> Unit
    ): OAuthTokens {
        val device = requestDeviceCode()
        onDeviceCode(device)
        val (code, verifier) = pollAuthorizationCode(device)
        val tokens = exchangeAuthorizationCode(code, verifier)
        saveTokens(tokens)
        return tokens
    }

    // ---------------------------------------------------------------
    // Browser PKCE flow (opt-in; loopback sirf isi device par)
    // ---------------------------------------------------------------

    /** Authorize URL — asal ke saare query params ke saath. */
    fun buildBrowserAuthorizeUrl(state: String, codeVerifier: String): String {
        val challenge = OAuthPkce.codeChallenge(codeVerifier)
        return AUTHORIZE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", CLIENT_ID)
            .addQueryParameter("redirect_uri", BROWSER_REDIRECT_URI)
            .addQueryParameter("scope", BROWSER_SCOPE)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("id_token_add_organizations", "true")
            .addQueryParameter("state", state)
            .build()
            .toString()
    }

    /** Browser flow ka code exchange — redirect_uri loopback wala. */
    suspend fun exchangeBrowserCode(code: String, codeVerifier: String): OAuthTokens {
        val response = loginPost("Codex token exchange failed", "codex_token_exchange_failed") {
            oauthHttpFormPost(
                http, TOKEN_URL,
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to BROWSER_REDIRECT_URI,
                    "client_id" to CLIENT_ID,
                    "code_verifier" to codeVerifier
                ),
                loginHeaders(), LOGIN_TIMEOUT_SECONDS
            )
        }
        return parseTokenResponse(response, fallbackRefreshToken = null, source = "loopback_pkce")
    }

    /** Browser login ke baad ke tokens store + mirror karo. */
    suspend fun completeBrowserLogin(code: String, codeVerifier: String): OAuthTokens {
        val tokens = exchangeBrowserCode(code, codeVerifier)
        saveTokens(tokens)
        return tokens
    }

    /**
     * Loopback receiver banao. Port 1455 busy ho toh
     * `codex_browser_port_busy` — caller device flow par gir sakta
     * hai (asal CLI bhi yahi karta hai).
     */
    fun openLoopbackReceiver(): CodexLoopbackReceiver {
        return try {
            CodexLoopbackReceiver()
        } catch (e: IOException) {
            throw OAuthException(
                "Codex browser login ka local port ($LOOPBACK_PORT) busy hai.",
                PROVIDER_ID, "codex_browser_port_busy"
            )
        }
    }

    // ---------------------------------------------------------------
    // Refresh + resolve
    // ---------------------------------------------------------------

    /**
     * Asal `refresh_codex_oauth_pure` — sirf refresh, koi store
     * chhed-chhaad nahi. Rotation: jawab me naya refresh_token aaye
     * toh wahi aage ka hai (purana ek-baar-hi chalta hai).
     */
    suspend fun refreshPure(refreshToken: String): OAuthTokens {
        val response = oauthHttpFormPost(
            http, TOKEN_URL,
            mapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
                "client_id" to CLIENT_ID
            ),
            loginHeaders(), 30
        )
        if (response.statusCode == 429) {
            throw OAuthException(
                "Codex quota/rate limit — refresh token abhi bhi valid hai, thodi der baad phir koshish karo.",
                PROVIDER_ID, "codex_rate_limited",
                reloginRequired = false,
                retryAfterSeconds = response.retryAfterSeconds()
            )
        }
        if (response.statusCode != 200) {
            throw refreshFailureError(response)
        }
        return parseTokenResponse(response, fallbackRefreshToken = refreshToken, source = "refresh")
    }

    /** Asal ki nested/OAuth error shape se [OAuthException] banao. */
    private fun refreshFailureError(response: OAuthHttpResponse): OAuthException {
        val payload = response.jsonObjectOrNull()
        var code: String? = null
        var message: String? = null
        val errorNode = payload?.get("error")
        if (errorNode is JsonObject) {
            code = (errorNode["code"] as? JsonPrimitive)?.contentOrNull
                ?: (errorNode["type"] as? JsonPrimitive)?.contentOrNull
            message = (errorNode["message"] as? JsonPrimitive)?.contentOrNull
        } else if (errorNode is JsonPrimitive) {
            code = errorNode.contentOrNull
            message = (payload?.get("error_description") as? JsonPrimitive)?.contentOrNull
        }
        val relogin = code in setOf(
            "invalid_grant", "invalid_token", "invalid_request", "refresh_token_reused"
        ) || response.statusCode == 401 || response.statusCode == 403
        val text = message?.takeIf { it.isNotBlank() }
            ?: "Codex token refresh failed with status ${response.statusCode}."
        return OAuthException(
            text, PROVIDER_ID,
            code ?: "codex_refresh_failed",
            reloginRequired = relogin,
            oauthErrorCode = code ?: ""
        )
    }

    private fun parseTokenResponse(
        response: OAuthHttpResponse,
        fallbackRefreshToken: String?,
        source: String
    ): OAuthTokens {
        if (response.statusCode == 429) {
            throw OAuthException(
                "Codex rate limit. Thodi der baad phir koshish karo.",
                PROVIDER_ID, "codex_rate_limited",
                reloginRequired = false,
                retryAfterSeconds = response.retryAfterSeconds()
            )
        }
        if (response.statusCode != 200) {
            throw OAuthException(
                "Codex token request failed with status ${response.statusCode}.",
                PROVIDER_ID, "codex_token_request_failed"
            )
        }
        val payload = response.jsonObjectOrNull()
            ?: throw OAuthException(
                "Codex token response samajh nahi aaya.",
                PROVIDER_ID, "codex_token_request_failed"
            )
        val access = (payload["access_token"] as? JsonPrimitive)?.contentOrNull
        if (access.isNullOrBlank()) {
            throw OAuthException(
                "Codex token response me access_token nahi mila.",
                PROVIDER_ID, "codex_token_request_failed"
            )
        }
        val refresh = (payload["refresh_token"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: fallbackRefreshToken
        val idToken = (payload["id_token"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        val expSeconds = OAuthJwt.expirySeconds(access)
        return OAuthTokens(
            accessToken = access,
            refreshToken = refresh,
            tokenType = (payload["token_type"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: "Bearer",
            idToken = idToken,
            expiresAtMs = expSeconds?.let { it * 1000L },
            authMode = AUTH_MODE,
            extras = mapOf("source" to source)
        )
    }

    /** Tokens store karo + current access token aam key slot me mirror karo. */
    fun saveTokens(tokens: OAuthTokens) {
        val stamped = tokens.copy(
            lastRefresh = oauthUtcNowZ(),
            authMode = tokens.authMode ?: AUTH_MODE
        )
        keyStore.setOAuthTokens(PROVIDER_ID, stamped)
        keyStore.setApiKey(PROVIDER_ID, stamped.accessToken)
    }

    fun readTokens(): OAuthTokens? = keyStore.getOAuthTokens(PROVIDER_ID)

    /**
     * Turn se pehle wala resolve — asal `resolve_codex_runtime_credentials`:
     * token expiring ho (JWT exp, 120s skew) ya [forceRefresh] ho toh
     * refresh karke rotated jodi store karo; phir mirror.
     * Token hi na ho toh [OAuthException] (relogin).
     */
    suspend fun resolveRuntimeCredentials(forceRefresh: Boolean = false): CodexRuntimeCredentials {
        var tokens = readTokens()
            ?: throw OAuthException(
                "Codex login nahi hai. Pehle Codex se login karo.",
                PROVIDER_ID, "codex_not_logged_in", reloginRequired = true
            )
        val needsRefresh = forceRefresh ||
            OAuthJwt.accessTokenIsExpiring(tokens.accessToken, REFRESH_SKEW_SECONDS)
        if (needsRefresh) {
            val refreshToken = tokens.refreshToken
            if (refreshToken.isNullOrBlank()) {
                throw OAuthException(
                    "Codex refresh token nahi hai. Dobara login karo.",
                    PROVIDER_ID, "codex_refresh_missing", reloginRequired = true
                )
            }
            val refreshed = refreshPure(refreshToken)
            saveTokens(refreshed)
            tokens = refreshed
        } else {
            // Mirror taaza rakho (login ke baad slot badla ho sakta hai).
            keyStore.setApiKey(PROVIDER_ID, tokens.accessToken)
        }
        return CodexRuntimeCredentials(
            provider = PROVIDER_ID,
            baseUrl = DEFAULT_BASE_URL,
            apiKey = tokens.accessToken,
            source = tokens.extras["source"] ?: "oauth",
            lastRefresh = tokens.lastRefresh
        )
    }
}

/**
 * Codex browser flow ka loopback callback receiver — 127.0.0.1:1455
 * par `/auth/callback` ka ek hi HTTP request leta hai.
 *
 * Seema (asal CLI se alag nahi, par Android par zyada sakht):
 * redirect isi device ke browser se aana chahiye — doosri machine
 * ka browser is listener tak kabhi nahi pahunchega. Isi liye device
 * flow default hai, bilkul asal ki tarah.
 */
class CodexLoopbackReceiver : AutoCloseable {

    private val serverSocket: ServerSocket =
        ServerSocket(
            CodexOAuth.LOOPBACK_PORT, 50,
            InetAddress.getByName("127.0.0.1")
        )

    /**
     * Callback ka intezaar karo. State constant-time compare se
     * jaancha jata hai (asal `hmac.compare_digest` jaisa). Safal ho
     * toh authorization code, warna [OAuthException].
     */
    suspend fun awaitCallback(expectedState: String, timeoutMs: Long = 300_000L): String =
        withContext(Dispatchers.IO) {
            serverSocket.soTimeout = timeoutMs.toInt().coerceAtLeast(1000)
            val socket = try {
                serverSocket.accept()
            } catch (e: SocketTimeoutException) {
                throw OAuthException(
                    "Codex browser login ka callback samay par nahi aaya.",
                    CodexOAuth.PROVIDER_ID, "codex_browser_timeout"
                )
            }
            socket.use { conn ->
                conn.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine()
                    ?: throw OAuthException(
                        "Codex browser callback khaali tha.",
                        CodexOAuth.PROVIDER_ID, "codex_browser_bad_callback"
                    )
                // Baaki headers phenk do (blank line tak).
                var line = reader.readLine()
                while (line != null && line.isNotEmpty()) {
                    line = reader.readLine()
                }
                val target = requestLine.split(" ").getOrNull(1)
                    ?: throw OAuthException(
                        "Codex browser callback samajh nahi aaya.",
                        CodexOAuth.PROVIDER_ID, "codex_browser_bad_callback"
                    )
                val params = parseQuery(target)
                val html = "<html><body><h3>Hermes — Codex login poora hua. Yeh tab band kar sakte ho.</h3></body></html>"
                val out = conn.getOutputStream()
                val responseText = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${html.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$html"
                out.write(responseText.toByteArray(Charsets.UTF_8))
                out.flush()

                val errorParam = params["error"]
                if (!errorParam.isNullOrBlank()) {
                    throw OAuthException(
                        "Codex browser login fail: $errorParam",
                        CodexOAuth.PROVIDER_ID, "codex_browser_error"
                    )
                }
                val state = params["state"] ?: ""
                val stateOk = MessageDigest.isEqual(
                    state.toByteArray(Charsets.UTF_8),
                    expectedState.toByteArray(Charsets.UTF_8)
                )
                if (!stateOk) {
                    throw OAuthException(
                        "Codex browser login ka state match nahi hua.",
                        CodexOAuth.PROVIDER_ID, "codex_browser_state_mismatch"
                    )
                }
                val code = params["code"]
                if (code.isNullOrBlank()) {
                    throw OAuthException(
                        "Codex browser callback me code nahi mila.",
                        CodexOAuth.PROVIDER_ID, "codex_browser_bad_callback"
                    )
                }
                code
            }
        }

    private fun parseQuery(target: String): Map<String, String> {
        val qIndex = target.indexOf('?')
        if (qIndex < 0) return emptyMap()
        val query = target.substring(qIndex + 1).substringBefore('#')
        val result = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq < 0) {
                result[urlDecode(pair)] = ""
            } else {
                result[urlDecode(pair.substring(0, eq))] = urlDecode(pair.substring(eq + 1))
            }
        }
        return result
    }

    private fun urlDecode(value: String): String =
        try {
            URLDecoder.decode(value, "UTF-8")
        } catch (e: Exception) {
            value
        }

    override fun close() {
        try {
            serverSocket.close()
        } catch (e: IOException) {
            // Band karte samay ki galti nazarandaaz — receiver ek-baar ka hai.
        }
    }
}
