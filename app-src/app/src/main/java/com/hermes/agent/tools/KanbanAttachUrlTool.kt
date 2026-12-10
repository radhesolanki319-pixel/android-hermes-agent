package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `kanban_attach_url` tool — PARITY_LIST §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` `_handle_attach_url` —
 * http(s) URL download karke task par attach karta hai
 * (filename URL ke aakhri hisse se ya diye gaye naam se).
 *
 * Android roop: download app ke network seam
 * ([KanbanToolSupport.Context.fetchUrl]) se hota hai; seam
 * na ho toh saaf error — jhoota download kabhi nahi.
 */
class KanbanAttachUrlTool : ToolHandler {

    override val name: String = "kanban_attach_url"

    override val description: String =
        "Download a file from an http(s) URL and attach it to a kanban task (25 MB cap)."

    override val toolsets: Set<String> = setOf(Toolsets.KANBAN)

    override val schemaJson: String = """{"name":"kanban_attach_url","description":"Download a file from an http(s) URL and attach it to a kanban task (25 MB cap).","parameters":{"type":"object","properties":{"task_id":{"type":"string","description":"Task id (t_<hex>). Omit to use your own dispatcher-assigned task."},"url":{"type":"string","description":"http(s) URL to download."},"filename":{"type":"string","description":"Name to store the download under. Defaults to the URL's last path segment."},"content_type":{"type":"string","description":"Optional MIME type override."},"board":{"type":"string","description":"Board slug. Omit for the active board."}},"required":["url"]}}"""

    override fun isAvailable(): Boolean = KanbanToolSupport.contextProvider != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val ctx = KanbanToolSupport.context(with(ToolJson) { args.string("board") })
            ?: return ToolJson.error(KanbanToolSupport.NOT_WIRED)
        val tid = KanbanToolSupport.resolveTaskId(args, ctx)
            ?: return ToolJson.error("task_id is required (no dispatcher-assigned task in this session)")
        val url = with(ToolJson) { args.string("url") }?.trim()
        if (url.isNullOrEmpty()) return ToolJson.error("url is required")
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return ToolJson.error("only http(s) URLs are supported")
        }
        val fetcher = ctx.fetchUrl
            ?: return ToolJson.error("URL downloads are not wired in this app yet")
        val root = ctx.attachmentsRoot
            ?: return ToolJson.error("attachments storage is not wired in this app")
        val db = ctx.db
        if (KanbanOps.getTask(db, tid) == null) return ToolJson.error("unknown task: $tid")
        val (bytes, fetchedType) = try {
            fetcher(url)
        } catch (e: Exception) {
            return ToolJson.error("download failed: ${e.message ?: e.javaClass.simpleName}")
        }
        if (bytes.size > KanbanOps.ATTACHMENT_MAX_BYTES) {
            return ToolJson.error("download too large: ${bytes.size} bytes (max ${KanbanOps.ATTACHMENT_MAX_BYTES})")
        }
        val rawName = with(ToolJson) { args.string("filename") }?.takeIf { it.isNotBlank() }
            ?: url.substringAfterLast('/').substringBefore('?').ifBlank { "download" }
        val safe = try {
            KanbanOps.safeAttachmentName(rawName)
        } catch (e: IllegalArgumentException) {
            return ToolJson.error("could not derive a safe filename from the URL")
        }
        val dir = File(root, tid).apply { mkdirs() }
        val dest = KanbanToolSupport.collisionFreePath(dir, safe)
        dest.writeBytes(bytes)
        return try {
            val id = KanbanOps.addAttachment(
                db, tid,
                filename = dest.name,
                storedPath = dest.absolutePath,
                contentType = with(ToolJson) { args.string("content_type") } ?: fetchedType,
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
