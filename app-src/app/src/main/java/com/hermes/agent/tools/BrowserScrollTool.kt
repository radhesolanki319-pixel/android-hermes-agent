package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_scroll — asal contract: params {direction: up|down};
// natija {success, scrolled}. Galat direction par asal wala error.
class BrowserScrollTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_scroll"
    override val description: String =
        "Scroll the page in a direction. Use this to reveal more content that may be below " +
            "or above the current viewport. Requires browser_navigate to be called first."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "direction": {"type": "string", "enum": ["up", "down"], "description": "Direction to scroll"}
          },
          "required": ["direction"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val direction = with(ToolJson) { args.string("direction") }?.trim()?.lowercase()
            ?: return ToolJson.error("direction is required")
        if (direction != "up" && direction != "down") {
            return ToolJson.error("Invalid direction '$direction'. Use 'up' or 'down'.")
        }
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            session.scroll(direction)
            ToolJson.ok { put("scrolled", direction) }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to scroll $direction")
        } catch (e: Exception) {
            ToolJson.error("browser_scroll error: ${e.message ?: e::class.simpleName}")
        }
    }
}
