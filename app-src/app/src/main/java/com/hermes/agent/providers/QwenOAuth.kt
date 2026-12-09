package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient

/**
 * §5 — Qwen OAuth (asal `hermes_cli/auth_qwen.py` ka Android port).
 *
 * Asal Hermes Qwen ko KABHI khud login nahi karta: bahari Qwen CLI
 * (`qwen auth qwen-oauth`) device flow chalata hai aur
 * `~/.qwen/oauth_creds.json` likhta hai; Hermes us file ko padhkar
 * sirf refresh karta hai (`auth_type = "oauth_external"`). Qwen ka
 * device-code endpoint Hermes source me hai hi nahi — isliye yahan
 * bhi koi login endpoint invent NAHI kiya gaya hai.
 *
 * Android roop:
 *  - [importCliCredentials] — Qwen CLI ki credentials file ka JSON
 *    (user file share/paste se de) encrypted OAuth bundle me
 *    import hota hai.
 *  - Refresh bilkul asal jaisa: `chat.qwen.ai` token endpoint,
 *    wahi public client id, 120s skew, `expiry_date` epoch MILLIS.
 *  - Base URL = override ya `https://portal.qwen.ai/v1`.
 */
class QwenOAuth(
    private val keyStore: ProviderKeyStore,
    private val http: OkHttpClient = localProbeHttpClient,
    private val baseUrlOverride: () -> String? = { null }
) {
    companion object {
        const val PROVIDER_ID = "qwen-oauth"
        /** Qwen CLI ka public OAuth client id (asal source me aisa hi hai). */
        const val CLIENT_ID = "f0304373b74a44d2b584a3fb70ca9e56"
        const val TOKEN_URL = "https://chat.qwen.ai/api/v1/oauth2/token"
        const val DEFAULT_BASE_URL = "https://portal.qwen.ai/v1"
        const val DEFAULT_RESOURCE_URL = "portal.qwen.ai"
        const val REFRESH_SKEW_SECONDS = 120
        const val EXTRA_RESOURCE_URL = "resource_url"
        private const val DEFAULT_EXPIRES_IN_SECONDS = 6 * 60 * 60L
    }

    data class QwenRuntimeCredentials(
        val provider: String,
        val baseUrl: String,
        val apiKey: String,
        val source: String,
        val expiresAtMs: Long?
    )

    /**
     * Qwen CLI ki `oauth_creds.json` file ka content import karo.
     * Shape: {access_token, refresh_token, token_type, resource_url,
     * expiry_date (epoch millis)}.
     */
    fun importCliCredentials(jsonText: String): OAuthTokens {
        val cleaned = jsonText.trim().removePrefix("\uFEFF")
        val obj = try {
            OAuthJsonSupport.instance.parseToJsonElement(cleaned) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: throw OAuthException(
            "Qwen credentials file ka JSON samajh nahi aaya.",
            PROVIDER_ID, "qwen_auth_invalid"
        )
        val access = (obj["access_token"] as? JsonPrimitive)?.contentOrNull
        if (access.isNullOrBlank()) {
            throw OAuthException(
                "Qwen credentials me access_token nahi mila.",
                PROVIDER_ID, "qwen_auth_invalid"
            )
        }
        val tokens = OAuthTokens(
            accessToken = access,
            refreshToken = (obj["refresh_token"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() },
            tokenType = (obj["token_type"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: "Bearer",
            expiresAtMs = (obj["expiry_date"] as? JsonPrimitive)?.contentOrNull
                ?.toDoubleOrNull()?.toLong(),
            authMode = "oauth_external",
            extras = resourceExtras(
                (obj["resource_url"] as? JsonPrimitive)?.contentOrNull
            )
        )
        saveTokens(tokens)
        return tokens
    }

    /** Seedha token joda import (file ke bina wala raasta). */
    fun importTokens(
        accessToken: String,
        refreshToken: String?,
        expiryDateMs: Long?,
        resourceUrl: String?
    ): OAuthTokens {
        if (accessToken.isBlank()) {
            throw OAuthException(
                "Qwen access token khaali hai.",
                PROVIDER_ID, "qwen_auth_invalid"
            )
        }
        val tokens = OAuthTokens(
            accessToken = accessToken.trim(),
            refreshToken = refreshToken?.takeIf { it.isNotBlank() },
            expiresAtMs = expiryDateMs,
            authMode = "oauth_external",
            extras = resourceExtras(resourceUrl)
        )
        saveTokens(tokens)
        return tokens
    }

    private fun resourceExtras(resourceUrl: String?): Map<String, String> {
        val value = resourceUrl?.takeIf { it.isNotBlank() } ?: return emptyMap()
        return mapOf(EXTRA_RESOURCE_URL to value)
    }

    /** Asal skew niyam: expiry parse na ho toh expiring maano. */
    fun isExpiring(tokens: OAuthTokens): Boolean {
        val expiry = tokens.expiresAtMs ?: return true
        val nowWithSkewMs = (System.currentTimeMillis() / 1000L + REFRESH_SKEW_SECONDS) * 1000L
        return nowWithSkewMs >= expiry
    }

    /** Sirf refresh — asal endpoint/shape, 20s timeout. */
    suspend fun refresh(tokens: OAuthTokens): OAuthTokens {
        val refreshToken = tokens.refreshToken
        if (refreshToken.isNullOrBlank()) {
            throw OAuthException(
                "Qwen refresh token nahi hai. Qwen CLI se dobara login karke credentials import karo.",
                PROVIDER_ID, "qwen_refresh_missing", reloginRequired = true
            )
        }
        val response = oauthHttpFormPost(
            http, TOKEN_URL,
            mapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
                "client_id" to CLIENT_ID
            ),
            OAUTH_FORM_HEADERS, 20
        )
        if (response.statusCode != 200) {
            throw OAuthException(
                "Qwen token refresh failed with status ${response.statusCode}: ${response.body.take(200)}",
                PROVIDER_ID, "qwen_refresh_failed",
                reloginRequired = response.statusCode == 400 || response.statusCode == 401
            )
        }
        val payload = response.jsonObjectOrNull()
            ?: throw OAuthException(
                "Qwen refresh response samajh nahi aaya.",
                PROVIDER_ID, "qwen_refresh_failed"
            )
        val access = (payload["access_token"] as? JsonPrimitive)?.contentOrNull
        if (access.isNullOrBlank()) {
            throw OAuthException(
                "Qwen refresh response me access_token nahi mila.",
                PROVIDER_ID, "qwen_refresh_failed"
            )
        }
        val expiresIn = (payload["expires_in"] as? JsonPrimitive)?.contentOrNull
            ?.toLongOrNull() ?: DEFAULT_EXPIRES_IN_SECONDS
        val resourceUrl = (payload["resource_url"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: tokens.extras[EXTRA_RESOURCE_URL]
            ?: DEFAULT_RESOURCE_URL
        val refreshed = OAuthTokens(
            accessToken = access,
            refreshToken = (payload["refresh_token"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: refreshToken,
            tokenType = (payload["token_type"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: "Bearer",
            expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            authMode = "oauth_external",
            extras = mapOf(EXTRA_RESOURCE_URL to resourceUrl)
        )
        saveTokens(refreshed)
        return refreshed
    }

    /** Tokens store karo + current access token aam key slot me mirror karo. */
    fun saveTokens(tokens: OAuthTokens) {
        val stamped = tokens.copy(
            lastRefresh = tokens.lastRefresh ?: oauthUtcNowZ(),
            authMode = tokens.authMode ?: "oauth_external"
        )
        keyStore.setOAuthTokens(PROVIDER_ID, stamped)
        keyStore.setApiKey(PROVIDER_ID, stamped.accessToken)
    }

    fun readTokens(): OAuthTokens? = keyStore.getOAuthTokens(PROVIDER_ID)

    /**
     * Turn se pehle wala resolve — expiring ho toh refresh karke
     * store + mirror; base URL override ya portal default.
     */
    suspend fun resolveRuntimeCredentials(
        forceRefresh: Boolean = false,
        refreshIfExpiring: Boolean = true
    ): QwenRuntimeCredentials {
        var tokens = readTokens()
            ?: throw OAuthException(
                "Qwen credentials nahi hain. Qwen CLI se login karke oauth_creds.json import karo.",
                PROVIDER_ID, "qwen_not_logged_in", reloginRequired = true
            )
        if (forceRefresh || (refreshIfExpiring && isExpiring(tokens))) {
            tokens = refresh(tokens)
        } else {
            keyStore.setApiKey(PROVIDER_ID, tokens.accessToken)
        }
        val override = baseUrlOverride()?.takeIf { it.isNotBlank() }
        return QwenRuntimeCredentials(
            provider = PROVIDER_ID,
            baseUrl = override ?: DEFAULT_BASE_URL,
            apiKey = tokens.accessToken,
            source = "qwen-cli",
            expiresAtMs = tokens.expiresAtMs
        )
    }
}
