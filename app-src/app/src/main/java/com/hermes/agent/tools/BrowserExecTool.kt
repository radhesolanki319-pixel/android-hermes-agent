package com.hermes.agent.tools

import kotlinx.serialization.json.put

// browser_exec — asal contract (tools/browser_use_cli.py): params
// {code, session?, timeout_s?}; Browser Use CLI ke Python helpers se
// browser chalata hai aur print output lautata hai. Yeh tool asal me
// bhi sirf tab dikhta hai jab browser.backend "browser-use" ho aur
// CLI daemon laga ho. Android par woh daemon nahi hai: backend na ho
// toh imaandar error, nakli "executed" kabhi nahi.
class BrowserExecTool(
    private val backendProvider: () -> BrowserExecBackend? = { null }
) : ToolHandler {

    override val name: String = "browser_exec"
    override val description: String =
        "Execute Python code using the Browser Use CLI's pre-imported browser helpers. " +
            "Use print(...) for any data you need back. Only available when the Browser Use " +
            "CLI backend is configured and its daemon is running."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "code": {"type": "string", "description": "Python code to execute using the pre-imported browser helpers."},
            "session": {"type": "string", "description": "Named isolated browser session. Reuse the same name on every related call; omit for the shared default session."},
            "timeout_s": {"type": "integer", "default": 300, "description": "Max seconds to wait for the code to finish (default 300)."}
          },
          "required": ["code"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = backendProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val code = with(ToolJson) { args.string("code") }
            ?: return ToolJson.error("code is required")
        val backend = backendProvider()
            ?: return ToolJson.error(
                "browser_exec is only available when the Browser Use CLI backend is configured " +
                    "(browser.backend = 'browser-use') and its daemon is installed. It is not available on this device."
            )
        val session = with(ToolJson) { args.string("session") } ?: ""
        val timeoutS = (with(ToolJson) { args.int("timeout_s", 300) } ?: 300).coerceIn(1, 3600)
        return try {
            val output = backend.run(code, session, timeoutS)
            ToolJson.ok { put("output", output) }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "browser_exec failed")
        } catch (e: Exception) {
            ToolJson.error("browser_exec error: ${e.message ?: e::class.simpleName}")
        }
    }
}
