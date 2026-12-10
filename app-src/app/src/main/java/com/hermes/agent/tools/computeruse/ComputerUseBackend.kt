package com.hermes.agent.tools.computeruse

import kotlinx.coroutines.delay

/**
 * Computer-use backend ka Android roop — asal
 * `tools/computer_use/backend.py` ke `ComputerUseBackend` ABC ka
 * Kotlin anuvaad.
 *
 * Asal me backend cua-driver hota hai (macOS/Windows/Linux desktop:
 * screenshot + AX tree + mouse/keyboard). Android par woh desktop
 * hai hi nahi — isiliye yeh interface wahi aakriti (shapes) rakhta
 * hai, par uska Android amal phone ki apni screen hai:
 * AccessibilityService se UI tree + gestures, aur screenshot
 * MediaProjection ya accessibility ke takeScreenshot se.
 *
 * Niyam (asal provider contract se): jo action driver nahi kar
 * sakta, woh `ActionResult(ok=false, code="unsupported_action")`
 * deta hai — schema nahi badalta, aur nakli kamyabi kabhi nahi.
 */

/** Screen par ek aayat (logical px, top-left origin). */
data class CuRect(val x: Int, val y: Int, val w: Int, val h: Int) {
    val centerX: Int get() = x + w / 2
    val centerY: Int get() = y + h / 2

    fun toList(): List<Int> = listOf(x, y, w, h)

    companion object {
        /** Saare zero = geometry agyaat (asal `_bounds_unknown`). */
        fun isUnknown(r: CuRect?): Boolean = r == null || (r.x == 0 && r.y == 0 && r.w == 0 && r.h == 0)
    }
}

/**
 * Ek interactable element — asal `UIElement`.
 * `bounds` null = geometry agyaat; aise element par index se hi
 * kaam hoga, coordinate kabhi nahi banege (asal niyam).
 */
data class UIElement(
    /** 1-based SOM index (capture ke kram me). */
    val index: Int,
    /** Android roop me view ka class name (asal AX role ki jagah). */
    val role: String,
    val label: String = "",
    val bounds: CuRect? = null,
    /** Owning app ka package name. */
    val app: String = "",
    val attributes: Map<String, Any?> = emptyMap()
)

/**
 * Ek capture ka natija — asal `CaptureResult`.
 * mode="vision" → sirf pngBytes; mode="ax" → sirf elements;
 * mode="som" → dono (Android roop me number wale overlay screenshot
 * par bane hote hain jab backend unhe bana paye).
 */
data class CaptureResult(
    val mode: String,
    val width: Int,
    val height: Int,
    val pngBytes: ByteArray? = null,
    val elements: List<UIElement> = emptyList(),
    /** Target app (package name) jiske liye capture hua. */
    val app: String = "",
    val windowTitle: String = "",
    /** Aisi salah jo capture lane khud deti hai (jaise image uplabdh na ho). */
    val note: String = ""
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CaptureResult) return false
        return mode == other.mode && width == other.width && height == other.height &&
            (pngBytes?.contentEquals(other.pngBytes ?: ByteArray(0)) ?: (other.pngBytes == null)) &&
            elements == other.elements && app == other.app &&
            windowTitle == other.windowTitle && note == other.note
    }

    override fun hashCode(): Int {
        var r = mode.hashCode()
        r = 31 * r + width
        r = 31 * r + height
        r = 31 * r + (pngBytes?.contentHashCode() ?: 0)
        r = 31 * r + elements.hashCode()
        r = 31 * r + app.hashCode()
        r = 31 * r + windowTitle.hashCode()
        r = 31 * r + note.hashCode()
        return r
    }
}

/**
 * Kisi bhi action ka natija — asal `ActionResult`.
 * `ok` sirf transport/action ki kamyabi hai; asal faisla
 * `effect`/`escalation` (structured verdict) se hota hai.
 */
data class ActionResult(
    val ok: Boolean,
    val action: String,
    val message: String = "",
    val capture: CaptureResult? = null,
    /** Read-back se pushti: true = pakka, false = apusht, null = lagu nahi. */
    val verified: Boolean? = null,
    /** "confirmed" | "unverifiable" | "suspected_noop" */
    val effect: String? = null,
    /** {"recommended": "px"|"foreground"|"page", "reason": str} — jab driver agli seedhi sujhaye. */
    val escalation: Map<String, Any?>? = null,
    /** Jo delivery rung asal me chali (jaise "ax", "gesture"). */
    val path: String? = null,
    /** Tree me koi actionable element nahi mila (px se kaam karo). */
    val degraded: Boolean? = null,
    /** Mangaa gaya delivery_mode, wapas goonj. */
    val deliveryMode: String? = null,
    /** Mana karne ka code, jaise "unsupported_action", "stale_element". */
    val code: String? = null,
    val meta: Map<String, Any?> = emptyMap()
)

/** `list_apps` ki ek pankti — asal me bundle id, pid, window count hota hai; Android par pid nahi milta. */
data class CuAppInfo(
    val name: String,
    val packageName: String,
    val windowCount: Int,
    val active: Boolean
)

/** `list_windows` ki ek pankti. */
data class CuWindowInfo(
    val id: Int,
    val packageName: String,
    val title: String,
    val bounds: CuRect? = null,
    val active: Boolean = false,
    val focused: Boolean = false
)

/**
 * Backend interface — asal ABC ke saare methods, Kotlin suspend
 * roop me. `element` args hamesha pichle capture ke 1-based SOM
 * index hain. `button` = left|right|middle; `modifiers` key naamon
 * ki soochi; `direction` = up|down|left|right, `amount` wheel ticks.
 */
interface ComputerUseBackend {
    /** Is samay phone par backend asal me uplabdh hai ya nahi (asal check_fn). */
    fun isAvailable(): Boolean

    /**
     * Pichle capture/focus_app ka sticky target app (package name);
     * input actions hamesha isi par jate hain (asal `_last_app`).
     * Pata na ho toh null — guard fail-open rehta hai.
     */
    val lastTargetApp: String?

    suspend fun capture(mode: String = "som", app: String? = null, windowId: Int? = null): CaptureResult

    suspend fun click(
        element: Int? = null, x: Int? = null, y: Int? = null,
        button: String = "left", clickCount: Int = 1, modifiers: List<String> = emptyList()
    ): ActionResult

    suspend fun drag(
        fromElement: Int? = null, toElement: Int? = null,
        fromXy: Pair<Int, Int>? = null, toXy: Pair<Int, Int>? = null,
        button: String = "left", modifiers: List<String> = emptyList()
    ): ActionResult

    suspend fun scroll(
        direction: String, amount: Int = 3, element: Int? = null,
        x: Int? = null, y: Int? = null, modifiers: List<String> = emptyList()
    ): ActionResult

    suspend fun typeText(text: String): ActionResult

    suspend fun key(keys: String): ActionResult

    suspend fun listApps(): List<CuAppInfo>

    suspend fun listWindows(): List<CuWindowInfo>

    suspend fun focusApp(app: String, raiseWindow: Boolean = false): ActionResult

    suspend fun setValue(value: String, element: Int? = null): ActionResult

    /** Asal default implementation: zyada se zyada 30 second. */
    suspend fun wait(seconds: Double): ActionResult {
        val clamped = seconds.coerceIn(0.0, 30.0)
        delay((clamped * 1000).toLong())
        return ActionResult(ok = true, action = "wait", message = "waited ${"%.2f".format(clamped)}s")
    }
}

private val JPEG_SOF_MARKERS = setOf(
    0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
    0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF
)

/**
 * PNG / JPEG bytes se (width, height); na padh sake toh null.
 * Asal `image_dimensions_from_bytes` ka seedha port (PNG: IHDR;
 * JPEG: SOF marker tak segment walk).
 */
fun imageDimensionsFromBytes(raw: ByteArray): Pair<Int, Int>? {
    val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    if (raw.size >= 24 && raw.copyOfRange(0, 8).contentEquals(pngMagic)) {
        fun be32(off: Int): Int =
            ((raw[off].toInt() and 0xFF) shl 24) or ((raw[off + 1].toInt() and 0xFF) shl 16) or
                ((raw[off + 2].toInt() and 0xFF) shl 8) or (raw[off + 3].toInt() and 0xFF)
        return be32(16) to be32(20)
    }
    if (raw.size > 4 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte()) {
        var i = 2
        while (i + 9 < raw.size) {
            if (raw[i] != 0xFF.toByte()) {
                i += 1
                continue
            }
            var marker = raw[i + 1].toInt() and 0xFF
            i += 2
            while (marker == 0xFF && i < raw.size) {
                marker = raw[i].toInt() and 0xFF
                i += 1
            }
            if (marker == 0xD8 || marker == 0xD9) continue
            if (marker == 0xDA || i + 2 > raw.size) break
            val segmentLen = ((raw[i].toInt() and 0xFF) shl 8) or (raw[i + 1].toInt() and 0xFF)
            if (segmentLen < 2 || i + segmentLen > raw.size) break
            if (marker in JPEG_SOF_MARKERS && segmentLen >= 7) {
                val height = ((raw[i + 3].toInt() and 0xFF) shl 8) or (raw[i + 4].toInt() and 0xFF)
                val width = ((raw[i + 5].toInt() and 0xFF) shl 8) or (raw[i + 6].toInt() and 0xFF)
                return width to height
            }
            i += segmentLen
        }
    }
    return null
}
