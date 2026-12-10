package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_attach` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_attach` —
 * content_base64 ko board ke attachments folder me surakshit
 * naam se likhta hai aur task_attachments row banata hai.
 * Cap asal jaisi 25 MB (decoded); naam traversal-safe.
 */
class KanbanAttachTool : ToolHandler {

    override val name: String = "kanban_attach"

    override val description: String =
        "Attach a file to a kanban task by sending its content as base64. The file is stored in the board's attachments folder and recorded on the task (25 MB cap)."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_attach","description":"Attach a file to a kanban task by sending its content as base64. The file is stored in the board's attachments folder and recorded on the task (25 MB cap).","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"filename":{"type":"string","description":"File name to store (sanitized; path components are stripped)."},"content_base64":{"type":"string","description":"Base64-encoded file content."},"content_type":{"type":"string","description":"Optional MIME type."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["filename","content_base64"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.error("task_id is required (no dispatcher-assigned task in this session)")
        val filename = with(ToolJson) { args.string("filename") }?.trim()
        if (filename.isNullOrEmpty()) return ToolJson.error("filename is required")
        val b64 = with(ToolJson) { args.string("content_base64") }
        if (b64.isNullOrEmpty()) return ToolJson.error("content_base64 is required")
        val root = ctx.attachmentsRoot
            ?: return ToolJson.error("attachments storage is not wired in this app")
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        val bytes = try {
            Base64.getDecoder().decode(b64)
        } catch (e: IllegalArgumentException) {
            return ToolJson.error("content_base64 is not valid base64")
        }
        if (bytes.size > KanbanOps.ATTACHMENT_MAX_BYTES) {
            return ToolJson.error("attachment too large: ${bytes.size} bytes (max ${KanbanOps.ATTACHMENT_MAX_BYTES})")
        }
        val safe = try {
            KanbanOps.safeAttachmentName(filename)
        } catch (e: IllegalArgumentException) {
            return ToolJson.error(e.message ?: "invalid filename")
        }
        val dir = File(root, tid).apply { mkdirs() }
        val dest = KanbanToolSupport.collisionFreePath(dir, safe)
        dest.writeBytes(bytes)
        return try {
            val id = KanbanOps.addAttachment(
                db, tid,
                filename = dest.name,
                storedPath = dest.absolutePath,
                contentType = with(ToolJson) { args.string("content_type") },
                size = bytes.size.toLong(),
                uploadedBy = ctx.author,
                nowSec = ctx.nowSec()
            )
            ToolJson.ok {
                put("attachment_id", id)
                put("task_id", tid)
                put("filename", dest.name)
                put("size_bytes", bytes.size)
                put("stored_path", dest.absolutePath)
            }
        } catch (e: Exception) {
            dest.delete()
            ToolJson.error(e.message ?: "attach failed")
        }
    }
}
