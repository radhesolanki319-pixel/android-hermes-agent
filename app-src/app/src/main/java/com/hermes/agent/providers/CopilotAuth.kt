package com.hermes.agent.providers

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.time.Instant

/**
 * §5 — GitHub Copilot (asal `hermes_cli/copilot_auth.py` ka Android
 * port).
 *
 * Copilot ka "refresh" aam OAuth jaisa nahi hai: lambe samay wala
 * GitHub token (device flow se mila `ghu_*`, ya `gho_*` /
 * `github_pat_*`) ko har session me ek chhote TTL wale Copilot API
 * token se **exchange** kiya jata hai
 * (`api.github.com/copilot_internal/v2/token`). Wahi exchanged
 * token chat ke liye bearer banta hai.
 *
 * Android roop ke antar (jaan-boojh kar):
 *  - Python exchanged JWT ko plaintext `.copilot_jwt.json` (0600)
 *    file me rakhta hai; yahan woh Keystore-encrypted OAuth bundle
 *    ke extras me rehta hai — zyada surakshit, kaam waisa hi.
 *  - Python ka resolution order env vars (`COPILOT_GITHUB_TOKEN` →
 *    `GH_TOKEN` → `GITHUB_TOKEN`) aur `gh auth token` subprocess
 *    hai — Android par na env hai na `gh`; yahan stored raw token
 *    hi source hai. Settings me user ka rakha GitHub token (sahi
 *    prefix wala) OAuth bundle par jeet-ta hai (env-priority jaisa
 *    vyavhaar) aur bundle me adopt ho jata hai.
 *  - Exchange fail ho toh asal ki tarah RAW token hi bearer ban
 *    jata hai (fallback).
 *
 * Client id VS Code ke GitHub App ki public id hai — asal CLI bhi
 * wahi use karta hai (`ghu_*` tokens ke liye).
 */
class CopilotAuth(
    private val keyStore: ProviderKeyStore,
    private val http: OkHttpClient = localProbeHttpClient
) {
    companion object {
        const val PROVIDER_ID = "copilot"
        /** VS Code GitHub App ki public OAuth client id (asal CLI bhi yahi use karta hai). */
        const val OAUTH_CLIENT_ID = "Iv1.b507a08c87ecfe98"
        const val TOKEN_EXCHANGE_URL = "https://api.github.com/copilot_internal/v2/token"
        const val EDITOR_VERSION = "vscode/1.104.1"
        const val EXCHANGE_USER_AGENT = "GitHubCopilotChat/0.26.7"
        const val DEFAULT_BASE_URL = "https://api.githubcopilot.com"
        const val JWT_REFRESH_MARGIN_SECONDS = 120
        const val EXTRA_JWT = "jwt"
        const val EXTRA_JWT_EXPIRES_AT = "jwt_expires_at"
        const val EXTRA_JWT_BASE_URL = "jwt_base_url"
        const val EXTRA_RAW_FINGERPRINT = "raw_fingerprint"
        private val SUPPORTED_PREFIXES = listOf("gho_", "github_pat_", "ghu_")
        private val PERMANENT_EXCHANGE_STATUSES = setOf(401, 403, 404)
    }

    data class CopilotDeviceCode(
        val userCode: String,
        val deviceCode: String,
        val verificationUri: String,
        val intervalSeconds: Int
    )

    data class CopilotExchangedToken(
        val apiToken: String,
        val expiresAtSeconds: Long,
        val baseUrl: String?
    )

    // Memory cache (asal _exchanged_token_cache) + negative cache.
    private data class CachedExchange(val exchanged: CopilotExchangedToken, val fingerprint: String)
    private var memoryCache: CachedExchange? = null
    private val negativeCacheUntilMs = HashMap<String, Long>()

    /** SHA-256(raw) ke pehle 16 hex akshar — asal cache key jaisa. */
    fun fingerprint(rawToken: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawToken.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in digest) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString().substring(0, 16)
    }

    /**
     * Asal `validate_copilot_token` — (sahi hai?, sandesh).
     * Classic PAT (`ghp_`) saaf mana hota hai, bilkul asal jaise.
     */
    fun validateToken(token: String): Pair<Boolean, String> {
        val trimmed = token.trim()
        if (trimmed.startsWith("ghp_")) {
            return Pair(
                false,
                "Classic Personal Access Token (ghp_) Copilot ke saath kaam nahi karta. " +
                    "OAuth device flow se login karo (ghu_ token milega), ya fine-grained " +
                    "PAT (github_pat_) / OAuth token (gho_) use karo."
            )
        }
        for (prefix in SUPPORTED_PREFIXES) {
            if (trimmed.startsWith(prefix)) return Pair(true, "")
        }
        return Pair(
            false,
            "Yeh token Copilot ke supported prefixes (gho_, ghu_, github_pat_) se shuru nahi hota."
        )
    }

    // ---------------------------------------------------------------
    // Device-code login (GitHub)
    // ---------------------------------------------------------------

    suspend fun requestDeviceCode(host: String = "github.com"): CopilotDeviceCode? {
        val domain = host.trim().ifBlank { "github.com" }
        val response = try {
            oauthHttpFormPost(
                http, "https://$domain/login/device/code",
                mapOf("client_id" to OAUTH_CLIENT_ID, "scope" to "read:user"),
                mapOf("Accept" to "application/json", "User-Agent" to "HermesAgent/1.0"),
                20
            )
        } catch (e: Exception) {
            return null
        }
        val payload = response.jsonObjectOrNull() ?: return null
        val deviceCode = (payload["device_code"] as? JsonPrimitive)?.contentOrNull
        val userCode = (payload["user_code"] as? JsonPrimitive)?.contentOrNull
        if (deviceCode.isNullOrBlank() || userCode.isNullOrBlank()) return null
        val verification = (payload["verification_uri"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: "https://github.com/login/device"
        val interval = (payload["interval"] as? JsonPrimitive)?.contentOrNull
            ?.toIntOrNull() ?: 5
        return CopilotDeviceCode(userCode, deviceCode, verification, maxOf(1, interval))
    }

    /**
     * Raw GitHub token ka intezaar — har daur interval + 3s safety
     * margin (asal vyavhaar); `slow_down` par server interval ya +5;
     * `expired_token` / `access_denied` terminal. Safal ho toh raw
     * token OAuth bundle me store bhi ho jata hai.
     */
    suspend fun pollDeviceCode(
        device: CopilotDeviceCode,
        host: String = "github.com",
        timeoutSeconds: Int = 300
    ): String? {
        val domain = host.trim().ifBlank { "github.com" }
        var interval = maxOf(1, device.intervalSeconds)
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay((interval + 3) * 1000L)
            val payload = try {
                val response = oauthHttpFormPost(
                    http, "https://$domain/login/oauth/access_token",
                    mapOf(
                        "client_id" to OAUTH_CLIENT_ID,
                        "device_code" to device.deviceCode,
                        "grant_type" to OAUTH_DEVICE_CODE_GRANT_TYPE
                    ),
                    mapOf("Accept" to "application/json", "User-Agent" to "HermesAgent/1.0"),
                    20
                )
                response.jsonObjectOrNull()
            } catch (e: Exception) {
                null
            } ?: continue
            val access = (payload["access_token"] as? JsonPrimitive)?.contentOrNull
            if (!access.isNullOrBlank()) {
                saveRawToken(access)
                return access
            }
            val error = (payload["error"] as? JsonPrimitive)?.contentOrNull ?: ""
            when (error) {
                "authorization_pending" -> {
                    // Intezaar jaari.
                }
                "slow_down" -> {
                    val serverInterval = (payload["interval"] as? JsonPrimitive)
                        ?.contentOrNull?.toIntOrNull()
                    interval = if (serverInterval != null && serverInterval > 0) {
                        serverInterval
                    } else {
                        interval + 5
                    }
                }
                "" -> {
                    // Khaali jawab — agla daur.
                }
                else -> return null // expired_token / access_denied / anya terminal
            }
        }
        return null
    }

    /** Poora device login ek saath. */
    suspend fun deviceCodeLogin(
        host: String = "github.com",
        timeoutSeconds: Int = 300,
        onDeviceCode: suspend (CopilotDeviceCode) -> Unit
    ): String? {
        val device = requestDeviceCode(host) ?: return null
        onDeviceCode(device)
        return pollDeviceCode(device, host, timeoutSeconds)
    }

    // ---------------------------------------------------------------
    // Raw token resolution + storage
    // ---------------------------------------------------------------

    /** Raw GitHub token bundle me rakho (purana exchanged JWT cache naye raw ke liye bekaar — saaf). */
    fun saveRawToken(rawToken: String) {
        val trimmed = rawToken.trim()
        val existing = keyStore.getOAuthTokens(PROVIDER_ID)
        val sameRaw = existing != null && existing.accessToken == trimmed
        val extras = if (sameRaw) existing.extras else emptyMap()
        keyStore.setOAuthTokens(
            PROVIDER_ID,
            OAuthTokens(
                accessToken = trimmed,
                authMode = "device_code",
                lastRefresh = existing?.lastRefresh,
                extras = extras
            )
        )
    }

    /** Bina store badle raw token dekho (status jaanch ke liye). */
    fun peekRawToken(): String? {
        val stored = keyStore.getOAuthTokens(PROVIDER_ID)?.accessToken
            ?.trim()?.takeIf { it.isNotBlank() }
        if (stored != null && validateToken(stored).first) return stored
        val slot = keyStore.getApiKey(PROVIDER_ID)?.trim()?.takeIf { it.isNotBlank() }
        if (slot != null && validateToken(slot).first) return slot
        return null
    }

    /**
     * Raw token resolve karo. Settings slot me user ka rakha sahi
     * GitHub token bundle par jeet-ta hai aur adopt ho jata hai;
     * slot me mirrored exchanged JWT (jo `tid=` se shuru hota hai,
     * raw prefixes se nahi) kabhi raw nahi banta.
     */
    fun resolveRawToken(): String? {
        val stored = keyStore.getOAuthTokens(PROVIDER_ID)?.accessToken
            ?.trim()?.takeIf { it.isNotBlank() }
        val slot = keyStore.getApiKey(PROVIDER_ID)?.trim()?.takeIf { it.isNotBlank() }
        if (slot != null && slot != stored && validateToken(slot).first) {
            saveRawToken(slot)
            return slot
        }
        if (stored != null && validateToken(stored).first) return stored
        if (slot != null && validateToken(slot).first) return slot
        return null
    }

    // ---------------------------------------------------------------
    // Token exchange (asal "refresh")
    // ---------------------------------------------------------------

    private fun deriveBaseUrlFromProxyEp(apiToken: String): String? {
        val match = Regex("(?:^|;)\\s*proxy-ep=([^;\\s]+)").find(apiToken) ?: return null
        var host = match.groupValues[1].trim()
        if (host.startsWith("https://")) host = host.removePrefix("https://")
        if (host.startsWith("http://")) host = host.removePrefix("http://")
        if (host.startsWith("proxy.")) host = "api." + host.removePrefix("proxy.")
        if (host.isBlank()) return null
        return "https://$host"
    }

    private fun exchangedFromStore(rawToken: String): CopilotExchangedToken? {
        val record = keyStore.getOAuthTokens(PROVIDER_ID) ?: return null
        if (record.extras[EXTRA_RAW_FINGERPRINT] != fingerprint(rawToken)) return null
        val jwt = record.extras[EXTRA_JWT]?.takeIf { it.isNotBlank() } ?: return null
        val expiresAt = record.extras[EXTRA_JWT_EXPIRES_AT]?.toLongOrNull() ?: return null
        val now = Instant.now().epochSecond
        if (expiresAt - JWT_REFRESH_MARGIN_SECONDS <= now) return null
        return CopilotExchangedToken(
            apiToken = jwt,
            expiresAtSeconds = expiresAt,
            baseUrl = record.extras[EXTRA_JWT_BASE_URL]?.takeIf { it.isNotBlank() }
        )
    }

    private fun persistExchanged(rawToken: String, exchanged: CopilotExchangedToken) {
        val existing = keyStore.getOAuthTokens(PROVIDER_ID)
        val extras = LinkedHashMap<String, String>()
        extras[EXTRA_JWT] = exchanged.apiToken
        extras[EXTRA_JWT_EXPIRES_AT] = exchanged.expiresAtSeconds.toString()
        extras[EXTRA_RAW_FINGERPRINT] = fingerprint(rawToken)
        val base = exchanged.baseUrl
        if (base != null) extras[EXTRA_JWT_BASE_URL] = base
        keyStore.setOAuthTokens(
            PROVIDER_ID,
            OAuthTokens(
                accessToken = existing?.accessToken?.takeIf { it.isNotBlank() } ?: rawToken,
                refreshToken = existing?.refreshToken,
                authMode = existing?.authMode ?: "device_code",
                lastRefresh = oauthUtcNowZ(),
                extras = extras
            )
        )
    }

    /** Exchange JSON lao — 3 koshish, permanent status par retry nahi (asal vyavhaar). */
    private suspend fun fetchExchangeJson(rawToken: String): JsonObject {
        val fp = fingerprint(rawToken)
        val blockedUntil = negativeCacheUntilMs[fp]
        if (blockedUntil != null && System.currentTimeMillis() < blockedUntil) {
            throw OAuthException(
                "Copilot token exchange haal me fail hua tha — thodi der baad phir koshish hogi.",
                PROVIDER_ID, "copilot_exchange_recently_failed"
            )
        }
        var lastError: Exception? = null
        var permanent = false
        var attempt = 1
        while (attempt <= 3) {
            try {
                val response = oauthHttpGet(
                    http, TOKEN_EXCHANGE_URL,
                    mapOf(
                        "Authorization" to "token $rawToken",
                        "Editor-Version" to EDITOR_VERSION,
                        "User-Agent" to EXCHANGE_USER_AGENT,
                        "Accept" to "application/json"
                    ),
                    15
                )
                if (response.statusCode == 200) {
                    val payload = response.jsonObjectOrNull()
                    if (payload != null) {
                        negativeCacheUntilMs.remove(fp)
                        return payload
                    }
                    lastError = OAuthException(
                        "Copilot token exchange ka jawab samajh nahi aaya.",
                        PROVIDER_ID, "copilot_exchange_failed"
                    )
                    permanent = false
                } else {
                    lastError = OAuthException(
                        "Copilot token exchange failed with status ${response.statusCode}.",
                        PROVIDER_ID, "copilot_exchange_failed"
                    )
                    permanent = response.statusCode in PERMANENT_EXCHANGE_STATUSES
                    if (permanent) break
                }
            } catch (e: OAuthException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                permanent = false
            }
            if (attempt < 3) delay(1500L * attempt)
            attempt++
        }
        val ttlSeconds = if (permanent) 1800L else 60L
        negativeCacheUntilMs[fp] = System.currentTimeMillis() + ttlSeconds * 1000L
        throw OAuthException(
            "Copilot token exchange failed: ${lastError?.message ?: "unknown error"}",
            PROVIDER_ID, "copilot_exchange_failed"
        )
    }

    /**
     * Raw token → chhote TTL wala Copilot API token. Memory cache →
     * encrypted store cache → network exchange (asal kram).
     */
    suspend fun exchangeToken(rawToken: String): CopilotExchangedToken {
        val fp = fingerprint(rawToken)
        val now = Instant.now().epochSecond
        val cached = memoryCache
        if (cached != null && cached.fingerprint == fp &&
            cached.exchanged.expiresAtSeconds - JWT_REFRESH_MARGIN_SECONDS > now
        ) {
            return cached.exchanged
        }
        val stored = exchangedFromStore(rawToken)
        if (stored != null) {
            memoryCache = CachedExchange(stored, fp)
            return stored
        }
        val payload = fetchExchangeJson(rawToken)
        val apiToken = (payload["token"] as? JsonPrimitive)?.contentOrNull
        if (apiToken.isNullOrBlank()) {
            throw OAuthException(
                "Copilot token exchange returned an empty token.",
                PROVIDER_ID, "copilot_exchange_failed"
            )
        }
        val expiresAt = (payload["expires_at"] as? JsonPrimitive)?.contentOrNull
            ?.toLongOrNull() ?: (now + 1800L)
        val endpoints = payload["endpoints"] as? JsonObject
        val endpointsApi = (endpoints?.get("api") as? JsonPrimitive)?.contentOrNull
            ?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        val exchanged = CopilotExchangedToken(
            apiToken = apiToken,
            expiresAtSeconds = expiresAt,
            baseUrl = endpointsApi ?: deriveBaseUrlFromProxyEp(apiToken)
        )
        memoryCache = CachedExchange(exchanged, fp)
        persistExchanged(rawToken, exchanged)
        return exchanged
    }

    /**
     * Chat ke liye usable token: exchange safal ho toh exchanged
     * JWT, warna asal fallback — raw token hi bearer. Dono surat me
     * usable token aam key slot me mirror hota hai. Raw token hi na
     * ho toh null.
     */
    suspend fun resolveApiToken(): CopilotExchangedToken? {
        val raw = resolveRawToken() ?: return null
        return try {
            val exchanged = exchangeToken(raw)
            keyStore.setApiKey(PROVIDER_ID, exchanged.apiToken)
            exchanged
        } catch (e: Exception) {
            keyStore.setApiKey(PROVIDER_ID, raw)
            CopilotExchangedToken(apiToken = raw, expiresAtSeconds = 0L, baseUrl = null)
        }
    }

    /**
     * Asal `get_copilot_request_headers` — Copilot ke editor
     * attribution headers. NOTE: maujooda OpenAiClient ke paas
     * per-profile header mechanism nahi hai, isliye yeh headers
     * abhi chat requests par NAHI lagte (dekho report ki seema);
     * function asal shape me taiyaar rakha hai taaki client support
     * aate hi wiring ek line ki ho.
     */
    fun copilotRequestHeaders(isAgentTurn: Boolean = true, isVision: Boolean = false): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Editor-Version"] = EDITOR_VERSION
        headers["User-Agent"] = "HermesAgent/1.0"
        headers["Copilot-Integration-Id"] = "vscode-chat"
        headers["Openai-Intent"] = "conversation-edits"
        headers["x-initiator"] = if (isAgentTurn) "agent" else "user"
        if (isVision) headers["Copilot-Vision-Request"] = "true"
        return headers
    }
}
