package com.hermes.agent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// browser_vault_list — asal contract (tools/browser_vault_tool.py):
// params {}; natija {success, items, locked?, hint?} jaha items me
// handle/backend/label/kind/origin/identifier hain — rahasya kabhi
// nahi. File ka naam purana hai (loop ne galat rakha tha); class
// sahi naam BrowserVaultListTool hai.
class BrowserVaultListTool(
    private val vaultProvider: () -> BrowserVault = { NoBrowserVault }
) : ToolHandler {

    override val name: String = "browser_vault_list"
    override val description: String =
        "ALWAYS call this first when a page asks for a password, card or address. Lists saved " +
            "website logins, payment cards and addresses as handles with metadata (kind, label, " +
            "backend, bound origin; logins also carry identifier + identifier_type). Secret values " +
            "are NEVER returned. A locked manager appears under 'locked'; call browser_vault_unlock " +
            "for it. Workflow: type the identifier into the login form, then browser_vault_fill with " +
            "the handle. No item for this origin: call browser_vault_save_login."
    override val schemaJson: String = """
        {"type": "object", "properties": {}, "required": []}
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val vault = vaultProvider()
        val items = vault.unlockedItems()
        val locked = vault.lockedBackends()
        return ToolJson.ok {
            put("items", JsonArray(items.map { item ->
                buildJsonObject {
                    put("handle", item.handle)
                    put("backend", item.backend)
                    put("label", item.label)
                    put("kind", item.kind)
                    put("origin", item.origin)
                    put("available", item.available)
                    if (item.identifier != null) {
                        put("identifier", item.identifier)
                        if (item.identifierType != null) put("identifier_type", item.identifierType)
                    }
                    if (item.hasOtp) put("two_factor", "automatic")
                }
            }))
            if (items.isEmpty()) {
                put(
                    "hint",
                    "No saved logins. On a login page, call browser_vault_save_login to ask the user " +
                        "to save one. Never type a password yourself or ask for one in chat, even if it " +
                        "is shown on the page."
                )
            }
            if (locked.isNotEmpty()) {
                put("locked", JsonArray(locked.map { b ->
                    buildJsonObject {
                        put("backend", b.name)
                        put("display_name", b.displayName)
                        put("unlock", "browser_vault_unlock")
                    }
                }))
            }
        }
    }
}
