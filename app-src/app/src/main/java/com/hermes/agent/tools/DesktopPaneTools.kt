package com.hermes.agent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Desktop-UI pane wale baaki tools — PARITY_LIST §11.
 *
 * Asal roop: focus_pane / apply_layout (renderer events),
 * close_terminal (process registry ka close sink), aur
 * callback-bridge wale read_terminal / read_window_below /
 * drive_preview / annotate_preview / gui_tour — yeh sab
 * gateway ke blocking-prompt bridge se renderer tak
 * round-trip karte hain.
 *
 * Android roop: bridge ek seam hai (`DesktopPaneBridge`) jo
 * wiring app ki apni screens se jod sakta hai. Bridge na ho
 * toh har tool asal wali saaf "sirf app me uplabdh" galti
 * deta hai — koi nakli UI action kabhi nahi hota.
 * read_window_below jaisi cheez (dusri app ki window) Android
 * par hai hi nahi, isliye woh hamesha imaandar galti degi jab
 * tak koi asal bridge na bane.
 */

/**
 * GUI bridge ka callback seam (asal gateway blocking-prompt
 * bridge): har kaam raw JSON text lautata hai, ya jawab na
 * mile toh null (timeout / koi window nahi).
 */
interface DesktopPaneBridge {
    fun readTerminal(window: Map<String, Int>): String?
    fun readPreview(window: Map<String, Int>): String?
    fun readWindowBelow(): String?
    fun actPreview(payload: JsonObject): String?
    fun annotatePreview(payload: JsonObject): String?
    fun tour(payload: JsonObject): String?
}

/** readPane ki ek window entry: (key, raw value, floor). */
class PaneWindowEntry(val key: String, val raw: JsonElement?, val floor: Int)

/** readPane ki chaar galtiyaan (asal errors tuple). */
class PaneErrors(
    val notAvailable: String,
    val notIntegers: String,
    val failPrefix: String,
    val empty: String
)

/**
 * Asal `read_pane` (read_terminal_tool.py): callback na ho
 * toh notAvailable; window values int me badlo (floor ke
 * neeche nahi), kharab ho toh notIntegers; callback fail ho
 * toh failPrefix; khaali jawab ho toh empty; warna jawab ko
 * passthrough_json se aage bhejo.
 */
fun readPane(
    callback: ((Map<String, Int>) -> String?)?,
    window: List<PaneWindowEntry>,
    errors: PaneErrors
): String {
    if (callback == null) return ToolJson.error(errors.notAvailable)
    val kwargs = mutableMapOf<String, Int>()
    for (entry in window) {
        val raw = entry.raw
        if (raw == null || raw is JsonNull) continue
        val coerced = coercePaneInt(raw) ?: return ToolJson.error(errors.notIntegers)
        kwargs[entry.key] = maxOf(entry.floor, coerced)
    }
    val raw = try {
        callback(kwargs)
    } catch (e: Exception) {
        return ToolJson.error("${errors.failPrefix}${e.message ?: e.toString()}")
    }
    if (raw.isNullOrEmpty()) return ToolJson.error(errors.empty)
    return DesktopUi.passthroughJson(raw)
}

/** Python ke int(val) jaisa coercion: number truncate, numeric string parse, warna null. */
private fun coercePaneInt(raw: JsonElement): Int? {
    val primitive = raw as? JsonPrimitive ?: return null
    if (primitive.isString) {
        return primitive.contentOrNull?.trim()?.toIntOrNull()
    }
    val content = primitive.contentOrNull ?: return null
    return content.toDoubleOrNull()?.toInt()
}

/** `focus_pane` — asal focus_pane_tool.py (pane.reveal event). */
class FocusPaneTool : ToolHandler {
    override val name: String = "focus_pane"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val needsSessionId: Boolean = true
    override val description: String =
        "Reveal and focus a Hermes desktop pane when the user asks to see it: " +
            "chat, files, terminal, review (git diff), or sessions. For URLs/" +
            "files use the desktop_preview tool instead."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "pane": {
              "type": "string",
              "enum": ["chat", "files", "terminal", "review", "sessions"],
              "description": "Which pane to reveal."
            }
          },
          "required": ["pane"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val pane = with(ToolJson) { args.string("pane") }?.trim()?.lowercase().orEmpty()
        if (pane !in PANES) {
            return ToolJson.error("pane must be one of: ${PANES.joinToString(", ")}.")
        }
        val sessionId = with(ToolJson) { args.string("session_id") } ?: ""
        return DesktopUi.emitOrError(
            "pane.reveal",
            buildJsonObject { put("pane", pane) },
            "Failed to focus the $pane pane: ",
            "Pane focus is only available in the Hermes app.",
            buildJsonObject {
                put("success", true)
                put("pane", pane)
            },
            sessionId = sessionId
        )
    }

    companion object {
        val PANES: List<String> = listOf("chat", "files", "terminal", "review", "sessions")
    }
}

/** `apply_layout` — asal apply_layout_tool.py (layout.apply event). */
class ApplyLayoutTool : ToolHandler {
    override val name: String = "apply_layout"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val needsSessionId: Boolean = true
    override val description: String =
        "Apply a saved layout preset to the Hermes desktop app when the user " +
            "asks to rearrange the workspace. Built-ins: default (chat + " +
            "sidebars), focus (chat only), terminal-deck, quad; plugin/user " +
            "presets by id. To reveal ONE pane, use focus_pane instead."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "preset": {
              "type": "string",
              "description": "Layout preset id to apply (e.g. 'default', 'focus', 'terminal-deck', 'quad', or a user/plugin preset id)."
            }
          },
          "required": ["preset"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val preset = with(ToolJson) { args.string("preset") }?.trim().orEmpty()
        if (preset.isEmpty()) {
            return ToolJson.error("preset is required — a layout preset id, e.g. 'default' or 'focus'.")
        }
        val sessionId = with(ToolJson) { args.string("session_id") } ?: ""
        return DesktopUi.emitOrError(
            "layout.apply",
            buildJsonObject { put("preset", preset) },
            "Failed to apply layout '$preset': ",
            "Layout apply is only available in the Hermes app.",
            buildJsonObject {
                put("success", true)
                put("preset", preset)
            },
            sessionId = sessionId
        )
    }
}

/**
 * Terminal tab band karne ka sink (asal process_registry ka
 * on_close): sirf tab/view band hota hai, process NAHI marta.
 */
fun interface TerminalTabCloseSink {
    fun onClose(processId: String)
}

/** `close_terminal` — asal close_terminal_tool.py + request_close_terminal. */
class CloseTerminalTool(
    private val closeSink: () -> TerminalTabCloseSink? = { null }
) : ToolHandler {
    override val name: String = "close_terminal"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val description: String =
        "Hide a background process's terminal tab (process keeps running) in " +
            "the Hermes desktop GUI (the tabs mirroring terminal(background=true) runs). " +
            "This does NOT kill the process — it only drops the tab/view; the output " +
            "keeps buffering and the user can reopen it from the status stack. Use it " +
            "to tidy up when a background process's live terminal is no longer worth " +
            "showing. To actually stop the process, use process(action='kill') instead."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "process_id": {
              "type": "string",
              "description": "The background process's session id (from terminal(background=true) output or process(action='list')) whose tab should be closed."
            }
          },
          "required": ["process_id"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val pid = with(ToolJson) { args.string("process_id") }?.trim().orEmpty()
        if (pid.isEmpty()) {
            return ToolJson.error("process_id is required (the background process whose tab to close).")
        }
        return encodeJsonElement(requestCloseTerminal(pid))
    }

    /** Asal ProcessRegistry.request_close_terminal. */
    fun requestCloseTerminal(processId: String): JsonObject {
        val sink = closeSink()
            ?: return buildJsonObject {
                put("status", "error")
                put("error", "close_terminal is only available in the Hermes app.")
            }
        // Session khatm/prune ho chuki ho sakti hai — tab phir
        // bhi band ho sakta hai, isliye missing session galti nahi.
        return try {
            sink.onClose(processId)
            buildJsonObject {
                put("status", "ok")
                put("closed", processId)
                put(
                    "note",
                    "Closed the read-only terminal tab. The process was not killed; " +
                        "its output remains available and the user can reopen the tab " +
                        "from the status stack."
                )
            }
        } catch (e: Exception) {
            buildJsonObject {
                put("status", "error")
                put("error", e.message ?: e.toString())
            }
        }
    }
}

/** `read_terminal` — asal read_terminal_tool.py (bridge read). */
class ReadTerminalTool(
    private val paneBridge: () -> DesktopPaneBridge? = { null }
) : ToolHandler {
    override val name: String = "read_terminal"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val description: String =
        "Read the in-app terminal pane beside this chat. No args = visible " +
            "screen + total_lines; page scrollback with start_line (0 = oldest) " +
            "+ count. JSON: {total_lines, start, end, viewport_rows, cursor_row, " +
            "text}."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "start_line": {
              "type": "integer",
              "description": "0-indexed first line (0 = oldest). Omit for the visible screen."
            },
            "count": {
              "type": "integer",
              "description": "Lines to read from start_line. Defaults to the visible row count."
            }
          }
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val bridge = paneBridge()
        return readPane(
            callback = if (bridge == null) null else { window -> bridge.readTerminal(window) },
            window = listOf(
                PaneWindowEntry("start", args["start_line"], 0),
                PaneWindowEntry("count", args["count"], 1)
            ),
            errors = PaneErrors(
                notAvailable = "read_terminal is only available in the Hermes app.",
                notIntegers = "start_line and count must be integers.",
                failPrefix = "Failed to read terminal: ",
                empty = "No in-app terminal answered: nothing is open, or the bridge timed out. " +
                    "If the terminal pane IS open, the app may be older than this " +
                    "backend — update it and retry."
            )
        )
    }
}

/** `read_window_below` — asal read_window_tool.py (bridge read). */
class ReadWindowBelowTool(
    private val paneBridge: () -> DesktopPaneBridge? = { null }
) : ToolHandler {
    override val name: String = "read_window_below"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val description: String =
        "Identify the app window directly behind the Hermes desktop window " +
            "(what the user is working in). JSON: {window: {app, title, bounds, " +
            "id}, frontmost, platform}. title may be empty when the OS withholds " +
            "it (noted in `note`); where windows cannot be enumerated at all, " +
            "{error, platform} says what would fix it — relay that instead of " +
            "retrying. Metadata only; never captures pixels."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {}
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val bridge = paneBridge()
        return readPane(
            callback = if (bridge == null) null else { _ -> bridge.readWindowBelow() },
            window = emptyList(),
            errors = PaneErrors(
                notAvailable = "read_window_below is only available in the Hermes app.",
                notIntegers = "",
                failPrefix = "Failed to read the window below: ",
                empty = "Could not determine the window underneath (the app did " +
                    "not answer, or window enumeration is unavailable on this system)."
            )
        )
    }
}

/** `drive_preview` — asal drive_preview_tool.py (bridge act). */
class DrivePreviewTool(
    private val paneBridge: () -> DesktopPaneBridge? = { null }
) : ToolHandler {
    override val name: String = "drive_preview"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val description: String =
        "Use the web page open in the desktop preview pane (the one " +
            "`desktop_preview` opens): log in, fill forms, click through flows. ALWAYS " +
            "start with action='elements' — it inventories clickable/typable " +
            "things as refs ('btn-sign-in') with role/label/value; act by ref, " +
            "not guessed selectors. Refs survive re-renders and only die on " +
            "navigation (you'll be told they're stale — call elements again). " +
            "After the first full inventory, actions answer with a DELTA: " +
            "'added' in full, 'changed' as ref + moved fields, 'removed'/" +
            "'rebound' as ref lists ('rebound' needs nothing from you — the ref " +
            "already follows the rebuilt element). Anything unmentioned is " +
            "unchanged; do not re-read to check. Input is real (pointer travels, " +
            "hover menus open). Actions: elements, click, hover (park the " +
            "pointer — opens dropdowns before clicking in), type (submit=true " +
            "also presses Enter), scroll, press, strobe (visual flourish only — " +
            "one call runs a multi-second burst; never loop it), back/forward/" +
            "reload. Moves draw live and fade; annotate_preview leaves a lasting " +
            "mark. A printable press on body/html is refused unless allow_shortcut " +
            "is true. Page text only: desktop_preview action=read. Separate automated " +
            "browser: browser_* tools."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["elements", "click", "hover", "type", "scroll", "press", "strobe", "back", "forward", "reload"],
              "description": "Start with 'elements'."
            },
            "ref": {
              "type": "string",
              "description": "Element ref from an earlier elements call."
            },
            "selector": {
              "type": "string",
              "description": "CSS selector fallback. Prefer ref."
            },
            "text": {"type": "string", "description": "type: the text."},
            "submit": {
              "type": "boolean",
              "description": "type: press Enter + submit the form after."
            },
            "key": {
              "type": "string",
              "description": "press: key name ('Enter', 'Escape', 'ArrowDown')."
            },
            "allow_shortcut": {
              "type": "boolean",
              "description": "press: allow a printable key on body/html. Off by default."
            },
            "amount": {
              "type": "integer",
              "description": "scroll: pixels (negative = up; default ~one screen)."
            },
            "to": {
              "type": "string",
              "enum": ["top", "bottom"],
              "description": "scroll: jump to top/bottom instead."
            },
            "max": {
              "type": "integer",
              "description": "elements: cap the inventory."
            },
            "full": {
              "type": "boolean",
              "description": "elements: full re-read instead of a delta. Rarely needed."
            }
          },
          "required": ["action"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val bridge = paneBridge()
            ?: return ToolJson.error("drive_preview is only available in the Hermes app.")
        val verb = with(ToolJson) { args.string("action") }?.trim()?.lowercase().orEmpty()
        if (verb !in ACTIONS) {
            return ToolJson.error("action must be one of: ${ACTIONS.joinToString(", ")}.")
        }
        val ref = with(ToolJson) { args.string("ref") }
        val selector = with(ToolJson) { args.string("selector") }
        val text = with(ToolJson) { args.string("text") }
        val key = with(ToolJson) { args.string("key") }
        if (verb in NEEDS_TARGET && ref.isNullOrEmpty() && selector.isNullOrEmpty()) {
            return ToolJson.error(
                "$verb needs a ref from action='elements' (e.g. 'btn-sign-in') or a CSS selector."
            )
        }
        if (verb == "type" && text == null) {
            return ToolJson.error("type needs the text to enter.")
        }
        if (verb == "press" && key.isNullOrEmpty()) {
            return ToolJson.error("press needs a key, e.g. 'Enter' or 'Escape'.")
        }
        val to = with(ToolJson) { args.string("to") }
        if (to != null && to !in SCROLL_TO) {
            return ToolJson.error("to must be one of: ${SCROLL_TO.joinToString(", ")}.")
        }
        val amount: Int?
        val limit: Int?
        try {
            amount = optionalInt(args["amount"])
            limit = optionalInt(args["max"])
        } catch (e: IllegalArgumentException) {
            return ToolJson.error("amount and max must be integers.")
        }
        val payload = buildJsonObject {
            put("action", verb)
            if (ref != null) put("ref", ref)
            if (selector != null) put("selector", selector)
            if (text != null) put("text", text)
            if (key != null) put("key", key)
            val submit = args["submit"]
            if (submit != null && submit !is JsonNull) put("submit", submit)
            val full = args["full"]
            if (full != null && full !is JsonNull) put("full", full)
            if (to != null) put("to", to)
            val allowShortcut = args["allow_shortcut"]
            if (allowShortcut != null && allowShortcut !is JsonNull) put("allow_shortcut", allowShortcut)
            if (amount != null) put("amount", amount)
            if (limit != null) put("max", limit)
        }
        val raw = try {
            bridge.actPreview(payload)
        } catch (e: Exception) {
            return ToolJson.error("Failed to act on the in-app browser: ${e.message ?: e.toString()}")
        }
        if (raw.isNullOrEmpty()) {
            return ToolJson.error(
                "No GUI window answered with a page: no preview tab is open. " +
                    "Open a page with desktop_preview first. If the pane IS open, the app " +
                    "may be older than this backend — its bridge-unavailable error names that case."
            )
        }
        return DesktopUi.passthroughJson(raw)
    }

    /** Asal int(val) coercion: absent/JsonNull -> null; kharab -> exception. */
    private fun optionalInt(raw: JsonElement?): Int? {
        if (raw == null || raw is JsonNull) return null
        return coercePaneInt(raw) ?: throw IllegalArgumentException("not an integer")
    }

    companion object {
        val ACTIONS: List<String> = listOf(
            "elements", "click", "hover", "type", "scroll", "press",
            "strobe", "back", "forward", "reload"
        )
        val SCROLL_TO: List<String> = listOf("top", "bottom")
        val NEEDS_TARGET: Set<String> = setOf("click", "hover", "type", "press")
    }
}

/** `annotate_preview` — asal annotate_preview_tool.py (bridge act). */
class AnnotatePreviewTool(
    private val paneBridge: () -> DesktopPaneBridge? = { null }
) : ToolHandler {
    override val name: String = "annotate_preview"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val description: String =
        "Highlight elements on the preview-pane page, lastingly (drive_preview's own " +
            "marks fade; annotations stay until removed) — point at findings, " +
            "flag what you're about to change, keep your place. Use the refs " +
            "from drive_preview action='elements'. add: outline one element " +
            "(optional short label — a word or two, drawn on the page). hold: " +
            "freeze the whole visible field, every element outlined and named. " +
            "remove/clear: take one/all down. Marks follow their element on " +
            "scroll; navigation clears them."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["add", "hold", "remove", "clear"],
              "description": "Defaults to 'add'."
            },
            "ref": {
              "type": "string",
              "description": "Ref from drive_preview elements."
            },
            "selector": {
              "type": "string",
              "description": "CSS selector fallback. Prefer ref."
            },
            "label": {
              "type": "string",
              "description": "Optional caption, e.g. 'cheapest'."
            }
          },
          "required": []
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val bridge = paneBridge()
            ?: return ToolJson.error("annotate_preview is only available in the Hermes app.")
        val verb = with(ToolJson) { args.string("action") }?.trim()?.lowercase()?.ifEmpty { "add" } ?: "add"
        if (verb !in ACTIONS) {
            return ToolJson.error("action must be one of: ${ACTIONS.joinToString(", ")}.")
        }
        val ref = with(ToolJson) { args.string("ref") }
        val selector = with(ToolJson) { args.string("selector") }
        val label = with(ToolJson) { args.string("label") }
        if ((verb == "add" || verb == "remove") && ref.isNullOrEmpty() && selector.isNullOrEmpty()) {
            return ToolJson.error(
                "$verb needs a ref from drive_preview action='elements' (e.g. 'btn-sign-in') or a CSS selector."
            )
        }
        val targeted = verb != "clear" && verb != "hold"
        val payload = buildJsonObject {
            put("action", WIRE.getValue(verb))
            if (targeted && ref != null) put("ref", ref)
            if (targeted && selector != null) put("selector", selector)
            if (label != null) put("text", label)
        }
        val raw = try {
            bridge.annotatePreview(payload)
        } catch (e: Exception) {
            return ToolJson.error("Failed to annotate the in-app browser: ${e.message ?: e.toString()}")
        }
        if (raw.isNullOrEmpty()) {
            return ToolJson.error(
                "No GUI window answered with a page: no preview tab is open. " +
                    "Open a page with desktop_preview first. If the pane IS open, the app " +
                    "may be older than this backend — its bridge-unavailable error names that case."
            )
        }
        return DesktopUi.passthroughJson(raw)
    }

    companion object {
        val ACTIONS: List<String> = listOf("add", "hold", "remove", "clear")

        /** Renderer verbs; `clear` = unpin bina target ke (saare). */
        val WIRE: Map<String, String> = mapOf(
            "add" to "pin", "hold" to "hold", "remove" to "unpin", "clear" to "unpin"
        )
    }
}

/** `gui_tour` — asal tour_tool.py (bridge request; check_fn = display.in_app_tours). */
class GuiTourTool(
    private val paneBridge: () -> DesktopPaneBridge? = { null },
    private val displayValue: (String) -> Boolean? = { null }
) : ToolHandler {
    override val name: String = "gui_tour"
    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)
    override val description: String =
        "Guided tour in the desktop GUI: dim the screen, highlight an " +
            "element, attach a titled popover. Surfaces: 'app' (Hermes itself) " +
            "or 'preview' (the page in the preview pane). A general look around " +
            "the app is ONE call: action='start' with no steps runs the app's " +
            "built-in tour (preset 'quick' or 'full', default full). For a " +
            "custom tour, call action='targets' first — prefer targets marked " +
            "stable:true (their selectors survive re-renders); re-scan if one " +
            "stops matching. Then narrate with action='show' (one highlight per " +
            "call, replaces the last — pair each with a chat message) or hand " +
            "over with action='start' + steps (user gets Next/Prev; " +
            "'next'/'prev' also page it). 'stop' clears. Use for " +
            "how-does-X-work / where-is-Y walkthroughs."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["targets", "show", "start", "next", "prev", "stop"],
              "description": "start alone runs the built-in tour; targets first for custom steps."
            },
            "surface": {
              "type": "string",
              "enum": ["app", "preview"],
              "description": "'app' (default) or 'preview'."
            },
            "selector": {
              "type": "string",
              "description": "show: selector from targets (prefer stable). Omit = centered narration."
            },
            "title": {"type": "string", "description": "show: popover title."},
            "text": {"type": "string", "description": "show: popover body."},
            "side": {
              "type": "string",
              "enum": ["top", "right", "bottom", "left"],
              "description": "show: popover side; omit to auto-place."
            },
            "steps": {
              "type": "array",
              "items": {
                "type": "object",
                "properties": {
                  "selector": {
                    "type": "string",
                    "description": "Element to highlight; omit = centered narration."
                  },
                  "title": {"type": "string", "description": "Popover title."},
                  "text": {"type": "string", "description": "Popover body."},
                  "side": {
                    "type": "string",
                    "enum": ["top", "right", "bottom", "left"],
                    "description": "Popover side; omit to auto-place."
                  }
                }
              },
              "description": "start: ordered steps; omit for the built-in tour."
            },
            "preset": {
              "type": "string",
              "enum": ["quick", "full"],
              "description": "start without steps: 'quick' (four essentials) or 'full'."
            },
            "step_index": {
              "type": "integer",
              "description": "start: 0-indexed first step."
            }
          },
          "required": ["action"]
        }
        """.trimIndent()

    /** Asal check_tours_enabled: display.in_app_tours, default on. */
    override fun isAvailable(): Boolean =
        DesktopUi.userEnabled("in_app_tours", default = true, displayValue = displayValue)

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val bridge = paneBridge()
            ?: return ToolJson.error("tour is only available in the Hermes app.")
        val verb = with(ToolJson) { args.string("action") }?.trim()?.lowercase().orEmpty()
        if (verb !in ACTIONS) {
            return ToolJson.error("action must be one of: ${ACTIONS.joinToString(", ")}.")
        }
        val surface = with(ToolJson) { args.string("surface") }?.trim()?.lowercase()?.ifEmpty { "app" } ?: "app"
        if (surface !in SURFACES) {
            return ToolJson.error("surface must be one of: ${SURFACES.joinToString(", ")}.")
        }
        val side = with(ToolJson) { args.string("side") }
        if (side != null && side !in SIDES) {
            return ToolJson.error("side must be one of: ${SIDES.joinToString(", ")}.")
        }
        val preset = with(ToolJson) { args.string("preset") }
        if (preset != null && preset !in PRESETS) {
            return ToolJson.error("preset must be one of: ${PRESETS.joinToString(", ")}.")
        }
        val stepsElement = args["steps"]?.takeIf { it !is JsonNull }
        if (preset != null && stepsElement != null) {
            return ToolJson.error("preset picks a built-in tour; pass steps or preset, not both.")
        }
        val selector = with(ToolJson) { args.string("selector") }
        val title = with(ToolJson) { args.string("title") }
        val text = with(ToolJson) { args.string("text") }
        // Har highlighted pal ko kuch dikhana ya kuch kehna chahiye.
        if (verb == "show" && selector.isNullOrEmpty() && title.isNullOrEmpty() && text.isNullOrEmpty()) {
            return ToolJson.error("show needs a selector (and/or title/text for the popover).")
        }
        // Steps bina start = app ki built-in tour, sirf app surface par.
        if (verb == "start" && stepsElement == null && surface != "app") {
            return ToolJson.error("The built-in tour runs on surface='app'; pass steps for a preview tour.")
        }
        var steps: JsonArray? = null
        if (verb == "start" && stepsElement != null) {
            val array = stepsElement as? JsonArray
            if (array == null || array.isEmpty()) {
                return ToolJson.error(
                    "start needs a non-empty steps array, or no steps for the built-in tour."
                )
            }
            for ((index, step) in array.withIndex()) {
                val stepObject = step as? JsonObject
                    ?: return ToolJson.error("steps[$index] must be an object.")
                val hasContent = listOf("selector", "title", "text").any { field ->
                    (stepObject[field] as? JsonPrimitive)?.contentOrNull?.isNotEmpty() == true
                }
                if (!hasContent) {
                    return ToolJson.error("steps[$index] needs a selector and/or title/text.")
                }
            }
            steps = array
        }
        val stepIndex = with(ToolJson) { args.int("step_index") }
        val payload = buildJsonObject {
            put("action", verb)
            put("surface", surface)
            if (selector != null) put("selector", selector)
            if (title != null) put("title", title)
            if (text != null) put("text", text)
            if (side != null) put("side", side)
            if (steps != null) put("steps", steps)
            if (stepIndex != null) put("step_index", stepIndex)
            if (preset != null) put("preset", preset)
        }
        val raw = try {
            bridge.tour(payload)
        } catch (e: Exception) {
            return ToolJson.error("Tour action failed: ${e.message ?: e.toString()}")
        }
        if (raw.isNullOrEmpty()) {
            return ToolJson.error(
                "The tour request timed out, or no GUI window answered. " +
                    "For surface='preview' open a page in the preview pane first."
            )
        }
        return DesktopUi.passthroughJson(raw)
    }

    companion object {
        val ACTIONS: List<String> = listOf("targets", "show", "start", "next", "prev", "stop")
        val SURFACES: List<String> = listOf("app", "preview")
        val SIDES: List<String> = listOf("top", "right", "bottom", "left")
        val PRESETS: List<String> = listOf("quick", "full")
    }
}
