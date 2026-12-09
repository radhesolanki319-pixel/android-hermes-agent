package com.hermes.agent.memory.byterover

import com.hermes.agent.plugins.HermesPlugin
import com.hermes.agent.plugins.PluginContext
import com.hermes.agent.plugins.PluginManifest
import java.io.File

/**
 * ByteRover memory plugin — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/byterover/` ka plugin
 * (plugin.yaml: naam "byterover", version "1.0.0") aur uska
 * `register(ctx)` jo `ctx.register_memory_provider(...)`
 * chalata hai. Android par wahi roop: yeh [HermesPlugin]
 * PluginRegistry me darj hota hai; load par iska register(ctx)
 * [ByteRoverMemoryProvider] ko MemoryProviderRegistry me
 * daalta hai, aur `memory.provider = byterover` chune par
 * MemoryManager use sakriya karta hai (asal activation
 * niyam — aur asal ki tarah uplabdhata `brv` CLI ke milne
 * par hai, isliye binary na ho toh provider chup-chaap
 * inactive rehta hai).
 *
 * Config: asal `_load_plugin_config()` config.yaml ke
 * `memory.byterover` hisse ko padhta hai — Android par
 * [configLoader] wahi values ProviderConfigStore se deta hai
 * (HermesApp wiring). Cloud sync ki chaabi config me nahi
 * rehti: [apiKeyLoader]/[apiKeySaver] use ProviderKeyStore
 * ke Keystore-encrypted hisse se jodte hain (asal secret
 * scope / `BRV_API_KEY` env ka roop). [homeDir] brv binary
 * ki jaani-hui jaghon ke liye hai (asal `~` ka Android roop:
 * app ka filesDir).
 */
class ByteRoverPlugin(
    private val configLoader: () -> Map<String, String>,
    private val configSaver: (Map<String, String>) -> Unit,
    private val apiKeyLoader: () -> String?,
    private val apiKeySaver: (String?) -> Unit,
    private val homeDir: File? = null
) : HermesPlugin {

    override val manifest: PluginManifest = PluginManifest(
        name = "byterover",
        version = "1.0.0",
        description = "ByteRover — persistent knowledge tree with tiered retrieval via the brv CLI.",
        providesTools = listOf(
            ByteRoverSchemas.QUERY_NAME,
            ByteRoverSchemas.CURATE_NAME,
            ByteRoverSchemas.STATUS_NAME
        ),
        providesMemoryProviders = listOf("byterover"),
        kind = "memory-provider",
        key = "memory/byterover"
    )

    /** Asal register(ctx): provider banao aur memory registry me darj karo. */
    override fun register(ctx: PluginContext) {
        ctx.registerMemoryProvider(
            ByteRoverMemoryProvider(
                config = configLoader(),
                apiKeyLoader = apiKeyLoader,
                apiKeySaver = apiKeySaver,
                configSaver = configSaver,
                homeDir = homeDir
            )
        )
    }
}
