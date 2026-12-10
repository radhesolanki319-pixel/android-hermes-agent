package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_navigate — asal contract (tools/browser_tool.py):
// params {url}; natija {success, url, title, snapshot, element_count}
// jisme navigate ke saath compact snapshot khud jud jata hai.
// Session na ho ya page na khule toh imaandar error — nakli load nahi.
class BrowserNavigateTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_navigate"
    override val description: String =
        "Navigate to a URL in the browser. Initializes the session and loads the page. " +
            "Must be called before other browser tools. Returns a compact page snapshot " +
            "with interactive elements and ref IDs — no need to call browser_snapshot separately after navigating."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "url": {"type": "string", "description": "The URL to navigate to (e.g., 'https://example.com')"}
          },
          "required": ["url"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val url = with(ToolJson) { args.string("url") }?.trim()
            ?: return ToolJson.error("url is required")
        BrowserToolSupport.secretUrlError(url)?.let { return ToolJson.error(it) }
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val info = session.navigate(url)
            val snap = try {
                session.snapshot(full = false)
            } catch (e: Exception) {
                null
            }
            ToolJson.ok {
                put("url", info.url)
                put("title", info.title)
                if (snap != null) {
                    put("snapshot", BrowserToolSupport.truncateSnapshot(snap.text))
                    put("element_count", snap.elementCount)
                }
                val dialogs = session.pendingDialogs()
                if (dialogs.isNotEmpty()) put("pending_dialogs", BrowserToolSupport.dialogsJson(dialogs))
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Navigation failed")
        } catch (e: Exception) {
            ToolJson.error("browser_navigate error: ${e.message ?: e::class.simpleName}")
        }
    }
}
