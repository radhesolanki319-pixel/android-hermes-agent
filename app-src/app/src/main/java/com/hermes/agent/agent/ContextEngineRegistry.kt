package com.hermes.agent.agent

/**
 * Context engine discovery/registry — asal `plugins/context_engine/__init__.py`.
 *
 * Asal me engines `plugins/context_engine/<name>/` (bundled) ya
 * `$HERMES_HOME/plugins/<name>/` (user) me Python modules hote hain;
 * bundled naam ki takkar me jeetta hai; `context.engine` config active
 * engine chunta hai (default `"compressor"` = built-in ContextCompressor,
 * plugin system se NAHI aata). Android par Python modules nahi chalte,
 * isliye Android roop Kotlin factories ki registry hai: bundled factories
 * (app ke saath) + user-registered factories (host `registerUserEngine`
 * se jodta hai — jaise user-installed engine).
 *
 * Host selection — asal `agent/agent_init.py::_select_context_engine`:
 * `"compressor"` → built-in (plugin activate nahi hota); warna registry
 * se load → na mile toh general plugin candidate (naam match) ko
 * clone karo → copy fail ho toh built-in par wapas (bina "not found"
 * warning ke); warna "not found — falling back to built-in compressor".
 */
class ContextEngineRegistry(
    private val bundled: Map<String, ContextEngineFactory> = emptyMap(),
    private val userFactories: Map<String, ContextEngineFactory> = emptyMap(),
) {
    companion object {
        const val DEFAULT_ENGINE_NAME = "compressor"
    }

    /** `[(name, description, is_available)]` — bundled pehle, phir user (bundled jeetta hai). */
    fun discover(): List<ContextEngineInfo> {
        val out = mutableListOf<ContextEngineInfo>()
        val seen = mutableSetOf<String>()
        for (name in bundled.keys.sorted()) {
            seen += name
            out += info(name, bundled.getValue(name))
        }
        for (name in userFactories.keys.sorted()) {
            if (name !in seen) {
                seen += name
                out += info(name, userFactories.getValue(name))
            }
        }
        return out
    }

    /** Engine kaha se milega: `"bundled"`, `"user"`, ya null (nahi mila). */
    fun find(name: String): String? = when {
        name in bundled -> "bundled"
        name in userFactories -> "user"
        else -> null
    }

    /** Naam se engine load karo; na mile ya load fail ho toh null. */
    fun load(name: String): ContextEngine? {
        val factory = bundled[name] ?: userFactories[name] ?: return null
        return try {
            factory.create()
        } catch (e: Exception) {
            null
        }
    }

    /** Host selection — asal `_select_context_engine` jaisi. */
    fun selectEngine(
        name: String,
        compressorFactory: () -> ContextEngine,
        pluginCandidate: ContextEngine? = null,
    ): EngineSelection {
        if (name == DEFAULT_ENGINE_NAME) return EngineSelection(compressorFactory(), "builtin")
        val selected = load(name)
        if (selected != null) return EngineSelection(selected, "plugin")
        if (pluginCandidate != null && pluginCandidate.name == name) {
            // Plugin system ek shared instance rakhta hai; har agent ko apni
            // milti hai (clone_for_agent — deepcopy jaisa).
            try {
                return EngineSelection(pluginCandidate.cloneForAgent(), "plugin-clone")
            } catch (e: Exception) {
                return EngineSelection(compressorFactory(), "fallback-copy-failed")
            }
        }
        return EngineSelection(compressorFactory(), "fallback-not-found")
    }

    private fun info(name: String, factory: ContextEngineFactory): ContextEngineInfo {
        // Probe: load karke dekho (asal `probe_availability` jaisa — load
        // ho jaye toh available; ContextEngine ka `is_available()` nahi hota).
        val available = try {
            factory.create()
            true
        } catch (e: Exception) {
            false
        }
        return ContextEngineInfo(name, factory.description, available)
    }
}

/** Ek engine ki factory + description (asal `plugin.yaml` ka `description`). */
data class ContextEngineFactory(
    val description: String,
    val create: () -> ContextEngine,
)

data class ContextEngineInfo(
    val name: String,
    val description: String,
    val isAvailable: Boolean,
)

/** Selection ka natija + source: builtin / plugin / plugin-clone / fallback-*. */
data class EngineSelection(
    val engine: ContextEngine,
    val source: String,
)
