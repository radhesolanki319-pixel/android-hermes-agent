package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_click — asal contract: params {ref}; natija {success, clicked}.
// Ref snapshot se aata hai (@e5); asal page par asal click hota hai.
class BrowserClickTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_click"
    override val description: String =
        "Click on an element identified by its ref ID from the snapshot (e.g., '@e5'). " +
            "Requires browser_navigate and browser_snapshot to be called first."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "ref": {"type": "string", "description": "The element reference from the snapshot (e.g., '@e5', '@e12')"}
          },
          "required": ["ref"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ref = with(ToolJson) { args.string("ref") }?.trim()
            ?: return ToolJson.error("ref is required")
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        val bare = BrowserToolSupport.bareRef(ref)
        return try {
            session.click(bare)
            ToolJson.ok { put("clicked", "@$bare") }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to click @$bare")
        } catch (e: Exception) {
            ToolJson.error("browser_click error: ${e.message ?: e::class.simpleName}")
        }
    }
}
