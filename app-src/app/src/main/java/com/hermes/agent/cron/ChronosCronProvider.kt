package com.hermes.agent.cron

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.util.concurrent.TimeUnit

/** JsonPrimitive ka string content, ya null (agar string nahi hai). */
internal val JsonPrimitive.stringOrNull: String?
    get() = if (isString) content else null

/**
 * Chronos — NAS-mediated managed cron provider (scale-to-zero).
 *
 * Asal: `plugins/cron_providers/chronos/` (`__init__.py` + `_nas_client.py`).
 * 60s ticker ki jagah NAS se kehta hai: har job ke agle fire time par ek
 * external one-shot arm karo; NAS `/api/cron/fire` par callback karta hai
 * (token jaanch `ChronosFireVerify` me) aur job chalne ke baad dobara arm
 * hota hai. `start()` kabhi block nahi karta, na periodic wake lagata hai.
 * Sirf tab zinda hota hai jab `cron.provider: chronos` ho.
 *
 * Android roop:
 * - NAS se baat OkHttp se (Python `requests` ki jagah).
 * - Job store = app ka [CronStore] ([ChronosJobStore] seam se — test me
 *   fake store chal sakta hai). `next_run_at` ISO string ki jagah
 *   [CronJob.nextRunAt] epoch millis hai; NAS ko ISO 8601 UTC bheja jata hai.
 * - `recover_interrupted` = [CronStore.recoverInterruptedExecutions] (asal
 *   `cron.executions.recover_interrupted_executions` ka app wala roop).
 * - Identity rejection (403 invalid_client) par built-in ticker ko wapas
 *   dene ke liye [onIdentityRejected] callback hai — asal code usi waqt
 *   `InProcessCronScheduler` thread start karta hai; Android par woh kaam
 *   [CronScheduler.ensureScheduled] ka hai, isliye yaha sirf callback
 *   chalta hai (wiring HermesApp ke paas baaki hai).
 * - `fire_due` / `claim_fire` override NAHI hai (asal jaisa) — isliye
 *   provider split-fire contract ko support karta hai; claim + run ka
 *   base hissa app ke [CronRunner]/[CronScheduler] ke paas hai, aur
 *   [fireClaimed] sirf run + re-arm karta hai.
 * - Koi API key / token yaha store nahi hota — Nous token caller deta hai
 *   ([NasCronClient.tokenProvider]); `isAvailable` sirf config + token ki
 *   maujoodgi dekhta hai, network kabhi nahi chhoota.
 */

/** NAS agent-cron call fail (asal `NasCronClientError`). */
class NasCronClientError(
    message: String,
    val status: Int? = null,
    val errorCode: String = "",
) : RuntimeException(message) {
    /** NAS ne bearer ko provisioned agent mana hi nahi — kabhi transient nahi. */
    val identityRejected: Boolean get() = status == 403 && errorCode == "invalid_client"
}

data class NasHttpResponse(val status: Int, val body: String)

/** HTTP seam — asal `requests.request` ki jagah (test me fake chalta hai). */
interface NasCronHttp {
    @Throws(Exception::class)
    fun request(method: String, url: String, headers: Map<String, String>, body: String?): NasHttpResponse
}

/** OkHttp wala [NasCronHttp] (timeout asal default 15s). */
class OkHttpNasCronHttp(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build(),
) : NasCronHttp {
    override fun request(method: String, url: String, headers: Map<String, String>, body: String?): NasHttpResponse {
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = body?.toRequestBody(mediaType)
        val req = Request.Builder().url(url).method(method, requestBody).apply {
            headers.forEach { (k, v) -> addHeader(k, v) }
        }.build()
        client.newCall(req).execute().use { resp ->
            return NasHttpResponse(resp.code, resp.body?.string() ?: "")
        }
    }
}

/** NAS `agent-cron` endpoints ka thin client (asal `_nas_client.NasCronClient`). */
class NasCronClient(
    portalUrl: String,
    private val http: NasCronHttp,
    private val tokenProvider: () -> String?,
) {
    val portalUrl: String = portalUrl.trimEnd('/')

    private val json = Json { ignoreUnknownKeys = true }

    private fun headers(): Map<String, String> {
        val token = tokenProvider()
            ?: throw IllegalStateException("no Nous access token")
        return mapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json",
        )
    }

    private fun request(method: String, path: String, jsonBody: String?): Map<String, Any?> {
        val resp = try {
            http.request(method, "$portalUrl$path", headers(), jsonBody)
        } catch (e: Exception) {
            throw NasCronClientError("$method $path failed: ${e.message ?: e}")
        }
        if (resp.status / 100 != 2) {
            var errorCode = ""
            try {
                val parsed = json.parseToJsonElement(resp.body) as? JsonObject
                errorCode = (parsed?.get("error") as? JsonPrimitive)?.stringOrNull ?: ""
            } catch (_: Exception) {
            }
            throw NasCronClientError(
                "$method $path returned ${resp.status}: ${resp.body.take(200)}",
                status = resp.status,
                errorCode = errorCode,
            )
        }
        if (resp.body.isEmpty()) return emptyMap()
        return try {
            val parsed = json.parseToJsonElement(resp.body)
            if (parsed is JsonObject) parsed.toMap() else emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun JsonObject.toMap(): Map<String, Any?> =
        entries.associate { (k, v) -> k to v.toAny() }

    private fun JsonElement.toAny(): Any? = when (this) {
        is JsonObject -> toMap()
        is JsonArray -> map { it.toAny() }
        is JsonPrimitive -> if (isString) content else content.toLongOrNull()
            ?: content.toDoubleOrNull() ?: content.toBooleanStrictOrNull() ?: content
        else -> null
    }

    /** Ek one-shot arm karo (`dedup_key` se dobara arm NAS par no-op hai). */
    fun provision(jobId: String, fireAt: String, agentCallbackUrl: String, dedupKey: String): Map<String, Any?> {
        val body = buildJsonObject {
            put("job_id", jobId)
            put("fire_at", fireAt)
            put("agent_callback_url", agentCallbackUrl)
            put("dedup_key", dedupKey)
        }.toString()
        return request("POST", PROVISION_PATH, body)
    }

    /** Kisi job ka armed one-shot cancel karo. */
    fun cancel(jobId: String): Map<String, Any?> {
        val body = buildJsonObject { put("job_id", jobId) }.toString()
        return request("POST", CANCEL_PATH, body)
    }

    /** Armed one-shots (`{job_id, fire_at, schedule_id}`); ajeeb shape par []. */
    fun listArmed(): List<Map<String, Any?>> {
        val data = request("GET", LIST_PATH, null)
        val items = data["armed"]
        return if (items is List<*>) items.filterIsInstance<Map<String, Any?>>() else emptyList()
    }

    companion object {
        const val PROVISION_PATH = "/api/agent-cron/provision"
        const val CANCEL_PATH = "/api/agent-cron/cancel"
        const val LIST_PATH = "/api/agent-cron/list"
    }
}

data class ChronosConfig(
    /** NAS portal URL (`cron.chronos.portal_url`). */
    val portalUrl: String,
    /** NAS jaha fire kare — publicly reachable callback URL (`cron.chronos.callback_url`). */
    val callbackUrl: String,
)

/** Job store seam — asal `cron.jobs.load_jobs` / `get_job` + executions recovery. */
interface ChronosJobStore {
    suspend fun loadJobs(): List<CronJob>
    suspend fun getJob(jobId: String): CronJob?
    suspend fun recoverInterruptedExecutions(nowMillis: Long): Int
}

/** Chronos cron provider (asal `plugins/cron_providers/chronos.ChronosCronScheduler`). */
class ChronosCronScheduler(
    private val config: ChronosConfig,
    private val store: ChronosJobStore,
    private val clientFactory: () -> NasCronClient,
    private val hasNousToken: () -> Boolean,
    /** Claimed job ko asal me chalao (CronRunner ka kaam); true = chala. */
    private val runClaimedJob: (CronJob) -> Boolean = { false },
    /** Identity reject hone par built-in ticker ko wapas dene ka callback. */
    private val onIdentityRejected: (() -> Unit)? = null,
    private val log: (String) -> Unit = {},
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    val name: String = "chronos"

    /** Job_id -> fire_at cache; thanda process seedha dobara arm karta hai (idempotent). */
    private val armed = mutableMapOf<String, String>()
    private val armedLock = Any()

    private var client: NasCronClient? = null

    /**
     * 403 invalid_client milne ke baad set hota hai: Nous token is instance
     * ki provisioned identity nahi hai, isliye har arm waise hi fail hoga.
     * Set hote hi NAS ko chhod diya jata hai aur built-in ticker fires
     * sambhalta hai (#97494).
     */
    @Volatile
    var identityRejected: Boolean = false
        private set

    private var started: Boolean = false

    /**
     * Sirf config ki maujoodgi — KOI network nahi: portal URL, publicly
     * reachable callback URL aur Nous login; na ho toh built-in ticker.
     */
    fun isAvailable(): Boolean {
        if (config.portalUrl.isEmpty() || config.callbackUrl.isEmpty()) return false
        return try {
            hasNousToken()
        } catch (_: Exception) {
            false
        }
    }

    private fun getClient(): NasCronClient {
        val existing = client
        if (existing != null) return existing
        val created = clientFactory()
        client = created
        return created
    }

    /** Arm all enabled jobs, phir RETURN — koi loop nahi, koi periodic wake nahi. */
    suspend fun start() {
        started = true
        // Nayi lifecycle nahi jaan sakti ki ruka hua process kya kar gaya:
        // unknown classify karo, kabhi requeue nahi.
        recoverInterrupted()
        reconcileLogged("start()")
    }

    fun stop() {
        // Stop ka asal signal stop_event hai; yaha kuch karna nahi hai.
    }

    /** Store badalne ke baad — identity reject ho toh NAS ko chhedo hi nahi. */
    suspend fun onJobsChanged() {
        if (!identityRejected) reconcileLogged("on_jobs_changed")
    }

    /** Naye job ka pehla one-shot arm karo; fail par caller ko batao. */
    suspend fun registerJob(job: CronJob) {
        try {
            armOneShot(job)
        } catch (e: NasCronClientError) {
            if (!e.identityRejected) throw e
            noteIdentityRejected() // job stored hai; ticker use chalayega
        }
    }

    private suspend fun armOneShot(job: CronJob) {
        if (identityRejected) return // built-in ticker is process ke fires ka malik hai
        val fireAt = job.nextRunAt?.let { iso8601(it) } ?: return
        getClient().provision(
            jobId = job.id,
            fireAt = fireAt,
            agentCallbackUrl = config.callbackUrl,
            dedupKey = "${job.id}:$fireAt",
        )
        synchronized(armedLock) { armed[job.id] = fireAt }
    }

    private fun noteIdentityRejected() {
        synchronized(armedLock) {
            if (identityRejected) return
            identityRejected = true
        }
        log(
            "Chronos: NAS rejected this agent's Nous credential for agent-cron " +
                "(403 invalid_client). The Nous token in auth.json is not this " +
                "instance's provisioned identity (an agent:* client or the hosted " +
                "bootstrap session), so no job can be armed. A normal `hermes auth` " +
                "re-login cannot fix this; the hosted credential has to be restored " +
                "from the Nous Portal. Falling back to the built-in cron ticker for " +
                "this process so scheduled jobs keep firing on time."
        )
        if (!started) return // start() kabhi chala hi nahi; yaha tick karne ko kuch nahi
        onIdentityRejected?.invoke()
    }

    private suspend fun armLogged(job: CronJob, what: String) {
        try {
            armOneShot(job)
        } catch (e: Exception) {
            if (e is NasCronClientError && e.identityRejected) {
                noteIdentityRejected()
                return
            }
            log("Chronos failed to $what: $e")
        }
    }

    private suspend fun cancel(jobId: String) {
        try {
            getClient().cancel(jobId = jobId)
        } finally {
            synchronized(armedLock) { armed.remove(jobId) }
        }
    }

    /** Armed one-shots (job_id -> fire_at): garam ho toh memory map, warna NAS. */
    private suspend fun listArmed(): Map<String, String> {
        synchronized(armedLock) {
            if (armed.isNotEmpty()) return armed.toMap()
        }
        return try {
            val observed = getClient().listArmed()
                .mapNotNull { item ->
                    val jobId = item["job_id"] as? String
                    if (jobId.isNullOrEmpty()) null
                    else jobId to ((item["fire_at"] as? String) ?: "")
                }.toMap()
            synchronized(armedLock) { armed.putAll(observed) }
            observed
        } catch (e: Exception) {
            log("Chronos _list_armed failed (will re-arm idempotently): $e")
            emptyMap()
        }
    }

    /** NAS one-shots ko jobs.json ki taraf converge karo: arm/katao. */
    suspend fun reconcile() {
        val desired: Map<String, String> = store.loadJobs()
            .filter { it.enabled && it.nextRunAt != null && it.state != CronJob.STATE_PAUSED }
            .associate { it.id to iso8601(it.nextRunAt!!) }
        val observed = listArmed()
        for ((jobId, fireAt) in desired) {
            if (observed[jobId] != fireAt) {
                val job = store.getJob(jobId)
                if (job != null) armLogged(job, "arm job $jobId")
            }
        }
        for (jobId in observed.keys - desired.keys) {
            try {
                cancel(jobId)
            } catch (e: Exception) {
                log("Chronos failed to cancel orphan $jobId: $e")
            }
        }
    }

    /**
     * Claimed job chalao, phir dobara arm karo (asal `fire_claimed` —
     * base wala run + re-arm; `fire_due` override jaan-bujh kar NAHI hai).
     */
    suspend fun fireClaimed(claimedJob: CronJob): Boolean {
        val ran = runClaimedJob(claimedJob)
        if (ran) {
            val job = store.getJob(claimedJob.id)
            if (job != null && job.enabled && job.nextRunAt != null) {
                armLogged(job, "re-arm job ${claimedJob.id} after fire")
            }
        }
        return ran
    }

    suspend fun recoverInterrupted(): Int =
        store.recoverInterruptedExecutions(nowMillis())

    private suspend fun reconcileLogged(what: String) {
        try {
            reconcile()
        } catch (e: Exception) {
            log("Chronos $what reconcile failed: $e")
        }
    }

    companion object {
        /** Epoch millis → ISO 8601 UTC (asal `next_run_at` string ka roop). */
        fun iso8601(epochMillis: Long): String = Instant.ofEpochMilli(epochMillis).toString()
    }
}
