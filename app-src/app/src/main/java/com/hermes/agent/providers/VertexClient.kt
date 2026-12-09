package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Vertex AI ke URL/region niyam — asal
 * `agent/vertex_adapter.py` ke `build_vertex_base_url` /
 * `_resolve_region` ka port।
 */
object VertexRoutes {

    /** Asal `DEFAULT_REGION` — Gemini 3.x preview sirf global par hai। */
    const val DEFAULT_REGION = "global"

    /** OAuth2 scope (asal `_CLOUD_PLATFORM_SCOPES`)। */
    const val CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform"

    /** Google ka token endpoint (SA JSON ka `token_uri` aksar yahi hota hai)। */
    const val DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"

    private val OPENAPI_PATH_MARKER = "/endpoints/openapi"
    private val PROJECT_LOCATION_REGEX =
        Regex("/projects/([^/]+)/locations/([^/]+)/")

    /**
     * OpenAI-compatible Vertex base URL (asal
     * `build_vertex_base_url`): `global` par nanga host,
     * warna `{region}-aiplatform.googleapis.com`।
     */
    fun buildVertexBaseUrl(projectId: String, region: String = DEFAULT_REGION): String {
        val resolved = region.trim().ifEmpty { DEFAULT_REGION }
        val host = if (resolved == DEFAULT_REGION) {
            "aiplatform.googleapis.com"
        } else {
            "$resolved-aiplatform.googleapis.com"
        }
        return "https://$host/v1beta1/projects/$projectId/locations/$resolved/endpoints/openapi"
    }

    /**
     * Base URL Vertex ke OpenAI-compatible endpoint wala hai
     * ya nahi: aiplatform host + `/endpoints/openapi` wala
     * rasta। (Native Gemini express base — bina `/projects/`
     * wala — isse alag hai; woh [GeminiNativeRoutes] ka hai।)
     */
    fun isVertexOpenAiBaseUrl(baseUrl: String?): Boolean {
        val raw = (baseUrl ?: "").trim().lowercase()
        if (raw.isEmpty()) return false
        return "aiplatform.googleapis.com" in raw && OPENAPI_PATH_MARKER in raw
    }

    /**
     * Poore Vertex URL se `(projectId, region)` — na mile toh
     * dono null (asal me project/region creds/config se aate
     * hain; URL se nikaalna is app ka sahayak rasta hai)।
     */
    fun parseProjectRegion(baseUrl: String?): Pair<String?, String?> {
        val match = PROJECT_LOCATION_REGEX.find(baseUrl ?: "") ?: return Pair(null, null)
        return Pair(
            match.groupValues[1].takeIf { it.isNotBlank() },
            match.groupValues[2].takeIf { it.isNotBlank() }
        )
    }
}

/** Service-account JSON ke woh hisse jo token mint ke liye chahiye। */
private data class VertexServiceAccount(
    val clientEmail: String,
    val privateKeyPem: String,
    val projectId: String?,
    val tokenUri: String
)

/** ADC user JSON (`gcloud auth application-default login` wali) ke hisse। */
private data class VertexAuthorizedUser(
    val clientId: String,
    val clientSecret: String,
    val refreshToken: String
)

/**
 * Vertex AI client — §1 `vertex_adapter.py` ka Android roop।
 *
 * Asal Python me Vertex ka `api_mode` `chat_completions` hi
 * rehta hai: adapter sirf OAuth2 token + asal base URL banata
 * hai (`get_vertex_config`) aur call OpenAI-compatible
 * endpoint par aam OpenAI client se jati hai। Is app me wahi
 * kaam hai — token minting call ke samay par hoti hai (token
 * ~1 ghante me expire hota hai), isliye ladder me is raaste
 * ka naam [ApiModes.VERTEX] rakha hai taaki loop client chun
 * sake (GEMINI_NATIVE wali soch); wire bilkul OpenAI-compatible
 * hi hai aur asal call [OpenAiClient] hi karta hai।
 *
 * Credentials sirf user ke saved Settings/Keystore se:
 * - Provider ki key me service-account JSON rakha ho toh
 *   RS256 JWT bana kar OAuth2 token mint hota hai (asal
 *   `google.oauth2.service_account` ka seedha port) — token
 *   cache hota hai, expiry se 5 minute pehle refresh
 *   (asal `_needs_refresh`)। ADC user JSON (refresh_token
 *   wali) bhi chalti hai — refresh grant se token।
 * - Key JSON na ho toh use ready access token mana jata
 *   hai (asal ADC — gcloud / metadata server — Android par
 *   hai hi nahi; yahi is roop ki imaandar seema hai)।
 * Project: config override > SA JSON ka `project_id` > base
 * URL se। Region: config override > base URL se > `global`
 * (asal precedence)।
 * 401 aaye toh cache saaf karke ek baar naya token mint
 * karke dobara (asal `_try_refresh_vertex_client_credentials`
 * wali recovery)।
 */
class VertexClient(
    private val openAiClient: OpenAiClient = OpenAiClient(),
    private val okHttp: OkHttpClient = defaultVertexHttpClient(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
) {

    private data class CachedToken(val token: String, val expiresAtMs: Long)

    /** Credential ke content-fingerprint se token cache (asal `_creds_cache` ki soch)। */
    private val tokenCache = ConcurrentHashMap<String, CachedToken>()

    /** Ek poora (non-streaming) Vertex call — asal call OpenAI-compatible wire par [openAiClient] se। */
    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        regionOverride: String? = null,
        projectOverride: String? = null
    ): ChatCompletionResponse {
        var route = resolveRoute(baseUrl, apiKey, regionOverride, projectOverride)
        try {
            return openAiClient.chatCompletion(route.baseUrl, route.token, request)
        } catch (e: OpenAiClientException) {
            if (e.statusCode == 401 && route.minted) {
                evictCachedToken(apiKey)
                route = resolveRoute(baseUrl, apiKey, regionOverride, projectOverride)
                return openAiClient.chatCompletion(route.baseUrl, route.token, request)
            }
            throw e
        }
    }

    /** Streaming Vertex call — token ki 401 recovery sirf tab jab ek bhi chunk na gaya ho। */
    fun chatCompletionChunkStream(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        regionOverride: String? = null,
        projectOverride: String? = null
    ): Flow<ChatCompletionResponse> = flow {
        var emitted = false
        var retried = false
        while (true) {
            val route = resolveRoute(baseUrl, apiKey, regionOverride, projectOverride)
            try {
                openAiClient.chatCompletionChunkStream(route.baseUrl, route.token, request)
                    .collect { chunk ->
                        emitted = true
                        emit(chunk)
                    }
                break
            } catch (e: OpenAiClientException) {
                if (e.statusCode == 401 && route.minted && !emitted && !retried) {
                    evictCachedToken(apiKey)
                    retried = true
                    continue
                }
                throw e
            }
        }
    }.flowOn(Dispatchers.IO)

    // ---------------------------------------------------------------
    // Route resolution — asal get_vertex_config
    // ---------------------------------------------------------------

    private data class VertexRoute(
        val baseUrl: String,
        val token: String?,
        /** Token mint hua hai (SA/refresh) — 401 par dobara mint ho sakta hai। */
        val minted: Boolean
    )

    private suspend fun resolveRoute(
        baseUrl: String?,
        apiKey: String?,
        regionOverride: String?,
        projectOverride: String?
    ): VertexRoute {
        val key = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val serviceAccount = key?.let { parseServiceAccount(it) }
        val authorizedUser = if (serviceAccount == null) {
            key?.let { parseAuthorizedUser(it) }
        } else {
            null
        }
        val (urlProject, urlRegion) = VertexRoutes.parseProjectRegion(baseUrl)
        val region = regionOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: urlRegion
            ?: VertexRoutes.DEFAULT_REGION
        val project = projectOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: serviceAccount?.projectId
            ?: urlProject
        val resolvedBase = when {
            VertexRoutes.isVertexOpenAiBaseUrl(baseUrl) -> (baseUrl ?: "").trim().trimEnd('/')
            project != null -> VertexRoutes.buildVertexBaseUrl(project, region)
            else -> throw OpenAiClientException(
                401,
                "vertex: project id nahi mila — Settings me Vertex project rakho, " +
                    "poora Vertex base URL do, ya service-account JSON wali key do"
            )
        }
        val token: String?
        val minted: Boolean
        when {
            serviceAccount != null && key != null -> {
                token = accessToken(key, serviceAccount)
                minted = true
            }
            authorizedUser != null && key != null -> {
                token = refreshedAccessToken(key, authorizedUser)
                minted = true
            }
            else -> {
                // Ready access token (ya khaali) — jaisa hai waisa।
                token = key
                minted = false
            }
        }
        return VertexRoute(resolvedBase, token, minted)
    }

    // ---------------------------------------------------------------
    // Token minting — asal google-auth ke dono grant
    // ---------------------------------------------------------------

    /** Service-account JWT grant se access token (cache ke saath)। */
    private suspend fun accessToken(rawCredential: String, account: VertexServiceAccount): String {
        val fingerprint = fingerprint(rawCredential)
        val now = System.currentTimeMillis()
        val cached = tokenCache[fingerprint]
        if (cached != null && cached.expiresAtMs - now >= REFRESH_WINDOW_MS) {
            return cached.token
        }
        val jwt = buildServiceAccountJwt(account, now / 1000)
        val form = FormBody.Builder()
            .add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
            .add("assertion", jwt)
            .build()
        val (token, expiresInSeconds) = exchangeToken(account.tokenUri, form)
        tokenCache[fingerprint] =
            CachedToken(token, System.currentTimeMillis() + expiresInSeconds * 1000)
        return token
    }

    /** ADC user refresh grant se access token (cache ke saath)। */
    private suspend fun refreshedAccessToken(
        rawCredential: String,
        user: VertexAuthorizedUser
    ): String {
        val fingerprint = fingerprint(rawCredential)
        val now = System.currentTimeMillis()
        val cached = tokenCache[fingerprint]
        if (cached != null && cached.expiresAtMs - now >= REFRESH_WINDOW_MS) {
            return cached.token
        }
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", user.clientId)
            .add("client_secret", user.clientSecret)
            .add("refresh_token", user.refreshToken)
            .build()
        val (token, expiresInSeconds) = exchangeToken(VertexRoutes.DEFAULT_TOKEN_URI, form)
        tokenCache[fingerprint] =
            CachedToken(token, System.currentTimeMillis() + expiresInSeconds * 1000)
        return token
    }

    /** Token endpoint par grant bhej kar (access_token, expires_in) lao। */
    private suspend fun exchangeToken(tokenUri: String, form: FormBody): Pair<String, Long> =
        withContext(Dispatchers.IO) {
            val httpRequest = Request.Builder()
                .url(tokenUri)
                .post(form)
                .build()
            okHttp.newCall(httpRequest).execute().use { response ->
                val raw = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    throw OpenAiClientException(
                        response.code,
                        "vertex token mint failed: HTTP ${response.code} — " +
                            raw.take(ERROR_BODY_PREVIEW_CHARS)
                    )
                }
                val root = try {
                    json.parseToJsonElement(raw) as? JsonObject
                } catch (e: Exception) {
                    null
                } ?: throw OpenAiClientException(
                    502, "vertex token mint: jawab JSON nahi hai — ${raw.take(ERROR_BODY_PREVIEW_CHARS)}"
                )
                val token = root.stringField("access_token")?.takeIf { it.isNotBlank() }
                    ?: throw OpenAiClientException(502, "vertex token mint: access_token nahi mila")
                val expiresIn = (root.intField("expires_in") ?: DEFAULT_EXPIRES_IN_SECONDS).toLong()
                Pair(token, expiresIn)
            }
        }

    /** RS256 JWT (asal service_account ka signed assertion)। */
    private fun buildServiceAccountJwt(account: VertexServiceAccount, nowSeconds: Long): String {
        val headerJson = """{"alg":"RS256","typ":"JWT"}"""
        val claimsJson = json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("iss", account.clientEmail)
                put("scope", VertexRoutes.CLOUD_PLATFORM_SCOPE)
                put("aud", account.tokenUri)
                put("iat", nowSeconds)
                put("exp", nowSeconds + JWT_LIFETIME_SECONDS)
            }
        )
        val signingInput = "${base64Url(headerJson.toByteArray(Charsets.UTF_8))}." +
            base64Url(claimsJson.toByteArray(Charsets.UTF_8))
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(rsaPrivateKey(account.privateKeyPem))
        signer.update(signingInput.toByteArray(Charsets.UTF_8))
        return "$signingInput.${base64Url(signer.sign())}"
    }

    /** PEM (PKCS#8) → RSA private key। */
    private fun rsaPrivateKey(pem: String): PrivateKey {
        val cleaned = pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace(Regex("\\s"), "")
        val der = Base64.getDecoder().decode(cleaned)
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    // ---------------------------------------------------------------
    // Credential parsing
    // ---------------------------------------------------------------

    private fun parseServiceAccount(raw: String): VertexServiceAccount? {
        val obj = parseCredentialJson(raw) ?: return null
        if (obj.stringField("type") != "service_account") return null
        val email = obj.stringField("client_email")?.takeIf { it.isNotBlank() } ?: return null
        val key = obj.stringField("private_key")?.takeIf { it.isNotBlank() } ?: return null
        return VertexServiceAccount(
            clientEmail = email,
            privateKeyPem = key,
            projectId = obj.stringField("project_id")?.takeIf { it.isNotBlank() },
            tokenUri = obj.stringField("token_uri")?.takeIf { it.isNotBlank() }
                ?: VertexRoutes.DEFAULT_TOKEN_URI
        )
    }

    private fun parseAuthorizedUser(raw: String): VertexAuthorizedUser? {
        val obj = parseCredentialJson(raw) ?: return null
        if (obj.stringField("type") != "authorized_user") return null
        val clientId = obj.stringField("client_id")?.takeIf { it.isNotBlank() } ?: return null
        val clientSecret = obj.stringField("client_secret")?.takeIf { it.isNotBlank() } ?: return null
        val refreshToken = obj.stringField("refresh_token")?.takeIf { it.isNotBlank() } ?: return null
        return VertexAuthorizedUser(clientId, clientSecret, refreshToken)
    }

    private fun parseCredentialJson(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            json.parseToJsonElement(trimmed) as? JsonObject
        } catch (e: Exception) {
            null
        }
    }

    private fun evictCachedToken(apiKey: String?) {
        val key = apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: return
        tokenCache.remove(fingerprint(key))
    }

    /** Credential content ka fingerprint (asal `_sa_snapshot` ki content-hash soch) — value kabhi log/store nahi hoti। */
    private fun fingerprint(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in digest) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.intField(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val ERROR_BODY_PREVIEW_CHARS = 300

        /** Token expiry se itna pehle refresh (asal `_needs_refresh` ka 300s) — milliseconds me। */
        private const val REFRESH_WINDOW_MS = 300_000L
        private const val JWT_LIFETIME_SECONDS = 3600L
        private const val DEFAULT_EXPIRES_IN_SECONDS = 3600

        /** Token mint sirf chhota network call hai — 30s ka client kaafi hai। */
        fun defaultVertexHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(30, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
