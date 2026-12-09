package com.hermes.agent.providers

import android.util.Log
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import java.net.URI
import java.time.Instant

/**
 * §5 — xAI OAuth (asal `hermes_cli/auth_xai.py` ka Android port).
 *
 * Raasta: OIDC discovery (`https://auth.x.ai/.well-known/openid-configuration`)
 * → device-code login (RFC 8628, saajha poller) → refresh.
 *
 * Suraksha niyam asal se seedha port kiye gaye hain:
 *  - Discovery ke dono endpoints HTTPS + `x.ai` / `*.x.ai` host par
 *    hone chahiye, warna `xai_discovery_invalid`. Cache kiye gaye
 *    endpoints refresh se pehle DOBARA jaanche jate hain (MITM
 *    pinning) — yahan woh store ke extras me rehte hain aur har
 *    refresh par validate hote hain.
 *  - Inference base URL ka override bhi non-HTTPS / non-x.ai ho
 *    toh REFUSE hota hai (bearer token kisi aur host par nahi
 *    jayega) — [validateInferenceBaseUrl].
 *  - Refresh par 403 = tier/entitlement gate
 *    (`xai_oauth_tier_denied`, relogin NAHI) — asal sandesh samet.
 *  - Terminal refresh error (400/401) par tokens quarantine:
 *    bundle mita diya jata hai taaki resolve seedha relogin maange.
 *
 * Token jodi SIRF [ProviderKeyStore] ke encrypted OAuth bundle me;
 * current access token aam key slot me mirror hota hai.
 */
class XaiOAuth(
    private val keyStore: ProviderKeyStore,
    private val http: OkHttpClient = localProbeHttpClient,
    private val baseUrlOverride: () -> String? = { null }
) {
    companion object {
        const val PROVIDER_ID = "xai-oauth"
        const val ISSUER = "https://auth.x.ai"
        const val DISCOVERY_URL = "$ISSUER/.well-known/openid-configuration"
        /** Asal CLI ka public OAuth client id. */
        const val CLIENT_ID = "b1a00492-073a-47ea-816f-4c329264a828"
        const val SCOPE = "openid profile email offline_access grok-cli:access api:access"
        const val DEVICE_CODE_URL = "$ISSUER/oauth2/device/code"
        const val DEFAULT_BASE_URL = "https://api.x.ai/v1"
        const val NOMINAL_REFRESH_SKEW_SECONDS = 3600
        const val EXTRA_TOKEN_ENDPOINT = "token_endpoint"
        const val EXTRA_AUTHORIZATION_ENDPOINT = "authorization_endpoint"
        private const val TAG = "XaiOAuth"
    }

    data class XaiDiscovery(
        val authorizationEndpoint: String,
        val tokenEndpoint: String
    )

    data class XaiDeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val verificationUriComplete: String,
        val expiresInSeconds: Int,
        val intervalSeconds: Int
    )

    data class XaiRuntimeCredentials(
        val provider: String,
        val baseUrl: String,
        val apiKey: String,
        val source: String,
        val lastRefresh: String?
    )

    // ---------------------------------------------------------------
    // Endpoint validation (asal _validate_xai_oauth_endpoint)
    // ---------------------------------------------------------------

    /** Endpoint HTTPS + x.ai host par hai ya nahi — na ho toh [OAuthException] `xai_discovery_invalid`. */
    fun validateOAuthEndpoint(url: String, field: String): String {
        val uri = try {
            URI(url.trim())
        } catch (e: Exception) {
            null
        }
        val scheme = uri?.scheme?.lowercase() ?: ""
        val host = uri?.host?.lowercase() ?: ""
        val problem: String? = when {
            scheme != "https" -> "scheme"
            host.isEmpty() -> "host"
            host == "x.ai" || host.endsWith(".x.ai") -> null
            else -> "origin"
        }
        if (problem == null) return url.trim()
        val message = when (problem) {
            "scheme" -> "xAI OAuth discovery returned a non-HTTPS $field endpoint."
            "host" -> "xAI OAuth discovery returned a $field endpoint without a host."
            else -> "xAI OAuth discovery returned a $field endpoint outside the x.ai origin."
        }
        throw OAuthException(message, PROVIDER_ID, "xai_discovery_invalid")
    }

    /**
     * Asal `_validate_xai_inference_base_url` — override non-HTTPS
     * ya non-x.ai host ka ho toh mana karke fallback (default) use
     * karo; bearer token kabhi doosre host par nahi jayega.
     */
    fun validateInferenceBaseUrl(value: String?, fallback: String = DEFAULT_BASE_URL): String {
        if (value.isNullOrBlank()) return fallback
        val trimmed = value.trim().trimEnd('/')
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            null
        }
        val scheme = uri?.scheme?.lowercase() ?: ""
        val host = uri?.host?.lowercase() ?: ""
        val ok = scheme == "https" && host.isNotEmpty() &&
            (host == "x.ai" || host.endsWith(".x.ai"))
        if (!ok) {
            Log.w(
                TAG,
                "xAI OAuth ke liye base URL override mana kiya gaya (HTTPS x.ai host chahiye); default use hoga."
            )
            return fallback
        }
        return trimmed
    }

    // ---------------------------------------------------------------
    // Discovery
    // ---------------------------------------------------------------

    /** Discovery document lao + dono endpoints validate karo. */
    suspend fun fetchDiscovery(): XaiDiscovery {
        val response = oauthHttpGet(
            http, DISCOVERY_URL,
            mapOf("Accept" to "application/json"), 15
        )
        if (response.statusCode != 200) {
            throw OAuthException(
                "xAI OAuth discovery failed with status ${response.statusCode}.",
                PROVIDER_ID, "xai_discovery_failed"
            )
        }
        val payload = response.jsonObjectOrNull()
            ?: throw OAuthException(
                "xAI OAuth discovery response samajh nahi aaya.",
                PROVIDER_ID, "xai_discovery_invalid"
            )
        val authorization = (payload["authorization_endpoint"] as? JsonPrimitive)?.contentOrNull
        val token = (payload["token_endpoint"] as? JsonPrimitive)?.contentOrNull
        if (authorization.isNullOrBlank() || token.isNullOrBlank()) {
            throw OAuthException(
                "xAI OAuth discovery me authorization/token endpoint nahi mila.",
                PROVIDER_ID, "xai_discovery_invalid"
            )
        }
        return XaiDiscovery(
            authorizationEndpoint = validateOAuthEndpoint(authorization, "authorization"),
            tokenEndpoint = validateOAuthEndpoint(token, "token")
        )
    }

    // ---------------------------------------------------------------
    // Device-code login
    // ---------------------------------------------------------------

    suspend fun requestDeviceCode(): XaiDeviceCode {
        val response = oauthHttpFormPost(
            http, DEVICE_CODE_URL,
            mapOf("client_id" to CLIENT_ID, "scope" to SCOPE),
            OAUTH_FORM_HEADERS, 20
        )
        if (response.statusCode != 200) {
            throw OAuthException(
                "xAI device code request failed with status ${response.statusCode}.",
                PROVIDER_ID, "xai_device_code_failed"
            )
        }
        val payload = response.jsonObjectOrNull()
            ?: throw OAuthException(
                "xAI device code response samajh nahi aaya.",
                PROVIDER_ID, "xai_device_code_failed"
            )
        fun required(name: String): String {
            val value = (payload[name] as? JsonPrimitive)?.contentOrNull
            if (value.isNullOrBlank()) {
                throw OAuthException(
                    "xAI device code response me $name nahi mila.",
                    PROVIDER_ID, "xai_device_code_failed"
                )
            }
            return value
        }
        val expiresRaw = (payload["expires_in"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val intervalRaw = (payload["interval"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        return XaiDeviceCode(
            deviceCode = required("device_code"),
            userCode = required("user_code"),
            verificationUri = required("verification_uri"),
            verificationUriComplete = required("verification_uri_complete"),
            expiresInSeconds = expiresRaw ?: 1800,
            intervalSeconds = maxOf(1, intervalRaw ?: 5)
        )
    }

    /**
     * Device login poora karo: [device] ke code ka poll (saajha
     * RFC 8628 poller), tokens validate, discovery endpoints ke
     * saath store + mirror.
     */
    suspend fun completeDeviceLogin(
        device: XaiDeviceCode,
        discovery: XaiDiscovery
    ): OAuthTokens {
        val payload = pollDeviceTokenGeneric(
            expiresInSeconds = device.expiresInSeconds,
            initialIntervalSeconds = device.intervalSeconds,
            post = {
                oauthHttpFormPost(
                    http, discovery.tokenEndpoint,
                    mapOf(
                        "grant_type" to OAUTH_DEVICE_CODE_GRANT_TYPE,
                        "client_id" to CLIENT_ID,
                        "device_code" to device.deviceCode
                    ),
                    OAUTH_FORM_HEADERS, 20
                )
            },
            validateSuccess = { success ->
                val access = (success["access_token"] as? JsonPrimitive)?.contentOrNull
                val refresh = (success["refresh_token"] as? JsonPrimitive)?.contentOrNull
                if (access.isNullOrBlank() || refresh.isNullOrBlank()) {
                    throw OAuthException(
                        "xAI device-code token response me access/refresh token nahi mila.",
                        PROVIDER_ID, "xai_device_token_failed"
                    )
                }
            },
            onError = { _, errorPayload ->
                val oauthCode = (errorPayload["error"] as? JsonPrimitive)?.contentOrNull ?: ""
                val description = (errorPayload["error_description"] as? JsonPrimitive)
                    ?.contentOrNull?.takeIf { it.isNotBlank() } ?: oauthCode
                OAuthException(
                    "xAI device-code token polling failed: $description",
                    PROVIDER_ID, "xai_device_token_failed",
                    oauthErrorCode = oauthCode
                )
            },
            onNonJsonError = {
                OAuthException(
                    "xAI device-code token polling returned a non-JSON error response.",
                    PROVIDER_ID, "xai_device_token_failed"
                )
            },
            onTimeout = {
                OAuthException(
                    "Timed out waiting for xAI device authorization.",
                    PROVIDER_ID, "device_code_timeout"
                )
            }
        )
        val tokens = tokensFromPayload(
            access = (payload["access_token"] as? JsonPrimitive)?.contentOrNull ?: "",
            refresh = (payload["refresh_token"] as? JsonPrimitive)?.contentOrNull,
            idToken = (payload["id_token"] as? JsonPrimitive)?.contentOrNull,
            tokenType = (payload["token_type"] as? JsonPrimitive)?.contentOrNull,
            expiresInSeconds = (payload["expires_in"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
            authMode = "oauth_device_code",
            discovery = discovery
        )
        saveTokens(tokens)
        return tokens
    }

    /** Poora device login ek saath (discovery → code → poll → store). */
    suspend fun loginWithDeviceCode(
        onDeviceCode: suspend (XaiDeviceCode) -> Unit
    ): OAuthTokens {
        val discovery = fetchDiscovery()
        val device = requestDeviceCode()
        onDeviceCode(device)
        return completeDeviceLogin(device, discovery)
    }

    // ---------------------------------------------------------------
    // Refresh + resolve
    // ---------------------------------------------------------------

    /**
     * Asal `_xai_proactive_refresh_skew_seconds` — bachi hui
     * lifetime 45 minute se kam ho toh skew 120s, warna 3600s;
     * `exp` pata na ho toh 3600s.
     */
    fun proactiveRefreshSkewSeconds(accessToken: String?): Int {
        val exp = OAuthJwt.expirySeconds(accessToken) ?: return NOMINAL_REFRESH_SKEW_SECONDS
        val remaining = exp - Instant.now().epochSecond
        if (remaining > 0 && remaining <= 45 * 60) {
            return minOf(120, NOMINAL_REFRESH_SKEW_SECONDS)
        }
        return NOMINAL_REFRESH_SKEW_SECONDS
    }

    /**
     * Sirf refresh. Token endpoint pehle validate hota hai (asal
     * refresh cached endpoints ko dobara jaanchta hai).
     */
    suspend fun refreshPure(refreshToken: String, tokenEndpoint: String): OAuthTokens {
        val endpoint = validateOAuthEndpoint(tokenEndpoint, "token")
        val response = oauthHttpFormPost(
            http, endpoint,
            mapOf(
                "grant_type" to "refresh_token",
                "client_id" to CLIENT_ID,
                "refresh_token" to refreshToken
            ),
            OAUTH_FORM_HEADERS, 30
        )
        if (response.statusCode == 403) {
            throw OAuthException(
                "xAI OAuth refresh ko 403 mila — yeh aam taur par tier/entitlement " +
                    "gate hota hai: SuperGrok / X Premium ki OAuth entitlement is " +
                    "account par uplabdh nahi lagti. Web par x.ai par apna plan " +
                    "jaanchho, ya XAI_API_KEY wala raasta use karo.",
                PROVIDER_ID, "xai_oauth_tier_denied", reloginRequired = false
            )
        }
        if (response.statusCode != 200) {
            throw OAuthException(
                "xAI token refresh failed with status ${response.statusCode}.",
                PROVIDER_ID, "xai_refresh_failed",
                reloginRequired = response.statusCode == 400 || response.statusCode == 401
            )
        }
        val payload = response.jsonObjectOrNull()
            ?: throw OAuthException(
                "xAI refresh response samajh nahi aaya.",
                PROVIDER_ID, "xai_refresh_invalid_json", reloginRequired = false
            )
        val access = (payload["access_token"] as? JsonPrimitive)?.contentOrNull
        if (access.isNullOrBlank()) {
            throw OAuthException(
                "xAI refresh response me access_token nahi mila.",
                PROVIDER_ID, "xai_refresh_missing_access_token", reloginRequired = false
            )
        }
        return tokensFromPayload(
            access = access,
            refresh = (payload["refresh_token"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: refreshToken,
            idToken = (payload["id_token"] as? JsonPrimitive)?.contentOrNull,
            tokenType = (payload["token_type"] as? JsonPrimitive)?.contentOrNull,
            expiresInSeconds = (payload["expires_in"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
            authMode = null,
            discovery = null
        )
    }

    private fun tokensFromPayload(
        access: String,
        refresh: String?,
        idToken: String?,
        tokenType: String?,
        expiresInSeconds: Long?,
        authMode: String?,
        discovery: XaiDiscovery?
    ): OAuthTokens {
        val extras = LinkedHashMap<String, String>()
        if (discovery != null) {
            extras[EXTRA_TOKEN_ENDPOINT] = discovery.tokenEndpoint
            extras[EXTRA_AUTHORIZATION_ENDPOINT] = discovery.authorizationEndpoint
        }
        val expiresAtMs = if (expiresInSeconds != null) {
            System.currentTimeMillis() + expiresInSeconds * 1000L
        } else {
            OAuthJwt.expirySeconds(access)?.let { it * 1000L }
        }
        return OAuthTokens(
            accessToken = access,
            refreshToken = refresh?.takeIf { it.isNotBlank() },
            tokenType = tokenType?.takeIf { it.isNotBlank() } ?: "Bearer",
            idToken = idToken?.takeIf { it.isNotBlank() },
            expiresAtMs = expiresAtMs,
            authMode = authMode,
            extras = extras
        )
    }

    /** Tokens store karo + current access token aam key slot me mirror karo. */
    fun saveTokens(tokens: OAuthTokens) {
        val previous = readTokens()
        val mergedExtras = LinkedHashMap<String, String>()
        if (previous != null) mergedExtras.putAll(previous.extras)
        mergedExtras.putAll(tokens.extras)
        val stamped = tokens.copy(
            lastRefresh = oauthUtcNowZ(),
            // Refresh auth_mode NA badle (asal vyavhaar) — purana mode bana rahe.
            authMode = tokens.authMode ?: previous?.authMode ?: "oauth_device_code",
            extras = mergedExtras
        )
        keyStore.setOAuthTokens(PROVIDER_ID, stamped)
        keyStore.setApiKey(PROVIDER_ID, stamped.accessToken)
    }

    fun readTokens(): OAuthTokens? = keyStore.getOAuthTokens(PROVIDER_ID)

    /**
     * Turn se pehle wala resolve — expiring ho (proactive skew) ya
     * [forceRefresh] ho toh refresh; terminal refresh error par
     * tokens quarantine (bundle saaf) karke error aage.
     */
    suspend fun resolveRuntimeCredentials(forceRefresh: Boolean = false): XaiRuntimeCredentials {
        var tokens = readTokens()
            ?: throw OAuthException(
                "xAI OAuth login nahi hai. Pehle xAI se login karo.",
                PROVIDER_ID, "xai_not_logged_in", reloginRequired = true
            )
        val skew = proactiveRefreshSkewSeconds(tokens.accessToken)
        val needsRefresh = forceRefresh ||
            OAuthJwt.accessTokenIsExpiring(tokens.accessToken, skew)
        if (needsRefresh) {
            val refreshToken = tokens.refreshToken
            if (refreshToken.isNullOrBlank()) {
                throw OAuthException(
                    "xAI refresh token nahi hai. Dobara login karo.",
                    PROVIDER_ID, "xai_refresh_missing", reloginRequired = true
                )
            }
            val endpoint = tokens.extras[EXTRA_TOKEN_ENDPOINT]
                ?.takeIf { it.isNotBlank() }
                ?: fetchDiscovery().tokenEndpoint
            val refreshed = try {
                refreshPure(refreshToken, endpoint)
            } catch (e: OAuthException) {
                if (e.code == "xai_refresh_failed" && e.reloginRequired) {
                    // Terminal error — asal quarantine: bundle mitao
                    // taaki agla resolve seedha relogin maange.
                    keyStore.clearOAuthTokens(PROVIDER_ID)
                    keyStore.clearApiKey(PROVIDER_ID)
                }
                throw e
            }
            saveTokens(refreshed)
            tokens = refreshed
        } else {
            keyStore.setApiKey(PROVIDER_ID, tokens.accessToken)
        }
        return XaiRuntimeCredentials(
            provider = PROVIDER_ID,
            baseUrl = validateInferenceBaseUrl(baseUrlOverride()),
            apiKey = tokens.accessToken,
            source = "oauth",
            lastRefresh = tokens.lastRefresh
        )
    }
}
