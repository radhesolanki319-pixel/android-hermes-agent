package dashboardAuthTest

import com.hermes.agent.plugins.BasicAuthProvider
import com.hermes.agent.plugins.DashboardAuthProvider
import com.hermes.agent.plugins.DashboardSession
import com.hermes.agent.plugins.DrainSecretProvider
import com.hermes.agent.plugins.HttpGetter
import com.hermes.agent.plugins.HttpPoster
import com.hermes.agent.plugins.HttpResponse
import com.hermes.agent.plugins.JwksClient
import com.hermes.agent.plugins.JwksClientFactory
import com.hermes.agent.plugins.JwksLookupFailure
import com.hermes.agent.plugins.JwksSigningKey
import com.hermes.agent.plugins.NousDashboardAuthProvider
import com.hermes.agent.plugins.OidcDiscovery
import com.hermes.agent.plugins.SelfHostedOIDCProvider
import com.hermes.agent.plugins.assessSecretStrength
import com.hermes.agent.plugins.assertProtocolCompliance
import com.hermes.agent.plugins.b64urlNoPad
import com.hermes.agent.plugins.basicSign
import com.hermes.agent.plugins.basicUnsign
import com.hermes.agent.plugins.classifyJwksLookupError
import com.hermes.agent.plugins.exchangeToken
import com.hermes.agent.plugins.hashPassword
import com.hermes.agent.plugins.parseJsonBody
import com.hermes.agent.plugins.parseLeeway
import com.hermes.agent.plugins.pkceLoginStart
import com.hermes.agent.plugins.refreshTokenFrom
import com.hermes.agent.plugins.resolveBasicSecret
import com.hermes.agent.plugins.resolveEnvOrCfg
import com.hermes.agent.plugins.scryptDerive
import com.hermes.agent.plugins.sessionFromClaims
import com.hermes.agent.plugins.shannonBits
import com.hermes.agent.plugins.validateRedirectUri
import com.hermes.agent.plugins.verifyJwt
import com.hermes.agent.plugins.verifyPassword
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Dashboard auth oracle — Kotlin (plugins/DashboardAuth.kt) vs asal Python.
 *
 * notes/dashboard_auth_test/oracle.py ke har CASE tag ko wahi values se
 * emit karta hai; compare.py structural JSON compare karta hai.
 * FIXED_NOW har jagah inject hota hai (providers ke nowSeconds/nowMillis
 * lambdas + verifyJwt ka nowEpochSeconds) taaki tokens deterministic rahen.
 */
const val FIXED_NOW: Long = 1780000000L

private val JSON = Json { ignoreUnknownKeys = true }

fun toJsonEl(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is String -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is Int -> JsonPrimitive(v)
    is Long -> JsonPrimitive(v)
    is Double -> JsonPrimitive(v)
    is Float -> JsonPrimitive(v.toDouble())
    is Number -> JsonPrimitive(v.toDouble())
    is Map<*, *> -> JsonObject(v.entries.associate { (k, vv) -> k.toString() to toJsonEl(vv) })
    is Pair<*, *> -> JsonArray(listOf(toJsonEl(v.first), toJsonEl(v.second)))
    is Triple<*, *, *> -> JsonArray(listOf(toJsonEl(v.first), toJsonEl(v.second), toJsonEl(v.third)))
    is Iterable<*> -> JsonArray(v.map { toJsonEl(it) })
    is Array<*> -> JsonArray(v.map { toJsonEl(it) })
    else -> JsonPrimitive(v.toString())
}

fun emit(tag: String, v: Any?) {
    println("CASE|$tag|" + JSON.encodeToString(JsonElement.serializer(), toJsonEl(v)))
}

/** Python exception naam: Kotlin require() ValueError banta hai, baaki naam ek jaise. */
fun pyTypeName(exc: Throwable): String = when (exc) {
    is IllegalArgumentException -> "ValueError"
    is IllegalStateException -> "RuntimeError"
    else -> exc::class.simpleName ?: "Exception"
}

fun errOutcome(fn: () -> Any?): List<Any?> {
    return try {
        val r = fn()
        listOf("OK", if (r is Unit) null else r)
    } catch (exc: Throwable) {
        // Kotlin NotImplementedError Error hai (Exception nahi) — Python me woh Exception hai.
        listOf(pyTypeName(exc), exc.message ?: "")
    }
}

fun sessionDict(s: DashboardSession): Map<String, Any?> = linkedMapOf(
    "user_id" to s.userId, "email" to s.email, "display_name" to s.displayName,
    "org_id" to s.orgId, "provider" to s.provider, "expires_at" to s.expiresAt,
    "access_token" to s.accessToken, "refresh_token" to s.refreshToken,
)

fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

// ---- JWT sign (test keys; oracle apni keys se wahi claims sign karta hai) ----

private val rsaKeys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
private val ecKeys = KeyPairGenerator.getInstance("EC").apply {
    initialize(ECGenParameterSpec("secp256r1"))
}.genKeyPair()

private fun derToRaw(der: ByteArray): ByteArray {
    // DER SEQUENCE { INTEGER r, INTEGER s } -> 64-byte R||S (P-256).
    var pos = 0
    require(der[pos++] == 0x30.toByte())
    var len = der[pos++].toInt() and 0xFF
    if (len and 0x80 != 0) {
        val nLen = len and 0x7F
        len = 0
        repeat(nLen) { len = (len shl 8) or (der[pos++].toInt() and 0xFF) }
    }
    fun readInt(): ByteArray {
        require(der[pos++] == 0x02.toByte())
        val l = der[pos++].toInt() and 0xFF
        var b = der.copyOfRange(pos, pos + l)
        pos += l
        while (b.size > 1 && b[0] == 0.toByte()) b = b.copyOfRange(1, b.size)
        return b
    }
    val r = readInt()
    val s = readInt()
    val out = ByteArray(64)
    r.copyInto(out, 32 - minOf(32, r.size), maxOf(0, r.size - 32), r.size)
    s.copyInto(out, 64 - minOf(32, s.size), maxOf(0, s.size - 32), s.size)
    return out
}

private fun jsonStr(m: Map<String, Any?>): String {
    val sb = StringBuilder("{")
    var first = true
    for ((k, v) in m) {
        if (!first) sb.append(",")
        first = false
        sb.append("\"").append(k).append("\":")
        sb.append(jsonValue(v))
    }
    return sb.append("}").toString()
}

private fun jsonValue(v: Any?): String = when (v) {
    null -> "null"
    is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    is Number, is Boolean -> v.toString()
    is Map<*, *> -> jsonStr(v.entries.associate { (k, vv) -> k.toString() to vv })
    is Iterable<*> -> "[" + v.joinToString(",") { jsonValue(it) } + "]"
    else -> "\"" + v.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

fun signJwt(claims: Map<String, Any?>, alg: String, kid: String): String {
    val header = jsonStr(linkedMapOf("alg" to alg, "typ" to "JWT", "kid" to kid))
    val payload = jsonStr(claims)
    val signingInput = b64urlNoPad(header.toByteArray(Charsets.UTF_8)) + "." +
        b64urlNoPad(payload.toByteArray(Charsets.UTF_8))
    val sig = Signature.getInstance(if (alg == "RS256") "SHA256withRSA" else "SHA256withECDSA")
    sig.initSign(if (alg == "RS256") rsaKeys.private else ecKeys.private)
    sig.update(signingInput.toByteArray(Charsets.US_ASCII))
    val rawSig = sig.sign()
    val sigBytes = if (alg == "RS256") rawSig else derToRaw(rawSig)
    return "$signingInput.${b64urlNoPad(sigBytes)}"
}

fun signRs256(claims: Map<String, Any?>, kid: String = "test-kid-1"): String = signJwt(claims, "RS256", kid)
fun signEs256(claims: Map<String, Any?>, kid: String = "test-kid-ec"): String = signJwt(claims, "ES256", kid)

// ---- Fake JWKS client (oracle ke FakeJwksClient jaisa) ----

class FakeJwksClient(private val mode: String = "ok") : JwksClient {
    override fun getSigningKey(token: String): JwksSigningKey {
        if (mode == "connection") throw JwksLookupFailure.Connection("JWKS down")
        if (mode == "client_error") throw JwksLookupFailure.ClientError("bad jwks shape")
        if (mode == "other") throw RuntimeException("weird")
        val headerSeg = token.split(".").getOrNull(0)
            ?: throw JwksLookupFailure.NotJwt("Not enough segments")
        val headerJson = try {
            val bytes = Base64.getUrlDecoder().decode(
                headerSeg.padEnd(headerSeg.length + (4 - headerSeg.length % 4) % 4, '='))
            JSON.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        } catch (e: Exception) {
            throw JwksLookupFailure.NotJwt(e.message ?: "bad header")
        }
        val kid = headerJson["kid"]?.let { (it as? JsonPrimitive)?.content } ?: ""
        return when (kid) {
            "test-kid-1" -> JwksSigningKey("RS256", rsaKeys.public)
            "test-kid-ec" -> JwksSigningKey("ES256", ecKeys.public)
            else -> throw JwksLookupFailure.NoKeyForKid("no key for kid '$kid'")
        }
    }
}

fun fakeJwksFactory(mode: String = "ok"): JwksClientFactory = JwksClientFactory { FakeJwksClient(mode) }

// ---- Fake HTTP (oracle ke FAKE_HTTP jaisa) ----

var fakePost: ((String, Map<String, String>, Map<String, String>) -> HttpResponse)? = null
var fakeGet: ((String, Map<String, String>, Boolean) -> HttpResponse)? = null

val poster = HttpPoster { url, data, headers ->
    fakePost?.invoke(url, data, headers) ?: throw IllegalStateException("no fake POST configured")
}
val getter = HttpGetter { url, headers, follow ->
    fakeGet?.invoke(url, headers, follow) ?: throw IllegalStateException("no fake GET configured")
}

fun fakePostFactory(status: Int, body: String, contentType: String = "application/json"): (String, Map<String, String>, Map<String, String>) -> HttpResponse =
    { _, _, _ -> HttpResponse(status, body, contentType) }

fun jsonBody(v: Any?): String = JSON.encodeToString(JsonElement.serializer(), toJsonEl(v))

fun main() {
    val env = mutableMapOf<String, String>()
    // ---- shared: b64url / leeway / env-or-cfg / redirect ----
    emit("b64url", listOf(
        b64urlNoPad(byteArrayOf()),
        b64urlNoPad(byteArrayOf(0xFB.toByte(), 0xFF.toByte())),
        b64urlNoPad("hello".toByteArray(Charsets.UTF_8)),
    ))
    emit("parse_leeway", listOf(null, "", "30", "0", "-5", "abc", "nan", "inf", "  45.5  ", 60, "60.0").map { parseLeeway(it) })
    env["DA_TEST_X"] = "  envval  "
    env["DA_TEST_EMPTY"] = "   "
    emit("resolve_env_or_cfg", listOf(
        resolveEnvOrCfg(env, "DA_TEST_X", "cfgval"),
        resolveEnvOrCfg(env, "DA_TEST_EMPTY", "cfgval"),
        resolveEnvOrCfg(env, "DA_TEST_MISSING", "cfgval"),
        resolveEnvOrCfg(env, "DA_TEST_MISSING", ""),
        resolveEnvOrCfg(env, "DA_TEST_MISSING", null),
    ))
    emit("validate_redirect_uri", listOf(
        errOutcome { validateRedirectUri("https://dash.example.com/auth/callback") },
        errOutcome { validateRedirectUri("http://192.168.1.5:8080/auth/callback") },
        errOutcome { validateRedirectUri("ftp://x/auth/callback") },
        errOutcome { validateRedirectUri("https://x/other") },
        errOutcome { validateRedirectUri("https://x") },
    ))

    // ---- PKCE: structural properties (random values — sirf properties compare hongi) ----
    val start = pkceLoginStart(
        "https://idp.example.com/oauth/authorize", clientId = "cid1",
        scope = "openid profile", redirectUri = "https://dash.example.com/auth/callback")
    val cookie = start.cookiePayload["hermes_session_pkce"] ?: ""
    val verifier = cookie.split("verifier=")[1]
    val state = cookie.split(";")[0].split("state=")[1]
    val params = start.redirectUrl.split("?", limit = 2)[1].split("&")
        .associate { it.split("=", limit = 2).let { p -> p[0] to p[1] } }
    val challengeOk = params["code_challenge"] == b64urlNoPad(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    emit("pkce_props", linkedMapOf(
        "verifier_len" to verifier.length, "state_len" to state.length,
        "challenge_ok" to challengeOk, "method" to params["code_challenge_method"],
        "response_type" to params["response_type"], "client_id" to params["client_id"],
        "cookie_has_state" to cookie.startsWith("state="), "cookie_has_verifier" to (";verifier=" in cookie),
    ))

    // ---- parse_json_body / exchange_token / refresh_token_from / session_from_claims ----
    emit("parse_json_body", listOf(
        parseJsonBody("application/json", """{"a": 1}"""),
        parseJsonBody("text/plain", """{"a": 1}"""),
        parseJsonBody("application/json", "[1, 2]"),
        parseJsonBody("application/json", "{bad"),
        parseJsonBody(null, """{"a": 1}"""),
    ))

    fun exchangeOk(): Pair<String, Map<String, Any?>> {
        fakePost = fakePostFactory(200, jsonBody(linkedMapOf("id_token" to "tok123", "refresh_token" to "rt1", "token_type" to "Bearer")))
        return exchangeToken("https://idp/token", mapOf("grant_type" to "x"), headers = null,
            badRequest = { msg -> com.hermes.agent.plugins.InvalidCodeError(msg) },
            idp = "IDP", endpoint = "OIDC token endpoint", tokenKey = "id_token",
            missingMsg = "missing id_token", http = poster)
    }
    fun exchangeCase(status: Int, body: String, exc: (String) -> Exception): Pair<String, Map<String, Any?>> {
        fakePost = fakePostFactory(status, body)
        return exchangeToken("https://idp/token", mapOf("grant_type" to "x"), headers = null,
            badRequest = exc, idp = "IDP", endpoint = "OIDC token endpoint", tokenKey = "id_token",
            missingMsg = "missing id_token", http = poster)
    }
    emit("exchange_token", listOf(
        errOutcome { exchangeOk() },
        errOutcome { exchangeCase(400, jsonBody(linkedMapOf("error" to "invalid_grant"))) { msg -> com.hermes.agent.plugins.InvalidCodeError(msg) } },
        errOutcome { exchangeCase(400, jsonBody(linkedMapOf("error" to "invalid_grant"))) { msg -> com.hermes.agent.plugins.RefreshExpiredError(msg) } },
        errOutcome { exchangeCase(500, "boom") { msg -> com.hermes.agent.plugins.InvalidCodeError(msg) } },
        errOutcome { exchangeCase(200, jsonBody(linkedMapOf("token_type" to "Bearer"))) { msg -> com.hermes.agent.plugins.InvalidCodeError(msg) } },
        errOutcome { exchangeCase(200, jsonBody(linkedMapOf("id_token" to "tok", "token_type" to "mac"))) { msg -> com.hermes.agent.plugins.InvalidCodeError(msg) } },
    ))
    emit("refresh_token_from", listOf(
        refreshTokenFrom(mapOf("refresh_token" to "rt1")),
        refreshTokenFrom(emptyMap()),
        refreshTokenFrom(emptyMap(), "prev"),
        refreshTokenFrom(mapOf("refresh_token" to 5), "prev"),
        refreshTokenFrom(mapOf("refresh_token" to ""), "prev"),
    ))
    emit("session_from_claims", listOf(
        errOutcome { sessionDict(sessionFromClaims("nous", linkedMapOf("sub" to "u1", "exp" to FIXED_NOW + 100), accessToken = "at", refreshToken = "rt")) },
        errOutcome { sessionFromClaims("nous", linkedMapOf("exp" to FIXED_NOW + 100), accessToken = "at", refreshToken = "rt") },
        errOutcome { sessionDict(sessionFromClaims("self-hosted", linkedMapOf("sub" to "u2", "exp" to FIXED_NOW + 50), accessToken = "at2", refreshToken = "", email = "a@b.c", displayName = "Ann", orgId = "org1")) },
    ))

    // ---- classify_jwks_lookup_error ----
    emit("classify_jwks", listOf(
        JwksLookupFailure.Connection("down"),
        JwksLookupFailure.NotJwt("not a jwt"),
        JwksLookupFailure.NoKeyForKid("no key"),
        JwksLookupFailure.ClientError("bad shape"),
        JwksLookupFailure.InvalidToken("bad token"),
        RuntimeException("weird"),
    ).map { e -> listOf(pyTypeName(classifyJwksLookupError(e) as Exception), (classifyJwksLookupError(e) as Exception).message ?: "") })

    // ---- scrypt vectors ----
    emit("scrypt_vectors", listOf(
        hexOf(scryptDerive(byteArrayOf(), byteArrayOf(), 16, 1, 1, 64)),
        hexOf(scryptDerive("password".toByteArray(), "NaCl".toByteArray(), 1024, 8, 16, 64)),
        hexOf(scryptDerive("pleaseletmein".toByteArray(), "SodiumChloride".toByteArray(), 16384, 8, 1, 64)),
        hexOf(scryptDerive("pw".toByteArray(), "salt1234".toByteArray(), 16384, 8, 1, 32)),
    ))
    val fixedSalt = ByteArray(16) { it.toByte() }
    val fixedHash = hashPassword("pw", fixedSalt)
    emit("hash_password_fixed_salt", fixedHash)
    emit("verify_password", listOf(
        verifyPassword("pw", fixedHash),
        verifyPassword("no", fixedHash),
        verifyPassword("pw", "scrypt\$16384\$8\$1\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
        verifyPassword("pw", "bcrypt\$1\$2"),
        verifyPassword("pw", "scrypt\$abc\$8\$1\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
        verifyPassword("pw", "scrypt\$16384\$8\$1\$!!!\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
        verifyPassword("pw", "short"),
    ))
    val h = hashPassword("pw")
    val parts = h.split("$")
    emit("hash_password_format", listOf(
        parts[0], parts[1], parts[2], parts[3],
        Base64.getDecoder().decode(parts[4]).size, Base64.getDecoder().decode(parts[5]).size,
        verifyPassword("pw", h),
    ))

    // ---- Basic: sign/unsign round-trip ----
    val secret = ByteArray(32) { it.toByte() }
    emit("basic_sign", listOf(
        basicSign(linkedMapOf("sub" to "u1", "kind" to "access", "exp" to FIXED_NOW + 3600), secret),
        basicSign(linkedMapOf("sub" to "u1", "kind" to "refresh", "exp" to FIXED_NOW + 30 * 24 * 3600), secret),
    ))
    val goodTok = basicSign(linkedMapOf("sub" to "u1", "kind" to "access", "exp" to FIXED_NOW + 3600), secret)
    val expiredTok = basicSign(linkedMapOf("sub" to "u1", "kind" to "access", "exp" to FIXED_NOW - 10), secret)
    val refreshTok = basicSign(linkedMapOf("sub" to "u1", "kind" to "refresh", "exp" to FIXED_NOW + 3600), secret)
    val tampered = goodTok.dropLast(4) + (if (goodTok.takeLast(4) != "AAAA") "AAAA" else "BBBB")
    emit("basic_unsign", listOf(
        basicUnsign(goodTok, secret, "access", FIXED_NOW),
        basicUnsign(goodTok, secret, "refresh", FIXED_NOW),
        basicUnsign(expiredTok, secret, "access", FIXED_NOW),
        basicUnsign(refreshTok, secret, "access", FIXED_NOW),
        basicUnsign(tampered, secret, "access", FIXED_NOW),
        basicUnsign("not-a-token", secret, "access", FIXED_NOW),
        basicUnsign(goodTok, "wrong-secret-0123456789abcdef".toByteArray(Charsets.UTF_8), "access", FIXED_NOW),
    ))

    // ---- BasicAuthProvider flow ----
    val basic = BasicAuthProvider(username = "alice", passwordHash = fixedHash, secret = secret, nowSeconds = { FIXED_NOW })
    emit("basic_login", listOf(
        errOutcome { sessionDict(basic.completePasswordLogin("alice", "pw")) },
        errOutcome { basic.completePasswordLogin("alice", "no") },
        errOutcome { basic.completePasswordLogin("mallory", "pw") },
        errOutcome { basic.completePasswordLogin("", "pw") },
    ))
    val sess = basic.completePasswordLogin("alice", "pw")
    emit("basic_session_flow", listOf(
        errOutcome { basic.verifySession(sess.accessToken)?.let { sessionDict(it) } },
        basic.verifySession("garbage"),
        errOutcome { sessionDict(basic.refreshSession(sess.refreshToken)) },
        errOutcome { basic.refreshSession("garbage") },
        errOutcome { basic.refreshSession("") },
        errOutcome { basic.revokeSession("anything") },
    ))
    val shortTtl = BasicAuthProvider(username = "alice", passwordHash = fixedHash, secret = secret, ttlSeconds = 10, nowSeconds = { FIXED_NOW })
    val s2 = shortTtl.completePasswordLogin("alice", "pw")
    emit("basic_ttl_clamp", s2.expiresAt - FIXED_NOW)
    emit("basic_ctor_errors", listOf(
        errOutcome { BasicAuthProvider(username = "", passwordHash = fixedHash, secret = secret) },
        errOutcome { BasicAuthProvider(username = "a", passwordHash = "", secret = secret) },
        errOutcome { BasicAuthProvider(username = "a", passwordHash = fixedHash, secret = "short".toByteArray(Charsets.UTF_8)) },
        errOutcome { BasicAuthProvider(username = "a", passwordHash = fixedHash, secret = secret).startLogin("https://x/auth/callback") },
    ))
    env["DA_BASIC_SECRET_B64"] = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    env["DA_BASIC_SECRET_HEX"] = ByteArray(32) { (it + 16).toByte() }.joinToString("") { "%02x".format(it) }
    env["DA_BASIC_SECRET_RAW"] = "my raw secret text here!!"
    emit("resolve_basic_secret", listOf(
        hexOf(resolveBasicSecret(resolveEnvOrCfg(env, "DA_BASIC_SECRET_B64", null))),
        hexOf(resolveBasicSecret(resolveEnvOrCfg(env, "DA_BASIC_SECRET_HEX", null))),
        hexOf(resolveBasicSecret(resolveEnvOrCfg(env, "DA_BASIC_SECRET_RAW", null))),
        resolveBasicSecret("").size,
    ))

    // ---- Drain ----
    val strong = "K7fQ2xZ9mN4pL8wR3tY6vB1hJ5dG0sA9cE2kM7nP4qR5"
    emit("drain_shannon", listOf(
        shannonBits(""), shannonBits("aaaa"), shannonBits("ab"), shannonBits(strong),
    ))
    emit("drain_assess", listOf(
        assessSecretStrength(""),
        assessSecretStrength("short"),
        assessSecretStrength("a".repeat(50)),
        assessSecretStrength("abcdefghij".repeat(5)),
        assessSecretStrength(strong),
    ))
    val drain = DrainSecretProvider(secret = strong)
    emit("drain_verify_token", listOf(
        drain.verifyToken(strong)?.let { listOf(it.principal, it.provider, it.scopes) },
        drain.verifyToken("wrong"),
        drain.verifyToken(""),
        drain.verifySession("x"),
        errOutcome { drain.refreshSession("x") },
        errOutcome { DrainSecretProvider(secret = "weak") },
    ))

    // ---- Nous ----
    fun nousClaims(vararg over: Pair<String, Any?>): Map<String, Any?> {
        val c = linkedMapOf<String, Any?>(
            "sub" to "user-1", "aud" to "agent:inst1", "iss" to "https://portal.nousresearch.com",
            "exp" to FIXED_NOW + 3600, "iat" to FIXED_NOW - 10,
            "agent_instance_id" to "inst1", "oauth_contract_version" to 1, "org_id" to "org-9",
        )
        for ((k, v) in over) c[k] = v
        return c
    }
    fun nousClaimsMinus(vararg drop: String): Map<String, Any?> {
        val c = nousClaims().toMutableMap()
        for (k in drop) c.remove(k)
        return c
    }
    val nous = NousDashboardAuthProvider(
        clientId = "agent:inst1", portalUrl = "https://portal.nousresearch.com",
        http = poster, jwksClientFactory = fakeJwksFactory("ok"), nowSeconds = { FIXED_NOW })
    emit("nous_claims_for", listOf(
        errOutcome { nous.claimsFor(signRs256(nousClaims())) },
        errOutcome { nous.claimsFor(signRs256(nousClaims("agent_instance_id" to "other"))) },
        errOutcome { nous.claimsFor(signRs256(nousClaims("oauth_contract_version" to 2))) },
        errOutcome { nous.claimsFor(signRs256(nousClaimsMinus("oauth_contract_version"))) },
        errOutcome { nous.claimsFor(signRs256(nousClaims("exp" to FIXED_NOW - 3600))) },
        errOutcome { nous.claimsFor(signRs256(nousClaims("aud" to "agent:other"))) },
        errOutcome { nous.claimsFor("not-a-jwt") },
    ))
    emit("nous_start_login", listOf(
        errOutcome { nous.startLogin("https://dash.example.com/auth/callback").redirectUrl.split("?")[0] },
        errOutcome { nous.startLogin("https://x/other") },
    ))
    emit("nous_ctor", listOf(
        errOutcome { NousDashboardAuthProvider(clientId = "bad-id", portalUrl = "https://portal.nousresearch.com", http = poster) },
    ))
    val fakeAt = signRs256(nousClaims())
    fakePost = fakePostFactory(200, jsonBody(linkedMapOf("access_token" to fakeAt, "refresh_token" to "rt-new", "token_type" to "Bearer")))
    val sessNous = nous.completeLogin("c1", "s1", "v1", "https://dash.example.com/auth/callback")
    emit("nous_grant", sessionDict(sessNous).filterKeys { it != "access_token" })
    emit("nous_grant_token_is_jwt", sessNous.accessToken == fakeAt)
    fakePost = fakePostFactory(200, jsonBody(linkedMapOf("access_token" to fakeAt, "token_type" to "Bearer")))
    val sessNous2 = nous.refreshSession("rt-old")
    emit("nous_refresh_no_rt_in_payload", sessNous2.refreshToken)
    val nousBad = NousDashboardAuthProvider(
        clientId = "agent:inst1", portalUrl = "https://portal.nousresearch.com",
        http = poster, jwksClientFactory = fakeJwksFactory("connection"), nowSeconds = { FIXED_NOW })
    emit("nous_verify_session_jwks_down", listOf(
        errOutcome { nousBad.verifySession(fakeAt) },
    ))
    val nousNone = NousDashboardAuthProvider(
        clientId = "agent:inst1", portalUrl = "https://portal.nousresearch.com",
        http = poster, jwksClientFactory = fakeJwksFactory("ok"), nowSeconds = { FIXED_NOW })
    emit("nous_verify_session", listOf(
        errOutcome { nousNone.verifySession(fakeAt)?.userId },
        nousNone.verifySession(signRs256(nousClaims("exp" to FIXED_NOW - 3600))),
    ))

    // ---- Self-hosted ----
    val disco = linkedMapOf<String, Any?>(
        "issuer" to "https://idp.example.com",
        "authorization_endpoint" to "https://idp.example.com/oauth/authorize",
        "token_endpoint" to "https://idp.example.com/oauth/token",
        "jwks_uri" to "https://idp.example.com/.well-known/jwks.json",
        "revocation_endpoint" to "https://idp.example.com/oauth/revoke",
        "token_endpoint_auth_methods_supported" to listOf("client_secret_basic", "client_secret_post"),
    )
    fun fakeGetOk(url: String, headers: Map<String, String>, follow: Boolean): HttpResponse =
        HttpResponse(200, jsonBody(disco), "application/json", "https://idp.example.com/.well-known/openid-configuration")
    fakeGet = ::fakeGetOk
    val sh = SelfHostedOIDCProvider(
        issuer = "https://idp.example.com", clientId = "cid123",
        http = poster, httpGet = getter, nowMillis = { FIXED_NOW * 1000 })
    fun discoDict(d: OidcDiscovery): Map<String, Any?> = linkedMapOf(
        "issuer" to d.issuer, "authorization_endpoint" to d.authorizationEndpoint,
        "token_endpoint" to d.tokenEndpoint, "jwks_uri" to d.jwksUri,
        "revocation_endpoint" to d.revocationEndpoint,
        "token_endpoint_auth_methods_supported" to d.tokenEndpointAuthMethodsSupported,
    )
    emit("selfhosted_discovery", listOf(
        errOutcome { discoDict(sh.getDiscovery()) },
        errOutcome { sh.startLogin("https://dash.example.com/auth/callback").redirectUrl.split("?")[0] },
        errOutcome { sh.startLogin("https://x/other") },
    ))
    fun shWithDisco(discoDoc: Map<String, Any?>, finalUrl: String = "https://idp.example.com/.well-known/openid-configuration"): SelfHostedOIDCProvider {
        fakeGet = { _, _, _ -> HttpResponse(200, jsonBody(discoDoc), "application/json", finalUrl) }
        return SelfHostedOIDCProvider(
            issuer = "https://idp.example.com", clientId = "cid123",
            http = poster, httpGet = getter, nowMillis = { FIXED_NOW * 1000 })
    }
    fun discoWith(vararg over: Pair<String, Any?>): Map<String, Any?> {
        val d = disco.toMutableMap()
        for ((k, v) in over) d[k] = v
        return d
    }
    emit("selfhosted_discovery_errors", listOf(
        errOutcome { shWithDisco(discoWith("issuer" to "https://evil.example.com")).getDiscovery() },
        errOutcome { shWithDisco(discoWith("token_endpoint" to "")).getDiscovery() },
        errOutcome { shWithDisco(disco, "https://evil.example.com/.well-known/openid-configuration").getDiscovery() },
        errOutcome { shWithDisco(linkedMapOf("issuer" to "https://idp.example.com")).getDiscovery() },
    ))
    emit("selfhosted_token_endpoint_auth", listOf(
        sh.tokenEndpointAuth(OidcDiscovery("https://idp.example.com", "https://idp.example.com/oauth/authorize", "https://idp.example.com/oauth/token", "https://idp.example.com/.well-known/jwks.json")),
        SelfHostedOIDCProvider(issuer = "https://idp.example.com", clientId = "cid123", clientSecret = "s3cret:with:colons", http = poster, httpGet = getter)
            .tokenEndpointAuth(OidcDiscovery("https://idp.example.com", "a", "t", "j", tokenEndpointAuthMethodsSupported = listOf("client_secret_post"))),
        SelfHostedOIDCProvider(issuer = "https://idp.example.com", clientId = "cid123", clientSecret = "s3cret:with:colons", http = poster, httpGet = getter)
            .tokenEndpointAuth(OidcDiscovery("https://idp.example.com", "a", "t", "j", tokenEndpointAuthMethodsSupported = listOf("client_secret_basic", "client_secret_post"))),
        SelfHostedOIDCProvider(issuer = "https://idp.example.com", clientId = "cid123", clientSecret = "s3cret:with:colons", http = poster, httpGet = getter)
            .tokenEndpointAuth(OidcDiscovery("https://idp.example.com", "a", "t", "j")),
    ))
    emit("selfhosted_origin", listOf(
        com.hermes.agent.plugins.originOf("https://h"),
        com.hermes.agent.plugins.originOf("https://h:443"),
        com.hermes.agent.plugins.originOf("http://h:80"),
        com.hermes.agent.plugins.originOf("https://h:8443"),
    ))
    emit("selfhosted_require_https", listOf(
        errOutcome { com.hermes.agent.plugins.requireHttpsOrLoopback("https://idp.example.com", "issuer") },
        errOutcome { com.hermes.agent.plugins.requireHttpsOrLoopback("http://localhost:8080", "issuer") },
        errOutcome { com.hermes.agent.plugins.requireHttpsOrLoopback("http://idp.example.com", "issuer") },
    ))
    val idClaims = linkedMapOf<String, Any?>(
        "sub" to "u9", "aud" to "cid123", "iss" to "https://idp.example.com",
        "exp" to FIXED_NOW + 3600, "iat" to FIXED_NOW - 10,
        "email" to "ann@example.com", "name" to "Ann", "groups" to listOf("team-a", "team-b"),
    )
    val idToken = signEs256(idClaims)
    fakeGet = ::fakeGetOk
    val sh2 = SelfHostedOIDCProvider(
        issuer = "https://idp.example.com", clientId = "cid123",
        http = poster, httpGet = getter, jwksClientFactory = fakeJwksFactory("ok"),
        nowMillis = { FIXED_NOW * 1000 })
    sh2.getDiscovery() // cache discovery first — fresh fetch resets jwks client (asal jaisa)
    emit("selfhosted_verify_id_token", listOf(
        errOutcome { sh2.verifyIdToken(idToken) },
        errOutcome { sh2.verifyIdToken(signRs256(idClaims)) },
    ))
    emit("selfhosted_session", listOf(
        errOutcome { sessionDict(sh2.session(idToken, "rt1", idClaims)).filterKeys { it != "access_token" } },
        errOutcome { sessionDict(sh2.session(idToken, "rt1", linkedMapOf("sub" to "u10", "exp" to FIXED_NOW + 10, "preferred_username" to "bob"))).filterKeys { it != "access_token" } },
        errOutcome { sessionDict(sh2.session(idToken, "rt1", linkedMapOf("sub" to "u11", "exp" to FIXED_NOW + 10, "email" to "c@d.e", "org_id" to "o7"))).filterKeys { it != "access_token" } },
    ))
    fakePost = fakePostFactory(200, jsonBody(linkedMapOf("id_token" to idToken, "refresh_token" to "rt9", "token_type" to "Bearer")))
    val gsess = sh2.completeLogin("c9", "s9", "v9", "https://dash.example.com/auth/callback")
    emit("selfhosted_grant", sessionDict(gsess).filterKeys { it != "access_token" })
    fakePost = fakePostFactory(200, jsonBody(linkedMapOf("id_token" to idToken, "token_type" to "Bearer")))
    val gsess2 = sh2.refreshSession("rt-prev")
    emit("selfhosted_refresh_keeps_prev_rt", gsess2.refreshToken)

    // ---- verify_jwt direct ----
    fun verifyCase(token: String, algs: List<String>, aud: String, iss: String, mode: String = "ok", leeway: Double = 60.0): List<Any?> =
        errOutcome {
            verifyJwt(token, FakeJwksClient(mode), algorithms = algs, audience = aud, issuer = iss,
                label = "access token", leeway = leeway, nowEpochSeconds = FIXED_NOW)
        }
    val good = linkedMapOf<String, Any?>(
        "sub" to "u1", "aud" to "agent:inst1", "iss" to "https://portal.nousresearch.com",
        "exp" to FIXED_NOW + 3600, "iat" to FIXED_NOW - 10,
    )
    fun goodWith(vararg over: Pair<String, Any?>): Map<String, Any?> {
        val c = good.toMutableMap()
        for ((k, v) in over) c[k] = v
        return c
    }
    fun goodMinus(vararg drop: String): Map<String, Any?> {
        val c = good.toMutableMap()
        for (k in drop) c.remove(k)
        return c
    }
    emit("verify_jwt", listOf(
        verifyCase(signRs256(good), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(goodWith("exp" to FIXED_NOW - 30)), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(goodWith("exp" to FIXED_NOW - 3600)), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(goodWith("nbf" to FIXED_NOW + 3600)), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(goodWith("iat" to FIXED_NOW + 3600)), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(goodWith("aud" to "agent:other")), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(goodWith("iss" to "https://other.example.com")), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(goodMinus("sub")), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(good), listOf("ES256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signEs256(good), listOf("RS256", "ES256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase("not-a-jwt", listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(good, kid = "unknown-kid"), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"),
        verifyCase(signRs256(good), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com", mode = "connection"),
        verifyCase(signRs256(good), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com", mode = "client_error"),
        verifyCase(signRs256(good), listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com", mode = "other"),
    ))
    val partsT = signRs256(good).split(".")
    val tamperedPayload = partsT[0] + "." + b64urlNoPad(jsonStr(goodWith("sub" to "mallory")).toByteArray(Charsets.UTF_8)) + "." + partsT[2]
    emit("verify_jwt_tampered", verifyCase(tamperedPayload, listOf("RS256"), "agent:inst1", "https://portal.nousresearch.com"))

    // ---- protocol compliance ----
    emit("protocol_compliance", listOf(
        errOutcome { assertProtocolCompliance(basic) },
        errOutcome { assertProtocolCompliance(drain) },
        errOutcome { assertProtocolCompliance(nous) },
    ))
}
