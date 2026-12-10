package com.hermes.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * Computer-use ki asal Android neev — AccessibilityService.
 *
 * §6 `computer_use` ka Android roop: desktop hai hi nahi, isliye
 * agent phone ki apni screen chalata hai. Android kisi app ko yeh
 * taakat khud se nahi deta — user ko Settings > Accessibility me
 * is service ko haath se chalu karna padta hai; app use chalu
 * NAHI kar sakti. Service band ho toh instance null rehta hai
 * aur backend har action par saaf "uplabdh nahi" kehta hai —
 * nakli tap ya nakli screenshot kabhi nahi banta.
 *
 * Yeh class sirf kachche Android amal rakhti hai (root node,
 * windows, gesture dispatch, global action, screenshot); element
 * chunna aur action ka tark `AndroidComputerUseBackend` me hai.
 *
 * Wiring baaki hai: AndroidManifest me is service ki ghoshna
 * (accessibility intent-filter + res/xml/hermes_accessibility_service.xml
 * meta-data) — woh kadam HermesApp/manifest wiring ke saath hoga.
 */
class HermesAccessibilityService : AccessibilityService() {

    companion object {
        /** Chal rahi service; band ho toh null. */
        @Volatile
        var instance: HermesAccessibilityService? = null
            private set

        /** Service user ne chalu ki hai ya nahi. */
        fun isEnabled(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Ghatnayein nahi chahiye — backend har capture par tree
        // taaza padhta hai (asal driver bhi poll karta hai).
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Kachche amal — backend ke liye
    // ------------------------------------------------------------------

    /** Abhi active window ki jad (root) node; na ho toh null. */
    fun activeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (_: Exception) {
        null
    }

    /** Saari dikhai dene wali windows (id ke saath). */
    fun windowList(): List<AccessibilityWindowInfo> = try {
        windows ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    /** Ek window ki jad node. */
    fun windowRoot(window: AccessibilityWindowInfo): AccessibilityNodeInfo? = try {
        window.root
    } catch (_: Exception) {
        null
    }

    /** Abhi input focus wala node (type ke liye). */
    fun focusedInputNode(): AccessibilityNodeInfo? = try {
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    } catch (_: Exception) {
        null
    }

    /**
     * Ek gesture chalao — natija callback se sach me milta hai:
     * true = gesture poora hua, false = radd/haira. 17-copy wali
     * file natija andekha karke hamesha kamyabi kehti thi; yaha
     * dispatchGesture ka asal natija hi lautta hai.
     *
     * @param points (x, y) jodo ki soochi — pehla moveTo, baaki lineTo
     * @param durationMs poore stroke ka samay
     */
    suspend fun dispatchGesturePath(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
        if (points.isEmpty()) return false
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val path = Path()
                path.moveTo(points[0].first, points[0].second)
                for (i in 1 until points.size) {
                    path.lineTo(points[i].first, points[i].second)
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(
                        GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(1))
                    )
                    .build()
                val accepted = try {
                    dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                } catch (_: Exception) {
                    false
                }
                if (!accepted && cont.isActive) cont.resume(false)
            }
        }
    }

    /** Do-alag tap wala double gesture (double_click ke liye do stroke, samay ke antar ke saath). */
    suspend fun dispatchDoubleTap(x: Float, y: Float): Boolean {
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                fun stroke(startMs: Long): GestureDescription.StrokeDescription {
                    val path = Path()
                    path.moveTo(x, y)
                    return GestureDescription.StrokeDescription(path, startMs, 60)
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(stroke(0))
                    .addStroke(stroke(180))
                    .build()
                val accepted = try {
                    dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                } catch (_: Exception) {
                    false
                }
                if (!accepted && cont.isActive) cont.resume(false)
            }
        }
    }

    /** Global action (back/home/recents...) — asal natija lautta hai. */
    fun globalAction(action: Int): Boolean = try {
        performGlobalAction(action)
    } catch (_: Exception) {
        false
    }

    /** Node par ek accessibility action — asal natija lautta hai. */
    fun nodeAction(node: AccessibilityNodeInfo, action: Int, args: Bundle? = null): Boolean = try {
        if (args != null) node.performAction(action, args) else node.performAction(action)
    } catch (_: Exception) {
        false
    }

    /**
     * Accessibility ke apne takeScreenshot se PNG bytes
     * (API 30+; usse neeche ya galti par null — nakli image kabhi
     * nahi). Yeh MediaProjection ka ek vikalp hai; dusra rasta
     * `MediaProjectionScreenCaptureSource` hai.
     */
    suspend fun screenshotPng(): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val result = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<ScreenshotResult?> { cont ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                if (cont.isActive) cont.resume(screenshot)
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        } ?: return null
        return try {
            val buffer = result.hardwareBuffer
            val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
            buffer.close()
            if (bitmap == null) {
                null
            } else {
                val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                bitmap.recycle()
                if (copy == null) {
                    null
                } else {
                    val out = ByteArrayOutputStream()
                    copy.compress(Bitmap.CompressFormat.PNG, 100, out)
                    copy.recycle()
                    out.toByteArray()
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
