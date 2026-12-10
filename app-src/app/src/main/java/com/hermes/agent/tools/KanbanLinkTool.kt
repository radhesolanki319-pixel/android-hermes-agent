package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_link` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_link` —
 * parent->child dependency link; child jab tak saare parents
 * done na hon, dispatch nahi hota. Cycle banane wala link
 * asal jaisa radd.
 */
class KanbanLinkTool : ToolHandler {

    override val name: String = "kanban_link"

    override val description: String =
        "Create a parent -> child dependency link between two kanban tasks. The child will not be dispatched until all its parents complete."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_link","description":"Create a parent -> child dependency link between two kanban tasks. The child will not be dispatched until all its parents complete.","parameters":{"type":"object","properties":{"parent_id":{"type":"string","description":"Parent task id (the dependency)."},"child_id":{"type":"string","description":"Child task id (the dependent)."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["parent_id","child_id"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val parent = with(ToolJson) { args.string("parent_id") }?.trim()
        val child = with(ToolJson) { args.string("child_id") }?.trim()
        if (parent.isNullOrEmpty() || child.isNullOrEmpty()) {
            return ToolJson.error("parent_id and child_id are required")
        }
        val db = ctx.db
        return try {
            val linked = KanbanOps.linkTasks(db, parent, child, nowSec = ctx.nowSec())
            if (!linked) return ToolJson.error("link failed (already linked?)")
            ToolJson.ok {
                put("parent_id", parent)
                put("child_id", child)
                put("linked", true)
            }
        } catch (e: IllegalArgumentException) {
            ToolJson.error(e.message ?: "link failed")
        } catch (e: IllegalStateException) {
            ToolJson.error(e.message ?: "link failed")
        }
    }
}
