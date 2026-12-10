package com.hermes.agent.plugins.meet

import java.io.File

/**
 * Bot chalane wale hisse ka seam — asal `meet_bot.py` ka subprocess
 * (Playwright + Chromium) desktop par chalta hai.
 *
 * ⭐ Android sach (chhupana nahi hai): phone par koi Chromium /
 * Playwright browser-automation runtime nahi hai, aur Meet ka web
 * roop ghusne ke liye signed-in interactive browser maangta hai —
 * isliye asal join Android par NAHI ho sakta. [UnavailableMeetBotDriver]
 * wahi sach saaf shabdon me lautata hai; koi nakli "jud gaya" nahi.
 *
 * Judne ka asal raasta Android par v3 wala hai: bot kisi registered
 * remote node (jaise user ke Mac par chalta NodeServer) par chale —
 * dekho MeetNode.kt. Bhavishya me koi asal driver (jaise accessibility
 * wala WebView driver) aaye toh woh isi seam ke peeche lagega, upar
 * ki parat (manager / monitor / tools) nahi badlegi.
 */

/**
 * Bot ki sanrachna — asal `_config_from_env` ke `HERMES_MEET_` fields.
 * Realtime API key yaha sirf chalane wale ke haath se aati hai
 * (asal process manager spawn ke samay secret scope se nikaalta
 * hai); koi default / hardcoded key NAHI hai.
 */
data class MeetBotConfig(
    val url: String,
    val outDir: File,
    val headed: Boolean = false,
    val authState: String? = null,
    val guestName: String = "Hermes Agent",
    /** Asal duration string (jaise `30m`) — jo aaya tha, waisa rakha. */
    val durationRaw: String? = null,
    /** [durationRaw] ka seconds roop (asal `_parse_duration`). */
    val durationSeconds: Double? = null,
    val realtime: Boolean = false,
    val realtimeApiKey: String? = null,
    val realtimeModel: String = "gpt-realtime",
    val realtimeVoice: String = "alloy",
    val realtimeInstructions: String = "",
    val lobbyTimeoutSeconds: Double = 300.0
)

/** Driver ke launch ka nateeja — asal subprocess spawn safal / asafal. */
sealed class MeetLaunchResult {
    data class Started(val pid: Int) : MeetLaunchResult()
    data class Failed(val error: String) : MeetLaunchResult()
}

/**
 * Bot driver ka seam. Asal me ye kaam ek detached subprocess karta
 * hai jise sirf files se baat hoti hai; yaha pid usi ki pehchan hai
 * (in-process driver ke liye bhi wahi naam rakha hai taaki manager
 * ka tark asal jaisa rahe).
 */
interface MeetBotDriver {
    /** Is machine par bot asal me chal sakta hai ya nahi (asal `check_meet_requirements`). */
    val isAvailable: Boolean

    /** Bot shuru karo — safal ho toh uski pehchan (pid) ke saath [MeetLaunchResult.Started]. */
    fun launch(config: MeetBotConfig): MeetLaunchResult

    /** pid wala bot abhi zinda hai ya nahi (asal `_pid_alive`). */
    fun isRunning(pid: Int): Boolean

    /** Naram rok — asal SIGTERM (bot apna transcript antim roop de sakta hai). */
    fun requestStop(pid: Int)

    /** Sakht rok — asal SIGKILL (naram rok ke 10 second baad). */
    fun forceStop(pid: Int)
}

/**
 * Android ka asal driver — join uplabdh NAHI hai, aur yeh usi sach
 * ko saaf kehta hai. Koi nakli safalta nahi.
 */
object UnavailableMeetBotDriver : MeetBotDriver {

    const val UNAVAILABLE_REASON: String =
        "google_meet bot on Android is unavailable: joining a Meet call needs a desktop " +
            "Chromium + Playwright browser-automation runtime with a signed-in browser " +
            "session, which Android does not have. Run the bot on a registered remote " +
            "node instead (a machine where Hermes meet node is running), or join the " +
            "meeting from the Meet app and use the transcript tools after the call."

    override val isAvailable: Boolean = false

    override fun launch(config: MeetBotConfig): MeetLaunchResult =
        MeetLaunchResult.Failed(UNAVAILABLE_REASON)

    override fun isRunning(pid: Int): Boolean = false

    override fun requestStop(pid: Int) {
        // Kuch chal hi nahi raha — rokne ko kuch nahi.
    }

    override fun forceStop(pid: Int) {
        // Kuch chal hi nahi raha — rokne ko kuch nahi.
    }
}
