package com.hermes.agent.memory.retaindb

import com.hermes.agent.plugins.HermesPlugin
import com.hermes.agent.plugins.PluginContext
import com.hermes.agent.plugins.PluginManifest

/**
 * RetainDB memory plugin — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/retaindb/` ka plugin
 * (plugin.yaml: naam "retaindb", version "1.0.0",
 * requires_env: RETAINDB_API_KEY) aur uska
 * `register(ctx)` jo `ctx.register_memory_provider(...)`
 * chalata hai. Android par wahi roop: yeh [HermesPlugin]
 * PluginRegistry me darj hota hai; load par iska
 * register(ctx) [RetainDbMemoryProvider] ko
 * MemoryProviderRegistry me daalta hai, aur
 * `memory.provider = retaindb` chune par MemoryManager
 * use sakriya karta hai (asal activation niyam —
 * uplabdhata asal ki tarah sirf API key ke hone par hai,
 * isliye key na ho toh provider chup-chaap inactive
 * rehta hai aur built-in store chalta rehta hai).
 *
 * Config: asal gair-secret hisse (base_url/project)
 * config.yaml ke `memory.retaindb` block se padhta hai —
 * Android par [configLoader]/[configSaver] wahi values
 * ProviderConfigStore se dete/likhte hain (HermesApp
 * wiring). API key config me NAHI rehti: [apiKeyLoader]/
 * [apiKeySaver] use ProviderKeyStore ke
 * Keystore-encrypted hisse se jodte hain (asal scoped
 * secret `RETAINDB_API_KEY` ka roop — user ki rakhi hui,
 * kabhi hardcoded nahi). [soulTextLoader] SOUL seed ke
 * liye hai: asal SOUL.md file hermes home me padhta hai;
 * Android par SOUL text PersonaManager me rehta hai,
 * isliye file na mile toh yeh loader wahi deta hai.
 */
class RetainDbPlugin(
    private val configLoader: () -> Map<String, String>,
    private val configSaver: (Map<String, String>) -> Unit,
    private val apiKeyLoader: () -> String?,
    private val apiKeySaver: (String?) -> Unit,
    private val soulTextLoader: () -> String? = { null }
) : HermesPlugin {

    override val manifest: PluginManifest = PluginManifest(
        name = "retaindb",
        version = "1.0.0",
        description = "RetainDB — cloud memory API with hybrid search and 7 memory types.",
        providesTools = RetainDbSchemas.ALL_TOOL_NAMES,
        providesMemoryProviders = listOf("retaindb"),
        kind = "memory-provider",
        key = "memory/retaindb"
    )

    /** Asal register(ctx): provider banao aur memory registry me darj karo. */
    override fun register(ctx: PluginContext) {
        ctx.registerMemoryProvider(
            RetainDbMemoryProvider(
                config = configLoader(),
                apiKeyLoader = apiKeyLoader,
                apiKeySaver = apiKeySaver,
                configSaver = configSaver,
                soulTextLoader = soulTextLoader
            )
        )
    }
}
