package com.hermes.agent.plugins

import com.hermes.agent.config.HermesConfig
import com.hermes.agent.providers.CodexOAuth
import com.hermes.agent.providers.ProviderKeyStore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient

/**
 * Image-gen providers ki Android bindings — production `ImageGenSecrets` /
 * `ImageGenConfig` implementations.
 *
 * - Secrets: `ProviderKeyStore` ke encrypted slots (openai/xai/deepinfra/
 *   openrouter/fal/krea/meta-ai) + Codex OAuth token `CodexOAuth` se
 *   (refresh samet — `resolveRuntimeCredentials`).
 * - Config: `HermesConfig` (`image_gen.*` — asal `config.yaml` ka wahi section).
 * - xAI OAuth: chat ke liye `xai-oauth` slot me token ho toh wahi istemal
 *   hota hai (asal `resolve_xai_http_credentials` ka pehla rasta);
 *   warna `xai` slot ki key.
 */
class KeystoreImageGenSecrets(
    private val keyStore: ProviderKeyStore,
    private val codexOAuth: CodexOAuth? = null,
    private val http: OkHttpClient? = null
) : ImageGenSecrets {
    override fun getKey(slot: String): String? = try {
        keyStore.getApiKey(slot)
    } catch (e: Exception) {
        null
    }

    override fun getCodexCredential(): Pair<String, String>? {
        val oauth = codexOAuth ?: return keyStore.getApiKey("openai-codex")
            ?.takeIf { it.isNotBlank() }
            ?.let { it to CodexOAuth.DEFAULT_BASE_URL }
        return try {
            // Suspend call nahi — yaha sirf stored token padhte hain; refresh
            // `CodexOAuth.resolveRuntimeCredentials` se tool call se pehle hota hai.
            // Stored token expire ho toh provider 401 dega aur tool saaf galti batayega.
            val tokens = oauth.readTokens() ?: return null
            tokens.accessToken to CodexOAuth.DEFAULT_BASE_URL
        } catch (e: Exception) {
            null
        }
    }

    override fun getXaiOAuthToken(): String? = try {
        keyStore.getOAuthTokens("xai-oauth")?.accessToken
            ?: keyStore.getApiKey("xai-oauth")
    } catch (e: Exception) {
        null
    }
}

/** `HermesConfig` se `image_gen.*` padhna — asal `load_image_gen_config`. */
class HermesConfigImageGenConfig(
    private val hermesConfig: HermesConfig
) : ImageGenConfig {
    override fun section(sub: String?): Map<String, Any?> {
        val top = hermesConfig.get("image_gen")?.jsonObject ?: return emptyMap()
        if (sub == null) return top.entries.associate { it.key to jsonToAny(it.value) }
        val section = top[sub]?.jsonObject ?: return emptyMap()
        return section.entries.associate { it.key to jsonToAny(it.value) }
    }
}

/** Saare 8 providers (+ Nous) ek registry me — asal `register(ctx)` calls ka roop. */
fun buildImageGenRegistry(
    secrets: ImageGenSecrets,
    config: ImageGenConfig,
    http: ImageGenHttp,
    store: ImageGenImageStore,
    filesRoot: java.io.File,
    chatBaseUrls: Map<String, String> = emptyMap()
): ImageGenRegistry {
    val providers = mutableListOf<ImageGenProvider>()
    providers.add(
        OpenAiImageGenProvider(
            secrets, config, http, store, filesRoot,
            chatBaseUrl = chatBaseUrls["openai"]
        )
    )
    providers.add(
        OpenAiCodexImageGenProvider(secrets, config, http, store, filesRoot)
    )
    providers.add(
        XaiImageGenProvider(secrets, config, http, store, filesRoot)
    )
    providers.add(
        FalImageGenProvider(secrets, config, http, store)
    )
    providers.add(
        KreaImageGenProvider(secrets, config, http, store, filesRoot)
    )
    providers.add(
        DeepInfraImageGenProvider(secrets, config, http, store)
    )
    providers.add(
        MetaAiImageGenProvider(secrets, config, http, store)
    )
    providers.addAll(
        buildOpenRouterImageProviders(
            secrets, config, http, store, filesRoot, chatBaseUrls = chatBaseUrls
        )
    )
    return ImageGenRegistry(providers)
}
