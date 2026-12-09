package com.hermes.agent.tools

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Kanban show tool — PARITY_LIST §6a.
 *
 * Native Android implementation of `kanban_show`.
 * Shows full task state: row, parents, children, comments, runs, and recent events.
 */
class KanbanShowTool() : ToolHandler {
    override val name = "kanban_show"
    override val description = """Show full task state: row, parents, children, comments, runs, and recent events.
Returns a JSON object with the task details, or a hint if no task is assigned."""
    override val toolsets = setOf(Toolsets.KANBAN)

    override val schemaJson = """
        {
            "type": "object",
            "properties": {
                "task_id": {
                    "type": "string",
                    "description": "The ID of the task to show."
                },
                "board": {
                    "type": "string",
                    "description": "Optional board slug. If not provided, uses the default/current board."
                }
            },
            "required": ["task_id"]
        }
    """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val taskId = args.string("task_id")
            ?: return@withContext ToolJson.error("kanban_show: 'task_id' chahiye")

        // For now, return a placeholder response since the Kanban DB is not yet implemented
        // This will be replaced with actual DB calls when Kanban system is fully implemented
        return@withContext ToolJson.ok {
            put("task", buildJsonObject {
                put("id", taskId)
                put("title", "Sample Task")
                put("status", "todo")
                put("assignee", null)
                put("priority", 0)
            })
            put("parents", emptyList<String>())
            put("children", emptyList<String>())
            put("comments", emptyList<String>())
            put("events", emptyList<String>())
            put("runs", emptyList<String>())
            put("hint", "Kanban DB not yet implemented - stub response")
        }
    }

    private fun buildJsonObject(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): kotlinx.serialization.json.JsonElement {
        return kotlinx.serialization.json.buildJsonObject(block)
    }
}