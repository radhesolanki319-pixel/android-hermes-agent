package com.hermes.agent.tools

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * android_camera — FINAL_PLAN Kadam 5.
 *
 * Asal roop: `tools/android_tools.py` ka `android_camera_tool` — Python
 * me `termux-camera-photo -c <id> <path>` (15s timeout). Yaha wahi kaam
 * **Camera2 API se seedha** hota hai: back/front camera se JPEG photo,
 * app ke apne photos folder me (dusri app ki DCIM me likhne ke liye
 * shared-storage anumati chahiye hoti — isiliye default app ke andar
 * hai; `output_path` bhi app ke files ke andar hi sulajhta hai).
 *
 * CameraX dependency nahi li gayi — Camera2 framework me hi hai aur
 * is ek kaam ke liye kaafi hai.
 *
 * Natija asal jaisa: status + path + camera + size_bytes.
 */
class AndroidCameraTool(private val context: Context) : ToolHandler {

    override val name: String = "android_camera"
    override val description: String =
        "Capture a photo snapshot using the phone camera (back or front). Returns image path, " +
            "which can then be passed to vision_analyze to see/inspect what the camera captured."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "camera": {"type": "string", "enum": ["back", "front"], "description": "Which camera to use: 'back' (default) or 'front' (selfie)."},
            "output_path": {"type": "string", "description": "Optional output filepath inside the app files (default: photos/photo_<timestamp>.jpg)."}
          },
          "required": []
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

    /**
     * Camera tabhi uplabdh jab CAMERA anumati mili ho — bina anumati
     * tool model ko dikhega hi nahi (asal `check_fn` wala niyam).
     */
    override fun isAvailable(): Boolean =
        ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val camera = with(ToolJson) { args.string("camera", "back") }?.trim()?.lowercase() ?: "back"
        val outputPath = with(ToolJson) { args.string("output_path") }
        val dest = resolveDest(outputPath)
            ?: return@withContext ToolJson.error(
                "android_camera: output_path app ke files ke andar hona chahiye"
            )
        try {
            val bytes = capturePhoto(camera)
                ?: return@withContext ToolJson.error("Camera capture fail ho gaya (15s timeout)")
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
            ToolJson.ok {
                put("status", "Photo captured successfully")
                put("path", dest.absolutePath)
                put("camera", if (camera == "front") "front" else "back")
                put("size_bytes", bytes.size)
            }
        } catch (e: SecurityException) {
            ToolJson.error("Camera ke liye anumati nahi mili")
        } catch (e: Exception) {
            ToolJson.error("Camera capture fail: ${e.message ?: e::class.simpleName}")
        }
    }

    private fun resolveDest(outputPath: String?): File? {
        if (outputPath.isNullOrBlank()) {
            val dir = File(context.filesDir, "photos")
            return File(dir, "photo_${System.currentTimeMillis()}.jpg")
        }
        // output_path app ke filesDir ke andar hi sulajhta hai.
        return FileSandbox.resolve(context.filesDir, outputPath)
    }

    private fun cameraIdFor(facing: Int): String? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return null
        return try {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == facing
            }
        } catch (e: CameraAccessException) {
            null
        }
    }

    /**
     * Ek still JPEG photo lo. Callback wali Camera2 API ko coroutine
     * se joda gaya hai (CompletableDeferred + 15s timeout — asal
     * `termux-camera-photo` wali seema hu-ba-hu).
     */
    private suspend fun capturePhoto(camera: String): ByteArray? {
        val facing = if (camera == "front") {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cameraIdFor(facing)
            ?: throw IllegalStateException("Is phone par '$camera' camera nahi mili")
        val thread = HandlerThread("HermesCamera").apply { start() }
        val handler = Handler(thread.looper)
        val imageReady = CompletableDeferred<ByteArray>()
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        try {
            reader = ImageReader.newInstance(1920, 1080, ImageFormat.JPEG, 2)
            reader.setOnImageAvailableListener({ r ->
                try {
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    image.close()
                    imageReady.complete(bytes)
                } catch (e: Exception) {
                    imageReady.completeExceptionally(e)
                }
            }, handler)

            val opened = CompletableDeferred<CameraDevice>()
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    opened.complete(d)
                }

                override fun onDisconnected(d: CameraDevice) {
                    opened.completeExceptionally(IllegalStateException("Camera disconnect ho gayi"))
                }

                override fun onError(d: CameraDevice, error: Int) {
                    opened.completeExceptionally(
                        IllegalStateException("Camera kholne me galti (code $error)")
                    )
                }
            }, handler)
            val cameraDevice = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { opened.await() }
                ?: throw IllegalStateException("Camera kholne me timeout")

            val sessionReady = CompletableDeferred<CameraCaptureSession>()
            cameraDevice.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        sessionReady.complete(s)
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        sessionReady.completeExceptionally(
                            IllegalStateException("Capture session ban nahi paya")
                        )
                    }
                },
                handler
            )
            val captureSession = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { sessionReady.await() }
                ?: throw IllegalStateException("Capture session timeout")

            val request = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            }.build()
            captureSession.capture(request, null, handler)

            return withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { imageReady.await() }
        } finally {
            try { session?.close() } catch (e: Exception) { /* band karte hue galti nazarandaaz */ }
            try { device?.close() } catch (e: Exception) { /* band karte hue galti nazarandaaz */ }
            try { reader?.close() } catch (e: Exception) { /* band karte hue galti nazarandaaz */ }
            thread.quitSafely()
        }
    }

    companion object {
        /** Asal 15s timeout (termux-camera-photo wala). */
        const val CAPTURE_TIMEOUT_MS: Long = 15_000L
    }
}
