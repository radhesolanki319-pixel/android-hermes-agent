package com.hermes.agent.tools

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * android_display — FINAL_PLAN §3d me chhoda gaya 7va Android tool, ab
 * uska imaandaar Android roop.
 *
 * Asal roop: `tools/android_tools.py` ka `android_display` — woh Termux
 * ke ek `screen-boost` script ko chalata tha
 * (`/data/data/com.termux/files/usr/bin/screen-boost <mode> [dim_level]`)
 * jo AMOLED calibration, Eye Protection aur Extra Dim badalta tha.
 * Script na mile toh asal natija sirf `{"error": "screen-boost utility
 * not found"}` tha; mile toh `{"success", "mode", "output"}`.
 *
 * Android par sach yeh hai:
 * - Eye Protection (Night Display) aur Extra Dim asal me system ki
 *   secure settings hain (`night_display_activated`,
 *   `reduce_bright_colors_activated` / `reduce_bright_colors_level`) —
 *   padhna har app ko milta hai, badalna sirf tab jab app ke paas
 *   WRITE_SECURE_SETTINGS anumati ho (adb se di ja sakti hai).
 * - Extra Dim Android 12 (API 31) se pehle hai hi nahi.
 * - Cinema wali saturation boost ke liye Android kisi aam app ko koi
 *   API deta hi nahi — woh sirf system/OEM display settings badal
 *   sakti hain. Isiliye cinema mode nakli kamyabi NAHI dikhata; saaf
 *   unavailable natija deta hai, bilkul asal ke "utility not found"
 *   wale bartav jaisa.
 *
 * Naam, schema aur natije ki chaabi asal jaisi hi hain, taaki model ko
 * kuch naya seekhna na pade.
 */

/** Jo calibration maan padhe ja sakte hain, unki ek tasveer. */
data class DisplayCalibration(
    val nightDisplayOn: Boolean?,
    val extraDimOn: Boolean?,
    val extraDimLevel: Int?,
    val extraDimSupported: Boolean,
)

/**
 * System display-calibration settings ke upar ki parat (seam) — asal
 * kaam [AndroidDisplayControl] karta hai; jaanch me nakli roop lag
 * sakta hai taaki bina phone ke bartav pakka ho jaye.
 */
interface DisplayControl {
    /** WRITE_SECURE_SETTINGS mili hai ya nahi — badlav ki shart. */
    fun canWriteCalibration(): Boolean

    /** Abhi ki calibration padho (bina anumati ke bhi milti hai). */
    fun readCalibration(): DisplayCalibration

    /** Eye Protection on/off; na ho paya toh false. */
    fun setNightDisplay(on: Boolean): Boolean

    /** Extra Dim on/off (+ level 1-100 jab on ho); unsupported ya fail toh false. */
    fun setExtraDim(on: Boolean, level: Int): Boolean
}

/** Asal [DisplayControl] — seedha `Settings.Secure` se. */
class AndroidDisplayControl(private val context: Context) : DisplayControl {

    override fun canWriteCalibration(): Boolean =
        context.checkSelfPermission(WRITE_SECURE_SETTINGS_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

    override fun readCalibration(): DisplayCalibration = DisplayCalibration(
        nightDisplayOn = readSecureFlag(KEY_NIGHT_DISPLAY_ACTIVATED),
        extraDimOn = readSecureFlag(KEY_REDUCE_BRIGHT_COLORS_ACTIVATED),
        extraDimLevel = readSecureInt(KEY_REDUCE_BRIGHT_COLORS_LEVEL),
        extraDimSupported = extraDimSupported(),
    )

    override fun setNightDisplay(on: Boolean): Boolean =
        writeSecureInt(KEY_NIGHT_DISPLAY_ACTIVATED, if (on) 1 else 0)

    override fun setExtraDim(on: Boolean, level: Int): Boolean {
        if (!extraDimSupported()) return false
        if (!writeSecureInt(KEY_REDUCE_BRIGHT_COLORS_ACTIVATED, if (on) 1 else 0)) {
            return false
        }
        // Level sirf on karte waqt likha jata hai; off me uska koi matlab nahi.
        return !on || writeSecureInt(KEY_REDUCE_BRIGHT_COLORS_LEVEL, level)
    }

    private fun extraDimSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private fun readSecureInt(key: String): Int? = try {
        val value = Settings.Secure.getInt(context.contentResolver, key, -1)
        if (value == -1) null else value
    } catch (e: Exception) {
        null
    }

    private fun readSecureFlag(key: String): Boolean? =
        readSecureInt(key)?.let { it != 0 }

    private fun writeSecureInt(key: String, value: Int): Boolean = try {
        Settings.Secure.putInt(context.contentResolver, key, value)
    } catch (e: Exception) {
        // SecurityException aam hai — anumati na ho toh putInt wahi phenkta hai.
        false
    }

    companion object {
        const val WRITE_SECURE_SETTINGS_PERMISSION: String =
            "android.permission.WRITE_SECURE_SETTINGS"
        const val KEY_NIGHT_DISPLAY_ACTIVATED: String = "night_display_activated"
        const val KEY_REDUCE_BRIGHT_COLORS_ACTIVATED: String =
            "reduce_bright_colors_activated"
        const val KEY_REDUCE_BRIGHT_COLORS_LEVEL: String =
            "reduce_bright_colors_level"
    }
}

class AndroidDisplayTool(private val control: DisplayControl) {

    constructor(context: Context) : this(AndroidDisplayControl(context))

    val display: ToolHandler = object : ToolHandler {
        override val name: String = "android_display"
        override val description: String =
            "Control phone AMOLED display calibration, Eye Protection, Extra Dim, and 4K Cinema saturation boost."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "mode": {"type": "string", "enum": ["comfort", "cinema", "normal", "status"], "description": "Display mode: 'comfort' (Eye Protection + Extra Dim), 'cinema' (Pure 4K DCI-P3 Vibrant), 'normal' (Factory default), 'status' (Current calibration)."},
                "dim_level": {"type": "integer", "description": "Extra dim intensity level (1-100, default 40). Applicable in comfort mode."}
              },
              "required": ["mode"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        /**
         * Tool hamesha uplabdh hai: `status` padhne ke liye koi anumati
         * nahi chahiye. Badlav wale mode apni anumati ki halat natije me
         * saaf batate hain (asal `check_fn` sirf Termux ki maujudgi
         * dekhta tha; yaha uplabdhata mode ke hisaab se natije me hai).
         */
        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String =
            withContext(Dispatchers.IO) {
                val args = ToolJson.parseArgs(argsJson)
                // Asal handler ki tarah: mode na mile toh "status",
                // dim_level na mile toh 40, aur level hamesha 1-100 me.
                val mode = with(ToolJson) { args.string("mode") }
                    ?.trim()?.lowercase() ?: "status"
                val dimLevel = (with(ToolJson) { args.int("dim_level") }
                    ?: DEFAULT_DIM_LEVEL).coerceIn(1, 100)
                when (mode) {
                    "status" -> statusResult()
                    "comfort" -> comfortResult(dimLevel)
                    "normal" -> normalResult()
                    "cinema" -> cinemaResult()
                    else -> ToolJson.error(
                        "Invalid mode. Use 'comfort', 'cinema', 'normal' or 'status'."
                    )
                }
            }

        private fun statusResult(): String {
            val state = control.readCalibration()
            val output = buildString {
                append("night_display=").append(onOff(state.nightDisplayOn))
                if (state.extraDimSupported) {
                    append(", extra_dim=").append(onOff(state.extraDimOn))
                    append(", extra_dim_level=")
                        .append(state.extraDimLevel?.toString() ?: "unknown")
                } else {
                    append(", extra_dim=unsupported (Android 12 se pehle nahi hai)")
                }
            }
            return ToolJson.ok {
                put("mode", "status")
                put("output", output)
            }
        }

        private fun comfortResult(dimLevel: Int): String {
            if (!control.canWriteCalibration()) return noWritePermissionResult()
            val state = control.readCalibration()
            val nightOk = control.setNightDisplay(true)
            val extraOk = if (state.extraDimSupported) {
                control.setExtraDim(true, dimLevel)
            } else {
                false
            }
            val output = buildString {
                append("Eye Protection ").append(if (nightOk) "on" else "on NAHI ho paya")
                if (state.extraDimSupported) {
                    append(", Extra Dim ")
                        .append(if (extraOk) "on (level $dimLevel)" else "on NAHI ho paya")
                } else {
                    append(", Extra Dim is Android version par hai hi nahi")
                }
            }
            val success = nightOk && (!state.extraDimSupported || extraOk)
            return modeResult(success, "comfort", output)
        }

        private fun normalResult(): String {
            if (!control.canWriteCalibration()) return noWritePermissionResult()
            val state = control.readCalibration()
            val nightOk = control.setNightDisplay(false)
            val extraOk = if (state.extraDimSupported) {
                control.setExtraDim(false, state.extraDimLevel ?: DEFAULT_DIM_LEVEL)
            } else {
                false
            }
            val output = buildString {
                append("Factory default: Eye Protection ")
                    .append(if (nightOk) "off" else "off NAHI ho paya")
                if (state.extraDimSupported) {
                    append(", Extra Dim ").append(if (extraOk) "off" else "off NAHI ho paya")
                }
            }
            val success = nightOk && (!state.extraDimSupported || extraOk)
            return modeResult(success, "normal", output)
        }

        private fun cinemaResult(): String = unavailableResult(
            "cinema mode unavailable: Android kisi aam app ko display " +
                "saturation/calibration badalne ki API deta hi nahi — yeh " +
                "sirf system/OEM display settings se badal sakta hai"
        )

        private fun noWritePermissionResult(): String = unavailableResult(
            "display calibration unavailable: app ke paas " +
                "WRITE_SECURE_SETTINGS anumati nahi hai, isliye Android " +
                "use Eye Protection / Extra Dim badalne nahi dega (anumati " +
                "adb se mil sakti hai: pm grant <package> " +
                "android.permission.WRITE_SECURE_SETTINGS)"
        )

        private fun onOff(value: Boolean?): String = when (value) {
            true -> "on"
            false -> "off"
            null -> "unknown"
        }

        /** Asal kamyabi wala aavaran: `success` + `mode` + `output`. */
        private fun modeResult(success: Boolean, mode: String, output: String): String =
            kotlinx.serialization.json.Json.encodeToString(
                JsonElement.serializer(),
                buildJsonObject {
                    put("success", success)
                    put("mode", mode)
                    put("output", output)
                }
            )

        /**
         * Asal ke "screen-boost utility not found" wala aavaran — sirf
         * `error` chaabi, nakli `success` nahi.
         */
        private fun unavailableResult(message: String): String =
            kotlinx.serialization.json.Json.encodeToString(
                JsonElement.serializer(),
                buildJsonObject {
                    put("error", message)
                }
            )
    }

    /** Registry me darj karne ke liye saare tools (abhi ek hi hai). */
    fun all(): List<ToolHandler> = listOf(display)

    companion object {
        /** Asal schema ke hisaab se dim_level ka default. */
        const val DEFAULT_DIM_LEVEL: Int = 40
    }
}
