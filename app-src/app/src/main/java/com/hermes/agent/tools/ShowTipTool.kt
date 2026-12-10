package com.hermes.agent.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `show_tip` — PARITY_LIST §6 (setup/tour/tip line).
 *
 * Asal roop: `tools/tip_tool.py` — app ke kisi hisse ki ore
 * ishara karke ek chhota tip bubble dikhana (selector + text,
 * vaikalpik title aur side). Fire-and-forget: event
 * `tip.show` app ki ore jata hai (asal desktop_ui.emit),
 * natija sirf {success, selector} hai.
 *
 * Android roop: event [DesktopUi] bridge se jata hai — wahi
 * seam jo GuiTourTool ke `tour.show` ke liye hai. Bridge
 * bandha hi na ho toh asal wali saaf galti ("only available
 * in the Hermes app" — Android roop me shabd badla hai,
 * asal: "Hermes desktop app") — nakli tip kabhi "dikha"
 * nahi mana jata.
 *
 * Uplabdhata (asal check_fn): `display.in_app_tips` config —
 * default on; user Settings se band kare toh tool gayab.
 */
class ShowTipTool(
    private val displayValue: (String) -> Boolean? = { null }
) : ToolHandler {

    override val name: String = "show_tip"

    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)

    override val needsSessionId: Boolean = true

    override val description: String =
        "Point at one part of the Hermes app with a small tip bubble. `selector` " +
            "names the part (call tour(action='targets') for the list); `text` is " +
            "the one line the bubble says; `title` is an optional short heading; " +
            "`side` places the bubble: top, right, bottom or left. Fire-and-forget: " +
            "the tip shows beside whatever you say next, so keep that reply short " +
            "and do not repeat the tip in it."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "text": {"type": "string", "description": "The one line the tip bubble says."},
            "selector": {"type": "string", "description": "The part to point at, from tour(action='targets')."},
            "title": {"type": "string", "description": "Optional short heading above the text."},
            "side": {"type": "string", "enum": ["top", "right", "bottom", "left"], "description": "Which side of the part the bubble sits on."}
          },
          "required": ["text", "selector"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean =
        DesktopUi.userEnabled("in_app_tips", default = true, displayValue = displayValue)

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val text = with(ToolJson) { args.string("text") }?.trim().orEmpty()
        if (text.isEmpty()) {
            return ToolJson.error("tip needs text — the one line the bubble says.")
        }
        val selector = with(ToolJson) { args.string("selector") }?.trim().orEmpty()
        if (selector.isEmpty()) {
            return ToolJson.error(
                "tip needs a selector to point at. Call tour(action='targets') for the parts you can point at."
            )
        }
        val side = with(ToolJson) { args.string("side") }?.trim()?.takeIf { it.isNotEmpty() }
        if (side != null && side !in SIDES) {
            return ToolJson.error("side must be one of: top, right, bottom, left.")
        }
        val title = with(ToolJson) { args.string("title") }?.trim()?.takeIf { it.isNotEmpty() }
        val sessionId = with(ToolJson) { args.string("session_id") }
        val payload = buildJsonObject {
            put("selector", selector)
            put("text", text)
            if (title != null) put("title", title)
            if (side != null) put("side", side)
        }
        return DesktopUi.emitOrError(
            event = "tip.show",
            payload = payload,
            failPrefix = "",
            notAvailable = "tip is only available in the Hermes app.",
            result = buildJsonObject {
                put("success", true)
                put("selector", selector)
            },
            sessionId = sessionId ?: ""
        )
    }

    companion object {
        /** Bubble ki ore (asal SIDES, hu-ba-hu). */
        val SIDES: Set<String> = setOf("top", "right", "bottom", "left")
    }
}
