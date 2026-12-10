package com.hermes.agent

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.hermes.agent.gateway.HermesApiServer
import com.hermes.agent.service.HermesService
import com.hermes.agent.ui.HermesTheme
import java.net.HttpURLConnection
import java.net.URL

/**
 * Engine jaanch wali screen — sirf server ki halat dikhata hai.
 * Asli pehli screen ab ChatActivity hai (chat wala chehra); yeh
 * screen waha ke "Engine jaanch" button se khulti hai. Kadam 1 ka
 * saboot yahi tha: app khule, server khada ho, /health jawab de.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Dark mode — har screen dark (user order).
        HermesTheme.applyTo(this)

        statusView = TextView(this).apply {
            textSize = 16f
            setTextColor(HermesTheme.TEXT_PRIMARY)
            text = "Server ki halat jaanch rahe hain…"
        }
        val refreshButton = Button(this).apply {
            text = "Dobara jaancho"
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setBackgroundColor(HermesTheme.SURFACE)
            setOnClickListener { checkHealth() }
        }
        // Server key clipboard me — bina iske /v1/* raaste 401 denge.
        // Screen par sirf pehle 6 akshar dikhte hain, poori key sirf
        // clipboard me jati hai (user ki apni key, uske apne phone par).
        val copyKeyButton = Button(this).apply {
            text = "Server key copy karo"
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setBackgroundColor(HermesTheme.SURFACE)
            setOnClickListener { copyServerKey() }
        }
        // Kadam 7 — Settings: pehchan (persona) + provider/model/key.
        val settingsButton = Button(this).apply {
            text = "Settings kholo (pehchan + provider)"
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setBackgroundColor(HermesTheme.SURFACE)
            setOnClickListener {
                startActivity(Intent(this@MainActivity, PersonaSettingsActivity::class.java))
            }
        }
        // Kadam 8 — Tay-samay wale kaam (cron jobs).
        val cronButton = Button(this).apply {
            text = "Scheduled jobs (cron)"
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setBackgroundColor(HermesTheme.SURFACE)
            setOnClickListener {
                startActivity(Intent(this@MainActivity, com.hermes.agent.cron.CronJobsActivity::class.java))
            }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HermesTheme.BACKGROUND)
            setPadding(48, 48, 48, 48)
            addView(statusView)
            addView(refreshButton)
            addView(copyKeyButton)
            addView(settingsButton)
            addView(cronButton)
        }
        setContentView(layout)

        // Server chalao aur halat dikhao.
        HermesService.start(this)
        checkHealth()
    }

    /** Server key clipboard me copy karo; screen par sirf pehle 6 akshar. */
    private fun copyServerKey() {
        val key = HermesApp.from(this).serverKeyStore.getOrCreateKey()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Hermes API key", key))
        runOnUiThread {
            statusView.text = "Server key copy ho gayi ✅\n" +
                "Key shuru hoti hai: ${key.take(6)}…\n" +
                "Ise `Authorization: Bearer <key>` me bhej kar /v1/* bulao."
        }
    }

    /** localhost:8642/health ko asal me bula kar jawab dikhata hai. */
    private fun checkHealth() {
        Thread {
            val result = try {
                val conn = URL("http://127.0.0.1:${HermesApiServer.DEFAULT_PORT}/health")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 2_000
                conn.readTimeout = 2_000
                val body = conn.inputStream.bufferedReader().readText()
                "Server ZINDA hai ✅\n\n$body"
            } catch (e: Exception) {
                "Server abhi jawab nahi de raha — thodi der me dobara jaancho.\n(${e.javaClass.simpleName})"
            }
            runOnUiThread { statusView.text = result }
        }.start()
    }
}
