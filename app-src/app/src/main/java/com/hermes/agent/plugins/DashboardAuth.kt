package com.hermes.agent.plugins

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// =====================================================================
// Dashboard auth — Kotlin port of hermes_cli/dashboard_auth/base.py
// + plugins/dashboard_auth/_shared.py + the four bundled providers
// (basic / drain / nous / self_hosted).
//
// Design notes (Android roop, asal se farq):
// - HTTP injected interfaces ke through hota hai (HttpPoster/HttpGetter);
//   production wiring OkHttp se hogi (HermesApp wiring — alag file).
// - JWT verify java.security.Signature se hota hai (RS256/ES256/RS384/RS512/
//   ES384/ES512); PyJWT ka koi SDK Android par nahi. JWKS lookup injected
//   hai (JwksClient) taaki oracle me fake key se cross-check ho sake.
// - scrypt pure Kotlin hai (RFC 7914) — stdlib hashlib.scrypt ka roop.
// - Secrets kabhi log nahi hote; koi key yahan hardcode nahi.
// =====================================================================

// ---- Base: hermes_cli/dashboard_auth/base.py ----

data class DashboardSession(
    val userId: String,
    val email: String,
    val displayName: String,
    val orgId: String,
    val provider: String,
    val expiresAt: Long, // unix seconds; access_token ka exp claim
    val accessToken: String,
    val refreshToken: String,
)

data class TokenPrincipal(
    val principal: String,
    val provider: String,
    val scopes: List<String> = emptyList(),
)

data class LoginStart(
    val redirectUrl: String,
    val cookiePayload: Map<String, String>,
)

class ProviderError(message: String, cause: Throwable? = null) : Exception(message, cause)
class InvalidCodeError(message: String, cause: Throwable? = null) : Exception(message, cause)
class InvalidCredentialsError(message: String) : Exception(message)
class RefreshExpiredError(message: String) : Exception(message)

/** JWKS lookup failure kinds — PyJWT ke exception classes ka Android roop. */
sealed class JwksLookupFailure(message: String) : Exception(message) {
    /** Transport failure (PyJWKClientConnectionError) ya ajeeb JWKS shape. */
    class Connection(message: String) : JwksLookupFailure(message)
    /** Bearer JWT hi nahi hai (jwt.DecodeError). */
    class NotJwt(message: String) : JwksLookupFailure(message)
    /** JWKS mil gaya par is kid ki key nahi (PyJWKSetError). */
    class NoKeyForKid(message: String) : JwksLookupFailure(message)
    /** JWKS client ki aam galti (PyJWKClientError). */
    class ClientError(message: String) : JwksLookupFailure(message)
    /** Koi aur invalid-token galti (jwt.InvalidTokenError). */
    class InvalidToken(message: String) : JwksLookupFailure(message)
    /** Koi aur/anjaan galti. */
    class Other(message: String) : JwksLookupFailure(message)
}

/** Python repr() jaisa format anjaan exceptions ke liye (classify fallback). */
private fun pythonExceptionRepr(exc: Throwable): String {
    val name = when (exc) {
        is RuntimeException -> "RuntimeError"
        is IllegalArgumentException -> "ValueError"
        is IllegalStateException -> "RuntimeError"
        else -> exc::class.simpleName ?: "Exception"
    }
    return "$name('${exc.message}')"
}

/**
 * Mirrors `classify_jwks_lookup_error`: sirf asal transport failure ProviderError
 * (503) hai; parse-na-ho-paana ya foreign kid InvalidCodeError hai (verify_session
 * None lautata hai). Dono ko ek karne se har opaque bearer fast 503 ban jata tha.
 */
fun classifyJwksLookupError(exc: Throwable): Exception = when (exc) {
    is JwksLookupFailure.Connection -> ProviderError("JWKS lookup failed: ${exc.message}")
    is JwksLookupFailure.NotJwt -> InvalidCodeError("token not verifiable by this provider: ${exc.message}")
    is JwksLookupFailure.NoKeyForKid -> InvalidCodeError("token not verifiable by this provider: ${exc.message}")
    is JwksLookupFailure.ClientError -> ProviderError("JWKS lookup failed: ${exc.message}")
    is JwksLookupFailure.InvalidToken -> InvalidCodeError("token not verifiable by this provider: ${exc.message}")
    else -> ProviderError("JWKS lookup failed: ${pythonExceptionRepr(exc)}")
}

interface DashboardAuthProvider {
    val name: String
    val displayName: String
    val supportsPassword: Boolean get() = false
    val supportsToken: Boolean get() = false
    val supportsSession: Boolean get() = true

    fun startLogin(redirectUri: String): LoginStart
    fun completeLogin(code: String, state: String, codeVerifier: String, redirectUri: String): DashboardSession
    fun verifySession(accessToken: String): DashboardSession?
    fun refreshSession(refreshToken: String): DashboardSession
    fun revokeSession(refreshToken: String)

    fun completePasswordLogin(username: String, password: String): DashboardSession {
        throw NotImplementedError(
            "${this::class.simpleName} does not support password login " +
                "(set supportsPassword = True and override completePasswordLogin)")
    }

    fun verifyToken(token: String): TokenPrincipal? {
        throw NotImplementedError(
            "${this::class.simpleName} does not support token auth " +
                "(set supportsToken = True and override verifyToken)")
    }
}

/** Mirrors `assert_protocol_compliance` (Kotlin me methods compile-time hain; naam check runtime). */
fun assertProtocolCompliance(provider: DashboardAuthProvider) {
    if (provider.name.isEmpty()) throw IllegalArgumentException("${provider::class.simpleName} missing or empty attribute: 'name'")
    if (provider.displayName.isEmpty()) throw IllegalArgumentException("${provider::class.simpleName} missing or empty attribute: 'displayName'")
}

// ---- Shared: plugins/dashboard_auth/_shared.py ----

const val JWKS_CACHE_SECONDS = 300
const val TOKEN_ENDPOINT_TIMEOUT_SEC = 10.0
const val DEFAULT_TOKEN_LEEWAY_SECONDS = 60.0

val DASHBOARD_JSON_HEADERS: Map<String, String> = mapOf("Accept" to "application/json")

/** Provider ke settings resolve karne se mana — `register_provider` isko skip reason banata hai. */
class SkipRegistration(val reason: String, val level: String = "debug") : Exception(reason)

/** `register_provider` ka natija: (provider, "") ya (null, skipReason). */
fun <T : DashboardAuthProvider> registerDashboardAuthProvider(
    factory: () -> T,
    onRegister: (T) -> Unit,
): Pair<T?, String> {
    return try {
        val provider = factory()
        onRegister(provider)
        provider to ""
    } catch (skip: SkipRegistration) {
        null to skip.reason
    } catch (exc: IllegalArgumentException) {
        null to "${factory} construction failed: ${exc.message}"
    } catch (exc: ProviderError) {
        null to "construction failed: ${exc.message}"
    }
}

/** Env-wins-over-config; khaali env value unset maani jati hai. */
fun resolveEnvOrCfg(env: Map<String, String>, envName: String, cfgValue: Any?): String {
    val fromEnv = (env[envName] ?: "").trim()
    if (fromEnv.isNotEmpty()) return fromEnv
    return (cfgValue?.toString() ?: "").trim()
}

/**
 * Clock-skew leeway (seconds), fail-closed. Unset -> 60s; unparseable / negative /
 * NaN / inf -> 0.0 (galti sirf tolerance ghata sakti hai, badha nahi sakti); 0 mana jata hai.
 */
fun parseLeeway(raw: Any?): Double {
    if (raw == null) return DEFAULT_TOKEN_LEEWAY_SECONDS
    val text = raw.toString().trim()
    if (text.isEmpty()) return DEFAULT_TOKEN_LEEWAY_SECONDS
    val value = text.toDoubleOrNull() ?: return 0.0
    if (!value.isFinite() || value < 0) return 0.0
    return value
}

/** Base64url-encode bina `=` padding (RFC 7636 §4). */
fun b64urlNoPad(raw: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(raw)

fun b64urlDecode(input: String): ByteArray {
    // Python urlsafe_b64decode bina padding ke bhi chalta hai — pad wapas jodo.
    var s = input.trim().replace('-', '+').replace('_', '/')
    val pad = (4 - s.length % 4) % 4
    repeat(pad) { s += "=" }
    return Base64.getDecoder().decode(s)
}

/** Redirect URI jaldi fail karo: http(s) + path `/auth/callback` par khatm hona chahiye. */
fun validateRedirectUri(redirectUri: String) {
    val parsed = try { java.net.URI(redirectUri) } catch (e: Exception) {
        throw ProviderError("redirect_uri must be http(s), got '$redirectUri'")
    }
    if (parsed.scheme !in listOf("https", "http")) {
        throw ProviderError("redirect_uri must be http(s), got '$redirectUri'")
    }
    val path = parsed.path ?: ""
    if (path.isEmpty() || !path.endsWith("/auth/callback")) {
        throw ProviderError("redirect_uri path must end with '/auth/callback', got '$redirectUri'")
    }
}

/**
 * Authorization-code + PKCE (S256) redirect + cookie payload.
 * `verifier`/`state` injectable hain taaki oracle deterministic check kar sake;
 * public raasta SecureRandom se banata hai.
 */
fun pkceLoginStartWith(
    authorizeUrl: String,
    clientId: String,
    scope: String,
    redirectUri: String,
    verifier: String,
    state: String,
): LoginStart {
    val challenge = b64urlNoPad(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    val params = listOf(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to redirectUri,
        "scope" to scope,
        "state" to state,
        "code_challenge" to challenge,
        "code_challenge_method" to "S256",
    ).joinToString("&") { (k, v) ->
        "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
    }
    return LoginStart(
        redirectUrl = "$authorizeUrl?$params",
        cookiePayload = mapOf("hermes_session_pkce" to "state=$state;verifier=$verifier"),
    )
}

fun pkceLoginStart(authorizeUrl: String, clientId: String, scope: String, redirectUri: String): LoginStart {
    val random = SecureRandom()
    val verifierBytes = ByteArray(64).also { random.nextBytes(it) }
    val stateBytes = ByteArray(32).also { random.nextBytes(it) }
    return pkceLoginStartWith(authorizeUrl, clientId, scope, redirectUri, b64urlNoPad(verifierBytes), b64urlNoPad(stateBytes))
}

// ---- HTTP seams (injected; production OkHttp se bandhta hai) ----

data class HttpResponse(
    val statusCode: Int,
    val bodyText: String,
    val contentType: String = "",
    val finalUrl: String = "",
)

fun interface HttpPoster {
    fun post(url: String, data: Map<String, String>, headers: Map<String, String>): HttpResponse
}

fun interface HttpGetter {
    fun get(url: String, headers: Map<String, String>, followRedirects: Boolean): HttpResponse
}

/** JSON object body, ya `{}` (non-JSON content-type / parse error / non-dict). */
fun parseJsonBody(contentType: String?, bodyText: String): Map<String, Any?> {
    if (!(contentType ?: "").startsWith("application/json")) return emptyMap()
    return try {
        val parsed = DASHBOARD_JSON.parseToJsonElement(bodyText)
        if (parsed is JsonObject) parsed.entries.associate { (k, v) -> k to dashboardJsonToAny(v) } else emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }
}

val DASHBOARD_JSON: kotlinx.serialization.json.Json = kotlinx.serialization.json.Json {
    ignoreUnknownKeys = true
    isLenient = false
}

fun dashboardJsonToAny(el: JsonElement): Any? = when (el) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        el.isString -> el.content
        el.booleanOrNull != null -> el.booleanOrNull
        el.longOrNull != null -> el.longOrNull
        el.doubleOrNull != null -> el.doubleOrNull
        else -> el.content
    }
    is JsonArray -> el.map { dashboardJsonToAny(it) }
    is JsonObject -> el.entries.associate { (k, v) -> k to dashboardJsonToAny(v) }
    else -> el.toString()
}

/**
 * Token grant POST karo, `(token, payload)` lao. 400 -> `badRequest` (auth-code par
 * InvalidCodeError, refresh par RefreshExpiredError); koi aur non-200 / transport
 * failure / missing token_key / non-bearer token_type -> ProviderError. Redirects
 * follow NAHI hote (body me auth code / refresh token hota hai).
 */
fun exchangeToken(
    url: String,
    data: Map<String, String>,
    headers: Map<String, String>?,
    badRequest: (String) -> Exception,
    idp: String,
    endpoint: String,
    tokenKey: String,
    missingMsg: String,
    http: HttpPoster,
): Pair<String, Map<String, Any?>> {
    val response = try {
        http.post(url, data, DASHBOARD_JSON_HEADERS + (headers ?: emptyMap()))
    } catch (exc: Exception) {
        throw ProviderError("$endpoint unreachable: $exc")
    }
    if (response.statusCode == 400) {
        val errorCode = parseJsonBody(response.contentType, response.bodyText)["error"]?.toString() ?: "invalid_request"
        throw badRequest("$idp rejected token request: $errorCode")
    }
    if (response.statusCode != 200) {
        throw ProviderError("$endpoint returned ${response.statusCode}: '${response.bodyText.take(200)}'")
    }
    val payload = parseJsonBody(response.contentType, response.bodyText)
    val token = payload[tokenKey]
    if (token !is String || token.isEmpty()) throw ProviderError(missingMsg)
    val tokenType = (payload["token_type"]?.toString() ?: "").lowercase()
    if (tokenType.isNotEmpty() && tokenType != "bearer") {
        throw ProviderError("unexpected token_type='$tokenType'")
    }
    return token to payload
}

/** Token response ka refresh token, ya `fallback` jab absent/non-string ho. */
fun refreshTokenFrom(payload: Map<String, Any?>, fallback: String = ""): String {
    val rt = payload["refresh_token"]
    return if (rt is String && rt.isNotEmpty()) rt else fallback
}

/** Verified JWT claims ko Session me dhalo; `sub` mandatory hai. */
fun sessionFromClaims(
    provider: String,
    claims: Map<String, Any?>,
    accessToken: String,
    refreshToken: String,
    label: String = "token",
    email: String = "",
    displayName: String = "",
    orgId: String = "",
): DashboardSession {
    val userId = claims["sub"]?.toString() ?: ""
    if (userId.isEmpty()) throw ProviderError("$label missing 'sub' (user_id) claim")
    val exp = (claims["exp"] as? Number)?.toLong()
        ?: throw ProviderError("$label missing 'exp' claim")
    return DashboardSession(
        userId = userId, email = email, displayName = displayName, orgId = orgId,
        provider = provider, expiresAt = exp, accessToken = accessToken, refreshToken = refreshToken,
    )
}

// ---- JWT verification (PyJWT decode + PyJWKClient ka Android roop) ----

/** JWKS se mili signing key: alg + Java public key. */
data class JwksSigningKey(val alg: String, val publicKey: java.security.PublicKey)

/** Token se signing key lao; failure `JwksLookupFailure` ke roop me. */
fun interface JwksClient {
    @Throws(JwksLookupFailure::class)
    fun getSigningKey(token: String): JwksSigningKey
}

fun interface JwksClientFactory {
    fun create(jwksUri: String): JwksClient
}

private fun jwtSegments(token: String): Triple<String, String, String> {
    val parts = token.split(".")
    if (parts.size != 3) throw JwksLookupFailure.NotJwt("Not enough segments")
    return Triple(parts[0], parts[1], parts[2])
}

private fun jwtJsonObject(segment: String): Map<String, Any?> {
    val bytes = try { b64urlDecode(segment) } catch (e: Exception) {
        throw JwksLookupFailure.NotJwt("Invalid base64: ${e.message}")
    }
    val text = try { bytes.toString(Charsets.UTF_8) } catch (e: Exception) {
        throw JwksLookupFailure.NotJwt("Invalid UTF-8")
    }
    return try {
        val parsed = DASHBOARD_JSON.parseToJsonElement(text)
        if (parsed is JsonObject) parsed.entries.associate { (k, v) -> k to dashboardJsonToAny(v) } else emptyMap()
    } catch (e: Exception) {
        throw JwksLookupFailure.NotJwt("Invalid JSON: ${e.message}")
    }
}

private fun javaSignatureAlgorithm(alg: String): String = when (alg) {
    "RS256" -> "SHA256withRSA"
    "RS384" -> "SHA384withRSA"
    "RS512" -> "SHA512withRSA"
    "ES256" -> "SHA256withECDSA"
    "ES384" -> "SHA384withECDSA"
    "ES512" -> "SHA512withECDSA"
    else -> throw InvalidCodeError("unsupported alg: $alg")
}

/** JWS raw R||S signature ko DER me badlo (java ECDSA verify ke liye). */
private fun rawEcdsaToDer(raw: ByteArray): ByteArray {
    val half = raw.size / 2
    val r = raw.copyOfRange(0, half)
    val s = raw.copyOfRange(half, raw.size)
    fun derInt(bytes: ByteArray): ByteArray {
        var b = bytes.dropWhile { it == 0.toByte() }.toByteArray()
        if (b.isEmpty()) b = byteArrayOf(0)
        if (b[0] < 0) b = byteArrayOf(0) + b
        return byteArrayOf(0x02) + byteArrayOf(b.size.toByte()) + b
    }
    val rDer = derInt(r)
    val sDer = derInt(s)
    val body = rDer + sDer
    return byteArrayOf(0x30) + byteArrayOf(body.size.toByte()) + body
}

/**
 * Mirrors `_shared.verify_jwt`: JWKS se key, signature verify, phir claims
 * (exp/iat/nbf leeway ke saath; aud/iss pinned; exp/iat/aud/iss/sub required).
 * Expired / not-yet-valid -> InvalidCodeError (verify_session None map karta hai);
 * koi aur claim failure -> ProviderError, unverified iss/aud details ke saath.
 */
fun verifyJwt(
    token: String,
    jwksClient: JwksClient,
    algorithms: List<String>,
    audience: String,
    issuer: String,
    label: String,
    leeway: Double = DEFAULT_TOKEN_LEEWAY_SECONDS,
    nowEpochSeconds: Long = System.currentTimeMillis() / 1000,
): Map<String, Any?> {
    val (headerSeg, payloadSeg, sigSeg) = try {
        jwtSegments(token)
    } catch (exc: JwksLookupFailure) {
        throw classifyJwksLookupError(exc)
    }
    val signingKey = try {
        jwksClient.getSigningKey(token)
    } catch (exc: Exception) {
        throw classifyJwksLookupError(exc)
    }
    val header = try { jwtJsonObject(headerSeg) } catch (exc: JwksLookupFailure) {
        throw classifyJwksLookupError(exc)
    }
    val tokenAlg = header["alg"]?.toString() ?: ""
    val unverified = try { jwtJsonObject(payloadSeg) } catch (e: Exception) { emptyMap<String, Any?>() }
    fun details(): String =
        " [token iss=${unverified["iss"]?.let { "'$it'" } ?: "null"} " +
            "aud=${unverified["aud"]?.let { "'$it'" } ?: "null"}; " +
            "expected iss='$issuer' aud='$audience']"
    if (tokenAlg !in algorithms) {
        throw ProviderError(
            "$label verification failed: The specified alg value is not allowed${details()}")
    }
    val signature = try { b64urlDecode(sigSeg) } catch (e: Exception) {
        throw ProviderError("$label verification failed: invalid signature encoding")
    }
    val signingInput = "$headerSeg.$payloadSeg".toByteArray(Charsets.US_ASCII)
    val sigBytes = if (tokenAlg.startsWith("ES")) {
        try { rawEcdsaToDer(signature) } catch (e: Exception) {
            throw ProviderError("$label verification failed: malformed ECDSA signature")
        }
    } else {
        signature
    }
    val sigOk = try {
        val sig = java.security.Signature.getInstance(javaSignatureAlgorithm(tokenAlg))
        sig.initVerify(signingKey.publicKey)
        sig.update(signingInput)
        sig.verify(sigBytes)
    } catch (e: Exception) {
        false
    }
    if (!sigOk) throw ProviderError("$label verification failed: Signature verification failed${details()}")
    val claims = unverified
    // Required claims (PyJWT options require exp/iat/aud/iss/sub).
    // Message PyJWT jaisa: Token is missing the "sub" claim.
    for (required in listOf("exp", "iat", "aud", "iss", "sub")) {
        if (claims[required] == null) {
            throw ProviderError("$label verification failed: Token is missing the \"$required\" claim${details()}")
        }
    }
    val exp = (claims["exp"] as? Number)?.toLong()
        ?: throw ProviderError("$label verification failed: 'exp' is not a number${details()}")
    if (nowEpochSeconds > exp + leeway.toLong()) {
        throw InvalidCodeError("$label expired: Signature has expired")
    }
    val nbf = (claims["nbf"] as? Number)?.toLong()
    if (nbf != null && nowEpochSeconds < nbf - leeway.toLong()) {
        throw InvalidCodeError("$label not yet valid: The token is not yet valid (nbf)")
    }
    val iat = (claims["iat"] as? Number)?.toLong()
    if (iat != null && nowEpochSeconds < iat - leeway.toLong()) {
        throw InvalidCodeError("$label not yet valid: The token is not yet valid (iat)")
    }
    val audClaim = claims["aud"]
    val audOk = when (audClaim) {
        is String -> audClaim == audience
        is List<*> -> audClaim.any { it?.toString() == audience }
        else -> false
    }
    if (!audOk) throw ProviderError("$label verification failed: Audience doesn't match${details()}")
    val issClaim = claims["iss"]?.toString() ?: ""
    if (issClaim != issuer) throw ProviderError("$label verification failed: Invalid issuer${details()}")
    return claims
}

// ---- Shared provider skeletons ----

/** OAuth-redirect stubs — bina browser login wale providers ke liye (password / service credential). */
open class NonInteractiveMixin(
    val notInteractive: String = "",
    val noStartLogin: String = "",
) {
    fun startLoginNonInteractive(redirectUri: String): LoginStart {
        throw NotImplementedError(noStartLogin.ifEmpty { notInteractive })
    }

    fun completeLoginNonInteractive(code: String, state: String, codeVerifier: String, redirectUri: String): DashboardSession {
        throw NotImplementedError(notInteractive)
    }
}

/**
 * Authorization-code + PKCE provider jiska session token ek JWT hai jise hum khud
 * verify karte hain (nous: Portal access token; self-hosted: OIDC ID token).
 * Subclasses: `_jwksUri`, `_claimsFor`, `_grant`, `_refreshRequest`, `_session`.
 */
abstract class JwtOAuthProvider(
    protected val http: HttpPoster,
    protected val httpGet: HttpGetter? = null,
    protected val jwksClientFactory: JwksClientFactory? = null,
) : DashboardAuthProvider {
    protected var cachedJwksClient: JwksClient? = null
    protected abstract val clientId: String

    protected abstract fun jwksUri(): String
    abstract fun claimsFor(token: String): Map<String, Any?>
    protected abstract fun grant(
        data: Map<String, String>,
        badRequest: (String) -> Exception,
        headers: Map<String, String>? = null,
        previousRefreshToken: String = "",
    ): DashboardSession

    protected abstract fun refreshRequest(refreshToken: String): Pair<Map<String, String>, Map<String, String>?>
    abstract fun session(token: String, refreshToken: String, claims: Map<String, Any?>): DashboardSession

    protected fun getJwksClient(): JwksClient {
        cachedJwksClient?.let { return it }
        val factory = jwksClientFactory ?: throw ProviderError("no JWKS client factory configured")
        return factory.create(jwksUri()).also { cachedJwksClient = it }
    }

    override fun completeLogin(code: String, state: String, codeVerifier: String, redirectUri: String): DashboardSession {
        // `state` auth-route layer pehle verify kar chuka hota hai.
        return grant(
            mapOf(
                "grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri,
                "client_id" to clientId, "code_verifier" to codeVerifier,
            ),
            badRequest = { msg -> InvalidCodeError(msg) },
        )
    }

    override fun refreshSession(refreshToken: String): DashboardSession {
        if (refreshToken.isEmpty()) throw RefreshExpiredError("no refresh token present in session")
        val (data, headers) = refreshRequest(refreshToken)
        return grant(data, headers = headers, badRequest = { msg -> RefreshExpiredError(msg) }, previousRefreshToken = refreshToken)
    }

    override fun verifySession(accessToken: String): DashboardSession? {
        // Expiry/invalidity par None (middleware phir refresh try karta hai);
        // ProviderError (JWKS unreachable) upar jata hai taaki middleware 503 de.
        val claims = try {
            claimsFor(accessToken)
        } catch (exc: InvalidCodeError) {
            return null
        }
        return session(accessToken, "", claims)
    }
}

// ---- scrypt (RFC 7914, pure Kotlin — stdlib hashlib.scrypt ka roop) ----

private fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
    // HMAC me khaali key = block-size (64) zero bytes se pad hoti hai (RFC 2104);
    // Java ka SecretKeySpec khaali key mana karta hai, isliye yahan khud pad karo.
    val keyBytes = if (password.isEmpty()) ByteArray(64) else password
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
    val hashLen = 32
    val blocks = (dkLen + hashLen - 1) / hashLen
    val out = ByteArray(blocks * hashLen)
    for (block in 1..blocks) {
        mac.reset()
        mac.update(salt)
        mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
        var u = mac.doFinal()
        val t = u.copyOf()
        for (i in 1 until iterations) {
            mac.reset()
            u = mac.doFinal(u)
            for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
        }
        t.copyInto(out, (block - 1) * hashLen)
    }
    return out.copyOf(dkLen)
}

private fun salsa208Core(b: IntArray) {
    fun r(a: Int, n: Int): Int = (a shl n) or (a ushr (32 - n))
    val x = b.copyOf()
    repeat(4) {
        x[4] = x[4] xor r(x[0] + x[12], 7); x[8] = x[8] xor r(x[4] + x[0], 9)
        x[12] = x[12] xor r(x[8] + x[4], 13); x[0] = x[0] xor r(x[12] + x[8], 18)
        x[9] = x[9] xor r(x[5] + x[1], 7); x[13] = x[13] xor r(x[9] + x[5], 9)
        x[1] = x[1] xor r(x[13] + x[9], 13); x[5] = x[5] xor r(x[1] + x[13], 18)
        x[14] = x[14] xor r(x[10] + x[6], 7); x[2] = x[2] xor r(x[14] + x[10], 9)
        x[6] = x[6] xor r(x[2] + x[14], 13); x[10] = x[10] xor r(x[6] + x[2], 18)
        x[3] = x[3] xor r(x[15] + x[11], 7); x[7] = x[7] xor r(x[3] + x[15], 9)
        x[11] = x[11] xor r(x[7] + x[3], 13); x[15] = x[15] xor r(x[11] + x[7], 18)
        x[1] = x[1] xor r(x[0] + x[3], 7); x[2] = x[2] xor r(x[1] + x[0], 9)
        x[3] = x[3] xor r(x[2] + x[1], 13); x[0] = x[0] xor r(x[3] + x[2], 18)
        x[6] = x[6] xor r(x[5] + x[4], 7); x[7] = x[7] xor r(x[6] + x[5], 9)
        x[4] = x[4] xor r(x[7] + x[6], 13); x[5] = x[5] xor r(x[4] + x[7], 18)
        x[11] = x[11] xor r(x[10] + x[9], 7); x[8] = x[8] xor r(x[11] + x[10], 9)
        x[9] = x[9] xor r(x[8] + x[11], 13); x[10] = x[10] xor r(x[9] + x[8], 18)
        x[12] = x[12] xor r(x[15] + x[14], 7); x[13] = x[13] xor r(x[12] + x[15], 9)
        x[14] = x[14] xor r(x[13] + x[12], 13); x[15] = x[15] xor r(x[14] + x[13], 18)
    }
    for (i in b.indices) b[i] = b[i] + x[i]
}

private fun blockMixSalsa8(b: IntArray, r: Int): IntArray {
    val x = b.copyOfRange((2 * r - 1) * 16, 2 * r * 16)
    val y = IntArray(2 * r * 16)
    for (i in 0 until 2 * r) {
        for (j in 0 until 16) x[j] = x[j] xor b[i * 16 + j]
        salsa208Core(x)
        x.copyInto(y, (if (i % 2 == 0) i / 2 else i / 2 + r) * 16)
    }
    return y
}

private fun integerify(b: IntArray, r: Int): Long {
    val word = b[(2 * r - 1) * 16].toLong() and 0xFFFFFFFFL
    return word
}

private fun roMix(b: IntArray, n: Int, r: Int): IntArray {
    val blockLen = 32 * r
    val v = Array(n) { IntArray(blockLen) }
    var x = b.copyOf()
    for (i in 0 until n) {
        v[i] = x.copyOf()
        x = blockMixSalsa8(x, r)
    }
    for (i in 0 until n) {
        val j = (integerify(x, r) % n).toInt()
        for (k in x.indices) x[k] = x[k] xor v[j][k]
        x = blockMixSalsa8(x, r)
    }
    return x
}

private fun intArrayToBytes(words: IntArray): ByteArray {
    val out = ByteArray(words.size * 4)
    for (i in words.indices) {
        val w = words[i]
        out[i * 4] = w.toByte()
        out[i * 4 + 1] = (w ushr 8).toByte()
        out[i * 4 + 2] = (w ushr 16).toByte()
        out[i * 4 + 3] = (w ushr 24).toByte()
    }
    return out
}

private fun bytesToIntArray(bytes: ByteArray): IntArray {
    val words = IntArray(bytes.size / 4)
    for (i in words.indices) {
        words[i] = (bytes[i * 4].toInt() and 0xFF) or
            ((bytes[i * 4 + 1].toInt() and 0xFF) shl 8) or
            ((bytes[i * 4 + 2].toInt() and 0xFF) shl 16) or
            ((bytes[i * 4 + 3].toInt() and 0xFF) shl 24)
    }
    return words
}

/** RFC 7914 scrypt — hashlib.scrypt(password, salt, n, r, p, dklen) ke barabar. */
fun scryptDerive(password: ByteArray, salt: ByteArray, n: Int, r: Int, p: Int, dkLen: Int): ByteArray {
    val b = pbkdf2HmacSha256(password, salt, 1, p * 128 * r)
    val blockBytes = 128 * r
    val mixed = ByteArray(b.size)
    for (i in 0 until p) {
        val block = b.copyOfRange(i * blockBytes, (i + 1) * blockBytes)
        val words = bytesToIntArray(block)
        val mixedWords = roMix(words, n, r)
        intArrayToBytes(mixedWords).copyInto(mixed, i * blockBytes)
    }
    return pbkdf2HmacSha256(password, mixed, 1, dkLen)
}

// ---- Basic provider: plugins/dashboard_auth/basic/__init__.py ----

const val BASIC_DEFAULT_TTL_SECONDS = 12 * 60 * 60
const val BASIC_REFRESH_TTL_SECONDS = 30 * 24 * 60 * 60
const val SCRYPT_N = 16384
const val SCRYPT_R = 8
const val SCRYPT_P = 1
const val SCRYPT_DKLEN = 32
const val SCRYPT_SALT_BYTES = 16

/** `scrypt$n$r$p$<salt_b64>$<dk_b64>` hash string (salt random, 16 bytes). */
fun hashPassword(password: String, salt: ByteArray? = null): String {
    val saltBytes = salt ?: ByteArray(SCRYPT_SALT_BYTES).also { SecureRandom().nextBytes(it) }
    val dk = scryptDerive(password.toByteArray(Charsets.UTF_8), saltBytes, SCRYPT_N, SCRYPT_R, SCRYPT_P, SCRYPT_DKLEN)
    val b64 = Base64.getEncoder()
    return "scrypt\$$SCRYPT_N\$$SCRYPT_R\$$SCRYPT_P\$${b64.encodeToString(saltBytes)}\$${b64.encodeToString(dk)}"
}

/** Constant-time scrypt verify; malformed hash par False. */
fun verifyPassword(password: String, encoded: String): Boolean {
    val parts = encoded.split("$")
    if (parts.size != 6 || parts[0] != "scrypt") return false
    val (n, r, p) = try {
        Triple(parts[1].toInt(), parts[2].toInt(), parts[3].toInt())
    } catch (e: NumberFormatException) {
        return false
    }
    val salt: ByteArray
    val expected: ByteArray
    try {
        salt = Base64.getDecoder().decode(parts[4])
        expected = Base64.getDecoder().decode(parts[5])
    } catch (e: IllegalArgumentException) {
        return false
    }
    val actual = try {
        scryptDerive(password.toByteArray(Charsets.UTF_8), salt, n, r, p, expected.size)
    } catch (e: Exception) {
        return false
    }
    return MessageDigest.isEqual(actual, expected)
}

/** Unknown username par verify karne ke liye dummy hash (timing oracle nahi). */
val BASIC_DUMMY_HASH: String by lazy { hashPassword("dummy-password-for-constant-time-verify") }

private fun hmacSha256(secret: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret, "HmacSHA256"))
    return mac.doFinal(data)
}

private fun basicTokenJson(payload: Map<String, Any?>): String {
    // Python json.dumps(payload, separators=(",", ":")) — insertion order, no spaces.
    val sb = StringBuilder("{")
    var first = true
    for ((k, v) in payload) {
        if (!first) sb.append(",")
        first = false
        sb.append("\"").append(k).append("\":")
        when (v) {
            is String -> sb.append("\"").append(v.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"")
            is Number -> sb.append(v.toString())
            else -> sb.append("\"").append(v.toString()).append("\"")
        }
    }
    return sb.append("}").toString()
}

fun basicSign(payload: Map<String, Any?>, secret: ByteArray): String {
    val raw = basicTokenJson(payload).toByteArray(Charsets.UTF_8)
    val sig = hmacSha256(secret, raw)
    return Base64.getUrlEncoder().encodeToString(raw + sig)
}

/** Payload lao agar signature sahi, kind mile aur unexpired ho; warna null. */
fun basicUnsign(token: String, secret: ByteArray, kind: String, nowEpochSeconds: Long = System.currentTimeMillis() / 1000): Map<String, Any?>? {
    val blob = try { Base64.getUrlDecoder().decode(token) } catch (e: Exception) { return null }
    if (blob.size <= 32) return null
    val raw = blob.copyOfRange(0, blob.size - 32)
    val sig = blob.copyOfRange(blob.size - 32, blob.size)
    if (!MessageDigest.isEqual(sig, hmacSha256(secret, raw))) return null
    val payload = try {
        val parsed = DASHBOARD_JSON.parseToJsonElement(raw.toString(Charsets.UTF_8))
        if (parsed is JsonObject) parsed.entries.associate { (k, v) -> k to dashboardJsonToAny(v) } else return null
    } catch (e: Exception) {
        return null
    }
    if (payload["kind"]?.toString() != kind) return null
    val exp = (payload["exp"] as? Number)?.toLong() ?: return null
    if (exp <= nowEpochSeconds) return null
    return payload
}

class BasicAuthProvider(
    private val username: String,
    private val passwordHash: String,
    private val secret: ByteArray,
    private val ttlSeconds: Int = BASIC_DEFAULT_TTL_SECONDS,
    private val dummyHash: String = BASIC_DUMMY_HASH,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) : DashboardAuthProvider {
    override val name: String = "basic"
    override val displayName: String = "Username & Password"
    override val supportsPassword: Boolean = true
    private val ttl: Int = maxOf(60, ttlSeconds)

    init {
        require(username.isNotEmpty()) { "username must be non-empty" }
        require(passwordHash.isNotEmpty()) { "password_hash must be non-empty" }
        require(secret.size >= 16) { "secret must be at least 16 bytes" }
    }

    private val nonInteractive = NonInteractiveMixin(
        notInteractive = "BasicAuthProvider is password-only; use complete_password_login.",
        noStartLogin = "BasicAuthProvider is password-only; there is no OAuth redirect flow. " +
            "The login page POSTs to /auth/password-login instead.",
    )

    override fun startLogin(redirectUri: String): LoginStart = nonInteractive.startLoginNonInteractive(redirectUri)

    override fun completeLogin(code: String, state: String, codeVerifier: String, redirectUri: String): DashboardSession =
        nonInteractive.completeLoginNonInteractive(code, state, codeVerifier, redirectUri)

    override fun completePasswordLogin(username: String, password: String): DashboardSession {
        // Hamesha scrypt verify chalao (asal hash agar username mile, warna dummy)
        // aur username bhi compare_digest se — na username, na uski length leak ho.
        val usernameOk = MessageDigest.isEqual(username.toByteArray(Charsets.UTF_8), this.username.toByteArray(Charsets.UTF_8))
        val passwordOk = verifyPassword(password, if (usernameOk) passwordHash else dummyHash)
        if (!usernameOk || !passwordOk) throw InvalidCredentialsError("invalid username or password")
        return mintSession(this.username)
    }

    override fun verifySession(accessToken: String): DashboardSession? {
        val payload = basicUnsign(accessToken, secret, "access", nowSeconds()) ?: return null
        return session(payload["sub"]?.toString() ?: "", (payload["exp"] as Number).toLong(), accessToken, "")
    }

    override fun refreshSession(refreshToken: String): DashboardSession {
        if (refreshToken.isEmpty()) throw RefreshExpiredError("no refresh token present in session")
        val payload = basicUnsign(refreshToken, secret, "refresh", nowSeconds())
            ?: throw RefreshExpiredError("refresh token expired or invalid")
        return mintSession(payload["sub"]?.toString() ?: username)
    }

    override fun revokeSession(refreshToken: String) {
        // Stateless tokens — server side kuch revoke karne ko nahi; TTL me expire hote hain. Must not raise.
    }

    private fun mintSession(userId: String): DashboardSession {
        val now = nowSeconds()
        val exp = now + ttl
        return session(
            userId, exp,
            basicSign(mapOf("sub" to userId, "kind" to "access", "exp" to exp), secret),
            basicSign(mapOf("sub" to userId, "kind" to "refresh", "exp" to now + BASIC_REFRESH_TTL_SECONDS), secret),
        )
    }

    private fun session(userId: String, exp: Long, accessToken: String, refreshToken: String): DashboardSession =
        DashboardSession(
            userId = userId, email = "", displayName = userId, orgId = "", provider = name,
            expiresAt = exp, accessToken = accessToken, refreshToken = refreshToken,
        )
}

/**
 * Token-signing secret resolve karo (base64, hex, ya raw text). Unset ho to random
 * per-process secret (sessions restart par nahi bachte — Python jaisa INFO log).
 * NOTE: Python ka base64.b64decode lenient hai (non-alphabet chars ignore karta hai);
 * yahan strict decode hai — saaf b64/hex/raw values par natija ek hi hai.
 */
fun resolveBasicSecret(raw: String): ByteArray {
    if (raw.isEmpty()) return ByteArray(32).also { SecureRandom().nextBytes(it) }
    try {
        val decoded = Base64.getDecoder().decode(raw)
        if (decoded.size >= 16) return decoded
    } catch (e: IllegalArgumentException) {
        // aage badho — hex ya raw try karo
    }
    try {
        val decoded = raw.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (raw.length % 2 == 0 && raw.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } && decoded.size >= 16) return decoded
    } catch (e: Exception) {
        // aage badho — raw try karo
    }
    return raw.toByteArray(Charsets.UTF_8)
}

data class BasicAuthSettings(val username: String, val passwordHash: String, val secret: ByteArray, val ttlSeconds: Int)

/** `_settings()` ka roop: env/config se BasicAuthProvider kwargs; kami par SkipRegistration. */
fun resolveBasicSettings(env: Map<String, String>, cfg: Map<String, Any?>): BasicAuthSettings {
    fun setting(envName: String, cfgKey: String): String = resolveEnvOrCfg(env, envName, cfg[cfgKey])
    val username = setting("HERMES_DASHBOARD_BASIC_AUTH_USERNAME", "username")
    var passwordHash = setting("HERMES_DASHBOARD_BASIC_AUTH_PASSWORD_HASH", "password_hash")
    val plaintext = setting("HERMES_DASHBOARD_BASIC_AUTH_PASSWORD", "password")
    val ttlRaw = setting("HERMES_DASHBOARD_BASIC_AUTH_TTL_SECONDS", "session_ttl_seconds")
    if (username.isEmpty()) {
        throw SkipRegistration(
            "dashboard.basic_auth.username is not set (and HERMES_DASHBOARD_BASIC_AUTH_USERNAME " +
                "is empty). Set a username and a password (or password_hash) under " +
                "dashboard.basic_auth in config.yaml to enable username/password dashboard " +
                "login, or use the OAuth provider, or pass --insecure to skip the auth gate.")
    }
    if (passwordHash.isEmpty() && plaintext.isEmpty()) {
        throw SkipRegistration(
            "dashboard.basic_auth.username is set but neither password_hash nor password " +
                "is configured. Provide one of them (password_hash is preferred — compute it " +
                "with plugins.dashboard_auth.basic.hash_password).",
            level = "warning",
        )
    }
    val plaintextFromEnv = (env["HERMES_DASHBOARD_BASIC_AUTH_PASSWORD"] ?: "").trim()
    if (plaintextFromEnv.isNotEmpty()) {
        passwordHash = hashPassword(plaintextFromEnv)
    } else if (passwordHash.isEmpty()) {
        passwordHash = hashPassword(plaintext)
    }
    val ttl = ttlRaw.toIntOrNull() ?: BASIC_DEFAULT_TTL_SECONDS
    return BasicAuthSettings(
        username = username, passwordHash = passwordHash,
        secret = resolveBasicSecret(resolveEnvOrCfg(env, "HERMES_DASHBOARD_BASIC_AUTH_SECRET", cfg["secret"])),
        ttlSeconds = ttl,
    )
}

// ---- Drain provider: plugins/dashboard_auth/drain/__init__.py ----

const val DRAIN_ROUTE_PATH = "/api/gateway/drain"
const val DRAIN_DEFAULT_MIN_SECRET_CHARS = 43
const val DRAIN_MIN_DISTINCT_CHARS = 16
const val DRAIN_MIN_SHANNON_BITS = 128.0

/** Value ke character distribution par kul Shannon entropy (bits). */
fun shannonBits(value: String): Double {
    if (value.isEmpty()) return 0.0
    val n = value.length.toDouble()
    val counts = value.groupingBy { it }.eachCount()
    // CPython 3.12 ka sum() Neumaier (compensated) summation karta hai — wahi
    // yahan bhi, taaki bits bit-barabar milen (saada loop aakhri ulp me chhukta hai).
    var sum = 0.0
    var csum = 0.0
    for ((_, c) in counts) {
        val p = c / n
        val term = p * kotlin.math.log2(p)
        val t = sum + term
        csum += if (kotlin.math.abs(sum) >= kotlin.math.abs(term)) (sum - t) + term else (term - t) + sum
        sum = t
    }
    return -(sum + csum) * n
}

/** Secret kamzor ho to rejection reason, warna null. Order: length, distinct, Shannon. */
fun assessSecretStrength(secret: String, minChars: Int = DRAIN_DEFAULT_MIN_SECRET_CHARS): String? {
    if (secret.isEmpty()) return "secret is empty"
    if (secret.length < minChars) {
        return "secret too short: ${secret.length} chars (need >= $minChars; " +
            "use a >=256-bit value, e.g. `python -c \"import secrets; " +
            "print(secrets.token_urlsafe(32))\"`)"
    }
    val distinct = secret.toSet().size
    if (distinct < DRAIN_MIN_DISTINCT_CHARS) {
        return "secret has only $distinct distinct characters (need >= $DRAIN_MIN_DISTINCT_CHARS); looks structured/low-entropy"
    }
    val bits = shannonBits(secret)
    if (bits < DRAIN_MIN_SHANNON_BITS) {
        return "secret entropy too low: ${"%.0f".format(bits)} bits (need >= ${"%.0f".format(DRAIN_MIN_SHANNON_BITS)}); looks structured/repeated"
    }
    return null
}

class DrainSecretProvider(
    private val secret: String,
    private val scope: String = "drain",
) : DashboardAuthProvider {
    override val name: String = "drain-secret"
    override val displayName: String = "Drain Control (service credential)"
    override val supportsToken: Boolean = true
    override val supportsSession: Boolean = false

    init {
        val reason = assessSecretStrength(secret)
        if (reason != null) throw IllegalArgumentException("drain secret rejected: $reason")
    }

    private val nonInteractive = NonInteractiveMixin(
        notInteractive = "DrainSecretProvider is a non-interactive service credential.",
        noStartLogin = "DrainSecretProvider is a non-interactive service credential; there is no login flow.",
    )

    override fun startLogin(redirectUri: String): LoginStart = nonInteractive.startLoginNonInteractive(redirectUri)

    override fun completeLogin(code: String, state: String, codeVerifier: String, redirectUri: String): DashboardSession =
        nonInteractive.completeLoginNonInteractive(code, state, codeVerifier, redirectUri)

    override fun verifyToken(token: String): TokenPrincipal? {
        if (token.isNotEmpty() && MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), secret.toByteArray(Charsets.UTF_8))) {
            return TokenPrincipal(principal = "drain-control", provider = name, scopes = listOf(scope))
        }
        return null
    }

    override fun verifySession(accessToken: String): DashboardSession? = null

    override fun refreshSession(refreshToken: String): DashboardSession {
        throw NotImplementedError(nonInteractive.notInteractive)
    }

    override fun revokeSession(refreshToken: String) {
        // kuch revoke karne ko nahi
    }
}

/** `_settings()` ka roop: env-only secret + config scope/min_secret_chars. */
fun resolveDrainSettings(env: Map<String, String>, cfg: Map<String, Any?>): Pair<String, String> {
    val secret = (env["HERMES_DASHBOARD_DRAIN_SECRET"] ?: "").trim()
    if (secret.isEmpty()) {
        throw SkipRegistration(
            "HERMES_DASHBOARD_DRAIN_SECRET is not set. Set a per-agent >=256-bit secret " +
                "(e.g. `python -c \"import secrets; print(secrets.token_urlsafe(32))\"`) to enable " +
                "NAS-driven drain coordination; leave it unset to disable the drain endpoint.")
    }
    val scope = (cfg["scope"]?.toString() ?: "drain").trim().ifEmpty { "drain" }
    val minChars = (cfg["min_secret_chars"]?.toString()?.toIntOrNull()) ?: DRAIN_DEFAULT_MIN_SECRET_CHARS
    val reason = assessSecretStrength(secret, minChars = minChars)
    if (reason != null) {
        throw SkipRegistration(
            "HERMES_DASHBOARD_DRAIN_SECRET rejected — $reason. The drain endpoint stays disabled (fail-closed).",
            level = "warning",
        )
    }
    return secret to scope
}

// ---- Nous provider: plugins/dashboard_auth/nous/__init__.py ----

const val NOUS_DEFAULT_PORTAL_URL = "https://portal.nousresearch.com"
const val NOUS_SCOPE = "agent_dashboard:access" // contract C3
const val NOUS_EXPECTED_CONTRACT_VERSION = 1 // contract C11

class NousDashboardAuthProvider(
    clientId: String,
    portalUrl: String,
    tokenLeeway: Double = DEFAULT_TOKEN_LEEWAY_SECONDS,
    http: HttpPoster,
    jwksClientFactory: JwksClientFactory? = null,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) : JwtOAuthProvider(http, null, jwksClientFactory) {
    override val name: String = "nous"
    override val displayName: String = "Nous Research"
    override val clientId: String = clientId

    private val agentInstanceId: String
    private val portalUrl: String
    private val tokenLeeway: Double
    private val jwksUrl: String
    private val authorizeUrl: String
    private val tokenUrl: String

    init {
        // Defense-in-depth: register() bhi filter karta hai, par galat id kabhi provider na bane.
        require(clientId.startsWith("agent:")) {
            "client_id must match contract shape 'agent:{instance_id}', got '$clientId'"
        }
        agentInstanceId = clientId.removePrefix("agent:")
        this.portalUrl = portalUrl.trimEnd('/')
        this.tokenLeeway = parseLeeway(tokenLeeway)
        jwksUrl = "${this.portalUrl}/.well-known/jwks.json"
        authorizeUrl = "${this.portalUrl}/oauth/authorize"
        tokenUrl = "${this.portalUrl}/api/oauth/token"
    }

    override fun startLogin(redirectUri: String): LoginStart {
        validateRedirectUri(redirectUri)
        return pkceLoginStart(authorizeUrl, clientId = clientId, scope = NOUS_SCOPE, redirectUri = redirectUri)
    }

    override fun revokeSession(refreshToken: String) {
        // Portal par token-endpoint revocation nahi hai; logout client-side cookie clearing hai.
    }

    override fun jwksUri(): String = jwksUrl

    override fun refreshRequest(refreshToken: String): Pair<Map<String, String>, Map<String, String>?> {
        // RT body me bhi aur `x-nous-refresh-token` header me bhi (Portal dono milata hai).
        return mapOf(
            "grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refreshToken,
        ) to mapOf("x-nous-refresh-token" to refreshToken)
    }

    override fun grant(
        data: Map<String, String>,
        badRequest: (String) -> Exception,
        headers: Map<String, String>?,
        previousRefreshToken: String,
    ): DashboardSession {
        val (accessToken, payload) = exchangeToken(
            tokenUrl, data, headers = headers, badRequest = badRequest,
            idp = "Portal", endpoint = "Portal token endpoint", tokenKey = "access_token",
            missingMsg = "Portal token response missing access_token", http = http,
        )
        // Rotating RT — caller ko cookie me wapas persist karna hi hoga.
        return session(accessToken, refreshTokenFrom(payload), claimsFor(accessToken))
    }

    override fun claimsFor(token: String): Map<String, Any?> {
        val claims = verifyJwt(
            token, getJwksClient(), algorithms = listOf("RS256"),
            audience = clientId, // contract C2: bare client_id
            issuer = portalUrl, label = "access token", leeway = tokenLeeway,
            nowEpochSeconds = nowSeconds(),
        )
        // Contract C9: agent_instance_id "should" hai, "must" nahi — absent tolerate hota hai.
        val tokenInstanceId = claims["agent_instance_id"]?.toString()
        if (tokenInstanceId != null && tokenInstanceId != agentInstanceId) {
            throw ProviderError(
                "agent_instance_id mismatch: token='$tokenInstanceId' vs configured='$agentInstanceId'")
        }
        val contractVersion = claims["oauth_contract_version"]
        if (contractVersion == null) {
            // Python warning log karta hai; aage badhta hai.
        } else if ((contractVersion as? Number)?.toLong() != NOUS_EXPECTED_CONTRACT_VERSION.toLong()) {
            // Python repr jaisa: number bina quotes, string quotes ke saath.
            val cvText = if (contractVersion is Number) contractVersion.toString() else "'$contractVersion'"
            throw ProviderError(
                "unsupported oauth_contract_version=$cvText, expected $NOUS_EXPECTED_CONTRACT_VERSION")
        }
        return claims
    }

    override fun session(token: String, refreshToken: String, claims: Map<String, Any?>): DashboardSession {
        // Contract C4: tokens me email / display_name nahi hota.
        return sessionFromClaims(
            name, claims, accessToken = token, refreshToken = refreshToken,
            orgId = (claims["org_id"]?.toString() ?: ""),
        )
    }
}

/** `_settings()` ka roop: client_id + portal_url; kami/galat shape par SkipRegistration. */
fun resolveNousSettings(env: Map<String, String>, cfg: Map<String, Any?>): Triple<String, String, Double> {
    val clientId = resolveEnvOrCfg(env, "HERMES_DASHBOARD_OAUTH_CLIENT_ID", cfg["client_id"])
    val portalUrl = resolveEnvOrCfg(env, "HERMES_DASHBOARD_PORTAL_URL", cfg["portal_url"]).ifEmpty { NOUS_DEFAULT_PORTAL_URL }
    if (clientId.isEmpty()) {
        throw SkipRegistration(
            "HERMES_DASHBOARD_OAUTH_CLIENT_ID is not set (and dashboard.oauth.client_id " +
                "in config.yaml is empty). The Nous Portal provisions this env var (shape " +
                "'agent:{instance_id}') when it deploys a Hermes Agent instance — set it to " +
                "your provisioned client id (either as an env var or under " +
                "dashboard.oauth.client_id in config.yaml), or pass --insecure to skip the " +
                "OAuth gate entirely.")
    }
    if (!clientId.startsWith("agent:")) {
        throw SkipRegistration(
            "HERMES_DASHBOARD_OAUTH_CLIENT_ID='$clientId' doesn't match the contract " +
                "shape 'agent:{instance_id}'. The Nous Portal provisions this value at deploy " +
                "time; check your Fly app's secrets or override with the value from the Portal admin UI.",
            level = "warning",
        )
    }
    return Triple(clientId, portalUrl, parseLeeway(cfg["token_leeway"]))
}

// ---- Self-hosted OIDC provider: plugins/dashboard_auth/self_hosted/__init__.py ----

const val SELF_HOSTED_DEFAULT_SCOPES = "openid profile email"
val SELF_HOSTED_ALLOWED_ID_TOKEN_ALGS: List<String> = listOf("RS256", "ES256", "RS384", "RS512", "ES384", "ES512")
const val SELF_HOSTED_DISCOVERY_TIMEOUT_SEC = 10.0
const val SELF_HOSTED_DISCOVERY_CACHE_TTL_SEC = 3600L

/** Non-HTTPS endpoint URLs reject karo (loopback http allowed). */
fun requireHttpsOrLoopback(url: String, field: String): String {
    val parsed = try { java.net.URI(url) } catch (e: Exception) {
        throw ProviderError("OIDC $field must be https:// (or http on localhost), got '$url'")
    }
    val host = (parsed.host ?: "").lowercase()
    if (parsed.scheme == "https" || (parsed.scheme == "http" && host in listOf("localhost", "127.0.0.1", "::1"))) {
        return url
    }
    throw ProviderError("OIDC $field must be https:// (or http on localhost), got '$url'")
}

/** Origin compare ke liye `(scheme, hostname, port)` — default ports normalize hote hain. */
fun originOf(url: String): Triple<String, String, Int?> {
    val parsed = java.net.URI(url)
    val scheme = (parsed.scheme ?: "").lowercase()
    val port = if (parsed.port != -1) parsed.port else when (scheme) {
        "https" -> 443
        "http" -> 80
        else -> null
    }
    return Triple(scheme, (parsed.host ?: "").lowercase(), port)
}

data class OidcDiscovery(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val jwksUri: String,
    val revocationEndpoint: String = "",
    val tokenEndpointAuthMethodsSupported: List<String> = emptyList(),
)

class SelfHostedOIDCProvider(
    issuer: String,
    clientId: String,
    scopes: String = SELF_HOSTED_DEFAULT_SCOPES,
    clientSecret: String = "",
    idTokenLeeway: Double = DEFAULT_TOKEN_LEEWAY_SECONDS,
    http: HttpPoster,
    httpGet: HttpGetter,
    jwksClientFactory: JwksClientFactory? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) : JwtOAuthProvider(http, httpGet, jwksClientFactory) {
    override val name: String = "self-hosted"
    override val displayName: String = "Self-Hosted OIDC"
    override val clientId: String = clientId

    private val issuer: String
    private val scopes: String
    private val clientSecret: String
    private val idTokenLeeway: Double

    @Volatile private var discovery: OidcDiscovery? = null
    @Volatile private var discoveryFetchedAt: Long = 0L

    init {
        require(issuer.isNotEmpty()) { "issuer is required" }
        require(clientId.isNotEmpty()) { "client_id is required" }
        this.issuer = issuer.trimEnd('/')
        requireHttpsOrLoopback(this.issuer, field = "issuer")
        this.scopes = scopes.trim().ifEmpty { SELF_HOSTED_DEFAULT_SCOPES }
        this.idTokenLeeway = parseLeeway(idTokenLeeway)
        this.clientSecret = (clientSecret ?: "").trim()
    }

    override fun startLogin(redirectUri: String): LoginStart {
        // Redirect pehle validate karo taaki IDP down ho tab bhi galat redirect dikhe.
        validateRedirectUri(redirectUri)
        val disco = getDiscovery()
        return pkceLoginStart(disco.authorizationEndpoint, clientId = clientId, scope = scopes, redirectUri = redirectUri)
    }

    override fun revokeSession(refreshToken: String) {
        // Best-effort RFC 7009 revocation — kabhi raise nahi karna.
        if (refreshToken.isEmpty()) return
        val disco = try { getDiscovery() } catch (e: ProviderError) { return }
        val endpoint = disco.revocationEndpoint.trim()
        if (endpoint.isEmpty()) return
        val (extraData, extraHeaders) = tokenEndpointAuth(disco)
        val data = mapOf(
            "token" to refreshToken, "token_type_hint" to "refresh_token",
            "client_id" to clientId,
        ) + extraData
        try {
            http.post(endpoint, data, DASHBOARD_JSON_HEADERS + extraHeaders)
        } catch (e: Exception) {
            // ignore — logout client-side cookie clearing hai
        }
    }

    /** `(extra_data, extra_headers)` — public client -> ({}, {}); confidential -> post ya Basic. */
    fun tokenEndpointAuth(disco: OidcDiscovery): Pair<Map<String, String>, Map<String, String>> {
        if (clientSecret.isEmpty()) return emptyMap<String, String>() to emptyMap<String, String>()
        val methods = disco.tokenEndpointAuthMethodsSupported
        if ("client_secret_post" in methods && "client_secret_basic" !in methods) {
            return mapOf("client_secret" to clientSecret) to emptyMap<String, String>()
        }
        // Dono hisse base64 se pehle form-url-encode karo (RFC 6749 §2.3.1).
        val userpass = "${java.net.URLEncoder.encode(clientId, "UTF-8")}:${java.net.URLEncoder.encode(clientSecret, "UTF-8")}"
        return emptyMap<String, String>() to mapOf(
            "Authorization" to "Basic ${Base64.getEncoder().encodeToString(userpass.toByteArray(Charsets.UTF_8))}")
    }

    override fun refreshRequest(refreshToken: String): Pair<Map<String, String>, Map<String, String>?> {
        // Wahi scopes dobara mango taaki rotated ID token apne identity claims rakhe.
        return mapOf(
            "grant_type" to "refresh_token", "client_id" to clientId,
            "refresh_token" to refreshToken, "scope" to scopes,
        ) to null
    }

    override fun grant(
        data: Map<String, String>,
        badRequest: (String) -> Exception,
        headers: Map<String, String>?,
        previousRefreshToken: String,
    ): DashboardSession {
        val disco = getDiscovery()
        val (extraData, extraHeaders) = tokenEndpointAuth(disco)
        val (idToken, payload) = exchangeToken(
            disco.tokenEndpoint, data + extraData, headers = extraHeaders, badRequest = badRequest,
            idp = "IDP", endpoint = "OIDC token endpoint", tokenKey = "id_token",
            missingMsg = "OIDC token response missing id_token — ensure the 'openid' " +
                "scope is configured and the client is allowed to receive an ID token.",
            http = http,
        )
        val claims = verifyIdToken(idToken)
        // Naya RT mile to wahi, warna purana rakho (kuch IDPs rotate nahi karte).
        return session(idToken, refreshTokenFrom(payload, previousRefreshToken), claims)
    }

    private fun freshDiscovery(): OidcDiscovery? {
        val d = discovery
        if (d != null && nowMillis() - discoveryFetchedAt < SELF_HOSTED_DISCOVERY_CACHE_TTL_SEC * 1000) return d
        return null
    }

    @Synchronized
    fun getDiscovery(): OidcDiscovery {
        freshDiscovery()?.let { return it }
        val fetched = fetchDiscovery()
        discovery = fetched
        discoveryFetchedAt = nowMillis()
        cachedJwksClient = null // naya issuer/keys -> JWKS client dobara bandho
        return fetched
    }

    fun fetchDiscovery(): OidcDiscovery {
        val url = "$issuer/.well-known/openid-configuration"
        val getter = httpGet ?: throw ProviderError("no HTTP GET client configured")
        val response = try {
            getter.get(url, DASHBOARD_JSON_HEADERS, followRedirects = true)
        } catch (exc: Exception) {
            throw ProviderError("OIDC discovery unreachable: $exc")
        }
        if (response.statusCode != 200) {
            throw ProviderError("OIDC discovery returned ${response.statusCode} for '$url'")
        }
        // Resolved-origin pin: document tabhi IDP ka jab use serve karne wala URL
        // configured issuer ke origin se mile (body ka `issuer` field attacker-controlled hai).
        if (originOf(response.finalUrl.ifEmpty { url }) != originOf(issuer)) {
            throw ProviderError(
                "OIDC discovery resolved to ${response.finalUrl}, outside the configured " +
                    "issuer's origin ('$issuer')")
        }
        val payload = parseJsonBody(response.contentType, response.bodyText)
        if (payload.isEmpty()) throw ProviderError("OIDC discovery returned a non-JSON body")
        fun field(key: String): String = (payload[key]?.toString() ?: "").trim()
        val endpoints = mapOf(
            "authorization_endpoint" to field("authorization_endpoint"),
            "token_endpoint" to field("token_endpoint"),
            "jwks_uri" to field("jwks_uri"),
        )
        if (endpoints.values.any { it.isEmpty() }) {
            throw ProviderError("OIDC discovery missing one of authorization_endpoint / token_endpoint / jwks_uri")
        }
        val advertisedIssuer = field("issuer")
        if (advertisedIssuer.isNotEmpty() && advertisedIssuer.trimEnd('/') != issuer) {
            throw ProviderError(
                "OIDC discovery issuer mismatch: document advertises '$advertisedIssuer' " +
                    "but configured issuer is '$issuer'")
        }
        for ((key, endpointUrl) in endpoints) requireHttpsOrLoopback(endpointUrl, field = key)
        val authMethodsRaw = payload["token_endpoint_auth_methods_supported"]
        val authMethods = if (authMethodsRaw is List<*>) authMethodsRaw.map { it.toString() } else emptyList()
        return OidcDiscovery(
            issuer = advertisedIssuer.ifEmpty { issuer },
            authorizationEndpoint = endpoints.getValue("authorization_endpoint"),
            tokenEndpoint = endpoints.getValue("token_endpoint"),
            jwksUri = endpoints.getValue("jwks_uri"),
            revocationEndpoint = field("revocation_endpoint"),
            tokenEndpointAuthMethodsSupported = authMethods,
        )
    }

    override fun jwksUri(): String = getDiscovery().jwksUri

    fun verifyIdToken(idToken: String): Map<String, Any?> {
        val issuer = getDiscovery().issuer
        return verifyJwt(
            idToken, getJwksClient(), algorithms = SELF_HOSTED_ALLOWED_ID_TOKEN_ALGS,
            audience = clientId, issuer = issuer, label = "ID token", leeway = idTokenLeeway,
            nowEpochSeconds = nowMillis() / 1000,
        )
    }

    override fun claimsFor(token: String): Map<String, Any?> = verifyIdToken(token)

    override fun session(token: String, refreshToken: String, claims: Map<String, Any?>): DashboardSession {
        // Verified ID token Session.access_token me rakha jata hai taaki per-request
        // verify_session ek asal JWT dobara verify kare; opaque access token nahi rakha jata.
        val email = (claims["email"]?.toString() ?: "")
        var orgId = claims["org_id"]?.toString() ?: claims["organization"]?.toString() ?: ""
        val groups = claims["groups"]
        if (orgId.isEmpty() && groups is List<*> && groups.isNotEmpty()) {
            orgId = groups.joinToString(",") { it.toString() }
        }
        val displayName = (claims["name"]?.toString()?.ifEmpty { null }
            ?: claims["preferred_username"]?.toString()?.ifEmpty { null }
            ?: claims["nickname"]?.toString()?.ifEmpty { null }
            ?: email.ifEmpty { null }
            ?: "")
        return sessionFromClaims(
            name, claims, accessToken = token, refreshToken = refreshToken, label = "ID token",
            email = email, displayName = displayName, orgId = orgId,
        )
    }
}

/** `_settings()` ka roop: issuer + client_id dono chahiye; kami par SkipRegistration. */
fun resolveSelfHostedSettings(env: Map<String, String>, cfg: Map<String, Any?>): Map<String, Any?> {
    fun setting(envName: String, cfgKey: String): String = resolveEnvOrCfg(env, envName, cfg[cfgKey])
    val issuer = setting("HERMES_DASHBOARD_OIDC_ISSUER", "issuer")
    val clientId = setting("HERMES_DASHBOARD_OIDC_CLIENT_ID", "client_id")
    if (issuer.isEmpty() || clientId.isEmpty()) {
        throw SkipRegistration(
            "Self-hosted OIDC dashboard auth is not configured. Set both an issuer and " +
                "a client_id — either as env vars (HERMES_DASHBOARD_OIDC_ISSUER + " +
                "HERMES_DASHBOARD_OIDC_CLIENT_ID) or under " +
                "dashboard.oauth.self_hosted.{issuer,client_id} in config.yaml — or pass " +
                "--insecure to skip the OAuth gate entirely. (issuer set: ${issuer.isNotEmpty()}; client_id set: ${clientId.isNotEmpty()})")
    }
    return mapOf(
        "issuer" to issuer, "client_id" to clientId,
        "scopes" to (setting("HERMES_DASHBOARD_OIDC_SCOPES", "scopes").ifEmpty { SELF_HOSTED_DEFAULT_SCOPES }),
        "client_secret" to setting("HERMES_DASHBOARD_OIDC_CLIENT_SECRET", "client_secret"),
        "id_token_leeway" to parseLeeway(cfg["id_token_leeway"]),
    )
}
