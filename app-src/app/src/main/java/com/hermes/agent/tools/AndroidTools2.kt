package com.hermes.agent.tools

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.telephony.CellIdentityNr
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import android.view.Gravity
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.hermes.agent.MainActivity
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Android phone tools, hissa 2 — FINAL_PLAN Kadam 5 follow-up.
 *
 * Asal roop: `tools/android_tools.py` ke baaki 7 tools (notification,
 * toast, tts, wifi, telephony, system_status, volume). Python me har
 * kaam Termux-API command (`termux-notification`, `termux-toast`,
 * `termux-tts-speak`, `termux-wifi-*`, `termux-telephony-*`,
 * `termux-volume` ...) par tika tha; yaha wahi kaam **Android ke
 * seedhe APIs** se honge — bina Termux ke. Naam, args aur JSON natija
 * asal jaisa hi hai, taaki model ko kuch naya seekhna na pade.
 *
 * Farq (saaf likhe, chhupaye nahi):
 * - `android_system_status` me asal file me Boss ke phone (iQOO Neo 10)
 *   ka naam/model hardcode tha — yaha `Build.*` se asal phone ki
 *   pehchan aati hai; thermal "34-35°C mandate" jaisi niji policy
 *   nahi likhi, asal battery temperature + thermal status aata hai.
 * - `android_toast` ke rang (bg_color/text_color): Android 11+ par
 *   custom toast view band hai, isliye saada system toast dikhta hai
 *   aur natije me yeh saaf likha jata hai.
 * - `android_wifi` scan aur SSID ke liye location anumati chahiye
 *   (Android ka niyam); na ho toh saaf galti, crash nahi.
 * - `android_telephony` ke kuch fields ke liye READ_PHONE_STATE
 *   chahiye; na ho toh saaf galti.
 * - `android_notification` ko Android 13+ par POST_NOTIFICATIONS
 *   runtime anumati chahiye; na ho toh saaf galti.
 *
 * 8va tool (`freellm_ai_query`) alag file me hai
 * (`tools/FreellmQueryTool.kt`) — use provider layer chahiye hota hai.
 */
class AndroidTools2(private val context: Context) {

    // ------------------------------------------------------------------
    // android_notification
    // ------------------------------------------------------------------

    val notification: ToolHandler = object : ToolHandler {
        override val name: String = "android_notification"
        override val description: String =
            "Send or clear Android status bar notifications and heads-up alerts with custom title, content, sound, and vibration."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["notify", "remove"], "description": "'notify' to show a notification, 'remove' to cancel/clear it."},
                "title": {"type": "string", "description": "Notification title (e.g. 'Task Complete', 'JARVIS Alert')."},
                "content": {"type": "string", "description": "Notification body text."},
                "id": {"type": "string", "description": "Unique notification ID (optional, used to update or remove)."},
                "priority": {"type": "string", "enum": ["low", "normal", "high", "max"], "description": "Alert priority (default: 'high')."},
                "vibrate_ms": {"type": "integer", "description": "Vibration duration in milliseconds (default: 200)."},
                "sound": {"type": "boolean", "description": "Play alert sound (default: true)."}
              },
              "required": ["action"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val action = with(ToolJson) { args.string("action", "notify") }?.trim()?.lowercase()
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return@withContext ToolJson.error("Notification manager nahi mila")
            if (action == "remove") {
                val id = with(ToolJson) { args.string("id") }
                    ?: return@withContext ToolJson.error("id parameter is required to remove notification")
                manager.cancel(notificationId(id))
                return@withContext ToolJson.ok {
                    put("action", "remove")
                    put("id", id)
                }
            }
            if (action != "notify") {
                return@withContext ToolJson.error("Unknown action: $action (notify/remove)")
            }
            // Android 13+ par notification ke liye runtime anumati chahiye.
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return@withContext ToolJson.error(
                    "Notification ki anumati nahi mili — Settings se notifications allow karo"
                )
            }
            val title = with(ToolJson) { args.string("title") }
            val content = with(ToolJson) { args.string("content") }
            if (title.isNullOrBlank() && content.isNullOrBlank()) {
                return@withContext ToolJson.error("title or content required for notification")
            }
            val id = with(ToolJson) { args.string("id") }
            val priority = with(ToolJson) { args.string("priority", "high") }
                ?.trim()?.lowercase() ?: "high"
            val vibrateMs = with(ToolJson) { args.int("vibrate_ms", 200) } ?: 200
            val sound = with(ToolJson) { args.bool("sound", true) }
            val importance = when (priority) {
                "low" -> NotificationManager.IMPORTANCE_LOW
                "normal" -> NotificationManager.IMPORTANCE_DEFAULT
                "max" -> NotificationManager.IMPORTANCE_MAX
                else -> NotificationManager.IMPORTANCE_HIGH
            }
            // Channel ek baar ban gaya toh uski sound/vibration badalti
            // nahi — isliye priority + sound ke hisaab se alag channel.
            val channelId = "hermes_tool_${priority}_${if (sound) "sound" else "silent"}"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(channelId, "Hermes ($priority)", importance)
                    .apply {
                        description = "Hermes agent ki notification"
                        if (vibrateMs > 0) {
                            enableVibration(true)
                            vibrationPattern = longArrayOf(0, vibrateMs.coerceIn(0, 3000).toLong())
                        } else {
                            enableVibration(false)
                        }
                        if (!sound) setSound(null, null)
                    }
                manager.createNotificationChannel(channel)
            }
            val openApp = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, channelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }.setContentTitle(title ?: "Hermes")
                .setContentText(content ?: "")
                .setStyle(Notification.BigTextStyle().bigText(content ?: ""))
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentIntent(openApp)
                .setAutoCancel(true)
            if (vibrateMs > 0) {
                @Suppress("DEPRECATION")
                builder.setVibrate(longArrayOf(0, vibrateMs.coerceIn(0, 3000).toLong()))
            }
            try {
                manager.notify(id?.let { notificationId(it) } ?: DEFAULT_NOTIFICATION_ID, builder.build())
            } catch (e: SecurityException) {
                return@withContext ToolJson.error("Notification ki anumati nahi mili")
            } catch (e: Exception) {
                return@withContext ToolJson.error("Failed to notify: ${e.message ?: e::class.simpleName}")
            }
            ToolJson.ok {
                put("action", "notify")
                title?.let { put("title", it) }
                content?.let { put("content", it) }
                id?.let { put("id", it) }
            }
        }
    }

    private fun notificationId(id: String): Int =
        id.toIntOrNull() ?: id.hashCode()

    // ------------------------------------------------------------------
    // android_toast
    // ------------------------------------------------------------------

    val toast: ToolHandler = object : ToolHandler {
        override val name: String = "android_toast"
        override val description: String = "Show an instant visual toast message on the Android phone screen."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "text": {"type": "string", "description": "Text message to display in toast."},
                "short": {"type": "boolean", "description": "True for short duration (~2s), False for long (~3.5s). Default: true."},
                "gravity": {"type": "string", "enum": ["top", "middle", "bottom"], "description": "Screen position of toast (default: 'bottom')."},
                "bg_color": {"type": "string", "description": "Background color (e.g. 'black', 'gray', 'white'). Default: 'black'."},
                "text_color": {"type": "string", "description": "Text color (e.g. 'white', 'cyan', 'red'). Default: 'white'."}
              },
              "required": ["text"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String {
            val args = ToolJson.parseArgs(argsJson)
            val text = with(ToolJson) { args.string("text") }
                ?: return ToolJson.error("text is required for toast")
            if (text.isBlank()) return ToolJson.error("text is required for toast")
            val short = with(ToolJson) { args.bool("short", true) }
            val gravity = with(ToolJson) { args.string("gravity", "bottom") }
                ?.trim()?.lowercase() ?: "bottom"
            val bgColor = with(ToolJson) { args.string("bg_color", "black") }
            val textColor = with(ToolJson) { args.string("text_color", "white") }
            // Toast hamesha main thread par dikhta hai.
            withContext(Dispatchers.Main) {
                val toast = Toast.makeText(
                    context.applicationContext, text,
                    if (short) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                )
                val gravityFlags = when (gravity) {
                    "top" -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    "middle" -> Gravity.CENTER
                    else -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                }
                toast.setGravity(gravityFlags, 0, 0)
                toast.show()
            }
            return ToolJson.ok {
                put("text", text)
                put("gravity", gravity)
                // Rang wale args asal schema me hain, par Android 11+
                // par custom toast view band hai — isliye saada system
                // toast dikhaya; yeh baat natije me saaf likhi hai.
                if (!bgColor.equals("black", ignoreCase = true) ||
                    !textColor.equals("white", ignoreCase = true)
                ) {
                    put(
                        "note",
                        "Android 11+ par toast ka rang badalna band hai — saada toast dikhaya " +
                            "(bg_color=$bgColor, text_color=$textColor lagu nahi hue)"
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // android_tts
    // ------------------------------------------------------------------

    /** Ek hi TextToSpeech engine poori app ke liye (baar-baar init mehenga hai). */
    private val ttsEngine: TtsEngine by lazy { TtsEngine(context.applicationContext) }

    val tts: ToolHandler = object : ToolHandler {
        override val name: String = "android_tts"
        override val description: String = "Speak text aloud through Android device speakers using native text-to-speech."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "text": {"type": "string", "description": "Text to speak aloud."},
                "rate": {"type": "number", "description": "Speech speed rate (0.5 to 2.0, default 1.0)."},
                "pitch": {"type": "number", "description": "Speech pitch (0.5 to 2.0, default 1.0)."},
                "stream": {"type": "string", "enum": ["music", "notification", "system", "alarm"], "description": "Audio stream (default: 'music')."}
              },
              "required": ["text"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val text = with(ToolJson) { args.string("text") }
                ?: return@withContext ToolJson.error("text is required for TTS")
            if (text.isBlank()) return@withContext ToolJson.error("text is required for TTS")
            val rate = (with(ToolJson) { args.double("rate", 1.0) } ?: 1.0).coerceIn(0.5, 2.0)
            val pitch = (with(ToolJson) { args.double("pitch", 1.0) } ?: 1.0).coerceIn(0.5, 2.0)
            val stream = with(ToolJson) { args.string("stream", "music") }
                ?.trim()?.lowercase() ?: "music"
            val ok = ttsEngine.speak(text, rate.toFloat(), pitch.toFloat(), stream)
                ?: return@withContext ToolJson.error(
                    "TTS engine shuru nahi hua — phone me TTS data/voice jaanch lo"
                )
            if (!ok) {
                return@withContext ToolJson.error(
                    "Is bhasha ke liye TTS voice nahi mili — phone ki TTS settings jaanch lo"
                )
            }
            ToolJson.ok {
                put("spoken_text", text)
                put("rate", rate)
                put("pitch", pitch)
            }
        }
    }

    /** TextToSpeech ka chhota wrapper — init async hota hai, isliye latch. */
    private class TtsEngine(appContext: Context) {
        private val ready = CompletableDeferred<Boolean>()
        private val tts = TextToSpeech(appContext) { status ->
            ready.complete(status == TextToSpeech.SUCCESS)
        }

        /**
         * Bolna — init ka 8s tak intezaar; `true` = bolna shuru hua,
         * `false` = bhasha/voice nahi mili, `null` = engine hi nahi utha.
         */
        suspend fun speak(text: String, rate: Float, pitch: Float, stream: String): Boolean? {
            val started = withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) { ready.await() } ?: return null
            if (!started) return null
            val langResult = tts.setLanguage(Locale.getDefault())
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return false
            }
            tts.setSpeechRate(rate)
            tts.setPitch(pitch)
            val usage = when (stream) {
                "notification" -> android.media.AudioAttributes.USAGE_NOTIFICATION
                "alarm" -> android.media.AudioAttributes.USAGE_ALARM
                "system" -> android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
                else -> android.media.AudioAttributes.USAGE_MEDIA
            }
            tts.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "hermes_tts")
            return result == TextToSpeech.SUCCESS
        }

        companion object {
            private const val TTS_INIT_TIMEOUT_MS = 8_000L
        }
    }

    // ------------------------------------------------------------------
    // android_wifi
    // ------------------------------------------------------------------

    val wifi: ToolHandler = object : ToolHandler {
        override val name: String = "android_wifi"
        override val description: String = "Inspect WiFi connection status, SSID, link speed, signal strength, or scan nearby networks."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["info", "scan"], "description": "'info' for current WiFi connection state, 'scan' for nearby access points."}
              },
              "required": []
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean =
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) != null

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val action = with(ToolJson) { args.string("action", "info") }?.trim()?.lowercase()
            val wifiManager = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return@withContext ToolJson.error("WifiManager nahi mila")
            if (action == "scan") return@withContext wifiScan(wifiManager)
            if (action != "info") {
                return@withContext ToolJson.error("Unknown action: $action (info/scan)")
            }
            if (!wifiManager.isWifiEnabled) {
                return@withContext ToolJson.ok {
                    put("wifi_enabled", false)
                }
            }
            val info = try {
                wifiManager.connectionInfo
            } catch (e: SecurityException) {
                return@withContext ToolJson.error(
                    "WiFi jaankari ke liye location anumati chahiye — Settings se allow karo"
                )
            } ?: return@withContext ToolJson.error("WiFi connection ki jaankari nahi mili")
            val ssid = info.ssid?.trim('"')?.takeIf { it != "<unknown ssid>" && it.isNotBlank() }
            ToolJson.ok {
                put("action", "info")
                put("wifi_enabled", true)
                ssid?.let { put("ssid", it) }
                info.bssid?.takeIf { it != "02:00:00:00:00:00" }?.let { put("bssid", it) }
                put("link_speed_mbps", info.linkSpeed)
                put("rssi_dbm", info.rssi)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    put("frequency_mhz", info.frequency)
                }
                put("ip_address", ipString(info.ipAddress))
                put("network_id", info.networkId)
            }
        }

        private fun wifiScan(wifiManager: WifiManager): String {
            // Scan ke liye location anumati + location on chahiye (Android niyam).
            if (ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.ACCESS_FINE_LOCATION
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return ToolJson.error(
                    "WiFi scan ke liye location anumati chahiye — Settings se allow karo"
                )
            }
            // ScanResult.timestamp boot se microseconds me hota hai —
            // isliye shuruwaat bhi elapsedRealtime se napni hai (wall
            // clock se milana galat hoga).
            val startedAtMicros = SystemClock.elapsedRealtime() * 1000L
            val started = try {
                wifiManager.startScan()
            } catch (e: SecurityException) {
                return ToolJson.error("WiFi scan ki anumati nahi mili")
            } catch (e: Exception) {
                return ToolJson.error("WiFi scan shuru nahi hua: ${e.message ?: e::class.simpleName}")
            }
            if (!started) {
                return ToolJson.error(
                    "WiFi scan shuru nahi hua — ho sakta hai scan throttled ho (Android har 2 min me 4 scan se zyada nahi deta)"
                )
            }
            // Scan ke natije aane ka thoda intezaar (zyada se zyada ~5s);
            // taaza natija milte hi ruk jao.
            var results: List<ScanResult> = emptyList()
            for (i in 0 until 10) {
                Thread.sleep(500)
                results = try {
                    wifiManager.scanResults
                } catch (e: SecurityException) {
                    return ToolJson.error("WiFi scan ki anumati nahi mili")
                }
                if (results.any { it.timestamp > startedAtMicros }) break
            }
            val fresh = results.filter { it.timestamp > startedAtMicros }
                .ifEmpty { results }
            val networks = buildJsonArray {
                fresh.sortedByDescending { it.level }.take(50).forEach { r ->
                    add(buildJsonObject {
                        put("ssid", r.SSID)
                        put("bssid", r.BSSID)
                        put("level_dbm", r.level)
                        put("frequency_mhz", r.frequency)
                        put("capabilities", r.capabilities)
                    })
                }
            }
            return ToolJson.ok {
                put("action", "scan")
                put("count", fresh.size)
                put("networks", networks)
            }
        }

        /** WifiManager ka int IP (little-endian) dotted-quad me. */
        private fun ipString(ip: Int): String =
            "${ip and 0xFF}.${(ip shr 8) and 0xFF}.${(ip shr 16) and 0xFF}.${(ip shr 24) and 0xFF}"
    }

    // ------------------------------------------------------------------
    // android_telephony
    // ------------------------------------------------------------------

    val telephony: ToolHandler = object : ToolHandler {
        override val name: String = "android_telephony"
        override val description: String = "Inspect cellular telephony state, SIM information, carrier, network type, and cell towers."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["device", "cell"], "description": "'device' for SIM/carrier info, 'cell' for cell tower diagnostics."}
              },
              "required": []
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean =
            context.getSystemService(Context.TELEPHONY_SERVICE) != null

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val action = with(ToolJson) { args.string("action", "device") }?.trim()?.lowercase()
            val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                ?: return@withContext ToolJson.error("TelephonyManager nahi mila")
            when (action) {
                "device" -> telephonyDevice(telephony)
                "cell" -> telephonyCells(telephony)
                else -> ToolJson.error("Unknown action: $action (device/cell)")
            }
        }

        private fun telephonyDevice(telephony: TelephonyManager): String {
            return try {
                val networkType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    networkTypeName(telephony.dataNetworkType)
                } else {
                    @Suppress("DEPRECATION")
                    networkTypeName(telephony.networkType)
                }
                ToolJson.ok {
                    put("action", "device")
                    put("phone_type", phoneTypeName(telephony.phoneType))
                    put("network_type", networkType)
                    put("is_network_roaming", telephony.isNetworkRoaming)
                    telephony.simOperatorName?.takeIf { it.isNotBlank() }?.let { put("sim_operator", it) }
                    telephony.simCountryIso?.takeIf { it.isNotBlank() }?.let { put("sim_country_iso", it) }
                    telephony.networkOperatorName?.takeIf { it.isNotBlank() }?.let { put("network_operator", it) }
                    telephony.networkCountryIso?.takeIf { it.isNotBlank() }?.let { put("network_country_iso", it) }
                    put("sim_state", simStateName(telephony.simState))
                }
            } catch (e: SecurityException) {
                ToolJson.error(
                    "Telephony jaankari ke liye READ_PHONE_STATE anumati chahiye — Settings se allow karo"
                )
            } catch (e: Exception) {
                ToolJson.error("Telephony jaankari nahi mili: ${e.message ?: e::class.simpleName}")
            }
        }

        private fun telephonyCells(telephony: TelephonyManager): String {
            val cells = try {
                telephony.allCellInfo
            } catch (e: SecurityException) {
                return ToolJson.error(
                    "Cell jaankari ke liye READ_PHONE_STATE anumati chahiye — Settings se allow karo"
                )
            } catch (e: Exception) {
                return ToolJson.error("Cell jaankari nahi mili: ${e.message ?: e::class.simpleName}")
            } ?: return ToolJson.error("Cell jaankari nahi mili (location band ho sakta hai)")
            val list = buildJsonArray {
                cells.take(20).forEach { info ->
                    add(buildJsonObject {
                        put("registered", info.isRegistered)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put("signal_level", info.cellSignalStrength.level)
                        }
                        // CellInfoNr sirf API 29+ par hai — && ki wajah
                        // se purane phone par yeh class load hi nahi hogi.
                        when {
                            info is CellInfoLte -> {
                                put("type", "LTE")
                                put("ci", info.cellIdentity.ci)
                                put("pci", info.cellIdentity.pci)
                                put("tac", info.cellIdentity.tac)
                                put("rsrp_dbm", info.cellSignalStrength.rsrp)
                                put("rsrq_db", info.cellSignalStrength.rsrq)
                            }
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info is CellInfoNr -> {
                                // ⚠️ CI build fail (#48020280153 + #48040550703):
                                // `CellInfoNr.getCellIdentity()` SDK stub me
                                // base `CellIdentity` lautata hai — LTE/WCDMA
                                // jaisa covariant override IS stub me NAHI hai
                                // (javap se pakka: android-34 android.jar).
                                // Isliye `nci/pci/tac` ke liye identity ko
                                // khud `CellIdentityNr` me cast karna padta
                                // hai — na property, na getNci() method call
                                // base type par chalta hai. `as?` surakshit
                                // hai: asal phone par yeh hamesha NR identity
                                // hoti hai; na mile toh note ke saath NR.
                                // && guard barkarar — purane phone par yeh
                                // branch chalta hi nahi, class load nahi hogi.
                                val nrIdentity =
                                    (info as CellInfoNr).cellIdentity as? CellIdentityNr
                                put("type", "NR")
                                if (nrIdentity != null) {
                                    put("nci", nrIdentity.nci)
                                    put("pci", nrIdentity.pci)
                                    put("tac", nrIdentity.tac)
                                } else {
                                    put("note", "NR cell identity CellIdentityNr roop me nahi mili")
                                }
                            }
                            info is CellInfoWcdma -> {
                                put("type", "WCDMA")
                                put("cid", info.cellIdentity.cid)
                                put("lac", info.cellIdentity.lac)
                                put("psc", info.cellIdentity.psc)
                            }
                            info is CellInfoGsm -> {
                                put("type", "GSM")
                                put("cid", info.cellIdentity.cid)
                                put("lac", info.cellIdentity.lac)
                            }
                            info is CellInfoCdma -> {
                                put("type", "CDMA")
                                put("basestation_id", info.cellIdentity.basestationId)
                                put("network_id", info.cellIdentity.networkId)
                                put("system_id", info.cellIdentity.systemId)
                            }
                            else -> put("type", info.javaClass.simpleName)
                        }
                    })
                }
            }
            return ToolJson.ok {
                put("action", "cell")
                put("count", cells.size)
                put("cells", list)
            }
        }

        private fun phoneTypeName(type: Int): String = when (type) {
            TelephonyManager.PHONE_TYPE_GSM -> "GSM"
            TelephonyManager.PHONE_TYPE_CDMA -> "CDMA"
            TelephonyManager.PHONE_TYPE_SIP -> "SIP"
            else -> "NONE"
        }

        private fun simStateName(state: Int): String = when (state) {
            TelephonyManager.SIM_STATE_READY -> "READY"
            TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
            TelephonyManager.SIM_STATE_PIN_REQUIRED -> "PIN_REQUIRED"
            TelephonyManager.SIM_STATE_PUK_REQUIRED -> "PUK_REQUIRED"
            TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "NETWORK_LOCKED"
            TelephonyManager.SIM_STATE_UNKNOWN -> "UNKNOWN"
            else -> "NOT_READY"
        }

        private fun networkTypeName(type: Int): String = when (type) {
            TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
            TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
            TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
            TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
            TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
            TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
            TelephonyManager.NETWORK_TYPE_CDMA -> "CDMA"
            TelephonyManager.NETWORK_TYPE_EVDO_0 -> "EVDO_0"
            TelephonyManager.NETWORK_TYPE_EVDO_A -> "EVDO_A"
            TelephonyManager.NETWORK_TYPE_EVDO_B -> "EVDO_B"
            TelephonyManager.NETWORK_TYPE_1xRTT -> "1xRTT"
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_EHRPD -> "EHRPD"
            TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPAP"
            TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
            TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD_SCDMA"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            TelephonyManager.NETWORK_TYPE_NR -> "NR"
            else -> "UNKNOWN"
        }
    }

    // ------------------------------------------------------------------
    // android_system_status
    // ------------------------------------------------------------------

    val systemStatus: ToolHandler = object : ToolHandler {
        override val name: String = "android_system_status"
        override val description: String = "Comprehensive hardware health monitor: battery, RAM, storage, CPU load and thermal status."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "detailed": {"type": "boolean", "description": "True to include detailed memory and thermal sensor readings."}
              },
              "required": []
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val detailed = with(ToolJson) { args.bool("detailed") }
            // Battery (sticky intent — AndroidTools.battery jaisa hi tareeka).
            val batteryIntent = context.registerReceiver(
                null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
            )
            val level = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            val percentage = if (level >= 0 && scale > 0) (level * 100 / scale) else null
            val tempTenths = batteryIntent?.getIntExtra(
                android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE
            ) ?: Int.MIN_VALUE
            val tempC = if (tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else null
            val batteryStatus = when (batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)) {
                android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "CHARGING"
                android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "DISCHARGING"
                android.os.BatteryManager.BATTERY_STATUS_FULL -> "FULL"
                android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "NOT_CHARGING"
                else -> "UNKNOWN"
            }
            val battery = buildJsonObject {
                percentage?.let { put("percentage", it) }
                put("status", batteryStatus)
                batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_HEALTH, -1)?.let {
                    put(
                        "health", when (it) {
                            android.os.BatteryManager.BATTERY_HEALTH_GOOD -> "GOOD"
                            android.os.BatteryManager.BATTERY_HEALTH_OVERHEAT -> "OVERHEAT"
                            android.os.BatteryManager.BATTERY_HEALTH_DEAD -> "DEAD"
                            android.os.BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "OVER_VOLTAGE"
                            android.os.BatteryManager.BATTERY_HEALTH_COLD -> "COLD"
                            else -> "UNKNOWN"
                        }
                    )
                }
                tempC?.let {
                    put("temperature_c", it)
                    put("thermal_status", if (it <= 35.0) "OPTIMAL COOL" else "ELEVATED (Cooling required)")
                }
            }
            // Memory (/proc/meminfo — Android par padh sakte hain).
            val meminfo = readMeminfo()
            val totalMb = (meminfo["MemTotal"] ?: 0) / 1024
            val availMb = (meminfo["MemAvailable"] ?: 0) / 1024
            val usedMb = totalMb - availMb
            val memory = buildJsonObject {
                put("total", totalMb)
                put("used", usedMb)
                put("available", availMb)
                put(
                    "usage_percent",
                    if (totalMb > 0) ((usedMb * 100.0) / totalMb).let { (it * 10).toInt() / 10.0 } else 0.0
                )
                if (detailed) {
                    (meminfo["MemFree"] ?: 0).let { put("free_kb", it) }
                    (meminfo["Buffers"] ?: 0).let { put("buffers_kb", it) }
                    (meminfo["Cached"] ?: 0).let { put("cached_kb", it) }
                    (meminfo["SwapTotal"] ?: 0).let { put("swap_total_kb", it) }
                    (meminfo["SwapFree"] ?: 0).let { put("swap_free_kb", it) }
                }
            }
            // Storage (app ke private dir wali partition).
            val statFs = try {
                StatFs(context.filesDir.path)
            } catch (e: Exception) {
                null
            }
            val storage = statFs?.let {
                val totalGb = it.blockCountLong * it.blockSizeLong / (1024.0 * 1024 * 1024)
                val freeGb = it.availableBlocksLong * it.blockSizeLong / (1024.0 * 1024 * 1024)
                buildJsonObject {
                    put("total", (totalGb * 10).toLong() / 10.0)
                    put("used", ((totalGb - freeGb) * 10).toLong() / 10.0)
                    put("free", (freeGb * 10).toLong() / 10.0)
                }
            }
            // CPU load (/proc/loadavg).
            val load = try {
                File("/proc/loadavg").readText().trim().split(" ").take(3)
            } catch (e: Exception) {
                emptyList()
            }
            val cpuLoad = if (load.size >= 3) buildJsonObject {
                put("1m", load[0].toDoubleOrNull() ?: 0.0)
                put("5m", load[1].toDoubleOrNull() ?: 0.0)
                put("15m", load[2].toDoubleOrNull() ?: 0.0)
            } else null
            // Thermal status (API 29+).
            val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                power?.currentThermalStatus?.let { thermalStatusName(it) }
            } else null
            ToolJson.ok {
                put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("platform", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Build.SOC_MODEL
                } else {
                    Build.HARDWARE
                }
                put("soc", soc)
                put("battery", battery)
                put("memory_mb", memory)
                storage?.let { put("storage_gb", it) }
                cpuLoad?.let { put("cpu_load", it) }
                thermalStatus?.let { put("thermal_status", it) }
                if (detailed) {
                    put("cpu_cores", Runtime.getRuntime().availableProcessors())
                    put("uptime_ms", android.os.SystemClock.elapsedRealtime())
                }
            }
        }

        private fun readMeminfo(): Map<String, Long> {
            val out = mutableMapOf<String, Long>()
            try {
                File("/proc/meminfo").forEachLine { line ->
                    val parts = line.split(":")
                    if (parts.size == 2) {
                        val value = parts[1].trim().split(" ").firstOrNull()?.toLongOrNull()
                        if (value != null) out[parts[0].trim()] = value
                    }
                }
            } catch (e: Exception) {
                // /proc/meminfo na padh paye toh khaali map — natija phir bhi aayega.
            }
            return out
        }

        private fun thermalStatusName(status: Int): String = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
    }

    // ------------------------------------------------------------------
    // android_volume
    // ------------------------------------------------------------------

    val volume: ToolHandler = object : ToolHandler {
        override val name: String = "android_volume"
        override val description: String = "Inspect and set Android audio volume streams (media, ring, notification, system, alarm, call)."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["get", "set"], "description": "'get' to read volume levels, 'set' to change volume."},
                "stream": {"type": "string", "enum": ["media", "ring", "notification", "system", "alarm", "call"], "description": "Audio stream type (default: 'media')."},
                "volume": {"type": "integer", "description": "Target volume level (0 to stream max, e.g. 15). Required for 'set'."}
              },
              "required": ["action"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        override fun isAvailable(): Boolean =
            context.getSystemService(Context.AUDIO_SERVICE) != null

        override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
            val args = ToolJson.parseArgs(argsJson)
            val action = with(ToolJson) { args.string("action", "get") }?.trim()?.lowercase()
            val streamName = with(ToolJson) { args.string("stream", "media") }
                ?.trim()?.lowercase() ?: "media"
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return@withContext ToolJson.error("AudioManager nahi mila")
            val stream = streamCode(streamName)
                ?: return@withContext ToolJson.error("Unknown stream: $streamName")
            if (action == "set") {
                val volume = with(ToolJson) { args.int("volume") }
                    ?: return@withContext ToolJson.error("volume parameter is required for action='set'")
                val max = audio.getStreamMaxVolume(stream)
                val clamped = volume.coerceIn(0, max)
                try {
                    audio.setStreamVolume(stream, clamped, 0)
                } catch (e: SecurityException) {
                    return@withContext ToolJson.error("Volume badalne ki anumati nahi mili")
                } catch (e: Exception) {
                    return@withContext ToolJson.error("Failed to set volume: ${e.message ?: e::class.simpleName}")
                }
                return@withContext ToolJson.ok {
                    put("action", "set")
                    put("stream", streamName)
                    put("volume", clamped)
                    put("max_volume", max)
                }
            }
            if (action != "get") {
                return@withContext ToolJson.error("Unknown action: $action (get/set)")
            }
            val streams = buildJsonObject {
                STREAM_NAMES.forEach { (name, code) ->
                    put(name, buildJsonObject {
                        put("volume", audio.getStreamVolume(code))
                        put("max_volume", audio.getStreamMaxVolume(code))
                        put("muted", audio.isStreamMute(code))
                    })
                }
            }
            ToolJson.ok {
                put("action", "get")
                put("stream", streamName)
                put("volume", audio.getStreamVolume(stream))
                put("max_volume", audio.getStreamMaxVolume(stream))
                put("muted", audio.isStreamMute(stream))
                put("streams", streams)
            }
        }

        private fun streamCode(name: String): Int? = STREAM_NAMES[name]

        /** Stream naam → AudioManager code. */
        private val STREAM_NAMES = mapOf(
            "media" to android.media.AudioManager.STREAM_MUSIC,
            "ring" to android.media.AudioManager.STREAM_RING,
            "notification" to android.media.AudioManager.STREAM_NOTIFICATION,
            "system" to android.media.AudioManager.STREAM_SYSTEM,
            "alarm" to android.media.AudioManager.STREAM_ALARM,
            "call" to android.media.AudioManager.STREAM_VOICE_CALL
        )
    }

    /** Saat naye tools ek saath (registry me darj karne ke liye). */
    fun all(): List<ToolHandler> =
        listOf(notification, toast, tts, wifi, telephony, systemStatus, volume)

    companion object {
        private const val DEFAULT_NOTIFICATION_ID = 1001
    }
}
