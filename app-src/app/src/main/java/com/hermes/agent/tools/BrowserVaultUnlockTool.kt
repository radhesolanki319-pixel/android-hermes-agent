package com.hermes.agent.tools

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

// browser_vault_unlock — asal contract: params {backend}; natija
// {success, backend} ya {success:false, error_type:
// unlock_unavailable|unlock_cancelled|unlock_failed, error}.
// Master password UI ke masked prompt me jata hai, baatcheet me
// kabhi nahi — tool password maangta hi nahi (loop wala nakli tha).
class BrowserVaultUnlockTool(
    private val vaultProvider: () -> BrowserVault = { NoBrowserVault }
) : ToolHandler {

    override val name: String = "browser_vault_unlock"
    override val description: String =
        "Ask the user to unlock a password manager (1Password or Bitwarden) for this session. " +
            "The master password is typed into a masked prompt owned by the UI and never enters " +
            "the conversation. Returns success, unlock_cancelled, unlock_failed, or " +
            "unlock_unavailable (headless session)."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "backend": {"type": "string", "enum": ["onepassword", "bitwarden"], "description": "Backend name from browser_vault_list 'locked'."}
          },
          "required": ["backend"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val backend = with(ToolJson) { args.string("backend") }?.trim()
            ?: return ToolJson.error("backend is required")
        return try {
            val result = vaultProvider().unlock(backend)
            Json.encodeToString(JsonElement.serializer(), result)
        } catch (e: Exception) {
            ToolJson.error("browser_vault_unlock error: ${e.message ?: e::class.simpleName}")
        }
    }
}
