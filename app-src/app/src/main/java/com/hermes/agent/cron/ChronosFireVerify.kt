package com.hermes.agent.cron

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Chronos inbound cron-fire token verification.
 *
 * Asal: `plugins/cron_providers/chronos/verify.py` (`verify_nas_fire_token`).
 * NAS `/api/cron/fire` par short-lived NAS-minted JWT bhejta hai; koi job
 * chalne se pehle use verify karna hota hai (PyJWT ki jagah yaha
 * `java.security` — koi JWT library nahi hai).
 *
 * Jaach (asal jaisi, kabhi throw nahi — fail par null):
 * - token + expected audience khaali na ho; JWKS/key configure ho
 *   (na ho toh unsigned decode par kabhi fallback nahi — seedha refuse).
 * - Asymmetric signature hi (JWKS URL ya inline PEM public key);
 *   symmetric (HS*) reject — allowed: RS256/RS384/RS512/ES256/ES384.
 * - `aud` me expected audience ho, `exp`/`nbf` leeway (default 30s) ke
 *   saath, `iss` configure ho toh barabar ho, aur `purpose == "cron_fire"`
 *   ho (aam agent JWT yaha replay na ho).
 * - JWKS process-wide cache hoti hai (asal `_JWK_CLIENTS` jaisa) taaki
 *   har fire par JWKS dobara fetch na ho.
 */
object ChronosFireVerify {

    const val FIRE_PURPOSE = "cron_fire"
    val ALLOWED_ALGORITHMS = setOf("RS256", "RS384", "RS512", "ES256", "ES384")
    const val DEFAULT_LEEWAY_SECONDS = 30L

    private val json = Json { ignoreUnknownKeys = true }

    /** JWKS fetch seam (test me fake chalta hai). */
    fun interface JwksFetcher {
        fun fetch(url: String): String?
    }

    class OkHttpJwksFetcher(
        private val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build(),
    ) : JwksFetcher {
        override fun fetch(url: String): String? {
            val req = Request.Builder().url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "HermesAgent/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code / 100 != 2) return null
                return resp.body?.string()
            }
        }
    }

    private data class JwkKey(
        val kty: String,
        val kid: String?,
        val alg: String?,
        val n: String?,
        val e: String?,
        val x: String?,
        val y: String?,
        val crv: String?,
    )

    // Process-wide JWKS cache, URL se keyed (asal `_JWK_CLIENTS` jaisa).
    private val jwksCache = mutableMapOf<String, List<JwkKey>>()
    private val jwksCacheLock = Any()

    /** Test ke liye cache saaf karo. */
    fun clearJwksCache() {
        synchronized(jwksCacheLock) { jwksCache.clear() }
    }

    /**
     * NAS-minted cron-fire JWT verify karo; decoded claims wapas do ya null.
     * Kabhi throw nahi karta — handler bina leak kiye 401 de sakta hai.
     */
    fun verifyNasFireToken(
        token: String,
        expectedAudience: String,
        jwksOrKey: String? = null,
        issuer: String? = null,
        leewaySeconds: Long = DEFAULT_LEEWAY_SECONDS,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
        jwksFetcher: JwksFetcher? = null,
        log: (String) -> Unit = {},
    ): Map<String, Any?>? {
        if (token.isEmpty() || expectedAudience.isEmpty()) return null
        if (jwksOrKey.isNullOrEmpty()) {
            log("cron fire: no JWKS/key configured; refusing token")
            return null
        }
        val parts = token.split(".")
        if (parts.size != 3) return null
        val (headerB64, payloadB64, signatureB64) = parts
        val header = try {
            json.parseToJsonElement(base64UrlDecodeToString(headerB64)) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val alg = (header["alg"] as? JsonPrimitive)?.stringOrNull
        if (alg !in ALLOWED_ALGORITHMS) return null
        val kid = (header["kid"] as? JsonPrimitive)?.stringOrNull
        val signature = try {
            base64UrlDecode(signatureB64)
        } catch (_: Exception) {
            return null
        }
        val signingKey = try {
            resolveSigningKey(jwksOrKey, kid, alg!!, jwksFetcher)
        } catch (e: Exception) {
            log("cron fire: token verification failed: $e")
            return null
        } ?: return null
        val signatureValid = try {
            verifySignature(alg, signingKey, "$headerB64.$payloadB64", signature)
        } catch (_: Exception) {
            false
        }
        if (!signatureValid) {
            log("cron fire: token verification failed: signature mismatch")
            return null
        }
        val claims = try {
            json.parseToJsonElement(base64UrlDecodeToString(payloadB64)) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val claimsMap = claims.toMap()
        // exp + aud required hain (asal `options={"require": ["exp", "aud"]}`).
        val exp = (claims["exp"] as? JsonPrimitive)?.content?.toLongOrNull()
            ?: return null.also { log("cron fire: token verification failed: missing exp") }
        if (nowSeconds > exp + leewaySeconds) return null
        val nbf = (claims["nbf"] as? JsonPrimitive)?.content?.toLongOrNull()
        if (nbf != null && nowSeconds + leewaySeconds < nbf) return null
        val audOk = when (val aud = claims["aud"]) {
            is JsonPrimitive -> aud.stringOrNull == expectedAudience
            is JsonArray -> aud.any { (it as? JsonPrimitive)?.stringOrNull == expectedAudience }
            else -> false
        }
        if (!audOk) return null
        if (issuer != null) {
            val iss = (claims["iss"] as? JsonPrimitive)?.stringOrNull
            if (iss != issuer) return null
        }
        if (claimsMap["purpose"] != FIRE_PURPOSE) {
            log("cron fire: token missing/!=$FIRE_PURPOSE purpose claim")
            return null
        }
        return claimsMap
    }

    /** Active inbound-fire verifier (asal `get_fire_verifier`). */
    fun getFireVerifier(): (
        token: String,
        expectedAudience: String,
        jwksOrKey: String?,
        issuer: String?,
        leewaySeconds: Long,
        nowSeconds: Long,
        jwksFetcher: JwksFetcher?,
        log: (String) -> Unit,
    ) -> Map<String, Any?>? = ::verifyNasFireToken

    private fun resolveSigningKey(
        jwksOrKey: String,
        kid: String?,
        alg: String,
        jwksFetcher: JwksFetcher?,
    ): PublicKey? {
        return if (jwksOrKey.startsWith("http://") || jwksOrKey.startsWith("https://")) {
            val keys = loadJwks(jwksOrKey, jwksFetcher)
            val key = selectJwk(keys, kid) ?: return null
            jwkToPublicKey(key)
        } else {
            // Inline PEM public key (test / pinned-key deployments).
            pemToPublicKey(jwksOrKey)
        }
    }

    private fun loadJwks(url: String, fetcher: JwksFetcher?): List<JwkKey> {
        synchronized(jwksCacheLock) {
            jwksCache[url]?.let { return it }
        }
        val body = fetcher?.fetch(url) ?: return emptyList()
        val parsed = try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val keys = (parsed["keys"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            fun s(name: String): String? =
                (obj[name] as? JsonPrimitive)?.stringOrNull
            JwkKey(
                kty = s("kty") ?: "", kid = s("kid"), alg = s("alg"),
                n = s("n"), e = s("e"), x = s("x"), y = s("y"), crv = s("crv"),
            )
        } ?: emptyList()
        synchronized(jwksCacheLock) { jwksCache[url] = keys }
        return keys
    }

    private fun selectJwk(keys: List<JwkKey>, kid: String?): JwkKey? {
        if (kid != null) return keys.firstOrNull { it.kid == kid }
        return keys.singleOrNull()
    }

    private fun jwkToPublicKey(key: JwkKey): PublicKey? {
        return when (key.kty) {
            "RSA" -> {
                val n = key.n ?: return null
                val e = key.e ?: return null
                val spec = RSAPublicKeySpec(
                    BigInteger(1, base64UrlDecode(n)),
                    BigInteger(1, base64UrlDecode(e)),
                )
                KeyFactory.getInstance("RSA").generatePublic(spec)
            }
            "EC" -> {
                val x = key.x ?: return null
                val y = key.y ?: return null
                val curve = when (key.crv) {
                    "P-384" -> "secp384r1"
                    else -> "secp256r1"
                }
                val params = ecParameterSpec(curve)
                val point = ECPoint(
                    BigInteger(1, base64UrlDecode(x)),
                    BigInteger(1, base64UrlDecode(y)),
                )
                val spec = java.security.spec.ECPublicKeySpec(point, params)
                KeyFactory.getInstance("EC").generatePublic(spec)
            }
            else -> null
        }
    }

    private fun ecParameterSpec(curve: String): ECParameterSpec {
        val params = java.security.AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec(curve))
        return params.getParameterSpec(ECParameterSpec::class.java)
    }

    private fun pemToPublicKey(pem: String): PublicKey? {
        val body = pem.lines()
            .filter { !it.startsWith("-----") }
            .joinToString("")
            .trim()
        if (body.isEmpty()) return null
        val der = Base64.getDecoder().decode(body)
        val spec = X509EncodedKeySpec(der)
        return try {
            KeyFactory.getInstance("RSA").generatePublic(spec)
        } catch (_: Exception) {
            try {
                KeyFactory.getInstance("EC").generatePublic(spec)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun verifySignature(alg: String, key: PublicKey, signingInput: String, signature: ByteArray): Boolean {
        val jcaAlg = when (alg) {
            "RS256" -> "SHA256withRSA"
            "RS384" -> "SHA384withRSA"
            "RS512" -> "SHA512withRSA"
            "ES256" -> "SHA256withECDSA"
            "ES384" -> "SHA384withECDSA"
            else -> return false
        }
        val sig = Signature.getInstance(jcaAlg)
        sig.initVerify(key)
        sig.update(signingInput.toByteArray(Charsets.US_ASCII))
        val derSig = if (alg.startsWith("ES")) rawToDer(signature) else signature
        return sig.verify(derSig)
    }

    /** JWS raw R||S signature → DER SEQUENCE (Java ECDSA yahi maangta hai). */
    internal fun rawToDer(raw: ByteArray): ByteArray {
        require(raw.size % 2 == 0) { "odd ECDSA signature length" }
        val half = raw.size / 2
        fun derInt(bytes: ByteArray): ByteArray {
            var b = bytes.dropWhile { it == 0.toByte() }.toByteArray()
            if (b.isEmpty()) b = byteArrayOf(0)
            if (b[0].toInt() and 0x80 != 0) b = byteArrayOf(0) + b
            return byteArrayOf(0x02, b.size.toByte()) + b
        }
        val body = derInt(raw.copyOfRange(0, half)) + derInt(raw.copyOfRange(half, raw.size))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun base64UrlDecode(s: String): ByteArray {
        val padded = s.padEnd(((s.length + 3) / 4) * 4, '=')
        return Base64.getUrlDecoder().decode(padded)
    }

    private fun base64UrlDecodeToString(s: String): String =
        base64UrlDecode(s).toString(Charsets.UTF_8)

    private fun JsonObject.toMap(): Map<String, Any?> =
        entries.associate { (k, v) -> k to v.toAny() }

    private fun JsonElement.toAny(): Any? = when (this) {
        is JsonObject -> toMap()
        is JsonArray -> map { it.toAny() }
        is JsonPrimitive -> if (isString) content else content.toLongOrNull()
            ?: content.toDoubleOrNull() ?: content.toBooleanStrictOrNull() ?: content
        else -> null
    }
}
