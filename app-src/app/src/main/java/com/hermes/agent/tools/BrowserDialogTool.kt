package com.hermes.agent.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// browser_dialog — asal contract (tools/browser_dialog_tool.py):
// params {action: accept|dismiss, prompt_text?, dialog_id?}; natija
// {success, action, dialog}. Dialog pehle browser_snapshot ke
// pending_dialogs me dikhta hai. Koi dialog khula na ho toh
// imaandar error — loop wala "Sample dialog message" nakli tha.
class BrowserDialogTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_dialog"
    override val description: String =
        "Respond to a native JavaScript dialog (alert / confirm / prompt / beforeunload) that is " +
            "currently blocking the page. Workflow: call browser_snapshot first — if a dialog is open, " +
            "it appears in the pending_dialogs field with id, type and message. Then call this tool " +
            "with action='accept' or action='dismiss'. For prompt dialogs, pass prompt_text to supply " +
            "the response string. If more than one dialog is queued, pass dialog_id to disambiguate."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["accept", "dismiss"], "description": "'accept' clicks OK / returns the prompt text. 'dismiss' clicks Cancel / returns null from prompt()."},
            "prompt_text": {"type": "string", "description": "Response string for a prompt() dialog. Ignored for other dialog types."},
            "dialog_id": {"type": "string", "description": "Specific dialog to respond to, from browser_snapshot pending_dialogs. Required only when multiple dialogs are queued."}
          },
          "required": ["action"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim()?.lowercase()
            ?: return ToolJson.error("action is required")
        if (action != "accept" && action != "dismiss") {
            return ToolJson.error("Invalid action '$action'. Use 'accept' or 'dismiss'.")
        }
        val promptText = with(ToolJson) { args.string("prompt_text") }
        val dialogId = with(ToolJson) { args.string("dialog_id") }?.trim()?.ifEmpty { null }
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val dialog = session.respondDialog(dialogId, accept = action == "accept", promptText = promptText)
            ToolJson.ok {
                put("action", action)
                put("dialog", buildJsonObject {
                    put("id", dialog.id)
                    put("type", dialog.type)
                    put("message", dialog.message)
                })
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to respond to dialog")
        } catch (e: Exception) {
            ToolJson.error("browser_dialog error: ${e.message ?: e::class.simpleName}")
        }
    }
}
