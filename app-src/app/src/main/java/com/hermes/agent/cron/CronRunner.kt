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
import com.hermes.agent.tools.MessagingAdapter
import com.hermes.agent.tools.MessagingAdapterRegistry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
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
 * - Monitor/context_from jobs bante hi nahi (CronStore).
 * - Platform delivery (Telegram/Discord aadi) — delivery function me
 *   messaging adapters se jud kar platform-specific delivery enable kiya
 *   gaya hai (FINAL_PLAN §7 BAAD ME — is baat se local notification banti rahti
 *   hai saath hi platform par bhi message ja sakta hai).
 * - Per-job `enabled_toolsets`/`reasoning_effort` abhi lagu nahi hote
 *   (agent loop hamesha API-server set + profile default istemal karta
 *   hai); record me rehte hain, BAAD ME lagenge.
 * - §10 se hai: pre-run / no-agent `.sh` script (CronScriptRunner) —
 *   script ka stdout prompt-context banta hai, ya no-agent job ka
 *   poora natija.
 */
class CronRunner(
    private val context: Context,
    private val store: CronStore,
    private val agent: HermesAgent? = null,
    /**
     * Agent der se bane — CronRunner bante hi poora agent graph
     * NAHI banna chahiye (startup crash ki wajah); sirf asal job
     * turn par provider bulaya jata hai.
     */
    private val agentProvider: () -> HermesAgent = {
        requireNotNull(agent) { "CronRunner: agent ya agentProvider chahiye" }
    },
    private val sessionManager: SessionManager,
    /** Cron ka home — default profile par filesDir hi hai; naam wale profile par uska home (§4 profiles). */
    cronHomeDir: File = context.filesDir,
    /** Messaging adapters for platform delivery — wired from HermesApp. */
    private val messagingAdapters: MessagingAdapterRegistry? = null,
    /**
     * §10 platform delivery runner — HermesApp banata hai.
     * Ho toh non-local deliver values isse jate hain; na ho
     * toh (ya runner fail ho toh) local notification hi
     * fallback hai — natija kabhi chupke se nahi khota.
     */
    private val deliveryRunner: CronDeliveryRunner? = null
) {
    /** Ek samay ek hi tick — asal tick file-lock ka ek-process roop. */
    private val tickLock = Mutex()

    /** Is process me chal rahe jobs — do tick ek hi job na chalaye. */
    private val runningJobs = mutableSetOf<String>()

    /** §10 script runner — scripts `<cron home>/cron/scripts/` ke andar. */
    private val scriptRunner = CronScriptRunner(
        scriptsDir = File(cronHomeDir, "cron/scripts"),
        appFilesDir = cronHomeDir
    )

    /**
     * Due jobs chalao. Har job ka natija alag-alag record hota hai;
     * ek job ki gadbad dusre ko nahi rokti (asal tick jaisa).
     */
    suspend fun runDueJobs(nowMillis: Long = System.currentTimeMillis()): TickResult {
        return tickLock.withLock {
            // §10 delivery queue drain — pichle tick/process me
            // atki hui platform deliveries pehle nikalo (runner
            // na ho toh kuch nahi; galti tick ko nahi rokti).
            if (deliveryRunner != null) {
                try {
                    deliveryRunner.drainQueuedDeliveries()
                } catch (ignored: Exception) {
                }
            }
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

            // §10 pre-run / no-agent script — claim ke baad, prompt se
            // pehle (asal `_run_job_script` + claim heartbeat).
            var scriptResult: CronScriptRunner.ScriptResult? = null
            if (!job.script.isNullOrBlank()) {
                scriptResult = scriptRunner.runScript(
                    scriptPath = job.script,
                    workdir = job.workdir,
                    interpreter = job.interpreter,
                    heartbeat = {
                        // Claim 300s TTL se pehle expire na ho — lambi
                        // script chalte hue har 60s claimedAt refresh
                        // (asal `_RUN_CLAIM_HEARTBEAT_SECONDS`).
                        try {
                            store.updateExecution(executionId) {
                                it.copy(claimedAt = System.currentTimeMillis())
                            }
                        } catch (ignored: Exception) {
                        }
                    }
                )
                if (job.noAgent) {
                    // No-agent job — script hi poora job hai (koi LLM nahi).
                    return handleScriptOnlyJob(job, executionId, scriptResult)
                }
                val wakeAgent = CronScriptRunner.parseWakeGate(scriptResult.output)
                if (!wakeAgent ||
                    (scriptResult.success && scriptResult.output.isBlank())
                ) {
                    // Wake-gate false, ya safal + khaali output — kuch
                    // report karne ko nahi; silent success (koi
                    // notification nahi, asal silent-run jaisa).
                    return finishJobSilently(job, executionId, success = true)
                }
                // Script fail hone par bhi job fail nahi hota — output
                // prompt-context banta hai aur agent user ko report
                // karta hai (asal `_prepend_context_block`).
            }

            // Session — attach ho aur maujood ho toh wahi, warna nayi.
            val sessionId = job.attachToSession
                ?.takeIf { sessionManager.getSession(it) != null }
                ?: SessionDB.newSessionId()

            // Prompt — job ki skills hint ke roop me (agent ke global
            // skills index ke upar; per-job skills filter BAAD ME).
            // `extraPrompt` sirf is run ka hai — stored prompt nahi badalta.
            var userText = buildString {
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
            // §10 script output — prompt ke upar context block
            // (asal `_prepend_context_block`; fail hone par bhi judta
            // hai — agent user ko report karta hai).
            if (scriptResult != null) {
                userText = CronScriptRunner.prependContextBlock(
                    prompt = userText,
                    heading = if (scriptResult.success) {
                        CronScriptRunner.SCRIPT_OUTPUT_HEADING
                    } else {
                        CronScriptRunner.SCRIPT_ERROR_HEADING
                    },
                    intro = if (scriptResult.success) {
                        CronScriptRunner.SCRIPT_OUTPUT_INTRO
                    } else {
                        CronScriptRunner.SCRIPT_ERROR_INTRO
                    },
                    body = scriptResult.output
                )
            }

            var turn: com.hermes.agent.agent.TurnResult? = null
            var runError: String? = null
            try {
                turn = agentProvider().runConversation(
                    TurnRequest(
                        sessionId = sessionId,
                        userText = userText,
                        // Pin: request sabse upar (precedence jaali, Kadam 3).
                        requestModel = job.model,
                        requestProviderId = job.provider,
                        source = "cron"
                    )
                )
            } catch (e: Throwable) {
                // Cancellation aur Error bhi yaha aati hai — use fail mana jata hai,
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
                deliver(job, replyText, success = true, failureStreak = job.failureStreak, executionId = executionId)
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
                deliver(job, detail, success = false, failureStreak = job.failureStreak + 1, executionId = executionId)
            }

            // Job ka hisaab — asal mark_job_run jaisa.
            updateJobAfterRun(job, success, errorText, finishNow)
            return success
        } catch (e: Throwable) {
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
     * §10 no-agent job — script hi poora job hai (koi LLM call nahi).
     * - Wake-gate false, ya safal + khaali output → silent success
     *   (execution completed, deliveryOutcome "suppressed", koi
     *   notification nahi — asal silent-run jaisa).
     * - Safal + output → output notification se deliver.
     * - Fail → execution failed, output hi error, failure notification.
     */
    private suspend fun handleScriptOnlyJob(
        job: CronJob,
        executionId: String,
        result: CronScriptRunner.ScriptResult
    ): Boolean {
        val wakeAgent = CronScriptRunner.parseWakeGate(result.output)
        if (!wakeAgent || (result.success && result.output.isBlank())) {
            return finishJobSilently(job, executionId, success = true)
        }
        val finishNow = System.currentTimeMillis()
        if (result.success) {
            store.updateExecution(executionId) {
                it.copy(
                    status = CronExecution.STATUS_COMPLETED,
                    finishedAt = finishNow,
                    deliveryOutcome = "delivered"
                )
            }
            deliver(job, result.output, success = true, failureStreak = job.failureStreak, executionId = executionId)
            updateJobAfterRun(job, true, null, finishNow)
            return true
        }
        store.updateExecution(executionId) {
            it.copy(
                status = CronExecution.STATUS_FAILED,
                finishedAt = finishNow,
                error = result.output,
                deliveryOutcome = "failed"
            )
        }
        deliver(job, result.output, success = false, failureStreak = job.failureStreak + 1, executionId = executionId)
        updateJobAfterRun(job, false, result.output, finishNow)
        return false
    }

    /**
     * Silent run finish — asal `_run_job_script` ka "silent success":
     * execution completed (ya failed), deliveryOutcome "suppressed",
     * job ka hisaab normal, KOI notification nahi.
     */
    private suspend fun finishJobSilently(
        job: CronJob,
        executionId: String,
        success: Boolean,
        errorText: String? = null
    ): Boolean {
        val finishNow = System.currentTimeMillis()
        store.updateExecution(executionId) {
            it.copy(
                status = if (success) CronExecution.STATUS_COMPLETED else CronExecution.STATUS_FAILED,
                finishedAt = finishNow,
                error = errorText,
                deliveryOutcome = "suppressed"
            )
        }
        updateJobAfterRun(job, success, errorText, finishNow)
        return success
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
     * Delivery ka raasta tay karo:
     * - Asardar deliver value "local" ho (safalta par job.deliver,
     *   fail par failure_deliver pehle) toh sirf local
     *   notification — purana vyavhaar, bilkul waisa hi.
     * - Warna [deliveryRunner] ho toh platform delivery usse;
     *   safal ho toh wahi kaafi hai (asal vyavhaar). Runner
     *   fail ho ya na ho toh local notification fallback +
     *   `last_delivery_error` job par — natija kabhi chupke
     *   se nahi khota.
     */
    private suspend fun deliver(
        job: CronJob,
        text: String,
        success: Boolean,
        failureStreak: Int,
        executionId: String? = null
    ) {
        val effectiveDeliver = if (success) {
            job.deliver
        } else {
            job.failureDeliver ?: job.deliver
        }
        val runner = deliveryRunner
        if (runner != null && normalizeDeliverValue(effectiveDeliver) != CronJob.DELIVER_LOCAL) {
            val outcome = try {
                runner.deliver(job, text, success, failureStreak, executionId)
            } catch (e: Exception) {
                null
            }
            if (outcome != null && outcome.error == null) {
                if (outcome.unverifiedTargets.isNotEmpty()) {
                    storeLastDeliveryError(
                        job,
                        "delivery hui par pushti nahi mili: " +
                            outcome.unverifiedTargets.joinToString(", ")
                    )
                }
                return
            }
            storeLastDeliveryError(
                job,
                outcome?.error ?: "platform delivery fail (runner ne jawab nahi diya)"
            )
        }
        deliverLocalNotification(job, text, success, failureStreak)
    }

    /**
     * Local delivery — asal `deliver=local`: natija session me hai hi
     * (agent ne likha), aur yaha notification se user tak pahunchta
     * hai. Fail hone par `failure_deliver` ho toh wahi nishan
     * notification me judta hai. Lagatar 3 fail par nudge judta hai
     * (asal `_failure_streak_nudge`).
     */
    private fun deliverLocalNotification(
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
