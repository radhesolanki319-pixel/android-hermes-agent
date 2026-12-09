package chronosTest

import com.hermes.agent.cron.ChronosConfig
import com.hermes.agent.cron.ChronosCronScheduler
import com.hermes.agent.cron.ChronosFireVerify
import com.hermes.agent.cron.ChronosJobStore
import com.hermes.agent.cron.CronJob
import com.hermes.agent.cron.NasCronClient
import com.hermes.agent.cron.NasCronClientError
import com.hermes.agent.cron.NasCronHttp
import com.hermes.agent.cron.NasHttpResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.time.Instant

const val PORTAL = "https://portal.example.com"
const val CALLBACK = "https://agent.example.com/api/cron/fire"

fun toJson(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Number -> {
        if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()
    }
    is String -> "\"" + jsonEscape(v) + "\""
    is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
        .joinToString(",") { (k, vv) -> "\"${jsonEscape(k.toString())}\":${toJson(vv)}" } + "}"
    is List<*> -> "[" + v.joinToString(",") { toJson(it) } + "]"
    else -> "\"" + jsonEscape(v.toString()) + "\""
}

fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '' -> sb.append("\\f")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

fun case(tag: String, value: Any?) {
    println("CASE|$tag|${toJson(value)}")
}

fun ktCheck(name: String, ok: Boolean) {
    println("kt_$name|${if (ok) "PASS" else "FAIL"}")
}

fun JsonElement.toAny(): Any? = when (this) {
    is JsonObject -> entries.associate { (k, v) -> k to v.toAny() }
    is JsonArray -> map { it.toAny() }
    is JsonPrimitive -> if (isString) content else content.toLongOrNull()
        ?: content.toDoubleOrNull() ?: content.toBooleanStrictOrNull() ?: content
    else -> null
}

/** Scripted fake HTTP — oracle.py ke fake `requests` jaisa. */
class FakeHttp(script: List<Any>) : NasCronHttp {
    private val queue = ArrayDeque(script)
    val calls = mutableListOf<Map<String, Any?>>()

    override fun request(method: String, url: String, headers: Map<String, String>, body: String?): NasHttpResponse {
        val parsedBody = body?.let { Json.parseToJsonElement(it).toAny() }
        calls.add(
            mapOf(
                "method" to method, "url" to url, "headers" to headers,
                "json" to parsedBody,
                // Python `requests` ko list par params={} milta hai, POST par kuch nahi.
                "params" to if (method == "GET") emptyMap<String, Any?>() else null,
            )
        )
        val next = queue.removeFirst()
        if (next is Exception) throw next
        val (status, text) = next as Pair<Int, String>
        return NasHttpResponse(status, text)
    }
}

fun ok(status: Int, text: String): Pair<Int, String> = status to text
fun raise(msg: String): RuntimeException = RuntimeException(msg)

class FakeStore(var jobs: MutableMap<String, CronJob>) : ChronosJobStore {
    var recoverCalls = 0
    override suspend fun loadJobs(): List<CronJob> = jobs.values.toList()
    override suspend fun getJob(jobId: String): CronJob? = jobs[jobId]
    override suspend fun recoverInterruptedExecutions(nowMillis: Long): Int {
        recoverCalls++
        return 2
    }
}

fun job(id: String, enabled: Boolean, nextRunAt: String?, state: String): CronJob =
    CronJob(
        id = id, name = id, prompt = "do $id", scheduleText = "daily",
        scheduleKind = "cron", scheduleValue = "0 0 * * *",
        scheduleDisplay = "daily", createdAt = 1L,
        enabled = enabled, state = state,
        nextRunAt = nextRunAt?.let { Instant.parse(it).toEpochMilli() },
    )

fun freshJobs(): MutableMap<String, CronJob> = mutableMapOf(
    "job1" to job("job1", true, "2026-12-10T01:00:00Z", CronJob.STATE_SCHEDULED),
    "job2" to job("job2", true, "2026-12-10T02:00:00Z", CronJob.STATE_PAUSED),
    "job3" to job("job3", true, null, CronJob.STATE_SCHEDULED),
    "job4" to job("job4", false, "2026-12-10T03:00:00Z", CronJob.STATE_SCHEDULED),
)

fun main(args: Array<String>) = runBlocking {
    // ══ A. NasCronClient ══
    fun clientCase(cid: String, script: List<Any>, portal: String = PORTAL, fn: (NasCronClient) -> Any?) {
        val http = FakeHttp(script)
        val client = NasCronClient(portal, http) { "tok-123" }
        try {
            val result = fn(client)
            case("client:$cid", mapOf("ok" to true, "result" to result, "calls" to http.calls))
        } catch (e: NasCronClientError) {
            case(
                "client:$cid",
                mapOf(
                    "ok" to false,
                    "error" to mapOf(
                        "message" to (e.message ?: ""), "status" to e.status,
                        "error_code" to e.errorCode, "identity_rejected" to e.identityRejected,
                    ),
                    "calls" to http.calls,
                ),
            )
        } catch (e: Exception) {
            case("client:$cid", mapOf("ok" to false, "error" to mapOf("message" to "EXC ${e::class.simpleName}: $e"), "calls" to http.calls))
        }
    }

    clientCase("provision-ok", listOf(ok(200, """{"schedule_id": "sch-1"}"""))) { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:2026-12-10T01:00:00Z")
    }
    clientCase("provision-403-invalid-client", listOf(ok(403, """{"error": "invalid_client"}"""))) { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:x")
    }
    clientCase("provision-500", listOf(ok(500, """{"error": "server_busy"}"""))) { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:x")
    }
    clientCase("provision-500-text", listOf(ok(500, "oops"))) { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:x")
    }
    clientCase("provision-transport", listOf(raise("boom"))) { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:x")
    }
    clientCase("cancel-ok", listOf(ok(200, "{}"))) { c -> c.cancel("job1") }
    clientCase(
        "list-ok",
        listOf(ok(200, """{"armed": [{"job_id": "a", "fire_at": "2026-12-10T01:00:00Z", "schedule_id": "s1"}, {"fire_at": "2026-12-10T02:00:00Z"}, {"job_id": "b"}]}""")),
    ) { c -> c.listArmed() }
    clientCase("list-nondict", listOf(ok(200, "[1, 2]"))) { c -> c.listArmed() }
    clientCase("provision-empty-200", listOf(ok(200, ""))) { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:x")
    }
    clientCase("provision-badjson-200", listOf(ok(200, "{bad"))) { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:x")
    }
    clientCase("trailing-slash", listOf(ok(200, "{}")), portal = "$PORTAL/") { c ->
        c.provision("job1", "2026-12-10T01:00:00Z", CALLBACK, "job1:x")
    }

    // ══ B. Scheduler ══
    fun makeScheduler(
        store: FakeStore,
        http: FakeHttp,
        runJobCalls: MutableList<Map<String, Any?>>,
        spawnCalls: MutableList<String>,
        hasToken: Boolean = true,
        callback: String = CALLBACK,
        portal: String = PORTAL,
    ): ChronosCronScheduler {
        val client = NasCronClient(portal, http) { "tok-123" }
        return ChronosCronScheduler(
            config = ChronosConfig(portal, callback),
            store = store,
            clientFactory = { client },
            hasNousToken = { hasToken },
            runClaimedJob = { claimed ->
                runJobCalls.add(
                    mapOf(
                        "id" to claimed.id, "enabled" to claimed.enabled,
                        "next_run_at" to claimed.nextRunAt?.let { ChronosCronScheduler.iso8601(it) },
                        "state" to claimed.state,
                    )
                )
                true
            },
            onIdentityRejected = { spawnCalls.add("cron-scheduler-chronos-fallback") },
            log = {},
        )
    }

    suspend fun schedCase(
        sid: String,
        script: List<Any>,
        jobs: MutableMap<String, CronJob>,
        hasToken: Boolean = true,
        callback: String = CALLBACK,
        fn: suspend (ChronosCronScheduler) -> Any?,
    ) {
        val http = FakeHttp(script)
        val store = FakeStore(jobs)
        val runJobCalls = mutableListOf<Map<String, Any?>>()
        val spawnCalls = mutableListOf<String>()
        val sched = makeScheduler(store, http, runJobCalls, spawnCalls, hasToken, callback)
        try {
            val out = fn(sched)
            case(
                "sched:$sid",
                mapOf(
                    "ok" to true, "out" to out, "calls" to http.calls,
                    "armed" to schedArmed(sched),
                    "identity_rejected" to sched.identityRejected,
                    "run_one_job" to runJobCalls,
                    "recover_calls" to store.recoverCalls,
                    "spawn_calls" to spawnCalls,
                ),
            )
        } catch (e: Exception) {
            case(
                "sched:$sid",
                mapOf(
                    "ok" to false, "error" to "${e::class.simpleName}: $e",
                    "calls" to http.calls,
                    "armed" to schedArmed(sched),
                    "identity_rejected" to sched.identityRejected,
                ),
            )
        }
    }

    schedCase("is-available-true", emptyList(), freshJobs()) { it.isAvailable() }
    schedCase("is-available-no-token", emptyList(), freshJobs(), hasToken = false) { it.isAvailable() }
    schedCase("is-available-no-callback", emptyList(), freshJobs(), callback = "") { it.isAvailable() }

    schedCase(
        "start-arms-job1",
        listOf(ok(200, """{"armed": []}"""), ok(200, "{}")),
        freshJobs(),
    ) { it.start(); null }
    schedCase(
        "reconcile-warm-noop",
        listOf(ok(200, """{"armed": []}"""), ok(200, "{}")),
        freshJobs(),
    ) { it.start(); it.reconcile(); null }
    schedCase(
        "register-job5",
        listOf(ok(200, "{}")),
        freshJobs(),
    ) { it.registerJob(job("job5", true, "2026-12-10T04:00:00Z", CronJob.STATE_SCHEDULED)); null }

    // Cold orphan: thanda scheduler, seedha reconcile().
    run {
        val http = FakeHttp(
            listOf(
                ok(200, """{"armed": [{"job_id": "job1", "fire_at": "2026-12-10T01:00:00Z"}, {"job_id": "jobX", "fire_at": "2026-12-10T09:00:00Z"}]}"""),
                ok(200, "{}"),
            )
        )
        val store = FakeStore(freshJobs())
        val runJobCalls = mutableListOf<Map<String, Any?>>()
        val spawnCalls = mutableListOf<String>()
        val sched = makeScheduler(store, http, runJobCalls, spawnCalls)
        sched.reconcile()
        case(
            "sched:reconcile-cold-orphan",
            mapOf(
                "ok" to true, "out" to null, "calls" to http.calls,
                "armed" to schedArmed(sched),
                "identity_rejected" to sched.identityRejected,
                "run_one_job" to runJobCalls, "recover_calls" to store.recoverCalls,
                "spawn_calls" to spawnCalls,
            ),
        )
    }

    // Identity rejection + uske baad noop + fallback spawn (public flow se).
    run {
        val http = FakeHttp(listOf(ok(403, """{"error": "invalid_client"}""")))
        val store = FakeStore(freshJobs())
        val runJobCalls = mutableListOf<Map<String, Any?>>()
        val spawnCalls = mutableListOf<String>()
        val sched = makeScheduler(store, http, runJobCalls, spawnCalls)
        var err: String? = null
        try {
            sched.registerJob(job("job6", true, "2026-12-10T06:00:00Z", CronJob.STATE_SCHEDULED))
        } catch (e: Exception) {
            err = "${e::class.simpleName}: $e"
        }
        case(
            "sched:identity-rejected",
            mapOf(
                "ok" to true, "out" to err, "calls" to http.calls,
                "armed" to schedArmed(sched),
                "identity_rejected" to sched.identityRejected,
                "run_one_job" to runJobCalls, "recover_calls" to store.recoverCalls,
                "spawn_calls" to spawnCalls,
            ),
        )
        val nBefore = http.calls.size
        sched.registerJob(job("job7", true, "2026-12-10T07:00:00Z", CronJob.STATE_SCHEDULED))
        case(
            "sched:after-reject-noop",
            mapOf(
                "ok" to true, "out" to null, "calls" to http.calls.drop(nBefore),
                "armed" to schedArmed(sched),
                "identity_rejected" to sched.identityRejected,
                "run_one_job" to runJobCalls, "recover_calls" to store.recoverCalls,
                "spawn_calls" to spawnCalls,
            ),
        )
    }
    run {
        val http = FakeHttp(
            listOf(ok(200, """{"armed": []}"""), ok(403, """{"error": "invalid_client"}"""))
        )
        val store = FakeStore(mutableMapOf())
        val runJobCalls = mutableListOf<Map<String, Any?>>()
        val spawnCalls = mutableListOf<String>()
        val sched = makeScheduler(store, http, runJobCalls, spawnCalls)
        sched.start()
        sched.registerJob(job("job6", true, "2026-12-10T06:00:00Z", CronJob.STATE_SCHEDULED))
        case(
            "sched:reject-fallback-spawn",
            mapOf(
                "ok" to true, "out" to null, "calls" to http.calls,
                "armed" to schedArmed(sched),
                "identity_rejected" to sched.identityRejected,
                "run_one_job" to runJobCalls, "recover_calls" to store.recoverCalls,
                "spawn_calls" to spawnCalls,
            ),
        )
    }

    // fire_claimed → run + re-arm.
    run {
        val http = FakeHttp(listOf(ok(200, "{}")))
        val jobs = freshJobs()
        jobs["job1"] = job("job1", true, "2026-12-10T05:00:00Z", CronJob.STATE_SCHEDULED)
        val store = FakeStore(jobs)
        val runJobCalls = mutableListOf<Map<String, Any?>>()
        val spawnCalls = mutableListOf<String>()
        val sched = makeScheduler(store, http, runJobCalls, spawnCalls)
        val ran = sched.fireClaimed(jobs["job1"]!!)
        case(
            "sched:fire-claimed-rearm",
            mapOf(
                "ok" to true, "out" to ran, "calls" to http.calls,
                "armed" to schedArmed(sched),
                "identity_rejected" to sched.identityRejected,
                "run_one_job" to runJobCalls, "recover_calls" to store.recoverCalls,
                "spawn_calls" to spawnCalls,
            ),
        )
    }

    // ══ C. Verify (tokens.json — oracle.py ne likha) ══
    val tokensFile = File(if (args.isNotEmpty()) args[0] else "tokens.json")
    if (tokensFile.exists()) {
        val parsed = Json.parseToJsonElement(tokensFile.readText()) as JsonObject
        for ((cid, element) in parsed.entries) {
            @Suppress("UNCHECKED_CAST")
            val t = (element as JsonObject).toAny() as Map<String, Any?>
            val jwksJson = t["jwks_json"] as? String ?: ""
            val fetcher = ChronosFireVerify.JwksFetcher { jwksJson }
            val claims = ChronosFireVerify.verifyNasFireToken(
                token = t["token"] as? String ?: "",
                expectedAudience = t["audience"] as? String ?: "",
                jwksOrKey = t["jwks_or_key"] as? String,
                issuer = t["issuer"] as? String,
                leewaySeconds = (t["leeway"] as? Number)?.toLong() ?: 30L,
                nowSeconds = (t["now"] as? Number)?.toLong() ?: 0L,
                jwksFetcher = fetcher,
                log = {},
            )
            case("verify:$cid", mapOf("ok" to (claims != null), "claims" to claims))
        }
    }

    // ── Kotlin-only checks ──
    ktCheck("iso8601_roundtrip", ChronosCronScheduler.iso8601(1796864400000L) == "2026-12-10T01:00:00Z")
    ktCheck("error_identity_flag", NasCronClientError("x", 403, "invalid_client").identityRejected)
    ktCheck("error_other_403", !NasCronClientError("x", 403, "other").identityRejected)
    ktCheck("error_500_not_identity", !NasCronClientError("x", 500, "invalid_client").identityRejected)
    ktCheck("verify_empty_token_null", ChronosFireVerify.verifyNasFireToken("", "aud", "key") == null)
    ktCheck("verify_no_key_null", ChronosFireTokenNoKey())
}

private fun ChronosFireTokenNoKey(): Boolean {
    // RS256 token bina key ke refuse hona chahiye (unsigned fallback kabhi nahi).
    val header = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9"
    val payload = "eyJhdWQiOiJoZXJtZXMtY3JvbiIsImV4cCI6OTk5OTk5OTk5OSwicHVycG9zZSI6ImNyb25fZmlyZSJ9"
    val token = "$header.$payload.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    return ChronosFireVerify.verifyNasFireToken(token, "hermes-cron", null) == null
}

/** Scheduler ki armed map — test harness ke liye reflection se (sirf test). */
private fun schedArmed(sched: ChronosCronScheduler): Map<String, String> {
    val field = ChronosCronScheduler::class.java.getDeclaredField("armed")
    field.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    return (field.get(sched) as MutableMap<String, String>).toMap()
}
