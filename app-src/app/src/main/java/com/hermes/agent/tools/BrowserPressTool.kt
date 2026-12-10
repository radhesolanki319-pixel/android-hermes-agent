package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_press — asal contract: params {key}; natija {success, pressed}.
class BrowserPressTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_press"
    override val description: String =
        "Press a keyboard key. Useful for submitting forms (Enter), navigating (Tab), " +
            "or keyboard shortcuts. Requires browser_navigate to be called first."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "key": {"type": "string", "description": "Key to press (e.g., 'Enter', 'Tab', 'Escape', 'ArrowDown')"}
          },
          "required": ["key"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val key = with(ToolJson) { args.string("key") }?.trim()
            ?: return ToolJson.error("key is required")
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            session.press(key)
            ToolJson.ok { put("pressed", key) }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to press $key")
        } catch (e: Exception) {
            ToolJson.error("browser_press error: ${e.message ?: e::class.simpleName}")
        }
    }
}
