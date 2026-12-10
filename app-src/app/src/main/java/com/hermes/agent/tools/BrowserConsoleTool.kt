package com.hermes.agent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// browser_console — asal contract: params {clear?, expression?}.
// Bina expression: {success, console_messages, js_errors,
// total_messages, total_errors}. Expression ho toh page context me
// JS evaluate karke {success, result} (asal _browser_eval ka roop).
class BrowserConsoleTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_console"
    override val description: String =
        "Get browser console output and JavaScript errors from the current page. Returns " +
            "console.log/warn/error/info messages and uncaught JS exceptions. When 'expression' " +
            "is provided, evaluates JavaScript in the page context and returns the result — use " +
            "this for DOM inspection, reading page state, or extracting data programmatically. " +
            "Requires browser_navigate first."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "clear": {"type": "boolean", "default": false, "description": "If true, clear the message buffers after reading"},
            "expression": {"type": "string", "description": "JavaScript expression to evaluate in the page context. Return values are serialized to JSON. Example: 'document.title'"}
          },
          "required": []
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val clear = with(ToolJson) { args.bool("clear", false) }
        val expression = with(ToolJson) { args.string("expression") }?.trim()
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            if (!expression.isNullOrEmpty()) {
                val result = session.evalJson(expression)
                ToolJson.ok {
                    if (result != null) put("result", result)
                    else put("result", kotlinx.serialization.json.JsonNull)
                }
            } else {
                val messages = session.consoleEntries(clear)
                val errors = session.jsErrors(clear)
                ToolJson.ok {
                    put("console_messages", JsonArray(messages.map { m ->
                        buildJsonObject {
                            put("type", m.type)
                            put("text", BrowserToolSupport.redactForDisplay(m.text))
                            put("source", "console")
                        }
                    }))
                    put("js_errors", JsonArray(errors.map { e ->
                        buildJsonObject {
                            put("message", BrowserToolSupport.redactForDisplay(e))
                            put("source", "exception")
                        }
                    }))
                    put("total_messages", messages.size)
                    put("total_errors", errors.size)
                }
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to read console")
        } catch (e: Exception) {
            ToolJson.error("browser_console error: ${e.message ?: e::class.simpleName}")
        }
    }
}
