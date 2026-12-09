package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * §5 OAuth providers — saajha buniyaad (asal `hermes_cli/auth.py` +
 * `auth_constants.py` + `auth_device_flow.py` ke saajhe hisso ka
 * Android roop).
 *
 * Yahan hai:
 *  - [OAuthTokens] — auth.json ke provider-state jaisa token bundle
 *    (asal roop: `tokens{access_token, refresh_token, …}` +
 *    `last_refresh` + `auth_mode`). Yeh bundle SIRF
 *    [ProviderKeyStore] ke Keystore-encrypted hisse me rehta hai.
 *  - [OAuthException] — asal `AuthError` (message + provider + code
 *    + relogin_required + retry_after).
 *  - JWT claims padhna (expiry ke liye), PKCE jodi banana, form/JSON
 *    HTTP madad, aur RFC 8628 device-code token poller (asal
 *    `_poll_device_token_generic` ka port).
 *
 * Koi key/token yahan hardcode NAHI hai; OAuth client IDs har
 * provider file me wahi hain jo asal CLI public identifiers ke roop
 * me bhejta hai.
 */

/** RFC 8628 device-code grant ka URN (asal `DEVICE_CODE_GRANT_TYPE`). */
const val OAUTH_DEVICE_CODE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"

/** Asal `OAUTH_FORM_HEADERS` — token endpoints ke liye. */
val OAUTH_FORM_HEADERS: Map<String, String> = mapOf(
    "Content-Type" to "application/x-www-form-urlencoded",
    "Accept" to "application/json"
)

/** Asal `AuthError` ka Android roop. */
class OAuthException(
    message: String,
    val provider: String = "",
    val code: String? = null,
    val reloginRequired: Boolean = false,
    val retryAfterSeconds: Long? = null,
    val oauthErrorCode: String = ""
) : Exception(message)

/**
 * Ek OAuth provider ka token bundle — asal auth.json ke
 * `providers.<id>` state ke `tokens` hisse jaisa, `last_refresh` /
 * `auth_mode` samet. Provider-khaas extra cheezein (xAI discovery
 * endpoints, Copilot ka exchanged JWT cache, Qwen ka resource_url)
 * [extras] me rehti hain — asal Python bhi provider state me aisi hi
 * extra keys rakhta hai.
 */
data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    val tokenType: String = "Bearer",
    val idToken: String? = null,
    /** Token ki miyaad (epoch millis) — jab endpoint deta hai. Codex/xAI JWT `exp` se padhte hain, Qwen `expiry_date` rakhta hai. */
    val expiresAtMs: Long? = null,
    /** Aakhri refresh ka samay (ISO UTC, asal `last_refresh`). */
    val lastRefresh: String? = null,
    /** Asal `auth_mode` (codex: "chatgpt", xai: "oauth_device_code", …). */
    val authMode: String? = null,
    val extras: Map<String, String> = emptyMap()
)

/** Asal `_utc_now_z()` — ISO UTC timestamp ("…Z"). */
fun oauthUtcNowZ(): String = DateTimeFormatter.ISO_INSTANT.format(Instant.now())

/** JWT claims padhna — asal `_decode_jwt_claims` ka port (bina signature jaanch ke, sirf `exp` jaise claims ke liye). */
object OAuthJwt {

    private val json = Json { ignoreUnknownKeys = true }

    fun decodeClaims(token: String?): JsonObject? {
        if (token.isNullOrBlank()) return null
        val parts = token.split(".")
        if (parts.size < 2) return null
        val payload = try {
            val decoder = Base64.getUrlDecoder()
            var segment = parts[1]
            val remainder = segment.length % 4
            if (remainder != 0) segment += "=".repeat(4 - remainder)
            String(decoder.decode(segment), Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        return try {
            json.parseToJsonElement(payload) as? JsonObject
        } catch (e: Exception) {
            null
        }
    }

    /** JWT ka `exp` (epoch seconds); na ho / number na ho toh null. */
    fun expirySeconds(token: String?): Long? {
        val claims = decodeClaims(token) ?: return null
        val exp = claims["exp"] as? JsonPrimitive ?: return null
        return exp.contentOrNull?.toDoubleOrNull()?.toLong()
    }

    /**
     * Asal `_access_token_is_expiring` — `exp` number ho aur
     * `exp <= now + max(0, skew)` ho tabhi true; `exp` na ho toh
     * false (asal Python bhi aisa hi karta hai).
     */
    fun accessTokenIsExpiring(token: String?, skewSeconds: Int): Boolean {
        val exp = expirySeconds(token) ?: return false
        val now = Instant.now().epochSecond
        return exp <= now + maxOf(0, skewSeconds)
    }
}

/** PKCE jodi — asal `_generate_pkce()` ka port (S256). */
object OAuthPkce {

    /** base64url(random 64 bytes), padding hata kar, zyada se zyada 128 akshar. */
    fun codeVerifier(): String {
        val bytes = ByteArray(64)
        SecureRandom().nextBytes(bytes)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        return if (encoded.length > 128) encoded.substring(0, 128) else encoded
    }

    /** base64url(SHA-256(verifier)), padding hata kar. */
    fun codeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /** OAuth `state` ke liye random url-safe string (asal `secrets.token_urlsafe(32)` jaisa). */
    fun randomState(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

/** OAuth HTTP jawab — status + body + headers (OkHttp execute kisi bhi status par exception NAHI phenkta). */
class OAuthHttpResponse(
    val statusCode: Int,
    val body: String,
    val headers: Headers
) {
    fun header(name: String): String? = headers[name]

    fun jsonObjectOrNull(): JsonObject? {
        if (body.isBlank()) return null
        return try {
            OAuthJsonSupport.instance.parseToJsonElement(body) as? JsonObject
        } catch (e: Exception) {
            null
        }
    }
}

internal object OAuthJsonSupport {
    val instance = Json { ignoreUnknownKeys = true }
}

private fun oauthClientWithTimeout(http: OkHttpClient, timeoutSeconds: Long): OkHttpClient =
    http.newBuilder().callTimeout(timeoutSeconds.coerceAtLeast(1), TimeUnit.SECONDS).build()

private suspend fun oauthExecute(http: OkHttpClient, request: Request, timeoutSeconds: Long): OAuthHttpResponse =
    withContext(Dispatchers.IO) {
        oauthClientWithTimeout(http, timeoutSeconds).newCall(request).execute().use { response ->
            OAuthHttpResponse(
                statusCode = response.code,
                body = response.body?.string() ?: "",
                headers = response.headers
            )
        }
    }

/** application/x-www-form-urlencoded POST (asal httpx form post jaisa). */
suspend fun oauthHttpFormPost(
    http: OkHttpClient,
    url: String,
    form: Map<String, String>,
    headers: Map<String, String> = OAUTH_FORM_HEADERS,
    timeoutSeconds: Long = 20
): OAuthHttpResponse {
    val bodyBuilder = FormBody.Builder()
    for ((name, value) in form) bodyBuilder.add(name, value)
    val builder = Request.Builder().url(url).post(bodyBuilder.build())
    for ((name, value) in headers) builder.header(name, value)
    return oauthExecute(http, builder.build(), timeoutSeconds)
}

/** JSON POST (Codex device endpoints JSON body bhej-te hain). */
suspend fun oauthHttpJsonPost(
    http: OkHttpClient,
    url: String,
    jsonBody: String,
    headers: Map<String, String> = emptyMap(),
    timeoutSeconds: Long = 20
): OAuthHttpResponse {
    val builder = Request.Builder().url(url)
        .post(jsonBody.toRequestBody("application/json".toMediaType()))
    for ((name, value) in headers) builder.header(name, value)
    return oauthExecute(http, builder.build(), timeoutSeconds)
}

/** JSON GET (xAI discovery, Copilot token exchange). */
suspend fun oauthHttpGet(
    http: OkHttpClient,
    url: String,
    headers: Map<String, String> = emptyMap(),
    timeoutSeconds: Long = 20
): OAuthHttpResponse {
    val builder = Request.Builder().url(url).get()
    for ((name, value) in headers) builder.header(name, value)
    return oauthExecute(http, builder.build(), timeoutSeconds)
}

/** Retry-After header (seconds) — na mile toh null. */
fun OAuthHttpResponse.retryAfterSeconds(): Long? =
    header("Retry-After")?.trim()?.toLongOrNull()

/**
 * Asal `_poll_device_token_generic` ka port — RFC 8628 token polling:
 *
 *  - 200 → payload validate karke wapas (validate exception phenke
 *    toh wahi aage).
 *  - `authorization_pending` → interval bhar so kar dobara.
 *  - `slow_down` → interval +1 (zyada se zyada 30s).
 *  - Non-JSON jawab 408/429/5xx (ya `x-vercel-mitigated` wala 403)
 *    → edge/CDN wali rukawat maankar backoff (Retry-After ka
 *    samman, 60s cap, deadline ke andar).
 *  - Baaki error → [onError] se bana [OAuthException].
 *  - Deadline khatm → [onTimeout] se bana exception.
 *
 * [post] har daur me token endpoint par POST karta hai aur
 * [OAuthHttpResponse] deta hai; transport exception seedha aage
 * badhta hai (asal poller bhi httpx exception ko nahi rokta).
 */
suspend fun pollDeviceTokenGeneric(
    expiresInSeconds: Int,
    initialIntervalSeconds: Int,
    post: suspend () -> OAuthHttpResponse,
    validateSuccess: (JsonObject) -> Unit,
    onError: (OAuthHttpResponse, JsonObject) -> OAuthException,
    onNonJsonError: (OAuthHttpResponse) -> OAuthException,
    onTimeout: () -> OAuthException
): JsonObject {
    val deadlineMs = System.currentTimeMillis() + maxOf(1, expiresInSeconds) * 1000L
    var intervalSeconds = maxOf(1, initialIntervalSeconds)
    var edgeBackoffSeconds = 0.0
    while (System.currentTimeMillis() < deadlineMs) {
        val response = post()
        if (response.statusCode == 200) {
            val payload = response.jsonObjectOrNull() ?: throw onNonJsonError(response)
            validateSuccess(payload)
            return payload
        }
        val errorPayload = response.jsonObjectOrNull()
        if (errorPayload == null) {
            val status = response.statusCode
            val edgeBlocked = status == 408 || status == 429 || status >= 500 ||
                (status == 403 && response.header("x-vercel-mitigated") != null)
            if (edgeBlocked) {
                val retryAfter = response.header("Retry-After")?.trim()?.toDoubleOrNull()
                edgeBackoffSeconds = if (retryAfter != null) {
                    minOf(maxOf(intervalSeconds.toDouble(), retryAfter), 60.0)
                } else {
                    minOf(
                        maxOf(maxOf(edgeBackoffSeconds * 2, intervalSeconds * 2.0), 5.0),
                        60.0
                    )
                }
                val remainingMs = deadlineMs - System.currentTimeMillis()
                val sleepMs = minOf(edgeBackoffSeconds * 1000.0, remainingMs.toDouble())
                if (sleepMs > 0) delay(sleepMs.toLong())
                continue
            }
            throw onNonJsonError(response)
        }
        edgeBackoffSeconds = 0.0
        val errorCode = (errorPayload["error"] as? JsonPrimitive)?.contentOrNull ?: ""
        when (errorCode) {
            "authorization_pending" -> delay(intervalSeconds * 1000L)
            "slow_down" -> {
                intervalSeconds = minOf(intervalSeconds + 1, 30)
                delay(intervalSeconds * 1000L)
            }
            else -> throw onError(response, errorPayload)
        }
    }
    throw onTimeout()
}
