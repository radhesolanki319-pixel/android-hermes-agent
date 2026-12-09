package com.hermes.agent.cron

import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant

/**
 * `cronjob_manage` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/cronjob_tools.py` ka `cronjob_manage` — ek hi tool
 * se saara cron: create/list/update/pause/resume/remove/run. Model ko
 * job ki id kabhi andaze se nahi leni — pehle `list` karo.
 *
 * - create: prompt (+schedule) chahiye; schedule ke roop wahi jo
 *   `CronSchedule.parse` samajhta hai ("30m", "in 30m", "every monday
 *   9am", "0 9 * * *", ISO timestamp).
 * - run: asal jaisa BACKGROUND me chalta hai — tool turant wapas aata
 *   hai, natija notification + session me milega (do baar chalane ki
 *   koshish ya poll mat karo). `prompt` us run ka transient context
 *   hai — stored prompt nahi badalta.
 * - model/provider/base_url schema me NAHI hain — asal handler jaisa:
 *   per-job inference pin user ka haq hai (Settings/dashboard), model
 *   khud nahi chunega. `pinned` sirf tab jab user saaf kahe: tab
 *   Settings me chuna hua provider/model job par lock hota hai.
 *
 * Android wali seema (saaf galti milegi, chupke se nahi):
 * - monitor / context_from — app ke andar shell nahi hai (terminal
 *   tool BAAD ME, seemit in-app shell).
 * - deliver — abhi sirf `local` (session + notification); Telegram/
 *   Discord jaise darwaze FINAL_PLAN §7 me BAAD ME hain. Koi aur
 *   value do toh `local` par gir jayega, note ke saath.
 * - attach_to_session=true — is tool ko turn ki session id nahi
 *   milti; UI (CronJobsActivity) se lagao.
 *
 * §10 se hai: `script` / `no_agent` / `interpreter` / `workdir` —
 * pre-run / no-agent `.sh` script (CronScriptRunner dekho).
 */
class CronJobTool(
    private val store: CronStore,
    /**
     * Runner lazy provider ke roop me — seedha `cronRunner` dene se
     * lazy-init cycle banta (toolRegistry → cronRunner → hermesAgent →
     * toolRegistry); execute ke waqt (init ke baad) resolve hota hai.
     */
    private val runnerProvider: () -> CronRunner,
    private val providerConfigStore: ProviderConfigStore,
    /** Background run ke liye app scope (run turant wapas aata hai). */
    private val scope: CoroutineScope
) : ToolHandler {

    override val name: String = "cronjob_manage"

    override val toolsets: Set<String> = setOf(Toolsets.CRONJOB)

    override val description: String =
        "Manage scheduled cron jobs: action='create' schedules a job from a prompt and/or " +
            "skills; 'list' inspects jobs; 'update'/'pause'/'resume'/'remove' manage one by " +
            "job_id (always list first — never guess job IDs); 'run' fires a job immediately " +
            "in the BACKGROUND (returns at once, outcome re-enters via notification/session — " +
            "do not wait or poll; optional 'prompt' adds transient context for that fire only). " +
            "Jobs run in a fresh session with no current-chat context, so prompts must be " +
            "self-contained, and the agent's FINAL RESPONSE is what gets delivered. Prefer " +
            "updating an existing job over creating near-duplicates."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "description": "One of: create, list, update, pause, resume, remove, run. When action=create, the 'schedule' and 'prompt' fields are REQUIRED."
            },
            "job_id": {
              "type": "string",
              "description": "Required for update/pause/resume/remove/run."
            },
            "prompt": {
              "type": "string",
              "description": "For create: the full self-contained prompt (paired with any skills as the task instruction). For run: optional transient context for that single fire (never persisted). For update: new prompt."
            },
            "schedule": {
              "type": "string",
              "description": "REQUIRED for create. Schedule forms: (1) recurring interval — '30m', 'every 2h', 'every hour'; (2) explicit one-shot by duration — 'in 30m', 'in 2h' (fires ONCE that far from now; use this for 'remind me in N minutes' — do NOT hand-compute an absolute timestamp); (3) natural day/time — 'every monday 9am', 'weekdays at 9am', 'every day at 9am'; (4) cron syntax — '0 9 * * *' (daily 9am); (5) absolute one-shot — ISO timestamp '2026-06-01T09:00:00'."
            },
            "name": {
              "type": "string",
              "description": "Optional human-friendly name"
            },
            "repeat": {
              "type": "integer",
              "description": "Optional repeat count. Omit for defaults (once for one-shot, forever for recurring)."
            },
            "deliver": {
              "type": "string",
              "description": "Where the job's output is posted. Android par abhi sirf 'local' chalta hai (session + notification); koi aur value 'local' par gir jayegi."
            },
            "failure_deliver": {
              "type": "string",
              "description": "Optional override target for FAILURE notices only (same grammar as deliver). 'local' suppresses them entirely. Omit = failures follow deliver."
            },
            "skills": {
              "type": "array",
              "items": {"type": "string"},
              "description": "Optional ordered skill names loaded before the cron prompt. On update, [] clears."
            },
            "skill": {
              "type": "string",
              "description": "Single skill name (skills ke saath mil jayega)."
            },
            "script": {
              "type": "string",
              "description": "Pre-run / no-agent script — cron/scripts/ folder ke andar ki .sh file (relative / absolute / ~). Run se pehle chalti hai; uska stdout prompt me context block banta hai. no_agent=true ho toh script hi poora job hai (koi LLM nahi)."
            },
            "monitor": {
              "type": "string",
              "description": "Change-detector (URL ya script path). Android app me nahi chalta — diya gaya toh saaf galti milegi."
            },
            "no_agent": {
              "type": "boolean",
              "description": "True = no LLM, sirf script (script chahiye). Script ka output hi natija hai — wake-gate false ya khaali output par silent success."
            },
            "interpreter": {
              "type": "string",
              "description": "Script chalane wala interpreter — sirf sh/bash absolute path (jaise /system/bin/sh). Na do toh .sh/.bash khud shell se chalti hai."
            },
            "context_from": {
              "type": "array",
              "items": {"type": "string"},
              "description": "Job ID(s) whose output is injected as context. Android app me abhi nahi — diya gaya toh saaf galti milegi."
            },
            "enabled_toolsets": {
              "type": "array",
              "items": {"type": "string"},
              "description": "Optional toolset names to restrict the job's agent to. Record me rehta hai; agent loop par abhi lagu nahi hota (BAAD ME)."
            },
            "workdir": {
              "type": "string",
              "description": "Script ka working directory (subprocess ka cwd, app ke files ke andar hona chahiye). Na do toh scripts folder ka parent chalta hai."
            },
            "attach_to_session": {
              "type": "boolean",
              "description": "True = delivery is CONTINUABLE in the origin chat. Is tool ko turn ki session id nahi milti — true par saaf galti milegi; UI se lagao."
            },
            "paused": {
              "type": "boolean",
              "description": "Create only: persist disabled atomically. Resume to schedule; explicit run remains available. Default false."
            },
            "paused_reason": {
              "type": "string",
              "description": "Create only: auditable reason; requires paused=true."
            },
            "reason": {
              "type": "string",
              "description": "Pause only: why the job is being paused."
            },
            "pinned": {
              "type": "boolean",
              "description": "For create/update. ONLY set when the user explicitly asks to pin (or unpin) a job's model. pinned=true locks the CURRENT Settings provider/model onto the job; pinned=false releases the lock. Never set it on your own initiative."
            },
            "include_disabled": {
              "type": "boolean",
              "description": "List only: paused jobs bhi dikhao. Default true."
            }
          },
          "required": ["action"]
        }
    """.trimIndent()

    /** Cron store app ke andar hi hai — hamesha uplabdh. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }
            ?.trim()?.lowercase().orEmpty()
        return try {
            when (action) {
                "create" -> create(args)
                "list" -> list(args)
                "update" -> update(args)
                "pause" -> pause(args)
                "resume" -> resume(args)
                "remove" -> remove(args)
                "run" -> run(args)
                "" -> ToolJson.error("cronjob_manage ko 'action' chahiye — create/list/update/pause/resume/remove/run")
                else -> ToolJson.error("cronjob_manage: anjaana action '$action'")
            }
        } catch (e: IllegalArgumentException) {
            // Store/schedule ki saaf mana — jaise beeta one-shot, script, khaali prompt.
            ToolJson.error("cronjob_manage fail: ${e.message}")
        } catch (e: Exception) {
            ToolJson.error("cronjob_manage fail: ${e.message ?: e::class.simpleName}")
        }
    }

    // ---- Actions ----

    private suspend fun create(args: JsonObject): String {
        rejectUnsupported(args)
        val prompt = with(ToolJson) { args.string("prompt") }?.trim().orEmpty()
        val scheduleText = with(ToolJson) { args.string("schedule") }?.trim().orEmpty()
        if (scheduleText.isEmpty()) {
            return ToolJson.error("create ke liye 'schedule' chahiye (jaise '30m', 'in 30m', 'every day at 9am', '0 9 * * *')")
        }
        val skills = canonicalSkills(args)
        val rawDeliver = with(ToolJson) { args.string("deliver") }?.trim().orEmpty()
        val deliver = normalizeDeliver(rawDeliver)
        // Na diya ho toh null (failures `deliver` ko follow karte hain — asal jaisa).
        val rawFailureDeliver = with(ToolJson) { args.string("failure_deliver") }?.trim().orEmpty()
        val failureDeliver = rawFailureDeliver.takeIf { it.isNotEmpty() }?.let { normalizeDeliver(it) }
        val paused = with(ToolJson) { args.bool("paused") }
        val pinned = with(ToolJson) { args.bool("pinned") }
        val (model, provider, baseUrl) = pinnedValues(pinned)
            ?: return ToolJson.error(
                "pinned=true par koi provider/model chuna hi nahi hai — " +
                    "pehle Settings me provider/model lagao, phir pin karo"
            )
        val job = store.createJob(
            prompt = prompt,
            scheduleText = scheduleText,
            name = with(ToolJson) { args.string("name") },
            repeatTimes = with(ToolJson) { args.int("repeat") },
            deliver = deliver,
            failureDeliver = failureDeliver,
            skills = skills,
            model = model,
            provider = provider,
            baseUrl = baseUrl,
            enabledToolsets = stringList(args, "enabled_toolsets"),
            paused = paused,
            pausedReason = with(ToolJson) { args.string("paused_reason") },
            // §10 — pre-run / no-agent script (no_agent=true ho toh
            // script chahiye — store reject karta hai).
            script = with(ToolJson) { args.string("script") },
            noAgent = with(ToolJson) { args.bool("no_agent") },
            interpreter = with(ToolJson) { args.string("interpreter") },
            workdir = with(ToolJson) { args.string("workdir") }
        )
        return ToolJson.ok {
            put("job", jobJson(job))
            put("job_id", job.id)
            put("message", buildString {
                append("Cron job '${job.name}' created.")
                if (!job.enabled) append(" Created PAUSED — resume to schedule, or explicitly run now.")
                if (rawDeliver.isNotEmpty() && deliver == CronJob.DELIVER_LOCAL &&
                    rawDeliver.lowercase() != "local" && rawDeliver.lowercase() != "origin"
                ) {
                    append(" Note: deliver '$rawDeliver' abhi nahi — local par gira diya (messaging darwaze BAAD ME).")
                }
            })
        }
    }

    private suspend fun list(args: JsonObject): String {
        val includeDisabled = with(ToolJson) { args.bool("include_disabled", true) }
        val jobs = store.loadJobs()
            .filter { includeDisabled || it.enabled }
        return ToolJson.ok {
            put("count", jobs.size)
            put("jobs", buildJsonArray {
                for (job in jobs) add(jobJson(job))
            })
        }
    }

    private suspend fun update(args: JsonObject): String {
        rejectUnsupported(args)
        val jobId = jobIdOrError(args) ?: return ToolJson.error("update ke liye 'job_id' chahiye — pehle 'list' karo, id andaze se mat lo")
        val existing = store.getJob(jobId)
            ?: return ToolJson.error("cronjob_manage: job '$jobId' nahi mila — pehle 'list' karo")
        val scheduleText = with(ToolJson) { args.string("schedule") }?.trim().orEmpty()
        // Schedule badla ho toh alag rasta (next_run dobara nikalta hai).
        var job = existing
        if (scheduleText.isNotEmpty() && scheduleText != existing.scheduleText) {
            job = store.updateSchedule(jobId, scheduleText)
                ?: return ToolJson.error("cronjob_manage: job '$jobId' update karte hue nahi mila")
        }
        val pinnedPresent = args.containsKey("pinned")
        val pinned = with(ToolJson) { args.bool("pinned") }
        val (model, provider, baseUrl) = if (pinnedPresent) {
            pinnedValues(pinned)
                ?: return ToolJson.error(
                    "pinned=true par koi provider/model chuna hi nahi hai — " +
                        "pehle Settings me provider/model lagao, phir pin karo"
                )
        } else {
            Triple(job.model, job.provider, job.baseUrl)
        }
        val updated = store.updateJob(jobId) { current ->
            var next = current
            with(ToolJson) {
                args.string("name")?.trim()?.takeIf { it.isNotEmpty() }?.let { next = next.copy(name = it) }
                args.string("prompt")?.trim()?.takeIf { it.isNotEmpty() }?.let { next = next.copy(prompt = it) }
                args.int("repeat")?.let { next = next.copy(repeatTimes = if (it <= 0) null else it) }
                args.string("deliver")?.let { next = next.copy(deliver = normalizeDeliver(it)) }
                args.string("failure_deliver")?.let {
                    val v = it.trim()
                    next = next.copy(failureDeliver = if (v.isEmpty()) null else normalizeDeliver(v))
                }
                if (args.containsKey("skills") || args.containsKey("skill")) {
                    next = next.copy(skills = canonicalSkills(args), skill = canonicalSkills(args).firstOrNull())
                }
                if (args.containsKey("enabled_toolsets")) {
                    next = next.copy(enabledToolsets = stringList(args, "enabled_toolsets"))
                }
                args.string("reasoning_effort")?.let {
                    next = next.copy(reasoningEffort = it.trim().takeIf { s -> s.isNotEmpty() })
                }
                // §10 — script fields (diye gaye toh badlo; khaali string
                // script/interpreter/workdir ko saaf karta hai).
                if (args.containsKey("script")) {
                    next = next.copy(script = args.string("script")?.trim()?.takeIf { it.isNotEmpty() })
                }
                if (args.containsKey("no_agent")) {
                    next = next.copy(noAgent = args.bool("no_agent"))
                }
                if (args.containsKey("interpreter")) {
                    next = next.copy(interpreter = args.string("interpreter")?.trim()?.takeIf { it.isNotEmpty() })
                }
                if (args.containsKey("workdir")) {
                    next = next.copy(workdir = args.string("workdir")?.trim()?.takeIf { it.isNotEmpty() })
                }
            }
            next = next.copy(model = model, provider = provider, baseUrl = baseUrl)
            next
        } ?: return ToolJson.error("cronjob_manage: job '$jobId' update karte hue nahi mila")
        return ToolJson.ok {
            put("job", jobJson(updated))
            put("message", "Cron job '${updated.name}' updated.")
        }
    }

    private suspend fun pause(args: JsonObject): String {
        val jobId = jobIdOrError(args) ?: return ToolJson.error("pause ke liye 'job_id' chahiye — pehle 'list' karo, id andaze se mat lo")
        val reason = with(ToolJson) { args.string("reason") }
            ?: with(ToolJson) { args.string("paused_reason") }
            ?: "Model ne roka"
        val job = store.pauseJob(jobId, reason)
            ?: return ToolJson.error("cronjob_manage: job '$jobId' nahi mila — pehle 'list' karo")
        return ToolJson.ok {
            put("job", jobJson(job))
            put("message", "Cron job '${job.name}' paused.")
        }
    }

    private suspend fun resume(args: JsonObject): String {
        val jobId = jobIdOrError(args) ?: return ToolJson.error("resume ke liye 'job_id' chahiye — pehle 'list' karo, id andaze se mat lo")
        val job = store.resumeJob(jobId)
            ?: return ToolJson.error("cronjob_manage: job '$jobId' nahi mila — pehle 'list' karo")
        return ToolJson.ok {
            put("job", jobJson(job))
            put("message", "Cron job '${job.name}' resumed.")
        }
    }

    private suspend fun remove(args: JsonObject): String {
        val jobId = jobIdOrError(args) ?: return ToolJson.error("remove ke liye 'job_id' chahiye — pehle 'list' karo, id andaze se mat lo")
        val job = store.getJob(jobId)
            ?: return ToolJson.error("cronjob_manage: job '$jobId' nahi mila — pehle 'list' karo")
        if (!store.deleteJob(jobId)) {
            return ToolJson.error("cronjob_manage: job '$jobId' mitaya nahi ja saka")
        }
        return ToolJson.ok {
            put("message", "Cron job '${job.name}' removed.")
            put("removed_job", buildJsonObject {
                put("id", job.id)
                put("name", job.name)
                put("schedule", job.scheduleDisplay)
            })
        }
    }

    private suspend fun run(args: JsonObject): String {
        val jobId = jobIdOrError(args) ?: return ToolJson.error("run ke liye 'job_id' chahiye — pehle 'list' karo, id andaze se mat lo")
        val job = store.getJob(jobId)
            ?: return ToolJson.error("cronjob_manage: job '$jobId' nahi mila — pehle 'list' karo")
        val extraPrompt = with(ToolJson) { args.string("prompt") }?.trim().orEmpty()
        // Asal jaisa: background me chalta hai, tool turant wapas aata
        // hai — natija notification + session me milega. Poll mat karo.
        scope.launch {
            try {
                runnerProvider().runJobNow(jobId, extraPrompt.takeIf { it.isNotEmpty() })
            } catch (ignored: Exception) {
            }
        }
        return ToolJson.ok {
            put("job", jobJson(job))
            put("job_id", job.id)
            put("message", "Job '${job.name}' background me chal raha hai — natija notification aur session me milega. Poll mat karo.")
        }
    }

    // ---- Sahayak ----

    private fun jobIdOrError(args: JsonObject): String? =
        with(ToolJson) { args.string("job_id") }?.trim()?.takeIf { it.isNotEmpty() }

    /** skill + skills ko ek list me (asal `_canonical_skills` jaisa). */
    private fun canonicalSkills(args: JsonObject): List<String> {
        val single = with(ToolJson) { args.string("skill") }?.trim().orEmpty()
        val list = stringList(args, "skills") ?: emptyList()
        return (listOf(single).filter { it.isNotEmpty() } + list).distinct()
    }

    private fun stringList(args: JsonObject, key: String): List<String>? {
        val element = args[key] ?: return null
        return try {
            element.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Android par na chalne wale fields — saaf galti (store bhi mana
     * karta hai, par tool pehle se batata hai taaki model samjhe).
     */
    private fun rejectUnsupported(args: JsonObject) {
        with(ToolJson) {
            val monitor = args.string("monitor")?.trim().orEmpty()
            require(monitor.isEmpty()) {
                "Monitor (URL/script change-detector) abhi nahi — BAAD ME."
            }
            val contextFrom = stringList(args, "context_from")
            require(contextFrom.isNullOrEmpty()) {
                "context_from (dusre job ka output) abhi nahi — BAAD ME."
            }
            require(!args.bool("attach_to_session")) {
                "attach_to_session is tool se nahi lag sakta — is tool ko turn ki session id nahi milti; UI (CronJobsActivity) se lagao."
            }
        }
    }

    /**
     * deliver ko local par lao — sirf local/origin rakhe jate hain
     * (CronJob record ke hisaab se); baaki local par girte hain.
     */
    private fun normalizeDeliver(raw: String?): String {
        val value = raw?.trim()?.lowercase().orEmpty()
        return when (value) {
            "", "local" -> CronJob.DELIVER_LOCAL
            "origin" -> CronJob.DELIVER_ORIGIN
            else -> CronJob.DELIVER_LOCAL
        }
    }

    /**
     * pinned=true → Settings me chuna hua provider/model job par lock
     * (user ka apna chunav, model ka nahi); false → lock kholo.
     * Pin na ho toh Triple(null, null, null) — job main model par chalega.
     */
    private fun pinnedValues(pinned: Boolean): Triple<String?, String?, String?>? {
        if (!pinned) return Triple(null, null, null)
        val provider = providerConfigStore.getSelectedProviderId()
        val model = providerConfigStore.getSelectedModel()
        if (provider.isNullOrBlank() || model.isNullOrBlank()) return null
        return Triple(model, provider, providerConfigStore.getBaseUrlOverride(provider))
    }

    /** Ek job ka dikhane wala JSON (asal `_format_job` ka chhota roop). */
    private fun jobJson(job: CronJob) = buildJsonObject {
        put("id", job.id)
        put("name", job.name)
        put("schedule", job.scheduleDisplay)
        put("schedule_text", job.scheduleText)
        put("state", job.state)
        put("enabled", job.enabled)
        put("next_run_at", job.nextRunAt?.let { Instant.ofEpochMilli(it).toString() })
        put("last_run_at", job.lastRunAt?.let { Instant.ofEpochMilli(it).toString() })
        put("last_status", job.lastStatus)
        put("last_error", job.lastError)
        put("repeat_completed", job.repeatCompleted)
        put("repeat_times", job.repeatTimes)
        put("deliver", job.deliver)
        put("prompt", job.prompt.take(PROMPT_PREVIEW_CHARS))
        put("skills", JsonArray(job.skills.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("model", job.model)
        put("provider", job.provider)
        // §10 — script job ke fields (na ho toh null).
        put("script", job.script)
        put("no_agent", job.noAgent)
        put("interpreter", job.interpreter)
        put("workdir", job.workdir)
    }

    companion object {
        /** Job list/create me prompt ki jhalak (poora prompt store me hai). */
        const val PROMPT_PREVIEW_CHARS = 300
    }
}
