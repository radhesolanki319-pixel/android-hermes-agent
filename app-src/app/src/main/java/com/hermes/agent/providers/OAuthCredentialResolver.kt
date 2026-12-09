package com.hermes.agent.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient

/**
 * §5 OAuth credential resolver — chaaro OAuth providers
 * (openai-codex, xai-oauth, qwen-oauth, copilot) ka ek saajha
 * darwaza.
 *
 * Kaam: turn se pehle, chuna hua provider OAuth wala ho toh uska
 * taaza access token nikaal kar [ProviderKeyStore] ke aam key slot
 * me mirror karna — taaki ModelSelection / CredentialPool /
 * HermesApiServer ka maujooda raasta bilkul bina badle OAuth
 * providers se chal sake (asal Hermes bhi har provider ka
 * `resolve_*_runtime_credentials` turn se pehle chalata hai).
 *
 * Niyam:
 *  - Koi default provider/model KABHI nahi — candidate sirf
 *    request → session metadata → user ke saved selection se
 *    aata hai, aur woh bhi sirf OAuth id ho tabhi kuch hota hai.
 *  - Mirror sirf USABLE token ka hota hai: Codex/xAI/Qwen ke liye
 *    access token, Copilot ke liye exchanged JWT (warna raw) —
 *    Copilot ka raw GitHub token aam slot me KABHI nahi jata,
 *    sirf OAuth bundle me rehta hai.
 *  - Galti par [OAuthException]; caller (HermesAgent) fail-open
 *    rakhta hai — OAuth ki gadbad turn nahi rokti.
 */
class OAuthCredentialResolver(
    private val keyStore: ProviderKeyStore,
    private val configStore: ProviderConfigStore,
    http: OkHttpClient = localProbeHttpClient
) {
    val codex = CodexOAuth(keyStore, http)
    val xai = XaiOAuth(keyStore, http) { configStore.getBaseUrlOverride(XaiOAuth.PROVIDER_ID) }
    val qwen = QwenOAuth(keyStore, http) { configStore.getBaseUrlOverride(QwenOAuth.PROVIDER_ID) }
    val copilot = CopilotAuth(keyStore, http)

    companion object {
        val OAUTH_PROVIDER_IDS: Set<String> = setOf(
            CodexOAuth.PROVIDER_ID,
            XaiOAuth.PROVIDER_ID,
            QwenOAuth.PROVIDER_ID,
            CopilotAuth.PROVIDER_ID
        )
    }

    fun isOAuthProvider(providerId: String?): Boolean {
        val id = providerId?.trim()?.lowercase() ?: return false
        return id in OAUTH_PROVIDER_IDS
    }

    private fun sessionProviderField(sessionMetadataJson: String?): String? {
        if (sessionMetadataJson.isNullOrBlank()) return null
        val obj = try {
            OAuthJsonSupport.instance.parseToJsonElement(sessionMetadataJson) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        return (obj["provider"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Turn se pehle wala hook — candidate provider OAuth wala ho
     * toh [ensureFreshCredentials] chalao. Candidate na mile ya
     * OAuth na ho toh kuch nahi hota.
     */
    suspend fun ensureFreshForTurn(requestProviderId: String?, sessionMetadataJson: String?) {
        val candidate = requestProviderId?.takeIf { it.isNotBlank() }
            ?: sessionProviderField(sessionMetadataJson)
            ?: configStore.getSelectedProviderId()
        val id = candidate?.trim()?.lowercase() ?: return
        if (id in OAUTH_PROVIDER_IDS) {
            ensureFreshCredentials(id)
        }
    }

    /**
     * Ek OAuth provider ka taaza usable token mirror karo.
     * Safal = true. Login hi na ho / refresh fail ho toh false
     * ([OAuthException] andar sama jata hai — status jaanch ke
     * liye [authStatus] hai).
     */
    suspend fun ensureFreshCredentials(providerId: String): Boolean {
        val id = providerId.trim().lowercase()
        return try {
            when (id) {
                CodexOAuth.PROVIDER_ID -> {
                    codex.resolveRuntimeCredentials()
                    true
                }
                XaiOAuth.PROVIDER_ID -> {
                    xai.resolveRuntimeCredentials()
                    true
                }
                QwenOAuth.PROVIDER_ID -> {
                    qwen.resolveRuntimeCredentials()
                    true
                }
                CopilotAuth.PROVIDER_ID -> copilot.resolveApiToken() != null
                else -> false
            }
        } catch (e: OAuthException) {
            false
        }
    }

    /** Sirf padhne wali status — koi network nahi, koi store badlav nahi. */
    fun authStatus(providerId: String): OAuthAuthStatus {
        val id = providerId.trim().lowercase()
        return when (id) {
            CodexOAuth.PROVIDER_ID -> {
                val tokens = codex.readTokens()
                OAuthAuthStatus(
                    loggedIn = tokens != null && tokens.accessToken.isNotBlank(),
                    provider = id,
                    authMode = tokens?.authMode,
                    lastRefresh = tokens?.lastRefresh,
                    expiresAtMs = tokens?.let {
                        it.expiresAtMs ?: OAuthJwt.expirySeconds(it.accessToken)?.let { exp -> exp * 1000L }
                    }
                )
            }
            XaiOAuth.PROVIDER_ID -> {
                val tokens = xai.readTokens()
                OAuthAuthStatus(
                    loggedIn = tokens != null && tokens.accessToken.isNotBlank(),
                    provider = id,
                    authMode = tokens?.authMode,
                    lastRefresh = tokens?.lastRefresh,
                    expiresAtMs = tokens?.let {
                        it.expiresAtMs ?: OAuthJwt.expirySeconds(it.accessToken)?.let { exp -> exp * 1000L }
                    }
                )
            }
            QwenOAuth.PROVIDER_ID -> {
                val tokens = qwen.readTokens()
                OAuthAuthStatus(
                    loggedIn = tokens != null && tokens.accessToken.isNotBlank(),
                    provider = id,
                    authMode = tokens?.authMode,
                    lastRefresh = tokens?.lastRefresh,
                    expiresAtMs = tokens?.expiresAtMs
                )
            }
            CopilotAuth.PROVIDER_ID -> {
                val record = keyStore.getOAuthTokens(id)
                OAuthAuthStatus(
                    loggedIn = copilot.peekRawToken() != null,
                    provider = id,
                    authMode = record?.authMode,
                    lastRefresh = record?.lastRefresh,
                    expiresAtMs = record?.extras?.get(CopilotAuth.EXTRA_JWT_EXPIRES_AT)
                        ?.toLongOrNull()?.let { it * 1000L }
                )
            }
            else -> OAuthAuthStatus(loggedIn = false, provider = id)
        }
    }

    /**
     * Logout — OAuth bundle + mirrored key dono saaf. (User ke
     * pool slots alag se rakhe hue keys hain; woh is se nahi
     * mitte — asal pool bhi alag hisaab rakhta hai.)
     */
    fun logout(providerId: String) {
        val id = providerId.trim().lowercase()
        if (id !in OAUTH_PROVIDER_IDS) return
        keyStore.clearOAuthTokens(id)
        keyStore.clearApiKey(id)
    }
}

/** Ek OAuth provider ki login status (bina kisi secret ke). */
data class OAuthAuthStatus(
    val loggedIn: Boolean,
    val provider: String,
    val authMode: String? = null,
    val lastRefresh: String? = null,
    val expiresAtMs: Long? = null
)
