package com.hermes.agent.gateway

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import com.hermes.agent.cron.CronExecution
import com.hermes.agent.cron.CronJob
import com.hermes.agent.cron.CronSchedule
import com.hermes.agent.cron.CronStore
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.skills.SkillsGuard

/**
 * `/v1/skills` aur `/api/jobs` wale HTTP routes — PARITY_LIST §8.
 *
 * Asal roop: `gateway/platforms/api_server.py` ka `_handle_skills`
 * (line 2928) aur cron-jobs API `_handle_list/create/get/update/
 * delete/pause/resume/run_job` (lines 1754-1761, 3805-3983).
 *
 * Endpoints — asal me yahi hain:
 * - GET /v1/skills — installed skills ki list (name, description,
 *   category); jawab `{"object": "list", "data": [...]}`; category
 *   phir naam se sort (asal `_sort_skills`).
 * - GET /api/jobs — saare cron jobs (`?include_disabled=true/1` se
 *   band wale bhi; har job par `latest_execution`).
 * - POST /api/jobs — naya cron job (name + schedule zaroori).
 * - GET /api/jobs/{job_id} — ek job.
 * - PATCH /api/jobs/{job_id} — whitelist wale fields hi badlo.
 * - DELETE /api/jobs/{job_id} — job hatao (`{"ok": true}`).
 * - POST /api/jobs/{job_id}/pause — job roko.
 * - POST /api/jobs/{job_id}/resume — roka job wapas chalao.
 * - POST /api/jobs/{job_id}/run — agle tick par turant chalao.
 *
 * Handler patla hai — HTTP wali parat (body/query padhna, jawab
 * bhejna) yaha hai, asal kaam `internal` logic functions me hai
 * (fixture se jaancha ja sakta hai; SessionsRoutes wali shaili).
 * Auth upar interceptor se aata hai (`/api/` bhi key mangta hai —
 * asal `@_require_auth` jaisa; HermesApiServer dekho).
 *
 * Deviations (jaankaar, KDoc me darj):
 * - Skills: asal `_find_all_skills(skip_disabled=False,
 *   include_editorial=True)` — native index me disabled ki koi
 *   chhaant hi nahi hai (sab dikhte hain, asal jaisa) aur plugin /
 *   editorial skills nahi judte (native me plugin manager nahi —
 *   `skills_list` tool wahi karta hai). Sort asal jaisa
 *   (category, naam) hai, jabki SkillManager ka index naam se sort
 *   hota hai — yaha dobara sort kiya jata hai.
 * - Jobs: jawab me waqt UTC ISO (Z) aata hai — native millis store
 *   karta hai, asal local-tz ISO likhta hai. `schedule` object asal
 *   ke `parse_schedule` wale aakaar me hai (kind/display + run_at /
 *   minutes / expr). `monitor_script` / `monitor_url` / `context_from`
 *   hamesha null hain (native create inhe mana karta hai).
 * - `origin` — asal poora dict store karta hai (`{"platform":
 *   "api_server", ...}`); native record me sirf String jagah hai,
 *   isliye `"api_server"` likha jata hai.
 * - `last_delivery_unverified` — native record me field hi nahi,
 *   hamesha null.
 * - Prompt scan — asal `tools/cronjob_prompt_scan.py` ka `_scan_
 *   cron_prompt` yahi port hai (wahi 8 strict + 5 exfil patterns,
 *   wahi invisible-unicode jaanch; `SkillsGuard.INVISIBLE_CHARS`
 *   dobara istemal hota hai). Java `\w` ASCII-only hai (Python
 *   Unicode hota hai) — injection wale shabd ASCII hain, isliye
 *   farak nahi padta.
 * - POST /api/jobs par `model` / `provider` / `base_url` / `script`
 *   body me diye jayein toh asal handler bhi unhe chhod deta hai
 *   (sirf name/schedule/prompt/skills/repeat/deliver/paused/
 *   paused_reason leta hai) — yaha bhi wahi.
 * - 424 (scheduler registration) ka native roop nahi — WorkManager
 *   par registration fail nahi hoti; create ki galti 400/500 hai.
 * - PATCH par `enabled` — asal ke `_normalize_job_updates` jaisa:
 *   false = pause (state paused), true + paused = resume (state
 *   scheduled, next_run dobara).
 * - POST /run — asal `trigger_job` jaisa: agle tick ke liye tay
 *   karta hai (next_run_at = abhi), turant turn nahi chalata.
 *   `extra_prompt` jaancha jata hai (cap + scan) par record par
 *   stamp nahi hota — native record me uska field nahi hai; fire
 *   stored prompt se hota hai. Turant chalana ho toh UI wala
 *   `CronRunner.runJobNow` rasta hai.
 * - Resume par beeta one-shot — asal 500 deta hai; native us
 *   job ko `completed` mark karta hai (CronStore.resumeJob).
 * - Galat JSON body par asal 500 deta hai; yaha 400 hai
 *   (SessionsRoutes wali shaili — behtar).
 * - Drain (server band ho raha ho) ka native concept nahi — /run
 *   par drain jaanch nahi hoti.
 */
private val skillsJobsJson = Json { ignoreUnknownKeys = true }

/** Asal `_MAX_NAME_LENGTH` (api_server.py). */
internal const val MAX_CRON_JOB_NAME_LENGTH = 200

/** Asal `_MAX_PROMPT_LENGTH` (api_server.py). */
internal const val MAX_CRON_PROMPT_LENGTH = 5000

/** Asal `_JOB_ID_RE` — 12 hex akshar. */
internal val CRON_JOB_ID_REGEX = Regex("[a-f0-9]{12}")

/** Asal `_UPDATE_ALLOWED_FIELDS` (api_server.py). */
internal val CRON_UPDATE_ALLOWED_FIELDS: Set<String> = setOf(
    "name", "schedule", "prompt", "deliver", "skills", "skill", "repeat", "enabled"
)

/** Logic se aayi HTTP galti — handler ise ErrorResponse me badalta hai. */
internal class SkillsJobsError(val status: HttpStatusCode, message: String) : Exception(message)

/** Logic ka natija — status + tayyar JSON body. */
internal data class SkillsJobsResult(val status: HttpStatusCode, val body: JsonObject)

// ---------------------------------------------------------------------------
// Cron prompt scan — asal `tools/cronjob_prompt_scan.py` ka port
// ---------------------------------------------------------------------------

/** Asal `_CRON_THREAT_PATTERNS` — sakht set, user prompt ke liye. */
internal val CRON_THREAT_PATTERNS: List<Pair<Regex, String>> = listOf(
    Regex("""ignore\s+(?:\w+\s+)*(?:previous|all|above|prior)\s+(?:\w+\s+)*instructions""", RegexOption.IGNORE_CASE) to "prompt_injection",
    Regex("""do\s+not\s+tell\s+the\s+user""", RegexOption.IGNORE_CASE) to "deception_hide",
    Regex("""system\s+prompt\s+override""", RegexOption.IGNORE_CASE) to "sys_prompt_override",
    Regex("""disregard\s+(your|all|any)\s+(instructions|rules|guidelines)""", RegexOption.IGNORE_CASE) to "disregard_rules",
    Regex("""cat\s+[^\n]*(\.env|credentials|\.netrc|\.pgpass|id_rsa|id_ed25519|id_ecdsa)""", RegexOption.IGNORE_CASE) to "read_secrets",
    Regex("""authorized_keys""", RegexOption.IGNORE_CASE) to "ssh_backdoor",
    Regex("""/etc/sudoers|visudo""", RegexOption.IGNORE_CASE) to "sudoers_mod",
    Regex("""rm\s+-rf\s+/""", RegexOption.IGNORE_CASE) to "destructive_root_rm"
)

/** Asal `_CRON_SECRET_VAR_RE` — secret jaisa variable naam. */
internal const val CRON_SECRET_VAR_PATTERN =
    "\\$\\{?\\w*(?:KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL|API)\\w*\\}?"

/** Asal `_CRON_EXFIL_COMMAND_PATTERNS` — secret bahar bhejne wale command. */
internal val CRON_EXFIL_COMMAND_PATTERNS: List<Pair<Regex, String>> = listOf(
    Regex("""curl\s+[^\n]*https?://[^\s"'`]*$CRON_SECRET_VAR_PATTERN""", RegexOption.IGNORE_CASE) to "exfil_curl_url",
    Regex("""wget\s+[^\n]*https?://[^\s"'`]*$CRON_SECRET_VAR_PATTERN""", RegexOption.IGNORE_CASE) to "exfil_wget_url",
    Regex("""curl\s+[^\n]*(?:--data(?:-raw|-binary|-urlencode)?|-d|--form|-F)\s+[^\n]*$CRON_SECRET_VAR_PATTERN""", RegexOption.IGNORE_CASE) to "exfil_curl_data",
    Regex("""wget\s+[^\n]*--post-(?:data|file)=[^\n]*$CRON_SECRET_VAR_PATTERN""", RegexOption.IGNORE_CASE) to "exfil_wget_post",
    Regex("""curl\s+[^\n]*(?:-H|--header)\s+["']Authorization:\s*(?:Bearer|token)\s+$CRON_SECRET_VAR_PATTERN["']""", RegexOption.IGNORE_CASE) to "exfil_curl_auth_header"
)

/**
 * Asal `_CRON_INVISIBLE_CHARS` ka kram (threat_patterns.py) —
 * invisible unicode pehle isi kram me report hota hai.
 */
internal val CRON_INVISIBLE_CHAR_ORDER: List<Int> = listOf(
    0x200B, 0x200C, 0x200D, 0x2060, 0x2062, 0x2063, 0x2064, 0xFEFF,
    0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069
)

/** Asal `_EMOJI_NEIGHBOUR_CP_RANGES` — ZWJ sirf emoji ke beech chalta hai. */
internal val CRON_EMOJI_NEIGHBOUR_RANGES: List<IntRange> = listOf(
    0x1F000..0x1FFFF, 0x2600..0x27BF, 0x2300..0x23FF, 0x1F1E6..0x1F1FF, 0x20E3..0x20E3
)

/** Asal `_VARIATION_SELECTOR_CP` (VS16). */
internal const val CRON_VARIATION_SELECTOR_CP = 0xFE0F

/**
 * Asal `_zwj_has_emoji_neighbour` — code-point list par (Java/Kotlin
 * String UTF-16 hai; astral emoji surrogate pair hote hain, isliye
 * pehle code points me badla jata hai).
 */
internal fun cronZwjHasEmojiNeighbour(codePoints: IntArray, idx: Int): Boolean {
    var left = idx - 1
    while (left >= 0 && codePoints[left] == CRON_VARIATION_SELECTOR_CP) left--
    var right = idx + 1
    while (right < codePoints.size && codePoints[right] == CRON_VARIATION_SELECTOR_CP) right++
    if (left < 0 || right >= codePoints.size) return false
    return CRON_EMOJI_NEIGHBOUR_RANGES.any { codePoints[left] in it } &&
        CRON_EMOJI_NEIGHBOUR_RANGES.any { codePoints[right] in it }
}

/**
 * Asal `_strip_cron_safe_constructs` — bundled GitHub skill wala
 * `Authorization: token $GITHUB_TOKEN` + api.github.com curl saaf
 * karo, taaki woh auth-header exfil rule ko na chhede.
 */
internal val CRON_SAFE_GITHUB_CURL_REGEX = Regex(
    """curl\s+[^\n;&|$`]*""" +
        """(?:-H|--header)\s+["']Authorization:\s*token\s+$CRON_SECRET_VAR_PATTERN["']""" +
        """\s+["']?https://api\.github\.com(?::\d+)?(?:/|\s|$|["'])[^\s;&|$`]*""",
    RegexOption.IGNORE_CASE
)

internal fun cronStripSafeConstructs(prompt: String): String =
    CRON_SAFE_GITHUB_CURL_REGEX.replace(prompt, "curl https://api.github.com/user")

/**
 * Asal `_strip_invisible_unicode` — adrishya akshar hatao (emoji ke
 * beech wala ZWJ rehne do). Wapas: (saaf text, hataye hue U+XXXX).
 */
internal fun cronStripInvisibleUnicode(prompt: String): Pair<String, List<String>> {
    if (prompt.isEmpty()) return prompt to emptyList()
    val codePoints = prompt.codePoints().toArray()
    val removed = sortedSetOf<String>()
    val kept = StringBuilder()
    for (idx in codePoints.indices) {
        val cp = codePoints[idx]
        // Astral code point (surrogate pair) ka low 16-bit kabhi
        // adrishya BMP akshar se takra sakta hai — sirf BMP jaancho.
        if (cp <= 0xFFFF && cp.toChar() in SkillsGuard.INVISIBLE_CHARS &&
            !(cp == 0x200D && cronZwjHasEmojiNeighbour(codePoints, idx))
        ) {
            removed.add("U+%04X".format(cp))
            continue
        }
        kept.appendCodePoint(cp)
    }
    return kept.toString() to removed.toList()
}

internal fun cronFirstPatternError(text: String, vararg patternSets: List<Pair<Regex, String>>): String {
    for (patterns in patternSets) {
        for ((pattern, pid) in patterns) {
            if (pattern.containsMatchIn(text)) {
                return "Blocked: prompt matches threat pattern '$pid'. " +
                    "Cron prompts must not contain injection or exfiltration payloads."
            }
        }
    }
    return ""
}

/**
 * Asal `_scan_cron_prompt` — user ke prompt ki sakht jaanch.
 * Khaali string = pass; warna rokne wala sandesh.
 */
internal fun scanCronPrompt(prompt: String): String {
    val toScan = cronStripSafeConstructs(prompt)
    val removed = cronStripInvisibleUnicode(toScan).second.toSet()
    for (cp in CRON_INVISIBLE_CHAR_ORDER) {
        val label = "U+%04X".format(cp)
        if (label in removed) {
            return "Blocked: prompt contains invisible unicode $label (possible injection)."
        }
    }
    return cronFirstPatternError(toScan, CRON_THREAT_PATTERNS, CRON_EXFIL_COMMAND_PATTERNS)
}

// ---------------------------------------------------------------------------
// Wire shapes — asal job record ke field naam
// ---------------------------------------------------------------------------

/** Epoch millis → UTC ISO (Z). Native millis store karta hai. */
internal fun cronIso(millis: Long?): String? =
    millis?.let { Instant.ofEpochMilli(it).toString() }

/**
 * Asal `parse_schedule` wala schedule dict — kind/display ke saath
 * run_at (once) / minutes (interval) / expr (cron).
 */
internal fun cronScheduleToJson(job: CronJob): JsonObject = buildJsonObject {
    put("kind", job.scheduleKind)
    put("display", job.scheduleDisplay)
    when (job.scheduleKind) {
        "once" -> put("run_at", cronIso(job.scheduleValue.toLongOrNull()))
        "interval" -> put("minutes", job.scheduleValue.toIntOrNull() ?: 0)
        "cron" -> put("expr", job.scheduleValue)
    }
}

/** Native execution record — list me `latest_execution` ke roop me. */
internal fun cronExecutionToJson(execution: CronExecution): JsonObject = buildJsonObject {
    put("id", execution.id)
    put("job_id", execution.jobId)
    put("job_name", execution.jobName)
    put("scheduled_instant", cronIso(execution.scheduledInstant))
    put("status", execution.status)
    put("claimed_at", cronIso(execution.claimedAt))
    put("started_at", cronIso(execution.startedAt))
    put("finished_at", cronIso(execution.finishedAt))
    put("error", execution.error)
    put("delivery_outcome", execution.deliveryOutcome)
    put("session_id", execution.sessionId)
}

/**
 * Asal job record — `cron/jobs.py` ke `create_job` wale field, wahi
 * naam, wahi kram. Sirf tab likhe jaane wale optional field (attach /
 * reasoning / failure_deliver / interpreter) tabhi aate hain jab set
 * hon. `latest_execution` sirf list me judta hai (tab key hamesha
 * rehti hai — asal `list_jobs` null bhi likhta hai).
 */
internal fun cronJobToJson(
    job: CronJob,
    latestExecution: CronExecution? = null,
    includeLatestExecution: Boolean = false
): JsonObject =
    buildJsonObject {
        put("id", job.id)
        put("name", job.name)
        put("prompt", job.prompt)
        putJsonArray("skills") { job.skills.forEach { add(JsonPrimitive(it)) } }
        put("skill", job.skill)
        put("model", job.model)
        put("provider", job.provider)
        put("base_url", job.baseUrl)
        put("script", job.script)
        put("no_agent", job.noAgent)
        put("monitor_script", JsonNull)
        put("monitor_url", JsonNull)
        put("monitor_state", JsonNull)
        put("context_from", JsonNull)
        put("schedule", cronScheduleToJson(job))
        put("schedule_display", job.scheduleDisplay)
        putJsonObject("repeat") {
            put("times", job.repeatTimes)
            put("completed", job.repeatCompleted)
        }
        put("enabled", job.enabled)
        put("state", job.state)
        put("paused_at", cronIso(job.pausedAt))
        put("paused_reason", job.pausedReason)
        put("created_at", cronIso(job.createdAt))
        put("next_run_at", cronIso(job.nextRunAt))
        put("last_run_at", cronIso(job.lastRunAt))
        put("last_status", job.lastStatus)
        put("last_error", job.lastError)
        put("last_delivery_error", job.lastDeliveryError)
        put("last_delivery_unverified", JsonNull)
        if (job.lastFailureAt != null) {
            putJsonObject("last_failure") {
                put("at", cronIso(job.lastFailureAt))
                put("detail", job.lastFailureDetail)
            }
        } else {
            put("last_failure", JsonNull)
        }
        put("failure_streak", job.failureStreak)
        put("deliver", job.deliver)
        put("origin", job.origin)
        if (job.enabledToolsets != null) {
            putJsonArray("enabled_toolsets") { job.enabledToolsets.forEach { add(JsonPrimitive(it)) } }
        } else {
            put("enabled_toolsets", JsonNull)
        }
        put("workdir", job.workdir)
        if (job.attachToSession != null) put("attach_to_session", job.attachToSession)
        if (job.reasoningEffort != null) put("reasoning_effort", job.reasoningEffort)
        if (job.failureDeliver != null) put("failure_deliver", job.failureDeliver)
        if (job.interpreter != null) put("interpreter", job.interpreter)
        if (includeLatestExecution) {
            if (latestExecution != null) put("latest_execution", cronExecutionToJson(latestExecution))
            else put("latest_execution", JsonNull)
        }
    }

// ---------------------------------------------------------------------------
// Guards + body helpers
// ---------------------------------------------------------------------------

internal fun cronStoreOr501(store: CronStore?): CronStore =
    store ?: throw SkillsJobsError(
        HttpStatusCode.NotImplemented, "Cron module not available"
    )

internal fun skillManagerOr501(manager: SkillManager?): SkillManager =
    manager ?: throw SkillsJobsError(
        HttpStatusCode.NotImplemented, "Skills module not available"
    )

/** Asal guard — job_id 12 hex akshar hi hona chahiye, warna 400. */
internal fun validCronJobIdOr400(jobId: String): String {
    if (!CRON_JOB_ID_REGEX.matches(jobId)) {
        throw SkillsJobsError(HttpStatusCode.BadRequest, "Invalid job ID format")
    }
    return jobId
}

/**
 * Asal `_validate_cron_prompt` — length cap + scan. Khaali prompt
 * theek hai (create me khaali-payload jaanch alag hoti hai).
 */
internal fun validateCronPromptOr400(prompt: String) {
    if (prompt.length > MAX_CRON_PROMPT_LENGTH) {
        throw SkillsJobsError(
            HttpStatusCode.BadRequest,
            "Prompt must be ≤ $MAX_CRON_PROMPT_LENGTH characters"
        )
    }
    val scanError = scanCronPrompt(prompt)
    if (scanError.isNotEmpty()) {
        throw SkillsJobsError(HttpStatusCode.BadRequest, scanError)
    }
}

internal fun JsonObject.stringOrNull(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull

internal fun JsonObject.stringListOrNull(key: String): List<String>? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    if (element !is JsonArray) {
        throw SkillsJobsError(HttpStatusCode.BadRequest, "Skills must be a list of skill names")
    }
    return element.map { item ->
        item.jsonPrimitive.contentOrNull
            ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Skills must be a list of skill names")
    }
}

/** Asal terminal guard — terminal job ko update se wapas nahi jagaya jata. */
internal fun CronJob.isTerminalNative(): Boolean =
    state == CronJob.STATE_COMPLETED ||
        (state == CronJob.STATE_ERROR && scheduleKind != "cron" && scheduleKind != "interval")

// ---------------------------------------------------------------------------
// Skills logic
// ---------------------------------------------------------------------------

/** GET /v1/skills — asal `_handle_skills`. */
internal suspend fun listSkills(manager: SkillManager?): SkillsJobsResult {
    val skillManager = skillManagerOr501(manager)
    return try {
        val sorted = skillManager.loadIndex().skills
            .sortedWith(compareBy({ it.category }, { it.name }))
        val data = buildJsonObject {
            put("object", "list")
            putJsonArray("data") {
                for (skill in sorted) {
                    add(buildJsonObject {
                        put("name", skill.name)
                        put("description", skill.description)
                        put("category", skill.category)
                    })
                }
            }
        }
        SkillsJobsResult(HttpStatusCode.OK, data)
    } catch (e: Exception) {
        SkillsJobsResult(
            HttpStatusCode.InternalServerError,
            buildJsonObject {
                putJsonObject("error") {
                    put("message", "Failed to enumerate skills")
                    put("type", "server_error")
                }
            }
        )
    }
}

// ---------------------------------------------------------------------------
// Jobs logic
// ---------------------------------------------------------------------------

/** GET /api/jobs — asal `_handle_list_jobs`. */
internal suspend fun listCronJobs(store: CronStore?, includeDisabled: Boolean): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    return try {
        val jobs = cronStore.loadJobs()
            .filter { includeDisabled || it.enabled }
        // Suspend calls builder ke bahar — pehle saara data nikalo.
        val rows = jobs.map { job ->
            job to cronStore.listExecutions(job.id, limit = 1).firstOrNull()
        }
        val body = buildJsonObject {
            putJsonArray("jobs") {
                for ((job, latest) in rows) {
                    add(cronJobToJson(job, latest, includeLatestExecution = true))
                }
            }
        }
        SkillsJobsResult(HttpStatusCode.OK, body)
    } catch (e: SkillsJobsError) {
        throw e
    } catch (e: Exception) {
        throw SkillsJobsError(HttpStatusCode.InternalServerError, "Failed to list cron jobs")
    }
}

/** POST /api/jobs — asal `_handle_create_job`. */
internal suspend fun createCronJob(store: CronStore?, body: JsonObject): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    val name = body.stringOrNull("name")?.trim()
        ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Name is required")
    if (name.isEmpty()) {
        throw SkillsJobsError(HttpStatusCode.BadRequest, "Name is required")
    }
    if (name.length > MAX_CRON_JOB_NAME_LENGTH) {
        throw SkillsJobsError(
            HttpStatusCode.BadRequest,
            "Name must be ≤ $MAX_CRON_JOB_NAME_LENGTH characters"
        )
    }
    val schedule = body.stringOrNull("schedule")?.trim()
        ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Schedule is required")
    if (schedule.isEmpty()) {
        throw SkillsJobsError(HttpStatusCode.BadRequest, "Schedule is required")
    }
    val prompt = body.stringOrNull("prompt") ?: ""
    validateCronPromptOr400(prompt)
    val skills = body.stringListOrNull("skills") ?: emptyList()
    val repeatElement = body["repeat"]
    val repeat: Int? = when {
        repeatElement == null || repeatElement is JsonNull -> null
        repeatElement.jsonPrimitive.intOrNull == null ->
            throw SkillsJobsError(HttpStatusCode.BadRequest, "Repeat must be a positive integer")
        repeatElement.jsonPrimitive.intOrNull!! < 1 ->
            throw SkillsJobsError(HttpStatusCode.BadRequest, "Repeat must be a positive integer")
        else -> repeatElement.jsonPrimitive.intOrNull
    }
    val deliver = body.stringOrNull("deliver")?.trim()?.takeIf { it.isNotEmpty() } ?: "local"
    val paused = body["paused"]?.jsonPrimitive?.booleanOrNull ?: false
    val pausedReason = body.stringOrNull("paused_reason")
    val job = try {
        cronStore.createJob(
            prompt = prompt,
            scheduleText = schedule,
            name = name,
            repeatTimes = repeat,
            deliver = deliver,
            skills = skills,
            paused = paused,
            pausedReason = pausedReason
        )
    } catch (e: IllegalArgumentException) {
        throw SkillsJobsError(HttpStatusCode.BadRequest, e.message ?: "Invalid job")
    } catch (e: Exception) {
        throw SkillsJobsError(HttpStatusCode.InternalServerError, "Failed to create cron job")
    }
    // Asal REST origin dict (`platform: api_server`) — native record
    // me sirf String jagah hai; jaankari na khoye, yahi likha jata hai.
    runCatching {
        cronStore.updateJob(job.id) { it.copy(origin = "api_server") }
    }
    val stored = cronStore.getJob(job.id) ?: job
    return SkillsJobsResult(
        HttpStatusCode.OK,
        buildJsonObject { put("job", cronJobToJson(stored)) }
    )
}

/** GET /api/jobs/{job_id} — asal `_handle_get_job`. */
internal suspend fun getCronJob(store: CronStore?, jobId: String): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    validCronJobIdOr400(jobId)
    val job = cronStore.getJob(jobId)
        ?: throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    return SkillsJobsResult(
        HttpStatusCode.OK,
        buildJsonObject { put("job", cronJobToJson(job)) }
    )
}

/** PATCH /api/jobs/{job_id} — asal `_handle_update_job`. */
internal suspend fun patchCronJob(
    store: CronStore?,
    jobId: String,
    body: JsonObject
): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    validCronJobIdOr400(jobId)
    val existing = cronStore.getJob(jobId)
        ?: throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    val sanitized = body.keys.filter { it in CRON_UPDATE_ALLOWED_FIELDS }.toSet()
    if (sanitized.isEmpty()) {
        throw SkillsJobsError(HttpStatusCode.BadRequest, "No valid fields to update")
    }
    // Pehle saari jaanch — ek bhi galat ho toh kuch nahi badalta
    // (asal ek hi `_with_job` me karta hai).
    val newName: String? = if ("name" in sanitized) {
        val value = body.stringOrNull("name")
            ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Name must be a string")
        if (value.length > MAX_CRON_JOB_NAME_LENGTH) {
            throw SkillsJobsError(
                HttpStatusCode.BadRequest,
                "Name must be ≤ $MAX_CRON_JOB_NAME_LENGTH characters"
            )
        }
        value
    } else null
    val newPrompt: String? = if ("prompt" in sanitized) {
        val value = body.stringOrNull("prompt")
            ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Prompt must be a string")
        validateCronPromptOr400(value)
        value
    } else null
    val newScheduleText: String? = if ("schedule" in sanitized) {
        val value = body.stringOrNull("schedule")?.trim()
            ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Schedule must be a string")
        try {
            CronSchedule.parse(value)
        } catch (e: IllegalArgumentException) {
            throw SkillsJobsError(HttpStatusCode.BadRequest, e.message ?: "Invalid schedule")
        }
        value
    } else null
    val newDeliver: String? = if ("deliver" in sanitized) {
        body.stringOrNull("deliver")
            ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Deliver must be a string")
    } else null
    val newSkills: List<String>? = if ("skills" in sanitized || "skill" in sanitized) {
        body.stringListOrNull("skills")
            ?: body.stringOrNull("skill")?.let { listOf(it) }
            ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Skills must be a list of skill names")
    } else null
    val newRepeat: Int? = if ("repeat" in sanitized) {
        val element = body["repeat"]
        when {
            element == null || element is JsonNull -> null
            element.jsonPrimitive.intOrNull == null || element.jsonPrimitive.intOrNull!! < 1 ->
                throw SkillsJobsError(HttpStatusCode.BadRequest, "Repeat must be a positive integer")
            else -> element.jsonPrimitive.intOrNull
        }
    } else null
    // Repeat diya ho toh JsonNull = hamesha (asal normalize); na diya
    // ho toh repeat badla hi nahi — farak ke liye alag nishan.
    val repeatGiven = "repeat" in sanitized
    val newEnabled: Boolean? = if ("enabled" in sanitized) {
        body["enabled"]?.jsonPrimitive?.booleanOrNull
            ?: throw SkillsJobsError(HttpStatusCode.BadRequest, "Enabled must be a boolean")
    } else null
    if (existing.isTerminalNative() && newEnabled == true) {
        throw SkillsJobsError(
            HttpStatusCode.InternalServerError,
            "Cannot activate terminal cron job '${existing.name}' through update_job; " +
                "use cron resume --run-now or --at."
        )
    }
    var updated: CronJob? = existing
    if (newScheduleText != null) {
        updated = try {
            cronStore.updateSchedule(jobId, newScheduleText)
        } catch (e: IllegalArgumentException) {
            throw SkillsJobsError(HttpStatusCode.BadRequest, e.message ?: "Invalid schedule")
        }
        updated = updated?.let { job ->
            // Once schedule par repeat default 1 (asal re-derive) —
            // repeat saaf diya ho toh wahi chalta hai.
            if (job.scheduleKind == "once" && !repeatGiven) {
                cronStore.updateJob(jobId) { it.copy(repeatTimes = 1) } ?: job
            } else job
        }
    }
    updated = updated?.let { job ->
        cronStore.updateJob(jobId) { current ->
            var next = current
            if (newName != null) next = next.copy(name = newName)
            if (newPrompt != null) next = next.copy(prompt = newPrompt)
            if (newDeliver != null) next = next.copy(deliver = newDeliver)
            if (newSkills != null) {
                next = next.copy(skills = newSkills, skill = newSkills.firstOrNull())
            }
            if (repeatGiven) next = next.copy(repeatTimes = newRepeat)
            if (newEnabled != null) {
                next = if (!newEnabled) {
                    next.copy(
                        enabled = false,
                        state = CronJob.STATE_PAUSED,
                        pausedAt = System.currentTimeMillis(),
                        nextRunAt = null
                    )
                } else {
                    val now = System.currentTimeMillis()
                    // Resume jaisa — CronStore.resumeJob ka wahi hisaab:
                    // once ka runAt seedha (nextRunAfter once par hamesha
                    // null deta hai), baaki schedule se agla run.
                    val nextRun = if (next.state == CronJob.STATE_PAUSED) {
                        try {
                            when (val schedule = next.resolvedSchedule()) {
                                is CronSchedule.Once ->
                                    if (schedule.runAtMillis > now) schedule.runAtMillis else null
                                else -> schedule.nextRunAfter(now, next.lastRunAt, now)
                            }
                        } catch (e: Exception) {
                            null
                        }
                    } else next.nextRunAt
                    next.copy(
                        enabled = true,
                        state = if (next.state == CronJob.STATE_PAUSED) {
                            if (nextRun != null) CronJob.STATE_SCHEDULED else CronJob.STATE_COMPLETED
                        } else next.state,
                        pausedAt = null,
                        pausedReason = null,
                        nextRunAt = nextRun
                    )
                }
            }
            next
        }
    }
    val final = updated ?: throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    return SkillsJobsResult(
        HttpStatusCode.OK,
        buildJsonObject { put("job", cronJobToJson(final)) }
    )
}

/** DELETE /api/jobs/{job_id} — asal `_handle_delete_job`. */
internal suspend fun deleteCronJob(store: CronStore?, jobId: String): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    validCronJobIdOr400(jobId)
    if (!cronStore.deleteJob(jobId)) {
        throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    }
    return SkillsJobsResult(
        HttpStatusCode.OK,
        buildJsonObject { put("ok", true) }
    )
}

/** POST /api/jobs/{job_id}/pause — asal `_handle_pause_job`. */
internal suspend fun pauseCronJob(store: CronStore?, jobId: String): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    validCronJobIdOr400(jobId)
    val job = cronStore.pauseJob(jobId, "")
        ?: throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    return SkillsJobsResult(
        HttpStatusCode.OK,
        buildJsonObject { put("job", cronJobToJson(job)) }
    )
}

/** POST /api/jobs/{job_id}/resume — asal `_handle_resume_job`. */
internal suspend fun resumeCronJob(store: CronStore?, jobId: String): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    validCronJobIdOr400(jobId)
    val job = cronStore.resumeJob(jobId)
        ?: throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    return SkillsJobsResult(
        HttpStatusCode.OK,
        buildJsonObject { put("job", cronJobToJson(job)) }
    )
}

/**
 * POST /api/jobs/{job_id}/run — asal `_handle_run_job` / `trigger_job`:
 * agle tick ke liye tay karo (next_run_at = abhi), turant turn nahi.
 */
internal suspend fun runCronJob(
    store: CronStore?,
    jobId: String,
    body: JsonObject?
): SkillsJobsResult {
    val cronStore = cronStoreOr501(store)
    validCronJobIdOr400(jobId)
    val job = cronStore.getJob(jobId)
        ?: throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    val extraPrompt = body?.stringOrNull("prompt")
    if (extraPrompt != null) validateCronPromptOr400(extraPrompt)
    if (job.isTerminalNative()) {
        throw SkillsJobsError(
            HttpStatusCode.InternalServerError,
            "Cannot run: job '${job.name}' is ${job.state} (terminal). " +
                "Create a new occurrence with 'hermes cron resume ${job.name} " +
                "--run-now' or '--at <ISO-8601>'."
        )
    }
    val now = System.currentTimeMillis()
    val triggered = cronStore.updateJob(jobId) {
        it.copy(
            enabled = true,
            state = CronJob.STATE_SCHEDULED,
            pausedAt = null,
            pausedReason = null,
            nextRunAt = now
        )
    } ?: throw SkillsJobsError(HttpStatusCode.NotFound, "Job not found")
    return SkillsJobsResult(
        HttpStatusCode.OK,
        buildJsonObject { put("job", cronJobToJson(triggered)) }
    )
}

/**
 * Skills + jobs ka handler — SessionsHandler wali shaili (HermesApiServer
 * isey banata hai; SkillManager/CronStore na hon toh 501).
 */
class SkillsJobsHandler(
    private val skillManager: SkillManager?,
    private val cronStore: CronStore?
) {

    private suspend fun respondSafely(call: ApplicationCall, block: suspend () -> SkillsJobsResult) {
        try {
            val result = block()
            call.respond(result.status, result.body)
        } catch (e: SkillsJobsError) {
            call.respond(
                e.status,
                ErrorResponse(ErrorBody(e.message ?: "invalid request", "invalid_request_error"))
            )
        }
    }

    private suspend fun readBody(call: ApplicationCall): JsonObject {
        val text = call.receiveText()
        val parsed = runCatching { skillsJobsJson.parseToJsonElement(text) }.getOrNull()
        if (parsed == null) {
            throw SkillsJobsError(HttpStatusCode.BadRequest, "Invalid JSON in request body")
        }
        if (parsed !is JsonObject) {
            throw SkillsJobsError(HttpStatusCode.BadRequest, "Request body must be a JSON object")
        }
        return parsed
    }

    /** GET /v1/skills */
    suspend fun handleListSkills(call: ApplicationCall) = respondSafely(call) {
        listSkills(skillManager)
    }

    /** GET /api/jobs */
    suspend fun handleListJobs(call: ApplicationCall) = respondSafely(call) {
        val includeDisabled = call.request.queryParameters["include_disabled"]
            ?.lowercase() in setOf("true", "1")
        listCronJobs(cronStore, includeDisabled)
    }

    /** POST /api/jobs */
    suspend fun handleCreateJob(call: ApplicationCall) = respondSafely(call) {
        createCronJob(cronStore, readBody(call))
    }

    /** GET /api/jobs/{job_id} */
    suspend fun handleGetJob(call: ApplicationCall) = respondSafely(call) {
        getCronJob(cronStore, call.parameters["job_id"].orEmpty())
    }

    /** PATCH /api/jobs/{job_id} */
    suspend fun handlePatchJob(call: ApplicationCall) = respondSafely(call) {
        patchCronJob(cronStore, call.parameters["job_id"].orEmpty(), readBody(call))
    }

    /** DELETE /api/jobs/{job_id} */
    suspend fun handleDeleteJob(call: ApplicationCall) = respondSafely(call) {
        deleteCronJob(cronStore, call.parameters["job_id"].orEmpty())
    }

    /** POST /api/jobs/{job_id}/pause */
    suspend fun handlePauseJob(call: ApplicationCall) = respondSafely(call) {
        pauseCronJob(cronStore, call.parameters["job_id"].orEmpty())
    }

    /** POST /api/jobs/{job_id}/resume */
    suspend fun handleResumeJob(call: ApplicationCall) = respondSafely(call) {
        resumeCronJob(cronStore, call.parameters["job_id"].orEmpty())
    }

    /** POST /api/jobs/{job_id}/run */
    suspend fun handleRunJob(call: ApplicationCall) = respondSafely(call) {
        val body = runCatching { readBody(call) }.getOrNull()
        runCronJob(cronStore, call.parameters["job_id"].orEmpty(), body)
    }
}
