package com.hermes.agent.gateway

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.hermes.agent.agent.ChatMessage
import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnResult
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.agent.TurnStreamEvent
import com.hermes.agent.tools.ApprovalGate
import com.hermes.agent.tools.ApprovalRequest

/**
 * `/v1/runs` — lambe agent runs (PARITY_LIST §8).
 *
 * Asal roop: `gateway/platforms/api_server_runs.py`
 * (`_handle_runs`, `_handle_get_run`, `_handle_run_events`,
 * `_handle_run_approval`, `_handle_steer_run`, `_handle_stop_run`,
 * `_execute_run`, `_RunStream`, `terminal_run_status`) +
 * `api_server_run_idempotency.py` (`RunIdempotencyStore`).
 *
 * Chhe endpoints — asal me sirf yehi chhe hain (koi list nahi):
 * - POST /v1/runs — run admit karo, 202 + `run_id` turant; turn
 *   background me chalta hai (Idempotency-Key par replay/conflict).
 * - GET /v1/runs/{id} — pollable run status (404 na mile toh).
 * - GET /v1/runs/{id}/events — SSE stream (replay + keepalive +
 *   `Last-Event-ID` / `?last_seq=`).
 * - POST /v1/runs/{id}/approval — pending approval resolve karo
 *   (once/session/always/deny).
 * - POST /v1/runs/{id}/steer — chal rahe turn me guidance daalo.
 * - POST /v1/runs/{id}/stop — chal raha turn roko (cooperative).
 *
 * Run status: queued → running → (waiting_for_approval) →
 * completed / failed / cancelled / interrupted. Terminal status
 * `terminalRunStatus` se banta hai (asal `terminal_run_status`).
 * Status + SSE stream TTL sweep se expire hote hain (asal 60s
 * background sweep ki jagah lazy sweep — har create/read par).
 *
 * Deviations (jaankaar, KDoc me darj):
 * - Hosted rooms / room grants nahi — multiplex/rooms alag §8
 *   hisse hain; native server ek hi profile + ek hi key chalata
 *   hai, isliye scope sirf Bearer token ka hash hai.
 * - Live Bot Chat owner execution nahi (`_execute_run_via_live_owner`)
 *   — native me koi Bot Chat nahi; har run yahi turn chalata hai.
 * - `run_internal_session_turn` (gateway.wake) is file me nahi —
 *   woh runs route ka hissa nahi, wake ka hai.
 * - `message.interim`, `reasoning.available`, `subagent.*` events
 *   nahi — native turn events (TextDelta/ToolCalls/TurnFinished)
 *   me woh nahi aate.
 * - `tool.completed` ka preview khaali aur error hamesha false —
 *   native turn events me tool natija nahi aata (sirf calls);
 *   duration asal me napi hui hai.
 * - Terminal `runtime` (served provider/model) nahi — native
 *   TurnResult me served pair nahi aata.
 * - Terminal `usage` me cache_read/write tokens 0 — native
 *   TurnResult me cache accounting nahi hai.
 * - Approval `command` bina redact ke jata hai — asal
 *   `_redact_approval_command` ka native roop abhi nahi hai.
 * - Concurrency cap sirf live run tasks ginta hai (asal chat
 *   turns + admissions bhi ginta hai); default 10 (asal default).
 * - Session-key header (X-Hermes-Session-Key) nahi — native
 *   server me session-key ka concept hi nahi; body `session_id`
 *   ya `X-Hermes-Session-Id` chalta hai (responses route jaisa).
 * - `turn_author` (memory-attribution label) nahi padha jata.
 * - `model_options` / route-conflict check nahi — native
 *   TurnRequest me model options nahi hain.
 * - Missing `previous_response_id` chupchaap ignore hota hai
 *   (asal runs jaisa) — responses route ki tarah 404 nahi.
 * - Shutdown marking sirf graceful `stop()` par hoti hai; process
 *   kill par durable store ka stale-owner check agle read par
 *   run ko `interrupted` karta hai (asal `_durable_run_status`).
 */
private val runsJson = Json { ignoreUnknownKeys = true }

/** JsonElement se string nikaalo — primitive na ho toh null, throw nahi. */
private fun JsonElement?.runsSafeContent(): String? =
    runCatching { this?.jsonPrimitive }.getOrNull()?.contentOrNull

// ---------------------------------------------------------------------------
// IDs + statuses — asal ke roop
// ---------------------------------------------------------------------------

/** Asal `run_<32 hex>` (uuid4 hex). */
private fun newRunId(): String =
    "run_" + UUID.randomUUID().toString().replace("-", "")

/** Asal `TERMINAL_STATUSES`. */
private val TERMINAL_STATUSES: Set<String> =
    setOf("completed", "failed", "cancelled", "interrupted")

private fun isTerminalStatus(status: String): Boolean = status in TERMINAL_STATUSES

/** Asal `_RUN_STREAM_TTL` — 300s (transport buffer). */
const val RUN_STREAM_TTL_SECONDS: Double = 300.0

/** Asal `_RUN_STATUS_TTL` — 3600s (terminal status polling). */
const val RUN_STATUS_TTL_SECONDS: Double = 3600.0

/** Asal `max_concurrent_runs` default — 10 (0 = cap band). */
const val DEFAULT_MAX_CONCURRENT_RUNS: Int = 10

/** Asal `CHAT_COMPLETIONS_SSE_KEEPALIVE_SECONDS` — 10s. */
private const val RUN_EVENTS_KEEPALIVE_MS: Long = 10_000L

/** Asal `_APPROVAL_CHOICE_ALIASES`. */
private val APPROVAL_CHOICE_ALIASES: Map<String, String> = mapOf(
    "approve" to "once",
    "approved" to "once",
    "allow" to "once"
)

/**
 * Terminal status — asal `terminal_run_status` ka Kotlin roop.
 * Interrupted turn `cancelled` hai; bina finish ke khatm hua turn
 * (`failed`, `partial`) `failed` hai, taaki `completed: true`
 * kabhi `partial: true` ke saath na aaye. Deliver na hua steer
 * text har terminal event/status par ride karta hai (client replay
 * ke liye).
 */
fun terminalRunStatus(
    result: TurnResult,
    interrupted: Boolean,
    pendingSteer: String?
): Pair<String, JsonObject> {
    val finished = !interrupted &&
        result.status != TurnStatus.Failed &&
        result.status != TurnStatus.Partial
    val status = if (interrupted) "cancelled" else if (finished) "completed" else "failed"
    val fields = buildJsonObject {
        put("completed", finished)
        put("partial", result.status == TurnStatus.Partial)
        put("interrupted", interrupted)
        if (pendingSteer != null) put("pending_steer", pendingSteer)
    }
    return status to fields
}

/** Terminal `usage` payload (asal `_run_usage` — cache fields native me 0). */
fun runUsage(result: TurnResult): JsonObject = buildJsonObject {
    put("input_tokens", result.inputTokens)
    put("output_tokens", result.outputTokens)
    put("total_tokens", result.inputTokens + result.outputTokens)
    put("cache_read_tokens", 0)
    put("cache_write_tokens", 0)
}

/**
 * Ek SSE event payload (asal `_run_event` — key order wire format
 * ka hissa hai: event, run_id, timestamp, phir fields).
 */
fun runEvent(runId: String, name: String, fields: JsonObject = buildJsonObject {}): JsonObject =
    buildJsonObject {
        put("event", name)
        put("run_id", runId)
        put("timestamp", System.currentTimeMillis() / 1000.0)
        fields.entries.forEach { (key, value) -> put(key, value) }
    }

/** Asal `_approval_event_choices`. */
fun approvalEventChoices(
    smartDenied: Boolean,
    allowSession: Boolean,
    allowPermanent: Boolean
): List<String> {
    if (smartDenied || !allowSession) return listOf("once", "deny")
    return if (allowPermanent) {
        listOf("once", "session", "always", "deny")
    } else {
        listOf("once", "session", "deny")
    }
}

/**
 * `approval.request` event payload (asal `_approval_request_event`:
 * approval data pehle, phir `_run_event` envelope, phir choices).
 * `allow_session` native me hamesha true hai (session scope hai);
 * `allow_permanent` = request ki `allowPersistChoices`.
 */
fun approvalRequestEvent(runId: String, req: ApprovalRequest): JsonObject = buildJsonObject {
    put("request_id", req.id)
    put("tool_name", req.toolName)
    put("summary", req.summary)
    req.command?.let { put("command", it) }
    req.description?.let { put("description", it) }
    put("pattern_key", req.patternKey)
    put("session_id", req.sessionKey)
    put("smart_denied", req.smartDenied)
    put("event", "approval.request")
    put("run_id", runId)
    put("timestamp", System.currentTimeMillis() / 1000.0)
    putJsonArray("choices") {
        approvalEventChoices(
            smartDenied = req.smartDenied,
            allowSession = true,
            allowPermanent = req.allowPersistChoices
        ).forEach { add(JsonPrimitive(it)) }
    }
}

/** Tool call ka preview — 500 akshar ki cap (asal `_tool_completed_preview` ka cap). */
fun toolCallPreview(arguments: String): String =
    if (arguments.length <= 500) arguments else arguments.take(497) + "..."

// ---------------------------------------------------------------------------
// Request parsing (shuddh — fixture se jaancha ja sakta hai)
// ---------------------------------------------------------------------------

/** Route se wapas aane wali HTTP galti (responses route jaisi). */
class RunsHttpError(val status: HttpStatusCode, message: String) : Exception(message)

/** POST /v1/runs ki parse ki hui request. */
data class RunsRequest(
    /** Saare input messages (aakhri hi user message hai). */
    val inputMessages: List<ResponsesInputMessage>,
    val instructions: String?,
    val previousResponseId: String?,
    val conversationHistory: List<ResponsesInputMessage>,
    val model: String?,
    val providerId: String?,
    val sessionId: String?
) {
    /** Aakhri input message — wahi user message hai. */
    val userMessage: String get() = inputMessages.last().content
}

private fun parseRunsInputItem(item: JsonElement, index: Int): ResponsesInputMessage? {
    val primitive = runCatching { item.jsonPrimitive }.getOrNull()
    if (primitive != null && primitive.isString) {
        return ResponsesInputMessage("user", primitive.contentOrNull ?: "")
    }
    if (isResponsesReasoningItem(item)) return null
    val obj = runCatching { item.jsonObject }.getOrNull() ?: return null
    val content = try {
        responsesNormalizeContent(obj["content"], "input[$index].content")
    } catch (e: ResponsesHttpError) {
        throw RunsHttpError(e.status, e.message ?: "invalid request")
    }
    return ResponsesInputMessage(
        role = obj["role"].runsSafeContent()?.takeIf { it.isNotBlank() } ?: "user",
        content = content
    )
}

/**
 * POST /v1/runs ki body parse karo — asal `_handle_runs` /
 * `_resolve_conversation_history` ki validation wahi (Missing
 * 'input', input ka roop, conversation_history ka roop, khaali
 * user message). Farak: `conversation_history` + `previous_response_id`
 * dono hon toh history jeet-ti hai (koi 400 nahi — asal runs jaisa).
 */
fun parseRunsRequest(body: JsonObject): RunsRequest {
    val rawInput = body["input"]
        ?: throw RunsHttpError(HttpStatusCode.BadRequest, "Missing 'input' field")
    val instructions = body["instructions"].runsSafeContent()
    val previousResponseId = body["previous_response_id"].runsSafeContent()
    val inputMessages = mutableListOf<ResponsesInputMessage>()
    val inputPrimitive = runCatching { rawInput.jsonPrimitive }.getOrNull()
    if (inputPrimitive != null && inputPrimitive.isString) {
        inputMessages.add(ResponsesInputMessage("user", inputPrimitive.contentOrNull ?: ""))
    } else {
        val inputList = runCatching { rawInput.jsonArray }.getOrNull()
            ?: throw RunsHttpError(
                HttpStatusCode.BadRequest,
                "'input' must be a string or array"
            )
        inputList.forEachIndexed { idx, item ->
            parseRunsInputItem(item, idx)?.let { inputMessages.add(it) }
        }
    }
    val conversationHistory = mutableListOf<ResponsesInputMessage>()
    val rawHistory = body["conversation_history"]
    if (rawHistory != null) {
        val historyList = runCatching { rawHistory.jsonArray }.getOrNull()
            ?: throw RunsHttpError(
                HttpStatusCode.BadRequest,
                "'conversation_history' must be an array of message objects"
            )
        historyList.forEachIndexed { idx, entry ->
            if (isResponsesReasoningItem(entry)) return@forEachIndexed
            val obj = runCatching { entry.jsonObject }.getOrNull()
            if (obj == null || obj["role"] == null || obj["content"] == null) {
                throw RunsHttpError(
                    HttpStatusCode.BadRequest,
                    "conversation_history[$idx] must have 'role' and 'content' fields"
                )
            }
            val content = try {
                responsesNormalizeContent(obj["content"], "conversation_history[$idx].content")
            } catch (e: ResponsesHttpError) {
                throw RunsHttpError(e.status, e.message ?: "invalid request")
            }
            conversationHistory.add(
                ResponsesInputMessage(
                    role = obj["role"].runsSafeContent() ?: "user",
                    content = content
                )
            )
        }
    }
    if (inputMessages.isEmpty()) {
        throw RunsHttpError(HttpStatusCode.BadRequest, "No user message found in input")
    }
    if (inputMessages.last().content.isBlank()) {
        throw RunsHttpError(HttpStatusCode.BadRequest, "No user message found in input")
    }
    return RunsRequest(
        inputMessages = inputMessages,
        instructions = instructions,
        previousResponseId = previousResponseId,
        conversationHistory = conversationHistory,
        model = body["model"].runsSafeContent()?.takeIf { it.isNotBlank() },
        providerId = body["provider"].runsSafeContent()?.takeIf { it.isNotBlank() },
        sessionId = body["session_id"].runsSafeContent()?.takeIf { it.isNotBlank() }
    )
}

/**
 * Steer text nikaalo — `input` / `message` / `text` me se pehla
 * non-empty (asal `_handle_steer_run` + `_normalize_chat_content`).
 */
fun extractSteerText(body: JsonObject): String {
    val raw = body["input"] ?: body["message"] ?: body["text"] ?: return ""
    val primitive = runCatching { raw.jsonPrimitive }.getOrNull()
    if (primitive != null && primitive.isString) return primitive.contentOrNull ?: ""
    val obj = runCatching { raw.jsonObject }.getOrNull()
    return try {
        if (obj != null) {
            responsesNormalizeContent(obj["content"], "steer.content")
        } else {
            responsesNormalizeContent(raw, "steer.content")
        }
    } catch (e: ResponsesHttpError) {
        throw RunsHttpError(e.status, e.message ?: "invalid request")
    }
}

// ---------------------------------------------------------------------------
// Run stream — asal `_RunStream` ka Kotlin roop
// ---------------------------------------------------------------------------

/**
 * Ek run ke events ko sequence karke SSE clients tak pahunchana.
 * Backlog 1000 events tak replay ke liye rehta hai; subscriber
 * queue 256 ki hai — dheema subscriber detach hota hai aur use
 * overflow sentinel milta hai (asal `_RUN_STREAM_SUBSCRIBER_OVERFLOW`).
 * `null` event terminal sentinel hai (stream band).
 */
class RunStream {
    /** Ek event — `event` null ho toh stream band (terminal sentinel). */
    data class QueuedEvent(val seq: Int, val event: JsonObject?)

    /** Dheeme subscriber ko milne wala overflow nishan. */
    object SubscriberOverflow

    companion object {
        const val BACKLOG_LIMIT: Int = 1000
        const val SUBSCRIBER_QUEUE_LIMIT: Int = 256
    }

    private val lock = Any()
    private val backlog = ArrayDeque<QueuedEvent>()
    private val subscribers = mutableSetOf<Channel<Any>>()
    private var nextSeq = 0

    /** Terminal event aa chuka ho toh true (aage koi event nahi). */
    var terminal: Boolean = false
        private set

    val subscriberCount: Int
        get() = synchronized(lock) { subscribers.size }

    /** Event daalo — terminal ke baad kuch nahi jata (asal `put_nowait`). */
    fun put(event: JsonObject?) {
        synchronized(lock) {
            if (terminal) return
            val seq = nextSeq++
            backlog.addLast(QueuedEvent(seq, event))
            while (backlog.size > BACKLOG_LIMIT) backlog.removeFirst()
            if (event == null) terminal = true
            for (channel in subscribers.toList()) {
                if (!channel.trySend(QueuedEvent(seq, event)).isSuccess) {
                    subscribers.remove(channel)
                    var drained = channel.tryReceive()
                    while (drained.isSuccess) drained = channel.tryReceive()
                    channel.trySend(SubscriberOverflow)
                }
            }
        }
    }

    /**
     * Subscribe karo — `lastSeq` se aage ke events replay ke liye
     * milte hain (asal `attach`).
     */
    fun attach(lastSeq: Int): Pair<Channel<Any>, List<QueuedEvent>> {
        synchronized(lock) {
            val replay = backlog.filter { it.seq > lastSeq }
            val channel = Channel<Any>(SUBSCRIBER_QUEUE_LIMIT + replay.size)
            subscribers.add(channel)
            return channel to replay
        }
    }

    fun detach(channel: Channel<Any>) {
        synchronized(lock) { subscribers.remove(channel) }
    }
}

// ---------------------------------------------------------------------------
// Handler — POST /v1/runs, GET /v1/runs/{id}, GET .../events,
// POST .../approval, POST .../steer, POST .../stop
// ---------------------------------------------------------------------------

/** Ek admitted run ka live state (asal `_RunLaunch` + run-keyed dicts). */
private class RunRecord(
    val runId: String,
    val sessionId: String,
    val model: String,
    val scope: String,
    var stream: RunStream?,
    val createdAt: Double,
    /** §8 Hosted rooms — dispatch aaya ho toh uska mapping (driver ke liye). */
    val roomDispatch: JsonObject? = null,
    /** §8 Hosted rooms — dispatch ki execution policy (driver ke liye). */
    val roomExecutionPolicy: JsonObject? = null
) {
    var job: Job? = null

    /** Abhi tak announce na hui approvals (watcher ka dedup set). */
    val announcedApprovalIds: MutableSet<String> =
        Collections.synchronizedSet(mutableSetOf())

    /** Tool batch shuru hua par `tool.completed` abhi nahi gaya. */
    val pendingTools: MutableList<PendingToolCall> = mutableListOf()

    @Volatile
    var stopping: Boolean = false
}

/** Shuru hua tool call — `tool.completed` ke liye duration napi jati hai. */
private data class PendingToolCall(
    val name: String,
    val startedAtMs: Long
)

/**
 * `/v1/runs` ka handler — route blocks isey bulate hain.
 * `agent` null ho toh POST 501 deta hai (chat/responses route jaisa);
 * `approvalGate` null ho toh approval raasta 501 deta hai.
 * Idempotency store null ho toh in-memory store banta hai (HermesApp
 * file-backed store de — pending wiring; tab tak replay restart ke
 * paar nahi tikta — responses route jaisa).
 */
class RunsHandler(
    private val agent: HermesAgent?,
    responseStore: ResponseStore?,
    private val approvalGate: ApprovalGate?,
    idempotencyStore: RunIdempotencyStore?,
    private val maxConcurrentRuns: Int = DEFAULT_MAX_CONCURRENT_RUNS,
    /**
     * §8 Hosted rooms — RoomLink dispatch normalisation (asal
     * `_normalize_room_dispatch`, `api_server_runs.py:632`). Null ho
     * toh runs aaj jaise chalte hain; HermesApp `RoomMemberRoutes`
     * se normalizer de (pending wiring).
     */
    private val roomDispatch: RoomDispatchNormalizer? = null,
    /** Agent der se bane — sirf asal turn par bulaya jata hai. */
    private val agentProvider: () -> HermesAgent? = { agent }
) {
    private val store: ResponseStore by lazy { responseStore ?: ResponseStore.inMemory() }
    private val idempotency: RunIdempotencyStore by lazy {
        idempotencyStore ?: RunIdempotencyStore.inMemory()
    }

    /** Background runs ki scope — request scope se aazad (run admit ke baad bhi chalta hai). */
    private val runScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> }
    )

    private val records = ConcurrentHashMap<String, RunRecord>()
    private val statuses = ConcurrentHashMap<String, JsonObject>()
    private val streamsCreated = ConcurrentHashMap<String, Double>()
    private val owners = ConcurrentHashMap<String, String>()
    private val idempotencyIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val stoppingIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val shutdownInterruptedIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val statusLock = Any()

    // -- status -----------------------------------------------------------

    /**
     * Pollable run status taaza karo (asal `_set_run_status`).
     * Key order wire format ka hissa hai: object, run_id, status,
     * updated_at, created_at, phir extra fields. `waiting_for_approval`
     * ke alawa koi status `approval` field nahi rakhta. Idempotency
     * wale run ki status tabhi persist hoti hai jab status badla ho,
     * terminal ho, ya output/error/usage/pending_steer/session_id
     * jaisa field aaya ho.
     */
    private fun setRunStatus(
        runId: String,
        status: String,
        extra: JsonObject = buildJsonObject {}
    ): JsonObject {
        synchronized(statusLock) {
            val current = statuses[runId]
            val previousStatus = current?.get("status").runsSafeContent() ?: ""
            val now = System.currentTimeMillis() / 1000.0
            val createdAt = current?.get("created_at")
                ?.let { runCatching { it.jsonPrimitive.double }.getOrNull() }
                ?: extra["created_at"]
                    ?.let { runCatching { it.jsonPrimitive.double }.getOrNull() }
                ?: now
            val map = LinkedHashMap<String, JsonElement>()
            current?.entries?.forEach { (key, value) -> map[key] = value }
            map["object"] = JsonPrimitive("hermes.run")
            map["run_id"] = JsonPrimitive(runId)
            map["status"] = JsonPrimitive(status)
            map["updated_at"] = JsonPrimitive(now)
            if (!map.containsKey("created_at")) map["created_at"] = JsonPrimitive(createdAt)
            extra.entries.forEach { (key, value) ->
                if (key != "created_at") map[key] = value
            }
            if (status != "waiting_for_approval") map.remove("approval")
            val updated = JsonObject(map)
            statuses[runId] = updated
            val shouldPersist = status != previousStatus ||
                status in TERMINAL_STATUSES ||
                extra.keys.intersect(
                    setOf(
                        "output", "error", "usage", "pending_steer",
                        "session_id", "shutdown_requested_at"
                    )
                ).isNotEmpty()
            if (runId in idempotencyIds && shouldPersist) {
                runCatching { idempotency.updateStatus(runId, updated) }
            }
            return updated
        }
    }

    /** Process start ka wall-clock time (seconds) — owner fingerprint (asal `get_process_start_time`). */
    private fun processStartSeconds(): Double {
        val startElapsed = android.os.Process.getStartElapsedRealtime()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        return (System.currentTimeMillis() - (nowElapsed - startElapsed)) / 1000.0
    }

    /**
     * Durable status lao — pehle memory, phir idempotency store
     * (asal `_durable_run_status`). Stale owner (gateway restart)
     * ho aur status terminal na ho toh `interrupted` mark karo.
     */
    private fun durableRunStatus(call: ApplicationCall, runId: String): JsonObject? {
        statuses[runId]?.let { return it }
        val scope = runScope(call)
        val record = idempotency.statusForRun(scope, runId) ?: return null
        var status = record.status
        if (status["status"].runsSafeContent() !in TERMINAL_STATUSES) {
            val ownerAlive = record.ownerPid > 0 &&
                record.ownerPid == android.os.Process.myPid().toLong() &&
                (record.ownerStarted == 0L ||
                    record.ownerStarted == processStartSeconds().toLong())
            if (!ownerAlive) {
                status = buildJsonObject {
                    status.entries.forEach { (key, value) -> put(key, value) }
                    put("status", "interrupted")
                    put("error", "The gateway restarted before this run settled.")
                    put("last_event", "run.interrupted")
                    put("updated_at", System.currentTimeMillis() / 1000.0)
                }
                runCatching { idempotency.updateStatus(runId, status) }
            }
        }
        statuses[runId] = status
        idempotencyIds.add(runId)
        owners[runId] = scope
        return status
    }

    /** Is caller is run ka malik hai (asal `_request_owns_run`). */
    private fun ownsRun(runId: String, scope: String): Boolean {
        owners[runId]?.let { return it == scope }
        return idempotency.ownsRun(scope, runId)
    }

    /** Caller ka idempotency scope — Bearer token ka hash (asal `_run_idempotency_scope`). */
    private fun runScope(call: ApplicationCall): String {
        val token = call.request.header(HttpHeaders.Authorization)
            ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
            ?.takeIf { it.isNotBlank() }
            ?: "unauthenticated-test-listener"
        return runIdempotencyScope(apiKey = token)
    }

    /** Ek run ka live state chhodo (asal `_retire_live_run`). */
    private fun retireLiveRun(runId: String) {
        val record = records[runId] ?: return
        record.job = null
        record.announcedApprovalIds.clear()
        record.stopping = false
        stoppingIds.remove(runId)
        shutdownInterruptedIds.remove(runId)
        releaseOwnerIfForgotten(runId)
    }

    /** Owner stamp tabhi hatao jab run se juda kuch na bache (asal `_release_run_owner_if_forgotten`). */
    private fun releaseOwnerIfForgotten(runId: String) {
        val record = records[runId]
        val live = statuses.containsKey(runId) ||
            (record?.job?.isActive == true) ||
            (record?.stream != null)
        if (!live) owners.remove(runId)
    }

    /** Control-plane event — status `running` + last_event, phir SSE stream (asal `_mark_run_event`). */
    private fun markRunEvent(record: RunRecord?, name: String, fields: JsonObject) {
        if (record == null) return
        setRunStatus(record.runId, "running", buildJsonObject { put("last_event", name) })
        record.stream?.put(runEvent(record.runId, name, fields))
    }

    /** Turn event — status ka last_event taaza karo, stream me daalo (asal `_push`). */
    private fun pushEvent(record: RunRecord, event: JsonObject) {
        val name = event["event"].runsSafeContent() ?: ""
        val current = statuses[record.runId]?.get("status").runsSafeContent() ?: "running"
        setRunStatus(record.runId, current, buildJsonObject { put("last_event", name) })
        record.stream?.put(event)
    }

    /** Terminal event + status (asal `_execute_run` ka `_finish`). */
    private fun finishRun(record: RunRecord, status: String, fields: JsonObject) {
        var finalStatus = status
        var finalFields = fields
        if (record.runId in shutdownInterruptedIds) {
            // Shutdown pehle hi "interrupted" publish kar chuka hai —
            // uske baad aaya cancel use "cancelled" na likhe.
            finalStatus = "interrupted"
            finalFields = buildJsonObject {
                put("error", "Gateway shutdown interrupted the run.")
            }
        }
        val extra = buildJsonObject {
            finalFields.entries.forEach { (key, value) -> put(key, value) }
            put("last_event", "run.$finalStatus")
        }
        setRunStatus(record.runId, finalStatus, extra)
        record.stream?.put(runEvent(record.runId, "run.$finalStatus", finalFields))
    }

    /** Live run tasks gin lo (concurrency cap ke liye). */
    private fun liveRunCount(): Int = records.values.count { it.job?.isActive == true }

    // -- POST /v1/runs ----------------------------------------------------

    /** POST /v1/runs — run admit karo, 202 + run_id turant (asal `_handle_runs`). */
    suspend fun handleCreate(call: ApplicationCall) {
        val agentRef = agentProvider()
        if (agentRef == null) {
            call.respond(
                HttpStatusCode.NotImplemented,
                ErrorResponse(ErrorBody("Runs abhi nahi bana — agent nahi juda.", "not_implemented"))
            )
            return
        }
        val body = try {
            runsJson.parseToJsonElement(call.receiveText()).jsonObject
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(ErrorBody("Invalid JSON", "invalid_request_error"))
            )
            return
        }
        // §8 Hosted rooms — RoomLink dispatch normalisation (asal
        // `_handle_runs` ka pehla kadam: JSON parse ke turant baad,
        // idempotency jaanch se pehle). Room token na ho toh body
        // waisi ki waisi; dispatch ho toh input/session badle hue.
        var effectiveBody = body
        var roomDispatchJson: JsonObject? = null
        var roomPolicyJson: JsonObject? = null
        val normalizer = roomDispatch
        if (normalizer != null) {
            val normalized = normalizer.normalize(call, body)
            val dispatchError = normalized.error
            if (dispatchError != null) {
                call.respond(dispatchError.status, roomErrorBody(dispatchError))
                return
            }
            effectiveBody = normalized.body
            roomDispatchJson = normalized.dispatch
            roomPolicyJson = normalized.executionPolicy
        }
        val idempotencyKey = call.request.header("Idempotency-Key")?.trim() ?: ""
        if (idempotencyKey.isNotEmpty() &&
            (idempotencyKey.length > 255 ||
                idempotencyKey.any { it.code < 33 || it.code > 126 })
        ) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorBody(
                        "Idempotency-Key must be 1-255 visible ASCII characters",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        val request = try {
            parseRunsRequest(effectiveBody)
        } catch (e: RunsHttpError) {
            call.respond(
                e.status,
                ErrorResponse(ErrorBody(e.message ?: "invalid request", "invalid_request_error"))
            )
            return
        }
        val scope = runScope(call)
        val fingerprint = if (idempotencyKey.isNotEmpty()) {
            runIdempotencyFingerprint(effectiveBody)
        } else {
            ""
        }
        // Khoya hua acceptance replay — original run aakhri slot
        // pakde ho toh bhi resolve hona chahiye (cap se pehle dekho).
        if (idempotencyKey.isNotEmpty()) {
            val (outcome, record) = idempotency.lookup(scope, idempotencyKey, fingerprint)
            if (outcome == "conflict" || (outcome == "reused" && record != null)) {
                replayOrConflict(call, outcome, record)
                return
            }
        }
        // Concurrency cap (asal `_concurrency_limited_response`).
        if (maxConcurrentRuns > 0 && liveRunCount() >= maxConcurrentRuns) {
            call.response.header("Retry-After", "1")
            call.respond(
                HttpStatusCode.TooManyRequests,
                ErrorResponse(
                    ErrorBody(
                        "Too many concurrent runs (max $maxConcurrentRuns)",
                        "rate_limit_error"
                    )
                )
            )
            return
        }
        // Chaining resolve karo — asal `_resolve_conversation_history`
        // ka kram (conversation_history > previous_response_id > input[:-1]).
        var instructions = request.instructions
        var sessionId = request.sessionId
        var stored: StoredResponse? = null
        if (request.conversationHistory.isEmpty() && request.previousResponseId != null) {
            // Missing previous_response_id asal runs me chupchaap
            // ignore hota hai (responses route ki tarah 404 nahi).
            stored = store.get(request.previousResponseId)
            if (stored != null) {
                if (instructions == null) instructions = stored.instructions
                sessionId = stored.sessionId
            }
        }
        val runId = newRunId()
        val finalSessionId = sessionId ?: runId
        // History seeding — explicit history ya input[:-1]; chained
        // session ki history pehle se SessionDB me hai, dobara seed
        // nahi hoti (responses route jaisa — duplicate se bachao).
        val seedMessages = mutableListOf<ChatMessage>()
        if (request.conversationHistory.isNotEmpty()) {
            request.conversationHistory.forEach { msg ->
                seedMessages.add(ChatMessage(role = msg.role, content = msg.content))
            }
        } else if (stored == null) {
            request.inputMessages.dropLast(1)
                .filter { it.content.isNotBlank() }
                .forEach { msg ->
                    seedMessages.add(ChatMessage(role = msg.role, content = msg.content))
                }
        }
        if (seedMessages.isNotEmpty()) {
            runCatching {
                agentRef.seedPriorMessages(finalSessionId, seedMessages, instructions)
            }
        }
        val record = RunRecord(
            runId = runId,
            sessionId = finalSessionId,
            model = request.model ?: "",
            scope = scope,
            stream = RunStream(),
            createdAt = System.currentTimeMillis() / 1000.0,
            roomDispatch = roomDispatchJson,
            roomExecutionPolicy = roomPolicyJson
        )
        records[runId] = record
        streamsCreated[runId] = record.createdAt
        owners[runId] = scope
        val initialStatus = setRunStatus(
            runId, "queued",
            buildJsonObject {
                put("created_at", record.createdAt)
                put("session_id", finalSessionId)
                put("model", request.model ?: "")
            }
        )
        if (idempotencyKey.isNotEmpty()) {
            val (outcome, storedRecord) = idempotency.reserve(
                scope, idempotencyKey, fingerprint, runId, initialStatus,
                ownerPid = android.os.Process.myPid().toLong(),
                ownerStarted = processStartSeconds().toLong()
            )
            if (outcome != "created") {
                records.remove(runId)
                streamsCreated.remove(runId)
                owners.remove(runId)
                statuses.remove(runId)
                replayOrConflict(call, outcome, storedRecord)
                return
            }
            idempotencyIds.add(runId)
        }
        // Lazy sweep — asal 60s background sweep ki jagah.
        sweepOrphanedRuns()
        record.job = runScope.launch {
            executeRun(record, request, instructions)
        }
        call.response.header("X-Hermes-Session-Id", finalSessionId)
        call.respond(
            HttpStatusCode.Accepted,
            buildJsonObject {
                put("run_id", runId)
                put("status", "started")
                put("replayed", false)
            }
        )
    }

    /** 409 conflict ya 202 replay (asal `_replay_or_conflict`). */
    private suspend fun replayOrConflict(
        call: ApplicationCall,
        outcome: String,
        record: IdempotencyRecord?
    ) {
        if (outcome == "conflict") {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorBody(
                        "Idempotency-Key was already used with a different request payload",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        val originalId = record?.runId ?: ""
        val status = durableRunStatus(call, originalId) ?: record?.status
        val statusText = status?.get("status").runsSafeContent() ?: "queued"
        call.response.header("Idempotency-Replayed", "true")
        status?.get("session_id").runsSafeContent()?.let {
            call.response.header("X-Hermes-Session-Id", it)
        }
        call.respond(
            HttpStatusCode.Accepted,
            buildJsonObject {
                put("run_id", originalId)
                put("status", statusText)
                put("replayed", true)
            }
        )
    }

    // -- run execution ----------------------------------------------------

    /** Ek admitted run chalao (asal `_execute_run`). */
    private suspend fun executeRun(
        record: RunRecord,
        request: RunsRequest,
        instructions: String?
    ) {
        val agentRef = try {
            agentProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            finishRun(
                record, "failed",
                buildJsonObject {
                    put("completed", false)
                    put("partial", false)
                    put("interrupted", false)
                    put("error", "${e.javaClass.name}: ${e.message ?: "agent init fail"}")
                }
            )
            return
        } ?: return
        val runId = record.runId
        val sessionId = record.sessionId
        // Watcher handler-scope me chalta hai (executeRun ka child
        // nahi — executeRun suspend fun hai, CoroutineScope nahi);
        // finally me cancel hota hai.
        val watcher = runScope.launch { watchApprovals(record) }
        try {
            if (runId in shutdownInterruptedIds) {
                finishRun(
                    record, "interrupted",
                    buildJsonObject {
                        put("error", "Gateway shutdown interrupted the run.")
                    }
                )
                return
            }
            setRunStatus(runId, "running")
            if (record.stopping) {
                finishRunCancelled(record)
                return
            }
            var terminalResult: TurnResult? = null
            var failure: String? = null
            try {
                agentRef.runConversationStreaming(
                    TurnRequest(
                        sessionId = sessionId,
                        userText = request.userMessage,
                        requestModel = request.model,
                        requestProviderId = request.providerId,
                        systemPrompt = instructions
                    )
                ).collect { event ->
                    when (event) {
                        is TurnStreamEvent.TextDelta -> {
                            completePendingTools(record)
                            pushEvent(
                                record,
                                runEvent(
                                    runId, "message.delta",
                                    buildJsonObject { put("delta", event.text) }
                                )
                            )
                        }
                        is TurnStreamEvent.ToolCalls -> {
                            completePendingTools(record)
                            for (call in event.calls) {
                                record.pendingTools.add(
                                    PendingToolCall(
                                        name = call.name,
                                        startedAtMs = System.currentTimeMillis()
                                    )
                                )
                                pushEvent(
                                    record,
                                    runEvent(
                                        runId, "tool.started",
                                        buildJsonObject {
                                            put("tool", call.name)
                                            put("preview", toolCallPreview(call.arguments))
                                        }
                                    )
                                )
                            }
                        }
                        is TurnStreamEvent.TurnFinished -> {
                            terminalResult = event.result
                        }
                    }
                }
            } catch (e: CancellationException) {
                // /stop ya shutdown — run cancelled (asal CancelledError rasta).
                finishRunCancelled(record)
                throw e
            } catch (e: Throwable) {
                failure = e.message ?: "turn fail ho gaya"
            }
            if (failure != null) {
                val pendingSteer = agentRef.pendingSteer(sessionId)
                finishRun(
                    record, "failed",
                    buildJsonObject {
                        put("completed", false)
                        put("partial", false)
                        put("interrupted", false)
                        put("error", failure)
                        pendingSteer?.let { put("pending_steer", it) }
                    }
                )
                return
            }
            val result = terminalResult
            if (result == null) {
                val pendingSteer = agentRef.pendingSteer(sessionId)
                finishRun(
                    record, "failed",
                    buildJsonObject {
                        put("completed", false)
                        put("partial", false)
                        put("interrupted", false)
                        put("error", "turn khatm hua par natija nahi mila")
                        pendingSteer?.let { put("pending_steer", it) }
                    }
                )
                return
            }
            val wasInterrupted = agentRef.wasInterrupted(sessionId)
            val pendingSteer = agentRef.pendingSteer(sessionId)
            val (status, fields) = terminalRunStatus(result, wasInterrupted, pendingSteer)
            val extra = buildJsonObject {
                fields.entries.forEach { (key, value) -> put(key, value) }
                when (status) {
                    "completed" -> {
                        put("output", result.finalMessage?.content ?: "")
                        put("usage", runUsage(result))
                    }
                    "failed" -> put("error", result.error ?: "agent run failed")
                }
            }
            finishRun(record, status, extra)
        } finally {
            watcher.cancel()
            record.stream?.put(null)
            retireLiveRun(runId)
        }
    }

    /** Cancelled terminal (asal `_finish("cancelled", ...)`). */
    private fun finishRunCancelled(record: RunRecord) {
        val pendingSteer = agentProvider()?.pendingSteer(record.sessionId)
        finishRun(
            record, "cancelled",
            buildJsonObject {
                put("completed", false)
                put("partial", false)
                put("interrupted", true)
                pendingSteer?.let { put("pending_steer", it) }
            }
        )
    }

    /**
     * Pending tool calls ko `tool.completed` se band karo — agla
     * event aate hi, ya turn khatm hote hi (asal tool progress
     * callback ka `tool.completed`; duration asal me napi hui hai,
     * preview khaali hai kyunki native turn events me tool natija
     * nahi aata).
     */
    private fun completePendingTools(record: RunRecord) {
        val now = System.currentTimeMillis()
        for (pending in record.pendingTools) {
            val duration = ((now - pending.startedAtMs) / 1000.0 * 1000).roundToInt() / 1000.0
            pushEvent(
                record,
                runEvent(
                    record.runId, "tool.completed",
                    buildJsonObject {
                        put("tool", pending.name)
                        put("duration", duration)
                        put("error", false)
                        put("preview", "")
                    }
                )
            )
        }
        record.pendingTools.clear()
    }

    /**
     * Approval watcher — is run ke session par nayi approval aate
     * hi `approval.request` event + `waiting_for_approval` status
     * (asal `_make_approval_notify`).
     */
    private suspend fun watchApprovals(record: RunRecord) {
        val gate = approvalGate ?: return
        gate.pendingRequests.collect { requests ->
            val fresh = requests.filter { req ->
                req.sessionKey == record.sessionId &&
                    req.id !in record.announcedApprovalIds
            }
            for (req in fresh) {
                record.announcedApprovalIds.add(req.id)
                val event = approvalRequestEvent(record.runId, req)
                setRunStatus(
                    record.runId, "waiting_for_approval",
                    buildJsonObject {
                        put("last_event", "approval.request")
                        put("approval", event)
                    }
                )
                record.stream?.put(event)
            }
        }
    }

    // -- read / control routes --------------------------------------------

    /** Ek run load karo — auth + ownership + status (asal `_load_owned_run`). */
    private data class LoadedRun(
        val runId: String,
        val status: JsonObject,
        val record: RunRecord?
    )

    private fun loadOwnedRun(
        call: ApplicationCall,
        runId: String,
        activeFallback: Boolean
    ): LoadedRun? {
        if (!ownsRun(runId, runScope(call))) return null
        val record = records[runId]
        var status = durableRunStatus(call, runId)
        if (status == null && activeFallback && record?.job?.isActive == true) {
            status = setRunStatus(runId, "running")
        }
        if (status == null) return null
        return LoadedRun(runId, status, record)
    }

    private suspend fun runNotFound(call: ApplicationCall, runId: String) {
        call.respond(
            HttpStatusCode.NotFound,
            ErrorResponse(
                ErrorBody("Run not found: $runId", "invalid_request_error")
            )
        )
    }

    /** GET /v1/runs/{run_id} — pollable run status (asal `_handle_get_run`). */
    suspend fun handleGet(call: ApplicationCall) {
        val runId = call.parameters["run_id"].orEmpty()
        val loaded = loadOwnedRun(call, runId, activeFallback = true)
        if (loaded == null) {
            runNotFound(call, runId)
            return
        }
        call.respond(loaded.status)
    }

    /** GET /v1/runs/{run_id}/events — SSE stream (asal `_handle_run_events`). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun handleEvents(call: ApplicationCall) {
        val runId = call.parameters["run_id"].orEmpty()
        if (!ownsRun(runId, runScope(call))) {
            runNotFound(call, runId)
            return
        }
        // Register hone se thoda pehle subscribe karne ki race window
        // (asal 20 x 50ms).
        var record: RunRecord? = null
        for (attempt in 0 until 20) {
            record = records[runId]
            if (record?.stream != null) break
            delay(50)
        }
        val stream = record?.stream
        if (stream == null) {
            runNotFound(call, runId)
            return
        }
        val rawLastSeq = call.request.header("Last-Event-ID")
            ?: call.parameters["last_seq"]
        val lastSeq = try {
            if (rawLastSeq != null) maxOf(-1, rawLastSeq.trim().toInt()) else -1
        } catch (e: Exception) {
            -1
        }
        val (channel, replay) = stream.attach(lastSeq)
        try {
            call.respondTextWriter(ContentType.Text.EventStream) {
                // Headers pehle flush hon — client ko turant pata
                // chale ki stream khula hai (asal comment frame).
                write(": open\n\n")
                flush()
                if (replay.isNotEmpty() && replay[0].seq > lastSeq + 1) {
                    val truncation = runEvent(
                        runId, "replay.truncated",
                        buildJsonObject {
                            put("oldest_retained_seq", replay[0].seq)
                            if (rawLastSeq != null) put("requested_seq", lastSeq)
                        }
                    )
                    write(sseFrame(truncation, id = null))
                    flush()
                }
                for ((seq, event) in replay) {
                    if (event == null) {
                        write(": stream closed\n\n")
                        flush()
                        return@respondTextWriter
                    }
                    write(sseFrame(event, seq))
                    flush()
                }
                if (stream.terminal && channel.isEmpty) {
                    write(": stream closed\n\n")
                    flush()
                    return@respondTextWriter
                }
                while (true) {
                    val item = withTimeoutOrNull(RUN_EVENTS_KEEPALIVE_MS) {
                        channel.receive()
                    }
                    if (item == null) {
                        write(": keepalive\n\n")
                        flush()
                        continue
                    }
                    when (item) {
                        RunStream.SubscriberOverflow -> break
                        is RunStream.QueuedEvent -> {
                            if (item.event == null) {
                                write(": stream closed\n\n")
                                flush()
                                break
                            }
                            write(sseFrame(item.event, item.seq))
                            flush()
                        }
                    }
                }
            }
        } finally {
            stream.detach(channel)
            releaseOwnerIfForgotten(runId)
        }
    }

    /** Ek SSE frame — `id:` line (ho toh) + `data: <json>` (asal `_sse_frame`). */
    private fun sseFrame(payload: JsonObject, id: Int?): String {
        val prefix = if (id != null) "id: $id\n" else ""
        return prefix + "data: " +
            runsJson.encodeToString(JsonObject.serializer(), payload) + "\n\n"
    }

    /** POST /v1/runs/{run_id}/approval — pending approval resolve karo (asal `_handle_run_approval`). */
    suspend fun handleApproval(call: ApplicationCall) {
        val runId = call.parameters["run_id"].orEmpty()
        val loaded = loadOwnedRun(call, runId, activeFallback = false)
        if (loaded == null) {
            runNotFound(call, runId)
            return
        }
        val statusText = loaded.status["status"].runsSafeContent() ?: ""
        if (statusText in TERMINAL_STATUSES) {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorBody(
                        "Run has no active approval session: $runId",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        val gate = approvalGate
        if (gate == null) {
            call.respond(
                HttpStatusCode.NotImplemented,
                ErrorResponse(ErrorBody("Approval abhi nahi juda — gate nahi mila.", "not_implemented"))
            )
            return
        }
        val body = try {
            runsJson.parseToJsonElement(call.receiveText()).jsonObject
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(ErrorBody("Invalid JSON", "invalid_request_error"))
            )
            return
        }
        val rawChoice = body["choice"].runsSafeContent()?.trim()?.lowercase() ?: ""
        val choice = APPROVAL_CHOICE_ALIASES[rawChoice] ?: rawChoice
        val rawRequestId = body["request_id"]
        val requestId = if (rawRequestId is JsonPrimitive && rawRequestId.isString) {
            rawRequestId.content.trim()
        } else {
            ""
        }
        val resolveAll = responsesCoerceBool(body["all"], false) ||
            responsesCoerceBool(body["resolve_all"], false)
        val allowed = setOf("once", "session", "always", "deny")
        if (rawRequestId != null && (requestId.isEmpty() || requestId.length > 256)) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(ErrorBody("Approval request_id is invalid.", "invalid_request_error"))
            )
            return
        }
        if (choice !in allowed) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorBody(
                        "Invalid approval choice; expected one of: " +
                            allowed.sorted().joinToString(", "),
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        val sessionId = loaded.record?.sessionId
            ?: loaded.status["session_id"].runsSafeContent()
            ?: ""
        val resolved = if (resolveAll) {
            gate.pendingRequests.value
                .filter { it.sessionKey == sessionId }
                .count { gate.resolveChoice(it.id, choice) }
        } else if (requestId.isNotEmpty()) {
            if (gate.resolveChoice(requestId, choice)) 1 else 0
        } else {
            val oldest = gate.pendingRequests.value
                .firstOrNull { it.sessionKey == sessionId }
            if (oldest != null && gate.resolveChoice(oldest.id, choice)) 1 else 0
        }
        if (resolved <= 0) {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorBody(
                        "Run has no pending approval: $runId",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        markRunEvent(
            loaded.record, "approval.responded",
            buildJsonObject {
                put("choice", choice)
                if (requestId.isNotEmpty()) put("request_id", requestId)
                put("resolved", resolved)
            }
        )
        call.respond(
            buildJsonObject {
                put("object", "hermes.run.approval_response")
                put("run_id", runId)
                put("choice", choice)
                if (requestId.isNotEmpty()) put("request_id", requestId)
                put("resolved", resolved)
            }
        )
    }

    /** POST /v1/runs/{run_id}/steer — chal rahe turn me guidance daalo (asal `_handle_steer_run`). */
    suspend fun handleSteer(call: ApplicationCall) {
        val agentRef = agentProvider()
        if (agentRef == null) {
            call.respond(
                HttpStatusCode.NotImplemented,
                ErrorResponse(ErrorBody("Runs abhi nahi bana — agent nahi juda.", "not_implemented"))
            )
            return
        }
        val runId = call.parameters["run_id"].orEmpty()
        val loaded = loadOwnedRun(call, runId, activeFallback = false)
        if (loaded == null) {
            runNotFound(call, runId)
            return
        }
        val record = loaded.record
        val statusText = loaded.status["status"].runsSafeContent() ?: ""
        if (statusText != "running" || record == null) {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorBody(
                        "Run is not currently accepting steer input: $runId",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        val body = try {
            runsJson.parseToJsonElement(call.receiveText()).jsonObject
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(ErrorBody("Invalid JSON", "invalid_request_error"))
            )
            return
        }
        val steerText = try {
            extractSteerText(body).trim()
        } catch (e: RunsHttpError) {
            call.respond(
                e.status,
                ErrorResponse(ErrorBody(e.message ?: "invalid request", "invalid_request_error"))
            )
            return
        }
        if (steerText.isEmpty()) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorBody(
                        "Missing non-empty steer text; expected 'input', 'message', or 'text'.",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        val accepted = try {
            agentRef.steer(record.sessionId, steerText)
        } catch (e: Exception) {
            false
        }
        if (!accepted) {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorBody(
                        "Run did not accept steer text: $runId",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        markRunEvent(
            record, "run.steered",
            buildJsonObject { put("accepted", true) }
        )
        call.respond(
            buildJsonObject {
                put("object", "hermes.run.steer")
                put("run_id", runId)
                put("accepted", true)
            }
        )
    }

    /** POST /v1/runs/{run_id}/stop — chal raha turn roko (asal `_handle_stop_run`). */
    suspend fun handleStop(call: ApplicationCall) {
        val agentRef = agentProvider()
        if (agentRef == null) {
            call.respond(
                HttpStatusCode.NotImplemented,
                ErrorResponse(ErrorBody("Runs abhi nahi bana — agent nahi juda.", "not_implemented"))
            )
            return
        }
        val runId = call.parameters["run_id"].orEmpty()
        val loaded = loadOwnedRun(call, runId, activeFallback = true)
        if (loaded == null) {
            runNotFound(call, runId)
            return
        }
        val statusText = loaded.status["status"].runsSafeContent() ?: ""
        if (statusText in TERMINAL_STATUSES) {
            call.respond(loaded.status)
            return
        }
        val record = loaded.record
        val job = record?.job
        if (record == null || job == null || !job.isActive) {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorBody(
                        "Run is not active in this gateway process: $runId",
                        "invalid_request_error"
                    )
                )
            )
            return
        }
        setRunStatus(
            runId, "stopping",
            buildJsonObject { put("last_event", "run.stopping") }
        )
        record.stopping = true
        stoppingIds.add(runId)
        runCatching { agentRef.cancelTurn(record.sessionId) }
        call.respond(
            buildJsonObject {
                put("run_id", runId)
                put("status", "stopping")
            }
        )
    }

    // -- sweep + shutdown -------------------------------------------------

    /**
     * Purane transport/status records hatao (asal `_sweep_orphaned_runs_once`).
     * Asal 60s background loop ki jagah lazy sweep — har create par.
     * Transport TTL (300s) par stream jata hai (live control state
     * tab tak rehta hai jab tak task khatm na ho); terminal status
     * TTL (3600s) par polling record jata hai. `interrupted` status
     * is sweep me nahi hat-ta (asal jaisa).
     */
    fun sweepOrphanedRuns(nowSeconds: Double = System.currentTimeMillis() / 1000.0) {
        for ((runId, createdAt) in streamsCreated.toList()) {
            val record = records[runId] ?: continue
            val stream = record.stream ?: continue
            if (nowSeconds - createdAt <= RUN_STREAM_TTL_SECONDS ||
                stream.subscriberCount > 0
            ) {
                continue
            }
            record.stream = null
            streamsCreated.remove(runId)
            val job = record.job
            if (job == null || job.isCompleted) {
                retireLiveRun(runId)
            }
        }
        for ((runId, status) in statuses.toList()) {
            val statusText = status["status"].runsSafeContent() ?: ""
            val updatedAt = status["updated_at"]
                ?.let { runCatching { it.jsonPrimitive.double }.getOrNull() }
                ?: 0.0
            if (statusText in setOf("completed", "failed", "cancelled") &&
                nowSeconds - updatedAt > RUN_STATUS_TTL_SECONDS
            ) {
                statuses.remove(runId)
                idempotencyIds.remove(runId)
                records.remove(runId)
                releaseOwnerIfForgotten(runId)
            }
        }
    }

    /**
     * Graceful shutdown — live runs ko `interrupted` mark karo aur
     * unke jobs cancel karo (asal `_mark_shutdown_interrupted_runs`).
     * Executor ka `_finish` guard shutdown wale run ko dobara
     * `cancelled` nahi likhta.
     */
    fun shutdown() {
        for ((runId, _) in records.toList()) {
            val statusText = statuses[runId]?.get("status").runsSafeContent() ?: continue
            if (statusText in TERMINAL_STATUSES) continue
            shutdownInterruptedIds.add(runId)
            setRunStatus(
                runId, "interrupted",
                buildJsonObject {
                    put("error", "Gateway shutdown interrupted the run.")
                    put("last_event", "run.interrupted")
                }
            )
            records[runId]?.stream?.put(
                runEvent(
                    runId, "run.interrupted",
                    buildJsonObject {
                        put("error", "Gateway shutdown interrupted the run.")
                    }
                )
            )
            records[runId]?.job?.cancel()
        }
        runScope.cancel()
    }
}
