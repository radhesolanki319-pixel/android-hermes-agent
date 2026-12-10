package com.hermes.agent.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.net.URLDecoder

/**
 * `desktop_preview` tool — PARITY_LIST §11.
 *
 * Asal roop: `tools/preview_tool.py` (+ `open_preview_tool.py`
 * ka normalizer) — chat ke bagal wala preview pane ek hi tool
 * se: open / close / read. open aur close `DesktopUi` events
 * (preview.open / preview.close) se jate hain; read asal me
 * agent-level GUI callback se dispatch hota hai — Android me
 * woh callback `DesktopPaneBridge` seam hai, na wired ho toh
 * asal wali saaf galti milti hai.
 *
 * Android roop: app ki apni screen hi preview surface hai.
 * Wiring emitter lagaye toh open/close asal me app ki preview
 * haalat badalte hain; emitter na ho toh "sirf app me uplabdh"
 * wali galti — nakli preview kabhi nahi dikhta.
 */
object PreviewTargets {
    private val LOCAL_HOST_RE =
        Regex("^(localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0|\\[::1\\])(:\\d+)?(/|$)", RegexOption.IGNORE_CASE)
    private val DOMAIN_RE =
        Regex("^[\\w.\\-]+\\.[a-z]{2,}(:\\d+)?(/.*)?$", RegexOption.IGNORE_CASE)

    /**
     * Asal _normalize_target: bare host/domain ko fetchable URL
     * banao; paths aur schemes waisi ki waisi chhodo.
     * www.cnn.com -> https://www.cnn.com;
     * localhost:3000 -> http://localhost:3000.
     */
    fun normalizeTarget(raw: String): String {
        val v = raw.trim().trim('`').trim()
        if (v.isEmpty() || "://" in v || v.startsWith("/") || v.startsWith("./") ||
            v.startsWith("../") || v.startsWith("~") || v.startsWith("file:")
        ) {
            return v
        }
        if (LOCAL_HOST_RE.containsMatchIn(v)) return "http://$v"
        if (DOMAIN_RE.containsMatchIn(v)) return "https://$v"
        return v
    }

    /**
     * Asal _local_fs_path: local target ke liye filesystem path;
     * http(s) URL ke liye null.
     */
    fun localFsPath(target: String, paths: ProjectPaths): String? {
        val raw = target.trim()
        if (raw.isEmpty()) return null
        if ("://" in raw) {
            val schemeEnd = raw.indexOf("://")
            val scheme = raw.substring(0, schemeEnd).lowercase()
            if (scheme != "file") return null
            val rest = raw.substring(schemeEnd + 3)
            val slash = rest.indexOf('/')
            val netloc = if (slash >= 0) rest.substring(0, slash) else rest
            var path = if (slash >= 0) rest.substring(slash) else ""
            path = try {
                URLDecoder.decode(path, "UTF-8")
            } catch (e: Exception) {
                path
            }
            if (netloc.isNotEmpty() && netloc != "localhost") {
                path = "//$netloc$path"
            }
            return path.ifEmpty { null }
        }
        return paths.normalizePath(raw)
    }

    /** Asal _is_existing_directory: pakka dikhe tabhi true. */
    fun isExistingDirectory(target: String, paths: ProjectPaths): Boolean {
        val path = localFsPath(target, paths) ?: return false
        return try {
            File(path).isDirectory
        } catch (e: Exception) {
            false
        }
    }
}

class DesktopPreviewTool(
    private val paths: ProjectPaths = ProjectPaths(),
    private val paneBridge: () -> DesktopPaneBridge? = { null }
) : ToolHandler {

    override val name: String = "desktop_preview"

    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)

    override val needsSessionId: Boolean = true

    override val description: String =
        "Open, close, or read the preview pane beside the chat. open: show " +
            "a web URL (bare domains fine), a localhost dev server, or a file path " +
            "(HTML renders live) — opens for the current window only. close: dismiss " +
            "the whole pane, or one tab via url. read: what the pane currently shows " +
            "— returns {kind, url, title, text, start, end, total_chars}; a Browser " +
            "tab's text is the rendered page's visible text, paged with start/count " +
            "(char offsets); a file tab answers identity only (read the file with " +
            "read_file)."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["open", "close", "read"]},
            "url": {
              "type": "string",
              "description": "open: the target. close: one tab (omit for the whole pane)."
            },
            "label": {"type": "string", "description": "open: optional tab label."},
            "start": {"type": "integer", "description": "read: 0-indexed char offset."},
            "count": {"type": "integer", "description": "read: chars to return (capped per read)."}
          },
          "required": ["action"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim().orEmpty()
        val sessionId = with(ToolJson) { args.string("session_id") } ?: ""
        return when (action) {
            "open" -> openPreview(
                url = with(ToolJson) { args.string("url") } ?: "",
                label = with(ToolJson) { args.string("label") } ?: "",
                sessionId = sessionId
            )
            "close" -> previewClose(
                url = with(ToolJson) { args.string("url") } ?: "",
                sessionId = sessionId
            )
            "read" -> readPreview(args)
            else -> ToolJson.error("action must be one of: open, close, read.")
        }
    }

    /** Asal open_preview_tool. */
    private fun openPreview(url: String, label: String, sessionId: String): String {
        val target = PreviewTargets.normalizeTarget(url)
        if (target.isEmpty()) {
            return ToolJson.error(
                "url is required — a web URL (https://…), a localhost dev server, or a " +
                    "file path to show in the preview pane."
            )
        }
        if (PreviewTargets.isExistingDirectory(target, paths)) {
            return ToolJson.error(
                "directories are not previewable — pass a file path or a URL. " +
                    "$target is a directory."
            )
        }
        val cleanLabel = label.trim()
        return DesktopUi.emitOrError(
            "preview.open",
            buildJsonObject {
                put("url", target)
                put("label", cleanLabel)
            },
            "Failed to open the preview pane: ",
            "The preview pane is only available in the Hermes app.",
            buildJsonObject {
                put("success", true)
                put("url", target)
                put("label", cleanLabel)
            },
            sessionId = sessionId
        )
    }

    /** Asal preview_close (desktop_preview ke close action wala roop). */
    private fun previewClose(url: String, sessionId: String): String {
        val target = PreviewTargets.normalizeTarget(url)
        return DesktopUi.emitOrError(
            "preview.close",
            buildJsonObject { put("url", target) },
            "Failed to close the preview: ",
            "The preview pane is only available in the Hermes app.",
            buildJsonObject {
                put("success", true)
                put("closed", target.ifEmpty { "all" })
            },
            sessionId = sessionId
        )
    }

    /**
     * Asal read dispatch: tool layer par GUI callback na ho toh
     * saaf galti; bridge wired ho toh read_preview_tool wala
     * readPane raasta.
     */
    private fun readPreview(args: kotlinx.serialization.json.JsonObject): String {
        val bridge = paneBridge()
            ?: return ToolJson.error(
                "preview read must run inside an app session (no GUI callback here)."
            )
        return readPane(
            callback = { window -> bridge.readPreview(window) },
            window = listOf(
                PaneWindowEntry("start", args["start"], 0),
                PaneWindowEntry("count", args["count"], 1)
            ),
            errors = PaneErrors(
                notAvailable = "read_preview is only available in the Hermes app.",
                notIntegers = "start and count must be integers.",
                failPrefix = "Failed to read the preview pane: ",
                empty = "No preview tab answered: no page is loaded (call desktop_preview " +
                    "action='open' first), or the bridge timed out. If the pane IS open, " +
                    "the app may be older than this backend — update it and retry."
            )
        )
    }
}
