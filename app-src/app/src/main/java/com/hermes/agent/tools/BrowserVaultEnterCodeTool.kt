package com.hermes.agent.tools

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

// browser_vault_enter_code — asal contract: params {handle?}.
// Saved authenticator key ho toh code khud banta hai; warna user se
// UI prompt me maanga jata hai. Code baatcheet me kabhi nahi aata —
// tool code param leta hi nahi (loop wala code param nakli tha).
// Page par code field na ho toh error_type no_code_field.
class BrowserVaultEnterCodeTool(
    private val sessionProvider: () -> BrowserSession? = { null },
    private val vaultProvider: () -> BrowserVault = { NoBrowserVault }
) : ToolHandler {

    override val name: String = "browser_vault_enter_code"
    override val description: String =
        "The page asks for a one-time / verification / 2FA code after the password: call this. " +
            "If the saved login has an authenticator key the code is generated and entered with " +
            "no questions; otherwise the user is asked for the code in their UI. The code never " +
            "enters the conversation: never ask for it in chat, never type it with browser_type. " +
            "no_code_field means the site wants a passkey/hardware key/app approval: tell the " +
            "user to complete it on their device, then wait for the page to move on."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "handle": {"type": "string", "description": "The login handle you just filled (lets Hermes generate the code when an authenticator key is saved)."}
          },
          "required": []
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val handle = with(ToolJson) { args.string("handle") } ?: ""
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val result = vaultProvider().enterCode(session, handle)
            Json.encodeToString(JsonElement.serializer(), result)
        } catch (e: Exception) {
            ToolJson.error("browser_vault_enter_code error: ${e.message ?: e::class.simpleName}")
        }
    }
}
