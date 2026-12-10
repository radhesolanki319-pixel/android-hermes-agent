package com.hermes.agent.tools.computeruse

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `computer_use` tool — asal `tools/computer_use/tool.py` +
 * `schema.py` ka Android roop.
 *
 * Asal tool cua-driver se desktop (macOS/Windows/Linux) chalata
 * hai. Android par desktop hai hi nahi, isliye yahi action
 * vocabulary phone ki apni screen par chalti hai
 * (AccessibilityService: UI tree + gestures; screenshot:
 * MediaProjection / accessibility takeScreenshot). Jo cheez
 * Android par ho hi nahi sakti (desktop app, right/middle click,
 * modifier ke saath tap), woh saaf `unsupported_action` galti
 * deti hai — nakli kamyabi kabhi nahi.
 *
 * Suraksha ka kram asal jaisa hi hai:
 * 1. Hard-block (khatarnak key combo / type pattern) — anumati se
 *    pehle, hamesha mana.
 * 2. Anumati — har input action destructive hai; scope key
 *    `cua:<action>:<mode>` hai (foreground grant background ko
 *    cover nahi karta). Koi anumati dene wala na bandha ho toh
 *    fail-closed: kaam nahi hoga.
 * 3. Dispatch — backend ke paas; `app=` sticky target se alag ho
 *    toh input mana (galat window me type hone se bachav).
 *
 * Natija asal aakriti me: text natije JSON string; capture ka
 * payload mode/width/height/elements/summary wala; action ka
 * payload ok/action/verdict wala. App ka agent loop multimodal
 * tool result nahi leta, isliye screenshot hamesha file me save
 * hokar `screenshot_path` ke roop me jata hai (asal text path
 * bhi yahi karta hai).
 */

/** Anumati dene wala seam — asal `set_approval_callback` ka roop. */
interface ComputerUseApproval {
    /**
     * Ek scope ke liye anumati maango. Natija asal choice shabdon
     * me: "once" | "session" | "always" | "deny" | "timeout".
     */
    suspend fun request(sessionId: String, scopeKey: String, description: String): String
}

class ComputerUseTool(
    private val backend: ComputerUseBackend,
    private val filesDir: File,
    private val approval: ComputerUseApproval? = null
) {
    companion object {
        /** Ek capture me zyada se zyada itne elements model ko jayenge (asal cap). */
        const val MAX_ELEMENTS = 100

        /** Element label ki seema (asal `_MAX_ELEMENT_LABEL_CHARS`). */
        const val MAX_ELEMENT_LABEL_CHARS = 120

        /** Isse chhoti image provider ko nahi bhejni (asal seema 8). */
        const val MIN_PROVIDER_IMAGE_DIMENSION = 8

        /** Screenshot/element cache files ki zyada se zyada ginati (asal 20). */
        const val MAX_CACHE_FILES = 20

        /** Ek hi screen ki image kitni baar lagatar chhodi ja sakti hai (asal streak cap). */
        const val SCREENSHOT_DEDUP_MAX_STREAK = 2
    }

    /** Session ke liye approve hue scope keys (asal shared approval store ka session hissa). */
    private val sessionGrants = ConcurrentHashMap<String, MutableSet<String>>()

    /** Hamesha ke liye approve hue scope keys. */
    private val permanentGrants: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Screenshot dedup ki halat: sessionId -> (digest, target, streak). */
    private val dedupLock = Any()
    private val dedupState = HashMap<String, Triple<String, Pair<String, String>, Int>>()

    val computerUse: ToolHandler = object : ToolHandler {
        override val name: String = "computer_use"
        override val description: String = COMPUTER_USE_DESCRIPTION
        override val schemaJson: String = COMPUTER_USE_SCHEMA_JSON
        override val toolsets: Set<String> = setOf(Toolsets.COMPUTER_USE)

        /** Dispatch args me session_id jodta hai (dedup + anumati grants session par bandhe hain). */
        override val needsSessionId: Boolean = true

        /** Asal check_fn: backend uplabdh ho tabhi tool dikhega. */
        override fun isAvailable(): Boolean = backend.isAvailable()

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            handle(argsJson)
        }
    }

    /** Registry me darj karne ke liye. */
    fun all(): List<ToolHandler> = listOf(computerUse)

    // ------------------------------------------------------------------
    // Entry — asal `handle_computer_use` ka kram
    // ------------------------------------------------------------------

    private suspend fun handle(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim()?.lowercase().orEmpty()
        if (action.isEmpty()) {
            return cuErrorJson("missing `action`")
        }
        val sessionId = with(ToolJson) { args.string("session_id") } ?: ""

        rejectUnsafe(action, args)?.let { return it }

        val scopes = mutableListOf<String>()
        if (action in ACTIONS && DESTRUCTIVE_ACTIONS.contains(action)) scopes += action
        val bringToFront = with(ToolJson) { args.bool("bring_to_front") }
        val raiseWindow = with(ToolJson) { args.bool("raise_window") }
        if (bringToFront || (action == "focus_app" && raiseWindow)) scopes += "bring_to_front"
        for (scope in scopes) {
            requestApproval(scope, args, sessionId)?.let { return it }
        }
        return dispatch(action, args, sessionId)
    }

    // ------------------------------------------------------------------
    // Hard-block — asal `_reject_unsafe` (anumati se PEHLE chalta hai)
    // ------------------------------------------------------------------

    private fun rejectUnsafe(action: String, args: JsonObject): String? {
        if (action == "type") {
            val text = with(ToolJson) { args.string("text") } ?: ""
            val hit = BLOCKED_TYPE_PATTERNS.firstOrNull { it.containsMatchIn(text) }
            if (hit != null) {
                return buildJsonString {
                    put("error", "blocked pattern in type text: ${hit.pattern}")
                    put("hint", "Dangerous shell patterns cannot be typed via computer_use.")
                }
            }
        }
        if (action == "key") {
            val keys = with(ToolJson) { args.string("keys") } ?: ""
            val canon = canonKeyCombo(keys)
            val blocked = BLOCKED_KEY_COMBOS.firstOrNull { canon.containsAll(it) }
            if (blocked != null) {
                return buildJsonString {
                    put("error", "blocked key combo: ${blocked.sorted()}")
                    put("hint", "Destructive system shortcuts are hard-blocked.")
                }
            }
        }
        val bringToFront = with(ToolJson) { args.bool("bring_to_front") }
        val deliveryMode = with(ToolJson) { args.string("delivery_mode") }
        if (bringToFront && deliveryMode != "foreground") {
            return buildJsonString {
                put("error", "bring_to_front requires delivery_mode='foreground'")
                put("code", "bring_to_front_requires_foreground")
            }
        }
        return null
    }

    /** Asal `_canon_key_combo`: "+" aur "-" dono par todo, alias lagao. */
    private fun canonKeyCombo(keys: String): Set<String> =
        keys.split(Regex("""\s*[+\-]\s*"""))
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .map { KEY_ALIASES[it] ?: it }
            .toSet()

    // ------------------------------------------------------------------
    // Anumati — asal `_request_approval`
    // ------------------------------------------------------------------

    /** Null = anumati mil gayi; warna model ko dene wali galti JSON. */
    private suspend fun requestApproval(scopeAction: String, args: JsonObject, sessionId: String): String? {
        val deliveryMode = with(ToolJson) { args.string("delivery_mode") }
        val mode = if (deliveryMode == "foreground") "foreground" else "background"
        val scopeKey = "cua:$scopeAction:$mode"
        if (permanentGrants.contains(scopeKey)) return null
        if (sessionGrants[sessionId]?.contains(scopeKey) == true) return null

        val gate = approval ?: return buildJsonString {
            put(
                "error",
                "BLOCKED: computer_use `$scopeAction` requires approval but no interactive user or " +
                    "gateway is present to approve it."
            )
            put("action", scopeAction)
        }
        val description = "Allow computer_use to perform `$scopeAction`?"
        return when (gate.request(sessionId, scopeKey, description)) {
            "once" -> null
            "session" -> {
                sessionGrants.getOrPut(sessionId) { ConcurrentHashMap.newKeySet() }.add(scopeKey)
                null
            }
            "always" -> {
                permanentGrants.add(scopeKey)
                null
            }
            else -> buildJsonString {
                put("error", "denied by user")
                put("action", scopeAction)
            }
        }
    }

    /** Anumati wale prompt ke liye ek-line saransh — asal `_summarize_action`. */
    fun summarizeAction(action: String, args: JsonObject): String {
        val fg = if (with(ToolJson) { args.string("delivery_mode") } == "foreground") {
            " [FOREGROUND — briefly raises the window / changes focus]"
        } else {
            ""
        }
        return when (action) {
            "click", "double_click", "right_click", "middle_click" -> {
                val element = with(ToolJson) { args.int("element") }
                val coordinate = coordinateArg(args)
                val where = when {
                    element != null -> " element #$element"
                    coordinate != null -> " at $coordinate"
                    else -> ""
                }
                "$action$where$fg"
            }
            "drag" -> {
                val from = with(ToolJson) { args.int("from_element") }?.toString()
                    ?: coordinateArg(args, "from_coordinate") ?: "?"
                val to = with(ToolJson) { args.int("to_element") }?.toString()
                    ?: coordinateArg(args, "to_coordinate") ?: "?"
                "drag $from → $to$fg"
            }
            "scroll" -> {
                val direction = with(ToolJson) { args.string("direction") } ?: "?"
                val amount = with(ToolJson) { args.int("amount") } ?: 3
                "scroll $direction x$amount$fg"
            }
            "type" -> {
                val text = with(ToolJson) { args.string("text") } ?: ""
                "type '${text.take(60)}'" + (if (text.length > 60) "..." else "") + fg
            }
            "key" -> "key '${with(ToolJson) { args.string("keys") } ?: ""}'$fg"
            "focus_app" -> {
                val app = with(ToolJson) { args.string("app") } ?: ""
                "focus '$app'" + (if (with(ToolJson) { args.bool("raise_window") }) " (raise)" else "") + fg
            }
            else -> action + fg
        }
    }

    // ------------------------------------------------------------------
    // Dispatch — asal `_dispatch` + `_ACTIONS`
    // ------------------------------------------------------------------

    private suspend fun dispatch(action: String, args: JsonObject, sessionId: String): String {
        if (action !in ACTIONS) {
            val hint = ACTION_SUGGESTIONS[action]
            return cuErrorJson(
                "unknown action '$action'" +
                    (if (hint != null) " — did you mean '$hint'? See the action enum in the tool schema." else "")
            )
        }
        // Input actions sticky target par jate hain; `app=` sirf
        // capture/focus_app ka target hai. Saaf alag ho toh mana —
        // galat window me input jaane se bachav (asal guard).
        if (action in INPUT_ACTIONS) {
            inputTargetMismatch(args)?.let { return it }
        }
        val deliveryMode = with(ToolJson) { args.string("delivery_mode") }
        return when (action) {
            "capture" -> doCapture(args, sessionId)
            "click" -> actionResponse(
                backend.click(
                    element = with(ToolJson) { args.int("element") },
                    x = clickXy(args)?.first, y = clickXy(args)?.second,
                    button = with(ToolJson) { args.string("button") } ?: "left",
                    clickCount = 1, modifiers = modifiersArg(args)
                ).withDelivery(deliveryMode), args, sessionId
            )
            "double_click" -> actionResponse(
                backend.click(
                    element = with(ToolJson) { args.int("element") },
                    x = clickXy(args)?.first, y = clickXy(args)?.second,
                    button = with(ToolJson) { args.string("button") } ?: "left",
                    clickCount = 2, modifiers = modifiersArg(args)
                ).withDelivery(deliveryMode), args, sessionId
            )
            "right_click" -> actionResponse(
                backend.click(
                    element = with(ToolJson) { args.int("element") },
                    x = clickXy(args)?.first, y = clickXy(args)?.second,
                    button = "right", clickCount = 1, modifiers = modifiersArg(args)
                ).withDelivery(deliveryMode), args, sessionId
            )
            "middle_click" -> actionResponse(
                backend.click(
                    element = with(ToolJson) { args.int("element") },
                    x = clickXy(args)?.first, y = clickXy(args)?.second,
                    button = "middle", clickCount = 1, modifiers = modifiersArg(args)
                ).withDelivery(deliveryMode), args, sessionId
            )
            "drag" -> {
                val fromElement = with(ToolJson) { args.int("from_element") }
                val toElement = with(ToolJson) { args.int("to_element") }
                val fromCoord = pairArg(args, "from_coordinate")
                val toCoord = pairArg(args, "to_coordinate")
                if ((fromElement == null || toElement == null) && (fromCoord == null || toCoord == null)) {
                    cuErrorJson("drag requires from_coordinate/to_coordinate or from_element/to_element")
                } else {
                    actionResponse(
                        backend.drag(
                            fromElement = fromElement, toElement = toElement,
                            fromXy = fromCoord, toXy = toCoord,
                            button = with(ToolJson) { args.string("button") } ?: "left",
                            modifiers = modifiersArg(args)
                        ).withDelivery(deliveryMode), args, sessionId
                    )
                }
            }
            "scroll" -> actionResponse(
                backend.scroll(
                    direction = with(ToolJson) { args.string("direction") } ?: "down",
                    amount = with(ToolJson) { args.int("amount") } ?: 3,
                    element = with(ToolJson) { args.int("element") },
                    x = scrollXy(args)?.first, y = scrollXy(args)?.second,
                    modifiers = modifiersArg(args)
                ).withDelivery(deliveryMode), args, sessionId
            )
            "type" -> actionResponse(
                backend.typeText(with(ToolJson) { args.string("text") } ?: "")
                    .withDelivery(deliveryMode), args, sessionId
            )
            "key" -> actionResponse(
                backend.key(with(ToolJson) { args.string("keys") } ?: "")
                    .withDelivery(deliveryMode), args, sessionId
            )
            "set_value" -> {
                val value = with(ToolJson) { args.string("value") }
                if (value == null) {
                    cuErrorJson("set_value requires `value`")
                } else {
                    actionResponse(
                        backend.setValue(value, with(ToolJson) { args.int("element") }),
                        args, sessionId
                    )
                }
            }
            "focus_app" -> {
                val app = with(ToolJson) { args.string("app") }
                if (app.isNullOrBlank()) {
                    cuErrorJson("focus_app requires `app`")
                } else {
                    actionResponse(
                        backend.focusApp(app, with(ToolJson) { args.bool("raise_window") }),
                        args, sessionId
                    )
                }
            }
            "wait" -> actionPayloadJson(backend.wait(with(ToolJson) { args.double("seconds") } ?: 1.0))
            "list_apps" -> {
                val apps = backend.listApps()
                buildJsonString {
                    put("apps", buildJsonArray {
                        for (app in apps) {
                            add(buildJsonObject {
                                put("name", app.name)
                                put("package", app.packageName)
                                put("windows", app.windowCount)
                                put("active", app.active)
                            })
                        }
                    })
                    put("count", apps.size)
                }
            }
            "list_windows" -> {
                val windows = backend.listWindows()
                buildJsonString {
                    put("windows", buildJsonArray {
                        for (w in windows) {
                            add(buildJsonObject {
                                put("id", w.id)
                                put("package", w.packageName)
                                put("title", w.title)
                                if (w.bounds != null && !CuRect.isUnknown(w.bounds)) {
                                    put("bounds", buildJsonArray { w.bounds.toList().forEach { add(JsonPrimitive(it)) } })
                                } else {
                                    put("bounds", JsonNull)
                                }
                                put("active", w.active)
                                put("focused", w.focused)
                            })
                        }
                    })
                    put("count", windows.size)
                }
            }
            else -> cuErrorJson("unknown action '$action'")
        }
    }

    /** Sticky target se saaf alag `app=` par input mana — asal `_input_target_mismatch` guard. */
    private fun inputTargetMismatch(args: JsonObject): String? {
        val requested = with(ToolJson) { args.string("app") }?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val current = backend.lastTargetApp?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val wantedLower = requested.lowercase()
        val currentLower = current.lowercase()
        if (wantedLower in currentLower || currentLower in wantedLower) return null
        return buildJsonString {
            put("ok", false)
            put("action", with(ToolJson) { args.string("action") } ?: "")
            put("code", "input_target_mismatch")
            put(
                "error",
                "input would go to the current target '$current', not '$requested' " +
                    "— input actions always hit the sticky target from the last capture/focus_app. " +
                    "Call capture(app='$requested') or focus_app first, then retry."
            )
        }
    }

    // ------------------------------------------------------------------
    // Capture — asal `_do_capture` + `_capture_response` (text path)
    // ------------------------------------------------------------------

    private suspend fun doCapture(args: JsonObject, sessionId: String): String {
        val mode = with(ToolJson) { args.string("mode") } ?: "som"
        if (mode !in setOf("som", "vision", "ax")) {
            return cuErrorJson("bad mode '$mode'; use som|vision|ax")
        }
        if (with(ToolJson) { args.int("pid") } != null) {
            return buildJsonString {
                put("error", "pid targeting is not available on Android — target by app (package name or app label) instead")
                put("code", "unsupported_target")
            }
        }
        val cap = backend.capture(
            mode = mode,
            app = with(ToolJson) { args.string("app") },
            windowId = with(ToolJson) { args.int("window_id") }
        )
        return captureResponseJson(cap, sessionId)
    }

    /**
     * Capture ka text payload. App ka loop multimodal natija nahi
     * leta, isliye image hamesha file me jaakar `screenshot_path`
     * banti hai — asal text path bhi yahi karta hai.
     */
    private fun captureResponseJson(cap: CaptureResult, sessionId: String): String {
        val visible = cap.elements.take(MAX_ELEMENTS)
        val dims = cap.pngBytes?.let { imageDimensionsFromBytes(it) }
        val width = dims?.first ?: cap.width
        val height = dims?.second ?: cap.height
        val (boundsScale, boundsNote) = boundsHints(visible, width, height)
        val lostDetail = cap.elements.size > visible.size ||
            visible.any { it.label.length > MAX_ELEMENT_LABEL_CHARS }
        val elementsFile = if (lostDetail) spillElementsToFile(cap) else null
        val tooSmall = dims != null && minOf(dims.first, dims.second) < MIN_PROVIDER_IMAGE_DIMENSION
        val hasImage = cap.pngBytes != null && cap.mode != "ax" && !tooSmall

        val notes = mutableListOf<String>()
        if (boundsNote != null) {
            notes += boundsNote + (if (boundsScale != null) {
                "; estimated scale ~${boundsScale}x (screenshot position x $boundsScale ≈ native coordinate)"
            } else {
                ""
            })
        }
        var screenshotPath: String? = null
        var screenUnchanged = false
        if (hasImage) {
            screenshotPath = persistCaptureImage(cap.pngBytes!!)
            if (screenshotPath != null) notes += "shareable screenshot saved to $screenshotPath"
            val digest = sha256Hex(cap.pngBytes)
            val target = (cap.app) to (cap.windowTitle)
            screenUnchanged = sessionId.isNotBlank() && dedupCheck(sessionId, digest, target)
        }
        if (cap.note.isNotBlank()) notes += cap.note
        if (elementsFile != null) {
            notes += "full element tree with untruncated labels saved to $elementsFile — " +
                "read_file/search_files it if you need dropped label text or elements beyond the cap"
        }
        if (cap.mode != "ax" && cap.pngBytes == null) {
            notes += "screenshot unavailable: screen capture is not available right now (accessibility " +
                "screenshot failed or no MediaProjection consent is active). Element-index actions " +
                "still work — drive via the element list above."
        }

        val lines = mutableListOf<String>()
        lines += "capture mode=${cap.mode} ${width}x$height" +
            (if (cap.app.isNotEmpty()) " app=${cap.app}" else "") +
            (if (cap.windowTitle.isNotEmpty()) " window='${cap.windowTitle}'" else "")
        lines += "${cap.elements.size} interactable element(s):"
        for (note in notes) lines += "  ($note)"
        lines += formatElements(visible)
        if (screenUnchanged) {
            lines += "  (screen unchanged since the previous capture — image omitted to save context; the " +
                "previous capture's screenshot/analysis still shows the current state. Element indices " +
                "below are fresh and remain the preferred way to act.)"
        }
        if (tooSmall && dims != null) {
            lines += "  (screenshot omitted: ${dims.first}x${dims.second} is below the " +
                "${MIN_PROVIDER_IMAGE_DIMENSION}x$MIN_PROVIDER_IMAGE_DIMENSION provider minimum)"
        }
        val truncated = cap.elements.size - visible.size
        if (truncated > 0) {
            lines += "  (response truncated to ${visible.size} of ${cap.elements.size} elements; the full " +
                "tree is in elements_file — read_file/search_files it, or pass app= to narrow scope)"
        }

        return buildJsonString {
            put("mode", cap.mode)
            put("width", width)
            put("height", height)
            put("app", cap.app)
            put("window_title", cap.windowTitle)
            put("elements", buildJsonArray { for (e in visible) add(elementToJson(e)) })
            put("total_elements", cap.elements.size)
            put("summary", lines.joinToString("\n"))
            if (screenUnchanged) put("screen_unchanged", true)
            if (cap.mode != "ax" && cap.pngBytes == null) put("screenshot_unavailable", true)
            if (truncated > 0) put("truncated_elements", truncated)
            if (elementsFile != null) put("elements_file", elementsFile)
            if (screenshotPath != null) put("screenshot_path", screenshotPath)
            if (boundsScale != null) put("bounds_scale", boundsScale)
        }
    }

    /** Asal `_element_to_dict`: zero rect = geometry agyaat, null hoga. */
    private fun elementToJson(e: UIElement): JsonObject = buildJsonObject {
        put("index", e.index)
        put("role", e.role)
        put("label", e.label.take(MAX_ELEMENT_LABEL_CHARS))
        if (CuRect.isUnknown(e.bounds)) {
            put("bounds", JsonNull)
        } else {
            put("bounds", buildJsonArray { e.bounds!!.toList().forEach { add(JsonPrimitive(it)) } })
        }
        put("app", e.app)
        if (e.label.length > MAX_ELEMENT_LABEL_CHARS) put("label_truncated", true)
    }

    /** Asal `_format_elements` ki panktiyan. */
    private fun formatElements(elements: List<UIElement>): List<String> {
        val out = mutableListOf<String>()
        for (e in elements.take(40)) {
            val label = e.label.replace("\n", " ").take(60)
            val where = if (CuRect.isUnknown(e.bounds)) {
                "@ bounds-unknown (click by element index)"
            } else {
                "@ ${e.bounds!!.toList()}"
            }
            out += "  #${e.index} ${e.role} '$label' $where" + (if (e.app.isNotEmpty()) " [${e.app}]" else "")
        }
        if (elements.size > 40) {
            out += "  ... +${elements.size - 40} more (call capture with app= to narrow)"
        }
        return out
    }

    /**
     * Element bounds aur image ke coordinate space alag hon toh
     * (scale, note) — asal `_bounds_hints`. Android par dono space
     * aam taur par ek hote hain; jaanch asal ki hi hai.
     */
    private fun boundsHints(elements: List<UIElement>, imageWidth: Int, imageHeight: Int): Pair<Double?, String?> {
        if (elements.isEmpty() || imageWidth <= 0 || imageHeight <= 0) return null to null
        var maxX = 0
        var maxY = 0
        for (e in elements) {
            val b = e.bounds ?: continue
            maxX = maxOf(maxX, b.x + b.w)
            maxY = maxOf(maxY, b.y + b.h)
        }
        if (maxX <= imageWidth * 1.05 && maxY <= imageHeight * 1.05) return null to null
        val scale = maxOf(maxX.toDouble() / imageWidth, maxY.toDouble() / imageHeight)
        val rounded = Math.round(scale * 100) / 100.0
        val note = "element bounds are in native coordinates (extend to ~${maxX}x$maxY), " +
            "NOT screenshot pixels (${imageWidth}x$imageHeight). coordinate= clicks expect the native " +
            "space — derive click points from element bounds, or scale screenshot positions up accordingly"
        return rounded to note
    }

    /** Asal `_screenshot_dedup_check`: wahi digest + wahi target + streak seema ke andar → image chhodo. */
    private fun dedupCheck(sessionId: String, digest: String, target: Pair<String, String>): Boolean {
        synchronized(dedupLock) {
            val state = dedupState[sessionId]
            if (state != null && state.first == digest && state.second == target &&
                state.third < SCREENSHOT_DEDUP_MAX_STREAK
            ) {
                dedupState[sessionId] = Triple(digest, target, state.third + 1)
                return true
            }
            dedupState[sessionId] = Triple(digest, target, 0)
            return false
        }
    }

    // ------------------------------------------------------------------
    // Action natija — asal `_action_payload` + `_maybe_follow_capture`
    // ------------------------------------------------------------------

    private suspend fun actionResponse(res: ActionResult, args: JsonObject, sessionId: String): String {
        val captureAfter = with(ToolJson) { args.bool("capture_after") }
        if (!captureAfter || !res.ok) return actionPayloadJson(res)
        val cap = try {
            backend.capture(mode = "som", app = backend.lastTargetApp)
        } catch (e: Exception) {
            return actionPayloadJson(res)
        }
        // Asal text-path merge: capture payload ke upar action payload.
        val merged = LinkedHashMap<String, JsonElement>()
        val captureObj = Json.parseToJsonElement(captureResponseJson(cap, sessionId)).let {
            if (it is JsonObject) it else buildJsonObject { }
        }
        for ((k, v) in captureObj) merged[k] = v
        val actionObj = Json.parseToJsonElement(actionPayloadJson(res)).let {
            if (it is JsonObject) it else buildJsonObject { }
        }
        for ((k, v) in actionObj) merged[k] = v
        return Json.encodeToString(JsonElement.serializer(), JsonObject(merged))
    }

    private fun actionPayloadJson(res: ActionResult): String = buildJsonString {
        put("ok", res.ok)
        put("action", res.action)
        if (res.message.isNotEmpty()) put("message", res.message)
        if (res.verified != null) put("verified", res.verified)
        if (res.effect != null) put("effect", res.effect)
        if (res.escalation != null) put("escalation", cuAnyToJson(res.escalation))
        if (res.path != null) put("path", res.path)
        if (res.degraded != null) put("degraded", res.degraded)
        if (res.deliveryMode != null) put("delivery_mode", res.deliveryMode)
        if (res.code != null) put("code", res.code)
        if (res.meta.isNotEmpty()) put("meta", cuAnyToJson(res.meta))
        put("verdict", cuAnyToJson(classifyActionResult(res)))
    }

    /** Asal `_classify_action_result`: semantic saboot se agli seedhi. */
    private fun classifyActionResult(res: ActionResult): Map<String, Any?> {
        if (res.effect == "confirmed" || res.verified == true) {
            return mapOf("decision" to "done")
        }
        if (res.effect == "unverifiable") {
            return mapOf(
                "decision" to "verify_fresh_state",
                "hint" to "Input was delivered but not confirmed. Re-capture and check the result " +
                    "BEFORE any retry — do not repeat the input on an escalation recommendation alone."
            )
        }
        if (res.effect == "suspected_noop" || !res.ok || res.code != null) {
            val delivered = res.meta["delivered_chars"] as? Int
            val requested = res.meta["requested_chars"] as? Int
            if ((res.action == "type" || res.action == "type_text") &&
                res.code == "type_text_incomplete" && delivered != null && requested != null &&
                requested > 0 && delivered <= 0
            ) {
                return mapOf(
                    "decision" to "escalate",
                    "recommended" to "set_value",
                    "hint" to "0 characters landed: this input drops synthetic keystrokes, so no delivery " +
                        "rung will fix it. Climb to the set_value action on the field's element index " +
                        "instead — it is an action, not a delivery mode, and sets the value through the " +
                        "accessibility API, bypassing event filtering. Re-capture first if the index is stale."
                )
            }
            val out = LinkedHashMap<String, Any?>()
            out["decision"] = "escalate"
            val recommended = res.escalation?.get("recommended")
            if (recommended != null) out["recommended"] = recommended
            out["hint"] = "The input likely did not land. Climb one rung following `recommended`: 'px' → " +
                "re-issue by coordinate; 'foreground' (or a failed pixel click) → re-issue with " +
                "delivery_mode='foreground' (separate approval). Do not predict the rung from the app — " +
                "react to this signal."
            return out
        }
        return mapOf(
            "decision" to "verify_fresh_state",
            "hint" to "Transport succeeded but the effect is unproven. Re-capture and confirm before continuing."
        )
    }

    // ------------------------------------------------------------------
    // Cache files — asal `_persist_capture_image` / `_spill_elements_to_file`
    // ------------------------------------------------------------------

    private fun cacheDir(subdir: String): File {
        val dir = File(filesDir, subdir)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Purani cache files hata kar ginati seema me rakho (asal bounded cache). */
    private fun pruneCache(dir: File, prefix: String) {
        try {
            val files = dir.listFiles { f -> f.name.startsWith(prefix) }
                ?.sortedBy { it.lastModified() } ?: return
            val excess = files.size - (MAX_CACHE_FILES - 1)
            if (excess > 0) files.take(excess).forEach { it.delete() }
        } catch (_: Exception) {
            // Cache saaf na ho toh bhi capture nahi rukta (asal niyam).
        }
    }

    private fun persistCaptureImage(pngBytes: ByteArray): String? {
        return try {
            val dir = cacheDir("cache/images")
            pruneCache(dir, "computer_use_")
            val file = File(dir, "computer_use_${UUID.randomUUID().toString().replace("-", "")}.png")
            file.writeBytes(pngBytes)
            file.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    private fun spillElementsToFile(cap: CaptureResult): String? {
        return try {
            val dir = cacheDir("cache/computer_use")
            pruneCache(dir, "elements_")
            val file = File(dir, "elements_${UUID.randomUUID().toString().replace("-", "")}.json")
            val payload = buildJsonObject {
                put("app", cap.app)
                put("window_title", cap.windowTitle)
                put("total_elements", cap.elements.size)
                put("elements", buildJsonArray {
                    for (e in cap.elements) {
                        add(buildJsonObject {
                            put("index", e.index)
                            put("role", e.role)
                            put("label", e.label)
                            if (CuRect.isUnknown(e.bounds)) {
                                put("bounds", JsonNull)
                            } else {
                                put("bounds", buildJsonArray { e.bounds!!.toList().forEach { add(JsonPrimitive(it)) } })
                            }
                            put("app", e.app)
                        })
                    }
                })
            }
            file.writeText(Json.encodeToString(JsonElement.serializer(), payload))
            file.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Chhote sahayak
    // ------------------------------------------------------------------

    private fun ActionResult.withDelivery(deliveryMode: String?): ActionResult =
        if (deliveryMode == null) this else copy(deliveryMode = deliveryMode)

    /** Click ke coordinate: x set ho tabhi point banta hai (asal `_xy`). */
    private fun clickXy(args: JsonObject): Pair<Int, Int>? {
        val coord = pairArg(args, "coordinate") ?: return null
        return coord
    }

    /** Scroll ke coordinate: dono axis alag-alag (asal `_scroll_xy`). */
    private fun scrollXy(args: JsonObject): Pair<Int?, Int?>? {
        val arr = args["coordinate"] as? JsonArray ?: return null
        val x = (arr.getOrNull(0) as? JsonPrimitive)?.let { if (it is JsonNull) null else it.content.toIntOrNull() }
        val y = (arr.getOrNull(1) as? JsonPrimitive)?.let { if (it is JsonNull) null else it.content.toIntOrNull() }
        return x to y
    }

    private fun pairArg(args: JsonObject, key: String): Pair<Int, Int>? {
        val arr = args[key] as? JsonArray ?: return null
        val x = (arr.getOrNull(0) as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
        val y = (arr.getOrNull(1) as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
        return x to y
    }

    private fun coordinateArg(args: JsonObject, key: String = "coordinate"): String? =
        pairArg(args, key)?.let { "(${it.first}, ${it.second})" }

    private fun modifiersArg(args: JsonObject): List<String> {
        val arr = args["modifiers"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonPrimitive)?.content }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun cuErrorJson(message: String): String = buildJsonString { put("error", message) }

    private fun buildJsonString(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        Json.encodeToString(JsonElement.serializer(), buildJsonObject(build))
}

/** Map/List/scalar ko JsonElement me — verdict/meta/escalation ke liye. */
private fun cuAnyToJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Int -> JsonPrimitive(value)
    is Long -> JsonPrimitive(value)
    is Double -> JsonPrimitive(value)
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) put(k.toString(), cuAnyToJson(v))
    }
    is List<*> -> buildJsonArray { for (v in value) add(cuAnyToJson(v)) }
    else -> JsonPrimitive(value.toString())
}

// ----------------------------------------------------------------------
// Suraksha talikayein — asal `_BLOCKED_KEY_COMBOS` / `_KEY_ALIASES` /
// `_BLOCKED_TYPE_PATTERNS` akshar-ba-akshar
// ----------------------------------------------------------------------

private val KEY_ALIASES: Map<String, String> = mapOf(
    "command" to "cmd", "control" to "ctrl", "alt" to "option",
    "⌘" to "cmd", "⌥" to "option",
    "windows" to "win", "super" to "win", "meta" to "win"
)

private val BLOCKED_KEY_COMBOS: Set<Set<String>> = setOf(
    setOf("cmd", "shift", "backspace"), setOf("cmd", "option", "backspace"),
    setOf("cmd", "ctrl", "q"), setOf("cmd", "shift", "q"),
    setOf("cmd", "option", "shift", "q"), setOf("win", "l"),
    setOf("ctrl", "option", "delete"), setOf("ctrl", "option", "del"), setOf("option", "f4")
)

private val BLOCKED_TYPE_PATTERNS: List<Regex> = listOf(
    """curl\s+[^|]*\|\s*bash""",
    """curl\s+[^|]*\|\s*sh""",
    """wget\s+[^|]*\|\s*bash""",
    """\bsudo\s+rm\s+-[rf]""",
    """\brm\s+-rf\s+/\s*$""",
    """:\s*\(\)\s*\{\s*:\|:\s*&\s*\}"""
).map { Regex(it, RegexOption.IGNORE_CASE) }

/** Saare jaane hue actions (asal `_ACTIONS` ki chaabiyan). */
private val ACTIONS: Set<String> = setOf(
    "capture", "click", "double_click", "right_click", "middle_click",
    "drag", "scroll", "type", "key", "set_value", "wait",
    "list_apps", "list_windows", "focus_app"
)

/** Native input wale actions — sticky target guard + delivery inpar lagu hai. */
private val INPUT_ACTIONS: Set<String> = setOf(
    "click", "double_click", "right_click", "middle_click",
    "drag", "scroll", "type", "key", "set_value"
)

/** User-visible halat badalne wale actions — anumati zaroori (asal `destructive`). */
private val DESTRUCTIVE_ACTIONS: Set<String> = INPUT_ACTIONS + "focus_app"

/** Galat naam par sabse paas wala asal action (asal `_ACTION_SUGGESTIONS`). */
private val ACTION_SUGGESTIONS: Map<String, String> = mapOf(
    "hotkey" to "key", "press_key" to "key", "keypress" to "key",
    "key_combo" to "key", "shortcut" to "key", "type_text" to "type",
    "input_text" to "type", "screenshot" to "capture",
    "get_window_state" to "capture", "left_click" to "click", "mouse_click" to "click"
)

private const val COMPUTER_USE_DESCRIPTION: String =
    "Drive the phone's screen via the accessibility service — screenshots, UI element tree, " +
        "tap, scroll, drag, typing — on this Android device. This is the Android form of desktop " +
        "computer_use: there is no desktop here, input goes to the visible phone screen (there is " +
        "no background delivery — the screen is always the foreground surface). Workflow: " +
        "action='capture' (mode='som' gives the element tree plus a screenshot), then click by " +
        "`element` index; re-capture after state-changing actions (or pass capture_after=true). " +
        "Every input action requires user approval unless already granted. Each result carries a " +
        "`verdict` with the next step; follow it — never repeat confirmed input, and re-capture to " +
        "verify an unverifiable one before retrying. Image captures include a shareable " +
        "`screenshot_path`; deliver it via the platform's MEDIA syntax when the user asks to see " +
        "it — not for captures used only for control."

private const val COMPUTER_USE_SCHEMA_JSON: String = """
{
  "type": "object",
  "properties": {
    "action": {
      "type": "string",
      "enum": ["capture", "click", "double_click", "right_click", "middle_click", "drag", "scroll", "type", "key", "set_value", "wait", "list_apps", "list_windows", "focus_app"],
      "description": "Which action to perform. `capture` is free (no side effects). All other actions require approval unless auto-approved. Use `set_value` for editable fields, seekbars and popup/select elements — it writes the value through the accessibility API directly without opening native menus."
    },
    "mode": {
      "type": "string",
      "enum": ["som", "vision", "ax"],
      "description": "Capture mode. `som` (default) is a screenshot plus the accessibility element tree with 1-based indices — best for vision models, lets you click by element index. `vision` is a plain screenshot. `ax` is the accessibility tree only (no image; useful for text-only models)."
    },
    "app": {
      "type": "string",
      "description": "Optional. Limit capture to one app (package name, or app label). Omitted = active window. Input actions always go to the sticky target from the last capture/focus_app; passing a different app= on an input action is refused."
    },
    "pid": {
      "type": "integer",
      "description": "Not available on Android (no per-app process targeting); passing it returns an error — use app= instead."
    },
    "window_id": {
      "type": "integer",
      "description": "Optional exact accessibility window id for action='capture' (from list_windows)."
    },
    "element": {
      "type": "integer",
      "description": "The 1-based element index returned by the last `capture` call. Strongly preferred over raw coordinates."
    },
    "coordinate": {
      "type": "array",
      "items": {"type": "integer"},
      "minItems": 2,
      "maxItems": 2,
      "description": "Pixel coordinates [x, y] in screen space (top-left origin). Only use this if no element index is available."
    },
    "button": {
      "type": "string",
      "enum": ["left", "right", "middle"],
      "description": "Mouse button. Defaults to left. A touchscreen has no right/middle button: those return an unsupported_action result."
    },
    "modifiers": {
      "type": "array",
      "items": {"type": "string", "enum": ["cmd", "shift", "option", "alt", "ctrl", "fn", "win", "windows", "super", "meta"]},
      "description": "Modifier keys held during the action. Touch input cannot hold modifier keys; passing any returns an unsupported_action result."
    },
    "from_element": {"type": "integer", "description": "Source element index (drag)."},
    "to_element": {"type": "integer", "description": "Target element index (drag)."},
    "from_coordinate": {
      "type": "array",
      "items": {"type": "integer"},
      "minItems": 2,
      "maxItems": 2,
      "description": "Source [x,y] (drag; use when no element available)."
    },
    "to_coordinate": {
      "type": "array",
      "items": {"type": "integer"},
      "minItems": 2,
      "maxItems": 2,
      "description": "Target [x,y] (drag; use when no element available)."
    },
    "direction": {"type": "string", "enum": ["up", "down", "left", "right"], "description": "Scroll direction."},
    "amount": {"type": "integer", "description": "Scroll wheel ticks. Default 3."},
    "value": {
      "type": "string",
      "description": "For action='set_value': the value to set on the element. For popup/select elements, pass the option's display label. For seekbars and other value-settable elements, pass the numeric or string value."
    },
    "text": {"type": "string", "description": "Text to type into the currently focused text field."},
    "keys": {
      "type": "string",
      "description": "Key or combo, e.g. 'back', 'home', 'recents', 'enter', 'tab'. Android has no general key injection: modifier combos like 'ctrl+s' return an unsupported_action result, and destructive system combos are hard-blocked."
    },
    "seconds": {"type": "number", "description": "wait: seconds to pause (max 30)."},
    "raise_window": {
      "type": "boolean",
      "description": "Only for action='focus_app'. On Android launching an app always brings it to front, so this only adds the separate bring_to_front approval scope."
    },
    "delivery_mode": {
      "type": "string",
      "enum": ["background", "foreground"],
      "description": "Kept for vocabulary parity with desktop computer_use. On Android all input is delivered to the visible screen; the value only changes the approval scope (a foreground grant is separate from a background grant)."
    },
    "bring_to_front": {
      "type": "boolean",
      "description": "Optional and only valid with delivery_mode='foreground'. On Android input already targets the front screen; this flag only adds its own approval scope. Default false."
    },
    "capture_after": {
      "type": "boolean",
      "description": "If true, take a follow-up capture after the action and include it in the response. Saves a round-trip when you need to verify an action's effect."
    }
  },
  "required": ["action"]
}
"""
