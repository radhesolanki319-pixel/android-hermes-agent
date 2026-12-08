package com.hermes.agent.plugins

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `plugins_list` tool — PARITY_LIST §12 (🚫 #14 ka Android roop).
 *
 * Asal roop: `hermes plugins list` — PluginManager ke ledger ki
 * soochi: kaunse plugins hain, kis kism ke, chalu hain ya nahi,
 * kya-kya dete hain. Native me wohi kaam [PluginRegistry] se hota
 * hai (Python import wala loader yaha hai hi nahi — plugins
 * compile-time Kotlin hisse hain, dekho PluginRegistry ki doc).
 *
 * `skills_list` ki tarah Tier-1 soochi hai: sirf manifest ka bayan;
 * plugin ka asal kaam uske apne tools se chalta hai.
 */
class PluginsListTool(private val pluginRegistry: PluginRegistry) : ToolHandler {

    override val name: String = "plugins_list"

    override val toolsets: Set<String> = setOf(Toolsets.PLUGINS)

    override val description: String =
        "List registered plugins (name, kind, enabled/loaded state, what they provide). " +
            "Optional kind filter: standalone, backend, exclusive, platform, model-provider."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "kind": {
              "type": "string",
              "description": "Optional kind filter (e.g. backend, model-provider)"
            }
          },
          "required": []
        }
    """.trimIndent()

    /** Registry app ke andar hi hai — hamesha uplabdh. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val kind = with(ToolJson) { args.string("kind") }
            ?.trim()
            ?.lowercase()
            .orEmpty()
        // Pehle poori soochi gin lo — JSON builder ke andar koi
        // registry call nahi (compile-safe niyam).
        var entries = pluginRegistry.all()
        if (kind.isNotEmpty()) {
            entries = entries.filter { it.manifest.kind.lowercase() == kind }
        }
        val rows = entries.map { entry ->
            val m = entry.manifest
            PluginRow(
                name = m.name,
                key = m.registryKey,
                version = m.version,
                description = m.description,
                author = m.author,
                kind = m.kind,
                source = m.source,
                enabled = entry.enabled,
                loaded = entry.loaded,
                error = entry.error,
                providesTools = m.providesTools,
                providesHooks = m.providesHooks,
                providesProviders = m.providesProviders
            )
        }
        return ToolJson.ok {
            put("plugins", buildJsonArray {
                for (row in rows) {
                    add(buildJsonObject {
                        put("name", row.name)
                        put("key", row.key)
                        if (row.version.isNotEmpty()) put("version", row.version)
                        if (row.description.isNotEmpty()) put("description", row.description)
                        if (row.author.isNotEmpty()) put("author", row.author)
                        put("kind", row.kind)
                        put("source", row.source)
                        put("enabled", row.enabled)
                        put("loaded", row.loaded)
                        if (row.error != null) put("error", row.error)
                        if (row.providesTools.isNotEmpty()) {
                            put("provides_tools", buildJsonArray {
                                for (tool in row.providesTools) add(JsonPrimitive(tool))
                            })
                        }
                        if (row.providesHooks.isNotEmpty()) {
                            put("provides_hooks", buildJsonArray {
                                for (hook in row.providesHooks) add(JsonPrimitive(hook))
                            })
                        }
                        if (row.providesProviders.isNotEmpty()) {
                            put("provides_providers", buildJsonArray {
                                for (provider in row.providesProviders) add(JsonPrimitive(provider))
                            })
                        }
                    })
                }
            })
            put("count", rows.size)
            if (rows.isEmpty()) {
                put(
                    "message",
                    if (kind.isNotEmpty()) {
                        "Is kind ke koi plugins darj nahi hain: $kind"
                    } else {
                        "Koi plugin darj nahi hai."
                    }
                )
            }
        }
    }

    /** Builder se pehle gin hui ek kataar (suspend/smart-cast se bachav). */
    private data class PluginRow(
        val name: String,
        val key: String,
        val version: String,
        val description: String,
        val author: String,
        val kind: String,
        val source: String,
        val enabled: Boolean,
        val loaded: Boolean,
        val error: String?,
        val providesTools: List<String>,
        val providesHooks: List<String>,
        val providesProviders: List<String>
    )
}
