package com.hermes.agent.tools.connectors

import com.hermes.agent.config.HermesConfig
import com.hermes.agent.mcp.InMemoryMcpTokenStore
import com.hermes.agent.mcp.McpTokenStore
import com.hermes.agent.plugins.PluginRegistry
import com.hermes.agent.skills.SkillsHub
import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.JsonObject

/**
 * `manage_connections` + `manage_catalog` tools — PARITY_LIST §6a.
 *
 * Asal roop: `tools/connectors/tool.py` (dono tools ek hi file me
 * darj hain; toolset `connections` + `catalog`; dono `_HERMES_CORE_TOOLS`
 * me hain). Wiring yaha patli hai — asal kaam engine me hai
 * ([ManageConnectionsEngine] / [ManageCatalogEngine]).
 *
 * `needsSessionId = true`: asal handler ko `session_id` milta hai
 * (operation ka session key); dispatch args me jod deta hai.
 */
class ManageConnectionsTool(
    private val engine: ManageConnectionsEngine
) : ToolHandler {
    override val name: String = "manage_connections"
    override val description: String = ManageConnectionsEngine.DESCRIPTION
    override val schemaJson: String = ManageConnectionsEngine.PARAMETERS_JSON
    override val toolsets: Set<String> = setOf(Toolsets.CONNECTIONS)
    override val needsSessionId: Boolean = true

    /**
     * Core tool — hamesha dikhta hai. Asal ka portal gate (account ko
     * connectors enable ho) Android par nahi hai; `status` local store
     * se jawab deta hai, connect/reconnect gateway na hone par saaf
     * galti deta hai (engine me).
     */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val sessionId = with(ToolJson) {
            ToolJson.parseArgs(argsJson).string("session_id")
        } ?: ""
        return engine.execute(argsJson, sessionId)
    }
}

class ManageCatalogTool(
    private val engine: ManageCatalogEngine
) : ToolHandler {
    override val name: String = "manage_catalog"
    override val description: String = ManageCatalogEngine.DESCRIPTION
    override val schemaJson: String = ManageCatalogEngine.PARAMETERS_JSON
    override val toolsets: Set<String> = setOf(Toolsets.CATALOG)
    override val needsSessionId: Boolean = true

    /** Core tool — search hamesha jawab deta hai (install card par atka hai). */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String =
        engine.execute(argsJson)
}

object ManageConnectionsTools {
    /**
     * Dono tools app ke hisson se jod kar banao. Gateway abhi null hai
     * (§9 adapter aane par milega); skill khoj Skills Hub se hai.
     * MCP backend tabhi banta hai jab [hermesConfig] mile — usi se
     * `mcp_servers` store jutta hai (§13); na mile toh MCP actions
     * engine me saaf mana karte hain (naam ki jaanch bhi catalog ke
     * bina purane khaali roop me rehti hai).
     */
    fun all(
        accountStore: ConnectorAccountStore,
        gateway: ConnectorGateway? = null,
        pluginRegistry: PluginRegistry? = null,
        skillsHub: SkillsHub? = null,
        profileName: String = "default",
        hermesConfig: HermesConfig? = null,
        mcpSecretStore: McpSecretStore? = null,
        mcpTokenStore: McpTokenStore? = null,
        mcpProber: McpProber? = null,
        mcpOAuthFlowStarter: McpOAuthFlowStarter? = null
    ): List<ToolHandler> {
        val mcpBackend = hermesConfig?.let { config ->
            val store = HermesConfigMcpServerStore(
                readServers = {
                    config.get("mcp_servers") as? JsonObject ?: JsonObject(emptyMap())
                },
                writeServers = { servers -> config.setValue("mcp_servers", servers) }
            )
            val tokens = mcpTokenStore ?: InMemoryMcpTokenStore()
            val prober = mcpProber ?: McpClientProber()
            HermesMcpBackend(
                configStore = store,
                secretStore = mcpSecretStore ?: InMemoryMcpSecretStore(),
                prober = prober,
                tokenStore = tokens,
                flowStarter = mcpOAuthFlowStarter
                    ?: LoopbackMcpOAuthFlowStarter(tokens, prober)
            )
        }
        val connectionsEngine = ManageConnectionsEngine(
            accountStore = accountStore,
            gateway = gateway,
            mcpBackend = mcpBackend
        )
        val catalogEngine = ManageCatalogEngine(
            pluginCatalog = {
                pluginRegistry?.all().orEmpty().map { entry ->
                    PluginCatalogEntry(
                        name = entry.manifest.name,
                        description = entry.manifest.description,
                        providesTools = entry.manifest.providesTools,
                        tier = "bundled",
                        platforms = listOf("android"),
                        installed = true
                    )
                }
            },
            skillSearch = { query ->
                val hub = skillsHub ?: return@ManageCatalogEngine emptyList()
                val installed = hub.listInstalled().map { it.identifier }.toSet()
                hub.search(query, limit = ManageCatalogEngine.SEARCH_LIMIT).map { meta ->
                    SkillCatalogEntry(
                        identifier = meta.identifier,
                        name = meta.name,
                        source = meta.source,
                        installed = meta.identifier in installed
                    )
                }
            },
            installedIn = profileName
        )
        return listOf(
            ManageConnectionsTool(connectionsEngine),
            ManageCatalogTool(catalogEngine)
        )
    }
}
