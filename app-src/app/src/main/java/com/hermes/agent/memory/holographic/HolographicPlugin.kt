package com.hermes.agent.memory.holographic

import com.hermes.agent.plugins.HermesPlugin
import com.hermes.agent.plugins.PluginContext
import com.hermes.agent.plugins.PluginManifest

/**
 * Holographic memory plugin — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/holographic/` ka plugin
 * (plugin.yaml: naam "holographic", version "0.1.0") aur uska
 * `register(ctx)` jo `ctx.register_memory_provider(...)`
 * chalata hai. Android par wahi roop: yeh [HermesPlugin]
 * PluginRegistry me darj hota hai; load par iska register(ctx)
 * [HolographicMemoryProvider] ko MemoryProviderRegistry me
 * daalta hai, aur `memory.provider = holographic` chune par
 * MemoryManager use sakriya karta hai (asal activation niyam).
 *
 * Config: asal `_load_plugin_config()` config.yaml ke
 * `plugins.hermes-memory-store` hisse ko padhta hai — Android
 * par [configLoader] wahi values ProviderConfigStore se deta
 * hai (HermesApp wiring); [configSaver] provider ke
 * saveConfig ki likhai wahi pahunchata hai.
 */
class HolographicMemoryPlugin(
    private val configLoader: () -> Map<String, String>,
    private val configSaver: (Map<String, String>) -> Unit
) : HermesPlugin {

    override val manifest: PluginManifest = PluginManifest(
        name = "holographic",
        version = "0.1.0",
        description = "Holographic memory — local SQLite fact store with FTS5 search, " +
            "trust scoring, and HRR-based compositional retrieval.",
        providesTools = listOf(
            HolographicSchemas.FACT_STORE_NAME,
            HolographicSchemas.FACT_FEEDBACK_NAME
        ),
        providesMemoryProviders = listOf("holographic"),
        kind = "memory-provider",
        key = "memory/holographic"
    )

    /** Asal register(ctx): provider banao aur memory registry me darj karo. */
    override fun register(ctx: PluginContext) {
        ctx.registerMemoryProvider(
            HolographicMemoryProvider(
                config = configLoader(),
                configSaver = configSaver
            )
        )
    }
}
