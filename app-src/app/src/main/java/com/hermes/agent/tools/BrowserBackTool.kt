package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_back — asal contract: params {}; natija {success, url}.
// History me peeche wala page na ho toh imaandar error.
class BrowserBackTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_back"
    override val description: String =
        "Navigate back to the previous page in browser history. Requires browser_navigate to be called first."
    override val schemaJson: String = """
        {"type": "object", "properties": {}, "required": []}
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val url = session.back()
            ToolJson.ok { put("url", url) }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to go back")
        } catch (e: Exception) {
            ToolJson.error("browser_back error: ${e.message ?: e::class.simpleName}")
        }
    }
}
