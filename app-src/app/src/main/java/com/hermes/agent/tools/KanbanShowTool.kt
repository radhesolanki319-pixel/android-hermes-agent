package com.hermes.agent.tools

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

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
        val taskId = with(ToolJson) { args.string("task_id") }
            ?: return@withContext ToolJson.error("kanban_show: 'task_id' chahiye")

        // For now, return a placeholder response since the Kanban DB is not yet implemented
        // This will be replaced with actual DB calls when Kanban system is fully implemented
        return@withContext ToolJson.ok {
            put("task", buildJsonObject {
                put("id", JsonPrimitive(taskId))
                put("title", JsonPrimitive("Sample Task"))
                put("status", JsonPrimitive("todo"))
                put("assignee", JsonNull)
                put("priority", JsonPrimitive(0))
            })
            put("parents", buildJsonArray { })
            put("children", buildJsonArray { })
            put("comments", buildJsonArray { })
            put("events", buildJsonArray { })
            put("runs", buildJsonArray { })
            put("hint", JsonPrimitive("Kanban DB not yet implemented - stub response"))
        }
    }
}