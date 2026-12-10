package com.hermes.agent.tools

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

// browser_vault_fill — asal contract: params {handle}; login item
// sirf password field bharta hai, rahasya server-side rehta hai aur
// baatcheet me kabhi nahi aata. Origin bandhan asal me fill ke samay
// phir jaancha jata hai — woh jaanch vault backend ke andar hai.
class BrowserVaultFillTool(
    private val sessionProvider: () -> BrowserSession? = { null },
    private val vaultProvider: () -> BrowserVault = { NoBrowserVault }
) : ToolHandler {

    override val name: String = "browser_vault_fill"
    override val description: String =
        "Fill the CURRENT browser page from a vault handle (see browser_vault_list): a login " +
            "item fills ONLY the password field (type the identifier/username yourself first " +
            "with browser_type); a payment item fills card fields after the user confirms in " +
            "their UI; an address item fills the address fields. Values are resolved server-side " +
            "and never appear in the conversation. Refused unless the page origin exactly matches " +
            "the item's bound origin. If a password manager is locked the user is prompted to " +
            "unlock first. Never retry a payment_declined result."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "handle": {"type": "string", "description": "Handle from browser_vault_list (vault_... local, op:... 1Password, bw:... Bitwarden)"}
          },
          "required": ["handle"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val handle = with(ToolJson) { args.string("handle") }?.trim()
            ?: return ToolJson.error("handle is required")
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val result = vaultProvider().fill(session, handle)
            Json.encodeToString(JsonElement.serializer(), result)
        } catch (e: Exception) {
            ToolJson.error("browser_vault_fill error: ${e.message ?: e::class.simpleName}")
        }
    }
}
