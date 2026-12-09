package com.hermes.agent.cron

import kotlinx.serialization.Serializable

/**
 * Cron job ka record — FINAL_PLAN Kadam 8.
 *
 * Asal roop: `cron/jobs.py` ka `create_job` record (wahi field naam,
 * wahi matlab). Scheduler ke aage badhaye hue hisse (next_run_at,
 * state, run counters) aur user ke likhe hue hisse (name, prompt,
 * schedule...) ek hi record me hain — asal jaisa.
 *
 * Android par NAHI (create ke waqt saaf mana — CronStore dekho):
 * - `monitor_script` / `monitor_url` — app ke andar shell nahi hai
 *   (terminal tool bhi seemit in-app shell hai, BAAD ME).
 * - `context_from` — dusre job ka output inject karna BAAD ME.
 * - `deliver` — abhi sirf `local` (session + notification). Telegram/
 *   Discord jaise platform adapters FINAL_PLAN §7 me BAAD ME hain;
 *   koi aur value ho toh local par girta hai, chupke se kho nahi jata.
 * - `enabled_toolsets` — record me rehta hai, par agent loop abhi
 *   hamesha API-server wala set dikhata hai (HermesAgent); per-job
 *   chhaant BAAD ME.
 * - `reasoning_effort` — record me rehta hai; per-job effort abhi
 *   TurnRequest se nahi jata (profile default chalta hai), BAAD ME.
 *
 * §10 se hai: `script` / `no_agent` / `interpreter` / `workdir` —
 * pre-run / no-agent `.sh` script (CronScriptRunner.kt dekho).
 *
 * `state`: "scheduled" / "paused" / "completed" / "error" (error sirf
 * tab jab compute_next_run fail ho — recurring job phir bhi recover
 * kar sakta hai, asal `_is_recoverable_error_job` jaisa).
 * `repeatTimes` null = hamesha (forever); `repeatCompleted` ginti.
 */
@Serializable
data class CronJob(
    /** 12 hex akshar — asal `uuid.uuid4().hex[:12]`. */
    val id: String,
    val name: String,
    /** Agent ko diya jane wala kaam (prompt). */
    val prompt: String,
    /** Is kaam ke liye skills (naam) — prompt me hint ke roop me judte hain. */
    val skills: List<String> = emptyList(),
    /** Pehli skill (asal `skill` field — pichli compatibility ke liye). */
    val skill: String? = null,
    /** Model/provider pin — khaali ho toh main model chalta hai (asal niyam). */
    val model: String? = null,
    val provider: String? = null,
    val baseUrl: String? = null,
    /** Asal schedule string — jaisi user ne likhi. */
    val scheduleText: String,
    /** Parse hua schedule — `scheduleText` se banta hai (CronSchedule). */
    val scheduleKind: String,
    /** Cron ho toh expression; interval ho toh minutes (string); once ho toh run_at millis (string). */
    val scheduleValue: String,
    /** Dikhane wala schedule — asal `schedule_display`. */
    val scheduleDisplay: String,
    /** repeat.times — null = forever. */
    val repeatTimes: Int? = null,
    /** repeat.completed — kitni baar chal chuka. */
    val repeatCompleted: Int = 0,
    val enabled: Boolean = true,
    val state: String = STATE_SCHEDULED,
    val pausedAt: Long? = null,
    val pausedReason: String? = null,
    val createdAt: Long,
    /** Agla run — epoch millis; paused/completed par null. */
    val nextRunAt: Long? = null,
    val lastRunAt: Long? = null,
    val lastStatus: String? = null,
    val lastError: String? = null,
    val lastDeliveryError: String? = null,
    /** Aakhri fail ({at, detail}) — baad ki safalta se MITTA NAHI (asal #118354). */
    val lastFailureAt: Long? = null,
    val lastFailureDetail: String? = null,
    /** Lagatar fail ki ginti — 3 par nudge (asal `failure_nudge_threshold` default 3). */
    val failureStreak: Int = 0,
    /** Delivery — abhi sirf "local" (session + notification). */
    val deliver: String = DELIVER_LOCAL,
    val origin: String? = null,
    val enabledToolsets: List<String>? = null,
    /** Jiski session me natija jode (asal `attach_to_session`); na ho toh nayi session. */
    val attachToSession: String? = null,
    val reasoningEffort: String? = null,
    /** Fail hone par natija kaha jaye — na ho toh `deliver` hi. */
    val failureDeliver: String? = null,
    /**
     * §10 pre-run / no-agent script — `cron/scripts/` folder ke
     * andar ki `.sh` file (relative / absolute / `~`); na ho toh
     * job purana (agent-only) rehta hai.
     */
    val script: String? = null,
    /**
     * §10 no-agent job — true ho toh script hi poora job hai (koi
     * LLM call nahi); script na ho toh `createJob` reject karta hai.
     */
    val noAgent: Boolean = false,
    /** §10 script chalane wala interpreter (sirf sh/bash absolute path). */
    val interpreter: String? = null,
    /** §10 script ka working directory (subprocess ka cwd). */
    val workdir: String? = null
) {
    companion object {
        const val STATE_SCHEDULED = "scheduled"
        const val STATE_PAUSED = "paused"
        const val STATE_COMPLETED = "completed"
        const val STATE_ERROR = "error"

        const val DELIVER_LOCAL = "local"
        const val DELIVER_ORIGIN = "origin"

        /** Asal `is_job_runnable`: enabled + pause nishan na ho. */
        fun CronJob.isRunnable(): Boolean =
            enabled && state == STATE_SCHEDULED && pausedAt == null

        /** Recurring (cron/interval) — once nahi. */
        fun CronJob.isRecurring(): Boolean =
            scheduleKind == "cron" || scheduleKind == "interval"

        /** Error-state wala recurring job — recover ho sakta hai, terminal nahi. */
        fun CronJob.isRecoverableError(): Boolean =
            state == STATE_ERROR && isRecurring()
    }

    /**
     * Stored schedule (kind + value) se schedule banao — run ke waqt
     * yahi istemal hota hai. Wajah: "in 30m" jaisa text dobara parse
     * karne par waqt aage khisak jayega; stored value wahi rehta hai
     * jo create ke waqt nikla tha.
     */
    fun resolvedSchedule(): CronSchedule = when (scheduleKind) {
        "once" -> CronSchedule.Once(
            runAtMillis = scheduleValue.toLong(),
            display = scheduleDisplay
        )
        "interval" -> CronSchedule.Interval(
            minutes = scheduleValue.toInt(),
            display = scheduleDisplay
        )
        else -> CronSchedule.CronExpr(expr = scheduleValue, display = scheduleDisplay)
    }

    /** Agla run nikalo — asal `compute_next_run(schedule, last_run_at)`. */
    fun computeNextRun(nowMillis: Long): Long? {
        val schedule = try {
            resolvedSchedule()
        } catch (e: Exception) {
            return null
        }
        return schedule.nextRunAfter(
            afterMillis = nextRunAt ?: nowMillis,
            lastRunMillis = lastRunAt,
            nowMillis = nowMillis
        )
    }
}

/**
 * Ek run ka hisaab — asal `cron/executions.py` ka chhota roop.
 * Statuses: claimed → running → completed / failed / unknown.
 * Claim TTL 300s (asal `FIRE_CLAIM_TTL_SECONDS`) — usse purana
 * claimed/running run `unknown` mana jata hai (recover).
 */
@Serializable
data class CronExecution(
    val id: String,
    val jobId: String,
    val jobName: String,
    /** Is run ka tay waqt (scheduled instant) — epoch millis. */
    val scheduledInstant: Long?,
    val status: String,
    val claimedAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val error: String? = null,
    /** Delivery ka natija — "delivered" / "failed" / "suppressed". */
    val deliveryOutcome: String? = null,
    val sessionId: String? = null
) {
    companion object {
        const val STATUS_CLAIMED = "claimed"
        const val STATUS_RUNNING = "running"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_UNKNOWN = "unknown"

        /** Asal `FIRE_CLAIM_TTL_SECONDS` — 300s. */
        const val CLAIM_TTL_MILLIS = 300_000L

        /** Terminal executions — zyada se zyada 1000 rakhe jate hain (asal). */
        const val MAX_TERMINAL_EXECUTIONS = 1000
    }
}
