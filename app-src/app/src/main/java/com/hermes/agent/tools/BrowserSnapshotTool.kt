package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_snapshot — asal contract: params {full?}; natija
// {success, snapshot, element_count} jaha snapshot accessibility-tree
// text hai jisme interactive elements par ref (@e1...) lage hain.
// 15000 chars se bada snapshot line-seema par kat jata hai (asal
// _truncate_snapshot). Page na khula ho toh imaandar error.
class BrowserSnapshotTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_snapshot"
    override val description: String =
        "Get a text-based snapshot of the current page's accessibility tree. Returns interactive " +
            "elements with ref IDs (like @e1, @e2) for browser_click and browser_type. " +
            "full=false (default): compact view with interactive elements. full=true: complete page content. " +
            "Requires browser_navigate first."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "full": {"type": "boolean", "description": "If true, returns complete page content. If false (default), returns compact view with interactive elements only.", "default": false}
          },
          "required": []
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val full = with(ToolJson) { args.bool("full", false) }
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val snap = session.snapshot(full)
            ToolJson.ok {
                put("snapshot", BrowserToolSupport.truncateSnapshot(snap.text))
                put("element_count", snap.elementCount)
                val dialogs = session.pendingDialogs()
                if (dialogs.isNotEmpty()) put("pending_dialogs", BrowserToolSupport.dialogsJson(dialogs))
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to get snapshot")
        } catch (e: Exception) {
            ToolJson.error("browser_snapshot error: ${e.message ?: e::class.simpleName}")
        }
    }
}
