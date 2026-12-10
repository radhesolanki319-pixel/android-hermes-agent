package com.hermes.agent.plugins

import com.hermes.agent.config.HermesConfig
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * Video-gen providers ki Android bindings — production `ImageGenSecrets` /
 * `ImageGenConfig` implementations (`video_gen.*` section).
 *
 * - Secrets: wahi `KeystoreImageGenSecrets` (image-gen wala) — slots
 *   `fal` / `xai` (+ `xai-oauth` OAuth) / `deepinfra` / `openrouter`;
 *   video-gen ke liye alag secret abstraction nahi (asal me bhi
 *   `ImageGenSecrets` hi istemal hota hai).
 * - Config: `HermesConfig` (`video_gen.*` — asal `config.yaml` ka wahi
 *   section) ya `ProviderConfigStore.getConfigValue` (tool ke paas
 *   sirf wahi hai — `HermesApp.kt` chhede bina registry ban sake).
 * - Koi provider/model default code me set NAHI hai (standing rule):
 *   `video_gen.provider` / `video_gen.model` set ho toh wahi, warna
 *   provider apna default model istemal kare ya saaf galti de.
 */

/** `HermesConfig` se `video_gen.*` padhna — asal `load_video_gen_config`. */
class HermesConfigVideoGenConfig(
    private val hermesConfig: HermesConfig
) : ImageGenConfig {
    override fun section(sub: String?): Map<String, Any?> {
        val top = hermesConfig.get("video_gen")?.jsonObject ?: return emptyMap()
        if (sub == null) return top.entries.associate { it.key to jsonToAny(it.value) }
        val section = top[sub]?.jsonObject ?: return emptyMap()
        return section.entries.associate { it.key to jsonToAny(it.value) }
    }
}

/**
 * `ProviderConfigStore` se `video_gen.*` padhna — `VideoGenerateTool`
 * ke liye (uske paas `HermesConfig` nahi, sirf `ProviderConfigStore`
 * hai; `getConfigValue` usi config tree ko padhta hai).
 */
class ProviderConfigStoreVideoGenConfig(
    private val providerConfigStore: ProviderConfigStore
) : ImageGenConfig {
    override fun section(sub: String?): Map<String, Any?> {
        val key = if (sub == null) "video_gen" else "video_gen.$sub"
        val obj = try {
            providerConfigStore.getConfigValue(key)?.jsonObject
        } catch (e: Exception) {
            null
        } ?: return emptyMap()
        return obj.entries.associate { it.key to jsonToAny(it.value) }
    }
}

/** Chaaro video-gen providers ek registry me — asal `register(ctx)` calls ka roop. */
fun buildVideoGenRegistry(
    secrets: ImageGenSecrets,
    config: ImageGenConfig,
    http: VideoGenHttp,
    store: VideoGenStore
): VideoGenRegistry {
    return VideoGenRegistry(
        listOf(
            FalVideoGenProvider(secrets, config, http, store),
            XaiVideoGenProvider(secrets, config, http, store),
            DeepInfraVideoGenProvider(secrets, config, http, store),
            OpenRouterVideoGenProvider(secrets, config, http, store)
        )
    )
}

/**
 * Tool ke liye taiyaar registry — `ProviderKeyStore` +
 * `ProviderConfigStore` + `fileToolsRoot` se (wahi deps jo
 * `VideoGenerateTool` ke paas pehle se hain).
 */
fun buildVideoGenRegistryForTool(
    providerKeyStore: ProviderKeyStore,
    providerConfigStore: ProviderConfigStore,
    fileToolsRoot: File,
    http: VideoGenHttp = OkHttpVideoGenHttp()
): VideoGenRegistry {
    val secrets = KeystoreImageGenSecrets(providerKeyStore)
    val config = ProviderConfigStoreVideoGenConfig(providerConfigStore)
    val store = FileVideoGenStore(fileToolsRoot)
    return buildVideoGenRegistry(secrets, config, http, store)
}

/** `video_gen` section ke liye `JsonObject` → map helper (bindings me istemal). */
internal fun videoGenSectionToMap(obj: JsonObject): Map<String, Any?> =
    obj.entries.associate { it.key to jsonToAny(it.value) }
