package com.hermes.agent.gateway

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.hermes.agent.tools.ApprovalGate
import com.hermes.agent.tools.ApprovalRequest

/**
 * Approval SSE rasta — gateway par approval ka intezaar
 * (PARITY_LIST §8).
 *
 * Asal sach (sources padhe — `gateway/platforms/api_server.py`,
 * `api_server_openai_routes.py`, `api_server_runs.py`):
 * - Asal me **koi alag `/v1/approvals/sse` endpoint nahi hai.**
 *   `approval.request` events sirf do streams ke andar aate hain:
 *   run ke event stream me (`_make_approval_notify` →
 *   `_approval_request_event`, `POST /v1/runs/{id}/approval` se
 *   resolve) aur streaming chat completion me
 *   (`_register_stream_approval` → `_sse_frame(delta, event=
 *   "approval.request")`, `POST /v1/runs/{completion_id}/approval`
 *   se resolve). Session stream me bhi wahi (`_register_session_
 *   stream_approval`).
 * - Isliye yeh route **asal ke run/chat stream ka gateway-bhar
 *   roop hai, koi naya asal endpoint nahi**: client ek hi stream
 *   se saare sessions ki pending approvals dekhta hai aur jawab
 *   `/v1/approvals/{id}/answer` se deta hai (wahi route jo §6a me
 *   bana tha). Event ka aakaar asal `_approval_request_event`
 *   jaisa hai — sirf `run_id` nahi hai, kyunki gateway stream kisi
 *   ek run ka nahi hai (jawab run-scoped endpoint se nahi, gateway
 *   endpoint se hota hai).
 * - `approval.resolved` **asal me nahi hai** — Android roop ka
 *   jod hai: lambi stream me client ko pata chale ki kaun si
 *   approval list se gayi (jawab/timeout/withdraw). Sirf
 *   `request_id` hota hai; natija chahiye toh
 *   `GET /v1/approvals/pending` se dobara padho.
 *
 * Stream ka kram (asal runs stream jaisa):
 * 1. Connect hote hi `: open` comment frame (headers turant flush
 *    hon — asal runs stream ka wahi comment).
 * 2. Abhi pending saari approvals `approval.request` events ke
 *    roop me (produceIn pehli value turant deta hai).
 * 3. Nayi approval aate hi turant `approval.request`; gayi ho toh
 *    `approval.resolved`. Beech me har 10s `: keepalive` (asal
 *    `CHAT_COMPLETIONS_SSE_KEEPALIVE_SECONDS = 10.0`, native runs
 *    stream ka wahi 10s).
 * 4. Client disconnect par likhai fail hoti hai — CancellationException
 *    upar jane do (runs stream jaisa); channel finally me band hota
 *    hai, koi background kaam nahi chhootta.
 *
 * Jo nahi hai (jaan-bujh kar):
 * - `Last-Event-ID` replay nahi — stream ke paas seq number nahi
 *   hain (runs stream ke `replay.truncated` jaisa kuch nahi);
 *   reconnect par client `GET /v1/approvals/pending` se sync kare.
 * - `?session_id=` filter nahi — client event ke `session_id`
 *   field se khud chhante (asal me bhi aisa filter nahi hai).
 */
private val approvalsJson = Json { ignoreUnknownKeys = true }

/** SSE keepalive — asal 10.0s, native runs stream ka wahi 10s. */
private const val APPROVALS_SSE_KEEPALIVE_MS: Long = 10_000L

/**
 * Gateway `approval.request` event — asal `_approval_request_event`
 * ka roop, `run_id` ke bina (upar dekho). Key order asal jaisi:
 * approval data pehle, phir envelope, phir choices.
 * `allow_session` native me hamesha true hai (session scope hai);
 * `allow_permanent` = request ki `allowPersistChoices`.
 */
fun gatewayApprovalEvent(req: ApprovalRequest): JsonObject = buildJsonObject {
    put("request_id", req.id)
    put("tool_name", req.toolName)
    put("summary", req.summary)
    req.command?.let { put("command", it) }
    req.description?.let { put("description", it) }
    put("pattern_key", req.patternKey)
    put("session_id", req.sessionKey)
    put("smart_denied", req.smartDenied)
    put("event", "approval.request")
    put("timestamp", System.currentTimeMillis() / 1000.0)
    putJsonArray("choices") {
        approvalEventChoices(
            smartDenied = req.smartDenied,
            allowSession = true,
            allowPermanent = req.allowPersistChoices
        ).forEach { add(JsonPrimitive(it)) }
    }
}

/**
 * Gateway `approval.resolved` event — Android roop ka jod (asal me
 * nahi hai, upar dekho): pending list se gayi approval ki khabar.
 * Natija (choice/timeout/withdraw) isme nahi hota.
 */
fun gatewayApprovalResolvedEvent(requestId: String): JsonObject = buildJsonObject {
    put("request_id", requestId)
    put("event", "approval.resolved")
    put("timestamp", System.currentTimeMillis() / 1000.0)
}

/** Ek SSE frame — asal `_sse_frame(data, event=...)` ka roop. */
fun approvalSseFrame(eventName: String, payload: JsonObject): String =
    "event: $eventName\ndata: " +
        approvalsJson.encodeToString(JsonObject.serializer(), payload) + "\n\n"

/** Pending list ke farak ka natija — nayi + gayi approvals. */
data class ApprovalDiff(
    val added: List<ApprovalRequest>,
    val removedIds: List<String>
)

/**
 * Do pending lists ka farak nikalo — shuddh, fixture se jaancha
 * ja sakta hai. `previous` pehli dekhi hui list (id → request);
 * `next` nayi list. Order wahi rehta hai jo gate deta hai.
 */
fun diffApprovals(
    previous: Map<String, ApprovalRequest>,
    next: List<ApprovalRequest>
): ApprovalDiff {
    val nextIds = next.map { it.id }.toSet()
    return ApprovalDiff(
        added = next.filter { it.id !in previous },
        removedIds = previous.keys.filter { it !in nextIds }
    )
}

/** `GET /v1/approvals/sse` ka handler — gate se live stream. */
class ApprovalsSseHandler(
    private val approvalGate: ApprovalGate?
) {
    suspend fun handleApprovalsSse(call: ApplicationCall) {
        val gate = approvalGate
        if (gate == null) {
            call.respond(
                HttpStatusCode.NotImplemented,
                ErrorResponse(
                    ErrorBody(
                        message = "Approval abhi nahi juda — gate nahi mila.",
                        type = "not_implemented"
                    )
                )
            )
            return
        }
        coroutineScope {
            val channel = gate.pendingRequests.produceIn(this)
            try {
                call.respondTextWriter(ContentType.Text.EventStream) {
                    // Headers pehle flush hon — client ko turant pata
                    // chale ki stream khula hai (asal runs stream ka
                    // `: open` comment frame).
                    write(": open\n\n")
                    flush()
                    var seen = emptyMap<String, ApprovalRequest>()
                    while (true) {
                        val list = withTimeoutOrNull(APPROVALS_SSE_KEEPALIVE_MS) {
                            channel.receive()
                        }
                        if (list == null) {
                            write(": keepalive\n\n")
                            flush()
                            continue
                        }
                        val diff = diffApprovals(seen, list)
                        for (req in diff.added) {
                            write(approvalSseFrame("approval.request", gatewayApprovalEvent(req)))
                            flush()
                        }
                        for (id in diff.removedIds) {
                            write(approvalSseFrame("approval.resolved", gatewayApprovalResolvedEvent(id)))
                            flush()
                        }
                        seen = list.associateBy { it.id }
                    }
                }
            } finally {
                channel.cancel()
            }
        }
    }
}
