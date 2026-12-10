package com.hermes.agent.plugins.meet

/**
 * Meeting ki nigrani wali state machine — asal `meet_bot.py` ke
 * `_drain_loop` ke faislon ka shuddh port.
 *
 * Asal loop browser page ko jaanchta hai (daakhila mila? lobby?
 * inkaar? page band?) aur samay ki seemaon se vida ke kaaran tay
 * karta hai. Android roop me page-jaanch driver ki zimmedari hai —
 * yeh machine sirf faisle leti hai: driver har kadam par [tick] ko
 * jaanch ke nateeje deta hai, captions [onCaption] se aate hain, aur
 * machine [MeetBotState] ko asal kram me badalti hai.
 *
 * Faislon ka kram asal jaisa hi hai:
 * 1. Duration khatm — `duration_expired`.
 * 2. Daakhila jaanch har 3 second me (jab tak inCall na ho):
 *    daakhila mila toh inCall + joinedAt + micState; warna lobby
 *    seema paar toh `lobby_timeout`; warna inkaar dikha toh `denied`.
 * 3. Page band — `page_closed` (asal caption-drain ke exception par).
 * Rukne ka sanket (asal SIGTERM) par leaveReason NAHI lagta — asal
 * loop bhi bina kaaran ke nikalta hai aur teardown [MeetBotState.markExited]
 * chalata hai.
 */
class MeetSessionMonitor(
    private val state: MeetBotState,
    private val guestName: String,
    private val durationSeconds: Double?,
    private val lobbyTimeoutSeconds: Double = 300.0,
    startEpochSeconds: Double,
    /** Daakhile ke baad mic ki halat (asal `_ensure_mic_on` ke teen nateeje). */
    private val micProbe: () -> String = { MIC_STATE_UNKNOWN }
) {
    private val deadline: Double? = durationSeconds?.let { startEpochSeconds + it }
    private val lobbyDeadline: Double = startEpochSeconds + lobbyTimeoutSeconds
    private var lastAdmissionCheck: Double = 0.0

    /** Loop khatm ho gaya hai ya nahi. */
    var finished: Boolean = false
        private set

    /** Realtime session chalu hai toh true — barge-in sirf tab hota hai. */
    var realtimeSessionActive: Boolean = false

    /**
     * Barge-in ka cancel action (asal realtime session ka
     * `cancel_response`) — true laute toh hi barge-in darj hota hai;
     * null = uplabdh nahi.
     */
    var cancelResponse: (() -> Boolean)? = null

    enum class TickResult { CONTINUE, FINISHED }

    /**
     * Ek loop-kadam. [admitted] / [denied] driver ki page-jaancho ke
     * nateeje hain (asal admission / denied probes).
     */
    fun tick(nowEpochSeconds: Double, admitted: Boolean, denied: Boolean): TickResult {
        if (finished) return TickResult.FINISHED
        if (deadline != null && nowEpochSeconds > deadline) {
            state.update { leaveReason = "duration_expired" }
            finished = true
            return TickResult.FINISHED
        }
        if (!state.inCall && (nowEpochSeconds - lastAdmissionCheck) > 3.0) {
            lastAdmissionCheck = nowEpochSeconds
            when {
                admitted -> state.update {
                    inCall = true
                    lobbyWaiting = false
                    joinedAt = nowEpochSeconds
                    micState = micProbe()
                }
                nowEpochSeconds > lobbyDeadline -> {
                    val attempted = state.joinAttemptedAt
                    val waited = if (attempted != null) (lobbyDeadline - attempted).toInt() else 0
                    state.update {
                        error = "lobby timeout — host never admitted the bot within ${waited}s"
                        leaveReason = "lobby_timeout"
                    }
                    finished = true
                    return TickResult.FINISHED
                }
                denied -> {
                    state.update {
                        error = "host denied admission"
                        leaveReason = "denied"
                    }
                    finished = true
                    return TickResult.FINISHED
                }
            }
        }
        return TickResult.CONTINUE
    }

    /**
     * Ek caption aaya (asal drain loop ka caption hissa) — pehle
     * darj, phir barge-in: asal insaan bola aur realtime session
     * chalu hai toh chalti awaaz ruke aur `lastBargeInAt` lage.
     */
    fun onCaption(speaker: String, text: String, nowEpochSeconds: Double) {
        state.recordCaption(speaker, text)
        if (!realtimeSessionActive) return
        if (!looksLikeHumanSpeaker(speaker, guestName)) return
        val cancel = cancelResponse ?: return
        val cancelled = try {
            cancel()
        } catch (e: Exception) {
            false
        }
        if (cancelled) {
            state.update { lastBargeInAt = nowEpochSeconds }
        }
    }

    /** Page band ho gaya (asal `page.is_closed()` wali shaakha). */
    fun onPageClosed(): TickResult {
        if (finished) return TickResult.FINISHED
        state.update { leaveReason = "page_closed" }
        finished = true
        return TickResult.FINISHED
    }

    companion object {
        /** Mic pehle se chalu tha (asal `_ensure_mic_on`). */
        const val MIC_STATE_UNMUTED: String = "unmuted"

        /** Mic band tha, click karke chalu kiya. */
        const val MIC_STATE_UNMUTED_CLICKED: String = "unmuted_clicked"

        /** Mic toggle mila hi nahi — halat agyaat. */
        const val MIC_STATE_UNKNOWN: String = "unknown"
    }
}
