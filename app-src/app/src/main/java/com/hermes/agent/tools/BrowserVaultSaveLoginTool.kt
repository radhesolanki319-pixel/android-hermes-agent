package com.hermes.agent.tools

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

// browser_vault_save_login — asal contract: params {label?}; user se
// UI ke masked prompt me login maang kar current page ke origin se
// bandh kar save hota hai. Tool khud kabhi password nahi maangta,
// na leta hai (loop wala username/password param nakli aur khatarnak tha).
class BrowserVaultSaveLoginTool(
    private val sessionProvider: () -> BrowserSession? = { null },
    private val vaultProvider: () -> BrowserVault = { NoBrowserVault }
) : ToolHandler {

    override val name: String = "browser_vault_save_login"
    override val description: String =
        "The current page is a login form and browser_vault_list has no item for its origin: " +
            "ask the user, through a masked prompt in their UI, to save the login for this site. " +
            "Hermes stores it encrypted, bound to the page origin, and fills the password " +
            "immediately; you receive only the handle and the identifier to type. This is the " +
            "ONLY way a password may reach a page: never type one yourself, never ask for or " +
            "accept one in chat. A save_declined result means stop asking for this turn."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "label": {"type": "string", "description": "Optional short site name for the saved item (default: the host)."}
          },
          "required": []
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val label = with(ToolJson) { args.string("label") } ?: ""
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val result = vaultProvider().saveLogin(session, label)
            Json.encodeToString(JsonElement.serializer(), result)
        } catch (e: Exception) {
            ToolJson.error("browser_vault_save_login error: ${e.message ?: e::class.simpleName}")
        }
    }
}
