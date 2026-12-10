package com.hermes.agent.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.BatteryManager
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Android phone tools, hissa 1 — FINAL_PLAN Kadam 5.
 *
 * Asal roop: `tools/android_tools.py` ke pehle 4 tools (torch, battery,
 * clipboard, vibrate). Python me har kaam Termux-API command
 * (`termux-torch`, `termux-battery-status` ...) par tika tha; yaha wahi
 * 4 kaam **Android ke seedhe APIs** se honge — bina Termux ke, tez aur
 * pakka (notes/tools §5 ⭐). Naam, args aur JSON natija asal jaisa hi
 * hai, taaki model ko kuch naya seekhna na pade.
 *
 * ⭐ FINAL_PLAN §3a: torch `CameraManager.setTorchMode` se chalta hai —
 * PowerManager se NAHI (Claude Code ke plan ki galti sudhaari gayi).
 *
 * 7va tool (android_display) yaha NAHI hai — woh alag file
 * `AndroidDisplayTool.kt` me hai (uska imaandaar Android roop).
 */
class AndroidTools(private val context: Context) {

    /** Flash wali pehli camera id (torch ke liye); na ho toh null. */
    private fun torchCameraId(): String? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return null
        return try {
            val ids = manager.cameraIdList
            // Pehle peeche wali flash camera, phir koi bhi flash camera.
            ids.firstOrNull { id ->
                val chars = manager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------
    // android_torch
    // ------------------------------------------------------------------

    val torch: ToolHandler = object : ToolHandler {
        override val name: String = "android_torch"
        override val description: String = "Turn the phone flashlight/torch ON or OFF."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["on", "off"], "description": "Action to perform: 'on' to enable torch, 'off' to disable torch."}
              },
              "required": ["action"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        /**
         * Torch tabhi uplabdh jab flash wali camera ho AUR camera ki
         * anumati mili ho (setTorchMode ko CAMERA permission chahiye).
         * Anumati na ho toh tool model ko dikhega hi nahi — asal
         * `check_fn` wala niyam (notes/tools §3).
         */
        override fun isAvailable(): Boolean =
            hasCameraPermission() && torchCameraId() != null

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val action = with(ToolJson) { args.string("action") }?.trim()?.lowercase()
            if (action != "on" && action != "off") {
                return@withContext ToolJson.error("Invalid action. Use 'on' or 'off'.")
            }
            val cameraId = torchCameraId()
                ?: return@withContext ToolJson.error("Is phone par flash wali camera nahi mili")
            try {
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                manager.setTorchMode(cameraId, action == "on")
                ToolJson.ok {
                    put("status", "Torch turned ${action.uppercase()}")
                    put("action", action)
                }
            } catch (e: SecurityException) {
                ToolJson.error("Torch ke liye camera ki anumati nahi mili")
            } catch (e: Exception) {
                ToolJson.error("Failed to set torch: ${e.message ?: e::class.simpleName}")
            }
        }
    }

    // ------------------------------------------------------------------
    // android_battery
    // ------------------------------------------------------------------

    val battery: ToolHandler = object : ToolHandler {
        override val name: String = "android_battery"
        override val description: String =
            "Get real-time battery status, percentage, health, charging state, and temperature."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "detailed": {"type": "boolean", "description": "Whether to return full raw telemetry details."}
              },
              "required": []
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        /** Battery hamesha uplabdh hai — koi anumati nahi chahiye. */
        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val detailed = with(ToolJson) { args.bool("detailed") }
            val intent = context.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            ) ?: return@withContext ToolJson.error("Battery ki halat nahi mili")
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percentage = if (level >= 0 && scale > 0) (level * 100 / scale) else null
            val status = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "CHARGING"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "DISCHARGING"
                BatteryManager.BATTERY_STATUS_FULL -> "FULL"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "NOT_CHARGING"
                else -> "UNKNOWN"
            }
            val health = when (intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "GOOD"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "OVERHEAT"
                BatteryManager.BATTERY_HEALTH_DEAD -> "DEAD"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "OVER_VOLTAGE"
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "UNSPECIFIED_FAILURE"
                BatteryManager.BATTERY_HEALTH_COLD -> "COLD"
                else -> "UNKNOWN"
            }
            val temperatureTenths =
                intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val temperature = if (temperatureTenths != Int.MIN_VALUE) temperatureTenths / 10.0 else null
            val plugged = when (intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
                BatteryManager.BATTERY_PLUGGED_AC -> "AC"
                BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "WIRELESS"
                else -> "UNPLUGGED"
            }
            if (!detailed) {
                ToolJson.ok {
                    percentage?.let { put("percentage", it) }
                    put("status", status)
                    put("health", health)
                    temperature?.let { put("temperature", it) }
                    put("plugged", plugged)
                }
            } else {
                val telemetry = buildJsonObject {
                    percentage?.let { put("percentage", it) }
                    put("status", status)
                    put("health", health)
                    temperature?.let { put("temperature", it) }
                    put("plugged", plugged)
                    put(
                        "voltage_mv",
                        intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
                    )
                    put(
                        "technology",
                        intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "UNKNOWN"
                    )
                    put("level", level)
                    put("scale", scale)
                }
                ToolJson.ok {
                    put("telemetry", telemetry)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // android_clipboard
    // ------------------------------------------------------------------

    val clipboard: ToolHandler = object : ToolHandler {
        override val name: String = "android_clipboard"
        override val description: String = "Read from or write to the device clipboard."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["get", "set"], "description": "'get' to read clipboard content, 'set' to copy text to clipboard."},
                "text": {"type": "string", "description": "The text to copy to the clipboard (required when action is 'set')."}
              },
              "required": ["action"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val action = with(ToolJson) { args.string("action") }?.trim()?.lowercase()
            val manager =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@withContext ToolJson.error("Clipboard nahi mila")
            when (action) {
                "get" -> {
                    // Android 12+ par background se clipboard padhna khaali
                    // mil sakta hai — jo mila wahi sach bataya jata hai.
                    val text = manager.primaryClip
                        ?.getItemAt(0)?.coerceToText(context)?.toString()
                    ToolJson.ok {
                        put("clipboard_content", text ?: "")
                    }
                }
                "set" -> {
                    val text = with(ToolJson) { args.string("text") }
                        ?: return@withContext ToolJson.error("text argument is required when action='set'")
                    manager.setPrimaryClip(ClipData.newPlainText("Hermes", text))
                    ToolJson.ok {
                        put("status", "Text copied to clipboard")
                    }
                }
                else -> ToolJson.error("Unknown action: $action")
            }
        }
    }

    // ------------------------------------------------------------------
    // android_vibrate
    // ------------------------------------------------------------------

    val vibrate: ToolHandler = object : ToolHandler {
        override val name: String = "android_vibrate"
        override val description: String = "Trigger phone haptic vibration feedback."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "duration_ms": {"type": "integer", "description": "Vibration duration in milliseconds (default: 500, max: 3000)."}
              },
              "required": []
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        /** Vibrator ho toh uplabdh; VIBRATE permission normal hai. */
        override fun isAvailable(): Boolean {
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            return vibrator?.hasVibrator() == true
        }

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val requested = with(ToolJson) { args.long("duration_ms") } ?: 500L
            // Asal seema hu-ba-hu: kam se kam 50ms, zyada se zyada 3000ms.
            val duration = requested.coerceIn(50L, 3000L)
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                ?: return@withContext ToolJson.error("Is phone par vibrator nahi hai")
            try {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE)
                )
                ToolJson.ok {
                    put("status", "Vibrated for ${duration}ms")
                }
            } catch (e: Exception) {
                ToolJson.error("Failed to vibrate: ${e.message ?: e::class.simpleName}")
            }
        }
    }

    /** Chaaro tools ek saath (registry me darj karne ke liye). */
    fun all(): List<ToolHandler> = listOf(torch, battery, clipboard, vibrate)
}
