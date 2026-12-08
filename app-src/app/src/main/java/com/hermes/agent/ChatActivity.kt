package com.hermes.agent

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.agent.TurnStreamEvent
import com.hermes.agent.core.SessionDB
import com.hermes.agent.service.HermesService
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking

/**
 * Chat wala chehra — app ki asal pehli screen.
 *
 * Saaf chat, Muse app jaisi: upar sirf do chhote button (Settings +
 * Engine jaanch), beech me baat-cheet ke bulbule (user dayein, agent
 * bayein, saada text — koi code/terminal nahi), neeche "Message" wala
 * dabba aur Bhejo button.
 *
 * Baat seedha app ke andar wale agent se hoti hai (HermesAgent ka
 * in-process turn) — HTTP server is raaste me NAHI aata. Ek hi chat
 * session chalta hai (id SharedPreferences me; agent khud session
 * banata hai jab na ho). Purani baat-cheet khulte hi DB se wapas
 * dikhti hai. Jawab streaming se aata hai (§1) — bulbula tukde-
 * tukde bhar ta hai, "likh raha hai…" sirf shuru me dikhta hai.
 *
 * Provider/model/key kahin set na ho toh turn chalane ki koshish hi
 * nahi hoti — chat me ek saaf line aati hai ki Settings me key lagao.
 * Koi default provider/model/key yaha bhi NAHI hai.
 */
class ChatActivity : Activity() {

    private lateinit var scrollView: ScrollView
    private lateinit var messagesLayout: LinearLayout
    private lateinit var input: EditText
    private lateinit var sendButton: Button

    /** Chal raha turn hai toh true — dohra send rokne ke liye. */
    @Volatile private var sending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Upar ki patti — sirf do chhote button.
        val settingsButton = Button(this).apply {
            text = "Settings"
            setOnClickListener {
                startActivity(Intent(this@ChatActivity, PersonaSettingsActivity::class.java))
            }
        }
        val engineButton = Button(this).apply {
            text = "Engine jaanch"
            setOnClickListener {
                startActivity(Intent(this@ChatActivity, MainActivity::class.java))
            }
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(settingsButton)
            addView(engineButton)
        }

        // Beech — baat-cheet.
        messagesLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        scrollView = ScrollView(this).apply {
            addView(messagesLayout)
        }

        // Neeche — likhne ka dabba + Bhejo.
        input = EditText(this).apply {
            hint = "Message"
            setSingleLine(false)
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendCurrentMessage()
                    true
                } else {
                    false
                }
            }
        }
        sendButton = Button(this).apply {
            text = "Bhejo"
            setOnClickListener { sendCurrentMessage() }
        }
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 8, 24, 24)
            addView(
                input,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(sendButton)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topRow)
            addView(
                scrollView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
            addView(bottomRow)
        }
        setContentView(root)

        // Server bhi zinda rakho (purani MainActivity wali aadat).
        HermesService.start(this)

        loadHistory()
    }

    // ------------------------------------------------------------------
    // Session
    // ------------------------------------------------------------------

    /** Chat ka ek hi session — pehli baar banta hai, phir wahi chalta hai. */
    private fun chatSessionId(): String {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        prefs.getString(KEY_SESSION_ID, null)?.let { return it }
        val id = SessionDB.newSessionId()
        prefs.edit().putString(KEY_SESSION_ID, id).apply()
        return id
    }

    // ------------------------------------------------------------------
    // History — khulte hi purani baat-cheet
    // ------------------------------------------------------------------

    private fun loadHistory() {
        val app = HermesApp.from(this)
        val sessionId = chatSessionId()
        Thread {
            val rows = try {
                runBlocking { app.sessionDb.sessionDao().getMessages(sessionId) }
            } catch (e: Exception) {
                emptyList()
            }
            // Sirf user/assistant ke asal jawab — tool wali andruni
            // panktiyaan chat me nahi dikhti.
            val visible = rows.filter { row ->
                (row.role == "user" || row.role == "assistant") &&
                    !row.content.isNullOrBlank()
            }
            runOnUiThread {
                for (row in visible) {
                    addBubble(row.content.orEmpty(), fromUser = row.role == "user")
                }
                scrollToBottom()
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Send — asal agent turn (in-process)
    // ------------------------------------------------------------------

    private fun sendCurrentMessage() {
        if (sending) return
        val text = input.text.toString().trim()
        if (text.isEmpty()) return

        val app = HermesApp.from(this)

        // Provider chuna hi na ho toh turn bekaar hai — pehle saaf
        // line dikhao (ModelSelection bhi yahi kah kar turn rokta,
        // par waha user ka sandesh ghum ho jata; yaha pehle batao).
        if (app.providerConfigStore.getSelectedProviderId() == null) {
            addBubble(text, fromUser = true)
            input.text.clear()
            addBubble(KEY_NAHI_LINE, fromUser = false)
            scrollToBottom()
            return
        }

        addBubble(text, fromUser = true)
        input.text.clear()
        val typingBubble = addBubble(TYPING_LINE, fromUser = false)
        scrollToBottom()

        sending = true
        sendButton.isEnabled = false
        val sessionId = chatSessionId()
        Thread {
            // §1 streaming — jawab ke tukde aate hi bulbule me bharte
            // hain (120ms se zyada baar UI nahi chhedta); aakhri text
            // TurnFinished se aata hai (wahi jo pehle ek saath aata tha).
            val textSoFar = StringBuilder()
            var lastUiPostMs = 0L
            var finalText: String? = null
            try {
                runBlocking {
                    app.hermesAgent.runConversationStreaming(
                        TurnRequest(
                            sessionId = sessionId,
                            userText = text,
                            source = "app"
                        )
                    ).collect { event ->
                        when (event) {
                            is TurnStreamEvent.TextDelta -> {
                                textSoFar.append(event.text)
                                val now = System.currentTimeMillis()
                                if (now - lastUiPostMs >= 120) {
                                    lastUiPostMs = now
                                    val snapshot = textSoFar.toString()
                                    runOnUiThread {
                                        typingBubble.text = snapshot
                                        scrollToBottom()
                                    }
                                }
                            }
                            is TurnStreamEvent.ToolCalls -> {
                                // Auzaar ki khabar chat me nahi dikhti.
                            }
                            is TurnStreamEvent.TurnFinished -> {
                                val result = event.result
                                finalText = when (result.status) {
                                    TurnStatus.Completed, TurnStatus.Partial ->
                                        result.finalMessage?.content?.takeIf { it.isNotBlank() }
                                            ?: KHALI_JAWAB_LINE
                                    TurnStatus.Failed ->
                                        result.error?.takeIf { it.isNotBlank() }
                                            ?.let { "Jawab nahi aaya: $it" }
                                            ?: FAIL_LINE
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (finalText == null) finalText = FAIL_LINE
            }
            val replyText = finalText
                ?: textSoFar.toString().takeIf { it.isNotBlank() }
                ?: KHALI_JAWAB_LINE
            runOnUiThread {
                typingBubble.text = replyText
                sending = false
                sendButton.isEnabled = true
                scrollToBottom()
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Bulbule
    // ------------------------------------------------------------------

    /** Ek bulbula jodo aur uska TextView wapas do (typing wala badalne ke liye). */
    private fun addBubble(text: String, fromUser: Boolean): TextView {
        val bubble = TextView(this).apply {
            this.text = text
            textSize = 16f
            setPadding(32, 20, 32, 20)
            background = GradientDrawable().apply {
                cornerRadius = 36f
                setColor(if (fromUser) USER_BUBBLE_COLOR else AGENT_BUBBLE_COLOR)
            }
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = if (fromUser) Gravity.END else Gravity.START
            setMargins(0, 8, 0, 8)
        }
        messagesLayout.addView(bubble, params)
        return bubble
    }

    private fun scrollToBottom() {
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    companion object {
        private const val PREFS_NAME = "hermes_chat"
        private const val KEY_SESSION_ID = "chat_session_id"

        private const val TYPING_LINE = "likh raha hai…"
        private const val KEY_NAHI_LINE =
            "Abhi koi provider ya key set nahi hai. Upar Settings me jaakar " +
                "apna provider chuno aur key lagao — phir yahi se baat hogi."
        private const val KHALI_JAWAB_LINE =
            "Jawab khaali aaya — ek baar phir koshish karo."
        private const val FAIL_LINE =
            "Jawab nahi aaya — network ya Settings me provider/key jaanch kar phir koshish karo."

        private val USER_BUBBLE_COLOR = Color.rgb(0xD6, 0xE9, 0xFF)
        private val AGENT_BUBBLE_COLOR = Color.rgb(0xEC, 0xEC, 0xEC)
    }
}
