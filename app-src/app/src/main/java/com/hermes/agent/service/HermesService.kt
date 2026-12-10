package com.hermes.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.hermes.agent.HermesApp

/**
 * Foreground service — 8642 wale server ko app ke peeche bhi zinda rakhta hai.
 *
 * FINAL_PLAN Kadam 1: purane Python roop me gateway Android par design se
 * band ho jata tha (zero-daemon guard). Native app me woh guard hai hi nahi —
 * server app ka apna hissa hai, aur usey zinda rakhna Android ke apne niyam
 * (foreground service) se hota hai.
 */
class HermesService : Service() {

    override fun onCreate() {
        super.onCreate()
        // Sabse pehle foreground bano — notification saada hai,
        // HermesApp ko chhuta hi nahi. (Pehle buildNotification
        // apiServer ko chhuta tha, jisse poora agent/toolRegistry
        // main thread par banta tha — app khulte hi girti thi.)
        try {
            createNotificationChannel()
        } catch (e: Throwable) {
            Log.w("HermesService", "channel skip: ${e.message}")
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Throwable) {
            Log.w("HermesService", "startForeground fail: ${e.message}")
            HermesApp.recordStartupError(this, "startForeground", e)
        }
        // §2 gateway heartbeat — is process ki maujudgi
        // gateway state me darj karo (background thread par;
        // DB IO main thread par nahi). Galti par server
        // phir bhi chalta hai — heartbeat best-effort hai.
        Thread {
            try {
                val app = HermesApp.from(this)
                app.gatewayRunning = true
                app.gatewayHeartbeatWriter.start()
            } catch (e: Throwable) {
                Log.w("HermesService", "heartbeat skip: ${e.message}")
            }
        }.start()
        // Server ko main thread se hat kar chalao.
        Thread {
            try {
                HermesApp.from(this).apiServer.start()
            } catch (e: Throwable) {
                Log.w("HermesService", "api server fail: ${e.message}")
                HermesApp.recordStartupError(this, "apiServer", e)
            }
        }.start()
        // §9 messaging adapters — polling/connection ka jeevan
        // isi foreground service se bandha hai (Telegram
        // adapter ke header ka design: long-poll WorkManager
        // se nahi chalta). Configured adapters hi connect
        // hote hain; baaki dormant rehte hain.
        Thread {
            try {
                HermesApp.from(this).startMessagingAdapters()
            } catch (e: Throwable) {
                Log.w("HermesService", "adapters skip: ${e.message}")
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // System mare toh dobara uth jao — server chalta rehna chahiye.
        return START_STICKY
    }

    override fun onDestroy() {
        // Band hona kabhi nahi rukna chahiye — sab surakshit.
        try {
            val app = HermesApp.from(this)
            app.gatewayRunning = false
            try {
                app.gatewayHeartbeatWriter.stop()
            } catch (ignored: Exception) {
            }
            try {
                app.apiServer.stop()
            } catch (ignored: Exception) {
            }
        } catch (ignored: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Hermes Agent")
            .setContentText("Server chal raha hai — port 8642")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Hermes Server",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "hermes_server"
        private const val NOTIFICATION_ID = 8642

        fun start(context: Context) {
            val intent = Intent(context, HermesService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
