package com.hermes.agent.memory

/**
 * Memory providers ka registry + resolution — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/__init__.py` ka discovery hissa
 * (`load_memory_provider` — naam se provider dhoondhna) +
 * `agent/agent_init.py` ka activation kram:
 * 1. Config ka `memory.provider` naam padho.
 * 2. Naam core sentinel ho ([isCoreMemoryProvider]) toh bahari
 *    provider NAHI — sirf built-in store.
 * 3. Naam wala provider darj ho aur [MemoryProvider.isAvailable]
 *    true de, tabhi woh sakriya hota hai; na mile ya uplabdh na
 *    ho toh chup-chaap built-in only (asal bhi warning dekar
 *    built-in par rehta hai).
 *
 * Android par discovery compile-time hai (Python import yaha
 * chal hi nahi sakta — PluginRegistry wala hi niyam): bahari
 * provider app ke plugin raaste se darj hota hai —
 * `HermesPlugin.register(ctx)` ke andar
 * `ctx.registerMemoryProvider(provider)` — ya app seedha
 * [register] kare. Darj hona hi yaha ki allow-list hai.
 *
 * Ek samay par sirf EK bahari provider (asal niyam bhi yahi
 * hai — manager dusre bahari ko mana karta hai); resolution
 * config ke naam se hota hai, isliye registry me kai darj
 * hokar bhi sakriya wahi hoga jo chuna gaya hai.
 */
class MemoryProviderRegistry {

    private val providers = LinkedHashMap<String, MemoryProvider>()

    /** Provider darj karo (naam chhota/case-insensitive key hai). */
    @Synchronized
    fun register(provider: MemoryProvider) {
        providers[provider.name.trim().lowercase()] = provider
    }

    /** Saare darj providers, darj kram me. */
    @Synchronized
    fun registered(): List<MemoryProvider> = providers.values.toList()

    /** Naam se darj provider dhundho (na mile toh null). */
    @Synchronized
    fun find(name: String?): MemoryProvider? {
        val key = name?.trim()?.lowercase() ?: return null
        if (key.isEmpty()) return null
        return providers[key]
    }

    /**
     * Config ke chune naam se sakriya bahari provider nikalo.
     * Core sentinel / khaali naam / na-darj / "builtin" /
     * isAvailable() false — in sab par null (matlab: built-in
     * only, aaj wala vyavhaar). isAvailable ki gadbad bhi
     * null hi deti hai — resolution kabhi fail nahi karta.
     */
    fun resolveExternal(selectedName: String?): MemoryProvider? {
        if (isCoreMemoryProvider(selectedName)) return null
        val provider = find(selectedName) ?: return null
        if (provider.name.trim().lowercase() == "builtin") return null
        val available = try {
            provider.isAvailable()
        } catch (e: Exception) {
            false
        }
        return if (available) provider else null
    }
}
