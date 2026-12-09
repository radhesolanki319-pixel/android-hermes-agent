package com.hermes.agent.cron

import android.content.Context
import com.hermes.agent.cron.CronJob.Companion.isRecoverableError
import com.hermes.agent.cron.CronJob.Companion.isRunnable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Cron jobs + executions ka store — FINAL_PLAN Kadam 8.
 *
 * Asal roop: `cron/jobs.py` ka `jobs.json` (file store, lock ke saath)
 * + `cron/executions.py` ka SQLite. Yaha dono JSON files hain —
 * app ke private `filesDir/cron/` me (koi nayi Room entity nahi,
 * v1 schema chhede bina). Likhai atomic hai (temp file + rename)
 * aur ek Mutex ek samay ek hi writer rakhta hai (asal `_jobs_lock`
 * ka ek-process roop; multi-process gateway wale file-lock ki
 * zaroorat nahi — app ek hi process hai, FINAL_PLAN §3c).
 */
class CronStore(
    context: Context,
    cronDir: File = File(context.filesDir, DIR_NAME)
) {

    private val dir = cronDir.apply { mkdirs() }
    private val jobsFile = File(dir, JOBS_FILE)
    private val executionsFile = File(dir, EXECUTIONS_FILE)
    private val lock = Mutex()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    // ---- Jobs ----

    /** Saare jobs — load fail ho toh khaali list (store kabhi crash nahi karta). */
    suspend fun loadJobs(): List<CronJob> = lock.withLock { loadJobsLocked() }

    private fun loadJobsLocked(): List<CronJob> {
        if (!jobsFile.exists()) return emptyList()
        return try {
            json.decodeFromString<List<CronJob>>(jobsFile.readText())
        } catch (e: Exception) {
            // Kharab file — khaali se shuru karo (asal self-heal jaisa);
            // file ka naam badal kar backup rakho taaki data kho na jaye.
            try {
                jobsFile.renameTo(File(dir, "$JOBS_FILE.broken-${System.currentTimeMillis()}"))
            } catch (ignored: Exception) {
            }
            emptyList()
        }
    }

    private fun saveJobsLocked(jobs: List<CronJob>) {
        val tmp = File(dir, "$JOBS_FILE.tmp")
        tmp.writeText(json.encodeToString(jobs))
        // Atomic replace — beech me crash ho toh purani file bachi rehti hai.
        if (!tmp.renameTo(jobsFile)) {
            tmp.copyTo(jobsFile, overwrite = true)
            tmp.delete()
        }
    }

    suspend fun getJob(jobId: String): CronJob? =
        loadJobs().firstOrNull { it.id == jobId }

    /**
     * Naya job banao — asal `create_job` hu-ba-hu (naam/prompt/
     * schedule/repeat/deliver/pin), Android wali seema ke saath:
     * monitor/context_from par saaf mana (CronJob dekho). §10 se
     * `script` / `no_agent` / `interpreter` / `workdir` supported
     * hain — no_agent=true ho toh script hona hi chahiye.
     * Beeta hua one-shot mana hai (asal `_next_run_or_reject_past_oneshot`).
     */
    suspend fun createJob(
        prompt: String,
        scheduleText: String,
        name: String? = null,
        repeatTimes: Int? = null,
        deliver: String? = null,
        skills: List<String> = emptyList(),
        model: String? = null,
        provider: String? = null,
        baseUrl: String? = null,
        attachToSession: String? = null,
        reasoningEffort: String? = null,
        failureDeliver: String? = null,
        enabledToolsets: List<String>? = null,
        paused: Boolean = false,
        pausedReason: String? = null,
        // §10 — pre-run / no-agent script (CronScriptRunner dekho):
        script: String? = null,
        noAgent: Boolean = false,
        interpreter: String? = null,
        // Android par unsupported — diye gaye toh saaf galti:
        monitorScript: String? = null,
        monitorUrl: String? = null,
        contextFrom: List<String>? = null,
        workdir: String? = null
    ): CronJob {
        require(!noAgent || !script.isNullOrBlank()) {
            "no_agent wale job ke liye script chahiye (script .sh file, cron/scripts/ folder me)."
        }
        require(monitorScript.isNullOrBlank() && monitorUrl.isNullOrBlank()) {
            "Monitor wale job (monitor_script/monitor_url) abhi nahi — BAAD ME."
        }
        require(contextFrom.isNullOrEmpty()) {
            "context_from (dusre job ka output) abhi nahi — BAAD ME."
        }
        val promptText = prompt.trim()
        require(promptText.isNotEmpty() || skills.isNotEmpty()) {
            "Job ke liye prompt ya skill chahiye (khaali job nahi banta)."
        }
        val schedule = CronSchedule.parse(scheduleText)
        val now = System.currentTimeMillis()
        val repeat = when {
            repeatTimes == null -> null
            repeatTimes <= 0 -> null // 0/negative = forever (asal normalize).
            else -> repeatTimes
        }.let { r ->
            // Once ka repeat default 1 (asal create_job).
            if (schedule is CronSchedule.Once && r == null) 1 else r
        }
        val jobName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: promptText.take(50).trim().ifEmpty { "cron job" }
        val jobId = UUID.randomUUID().toString().replace("-", "").take(12)
        val nextRun = if (paused) {
            null
        } else {
            when (schedule) {
                is CronSchedule.Once -> {
                    require(schedule.runAtMillis > now) {
                        "One-shot ka waqt beet chuka hai ('$scheduleText') — aane wala waqt do."
                    }
                    schedule.runAtMillis
                }
                else -> schedule.nextRunAfter(now, null, now)
            }
        }
        val job = CronJob(
            id = jobId,
            name = jobName,
            prompt = promptText,
            skills = skills,
            skill = skills.firstOrNull(),
            model = model?.trim()?.takeIf { it.isNotEmpty() },
            provider = provider?.trim()?.takeIf { it.isNotEmpty() },
            baseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() },
            scheduleText = scheduleText.trim(),
            scheduleKind = schedule.kind,
            scheduleValue = when (schedule) {
                is CronSchedule.Once -> schedule.runAtMillis.toString()
                is CronSchedule.Interval -> schedule.minutes.toString()
                is CronSchedule.CronExpr -> schedule.expr
            },
            scheduleDisplay = schedule.display,
            repeatTimes = repeat,
            repeatCompleted = 0,
            enabled = !paused,
            state = if (paused) CronJob.STATE_PAUSED else CronJob.STATE_SCHEDULED,
            pausedAt = if (paused) now else null,
            pausedReason = if (paused) {
                pausedReason?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Created paused; awaiting operator approval."
            } else null,
            createdAt = now,
            nextRunAt = nextRun,
            deliver = deliver?.trim()?.takeIf { it.isNotEmpty() } ?: CronJob.DELIVER_LOCAL,
            enabledToolsets = enabledToolsets,
            attachToSession = attachToSession?.trim()?.takeIf { it.isNotEmpty() },
            reasoningEffort = reasoningEffort?.trim()?.takeIf { it.isNotEmpty() },
            failureDeliver = failureDeliver?.trim()?.takeIf { it.isNotEmpty() },
            script = script?.trim()?.takeIf { it.isNotEmpty() },
            noAgent = noAgent,
            interpreter = interpreter?.trim()?.takeIf { it.isNotEmpty() },
            workdir = workdir?.trim()?.takeIf { it.isNotEmpty() }
        )
        lock.withLock {
            val jobs = loadJobsLocked().toMutableList()
            jobs.add(job)
            saveJobsLocked(jobs)
        }
        return job
    }

    /** Job badlo — `update` ko purana record milta hai, naya wapas aata hai. */
    suspend fun updateJob(jobId: String, update: (CronJob) -> CronJob): CronJob? =
        lock.withLock {
            val jobs = loadJobsLocked().toMutableList()
            val idx = jobs.indexOfFirst { it.id == jobId }
            if (idx < 0) return@withLock null
            val updated = update(jobs[idx])
            jobs[idx] = updated
            saveJobsLocked(jobs)
            updated
        }

    suspend fun deleteJob(jobId: String): Boolean = lock.withLock {
        val jobs = loadJobsLocked().toMutableList()
        val removed = jobs.removeAll { it.id == jobId }
        if (removed) saveJobsLocked(jobs)
        removed
    }

    /** Job ko pause karo — asal `pause` (enabled=false + nishan). */
    suspend fun pauseJob(jobId: String, reason: String): CronJob? =
        updateJob(jobId) {
            it.copy(
                enabled = false, state = CronJob.STATE_PAUSED,
                pausedAt = System.currentTimeMillis(),
                pausedReason = reason.trim().takeIf { s -> s.isNotEmpty() },
                nextRunAt = null
            )
        }

    /** Job ko wapas chalao — asal `resume` (pause nishan saaf, next_run dobara). */
    suspend fun resumeJob(jobId: String): CronJob? {
        val now = System.currentTimeMillis()
        return updateJob(jobId) { job ->
            val next = try {
                val schedule = job.resolvedSchedule()
                when (schedule) {
                    is CronSchedule.Once -> {
                        // Beeta one-shot resume par dobara nahi chalega.
                        if (schedule.runAtMillis > now) schedule.runAtMillis else null
                    }
                    else -> schedule.nextRunAfter(now, job.lastRunAt, now)
                }
            } catch (e: Exception) {
                null
            }
            val runnable = next != null
            job.copy(
                enabled = true,
                state = if (runnable) CronJob.STATE_SCHEDULED else CronJob.STATE_COMPLETED,
                pausedAt = null,
                pausedReason = null,
                nextRunAt = next
            )
        }
    }

    /** Schedule badlo — asal `_apply_schedule_update` (next_run dobara). */
    suspend fun updateSchedule(jobId: String, scheduleText: String): CronJob? {
        val schedule = CronSchedule.parse(scheduleText)
        val now = System.currentTimeMillis()
        return updateJob(jobId) { job ->
            val next = when (schedule) {
                is CronSchedule.Once -> {
                    require(schedule.runAtMillis > now) {
                        "One-shot ka waqt beet chuka hai ('$scheduleText')."
                    }
                    schedule.runAtMillis
                }
                else -> schedule.nextRunAfter(now, job.lastRunAt, now)
            }
            job.copy(
                scheduleText = scheduleText.trim(),
                scheduleKind = schedule.kind,
                scheduleValue = when (schedule) {
                    is CronSchedule.Once -> schedule.runAtMillis.toString()
                    is CronSchedule.Interval -> schedule.minutes.toString()
                    is CronSchedule.CronExpr -> schedule.expr
                },
                scheduleDisplay = schedule.display,
                nextRunAt = if (job.isRunnable() || job.isRecoverableError()) next else job.nextRunAt
            )
        }
    }

    /** Due jobs — chalane layak, next_run_at beet chuka. */
    suspend fun dueJobs(nowMillis: Long): List<CronJob> =
        loadJobs().filter { job ->
            job.isRunnable() && job.nextRunAt != null && job.nextRunAt <= nowMillis
        }.sortedBy { it.nextRunAt }

    /** Agla due waqt (alarm lagane ke liye) — koi due na ho toh null. */
    suspend fun nextDueRunAt(nowMillis: Long): Long? =
        loadJobs()
            .filter { it.isRunnable() && it.nextRunAt != null && it.nextRunAt > nowMillis }
            .minOfOrNull { it.nextRunAt!! }

    // ---- Executions ----

    suspend fun recordExecution(execution: CronExecution) = lock.withLock {
        val list = loadExecutionsLocked().toMutableList()
        list.add(execution)
        saveExecutionsLocked(list)
    }

    suspend fun updateExecution(executionId: String, update: (CronExecution) -> CronExecution) =
        lock.withLock {
            val list = loadExecutionsLocked().toMutableList()
            val idx = list.indexOfFirst { it.id == executionId }
            if (idx >= 0) {
                list[idx] = update(list[idx])
                saveExecutionsLocked(list)
            }
        }

    suspend fun listExecutions(jobId: String? = null, limit: Int = 50): List<CronExecution> {
        val all = lock.withLock { loadExecutionsLocked() }
        val filtered = if (jobId == null) all else all.filter { it.jobId == jobId }
        return filtered.sortedByDescending { it.claimedAt }.take(limit)
    }

    /**
     * Beech me atke runs (claimed/running, TTL 300s se purane) ko
     * `unknown` karo — asal `recover_interrupted_executions`.
     * Kitne recover hue, woh ginti wapas.
     */
    suspend fun recoverInterruptedExecutions(nowMillis: Long): Int = lock.withLock {
        val list = loadExecutionsLocked().toMutableList()
        var recovered = 0
        for (i in list.indices) {
            val ex = list[i]
            if (ex.status in listOf(CronExecution.STATUS_CLAIMED, CronExecution.STATUS_RUNNING) &&
                nowMillis - ex.claimedAt > CronExecution.CLAIM_TTL_MILLIS
            ) {
                list[i] = ex.copy(
                    status = CronExecution.STATUS_UNKNOWN,
                    finishedAt = nowMillis,
                    error = "Run beech me atka (app band ho gayi ya crash) — TTL ${CronExecution.CLAIM_TTL_MILLIS / 1000}s beet gaya."
                )
                recovered++
            }
        }
        if (recovered > 0) saveExecutionsLocked(list)
        recovered
    }

    private fun loadExecutionsLocked(): List<CronExecution> {
        if (!executionsFile.exists()) return emptyList()
        return try {
            json.decodeFromString<List<CronExecution>>(executionsFile.readText())
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveExecutionsLocked(executions: List<CronExecution>) {
        // Terminal wale zyada se zyada 1000 (asal MAX_TERMINAL_DELIVERIES);
        // zinda (claimed/running) hamesha rehte hain.
        val terminal = executions.filter {
            it.status in listOf(
                CronExecution.STATUS_COMPLETED,
                CronExecution.STATUS_FAILED,
                CronExecution.STATUS_UNKNOWN
            )
        }
        val live = executions.filter {
            it.status == CronExecution.STATUS_CLAIMED ||
                it.status == CronExecution.STATUS_RUNNING
        }
        val kept = live + terminal.sortedByDescending { it.claimedAt }
            .take(CronExecution.MAX_TERMINAL_EXECUTIONS)
        val tmp = File(dir, "$EXECUTIONS_FILE.tmp")
        tmp.writeText(json.encodeToString(kept))
        if (!tmp.renameTo(executionsFile)) {
            tmp.copyTo(executionsFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val DIR_NAME = "cron"
        const val JOBS_FILE = "jobs.json"
        const val EXECUTIONS_FILE = "executions.json"

        /** Failure nudge ki seema — asal `cron.failure_nudge_threshold` default 3. */
        const val FAILURE_NUDGE_THRESHOLD = 3
    }
}
