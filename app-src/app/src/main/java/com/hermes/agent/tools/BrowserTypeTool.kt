package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_type — asal contract: params {ref, text}; natija
// {success, typed, element}. Field pehle saaf hota hai, phir text
// bharta hai (asal fill semantics). Dikhne wala typed text rahasya
// jaisa lage toh mask ho jata hai (asal display redaction).
class BrowserTypeTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_type"
    override val description: String =
        "Type text into an input field identified by its ref ID. Clears the field first, " +
            "then types the new text. Requires browser_navigate and browser_snapshot to be called first."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "ref": {"type": "string", "description": "The element reference from the snapshot (e.g., '@e3')"},
            "text": {"type": "string", "description": "The text to type into the field"}
          },
          "required": ["ref", "text"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ref = with(ToolJson) { args.string("ref") }?.trim()
            ?: return ToolJson.error("ref is required")
        val text = with(ToolJson) { args.string("text") }
            ?: return ToolJson.error("text is required")
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        val bare = BrowserToolSupport.bareRef(ref)
        return try {
            session.type(bare, text)
            ToolJson.ok {
                put("typed", BrowserToolSupport.redactForDisplay(text))
                put("element", "@$bare")
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to type into @$bare")
        } catch (e: Exception) {
            ToolJson.error("browser_type error: ${e.message ?: e::class.simpleName}")
        }
    }
}
