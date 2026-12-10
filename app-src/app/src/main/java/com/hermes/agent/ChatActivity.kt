package com.hermes.agent

import android.app.Activity
import android.content.Intent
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
import java.io.File
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.agent.TurnStreamEvent
import com.hermes.agent.commands.ParsedSlashCommand
import com.hermes.agent.commands.SlashAgentOps
import com.hermes.agent.commands.SlashDispatch
import com.hermes.agent.commands.SlashResult
import com.hermes.agent.core.SessionDB
import com.hermes.agent.service.HermesService
import com.hermes.agent.ui.HermesTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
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
 *
 * Slash commands (§11): input starting with "/" goes through
 * SlashDispatch → SlashAgentOps (implemented below). Terminal-only
 * commands are rejected with a friendly message.
 */
class ChatActivity : Activity(), SlashAgentOps {

    private lateinit var scrollView: ScrollView
    private lateinit var messagesLayout: LinearLayout
    private lateinit var input: EditText
    private lateinit var sendButton: Button

    /** Chal raha turn hai toh true — dohra send rokne ke liye. */
    @Volatile private var sending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Dark mode (user order: "Sab dark mode karna") — window ka
        // peeche sabse pehle kaala; baaki rang neeche HermesTheme se.
        try {
            HermesTheme.applyTo(this)
        } catch (ignored: Exception) {
        }

        // Upar ki patti — sirf do chhote button.
        val settingsButton = Button(this).apply {
            text = "Settings"
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setBackgroundColor(HermesTheme.SURFACE)
            setOnClickListener {
                startActivity(Intent(this@ChatActivity, PersonaSettingsActivity::class.java))
            }
        }
        val engineButton = Button(this).apply {
            text = "Engine jaanch"
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setBackgroundColor(HermesTheme.SURFACE)
            setOnClickListener {
                startActivity(Intent(this@ChatActivity, MainActivity::class.java))
            }
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(HermesTheme.SURFACE)
            addView(settingsButton)
            addView(engineButton)
        }

        // Beech — baat-cheet.
        messagesLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            setBackgroundColor(HermesTheme.BACKGROUND)
        }
        scrollView = ScrollView(this).apply {
            setBackgroundColor(HermesTheme.BACKGROUND)
            addView(messagesLayout)
        }

        // Neeche — likhne ka dabba + Bhejo.
        input = EditText(this).apply {
            hint = "Message"
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setHintTextColor(HermesTheme.TEXT_HINT)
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
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setBackgroundColor(HermesTheme.SURFACE)
            setOnClickListener { sendCurrentMessage() }
        }
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(HermesTheme.SURFACE)
            setPadding(24, 8, 24, 24)
            addView(
                input,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(sendButton)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HermesTheme.BACKGROUND)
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

        // Crash/startup galti ki wajah sabse pehle dikhao —
        // service baad me, taaki wajah screen par aa hi jaye.
        showLastCrashIfAny()

        // Server bhi zinda rakho (purani MainActivity wali aadat).
        try {
            HermesService.start(this)
        } catch (ignored: Throwable) {
        }
        try {
            loadHistory()
        } catch (ignored: Exception) {
        }
    }

    // Pichli baar app giri thi toh wajah chat me dikhao —
    // user screenshot bhej sake. Dikhane ke baad dono files hata do.
    private fun showLastCrashIfAny() {
        val lastCrashFile = File(filesDir, "last-crash.txt")
        val startupErrorFile = File(filesDir, "startup-error.txt")
        try {
            val traces = listOf(lastCrashFile, startupErrorFile)
                .filter { it.exists() }
                .mapNotNull { file ->
                    val content = try {
                        file.readText().take(2000).trim()
                    } catch (_: Throwable) {
                        ""
                    } finally {
                        try {
                            file.delete()
                        } catch (_: Throwable) {
                        }
                    }
                    content.takeIf { it.isNotBlank() }
                }
            if (traces.isNotEmpty()) {
                val combined = traces.joinToString("\n\n---\n\n").take(2500)
                addBubble(
                    "Pichli baar app band ho gayi thi. Wajah yeh likhi mili " +
                        "(iska screenshot bhej dena):\n\n$combined",
                    fromUser = false
                )
            }
        } catch (_: Throwable) {
            try {
                lastCrashFile.delete()
            } catch (_: Throwable) {
            }
            try {
                startupErrorFile.delete()
            } catch (_: Throwable) {
            }
        }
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
            } catch (e: Throwable) {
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

        // Slash command check
        val parsed = SlashDispatch.parse(text)
        if (parsed != null) {
            addBubble(text, fromUser = true)
            input.text.clear()
            handleSlashCommand(parsed)
            return
        }

        // Provider chuna hi na ho toh turn bekaar hai — pehle saaf
        // line dikhao (ModelSelection bhi yahi kah kar turn rokta,
        // par waha user ka sandesh ghum ho jata; yaha pehle batao).
        val selectedProviderId = try {
            app.providerConfigStore.getSelectedProviderId()
        } catch (e: Throwable) {
            addBubble(text, fromUser = true)
            input.text.clear()
            addBubble(formatThrowableMessage("Settings padhne me galti", e), fromUser = false)
            scrollToBottom()
            return
        }
        if (selectedProviderId == null) {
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
            } catch (e: Throwable) {
                // Error bhi yahi rukega — pehle sirf Exception
                // pakda jata tha, isliye agent bante hi aaya
                // ExceptionInInitializerError poori app gira gaya.
                // Wajah bubble me saaf dikhao, app zinda rakho.
                if (finalText == null) {
                    finalText = formatThrowableMessage("Jawab nahi aaya — galti", e)
                }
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

    private fun handleSlashCommand(parsed: ParsedSlashCommand) {
        val app = HermesApp.from(this)
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val result = SlashDispatch.dispatch(
                    parsed,
                    this@ChatActivity,
                    agentBusy = sending
                )
                addBubble(result.text, fromUser = false)
            } catch (e: Throwable) {
                addBubble(
                    formatThrowableMessage("Command nahi chala — galti", e),
                    fromUser = false
                )
            }
            scrollToBottom()
        }
    }

    // SlashAgentOps implementations
    // All methods default to returning null (wired later), but key ones
    // are implemented for basic slash command handling.

    override suspend fun version(): String? = "Hermes Android v1.0"

    override suspend fun sessionStatus(): String? = "Session active: ${chatSessionId()}"

    override suspend fun newSession(name: String?): String? = null

    override suspend fun interruptCurrentTurn(): Boolean = false

    override suspend fun compressContext(args: String): String? = null

    override suspend fun switchModel(args: String): String? = null

    override suspend fun setGoal(args: String): String? = null

    override suspend fun queuePrompt(args: String): String? = null

    override suspend fun steer(args: String): String? = null

    override suspend fun setPersonality(name: String): String? = null

    override suspend fun setSkin(name: String): String? = null

    override suspend fun toggleYolo(): String? = null

    override suspend fun setApprovals(args: String): String? = null

    override suspend fun denyPending(args: String): String? = null

    override suspend fun pauseWork(args: String): String? = null

    override suspend fun listTools(args: String): String? = null

    override suspend fun listSkills(args: String): String? = null

    override suspend fun memoryReview(args: String): String? = null

    override suspend fun manageCron(args: String): String? = null

    override suspend fun manageKanban(args: String): String? = null

    override suspend fun showUsage(args: String): String? = null

    override suspend fun initAgentsMd(args: String): String? = null

    override suspend fun hatchPet(args: String): String? = null

    override suspend fun listPlatforms(): String? = null

    override suspend fun managePlatform(args: String): String? = null

    override suspend fun showDebug(args: String): String? = null

    override suspend fun login(): String? = null

    override suspend fun showTopup(): String? = null

    override suspend fun showSubscription(): String? = null

    override suspend fun refineConversation(args: String): String? = null

    override suspend fun reviewWork(args: String): String? = null

    override suspend fun startPlan(args: String): String? = null

    override suspend fun runMoa(args: String): String? = null

    override suspend fun manageLoop(args: String): String? = null

    override suspend fun manageHeartbeat(args: String): String? = null

    override suspend fun manageSubgoal(args: String): String? = null

    override suspend fun manageBlueprint(args: String): String? = null

    override suspend fun manageSuggestions(args: String): String? = null

    override suspend fun manageCurator(args: String): String? = null

    override suspend fun listAgents(): String? = null

    override suspend fun backgroundPrompt(args: String): String? = null

    override suspend fun sideQuestion(args: String): String? = null

    override suspend fun showDiff(args: String): String? = null

    override suspend fun showProfile(): String? = null

    override suspend fun showWhoAmI(): String? = null

    override suspend fun exportProfile(args: String): String? = null

    override suspend fun importProfile(args: String): String? = null

    override suspend fun setBusyMode(args: String): String? = null

    override suspend fun toggleFocus(args: String): String? = null

    override suspend fun toggleFooter(args: String): String? = null

    override suspend fun toggleVerbose(): String? = null

    override suspend fun toggleTimestamps(args: String): String? = null

    override suspend fun toggleBattery(args: String): String? = null

    override suspend fun toggleStatusBar(): String? = null

    override suspend fun setCodexRuntime(args: String): String? = null

    override suspend fun reloadEnv(): String? = null

    override suspend fun reloadMcp(): String? = null

    override suspend fun reloadSkills(): String? = null

    override suspend fun manageBrowser(args: String): String? = null

    override suspend fun listPlugins(): String? = null

    override suspend fun listToolsets(): String? = null

    override suspend fun initiateSetup(): String? = null


    // ------------------------------------------------------------------
    // Bulbule
    // ------------------------------------------------------------------

    /** Ek bulbula jodo aur uska TextView wapas do (typing wala badalne ke liye). */
    private fun addBubble(text: String, fromUser: Boolean): TextView {
        val bubble = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(HermesTheme.bubbleTextColor(fromUser))
            setPadding(32, 20, 32, 20)
            background = GradientDrawable().apply {
                cornerRadius = 36f
                setColor(HermesTheme.bubbleBackground(fromUser))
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

    private fun formatThrowableMessage(prefix: String, error: Throwable): String = buildString {
        append(prefix).append(": ")
        append(error.javaClass.name)
        error.message?.let { append(": ").append(it) }
        var cause = error.cause
        var depth = 0
        while (cause != null && depth < 5) {
            append("\nCaused by: ").append(cause.javaClass.name)
            cause.message?.let { append(": ").append(it) }
            cause = cause.cause
            depth++
        }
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
    }
}
