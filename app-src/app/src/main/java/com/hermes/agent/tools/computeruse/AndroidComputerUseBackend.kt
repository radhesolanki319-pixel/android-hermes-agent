package com.hermes.agent.tools.computeruse

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.hermes.agent.service.HermesAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * `computer_use` ka asal Android backend — phone ki apni screen.
 *
 * Asal backend cua-driver hai jo desktop par screenshot + AX tree
 * + mouse/keyboard deta hai. Android par:
 * - Tree aur saare input HermesAccessibilityService se
 *   (user ko Settings > Accessibility me service chalu karni
 *   padti hai — app khud chalu nahi kar sakti).
 * - Screenshot ScreenCaptureSource seam se: accessibility ka
 *   takeScreenshot (API 30+) ya MediaProjection (consent ke
 *   baad wiring MediaProjectionHolder me projection rakhegi).
 * - Jo ho hi nahi sakta (right/middle click, modifier ke saath
 *   tap, key injection, dusri app ka process target) woh
 *   `unsupported_action` ke saath saaf mana hota hai.
 *
 * Element ki pehchan: capture par snapshot (role/label/bounds)
 * rakha jata hai; action ke samay tree dobara padh kar wahi
 * index milaya jata hai — badal gaya ho toh `stale_element`
 * (asal element_token wali stale-jaanch ka Android roop).
 * Node objects kabhi lambe samay tak nahi rakhe jate.
 */

/** Screenshot ka seam — asal amal neeche do roop me hai. */
interface ScreenCaptureSource {
    /** PNG bytes; capture na ho paye toh null (nakli image kabhi nahi). */
    suspend fun capturePng(): ByteArray?
}

/** AccessibilityService.takeScreenshot wala rasta (API 30+). */
class AccessibilityScreenCaptureSource : ScreenCaptureSource {
    override suspend fun capturePng(): ByteArray? =
        HermesAccessibilityService.instance?.screenshotPng()
}

/**
 * MediaProjection ka rakhwala — consent flow (Activity) wiring ke
 * samay isme projection rakhega. Tab tak source null deta hai aur
 * capture bina image ke chalta hai (tool saaf note deta hai).
 */
object MediaProjectionHolder {
    @Volatile
    var projection: MediaProjection? = null
}

/** MediaProjection wala rasta — ek baar ka frame grab karke virtual display chhod deta hai. */
class MediaProjectionScreenCaptureSource(
    private val context: Context
) : ScreenCaptureSource {
    override suspend fun capturePng(): ByteArray? {
        val projection = MediaProjectionHolder.projection ?: return null
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return null
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        if (width <= 0 || height <= 0) return null
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val virtualDisplay = try {
            projection.createVirtualDisplay(
                "hermes-computer-use", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null
            )
        } catch (_: Exception) {
            reader.close()
            return null
        }
        try {
            val image = withTimeoutOrNull(2000) {
                suspendCancellableCoroutine<android.media.Image?> { cont ->
                    val handler = Handler(Looper.getMainLooper())
                    reader.setOnImageAvailableListener({ r ->
                        val img = try {
                            r.acquireLatestImage()
                        } catch (_: Exception) {
                            null
                        }
                        if (cont.isActive) cont.resume(img)
                    }, handler)
                    cont.invokeOnCancellation {
                        reader.setOnImageAvailableListener(null, null)
                    }
                }
            } ?: return null
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val full = Bitmap.createBitmap(
                    width + if (pixelStride > 0) rowPadding / pixelStride else 0,
                    height, Bitmap.Config.ARGB_8888
                )
                full.copyPixelsFromBuffer(buffer)
                val cropped = if (rowPadding == 0) full else Bitmap.createBitmap(full, 0, 0, width, height)
                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (cropped !== full) cropped.recycle()
                full.recycle()
                return out.toByteArray()
            } finally {
                image.close()
            }
        } catch (_: Exception) {
            return null
        } finally {
            virtualDisplay.release()
            reader.close()
        }
    }
}

/** SOM overlay: screenshot par element ke number wale dabbe (asal driver bhi yahi karta hai). */
object SomOverlay {
    /** Overlay lagi PNG; kuch bhi gadbad ho toh null (asal image hi chalegi). */
    fun draw(pngBytes: ByteArray, elements: List<UIElement>): ByteArray? {
        return try {
            val bitmap = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size) ?: return null
            val mutable = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            val canvas = Canvas(mutable)
            val boxPaint = Paint().apply {
                color = Color.MAGENTA
                style = Paint.Style.STROKE
                strokeWidth = 3f
            }
            val textPaint = Paint().apply {
                color = Color.WHITE
                textSize = 28f
                isFakeBoldText = true
            }
            val bgPaint = Paint().apply {
                color = Color.MAGENTA
                style = Paint.Style.FILL
            }
            for (e in elements) {
                val b = e.bounds ?: continue
                if (CuRect.isUnknown(b)) continue
                canvas.drawRect(b.x.toFloat(), b.y.toFloat(), (b.x + b.w).toFloat(), (b.y + b.h).toFloat(), boxPaint)
                val label = e.index.toString()
                val tw = textPaint.measureText(label)
                canvas.drawRect(b.x.toFloat(), b.y.toFloat(), b.x + tw + 10f, b.y + 36f, bgPaint)
                canvas.drawText(label, b.x + 5f, b.y + 28f, textPaint)
            }
            val out = ByteArrayOutputStream()
            mutable.compress(Bitmap.CompressFormat.PNG, 100, out)
            mutable.recycle()
            bitmap.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }
}

class AndroidComputerUseBackend(
    private val context: Context,
    private val captureSource: ScreenCaptureSource = AccessibilityScreenCaptureSource()
) : ComputerUseBackend {

    /** Ek capture ka rakha hua naksha — element stale-jaanch ke liye. */
    private data class Snapshot(
        val app: String,
        val windowTitle: String,
        val elements: List<UIElement>
    )

    @Volatile
    private var snapshot: Snapshot? = null

    @Volatile
    private var lastTarget: String? = null

    override val lastTargetApp: String? get() = lastTarget

    override fun isAvailable(): Boolean = HermesAccessibilityService.isEnabled()

    // ------------------------------------------------------------------
    // Tree padhna
    // ------------------------------------------------------------------

    private data class NodeEntry(val element: UIElement, val node: AccessibilityNodeInfo)

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()
        if (!text.isNullOrBlank()) return text
        return node.contentDescription?.toString() ?: ""
    }

    private fun nodeBounds(node: AccessibilityNodeInfo): CuRect? {
        val rect = Rect()
        try {
            node.getBoundsInScreen(rect)
        } catch (_: Exception) {
            return null
        }
        val r = CuRect(rect.left, rect.top, rect.width(), rect.height())
        return if (CuRect.isUnknown(r)) null else r
    }

    /** DFS kram me interactable elements (asal AX walk ka Android roop). */
    private fun walkTree(root: AccessibilityNodeInfo, rootPackage: String): List<NodeEntry> {
        val out = mutableListOf<NodeEntry>()
        fun visit(node: AccessibilityNodeInfo) {
            val label = nodeLabel(node)
            val actionable = node.isClickable || node.isLongClickable || node.isEditable ||
                node.isScrollable || node.isCheckable || node.isFocusable
            if (node.isVisibleToUser && (actionable || label.isNotBlank())) {
                val index = out.size + 1
                val attributes = LinkedHashMap<String, Any?>()
                attributes["clickable"] = node.isClickable
                attributes["editable"] = node.isEditable
                attributes["scrollable"] = node.isScrollable
                attributes["checkable"] = node.isCheckable
                attributes["checked"] = node.isChecked
                attributes["focused"] = node.isFocused
                node.viewIdResourceName?.let { attributes["view_id"] = it }
                out += NodeEntry(
                    UIElement(
                        index = index,
                        role = node.className?.toString() ?: "",
                        label = label,
                        bounds = nodeBounds(node),
                        app = node.packageName?.toString() ?: rootPackage,
                        attributes = attributes
                    ),
                    node
                )
            }
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                }
                if (child != null) visit(child)
            }
        }
        visit(root)
        return out
    }

    /** Target chuno: window_id > app (package/label) > active window. */
    private fun resolveRoot(
        service: HermesAccessibilityService,
        app: String?,
        windowId: Int?
    ): Triple<AccessibilityNodeInfo, String, String>? {
        if (windowId != null) {
            val window = service.windowList().firstOrNull { it.id == windowId } ?: return null
            val root = service.windowRoot(window) ?: return null
            return Triple(root, root.packageName?.toString() ?: "", window.title?.toString() ?: "")
        }
        if (!app.isNullOrBlank()) {
            val pkg = resolvePackage(app) ?: app
            val window = service.windowList().firstOrNull {
                it.root?.packageName?.toString() == pkg
            }
            if (window != null) {
                val root = service.windowRoot(window) ?: return null
                return Triple(root, pkg, window.title?.toString() ?: "")
            }
            return null
        }
        val root = service.activeRoot() ?: return null
        val title = try {
            root.window?.title?.toString() ?: ""
        } catch (_: Exception) {
            ""
        }
        return Triple(root, root.packageName?.toString() ?: "", title)
    }

    /** App naam ko package me badlo: seedha package, warna launcher label se khoj. */
    private fun resolvePackage(app: String): String? {
        val pm = context.packageManager
        if (pm.getLaunchIntentForPackage(app) != null) return app
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = try {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            emptyList()
        }
        val wanted = app.trim().lowercase()
        for (info in activities) {
            val label = try {
                info.loadLabel(pm).toString()
            } catch (_: Exception) {
                continue
            }
            if (label.lowercase() == wanted) return info.activityInfo.packageName
        }
        for (info in activities) {
            val label = try {
                info.loadLabel(pm).toString()
            } catch (_: Exception) {
                continue
            }
            if (label.lowercase().contains(wanted)) return info.activityInfo.packageName
        }
        return null
    }

    // ------------------------------------------------------------------
    // Capture
    // ------------------------------------------------------------------

    override suspend fun capture(mode: String, app: String?, windowId: Int?): CaptureResult {
        val service = HermesAccessibilityService.instance
            ?: return CaptureResult(
                mode = mode, width = 0, height = 0,
                note = "accessibility service is not enabled — enable 'Hermes Agent' under " +
                    "Settings > Accessibility, then retry. No screenshot or element tree is " +
                    "available until then."
            )
        val resolved = resolveRoot(service, app, windowId)
            ?: return CaptureResult(
                mode = mode, width = 0, height = 0,
                note = if (!app.isNullOrBlank()) {
                    "no visible window found for app '$app' — the app may not be open. " +
                        "Use focus_app to launch it, or capture without app=."
                } else {
                    "no active window is available right now."
                }
            )
        val (root, pkg, title) = resolved
        val entries = walkTree(root, pkg)
        val elements = entries.map { it.element }
        snapshot = Snapshot(pkg, title, elements)
        lastTarget = pkg

        var png: ByteArray? = null
        if (mode != "ax") {
            png = captureSource.capturePng()
            if (mode == "som" && png != null && elements.isNotEmpty()) {
                png = SomOverlay.draw(png, elements) ?: png
            }
        }
        val rootBounds = nodeBounds(root)
        val dims = png?.let { imageDimensionsFromBytes(it) }
        return CaptureResult(
            mode = mode,
            width = dims?.first ?: rootBounds?.w ?: 0,
            height = dims?.second ?: rootBounds?.h ?: 0,
            pngBytes = if (mode == "ax") null else png,
            elements = if (mode == "vision") emptyList() else elements,
            app = pkg,
            windowTitle = title
        )
    }

    // ------------------------------------------------------------------
    // Element milana (stale-jaanch ke saath)
    // ------------------------------------------------------------------

    private sealed class ResolveOutcome {
        data class Found(val node: AccessibilityNodeInfo, val element: UIElement) : ResolveOutcome()
        object Stale : ResolveOutcome()
        object Missing : ResolveOutcome()
        object NoService : ResolveOutcome()
    }

    private fun resolveElement(index: Int): ResolveOutcome {
        val service = HermesAccessibilityService.instance ?: return ResolveOutcome.NoService
        val snap = snapshot ?: return ResolveOutcome.Missing
        val wanted = snap.elements.firstOrNull { it.index == index } ?: return ResolveOutcome.Missing
        val resolved = resolveRoot(service, snap.app, null) ?: return ResolveOutcome.Missing
        val entries = walkTree(resolved.first, snap.app)
        val entry = entries.firstOrNull { it.element.index == index } ?: return ResolveOutcome.Missing
        val now = entry.element
        if (now.role != wanted.role || now.label != wanted.label || now.bounds != wanted.bounds) {
            return ResolveOutcome.Stale
        }
        return ResolveOutcome.Found(entry.node, now)
    }

    private fun resolveFailure(action: String, index: Int, outcome: ResolveOutcome): ActionResult =
        when (outcome) {
            ResolveOutcome.NoService -> unavailable(action)
            ResolveOutcome.Stale -> ActionResult(
                ok = false, action = action, code = "stale_element",
                message = "element #$index changed since the last capture — re-capture before acting"
            )
            else -> ActionResult(
                ok = false, action = action, code = "element_not_found",
                message = "element #$index was not found on the current screen — re-capture"
            )
        }

    // ------------------------------------------------------------------
    // Input actions
    // ------------------------------------------------------------------

    private fun unavailable(action: String): ActionResult = ActionResult(
        ok = false, action = action, code = "accessibility_unavailable",
        message = "accessibility service is not enabled — enable 'Hermes Agent' under " +
            "Settings > Accessibility, then retry"
    )

    private fun unsupported(action: String, message: String): ActionResult = ActionResult(
        ok = false, action = action, code = "unsupported_action", message = message
    )

    private suspend fun tapAt(
        service: HermesAccessibilityService,
        x: Int, y: Int, clickCount: Int, action: String
    ): ActionResult {
        val ok = if (clickCount >= 2) {
            service.dispatchDoubleTap(x.toFloat(), y.toFloat())
        } else {
            service.dispatchGesturePath(listOf(x.toFloat() to y.toFloat()), 70)
        }
        return ActionResult(
            ok = ok, action = action, path = "gesture",
            message = if (ok) "tapped at ($x, $y)" else "gesture was cancelled before it completed"
        )
    }

    override suspend fun click(
        element: Int?, x: Int?, y: Int?,
        button: String, clickCount: Int, modifiers: List<String>
    ): ActionResult {
        if (button != "left") {
            return unsupported("click", "a touchscreen has no $button button — use a plain tap (button='left')")
        }
        if (modifiers.isNotEmpty()) {
            return unsupported("click", "modifier keys cannot be held during touch input on Android")
        }
        val service = HermesAccessibilityService.instance ?: return unavailable("click")
        if (element != null) {
            return when (val outcome = resolveElement(element)) {
                is ResolveOutcome.Found -> {
                    var node: AccessibilityNodeInfo? = outcome.node
                    while (node != null && !node.isClickable) {
                        node = try {
                            node.parent
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (node != null) {
                        var ok = true
                        repeat(clickCount.coerceIn(1, 2)) {
                            if (!service.nodeAction(node, AccessibilityNodeInfo.ACTION_CLICK)) ok = false
                        }
                        ActionResult(
                            ok = ok, action = "click", path = "ax",
                            message = if (ok) "clicked element #$element" else "the element refused the click action"
                        )
                    } else {
                        val bounds = outcome.element.bounds
                            ?: return ActionResult(
                                ok = false, action = "click", code = "no_bounds",
                                message = "element #$element is not clickable and has no known bounds"
                            )
                        tapAt(service, bounds.centerX, bounds.centerY, clickCount, "click")
                    }
                }
                else -> resolveFailure("click", element, outcome)
            }
        }
        if (x != null && y != null) return tapAt(service, x, y, clickCount, "click")
        return ActionResult(
            ok = false, action = "click", code = "missing_target",
            message = "click requires an element index or a coordinate"
        )
    }

    override suspend fun drag(
        fromElement: Int?, toElement: Int?,
        fromXy: Pair<Int, Int>?, toXy: Pair<Int, Int>?,
        button: String, modifiers: List<String>
    ): ActionResult {
        if (button != "left") {
            return unsupported("drag", "a touchscreen has no $button button — use a plain drag (button='left')")
        }
        if (modifiers.isNotEmpty()) {
            return unsupported("drag", "modifier keys cannot be held during touch input on Android")
        }
        val service = HermesAccessibilityService.instance ?: return unavailable("drag")
        suspend fun endpoint(element: Int?, xy: Pair<Int, Int>?): Pair<Float, Float>? {
            if (xy != null) return xy.first.toFloat() to xy.second.toFloat()
            if (element == null) return null
            return when (val outcome = resolveElement(element)) {
                is ResolveOutcome.Found -> outcome.element.bounds?.let { it.centerX.toFloat() to it.centerY.toFloat() }
                else -> null
            }
        }
        val from = endpoint(fromElement, fromXy)
            ?: return ActionResult(
                ok = false, action = "drag", code = "missing_target",
                message = "drag source could not be resolved — re-capture and use a fresh element index or coordinate"
            )
        val to = endpoint(toElement, toXy)
            ?: return ActionResult(
                ok = false, action = "drag", code = "missing_target",
                message = "drag target could not be resolved — re-capture and use a fresh element index or coordinate"
            )
        val ok = service.dispatchGesturePath(listOf(from, to), 450)
        return ActionResult(
            ok = ok, action = "drag", path = "gesture",
            message = if (ok) "dragged from (${from.first.toInt()}, ${from.second.toInt()}) to (${to.first.toInt()}, ${to.second.toInt()})"
            else "drag gesture was cancelled before it completed"
        )
    }

    override suspend fun scroll(
        direction: String, amount: Int, element: Int?,
        x: Int?, y: Int?, modifiers: List<String>
    ): ActionResult {
        if (modifiers.isNotEmpty()) {
            return unsupported("scroll", "modifier keys cannot be held during touch input on Android")
        }
        val service = HermesAccessibilityService.instance ?: return unavailable("scroll")
        val dir = direction.lowercase()
        if (dir !in setOf("up", "down", "left", "right")) {
            return ActionResult(
                ok = false, action = "scroll", code = "bad_direction",
                message = "direction must be up|down|left|right"
            )
        }
        // Scrollable node khojo: element se, ya coordinate wale node se, upar chadh kar.
        var scrollable: AccessibilityNodeInfo? = null
        if (element != null) {
            when (val outcome = resolveElement(element)) {
                is ResolveOutcome.Found -> {
                    var node: AccessibilityNodeInfo? = outcome.node
                    while (node != null && !node.isScrollable) {
                        node = try {
                            node.parent
                        } catch (_: Exception) {
                            null
                        }
                    }
                    scrollable = node
                }
                else -> return resolveFailure("scroll", element, outcome)
            }
        }
        if (scrollable == null && x != null && y != null) {
            val root = service.activeRoot()
            if (root != null) {
                val entries = walkTree(root, root.packageName?.toString() ?: "")
                val hit = entries.lastOrNull { entry ->
                    val b = entry.element.bounds
                    b != null && x >= b.x && x < b.x + b.w && y >= b.y && y < b.y + b.h
                }
                var node: AccessibilityNodeInfo? = hit?.node
                while (node != null && !node.isScrollable) {
                    node = try {
                        node.parent
                    } catch (_: Exception) {
                        null
                    }
                }
                scrollable = node
            }
        }
        val target = scrollable
        if (target != null) {
            val actionId = when (dir) {
                "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id
                "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id
                "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
            }
            val supported = target.actionList.any { it.id == actionId }
            if (supported) {
                var ok = false
                repeat(amount.coerceIn(1, 5)) {
                    if (service.nodeAction(target, actionId)) ok = true
                }
                return ActionResult(
                    ok = ok, action = "scroll", path = "ax",
                    message = if (ok) "scrolled $dir" else "the scrollable element refused the scroll action"
                )
            }
        }
        // Gesture wala rasta: content ko direction me le jaana =
        // ungli uski ulti disha me ghaseetna.
        val root = service.activeRoot() ?: return unavailable("scroll")
        val rootBounds = nodeBounds(root)
            ?: return ActionResult(ok = false, action = "scroll", code = "no_window", message = "no active window to scroll")
        val cx = x ?: rootBounds.centerX
        val cy = y ?: rootBounds.centerY
        val dx = (rootBounds.w * 0.3).toInt()
        val dy = (rootBounds.h * 0.3).toInt()
        val (from, to) = when (dir) {
            "down" -> (cx to (cy + dy)) to (cx to (cy - dy))
            "up" -> (cx to (cy - dy)) to (cx to (cy + dy))
            "left" -> ((cx + dx) to cy) to ((cx - dx) to cy)
            else -> ((cx - dx) to cy) to ((cx + dx) to cy)
        }
        var ok = false
        repeat(amount.coerceIn(1, 3)) {
            if (service.dispatchGesturePath(
                    listOf(from.first.toFloat() to from.second.toFloat(), to.first.toFloat() to to.second.toFloat()),
                    300
                )
            ) {
                ok = true
            }
        }
        return ActionResult(
            ok = ok, action = "scroll", path = "gesture",
            message = if (ok) "scrolled $dir" else "scroll gesture was cancelled before it completed",
            degraded = if (target == null) true else null
        )
    }

    override suspend fun typeText(text: String): ActionResult {
        val service = HermesAccessibilityService.instance ?: return unavailable("type")
        val node = service.focusedInputNode()
            ?: return ActionResult(
                ok = false, action = "type", code = "no_focused_input",
                message = "no focused text field — tap a text field first (click by element), then type"
            )
        if (!node.isEditable) {
            return ActionResult(
                ok = false, action = "type", code = "no_focused_input",
                message = "the focused element is not an editable text field"
            )
        }
        val existing = node.text?.toString() ?: ""
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                existing + text
            )
        }
        val ok = service.nodeAction(node, AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return ActionResult(
            ok = ok, action = "type", path = "ax",
            message = if (ok) "typed ${text.length} character(s)" else "the text field refused the new text",
            code = if (ok) null else "type_text_incomplete",
            meta = mapOf(
                "delivered_chars" to if (ok) text.length else 0,
                "requested_chars" to text.length
            )
        )
    }

    override suspend fun key(keys: String): ActionResult {
        val service = HermesAccessibilityService.instance ?: return unavailable("key")
        fun global(actionId: Int, label: String): ActionResult {
            val ok = service.globalAction(actionId)
            return ActionResult(
                ok = ok, action = "key", path = "global_action",
                message = if (ok) "key '$label' sent" else "the system refused the $label action"
            )
        }
        return when (keys.trim().lowercase()) {
            "back", "escape", "esc" -> global(AccessibilityService.GLOBAL_ACTION_BACK, "back")
            "home" -> global(AccessibilityService.GLOBAL_ACTION_HOME, "home")
            "recents", "app_switch", "overview" -> global(AccessibilityService.GLOBAL_ACTION_RECENTS, "recents")
            "notifications" -> global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "notifications")
            "quick_settings" -> global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "quick_settings")
            "power", "power_dialog" -> global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG, "power dialog")
            "lock", "lock_screen" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "lock screen")
                } else {
                    unsupported("key", "lock screen needs Android 9 or newer")
                }
            "screenshot", "take_screenshot" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, "screenshot")
                } else {
                    unsupported("key", "system screenshot needs Android 9 or newer")
                }
            "enter", "return" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    unsupported("key", "the enter action needs Android 11 or newer")
                } else {
                    val node = service.focusedInputNode()
                    if (node == null) {
                        ActionResult(
                            ok = false, action = "key", code = "no_focused_input",
                            message = "no focused text field for the enter action"
                        )
                    } else {
                        val ok = service.nodeAction(
                            node, AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                        )
                        ActionResult(
                            ok = ok, action = "key", path = "ax",
                            message = if (ok) "key 'enter' sent" else "the field refused the enter action"
                        )
                    }
                }
            }
            "tab" -> {
                val root = service.activeRoot()
                val focused = service.focusedInputNode() ?: root
                val next = try {
                    focused?.focusSearch(View.FOCUS_FORWARD)
                } catch (_: Exception) {
                    null
                }
                if (next == null) {
                    unsupported("key", "no next focusable element was found for tab")
                } else {
                    val ok = service.nodeAction(next, AccessibilityNodeInfo.ACTION_FOCUS)
                    ActionResult(
                        ok = ok, action = "key", path = "ax",
                        message = if (ok) "focus moved to the next element" else "the next element refused focus"
                    )
                }
            }
            else -> unsupported(
                "key",
                "key '$keys' cannot be injected on Android — there is no general keyboard injection " +
                    "without an input method. Supported keys: back, home, recents, enter, tab, " +
                    "notifications, quick_settings, power, lock, screenshot. Use action='type' for text."
            )
        }
    }

    override suspend fun setValue(value: String, element: Int?): ActionResult {
        val service = HermesAccessibilityService.instance ?: return unavailable("set_value")
        if (element == null) {
            return ActionResult(
                ok = false, action = "set_value", code = "missing_element",
                message = "set_value requires an element index on Android"
            )
        }
        return when (val outcome = resolveElement(element)) {
            is ResolveOutcome.Found -> {
                val node = outcome.node
                when {
                    node.isEditable -> {
                        val args = Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value
                            )
                        }
                        val ok = service.nodeAction(node, AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                        ActionResult(
                            ok = ok, action = "set_value", path = "ax",
                            message = if (ok) "value set on element #$element" else "the field refused the new value"
                        )
                    }
                    node.actionList.any {
                        it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
                    } -> {
                        val number = value.toFloatOrNull()
                            ?: return ActionResult(
                                ok = false, action = "set_value", code = "bad_value",
                                message = "element #$element is a slider — value must be numeric"
                            )
                        val args = Bundle().apply {
                            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, number)
                        }
                        val ok = service.nodeAction(
                            node, AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args
                        )
                        ActionResult(
                            ok = ok, action = "set_value", path = "ax",
                            message = if (ok) "slider #$element set to $value" else "the slider refused the new value"
                        )
                    }
                    else -> {
                        // Popup/select: usi window me label wala chunaav khoj kar click.
                        val snap = snapshot
                        val root = snap?.let { resolveRoot(service, it.app, null)?.first }
                            ?: service.activeRoot()
                        val entries = root?.let { walkTree(it, snap?.app ?: "") } ?: emptyList()
                        val option = entries.firstOrNull {
                            it.element.label.equals(value, ignoreCase = true)
                        }
                        if (option == null) {
                            ActionResult(
                                ok = false, action = "set_value", code = "unsupported_element",
                                message = "element #$element is not editable and no option labelled " +
                                    "'$value' was found on this screen"
                            )
                        } else {
                            var target: AccessibilityNodeInfo? = option.node
                            while (target != null && !target.isClickable) {
                                target = try {
                                    target.parent
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            val ok = target != null &&
                                service.nodeAction(target, AccessibilityNodeInfo.ACTION_CLICK)
                            ActionResult(
                                ok = ok, action = "set_value", path = "ax",
                                message = if (ok) "option '$value' selected" else "the option refused the click"
                            )
                        }
                    }
                }
            }
            else -> resolveFailure("set_value", element, outcome)
        }
    }

    // ------------------------------------------------------------------
    // Soochiyan aur focus
    // ------------------------------------------------------------------

    override suspend fun listApps(): List<CuAppInfo> {
        val service = HermesAccessibilityService.instance ?: return emptyList()
        val pm = context.packageManager
        val byPackage = LinkedHashMap<String, MutableList<AccessibilityWindowInfo>>()
        for (window in service.windowList()) {
            val pkg = try {
                window.root?.packageName?.toString()
            } catch (_: Exception) {
                null
            } ?: continue
            byPackage.getOrPut(pkg) { mutableListOf() }.add(window)
        }
        return byPackage.map { (pkg, windows) ->
            val label = try {
                val info = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(info).toString()
            } catch (_: Exception) {
                pkg
            }
            CuAppInfo(
                name = label,
                packageName = pkg,
                windowCount = windows.size,
                active = windows.any { it.isActive }
            )
        }
    }

    override suspend fun listWindows(): List<CuWindowInfo> {
        val service = HermesAccessibilityService.instance ?: return emptyList()
        return service.windowList().map { window ->
            val rect = Rect()
            try {
                window.getBoundsInScreen(rect)
            } catch (_: Exception) {
                // bounds khaali rahenge — CuRect unknown banega
            }
            CuWindowInfo(
                id = window.id,
                packageName = try {
                    window.root?.packageName?.toString() ?: ""
                } catch (_: Exception) {
                    ""
                },
                title = window.title?.toString() ?: "",
                bounds = CuRect(rect.left, rect.top, rect.width(), rect.height()),
                active = window.isActive,
                focused = window.isFocused
            )
        }
    }

    override suspend fun focusApp(app: String, raiseWindow: Boolean): ActionResult {
        val pkg = resolvePackage(app)
            ?: return ActionResult(
                ok = false, action = "focus_app", code = "app_not_found",
                message = "app not found: '$app' (not an installed package and no launcher label matches)"
            )
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return ActionResult(
                ok = false, action = "focus_app", code = "app_not_found",
                message = "app '$app' ($pkg) has no launcher entry"
            )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            lastTarget = pkg
            ActionResult(
                ok = true, action = "focus_app", path = "launch_intent",
                message = "launched $pkg — on Android launching always brings the app to the front"
            )
        } catch (e: Exception) {
            ActionResult(
                ok = false, action = "focus_app",
                message = "could not launch $pkg: ${e.message ?: e::class.simpleName}"
            )
        }
    }
}
