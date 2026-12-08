package com.hermes.agent.cron

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.hermes.agent.MainActivity
import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionManager
import com.hermes.agent.cron.CronJob.Companion.isRecurring
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Cron tick ka kaam — FINAL_PLAN Kadam 8.
 *
 * Asal roop: `cron/scheduler.py` ka `tick()` (har 60s) + run/delivery
 * ka hissa. Yaha tick WorkManager (15 min) ya exact alarm se aata hai
 * (CronScheduler). Ek tick me:
 * 1. Atke runs recover karo (TTL 300s — asal `recover_interrupted_executions`).
 * 2. Due jobs nikalo, ek-ek karke chalao (ek-process app — ek samay
 *    ek hi tick, asal file-lock ka roop yaha [tickLock] hai).
 * 3. Har job: agent turn chalao (nayi session, ya `attach_to_session`
 *    ho toh wahi), natija session me bachta hi hai (agent likhta hai)
 *    + notification se delivery (asal `deliver=local`).
 * 4. Job ka hisaab update karo: last run/status, failure streak,
 *    repeat ginti, agla run (chhoote skip — CronSchedule dekho).
 *
 * Jo nahi hai (saaf likha hai, chhupaya nahi):
 * - Script/monitor/context_from jobs bante hi nahi (CronStore).
 * - `deliver` sirf local: Telegram/Discord jaise platform adapters
 *   FINAL_PLAN §7 me BAAD ME hain — koi aur value local par girti hai.
 * - Per-job `enabled_toolsets`/`reasoning_effort` abhi lagu nahi hote
 *   (agent loop hamesha API-server set + profile default istemal karta
 *   hai); record me rehte hain, BAAD ME lagenge.
 */
class CronRunner(
    private val context: Context,
    private val store: CronStore,
    private val agent: HermesAgent,
    private val sessionManager: SessionManager
) {
    /** Ek samay ek hi tick — asal tick file-lock ka ek-process roop. */
    private val tickLock = Mutex()

    /** Is process me chal rahe jobs — do tick ek hi job na chalaye. */
    private val runningJobs = mutableSetOf<String>()

    /**
     * Due jobs chalao. Har job ka natija alag-alag record hota hai;
     * ek job ki gadbad dusre ko nahi rokti (asal tick jaisa).
     */
    suspend fun runDueJobs(nowMillis: Long = System.currentTimeMillis()): TickResult {
        return tickLock.withLock {
            val recovered = store.recoverInterruptedExecutions(nowMillis)
            val due = store.dueJobs(nowMillis)
            var ran = 0
            var succeeded = 0
            var failed = 0
            for (job in due) {
                if (job.id in runningJobs) continue
                val ok = runJob(job, nowMillis)
                ran++
                if (ok) succeeded++ else failed++
            }
            TickResult(
                dueCount = due.size,
                ranCount = ran,
                succeededCount = succeeded,
                failedCount = failed,
                recoveredCount = recovered
            )
        }
    }

    /**
     * Ek job turant chalao (UI se "abhi chalao" bhi yahi bulata hai).
     * `extraPrompt` — sirf is run ke liye context (asal run-action
     * jaisa: stored prompt se judta hai, save nahi hota).
     */
    suspend fun runJobNow(jobId: String, extraPrompt: String? = null): Boolean {
        val job = store.getJob(jobId) ?: return false
        if (job.id in runningJobs) return false
        return tickLock.withLock {
            runJob(job, System.currentTimeMillis(), extraPrompt)
        }
    }

    /**
     * Ek job chalao — claim → agent turn → deliver → hisaab.
     * True = run safal (delivery samet); False = fail.
     */
    private suspend fun runJob(job: CronJob, nowMillis: Long, extraPrompt: String? = null): Boolean {
        runningJobs.add(job.id)
        val executionId = UUID.randomUUID().toString().replace("-", "").take(12)
        val scheduledInstant = job.nextRunAt
        try {
            // Claim — asal executions.py: pehle claim, phir running.
            store.recordExecution(
                CronExecution(
                    id = executionId,
                    jobId = job.id,
                    jobName = job.name,
                    scheduledInstant = scheduledInstant,
                    status = CronExecution.STATUS_CLAIMED,
                    claimedAt = nowMillis
                )
            )
            store.updateExecution(executionId) {
                it.copy(status = CronExecution.STATUS_RUNNING, startedAt = System.currentTimeMillis())
            }

            // Session — attach ho aur maujood ho toh wahi, warna nayi.
            val sessionId = job.attachToSession
                ?.takeIf { sessionManager.getSession(it) != null }
                ?: SessionDB.newSessionId()

            // Prompt — job ki skills hint ke roop me (agent ke global
            // skills index ke upar; per-job skills filter BAAD ME).
            // `extraPrompt` sirf is run ka hai — stored prompt nahi badalta.
            val userText = buildString {
                append(job.prompt)
                if (job.skills.isNotEmpty()) {
                    append("\n\n[Is kaam ke liye skills: ")
                    append(job.skills.joinToString(", "))
                    append("]")
                }
                if (!extraPrompt.isNullOrBlank()) {
                    append("\n\n[Is baar ke liye extra context (sirf is run ke liye, save nahi hoga): ")
                    append(extraPrompt.trim())
                    append("]")
                }
            }

            var turn: com.hermes.agent.agent.TurnResult? = null
            var runError: String? = null
            try {
                turn = agent.runConversation(
                    TurnRequest(
                        sessionId = sessionId,
                        userText = userText,
                        // Pin: request sabse upar (precedence jaali, Kadam 3).
                        requestModel = job.model,
                        requestProviderId = job.provider,
                        source = "cron"
                    )
                )
            } catch (e: Exception) {
                // Cancellation bhi yaha aati hai — use fail mana jata hai,
                // par job ka hisaab phir bhi update hota hai.
                runError = e.message ?: "turn fail: ${e::class.simpleName}"
            }
            val errorText = runError
                ?: turn?.error
                ?: if (turn?.status == TurnStatus.Failed) "turn fail (bina wajah)" else null
            val success = errorText == null && turn?.status != TurnStatus.Failed
            val replyText = turn?.finalMessage?.content?.trim().orEmpty()

            // Session ka title — asal `_set_cron_session_title` jaisa:
            // khaali kabhi nahi, "[Cron] <naam>" (dup ho toh #N — yaha
            // session title unique nahi hai, isliye seedha naam).
            try {
                sessionManager.renameSession(sessionId, "[Cron] ${job.name}")
            } catch (ignored: Exception) {
            }

            val finishNow = System.currentTimeMillis()
            if (success) {
                store.updateExecution(executionId) {
                    it.copy(
                        status = CronExecution.STATUS_COMPLETED,
                        finishedAt = finishNow,
                        deliveryOutcome = "delivered",
                        sessionId = sessionId
                    )
                }
                deliver(job, replyText, success = true, failureStreak = job.failureStreak)
            } else {
                val detail = errorText ?: "anjaan galti"
                store.updateExecution(executionId) {
                    it.copy(
                        status = CronExecution.STATUS_FAILED,
                        finishedAt = finishNow,
                        error = detail,
                        deliveryOutcome = "failed",
                        sessionId = sessionId
                    )
                }
                deliver(job, detail, success = false, failureStreak = job.failureStreak + 1)
            }

            // Job ka hisaab — asal mark_job_run jaisa.
            updateJobAfterRun(job, success, errorText, finishNow)
            return success
        } catch (e: Exception) {
            // Runner ki khud ki gadbad — execution ko failed likho,
            // job ko bhi fail mana jata hai (agle tick par dobara koshish).
            try {
                store.updateExecution(executionId) {
                    it.copy(
                        status = CronExecution.STATUS_FAILED,
                        finishedAt = System.currentTimeMillis(),
                        error = "runner galti: ${e.message ?: e::class.simpleName}",
                        deliveryOutcome = "failed"
                    )
                }
                updateJobAfterRun(job, false, "runner galti: ${e.message}", System.currentTimeMillis())
            } catch (ignored: Exception) {
            }
            return false
        } finally {
            runningJobs.remove(job.id)
        }
    }

    /**
     * Run ke baad job ka hisaab — asal `mark_job_run` + `_complete_job_record`.
     * - last run/status/error, failure streak (safal par 0; fail par +1).
     * - last_failure safal ke baad bhi REHTA hai (asal #118354).
     * - repeat poora ho toh completed (next_run null); warna agla run.
     * - schedule kharab ho (parse fail) toh recurring job `error` state
     *   (recoverable — asal `_is_recoverable_error_job`).
     */
    private suspend fun updateJobAfterRun(
        job: CronJob,
        success: Boolean,
        errorText: String?,
        finishNow: Long
    ) {
        val completed = job.repeatCompleted + 1
        val repeatDone = job.repeatTimes != null && completed >= job.repeatTimes
        store.updateJob(job.id) { current ->
            val now = System.currentTimeMillis()
            val next = if (repeatDone) {
                null
            } else {
                try {
                    current.resolvedSchedule().nextRunAfter(
                        afterMillis = current.nextRunAt ?: now,
                        lastRunMillis = finishNow,
                        nowMillis = now
                    )
                } catch (e: Exception) {
                    null
                }
            }
            val scheduleBroken = try {
                current.resolvedSchedule()
                false
            } catch (e: Exception) {
                true
            }
            val newState = when {
                repeatDone -> CronJob.STATE_COMPLETED
                scheduleBroken && current.isRecurring() -> CronJob.STATE_ERROR
                else -> CronJob.STATE_SCHEDULED
            }
            current.copy(
                lastRunAt = finishNow,
                lastStatus = if (success) "ok" else "failed",
                lastError = if (success) null else errorText,
                lastFailureAt = if (success) current.lastFailureAt else finishNow,
                lastFailureDetail = if (success) current.lastFailureDetail else errorText,
                failureStreak = if (success) 0 else current.failureStreak + 1,
                repeatCompleted = completed,
                state = newState,
                enabled = if (repeatDone) false else current.enabled,
                nextRunAt = if (newState == CronJob.STATE_SCHEDULED) next else null
            )
        }
    }

    /**
     * Delivery — asal `deliver=local`: natija session me hai hi (agent
     * ne likha), aur yaha notification se user tak pahunchta hai.
     * Fail hone par `failure_deliver` ho toh wahi nishan notification
     * me judta hai (platform delivery BAAD ME — abhi dono local hain).
     * Lagatar 3 fail par nudge judta hai (asal `_failure_streak_nudge`).
     */
    private fun deliver(
        job: CronJob,
        text: String,
        success: Boolean,
        failureStreak: Int
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel(manager)
        val displayText = buildString {
            if (success) {
                append(text.ifBlank { "Kaam ho gaya — koi jawab text nahi." }.take(500))
            } else {
                append("Fail: ")
                append(text.ifBlank { "anjaan galti" }.take(500))
                if (job.isRecurring() && failureStreak >= CronStore.FAILURE_NUDGE_THRESHOLD) {
                    append("\n\nYeh kaam lagatar $failureStreak baar fail ho raha hai — schedule ya provider/model jaanch lo.")
                }
                if (job.failureDeliver != null) {
                    append("\n(failure_deliver: ${job.failureDeliver} — abhi local hi jata hai.)")
                }
            }
        }
        val openApp = PendingIntent.getActivity(
            context,
            job.id.hashCode(),
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }.setContentTitle("[Cron] ${job.name}")
            .setContentText(displayText.take(200))
            .setStyle(Notification.BigTextStyle().bigText(displayText))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(NOTIFICATION_ID_BASE + (job.id.hashCode() and 0xFFFF), notification)
        } catch (ignored: Exception) {
            // Notification anumati na ho toh chup — session me natija hai hi.
            storeLastDeliveryError(job, "notification nahi bhej paye: ${ignored.message}")
        }
    }

    /** Delivery ki galti job par likho (fire-and-forget — runner ko na roke). */
    private fun storeLastDeliveryError(job: CronJob, message: String) {
        // Blocking call se bacho: alag thread par likho — runner ka
        // suspend scope yaha nahi hai (notification fail par hi hota hai).
        Thread {
            try {
                kotlinx.coroutines.runBlocking {
                    store.updateJob(job.id) { it.copy(lastDeliveryError = message) }
                }
            } catch (ignored: Exception) {
            }
        }.start()
    }

    private fun createChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Cron Jobs",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Tay-samay wale kaam ke natije" }
            manager.createNotificationChannel(channel)
        }
    }

    data class TickResult(
        val dueCount: Int,
        val ranCount: Int,
        val succeededCount: Int,
        val failedCount: Int,
        val recoveredCount: Int
    )

    companion object {
        private const val CHANNEL_ID = "hermes_cron"
        private const val NOTIFICATION_ID_BASE = 900_000
    }
}
