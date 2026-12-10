package com.hermes.agent.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

// browser_cdp — asal contract: params {method, params?, target_id?,
// frame_id?, timeout?}; natija {success, method, result}.
// Asal tool bhi tabhi uplabdh hota hai jab CDP endpoint juda ho.
// Android WebView CDP nahi deta: transport na ho toh wahi imaandar
// error jo asal bina endpoint ke deta hai.
class BrowserCdpTool(
    private val transportProvider: () -> BrowserCdpTransport? = { null }
) : ToolHandler {

    override val name: String = "browser_cdp"
    override val description: String =
        "Send a raw Chrome DevTools Protocol (CDP) command. Escape hatch for browser operations " +
            "not covered by browser_navigate, browser_click, browser_console, etc. Requires a " +
            "reachable CDP endpoint (browser.cdp_url pointing at a Chromium-family browser). " +
            "Common patterns: list tabs with method='Target.getTargets'; evaluate in a tab with " +
            "method='Runtime.evaluate' and params={'expression': '...', 'returnByValue': true}."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "method": {"type": "string", "description": "CDP method name, e.g. 'Target.getTargets', 'Runtime.evaluate', 'Page.handleJavaScriptDialog'"},
            "params": {"type": "object", "description": "Method-specific parameters as a JSON object. Omit or pass {} for methods that take no parameters."},
            "target_id": {"type": "string", "description": "Optional. Target/tab ID from Target.getTargets result. Use for page-level methods at the top-level tab scope."},
            "frame_id": {"type": "string", "description": "Optional. Out-of-process iframe frame_id from browser_snapshot frame_tree. Routes through the CDP supervisor's live session."},
            "timeout": {"type": "number", "default": 30, "description": "Timeout in seconds (default 30, max 300)."}
          },
          "required": ["method"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = transportProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val method = with(ToolJson) { args.string("method") }?.trim()
            ?: return ToolJson.error("'method' is required (e.g. 'Target.getTargets')")
        val frameId = with(ToolJson) { args.string("frame_id") }?.trim()
        if (!frameId.isNullOrEmpty()) {
            return ToolJson.error(
                "frame_id routing requires the CDP supervisor's live session, which is not attached in the app."
            )
        }
        val transport = transportProvider()
            ?: return ToolJson.error(
                "No CDP endpoint is available. The in-app WebView does not expose CDP. " +
                    "Set 'browser.cdp_url' in config to a reachable Chromium-family browser endpoint first."
            )
        val params = args["params"] as? JsonObject
        val targetId = with(ToolJson) { args.string("target_id") }?.trim()?.ifEmpty { null }
        val timeout = (with(ToolJson) { args.double("timeout", 30.0) } ?: 30.0).coerceIn(1.0, 300.0)
        return try {
            val result = transport.call(method, params, targetId, timeout)
            ToolJson.ok {
                put("method", method)
                if (result != null) put("result", result) else put("result", JsonNull)
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "CDP call failed")
        } catch (e: Exception) {
            ToolJson.error("browser_cdp error: ${e.message ?: e::class.simpleName}")
        }
    }
}
