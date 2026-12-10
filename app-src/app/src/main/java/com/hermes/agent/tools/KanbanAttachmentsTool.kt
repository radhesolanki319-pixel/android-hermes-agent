package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_attachments` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_attachments` —
 * task ke attachments ki suchi (filename, stored path,
 * content type, size, uploader, samay).
 */
class KanbanAttachmentsTool : ToolHandler {

    override val name: String = "kanban_attachments"

    override val description: String =
        "List the attachments recorded on a kanban task."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_attachments","description":"List the attachments recorded on a kanban task.","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"board":{"type":"string","description":"Board slug. Omit for the active board."}}}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.error("task_id is required (no dispatcher-assigned task in this session)")
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        return ToolJson.ok {
            put("task_id", tid)
            put("attachments", with(KanbanToolSupport) {
                KanbanOps.listAttachments(db, tid).map { a ->
                    mapOf(
                        "id" to a.id,
                        "filename" to a.filename,
                        "stored_path" to a.storedPath,
                        "content_type" to a.contentType,
                        "size_bytes" to a.size,
                        "uploaded_by" to a.uploadedBy,
                        "created_at" to a.createdAt
                    )
                }.toJsonElement()
            })
        }
    }
}
